//! A video's bytes on their way to the player, from YouTube's stream servers. The page asks at /companion/videoplayback,
//! which is the stream's address at YouTube with its server's name as `host`.
use std::sync::Arc;
use std::time::{Duration, Instant};

use bytes::Bytes;
use futures_util::future::BoxFuture;
use hyper::StatusCode;
use hyper::body::Frame;
use hyper::header::{ACCEPT_RANGES, CONTENT_LENGTH, CONTENT_RANGE, CONTENT_TYPE, HeaderMap, HeaderValue, RANGE};
use reqwest::Response;
use serde_json::json;

use crate::deliver::flow;
use crate::serve::{Answer, full};
use crate::youtube::agent;

type Failure = Box<dyn std::error::Error + Send + Sync>;

/// YouTube sends a range of more than 10 MiB at about 30 Mbit/s and a smaller one as fast as it can: a larger one is asked
/// for in pieces of this size.
const PIECE: u64 = 10 << 20;
/// A server that can't be reached is given up on after this, one that has gone quiet after that.
const REACH: Duration = Duration::from_secs(8);
const QUIET: Duration = Duration::from_secs(20);
/// How long a connection is watched before it is called slow, and how little is left when it no longer matters.
const WATCH: Duration = Duration::from_secs(3);
const SLOW_LEFT: u64 = 1 << 20;
/// Slower than this many times the stream's own bitrate is slow, between these two (bytes a second).
const SLOW: f64 = 3.0;
const SLOW_LEAST: f64 = 256e3;
const SLOW_MOST: f64 = 3e6;
/// New connections for one answer, at most.
const AGAIN: u32 = 8;

/// New addresses for one question, at most.
const MOVES: u32 = 2;

/// Who knows where a stream is to be had. YouTube's addresses run out, and some are refused before that; the same file at
/// another address goes on at the same byte, so the player never hears of it.
pub trait Addresses: Send + Sync {
    /// Where this file is now, when something newer than `url` is known.
    fn current(&self, url: &str) -> Option<String>;
    /// `url` was refused from byte `from` on: the same file elsewhere. None: the player has to open the video again.
    fn refused(self: Arc<Self>, url: &str, from: u64) -> BoxFuture<'static, Option<String>>;
}

/// Which file is at an address, whoever it was given to: its format, when it was made, its length and its track. None: a
/// part of one.
pub fn file(url: &str) -> Option<[String; 4]> {
    if ["sq", "range"].iter().any(|k| arg(url, k).is_some()) { return None; }
    Some([arg(url, "itag")?, arg(url, "lmt")?, arg(url, "clen").unwrap_or_default(), arg(url, "xtags").unwrap_or_default()])
}

/// The same address, also when the page has written it anew.
pub fn same(a: &str, b: &str) -> bool {
    let plain = |u: &str| at_home(u).split_once('?').and_then(|(_, q)| address(q));
    a == b || plain(a).is_some_and(|x| Some(x) == plain(b))
}

pub struct Pipe { http: reqwest::Client }

/// One of an address's parameters.
pub fn arg(url: &str, name: &str) -> Option<String> {
    let query = url.split_once('?')?.1;
    url::form_urlencoded::parse(query.as_bytes()).find(|(k, v)| k == name && !v.is_empty()).map(|(_, v)| v.into_owned())
}

fn is_server(host: &str) -> bool {
    host.strip_suffix(".googlevideo.com").is_some_and(|h| h.split('.').all(|p| !p.is_empty() && p.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')))
}

/// The page's address of a stream as YouTube's own. None when it isn't one.
pub fn address(query: &str) -> Option<String> {
    let (mut host, mut rest) = (String::new(), url::form_urlencoded::Serializer::new(String::new()));
    for (k, v) in url::form_urlencoded::parse(query.as_bytes()) {
        if k == "host" { if host.is_empty() { host = v.into_owned(); } } else { rest.append_pair(&k, &v); }
    }
    is_server(&host).then(|| format!("https://{host}/videoplayback?{}", rest.finish()))
}

/// And YouTube's as the page's.
pub fn at_home(url: &str) -> String {
    let Some((host, query)) = url.strip_prefix("https://").and_then(|u| u.split_once('/')).and_then(|(h, p)| Some((h, p.split_once('?')?.1))) else { return url.to_owned() };
    format!("/companion/videoplayback?{query}&host={host}")
}

/// The same stream at its other servers: YouTube names them in the address (mn), the first being its own.
fn mirrors(url: &str) -> Vec<String> {
    let mut all = vec![url.to_owned()];
    let Some((host, path)) = url.strip_prefix("https://").and_then(|u| u.split_once('/')) else { return all };
    let Some((rack, own)) = host.strip_suffix(".googlevideo.com").and_then(|h| h.split_once("---")) else { return all };
    let others = arg(url, "mn").unwrap_or_default();
    all.extend(others.split(',').filter(|n| *n != own && n.starts_with("sn-")).map(|n| format!("{rack}---{n}.googlevideo.com"))
        .filter(|h| is_server(h)).take(2).map(|h| format!("https://{h}/{path}")));
    all
}

/// The least a stream may arrive at, in bytes a second: the player's buffer has to fill.
fn slow(url: &str) -> f64 {
    let n = |k| arg(url, k).and_then(|v| v.parse::<f64>().ok()).filter(|n| *n > 0.0 && n.is_finite());
    match (n("clen"), n("dur")) { (Some(size), Some(s)) => (SLOW * size / s).clamp(SLOW_LEAST, SLOW_MOST), _ => SLOW_LEAST }
}

/// `bytes=a-` and `bytes=a-b`.
fn ends(range: &str) -> Option<(u64, Option<u64>)> {
    let (a, b) = range.trim().strip_prefix("bytes=")?.split_once('-')?;
    let a = a.parse().ok()?;
    if b.is_empty() { return Some((a, None)); }
    b.parse().ok().filter(|b| *b >= a).map(|b| (a, Some(b)))
}

/// Which bytes an answer holds: the first, the last, and how many the whole file has.
fn held(r: &Response) -> Option<(u64, u64, u64)> {
    if r.status() == StatusCode::OK { return r.content_length().filter(|n| *n > 0).map(|n| (0, n - 1, n)); }
    if r.status() != StatusCode::PARTIAL_CONTENT { return None; }
    let (part, all) = r.headers().get(CONTENT_RANGE)?.to_str().ok()?.trim().strip_prefix("bytes ")?.split_once('/')?;
    let (a, b) = part.split_once('-')?;
    let (a, b, all) = (a.parse().ok()?, b.parse().ok()?, all.parse().ok()?);
    (a <= b && b < all).then_some((a, b, all))
}

fn says(status: StatusCode, what: &str) -> Answer {
    let mut a = Answer::new(full(json!({ "error": what }).to_string()));
    *a.status_mut() = status;
    a.headers_mut().insert(CONTENT_TYPE, HeaderValue::from_static("application/json; charset=utf-8"));
    a
}

/// A stream being passed on.
struct Run {
    pipe: Arc<Pipe>,
    url: String,
    home: Arc<dyn Addresses>,
    now: Option<Response>,
    /// the next byte the player is owed, the last one, and the last one of the piece being read
    at: u64,
    end: u64,
    piece: u64,
    /// what came in how long, since the connection was last judged; only waiting for YouTube counts, so a slow player
    /// doesn't look like a slow YouTube
    got: u64,
    waited: Duration,
    slow: f64,
    again: u32,
}

impl Run {
    fn anew(&mut self) { (self.got, self.waited) = (0, Duration::ZERO); }

    /// The bytes from `at` on, over a new request.
    async fn more(&mut self) -> Result<Response, Failure> {
        self.piece = self.end.min(self.at + PIECE - 1);
        let (mut tried, mut moved) = (0, 0);
        let r = loop {
            match self.pipe.open(&self.url, Some(&format!("bytes={}-{}", self.at, self.piece))).await {
                Ok(r) if r.status() == StatusCode::FORBIDDEN && moved < MOVES => {
                    moved += 1;
                    match self.home.clone().refused(&self.url, self.at).await { Some(u) => self.url = u, None => break r }
                }
                Ok(r) => break r,
                Err(e) if tried == 2 => return Err(e.into()),
                Err(_) => { tried += 1; tokio::time::sleep(Duration::from_millis(300 * tried)).await; }
            }
        };
        // only what starts where the player's bytes stopped goes on
        if r.status() == StatusCode::PARTIAL_CONTENT && held(&r).is_some_and(|h| h.0 == self.at) { return Ok(r); }
        Err(format!("answered {}, not bytes from {}", r.status().as_u16(), self.at).into())
    }

    async fn next(&mut self) -> Option<Result<Bytes, Failure>> {
        while self.at <= self.end {
            if self.now.is_none() {
                match self.more().await { Ok(r) => self.now = Some(r), Err(e) => return Some(Err(e)) }
                self.anew();
            }
            let Some(r) = self.now.as_mut() else { continue };
            let t = Instant::now();
            let got = tokio::time::timeout(QUIET, r.chunk()).await;
            self.waited += t.elapsed();
            let Ok(Ok(Some(mut b))) = got else {
                // cut short: on from here over a new connection
                self.now = None;
                self.again += 1;
                if self.again > AGAIN { return Some(Err("cut short".into())); }
                continue;
            };
            b.truncate(usize::try_from(self.end - self.at + 1).unwrap_or(usize::MAX));
            if b.is_empty() { continue; }
            self.at += b.len() as u64;
            self.got += b.len() as u64;
            if self.at > self.piece {
                self.now = None;
            } else if self.waited >= WATCH {
                let crawls = (self.got as f64) < self.slow * self.waited.as_secs_f64();
                if crawls && self.end + 1 - self.at >= SLOW_LEFT && self.again < AGAIN {
                    self.now = None;
                    self.again += 1;
                }
                self.anew();
            }
            return Some(Ok(b));
        }
        None
    }
}

impl Pipe {
    pub fn new() -> Arc<Self> {
        // (HTTP/1: a slow connection is left by asking again, which over HTTP/2 would be the same connection)
        let http = reqwest::Client::builder().http1_only().no_gzip().connect_timeout(REACH)
            .pool_idle_timeout(Duration::from_secs(50)).pool_max_idle_per_host(6).build().unwrap_or_default();
        Arc::new(Self { http })
    }

    /// Asks for a stream, at another of its servers when one can't be reached.
    async fn open(&self, url: &str, range: Option<&str>) -> Result<Response, String> {
        let who = agent(&arg(url, "c").unwrap_or_default());
        let mut why = String::new();
        for at in mirrors(url) {
            let mut r = self.http.get(at).header("User-Agent", who).header("Origin", "https://www.youtube.com").header("Referer", "https://www.youtube.com/");
            if let Some(x) = range { r = r.header(RANGE, x); }
            match tokio::time::timeout(QUIET, r.send()).await {
                Ok(Ok(r)) => return Ok(r),
                Ok(Err(e)) => { let there = !e.is_connect(); why = e.without_url().to_string(); if there { break; } }
                Err(_) => { why = "no answer".into(); break; }
            }
        }
        Err(why)
    }

    /// A small part of a stream, whole, with the answer's headers.
    pub async fn some(&self, url: &str, range: &str, wait: Duration) -> Result<(HeaderMap, Bytes), String> {
        let read = async {
            let r = self.open(url, Some(range)).await?;
            if !r.status().is_success() { return Err(format!("answered {}", r.status().as_u16())); }
            let head = r.headers().clone();
            Ok((head, r.bytes().await.map_err(|e| e.without_url().to_string())?))
        };
        tokio::time::timeout(wait, read).await.unwrap_or_else(|_| Err("no answer".into()))
    }

    /// The answer to the player. `url`: at YouTube.
    pub async fn send(self: &Arc<Self>, url: String, asked: Option<&str>, home: Arc<dyn Addresses>) -> Answer {
        // (with the range in the address itself there is nothing to go on with, nor to divide)
        let fixed = arg(&url, "range").is_some();
        let wants = asked.and_then(ends).filter(|_| !fixed);
        let long = wants.filter(|(a, b)| b.is_none_or(|b| b - a >= PIECE));
        let first = long.map(|(a, _)| format!("bytes={a}-{}", a.saturating_add(PIECE - 1)));
        let (mut url, mut moved) = (home.current(&url).unwrap_or(url), 0);
        let r = loop {
            match self.open(&url, first.as_deref().or(asked)).await {
                Ok(r) if r.status() == StatusCode::FORBIDDEN && moved < MOVES => {
                    moved += 1;
                    match home.clone().refused(&url, wants.map_or(0, |w| w.0)).await { Some(u) => url = u, None => break r }
                }
                Ok(r) => break r,
                Err(_) => return says(StatusCode::BAD_GATEWAY, "No connection to YouTube"),
            }
        };
        let status = r.status();
        if !status.is_success() {
            return says(status, &format!("YouTube answered {} for the stream", status.as_u16()));
        }
        let head = r.headers().clone();
        let has = held(&r).filter(|_| !fixed);
        let known = r.content_length();
        let mut a = if let Some((start, last, all)) = has {
            let end = if status == StatusCode::PARTIAL_CONTENT { long.map_or(last, |(_, b)| b.unwrap_or(u64::MAX).min(all - 1)) } else { last };
            let run = Run { pipe: self.clone(), slow: slow(&url), url, home, now: Some(r), at: start, end, piece: last, got: 0, waited: Duration::ZERO, again: 0 };
            let parts = futures_util::stream::unfold(Some(run), |run| async move {
                let mut run = run?;
                // (after a failure nothing more: the player sees it cut short, and asks again)
                match run.next().await? { Ok(b) => Some((Ok(Frame::data(b)), Some(run))), Err(e) => Some((Err(e), None)) }
            });
            let mut a = Answer::new(flow(parts));
            let h = a.headers_mut();
            h.insert(CONTENT_LENGTH, (end - start + 1).into());
            if status == StatusCode::PARTIAL_CONTENT && let Ok(v) = HeaderValue::from_str(&format!("bytes {start}-{end}/{all}")) { h.insert(CONTENT_RANGE, v); }
            a
        } else {
            let parts = futures_util::stream::unfold(Some(r), |r| async move {
                let mut r = r?;
                match r.chunk().await { Ok(b) => Some((Ok(Frame::data(b?)), Some(r))), Err(e) => Some((Err(Failure::from(e.without_url())), None)) }
            });
            let mut a = Answer::new(flow(parts));
            if let Some(n) = known { a.headers_mut().insert(CONTENT_LENGTH, n.into()); }
            if let Some(v) = head.get(CONTENT_RANGE) { a.headers_mut().insert(CONTENT_RANGE, v.clone()); }
            a
        };
        *a.status_mut() = status;
        for k in [CONTENT_TYPE, ACCEPT_RANGES] {
            if let Some(v) = head.get(&k) { a.headers_mut().insert(k, v.clone()); }
        }
        a
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const AT: &str = "https://rr3---sn-abc.googlevideo.com/videoplayback?expire=9&id=o-X&mn=sn-abc%2Csn-def&clen=1000000&dur=1.000";

    #[test]
    fn addresses_there_and_back() {
        let home = at_home(AT);
        assert!(home.starts_with("/companion/videoplayback?expire=9&") && home.ends_with("&host=rr3---sn-abc.googlevideo.com"));
        assert_eq!(address(home.split_once('?').unwrap().1).as_deref(), Some(AT));
        for bad in ["host=example.com", "a=b", "host=googlevideo.com", "host=a.googlevideo.com.example.com", "host=x%2Fy.googlevideo.com", "host=u%40evil.googlevideo.com"] {
            assert_eq!(address(bad), None, "{bad}");
        }
    }

    #[test]
    fn its_other_servers() {
        let all = mirrors(AT);
        assert_eq!(all.len(), 2);
        assert!(all[1].starts_with("https://rr3---sn-def.googlevideo.com/videoplayback?expire=9"));
        assert_eq!(mirrors("https://manifest.googlevideo.com/x?mn=sn-a").len(), 1);
    }

    #[test]
    fn the_same_file_elsewhere() {
        let one = "https://a.googlevideo.com/videoplayback?itag=137&lmt=5&clen=9&c=VISIONOS&sig=a%2Cb";
        let two = "https://b.googlevideo.com/videoplayback?c=IOS&clen=9&itag=137&lmt=5&sig=c";
        assert!(file(one).is_some() && file(one) == file(two) && !same(one, two));
        assert!(same(one, &one.replace("%2C", ",")) && same(one, one));
        assert_ne!(file(one), file(&two.replace("lmt=5", "lmt=6")));
        assert_eq!(file(&format!("{one}&sq=3")), None);
    }

    #[test]
    fn ranges() {
        assert_eq!(ends("bytes=5-9"), Some((5, Some(9))));
        assert_eq!(ends("bytes=5-"), Some((5, None)));
        for odd in ["bytes=-5", "bytes=9-5", "bytes=0-1,4-5", "5-9"] { assert_eq!(ends(odd), None, "{odd}"); }
    }

    #[test]
    fn slow_is_measured_by_the_stream() {
        assert!((slow(AT) - SLOW_MOST).abs() < 1.0);                                 // 24 Mbit/s and no more is asked of a connection
        assert!((slow("https://x/?clen=100&dur=10") - SLOW_LEAST).abs() < 1.0);
        assert!((slow("https://x/?clen=-1&dur=-1") - SLOW_LEAST).abs() < 1.0);
    }
}
