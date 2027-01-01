//! The Music tab: artists, albums and songs as YouTube Music has them, radios, lyrics, and which song a video is of.
pub mod hold;
mod credits;
mod lyrics;
mod mixes;
mod pure;
mod same;
mod shelves;
mod titles;

use std::collections::{HashMap, HashSet};
use std::sync::atomic::AtomicU32;
use std::sync::{Arc, Mutex, PoisonError};
use std::time::{Duration, Instant};

use bytes::Bytes;
use futures_util::future::join_all;
use serde_json::{Value, json};

use crate::youtube::tree::{all, biggest, https, is_name, is_video, list, str, txt};
use crate::youtube::words::clock;
use crate::youtube::{Asked, YouTube, agent, asked};
use titles::{keeps, parts, plain};

/// What a search is narrowed to.
const ARTISTS: &str = "EgWKAQIgAWoQEBAQBRAJEAoQBBAVEA4QEQ==";
const ALBUMS: &str = "EgWKAQIYAWoQEBAQBRAJEAoQBBAVEA4QEQ==";
const GOOD: Duration = Duration::from_secs(6 * 3600);
const PICTURES: [&str; 4] = ["lh3.googleusercontent.com", "yt3.googleusercontent.com", "yt3.ggpht.com", "i.ytimg.com"];

pub struct Music { youtube: Arc<YouTube>, http: reqwest::Client, kept: Mutex<HashMap<String, (Instant, Arc<Value>)>>, kinds: Mutex<HashMap<String, pure::Kind>>, shut: AtomicU32 }

/// Who asks: the language and region of the answers.
#[derive(Clone, Copy)]
struct At<'a> { hl: &'a str, gl: &'a str }

// ------------------------------------------------------------------ reading YouTube Music's pages

/// The largest picture below `v`, in a size that stays sharp on a large cover.
fn art(v: &Value) -> String {
    let largest = all(v, "thumbnails").into_iter().flat_map(list).max_by_key(|t| t["width"].as_i64().unwrap_or(0)).map_or("", |t| str(&t["url"]));
    let url = https(largest);
    match url.rfind("=w") {
        Some(i) if url[i + 2..].starts_with(|c: char| c.is_ascii_digit()) => {
            let rest = url[i + 2..].trim_start_matches(|c: char| c.is_ascii_digit());
            match rest.strip_prefix("-h") {
                Some(r) => format!("{}=w544-h544{}", &url[..i], r.trim_start_matches(|c: char| c.is_ascii_digit())),
                None => url,
            }
        }
        _ => url,
    }
}

fn kind(b: &Value) -> &'static str {
    match str(&b["browseEndpointContextSupportedConfigs"]["browseEndpointContextMusicConfig"]["pageType"]) {
        "MUSIC_PAGE_TYPE_ARTIST" | "MUSIC_PAGE_TYPE_USER_CHANNEL" => "artist",
        "MUSIC_PAGE_TYPE_ALBUM" | "MUSIC_PAGE_TYPE_AUDIOBOOK" => "album",
        "MUSIC_PAGE_TYPE_PLAYLIST" => "playlist",
        _ => "other",
    }
}

fn song(id: &str, title: &str, artist: &str, artist_id: &str, len: i64, art: &str) -> Value {
    json!({ "id": id, "title": title, "artist": artist, "artistId": artist_id, "len": len, "art": art, "album": "", "albumId": "" })
}

fn first<'a>(v: &'a Value, key: &str) -> &'a Value { crate::youtube::tree::first(v, key) }

fn columns(r: &Value) -> Vec<&Value> { list(&r["flexColumns"]).iter().map(|c| &c["musicResponsiveListItemFlexColumnRenderer"]["text"]).collect() }

fn goes_to(run: &Value) -> &str { str(&run["navigationEndpoint"]["browseEndpoint"]["browseId"]) }

/// A song in a list: an album's, an artist's best known.
fn row(r: &Value) -> Option<Value> {
    let id = Some(str(&r["playlistItemData"]["videoId"])).filter(|i| !i.is_empty()).unwrap_or_else(|| str(&first(r, "watchEndpoint")["videoId"]));
    let cols = columns(r);
    let title = txt(cols.first()?);
    if !is_video(id) || title.is_empty() { return None; }
    // "IU • Palette • 3:38" on an artist's page; on an album only the artists, or nothing
    let by = cols.get(1).map_or(&[][..], |c| list(&c["runs"]));
    let artists: Vec<&Value> = by.iter().filter(|x| goes_to(x).starts_with("UC")).collect();
    let mut artist = artists.iter().map(|x| str(&x["text"])).collect::<Vec<_>>().join(", ");
    if artist.is_empty() { artist = by.first().map(|x| str(&x["text"])).filter(|t| !t.trim().is_empty() && !t.contains(':')).unwrap_or("").to_owned(); }
    let len = list(&r["fixedColumns"]).iter().map(|c| clock(&txt(&c["musicResponsiveListItemFixedColumnRenderer"]["text"]))).find(|n| *n > 0).unwrap_or(0);
    let art = Some(art(&r["thumbnail"])).filter(|a| a.contains("googleusercontent")).unwrap_or_default();
    Some(song(id, &title, &artist, artists.first().map_or("", |a| goes_to(a)), len, &art))
}

/// A search's results: artists, albums, playlists, whatever each says it is.
fn cards(d: &Value) -> Vec<Value> {
    all(d, "musicResponsiveListItemRenderer").into_iter().filter_map(|r| {
        let b = &r["navigationEndpoint"]["browseEndpoint"];
        let cols = columns(r);
        let said = |i: usize| cols.get(i).map_or_else(String::new, |c| txt(c));
        Some(json!({ "id": b["browseId"].as_str()?, "title": said(0), "sub": said(1), "art": art(&r["thumbnail"]), "kind": kind(b) }))
    }).collect()
}

fn of_kind(all: Vec<Value>, kind: &str, most: usize) -> Vec<Value> { all.into_iter().filter(|c| c["kind"] == kind).take(most).collect() }

fn read_album(d: &Value, id: &str) -> Value {
    let head = [first(d, "musicResponsiveHeaderRenderer"), first(d, "musicDetailHeaderRenderer")].into_iter().find(|h| !h.is_null()).unwrap_or(&Value::Null);
    let by = list(&head["straplineTextOne"]["runs"]);
    let artist: String = by.iter().map(|x| str(&x["text"])).collect();
    let artist_id = by.iter().map(goes_to).find(|i| !i.is_empty()).unwrap_or("");
    let (cover, title) = (art(&head["thumbnail"]), txt(&head["title"]));
    let songs: Vec<Value> = all(d, "musicResponsiveListItemRenderer").into_iter().filter_map(row).map(|mut s| {
        if str(&s["artist"]).is_empty() { s["artist"] = artist.clone().into(); }
        if str(&s["artistId"]).is_empty() { s["artistId"] = artist_id.into(); }
        s["album"] = title.clone().into();
        s["albumId"] = id.into();
        s["art"] = cover.clone().into();
        s
    }).collect();
    json!({ "title": title, "sub": txt(&head["subtitle"]), "info": txt(&head["secondSubtitle"]), "artist": artist, "artistId": artist_id, "art": cover, "songs": songs,
        "list": all(d, "playlistId").into_iter().map(str).find(|i| i.starts_with("OLAK") && is_name(i)).unwrap_or("") })
}

fn read_artist(d: &Value) -> Value {
    let head = ["musicImmersiveHeaderRenderer", "musicVisualHeaderRenderer"].iter().map(|k| first(&d["header"], k)).find(|h| !h.is_null()).unwrap_or(&Value::Null);
    let name = txt(&head["title"]);
    let shelves: Vec<Value> = all(d, "musicCarouselShelfRenderer").into_iter().filter_map(|s| {
        let title = txt(&s["header"]["musicCarouselShelfBasicHeaderRenderer"]["title"]);
        let items: Vec<Value> = list(&s["contents"]).iter().filter_map(|c| {
            let t = &c["musicTwoRowItemRenderer"];
            let b = &t["navigationEndpoint"]["browseEndpoint"];
            Some(json!({ "id": b["browseId"].as_str()?, "title": txt(&t["title"]), "sub": txt(&t["subtitle"]), "art": art(&t["thumbnailRenderer"]), "kind": kind(b) }))
        }).collect();
        (!title.is_empty() && !items.is_empty()).then(|| json!({ "title": title, "items": items }))
    }).collect();
    let songs: Vec<Value> = all(d, "musicShelfRenderer").into_iter().flat_map(|s| all(s, "musicResponsiveListItemRenderer")).filter_map(row).map(|mut s| {
        if str(&s["artist"]).is_empty() { s["artist"] = name.clone().into(); }
        s
    }).collect();
    let or = |a: String, b: &Value| if a.is_empty() { txt(b) } else { a };
    let sizes: Vec<Value> = { let mut t: Vec<Value> = all(&head["thumbnail"], "thumbnails").into_iter().flat_map(list).cloned().collect(); t.sort_by_key(|x| x["width"].as_i64().unwrap_or(0)); t };
    json!({
        "name": name, "audience": or(txt(&head["monthlyListenerCount"]), &head["subscriptionButton"]["subscribeButtonRenderer"]["subscriberCountText"]),
        "art": https(&biggest(&sizes)), "about": or(txt(&first(d, "musicDescriptionShelfRenderer")["description"]), &head["description"]),
        "shuffleId": first(&head["playButton"], "playlistId"), "radioId": first(&head["startRadioButton"], "playlistId"), "songs": songs, "shelves": shelves,
    })
}

/// A video as a song.
fn from_video(v: &Value) -> Value { song(str(&v["videoId"]), str(&v["title"]), str(&v["author"]), str(&v["authorId"]), v["lengthSeconds"].as_i64().unwrap_or(0), "") }

/// A card's "EP • RESCENE • 2024": who it is by stands between what it is and the year.
fn by_whom(card: &Value) -> Vec<&str> {
    let parts: Vec<&str> = str(&card["sub"]).split('•').map(str::trim).collect();
    if parts.len() > 2 { parts[1..parts.len() - 1].to_vec() } else { parts }
}

/// The same name, however it is written; a longer one may hold a shorter ("IVE (아이브)").
fn alike(a: &str, b: &str) -> bool { a == b || (a.chars().count().min(b.chars().count()) >= 4 && (a.contains(b) || b.contains(a))) }

fn in_brackets(s: &str) -> Vec<String> {
    let mut out = Vec::new();
    let mut open: Option<String> = None;
    for c in s.chars() {
        match c {
            '(' | '（' => open = Some(String::new()),
            ')' | '）' => out.extend(open.take().filter(|o| !o.is_empty())),
            c => if let Some(o) = &mut open { o.push(c); },
        }
    }
    out
}

/// Of the videos found for an artist's name, in their order: the recordings on [albums] they are of; then what is the
/// artist's own recordings (`pure`) among the rest; then the first songs of each album, until there are enough.
fn best_known(name: &str, id: &str, videos: &[Value], albums: &[Arc<Value>], pure: &HashSet<String>) -> Vec<Value> {
    let (mut out, mut had): (Vec<Value>, HashSet<String>) = (vec![], HashSet::new());
    let mut take = |s: &Value, out: &mut Vec<Value>| {
        let n = plain(str(&s["title"]));
        if !n.is_empty() && had.insert(n) { out.push(s.clone()); }
    };
    let mut names: Vec<String> = in_brackets(name).iter().map(|n| plain(n)).collect();
    names.push(plain(name));
    names.retain(|n| !n.is_empty());
    for v in videos.iter().filter(|v| !keeps(str(&v["title"]))) {
        let (title, by) = (str(&v["title"]), str(&v["artist"]));
        let want: HashSet<String> = parts(title, by).0.iter().map(|t| plain(t)).collect();
        if let Some(s) = albums.iter().flat_map(|a| list(&a["songs"])).find(|s| want.contains(&plain(str(&s["title"]))) && !keeps(str(&s["title"]))) { take(s, &mut out); }
        else if pure.contains(str(&v["id"])) && (str(&v["artistId"]) == id || names.contains(&plain(by.trim_end_matches(" - Topic")))) { take(v, &mut out); }
    }
    // (an album's first songs are usually its known ones; one of each in turn)
    for n in 0..4 { for a in albums {
        if out.len() >= 20 { return out; }
        if let Some(s) = list(&a["songs"]).get(n).filter(|s| !keeps(str(&s["title"]))) { take(s, &mut out); }
    } }
    out.truncate(20);
    out
}

// ------------------------------------------------------------------ asking

/// (the window has it in the person's language)
pub(crate) const REFUSES: &str = "YouTube isn't answering this connection for now: it was asked too much. Try again later.";

impl Music {
    pub fn new(youtube: Arc<YouTube>, http: reqwest::Client) -> Arc<Self> { Arc::new(Self { youtube, http, kept: Mutex::default(), kinds: Mutex::default(), shut: AtomicU32::new(0) }) }

    fn had(&self, key: &str) -> Option<(bool, Arc<Value>)> {
        self.kept.lock().unwrap_or_else(PoisonError::into_inner).get(key).map(|(at, v)| (at.elapsed() < GOOD, v.clone()))
    }

    fn keep(&self, key: String, v: Value) -> Arc<Value> {
        let v = Arc::new(v);
        let mut all = self.kept.lock().unwrap_or_else(PoisonError::into_inner);
        all.insert(key, (Instant::now(), v.clone()));
        if all.len() > 2000 {
            let mut ages: Vec<_> = all.iter().map(|(k, v)| (v.0, k.clone())).collect();
            ages.sort();
            for (_, k) in ages.into_iter().take(400) { all.remove(&k); }
        }
        v
    }

    async fn find(&self, words: &str, only: &str, at: At<'_>) -> Vec<Value> {
        self.youtube.music("search", json!({ "query": words, "params": only }), at.hl, at.gl).await.map(|d| cards(&d)).unwrap_or_default()
    }

    async fn album(&self, id: &str, at: At<'_>) -> Option<Arc<Value>> { self.albums(&[id], at).await.pop() }

    /// Those of them that could be read, in their order, with the recordings on them.
    async fn albums(&self, ids: &[&str], at: At<'_>) -> Vec<Arc<Value>> {
        let key = |id: &str| format!("album {id} {} {}", at.hl, at.gl);
        let opened = join_all(ids.iter().map(|id| {
            let had = self.had(&key(id)).filter(|(young, _)| *young).map(|(_, v)| v);
            async move {
                if let Some(v) = had { return Some(Ok(v)); }
                let d = self.youtube.music("browse", json!({ "browseId": id }), at.hl, at.gl).await?;
                Some(Err((*id, read_album(&d, id))))
            }
        })).await;
        let kinds = self.kinds(opened.iter().flatten().filter_map(|o| o.as_ref().err()).flat_map(|(_, a)| pure::ids(list(&a["songs"]))).collect(), at).await;
        let mut out = Vec::with_capacity(ids.len());
        for o in opened.into_iter().flatten() {
            out.push(match o { Ok(v) => v, Err((id, a)) => { let a = self.recorded(a, &kinds, at).await; self.keep(key(id), a) } });
        }
        out
    }

    async fn artist(&self, id: &str, at: At<'_>) -> Option<Value> {
        let mut a = read_artist(&self.youtube.music("browse", json!({ "browseId": id }), at.hl, at.gl).await?);
        if list(&a["songs"]).is_empty() && !str(&a["name"]).is_empty() {
            // without Premium some regions (Korea) have no "Top songs"
            a["songs"] = self.popular(&a, id, at).await.into();
        } else {
            a["songs"] = self.only_songs(list(&a["songs"]).to_vec(), 5, at).await.into();
        }
        Some(a)
    }

    /// An artist's songs, the best known first. Which are known best is what YouTube's search for the name has on top; the
    /// songs themselves are the recordings on the artist's albums. Other people's lyrics and covers among those videos are
    /// no songs of this artist.
    async fn popular(&self, a: &Value, id: &str, at: At<'_>) -> Vec<Value> {
        let name = str(&a["name"]);
        let albums: Vec<&str> = list(&a["shelves"]).iter().flat_map(|s| list(&s["items"])).filter(|x| x["kind"] == "album").map(|x| str(&x["id"])).take(8).collect();
        let (mut videos, tracks, opened) = tokio::join!(self.videos(name, at), self.tracks(name, 1, at), self.albums(&albums, at));
        videos.extend(tracks.unwrap_or_default().0);
        let pure = self.kinds(pure::ids(&videos), at).await.into_iter().filter(|(_, k)| *k == pure::Kind::Song).map(|(id, _)| id).collect();
        pure::once_each(best_known(name, id, &videos, &opened, &pure))
    }

    /// YouTube's videos that look like songs: not live, no Shorts, as long as one is.
    async fn videos(&self, words: &str, at: At<'_>) -> Vec<Value> {
        let q = url::form_urlencoded::Serializer::new(String::new()).extend_pairs([("q", words), ("type", "video"), ("hl", at.hl), ("region", at.gl)]).finish();
        let (_, found) = self.youtube.read("/api/v1/search", &q).await;
        list(&found).iter().filter(|v| v["type"] == "video" && v["liveNow"] != true && v["isUpcoming"] != true && v["short"] != true)
            .filter(|v| matches!(v["lengthSeconds"].as_i64().unwrap_or(0), 0 | 60..=900)).map(from_video).collect()
    }

    async fn search(&self, words: &str, at: At<'_>) -> Option<Value> {
        let (artists, albums, videos, tracks) = tokio::join!(self.find(words, ARTISTS, at), self.find(words, ALBUMS, at), self.videos(words, at), self.tracks(words, 1, at));
        let tracks = tracks.unwrap_or_default().0;
        if artists.is_empty() && albums.is_empty() && videos.is_empty() && tracks.is_empty() { return None; }
        let (artists, albums) = (of_kind(artists, "artist", 6), of_kind(albums, "album", 12));
        let songs = self.songs(words, &artists, &albums, videos, tracks, at).await;
        Some(json!({ "artists": artists, "albums": albums, "songs": songs }))
    }

    /// Songs as they are on their albums (YouTube Music's own "Songs" is a Premium shelf in some countries), then the other
    /// recordings that were found (`tracks`), and those that the first music videos are of. No video is among them.
    async fn songs(&self, words: &str, artists: &[Value], albums: &[Value], videos: Vec<Value>, tracks: Vec<Value>, at: At<'_>) -> Vec<Value> {
        let asked = plain(words);
        // what is meant: the words themselves, and the songs and artists of the first videos ("[MV] IU(아이유) _ Blueming")
        let (mut want, mut by) = (HashSet::from([asked.clone()]), HashSet::new());
        let tops: Vec<&Value> = videos.iter().take(6).filter(|v| !keeps(str(&v["title"]))).collect();
        for v in &tops {
            let (title, artist) = (str(&v["title"]), str(&v["artist"]));
            let (titles, names) = parts(title, artist);
            want.extend(titles.iter().map(|t| plain(t)));
            for n in names.into_iter().chain(in_brackets(&format!("{title} {artist}"))) {
                by.extend(n.split_whitespace().map(plain));
                by.insert(plain(&n));
            }
        }
        want.retain(|w| w.chars().count() >= 2);
        by.retain(|w| w.chars().count() >= 2);
        // by the artist that is meant, not a cover or a karaoke single named after the song
        let ours = |a: &Value| by_whom(a).into_iter().map(plain).any(|x| !x.is_empty() && (asked.contains(&x) || by.iter().any(|y| alike(&x, y))));
        let mine: Vec<&str> = albums.iter().filter(|a| ours(a)).take(2).map(|a| str(&a["id"])).collect();
        let opened = self.albums(&mine, at).await;
        let on = || opened.iter().flat_map(|a| list(&a["songs"]));

        let mut found = Songs::default();
        for s in on() { if want.contains(&plain(str(&s["title"]))) { found.take(s); } }
        for s in on() {                                     // "아이유 좋은날" is "좋은 날"
            let n = plain(str(&s["title"]));
            if n.chars().count() >= 3 && asked.contains(&n) { found.take(s); }
        }
        // only an artist's name, and too little by itself: what the albums begin with
        if found.all.is_empty() && tracks.len() < 6 && artists.iter().any(|a| plain(str(&a["title"])) == asked) {
            for a in &opened { for s in list(&a["songs"]).iter().take(4) { found.take(s); } }
        }
        let (versions, others): (Vec<Value>, Vec<Value>) = tracks.into_iter().partition(|v| keeps(str(&v["title"])));
        // (one in turn of what the search has on top, and of the recordings; those that are there already aren't looked for)
        let first = tops.iter().map(|v| Value::clone(v)).collect();
        let first = pure::unknown(first, &found.all.iter().chain(&others).collect::<Vec<_>>());
        // (each one looked up is up to ten questions more: only when there is little else)
        let turn = if found.all.len() + others.len() >= 5 { 0 } else { 1 };
        let of_videos = self.only_songs(first, turn, at).await;
        let n = of_videos.len().max(others.len());
        let both = (0..n).flat_map(|i| [of_videos.get(i), others.get(i)]).flatten().cloned();
        pure::once_each(found.all.into_iter().chain(both).chain(versions).collect())
    }

    /// The recording a music video is of: the same title on an album or single of the same artist. A video has more around
    /// the song, so lyrics timed for the song run early on it. A live stage, a cover or a remix is left as it is: that is
    /// what was chosen.
    pub(super) async fn song_of(&self, title: &str, channel: &str, len: i64, at: At<'_>) -> Option<Value> {
        if keeps(title) { return None; }
        let (titles, artists) = parts(title, channel);
        let want: HashSet<String> = titles.iter().map(|t| plain(t)).filter(|t| !t.is_empty()).collect();
        let query = format!("{} {}", titles.first()?, artists.first()?);
        // the names in brackets too, and each word of a name: YouTube Music shows either, by language
        let all: Vec<String> = artists.into_iter().chain(in_brackets(&format!("{title} {channel}"))).collect();
        let words = all.iter().flat_map(|n| n.split_whitespace()).map(plain).filter(|w| w.chars().count() >= 2);
        let names: HashSet<String> = all.iter().map(|n| plain(n)).chain(words)
            .filter(|n| !n.is_empty() && !["feat", "ft", "prod", "official", "mv", "part"].iter().any(|p| n.starts_with(p))).collect();
        if want.is_empty() || names.is_empty() { return None; }
        let mut opened = 0;
        for a in of_kind(self.find(&query, ALBUMS, at).await, "album", 8) {
            if !by_whom(&a).into_iter().map(plain).any(|x| !x.is_empty() && names.iter().any(|n| alike(&x, n))) { continue; }
            if let Some(al) = self.album(str(&a["id"]), at).await {
                // (a song can't be longer than its video, a few seconds aside)
                let fits = |s: &&Value| { let l = s["len"].as_i64().unwrap_or(0); l > 0 && want.contains(&plain(str(&s["title"]))) && (len == 0 || l <= len + 3) };
                if let Some(s) = list(&al["songs"]).iter().find(fits) { return Some(s.clone()); }
            }
            opened += 1;
            if opened >= 3 { break; }
        }
        None
    }

    /// The music video of a song: YouTube Music pairs a recording, which has only its cover, with the official video. ""
    /// when it has none, or is a video already.
    async fn video_of(&self, id: &str, at: At<'_>) -> Option<String> {
        let d = self.youtube.music("next", json!({ "videoId": id, "isAudioOnly": true }), at.hl, at.gl).await?;
        Some(Some(str(first(first(&d, "counterpart"), "videoId"))).filter(|v| is_video(v) && *v != id).unwrap_or("").to_owned())
    }

    /// GET /api/p/yt/music/<what>
    pub async fn answer(&self, what: &str, q: &Asked) -> (u16, Value) {
        let no = |says: &str| (400, json!({ "error": says }));
        let hl = asked(q, "hl");
        let hl = if matches!(hl.split('-').next(), Some(l) if l.len() == 2 && l.bytes().all(|b| b.is_ascii_lowercase())) && hl.len() <= 7 && hl.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-') { hl } else { "en" };
        let gl = Some(asked(q, "region").to_uppercase()).filter(|r| r.len() == 2 && r.bytes().all(|b| b.is_ascii_uppercase())).unwrap_or_else(|| "US".into());
        let at = At { hl, gl: &gl };
        let cut = |k: &str, n: usize| asked(q, k).split_whitespace().collect::<Vec<_>>().join(" ").chars().take(n).collect::<String>();
        let (words, id, of, title, artist) = (cut("q", 200), asked(q, "id"), asked(q, "v"), cut("title", 300), cut("artist", 200));
        let (only, next) = (asked(q, "only"), asked(q, "next"));
        let (mix, len) = (asked(q, "list"), asked(q, "len").parse::<i64>().unwrap_or(0).max(0));
        match what {
            "search" if words.is_empty() => return no("no query"),
            "same" if title.is_empty() => return no("bad song"),
            "find" if words.is_empty() || !matches!(only, "songs" | "videos" | "albums" | "artists" | "playlists") || !(next.len() <= 4000 && next.bytes().all(|b| b.is_ascii_alphanumeric() || b"%=-_".contains(&b))) => return no("bad search"),
            "album" | "artist" if !(["MPRE", "OLAK", "UC", "VL"].iter().any(|p| id.starts_with(p)) && (10..=64).contains(&id.len()) && is_name(id)) => return no("bad id"),
            "mix" if !((10..=80).contains(&mix.len()) && is_name(mix) && (of.is_empty() || is_video(of))) => return no("bad list"),
            "kinds" if id.is_empty() && asked(q, "ids").is_empty() => return no("no songs"),
            "lyrics" | "song" | "recording" if !is_video(of) || title.is_empty() => return no("bad song"),
            "video" | "about" if !is_video(of) => return no("bad song"),
            "search" | "album" | "artist" | "mix" | "lyrics" | "song" | "video" | "same" | "find" | "recording" | "about" | "credits" => {}
            // (remembered by themselves)
            "kinds" => {
                let kinds = self.kinds(asked(q, "ids").split(',').take(100).map(str::to_owned).collect(), at).await;
                return (200, json!({ "kinds": kinds.into_iter().map(|(id, k)| (id, k.name().into())).collect::<serde_json::Map<String, Value>>() }));
            }
            _ => return (404, json!({ "error": "unknown" })),
        }
        let key = format!("{what} {hl} {gl} {words}\n{id}\n{mix}\n{of}\n{title}\n{artist}\n{len}\n{only}\n{next}");
        let had = if what == "album" { None } else { self.had(&key) };
        if let Some((true, v)) = &had { return (200, Value::clone(v)); }
        let got = match what {
            "search" => self.search(&words, at).await,
            "album" => self.album(id, at).await.map(|a| Value::clone(&a)),
            "artist" => self.artist(id, at).await,
            // (no length: a live stream)
            "mix" => match self.youtube.beside(mix, of, at.hl, at.gl).await {
                Some(l) => Some(json!({ "songs": self.only_songs(l.iter().filter(|v| v["lengthSeconds"].as_i64().unwrap_or(0) > 0).map(from_video).collect(), 5, at).await })),
                None => None,
            },
            // (nothing said of one that is a recording itself)
            "recording" => match self.kinds(vec![of.to_owned()], at).await.get(of) {
                Some(pure::Kind::Song) => Some(json!({})),
                Some(_) => Some(self.recording(&title, &artist, len, at).await.map_or_else(|| json!({}), |s| json!({ "song": s }))),
                None => None,
            },
            "about" => self.about(of, at).await,
            "credits" => self.credits(of, at).await,
            "lyrics" => lyrics::find(&self.youtube, &self.http, of, &title, &artist, len, at.hl, at.gl).await,
            "same" => self.same(&title, &artist, len, at).await,
            "find" => self.narrowed(&words, only, next, at).await,
            "video" => self.video_of(of, at).await.map(|v| json!({ "video": v })),
            _ => Some(self.song_of(&title, &artist, len, at).await.map_or_else(|| json!({}), |s| json!({ "song": s }))),
        };
        match (got, had) {
            (Some(v), _) if what == "album" => (200, v),
            (Some(v), _) => (200, Value::clone(&self.keep(key, v))),
            (None, Some((_, old))) => (200, Value::clone(&old)),
            (None, None) if self.youtube.turned_away() => (502, json!({ "error": REFUSES })),
            (None, None) => (502, json!({ "error": "YouTube didn't answer" })),
        }
    }

    /// An album's cover or an artist's picture: the page may only read this program's own.
    pub async fn picture(&self, url: &str) -> Option<(String, Bytes)> {
        let u = url::Url::parse(url).ok().filter(|u| u.scheme() == "https" && u.host_str().is_some_and(|h| PICTURES.contains(&h)))?;
        let r = self.http.get(u).header("User-Agent", agent("")).timeout(Duration::from_secs(15)).send().await.ok().filter(|r| r.status().is_success())?;
        let kind = r.headers().get("content-type")?.to_str().ok().filter(|k| k.starts_with("image/"))?.to_owned();
        let b = r.bytes().await.ok().filter(|b| !b.is_empty() && b.len() <= 3_000_000)?;
        Some((kind, b))
    }
}

#[derive(Default)]
struct Songs { all: Vec<Value>, names: HashSet<String> }

impl Songs {
    fn take(&mut self, s: &Value) {
        let n = plain(str(&s["title"]));
        if n.chars().count() >= 2 && self.names.insert(n) { self.all.push(s.clone()); }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::youtube::tree::is_channel;

    const C: &str = "UCabcdefghijklmnopqrstuv";

    fn a_row(id: &str, title: &str, by: Value) -> Value {
        json!({ "musicResponsiveListItemRenderer": {
            "playlistItemData": { "videoId": id }, "fixedColumns": [{ "musicResponsiveListItemFixedColumnRenderer": { "text": { "runs": [{ "text": "3:38" }] } } }],
            "flexColumns": [{ "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [{ "text": title }] } } }, { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": by } } }],
        } })
    }

    #[test]
    fn the_best_known_first() {
        let s = |id: &str, t: &str| json!({ "id": id, "title": t, "artist": "IU", "artistId": C });
        let v = |id: &str, t: &str, by: &str, of: &str| json!({ "id": id, "title": t, "artist": by, "artistId": of });
        let albums = [Arc::new(json!({ "songs": [s("a1", "Palette"), s("a2", "Through the Night")] })), Arc::new(json!({ "songs": [s("b1", "Blueming")] }))];
        let videos = [v("v1", "[MV] IU(아이유) _ Blueming(블루밍)", "1theK", "x"), v("v2", "IU - Good Day lyrics", "somebody", "y"), v("v3", "Good Day", "IU - Topic", "z")];
        let ids: Vec<String> = best_known("IU (아이유)", C, &videos, &albums, &HashSet::from(["v3".to_owned()])).iter().map(|x| str(&x["id"]).to_owned()).collect();
        assert_eq!(ids, ["b1", "v3", "a1", "a2"]);
    }

    #[test]
    fn an_album() {
        let link = json!({ "browseEndpoint": { "browseId": C } });
        let d = json!({
            "header": { "musicResponsiveHeaderRenderer": {
                "title": { "runs": [{ "text": "Palette" }] }, "straplineTextOne": { "runs": [{ "text": "IU", "navigationEndpoint": link }] },
                "thumbnail": { "musicThumbnailRenderer": { "thumbnail": { "thumbnails": [{ "url": "https://lh3.googleusercontent.com/a=w60-h60-l90-rj", "width": 60 }, { "url": "https://lh3.googleusercontent.com/a=w120-h120-l90-rj", "width": 120 }] } } },
            } },
            "contents": [a_row("aaaaaaaaaaa", "Palette", json!([])), a_row("bad", "x", json!([]))],
        });
        let a = read_album(&d, "MPREb_x");
        assert_eq!(a["songs"], json!([{ "id": "aaaaaaaaaaa", "title": "Palette", "artist": "IU", "artistId": C, "len": 218, "art": "https://lh3.googleusercontent.com/a=w544-h544-l90-rj", "album": "Palette", "albumId": "MPREb_x" }]));
    }

    #[test]
    fn who_a_song_is_by() {
        let r = |by: Value| str(&row(&a_row("aaaaaaaaaaa", "T", by)["musicResponsiveListItemRenderer"]).unwrap()["artist"]).to_owned();
        assert_eq!(r(json!([{ "text": "IU", "navigationEndpoint": { "browseEndpoint": { "browseId": C } } }, { "text": " • " }, { "text": "3:38" }])), "IU");
        assert_eq!((r(json!([{ "text": "Various" }])), r(json!([{ "text": "3:38" }]))), ("Various".to_owned(), String::new()));
        assert_eq!(by_whom(&json!({ "sub": "EP • RESCENE • 2024" })), ["RESCENE"]);
        assert_eq!(by_whom(&json!({ "sub": "RESCENE" })), ["RESCENE"]);
        assert!(!alike("ive아이브", "아이브ive") && alike("rescene리센느", "rescene") && !alike("iu", "iuv"));
        assert_eq!(in_brackets("IU(아이유) _ Blueming（블루밍）"), ["아이유", "블루밍"]);
        assert!(is_channel(C));
    }
}
