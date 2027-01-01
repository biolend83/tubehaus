//! The song that another app's list means: only its title, artist, album and length are known there. And searches that go
//! on past their first page.
use std::sync::LazyLock;
use std::sync::atomic::Ordering;

use regex::Regex;
use serde_json::{Value, json};

use super::titles::{flat, keeps, parts, plain};
use super::{ALBUMS, ARTISTS, At, Music, alike, cards, columns, from_video, goes_to, row};
use crate::youtube::tree::{all, first, list, str};
use crate::youtube::words::clock;

/// A search narrowed to recordings. Some countries get nothing from it without Premium.
const SONGS: &str = "EgWKAQIIAWoQEBAQBRAJEAoQBBAVEA4QEQ==";
/// After so many empty answers it is not asked any more.
const SHUT: u32 = 3;
/// From here on it is the song; from [`MAYBE`] on it is the likeliest there is.
pub(super) const SURE: i32 = 75;
const MAYBE: i32 = 52;

/// "Song - 2011 Remaster", "Song - Radio Edit", "Song - From "Film"": what the apps put behind a title, which YouTube doesn't.
fn bare(title: &str) -> String {
    static BEHIND: LazyLock<Regex> = LazyLock::new(|| Regex::new(
        r"(?i)\s+[-–]\s+(?:[^-–]*\b(?:remaster(?:ed)?|mono|stereo|single version|album version|original mix|radio edit|radio mix|bonus track|deluxe)\b|(?:feat\.?|ft\.?|with|from)\s).*$").expect("a pattern"));
    BEHIND.replace(title, "").trim().to_owned()
}

/// "Jax Jones, Years & Years feat. MNEK": each of them.
fn names(artist: &str) -> Vec<String> {
    static BETWEEN: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"(?i)\s*(?:[,;、/]|\s&\s|\sx\s|\sfeat\.?\s|\sft\.?\s)\s*").expect("a pattern"));
    BETWEEN.split(artist).map(str::trim).filter(|n| !n.is_empty()).map(str::to_owned).collect()
}

pub(super) struct Want { title: String, by: Vec<String>, len: i64, version: bool }

impl Want {
    pub(super) fn of(title: &str, artist: &str, len: i64) -> Option<Self> {
        let t = bare(title);
        if flat(&t).is_empty() { return None; }
        Some(Self { version: keeps(&t), title: t, by: names(artist), len })
    }

    /// How likely `s` is it, to about 100. 0: another song.
    fn fits(&self, s: &Value) -> i32 {
        let (title, by) = (str(&s["title"]), str(&s["artist"]));
        let (titles, artists) = parts(title, by);
        let (mine, whole) = (plain(&self.title), flat(&self.title));
        let theirs: Vec<String> = titles.iter().map(|t| plain(t)).chain([plain(title), flat(title)]).filter(|t| !t.is_empty()).collect();
        // (a title that is all in brackets has nothing left without them)
        let mine = if mine.is_empty() { whole.clone() } else { mine };
        let mut n = if theirs.iter().any(|t| *t == mine || *t == whole) { 50 }
            else if mine.chars().count() >= 4 && theirs.iter().any(|t| t.contains(&mine)) { 30 } else { return 0 };
        let who: Vec<String> = artists.iter().cloned().chain(names(by.strip_suffix(" - Topic").unwrap_or(by))).map(|a| flat(&a)).filter(|a| !a.is_empty()).collect();
        let want: Vec<String> = self.by.iter().map(|a| flat(a)).filter(|a| !a.is_empty()).collect();
        let said = flat(title);
        n += if want.iter().any(|w| who.iter().any(|a| alike(a, w))) { 30 }
            else if want.iter().any(|w| w.chars().count() >= 3 && said.contains(w.as_str())) { 20 } else { 0 };
        let len = s["len"].as_i64().unwrap_or(0);
        n += if self.len <= 0 || len <= 0 { 5 } else {
            match (self.len - len).abs() { 0..=2 => 25, 3..=5 => 18, 6..=12 => 8, 13..=30 => 0, _ => -25 }
        };
        if self.version != keeps(title) { n -= 40; }
        // the recording itself, before a video of it
        if by.ends_with(" - Topic") || !str(&s["album"]).is_empty() { n += 8; }
        n.max(0)
    }

    /// The best of `found`; of two alike, the one YouTube has first.
    pub(super) fn best(&self, found: impl IntoIterator<Item = Value>, so_far: Option<(i32, Value)>) -> Option<(i32, Value)> {
        found.into_iter().map(|s| (self.fits(&s), s)).fold(so_far, |b, (n, s)| if n > b.as_ref().map_or(0, |b| b.0) { Some((n, s)) } else { b })
    }
}

/// A song found by searching: its line says "Artist • Album • 3:38".
fn found(r: &Value) -> Option<Value> {
    let mut s = row(r)?;
    for run in columns(r).into_iter().skip(1).flat_map(|c| list(&c["runs"])) {
        let (said, to) = (str(&run["text"]), goes_to(run));
        if to.starts_with("MPRE") { s["album"] = said.into(); s["albumId"] = to.into(); }
        else if s["len"] == 0 && said.contains(':') { s["len"] = clock(said).into(); }
    }
    Some(s)
}

/// What asks for the rest of a list.
fn onward(d: &Value) -> String {
    let old = str(&first(d, "nextContinuationData")["continuation"]);
    if old.is_empty() { str(&first(d, "continuationCommand")["token"]).to_owned() } else { old.to_owned() }
}

impl Music {
    /// {song, sure}; {} when there is no such song; None when YouTube didn't answer, so it can be asked again.
    pub(super) async fn same(&self, title: &str, artist: &str, len: i64, at: At<'_>) -> Option<Value> {
        let Some(want) = Want::of(title, artist, len) else { return Some(json!({})) };
        let words = [want.title.as_str(), want.by.first().map_or("", String::as_str)].join(" ");
        let mut best = None;
        let (mut heard, mut videos) = (false, Vec::new());
        if self.shut.load(Ordering::Relaxed) < SHUT {
            if let Some(d) = self.youtube.music("search", json!({ "query": words, "params": SONGS }), at.hl, at.gl).await {
                heard = true;
                let songs: Vec<Value> = all(&d, "musicResponsiveListItemRenderer").into_iter().filter_map(found).collect();
                if songs.is_empty() { self.shut.fetch_add(1, Ordering::Relaxed); } else { self.shut.store(0, Ordering::Relaxed); }
                best = want.best(songs, best);
            }
        }
        if best.as_ref().is_none_or(|b| b.0 < SURE) && let Some(v) = self.asked_videos(&words, 1, at).await {
            heard = true;
            let found: Vec<Value> = v.iter().filter(|v| v["liveNow"] != true && v["short"] != true).map(from_video).collect();
            best = want.best(self.only_songs(found.clone(), 0, at).await, best);
            videos = found;
        }
        if !heard { return None; }
        // on an album, where the title may be written as the artist writes it
        if best.as_ref().is_none_or(|b| b.0 < SURE) && !want.by.is_empty() {
            best = want.best(self.song_of(&want.title, &want.by[0], len, at).await, best);
        }
        // (there is no recording of it here: a video of it, better than nothing)
        if best.as_ref().is_none_or(|b| b.0 < MAYBE) { best = want.best(videos, best); }
        if best.as_ref().is_none_or(|b| b.0 < MAYBE) && self.youtube.turned_away() { return None; }
        Some(best.filter(|b| b.0 >= MAYBE).map_or_else(|| json!({}), |(n, s)| json!({ "song": s, "sure": n >= SURE })))
    }

    /// A page of YouTube's own search for videos. None: no answer.
    pub(super) async fn asked_videos(&self, words: &str, page: u32, at: At<'_>) -> Option<Vec<Value>> {
        let q = url::form_urlencoded::Serializer::new(String::new())
            .extend_pairs([("q", words), ("type", "video"), ("page", &page.to_string()), ("hl", at.hl), ("region", at.gl)]).finish();
        let (status, found) = self.youtube.read("/api/v1/search", &q).await;
        (status == 200).then(|| list(&found).iter().filter(|v| v["type"] == "video").cloned().collect())
    }

    /// One kind of thing, a page after the other: {songs, cards, next}. `next`: what the last page said, "" for the first.
    pub(super) async fn narrowed(&self, words: &str, only: &str, next: &str, at: At<'_>) -> Option<Value> {
        let params = match only { "artists" => ARTISTS, "albums" => ALBUMS, "playlists" => super::shelves::PLAYLISTS, _ => "" };
        if params.is_empty() {
            // (the first page of the songs is the search's own)
            let n: u32 = next.parse().unwrap_or(1).clamp(1, 20);
            if only == "songs" {
                let (songs, more) = self.tracks(words, n, at).await?;
                return Some(json!({ "songs": songs, "cards": [], "next": if more && n < 20 { (n + 1).to_string() } else { String::new() } }));
            }
            let videos = self.asked_videos(words, n, at).await?;
            let songs: Vec<Value> = videos.iter().filter(|v| v["liveNow"] != true && v["isUpcoming"] != true && v["short"] != true)
                .map(from_video).collect();
            let next = if videos.is_empty() || n == 20 { String::new() } else { (n + 1).to_string() };
            return Some(json!({ "songs": songs, "cards": [], "next": next }));
        }
        let body = if next.is_empty() { json!({ "query": words, "params": params }) } else { json!({ "continuation": next }) };
        let d = self.youtube.music("search", body, at.hl, at.gl).await?;
        let kind = only.trim_end_matches('s');
        let found: Vec<Value> = cards(&d).into_iter().filter(|c| c["kind"] == kind).collect();
        let next = if found.is_empty() { String::new() } else { onward(&d) };
        Some(json!({ "songs": [], "cards": found, "next": next }))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn s(title: &str, artist: &str, len: i64) -> Value { json!({ "id": title, "title": title, "artist": artist, "len": len, "album": "" }) }

    #[test]
    fn what_stands_behind_a_title() {
        for (t, b) in [("Here Comes the Sun - Remastered 2009", "Here Comes the Sun"), ("One - Radio Edit", "One"), ("Hey - feat. B", "Hey"),
            ("Song - Live at Wembley", "Song - Live at Wembley"), ("Anti-Hero", "Anti-Hero"), ("7 rings", "7 rings")] { assert_eq!(bare(t), b); }
        assert_eq!(names("Jax Jones, Years & Years feat. MNEK"), ["Jax Jones", "Years", "Years", "MNEK"]);
    }

    #[test]
    fn the_recording_and_not_something_like_it() {
        let w = Want::of("Blueming", "IU", 217).unwrap();
        let (song, video, cover, other) = (s("Blueming", "IU - Topic", 218), s("[MV] IU(아이유) _ Blueming(블루밍)", "1theK (원더케이)", 232), s("IU - Blueming (Cover)", "Someone", 217), s("Palette", "IU - Topic", 217));
        assert!(w.fits(&song) >= SURE && w.fits(&song) > w.fits(&video));
        assert!(w.fits(&video) >= MAYBE && w.fits(&cover) < SURE);
        assert_eq!(w.fits(&other), 0);
        let got = w.best([video, cover, other, song.clone()], None).unwrap();
        assert_eq!(got.1, song);
        assert!(w.best([s("x", "y", 1)], None).is_none());
        // a live one is asked for, and is found
        let live = Want::of("Song - Live", "A", 200).unwrap();
        assert!(live.fits(&s("Song (Live)", "A", 200)) > live.fits(&s("Song", "A", 200)));
    }

    #[test]
    fn a_song_of_a_search() {
        let run = |t: &str, to: &str| json!({ "text": t, "navigationEndpoint": { "browseEndpoint": { "browseId": to } } });
        let r = json!({ "playlistItemData": { "videoId": "dQw4w9WgXcQ" }, "flexColumns": [
            { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [{ "text": "Blueming" }] } } },
            { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [run("IU", "UC1"), { "text": " • " }, run("Love poem", "MPREb_1"), { "text": " • " }, { "text": "3:37" }] } } }] });
        let s = found(&r).unwrap();
        assert_eq!((str(&s["artist"]), str(&s["album"]), s["len"].as_i64()), ("IU", "Love poem", Some(217)));
    }
}
