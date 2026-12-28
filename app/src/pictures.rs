//! Pictures: YouTube's thumbnails, channel pictures and storyboards, and the better thumbnails people pick (DeArrow).
use std::collections::HashMap;
use std::sync::{LazyLock, Mutex, PoisonError};
use std::time::{Duration, Instant};

use bytes::Bytes;
use regex::Regex;

use crate::youtube::{Asked, asked};

const DAY: Duration = Duration::from_secs(86_400);
/// Held in memory, all together; a picture larger than this isn't, and no larger one is passed on.
const HOLD: usize = 32 << 20;
const LARGE: usize = 8 << 20;

/// A picture, and what kind it is.
pub type Picture = (String, Bytes);

#[derive(Default)]
struct Held { all: HashMap<String, (Instant, Picture)>, size: usize }

pub struct Pictures { http: reqwest::Client, held: Mutex<Held> }

/// Where a picture is. None: not one of these addresses.
fn place(path: &str) -> Option<String> {
    static THUMB: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"^/(vi|vi_webp)/([\w-]{11})/(\w+)\.(jpg|webp)$").expect("a pattern"));
    static BOARD: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"^/sb/(i\d?)/(.+)$").expect("a pattern"));
    let bare = path.split('?').next().unwrap_or("");
    if bare.contains("..") || bare.contains('\\') { return None; }
    if let Some(m) = THUMB.captures(bare) {
        return Some(format!("https://i.ytimg.com/{}/{}/{}.{}", &m[1], &m[2], if &m[3] == "maxres" { "maxresdefault" } else { &m[3] }, &m[4]));
    }
    if let Some(p) = path.strip_prefix("/ggpht/") { return Some(format!("https://yt3.ggpht.com/{p}")); }
    // (its address is signed after the "?")
    let m = BOARD.captures(bare)?;
    Some(format!("https://{}.ytimg.com/sb/{}", &m[1], path.splitn(4, '/').nth(3)?))
}

impl Pictures {
    pub fn new(http: reqwest::Client) -> Self { Self { http, held: Mutex::default() } }

    fn kept(&self, url: &str) -> Option<Picture> {
        let h = self.held.lock().unwrap_or_else(PoisonError::into_inner);
        h.all.get(url).filter(|p| p.0.elapsed() < DAY).map(|p| p.1.clone())
    }

    fn keep(&self, url: String, p: &Picture) {
        let mut h = self.held.lock().unwrap_or_else(PoisonError::into_inner);
        h.size += p.1.len();
        if let Some((_, old)) = h.all.insert(url, (Instant::now(), p.clone())) { h.size -= old.1.len(); }
        while h.size > HOLD {
            let Some(k) = h.all.iter().min_by_key(|(_, p)| p.0).map(|(k, _)| k.clone()) else { return };
            if let Some((_, old)) = h.all.remove(&k) { h.size -= old.1.len(); }
        }
    }

    async fn fetch(&self, url: String, agent: &str) -> Result<Picture, u16> {
        if let Some(p) = self.kept(&url) { return Ok(p); }
        let r = self.http.get(&url).header("User-Agent", agent).timeout(Duration::from_secs(20)).send().await.map_err(|_| 502u16)?;
        if !r.status().is_success() { return Err(r.status().as_u16()); }
        let kind = r.headers().get("content-type").and_then(|v| v.to_str().ok()).filter(|k| k.starts_with("image/") && !k.contains("svg")).ok_or(404u16)?.to_owned();
        if r.content_length().is_some_and(|n| n > LARGE as u64) { return Err(404); }
        let b = r.bytes().await.map_err(|_| 502u16)?;
        if b.is_empty() || b.len() > LARGE { return Err(404); }
        let p = (kind, b);
        self.keep(url, &p);
        Ok(p)
    }

    /// /vi/…, /vi_webp/…, /ggpht/…, /sb/… None: another address. Err: the status to answer with.
    pub async fn youtube(&self, path: &str) -> Option<Result<Picture, u16>> { Some(self.fetch(place(path)?, "Mozilla/5.0").await) }

    /// ?v=…&t=…: the picture of that moment of a video.
    pub async fn moment(&self, q: &Asked) -> Result<Picture, u16> {
        static TIME: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"^\d{1,6}(\.\d{1,6})?$").expect("a pattern"));
        let (v, t) = (asked(q, "v"), asked(q, "t"));
        if !crate::youtube::tree::is_video(v) || !TIME.is_match(t) { return Err(400); }
        self.fetch(format!("https://dearrow-thumb.ajay.app/api/v1/getThumbnail?videoID={v}&time={t}"), "TubeHaus").await.map_err(|_| 404)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn where_they_are() {
        assert_eq!(place("/vi/dQw4w9WgXcQ/maxres.jpg").as_deref(), Some("https://i.ytimg.com/vi/dQw4w9WgXcQ/maxresdefault.jpg"));
        assert_eq!(place("/ggpht/abc=s88").as_deref(), Some("https://yt3.ggpht.com/abc=s88"));
        assert_eq!(place("/sb/i9/dQw4w9WgXcQ/storyboard3_L1/M0.jpg?sqp=a&sigh=b").as_deref(), Some("https://i9.ytimg.com/sb/dQw4w9WgXcQ/storyboard3_L1/M0.jpg?sqp=a&sigh=b"));
        for p in ["/vi/short/a.jpg", "/sb/evil/x", "/ggpht/../x", "/other"] { assert_eq!(place(p), None, "{p}"); }
    }

    #[test]
    fn the_oldest_go_first() {
        let p = Pictures::new(reqwest::Client::new());
        for i in 0..5 { p.keep(i.to_string(), &("image/jpeg".into(), vec![0; LARGE].into())); }
        assert!(p.kept("0").is_none() && p.kept("4").is_some());
        assert!(p.held.lock().unwrap().size <= HOLD);
    }
}
