//! thplay inside the app: it draws each picture into a buffer that becomes the Slint image on screen.
//! Without the player feature the screens still build; a video then shows only its title.

use crate::models::{choose, Stream};

#[derive(Clone, Copy, Debug, Default)]
pub struct State {
    pub pos_ms: i64,
    pub len_ms: i64,
    pub paused: bool,
    pub buffering: bool,
    pub ended: bool,
}

/// what the player is asked to do, from the settings
#[derive(Clone, Copy, Debug)]
pub struct Options {
    pub max_height: i32,
    pub hdr: bool,
    pub speed: f64,
    pub volume: f64,
}

impl Default for Options {
    fn default() -> Self { Options { max_height: 1080, hdr: false, speed: 1.0, volume: 1.0 } }
}

#[cfg(feature = "player")]
mod imp {
    use super::*;
    use std::ffi::CString;
    use thplay as api;

    pub struct Player {
        p: *mut thplay::player::Player,
        buf: Vec<u8>,
        size: (i32, i32),
    }

    impl Player {
        pub fn new() -> Self { Player { p: api::thp_new(), buf: Vec::new(), size: (0, 0) } }

        pub fn load(&mut self, s: &Stream, o: &Options, start_ms: i64) -> Result<i32, String> {
            let c = choose(s, o.max_height, o.hdr).ok_or("nothing to play")?;
            let v = CString::new(c.video).unwrap();
            let a = c.audio.map(|a| CString::new(a).unwrap());
            let flags = if s.live { api::THP_LIVE } else { 0 };
            unsafe {
                api::thp_set_speed(self.p, o.speed);
                api::thp_set_volume(self.p, o.volume);
                if api::thp_load(self.p, v.as_ptr(), a.as_ref().map_or(std::ptr::null(), |a| a.as_ptr()), std::ptr::null(), start_ms, flags) != 0 {
                    return Err("couldn't open".into());
                }
            }
            Ok(c.height)
        }

        pub fn toggle(&mut self) {
            unsafe { if self.state().paused { api::thp_play(self.p) } else { api::thp_pause(self.p) } }
        }
        pub fn seek(&mut self, ms: i64) { unsafe { api::thp_seek(self.p, ms) } }
        pub fn stop(&mut self) { unsafe { api::thp_stop(self.p) } }
        pub fn set_volume(&mut self, v: f64) { unsafe { api::thp_set_volume(self.p, v) } }
        pub fn set_speed(&mut self, v: f64) { unsafe { api::thp_set_speed(self.p, v) } }

        pub fn state(&self) -> State {
            let mut s: api::ThpState = unsafe { std::mem::zeroed() };
            unsafe { api::thp_state(self.p, &mut s) };
            State { pos_ms: s.pos_ms, len_ms: s.dur_ms, paused: s.paused != 0, buffering: s.buffering != 0, ended: s.ended != 0 }
        }

        /// the picture due now at [w]x[h], as an RGBA image; None when nothing new
        pub fn frame(&mut self, w: i32, h: i32) -> Option<slint::Image> {
            if w <= 0 || h <= 0 { return None; }
            let force = self.size != (w, h);
            if force {
                self.size = (w, h);
                self.buf = vec![255; (w * h * 4) as usize];
            }
            if unsafe { api::thp_render(self.p, self.buf.as_mut_ptr(), w, h, w * 4, force as i32) } != 1 { return None; }
            // the fourth byte is unused by thplay: opaque for Slint
            for a in self.buf.iter_mut().skip(3).step_by(4) { *a = 255; }
            let px = slint::SharedPixelBuffer::<slint::Rgba8Pixel>::clone_from_slice(&self.buf, w as u32, h as u32);
            Some(slint::Image::from_rgba8(px))
        }

        /// the picture's own size, for fitting it into the window
        pub fn video_size(&self) -> (i32, i32, f32) {
            let (mut w, mut h, mut d) = (0, 0, 0f32);
            unsafe { api::thp_video_size(self.p, &mut w, &mut h, &mut d) };
            (w, h, d)
        }
    }

    impl Drop for Player {
        fn drop(&mut self) { unsafe { api::thp_free(self.p) } }
    }
}

#[cfg(not(feature = "player"))]
mod imp {
    use super::*;

    pub struct Player;

    impl Player {
        pub fn new() -> Self { Player }
        pub fn load(&mut self, s: &Stream, o: &Options, _start_ms: i64) -> Result<i32, String> {
            choose(s, o.max_height, o.hdr).map(|c| c.height).ok_or_else(|| "nothing to play".into())
        }
        pub fn toggle(&mut self) {}
        pub fn seek(&mut self, _ms: i64) {}
        pub fn stop(&mut self) {}
        pub fn set_volume(&mut self, _v: f64) {}
        pub fn set_speed(&mut self, _v: f64) {}
        pub fn state(&self) -> State { State { paused: true, ..Default::default() } }
        pub fn frame(&mut self, _w: i32, _h: i32) -> Option<slint::Image> { None }
        pub fn video_size(&self) -> (i32, i32, f32) { (0, 0, 0.0) }
    }
}

pub use imp::Player;
