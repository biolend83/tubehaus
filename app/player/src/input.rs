//! One file (or stream) opened with FFmpeg through our own reading ([crate::io]), and the thread that reads its
//! packets into the decoders' queues, seeking when told.

use crate::ff::{averror, eagain, err_text, q2d, sys, Packet, Params, AVERROR_EOF};
use crate::io::{avio_for, free_avio, interrupted, io_close2, io_open, open_source, Env};
use crate::queue::{Item, Limits, PacketQueue};
use std::ffi::{c_void, CString};
use std::ptr::{null, null_mut};
use std::sync::atomic::AtomicBool;
use std::sync::Arc;
use std::time::{Duration, Instant};

pub struct Input {
    pub ctx: *mut sys::AVFormatContext,
    pb: *mut sys::AVIOContext,
    _env: Box<Env>,
}
unsafe impl Send for Input {}

impl Input {
    /// [live]: a live playlist, started two segments behind the edge (FFmpeg starts three back)
    pub fn open(url: &str, headers: Arc<Vec<(String, String)>>, abort: Arc<AtomicBool>, live: bool) -> Result<Input, String> {
        let src = open_source(url, headers.clone(), abort.clone()).map_err(|e| e.to_string())?;
        unsafe {
            let mut ctx = sys::avformat_alloc_context();
            if ctx.is_null() { return Err("out of memory".into()); }
            let env = Box::new(Env { url: url.to_owned(), headers, abort });
            (*ctx).opaque = &*env as *const Env as *mut c_void;
            (*ctx).io_open = Some(io_open);
            (*ctx).io_close2 = Some(io_close2);
            (*ctx).interrupt_callback = sys::AVIOInterruptCB { callback: Some(interrupted), opaque: Arc::as_ptr(&env.abort) as *mut c_void };
            let mut pb = avio_for(src);
            (*ctx).pb = pb;
            (*ctx).flags |= sys::AVFMT_FLAG_CUSTOM_IO as i32;
            // a short look before playing: YouTube's streams say what they are in their first bytes
            (*ctx).probesize = 1 << 20;
            (*ctx).max_analyze_duration = 2_000_000;
            let mut opts: *mut sys::AVDictionary = null_mut();
            if live { sys::av_dict_set(&mut opts, c"live_start_index".as_ptr(), c"-2".as_ptr(), 0); }
            let curl = CString::new(url).unwrap_or_default();
            let r = sys::avformat_open_input(&mut ctx, curl.as_ptr(), null(), &mut opts);
            sys::av_dict_free(&mut opts);
            if r < 0 {
                // the context is gone already; our reader isn't
                free_avio(&mut pb);
                return Err(format!("can't open: {}", err_text(r)));
            }
            let r = sys::avformat_find_stream_info(ctx, null_mut());
            if r < 0 {
                sys::avformat_close_input(&mut ctx);
                free_avio(&mut pb);
                return Err(format!("can't read: {}", err_text(r)));
            }
            Ok(Input { ctx, pb, _env: env })
        }
    }

    /// the best stream of [kind], or None
    pub fn best(&self, kind: sys::AVMediaType) -> Option<usize> {
        let i = unsafe { sys::av_find_best_stream(self.ctx, kind, -1, -1, null_mut(), 0) };
        if i < 0 { None } else { Some(i as usize) }
    }

    pub fn stream(&self, i: usize) -> *mut sys::AVStream { unsafe { *(*self.ctx).streams.add(i) } }

    pub fn params(&self, i: usize) -> (Params, sys::AVRational) {
        unsafe {
            let s = self.stream(i);
            (Params::copy_of((*s).codecpar), (*s).time_base)
        }
    }

    /// seconds, or 0 when unknown (live)
    pub fn duration(&self) -> f64 {
        unsafe {
            let d = (*self.ctx).duration;
            if d > 0 && d != sys::AV_NOPTS_VALUE { d as f64 / 1e6 } else { 0.0 }
        }
    }

    /// to the key frame at or before [secs]
    pub fn seek(&mut self, secs: f64) -> bool {
        unsafe {
            let ts = (secs.max(0.0) * 1e6) as i64;
            let r = sys::avformat_seek_file(self.ctx, -1, i64::MIN, ts, ts, 0);
            if r < 0 {
                // some files seek only by their own index: any point near it
                sys::avformat_seek_file(self.ctx, -1, i64::MIN, ts, i64::MAX, 0) >= 0
            } else { true }
        }
    }

    /// the last reading ended because the bytes didn't come, not because there are no more
    fn cut_off(&self, r: i32) -> bool {
        let e = if self.pb.is_null() { 0 } else { unsafe { (*self.pb).error } };
        r == averror(libc::EIO) || (e < 0 && e != AVERROR_EOF)
    }

    /// FFmpeg remembers a failed read, and would answer the next with it
    fn forget_error(&mut self) {
        if self.pb.is_null() { return; }
        unsafe {
            (*self.pb).error = 0;
            (*self.pb).eof_reached = 0;
        }
    }
}

impl Drop for Input {
    fn drop(&mut self) {
        unsafe {
            sys::avformat_close_input(&mut self.ctx);
            free_avio(&mut self.pb);
        }
    }
}

/// where an input's packets go: its stream index and the queue
pub struct Route {
    pub stream: usize,
    pub queue: Arc<PacketQueue>,
    pub tb: sys::AVRational,
}

/// what the reading threads look at: a seek asked for (generation, seconds), the limits, stop
pub trait Control: Send + Sync {
    fn aborted(&self) -> bool;
    fn seek_wanted(&self) -> (u64, f64);
    fn limits(&self) -> Limits;
    /// the bytes don't come (the reading goes on trying), or come again
    fn trouble(&self, why: Option<String>);
}

/// tries before it is said that the bytes don't come: what is read ahead plays on meanwhile
const TELL: u32 = 4;

/// reads [input] into [routes] until stopped; seeks when the generation moves on, waits at the end for one. When the
/// connection is lost it is tried again, longer apart each time, and goes on after the last packet it had
pub fn read_loop(mut input: Input, routes: Vec<Route>, ctl: Arc<dyn Control>, mut gen: u64) {
    let mut eof = false;
    let mut fails = 0u32;
    // each stream's last packet, by its decoding time; after a loss what comes again up to there is dropped
    let mut last = vec![f64::NEG_INFINITY; routes.len()];
    let mut again = false;
    loop {
        if ctl.aborted() { return; }
        let (g, target) = ctl.seek_wanted();
        if g != gen {
            gen = g;
            input.forget_error();
            input.seek(target);
            if fails > 0 { ctl.trouble(None); }
            (eof, fails, again) = (false, 0, false);
            last.fill(f64::NEG_INFINITY);
        }
        if eof {
            std::thread::sleep(Duration::from_millis(30));
            continue;
        }
        let pkt = unsafe { sys::av_packet_alloc() };
        let r = unsafe { sys::av_read_frame(input.ctx, pkt) };
        let pkt = Packet(pkt);
        if r < 0 {
            if ctl.aborted() { return; }
            if r == eagain() { std::thread::sleep(Duration::from_millis(5)); continue; }
            if !input.cut_off(r) {
                // the end (or something unreadable that ends it): every stream is told
                for rt in &routes { rt.queue.push(gen, Item::Eof, &ctl.limits()); }
                eof = true;
                continue;
            }
            fails += 1;
            if fails == TELL && ctl.seek_wanted().0 == gen { ctl.trouble(Some(format!("can't read on: {}", err_text(r)))); }
            let until = Instant::now() + Duration::from_millis((250u64 << fails.min(5)).min(5000));
            while Instant::now() < until && ctl.seek_wanted().0 == gen {
                if ctl.aborted() { return; }
                std::thread::sleep(Duration::from_millis(40));
            }
            if ctl.seek_wanted().0 != gen { continue; }
            input.forget_error();
            // (a live stream has no way back: it goes on with what comes)
            if input.duration() > 0.0 {
                let had = last.iter().copied().filter(|t| t.is_finite()).fold(f64::INFINITY, f64::min);
                input.seek(if had.is_finite() { had } else { target });
                again = had.is_finite();
            }
            continue;
        }
        let idx = unsafe { (*pkt.0).stream_index } as usize;
        let Some(n) = routes.iter().position(|r| r.stream == idx) else { continue };
        let rt = &routes[n];
        let (t, d, dts) = unsafe {
            let p = pkt.0;
            let secs = |ts: i64| if ts == sys::AV_NOPTS_VALUE { f64::NAN } else { ts as f64 * q2d(rt.tb) };
            let t = secs(if (*p).pts != sys::AV_NOPTS_VALUE { (*p).pts } else { (*p).dts });
            (t, (*p).duration as f64 * q2d(rt.tb), secs(if (*p).dts != sys::AV_NOPTS_VALUE { (*p).dts } else { (*p).pts }))
        };
        if again && dts <= last[n] + 1e-6 { continue; }
        if fails > 0 { fails = 0; ctl.trouble(None); }
        if rt.queue.push(gen, Item::Pkt(pkt, t, d), &ctl.limits()) && !dts.is_nan() { last[n] = dts; }
    }
}
