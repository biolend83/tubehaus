//! HDR pictures (PQ or HLG, BT.2020 colours) shown on an ordinary screen: the frame comes scaled as 16-bit R'G'B'
//! still in its own curve and colours; here it becomes light, moves into BT.709 colours, is pressed from the
//! video's range of brightness into the screen's, and gets the screen's curve, into the app's R G B x bytes.

/// SDR white in nits (ITU-R BT.2408): where the HDR picture's paper white lands
const WHITE: f32 = 203.0;
/// what most HDR videos are graded for, the brightest that is kept apart from white
const PEAK: f32 = 1000.0;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Curve { Pq, Hlg }

impl Curve {
    /// FFmpeg's transfer characteristic: SMPTE 2084 (16) or ARIB STD-B67 (18); else not HDR
    pub fn from_trc(trc: i32) -> Option<Curve> {
        match trc { 16 => Some(Curve::Pq), 18 => Some(Curve::Hlg), _ => None }
    }
}

pub struct ToneMap {
    curve: Curve,
    /// 16-bit code → light, 1.0 = SDR white (one channel at a time; HLG's system gamma comes later)
    light: Vec<f32>,
    /// light 0..1 in 4096 steps → the screen's 8-bit value
    out: Vec<u8>,
}

// BT.2020 → BT.709, in light
const M: [[f32; 3]; 3] = [
    [1.6605, -0.5876, -0.0728],
    [-0.1246, 1.1329, -0.0083],
    [-0.0182, -0.1006, 1.1187],
];

fn pq_eotf(e: f32) -> f32 {
    // SMPTE ST 2084: signal 0..1 → nits
    const M1: f32 = 2610.0 / 16384.0;
    const M2: f32 = 2523.0 / 4096.0 * 128.0;
    const C1: f32 = 3424.0 / 4096.0;
    const C2: f32 = 2413.0 / 4096.0 * 32.0;
    const C3: f32 = 2392.0 / 4096.0 * 32.0;
    let p = e.max(0.0).powf(1.0 / M2);
    let n = (p - C1).max(0.0) / (C2 - C3 * p);
    n.powf(1.0 / M1) * 10000.0
}

fn hlg_inverse_oetf(e: f32) -> f32 {
    // ARIB STD-B67: signal 0..1 → scene light 0..1
    const A: f32 = 0.178_832_77;
    const B: f32 = 0.284_668_92;
    const C: f32 = 0.559_910_7;
    if e <= 0.5 { e * e / 3.0 } else { (((e - C) / A).exp() + B) / 12.0 }
}

impl ToneMap {
    pub fn new(curve: Curve) -> Self {
        let light = (0..65536u32).map(|i| {
            let e = i as f32 / 65535.0;
            match curve {
                Curve::Pq => pq_eotf(e) / WHITE,
                Curve::Hlg => hlg_inverse_oetf(e),
            }
        }).collect();
        // the screen: sRGB's curve
        let out = (0..4096u32).map(|i| {
            let l = i as f32 / 4095.0;
            let v = if l <= 0.003_130_8 { l * 12.92 } else { 1.055 * l.powf(1.0 / 2.4) - 0.055 };
            (v * 255.0).round().clamp(0.0, 255.0) as u8
        }).collect();
        ToneMap { curve, light, out }
    }

    pub fn curve(&self) -> Curve { self.curve }

    /// one pixel: 16-bit R'G'B' → 8-bit R, G, B
    #[inline]
    fn pixel(&self, r: u16, g: u16, b: u16) -> [u8; 3] {
        let (mut r, mut g, mut b) = (self.light[r as usize], self.light[g as usize], self.light[b as usize]);
        if self.curve == Curve::Hlg {
            // HLG's system gamma (1.2 on a 1000-nit screen) from the scene's brightness, then into SDR white's scale
            let y = (0.2627 * r + 0.6780 * g + 0.0593 * b).max(1e-6);
            let k = y.powf(0.2) * PEAK / WHITE;
            r *= k; g *= k; b *= k;
        }
        let rr = M[0][0] * r + M[0][1] * g + M[0][2] * b;
        let gg = M[1][0] * r + M[1][1] * g + M[1][2] * b;
        let bb = M[2][0] * r + M[2][1] * g + M[2][2] * b;
        let (rr, gg, bb) = (rr.max(0.0), gg.max(0.0), bb.max(0.0));
        // pressed by the brightest channel (extended Reinhard): white stays white, the peak lands at 1, colours keep their hue
        let m = rr.max(gg).max(bb);
        let s = if m > 0.0 {
            let lmax = PEAK / WHITE;
            (1.0 + m / (lmax * lmax)) / (1.0 + m)
        } else { 1.0 };
        let q = |v: f32| self.out[((v * s).min(1.0) * 4095.0) as usize];
        [q(rr), q(gg), q(bb)]
    }

    /// [src]: 16-bit R, G, B per pixel ([src_stride] values a row); into [dst] R G B x ([stride] bytes a row)
    pub fn apply(&self, src: &[u16], src_stride: usize, dst: &mut [u8], w: usize, h: usize, stride: usize) {
        let rows = |src: &[u16], dst: &mut [u8], n: usize| {
            for y in 0..n {
                let s = &src[y * src_stride..y * src_stride + w * 3];
                let d = &mut dst[y * stride..y * stride + w * 4];
                for x in 0..w {
                    let p = self.pixel(s[x * 3], s[x * 3 + 1], s[x * 3 + 2]);
                    d[x * 4..x * 4 + 3].copy_from_slice(&p);
                }
            }
        };
        let threads = std::thread::available_parallelism().map(|n| n.get()).unwrap_or(1).min(4);
        if threads < 2 || w * h < 640 * 360 {
            rows(src, dst, h);
            return;
        }
        let per = h.div_ceil(threads);
        std::thread::scope(|sc| {
            let mut src = src;
            let mut dst = dst;
            let mut left = h;
            while left > 0 {
                let n = per.min(left);
                let (s, s_rest) = src.split_at(if left > n { n * src_stride } else { src.len() });
                let (d, d_rest) = dst.split_at_mut(if left > n { n * stride } else { dst.len() });
                src = s_rest;
                dst = d_rest;
                left -= n;
                sc.spawn(move || rows(s, d, n));
            }
        });
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pq_reference_points() {
        // 58% PQ ≈ 203 nits (SDR white), 75% ≈ 1000 nits
        assert!((pq_eotf(0.5807) - 203.0).abs() < 3.0);
        assert!((pq_eotf(0.7518) - 1000.0).abs() < 15.0);
        assert_eq!(pq_eotf(0.0), 0.0);
    }

    #[test]
    fn white_grey_and_peak() {
        let t = ToneMap::new(Curve::Pq);
        let code = |nits: f32| {
            // the PQ signal for [nits], by search
            let (mut lo, mut hi) = (0.0f32, 1.0f32);
            for _ in 0..40 { let m = (lo + hi) / 2.0; if pq_eotf(m) < nits { lo = m } else { hi = m } }
            (lo * 65535.0) as u16
        };
        let w = t.pixel(code(203.0), code(203.0), code(203.0));
        let p = t.pixel(code(1000.0), code(1000.0), code(1000.0));
        let k = t.pixel(0, 0, 0);
        assert_eq!(k, [0, 0, 0]);
        // SDR white is bright but under the peak, which reaches full white; grey stays grey
        assert!(w[0] > 150 && w[0] < 250 && w[0] == w[1] && w[1] == w[2], "{w:?}");
        assert!(p[0] >= 253, "{p:?}");
    }

    #[test]
    fn hlg_white() {
        let t = ToneMap::new(Curve::Hlg);
        // HLG 75% is reference white
        let c = (0.75 * 65535.0) as u16;
        let w = t.pixel(c, c, c);
        assert!(w[0] > 150 && w[0] < 250, "{w:?}");
    }

    #[test]
    fn rows_in_parallel_match() {
        let t = ToneMap::new(Curve::Pq);
        let (w, h) = (700usize, 400usize);
        let src: Vec<u16> = (0..w * h * 3).map(|i| (i * 37 % 65536) as u16).collect();
        let mut a = vec![0u8; w * 4 * h];
        t.apply(&src, w * 3, &mut a, w, h, w * 4);
        let mut b = vec![0u8; w * 4 * h];
        for y in 0..h { for x in 0..w { let i = (y * w + x) * 3; let p = t.pixel(src[i], src[i + 1], src[i + 2]); b[(y * w + x) * 4..(y * w + x) * 4 + 3].copy_from_slice(&p); } }
        assert!(a == b);
    }
}
