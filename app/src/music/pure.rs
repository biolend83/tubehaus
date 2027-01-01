//! Only the song itself. YouTube Music says of every video what it is: a recording with nothing but its cover, a music
//! video, or what somebody put up. Its own list of songs is closed in some countries (Korea), and YouTube's search and mixes
//! are full of music videos, stages and trailers: so everything the music mode shows is looked at here first.
use std::collections::{HashMap, HashSet};
use std::sync::PoisonError;

use futures_util::future::join_all;
use serde_json::{Value, json};

use super::same::{SURE, Want};
use super::titles::{halves, in_sight, keeps, once, parts, performer, plain};
use super::{At, Music, alike, art, from_video, goes_to, song};
use crate::youtube::tree::{all, first, is_video, list, str, txt};

/// So many are asked about in one go.
const AT_ONCE: usize = 50;
/// So many answers are remembered (what a video is doesn't change).
const MOST: usize = 20_000;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) enum Kind {
    /// the recording, as on its album
    Song,
    /// an official music video, or another official upload
    Video,
    /// anything else
    Other,
}

impl Kind {
    fn of(said: &str) -> Self {
        match said {
            "MUSIC_VIDEO_TYPE_ATV" | "MUSIC_VIDEO_TYPE_PRIVATELY_OWNED_TRACK" => Self::Song,
            "MUSIC_VIDEO_TYPE_OMV" | "MUSIC_VIDEO_TYPE_OFFICIAL_SOURCE_MUSIC" => Self::Video,
            _ => Self::Other,
        }
    }
    pub(super) fn name(self) -> &'static str { match self { Self::Song => "song", Self::Video => "video", Self::Other => "other" } }
}

/// What a song may be called: its title, and the one in brackets behind it ("Good Day (좋은 날)").
fn names(s: &Value) -> HashSet<String> {
    let title = str(&s["title"]);
    let (titles, _) = parts(title, "");
    let two = halves(title).map_or([""; 2], |(a, b)| [a, b]);
    titles.iter().map(String::as_str).chain(two).chain([title]).map(plain).filter(|n| n.chars().count() >= 2).collect()
}

/// Whether two are the same song, maybe written in two languages: a name in common, and as long as each other or by the
/// same artist.
fn twins(a: &Value, b: &Value) -> bool {
    let len = |s: &Value| s["len"].as_i64().unwrap_or(0);
    let by = |s: &Value| plain(str(&s["artist"]));
    keeps(str(&a["title"])) == keeps(str(&b["title"])) && !names(a).is_disjoint(&names(b))
        && ((len(a) > 0 && (len(a) - len(b)).abs() <= 2) || (!by(a).is_empty() && alike(&by(a), &by(b))))
}

/// Every song once: of two alike, the one that came first.
pub(super) fn once_each(songs: Vec<Value>) -> Vec<Value> {
    let mut out: Vec<Value> = Vec::with_capacity(songs.len());
    for s in songs { if !out.iter().any(|o| o["id"] == s["id"] || twins(o, &s)) { out.push(s); } }
    out
}

/// Those of `songs` that aren't among `had` yet, by their names.
pub(super) fn unknown(songs: Vec<Value>, had: &[&Value]) -> Vec<Value> {
    let names_had: HashSet<String> = had.iter().flat_map(|s| names(s)).collect();
    songs.into_iter().filter(|s| names(s).is_disjoint(&names_had)).collect()
}

pub(super) fn ids(songs: &[Value]) -> Vec<String> { songs.iter().map(|s| str(&s["id"]).to_owned()).collect() }

/// A recording found among the videos, written as an album would.
fn tidy(mut s: Value, hl: &str) -> Value {
    s["title"] = once(str(&s["title"]), hl).into();
    s["artist"] = performer(str(&s["artist"])).into();
    s
}

/// What stays of a song that isn't a music video to be turned into one: itself, if it is a recording; or if YouTube didn't
/// answer, and its title doesn't give away a video.
fn sifted(s: Value, kind: Option<Kind>, hl: &str) -> Option<Value> {
    match kind {
        Some(Kind::Song) => Some(tidy(s, hl)),
        Some(_) => None,
        None => Some(s).filter(|s| !in_sight(str(&s["title"]))),
    }
}

/// "3:16", "1:02:03" in seconds.
fn seconds(t: &str) -> i64 { t.split(':').try_fold(0, |n, p| p.trim().parse::<i64>().ok().map(|p| n * 60 + p)).unwrap_or(0) }

/// A song as YouTube Music's player names it: with who sings it, its album and that album's cover.
fn named(d: &Value, id: &str) -> Option<Value> {
    let p = all(d, "playlistPanelVideoRenderer").into_iter().find(|p| str(&p["videoId"]) == id)?;
    let runs = list(&p["longBylineText"]["runs"]);
    let by: Vec<(&str, &str)> = runs.iter().map(|r| (str(&r["text"]), goes_to(r))).collect();
    let singers: Vec<&(&str, &str)> = by.iter().filter(|r| r.1.starts_with("UC")).collect();
    let artist = if singers.is_empty() { by.iter().map(|r| r.0).take_while(|t| !t.contains('•')).collect::<String>() } else { singers.iter().map(|r| r.0).collect::<Vec<_>>().join(", ") };
    let album = by.iter().find(|r| r.1.starts_with("MPRE")).copied().unwrap_or_default();
    let title = txt(&p["title"]);
    if title.is_empty() { return None; }
    let mut s = song(id, &title, artist.trim(), singers.first().map_or("", |r| r.1), seconds(&txt(&p["lengthText"])), &art(&p["thumbnail"]));
    (s["album"], s["albumId"]) = (album.0.into(), album.1.into());
    Some(s)
}

impl Music {
    /// The name, the album and the cover of a recording. {} when it is none, or has no album.
    pub(super) async fn about(&self, id: &str, at: At<'_>) -> Option<Value> {
        let d = self.youtube.music("next", json!({ "videoId": id, "isAudioOnly": true }), at.hl, at.gl).await?;
        let said = str(&first(all(&d, "playlistPanelVideoRenderer").into_iter().find(|p| str(&p["videoId"]) == id)?, "watchEndpointMusicConfig")["musicVideoType"]).to_owned();
        if !said.is_empty() { self.kinds.lock().unwrap_or_else(PoisonError::into_inner).insert(id.to_owned(), Kind::of(&said)); }
        Some(match named(&d, id).filter(|s| Kind::of(&said) == Kind::Song && !str(&s["albumId"]).is_empty()) { Some(s) => json!({ "song": s }), None => json!({}) })
    }

    /// What each of `ids` is. One that is missing: YouTube didn't say.
    pub(super) async fn kinds(&self, ids: Vec<String>, at: At<'_>) -> HashMap<String, Kind> {
        let (mut out, mut ask) = (HashMap::new(), Vec::new());
        {
            let known = self.kinds.lock().unwrap_or_else(PoisonError::into_inner);
            let mut had = HashSet::new();
            for id in ids {
                if !is_video(&id) || !had.insert(id.clone()) { continue; }
                match known.get(&id) { Some(k) => { out.insert(id, *k); } None => ask.push(id) }
            }
        }
        if ask.is_empty() { return out; }
        let got = join_all(ask.chunks(AT_ONCE).map(|some| self.youtube.music("music/get_queue", json!({ "videoIds": some }), at.hl, at.gl))).await;
        let mut known = self.kinds.lock().unwrap_or_else(PoisonError::into_inner);
        if known.len() > MOST { known.clear(); }
        for d in got.iter().flatten() {
            for p in all(d, "playlistPanelVideoRenderer") {
                let (id, said) = (str(&p["videoId"]), str(&first(p, "watchEndpointMusicConfig")["musicVideoType"]));
                if !is_video(id) || said.is_empty() { continue; }
                known.insert(id.to_owned(), Kind::of(said));
                out.insert(id.to_owned(), Kind::of(said));
            }
        }
        out
    }

    /// The recordings among `songs`, in their order, each once. Of the music videos, up to `turn` are turned into the
    /// recording they are of; the others go.
    pub(super) async fn only_songs(&self, songs: Vec<Value>, turn: usize, at: At<'_>) -> Vec<Value> {
        let kinds = self.kinds(ids(&songs), at).await;
        let mut left = turn;
        let found = join_all(songs.into_iter().map(|s| {
            let kind = kinds.get(str(&s["id"])).copied();
            let may = kind == Some(Kind::Video) && left > 0;
            if may { left -= 1; }
            async move {
                if !may { return sifted(s, kind, at.hl); }
                self.recording(str(&s["title"]), str(&s["artist"]), s["len"].as_i64().unwrap_or(0), at).await
            }
        })).await;
        once_each(found.into_iter().flatten().collect())
    }

    /// The same for the songs of a page's shelves. A shelf with nothing left goes.
    pub(super) async fn only_song_shelves(&self, shelves: Vec<Value>, at: At<'_>) -> Vec<Value> {
        // (all of them in one question)
        self.kinds(shelves.iter().flat_map(|s| ids(list(&s["songs"]))).collect(), at).await;
        let mut out = Vec::with_capacity(shelves.len());
        for mut s in shelves {
            let songs = self.only_songs(list(&s["songs"]).to_vec(), 0, at).await;
            let cards = list(&s["cards"]).len();
            if songs.is_empty() && cards == 0 { continue; }
            s["kind"] = if songs.len() >= cards { "songs" } else { "cards" }.into();
            s["songs"] = songs.into();
            out.push(s);
        }
        out
    }

    /// A page of the recordings a search finds, and whether there may be another. None: no answer.
    pub(super) async fn tracks(&self, words: &str, page: u32, at: At<'_>) -> Option<(Vec<Value>, bool)> {
        // (YouTube puts recordings on channels called "… - Topic": with that word they come first)
        let found = self.asked_videos(&format!("{words} topic"), page, at).await?;
        let songs: Vec<Value> = found.iter().filter(|v| v["liveNow"] != true && v["isUpcoming"] != true && v["short"] != true)
            .filter(|v| matches!(v["lengthSeconds"].as_i64().unwrap_or(0), 0 | 60..=1200)).map(from_video).collect();
        let kinds = self.kinds(ids(&songs), at).await;
        let songs = songs.into_iter().filter_map(|s| { let kind = kinds.get(str(&s["id"])).copied(); sifted(s, kind, at.hl) }).collect();
        Some((once_each(songs), !found.is_empty()))
    }

    /// The recording a music video is of: on an album, or among the recordings by themselves.
    pub(super) async fn recording(&self, title: &str, channel: &str, len: i64, at: At<'_>) -> Option<Value> {
        let key = format!("recording {} {} {title}\n{channel}\n{len}", at.hl, at.gl);
        if let Some((true, v)) = self.had(&key) { return Some(Value::clone(&v)).filter(|v| v["id"].is_string()); }
        let mut found = self.song_of(title, channel, len, at).await;
        if found.is_none() && !keeps(title) {
            let (titles, artists) = parts(title, channel);
            if let (Some(t), Some(a)) = (titles.first(), artists.first()) && let Some(want) = Want::of(t, a, 0) {
                let (tracks, _) = self.tracks(&format!("{t} {a}"), 1, at).await?;
                // (a video may leave some of the song out, or have a story around it; much longer it is another one)
                let near = tracks.into_iter().filter(|s| len == 0 || s["len"].as_i64().unwrap_or(0) <= len + 45);
                found = want.best(near, None).filter(|b| b.0 >= SURE).map(|b| b.1);
            }
        }
        // (that there is none is worth remembering too)
        self.keep(key, found.clone().unwrap_or_else(|| json!({})));
        found
    }

    /// An album whose page names music videos: the recordings in their place, from the list that plays when one presses Play.
    pub(super) async fn recorded(&self, mut a: Value, kinds: &HashMap<String, Kind>, at: At<'_>) -> Value {
        let list_id = str(&a["list"]).to_owned();
        if list_id.is_empty() || !list(&a["songs"]).iter().any(|s| kinds.get(str(&s["id"])).is_some_and(|k| *k != Kind::Song)) { return a; }
        let Some(sound) = self.youtube.beside(&list_id, "", at.hl, at.gl).await else { return a };
        let whole = sound.len() == list(&a["songs"]).len();
        for (i, s) in a["songs"].as_array_mut().into_iter().flatten().enumerate() {
            if kinds.get(str(&s["id"])).is_none_or(|k| *k == Kind::Song) { continue; }
            let want = names(s);
            let it = sound.get(i).filter(|_| whole).or_else(|| sound.iter().find(|v| !names(&from_video(v)).is_disjoint(&want)));
            let Some(v) = it.filter(|v| is_video(str(&v["videoId"]))) else { continue };
            s["id"] = v["videoId"].clone();
            if let Some(n) = v["lengthSeconds"].as_i64().filter(|n| *n > 0) { s["len"] = n.into(); }
        }
        a
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn s(id: &str, title: &str, artist: &str, len: i64) -> Value { json!({ "id": id, "title": title, "artist": artist, "len": len }) }

    #[test]
    fn what_a_video_is() {
        assert_eq!(Kind::of("MUSIC_VIDEO_TYPE_ATV"), Kind::Song);
        assert_eq!(Kind::of("MUSIC_VIDEO_TYPE_OMV"), Kind::Video);
        assert_eq!(Kind::of("MUSIC_VIDEO_TYPE_UGC"), Kind::Other);
        assert_eq!(Kind::of(""), Kind::Other);
    }

    #[test]
    fn a_song_as_the_player_names_it() {
        let run = |t: &str, to: &str| json!({ "text": t, "navigationEndpoint": { "browseEndpoint": { "browseId": to } } });
        let d = json!({ "contents": [{ "playlistPanelVideoRenderer": {
            "videoId": "es6bbfAjk3I", "title": { "runs": [{ "text": "Celebrity" }] }, "lengthText": { "runs": [{ "text": "3:16" }] },
            "longBylineText": { "runs": [run("아이유(IU)", "UCTUR0sVEkD8T5MlSHqgaI_Q"), { "text": " • " }, run("IU 5th Album 'LILAC'", "MPREb_iG5q5DIdhdA"), { "text": " • " }, { "text": "2021년" }] },
        } }] });
        let s = named(&d, "es6bbfAjk3I").unwrap();
        assert_eq!((str(&s["title"]), str(&s["artist"]), str(&s["album"]), str(&s["albumId"]), s["len"].as_i64()), ("Celebrity", "아이유(IU)", "IU 5th Album 'LILAC'", "MPREb_iG5q5DIdhdA", Some(196)));
        assert!(named(&d, "xxxxxxxxxxx").is_none());
        assert_eq!((seconds("1:02:03"), seconds("live")), (3723, 0));
    }

    #[test]
    fn a_song_in_two_languages_is_one() {
        let all = once_each(vec![s("a", "좋은 날", "아이유(IU)", 233), s("b", "Good Day (좋은 날)", "IU", 234), s("c", "Hello", "Adele", 295), s("d", "Hello", "Lionel Richie", 251), s("e", "좋은 날 (Live)", "IU", 233)]);
        assert_eq!(ids(&all), ["a", "c", "d", "e"]);
        // (who else is on it is no name of a song)
        assert_eq!(once_each(vec![s("a", "One (feat. Somebody)", "X", 200), s("b", "Two (feat. Somebody)", "X", 220)]).len(), 2);
        let video = s("v", "[MV] IU(아이유) _ Palette(팔레트) (Feat. G-DRAGON)", "1theK", 219);
        assert!(unknown(vec![video.clone()], &[&s("p", "팔레트 (feat. G-DRAGON)", "아이유", 218)]).is_empty());
        assert_eq!(unknown(vec![video], &[&all[1]]).len(), 1);
    }
}
