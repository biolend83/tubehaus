//! Videos that stay on this computer: one file each in library/saved, listed in index.json as the server lists them. What
//! the watch page shows of one is kept beside it, so it opens when YouTube no longer has it, or can't be reached.
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use std::time::{Duration, Instant, UNIX_EPOCH};

use bytes::Bytes;
use serde_json::{Map, Value, json};
use tokio::sync::Notify;

use super::Bad;
use crate::library::{read, whole, write};
use crate::log::log;
use crate::youtube::YouTube;
use crate::youtube::tree::{https, is_video, list, str};
use crate::youtube::words::now;

/// They may fill this much.
const MOST: i64 = 50_000_000_000;
/// Of a video's answer: what holds for some hours only, or is asked for again.
const PASSING: [&str; 13] = [
    "adaptiveFormats", "formatStreams", "captions", "hlsUrl", "dashUrl", "recommendedVideos", "recommendedLists", "relatedContinuation", "storyboards", "chatToken",
    "videoThumbnails", "authorThumbnails", "partial",
];
/// Beside a video: its details, its picture, its channel's picture.
const BESIDE: [&str; 3] = ["json", "jpg", "ch.jpg"];
/// A song of the music tab is kept under its id and this: the same id may be kept as a video too.
const SONG: &str = ".song";

fn name_of(id: &str, song: bool) -> String { if song { format!("{id}{SONG}") } else { id.to_owned() } }

pub struct Kept { folder: PathBuf, index: Mutex<Map<String, Value>>, new: Notify, youtube: Arc<YouTube>, http: reqwest::Client }

/// The list, from what lies in the folder: for when the list itself can't be read.
fn found(folder: &Path) -> Map<String, Value> {
    let mut all = Map::new();
    for f in std::fs::read_dir(folder).into_iter().flatten().flatten() {
        let name = f.file_name().to_string_lossy().into_owned();
        if let Some(id) = name.strip_suffix(".song.m4a").filter(|i| is_video(i)) {
            all.insert(name_of(id, true), json!({ "id": id, "title": id, "artist": "", "song": true, "len": 0, "file": name, "size": f.metadata().map_or(0, |m| m.len()), "at": now() }));
            continue;
        }
        let Some((id, "mp4" | "webm")) = name.split_once('.') else { continue };
        let Some(m) = f.metadata().ok().filter(|_| is_video(id)) else { continue };
        let d = read(&folder.join(format!("{id}.json")));
        let title = Some(str(&d["title"])).filter(|t| !t.is_empty()).unwrap_or(id);
        let at = m.modified().ok().and_then(|t| t.duration_since(UNIX_EPOCH).ok()).map_or(0, |d| d.as_secs());
        all.insert(id.to_owned(), json!({
            "title": title, "author": str(&d["author"]), "authorId": str(&d["authorId"]), "len": whole(&d["lengthSeconds"]), "height": 0, "by": "",
            "id": id, "file": name, "size": m.len(), "at": at,
        }));
    }
    all
}

fn size_of(all: &Map<String, Value>) -> i64 { all.values().map(|v| whole(&v["size"])).sum() }

impl Kept {
    pub fn new(folder: PathBuf, youtube: Arc<YouTube>, http: reqwest::Client) -> Arc<Self> {
        let list = folder.join("index.json");
        let was = list.exists();
        let index = read(&list).as_object().cloned().unwrap_or_else(|| if was { found(&folder) } else { Map::new() });
        Arc::new(Self { folder, index: Mutex::new(index), new: Notify::new(), youtube, http })
    }

    fn index(&self) -> MutexGuard<'_, Map<String, Value>> { self.index.lock().unwrap_or_else(PoisonError::into_inner) }

    fn beside(&self, id: &str, what: &str) -> PathBuf { self.folder.join(format!("{id}.{what}")) }

    fn put(&self, index: &Map<String, Value>) -> std::io::Result<()> { write(&self.folder.join("index.json"), Value::Object(index.clone()).to_string().as_bytes()) }

    pub fn is_full(&self) -> bool { size_of(&self.index()) >= MOST }

    /// A finished file stays: the same file under a second name where the disk can, else a copy.
    pub fn add(&self, id: &str, file: &Path, ext: &str, mut about: Value) -> Result<(), Bad> {
        std::fs::create_dir_all(&self.folder)?;
        let song = about["song"] == true;
        let key = name_of(id, song);
        let (name, new) = (format!("{key}.{ext}"), self.beside(&key, "part"));
        let _ = std::fs::remove_file(&new);
        if std::fs::hard_link(file, &new).is_err() { std::fs::copy(file, &new)?; }
        let mut index = self.index();
        std::fs::rename(&new, self.folder.join(&name))?;
        let old = index.get(&key).map(|v| str(&v["file"]).to_owned()).filter(|f| !f.is_empty() && *f != name);
        if let Some(o) = old.as_deref().and_then(|f| Path::new(f).file_name()) { let _ = std::fs::remove_file(self.folder.join(o)); }
        about["id"] = id.into();
        about["file"] = name.clone().into();
        about["size"] = std::fs::metadata(self.folder.join(&name))?.len().into();
        about["at"] = now().into();
        index.insert(key, about);
        self.put(&index)?;
        self.new.notify_one();
        Ok(())
    }

    pub fn all(&self) -> Value {
        let index = self.index();
        // (a file deleted outside is no longer kept: it isn't shown, and the list forgets it at the next change)
        let mut all: Vec<&Value> = index.values().filter(|v| Path::new(str(&v["file"])).file_name().is_some_and(|f| self.folder.join(f).is_file())).collect();
        all.sort_by_key(|v| -whole(&v["at"]));
        let of = |v: &Value, keys: &[&str]| -> Value { keys.iter().map(|k| ((*k).to_owned(), v[*k].clone())).collect::<Map<_, _>>().into() };
        let (songs, videos): (Vec<&Value>, Vec<&Value>) = all.into_iter().partition(|v| v["song"] == true);
        let items: Vec<Value> = videos.into_iter().map(|v| of(v, &["id", "title", "author", "authorId", "len", "height", "size", "at", "by", "file"])).collect();
        let songs: Vec<Value> = songs.into_iter().map(|v| of(v, &["id", "title", "artist", "artistId", "album", "albumId", "art", "len", "size", "at"])).collect();
        json!({ "items": items, "songs": songs, "used": size_of(&index), "max": MOST })
    }

    pub fn remove(&self, id: &str, song: bool) -> (u16, Value) {
        if !is_video(id) { return (400, json!({ "error": "Bad request" })); }
        let id = &name_of(id, song);
        let mut index = self.index();
        let Some((file, _)) = self.at(&index, id) else { return (404, json!({ "error": "Not kept on this computer" })) };
        if let Err(e) = std::fs::remove_file(&file) && file.is_file() { return (500, json!({ "error": format!("It couldn't be deleted: {e}") })); }
        index.shift_remove(id);
        for b in BESIDE { let _ = std::fs::remove_file(self.beside(id, b)); }
        if let Err(e) = self.put(&index) { log!("[saved] {id}: {e}"); }
        (200, json!({ "ok": true }))
    }

    fn at(&self, index: &Map<String, Value>, id: &str) -> Option<(PathBuf, &'static str)> {
        let name = Path::new(str(&index.get(id)?["file"])).file_name()?.to_owned();
        let kind = match name.to_string_lossy().rsplit('.').next() { Some("webm") => "video/webm", Some("m4a") => "audio/mp4", _ => "video/mp4" };
        Some((self.folder.join(name), kind))
    }

    /// A kept video's file, and what kind it is.
    pub fn file(&self, id: &str) -> Option<(PathBuf, &'static str)> { let i = self.index(); self.at(&i, id).filter(|f| f.0.is_file()) }

    /// A kept song's file.
    pub fn song(&self, id: &str) -> Option<(PathBuf, &'static str)> { self.file(&name_of(id, true)) }

    /// Its picture (`face`: its channel's), when it is kept.
    pub fn picture(&self, id: &str, face: bool) -> Option<PathBuf> {
        if !self.index().contains_key(id) { return None; }
        Some(self.beside(id, if face { "ch.jpg" } else { "jpg" })).filter(|f| f.is_file())
    }

    /// The answer for a kept video that YouTube doesn't give one for: its details as they were, and no streams (the page
    /// plays the kept file).
    pub fn answer(&self, id: &str) -> Option<Bytes> {
        self.file(id)?;
        let v = self.index().get(id)?.clone();
        let or = |a: &str, b: &str| if a.is_empty() { b.to_owned() } else { a.to_owned() };
        let mut out = json!({
            "type": "video", "videoId": id, "title": or(str(&v["title"]), id), "author": str(&v["author"]), "authorId": str(&v["authorId"]), "lengthSeconds": whole(&v["len"]),
            "description": "", "descriptionHtml": "", "viewCount": 0, "likeCount": 0, "published": 0, "keywords": [], "liveNow": false, "isUpcoming": false,
        });
        for (k, x) in read(&self.beside(id, "json")).as_object().into_iter().flatten() { out[k.as_str()] = x.clone(); }
        for k in ["adaptiveFormats", "formatStreams", "captions", "recommendedVideos", "storyboards", "videoThumbnails", "authorThumbnails"] { out[k] = json!([]); }
        if self.picture(id, true).is_some() { out["authorThumbnails"] = json!([{ "url": format!("/api/p/yt/saved/avatar?id={id}"), "width": 176, "height": 176 }]); }
        out["keptOnly"] = true.into();
        Some(out.to_string().into())
    }

    pub(super) async fn fetch(&self, url: &str) -> Option<Bytes> {
        let r = self.http.get(url).timeout(Duration::from_secs(20)).send().await.ok()?;
        if !r.status().is_success() { return None; }
        r.bytes().await.ok().filter(|b| !b.is_empty())
    }

    /// Puts a kept video's details and pictures beside it, while YouTube has them.
    async fn describe(&self, id: &str) -> bool {
        let (status, mut d) = self.youtube.read(&format!("/api/v1/videos/{id}"), "").await;
        if status != 200 || str(&d["title"]).is_empty() { return false; }
        let face = list(&d["authorThumbnails"]).iter().max_by_key(|t| whole(&t["width"])).map(|t| https(str(&t["url"]))).unwrap_or_default();
        let of = |n: &str| format!("https://i.ytimg.com/vi/{id}/{n}.jpg");
        for (what, from) in [("jpg", vec![of("maxresdefault"), of("hqdefault")]), ("ch.jpg", vec![face])] {
            if self.beside(id, what).is_file() { continue; }
            for url in from.iter().filter(|u| u.starts_with("https://")) {
                if let Some(b) = self.fetch(url).await { let _ = write(&self.beside(id, what), &b); break; }
            }
        }
        if let Some(d) = d.as_object_mut() { d.retain(|k, _| !PASSING.contains(&k.as_str())); }
        let index = self.index();
        // (deleted meanwhile)
        if !index.contains_key(id) { for b in BESIDE { let _ = std::fs::remove_file(self.beside(id, b)); } return true; }
        write(&self.beside(id, "json"), d.to_string().as_bytes()).is_ok()
    }

    /// Sees to the details of each video kept without them; one YouTube doesn't answer for is asked about again after a day.
    pub async fn run(self: Arc<Self>) {
        let mut tried = std::collections::HashMap::<String, Instant>::new();
        tokio::time::sleep(Duration::from_secs(60)).await;
        loop {
            // (a song has its cover in its file, and its names in the list)
            let ids: Vec<String> = self.index().keys().filter(|k| is_video(k)).cloned().collect();
            for id in ids {
                if self.beside(&id, "json").is_file() || tried.get(&id).is_some_and(|t| t.elapsed() < Duration::from_secs(86_400)) { continue; }
                if !self.describe(&id).await { log!("[saved] {id}: YouTube has no details for it"); }
                tried.insert(id, Instant::now());
                tokio::time::sleep(Duration::from_secs(10)).await;
            }
            let _ = tokio::time::timeout(Duration::from_secs(3600), self.new.notified()).await;
        }
    }
}
