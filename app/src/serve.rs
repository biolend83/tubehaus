//! What the window's page asks for, on 127.0.0.1 and for the window alone: it was given a key, and brings it as a
//! cookie. The pages are web/, unchanged; what isn't answered here goes on to the engine until now (`old`).
use std::convert::Infallible;
use std::net::{Ipv4Addr, SocketAddr, TcpListener};
use std::path::{Component, Path, PathBuf};
use std::sync::Arc;
use std::time::{Duration, Instant, SystemTime};

use bytes::Bytes;
use http_body_util::{BodyExt, Full, combinators::BoxBody};
use hyper::body::Incoming;
use hyper::header::{ACCEPT, CACHE_CONTROL, CONTENT_TYPE, COOKIE, HOST, HeaderValue, LOCATION, RANGE, SET_COOKIE};
use hyper::{Method, Request, Response, StatusCode};
use hyper_util::client::legacy::{Client, connect::HttpConnector};
use hyper_util::rt::{TokioExecutor, TokioIo};
use sha2::{Digest, Sha256};

use crate::deliver::{Deliver, Side};
use crate::pipe::{Pipe, address};
use crate::youtube::YouTube;

pub type Body = BoxBody<Bytes, Box<dyn std::error::Error + Send + Sync>>;
pub type Answer = Response<Body>;

/// Home's parts answer with what they said last time for this long after a start, and are asked again beside it.
const FIRST: Duration = Duration::from_secs(25);
const FIRST_OLD: Duration = Duration::from_secs(3 * 86_400);

pub struct Server {
    pub files: PathBuf,
    pub data: PathBuf,
    pub key: String,
    pub port: u16,
    pub old_port: u16,
    pub started: Instant,
    deliver: Arc<Deliver>,
    pipe: Arc<Pipe>,
    youtube: Arc<YouTube>,
    old: Client<HttpConnector, BoxBody<Bytes, hyper::Error>>,
}

pub fn free_port() -> std::io::Result<u16> {
    Ok(TcpListener::bind((Ipv4Addr::LOCALHOST, 0))?.local_addr()?.port())
}

pub fn full(b: impl Into<Bytes>) -> Body {
    Full::new(b.into()).map_err(|e: Infallible| match e {}).boxed()
}

fn plain(status: StatusCode) -> Answer {
    let mut r = Response::new(full(Bytes::new()));
    *r.status_mut() = status;
    r
}

fn json(status: StatusCode, b: impl Into<Bytes>) -> Answer {
    let mut a = Response::new(full(b));
    *a.status_mut() = status;
    a.headers_mut().insert(CONTENT_TYPE, HeaderValue::from_static("application/json; charset=utf-8"));
    a
}

fn to(place: &str, keep: &'static str) -> Answer {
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

fn kind(p: &Path) -> &'static str {
    match p.extension().and_then(|e| e.to_str()).unwrap_or("") {
        "js" | "mjs" => "text/javascript; charset=utf-8",
        "css" => "text/css; charset=utf-8",
        "html" => "text/html; charset=utf-8",
        "json" => "application/json",
        "webmanifest" => "application/manifest+json",
        "svg" => "image/svg+xml",
        "png" => "image/png",
        "ico" => "image/x-icon",
        "woff2" => "font/woff2",
        _ => "application/octet-stream",
    }
}

/// The addresses that are pages of the web app (deploy/Caddyfile.docker's @page).
fn is_page(p: &str) -> bool {
    if ["/feed/channel/", "/feed/playlist/", "/feed/private", "/feed/webhook"].iter().any(|x| p.starts_with(x)) {
        return false;
    }
    matches!(p, "/" | "/watch" | "/results" | "/shorts" | "/playlist" | "/settings")
        || ["/shorts/", "/channel/", "/c/", "/user/", "/@", "/feed/", "/hashtag/"].iter().any(|x| p.starts_with(x))
}

/// A thumbnail's address at YouTube. A browser opens only six connections to one address, and a page of pictures held
/// them all while the video waited; this computer would fetch them either way. The biggest isn't there for every video
/// (`old` tries others), so it goes on.
fn picture(p: &str) -> Option<String> {
    let rest = p.strip_prefix("/vi/").or_else(|| p.strip_prefix("/vi_webp/"))?;
    let (id, file) = rest.split_once('/')?;
    let (name, ext) = file.rsplit_once('.')?;
    let word = |s: &str| !s.is_empty() && s.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-');
    (id.len() == 11 && word(id) && word(name) && matches!(ext, "jpg" | "webp") && !name.starts_with("maxres"))
        .then(|| format!("https://i.ytimg.com{p}"))
}

/// What Home is made of.
fn is_first(p: &str) -> bool {
    matches!(p, "/api/v1/trending" | "/api/p/yt/feed" | "/api/p/yt/home" | "/api/p/yt/shorts/next" | "/api/p/yt/hist")
}

impl Server {
    #[allow(clippy::too_many_arguments)]
    pub fn new(files: PathBuf, data: PathBuf, key: String, port: u16, old_port: u16, deliver: Arc<Deliver>, pipe: Arc<Pipe>, youtube: Arc<YouTube>) -> Self {
        let old = Client::builder(TokioExecutor::new()).pool_max_idle_per_host(16).build_http();
        Self { files, data, key, port, old_port, started: Instant::now(), deliver, pipe, youtube, old }
    }

    pub async fn run(self: Arc<Self>, on: TcpListener) -> std::io::Result<()> {
        on.set_nonblocking(true)?;
        let on = tokio::net::TcpListener::from_std(on)?;
        loop {
            let (socket, from): (_, SocketAddr) = on.accept().await?;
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

    async fn answer(self: Arc<Self>, r: Request<Incoming>) -> Answer {
        let path = r.uri().path().to_owned();
        let query = r.uri().query().unwrap_or("").to_owned();
        let host = r.headers().get(HOST).and_then(|v| v.to_str().ok()).unwrap_or("").to_owned();
        if path == "/desk/open" && same(&query, &self.key) && host == format!("127.0.0.1:{}", self.port) {
            let mut a = to("/", "no-store");
            if let Ok(v) = HeaderValue::from_str(&format!("thkey={}; Path=/; HttpOnly; SameSite=Strict", self.key)) {
                a.headers_mut().insert(SET_COOKIE, v);
            }
            return a;
        }
        if !self.mine(&r) {
            return plain(StatusCode::FORBIDDEN);
        }
        if r.method() == Method::GET {
            if let Some(p) = path.strip_prefix("/y/") {
                let keep = p.starts_with("font/") || (p.starts_with("lib/") && query.contains("v="));
                return self.file(&self.files.join("web/y"), p, keep).await;
            }
            if path == "/desk/video" {
                let a = self.youtube.for_old(&query).await;
                return json(StatusCode::from_u16(a.status).unwrap_or(StatusCode::BAD_GATEWAY), a.body);
            }
            if let Some(p) = path.strip_prefix("/desk/") {
                return if matches!(p, "desk.js" | "desk.css") { self.file(&self.files, p, false).await } else { plain(StatusCode::NOT_FOUND) };
            }
            if let Some(at) = picture(&path) {
                return to(&at, "private, max-age=86400");
            }
            if path == "/companion/sabr" {
                return self.deliver.track(&query, r.headers().get(RANGE).and_then(|v| v.to_str().ok()), Side::Play).await;
            }
            if path == "/companion/videoplayback" {
                let Some(url) = address(&query) else { return json(StatusCode::BAD_REQUEST, "{\"error\":\"Not a stream address\"}") };
                return self.pipe.send(url, r.headers().get(RANGE).and_then(|v| v.to_str().ok()), self.youtube.refused()).await;
            }
            if let Some(a) = self.beside(&path, &query).await {
                return a;
            }
            let html = r.headers().get(ACCEPT).and_then(|v| v.to_str().ok()).is_some_and(|a| a.contains("text/html"));
            if html && is_page(&path) {
                return self.file(&self.files.join("web"), "index.html", false).await;
            }
            if is_first(&path) {
                return self.first(r).await;
            }
        }
        self.route(r.map(BodyExt::boxed)).await
    }

    /// What the player asks for beside a video's answer. None: the engine until now is asked.
    async fn beside(&self, path: &str, query: &str) -> Option<Answer> {
        let (b, kind): (Bytes, &'static str) = if let Some(id) = path.strip_prefix("/api/p/dash/").and_then(|p| p.strip_suffix(".mpd")).or_else(|| path.strip_prefix("/api/manifest/dash/id/")) {
            (self.youtube.dash(id).await?.into(), "application/dash+xml")
        } else if let Some(id) = path.strip_prefix("/companion").unwrap_or(path).strip_prefix("/api/v1/captions/") {
            (self.youtube.caption(id, query).await?.into(), "text/vtt; charset=utf-8")
        } else if path == "/api/p/yt/heat" {
            let id = url::form_urlencoded::parse(query.as_bytes()).find(|(k, _)| k == "v")?.1.into_owned();
            (self.youtube.heat(&id).await?, "application/json; charset=utf-8")
        } else {
            return None;
        };
        let mut a = Response::new(full(b));
        a.headers_mut().insert(CONTENT_TYPE, HeaderValue::from_static(kind));
        a.headers_mut().insert(CACHE_CONTROL, HeaderValue::from_static(if kind.starts_with("text/vtt") { "private, max-age=3600" } else { "no-cache" }));
        Some(a)
    }

    async fn file(&self, folder: &Path, name: &str, keep: bool) -> Answer {
        let rel = Path::new(name);
        if !rel.components().all(|c| matches!(c, Component::Normal(_))) || name.contains([':', '\\', '%']) {
            return plain(StatusCode::NOT_FOUND);
        }
        let Ok(mut b) = tokio::fs::read(folder.join(rel)).await else { return plain(StatusCode::NOT_FOUND) };
        if name == "index.html" {
            // the window's own script goes first: it is there before the page reads its theme
            const ADD: &[u8] = b"\n<script src=\"/desk/desk.js\"></script>\n<link rel=\"stylesheet\" href=\"/desk/desk.css\">";
            if let Some(i) = b.windows(6).position(|w| w == b"<head>") {
                b.splice(i + 6..i + 6, ADD.iter().copied());
            }
        }
        let mut a = Response::new(full(b));
        let h = a.headers_mut();
        h.insert(CONTENT_TYPE, HeaderValue::from_static(kind(rel)));
        h.insert(CACHE_CONTROL, HeaderValue::from_static(if keep { "private, max-age=2592000" } else { "no-cache" }));
        h.insert("x-content-type-options", HeaderValue::from_static("nosniff"));
        h.insert("referrer-policy", HeaderValue::from_static("same-origin"));
        a
    }

    /// One of Home's parts: last time's answer right after a start, so Home is there at once, and YouTube is asked
    /// beside it; every answer is kept for the next start.
    async fn first(self: Arc<Self>, r: Request<Incoming>) -> Answer {
        let what = r.uri().path_and_query().map(ToString::to_string).unwrap_or_default();
        let name: String = Sha256::digest(&what).iter().take(12).map(|b| format!("{b:02x}")).collect();
        let at = self.data.join("library/first").join(name);
        if self.started.elapsed() < FIRST {
            let young = |m: std::fs::Metadata| m.modified().ok().and_then(|t| SystemTime::now().duration_since(t).ok()).is_some_and(|d| d < FIRST_OLD);
            if tokio::fs::metadata(&at).await.is_ok_and(young)
                && let Ok(b) = tokio::fs::read(&at).await
            {
                let me = self.clone();
                tokio::spawn(async move {
                    if let Ok(q) = Request::get(&what).body(empty()) {
                        me.keep(at, me.route(q).await).await;
                    }
                });
                return json(StatusCode::OK, b);
            }
        }
        let a = self.route(r.map(BodyExt::boxed)).await;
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

    /// What YouTube says is answered here, the rest by the engine until now: also a video refused here, which that one may
    /// know another way to, or have kept. What is likely to be wanted next is asked for beside it, so it is there by then.
    async fn route(self: &Arc<Self>, r: Request<BoxBody<Bytes, hyper::Error>>) -> Answer {
        if r.method() != Method::GET {
            return self.ask(r).await;
        }
        let (path, query) = (r.uri().path().to_owned(), r.uri().query().unwrap_or("").to_owned());
        let hl = url::form_urlencoded::parse(query.as_bytes()).find(|(k, _)| k == "hl").map(|(_, v)| url::form_urlencoded::byte_serialize(v.as_bytes()).collect::<String>());
        let video = path.strip_prefix("/api/v1/videos/").filter(|id| id.len() == 11);
        let a = match self.youtube.answer(&path, &query).await {
            Some(a) if a.status == 200 || video.is_none() => {
                let likely = if a.fresh { YouTube::likely(&path, &a.body) } else { Vec::new() };
                if !likely.is_empty() { self.youtube.warm(likely, &query); }
                json(StatusCode::from_u16(a.status).unwrap_or(StatusCode::BAD_GATEWAY), a.body)
            }
            _ => self.ask(r).await,
        };
        // the comments are YouTube's slowest answer: asked for now, they are ready when the page is scrolled to them
        if a.status() == StatusCode::OK && let Some(id) = video {
            let (yt, what) = (self.youtube.clone(), format!("/api/v1/comments/{id}"));
            let query = hl.map_or_else(|| "sort_by=top".to_owned(), |hl| format!("sort_by=top&hl={hl}"));
            tokio::spawn(async move { yt.answer(&what, &query).await; });
        }
        a
    }

    /// Asks the engine until now. What it sends goes on as it comes: videos and long answers aren't held here.
    async fn ask(&self, r: Request<BoxBody<Bytes, hyper::Error>>) -> Answer {
        let (mut head, body) = r.into_parts();
        let what = head.uri.path_and_query().map_or("/", |p| p.as_str());
        let Ok(uri) = format!("http://127.0.0.1:{}{what}", self.old_port).parse() else { return plain(StatusCode::BAD_REQUEST) };
        head.uri = uri;
        for (k, v) in [(HOST, format!("127.0.0.1:{}", self.old_port)), (COOKIE, format!("thkey={}", self.key))] {
            if let Ok(v) = HeaderValue::from_str(&v) {
                head.headers.insert(k, v);
            }
        }
        // the page says where it comes from; to the engine this program is that page
        if head.headers.contains_key("origin")
            && let Ok(v) = HeaderValue::from_str(&format!("http://127.0.0.1:{}", self.old_port))
        {
            head.headers.insert("origin", v);
        }
        head.headers.remove("connection");
        match self.old.request(Request::from_parts(head, body)).await {
            Ok(a) => {
                let mut a = a.map(|b| b.map_err(Into::into).boxed());
                a.headers_mut().remove("connection");
                a
            }
            Err(_) => plain(StatusCode::BAD_GATEWAY),
        }
    }
}

fn empty() -> BoxBody<Bytes, hyper::Error> {
    Full::new(Bytes::new()).map_err(|e: Infallible| match e {}).boxed()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pages_are_the_web_apps_own() {
        for p in ["/", "/watch", "/shorts/abc", "/@name", "/feed/music", "/hashtag/x"] {
            assert!(is_page(p), "{p}");
        }
        for p in ["/api/p/health", "/feed/channel/UCx", "/feed/private", "/vi/x/y.jpg", "/watchx"] {
            assert!(!is_page(p), "{p}");
        }
    }

    #[test]
    fn small_pictures_come_from_youtube() {
        assert_eq!(picture("/vi/dQw4w9WgXcQ/mqdefault.jpg").as_deref(), Some("https://i.ytimg.com/vi/dQw4w9WgXcQ/mqdefault.jpg"));
        for p in ["/vi/dQw4w9WgXcQ/maxres.jpg", "/vi/short/mqdefault.jpg", "/vi/dQw4w9WgXcQ/../x.jpg", "/vi/dQw4w9WgXcQ/a.js", "/other"] {
            assert_eq!(picture(p), None, "{p}");
        }
    }

    #[test]
    fn a_key_is_right_or_wrong() {
        assert!(same("abc", "abc"));
        assert!(!same("abc", "abd") && !same("abc", "ab") && !same("", "a"));
    }
}
