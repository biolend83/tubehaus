//! Songs kept on this computer, many at once: a whole album or playlist goes into a line here, and the engine gets a few of
//! them at a time. The line is written down, so it goes on after a restart.
use std::collections::{HashMap, HashSet, VecDeque};
use std::sync::{Mutex, MutexGuard, PoisonError};
use std::time::Duration;

use serde_json::{json, Value};

use crate::models::Song;
use crate::{engine, keep};

const AT_ONCE: usize = 3;

#[derive(Default)]
struct Line { wait: VecDeque<Song>, going: HashMap<String, String>, runs: bool, got: usize, lost: usize }

static LINE: Mutex<Option<Line>> = Mutex::new(None);

fn held() -> MutexGuard<'static, Option<Line>> { LINE.lock().unwrap_or_else(PoisonError::into_inner) }

/// Those on their way.
pub fn going() -> HashSet<String> {
    held().as_ref().map(|l| l.wait.iter().map(|s| s.id.clone()).chain(l.going.keys().cloned()).collect()).unwrap_or_default()
}

fn write_down() {
    let all: Vec<Value> = held().as_ref().map(|l| l.wait.iter().map(Song::meta).collect()).unwrap_or_default();
    let at = keep::beside("saving.json");
    if all.is_empty() { let _ = std::fs::remove_file(at); } else if let Err(e) = keep::write(&at, json!(all).to_string().as_bytes()) { crate::bridge::note(&format!("saving.json: {e}")); }
}

pub fn add(songs: Vec<Song>) {
    let begin = {
        let mut h = held();
        let l = h.get_or_insert_with(Line::default);
        for s in songs { if !l.going.contains_key(&s.id) && !l.wait.iter().any(|w| w.id == s.id) { l.wait.push_back(s); } }
        !std::mem::replace(&mut l.runs, true)
    };
    write_down();
    if begin { std::thread::spawn(work); }
}

/// Not these after all; one that was begun is stopped by who asks for it ("saveSong", on: false).
pub fn drop_these(ids: &HashSet<String>) {
    if let Some(l) = held().as_mut() { l.wait.retain(|s| !ids.contains(&s.id)); l.going.retain(|k, _| !ids.contains(k)); }
    write_down();
}

pub fn go_on() {
    let Some(v) = std::fs::read(keep::beside("saving.json")).ok().and_then(|b| serde_json::from_slice::<Value>(&b).ok()) else { return };
    let songs = crate::music::metas_songs(&v);
    if !songs.is_empty() { add(songs); }
}

/// The window is told: another is here, or how it ended.
fn tell(end: Option<(usize, usize, String)>) { let _ = slint::invoke_from_event_loop(move || crate::with(move |u| u.songs_kept(end))); }

fn work() {
    loop {
        // as many as may be asked for at once
        loop {
            let next = { let mut h = held(); let Some(l) = h.as_mut() else { return }; if l.going.len() >= AT_ONCE { None } else { l.wait.pop_front().inspect(|s| { l.going.insert(s.id.clone(), String::new()); }) } };
            let Some(s) = next else { break };
            match engine::call_raw("saveSong", json!({ "song": s, "on": true, "kbps": 0 })) {
                // (taken out of the line meanwhile: then it isn't there any more)
                Ok(v) => if let Some(j) = held().as_mut().and_then(|l| l.going.get_mut(&s.id)) { *j = v["job"].as_str().unwrap_or("").to_owned(); },
                Err(e) => {
                    // no room for any more: none of the others will fit either
                    let full = e.text.contains("fill the space");
                    let end = { let mut h = held(); let Some(l) = h.as_mut() else { return }; l.going.remove(&s.id); l.lost += 1; if full { l.lost += l.wait.len(); l.wait.clear(); } full };
                    if end { write_down(); return finish(e.text); }
                    if e.kind == "NETWORK" { std::thread::sleep(Duration::from_secs(5)); }
                }
            }
        }
        write_down();
        std::thread::sleep(Duration::from_millis(1500));
        let all = engine::get_from(&engine::here(), "/api/p/yt/dl/all", Duration::from_secs(10)).unwrap_or(Value::Null);
        let Some(items) = all["items"].as_array() else { continue };
        let status: HashMap<&str, &str> = items.iter().filter_map(|j| Some((j["job"].as_str()?, j["status"].as_str()?))).collect();
        let (mut came, mut empty) = (false, false);
        if let Some(l) = held().as_mut() {
            let over: Vec<(String, bool)> = l.going.iter().filter_map(|(id, job)| match status.get(job.as_str()).copied() {
                Some("done") => Some((id.clone(), true)),
                Some("error" | "paused") => Some((id.clone(), false)),
                // (one that is done may have been cleared from the engine's own list)
                None => Some((id.clone(), true)),
                _ => None,
            }).collect();
            for (id, ok) in over { l.going.remove(&id); if ok { l.got += 1; came = true; } else { l.lost += 1; } }
            empty = l.going.is_empty() && l.wait.is_empty();
        }
        if empty { return finish(String::new()); }
        if came { engine::changed(); tell(None); }
    }
}

fn finish(why: String) {
    let (mut got, mut lost, mut more) = (0, 0, false);
    if let Some(l) = held().as_mut() {
        // (another was put in just now)
        more = !l.wait.is_empty();
        if !more { (got, lost, l.runs) = (std::mem::take(&mut l.got), std::mem::take(&mut l.lost), false); }
    }
    if more { return work(); }
    engine::changed();
    tell(Some((got, lost, why)));
}
