//! What is done with a cover before it is shown in TubeHaus Music: the black bars round a video's picture cut off, its
//! colour for what is behind it, its light for the wall of Now playing, and four of them made into one for a playlist.
use slint::{Color, Image, Rgba8Pixel, SharedPixelBuffer};

type Pixels = SharedPixelBuffer<Rgba8Pixel>;

fn made(w: u32, h: u32, f: impl Fn(u32, u32) -> Rgba8Pixel) -> Image {
    let mut b = Pixels::new(w, h);
    for (i, p) in b.make_mut_slice().iter_mut().enumerate() { let i = i as u32; *p = f(i % w, i / w); }
    Image::from_rgba8(b)
}

/// YouTube puts a wide picture between two black bars to make it 4:3. Without them: a cover cut square out of it is the
/// album's own, not one with a bar over and under it.
pub(crate) fn neat(img: Image) -> Image {
    let s = img.size();
    if s.height < 60 || (s.width * 3).abs_diff(s.height * 4) > 8 { return img; }
    let Some(p) = img.to_rgba8() else { return img };
    let (w, h) = (s.width as usize, s.height as usize);
    let (all, bar) = (p.as_slice(), h / 8);
    // (one line over the edge of the bar is the picture's, and blurred into it)
    let dark = |y: usize| all[y * w..(y + 1) * w].iter().step_by(7).all(|x| x.r.max(x.g).max(x.b) < 28);
    if ![0, bar / 2, bar - 3, h - 1, h - bar / 2, h - bar + 2].into_iter().all(dark) { return img; }
    made(s.width, (h - 2 * bar) as u32, |x, y| all[(y as usize + bar) * w + x as usize])
}

/// A colour for what is behind a picture: the strongest of its own, neither too light nor too dark for words on it.
pub(crate) fn tint(img: &Image) -> Color {
    let Some(p) = img.to_rgba8() else { return Color::default() };
    let all = p.as_slice();
    // the circle of colours in twelve parts, and the greys: the part with the most colour in it wins
    let mut parts = [([0f32; 3], 0f32); 13];
    for x in all.iter().step_by((all.len() / 6_000).max(1)) {
        let c = [f32::from(x.r), f32::from(x.g), f32::from(x.b)];
        let (most, least) = (c[0].max(c[1]).max(c[2]), c[0].min(c[1]).min(c[2]));
        let (span, much) = (most - least, if most > 0.0 { (most - least) / most } else { 0.0 });
        let (at, w) = if much < 0.18 || most < 36.0 { (12, 0.05) } else {
            let hue = if most == c[0] { (c[1] - c[2]) / span } else if most == c[1] { 2.0 + (c[2] - c[0]) / span } else { 4.0 + (c[0] - c[1]) / span };
            ((hue.rem_euclid(6.0) * 2.0) as usize % 12, much * most / 255.0)
        };
        for (s, v) in parts[at].0.iter_mut().zip(c) { *s += v * w; }
        parts[at].1 += w;
    }
    let Some((sum, weight)) = parts.into_iter().max_by(|a, b| a.1.total_cmp(&b.1)).filter(|p| p.1 > 0.0) else { return Color::default() };
    let c = sum.map(|s| s / weight);
    let most = c[0].max(c[1]).max(c[2]).max(1.0);
    let to = most.clamp(88.0, 168.0) / most;
    Color::from_rgb_u8((c[0] * to) as u8, (c[1] * to) as u8, (c[2] * to) as u8)
}

/// Up to three pictures in circles, the first in the middle and the others looking out behind it: for what makes itself.
/// Round them it is clear, so a card's own colour is behind it.
pub(crate) fn station(of: &[Option<Image>]) -> Option<Image> {
    const W: u32 = 400;
    const SPOTS: [(f32, f32, f32); 3] = [(200.0, 196.0, 124.0), (50.0, 204.0, 84.0), (350.0, 204.0, 84.0)];
    let all: Vec<Option<Pixels>> = of.iter().take(3).map(|i| i.as_ref().and_then(Image::to_rgba8).filter(|p| p.width() > 0 && p.height() > 0)).collect();
    all.first()?.as_ref()?;
    // how much of this point a circle covers, its edge soft
    let inside = |x: u32, y: u32, (cx, cy, r): (f32, f32, f32)| (r + 0.5 - (x as f32 + 0.5 - cx).hypot(y as f32 + 0.5 - cy)).clamp(0.0, 1.0);
    let colour = |p: &Pixels, x: u32, y: u32, (cx, cy, r): (f32, f32, f32)| {
        let side = p.width().min(p.height());
        let at = |v: f32, c: f32| (((v - (c - r)) / (2.0 * r)).clamp(0.0, 0.999) * side as f32) as u32;
        let mut sum = [0u32; 3];
        for (dx, dy) in [(0.25, 0.25), (0.75, 0.25), (0.25, 0.75), (0.75, 0.75)] {
            let (px, py) = ((p.width() - side) / 2 + at(x as f32 + dx, cx), (p.height() - side) / 2 + at(y as f32 + dy, cy));
            let c = p.as_slice()[(py * p.width() + px) as usize];
            for (s, v) in sum.iter_mut().zip([c.r, c.g, c.b]) { *s += u32::from(v); }
        }
        sum.map(|s| (s / 4) as u8)
    };
    Some(made(W, W, |x, y| {
        let clear = Rgba8Pixel { r: 0, g: 0, b: 0, a: 0 };
        // (a thin ring of the card's colour between the middle one and the others)
        let gap = 1.0 - inside(x, y, (SPOTS[0].0, SPOTS[0].1, SPOTS[0].2 + 9.0));
        for (k, p) in all.iter().enumerate() {
            let much = inside(x, y, SPOTS[k]) * if k == 0 { 1.0 } else { gap };
            let Some(p) = p.as_ref().filter(|_| much > 0.0) else { continue };
            let [r, g, b] = colour(p, x, y, SPOTS[k]);
            return Rgba8Pixel { r, g, b, a: (much * 255.0) as u8 };
        }
        clear
    }))
}

/// A card's colour where it has no picture's: light, so dark words can be read on it, and always the same for the same one.
pub(crate) fn pastel(id: &str) -> Color {
    const ALL: [[u8; 3]; 8] = [[0x8F, 0xE8, 0xD8], [0xF7, 0xA6, 0xB6], [0xFF, 0xC2, 0x85], [0xB3, 0xC1, 0xFF], [0xF2, 0xDF, 0x74], [0xBF, 0xE6, 0x86], [0xDF, 0xB2, 0xF5], [0x97, 0xD5, 0xFA]];
    let [r, g, b] = ALL[id.bytes().fold(7usize, |n, b| n.wrapping_mul(31).wrapping_add(b.into())) % ALL.len()];
    Color::from_rgb_u8(r, g, b)
}

/// Four covers in one, each cut square.
pub(crate) fn four(of: &[Image; 4]) -> Option<Image> {
    const HALF: u32 = 200;
    let all: Vec<Pixels> = of.iter().filter_map(Image::to_rgba8).filter(|p| p.width() > 0 && p.height() > 0).collect();
    if all.len() < 4 { return None; }
    Some(made(2 * HALF, 2 * HALF, |x, y| {
        let p = &all[(x / HALF + 2 * (y / HALF)) as usize];
        let side = p.width().min(p.height());
        let (px, py) = ((p.width() - side) / 2 + x % HALF * side / HALF, (p.height() - side) / 2 + y % HALF * side / HALF);
        p.as_slice()[(py * p.width() + px) as usize]
    }))
}

/// How wide a name is, in heights of its letters: for a title as large as its line has room for.
pub(crate) fn ems(t: &str) -> f32 {
    t.chars().map(|c| match c {
        'i' | 'j' | 'l' | 'I' | '.' | ',' | '\'' | '!' | '|' | ':' | ';' | ' ' | '(' | ')' => 0.3,
        'm' | 'w' | 'M' | 'W' => 0.88,
        c if c.is_ascii_uppercase() => 0.7,
        c if (c as u32) < 0x1100 => 0.58,
        _ => 0.95,
    }).sum::<f32>().max(3.0)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn plain(w: u32, h: u32, r: u8, g: u8, b: u8) -> Image { made(w, h, |_, _| Rgba8Pixel { r, g, b, a: 255 }) }

    #[test]
    fn a_covers_colour() {
        let one = |r, g, b| tint(&plain(8, 8, r, g, b));
        let red = one(255, 20, 20);
        assert!(red.red() > 2 * red.green() && red.red() <= 170);
        // black stays dark, white isn't glaring, and nothing falls over without a picture
        assert!(one(0, 0, 0).red() < 90 && one(255, 255, 255).green() <= 170);
        assert_eq!(tint(&Image::default()), Color::default());
        // a little blue on much grey: blue
        let c = tint(&made(40, 40, |x, _| if x < 10 { Rgba8Pixel { r: 20, g: 40, b: 220, a: 255 } } else { Rgba8Pixel { r: 120, g: 120, b: 120, a: 255 } }));
        assert!(c.blue() > 2 * c.red());
    }

    #[test]
    fn the_bars_go() {
        let barred = made(480, 360, |_, y| if (45..315).contains(&y) { Rgba8Pixel { r: 200, g: 100, b: 50, a: 255 } } else { Rgba8Pixel { r: 0, g: 0, b: 0, a: 255 } });
        assert_eq!(neat(barred).size().height, 270);
        assert_eq!(neat(plain(480, 360, 200, 1, 1)).size().height, 360);
        assert_eq!(neat(plain(544, 544, 0, 0, 0)).size().height, 544);
    }

    #[test]
    fn four_in_one_and_their_light() {
        let of = [plain(480, 270, 255, 0, 0), plain(100, 100, 0, 255, 0), plain(60, 90, 0, 0, 255), plain(10, 10, 9, 9, 9)];
        let all = four(&of).unwrap();
        let p = all.to_rgba8().unwrap();
        assert_eq!((all.size().width, p.as_slice()[0].r, p.as_slice()[399].g, p.as_slice()[400 * 399].b), (400, 255, 255, 255));
        assert!(four(&[Image::default(), of[0].clone(), of[1].clone(), of[2].clone()]).is_none());
        // (the middle of it is the picture, a corner of it is clear)
        let round = station(&[Some(all)]).unwrap().to_rgba8().unwrap();
        assert_eq!((round.as_slice()[196 * 400 + 200].a, round.as_slice()[0].a), (255, 0));
        assert!(ems("아이유") > ems("IU") && ems("") > 0.0);
    }
}
