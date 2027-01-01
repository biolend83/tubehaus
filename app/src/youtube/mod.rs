//! What YouTube says, at the addresses the pages ask (`/api/v1/…`, Invidious' ones): videos, search, channels, playlists,
//! mixes, comments, chat, what is popular and what comes next.
mod ask;
mod beside;
mod cache;
mod captions;
mod dash;
mod formats;
mod items;
mod lists;
mod players;
mod talk;
pub mod tree;
mod tv;
mod video;
pub mod words;

use std::sync::Arc;
use std::time::Duration;

use bytes::Bytes;
use serde_json::{Value, json};

use ask::{Ask, Got, Place, Trouble};
use cache::Cache;
pub use captions::{Caption, cues, unescape};
use lists::Lists;
pub use lists::{Asked, asked};
pub use players::agent;
use crate::pipe::Addresses;
use tree::{is_name, is_video};
use tv::Tv;
use video::Videos;

use crate::deliver::Deliver;
use crate::log::log;
use crate::pipe::Pipe;

/// Past its time an answer is still shown this long, while YouTube is asked again.
const STALE: Duration = Duration::from_secs(6 * 3600);

/// Looked up before anyone clicks: this many of a search's results, or of what comes next to a video.
const AHEAD: usize = 4;

pub struct YouTube { lists: Arc<Lists>, kept: Arc<Cache>, videos: Arc<Videos> }

/// What goes back: the status, the JSON, and whether YouTube was asked for it just now.
pub struct Said { pub status: u16, pub body: Bytes, pub fresh: bool }

/// One of the addresses, read.
#[derive(Clone, Debug, PartialEq, Eq)]
enum What {
    Search, Suggest, Popular, Chat, Resolve, Stats,
    Channel(String), About(String), Tab(String, &'static str), Posts(String), Within(String),
    Playlist(String), Mix(String), Comments(String), Related(String), Video(String),
}

/// A channel's id, @handle (in any script) or name.
fn is_channel_name(s: &str) -> bool { !s.is_empty() && s.chars().all(|c| c.is_alphanumeric() || "@._-".contains(c)) }

fn read(path: &str) -> Option<What> {
    let path = percent_encoding::percent_decode_str(path.strip_prefix("/api/v1/")?.trim_end_matches('/')).decode_utf8().ok()?;
    let parts: Vec<&str> = path.split('/').collect();
    Some(match parts[..] {
        ["search"] => What::Search,
        ["search", "suggestions"] => What::Suggest,
        ["trending" | "popular"] => What::Popular,
        ["chat"] => What::Chat,
        ["resolveurl"] => What::Resolve,
        ["stats"] => What::Stats,
        ["channels", c] if is_channel_name(c) => What::Channel(c.into()),
        ["channels", c, tab] if is_channel_name(c) => match tab {
            "videos" | "latest" => What::Tab(c.into(), "videos"),
            "shorts" => What::Tab(c.into(), "shorts"),
            "streams" => What::Tab(c.into(), "streams"),
            "playlists" => What::Tab(c.into(), "playlists"),
            "about" => What::About(c.into()),
            "community" | "posts" => What::Posts(c.into()),
            "search" => What::Within(c.into()),
            _ => return None,
        },
        ["playlists", p] if is_name(p) => What::Playlist(p.into()),
        ["mixes", m] if is_name(m) => What::Mix(m.into()),
        ["comments", v] if is_video(v) => What::Comments(v.into()),
        ["videos", v, "related"] if is_video(v) => What::Related(v.into()),
        ["videos", v] if is_video(v) => What::Video(v.into()),
        _ => return None,
    })
}

impl What {
    /// How long its answer is good; None: asked anew every time.
    fn good(&self) -> Option<Duration> {
        Some(Duration::from_secs(match self {
            // (a video has its own ways: `Videos`)
            Self::Chat | Self::Stats | Self::Video(_) => return None,
            Self::Resolve => 86_400,
            Self::Suggest => 3600,
            Self::Popular | Self::Mix(_) => 1800,
            Self::Search | Self::Playlist(_) | Self::Related(_) => 900,
            Self::Channel(_) | Self::About(_) | Self::Tab(..) | Self::Posts(_) | Self::Within(_) | Self::Comments(_) => 600,
        }))
    }

    async fn ask(&self, l: &Lists, q: &Asked, at: &Place) -> Got<Value> {
        let only = |v: Value| items::only(v, asked(q, "fields"));
        match self {
            Self::Search => l.search(q, at).await,
            Self::Suggest => Ok(l.suggest(q, at).await),
            Self::Popular => Ok(l.popular(q, at).await),
            Self::Chat => l.chat(q, at).await,
            Self::Resolve => l.resolve(asked(q, "url"), at).await,
            Self::Stats => Ok(json!({
                "version": "2.0", "software": { "name": "tubehaus", "version": "builtin", "branch": "main" }, "openRegistrations": false,
                "playback": {}, "usage": { "users": { "total": 0 } }, "metadata": { "updatedAt": words::now() },
            })),
            Self::Channel(c) => l.channel(c, at).await.map(only),
            Self::About(c) => l.channel_about(c, at).await,
            Self::Tab(c, tab) => l.channel_tab(c, tab, q, at).await.map(only),
            Self::Posts(c) => l.posts(c, q, at).await,
            Self::Within(c) => l.channel_search(c, q, at).await,
            Self::Playlist(p) => l.playlist(p, q, at).await.map(only),
            Self::Mix(m) => l.mix(m, asked(q, "seed"), at).await,
            Self::Comments(v) => l.comments(v, q, at).await,
            Self::Related(v) => l.related_more(v, q, at).await,
            Self::Video(_) => Err(Trouble::gone("Not found")),
        }
    }
}

fn said(got: Got<(Bytes, bool)>) -> Said {
    match got {
        Ok((body, fresh)) => Said { status: 200, body, fresh },
        Err(t) => Said { status: t.status, body: Bytes::from(json!({ "error": t.says }).to_string()), fresh: false },
    }
}

/// The language and region asked for, if they are ones.
fn place(q: &Asked) -> Place {
    let parts: Vec<&str> = asked(q, "hl").split('-').collect();
    let letters = |s: &str| (2..=3).contains(&s.len()) && s.bytes().all(|b| b.is_ascii_alphabetic());
    let part = |s: &str| (2..=4).contains(&s.len()) && s.bytes().all(|b| b.is_ascii_alphanumeric());
    let good = match parts[..] { [l] => letters(l), [l, p] => letters(l) && part(p), _ => false };
    Place { hl: if good { asked(q, "hl").to_owned() } else { "en".into() }, gl: ask::region(asked(q, "region")) }
}

impl YouTube {
    pub fn new(deliver: Arc<Deliver>, pipe: Arc<Pipe>, place: &crate::place::Place) -> Self {
        let http = deliver.http.clone();
        let tv = Tv::new(place.files.clone(), place.data.join("player/tv"), http.clone());
        let lists = Arc::new(Lists::new(Ask::new(http, place.data.join("library/visitor.json"))));
        Self { videos: Videos::new(lists.clone(), deliver, pipe, tv), lists, kept: Cache::new(48 << 20, STALE) }
    }

    /// A video: `?about=1` also when it won't play, with what is known of it; `?fast=1` for what is there first, `?local=true` with its streams at this program's addresses, `?fields=`.
    async fn video(&self, id: &str, q: &Asked, at: &Place) -> Got<(Bytes, bool)> {
        let (b, fresh) = match self.videos.answer(id, at, asked(q, "fast") == "1").await {
            Err(t) if asked(q, "about") == "1" => return self.videos.about(id, at).await.map(|b| (b, false)).ok_or(t),
            r => r?,
        };
        let home = matches!(asked(q, "local").to_lowercase().as_str(), "true" | "1");
        if !home && asked(q, "fields").is_empty() { return Ok((b, fresh)); }
        let mut v: Value = serde_json::from_slice(&b).unwrap_or_default();
        if home {
            for k in ["adaptiveFormats", "formatStreams"] {
                for f in v[k].as_array_mut().into_iter().flatten() { f["url"] = crate::pipe::at_home(tree::str(&f["url"])).into(); }
            }
        }
        Ok((Bytes::from(items::only(v, asked(q, "fields")).to_string()), fresh))
    }

    /// The address of one of a video's streams, at YouTube or (one that comes over SABR) at this program.
    pub async fn stream(&self, id: &str, itag: &str, track: &str) -> Result<String, String> {
        if !is_video(id) { return Err("Invalid video ID".into()); }
        self.videos.stream(id, itag, track).await.map_err(|t| t.says)
    }

    pub fn forget(&self, id: &str) { self.videos.forget(id); }

    /// The list of a video's qualities. None: it can't be made from what is known here.
    pub async fn dash(&self, id: &str) -> Option<String> {
        if !is_video(id) { return None; }
        self.videos.dash(id).await.map_err(|e| log!("[dash] {id}: {}", e.says)).ok()
    }

    /// Which captions a video has.
    pub async fn tracks(&self, id: &str) -> Result<Vec<Caption>, String> {
        if !is_video(id) { return Err("Invalid video ID".into()); }
        self.videos.held(id).await.map(|h| h.captions.clone()).map_err(|t| t.says)
    }

    /// One of them as plain WebVTT, by its label or language.
    pub async fn caption(&self, id: &str, label: &str, lang: &str) -> Result<String, String> {
        if !is_video(id) { return Err("Invalid video ID".into()); }
        self.videos.caption(id, label, lang).await.map_err(|t| t.says)
    }

    pub async fn heat(&self, id: &str) -> Option<Bytes> { if is_video(id) { Some(self.videos.heat(id).await) } else { None } }

    pub fn warm(&self, ids: Vec<String>, query: &str) {
        self.videos.warm(ids, place(&url::form_urlencoded::parse(query.as_bytes()).into_owned().collect()));
    }

    /// Who knows where a stream is to be had when YouTube refuses it.
    pub fn addresses(&self) -> Arc<dyn Addresses> { self.videos.clone() }

    /// A stream refused at `url` from byte `from` on: the same file at another address.
    pub async fn elsewhere(&self, url: &str, from: u64) -> Option<String> { self.videos.clone().refused(url, from).await }

    /// YouTube has stopped answering this address for now: only what someone is waiting for is asked.
    pub fn turned_away(&self) -> bool { self.lists.ask.turned_away() }

    /// The answer for an address, or None when it isn't one of these.
    pub async fn answer(&self, path: &str, query: &str) -> Option<Said> {
        let what = read(path)?;
        let q: Asked = url::form_urlencoded::parse(query.as_bytes()).into_owned().collect();
        let at = place(&q);
        if let What::Video(id) = &what { return Some(said(self.video(id, &q, &at).await)); }
        let mut fresh = true;
        let got = if let Some(good) = what.good() {
            let mut key: Vec<_> = q.iter().map(|(k, v)| format!("{k}={v}")).collect();
            key.sort_unstable();
            let key = format!("{what:?}\n{at:?}\n{}", key.join("\n"));
            fresh = self.kept.get(&key).is_none();
            let l = self.lists.clone();
            self.kept.or(key, good, move || async move { what.ask(&l, &q, &at).await.map(|v| Bytes::from(v.to_string())) }).await
        } else {
            what.ask(&self.lists, &q, &at).await.map(|v| Bytes::from(v.to_string()))
        };
        Some(said(got.map(|b| (b, fresh))))
    }

    /// When a stream or premiere begins, and its title and channel. None: it isn't one, or YouTube doesn't say.
    pub async fn begins(&self, id: &str) -> Option<(i64, String, String)> {
        let d = self.lists.ask.call("player", json!({ "videoId": id, "contentCheckOk": true, "racyCheckOk": true }), &place(&Asked::default())).await.ok()?;
        let slate = &d["playabilityStatus"]["liveStreamability"]["liveStreamabilityRenderer"]["offlineSlate"]["liveStreamOfflineSlateRenderer"]["scheduledStartTime"];
        let at = tree::str(slate).parse::<i64>().ok()
            .or_else(|| words::when(tree::str(&d["microformat"]["playerMicroformatRenderer"]["liveBroadcastDetails"]["startTimestamp"])))?;
        let of = |k: &str| tree::str(&d["videoDetails"][k]).to_owned();
        Some((at, of("title"), of("author")))
    }

    /// The same for the rest of this program: the status, and the JSON.
    pub async fn read(&self, path: &str, query: &str) -> (u16, Value) {
        match self.answer(path, query).await {
            Some(a) => (a.status, serde_json::from_slice(&a.body).unwrap_or_default()),
            None => (404, Value::Null),
        }
    }

    /// As `read`, but never what was kept.
    pub async fn anew(&self, path: &str, query: &str) -> (u16, Value) {
        let Some(what) = read(path) else { return (404, Value::Null) };
        let q: Asked = url::form_urlencoded::parse(query.as_bytes()).into_owned().collect();
        match what.ask(&self.lists, &q, &place(&q)).await {
            Ok(v) => (200, v),
            Err(t) => (t.status, json!({ "error": t.says })),
        }
    }

    /// A question as YouTube Music's page asks it. None: no answer.
    pub async fn music(&self, what: &str, body: Value, hl: &str, gl: &str) -> Option<Value> {
        self.lists.ask.call_as(what, body, &Place { hl: hl.into(), gl: gl.into() }, &ask::REMIX).await.map_err(|e| log!("[music] {what}: {}", e.says)).ok()
    }

    /// The same, as YouTube Music's app on a phone asks it (the times of the lyrics' lines).
    pub async fn music_app(&self, what: &str, body: Value, hl: &str, gl: &str) -> Option<Value> {
        self.lists.ask.call_as(what, body, &Place { hl: hl.into(), gl: gl.into() }, &ask::MUSIC_APP).await.map_err(|e| log!("[music] {what}: {}", e.says)).ok()
    }

    /// What is written under a video, as plain words; empty when nothing is.
    pub async fn written(&self, video: &str, gl: &str) -> Option<String> {
        let d = self.lists.ask.call("next", json!({ "videoId": video }), &Place { hl: "en".into(), gl: gl.into() }).await.map_err(|e| log!("[music] credits: {}", e.says)).ok()?;
        Some(tree::str(&tree::first(&d, "attributedDescription")["content"]).to_owned())
    }

    /// The songs of a mix or a playlist, as next to `video`.
    pub async fn beside(&self, list: &str, video: &str, hl: &str, gl: &str) -> Option<Vec<Value>> {
        let body = json!({ "playlistId": list, "videoId": (!video.is_empty()).then_some(video) });
        let d = self.lists.ask.call("next", body, &Place { hl: hl.into(), gl: gl.into() }).await.map_err(|e| log!("[music] mix: {}", e.says)).ok()?;
        Some(items::videos(&d["contents"]["twoColumnWatchNextResults"]["playlist"]["playlist"]["contents"], items::Way::default()))
    }

    /// The Shorts YouTube plays after one: their ids.
    pub async fn shorts_after(&self, id: &str) -> Option<Vec<String>> {
        use base64::Engine;
        // what the Shorts page carries: {1: id, 5: {3: 12}}
        let key = base64::engine::general_purpose::STANDARD.encode([b"\x0a\x0b", id.as_bytes(), b"\x2a\x02\x18\x0c"].concat());
        let key: String = url::form_urlencoded::byte_serialize(key.as_bytes()).collect();
        let at = Place { hl: "en".into(), gl: "US".into() };
        let d = self.lists.ask.call_as("reel/reel_watch_sequence", json!({ "sequenceParams": key }), &at, &players::PLAYERS[0]).await.ok()?;
        let mut out: Vec<String> = Vec::new();
        for e in tree::list(&d["entries"]) {
            let v = tree::str(&e["command"]["reelWatchEndpoint"]["videoId"]);
            if is_video(v) && v != id && !out.iter().any(|o| o == v) { out.push(v.to_owned()); }
        }
        Some(out)
    }

    /// GET /api/p/yt/topic?key=music&region=&hl=
    pub async fn topic(&self, q: &Asked) -> Said {
        let (key, at) = (asked(q, "key").to_lowercase(), place(q));
        let l = self.lists.clone();
        let named = format!("topic {key} {at:?}");
        let got = self.kept.or(named, Duration::from_secs(1800), move || async move {
            let shelves = l.shelves(&key, &at).await?;
            Ok(Bytes::from(json!({ "key": key, "region": at.gl, "shelves": shelves }).to_string()))
        }).await;
        // (the page searches instead when it reads an error)
        Said { status: 200, ..said(got.map(|b| (b, false))) }
    }

    /// The first videos in a search's answer, or next to a video: the likely clicks.
    pub fn likely(path: &str, body: &[u8]) -> Vec<String> {
        let what = read(path);
        if !matches!(what, Some(What::Search | What::Video(_))) { return Vec::new(); }
        let v: Value = serde_json::from_slice(body).unwrap_or_default();
        tree::list(if what == Some(What::Search) { &v } else { &v["recommendedVideos"] }).iter().filter(|i| i["type"] == "video").filter_map(|i| i["videoId"].as_str()).take(AHEAD).map(str::to_owned).collect()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn addresses() {
        let c = || "UCabcdefghijklmnopqrstuv".to_owned();
        assert_eq!(read("/api/v1/search"), Some(What::Search));
        assert_eq!(read("/api/v1/channels/UCabcdefghijklmnopqrstuv"), Some(What::Channel(c())));
        assert_eq!(read("/api/v1/channels/UCabcdefghijklmnopqrstuv/latest/"), Some(What::Tab(c(), "videos")));
        assert_eq!(read("/api/v1/channels/%40%ED%99%88/posts"), Some(What::Posts("@홈".into())));
        assert_eq!(read("/api/v1/videos/dQw4w9WgXcQ/related"), Some(What::Related("dQw4w9WgXcQ".into())));
        assert_eq!(read("/api/v1/videos/dQw4w9WgXcQ"), Some(What::Video("dQw4w9WgXcQ".into())));
        // accounts and anything odd aren't here
        for p in ["/api/v1/videos/dQw4w9WgXcQ/other", "/api/v1/auth/feed", "/api/v1/channels/a%2Fb", "/api/v1/comments/short", "/api/p/yt/feed", "/api/v1/captions/dQw4w9WgXcQ"] {
            assert_eq!(read(p), None, "{p}");
        }
    }

    #[test]
    fn a_language_is_one_or_english() {
        let of = |hl: &str, gl: &str| { let p = place(&[("hl".to_owned(), hl.to_owned()), ("region".to_owned(), gl.to_owned())].into()); (p.hl, p.gl) };
        assert_eq!(of("zh-Hant", "kr"), ("zh-Hant".into(), "KR".into()));
        assert_eq!(of("x\n", "Korea"), ("en".into(), "US".into()));
        assert_eq!(of("", ""), ("en".into(), "US".into()));
    }

    #[test]
    fn likely_clicks() {
        let b = br#"[{"type":"channel"},{"type":"video","videoId":"a"},{"type":"video","videoId":"b"}]"#;
        assert_eq!(YouTube::likely("/api/v1/search", b), ["a", "b"]);
        assert!(YouTube::likely("/api/v1/trending", b).is_empty());
        let next = br#"{"recommendedVideos":[{"type":"video","videoId":"c"}]}"#;
        assert_eq!(YouTube::likely("/api/v1/videos/dQw4w9WgXcQ", next), ["c"]);
    }
}
