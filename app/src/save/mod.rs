//! Videos saved as files. YouTube has picture and sound apart; both are fetched, in pieces, and written as one file
//! (`mp4`, `webm`), with captions in it if they were asked for. What has come is written down beside it (job.json), so one
//! that was stopped, by the person, a lost connection or the computer going off, goes on where it was.
pub mod kept;
mod mp4;
mod webm;

use std::collections::{BTreeSet, HashMap, VecDeque};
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
use tokio::sync::Notify;

use crate::deliver::{Deliver, Side};
use crate::desk::Desk;
use crate::library::{read, text, whole, write, yes};
use crate::log::log;
use crate::pipe::{Pipe, file as file_of};
use crate::youtube::tree::{is_channel, is_video, list, str};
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
/// Files being saved at once, the others wait their turn; how many there may be; how long one is known after it is done,
/// and how long the parts of one that isn't are kept.
const JOBS: usize = 2;
const MANY: usize = 200;
const STAYS: Duration = Duration::from_secs(2 * 3600);
const PARTS_STAY: Duration = Duration::from_secs(14 * 86_400);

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
        static BAD: LazyLock<Regex> = LazyLock::new(|| Regex::new(r#"[\\/:*?"<>|\x00-\x1f\s]+"#).expect("a pattern"));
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
enum Step { Waiting, Fetching, Joining, Stopped, Done, Failed }

struct Job {
    want: Want,
    step: Step,
    /// of the sound and of the picture: what has come, and how much there is
    got: [u64; 2],
    size: [u64; 2],
    /// where the pieces that have come begin, and which files they are of (`pipe::file`)
    have: [BTreeSet<u64>; 2],
    of: [String; 2],
    file: PathBuf,
    /// it lies in the person's folder
    placed: bool,
    /// what the page asked for, as it was sent
    asked: Value,
    /// its place in the row
    turn: u64,
    /// ends the run that is on; every run has its own
    stop: Arc<Notify>,
    err: Option<String>,
    warn: Option<&'static str>,
    /// what is kept of it here beside the file, if it is to stay (`kept`)
    keep: Option<Value>,
    ended: Option<Instant>,
}

impl Job {
    fn new(want: Want, asked: Value, keep: Option<Value>, file: PathBuf, turn: u64) -> Self {
        Self {
            want, step: Step::Waiting, got: [0; 2], size: [0; 2], have: Default::default(), of: Default::default(), file, placed: false, asked, turn, stop: Arc::default(),
            err: None, warn: None, keep, ended: None,
        }
    }

    /// job.json: what it takes to go on later.
    fn kept(&self) -> Value {
        json!({ "ask": self.asked, "keep": self.keep, "size": self.size, "have": self.have, "of": self.of, "stopped": self.step == Step::Stopped, "turn": self.turn })
    }

    /// One of a run before this one.
    fn again(v: &Value, file: impl Fn(&str) -> PathBuf) -> Option<Self> {
        let want = Want::read(&v["ask"])?;
        let to = file(want.ext);
        let mut j = Self::new(want, v["ask"].clone(), Some(v["keep"].clone()).filter(Value::is_object), to, v["turn"].as_u64()?);
        for i in 0..2 {
            j.size[i] = v["size"][i].as_u64()?;
            j.have[i] = list(&v["have"][i]).iter().filter_map(Value::as_u64).filter(|f| *f < j.size[i] && f.is_multiple_of(PIECE)).collect();
            j.got[i] = j.have[i].iter().map(|f| PIECE.min(j.size[i] - f)).sum();
            j.of[i] = str(&v["of"][i]).to_owned();
        }
        if yes(&v["stopped"]) { j.step = Step::Stopped; }
        Some(j)
    }

    fn said(&self) -> Value {
        let (got, size) = (self.got.iter().sum::<u64>(), self.size.iter().sum::<u64>());
        let (step, part) = match self.step {
            Step::Fetching | Step::Waiting | Step::Stopped => (
                match self.step { Step::Waiting => "wait", Step::Stopped => "paused", _ => "download" },
                (got as f64 / size.max(1) as f64 * 950.0).round() / 10.0,
            ),
            Step::Joining => ("merge", 97.0),
            Step::Done => ("done", 100.0),
            Step::Failed => ("error", 97.0),
        };
        let saved = self.placed.then(|| self.file.to_string_lossy());
        json!({ "status": step, "pct": part, "name": self.want.name, "id": self.want.id, "size": size, "err": self.err, "warn": self.warn, "saved": saved, "keep": self.keep.is_some() })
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
    desk: Arc<Desk>,
}

/// `name` in `folder`, or "name (2)" and so on when there is one.
fn free(folder: &Path, name: &str) -> PathBuf {
    let (stem, end) = name.rsplit_once('.').unwrap_or((name, ""));
    (1..1000).map(|n| folder.join(if n == 1 { name.to_owned() } else { format!("{stem} ({n}).{end}") })).find(|p| !p.exists()).unwrap_or_else(|| folder.join(name))
}

/// Into another folder, also one on another disk.
fn carry(from: &Path, to: &Path) -> std::io::Result<()> {
    if std::fs::rename(from, to).is_ok() { return Ok(()); }
    if let Err(e) = std::fs::copy(from, to) { let _ = std::fs::remove_file(to); return Err(e); }
    let _ = std::fs::remove_file(from);
    Ok(())
}

/// Shows a file in the system's own window for files.
fn show(at: &Path) {
    let mut c;
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        c = std::process::Command::new("explorer");
        // (Explorer reads its line in its own way; a file's name has no quotes in it)
        c.raw_arg(format!("/select,\"{}\"", at.display()));
    }
    #[cfg(target_os = "macos")]
    { c = std::process::Command::new("open"); c.arg("-R").arg(at); }
    #[cfg(not(any(windows, target_os = "macos")))]
    { c = std::process::Command::new("xdg-open"); c.arg(at.parent().unwrap_or(at)); }
    if let Err(e) = c.spawn() { log!("[save] not shown: {e}"); }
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
    pub fn new(folder: PathBuf, kept: Arc<Kept>, youtube: Arc<YouTube>, pipe: Arc<Pipe>, deliver: Arc<Deliver>, desk: Arc<Desk>) -> Arc<Self> {
        let mut jobs = HashMap::new();
        for f in std::fs::read_dir(&folder).into_iter().flatten().flatten() {
            let (name, at) = (f.file_name().to_string_lossy().into_owned(), f.path());
            if name.len() != 16 || !at.join("job.json").is_file() { continue; }
            if let Some(j) = Job::again(&read(&at.join("job.json")), |ext| at.join(format!("out.{ext}"))) { jobs.insert(name, j); }
        }
        Arc::new(Self { folder, jobs: Mutex::new(jobs), kept, youtube, pipe, deliver, desk })
    }

    fn jobs(&self) -> MutexGuard<'_, HashMap<String, Job>> { self.jobs.lock().unwrap_or_else(PoisonError::into_inner) }

    fn job(&self, id: &str, f: impl FnOnce(&mut Job)) { if let Some(j) = self.jobs().get_mut(id) { f(j); } }

    /// Gives the disk back what was fetched long ago, also by a run before this one.
    pub async fn sweep(self: Arc<Self>) {
        loop {
            self.jobs().retain(|_, j| j.ended.is_none_or(|t| t.elapsed() < if j.step == Step::Failed { PARTS_STAY } else { STAYS }));
            for f in std::fs::read_dir(&self.folder).into_iter().flatten().flatten() {
                let name = f.file_name().to_string_lossy().into_owned();
                // (what one that isn't done has fetched is worth more than what one leaves behind)
                let most = if f.path().join("job.json").is_file() { PARTS_STAY } else { STAYS };
                let old = f.metadata().and_then(|m| m.modified()).is_ok_and(|t| SystemTime::now().duration_since(t).is_ok_and(|d| d > most));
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
        let sent = b.clone();
        if keep.is_some() && self.kept.is_full() { return no(507, "The videos kept on this computer already fill the space set for them"); }
        let mut jobs = self.jobs();
        if let Some((id, j)) = jobs.iter_mut().find(|(_, j)| j.want.same(&want) && (j.step != Step::Done || j.file.is_file())) {
            let id = id.clone();
            if let Some(k) = keep && j.keep.is_none() {
                j.keep = Some(k.clone());
                // (being fetched: kept when it is done)
                if j.step == Step::Done && let Err(e) = self.kept.add(&j.want.id, &j.file, j.want.ext, k) { return no(500, &format!("It couldn't be kept: {e}")); }
            }
            // (it was only kept in the library, and is wanted as a file now)
            if !yes(&b["keep"]) && j.step == Step::Done && !j.placed {
                (j.step, j.keep) = (Step::Joining, None);
                let (me, job, from, name) = (self.clone(), id.clone(), j.file.clone(), j.want.name.clone());
                tokio::spawn(async move {
                    let r = me.place(&job, from, name).await.map_err(|e| e.to_string());
                    // (its copy here stays, also when the folder didn't take it)
                    me.job(&job, |j| { j.step = Step::Done; if let Err(e) = r { log!("[save] {job}: {e}"); (j.step, j.err) = (Step::Failed, Some(e)); } });
                });
                return (200, json!({ "job": id }));
            }
            // (one that was stopped, or failed, goes on)
            if matches!(j.step, Step::Stopped | Step::Failed) { (j.step, j.ended, j.err) = (Step::Waiting, None, None); }
            drop(jobs);
            self.write_down(&id);
            self.next();
            return (200, json!({ "job": id }));
        }
        if jobs.values().filter(|j| j.step != Step::Done).count() >= MANY { return no(429, "Too many saves are waiting. Try again when some of them are done"); }
        let mut b = [0u8; 8];
        getrandom::getrandom(&mut b).expect("random bytes");
        let id: String = b.iter().map(|x| format!("{x:02x}")).collect();
        let file = self.folder.join(&id).join(format!("out.{}", want.ext));
        let turn = jobs.values().map(|j| j.turn + 1).max().unwrap_or(0);
        jobs.insert(id.clone(), Job::new(want, sent, keep, file, turn));
        drop(jobs);
        self.write_down(&id);
        self.next();
        (200, json!({ "job": id }))
    }

    /// The ones whose turn it is begin.
    pub fn next(self: &Arc<Self>) {
        loop {
            let (job, stop) = {
                let mut jobs = self.jobs();
                if jobs.values().filter(|j| j.going()).count() >= JOBS { return; }
                let Some((id, j)) = jobs.iter_mut().filter(|(_, j)| j.step == Step::Waiting).min_by_key(|(_, j)| j.turn) else { return };
                j.step = Step::Fetching;
                j.stop = Arc::default();
                (id.clone(), j.stop.clone())
            };
            let me = self.clone();
            tokio::spawn(async move {
                // (the stop first: a run that was stopped never takes another step beside the next one)
                let r = tokio::select! { biased; () = stop.notified() => return, r = me.run(&job) => r };
                let folder = me.folder.join(&job);
                // (with its parts, to go on from)
                if let Err(e) = &r { log!("[save] {job}: {e}"); } else { let _ = tokio::fs::remove_file(folder.join("job.json")).await; }
                me.job(&job, |j| {
                    j.ended = Some(Instant::now());
                    match r { Ok(size) => (j.step, j.size, j.got) = (Step::Done, [size, 0], [size, 0]), Err(e) => (j.step, j.err) = (Step::Failed, Some(e.to_string().chars().take(200).collect())) }
                });
                me.next();
            });
        }
    }

    /// What to go on from, on the disk. (A moment's work: a few hundred numbers.)
    fn write_down(&self, id: &str) {
        let Some(v) = self.jobs().get(id).filter(|j| j.step != Step::Done).map(Job::kept) else { return };
        if let Err(e) = write(&self.folder.join(id).join("job.json"), v.to_string().as_bytes()) { log!("[save] {id}: not written down: {e}"); }
    }

    /// /api/p/yt/dl/…: pause, resume, remove or show the one that is named. None: none of these.
    pub fn told(self: &Arc<Self>, what: &str, b: &Value) -> Option<(u16, Value)> {
        let id = str(&b["job"]);
        let gone = || no(404, "No such job (TubeHaus may have been restarted)");
        match what {
            "dl/pause" => {
                let mut jobs = self.jobs();
                let Some(j) = jobs.get_mut(id) else { return Some(gone()) };
                // (being put together it is as good as done)
                if matches!(j.step, Step::Waiting | Step::Fetching) { j.step = Step::Stopped; j.stop.notify_one(); }
            }
            "dl/resume" => {
                let mut jobs = self.jobs();
                let Some(j) = jobs.get_mut(id) else { return Some(gone()) };
                if matches!(j.step, Step::Stopped | Step::Failed) { (j.step, j.ended, j.err) = (Step::Waiting, None, None); }
            }
            "dl/remove" => {
                let mut jobs = self.jobs();
                let Some(j) = jobs.get(id) else { return Some(gone()) };
                if j.step == Step::Joining { return Some(no(409, "It is being put together, and done in a moment")); }
                j.stop.notify_one();
                jobs.remove(id);
                drop(jobs);
                // its parts, never the file it became: that lies in the person's folder. The note first, so nothing takes it up again
                let folder = self.folder.join(id);
                let _ = std::fs::remove_file(folder.join("job.json"));
                tokio::spawn(async move {
                    tokio::time::sleep(Duration::from_secs(1)).await;
                    let _ = tokio::fs::remove_dir_all(folder).await;
                });
            }
            "dl/show" => {
                let Some(at) = self.jobs().get(id).filter(|j| j.placed).map(|j| j.file.clone()) else { return Some(gone()) };
                if !at.is_file() { return Some(no(404, "The file isn't there any more")); }
                show(&at);
            }
            _ => return None,
        }
        self.write_down(id);
        self.next();
        Some((200, json!({ "ok": true })))
    }

    /// All of them, the latest first.
    pub fn all(&self) -> Value {
        let jobs = self.jobs();
        let mut all: Vec<_> = jobs.iter().collect();
        all.sort_by_key(|(_, j)| std::cmp::Reverse(j.turn));
        json!({ "items": all.into_iter().map(|(id, j)| { let mut v = j.said(); v["job"] = id.as_str().into(); v }).collect::<Vec<_>>() })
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
        let mut goes_on = false;
        self.job(job, |j| if j.step == Step::Fetching { j.step = Step::Joining; goes_on = true; });
        // (stopped this very moment: `next` lets go of it)
        if !goes_on { std::future::pending::<()>().await; }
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
            // (as a file in the folder, then)
            self.job(job, |j| (j.keep, j.warn) = (None, Some("It couldn't be kept on this computer")));
        }
        let size = tokio::fs::metadata(&out).await?.len();
        // one that is kept in the library is there already; any other goes where the person wants their files
        let kept = self.jobs().get(job).is_none_or(|j| j.keep.is_some());
        if !kept { self.place(job, out, want.name.clone()).await?; }
        Ok(size)
    }

    /// Into the person's folder, under its own name.
    async fn place(&self, job: &str, from: PathBuf, name: String) -> Result<(), Bad> {
        let folder = self.desk.folder();
        let to = tokio::task::spawn_blocking(move || { std::fs::create_dir_all(&folder)?; let to = free(&folder, &name); carry(&from, &to).map(|()| to) }).await?
            .map_err(|e| format!("It couldn't be put into the folder for saved files: {e}"))?;
        self.job(job, |j| (j.file, j.placed) = (to, true));
        Ok(())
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
        // (without one it can't be told whether it is the same file, and it begins again)
        let name = |u: &str| file_of(u).map(|f| f.join("/")).unwrap_or_default();
        let (all, have, of) = self.jobs().get(job).map(|j| (j.size[which], j.have[which].clone(), j.of[which].clone())).ok_or("no such job")?;
        // what has come of this very file stays
        let goes_on = all > 0 && !of.is_empty() && of == name(&url) && tokio::fs::metadata(to).await.is_ok_and(|m| m.len() == all);
        let mut file = tokio::fs::File::options().create(true).write(true).truncate(!goes_on).open(to).await?;
        let (mut size, mut anew) = (goes_on.then_some(all), 0);
        if !goes_on { self.job(job, |j| { (j.size[which], j.got[which], j.of[which]) = (0, 0, name(&url)); j.have[which].clear(); }); }
        // the first piece says how many there are
        let left: VecDeque<(u64, u32)> = if goes_on { (0..all).step_by(PIECE as usize).filter(|f| !have.contains(f)).map(|f| (f, 0)).collect() } else { [(0, 0)].into() };
        let (mut left, mut now) = (left, FuturesUnordered::new());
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
                    // (on the disk before it is written down as there)
                    file.sync_data().await?;
                    self.job(job, |j| if j.have[which].insert(from) { j.got[which] += b.len() as u64; });
                    self.write_down(job);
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
                        let (was, is) = (name(&asked), name(&url));
                        if !was.is_empty() && !is.is_empty() && was != is { return Err("the stream changed while it was saved".into()); }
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
        assert_eq!((w.picture.as_str(), w.name.as_str(), w.ext, three(&w.words_lang)), ("137", "A B c.mp4", "mp4", "eng"));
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
        let mut j = Job::new(want, Value::Null, None, PathBuf::new(), 0);
        (j.step, j.got, j.size) = (Step::Fetching, [10, 40], [20, 80]);
        assert_eq!((&j.said()["status"], &j.said()["pct"]), (&json!("download"), &json!(47.5)));
        j.step = Step::Done;
        assert_eq!(j.said()["pct"], 100.0);
        assert!(!j.going());
    }

    #[test]
    fn one_goes_on_where_it_was() {
        let ask = json!({ "id": "dQw4w9WgXcQ", "v": "137", "a": "140", "ext": "mp4" });
        let mut j = Job::new(Want::read(&ask).unwrap(), ask, None, PathBuf::new(), 3);
        (j.step, j.size, j.of) = (Step::Fetching, [100, PIECE + 5], ["a".into(), "v".into()]);
        j.have[1].insert(PIECE);
        let k = Job::again(&j.kept(), |e| PathBuf::from(e)).unwrap();
        assert_eq!((k.step, k.got, k.turn, k.file.to_str()), (Step::Waiting, [0, 5], 3, Some("mp4")));
        assert_eq!((&k.have, &k.of), (&j.have, &j.of));
        j.step = Step::Stopped;
        assert_eq!(Job::again(&j.kept(), |_| PathBuf::new()).unwrap().step, Step::Stopped);
        assert!(Job::again(&Value::Null, |_| PathBuf::new()).is_none());
    }

    #[test]
    fn a_file_never_goes_over_another() {
        let at = std::env::temp_dir().join(format!("tubehaus-free-{}", std::process::id()));
        std::fs::create_dir_all(&at).unwrap();
        assert_eq!(free(&at, "a.b.mp4"), at.join("a.b.mp4"));
        std::fs::write(at.join("a.b.mp4"), "").unwrap();
        assert_eq!(free(&at, "a.b.mp4"), at.join("a.b (2).mp4"));
        std::fs::remove_dir_all(at).unwrap();
    }
}
