//! Same calls through the Kotlin engine (libtubehaus from native/) and this one; prints where the answers differ.
//! cargo run --release --example compare -- /path/to/kotlin/libtubehaus.so
//! Keep it short: every call here is two real requests to YouTube.

use std::ffi::{c_char, c_int, c_void, CStr, CString};
use std::io::Read;
use std::sync::OnceLock;
use std::time::{Duration, Instant};

use serde_json::{json, Value};

type HttpFn = unsafe extern "C" fn(*mut c_void, *const c_char, *const c_char, *const c_char, *const u8, i64, i64);
type InitFn = unsafe extern "C" fn(*const c_char, Option<HttpFn>) -> c_int;
type CallFn = unsafe extern "C" fn(*const c_char, *const c_char) -> *mut c_char;
type FreeFn = unsafe extern "C" fn(*mut c_char);
type DoneFn = unsafe extern "C" fn(*mut c_void, c_int, *const u8, i64);

struct Kt { call: CallFn, free: FreeFn, done: DoneFn, _lib: libloading::Library }
static KT: OnceLock<Kt> = OnceLock::new();

struct P(*mut c_void);
unsafe impl Send for P {}

unsafe extern "C" fn http(ctx: *mut c_void, m: *const c_char, u: *const c_char, h: *const c_char, b: *const u8, len: i64, to: i64) {
    let s = |p: *const c_char| if p.is_null() { String::new() } else { CStr::from_ptr(p).to_string_lossy().into_owned() };
    let (m, u, h) = (s(m), s(u), s(h));
    let body = if b.is_null() || len <= 0 { None } else { Some(std::slice::from_raw_parts(b, len as usize).to_vec()) };
    let ctx = P(ctx);
    std::thread::spawn(move || {
        let ctx = ctx;
        let mut agent = ureq::AgentBuilder::new().timeout(Duration::from_millis(to.max(1000) as u64));
        if let Ok(p) = std::env::var("HTTPS_PROXY") { if let Ok(p) = ureq::Proxy::new(p) { agent = agent.proxy(p); } }
        let mut r = agent.build().request(&m, &u);
        if let Ok(Value::Object(h)) = serde_json::from_str::<Value>(&h) { for (k, v) in h { if let Some(v) = v.as_str() { r = r.set(&k, v); } } }
        let res = match body { Some(b) => r.send_bytes(&b), None => r.call() };
        let (st, out) = match res {
            Ok(x) | Err(ureq::Error::Status(_, x)) => { let st = x.status() as c_int; let mut o = Vec::new(); let _ = x.into_reader().read_to_end(&mut o); (st, o) }
            Err(e) => (-1, e.to_string().into_bytes()),
        };
        let k = KT.get().unwrap();
        (k.done)(ctx.0, st, out.as_ptr(), out.len() as i64);
    });
}

fn kotlin(method: &str, args: &Value) -> Result<Value, String> {
    let k = KT.get().unwrap();
    let (m, a) = (CString::new(method).unwrap(), CString::new(args.to_string()).unwrap());
    let p = unsafe { (k.call)(m.as_ptr(), a.as_ptr()) };
    let t = unsafe { CStr::from_ptr(p) }.to_string_lossy().into_owned();
    unsafe { (k.free)(p) };
    let mut v: Value = serde_json::from_str(&t).map_err(|e| e.to_string())?;
    match v.get_mut("ok") { Some(x) => Ok(x.take()), None => Err(format!("{} {}", v["kind"], v["error"])) }
}

/// where two answers differ: missing keys, different kinds of value, list lengths, and the first few values
fn diff(path: &str, a: &Value, b: &Value, out: &mut Vec<String>) {
    if out.len() > 40 { return; }
    match (a, b) {
        (Value::Object(x), Value::Object(y)) => {
            for (k, v) in x {
                match y.get(k) {
                    Some(w) => diff(&format!("{path}.{k}"), v, w, out),
                    None => if !v.is_null() { out.push(format!("{path}.{k}: only Kotlin ({})", short(v))) },
                }
            }
            for (k, v) in y { if !x.contains_key(k) && !v.is_null() { out.push(format!("{path}.{k}: only Rust+JS ({})", short(v))); } }
        }
        (Value::Array(x), Value::Array(y)) => {
            if x.len() != y.len() { out.push(format!("{path}: {} vs {} items", x.len(), y.len())); }
            for (i, (v, w)) in x.iter().zip(y).take(3).enumerate() { diff(&format!("{path}[{i}]"), v, w, out); }
        }
        (Value::Null, _) | (_, Value::Null) if a.is_null() != b.is_null() => out.push(format!("{path}: {} vs {}", short(a), short(b))),
        _ => {
            // urls carry per-request signatures; numbers that tick (views) can move between the two calls
            if path.ends_with(".url") || path.contains("expires") { return; }
            if a != b { out.push(format!("{path}: {} vs {}", short(a), short(b))); }
        }
    }
}

fn short(v: &Value) -> String { let s = v.to_string(); if s.chars().count() > 70 { format!("{}…", s.chars().take(70).collect::<String>()) } else { s } }

fn main() {
    let path = std::env::args().nth(1).expect("path to the Kotlin libtubehaus");
    let lib = unsafe { libloading::Library::new(&path) }.expect("load");
    let (init, call, free, done) = unsafe {
        (*lib.get::<InitFn>(b"thn_init\0").unwrap(), *lib.get::<CallFn>(b"thn_call\0").unwrap(),
         *lib.get::<FreeFn>(b"thn_free\0").unwrap(), *lib.get::<DoneFn>(b"thn_http_done\0").unwrap())
    };
    let _ = KT.set(Kt { call, free, done, _lib: lib });
    let cfg = CString::new(json!({ "lang": "ko", "region": "KR", "os": "linux", "arch": "x86_64" }).to_string()).unwrap();
    assert_eq!(unsafe { init(cfg.as_ptr(), Some(http)) }, 1);
    {
        let mut c = tubehaus::host::CONFIG.lock().unwrap();
        c.hl = "ko".into(); c.gl = "KR".into(); c.dir = Some("/tmp/thcd".into());
    }
    let _ = std::fs::create_dir_all("/tmp/thcd");
    let _ = std::fs::create_dir_all("/tmp/thcd-kt");
    let _ = kotlin("open", &json!({ "dir": "/tmp/thcd-kt" }));
    let _ = kotlin("setLang", &json!({ "lang": "ko" }));

    let calls: Vec<(&str, Value)> = match std::env::args().nth(2) {
        Some(m) => vec![(Box::leak(m.into_boxed_str()) as &str, serde_json::from_str(&std::env::args().nth(3).unwrap_or("{}".into())).unwrap())],
        None => vec![
            ("search", json!({ "q": "아이유" })),
            ("details", json!({ "id": "jNQXAC9IVRw" })),
            ("stream", json!({ "id": "jNQXAC9IVRw" })),
            ("channel", json!({ "id": "UC3SyT4_WLHzN7JmHQwKQZww" })),
            ("suggestions", json!({ "q": "아이" })),
        ],
    };
    for (m, a) in calls {
        let t0 = Instant::now();
        let k = kotlin(m, &a);
        let tk = t0.elapsed().as_millis();
        let t1 = Instant::now();
        let r = tubehaus::call(m, &a).map_err(|e| format!("{} {}", e.kind, e.message));
        let tr = t1.elapsed().as_millis();
        println!("== {m}  Kotlin {tk} ms, Rust+JS {tr} ms");
        match (&k, &r) {
            (Ok(k), Ok(r)) => {
                let mut out = Vec::new();
                diff("", k, r, &mut out);
                if out.is_empty() { println!("   same"); } else { for l in out { println!("   {l}"); } }
            }
            _ => println!("   Kotlin: {}\n   Rust+JS: {}", k.as_ref().map(|_| "ok".to_string()).unwrap_or_else(|e| e.clone()), r.as_ref().map(|_| "ok".to_string()).unwrap_or_else(|e| e.clone())),
        }
    }
}
