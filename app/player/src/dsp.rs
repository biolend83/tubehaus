//! The sound effects, on interleaved stereo f32: the equalizer, loudness matching (a gain), the stereo width and
//! balance, the night mode's compressor, and the speed change that keeps the pitch (WSOLA).
//! They match what mpv's FFmpeg filters did for the app (volume, lowshelf/equalizer/highshelf, pan, acompressor).

use std::f64::consts::PI;

/// the equalizer's bands, as the app's SOUND_BANDS
pub const BANDS: [f64; 10] = [31.0, 62.0, 125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0, 8000.0, 16000.0];

/// what the app sets (SoundFx)
#[derive(Clone, Debug, PartialEq)]
pub struct SoundParams {
    pub gain_db: f32,
    pub eq: [f32; 10],
    /// 100 = as it is, 0 = mono, 200 = twice as wide
    pub width: i32,
    /// -100 left .. 100 right
    pub balance: i32,
    pub night: bool,
}

impl Default for SoundParams {
    fn default() -> Self { SoundParams { gain_db: 0.0, eq: [0.0; 10], width: 100, balance: 0, night: false } }
}

/// one RBJ (Audio EQ Cookbook) filter, both channels
#[derive(Clone, Debug)]
pub struct Biquad {
    b0: f64, b1: f64, b2: f64, a1: f64, a2: f64,
    z: [[f64; 2]; 2],
}

impl Biquad {
    fn new(b0: f64, b1: f64, b2: f64, a0: f64, a1: f64, a2: f64) -> Self {
        Biquad { b0: b0 / a0, b1: b1 / a0, b2: b2 / a0, a1: a1 / a0, a2: a2 / a0, z: [[0.0; 2]; 2] }
    }

    /// FFmpeg's equalizer with t=q: a peak of [g] dB at [f], Q [q]
    pub fn peak(rate: f64, f: f64, q: f64, g: f64) -> Self {
        let a = 10f64.powf(g / 40.0);
        let w = 2.0 * PI * f / rate;
        let alpha = w.sin() / (2.0 * q);
        let c = w.cos();
        Self::new(1.0 + alpha * a, -2.0 * c, 1.0 - alpha * a, 1.0 + alpha / a, -2.0 * c, 1.0 - alpha / a)
    }

    /// a shelf below (low) or above [f], slope 1 (FFmpeg's lowshelf/highshelf defaults)
    pub fn shelf(rate: f64, f: f64, g: f64, low: bool) -> Self {
        let a = 10f64.powf(g / 40.0);
        let w = 2.0 * PI * f / rate;
        let c = w.cos();
        // slope 1: sqrt((A + 1/A)(1/S - 1) + 2) = sqrt(2)
        let alpha = w.sin() / 2.0 * std::f64::consts::SQRT_2;
        let s = 2.0 * a.sqrt() * alpha;
        if low {
            Self::new(
                a * ((a + 1.0) - (a - 1.0) * c + s), 2.0 * a * ((a - 1.0) - (a + 1.0) * c), a * ((a + 1.0) - (a - 1.0) * c - s),
                (a + 1.0) + (a - 1.0) * c + s, -2.0 * ((a - 1.0) + (a + 1.0) * c), (a + 1.0) + (a - 1.0) * c - s,
            )
        } else {
            Self::new(
                a * ((a + 1.0) + (a - 1.0) * c + s), -2.0 * a * ((a - 1.0) + (a + 1.0) * c), a * ((a + 1.0) + (a - 1.0) * c - s),
                (a + 1.0) - (a - 1.0) * c + s, 2.0 * ((a - 1.0) - (a + 1.0) * c), (a + 1.0) - (a - 1.0) * c - s,
            )
        }
    }

    #[inline]
    fn run(&mut self, ch: usize, x: f64) -> f64 {
        // transposed direct form II
        let z = &mut self.z[ch];
        let y = self.b0 * x + z[0];
        z[0] = self.b1 * x - self.a1 * y + z[1];
        z[1] = self.b2 * x - self.a2 * y;
        y
    }

    pub fn process(&mut self, buf: &mut [f32]) {
        for fr in buf.chunks_exact_mut(2) {
            fr[0] = self.run(0, fr[0] as f64) as f32;
            fr[1] = self.run(1, fr[1] as f64) as f32;
        }
    }
}

/// FFmpeg's acompressor=threshold=-28dB:ratio=4:attack=5:release=250:makeup=7dB, on the louder channel
#[derive(Clone, Debug)]
pub struct Compressor {
    env: f64,
    att: f64,
    rel: f64,
    thr: f64,
    ratio: f64,
    makeup: f64,
}

impl Compressor {
    pub fn night(rate: f64) -> Self {
        Compressor {
            env: 0.0,
            att: (-1.0 / (0.005 * rate)).exp(),
            rel: (-1.0 / (0.250 * rate)).exp(),
            thr: 10f64.powf(-28.0 / 20.0),
            ratio: 4.0,
            makeup: 10f64.powf(7.0 / 20.0),
        }
    }

    pub fn process(&mut self, buf: &mut [f32]) {
        for fr in buf.chunks_exact_mut(2) {
            let x = (fr[0].abs().max(fr[1].abs())) as f64;
            let k = if x > self.env { self.att } else { self.rel };
            self.env = x + k * (self.env - x);
            let g = if self.env > self.thr { (self.thr / self.env).powf(1.0 - 1.0 / self.ratio) } else { 1.0 };
            let g = (g * self.makeup) as f32;
            fr[0] *= g;
            fr[1] *= g;
        }
    }
}

/// everything after the speed change, rebuilt when the settings or the rate change
pub struct Chain {
    pub params: SoundParams,
    rate: f64,
    gain: f32,
    eq: Vec<Biquad>,
    pan: Option<[f32; 4]>,
    night: Option<Compressor>,
}

impl Chain {
    pub fn new(params: SoundParams, rate: f64) -> Self {
        let eq_on = params.eq.iter().any(|g| *g != 0.0);
        // the app sends the gain with the equalizer's headroom already in it (SoundFx.headroomDb)
        let gain_db = params.gain_db;
        let mut eq = Vec::new();
        if eq_on {
            for (i, hz) in BANDS.iter().enumerate() {
                let g = params.eq[i] as f64;
                if g == 0.0 || *hz >= rate / 2.0 { continue; }
                eq.push(match i {
                    0 => Biquad::shelf(rate, *hz, g, true),
                    9 => Biquad::shelf(rate, *hz, g, false),
                    _ => Biquad::peak(rate, *hz, 1.1, g),
                });
            }
        }
        let pan = if params.width != 100 || params.balance != 0 {
            let w = params.width as f32 / 100.0;
            let a = (1.0 + w) / 2.0;
            let b = (1.0 - w) / 2.0;
            let bal = params.balance as f32 / 100.0;
            let gl = if bal > 0.0 { 1.0 - bal } else { 1.0 };
            let gr = if bal < 0.0 { 1.0 + bal } else { 1.0 };
            Some([a * gl, b * gl, b * gr, a * gr])
        } else { None };
        let night = if params.night { Some(Compressor::night(rate)) } else { None };
        Chain { params, rate, gain: 10f32.powf(gain_db / 20.0), eq, pan, night }
    }

    pub fn rate(&self) -> f64 { self.rate }

    pub fn process(&mut self, buf: &mut [f32]) {
        if self.gain != 1.0 { for x in buf.iter_mut() { *x *= self.gain; } }
        for f in self.eq.iter_mut() { f.process(buf); }
        if let Some(m) = self.pan {
            for fr in buf.chunks_exact_mut(2) {
                let (l, r) = (fr[0], fr[1]);
                fr[0] = m[0] * l + m[1] * r;
                fr[1] = m[2] * l + m[3] * r;
            }
        }
        if let Some(c) = self.night.as_mut() { c.process(buf); }
    }
}

/// The speed change that keeps the pitch: WSOLA (waveform-similarity overlap-add) on stereo. Each output step
/// takes the piece of input near where the speed puts it whose shape best continues the last piece, and
/// cross-fades it in, so no click or echo where they meet.
pub struct Stretch {
    /// frames in a piece, and half of that (the step out)
    n: usize,
    hop: usize,
    /// how far either side of its ideal place a piece is looked for
    search: usize,
    win: Vec<f32>,
    /// interleaved input not used up yet; [base] is its first frame's number since the start
    input: Vec<f32>,
    base: usize,
    /// where the next piece would ideally start (input frames since the start)
    ideal: f64,
    /// where the last piece started, and its second half (windowed) waiting to be added to the next one
    prev: Option<usize>,
    tail: Vec<f32>,
}

impl Stretch {
    pub fn new(rate: f64) -> Self {
        let n = ((rate * 0.030) as usize).max(64) & !1;
        let hop = n / 2;
        let win = (0..n).map(|i| (0.5 - 0.5 * (2.0 * PI * i as f64 / n as f64).cos()) as f32).collect();
        Stretch { n, hop, search: (rate * 0.012) as usize, win, input: Vec::new(), base: 0, ideal: 0.0, prev: None, tail: vec![0.0; hop * 2] }
    }

    pub fn reset(&mut self) {
        self.input.clear();
        self.base = 0;
        self.ideal = 0.0;
        self.prev = None;
        self.tail.iter_mut().for_each(|x| *x = 0.0);
    }

    fn frames(&self) -> usize { self.input.len() / 2 }

    /// mono, for comparing shapes
    #[inline]
    fn mono(&self, frame: usize) -> f32 {
        let i = (frame - self.base) * 2;
        self.input[i] + self.input[i + 1]
    }

    /// adds [inp] and gives what comes out at [tempo] (content seconds per second played, e.g. 1.5)
    pub fn process(&mut self, inp: &[f32], tempo: f64, out: &mut Vec<f32>) {
        self.input.extend_from_slice(inp);
        let (n, hop, search) = (self.n, self.hop, self.search);
        loop {
            let ideal = self.ideal.round() as usize;
            // the natural continuation of the last piece: where it would have gone on to
            let target = self.prev.map(|p| p + hop);
            let lo = ideal.saturating_sub(search).max(self.base);
            let hi = ideal + search;
            let need = hi.max(target.unwrap_or(0)) + n;
            if need > self.base + self.frames() { break; }
            let start = match target {
                None => ideal.max(self.base),
                Some(t) => {
                    // the offset whose first half looks most like the continuation (every 4th frame, normalized)
                    let mut best = ideal.clamp(lo, hi);
                    let mut best_score = f32::MIN;
                    let mut d = lo;
                    while d <= hi {
                        let (mut xy, mut xx) = (0f32, 1e-9f32);
                        let mut k = 0;
                        while k < hop {
                            let x = self.mono(d + k);
                            xy += x * self.mono(t + k);
                            xx += x * x;
                            k += 4;
                        }
                        let s = xy / xx.sqrt();
                        if s > best_score { best_score = s; best = d; }
                        d += 2;
                    }
                    best
                }
            };
            // first half of the piece, windowed, onto the last piece's second half
            let o = (start - self.base) * 2;
            for k in 0..hop {
                let w = self.win[k];
                out.push(self.tail[k * 2] + self.input[o + k * 2] * w);
                out.push(self.tail[k * 2 + 1] + self.input[o + k * 2 + 1] * w);
            }
            for k in 0..hop {
                let w = self.win[hop + k];
                self.tail[k * 2] = self.input[o + (hop + k) * 2] * w;
                self.tail[k * 2 + 1] = self.input[o + (hop + k) * 2 + 1] * w;
            }
            self.prev = Some(start);
            self.ideal += hop as f64 * tempo;
            // what no later piece can reach any more
            let keep = (self.ideal.floor() as usize).saturating_sub(search).min(start + hop);
            if keep > self.base + 4 * n {
                let drop = keep - self.base;
                self.input.drain(..drop * 2);
                self.base = keep;
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sine(rate: f64, hz: f64, secs: f64) -> Vec<f32> {
        let n = (rate * secs) as usize;
        let mut v = Vec::with_capacity(n * 2);
        for i in 0..n {
            let x = (2.0 * PI * hz * i as f64 / rate).sin() as f32 * 0.5;
            v.push(x);
            v.push(x);
        }
        v
    }

    #[test]
    fn stretch_length_follows_tempo() {
        for tempo in [0.5, 1.0, 1.5, 2.0, 3.0] {
            let mut s = Stretch::new(48000.0);
            let inp = sine(48000.0, 440.0, 4.0);
            let mut out = Vec::new();
            for c in inp.chunks(2048) { s.process(c, tempo, &mut out); }
            let got = out.len() as f64 / 2.0 / 48000.0;
            let want = 4.0 / tempo;
            assert!((got - want).abs() < 0.1, "tempo {tempo}: {got} s, wanted {want}");
        }
    }

    #[test]
    fn stretch_keeps_pitch() {
        // zero crossings per second of the output stay those of 440 Hz
        let mut s = Stretch::new(48000.0);
        let inp = sine(48000.0, 440.0, 3.0);
        let mut out = Vec::new();
        s.process(&inp, 1.5, &mut out);
        let l: Vec<f32> = out.chunks(2).map(|c| c[0]).skip(4800).collect();
        let crossings = l.windows(2).filter(|w| w[0] < 0.0 && w[1] >= 0.0).count() as f64;
        let hz = crossings / (l.len() as f64 / 48000.0);
        assert!((hz - 440.0).abs() < 15.0, "{hz} Hz");
    }

    #[test]
    fn flat_chain_changes_nothing() {
        let mut c = Chain::new(SoundParams::default(), 48000.0);
        let mut b = sine(48000.0, 1000.0, 0.1);
        let a = b.clone();
        c.process(&mut b);
        assert_eq!(a, b);
    }

    #[test]
    fn peak_boosts_its_band() {
        let mut p = SoundParams::default();
        p.eq[5] = 6.0;
        p.gain_db = -6.0;
        let mut c = Chain::new(p, 48000.0);
        let mut b = sine(48000.0, 1000.0, 0.5);
        c.process(&mut b);
        // +6 dB on the band, -6 dB before it: about as loud as before
        let peak = b[24000..].iter().cloned().fold(0f32, |m, x| m.max(x.abs()));
        assert!((peak - 0.5).abs() < 0.05, "{peak}");
    }

    #[test]
    fn shelves_are_stable() {
        let mut lo = Biquad::shelf(48000.0, 31.0, 12.0, true);
        let mut hi = Biquad::shelf(48000.0, 16000.0, -12.0, false);
        let mut b = sine(48000.0, 100.0, 1.0);
        lo.process(&mut b);
        hi.process(&mut b);
        assert!(b.iter().all(|x| x.is_finite() && x.abs() < 4.0));
    }
}
