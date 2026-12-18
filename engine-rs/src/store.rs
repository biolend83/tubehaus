//! The app's own data, the same files the Kotlin app keeps (data/Store.kt) in the same folder, so a library carries
//! over both ways: library.json, settings.json, taste.json, music.json, stats.json, people.json, profiles.json,
//! taste-own.json, sync-queue.json, avatars.json. Each is held in memory and written back (atomically) a moment after
//! it changes. Every change bumps [rev], which the screens poll to know when to read again.
//!
//! The values stay JSON as they are in the file: a field this version doesn't know (written by a newer app) is kept.

use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Mutex, MutexGuard, OnceLock};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use serde_json::{json, Map, Value};

use crate::Failure;

pub static REV: AtomicU64 = AtomicU64::new(0);

const FILES: [&str; 10] = ["library", "settings", "taste", "music", "stats", "people", "profiles", "taste-own", "sync-queue", "avatars"];
/// what each person has of their own (the channel pictures stay shared)
const OWN: [&str; 8] = ["library", "taste", "settings", "profiles", "sync-queue", "stats", "music", "taste-own"];
const MAX_HIST: usize = 20000;
const MAX_POS: usize = 5000;

struct File {
    v: Value,
    /// changed since it was written, and when
    dirty: Option<Instant>,
    /// the file couldn't be read (held by another program): nothing is written over it until it can be
    unread: bool,
}

pub struct Store {
    base: PathBuf,
    files: HashMap<&'static str, File>,
    pub incognito: bool,
}

static STORE: Mutex<Option<Store>> = Mutex::new(None);

fn fail(m: impl Into<String>) -> Failure { Failure { message: m.into(), kind: "OTHER".into() } }
pub fn now() -> i64 { SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_secs() as i64).unwrap_or(0) }
fn now_ms() -> u128 { SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_millis()).unwrap_or(0) }

pub fn settings_defaults() -> &'static Value {
    static D: OnceLock<Value> = OnceLock::new();
    D.get_or_init(|| serde_json::from_str(include_str!("settings-defaults.json")).unwrap())
}

fn empty(name: &str) -> Value {
    match name {
        "library" => json!({ "subs": {}, "hist": [], "pos": {}, "wl": [], "likes": [], "dislikes": [], "playlists": {}, "groups": [] }),
        "settings" => settings_defaults().clone(),
        "taste" => json!({ "ch": {}, "kw": {}, "seen": {}, "names": {}, "decayed": 0, "related": {}, "hiddenVideos": [], "hiddenChannels": [],
            "kwTime": {}, "searched": {}, "resetAt": -1, "hist": [], "pos": {}, "ownHist": false }),
        "music" => json!({ "recent": [], "searches": [], "opened": [], "liked": [], "saved": [], "savedSorted": false, "lastWasMusic": false, "sentTo": "" }),
        "stats" => json!({ "days": {}, "names": {}, "remindedOn": "" }),
        "people" => json!({ "current": "", "names": [], "firstName": "", "pins": {}, "askOnOpen": false }),
        "taste-own" => Value::Null,
        "sync-queue" => json!([]),
        _ => json!({}),
    }
}

/// the file as the app reads it: what's in it over the defaults (Kotlin writes without its defaults)
fn with_defaults(name: &str, v: &Value) -> Value {
    let mut out = empty(name);
    if let (Some(o), Some(x)) = (out.as_object_mut(), v.as_object()) {
        for (k, val) in x { o.insert(k.clone(), val.clone()); }
        return out;
    }
    if v.is_null() { out } else { v.clone() }
}

fn path_of(dir: &Path, name: &str) -> PathBuf { dir.join(format!("{name}.json")) }

/// tries again for a quarter of a second while a file is held (Windows: a virus scanner looks at each one just written)
fn patiently<R>(mut f: impl FnMut() -> std::io::Result<R>) -> std::io::Result<R> {
    for _ in 0..5 {
        if let Ok(r) = f() { return Ok(r); }
        std::thread::sleep(Duration::from_millis(50));
    }
    f()
}

/// Ok(None): no such file; Err: there but can't be read now
fn read_file(p: &Path) -> std::io::Result<Option<Value>> {
    if !p.exists() { return Ok(None); }
    let text = patiently(|| std::fs::read_to_string(p))?;
    match serde_json::from_str::<Value>(&text) {
        Ok(v) => Ok(Some(v)),
        Err(_) => {
            // not JSON any more: kept for the user, not overwritten with nothing
            let _ = std::fs::copy(p, format!("{}.broken-{}", p.display(), now_ms()));
            Ok(None)
        }
    }
}

fn write_file(p: &Path, v: &Value) -> std::io::Result<()> {
    if let Some(d) = p.parent() { std::fs::create_dir_all(d)?; }
    let text = v.to_string();
    let tmp = PathBuf::from(format!("{}.tmp", p.display()));
    if let Err(e) = std::fs::write(&tmp, &text) { let _ = std::fs::remove_file(&tmp); return Err(e); }
    if std::fs::rename(&tmp, p).is_err() {
        // the swap was refused (the file is open elsewhere): in place, which Windows often still allows
        patiently(|| std::fs::write(p, &text))?;
        let _ = std::fs::remove_file(&tmp);
    }
    Ok(())
}

impl Store {
    fn load(base: PathBuf) -> Store {
        let mut files = HashMap::new();
        for name in FILES {
            let (v, unread) = match read_file(&path_of(&base, name)) {
                Ok(Some(v)) => (v, false),
                Ok(None) => (empty(name), false),
                Err(_) => (empty(name), true),
            };
            files.insert(name, File { v, dirty: None, unread });
        }
        let mut s = Store { base, files, incognito: false };
        s.settle();
        s
    }

    /// a switch between people the app ended in the middle of: the person it was for gets their folder's copy back
    fn settle(&mut self) {
        let p = self.get("people").clone();
        if p["switching"].is_null() || p.get("switching").is_none() { return; }
        let cur = p["current"].as_str().unwrap_or("").to_string();
        let folder = self.folder(&cur);
        for name in OWN {
            if let Ok(Some(v)) = read_file(&path_of(&folder, name)) { self.set(name, v); }
        }
        self.edit("people", |p| { p.as_object_mut().map(|o| o.remove("switching")); });
    }

    pub fn get(&self, name: &str) -> &Value { &self.files[name].v }

    fn set(&mut self, name: &str, v: Value) {
        let f = self.files.get_mut(name).unwrap();
        f.v = v;
        f.dirty = Some(Instant::now());
        REV.fetch_add(1, Ordering::SeqCst);
    }

    /// a change to one file, saved a moment later
    pub fn edit(&mut self, name: &str, f: impl FnOnce(&mut Value)) {
        let file = self.files.get_mut(name).unwrap();
        if file.v.is_null() && name != "taste-own" { file.v = empty(name); }
        f(&mut file.v);
        file.dirty = Some(Instant::now());
        REV.fetch_add(1, Ordering::SeqCst);
    }

    fn save(&mut self, name: &str) -> bool {
        let p = path_of(&self.base, name);
        let f = self.files.get_mut(name).unwrap();
        if f.dirty.is_none() { return true; }
        if f.unread {
            // what the file held all along takes the place of the empty start, then the change is lost: better than
            // a whole library written over with one entry
            match read_file(&p) {
                Ok(v) => { if let Some(v) = v { f.v = v; } f.unread = false; f.dirty = None; REV.fetch_add(1, Ordering::SeqCst); return true; }
                Err(_) => return false,
            }
        }
        match write_file(&p, &f.v) {
            Ok(()) => { f.dirty = None; true }
            Err(_) => false,
        }
    }

    pub fn flush(&mut self) { for name in FILES { self.save(name); } }

    fn save_due(&mut self) {
        for name in FILES {
            if self.files[name].dirty.map_or(false, |t| t.elapsed() >= Duration::from_millis(400)) {
                if !self.save(name) {
                    // try again a little later (#47: never let a save that fails take the app down)
                    self.files.get_mut(name).unwrap().dirty = Some(Instant::now());
                }
            }
        }
    }

    fn folder(&self, id: &str) -> PathBuf { self.base.join("people").join(if id.is_empty() { "_first" } else { id }) }

    pub fn settings(&self) -> &Value { self.get("settings") }
    fn s_str(&self, k: &str) -> String { self.settings()[k].as_str().unwrap_or("").to_string() }
    fn s_bool(&self, k: &str) -> bool { self.settings()[k].as_bool().unwrap_or(settings_defaults()[k].as_bool().unwrap_or(false)) }
    pub fn no_history(&self) -> bool { self.s_bool("historyOff") || self.incognito }

    /// with a server connected: the same change for it (the endpoints the web version uses)
    fn push(&mut self, path: &str, key: &str, body: Value) {
        if self.s_str("server").is_empty() { return; }
        let op = json!({ "path": path, "body": body, "key": key });
        self.edit("sync-queue", |q| {
            if !q.is_array() { *q = json!([]); }
            let a = q.as_array_mut().unwrap();
            if !key.is_empty() { a.retain(|o| o["key"].as_str() != Some(key)); }
            a.push(op);
        });
    }
}

/// the store, after "open"
pub fn st() -> Result<MutexGuard<'static, Option<Store>>, Failure> {
    let g = STORE.lock().unwrap();
    if g.is_none() { return Err(fail("open the data folder first")); }
    Ok(g)
}

pub fn open(dir: &str) {
    let mut g = STORE.lock().unwrap();
    if g.is_some() { return; }
    *g = Some(Store::load(PathBuf::from(dir)));
    drop(g);
    // the saver: each changed file a moment after its last change
    std::thread::Builder::new().name("store-save".into()).spawn(|| loop {
        std::thread::sleep(Duration::from_millis(200));
        if let Some(s) = STORE.lock().unwrap().as_mut() { s.save_due(); }
    }).ok();
}

pub fn is_open() -> bool { STORE.lock().unwrap().is_some() }

// ------------------------------------------------------------------ small JSON helpers

fn arr<'a>(v: &'a mut Value, k: &str) -> &'a mut Vec<Value> {
    if !v[k].is_array() { v[k] = json!([]); }
    v[k].as_array_mut().unwrap()
}
fn obj<'a>(v: &'a mut Value, k: &str) -> &'a mut Map<String, Value> {
    if !v[k].is_object() { v[k] = json!({}); }
    v[k].as_object_mut().unwrap()
}
fn id_of(v: &Value) -> &str { v["id"].as_str().unwrap_or("") }

/// the app's Video ({id,title,author,channelId,lengthSec,views,publishedAt,live}) as the library keeps it
pub fn meta(v: &Value, at: i64) -> Value {
    let mut m = json!({
        "id": v["id"].as_str().unwrap_or(""), "title": v["title"].as_str().unwrap_or(""), "author": v["author"].as_str().unwrap_or(""),
        "authorId": v["channelId"].as_str().unwrap_or(""), "len": v["lengthSec"].as_i64().unwrap_or(0),
        "published": v["publishedAt"].as_i64().unwrap_or(0), "views": v["views"].as_i64().unwrap_or(0), "live": v["live"].as_bool().unwrap_or(false),
    });
    if at != 0 { m["at"] = json!(at); }
    m
}

fn valid_id(id: &str) -> bool { id.len() == 11 && id.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_') }

/// a history entry: what's new over what was known (Watched.mergeHistoryMeta)
fn merge_meta(old: Option<&Value>, m: &Value, id: &str, at: i64) -> Value {
    let pick_s = |k: &str| -> String {
        m[k].as_str().filter(|s| !s.is_empty()).or_else(|| old.and_then(|o| o[k].as_str())).unwrap_or("").to_string()
    };
    let pick_n = |k: &str| -> i64 {
        m[k].as_i64().filter(|n| *n > 0).or_else(|| old.and_then(|o| o[k].as_i64())).unwrap_or(0)
    };
    json!({
        "id": id, "title": pick_s("title"), "author": pick_s("author"), "authorId": pick_s("authorId"),
        "len": pick_n("len"), "published": pick_n("published"), "views": pick_n("views"),
        "live": m["live"].as_bool().unwrap_or(false) || old.map_or(false, |o| o["live"].as_bool().unwrap_or(false)),
        "at": at,
    })
}

fn trim_pos(pos: &mut Map<String, Value>) {
    if pos.len() <= MAX_POS { return; }
    let mut e: Vec<(String, i64)> = pos.iter().map(|(k, v)| (k.clone(), v[2].as_i64().unwrap_or(0))).collect();
    e.sort_by(|a, b| b.1.cmp(&a.1));
    let keep: std::collections::HashSet<String> = e.into_iter().take(MAX_POS).map(|x| x.0).collect();
    pos.retain(|k, _| keep.contains(k));
}

fn today() -> String {
    // local date: the system's offset from UTC (no time zone crate: the OS's own idea of "now" here)
    let secs = now() + local_offset();
    let days = secs.div_euclid(86400);
    let (y, m, d) = civil(days);
    format!("{y:04}-{m:02}-{d:02}")
}

/// seconds east of UTC, as the system says
fn local_offset() -> i64 {
    static O: OnceLock<i64> = OnceLock::new();
    *O.get_or_init(|| {
        #[cfg(windows)] {
            #[repr(C)] struct Tzi { bias: i32, rest: [u8; 168] }
            extern "system" { fn GetTimeZoneInformation(t: *mut Tzi) -> u32; }
            let mut t = Tzi { bias: 0, rest: [0; 168] };
            let r = unsafe { GetTimeZoneInformation(&mut t) };
            // (daylight time is left out: a day's border off by an hour in summer counts a few minutes to the wrong day)
            let _ = r;
            -(t.bias as i64) * 60
        }
        #[cfg(not(windows))] {
            std::process::Command::new("date").arg("+%z").output().ok()
                .and_then(|o| String::from_utf8(o.stdout).ok())
                .and_then(|s| { let s = s.trim(); if s.len() < 5 { return None; }
                    let sign = if s.starts_with('-') { -1 } else { 1 };
                    let h: i64 = s[1..3].parse().ok()?; let m: i64 = s[3..5].parse().ok()?; Some(sign * (h * 3600 + m * 60)) })
                .unwrap_or(0)
        }
    })
}

/// days since 1970-01-01 as (year, month, day)
fn civil(z: i64) -> (i64, u32, u32) {
    let z = z + 719468;
    let era = z.div_euclid(146097);
    let doe = z - era * 146097;
    let yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365;
    let y = yoe + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = (doy - (153 * mp + 2) / 5 + 1) as u32;
    let m = if mp < 10 { mp + 3 } else { mp - 9 } as u32;
    (if m <= 2 { y + 1 } else { y }, m, d)
}

fn rand_hex(bytes: usize) -> String {
    use std::hash::{BuildHasher, Hasher};
    let mut out = String::new();
    while out.len() < bytes * 2 {
        let mut h = std::collections::hash_map::RandomState::new().build_hasher();
        h.write_u128(now_ms());
        out.push_str(&format!("{:016x}", h.finish()));
    }
    out.truncate(bytes * 2);
    out
}

fn to36(mut n: u128) -> String {
    let d = b"0123456789abcdefghijklmnopqrstuvwxyz";
    let mut s = Vec::new();
    loop { s.push(d[(n % 36) as usize]); n /= 36; if n == 0 { break; } }
    s.reverse();
    String::from_utf8(s).unwrap()
}

fn person_id(entry: &str) -> &str { if entry.is_empty() { "" } else { entry.split(':').next().unwrap_or("") } }

// ------------------------------------------------------------------ the calls (native/src/Core.kt's, by name)

const CALLS: &[&str] = &["open", "rev", "flush", "lib", "settings", "music", "stats", "people", "avatars", "taste", "position", "inList",
    "isSubbed", "settingsPatch", "forgetSearch", "incognito", "subscribe", "setInList", "newPlaylist", "renamePlaylist", "deletePlaylist",
    "movePlaylistItem", "savePosition", "addWatch", "removeFromHistory", "clearHistory", "markWatched", "fillMeta", "newGroup", "renameGroup",
    "deleteGroup", "setInGroup", "unsubscribeAll", "eraseAll", "switchPerson", "addPerson", "removePerson", "rememberSong", "likeSong",
    "saveSong", "clearMusic", "rememberMusicSearch", "rememberCard"];

/// None: not a call of the store
pub fn call(m: &str, a: &Value) -> Option<Result<Value, Failure>> {
    if !CALLS.contains(&m) { return None; }
    Some(call_in(m, a))
}

fn call_in(m: &str, a: &Value) -> Result<Value, Failure> {
    let s = |k: &str| a[k].as_str().unwrap_or("").to_string();
    let b = |k: &str| a[k].as_bool().unwrap_or(false);
    let n = |k: &str| a[k].as_i64().or_else(|| a[k].as_f64().map(|f| f as i64)).unwrap_or(0);
    let need = |k: &str| -> Result<String, Failure> {
        a[k].as_str().map(String::from).ok_or_else(|| fail(format!("{m} needs \"{k}\"")))
    };
    let video = || -> Result<Value, Failure> { if a["video"].is_object() { Ok(a["video"].clone()) } else { Err(fail(format!("{m} needs \"video\""))) } };

    macro_rules! with { ($s:ident, $body:expr) => {{
        let mut g = st()?;
        let $s = g.as_mut().unwrap();
        $body
    }}; }
    macro_rules! ok { () => { Ok(json!(true)) }; }

    match m {
        "open" => { match need("dir") { Ok(d) => { open(&d); ok!() } Err(e) => Err(e) } }
        "rev" => Ok(json!(REV.load(Ordering::SeqCst))),
        "flush" => { if let Ok(mut g) = st() { g.as_mut().unwrap().flush(); } ok!() }

        // ---------------------------------------------------------------- reading
        "lib" | "settings" | "music" | "stats" | "people" | "avatars" => {
            let name = if m == "lib" { "library" } else { m };
            with!(st_, Ok(with_defaults(name, st_.get(name))))
        }
        "taste" => with!(st_, {
            let t = st_.get("taste");
            let names = t["names"].as_object().cloned().unwrap_or_default();
            let top = |k: &str, n: usize, named: bool| -> Value {
                let mut e: Vec<(String, f64)> = t[k].as_object().map(|o| o.iter().map(|(k, v)| (k.clone(), v.as_f64().unwrap_or(0.0))).collect()).unwrap_or_default();
                e.sort_by(|a, b| b.1.partial_cmp(&a.1).unwrap_or(std::cmp::Ordering::Equal));
                let mut o = Map::new();
                for (k, v) in e.into_iter().take(n) {
                    let key = if named { names.get(&k).and_then(|x| x.as_str()).map(String::from).unwrap_or(k) } else { k };
                    o.insert(key, json!(v));
                }
                Value::Object(o)
            };
            Ok(json!({ "channels": top("ch", 50, true), "words": top("kw", 80, false),
                "hiddenVideos": t["hiddenVideos"].as_array().map_or(0, |x| x.len()), "hiddenChannels": t["hiddenChannels"].as_array().map_or(0, |x| x.len()) }))
        }),
        "position" => with!(st_, {
            let id = need("id")?;
            let p = &st_.get("library")["pos"][&id];
            let t = p[0].as_i64().unwrap_or(0);
            let len = p[1].as_i64().unwrap_or(0);
            // finished (or nearly) means start again from the beginning
            Ok(json!(if p.is_null() || t < 10 || (len > 0 && t > len - 15) { -1 } else { t }))
        }),
        "inList" => with!(st_, { let (l, id) = (need("list"), need("id")); match (l, id) { (Ok(l), Ok(id)) => Ok(json!(in_list(st_, &l, &id))), (Err(e), _) | (_, Err(e)) => Err(e) } }),
        "isSubbed" => with!(st_, need("id").map(|id| json!(st_.get("library")["subs"].get(&id).is_some()))),

        // ---------------------------------------------------------------- settings: the changed fields only
        "settingsPatch" => with!(st_, {
            match a["patch"].as_object() {
                Some(p) => { let p = p.clone(); st_.edit("settings", |v| { let o = v.as_object_mut().unwrap(); for (k, x) in p { o.insert(k, x); } }); ok!() }
                None => Err(fail("needs \"patch\"")),
            }
        }),
        "forgetSearch" => with!(st_, {
            let q = need("q")?;
            st_.edit("settings", |v| { arr(v, "recentSearches").retain(|x| x.as_str() != Some(q.as_str())); });
            ok!()
        }),
        "incognito" => with!(st_, { st_.incognito = b("on"); REV.fetch_add(1, Ordering::SeqCst); ok!() }),

        // ---------------------------------------------------------------- library
        "subscribe" => with!(st_, {
            let id = need("id")?; let (name, thumb, on) = (s("name"), s("thumb"), b("on"));
            st_.edit("library", |l| { let subs = obj(l, "subs"); if on { subs.insert(id.clone(), json!({ "name": name, "thumb": thumb, "at": now() })); } else { subs.remove(&id); } });
            st_.push("/yt/sub", &format!("sub:{id}"), json!({ "id": id, "on": on, "name": name, "thumb": thumb }));
            ok!()
        }),
        "setInList" => with!(st_, { let l = need("list")?; set_in_list(st_, &l, &video()?, b("on")); ok!() }),
        "newPlaylist" => with!(st_, {
            let title: String = need("title")?.chars().take(150).collect();
            let first = if a["video"].is_object() { Some(meta(&a["video"], 0)) } else { None };
            let music = b("music");
            let id = format!("HP{}", rand_hex(8));
            let items: Vec<Value> = first.iter().cloned().collect();
            st_.edit("library", |l| { obj(l, "playlists").insert(id.clone(), json!({ "title": title, "items": items, "updated": now(), "music": music })); });
            let mut body = json!({ "id": id, "title": title });
            if music { body["music"] = json!(true); }
            if let Some(f) = first { body["video"] = f; }
            st_.push("/yt/pl/new", "", body);
            Ok(json!(id))
        }),
        "renamePlaylist" => with!(st_, {
            let (id, title) = (need("id")?, need("title")?.chars().take(150).collect::<String>());
            st_.edit("library", |l| { if let Some(p) = obj(l, "playlists").get_mut(&id) { p["title"] = json!(title); p["updated"] = json!(now()); } });
            st_.push("/yt/pl/rename", &format!("rename:{id}"), json!({ "id": id, "title": title }));
            ok!()
        }),
        "deletePlaylist" => with!(st_, {
            let id = need("id")?;
            st_.edit("library", |l| { obj(l, "playlists").remove(&id); });
            st_.push("/yt/pl/del", "", json!({ "id": id }));
            ok!()
        }),
        "movePlaylistItem" => with!(st_, {
            let id = need("id")?; let (from, to) = (n("from"), n("to"));
            let len = if id == "wl" { st_.get("library")["wl"].as_array().map_or(0, |x| x.len()) } else { st_.get("library")["playlists"][&id]["items"].as_array().map_or(0, |x| x.len()) } as i64;
            if from >= 0 && to >= 0 && from < len && to < len {
                let (f, t) = (from as usize, to as usize);
                st_.edit("library", |l| {
                    let items = if id == "wl" { arr(l, "wl") } else { let p = &mut l["playlists"][&id]; p["updated"] = json!(now()); arr(p, "items") };
                    let x = items.remove(f); items.insert(t, x);
                });
                st_.push("/yt/pl/move", "", json!({ "id": id, "from": from, "to": to }));
            }
            ok!()
        }),
        "savePosition" => with!(st_, {
            if !st_.no_history() {
                let v = video()?; let (sec, len) = (n("sec"), n("len"));
                let id = id_of(&v).to_string(); let t = now();
                let m = meta(&v, t);
                st_.edit("library", |l| {
                    let pos = obj(l, "pos"); pos.insert(id.clone(), json!([sec, len, t])); trim_pos(pos);
                    let hist = arr(l, "hist");
                    let old = hist.iter().find(|h| id_of(h) == id).cloned();
                    let merged = merge_meta(old.as_ref(), &m, &id, t);
                    hist.retain(|h| id_of(h) != id); hist.insert(0, merged); hist.truncate(MAX_HIST);
                });
                // a server keeps one history, the main profile's; another profile's stays on this device
                if st_.s_str("profile").is_empty() {
                    st_.push("/yt/pos", &format!("pos:{id}"), json!({ "id": id, "t": sec, "len": len, "meta": meta(&v, 0) }));
                }
            }
            ok!()
        }),
        "addWatch" => with!(st_, { if !st_.no_history() { add_watch(st_, &video()?, n("sec"), b("music"), b("started")); } ok!() }),
        "removeFromHistory" => with!(st_, {
            let id = need("id")?;
            st_.edit("library", |l| { arr(l, "hist").retain(|h| id_of(h) != id); obj(l, "pos").remove(&id); });
            if st_.s_str("profile").is_empty() { st_.push("/yt/hist/del", "", json!({ "id": id })); }
            ok!()
        }),
        "clearHistory" => with!(st_, {
            st_.edit("library", |l| { l["hist"] = json!([]); l["pos"] = json!({}); });
            if st_.s_str("profile").is_empty() { st_.push("/yt/hist/del", "", json!({ "all": true })); }
            // what was watched when goes too, and the music tab's recent songs
            st_.set("stats", empty("stats"));
            st_.edit("music", |x| { x["recent"] = json!([]); x["searches"] = json!([]); });
            ok!()
        }),
        "markWatched" => with!(st_, { mark_watched(st_, &video()?, b("on")); st_.save("library"); ok!() }),
        "fillMeta" => with!(st_, {
            let (id, title, author, author_id) = (need("id")?, s("title"), s("author"), s("authorId"));
            if !title.is_empty() {
                st_.edit("library", |l| {
                    let fill = |list: &mut Vec<Value>| for x in list.iter_mut() {
                        if id_of(x) == id && x["title"].as_str().unwrap_or("").is_empty() {
                            x["title"] = json!(title);
                            if x["author"].as_str().unwrap_or("").is_empty() { x["author"] = json!(author); }
                            if x["authorId"].as_str().unwrap_or("").is_empty() { x["authorId"] = json!(author_id); }
                        }
                    };
                    fill(arr(l, "hist")); fill(arr(l, "wl")); fill(arr(l, "likes"));
                    for (_, p) in obj(l, "playlists").iter_mut() { fill(arr(p, "items")); }
                });
            }
            ok!()
        }),
        "newGroup" => with!(st_, {
            let name: String = need("name")?.trim().chars().take(60).collect();
            if !name.is_empty() {
                st_.edit("library", |l| { let g = arr(l, "groups"); if !g.iter().any(|x| x["name"].as_str() == Some(&name)) { g.push(json!({ "name": name, "channels": [] })); } });
                push_groups(st_);
            }
            ok!()
        }),
        "renameGroup" => with!(st_, {
            let old = need("old")?; let name: String = need("name")?.trim().chars().take(60).collect();
            if !name.is_empty() && name != old {
                st_.edit("library", |l| {
                    let g = arr(l, "groups");
                    if !g.iter().any(|x| x["name"].as_str() == Some(&name)) {
                        for x in g.iter_mut() { if x["name"].as_str() == Some(&old) { x["name"] = json!(name); } }
                    }
                });
                push_groups(st_);
                if st_.s_str("subsGroup") == old { st_.edit("settings", |v| v["subsGroup"] = json!(name)); }
            }
            ok!()
        }),
        "deleteGroup" => with!(st_, {
            let name = need("name")?;
            st_.edit("library", |l| arr(l, "groups").retain(|x| x["name"].as_str() != Some(&name)));
            push_groups(st_);
            if st_.s_str("subsGroup") == name { st_.edit("settings", |v| v["subsGroup"] = json!("")); }
            ok!()
        }),
        "setInGroup" => with!(st_, {
            let (name, cid, on) = (need("name")?, need("id")?, b("on"));
            st_.edit("library", |l| for g in arr(l, "groups").iter_mut() {
                if g["name"].as_str() == Some(&name) {
                    let c = arr(g, "channels"); c.retain(|x| x.as_str() != Some(&cid)); if on { c.push(json!(cid)); }
                }
            });
            push_groups(st_);
            ok!()
        }),
        "unsubscribeAll" => with!(st_, {
            let all: Vec<String> = st_.get("library")["subs"].as_object().map(|o| o.keys().cloned().collect()).unwrap_or_default();
            st_.edit("library", |l| l["subs"] = json!({}));
            for cid in all { st_.push("/yt/sub", &format!("sub:{cid}"), json!({ "id": cid, "on": false })); }
            ok!()
        }),
        "eraseAll" => with!(st_, {
            let keep = (st_.settings()["lang"].clone(), st_.settings()["region"].clone(), st_.settings()["dark"].clone());
            for f in ["library", "taste", "profiles", "taste-own", "sync-queue", "stats", "music", "avatars", "settings"] { st_.set(f, empty(f)); st_.save(f); }
            st_.edit("settings", |v| { v["lang"] = keep.0; v["region"] = keep.1; v["dark"] = keep.2; });
            st_.save("settings");
            ok!()
        }),

        // ---------------------------------------------------------------- people
        "switchPerson" => with!(st_, need("id").and_then(|id| switch_person(st_, &id).map(|_| json!(true)).map_err(|e| fail(e.to_string())))),
        "addPerson" => with!(st_, {
            let name = need("name")?;
            let id = format!("p{}", to36(now_ms()));
            st_.edit("people", |p| { let names = arr(p, "names"); if names.is_empty() { names.push(json!("")); } names.push(json!(format!("{id}:{name}"))); });
            st_.save("people");
            Ok(json!(id))
        }),
        "removePerson" => with!(st_, {
            let id = need("id")?;
            if id != st_.get("people")["current"].as_str().unwrap_or("") && !id.is_empty() {
                let _ = std::fs::remove_dir_all(st_.folder(&id));
                st_.edit("people", |p| { arr(p, "names").retain(|e| person_id(e.as_str().unwrap_or("")) != id); obj(p, "pins").remove(&id); });
                st_.save("people");
            }
            ok!()
        }),

        // ---------------------------------------------------------------- music
        "rememberSong" => with!(st_, {
            if !st_.no_history() { let m = song_meta(&a["song"]); let id = id_of(&m).to_string();
                st_.edit("music", |x| { let r = arr(x, "recent"); r.retain(|o| id_of(o) != id); r.insert(0, m.clone()); r.truncate(200); });
                st_.push("/yt/mstate", "", json!({ "k": "recent", "item": m })); }
            ok!()
        }),
        "likeSong" => with!(st_, {
            let m = song_meta(&a["song"]); let id = id_of(&m).to_string(); let on = b("on");
            st_.edit("music", |x| { let r = arr(x, "liked"); r.retain(|o| id_of(o) != id); if on { r.insert(0, m.clone()); } });
            st_.push("/yt/mstate", "", if on { json!({ "k": "likes", "item": m }) } else { json!({ "k": "likes", "drop": id }) });
            ok!()
        }),
        "saveSong" => with!(st_, {
            let m = song_meta(&a["song"]); let id = id_of(&m).to_string(); let on = b("on");
            st_.edit("music", |x| { let r = arr(x, "saved"); r.retain(|o| id_of(o) != id); if on { r.insert(0, m); } });
            ok!()
        }),
        "clearMusic" => with!(st_, { st_.edit("music", |x| { x["recent"] = json!([]); x["searches"] = json!([]); x["opened"] = json!([]); }); ok!() }),
        "rememberMusicSearch" => with!(st_, {
            let q = need("q")?.trim().to_string();
            if !q.is_empty() && !st_.no_history() {
                let low = q.to_lowercase();
                st_.edit("music", |x| { let r = arr(x, "searches"); r.retain(|o| o.as_str().map(|t| t.to_lowercase()) != Some(low.clone())); r.insert(0, json!(q)); r.truncate(20); });
                st_.push("/yt/mstate", "", json!({ "k": "searches", "item": { "id": q } }));
            }
            ok!()
        }),
        "rememberCard" => with!(st_, {
            if !st_.no_history() {
                let c = &a["card"];
                let card = json!({ "id": c["id"].as_str().unwrap_or(""), "title": c["title"].as_str().unwrap_or(""), "subtitle": c["subtitle"].as_str().unwrap_or(""),
                    "art": c["art"].as_str().unwrap_or(""), "kind": c["kind"].as_str().unwrap_or("") });
                let id = id_of(&card).to_string();
                st_.edit("music", |x| { let r = arr(x, "opened"); r.retain(|o| id_of(o) != id); r.insert(0, card.clone()); r.truncate(40); });
                st_.push("/yt/mstate", "", json!({ "k": "opened", "item": { "id": card["id"], "title": card["title"], "sub": card["subtitle"], "art": card["art"], "kind": card["kind"] } }));
            }
            ok!()
        }),
        _ => Err(fail(format!("no call \"{m}\""))),
    }
}

/// the search box's recent searches (and what the recommender learns from them is engine.js's)
pub fn has(m: &str) -> bool { CALLS.contains(&m) }

pub fn searched(q: &str) -> bool {
    let q = q.trim().to_string();
    let Ok(mut g) = st() else { return false };
    let s = g.as_mut().unwrap();
    if q.is_empty() || s.no_history() { return false; }
    let low = q.to_lowercase();
    s.edit("settings", |v| {
        let r = arr(v, "recentSearches");
        r.retain(|x| x.as_str().map(|t| t.to_lowercase()) != Some(low.clone()));
        r.insert(0, json!(q)); r.truncate(30);
    });
    true
}

fn song_meta(o: &Value) -> Value {
    json!({ "id": o["id"].as_str().unwrap_or(""), "title": o["title"].as_str().unwrap_or(""), "artist": o["artist"].as_str().unwrap_or(""),
        "artistId": o["artistId"].as_str().unwrap_or(""), "album": o["album"].as_str().unwrap_or(""), "albumId": o["albumId"].as_str().unwrap_or(""),
        "len": o["len"].as_i64().or_else(|| o["lengthSec"].as_i64()).unwrap_or(0), "art": o["art"].as_str().unwrap_or("") })
}

fn in_list(s: &Store, list: &str, id: &str) -> bool {
    let l = s.get("library");
    let has = |v: &Value| v.as_array().map_or(false, |a| a.iter().any(|x| id_of(x) == id));
    match list {
        "wl" => has(&l["wl"]),
        "likes" => has(&l["likes"]),
        "dislikes" => l["dislikes"].as_array().map_or(false, |a| a.iter().any(|x| x.as_str() == Some(id))),
        _ => has(&l["playlists"][list]["items"]),
    }
}

fn set_in_list(s: &mut Store, list: &str, v: &Value, on: bool) {
    let m = meta(v, 0);
    let id = id_of(v).to_string();
    s.edit("library", |l| match list {
        "wl" => { let w = arr(l, "wl"); w.retain(|x| id_of(x) != id); if on { w.insert(0, m.clone()); } }
        "likes" => {
            let w = arr(l, "likes"); w.retain(|x| id_of(x) != id); if on { w.insert(0, m.clone()); }
            if on { arr(l, "dislikes").retain(|x| x.as_str() != Some(&id)); }
        }
        "dislikes" => {
            let d = arr(l, "dislikes"); d.retain(|x| x.as_str() != Some(&id)); if on { d.push(json!(id)); }
            if on { arr(l, "likes").retain(|x| id_of(x) != id); }
        }
        _ => {
            if let Some(p) = l["playlists"].get_mut(list) {
                let items = arr(p, "items"); items.retain(|x| id_of(x) != id); if on { items.push(m.clone()); }
                p["updated"] = json!(now());
            }
        }
    });
    s.push("/yt/list", &format!("list:{list}:{id}"), json!({ "list": list, "on": on, "video": m }));
}

fn push_groups(s: &mut Store) {
    let groups = s.get("library")["groups"].clone();
    let g: Vec<Value> = groups.as_array().cloned().unwrap_or_default().into_iter()
        .map(|x| json!({ "name": x["name"], "channels": x["channels"].as_array().cloned().unwrap_or_default() })).collect();
    s.push("/yt/groups", "groups", json!({ "groups": g }));
}

fn add_watch(s: &mut Store, v: &Value, sec: i64, music: bool, started: bool) {
    if sec <= 0 && !started { return; }
    let day = today();
    let (author, cid) = (v["author"].as_str().unwrap_or("").to_string(), v["channelId"].as_str().unwrap_or("").to_string());
    s.edit("stats", |st| {
        let days = obj(st, "days");
        let d = days.entry(day.clone()).or_insert_with(|| json!({ "video": 0, "music": 0, "ch": {}, "art": {}, "n": 0 }));
        if music {
            d["music"] = json!(d["music"].as_i64().unwrap_or(0) + sec);
            if !author.is_empty() { let a = obj(d, "art"); let x = a.get(&author).and_then(|x| x.as_i64()).unwrap_or(0); a.insert(author.clone(), json!(x + sec)); }
        } else {
            d["video"] = json!(d["video"].as_i64().unwrap_or(0) + sec);
            if !cid.is_empty() { let c = obj(d, "ch"); let x = c.get(&cid).and_then(|x| x.as_i64()).unwrap_or(0); c.insert(cid.clone(), json!(x + sec)); }
        }
        if started { d["n"] = json!(d["n"].as_i64().unwrap_or(0) + 1); }
        // a year and a bit, so last year's month can still be compared
        if days.len() > 400 {
            let mut keys: Vec<String> = days.keys().cloned().collect();
            keys.sort_by(|a, b| b.cmp(a));
            for k in keys.into_iter().skip(400) { days.remove(&k); }
        }
        if !music && !cid.is_empty() && !author.is_empty() { obj(st, "names").insert(cid.clone(), json!(author)); }
    });
}

/// "Mark as watched" / "not watched" (Watched.applyWatched)
fn mark_watched(s: &mut Store, v: &Value, watched: bool) {
    let id = id_of(v).to_string();
    if !valid_id(&id) { return; }
    let t = now();
    let m = meta(v, t);
    s.edit("library", |l| {
        if !watched {
            arr(l, "hist").retain(|h| id_of(h) != id);
            obj(l, "pos").remove(&id);
            return;
        }
        let old = l["hist"].as_array().and_then(|h| h.iter().find(|h| id_of(h) == id)).cloned();
        let old_pos_len = l["pos"][&id][1].as_i64().filter(|x| *x > 1).unwrap_or(0);
        let len = [m["len"].as_i64().unwrap_or(0), old.as_ref().and_then(|o| o["len"].as_i64()).unwrap_or(0), old_pos_len]
            .into_iter().find(|x| *x > 0).unwrap_or(0);
        let pl = if len > 0 { len } else { 1 };
        let mut merged = merge_meta(old.as_ref(), &m, &id, t);
        if len > 0 && merged["len"].as_i64().unwrap_or(0) <= 0 { merged["len"] = json!(len); }
        let hist = arr(l, "hist"); hist.retain(|h| id_of(h) != id); hist.insert(0, merged); hist.truncate(MAX_HIST);
        let pos = obj(l, "pos"); pos.insert(id.clone(), json!([pl, pl, t])); trim_pos(pos);
    });
}

/// Another person's things in place of this one's: the one using the app now is put away in people/<id>/, and
/// [id]'s come out (nothing yet: an empty library and the device's language, region and look). The files in the
/// data folder are always the person using it. A start after one that ended in the middle puts it right ([settle]).
fn switch_person(s: &mut Store, id: &str) -> std::io::Result<()> {
    let cur = s.get("people")["current"].as_str().unwrap_or("").to_string();
    if id == cur { return Ok(()); }
    s.flush();
    // theirs, read first: if one can't be read nothing changes
    let theirs_dir = s.folder(id);
    let mut theirs = Vec::new();
    for name in OWN {
        let v = match read_file(&path_of(&theirs_dir, name))? {
            Some(v) => v,
            None if name == "settings" => {
                let c = s.settings();
                let mut d = empty("settings");
                for k in ["lang", "region", "dark"] { d[k] = c[k].clone(); }
                d
            }
            None => empty(name),
        };
        theirs.push((name, v));
    }
    // mine, put away
    let mine_dir = s.folder(&cur);
    for name in OWN { write_file(&path_of(&mine_dir, name), s.get(name))?; }
    s.edit("people", |p| p["switching"] = json!(id));
    if !s.save("people") { return Err(std::io::Error::other("people.json can't be written")); }
    for (name, v) in theirs { s.set(name, v); if !s.save(name) { return Err(std::io::Error::other(format!("{name}.json can't be written"))); } }
    s.edit("people", |p| { p["current"] = json!(id); p.as_object_mut().map(|o| o.remove("switching")); });
    s.save("people");
    Ok(())
}

// ------------------------------------------------------------------ for engine.js (the recommenders read and write here)

/// a file as JSON, unless the script has it already ([have]: the rev it read it at)
pub fn file_for_script(name: &str) -> Value {
    let Ok(g) = st() else { return json!({ "error": "not open" }) };
    let s = g.as_ref().unwrap();
    if !s.files.contains_key(name) { return json!({ "error": "no such file" }); }
    json!({ "value": with_defaults(name, s.get(name)), "noHistory": s.no_history(), "incognito": s.incognito })
}

/// the script's whole new value of a file (taste, profiles...); the library and settings only through their calls
pub fn set_from_script(name: &str, v: Value) -> Value {
    if !matches!(name, "taste" | "profiles" | "taste-own" | "avatars") { return json!({ "error": "not the script's to write" }); }
    let Ok(mut g) = st() else { return json!({ "error": "not open" }) };
    g.as_mut().unwrap().set(name, v);
    json!({ "ok": true })
}

/// what the recommenders need of the library, without its 20000 history entries: which ids are in it, the channels
/// of the last 300, the resume points, subscriptions, dislikes and the liked Shorts
pub fn lib_view() -> Value {
    let Ok(g) = st() else { return json!({ "error": "not open" }) };
    let l = g.as_ref().unwrap().get("library");
    let hist = l["hist"].as_array().cloned().unwrap_or_default();
    let mut all = Map::new();
    let mut recent = Map::new();
    let mut chans: HashMap<String, i64> = HashMap::new();
    for (i, h) in hist.iter().enumerate() {
        let id = id_of(h).to_string();
        let a = h["authorId"].as_str().unwrap_or("").to_string();
        if i < 300 { recent.insert(id.clone(), json!(a)); }
        if i < 10 && !a.is_empty() { *chans.entry(a).or_insert(0) += 1; }
        all.insert(id, json!(1));
    }
    let subs: Map<String, Value> = l["subs"].as_object().map(|o| o.iter().map(|(k, v)| (k.clone(), json!({ "thumb": v["thumb"], "name": v["name"] }))).collect()).unwrap_or_default();
    let short_likes: Vec<Value> = l["likes"].as_array().map(|a| a.iter()
        .filter(|m| { let n = m["len"].as_i64().unwrap_or(0); n >= 1 && n <= 180 }).map(|m| m["id"].clone()).collect()).unwrap_or_default();
    json!({ "hist": all, "histRecent": recent, "histSize": hist.len(), "recentChannels": chans, "pos": l["pos"], "subs": subs,
        "dislikes": l["dislikes"], "shortLikes": short_likes })
}

/// Taste profiles (rec/Profiles): the main one ("") first, then the others by name
pub fn profiles() -> Result<Value, Failure> {
    let g = st()?;
    let s = g.as_ref().unwrap();
    let active = s.s_str("profile");
    let mut names: Vec<String> = s.get("profiles").as_object().map(|o| o.keys().cloned().collect()).unwrap_or_default();
    names.push(active);
    names.retain(|n| !n.is_empty());
    names.sort_by_key(|n| n.to_lowercase());
    names.dedup();
    let mut out = vec![String::new()];
    out.extend(names);
    Ok(json!(out))
}

/// Another taste profile in use. What was hidden and the Shorts already shown count for every profile; each has its
/// own watch history and resume points; subscriptions, playlists, Watch later and likes belong to the person.
pub fn switch_profile(name: &str) -> Result<Value, Failure> {
    let mut g = st()?;
    let s = g.as_mut().unwrap();
    let from = s.s_str("profile");
    if name == from { return Ok(json!(true)); }
    let cur = with_defaults("taste", s.get("taste"));
    let stored = s.get("profiles").get(name).cloned();
    let next = stored.clone().map(|t| with_defaults("taste", &t)).unwrap_or_else(|| empty("taste"));
    let lib = s.get("library").clone();
    let mut put_away = cur.clone();
    put_away["seen"] = json!({}); put_away["hiddenVideos"] = json!([]); put_away["hiddenChannels"] = json!([]);
    put_away["hist"] = lib["hist"].clone(); put_away["pos"] = lib["pos"].clone(); put_away["ownHist"] = json!(true);
    let from_key = from.clone();
    let nm = name.to_string();
    s.edit("profiles", |p| { if !p.is_object() { *p = json!({}); } let o = p.as_object_mut().unwrap(); o.remove(&nm); o.insert(from_key, put_away); });
    let mut t = next.clone();
    t["seen"] = cur["seen"].clone(); t["hiddenVideos"] = cur["hiddenVideos"].clone(); t["hiddenChannels"] = cur["hiddenChannels"].clone();
    t["hist"] = json!([]); t["pos"] = json!({}); t["ownHist"] = json!(false);
    s.set("taste", t);
    // its history comes in: a new profile starts with none; one put away before profiles had their own keeps today's
    if stored.is_none() || next["ownHist"].as_bool() == Some(true) {
        let (h, p) = (next["hist"].clone(), next["pos"].clone());
        s.edit("library", |l| { l["hist"] = if h.is_array() { h } else { json!([]) }; l["pos"] = if p.is_object() { p } else { json!({}) }; });
    }
    s.edit("settings", |v| v["profile"] = json!(nm));
    Ok(json!(true))
}

/// one setting or library change the script makes (the recommenders' own: a channel's picture)
pub fn avatar(cid: &str, url: &str) {
    if let Ok(mut g) = st() {
        let s = g.as_mut().unwrap();
        if s.get("avatars")[cid].as_str() != Some(url) { s.edit("avatars", |a| { if !a.is_object() { *a = json!({}); } a[cid] = json!(url); }); }
    }
}
