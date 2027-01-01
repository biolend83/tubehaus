//! A song's words: YouTube Music's own first, asked for by the video's id, so they can't be another song's; then LRCLIB,
//! which is free and open (at most three searches a song). Only once they are opened.
use std::collections::HashMap;
use std::sync::LazyLock;
use std::time::Duration;

use regex::Regex;
use serde_json::{Value, json};

use super::titles::{clean, flat, searches};
use crate::youtube::YouTube;
use crate::youtube::tree::{all, first, list, num, str};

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

/// More than a mark for "no singing here".
fn sung(t: &str) -> bool { t.chars().any(|c| c != '♪' && !c.is_whitespace()) }

/// The lines and their times in what YouTube Music's app is sent. A "♪" stays: it says where a pause begins.
fn app_lines(d: &Value) -> Option<Value> {
    let lines: Lines = list(first(d, "timedLyricsData")).iter().filter_map(|l| Some((num(&l["cueRange"]["startTimeMilliseconds"])?, str(&l["lyricLine"]).trim().to_owned()))).collect();
    (lines.iter().filter(|l| sung(&l.1)).count() >= 2).then(|| json!({ "synced": true, "lines": lines, "youtube": true }))
}

/// The same words without times, as the web page is sent them.
fn page_lines(d: &Value) -> Option<Value> {
    let text: String = list(&first(d, "musicDescriptionShelfRenderer")["description"]["runs"]).iter().map(|r| str(&r["text"])).collect();
    if text.trim().is_empty() { return None; }
    let lines: Vec<(i64, &str)> = text.lines().map(|l| (0, l.trim())).collect();
    Some(json!({ "synced": false, "lines": lines, "youtube": true }))
}

/// YouTube Music's own words for `video`. None: it has none, or isn't there in this country.
async fn own(youtube: &YouTube, video: &str, hl: &str, gl: &str) -> Option<Value> {
    let next = youtube.music("next", json!({ "videoId": video }), hl, gl).await?;
    let tab = all(&next, "browseEndpoint").into_iter().find(|b| str(&b["browseId"]).starts_with("MPLY"))?;
    let body = json!({ "browseId": tab["browseId"], "params": tab["params"] });
    if let Some(l) = youtube.music_app("browse", body.clone(), hl, gl).await.as_ref().and_then(app_lines) { return Some(l); }
    page_lines(&youtube.music("browse", body, hl, gl).await?)
}

/// {synced, lines, len, youtube}: timed words from either place, else plain ones. None: nobody answered.
pub async fn find(youtube: &YouTube, http: &reqwest::Client, video: &str, title: &str, artist: &str, len: i64, hl: &str, gl: &str) -> Option<Value> {
    let ours = own(youtube, video, hl, gl).await;
    if ours.as_ref().is_some_and(|l| l["synced"] == true) { return ours; }
    let theirs = lrclib(http, title, artist, len).await;
    if theirs.as_ref().is_some_and(|l| l["synced"] == true) || ours.is_none() { return theirs; }
    ours
}

/// {synced, lines, len}. `len` is the length of the recording the times are for. None: LRCLIB didn't answer.
async fn lrclib(http: &reqwest::Client, title: &str, artist: &str, len: i64) -> Option<Value> {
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
    fn youtube_musics_own() {
        let l = |ms: &str, t: &str| json!({ "lyricLine": t, "cueRange": { "startTimeMilliseconds": ms } });
        let d = |all: Value| json!({ "a": [{ "timedLyricsModel": { "lyricsData": { "timedLyricsData": all } } }] });
        assert_eq!(app_lines(&d(json!([l("0", "♪"), l("1200", " one "), l("3400", "two")]))).unwrap()["lines"], json!([[0, "♪"], [1200, "one"], [3400, "two"]]));
        assert!(app_lines(&d(json!([l("0", "♪"), l("1200", "one")]))).is_none());
        let p = json!({ "x": { "musicDescriptionShelfRenderer": { "description": { "runs": [{ "text": "a\r\nb" }] } } } });
        assert_eq!(page_lines(&p).unwrap()["lines"], json!([[0, "a"], [0, "b"]]));
        assert!(page_lines(&json!({})).is_none());
    }

    #[test]
    fn words_without_times() {
        let l = choose(&[copy("Palette", 100, "", "a\n b ")], "Palette IU", 500).unwrap();
        assert_eq!(l, json!({ "synced": false, "lines": [[0, "a"], [0, "b"]] }));
    }
}
