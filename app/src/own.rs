//! This program's own answers, at the addresses the pages ask a TubeHaus server (`/api/p/…`): the library, Home, the Music
//! tab, saving, casting, translation, pictures. What YouTube itself says is `youtube`'s.
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::Duration;

use bytes::Bytes;
use hyper::StatusCode;
use hyper::header::{CACHE_CONTROL, CONTENT_DISPOSITION, CONTENT_TYPE, HeaderName, HeaderValue};
use serde_json::{Value, json};

use crate::deliver::{Deliver, Side};
use crate::desk::Desk;
use crate::disk;
use crate::library::bring::{Found, MOST, join};
use crate::library::feed::Feed;
use crate::library::{Library, complete, meta, out, write, yes};
use crate::log::log;
use crate::music::Music;
use crate::music::hold::Hold;
use crate::pictures::{Picture, Pictures};
use crate::pipe::{Pipe, at_home};
use crate::place::Place;
use crate::rooms::Rooms;
use crate::save::Saver;
use crate::save::kept::Kept;
use crate::say::Say;
use crate::serve::{Answer, full, json as answer, plain, to};
use crate::taste::Taste;
use crate::youtube::tree::{is_video, str};
use crate::youtube::{Asked, YouTube, asked};

/// Videos whose titles are looked up after an import, and failures in a row before that is left.
const TITLES: usize = 500;
const LOST: u32 = 10;

pub struct Own {
    folder: PathBuf,
    library: Arc<Library>,
    feed: Arc<Feed>,
    taste: Arc<Taste>,
    music: Arc<Music>,
    hold: Arc<Hold>,
    say: Arc<Say>,
    saver: Arc<Saver>,
    rooms: Rooms,
    pictures: Pictures,
    youtube: Arc<YouTube>,
    pipe: Arc<Pipe>,
    deliver: Arc<Deliver>,
    pub desk: Arc<Desk>,
}

fn value((status, v): (u16, Value)) -> Answer { answer(StatusCode::from_u16(status).unwrap_or(StatusCode::BAD_GATEWAY), v.to_string()) }

fn no(status: u16, says: &str) -> Answer { value((status, json!({ "error": says }))) }

/// `a` with more said about it.
fn with(mut a: Answer, all: &[(HeaderName, &str)]) -> Answer {
    for (k, v) in all { if let Ok(v) = HeaderValue::from_str(v) { a.headers_mut().insert(k.clone(), v); } }
    a
}

fn typed(b: impl Into<Bytes>, kind: &str, keep: &str) -> Answer { with(Answer::new(full(b)), &[(CONTENT_TYPE, kind), (CACHE_CONTROL, keep)]) }

/// A file to be saved under `name`.
fn attached(a: Answer, name: &str) -> Answer {
    let name: String = percent_encoding::utf8_percent_encode(name, percent_encoding::NON_ALPHANUMERIC).collect();
    with(a, &[(CONTENT_DISPOSITION, format!("attachment; filename*=UTF-8''{name}").as_str())])
}

fn picture(p: Result<Picture, u16>, keep: &str) -> Answer {
    match p {
        Ok((kind, b)) => typed(b, &kind, keep),
        Err(status) => with(plain(StatusCode::from_u16(status).unwrap_or(StatusCode::BAD_GATEWAY)), &[(CACHE_CONTROL, "public, max-age=600")]),
    }
}

/// `<id>` of `/api/p/…/<id>.vtt`.
fn named<'a>(what: &'a str, folder: &str, end: &str) -> Option<&'a str> { what.strip_prefix(folder)?.strip_suffix(end).filter(|id| is_video(id)) }

const WEEK: &str = "public, max-age=604800";
const DAY: &str = "private, max-age=86400";

impl Own {
    pub fn new(place: &Place, deliver: Arc<Deliver>, pipe: Arc<Pipe>, youtube: Arc<YouTube>, desk: Arc<Desk>) -> Arc<Self> {
        let (folder, http) = (place.data.join("library"), deliver.http.clone());
        let library = Arc::new(Library::open(&folder));
        let feed = Feed::new(&folder, library.clone(), youtube.clone(), http.clone(), desk.clone());
        let kept = Kept::new(folder.join("saved"), youtube.clone(), http.clone());
        let saver = Saver::new(place.data.join("saves"), kept, youtube.clone(), pipe.clone(), deliver.clone(), desk.clone());
        Arc::new(Self {
            hold: Hold::new(place.data.join("songs"), youtube.clone(), saver.clone()),
            taste: Taste::new(&folder, library.clone(), feed.clone(), youtube.clone()),
            music: Music::new(youtube.clone(), http.clone()),
            say: Say::new(&folder, http.clone(), youtube.clone()),
            saver,
            rooms: Rooms::default(),
            pictures: Pictures::new(http),
            folder, library, feed, youtube, pipe, deliver, desk,
        })
    }

    /// What goes on beside the window, for as long as it is open.
    pub async fn run(self: Arc<Self>) {
        self.bring_over(place_until_now()).await;
        tokio::spawn(self.desk.clone().run(self.youtube.clone()));
        // what the last run didn't get done
        self.saver.next();
        tokio::spawn(self.hold.clone().run());
        tokio::spawn(self.saver.clone().sweep());
        tokio::spawn(self.saver.kept.clone().run());
        self.feed.clone().run().await;
    }

    // ------------------------------------------------------------------ GET

    /// `what`: the path. `range`: the bytes asked for. None: not one of these.
    pub async fn get(self: &Arc<Self>, what: &str, query: &str, range: Option<&str>) -> Option<Answer> {
        let q: Asked = url::form_urlencoded::parse(query.as_bytes()).into_owned().collect();
        if what.starts_with("/vi/") || what.starts_with("/vi_webp/") || what.starts_with("/ggpht/") || what.starts_with("/sb/") {
            return Some(self.thumbnail(what, query).await);
        }
        if let Some(id) = what.strip_prefix("/companion").unwrap_or(what).strip_prefix("/api/v1/captions/") { return Some(self.captions(id, &q).await); }
        if let Some(id) = what.strip_prefix("/api/manifest/dash/id/") { return Some(self.dash(id).await); }
        if what == "/latest_version" { return Some(self.stream(&q, range).await); }
        let what = what.strip_prefix("/api/p/")?;
        if let Some(what) = what.strip_prefix("yt/") { return self.library_get(what, &q, range).await; }
        if let Some(id) = what.strip_prefix("song/") { return Some(self.hold.send(id, asked(&q, "q"), range).await); }
        Some(match what {
            "songs/held" => value((200, self.hold.held())),
            "songs/ready" => value((200, self.hold.ready(asked(&q, "id"), asked(&q, "q")).await)),
            "health" => value((200, health())),
            "desk" => value((200, self.desk.said())),
            "auth/me" => value((200, json!({
                "accounts": false, "user": null, "guests": false, "sso_linked": false, "sso": null, "passwords": true, "invite_only": false, "code_sign_in": false,
                "library_on_server": false, "library_locked": false, "settings": null,
            }))),
            "plog" => { self.played(&q); plain(StatusCode::NO_CONTENT) }
            _ => {
                if let Some(id) = named(what, "dash/", ".mpd") { return Some(self.dash(id).await); }
                if let Some(id) = named(what, "sub/", ".vtt") { return Some(self.translated(id, &q).await); }
                if let Some(id) = named(what, "cap/", ".vtt") { return Some(self.own_words(id, &q).await); }
                return self.live(what.strip_prefix("live/")?, q).await;
            }
        })
    }

    async fn library_get(self: &Arc<Self>, what: &str, q: &Asked, range: Option<&str>) -> Option<Answer> {
        if let Some(a) = self.rooms.get(what, q).await { return Some(value(a)); }
        if let Some(what) = what.strip_prefix("music/") {
            if matches!(what, "front" | "explore" | "suggest" | "related" | "mixes") { return Some(value(self.music.shelves(what, q, &self.library).await)); }
            if what != "img" { return Some(value(self.music.answer(what, q).await)); }
            return Some(picture(self.music.picture(asked(q, "u")).await.ok_or(404), WEEK));
        }
        let kept = &self.saver.kept;
        Some(match what {
            "feed" => value((200, self.feed.page())),
            "lib" => { let mut all = if asked(q, "all") == "1" { self.library.whole() } else { self.library.all() }; all["rec"] = self.taste.switches(); value((200, all)) }
            "home" => value(self.taste.home(q).await),
            "shorts/next" => value(self.taste.next_shorts(q).await),
            "rec" => value(self.taste.said()),
            "topic" => { let s = self.youtube.topic(q).await; answer(StatusCode::from_u16(s.status).unwrap_or(StatusCode::BAD_GATEWAY), s.body) }
            "heat" => match self.youtube.heat(asked(q, "v")).await { Some(b) => answer(StatusCode::OK, b), None => no(400, "bad id") },
            "dathumb" => picture(self.pictures.moment(q).await, WEEK),
            "export" => self.export(asked(q, "format"), None),
            "saved" => value((200, kept.all())),
            "saved/file" => match kept.file(asked(q, "id")) { Some((at, kind)) => sent(&at, kind, range).await, None => no(404, "Not kept on this computer") },
            "saved/song" => match kept.song(asked(q, "id")) { Some((at, kind)) => sent(&at, kind, range).await, None => no(404, "Not kept on this computer") },
            "saved/avatar" => match kept.picture(asked(q, "id"), true) { Some(at) => sent(&at, "image/jpeg", None).await, None => plain(StatusCode::NOT_FOUND) },
            "dl" => value((200, self.saver.status(asked(q, "job")))),
            "dl/all" => value((200, self.saver.all())),
            "dl/file" => match self.saver.file(asked(q, "job")) { Some((at, name)) => attached(sent(&at, kind(&at), range).await, &name), None => no(404, "Not ready yet") },
            _ => return self.library.get(what, q).map(value),
        })
    }

    /// The answer for a kept video YouTube doesn't give one for.
    pub fn kept(&self, id: &str) -> Option<Bytes> { self.saver.kept.answer(id) }

    /// A picture kept with a video; a small one straight from YouTube (a browser opens only six connections to one address,
    /// and a page of pictures held them all while the video waited); any other through here: the biggest isn't there for
    /// every video, and the page has to hear that.
    async fn thumbnail(&self, path: &str, query: &str) -> Answer {
        let mut parts = path.split('/').skip(1);
        if let (Some("vi" | "vi_webp"), Some(id), Some(name)) = (parts.next(), parts.next(), parts.next()) {
            if let Some(at) = self.saver.kept.picture(id, false) { return with(sent(&at, "image/jpeg", None).await, &[(CACHE_CONTROL, DAY)]); }
            // (through a proxy everything goes the same way, which the engine's own requests don't on every system)
            if small(id, name) && crate::net::way().proxy.is_none() { return to(&format!("https://i.ytimg.com{path}"), DAY); }
        }
        let whole = if query.is_empty() { path.to_owned() } else { format!("{path}?{query}") };
        match self.pictures.youtube(&whole).await { Some(p) => picture(p, DAY), None => plain(StatusCode::NOT_FOUND) }
    }

    async fn dash(&self, id: &str) -> Answer {
        match self.youtube.dash(id).await { Some(l) => typed(l, "application/dash+xml", "no-cache"), None => no(502, "Couldn't make the stream list") }
    }

    /// Which captions there are; with ?label= or ?lang= one of them, with ?tlang= in another language.
    async fn captions(&self, id: &str, q: &Asked) -> Answer {
        let (label, lang) = (asked(q, "label"), asked(q, "lang"));
        let got = if label.is_empty() && lang.is_empty() {
            return match self.youtube.tracks(id).await {
                Ok(t) => value((200, json!({ "captions": t.iter().map(|c| c.said(id)).collect::<Vec<_>>() }))),
                Err(e) => no(502, &e),
            };
        } else if asked(q, "tlang").is_empty() {
            self.youtube.caption(id, label, lang).await.map(Bytes::from)
        } else {
            self.say.captions(id, asked(q, "tlang"), false).await.map(|c| c.0)
        };
        match got { Ok(b) => typed(b, "text/vtt; charset=utf-8", "private, max-age=3600"), Err(e) => no(502, &e) }
    }

    /// One in the video's own language, made by people or (?auto=1) by YouTube.
    async fn own_words(&self, id: &str, q: &Asked) -> Answer {
        let (lang, auto) = (Some(asked(q, "lang")).filter(|l| !l.is_empty()).unwrap_or("en"), asked(q, "auto") == "1");
        let got = async {
            let all = self.youtube.tracks(id).await?;
            let c = all.iter().find(|c| c.lang == lang && (c.kind == "asr") == auto).ok_or("No such caption track")?;
            self.youtube.caption(id, &c.label, "").await
        };
        match got.await { Ok(b) => typed(b, "text/vtt; charset=utf-8", DAY), Err(e) => no(502, &e) }
    }

    /// Translated here. ?part=1: what there is so far, and whether to ask again.
    async fn translated(&self, id: &str, q: &Asked) -> Answer {
        let tl = Some(asked(q, "tl")).filter(|l| !l.is_empty()).unwrap_or("en");
        match self.say.captions(id, tl, asked(q, "part") == "1").await {
            Ok((b, done)) => with(typed(b, "text/vtt; charset=utf-8", if done { DAY } else { "no-store" }), &[(HeaderName::from_static("x-sub-done"), if done { "1" } else { "0" })]),
            Err(e) => no(502, &e),
        }
    }

    /// One stream, by its itag. With a title it is saved as a file.
    async fn stream(&self, q: &Asked, range: Option<&str>) -> Answer {
        let (id, itag, title) = (asked(q, "id"), asked(q, "itag"), asked(q, "title"));
        let at = match self.youtube.stream(id, itag, "").await { Ok(u) => u, Err(e) => return no(502, &format!("Couldn't get the video URL: {e}")) };
        // (its address holds for hours only)
        if title.is_empty() { return to(&at_home(&at), "no-store"); }
        let a = match at.strip_prefix("/companion/sabr?") {
            Some(s) => self.deliver.track(s, range, Side::Save).await,
            None => self.pipe.send(at, range, self.youtube.addresses()).await,
        };
        if a.status().is_success() { with(attached(a, title), &[(CONTENT_TYPE, "application/octet-stream")]) } else { a }
    }

    /// <id>.m3u8, and what that names: sabr/<part>?v=…
    async fn live(&self, what: &str, mut q: Asked) -> Option<Answer> {
        if what.ends_with("/cc.json") { return Some(value((200, json!({ "status": "off", "lag": null, "cues": {} })))); }
        if let Some(part) = what.strip_prefix("sabr/") { return Some(self.deliver.live(part, &q).await); }
        let id = what.strip_suffix(".m3u8").filter(|id| is_video(id))?;
        q.insert("v".into(), id.to_owned());
        Some(self.deliver.live("master.m3u8", &q).await)
    }

    /// The player says how it went.
    fn played(&self, q: &Asked) {
        let mut all: Vec<String> = q.iter().map(|(k, v)| format!("{}={}", clean(k, 30), clean(v, 120))).collect();
        all.sort();
        all.truncate(20);
        log!("[player] {}", all.join(" "));
    }

    fn export(&self, format: &str, lib: Option<Value>) -> Answer {
        // (a library the page sends is written out as it is)
        let f = match lib { Some(l) => out::file(format, &complete(l), Value::Null), None => { let learned = self.taste.all(); out::file(format, &self.library.state(), learned) } };
        with(typed(f.body, f.kind, "no-store"), &[(CONTENT_DISPOSITION, format!("attachment; filename=\"{}\"", f.name).as_str())])
    }

    // ------------------------------------------------------------------ POST

    pub async fn post(self: &Arc<Self>, what: &str, mut b: Value) -> Answer {
        if !b.is_object() { b = json!({}); }
        if what == "/api/p/plog" { return plain(StatusCode::NO_CONTENT); }
        if what == "/api/p/stat/play" { return value((200, json!({ "ok": true }))); }
        if let Some(d) = what.strip_prefix("/api/p/").filter(|w| *w == "desk" || w.starts_with("desk/")) {
            return self.desk.post(d, &b, &self.youtube).await.map_or_else(|| no(404, "not found"), value);
        }
        match what {
            "/api/p/songs/ahead" => return value((200, self.hold.ahead(&b).await)),
            "/api/p/songs/again" => return value((200, self.hold.again(str(&b["id"])))),
            _ => {}
        }
        let Some(what) = what.strip_prefix("/api/p/yt/") else { return no(404, "not found") };
        if let Some(a) = self.rooms.post(what, &b) { return value(a); }
        if let Some(a) = self.saver.told(what, &b) { return value(a); }
        if let Some(d) = self.library.post(what, &b) {
            self.feed.after(d.then);
            return value((d.status, d.body));
        }
        value(match what {
            "export" => { let lib = b["lib"].is_object().then(|| b["lib"].take()); return self.export(str(&b["format"]), lib); }
            "import" => self.import(b).await,
            "dl" => self.saver.start(&b),
            "saved/del" => self.saver.kept.remove(str(&b["id"]), yes(&b["song"])),
            "shorts/sig" => self.taste.short(&b),
            "rec" => self.taste.switch(&b),
            "rec/sig" => self.taste.signal(&b),
            "rec/merge" => self.taste.merge(&b),
            "rec/reset" | "shorts/reset" => self.taste.reset(),
            "tr" => self.say.say(&b).await,
            _ => return no(404, "not found"),
        })
    }

    /// {name, text, dry}: another app's file, taken in. `dry`: only what is in it.
    async fn import(self: &Arc<Self>, mut b: Value) -> (u16, Value) {
        let no = |status, says: &str| (status, json!({ "error": says }));
        let Value::String(text) = b["text"].take() else { return no(400, "Couldn't find anything to import in this file") };
        if text.len() > MOST { return no(413, "This file is too big"); }
        let name = str(&b["name"]).to_owned();
        let Ok(found) = tokio::task::spawn_blocking(move || Found::read(&text, &name)).await else { return no(400, "Couldn't find anything to import in this file") };
        if found.empty() { return no(400, "Couldn't find anything to import in this file"); }
        if yes(&b["dry"]) { return (200, found.said()); }
        (200, self.take(found))
    }

    /// Into the library. What was new.
    fn take(self: &Arc<Self>, mut found: Found) -> Value {
        self.taste.restore(&found.shorts.take());
        let (new, mut bare) = self.library.change(|d| join(d, found));
        bare.truncate(TITLES);
        let (me, subs) = (self.clone(), new["subs"] != 0);
        tokio::spawn(async move {
            if subs { me.feed.refresh().await; }
            me.titles(bare).await;
        });
        new
    }

    /// Videos that came without a title get theirs, one after another.
    async fn titles(&self, ids: Vec<String>) {
        let (mut lost, all) = (0, ids.len());
        let mut got: Vec<Value> = Vec::new();
        for (i, id) in ids.into_iter().enumerate() {
            let (status, v) = self.youtube.read(&format!("/api/v1/videos/{id}"), "fields=title,author,authorId,lengthSeconds,viewCount,published").await;
            let m = (status == 200).then(|| meta(&json!({
                "id": id, "title": v["title"], "author": v["author"], "authorId": v["authorId"], "len": v["lengthSeconds"], "views": v["viewCount"], "published": v["published"],
            }))).flatten();
            match m { Some(m) => { got.push(m); lost = 0; } None => lost += 1 }
            if got.len() >= 25 || i + 1 == all || lost >= LOST { self.library.change(|d| fill(d, &std::mem::take(&mut got))); }
            // (YouTube doesn't want to be asked now)
            if lost >= LOST { return; }
            tokio::time::sleep(Duration::from_millis(500)).await;
        }
    }

    /// The first start: the subscriptions, history, playlists and likes of the app until now are copied in. Its file is only
    /// read, so that one goes on as it was. Once, whatever comes of it.
    async fn bring_over(self: &Arc<Self>, from: PathBuf) {
        let done = self.folder.join("brought-over");
        if done.exists() { return; }
        let mut said = "nothing there".to_owned();
        if let Ok(b) = tokio::fs::read(from.join("library.json")).await {
            said = match serde_json::from_slice::<Value>(&b) {
                Ok(mut lib) if lib.is_object() => {
                    (lib["format"], lib["version"]) = ("tubehaus-backup".into(), 1.into());
                    let found = Found::read(&lib.to_string(), "library.json");
                    if found.empty() { "nothing in it".into() } else { self.take(found).to_string() }
                }
                _ => "it can't be read".into(),
            };
        }
        log!("[library] of the app until now: {said}");
        if let Err(e) = write(&done, said.as_bytes()) { log!("[library] {e}"); }
    }
}

/// The titles into every entry that has none.
fn fill(d: &mut crate::library::State, got: &[Value]) {
    if got.is_empty() { return; }
    let into = |l: &mut Value| for x in l.as_array_mut().into_iter().flatten().filter(|x| str(&x["title"]).is_empty()) {
        let Some(m) = got.iter().find(|m| m["id"] == x["id"]) else { continue };
        for (k, v) in m.as_object().into_iter().flatten() { if yes(v) { x[k.as_str()] = v.clone(); } }
    };
    for k in ["hist", "wl", "likes"] { if let Some(l) = d.get_mut(k) { into(l); } }
    for p in d.get_mut("playlists").and_then(Value::as_object_mut).into_iter().flat_map(|p| p.values_mut()) { into(&mut p["items"]); }
}

/// Where the TubeHaus app this one follows keeps its library.
fn place_until_now() -> PathBuf {
    let var = |k: &str| std::env::var_os(k).map(PathBuf::from);
    let user = var("HOME").or_else(|| var("USERPROFILE")).unwrap_or_default();
    let base = if cfg!(target_os = "macos") { user.join("Library/Application Support") } else { var("APPDATA").or_else(|| var("XDG_CONFIG_HOME")).unwrap_or_else(|| user.join(".config")) };
    base.join("TubeHaus")
}

fn clean(s: &str, most: usize) -> String { s.chars().take(most).map(|c| if c.is_control() { ' ' } else { c }).collect() }

fn small(id: &str, file: &str) -> bool {
    let word = |s: &str| !s.is_empty() && s.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'_');
    is_video(id) && file.rsplit_once('.').is_some_and(|(n, e)| word(n) && matches!(e, "jpg" | "webp") && !n.starts_with("maxres"))
}

fn kind(at: &Path) -> &'static str { match at.extension().and_then(|e| e.to_str()) { Some("webm") => "video/webm", Some("m4a") => "audio/mp4", _ => "video/mp4" } }

async fn sent(at: &Path, kind: &'static str, range: Option<&str>) -> Answer { disk::send(at, kind, range).await.unwrap_or_else(|| plain(StatusCode::NOT_FOUND)) }

/// What the page asks a server about itself.
fn health() -> Value {
    json!({
        "ok": true, "worker": null, "live_captions": false, "live_caption_engines": [], "public": false, "max_height": null, "accounts": false, "name": null, "logo": null,
        "links": [], "defaults": null, "sso": null, "app_sign_in": false, "guests": false, "invite_only": false, "keep_on_server": true, "library_on_server": false,
        "version": env!("CARGO_PKG_VERSION"), "music_likes_max": 5000, "setup": false, "egress": null, "load": null, "stream_servers": [],
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn small_pictures_come_from_youtube() {
        assert!(small("dQw4w9WgXcQ", "mqdefault.jpg") && small("dQw4w9WgXcQ", "hq720.webp"));
        for (id, f) in [("dQw4w9WgXcQ", "maxres.jpg"), ("short", "mqdefault.jpg"), ("dQw4w9WgXcQ", "a.js"), ("dQw4w9WgXcQ", "..jpg")] { assert!(!small(id, f), "{id} {f}"); }
    }

    #[test]
    fn files_are_named_after_their_video() {
        assert_eq!(named("sub/dQw4w9WgXcQ.vtt", "sub/", ".vtt"), Some("dQw4w9WgXcQ"));
        assert_eq!(named("sub/../x.vtt", "sub/", ".vtt"), None);
        let a = attached(Answer::new(full("")), "가 \"x\".mp4");
        assert_eq!(a.headers()[CONTENT_DISPOSITION], "attachment; filename*=UTF-8''%EA%B0%80%20%22x%22%2Emp4");
    }

    #[test]
    fn titles_only_where_there_are_none() {
        let x = |t: &str| json!({ "id": "dQw4w9WgXcQ", "title": t, "at": 5 });
        let mut d = complete(json!({ "hist": [x("")], "likes": [x("Own")], "playlists": { "HP0": { "title": "a", "items": [x("")] } } }));
        fill(&mut d, &[json!({ "id": "dQw4w9WgXcQ", "title": "New", "len": 7, "views": 0 })]);
        assert_eq!((&d["hist"][0]["title"], &d["hist"][0]["at"], &d["likes"][0]["title"], &d["playlists"]["HP0"]["items"][0]["len"]), (&json!("New"), &json!(5), &json!("Own"), &json!(7)));
    }
}
