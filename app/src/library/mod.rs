//! What this person keeps: subscriptions, history, where each video was left, playlists, likes, and the music tab's
//! memory. One file, library/ytlib.json, in the shape the server keeps it (server/tubehaus/library), so a backup goes
//! either way.
pub mod bring;
pub mod feed;
pub mod out;

use std::collections::{HashMap, HashSet};
use std::path::{Path, PathBuf};
use std::sync::{Mutex, MutexGuard, PoisonError};

use serde_json::{Map, Value, json};

use crate::log::log;
use crate::youtube::tree::{is_channel, is_video, list, str};
use crate::youtube::words::now;
use crate::youtube::{Asked, asked};

/// Videos the history keeps, places in them, and entries of the longer lists.
pub const HISTORY: usize = 20_000;
const PLACES: usize = 5000;
pub const LONG: usize = 5000;
/// Of the history, what the window gets at once.
const SHOWN: usize = 5000;
/// The music tab's lists, the newest first, and how long each may get.
const MUSIC: [(&str, usize); 4] = [("recent", 200), ("likes", 5000), ("opened", 40), ("searches", 30)];
const PARTS: [(&str, bool); 10] = [
    ("subs", true), ("hist", false), ("pos", true), ("wl", false), ("likes", false),
    ("dislikes", false), ("playlists", true), ("groups", false), ("blocked", true), ("hidden", false),
];

pub type State = Map<String, Value>;

pub struct Library { file: PathBuf, state: Mutex<State> }

/// What a change asks of the feed.
#[derive(Debug, Default, PartialEq, Eq)]
pub enum Then { #[default] Nothing, Follow(String), Leave(String), Refresh }

pub struct Done { pub status: u16, pub body: Value, pub then: Then }

impl Done {
    fn no(status: u16, says: &str) -> Self { Self { status, body: json!({ "error": says }), then: Then::Nothing } }
}

// ------------------------------------------------------------------ small things the pages' values need

/// What JavaScript and Python call true.
pub fn yes(v: &Value) -> bool {
    match v {
        Value::Null => false,
        Value::Bool(b) => *b,
        Value::Number(n) => n.as_f64() != Some(0.0),
        Value::String(s) => !s.is_empty(),
        Value::Array(a) => !a.is_empty(),
        Value::Object(o) => !o.is_empty(),
    }
}

/// A whole number, also from "12" and 12.7; 0 when it isn't one.
pub fn whole(v: &Value) -> i64 {
    v.as_i64().or_else(|| v.as_f64().map(|f| f as i64)).or_else(|| v.as_str()?.trim().parse().ok()).unwrap_or(0)
}

/// A text of at most `most` letters; a number is its digits.
pub fn text(v: &Value, most: usize) -> String {
    match v {
        Value::String(s) => s.chars().take(most).collect(),
        Value::Number(n) => n.to_string().chars().take(most).collect(),
        _ => String::new(),
    }
}

fn or<'a>(a: &'a str, b: &'a str) -> &'a str { if a.is_empty() { b } else { a } }

pub fn is_playlist(id: &str) -> bool { id.strip_prefix("HP").is_some_and(|h| h.len() == 16 && h.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'))) }

pub fn new_playlist() -> String {
    let mut b = [0u8; 8];
    getrandom::getrandom(&mut b).expect("random bytes");
    b.iter().fold(String::from("HP"), |s, x| s + &format!("{x:02x}"))
}

/// A video as the lists keep it.
pub fn meta(v: &Value) -> Option<Value> {
    let id = text(&v["id"], 11);
    if !is_video(&id) { return None; }
    let mut out = json!({ "id": id });
    for k in ["title", "author", "authorId"] { out[k] = text(&v[k], 300).into(); }
    for k in ["len", "published", "views"] { out[k] = whole(&v[k]).into(); }
    if yes(&v["live"]) { out["live"] = true.into(); }
    // (a song of a playlist: its album and that album's picture)
    for k in ["album", "albumId", "art"] {
        let t = text(&v[k], 500);
        if !t.is_empty() && (k != "art" || t.starts_with("https://")) { out[k] = t.into(); }
    }
    Some(out)
}

/// Subscription groups: [{name, channels}], each name once, at most 100, with real channels only.
pub fn groups(raw: &Value) -> Vec<Value> {
    let (mut out, mut seen) = (Vec::new(), HashSet::new());
    for g in list(raw) {
        let name: String = str(&g["name"]).trim().chars().take(100).collect();
        if name.is_empty() || !seen.insert(name.clone()) { continue; }
        let mut had = HashSet::new();
        let channels: Vec<&str> = list(&g["channels"]).iter().filter_map(Value::as_str).filter(|c| is_channel(c) && had.insert(*c)).take(5000).collect();
        out.push(json!({ "name": name, "channels": channels }));
        if out.len() >= 100 { break; }
    }
    out
}

/// The hidden videos, the oldest first, with `ids` at the end (those there already stay where they are) or taken out.
pub fn hide(have: &[Value], ids: &[&str], on: bool) -> Vec<Value> {
    let have = have.iter().filter_map(Value::as_str);
    if !on { return have.filter(|x| !ids.contains(x)).map(Value::from).collect(); }
    let mut seen = HashSet::new();
    let all: Vec<&str> = have.chain(ids.iter().copied()).filter(|x| seen.insert(*x)).collect();
    all[all.len().saturating_sub(LONG)..].iter().map(|x| Value::from(*x)).collect()
}

/// What is in a list, without `id`.
fn without(l: &mut Vec<Value>, id: &str) { l.retain(|x| str(&x["id"]) != id); }

fn list_of<'a>(d: &'a mut State, k: &str) -> &'a mut Vec<Value> {
    let v = d.entry(k).or_insert_with(|| json!([]));
    if !v.is_array() { *v = json!([]); }
    v.as_array_mut().expect("a list")
}

fn map_of<'a>(d: &'a mut State, k: &str) -> &'a mut State {
    let v = d.entry(k).or_insert_with(|| json!({}));
    if !v.is_object() { *v = json!({}); }
    v.as_object_mut().expect("a map")
}

/// Whatever was in the file, with every part there and of the right kind.
pub fn complete(v: Value) -> State {
    let mut d = if let Value::Object(o) = v { o } else { State::new() };
    for (k, map) in PARTS { if map { map_of(&mut d, k); } else { list_of(&mut d, k); } }
    // (the pages and this program go by these)
    for k in ["hist", "wl", "likes"] { list_of(&mut d, k).retain(|x| is_video(str(&x["id"]))); }
    map_of(&mut d, "pos").retain(|_, p| list(p).len() >= 3);
    map_of(&mut d, "subs").retain(|id, s| is_channel(id) && s.is_object());
    map_of(&mut d, "playlists").retain(|_, p| p.is_object());
    for p in map_of(&mut d, "playlists").values_mut() {
        if let Some(p) = p.as_object_mut() { list_of(p, "items").retain(|x| is_video(str(&x["id"]))); }
    }
    d
}

/// A playlist without its videos, only which they are.
fn summary(p: &Value) -> Value {
    let items = list(&p["items"]);
    let mut s = json!({
        "title": str(&p["title"]), "count": items.len(), "first": items.first().map(|x| &x["id"]), "updated": whole(&p["updated"]),
        "ids": items.iter().map(|x| &x["id"]).collect::<Vec<_>>(),
    });
    if yes(&p["music"]) { s["music"] = true.into(); }
    s
}

/// More places than are kept: the oldest go.
fn trim_places(d: &mut State) {
    let pos = map_of(d, "pos");
    if pos.len() <= PLACES { return; }
    let mut by_age: Vec<(i64, String)> = pos.iter().map(|(k, p)| (whole(&p[2]), k.clone())).collect();
    by_age.sort();
    for (_, k) in &by_age[..by_age.len() - PLACES] { pos.shift_remove(k); }
}

/// A video at the top of the history, and nowhere else in it.
fn watched_now(d: &mut State, h: Value) {
    let hist = list_of(d, "hist");
    without(hist, str(&h["id"]));
    hist.insert(0, h);
    hist.truncate(HISTORY);
}

fn music_item(k: &str, x: &Value) -> Option<Value> {
    let id = text(&x["id"], 200).trim().to_owned();
    if id.is_empty() || (matches!(k, "recent" | "likes") && !is_video(&id)) { return None; }
    let mut out = json!({ "id": id });
    if k == "searches" { return Some(out); }
    let keys: &[&str] = if k == "opened" { &["title", "sub", "art", "kind"] } else { &["title", "artist", "artistId", "album", "albumId", "art"] };
    for f in keys { out[*f] = text(&x[*f], 500).into(); }
    if k != "opened" { out["len"] = whole(&x["len"]).into(); }
    Some(out)
}

/// {k, item} puts one first in list k; {k, drop} takes it out; {lists: {k: […]}} joins whole lists (a device's first
/// time): what is here stays first. False when it is none of these.
fn music(d: &mut State, b: &Value) -> bool {
    let m = map_of(d, "music");
    if b["lists"].is_object() {
        for (k, most) in MUSIC {
            let have = list_of(m, k);
            let mut ids: HashSet<String> = have.iter().map(|x| str(&x["id"]).to_owned()).collect();
            have.extend(list(&b["lists"][k]).iter().take(most).filter_map(|x| music_item(k, x)).filter(|x| ids.insert(str(&x["id"]).to_owned())));
            have.truncate(most);
        }
        return true;
    }
    let Some((k, most)) = MUSIC.into_iter().find(|(k, _)| b["k"] == *k) else { return false };
    if !b["drop"].is_null() {
        without(list_of(m, k), &text(&b["drop"], 200));
        return true;
    }
    let Some(item) = music_item(k, &b["item"]) else { return false };
    let have = list_of(m, k);
    without(have, str(&item["id"]));
    have.insert(0, item);
    have.truncate(most);
    true
}

fn music_state(d: &State) -> Value {
    let m = d.get("music").unwrap_or(&Value::Null);
    MUSIC.iter().map(|(k, _)| ((*k).to_owned(), Value::from(list(&m[*k])))).collect::<State>().into()
}

/// A file written beside its place and then put there, so it is never half of one.
pub fn write(at: &Path, b: &[u8]) -> std::io::Result<()> {
    use std::io::Write;
    if let Some(d) = at.parent() { std::fs::create_dir_all(d)?; }
    let new = at.with_extension("new");
    let mut f = std::fs::File::create(&new)?;
    f.write_all(b)?;
    f.sync_all()?;
    drop(f);
    std::fs::rename(new, at)
}

/// A file's bytes. One that is there but can't be read is tried again for a second: a virus scanner may be holding it.
fn bytes(at: &Path) -> std::io::Result<Vec<u8>> {
    let mut tried = 0;
    loop {
        match std::fs::read(at) {
            Err(e) if e.kind() != std::io::ErrorKind::NotFound && tried < 5 => { tried += 1; std::thread::sleep(std::time::Duration::from_millis(200)); }
            r => return r,
        }
    }
}

/// A file's JSON, Null when there is none. One that can't be read is put aside, not written over: it may still be saved by hand.
pub fn read(at: &Path) -> Value {
    let why = match bytes(at) {
        Ok(b) => match serde_json::from_slice(&b) { Ok(v) => return v, Err(e) => e.to_string() },
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Value::Null,
        Err(e) => e.to_string(),
    };
    let aside = at.with_extension(format!("broken-{}", now()));
    log!("[library] {}: {why}; kept as {}", at.display(), aside.display());
    let _ = std::fs::rename(at, aside);
    Value::Null
}

impl Library {
    pub fn open(folder: &Path) -> Self {
        let (file, last, new) = (folder.join("ytlib.json"), folder.join("ytlib.last.json"), folder.join("ytlib.last.new"));
        let was = file.exists();
        let mut v = read(&file);
        if v.is_object() {
            // as it was at this start, for when it can't be read at a later one
            if std::fs::copy(&file, &new).is_ok() { let _ = std::fs::rename(&new, &last); }
        } else if was {
            v = read(&last);
            log!("[library] {}", if v.is_object() { "as it was at the start before" } else { "begun anew" });
        }
        Self { file, state: Mutex::new(complete(v)) }
    }

    pub fn state(&self) -> MutexGuard<'_, State> { self.state.lock().unwrap_or_else(PoisonError::into_inner) }

    fn save(&self, d: &State) -> Result<(), String> {
        let b = serde_json::to_vec(d).map_err(|e| e.to_string())?;
        write(&self.file, &b).map_err(|e| { log!("[library] not saved: {e}"); e.to_string() })
    }

    /// Changes the library and keeps it. What the change says it did comes back.
    pub fn change<T>(&self, f: impl FnOnce(&mut State) -> T) -> T {
        let mut d = self.state();
        let out = f(&mut d);
        let _ = self.save(&d);
        out
    }

    pub fn follows(&self, id: &str) -> bool { self.state()["subs"].get(id).is_some() }

    pub fn following(&self) -> Vec<String> { self.state()["subs"].as_object().map(|s| s.keys().cloned().collect()).unwrap_or_default() }

    /// Everything the page starts with; playlists without their videos.
    pub fn all(&self) -> Value {
        let d = self.state();
        let mut out = json!({ "playlists": d["playlists"].as_object().into_iter().flatten().map(|(k, p)| (k.clone(), summary(p))).collect::<State>() });
        for k in ["subs", "wl", "likes", "dislikes", "groups", "blocked", "hidden"] { out[k] = d[k].clone(); }
        out
    }

    /// The same with the history, the places in the videos, the playlists' videos and the music tab's memory: for the window, which
    /// draws its pages from one copy and asks this computer only.
    pub fn whole(&self) -> Value {
        let mut out = self.all();
        let d = self.state();
        out["hist"] = list(&d["hist"]).iter().take(SHOWN).cloned().collect();
        for k in ["pos", "playlists"] { out[k] = d[k].clone(); }
        out["music"] = music_state(&d);
        out
    }

    /// /api/p/yt/mstate, pos, hist, pl. None: not one of these.
    pub fn get(&self, what: &str, q: &Asked) -> Option<(u16, Value)> {
        let d = self.state();
        let number = |k: &str, or: usize| asked(q, k).parse().unwrap_or(or);
        Some((200, match what {
            "mstate" => music_state(&d),
            "pos" => asked(q, "ids").split(',').filter(|i| is_video(i)).take(200)
                .filter_map(|i| { let p = d["pos"].get(i)?; Some((i.to_owned(), json!([p[0], p[1]]))) }).collect::<State>().into(),
            "hist" => {
                let (n, from, words) = (number("n", 40).min(200), number("o", 0), asked(q, "q").trim().to_lowercase());
                let found: Vec<&Value> = list(&d["hist"]).iter()
                    .filter(|x| words.is_empty() || format!("{} {}", str(&x["title"]), str(&x["author"])).to_lowercase().contains(&words)).collect();
                json!({ "items": found.iter().skip(from).take(n).collect::<Vec<_>>(), "total": found.len() })
            }
            "pl" => match d["playlists"].get(asked(q, "id")) {
                Some(p) => p.clone(),
                None => return Some((404, json!({ "error": "Playlist not found" }))),
            },
            _ => return None,
        }))
    }

    /// A change the page asks for. None: not one of the library's.
    pub fn post(&self, what: &str, b: &Value) -> Option<Done> {
        const KNOWN: &[&str] = &[
            "mstate", "pos", "sub", "groups", "subs/import", "list", "pl/new", "pl/add", "pl/order", "pl/del", "pl/move", "pl/rename", "hist/del", "block", "hide", "pos/del", "watched",
        ];
        if !KNOWN.contains(&what) { return None; }
        let mut d = self.state();
        let done = apply(&mut d, what, b);
        if done.status == 200 && self.save(&d).is_err() { return Some(Done::no(500, "Couldn't write the library to the disk")); }
        Some(done)
    }
}

fn apply(d: &mut State, what: &str, b: &Value) -> Done {
    let at = now();
    let mut res = json!({ "ok": true });
    let mut then = Then::Nothing;
    let id = str(&b["id"]);
    match what {
        "mstate" => {
            if !music(d, b) { return Done::no(400, "bad music item"); }
            res = music_state(d);
        }
        "pos" => {
            if !is_video(id) { return Done::no(400, "bad id"); }
            map_of(d, "pos").insert(id.to_owned(), json!([whole(&b["t"]), whole(&b["len"]), at]));
            trim_places(d);
            let new = if yes(&b["meta"]) { meta(&b["meta"]) } else { None };
            let old = list(&d["hist"]).iter().find(|h| str(&h["id"]) == id).cloned();
            if new.is_some() || old.is_some() {
                let mut h = old.unwrap_or_else(|| json!({}));
                for (k, v) in new.as_ref().and_then(Value::as_object).into_iter().flatten() { h[k.as_str()] = v.clone(); }
                h["at"] = at.into();
                h["id"] = id.into();
                watched_now(d, h);
            }
        }
        "sub" => {
            if !is_channel(id) { return Done::no(400, "bad channel"); }
            let subs = map_of(d, "subs");
            if yes(&b["on"]) {
                subs.insert(id.to_owned(), json!({ "name": or(&text(&b["name"], 200), id), "thumb": text(&b["thumb"], 500), "at": at }));
                then = Then::Follow(id.to_owned());
            } else {
                subs.shift_remove(id);
                then = Then::Leave(id.to_owned());
            }
        }
        "groups" => {
            d.insert("groups".into(), groups(&b["groups"]).into());
            res["groups"] = d["groups"].clone();
        }
        "subs/import" => {
            let subs = map_of(d, "subs");
            let mut added = 0;
            for x in list(&b["list"]).iter().take(2000) {
                let id = str(&x["id"]);
                if !is_channel(id) || subs.contains_key(id) { continue; }
                subs.insert(id.to_owned(), json!({ "name": or(&text(&x["name"], 200), id), "thumb": text(&x["thumb"], 500), "at": at }));
                added += 1;
            }
            res["added"] = added.into();
            if added > 0 { then = Then::Refresh; }
        }
        "list" => {
            let Some(v) = meta(&b["video"]) else { return Done::no(400, "bad video") };
            let (name, on, id) = (str(&b["list"]), yes(&b["on"]), str(&v["id"]).to_owned());
            match name {
                "wl" | "likes" => {
                    let l = list_of(d, name);
                    without(l, &id);
                    if on { l.insert(0, v); }
                    l.truncate(LONG);
                }
                "dislikes" => {
                    let l = list_of(d, name);
                    l.retain(|x| x.as_str() != Some(&id));
                    if on { l.push(id.into()); }
                }
                _ => {
                    let Some(p) = map_of(d, "playlists").get_mut(name) else { return Done::no(404, "Playlist not found") };
                    if let Some(p) = p.as_object_mut() {
                        let l = list_of(p, "items");
                        without(l, &id);
                        if on { l.push(v); }
                    }
                    p["updated"] = at.into();
                    res["playlist"] = summary(p);
                }
            }
        }
        "pl/new" => {
            let title: String = str(&b["title"]).trim().chars().take(150).collect();
            if title.is_empty() { return Done::no(400, "Please enter a name"); }
            let all = map_of(d, "playlists");
            // the apps make the id themselves, so a playlist made offline keeps it
            let id = if is_playlist(id) && !all.contains_key(id) { id.to_owned() } else { new_playlist() };
            // (one video, or a whole list that is brought in: each of them once)
            let mut had = HashSet::new();
            let items: Vec<Value> = std::iter::once(&b["video"]).chain(list(&b["items"])).filter_map(meta).filter(|x| had.insert(str(&x["id"]).to_owned())).take(LONG).collect();
            let mut p = json!({ "title": title, "items": items, "updated": at });
            if b["music"] == true { p["music"] = true.into(); }
            res["id"] = id.clone().into();
            res["playlist"] = summary(&p);
            all.insert(id, p);
        }
        // many at once, each of them once: {id, items, at: where to, or at the end}
        "pl/add" => {
            let Some(p) = map_of(d, "playlists").get_mut(id) else { return Done::no(404, "Playlist not found") };
            let Some(o) = p.as_object_mut() else { return Done::no(404, "Playlist not found") };
            let l = list_of(o, "items");
            let mut had: HashSet<String> = l.iter().map(|x| str(&x["id"]).to_owned()).collect();
            let new: Vec<Value> = list(&b["items"]).iter().filter_map(meta).filter(|x| had.insert(str(&x["id"]).to_owned())).take(LONG.saturating_sub(l.len())).collect();
            res["added"] = new.len().into();
            let to = b["at"].as_u64().map_or(l.len(), |n| (n as usize).min(l.len()));
            l.splice(to..to, new);
            p["updated"] = at.into();
            res["playlist"] = summary(p);
        }
        // the whole of it in the order of `ids`; what isn't among them is taken out
        "pl/order" => {
            let Some(p) = map_of(d, "playlists").get_mut(id) else { return Done::no(404, "Playlist not found") };
            let Some(o) = p.as_object_mut() else { return Done::no(404, "Playlist not found") };
            let l = list_of(o, "items");
            let mut have: HashMap<String, Value> = std::mem::take(l).into_iter().map(|x| (str(&x["id"]).to_owned(), x)).collect();
            l.extend(list(&b["ids"]).iter().filter_map(|i| have.remove(str(i))));
            p["updated"] = at.into();
            res["playlist"] = summary(p);
        }
        "pl/del" => { map_of(d, "playlists").shift_remove(id); }
        "pl/move" => {
            // (Watch later is put in order the same way)
            let later = id == "wl";
            let l = if later { list_of(d, "wl") } else {
                let Some(p) = map_of(d, "playlists").get_mut(id).and_then(Value::as_object_mut) else { return Done::no(404, "Playlist not found") };
                list_of(p, "items")
            };
            let place = |k: &str| b[k].as_i64().or_else(|| b[k].as_str()?.parse().ok()).and_then(|n| usize::try_from(n).ok()).filter(|n| *n < l.len());
            let (Some(from), Some(to)) = (place("from"), place("to")) else { return Done::no(400, "bad position") };
            let x = l.remove(from);
            l.insert(to, x);
            if !later {
                let p = &mut map_of(d, "playlists")[id];
                p["updated"] = at.into();
                res["playlist"] = summary(p);
            }
        }
        "pl/rename" => {
            let Some(p) = map_of(d, "playlists").get_mut(id) else { return Done::no(404, "Playlist not found") };
            let title: String = or(str(&b["title"]), str(&p["title"])).trim().chars().take(150).collect();
            p["title"] = title.into();
            p["updated"] = at.into();
            res["playlist"] = summary(p);
        }
        "hist/del" => {
            if yes(&b["all"]) {
                list_of(d, "hist").clear();
                map_of(d, "pos").clear();
            } else {
                without(list_of(d, "hist"), id);
                map_of(d, "pos").shift_remove(id);
            }
        }
        "block" => {
            if !is_channel(id) { return Done::no(400, "bad channel"); }
            let all = map_of(d, "blocked");
            if b["on"].is_null() || yes(&b["on"]) {
                if !all.contains_key(id) && all.len() >= LONG { return Done::no(400, "too many"); }
                all.insert(id.to_owned(), or(&text(&b["name"], 200), id).into());
            } else {
                all.shift_remove(id);
            }
            res["blocked"] = d["blocked"].clone();
        }
        "hide" => {
            let ids: Vec<&str> = if b.get("ids").is_some() {
                list(&b["ids"]).iter().take(LONG).filter_map(Value::as_str).filter(|i| is_video(i)).collect()
            } else if is_video(id) { vec![id] } else { return Done::no(400, "bad video") };
            let all = hide(list(&d["hidden"]), &ids, b["on"].is_null() || yes(&b["on"]));
            res["hidden"] = all.len().into();           // only how many: the list can be long
            d.insert("hidden".into(), all.into());
        }
        // only where videos were left (Home's "Resume playback"): the history stays
        "pos/del" => {
            let pos = map_of(d, "pos");
            if yes(&b["all"]) { pos.clear(); } else {
                let Some(ids) = b["ids"].as_array() else { return Done::no(400, "bad ids") };
                for i in ids.iter().filter_map(Value::as_str) { pos.shift_remove(i); }
            }
        }
        "watched" => {
            if !is_video(id) { return Done::no(400, "bad id"); }
            let Some(on) = b["watched"].as_bool() else { return Done::no(400, "bad watched") };
            if on {
                let n = watched(d, id, &b["meta"], at);
                res["watched"] = true.into();
                res["pos"] = json!([n, n]);
            } else {
                without(list_of(d, "hist"), id);
                map_of(d, "pos").shift_remove(id);
                res["watched"] = false.into();
                res["pos"] = Value::Null;
            }
        }
        _ => return Done::no(404, "not found"),
    }
    Done { status: 200, body: res, then }
}

/// Marked as watched: at its end, and at the top of the history. How long it is comes back, 1 when nobody knows.
fn watched(d: &mut State, id: &str, about: &Value, at: i64) -> i64 {
    let new = about.as_object().and_then(|o| { let mut o = o.clone(); o.insert("id".into(), id.into()); meta(&o.into()) });
    let old = list(&d["hist"]).iter().find(|h| str(&h["id"]) == id).cloned();
    let known = [
        new.as_ref().map_or(0, |m| whole(&m["len"])),
        old.as_ref().map_or(0, |h| whole(&h["len"])),
        d["pos"].get(id).map_or(0, |p| whole(&p[1])).max(1),
    ];
    let len = known.into_iter().find(|n| *n > 0).unwrap_or(1);
    map_of(d, "pos").insert(id.to_owned(), json!([len, len, at]));
    trim_places(d);
    let mut h = old.unwrap_or_else(|| json!({}));
    // what is known stays when the page knows less
    let nothing = json!({ "title": "", "author": "", "authorId": "", "len": 0, "published": 0, "views": 0 });
    for (k, v) in new.as_ref().unwrap_or(&nothing).as_object().into_iter().flatten() {
        let better = match v { Value::Number(_) => whole(v) > 0, _ => yes(v) };
        if better || !yes(&h[k.as_str()]) { h[k.as_str()] = v.clone(); }
    }
    if len > 1 && whole(&h["len"]) == 0 { h["len"] = len.into(); }
    h["id"] = id.into();
    h["at"] = at.into();
    watched_now(d, h);
    len
}

#[cfg(test)]
mod tests {
    use super::*;

    const A: &str = "aaaaaaaaaaa";
    const B: &str = "bbbbbbbbbbb";
    const C: &str = "UCabcdefghijklmnopqrstuv";

    fn empty() -> State { complete(Value::Null) }

    fn ok(d: &mut State, what: &str, b: Value) -> Value {
        let done = apply(d, what, &b);
        assert_eq!(done.status, 200, "{what} {b}: {}", done.body);
        done.body
    }

    #[test]
    fn a_library_from_anything() {
        let d = complete(json!({ "hist": [{ "id": A }, { "id": "x" }, 5], "subs": [], "pos": { A: [1, 2, 3], B: 5 }, "more": 1 }));
        assert_eq!(d["hist"], json!([{ "id": A }]));
        assert_eq!((&d["subs"], &d["pos"], &d["more"]), (&json!({}), &json!({ A: [1, 2, 3] }), &json!(1)));
    }

    #[test]
    fn where_a_video_was_left() {
        let mut d = empty();
        ok(&mut d, "pos", json!({ "id": A, "t": 12.7, "len": 100 }));
        assert!(list(&d["hist"]).is_empty());                       // without a title it isn't in the history
        ok(&mut d, "pos", json!({ "id": A, "t": 20, "len": 100, "meta": { "id": A, "title": "One", "len": 100 } }));
        ok(&mut d, "pos", json!({ "id": B, "t": 1, "len": 5, "meta": { "id": B, "title": "Two" } }));
        ok(&mut d, "pos", json!({ "id": A, "t": 30, "len": 100 }));
        assert_eq!(list(&d["hist"]).iter().map(|h| str(&h["title"])).collect::<Vec<_>>(), ["One", "Two"]);
        assert_eq!(d["pos"][A][0], 30);
        assert_eq!(apply(&mut d, "pos", &json!({ "id": "short" })).status, 400);
        ok(&mut d, "pos/del", json!({ "ids": [A] }));
        assert!(d["pos"].get(A).is_none() && list(&d["hist"]).len() == 2);
        ok(&mut d, "hist/del", json!({ "id": B }));
        assert_eq!(list(&d["hist"]).len(), 1);
    }

    #[test]
    fn marked_as_watched() {
        let mut d = empty();
        assert_eq!(ok(&mut d, "watched", json!({ "id": A, "watched": true }))["pos"], json!([1, 1]));
        assert_eq!(ok(&mut d, "watched", json!({ "id": A, "watched": true, "meta": { "title": "One", "len": 60 } }))["pos"], json!([60, 60]));
        assert_eq!(ok(&mut d, "watched", json!({ "id": A, "watched": true }))["pos"], json!([60, 60]));
        assert_eq!((str(&d["hist"][0]["title"]), &d["hist"][0]["len"]), ("One", &json!(60)));
        ok(&mut d, "watched", json!({ "id": A, "watched": false }));
        assert!(list(&d["hist"]).is_empty() && d["pos"].get(A).is_none());
        assert_eq!(apply(&mut d, "watched", &json!({ "id": A })).status, 400);
    }

    #[test]
    fn playlists() {
        let mut whole = State::new();
        let new = ok(&mut whole, "pl/new", json!({ "title": "Many", "music": true, "items": [{ "id": A }, { "id": "x" }, { "id": B }, { "id": A }] }));
        assert_eq!((&new["playlist"]["ids"], &new["playlist"]["music"]), (&json!([A, B]), &json!(true)));
        let mut d = empty();
        let id = str(&ok(&mut d, "pl/new", json!({ "title": " Mine ", "video": { "id": A } }))["id"]).to_owned();
        assert!(is_playlist(&id));
        let s = ok(&mut d, "list", json!({ "list": id, "on": true, "video": { "id": B, "title": "Two" } }));
        assert_eq!(s["playlist"]["ids"], json!([A, B]));
        assert_eq!(ok(&mut d, "pl/move", json!({ "id": id, "from": 1, "to": 0 }))["playlist"]["ids"], json!([B, A]));
        assert_eq!(apply(&mut d, "pl/move", &json!({ "id": id, "from": 0, "to": 2 })).status, 400);
        let c = "ccccccccccc";
        let s = ok(&mut d, "pl/add", json!({ "id": id, "at": 1, "items": [{ "id": A }, { "id": c, "album": "Al", "art": "http://x" }, { "id": "bad" }] }));
        assert_eq!((&s["added"], &s["playlist"]["ids"]), (&json!(1), &json!([B, c, A])));
        assert_eq!((&d["playlists"][&id]["items"][1]["album"], &d["playlists"][&id]["items"][1]["art"]), (&json!("Al"), &Value::Null));
        assert_eq!(ok(&mut d, "pl/order", json!({ "id": id, "ids": [A, B, "bad", A] }))["playlist"]["ids"], json!([A, B]));
        assert_eq!(ok(&mut d, "pl/rename", json!({ "id": id, "title": "Ours" }))["playlist"]["title"], "Ours");
        ok(&mut d, "list", json!({ "list": id, "on": false, "video": { "id": B } }));
        assert_eq!(list(&d["playlists"][&id]["items"]).len(), 1);
        ok(&mut d, "pl/del", json!({ "id": id }));
        assert_eq!(apply(&mut d, "list", &json!({ "list": id, "on": true, "video": { "id": B } })).status, 404);
    }

    #[test]
    fn channels() {
        let mut d = empty();
        assert_eq!(apply(&mut d, "sub", &json!({ "id": C, "on": true })).then, Then::Follow(C.into()));
        assert_eq!(d["subs"][C]["name"], C);
        assert_eq!(ok(&mut d, "subs/import", json!({ "list": [{ "id": C }, { "id": "no" }] }))["added"], 0);
        assert_eq!(ok(&mut d, "block", json!({ "id": C, "name": "X" }))["blocked"], json!({ C: "X" }));
        assert_eq!(ok(&mut d, "block", json!({ "id": C, "on": false }))["blocked"], json!({}));
        assert_eq!(ok(&mut d, "groups", json!({ "groups": [{ "name": "a", "channels": [C, C, "no"] }, { "name": "a" }] }))["groups"], json!([{ "name": "a", "channels": [C] }]));
        assert_eq!(apply(&mut d, "sub", &json!({ "id": C, "on": false })).then, Then::Leave(C.into()));
    }

    #[test]
    fn hidden_videos() {
        assert_eq!(hide(&[json!(A), json!(5)], &[B, A], true), [json!(A), json!(B)]);
        assert_eq!(hide(&[json!(A), json!(B)], &[A], false), [json!(B)]);
        let mut d = empty();
        assert_eq!(ok(&mut d, "hide", json!({ "ids": [A, "no", B] }))["hidden"], 2);
        assert_eq!(ok(&mut d, "hide", json!({ "id": A, "on": false }))["hidden"], 1);
    }

    #[test]
    fn the_music_tabs_memory() {
        let mut d = empty();
        ok(&mut d, "mstate", json!({ "k": "recent", "item": { "id": A, "title": "Song", "len": "61" } }));
        let m = ok(&mut d, "mstate", json!({ "lists": { "recent": [{ "id": B }, { "id": A }], "searches": [{ "id": "words" }] } }));
        assert_eq!(list(&m["recent"]).iter().map(|x| str(&x["id"])).collect::<Vec<_>>(), [A, B]);
        assert_eq!((&m["recent"][0]["len"], &m["searches"]), (&json!(61), &json!([{ "id": "words" }])));
        assert_eq!(ok(&mut d, "mstate", json!({ "k": "recent", "drop": A }))["recent"].as_array().map(Vec::len), Some(1));
        assert_eq!(apply(&mut d, "mstate", &json!({ "k": "other", "item": { "id": A } })).status, 400);
    }
}
