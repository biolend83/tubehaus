//! A format's own index, which its header ends with (MP4's sidx, WebM's Cues): where each piece starts in the file, and
//! when it plays. As server/sabr/sabr.mjs reads it.

/// A piece's first byte, and its time in milliseconds.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Point {
    pub at: u64,
    pub ms: i64,
}

/// The points in a file's first bytes, in order; the last one of an MP4 is its end.
pub fn points(head: &[u8]) -> Option<Vec<Point>> {
    sidx(head).or_else(|| cues(head)).filter(|p| !p.is_empty())
}

/// Reads on through a header, number by number.
pub struct Cursor<'a> {
    b: &'a [u8],
    i: usize,
}

impl<'a> Cursor<'a> {
    pub fn new(b: &'a [u8]) -> Self { Self { b, i: 0 } }

    /// How far it has read.
    pub fn place(&self) -> usize { self.i }

    fn take(&mut self, n: usize) -> Option<&'a [u8]> {
        let s = self.b.get(self.i..self.i.checked_add(n)?)?;
        self.i += n;
        Some(s)
    }

    /// `n` bytes, the biggest first
    fn num(&mut self, n: usize) -> Option<u64> { self.take(n).map(whole) }

    /// EBML's variable-length number: how many zero bits it starts with says how long it is
    pub fn vint(&mut self, most: usize, keep_mark: bool) -> Option<(u64, bool)> {
        let len = self.b.get(self.i)?.leading_zeros() as usize + 1;
        if len > most { return None; }
        let v = self.num(len)?;
        let bits = (1u64 << (7 * len)) - 1;
        Some((if keep_mark { v } else { v & bits }, v & bits == bits))
    }

    /// the next EBML element: its id and what is in it (all that follows, when its size isn't said)
    pub fn element(&mut self) -> Option<(u64, &'a [u8])> {
        let (id, _) = self.vint(4, true)?;
        let (size, unsaid) = self.vint(8, false)?;
        let left = self.b.len() - self.i;
        let n = if unsaid { left } else { usize::try_from(size).ok().filter(|n| *n <= left)? };
        self.take(n).map(|s| (id, s))
    }
}

pub fn whole(b: &[u8]) -> u64 { b.iter().fold(0, |v, x| v << 8 | u64::from(*x)) }

/// the first element `id` in `b`
pub fn child(b: &[u8], id: u64) -> Option<&[u8]> {
    let mut c = Cursor::new(b);
    std::iter::from_fn(|| c.element()).find(|e| e.0 == id).map(|e| e.1)
}

fn sidx(head: &[u8]) -> Option<Vec<Point>> {
    let mut c = Cursor::new(head);
    loop {
        let from = c.i;
        let mut size = c.num(4)?;
        let name = c.take(4)?;
        if size == 1 { size = c.num(8)?; }
        let end = (from as u64).checked_add(size)?;
        if name != b"sidx" {
            let next = usize::try_from(end).ok().filter(|n| *n > c.i && *n <= head.len())?;
            c.i = next;
            continue;
        }
        let wide = if c.num(4)? >> 24 == 0 { 4 } else { 8 };
        c.take(4)?;                              // which track it is about
        let scale = c.num(4).filter(|s| *s > 0)?;
        let mut time = c.num(wide)?;
        let mut at = end + c.num(wide)?;          // counted from the end of this box
        let ms = |t: u64| i64::try_from(u128::from(t) * 1000 / u128::from(scale)).ok();
        let n = c.num(4)? & 0xffff;
        let mut out = Vec::with_capacity(n as usize + 1);
        for _ in 0..n {
            out.push(Point { at, ms: ms(time)? });
            at += c.num(4)? & 0x7fff_ffff;
            time += c.num(4)?;
            c.take(4)?;
        }
        out.push(Point { at, ms: ms(time)? });
        return Some(out);
    }
}

fn cues(head: &[u8]) -> Option<Vec<Point>> {
    let mut file = Cursor::new(head);
    file.element().filter(|e| e.0 == 0x1A45_DFA3)?;
    let segment = {
        // its size is the whole file's: read what there is of it
        file.vint(4, true).filter(|v| v.0 == 0x1853_8067)?;
        file.vint(8, false)?;
        &head[file.i..]
    };
    let base = file.i as u64;
    let mut scale = 1_000_000;                    // nanoseconds a tick
    let mut c = Cursor::new(segment);
    while let Some((id, b)) = c.element() {
        match id {
            0x1549_A966 => if let Some(s) = child(b, 0x2A_D7B1) { scale = whole(s).max(1) },
            0x1C53_BB6B => {
                let mut points = Cursor::new(b);
                let mut out = Vec::new();
                while let Some((id, p)) = points.element() {
                    if id != 0xBB { continue; }
                    if let (Some(time), Some(at)) = (child(p, 0xB3), child(p, 0xB7).and_then(|t| child(t, 0xF1))) {
                        let ms = i64::try_from(u128::from(whole(time)) * u128::from(scale) / 1_000_000).ok()?;
                        out.push(Point { at: base + whole(at), ms });
                    }
                }
                return Some(out);
            }
            _ => {}
        }
    }
    None
}

#[cfg(test)]
pub mod tests {
    use super::*;

    /// a header whose sidx lists pieces of (bytes, milliseconds)
    pub fn mp4(pieces: &[(u32, u32)]) -> Vec<u8> {
        let mut b = Vec::new();
        b.extend([0, 0, 0, 0, 0, 0, 0, 1]);       // version 0, track 1
        b.extend(1000u32.to_be_bytes());
        b.extend([0; 8]);                         // from time 0, right after the box
        b.extend((pieces.len() as u32).to_be_bytes());
        for (bytes, ms) in pieces {
            b.extend(bytes.to_be_bytes());
            b.extend(ms.to_be_bytes());
            b.extend([0x90, 0, 0, 0]);
        }
        let named = |name: &[u8; 4], b: &[u8]| [&(b.len() as u32 + 8).to_be_bytes()[..], name, b].concat();
        [named(b"ftyp", b"dash"), named(b"moov", &[0; 30]), named(b"sidx", &b)].concat()
    }

    fn el(id: &[u8], b: &[u8]) -> Vec<u8> { [id, &[0x80 | b.len() as u8], b].concat() }

    #[test]
    fn an_mp4_says_where_each_piece_starts() {
        let h = mp4(&[(100, 5000), (70, 4500)]);
        let n = h.len() as u64;
        assert_eq!(points(&h).unwrap(), [Point { at: n, ms: 0 }, Point { at: n + 100, ms: 5000 }, Point { at: n + 170, ms: 9500 }]);
    }

    #[test]
    fn a_webm_does_too() {
        let cue = |ms: u16, at: u16| el(&[0xBB], &[el(&[0xB3], &ms.to_be_bytes()), el(&[0xB7], &[el(&[0xF7], &[1]), el(&[0xF1], &at.to_be_bytes())].concat())].concat());
        let first = [el(&[0x1A, 0x45, 0xDF, 0xA3], &[0x42, 0x86, 0x81, 1]), vec![0x18, 0x53, 0x80, 0x67, 0x01, 0, 0, 0, 0, 0x0F, 0xFF, 0xFF]].concat();
        let h = [first.clone(), el(&[0x15, 0x49, 0xA9, 0x66], &el(&[0x2A, 0xD7, 0xB1], &[0x1E, 0x84, 0x80])), el(&[0x1C, 0x53, 0xBB, 0x6B], &[cue(0, 300), cue(2500, 900)].concat())].concat();
        let n = first.len() as u64;
        assert_eq!(points(&h).unwrap(), [Point { at: n + 300, ms: 0 }, Point { at: n + 900, ms: 5000 }]);    // ticks of 2 ms
    }

    #[test]
    fn nothing_from_what_is_cut_short_or_something_else() {
        let h = mp4(&[(100, 5000), (70, 4500)]);
        assert_eq!(points(&h[..h.len() - 3]), None);
        assert_eq!(points(b""), None);
        assert_eq!(points(b"<html>not a video</html>"), None);
    }
}
