//! Lyrics from LRCLIB, which is free and open: at most three searches a song, and only once they are opened.
use std::collections::HashMap;
use std::sync::LazyLock;
use std::time::Duration;

use regex::Regex;
use serde_json::{Value, json};

use super::titles::{clean, flat, searches};
use crate::youtube::tree::{list, str};

const WHO: &str = "TubeHaus (https://github.com/biolend83/tubehaus)";

/// The words and when each line begins, in thousandths of a second.
type Lines = Vec<(i64, String)>;

/// "[01:02.34] words"; a line may have several times.
fn timed(text: &str) -> Lines {
    static AT: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"\[(\d+):(\d+(?:\.\d+)?)\]").expect("a pattern"));
    let mut out = Lines::new();
    for line in text.lines() {
        let Some(last) = AT.find_iter(line).last() else { continue };
        let words = line[last.end()..].trim();
        for m in AT.captures_iter(line) {
            let (min, sec) = (m[1].parse::<i64>().unwrap_or(0), m[2].parse::<f64>().unwrap_or(0.0));
            out.push((min * 60_000 + (sec * 1000.0) as i64, words.to_owned()));
        }
    }
    out.sort_by_key(|l| l.0);
    out
}

/// The same timed words, uploaded once or more, for a recording of some length each time.
struct Copies { lines: Lines, lens: Vec<i64>, named: bool }

impl Copies {
    /// Copies are uploaded under a music video's length or any other: the words belong to the length most of them give.
    fn len(&self) -> i64 {
        let mut l = self.lens.clone();
        l.sort_unstable();
        let mid = l[l.len() / 2];
        l.iter().copied().max_by_key(|d| (l.iter().filter(|x| *x == d).count(), -(d - mid).abs())).unwrap_or(mid)
    }
}

fn long(v: &Value) -> Option<f64> { v["duration"].as_f64() }

/// The best of what a search found, for a recording `len` seconds long (0: not known).
fn choose(found: &[Value], words: &str, len: i64) -> Option<Value> {
    let words = words.to_lowercase();
    let found: Vec<&Value> = found.iter().filter(|x| x.is_object() && x["instrumental"] != true).collect();
    let named = |x: &Value| { let n = clean(str(&x["trackName"])).to_lowercase(); n.chars().count() >= 3 && words.contains(&n) };
    let mut places: HashMap<String, usize> = HashMap::new();
    let mut all: Vec<Copies> = Vec::new();
    for x in &found {
        let (lines, Some(d)) = (timed(str(&x["syncedLyrics"])), long(x)) else { continue };
        if lines.iter().all(|l| l.1.is_empty()) { continue; }
        let key: String = lines.iter().take(10).map(|l| format!("{} {}\n", l.0 / 100, flat(&l.1))).collect();
        let i = *places.entry(key).or_insert_with(|| { all.push(Copies { lines, lens: Vec::new(), named: false }); all.len() - 1 });
        all[i].lens.push(d.round() as i64);
        all[i].named |= named(x);
    }
    let best = |good: &dyn Fn(&Copies) -> bool| all.iter().filter(|c| good(c)).rev().max_by_key(|c| (c.lens.len(), c.named));
    let pick = if len == 0 { best(&|_| true) } else {
        // timed for this very recording; then words whose copies only say so; then a video up to a minute and a half longer
        // than the song, whose times the page can move
        best(&|c| (c.len() - len).abs() <= 2).or_else(|| best(&|c| c.lens.iter().any(|d| (d - len).abs() <= 5))).or_else(|| best(&|c| c.named && (1..=90).contains(&(len - c.len()))))
    };
    if let Some(c) = pick { return Some(json!({ "synced": true, "lines": c.lines, "len": c.len() })); }
    let near = |x: &Value| len > 0 && long(x).is_some_and(|d| (d - len as f64).abs() <= 5.0);
    let x = found.iter().find(|x| !str(&x["plainLyrics"]).trim().is_empty() && (named(x) || near(x)))?;
    let lines: Vec<(i64, &str)> = str(&x["plainLyrics"]).lines().map(|l| (0, l.trim())).collect();
    Some(json!({ "synced": false, "lines": lines }))
}

/// {synced, lines, len}. `len` is the length of the recording the times are for. None: LRCLIB didn't answer.
pub async fn find(http: &reqwest::Client, title: &str, artist: &str, len: i64) -> Option<Value> {
    for words in searches(title, artist).into_iter().take(3) {
        let q: String = url::form_urlencoded::byte_serialize(words.as_bytes()).collect();
        let r = http.get(format!("https://lrclib.net/api/search?q={q}")).header("User-Agent", WHO).timeout(Duration::from_secs(12)).send().await.ok()?;
        if !r.status().is_success() { return None; }
        let found: Value = serde_json::from_slice(&r.bytes().await.ok()?).ok()?;
        if let Some(l) = choose(list(&found), &words, len) { return Some(l); }
    }
    Some(json!({ "synced": false, "lines": [] }))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn copy(name: &str, len: i64, synced: &str, plain: &str) -> Value { json!({ "trackName": name, "duration": len, "syncedLyrics": synced, "plainLyrics": plain }) }

    #[test]
    fn times() {
        assert_eq!(timed("[ar:x]\n[00:10.50] two\n[00:01.00][01:00.00] one"), [(1000, "one".to_owned()), (10_500, "two".to_owned()), (60_000, "one".to_owned())]);
    }

    #[test]
    fn the_words_for_this_recording() {
        let (a, b) = ("[00:01.00] hello", "[00:09.00] hello");
        let found = [copy("Palette", 218, a, ""), copy("Palette", 218, a, ""), copy("Palette", 240, a, ""), copy("Palette", 240, b, "")];
        assert_eq!(choose(&found, "Palette IU", 218).unwrap()["len"], 218);
        assert_eq!(choose(&found, "Palette IU", 240).unwrap()["lines"], json!([[9000, "hello"]]));
        assert_eq!(choose(&found, "Palette IU", 270).unwrap()["synced"], true);
        assert!(choose(&found, "Palette IU", 600).is_none() && choose(&found, "Other", 300).is_none());
    }

    #[test]
    fn words_without_times() {
        let l = choose(&[copy("Palette", 100, "", "a\n b ")], "Palette IU", 500).unwrap();
        assert_eq!(l, json!({ "synced": false, "lines": [[0, "a"], [0, "b"]] }));
    }
}
