//! What the window asks for, on 127.0.0.1 and for the window alone: it was given a key, and brings it as a cookie. It asks
//! what it would ask of a TubeHaus server (so that can be one of the person's own); here `youtube` and `own` answer.
use std::convert::Infallible;
use std::net::{SocketAddr, TcpListener};
use std::path::PathBuf;
use std::sync::Arc;
use std::time::{Duration, Instant, SystemTime};

use bytes::Bytes;
use http_body_util::{BodyExt, Full, Limited, combinators::BoxBody};
use hyper::body::Incoming;
use hyper::header::{CACHE_CONTROL, CONTENT_TYPE, COOKIE, HOST, HeaderValue, LOCATION, ORIGIN, RANGE};
use hyper::{Method, Request, Response, StatusCode};
use hyper_util::rt::TokioIo;
use serde_json::Value;
use sha2::{Digest, Sha256};

use crate::deliver::{Deliver, Side};
use crate::log::log;
use crate::own::Own;
use crate::pipe::{Pipe, address};
use crate::youtube::YouTube;

pub type Body = BoxBody<Bytes, Box<dyn std::error::Error + Send + Sync>>;
pub type Answer = Response<Body>;

/// Home's parts answer with what they said last time for this long after a start, and are asked again beside it.
const FIRST: Duration = Duration::from_secs(25);
const FIRST_OLD: Duration = Duration::from_secs(3 * 86_400);
/// The page sends no more than this at once: a library to be taken in, written out as JSON.
const LONG: usize = 100 << 20;

pub struct Server {
    pub data: PathBuf,
    pub key: String,
    pub port: u16,
    pub started: Instant,
    deliver: Arc<Deliver>,
    pipe: Arc<Pipe>,
    youtube: Arc<YouTube>,
    own: Arc<Own>,
}

pub fn full(b: impl Into<Bytes>) -> Body {
    Full::new(b.into()).map_err(|e: Infallible| match e {}).boxed()
}

pub fn plain(status: StatusCode) -> Answer {
    let mut r = Response::new(full(Bytes::new()));
    *r.status_mut() = status;
    r
}

pub fn json(status: StatusCode, b: impl Into<Bytes>) -> Answer {
    let mut a = Response::new(full(b));
    *a.status_mut() = status;
    a.headers_mut().insert(CONTENT_TYPE, HeaderValue::from_static("application/json; charset=utf-8"));
    a
}

pub fn to(place: &str, keep: &'static str) -> Answer {
    let mut r = plain(StatusCode::FOUND);
    if let Ok(v) = HeaderValue::from_str(place) {
        r.headers_mut().insert(LOCATION, v);
    }
    r.headers_mut().insert(CACHE_CONTROL, HeaderValue::from_static(keep));
    r
}

/// Compared in the same time however much of it is right.
fn same(a: &str, b: &str) -> bool {
    a.len() == b.len() && a.bytes().zip(b.bytes()).fold(0, |d, (x, y)| d | (x ^ y)) == 0
}

/// What Home is made of.
fn is_first(p: &str) -> bool {
    matches!(p, "/api/v1/trending" | "/api/p/yt/feed" | "/api/p/yt/home" | "/api/p/yt/shorts/next" | "/api/p/yt/hist")
}

impl Server {
    pub fn new(data: PathBuf, key: String, port: u16, deliver: Arc<Deliver>, pipe: Arc<Pipe>, youtube: Arc<YouTube>, own: Arc<Own>) -> Self {
        Self { data, key, port, started: Instant::now(), deliver, pipe, youtube, own }
    }

    pub async fn run(self: Arc<Self>, on: TcpListener) -> std::io::Result<()> {
        on.set_nonblocking(true)?;
        let on = tokio::net::TcpListener::from_std(on)?;
        loop {
            let (socket, from): (_, SocketAddr) = match on.accept().await {
                Ok(x) => x,
                // (one that was gone again, or too many open at once: the next one may do)
                Err(e) => { log!("[serve] {e}"); tokio::time::sleep(Duration::from_millis(100)).await; continue; }
            };
            if !from.ip().is_loopback() {
                continue;
            }
            let _ = socket.set_nodelay(true);
            let me = self.clone();
            tokio::spawn(async move {
                let answer = hyper::service::service_fn(move |r| {
                    let me = me.clone();
                    async move { Ok::<_, Infallible>(me.answer(r).await) }
                });
                let _ = hyper::server::conn::http1::Builder::new().serve_connection(TokioIo::new(socket), answer).await;
            });
        }
    }

    /// The window itself: it asks for this computer by its number (a name that a web site made to lead here is another
    /// host) and brings the key.
    fn mine(&self, r: &Request<Incoming>) -> bool {
        let head = |k| r.headers().get(k).and_then(|v: &HeaderValue| v.to_str().ok()).unwrap_or("");
        head(HOST) == format!("127.0.0.1:{}", self.port)
            && head(COOKIE).split(';').any(|c| c.trim().strip_prefix("thkey=").is_some_and(|k| same(k, &self.key)))
    }

    /// Not asked by a page in some browser: that one says where it is from.
    fn from_here(&self, r: &Request<Incoming>) -> bool {
        let head = |k: &str| r.headers().get(k).and_then(|v| v.to_str().ok());
        !matches!(head("sec-fetch-site"), Some("cross-site" | "same-site")) && head(ORIGIN.as_str()).is_none_or(|o| o == format!("http://127.0.0.1:{}", self.port))
    }

    async fn answer(self: Arc<Self>, r: Request<Incoming>) -> Answer {
        let path = r.uri().path().to_owned();
        let query = r.uri().query().unwrap_or("").to_owned();
        if !self.mine(&r) || !self.from_here(&r) {
            return plain(StatusCode::FORBIDDEN);
        }
        let range = r.headers().get(RANGE).and_then(|v| v.to_str().ok()).map(str::to_owned);
        if matches!(*r.method(), Method::GET | Method::HEAD) {
            if path == "/companion/sabr" {
                return self.deliver.track(&query, range.as_deref(), Side::Play).await;
            }
            if path == "/companion/videoplayback" {
                let Some(url) = address(&query) else { return json(StatusCode::BAD_REQUEST, "{\"error\":\"Not a stream address\"}") };
                return self.pipe.send(url, range.as_deref(), self.youtube.addresses()).await;
            }
            return if is_first(&path) { self.first(path, query).await } else { self.route(&path, &query, range.as_deref()).await };
        }
        if r.method() != Method::POST {
            return plain(StatusCode::METHOD_NOT_ALLOWED);
        }
        match Limited::new(r.into_body(), LONG).collect().await {
            Ok(b) => {
                // (what isn't JSON is as if nothing were sent)
                let b: Value = serde_json::from_slice(&b.to_bytes()).unwrap_or_default();
                self.own.post(&path, b).await
            }
            Err(_) => json(StatusCode::PAYLOAD_TOO_LARGE, "{\"error\":\"That is too much to send at once\"}"),
        }
    }

    /// One of Home's parts: last time's answer right after a start, so Home is there at once, and YouTube is asked
    /// beside it; every answer is kept for the next start.
    async fn first(self: Arc<Self>, path: String, query: String) -> Answer {
        let name: String = Sha256::digest(format!("{path}?{query}")).iter().take(12).map(|b| format!("{b:02x}")).collect();
        let at = self.data.join("library/first").join(name);
        if self.started.elapsed() < FIRST {
            let young = |m: std::fs::Metadata| m.modified().ok().and_then(|t| SystemTime::now().duration_since(t).ok()).is_some_and(|d| d < FIRST_OLD);
            if tokio::fs::metadata(&at).await.is_ok_and(young)
                && let Ok(b) = tokio::fs::read(&at).await
            {
                let me = self.clone();
                tokio::spawn(async move { me.keep(at, me.route(&path, &query, None).await).await; });
                return json(StatusCode::OK, b);
            }
        }
        let a = self.route(&path, &query, None).await;
        self.keep(at, a).await
    }

    async fn keep(&self, at: PathBuf, a: Answer) -> Answer {
        let (head, body) = a.into_parts();
        let Ok(b) = body.collect().await.map(http_body_util::Collected::to_bytes) else { return plain(StatusCode::BAD_GATEWAY) };
        if head.status == StatusCode::OK && b.len() > 200 && matches!(b[0], b'{' | b'[') {
            if let Some(d) = at.parent() {
                let _ = tokio::fs::create_dir_all(d).await;
            }
            let new = at.with_extension("new");
            if tokio::fs::write(&new, &b).await.is_ok() {
                let _ = tokio::fs::rename(&new, &at).await;
            }
        }
        Response::from_parts(head, full(b))
    }

    /// What YouTube says, else this program's own. What is likely to be wanted next is asked for beside it, so it is there by
    /// then.
    async fn route(self: &Arc<Self>, path: &str, query: &str, range: Option<&str>) -> Answer {
        let Some(a) = self.youtube.answer(path, query).await else {
            return self.own.get(path, query, range).await.unwrap_or_else(|| json(StatusCode::NOT_FOUND, "{\"error\":\"not found\"}"));
        };
        let video = path.strip_prefix("/api/v1/videos/").filter(|id| id.len() == 11);
        if a.status != 200 {
            // one kept here opens all the same
            let kept = video.and_then(|id| self.own.kept(id));
            return kept.map_or_else(|| json(StatusCode::from_u16(a.status).unwrap_or(StatusCode::BAD_GATEWAY), a.body), |b| json(StatusCode::OK, b));
        }
        let likely = if a.fresh { YouTube::likely(path, &a.body) } else { Vec::new() };
        if !likely.is_empty() { self.youtube.warm(likely, query); }
        // the comments are YouTube's slowest answer: asked for now, they are ready when the page is scrolled to them
        if let Some(id) = video && !self.youtube.turned_away() {
            let hl = url::form_urlencoded::parse(query.as_bytes()).find(|(k, _)| k == "hl").map(|(_, v)| url::form_urlencoded::byte_serialize(v.as_bytes()).collect::<String>());
            let (yt, what) = (self.youtube.clone(), format!("/api/v1/comments/{id}"));
            let query = hl.map_or_else(|| "sort_by=top".to_owned(), |hl| format!("sort_by=top&hl={hl}"));
            tokio::spawn(async move { yt.answer(&what, &query).await; });
        }
        json(StatusCode::OK, a.body)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_key_is_right_or_wrong() {
        assert!(same("abc", "abc"));
        assert!(!same("abc", "abd") && !same("abc", "ab") && !same("", "a"));
    }
}
