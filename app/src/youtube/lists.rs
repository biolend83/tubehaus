//! Search, channels, playlists, mixes, what comes next to a video, and what is popular.
use std::collections::{HashMap, HashSet};
use std::future::Future;
use std::sync::{LazyLock, Mutex, MutexGuard, PoisonError};
use std::time::{Duration, Instant};

use base64::Engine;
use base64::engine::general_purpose::{STANDARD, URL_SAFE_NO_PAD};
use bytes::Bytes;
use regex::Regex;
use serde_json::{Value, json};

use super::ask::{Ask, BROWSER, Client, Got, Place, Trouble, WEB};
use super::items::{Way, items, pieces, post, videos};
use super::tree::{NONE, all, byline, either, empty, escape, faces_of, first, is_channel, is_video, list, more, picture, str, txt};
use super::words::count;

pub type Asked = HashMap<String, String>;

pub fn asked<'a>(q: &'a Asked, k: &str) -> &'a str { q.get(k).map_or("", String::as_str) }

fn page(q: &Asked, most: usize) -> usize { asked(q, "page").parse().unwrap_or(1).clamp(1, most) }

/// The part of an answer that goes on with a list.
fn onward(d: &Value) -> &Value { either(&[&d["onResponseReceivedActions"], &d["onResponseReceivedEndpoints"], &d["onResponseReceivedCommands"]]) }

/// What is in the tab that is open.
fn open_tab(d: &Value) -> &Value {
    let tabs: Vec<&Value> = list(&d["contents"]["twoColumnBrowseResultsRenderer"]["tabs"]).iter().map(|t| either(&[&t["tabRenderer"], &t["expandableTabRenderer"]])).collect();
    &tabs.iter().find(|t| t["selected"] == true).or(tabs.first()).copied().unwrap_or(NONE)["content"]
}

/// The address of each of a channel's tabs, and what opens it.
fn tabs(d: &Value) -> Vec<(String, &Value)> {
    list(&d["contents"]["twoColumnBrowseResultsRenderer"]["tabs"]).iter().filter_map(|t| {
        let to = &t["tabRenderer"]["endpoint"];
        let name = str(&to["commandMetadata"]["webCommandMetadata"]["url"]).rsplit('/').next().filter(|n| !n.is_empty())?.to_lowercase();
        Some((name, &to["browseEndpoint"]["params"]))
    }).collect()
}

/// Where a row of a channel's front page goes on: the playlist it is, or the channel's tab.
fn row_goes(s: &Value) -> (String, String) {
    let to = &s["endpoint"];
    let list = str(&to["browseEndpoint"]["browseId"]).strip_prefix("VL").map_or_else(|| str(first(s, "playlistId")), |l| l).to_owned();
    let tab = str(&to["commandMetadata"]["webCommandMetadata"]["url"]).split('?').next().and_then(|u| u.rsplit('/').next()).unwrap_or("").to_lowercase();
    (list, if ["videos", "shorts", "streams", "playlists", "releases", "podcasts", "courses"].contains(&tab.as_str()) { tab } else { String::new() })
}

/// The rows of a channel's front page, in its order: [{title, items, playlistId, tab}].
fn rows(home: &Value, by: Way) -> Vec<Value> {
    all(home, "itemSectionRenderer").into_iter().flat_map(|s| list(&s["contents"])).filter_map(|c| {
        let kind = ["shelfRenderer", "reelShelfRenderer", "richShelfRenderer"].into_iter().find(|k| c[*k].is_object())?;
        let s = &c[kind];
        let mut found = items(either(&[&s["content"], &s["items"], &s["contents"]]), by);
        if kind == "reelShelfRenderer" { for i in &mut found { i["short"] = true.into(); } }
        let (list, tab) = row_goes(s);
        (!found.is_empty()).then(|| json!({ "title": txt(&s["title"]), "items": found, "playlistId": list, "tab": tab }))
    }).collect()
}

/// The video a channel plays at the top of its front page.
fn trailer(home: &Value, by: Way) -> Value {
    let p = first(home, "channelVideoPlayerRenderer");
    if !is_video(str(&p["videoId"])) { return Value::Null; }
    let views = txt(&p["viewCountText"]);
    json!({
        "type": "video", "videoId": p["videoId"], "title": txt(&p["title"]), "author": by.author, "authorId": by.author_id, "viewCount": count(&views).unwrap_or(0),
        "viewCountText": views, "publishedText": txt(&p["publishedTimeText"]), "description": txt(&p["description"]), "lengthSeconds": 0,
    })
}

/// A channel's name, as its page says it.
fn name_of(d: &Value) -> &str { str(&d["metadata"]["channelMetadataRenderer"]["title"]) }

/// A page of a list: what is on it, and what asks for the next.
type Page = (Vec<Value>, Option<String>);

/// What was learned on the way and is wanted again within minutes.
#[derive(Default)]
pub(super) struct Kept {
    /// of lists that come a page at a time: what asks for page 2, 3, …
    pages: HashMap<String, (Instant, Vec<Option<String>>)>,
    /// a playlist's first page's head, which its later ones show too
    heads: HashMap<String, (Instant, Value)>,
    /// a channel's front page (big, so as text), wanted again for its posts
    channels: HashMap<String, (Instant, Bytes)>,
    /// a channel tab's name and its order chips
    chips: HashMap<String, (Instant, String, Vec<String>)>,
    /// videos whose watch page had no comments
    pub(super) silent: HashMap<String, Instant>,
}

const WHILE: Duration = Duration::from_secs(900);

/// Makes room: what is past its time, and the oldest beyond `most`.
fn tidy<T>(m: &mut HashMap<String, T>, most: usize, at: impl Fn(&T) -> Instant) {
    m.retain(|_, v| at(v).elapsed() < WHILE);
    while m.len() > most {
        let Some(k) = m.iter().min_by_key(|(_, v)| at(v)).map(|(k, _)| k.clone()) else { return };
        m.remove(&k);
    }
}

pub struct Lists { pub ask: Ask, kept: Mutex<Kept> }

const FEATURES: &[(&str, u8)] = &[("hd", 4), ("subtitles", 5), ("creative_commons", 6), ("3d", 7), ("live", 8), ("purchased", 9), ("4k", 14), ("360", 15), ("location", 23), ("hdr", 25), ("vr180", 26)];

/// YouTube's search filters, a small protobuf: the order (1), and the filters (2) {date 1, type 2, length 3, features}.
fn filters(q: &Asked) -> Option<String> {
    let of = |k: &str, all: &[(&str, u8)]| all.iter().find(|(n, _)| *n == asked(q, k)).map_or(0, |x| x.1);
    let sorts = [("rating", 1), ("upload_date", 2), ("date", 2), ("views", 3), ("view_count", 3)];
    let sort = if asked(q, "sort").is_empty() { of("sort_by", &sorts) } else { of("sort", &sorts) };
    let mut f = Vec::new();
    let mut field = |n: u8, v: u8| if v > 0 {
        let tag = u16::from(n) << 3;
        if tag < 0x80 { f.push(tag as u8) } else { f.extend([tag as u8 & 0x7f | 0x80, (tag >> 7) as u8]) }
        f.push(v);
    };
    field(1, of("date", &[("hour", 1), ("today", 2), ("week", 3), ("month", 4), ("year", 5)]));
    field(2, of("type", &[("video", 1), ("channel", 2), ("playlist", 3), ("movie", 4), ("short", 9)]));
    field(3, of("duration", &[("short", 1), ("long", 2), ("medium", 3)]));
    for name in asked(q, "features").split(',').map(str::trim) {
        if let Some((_, n)) = FEATURES.iter().find(|(f, _)| *f == name) { field(*n, 1); }
    }
    let mut out = Vec::new();
    if sort > 0 { out.extend([0x08, sort]); }
    if !f.is_empty() { out.extend([0x12, f.len() as u8]); out.append(&mut f); }
    (!out.is_empty()).then(|| STANDARD.encode(out))
}

/// How many come before the page that a related list's token asks for: a protobuf with that number (1) and the video's id
/// (2). None when it isn't one, isn't about `of`, or goes further than such a list needs to.
fn related_from(token: &str, of: Option<&str>) -> Option<u32> {
    if !(16..=20_000).contains(&token.len()) || !token.bytes().all(|b| b.is_ascii_alphanumeric() || b"_%=-".contains(&b)) { return None; }
    let token = percent_encoding::percent_decode_str(token).decode_utf8().ok()?;
    let raw = URL_SAFE_NO_PAD.decode(token.trim_end_matches('=')).ok()?;
    let rest = raw.strip_prefix(&[0x08])?;
    let (n, rest) = match rest { [a @ 0..=0x7f, r @ ..] => (u32::from(*a), r), [a, b @ 0..=0x7f, r @ ..] => (u32::from(a & 0x7f) | u32::from(*b) << 7, r), _ => return None };
    // the video: its id first, then (since December 2026) the player's settings, so its length is one byte or two
    let rest = match rest.strip_prefix(&[0x12])? { [0..=0x7f, r @ ..] | [_, 0..=0x7f, r @ ..] => r, _ => return None };
    let id = std::str::from_utf8(rest.strip_prefix(b"\x12\x0b")?.get(..11)?).ok()?;
    (is_video(id) && of.is_none_or(|v| v == id) && n <= 200).then_some(n)
}

/// A page of what comes next to a video: the videos; the mixes, albums and playlists among them, each with how many videos
/// come before it; and what asks for the next page.
pub fn related(v: &Value) -> (Vec<Value>, Vec<Value>, Option<String>) {
    let (mut vids, mut lists) = (Vec::new(), Vec::new());
    for mut i in items(v, Way { lists: true, ..Way::default() }) {
        if i["type"] == "video" { vids.push(i); } else if !empty(&i["kind"]) { i["index"] = vids.len().into(); lists.push(i); }
    }
    (vids, lists, more(v).filter(|t| related_from(t, None).is_some()))
}

/// YouTube took its Trending page down in 2025; these pages of its own have shelves of what is popular instead.
const TOPICS: &[(&str, &str, &str)] = &[
    ("music", "UC-9-kyTW8ZkZNDHQJ6FgpwQ", "music"), ("gaming", "UCOpNcN46UbXVtpKMrmU4Abg", "gaming"), ("sports", "UCEgdi0XIXXZ-qJOFPf4JSKw", "sports"),
    ("news", "UCYfdidRxbB8Qhf0Nx7ioOYw", "news"), ("learning", "UCtFRv9O2AHqOZjjynzrv-xg", "lecture"), ("movies", "UC4R8DWoMoI7CAwX8_LjQHig", "movie trailer"),
];

impl Lists {
    pub fn new(ask: Ask) -> Self { Self { ask, kept: Mutex::default() } }

    pub(super) fn kept(&self) -> MutexGuard<'_, Kept> { self.kept.lock().unwrap_or_else(PoisonError::into_inner) }

    /// Page `n` of a list YouTube gives only one page at a time: goes through its "load more"s, which are kept.
    async fn paged<A, B>(&self, key: String, n: usize, begin: impl Fn() -> A, go_on: impl Fn(String) -> B) -> Got<Page>
    where A: Future<Output = Got<Page>>, B: Future<Output = Got<Page>> {
        let mut known = if n == 1 { Vec::new() } else { self.kept().pages.get(&key).map(|p| p.1.clone()).unwrap_or_default() };
        let got = if n == 1 {
            let got = begin().await?;
            known = vec![got.1.clone()];
            got
        } else {
            if known.is_empty() { known.push(begin().await?.1); }
            while known.len() < n - 1 && let Some(Some(t)) = known.last().cloned() { known.push(go_on(t).await?.1); }
            let Some(Some(t)) = known.get(n - 2).cloned() else { return Ok((Vec::new(), None)) };
            let got = go_on(t).await?;
            known.truncate(n - 1);
            known.push(got.1.clone());
            got
        };
        let mut k = self.kept();
        k.pages.insert(key, (Instant::now(), known));
        tidy(&mut k.pages, 300, |p| p.0);
        Ok(got)
    }

    pub async fn search(&self, q: &Asked, at: &Place) -> Got<Value> {
        let words = asked(q, "q").trim();
        if words.is_empty() { return Ok(json!([])); }
        let f = filters(q);
        let way = Way { sections: true, ..Way::default() };
        let read = |v: &Value| (items(v, way), more(v));
        let key = format!("search\n{words}\n{f:?}\n{at:?}");
        let (mut found, _) = self.paged(key, page(q, 20),
            || async { Ok(read(&self.ask.call("search", json!({ "query": words, "params": f }), at).await?["contents"])) },
            |t| async move { Ok(read(onward(&self.ask.call("search", json!({ "continuation": t }), at).await?))) }).await?;
        let want = asked(q, "type");
        if matches!(want, "video" | "channel" | "playlist") { found.retain(|i| i["type"] == want); }
        Ok(found.into())
    }

    /// What the search box suggests. The answer is a script call: window.google.ac.h(["q", [["a suggestion", 0], …], …]).
    pub async fn suggest(&self, q: &Asked, at: &Place) -> Value {
        let words = asked(q, "q");
        let get = async {
            if words.trim().is_empty() { return None; }
            let to = url::Url::parse_with_params("https://suggestqueries-clients6.youtube.com/complete/search",
                [("client", "youtube"), ("ds", "yt"), ("gs_ri", "youtube"), ("hl", at.hl.as_str()), ("gl", at.gl.as_str()), ("q", words)]).ok()?;
            let r = self.ask.http.get(to).timeout(Duration::from_secs(8)).header("User-Agent", BROWSER);
            let t = r.send().await.ok()?.text().await.ok()?;         // (not always UTF-8: EUC-KR for Korean)
            let t = match (t.find('('), t.rfind(')')) { (Some(a), Some(b)) if a < 40 && a < b => &t[a + 1..b], _ => &t };
            let j: Value = serde_json::from_str(t).ok()?;
            Some(list(&j[1]).iter().filter_map(|x| x[0].as_str().or_else(|| x.as_str()).map(Value::from)).take(15).collect::<Vec<_>>())
        };
        json!({ "query": words, "suggestions": get.await.unwrap_or_default() })
    }

    // ------------------------------------------------------------------ channels

    async fn browse(&self, id: &str, at: &Place, params: Option<&str>, query: Option<&str>) -> Got<Value> {
        let key = format!("{id}\n{}", at.hl);
        if params.is_none() {
            let had = self.kept().channels.get(&key).filter(|c| c.0.elapsed() < Duration::from_secs(600)).map(|c| c.1.clone());
            if let Some(b) = had && let Ok(v) = serde_json::from_slice(&b) { return Ok(v); }
        }
        let real = if is_channel(id) {
            id.to_owned()
        } else {
            let of = if id.starts_with('@') { id.to_owned() } else { format!("channel/{id}") };
            let r = self.resolve(&format!("https://www.youtube.com/{of}"), at).await?;
            r["ucid"].as_str().unwrap_or(id).to_owned()
        };
        let params = params.map(|p| percent_encoding::percent_decode_str(p).decode_utf8_lossy().into_owned());
        let front = params.is_none();
        let d = self.ask.call("browse", json!({ "browseId": real, "params": params, "query": query }), at).await?;
        if empty(&d["contents"]) {
            let says = txt(first(&d["alerts"], "text"));
            return Err(Trouble::gone(if says.is_empty() { "This channel does not exist".into() } else { says }));
        }
        if front {
            let b = Bytes::from(d.to_string());
            let mut k = self.kept();
            k.channels.insert(key, (Instant::now(), b));
            tidy(&mut k.channels, 12, |c| c.0);
        }
        Ok(d)
    }

    pub async fn channel(&self, id: &str, at: &Place) -> Got<Value> {
        let d = self.browse(id, at, None, None).await?;
        let meta = &d["metadata"]["channelMetadataRenderer"];
        let head = first(&d["header"], "pageHeaderViewModel");
        let old = &d["header"]["c4TabbedHeaderRenderer"];
        let id = meta["externalId"].as_str().unwrap_or(id);
        let parts: Vec<String> = list(&head["metadata"]["contentMetadataViewModel"]["metadataRows"]).iter().flat_map(|r| list(&r["metadataParts"])).map(|p| txt(&p["text"])).collect();
        let handle = parts.iter().find(|r| r.starts_with('@')).cloned().unwrap_or_default();
        let stats: Vec<&String> = parts.iter().filter(|r| !r.starts_with('@') && r.contains(char::is_numeric)).collect();
        let tabs: Vec<String> = tabs(&d).into_iter().map(|(n, _)| match n.as_str() { "posts" => "community".into(), "featured" => "home".into(), _ => n }).collect();
        let home = open_tab(&d);
        let title = [str(&meta["title"]).to_owned(), txt(&head["title"]), txt(&old["title"])].into_iter().find(|t| !t.is_empty()).unwrap_or_default();
        let mut latest = videos(home, Way { author: str(&meta["title"]), author_id: id, ..Way::default() });
        latest.truncate(30);
        let mut others = items(home, Way::default());
        others.retain(|i| i["type"] == "channel");
        others.truncate(12);
        let about = str(&meta["description"]);
        let by = Way { author: str(&meta["title"]), author_id: id, ..Way::default() };
        let links = first(head, "attributionViewModel");
        let said = |v: &Value| str(&v["content"]).trim().to_owned();
        Ok(json!({
            "rows": rows(home, by), "trailer": trailer(home, by), "linkText": said(&links["text"]), "linkMore": said(&links["suffix"]),
            "searchable": !empty(first(&d["contents"], "expandableTabRenderer")),
            "author": title, "authorId": id, "authorUrl": format!("https://www.youtube.com/channel/{id}"),
            "authorBanners": picture(either(&[&head["banner"], &old["banner"]])),
            "authorThumbnails": faces_of(either(&[&head["image"], &old["avatar"], &meta["avatar"]])),
            "subCount": stats.first().and_then(|s| count(s)).unwrap_or(0), "totalViews": 0, "joined": 0, "autoGenerated": false, "ageGated": false,
            "isFamilyFriendly": meta["isFamilySafe"].as_bool().unwrap_or(true), "description": about, "descriptionHtml": escape(about),
            "allowedRegions": list(&meta["availableCountryCodes"]), "tabs": tabs, "tags": str(&meta["keywords"]).split_whitespace().collect::<Vec<_>>(),
            "authorVerified": head["title"].to_string().contains("CHECK_CIRCLE") || old["badges"].to_string().contains("VERIFIED"),
            "pronouns": null, "channelHandle": handle, "videoCountText": stats.get(1).map_or("", |s| s.as_str()), "latestVideos": latest, "relatedChannels": others,
        }))
    }

    /// A channel's videos, shorts, streams or playlists.
    /// What "more" beside a channel's description opens: its links, country, and since when.
    pub async fn channel_about(&self, id: &str, at: &Place) -> Got<Value> {
        let d = self.browse(id, at, None, None).await?;
        let head = first(&d["header"], "pageHeaderViewModel");
        let more = str(&first(either(&[first(head, "descriptionPreviewViewModel"), head]), "continuationCommand")["token"]);
        if more.is_empty() { return Err(Trouble::gone("This channel has no details")); }
        let d = self.ask.call("browse", json!({ "continuation": more }), at).await?;
        let a = first(&d, "aboutChannelViewModel");
        if empty(a) { return Err(Trouble::gone("This channel has no details")); }
        let said = |k: &str| [str(&a[k]).to_owned(), str(&a[k]["content"]).to_owned(), txt(&a[k])].into_iter().find(|s| !s.is_empty()).unwrap_or_default();
        let links: Vec<Value> = list(&a["links"]).iter().filter_map(|l| {
            let l = &l["channelExternalLinkViewModel"];
            let shown = l["link"]["content"].as_str()?;
            // (YouTube's own page in between carries the address in q=)
            let to = str(&first(l, "urlEndpoint")["url"]);
            let to = url::Url::parse(to).ok().and_then(|u| u.query_pairs().find(|(k, _)| k == "q").map(|(_, v)| v.into_owned()))
                .filter(|u| u.starts_with("https://") || u.starts_with("http://")).unwrap_or_else(|| format!("https://{}", shown.trim_start_matches("https://").trim_start_matches("http://")));
            Some(json!({ "title": either(&[&l["title"]["content"], &l["link"]["content"]]), "text": shown, "url": to, "icon": list(&l["favicon"]["sources"]).last().map_or("", |s| str(&s["url"])) }))
        }).collect();
        Ok(json!({
            "description": said("description"), "links": links, "url": either(&[&a["displayCanonicalChannelUrl"], &a["canonicalChannelUrl"]]), "country": said("country"),
            "joinedText": said("joinedDateText"), "viewsText": said("viewCountText"), "subsText": said("subscriberCountText"), "videoCountText": said("videoCountText"),
        }))
    }

    pub async fn channel_tab(&self, id: &str, tab: &str, q: &Asked, at: &Place) -> Got<Value> {
        const OPENS: &[(&str, &str)] = &[("videos", "EgZ2aWRlb3PyBgQKAjoA"), ("shorts", "EgZzaG9ydHPyBgUKA5oBAA%3D%3D"), ("streams", "EgdzdHJlYW1z8gYECgJ6AA%3D%3D"), ("playlists", "EglwbGF5bGlzdHPyBgQKAkIA")];
        let go_on = |t: String| async move { self.ask.call("browse", json!({ "continuation": t }), at).await };
        let lists = tab == "playlists";
        let (mut name, mut real) = (String::new(), if is_channel(id) { id.to_owned() } else { String::new() });
        let root = if let Some(t) = q.get("continuation").filter(|t| !t.is_empty()) {
            onward(&go_on(t.clone()).await?).clone()
        } else {
            // its chips, "Latest / Popular / Oldest", are asked with their own tokens
            let sort = [asked(q, "sort_by"), asked(q, "sort")].into_iter().find(|s| !s.is_empty()).unwrap_or("").to_lowercase();
            let chip = match sort.as_str() { "popular" if !lists => 1, "oldest" if !lists => 2, _ => 0 };
            let key = format!("{id}\n{}\n{tab}", at.hl);
            let had = self.kept().chips.get(&key).filter(|c| chip > 0 && c.0.elapsed() < Duration::from_secs(600) && c.2.len() > chip).cloned();
            let (chips, here) = if let Some((_, n, chips)) = had {
                name = n;
                (chips, Value::Null)                   // in another order: only the chip is asked for
            } else {
                let opens = OPENS.iter().find(|o| o.0 == tab).ok_or_else(|| Trouble::gone("Not found"))?.1;
                let d = self.browse(id, at, Some(opens), None).await?;
                name = name_of(&d).to_owned();
                if real.is_empty() { real = str(&d["metadata"]["channelMetadataRenderer"]["externalId"]).to_owned(); }
                let open = open_tab(&d);
                let found = [all(open, "chipViewModel"), all(open, "chipCloudChipRenderer")].into_iter().find(|c| !c.is_empty()).unwrap_or_default();
                let chips: Vec<String> = found.into_iter().filter_map(|c| first(c, "token").as_str().map(str::to_owned)).collect();
                if !chips.is_empty() && !lists {
                    let mut k = self.kept();
                    k.chips.insert(key, (Instant::now(), name.clone(), chips.clone()));
                    tidy(&mut k.chips, 200, |c| c.0);
                }
                (chips, open.clone())
            };
            match chips.get(chip) { Some(t) if chip > 0 => onward(&go_on(t.clone()).await?).clone(), _ => here }
        };
        let mut found = items(&root, Way { author: &name, author_id: &real, ..Way::default() });
        found.retain(|i| i["type"] == if lists { "playlist" } else { "video" });
        for i in &mut found {
            if lists {
                if !name.is_empty() { i["author"] = name.clone().into(); }
                if !real.is_empty() { i["authorId"] = real.clone().into(); }
            } else if tab == "shorts" {
                i["short"] = true.into();
            } else if tab == "streams" && str(&i["publishedText"]).to_lowercase().contains("scheduled") {
                i["isUpcoming"] = true.into();
            }
        }
        Ok(json!({ (if lists { "playlists" } else { "videos" }): found, "continuation": more(&root) }))
    }

    pub async fn channel_search(&self, id: &str, q: &Asked, at: &Place) -> Got<Value> {
        let words = [asked(q, "q"), asked(q, "query")].into_iter().map(str::trim).find(|w| !w.is_empty()).unwrap_or("");
        if words.is_empty() { return Ok(json!([])); }
        let known = if is_channel(id) { id } else { "" };
        let read = |v: &Value, author: &str| (items(v, Way { author, author_id: known, ..Way::default() }), more(v));
        let found = self.paged(format!("in\n{id}\n{words}\n{}", at.hl), page(q, 20),
            || async { let d = self.browse(id, at, Some("EgZzZWFyY2jyBgQKAloA"), Some(words)).await?; Ok(read(open_tab(&d), name_of(&d))) },
            |t| async move { Ok(read(onward(&self.ask.call("browse", json!({ "continuation": t }), at).await?), "")) }).await?;
        Ok(found.0.into())
    }

    /// A channel's posts.
    pub async fn posts(&self, id: &str, q: &Asked, at: &Place) -> Got<Value> {
        let mut real = id.to_owned();
        let d;
        let root = if let Some(t) = q.get("continuation").filter(|t| !t.is_empty()) {
            d = self.ask.call("browse", json!({ "continuation": t }), at).await?;
            onward(&d)
        } else {
            let front = self.browse(id, at, None, None).await?;
            if let Some(i) = front["metadata"]["channelMetadataRenderer"]["externalId"].as_str() { real = i.to_owned(); }
            let opens = tabs(&front).into_iter().find(|t| t.0 == "posts" || t.0 == "community").and_then(|t| t.1.as_str().map(str::to_owned));
            let Some(opens) = opens else { return Ok(json!({ "authorId": real, "comments": [] })) };
            d = self.browse(&real, at, Some(&opens), None).await?;
            open_tab(&d)
        };
        let mut seen = HashSet::new();
        let posts: Vec<Value> = all(root, "backstagePostRenderer").into_iter().filter_map(|p| post(p, &real)).filter(|p| seen.insert(str(&p["commentId"]).to_owned())).collect();
        Ok(json!({ "authorId": real, "comments": posts, "continuation": more(root) }))
    }

    // ------------------------------------------------------------------ playlists and mixes

    pub async fn playlist(&self, id: &str, q: &Asked, at: &Place) -> Got<Value> {
        static VIDEOS: LazyLock<Regex> = LazyLock::new(|| Regex::new("(?i)video|동영상|개").expect("a pattern"));
        static VIEWS: LazyLock<Regex> = LazyLock::new(|| Regex::new("(?i)view|조회").expect("a pattern"));
        static BY: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"^(by|제작자:?)\s+").expect("a pattern"));
        let id = id.strip_prefix("VL").unwrap_or(id);
        let n = page(q, 50);
        let key = format!("{id}\n{}", at.hl);
        let front = || async {
            let d = self.ask.call("browse", json!({ "browseId": format!("VL{id}") }), at).await?;
            if empty(&d["contents"]) {
                let says = txt(first(&d["alerts"], "text"));
                return Err(Trouble::gone(if says.is_empty() { "This playlist does not exist".into() } else { says }));
            }
            let mut k = self.kept();
            k.heads.insert(key.clone(), (Instant::now(), json!({ "header": d["header"], "metadata": d["metadata"] })));
            tidy(&mut k.heads, 40, |h| h.0);
            Ok(d)
        };
        let (found, next) = self.paged(format!("list\n{key}"), n,
            || async {
                let d = front().await?;
                let root = &d["contents"];
                // the videos' "load more" ends their section; the page's own one comes after it
                Ok((items(root, Way::default()), more(either(&[first(root, "itemSectionRenderer"), root]))))
            },
            |t| async move { let d = self.ask.call("browse", json!({ "continuation": t }), at).await?; Ok((items(onward(&d), Way::default()), more(onward(&d)))) }).await?;
        let goes_on = !found.is_empty() && next.is_some() && n < 50;
        let mut vids: Vec<Value> = found.into_iter().filter(|i| i["type"] == "video").collect();
        let had = self.kept().heads.get(&key).filter(|h| h.0.elapsed() < WHILE).map(|h| h.1.clone());
        let d = match had { Some(h) => h, None => front().await? };
        let head = first(&d["header"], "pageHeaderViewModel");
        let old = first(&d["header"], "playlistHeaderRenderer");
        let meta = &d["metadata"]["playlistMetadataRenderer"];
        let parts = pieces(head);
        let owner = parts.iter().find(|p| !p.1.is_empty()).cloned().unwrap_or_default();
        let (author, channel) = byline(&old["ownerText"]);
        let author = if author.is_empty() { BY.replace(&owner.0, "").into_owned() } else { author };
        let channel = if channel.is_empty() { owner.1 } else { channel };
        let says = |r: &Regex| parts.iter().find(|p| r.is_match(&p.0)).and_then(|p| count(&p.0)).filter(|n| *n > 0);
        let many = says(&VIDEOS).or_else(|| count(&txt(&old["numVideosText"])).filter(|n| *n > 0)).unwrap_or(vids.len() as i64);
        for (i, v) in vids.iter_mut().enumerate() {
            if v["index"].is_null() { v["index"] = ((n - 1) * 100 + i).into(); }
        }
        let title = [txt(&head["title"]), str(&meta["title"]).to_owned(), txt(&old["title"])].into_iter().find(|t| !t.is_empty()).unwrap_or_default();
        let about = str(&meta["description"]);
        Ok(json!({
            "type": "playlist", "title": title, "playlistId": id,
            "playlistThumbnail": vids.first().map_or_else(String::new, |v| format!("https://i.ytimg.com/vi/{}/hqdefault.jpg", str(&v["videoId"]))),
            "author": author, "authorUrl": if channel.is_empty() { String::new() } else { format!("/channel/{channel}") }, "authorId": channel, "subtitle": null,
            "authorThumbnails": faces_of(first(head, "avatarViewModel")), "description": about, "descriptionHtml": escape(about),
            "videoCount": many, "viewCount": says(&VIEWS).unwrap_or(0), "updated": 0, "isListed": true, "videos": vids, "hasMore": goes_on,
        }))
    }

    /// A mix, from the video it starts with: the one in RD<video>, else `seed`, else the end of the id as a guess.
    pub async fn mix(&self, id: &str, seed: &str, at: &Place) -> Got<Value> {
        let own = id.get(2..).filter(|v| is_video(v));
        let start = own.or(Some(seed).filter(|s| is_video(s))).or_else(|| id.get(id.len().checked_sub(11)?..).filter(|v| is_video(v)));
        let d = self.ask.call("next", json!({ "playlistId": id, "videoId": start }), at).await?;
        let l = &d["contents"]["twoColumnWatchNextResults"]["playlist"]["playlist"];
        let vids = videos(&l["contents"], Way::default());
        if vids.is_empty() { return Err(Trouble::gone("This mix is empty")); }
        Ok(json!({ "title": txt(&l["title"]), "mixId": id, "videos": vids }))
    }

    /// The next page of what comes next to a video.
    pub async fn related_more(&self, id: &str, q: &Asked, at: &Place) -> Got<Value> {
        let no = || Trouble::new(400, "That isn't a page of this video's related list");
        let token = asked(q, "continuation");
        related_from(token, Some(id)).ok_or_else(no)?;
        // (404 is what `call` makes of a token YouTube doesn't know)
        let d = self.ask.call("next", json!({ "continuation": token }), at).await.map_err(|e| if e.status == 404 { no() } else { e })?;
        let (mut vids, lists, next) = related(&d["onResponseReceivedEndpoints"]);
        vids.truncate(40);
        let mut out = json!({ "videoId": id, "recommendedVideos": vids, "recommendedLists": lists });
        if let Some(t) = next { out["continuation"] = t.into(); }
        Ok(out)
    }

    // ------------------------------------------------------------------ popular, and what an address is

    /// One of YouTube's own pages (Music, Live, News, …): its shelves, [{title, items}], in its order. Some are empty in
    /// some regions.
    pub async fn shelves(&self, key: &str, at: &Place) -> Got<Vec<Value>> {
        let id = match key {
            "live" => "UC4R8DWoMoI7CAwX8_LjQHig",
            "fashion" => "UCrpQ4p1Ql_hG8rKXIKM1MOQ",
            _ => TOPICS.iter().find(|t| t.0 == key).ok_or_else(|| Trouble::gone("unknown topic"))?.1,
        };
        let page = self.ask.call_as("browse", json!({ "browseId": id }), at, &Client { version: "2.20251101.00.00", ..WEB }).await?;
        let open = open_tab(&page);
        let read = |v: &Value| { let mut all = items(v, Way::default()); all.retain(|i| i["type"] != "channel"); all };
        let shelf = |title: String, items: Vec<Value>| (!items.is_empty()).then(|| json!({ "title": title, "items": items }));
        let on = |kind| all(open, kind).into_iter().filter_map(|s| shelf(txt(&s["title"]), read(either(&[&s["contents"], &s["content"]])))).collect::<Vec<_>>();
        Ok(["richShelfRenderer", "shelfRenderer"].into_iter().map(on).find(|s| !s.is_empty()).unwrap_or_else(|| shelf(String::new(), read(open)).into_iter().collect()))
    }

    async fn topic(&self, (_, id, words): (&str, &str, &str), at: &Place) -> Vec<Value> {
        let page = self.ask.call_as("browse", json!({ "browseId": id }), at, &Client { version: "2.20251101.00.00", ..WEB }).await;
        let got = page.map(|d| {
            let open = open_tab(&d);
            let on = |kind| all(open, kind).into_iter().flat_map(|s| videos(either(&[&s["contents"], &s["content"]]), Way::default())).collect::<Vec<_>>();
            ["richShelfRenderer", "shelfRenderer"].into_iter().map(on).find(|s| !s.is_empty()).unwrap_or_else(|| videos(open, Way::default()))
        }).unwrap_or_default();
        if !got.is_empty() { return got; }
        // no such page in this region (gaming in Korea): this week's search for it, by relevance (by views it is the
        // biggest channels anywhere, not the region's)
        let q = [("q", words), ("type", "video"), ("date", "week"), ("sort", "relevance")].into_iter().map(|(k, v)| (k.to_owned(), v.to_owned())).collect();
        match self.search(&q, at).await { Ok(Value::Array(a)) => a, _ => Vec::new() }
    }

    pub async fn popular(&self, q: &Asked, at: &Place) -> Value {
        let kind = asked(q, "type").to_lowercase();
        let one: Vec<_> = TOPICS.iter().filter(|t| t.0 == kind).collect();
        let topics = if one.is_empty() { TOPICS.iter().take(5).collect() } else { one };
        let rows = futures_util::future::join_all(topics.into_iter().map(|t| self.topic(*t, at))).await;
        let mut seen = HashSet::new();
        let longest = rows.iter().map(Vec::len).max().unwrap_or(0);
        // one of each in turn
        (0..longest).flat_map(|i| rows.iter().filter_map(move |r| r.get(i)))
            .filter(|v| v["short"] != true && seen.insert(str(&v["videoId"]).to_owned())).take(60).cloned().collect()
    }

    pub async fn resolve(&self, address: &str, at: &Place) -> Got<Value> {
        static VIDEO: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"(?:v=|youtu\.be/|shorts/|live/|embed/)([A-Za-z0-9_-]{11})").expect("a pattern"));
        static CHANNEL: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"channel/(UC[A-Za-z0-9_-]{22})").expect("a pattern"));
        let watch = |id: &str| json!({ "videoId": id, "pageType": "WEB_PAGE_TYPE_WATCH" });
        if let Some(m) = VIDEO.captures(address) { return Ok(watch(&m[1])); }
        if let Some(m) = CHANNEL.captures(address) { return Ok(json!({ "ucid": &m[1], "browseId": &m[1], "params": null, "pageType": "WEB_PAGE_TYPE_CHANNEL" })); }
        let d = self.ask.call("navigation/resolve_url", json!({ "url": address }), at).await?;
        let to = &d["endpoint"];
        if let Some(b) = to["browseEndpoint"]["browseId"].as_str().filter(|b| !b.is_empty()) {
            let kind = str(&to["commandMetadata"]["webCommandMetadata"]["webPageType"]);
            return Ok(json!({ "ucid": b.starts_with("UC").then_some(b), "browseId": b, "params": to["browseEndpoint"]["params"], "pageType": kind }));
        }
        to["watchEndpoint"]["videoId"].as_str().map(watch).ok_or_else(|| Trouble::gone("Couldn't find that page"))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn q(all: &[(&str, &str)]) -> Asked { all.iter().map(|(k, v)| ((*k).to_owned(), (*v).to_owned())).collect() }

    #[test]
    fn filters_as_youtube_writes_them() {
        assert_eq!(filters(&q(&[("type", "video")])).as_deref(), Some("EgIQAQ=="));
        assert_eq!(filters(&q(&[("q", "x")])), None);
        assert_eq!(STANDARD.decode(filters(&q(&[("sort", "views"), ("features", "hd, hdr"), ("date", "week")])).unwrap()).unwrap(), [8, 3, 0x12, 7, 8, 3, 0x20, 1, 0xc8, 1, 1]);
    }

    #[test]
    fn related_tokens_are_checked() {
        let token = |n: &[u8]| URL_SAFE_NO_PAD.encode([&[8], n, b"\x12\x0d\x12\x0bdQw4w9WgXcQ\x18\x01"].concat());
        assert_eq!(related_from(&token(&[20]), Some("dQw4w9WgXcQ")), Some(20));
        assert_eq!(related_from(&token(&[0xa0, 1]), None), Some(160));
        assert_eq!(related_from(&token(&[0xac, 2]), None), None);                 // 300: further than such a list goes
        assert_eq!(related_from(&token(&[20]), Some("aaaaaaaaaaa")), None);
        let long = URL_SAFE_NO_PAD.encode([&b"\x08\x14\x12\xa4\x03\x12\x0bdQw4w9WgXcQ2\xf8\x02"[..], &[b'x'; 40]].concat());
        assert_eq!(related_from(&long, Some("dQw4w9WgXcQ")), Some(20));
        assert_eq!(related_from("not a token at all!", None), None);
    }

    #[test]
    fn the_open_tab() {
        let d = json!({ "contents": { "twoColumnBrowseResultsRenderer": { "tabs": [
            { "tabRenderer": { "content": { "a": 1 }, "endpoint": { "commandMetadata": { "webCommandMetadata": { "url": "/@x/featured" } } } } },
            { "expandableTabRenderer": { "selected": true, "content": { "b": 2 } } },
        ] } } });
        assert_eq!(open_tab(&d), &json!({ "b": 2 }));
        assert_eq!(tabs(&d)[0].0, "featured");
    }
}
