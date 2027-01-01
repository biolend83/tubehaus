//! thplay: TubeHaus's own video player for computers. FFmpeg (only what YouTube and local files need) decodes,
//! Rust does the rest: reading over the network, sound, the speed and pitch, the effects, and timing.
//! The app draws the pictures; this hands it each one, scaled, when it is due.

pub mod dsp;
pub mod picture;
pub mod planes;
pub mod tonemap;
pub mod sabr;
#[cfg(feature = "token")] pub mod token;

#[cfg(feature = "ffmpeg")] pub mod audio;
#[cfg(feature = "ffmpeg")] pub mod ff;
#[cfg(feature = "ffmpeg")] pub mod input;
#[cfg(feature = "ffmpeg")] pub mod io;
#[cfg(feature = "ffmpeg")] pub mod player;
pub mod prio;
#[cfg(feature = "ffmpeg")] pub mod queue;
#[cfg(feature = "ffmpeg")] pub mod video;

#[cfg(feature = "ffmpeg")]
pub use capi::*;

#[cfg(feature = "ffmpeg")]
mod capi {
    use crate::dsp::SoundParams;
    use crate::picture::PictureParams;
    use crate::player::{LoadReq, Player, WakeFn};
    use std::ffi::{c_char, c_int, c_void, CStr, CString};
    use std::panic::{catch_unwind, AssertUnwindSafe};
    use std::ptr::null_mut;
    use std::sync::atomic::Ordering;

    pub const THP_LIVE: c_int = 1;
    pub const THP_PAUSED: c_int = 2;
    pub const THP_LOOP: c_int = 4;

    #[repr(C)]
    #[derive(Default)]
    pub struct ThpState {
        pub pos_ms: i64,
        pub dur_ms: i64,
        /// how far it is read ahead, from the start
        pub buffered_ms: i64,
        /// a video is loaded (playing or paused)
        pub playing: c_int,
        pub paused: c_int,
        pub buffering: c_int,
        pub ended: c_int,
        pub error: c_int,
        pub has_audio: c_int,
        pub audio_out_ok: c_int,
        pub audio_failed: c_int,
        pub first_frame: c_int,
        pub live: c_int,
        pub speed: f64,
        /// pictures dropped: decoded too late, or passed over when drawing
        pub late_frames: i64,
        pub passed_frames: i64,
        /// the graphics card decodes
        pub hw_decoding: c_int,
        /// how often the sound device had nothing to play in the middle of it
        pub dry: i64,
    }

    fn guard<T>(dflt: T, f: impl FnOnce() -> T) -> T { catch_unwind(AssertUnwindSafe(f)).unwrap_or(dflt) }

    unsafe fn player<'a>(p: *mut Player) -> Option<&'a Player> { p.as_ref() }

    unsafe fn text(s: *const c_char) -> Option<String> {
        if s.is_null() { None } else { Some(CStr::from_ptr(s).to_string_lossy().into_owned()) }
    }

    fn out_str(s: String) -> *mut c_char { CString::new(s.replace('\0', "")).map(|c| c.into_raw()).unwrap_or(null_mut()) }

    #[no_mangle]
    pub extern "C" fn thp_version() -> *mut c_char { out_str(env!("CARGO_PKG_VERSION").to_string()) }

    #[no_mangle]
    pub unsafe extern "C" fn thp_free_str(s: *mut c_char) {
        if !s.is_null() { drop(CString::from_raw(s)); }
    }

    #[no_mangle]
    pub extern "C" fn thp_new() -> *mut Player {
        guard(null_mut(), || {
            unsafe { crate::ff::sys::av_log_set_level(crate::ff::sys::AV_LOG_QUIET as c_int) };
            Box::into_raw(Box::new(Player::new()))
        })
    }

    #[no_mangle]
    pub unsafe extern "C" fn thp_free(p: *mut Player) {
        if !p.is_null() { guard((), || drop(Box::from_raw(p))); }
    }

    /// [cb] is called (on any thread) when a new picture is due or something changed
    #[no_mangle]
    pub unsafe extern "C" fn thp_set_wakeup(p: *mut Player, cb: Option<WakeFn>, ud: *mut c_void) {
        if let Some(pl) = player(p) { *pl.shared.wake.lock().unwrap() = cb.map(|f| (f, ud as usize)); }
    }

    /// [headers]: "Name: value" lines; [audio] may be null (the sound is in the video's file)
    #[no_mangle]
    pub unsafe extern "C" fn thp_load(p: *mut Player, video: *const c_char, audio: *const c_char, headers: *const c_char,
                                      start_ms: i64, flags: c_int) -> c_int {
        let Some(pl) = player(p) else { return -1 };
        let Some(video) = text(video) else { return -1 };
        let audio = text(audio).filter(|a| !a.is_empty());
        let headers = text(headers).unwrap_or_default().lines()
            .filter_map(|l| l.split_once(':').map(|(k, v)| (k.trim().to_string(), v.trim().to_string())))
            .filter(|(k, _)| !k.is_empty())
            .collect();
        guard(-1, || {
            pl.shared.looping.store(flags & THP_LOOP != 0, Ordering::Relaxed);
            pl.load(LoadReq { video, audio, headers, start: start_ms.max(0) as f64 / 1000.0, live: flags & THP_LIVE != 0 }, flags & THP_PAUSED != 0);
            0
        })
    }

    #[no_mangle]
    pub unsafe extern "C" fn thp_stop(p: *mut Player) { if let Some(pl) = player(p) { guard((), || pl.stop()) } }
    #[no_mangle]
    pub unsafe extern "C" fn thp_play(p: *mut Player) { if let Some(pl) = player(p) { guard((), || pl.play()) } }
    #[no_mangle]
    pub unsafe extern "C" fn thp_pause(p: *mut Player) { if let Some(pl) = player(p) { guard((), || pl.pause()) } }
    #[no_mangle]
    pub unsafe extern "C" fn thp_seek(p: *mut Player, ms: i64) { if let Some(pl) = player(p) { guard((), || pl.seek(ms as f64 / 1000.0)) } }
    /// pauses, and shows the next picture, or ([back]) the one before; 1 when there is one
    #[no_mangle]
    pub unsafe extern "C" fn thp_step(p: *mut Player, back: c_int) -> c_int { player(p).map_or(0, |pl| guard(0, || pl.step(back != 0) as c_int)) }
    #[no_mangle]
    pub unsafe extern "C" fn thp_set_speed(p: *mut Player, v: f64) { if let Some(pl) = player(p) { guard((), || pl.set_speed(v)) } }
    #[no_mangle]
    pub unsafe extern "C" fn thp_set_pitch(p: *mut Player, semitones: f64) { if let Some(pl) = player(p) { guard((), || pl.set_pitch(semitones)) } }
    #[no_mangle]
    pub unsafe extern "C" fn thp_set_loop(p: *mut Player, on: c_int) { if let Some(pl) = player(p) { pl.shared.looping.store(on != 0, Ordering::Relaxed) } }
    /// 0..2 (1 = as it is)
    #[no_mangle]
    pub unsafe extern "C" fn thp_set_volume(p: *mut Player, v: f64) { if let Some(pl) = player(p) { pl.out.set_volume(v as f32) } }
    #[no_mangle]
    pub unsafe extern "C" fn thp_set_muted(p: *mut Player, on: c_int) { if let Some(pl) = player(p) { pl.out.set_muted(on != 0) } }
    #[no_mangle]
    pub unsafe extern "C" fn thp_set_hwdec(p: *mut Player, on: c_int) { if let Some(pl) = player(p) { pl.shared.hw.store(on != 0, Ordering::Relaxed) } }
    /// the quickest scaling, for slow computers
    #[no_mangle]
    pub unsafe extern "C" fn thp_set_light(p: *mut Player, on: c_int) { if let Some(pl) = player(p) { pl.shared.light.store(on != 0, Ordering::Relaxed) } }

    /// [eq]: 10 gains in dB, or null for none
    #[no_mangle]
    pub unsafe extern "C" fn thp_set_sound(p: *mut Player, gain_db: f64, eq: *const f32, width: c_int, balance: c_int, night: c_int) {
        let Some(pl) = player(p) else { return };
        let mut e = [0f32; 10];
        if !eq.is_null() { e.copy_from_slice(std::slice::from_raw_parts(eq, 10)); }
        guard((), || pl.set_sound(SoundParams { gain_db: gain_db as f32, eq: e, width, balance, night: night != 0 }));
    }

    #[no_mangle]
    pub unsafe extern "C" fn thp_set_picture(p: *mut Player, brightness: c_int, contrast: c_int, saturation: c_int, gamma: c_int, sharpness: c_int) {
        let Some(pl) = player(p) else { return };
        guard((), || pl.set_picture(PictureParams { brightness, contrast, saturation, gamma, sharpness }));
    }

    #[no_mangle]
    pub unsafe extern "C" fn thp_set_buffer(p: *mut Player, ahead_secs: f64, max_bytes: i64) {
        if let Some(pl) = player(p) { *pl.shared.limits.lock().unwrap() = (ahead_secs.clamp(2.0, 3600.0), (max_bytes.max(4 << 20)) as usize); }
    }

    /// 1: for songs. More sound is kept ready for the device, so nothing the computer does in between is heard; a change of the
    /// speed or the equalizer is heard a little later
    #[no_mangle]
    pub unsafe extern "C" fn thp_set_steady(p: *mut Player, on: c_int) { if let Some(pl) = player(p) { pl.out.set_steady(on != 0) } }

    #[no_mangle]
    pub extern "C" fn thp_audio_devices() -> *mut c_char { guard(null_mut(), || out_str(crate::audio::devices_json())) }

    /// null or "" = the system's choice
    #[no_mangle]
    pub unsafe extern "C" fn thp_set_audio_device(p: *mut Player, name: *const c_char) {
        if let Some(pl) = player(p) { pl.out.set_device(text(name).filter(|n| !n.is_empty())); }
    }

    #[no_mangle]
    pub unsafe extern "C" fn thp_state(p: *mut Player, st: *mut ThpState) {
        let (Some(pl), Some(st)) = (player(p), st.as_mut()) else { return };
        *st = guard(ThpState::default(), || {
            let mut o = ThpState::default();
            o.audio_out_ok = pl.out.ok.load(Ordering::Relaxed) as c_int;
            o.audio_failed = pl.out.failed.load(Ordering::Relaxed) as c_int;
            o.speed = pl.shared.tune.lock().unwrap().speed;
            o.paused = pl.paused() as c_int;
            let Some(s) = pl.session() else { return o };
            let info = s.info.lock().unwrap().clone();
            o.playing = 1;
            o.error = s.error.lock().unwrap().is_some() as c_int;
            o.ended = s.ended.load(Ordering::Relaxed) as c_int;
            o.has_audio = info.has_audio as c_int;
            o.live = info.live as c_int;
            o.first_frame = s.first_frame.load(Ordering::Relaxed) as c_int;
            o.late_frames = s.late.load(Ordering::Relaxed) as i64;
            o.passed_frames = s.frames.passed.load(Ordering::Relaxed) as i64;
            o.hw_decoding = s.hw_on.load(Ordering::Relaxed) as c_int;
            o.dry = pl.out.dry.load(Ordering::Relaxed) as i64;
            o.dur_ms = (info.duration * 1000.0) as i64;
            o.pos_ms = (s.pos() * 1000.0) as i64;
            o.buffered_ms = if info.opened { (s.buffered() * 1000.0) as i64 } else { 0 };
            o.buffering = (o.error == 0 && o.ended == 0 && (!info.opened || (!pl.paused() && !s.clock_running()))) as c_int;
            o
        });
    }

    /// what went wrong, or null; free with thp_free_str
    #[no_mangle]
    pub unsafe extern "C" fn thp_error(p: *mut Player) -> *mut c_char {
        let Some(pl) = player(p) else { return null_mut() };
        match pl.session().and_then(|s| s.error.lock().unwrap().clone()) { Some(e) => out_str(e), None => null_mut() }
    }

    /// draws the picture due now into [dst] (R, G, B, unused: 4 bytes a pixel, [stride] bytes a row);
    /// [force]: the current one again, e.g. at a new size. 1 when something was drawn
    #[no_mangle]
    pub unsafe extern "C" fn thp_render(p: *mut Player, dst: *mut u8, w: c_int, h: c_int, stride: c_int, force: c_int) -> c_int {
        let Some(pl) = player(p) else { return 0 };
        if dst.is_null() || w <= 0 || h <= 0 || stride < w * 4 { return 0; }
        guard(0, || pl.render(dst, w, h, stride, force != 0) as c_int)
    }

    #[no_mangle]
    pub unsafe extern "C" fn thp_snapshot(p: *mut Player, dst: *mut u8, w: c_int, h: c_int, stride: c_int) -> c_int {
        let Some(pl) = player(p) else { return 0 };
        if dst.is_null() || w <= 0 || h <= 0 || stride < w * 4 { return 0; }
        guard(0, || pl.snapshot(dst, w, h, stride) as c_int)
    }

    /// the picture's size in pixels and its shape on screen (width / height)
    #[no_mangle]
    pub unsafe extern "C" fn thp_video_size(p: *mut Player, w: *mut c_int, h: *mut c_int, dar: *mut f32) {
        let Some(pl) = player(p) else { return };
        let (a, b, c) = guard((0, 0, 0.0), || pl.video_size());
        if !w.is_null() { *w = a; }
        if !h.is_null() { *h = b; }
        if !dar.is_null() { *dar = c; }
    }
}
