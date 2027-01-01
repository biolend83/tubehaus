//! The way from the screens to the engine. The engine answers on this computer, at the addresses a TubeHaus server has
//! (../src/serve.rs), so a server of the person's own can answer instead. What the screens call by name is `bridge`'s.
use std::io::Read;
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, OnceLock, PoisonError, RwLock};
use std::time::Duration;

use serde::de::DeserializeOwned;
use serde_json::{json, Value};

/// What went wrong, in words, and what kind of thing it is: NETWORK, UNAVAILABLE or OTHER.
#[derive(Debug, Clone)]
pub struct EngineError {
    pub text: String,
    pub kind: String,
}

impl EngineError {
    pub fn new(text: impl Into<String>, kind: &str) -> Self { Self { text: text.into(), kind: kind.into() } }
}

impl std::fmt::Display for EngineError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result { f.write_str(&self.text) }
}

pub type Got<T> = Result<T, EngineError>;

/// Who answers: an origin, and what it knows this window by: cookies, or "Bearer …", an app's own sign-in.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Place { pub origin: String, pub cookie: String }

impl Place {
    /// The header that says who asks. A server behind a proxy that checks browsers lets an app in by Authorization only.
    fn who(&self) -> Option<(&'static str, &str)> {
        match self.cookie.as_str() { "" => None, c if c.starts_with("Bearer ") => Some(("Authorization", c)), c => Some(("Cookie", c)) }
    }
}

/// What the program gives the window at its start.
#[derive(Clone, Debug, Default)]
pub struct Start {
    /// http://127.0.0.1:<port>, and the key that opens it
    pub origin: String,
    pub key: String,
    /// where this window keeps its own things
    pub data: PathBuf,
    /// the proxy everything goes through, "http://host:port" or "socks5://host:port"
    pub proxy: Option<String>,
    /// a video that was asked for
    pub video: Option<String>,
}

static START: OnceLock<Start> = OnceLock::new();
/// the person's own server, while that is used
static AWAY: RwLock<Option<Place>> = RwLock::new(None);
static NEAR: OnceLock<ureq::Agent> = OnceLock::new();
static OUT: OnceLock<ureq::Agent> = OnceLock::new();
/// grows with every change of what is kept
static CHANGES: AtomicU64 = AtomicU64::new(1);

/// where a line for the log goes
pub static LOG: OnceLock<fn(&str)> = OnceLock::new();
/// the thread that draws: what it waits for, the person waits for
static DRAWS: OnceLock<std::thread::ThreadId> = OnceLock::new();
pub fn draws_here() { let _ = DRAWS.set(std::thread::current().id()); }
pub fn on_drawing() -> bool { DRAWS.get() == Some(&std::thread::current().id()) }

pub fn start(s: Start) { let _ = START.set(s); }
pub fn started() -> &'static Start { START.get_or_init(Start::default) }
pub fn changed() { CHANGES.fetch_add(1, Ordering::Relaxed); }
pub fn changes() -> u64 { CHANGES.load(Ordering::Relaxed) }

fn home() -> Place { let s = started(); Place { origin: s.origin.clone(), cookie: format!("thkey={}", s.key) } }

pub fn away() -> Option<Place> { AWAY.read().unwrap_or_else(PoisonError::into_inner).clone() }
pub fn go_away(p: Option<Place>) { *AWAY.write().unwrap_or_else(PoisonError::into_inner) = p; changed(); }

/// Who answers for videos and lists.
pub fn place() -> Place { away().unwrap_or_else(home) }
/// This computer, whoever else answers: saving, the window's own settings.
pub fn here() -> Place { home() }

/// For this computer: no proxy, and it answers at once or not at all.
fn near() -> &'static ureq::Agent {
    NEAR.get_or_init(|| ureq::AgentBuilder::new().timeout_connect(Duration::from_secs(4)).try_proxy_from_env(false).redirects(3).max_idle_connections_per_host(12).build())
}

/// For everywhere else, through the proxy when there is one.
pub fn outside() -> &'static ureq::Agent {
    OUT.get_or_init(|| {
        let b = ureq::AgentBuilder::new().timeout_connect(Duration::from_secs(12)).redirects(5).max_idle_connections_per_host(6);
        match started().proxy.as_deref().and_then(|p| ureq::Proxy::new(p).ok()) { Some(p) => b.proxy(p), None => b.try_proxy_from_env(false) }.build()
    })
}

/// A machine at home isn't reached through a proxy.
fn at_home(origin: &str) -> bool {
    let host = origin.split("://").nth(1).unwrap_or("");
    let host = host.rsplit_once(':').filter(|(_, p)| p.bytes().all(|b| b.is_ascii_digit())).map_or(host, |x| x.0).trim_matches(['[', ']']);
    if host == "localhost" || host.ends_with(".local") || host.ends_with(".lan") || host.ends_with(".home.arpa") || (!host.is_empty() && !host.contains(['.', ':'])) { return true; }
    match host.parse::<std::net::IpAddr>() {
        Ok(std::net::IpAddr::V4(a)) => a.is_loopback() || a.is_private() || a.is_link_local() || (a.octets()[0] == 100 && a.octets()[1] & 0xc0 == 64),
        Ok(std::net::IpAddr::V6(a)) => a.is_loopback() || a.segments()[0] & 0xfe00 == 0xfc00 || a.segments()[0] & 0xffc0 == 0xfe80,
        Err(_) => false,
    }
}

pub fn agent_for(origin: &str) -> &'static ureq::Agent { if at_home(origin) { near() } else { outside() } }

/// "a=b&c=d", what is empty left out.
pub fn query(q: &[(&str, &str)]) -> String {
    q.iter().filter(|(_, v)| !v.is_empty()).map(|(k, v)| format!("{k}={}", escape(v))).collect::<Vec<_>>().join("&")
}

pub fn escape(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for b in s.bytes() {
        if b.is_ascii_alphanumeric() || b"-_.~".contains(&b) { out.push(b as char); } else { out.push_str(&format!("%{b:02X}")); }
    }
    out
}

pub fn unescape(s: &str) -> String {
    let b = s.as_bytes();
    let (mut out, mut i) = (Vec::with_capacity(b.len()), 0);
    while i < b.len() {
        let hex = (b[i] == b'%').then(|| b.get(i + 1..i + 3)).flatten().and_then(|h| std::str::from_utf8(h).ok()).and_then(|h| u8::from_str_radix(h, 16).ok());
        match hex {
            Some(c) => { out.push(c); i += 3; }
            None => { out.push(if b[i] == b'+' { b' ' } else { b[i] }); i += 1; }
        }
    }
    String::from_utf8_lossy(&out).into_owned()
}

/// Its longest answer.
const MOST: u64 = 256 << 20;

/// Any status comes back with its body and what the server set as cookies; an error is only that nobody answered.
fn ask(p: &Place, method: &str, path: &str, body: Option<&Value>, wait: Duration) -> Got<(u16, Vec<u8>, Vec<String>, String)> {
    if !on_drawing() { return asked(p, method, path, body, wait); }
    let began = std::time::Instant::now();
    let r = asked(p, method, path, body, wait);
    let took = began.elapsed().as_millis();
    if took > 60 { crate::bridge::note(&format!("[window] stood still for {took} ms: {method} {}", path.split('?').next().unwrap_or(""))); }
    r
}

fn asked(p: &Place, method: &str, path: &str, body: Option<&Value>, wait: Duration) -> Got<(u16, Vec<u8>, Vec<String>, String)> {
    let mut r = agent_for(&p.origin).request(method, &format!("{}{path}", p.origin)).timeout(wait);
    if let Some((k, v)) = p.who() { r = r.set(k, v); }
    let answer = match body { Some(b) => r.set("Content-Type", "application/json").send_string(&b.to_string()), None => r.call() };
    let a = match answer {
        Ok(a) | Err(ureq::Error::Status(_, a)) => a,
        Err(e) => return Err(silent(p, &e.to_string())),
    };
    let (status, set) = (a.status(), a.all("set-cookie").into_iter().map(str::to_owned).collect());
    let name = a.header("content-disposition").and_then(|h| h.split_once("filename=\"")).and_then(|x| x.1.split_once('"')).map_or_else(String::new, |x| x.0.to_owned());
    let mut out = Vec::new();
    a.into_reader().take(MOST).read_to_end(&mut out).map_err(|e| silent(p, &e.to_string()))?;
    Ok((status, out, set, name))
}

/// Nobody answered: what that means, in words. The reason as the computer gives it goes to the error log.
fn silent(p: &Place, why: &str) -> EngineError {
    let own = p.origin == started().origin;
    crate::bridge::note(&format!("no answer from {}: {why}", if own { "this computer" } else { "the server" }));
    let late = why.contains("timed out") || why.contains("os error 10060");
    EngineError::new(tr(match (own, late) { (true, true) => "YouTube took too long to answer. Try again.", (true, false) => "TubeHaus isn't answering. Close it and open it again.", _ => "Couldn't reach the server" }), "NETWORK")
}

/// An answer without a word about what is wrong.
fn by_status(status: u16) -> &'static str {
    match status {
        401 | 403 => "The server asks you to sign in again",
        404 | 410 => "Couldn't find that page",
        429 => "Too much was asked at once. Wait a moment and try again.",
        502..=504 => "YouTube didn't answer. Try again.",
        _ => "Couldn't load this",
    }
}

fn read(status: u16, b: &[u8]) -> Got<Value> {
    let v: Value = serde_json::from_slice(b).unwrap_or(Value::Null);
    if (200..300).contains(&status) { return Ok(v); }
    let says = v["error"].as_str().filter(|s| !s.is_empty()).map_or_else(|| tr(by_status(status)), tr);
    Err(EngineError::new(says, match status { 404 | 410 => "UNAVAILABLE", 409 => "OFF", 401 | 403 => "SIGN_IN", _ => "OTHER" }))
}

pub fn get_from(p: &Place, path: &str, wait: Duration) -> Got<Value> { let (s, b, ..) = ask(p, "GET", path, None, wait)?; read(s, &b) }
pub fn post_to(p: &Place, path: &str, body: &Value, wait: Duration) -> Got<Value> { let (s, b, ..) = ask(p, "POST", path, Some(body), wait)?; read(s, &b) }

/// A sign-in: the answer, and the cookies that came with it, as they are sent back.
pub fn sign(p: &Place, path: &str, body: &Value) -> Got<(Value, String)> {
    let (s, b, set, _) = ask(p, "POST", path, Some(body), Duration::from_secs(20))?;
    let v = read(s, &b)?;
    let new = set.iter().filter_map(|c| c.split(';').next()).filter(|c| c.contains('=')).collect::<Vec<_>>().join("; ");
    Ok((v, new))
}

/// A text or file as it is, and the name it comes with.
pub fn text_from(p: &Place, path: &str, wait: Duration) -> Got<(String, String)> {
    let (s, b, _, name) = ask(p, "GET", path, None, wait)?;
    if s != 200 { read(s, &b)?; }
    Ok((String::from_utf8_lossy(&b).into_owned(), name))
}

/// A text, and one of the answer's headers.
pub fn marked(p: &Place, path: &str, header: &str, wait: Duration) -> Got<(String, String)> {
    let mut r = agent_for(&p.origin).get(&format!("{}{path}", p.origin)).timeout(wait);
    if let Some((k, v)) = p.who() { r = r.set(k, v); }
    let a = match r.call() { Ok(a) | Err(ureq::Error::Status(_, a)) => a, Err(e) => return Err(silent(p, &e.to_string())) };
    let (status, said) = (a.status(), a.header(header).unwrap_or("").to_owned());
    let mut b = Vec::new();
    a.into_reader().take(MOST).read_to_end(&mut b).map_err(|e| silent(p, &e.to_string()))?;
    if status != 200 { read(status, &b)?; }
    Ok((String::from_utf8_lossy(&b).into_owned(), said))
}

/// Somebody else's JSON (SponsorBlock, DeArrow, …). None: no answer.
pub fn elsewhere(url: &str) -> Option<String> {
    let a = outside().get(url).set("User-Agent", "TubeHaus (https://github.com/biolend83/tubehaus)").timeout(Duration::from_secs(12)).call().ok()?;
    let mut b = Vec::new();
    a.into_reader().take(32 << 20).read_to_end(&mut b).ok()?;
    Some(String::from_utf8_lossy(&b).into_owned())
}

/// A path of whoever answers, as a whole address; any other address stays.
pub fn address(u: &str) -> String { if u.starts_with('/') && !u.starts_with("//") { format!("{}{u}", place().origin) } else { u.to_owned() } }

/// What the player and the pictures send along to `url`: "Name: value", or nothing for somebody else's.
pub fn headers(url: &str) -> String {
    let p = [away(), Some(home())].into_iter().flatten().find(|p| !p.origin.is_empty() && url.strip_prefix(p.origin.as_str()).is_some_and(|r| r.starts_with('/')));
    p.as_ref().and_then(Place::who).map_or_else(String::new, |(k, v)| format!("{k}: {v}"))
}

/// One of the screens' questions; it waits for the answer, so what asks YouTube belongs on a thread of its own.
pub fn call_raw(method: &str, args: Value) -> Got<Value> { crate::bridge::call(method, &args) }

pub fn call<T: DeserializeOwned>(method: &str, args: Value) -> Got<T> {
    serde_json::from_value(call_raw(method, args)?).map_err(|e| { crate::bridge::note(&format!("{method}: {e}")); EngineError::new(tr("Couldn't load this"), "OTHER") })
}

/// A word in the app's language.
pub fn tr(key: &str) -> String { crate::text::tr(key) }

/// Its own thread for what may wait its turn: the place in a video, the minutes watched. In order, one after another.
pub fn later(f: impl FnOnce() + Send + 'static) {
    type Job = Box<dyn FnOnce() + Send>;
    static TO: OnceLock<std::sync::Mutex<std::sync::mpsc::Sender<Arc<std::sync::Mutex<Option<Job>>>>>> = OnceLock::new();
    let to = TO.get_or_init(|| {
        let (to, jobs) = std::sync::mpsc::channel::<Arc<std::sync::Mutex<Option<Job>>>>();
        let _ = std::thread::Builder::new().name("later".into()).spawn(move || for j in jobs {
            if let Some(f) = j.lock().unwrap_or_else(PoisonError::into_inner).take() { f(); }
        });
        std::sync::Mutex::new(to)
    });
    let _ = to.lock().unwrap_or_else(PoisonError::into_inner).send(Arc::new(std::sync::Mutex::new(Some(Box::new(f)))));
}

/// Until everything given to `later` is done; not longer than `most`.
pub fn settle(most: Duration) {
    let (done, wait) = std::sync::mpsc::channel();
    later(move || { let _ = done.send(()); });
    let _ = wait.recv_timeout(most);
}

pub fn none() -> Value { json!(null) }

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn who_asks() {
        let p = |c: &str| Place { origin: "https://a.b".into(), cookie: c.into() };
        assert_eq!(p("").who(), None);
        assert_eq!(p("a=1").who(), Some(("Cookie", "a=1")));
        assert_eq!(p("Bearer x").who(), Some(("Authorization", "Bearer x")));
    }

    #[test]
    fn a_query() {
        assert_eq!(query(&[("q", "a b&ㄱ"), ("no", ""), ("n", "2")]), "q=a%20b%26%E3%84%B1&n=2");
        assert_eq!(unescape("a%20b%26%E3%84%B1+c%2"), "a b&ㄱ c%2");
    }

    #[test]
    fn errors_are_words() {
        assert_eq!(read(200, b"{\"a\":1}").unwrap(), json!({ "a": 1 }));
        assert_eq!(read(404, b"").unwrap_err().kind, "UNAVAILABLE");
        for s in [400, 401, 404, 429, 500, 502] { assert!(!by_status(s).contains("HTTP") && !by_status(s).is_empty()); }
    }

    #[test]
    fn what_is_at_home() {
        for a in ["http://192.168.0.5:3000", "http://localhost", "https://tube.home.arpa", "http://nas:8080", "http://100.64.1.2", "http://[::1]:80"] { assert!(at_home(a), "{a}"); }
        for a in ["https://tube.example.com", "http://8.8.8.8:80", "http://[2606:4700::1]"] { assert!(!at_home(a), "{a}"); }
    }
}
