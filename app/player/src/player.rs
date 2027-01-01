//! A player: the sound device and the clock, which stay, and a session per video opened, with its reading,
//! decoding and watching threads.

use crate::audio::{audio_loop, AudioOut};
use crate::dsp::SoundParams;
use crate::ff::{sys, Params};
use crate::input::{read_loop, Control, Input, Route};
use crate::picture::{Picture, PictureParams};
use crate::planes::Planes;
use crate::queue::{FrameQueue, Limits, PacketQueue, VFrame};
use crate::video::{display_aspect, planes_of, video_loop, Scaler};
use std::ffi::c_void;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::thread::JoinHandle;
use std::time::{Duration, Instant};

// ------------------------------------------------------------------ the clock

struct C {
    base: f64,
    at: Instant,
    running: bool,
    speed: f64,
    /// the sound device drives it; otherwise it runs on its own
    audio: bool,
}

pub struct Clock(Mutex<C>);

impl Clock {
    pub fn new() -> Self { Clock(Mutex::new(C { base: 0.0, at: Instant::now(), running: false, speed: 1.0, audio: false })) }

    fn now_of(c: &C) -> f64 {
        if !c.running { return c.base; }
        let e = c.at.elapsed().as_secs_f64();
        // the device stopped calling: time doesn't run on past what it played
        let e = if c.audio { e.min(0.25) } else { e };
        c.base + e * c.speed
    }

    pub fn now(&self) -> f64 { Self::now_of(&self.0.lock().unwrap()) }
    pub fn running(&self) -> bool { self.0.lock().unwrap().running }
    /// seconds from now until it is [t]; None while it stands still
    pub fn until(&self, t: f64) -> Option<f64> {
        let c = self.0.lock().unwrap();
        c.running.then(|| (t - Self::now_of(&c)) / c.speed.max(0.01))
    }
    pub fn audio(&self) -> bool { self.0.lock().unwrap().audio }

    pub fn set(&self, t: f64, running: bool) {
        let mut c = self.0.lock().unwrap();
        c.base = t;
        c.at = Instant::now();
        c.running = running;
    }

    pub fn set_audio(&self, audio: bool) {
        let mut c = self.0.lock().unwrap();
        if c.audio == audio { return; }
        c.base = Self::now_of(&c);
        c.at = Instant::now();
        c.audio = audio;
    }

    pub fn pause(&self) {
        let mut c = self.0.lock().unwrap();
        c.base = Self::now_of(&c);
        c.at = Instant::now();
        c.running = false;
    }

    pub fn resume(&self) {
        let mut c = self.0.lock().unwrap();
        if c.running { return; }
        c.at = Instant::now();
        c.running = true;
    }

    pub fn set_speed(&self, s: f64) {
        let mut c = self.0.lock().unwrap();
        c.base = Self::now_of(&c);
        c.at = Instant::now();
        c.speed = s;
    }

    /// the device is playing the sample of time [pts]
    pub fn audio_tick(&self, pts: f64, tempo: f64) {
        let mut c = self.0.lock().unwrap();
        if !c.audio { return; }
        // the device asks now a little early, now a little late: followed gently, so the pictures come evenly
        let off = pts - Self::now_of(&c);
        c.base = if c.running && c.speed == tempo && off.abs() < 0.04 { pts - off * 0.9 } else { pts };
        c.at = Instant::now();
        c.speed = tempo;
        c.running = true;
    }

    /// the device has nothing to play
    pub fn audio_stall(&self) {
        let mut c = self.0.lock().unwrap();
        if !c.audio || !c.running { return; }
        c.base = Self::now_of(&c);
        c.at = Instant::now();
        c.running = false;
    }
}

// ------------------------------------------------------------------ what the app sets

#[derive(Clone)]
pub struct Tune {
    pub speed: f64,
    /// semitones
    pub pitch: f64,
    pub sound: SoundParams,
    pub ver: u64,
}

pub type WakeFn = extern "C" fn(*mut c_void);

pub struct Shared {
    pub tune: Mutex<Tune>,
    /// seconds read ahead, bytes at most per stream
    pub limits: Mutex<(f64, usize)>,
    pub hw: AtomicBool,
    pub looping: AtomicBool,
    pub light: AtomicBool,
    pub wake: Mutex<Option<(WakeFn, usize)>>,
    gens: AtomicU64,
}

impl Shared {
    fn next_gen(&self) -> u64 { self.gens.fetch_add(1, Ordering::Relaxed) + 1 }
    pub fn wake(&self) {
        let w = *self.wake.lock().unwrap();
        if let Some((f, ud)) = w { f(ud as *mut c_void); }
    }
}

// ------------------------------------------------------------------ a session

#[derive(Clone, Default)]
pub struct Info {
    pub opened: bool,
    pub duration: f64,
    pub t0: f64,
    pub width: i32,
    pub height: i32,
    pub dar: f32,
    pub has_video: bool,
    pub has_audio: bool,
    pub live: bool,
}

pub struct Session {
    pub abort: Arc<AtomicBool>,
    gen: AtomicU64,
    want: Mutex<(u64, f64)>,
    /// a place asked for while the video still opens: it starts there
    wish: Mutex<Option<f64>>,
    /// one seek at a time: the app's thread asks for them, the watching thread (a loop) and the decoder too
    seeking: Mutex<()>,
    /// why the bytes don't come, while they don't: said once what was read ahead has been played
    trouble: Mutex<Option<String>>,
    pub vq: Arc<PacketQueue>,
    pub aq: Arc<PacketQueue>,
    pub frames: FrameQueue,
    pub out: Arc<AudioOut>,
    pub clock: Arc<Clock>,
    shared: Arc<Shared>,
    pub info: Mutex<Info>,
    pub error: Mutex<Option<String>>,
    vdone: AtomicU64,
    adone: AtomicU64,
    pub ended: AtomicBool,
    pub paused: AtomicBool,
    pub need_first: AtomicBool,
    /// somebody moved it there by hand: what is passed on a long way is shown
    pub by_hand: AtomicBool,
    /// when it was last sent somewhere
    sent: Mutex<Instant>,
    pub first_frame: AtomicBool,
    /// looked at picture by picture since it was paused: the sound waits at an earlier place
    stepped: AtomicBool,
    /// pictures decoded too late to show, and whether the graphics card decodes
    pub late: AtomicU64,
    pub hw_on: AtomicBool,
    threads: Mutex<Vec<JoinHandle<()>>>,
}

impl Control for Session {
    fn aborted(&self) -> bool { self.abort.load(Ordering::Relaxed) }
    fn seek_wanted(&self) -> (u64, f64) { *self.want.lock().unwrap() }
    fn limits(&self) -> Limits {
        let (secs, bytes) = *self.shared.limits.lock().unwrap();
        Limits { max_secs: secs, max_bytes: bytes }
    }
    fn trouble(&self, why: Option<String>) { *self.trouble.lock().unwrap() = why; }
}

impl Session {
    pub fn gen(&self) -> u64 { self.gen.load(Ordering::Relaxed) }
    pub fn aborted(&self) -> bool { self.abort.load(Ordering::Relaxed) }
    pub fn clock_running(&self) -> bool { self.clock.running() }
    pub fn clock_now(&self) -> f64 { self.clock.now() }
    pub fn wake(&self) { self.shared.wake(); }
    pub fn tune(&self) -> Tune { self.shared.tune.lock().unwrap().clone() }
    pub fn fail(&self, e: &str) {
        let mut er = self.error.lock().unwrap();
        if er.is_none() { *er = Some(e.to_string()); }
        drop(er);
        self.wake();
    }
    pub fn video_done(&self, g: u64) { self.vdone.store(g, Ordering::Relaxed); }
    pub fn audio_done(&self, g: u64) { self.adone.store(g, Ordering::Relaxed); }
    /// the sound couldn't be decoded: the picture keeps its own time
    pub fn no_sound(&self) {
        self.info.lock().unwrap().has_audio = false;
        self.clock.set_audio(false);
    }

    fn spawn(self: &Arc<Self>, name: &str, f: impl FnOnce() + Send + 'static) {
        if let Ok(h) = std::thread::Builder::new().name(name.into()).spawn(f) { self.threads.lock().unwrap().push(h); }
    }

    /// to [rel] seconds from the start
    pub fn seek(&self, rel: f64) {
        let mut wish = self.wish.lock().unwrap();
        let info = self.info.lock().unwrap().clone();
        if !info.opened { *wish = Some(rel); self.clock.set(rel.max(0.0), false); return; }
        drop(wish);
        let mut t = rel.max(0.0);
        if info.duration > 0.0 { t = t.min((info.duration - 0.05).max(0.0)); }
        let t = t + info.t0;
        let _one = self.seeking.lock().unwrap();
        let g = self.shared.next_gen();
        self.gen.store(g, Ordering::Relaxed);
        let (v, a) = (info.has_video, info.has_audio);
        *self.sent.lock().unwrap() = Instant::now();
        // (everything that takes the new pictures and sounds is ready before the first of them can come)
        self.out.clear(g, v && a);
        self.frames.clear(g);
        self.clock.set(t, false);
        self.clock.set_audio(info.has_audio && !self.out.failed.load(Ordering::Relaxed));
        self.ended.store(false, Ordering::Relaxed);
        self.stepped.store(false, Ordering::Relaxed);
        self.need_first.store(true, Ordering::Relaxed);
        // (the bytes that didn't come were the old place's: this one is asked for first)
        *self.trouble.lock().unwrap() = None;
        // what is here already is played again without reading anything
        let here = (!v || self.vq.covers(t)) && (!a || self.aq.covers(t)) && (!v || self.vq.again(g, t)) && (!a || self.aq.again(g, t));
        if !here {
            // the queues first: they turn away what is still read for the old place, until the reader has seen the new one
            self.vq.flush(g, t);
            self.aq.flush(g, t);
            *self.want.lock().unwrap() = (g, t);
        }
    }

    /// the picture of the place asked for is on screen: a word about it when that took long
    fn arrived(&self) {
        let sent = *self.sent.lock().unwrap();
        let took = sent.elapsed().as_millis();
        if took < SLOW_MS && std::env::var_os("TUBEHAUS_TELL").is_none() { return; }
        let t = self.pos();
        let i = self.info.lock().unwrap().clone();
        let bytes = self.vq.came().and_then(|c| c.checked_duration_since(sent)).map_or(0, |d| d.as_millis());
        tell(format!("[player] {took} ms to the picture at {t:.0} s: {bytes} ms for its bytes; {}x{}, {}", i.width, i.height, if self.hw_on.load(Ordering::Relaxed) { "graphics card" } else { "processor" }));
    }

    /// the place it is at, decoded anew
    pub fn seek_here(&self) { self.seek(self.pos()); }

    /// a picture is due (or the first one is there)
    pub fn due(&self) -> bool {
        self.frames.next_pts().is_some_and(|t| self.need_first.load(Ordering::Relaxed) || t <= self.clock.now() + 0.004)
    }

    pub fn stop(&self) {
        self.abort.store(true, Ordering::Relaxed);
        self.vq.wake();
        self.aq.wake();
        self.frames.wake();
    }

    /// where it is, seconds from the start
    pub fn pos(&self) -> f64 {
        let t0 = self.info.lock().unwrap().t0;
        (self.clock.now() - t0).max(0.0)
    }

    /// how far ahead it is read, seconds from the start
    pub fn buffered(&self) -> f64 {
        let info = self.info.lock().unwrap().clone();
        let mut end = f64::INFINITY;
        if info.has_video {
            let (r, eof) = self.vq.reached();
            end = end.min(if eof { f64::INFINITY } else if r.is_nan() { self.clock.now() } else { r });
        }
        if info.has_audio {
            let (r, eof) = self.aq.reached();
            end = end.min(if eof { f64::INFINITY } else if r.is_nan() { self.clock.now() } else { r });
        }
        if end.is_infinite() { return if info.duration > 0.0 { info.duration } else { self.pos() }; }
        (end - info.t0).max(0.0)
    }

    pub fn done(&self) -> (bool, bool) {
        let g = self.gen();
        let info = self.info.lock().unwrap();
        (!info.has_video || self.vdone.load(Ordering::Relaxed) == g, !info.has_audio || self.adone.load(Ordering::Relaxed) == g)
    }
}

/// longer than this to a picture is worth a word
const SLOW_MS: u128 = 700;
static TOLD: Mutex<Vec<String>> = Mutex::new(Vec::new());
fn tell(s: String) { let mut t = TOLD.lock().unwrap(); if t.len() < 50 { t.push(s); } }
/// what was said since the last time, for the log
pub fn told() -> Vec<String> { std::mem::take(&mut *TOLD.lock().unwrap()) }

pub struct LoadReq {
    pub video: String,
    pub audio: Option<String>,
    pub headers: Vec<(String, String)>,
    pub start: f64,
    pub live: bool,
}

fn open(s: Arc<Session>, req: LoadReq) {
    let headers = Arc::new(req.headers);
    // the sound is opened beside the picture, not after it
    let sound = req.audio.clone().map(|u| {
        let (headers, abort, live) = (headers.clone(), s.abort.clone(), req.live);
        std::thread::spawn(move || Input::open(&u, headers, abort, live))
    });
    let vin = match Input::open(&req.video, headers.clone(), s.abort.clone(), req.live) {
        Ok(i) => i,
        Err(e) => { s.fail(&e); return; }
    };
    if s.aborted() { return; }
    let vi = vin.best(sys::AVMediaType::AVMEDIA_TYPE_VIDEO);
    // the picture without its sound is better than nothing; the app says the sound is missing
    let ain = sound.and_then(|t| t.join().ok()).and_then(|r| r.ok());
    if s.aborted() { return; }
    let main_ai = if req.audio.is_none() { vin.best(sys::AVMediaType::AVMEDIA_TYPE_AUDIO) } else { None };
    let sep_ai = ain.as_ref().and_then(|i| i.best(sys::AVMediaType::AVMEDIA_TYPE_AUDIO));
    if vi.is_none() && main_ai.is_none() && sep_ai.is_none() { s.fail("nothing to play"); return; }
    let t0 = unsafe {
        let st = (*vin.ctx).start_time;
        // a live stream counts from where it was joined
        if st != sys::AV_NOPTS_VALUE && st > 0 { st as f64 / 1e6 } else { 0.0 }
    };
    let duration = if req.live { 0.0 } else { vin.duration().max(ain.as_ref().map(|i| i.duration()).unwrap_or(0.0)) };
    let (w, h, dar) = vi.map(|i| unsafe {
        let p = (*vin.stream(i)).codecpar;
        let sar = (*p).sample_aspect_ratio;
        let s = if sar.num > 0 && sar.den > 0 { sar.num as f32 / sar.den as f32 } else { 1.0 };
        ((*p).width, (*p).height, if (*p).height > 0 { (*p).width as f32 * s / (*p).height as f32 } else { 16.0 / 9.0 })
    }).unwrap_or((0, 0, 0.0));
    let has_audio = main_ai.is_some() || sep_ai.is_some();
    // held until it counts as open: a seek waits here, then goes the usual way
    let mut wish = s.wish.lock().unwrap();
    let start = wish.take().unwrap_or(req.start).max(0.0);
    let start = if duration > 0.0 { start.min((duration - 0.05).max(0.0)) } else { start };
    let target = if req.live { t0 } else { start + t0 };
    let g = s.gen();
    *s.want.lock().unwrap() = (g, target);
    *s.info.lock().unwrap() = Info { opened: true, duration, t0, width: w, height: h, dar, has_video: vi.is_some(), has_audio, live: req.live };
    drop(wish);
    s.vq.starts_at(target);
    s.aq.starts_at(target);
    s.clock.set(target, false);
    s.clock.set_audio(has_audio && !s.out.failed.load(Ordering::Relaxed));
    s.out.clear(g, has_audio && vi.is_some());
    let hw = s.shared.hw.load(Ordering::Relaxed);
    // reading starts where it's asked for: a first seek unless that's the start
    let read_gen = if target > t0 + 0.01 { 0 } else { g };

    if let Some(i) = vi {
        let (p, tb) = vin.params(i);
        let s2 = s.clone();
        s.spawn("thplay-vdec", move || video_loop(s2, p, tb, hw, g, target));
    }
    let audio_params: Option<(Params, sys::AVRational)> = match (main_ai, sep_ai) {
        (Some(i), _) => Some(vin.params(i)),
        (None, Some(i)) => ain.as_ref().map(|a| a.params(i)),
        _ => None,
    };
    if let Some((p, tb)) = audio_params {
        let s2 = s.clone();
        s.spawn("thplay-adec", move || audio_loop(s2, p, tb, g, target));
    }
    let mut routes = Vec::new();
    if let Some(i) = vi { routes.push(Route { stream: i, queue: s.vq.clone(), tb: unsafe { (*vin.stream(i)).time_base } }); }
    if let Some(i) = main_ai { routes.push(Route { stream: i, queue: s.aq.clone(), tb: unsafe { (*vin.stream(i)).time_base } }); }
    let ctl: Arc<dyn Control> = s.clone();
    s.spawn("thplay-read", move || read_loop(vin, routes, ctl, read_gen));
    if let (Some(a), Some(i)) = (ain, sep_ai) {
        let routes = vec![Route { stream: i, queue: s.aq.clone(), tb: unsafe { (*a.stream(i)).time_base } }];
        let ctl: Arc<dyn Control> = s.clone();
        s.spawn("thplay-read-a", move || read_loop(a, routes, ctl, read_gen));
    }
    let s2 = s.clone();
    s.spawn("thplay-watch", move || watch(s2));
    s.wake();
}

/// so long the sound waits for its picture
const ALONE: Duration = Duration::from_secs(8);

/// keeps time when the sound doesn't, notices the end, and wakes the screen when a picture is due
fn watch(s: Arc<Session>) {
    let mut dry_since: Option<Instant> = None;
    // the picture the screen was woken for, and in which seek: the same picture after another seek (a repeated part) is due again
    let mut woke_for = (0u64, f64::NAN);
    while !s.aborted() {
        // until the next picture is due, and seldom while nothing moves
        let next = s.frames.next_pts();
        let nap = match next.and_then(|t| s.clock.until(t)) {
            Some(d) if next != Some(woke_for.1) || woke_for.0 != s.gen() => d.clamp(0.0005, 0.008),
            _ if s.need_first.load(Ordering::Relaxed) => 0.004,
            _ if s.paused.load(Ordering::Relaxed) => 0.025,
            _ => 0.008,
        };
        std::thread::sleep(Duration::from_secs_f64(nap));
        let g = s.gen();
        let info = s.info.lock().unwrap().clone();
        let paused = s.paused.load(Ordering::Relaxed);
        let (vdone, adone) = s.done();
        let out_failed = s.out.failed.load(Ordering::Relaxed);
        // no picture for a long time, or none any more: the sound goes on without it
        if s.out.held() && (vdone || !info.has_video || s.sent.lock().unwrap().elapsed() > ALONE) { s.out.release(g); }
        if s.clock.audio() {
            // the sound is over (or the device is gone) but the picture goes on: it keeps its own time
            if (adone && s.out.drained(g)) || out_failed {
                s.clock.set_audio(false);
                if !paused { s.clock.resume(); }
            }
        } else if !paused && !s.ended.load(Ordering::Relaxed) {
            let have = s.frames.len() > 0 || vdone || !info.has_video;
            if !s.clock.running() {
                if have && (s.frames.len() >= 2 || vdone || !info.has_video) { s.clock.resume(); dry_since = None; }
            } else if !have {
                // the picture can't keep up (or the network): wait for it a moment, then stop the time
                let since = *dry_since.get_or_insert_with(Instant::now);
                if since.elapsed() > Duration::from_millis(100) { s.clock.pause(); }
            } else {
                dry_since = None;
            }
        }
        // the bytes don't come, and what was read ahead is played
        let why = s.trouble.lock().unwrap().clone();
        if let Some(why) = why.filter(|_| s.error.lock().unwrap().is_none()) {
            let picture = info.has_video && !vdone && s.vq.dry() && s.frames.len() == 0;
            let sound = info.has_audio && !adone && s.aq.dry() && s.out.drained(g);
            if picture || sound { tell(format!("[player] stopped at {:.0} s: {why}", s.pos())); s.fail(&why); }
        }
        // the end
        if !s.ended.load(Ordering::Relaxed) && vdone && adone && s.frames.len() == 0 && (!info.has_audio || s.out.drained(g) || out_failed) {
            if s.shared.looping.load(Ordering::Relaxed) && !info.live {
                s.seek(0.0);
            } else {
                s.ended.store(true, Ordering::Relaxed);
                s.clock.pause();
            }
            s.wake();
            continue;
        }
        if let Some(t) = s.frames.next_pts() {
            if t <= s.clock.now() + 0.002 || s.need_first.load(Ordering::Relaxed) {
                if (g, t) != woke_for { woke_for = (g, t); s.wake(); }
            }
        }
    }
}

// ------------------------------------------------------------------ the player

struct Render {
    scaler: Scaler,
    picture: Picture,
    cur: Option<VFrame>,
    /// grows with every picture taken
    count: u64,
    /// seconds from one picture to the next
    gap: f64,
}

impl Render {
    fn put(&mut self, f: VFrame) {
        if let Some(d) = self.cur.as_ref().map(|c| f.pts - c.pts) { if d > 0.001 && d < 0.2 { self.gap = if d < self.gap { d } else { self.gap * 0.7 + d * 0.3 }; } }
        self.cur = Some(f);
        self.count += 1;
    }
}

pub struct Player {
    pub shared: Arc<Shared>,
    pub clock: Arc<Clock>,
    pub out: Arc<AudioOut>,
    session: Mutex<Option<Arc<Session>>>,
    render: Mutex<Render>,
    paused: AtomicBool,
    loading: Mutex<()>,
}

impl Player {
    pub fn new() -> Player {
        let clock = Arc::new(Clock::new());
        let out = AudioOut::start(clock.clone());
        Player {
            shared: Arc::new(Shared {
                tune: Mutex::new(Tune { speed: 1.0, pitch: 0.0, sound: SoundParams::default(), ver: 0 }),
                limits: Mutex::new((60.0, 150 << 20)),
                hw: AtomicBool::new(true),
                looping: AtomicBool::new(false),
                light: AtomicBool::new(false),
                wake: Mutex::new(None),
                gens: AtomicU64::new(0),
            }),
            clock,
            out,
            session: Mutex::new(None),
            render: Mutex::new(Render { scaler: Scaler::new(), picture: Picture::new(PictureParams::default()), cur: None, count: 0, gap: 1.0 / 30.0 }),
            paused: AtomicBool::new(false),
            loading: Mutex::new(()),
        }
    }

    pub fn session(&self) -> Option<Arc<Session>> { self.session.lock().unwrap().clone() }

    pub fn load(&self, req: LoadReq, paused: bool) {
        // two at once would leave one of them playing with nobody to stop it
        let _one = self.loading.lock().unwrap();
        self.stop();
        let g = self.shared.next_gen();
        let abort = Arc::new(AtomicBool::new(false));
        let s = Arc::new(Session {
            abort: abort.clone(),
            gen: AtomicU64::new(g),
            want: Mutex::new((g, 0.0)),
            wish: Mutex::new(None),
            seeking: Mutex::new(()),
            trouble: Mutex::new(None),
            vq: Arc::new(PacketQueue::new(g, abort.clone())),
            aq: Arc::new(PacketQueue::new(g, abort.clone())),
            frames: FrameQueue::new(g),
            out: self.out.clone(),
            clock: self.clock.clone(),
            shared: self.shared.clone(),
            info: Mutex::new(Info::default()),
            error: Mutex::new(None),
            vdone: AtomicU64::new(0),
            adone: AtomicU64::new(0),
            ended: AtomicBool::new(false),
            paused: AtomicBool::new(paused),
            need_first: AtomicBool::new(true),
            by_hand: AtomicBool::new(false),
            sent: Mutex::new(Instant::now()),
            first_frame: AtomicBool::new(false),
            stepped: AtomicBool::new(false),
            late: AtomicU64::new(0),
            hw_on: AtomicBool::new(false),
            threads: Mutex::new(Vec::new()),
        });
        self.out.clear(g, false);
        self.paused.store(paused, Ordering::Relaxed);
        self.out.set_paused(paused);
        self.clock.set(req.start.max(0.0), false);
        self.clock.set_audio(false);
        self.render.lock().unwrap().cur = None;
        *self.session.lock().unwrap() = Some(s.clone());
        let s2 = s.clone();
        s.spawn("thplay-open", move || open(s2, req));
    }

    pub fn stop(&self) {
        let old = self.session.lock().unwrap().take();
        if let Some(s) = old {
            s.stop();
            let g = self.shared.next_gen();
            self.out.clear(g, false);
            self.clock.set(0.0, false);
            // the threads end by themselves (a network read can take a while): someone else waits for them
            std::thread::spawn(move || {
                let hs: Vec<_> = std::mem::take(&mut *s.threads.lock().unwrap());
                for h in hs { let _ = h.join(); }
                // threads started after the take (the opener's) are gone by now too
                let hs: Vec<_> = std::mem::take(&mut *s.threads.lock().unwrap());
                for h in hs { let _ = h.join(); }
            });
        }
        self.render.lock().unwrap().cur = None;
    }

    pub fn play(&self) {
        self.paused.store(false, Ordering::Relaxed);
        self.out.set_paused(false);
        if let Some(s) = self.session() {
            s.paused.store(false, Ordering::Relaxed);
            if s.ended.load(Ordering::Relaxed) { s.seek(0.0); } else if s.stepped.load(Ordering::Relaxed) { s.seek_here(); }
            if !self.clock.audio() { self.clock.resume(); }
        }
    }

    pub fn pause(&self) {
        self.paused.store(true, Ordering::Relaxed);
        self.out.set_paused(true);
        if let Some(s) = self.session() { s.paused.store(true, Ordering::Relaxed); }
        self.clock.pause();
    }

    pub fn seek(&self, secs: f64) {
        if let Some(s) = self.session() {
            s.by_hand.store(true, Ordering::Relaxed);
            s.seek(secs);
        }
    }

    pub fn set_speed(&self, v: f64) {
        let v = v.clamp(0.1, 8.0);
        self.shared.tune.lock().unwrap().speed = v;
        if !self.clock.audio() { self.clock.set_speed(v); }
    }

    pub fn set_pitch(&self, semis: f64) {
        let mut t = self.shared.tune.lock().unwrap();
        t.pitch = semis.clamp(-12.0, 12.0);
    }

    pub fn set_sound(&self, p: SoundParams) {
        let mut t = self.shared.tune.lock().unwrap();
        if t.sound != p { t.sound = p; t.ver += 1; }
    }

    pub fn set_picture(&self, p: PictureParams) {
        let mut r = self.render.lock().unwrap();
        if r.picture.params() != p { r.picture = Picture::new(p); }
    }

    /// draws the picture due now into [dst]; [force]: the current one again (a new size). true when drawn
    pub fn render(&self, dst: *mut u8, w: i32, h: i32, stride: i32, force: bool) -> bool {
        let new = self.advance();
        let mut r = self.render.lock().unwrap();
        if !new && (!force || r.cur.is_none()) { return false; }
        self.draw(&mut r, dst, w, h, stride)
    }

    /// a picture is due now (asked by the window)
    pub fn due(&self) -> bool { self.session().is_some_and(|s| s.due()) }

    /// the picture due now becomes the current one (those passed over are dropped); true when there is a new one
    pub fn advance(&self) -> bool {
        let Some(s) = self.session() else { return false };
        let mut r = self.render.lock().unwrap();
        let first = s.need_first.load(Ordering::Relaxed);
        let Some(f) = s.frames.take(self.clock.now(), first) else { return false };
        // a seek in this very moment wants its own first picture
        if f.gen == s.gen() && !f.early && s.need_first.swap(false, Ordering::Relaxed) { s.arrived(); }
        s.first_frame.store(true, Ordering::Relaxed);
        r.put(f);
        true
    }

    /// Paused, and one picture on, or [back]. false when there is none there (yet).
    pub fn step(&self, back: bool) -> bool {
        let Some(s) = self.session() else { return false };
        if !self.paused() { self.pause(); }
        let mut r = self.render.lock().unwrap();
        let Some(at) = r.cur.as_ref().map(|f| f.pts) else { return false };
        if back {
            // (the one asked for before this may still be on its way)
            let at = if s.need_first.load(Ordering::Relaxed) { self.clock.now() } else { at };
            let to = at - r.gap - s.info.lock().unwrap().t0;
            drop(r);
            if to < -0.001 { return false; }
            s.by_hand.store(false, Ordering::Relaxed);
            s.seek(to);
            return true;
        }
        let Some(f) = s.frames.take(f64::NEG_INFINITY, true) else { return false };
        if f.gen == s.gen() { s.need_first.store(false, Ordering::Relaxed); }
        s.stepped.store(true, Ordering::Relaxed);
        self.clock.set(f.pts, false);
        r.put(f);
        true
    }

    /// the current picture for the graphics card, what Picture is set to, and the picture's number (a new one has a new
    /// number); None without a picture. The planes are None for a kind that only the processor draws, and hold only
    /// while [f] runs
    pub fn with_planes<R>(&self, f: impl FnOnce(Option<&Planes>, PictureParams, u64) -> R) -> Option<R> {
        let mut r = self.render.lock().unwrap();
        // (the window can't take it from the card after all)
        if !crate::planes::stays() { if let Some(cur) = r.cur.as_mut() { if let Some(f) = unsafe { crate::video::in_memory(cur.f.0) } { cur.f = f; } } }
        let cur = r.cur.as_ref()?;
        let p = unsafe { planes_of(cur.f.0) };
        Some(f(p.as_ref(), r.picture.params(), r.count))
    }

    fn draw(&self, r: &mut Render, dst: *mut u8, w: i32, h: i32, stride: i32) -> bool {
        let light = self.shared.light.load(Ordering::Relaxed);
        let Render { scaler, picture, cur, .. } = r;
        let Some(f) = cur.as_ref() else { return false };
        let down = unsafe { crate::video::in_memory(f.f.0) };
        if !unsafe { scaler.scale(down.as_ref().unwrap_or(&f.f).0, dst, w, h, stride, light) } { return false; }
        let buf = unsafe { std::slice::from_raw_parts_mut(dst, stride as usize * h as usize) };
        picture.apply(buf, w as usize, h as usize, stride as usize);
        true
    }

    /// the picture on screen now, into [dst]
    pub fn snapshot(&self, dst: *mut u8, w: i32, h: i32, stride: i32) -> bool {
        let mut r = self.render.lock().unwrap();
        self.draw(&mut r, dst, w, h, stride)
    }

    /// the picture's size and shape on screen
    pub fn video_size(&self) -> (i32, i32, f32) {
        let r = self.render.lock().unwrap();
        if let Some(f) = r.cur.as_ref() {
            return unsafe { ((*f.f.0).width, (*f.f.0).height, display_aspect(f.f.0)) };
        }
        drop(r);
        match self.session() {
            Some(s) => { let i = s.info.lock().unwrap(); (i.width, i.height, i.dar) }
            None => (0, 0, 0.0),
        }
    }

    pub fn paused(&self) -> bool { self.paused.load(Ordering::Relaxed) }
}

impl Drop for Player {
    fn drop(&mut self) {
        self.stop();
        self.out.quit();
    }
}
