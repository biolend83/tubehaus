//! What this person likes, learned from what they watch here and kept nowhere else: a score for each channel and word, in
//! library/shorts.json. The Shorts are picked by it; Home too, once "Personal recommendations" is switched on.
mod home;
mod shorts;
mod words;

use std::collections::{HashMap, HashSet};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use std::time::{Duration, Instant};

use futures_util::future::BoxFuture;
use serde_json::{Value, json};

use crate::library::feed::Feed;
use crate::library::{Library, read, text, whole, write, yes};
use crate::log::log;
use crate::youtube::YouTube;
use crate::youtube::tree::{is_channel, is_video, list, str};
use crate::youtube::words::now;

/// A day takes this much off a score, and none goes beyond this.
const FADE: f64 = 0.97;
const MOST: f64 = 10.0;
/// What counts as a Short among a search's results, in seconds.
const SHORT: i64 = 180;
/// How far a page's clock may be behind: for a viewing told as it happens, and for one told later.
const BEHIND: i64 = 600;
const BEHIND_LATER: i64 = 120;
const DAY: i64 = 86_400;
const CHANNELS: usize = 300;
const WORDS: usize = 500;

/// Random numbers, good enough for some variety.
pub(super) struct Dice(u64);

impl Dice {
    fn new() -> Self { let mut b = [0u8; 8]; let _ = getrandom::getrandom(&mut b); Self(u64::from_le_bytes(b)) }

    /// 0 to 1.
    fn next(&mut self) -> f64 {
        self.0 = self.0.wrapping_add(0x9E37_79B9_7F4A_7C15);
        let mut z = self.0;
        z = (z ^ (z >> 30)).wrapping_mul(0xBF58_476D_1CE4_E5B9);
        z = (z ^ (z >> 27)).wrapping_mul(0x94D0_49BB_1331_11EB);
        ((z ^ (z >> 31)) >> 11) as f64 / (1u64 << 53) as f64
    }

    /// Around 0, mostly within `by`.
    fn about(&mut self, by: f64) -> f64 { by * (-2.0 * (1.0 - self.next()).ln()).sqrt() * (std::f64::consts::TAU * self.next()).cos() }

    fn shuffle<T>(&mut self, l: &mut [T]) { for i in (1..l.len()).rev() { l.swap(i, ((self.next() * (i + 1) as f64) as usize).min(i)); } }
}

type Scores = HashMap<String, f64>;

#[derive(Clone, Debug, Default)]
struct Profile {
    ch: Scores,
    kw: Scores,
    names: HashMap<String, String>,
    /// Shorts seen, and when
    seen: HashMap<String, i64>,
    /// the last Shorts watched to the end or liked
    seeds: Vec<String>,
    /// viewings counted, so none counts twice
    ev: Vec<String>,
    /// the two switches
    learn: bool,
    home: bool,
    /// what was watched before these doesn't count
    reset_at: i64,
    home_at: i64,
    decayed: i64,
}

fn scores(v: &Value) -> Scores {
    v.as_object().into_iter().flatten().filter_map(|(k, v)| Some((k.clone(), v.as_f64().filter(|n| n.abs() < 1e12)?))).collect()
}

/// By score, the strongest first.
fn by_score(t: &Scores) -> Vec<(&String, f64)> {
    let mut all: Vec<_> = t.iter().map(|(k, s)| (k, *s)).collect();
    all.sort_by(|a, b| b.1.total_cmp(&a.1).then_with(|| a.0.cmp(b.0)));
    all
}

/// Only the `most` strongest, liked or not.
fn strongest(t: &mut Scores, most: usize) {
    if t.len() <= most { return; }
    let mut all: Vec<_> = t.drain().collect();
    all.sort_by(|a, b| b.1.abs().total_cmp(&a.1.abs()));
    all.truncate(most);
    t.extend(all);
}

fn cap(s: f64) -> f64 { s.clamp(-MOST, MOST) }

/// One viewing.
#[derive(Clone, Debug, Default)]
struct Viewing {
    long: bool,
    id: String,
    at: i64,
    ev: String,
    channel: String,
    author: String,
    title: String,
    genre: String,
    tags: Vec<String>,
    watched: f64,
    len: i64,
    liked: bool,
    disliked: bool,
}

impl Viewing {
    fn read(b: &Value, at: i64) -> Result<Self, &'static str> {
        if !b.is_object() { return Err("bad event"); }
        let long = match str(&b["kind"]) { "long" => true, "short" => false, _ => return Err("bad kind") };
        if !is_video(str(&b["id"])) { return Err("bad id"); }
        let ev = str(&b["ev"]);
        let good = (1..=64).contains(&ev.len()) && ev.bytes().all(|b| b.is_ascii_alphanumeric() || b"_:.-".contains(&b));
        let when = if b["at"].is_number() { whole(&b["at"]) } else { at };
        let number = |v: &Value| v.as_f64().or_else(|| v.as_str()?.parse().ok()).filter(|n| n.is_finite()).unwrap_or(0.0).clamp(0.0, DAY as f64);
        Ok(Self {
            long, id: str(&b["id"]).to_owned(), at: if when > at + 300 { at } else { when }, ev: if good { ev.to_owned() } else { String::new() },
            channel: str(&b["authorId"]).to_owned(), author: text(&b["author"], 100), title: str(&b["title"]).chars().take(300).collect(), genre: text(&b["genre"], 40),
            tags: list(&b["keywords"]).iter().filter_map(Value::as_str).take(15).map(str::to_owned).collect(),
            watched: number(&b["watched"]), len: number(&b["len"]) as i64, liked: yes(&b["liked"]), disliked: yes(&b["disliked"]),
        })
    }

    fn tokens(&self) -> Vec<String> { words::tokens(&self.title, self.tags.iter().map(String::as_str), &self.genre) }

    /// How much it says it was liked: swiped away < 0 < watched < looped < liked. Few watch a long one to its end, so that
    /// goes gentler.
    fn says(&self) -> f64 {
        let ratio = self.watched / (self.len as f64).max(1.0);
        let e = if !self.long {
            if self.watched < 2.0 || ratio < 0.2 { -1.0 } else if ratio < 0.8 { 0.3 } else { 1.0 + 0.5 * (ratio.floor() - 1.0).clamp(0.0, 3.0) }
        } else if self.len == 0 {
            if self.watched < 2.0 { -0.8 } else if self.watched < 120.0 { 0.2 } else { 0.6 }
        } else if self.watched < 2.0 || ratio < 0.15 { -0.8 } else if ratio < 0.5 { 0.2 } else if ratio < 0.85 { 0.6 } else { 1.0 };
        e + if self.liked { 2.0 } else { 0.0 } - if self.disliked { 3.0 } else { 0.0 }
    }
}

impl Profile {
    fn read(d: &Value) -> Self {
        let of = |k: &str| list(&d[k]).iter().filter_map(Value::as_str).map(str::to_owned).collect();
        Self {
            ch: scores(&d["ch"]), kw: scores(&d["kw"]), seen: scores(&d["seen"]).into_iter().map(|(k, t)| (k, t as i64)).collect(),
            names: d["names"].as_object().into_iter().flatten().filter_map(|(k, v)| Some((k.clone(), v.as_str()?.to_owned()))).collect(),
            seeds: of("seeds"), ev: of("ev"), learn: d["learn"].as_bool().unwrap_or(true), home: d["home"].as_bool().unwrap_or(false),
            reset_at: whole(&d["resetAt"]), home_at: whole(&d["homeAt"]), decayed: Some(whole(&d["decayed"])).filter(|t| *t > 0).unwrap_or_else(now),
        }
    }

    fn write(&self) -> Value {
        json!({
            "ch": self.ch, "kw": self.kw, "names": self.names, "seen": self.seen, "seeds": self.seeds, "ev": self.ev, "learn": self.learn, "home": self.home,
            "resetAt": self.reset_at, "homeAt": self.home_at, "decayed": self.decayed,
        })
    }

    fn fade(&mut self, at: i64) {
        let days = (at - self.decayed) as f64 / DAY as f64;
        if days < 0.25 { return; }
        let by = FADE.powf(days);
        for t in [&mut self.ch, &mut self.kw] {
            t.retain(|_, s| { *s *= by; s.abs() >= 0.05 });
        }
        self.decayed = at;
    }

    fn learn(&mut self, x: &Viewing, at: i64) -> f64 {
        let e = x.says();
        let tokens = x.tokens();
        let add = |t: &mut Scores, k: &str, by: f64| { let s = t.entry(k.to_owned()).or_insert(0.0); *s = cap(*s + by); };
        if is_channel(&x.channel) {
            add(&mut self.ch, &x.channel, e);
            self.names.insert(x.channel.clone(), x.author.clone());
        }
        for t in &tokens { add(&mut self.kw, t, e * 0.5); }
        if x.long {
            // its title says more than its tags
            for w in words::words(&x.title).iter().filter(|w| !tokens.contains(w)) { add(&mut self.kw, w, e * 0.2); }
            return e;
        }
        self.seen.insert(x.id.clone(), at);
        if e >= 1.0 {                                    // YouTube's next ones after it will be asked for
            self.seeds.retain(|s| *s != x.id);
            self.seeds.insert(0, x.id.clone());
            self.seeds.truncate(5);
        }
        e
    }

    fn trim(&mut self) {
        if self.seen.len() > 3000 {
            let mut by_age: Vec<_> = self.seen.drain().collect();
            by_age.sort_by_key(|x| -x.1);
            by_age.truncate(3000);
            self.seen.extend(by_age);
        }
        strongest(&mut self.ch, CHANNELS);
        strongest(&mut self.kw, WORDS);
        let ch = &self.ch;
        self.names.retain(|k, _| ch.contains_key(k));
    }

    /// When a viewing counts as watched. A page's clock can be some minutes off: one told as it happens counts from now
    /// when its time is in the future or just before the line it has to be after.
    fn when(&self, x: &Viewing, at: i64, one: bool) -> i64 {
        let since = self.reset_at.max(if x.long { self.home_at } else { 0 });
        let near = |by: i64| since > 0 && since - by <= x.at && x.at < since;
        if one { if x.at > at || near(BEHIND) { at } else { x.at } } else if near(BEHIND_LATER) { since } else { x.at }
    }

    fn learned(&self) -> Value {
        let liked = |t: &Scores| t.values().filter(|s| **s > 0.0).count();
        json!({ "channels": liked(&self.ch), "keywords": liked(&self.kw) })
    }

    fn said(&self) -> Value { json!({ "learn": self.learn, "home": self.home, "learned": self.learned() }) }
}

/// How often what is liked was in the first Home of a day without being watched since. Forgotten with the program.
#[derive(Clone, Debug, Default)]
struct Tired { day: i64, ch: HashMap<String, i32>, kw: HashMap<String, i32> }

#[derive(Default)]
struct Mind { profile: Profile, tired: Tired }

type Pool = Arc<Vec<Value>>;

/// Where videos may come from: what it is remembered by and for how long, and how to ask. None: it couldn't be.
struct Job { key: String, good: Duration, get: BoxFuture<'static, Option<Vec<Value>>> }

pub struct Taste {
    file: PathBuf,
    library: Arc<Library>,
    feed: Arc<Feed>,
    youtube: Arc<YouTube>,
    mind: Mutex<Mind>,
    pools: Mutex<HashMap<String, (Instant, Pool)>>,
}

type Said = (u16, Value);

fn no(status: u16, says: &str) -> Said { (status, json!({ "error": says })) }

impl Taste {
    pub fn new(folder: &Path, library: Arc<Library>, feed: Arc<Feed>, youtube: Arc<YouTube>) -> Arc<Self> {
        let file = folder.join("shorts.json");
        let mind = Mind { profile: Profile::read(&read(&file)), tired: Tired::default() };
        Arc::new(Self { file, library, feed, youtube, mind: Mutex::new(mind), pools: Mutex::default() })
    }

    fn mind(&self) -> MutexGuard<'_, Mind> { self.mind.lock().unwrap_or_else(PoisonError::into_inner) }

    fn pools(&self) -> MutexGuard<'_, HashMap<String, (Instant, Pool)>> { self.pools.lock().unwrap_or_else(PoisonError::into_inner) }

    fn save(&self, p: &Profile) { if let Err(e) = write(&self.file, p.write().to_string().as_bytes()) { log!("[taste] not saved: {e}"); } }

    /// The two switches, as the library's answer has them.
    pub fn switches(&self) -> Value { let m = self.mind(); json!({ "learn": m.profile.learn, "home": m.profile.home }) }

    /// All of it, for a backup.
    pub fn all(&self) -> Value {
        let mut v = self.mind().profile.write();
        if let Some(o) = v.as_object_mut() { o.shift_remove("ev"); }
        v
    }

    /// GET /api/p/yt/rec
    pub fn said(&self) -> Said { (200, self.mind().profile.said()) }

    /// POST …/rec: {"learn", "home"}, either or both.
    pub fn switch(&self, b: &Value) -> Said {
        if !b.is_object() { return no(400, "bad body"); }
        if ["learn", "home"].iter().any(|k| b.get(*k).is_some_and(|v| !v.is_boolean())) { return no(400, "bad value"); }
        let mut m = self.mind();
        let (learn, home) = (b["learn"].as_bool().unwrap_or(m.profile.learn), b["home"].as_bool().unwrap_or(m.profile.home));
        if (learn, home) != (m.profile.learn, m.profile.home) {
            if home && !m.profile.home { m.profile.home_at = now(); }
            (m.profile.learn, m.profile.home) = (learn, home);
            m.tired = Tired::default();
            self.save(&m.profile);
        }
        (200, m.profile.said())
    }

    /// Starts anew; the switches stay.
    pub fn reset(&self) -> Said {
        let mut m = self.mind();
        let at = now();
        m.profile = Profile { learn: m.profile.learn, home: m.profile.home, home_at: m.profile.home_at, reset_at: at, decayed: at, ..Profile::default() };
        m.tired = Tired::default();
        self.save(&m.profile);
        (200, json!({ "ok": true }))
    }

    /// What a viewing says: one, or {"events": […]}, what a page couldn't tell before.
    pub fn signal(&self, b: &Value) -> Said {
        if !b.is_object() { return no(400, "bad body"); }
        let one = b.get("events").is_none();
        let events: &[Value] = if one { std::slice::from_ref(b) } else { match b["events"].as_array() { Some(e) if e.len() <= 50 => e.as_slice(), _ => return no(400, "bad events") } };
        let at = now();
        let read: Vec<_> = events.iter().map(|e| Viewing::read(e, at)).collect();
        if one && let Some(Err(e)) = read.first() { return no(400, e); }
        let (mut applied, mut dup, mut skipped) = (0, 0, 0);
        let mut score = None;
        let mut m = self.mind();
        let Mind { profile: p, tired } = &mut *m;
        if !p.learn { return (200, json!({ "ok": true, "off": true })); }
        p.fade(at);
        for x in read {
            let Ok(mut x) = x else { skipped += 1; continue };
            x.at = p.when(&x, at, one);
            if one && !x.long { score = Some(x.says()); }
            // (a Short opened as a video says nothing about long ones)
            let not = x.at < at - 30 * DAY || x.at < p.reset_at || (x.long && (!p.home || x.at < p.home_at || (1..=SHORT).contains(&x.len)));
            if not { skipped += 1; continue; }
            if !x.ev.is_empty() && p.ev.contains(&x.ev) { dup += 1; continue; }
            if p.learn(&x, at) > 0.0 && x.long { tired.rested(&x); }
            applied += 1;
            if !x.ev.is_empty() { p.ev.push(x.ev); }
        }
        if applied > 0 {
            let old = p.ev.len().saturating_sub(200);
            p.ev.drain(..old);
            p.trim();
            self.save(p);
        }
        let mut out = json!({ "ok": true, "applied": applied, "dup": dup, "skipped": skipped });
        if let Some(s) = score { out["score"] = s.into(); }
        (200, out)
    }

    /// The Shorts player's own address for the same.
    pub fn short(&self, b: &Value) -> Said {
        let mut x = json!({ "kind": "short" });
        for k in ["id", "authorId", "author", "title", "keywords", "genre", "watched", "len", "liked", "disliked"] { x[k] = b[k].clone(); }
        let (status, r) = self.signal(&x);
        if status != 200 || yes(&r["off"]) { (status, r) } else { (200, json!({ "ok": true, "score": r["score"] })) }
    }

    /// What an app learned by itself before it was joined to this one: only what isn't here yet comes in, at half its score.
    pub fn merge(&self, b: &Value) -> Said {
        if !b.is_object() { return no(400, "bad body"); }
        let table = |k: &str, most: usize, key: fn(&str) -> bool, value: fn(&Value) -> bool| match &b[k] {
            Value::Null => true,
            Value::Object(o) => o.len() <= most && o.iter().all(|(k, v)| key(k) && value(v)),
            _ => false,
        };
        let number = |v: &Value| v.as_f64().is_some_and(|n| n.abs() < 1e12);
        for (k, good) in [
            ("ch", table("ch", CHANNELS, is_channel, number)), ("kw", table("kw", WORDS, |k| (1..=60).contains(&k.chars().count()), number)),
            ("names", table("names", CHANNELS, is_channel, Value::is_string)),
        ] { if !good { return no(400, &format!("bad {k}")); } }
        let mut m = self.mind();
        let p = &mut m.profile;
        if !(p.learn && p.home) { return no(409, "off"); }
        let join = |t: &mut Scores, new: Scores, most: usize| {
            let (sent, had): (HashSet<String>, HashSet<String>) = (new.keys().cloned().collect(), t.keys().cloned().collect());
            for (k, s) in new { t.entry(k).or_insert(cap(s * 0.5)); }
            if t.len() > most {
                // the weakest go, but not one that was sent and is here: cut now, it would come back with the other score
                let mut all: Vec<_> = t.drain().collect();
                all.sort_by(|a, b| { let stays = |k: &String| sent.contains(k) && had.contains(k); stays(&b.0).cmp(&stays(&a.0)).then(b.1.abs().total_cmp(&a.1.abs())) });
                all.truncate(most);
                t.extend(all);
            }
            t.keys().filter(|k| !had.contains(*k)).count()
        };
        let (channels, keywords) = (join(&mut p.ch, scores(&b["ch"]), CHANNELS), join(&mut p.kw, scores(&b["kw"]), WORDS));
        for (k, n) in b["names"].as_object().into_iter().flatten() {
            if p.ch.contains_key(k) { p.names.entry(k.clone()).or_insert_with(|| text(n, 100)); }
        }
        p.trim();
        self.save(p);
        (200, json!({ "ok": true, "added": { "channels": channels, "keywords": keywords } }))
    }

    /// From a backup: only into a profile that has learned no channel yet; its switches stay.
    pub fn restore(&self, s: &Value) {
        let mut new = Profile::read(s);
        new.ch.retain(|k, s| { *s = cap(*s); is_channel(k) });
        new.kw.retain(|k, s| { *s = cap(*s); (1..=60).contains(&k.chars().count()) });
        new.seen.retain(|k, _| is_video(k));
        new.seeds.retain(|k| is_video(k));
        new.seeds.truncate(5);
        if new.ch.is_empty() && new.kw.is_empty() && new.seen.is_empty() { return; }
        new.trim();
        let mut m = self.mind();
        let old = &m.profile;
        if !old.ch.is_empty() { return; }
        (new.learn, new.home, new.home_at, new.reset_at) = (old.learn, old.home, old.home_at, old.reset_at);
        new.ev.clone_from(&old.ev);
        self.save(&new);
        m.profile = new;
    }

    /// Asks where videos may come from, all at once. One that takes longer than `wait` is there the next time; until then
    /// what it said before does.
    async fn gather(self: &Arc<Self>, jobs: Vec<Job>, wait: Duration) -> Vec<Pool> {
        let (mut out, mut going) = (Vec::new(), Vec::new());
        for Job { key, good, get } in jobs {
            let had = self.pools().get(&key).cloned();
            if let Some((at, items)) = &had && at.elapsed() < good { out.push(items.clone()); continue; }
            let me = self.clone();
            going.push((had.map(|h| h.1), tokio::spawn(async move {
                let got = get.await;
                let mut all = me.pools();
                let items = got.map(Arc::new).or_else(|| all.get(&key).map(|h| h.1.clone())).unwrap_or_default();
                all.insert(key, (Instant::now(), items.clone()));
                while all.len() > 200 {
                    let Some(k) = all.iter().min_by_key(|(_, p)| p.0).map(|(k, _)| k.clone()) else { break };
                    all.remove(&k);
                }
                items
            })));
        }
        let until = tokio::time::Instant::now() + wait;
        for (old, job) in going {
            match tokio::time::timeout_at(until, job).await { Ok(Ok(items)) => out.push(items), _ => out.extend(old) }
        }
        out
    }
}

/// What a list's video is shown with, whichever list it is from ("videoId" or "id", "lengthSeconds" or "len", …).
fn id_of(v: &Value) -> &str { let id = str(&v["videoId"]); if id.is_empty() { str(&v["id"]) } else { id } }

fn length_of(v: &Value) -> i64 { if yes(&v["lengthSeconds"]) { whole(&v["lengthSeconds"]) } else { whole(&v["len"]) } }

fn views_of(v: &Value) -> &Value { v.get("viewCount").unwrap_or(&v["views"]) }

fn tags_of(v: &Value) -> impl Iterator<Item = &str> { list(&v["tags"]).iter().filter_map(Value::as_str) }

/// Whom a video counts as from; YouTube's next Shorts come without their channel, so each is its own.
fn owner(v: &Value) -> &str { let c = str(&v["authorId"]); if c.is_empty() { str(&v["id"]) } else { c } }

fn because(v: &Value, why: &str) -> Value { let mut v = v.clone(); v["why"] = why.into(); v }

#[cfg(test)]
mod tests {
    use super::*;

    const C: &str = "UCabcdefghijklmnopqrstuv";

    fn viewing(long: bool, watched: f64, len: i64) -> Viewing { Viewing { long, watched, len, channel: C.into(), id: "aaaaaaaaaaa".into(), title: "Castle building #cats".into(), ..Viewing::default() } }

    #[test]
    fn what_a_viewing_says() {
        for (long, watched, len, says) in [
            (false, 1.0, 30, -1.0), (false, 15.0, 30, 0.3), (false, 30.0, 30, 1.0), (false, 90.0, 30, 2.0), (false, 900.0, 30, 2.5),
            (true, 1.0, 600, -0.8), (true, 200.0, 600, 0.2), (true, 600.0, 600, 1.0), (true, 130.0, 0, 0.6),
        ] { assert!((viewing(long, watched, len).says() - says).abs() < 1e-9, "{long} {watched} {len}"); }
        assert!((Viewing { liked: true, ..viewing(true, 600.0, 600) }.says() - 3.0).abs() < 1e-9);
    }

    #[test]
    fn learning_and_forgetting() {
        let mut p = Profile { decayed: 0, ..Profile::default() };
        p.learn(&viewing(false, 30.0, 30), 5);
        assert_eq!((p.ch[C], p.kw["cats"], p.seeds.len(), p.seen["aaaaaaaaaaa"]), (1.0, 0.5, 1, 5));
        p.learn(&viewing(true, 600.0, 600), 5);
        assert!((p.kw["castle"] - 0.2).abs() < 1e-9 && (p.ch[C] - 2.0).abs() < 1e-9);
        for _ in 0..20 { p.learn(&viewing(true, 600.0, 600), 5); }
        assert_eq!(p.ch[C], MOST);
        p.fade(1000 * DAY);
        assert!(p.ch.is_empty() && p.kw.is_empty());
    }

    #[test]
    fn a_clock_that_is_off() {
        let p = Profile { reset_at: 10_000, home_at: 20_000, ..Profile::default() };
        let at = |long: bool, at: i64, one: bool| p.when(&Viewing { long, at, ..Viewing::default() }, 30_000, one);
        assert_eq!((at(false, 9_500, true), at(false, 9_300, true), at(false, 31_000, true)), (30_000, 9_300, 30_000));
        assert_eq!((at(true, 19_900, false), at(true, 19_500, false)), (20_000, 19_500));
    }

    #[test]
    fn a_profile_is_kept_as_it_is() {
        let mut p = Profile::read(&json!({ "ch": { C: 2.5, "x": "no" }, "names": { C: "N" }, "seen": { "aaaaaaaaaaa": 7 }, "home": true, "decayed": 5 }));
        assert_eq!((p.ch.len(), p.learn, p.home, p.decayed), (1, true, true, 5));
        p.trim();
        assert_eq!(Profile::read(&p.write()).write(), p.write());
    }

    #[test]
    fn dice() {
        let mut d = Dice(1);
        let all: Vec<f64> = (0..2000).map(|_| d.about(0.15)).collect();
        let mean = all.iter().sum::<f64>() / 2000.0;
        assert!(mean.abs() < 0.02 && all.iter().all(|x| x.is_finite() && x.abs() < 1.5));
        let mut l: Vec<u32> = (0..50).collect();
        d.shuffle(&mut l);
        assert_ne!(l, (0..50).collect::<Vec<_>>());
        l.sort_unstable();
        assert_eq!(l, (0..50).collect::<Vec<_>>());
    }
}
