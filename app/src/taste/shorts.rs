//! The next Shorts: from the followed channels, YouTube's own next ones after those watched to the end, channels and words
//! that are liked, and what is popular. Ordered by what is known of this person, with some room for new things.
use std::collections::{HashMap, HashSet};
use std::sync::Arc;
use std::time::Duration;

use serde_json::{Value, json};

use super::{DAY, Dice, Job, Profile, SHORT, Said, Taste, because, by_score, id_of, length_of, owner, tags_of, views_of, words};
use crate::library::whole;
use crate::youtube::tree::{is_video, list, str};
use crate::youtube::words::now;
use crate::youtube::{Asked, asked};

/// A Short that was seen doesn't come back for this long.
const AWAY: i64 = 30 * DAY;
/// How long the page waits for all of them together.
const WAIT: Duration = Duration::from_secs(8);

fn minutes(n: u64) -> Duration { Duration::from_secs(n * 60) }

fn item(v: &Value, from: &str, tag: Option<&str>) -> Option<Value> {
    let (id, len) = (id_of(v), length_of(v));
    if !is_video(id) || (!matches!(from, "sub" | "chan" | "reel") && !(1..=SHORT).contains(&len)) { return None; }
    Some(json!({
        "id": id, "title": str(&v["title"]), "author": str(&v["author"]), "authorId": str(&v["authorId"]), "views": views_of(v), "published": whole(&v["published"]),
        "len": len, "src": from, "tags": tag.into_iter().collect::<Vec<_>>(),
    }))
}

pub fn region(q: &Asked) -> &str { Some(asked(q, "region")).filter(|r| r.len() == 2 && r.bytes().all(|b| b.is_ascii_uppercase())).unwrap_or("US") }

impl Taste {
    fn search_shorts(self: &Arc<Self>, words: &str, region: &str, from: &'static str, tag: Option<&str>) -> Job {
        let query = url::form_urlencoded::Serializer::new(String::new()).append_pair("q", words).append_pair("type", "video").append_pair("duration", "short").append_pair("region", region).finish();
        let (me, tag) = (self.clone(), tag.map(str::to_owned));
        let key = tag.as_ref().map_or_else(|| format!("pop:{region}"), |t| format!("kw:{region}:{t}"));
        Job { key, good: minutes(30), get: Box::pin(async move {
            let (status, v) = me.youtube.read("/api/v1/search", &query).await;
            (status == 200).then(|| list(&v).iter().filter_map(|x| item(x, from, tag.as_deref())).collect())
        }) }
    }

    /// GET /api/p/yt/shorts/next?n=&region=&skip=. `seq=1`: for the Shorts player, which only needs ids; `seed`: the one
    /// it was opened on.
    pub async fn next_shorts(self: &Arc<Self>, q: &Asked) -> Said {
        let n = asked(q, "n").parse::<usize>().unwrap_or(10).clamp(1, 30);
        let region = region(q);
        let p = self.mind().profile.clone();
        let (subs, blocked, mut skip) = {
            let d = self.library.state();
            let keys = |k: &str| d[k].as_object().into_iter().flatten().map(|(k, _)| k.clone()).collect::<HashSet<_>>();
            let not: HashSet<String> = list(&d["dislikes"]).iter().chain(list(&d["hidden"])).filter_map(Value::as_str).map(str::to_owned).collect();
            (keys("subs"), keys("blocked"), not)
        };
        skip.extend(asked(q, "skip").split(',').filter(|i| is_video(i)).take(300).map(str::to_owned));
        let mut jobs = Vec::new();
        if asked(q, "seq") == "1" {
            // (YouTube's next ones come without titles, so they aren't for Home's shelf)
            let mut seeds: Vec<String> = Some(asked(q, "seed")).filter(|s| is_video(s)).map(str::to_owned).into_iter().chain(p.seeds.clone()).collect();
            seeds.dedup();
            for s in seeds.into_iter().take(2) {
                let me = self.clone();
                jobs.push(Job { key: format!("reel:{s}"), good: minutes(30), get: Box::pin(async move {
                    Some(me.youtube.shorts_after(&s).await?.iter().filter_map(|id| item(&json!({ "videoId": id }), "reel", None)).collect())
                }) });
            }
        }
        for (c, _) in by_score(&p.ch).into_iter().filter(|(c, s)| *s > 0.5 && !subs.contains(*c)).take(6) {
            let (me, c) = (self.clone(), c.clone());
            jobs.push(Job { key: format!("ch:{c}"), good: minutes(60), get: Box::pin(async move {
                Some(me.feed.newest(&c).await?.iter().filter(|v| v["short"] == true).filter_map(|v| item(v, "chan", None)).collect())
            }) });
        }
        for (w, _) in by_score(&p.kw).into_iter().filter(|(w, s)| *s > 0.5 && !w.starts_with("genre:")).take(5) {
            jobs.push(self.search_shorts(&format!("{w} #shorts"), region, "kw", Some(w)));
        }
        jobs.push(self.search_shorts("#shorts", region, "pop", None));
        let mut all: Vec<Value> = self.feed.items().iter().filter(|v| v["short"] == true && subs.contains(str(&v["authorId"]))).filter_map(|v| item(v, "sub", None)).collect();
        for pool in self.gather(jobs, WAIT).await { all.extend(pool.iter().cloned()); }
        let learned = json!({ "channels": p.ch.values().filter(|s| **s > 0.0).count(), "keywords": p.kw.len() });
        (200, json!({ "items": rank(&p, all, n, skip, &blocked, now(), &mut Dice::new()), "learned": learned }))
    }
}

/// The best `n`: at most two of a channel, not more than three on one topic while there is something else, and something
/// new in every fourth place.
fn rank(p: &Profile, all: Vec<Value>, n: usize, mut skip: HashSet<String>, blocked: &HashSet<String>, at: i64, dice: &mut Dice) -> Vec<Value> {
    let mut best: HashMap<String, (f64, Value)> = HashMap::new();
    for v in all {
        let id = str(&v["id"]);
        if skip.contains(id) || p.seen.get(id).is_some_and(|t| at - t < AWAY) { continue; }
        let tokens = words::tokens(str(&v["title"]), tags_of(&v), "");
        let kw = if tokens.is_empty() { 0.0 } else { tokens.iter().filter_map(|t| p.kw.get(t)).sum::<f64>() / (tokens.len() as f64).sqrt() };
        let channel = p.ch.get(str(&v["authorId"])).copied().unwrap_or(0.0);
        // turned down wherever else it comes from: one of YouTube's next ones, which don't say whose they are, may be the
        // same as a search's result, which does
        if blocked.contains(str(&v["authorId"])) || channel <= -3.0 || kw <= -1.0 {
            best.remove(id);
            skip.insert(id.to_owned());
            continue;
        }
        let from = match str(&v["src"]) { "sub" => 0.6, "reel" => 0.8, "chan" => 0.4, "kw" => 0.2, _ => 0.0 };
        let new = whole(&v["published"]) > 0 && at - whole(&v["published"]) < 3 * DAY;
        let s = channel + 0.6 * kw + from + 0.1 * (1.0 + whole(&v["views"]).max(0) as f64).log10() / 7.0 + if new { 0.2 } else { 0.0 } + dice.about(0.15);
        let id = id.to_owned();
        if best.get(&id).is_none_or(|b| b.0 < s) { best.insert(id, (s, v)); }
    }
    let mut ranked: Vec<(f64, Value)> = best.into_values().collect();
    ranked.sort_by(|a, b| b.0.total_cmp(&a.0));

    let mut batch = Batch { n, ..Batch::default() };
    let mut explore: Vec<&Value> = ranked.iter().map(|r| &r.1).filter(|v| v["src"] == "pop").collect();
    dice.shuffle(&mut explore);
    let mut held = Vec::new();
    for (_, v) in &ranked {
        if batch.full() { break; }
        if batch.out.len() % 4 == 3 && let Some(e) = explore.pop() && batch.fits(e, false) {
            batch.add(e, "new");
            if batch.full() { break; }
        }
        if batch.fits(v, false) { batch.add(v, str(&v["src"])); } else if batch.fits(v, true) { held.push(v); }
    }
    // too few without them: the same topic again rather than nothing
    for v in held { if !batch.full() && batch.fits(v, true) { batch.add(v, str(&v["src"])); } }
    batch.out
}

#[derive(Default)]
struct Batch { n: usize, out: Vec<Value>, ids: HashSet<String>, owners: HashMap<String, usize>, topics: HashMap<String, usize>, nameless: usize }

fn topics(v: &Value) -> Vec<String> { words::tokens(str(&v["title"]), tags_of(v), "") }

impl Batch {
    fn full(&self) -> bool { self.out.len() >= self.n }

    fn add(&mut self, v: &Value, why: &str) {
        self.ids.insert(str(&v["id"]).to_owned());
        *self.owners.entry(owner(v).to_owned()).or_default() += 1;
        for t in topics(v) { *self.topics.entry(t).or_default() += 1; }
        if v["src"] == "reel" { self.nameless += 1; }
        self.out.push(because(v, why));
    }

    fn fits(&self, v: &Value, loose: bool) -> bool {
        if self.ids.contains(str(&v["id"])) || self.owners.get(owner(v)).is_some_and(|n| *n >= 2) { return false; }
        // YouTube's next ones say nothing to judge them by: half of a batch at most
        if v["src"] == "reel" && str(&v["authorId"]).is_empty() && self.nameless >= (self.n / 2).max(2) { return false; }
        loose || topics(v).iter().all(|t| self.topics.get(t).is_none_or(|n| *n < 3))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn short(id: usize, by: &str, from: &str, tag: &str) -> Value {
        json!({ "id": format!("video{id:06}"), "title": "", "authorId": by, "src": from, "tags": if tag.is_empty() { vec![] } else { vec![tag] }, "views": 100, "published": 0 })
    }

    fn go(p: &Profile, all: Vec<Value>, n: usize) -> Vec<Value> { rank(p, all, n, HashSet::new(), &["blocked".to_owned()].into(), 100 * DAY, &mut Dice(7)) }

    #[test]
    fn liked_first_and_never_what_is_not() {
        let p = Profile { ch: [("a".into(), 5.0), ("b".into(), -4.0)].into(), kw: [("bad".into(), -2.0)].into(), seen: [("video000009".to_owned(), 99 * DAY)].into(), ..Profile::default() };
        let out = go(&p, vec![short(1, "c", "pop", ""), short(2, "a", "chan", ""), short(3, "b", "chan", ""), short(4, "blocked", "sub", ""), short(5, "d", "kw", "bad"), short(9, "a", "sub", ""), short(5, "", "reel", "")], 10);
        assert_eq!(out.iter().map(|v| str(&v["id"])).collect::<Vec<_>>(), ["video000002", "video000001"]);
        assert_eq!(out[0]["why"], "chan");
    }

    #[test]
    fn some_of_everything() {
        let p = Profile::default();
        assert_eq!(go(&p, (0..9).map(|i| short(i, "same", "sub", "")).collect(), 9).len(), 2);
        assert_eq!(go(&p, (0..9).map(|i| short(i, "", "reel", "")).collect(), 8).len(), 4);
        // one topic only: rather that than nothing
        assert_eq!(go(&p, (0..9).map(|i| short(i, &i.to_string(), "kw", "cats")).collect(), 8).len(), 8);
        let mixed: Vec<Value> = (0..6).map(|i| short(i, &i.to_string(), "sub", "cats")).chain((6..12).map(|i| short(i, &i.to_string(), "pop", ""))).collect();
        let out = go(&p, mixed, 6);
        assert_eq!(out.iter().filter(|v| v["src"] == "sub").count(), 3);
    }
}
