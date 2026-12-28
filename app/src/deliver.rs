//! YouTube's SABR streams as plain files with byte ranges, for the page (`serve`) and for the engine until now, which asks
//! at a port of its own as it asks server/sabr/sabr.mjs elsewhere: /prepare, /track, /live, /caption.
use std::collections::HashMap;
use std::convert::Infallible;
use std::net::TcpListener;
use std::sync::{Arc, Mutex, PoisonError, Weak};
use std::time::{Duration, Instant};

use bytes::Bytes;
use futures_util::future::BoxFuture;
use http_body_util::{BodyExt, StreamBody};
use hyper::body::{Frame, Incoming};
use hyper::header::{ACCEPT_RANGES, CACHE_CONTROL, CONTENT_LENGTH, CONTENT_RANGE, CONTENT_TYPE, HOST, HeaderValue, RANGE};
use hyper::{Request, Response, StatusCode};
use hyper_util::rt::TokioIo;
use serde_json::{Value, json};

use crate::live::{Show, is_live};
use crate::place::Place;
use crate::sabr::{FormatId, Setup};
use crate::serve::{Answer, Body, full};
use crate::token::{Tokens, Video, unbase64};
use crate::track::{Format, Source, Start, Track, Why};

type Failure = Box<dyn std::error::Error + Send + Sync>;

/// YouTube's addresses hold for 6 hours.
const GOOD: Duration = Duration::from_secs(4 * 3600);
/// A video YouTube refused is asked about again after this.
const BAD: Duration = Duration::from_secs(120);
/// Videos remembered.
const MANY: usize = 60;
/// Files nobody read for this long go; sooner, the oldest first, when all together hold more than this.
const IDLE: Duration = Duration::from_secs(10 * 60);
const HOLD: u64 = 300_000_000;

/// Who reads: a file being saved is read far ahead of the one that plays, so each has its own.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub enum Side { Play, Save }

/// A video looked up.
struct Known {
    at: Instant,
    video: Video,
    /// (none of a live stream's: it isn't a file)
    formats: Vec<Format>,
    live: bool,
}

impl Known {
    fn stale(&self) -> bool { self.at.elapsed() > if self.formats.is_empty() && !self.live { BAD } else { GOOD } }
}

/// One look-up at a time for each video; whoever else wants it waits for the same one.
#[derive(Default)]
struct Look {
    known: tokio::sync::Mutex<Option<Arc<Known>>>,
    /// the language and country it was first asked for in
    words: Mutex<(String, String)>,
}

pub struct Deliver {
    tokens: Tokens,
    pub http: reqwest::Client,
    videos: Mutex<HashMap<String, (Instant, Arc<Look>)>>,
    /// the files being read: by video, format and reader
    tracks: Mutex<HashMap<(String, FormatId, Side), (Instant, Arc<Track>)>>,
    /// live streams watched
    shows: Mutex<HashMap<String, (Instant, Arc<Show>)>>,
}

/// What the files ask of the look-up. (Weak: they are held by it.)
struct Page(Weak<Deliver>);

impl Source for Page {
    fn setup(&self, video: &str, why: Why, not: &str) -> BoxFuture<'static, Result<Start, String>> {
        let (me, video, not) = (self.0.clone(), video.to_owned(), not.to_owned());
        Box::pin(async move {
            let me = me.upgrade().ok_or("closing")?;
            let k = me.look(&video, None, why, &not).await?;
            let v = &k.video;
            if k.formats.is_empty() && !k.live { return Err("not playable".into()); }
            Ok(Start {
                setup: Setup {
                    url: v.url.clone(),
                    ustreamer: unbase64(&v.ustreamer),
                    client_name: v.client,
                    client_version: v.version.clone(),
                    os_name: "Windows".into(),
                    os_version: "10.0".into(),
                    hl: "en_US".into(),
                    po_token: unbase64(&v.token),
                    cpn: nonce(),
                },
                user_agent: v.user_agent.clone(),
            })
        })
    }

    fn token(&self, video: &str, refused: bool) -> BoxFuture<'static, Option<Vec<u8>>> {
        let (me, video) = (self.0.clone(), video.to_owned());
        Box::pin(async move {
            let me = me.upgrade()?;
            if refused { me.tokens.refused().await; }
            match me.tokens.mint(&video).await {
                Ok(t) => Some(unbase64(&t)).filter(|t| !t.is_empty()),
                Err(e) => { eprintln!("[sabr] {video}: no token: {e}"); None }
            }
        })
    }
}

/// A playback's own name, 16 of YouTube's 64 letters.
fn nonce() -> String {
    const LETTERS: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    let mut b = [0u8; 16];
    getrandom::getrandom(&mut b).expect("random bytes");
    b.iter().map(|x| LETTERS[usize::from(x & 63)] as char).collect()
}

fn is_id(s: &str) -> bool { s.len() == 11 && s.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-') }

fn text(status: StatusCode, s: impl Into<Bytes>) -> Answer {
    let mut a = Response::new(full(s));
    *a.status_mut() = status;
    a
}

fn params(query: &str) -> HashMap<String, String> { url::form_urlencoded::parse(query.as_bytes()).into_owned().collect() }

/// The formats that can be read as files: those whose size is known.
fn formats(answer: &Value) -> Vec<Format> {
    let num = |v: &Value| v.as_u64().or_else(|| v.as_str().and_then(|s| s.parse().ok()));
    let small = |v: &Value| num(v).and_then(|n| i32::try_from(n).ok()).unwrap_or(0);
    let all = answer["streamingData"]["adaptiveFormats"].as_array();
    all.into_iter().flatten().filter_map(|f| {
        let mime = f["mimeType"].as_str()?.to_owned();
        let xtags = f["xtags"].as_str().unwrap_or_default().to_owned();
        Some(Format {
            sound: mime.starts_with("audio/"),
            // (neither the steady volume nor the voice boost copy of a sound is it)
            original: f["audioTrack"]["audioIsDefault"].as_bool().unwrap_or(xtags.is_empty()) && f["isDrc"] != true && f["isVb"] != true,
            hdr: f["qualityLabel"].as_str().is_some_and(|q| q.contains("HDR")),
            id: FormatId { itag: small(&f["itag"]), lmt: num(&f["lastModified"]).unwrap_or(0), xtags },
            mime,
            width: small(&f["width"]),
            height: small(&f["height"]),
            bitrate: num(&f["bitrate"]).unwrap_or(u64::MAX),
            ms: num(&f["approxDurationMs"]).and_then(|n| i64::try_from(n).ok()).unwrap_or(0),
            size: num(&f["contentLength"]).filter(|n| *n > 0)?,
        })
    }).collect()
}

/// A format by itag and xtags; without xtags the original sound (YouTube lists the dubbed ones under the same itag).
fn pick<'a>(formats: &'a [Format], itag: i32, xtags: &str) -> Option<&'a Format> {
    let same = || formats.iter().filter(move |f| f.id.itag == itag);
    if !xtags.is_empty() { return same().find(|f| f.id.xtags == xtags); }
    same().find(|f| f.id.xtags.is_empty()).or_else(|| same().find(|f| f.original)).or_else(|| same().next())
}

/// What goes along with a format: the thinnest one of the other kind (sound in the video's own language).
fn thinnest(formats: &[Format], sound: bool) -> Option<FormatId> {
    formats.iter().filter(|f| f.sound == sound && (!sound || f.original)).min_by_key(|f| f.bitrate).map(|f| f.id.clone())
}

/// `bytes=a-b` of a file of `size` bytes: the first and the last byte. None: past the end.
fn range(asked: Option<&str>, size: u64) -> Option<(u64, u64)> {
    let last = size.checked_sub(1)?;
    let Some((a, b)) = asked.and_then(|r| r.trim().strip_prefix("bytes=")).and_then(|r| r.split_once('-')) else { return Some((0, last)) };
    match (a.parse::<u64>(), b.parse::<u64>()) {
        (Ok(a), b) => { let b = b.unwrap_or(last).min(last); (a <= b).then_some((a, b)) }
        (Err(_), Ok(n)) if a.is_empty() && n > 0 => Some((size.saturating_sub(n), last)),
        _ => Some((0, last)),
    }
}

/// `first`, then the file on to `end`, as it comes.
fn stream(track: Arc<Track>, first: Bytes, start: u64, end: u64) -> Body {
    let parts = futures_util::stream::unfold(Some((Some(first), start)), move |state| {
        let track = track.clone();
        async move {
            let (ready, at) = state?;
            if at > end { return None; }
            let b = match ready {
                Some(b) => b,
                None => match track.read(at).await {
                    Ok(b) => b,
                    Err(e) => return Some((Err(Failure::from(e)), None)),
                },
            };
            let left = usize::try_from(end - at + 1).unwrap_or(usize::MAX);
            let b = if b.len() > left { b.slice(..left) } else { b };
            let next = at + b.len() as u64;
            Some((Ok(Frame::data(b)), Some((None, next))))
        }
    });
    flow(parts)
}

/// A body of parts that come one after another.
pub fn flow(parts: impl futures_util::Stream<Item = Result<Frame<Bytes>, Failure>> + Send + 'static) -> Body {
    BodyExt::boxed(StreamBody::new(Shared(Mutex::new(Box::pin(parts)))))
}

/// The body hyper takes is shared between threads; its stream is only ever asked by one.
struct Shared<S>(Mutex<std::pin::Pin<Box<S>>>);

impl<S: futures_util::Stream> futures_util::Stream for Shared<S> {
    type Item = S::Item;
    fn poll_next(mut self: std::pin::Pin<&mut Self>, cx: &mut std::task::Context<'_>) -> std::task::Poll<Option<S::Item>> {
        self.0.get_mut().unwrap_or_else(PoisonError::into_inner).as_mut().poll_next(cx)
    }
}

impl Deliver {
    pub fn new(place: &Place) -> Arc<Self> {
        let http = reqwest::Client::builder()
            .connect_timeout(Duration::from_secs(10))
            .pool_idle_timeout(Duration::from_secs(60))
            .build()
            .unwrap_or_default();
        Arc::new(Self {
            tokens: Tokens::new(place.files.clone(), place.data.join("player"), http.clone()),
            http,
            videos: Mutex::default(),
            tracks: Mutex::default(),
            shows: Mutex::default(),
        })
    }

    /// A video as YouTube's page answers it. `words`: the language and country asked for, when it is a new question;
    /// `not`: the address that no longer serves (picture and sound find that out together: the second one gets the new one).
    async fn look(&self, id: &str, words: Option<(&str, &str)>, why: Why, not: &str) -> Result<Arc<Known>, String> {
        let look = {
            let mut all = self.videos.lock().unwrap_or_else(PoisonError::into_inner);
            if all.len() >= MANY && !all.contains_key(id)
                && let Some(old) = all.iter().min_by_key(|(_, v)| v.0).map(|(k, _)| k.clone())
            {
                all.remove(&old);
            }
            let v = all.entry(id.to_owned()).or_insert_with(|| (Instant::now(), Arc::default()));
            v.0 = Instant::now();
            v.1.clone()
        };
        let (hl, gl) = {
            let mut w = look.words.lock().unwrap_or_else(PoisonError::into_inner);
            if let Some((hl, gl)) = words { *w = (hl.to_owned(), gl.to_owned()); }
            if w.0.is_empty() { ("en".to_owned(), "US".to_owned()) } else { w.clone() }
        };
        let mut known = look.known.lock().await;
        let again = known.is_some();
        if let Some(k) = known.as_ref() {
            let good = why == Why::First || ((k.live || !k.formats.is_empty()) && k.video.url != not);
            if good && !k.stale() { return Ok(k.clone()); }
        }
        let video = self.tokens.video(id, &hl, &gl, again, why == Why::TurnedDown).await?;
        let formats = if video.url.is_empty() { Vec::new() } else { formats(&video.answer) };
        let k = Arc::new(Known { at: Instant::now(), live: is_live(&video.url), video, formats });
        *known = Some(k.clone());
        Ok(k)
    }

    /// The file of a format, for one reader; the same one as long as it is read.
    fn file(self: &Arc<Self>, video: &str, k: &Known, f: &Format, side: Side) -> Arc<Track> {
        let mut all = self.tracks.lock().unwrap_or_else(PoisonError::into_inner);
        let t = all.entry((video.to_owned(), f.id.clone(), side)).or_insert_with(|| {
            let source = Arc::new(Page(Arc::downgrade(self)));
            (Instant::now(), Track::new(video, f.clone(), thinnest(&k.formats, !f.sound), self.http.clone(), source))
        });
        t.0 = Instant::now();
        t.1.clone()
    }

    /// Gives back what nobody reads any more.
    fn sweep(&self) {
        self.shows.lock().unwrap_or_else(PoisonError::into_inner).retain(|_, (at, _)| at.elapsed() < IDLE);
        let mut all = self.tracks.lock().unwrap_or_else(PoisonError::into_inner);
        let mut by_age: Vec<_> = all.iter().map(|(k, (at, t))| (*at, k.clone(), t.size_held())).collect();
        by_age.sort_by_key(|x| x.0);
        let mut held: u64 = by_age.iter().map(|x| x.2).sum();
        for (at, key, size) in by_age {
            // (one being read now stays, whatever it holds)
            if at.elapsed() > IDLE || (held > HOLD && at.elapsed() > Duration::from_secs(60)) {
                if let Some((_, t)) = all.remove(&key) { t.close(); }
                held -= size;
            }
        }
    }

    /// The player answer, its formats' addresses on this server.
    pub async fn page(&self, id: &str, hl: &str, gl: &str, fresh: bool) -> Result<Value, String> {
        let k = self.look(id, Some((hl, gl)), if fresh { Why::Aged } else { Why::First }, "").await?;
        Ok(if k.formats.is_empty() {
            json!({ "playabilityStatus": k.video.answer.get("playabilityStatus").cloned().unwrap_or_else(|| json!({ "status": "ERROR" })) })
        } else {
            let mut a = k.video.answer.clone();
            if let Some(sd) = a["streamingData"].as_object_mut() {
                sd.remove("formats");               // the ones with sound and picture in one have no SABR
                if let Some(all) = sd.get_mut("adaptiveFormats").and_then(Value::as_array_mut) {
                    all.retain(|f| f["contentLength"].is_string());
                    for f in all {
                        let mut at = url::form_urlencoded::Serializer::for_suffix(String::from("/companion/sabr?"), "/companion/sabr?".len());
                        at.append_pair("v", id).append_pair("itag", &f["itag"].to_string());
                        if let Some(x) = f["xtags"].as_str() { at.append_pair("xtags", x); }
                        f["url"] = at.finish().into();
                    }
                }
            }
            a
        })
    }

    async fn prepare(&self, q: &HashMap<String, String>) -> Answer {
        let get = |k: &str, or: &str| q.get(k).filter(|v| !v.is_empty()).map_or(or.to_owned(), Clone::clone);
        let id = get("v", "");
        if !is_id(&id) { return text(StatusCode::BAD_REQUEST, "bad id"); }
        let answer = match self.page(&id, &get("hl", "en"), &get("gl", "US"), get("fresh", "") == "1").await {
            Ok(a) => a,
            Err(e) => return text(StatusCode::BAD_GATEWAY, e),
        };
        let mut a = text(StatusCode::OK, answer.to_string());
        a.headers_mut().insert(CONTENT_TYPE, HeaderValue::from_static("application/json"));
        a
    }

    /// A range of a format.
    pub async fn track(self: &Arc<Self>, query: &str, asked: Option<&str>, side: Side) -> Answer {
        let q = params(query);
        let id = q.get("v").map_or("", String::as_str);
        let Some(itag) = q.get("itag").and_then(|i| i.parse().ok()).filter(|_| is_id(id)) else { return text(StatusCode::BAD_REQUEST, "bad request") };
        let k = match self.look(id, None, Why::First, "").await {
            Ok(k) => k,
            Err(e) => return text(StatusCode::BAD_GATEWAY, e),
        };
        let Some(f) = pick(&k.formats, itag, q.get("xtags").map_or("", String::as_str)) else { return text(StatusCode::NOT_FOUND, "no such format") };
        let Some((start, end)) = range(asked, f.size) else {
            let mut a = text(StatusCode::RANGE_NOT_SATISFIABLE, "");
            if let Ok(v) = HeaderValue::from_str(&format!("bytes */{}", f.size)) { a.headers_mut().insert(CONTENT_RANGE, v); }
            return a;
        };
        let file = self.file(id, &k, f, side);
        // its first bytes before the answer, so a video that won't play says so
        let first = match file.read(start).await {
            Ok(b) => b,
            Err(e) => return text(StatusCode::BAD_GATEWAY, e),
        };
        let mut a = Response::new(stream(file, first, start, end));
        if asked.is_some() { *a.status_mut() = StatusCode::PARTIAL_CONTENT; }
        let h = a.headers_mut();
        let mut put = |k: hyper::header::HeaderName, v: &str| if let Ok(v) = HeaderValue::from_str(v) { h.insert(k, v); };
        put(CONTENT_TYPE, f.mime.split(';').next().unwrap_or("application/octet-stream"));
        put(CONTENT_LENGTH, &(end - start + 1).to_string());
        put(ACCEPT_RANGES, "bytes");
        put(CACHE_CONTROL, "private, max-age=3600");
        if asked.is_some() { put(CONTENT_RANGE, &format!("bytes {start}-{end}/{}", f.size)); }
        a
    }

    /// A live stream as HLS.
    async fn live(self: &Arc<Self>, part: &str, q: &HashMap<String, String>) -> Answer {
        let id = q.get("v").map_or("", String::as_str);
        if !is_id(id) { return text(StatusCode::BAD_REQUEST, "bad id"); }
        let had = self.shows.lock().unwrap_or_else(PoisonError::into_inner).get_mut(id).map(|(at, s)| { *at = Instant::now(); s.clone() });
        let show = if let Some(s) = had { s } else {
            let k = match self.look(id, None, Why::First, "").await {
                Ok(k) if k.live => k,
                Ok(_) => return text(StatusCode::NOT_FOUND, "not a live stream"),
                Err(e) => return text(StatusCode::BAD_GATEWAY, e),
            };
            let Some(new) = Show::new(id, &k.video.answer, self.http.clone(), Arc::new(Page(Arc::downgrade(self)))) else { return text(StatusCode::NOT_FOUND, "no mp4 formats") };
            // (two may have come here at once: the first one's stays)
            self.shows.lock().unwrap_or_else(PoisonError::into_inner).entry(id.to_owned()).or_insert_with(|| (Instant::now(), new)).1.clone()
        };
        let (status, kind, b) = show.answer(part, q).await;
        let mut a = text(StatusCode::from_u16(status).unwrap_or(StatusCode::BAD_GATEWAY), b);
        a.headers_mut().insert(CONTENT_TYPE, HeaderValue::from_static(kind));
        a.headers_mut().insert(CACHE_CONTROL, HeaderValue::from_static(if part == "seg.mp4" && status == 200 { "private, max-age=3600" } else { "no-cache" }));
        a
    }

    async fn caption(&self, q: &HashMap<String, String>) -> Answer {
        let at = |k| q.get(k).map_or("", String::as_str);
        match self.words(at("v"), at("u")).await {
            Ok((kind, b)) => {
                let mut a = text(StatusCode::OK, b);
                a.headers_mut().insert(CONTENT_TYPE, kind.unwrap_or_else(|| HeaderValue::from_static("text/plain")));
                a
            }
            Err(e) => text(StatusCode::BAD_GATEWAY, e),
        }
    }

    /// A caption file whose address wants a token. An empty answer: the token was turned down, so another one.
    pub async fn words(&self, id: &str, at: &str) -> Result<(Option<HeaderValue>, Bytes), String> {
        let at = url::Url::parse(at).ok()
            .filter(|u| u.scheme() == "https" && u.host_str() == Some("www.youtube.com") && u.path() == "/api/timedtext" && is_id(id)).ok_or("bad address")?;
        for _ in 0..4 {
            let token = self.tokens.mint(id).await?;
            let mut u = at.clone();
            u.query_pairs_mut().append_pair("potc", "1").append_pair("pot", &token).append_pair("c", "WEB").append_pair("cver", "2.20261119.01.00");
            let r = self.http.get(u).header("Origin", "https://www.youtube.com").header("Referer", format!("https://www.youtube.com/watch?v={id}"));
            let r = r.timeout(Duration::from_secs(20)).send().await.map_err(|_| "no answer")?;
            if !r.status().is_success() { return Err(format!("YouTube answered {}", r.status().as_u16())); }
            let kind = r.headers().get(CONTENT_TYPE).cloned();
            let b = r.bytes().await.unwrap_or_default();
            if b.len() > 60 { return Ok((kind, b)); }
            self.tokens.refused().await;
        }
        Err("captions turned down".into())
    }

    async fn answer(self: Arc<Self>, r: Request<Incoming>, host: &str) -> Answer {
        // by its number only: a web site's name made to lead here is another host
        if r.headers().get(HOST).and_then(|v| v.to_str().ok()) != Some(host) { return text(StatusCode::FORBIDDEN, ""); }
        let query = r.uri().query().unwrap_or("");
        match r.uri().path() {
            "/health" => text(StatusCode::OK, "{\"ok\":true}"),
            "/prepare" => self.prepare(&params(query)).await,
            "/track" => self.track(query, r.headers().get(RANGE).and_then(|v| v.to_str().ok()), Side::Save).await,
            "/caption" => self.caption(&params(query)).await,
            p => match p.strip_prefix("/live/") {
                Some(part) => self.live(part, &params(query)).await,
                None => text(StatusCode::NOT_FOUND, ""),
            },
        }
    }

    /// For the engine until now, at a port of its own.
    pub async fn run(self: Arc<Self>, on: TcpListener) -> std::io::Result<()> {
        on.set_nonblocking(true)?;
        let on = tokio::net::TcpListener::from_std(on)?;
        let host: Arc<str> = on.local_addr()?.to_string().into();
        let me = self.clone();
        tokio::spawn(async move {
            loop {
                tokio::time::sleep(Duration::from_secs(60)).await;
                me.sweep();
            }
        });
        loop {
            let (socket, _) = on.accept().await?;
            let (me, host) = (self.clone(), host.clone());
            tokio::spawn(async move {
                let answer = hyper::service::service_fn(move |r| {
                    let (me, host) = (me.clone(), host.clone());
                    async move { Ok::<_, Infallible>(me.answer(r, &host).await) }
                });
                let _ = hyper::server::conn::http1::Builder::new().serve_connection(TokioIo::new(socket), answer).await;
            });
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ranges_as_players_ask_them() {
        assert_eq!(range(None, 100), Some((0, 99)));
        assert_eq!(range(Some("bytes=10-19"), 100), Some((10, 19)));
        assert_eq!(range(Some("bytes=10-"), 100), Some((10, 99)));
        assert_eq!(range(Some("bytes=90-500"), 100), Some((90, 99)));
        assert_eq!(range(Some("bytes=-5"), 100), Some((95, 99)));
        assert_eq!(range(Some("bytes=100-"), 100), None);
        assert_eq!(range(None, 0), None);
    }

    #[test]
    fn without_a_language_the_original_sound() {
        let f = |itag, x: &str, original| Format { id: FormatId { itag, lmt: 0, xtags: x.into() }, original, ..Format::default() };
        let all = [f(140, "dub", false), f(140, "own", true), f(251, "", true)];
        let name = |itag, x: &str| pick(&all, itag, x).map(|f| f.id.xtags.as_str());
        assert_eq!(name(140, ""), Some("own"));
        assert_eq!(name(140, "dub"), Some("dub"));
        assert_eq!(name(140, "none"), None);
        assert_eq!(name(251, ""), Some(""));
    }

    #[test]
    fn formats_as_the_player_answer_lists_them() {
        let a = json!({ "streamingData": { "adaptiveFormats": [
            { "itag": 140, "mimeType": "audio/mp4; codecs=\"mp4a.40.2\"", "lastModified": "17", "contentLength": "900", "approxDurationMs": "1000", "bitrate": 130000 },
            { "itag": 299, "mimeType": "video/mp4", "contentLength": "5000", "qualityLabel": "1080p60 HDR", "width": 1920, "height": 1080, "bitrate": 900000 },
            { "itag": 160, "mimeType": "video/mp4", "contentLength": "100", "bitrate": 90000 },
            { "itag": 300, "mimeType": "video/mp4" },
        ] } });
        let f = formats(&a);
        assert_eq!(f.len(), 3);
        assert_eq!((f[0].id.itag, f[0].size, f[0].id.lmt, f[0].sound, f[0].original), (140, 900, 17, true, true));
        assert!(f[1].hdr && !f[1].sound);
        assert_eq!(thinnest(&f, false).map(|i| i.itag), Some(160));
    }
}
