//! What the window itself keeps on this computer, in window.json: the settings, how long was watched, the songs put aside,
//! and the person's own server. (The library is the engine's.)
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{LazyLock, Mutex, MutexGuard, PoisonError};

use serde_json::{json, Map, Value};

/// What a setting is until it is changed.
static FIRST: LazyLock<Value> = LazyLock::new(|| serde_json::from_str(include_str!("settings-defaults.json")).unwrap_or_else(|_| json!({})));
/// Not taken over from the app until now: who it belongs to, and what this one does in another way.
const LEFT: &[&str] = &["server", "serverUser", "serverPass", "serverToken", "serverHeaders", "serverCerts", "aiUrl", "aiKey", "aiModel", "syncPhrase", "kidsPin", "nearId", "nearAllowed",
    "recAccount", "offlineDir", "winW", "winH", "winMax", "checkedAt", "skipVersion", "seenVersion", "profile", "playMethod", "rustEngine", "feeds", "smartIds", "autoSave"];

struct Kept { at: PathBuf, all: Map<String, Value>, new: bool }

static KEPT: LazyLock<Mutex<Kept>> = LazyLock::new(|| Mutex::new(Kept { at: PathBuf::new(), all: Map::new(), new: false }));
static QUIET: AtomicBool = AtomicBool::new(false);

fn kept() -> MutexGuard<'static, Kept> { KEPT.lock().unwrap_or_else(PoisonError::into_inner) }

fn object(at: &Path) -> Option<Map<String, Value>> {
    match serde_json::from_slice(&std::fs::read(at).ok()?).ok()? { Value::Object(o) => Some(o), _ => None }
}

/// Reads the file; a first start takes the settings of the app until now (`before`: its folder), which stay as they are.
pub fn open(data: &Path, before: &Path) {
    let at = data.join("window.json");
    let had = object(&at);
    // one that can't be read is put aside, not written over
    if had.is_none() && at.exists() { let _ = std::fs::rename(&at, data.join("window.unread.json")); }
    let mut k = kept();
    k.at = at;
    k.new = had.is_none();
    k.all = had.unwrap_or_else(|| {
        let old = object(&before.join("settings.json")).unwrap_or_default();
        let same = |a: &Value, b: &Value| b.is_null() || std::mem::discriminant(a) == std::mem::discriminant(b);
        let mine: Map<String, Value> = old.into_iter().filter(|(n, v)| !LEFT.contains(&n.as_str()) && FIRST.get(n).is_some_and(|f| same(v, f))).collect();
        let mut all = Map::new();
        all.insert("settings".into(), mine.into());
        if let Some(s) = object(&before.join("stats.json")) { all.insert("stats".into(), s.into()); }
        all
    });
}

/// The first start of this app.
pub fn is_new() -> bool { kept().new }

/// A file of its own beside window.json.
pub(crate) fn beside(name: &str) -> PathBuf { kept().at.with_file_name(name) }

/// Whole or not at all: beside it first, then in its place.
pub(crate) fn write(at: &Path, b: &[u8]) -> std::io::Result<()> {
    use std::io::Write;
    if let Some(d) = at.parent() { std::fs::create_dir_all(d)?; }
    let new = at.with_extension("new");
    let mut f = std::fs::File::create(&new)?;
    f.write_all(b)?;
    f.sync_all()?;
    drop(f);
    std::fs::rename(new, at)
}

pub fn flush() {
    static TURN: Mutex<()> = Mutex::new(());
    let _turn = TURN.lock().unwrap_or_else(PoisonError::into_inner);
    let (at, all) = { let k = kept(); (k.at.clone(), Value::Object(k.all.clone())) };
    if at.as_os_str().is_empty() { return; }
    if let Err(e) = write(&at, all.to_string().as_bytes()) { crate::bridge::note(&format!("window.json: {e}")); }
}

/// Changes one of its parts, and writes it down a moment later.
pub fn change(part: &str, f: impl FnOnce(&mut Value)) {
    {
        let mut k = kept();
        let v = k.all.entry(part.to_owned()).or_insert_with(|| json!({}));
        if !v.is_object() { *v = json!({}); }
        f(v);
    }
    crate::engine::changed();
    static SOON: AtomicBool = AtomicBool::new(false);
    if !SOON.swap(true, Ordering::AcqRel) {
        crate::engine::later(|| { std::thread::sleep(std::time::Duration::from_millis(300)); SOON.store(false, Ordering::Release); flush(); });
    }
}

pub fn part(name: &str) -> Value { kept().all.get(name).filter(|v| v.is_object()).cloned().unwrap_or_else(|| json!({})) }

pub fn settings() -> Value {
    let mut all = FIRST.clone();
    if let (Some(a), Some(Value::Object(mine))) = (all.as_object_mut(), kept().all.get("settings")) { for (k, v) in mine { a.insert(k.clone(), v.clone()); } }
    all
}

pub fn setting(name: &str) -> Value { kept().all.get("settings").and_then(|s| s.get(name)).or_else(|| FIRST.get(name)).cloned().unwrap_or(Value::Null) }

pub fn on(name: &str) -> bool { setting(name).as_bool().unwrap_or(false) }

/// Only what differs from the start is kept, so a better default reaches everyone who left it alone.
pub fn patch(p: &Value) {
    change("settings", |s| for (k, v) in p.as_object().into_iter().flatten() {
        if let Some(s) = s.as_object_mut() { if FIRST.get(k) == Some(v) { s.shift_remove(k); } else { s.insert(k.clone(), v.clone()); } }
    });
}

/// Nothing is remembered while this is on.
pub fn quiet() -> bool { QUIET.load(Ordering::Relaxed) || on("historyOff") }
pub fn incognito(on: bool) { QUIET.store(on, Ordering::Relaxed); }

/// The app's language: the chosen one, else the system's when there are words for it.
pub fn language() -> String {
    static SYSTEM: LazyLock<String> = LazyLock::new(|| crate::text::known(&crate::prefs::device_language()));
    match setting("lang").as_str() { Some(l) if !l.is_empty() => l.to_owned(), _ => SYSTEM.clone() }
}

/// The region YouTube is asked for.
pub fn region() -> String {
    static SYSTEM: LazyLock<String> = LazyLock::new(crate::prefs::device_region);
    match setting("region").as_str() { Some(r) if !r.is_empty() => r.to_owned(), _ => SYSTEM.clone() }
}
