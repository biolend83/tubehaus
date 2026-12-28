//! A live stream. It has no file to lay pieces into: YouTube sends numbered pieces at the live edge, each with its own
//! header in front. The newest are kept here and listed as HLS, which every player reads: one conversation for each
//! picture somebody watches, and the sound that comes with it. server/sabr/sabr.mjs does the same for the server.
use std::collections::{HashMap, VecDeque};
use std::fmt::Write;
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use std::time::Duration;

use bytes::{Bytes, BytesMut};
use futures_util::StreamExt;
use futures_util::future::BoxFuture;
use serde_json::Value;
use tokio::sync::Notify;
use tokio::time::{Instant, sleep, sleep_until, timeout, timeout_at};

use crate::log::log;
use crate::sabr::{Event, FormatId, Parts, Piece, PlayerState, Session, Tracks};
use crate::track::{HELD, SELDOM, Source, Start, Why, post};

/// The moment that means "what is on air now", as YouTube's own player says it (JavaScript's biggest whole number).
const ON_AIR: i64 = (1 << 53) - 1;
/// Pieces kept, and how many a player is given to start with.
const KEEP: usize = 60;
const FEW: usize = 3;
/// Nobody watches: the conversation ends.
const LEFT_ALONE: Duration = Duration::from_secs(60);
/// YouTube holds an answer back until the next piece is made.
const SILENT: Duration = Duration::from_secs(25);
/// Between two questions, at least, when the last answer brought nothing new. Else straight on, as YouTube's own player:
/// it holds the answer back until the next piece is made.
const PACE: Duration = Duration::from_secs(1);
/// Failures in a row before it is given up, and for how long.
const TRIES: u32 = 6;
const GIVEN_UP: Duration = Duration::from_secs(30);

/// Whether a streaming address is a live stream's.
pub fn is_live(url: &str) -> bool { url.contains("source=yt_live_broadcast") || url.contains("source=yt_premiere_broadcast") }

struct Segment { number: i64, start_ms: i64, ms: i64, bytes: Bytes }

#[derive(Default)]
struct State {
    /// a piece's header: the same for all of them
    init: Option<Bytes>,
    pieces: VecDeque<Segment>,
    used: Option<Instant>,
    running: bool,
    fails: u32,
    failed: Option<Instant>,
}

/// One picture size, or the sound.
struct Line { id: FormatId, mime: String, codecs: String, width: i32, height: i32, fps: i64, bitrate: i64, state: Mutex<State> }

impl Line {
    fn state(&self) -> MutexGuard<'_, State> { self.state.lock().unwrap_or_else(PoisonError::into_inner) }

    fn watched(&self) -> bool { self.state().used.is_some_and(|t| t.elapsed() < LEFT_ALONE) }

    /// A whole piece. Its header says when it starts but not how long it is: the next one's start tells.
    fn push(&self, p: &Piece, bytes: Bytes, usual: i64) {
        let (init, media) = split(&bytes);
        let mut s = self.state();
        if s.init.is_none() { s.init = init; }
        if p.init { return; }
        let mut ms = usual;
        if let Some(last) = s.pieces.back_mut() {
            if p.number <= last.number { return; }          // two conversations bring the same sound
            if p.number == last.number + 1 && p.start_ms > last.start_ms { last.ms = p.start_ms - last.start_ms; }
            ms = last.ms;
        }
        s.pieces.push_back(Segment { number: p.number, start_ms: p.start_ms, ms, bytes: media });
        if s.pieces.len() > KEEP { s.pieces.pop_front(); }
        s.fails = 0;
    }
}

/// An MP4 piece's own header (ftyp, moov), and its media.
fn split(b: &Bytes) -> (Option<Bytes>, Bytes) {
    let mut at = 0;
    while let Some(head) = b.get(at..at + 8) {
        if matches!(&head[4..], b"moof" | b"styp" | b"sidx" | b"emsg" | b"prft") { break; }
        let size = match u32::from_be_bytes([head[0], head[1], head[2], head[3]]) {
            1 => b.get(at + 8..at + 16).and_then(|x| <[u8; 8]>::try_from(x).ok()).map_or(0, u64::from_be_bytes),
            n => u64::from(n),
        };
        let Some(next) = usize::try_from(size).ok().filter(|n| *n >= 8).and_then(|n| at.checked_add(n)) else { return (None, b.clone()) };
        at = next;
    }
    if at == 0 || at >= b.len() { return (None, b.clone()); }
    // (a copy: it is kept long after its piece)
    (Some(Bytes::copy_from_slice(&b[..at])), b.slice(at..))
}

/// What goes back: the status, the kind, the bytes.
pub type Reply = (u16, &'static str, Bytes);

fn no(status: u16, says: &str) -> Reply { (status, "text/plain", Bytes::from(says.to_owned())) }

fn list(text: String) -> Reply { (200, "application/vnd.apple.mpegurl", Bytes::from(text)) }

pub struct Show {
    video: String,
    /// the smallest first
    pictures: Vec<Line>,
    sound: Line,
    /// how long a piece usually is
    usual: i64,
    http: reqwest::Client,
    source: Arc<dyn Source>,
    news: Notify,
}

impl Show {
    /// From the player answer: H.264 and AAC, which every player's HLS takes.
    pub fn new(video: &str, answer: &Value, http: reqwest::Client, source: Arc<dyn Source>) -> Option<Arc<Self>> {
        let num = |v: &Value| v.as_i64().or_else(|| v.as_str()?.parse().ok()).unwrap_or(0);
        let small = |v: &Value| i32::try_from(num(v)).unwrap_or(0);
        let all = answer["streamingData"]["adaptiveFormats"].as_array()?;
        let (mut pictures, mut sound): (Vec<Line>, Option<Line>) = (Vec::new(), None);
        for f in all {
            let mime = f["mimeType"].as_str().unwrap_or_default();
            let codecs = mime.split_once("codecs=\"").and_then(|(_, c)| c.split_once('"')).map_or("", |c| c.0);
            let line = Line {
                id: FormatId { itag: small(&f["itag"]), lmt: u64::try_from(num(&f["lastModified"])).unwrap_or(0), xtags: f["xtags"].as_str().unwrap_or_default().to_owned() },
                mime: mime.split(';').next().unwrap_or_default().to_owned(),
                codecs: codecs.to_owned(),
                width: small(&f["width"]),
                height: small(&f["height"]),
                fps: num(&f["fps"]).max(1),
                bitrate: num(&f["bitrate"]),
                state: Mutex::default(),
            };
            if line.mime == "audio/mp4" && codecs.starts_with("mp4a") {
                if sound.as_ref().is_none_or(|s| s.bitrate < line.bitrate) { sound = Some(line); }
            } else if line.mime == "video/mp4" && codecs.starts_with("avc1") && line.height > 0 {
                pictures.push(line);
            }
        }
        // the best one of each height
        pictures.sort_by_key(|l| (l.height, -l.bitrate));
        pictures.dedup_by_key(|l| l.height);
        let usual = all.iter().map(|f| num(&f["targetDurationSec"])).find(|n| *n > 0).unwrap_or(5) * 1000;
        if pictures.is_empty() { return None; }
        Some(Arc::new(Self { video: video.to_owned(), pictures, sound: sound?, usual, http, source, news: Notify::new() }))
    }

    /// master.m3u8, media.m3u8?itag=, seg.mp4?itag=&s=<number | init>
    pub async fn answer(self: &Arc<Self>, part: &str, q: &HashMap<String, String>) -> Reply {
        if part == "master.m3u8" { return list(self.master()); }
        let itag = q.get("itag").and_then(|i| i.parse::<i32>().ok()).unwrap_or(0);
        let Some(line) = self.pictures.iter().chain([&self.sound]).find(|l| l.id.itag == itag) else { return no(404, "no such format") };
        line.state().used = Some(Instant::now());
        self.start(itag);
        match part {
            "media.m3u8" => {
                if !self.ready(line, |s| s.init.is_some() && s.pieces.len() >= FEW).await && line.state().pieces.is_empty() { return no(502, "no live pieces yet"); }
                list(self.media(line))
            }
            "seg.mp4" => {
                let want = q.get("s").map_or("", String::as_str);
                let number = want.parse::<i64>().ok();
                self.ready(line, |s| match number { None => s.init.is_some(), Some(n) => s.pieces.back().is_some_and(|p| p.number >= n) }).await;
                let s = line.state();
                let found = match number { None => s.init.clone(), Some(n) => s.pieces.iter().find(|p| p.number == n).map(|p| p.bytes.clone()) };
                found.map_or_else(|| no(404, "gone"), |b| (200, if line.height > 0 { "video/mp4" } else { "audio/mp4" }, b))
            }
            _ => no(404, ""),
        }
    }

    /// (asked for at the video's own address: the others are named in full)
    fn master(&self) -> String {
        let (v, a) = (&self.video, &self.sound);
        let mut out = format!("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-INDEPENDENT-SEGMENTS\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",NAME=\"audio\",DEFAULT=YES,AUTOSELECT=YES,URI=\"/api/p/live/sabr/media.m3u8?v={v}&itag={}\"\n", a.id.itag);
        for l in &self.pictures {
            let _ = write!(out, "#EXT-X-STREAM-INF:BANDWIDTH={},RESOLUTION={}x{},FRAME-RATE={},CODECS=\"{},{}\",AUDIO=\"a\"\n/api/p/live/sabr/media.m3u8?v={v}&itag={}\n",
                l.bitrate + a.bitrate, l.width, l.height, l.fps, l.codecs, a.codecs, l.id.itag);
        }
        out
    }

    fn media(&self, line: &Line) -> String {
        let (v, itag, s) = (&self.video, line.id.itag, line.state());
        let longest = s.pieces.iter().map(|p| p.ms).max().unwrap_or(self.usual);
        let mut out = format!("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:{}\n#EXT-X-MEDIA-SEQUENCE:{}\n#EXT-X-MAP:URI=\"seg.mp4?v={v}&itag={itag}&s=init\"\n",
            (longest + 999) / 1000, s.pieces.front().map_or(0, |p| p.number));
        for p in &s.pieces {
            let _ = write!(out, "#EXTINF:{}.{:03},\nseg.mp4?v={v}&itag={itag}&s={}\n", p.ms / 1000, p.ms % 1000, p.number);
        }
        out
    }

    /// Waits until `good`, up to the second a player gives up. False: it isn't.
    async fn ready(&self, line: &Line, good: impl Fn(&State) -> bool) -> bool {
        let last = Instant::now() + Duration::from_secs(25);
        loop {
            let news = self.news.notified();
            tokio::pin!(news);
            news.as_mut().enable();
            {
                let s = line.state();
                if good(&s) { return true; }
                if s.failed.is_some() { return false; }
            }
            if timeout_at(last, news).await.is_err() { return false; }
        }
    }

    /// Sees to it that `itag` comes in. The sound comes with any picture, else with the smallest.
    fn start(self: &Arc<Self>, itag: i32) {
        let at = match self.pictures.iter().position(|l| l.id.itag == itag) {
            Some(i) => i,
            None if self.pictures.iter().any(|l| l.state().running) => return,
            None => 0,
        };
        {
            let mut s = self.pictures[at].state();
            if s.running { return; }
            if let Some(t) = s.failed {
                if t.elapsed() < GIVEN_UP { return; }
                (s.failed, s.fails) = (None, 0);
            }
            s.running = true;
        }
        self.sound.state().failed = None;
        let me = self.clone();
        tokio::spawn(async move { me.run(at).await });
    }

    /// Whether a picture still has to come: somebody watches it, or listens and no other picture brings the sound.
    /// (After a change of quality the one before goes.)
    fn wanted(&self, line: &Line) -> bool {
        line.watched() || (self.sound.watched() && !self.pictures.iter().any(|l| l.id.itag != line.id.itag && l.watched() && l.state().running))
    }

    async fn run(self: Arc<Self>, at: usize) {
        let line = &self.pictures[at];
        loop {
            let r = self.talk(at).await;
            let watched = self.wanted(line);
            let again = {
                let mut s = line.state();
                match r {
                    Err(why) if watched => {
                        log!("[live] {} {}: {why}", self.video, line.id.itag);
                        s.fails += 1;
                        if s.fails >= TRIES { s.failed = Some(Instant::now()); }
                        s.failed.is_none().then_some(s.fails)
                    }
                    _ => None,
                }
            };
            if let Some(n) = again {
                sleep(Duration::from_secs(u64::from(n))).await;
                continue;
            }
            let failed = { let mut s = line.state(); s.running = false; s.failed };
            // the sound waits on this one, unless another picture brings it
            if failed.is_some() && !self.pictures.iter().any(|l| l.state().running) { self.sound.state().failed = failed; }
            self.news.notify_waiters();
            return;
        }
    }

    /// One conversation, until nobody watches.
    async fn talk(&self, at: usize) -> Result<(), String> {
        let line = &self.pictures[at];
        let (mut address, mut why, mut again, mut since) = (String::new(), Why::First, 0, Instant::now());
        loop {
            let Start { setup, user_agent } = self.source.setup(&self.video, why, &address).await?;
            address.clone_from(&setup.url);
            let mut talk = Talk { show: self, line, user_agent, token: None, refused: 0, open: HashMap::new(), ends: [None; 2], session: Session::new(setup) };
            talk.session.usual_ms = self.usual;
            (talk.session.audio, talk.session.video) = (vec![self.sound.id.clone()], vec![line.id.clone()]);
            if talk.session.setup.po_token.is_empty() { talk.token = Some(self.source.token(&self.video, false)); }
            match talk.run().await? {
                Some(w) => why = w,
                None => return Ok(()),
            }
            if since.elapsed() > SELDOM { again = 0; }
            (again, since) = (again + 1, Instant::now());
            if again > 4 { return Err("YouTube turned it down".into()); }
        }
    }
}

struct Talk<'a> {
    show: &'a Show,
    line: &'a Line,
    session: Session,
    user_agent: String,
    token: Option<BoxFuture<'static, Option<Vec<u8>>>>,
    refused: u32,
    /// pieces coming in
    open: HashMap<u64, (Piece, BytesMut)>,
    /// up to where the picture and the sound have come
    ends: [Option<i64>; 2],
}

impl Talk<'_> {
    /// None: nobody watches any more. Else why it has to start again.
    async fn run(mut self) -> Result<Option<Why>, String> {
        let (mut last, mut empty, mut lost) = (Instant::now() - PACE, 0, 0);
        loop {
            if !self.show.wanted(self.line) { return Ok(None); }
            let pause = Duration::from_millis(self.session.policy.backoff_ms.clamp(0, 10_000) as u64);
            let rest = if empty == 0 { Duration::ZERO } else { PACE };
            sleep_until((last + rest).max(Instant::now() + pause)).await;
            last = Instant::now();
            let before = self.ends;
            match self.ask().await {
                Ok(Some(w)) => return Ok(Some(w)),
                Ok(None) => lost = 0,
                Err(e) => {
                    lost += 1;
                    if lost > 5 { return Err(e); }
                    self.open.clear();
                    sleep(Duration::from_millis(400 << lost)).await;
                }
            }
            if self.ends == before { empty += 1 } else { empty = 0 }
            if empty > 30 { return Err("nothing new".into()); }
        }
    }

    async fn ask(&mut self) -> Result<Option<Why>, String> {
        if let Some(token) = &mut self.token
            && let Ok(got) = timeout(Duration::ZERO, token).await
        {
            self.token = None;
            if let Some(got) = got { self.session.setup.po_token = got; }
        }
        // from where both have come; at first, what is on air
        let position_ms = match self.ends { [Some(a), Some(b)] => a.min(b), [Some(a), None] | [None, Some(a)] => a, _ => ON_AIR };
        let state = PlayerState { position_ms, viewport: (self.line.width, self.line.height), height: self.line.height, tracks: Tracks::Both, ..PlayerState::default() };
        let (url, body) = (self.session.url(), self.session.request(&state));
        let r = post(&self.show.http, url, body, &self.user_agent).await?;
        match r.status().as_u16() {
            200..=299 => {}
            403 => return Ok(Some(Why::TurnedDown)),
            n => return Err(format!("YouTube answered {n}")),
        }
        let mut took = Duration::ZERO;
        self.session.begin();
        self.open.clear();
        let mut parts = Parts::default();
        let mut stream = r.bytes_stream();
        loop {
            let asked = Instant::now();
            let Some(b) = timeout(SILENT, stream.next()).await.map_err(|_| "the answer stopped")? else { break };
            took += Some(asked.elapsed()).filter(|t| *t < HELD).unwrap_or_default();
            parts.push(&b.map_err(|e| e.without_url().to_string())?);
            while let Some((kind, p)) = parts.next() {
                let Some(e) = self.session.part(kind, &p) else { continue };
                if let Some(w) = self.hear(e).await? { return Ok(Some(w)); }
            }
        }
        self.session.finish(took);
        Ok(None)
    }

    async fn hear(&mut self, e: Event) -> Result<Option<Why>, String> {
        match e {
            Event::Piece(n, p) => { self.open.insert(n, (p, BytesMut::new())); }
            Event::Bytes(n, b) => if let Some((_, all)) = self.open.get_mut(&n) { all.extend_from_slice(&b); },
            Event::Whole(n) => if let Some((p, all)) = self.open.remove(&n) {
                let (line, i) = if p.id.itag == self.line.id.itag { (self.line, 0) } else if p.id.itag == self.show.sound.id.itag { (&self.show.sound, 1) } else { return Ok(None) };
                if !p.init { self.ends[i] = Some(p.start_ms + p.duration_ms); }
                line.push(&p, all.freeze(), self.show.usual);
                self.show.news.notify_waiters();
            },
            Event::Protection(3) => {
                let refused = self.token.is_none() && !self.session.setup.po_token.is_empty();
                if refused { self.refused += 1; }
                if self.refused > 3 { return Err("the token was turned down".into()); }
                let wait = self.token.take().unwrap_or_else(|| self.show.source.token(&self.show.video, refused));
                self.session.setup.po_token = wait.await.ok_or("no token")?;
            }
            Event::Protection(2) if self.token.is_none() && self.session.setup.po_token.is_empty() => {
                self.token = Some(self.show.source.token(&self.show.video, false));
            }
            Event::Reload | Event::Error(..) => return Ok(Some(Why::Aged)),
            _ => {}
        }
        Ok(None)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    struct Nobody;
    impl Source for Nobody {
        fn setup(&self, _: &str, _: Why, _: &str) -> BoxFuture<'static, Result<Start, String>> { Box::pin(async { Err("no".into()) }) }
        fn token(&self, _: &str, _: bool) -> BoxFuture<'static, Option<Vec<u8>>> { Box::pin(async { None }) }
    }

    /// As a live stream's player answer lists them (December 2026): no sizes, no versions.
    fn show() -> Arc<Show> {
        let f = |itag: i32, mime: &str, h: i32, rate: i64| json!({ "itag": itag, "mimeType": mime, "width": h * 16 / 9, "height": h, "fps": 30, "bitrate": rate, "targetDurationSec": 5 });
        let a = json!({ "streamingData": { "adaptiveFormats": [
            f(137, "video/mp4; codecs=\"avc1.640028\"", 1080, 4_000_000), f(248, "video/webm; codecs=\"vp9\"", 1080, 3_000_000),
            f(136, "video/mp4; codecs=\"avc1.4D401F\"", 720, 2_000_000), json!({ "itag": 140, "mimeType": "audio/mp4; codecs=\"mp4a.40.2\"", "bitrate": 144_000 }),
        ] } });
        Show::new("dQw4w9WgXcQ", &a, reqwest::Client::new(), Arc::new(Nobody)).unwrap()
    }

    fn mp4(media: &[u8]) -> Bytes {
        let named = |name: &[u8; 4], b: &[u8]| [&(b.len() as u32 + 8).to_be_bytes()[..], name, b].concat();
        Bytes::from([named(b"ftyp", b"dash"), named(b"moov", &[7; 20]), named(b"moof", media)].concat())
    }

    #[test]
    fn the_pictures_a_player_can_choose_from() {
        let m = show().master();
        assert!(m.contains("BANDWIDTH=2144000,RESOLUTION=1280x720,FRAME-RATE=30,CODECS=\"avc1.4D401F,mp4a.40.2\",AUDIO=\"a\"\n/api/p/live/sabr/media.m3u8?v=dQw4w9WgXcQ&itag=136\n"));
        assert!(m.contains("itag=137") && m.contains("URI=\"/api/p/live/sabr/media.m3u8?v=dQw4w9WgXcQ&itag=140\"") && !m.contains("248"));
    }

    #[test]
    fn pieces_without_a_length_get_it_from_the_next() {
        let s = show();
        let p = |number, start_ms| Piece { number, start_ms, ..Piece::default() };
        // (the times of a real stream: a little more or less than five seconds)
        for (n, t) in [(5_108_217, 25_541_074_292), (5_108_218, 25_541_079_302), (5_108_218, 25_541_079_302), (5_108_219, 25_541_084_307)] { s.sound.push(&p(n, t), mp4(b"xy"), s.usual); }
        let m = s.media(&s.sound);
        assert!(m.contains("#EXT-X-TARGETDURATION:6\n#EXT-X-MEDIA-SEQUENCE:5108217\n"));
        assert!(m.contains("#EXTINF:5.010,\nseg.mp4?v=dQw4w9WgXcQ&itag=140&s=5108217\n#EXTINF:5.005,\nseg.mp4?v=dQw4w9WgXcQ&itag=140&s=5108218\n"));
        assert_eq!(m.matches("#EXTINF").count(), 3);
    }

    #[test]
    fn a_pieces_own_header_is_taken_off() {
        let (init, media) = split(&mp4(b"abc"));
        assert_eq!((init.unwrap().len(), &media[4..]), (12 + 28, &b"moofabc"[..]));
        let bare = Bytes::from_static(b"\0\0\0\x0bmoofabc");
        assert_eq!(split(&bare), (None, bare.clone()));
        let odd = Bytes::from_static(b"\0\0\0\x02????");
        assert_eq!(split(&odd), (None, odd.clone()));
    }

    #[test]
    fn live_addresses() {
        assert!(is_live("https://x/videoplayback?a=1&source=yt_live_broadcast&b") && !is_live("https://x/videoplayback?source=youtube"));
    }
}
