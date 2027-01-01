//! The player, after the Kotlin desktop's ThPlayer.kt: thplay plays YouTube's separate picture and sound together;
//! each picture due is drawn by the graphics card as the window is drawn (gpu.rs), or, where that can't be, by the
//! processor on a thread of its own at the size it is shown (at most 1920x1080, 1280x720 with Lower processor use), which
//! hands it to the window. That thread sleeps until thplay rings. Another reads the state ten times a second.
//! A video standing still while it should play is opened again where it stopped (three times at most); a sound
//! that didn't load is tried once more.
//!
//! Without the player feature (a build without FFmpeg) the same calls do nothing, so the screens still build.

use std::sync::atomic::{AtomicBool, AtomicI32, AtomicIsize, AtomicU32, AtomicU64, AtomicU8, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::time::{Duration, Instant};

use crate::models::{choose, Stream, Want};

/// what the screens show of the player
#[derive(Clone, Debug, Default)]
pub struct State {
    pub pos_ms: i64,
    pub len_ms: i64,
    pub buffered_ms: i64,
    pub playing: bool,
    pub buffering: bool,
    pub ended: bool,
    pub error: Option<String>,
    pub first_frame: bool,
    pub sound_issue: Option<String>,
    pub hw: bool,
    /// pictures dropped since it was opened: decoded too late, or passed over when drawing
    pub late: i64,
    pub passed: i64,
    /// how often the sound ran dry in the middle of it, since the program began
    pub dry: i64,
}

/// what is done to the sound: how much louder or quieter, the equalizer's ten bands (dB), the width of the two sides
/// (0 one, 100 as recorded), the balance (-100 left, 100 right), and the quiet parts brought up at night
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Sound { pub gain_db: f64, pub bands: [f32; 10], pub width: i32, pub balance: i32, pub night: bool }

impl Default for Sound { fn default() -> Self { Sound { gain_db: 0.0, bands: [0.0; 10], width: 100, balance: 0, night: false } } }

/// a picture, ready for the window
pub type Frame = slint::SharedPixelBuffer<slint::Rgba8Pixel>;

/// the options a video is opened with (PlayOptions in the Kotlin app)
#[derive(Clone, Debug, Default)]
pub struct Open {
    pub want: Want,
    pub start_ms: i64,
    pub speed: f64,
    pub volume: f64,
    pub autoplay: bool,
    pub looping: bool,
}

const STUCK: Duration = Duration::from_secs(10);
const MAX_UNSTICK: u32 = 3;

/// how the picture lies in its view (what the screens' image-fit does with it)
#[derive(Clone, Copy, PartialEq, Debug)]
pub enum Fit { Whole = 0, Cover = 1, Stretch = 2 }

/// who draws
const PROCESSOR: u8 = 0;
const CARD: u8 = 1;
/// nobody: the window isn't there
const NOBODY: u8 = 2;

/// rung by thplay when a picture is due, and here when something is to be drawn again
#[derive(Default)]
struct Bell { on: Mutex<bool>, cv: Condvar }

impl Bell {
    fn ring(&self) {
        *self.on.lock().unwrap() = true;
        self.cv.notify_one();
    }
    fn wait(&self, most: Duration) {
        let on = self.on.lock().unwrap();
        *self.cv.wait_timeout_while(on, most, |on| !*on).unwrap().0 = false;
    }
}

struct Shared {
    view_w: AtomicI32,
    view_h: AtomicI32,
    fit: AtomicU8,
    /// PROCESSOR, CARD or NOBODY; and a video (its serial, 0: none) whose pictures the card can't draw
    draws: AtomicU8,
    odd: AtomicU32,
    /// the window was asked to be drawn, and hasn't been yet; when that was (milliseconds of this program)
    asked: AtomicBool,
    asked_at: AtomicU64,
    /// the window, as Windows names it (0: none, or another system)
    window: AtomicIsize,
    /// a picture of the processor's is on its way to the window; it is there, and the window is to be drawn
    flying: AtomicBool,
    placed: AtomicBool,
    /// paused by the person: opened again (another quality), it stays so
    paused: AtomicBool,
    /// one at a time: the person picks another video while this one is being opened again
    opening: Mutex<()>,
    /// (there are three players, for as long as the program runs: one for videos, two for songs)
    bell: &'static Bell,
    /// the picture's shape (width / height) ×1000
    dar: AtomicI32,
    light: AtomicBool,
    redraw: AtomicBool,
    closing: AtomicBool,
    loaded: AtomicBool,
    /// bumped per video: a frame of the one before isn't shown
    serial: AtomicU32,
    /// it only ever has sound: nothing is drawn
    sound: bool,
}

impl Shared {
    fn draw_again(&self) {
        self.redraw.store(true, Ordering::Relaxed);
        self.bell.ring();
    }
    /// Draws the window now. What a program asks of its own window ordinarily (to be painted) Windows does last of all, after
    /// every move of the mouse and every other message: with a pointer that moves a lot the video stood still. Sent from this
    /// thread instead, it comes before all of them. It isn't waited for. false: not possible here, it is asked for as usual.
    fn draw_now(&self) -> bool {
        #[cfg(windows)]
        {
            use windows::Win32::Foundation::{HWND, LPARAM, WPARAM};
            use windows::Win32::UI::WindowsAndMessaging::{IsIconic, SendNotifyMessageW, WM_PAINT};
            let h = self.window.load(Ordering::Relaxed);
            if h == 0 { return false; }
            let h = HWND(h as *mut core::ffi::c_void);
            unsafe { !IsIconic(h).as_bool() && SendNotifyMessageW(h, WM_PAINT, WPARAM(0), LPARAM(0)).is_ok() }
        }
        #[cfg(not(windows))]
        {
            false
        }
    }
    fn drawer(&self) -> u8 {
        let d = self.draws.load(Ordering::Relaxed);
        if d == CARD && self.odd.load(Ordering::Relaxed) == self.serial.load(Ordering::Relaxed) { PROCESSOR } else { d }
    }
}

pub struct Player {
    sh: Arc<Shared>,
    imp: Arc<imp::Thp>,
    cur: Arc<Mutex<Current>>,
}

#[derive(Default)]
struct Current {
    stream: Option<Arc<Stream>>,
    open: Open,
    pinned: i32,
    audio_url: Option<String>,
    audio_retried: bool,
    sound_bad: u32,
    last_pos: i64,
    moved_at: Option<Instant>,
    unstuck: u32,
    state: State,
}

impl Player {
    /// [frame] gets each new picture the processor drew (on the render thread); [redraw] asks for the window to be drawn,
    /// with the picture the card draws; [state] gets the state ten times a second (on the state thread)
    pub fn new(frame: impl Fn(Frame, u32) + Send + 'static, redraw: impl Fn() + Send + 'static, state: impl Fn(State) + Send + 'static) -> Player {
        Self::made(frame, redraw, state, false)
    }

    /// One for songs: no picture, a volume of its own, and the screen may go dark meanwhile.
    pub fn sound(state: impl Fn(State) + Send + 'static) -> Player {
        let p = Self::made(|_, _| {}, || {}, state, true);
        p.imp.set_steady(true);
        p
    }

    fn made(frame: impl Fn(Frame, u32) + Send + 'static, redraw: impl Fn() + Send + 'static, state: impl Fn(State) + Send + 'static, sound: bool) -> Player {
        let sh = Arc::new(Shared {
            view_w: AtomicI32::new(0), view_h: AtomicI32::new(0), fit: AtomicU8::new(0), draws: AtomicU8::new(if sound { NOBODY } else { PROCESSOR }), odd: AtomicU32::new(0),
            asked: AtomicBool::new(false), asked_at: AtomicU64::new(0), window: AtomicIsize::new(0), flying: AtomicBool::new(false), placed: AtomicBool::new(false), paused: AtomicBool::new(false), bell: Box::leak(Box::<Bell>::default()), opening: Mutex::new(()), dar: AtomicI32::new(1778),
            light: AtomicBool::new(false), redraw: AtomicBool::new(true), closing: AtomicBool::new(false),
            loaded: AtomicBool::new(false), serial: AtomicU32::new(0), sound,
        });
        let imp = Arc::new(imp::Thp::new());
        imp.when_due(sh.bell);
        let cur = Arc::new(Mutex::new(Current::default()));
        let p = Player { sh: sh.clone(), imp: imp.clone(), cur: cur.clone() };
        {
            let (sh, imp) = (sh.clone(), imp.clone());
            std::thread::Builder::new().name("thp-render".into()).spawn(move || render_loop(sh, imp, frame, redraw)).ok();
        }
        {
            let (sh, imp, cur) = (sh, imp, cur);
            let reopen = p.reopener();
            std::thread::Builder::new().name("thp-state".into()).spawn(move || poll(sh, imp, cur, state, reopen)).ok();
        }
        p
    }

    pub fn available() -> bool { imp::AVAILABLE() }

    /// what the graphics card's drawing needs of this (gpu.rs)
    #[cfg(feature = "player")]
    pub fn source(&self) -> Source { Source { sh: self.sh.clone(), imp: self.imp.clone() } }

    /// the view's size in physical pixels, and how the picture lies in it: pictures are drawn for it
    pub fn set_view(&self, w: i32, h: i32, fit: Fit) {
        let a = self.sh.view_w.swap(w, Ordering::Relaxed) != w;
        let b = self.sh.view_h.swap(h, Ordering::Relaxed) != h;
        let c = self.sh.fit.swap(fit as u8, Ordering::Relaxed) != fit as u8;
        if a || b || c { self.sh.draw_again(); }
    }

    /// the window its pictures are in: they are drawn there without waiting in line
    pub fn set_window(&self, h: Option<isize>) { self.sh.window.store(h.unwrap_or(0), Ordering::Relaxed); }

    /// the processor's picture is in the window's hands
    pub fn placed(&self) {
        self.sh.flying.store(false, Ordering::Relaxed);
        self.sh.placed.store(true, Ordering::Relaxed);
        self.sh.bell.ring();
    }

    pub fn set_light(&self, on: bool) {
        self.sh.light.store(on, Ordering::Relaxed);
        self.imp.set_light(on);
        self.sh.draw_again();
    }

    pub fn serial(&self) -> u32 { self.sh.serial.load(Ordering::Relaxed) }

    /// opens [s] as [o] says
    pub fn load(&self, s: Arc<Stream>, o: Open) {
        {
            let mut c = self.cur.lock().unwrap();
            let same = c.stream.as_ref().map(|x| x.id == s.id).unwrap_or(false);
            let lang = if same { c.open.want.lang.clone() } else { None };
            *c = Current { stream: Some(s), open: o, ..Default::default() };
            if c.open.want.lang.is_none() { c.open.want.lang = lang; }
            c.moved_at = Some(Instant::now());
            self.sh.paused.store(!c.open.autoplay, Ordering::Relaxed);
            c.state = State { buffering: true, ..Default::default() };
        }
        self.sh.serial.fetch_add(1, Ordering::Relaxed);
        let start = self.cur.lock().unwrap().open.start_ms;
        open(&self.sh, &self.imp, &self.cur, start, false);
    }

    /// the same video from addresses asked for anew, on from where it stopped
    pub fn reload(&self, s: Arc<Stream>) {
        let at = {
            let mut c = self.cur.lock().unwrap();
            if c.stream.as_ref().is_none_or(|x| x.id != s.id) { return; }
            c.stream = Some(s);
            c.unstuck = 0;
            if c.state.pos_ms > 0 { c.state.pos_ms } else { c.open.start_ms }
        };
        open(&self.sh, &self.imp, &self.cur, at, false);
    }

    /// what plays now, if anything
    pub fn stream(&self) -> Option<Arc<Stream>> { self.cur.lock().unwrap().stream.clone() }
    pub fn state(&self) -> State { self.cur.lock().unwrap().state.clone() }

    pub fn play(&self) {
        let ended = self.cur.lock().unwrap().state.ended;
        self.sh.paused.store(false, Ordering::Relaxed);
        if ended { self.imp.seek(0); }
        self.imp.play();
    }
    pub fn pause(&self) { self.sh.paused.store(true, Ordering::Relaxed); self.imp.pause(); }
    /// Whether it is meant to play: also while it loads, and while nothing is open yet.
    pub fn wants(&self) -> bool { !self.sh.paused.load(Ordering::Relaxed) }
    pub fn set_wants(&self, on: bool) { self.sh.paused.store(!on, Ordering::Relaxed); }
    /// (by what it is meant to do, not by what it does: a press while it loads counts too)
    pub fn toggle(&self) {
        let s = self.state();
        if self.wants() && !s.ended && s.error.is_none() { self.pause() } else { self.play() }
    }
    pub fn seek(&self, ms: i64) {
        {
            let mut c = self.cur.lock().unwrap();
            c.state.pos_ms = ms;
            c.state.ended = false;
            c.moved_at = Some(Instant::now());
        }
        self.imp.seek(ms.max(0));
        self.sh.draw_again();
    }
    /// paused, one picture on or back
    pub fn step(&self, back: bool) {
        self.sh.paused.store(true, Ordering::Relaxed);
        if self.imp.step(back) { self.sh.draw_again(); }
    }
    /// a speed for now only (held down): the one picked comes back with [set_speed]
    pub fn rush(&self, x: f64) { self.imp.set_speed(x); }
    pub fn stop(&self) {
        self.imp.stop();
        let mut c = self.cur.lock().unwrap();
        c.stream = None;
        c.state = State::default();
        self.sh.loaded.store(false, Ordering::Relaxed);
        self.sh.serial.fetch_add(1, Ordering::Relaxed);
    }
    pub fn set_speed(&self, x: f64) { self.cur.lock().unwrap().open.speed = x; self.imp.set_speed(x); }
    pub fn set_volume(&self, v: f64) {
        VOL.store((v as f32).to_bits(), Ordering::Relaxed);
        self.imp.set_volume((v * boost() as f64).min(2.0));
    }
    /// How loud a player of songs is: its own, apart from the videos' volume and boost.
    pub fn set_gain(&self, v: f64) { self.imp.set_volume(v.clamp(0.0, 1.0)); }
    /// Where it is this moment (ms), not when it was last looked at.
    pub fn now_ms(&self) -> i64 { if self.sh.loaded.load(Ordering::Relaxed) { self.imp.state().pos_ms } else { 0 } }
    /// Volume boost (1 = off): the slider's volume times this, up to twice; not kept
    pub fn set_boost(&self, x: f32) {
        BOOST.store(x.to_bits(), Ordering::Relaxed);
        let v = f32::from_bits(VOL.load(Ordering::Relaxed)) as f64;
        self.imp.set_volume((v * x as f64).min(2.0));
    }
    /// the picture's brightness, contrast, colour, shadows and sharpness (-100..100, sharpness 0..100)
    pub fn set_picture(&self, fx: [i32; 5]) { self.imp.set_picture(fx); self.sh.draw_again(); }
    pub fn set_muted(&self, on: bool) { self.imp.set_muted(on); }
    pub fn set_loop(&self, on: bool) { self.cur.lock().unwrap().open.looping = on; self.imp.set_loop(on); }
    pub fn set_sound(&self, s: &Sound) { self.imp.set_sound(s); }
    /// higher or lower by so many half tones, at the same speed
    pub fn set_pitch(&self, semitones: i32) { self.imp.set_pitch(semitones as f64); }
    pub fn set_buffer(&self, long: bool) { self.imp.set_buffer(long); }
    pub fn set_audio_device(&self, name: &str) { self.imp.set_audio_device(name); }
    pub fn audio_devices() -> Vec<String> { imp::audio_devices() }

    /// a quality picked while watching (0: back to the setting): opened again where it is
    pub fn set_height(&self, h: i32) {
        let pos = { let mut c = self.cur.lock().unwrap(); c.pinned = h; c.state.pos_ms };
        open(&self.sh, &self.imp, &self.cur, pos, false);
    }
    /// an audio language picked while watching
    pub fn set_audio_lang(&self, lang: Option<String>) {
        let pos = { let mut c = self.cur.lock().unwrap(); c.open.want.lang = lang; c.state.pos_ms };
        open(&self.sh, &self.imp, &self.cur, pos, false);
    }
    pub fn pinned(&self) -> i32 { self.cur.lock().unwrap().pinned }
    /// the choice changed while watching (the codec, sound only): opened again where it is
    pub fn change_want(&self, f: impl FnOnce(&mut Want)) {
        let pos = { let mut c = self.cur.lock().unwrap(); f(&mut c.open.want); c.state.pos_ms };
        open(&self.sh, &self.imp, &self.cur, pos, false);
    }
    pub fn want(&self) -> Want { self.cur.lock().unwrap().open.want.clone() }
    pub fn volume_scale(&self, v: f64) { self.imp.set_volume((v * boost() as f64).min(2.0)); }
    pub fn audio_lang(&self) -> Option<String> { self.cur.lock().unwrap().open.want.lang.clone() }

    /// the frame on screen now, at the video's own size (the screenshot button)
    pub fn snapshot(&self) -> Option<Frame> {
        let (w, h, _) = self.imp.video_size();
        if w <= 0 || h <= 0 { return None; }
        let mut buf = vec![0u8; (w * h * 4) as usize];
        if !self.imp.snapshot(&mut buf, w, h) { return None; }
        for a in buf.iter_mut().skip(3).step_by(4) { *a = 255; }
        Some(Frame::clone_from_slice(&buf, w as u32, h as u32))
    }

    /// the picture on screen now, [w]x[h] small, handed to [then] on a thread of its own (the light round the player)
    pub fn tiny(&self, w: i32, h: i32, then: impl FnOnce(Vec<u8>) + Send + 'static) {
        let imp = self.imp.clone();
        std::thread::spawn(move || {
            let mut buf = vec![0u8; (w.max(1) * h.max(1) * 4) as usize];
            if imp.snapshot(&mut buf, w.max(1), h.max(1)) { then(buf); }
        });
    }

    fn reopener(&self) -> Reopen { Reopen { sh: self.sh.clone(), imp: self.imp.clone(), cur: self.cur.clone() } }
}

impl Drop for Player {
    fn drop(&mut self) { self.sh.closing.store(true, Ordering::Relaxed); }
}

struct Reopen {
    sh: Arc<Shared>,
    imp: Arc<imp::Thp>,
    cur: Arc<Mutex<Current>>,
}

/// opens the current stream at [start_ms] (ThPlayer.kt open)
fn open(sh: &Shared, imp: &imp::Thp, cur: &Mutex<Current>, start_ms: i64, keep_retry: bool) {
    let _one = sh.opening.lock().unwrap();
    let (s, mut want, o) = {
        let c = cur.lock().unwrap();
        let Some(s) = c.stream.clone() else { return };
        let mut w = c.open.want.clone();
        if c.pinned > 0 { w.cap = c.pinned; w.fps.clear(); }
        (s, w, c.open.clone())
    };
    if want.cap <= 0 { want.cap = 1080; }
    let Some(ch) = choose(&s, &want) else {
        let mut c = cur.lock().unwrap();
        c.state.error = Some("Nothing to play".into());
        c.state.buffering = false;
        return;
    };
    {
        let mut c = cur.lock().unwrap();
        c.audio_url = ch.audio.clone();
        if !keep_retry { c.audio_retried = false; }
        c.sound_bad = 0;
        c.state.error = None;
        c.state.ended = false;
        c.state.buffering = true;
    }
    let mut flags = 0;
    if s.live { flags |= imp::LIVE; }
    if sh.paused.load(Ordering::Relaxed) { flags |= imp::PAUSED; }
    if o.looping { flags |= imp::LOOP; }
    // a new picture: its shape is learnt again (the last video's would squeeze or stretch this one's first frames)
    if !keep_retry { sh.dar.store(0, Ordering::Relaxed); }
    imp.set_speed(if o.speed > 0.0 { o.speed } else { 1.0 });
    imp.load(&ch.video, ch.audio.as_deref(), start_ms, flags);
    sh.loaded.store(true, Ordering::Relaxed);
    sh.draw_again();
}

/// the size of a picture of shape [a] (width / height; 0: not known yet) in a view, in whole pixels
fn fitted(vw: f64, vh: f64, a: f64, fit: u8) -> Option<(f64, f64)> {
    if vw < 2.0 || vh < 2.0 { return None; }
    // the shape not known yet (its first frames): drawn at the view's, never held back, as frames are only
    // taken from the decoder when drawn
    if a <= 0.0 || fit == Fit::Stretch as u8 { return Some((vw, vh)); }
    let wide = vw / vh > a;
    Some(if wide == (fit != Fit::Cover as u8) { (vh * a, vh) } else { (vw, vw / a) })
}

/// the size the processor draws at: at most 1920x1080 (1280x720 when light)
fn draw_size(sh: &Shared) -> Option<(i32, i32)> {
    let n = |x: &AtomicI32| x.load(Ordering::Relaxed) as f64;
    let (w, h) = fitted(n(&sh.view_w), n(&sh.view_h), n(&sh.dar) / 1000.0, sh.fit.load(Ordering::Relaxed))?;
    let (mw, mh) = if sh.light.load(Ordering::Relaxed) { (1280.0, 720.0) } else { (1920.0, 1080.0) };
    let s = (mw / w).min(mh / h).min(1.0);
    Some((((w * s).round() as i32).max(2), ((h * s).round() as i32).max(2)))
}

/// pictures that waited too long to be drawn (the first ones are in the log), and all that came to the window
static LATE: AtomicU32 = AtomicU32::new(0);
pub static SHOWN: AtomicU64 = AtomicU64::new(0);

/// milliseconds since this was first asked
fn clock_ms() -> u64 {
    static T0: std::sync::OnceLock<Instant> = std::sync::OnceLock::new();
    T0.get_or_init(Instant::now).elapsed().as_millis() as u64
}

/// asked to be drawn and not drawn for so long: nobody sees the window (minimized, behind the lock screen)
const UNSEEN: Duration = Duration::from_millis(300);

fn render_loop(sh: Arc<Shared>, imp: Arc<imp::Thp>, frame: impl Fn(Frame, u32), redraw: impl Fn()) {
    let mut size = (0, 0);
    let gap = Duration::from_millis(1000 / 60);
    let mut last: Option<Instant> = None;
    let (mut asked_at, mut told_at, mut flew_at) = (Instant::now(), Instant::now(), Instant::now());
    while !sh.closing.load(Ordering::Relaxed) {
        let waiting = sh.asked.load(Ordering::Relaxed);
        sh.bell.wait(Duration::from_millis(if waiting { 25 } else { 100 }));
        if sh.placed.swap(false, Ordering::Relaxed) { sh.draw_now(); }
        if !sh.loaded.load(Ordering::Relaxed) { continue; }
        let who = sh.drawer();
        if who == NOBODY {
            // the time goes on, and the pictures with it
            imp.advance();
            continue;
        }
        if who == CARD {
            if !(sh.redraw.load(Ordering::Relaxed) || imp.due()) { continue; }
            let now = Instant::now();
            if !sh.asked.swap(true, Ordering::Relaxed) {
                (asked_at, told_at) = (now, now);
                sh.asked_at.store(clock_ms(), Ordering::Relaxed);
                if !sh.draw_now() { redraw(); }
            } else if now - asked_at > UNSEEN {
                imp.advance();
                if now - told_at > Duration::from_secs(1) { told_at = now; redraw(); }
            }
            continue;
        }
        // (one at a time: a window slower than the video would have a longer and longer line of them)
        if sh.flying.load(Ordering::Relaxed) && flew_at.elapsed() < UNSEEN { continue; }
        let serial = sh.serial.load(Ordering::Relaxed);
        let (vw, vh, dar) = imp.video_size();
        let dar = if dar > 0.0 { dar } else if vw > 0 && vh > 0 { vw as f32 / vh as f32 } else { 0.0 };
        if dar > 0.0 { sh.dar.store((dar * 1000.0) as i32, Ordering::Relaxed); }
        let Some((w, h)) = draw_size(&sh) else { continue };
        let force = sh.redraw.swap(false, Ordering::Relaxed) || size != (w, h);
        if !force && !imp.due() { continue; }
        if let Some(rest) = last.and_then(|l| gap.checked_sub(l.elapsed())) { std::thread::sleep(rest); }
        let mut f = Frame::new(w as u32, h as u32);
        let px = f.make_mut_bytes();
        if imp.render(px, w, h, force) {
            size = (w, h);
            last = Some(Instant::now());
            // the fourth byte is unused by thplay: opaque
            for a in px.iter_mut().skip(3).step_by(4) { *a = 255; }
            flew_at = Instant::now();
            sh.flying.store(true, Ordering::Relaxed);
            frame(f, serial);
        }
    }
}

/// The player as the drawing by the graphics card sees it (gpu.rs). All of this on the window's thread.
#[cfg(feature = "player")]
pub struct Source {
    sh: Arc<Shared>,
    imp: Arc<imp::Thp>,
}

#[cfg(feature = "player")]
impl Source {
    /// the card draws from now on, or can't
    pub fn card(&self, yes: bool) {
        self.sh.draws.store(if yes { CARD } else { PROCESSOR }, Ordering::Relaxed);
        self.sh.asked.store(false, Ordering::Relaxed);
        self.sh.draw_again();
    }
    /// the size of the view this moment
    pub fn view(&self, w: i32, h: i32, fit: Fit) {
        let same = self.sh.view_w.swap(w, Ordering::Relaxed) == w && self.sh.view_h.swap(h, Ordering::Relaxed) == h;
        if self.sh.fit.swap(fit as u8, Ordering::Relaxed) != fit as u8 || !same { self.sh.redraw.store(true, Ordering::Relaxed); }
    }
    /// drawn once more, soon
    pub fn again(&self) { self.sh.draw_again(); }
    /// the window went
    pub fn away(&self) { self.sh.draws.store(NOBODY, Ordering::Relaxed); }
    /// this video's pictures are left to the processor
    pub fn not_this(&self) {
        self.sh.odd.store(self.serial(), Ordering::Relaxed);
        self.sh.draw_again();
    }
    /// the window is about to be drawn: whether it is the card's to draw a picture
    pub fn begin(&self) -> bool {
        // (longer than the eye lets pass: a word about it. Longer still, and nobody saw the window)
        if self.sh.asked.load(Ordering::Relaxed) {
            let late = clock_ms().saturating_sub(self.sh.asked_at.swap(u64::MAX, Ordering::Relaxed));
            if (120..3000).contains(&late) && LATE.fetch_add(1, Ordering::Relaxed) < 40 { crate::bridge::note(&format!("[window] a picture waited {late} ms to be drawn")); }
        }
        self.sh.loaded.load(Ordering::Relaxed) && self.sh.drawer() == CARD
    }
    /// The window is drawn. The next picture may come once everything that waited in line before this moment had its turn:
    /// however slow the drawing, the keys and the buttons are heard.
    pub fn end(&self) {
        let sh = self.sh.clone();
        let _ = slint::invoke_from_event_loop(move || { sh.asked.store(false, Ordering::Relaxed); sh.bell.ring(); });
    }
    pub fn serial(&self) -> u32 { self.sh.serial.load(Ordering::Relaxed) }
    /// something other than the picture changed (its size, what Picture is set to)
    pub fn forced(&self) -> bool { self.sh.redraw.swap(false, Ordering::Relaxed) }
    pub fn light(&self) -> bool { self.sh.light.load(Ordering::Relaxed) }
    /// the size of a picture of shape [dar] on screen; as large as the view, whatever the video's own
    pub fn fitted(&self, dar: f32) -> Option<(i32, i32)> {
        let n = |x: &AtomicI32| x.load(Ordering::Relaxed) as f64;
        self.sh.dar.store((dar * 1000.0) as i32, Ordering::Relaxed);
        let (w, h) = fitted(n(&self.sh.view_w), n(&self.sh.view_h), dar as f64, self.sh.fit.load(Ordering::Relaxed))?;
        Some(((w.round() as i32).max(2), (h.round() as i32).max(2)))
    }
    /// the picture due now, or the one before while none is
    pub fn picture<R>(&self, f: impl FnOnce(Option<&thplay::planes::Planes>, thplay::picture::PictureParams, u64) -> R) -> Option<R> {
        self.imp.advance();
        self.imp.with_planes(f)
    }
}

fn poll(sh: Arc<Shared>, imp: Arc<imp::Thp>, cur: Arc<Mutex<Current>>, state: impl Fn(State), reopen: Reopen) {
    let mut reported = String::new();
    // the screen stays on while a video plays (this thread asks for it, and lives as long as the player)
    let mut awake = crate::awake::Awake::default();
    awake.dark = sh.sound;
    while !sh.closing.load(Ordering::Relaxed) {
        std::thread::sleep(Duration::from_millis(100));
        #[cfg(feature = "player")]
        for s in thplay::player::told() { crate::bridge::note(&s); }
        if !sh.loaded.load(Ordering::Relaxed) { awake.set(false); continue; }
        let serial = sh.serial.load(Ordering::Relaxed);
        let x = imp.state();
        let err = if x.error { Some(imp.error()) } else { None };
        let mut again: Option<(i64, bool)> = None;
        let st = {
            let mut c = cur.lock().unwrap();
            let Some(s) = c.stream.clone() else { continue };
            if let Some(e) = &err { eprintln!("thplay: {}: {e}", s.id); }
            if let Some(e) = err.as_ref().filter(|_| c.state.error.is_none()) { crate::bridge::note(&format!("[player] {} failed at {} s: {e}", s.id, x.pos_ms / 1000)); }
            let playing = x.playing && !x.paused && !x.ended;
            // standing still while it should play
            let now = Instant::now();
            if !playing || x.ended || err.is_some() || x.pos_ms != c.last_pos {
                c.last_pos = x.pos_ms;
                c.moved_at = Some(now);
            } else if c.moved_at.map(|t| now - t >= STUCK).unwrap_or(false) && c.unstuck < MAX_UNSTICK {
                c.unstuck += 1;
                c.moved_at = Some(now);
                eprintln!("thplay: {} stuck at {} s, opening it again there ({})", s.id, x.pos_ms / 1000, c.unstuck);
                again = Some((x.pos_ms, false));
            }
            // the sound
            let sound = if !(playing && x.first_frame) { c.state.sound_issue.clone() } else {
                let problem = if x.has_audio && x.audio_failed {
                    Some("No sound: the speaker or headphones wouldn't open. Pick one in Settings → Player & playback → Sound output.".to_string())
                } else if !x.has_audio && c.audio_url.is_some() {
                    if !c.audio_retried && c.sound_bad >= 10 {
                        c.audio_retried = true;
                        c.sound_bad = 0;
                        again = Some((x.pos_ms, true));
                        None
                    } else { Some("The sound didn't load. Try playing the video again.".to_string()) }
                } else { None };
                match problem {
                    None => { c.sound_bad = 0; None }
                    Some(p) => { c.sound_bad += 1; if c.sound_bad >= 10 { Some(p) } else { c.state.sound_issue.clone() } }
                }
            };
            if x.first_frame && reported != s.id {
                reported = s.id.clone();
                eprintln!("thplay: {} decoded by the {}", s.id, if x.hw { "graphics card" } else { "processor" });
            }
            c.state = State {
                pos_ms: x.pos_ms,
                len_ms: if x.dur_ms > 0 { x.dur_ms } else { s.length_sec * 1000 },
                buffered_ms: x.buffered_ms,
                playing,
                buffering: !x.ended && err.is_none() && x.buffering,
                ended: x.ended,
                error: err.map(|_| "Playback failed".to_string()).or(c.state.error.clone()),
                first_frame: x.first_frame,
                sound_issue: sound,
                hw: x.hw,
                late: x.late,
                passed: x.passed,
                dry: x.dry,
            };
            c.state.clone()
        };
        awake.set(st.playing && (st.first_frame || sh.sound));
        state(st);
        // (unless another video took its place meanwhile)
        if let Some((pos, keep)) = again.filter(|_| sh.serial.load(Ordering::Relaxed) == serial) { open(&reopen.sh, &reopen.imp, &reopen.cur, pos, keep); }
    }
}

/// thplay's raw state
#[derive(Default, Clone, Copy)]
#[allow(dead_code)]
struct Raw {
    pos_ms: i64,
    dur_ms: i64,
    buffered_ms: i64,
    playing: bool,
    paused: bool,
    buffering: bool,
    ended: bool,
    error: bool,
    has_audio: bool,
    audio_failed: bool,
    first_frame: bool,
    hw: bool,
    late: i64,
    passed: i64,
    dry: i64,
}

static BOOST: std::sync::atomic::AtomicU32 = std::sync::atomic::AtomicU32::new(0x3F80_0000);
static VOL: std::sync::atomic::AtomicU32 = std::sync::atomic::AtomicU32::new(0x3F80_0000);
pub fn boost() -> f32 { f32::from_bits(BOOST.load(Ordering::Relaxed)) }

#[cfg(feature = "player")]
mod imp {
    use super::Raw;
    use std::ffi::{CStr, CString};
    use thplay as api;

    #[allow(non_snake_case)]
    pub fn AVAILABLE() -> bool { true }
    pub const LIVE: i32 = api::THP_LIVE;
    pub const PAUSED: i32 = api::THP_PAUSED;
    pub const LOOP: i32 = api::THP_LOOP;

    pub struct Thp(*mut api::player::Player);
    // thplay's calls are safe from any thread, also at once; the pointer lives as long as the app
    unsafe impl Send for Thp {}
    unsafe impl Sync for Thp {}

    extern "C" fn ring(bell: *mut std::ffi::c_void) { unsafe { &*(bell as *const super::Bell) }.ring(); }

    fn text(p: *mut std::ffi::c_char) -> String {
        if p.is_null() { return String::new(); }
        let s = unsafe { CStr::from_ptr(p) }.to_string_lossy().into_owned();
        unsafe { api::thp_free_str(p) };
        s
    }

    pub fn audio_devices() -> Vec<String> {
        let t = text(api::thp_audio_devices());
        serde_json::from_str::<serde_json::Value>(&t).ok()
            .and_then(|v| v.as_array().map(|a| a.iter().filter_map(|e| e["name"].as_str().map(String::from)).collect()))
            .unwrap_or_default()
    }

    impl Thp {
        pub fn new() -> Thp { Thp(api::thp_new()) }
        pub fn load(&self, video: &str, audio: Option<&str>, start_ms: i64, flags: i32) {
            let v = CString::new(video).unwrap_or_default();
            let a = audio.map(|a| CString::new(a).unwrap_or_default());
            // (the server of one's own wants its cookie; YouTube gets nothing)
            let h = CString::new(crate::engine::headers(video)).unwrap_or_default();
            unsafe { api::thp_load(self.0, v.as_ptr(), a.as_ref().map_or(std::ptr::null(), |a| a.as_ptr()), h.as_ptr(), start_ms, flags) };
        }
        pub fn when_due(&self, bell: &'static super::Bell) { unsafe { api::thp_set_wakeup(self.0, Some(ring), bell as *const super::Bell as *mut _) } }
        fn player(&self) -> Option<&api::player::Player> { unsafe { self.0.as_ref() } }
        pub fn due(&self) -> bool { self.player().is_some_and(|p| p.due()) }
        pub fn advance(&self) -> bool { self.player().is_some_and(|p| p.advance()) }
        pub fn with_planes<R>(&self, f: impl FnOnce(Option<&api::planes::Planes>, api::picture::PictureParams, u64) -> R) -> Option<R> { self.player()?.with_planes(f) }
        pub fn play(&self) { unsafe { api::thp_play(self.0) } }
        pub fn pause(&self) { unsafe { api::thp_pause(self.0) } }
        pub fn seek(&self, ms: i64) { unsafe { api::thp_seek(self.0, ms) } }
        pub fn step(&self, back: bool) -> bool { unsafe { api::thp_step(self.0, back as i32) != 0 } }
        pub fn stop(&self) { unsafe { api::thp_stop(self.0) } }
        pub fn set_speed(&self, v: f64) { unsafe { api::thp_set_speed(self.0, v) } }
        pub fn set_volume(&self, v: f64) { unsafe { api::thp_set_volume(self.0, v) } }
        pub fn set_muted(&self, on: bool) { unsafe { api::thp_set_muted(self.0, on as i32) } }
        pub fn set_loop(&self, on: bool) { unsafe { api::thp_set_loop(self.0, on as i32) } }
        pub fn set_light(&self, on: bool) { unsafe { api::thp_set_light(self.0, on as i32) } }
        pub fn set_sound(&self, s: &super::Sound) { unsafe { api::thp_set_sound(self.0, s.gain_db, s.bands.as_ptr(), s.width, s.balance, s.night as i32) } }
        pub fn set_pitch(&self, semitones: f64) { unsafe { api::thp_set_pitch(self.0, semitones) } }
        pub fn set_picture(&self, f: [i32; 5]) { unsafe { api::thp_set_picture(self.0, f[0], f[1], f[2], f[3], f[4]) } }
        pub fn set_buffer(&self, long: bool) {
            let (secs, bytes) = if long { (1200.0, 2048i64 << 20) } else { (300.0, 150i64 << 20) };
            unsafe { api::thp_set_buffer(self.0, secs, bytes) }
        }
        pub fn set_steady(&self, on: bool) { unsafe { api::thp_set_steady(self.0, on as i32) } }
        pub fn set_audio_device(&self, name: &str) {
            let n = CString::new(name).unwrap_or_default();
            unsafe { api::thp_set_audio_device(self.0, if name.is_empty() { std::ptr::null() } else { n.as_ptr() }) }
        }
        pub fn state(&self) -> Raw {
            let mut s = api::ThpState::default();
            unsafe { api::thp_state(self.0, &mut s) };
            Raw {
                pos_ms: s.pos_ms, dur_ms: s.dur_ms, buffered_ms: s.buffered_ms,
                playing: s.playing != 0, paused: s.paused != 0, buffering: s.buffering != 0, ended: s.ended != 0,
                error: s.error != 0, has_audio: s.has_audio != 0, audio_failed: s.audio_failed != 0,
                first_frame: s.first_frame != 0, hw: s.hw_decoding != 0, late: s.late_frames, passed: s.passed_frames, dry: s.dry,
            }
        }
        pub fn error(&self) -> String { text(unsafe { api::thp_error(self.0) }) }
        pub fn render(&self, buf: &mut [u8], w: i32, h: i32, force: bool) -> bool {
            unsafe { api::thp_render(self.0, buf.as_mut_ptr(), w, h, w * 4, force as i32) == 1 }
        }
        pub fn snapshot(&self, buf: &mut [u8], w: i32, h: i32) -> bool {
            unsafe { api::thp_snapshot(self.0, buf.as_mut_ptr(), w, h, w * 4) == 1 }
        }
        pub fn video_size(&self) -> (i32, i32, f32) {
            let (mut w, mut h, mut d) = (0, 0, 0f32);
            unsafe { api::thp_video_size(self.0, &mut w, &mut h, &mut d) };
            (w, h, d)
        }
    }
}

/// Without the player (a build with no FFmpeg): the screens are there, and nothing plays.
#[cfg(not(feature = "player"))]
mod imp {
    use super::Raw;

    pub const LIVE: i32 = 1;
    pub const PAUSED: i32 = 2;
    pub const LOOP: i32 = 4;
    #[allow(non_snake_case)]
    pub fn AVAILABLE() -> bool { false }
    pub fn audio_devices() -> Vec<String> { vec![] }

    pub struct Thp;
    impl Thp {
        pub fn new() -> Thp { Thp }
        pub fn load(&self, _: &str, _: Option<&str>, _: i64, _: i32) {}
        pub fn when_due(&self, _: &'static super::Bell) {}
        pub fn due(&self) -> bool { false }
        pub fn advance(&self) -> bool { false }
        pub fn play(&self) {}
        pub fn pause(&self) {}
        pub fn seek(&self, _: i64) {}
        pub fn step(&self, _: bool) -> bool { false }
        pub fn stop(&self) {}
        pub fn set_speed(&self, _: f64) {}
        pub fn set_volume(&self, _: f64) {}
        pub fn set_muted(&self, _: bool) {}
        pub fn set_loop(&self, _: bool) {}
        pub fn set_light(&self, _: bool) {}
        pub fn set_sound(&self, _: &super::Sound) {}
        pub fn set_pitch(&self, _: f64) {}
        pub fn set_picture(&self, _: [i32; 5]) {}
        pub fn set_buffer(&self, _: bool) {}
        pub fn set_audio_device(&self, _: &str) {}
        pub fn set_steady(&self, _: bool) {}
        pub fn state(&self) -> Raw { Raw::default() }
        pub fn error(&self) -> String { String::new() }
        pub fn render(&self, _: &mut [u8], _: i32, _: i32, _: bool) -> bool { false }
        pub fn snapshot(&self, _: &mut [u8], _: i32, _: i32) -> bool { false }
        pub fn video_size(&self) -> (i32, i32, f32) { (0, 0, 1.0) }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pictures_in_their_view() {
        let f = |w, h, a, fit: Fit| fitted(w, h, a, fit as u8).map(|(w, h)| (w.round() as i32, h.round() as i32));
        assert_eq!(f(1600.0, 1000.0, 16.0 / 9.0, Fit::Whole), Some((1600, 900)));
        assert_eq!(f(1000.0, 1000.0, 0.5, Fit::Whole), Some((500, 1000)));
        assert_eq!(f(1600.0, 1000.0, 16.0 / 9.0, Fit::Cover), Some((1778, 1000)));
        assert_eq!(f(500.0, 1000.0, 0.5625, Fit::Cover), Some((563, 1000)));
        assert_eq!(f(1600.0, 1000.0, 2.0, Fit::Stretch), Some((1600, 1000)));
        assert_eq!(f(0.0, 0.0, 2.0, Fit::Whole), None);
    }
}
