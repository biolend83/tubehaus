//! Songs held on this computer: the one that plays and the next two are fetched whole, a piece at a time, and the player
//! reads them from here. So it never meets a lost connection or an address that ran out: it waits for a piece at most.
//!
//! A song is two files: `<id>.<quality>.sound`, as long as the whole from the start, and a `.json` beside it that says what
//! it is and which pieces are there. (Nothing is renamed when it is whole: Windows won't while the player reads it.)
use std::collections::{BTreeSet, HashMap};
use std::io::SeekFrom;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use std::time::{Duration, Instant, SystemTime};

use hyper::StatusCode;
use hyper::body::Frame;
use hyper::header::{ACCEPT_RANGES, CONTENT_LENGTH, CONTENT_RANGE, CONTENT_TYPE, HeaderValue};
use serde_json::{Value, json};
use tokio::io::{AsyncReadExt, AsyncSeekExt, AsyncWriteExt};
use tokio::sync::{Notify, watch};

use crate::deliver::{flow, range};
use crate::library::{whole, write, yes};
use crate::log::log;
use crate::pipe::file as file_of;
use crate::save::{Cut, Saver};
use crate::serve::{Answer, json as answer, plain};
use crate::youtube::YouTube;
use crate::youtube::tree::{is_video, list, str};

/// Small enough that a jump in the song doesn't wait long for the piece before it.
const PIECE: u64 = 512 << 10;
/// Held at most; the longest unused go first.
const MOST: u64 = 1 << 30;
/// With less room than this on the disk nothing is fetched ahead.
const ROOM: u64 = 2 << 30;
/// The song now, and the next two.
const AHEAD: usize = 3;
/// A reader waits so long for a piece: less than the player waits for a byte (40 s), so it hears why.
const PATIENCE: Duration = Duration::from_secs(30);
/// Tries of a song that fails for no known reason; new addresses for one that is refused.
const TRIES: u32 = 3;
const MOVES: u32 = 3;
/// Written down after so many pieces (and when it is whole).
const NOTED: usize = 4;

/// Why a song doesn't come.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Kind {
    /// it can't be played, now or later
    Gone,
    Offline,
    /// YouTube refuses for now
    Later,
    Other,
}

impl Kind {
    fn name(self) -> &'static str { match self { Self::Gone => "gone", Self::Offline => "offline", Self::Later => "later", Self::Other => "" } }
    fn status(self) -> StatusCode {
        match self { Self::Gone => StatusCode::GONE, Self::Offline => StatusCode::SERVICE_UNAVAILABLE, Self::Later => StatusCode::TOO_MANY_REQUESTS, Self::Other => StatusCode::BAD_GATEWAY }
    }
}

#[derive(Clone, Debug)]
struct Bad { kind: Kind, says: String }

fn bad(kind: Kind, says: impl Into<String>) -> Bad { Bad { kind, says: says.into() } }

/// What an answer about a video means for the song. `away`: YouTube turns this address away altogether.
fn meant(status: u16, says: &str, away: bool) -> Kind {
    let s = says.to_lowercase();
    let any = |all: &[&str]| all.iter().any(|x| s.contains(x));
    if away || any(&["answered 429", "answered 403", "not a bot", "protect our community"]) { return Kind::Later; }
    if any(&["no connection", "no answer", "error sending request", "timed out", "cut short"]) { return Kind::Offline; }
    if matches!(status, 403 | 404 | 410 | 451) { Kind::Gone } else { Kind::Other }
}

/// How long everything waits after the `times`th failure in a row.
fn pause(kind: Kind, times: u32) -> Duration {
    let n = times.saturating_sub(1).min(5);
    Duration::from_secs(if kind == Kind::Later { (60 << n).min(900) } else { (1 << n).min(30) })
}

/// What a song's file is.
#[derive(Clone, Debug, Default, PartialEq)]
struct About { itag: String, track: String, mime: String, file: String, size: u64, len: i64, loud: Option<f64>, bitrate: i64 }

impl About {
    fn pieces(&self) -> u64 { self.size.div_ceil(PIECE) }
    fn kind(&self) -> &'static str { if self.mime.starts_with("audio/webm") { "audio/webm" } else { "audio/mp4" } }
}

/// The sound that fits `q` best: the video's own, not its evened-out copy; Opus first, as the player has it everywhere else.
/// `not`: the ones that didn't come.
fn pick(v: &Value, q: &str, not: &[String]) -> Option<About> {
    let mut all: Vec<&Value> = list(&v["adaptiveFormats"]).iter()
        .filter(|f| str(&f["type"]).starts_with("audio/") && !str(&f["url"]).is_empty() && !not.iter().any(|n| n == str(&f["itag"]))).collect();
    let plain = |f: &&Value| f["isDrc"] != true && !str(&f["xtags"]).contains("drc") && !str(&f["xtags"]).contains("vb=");
    let own = |f: &&Value| { let id = str(&f["audioTrack"]["id"]); id.is_empty() || id.ends_with(".4") };
    for good in [&plain as &dyn Fn(&&Value) -> bool, &own] {
        let some: Vec<&Value> = all.iter().copied().filter(|f| good(f)).collect();
        if !some.is_empty() { all = some; }
    }
    let rate = |f: &&Value| whole(&f["bitrate"]);
    let of = |kind: &str| all.iter().copied().filter(|f| str(&f["type"]).contains(kind)).max_by_key(rate);
    let f = match q {
        "low" => all.iter().copied().min_by_key(rate),
        "medium" => all.iter().copied().filter(|f| rate(f) <= 135_000).max_by_key(rate).or_else(|| all.iter().copied().min_by_key(rate)),
        "m4a" => of("audio/mp4").or_else(|| of("audio/webm")),
        _ => of("opus").or_else(|| all.iter().copied().max_by_key(rate)),
    }?;
    Some(About {
        itag: str(&f["itag"]).to_owned(), track: str(&f["audioTrack"]["id"]).to_owned(), mime: str(&f["type"]).to_owned(), file: String::new(), size: 0,
        len: whole(&v["lengthSeconds"]), loud: v["loudnessDb"].as_f64(), bitrate: rate(&f),
    })
}

/// Which piece comes next: the one the player waits for, then the ones after it, then what is missing before it.
fn next_piece(pieces: u64, have: &BTreeSet<u64>, asked: Option<u64>) -> Option<u64> {
    let from = asked.filter(|a| *a < pieces).unwrap_or(0);
    (from..pieces).chain(0..from).find(|n| !have.contains(n))
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Step { Coming, Waiting, Held, Failed }

struct State {
    step: Step,
    why: Option<Bad>,
    about: About,
    have: BTreeSet<u64>,
    /// the piece the player waits for
    asked: Option<u64>,
    url: Option<String>,
    moved: u32,
    /// kinds of sound that didn't come
    not: Vec<String>,
    tried: u32,
    after: Option<Instant>,
    /// grows when the file is begun anew: who read the one before can't go on
    turn: u64,
}

struct Song { id: String, q: String, at: PathBuf, state: Mutex<State>, news: watch::Sender<u64> }

impl Song {
    /// As it lies on the disk, or nothing of it yet.
    fn open(folder: &Path, id: &str, q: &str) -> Self {
        let at = folder.join(format!("{id}.{q}.sound"));
        let (about, have) = noted(&at).unwrap_or_default();
        let step = if about.size > 0 && have.len() as u64 == about.pieces() { Step::Held } else { Step::Coming };
        let state = State { step, why: None, about, have, asked: None, url: None, moved: 0, not: Vec::new(), tried: 0, after: None, turn: 0 };
        Self { id: id.to_owned(), q: q.to_owned(), at, state: Mutex::new(state), news: watch::Sender::new(0) }
    }

    fn state(&self) -> MutexGuard<'_, State> { self.state.lock().unwrap_or_else(PoisonError::into_inner) }
    fn tell(&self) { self.news.send_modify(|n| *n += 1); }

    /// Written down beside it.
    fn note(&self) {
        let v = {
            let s = self.state();
            let a = &s.about;
            json!({ "itag": a.itag, "track": a.track, "mime": a.mime, "file": a.file, "size": a.size, "len": a.len, "loud": a.loud, "bitrate": a.bitrate, "piece": PIECE, "have": s.have })
        };
        if let Err(e) = write(&self.at.with_extension("json"), v.to_string().as_bytes()) { log!("[songs] {}: not written down: {e}", self.id); }
    }

    /// All of it again: the file there is another one.
    fn begin_anew(&self) {
        let mut s = self.state();
        (s.about.size, s.about.file, s.url, s.step) = (0, String::new(), None, Step::Coming);
        s.have.clear();
        s.turn += 1;
    }

    fn said(&self) -> Value {
        let s = self.state();
        let have = (s.have.len() as u64 * PIECE).min(s.about.size);
        json!({
            "state": match s.step { Step::Held => "held", Step::Coming => "coming", Step::Waiting => "waiting", Step::Failed => "failed" },
            "have": have, "size": s.about.size, "kind": s.why.as_ref().map_or("", |w| w.kind.name()), "error": s.why.as_ref().map_or("", |w| &w.says),
            "lengthSec": s.about.len, "loudnessDb": s.about.loud, "bitrate": s.about.bitrate, "mime": s.about.mime,
        })
    }
}

/// What was written down about a song, when its file is still what that says.
fn noted(at: &Path) -> Option<(About, BTreeSet<u64>)> {
    let v: Value = serde_json::from_slice(&std::fs::read(at.with_extension("json")).ok()?).ok()?;
    let word = |k: &str| str(&v[k]).to_owned();
    let a = About { itag: word("itag"), track: word("track"), mime: word("mime"), file: word("file"), size: v["size"].as_u64()?, len: whole(&v["len"]), loud: v["loud"].as_f64(), bitrate: whole(&v["bitrate"]) };
    if a.size == 0 || a.itag.is_empty() || v["piece"] != PIECE || std::fs::metadata(at).ok()?.len() != a.size { return None; }
    let have = list(&v["have"]).iter().filter_map(Value::as_u64).filter(|n| *n < a.pieces()).collect();
    Some((a, have))
}

/// Nobody is asked before then: how often in a row it failed, and why.
#[derive(Default)]
struct Rest { until: Option<Instant>, times: u32, why: Option<Bad> }

pub struct Hold {
    folder: PathBuf,
    songs: Mutex<HashMap<String, Arc<Song>>>,
    /// what is wanted, in this order
    wish: Mutex<Vec<Arc<Song>>>,
    rest: Mutex<Rest>,
    bell: Notify,
    youtube: Arc<YouTube>,
    saver: Arc<Saver>,
}

fn open<T>(m: &Mutex<T>) -> MutexGuard<'_, T> { m.lock().unwrap_or_else(PoisonError::into_inner) }

fn quality(q: &str) -> &'static str { match q { "medium" => "medium", "low" => "low", "m4a" => "m4a", _ => "best" } }

impl Hold {
    pub fn new(folder: PathBuf, youtube: Arc<YouTube>, saver: Arc<Saver>) -> Arc<Self> {
        Arc::new(Self { folder, songs: Mutex::default(), wish: Mutex::default(), rest: Mutex::default(), bell: Notify::new(), youtube, saver })
    }

    fn song(&self, id: &str, q: &str) -> Arc<Song> {
        let q = quality(q);
        let mut all = open(&self.songs);
        // (one that nobody reads and nobody wants is read from the disk again when it is asked for)
        if all.len() > 100 { all.retain(|_, s| Arc::strong_count(s) > 1); }
        all.entry(format!("{id}.{q}")).or_insert_with(|| Arc::new(Song::open(&self.folder, id, q))).clone()
    }

    // ------------------------------------------------------------------ what is asked for

    /// {now, next, q}: what is wanted, in order. Whatever else was being fetched stops.
    pub async fn ahead(self: &Arc<Self>, b: &Value) -> Value {
        let folder = self.folder.clone();
        let room = tokio::task::spawn_blocking(move || room(&folder)).await.unwrap_or(u64::MAX);
        let mut ids: Vec<&str> = Vec::new();
        for id in std::iter::once(&b["now"]).chain(list(&b["next"])).map(str) { if is_video(id) && !ids.contains(&id) { ids.push(id); } }
        ids.truncate(if room < ROOM { 1 } else { AHEAD });
        let new: Vec<Arc<Song>> = ids.into_iter().filter(|id| self.saver.kept.song(id).is_none()).map(|id| self.song(id, str(&b["q"]))).collect();
        *open(&self.wish) = new;
        self.bell.notify_one();
        self.held()
    }

    pub fn held(&self) -> Value {
        let wish = open(&self.wish).clone();
        json!({ "songs": wish.iter().map(|s| (s.id.clone(), s.said())).collect::<serde_json::Map<_, _>>() })
    }

    /// A failure is forgotten, and the song tried anew.
    pub fn again(&self, id: &str) -> Value {
        for s in open(&self.songs).values().filter(|s| s.id == id) {
            let mut x = s.state();
            // (one that is coming goes on as it is)
            if matches!(x.step, Step::Waiting | Step::Failed) { (x.step, x.why, x.tried, x.after, x.url) = (Step::Coming, None, 0, None, None); x.not.clear(); }
        }
        self.bell.notify_one();
        json!({ "ok": true })
    }

    /// Someone asks for it now: what it waited for is tried at once. Err: that would be no use.
    fn nudge(&self, s: &Arc<Song>) -> Result<(), Bad> {
        {
            let mut r = open(&self.rest);
            // (the connection may be back; YouTube's refusal stands for as long as it stands)
            if r.why.as_ref().is_some_and(|w| w.kind == Kind::Offline) { r.until = None; }
            if r.until.is_some_and(|u| u > Instant::now()) { return Err(r.why.clone().unwrap_or_else(|| bad(Kind::Later, "YouTube refuses for now"))); }
        }
        let mut x = s.state();
        if let Some(w) = x.why.clone() {
            if w.kind == Kind::Gone { return Err(w); }
            if x.step == Step::Failed { x.tried = 0; }
            if x.step != Step::Held { (x.step, x.why, x.after) = (Step::Coming, None, None); }
        }
        Ok(())
    }

    /// Once its first piece is there: the song, what its file is, and which one. Waits for that, but not for ever.
    async fn begun(self: &Arc<Self>, id: &str, q: &str) -> Result<(Arc<Song>, About, u64), Bad> {
        let s = self.song(id, q);
        {
            let mut w = open(&self.wish);
            if !w.iter().any(|x| Arc::ptr_eq(x, &s)) { w.insert(0, s.clone()); w.truncate(AHEAD); }
        }
        self.nudge(&s)?;
        let mut news = s.news.subscribe();
        self.bell.notify_one();
        let until = tokio::time::Instant::now() + PATIENCE;
        loop {
            {
                let x = s.state();
                if x.about.size > 0 && !x.have.is_empty() { let (about, turn) = (x.about.clone(), x.turn); drop(x); return Ok((s, about, turn)); }
                if matches!(x.step, Step::Waiting | Step::Failed) { return Err(x.why.clone().unwrap_or_else(|| bad(Kind::Other, "Couldn't load this"))); }
            }
            if !matches!(tokio::time::timeout_at(until, news.changed()).await, Ok(Ok(()))) { return Err(bad(Kind::Offline, "YouTube took too long to answer. Try again.")); }
        }
    }

    /// Whether the song can be played now, and if not, why: {ok, …what `said` says} or {ok: false, kind, error}.
    pub async fn ready(self: &Arc<Self>, id: &str, q: &str) -> Value {
        if !is_video(id) { return json!({ "ok": false, "kind": Kind::Gone.name(), "error": "Couldn't find that page" }); }
        if self.saver.kept.song(id).is_some() { return json!({ "ok": true, "state": "held" }); }
        match self.begun(id, q).await {
            Ok((s, ..)) => { let mut v = s.said(); v["ok"] = true.into(); v }
            Err(w) => json!({ "ok": false, "kind": w.kind.name(), "error": w.says }),
        }
    }

    /// The song as a file, from the disk; what isn't there yet comes as it arrives.
    pub async fn send(self: &Arc<Self>, id: &str, q: &str, asked: Option<&str>) -> Answer {
        if !is_video(id) { return plain(StatusCode::NOT_FOUND); }
        if let Some((at, kind)) = self.saver.kept.song(id) && let Some(a) = crate::disk::send(&at, kind, asked).await { return a; }
        let (s, about, turn) = match self.begun(id, q).await {
            Ok(x) => x,
            Err(w) => return answer(w.kind.status(), json!({ "error": w.says, "kind": w.kind.name() }).to_string()),
        };
        // (used now: among the last to go)
        if let Ok(f) = std::fs::File::options().write(true).open(s.at.with_extension("json")) { let _ = f.set_modified(SystemTime::now()); }
        let Some((start, end)) = range(asked, about.size) else {
            let mut a = plain(StatusCode::RANGE_NOT_SATISFIABLE);
            if let Ok(v) = HeaderValue::from_str(&format!("bytes */{}", about.size)) { a.headers_mut().insert(CONTENT_RANGE, v); }
            return a;
        };
        let parts = futures_util::stream::unfold(Some((self.clone(), s, start)), move |x| async move {
            let (me, s, at) = x?;
            if at > end { return None; }
            match me.part(&s, turn, at, end).await {
                Ok(b) => { let at = at + b.len() as u64; Some((Ok(Frame::data(b.into())), Some((me, s, at)))) }
                // (cut short: the player asks again from there)
                Err(e) => Some((Err(e), None)),
            }
        });
        let mut a = Answer::new(flow(parts));
        let h = a.headers_mut();
        h.insert(CONTENT_TYPE, HeaderValue::from_static(about.kind()));
        h.insert(CONTENT_LENGTH, (end - start + 1).into());
        h.insert(ACCEPT_RANGES, HeaderValue::from_static("bytes"));
        if asked.is_some() {
            if let Ok(v) = HeaderValue::from_str(&format!("bytes {start}-{end}/{}", about.size)) { h.insert(CONTENT_RANGE, v); }
            *a.status_mut() = StatusCode::PARTIAL_CONTENT;
        }
        a
    }

    /// The bytes from `at` on, to the end of their piece, waited for when they aren't there.
    async fn part(self: &Arc<Self>, s: &Arc<Song>, turn: u64, at: u64, end: u64) -> Result<Vec<u8>, Box<dyn std::error::Error + Send + Sync>> {
        let n = at / PIECE;
        let mut news = s.news.subscribe();
        let until = tokio::time::Instant::now() + PATIENCE;
        loop {
            {
                let mut x = s.state();
                if x.turn != turn { return Err("the song's file is another one now".into()); }
                if x.have.contains(&n) { break; }
                if x.step == Step::Failed { return Err(x.why.as_ref().map_or_else(String::new, |w| w.says.clone()).into()); }
                x.asked = Some(n);
            }
            {
                let mut w = open(&self.wish);
                if !w.iter().any(|x| Arc::ptr_eq(x, s)) { w.push(s.clone()); }
            }
            self.bell.notify_one();
            tokio::time::timeout_at(until, news.changed()).await.map_err(|_| "the song doesn't come")??;
        }
        let much = ((n + 1) * PIECE).min(end + 1) - at;
        let mut f = tokio::fs::File::open(&s.at).await?;
        f.seek(SeekFrom::Start(at)).await?;
        let mut b = vec![0; much as usize];
        f.read_exact(&mut b).await?;
        Ok(b)
    }

    // ------------------------------------------------------------------ fetching

    /// The first that is wanted, isn't there and may be tried now; else until when there is nothing to do (None: until asked).
    fn first(&self) -> Result<Arc<Song>, Option<Instant>> {
        let now = Instant::now();
        if let Some(u) = open(&self.rest).until.filter(|u| *u > now) { return Err(Some(u)); }
        let mut soon: Option<Instant> = None;
        for s in open(&self.wish).iter() {
            let x = s.state();
            if matches!(x.step, Step::Held | Step::Failed) { continue; }
            match x.after.filter(|t| *t > now) { Some(t) => soon = Some(soon.map_or(t, |s| s.min(t))), None => { drop(x); return Ok(s.clone()); } }
        }
        Err(soon)
    }

    /// One piece after the other, for as long as the program runs.
    pub async fn run(self: Arc<Self>) {
        if let Err(e) = tokio::fs::create_dir_all(&self.folder).await { log!("[songs] no folder: {e}"); }
        self.make_room().await;
        loop {
            let s = match self.first() {
                Ok(s) => s,
                Err(Some(u)) => { tokio::select! { () = self.bell.notified() => {} () = tokio::time::sleep_until(u.into()) => {} } continue; }
                Err(None) => { self.bell.notified().await; continue; }
            };
            let done = {
                let work = self.one(&s);
                tokio::pin!(work);
                loop {
                    tokio::select! {
                        r = &mut work => break Some(r),
                        // something else is wanted first: this one is left as it is, and nobody waits for its piece
                        () = self.bell.notified() => if !self.first().is_ok_and(|f| Arc::ptr_eq(&f, &s)) { break None; },
                    }
                }
            };
            match done {
                Some(Ok(())) => {
                    *open(&self.rest) = Rest::default();
                    let whole = { let mut x = s.state(); (x.why, x.tried, x.after) = (None, 0, None); x.step == Step::Held };
                    if whole { self.make_room().await; }
                }
                Some(Err(w)) => self.failed(&s, w),
                None => {}
            }
            s.tell();
        }
    }

    fn failed(&self, s: &Song, w: Bad) {
        log!("[songs] {}: {} {}", s.id, w.kind.name(), w.says);
        let mut x = s.state();
        x.step = Step::Waiting;
        match w.kind {
            Kind::Gone => x.step = Step::Failed,
            Kind::Offline | Kind::Later => {
                let mut r = open(&self.rest);
                r.times = if r.why.as_ref().is_some_and(|b| b.kind == w.kind) { r.times + 1 } else { 1 };
                r.until = Some(Instant::now() + pause(w.kind, r.times));
                r.why = Some(w.clone());
            }
            Kind::Other => {
                x.tried += 1;
                if x.tried >= TRIES { x.step = Step::Failed; } else { x.after = Some(Instant::now() + Duration::from_secs(2 * u64::from(x.tried))); }
                x.url = None;
            }
        }
        x.why = Some(w);
    }

    /// One piece of a song, and before the first what it is and where.
    async fn one(&self, s: &Song) -> Result<(), Bad> {
        let (url, mut about) = { let x = s.state(); (x.url.clone(), x.about.clone()) };
        let url = match url {
            Some(u) => u,
            None => {
                let (a, u) = self.find(s, about).await?;
                about = a;
                let mut x = s.state();
                (x.about, x.url) = (about.clone(), Some(u.clone()));
                u
            }
        };
        let n = {
            let mut x = s.state();
            let n = if about.size == 0 { Some(0) } else { next_piece(about.pieces(), &x.have, x.asked) };
            let Some(n) = n else { x.step = Step::Held; return Ok(()) };
            n
        };
        let from = n * PIECE;
        let (b, all) = match self.saver.piece(&url, from, from + PIECE - 1).await {
            Ok(x) => x,
            Err(Cut::Failed(e)) => return Err(bad(meant(0, &e, self.youtube.turned_away()), e)),
            Err(Cut::Refused) => return self.move_on(s, &url, from).await,
        };
        if about.size > 0 && all != about.size { s.begin_anew(); return Err(bad(Kind::Other, "the song's file has changed")); }
        let disk = |e: std::io::Error| bad(Kind::Other, format!("it can't be written: {e}"));
        let mut f = tokio::fs::File::options().create(true).truncate(false).write(true).open(&s.at).await.map_err(disk)?;
        // (a full disk says so now)
        if about.size == 0 { f.set_len(all).await.map_err(disk)?; }
        f.seek(SeekFrom::Start(from)).await.map_err(disk)?;
        f.write_all(&b).await.map_err(disk)?;
        // (there before it is said to be there)
        f.sync_data().await.map_err(disk)?;
        let note = {
            let mut x = s.state();
            x.about.size = all;
            x.have.insert(n);
            x.moved = 0;
            if x.asked == Some(n) { x.asked = Some(n + 1); }
            let whole = x.have.len() as u64 == x.about.pieces();
            x.step = if whole { Step::Held } else { Step::Coming };
            whole || x.have.len() % NOTED == 1
        };
        if note { s.note(); }
        Ok(())
    }

    /// What the song's file is and where it is now; the one already begun when that is still there.
    async fn find(&self, s: &Song, begun: About) -> Result<(About, String), Bad> {
        let name = |u: &str| file_of(u).map(|f| f.join("/")).unwrap_or_default();
        let wrong = |says: String| bad(meant(0, &says, self.youtube.turned_away()), says);
        if begun.size > 0 {
            match self.youtube.stream(&s.id, &begun.itag, &begun.track).await {
                Ok(u) if !begun.file.is_empty() && name(&u) == begun.file => return Ok((begun, u)),
                Err(e) if matches!(meant(0, &e, self.youtube.turned_away()), Kind::Offline | Kind::Later) => return Err(wrong(e)),
                _ => s.begin_anew(),
            }
        }
        // (after a failure: not the answer that led there)
        if s.state().tried > 0 { self.youtube.forget(&s.id); }
        let (status, v) = self.youtube.read(&format!("/api/v1/videos/{}", s.id), "quick=1").await;
        if status != 200 {
            let says = Some(str(&v["error"])).filter(|e| !e.is_empty()).unwrap_or("YouTube didn't answer");
            return Err(bad(meant(status, says, self.youtube.turned_away()), says));
        }
        if yes(&v["liveNow"]) || yes(&v["isUpcoming"]) { return Err(bad(Kind::Gone, "A live stream can be saved when it is over")); }
        let not = s.state().not.clone();
        let mut a = pick(&v, &s.q, &not).or_else(|| pick(&v, &s.q, &[])).ok_or_else(|| bad(Kind::Other, "Nothing to play"))?;
        let u = self.youtube.stream(&s.id, &a.itag, &a.track).await.map_err(wrong)?;
        a.file = name(&u);
        Ok((a, u))
    }

    /// Refused from a byte on: the same file elsewhere, and when that is refused too, another kind of sound.
    async fn move_on(&self, s: &Song, url: &str, from: u64) -> Result<(), Bad> {
        let moved = { let mut x = s.state(); x.moved += 1; x.moved };
        if moved <= MOVES && let Some(u) = self.youtube.elsewhere(url, from).await {
            s.state().url = Some(u);
            return Ok(());
        }
        self.youtube.forget(&s.id);
        { let mut x = s.state(); let itag = x.about.itag.clone(); x.not.push(itag); x.moved = 0; }
        s.begin_anew();
        Err(bad(if self.youtube.turned_away() { Kind::Later } else { Kind::Other }, "YouTube refused the stream (403)"))
    }

    /// The longest unused go until the rest is small enough; never one that is wanted or being read.
    async fn make_room(&self) {
        let mine: Vec<PathBuf> = open(&self.songs).values().filter(|s| Arc::strong_count(s) > 1).map(|s| s.at.clone()).collect();
        let folder = self.folder.clone();
        let _ = tokio::task::spawn_blocking(move || {
            let mut all: Vec<(SystemTime, u64, PathBuf)> = std::fs::read_dir(&folder).into_iter().flatten().flatten().map(|f| f.path())
                .filter(|p| p.extension().is_some_and(|e| e == "sound"))
                .filter_map(|p| {
                    let size = std::fs::metadata(&p).ok()?.len();
                    // (without its note nobody knows what it is: first to go)
                    Some((std::fs::metadata(p.with_extension("json")).and_then(|m| m.modified()).unwrap_or(SystemTime::UNIX_EPOCH), size, p))
                }).collect();
            all.sort();
            let mut sum: u64 = all.iter().map(|x| x.1).sum();
            for (used, size, p) in all {
                if sum <= MOST && used != SystemTime::UNIX_EPOCH { break; }
                if mine.contains(&p) { continue; }
                let _ = std::fs::remove_file(p.with_extension("json"));
                if std::fs::remove_file(&p).is_ok() { sum -= size; }
            }
        }).await;
        // (what went from the disk is read anew when it is asked for)
        open(&self.songs).retain(|_, s| Arc::strong_count(s) > 1);
    }
}

/// How much is free on the disk a folder is on; the most there can be when that can't be told.
#[cfg(windows)]
fn room(folder: &Path) -> u64 {
    use std::os::windows::ffi::OsStrExt;
    #[link(name = "kernel32")]
    unsafe extern "system" { fn GetDiskFreeSpaceExW(folder: *const u16, free: *mut u64, all: *mut u64, all_free: *mut u64) -> i32; }
    let name: Vec<u16> = folder.as_os_str().encode_wide().chain([0]).collect();
    let (mut free, mut all, mut all_free) = (0, 0, 0);
    if unsafe { GetDiskFreeSpaceExW(name.as_ptr(), &raw mut free, &raw mut all, &raw mut all_free) } == 0 { u64::MAX } else { free }
}

#[cfg(not(windows))]
fn room(folder: &Path) -> u64 {
    let said = std::process::Command::new("df").arg("-Pk").arg(folder).output().map(|o| String::from_utf8_lossy(&o.stdout).into_owned()).unwrap_or_default();
    said.lines().last().and_then(|l| l.split_whitespace().nth(3)?.parse::<u64>().ok()).map_or(u64::MAX, |k| k.saturating_mul(1024))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn what_a_failure_means() {
        assert_eq!(meant(500, "No connection to YouTube (error sending request)", false), Kind::Offline);
        assert_eq!(meant(500, "YouTube answered 429", false), Kind::Later);
        assert_eq!(meant(403, "Sign in to confirm you’re not a bot", false), Kind::Later);
        assert_eq!(meant(404, "This video is unavailable", false), Kind::Gone);
        assert_eq!(meant(403, "Private video", false), Kind::Gone);
        assert_eq!(meant(403, "Private video", true), Kind::Later);
        assert_eq!(meant(500, "Something went wrong", false), Kind::Other);
    }

    #[test]
    fn it_waits_longer_each_time() {
        assert_eq!([1, 2, 3, 6, 40].map(|n| pause(Kind::Offline, n).as_secs()), [1, 2, 4, 30, 30]);
        assert_eq!([1, 2, 5, 40].map(|n| pause(Kind::Later, n).as_secs()), [60, 120, 900, 900]);
    }

    #[test]
    fn the_piece_that_is_waited_for_comes_first() {
        let have = BTreeSet::from([0, 1, 5]);
        assert_eq!(next_piece(8, &have, None), Some(2));
        assert_eq!(next_piece(8, &have, Some(5)), Some(6));
        assert_eq!(next_piece(8, &BTreeSet::from([0, 5, 6, 7]), Some(5)), Some(1));
        assert_eq!(next_piece(3, &BTreeSet::from([0, 1, 2]), Some(1)), None);
        assert_eq!(next_piece(3, &BTreeSet::new(), Some(9)), Some(0));
    }

    #[test]
    fn the_sound_that_fits() {
        let f = |itag: &str, kind: &str, rate: &str, track: &str| json!({ "itag": itag, "type": kind, "bitrate": rate, "url": "https://x", "audioTrack": { "id": track } });
        let v = json!({ "lengthSeconds": 200, "loudnessDb": -3.5, "adaptiveFormats": [
            f("140", "audio/mp4; codecs=\"mp4a.40.2\"", "129000", "en.4"), f("251", "audio/webm; codecs=\"opus\"", "150000", "en.4"),
            f("249", "audio/webm; codecs=\"opus\"", "50000", "en.4"), f("251", "audio/webm; codecs=\"opus\"", "160000", "ko.3"), f("137", "video/mp4", "4000000", ""),
        ] });
        let is = |q: &str, not: &[String]| pick(&v, q, not).map(|a| (a.itag, a.track));
        let own = |i: &str| Some((i.to_owned(), "en.4".to_owned()));
        assert_eq!([is("best", &[]), is("medium", &[]), is("low", &[]), is("m4a", &[])], [own("251"), own("140"), own("249"), own("140")]);
        assert_eq!(is("best", &["251".into(), "249".into()]), own("140"));
        assert_eq!(pick(&json!({}), "best", &[]), None);
    }

    #[test]
    fn a_song_goes_on_after_a_restart() {
        let dir = std::env::temp_dir().join(format!("th-hold-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let s = Song::open(&dir, "aaaaaaaaaaa", "best");
        {
            let mut x = s.state();
            x.about = About { itag: "251".into(), mime: "audio/webm".into(), file: "f".into(), size: PIECE * 2 + 5, ..About::default() };
            x.have = BTreeSet::from([0, 2]);
        }
        s.note();
        // its file isn't there: begun anew
        assert!(Song::open(&dir, "aaaaaaaaaaa", "best").state().have.is_empty());
        std::fs::File::create(&s.at).unwrap().set_len(PIECE * 2 + 5).unwrap();
        let again = Song::open(&dir, "aaaaaaaaaaa", "best");
        let now = { let x = again.state(); (x.step, x.have.len()) };
        assert_eq!(now, (Step::Coming, 2));
        again.state().have.insert(1);
        again.note();
        assert_eq!(Song::open(&dir, "aaaaaaaaaaa", "best").state().step, Step::Held);
        std::fs::write(s.at.with_extension("json"), b"{\"size\":").unwrap();
        assert_eq!(Song::open(&dir, "aaaaaaaaaaa", "best").state().step, Step::Coming);
        let _ = std::fs::remove_dir_all(&dir);
    }
}
