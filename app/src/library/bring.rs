//! What other apps give out, taken in: this app's and the server's own backup, Invidious, NewPipe, FreeTube (profiles,
//! playlists, history), Google Takeout (subscriptions, history as JSON or as a page, playlists), any OPML, and a plain
//! list of video links.
use std::collections::{HashMap, HashSet};
use std::sync::LazyLock;

use regex::Regex;
use serde_json::{Value, json};

use super::{HISTORY, LONG, State, groups, hide, is_playlist, list_of, map_of, meta, new_playlist, text, whole, yes};
use crate::youtube::tree::{is_channel, is_video, list, str};
use crate::youtube::unescape;
use crate::youtube::words::{now, when};

/// Longer than this isn't read.
pub const MOST: usize = 40_000_000;

/// What a file had in it.
#[derive(Debug, Default)]
pub struct Found {
    /// empty: nothing this knows
    pub format: &'static str,
    pub subs: State,
    pub hist: Vec<Value>,
    /// {title, items}, from a backup also {id, music}
    pub playlists: Vec<Value>,
    pub wl: Vec<Value>,
    pub likes: Vec<Value>,
    pub dislikes: Vec<Value>,
    pub pos: State,
    /// a backup's recommendations
    pub shorts: Value,
    pub groups: Vec<Value>,
    pub hidden: Vec<Value>,
}

fn pattern(p: &str) -> Regex { Regex::new(p).expect("a pattern") }

static CHANNEL: LazyLock<Regex> = LazyLock::new(|| pattern("UC[A-Za-z0-9_-]{22}"));

fn channel_in(s: &str) -> &str { CHANNEL.find(s).map_or("", |m| m.as_str()) }

/// A comma-separated file's rows, with "quoted, ""cells""".
fn rows(text: &str) -> Vec<Vec<String>> {
    let (mut out, mut row, mut cell, mut quoted) = (Vec::new(), Vec::new(), String::new(), false);
    let mut it = text.chars().peekable();
    while let Some(c) = it.next() {
        match c {
            '"' if quoted && it.peek() == Some(&'"') => { it.next(); cell.push('"'); }
            '"' if quoted => quoted = false,
            '"' if cell.is_empty() => quoted = true,
            ',' if !quoted => row.push(std::mem::take(&mut cell)),
            '\r' | '\n' if !quoted => {
                if c == '\r' && it.peek() == Some(&'\n') { it.next(); }
                if !row.is_empty() || !cell.is_empty() { row.push(std::mem::take(&mut cell)); out.push(std::mem::take(&mut row)); }
            }
            c => cell.push(c),
        }
    }
    if !row.is_empty() || !cell.is_empty() { row.push(cell); out.push(row); }
    out
}

/// A list's name in a file's: "Watch later-videos.csv" and its like in other languages.
const ENDS: [&str; 11] = ["-videos", "-video", "-동영상", "-vidéos", "-vídeos", "-videó", "-動画", "-视频", "-影片", "-видео", "-filmy"];
const STARTS: [&str; 1] = ["فيديوهات "];
const LIKED: [&str; 6] = ["liked videos", "좋아요 표시한 동영상", "vidéos j'aime", "videos que me gustan", "mag ich-videos", "高く評価した動画"];
const LATER: [&str; 6] = ["watch later", "나중에 볼 동영상", "à regarder plus tard", "ver más tarde", "später ansehen", "後で見る"];

/// A file's name without its folder and its ending.
fn stem(name: &str) -> &str {
    let file = name.rsplit(['/', '\\']).next().unwrap_or("");
    file.rsplit_once('.').map_or(file, |f| f.0)
}

/// `s` without `end`, whichever way either is written.
fn cut_end<'a>(s: &'a str, end: &str) -> Option<&'a str> {
    let n = end.chars().count();
    let at = s.char_indices().rev().nth(n.checked_sub(1)?)?.0;
    (s[at..].to_lowercase() == end.to_lowercase()).then(|| &s[..at])
}

fn list_name(name: &str) -> &str {
    let base = stem(name);
    ENDS.iter().find_map(|e| cut_end(base, e).or_else(|| cut_end(base, &format!(" - {}", &e[1..]))))
        .or_else(|| STARTS.iter().find_map(|s| base.strip_prefix(s)).filter(|r| !r.trim().is_empty())).unwrap_or(base).trim()
}

fn first(s: &str, n: usize) -> String { s.chars().take(n).collect() }

/// FreeTube's times are thousandths of a second.
fn seconds(v: &Value) -> i64 { let t = whole(v); if t > 100_000_000_000 { t / 1000 } else { t } }

/// A video in FreeTube's playlists and history.
fn freetube(v: &Value, at: &Value) -> Option<Value> {
    let channel = Some(str(&v["authorId"])).filter(|c| is_channel(c)).unwrap_or("");
    let mut m = meta(&json!({
        "id": v["videoId"], "title": v["title"], "author": v["author"], "authorId": channel, "len": v["lengthSeconds"], "published": seconds(&v["published"]), "views": v["viewCount"],
    }))?;
    m["at"] = seconds(at).into();
    Some(m)
}

/// Takeout's watch-history.html: a cell for each video, the newest first. Its dates are in the account's language, so only
/// the order is kept.
fn history_page(text: &str) -> Vec<Value> {
    static VIDEO: LazyLock<Regex> = LazyLock::new(|| pattern(r#"(?s)href="https://(?:www|music)\.youtube\.com/watch\?v=([A-Za-z0-9_-]{11})[^"]*">(.*?)</a>"#));
    static BY: LazyLock<Regex> = LazyLock::new(|| pattern(r#"(?s)href="https://www\.youtube\.com/channel/(UC[A-Za-z0-9_-]{22})">(.*?)</a>"#));
    const OPEN: &str = "<div class=\"content-cell";
    let (mut out, mut rest, at) = (Vec::new(), text, now());
    while out.len() < HISTORY {
        let Some(i) = rest.find(OPEN) else { break };
        rest = &rest[i + OPEN.len()..];
        let Some(j) = rest.find("\">") else { break };
        let Some(k) = rest[j..].find("</div>").map(|k| j + k) else { break };
        let (head, cell) = (&rest[..j], &rest[j + 2..k.max(j + 2)]);
        rest = &rest[k + 6..];
        if !head.ends_with("body-1") || head.contains('"') || cell.len() > 20_000 { continue; }
        let Some(v) = VIDEO.captures(cell) else { continue };
        let by = BY.captures(cell);
        let said = |m: &str| unescape(m).trim().to_owned();
        let m = meta(&json!({ "id": v[1], "title": said(&v[2]), "author": by.as_ref().map_or_else(String::new, |b| said(&b[2])), "authorId": by.as_ref().map_or("", |b| b.get(1).map_or("", |m| m.as_str())) }));
        if let Some(mut m) = m {
            m["at"] = (at - out.len() as i64).into();
            out.push(m);
        }
    }
    out
}

/// One of Takeout's playlists: a video and when it was added in each row. Its name is in older files' Title column, else
/// the file's own.
fn takeout_playlist(text: &str, name: &str) -> Option<(String, Vec<Value>)> {
    static DAY: LazyLock<Regex> = LazyLock::new(|| pattern(r"^[0-9]{4}-[0-9]{2}-[0-9]{2}"));
    let rows = rows(text);
    let items: Vec<Value> = rows.iter().filter(|r| r.len() > 1 && is_video(r[0].trim()) && DAY.is_match(r[1].trim())).filter_map(|r| {
        let mut m = meta(&json!({ "id": r[0].trim() }))?;
        m["at"] = when(&r[1].trim().replace(" UTC", "Z")).unwrap_or(0).into();
        Some(m)
    }).collect();
    if items.is_empty() { return None; }
    let column = rows[0].iter().position(|c| c.trim().eq_ignore_ascii_case("title"));
    let title = column.and_then(|c| rows.get(1)?.get(c)).map_or("", |t| t.trim());
    Some((first(if title.is_empty() { list_name(name) } else { title }, 150), items))
}

/// A list of video links, one to a line, as people copy them: its videos, each once. None when any line is something
/// else (yt-dlp's comment lines aside).
fn links(text: &str) -> Option<Vec<Value>> {
    static LINK: LazyLock<Regex> = LazyLock::new(|| pattern(concat!(
        r"^(?:https?://)?(?:(?:(?:www|m|music)\.)?youtube\.com/watch\?(?:[^&#\s]*&)*v=([A-Za-z0-9_-]{11})(?:[&#]\S*)?",
        r"|youtu\.be/([A-Za-z0-9_-]{11})(?:[?#]\S*)?|(?:(?:www|m|music)\.)?youtube\.com/(?:shorts|live|embed)/([A-Za-z0-9_-]{11})(?:[?#]\S*)?)$")));
    let (mut out, mut seen) = (Vec::new(), HashSet::new());
    for line in text.split(['\r', '\n']).map(str::trim).filter(|l| !l.is_empty() && !l.starts_with(['#', ';', ']'])) {
        let c = LINK.captures(line)?;
        let id = c.iter().skip(1).flatten().next()?.as_str();
        if id == "videoseries" { return None; }                 // embed/videoseries is a playlist's
        if out.len() < LONG && seen.insert(id) { out.extend(meta(&json!({ "id": id }))); }
    }
    (!out.is_empty()).then_some(out)
}

/// A list without dates goes where its file's name says: liked videos, Watch later, or a playlist of that name.
fn put_list(name: &str, items: Vec<Value>, out: &mut Found) {
    static LIKE: LazyLock<Regex> = LazyLock::new(|| pattern(r"\blike[sd]?\b"));
    let words = |s: &str| s.to_lowercase().replace(['-', '_'], " ");
    let (base, has) = (stem(name), |names: &[&str], w: &str| names.iter().any(|n| w.contains(&words(n))));
    let w = words(base);
    if has(&LIKED, &w) || LIKE.is_match(&w) { out.likes = items; } else if has(&LATER, &w) { out.wl = items; } else {
        let title = ENDS.iter().find_map(|e| cut_end(base, e)).unwrap_or(base).trim();
        out.playlists.push(json!({ "title": first(if title.is_empty() { "Imported" } else { title }, 150), "items": items }));
    }
}

impl Found {
    fn sub(&mut self, id: &str, name: &Value, thumb: &Value) {
        if !is_channel(id) || self.subs.contains_key(id) { return; }
        let name = text(name, 200);
        self.subs.insert(id.to_owned(), json!({ "name": if name.is_empty() { id.to_owned() } else { name }, "thumb": text(thumb, 500) }));
    }

    pub fn empty(&self) -> bool {
        self.format.is_empty() || (self.subs.is_empty() && [&self.hist, &self.playlists, &self.wl, &self.likes, &self.hidden].iter().all(|l| l.is_empty()))
    }

    /// For the page, when it only looks.
    pub fn said(self) -> Value {
        json!({
            "format": self.format, "subs": self.subs, "hist": self.hist, "playlists": self.playlists, "wl": self.wl, "likes": self.likes, "dislikes": self.dislikes,
            "pos": self.pos, "shorts": self.shorts, "groups": self.groups, "hidden": self.hidden, "dry": true,
        })
    }

    /// FreeTube's files: a profile, a playlist or a watched video to each line.
    fn freetube(&mut self, rows: &[Value]) -> bool {
        for r in rows.iter().filter(|r| r.is_object() && !yes(&r["$deleted"])) {
            for s in list(&r["subscriptions"]) { self.sub(str(&s["id"]), &s["name"], &s["thumbnail"]); }
            if let Some(name) = r["playlistName"].as_str() {
                let items: Vec<Value> = list(&r["videos"]).iter().filter_map(|v| freetube(v, &v["timeAdded"])).collect();
                self.playlists.push(json!({ "title": first(name, 150), "items": items }));
            } else if r.get("timeWatched").is_some() {
                self.hist.extend(freetube(r, &r["timeWatched"]));
            }
        }
        if self.subs.is_empty() && self.playlists.is_empty() && self.hist.is_empty() { return false; }
        self.format = "freetube";
        let mut seen = HashSet::new();
        self.hist.sort_by_key(|h| -whole(&h["at"]));
        self.hist.retain(|h| seen.insert(str(&h["id"]).to_owned()));
        self.hist.truncate(HISTORY);
        true
    }

    fn backup(&mut self, d: &Value) {
        self.format = "tubehaus";
        let any = |v: &Value| if v.is_string() { meta(&json!({ "id": v })) } else { meta(v) };
        let videos = |v: &Value| list(v).iter().filter_map(any).collect::<Vec<_>>();
        for (id, s) in d["subs"].as_object().into_iter().flatten() { self.sub(id, &s["name"], &s["thumb"]); }
        self.hist = list(&d["hist"]).iter().filter_map(|x| { let mut h = any(x)?; if whole(&x["at"]) > 0 { h["at"] = whole(&x["at"]).into(); } Some(h) }).collect();
        (self.wl, self.likes) = (videos(&d["wl"]), videos(&d["likes"]));
        self.dislikes = list(&d["dislikes"]).iter().filter(|x| is_video(str(x))).cloned().collect();
        self.hidden = hide(&[], &list(&d["hidden"]).iter().filter_map(Value::as_str).filter(|x| is_video(x)).collect::<Vec<_>>(), true);
        self.playlists = d["playlists"].as_object().into_iter().flatten().map(|(id, p)| {
            json!({ "id": id, "title": text(&p["title"], 150), "music": p["music"] == true, "items": videos(&p["items"]) })
        }).collect();
        self.pos = d["pos"].as_object().into_iter().flatten().filter(|(k, v)| is_video(k) && list(v).len() == 3 && list(v).iter().all(Value::is_number)).map(|(k, v)| (k.clone(), v.clone())).collect();
        if d["shorts"].is_object() { self.shorts = d["shorts"].clone(); }
        self.groups = groups(&d["groups"]);
    }

    /// {"subscriptions": […]}: NewPipe's, an old FreeTube's or Invidious'.
    fn subscriptions(&mut self, d: &Value) {
        let subs = list(&d["subscriptions"]);
        if subs.first().is_some_and(|s| s.get("url").is_some()) {
            self.format = "newpipe";
            for s in subs.iter().filter(|s| whole(&s["service_id"]) == 0) { self.sub(channel_in(str(&s["url"])), &s["name"], &Value::Null); }
        } else if subs.first().is_some_and(Value::is_object) {
            self.format = "freetube";
            for s in subs { self.sub(str(&s["id"]), &s["name"], &s["thumbnail"]); }
        } else {
            self.format = "invidious";
            for s in subs { self.sub(str(s), &Value::Null, &Value::Null); }
        }
        let at = now();
        let ids = |v: &Value| list(v).iter().filter_map(|x| meta(&json!({ "id": x }))).collect::<Vec<_>>();
        self.hist = ids(&d["watch_history"]).into_iter().take(HISTORY).enumerate().map(|(i, mut h)| { h["at"] = (at - i as i64).into(); h }).collect();
        for p in list(&d["playlists"]).iter().filter(|p| p.is_object()) {
            let title = text(&p["title"], 150);
            self.playlists.push(json!({ "title": if title.is_empty() { "Imported".to_owned() } else { title }, "items": ids(&p["videos"]) }));
        }
    }

    /// Takeout's watch-history.json.
    fn history(&mut self, all: &[Value]) {
        static VIDEO: LazyLock<Regex> = LazyLock::new(|| pattern("[?&]v=([A-Za-z0-9_-]{11})"));
        self.format = "takeout-history";
        self.hist = all.iter().take(HISTORY).filter_map(|x| {
            let id = VIDEO.captures(str(&x["titleUrl"]))?;
            let (title, by) = (str(&x["title"]), &x["subtitles"][0]);
            let title = ["Watched ", "Hai guardato "].iter().find_map(|w| title.strip_prefix(w)).unwrap_or(title);
            let mut h = meta(&json!({ "id": id[1], "title": title, "author": by["name"], "authorId": channel_in(str(&by["url"])) }))?;
            h["at"] = when(str(&x["time"])).unwrap_or(0).into();
            Some(h)
        }).collect();
    }

    /// Reads a file. `name`: its own name, which only names a list of videos.
    pub fn read(text: &str, name: &str) -> Self {
        let text = text.trim_start_matches('\u{feff}').trim();
        let mut out = Self::default();
        match serde_json::from_str::<Value>(text) {
            Ok(d) => {
                let rows = match &d {
                    Value::Object(o) if o.contains_key("playlistName") || o.contains_key("timeWatched") => std::slice::from_ref(&d),
                    Value::Array(a) if a.first().is_some_and(|x| x.get("playlistName").is_some()) => a.as_slice(),
                    _ => &[],
                };
                if out.freetube(rows) { return out; }
                match &d {
                    _ if d["format"] == "tubehaus-backup" => out.backup(&d),
                    _ if d["subscriptions"].is_array() => out.subscriptions(&d),
                    Value::Array(a) if a.first().is_some_and(|x| x.get("titleUrl").is_some() || x.get("header").is_some()) => out.history(a),
                    Value::Array(a) if a.first().is_some_and(Value::is_object) => {
                        out.format = "invidious-subscriptions";
                        for s in a {
                            let or = |a: &'static str, b: &'static str| if yes(&s[a]) { &s[a] } else { &s[b] };
                            out.sub(str(or("authorId", "id")), or("author", "name"), &Value::Null);
                        }
                    }
                    _ => {}
                }
                out
            }
            Err(_) => { out.not_json(text, name); out }
        }
    }

    fn not_json(&mut self, text: &str, name: &str) {
        if text.starts_with('{') {
            let rows: Vec<Value> = text.lines().filter_map(|l| serde_json::from_str(l).ok()).collect();
            if self.freetube(&rows) { return; }
        }
        // before the others: they never are only links, and an address may hold what looks like a channel's id
        if let Some(items) = links(text) {
            self.format = "video-list";
            return put_list(name, items, self);
        }
        if text.contains("content-cell") && text.contains("youtube.com/watch?v=") {
            self.hist = history_page(text);
            if !self.hist.is_empty() { self.format = "takeout-history"; return; }
        }
        let opml = first(text, 500).to_lowercase().contains("<opml") || text.contains("<outline");
        if opml {
            static TAG: LazyLock<Regex> = LazyLock::new(|| pattern(r"<outline\b[^>]*>"));
            static NAME: LazyLock<Regex> = LazyLock::new(|| pattern(r#"\b(?:title|text)=(?:"([^"]*)"|'([^']*)')"#));
            self.format = "opml";
            for tag in TAG.find_iter(text) {
                let said = NAME.captures(tag.as_str()).and_then(|c| c.get(1).or_else(|| c.get(2))).map_or_else(String::new, |m| unescape(m.as_str()));
                self.sub(channel_in(tag.as_str()), &said.into(), &Value::Null);
            }
            return;
        }
        if let Some((title, items)) = takeout_playlist(text, name) {
            self.format = "takeout-playlist";
            let low = title.to_lowercase();
            if LIKED.contains(&low.as_str()) { self.likes = items; } else if LATER.contains(&low.as_str()) { self.wl = items; } else {
                self.playlists.push(json!({ "title": title, "items": items }));
            }
            return;
        }
        if CHANNEL.is_match(text) {
            self.format = "csv";
            for r in rows(text) {
                let id = r.iter().map(|c| c.trim()).find(|c| is_channel(c)).map_or_else(|| channel_in(&r.join(",")).to_owned(), str::to_owned);
                let name = r.get(2).map(|n| n.trim()).filter(|n| !is_channel(n)).unwrap_or("");
                self.sub(&id, &name.into(), &Value::Null);
            }
        }
    }
}

/// Adds what isn't in `have` yet, up to `most`. How many it was.
fn add(have: &mut Vec<Value>, new: Vec<Value>, most: usize) -> usize {
    let mut ids: HashSet<String> = have.iter().map(|x| str(&x["id"]).to_owned()).collect();
    let before = have.len();
    have.extend(new.into_iter().filter(|x| ids.insert(str(&x["id"]).to_owned())));
    have.truncate(most.max(before));
    have.len() - before
}

/// Into the library: what is there stays, what is new is added. What was new, and the videos without a title.
pub fn join(d: &mut State, f: Found) -> (Value, Vec<String>) {
    let at = now();
    let mut n = json!({ "format": f.format, "subs": 0, "hist": 0, "playlists": 0, "wl": 0, "likes": 0, "hidden": 0, "videos": 0 });
    let mut seen = HashSet::new();
    let every = f.hist.iter().chain(&f.wl).chain(&f.likes).chain(f.playlists.iter().flat_map(|p| list(&p["items"])));
    let bare: Vec<String> = every.filter(|x| str(&x["title"]).is_empty()).map(|x| str(&x["id"]).to_owned()).filter(|x| seen.insert(x.clone())).collect();
    n["videos"] = bare.len().into();

    let (subs, mut new) = (map_of(d, "subs"), 0);
    for (id, mut s) in f.subs {
        if subs.contains_key(&id) { continue; }
        s["at"] = at.into();
        subs.insert(id, s);
        new += 1;
    }
    n["subs"] = new.into();

    let hist = list_of(d, "hist");
    let have: HashSet<String> = hist.iter().map(|h| str(&h["id"]).to_owned()).collect();
    let mut latest: HashMap<String, Value> = HashMap::new();
    for mut h in f.hist {
        let id = str(&h["id"]).to_owned();
        if have.contains(&id) { continue; }
        if whole(&h["at"]) == 0 { h["at"] = at.into(); }
        if latest.get(&id).is_none_or(|p| whole(&p["at"]) < whole(&h["at"])) { latest.insert(id, h); }
    }
    n["hist"] = latest.len().into();
    if !latest.is_empty() {
        hist.extend(latest.into_values());
        hist.sort_by_key(|h| -whole(&h["at"]));
        hist.truncate(HISTORY);
    }
    n["wl"] = add(list_of(d, "wl"), f.wl, LONG).into();
    n["likes"] = add(list_of(d, "likes"), f.likes, LONG).into();
    let not = list_of(d, "dislikes");
    for x in f.dislikes { if !not.contains(&x) { not.push(x); } }

    // both hidden lists: the library's own count as the newest, so when they are too many the file's oldest are left out
    let mine: HashSet<String> = list_of(d, "hidden").iter().map(|x| str(x).to_owned()).collect();
    let theirs: Vec<Value> = f.hidden.into_iter().filter(|x| !mine.contains(str(x))).collect();
    let own: Vec<&str> = list(&d["hidden"]).iter().filter_map(Value::as_str).collect();
    let all = hide(&theirs, &own, true);
    n["hidden"] = all.iter().filter(|x| !mine.contains(str(x))).count().into();
    d.insert("hidden".into(), all.into());

    let pos = map_of(d, "pos");
    for (id, p) in f.pos {
        if pos.get(&id).is_none_or(|had| whole(&had[2]) < whole(&p[2])) { pos.insert(id, p); }
    }
    super::trim_places(d);

    let all = list_of(d, "groups");
    for g in f.groups {
        match all.iter_mut().find(|h| h["name"] == g["name"]) {
            Some(h) => h["channels"] = list(&h["channels"]).iter().chain(list(&g["channels"])).cloned().collect(),
            None => all.push(g),
        }
    }
    let all = groups(&d["groups"]);
    d.insert("groups".into(), all.into());

    let (new, merged) = playlists(map_of(d, "playlists"), f.playlists, at);
    n["playlists"] = new.into();
    if merged > 0 { n["merged"] = merged.into(); }
    (n, bare)
}

/// A playlist that is here already, by its id or its name, gets the videos it didn't have; any other is a new one.
fn playlists(have: &mut State, new: Vec<Value>, at: i64) -> (usize, usize) {
    let (mut made, mut merged) = (0, 0);
    let mut by_title: HashMap<String, String> = HashMap::new();
    let title_of = |p: &Value| match str(&p["title"]) { "" => "Imported".to_owned(), t => t.to_owned() };
    for (id, p) in have.iter() { by_title.entry(title_of(p)).or_insert_with(|| id.clone()); }
    for p in new {
        let mut items = Vec::new();
        add(&mut items, list(&p["items"]).to_vec(), LONG);
        if items.is_empty() { continue; }
        let (title, id, music) = (title_of(&p), str(&p["id"]), yes(&p["music"]));
        let into = if have.contains_key(id) { Some(id.to_owned()) } else { by_title.get(&title).cloned() };
        if let Some(h) = into.and_then(|i| have.get_mut(&i)).and_then(Value::as_object_mut) {
            if music { h.insert("music".into(), true.into()); }
            let n = add(list_of(h, "items"), items, LONG);
            if n > 0 { h.insert("updated".into(), at.into()); }
            merged += n;
            continue;
        }
        let id = if is_playlist(id) { id.to_owned() } else { new_playlist() };
        let mut p = json!({ "title": title, "items": items, "updated": at });
        if music { p["music"] = true.into(); }
        have.insert(id.clone(), p);
        by_title.entry(title).or_insert(id);
        made += 1;
    }
    (made, merged)
}

#[cfg(test)]
mod tests {
    use super::*;

    const A: &str = "aaaaaaaaaaa";
    const B: &str = "bbbbbbbbbbb";
    const C: &str = "UCabcdefghijklmnopqrstuv";

    fn ids(l: &[Value]) -> Vec<&str> { l.iter().map(|x| str(&x["id"])).collect() }

    #[test]
    fn a_comma_separated_file() {
        assert_eq!(rows("a,\"b, \"\"c\"\"\"\r\n\n,d"), [vec!["a", "b, \"c\""], vec!["", "d"]]);
    }

    #[test]
    fn subscriptions_of_every_kind() {
        for (t, format) in [
            (format!(r#"{{"subscriptions":["{C}"],"watch_history":["{A}"]}}"#), "invidious"),
            (format!(r#"{{"subscriptions":[{{"service_id":0,"url":"https://www.youtube.com/channel/{C}","name":"N"}}]}}"#), "newpipe"),
            (format!("{{\"_id\":\"allChannels\",\"subscriptions\":[{{\"id\":\"{C}\",\"name\":\"N\"}}]}}\n{{\"$deleted\":true}}"), "freetube"),
            (format!(r#"[{{"authorId":"{C}","author":"N"}}]"#), "invidious-subscriptions"),
            (format!(r#"<opml><body><outline text="N &amp; M" xmlUrl="https://www.youtube.com/feeds/videos.xml?channel_id={C}"/></body></opml>"#), "opml"),
            (format!("Channel Id,Channel Url,Channel Title\n{C},http://www.youtube.com/channel/{C},N"), "csv"),
        ] {
            let f = Found::read(&t, "x");
            assert_eq!((f.format, f.subs.keys().map(String::as_str).collect::<Vec<_>>()), (format, vec![C]), "{t}");
        }
        assert!(Found::read("nothing here", "x.txt").empty() && Found::read("[]", "").empty());
    }

    #[test]
    fn histories() {
        let f = Found::read(&format!(r#"[{{"header":"YouTube","title":"Watched One","titleUrl":"https://www.youtube.com/watch?v={A}","subtitles":[{{"name":"N","url":"https://www.youtube.com/channel/{C}"}}],"time":"2026-12-01T00:00:00.123Z"}}]"#), "");
        assert_eq!((f.format, str(&f.hist[0]["title"]), str(&f.hist[0]["authorId"]), whole(&f.hist[0]["at"])), ("takeout-history", "One", C, when("2026-12-01").unwrap()));
        let page = format!("<div class=\"content-cell mdl-cell mdl-typography--body-1\">Watched <a href=\"https://www.youtube.com/watch?v={A}\">T &amp; J</a><br><a href=\"https://www.youtube.com/channel/{C}\">N</a></div><div class=\"content-cell right\"></div>");
        let f = Found::read(&page, "watch-history.html");
        assert_eq!((str(&f.hist[0]["title"]), str(&f.hist[0]["author"])), ("T & J", "N"));
        let f = Found::read(&format!("{{\"videoId\":\"{A}\",\"timeWatched\":1700000000000}}\n{{\"videoId\":\"{B}\",\"timeWatched\":1800000000000}}\n"), "");
        assert_eq!((ids(&f.hist), whole(&f.hist[1]["at"])), (vec![B, A], 1_700_000_000));
    }

    #[test]
    fn lists_go_where_their_name_says() {
        let csv = format!("Video ID,Playlist Video Creation Timestamp\n{A},2026-12-01T10:00:00+00:00\n");
        assert_eq!(ids(&Found::read(&csv, "Watch later-videos.csv").wl), [A]);
        assert_eq!(ids(&Found::read(&csv, "x/Liked videos.csv").likes), [A]);
        assert_eq!(Found::read(&csv, "Mix - videos.csv").playlists[0]["title"], "Mix");
        let text = format!("# mine\nhttps://youtu.be/{A}?t=5\r\nyoutube.com/watch?list=x&v={B}\nhttps://www.youtube.com/shorts/{A}");
        let f = Found::read(&text, "trip.txt");
        assert_eq!((f.format, str(&f.playlists[0]["title"]), ids(list(&f.playlists[0]["items"]))), ("video-list", "trip", vec![A, B]));
        assert_eq!(ids(&Found::read(&text, "my_likes.txt").likes), [A, B]);
        assert!(links("https://www.youtube.com/embed/videoseries?list=x").is_none() && links("https://example.com/").is_none());
    }

    #[test]
    fn joined_to_what_is_there() {
        let mut d = super::super::complete(json!({
            "hist": [{ "id": A, "at": 5 }], "wl": [{ "id": A }], "hidden": [A], "playlists": { "HP0000000000000001": { "title": "P", "items": [{ "id": A }] } },
        }));
        let backup = json!({
            "format": "tubehaus-backup", "subs": { C: { "name": "N" } }, "hist": [{ "id": A, "at": 9 }, { "id": B, "at": 7, "title": "Two" }], "wl": [{ "id": B }, { "id": A }],
            "hidden": [B, A], "pos": { A: [1, 2, 3] }, "groups": [{ "name": "g", "channels": [C] }],
            "playlists": { "HP0000000000000002": { "title": "P", "items": [{ "id": B }, { "id": B }] }, "HP0000000000000003": { "title": "Q", "items": [{ "id": A }], "music": true } },
        });
        let (n, bare) = join(&mut d, Found::read(&backup.to_string(), ""));
        assert_eq!(n, json!({ "format": "tubehaus", "subs": 1, "hist": 1, "playlists": 1, "wl": 1, "likes": 0, "hidden": 1, "videos": 2, "merged": 1 }));
        assert_eq!(bare, [A, B]);
        assert_eq!(ids(list(&d["hist"])), [B, A]);
        assert_eq!((&d["hidden"], &d["playlists"]["HP0000000000000003"]["music"]), (&json!([B, A]), &json!(true)));
        assert_eq!(ids(list(&d["playlists"]["HP0000000000000001"]["items"])), [A, B]);
        let (n, _) = join(&mut d, Found::read(&backup.to_string(), ""));
        assert_eq!((&n["subs"], &n["hist"], &n["playlists"]), (&json!(0), &json!(0), &json!(0)));
    }
}
