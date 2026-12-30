//! YouTube's side of a playback without a browser and without the app's Kotlin: the watch page, its streaming address
//! (n worked out by yt-dlp's solver) and a PO token from BotGuard. BotGuard is a program YouTube hands out fresh for each
//! challenge, in JavaScript; it runs here in QuickJS, embedded, inside the same bundle the apps use (sabr-lite.js: a
//! jsdom page around it). Everything around it is Rust: the network, the timers, the random bytes, and the thread
//! it lives on. The SABR conversation itself is [crate::sabr].
//!
//! ```no_run
//! let t = thplay::token::Tokens::start(thplay::token::Sources::from_dir("sabr".as_ref(), "ejs".as_ref()).unwrap());
//! let v = t.video("dQw4w9WgXcQ", "en", "US").unwrap();
//! let mut s = thplay::sabr::Session::new(v.setup("Windows", "10.0"));
//! ```
use rquickjs::convert::Coerced;
use rquickjs::function::Rest;
use rquickjs::{CatchResultExt, Context, Function, Persistent, Runtime, Value};
use std::cell::RefCell;
use std::collections::HashMap;
use std::io::Read;
use std::path::Path;
use std::rc::Rc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{channel, Receiver, RecvTimeoutError, Sender};
use std::sync::Arc;
use std::time::{Duration, Instant};

/// the JavaScript it runs: the QuickJS polyfill, the bundle, and yt-dlp's n/sig solver (lib + core, joined as the
/// apps join them)
pub struct Sources {
    pub polyfill: String,
    pub bundle: String,
    pub solver: String,
    /// where worked-out player code is kept between runs (seconds of QuickJS each new player version); None: not kept
    pub cache: Option<std::path::PathBuf>,
}

impl Sources {
    /// [sabr]: common/sabr (sabr-lite-polyfill.js, sabr-lite.js); [ejs]: common/ejs (yt.solver.lib.min.js, yt.solver.core.min.js)
    pub fn from_dir(sabr: &Path, ejs: &Path) -> std::io::Result<Sources> {
        let rd = |p: &Path, f: &str| std::fs::read_to_string(p.join(f));
        let solver = rd(ejs, "yt.solver.lib.min.js")?
            + "\n;var meriyah=lib.meriyah,astring={generate:function(a,o){var w={p:[],write:function(s){this.p.push(s)}};lib.astring.generate(a,Object.assign({},o,{output:w}));return w.p.join(\"\")}};\n"
            + &rd(ejs, "yt.solver.core.min.js")?;
        Ok(Sources { polyfill: rd(sabr, "sabr-lite-polyfill.js")?, bundle: rd(sabr, "sabr-lite.js")?, solver, cache: cache_dir() })
    }
}

/// THPLAY_CACHE, else the system's cache folder (…\AppData\Local, ~/Library/Caches, ~/.cache) + tubehaus/js
pub fn cache_dir() -> Option<std::path::PathBuf> {
    if let Some(d) = std::env::var_os("THPLAY_CACHE") { return Some(d.into()); }
    let base: std::path::PathBuf = if cfg!(windows) { std::env::var_os("LOCALAPPDATA")?.into() }
        else if cfg!(target_os = "macos") { std::path::PathBuf::from(std::env::var_os("HOME")?).join("Library/Caches") }
        else { std::env::var_os("XDG_CACHE_HOME").map(Into::into).unwrap_or(std::path::PathBuf::from(std::env::var_os("HOME")?).join(".cache")) };
    Some(base.join("tubehaus").join("js"))
}

/// one video, ready for [crate::sabr::Session]
#[derive(Clone, Debug)]
pub struct Video {
    pub url: String,
    pub ustreamer: Vec<u8>,
    pub po_token: Vec<u8>,
    pub client_name: i32,
    pub client_version: String,
    pub title: String,
    pub length_s: i64,
    pub live: bool,
    /// streamingData.adaptiveFormats as YouTube wrote them (JSON)
    pub formats: Vec<serde_json::Value>,
}

impl Video {
    pub fn setup(&self, os_name: &str, os_version: &str) -> crate::sabr::Setup {
        crate::sabr::Setup {
            url: self.url.clone(),
            ustreamer: self.ustreamer.clone(),
            client_name: self.client_name,
            client_version: self.client_version.clone(),
            os_name: os_name.into(),
            os_version: os_version.into(),
            hl: "en_US".into(),
            po_token: self.po_token.clone(),
            cpn: cpn(),
        }
    }
}

enum Job {
    Video(String, String, String, bool, Sender<Result<String, String>>),
    Mint(String, Sender<Result<String, String>>),
    Refused,
}

/// the JavaScript's thread; cheap to clone, each call waits for its answer
#[derive(Clone)]
pub struct Tokens {
    jobs: Sender<Job>,
}

impl Tokens {
    /// starts the thread and loads the code (a second or two); the first [video] then waits for BotGuard too
    pub fn start(src: Sources) -> Tokens {
        let (tx, rx) = channel();
        std::thread::Builder::new()
            .name("thplay-js".into())
            // jsdom and BotGuard go deep
            .stack_size(256 << 20)
            .spawn(move || {
                if let Err(e) = Host::run(src, rx) {
                    eprintln!("thplay-js: {e}");
                }
            })
            .expect("thread");
        Tokens { jobs: tx }
    }

    /// the watch page's answer for [vid], its streaming address worked out, and a token bound to it
    pub fn video(&self, vid: &str, hl: &str, gl: &str) -> Result<Video, String> { self.video_as(vid, hl, gl, false) }

    /// as [video] but without waiting for BotGuard: the token is a cold-start one ([cold_token]), as YouTube's own
    /// minter hands out before it is ready; [mint] gives the real one once it is
    pub fn video_now(&self, vid: &str, hl: &str, gl: &str) -> Result<Video, String> { self.video_as(vid, hl, gl, true) }

    fn video_as(&self, vid: &str, hl: &str, gl: &str, cold: bool) -> Result<Video, String> {
        let (tx, rx) = channel();
        self.jobs.send(Job::Video(vid.into(), hl.into(), gl.into(), cold, tx)).map_err(|_| "the JavaScript thread is gone")?;
        let j: serde_json::Value = serde_json::from_str(&rx.recv().map_err(|_| "the JavaScript thread is gone")??).map_err(|e| e.to_string())?;
        let s = |k: &str| j[k].as_str().unwrap_or_default().to_string();
        Ok(Video {
            url: s("url"),
            ustreamer: b64d(&s("ustreamer")),
            po_token: match b64d(&s("pot")) { t if t.is_empty() => cold_token(2), t => t },
            client_name: j["cn"].as_i64().unwrap_or(1) as i32,
            client_version: s("ver"),
            title: s("title"),
            length_s: j["lengthSeconds"].as_i64().unwrap_or(0),
            live: j["live"].as_bool().unwrap_or(false),
            formats: j["formats"].as_array().cloned().unwrap_or_default(),
        })
    }

    /// a fresh token for [vid] (the bytes)
    pub fn mint(&self, vid: &str) -> Result<Vec<u8>, String> {
        let (tx, rx) = channel();
        self.jobs.send(Job::Mint(vid.into(), tx)).map_err(|_| "the JavaScript thread is gone")?;
        Ok(b64d(&rx.recv().map_err(|_| "the JavaScript thread is gone")??))
    }

    /// the server turned the token down (protection 3): the next [mint] answers a new challenge
    pub fn refused(&self) {
        let _ = self.jobs.send(Job::Refused);
    }
}

enum Net {
    Head(u32, u16, String),
    Data(u32, Vec<u8>),
    End(u32, String),
}

type Timers = Rc<RefCell<Vec<(Instant, Persistent<Function<'static>>)>>>;

struct Host;

impl Host {
    fn run(src: Sources, jobs: Receiver<Job>) -> Result<(), String> {
        let rt = Runtime::new().map_err(|e| e.to_string())?;
        rt.set_memory_limit(1 << 30);
        rt.set_max_stack_size(200 << 20);
        let ctx = Context::full(&rt).map_err(|e| e.to_string())?;
        let t0 = Instant::now();
        let timers: Timers = Rc::new(RefCell::new(Vec::new()));
        let done: Rc<RefCell<Vec<(u32, bool, String)>>> = Rc::new(RefCell::new(Vec::new()));
        let aborts: Rc<RefCell<HashMap<u32, Arc<AtomicBool>>>> = Rc::new(RefCell::new(HashMap::new()));
        let (net_tx, net_rx) = channel::<Net>();
        let agent = agent();

        ctx.with(|ctx| -> Result<(), String> {
            let g = ctx.globals();
            macro_rules! set { ($n:expr, $f:expr) => { g.set($n, $f.map_err(|e| e.to_string())?).map_err(|e| e.to_string()) }; }
            set!("__log", Function::new(ctx.clone(), move |a: Rest<Coerced<String>>| {
                if std::env::var_os("THPLAY_JS_LOG").is_some() {
                    eprintln!("[js {:.2}s] {}", t0.elapsed().as_secs_f64(), a.0.into_iter().map(|c| c.0).collect::<Vec<_>>().join(" "));
                }
            }))?;
            let tm = timers.clone();
            set!("__timer", Function::new(ctx.clone(), move |f: Function, ms: Option<f64>| {
                let ctx = f.ctx().clone();
                let at = Instant::now() + Duration::from_micros((ms.unwrap_or(0.0).max(0.0) * 1000.0) as u64);
                tm.borrow_mut().push((at, Persistent::save(&ctx, f)));
            }))?;
            set!("__now", Function::new(ctx.clone(), move || t0.elapsed().as_secs_f64() * 1000.0))?;
            set!("__rand", Function::new(ctx.clone(), |n: f64| {
                let mut b = vec![0u8; n.max(0.0) as usize];
                getrandom::getrandom(&mut b).expect("random bytes");
                b.iter().map(|x| format!("{x:02x}")).collect::<String>()
            }))?;
            let ab = aborts.clone();
            set!("__fetchAbort", Function::new(ctx.clone(), move |id: f64| {
                if let Some(f) = ab.borrow_mut().remove(&(id as u32)) { f.store(true, Ordering::Relaxed); }
            }))?;
            let ab = aborts.clone();
            let ntx = net_tx.clone();
            set!("__fetch", Function::new(ctx.clone(), move |id: f64, json: String| {
                let id = id as u32;
                let stop = Arc::new(AtomicBool::new(false));
                ab.borrow_mut().insert(id, stop.clone());
                let (tx, agent) = (ntx.clone(), agent.clone());
                std::thread::spawn(move || fetch(&agent, id, &json, &stop, &tx));
            }))?;
            set!("__thHost", Function::new(ctx.clone(), move |s: String| {
                if std::env::var_os("THPLAY_JS_LOG").is_some() { eprintln!("[page {:.2}s] {}", t0.elapsed().as_secs_f64(), &s[..s.len().min(200)]); }
            }))?;
            // the page's disk cache (the worked-out player per version): keys are letters, digits and _ only
            let file = |dir: &Path, k: &str| dir.join(k.chars().map(|c| if c.is_ascii_alphanumeric() || c == '-' { c } else { '_' }).collect::<String>() + ".js");
            if let Some(dir) = src.cache.clone() {
                let d = dir.clone();
                set!("__cacheGet", Function::new(ctx.clone(), move |k: String| std::fs::read_to_string(file(&d, &k)).ok()))?;
                set!("__cacheSet", Function::new(ctx.clone(), move |k: String, v: String| {
                    let f = file(&dir, &k);
                    let tmp = f.with_extension("new");
                    let _ = std::fs::create_dir_all(&dir).and_then(|_| std::fs::write(&tmp, v)).and_then(|_| std::fs::rename(&tmp, &f));
                }))?;
            }
            let dn = done.clone();
            set!("__done", Function::new(ctx.clone(), move |id: f64, ok: bool, v: Coerced<String>| { dn.borrow_mut().push((id as u32, ok, v.0)); }))?;
            Ok(())
        })?;
        let log = std::env::var_os("THPLAY_JS_LOG").is_some();
        eval(&ctx, &src.polyfill, "polyfill")?;
        eval(&ctx, &src.bundle, "sabr-lite.js")?;
        if log { eprintln!("[rs {:.2}s] code loaded", t0.elapsed().as_secs_f64()); }
        ctx.with(|ctx| -> Result<(), String> {
            let sabr: rquickjs::Object = ctx.globals().get::<_, rquickjs::Object>("window").and_then(|w| w.get("__thSabr")).map_err(|e| e.to_string())?;
            let f: Function = sabr.get("setSolver").map_err(|e| e.to_string())?;
            f.call::<_, ()>((rquickjs::function::This(sabr.clone()), src.solver.as_str())).map_err(|e| e.to_string())
        })?;
        eval(&ctx, "globalThis.__go=(id,f)=>Promise.resolve().then(f).then(v=>__done(id,true,String(v)),e=>__done(id,false,String(e&&e.message||e)));1", "go")?;

        let mut waiting: HashMap<u32, Sender<Result<String, String>>> = HashMap::new();
        let mut next = 0u32;
        let mut quit = false;
        // a message the wait below took off the queue: first in line
        let mut held: Option<Net> = None;
        loop {
            // what the app asks
            loop {
                match jobs.try_recv() {
                    Ok(j) => {
                        next += 1;
                        let (code, reply) = match j {
                            Job::Video(v, hl, gl, cold, r) => (format!("__go({next},()=>window.__thSabr.native({},{},{},{cold}))", js(&v), js(&hl), js(&gl)), Some(r)),
                            Job::Mint(v, r) => (format!("__go({next},()=>window.__thSabr.mint({}))", js(&v)), Some(r)),
                            Job::Refused => ("window.__thSabr.refused()".into(), None),
                        };
                        if let Some(r) = reply { waiting.insert(next, r); }
                        if let Err(e) = eval(&ctx, &code, "job") {
                            if let Some(r) = waiting.remove(&next) { let _ = r.send(Err(e)); }
                        }
                    }
                    Err(std::sync::mpsc::TryRecvError::Empty) => break,
                    Err(std::sync::mpsc::TryRecvError::Disconnected) => { quit = true; break; }
                }
            }
            // the network's answers, as the page's fetch wants them
            while let Some(n) = held.take().or_else(|| net_rx.try_recv().ok()) {
                ctx.with(|ctx| {
                    let g = ctx.globals();
                    let r = match n {
                        Net::Head(id, st, h) => g.get::<_, Function>("__thFetchHead").and_then(|f| f.call::<_, ()>((id, st, h))),
                        Net::Data(id, b) => g.get::<_, Function>("__thFetchData").and_then(|f| f.call::<_, ()>((id, b64e(&b)))),
                        Net::End(id, e) => { aborts.borrow_mut().remove(&id); g.get::<_, Function>("__thFetchEnd").and_then(|f| f.call::<_, ()>((id, e))) }
                    };
                    if let Err(e) = r.catch(&ctx) { eprintln!("thplay-js: {e}"); }
                });
            }
            // promise jobs
            loop {
                match rt.execute_pending_job() {
                    Ok(true) => continue,
                    Ok(false) => break,
                    Err(e) => { eprintln!("thplay-js: job: {e:?}"); }
                }
            }
            // a timer that's due
            let due = {
                let mut t = timers.borrow_mut();
                t.sort_by_key(|x| x.0);
                if t.first().is_some_and(|x| x.0 <= Instant::now()) { Some(t.remove(0).1) } else { None }
            };
            if let Some(f) = due {
                ctx.with(|ctx| {
                    if let Err(e) = f.restore(&ctx).and_then(|f| f.call::<_, ()>(())).catch(&ctx) { eprintln!("thplay-js: timer: {e}"); }
                });
                continue;
            }
            for (id, ok, v) in done.borrow_mut().drain(..) {
                if let Some(r) = waiting.remove(&id) { let _ = r.send(if ok { Ok(v) } else { Err(v) }); }
            }
            if quit && waiting.is_empty() { break; }
            // nothing to do now: sleep until the next timer, an answer from the network, or the app
            let until = timers.borrow().first().map(|x| x.0.saturating_duration_since(Instant::now())).unwrap_or(Duration::from_millis(20));
            match net_rx.recv_timeout(until.min(Duration::from_millis(20))) {
                Ok(n) => held = Some(n),
                Err(RecvTimeoutError::Timeout) | Err(RecvTimeoutError::Disconnected) => {}
            }
        }
        timers.borrow_mut().clear();
        Ok(())
    }
}

fn eval(ctx: &Context, code: &str, name: &str) -> Result<(), String> {
    ctx.with(|ctx| ctx.eval::<Value, _>(code).catch(&ctx).map(|_| ()).map_err(|e| format!("{name}: {e}")))
}

fn js(s: &str) -> String { serde_json::Value::String(s.into()).to_string() }

fn agent() -> ureq::Agent {
    let mut b = ureq::AgentBuilder::new().timeout_connect(Duration::from_secs(15)).timeout_read(Duration::from_secs(60)).redirects(8);
    if let Some(p) = std::env::var("HTTPS_PROXY").ok().or_else(|| std::env::var("https_proxy").ok()).filter(|p| !p.is_empty()) {
        if let Ok(p) = ureq::Proxy::new(p) { b = b.proxy(p); }
    }
    b.build()
}

/// one request of the page's, on its own thread: the head, the body in pieces, the end
fn fetch(agent: &ureq::Agent, id: u32, json: &str, stop: &AtomicBool, tx: &Sender<Net>) {
    let end = |e: String| { let _ = tx.send(Net::End(id, e)); };
    let o: serde_json::Value = match serde_json::from_str(json) { Ok(o) => o, Err(e) => return end(e.to_string()) };
    let url = o["url"].as_str().unwrap_or_default();
    if std::env::var_os("THPLAY_JS_LOG").is_some() { eprintln!("[net] {} {}", o["method"].as_str().unwrap_or("GET"), &url[..url.len().min(90)]); }
    let mut r = agent.request(o["method"].as_str().unwrap_or("GET"), url);
    if let Some(h) = o["headers"].as_object() {
        for (k, v) in h {
            // no decompression here: the server must send the bytes as they are
            if k.eq_ignore_ascii_case("accept-encoding") || k.eq_ignore_ascii_case("content-length") || k.eq_ignore_ascii_case("host") { continue; }
            if let Some(v) = v.as_str() { r = r.set(k, v); }
        }
    }
    let res = match o["body"].as_str() { Some(b) => r.send_bytes(&b64d(b)), None => r.call() };
    let res = match res {
        Ok(x) => x,
        Err(ureq::Error::Status(_, x)) => x,
        Err(e) => return end(e.to_string()),
    };
    let mut h = serde_json::Map::new();
    for n in res.headers_names() {
        if let Some(v) = res.header(&n) { h.insert(n.to_ascii_lowercase(), v.into()); }
    }
    let _ = tx.send(Net::Head(id, res.status(), serde_json::Value::Object(h).to_string()));
    let mut rd = res.into_reader();
    let mut buf = vec![0u8; 64 << 10];
    loop {
        if stop.load(Ordering::Relaxed) { return end("AbortError".into()); }
        match rd.read(&mut buf) {
            Ok(0) => return end(String::new()),
            Ok(n) => { if tx.send(Net::Data(id, buf[..n].to_vec())).is_err() { return; } }
            Err(e) => return end(e.to_string()),
        }
    }
}

/// the token YouTube's web minter gives while BotGuard is not ready yet: 22 08, two random bytes, 0, the minter's
/// state (2 starting, 5 taking the snapshot, 6 waiting for the integrity token), the Unix second; all after the two
/// random bytes XORed with them in turn
pub fn cold_token(state: u8) -> Vec<u8> {
    let mut r = [0u8; 2];
    getrandom::getrandom(&mut r).expect("random bytes");
    let t = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map_or(0, |d| d.as_secs()) as u32;
    let mut c = vec![r[0], r[1], 0, state];
    c.extend_from_slice(&t.to_be_bytes());
    for p in 2..c.len() { c[p] ^= c[p % 2]; }
    let mut f = vec![0x22, c.len() as u8];
    f.extend(c);
    f
}

/// a client playback nonce: 16 of YouTube's 64 letters
fn cpn() -> String {
    const A: &[u8] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    let mut b = [0u8; 16];
    getrandom::getrandom(&mut b).expect("random bytes");
    b.iter().map(|x| A[(x & 63) as usize] as char).collect()
}

/// base64, either alphabet, padding or not
pub fn b64d(s: &str) -> Vec<u8> {
    let v = |c: u8| -> Option<u32> {
        Some(match c {
            b'A'..=b'Z' => c - b'A',
            b'a'..=b'z' => c - b'a' + 26,
            b'0'..=b'9' => c - b'0' + 52,
            b'+' | b'-' => 62,
            b'/' | b'_' => 63,
            _ => return None,
        } as u32)
    };
    let (mut out, mut acc, mut n) = (Vec::with_capacity(s.len() * 3 / 4), 0u32, 0);
    for c in s.bytes().filter_map(v) {
        acc = acc << 6 | c;
        n += 6;
        if n >= 8 { n -= 8; out.push((acc >> n) as u8); acc &= (1 << n) - 1; }
    }
    out
}

pub fn b64e(b: &[u8]) -> String {
    const A: &[u8] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut o = String::with_capacity(b.len().div_ceil(3) * 4);
    for c in b.chunks(3) {
        let n = (c[0] as u32) << 16 | (*c.get(1).unwrap_or(&0) as u32) << 8 | *c.get(2).unwrap_or(&0) as u32;
        for i in 0..4 {
            o.push(if i <= c.len() { A[(n >> (18 - 6 * i) & 63) as usize] as char } else { '=' });
        }
    }
    o
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn base64_both_ways() {
        for s in [&b""[..], b"f", b"fo", b"foo", b"foob", b"\xff\xfe\x00\x10"] {
            assert_eq!(b64d(&b64e(s)), s);
        }
        assert_eq!(b64e(b"foob"), "Zm9vYg==");
        assert_eq!(b64d("-_8"), b64d("+/8="));
    }
    #[test]
    fn a_cold_token_as_the_web_makes_it() {
        let t = cold_token(6);
        assert_eq!((t.len(), t[0], t[1]), (10, 0x22, 8));
        let open: Vec<u8> = (4..10).map(|p| t[p] ^ t[2 + p % 2]).collect();
        assert_eq!(&open[..2], &[0, 6]);
        let s = u32::from_be_bytes(open[2..6].try_into().unwrap()) as u64;
        let now = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_secs();
        assert!(now.abs_diff(s) < 5);
    }
}
