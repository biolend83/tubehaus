//! The Picture button (brightness, contrast, saturation, gamma, sharpness), on a frame already scaled into the
//! app's memory: R, G, B and an unused byte per pixel. The same curves as FFmpeg's eq and unsharp that mpv ran.

#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub struct PictureParams {
    /// each -100..100, 0 = as it is (sharpness 0..100)
    pub brightness: i32,
    pub contrast: i32,
    pub saturation: i32,
    pub gamma: i32,
    pub sharpness: i32,
}

impl PictureParams {
    pub fn neutral(&self) -> bool { *self == PictureParams::default() }
}

pub struct Picture {
    params: PictureParams,
    lut: [u8; 256],
    sat: f32,
    sharp: f32,
    blur: Vec<u8>,
}

impl Picture {
    pub fn new(p: PictureParams) -> Self {
        // FFmpeg's eq: (x - 0.5) * contrast + 0.5 + brightness, then gamma; the app's ranges as mpv was given them
        let brightness = p.brightness as f64 / 100.0 * 0.3;
        let contrast = 1.0 + p.contrast as f64 / 100.0 * 0.6;
        let gamma = 2f64.powf(p.gamma as f64 / 100.0);
        let mut lut = [0u8; 256];
        for (i, v) in lut.iter_mut().enumerate() {
            let x = i as f64 / 255.0;
            let y = ((x - 0.5) * contrast + 0.5 + brightness).clamp(0.0, 1.0).powf(1.0 / gamma);
            *v = (y * 255.0).round() as u8;
        }
        Picture { params: p, lut, sat: 1.0 + p.saturation as f32 / 100.0, sharp: p.sharpness as f32 / 100.0 * 1.5, blur: Vec::new() }
    }

    pub fn params(&self) -> PictureParams { self.params }

    pub fn apply(&mut self, buf: &mut [u8], w: usize, h: usize, stride: usize) {
        let p = self.params;
        if p.neutral() { return; }
        if p.sharpness > 0 { self.sharpen(buf, w, h, stride); }
        let tone = p.brightness != 0 || p.contrast != 0 || p.gamma != 0;
        let sat = p.saturation != 0;
        for y in 0..h {
            let row = &mut buf[y * stride..y * stride + w * 4];
            for px in row.chunks_exact_mut(4) {
                if tone {
                    px[0] = self.lut[px[0] as usize];
                    px[1] = self.lut[px[1] as usize];
                    px[2] = self.lut[px[2] as usize];
                }
                if sat {
                    let (r, g, b) = (px[0] as f32, px[1] as f32, px[2] as f32);
                    let l = 0.2126 * r + 0.7152 * g + 0.0722 * b;
                    px[0] = (l + (r - l) * self.sat).clamp(0.0, 255.0) as u8;
                    px[1] = (l + (g - l) * self.sat).clamp(0.0, 255.0) as u8;
                    px[2] = (l + (b - l) * self.sat).clamp(0.0, 255.0) as u8;
                }
            }
        }
    }

    /// unsharp mask: x + amount * (x - blur(x)), the blur a 3x3 box
    fn sharpen(&mut self, buf: &mut [u8], w: usize, h: usize, stride: usize) {
        if w < 3 || h < 3 { return; }
        self.blur.resize(stride * h, 0);
        let src = &*buf;
        let blur = &mut self.blur;
        for y in 1..h - 1 {
            for x in 1..w - 1 {
                for c in 0..3 {
                    let mut s = 0u32;
                    for dy in 0..3 {
                        let o = (y + dy - 1) * stride + (x - 1) * 4 + c;
                        s += src[o] as u32 + src[o + 4] as u32 + src[o + 8] as u32;
                    }
                    blur[y * stride + x * 4 + c] = (s / 9) as u8;
                }
            }
        }
        let a = self.sharp;
        for y in 1..h - 1 {
            for x in 1..w - 1 {
                for c in 0..3 {
                    let o = y * stride + x * 4 + c;
                    let v = buf[o] as f32;
                    buf[o] = (v + a * (v - self.blur[o] as f32)).clamp(0.0, 255.0) as u8;
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn neutral_does_nothing() {
        let mut p = Picture::new(PictureParams::default());
        let mut b: Vec<u8> = (0..64u32).map(|i| (i * 4) as u8).collect();
        let a = b.clone();
        p.apply(&mut b, 4, 4, 16);
        assert_eq!(a, b);
    }

    #[test]
    fn brightness_lifts_and_saturation_zero_is_grey() {
        let mut p = Picture::new(PictureParams { brightness: 50, saturation: -100, ..Default::default() });
        let mut b = vec![200u8, 50, 50, 0, 10, 10, 10, 0];
        p.apply(&mut b, 2, 1, 8);
        assert_eq!(b[0], b[1]);
        assert_eq!(b[1], b[2]);
        assert!(b[4] > 10);
    }
}
