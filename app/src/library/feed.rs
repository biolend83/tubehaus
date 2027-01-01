//! What the followed channels put out: from YouTube's feeds, every quarter of an hour, with what is live now on top.
//! Kept in library/feed.json, so the first look after a start only asks about what is new.
use std::collections::{HashMap, HashSet};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, LazyLock, Mutex, MutexGuard, PoisonError};
use std::time::{Duration, Instant};

use regex::Regex;
use serde_json::{Value, json};

use super::{Library, Then, read, whole, write, yes};
use crate::crew::each;
use crate::desk::Desk;
use crate::log::log;
use crate::youtube::tree::{is_channel, is_video, list, str};
use crate::youtube::words::{now, when};
use crate::youtube::{YouTube, unescape};

const EVERY: Duration = Duration::from_secs(900);
const DAY: i64 = 86_400;
/// An older kept feed isn't shown: nearly all of it would be asked again anyway.
const OLD: i64 = 7 * DAY;
/// Failures in a row before YouTube's feeds are taken to be down (now and then they all say 404), and for how long. One
/// alone is a channel that was deleted.
const DOWN_AFTER: u32 = 8;
const DOWN_FOR: i64 = 3600;
/// A channel whose Live tab had something this lately is asked at every look, the others once a day.
const STREAMED: i64 = 30 * DAY;
/// Live tabs asked in one look, and streams of one channel on top (a radio station has a dozen on at once).
const LIVE_ASKED: usize = 12;
const LIVE_EACH: usize = 3;
/// Videos asked one by one for their length, in one look.
const LENGTHS: usize = 20;
/// Many channels are asked two at a time, with a pause after each: hundreds within seconds, and YouTube answers nobody here
/// any more, the searches neither.
const PAUSE: Duration = Duration::from_millis(500);
const MANY: usize = 40;

/// What is known of a channel's Live tab.
#[derive(Clone, Default)]
struct Live {
    at: i64,
    streamed: bool,
    /// shown on top
    on: Vec<Value>,
    /// every stream on now, and when it was first seen
    seen: HashMap<String, i64>,
}

#[derive(Default)]
struct State {
    items: HashMap<String, Vec<Value>>,
    updated: i64,
    live: HashMap<String, Live>,
    /// when each Live tab was last asked, answered or not: whose turn it is
    asked: HashMap<String, i64>,
    /// channels that are no more, and until when they are left alone
    gone: HashMap<String, i64>,
    down_until: i64,
    fails: u32,
    lengths: usize,
    /// when each channel was last asked
    looked: HashMap<String, i64>,
}

/// How long a channel is left alone: one that put out nothing for weeks isn't asked every half an hour.
fn rests(newest: i64, at: i64) -> i64 {
    match at - newest { a if a > 60 * DAY => DAY, a if a > 14 * DAY => 6 * 3600, a if a > 3 * DAY => 2 * 3600, _ => 0 }
}

pub struct Feed {
    file: PathBuf,
    library: Arc<Library>,
    youtube: Arc<YouTube>,
    http: reqwest::Client,
    desk: Arc<Desk>,
    state: Mutex<State>,
    running: AtomicBool,
}

/// One <entry> of a channel's feed.
fn entry(e: &str, channel: &str) -> Option<Value> {
    static PARTS: LazyLock<[Regex; 6]> = LazyLock::new(|| [
        r"<yt:videoId>([\w-]{11})</yt:videoId>", r"(?s)<title>(.*?)</title>", r"(?s)<name>(.*?)</name>", r"<published>([^<]*)</published>", r#"<link [^>]*href="([^"]*)""#, r#"<media:statistics [^>]*views="([0-9]+)""#,
    ].map(|p| Regex::new(p).expect("a pattern")));
    let get = |i: usize| PARTS[i].captures(e).map(|c| c[1].to_owned());
    let id = get(0).filter(|i| is_video(i))?;
    Some(json!({
        "id": id, "title": unescape(&get(1).unwrap_or_default()), "author": unescape(&get(2).unwrap_or_default()), "authorId": channel,
        "published": get(3).and_then(|t| when(&t)).unwrap_or(0), "views": get(5).and_then(|n| n.parse::<i64>().ok()),
        "short": get(4).is_some_and(|l| l.contains("/shorts/")),
    }))
}

fn entries(xml: &str, channel: &str) -> Vec<Value> { xml.split("<entry>").skip(1).filter_map(|e| entry(e.split("</entry>").next()?, channel)).take(15).collect() }

/// What is on now in a Live tab, the most watched first, and whether the channel has streamed lately.
fn live_in(channel: &str, tab: &Value, at: i64) -> (Vec<Value>, bool) {
    let (mut on, mut streamed) = (Vec::new(), false);
    for v in list(tab).iter().filter(|v| is_video(str(&v["videoId"]))) {
        if yes(&v["liveNow"]) {
            on.push(json!({
                "id": v["videoId"], "title": str(&v["title"]), "author": str(&v["author"]), "authorId": channel, "published": at, "views": v["viewCount"],
                "short": false, "live": true, "len": 0,
            }));
            streamed = true;
        } else if yes(&v["isUpcoming"]) || at - whole(&v["published"]) < STREAMED {
            streamed = true;
        }
    }
    on.sort_by_key(|e| -whole(&e["views"]));
    (on, streamed)
}

/// What is new since `had`, the newest first: no Shorts, nothing older than a day, and nothing of a channel that wasn't
/// followed yet.
fn fresh(items: &HashMap<String, Vec<Value>>, had: &HashMap<String, HashSet<String>>, at: i64) -> Vec<Value> {
    let mut new: Vec<Value> = items.iter().filter_map(|(c, es)| Some((had.get(c)?, es))).flat_map(|(old, es)| es.iter().filter(move |e| !old.contains(str(&e["id"]))))
        .filter(|e| !yes(&e["short"]) && at - whole(&e["published"]) < DAY).map(|e| json!({ "id": e["id"], "title": e["title"], "author": e["author"], "published": e["published"] })).collect();
    new.sort_by_key(|e| -whole(&e["published"]));
    new.truncate(50);
    new
}

/// The feed with what is live on top: the channel that began last first. An upload the feeds have too is moved up, not
/// shown twice, or marked where it is.
fn with_live(items: Vec<Value>, mut live: Vec<Live>) -> Vec<Value> {
    live.sort_by_key(|l| -l.seen.values().copied().max().unwrap_or(0));
    let on: HashSet<String> = live.iter().flat_map(|l| l.seen.keys().cloned()).collect();
    let mut out: Vec<Value> = live.into_iter().flat_map(|l| l.on).collect();
    let top: HashSet<String> = out.iter().map(|e| str(&e["id"]).to_owned()).collect();
    out.extend(items.into_iter().filter(|e| !top.contains(str(&e["id"]))).map(|mut e| { if on.contains(str(&e["id"])) { e["live"] = true.into(); } e }));
    out
}

/// A channel's picture as the pages ask for it, through this program.
pub fn face(sizes: &Value) -> String {
    static HOST: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"^(?:https?:)?//(?:yt3\.googleusercontent\.com|yt3\.ggpht\.com|[^/]+(?:/ggpht))/").expect("a pattern"));
    let mut all: Vec<&Value> = list(sizes).iter().collect();
    all.sort_by_key(|s| whole(&s["width"]));
    let url = all.iter().find(|s| whole(&s["width"]) >= 88).or(all.last()).map_or("", |s| str(&s["url"]));
    HOST.replace(url, "/ggpht/").into_owned()
}

impl Feed {
    pub fn new(folder: &Path, library: Arc<Library>, youtube: Arc<YouTube>, http: reqwest::Client, desk: Arc<Desk>) -> Arc<Self> {
        let file = folder.join("feed.json");
        let mut state = State::default();
        let (kept, at) = (read(&file), now());
        let updated = whole(&kept["updated"]);
        if updated > at - OLD && updated <= at {
            state.updated = updated;
            state.looked = kept["looked"].as_object().into_iter().flatten().map(|(c, t)| (c.clone(), whole(t))).collect();
            state.items = kept["items"].as_object().into_iter().flatten().filter(|(c, _)| is_channel(c)).map(|(c, es)| {
                (c.clone(), list(es).iter().filter(|e| e["id"].is_string() && e["published"].is_i64()).cloned().collect::<Vec<_>>())
            }).filter(|(_, es)| !es.is_empty()).collect();
        }
        Arc::new(Self { file, library, youtube, http, desk, state: Mutex::new(state), running: AtomicBool::new(false) })
    }

    fn state(&self) -> MutexGuard<'_, State> { self.state.lock().unwrap_or_else(PoisonError::into_inner) }

    /// Looks again every quarter of an hour, for as long as the program runs; with many channels every half an hour: a few
    /// hundred questions at a time are noticed, and then the songs are turned away as well.
    pub async fn run(self: Arc<Self>) {
        loop {
            let every = self.every().as_secs() as i64;
            // (begun anew a moment after it ended: what was found then is still good)
            let old = now() - self.state().updated;
            let wait = if (0..every).contains(&old) { every - old } else { self.refresh().await; every };
            tokio::time::sleep(Duration::from_secs(wait.max(60) as u64)).await;
        }
    }

    fn every(&self) -> Duration { if self.library.following().len() > 100 { EVERY * 2 } else { EVERY } }

    /// /api/p/yt/feed
    pub fn page(self: &Arc<Self>) -> Value {
        let subs: HashSet<String> = self.library.following().into_iter().collect();
        let running = self.running.load(Ordering::Relaxed);
        let every = self.every().as_secs() as i64;
        let s = self.state();
        if !running && now() - s.updated > every {
            let me = self.clone();
            tokio::spawn(async move { me.refresh().await; });
        }
        let mut items: Vec<Value> = s.items.iter().filter(|(c, _)| subs.contains(*c)).flat_map(|(_, es)| es.iter().cloned()).collect();
        items.sort_by_key(|e| -whole(&e["published"]));
        let live = s.live.iter().filter(|(c, l)| subs.contains(*c) && !l.seen.is_empty()).map(|(_, l)| l.clone()).collect();
        let mut items = with_live(items, live);
        items.truncate(400);
        json!({ "items": items, "updated": s.updated, "updating": running || (!subs.is_empty() && s.items.is_empty()) })
    }

    /// The newest of what the followed channels put out, for the recommendations.
    pub fn items(&self) -> Vec<Value> { self.state().items.values().flatten().cloned().collect() }

    /// After a change of the library.
    pub fn after(self: &Arc<Self>, then: Then) {
        let me = self.clone();
        match then {
            Then::Nothing => {}
            Then::Follow(c) => { tokio::spawn(async move { me.one(c.clone()).await; me.lives(vec![c]).await; }); }
            Then::Leave(c) => {
                let mut s = self.state();
                s.items.remove(&c);
                s.live.remove(&c);
                s.asked.remove(&c);
            }
            Then::Refresh => { tokio::spawn(async move { me.refresh().await; }); }
        }
    }

    pub async fn refresh(self: &Arc<Self>) {
        // (while YouTube turns this address away, asking on only makes that last)
        if self.youtube.turned_away() || self.running.swap(true, Ordering::AcqRel) { return; }
        let t = Instant::now();
        let subs = self.library.following();
        let had: HashMap<String, HashSet<String>> = {
            let mut s = self.state();
            s.lengths = LENGTHS;
            s.items.iter().map(|(c, es)| (c.clone(), es.iter().map(|e| str(&e["id"]).to_owned()).collect())).collect()
        };
        let at = now();
        let due: Vec<String> = {
            let s = self.state();
            subs.iter().filter(|c| {
                let newest = s.items.get(*c).into_iter().flatten().map(|e| whole(&e["published"])).max();
                newest.is_none_or(|n| at - s.looked.get(*c).copied().unwrap_or(0) >= rests(n, at))
            }).cloned().collect()
        };
        let asked = due.len();
        let (most, wait) = if asked > MANY { (2, PAUSE) } else { (4, Duration::ZERO) };
        each(most, due, |c| { let me = self.clone(); async move { me.one(c).await; tokio::time::sleep(wait).await; } }).await;
        self.lives(subs.clone()).await;
        self.state().updated = now();
        self.desk.news(fresh(&self.state().items, &had, now()));
        self.keep();                                // before the pictures: those are slow, and may fail
        self.running.store(false, Ordering::Release);
        if !subs.is_empty() { log!("[feed] {asked} of {} channels in {:.1} s", subs.len(), t.elapsed().as_secs_f64()); }
        self.names().await;
    }

    fn keep(&self) {
        let subs: HashSet<String> = self.library.following().into_iter().collect();
        let s = self.state();
        let items: HashMap<&String, &Vec<Value>> = s.items.iter().filter(|(c, es)| subs.contains(*c) && !es.is_empty()).collect();
        if items.is_empty() { return; }
        let looked: HashMap<&String, &i64> = s.looked.iter().filter(|(c, _)| subs.contains(*c)).collect();
        let b = json!({ "updated": s.updated, "items": items, "looked": looked }).to_string();
        drop(s);
        if let Err(e) = write(&self.file, b.as_bytes()) { log!("[feed] not kept: {e}"); }
    }

    async fn one(&self, channel: String) {
        if self.youtube.turned_away() { return; }
        let Some(found) = self.newest(&channel).await else { return };
        // (it may have been left meanwhile)
        if self.library.follows(&channel) { let mut s = self.state(); s.looked.insert(channel.clone(), now()); s.items.insert(channel, found); }
    }

    /// A channel's newest uploads, followed or not. None: it can't be read now, or is no more.
    pub async fn newest(&self, channel: &str) -> Option<Vec<Value>> {
        let at = now();
        let feeds_work = {
            let s = self.state();
            if s.gone.get(channel).is_some_and(|t| *t > at) { return None; }
            s.down_until < at
        };
        let (mut found, mut gone) = (None, false);
        if feeds_work {
            let r = self.http.get(format!("https://www.youtube.com/feeds/videos.xml?channel_id={channel}")).timeout(Duration::from_secs(15)).send().await;
            let status = r.as_ref().map_or(0, |r| r.status().as_u16());
            if let Ok(r) = r && status == 200 { found = r.text().await.ok().filter(|t| t.contains("<feed")).map(|t| entries(&t, channel)); }
            let mut s = self.state();
            if found.is_some() { s.fails = 0; } else if status == 404 || status >= 500 {
                gone = status == 404;
                s.fails += 1;
                if s.fails >= DOWN_AFTER { (s.fails, s.down_until) = (0, at + DOWN_FOR); }
            }
        }
        if found.is_none() { found = self.from_page(channel).await; }
        let Some(mut found) = found else {
            // neither its feed nor its page is there: asked again tomorrow
            if gone { self.state().gone.insert(channel.to_owned(), at + DAY); }
            return None;
        };
        self.lengths(channel, &mut found).await;
        Some(found)
    }

    async fn videos(&self, channel: &str) -> Option<Vec<Value>> {
        let (status, d) = self.youtube.read(&format!("/api/v1/channels/{channel}/videos"), "").await;
        (status == 200).then(|| list(&d["videos"]).to_vec())
    }

    fn known(&self, channel: &str) -> HashMap<String, Value> {
        self.state().items.get(channel).into_iter().flatten().map(|e| (str(&e["id"]).to_owned(), e.clone())).collect()
    }

    /// The newest from the channel's page, when its feed can't be read.
    async fn from_page(&self, channel: &str) -> Option<Vec<Value>> {
        let all = self.videos(channel).await?;
        let (had, at) = (self.known(channel), now());
        Some(all.iter().take(15).filter(|v| is_video(str(&v["videoId"]))).map(|v| {
            let (mut published, mut views) = (whole(&v["published"]), v["viewCount"].clone());
            // "0 seconds ago, 0 views" is what couldn't be read: what was known is kept, and one never seen has no date
            // (unless the channel was known, so it really is new)
            if at - published < 600 && !yes(&views) {
                (published, views) = match had.get(str(&v["videoId"])) {
                    Some(o) => (whole(&o["published"]), o["views"].clone()),
                    None => (if had.is_empty() { 0 } else { at }, Value::Null),
                };
            }
            json!({
                "id": v["videoId"], "title": str(&v["title"]), "author": str(&v["author"]), "authorId": channel, "published": published, "views": views,
                "short": false, "len": whole(&v["lengthSeconds"]),
            })
        }).collect())
    }

    /// The feeds don't say how long a video is: what is known stays, and new ones are looked up on the channel's page.
    async fn lengths(&self, channel: &str, found: &mut [Value]) {
        let had = self.known(channel);
        for e in found.iter_mut() {
            let Some(o) = had.get(str(&e["id"])) else { continue };
            for k in ["len", "lenAsked"] { if let Some(v) = o.get(k) { e[k] = v.clone(); } }
        }
        if found.iter().any(|e| e.get("len").is_none() && !yes(&e["short"])) {
            let Some(all) = self.videos(channel).await else { return };
            for e in found.iter_mut().filter(|e| e.get("len").is_none() && !yes(&e["short"])) {
                e["len"] = all.iter().find(|v| v["videoId"] == e["id"]).map_or(0, |v| whole(&v["lengthSeconds"])).into();
            }
        }
        // not on its first page: the video itself, once (a live one stays at 0)
        let lately = now() - 14 * DAY;
        for e in found.iter_mut().filter(|e| whole(&e["len"]) == 0 && !yes(&e["short"]) && !yes(&e["lenAsked"]) && whole(&e["published"]) > lately) {
            {
                let mut s = self.state();
                if s.lengths == 0 { return; }
                s.lengths -= 1;
            }
            e["lenAsked"] = true.into();
            let (status, v) = self.youtube.read(&format!("/api/v1/videos/{}", str(&e["id"])), "fast=1&fields=lengthSeconds").await;
            if status == 200 { e["len"] = whole(&v["lengthSeconds"]).into(); }
        }
    }

    /// The Live tabs whose turn it is, the longest not asked first.
    async fn lives(self: &Arc<Self>, of: Vec<String>) {
        let at = now();
        let mut due: Vec<(i64, String)> = {
            let s = self.state();
            of.into_iter().filter(|c| s.gone.get(c).is_none_or(|t| *t <= at)).filter(|c| {
                s.live.get(c).is_none_or(|l| at - l.at > if l.streamed || !l.on.is_empty() { 840 } else { DAY })
            }).map(|c| (s.asked.get(&c).copied().unwrap_or(0), c)).collect()
        };
        due.sort();
        due.truncate(LIVE_ASKED);
        for (_, c) in &due { self.state().asked.insert(c.clone(), at); }
        each(2, due, |(_, c)| { let me = self.clone(); async move { me.live(c).await; } }).await;
    }

    async fn live(&self, channel: String) {
        if self.youtube.turned_away() { return; }
        // (asked anew: what was kept may be from before it began)
        let (status, d) = self.youtube.anew(&format!("/api/v1/channels/{channel}/streams"), "").await;
        let at = now();
        let mut new = match status {
            200 => { let (on, streamed) = live_in(&channel, &d["videos"], at); Live { at, streamed, on, seen: HashMap::new() } }
            404 => Live { at, ..Live::default() },              // it has no such tab: tomorrow again
            _ => return,                                        // what was known stays, and it is asked at the next look
        };
        if !self.library.follows(&channel) { return; }
        let mut s = self.state();
        // a stream seen before keeps when that was, so the order stays from one look to the next
        let had = s.live.get(&channel).map(|l| l.seen.clone()).unwrap_or_default();
        for e in &mut new.on {
            let since = had.get(str(&e["id"])).copied().unwrap_or(at);
            e["published"] = since.into();
            new.seen.insert(str(&e["id"]).to_owned(), since);
        }
        new.on.truncate(LIVE_EACH);
        s.live.insert(channel, new);
    }

    /// Channels that came without a name or a picture (from another app's file) get theirs.
    async fn names(&self) {
        let at = now();
        let bare: Vec<String> = {
            let d = self.library.state();
            let gone = self.state().gone.clone();
            d["subs"].as_object().into_iter().flatten().filter(|(c, s)| (str(&s["thumb"]).is_empty() || matches!(str(&s["name"]), "") || str(&s["name"]) == c.as_str()) && gone.get(*c).is_none_or(|t| *t <= at))
                .map(|(c, _)| c.clone()).take(20).collect()
        };
        let mut got = Vec::new();
        for c in bare {
            if self.youtube.turned_away() { break; }
            tokio::time::sleep(PAUSE).await;
            let (status, d) = self.youtube.read(&format!("/api/v1/channels/{c}"), "fields=author,authorThumbnails").await;
            if status == 200 { got.push((c, str(&d["author"]).chars().take(200).collect::<String>(), face(&d["authorThumbnails"]))); }
        }
        if got.is_empty() { return; }
        self.library.change(|d| for (c, name, face) in got {
            let Some(s) = d["subs"].get_mut(&c) else { continue };
            if !face.is_empty() && str(&s["thumb"]).is_empty() { s["thumb"] = face.into(); }
            if !name.is_empty() && (str(&s["name"]).is_empty() || str(&s["name"]) == c) { s["name"] = name.into(); }
        });
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const C: &str = "UCabcdefghijklmnopqrstuv";

    #[test]
    fn only_what_is_new_is_told() {
        let v = |id: &str, at: i64, short: bool| json!({ "id": id, "title": id, "author": "a", "published": at, "short": short });
        let at = 10 * DAY;
        let items = HashMap::from([
            ("a".to_owned(), vec![v("old", at - 5, false), v("one", at - 60, false), v("two", at - 9, false), v("short", at - 1, true), v("late", at - 2 * DAY, false)]),
            ("just followed".to_owned(), vec![v("x", at - 1, false)]),
        ]);
        let had = HashMap::from([("a".to_owned(), HashSet::from(["old".to_owned()]))]);
        assert_eq!(fresh(&items, &had, at).iter().map(|e| str(&e["id"])).collect::<Vec<_>>(), ["two", "one"]);
    }

    #[test]
    fn a_quiet_channel_rests() {
        let at = 100 * DAY;
        assert_eq!([0, 5, 20, 90].map(|d| rests(at - d * DAY, at)), [0, 7200, 21_600, DAY]);
    }

    #[test]
    fn a_channels_feed() {
        let xml = r#"<feed xmlns="x"><title>Channel</title><entry><id>yt:video:aaaaaaaaaaa</id><yt:videoId>aaaaaaaaaaa</yt:videoId><title>Tom &amp; Jerry</title>
            <link rel="alternate" href="https://www.youtube.com/shorts/aaaaaaaaaaa"/><author><name>A &lt;B&gt;</name><uri>u</uri></author><published>2026-12-01T11:00:05+00:00</published>
            <media:group><media:title>x</media:title><media:community><media:statistics views="1234"/></media:community></media:group></entry><entry><title>no id</title></entry></feed>"#;
        let e = entries(xml, C);
        assert_eq!(e.len(), 1);
        assert_eq!((str(&e[0]["title"]), str(&e[0]["author"]), &e[0]["views"], &e[0]["short"]), ("Tom & Jerry", "A <B>", &json!(1234), &json!(true)));
        assert_eq!(e[0]["published"].as_i64(), when("2026-12-01T11:00:05Z"));
    }

    #[test]
    fn what_is_live() {
        let tab = json!([
            { "videoId": "aaaaaaaaaaa", "liveNow": true, "viewCount": 5 }, { "videoId": "bbbbbbbbbbb", "liveNow": true, "viewCount": 9 }, { "videoId": "ccccccccccc", "published": 1 },
        ]);
        let (on, streamed) = live_in(C, &tab, STREAMED * 2);
        assert!(streamed);
        assert_eq!(on.iter().map(|e| str(&e["id"])).collect::<Vec<_>>(), ["bbbbbbbbbbb", "aaaaaaaaaaa"]);
        assert!(!live_in(C, &json!([{ "videoId": "ccccccccccc", "published": 1 }]), STREAMED * 2).1);
    }

    #[test]
    fn live_on_top_and_once() {
        let l = |id: &str, since: i64, more: &[&str]| Live { on: vec![json!({ "id": id, "live": true })], seen: more.iter().chain([&id]).map(|i| ((*i).to_owned(), since)).collect(), ..Live::default() };
        let out = with_live(vec![json!({ "id": "x" }), json!({ "id": "a" }), json!({ "id": "c" })], vec![l("a", 5, &["c"]), l("b", 9, &[])]);
        assert_eq!(out.iter().map(|e| str(&e["id"])).collect::<Vec<_>>(), ["b", "a", "x", "c"]);
        assert_eq!((&out[2]["live"], &out[3]["live"]), (&Value::Null, &json!(true)));
    }

    #[test]
    fn a_channels_picture() {
        let of = |u: &str| face(&json!([{ "url": "small", "width": 32 }, { "url": u, "width": 100 }, { "url": "big", "width": 512 }]));
        assert_eq!(of("https://yt3.ggpht.com/abc=s100"), "/ggpht/abc=s100");
        assert_eq!(of("http://127.0.0.1:3000/ggpht/abc=s100"), "/ggpht/abc=s100");
        assert_eq!(face(&json!([])), "");
    }
}
