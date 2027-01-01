//! Playlists brought over from another music app: read from a link (Spotify, Apple Music, Deezer, YouTube Music) or from a
//! file that app or a converter gave out. What is there are titles and artists; each is looked up at YouTube in turn
//! (engine, music/same.rs), unhurried, and a list is put into the library when all of it was. It goes on after a restart.
use std::collections::HashSet;
use std::path::PathBuf;
use std::sync::{Mutex, MutexGuard, PoisonError};
use std::time::Duration;

use serde::{Deserialize, Serialize};
use serde_json::{json, Value};

use crate::models::Song;
use crate::{engine, keep, trs};

/// More than this isn't taken from one list.
const MOST: usize = 5000;
/// Spotify shows no more of a list by its link.
const SPOTIFY: usize = 100;

#[derive(Serialize, Deserialize, Clone, Debug, Default, PartialEq)]
#[serde(default)]
pub struct Wanted {
    pub title: String,
    pub artist: String,
    pub album: String,
    pub len: i64,
    /// it was looked for
    pub done: bool,
    /// SongMeta of what was found; null: nothing
    pub got: Value,
}

#[derive(Serialize, Deserialize, Clone, Debug, Default, PartialEq)]
#[serde(default)]
pub struct List {
    pub title: String,
    pub songs: Vec<Wanted>,
    /// these are the liked songs, and go there
    pub liked: bool,
    pub take: bool,
    /// the link had only its first songs
    pub cut: bool,
    /// the playlist it became
    pub id: String,
    pub put: bool,
}

/// What is being brought over. Kept in bring.json, so a restart goes on with it.
#[derive(Serialize, Deserialize, Clone, Debug, Default)]
#[serde(default)]
pub struct Job { pub lists: Vec<List>, pub going: bool, pub waiting: bool }

static JOB: Mutex<Option<Job>> = Mutex::new(None);
/// Only the worker of this turn works: a new one or a stop ends the one before.
static TURN: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);

fn held() -> MutexGuard<'static, Option<Job>> { JOB.lock().unwrap_or_else(PoisonError::into_inner) }
fn file() -> PathBuf { keep::beside("bring.json") }

// ------------------------------------------------------------------ reading what another app gave

fn clean(s: &str) -> String { s.split_whitespace().collect::<Vec<_>>().join(" ").chars().take(300).collect() }

fn song(title: &str, artist: &str, album: &str, len: i64) -> Option<Wanted> {
    let title = clean(title);
    (!title.is_empty()).then(|| Wanted { title, artist: clean(artist), album: clean(album), len: len.max(0), ..Default::default() })
}

fn list(title: &str, songs: Vec<Wanted>) -> List {
    let mut had = HashSet::new();
    let mut songs: Vec<Wanted> = songs.into_iter().filter(|s| had.insert((s.title.to_lowercase(), s.artist.to_lowercase()))).collect();
    songs.truncate(MOST);
    List { title: clean(title), songs, take: true, ..Default::default() }
}

fn s(v: &Value) -> &str { v.as_str().unwrap_or("") }
fn each(v: &Value) -> impl Iterator<Item = &Value> { v.as_array().into_iter().flatten() }

/// Rows of cells, "quoted ""ones""" among them.
fn cells(text: &str, between: char) -> Vec<Vec<String>> {
    let (mut out, mut row, mut cell, mut quoted) = (vec![], vec![], String::new(), false);
    let mut it = text.chars().peekable();
    while let Some(c) = it.next() {
        match c {
            '"' if quoted && it.peek() == Some(&'"') => { it.next(); cell.push('"'); }
            '"' if quoted => quoted = false,
            '"' if cell.is_empty() => quoted = true,
            c if c == between && !quoted => row.push(std::mem::take(&mut cell)),
            '\r' | '\n' if !quoted => if !row.is_empty() || !cell.is_empty() { row.push(std::mem::take(&mut cell)); out.push(std::mem::take(&mut row)); },
            c => cell.push(c),
        }
    }
    if !row.is_empty() || !cell.is_empty() { row.push(cell); out.push(row); }
    out
}

/// "217000", "217", "3:37" in seconds.
fn seconds(t: &str, ms: bool) -> i64 {
    let t = t.trim();
    if t.contains(':') { return t.split(':').fold(0, |n, p| n * 60 + p.trim().parse::<i64>().unwrap_or(0)); }
    let n = t.parse::<f64>().unwrap_or(0.0) as i64;
    if ms || n > 36_000 { n / 1000 } else { n }
}

/// A table with a line that names its columns: Exportify's, TuneMyMusic's, Soundiiz', Apple Music's.
fn table(text: &str, name: &str) -> Vec<List> {
    let head = text.lines().next().unwrap_or("");
    let between = ['\t', ';', ','].into_iter().max_by_key(|c| head.matches(*c).count()).unwrap_or(',');
    let rows = cells(text, between);
    let Some(top) = rows.first() else { return vec![] };
    let top: Vec<String> = top.iter().map(|c| c.trim().trim_start_matches('\u{feff}').to_lowercase()).collect();
    let at = |names: &[&str]| names.iter().find_map(|n| top.iter().position(|c| c == n));
    let (Some(title), Some(by)) = (at(&["track name", "title", "name", "track", "song", "song name", "track title"]), at(&["artist name(s)", "artist name", "artist", "artists", "track artist"])) else { return vec![] };
    let album = at(&["album name", "album"]);
    let len = at(&["track duration (ms)", "duration (ms)", "duration_ms", "duration", "time", "length"]);
    let ms = len.is_some_and(|i| top[i].contains("ms"));
    let of = at(&["playlist name", "playlist"]);
    let mut out: Vec<(String, Vec<Wanted>)> = vec![];
    for r in &rows[1..] {
        let cell = |i: Option<usize>| i.and_then(|i| r.get(i)).map_or("", |c| c.trim());
        let Some(x) = song(cell(Some(title)), cell(Some(by)), cell(album), seconds(cell(len), ms)) else { continue };
        let to = match cell(of) { "" => name, t => t };
        match out.iter_mut().find(|l| l.0 == to) { Some(l) => l.1.push(x), None => out.push((to.to_owned(), vec![x])) }
    }
    out.into_iter().map(|(t, l)| list(&t, l)).collect()
}

/// #EXTINF:217,IU - Blueming
fn m3u(text: &str, name: &str) -> Vec<List> {
    let songs = text.lines().filter_map(|l| l.trim().strip_prefix("#EXTINF:")).filter_map(|l| {
        let (len, said) = l.split_once(',')?;
        let (by, title) = said.split_once(" - ").unwrap_or(("", said));
        song(title, by, "", seconds(len.split_whitespace().next().unwrap_or(""), false))
    }).collect();
    vec![list(name, songs)]
}

/// A line for each: "IU - Blueming". None when many lines aren't like that.
fn plain(text: &str, name: &str) -> Vec<List> {
    let lines: Vec<&str> = text.lines().map(str::trim).filter(|l| !l.is_empty()).collect();
    let songs: Vec<Wanted> = lines.iter().filter_map(|l| {
        let (by, title) = [" - ", " – ", " — "].iter().find_map(|d| l.split_once(d))?;
        // ("12. IU - Blueming")
        song(title, by.trim_start_matches(|c: char| c.is_ascii_digit()).strip_prefix(". ").unwrap_or(by), "", 0)
    }).collect();
    if songs.len() * 2 <= lines.len() { vec![] } else { vec![list(name, songs)] }
}

/// What Spotify sends who asks it for their data: Playlist1.json, YourLibrary.json, StreamingHistory_music_0.json.
fn spotify_data(v: &Value) -> Vec<List> {
    if v["playlists"].is_array() {
        return each(&v["playlists"]).map(|p| list(s(&p["name"]), each(&p["items"]).filter_map(|i| {
            let t = &i["track"];
            song(s(&t["trackName"]), s(&t["artistName"]), s(&t["albumName"]), 0)
        }).collect())).collect();
    }
    if v["tracks"].is_array() {
        let mut l = list(&trs("Liked songs"), each(&v["tracks"]).filter_map(|t| song(s(&t["track"]), s(&t["artist"]), s(&t["album"]), 0)).collect());
        l.liked = true;
        return vec![l];
    }
    // what was listened to: the most played of it
    let mut count: std::collections::HashMap<(String, String), usize> = Default::default();
    for p in each(v).filter(|p| p["msPlayed"].as_i64().or(p["ms_played"].as_i64()).unwrap_or(0) >= 30_000) {
        let or = |a: &str, b: &str| if s(&p[a]).is_empty() { s(&p[b]).to_owned() } else { s(&p[a]).to_owned() };
        *count.entry((or("trackName", "master_metadata_track_name"), or("artistName", "master_metadata_album_artist_name"))).or_default() += 1;
    }
    let mut all: Vec<_> = count.into_iter().collect();
    all.sort_by(|a, b| b.1.cmp(&a.1).then_with(|| a.0.cmp(&b.0)));
    vec![list(&trs("Most played"), all.into_iter().take(100).filter_map(|((t, a), _)| song(&t, &a, "", 0)).collect())]
}

/// A file's letters, however it was saved (Apple Music writes two bytes each).
pub fn letters(b: &[u8]) -> String {
    let wide = |le: bool| String::from_utf16_lossy(&b[2..].chunks_exact(2).map(|c| if le { u16::from_le_bytes([c[0], c[1]]) } else { u16::from_be_bytes([c[0], c[1]]) }).collect::<Vec<_>>());
    match b { [0xff, 0xfe, ..] => wide(true), [0xfe, 0xff, ..] => wide(false), _ => String::from_utf8_lossy(b).into_owned() }
}

/// What a file has; nothing when it isn't one of these.
pub fn from_file(name: &str, text: &str) -> Vec<List> {
    let text = text.trim_start_matches('\u{feff}').trim();
    let found = if let Ok(v) = serde_json::from_str::<Value>(text) { spotify_data(&v) }
        else if text.starts_with("#EXTM3U") || text.contains("#EXTINF:") { m3u(text, name) }
        else { match table(text, name) { l if l.is_empty() => plain(text, name), l => l } };
    found.into_iter().filter(|l| !l.songs.is_empty()).collect()
}

// ------------------------------------------------------------------ reading a link

/// Where a link that was pasted goes.
#[derive(Clone, Debug, PartialEq)]
pub enum Link { Song(String), List(String), Album(String), Artist(String), Elsewhere(String) }

/// A link to music, or None for words to search for.
pub fn link(t: &str) -> Option<Link> {
    let t = t.trim();
    if t.contains(char::is_whitespace) { return None; }
    if let Some(r) = t.strip_prefix("spotify:") {
        let (kind, id) = r.split_once(':')?;
        return (matches!(kind, "playlist" | "album") && is_id(id)).then(|| Link::Elsewhere(format!("https://open.spotify.com/{kind}/{id}")));
    }
    let r = t.strip_prefix("https://").or_else(|| t.strip_prefix("http://")).unwrap_or(t);
    let (host, rest) = r.split_once('/')?;
    let (path, q) = rest.split_once('?').unwrap_or((rest, ""));
    let q = q.split('#').next().unwrap_or("");
    let asked = |k: &str| q.split('&').filter_map(|p| p.split_once('=')).find(|p| p.0 == k).map_or("", |p| p.1);
    match host.trim_start_matches("www.").trim_start_matches("m.") {
        "music.youtube.com" | "youtube.com" => {
            let (v, l) = (asked("v"), asked("list"));
            if path == "playlist" && is_id(l) { return Some(if l.starts_with("OLAK") { Link::Album(l.into()) } else { Link::List(l.into()) }); }
            if path == "watch" && v.len() == 11 && is_id(v) { return Some(Link::Song(v.into())); }
            if let Some(a) = path.strip_prefix("channel/") { return is_id(a).then(|| Link::Artist(a.into())); }
            let b = path.strip_prefix("browse/")?;
            if !is_id(b) { return None; }
            Some(if b.starts_with("MPRE") { Link::Album(b.into()) } else if let Some(l) = b.strip_prefix("VL") { Link::List(l.into()) } else if b.starts_with("UC") { Link::Artist(b.into()) } else { return None })
        }
        "youtu.be" => (path.len() == 11 && is_id(path)).then(|| Link::Song(path.into())),
        "open.spotify.com" | "music.apple.com" | "deezer.com" | "link.deezer.com" => Some(Link::Elsewhere(format!("https://{r}"))),
        _ => None,
    }
}

fn is_id(s: &str) -> bool { !s.is_empty() && s.len() <= 80 && s.bytes().all(|b| b.is_ascii_alphanumeric() || b"-_.".contains(&b)) }

/// What stands between `a` and `b` in a page.
fn between<'a>(t: &'a str, a: &str, b: &str) -> Option<&'a str> {
    let r = &t[t.find(a)? + a.len()..];
    Some(&r[..r.find(b)?])
}

/// The page Spotify has for a player in other sites: its first hundred songs.
fn spotify_page(t: &str) -> Option<List> {
    let v: Value = serde_json::from_str(between(t, "<script id=\"__NEXT_DATA__\" type=\"application/json\">", "</script>")?).ok()?;
    let e = &v["props"]["pageProps"]["state"]["data"]["entity"];
    let songs: Vec<Wanted> = each(&e["trackList"]).filter(|x| matches!(s(&x["entityType"]), "" | "track"))
        .filter_map(|x| song(s(&x["title"]), s(&x["subtitle"]), "", x["duration"].as_i64().unwrap_or(0) / 1000)).collect();
    let cut = songs.len() >= SPOTIFY;
    let name = if s(&e["name"]).is_empty() { &e["title"] } else { &e["name"] };
    (!songs.is_empty()).then(|| List { cut, ..list(s(name), songs) })
}

fn apple_page(t: &str) -> Option<List> {
    let a = t.find("id=\"serialized-server-data\"")?;
    let v: Value = serde_json::from_str(between(&t[a..], ">", "</script>")?).ok()?;
    let mut songs = vec![];
    for part in each(&v["data"][0]["data"]["sections"]) {
        for x in each(&part["items"]).filter(|x| s(&x["id"]).starts_with("track-lockup")) {
            songs.extend(song(s(&x["title"]), s(&x["artistName"]), s(&x["tertiaryLinks"][0]["title"]), x["duration"].as_i64().unwrap_or(0) / 1000));
        }
    }
    let name = between(t, "<meta property=\"og:title\" content=\"", "\"").or_else(|| between(t, "<title>", "</title>")).unwrap_or("");
    let name = name.split(" on Apple Music").next().unwrap_or(name);
    // (a page's words, not a program's)
    let name = name.replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'").replace(['\u{200e}', '\u{200f}'], "");
    (!songs.is_empty()).then(|| list(&name, songs))
}

/// Deezer tells anybody who asks, a hundred at a time.
fn deezer(kind: &str, id: &str, ask: impl Fn(&str) -> Option<String>) -> Option<List> {
    let get = |u: &str| ask(u).and_then(|t| serde_json::from_str::<Value>(&t).ok());
    let head = get(&format!("https://api.deezer.com/{kind}/{id}"))?;
    let (mut songs, mut n) = (vec![], 0);
    while n < MOST {
        let Some(p) = get(&format!("https://api.deezer.com/{kind}/{id}/tracks?index={n}&limit=100")) else { break };
        let got = each(&p["data"]).count();
        songs.extend(each(&p["data"]).filter_map(|x| song(s(&x["title"]), s(&x["artist"]["name"]), s(&x["album"]["title"]), x["duration"].as_i64().unwrap_or(0))));
        n += got;
        if got == 0 || p["next"].as_str().is_none() { break; }
    }
    (!songs.is_empty()).then(|| list(s(&head["title"]), songs))
}

/// The list behind a link, asked for on a thread of its own. Err: why not, in words.
pub fn from_link(url: &str) -> Result<List, String> {
    let no = || trs("Couldn't read this link. Is the playlist public?");
    let parts: Vec<&str> = url.split(['?', '#']).next().unwrap_or("").split('/').skip(2).filter(|p| !p.is_empty()).collect();
    let after = |k: &str| parts.iter().position(|p| *p == k).and_then(|i| parts.get(i + 1)).copied().filter(|i| is_id(i));
    let kind = ["playlist", "album"].into_iter().find(|k| after(k).is_some());
    let got = match parts.first().copied().unwrap_or("") {
        "open.spotify.com" => kind.and_then(|k| engine::elsewhere(&format!("https://open.spotify.com/embed/{k}/{}", after(k)?))).and_then(|t| spotify_page(&t)),
        "music.apple.com" => engine::elsewhere(url).and_then(|t| apple_page(&t)),
        h if h.ends_with("deezer.com") => match kind {
            Some(k) => deezer(k, after(k).unwrap_or(""), engine::elsewhere),
            // (a short link leads to the long one, which its page names)
            None => engine::elsewhere(url).and_then(|t| {
                let long = between(&t, "<link rel=\"canonical\" href=\"", "\"")?.to_owned();
                let k = ["playlist", "album"].into_iter().find(|k| long.contains(&format!("/{k}/")))?;
                let id: String = long.split(&format!("/{k}/")).nth(1)?.chars().take_while(char::is_ascii_digit).collect();
                deezer(k, &id, engine::elsewhere)
            }),
        },
        _ => None,
    };
    got.ok_or_else(no)
}

// ------------------------------------------------------------------ the work

/// What is being brought over, for the page.
pub fn now() -> Option<Job> { held().clone() }

/// How many were looked for, of how many.
pub fn far(j: &Job) -> (usize, usize) {
    let all = || j.lists.iter().filter(|l| l.take).flat_map(|l| &l.songs);
    (all().filter(|s| s.done).count(), all().count())
}

/// The same in short: so many looked for, of so many, and whether it goes on. None: nothing is there.
pub fn glance() -> Option<(usize, usize, bool)> { held().as_ref().map(|j| { let (a, b) = far(j); (a, b, j.going) }) }

fn write_down() {
    let t = held().as_ref().map(|j| serde_json::to_vec(j).unwrap_or_default());
    match t {
        Some(b) => if let Err(e) = keep::write(&file(), &b) { crate::bridge::note(&format!("bring.json: {e}")); },
        None => { let _ = std::fs::remove_file(file()); }
    }
}

/// Found lists, to be looked over before anything is done with them. They come after those that are there already.
pub fn offer(new: Vec<List>) {
    let mut h = held();
    let j = h.get_or_insert_with(Job::default);
    // (while it goes on, they wait to be switched on; and none before them may go, they are counted from the first)
    if j.going { j.lists.extend(new.into_iter().map(|l| List { take: false, ..l })); } else { j.lists.retain(|l| !l.put); j.lists.extend(new); }
}

pub fn take(i: usize, on: bool) { if let Some(l) = held().as_mut().and_then(|j| j.lists.get_mut(i)) { l.take = on; } }

/// Everything about it is forgotten. What was put into the library stays there.
pub fn forget() { TURN.fetch_add(1, std::sync::atomic::Ordering::Relaxed); *held() = None; write_down(); }

/// Stands still; what was found so far stays.
pub fn stop() {
    TURN.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
    if let Some(j) = held().as_mut() { (j.going, j.waiting) = (false, false); }
    write_down();
}

pub fn begin() {
    use std::sync::atomic::Ordering::Relaxed;
    let turn = TURN.fetch_add(1, Relaxed) + 1;
    {
        let mut h = held();
        let Some(j) = h.as_mut().filter(|j| j.lists.iter().any(|l| l.take && !l.put)) else { return };
        (j.going, j.waiting) = (true, false);
    }
    write_down();
    std::thread::spawn(move || {
        let on = || TURN.load(Relaxed) == turn;
        let (mut since, mut refused) = (0, 0u32);
        loop {
            if !on() { return; }
            // the next that wasn't looked for, in the first list that isn't through
            let next = {
                let h = held();
                let Some(j) = h.as_ref() else { return };
                let next = j.lists.iter().enumerate().find(|(_, l)| l.take && !l.put).map(|(i, l)| (i, l.songs.iter().position(|s| !s.done).map(|k| (k, l.songs[k].clone()))));
                next
            };
            let Some((i, song)) = next else { break };
            let Some((k, w)) = song else {
                if !put(i, &on) { std::thread::sleep(Duration::from_secs(20)); }
                continue;
            };
            match look_up(&w) {
                Ok(got) => {
                    refused = 0;
                    {
                        let mut h = held();
                        // (after a stop another list may stand there)
                        if !on() { return; }
                        let Some(j) = h.as_mut() else { return };
                        j.waiting = false;
                        if let Some(s) = j.lists.get_mut(i).and_then(|l| l.songs.get_mut(k)) { (s.done, s.got) = (true, got); }
                    }
                    since += 1;
                    if since >= 20 { since = 0; write_down(); }
                    std::thread::sleep(Duration::from_millis(250));
                }
                Err(_) => {
                    // no connection, or YouTube had enough: later again, each time a little later
                    if let Some(j) = held().as_mut() { j.waiting = true; }
                    refused += 1;
                    let wait = 15u64 << refused.min(6).saturating_sub(1);
                    for _ in 0..wait { if !on() { return; } std::thread::sleep(Duration::from_secs(1)); }
                }
            }
        }
        if !on() { return; }
        if let Some(j) = held().as_mut() { (j.going, j.waiting) = (false, false); }
        write_down();
        engine::changed();
        let _ = slint::invoke_from_event_loop(|| crate::with(|u| u.brought()));
    });
}

fn look_up(w: &Wanted) -> Result<Value, engine::EngineError> {
    let v = engine::call_raw("musicSame", json!({ "title": w.title, "artist": w.artist, "len": w.len }))?;
    let mut got = v["song"].clone();
    // (a video doesn't say the album; the other app did)
    if got.is_object() && got["album"].as_str() == Some("") && !w.album.is_empty() { got["album"] = w.album.clone().into(); }
    Ok(got)
}

/// A list that is through goes into the library. False: that didn't work, later again.
fn put(i: usize, on: &impl Fn() -> bool) -> bool {
    let Some(l) = held().as_ref().and_then(|j| j.lists.get(i).cloned()) else { return true };
    let mut had = HashSet::new();
    let songs: Vec<Value> = l.songs.iter().map(|s| &s.got).filter(|g| g.is_object() && had.insert(s_id(g))).cloned().collect();
    let r = if songs.is_empty() { Ok(Value::Null) }
        else if l.liked { engine::call_raw("likeSongs", json!({ "songs": songs })) }
        else { engine::call_raw("newMusicList", json!({ "title": if l.title.is_empty() { trs("Imported playlist") } else { l.title.clone() }, "songs": songs })) };
    match r {
        Ok(id) => {
            let mut h = held();
            if !on() { return true; }
            if let Some(l) = h.as_mut().and_then(|j| j.lists.get_mut(i)) { (l.put, l.id) = (true, id.as_str().unwrap_or("").to_owned()); }
            drop(h);
            write_down();
            true
        }
        Err(e) => { crate::bridge::note(&format!("bring: {e}")); false }
    }
}

fn s_id(v: &Value) -> String { s(&v["id"]).to_owned() }

/// One that was being brought over when the program was closed goes on.
pub fn go_on() {
    let Ok(b) = std::fs::read(file()) else { return };
    let Ok(j) = serde_json::from_slice::<Job>(&b) else { let _ = std::fs::remove_file(file()); return };
    let going = j.going;
    { let mut h = held(); if h.is_some() { return; } *h = Some(j); }
    if going { begin(); }
}

/// A playlist as a table that other apps and converters read.
pub fn to_table(songs: &[Song]) -> String {
    let cell = |t: &str| if t.contains([',', '"', '\n']) { format!("\"{}\"", t.replace('"', "\"\"")) } else { t.to_owned() };
    let mut out = String::from("\u{feff}Track name,Artist name,Album,Duration (ms),Link\r\n");
    for x in songs {
        out += &[cell(&x.title), cell(x.artist.strip_suffix(" - Topic").unwrap_or(&x.artist)), cell(&x.album), (x.length_sec * 1000).to_string(), format!("https://music.youtube.com/watch?v={}", x.id)].join(",");
        out += "\r\n";
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    fn said(l: &List) -> Vec<(&str, &str, &str, i64)> { l.songs.iter().map(|s| (s.title.as_str(), s.artist.as_str(), s.album.as_str(), s.len)).collect() }

    #[test]
    fn files_of_other_apps() {
        let f = from_file("Mine", "Track URI,Track Name,Artist Name(s),Album Name,Track Duration (ms)\nspotify:track:1,\"Hi, \"\"you\"\"\",\"A,B\",Al,217000\n");
        assert_eq!((f[0].title.as_str(), said(&f[0])), ("Mine", vec![("Hi, \"you\"", "A,B", "Al", 217)]));
        let f = from_file("x", "Track name;Artist name;Album;Playlist name\nOne;A;;P\nTwo;B;;Q\nOne;A;;P");
        assert_eq!(f.iter().map(|l| (l.title.as_str(), l.songs.len())).collect::<Vec<_>>(), [("P", 1), ("Q", 1)]);
        let f = from_file("x", "Name\tArtist\tAlbum\tTime\r\nOne\tA\tAl\t217\r\n");
        assert_eq!(said(&f[0]), [("One", "A", "Al", 217)]);
        assert_eq!(said(&from_file("x", "#EXTM3U\n#EXTINF:217,A - One\nhttps://x/1.mp3")[0]), [("One", "A", "", 217)]);
        assert_eq!(said(&from_file("x", "1. A - One\nB – Two")[0]), [("One", "A", "", 0), ("Two", "B", "", 0)]);
        assert!(from_file("x", "Dear all,\nthis is a letter.\nBye").is_empty() && from_file("x", "{}").is_empty());
    }

    #[test]
    fn what_spotify_sends() {
        let f = from_file("x", r#"{"playlists":[{"name":"P","items":[{"track":{"trackName":"One","artistName":"A","albumName":"Al"}},{"track":null,"episode":{}}]}]}"#);
        assert_eq!((f[0].title.as_str(), said(&f[0])), ("P", vec![("One", "A", "Al", 0)]));
        let f = from_file("x", r#"{"tracks":[{"artist":"A","album":"Al","track":"One","uri":"u"}],"albums":[]}"#);
        assert!(f[0].liked && f[0].songs.len() == 1);
        let f = from_file("x", r#"[{"trackName":"One","artistName":"A","msPlayed":40000},{"trackName":"Two","artistName":"A","msPlayed":90000},{"trackName":"Two","artistName":"A","msPlayed":90000},{"trackName":"No","artistName":"A","msPlayed":900}]"#);
        assert_eq!(said(&f[0]).iter().map(|x| x.0).collect::<Vec<_>>(), ["Two", "One"]);
    }

    #[test]
    fn links() {
        for (t, l) in [
            ("https://music.youtube.com/watch?v=dQw4w9WgXcQ&list=RDAMVM", Link::Song("dQw4w9WgXcQ".into())), ("https://youtu.be/dQw4w9WgXcQ?si=x", Link::Song("dQw4w9WgXcQ".into())),
            ("https://music.youtube.com/playlist?list=PL1&si=x", Link::List("PL1".into())), ("https://music.youtube.com/playlist?list=OLAK5uy_1", Link::Album("OLAK5uy_1".into())),
            ("music.youtube.com/channel/UC1", Link::Artist("UC1".into())), ("spotify:playlist:37i9", Link::Elsewhere("https://open.spotify.com/playlist/37i9".into())),
            ("https://open.spotify.com/intl-ko/album/4aaw?si=x", Link::Elsewhere("https://open.spotify.com/intl-ko/album/4aaw?si=x".into())),
        ] { assert_eq!(link(t), Some(l), "{t}"); }
        for t in ["AC/DC", "iu blueming", "https://example.com/a", "music.youtube.com", ""] { assert_eq!(link(t), None, "{t}"); }
    }

    #[test]
    fn pages_of_other_apps() {
        let page = r#"<script id="__NEXT_DATA__" type="application/json">{"props":{"pageProps":{"state":{"data":{"entity":{"name":"Hits","trackList":[{"title":"One","subtitle":"A, B","duration":225834,"entityType":"track"}]}}}}}}</script>"#;
        let l = spotify_page(page).unwrap();
        assert_eq!((l.title.as_str(), l.cut, said(&l)), ("Hits", false, vec![("One", "A, B", "", 225)]));
        let page = r#"<meta property="og:title" content="Hits &amp; More on Apple Music"><script type="application/json" id="serialized-server-data">{"data":[{"data":{"sections":[{"items":[{"id":"header"}]},{"items":[{"id":"track-lockup - 1","title":"One","artistName":"A","duration":241562,"tertiaryLinks":[{"title":"Al"}]}]}]}}]}</script>"#;
        let l = apple_page(page).unwrap();
        assert_eq!((l.title.as_str(), said(&l)), ("Hits & More", vec![("One", "A", "Al", 241)]));
        let l = deezer("playlist", "1", |u| Some(if u.ends_with("/1") { r#"{"title":"Top"}"# } else if u.contains("index=0&") { r#"{"data":[{"title":"One","duration":200,"artist":{"name":"A"},"album":{"title":"Al"}}],"next":"u"}"# } else { r#"{"data":[]}"# }.into())).unwrap();
        assert_eq!((l.title.as_str(), said(&l)), ("Top", vec![("One", "A", "Al", 200)]));
    }

    #[test]
    fn a_table_is_read_again() {
        let songs = [Song { id: "dQw4w9WgXcQ".into(), title: "Hi, you".into(), artist: "A - Topic".into(), album: "Al".into(), length_sec: 217, ..Default::default() }];
        assert_eq!(said(&from_file("x", &to_table(&songs))[0]), [("Hi, you", "A", "Al", 217)]);
    }
}
