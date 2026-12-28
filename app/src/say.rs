//! Titles and captions in the viewer's language: Google's translator, the one its Chrome extension asks, which needs no
//! key. A title is asked about once; a video's captions are kept as a file.
use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::{Arc, LazyLock, Mutex, MutexGuard, PoisonError};
use std::time::{Duration, Instant};

use bytes::Bytes;
use futures_util::StreamExt;
use futures_util::stream::FuturesUnordered;
use regex::Regex;
use serde_json::{Map, Value, json};
use tokio::sync::watch;

use crate::library::{read, write};
use crate::log::log;
use crate::youtube::YouTube;
use crate::youtube::tree::{is_video, list, str};

const ASK: &str = "https://clients5.google.com/translate_a/t?client=dict-chrome-ex";
const BROWSER: &str = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/160.0.0.0 Safari/537.36";
/// Lines in one question, and how long its address may be.
const LINES: usize = 20;
const LONG: usize = 6000;
/// Questions at once, for captions.
const AT_ONCE: usize = 6;
/// Captions translated of one video; what comes after them stays as it was.
const CUES: usize = 1200;
/// Titles in one question of the page's, and kept for each language (the oldest go first).
const TITLES: usize = 60;
const KEPT: usize = 5000;

/// A language's code, short enough to be one: it goes into an address, and into a file's name.
fn is_language(s: &str) -> bool {
    static ONE: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"^[a-z]{2,3}(-[A-Za-z]{2,4})?$").expect("a pattern"));
    ONE.is_match(s)
}

fn quoted(s: &str) -> String { url::form_urlencoded::byte_serialize(s.as_bytes()).collect() }

/// The same language, whatever the country or script after it.
fn same(a: &str, b: &str) -> bool { a.split('-').next().unwrap_or("").eq_ignore_ascii_case(b.split('-').next().unwrap_or("")) }

/// The lines, a question at a time.
fn questions(lines: &[String]) -> Vec<&[String]> {
    let (mut out, mut from, mut long) = (Vec::new(), 0, ASK.len() + 40);
    for (i, l) in lines.iter().enumerate() {
        let n = 3 + quoted(l).len();
        if i > from && (i - from == LINES || long + n > LONG) {
            out.push(&lines[from..i]);
            (from, long) = (i, ASK.len() + 40);
        }
        long += n;
    }
    if from < lines.len() { out.push(&lines[from..]); }
    out
}

/// What came back for each line: its translation, and the language it was in ("" when that isn't said).
fn answers(v: &Value, of: usize) -> Option<Vec<(String, String)>> {
    let l = v.as_array().filter(|l| l.len() == of)?;
    Some(l.iter().map(|x| match x { Value::Array(a) => (a.first().map_or("", str).to_owned(), a.get(1).map_or("", str).to_owned()), x => (str(x).to_owned(), String::new()) }).collect())
}

async fn ask(http: &reqwest::Client, lines: &[String], from: &str, to: &str) -> Result<Vec<(String, String)>, String> {
    let mut at = format!("{ASK}&sl={}&tl={}", quoted(from), quoted(to));
    for l in lines { at += "&q="; at += &quoted(l); }
    let r = http.get(at).header("User-Agent", BROWSER).timeout(Duration::from_secs(30)).send().await.map_err(|e| e.without_url().to_string())?;
    if !r.status().is_success() { return Err(format!("answered {}", r.status().as_u16())); }
    let b = r.bytes().await.map_err(|e| e.without_url().to_string())?;
    answers(&serde_json::from_slice(&b).unwrap_or_default(), lines.len()).ok_or_else(|| "an answer of another length".into())
}

// ------------------------------------------------------------------ captions

/// A caption file's times, and what is said in each.
fn cues(vtt: &str) -> Vec<(String, Vec<String>)> {
    let mut out: Vec<(String, Vec<String>)> = Vec::new();
    let mut open = false;
    for l in vtt.lines() {
        if l.contains("-->") {
            out.push((l.to_owned(), Vec::new()));
            open = true;
        } else if l.is_empty() {
            open = false;
        } else if open && let Some(c) = out.last_mut() {
            c.1.push(l.to_owned());
        }
    }
    out
}

fn file(cues: &[(String, Vec<String>)]) -> Bytes {
    let mut out = String::from("WEBVTT\n");
    for (time, lines) in cues { out += &format!("\n{time}\n{}\n", lines.join("\n")); }
    out.into()
}

/// How far a video's captions are: what is there so far, whether that is all, and what went wrong.
#[derive(Clone, Default)]
struct Far { file: Option<Bytes>, done: bool, no: Option<String> }

#[derive(Default)]
struct Titles { all: Option<Map<String, Value>>, saved: Option<Instant> }

pub struct Say {
    http: reqwest::Client,
    youtube: Arc<YouTube>,
    folder: PathBuf,
    titles: Mutex<Titles>,
    going: Mutex<HashMap<(String, String), watch::Receiver<Far>>>,
}

fn open<T>(m: &Mutex<T>) -> MutexGuard<'_, T> { m.lock().unwrap_or_else(PoisonError::into_inner) }

impl Say {
    pub fn new(folder: &Path, http: reqwest::Client, youtube: Arc<YouTube>) -> Arc<Self> {
        Arc::new(Self { http, youtube, folder: folder.to_owned(), titles: Mutex::default(), going: Mutex::default() })
    }

    /// All cues in `to`; `landed` is told of each question's answer. What isn't answered stays as it was.
    async fn translate(&self, all: &mut [(String, Vec<String>)], from: &str, to: &str, landed: impl Fn(&[(String, Vec<String>)])) -> bool {
        let places: Vec<(usize, usize)> = all.iter().enumerate().flat_map(|(c, x)| (0..x.1.len()).map(move |l| (c, l))).collect();
        let lines: Vec<String> = places.iter().map(|(c, l)| all[*c].1[*l].clone()).collect();
        let (mut at, mut any) = (0, false);
        let mut left = questions(&lines).into_iter().map(|q| { let from_line = at; at += q.len(); (from_line, q) });
        let one = |(at, q): (usize, &'_ [String])| { let q = q.to_vec(); async move { (at, ask(&self.http, &q, from, to).await) } };
        let mut now: FuturesUnordered<_> = left.by_ref().take(AT_ONCE).map(one).collect();
        while let Some((at, got)) = now.next().await {
            match got {
                Ok(said) => {
                    any = true;
                    for ((c, l), (text, _)) in places[at..].iter().zip(said) { if !text.trim().is_empty() { all[*c].1[*l] = text; } }
                    landed(all);
                }
                Err(e) => log!("[say] {to}: {e}"),
            }
            if let Some(q) = left.next() { now.push(one(q)); }
        }
        any
    }

    async fn make(&self, id: &str, to: &str, at: &Path, tell: &watch::Sender<Far>) -> Result<Bytes, String> {
        let tracks = self.youtube.tracks(id).await?;
        // from English when there is one: the translator knows it best
        let from = tracks.iter().find(|c| c.lang.starts_with("en")).or_else(|| tracks.first()).ok_or("This video has no captions to translate")?;
        let text = self.youtube.caption(id, &from.label, "").await?;
        let mut all = cues(&text);
        all.truncate(CUES);
        if all.is_empty() { return Err("Couldn't read the captions".into()); }
        let so_far = |all: &[(String, Vec<String>)]| { tell.send_replace(Far { file: Some(file(all)), ..Far::default() }); };
        so_far(&all);
        if !self.translate(&mut all, &from.lang, to, so_far).await { return Err("The translator didn't answer".into()); }
        let b = file(&all);
        if let Err(e) = write(at, &b) { log!("[say] {id}: {e}"); }
        Ok(b)
    }

    /// A video's captions in `to`, and whether that is all of them. `some`: what is there so far will do.
    pub async fn captions(self: &Arc<Self>, id: &str, to: &str, some: bool) -> Result<(Bytes, bool), String> {
        if !is_video(id) || !is_language(to) { return Err("bad video id or language".into()); }
        let at = self.folder.join("subs").join(format!("{id}.{to}.vtt"));
        if let Ok(b) = tokio::fs::read(&at).await { return Ok((b.into(), true)); }
        let mut far = {
            let mut going = open(&self.going);
            let key = (id.to_owned(), to.to_owned());
            // the player, and another window, often ask at once
            going.entry(key.clone()).or_insert_with(|| {
                let (tell, far) = watch::channel(Far::default());
                let me = self.clone();
                tokio::spawn(async move {
                    let end = match me.make(&key.0, &key.1, &at, &tell).await { Ok(b) => Far { file: Some(b), done: true, no: None }, Err(e) => Far { no: Some(e), ..Far::default() } };
                    open(&me.going).remove(&key);
                    tell.send_replace(end);
                });
                far
            }).clone()
        };
        let wait = async { far.wait_for(|f| f.done || f.no.is_some() || (some && f.file.is_some())).await.map(|f| f.clone()) };
        match tokio::time::timeout(Duration::from_secs(300), wait).await {
            Ok(Ok(Far { file: Some(b), done, no: None })) => Ok((b, done)),
            Ok(Ok(f)) => Err(f.no.unwrap_or_default()),
            _ => Err("Couldn't get the captions".into()),
        }
    }

    // ------------------------------------------------------------------ titles

    fn titles<T>(&self, f: impl FnOnce(&mut Titles) -> T) -> T {
        let mut t = open(&self.titles);
        if t.all.is_none() { t.all = Some(read(&self.folder.join("titles-tr.json")).as_object().cloned().unwrap_or_default()); }
        f(&mut t)
    }

    /// {tl, q: [titles]} -> {t: [the same titles in that language]}. One that is in it already, or that couldn't be
    /// translated just now, comes back as it is.
    pub async fn say(&self, b: &Value) -> (u16, Value) {
        let to = str(&b["tl"]).to_owned();
        if !is_language(&to) || !b["q"].is_array() { return (400, json!({ "error": "Bad request" })); }
        let q: Vec<String> = list(&b["q"]).iter().take(TITLES).map(|x| str(x).chars().take(300).collect()).collect();
        let new: Vec<String> = self.titles(|t| {
            let have = t.all.as_ref().expect("read");
            let mut out: Vec<String> = Vec::new();
            for x in &q { if !x.trim().is_empty() && have.get(&to).and_then(|h| h.get(x)).is_none() && !out.contains(x) { out.push(x.clone()); } }
            out
        });
        let mut said: Vec<(String, String)> = Vec::new();
        for (i, part) in questions(&new).into_iter().enumerate() {
            if i > 0 { tokio::time::sleep(Duration::from_millis(200)).await; }
            match ask(&self.http, part, "auto", &to).await {
                Ok(got) => said.extend(part.iter().zip(got).map(|(was, (text, lang))| {
                    let stays = same(&lang, &to) || text.trim().is_empty() || text.trim() == was.trim();
                    (was.clone(), if stays { was.clone() } else { text })
                })),
                Err(e) => log!("[say] titles: {e}"),
            }
        }
        self.titles(|t| {
            let have = t.all.as_mut().expect("read").entry(to).or_insert_with(|| json!({}));
            if !have.is_object() { *have = json!({}); }
            let have = have.as_object_mut().expect("a map");
            let any = !said.is_empty();
            for (was, text) in said { have.insert(was, text.into()); }
            let over = have.len().saturating_sub(KEPT);
            if over > 0 { *have = std::mem::take(have).into_iter().skip(over).collect(); }
            let out: Vec<Value> = q.into_iter().map(|x| have.get(&x).cloned().unwrap_or_else(|| x.into())).collect();
            if any && t.saved.is_none_or(|s| s.elapsed() > Duration::from_secs(30)) {
                t.saved = Some(Instant::now());
                let all = Value::Object(t.all.clone().unwrap_or_default()).to_string();
                if let Err(e) = write(&self.folder.join("titles-tr.json"), all.as_bytes()) { log!("[say] titles: {e}"); }
            }
            (200, json!({ "t": out }))
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn languages() {
        for l in ["ko", "zh-Hant", "pt-BR", "fil"] { assert!(is_language(l), "{l}"); }
        for l in ["", "k", "ko-", "../x", "KO", "ko\n"] { assert!(!is_language(l), "{l:?}"); }
        assert!(same("en-US", "EN") && !same("en", "ko"));
    }

    #[test]
    fn a_question_isnt_too_long() {
        let short: Vec<String> = (0..45).map(|i| i.to_string()).collect();
        assert_eq!(questions(&short).iter().map(|q| q.len()).collect::<Vec<_>>(), [20, 20, 5]);
        // nine bytes of address for each of these letters
        let long: Vec<String> = (0..4).map(|_| "가".repeat(300)).collect();
        assert_eq!(questions(&long).iter().map(|q| q.len()).collect::<Vec<_>>(), [2, 2]);
        assert!(questions(&[]).is_empty());
    }

    #[test]
    fn what_the_translator_says() {
        assert_eq!(answers(&json!([["안녕", "en"], "x"]), 2).unwrap(), [("안녕".to_owned(), "en".to_owned()), ("x".to_owned(), String::new())]);
        assert!(answers(&json!(["x"]), 2).is_none() && answers(&Value::Null, 0).is_none());
    }

    #[test]
    fn captions_there_and_back() {
        let vtt = "WEBVTT\n\n00:01.000 --> 00:02.000\nHi\nyou\n\n00:03.000 --> 00:04.000\nBye\n";
        let c = cues(vtt);
        assert_eq!(c[0].1, ["Hi", "you"]);
        assert_eq!(file(&c), vtt);
    }
}
