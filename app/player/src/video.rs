//! The picture: decoding (on the graphics card where it can, the frames copied back, as mpv's auto-copy-safe;
//! else on the processor, AV1 with dav1d), and scaling a frame into the app's memory as R, G, B and a spare byte.

use crate::ff::{eagain, frame_secs, sys, Frame, Packet, Params, AVERROR_EOF};
use crate::player::Session;
use crate::queue::{Item, VFrame};
use std::ffi::{c_int, c_void};
use std::ptr::{null, null_mut};
use std::sync::atomic::Ordering;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

#[cfg(windows)]
const HW: sys::AVHWDeviceType = sys::AVHWDeviceType::AV_HWDEVICE_TYPE_D3D11VA;
#[cfg(target_os = "macos")]
const HW: sys::AVHWDeviceType = sys::AVHWDeviceType::AV_HWDEVICE_TYPE_VIDEOTOOLBOX;
#[cfg(not(any(windows, target_os = "macos")))]
const HW: sys::AVHWDeviceType = sys::AVHWDeviceType::AV_HWDEVICE_TYPE_NONE;

const METHOD_HW_DEVICE_CTX: c_int = 1;
const PIX_FMT_FLAG_HWACCEL: u64 = 1 << 3;

unsafe extern "C" fn get_format(ctx: *mut sys::AVCodecContext, fmts: *const sys::AVPixelFormat) -> sys::AVPixelFormat {
    let want = (*ctx).opaque as isize as i32;
    let mut p = fmts;
    let mut soft = sys::AVPixelFormat::AV_PIX_FMT_NONE;
    while *p != sys::AVPixelFormat::AV_PIX_FMT_NONE {
        if *p as i32 == want { return *p; }
        let d = sys::av_pix_fmt_desc_get(*p);
        if soft == sys::AVPixelFormat::AV_PIX_FMT_NONE && !d.is_null() && (*d).flags & PIX_FMT_FLAG_HWACCEL == 0 { soft = *p; }
        p = p.add(1);
    }
    soft
}

struct Card(*mut sys::AVBufferRef);
unsafe impl Send for Card {}

/// The graphics card, opened once: opening it anew for every video costs a tenth of a second before the first picture.
static CARD: Mutex<Option<Card>> = Mutex::new(None);

/// a reference to it, or null
unsafe fn card() -> *mut sys::AVBufferRef {
    let mut c = CARD.lock().unwrap();
    if c.is_none() {
        let mut dev: *mut sys::AVBufferRef = null_mut();
        if sys::av_hwdevice_ctx_create(&mut dev, HW, null(), null_mut(), 0) < 0 { return null_mut(); }
        *c = Some(Card(dev));
    }
    c.as_ref().map_or(null_mut(), |c| sys::av_buffer_ref(c.0))
}

/// it failed (a driver starting anew, another card): the next video opens it again
fn forget_card() {
    if let Some(mut c) = CARD.lock().unwrap().take() { unsafe { sys::av_buffer_unref(&mut c.0) } }
}

struct Codec {
    ctx: *mut sys::AVCodecContext,
    /// the graphics card's pixel format, or -1 on the processor
    hw_fmt: i32,
    /// it has places for pictures that wait on the card
    room: bool,
}

impl Drop for Codec {
    fn drop(&mut self) { unsafe { sys::avcodec_free_context(&mut self.ctx) } }
}

unsafe fn open_codec(params: &Params, tb: sys::AVRational, hw: bool) -> Result<Codec, String> {
    let id = (*params.0).codec_id;
    let av1 = id == sys::AVCodecID::AV_CODEC_ID_AV1;
    let mut codec: *const sys::AVCodec = null();
    let mut hw_fmt = -1;
    let mut dev: *mut sys::AVBufferRef = null_mut();
    if hw && HW != sys::AVHWDeviceType::AV_HWDEVICE_TYPE_NONE {
        // AV1 on the card: FFmpeg's own AV1 decoder, which only decodes with one
        let cand = if av1 { sys::avcodec_find_decoder_by_name(c"av1".as_ptr()) } else { sys::avcodec_find_decoder(id) };
        if !cand.is_null() {
            let mut i = 0;
            loop {
                let cfg = sys::avcodec_get_hw_config(cand, i);
                if cfg.is_null() { break; }
                if (*cfg).methods & METHOD_HW_DEVICE_CTX != 0 && (*cfg).device_type == HW { hw_fmt = (*cfg).pix_fmt as i32; break; }
                i += 1;
            }
            if hw_fmt >= 0 { dev = card(); }
            if dev.is_null() { hw_fmt = -1; } else { codec = cand; }
        }
    }
    if codec.is_null() {
        codec = if av1 { sys::avcodec_find_decoder_by_name(c"libdav1d".as_ptr()) } else { null() };
        if codec.is_null() { codec = sys::avcodec_find_decoder(id); }
    }
    if codec.is_null() { return Err("no decoder for this video".into()); }
    let ctx = sys::avcodec_alloc_context3(codec);
    let c = Codec { ctx, hw_fmt, room: hw_fmt >= 0 && crate::planes::stays() };
    sys::avcodec_parameters_to_context(ctx, params.0);
    (*ctx).pkt_timebase = tb;
    if hw_fmt >= 0 {
        (*ctx).hw_device_ctx = sys::av_buffer_ref(dev);
        (*ctx).opaque = hw_fmt as isize as *mut c_void;
        // the card has a fixed number of places: also for those that wait to be shown
        if crate::planes::stays() { (*ctx).extra_hw_frames = 8; }
        (*ctx).get_format = Some(get_format);
        sys::av_buffer_unref(&mut dev);
    } else {
        (*ctx).thread_count = 0;
    }
    let r = sys::avcodec_open2(ctx, codec, null_mut());
    if r < 0 { return Err(format!("decoder: {}", crate::ff::err_text(r))); }
    Ok(c)
}

struct Dec {
    params: Params,
    tb: sys::AVRational,
    codec: Codec,
    /// on the graphics card and not one frame out yet: the packets so far, to give the processor if the card fails
    unproven: bool,
    replay: Vec<Packet>,
    /// failures of the card since its last picture
    bad: u32,
    gen: u64,
    skip: f64,
    last: f64,
    /// pictures no other one needs are left out: the place asked for is still ahead
    hurry: bool,
    /// since when it is on its way there, or the last picture of the way was shown
    since: Instant,
}

enum Out { Ok, Fail }

/// on a long way to the place asked for, a picture of it this often
const A_LOOK: Duration = Duration::from_millis(120);
/// so near the place nothing is left out any more, seconds
const CLOSE: f64 = 0.7;

/// so many packets in a row without a picture: the card has given up
const GIVEN_UP: u32 = 8;

impl Dec {
    /// the processor instead of the card, from the packets since the start or the last seek
    unsafe fn to_software(&mut self, s: &Session) -> bool {
        let Ok(c) = open_codec(&self.params, self.tb, false) else { return false };
        self.codec = c;
        self.unproven = false;
        for p in std::mem::take(&mut self.replay) {
            if sys::avcodec_send_packet(self.codec.ctx, p.0) >= 0 { self.receive(s); }
        }
        true
    }

    /// the card failed with the video running (its driver started anew, or it can't do what comes now): the processor goes
    /// on, from the key picture before this place
    unsafe fn card_failed(&mut self, s: &Session) {
        self.bad += 1;
        if self.bad < GIVEN_UP { return; }
        self.bad = 0;
        forget_card();
        match open_codec(&self.params, self.tb, false) {
            Ok(c) => {
                self.codec = c;
                s.hw_on.store(false, Ordering::Relaxed);
                s.seek_here();
            }
            Err(e) => s.fail(&e),
        }
    }

    /// Before each packet: [t] is its time.
    unsafe fn pace(&mut self, t: f64) {
        let hurry = t < self.skip - CLOSE;
        if hurry == self.hurry { return; }
        self.hurry = hurry;
        (*self.codec.ctx).skip_frame = if hurry { sys::AVDiscard::AVDISCARD_NONREF } else { sys::AVDiscard::AVDISCARD_DEFAULT };
    }

    unsafe fn send(&mut self, s: &Session, pkt: *const sys::AVPacket) {
        if self.unproven && !pkt.is_null() {
            if let Some(c) = (Packet(pkt as *mut _)).clone_ref_leak() { if self.replay.len() < 600 { self.replay.push(c); } }
        }
        let r = sys::avcodec_send_packet(self.codec.ctx, pkt);
        if r < 0 && r != eagain() && r != AVERROR_EOF {
            if self.unproven { self.to_software(s); } else if self.codec.hw_fmt >= 0 { self.card_failed(s); }
            return;
        }
        if let Out::Fail = self.receive(s) {
            if self.unproven { self.to_software(s); } else if self.codec.hw_fmt >= 0 { self.card_failed(s); }
        }
    }

    unsafe fn receive(&mut self, s: &Session) -> Out {
        loop {
            let mut f = Frame::new();
            let r = sys::avcodec_receive_frame(self.codec.ctx, f.0);
            if r == eagain() || r == AVERROR_EOF { return Out::Ok; }
            if r < 0 { return Out::Fail; }
            let on_card = self.codec.hw_fmt >= 0 && (*f.0).format == self.codec.hw_fmt && !(crate::planes::stays() && self.codec.room && planes_of(f.0).is_some());
            if on_card && self.unproven {
                let Some(sw) = in_memory(f.0) else { return Out::Fail };
                f = sw;
            } else if !on_card && self.codec.hw_fmt >= 0 && (*f.0).format != self.codec.hw_fmt && self.unproven && (*self.codec.ctx).codec_id == sys::AVCodecID::AV_CODEC_ID_AV1 {
                // FFmpeg's AV1 decoder without the card gives nothing usable
                return Out::Fail;
            }
            let on_card = on_card && !self.unproven;
            if self.unproven { s.hw_on.store(self.codec.hw_fmt >= 0, Ordering::Relaxed); }
            self.unproven = false;
            self.bad = 0;
            self.replay.clear();
            let dur = {
                let fr = (*self.codec.ctx).framerate;
                if fr.num > 0 && fr.den > 0 { fr.den as f64 / fr.num as f64 } else { 1.0 / 30.0 }
            };
            let pts = frame_secs(f.0, self.tb).unwrap_or(if self.last.is_finite() { self.last + dur } else { 0.0 });
            self.last = pts;
            // a precise seek: the frames between the key frame and the place asked for are decoded, not shown
            let early = pts + dur * 0.5 < self.skip;
            if early {
                if !s.by_hand.load(Ordering::Relaxed) || s.frames.len() > 0 || self.since.elapsed() < A_LOOK { continue; }
                self.since = Instant::now();
            }
            // far behind (a slow processor at a high speed): dropped here, before it is ever scaled
            if s.clock_running() && s.frames.len() > 0 && pts < s.clock_now() - 0.25 {
                s.late.fetch_add(1, Ordering::Relaxed);
                continue;
            }
            // (copied from the card only now: most of a way to a place is never looked at)
            if on_card {
                let Some(sw) = in_memory(f.0) else { return Out::Fail };
                f = sw;
            }
            let gen = self.gen;
            if !s.frames.push(VFrame { f, pts, gen, early }, &|| s.aborted() || s.gen() != gen) { return Out::Ok; }
            if !early { s.out.release(gen); }
        }
    }
}

trait LeakClone { unsafe fn clone_ref_leak(self) -> Option<Packet>; }
impl LeakClone for Packet {
    /// a new reference to a packet we don't own (the wrapper is forgotten, not freed)
    unsafe fn clone_ref_leak(self) -> Option<Packet> {
        let c = self.clone_ref();
        std::mem::forget(self);
        c
    }
}

/// decodes the packets in the session's video queue until it stops
pub fn video_loop(s: Arc<Session>, params: Params, tb: sys::AVRational, hw: bool, gen: u64, skip: f64) {
    crate::prio::above();
    let codec = match unsafe { open_codec(&params, tb, hw) }.or_else(|_| unsafe { open_codec(&params, tb, false) }) {
        Ok(c) => c,
        Err(e) => { s.fail(&e); return; }
    };
    let unproven = codec.hw_fmt >= 0;
    let mut d = Dec { params, tb, codec, unproven, replay: Vec::new(), bad: 0, gen, skip, last: f64::NAN, hurry: false, since: Instant::now() };
    while let Some(it) = s.vq.pop() {
        match it {
            Item::Pkt(p, t, _) => unsafe { d.pace(t); d.send(&s, p.0) },
            Item::Flush(g, t) => unsafe {
                sys::avcodec_flush_buffers(d.codec.ctx);
                d.gen = g;
                d.skip = t;
                d.since = Instant::now();
                d.last = f64::NAN;
                d.bad = 0;
                d.replay.clear();
            },
            Item::Eof => unsafe {
                d.send(&s, null());
                // the decoder can take packets again after the end only once it is flushed
                sys::avcodec_flush_buffers(d.codec.ctx);
                s.video_done(d.gen);
            },
        }
        if s.aborted() { break; }
    }
}

// ------------------------------------------------------------------ into the app's memory

pub struct Scaler {
    ctx: *mut sys::SwsContext,
    key: [i32; 9],
    /// HDR frames: the 16-bit picture before tone mapping, and the mapping for its curve
    wide: Vec<u16>,
    tone: Option<crate::tonemap::ToneMap>,
}
unsafe impl Send for Scaler {}

const SWS_FAST_BILINEAR: c_int = 1;
const SWS_BICUBIC: c_int = 4;

impl Scaler {
    pub fn new() -> Self { Scaler { ctx: null_mut(), key: [0; 9], wide: Vec::new(), tone: None } }

    /// [f] scaled to [w]x[h] into [dst] (R G B x per pixel, [stride] bytes a row); [fast]: the quickest scaler
    pub unsafe fn scale(&mut self, f: *const sys::AVFrame, dst: *mut u8, w: i32, h: i32, stride: i32, fast: bool) -> bool {
        let (fw, fh, fmt) = ((*f).width, (*f).height, (*f).format);
        if fw <= 0 || fh <= 0 || w <= 0 || h <= 0 || fmt < 0 { return false; }
        let flags = if fast { SWS_FAST_BILINEAR } else { SWS_BICUBIC };
        let src_fmt: sys::AVPixelFormat = std::mem::transmute(fmt);
        // HDR (PQ or HLG): scaled to 16 bits in its own curve and colours, then tone mapped for an ordinary screen
        let hdr = crate::tonemap::Curve::from_trc((*f).color_trc as i32);
        let out_fmt = if hdr.is_some() { sys::AVPixelFormat::AV_PIX_FMT_RGB48LE } else { sys::AVPixelFormat::AV_PIX_FMT_RGB0 };
        self.ctx = sys::sws_getCachedContext(self.ctx, fw, fh, src_fmt, w, h, out_fmt, flags, null_mut(), null_mut(), null());
        if self.ctx.is_null() { return false; }
        // the video's colours: BT.709 for HD unless it says otherwise (swscale assumes the old SD ones)
        let cs = crate::planes::matrix_of((*f).colorspace as i32, fh);
        let full = ((*f).color_range as i32 == 2) as i32;
        let key = [fw, fh, fmt, w, h, flags, cs, full, hdr.map_or(0, |c| c as i32 + 1)];
        if key != self.key {
            let coef = sys::sws_getCoefficients(cs);
            sys::sws_setColorspaceDetails(self.ctx, coef, full, coef, 1, 0, 1 << 16, 1 << 16);
            self.key = key;
        }
        if let Some(curve) = hdr {
            let (wu, hu) = (w as usize, h as usize);
            self.wide.resize(wu * hu * 3, 0);
            if self.tone.as_ref().map(|t| t.curve()) != Some(curve) { self.tone = Some(crate::tonemap::ToneMap::new(curve)); }
            let planes = [self.wide.as_mut_ptr() as *mut u8, null_mut(), null_mut(), null_mut()];
            let lines = [w * 6, 0, 0, 0];
            if sys::sws_scale(self.ctx, (*f).data.as_ptr() as *const *const u8, (*f).linesize.as_ptr(), 0, fh, planes.as_ptr(), lines.as_ptr()) <= 0 { return false; }
            let out = std::slice::from_raw_parts_mut(dst, stride as usize * hu);
            self.tone.as_ref().unwrap().apply(&self.wide, wu * 3, out, wu, hu, stride as usize);
            return true;
        }
        let planes = [dst, null_mut(), null_mut(), null_mut()];
        let lines = [stride, 0, 0, 0];
        sys::sws_scale(self.ctx, (*f).data.as_ptr() as *const *const u8, (*f).linesize.as_ptr(), 0, fh, planes.as_ptr(), lines.as_ptr()) > 0
    }
}

impl Drop for Scaler {
    fn drop(&mut self) { unsafe { sys::sws_freeContext(self.ctx) } }
}

/// a picture that is on the graphics card, copied from there; None: it isn't, or can't be
pub unsafe fn in_memory(f: *const sys::AVFrame) -> Option<Frame> {
    if (*f).hw_frames_ctx.is_null() { return None; }
    let sw = Frame::new();
    if sys::av_hwframe_transfer_data(sw.0, f, 0) < 0 { return None; }
    sys::av_frame_copy_props(sw.0, f);
    Some(sw)
}

/// FFmpeg's AVD3D11VADeviceContext (libavutil/hwcontext_d3d11va.h)
#[cfg(windows)]
#[repr(C)]
struct D3d11 {
    device: *mut c_void,
    context: *mut c_void,
    video_device: *mut c_void,
    video_context: *mut c_void,
    lock: Option<unsafe extern "C" fn(*mut c_void)>,
    unlock: Option<unsafe extern "C" fn(*mut c_void)>,
    key: *mut c_void,
}

/// [f] where the card that decoded it has it
#[cfg(windows)]
unsafe fn on_card(f: *const sys::AVFrame) -> Option<crate::planes::Planes> {
    use crate::planes::{colour, matrix_of, OnCard, Plane, Planes};
    use sys::AVPixelFormat::*;
    if (*f).format != AV_PIX_FMT_D3D11 as i32 || (*f).hw_frames_ctx.is_null() { return None; }
    let frames = (*(*f).hw_frames_ctx).data as *const sys::AVHWFramesContext;
    let deep = match (*frames).sw_format { AV_PIX_FMT_NV12 => false, AV_PIX_FMT_P010LE => true, _ => return None };
    let d = (*(*frames).device_ctx).hwctx as *const D3d11;
    let (w, h) = ((*f).width, (*f).height);
    if d.is_null() || w <= 0 || h <= 0 || (*f).data[0].is_null() { return None; }
    let d = &*d;
    if d.device.is_null() || d.context.is_null() { return None; }
    let mut c = colour(matrix_of((*f).colorspace as i32, h), (*f).color_range as i32 == 2, if deep { 10 } else { 8 }, deep);
    let factor = std::mem::replace(&mut c.scale, 1.0);
    let of = |w, h, samples| Plane { w, h, samples, ..Plane::default() };
    Some(Planes {
        w, h, dar: display_aspect(f), deep, planes: [of(w, h, 1), of((w + 1) / 2, (h + 1) / 2, 2), Plane::default()], count: 2, colour: c,
        hdr: crate::tonemap::Curve::from_trc((*f).color_trc as i32),
        card: Some(OnCard {
            device: d.device, context: d.context, texture: (*f).data[0] as *mut c_void, index: (*f).data[1] as usize as u32, factor,
            lock: d.lock?, unlock: d.unlock?, key: d.key,
        }),
    })
}

/// [f] as the graphics card takes it; None for a kind only [Scaler] can draw
pub unsafe fn planes_of(f: *const sys::AVFrame) -> Option<crate::planes::Planes> {
    use crate::planes::{colour, Plane, Planes};
    use sys::AVPixelFormat::*;
    let (w, h, fmt) = ((*f).width, (*f).height, (*f).format);
    if w <= 0 || h <= 0 { return None; }
    #[cfg(windows)]
    if let Some(p) = on_card(f) { return Some(p); }
    // bytes a sample, samples in the second plane, bits, whether they are the upper ones
    let (bytes, pair, bits, high) = if fmt == AV_PIX_FMT_NV12 as i32 { (1, true, 8, false) }
        else if fmt == AV_PIX_FMT_P010LE as i32 { (2, true, 10, true) }
        else if fmt == AV_PIX_FMT_YUV420P as i32 || fmt == AV_PIX_FMT_YUVJ420P as i32 { (1, false, 8, false) }
        else if fmt == AV_PIX_FMT_YUV420P10LE as i32 { (2, false, 10, false) }
        else { return None };
    let (cw, ch) = ((w + 1) / 2, (h + 1) / 2);
    let shapes = [(w, h, 1), (cw, ch, if pair { 2 } else { 1 }), (cw, ch, 1)];
    let mut planes = [Plane::default(); 3];
    let count = if pair { 2 } else { 3 };
    for (i, (pw, ph, samples)) in shapes.into_iter().enumerate().take(count) {
        let (data, stride) = ((*f).data[i] as *const u8, (*f).linesize[i]);
        let pixel = bytes * samples;
        // (a picture stored upside down has negative rows)
        if data.is_null() || stride < pw * pixel || stride % pixel != 0 { return None; }
        planes[i] = Plane { data, stride: stride as usize, w: pw, h: ph, samples };
    }
    let full = (*f).color_range as i32 == 2 || fmt == AV_PIX_FMT_YUVJ420P as i32;
    Some(Planes {
        w, h, dar: display_aspect(f), deep: bytes == 2, planes, count,
        colour: colour(crate::planes::matrix_of((*f).colorspace as i32, h), full, bits, high),
        hdr: crate::tonemap::Curve::from_trc((*f).color_trc as i32), card: None,
    })
}

/// the frame's shape on screen (width / height, with its pixel shape)
pub fn display_aspect(f: *const sys::AVFrame) -> f32 {
    unsafe {
        let (w, h) = ((*f).width as f32, (*f).height as f32);
        let sar = (*f).sample_aspect_ratio;
        let s = if sar.num > 0 && sar.den > 0 { sar.num as f32 / sar.den as f32 } else { 1.0 };
        if h > 0.0 { w * s / h } else { 16.0 / 9.0 }
    }
}
