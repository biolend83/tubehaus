//! Small things around FFmpeg's C API: owned packets, frames and codec parameters that may move between
//! threads, error codes, and time.

pub use ffmpeg_sys_next as sys;
use std::ffi::CStr;

/// FFERRTAG('E','O','F',' ')
pub const AVERROR_EOF: i32 = -0x2046_4F45;

pub fn averror(e: i32) -> i32 { -e }
pub fn eagain() -> i32 { averror(libc::EAGAIN) }

pub fn q2d(r: sys::AVRational) -> f64 { if r.den == 0 { 0.0 } else { r.num as f64 / r.den as f64 } }

pub fn err_text(e: i32) -> String {
    let mut buf = [0 as libc::c_char; 128];
    unsafe {
        sys::av_strerror(e, buf.as_mut_ptr(), buf.len());
        CStr::from_ptr(buf.as_ptr()).to_string_lossy().into_owned()
    }
}

/// a packet read from a file, owned
pub struct Packet(pub *mut sys::AVPacket);
unsafe impl Send for Packet {}
impl Packet {
    pub fn size(&self) -> usize { unsafe { (*self.0).size.max(0) as usize } }
    pub fn clone_ref(&self) -> Option<Packet> {
        let p = unsafe { sys::av_packet_clone(self.0) };
        if p.is_null() { None } else { Some(Packet(p)) }
    }
}
impl Drop for Packet {
    fn drop(&mut self) { unsafe { sys::av_packet_free(&mut self.0) } }
}

/// a decoded frame, owned
pub struct Frame(pub *mut sys::AVFrame);
unsafe impl Send for Frame {}
unsafe impl Sync for Frame {}
impl Frame {
    pub fn new() -> Frame { Frame(unsafe { sys::av_frame_alloc() }) }
}
impl Drop for Frame {
    fn drop(&mut self) { unsafe { sys::av_frame_free(&mut self.0) } }
}

/// a stream's codec parameters, copied out of its file so a decoder on another thread can use them
pub struct Params(pub *mut sys::AVCodecParameters);
unsafe impl Send for Params {}
impl Params {
    pub fn copy_of(p: *const sys::AVCodecParameters) -> Params {
        unsafe {
            let n = sys::avcodec_parameters_alloc();
            sys::avcodec_parameters_copy(n, p);
            Params(n)
        }
    }
}
impl Drop for Params {
    fn drop(&mut self) { unsafe { sys::avcodec_parameters_free(&mut self.0) } }
}

/// a frame's time in seconds, or None
pub fn frame_secs(f: *const sys::AVFrame, tb: sys::AVRational) -> Option<f64> {
    unsafe {
        let ts = if (*f).best_effort_timestamp != sys::AV_NOPTS_VALUE { (*f).best_effort_timestamp } else { (*f).pts };
        if ts == sys::AV_NOPTS_VALUE { None } else { Some(ts as f64 * q2d(tb)) }
    }
}
