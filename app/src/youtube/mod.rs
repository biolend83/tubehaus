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
mod tree;
mod video;
mod words;

use std::path::PathBuf;
use std::sync::Arc;
use std::time::Duration;

use bytes::Bytes;
use serde_json::{Value, json};

use ask::{Ask, Got, Kind, Place, Trouble};
use cache::Cache;
use lists::{Asked, Lists, asked};
pub use players::agent;
use tree::{is_name, is_video};
use video::Videos;

use crate::deliver::Deliver;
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
    Channel(String), Tab(String, &'static str), Posts(String), Within(String),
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
            Self::Channel(_) | Self::Tab(..) | Self::Posts(_) | Self::Within(_) | Self::Comments(_) => 600,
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
        Err(t) => Said { status: t.status, body: Bytes::from(json!({ "error": t.says, "shut": t.kind == Kind::Shut }).to_string()), fresh: false },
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
    /// `kept`: where the visitor identity is.
    pub fn new(deliver: Arc<Deliver>, pipe: Arc<Pipe>, kept: PathBuf) -> Self {
        let lists = Arc::new(Lists::new(Ask::new(deliver.http.clone(), kept)));
        Self { videos: Videos::new(lists.clone(), deliver, pipe), lists, kept: Cache::new(48 << 20, STALE) }
    }

    /// A video: `?fast=1` for what is there first, `?local=true` with its streams at this program's addresses, `?fields=`.
    async fn video(&self, id: &str, q: &Asked, at: &Place) -> Got<(Bytes, bool)> {
        let (b, fresh) = self.videos.answer(id, at, asked(q, "fast") == "1").await?;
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

    /// A video for the engine until now, with its captions' addresses at YouTube.
    pub async fn for_old(&self, query: &str) -> Said {
        let q: Asked = url::form_urlencoded::parse(query.as_bytes()).into_owned().collect();
        let id = asked(&q, "v");
        let got = async {
            if !is_video(id) { return Err(Trouble::new(400, "bad id")); }
            let (b, _) = self.videos.answer(id, &place(&q), asked(&q, "fast") == "1").await?;
            let held = self.videos.held(id).await?;
            let mut v: Value = serde_json::from_slice(&b).unwrap_or_default();
            v["captionAddresses"] = held.captions.iter().map(|c| json!({ "label": c.label, "language_code": c.lang, "kind": c.kind, "baseUrl": c.at })).collect();
            Ok(Bytes::from(v.to_string()))
        }.await;
        said(got.map(|b| (b, false)))
    }

    /// The list of a video's qualities. None: it can't be made from what is known here.
    pub async fn dash(&self, id: &str) -> Option<String> {
        if !is_video(id) { return None; }
        self.videos.dash(id).await.map_err(|e| eprintln!("[dash] {id}: {}", e.says)).ok()
    }

    /// One of a video's caption files; None as above. (Translated ones are the engine's until now.)
    pub async fn caption(&self, id: &str, query: &str) -> Option<String> {
        let q: Asked = url::form_urlencoded::parse(query.as_bytes()).into_owned().collect();
        let (label, lang) = (asked(&q, "label"), asked(&q, "lang"));
        if !is_video(id) || !asked(&q, "tlang").is_empty() || (label.is_empty() && lang.is_empty()) { return None; }
        self.videos.caption(id, label, lang).await.map_err(|e| eprintln!("[captions] {id}: {}", e.says)).ok()
    }

    pub async fn heat(&self, id: &str) -> Option<Bytes> { if is_video(id) { Some(self.videos.heat(id).await) } else { None } }

    pub fn warm(&self, ids: Vec<String>, query: &str) {
        self.videos.warm(ids, place(&url::form_urlencoded::parse(query.as_bytes()).into_owned().collect()));
    }

    /// Who is told of a stream that YouTube refused.
    pub fn refused(&self) -> crate::pipe::Refused {
        let videos = self.videos.clone();
        Arc::new(move |url: &str, from: u64| videos.refused(url, from))
    }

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
        // accounts and anything odd go on to the engine until now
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
