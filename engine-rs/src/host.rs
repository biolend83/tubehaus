//! What engine.js asks the app for: HTTP, the visitor identity, a new identity, a pause.
//! The same rules as the iPad/Apple TV host (tvos/Sources/Engine.swift): YouTube's API is retried on 429/503
//! (1-2 s, then 3-6 s, two retries, every YouTube request waits that out), the visitor is kept a week and
//! replaced at most twice in six hours.

use std::io::Read;
use std::path::PathBuf;
use std::sync::{Mutex, OnceLock};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use serde_json::{json, Value};

/// the app's language and region, and where its data lives
pub struct Config {
    pub hl: String,
    pub gl: String,
    pub dir: Option<PathBuf>,
}

pub static CONFIG: Mutex<Config> = Mutex::new(Config { hl: String::new(), gl: String::new(), dir: None });

pub fn hl() -> String { let c = CONFIG.lock().unwrap(); if c.hl.is_empty() { "en".into() } else { c.hl.clone() } }
pub fn gl() -> String { let c = CONFIG.lock().unwrap(); if c.gl.is_empty() { "US".into() } else { c.gl.clone() } }
pub fn dir() -> Option<PathBuf> { CONFIG.lock().unwrap().dir.clone() }

/// one request from engine.js, answered as the JSON it expects
pub fn answer(req: &Value) -> String {
    match req["kind"].as_str().unwrap_or("") {
        "visitor" => json!({ "value": visitor() }).to_string(),
        // the app's own files, for the recommenders (store.rs)
        "store" => match req["op"].as_str().unwrap_or("") {
            "get" => crate::store::file_for_script(req["file"].as_str().unwrap_or("")).to_string(),
            "set" => crate::store::set_from_script(req["file"].as_str().unwrap_or(""), req["value"].clone()).to_string(),
            "libView" => crate::store::lib_view().to_string(),
            _ => json!({ "error": "unknown store request" }).to_string(),
        },
        "reroll" => json!({ "value": reroll() }).to_string(),
        "sleep" => {
            let ms = req["ms"].as_f64().unwrap_or(0.0).clamp(0.0, 60_000.0);
            std::thread::sleep(Duration::from_millis(ms as u64));
            "{}".into()
        }
        "http" => {
            let headers: Vec<(String, String)> = req["headers"].as_object()
                .map(|h| h.iter().filter_map(|(k, v)| v.as_str().map(|v| (k.clone(), v.to_string()))).collect())
                .unwrap_or_default();
            match http(req["method"].as_str().unwrap_or("GET"), req["url"].as_str().unwrap_or(""), &headers, req["body"].as_str()) {
                Ok((status, body)) if req["parse"].as_bool() == Some(true) && (200..300).contains(&status) => {
                    match serde_json::from_str::<Value>(&body) {
                        Ok(mut v) => { prune(&mut v); format!("{{\"status\":{status},\"json\":{}}}", v) }
                        Err(_) => json!({ "status": status, "body": body }).to_string(),
                    }
                }
                Ok((status, body)) => json!({ "status": status, "body": body }).to_string(),
                Err(e) => json!({ "error": e }).to_string(),
            }
        }
        k => json!({ "error": format!("unknown request {k}") }).to_string(),
    }
}

/// what YouTube sends for its own logging and screen readers, which the engine never reads: about a third of a search
const UNREAD: [&str; 6] = ["clickTrackingParams", "trackingParams", "loggingDirectives", "serviceTrackingParams", "accessibility", "accessibilityData"];

fn prune(v: &mut Value) {
    match v {
        Value::Object(m) => {
            for k in UNREAD { m.shift_remove(k); }
            for (_, x) in m.iter_mut() { prune(x); }
        }
        Value::Array(a) => for x in a.iter_mut() { prune(x); },
        _ => {}
    }
}

/// the first call's waits done early: the visitor identity, the TLS connection to YouTube, the script loaded
pub fn warm() {
    std::thread::spawn(|| {
        let _ = crate::js::call("ping", json!([]));
        if visitor().is_some() { let _ = once("GET", "https://www.youtube.com/generate_204", &[], None); }
    });
}

// ------------------------------------------------------------------ HTTP

fn agent() -> &'static ureq::Agent {
    static A: OnceLock<ureq::Agent> = OnceLock::new();
    A.get_or_init(|| {
        let mut b = ureq::AgentBuilder::new()
            .timeout_connect(Duration::from_secs(15))
            .timeout(Duration::from_secs(30))
            .redirects(8)
            .max_idle_connections_per_host(8);
        if let Some(p) = std::env::var("HTTPS_PROXY").ok().or_else(|| std::env::var("https_proxy").ok()).filter(|p| !p.is_empty()) {
            if let Ok(p) = ureq::Proxy::new(p) { b = b.proxy(p); }
        }
        b.build()
    })
}

/// until when every YouTube request waits after a "too many requests"
static COOL_UNTIL: Mutex<Option<Instant>> = Mutex::new(None);

fn cool() {
    let until = *COOL_UNTIL.lock().unwrap();
    if let Some(u) = until {
        let w = u.saturating_duration_since(Instant::now()).min(Duration::from_secs(6));
        if !w.is_zero() { std::thread::sleep(w); }
    }
}

fn pause_for(attempt: u32) -> Duration {
    let base = if attempt == 0 { 1.0 } else { 3.0 };
    let p = Duration::from_secs_f64(base + base * rand01());
    let mut c = COOL_UNTIL.lock().unwrap();
    let t = Instant::now() + p;
    if c.map_or(true, |x| x < t) { *c = Some(t); }
    p
}

fn rand01() -> f64 {
    let n = SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.subsec_nanos()).unwrap_or(0);
    (n % 1000) as f64 / 1000.0
}

/// any status comes back with its body; Err only when there was no answer at all
pub fn http(method: &str, url: &str, headers: &[(String, String)], body: Option<&str>) -> Result<(u16, String), String> {
    let youtube = url.starts_with("https://www.youtube.com/youtubei/") || url.starts_with("https://music.youtube.com/youtubei/");
    let mut attempt = 0;
    let mut retried = false;
    loop {
        if youtube { cool(); }
        // a kept connection YouTube has closed meanwhile fails at once: once more on a new one
        let r = match once(method, url, headers, body) { Ok(r) => r, Err(_) if !retried => { retried = true; once(method, url, headers, body)? } Err(e) => return Err(e) };
        if !(youtube && (r.0 == 429 || r.0 == 503) && attempt < 2) { return Ok(r); }
        std::thread::sleep(pause_for(attempt));
        attempt += 1;
    }
}

fn once(method: &str, url: &str, headers: &[(String, String)], body: Option<&str>) -> Result<(u16, String), String> {
    let t = Instant::now();
    let r = once_inner(method, url, headers, body);
    if std::env::var_os("THCORE_TIMING").is_some() {
        let n = r.as_ref().map(|x| x.1.len()).unwrap_or(0);
        eprintln!("  net {:>4} ms {:>8} B  {}", t.elapsed().as_millis(), n, url.split('?').next().unwrap_or(url));
    }
    r
}

fn once_inner(method: &str, url: &str, headers: &[(String, String)], body: Option<&str>) -> Result<(u16, String), String> {
    let mut r = agent().request(method, url);
    for (k, v) in headers {
        if k.eq_ignore_ascii_case("content-length") || k.eq_ignore_ascii_case("host") { continue; }
        r = r.set(k, v);
    }
    let res = match body { Some(b) => r.send_string(b), None => r.call() };
    let res = match res {
        Ok(x) => x,
        Err(ureq::Error::Status(_, x)) => x,
        Err(e) => return Err(e.to_string()),
    };
    let status = res.status();
    let mut out = Vec::new();
    res.into_reader().take(64 << 20).read_to_end(&mut out).map_err(|e| e.to_string())?;
    Ok((status, String::from_utf8_lossy(&out).into_owned()))
}

// ------------------------------------------------------------------ the visitor identity

const KEEP_FOR: u64 = 7 * 24 * 3600;
const REROLL_LIMIT: usize = 2;
const REROLL_WINDOW: Duration = Duration::from_secs(6 * 3600);
const WEB_VERSION: &str = "2.20260708.00.00";
const WEB_AGENT: &str = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/138.0.0.0 Safari/537.36";

/// the identity carries the region it was made in (#438): another region set, another identity
struct Visitor {
    value: Option<String>,
    gl: String,
    rerolls: Vec<Instant>,
}

static VISITOR: Mutex<Visitor> = Mutex::new(Visitor { value: None, gl: String::new(), rerolls: Vec::new() });

fn now_sec() -> u64 { SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_secs()).unwrap_or(0) }

fn visitor_file() -> Option<PathBuf> { dir().map(|d| d.join("engine-visitor.json")) }

pub fn visitor() -> Option<String> {
    let region = gl();
    let mut v = VISITOR.lock().unwrap();
    if v.gl == region { if let Some(x) = &v.value { return Some(x.clone()); } }
    v.gl = region.clone();
    if let Some(saved) = visitor_file().and_then(|f| std::fs::read_to_string(f).ok()).and_then(|t| serde_json::from_str::<Value>(&t).ok()) {
        let at = saved["at"].as_u64().unwrap_or(0);
        if let Some(s) = saved["value"].as_str().filter(|s| !s.is_empty()) {
            if now_sec().saturating_sub(at) < KEEP_FOR && saved["gl"].as_str() == Some(region.as_str()) {
                v.value = Some(s.to_string());
                return v.value.clone();
            }
        }
    }
    v.value = fetch_visitor();
    v.value.clone()
}

pub fn reroll() -> bool {
    let mut v = VISITOR.lock().unwrap();
    let now = Instant::now();
    v.rerolls.retain(|t| now.duration_since(*t) < REROLL_WINDOW);
    if v.rerolls.len() >= REROLL_LIMIT { return false; }
    v.rerolls.push(now);
    match fetch_visitor() {
        Some(x) => { v.value = Some(x); true }
        None => false,
    }
}

fn fetch_visitor() -> Option<String> {
    let body = json!({ "context": { "client": { "clientName": "WEB", "clientVersion": WEB_VERSION, "hl": hl(), "gl": gl(), "userAgent": WEB_AGENT } } }).to_string();
    let h = |k: &str, v: &str| (k.to_string(), v.to_string());
    let headers = vec![
        h("User-Agent", WEB_AGENT), h("X-YouTube-Client-Name", "1"), h("X-YouTube-Client-Version", WEB_VERSION),
        h("Origin", "https://www.youtube.com"), h("Referer", "https://www.youtube.com/"),
        h("Accept-Language", &hl()), h("Content-Type", "application/json"),
    ];
    let (status, text) = http("POST", "https://www.youtube.com/youtubei/v1/visitor_id?prettyPrint=false", &headers, Some(&body)).ok()?;
    if status != 200 { return None; }
    let d: Value = serde_json::from_str(&text).ok()?;
    let v = d["responseContext"]["visitorData"].as_str().filter(|s| !s.is_empty())?.to_string();
    if let Some(f) = visitor_file() {
        let _ = std::fs::write(f, json!({ "value": v, "at": now_sec(), "gl": gl() }).to_string());
    }
    Some(v)
}
