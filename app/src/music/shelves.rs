//! YouTube Music's home, explore, search suggestions and what is related to a song. Where home is closed to a country, the
//! pages are made from what this person has listened to instead.
use std::collections::{HashMap, HashSet};
use std::sync::{Arc, PoisonError};
use std::time::{Duration, Instant};

use futures_util::future::join_all;
use serde_json::{Value, json};

use super::titles::plain;
use super::{ALBUMS, At, Music, alike, art, by_whom, cards, from_video, goes_to, kind, row, song};
use crate::library::Library;
use crate::youtube::tree::{all, first, is_name, is_video, list, str, txt};
use crate::youtube::{Asked, asked};

const HOUR: Duration = Duration::from_secs(3600);
/// A search narrowed to people's playlists.
pub(super) const PLAYLISTS: &str = "EgeKAQQoAEABahAQEBAQBRAJEAoQBBAVEA4QEQ==";
/// The moods offered where YouTube Music's own aren't.
const MOODS: [&str; 4] = ["Chill", "Focus", "Workout", "Party"];

/// The songs this person has played and liked, the newest first.
#[derive(Default)]
pub(super) struct Heard { pub(super) recent: Vec<Value>, pub(super) likes: Vec<Value> }

impl Heard {
    fn of(library: &Library) -> Self {
        let state = library.state();
        let lists = state.get("music").unwrap_or(&Value::Null);
        Self { recent: list(&lists["recent"]).to_vec(), likes: list(&lists["likes"]).to_vec() }
    }

    pub(super) fn all(&self) -> impl Iterator<Item = &Value> { self.recent.iter().chain(&self.likes) }

    /// The artists played the most, the most first; as often: the one heard last.
    fn artists(&self, most: usize) -> Vec<String> {
        let mut count: HashMap<&str, (usize, usize)> = HashMap::new();
        for (i, s) in self.all().enumerate() {
            let name = str(&s["artist"]).split(',').next().unwrap_or("").trim();
            if !name.is_empty() { count.entry(name).or_insert((0, i)).0 += 1; }
        }
        let mut by: Vec<_> = count.into_iter().collect();
        by.sort_by_key(|(_, (n, i))| (usize::MAX - n, *i));
        by.into_iter().take(most).map(|(name, _)| name.to_owned()).collect()
    }
}

// ------------------------------------------------------------------ reading

/// An entry of a carousel or of the suggestions: a song (true) or a card.
fn entry(c: &Value) -> Option<(bool, Value)> {
    let r = &c["musicResponsiveListItemRenderer"];
    if !r.is_null() {
        return match r["navigationEndpoint"]["browseEndpoint"]["browseId"].is_string() {
            true => cards(c).pop().map(|card| (false, card)),
            false => row(r).map(|s| (true, s)),
        };
    }
    let t = &c["musicTwoRowItemRenderer"];
    let go = &t["navigationEndpoint"];
    let (title, sub) = (txt(&t["title"]), txt(&t["subtitle"]));
    if title.is_empty() { return None; }
    let cover = art(&t["thumbnailRenderer"]);
    if let Some(id) = go["browseEndpoint"]["browseId"].as_str() {
        return Some((false, json!({ "id": id, "title": title, "sub": sub, "art": cover, "kind": kind(&go["browseEndpoint"]) })));
    }
    let id = str(&go["watchEndpoint"]["videoId"]);
    if !is_video(id) { return None; }
    // "Song • Artist", or "Artist • 1.2M views"
    let by: Vec<&Value> = list(&t["subtitle"]["runs"]).iter().filter(|x| goes_to(x).starts_with("UC")).collect();
    let artist = match by.is_empty() {
        true => sub.split('•').next().unwrap_or("").trim().to_owned(),
        false => by.iter().map(|x| str(&x["text"])).collect::<Vec<_>>().join(", "),
    };
    Some((true, song(id, &title, &artist, by.first().map_or("", |a| goes_to(a)), 0, &cover)))
}

/// A shelf as the window draws it: its songs, or its cards when those are the most of it.
fn shelf(title: &str, sub: &str, songs: Vec<Value>, cards: Vec<Value>) -> Option<Value> {
    if songs.is_empty() && cards.is_empty() { return None; }
    let kind = if songs.len() >= cards.len() { "songs" } else { "cards" };
    Some(json!({ "title": title, "sub": sub, "kind": kind, "songs": songs, "cards": cards }))
}

fn shelves(d: &Value) -> Vec<Value> {
    all(d, "musicCarouselShelfRenderer").into_iter().filter_map(|s| {
        let head = &s["header"]["musicCarouselShelfBasicHeaderRenderer"];
        let (mut songs, mut cards) = (Vec::new(), Vec::new());
        for (is_song, v) in list(&s["contents"]).iter().filter_map(entry) { if is_song { songs.push(v) } else { cards.push(v) } }
        shelf(&txt(&head["title"]), &txt(&head["strapline"]), songs, cards)
    }).collect()
}

/// Home's chips: each mood and what asks for it.
fn moods(d: &Value) -> Vec<Value> {
    all(d, "chipCloudChipRenderer").into_iter().filter_map(|c| {
        let params = c["navigationEndpoint"]["browseEndpoint"]["params"].as_str()?;
        Some(json!({ "title": txt(&c["text"]), "params": params }))
    }).collect()
}

fn is_params(s: &str) -> bool { s.len() <= 600 && s.bytes().all(|b| b.is_ascii_alphanumeric() || b"%=-_".contains(&b)) }

/// The language and region of the answers.
fn places(q: &Asked) -> (String, String) {
    let hl = asked(q, "hl");
    let fine = (2..=7).contains(&hl.len()) && hl.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-');
    let gl = asked(q, "region").to_ascii_uppercase();
    let gl = if gl.len() == 2 && gl.bytes().all(|b| b.is_ascii_uppercase()) { gl } else { "US".into() };
    (if fine { hl.to_owned() } else { "en".into() }, gl)
}

// ------------------------------------------------------------------ asking

impl Music {
    /// A kept answer no older than `age`.
    pub(super) fn young(&self, key: &str, age: Duration) -> Option<Arc<Value>> {
        let kept = self.kept.lock().unwrap_or_else(PoisonError::into_inner);
        kept.get(key).filter(|(at, _): &&(Instant, Arc<Value>)| at.elapsed() < age).map(|(_, v)| v.clone())
    }

    /// The songs YouTube plays after one.
    pub(super) async fn radio(&self, id: &str, at: At<'_>) -> Vec<Value> {
        if !is_video(id) { return Vec::new(); }
        let found = self.youtube.beside(&format!("RDAMVM{id}"), id, at.hl, at.gl).await.unwrap_or_default();
        let songs = found.iter().filter(|v| str(&v["videoId"]) != id && v["lengthSeconds"].as_i64().unwrap_or(0) > 0).map(from_video).collect();
        self.only_songs(songs, 4, at).await
    }

    async fn playlists(&self, word: &str, at: At<'_>) -> Option<Value> {
        let found = self.find(&format!("{word} playlist"), PLAYLISTS, at).await;
        shelf(word, "", Vec::new(), found.into_iter().filter(|c| c["kind"] == "playlist").take(12).collect())
    }

    async fn albums_of(&self, artists: &[String], at: At<'_>) -> Option<Value> {
        let found = join_all(artists.iter().map(|name| async move {
            let want = plain(name);
            let mut albums = self.find(name, ALBUMS, at).await;
            albums.retain(|a| a["kind"] == "album" && by_whom(a).into_iter().map(plain).any(|x| !x.is_empty() && alike(&x, &want)));
            albums.truncate(4);
            albums
        })).await;
        shelf("Albums by artists you play", "", Vec::new(), found.into_iter().flatten().collect())
    }

    async fn similar(&self, seeds: &[Value], heard: &Heard, at: At<'_>) -> Vec<Value> {
        let had: HashSet<&str> = heard.all().map(|s| str(&s["id"])).collect();
        let found = join_all(seeds.iter().map(|s| self.radio(str(&s["id"]), at))).await;
        seeds.iter().zip(found).filter_map(|(seed, mut songs)| {
            songs.retain(|s| !had.contains(str(&s["id"])));
            songs.truncate(20);
            shelf("Similar songs", str(&seed["title"]), songs, Vec::new())
        }).collect()
    }

    /// A page made from the listening. Home takes the last songs and two moods; explore other songs and all the moods.
    async fn made(&self, explore: bool, heard: &Heard, at: At<'_>) -> Vec<Value> {
        let seeds: Vec<Value> = match explore {
            true => heard.likes.iter().chain(heard.recent.iter().skip(2)).take(2).cloned().collect(),
            false => heard.recent.iter().take(2).cloned().collect(),
        };
        let artists = heard.artists(if explore { 6 } else { 3 });
        let words = &MOODS[..if explore { 4 } else { 2 }];
        let (similar, albums, lists) = tokio::join!(
            self.similar(&seeds, heard, at),
            self.albums_of(&artists, at),
            join_all(words.iter().map(|w| self.playlists(w, at))),
        );
        similar.into_iter().chain(albums).chain(lists.into_iter().flatten()).collect()
    }

    /// Home or explore. None: YouTube didn't answer.
    async fn page(&self, explore: bool, mood: &str, heard: &Heard, at: At<'_>) -> Option<Value> {
        let key = format!("page {explore} {} {} {mood} {}", at.hl, at.gl, heard.recent.is_empty());
        if let Some(v) = self.young(&key, HOUR) { return Some(Value::clone(&v)); }
        if let Some(word) = mood.strip_prefix("find:") {
            let word = MOODS.into_iter().find(|m| *m == word)?;
            let found = self.playlists(word, at).await?;
            let moods: Vec<Value> = MOODS.iter().map(|m| json!({ "title": m, "params": format!("find:{m}") })).collect();
            return Some(Value::clone(&self.keep(key, json!({ "open": false, "moods": moods, "shelves": [found] }))));
        }
        let mut body = json!({ "browseId": if explore { "FEmusic_explore" } else { "FEmusic_home" } });
        if !explore && !mood.is_empty() && is_params(mood) { body["params"] = mood.into(); }
        let d = self.youtube.music("browse", body, at.hl, at.gl).await?;
        let (mut found, chips) = (shelves(&d), moods(&d));
        let open = !found.is_empty();
        // closed here: the page is only a notice. Anything else without a shelf is a page that couldn't be read
        if !open && first(&d, "messageRenderer").is_null() { return None; }
        let out = if open {
            // home comes a few shelves at a time
            let mut next = str(&first(&d, "nextContinuationData")["continuation"]).to_owned();
            for _ in 0..2 {
                if explore || next.is_empty() { break; }
                let Some(more) = self.youtube.music("browse", json!({ "continuation": next }), at.hl, at.gl).await else { break };
                found.extend(shelves(&more));
                next = str(&first(&more, "nextContinuationData")["continuation"]).to_owned();
            }
            json!({ "open": true, "moods": chips, "shelves": self.only_song_shelves(found, at).await })
        } else {
            let moods: Vec<Value> = MOODS.iter().map(|m| json!({ "title": m, "params": format!("find:{m}") })).collect();
            json!({ "open": false, "moods": moods, "shelves": self.made(explore, heard, at).await })
        };
        if list(&out["shelves"]).is_empty() { return Some(out); }
        Some(Value::clone(&self.keep(key, out)))
    }

    async fn suggest(&self, words: &str, at: At<'_>) -> Option<Value> {
        let key = format!("suggest {} {} {words}", at.hl, at.gl);
        if let Some(v) = self.young(&key, HOUR) { return Some(Value::clone(&v)); }
        let d = self.youtube.music("music/get_search_suggestions", json!({ "input": words }), at.hl, at.gl).await?;
        let said: Vec<String> = all(&d, "searchSuggestionRenderer").into_iter()
            .map(|s| txt(&s["suggestion"])).filter(|t| !t.is_empty()).collect();
        let (mut songs, mut cards) = (Vec::new(), Vec::new());
        let items = all(&d, "musicResponsiveListItemRenderer").into_iter().map(|r| json!({ "musicResponsiveListItemRenderer": r }));
        for (is_song, v) in items.filter_map(|c| entry(&c)) { if is_song { songs.push(v) } else { cards.push(v) } }
        let songs = self.only_songs(songs, 2, at).await;
        Some(Value::clone(&self.keep(key, json!({ "words": said, "songs": songs, "cards": cards }))))
    }

    async fn related(&self, id: &str, at: At<'_>) -> Option<Value> {
        let key = format!("related {} {} {id}", at.hl, at.gl);
        if let Some(v) = self.young(&key, HOUR) { return Some(Value::clone(&v)); }
        let next = self.youtube.music("next", json!({ "videoId": id, "isAudioOnly": true }), at.hl, at.gl).await?;
        let page = all(&next, "browseEndpoint").into_iter().map(|b| str(&b["browseId"])).find(|b| b.starts_with("MPTR") && is_name(b));
        let found = match page {
            Some(page) => shelves(&self.youtube.music("browse", json!({ "browseId": page }), at.hl, at.gl).await?),
            None => Vec::new(),
        };
        let found = self.only_song_shelves(found, at).await;
        Some(Value::clone(&self.keep(key, json!({ "shelves": found }))))
    }

    /// GET /api/p/yt/music/{front, explore, suggest, related, mixes}
    pub async fn shelves(&self, what: &str, q: &Asked, library: &Library) -> (u16, Value) {
        let (hl, gl) = places(q);
        let at = At { hl: &hl, gl: &gl };
        let got = match what {
            "suggest" => {
                let words: String = asked(q, "q").split_whitespace().collect::<Vec<_>>().join(" ").chars().take(100).collect();
                if words.is_empty() { return (200, json!({ "words": [], "songs": [], "cards": [] })); }
                self.suggest(&words, at).await
            }
            "related" => {
                let id = asked(q, "v");
                if !is_video(id) { return (400, json!({ "error": "bad song" })); }
                self.related(id, at).await
            }
            "mixes" => Some(self.mixes(&Heard::of(library), at).await),
            _ => {
                let (explore, heard) = (what == "explore", Heard::of(library));
                match self.page(explore, asked(q, "mood"), &heard, at).await {
                    // always as of now, never the kept one
                    Some(mut page) if !explore && page["open"] == false && asked(q, "mood").is_empty() => {
                        let again = self.only_songs(heard.recent.iter().take(30).cloned().collect(), 4, at).await;
                        if let (Some(again), Some(have)) = (shelf("Listen again", "", again, Vec::new()), page["shelves"].as_array_mut()) { have.insert(0, again); }
                        Some(page)
                    }
                    page => page,
                }
            }
        };
        got.map_or_else(|| (502, json!({ "error": if self.youtube.turned_away() { super::REFUSES } else { "YouTube didn't answer" } })), |v| (200, v))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_video_and_an_album_in_a_carousel() {
        let two = |go: Value| json!({ "musicTwoRowItemRenderer": { "title": { "runs": [{ "text": "T" }] },
            "subtitle": { "runs": [{ "text": "IU • 3M views" }] }, "navigationEndpoint": go } });
        let (is_song, s) = entry(&two(json!({ "watchEndpoint": { "videoId": "dQw4w9WgXcQ" } }))).unwrap();
        assert!(is_song && s["artist"] == "IU");
        let (is_song, c) = entry(&two(json!({ "browseEndpoint": { "browseId": "MPREb_abcdefgh" } }))).unwrap();
        assert!(!is_song && c["id"] == "MPREb_abcdefgh");
        assert!(entry(&json!({ "somethingNew": {} })).is_none());
    }

    #[test]
    fn the_most_played_artists() {
        let by = |a: &str| json!({ "artist": a });
        let heard = Heard { recent: vec![by("A"), by("B, C"), by("B")], likes: vec![by("")] };
        assert_eq!(heard.artists(3), ["B", "A"]);
    }
}
