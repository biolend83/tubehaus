//! A decoded picture as the graphics card takes it: its planes where the decoder left them, and how their numbers become
//! red, green and blue. The app uploads them and lets the card do the colours and the scaling (../window/src/gpu.rs), which
//! the processor does otherwise ([crate::video::Scaler]).

use crate::tonemap::Curve;
use std::ffi::c_void;
use std::sync::atomic::{AtomicBool, Ordering};

/// The window can take pictures from the graphics card that decoded them (../window/src/passage.rs): then they stay there,
/// and aren't copied to the computer's memory and back.
static STAYS: AtomicBool = AtomicBool::new(false);
pub fn set_stays(on: bool) { STAYS.store(on, Ordering::Relaxed); }
pub fn stays() -> bool { STAYS.load(Ordering::Relaxed) }

/// A picture where the card left it (Windows, Direct3D 11): one of a row of textures, and the card's own things. They are
/// there for as long as the picture is.
#[derive(Clone, Copy, Debug)]
pub struct OnCard {
    pub device: *mut c_void,
    pub context: *mut c_void,
    pub texture: *mut c_void,
    pub index: u32,
    /// the card's numbers times this are 0..1 of what the bits can hold
    pub factor: f32,
    /// only one may speak to the card at a time: between these two
    pub lock: unsafe extern "C" fn(*mut c_void),
    pub unlock: unsafe extern "C" fn(*mut c_void),
    pub key: *mut c_void,
}

#[derive(Clone, Copy, Debug)]
pub struct Plane {
    pub data: *const u8,
    /// bytes a row
    pub stride: usize,
    pub w: i32,
    pub h: i32,
    /// numbers a pixel: 2 where both colour differences are in one plane
    pub samples: i32,
}

impl Default for Plane {
    fn default() -> Self { Plane { data: std::ptr::null(), stride: 0, w: 0, h: 0, samples: 0 } }
}

#[derive(Clone, Copy, Debug)]
pub struct Planes {
    pub w: i32,
    pub h: i32,
    /// its shape on screen, width / height
    pub dar: f32,
    /// two bytes a number instead of one
    pub deep: bool,
    pub planes: [Plane; 3],
    pub count: usize,
    pub colour: Colour,
    pub hdr: Option<Curve>,
    /// still on the card: then the planes have sizes and nothing in them, and [colour] is for what [OnCard::factor] makes
    pub card: Option<OnCard>,
}

/// rgb = matrix * (yuv * scale - offset), the numbers read as 0..1 of what a byte (or two) can hold
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Colour {
    pub scale: f32,
    pub offset: [f32; 3],
    /// column by column, as OpenGL has it
    pub matrix: [f32; 9],
}

/// the video's colours as FFmpeg numbers them: BT.709 for HD unless it says otherwise, else the old SD ones
pub fn matrix_of(said: i32, height: i32) -> i32 {
    match said {
        1 => 1,
        5 | 6 => 5,
        7 => 7,
        9 | 10 => 9,
        _ => if height >= 720 { 1 } else { 5 },
    }
}

/// [matrix]: from [matrix_of]; [high]: the bits are the upper ones of the two bytes
pub fn colour(matrix: i32, full: bool, bits: u32, high: bool) -> Colour {
    let (kr, kb) = match matrix { 1 => (0.2126, 0.0722), 7 => (0.212, 0.087), 9 => (0.2627, 0.0593), _ => (0.299, 0.114) };
    let kg = 1.0 - kr - kb;
    let most = ((1u32 << bits) - 1) as f32;
    let scale = if bits <= 8 { 1.0 } else if high { 65535.0 / ((1u32 << (16 - bits)) as f32 * most) } else { 65535.0 / most };
    let step = (1u32 << (bits - 8)) as f32;
    // black and the reach of the brightness, and of the differences
    let (black, y, c) = if full { (0.0, 1.0, 1.0) } else { (16.0 * step / most, most / (219.0 * step), most / (224.0 * step)) };
    let middle = 128.0 * step / most;
    Colour {
        scale,
        offset: [black, middle, middle],
        matrix: [
            y, y, y,
            0.0, -2.0 * kb * (1.0 - kb) / kg * c, 2.0 * (1.0 - kb) * c,
            2.0 * (1.0 - kr) * c, -2.0 * kr * (1.0 - kr) / kg * c, 0.0,
        ],
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn rgb(c: &Colour, yuv: [f32; 3]) -> [f32; 3] {
        let v: Vec<f32> = (0..3).map(|i| yuv[i] * c.scale - c.offset[i]).collect();
        [0, 1, 2].map(|r| (0..3).map(|k| c.matrix[k * 3 + r] * v[k]).sum())
    }

    fn near(a: [f32; 3], b: [f32; 3]) { for i in 0..3 { assert!((a[i] - b[i]).abs() < 0.006, "{a:?} {b:?}"); } }

    #[test]
    fn black_white_and_red() {
        let c = colour(1, false, 8, false);
        near(rgb(&c, [16.0 / 255.0, 128.0 / 255.0, 128.0 / 255.0]), [0.0; 3]);
        near(rgb(&c, [235.0 / 255.0, 128.0 / 255.0, 128.0 / 255.0]), [1.0; 3]);
        // BT.709's red: 63, 102, 240
        near(rgb(&c, [63.0 / 255.0, 102.0 / 255.0, 240.0 / 255.0]), [1.0, 0.0, 0.0]);
        // BT.601's: 81, 90, 240
        near(rgb(&colour(5, false, 8, false), [81.0 / 255.0, 90.0 / 255.0, 240.0 / 255.0]), [1.0, 0.0, 0.0]);
    }

    #[test]
    fn ten_bits_in_either_half() {
        let (low, high) = (colour(9, false, 10, false), colour(9, false, 10, true));
        near(rgb(&low, [940.0 / 65535.0, 512.0 / 65535.0, 512.0 / 65535.0]), [1.0; 3]);
        near(rgb(&high, [(940 << 6) as f32 / 65535.0, (512 << 6) as f32 / 65535.0, (512 << 6) as f32 / 65535.0]), [1.0; 3]);
    }

    #[test]
    fn full_range() {
        near(rgb(&colour(5, true, 8, false), [1.0, 128.0 / 255.0, 128.0 / 255.0]), [1.0; 3]);
        near(rgb(&colour(5, true, 8, false), [0.0, 128.0 / 255.0, 128.0 / 255.0]), [0.0; 3]);
    }
}
