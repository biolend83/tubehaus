//! TubeHaus engine: Rust host + engine.js. The same C functions as the Kotlin/Native library (native/src/Api.kt):
//! thn_init(config, http) once, thn_call(method, json args) → {"ok": value} or {"error", "kind"}, thn_free.
//! This engine does its own HTTP, so the app's http callback is ignored (and thn_http_done does nothing).

pub mod cache;
pub mod host;
pub mod js;
pub mod store;
pub mod text;
#[cfg(target_os = "android")]
mod android;

use std::ffi::{c_char, c_int, c_void, CStr, CString};
use std::path::PathBuf;

use serde_json::{json, Value};

pub use js::Failure;

/// search filters and channel tabs, as YouTube.kt names them
fn filter_params(f: &str) -> Value {
    match f {
        "VIDEOS" => json!("EgIQAQ%3D%3D"),
        "CHANNELS" => json!("EgIQAg%3D%3D"),
        "PLAYLISTS" => json!("EgIQAw%3D%3D"),
        "SHORT" => json!("EgIYAQ%3D%3D"),
        _ => Value::Null,
    }
}
const TAB_VIDEOS: &str = "EgZ2aWRlb3PyBgQKAjoA";

fn fail(message: impl Into<String>, kind: &str) -> Failure { Failure { message: message.into(), kind: kind.into() } }

/// one engine call by the app's name for it, arguments by name (as Api.kt takes them). An answer YouTube gave a
/// moment ago comes back at once, and a call the same as one on its way waits for that one (cache.rs).
pub fn call(method: &str, a: &Value) -> Result<Value, Failure> {
    match method {
        // calls to make now and keep for when the app asks: [{"method", "args"}], answered at once
        "prefetch" => {
            for c in a["calls"].as_array().into_iter().flatten().take(12) {
                let (m, args) = (c["method"].as_str().unwrap_or("").to_string(), c["args"].clone());
                if cache::ttl(&m).is_some() { std::thread::spawn(move || { let _ = ahead(&m, &args); }); }
            }
            Ok(json!(true))
        }
        "forget" => { cache::clear(); Ok(json!(true)) }
        _ => match cache::ttl(method) {
            Some(ttl) if a["fresh"].as_bool() != Some(true) => {
                let r = cache::get_or(method, a, ttl, || call_now(method, a));
                // the next page of a search, ready before the list is scrolled to its end
                if method == "search" || method == "searchMore" {
                    if let Some(t) = r.as_ref().ok().and_then(|v| v["next"].as_str()).map(String::from) {
                        std::thread::spawn(move || { let _ = ahead("searchMore", &json!({ "token": t })); });
                    }
                }
                r
            }
            Some(ttl) => { let r = call_now(method, a); cache::put(method, a, ttl, &r); r }
            None => call_now(method, a),
        },
    }
}

/// a call made before the app asks: kept, and it starts nothing further (one page ahead, not all of them)
fn ahead(method: &str, a: &Value) -> Result<Value, Failure> {
    match cache::ttl(method) {
        Some(ttl) => cache::get_or(method, a, ttl, || call_now(method, a)),
        None => Ok(Value::Null),
    }
}

fn call_now(method: &str, a: &Value) -> Result<Value, Failure> {
    let s = |k: &str| -> Value { a.get(k).cloned().unwrap_or(Value::Null) };
    let need = |k: &str| -> Result<Value, Failure> {
        match a.get(k) {
            Some(v) if !v.is_null() => Ok(v.clone()),
            _ => Err(fail(format!("{method} needs \"{k}\""), "OTHER")),
        }
    };
    let start_over = || { let _ = js::call("recStartOver", json!([])); };
    match method {
        // ------------------------------------------------------------ the app's own
        "open" => {
            let d = need("dir")?;
            let dir = d.as_str().unwrap_or("").to_string();
            host::CONFIG.lock().unwrap().dir = Some(PathBuf::from(&dir));
            store::open(&dir);
            host::warm();
            Ok(json!(true))
        }
        "tr" => Ok(json!(text::tr(need("s")?.as_str().unwrap_or("")))),
        "compact" => Ok(json!(text::compact(need("n")?.as_i64().unwrap_or(0)))),
        "ago" => Ok(json!(text::ago(need("epoch")?.as_i64().unwrap_or(0)))),
        "diag" => Ok(json!(format!("thcore {} / engine.js {}", env!("CARGO_PKG_VERSION"), js::source().1))),
        // ------------------------------------------------------------ the app's data (store.rs) and what it learns (engine.js)
        "searched" => {
            let q = need("q")?.as_str().unwrap_or("").trim().to_string();
            if store::searched(&q) { js::call("searched", json!([q]))?; }
            Ok(json!(true))
        }
        "learn" => {
            let v = need("video")?;
            let id = v["id"].as_str().unwrap_or("").to_string();
            let inl = |l: &str| store::call("inList", &json!({ "list": l, "id": id })).and_then(|r| r.ok()).and_then(|x| x.as_bool()).unwrap_or(false);
            let (liked, disliked) = (inl("likes"), inl("dislikes"));
            js::call("learn", json!([v, s("keywords"), s("watchedSec"), s("lengthSec"), liked, disliked, s("short").as_bool().unwrap_or(false)]))
        }
        "rememberRelated" => js::call("rememberRelated", json!([need("id")?, s("related")])),
        "notInterested" => js::call("notInterested", json!([need("video")?, s("channel").as_bool().unwrap_or(false)])),
        "resetTaste" => { store::set_from_script("taste", json!({})); start_over(); Ok(json!(true)) }
        "home" => js::call("home", json!([s("n").as_i64().unwrap_or(60), s("skip")])),
        "discover" => js::call("discover", json!([s("n").as_i64().unwrap_or(40), s("skip")])),
        "shortsFeed" => js::call("shortsFeed", json!([s("n").as_i64().unwrap_or(10), s("skip"), s("seeds")])),
        "homeAgain" => { start_over(); Ok(json!(true)) }
        "needsTopics" => js::call("needsTopics", json!([])),
        "setTopics" => js::call("setTopics", json!([s("picked"), s("all")])),
        "subsFeed" => js::call("subsFeed", json!([s("force").as_bool().unwrap_or(false)])),
        "subsCached" => js::call("subsCached", json!([])),
        "sourceOf" => js::call("sourceOf", json!([need("id")?])),
        "profiles" => store::profiles(),
        "switchProfile" => { let r = store::switch_profile(need("name")?.as_str().unwrap_or("")); start_over(); r }
        m if store::has(m) => {
            let r = store::call(m, a).unwrap_or_else(|| Err(fail("no store", "OTHER")));
            // another person's (or no) taste and subscriptions: what Home showed and read doesn't count for them
            if matches!(m, "switchPerson" | "eraseAll") { start_over(); }
            if matches!(m, "subscribe" | "unsubscribeAll") { let _ = js::call("feedStartOver", json!([])); }
            r
        }
        "setLang" => { host::CONFIG.lock().unwrap().hl = need("lang")?.as_str().unwrap_or("en").to_string(); Ok(json!(true)) }
        "engineVersion" => Ok(json!(js::source().1)),
        "fetch" => {
            let url = need("url")?;
            host::http("GET", url.as_str().unwrap_or(""), &[], None).map(|(_, b)| json!(b)).map_err(|e| fail(e, "NETWORK"))
        }
        // ------------------------------------------------------------ YouTube, through engine.js
        "search" => js::call("search", json!([need("q")?, filter_params(s("filter").as_str().unwrap_or("ALL"))])),
        "searchMore" => js::call("searchMore", json!([need("token")?])),
        "suggestions" => js::call("suggestions", json!([need("q")?])),
        "stream" => js::call("stream", json!([need("id")?])),
        "details" => js::call("details", json!([need("id")?])),
        "relatedMore" => js::call("relatedMore", json!([need("token")?])),
        "comments" => js::call("comments", json!([need("token")?])),
        "shortsAfter" => js::call("shortsAfter", json!([need("seed")?, s("cont")])),
        "channel" => {
            // no "params" at all: the Videos tab; params: null: the channel's home
            let p = match a.get("params") { None => json!(TAB_VIDEOS), Some(v) => v.clone() };
            js::call("channel", json!([need("id")?, p]))
        }
        "channelSearch" => js::call("channelSearch", json!([need("id")?, need("q")?])),
        "channelAbout" => js::call("channelAbout", json!([need("token")?])),
        "shelvesMore" => js::call("shelvesMore", json!([need("token")?, need("channelId")?])),
        "postsMore" => js::call("postsMore", json!([need("token")?])),
        "browseMore" => js::call("browseMore", json!([need("token")?])),
        "playlist" => js::call("playlist", json!([need("id")?])),
        "resolve" => js::call("resolve", json!([need("url")?])),
        "feed" => js::call("feed", json!([need("channelId")?])),
        "chat" => js::call("chat", json!([need("token")?, s("replay"), s("offsetMs")])),
        // ------------------------------------------------------------ music and the watch page's extras
        "musicSearch" => js::call("musicSearch", json!([need("q")?])),
        "musicRadio" => js::call("musicRadio", json!([need("id")?])),
        "musicMix" => js::call("musicMix", json!([need("id")?, s("video")])),
        "songsFor" => js::call("songsFor", json!([need("q")?])),
        "musicVideoOf" => js::call("musicVideoOf", json!([need("id")?])),
        "album" => js::call("album", json!([need("id")?])),
        "artist" => js::call("artist", json!([need("id")?])),
        "lyrics" => js::call("lyrics", json!([need("song")?])),
        "sponsor" => js::call("sponsor", json!([need("id")?, s("auto")])),
        "dearrow" => js::call("dearrow", json!([need("id")?])),
        "dislikes" => js::call("dislikes", json!([need("id")?])),
        "storyboard" => js::call("storyboard", json!([s("spec"), s("ms"), s("dur")])),
        "captionText" => js::call("captionText", json!([need("url")?])),
        _ => Err(fail(format!("no call \"{method}\" in this engine yet"), "OTHER")),
    }
}

// ------------------------------------------------------------------ the C functions

/// {"lang", "region", "dir"?}; 1 when ready
#[no_mangle]
pub unsafe extern "C" fn thn_init(config: *const c_char, _http: *const c_void) -> c_int {
    let c: Value = if config.is_null() { json!({}) } else {
        serde_json::from_str(&CStr::from_ptr(config).to_string_lossy()).unwrap_or(json!({}))
    };
    let mut cfg = host::CONFIG.lock().unwrap();
    if let Some(l) = c["lang"].as_str() { cfg.hl = l.to_string(); }
    if let Some(r) = c["region"].as_str() { cfg.gl = r.to_string(); }
    if let Some(d) = c["dir"].as_str() { cfg.dir = Some(PathBuf::from(d)); }
    drop(cfg);
    host::warm();
    1
}

#[no_mangle]
pub unsafe extern "C" fn thn_call(method: *const c_char, args: *const c_char) -> *mut c_char {
    let m = if method.is_null() { String::new() } else { CStr::from_ptr(method).to_string_lossy().into_owned() };
    let a = if args.is_null() { String::new() } else { CStr::from_ptr(args).to_string_lossy().into_owned() };
    CString::new(answer(&m, &a)).unwrap_or_default().into_raw()
}

/// one call as the C functions (and Android's) answer it: {"ok": value} or {"error", "kind"}
pub fn answer(method: &str, args: &str) -> String {
    let a: Value = serde_json::from_str(args).unwrap_or(json!({}));
    match std::panic::catch_unwind(|| call(method, &a)) {
        Ok(Ok(v)) => json!({ "ok": v }),
        Ok(Err(e)) => json!({ "error": e.message, "kind": e.kind }),
        Err(_) => json!({ "error": "the engine failed", "kind": "OTHER" }),
    }.to_string()
}

/// the settings thn_init takes: {"lang", "region", "dir"?}
pub fn init(config: &str) {
    let c: Value = serde_json::from_str(config).unwrap_or(json!({}));
    let mut cfg = host::CONFIG.lock().unwrap();
    if let Some(l) = c["lang"].as_str() { cfg.hl = l.to_string(); }
    if let Some(r) = c["region"].as_str() { cfg.gl = r.to_string(); }
    if let Some(d) = c["dir"].as_str() { cfg.dir = Some(PathBuf::from(d)); }
    drop(cfg);
    std::thread::spawn(host::warm);
}

#[no_mangle]
pub unsafe extern "C" fn thn_free(p: *mut c_char) {
    if !p.is_null() { drop(CString::from_raw(p)); }
}

/// the Kotlin engine's way back for the app's HTTP; nothing to do here
#[no_mangle]
pub unsafe extern "C" fn thn_http_done(_ctx: *mut c_void, _status: c_int, _body: *const u8, _len: i64) {}
