//! The player, after the Kotlin desktop's ThPlayer.kt: thplay plays YouTube's separate picture and sound together;
//! a thread of its own asks it for each picture at the size it is shown (fitted into the view, at most 1920x1080,
//! 1280x720 with Lower processor use) and hands it to the window; another reads its state five times a second.
//! A video standing still while it should play is opened again where it stopped (three times at most); a sound
//! that didn't load is tried once more.
//!
//! Without the player feature (a build without FFmpeg) the same calls do nothing, so the screens still build.

use std::sync::atomic::{AtomicBool, AtomicI32, AtomicU32, Ordering};
use std::sync::{Arc, Mutex};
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
}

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

struct Shared {
    view_w: AtomicI32,
    view_h: AtomicI32,
    /// the picture's shape (width / height) ×1000
    dar: AtomicI32,
    light: AtomicBool,
    redraw: AtomicBool,
    closing: AtomicBool,
    loaded: AtomicBool,
    /// bumped per video: a frame of the one before isn't shown
    serial: AtomicU32,
}

pub struct Player {
    sh: Arc<Shared>,
    imp: Arc<Mutex<imp::Thp>>,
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
    /// [frame] gets each new picture (on the render thread), [state] the state five times a second (on the state thread)
    pub fn new(frame: impl Fn(Frame, u32) + Send + 'static, state: impl Fn(State) + Send + 'static) -> Player {
        let sh = Arc::new(Shared {
            view_w: AtomicI32::new(0), view_h: AtomicI32::new(0), dar: AtomicI32::new(1778),
            light: AtomicBool::new(false), redraw: AtomicBool::new(true), closing: AtomicBool::new(false),
            loaded: AtomicBool::new(false), serial: AtomicU32::new(0),
        });
        let imp = Arc::new(Mutex::new(imp::Thp::new()));
        let cur = Arc::new(Mutex::new(Current::default()));
        let p = Player { sh: sh.clone(), imp: imp.clone(), cur: cur.clone() };
        {
            let (sh, imp) = (sh.clone(), imp.clone());
            std::thread::Builder::new().name("thp-render".into()).spawn(move || render_loop(sh, imp, frame)).ok();
        }
        {
            let (sh, imp, cur) = (sh, imp, cur);
            let reopen = p.reopener();
            std::thread::Builder::new().name("thp-state".into()).spawn(move || poll(sh, imp, cur, state, reopen)).ok();
        }
        p
    }

    pub fn available() -> bool { imp::AVAILABLE() }

    /// the view's size in physical pixels: pictures are drawn for it
    pub fn set_view(&self, w: i32, h: i32) {
        let a = self.sh.view_w.swap(w, Ordering::Relaxed) != w;
        let b = self.sh.view_h.swap(h, Ordering::Relaxed) != h;
        if a || b { self.sh.redraw.store(true, Ordering::Relaxed); }
    }

    pub fn set_light(&self, on: bool) {
        self.sh.light.store(on, Ordering::Relaxed);
        self.imp.lock().unwrap().set_light(on);
        self.sh.redraw.store(true, Ordering::Relaxed);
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
            c.state = State { buffering: true, ..Default::default() };
        }
        self.sh.serial.fetch_add(1, Ordering::Relaxed);
        let start = self.cur.lock().unwrap().open.start_ms;
        open(&self.sh, &self.imp, &self.cur, start, false);
    }

    /// what plays now, if anything
    pub fn stream(&self) -> Option<Arc<Stream>> { self.cur.lock().unwrap().stream.clone() }
    pub fn state(&self) -> State { self.cur.lock().unwrap().state.clone() }

    pub fn play(&self) {
        let ended = self.cur.lock().unwrap().state.ended;
        let t = self.imp.lock().unwrap();
        if ended { t.seek(0); }
        t.play();
    }
    pub fn pause(&self) { self.imp.lock().unwrap().pause(); }
    pub fn toggle(&self) { if self.state().playing { self.pause() } else { self.play() } }
    pub fn seek(&self, ms: i64) {
        {
            let mut c = self.cur.lock().unwrap();
            c.state.pos_ms = ms;
            c.state.ended = false;
            c.moved_at = Some(Instant::now());
        }
        self.imp.lock().unwrap().seek(ms.max(0));
        self.sh.redraw.store(true, Ordering::Relaxed);
    }
    pub fn stop(&self) {
        self.imp.lock().unwrap().stop();
        let mut c = self.cur.lock().unwrap();
        c.stream = None;
        c.state = State::default();
        self.sh.loaded.store(false, Ordering::Relaxed);
        self.sh.serial.fetch_add(1, Ordering::Relaxed);
    }
    pub fn set_speed(&self, x: f64) { self.cur.lock().unwrap().open.speed = x; self.imp.lock().unwrap().set_speed(x); }
    pub fn set_volume(&self, v: f64) { self.imp.lock().unwrap().set_volume(v); }
    pub fn set_muted(&self, on: bool) { self.imp.lock().unwrap().set_muted(on); }
    pub fn set_loop(&self, on: bool) { self.cur.lock().unwrap().open.looping = on; self.imp.lock().unwrap().set_loop(on); }
    pub fn set_sound(&self, gain_db: f64) { self.imp.lock().unwrap().set_sound(gain_db); }
    pub fn set_buffer(&self, long: bool) { self.imp.lock().unwrap().set_buffer(long); }
    pub fn set_audio_device(&self, name: &str) { self.imp.lock().unwrap().set_audio_device(name); }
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
    pub fn audio_lang(&self) -> Option<String> { self.cur.lock().unwrap().open.want.lang.clone() }

    /// the frame on screen now, at the video's own size (the screenshot button)
    pub fn snapshot(&self) -> Option<Frame> {
        let (w, h, _) = self.imp.lock().unwrap().video_size();
        if w <= 0 || h <= 0 { return None; }
        let mut buf = vec![0u8; (w * h * 4) as usize];
        if !self.imp.lock().unwrap().snapshot(&mut buf, w, h) { return None; }
        for a in buf.iter_mut().skip(3).step_by(4) { *a = 255; }
        Some(Frame::clone_from_slice(&buf, w as u32, h as u32))
    }

    fn reopener(&self) -> Reopen { Reopen { sh: self.sh.clone(), imp: self.imp.clone(), cur: self.cur.clone() } }
}

impl Drop for Player {
    fn drop(&mut self) { self.sh.closing.store(true, Ordering::Relaxed); }
}

struct Reopen {
    sh: Arc<Shared>,
    imp: Arc<Mutex<imp::Thp>>,
    cur: Arc<Mutex<Current>>,
}

/// opens the current stream at [start_ms] (ThPlayer.kt open)
fn open(sh: &Shared, imp: &Mutex<imp::Thp>, cur: &Mutex<Current>, start_ms: i64, keep_retry: bool) {
    let (s, mut want, o) = {
        let c = cur.lock().unwrap();
        let Some(s) = c.stream.clone() else { return };
        let mut w = c.open.want.clone();
        if c.pinned > 0 { w.cap = c.pinned; }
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
    if !o.autoplay { flags |= imp::PAUSED; }
    if o.looping { flags |= imp::LOOP; }
    let t = imp.lock().unwrap();
    t.set_speed(if o.speed > 0.0 { o.speed } else { 1.0 });
    t.load(&ch.video, ch.audio.as_deref(), start_ms, flags);
    sh.loaded.store(true, Ordering::Relaxed);
    sh.redraw.store(true, Ordering::Relaxed);
}

/// the size to draw at: the picture's place in the view, at most 1920x1080 (1280x720 when light)
fn draw_size(sh: &Shared) -> Option<(i32, i32)> {
    let (vw, vh) = (sh.view_w.load(Ordering::Relaxed) as f64, sh.view_h.load(Ordering::Relaxed) as f64);
    if vw < 2.0 || vh < 2.0 { return None; }
    let a = sh.dar.load(Ordering::Relaxed) as f64 / 1000.0;
    let (w, h) = if a <= 0.0 { (vw, vh) } else if vw / vh > a { (vh * a, vh) } else { (vw, vw / a) };
    let (mw, mh) = if sh.light.load(Ordering::Relaxed) { (1280.0, 720.0) } else { (1920.0, 1080.0) };
    let s = (mw / w).min(mh / h).min(1.0);
    Some((((w * s).round() as i32).max(2), ((h * s).round() as i32).max(2)))
}

fn render_loop(sh: Arc<Shared>, imp: Arc<Mutex<imp::Thp>>, frame: impl Fn(Frame, u32)) {
    let mut buf: Vec<u8> = Vec::new();
    let mut size = (0, 0);
    let gap = Duration::from_millis(1000 / 60);
    let mut last = Instant::now();
    while !sh.closing.load(Ordering::Relaxed) {
        let since = last.elapsed();
        std::thread::sleep(if since < gap { gap - since } else { Duration::from_millis(1) });
        if !sh.loaded.load(Ordering::Relaxed) { std::thread::sleep(Duration::from_millis(30)); continue; }
        let serial = sh.serial.load(Ordering::Relaxed);
        let (vw, vh, dar) = imp.lock().unwrap().video_size();
        let _ = (vw, vh);
        if dar > 0.0 { sh.dar.store((dar * 1000.0) as i32, Ordering::Relaxed); }
        let Some((w, h)) = draw_size(&sh) else { continue };
        let resized = size != (w, h);
        if resized {
            size = (w, h);
            buf = vec![255u8; (w * h * 4) as usize];
        }
        let force = sh.redraw.swap(false, Ordering::Relaxed) || resized;
        if imp.lock().unwrap().render(&mut buf, w, h, force) {
            last = Instant::now();
            // the fourth byte is unused by thplay: opaque
            for a in buf.iter_mut().skip(3).step_by(4) { *a = 255; }
            frame(Frame::clone_from_slice(&buf, w as u32, h as u32), serial);
        }
    }
}

fn poll(sh: Arc<Shared>, imp: Arc<Mutex<imp::Thp>>, cur: Arc<Mutex<Current>>, state: impl Fn(State), reopen: Reopen) {
    let mut reported = String::new();
    while !sh.closing.load(Ordering::Relaxed) {
        std::thread::sleep(Duration::from_millis(200));
        if !sh.loaded.load(Ordering::Relaxed) { continue; }
        let x = imp.lock().unwrap().state();
        let err = if x.error { Some(imp.lock().unwrap().error()) } else { None };
        let mut again: Option<(i64, bool)> = None;
        let st = {
            let mut c = cur.lock().unwrap();
            let Some(s) = c.stream.clone() else { continue };
            if let Some(e) = &err { eprintln!("thplay: {}: {e}", s.id); }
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
                    if !c.audio_retried && c.sound_bad >= 5 {
                        c.audio_retried = true;
                        c.sound_bad = 0;
                        again = Some((x.pos_ms, true));
                        None
                    } else { Some("The sound didn't load. Try playing the video again.".to_string()) }
                } else { None };
                match problem {
                    None => { c.sound_bad = 0; None }
                    Some(p) => { c.sound_bad += 1; if c.sound_bad >= 5 { Some(p) } else { c.state.sound_issue.clone() } }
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
            };
            c.state.clone()
        };
        state(st);
        if let Some((pos, keep)) = again { open(&reopen.sh, &reopen.imp, &reopen.cur, pos, keep); }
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
}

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
    // thplay's calls are safe from any thread; the pointer lives as long as the app
    unsafe impl Send for Thp {}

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
            let h = CString::new("").unwrap();
            unsafe { api::thp_load(self.0, v.as_ptr(), a.as_ref().map_or(std::ptr::null(), |a| a.as_ptr()), h.as_ptr(), start_ms, flags) };
        }
        pub fn play(&self) { unsafe { api::thp_play(self.0) } }
        pub fn pause(&self) { unsafe { api::thp_pause(self.0) } }
        pub fn seek(&self, ms: i64) { unsafe { api::thp_seek(self.0, ms) } }
        pub fn stop(&self) { unsafe { api::thp_stop(self.0) } }
        pub fn set_speed(&self, v: f64) { unsafe { api::thp_set_speed(self.0, v) } }
        pub fn set_volume(&self, v: f64) { unsafe { api::thp_set_volume(self.0, v) } }
        pub fn set_muted(&self, on: bool) { unsafe { api::thp_set_muted(self.0, on as i32) } }
        pub fn set_loop(&self, on: bool) { unsafe { api::thp_set_loop(self.0, on as i32) } }
        pub fn set_light(&self, on: bool) { unsafe { api::thp_set_light(self.0, on as i32) } }
        pub fn set_sound(&self, gain_db: f64) { unsafe { api::thp_set_sound(self.0, gain_db, std::ptr::null(), 100, 0, 0) } }
        pub fn set_buffer(&self, long: bool) {
            let (secs, bytes) = if long { (1200.0, 2048i64 << 20) } else { (300.0, 150i64 << 20) };
            unsafe { api::thp_set_buffer(self.0, secs, bytes) }
        }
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
                first_frame: s.first_frame != 0, hw: s.hw_decoding != 0,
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

/// thplay.dll / libthplay next to the app (the same library the Kotlin desktop loads), when the player isn't built in
#[cfg(not(feature = "player"))]
mod imp {
    use super::Raw;
    use std::ffi::{c_char, c_int, c_void, CStr, CString};
    use std::sync::OnceLock;

    pub const LIVE: i32 = 1;
    pub const PAUSED: i32 = 2;
    pub const LOOP: i32 = 4;

    #[repr(C)]
    #[derive(Default)]
    struct St {
        pos_ms: i64, dur_ms: i64, buffered_ms: i64,
        playing: c_int, paused: c_int, buffering: c_int, ended: c_int, error: c_int, has_audio: c_int,
        audio_out_ok: c_int, audio_failed: c_int, first_frame: c_int, live: c_int,
        speed: f64, late: i64, passed: i64, hw: c_int,
    }

    type P = *mut c_void;
    struct Lib {
        _l: libloading::Library,
        free_str: unsafe extern "C" fn(*mut c_char),
        new: extern "C" fn() -> P,
        load: unsafe extern "C" fn(P, *const c_char, *const c_char, *const c_char, i64, c_int) -> c_int,
        p0: [unsafe extern "C" fn(P); 3], // stop play pause
        seek: unsafe extern "C" fn(P, i64),
        f64s: [unsafe extern "C" fn(P, f64); 2], // speed volume
        ints: [unsafe extern "C" fn(P, c_int); 3], // loop muted light
        sound: unsafe extern "C" fn(P, f64, *const f32, c_int, c_int, c_int),
        buffer: unsafe extern "C" fn(P, f64, i64),
        devices: extern "C" fn() -> *mut c_char,
        device: unsafe extern "C" fn(P, *const c_char),
        state: unsafe extern "C" fn(P, *mut St),
        error: unsafe extern "C" fn(P) -> *mut c_char,
        render: unsafe extern "C" fn(P, *mut u8, c_int, c_int, c_int, c_int) -> c_int,
        snapshot: unsafe extern "C" fn(P, *mut u8, c_int, c_int, c_int) -> c_int,
        size: unsafe extern "C" fn(P, *mut c_int, *mut c_int, *mut f32),
    }

    fn name() -> &'static str { if cfg!(windows) { "thplay.dll" } else if cfg!(target_os = "macos") { "libthplay.dylib" } else { "libthplay.so" } }

    fn lib() -> Option<&'static Lib> {
        static L: OnceLock<Option<Lib>> = OnceLock::new();
        L.get_or_init(|| unsafe {
            let mut at = Vec::new();
            if let Some(d) = std::env::current_exe().ok().and_then(|e| e.parent().map(|p| p.to_path_buf())) {
                at.push(d.join(name()));
                at.push(d.join("../Frameworks").join(name()));
                at.push(d.join("../lib").join(name()));
            }
            at.push(name().into());
            let l = at.iter().find_map(|p| libloading::Library::new(p).ok())?;
            macro_rules! f { ($n:literal) => { *l.get($n).ok()? } }
            Some(Lib {
                free_str: f!(b"thp_free_str"), new: f!(b"thp_new"), load: f!(b"thp_load"),
                p0: [f!(b"thp_stop"), f!(b"thp_play"), f!(b"thp_pause")], seek: f!(b"thp_seek"),
                f64s: [f!(b"thp_set_speed"), f!(b"thp_set_volume")],
                ints: [f!(b"thp_set_loop"), f!(b"thp_set_muted"), f!(b"thp_set_light")],
                sound: f!(b"thp_set_sound"), buffer: f!(b"thp_set_buffer"), devices: f!(b"thp_audio_devices"),
                device: f!(b"thp_set_audio_device"), state: f!(b"thp_state"), error: f!(b"thp_error"),
                render: f!(b"thp_render"), snapshot: f!(b"thp_snapshot"), size: f!(b"thp_video_size"),
                _l: l,
            })
        }).as_ref()
    }

    #[allow(non_snake_case)]
    pub fn AVAILABLE() -> bool { lib().is_some() }

    fn text(p: *mut c_char) -> String {
        let Some(l) = lib() else { return String::new() };
        if p.is_null() { return String::new(); }
        let s = unsafe { CStr::from_ptr(p) }.to_string_lossy().into_owned();
        unsafe { (l.free_str)(p) };
        s
    }

    pub fn audio_devices() -> Vec<String> {
        let Some(l) = lib() else { return Vec::new() };
        let t = text((l.devices)());
        serde_json::from_str::<serde_json::Value>(&t).ok()
            .and_then(|v| v.as_array().map(|a| a.iter().filter_map(|e| e["name"].as_str().map(String::from)).collect()))
            .unwrap_or_default()
    }

    pub struct Thp(P);
    unsafe impl Send for Thp {}

    impl Thp {
        pub fn new() -> Thp { Thp(lib().map(|l| (l.new)()).unwrap_or(std::ptr::null_mut())) }
        fn go(&self) -> Option<&'static Lib> { if self.0.is_null() { None } else { lib() } }
        pub fn load(&self, video: &str, audio: Option<&str>, start_ms: i64, flags: i32) {
            let Some(l) = self.go() else { return };
            let v = CString::new(video).unwrap_or_default();
            let a = audio.map(|a| CString::new(a).unwrap_or_default());
            let h = CString::new("").unwrap();
            unsafe { (l.load)(self.0, v.as_ptr(), a.as_ref().map_or(std::ptr::null(), |a| a.as_ptr()), h.as_ptr(), start_ms, flags) };
        }
        pub fn stop(&self) { if let Some(l) = self.go() { unsafe { (l.p0[0])(self.0) } } }
        pub fn play(&self) { if let Some(l) = self.go() { unsafe { (l.p0[1])(self.0) } } }
        pub fn pause(&self) { if let Some(l) = self.go() { unsafe { (l.p0[2])(self.0) } } }
        pub fn seek(&self, ms: i64) { if let Some(l) = self.go() { unsafe { (l.seek)(self.0, ms) } } }
        pub fn set_speed(&self, v: f64) { if let Some(l) = self.go() { unsafe { (l.f64s[0])(self.0, v) } } }
        pub fn set_volume(&self, v: f64) { if let Some(l) = self.go() { unsafe { (l.f64s[1])(self.0, v) } } }
        pub fn set_loop(&self, on: bool) { if let Some(l) = self.go() { unsafe { (l.ints[0])(self.0, on as c_int) } } }
        pub fn set_muted(&self, on: bool) { if let Some(l) = self.go() { unsafe { (l.ints[1])(self.0, on as c_int) } } }
        pub fn set_light(&self, on: bool) { if let Some(l) = self.go() { unsafe { (l.ints[2])(self.0, on as c_int) } } }
        pub fn set_sound(&self, gain_db: f64) { if let Some(l) = self.go() { unsafe { (l.sound)(self.0, gain_db, std::ptr::null(), 100, 0, 0) } } }
        pub fn set_buffer(&self, long: bool) {
            let (secs, bytes) = if long { (1200.0, 2048i64 << 20) } else { (300.0, 150i64 << 20) };
            if let Some(l) = self.go() { unsafe { (l.buffer)(self.0, secs, bytes) } }
        }
        pub fn set_audio_device(&self, name: &str) {
            let Some(l) = self.go() else { return };
            let n = CString::new(name).unwrap_or_default();
            unsafe { (l.device)(self.0, if name.is_empty() { std::ptr::null() } else { n.as_ptr() }) }
        }
        pub fn state(&self) -> Raw {
            let Some(l) = self.go() else { return Raw { error: true, ..Default::default() } };
            let mut s = St::default();
            unsafe { (l.state)(self.0, &mut s) };
            Raw {
                pos_ms: s.pos_ms, dur_ms: s.dur_ms, buffered_ms: s.buffered_ms,
                playing: s.playing != 0, paused: s.paused != 0, buffering: s.buffering != 0, ended: s.ended != 0,
                error: s.error != 0, has_audio: s.has_audio != 0, audio_failed: s.audio_failed != 0,
                first_frame: s.first_frame != 0, hw: s.hw != 0,
            }
        }
        pub fn error(&self) -> String {
            match self.go() { Some(l) => text(unsafe { (l.error)(self.0) }), None => "The video player (thplay) wasn't found next to the app".into() }
        }
        pub fn render(&self, buf: &mut [u8], w: i32, h: i32, force: bool) -> bool {
            self.go().map_or(false, |l| unsafe { (l.render)(self.0, buf.as_mut_ptr(), w, h, w * 4, force as c_int) == 1 })
        }
        pub fn snapshot(&self, buf: &mut [u8], w: i32, h: i32) -> bool {
            self.go().map_or(false, |l| unsafe { (l.snapshot)(self.0, buf.as_mut_ptr(), w, h, w * 4) == 1 })
        }
        pub fn video_size(&self) -> (i32, i32, f32) {
            let (mut w, mut h, mut d) = (0, 0, 0f32);
            if let Some(l) = self.go() { unsafe { (l.size)(self.0, &mut w, &mut h, &mut d) } }
            (w, h, d)
        }
    }
}
