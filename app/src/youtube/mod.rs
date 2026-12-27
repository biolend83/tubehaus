//! YouTube's lists, at the addresses the pages ask (`/api/v1/…`, Invidious' ones): search, channels, playlists, mixes,
//! comments, chat, what is popular and what comes next.
mod ask;
mod cache;
mod items;
mod lists;
mod talk;
mod tree;
mod words;

use std::path::PathBuf;
use std::sync::Arc;
use std::time::Duration;

use bytes::Bytes;
use serde_json::{Value, json};

use ask::{Ask, Got, Place, Trouble};
use cache::Cache;
use lists::{Asked, Lists, asked};
use tree::{is_name, is_video};

/// Past its time an answer is still shown this long, while YouTube is asked again.
const STALE: Duration = Duration::from_secs(6 * 3600);

pub struct YouTube { lists: Arc<Lists>, kept: Arc<Cache> }

/// What goes back: the status, the JSON, and whether YouTube was asked for it just now.
pub struct Said { pub status: u16, pub body: Bytes, pub fresh: bool }

/// One of the addresses, read.
#[derive(Clone, Debug, PartialEq, Eq)]
enum What {
    Search, Suggest, Popular, Chat, Resolve, Stats,
    Channel(String), Tab(String, &'static str), Posts(String), Within(String),
    Playlist(String), Mix(String), Comments(String), Related(String),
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
        _ => return None,
    })
}

impl What {
    /// How long its answer is good; None: asked anew every time.
    fn good(&self) -> Option<Duration> {
        Some(Duration::from_secs(match self {
            Self::Chat | Self::Stats => return None,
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
        }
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
    pub fn new(http: reqwest::Client, kept: PathBuf) -> Self {
        Self { lists: Arc::new(Lists::new(Ask::new(http, kept))), kept: Cache::new(48 << 20, STALE) }
    }

    /// The answer for an address, or None when it isn't one of these.
    pub async fn answer(&self, path: &str, query: &str) -> Option<Said> {
        let what = read(path)?;
        let q: Asked = url::form_urlencoded::parse(query.as_bytes()).into_owned().collect();
        let at = place(&q);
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
        Some(match got {
            Ok(body) => Said { status: 200, body, fresh },
            Err(Trouble { status, says }) => Said { status, body: Bytes::from(json!({ "error": says }).to_string()), fresh: false },
        })
    }

    /// The first videos in a search's answer: the likely clicks.
    pub fn likely(path: &str, body: &[u8]) -> Vec<String> {
        if read(path) != Some(What::Search) { return Vec::new(); }
        let v: Value = serde_json::from_slice(body).unwrap_or_default();
        tree::list(&v).iter().filter(|i| i["type"] == "video").filter_map(|i| i["videoId"].as_str()).take(4).map(str::to_owned).collect()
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
        // a video itself, accounts and anything odd go on to the engine until now
        for p in ["/api/v1/videos/dQw4w9WgXcQ", "/api/v1/auth/feed", "/api/v1/channels/a%2Fb", "/api/v1/comments/short", "/api/p/yt/feed", "/api/v1/captions/dQw4w9WgXcQ"] {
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
    }
}
