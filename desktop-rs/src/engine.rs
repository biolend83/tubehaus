//! The shared Kotlin engine (libtubehaus, built by native/): every YouTube call goes through thn_call as JSON.
//! The engine does no networking of its own: it asks through [http], which fetches with ureq on a thread of its
//! own and hands the answer back with thn_http_done.

use std::ffi::{c_char, c_int, c_void, CStr, CString};
use std::io::Read;
use std::sync::OnceLock;
use std::time::Duration;

use libloading::Library;
use serde::de::DeserializeOwned;
use serde_json::{json, Value};

type HttpFn = unsafe extern "C" fn(ctx: *mut c_void, method: *const c_char, url: *const c_char, headers: *const c_char,
                                   body: *const u8, len: i64, timeout_ms: i64);
type InitFn = unsafe extern "C" fn(config: *const c_char, http: Option<HttpFn>) -> c_int;
type CallFn = unsafe extern "C" fn(method: *const c_char, args: *const c_char) -> *mut c_char;
type FreeFn = unsafe extern "C" fn(p: *mut c_char);
type DoneFn = unsafe extern "C" fn(ctx: *mut c_void, status: c_int, body: *const u8, len: i64);

struct Lib {
    _lib: Library,
    call: CallFn,
    free: FreeFn,
    done: DoneFn,
}

static LIB: OnceLock<Lib> = OnceLock::new();
static AGENT: OnceLock<ureq::Agent> = OnceLock::new();

/// what went wrong, as the engine names it (YtError's kinds, or NETWORK / OTHER)
#[derive(Debug, Clone)]
pub struct EngineError {
    pub text: String,
    pub kind: String,
}

impl std::fmt::Display for EngineError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result { f.write_str(&self.text) }
}

fn lib_name() -> &'static str {
    if cfg!(windows) { "tubehaus.dll" } else if cfg!(target_os = "macos") { "libtubehaus.dylib" } else { "libtubehaus.so" }
}

/// the library next to the app (or in its Frameworks on a Mac)
fn find() -> Vec<std::path::PathBuf> {
    let mut at = Vec::new();
    if let Ok(exe) = std::env::current_exe() {
        if let Some(dir) = exe.parent() {
            at.push(dir.join(lib_name()));
            at.push(dir.join("../Frameworks").join(lib_name()));
            at.push(dir.join("../lib").join(lib_name()));
        }
    }
    at.push(lib_name().into());
    at
}

/// loads the engine and tells it the app's language and region; false when it isn't there
pub fn start(lang: &str, region: &str) -> Result<(), String> {
    if LIB.get().is_some() { return Ok(()); }
    let mut last = String::from("not found");
    for p in find() {
        let lib = match unsafe { Library::new(&p) } { Ok(l) => l, Err(e) => { last = e.to_string(); continue } };
        let (init, call, free, done) = unsafe {
            let init: InitFn = *lib.get::<InitFn>(b"thn_init\0").map_err(|e| e.to_string())?;
            let call: CallFn = *lib.get::<CallFn>(b"thn_call\0").map_err(|e| e.to_string())?;
            let free: FreeFn = *lib.get::<FreeFn>(b"thn_free\0").map_err(|e| e.to_string())?;
            let done: DoneFn = *lib.get::<DoneFn>(b"thn_http_done\0").map_err(|e| e.to_string())?;
            (init, call, free, done)
        };
        let _ = LIB.set(Lib { _lib: lib, call, free, done });
        let config = json!({
            "lang": lang, "region": region,
            "os": std::env::consts::OS, "arch": std::env::consts::ARCH,
        }).to_string();
        let c = CString::new(config).unwrap();
        if unsafe { init(c.as_ptr(), Some(http)) } != 1 { return Err("the engine didn't start".into()); }
        return Ok(());
    }
    Err(format!("{} {last}", lib_name()))
}

/// one engine call; blocks until it answers, so it belongs on a worker thread
pub fn call_raw(method: &str, args: Value) -> Result<Value, EngineError> {
    let l = LIB.get().ok_or(EngineError { text: "engine not loaded".into(), kind: "OTHER".into() })?;
    let m = CString::new(method).unwrap();
    let a = CString::new(args.to_string()).unwrap();
    let p = unsafe { (l.call)(m.as_ptr(), a.as_ptr()) };
    if p.is_null() { return Err(EngineError { text: "no answer".into(), kind: "OTHER".into() }); }
    let text = unsafe { CStr::from_ptr(p) }.to_string_lossy().into_owned();
    unsafe { (l.free)(p) };
    let mut v: Value = serde_json::from_str(&text).map_err(|e| EngineError { text: e.to_string(), kind: "OTHER".into() })?;
    if let Some(ok) = v.get_mut("ok") { return Ok(ok.take()); }
    Err(EngineError {
        text: v["error"].as_str().unwrap_or("failed").into(),
        kind: v["kind"].as_str().unwrap_or("OTHER").into(),
    })
}

pub fn call<T: DeserializeOwned>(method: &str, args: Value) -> Result<T, EngineError> {
    let v = call_raw(method, args)?;
    serde_json::from_value(v).map_err(|e| EngineError { text: format!("{method}: {e}"), kind: "OTHER".into() })
}

/// a word in the app's language (the shared strings)
pub fn tr(key: &str) -> String {
    call_raw("tr", json!({ "s": key })).ok().and_then(|v| v.as_str().map(String::from)).unwrap_or_else(|| key.to_string())
}

// ------------------------------------------------------------------ the engine's network

fn agent() -> &'static ureq::Agent {
    AGENT.get_or_init(|| ureq::AgentBuilder::new()
        .timeout_connect(Duration::from_secs(15))
        .redirects(8)
        .max_idle_connections_per_host(8)
        .build())
}

struct Ctx(*mut c_void);
unsafe impl Send for Ctx {}

/// called by the engine for each request: copies what it needs and answers from a thread of its own
unsafe extern "C" fn http(ctx: *mut c_void, method: *const c_char, url: *const c_char, headers: *const c_char,
                          body: *const u8, len: i64, timeout_ms: i64) {
    let s = |p: *const c_char| if p.is_null() { String::new() } else { CStr::from_ptr(p).to_string_lossy().into_owned() };
    let (method, url, headers) = (s(method), s(url), s(headers));
    let body = if body.is_null() || len <= 0 { None } else { Some(std::slice::from_raw_parts(body, len as usize).to_vec()) };
    let ctx = Ctx(ctx);
    std::thread::spawn(move || {
        let ctx = ctx;
        let (status, bytes) = fetch(&method, &url, &headers, body.as_deref(), timeout_ms);
        if let Some(l) = LIB.get() {
            unsafe { (l.done)(ctx.0, status, bytes.as_ptr(), bytes.len() as i64) };
        }
    });
}

/// any HTTP status comes back with its body; -1 and the reason when it never connected
fn fetch(method: &str, url: &str, headers: &str, body: Option<&[u8]>, timeout_ms: i64) -> (c_int, Vec<u8>) {
    let mut r = agent().request(method, url).timeout(Duration::from_millis(timeout_ms.max(1000) as u64));
    if let Ok(Value::Object(h)) = serde_json::from_str::<Value>(headers) {
        for (k, v) in h {
            if let Some(v) = v.as_str() { r = r.set(&k, v); }
        }
    }
    let answer = match body { Some(b) => r.send_bytes(b), None => r.call() };
    let resp = match answer {
        Ok(resp) => resp,
        Err(ureq::Error::Status(_, resp)) => resp,
        Err(e) => return (-1, e.to_string().into_bytes()),
    };
    let status = resp.status() as c_int;
    let mut out = Vec::new();
    match resp.into_reader().take(256 << 20).read_to_end(&mut out) {
        Ok(_) => (status, out),
        Err(e) => (-1, e.to_string().into_bytes()),
    }
}
