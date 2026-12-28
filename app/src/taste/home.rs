//! Home in this person's own order, once they switch that on: the followed channels' new uploads, never pushed out, and
//! between them what goes with the videos watched last, channels and words that are liked, and what is popular.
use std::collections::{HashMap, HashSet};
use std::sync::Arc;
use std::time::Duration;

use serde_json::{Value, json};

use super::shorts::region;
use super::{DAY, Dice, Job, Profile, SHORT, Said, Taste, Tired, Viewing, because, by_score, id_of, length_of, no, owner, tags_of, views_of, words};
use crate::library::{State, whole, yes};
use crate::youtube::tree::{is_video, list, str};
use crate::youtube::words::now;
use crate::youtube::{Asked, asked};

/// Home isn't held up longer than this by the network.
const WAIT: Duration = Duration::from_millis(1500);
/// An upload this new is in the followed channels' own lane.
const FRESH: i64 = 7 * DAY;
/// What a liked channel's or word's score keeps each time it was shown and passed over.
const TIRED: f64 = 0.9;
/// What the page draws besides, where a list has it.
const KEEP: [&str; 9] = ["publishedText", "viewCountText", "authorThumbnails", "authorVerified", "premiereTimestamp", "description", "is4k", "hasCaptions", "isNew"];

/// What Home needs of the library.
#[derive(Debug, Default)]
struct View {
    subs: HashSet<String>,
    blocked: HashSet<String>,
    /// never shown: disliked, "Not interested", watched
    skip: HashSet<String>,
    /// watched halfway
    started: HashSet<String>,
    /// the last two watched
    recent: Vec<String>,
}

impl View {
    fn of(d: &State) -> Self {
        let keys = |k: &str| d[k].as_object().into_iter().flatten().map(|(k, _)| k.clone()).collect::<HashSet<_>>();
        let (mut skip, mut started, mut placed) = (HashSet::new(), HashSet::new(), HashSet::new());
        for (id, p) in d["pos"].as_object().into_iter().flatten() {
            let (t, len) = (whole(&p[0]) as f64, whole(&p[1]) as f64);
            if len <= 0.0 { continue; }
            placed.insert(id.as_str());
            if t >= 0.9 * len { skip.insert(id.clone()); } else if (0.15..=0.8).contains(&(t / len)) { started.insert(id.clone()); }
        }
        let hist: Vec<&str> = list(&d["hist"]).iter().map(|h| str(&h["id"])).collect();
        // one in the history without a place in it came from elsewhere (Google Takeout): it was watched
        skip.extend(hist.iter().enumerate().filter(|(i, id)| *i < 6 || !placed.contains(**id)).map(|(_, id)| (*id).to_owned()));
        skip.extend(list(&d["dislikes"]).iter().chain(list(&d["hidden"])).filter_map(Value::as_str).map(str::to_owned));
        Self { subs: keys("subs"), blocked: keys("blocked"), skip, started, recent: hist.iter().take(2).map(|i| (*i).to_owned()).collect() }
    }
}

/// A video of any list as the page reads it. None: not for Home.
fn item(v: &Value, from: &str, tag: Option<&str>) -> Option<Value> {
    let (id, len) = (id_of(v), length_of(v).max(0));
    if !is_video(id) || yes(&v["short"]) || !matches!(str(&v["type"]), "" | "video") { return None; }
    let (live, upcoming) = (yes(&v["liveNow"]) || yes(&v["live"]), yes(&v["isUpcoming"]) || yes(&v["upcoming"]));
    if (from != "sub" && (live || upcoming)) || (from == "kw" && (1..=SHORT).contains(&len)) { return None; }
    let mut out = json!({
        "id": id, "title": str(&v["title"]), "author": str(&v["author"]), "authorId": str(&v["authorId"]), "len": len, "published": whole(&v["published"]), "src": from,
        "views": views_of(v).as_i64().filter(|n| *n >= 0),
    });
    for k in KEEP.into_iter().filter(|k| yes(&v[*k])) {
        out[k] = match &v[k] { Value::String(s) if k == "description" => s.chars().take(300).collect::<String>().into(), x => x.clone() };
    }
    if live { out["live"] = true.into(); }
    if upcoming { out["upcoming"] = true.into(); }
    if let Some(t) = tag { out["tags"] = json!([t]); }
    Some(out)
}

impl Tired {
    /// The first Home of a day: every liked channel and word in what is seen first gets a little more tired, once per video.
    fn after(&mut self, p: &Profile, items: &[Value], day: i64) {
        if self.day == day { return; }
        self.day = day;
        for v in items.iter().take(24) {
            let title = str(&v["title"]);
            let all: HashSet<String> = words::tokens(title, tags_of(v), "").into_iter().chain(words::words(title)).collect();
            if p.ch.get(str(&v["authorId"])).is_some_and(|s| *s > 0.0) { *self.ch.entry(str(&v["authorId"]).to_owned()).or_default() += 1; }
            for w in all { if p.kw.get(&w).is_some_and(|s| *s > 0.0) { *self.kw.entry(w).or_default() += 1; } }
        }
        self.ch.retain(|k, _| p.ch.get(k).is_some_and(|s| *s > 0.0));
        self.kw.retain(|k, _| p.kw.get(k).is_some_and(|s| *s > 0.0));
    }

    /// Watched and liked: not tired of it any more.
    pub(super) fn rested(&mut self, x: &Viewing) {
        self.ch.remove(&x.channel);
        for w in x.tokens().into_iter().chain(words::words(&x.title)) { self.kw.remove(&w); }
    }
}

impl Taste {
    fn ask_list(self: &Arc<Self>, key: String, path: String, query: Vec<(&str, &str)>, from: &'static str, tag: Option<&str>) -> Job {
        let query = url::form_urlencoded::Serializer::new(String::new()).extend_pairs(query).finish();
        let (me, tag) = (self.clone(), tag.map(str::to_owned));
        Job { key, good: Duration::from_secs(1800), get: Box::pin(async move {
            let (status, v) = me.youtube.read(&path, &query).await;
            let all = if from == "rel" { &v["recommendedVideos"] } else { &v };
            (status == 200).then(|| list(all).iter().filter_map(|x| item(x, from, tag.as_deref())).collect())
        }) }
    }

    fn jobs(self: &Arc<Self>, p: &Profile, view: &View, q: &Asked, dice: &mut Dice) -> Vec<Job> {
        let (region, hl) = (region(q), asked(q, "hl"));
        let mut jobs = Vec::new();
        if asked(q, "rel") != "0" {
            for id in view.recent.iter().filter(|i| is_video(i)) {
                jobs.push(self.ask_list(format!("hrel:{id}"), format!("/api/v1/videos/{id}"), vec![("hl", hl), ("region", region)], "rel", None));
            }
        }
        // three of the words, the stronger ones more often
        let mut words: Vec<(&String, f64)> = by_score(&p.kw).into_iter().filter(|(w, s)| *s > 0.5 && !w.starts_with("genre:") && w.chars().count() >= 3).take(15).collect();
        for _ in 0..words.len().min(3) {
            let mut at = dice.next() * words.iter().map(|w| w.1).sum::<f64>();
            let i = words.iter().position(|w| { at -= w.1; at <= 0.0 }).unwrap_or(words.len() - 1);
            let w = words.remove(i).0;
            jobs.push(self.ask_list(format!("hkw:{region}:{w}"), "/api/v1/search".into(), vec![("q", w), ("type", "video"), ("hl", hl), ("region", region)], "kw", Some(w)));
        }
        if asked(q, "trend") != "0" {
            jobs.push(self.ask_list(format!("htr:{region}:{hl}"), "/api/v1/trending".into(), vec![("hl", hl), ("region", region)], "trend", None));
        }
        for (c, _) in by_score(&p.ch).into_iter().filter(|(c, s)| *s > 1.0 && !view.subs.contains(*c) && !view.blocked.contains(*c)).take(4) {
            let (me, c) = (self.clone(), c.clone());
            jobs.push(Job { key: format!("hch:{c}"), good: Duration::from_secs(3600), get: Box::pin(async move { Some(me.feed.newest(&c).await?.iter().filter_map(|v| item(v, "chan", None)).collect()) }) });
        }
        jobs
    }

    /// GET /api/p/yt/home?n=&region=&hl=&rel=&trend=
    pub async fn home(self: &Arc<Self>, q: &Asked) -> Said {
        let n = asked(q, "n").parse::<usize>().unwrap_or(120).clamp(1, 200);
        let (p, tired) = { let m = self.mind(); (m.profile.clone(), m.tired.clone()) };
        if !(p.learn && p.home) { return no(409, "off"); }
        let view = View::of(&self.library.state());
        let mut all: Vec<Value> = list(&self.feed.page()["items"]).iter().filter_map(|v| item(v, "sub", None)).collect();
        let jobs = self.jobs(&p, &view, q, &mut Dice::new());
        for pool in self.gather(jobs, WAIT).await { all.extend(pool.iter().cloned()); }
        let items = rank(&p, &view, &tired, all, n, now(), &mut Dice::new());
        {
            let mut m = self.mind();
            // (switched off or started anew meanwhile: that stays)
            if m.profile.home && m.profile.reset_at == p.reset_at { m.tired.after(&p, &items, now() / DAY); }
        }
        let personal = p.ch.values().any(|s| *s > 0.0) || !p.kw.is_empty();
        (200, json!({ "items": items, "personal": personal, "learned": p.learned() }))
    }
}

/// Two from the followed channels (what is live, then this week's uploads, at most three of a channel, its others later and
/// one in three; none is left out, even past `n`), then one of the rest (at most two of a channel, something new in every
/// fourth place).
fn rank(p: &Profile, view: &View, tired: &Tired, all: Vec<Value>, n: usize, at: i64, dice: &mut Dice) -> Vec<Value> {
    // only what is liked tires; what was learned stays
    let liked = |t: &HashMap<String, f64>, by: &HashMap<String, i32>, k: &str| {
        let s = t.get(k).copied().unwrap_or(0.0);
        if s > 0.0 { s * TIRED.powi(by.get(k).copied().unwrap_or(0)) } else { s }
    };
    let own = |v: &Value| p.ch.get(str(&v["authorId"])).copied().unwrap_or(0.0);
    let fresh = |v: &Value| view.subs.contains(str(&v["authorId"])) && (v["live"] == true || at - whole(&v["published"]) < FRESH);
    let mut place: HashMap<String, usize> = HashMap::new();
    let mut best: Vec<(f64, Value)> = Vec::new();
    for v in all {
        let id = str(&v["id"]);
        if view.skip.contains(id) || view.blocked.contains(str(&v["authorId"])) { continue; }
        if !view.subs.contains(str(&v["authorId"])) && own(&v) <= -3.0 { continue; }        // one that is clicked away again and again
        let title = str(&v["title"]);
        let tokens = words::tokens(title, tags_of(&v), "");
        let more: Vec<String> = words::words(title).into_iter().filter(|w| !tokens.contains(w)).collect();
        let sum = tokens.iter().map(|t| liked(&p.kw, &tired.kw, t)).sum::<f64>() + 0.5 * more.iter().map(|w| liked(&p.kw, &tired.kw, w)).sum::<f64>();
        let kw = sum / ((tokens.len() + more.len()).max(1) as f64).sqrt();
        let from = match str(&v["src"]) { "sub" if fresh(&v) => 0.6, "rel" => 0.5, "chan" => 0.4, "kw" => 0.25, _ => 0.1 };
        let new = whole(&v["published"]) > 0 && at - whole(&v["published"]) < 3 * DAY;
        let s = 0.5 * liked(&p.ch, &tired.ch, str(&v["authorId"])) + 0.6 * kw + from + 0.1 * (1.0 + whole(&v["views"]).max(0) as f64).log10() / 7.0
            + if new { 0.25 } else { 0.0 } - if view.started.contains(id) { 0.2 } else { 0.0 } + dice.about(0.15);
        match place.get(id) {
            Some(i) => {
                // in two lists: a bit likelier. The feed's own stays (it has the date and whether it is live), else the better
                let had = &mut best[*i];
                if had.1["src"] != "sub" && (v["src"] == "sub" || s > had.0) { had.1 = v; }
                had.0 = had.0.max(s) + 0.15;
            }
            None => { place.insert(id.to_owned(), best.len()); best.push((s, v)); }
        }
    }
    let nth = |v: &Value| place.get(str(&v["id"])).copied().unwrap_or(0);
    let (mut lane, mut rest): (Vec<_>, Vec<_>) = best.into_iter().partition(|b| fresh(&b.1));
    rest.sort_by(|a, b| b.0.total_cmp(&a.0));
    // what is live in the feed's order, then the week's uploads, those of channels that are clicked away last
    lane.sort_by(|(s, a), (t, b)| match (a["live"] == true, b["live"] == true) {
        (true, true) => nth(a).cmp(&nth(b)),
        (false, false) => (own(a) <= -3.0).cmp(&(own(b) <= -3.0)).then(t.total_cmp(s)),
        (x, y) => y.cmp(&x),
    });

    let mut other = Other::default();
    let mut explore: Vec<&Value> = rest.iter().map(|r| &r.1).filter(|v| matches!(str(&v["src"]), "kw" | "trend")).collect();
    dice.shuffle(&mut explore);
    for (_, v) in &rest {
        if other.out.len() >= n { break; }
        if other.out.len() % 4 == 3 && let Some(e) = explore.pop() { other.take(e, "new"); }
        if other.out.len() < n { other.take(v, str(&v["src"])); }
    }
    let mut many: HashMap<String, usize> = HashMap::new();
    let (head, later): (Vec<Value>, Vec<Value>) = lane.into_iter().map(|l| l.1).partition(|v| {
        if v["live"] == true { return true; }
        let c = many.entry(owner(v).to_owned()).or_default();
        *c += 1;
        *c <= 3
    });
    let first = head.len();
    let mut lane = head.into_iter().chain(later).enumerate().peekable();
    let mut other = other.out.into_iter().peekable();
    let named = |v: &Value| because(v, str(&v["src"]));
    let mut out = Vec::new();
    while out.len() < n && (lane.peek().is_some() || other.peek().is_some()) {
        let two = if lane.peek().is_some_and(|l| l.0 < first) { 2 } else { 1 };
        for _ in 0..two { if out.len() < n && let Some((_, v)) = lane.next() { out.push(named(&v)); } }
        for _ in two..3 { if out.len() < n && let Some(v) = other.next() { out.push(v); } }
    }
    out.extend(lane.map(|l| named(&l.1)));               // `n` is for the rest: the week's uploads past it come after
    out
}

/// What isn't from the followed channels.
#[derive(Default)]
struct Other { out: Vec<Value>, ids: HashSet<String>, owners: HashMap<String, usize> }

impl Other {
    fn take(&mut self, v: &Value, why: &str) {
        if self.owners.get(owner(v)).is_some_and(|n| *n >= 2) || !self.ids.insert(str(&v["id"]).to_owned()) { return; }
        *self.owners.entry(owner(v).to_owned()).or_default() += 1;
        self.out.push(because(v, why));
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const AT: i64 = 100 * DAY;

    fn video(id: &str, by: &str, from: &str, days: i64) -> Value { json!({ "id": id, "title": "", "authorId": by, "src": from, "published": AT - days * DAY, "views": 10 }) }

    fn view() -> View { View { subs: ["s".to_owned(), "t".to_owned()].into(), blocked: ["no".to_owned()].into(), skip: ["seen".to_owned()].into(), ..View::default() } }

    fn go(p: &Profile, all: Vec<Value>, n: usize) -> Vec<String> { rank(p, &view(), &Tired::default(), all, n, AT, &mut Dice(3)).iter().map(|v| str(&v["id"]).to_owned()).collect() }

    #[test]
    fn two_of_the_followed_then_one_of_the_rest() {
        let mut all: Vec<Value> = (0..4).map(|i| video(&format!("s{i}"), if i % 2 == 0 { "s" } else { "t" }, "sub", 1)).collect();
        all.extend((0..4).map(|i| video(&format!("o{i}"), &format!("c{i}"), "trend", 30)));
        all.extend([video("seen", "s", "sub", 1), video("hers", "no", "rel", 1)]);
        let out = go(&Profile::default(), all, 6);
        assert_eq!(out.iter().map(|i| &i[..1]).collect::<String>(), "ssosso");
    }

    #[test]
    fn a_new_upload_is_never_left_out() {
        let out = go(&Profile::default(), (0..8).map(|i| video(&format!("s{i}"), "s", "sub", 1)).collect(), 3);
        assert_eq!(out.len(), 8);
    }

    #[test]
    fn live_first_and_liked_before_others() {
        let mut live = video("live", "t", "sub", 0);
        live["live"] = true.into();
        let p = Profile { ch: [("liked".into(), 8.0), ("away".into(), -5.0)].into(), ..Profile::default() };
        let out = go(&p, vec![video("new", "s", "sub", 1), video("a", "x", "trend", 30), video("b", "liked", "rel", 30), video("c", "away", "rel", 30), live], 10);
        assert_eq!(out, ["live", "new", "b", "a"]);
    }

    #[test]
    fn passed_over_is_a_little_tired() {
        let p = Profile { ch: [("c".into(), 5.0)].into(), kw: [("castle".into(), 1.0), ("rain".into(), -1.0)].into(), ..Profile::default() };
        let shown = [json!({ "id": "x", "title": "Castle rain", "authorId": "c" })];
        let mut t = Tired::default();
        t.after(&p, &shown, 5);
        t.after(&p, &shown, 5);
        assert_eq!((t.ch["c"], t.kw["castle"], t.kw.len()), (1, 1, 1));
        t.rested(&Viewing { channel: "c".into(), title: "Castle".into(), ..Viewing::default() });
        assert!(t.ch.is_empty() && t.kw.is_empty());
    }

    #[test]
    fn what_was_watched() {
        let d: State = serde_json::from_value(json!({
            "hist": [{ "id": "a" }, { "id": "b" }, { "id": "c" }, { "id": "d" }, { "id": "e" }, { "id": "f" }, { "id": "half" }, { "id": "old" }], "pos": { "half": [50, 100, 1], "end": [95, 100, 1] },
            "dislikes": ["bad"], "hidden": [], "subs": {}, "blocked": {},
        })).unwrap();
        let v = View::of(&d);
        assert!(["a", "f", "old", "end", "bad"].iter().all(|i| v.skip.contains(*i)) && !v.skip.contains("half"));
        assert!(v.started.contains("half"));
        assert_eq!(v.recent, ["a", "b"]);
    }
}
