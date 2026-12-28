//! One format of a video as an ordinary file. Every piece SABR sends says where in YouTube's file it belongs, so what comes
//! is laid at its place and byte ranges are read from there, already while a piece is still arriving. A byte that isn't
//! there is fetched by a conversation of its own that starts at the moment that byte plays, so a jump far ahead doesn't
//! wait for what lies before it. server/sabr/sabr.mjs does the same for the server, on disk.
use std::collections::{BTreeMap, HashMap};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use std::time::Duration;

use bytes::Bytes;
use futures_util::StreamExt;
use futures_util::future::BoxFuture;
use tokio::sync::Notify;
use tokio::time::{Instant, sleep, timeout, timeout_at};

use crate::index::{self, Point};
use crate::log::log;
use crate::sabr::{Event, FormatId, Parts, Piece, PlayerState, Session, Setup, Tracks};

/// Fetched past what the player has read, at most: it may never want the rest.
const AHEAD: u64 = 24_000_000;
/// The same while only the file's header was asked for: the next wish may be anywhere.
const AHEAD_OF_HEAD: u64 = 1_000_000;
/// A byte this close ahead of where a conversation is comes from it.
const NEAR: u64 = 6_000_000;
/// Kept of one format, and of it behind the player.
const KEEP: u64 = 96_000_000;
const KEEP_BEHIND: u64 = 24_000_000;
/// Conversations of one format at a time: where the player is, and where it just was.
const RUNS: usize = 2;
/// Nobody reads on: the conversation ends.
const LEFT_ALONE: Duration = Duration::from_secs(30);
/// A connection that says nothing.
const SILENT: Duration = Duration::from_secs(10);
/// A wait this long says nothing about the line's speed: the server had nothing yet.
pub const HELD: Duration = Duration::from_secs(1);
/// A read waits as long as something comes, up to the second.
const WAIT_QUIET: Duration = Duration::from_secs(20);
const WAIT: Duration = Duration::from_secs(80);
/// Answers in a row with nothing for this file.
const BARREN: u32 = 20;
/// A conversation that has to be started again this seldom is a long one, not one that is refused.
pub const SELDOM: Duration = Duration::from_secs(600);
/// Tries in a row before the format counts as failed, and for how long it does (not long: the connection may be back).
const TRIES: u32 = 6;
const FAILED_FOR: Duration = Duration::from_secs(30);

/// A format, as the player answer lists it.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Format {
    pub id: FormatId,
    pub mime: String,
    pub sound: bool,
    /// the video's own language
    pub original: bool,
    pub hdr: bool,
    pub width: i32,
    pub height: i32,
    pub bitrate: u64,
    pub ms: i64,
    pub size: u64,
}

/// Why a conversation needs its start again.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Why { First, Aged, TurnedDown }

/// What a conversation starts from; `deliver` has it from the watch page.
pub trait Source: Send + Sync {
    /// `not`: the address the last one had
    fn setup(&self, video: &str, why: Why, not: &str) -> BoxFuture<'static, Result<Start, String>>;
    /// a token for the video; `refused`: YouTube turned the last one down
    fn token(&self, video: &str, refused: bool) -> BoxFuture<'static, Option<Vec<u8>>>;
}

#[derive(Clone, Debug)]
pub struct Start {
    pub setup: Setup,
    pub user_agent: String,
}

// ------------------------------------------------------------------ what is here of the file

/// Stretches of the file by their first byte; they never overlap.
#[derive(Default)]
struct Held { parts: BTreeMap<u64, Bytes>, size: u64 }

impl Held {
    fn at(&self, n: u64) -> Option<Bytes> {
        let (from, b) = self.parts.range(..=n).next_back()?;
        let skip = n - from;
        (skip < b.len() as u64).then(|| b.slice(skip as usize..))
    }

    /// Lays `b` at `at`, where nothing is yet. How much of it was new.
    fn put(&mut self, mut at: u64, mut b: Bytes) -> u64 {
        let mut new = 0;
        while !b.is_empty() {
            if let Some(there) = self.at(at) {
                let skip = there.len().min(b.len());
                at += skip as u64;
                b = b.slice(skip..);
                continue;
            }
            let room = self.parts.range(at..).next().map_or(u64::MAX, |(next, _)| next - at);
            let part = b.split_to(b.len().min(usize::try_from(room).unwrap_or(usize::MAX)));
            let len = part.len() as u64;
            // (a copy: what came shares its memory with everything else that came with it)
            self.parts.insert(at, Bytes::copy_from_slice(&part));
            self.size += len;
            new += len;
            at += len;
        }
        new
    }

    /// The first `n` bytes in one, when they are all here.
    fn start(&self, n: u64) -> Option<Vec<u8>> {
        let mut out = Vec::new();
        while (out.len() as u64) < n { out.extend_from_slice(&self.at(out.len() as u64)?); }
        Some(out)
    }

    /// Gives memory back: what lies furthest behind `mark` first, then what lies furthest ahead; never the header.
    fn trim(&mut self, head: u64, mark: u64) {
        while self.size > KEEP {
            let behind = self.parts.range(head..).next().map(|(at, _)| *at).filter(|at| at + KEEP_BEHIND < mark);
            let Some(at) = behind.or_else(|| self.parts.keys().next_back().copied().filter(|at| *at > mark + AHEAD)) else { return };
            if let Some(b) = self.parts.remove(&at) { self.size -= b.len() as u64; }
        }
    }
}

// ------------------------------------------------------------------ the file

/// A conversation going on: it brings the bytes from `from` on, and is at `head`.
struct Run { n: u64, from: u64, head: u64, mark: u64, used: Instant, stop: Arc<Notify> }

impl Run {
    fn covers(&self, at: u64) -> bool { at >= self.from && at < self.head + NEAR }
}

#[derive(Default)]
struct State {
    held: Held,
    /// where the header ends (0: not here yet), and the pieces after it
    head: u64,
    points: Vec<Point>,
    runs: Vec<Run>,
    /// the newest place read
    mark: u64,
    tries: u32,
    not_before: Option<Instant>,
    failed: Option<(Instant, String)>,
}

pub struct Track {
    pub video: String,
    pub format: Format,
    /// the thinnest format of the other kind, which goes with this one
    other: Option<FormatId>,
    http: reqwest::Client,
    source: Arc<dyn Source>,
    state: Mutex<State>,
    /// something came, or went wrong
    news: Notify,
    /// a reader went on
    onward: Notify,
    count: AtomicU64,
}

impl Track {
    pub fn new(video: &str, format: Format, other: Option<FormatId>, http: reqwest::Client, source: Arc<dyn Source>) -> Arc<Self> {
        Arc::new(Self { video: video.to_owned(), format, other, http, source, state: Mutex::default(), news: Notify::new(), onward: Notify::new(), count: AtomicU64::new(0) })
    }

    fn state(&self) -> MutexGuard<'_, State> { self.state.lock().unwrap_or_else(PoisonError::into_inner) }

    pub fn size_held(&self) -> u64 { self.state().held.size }

    /// Its conversations end; what is here can still be read.
    pub fn close(&self) {
        for r in self.state().runs.drain(..) { r.stop.notify_one(); }
    }

    /// What is here from byte `at` on, up to the next gap or the end of what came in one; waited for when it isn't.
    pub async fn read(self: &Arc<Self>, at: u64) -> Result<Bytes, String> {
        let last = Instant::now() + WAIT;
        loop {
            let news = self.news.notified();
            tokio::pin!(news);
            news.as_mut().enable();
            {
                let mut s = self.state();
                s.mark = at;
                if let Some(b) = s.held.at(at) {
                    let to = at + b.len() as u64;
                    if let Some(r) = s.runs.iter_mut().find(|r| r.covers(to)) {
                        r.mark = r.mark.max(to);
                        r.used = Instant::now();
                    }
                    drop(s);
                    self.onward.notify_waiters();
                    return Ok(b);
                }
                if let Some((when, why)) = &s.failed {
                    if when.elapsed() < FAILED_FOR { return Err(why.clone()); }
                    s.failed = None;
                    s.tries = 0;
                    s.not_before = None;
                }
                self.fetch(&mut s, at);
            }
            // the pause after a failed try ends without news
            let until = (Instant::now() + WAIT_QUIET).min(last);
            let pause = self.state().not_before.filter(|t| *t > Instant::now() && *t < until);
            if timeout_at(pause.unwrap_or(until), news).await.is_err() && pause.is_none() {
                return Err("nothing came".into());
            }
        }
    }

    /// Sees to it that byte `at` is on its way.
    fn fetch(self: &Arc<Self>, s: &mut State, at: u64) {
        let now = Instant::now();
        if let Some(r) = s.runs.iter_mut().find(|r| r.covers(at)) {
            r.mark = r.mark.max(at);
            r.used = now;
            self.onward.notify_waiters();
            return;
        }
        if s.not_before.is_some_and(|t| t > now) { return; }
        if s.runs.len() >= RUNS
            && let Some(old) = s.runs.iter().enumerate().min_by_key(|(_, r)| r.used).map(|(i, _)| i)
        {
            s.runs.remove(old).stop.notify_one();
        }
        let n = self.count.fetch_add(1, Ordering::Relaxed);
        let stop = Arc::new(Notify::new());
        s.runs.push(Run { n, from: at, head: at, mark: at, used: now, stop: stop.clone() });
        let me = self.clone();
        tokio::spawn(async move {
            let r = tokio::select! {
                r = Talk::new(&me, n, at).run() => r,
                () = stop.notified() => Ok(()),
            };
            me.ended(n, r);
        });
    }

    fn ended(&self, n: u64, r: Result<(), String>) {
        let mut s = self.state();
        // one that was replaced says nothing about the format
        let Some(i) = s.runs.iter().position(|r| r.n == n) else { return };
        s.runs.remove(i);
        if let Err(why) = r {
            log!("[sabr] {} {}: {why}", self.video, self.format.id.itag);
            s.tries += 1;
            s.not_before = Some(Instant::now() + Duration::from_secs(1 << s.tries.min(5)));
            if s.tries >= TRIES { s.failed = Some((Instant::now(), why)); }
        }
        drop(s);
        self.news.notify_waiters();
    }

    /// The moment to ask for so that the piece with byte `at` comes first: the middle of that piece.
    fn moment(&self, s: &State, at: u64) -> i64 {
        if at < s.head || (s.points.is_empty() && at == 0) { return 0; }
        let after = s.points.partition_point(|p| p.at <= at);
        if after > 0 {
            let from = s.points[after - 1].ms;
            let to = s.points.get(after).map_or(self.format.ms.max(from), |p| p.ms);
            return from + (to - from) / 2;
        }
        if !s.points.is_empty() { return 0; }
        // no index: by the bitrate, a little early
        (i128::from(self.format.ms) * i128::from(at) / i128::from(self.format.size.max(1))) as i64 - 2000
    }
}

// ------------------------------------------------------------------ a conversation

/// The same format: its version isn't always said.
fn is(a: &FormatId, b: &FormatId) -> bool { a.itag == b.itag && a.xtags == b.xtags && (a.lmt == b.lmt || a.lmt == 0) }

/// One question of a conversation.
pub async fn post(http: &reqwest::Client, url: String, body: Vec<u8>, user_agent: &str) -> Result<reqwest::Response, String> {
    let r = http.post(url)
        .header("User-Agent", user_agent)
        .header("Content-Type", "application/x-protobuf")
        .header("Accept-Encoding", "identity")
        .header("Origin", "https://www.youtube.com")
        .header("Referer", "https://www.youtube.com/")
        .body(body);
    timeout(2 * SILENT, r.send()).await.map_err(|_| "no answer")?.map_err(|e| e.without_url().to_string())
}

/// How an answer ended.
enum Next { Go, Done, Again(Why) }

struct Talk<'a> {
    track: &'a Arc<Track>,
    n: u64,
    /// the byte it was started for
    from: u64,
    /// milliseconds earlier than `from` plays, after a start that came too late
    early: i64,
    session: Option<Session>,
    /// where it was started (the server may have sent it elsewhere since)
    address: String,
    user_agent: String,
    position: i64,
    /// pieces coming in for this file: where their next byte goes
    open: HashMap<u64, u64>,
    /// bytes in a row that were here already
    known: u64,
    any: bool,
    /// the index was here when the moment was worked out
    exact: bool,
    /// the format as the server names it
    id: FormatId,
    token: Option<BoxFuture<'static, Option<Vec<u8>>>>,
    refused: u32,
}

impl<'a> Talk<'a> {
    fn new(track: &'a Arc<Track>, n: u64, from: u64) -> Self {
        Self { track, n, from, early: 0, session: None, address: String::new(), user_agent: String::new(), position: 0, open: HashMap::new(), known: 0, any: false, exact: false, id: track.format.id.clone(), token: None, refused: 0 }
    }

    /// Until the file's end, or nobody reads on.
    async fn run(mut self) -> Result<(), String> {
        let (mut barren, mut lost, mut again, mut since) = (0, 0, 0, Instant::now());
        self.start(Why::First).await?;
        loop {
            if !Self::wanted(self.track, self.n).await { return Ok(()); }
            let Some(session) = &self.session else { return Err("no conversation".into()) };
            let pause = session.policy.backoff_ms.clamp(0, 10_000) as u64;
            if pause > 0 { sleep(Duration::from_millis(pause)).await; }
            let before = self.track.state().held.size;
            let r = self.ask().await;
            // (trimming can make it smaller: anything but the same is news)
            if self.track.state().held.size == before { barren += 1 } else { barren = 0 }
            if barren > BARREN { return Err("nothing for this format".into()); }
            match r {
                Ok(Next::Done) => return Ok(()),
                Ok(Next::Go) => lost = 0,
                Ok(Next::Again(why)) => {
                    // (now and then is how it goes in a stream of many hours)
                    if since.elapsed() > SELDOM { again = 0; }
                    (again, since) = (again + 1, Instant::now());
                    if again > 4 { return Err("YouTube turned it down".into()); }
                    self.start(why).await?;
                }
                // a line that dropped: the same again, going on inside the piece it broke off in
                Err(e) => {
                    lost += 1;
                    if lost > 5 { return Err(e); }
                    if let Some(s) = &mut self.session { s.aborted(); }
                    sleep(Duration::from_millis(400 << lost)).await;
                }
            }
        }
    }

    /// A conversation from where this one is.
    async fn start(&mut self, why: Why) -> Result<(), String> {
        let t = self.track;
        let Start { setup, user_agent } = t.source.setup(&t.video, why, &self.address).await?;
        self.address.clone_from(&setup.url);
        let mut s = Session::new(setup);
        let (mine, other_ids) = (vec![t.format.id.clone()], t.other.iter().cloned().collect());
        (s.audio, s.video) = if t.format.sound { (mine, other_ids) } else { (other_ids, mine) };
        if s.setup.po_token.is_empty() && self.token.is_none() { self.token = Some(t.source.token(&t.video, false)); }
        self.session = Some(s);
        self.user_agent = user_agent;
        self.open.clear();
        self.position = {
            let s = t.state();
            self.exact = !s.points.is_empty();
            let head = s.runs.iter().find(|r| r.n == self.n).map_or(self.from, |r| r.head);
            (t.moment(&s, head) - self.early).max(0)
        };
        Ok(())
    }

    /// Waits while enough is here ahead of the reader of conversation `n`. False: nobody has read on for a while.
    async fn wanted(t: &Track, n: u64) -> bool {
        loop {
            let onward = t.onward.notified();
            tokio::pin!(onward);
            onward.as_mut().enable();
            let left = {
                let s = t.state();
                let Some(r) = s.runs.iter().find(|r| r.n == n) else { return false };
                let ahead = if s.head == 0 || r.mark <= s.head { AHEAD_OF_HEAD } else { AHEAD };
                if r.head <= r.mark.saturating_add(ahead) { return true; }
                r.used + LEFT_ALONE
            };
            if timeout_at(left, onward).await.is_err() { return false; }
        }
    }

    async fn ask(&mut self) -> Result<Next, String> {
        let t = self.track;
        let f = &t.format;
        // a token that got ready meanwhile goes along
        if let Some(token) = &mut self.token
            && let Ok(got) = timeout(Duration::ZERO, token).await
        {
            self.token = None;
            if let (Some(got), Some(s)) = (got, &mut self.session) { s.setup.po_token = got; }
        }
        let Some(session) = &mut self.session else { return Err("no conversation".into()) };
        let state = PlayerState {
            position_ms: self.position,
            viewport: if f.sound { (640, 360) } else { (f.width, f.height) },
            hdr: f.hdr,
            // sound alone is always answered from the start of the file: its thinnest picture goes with it, and is dropped
            tracks: if !f.sound { Tracks::Picture } else if t.other.is_some() { Tracks::Both } else { Tracks::Sound },
            height: if f.sound { 0 } else { f.height },
            deny: PlayerState::default().deny.into_iter().filter(|i| *i != f.id.itag).collect(),
            ..PlayerState::default()
        };
        let (url, body) = (session.url(), session.request(&state));
        let mut took = Duration::ZERO;
        let r = post(&t.http, url, body, &self.user_agent).await?;
        match r.status().as_u16() {
            200..=299 => {}
            403 => return Ok(Next::Again(Why::TurnedDown)),
            n => return Err(format!("YouTube answered {n}")),
        }
        session.begin();
        self.open.clear();
        let mut parts = Parts::default();
        let mut stream = r.bytes_stream();
        loop {
            let asked = Instant::now();
            let Some(b) = timeout(SILENT, stream.next()).await.map_err(|_| "the answer stopped")? else { break };
            took += Some(asked.elapsed()).filter(|t| *t < HELD).unwrap_or_default();
            parts.push(&b.map_err(|e| e.without_url().to_string())?);
            while let Some((kind, p)) = parts.next() {
                let Some(e) = self.session.as_mut().and_then(|s| s.part(kind, &p)) else { continue };
                match self.hear(e).await? {
                    Next::Go => {}
                    end => return Ok(end),
                }
            }
            // no further than the reader needs: the answer waits on the line
            if !Self::wanted(t, self.n).await { return Ok(Next::Done); }
        }
        let Some(session) = &mut self.session else { return Err("no conversation".into()) };
        session.finish(took);
        if let Some((_, to)) = session.run_of(&self.id) { self.position = self.position.max(to); }
        let end = t.state().runs.iter().any(|r| r.n == self.n && r.head >= f.size);
        Ok(if end { Next::Done } else { Next::Go })
    }

    async fn hear(&mut self, e: Event) -> Result<Next, String> {
        let t = self.track;
        match e {
            Event::Piece(n, p) if is(&p.id, &t.format.id) => return self.piece(n, &p),
            Event::Bytes(n, b) => {
                let Some(at) = self.open.get_mut(&n) else { return Ok(Next::Go) };
                let (from, len) = (*at, b.len() as u64);
                *at += len;
                let mut s = t.state();
                let new = s.held.put(from, b);
                s.tries = 0;
                let (head, mark) = (s.head, s.mark);
                if head > 0 {
                    s.held.trim(head, mark);
                    if let Some(r) = s.runs.iter_mut().find(|r| r.n == self.n) { r.head = r.head.max(from + len); }
                }
                drop(s);
                if new > 0 { t.news.notify_waiters(); }
                // it caught up with what was here already: nothing new to come from it
                self.known = if new > 0 { 0 } else { self.known + len };
                if self.known > NEAR { return Ok(Next::Done); }
            }
            Event::Whole(n) => {
                let Some(end) = self.open.remove(&n) else { return Ok(Next::Go) };
                let mut s = t.state();
                if s.head == 0 && let Some(b) = s.held.start(end) {
                    // the header is the first piece that is whole
                    s.head = end;
                    s.points = index::points(&b).unwrap_or_default();
                }
            }
            // 1: the token is good; 2: wanted soon (what comes still plays); 3: nothing more without a good one
            Event::Protection(3) => {
                let refused = self.token.is_none() && self.session.as_ref().is_some_and(|s| !s.setup.po_token.is_empty());
                if refused { self.refused += 1; }
                if self.refused > 3 { return Err("the token was turned down".into()); }
                let wait = self.token.take().filter(|_| !refused).unwrap_or_else(|| t.source.token(&t.video, refused));
                let token = wait.await.ok_or("no token")?;
                if let Some(s) = &mut self.session { s.setup.po_token = token; }
            }
            Event::Protection(2) if self.token.is_none() && self.session.as_ref().is_some_and(|s| s.setup.po_token.is_empty()) => {
                self.token = Some(t.source.token(&t.video, false));
            }
            Event::Reload => return Ok(Next::Again(Why::Aged)),
            Event::Error(what, code) => {
                log!("[sabr] {} {}: {what} ({code})", t.video, t.format.id.itag);
                return Ok(Next::Again(Why::Aged));
            }
            _ => {}
        }
        Ok(Next::Go)
    }

    /// One of this file's pieces starts: where its bytes go.
    fn piece(&mut self, n: u64, p: &Piece) -> Result<Next, String> {
        if p.compression > 1 { return Err("a packed piece".into()); }
        let s = self.track.state();
        let place = if p.init {
            0
        } else if p.place > 0 {
            p.place
        } else {
            // some videos' pieces don't say: the file's index does, by the piece's number
            match usize::try_from(p.number - 1).ok().and_then(|i| s.points.get(i)) { Some(x) => x.at, None => return Ok(Next::Go) }
        };
        let (head, wanted, index) = (s.head, self.from.max(s.head), !s.points.is_empty());
        drop(s);
        self.id = p.id.clone();
        if !p.init && !self.any {
            self.any = true;
            // the first one lies after the byte it is for (the time was guessed): again, by the index that came with
            // it, or earlier
            if place > wanted && head > 0 && self.early < 1_000_000 {
                self.any = false;
                if self.exact || !index { self.early = if self.early == 0 { 20_000 } else { self.early * 3 }; }
                return Ok(Next::Again(Why::First));
            }
        }
        self.open.insert(n, place + p.got);
        Ok(Next::Go)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::index::tests::mp4;
    use crate::sabr::pb::{W, fields, get};
    use crate::sabr::part;
    use crate::sabr::tests::ump;
    use tokio::io::{AsyncReadExt, AsyncWriteExt};

    #[test]
    fn stretches_never_overlap() {
        let mut h = Held::default();
        assert_eq!(h.put(10, Bytes::from_static(b"klm")), 3);
        assert_eq!(h.put(8, Bytes::from_static(b"ijKLMnop")), 5);
        assert_eq!(h.size, 8);
        let mut all = Vec::new();
        while let Some(b) = h.at(8 + all.len() as u64) { all.extend_from_slice(&b); }
        assert_eq!(all, b"ijklmnop");
        assert_eq!(h.at(7), None);
        assert_eq!(h.at(16), None);
        assert_eq!(h.start(3), None);
    }

    #[test]
    fn the_header_stays_when_memory_runs_short() {
        let mut h = Held::default();
        h.put(0, Bytes::from_static(b"head"));
        for i in 0..30u64 { h.put(4 + i * 5_000_000, Bytes::from(vec![0; 5_000_000])); }
        h.trim(4, 140_000_000);
        assert!(h.size <= KEEP);
        assert!(h.at(0).is_some() && h.at(140_000_000).is_some() && h.at(4).is_none());
    }

    const PIECE: usize = 2000;

    fn file() -> Vec<u8> {
        let head = mp4(&[(PIECE as u32, 5000); 20]);
        let media = (0..20 * PIECE).map(|i| (i / PIECE) as u8);
        head.iter().copied().chain(media).collect()
    }

    fn format() -> Format {
        Format { id: FormatId { itag: 137, lmt: 5, xtags: String::new() }, mime: "video/mp4".into(), width: 1920, height: 1080, ms: 100_000, size: file().len() as u64, ..Format::default() }
    }

    fn piece(number: Option<usize>, half: bool) -> Vec<u8> {
        let head = file().len() - 20 * PIECE;
        let (from, to) = number.map_or((0, head), |n| (head + n * PIECE, head + (n + 1) * PIECE));
        let mut h = W::default();
        h.int(1, 3);
        h.int(6, from as i64);
        h.bool(8, number.is_none());
        h.int(9, number.map_or(0, |n| n as i64 + 1));
        h.int(11, number.unwrap_or(0) as i64 * 5000);
        h.int(12, 5000);
        h.msg(13, |f| { f.int(1, 137); f.int(2, 5); });
        let end = if half { from + (to - from) / 2 } else { to };
        let mut out = ump(part::MEDIA_HEADER, &h.0);
        out.extend(ump(part::MEDIA, &[&[3u8][..], &file()[from..end]].concat()));
        if !half { out.extend(ump(part::MEDIA_END, &[3])); }
        out
    }

    /// A YouTube that answers with the piece playing at the moment asked for, and the one after it.
    struct Fake { url: String, tokens: AtomicU64 }

    impl Source for Fake {
        fn setup(&self, _: &str, _: Why, _: &str) -> BoxFuture<'static, Result<Start, String>> {
            let setup = Setup { url: self.url.clone(), ..Setup::default() };
            Box::pin(async move { Ok(Start { setup, user_agent: "test".into() }) })
        }
        fn token(&self, _: &str, _: bool) -> BoxFuture<'static, Option<Vec<u8>>> {
            let n = self.tokens.fetch_add(1, Ordering::SeqCst) as u8;
            Box::pin(async move { Some(vec![n + 1]) })
        }
    }

    async fn youtube(want_token: Option<u8>, asked: Arc<Mutex<Vec<i64>>>) -> Arc<Fake> {
        let on = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let url = format!("http://{}/v?x=1", on.local_addr().unwrap());
        tokio::spawn(async move {
            // (each by itself: a conversation that is stopped leaves its connection without a question)
            loop {
                let (mut socket, _) = on.accept().await.unwrap();
                let asked = asked.clone();
                tokio::spawn(async move {
                    let mut got = Vec::new();
                    let body = loop {
                        let mut b = [0; 4096];
                        let Ok(n @ 1..) = socket.read(&mut b).await else { return };
                        got.extend_from_slice(&b[..n]);
                        let Some(i) = got.windows(4).position(|w| w == b"\r\n\r\n") else { continue };
                        let head = String::from_utf8_lossy(&got[..i]).to_lowercase();
                        let len: usize = head.split("content-length: ").nth(1).unwrap().split("\r\n").next().unwrap().parse().unwrap();
                        if got.len() >= i + 4 + len { break got[i + 4..i + 4 + len].to_vec(); }
                    };
                    let f = fields(&body);
                    let ms = get(&fields(get(&f, 1).unwrap().bytes()), 28).unwrap().int();
                    let token = get(&fields(get(&f, 19).unwrap().bytes()), 2).map(|t| t.bytes().to_vec());
                    asked.lock().unwrap().push(ms);
                    let at = (ms / 5000) as usize;
                    let answer = if want_token.is_some_and(|w| token != Some(vec![w])) {
                        ump(part::STREAM_PROTECTION_STATUS, &[8, 3])
                    } else {
                        (at..(at + 2).min(20)).fold(piece(None, false), |a, n| [a, piece(Some(n), false)].concat())
                    };
                    let head = format!("HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n", answer.len());
                    let _ = socket.write_all(&[head.as_bytes(), &answer].concat()).await;
                });
            }
        });
        Arc::new(Fake { url, tokens: AtomicU64::new(0) })
    }

    async fn all(t: &Arc<Track>, from: usize, to: usize) -> Vec<u8> {
        let mut out = Vec::new();
        while out.len() < to - from { out.extend_from_slice(&t.read((from + out.len()) as u64).await.unwrap()); }
        out.truncate(to - from);
        out
    }

    #[tokio::test]
    async fn the_whole_file_as_it_is() {
        let t = Track::new("v", format(), None, reqwest::Client::new(), youtube(None, Arc::default()).await);
        assert_eq!(all(&t, 0, file().len()).await, file());
    }

    #[tokio::test]
    async fn a_jump_asks_for_the_moment_that_byte_plays() {
        let asked = Arc::new(Mutex::new(Vec::new()));
        let t = Track::new("v", Format { size: 1 << 40, ..format() }, None, reqwest::Client::new(), youtube(None, asked.clone()).await);
        let head = file().len() - 20 * PIECE;
        all(&t, 0, head).await;
        t.close();                                // as if it had been far away
        // (near in bytes in this small file: a new conversation all the same, the other one is gone)
        t.state().held.parts.retain(|at, _| *at < head as u64);
        let from = head + 12 * PIECE + 7;
        assert_eq!(all(&t, from, from + 100).await, vec![12; 100]);
        assert!(asked.lock().unwrap().contains(&62_500));
    }

    #[tokio::test]
    async fn a_token_turned_down_is_replaced() {
        let y = youtube(Some(2), Arc::default()).await;
        let t = Track::new("v", format(), None, reqwest::Client::new(), y.clone());
        let head = file().len() - 20 * PIECE;
        assert_eq!(all(&t, head, head + 10).await, vec![0; 10]);
        assert_eq!(y.tokens.load(Ordering::SeqCst), 2);
    }

    #[test]
    fn half_a_piece_can_be_read_already() {
        let head = file().len() - 20 * PIECE;
        let mut parts = Parts::default();
        parts.push(&piece(Some(0), true));
        let mut s = Session::new(Setup::default());
        let mut h = Held::default();
        let mut at = 0;
        while let Some((k, p)) = parts.next() {
            match s.part(k, &p) {
                Some(Event::Piece(_, p)) => at = p.place,
                Some(Event::Bytes(_, b)) => { h.put(at, b); }
                _ => {}
            }
        }
        assert_eq!(h.at(head as u64).unwrap().len(), PIECE / 2);
    }
}
