//! What the engine answers, as the shared Kotlin models put it (common/src/app/tubehaus/engine/Models.kt).
//! Only the fields the screens use; the rest is passed over.

use serde::{Deserialize, Serialize};

#[derive(Deserialize, Clone, Debug)]
#[serde(tag = "type", rename_all = "lowercase")]
pub enum Item {
    Video(Video),
    Channel(Channel),
    Playlist(Playlist),
    /// anything else YouTube puts in a list (posts, shelves): passed over
    #[serde(other)]
    Other,
}

#[derive(Deserialize, Serialize, Clone, Debug, Default, PartialEq)]
#[serde(rename_all = "camelCase", default)]
pub struct Video {
    pub id: String,
    pub title: String,
    pub author: String,
    pub channel_id: String,
    pub length_sec: i64,
    pub views_text: String,
    pub published_text: String,
    pub live: bool,
    pub short: bool,
    pub avatar: String,
    pub members: bool,
    pub views: i64,
    pub published_at: i64,
    /// the title of YouTube's suggestion shelf it came in with a search ("People also watched"), else ""
    #[serde(skip_serializing_if = "String::is_empty")]
    pub section: String,
}

impl Video {
    pub fn thumb(&self) -> String { format!("https://i.ytimg.com/vi/{}/hqdefault.jpg", self.id) }
}

#[derive(Deserialize, Clone, Debug, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct Channel {
    pub id: String,
    pub name: String,
    pub avatar: String,
    pub subs_text: String,
    pub handle: String,
}

#[derive(Deserialize, Clone, Debug, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct Playlist {
    pub id: String,
    pub title: String,
    pub thumb: String,
    pub count_text: String,
    pub author: String,
    pub seed: String,
}

#[derive(Deserialize, Clone, Debug)]
#[serde(bound = "T: Deserialize<'de>")]
pub struct Page<T> {
    #[serde(default = "Vec::new")]
    pub items: Vec<T>,
    #[serde(default)]
    pub next: Option<String>,
}

impl<T> Page<T> {
    pub fn empty() -> Self { Page { items: vec![], next: None } }
}

impl<T> Default for Page<T> {
    fn default() -> Self { Page::empty() }
}

#[derive(Deserialize, Clone, Debug, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct Format {
    pub itag: i32,
    pub url: String,
    pub mime: String,
    pub codecs: String,
    pub width: i32,
    pub height: i32,
    pub fps: i32,
    pub bitrate: i64,
    pub quality_label: String,
    pub audio_track: Option<String>,
    pub audio_track_name: Option<String>,
    pub audio_default: bool,
    pub drc: bool,
}

impl Format {
    /// "av1", "vp9", "h264", "opus", "aac"
    pub fn family(&self) -> &str {
        let c = self.codecs.as_str();
        if c.starts_with("av01") { "av1" }
        else if c.starts_with("vp9") || c.starts_with("vp09") { "vp9" }
        else if c.starts_with("avc1") { "h264" }
        else if c.starts_with("opus") { "opus" }
        else if c.starts_with("mp4a") { "aac" }
        else { c }
    }
    pub fn hdr(&self) -> bool { self.quality_label.to_ascii_uppercase().contains("HDR") }
    /** "en" of "en.4" */
    pub fn lang(&self) -> Option<String> {
        self.audio_track.as_deref().map(|t| t.split('.').next().unwrap_or("").to_string()).filter(|s| !s.is_empty())
    }
}

#[derive(Deserialize, Clone, Debug, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct Caption {
    pub lang: String,
    pub name: String,
    pub url: String,
    pub auto: bool,
}

#[derive(Deserialize, Clone, Debug, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct Stream {
    pub id: String,
    pub title: String,
    pub author: String,
    pub channel_id: String,
    pub length_sec: i64,
    pub description: String,
    pub live: bool,
    pub hls: Option<String>,
    pub video: Vec<Format>,
    pub audio: Vec<Format>,
    pub captions: Vec<Caption>,
    pub client: String,
    pub storyboard: Option<String>,
    pub loudness_db: Option<f32>,
    pub keywords: Vec<String>,
    pub views: i64,
}

#[derive(Deserialize, Clone, Debug, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct Details {
    pub title: String,
    pub description: String,
    pub author: String,
    pub channel_id: String,
    pub likes_text: String,
    pub subs_text: String,
    pub avatar: String,
    pub published_text: String,
    pub views_text: String,
    pub related: Vec<Item>,
    pub related_next: Option<String>,
    pub comments_token: Option<String>,
    pub comments_count: String,
    pub comment_sorts: Vec<Pair>,
    pub chapters: Vec<Chapter>,
    pub heat: Option<Heat>,
    /// what asks for its live chat; `chat_replay`: the chat of a stream that is over
    pub chat: Option<String>,
    pub chat_replay: bool,
}

/// YouTube's "Most replayed": equal slices over span_ms, 0..1, and the peak it labels
#[derive(Deserialize, Clone, Debug, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct Heat {
    pub points: Vec<f32>,
    pub span_ms: i64,
    pub peak_ms: Option<i64>,
}

#[derive(Deserialize, Clone, Debug, Default)]
#[serde(default)]
pub struct Pair {
    pub first: String,
    pub second: String,
}

#[derive(Deserialize, Clone, Debug, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct Chapter {
    pub title: String,
    pub start_ms: i64,
    pub thumb: String,
}

#[derive(Deserialize, Clone, Debug, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct ChannelTab {
    pub title: String,
    pub params: String,
    pub kind: String,
}

#[derive(Deserialize, Clone, Debug)]
#[serde(rename_all = "camelCase")]
pub struct ChannelPage {
    #[serde(default)] pub id: String,
    #[serde(default)] pub name: String,
    #[serde(default)] pub avatar: String,
    #[serde(default)] pub banner: String,
    #[serde(default)] pub handle: String,
    #[serde(default)] pub subs_text: String,
    #[serde(default)] pub video_count_text: String,
    #[serde(default = "Page::empty")] pub items: Page<Item>,
    #[serde(default)] pub tabs: Vec<ChannelTab>,
    #[serde(default)] pub description: String,
    /// what "...more" opens is loaded with this (channelAbout)
    #[serde(default)] pub about_token: Option<String>,
    #[serde(default)] pub searchable: bool,
    /// the link line under the description: "site.com" "and 4 more links"
    #[serde(default)] pub link_text: String,
    #[serde(default)] pub link_more: String,
    /// the Home tab: its featured video and the rows under it
    #[serde(default)] pub featured: Option<Video>,
    #[serde(default)] pub featured_text: String,
    #[serde(default = "Page::empty")] pub shelves: Page<Shelf>,
    #[serde(default = "Page::empty")] pub posts: Page<Post>,
}

/// a row of a channel's Home tab
#[derive(Deserialize, Clone, Debug, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct Shelf {
    pub title: String,
    pub items: Vec<Item>,
    /// "Play all": a playlist's row
    pub playlist_id: Option<String>,
    /// "View all": the tab the row stands for
    pub tab_params: Option<String>,
}

/// a post on a channel's Posts tab
#[derive(Deserialize, Clone, Debug, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct Post {
    pub id: String,
    pub author: String,
    pub avatar: String,
    pub published: String,
    pub text: String,
    pub likes: String,
    pub replies: String,
    pub images: Vec<String>,
    pub video: Option<Video>,
    pub playlist: Option<Playlist>,
    pub poll: Vec<String>,
    pub poll_votes: String,
}

/// what "...more" on a channel shows
#[derive(Deserialize, Clone, Debug, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct ChannelAbout {
    pub description: String,
    pub links: Vec<ChannelLink>,
    pub url: String,
    pub country: String,
    pub joined_text: String,
    pub views_text: String,
    pub subs_text: String,
    pub video_count_text: String,
}

#[derive(Deserialize, Clone, Debug, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct ChannelLink {
    pub title: String,
    pub text: String,
    pub url: String,
    pub icon: String,
}

#[derive(Deserialize, Clone, Debug)]
#[serde(rename_all = "camelCase")]
pub struct PlaylistPage {
    #[serde(default)] pub id: String,
    #[serde(default)] pub title: String,
    #[serde(default)] pub author: String,
    #[serde(default)] pub count_text: String,
    pub items: Page<Item>,
}

#[derive(Deserialize, Clone, Debug, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct Comment {
    pub id: String,
    pub author: String,
    pub avatar: String,
    pub text: String,
    pub likes: String,
    pub replies: i32,
    pub published: String,
    pub channel_id: String,
    pub replies_token: Option<String>,
    pub by_creator: bool,
    pub pinned: bool,
}

/// which formats to play: the video's picture (or the HLS of a live stream, or a song's sound alone) and its sound
pub struct Choice {
    pub video: String,
    pub audio: Option<String>,
    pub height: i32,
    pub itag: i32,
}

/// how to choose, from the settings and what was picked while watching
#[derive(Clone, Debug, Default)]
pub struct Want {
    pub cap: i32,
    pub hdr: bool,
    /// "", "vp9", "av1", "h264"
    pub codec: String,
    /// the audio language picked for this video; None = the original
    pub lang: Option<String>,
    pub audio_only: bool,
    /// "", "best", "medium", "low"
    pub audio_quality: String,
    /// "res": 60 frames where a size has both; "fps": 60 frames first, whatever the size; "": as it comes
    pub fps: String,
}

/// the same choice as the Kotlin desktop player (ThPlayer.kt pickVideo/pickAudio): the highest picture up to the
/// cap, the codec chosen in Settings, else VP9, AV1, H.264; HDR only when asked; the chosen or original sound, Opus first
pub fn choose(s: &Stream, w: &Want) -> Option<Choice> {
    if s.live || (s.video.is_empty() && !(w.audio_only && !s.audio.is_empty())) {
        return s.hls.clone().map(|u| Choice { video: u, audio: None, height: 0, itag: 0 });
    }
    let a = pick_audio(s, w);
    if w.audio_only {
        if let Some(a) = a { return Some(Choice { video: a.url.clone(), audio: None, height: 0, itag: a.itag }); }
    }
    let v = pick_video(s, w)?;
    Some(Choice { video: v.url.clone(), audio: a.map(|f| f.url.clone()), height: v.height, itag: v.itag })
}

pub fn pick_video<'a>(s: &'a Stream, w: &Want) -> Option<&'a Format> {
    let all: Vec<&Format> = {
        let ok: Vec<&Format> = s.video.iter().filter(|f| w.hdr || !f.hdr()).collect();
        if ok.is_empty() { s.video.iter().collect() } else { ok }
    };
    let cap = if w.cap > 0 { w.cap } else { 1080 };
    let under: Vec<&Format> = all.iter().copied().filter(|f| f.height <= cap).collect();
    let under = if under.is_empty() { vec![*all.iter().min_by_key(|f| f.height)?] } else { under };
    let smooth = |v: Vec<&'a Format>| { let s: Vec<&'a Format> = v.iter().copied().filter(|f| f.fps >= 50).collect(); if s.is_empty() { v } else { s } };
    let under = if w.fps == "fps" { smooth(under) } else { under };
    let best = under.iter().map(|f| f.height).max()?;
    let at: Vec<&Format> = under.into_iter().filter(|f| f.height == best).collect();
    let mut at = if w.fps == "res" { smooth(at) } else { at };
    if !w.codec.is_empty() {
        if let Some(f) = at.iter().find(|f| f.family() == w.codec) { return Some(f); }
    }
    // with HDR on, its version of the same size comes first
    if w.hdr { at.sort_by_key(|f| !f.hdr()); }
    let pick = |fam: &str| at.iter().copied().find(|f| f.family() == fam);
    pick("vp9").or_else(|| pick("av1")).or_else(|| pick("h264")).or_else(|| at.first().copied())
}

pub fn pick_audio<'a>(s: &'a Stream, w: &Want) -> Option<&'a Format> {
    let by_lang: Vec<&Format> = match &w.lang { Some(l) => s.audio.iter().filter(|f| f.lang().as_deref() == Some(l)).collect(), None => vec![] };
    let main: Vec<&Format> = if !by_lang.is_empty() { by_lang } else {
        let d: Vec<&Format> = s.audio.iter().filter(|f| f.audio_default && !f.drc).collect();
        if d.is_empty() { s.audio.iter().filter(|f| !f.drc).collect() } else { d }
    };
    let main = if main.is_empty() { s.audio.iter().collect() } else { main };
    let mut opus: Vec<&Format> = main.iter().copied().filter(|f| f.family() == "opus").collect();
    opus.sort_by_key(|f| -f.bitrate);
    match w.audio_quality.as_str() {
        "low" => return main.iter().copied().min_by_key(|f| f.bitrate),
        "m4a" => if let Some(f) = main.iter().copied().filter(|f| f.family() == "aac").max_by_key(|f| f.bitrate) { return Some(f) },
        _ => {}
    }
    opus.first().copied().or_else(|| main.iter().copied().max_by_key(|f| f.bitrate))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn f(itag: i32, codecs: &str, h: i32, label: &str) -> Format {
        Format { itag, url: itag.to_string(), codecs: codecs.into(), height: h, quality_label: label.into(), audio_default: true, ..Default::default() }
    }

    #[test]
    fn items_by_type() {
        let p: Page<Item> = serde_json::from_str(r#"{"items":[{"type":"video","id":"a","title":"t","lengthSec":61},{"type":"channel","id":"c","name":"n"}],"next":"x"}"#).unwrap();
        assert!(matches!(&p.items[0], Item::Video(v) if v.length_sec == 61));
        assert!(matches!(&p.items[1], Item::Channel(c) if c.name == "n"));
        assert_eq!(p.next.as_deref(), Some("x"));
    }

    #[test]
    fn hdr_only_when_asked() {
        let s = Stream {
            video: vec![f(1, "vp09.02", 1080, "1080p60 HDR"), f(2, "vp9", 1080, "1080p60"), f(3, "avc1", 2160, "2160p")],
            audio: vec![f(10, "mp4a", 0, ""), Format { bitrate: 160, ..f(11, "opus", 0, "") }],
            ..Default::default()
        };
        let w = |cap, hdr| Want { cap, hdr, ..Default::default() };
        let sdr = choose(&s, &w(1080, false)).unwrap();
        assert_eq!((sdr.video.as_str(), sdr.audio.as_deref()), ("2", Some("11")));
        assert_eq!(choose(&s, &w(1080, true)).unwrap().video, "1");
        assert_eq!(choose(&s, &w(4320, false)).unwrap().video, "3");
    }
}

/// a video as the library keeps it (Library.kt Meta)
#[derive(Deserialize, Clone, Debug, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct Meta {
    pub id: String,
    pub title: String,
    pub author: String,
    pub author_id: String,
    pub len: i64,
    /// epoch seconds
    pub published: i64,
    pub views: i64,
    pub live: bool,
    pub at: i64,
}

impl Meta {
    pub fn video(&self) -> Video {
        Video {
            id: self.id.clone(), title: self.title.clone(), author: self.author.clone(), channel_id: self.author_id.clone(),
            length_sec: self.len, views: self.views, published_at: self.published, live: self.live,
            ..Default::default()
        }
    }
}

/// a song (the engine's music calls)
#[derive(Deserialize, Serialize, Clone, Debug, Default, PartialEq)]
#[serde(rename_all = "camelCase", default)]
pub struct Song {
    pub id: String,
    pub title: String,
    pub artist: String,
    pub artist_id: String,
    pub album: String,
    pub album_id: String,
    pub length_sec: i64,
    pub art: String,
}

impl Song {
    /// SongMeta, as the music tab's memory keeps it
    pub fn meta(&self) -> serde_json::Value {
        serde_json::json!({ "id": self.id, "title": self.title, "artist": self.artist, "artistId": self.artist_id,
            "album": self.album, "albumId": self.album_id, "len": self.length_sec, "art": self.art })
    }
    pub fn from_meta(v: &serde_json::Value) -> Song {
        let s = |k: &str| v[k].as_str().unwrap_or("").to_string();
        Song { id: s("id"), title: s("title"), artist: s("artist"), artist_id: s("artistId"), album: s("album"),
            album_id: s("albumId"), length_sec: v["len"].as_i64().unwrap_or(0), art: s("art") }
    }
    pub fn video(&self) -> Video {
        Video { id: self.id.clone(), title: self.title.clone(), author: self.artist.clone(), channel_id: self.artist_id.clone(),
            length_sec: self.length_sec, ..Default::default() }
    }
}

/// an album, an artist or a playlist on the music tab
#[derive(Deserialize, Serialize, Clone, Debug, Default)]
#[serde(default)]
pub struct Card {
    pub id: String,
    pub title: String,
    pub subtitle: String,
    pub art: String,
    pub kind: String,
}
