//! The sound: decoding, resampling to the device (and for the pitch), the speed change, the effects, and the device
//! itself (cpal), whose playing drives the clock everything else follows.

use crate::dsp::{Chain, Stretch};
use crate::ff::{eagain, frame_secs, sys, Frame, Params, AVERROR_EOF};
use crate::player::{Clock, Session};
use crate::queue::Item;
use cpal::traits::{DeviceTrait, HostTrait, StreamTrait};
use std::collections::VecDeque;
use std::ptr::{null, null_mut};
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::time::{Duration, Instant};

/// output seconds kept waiting for the device: small, so a change of speed or sound is heard soon; and for songs
const AHEAD: f64 = 0.25;
const AHEAD_STEADY: f64 = 0.9;
/// what the device itself holds (Windows; elsewhere it is the system's choice)
const HELD: f64 = 0.05;
const HELD_STEADY: f64 = 0.09;
/// so long without anything to play, and the device rests
const REST: Duration = Duration::from_secs(4);
/// output seconds gathered before sound starts (or starts again after running dry)
const PRIME: f64 = 0.12;

pub struct Chunk {
    /// stereo, interleaved, at [rate]
    pub data: Vec<f32>,
    pub pos: usize,
    /// the content time of the first sample, and content seconds per second played
    pub pts: f64,
    pub tempo: f64,
    pub gen: u64,
    pub rate: u32,
}

struct OutState {
    chunks: VecDeque<Chunk>,
    gen: u64,
    queued: f64,
    primed: bool,
    eof: bool,
    /// the picture of this place isn't there yet: the sound waits for it, or it would run away from it
    held: bool,
}

pub struct AudioOut {
    st: Mutex<OutState>,
    cv: Condvar,
    /// rings when the resting device is wanted again
    up: Condvar,
    clock: Arc<Clock>,
    /// the device's rate; 0 while it opens
    pub rate: AtomicU32,
    pub ok: AtomicBool,
    pub failed: AtomicBool,
    /// for songs: more is kept ready
    steady: AtomicBool,
    /// how often there was nothing to play in the middle of it
    pub dry: AtomicU64,
    /// how loud the last sample was played: from there it goes to where it should be, without a click
    gain: AtomicU32,
    paused: AtomicBool,
    /// the device rests: nothing is asked for until there is something to play again
    resting: AtomicBool,
    volume: AtomicU32,
    muted: AtomicBool,
    device: Mutex<Option<String>>,
    dev_ver: AtomicU64,
    err: AtomicBool,
    quit: AtomicBool,
}

impl AudioOut {
    pub fn start(clock: Arc<Clock>) -> Arc<AudioOut> {
        let me = Arc::new(AudioOut {
            st: Mutex::new(OutState { chunks: VecDeque::new(), gen: 0, queued: 0.0, primed: false, eof: false, held: false }),
            cv: Condvar::new(),
            up: Condvar::new(),
            clock,
            rate: AtomicU32::new(0),
            ok: AtomicBool::new(false),
            failed: AtomicBool::new(false),
            steady: AtomicBool::new(false),
            dry: AtomicU64::new(0),
            gain: AtomicU32::new(0),
            paused: AtomicBool::new(false),
            resting: AtomicBool::new(false),
            volume: AtomicU32::new(1f32.to_bits()),
            muted: AtomicBool::new(false),
            device: Mutex::new(None),
            dev_ver: AtomicU64::new(0),
            err: AtomicBool::new(false),
            quit: AtomicBool::new(false),
        });
        static ONCE: std::sync::Once = std::sync::Once::new();
        ONCE.call_once(crate::prio::never_slowed);
        let m = me.clone();
        std::thread::Builder::new().name("thplay-out".into()).spawn(move || m.run()).ok();
        me
    }

    pub fn quit(&self) { self.quit.store(true, Ordering::Relaxed); self.cv.notify_all(); self.up.notify_all(); }
    pub fn set_volume(&self, v: f32) { self.volume.store(v.clamp(0.0, 2.0).to_bits(), Ordering::Relaxed) }
    pub fn set_paused(&self, p: bool) {
        self.paused.store(p, Ordering::Relaxed);
        if !p { self.up.notify_all(); }
    }
    /// something is to be heard now, or in a moment
    fn wanted(&self, st: &OutState) -> bool { !self.paused.load(Ordering::Relaxed) && !st.chunks.is_empty() }
    pub fn set_muted(&self, m: bool) { self.muted.store(m, Ordering::Relaxed) }
    pub fn set_steady(&self, on: bool) { if self.steady.swap(on, Ordering::Relaxed) != on { self.dev_ver.fetch_add(1, Ordering::Relaxed); } }
    fn ahead(&self) -> f64 { if self.steady.load(Ordering::Relaxed) { AHEAD_STEADY } else { AHEAD } }
    pub fn set_device(&self, name: Option<String>) {
        *self.device.lock().unwrap() = name;
        self.dev_ver.fetch_add(1, Ordering::Relaxed);
    }

    /// a new generation: what is waiting goes, nothing plays until enough of the new one is here
    pub fn clear(&self, gen: u64, held: bool) {
        let mut st = self.st.lock().unwrap();
        st.held = held;
        st.chunks.clear();
        st.gen = gen;
        st.queued = 0.0;
        st.primed = false;
        st.eof = false;
        self.cv.notify_all();
    }

    /// the picture is there (or won't come): the sound begins
    pub fn release(&self, gen: u64) {
        let mut st = self.st.lock().unwrap();
        if st.gen == gen { st.held = false; }
    }
    pub fn held(&self) -> bool { self.st.lock().unwrap().held }

    pub fn set_eof(&self, gen: u64) {
        let mut st = self.st.lock().unwrap();
        if st.gen == gen { st.eof = true; st.primed = true; }
    }

    /// everything of [gen] played
    pub fn drained(&self, gen: u64) -> bool {
        let st = self.st.lock().unwrap();
        st.gen != gen || st.chunks.is_empty()
    }

    /// waits for room; false when [stop] says so or the generation moved on
    pub fn push(&self, c: Chunk, stop: &dyn Fn() -> bool) -> bool {
        let secs = c.data.len() as f64 / 2.0 / c.rate.max(1) as f64;
        let mut st = self.st.lock().unwrap();
        loop {
            if stop() || st.gen != c.gen || self.quit.load(Ordering::Relaxed) { return false; }
            if self.failed.load(Ordering::Relaxed) { return true; }
            if st.queued < self.ahead() { break; }
            st = self.cv.wait_timeout(st, Duration::from_millis(20)).unwrap().0;
        }
        st.queued += secs;
        if st.queued >= PRIME { st.primed = true; }
        st.chunks.push_back(c);
        if self.resting.load(Ordering::Relaxed) { self.up.notify_all(); }
        true
    }

    /// the device asks for [out] (stereo); [lat]: seconds until what is written now is heard
    fn fill(&self, out: &mut [f32], rate: u32, lat: f64) {
        out.iter_mut().for_each(|x| *x = 0.0);
        let was = f32::from_bits(self.gain.load(Ordering::Relaxed));
        let paused = self.paused.load(Ordering::Relaxed);
        // (paused: one last piece, that fades out)
        if paused && was == 0.0 { return; }
        let mut st = self.st.lock().unwrap();
        if !st.primed || st.held {
            // waiting for sound after running dry: the time waits too
            drop(st);
            self.gain.store(0, Ordering::Relaxed);
            if !paused { self.clock.audio_stall(); }
            return;
        }
        let mut first: Option<(f64, f64)> = None;
        let mut i = 0;
        while i < out.len() {
            let gen = st.gen;
            let Some(c) = st.chunks.front_mut() else { break };
            if c.gen != gen || c.rate != rate {
                let gone = (c.data.len() - c.pos) as f64 / 2.0 / c.rate.max(1) as f64;
                st.chunks.pop_front();
                st.queued = (st.queued - gone).max(0.0);
                continue;
            }
            if first.is_none() { first = Some((c.pts + (c.pos / 2) as f64 / rate as f64 * c.tempo, c.tempo)); }
            let n = (out.len() - i).min(c.data.len() - c.pos);
            out[i..i + n].copy_from_slice(&c.data[c.pos..c.pos + n]);
            c.pos += n;
            i += n;
            let done = c.pos >= c.data.len();
            st.queued = (st.queued - n as f64 / 2.0 / rate as f64).max(0.0);
            if done { st.chunks.pop_front(); }
        }
        if i < out.len() && !st.eof {
            // ran dry: wait for a little again
            st.primed = false;
            self.dry.fetch_add(1, Ordering::Relaxed);
        }
        drop(st);
        self.cv.notify_all();
        match first {
            _ if paused => {}
            Some((pts, tempo)) => self.clock.audio_tick(pts - lat * tempo, tempo),
            None => self.clock.audio_stall(),
        }
        let v = if paused || self.muted.load(Ordering::Relaxed) { 0.0 } else { f32::from_bits(self.volume.load(Ordering::Relaxed)) };
        self.gain.store(v.to_bits(), Ordering::Relaxed);
        // at most 10 ms of the way from one loudness to another
        let way = (rate as usize / 100).min(out.len() / 2).max(1);
        for (n, x) in out.chunks_exact_mut(2).enumerate() {
            let g = if n < way { was + (v - was) * (n + 1) as f32 / way as f32 } else { v };
            x[0] = (x[0] * g).clamp(-1.0, 1.0);
            x[1] = (x[1] * g).clamp(-1.0, 1.0);
        }
    }

    fn run(self: Arc<Self>) {
        let host = cpal::default_host();
        while !self.quit.load(Ordering::Relaxed) {
            let ver = self.dev_ver.load(Ordering::Relaxed);
            let want = self.device.lock().unwrap().clone();
            let dev = want.as_ref()
                .and_then(|n| host.output_devices().ok()?.find(|d| d.name().ok().as_deref() == Some(n.as_str())))
                .or_else(|| host.default_output_device());
            let opened = dev.as_ref().ok_or("no sound device".to_string()).and_then(|d| self.clone().open(d));
            match opened {
                Ok((stream, rate)) => {
                    self.err.store(false, Ordering::Relaxed);
                    self.rate.store(rate, Ordering::Relaxed);
                    self.ok.store(true, Ordering::Relaxed);
                    self.failed.store(false, Ordering::Relaxed);
                    let name = dev.as_ref().and_then(|d| d.name().ok());
                    let mut checked = Instant::now();
                    let mut heard = Instant::now();
                    // (a device that can't be stopped goes on, playing silence)
                    let mut can_rest = true;
                    self.resting.store(false, Ordering::Relaxed);
                    loop {
                        let wanted = {
                            let st = self.st.lock().unwrap();
                            // awake: a look ten times a second; resting: until something is there to play
                            let resting = self.resting.load(Ordering::Relaxed);
                            let st = if resting && self.wanted(&st) { st } else { self.up.wait_timeout(st, Duration::from_millis(if resting { 500 } else { 100 })).unwrap().0 };
                            self.wanted(&st)
                        };
                        if wanted {
                            heard = Instant::now();
                            if self.resting.swap(false, Ordering::Relaxed) {
                                if stream.play().is_err() { break; }
                                // the system's choice may be another by now
                                checked = Instant::now().checked_sub(Duration::from_secs(3)).unwrap_or(checked);
                            }
                        } else if can_rest && heard.elapsed() > REST && !self.resting.load(Ordering::Relaxed) {
                            can_rest = stream.pause().is_ok();
                            self.resting.store(can_rest, Ordering::Relaxed);
                        }
                        if self.quit.load(Ordering::Relaxed) || self.err.load(Ordering::Relaxed) || self.dev_ver.load(Ordering::Relaxed) != ver { break; }
                        // following the system's choice: a new default device (headphones plugged in) is followed
                        if want.is_none() && !self.resting.load(Ordering::Relaxed) && checked.elapsed() > Duration::from_secs(2) {
                            checked = Instant::now();
                            let now = host.default_output_device().and_then(|d| d.name().ok());
                            if now.is_some() && now != name { break; }
                        }
                    }
                    drop(stream);
                    self.ok.store(false, Ordering::Relaxed);
                }
                Err(_) => {
                    self.ok.store(false, Ordering::Relaxed);
                    self.failed.store(true, Ordering::Relaxed);
                    self.cv.notify_all();
                    let until = Instant::now() + Duration::from_secs(3);
                    while Instant::now() < until && !self.quit.load(Ordering::Relaxed) && self.dev_ver.load(Ordering::Relaxed) == ver {
                        std::thread::sleep(Duration::from_millis(100));
                    }
                }
            }
        }
    }

    fn open(self: Arc<Self>, dev: &cpal::Device) -> Result<(cpal::Stream, u32), String> {
        let sup = dev.default_output_config().map_err(|e| e.to_string())?;
        let cfg: cpal::StreamConfig = sup.config();
        let rate = cfg.sample_rate.0;
        let go = |cfg: &cpal::StreamConfig| match sup.sample_format() {
            cpal::SampleFormat::F32 => self.clone().build::<f32>(dev, cfg),
            cpal::SampleFormat::I16 => self.clone().build::<i16>(dev, cfg),
            cpal::SampleFormat::U16 => self.clone().build::<u16>(dev, cfg),
            cpal::SampleFormat::I32 => self.clone().build::<i32>(dev, cfg),
            f => Err(format!("sample format {f}")),
        };
        // (left to itself Windows holds 20 ms: too little when the computer is busy)
        let held = if self.steady.load(Ordering::Relaxed) { HELD_STEADY } else { HELD };
        let more = cpal::StreamConfig { buffer_size: cpal::BufferSize::Fixed((rate as f64 * held) as u32), ..cfg.clone() };
        let s = if cfg!(windows) { go(&more).or_else(|_| go(&cfg)) } else { go(&cfg) };
        let s = s?;
        s.play().map_err(|e| e.to_string())?;
        Ok((s, rate))
    }

    fn build<T: cpal::SizedSample + cpal::FromSample<f32>>(self: Arc<Self>, dev: &cpal::Device, cfg: &cpal::StreamConfig) -> Result<cpal::Stream, String> {
        let ch = cfg.channels.max(1) as usize;
        let rate = cfg.sample_rate.0;
        let me = self.clone();
        let me2 = self;
        let mut scratch: Vec<f32> = Vec::new();
        // the most it ever asked for at once: all it holds
        let mut whole = 0usize;
        let mut raised = false;
        dev.build_output_stream(
            cfg,
            move |data: &mut [T], info: &cpal::OutputCallbackInfo| {
                if !raised { raised = true; crate::prio::sound(); }
                let frames = data.len() / ch;
                whole = whole.max(frames);
                scratch.resize(frames * 2, 0.0);
                let ts = info.timestamp();
                // (on Windows cpal says how much it asks for, not how much is played before it)
                let lat = if cfg!(windows) { (whole - frames) as f64 / rate as f64 + 0.01 } else { ts.playback.duration_since(&ts.callback).map(|d| d.as_secs_f64()).unwrap_or(0.0) };
                me.fill(&mut scratch, rate, lat);
                for (i, fr) in data.chunks_mut(ch).enumerate() {
                    let (l, r) = (scratch[i * 2], scratch[i * 2 + 1]);
                    if ch == 1 {
                        fr[0] = T::from_sample((l + r) * 0.5);
                    } else {
                        fr[0] = T::from_sample(l);
                        fr[1] = T::from_sample(r);
                        for x in fr[2..].iter_mut() { *x = T::from_sample(0.0f32); }
                    }
                }
            },
            move |_e| me2.err.store(true, Ordering::Relaxed),
            None,
        ).map_err(|e| e.to_string())
    }
}

/// the sound devices, as JSON: [{"name":"..","default":true}]
pub fn devices_json() -> String {
    let host = cpal::default_host();
    let def = host.default_output_device().and_then(|d| d.name().ok());
    let mut s = String::from("[");
    if let Ok(list) = host.output_devices() {
        for (i, d) in list.enumerate() {
            let Ok(n) = d.name() else { continue };
            if i > 0 && s.len() > 1 { s.push(','); }
            s.push_str("{\"name\":\"");
            for c in n.chars() {
                match c {
                    '"' => s.push_str("\\\""),
                    '\\' => s.push_str("\\\\"),
                    c if (c as u32) < 0x20 => s.push_str(&format!("\\u{:04x}", c as u32)),
                    c => s.push(c),
                }
            }
            s.push_str(&format!("\",\"default\":{}}}", def.as_deref() == Some(n.as_str())));
        }
    }
    s.push(']');
    s
}

// ------------------------------------------------------------------ decoding

struct Swr {
    ctx: *mut sys::SwrContext,
    key: (i32, i32, i32, i32),
}

impl Swr {
    unsafe fn ensure(&mut self, f: *const sys::AVFrame, out_rate: i32) -> bool {
        let key = ((*f).format, (*f).sample_rate, (*f).ch_layout.nb_channels, out_rate);
        if !self.ctx.is_null() && key == self.key { return true; }
        sys::swr_free(&mut self.ctx);
        let mut out_layout: sys::AVChannelLayout = std::mem::zeroed();
        sys::av_channel_layout_default(&mut out_layout, 2);
        let mut in_layout: sys::AVChannelLayout = std::mem::zeroed();
        if (*f).ch_layout.order == sys::AVChannelOrder::AV_CHANNEL_ORDER_UNSPEC {
            sys::av_channel_layout_default(&mut in_layout, (*f).ch_layout.nb_channels.max(1));
        } else {
            sys::av_channel_layout_copy(&mut in_layout, &(*f).ch_layout);
        }
        let r = sys::swr_alloc_set_opts2(
            &mut self.ctx, &out_layout, sys::AVSampleFormat::AV_SAMPLE_FMT_FLT, out_rate,
            &in_layout, std::mem::transmute::<i32, sys::AVSampleFormat>((*f).format), (*f).sample_rate, 0, null_mut(),
        );
        sys::av_channel_layout_uninit(&mut in_layout);
        sys::av_channel_layout_uninit(&mut out_layout);
        if r < 0 || self.ctx.is_null() || sys::swr_init(self.ctx) < 0 { sys::swr_free(&mut self.ctx); return false; }
        self.key = key;
        true
    }

    unsafe fn convert(&mut self, f: *const sys::AVFrame, out: &mut Vec<f32>) -> usize {
        let n = (*f).nb_samples;
        let cap = sys::swr_get_out_samples(self.ctx, n).max(0) as usize + 32;
        out.resize(cap * 2, 0.0);
        let mut o = [out.as_mut_ptr() as *mut u8];
        let got = sys::swr_convert(self.ctx, o.as_mut_ptr() as _, cap as i32, (*f).extended_data as _, n);
        let got = got.max(0) as usize;
        out.truncate(got * 2);
        got
    }
}

impl Drop for Swr {
    fn drop(&mut self) { unsafe { sys::swr_free(&mut self.ctx) } }
}

struct ADec {
    ctx: *mut sys::AVCodecContext,
    tb: sys::AVRational,
    swr: Swr,
    chain: Option<(Chain, u64)>,
    stretch: Option<Stretch>,
    stretching: bool,
    gen: u64,
    skip: f64,
    /// the content time of the next resampled sample, and of the next sample out to the device
    next: f64,
    play: f64,
    buf: Vec<f32>,
    st_out: Vec<f32>,
}

impl ADec {
    unsafe fn decode(&mut self, s: &Session, pkt: *const sys::AVPacket) {
        let r = sys::avcodec_send_packet(self.ctx, pkt);
        if r < 0 && r != eagain() && r != AVERROR_EOF { return; }
        loop {
            let f = Frame::new();
            let r = sys::avcodec_receive_frame(self.ctx, f.0);
            if r < 0 { return; }
            self.frame(s, &f);
        }
    }

    unsafe fn frame(&mut self, s: &Session, f: &Frame) {
        let out = &s.out;
        if out.failed.load(Ordering::Relaxed) { return; }
        // the device's rate (it may still be opening)
        let rate = loop {
            let r = out.rate.load(Ordering::Relaxed);
            if r > 0 && out.ok.load(Ordering::Relaxed) { break r; }
            if out.failed.load(Ordering::Relaxed) || s.aborted() || s.gen() != self.gen { return; }
            std::thread::sleep(Duration::from_millis(20));
        };
        let tune = s.tune();
        let p = 2f64.powf(tune.pitch / 12.0);
        // resampled to rate / p and played at rate: p times faster and higher; the speed change makes up the rest
        let r_out = (rate as f64 / p).round().max(8000.0) as i32;
        if !self.swr.ensure(f.0, r_out) { return; }
        let mut buf = std::mem::take(&mut self.buf);
        let n = self.swr.convert(f.0, &mut buf);
        if let Some(t) = frame_secs(f.0, self.tb) {
            if self.next.is_nan() || (t - self.next).abs() > 0.2 { self.next = t; }
        }
        if self.next.is_nan() { self.next = self.skip.max(0.0); }
        let mut from = 0usize;
        if self.next < self.skip {
            // a precise seek: what comes before the place asked for isn't heard
            let drop = ((self.skip - self.next) * r_out as f64) as usize;
            if drop >= n { self.next += n as f64 / r_out as f64; self.buf = buf; return; }
            from = drop;
            self.next += drop as f64 / r_out as f64;
        }
        let content = self.next;
        self.next += (n - from) as f64 / r_out as f64;
        let input = &buf[from * 2..n * 2];
        let speed = tune.speed.clamp(0.1, 8.0);
        let tempo = speed / p;
        let mut data: Vec<f32>;
        if (tempo - 1.0).abs() < 1e-3 {
            if self.stretching { self.stretching = false; }
            data = input.to_vec();
            self.play = content;
        } else {
            let st = self.stretch.get_or_insert_with(|| Stretch::new(rate as f64));
            if !self.stretching { st.reset(); self.stretching = true; self.play = content; }
            self.st_out.clear();
            st.process(input, tempo, &mut self.st_out);
            data = self.st_out.clone();
            // the speed change holds a little back: keep its time near the content's
            if (self.play - content).abs() > 0.3 { self.play = content; }
        }
        self.buf = buf;
        if data.is_empty() { return; }
        let ver = tune.ver;
        let fresh = match &self.chain { Some((c, v)) => *v != ver || c.rate() != rate as f64, None => true };
        if fresh { self.chain = Some((Chain::new(tune.sound.clone(), rate as f64), ver)); }
        if let Some((c, _)) = self.chain.as_mut() { c.process(&mut data); }
        let frames = data.len() / 2;
        let pts = self.play;
        self.play += frames as f64 / rate as f64 * speed;
        let gen = self.gen;
        out.push(Chunk { data, pos: 0, pts, tempo: speed, gen, rate }, &|| s.aborted() || s.gen() != gen);
    }
}

impl Drop for ADec {
    fn drop(&mut self) { unsafe { sys::avcodec_free_context(&mut self.ctx) } }
}

/// decodes the session's sound packets until it stops; a stream that can't be decoded is read and dropped
pub fn audio_loop(s: Arc<Session>, params: Params, tb: sys::AVRational, gen: u64, skip: f64) {
    crate::prio::high();
    let ctx = unsafe {
        let codec = sys::avcodec_find_decoder((*params.0).codec_id);
        if codec.is_null() { null_mut() } else {
            let c = sys::avcodec_alloc_context3(codec);
            sys::avcodec_parameters_to_context(c, params.0);
            (*c).pkt_timebase = tb;
            let mut c2 = c;
            if sys::avcodec_open2(c, codec, null_mut()) < 0 { sys::avcodec_free_context(&mut c2); null_mut() } else { c }
        }
    };
    if ctx.is_null() {
        s.no_sound();
        while let Some(it) = s.aq.pop() {
            if let Item::Eof = it { s.audio_done(s.gen()); }
        }
        return;
    }
    let mut d = ADec {
        ctx, tb, swr: Swr { ctx: null_mut(), key: (0, 0, 0, 0) }, chain: None, stretch: None, stretching: false,
        gen, skip, next: f64::NAN, play: 0.0, buf: Vec::new(), st_out: Vec::new(),
    };
    while let Some(it) = s.aq.pop() {
        match it {
            Item::Pkt(p, ..) => unsafe { d.decode(&s, p.0) },
            Item::Flush(g, t) => unsafe {
                sys::avcodec_flush_buffers(d.ctx);
                // the resampler's leftovers belong to the old place
                sys::swr_free(&mut d.swr.ctx);
                if let Some(st) = d.stretch.as_mut() { st.reset(); }
                d.stretching = false;
                d.gen = g;
                d.skip = t;
                d.next = f64::NAN;
            },
            Item::Eof => unsafe {
                d.decode(&s, null());
                sys::avcodec_flush_buffers(d.ctx);
                s.out.set_eof(d.gen);
                s.audio_done(d.gen);
            },
        }
        if s.aborted() { break; }
    }
}
