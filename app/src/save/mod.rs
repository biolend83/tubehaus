//! Videos saved as files. YouTube has picture and sound apart; both are fetched, in pieces, and written as one file
//! (`mp4`, `webm`), with captions in it if they were asked for.
pub mod kept;
mod mp4;
mod webm;

use std::collections::{HashMap, VecDeque};
use std::path::{Path, PathBuf};
use std::sync::{Arc, LazyLock, Mutex, MutexGuard, PoisonError};
use std::time::{Duration, Instant, SystemTime};

use bytes::Bytes;
use futures_util::StreamExt;
use futures_util::stream::FuturesUnordered;
use http_body_util::BodyExt;
use hyper::header::CONTENT_RANGE;
use regex::Regex;
use serde_json::{Value, json};
use tokio::io::{AsyncSeekExt, AsyncWriteExt, SeekFrom};

use crate::deliver::{Deliver, Side};
use crate::library::{text, whole, yes};
use crate::log::log;
use crate::pipe::Pipe;
use crate::youtube::tree::{is_channel, is_video, str};
use crate::youtube::{YouTube, cues};
use kept::Kept;

pub type Bad = Box<dyn std::error::Error + Send + Sync>;

/// What a file says about what is in it: the language of its sound (three letters, or ""), and its captions.
pub struct Tags { pub sound: String, pub words: Option<Words> }

/// Captions: from and to (thousandths of a second) and the text; their name, and their language.
pub struct Words { pub cues: Vec<(u64, u64, String)>, pub name: String, pub lang: String }

/// Fetched at a time (YouTube slows down for more than 10 MiB), this many at once, and tries for each: a connection that is
/// gone has about two minutes to come back.
const PIECE: u64 = 8_000_000;
const AT_ONCE: usize = 4;
const TRIES: u32 = 9;
/// New addresses for one stream, at most.
const ANEW: u32 = 3;
/// Files being saved at once, and how long one stays here after it is done.
const JOBS: usize = 2;
const STAYS: Duration = Duration::from_secs(2 * 3600);

/// The languages' three letters, as files say them.
fn three(lang: &str) -> &'static str {
    const ALL: [(&str, &str); 20] = [
        ("ar", "ara"), ("bn", "ben"), ("de", "deu"), ("en", "eng"), ("es", "spa"), ("fr", "fra"), ("hi", "hin"), ("id", "ind"), ("it", "ita"), ("ja", "jpn"),
        ("ko", "kor"), ("nl", "nld"), ("pl", "pol"), ("pt", "por"), ("ru", "rus"), ("th", "tha"), ("tr", "tur"), ("uk", "ukr"), ("vi", "vie"), ("zh", "zho"),
    ];
    let short = lang.split('-').next().unwrap_or("").to_lowercase();
    ALL.iter().find(|l| l.0 == short).map_or("", |l| l.1)
}

/// What was asked for.
#[derive(Clone, Debug, PartialEq, Eq)]
struct Want {
    id: String,
    /// "": the sound only
    picture: String,
    sound: String,
    /// "": the video's own
    track: String,
    /// a caption track's label, "" for none
    words: String,
    words_lang: String,
    sound_lang: String,
    ext: &'static str,
    /// the file's
    name: String,
}

impl Want {
    fn read(b: &Value) -> Option<Self> {
        static LANG: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"^[A-Za-z]{0,3}(-[A-Za-z0-9]{1,8})*$").expect("a pattern"));
        static BAD: LazyLock<Regex> = LazyLock::new(|| Regex::new(r#"[\\/:*?"<>|\x00-\x1f]+"#).expect("a pattern"));
        let of = |k: &str| text(&b[k], 200);
        let number = |s: &str| s.len() < 6 && s.bytes().all(|b| b.is_ascii_digit());
        let (id, picture, sound, track) = (of("id"), of("v"), of("a"), of("at"));
        let words = text(&b["sub"], 100);
        let (words_lang, sound_lang) = (of("sl"), of("al"));
        let good = is_video(&id) && number(&picture) && number(&sound) && !sound.is_empty() && track.len() <= 40
            && track.bytes().all(|b| b.is_ascii_alphanumeric() || b"_.-".contains(&b)) && !words.contains(char::is_control)
            && LANG.is_match(&words_lang) && LANG.is_match(&sound_lang);
        if !good { return None; }
        let ext = match (picture.is_empty(), str(&b["ext"])) { (_, "webm") => "webm", (true, _) => "m4a", _ => "mp4" };
        let name: String = BAD.replace_all(&of("name"), " ").trim().chars().take(120).collect();
        let name = name.trim_end_matches(['.', ' ']);
        let name = format!("{}.{ext}", if name.is_empty() { &id } else { name });
        Some(Self { words: if picture.is_empty() { String::new() } else { words }, id, picture, sound, track, words_lang, sound_lang, ext, name })
    }

    /// The same file, whatever it is called.
    fn same(&self, o: &Self) -> bool {
        (&self.id, &self.picture, &self.sound, &self.track, &self.words, self.ext) == (&o.id, &o.picture, &o.sound, &o.track, &o.words, o.ext)
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Step { Fetching, Joining, Done, Failed }

struct Job {
    want: Want,
    step: Step,
    /// of the sound and of the picture: what has come, and how much there is
    got: [u64; 2],
    size: [u64; 2],
    file: PathBuf,
    err: Option<String>,
    warn: Option<&'static str>,
    /// what is kept of it here beside the file, if it is to stay (`kept`)
    keep: Option<Value>,
    ended: Option<Instant>,
}

impl Job {
    fn said(&self) -> Value {
        let (got, size) = (self.got.iter().sum::<u64>(), self.size.iter().sum::<u64>());
        let (step, part) = match self.step {
            Step::Fetching => ("download", (got as f64 / size.max(1) as f64 * 950.0).round() / 10.0),
            Step::Joining => ("merge", 97.0),
            Step::Done => ("done", 100.0),
            Step::Failed => ("error", 97.0),
        };
        json!({ "status": step, "pct": part, "name": self.want.name, "size": size, "err": self.err, "warn": self.warn })
    }

    fn going(&self) -> bool { matches!(self.step, Step::Fetching | Step::Joining) }
}

/// Why a piece didn't come.
enum Cut { Refused, Failed(String) }

pub struct Saver {
    folder: PathBuf,
    jobs: Mutex<HashMap<String, Job>>,
    pub kept: Arc<Kept>,
    youtube: Arc<YouTube>,
    pipe: Arc<Pipe>,
    deliver: Arc<Deliver>,
}

fn no(status: u16, says: &str) -> (u16, Value) { (status, json!({ "error": says })) }

/// What is kept beside the file: from the page, so read with care.
fn about(b: &Value, want: &Want) -> Value {
    let m = &b["meta"];
    let or = |a: String, b: &str| if a.is_empty() { b.to_owned() } else { a };
    let channel = Some(str(&m["authorId"])).filter(|c| is_channel(c)).unwrap_or("");
    json!({ "title": or(text(&m["title"], 300), &want.name), "author": text(&m["author"], 200), "authorId": channel, "len": whole(&m["len"]).max(0), "height": whole(&m["height"]).max(0), "by": "" })
}

impl Saver {
    pub fn new(folder: PathBuf, kept: Arc<Kept>, youtube: Arc<YouTube>, pipe: Arc<Pipe>, deliver: Arc<Deliver>) -> Arc<Self> {
        Arc::new(Self { folder, jobs: Mutex::default(), kept, youtube, pipe, deliver })
    }

    fn jobs(&self) -> MutexGuard<'_, HashMap<String, Job>> { self.jobs.lock().unwrap_or_else(PoisonError::into_inner) }

    fn job(&self, id: &str, f: impl FnOnce(&mut Job)) { if let Some(j) = self.jobs().get_mut(id) { f(j); } }

    /// Gives the disk back what was fetched long ago, also by a run before this one.
    pub async fn sweep(self: Arc<Self>) {
        loop {
            self.jobs().retain(|_, j| j.ended.is_none_or(|t| t.elapsed() < STAYS));
            for f in std::fs::read_dir(&self.folder).into_iter().flatten().flatten() {
                let name = f.file_name().to_string_lossy().into_owned();
                let old = f.metadata().and_then(|m| m.modified()).is_ok_and(|t| SystemTime::now().duration_since(t).is_ok_and(|d| d > STAYS));
                if old && name.len() == 16 && !self.jobs().contains_key(&name) { let _ = std::fs::remove_dir_all(f.path()); }
            }
            tokio::time::sleep(Duration::from_secs(1800)).await;
        }
    }

    /// {id, v (the picture's itag, "": the sound only), a (the sound's), ext, name, at (a sound track's id), al (its
    /// language), sub (a caption track's label), sl (its language), keep, meta} -> {job}
    pub fn start(self: &Arc<Self>, b: &Value) -> (u16, Value) {
        let Some(want) = Want::read(b) else { return no(400, "Bad request") };
        let keep = (yes(&b["keep"]) && !want.picture.is_empty()).then(|| about(b, &want));
        if keep.is_some() && self.kept.is_full() { return no(507, "The videos kept on this computer already fill the space set for them"); }
        let mut jobs = self.jobs();
        if let Some((id, j)) = jobs.iter_mut().find(|(_, j)| j.step != Step::Failed && j.want.same(&want) && (j.going() || j.file.is_file())) {
            if let Some(k) = keep && j.keep.is_none() {
                j.keep = Some(k.clone());
                // (being fetched: kept when it is done)
                if j.step == Step::Done && let Err(e) = self.kept.add(&j.want.id, &j.file, j.want.ext, k) { return no(500, &format!("It couldn't be kept: {e}")); }
            }
            return (200, json!({ "job": id }));
        }
        if jobs.values().filter(|j| j.going()).count() >= JOBS { return no(429, "Two other saves are in progress. Try again when they finish"); }
        let mut b = [0u8; 8];
        getrandom::getrandom(&mut b).expect("random bytes");
        let id: String = b.iter().map(|x| format!("{x:02x}")).collect();
        let file = self.folder.join(&id).join(format!("out.{}", want.ext));
        jobs.insert(id.clone(), Job { want, step: Step::Fetching, got: [0; 2], size: [0; 2], file, err: None, warn: None, keep, ended: None });
        drop(jobs);
        let (me, job) = (self.clone(), id.clone());
        tokio::spawn(async move {
            let r = me.run(&job).await;
            if let Err(e) = &r { log!("[save] {job}: {e}"); let _ = tokio::fs::remove_dir_all(me.folder.join(&job)).await; }
            me.job(&job, |j| {
                j.ended = Some(Instant::now());
                match r { Ok(size) => (j.step, j.size) = (Step::Done, [size, 0]), Err(e) => (j.step, j.err) = (Step::Failed, Some(e.to_string().chars().take(200).collect())) }
            });
        });
        (200, json!({ "job": id }))
    }

    pub fn status(&self, job: &str) -> Value {
        self.jobs().get(job).map_or_else(|| json!({ "status": "error", "err": "No such job (TubeHaus may have been restarted)" }), Job::said)
    }

    /// A finished file: where it is, and its name.
    pub fn file(&self, job: &str) -> Option<(PathBuf, String)> { self.jobs().get(job).filter(|j| j.step == Step::Done).map(|j| (j.file.clone(), j.want.name.clone())) }

    async fn run(&self, job: &str) -> Result<u64, Bad> {
        let (want, out) = self.jobs().get(job).map(|j| (j.want.clone(), j.file.clone())).ok_or("no such job")?;
        let folder = self.folder.join(job);
        tokio::fs::create_dir_all(&folder).await?;
        let (sound, picture) = (folder.join("a.part"), folder.join("v.part"));
        let picture_too = async { if want.picture.is_empty() { Ok(()) } else { self.fetch(job, 1, &want.id, &want.picture, "", &picture).await } };
        let words = async { if want.words.is_empty() { None } else { Some(self.youtube.caption(&want.id, &want.words, "").await) } };
        let both = async { tokio::try_join!(self.fetch(job, 0, &want.id, &want.sound, &want.track, &sound), picture_too) };
        let (both, words) = tokio::join!(both, words);
        both?;
        let words = words.and_then(|w| {
            let c = w.map(|w| cues(&w)).unwrap_or_default();
            if c.is_empty() { self.job(job, |j| j.warn = Some("The captions couldn't be added, the video was saved without them")); return None; }
            Some(Words { cues: c, name: want.words.clone(), lang: three(&want.words_lang).to_owned() })
        });
        self.job(job, |j| j.step = Step::Joining);
        let tags = Tags { sound: three(&want.sound_lang).to_owned(), words };
        let (to, ext, with_picture) = (out.clone(), want.ext, !want.picture.is_empty());
        tokio::task::spawn_blocking(move || {
            let p = with_picture.then_some(picture.as_path());
            if ext == "webm" { webm::join(p, &sound, &tags, &to)? } else { mp4::join(p, &sound, &tags, &to)? }
            for f in [&sound, &picture] { let _ = std::fs::remove_file(f); }
            Ok::<_, Bad>(())
        }).await??;
        // (asked to be kept while it was fetched, perhaps)
        let keep = self.jobs().get(job).and_then(|j| j.keep.clone());
        if let Some(k) = keep && let Err(e) = self.kept.add(&want.id, &out, want.ext, k) {
            log!("[save] {}: not kept: {e}", want.id);
            self.job(job, |j| j.warn = Some("It couldn't be kept on this computer"));
        }
        Ok(tokio::fs::metadata(&out).await?.len())
    }

    /// Bytes `from` to `to` of a stream (fewer at its end), and how many it has in all.
    async fn piece(&self, url: &str, from: u64, to: u64) -> Result<(Bytes, u64), Cut> {
        let range = format!("bytes={from}-{to}");
        let (head, b) = if let Some(q) = url.strip_prefix("/companion/sabr?") {
            let (head, body) = self.deliver.track(q, Some(&range), Side::Save).await.into_parts();
            let b = body.collect().await.map_err(|e| Cut::Failed(e.to_string()))?.to_bytes();
            if !head.status.is_success() { return Err(Cut::Failed(String::from_utf8_lossy(&b).into_owned())); }
            (head.headers, b)
        } else {
            self.pipe.some(url, &range, Duration::from_secs(90)).await.map_err(|e| if matches!(e.as_str(), "answered 403" | "answered 410") { Cut::Refused } else { Cut::Failed(e) })?
        };
        let all = head.get(CONTENT_RANGE).and_then(|v| v.to_str().ok()?.rsplit('/').next()?.parse::<u64>().ok()).ok_or_else(|| Cut::Failed("size unknown".into()))?;
        if b.is_empty() || b.len() as u64 != (to + 1).min(all).saturating_sub(from) { return Err(Cut::Failed("cut short".into())); }
        Ok((b, all))
    }

    /// One stream into a file. `which`: 0 the sound, 1 the picture.
    async fn fetch(&self, job: &str, which: usize, id: &str, itag: &str, track: &str, to: &Path) -> Result<(), Bad> {
        let mut url = self.youtube.stream(id, itag, track).await?;
        let mut file = tokio::fs::File::create(to).await?;
        let (mut size, mut anew) = (None::<u64>, 0);
        // the first piece says how many there are
        let (mut left, mut now) = (VecDeque::from([(0u64, 0u32)]), FuturesUnordered::new());
        loop {
            // (what comes over SABR comes in order)
            let most = if size.is_none() || url.starts_with('/') { 1 } else { AT_ONCE };
            while now.len() < most && let Some((from, tried)) = left.pop_front() {
                let url = url.clone();
                now.push(async move {
                    if tried > 0 { tokio::time::sleep(Duration::from_secs((1u64 << (tried - 1)).min(30))).await; }
                    let got = self.piece(&url, from, from + PIECE - 1).await;
                    (from, tried, url, got)
                });
            }
            let Some((from, tried, asked, got)) = now.next().await else { break };
            match got {
                Ok((b, all)) => {
                    if size.is_none() {
                        size = Some(all);
                        // (a full disk says so now)
                        file.set_len(all).await?;
                        self.job(job, |j| j.size[which] = all);
                        left.extend((PIECE..all).step_by(PIECE as usize).map(|f| (f, 0)));
                    } else if size != Some(all) {
                        return Err("the stream changed while it was saved".into());
                    }
                    file.seek(SeekFrom::Start(from)).await?;
                    file.write_all(&b).await?;
                    self.job(job, |j| j.got[which] += b.len() as u64);
                }
                Err(_) if tried + 1 >= TRIES => return Err(format!("YouTube didn't send all of it ({itag}, from {from})").into()),
                Err(Cut::Failed(e)) => { log!("[save] {id}/{itag} from {from}: {e}"); left.push_front((from, tried + 1)); }
                Err(Cut::Refused) => {
                    // the address has run out, or YouTube cut the stream off: a new one, once for all pieces
                    if asked == url {
                        anew += 1;
                        if anew > ANEW { return Err("YouTube refused the stream (403)".into()); }
                        url = match self.youtube.elsewhere(&url, from).await {
                            Some(u) => u,
                            None => { self.youtube.forget(id); self.youtube.stream(id, itag, track).await? }
                        };
                    }
                    left.push_front((from, tried + 1));
                }
            }
        }
        file.flush().await?;
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn what_is_asked_for() {
        let of = |b: Value| Want::read(&b);
        let w = of(json!({ "id": "dQw4w9WgXcQ", "v": 137, "a": "140", "ext": "mp4", "name": "A/B: \"c\".", "sub": "English", "sl": "en-US" })).unwrap();
        assert_eq!((w.picture.as_str(), w.name.as_str(), w.ext, three(&w.words_lang)), ("137", "A B  c.mp4", "mp4", "eng"));
        // the sound only: no captions
        let w = of(json!({ "id": "dQw4w9WgXcQ", "a": "140", "ext": "mp4", "sub": "English" })).unwrap();
        assert_eq!((w.ext, w.words.as_str(), w.name.as_str()), ("m4a", "", "dQw4w9WgXcQ.m4a"));
        for bad in [json!({ "id": "x", "a": "140" }), json!({ "id": "dQw4w9WgXcQ" }), json!({ "id": "dQw4w9WgXcQ", "a": "1&x" }), json!({ "id": "dQw4w9WgXcQ", "a": "140", "at": "../x" })] {
            assert_eq!(of(bad.clone()), None, "{bad}");
        }
    }

    #[test]
    fn how_far_it_is() {
        let want = Want::read(&json!({ "id": "dQw4w9WgXcQ", "v": "137", "a": "140" })).unwrap();
        let mut j = Job { want, step: Step::Fetching, got: [10, 40], size: [20, 80], file: PathBuf::new(), err: None, warn: None, keep: None, ended: None };
        assert_eq!((&j.said()["status"], &j.said()["pct"]), (&json!("download"), &json!(47.5)));
        j.step = Step::Done;
        assert_eq!(j.said()["pct"], 100.0);
        assert!(!j.going());
    }
}
