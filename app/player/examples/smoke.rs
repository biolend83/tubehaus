//! Plays a file without a screen or (usually, on a build machine) a sound device, and checks the pictures come,
//! time moves, a seek lands, and it ends.
//! cargo run --release --example smoke -- <file> [<audio file>]

use std::ffi::CString;
use std::time::{Duration, Instant};
use thplay::*;

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let video = CString::new(args[1].clone()).unwrap();
    let audio = args.get(2).map(|a| CString::new(a.clone()).unwrap());
    unsafe {
        let p = thp_new();
        thp_set_speed(p, 2.0);
        thp_load(p, video.as_ptr(), audio.as_ref().map(|a| a.as_ptr()).unwrap_or(std::ptr::null()), std::ptr::null(), 0, 0);
        let (w, h) = (320, 180);
        let mut buf = vec![0u8; w * h * 4];
        let mut frames = 0;
        let mut st = ThpState::default();
        let start = Instant::now();
        let mut seeked = false;
        let mut seek_ok = false;
        loop {
            std::thread::sleep(Duration::from_millis(10));
            if thp_render(p, buf.as_mut_ptr(), w as i32, h as i32, (w * 4) as i32, 0) == 1 { frames += 1; }
            thp_state(p, &mut st);
            if st.error != 0 {
                let e = thp_error(p);
                panic!("error: {}", std::ffi::CStr::from_ptr(e).to_string_lossy());
            }
            if !seeked && st.pos_ms > 1500 {
                seeked = true;
                thp_seek(p, (st.dur_ms / 2).max(0));
            } else if seeked && !seek_ok && st.pos_ms >= st.dur_ms / 2 - 100 {
                seek_ok = true;
            }
            if st.ended != 0 { break; }
            if start.elapsed() > Duration::from_secs(120) { panic!("didn't end: {} ms of {}", st.pos_ms, st.dur_ms); }
        }
        let (mut vw, mut vh, mut dar) = (0, 0, 0f32);
        thp_video_size(p, &mut vw, &mut vh, &mut dar);
        let lit = buf.iter().any(|b| *b > 16);
        println!("frames {frames}, {vw}x{vh} dar {dar:.3}, duration {} ms, audio {} (device ok {}, failed {}), seek ok {seek_ok}, took {:?}",
                 st.dur_ms, st.has_audio, st.audio_out_ok, st.audio_failed, start.elapsed());
        assert!(frames > 30, "too few pictures");
        assert!(lit, "the picture is black");
        assert!(seek_ok, "the seek didn't land");
        thp_free(p);
    }
}
