//! Answers kept for a while: going back to a page, opening a video seen a moment ago, a prefetched call.
//! A call the same as one still on its way waits for it instead of asking YouTube twice.
//! The key is the call, its arguments and the language and region; failures are never kept.

use std::collections::HashMap;
use std::sync::{Arc, Condvar, Mutex};
use std::time::{Duration, Instant};

use serde_json::Value;

use crate::{host, Failure};

/// how long each kind of answer stays good; None: never kept (writes, the app's own calls)
pub fn ttl(method: &str) -> Option<Duration> {
    let s = match method {
        "suggestions" => 600,
        "search" | "searchMore" | "details" | "relatedMore" | "comments" | "channel" | "channelSearch" | "shelvesMore"
        | "postsMore" | "browseMore" | "playlist" | "feed" | "shortsAfter" | "songsFor" | "musicSearch" | "musicRadio" | "musicMix" => 600,
        // the stream's addresses last about 6 hours; a fresh one is asked for ("fresh": true) when one fails
        "stream" => 1200,
        "channelAbout" | "album" | "artist" | "sponsor" | "dearrow" | "dislikes" | "musicVideoOf" | "resolve" => 1800,
        "lyrics" | "captionText" => 3600,
        _ => return None,
    };
    Some(Duration::from_secs(s))
}

type Answer = Result<Value, Failure>;

struct Slot {
    done: Mutex<Option<(Instant, Answer)>>,
    ready: Condvar,
}

static SLOTS: Mutex<Option<HashMap<String, Arc<Slot>>>> = Mutex::new(None);
const MOST: usize = 400;

fn key(method: &str, a: &Value) -> String {
    let mut a = a.clone();
    if let Some(o) = a.as_object_mut() { o.remove("fresh"); }
    format!("{} {} {} {}", host::hl(), host::gl(), method, a)
}

pub fn get_or(method: &str, a: &Value, ttl: Duration, f: impl FnOnce() -> Answer) -> Answer {
    let k = key(method, a);
    let (slot, mine) = {
        let mut g = SLOTS.lock().unwrap();
        let m = g.get_or_insert_with(HashMap::new);
        let fresh = |s: &Arc<Slot>| match &*s.done.lock().unwrap() {
            None => true, // on its way
            Some((at, r)) => r.is_ok() && at.elapsed() < ttl,
        };
        match m.get(&k) {
            Some(s) if fresh(s) => (s.clone(), false),
            _ => {
                if m.len() >= MOST { tidy(m); }
                let s = Arc::new(Slot { done: Mutex::new(None), ready: Condvar::new() });
                m.insert(k.clone(), s.clone());
                (s, true)
            }
        }
    };
    if mine {
        let r = f();
        *slot.done.lock().unwrap() = Some((Instant::now(), r.clone()));
        slot.ready.notify_all();
        if r.is_err() { forget(&k, &slot); }
        return r;
    }
    let mut d = slot.done.lock().unwrap();
    while d.is_none() { d = slot.ready.wait(d).unwrap(); }
    d.as_ref().unwrap().1.clone()
}

/// an answer the app asked for fresh replaces the kept one
pub fn put(method: &str, a: &Value, _ttl: Duration, r: &Answer) {
    if r.is_err() { return; }
    let s = Arc::new(Slot { done: Mutex::new(Some((Instant::now(), r.clone()))), ready: Condvar::new() });
    let mut g = SLOTS.lock().unwrap();
    g.get_or_insert_with(HashMap::new).insert(key(method, a), s);
}

pub fn clear() { *SLOTS.lock().unwrap() = None; }

fn forget(k: &str, slot: &Arc<Slot>) {
    let mut g = SLOTS.lock().unwrap();
    if let Some(m) = g.as_mut() {
        if m.get(k).map_or(false, |s| Arc::ptr_eq(s, slot)) { m.remove(k); }
    }
}

/// the oldest half goes (answers on their way stay)
fn tidy(m: &mut HashMap<String, Arc<Slot>>) {
    let mut ages: Vec<(String, Instant)> = m.iter()
        .filter_map(|(k, s)| s.done.lock().unwrap().as_ref().map(|(at, _)| (k.clone(), *at)))
        .collect();
    ages.sort_by_key(|x| x.1);
    for (k, _) in ages.into_iter().take(MOST / 2) { m.remove(&k); }
}
