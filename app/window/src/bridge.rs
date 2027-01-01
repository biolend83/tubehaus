//! What the screens ask for by name, turned into the engine's addresses, and its answers into what the screens read
//! (models.rs). Videos, lists and the library come from whoever answers (`engine::place`); the settings and the minutes
//! watched are the window's own (`keep`).
use std::collections::{HashMap, HashSet, VecDeque};
use std::sync::{LazyLock, Mutex, PoisonError};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use serde_json::{json, Map, Value};

use crate::engine::{self, address, elsewhere, escape, query, EngineError, Got};
use crate::keep;
use crate::text::{ago, compact, many, tr};

/// For what asks YouTube, and for what is only read from a disk.
const LONG: Duration = Duration::from_secs(45);
const SHORT: Duration = Duration::from_secs(6);

static NOTES: Mutex<VecDeque<String>> = Mutex::new(VecDeque::new());

/// A line for the error log.
pub fn note(s: &str) {
    if let Some(f) = engine::LOG.get() { f(s); }
    let mut n = NOTES.lock().unwrap_or_else(PoisonError::into_inner);
    if n.len() >= 200 { n.pop_front(); }
    n.push_back(s.chars().take(500).collect());
}

fn now() -> i64 { SystemTime::now().duration_since(UNIX_EPOCH).map_or(0, |d| d.as_secs() as i64) }

fn str<'a>(v: &'a Value) -> &'a str { v.as_str().unwrap_or("") }
fn int(v: &Value) -> i64 { v.as_i64().or_else(|| v.as_f64().map(|n| n as i64)).or_else(|| v.as_str()?.trim().parse().ok()).unwrap_or(0) }
fn yes(v: &Value) -> bool { match v { Value::Bool(b) => *b, Value::Null => false, Value::Number(n) => n.as_f64() != Some(0.0), Value::String(s) => !s.is_empty(), _ => true } }
fn list(v: &Value) -> &[Value] { v.as_array().map_or(&[], Vec::as_slice) }
fn either<'a>(a: &'a Value, b: &'a Value) -> &'a Value { if a.is_null() || a == "" { b } else { a } }
fn is_video(id: &str) -> bool { id.len() == 11 && id.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_') }

fn get(path: &str, q: &[(&str, &str)]) -> Got<Value> { get_in(path, q, LONG) }

fn get_in(path: &str, q: &[(&str, &str)], wait: Duration) -> Got<Value> {
    let q = query(q);
    engine::get_from(&engine::place(), &if q.is_empty() { path.to_owned() } else { format!("{path}?{q}") }, wait)
}

/// The same, in the person's language and region.
fn ask(path: &str, q: &[(&str, &str)]) -> Got<Value> {
    let (hl, gl) = (keep::language(), keep::region());
    let mut all = q.to_vec();
    all.extend([("hl", hl.as_str()), ("region", gl.as_str())]);
    get(path, &all)
}

/// A change of the library: it is read anew after it.
fn tell(what: &str, b: Value) -> Got<Value> {
    let r = engine::post_to(&engine::place(), &format!("/api/p/yt/{what}"), &b, SHORT);
    stale();
    if let Err(e) = &r { note(&format!("{what}: {e}")); }
    r
}

// ---------------------------------------------------------------------------------------------------- the library

/// The library as it was last read, and at which change that was.
static LIBRARY: Mutex<Option<(u64, Value)>> = Mutex::new(None);

static STALE: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);
fn stale() { STALE.fetch_add(1, std::sync::atomic::Ordering::SeqCst); *LIBRARY.lock().unwrap_or_else(PoisonError::into_inner) = None; engine::changed(); }

/// Somebody else answers from now on.
pub fn forget() { stale(); }

fn library() -> Value {
    if let Some((_, l)) = &*LIBRARY.lock().unwrap_or_else(PoisonError::into_inner) { return l.clone(); }
    let at = || STALE.load(std::sync::atomic::Ordering::SeqCst);
    let was = at();
    match whole() {
        // (changed while it was read: the next one reads it again)
        Ok(l) => {
            let mut had = LIBRARY.lock().unwrap_or_else(PoisonError::into_inner);
            if was == at() { *had = Some((engine::changes(), l.clone())); }
            l
        }
        Err(e) => { note(&format!("lib: {e}")); json!({}) }
    }
}

/// The library with everything the pages are drawn from: the history, the places in the videos, the playlists' videos and
/// the music tab's memory. This computer's own engine sends it at once; a server sends its parts one by one.
fn whole() -> Got<Value> {
    let l = get_in("/api/p/yt/lib", &[("all", "1")], SHORT)?;
    Ok(if l["hist"].is_array() || !l.is_object() { l } else { gathered(l) })
}

/// A playlist of a server's as it was last read, with when it was changed and how long it was.
static LISTS: LazyLock<Mutex<HashMap<String, (Value, Value)>>> = LazyLock::new(Mutex::default);

fn gathered(mut l: Value) -> Value {
    let part = |what: &'static str, q: Vec<(&'static str, String)>| {
        let q: Vec<(&str, &str)> = q.iter().map(|(k, v)| (*k, v.as_str())).collect();
        get_in(&format!("/api/p/yt/{what}"), &q, SHORT).unwrap_or(Value::Null)
    };
    let mark = |p: &Value| json!([p["updated"], p["count"], p["title"]]);
    let lists: Vec<(String, Value)> = l["playlists"].as_object().into_iter().flatten().map(|(k, p)| (k.clone(), mark(p))).collect();
    let changed: Vec<(String, Value)> = {
        let had = LISTS.lock().unwrap_or_else(PoisonError::into_inner);
        lists.iter().filter(|(k, m)| had.get(k).is_none_or(|h| h.0 != *m)).cloned().collect()
    };
    let (music, hist, new) = std::thread::scope(|s| {
        let music = s.spawn(|| part("mstate", vec![]));
        let hist: Vec<_> = (0..5).map(|i| s.spawn(move || part("hist", vec![("n", "200".into()), ("o", (i * 200).to_string())]))).collect();
        // (not more than eight at a time: it is one small server)
        let mut new: Vec<(String, Value, Value)> = Vec::new();
        for some in changed.chunks(8) {
            let all: Vec<_> = some.iter().map(|(k, m)| (k, m, s.spawn(move || part("pl", vec![("id", k.clone())])))).collect();
            new.extend(all.into_iter().map(|(k, m, h)| (k.clone(), m.clone(), h.join().unwrap_or(Value::Null))));
        }
        let hist: Vec<Value> = hist.into_iter().flat_map(|h| h.join().map(|v| list(&v["items"]).to_vec()).unwrap_or_default()).collect();
        (music.join().unwrap_or(Value::Null), hist, new)
    });
    let ids: Vec<&str> = hist.iter().map(|v| str(&v["id"])).filter(|i| is_video(i)).collect();
    let pos: Vec<Value> = std::thread::scope(|s| {
        let all: Vec<_> = ids.chunks(200).map(|c| { let c = c.join(","); s.spawn(move || part("pos", vec![("ids", c)])) }).collect();
        all.into_iter().map(|h| h.join().unwrap_or(Value::Null)).collect()
    });
    let places: Map<String, Value> = pos.into_iter().filter_map(|p| if let Value::Object(p) = p { Some(p) } else { None }).flatten().collect();
    let mut had = LISTS.lock().unwrap_or_else(PoisonError::into_inner);
    for (k, m, p) in new { if p.is_object() { had.insert(k, (m, p)); } }
    had.retain(|k, _| lists.iter().any(|l| l.0 == *k));
    for (k, _) in &lists { if let Some((_, p)) = had.get(k) { l["playlists"][k.as_str()] = p.clone(); } }
    drop(had);
    l["hist"] = hist.into();
    l["pos"] = places.into();
    l["music"] = music;
    l
}

/// The same library: when a place in a video was written doesn't count (the copy here writes its own time).
fn same_library(a: &Value, b: &Value) -> bool {
    let (Some(x), Some(y)) = (a.as_object(), b.as_object()) else { return a == b };
    let places = |v: &Value| v.as_object().into_iter().flatten().map(|(k, p)| (k.clone(), (int(&p[0]), int(&p[1])))).collect::<HashMap<_, _>>();
    x.len() == y.len() && x.iter().all(|(k, v)| y.get(k).is_some_and(|w| if k == "pos" { places(v) == places(w) } else { v == w }))
}

/// Now and then: what the engine changed by itself (a channel's picture, the titles after an import, another device on the
/// person's server) is seen by reading it anew. Never on the window's own thread.
pub fn look_again() {
    let Ok(new) = whole() else { return };
    let mut l = LIBRARY.lock().unwrap_or_else(PoisonError::into_inner);
    let same = l.as_ref().is_some_and(|(_, old)| same_library(old, &new));
    if !same { *l = Some((engine::changes(), new)); }
    drop(l);
    if !same { engine::changed(); }
}

/// The place in a video is written every few seconds: the copy here is told without reading everything again.
fn moved(id: &str, sec: i64, len: i64) {
    if let Some((_, l)) = &mut *LIBRARY.lock().unwrap_or_else(PoisonError::into_inner) {
        if l["pos"].is_object() { l["pos"][id] = json!([sec, len, now()]); }
    }
}

/// What the library keeps of a video.
fn meta(v: &Value) -> Value {
    json!({ "id": str(&v["id"]), "title": str(&v["title"]), "author": str(&v["author"]), "authorId": str(either(&v["channelId"], &v["authorId"])),
        "len": int(either(&v["lengthSec"], &v["len"])), "published": int(either(&v["publishedAt"], &v["published"])), "views": int(&v["views"]), "live": yes(&v["live"]) })
}

// ---------------------------------------------------------------------------------------------------- shapes

fn face(v: &Value) -> String {
    let best = list(&v["authorThumbnails"]).iter().filter(|t| int(&t["width"]) <= 200).max_by_key(|t| int(&t["width"])).or_else(|| list(&v["authorThumbnails"]).last());
    crate::thumbs::https(best.map_or_else(|| str(&v["authorThumbnail"]), |t| str(&t["url"])))
}

fn video(v: &Value) -> Value {
    let live = yes(&v["liveNow"]) || yes(&v["live"]);
    let views = int(either(&v["viewCount"], &v["views"]));
    // (a bare number is written in the app's own way)
    let said = str(&v["viewCountText"]);
    let said = if said.chars().any(|c| c.is_alphabetic()) && said.chars().any(char::is_whitespace) { said } else { "" };
    json!({
        "type": "video", "id": str(either(&v["videoId"], &v["id"])), "title": str(&v["title"]), "author": str(&v["author"]), "channelId": str(&v["authorId"]),
        "lengthSec": int(either(&v["lengthSeconds"], &v["len"])), "viewsText": said, "publishedText": str(&v["publishedText"]), "live": live,
        "short": yes(&v["short"]), "avatar": face(v), "members": false, "views": views, "publishedAt": int(&v["published"]), "section": str(&v["section"]),
    })
}

fn item(v: &Value) -> Option<Value> {
    Some(match str(&v["type"]) {
        "channel" => json!({ "type": "channel", "id": str(&v["authorId"]), "name": str(&v["author"]), "avatar": face(v),
            "subsText": many(int(&v["subCount"]), "{n} subscribers"), "handle": str(&v["channelHandle"]) }),
        "playlist" => {
            let mix = str(&v["kind"]) == "mix" || str(&v["playlistId"]).starts_with("RD");
            json!({ "type": "playlist", "id": str(&v["playlistId"]), "title": str(&v["title"]), "thumb": crate::thumbs::https(str(&v["playlistThumbnail"])),
                "countText": if mix { tr("Mix") } else { many(int(&v["videoCount"]), "{n} videos") }, "author": str(&v["author"]), "seed": str(&v["seed"]) })
        }
        "" | "video" | "shortVideo" if is_video(str(either(&v["videoId"], &v["id"]))) => video(v),
        _ => return None,
    })
}

fn items(v: &Value) -> Vec<Value> { list(v).iter().filter_map(item).collect() }
fn videos(v: &Value) -> Vec<Value> { list(v).iter().filter(|v| matches!(str(&v["type"]), "" | "video" | "shortVideo")).filter_map(item).collect() }

/// A stream's address, by way of whoever answers: YouTube's own only play for the computer that asked for them.
fn stream_at(u: &str) -> String {
    let local = u.strip_prefix("https://").and_then(|r| r.split_once('/')).filter(|(h, _)| h.ends_with(".googlevideo.com"))
        .and_then(|(h, p)| Some(format!("/companion/videoplayback?{}&host={h}", p.split_once('?')?.1)));
    address(local.as_deref().unwrap_or(u))
}

fn format(f: &Value) -> Value {
    let mime = str(&f["type"]);
    let codecs = mime.split_once("codecs=\"").and_then(|(_, r)| r.split_once('"')).map_or("", |x| x.0);
    let (w, h) = str(&f["size"]).split_once('x').map_or((0, 0), |(w, h)| (w.parse().unwrap_or(0), h.parse().unwrap_or(0)));
    let t = &f["audioTrack"];
    json!({
        "itag": int(&f["itag"]), "url": stream_at(str(&f["url"])), "mime": mime, "codecs": codecs, "width": w, "height": h, "fps": int(&f["fps"]), "bitrate": int(&f["bitrate"]),
        "qualityLabel": str(&f["qualityLabel"]), "audioTrack": t["id"].as_str().filter(|s| !s.is_empty()), "audioTrackName": t["displayName"].as_str().filter(|s| !s.is_empty()),
        // (".4" is the video's own sound; YouTube's mark may be a dub in the asked language)
        "audioDefault": !t.is_object() || str(&t["id"]).ends_with(".4") || (yes(&t["isDefault"]) && !str(&t["id"]).ends_with(".3")), "drc": yes(&f["isDrc"]),
    })
}

fn captions_of(v: &Value) -> Vec<Value> {
    list(&v["captions"]).iter().map(|c| {
        let (name, u) = (str(&c["label"]), address(str(&c["url"])));
        json!({ "lang": str(either(&c["language_code"], &c["languageCode"])), "name": name, "auto": name.to_lowercase().contains("auto-generated"),
            "url": format!("{u}{}fmt=vtt", if u.contains('?') { '&' } else { '?' }) })
    }).collect()
}

fn board_of(v: &Value) -> Option<String> { list(&v["storyboards"]).iter().max_by_key(|b| int(&b["width"])).map(Value::to_string) }

/// The videos and songs saved on this computer: {items, songs, …}.
fn saved() -> Value { engine::get_from(&engine::here(), "/api/p/yt/saved", SHORT).unwrap_or(Value::Null) }

fn kept_here(id: &str) -> Option<Value> { list(&saved()["items"]).iter().find(|k| str(&k["id"]) == id).cloned() }

/// A saved video, as a stream: one file with picture and sound, and what `v` (YouTube's answer, or nothing) knows besides.
fn from_file(id: &str, k: &Value, v: &Value) -> Value {
    let file = format!("{}/api/p/yt/saved/file?id={id}", engine::here().origin);
    let h = if int(&k["height"]) > 0 { int(&k["height"]) } else { 1080 };
    let webm = str(&k["file"]).ends_with(".webm");
    json!({
        "id": id, "title": str(either(&k["title"], &v["title"])), "author": str(either(&k["author"], &v["author"])), "channelId": str(either(&k["authorId"], &v["authorId"])),
        "lengthSec": int(if int(&k["len"]) > 0 { &k["len"] } else { &v["lengthSeconds"] }), "client": "file", "description": str(&v["description"]), "live": false,
        "video": [{ "url": file, "height": h, "width": (h * 16 + 8) / 9, "mime": if webm { "video/webm" } else { "video/mp4" }, "qualityLabel": if int(&k["height"]) > 0 { format!("{h}p") } else { String::new() } }],
        "audio": [], "captions": captions_of(v), "storyboard": board_of(v), "loudnessDb": v["loudnessDb"].as_f64(), "keywords": list(&v["keywords"]), "views": int(&v["viewCount"]),
    })
}

/// A saved song, as a stream: its sound only.
fn song_file(id: &str) -> Option<Value> {
    let all = saved();
    let k = list(&all["songs"]).iter().find(|k| str(&k["id"]) == id)?;
    Some(json!({
        "id": id, "title": str(&k["title"]), "author": str(&k["artist"]), "channelId": str(&k["artistId"]), "lengthSec": int(&k["len"]), "client": "file", "video": [],
        "audio": [{ "url": format!("{}/api/p/yt/saved/song?id={id}", engine::here().origin), "mime": "audio/mp4", "codecs": "mp4a.40.2", "bitrate": 128_000, "audioDefault": true }], "captions": [],
    }))
}

fn stream(id: &str) -> Got<Value> {
    if !is_video(id) { return Err(EngineError::new(tr("Couldn't find that page"), "UNAVAILABLE")); }
    let v = if let Some(k) = kept_here(id) {
        // saved on this computer: its file plays, whatever the connection does; what else YouTube says of it (captions, the
        // pictures over the bar) comes along when it answers soon
        let (hl, gl) = (keep::language(), keep::region());
        let v = get_in(&format!("/api/v1/videos/{id}"), &[("quick", "1"), ("hl", &hl), ("region", &gl)], Duration::from_secs(4)).unwrap_or(Value::Null);
        return Ok(from_file(id, &k, &v));
    } else { ask(&format!("/api/v1/videos/{id}"), &[("quick", "1")])? };
    let live = yes(&v["liveNow"]);
    // YouTube has it no more, and this place kept it: its file
    if yes(&v["keptOnly"]) {
        let file = address(&format!("/api/p/yt/saved/file?id={id}"));
        return Ok(json!({ "id": id, "title": str(&v["title"]), "author": str(&v["author"]), "channelId": str(&v["authorId"]), "lengthSec": int(&v["lengthSeconds"]), "client": "file",
            "video": [{ "url": file, "height": 1080, "width": 1920, "mime": "video/mp4", "qualityLabel": "" }], "audio": [], "captions": [], "views": 0 }));
    }
    let all = list(&v["adaptiveFormats"]);
    let of = |kind: &str| all.iter().filter(|f| str(&f["type"]).starts_with(kind) && !str(&f["url"]).is_empty()).map(format).collect::<Vec<_>>();
    let (mut picture, sound) = (of("video/"), of("audio/"));
    // both in one file: the only ones some old videos have
    if picture.is_empty() { picture = list(&v["formatStreams"]).iter().filter(|f| !str(&f["url"]).is_empty()).map(format).collect(); }
    let hls = v["hlsUrl"].as_str().filter(|_| live).map(address);
    if picture.is_empty() && sound.is_empty() && hls.is_none() {
        let begins = int(&v["premiereTimestamp"]);
        return Err(EngineError::new(if yes(&v["isUpcoming"]) && begins > now() { tr("Starts in {t}").replace("{t}", &until(begins)) } else { tr("Nothing to play") }, if yes(&v["isUpcoming"]) && begins > now() { "SOON" } else { "UNAVAILABLE" }));
    }
    let (captions, board) = (captions_of(&v), board_of(&v));
    Ok(json!({
        "id": id, "title": str(&v["title"]), "author": str(&v["author"]), "channelId": str(&v["authorId"]), "lengthSec": int(&v["lengthSeconds"]),
        "description": str(&v["description"]), "live": live, "hls": hls, "video": picture, "audio": sound, "captions": captions, "client": str(&v["client"]),
        "storyboard": board, "loudnessDb": v["loudnessDb"].as_f64(), "keywords": list(&v["keywords"]), "views": int(&v["viewCount"]),
    }))
}

/// "2 h", "35 min": how long until `at`.
fn until(at: i64) -> String {
    let m = ((at - now()).max(60) + 59) / 60;
    if m >= 2880 { tr("{n} days").replace("{n}", &(m / 1440).to_string()) } else if m >= 60 { tr("{n} h").replace("{n}", &(m / 60).to_string()) } else { tr("{n} min").replace("{n}", &m.to_string()) }
}

/// A picture over the seek bar: the sheet it is on, and where there.
pub(crate) fn board(spec: &str, ms: i64, len: i64) -> Value {
    let b: Value = serde_json::from_str(spec).unwrap_or(Value::Null);
    let [w, h, count, every, cols, rows] = ["width", "height", "count", "interval", "storyboardWidth", "storyboardHeight"].map(|k| int(&b[k]));
    if w <= 0 || h <= 0 || count <= 0 || cols <= 0 || rows <= 0 { return Value::Null; }
    let i = if every > 0 { ms / every } else if len > 0 { ms * count / len } else { 0 }.clamp(0, count - 1);
    let (sheet, on) = (i / (cols * rows), i % (cols * rows));
    json!({ "url": address(&str(&b["templateUrl"]).replace("$M", &sheet.to_string())), "col": on % cols, "row": on / cols, "w": w, "h": h, "cols": cols, "rows": rows })
}

/// "1:02:03" in seconds.
fn clock(s: &str) -> Option<i64> {
    let p: Vec<&str> = s.split(':').collect();
    if !(2..=3).contains(&p.len()) || p.iter().any(|x| x.is_empty() || x.len() > 2 || !x.bytes().all(|b| b.is_ascii_digit())) || p[p.len() - 1].len() != 2 { return None; }
    p.iter().try_fold(0, |n, x| Some(n * 60 + x.parse::<i64>().ok()?))
}

/// The chapters a description lists: three times or more, the first 0:00, each later than the one before.
fn chapters(about: &str, len: i64) -> Vec<Value> {
    let edge = |c: char| c.is_whitespace() || "-–—:|·.".contains(c);
    let mut out: Vec<(i64, String)> = Vec::new();
    for l in about.lines() {
        let l = l.trim();
        let word = |w: &str| clock(w.trim_matches(|c| "[]()".contains(c)));
        let (first, rest) = l.split_once(char::is_whitespace).unwrap_or((l, ""));
        let (before, last) = l.rsplit_once(char::is_whitespace).unwrap_or(("", l));
        let (at, title) = match (word(first.trim_end_matches(['-', '–', '—', ':', '|', '.'])), word(last)) { (Some(t), _) => (t, rest), (None, Some(t)) => (t, before), _ => continue };
        let title = title.trim_matches(edge);
        if !title.is_empty() { out.push((at, title.to_owned())); }
    }
    if out.len() < 3 || out[0].0 != 0 || out.windows(2).any(|w| w[1].0 <= w[0].0) { return Vec::new(); }
    out.into_iter().filter(|c| len <= 0 || c.0 < len).map(|(t, s)| json!({ "title": s, "startMs": t * 1000, "thumb": "" })).collect()
}

// ---------------------------------------------------------------------------------------------------- pages after the first

/// What asks for a list's next page: how its answer is read, and its address.
fn next(kind: &str, path: &str, q: &[(&str, &str)]) -> String { format!("{kind} {path}?{}", query(q)) }

fn onward(kind: &str, path: &str, q: &[(&str, &str)], v: &Value) -> Option<String> {
    let t = str(either(&v["continuation"], &v["relatedContinuation"]));
    if t.is_empty() { return None; }
    let mut all = q.to_vec();
    all.push(("continuation", t));
    Some(next(kind, path, &all))
}

/// How many comments a video has, from its first page.
static COUNTS: LazyLock<Mutex<HashMap<String, i64>>> = LazyLock::new(Mutex::default);

fn comment(c: &Value, path: &str, creator: &str) -> Value {
    let r = &c["replies"];
    let by = str(&c["authorId"]);
    json!({
        "id": str(&c["commentId"]), "author": str(&c["author"]), "avatar": face(c), "text": str(&c["content"]), "likes": if int(&c["likeCount"]) > 0 { compact(int(&c["likeCount"])) } else { String::new() },
        "replies": int(&r["replyCount"]), "published": str(&c["publishedText"]), "channelId": by, "byCreator": yes(&c["authorIsChannelOwner"]) || (!creator.is_empty() && by == creator),
        "pinned": yes(&c["isPinned"]), "repliesToken": r["continuation"].as_str().filter(|t| !t.is_empty()).map(|t| next("comments", path, &[("continuation", t)])),
    })
}

fn post(p: &Value) -> Value {
    let a = &p["attachment"];
    let big = |t: &Value| crate::thumbs::https(list(t).iter().max_by_key(|x| int(&x["width"])).map_or("", |x| str(&x["url"])));
    let images: Vec<String> = match str(&a["type"]) {
        "image" => vec![big(&a["imageThumbnails"])],
        "multiImage" => list(&a["images"]).iter().map(big).collect(),
        _ => vec![],
    };
    let of = |kind: &str| if str(&a["type"]) == kind { item(a) } else { None };
    json!({
        "id": str(&p["commentId"]), "author": str(&p["author"]), "avatar": face(p), "published": str(&p["publishedText"]), "text": str(&p["content"]),
        "likes": if int(&p["likeCount"]) > 0 { compact(int(&p["likeCount"])) } else { String::new() }, "replies": if int(&p["replyCount"]) > 0 { compact(int(&p["replyCount"])) } else { String::new() },
        "images": images.into_iter().filter(|u| !u.is_empty()).collect::<Vec<_>>(), "video": of("video"), "playlist": of("playlist"),
        "poll": list(&a["choices"]).iter().map(|c| str(&c["text"])).collect::<Vec<_>>(), "pollVotes": many(int(&a["totalVotes"]), "{n} votes"),
    })
}

fn page(token: &str) -> Got<Value> {
    let (kind, rest) = token.split_once(' ').ok_or_else(|| EngineError::new("bad page", "OTHER"))?;
    let (path, q) = rest.split_once('?').unwrap_or((rest, ""));
    let q: Vec<(String, String)> = q.split('&').filter_map(|p| p.split_once('=')).map(|(k, v)| (k.to_owned(), engine::unescape(v))).collect();
    let q: Vec<(&str, &str)> = q.iter().map(|(k, v)| (k.as_str(), v.as_str())).collect();
    let v = ask(path, &q)?;
    // without what was asked to go on, but with the order it was in
    let same: Vec<(&str, &str)> = q.iter().copied().filter(|(k, _)| !matches!(*k, "continuation" | "page")).collect();
    // some lists are asked for by the number of their page
    let counted = |found: usize, most: i64| {
        let n = q.iter().find(|(k, _)| *k == "page").and_then(|(_, v)| v.parse::<i64>().ok()).unwrap_or(1) + 1;
        (found > 0 && n <= most).then(|| { let n = n.to_string(); let mut q = same.clone(); q.push(("page", &n)); next(kind, path, &q) })
    };
    Ok(match kind {
        "search" => {
            let short = same.contains(&("type", "short"));
            let found: Vec<Value> = items(&v).into_iter().filter(|i| !short || (i["type"] == "video" && (yes(&i["short"]) || (1..=180).contains(&int(&i["lengthSec"]))))).collect();
            json!({ "next": counted(list(&v).len(), 20), "items": found })
        }
        "playlist" => json!({ "items": videos(&v["videos"]), "next": if yes(&v["hasMore"]) { counted(1, 50) } else { None } }),
        "videos" => json!({ "items": videos(&v["videos"]), "next": onward(kind, path, &same, &v) }),
        "playlists" => json!({ "items": items(&v["playlists"]), "next": onward(kind, path, &same, &v) }),
        "posts" => json!({ "items": list(&v["comments"]).iter().map(post).collect::<Vec<_>>(), "next": onward(kind, path, &same, &v) }),
        "related" => {
            let mut all = videos(&v["recommendedVideos"]);
            all.extend(items(&v["recommendedLists"]));
            json!({ "items": all, "next": onward(kind, path, &same, &v) })
        }
        "comments" => {
            if let Some(n) = v["commentCount"].as_i64() { COUNTS.lock().unwrap_or_else(PoisonError::into_inner).insert(path.rsplit('/').next().unwrap_or("").to_owned(), n); }
            json!({ "items": list(&v["comments"]).iter().map(|c| comment(c, path, "")).collect::<Vec<_>>(), "next": onward(kind, path, &same, &v) })
        }
        _ => return Err(EngineError::new("bad page", "OTHER")),
    })
}

// ---------------------------------------------------------------------------------------------------- search

/// The search's filters, out of the short code the search page makes of them (a protobuf in base64), as the names the
/// engine and a server know.
fn filters(code: &str) -> Vec<(&'static str, String)> {
    let bits = |c: u8| b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".iter().position(|x| *x == c).map(|n| n as u32);
    let mut b = Vec::new();
    for c in code.trim_end_matches('=').as_bytes().chunks(4) {
        let n = c.iter().filter_map(|c| bits(*c)).fold(0, |n, x| n << 6 | x) << (6 * (4 - c.len()));
        b.extend_from_slice(&n.to_be_bytes()[1..c.len().max(1)]);
    }
    let pick = |all: &[&'static str], n: u8| all.get((n as usize).wrapping_sub(1)).copied().unwrap_or("").to_owned();
    let (mut out, mut has, mut i) = (Vec::new(), Vec::new(), 0);
    if b.first() == Some(&0x08) { out.push(("sort", pick(&["rating", "date", "views"], *b.get(1).unwrap_or(&0)))); i = 2; }
    if b.get(i) == Some(&0x12) {
        for f in b.get(i + 2..).unwrap_or(&[]).chunks_exact(2) {
            match f[0] >> 3 {
                1 => out.push(("date", pick(&["hour", "today", "week", "month", "year"], f[1]))),
                2 => out.push(("type", if f[1] == 9 { "short".into() } else { pick(&["video", "channel", "playlist", "movie"], f[1]) })),
                3 => out.push(("duration", pick(&["short", "long", "medium"], f[1]))),
                n => if let Some(name) = [(4, "hd"), (5, "subtitles"), (6, "creative_commons"), (7, "3d"), (8, "live"), (9, "purchased"), (14, "4k"), (15, "360")].iter().find(|x| x.0 == n) { has.push(name.1); },
            }
        }
    }
    if !has.is_empty() { out.push(("features", has.join(","))); }
    out.retain(|f| !f.1.is_empty());
    out
}

// ---------------------------------------------------------------------------------------------------- channels

/// A channel's tabs as the engine names them, their kinds on the page, and their words.
const TABS: [(&str, &str, &str); 6] = [("home", "featured", "Home"), ("videos", "videos", "Videos"), ("shorts", "shorts", "Shorts"), ("streams", "streams", "Live"), ("playlists", "playlists", "Playlists"), ("community", "posts", "Posts")];

/// YouTube's own pages (Music, Live, …) are channels too, but read in another way.
fn topic_of(id: &str) -> Option<&'static str> {
    Some(match id {
        "UC-9-kyTW8ZkZNDHQJ6FgpwQ" => "music", "UC4R8DWoMoI7CAwX8_LjQHig" => "live", "UCYfdidRxbB8Qhf0Nx7ioOYw" => "news", "UCEgdi0XIXXZ-qJOFPf4JSKw" => "sports",
        "UCtFRv9O2AHqOZjjynzrv-xg" => "learning", "UCOpNcN46UbXVtpKMrmU4Abg" => "gaming", "UCrpQ4p1Ql_hG8rKXIKM1MOQ" => "fashion", _ => return None,
    })
}

fn topic(id: &str, key: &str) -> Got<Value> {
    let v = ask("/api/p/yt/topic", &[("key", key)])?;
    if let Some(e) = v["error"].as_str() { return Err(EngineError::new(e, "OTHER")); }
    let mut seen = HashSet::new();
    let all: Vec<Value> = list(&v["shelves"]).iter().flat_map(|s| items(&s["items"])).filter(|i| seen.insert(str(&i["id"]).to_owned())).collect();
    Ok(json!({ "id": id, "items": { "items": all } }))
}

fn channel(id: &str, tab: Option<&str>) -> Got<Value> {
    if let Some(key) = topic_of(id) { return topic(id, key); }
    let at = format!("/api/v1/channels/{}", escape(id));
    let v = ask(&at, &[])?;
    let has: Vec<&str> = list(&v["tabs"]).iter().filter_map(Value::as_str).collect();
    let tabs: Vec<Value> = TABS.iter().filter(|t| t.0 == "home" || has.contains(&t.0)).map(|t| json!({ "title": tr(t.2), "params": t.0, "kind": t.1 })).collect();
    let real = str(either(&v["authorId"], &Value::Null));
    let real = if real.is_empty() { id } else { real };
    let big = |k: &str| crate::thumbs::https(list(&v[k]).iter().max_by_key(|t| int(&t["width"])).map_or("", |t| str(&t["url"])));
    let mut out = json!({
        "id": real, "name": str(&v["author"]), "avatar": face(&v), "banner": big("authorBanners"), "handle": str(&v["channelHandle"]),
        "subsText": many(int(&v["subCount"]), "{n} subscribers"), "videoCountText": str(&v["videoCountText"]), "tabs": tabs, "description": str(&v["description"]),
        "aboutToken": real, "searchable": v["searchable"].as_bool().unwrap_or(true), "linkText": str(&v["linkText"]), "linkMore": str(&v["linkMore"]),
        "items": { "items": [] }, "shelves": { "items": [] }, "posts": { "items": [] },
    });
    match tab.unwrap_or("home") {
        "" | "home" => {
            let rows: Vec<Value> = list(&v["rows"]).iter().map(|r| json!({
                "title": str(&r["title"]), "items": items(&r["items"]), "playlistId": r["playlistId"].as_str().filter(|s| !s.is_empty()),
                "tabParams": r["tab"].as_str().filter(|t| TABS.iter().any(|x| x.0 == *t)),
            })).collect();
            if rows.is_empty() { out["items"]["items"] = videos(&v["latestVideos"]).into(); }
            out["shelves"]["items"] = rows.into();
            if v["trailer"].is_object() { out["featured"] = video(&v["trailer"]); out["featuredText"] = str(&v["trailer"]["description"]).into(); }
        }
        "community" => out["posts"] = page(&next("posts", &format!("{at}/community"), &[]))?,
        t => out["items"] = page(&next(if t == "playlists" { "playlists" } else { "videos" }, &format!("{at}/{t}"), &[]))?,
    }
    Ok(out)
}

// ---------------------------------------------------------------------------------------------------- what there is to watch

/// Words for a first Home, before anything was watched.
fn picked() -> Vec<String> { list(&keep::setting("topics")).iter().filter_map(Value::as_str).map(str::to_owned).collect() }

fn new_ones(all: Vec<Value>, skip: &HashSet<String>, n: usize) -> Vec<Value> {
    let mut seen = HashSet::new();
    all.into_iter().filter(|v| { let id = str(&v["id"]); !skip.contains(id) && seen.insert(id.to_owned()) }).take(n).collect()
}

fn home(n: usize, skip: &HashSet<String>) -> Got<Value> {
    let most = (n + skip.len()).clamp(1, 200).to_string();
    let get = || ask("/api/p/yt/home", &[("n", &most)]);
    // (the recommendations start switched off on a server; here, the page is what turns them on)
    let v = match get() {
        Err(e) if e.kind == "OFF" && engine::away().is_none() => { tell("rec", json!({ "learn": !keep::on("learnOff"), "home": true }))?; get() }
        r => r,
    };
    let mut all = match v { Ok(v) => videos(&v["items"]), Err(e) if e.kind == "OFF" => Vec::new(), Err(e) => return Err(e) };
    all = new_ones(all, skip, n);
    if all.len() < n.min(12) && skip.len() < 200 {
        // little is known yet: what was picked at the start, else what is popular
        let mine = picked();
        let from = skip.len() / 20;
        for w in mine.iter().cycle().skip(from % mine.len().max(1)).take(mine.len().min(4)) {
            if let Ok(v) = ask("/api/v1/search", &[("q", w), ("type", "video"), ("date", "month")]) { all.extend(videos(&v).into_iter().take(8)); }
        }
        if let Ok(v) = ask("/api/v1/trending", &[]) { all.extend(videos(&v)); }
        all = new_ones(all, skip, n);
    }
    Ok(all.into())
}

/// From YouTube's own pages, one of each in turn, without what the library already has.
fn discover(n: usize, skip: &HashSet<String>) -> Got<Value> {
    let l = library();
    let mut not = skip.clone();
    not.extend(list(&l["hist"]).iter().map(|h| str(&h["id"]).to_owned()));
    let blocked = |v: &Value| !l["blocked"][str(&v["channelId"])].is_null();
    let kinds = ["gaming", "news", "sports", "learning", "movies", "music"];
    let got: Vec<Got<Vec<Value>>> = std::thread::scope(|s| {
        let all: Vec<_> = kinds.iter().map(|k| s.spawn(move || ask("/api/v1/trending", &[("type", k)]).map(|v| videos(&v)))).collect();
        all.into_iter().map(|h| h.join().unwrap_or_else(|_| Ok(Vec::new()))).collect()
    });
    if let Some(e) = got.iter().all(Result::is_err).then(|| got.iter().find_map(|r| r.as_ref().err())).flatten() { return Err(e.clone()); }
    let rows: Vec<Vec<Value>> = got.into_iter().filter_map(Result::ok).collect();
    let most = rows.iter().map(Vec::len).max().unwrap_or(0);
    let all = (0..most).flat_map(|i| rows.iter().filter_map(move |r| r.get(i))).filter(|v| !blocked(v)).cloned().collect();
    Ok(new_ones(all, &not, n).into())
}

fn shorts(a: &Value) -> Got<Value> {
    let ids = |k: &str| list(&a[k]).iter().filter_map(Value::as_str).collect::<Vec<_>>();
    let (n, skip, seeds) = (int(&a["n"]).clamp(1, 30).to_string(), ids("skip"), ids("seeds"));
    let near = skip.iter().rev().take(200).copied().collect::<Vec<_>>().join(",");
    // (YouTube's next ones come without a title: for the player, not for a row of cards)
    let row = int(&a["n"]) >= 12;
    let v = ask("/api/p/yt/shorts/next", &[("n", &n), ("skip", &near), ("seq", if row { "" } else { "1" }), ("seed", seeds.first().copied().unwrap_or(""))])?;
    let all: Vec<Value> = videos(&v["items"]).into_iter().filter(|v| !skip.contains(&str(&v["id"])) && (!row || !str(&v["title"]).is_empty())).map(|mut v| { v["short"] = true.into(); v }).collect();
    Ok(all.into())
}

fn feed() -> Got<Vec<Value>> {
    let v = get_in("/api/p/yt/feed", &[], Duration::from_secs(15))?;
    // the first look at the channels goes on for a while: some are there sooner
    let mut v = v;
    for _ in 0..20 {
        if !list(&v["items"]).is_empty() || !yes(&v["updating"]) { break; }
        std::thread::sleep(Duration::from_millis(700));
        v = get_in("/api/p/yt/feed", &[], Duration::from_secs(15))?;
    }
    Ok(videos(&v["items"]))
}

// ---------------------------------------------------------------------------------------------------- beside a video

/// The first four letters of the id's hash: SponsorBlock and DeArrow never learn which video is open.
fn prefix(id: &str) -> String { use sha2::Digest; sha2::Sha256::digest(id).iter().take(2).map(|b| format!("{b:02x}")).collect() }

fn sponsor(id: &str, auto: &[Value]) -> Value {
    if !is_video(id) { return json!([]); }
    let kinds = ["sponsor", "selfpromo", "interaction", "intro", "outro", "preview", "music_offtopic", "filler"];
    let not = keep::setting("sponsorIgnore");
    let cats: Vec<&str> = kinds.into_iter().filter(|c| (*c != "filler" || auto.iter().any(|a| a == c)) && !list(&not).iter().any(|n| n == c)).chain(["poi_highlight"]).collect();
    let u = format!("https://sponsor.ajay.app/api/skipSegments/{}?categories={}&actionTypes={}", prefix(id), escape(&json!(cats).to_string()), escape("[\"skip\",\"poi\"]"));
    let all: Value = elsewhere(&u).and_then(|b| serde_json::from_str(&b).ok()).unwrap_or(Value::Null);
    let Some(hit) = list(&all).iter().find(|x| str(&x["videoID"]) == id) else { return json!([]) };
    let mut out: Vec<Value> = list(&hit["segments"]).iter().filter_map(|s| {
        let (cat, does) = (str(&s["category"]), s["actionType"].as_str().unwrap_or("skip"));
        if cat.is_empty() || !(does == "skip" || (does == "poi" && cat == "poi_highlight")) { return None; }
        let a = s["segment"][0].as_f64()?;
        let b = s["segment"][1].as_f64().unwrap_or(a);
        Some(json!({ "uuid": str(&s["UUID"]), "category": cat, "startMs": (a * 1000.0) as i64, "endMs": (b * 1000.0) as i64 }))
    }).collect();
    out.sort_by_key(|s| int(&s["startMs"]));
    out.into()
}

fn dislikes(id: &str) -> Value {
    if !is_video(id) { return Value::Null; }
    let v: Value = elsewhere(&format!("https://returnyoutubedislikeapi.com/votes?videoId={id}")).and_then(|b| serde_json::from_str(&b).ok()).unwrap_or(Value::Null);
    if v["dislikes"].is_number() { json!({ "likes": int(&v["likes"]), "dislikes": int(&v["dislikes"]) }) } else { Value::Null }
}

fn dearrow(id: &str) -> Value {
    if !is_video(id) { return Value::Null; }
    let all: Value = elsewhere(&format!("https://sponsor.ajay.app/api/branding/{}", prefix(id))).and_then(|b| serde_json::from_str(&b).ok()).unwrap_or(Value::Null);
    let good = |x: &&Value| yes(&x["locked"]) || x["votes"].as_i64().unwrap_or(-1) >= 0;
    let (t, p) = (list(&all[id]["titles"]).iter().find(good), list(&all[id]["thumbnails"]).iter().find(good));
    // (">" before a word only tells their own program to leave its capitals alone)
    let title = t.filter(|t| !yes(&t["original"])).map_or_else(String::new, |t| str(&t["title"]).split_whitespace().map(|w| if w.len() > 1 { w.strip_prefix('>').unwrap_or(w) } else { w }).collect::<Vec<_>>().join(" "));
    let at = p.filter(|p| !yes(&p["original"])).and_then(|p| p["timestamp"].as_f64()).filter(|t| *t >= 0.0);
    if title.is_empty() && at.is_none() { Value::Null } else { json!({ "title": title, "timeSec": at }) }
}

fn details(id: &str) -> Got<Value> {
    // (YouTube may refuse to play it here and still say all about it)
    let v = ask(&format!("/api/v1/videos/{id}"), &[("about", "1")])?;
    let (len, by) = (int(&v["lengthSeconds"]), str(&v["authorId"]));
    let mut related = videos(&v["recommendedVideos"]);
    related.extend(items(&v["recommendedLists"]));
    let at = format!("/api/v1/comments/{id}");
    let (top, new) = (next("comments", &at, &[("sort_by", "top")]), next("comments", &at, &[("sort_by", "new")]));
    let h = if keep::on("heatmap") && !yes(&v["liveNow"]) { get("/api/p/yt/heat", &[("v", id)]).unwrap_or(Value::Null) } else { Value::Null };
    let heat = (list(&h["heat"]).len() > 1).then(|| json!({ "points": h["heat"], "spanMs": (h["span"].as_f64().unwrap_or(0.0) * 1000.0) as i64, "peakMs": h["peak"].as_f64().map(|p| (p * 1000.0) as i64) }));
    let subs = str(&v["subCountText"]);
    let when = str(&v["publishedText"]);
    Ok(json!({
        "title": str(&v["title"]), "description": str(&v["description"]), "author": str(&v["author"]), "channelId": by, "likesText": if int(&v["likeCount"]) > 0 { compact(int(&v["likeCount"])) } else { String::new() },
        "subsText": if subs.is_empty() { String::new() } else { tr("{n} subscribers").replace("{n}", subs) }, "avatar": face(&v),
        "publishedText": if when.is_empty() { ago(int(&v["published"])) } else { when.to_owned() }, "viewsText": many(int(&v["viewCount"]), "{n} views"),
        "related": related, "relatedNext": onward("related", &format!("/api/v1/videos/{id}/related"), &[], &v), "commentsToken": top, "commentsCount": "",
        "commentSorts": [{ "first": tr("Top comments"), "second": top }, { "first": tr("Newest first"), "second": new }],
        "chapters": chapters(str(&v["description"]), len), "heat": heat, "chat": v["chatToken"].as_str(), "chatReplay": yes(&v["chatReplay"]),
    }))
}

// ---------------------------------------------------------------------------------------------------- music

fn song(s: &Value) -> Value {
    json!({ "id": str(&s["id"]), "title": str(&s["title"]), "artist": str(&s["artist"]), "artistId": str(&s["artistId"]), "album": str(&s["album"]), "albumId": str(&s["albumId"]),
        "lengthSec": int(either(&s["len"], &s["lengthSec"])), "art": str(&s["art"]) })
}
fn songs(v: &Value) -> Vec<Value> { list(v).iter().filter(|s| is_video(str(&s["id"]))).map(song).collect() }
fn card(c: &Value) -> Value { json!({ "id": str(&c["id"]), "title": str(&c["title"]), "subtitle": str(either(&c["sub"], &c["subtitle"])), "art": str(&c["art"]), "kind": str(&c["kind"]) }) }
fn cards(v: &Value) -> Vec<Value> { list(v).iter().map(card).collect() }

/// As the engine's list of songs keeps one.
fn kept_song(s: &Value) -> Value { let mut s = song(s); s["len"] = s["lengthSec"].take(); s }

fn music() -> Value {
    let m = library()["music"].clone();
    json!({ "recent": list(&m["recent"]), "liked": list(&m["likes"]), "opened": cards(&m["opened"]), "searches": list(&m["searches"]).iter().map(|q| q["id"].clone()).collect::<Vec<_>>(),
        "saved": list(&saved()["songs"]), "queue": keep::part("songs")["queue"] })
}

fn radio(id: &str) -> Got<Value> {
    let of = if is_video(id) { id } else { "" };
    let mix = if of.is_empty() { id.to_owned() } else { format!("RDAMVM{id}") };
    let v = ask_music("mix", &[("list", &mix), ("v", of)])?;
    Ok(songs(&v["songs"]).into_iter().filter(|s| str(&s["id"]) != of).collect::<Vec<_>>().into())
}

/// A song as a playlist keeps it, with its album and that album's picture.
fn listed(s: &Value) -> Value {
    let x = song(s);
    json!({ "id": x["id"], "title": x["title"], "author": x["artist"], "authorId": x["artistId"], "len": x["lengthSec"], "album": x["album"], "albumId": x["albumId"], "art": x["art"] })
}

/// The songs of one of YouTube's playlists, every page of it: up to a thousand, without live streams, each once. The title too.
fn whole_list(id: &str) -> Got<(String, Vec<Value>)> {
    let v = answer("playlist", &json!({ "id": id.strip_prefix("VL").unwrap_or(id) }))?;
    let (mut all, mut seen, mut next) = (Vec::<Value>::new(), HashSet::new(), v["items"].clone());
    loop {
        all.extend(list(&next["items"]).iter().filter(|x| !yes(&x["live"]) && seen.insert(str(&x["id"]).to_owned())).cloned());
        let Some(more) = next["next"].as_str().map(str::to_owned) else { break };
        if all.len() >= 1000 { break; }
        // (what came so far is worth having when a later page doesn't)
        match page(&more) { Ok(n) if !list(&n["items"]).is_empty() => next = n, _ => break }
    }
    all.truncate(1000);
    Ok((str(&v["title"]).to_owned(), all))
}

/// Many songs into a playlist at once; `at`: where to, or at its end.
fn put_songs(to: &str, songs: &[Value], at: &Value) -> Got<Value> {
    let all: Vec<Value> = songs.iter().map(listed).collect();
    let r = engine::post_to(&engine::place(), "/api/p/yt/pl/add", &json!({ "id": to, "items": all, "at": at }), LONG);
    let r = match r {
        // (a server from before this takes them one by one)
        Err(e) if e.kind == "UNAVAILABLE" => all.iter().try_for_each(|v| engine::post_to(&engine::place(), "/api/p/yt/list", &json!({ "list": to, "video": v, "on": true }), SHORT).map(|_| ())).map(|()| json!(true)),
        r => r,
    };
    stale();
    r
}

fn lyrics(s: &Value) -> Got<Value> {
    let len = int(&s["lengthSec"]).to_string();
    let v = ask("/api/p/yt/music/lyrics", &[("v", str(&s["id"])), ("title", str(&s["title"])), ("artist", str(&s["artist"])), ("len", &len)])?;
    let lines: Vec<Value> = list(&v["lines"]).iter().map(|l| json!({ "ms": int(&l[0]), "text": str(&l[1]) })).collect();
    Ok(if lines.is_empty() { Value::Null } else { json!({ "synced": yes(&v["synced"]), "lines": lines, "youtube": yes(&v["youtube"]) }) })
}

/// The parts of a page of the music mode, as the screens read them: songs may also say their place in a list ("place"), how
/// often they were played ("plays"), and whether they are explicit; the rest of the page stays as it came.
fn music_parts(v: &mut Value) {
    for k in ["songs", "cards"] {
        if !v[k].is_array() { continue; }
        let as_came = |x: &Value, mut o: Value| { for k in ["place", "plays", "explicit"] { if !x[k].is_null() { o[k] = x[k].clone(); } } o };
        let all: Vec<Value> = list(&v[k]).iter().filter(|x| k == "cards" || is_video(str(&x["id"]))).map(|x| as_came(x, if k == "songs" { song(x) } else { card(x) })).collect();
        v[k] = all.into();
    }
    for k in ["shelves", "mixes"] { for part in v[k].as_array_mut().into_iter().flatten() { music_parts(part); } }
}

/// Whether the server that is used tells recordings from music videos: asked once of each.
static KNOWS: Mutex<Option<(String, bool)>> = Mutex::new(None);

fn knows_songs() -> bool {
    let there = engine::place();
    if there.origin == engine::here().origin { return true; }
    if let Some((of, yes)) = &*KNOWS.lock().unwrap_or_else(PoisonError::into_inner) { if *of == there.origin { return *yes; } }
    let yes = match engine::get_from(&there, "/api/p/yt/music/kinds?ids=dQw4w9WgXcQ", SHORT) {
        Ok(_) => true,
        Err(e) if e.kind == "UNAVAILABLE" => false,
        // (not reached: looked at again the next time)
        Err(_) => return true,
    };
    *KNOWS.lock().unwrap_or_else(PoisonError::into_inner) = Some((there.origin, yes));
    yes
}

/// A question about music: of a server from before recordings were told from videos, this computer's own engine is asked.
fn ask_music(what: &str, q: &[(&str, &str)]) -> Got<Value> {
    let path = format!("/api/p/yt/music/{what}");
    if knows_songs() { return ask(&path, q); }
    let (hl, gl) = (keep::language(), keep::region());
    let mut all = q.to_vec();
    all.extend([("hl", hl.as_str()), ("region", gl.as_str())]);
    engine::get_from(&engine::here(), &format!("{path}?{}", query(&all)), LONG)
}

/// What such a server made of the library (only it has that): without the music videos.
fn sift(v: &mut Value) {
    let mut ids: Vec<String> = vec![];
    for k in ["shelves", "mixes"] { for part in list(&v[k]) { ids.extend(list(&part["songs"]).iter().map(|s| str(&s["id"]).to_owned()).filter(|i| is_video(i))); } }
    ids.sort_unstable();
    ids.dedup();
    let mut kinds = HashMap::<String, bool>::new();
    for some in ids.chunks(100) {
        let Ok(r) = engine::get_from(&engine::here(), &format!("/api/p/yt/music/kinds?{}", query(&[("ids", &some.join(","))])), LONG) else { break };
        kinds.extend(r["kinds"].as_object().into_iter().flatten().map(|(id, k)| (id.clone(), k == "song")));
    }
    for k in ["shelves", "mixes"] {
        if let Some(parts) = v[k].as_array_mut() {
            for part in parts.iter_mut() { if let Some(a) = part["songs"].as_array_mut() { a.retain(|s| kinds.get(str(&s["id"])) != Some(&false)); } }
            parts.retain(|p| !list(&p["songs"]).is_empty() || !list(&p["cards"]).is_empty());
        }
    }
}

/// The recording a music video is of, when the song isn't one itself. None: it is, or there is none, or nobody answered.
pub fn recording_of(s: &crate::models::Song) -> Option<crate::models::Song> {
    let (hl, gl, len) = (keep::language(), keep::region(), s.length_sec.to_string());
    let q = query(&[("v", &s.id), ("title", &s.title), ("artist", &s.artist), ("len", &len), ("hl", &hl), ("region", &gl)]);
    let v = engine::get_from(&engine::here(), &format!("/api/p/yt/music/recording?{q}"), Duration::from_secs(12)).ok()?;
    if !is_video(str(&v["song"]["id"])) { return None; }
    serde_json::from_value(song(&v["song"])).ok()
}

/// A recording's own name, its album and that album's cover. None: it has none, or nobody answered.
pub fn about_recording(id: &str) -> Option<crate::models::Song> {
    let (hl, gl) = (keep::language(), keep::region());
    let v = engine::get_from(&engine::here(), &format!("/api/p/yt/music/about?{}", query(&[("v", id), ("hl", &hl), ("region", &gl)])), Duration::from_secs(12)).ok()?;
    if str(&v["song"]["id"]) != id { return None; }
    serde_json::from_value(song(&v["song"])).ok()
}

/// Who made a recording: {people: [{name, roles}], label, date}. None: YouTube didn't say.
pub fn credits(id: &str) -> Option<Value> {
    engine::get_from(&engine::here(), &format!("/api/p/yt/music/credits?{}", query(&[("v", id)])), Duration::from_secs(12)).ok()
}

/// What the music mode is made of: /api/p/yt/music/<what>. A server from before the mode says UNAVAILABLE.
fn music_page(what: &str, q: &[(&str, &str)]) -> Got<Value> {
    // (these are made of what the person heard: only who keeps that can)
    let own = matches!(what, "front" | "mixes" | "onward");
    let mut v = if own { ask(&format!("/api/p/yt/music/{what}"), q)? } else { ask_music(what, q)? };
    if own && v.is_object() && !knows_songs() { sift(&mut v); }
    if v.is_object() { music_parts(&mut v); }
    Ok(v)
}

/// The music video YouTube Music pairs with a song, or null: then the song has only its cover.
fn video_of(id: &str) -> Got<Value> {
    Ok(match ask("/api/p/yt/music/video", &[("v", id)]) {
        Ok(v) if is_video(str(&v["video"])) => v["video"].clone(),
        Ok(_) => Value::Null,
        // (a server from before this question)
        Err(e) if e.kind == "UNAVAILABLE" => Value::Null,
        Err(e) => return Err(e),
    })
}

/// The song a video under Music is of, as it is on its album; the video itself when no album has it.
fn song_of(v: &Value) -> Value {
    let len = int(either(&v["lengthSec"], &v["len"])).to_string();
    let found = ask_music("song", &[("v", str(&v["id"])), ("title", str(&v["title"])), ("artist", str(either(&v["artist"], &v["author"]))), ("len", &len)]).unwrap_or(Value::Null);
    if is_video(str(&found["song"]["id"])) { song(&found["song"]) } else { song(v) }
}

/// A playlist's songs for one of the music tab's own: up to a thousand, without live streams, each once.
fn bring_playlist(id: &str) -> Got<Value> {
    let (title, all) = whole_list(id)?;
    if all.is_empty() { return Err(EngineError::new(tr("This playlist is empty or private"), "UNAVAILABLE")); }
    let title = if title.is_empty() { tr("Imported playlist") } else { title };
    let made = engine::post_to(&engine::place(), "/api/p/yt/pl/new", &json!({ "title": title, "music": true, "items": all.iter().map(meta).collect::<Vec<_>>() }), LONG)?;
    let to = str(&made["id"]).to_owned();
    // (a server from before this takes them one by one)
    for x in all.iter().skip(int(&made["playlist"]["count"]).max(0) as usize) { engine::post_to(&engine::place(), "/api/p/yt/list", &json!({ "list": to, "video": meta(x), "on": true }), SHORT)?; }
    stale();
    Ok(json!({ "id": to, "title": title, "n": all.len() }))
}

// ---------------------------------------------------------------------------------------------------- minutes watched

fn watched(v: &Value, sec: i64, music: bool, started: bool) {
    if (sec <= 0 && !started) || keep::quiet() { return; }
    let (day, author, id) = (crate::prefs::today(), str(&v["author"]).to_owned(), str(&v["channelId"]).to_owned());
    keep::change("stats", |s| {
        for k in ["days", "names"] { if !s[k].is_object() { s[k] = json!({}); } }
        let d = &mut s["days"][&day];
        if !d.is_object() { *d = json!({ "video": 0, "music": 0, "ch": {}, "art": {}, "n": 0 }); }
        let (kind, table, who) = if music { ("music", "art", &author) } else { ("video", "ch", &id) };
        d[kind] = json!(int(&d[kind]) + sec);
        if !who.is_empty() { if !d[table].is_object() { d[table] = json!({}); } d[table][who] = json!(int(&d[table][who]) + sec); }
        if started { d["n"] = json!(int(&d["n"]) + 1); }
        if !music && !id.is_empty() && !author.is_empty() { s["names"][&id] = author.clone().into(); }
        // a year and a bit, so last year's month can still be compared
        if let Some(days) = s["days"].as_object_mut().filter(|d| d.len() > 400) {
            let mut keys: Vec<String> = days.keys().cloned().collect();
            keys.sort();
            for k in keys.iter().take(days.len() - 400) { days.shift_remove(k); }
        }
    });
}

// ---------------------------------------------------------------------------------------------------- other apps' files

static BROUGHT: Mutex<Vec<(String, String)>> = Mutex::new(Vec::new());

fn read_files(files: &[Value]) -> Value {
    let (mut kept, mut out, mut names, mut from) = (Vec::new(), Map::new(), Vec::new(), Vec::<String>::new());
    let mut add = |k: &str, n: usize| { let had = out.get(k).map_or(0, int); out.insert(k.to_owned(), json!(had + n as i64)); };
    for f in files {
        let (name, text) = (str(&f["name"]), str(&f["text"]));
        let Ok(v) = engine::post_to(&engine::place(), "/api/p/yt/import", &json!({ "name": name, "text": text, "dry": true }), LONG) else { continue };
        for k in ["hist", "likes", "wl"] { add(k, list(&v[k]).len()); }
        add("subs", v["subs"].as_object().map_or(0, Map::len));
        for p in list(&v["playlists"]) {
            let n = list(&p["items"]).len();
            if yes(&p["music"]) { add("songs", n); } else { add("lists", 1); add("listVideos", n); }
            if names.len() < 3 { names.push(p["title"].clone()); }
        }
        let is = str(&v["format"]).to_owned();
        if !is.is_empty() && !from.contains(&is) { from.push(is); }
        kept.push((name.to_owned(), text.to_owned()));
    }
    out.insert("from".into(), from.iter().map(|f| match f.as_str() {
        "tubehaus" => "TubeHaus", "invidious" => "Invidious", "newpipe" => "NewPipe", "freetube" => "FreeTube", "takeout" => "Google Takeout", "opml" => "OPML", x => x,
    }.to_owned()).collect::<Vec<_>>().join(", ").into());
    out.insert("listNames".into(), names.into());
    *BROUGHT.lock().unwrap_or_else(PoisonError::into_inner) = kept;
    out.into()
}

fn take_files() -> Got<Value> {
    let files = std::mem::take(&mut *BROUGHT.lock().unwrap_or_else(PoisonError::into_inner));
    let (mut out, mut last) = (json!({ "format": "", "subs": 0, "hist": 0, "playlists": 0, "videos": 0, "songs": 0 }), None);
    for (name, text) in files {
        match engine::post_to(&engine::place(), "/api/p/yt/import", &json!({ "name": name, "text": text }), Duration::from_secs(120)) {
            Ok(v) => {
                for k in ["subs", "hist", "playlists", "videos"] { out[k] = json!(int(&out[k]) + int(&v[k])); }
                out["format"] = v["format"].clone();
            }
            Err(e) => last = Some(e),
        }
    }
    stale();
    match last { Some(e) if str(&out["format"]).is_empty() => Err(e), _ => Ok(out) }
}

/// Channels known for machine-made videos (AiSList), asked for once a day.
fn ai_channels() -> Value {
    let ids = |t: &str| t.lines().filter_map(|l| l.split('!').next()?.split_whitespace().next()).filter(|x| x.starts_with("UC") && x.len() == 24).map(str::to_owned).collect::<Vec<_>>();
    let folder = engine::started().data.join("aislist");
    let _ = std::fs::create_dir_all(&folder);
    let one = |name: &str| {
        let at = folder.join(name);
        let had = std::fs::read_to_string(&at).map(|t| ids(&t)).unwrap_or_default();
        let young = std::fs::metadata(&at).ok().and_then(|m| m.modified().ok()?.elapsed().ok()).is_some_and(|d| d < Duration::from_secs(86_400));
        if young && !had.is_empty() { return had; }
        let Some(t) = elsewhere(&format!("https://raw.githubusercontent.com/theSiegs/aislist-channel-ids/main/lists/{name}")).filter(|t| !ids(t).is_empty()) else { return had };
        let _ = std::fs::write(&at, &t);
        ids(&t)
    };
    json!({ "block": one("aislist_blocklist_ids.txt"), "warn": one("aislist_warnlist_ids.txt") })
}

/// What a YouTube address points at.
fn resolve(u: &str) -> Got<Value> {
    let arg = |k: &str| u.split(['?', '&', '#']).filter_map(|p| p.split_once('=')).find(|p| p.0 == k).map(|p| p.1.to_owned());
    if u.contains("/playlist") { if let Some(l) = arg("list") { return Ok(json!(["playlist", l])); } }
    let v = ask("/api/v1/resolveurl", &[("url", u)])?;
    if let Some(id) = v["videoId"].as_str() { return Ok(json!(["video", id])); }
    if let Some(id) = v["ucid"].as_str() { return Ok(json!(["channel", id])); }
    Ok(v["browseId"].as_str().and_then(|b| b.strip_prefix("VL")).map_or(Value::Null, |l| json!(["playlist", l])))
}

// ---------------------------------------------------------------------------------------------------- the calls

pub fn call(what: &str, a: &Value) -> Got<Value> {
    let r = answer(what, a);
    if let Err(e) = &r { note(&format!("{what}: {e}")); }
    r
}

fn answer(what: &str, a: &Value) -> Got<Value> {
    let ok = || Ok(json!(true));
    let s = |k: &str| str(&a[k]);
    let on = yes(&a["on"]);
    let ids = |k: &str| list(&a[k]).iter().filter_map(Value::as_str).map(str::to_owned).collect::<HashSet<_>>();
    match what {
        // -------------------------------------------------- the window's own
        "rev" => Ok(json!(engine::changes())),
        "settings" => Ok(keep::settings()),
        "settingsPatch" => {
            keep::patch(&a["patch"]);
            // (the engine asks the same question of itself)
            if let Some(off) = a["patch"]["learnOff"].as_bool() { engine::later(move || { let _ = tell("rec", json!({ "learn": !off })); }); }
            ok()
        }
        "setLang" | "open" => ok(),
        "tr" => Ok(tr(s("s")).into()),
        "compact" => Ok(compact(int(&a["n"])).into()),
        "ago" => Ok(ago(int(&a["epoch"])).into()),
        "flush" => { engine::settle(Duration::from_secs(3)); keep::flush(); ok() }
        "incognito" => { keep::incognito(on); ok() }
        "stats" => Ok(keep::part("stats")),
        "remindedOn" => { let d = s("day").to_owned(); keep::change("stats", |x| x["remindedOn"] = d.into()); ok() }
        "addWatch" => { watched(&a["video"], int(&a["sec"]), yes(&a["music"]), yes(&a["started"])); ok() }
        // (one library to a computer; other people have their own on a server)
        "people" => Ok(json!({ "current": "", "names": [] })),
        "errorLog" => {
            let own = NOTES.lock().unwrap_or_else(PoisonError::into_inner).iter().cloned().collect::<Vec<_>>().join("\n");
            let log = std::fs::read(engine::started().data.join("log.txt")).map(|b| String::from_utf8_lossy(&b).into_owned()).unwrap_or_default();
            let tail: Vec<&str> = log.lines().rev().take(150).collect();
            Ok(format!("{}\n\n{own}", tail.into_iter().rev().collect::<Vec<_>>().join("\n")).trim().into())
        }

        // -------------------------------------------------- the library
        "lib" => Ok(library()),
        "music" => Ok(music()),
        "savePosition" => {
            if keep::quiet() { return ok(); }
            let (v, t, len) = (meta(&a["video"]), int(&a["sec"]), int(&a["len"]));
            moved(str(&v["id"]), t, len);
            engine::later(move || {
                let b = json!({ "id": v["id"], "t": t, "len": len, "meta": if str(&v["title"]).is_empty() { Value::Null } else { v.clone() } });
                if let Err(e) = engine::post_to(&engine::place(), "/api/p/yt/pos", &b, SHORT) { note(&format!("pos: {e}")); }
            });
            ok()
        }
        "markWatched" => { let v = meta(&a["video"]); tell("watched", json!({ "id": v["id"], "watched": on, "meta": v })) }
        "removeFromHistory" => tell("hist/del", json!({ "id": s("id") })),
        "clearHistory" => tell("hist/del", json!({ "all": true })),
        "setInList" => {
            let v = meta(&a["video"]);
            // liked and disliked shut each other out
            let other = match s("list") { "likes" => "dislikes", "dislikes" => "likes", _ => "" };
            if on && !other.is_empty() { let _ = tell("list", json!({ "list": other, "video": v, "on": false })); }
            tell("list", json!({ "list": s("list"), "video": v, "on": on }))
        }
        "newPlaylist" => {
            let v = if a["video"].is_object() { meta(&a["video"]) } else { Value::Null };
            tell("pl/new", json!({ "title": s("title"), "video": v, "music": yes(&a["music"]) })).map(|r| r["id"].clone())
        }
        "newMusicList" => {
            let all: Vec<Value> = list(&a["songs"]).iter().take(5000).map(listed).collect();
            let made = engine::post_to(&engine::place(), "/api/p/yt/pl/new", &json!({ "title": s("title"), "music": true, "items": all }), LONG)?;
            let id = str(&made["id"]).to_owned();
            // (a server from before this takes them one by one)
            for v in all.iter().skip(int(&made["playlist"]["count"]).max(0) as usize) { engine::post_to(&engine::place(), "/api/p/yt/list", &json!({ "list": id, "video": v, "on": true }), SHORT)?; }
            stale();
            Ok(id.into())
        }
        "renamePlaylist" => tell("pl/rename", json!({ "id": s("id"), "title": s("title") })),
        "deletePlaylist" => tell("pl/del", json!({ "id": s("id") })),
        "movePlaylistItem" => tell("pl/move", json!({ "id": s("id"), "from": int(&a["from"]), "to": int(&a["to"]) })),
        "subscribe" => tell("sub", json!({ "id": s("id"), "name": s("name"), "thumb": s("thumb"), "on": on })),
        "unsubscribeAll" => {
            for id in library()["subs"].as_object().into_iter().flatten().map(|x| x.0.clone()) { tell("sub", json!({ "id": id, "on": false }))?; }
            ok()
        }
        "newGroup" => {
            let mut g = list(&library()["groups"]).to_vec();
            if !g.iter().any(|x| str(&x["name"]) == s("name")) { g.push(json!({ "name": s("name"), "channels": [] })); }
            tell("groups", json!({ "groups": g }))
        }
        "setGroups" => tell("groups", json!({ "groups": a["groups"] })),
        "eraseAll" => {
            let l = library();
            tell("hist/del", json!({ "all": true }))?;
            for id in l["subs"].as_object().into_iter().flatten().map(|x| x.0) { tell("sub", json!({ "id": id, "on": false }))?; }
            for id in l["playlists"].as_object().into_iter().flatten().map(|x| x.0) { tell("pl/del", json!({ "id": id }))?; }
            for k in ["wl", "likes"] { for v in list(&l[k]) { tell("list", json!({ "list": k, "video": v, "on": false }))?; } }
            for v in list(&l["dislikes"]) { tell("list", json!({ "list": "dislikes", "video": { "id": v }, "on": false }))?; }
            tell("groups", json!({ "groups": [] }))?;
            forget_taste(&l)?;
            forget_music(&l, &["recent", "likes", "opened", "searches"])?;
            let stay = ["lang", "region", "dark"].map(|k| (k, keep::setting(k)));
            keep::change("settings", |v| *v = json!({}));
            keep::patch(&stay.into_iter().map(|(k, v)| (k.to_owned(), v)).collect::<Map<_, _>>().into());
            for p in ["stats", "songs"] { keep::change(p, |v| *v = json!({})); }
            ok()
        }

        // -------------------------------------------------- what it learns
        "learn" => {
            let v = &a["video"];
            if keep::quiet() || keep::on("learnOff") || !is_video(str(&v["id"])) { return ok(); }
            let l = library();
            let has = |k: &str| list(&l[k]).iter().any(|x| str(x) == str(&v["id"]) || str(&x["id"]) == str(&v["id"]));
            tell("rec/sig", json!({
                "kind": if yes(&a["short"]) { "short" } else { "long" }, "id": v["id"], "authorId": v["channelId"], "author": v["author"], "title": v["title"], "keywords": a["keywords"],
                "watched": int(&a["watchedSec"]), "len": int(&a["lengthSec"]), "liked": has("likes"), "disliked": has("dislikes"), "ev": format!("w{}:{}", now(), str(&v["id"])),
            }))
        }
        "taste" => {
            let l = library();
            let v = get_in("/api/p/yt/rec", &[], SHORT).unwrap_or(Value::Null);
            let blocked: Vec<&String> = l["blocked"].as_object().into_iter().flatten().map(|x| x.0).collect();
            let all = &v["all"];
            Ok(json!({ "channels": all["ch"].as_object().cloned().unwrap_or_default(), "words": all["kw"].as_object().cloned().unwrap_or_default(), "names": all["names"],
                "hiddenVideos": list(&l["hidden"]).len(), "hiddenChannels": blocked.len(), "hiddenChannelIds": blocked }))
        }
        "resetTaste" => forget_taste(&library()),
        "notInterested" => {
            let v = &a["video"];
            if yes(&a["channel"]) { tell("block", json!({ "id": v["channelId"], "name": v["author"], "on": true })) } else { tell("hide", json!({ "id": v["id"], "on": true })) }
        }
        "rememberRelated" => ok(),
        "needsTopics" => {
            if engine::away().is_some() || yes(&keep::setting("topicsAsked")) { return Ok(json!(false)); }
            let l = library();
            Ok(json!(l["hist"].is_array() && list(&l["hist"]).is_empty() && l["subs"].as_object().is_none_or(Map::is_empty)))
        }
        "setTopics" => {
            keep::patch(&json!({ "topicsAsked": true, "topics": a["picked"] }));
            let kw: Map<String, Value> = list(&a["picked"]).iter().filter_map(Value::as_str).map(|t| (t.to_lowercase(), json!(6.0))).collect();
            let _ = tell("rec", json!({ "learn": true, "home": true }));
            let _ = tell("rec/merge", json!({ "kw": kw }));
            ok()
        }

        // -------------------------------------------------- YouTube
        "suggestions" => ask("/api/v1/search/suggestions", &[("q", s("q"))]).map(|v| v["suggestions"].clone()),
        "resolve" => resolve(s("url")),
        "searched" | "forgetSearch" => {
            let q = s("q").trim().to_owned();
            if q.is_empty() || (what == "searched" && keep::quiet()) { return ok(); }
            let mut all: Vec<Value> = list(&keep::setting("recentSearches")).iter().filter(|x| str(x).to_lowercase() != q.to_lowercase()).cloned().collect();
            if what == "searched" { all.insert(0, q.into()); all.truncate(30); }
            keep::patch(&json!({ "recentSearches": all }));
            ok()
        }
        "search" => {
            let f = filters(s("params"));
            let mut q = vec![("q", s("q"))];
            q.extend(f.iter().map(|(k, v)| (*k, v.as_str())));
            page(&next("search", "/api/v1/search", &q))
        }
        "searchMore" | "relatedMore" | "comments" | "postsMore" | "browseMore" => page(s("token")),
        "shelvesMore" => Ok(json!({ "items": [], "next": null })),
        "commentsCount" => Ok(COUNTS.lock().unwrap_or_else(PoisonError::into_inner).get(s("id")).filter(|n| **n > 0).map_or_else(String::new, |n| compact(*n)).into()),
        "home" => home(int(&a["n"]).clamp(1, 200) as usize, &ids("skip")),
        "discover" => discover(int(&a["n"]).clamp(1, 200) as usize, &ids("skip")),
        "shortsFeed" => shorts(a),
        "subsFeed" | "subsCached" => {
            if what == "subsCached" { return Ok(videos(&get_in("/api/p/yt/feed", &[], SHORT)?["items"]).into()); }
            feed().map(Value::from)
        }
        // (a song saved here plays from its file; with its picture it is a video like any other)
        "stream" => match yes(&a["song"]).then(|| song_file(s("id"))).flatten() { Some(f) => Ok(f), None => stream(s("id")) },
        "details" => details(s("id")),
        "channel" => channel(s("id"), match &a["params"] { Value::String(t) if !t.is_empty() => Some(t.as_str()), Value::Null if a.get("params").is_none() => Some("videos"), _ => None }),
        "channelAbout" => ask(&format!("/api/v1/channels/{}/about", escape(s("token"))), &[]),
        "channelSearch" => {
            let at = format!("/api/v1/channels/{}/search", escape(s("id")));
            page(&next("search", &at, &[("q", s("q"))]))
        }
        "playlist" => {
            let id = s("id");
            if let Some(mix) = id.strip_prefix("RD") {
                let seed = mix.get(mix.len().saturating_sub(11)..).filter(|x| is_video(x)).unwrap_or("");
                let v = ask(&format!("/api/v1/mixes/{}", escape(id)), &[("seed", seed)])?;
                return Ok(json!({ "id": id, "title": str(&v["title"]), "author": "YouTube", "countText": many(list(&v["videos"]).len() as i64, "{n} videos"), "items": { "items": videos(&v["videos"]) } }));
            }
            let at = format!("/api/v1/playlists/{}", escape(id));
            let v = ask(&at, &[])?;
            let more = yes(&v["hasMore"]).then(|| next("playlist", &at, &[("page", "2")]));
            Ok(json!({ "id": id, "title": str(&v["title"]), "author": str(&v["author"]), "countText": many(int(&v["videoCount"]), "{n} videos"), "items": { "items": videos(&v["videos"]), "next": more } }))
        }
        "captionText" => {
            let u = s("url");
            let p = engine::place();
            let path = u.strip_prefix(p.origin.as_str()).filter(|p| p.starts_with('/')).ok_or_else(|| EngineError::new("not a caption address", "OTHER"))?;
            engine::text_from(&p, path, LONG).map(|t| t.0.into())
        }
        "storyboard" => Ok(board(s("spec"), int(&a["ms"]), int(&a["dur"]))),
        "sponsor" => Ok(sponsor(s("id"), list(&a["auto"]))),
        "dislikes" => Ok(dislikes(s("id"))),
        "dearrow" => Ok(dearrow(s("id"))),
        "aiSlop" => Ok(ai_channels()),
        "chat" => {
            let t = int(&a["t"]).to_string();
            ask("/api/v1/chat", &[("continuation", s("token")), ("replay", if yes(&a["replay"]) { "1" } else { "" }), ("t", &t)])
        }
        "translate" => {
            let l = keep::language();
            tell_only("tr", &json!({ "q": a["q"], "tl": l }))
        }

        // -------------------------------------------------- music
        "musicSearch" => {
            let v = ask_music("search", &[("q", s("q"))])?;
            Ok(json!({ "artists": cards(&v["artists"]), "albums": cards(&v["albums"]), "songs": songs(&v["songs"]) }))
        }
        "musicRadio" => radio(s("id")),
        "musicVideoOf" => video_of(s("id")),
        "songOf" => Ok(song_of(&a["video"])),
        // (each answers {open, shelves: [{title, sub, kind, songs, cards, more: {id, params}|null}], …}: engine, music/shelves.rs)
        "musicFront" => music_page("front", &[("mood", s("mood")), ("next", s("next"))]),
        "musicExplore" => music_page("explore", &[]),
        "musicCharts" => music_page("charts", &[]),
        "musicMoods" => music_page("moods", &[]),
        "musicMood" => music_page("mood", &[("id", s("id")), ("params", s("params"))]),
        "musicFresh" => music_page("fresh", &[]),
        "musicSuggest" => music_page("suggest", &[("q", s("q"))]),
        "musicFind" => music_page("find", &[("q", s("q")), ("only", s("only")), ("next", s("next"))]),
        "musicRelated" => music_page("related", &[("v", s("id"))]),
        "musicList" => {
            let (title, all) = whole_list(s("id"))?;
            let songs: Vec<Value> = all.iter().map(|v| json!({ "id": v["id"], "title": v["title"], "artist": v["author"], "artistId": v["channelId"], "album": "", "albumId": "", "lengthSec": int(&v["lengthSec"]), "art": "" })).collect();
            Ok(json!({ "title": title, "songs": songs }))
        }
        // (what another app calls a song: this computer's own engine looks for it, whichever server is used)
        "musicSame" => {
            let len = int(&a["len"]).to_string();
            let mut v = engine::get_from(&engine::here(), &format!("/api/p/yt/music/same?{}", query(&[("title", s("title")), ("artist", s("artist")), ("len", &len), ("hl", &keep::language())])), LONG)?;
            if v["song"].is_object() { v["song"] = song(&v["song"]); }
            Ok(v)
        }
        "putSongs" => put_songs(s("id"), list(&a["songs"]), &a["at"]),
        "orderList" => tell("pl/order", json!({ "id": s("id"), "ids": a["ids"] })),
        "likeSongs" => tell("mstate", json!({ "lists": { "likes": list(&a["songs"]).iter().map(kept_song).collect::<Vec<_>>() } })),
        "musicMixes" => music_page("mixes", &[]),
        "musicOnward" => {
            let not = list(&a["not"]).iter().map(str).filter(|i| is_video(i)).take(100).collect::<Vec<_>>().join(",");
            music_page("onward", &[("v", s("id")), ("tune", s("tune")), ("not", &not)])
        }
        "bringPlaylist" => bring_playlist(s("id")),
        "keepQueue" => { let q = a["queue"].clone(); keep::change("songs", |v| v["queue"] = q); ok() }
        "album" => {
            let v = ask_music("album", &[("id", s("id"))])?;
            Ok(json!({ "title": str(&v["title"]), "subtitle": str(&v["sub"]), "info": str(&v["info"]), "art": str(&v["art"]), "artist": str(&v["artist"]), "artistId": str(&v["artistId"]), "songs": songs(&v["songs"]) }))
        }
        "artist" => {
            let v = ask_music("artist", &[("id", s("id"))])?;
            let rows: Vec<Value> = list(&v["shelves"]).iter().map(|r| json!({ "title": str(&r["title"]), "cards": cards(&r["items"]) })).collect();
            Ok(json!({ "name": str(&v["name"]), "audience": str(&v["audience"]), "about": str(&v["about"]), "art": str(&v["art"]), "radioId": v["radioId"].as_str(), "shuffleId": v["shuffleId"].as_str(),
                "songs": songs(&v["songs"]), "shelves": rows }))
        }
        "lyrics" => lyrics(&a["song"]),
        "rememberSong" => if keep::quiet() { ok() } else { later_tell("mstate", json!({ "k": "recent", "item": kept_song(&a["song"]) })) },
        "likeSong" => tell("mstate", if on { json!({ "k": "likes", "item": kept_song(&a["song"]) }) } else { json!({ "k": "likes", "drop": a["song"]["id"] }) }),
        // (saved as a file of its own, apart from the videos: {song, on, kbps})
        "saveSong" => {
            let x = song(&a["song"]);
            let id = str(&x["id"]);
            if on {
                let name = crate::more::file_name(&[str(&x["artist"]), str(&x["title"])].into_iter().filter(|t| !t.is_empty()).collect::<Vec<_>>().join(" - "));
                let about = json!({ "title": x["title"], "author": x["artist"], "authorId": x["artistId"], "artist": x["artist"], "artistId": x["artistId"], "album": x["album"], "albumId": x["albumId"], "art": x["art"], "len": x["lengthSec"] });
                return engine::post_to(&engine::here(), "/api/p/yt/dl", &json!({ "id": id, "max": 0, "kbps": a["kbps"], "ext": "m4a", "name": name, "keep": true, "song": true, "meta": about }), LONG);
            }
            // one still on its way is stopped, one that is here is deleted
            let going = engine::get_from(&engine::here(), "/api/p/yt/dl/all", SHORT).unwrap_or(Value::Null);
            for j in list(&going["items"]).iter().filter(|j| yes(&j["song"]) && j["id"] == x["id"] && j["status"] != "done") {
                let _ = engine::post_to(&engine::here(), "/api/p/yt/dl/remove", &json!({ "job": j["job"] }), SHORT);
            }
            let r = engine::post_to(&engine::here(), "/api/p/yt/saved/del", &json!({ "id": id, "song": true }), LONG);
            engine::changed();
            r.or_else(|e| if e.kind == "UNAVAILABLE" { Ok(json!(true)) } else { Err(e) })
        }
        "rememberCard" => {
            let mut c = card(&a["card"]);
            c["sub"] = c["subtitle"].take();
            if keep::quiet() { ok() } else { later_tell("mstate", json!({ "k": "opened", "item": c })) }
        }
        "rememberMusicSearch" => { let q = s("q").trim(); if q.is_empty() || keep::quiet() { ok() } else { later_tell("mstate", json!({ "k": "searches", "item": { "id": q } })) } }
        "forgetMusicSearch" => tell("mstate", json!({ "k": "searches", "drop": s("q") })),
        "clearMusic" => forget_music(&library(), &["recent", "opened", "searches"]),

        // -------------------------------------------------- files
        "exportFile" => {
            let (text, name) = engine::text_from(&engine::place(), &format!("/api/p/yt/export?{}", query(&[("format", s("fmt"))])), LONG)?;
            Ok(json!({ "name": if name.is_empty() { "tubehaus.json".to_owned() } else { name }, "text": text }))
        }
        "importRead" => Ok(read_files(list(&a["files"]))),
        "importApply" => take_files(),
        _ => crate::more::call(what, a),
    }
}

/// A question asked with a body, which changes nothing.
fn tell_only(what: &str, b: &Value) -> Got<Value> { engine::post_to(&engine::place(), &format!("/api/p/yt/{what}"), b, LONG) }

/// Written in its turn: nobody waits for it.
fn later_tell(what: &'static str, b: Value) -> Got<Value> { engine::later(move || { let _ = tell(what, b); }); Ok(json!(true)) }

fn forget_taste(l: &Value) -> Got<Value> {
    tell("rec/reset", json!({}))?;
    if !list(&l["hidden"]).is_empty() { tell("hide", json!({ "ids": l["hidden"], "on": false }))?; }
    for id in l["blocked"].as_object().into_iter().flatten().map(|x| x.0) { tell("block", json!({ "id": id, "on": false }))?; }
    Ok(json!(true))
}

fn forget_music(l: &Value, kinds: &[&str]) -> Got<Value> {
    for k in kinds { for x in list(&l["music"][*k]) { tell("mstate", json!({ "k": k, "drop": x["id"] }))?; } }
    Ok(json!(true))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_searchs_code_as_names() {
        let mut o = crate::screens::SearchOpts::default();
        assert_eq!(o.params(), None);
        (o.sort, o.kind, o.date, o.live) = (3, 1, 3, true);
        assert_eq!(filters(&o.params().unwrap()), [("sort", "views".to_owned()), ("date", "week".into()), ("type", "video".into()), ("features", "live".into())]);
        let o = crate::screens::SearchOpts { kind: 9, ..Default::default() };
        assert_eq!(filters(&o.params().unwrap()), [("type", "short".to_owned())]);
    }

    #[test]
    fn chapters_of_a_description() {
        let c = chapters("Hi\n0:00 Start\n1:05 - Middle: one\n[1:02:03] End\nbye 5", 4000);
        assert_eq!(c.iter().map(|c| (int(&c["startMs"]), str(&c["title"]))).collect::<Vec<_>>(), [(0, "Start"), (65_000, "Middle: one"), (3_723_000, "End")]);
        assert_eq!(chapters("Start 0:00\nTwo 0:10\nThree 0:20", 0).len(), 3);
        assert!(chapters("0:00 a\n0:10 b", 100).is_empty() && chapters("0:00 a\n0:20 b\n0:10 c", 100).is_empty());
    }

    #[test]
    fn both_ways_a_video_is_written() {
        let a = video(&json!({ "type": "video", "videoId": "dQw4w9WgXcQ", "authorId": "UC1", "lengthSeconds": 5, "viewCount": 7, "liveNow": true }));
        let b = video(&json!({ "id": "dQw4w9WgXcQ", "authorId": "UC1", "len": 5, "views": 7, "live": true }));
        for k in ["id", "channelId", "lengthSec", "views", "live"] { assert_eq!(a[k], b[k], "{k}"); }
    }

    #[test]
    fn a_picture_over_the_bar() {
        let spec = json!({ "templateUrl": "https://i.ytimg.com/sb/x/M$M.jpg?sigh=a", "width": 160, "height": 90, "count": 60, "interval": 2000, "storyboardWidth": 5, "storyboardHeight": 5 }).to_string();
        let b = board(&spec, 62_000, 120_000);
        assert_eq!((str(&b["url"]), int(&b["col"]), int(&b["row"])), ("https://i.ytimg.com/sb/x/M1.jpg?sigh=a", 1, 1));
        assert!(board("x", 0, 0).is_null());
    }

    #[test]
    fn a_saved_video_is_one_file() {
        let k = json!({ "id": "dQw4w9WgXcQ", "title": "T", "author": "A", "len": 60, "height": 720, "file": "dQw4w9WgXcQ.mp4" });
        let s = from_file("dQw4w9WgXcQ", &k, &Value::Null);
        assert_eq!((int(&s["video"][0]["height"]), str(&s["title"]), int(&s["lengthSec"]), list(&s["captions"]).len()), (720, "T", 60, 0));
        assert!(str(&s["video"][0]["url"]).ends_with("/api/p/yt/saved/file?id=dQw4w9WgXcQ"));
    }

    #[test]
    fn a_page_of_the_music_mode() {
        let mut v = json!({ "open": true, "next": "1.x", "shelves": [{ "title": "Trending", "kind": "songs", "cards": [], "more": null,
            "songs": [{ "id": "dQw4w9WgXcQ", "title": "T", "len": 5, "place": 1, "plays": "2M views" }, { "id": "no" }] }] });
        music_parts(&mut v);
        let s = &v["shelves"][0];
        assert_eq!((list(&s["songs"]).len(), int(&s["songs"][0]["lengthSec"]), int(&s["songs"][0]["place"]), str(&s["title"]), str(&v["next"])), (1, 5, 1, "Trending", "1.x"));
        let mut v = json!({ "mixes": [{ "id": "super", "songs": [{ "id": "dQw4w9WgXcQ", "len": 7 }] }] });
        music_parts(&mut v);
        assert_eq!(int(&v["mixes"][0]["songs"][0]["lengthSec"]), 7);
    }

    #[test]
    fn a_later_time_is_no_change() {
        let l = |t: i64, sec: i64| json!({ "hist": [1], "pos": { "a": [sec, 9, t] } });
        assert!(same_library(&l(1, 5), &l(2, 5)));
        assert!(!same_library(&l(1, 5), &l(1, 6)) && !same_library(&l(1, 5), &json!({ "hist": [1] })));
    }

    #[test]
    fn streams_come_through_here() {
        assert!(stream_at("https://rr1---sn-x.googlevideo.com/videoplayback?a=1&itag=2").ends_with("/companion/videoplayback?a=1&itag=2&host=rr1---sn-x.googlevideo.com"));
        assert_eq!(stream_at("https://example.com/x"), "https://example.com/x");
    }
}
