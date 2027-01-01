//! YouTube's picture and sound, two files in pieces (fragmented MP4), written as one plain MP4: every frame where it was
//! before, with a table of them at the start, so it plays and seeks anywhere. Nothing is encoded again.
use std::fs::File;
use std::io::{BufReader, BufWriter, Read, Seek, SeekFrom, Write};
use std::path::Path;

use super::{Bad, Labels, Tags};

/// A table of everything has to fit in memory; a header doesn't come near this.
const HEAD: u64 = 64 << 20;
/// The file's own clock: thousandths of a second.
const CLOCK: u64 = 1000;

type Name = [u8; 4];

fn num(b: &[u8]) -> u64 { b.iter().fold(0, |v, x| v << 8 | u64::from(*x)) }

/// `n` bytes at `at`, as a number.
fn at(b: &[u8], at: usize, n: usize) -> Option<u64> { b.get(at..at.checked_add(n)?).map(num) }

/// The boxes in `b`: the name, and all of it.
fn boxes(mut b: &[u8]) -> impl Iterator<Item = (Name, &[u8])> {
    std::iter::from_fn(move || {
        let size = usize::try_from(at(b, 0, 4)?).ok().filter(|n| *n >= 8 && *n <= b.len())?;
        let (one, rest) = b.split_at(size);
        b = rest;
        Some((one[4..8].try_into().ok()?, one))
    })
}

fn child<'a>(b: &'a [u8], name: &Name) -> Option<&'a [u8]> { boxes(b).find(|x| x.0 == *name).map(|x| x.1) }

/// What is at the end of a path of boxes, each without its own header.
fn inside<'a>(b: &'a [u8], path: &[&Name]) -> Option<&'a [u8]> { path.iter().try_fold(b, |b, n| child(b, n).map(|x| &x[8..])) }

fn named(name: &Name, parts: &[&[u8]]) -> Vec<u8> {
    let size = 8 + parts.iter().map(|p| p.len()).sum::<usize>();
    let mut out = Vec::with_capacity(size);
    out.extend((size as u32).to_be_bytes());
    out.extend(name);
    for p in parts { out.extend(*p); }
    out
}

fn list32(all: impl IntoIterator<Item = u32>) -> Vec<u8> { all.into_iter().flat_map(u32::to_be_bytes).collect() }

/// A frame, or a stretch of sound: where it is, how long it plays, how much later than its turn it is shown.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
struct Sample { at: u64, size: u32, long: u32, late: i32, key: bool }

struct Track {
    /// None: `held` has it all
    file: Option<File>,
    held: Vec<u8>,
    samples: Vec<Sample>,
    /// ticks a second
    scale: u32,
    /// how it is decoded (stsd), what kind it is (hdlr), and that kind's own header (vmhd, …), each a whole box
    stsd: Vec<u8>,
    hdlr: Vec<u8>,
    kind: Vec<u8>,
    /// tkhd from "layer" on: how loud, how it is turned, its size
    look: Vec<u8>,
    /// ticks to leave out at the start (an encoder's run-up)
    skip: u64,
    lang: String,
    name: String,
    on: bool,
}

impl Track {
    fn ticks(&self) -> u64 { self.samples.iter().map(|s| u64::from(s.long)).sum() }
    fn ms(&self) -> u64 { self.ticks().saturating_sub(self.skip) * CLOCK / u64::from(self.scale) }

    /// `part`: only what plays between two moments (ms); the rest of the file may not even be there.
    fn read(path: &Path, part: Option<(u64, u64)>) -> Result<Self, Bad> {
        let mut f = BufReader::new(File::open(path)?);
        let mut end = f.get_ref().metadata()?.len();
        let stretch = match part {
            Some(p) => { let mut b = Vec::new(); (&mut f).take(super::PIECE).read_to_end(&mut b)?; stretch(&b, p) }
            None => None,
        };
        let (mut place, mut track, mut usual) = (0u64, None::<Self>, [0u32; 3]);
        while place + 8 <= end {
            f.seek(SeekFrom::Start(place))?;
            let mut h = [0u8; 16];
            f.read_exact(&mut h[..8])?;
            let (mut size, mut head) = (num(&h[..4]), 8);
            if size == 1 { f.read_exact(&mut h[8..])?; (size, head) = (num(&h[8..]), 16); }
            if size == 0 { size = end - place; }
            if size < head || place + size > end { return Err("the file is cut short".into()); }
            let name = &h[4..8];
            if name == b"moov" || name == b"moof" {
                if size > HEAD { return Err("a header too long".into()); }
                let mut b = vec![0; (size - head) as usize];
                f.read_exact(&mut b)?;
                if name == b"moov" {
                    if let Some(t) = inside(&b, &[b"mvex", b"trex"]) { usual = [12, 16, 20].map(|i| at(t, i, 4).unwrap_or(0) as u32); }
                    track = Some(Self::head(&b).ok_or("a header that can't be read")?);
                    // (past the pieces that aren't wanted, to the first that is)
                    if let Some(s) = &stretch && s.from >= place + size { (place, end) = (s.from, end.min(s.to)); continue; }
                } else {
                    pieces(&b, place, usual, &mut track.as_mut().ok_or("no header")?.samples).ok_or("a piece that can't be read")?;
                }
            }
            place += size;
        }
        let mut t = track.ok_or("no header")?;
        if t.samples.is_empty() { return Err("nothing in it".into()); }
        if t.samples.iter().any(|s| s.at + u64::from(s.size) > end) { return Err("the file is cut short".into()); }
        if let Some((a, b)) = part {
            t.cut(stretch.map_or(0, |s| s.ms), a, b);
            if t.samples.is_empty() { return Err("the video isn't that long".into()); }
        }
        t.file = Some(f.into_inner());
        Ok(t)
    }

    /// Leaves what plays from `a` to `b` (ms). `begin`: when its first sample plays. A picture can only begin with a whole frame:
    /// the last one before `a` stays, and the way from there to `a` is left out when it plays.
    fn cut(&mut self, begin: u64, a: u64, b: u64) {
        let ticks = |ms: u64| ms * u64::from(self.scale) / CLOCK;
        let (mut now, a, b) = (ticks(begin), ticks(a) + self.skip, ticks(b) + self.skip);
        let (mut first, mut first_at, mut end) = (0, now, self.samples.len());
        for (i, s) in self.samples.iter().enumerate() {
            if now >= b { end = i; break; }
            if s.key && now.saturating_add_signed(i64::from(s.late)) <= a { (first, first_at) = (i, now); }
            now += u64::from(s.long);
        }
        self.samples = self.samples[first.min(end)..end].to_vec();
        self.skip = a.saturating_sub(first_at);
    }

    fn head(moov: &[u8]) -> Option<Self> {
        let trak = inside(moov, &[b"trak"])?;
        let (tkhd, mdia) = (inside(trak, &[b"tkhd"])?, inside(trak, &[b"mdia"])?);
        let (mdhd, minf) = (inside(mdia, &[b"mdhd"])?, inside(mdia, &[b"minf"])?);
        let scale = at(mdhd, if mdhd.first()? == &1 { 20 } else { 12 }, 4).filter(|s| *s > 0)? as u32;
        let kind = boxes(minf).find(|b| matches!(&b.0, b"vmhd" | b"smhd"))?.1.to_vec();
        // (its first entry says from which tick on it is shown)
        let skip = inside(trak, &[b"edts", b"elst"]).and_then(|e| if e.first()? == &1 { at(e, 16, 8) } else { at(e, 12, 4).filter(|n| *n < 1 << 31) }).filter(|n| *n < u64::from(scale) * 10).unwrap_or(0);
        Some(Self {
            file: None, held: Vec::new(), samples: Vec::new(), scale, stsd: child(inside(minf, &[b"stbl"])?, b"stsd")?.to_vec(), hdlr: child(mdia, b"hdlr")?.to_vec(), kind,
            look: tkhd.get(if tkhd.first()? == &1 { 44 } else { 32 }..)?.to_vec(), skip, lang: "und".into(), name: String::new(), on: true,
        })
    }

    /// Captions, as players of this kind of file know them: a text for each moment, an empty one where nothing is said.
    fn words(cues: &[(u64, u64, String)], name: &str, lang: &str) -> Self {
        let (mut held, mut samples, mut now) = (Vec::new(), Vec::new(), 0u64);
        for (i, (from, to, text)) in cues.iter().enumerate() {
            let to = cues.get(i + 1).map_or(*to, |n| n.0.min(*to));
            let from = (*from).max(now);
            if to <= from { continue; }
            let mut say = |text: &str, ms: u64| {
                let b = &text.as_bytes()[..text.floor_char_boundary(u16::MAX as usize)];
                samples.push(Sample { at: held.len() as u64, size: b.len() as u32 + 2, long: ms as u32, late: 0, key: true });
                held.extend((b.len() as u16).to_be_bytes());
                held.extend(b);
            };
            if from > now { say("", from - now); }
            say(text, to - from);
            now = to;
        }
        // white, 18 high, at the bottom in the middle, on nothing
        let look = [&[0, 0, 0, 0, 1, 0xff, 0, 0, 0, 0][..], &[0; 8], &[0, 0, 0, 0, 0, 1, 0, 18, 0xff, 0xff, 0xff, 0xff]].concat();
        let entry = named(b"tx3g", &[&[0, 0, 0, 0, 0, 0, 0, 1], &look, &named(b"ftab", &[&[0, 1, 0, 1, 10], b"Sans-Serif"])]);
        let matrix = list32([0x1_0000, 0, 0, 0, 0x1_0000, 0, 0, 0, 0x4000_0000]);
        Self {
            file: None, held, samples, scale: CLOCK as u32, stsd: named(b"stsd", &[&[0, 0, 0, 0, 0, 0, 0, 1], &entry]),
            hdlr: named(b"hdlr", &[&[0; 8], b"sbtl", &[0; 12], b"SubtitleHandler\0"]), kind: named(b"nmhd", &[&[0; 4]]),
            look: [&[0, 0, 0, 3, 0, 0, 0, 0][..], &matrix, &[0; 8]].concat(), skip: 0, lang: lang.to_owned(), name: name.to_owned(), on: false,
        }
    }

    /// Everything about it. `chunks`: how many samples each of its stretches in the file has, and where that starts.
    fn table(&self, id: u32, chunks: &[(u32, u64)]) -> Vec<u8> {
        let ticks = self.ticks();
        let ms = self.ms() as u32;
        let tkhd = named(b"tkhd", &[&[0, 0, 0, if self.on { 3 } else { 2 }], &[0; 8], &id.to_be_bytes(), &[0; 4], &ms.to_be_bytes(), &[0; 8], &self.look]);
        let edts = named(b"edts", &[&named(b"elst", &[&list32([0, 1, ms, self.skip as u32, 0x1_0000])])]);
        let l = self.lang.bytes().filter(u8::is_ascii_lowercase).take(3).fold(0u16, |v, b| v << 5 | u16::from(b - 0x60));
        let mdhd = named(b"mdhd", &[&[1, 0, 0, 0], &[0; 16], &self.scale.to_be_bytes(), &ticks.to_be_bytes(), &l.to_be_bytes(), &[0; 2]]);

        // how long, and how late: how many in a row are the same
        let runs = |of: &dyn Fn(&Sample) -> u32| {
            let mut out: Vec<(u32, u32)> = Vec::new();
            for s in &self.samples { match out.last_mut() { Some(l) if l.1 == of(s) => l.0 += 1, _ => out.push((1, of(s))) } }
            [(out.len() as u32).to_be_bytes().to_vec(), list32(out.into_iter().flat_map(|r| [r.0, r.1]))].concat()
        };
        let mut parts = vec![self.stsd.clone(), named(b"stts", &[&[0; 4], &runs(&|s| s.long)])];
        if self.samples.iter().any(|s| s.late != 0) {
            let below = u8::from(self.samples.iter().any(|s| s.late < 0));
            parts.push(named(b"ctts", &[&[below, 0, 0, 0], &runs(&|s| s.late as u32)]));
        }
        if self.samples.iter().any(|s| !s.key) {
            let keys = list32(self.samples.iter().zip(1u32..).filter(|s| s.0.key).map(|s| s.1));
            parts.push(named(b"stss", &[&[0; 4], &((keys.len() / 4) as u32).to_be_bytes(), &keys]));
        }
        let mut stsc: Vec<[u32; 3]> = Vec::new();
        for (i, c) in chunks.iter().enumerate() { if stsc.last().is_none_or(|l| l[1] != c.0) { stsc.push([i as u32 + 1, c.0, 1]); } }
        parts.push(named(b"stsc", &[&[0; 4], &(stsc.len() as u32).to_be_bytes(), &list32(stsc.into_iter().flatten())]));
        parts.push(named(b"stsz", &[&[0; 8], &(self.samples.len() as u32).to_be_bytes(), &list32(self.samples.iter().map(|s| s.size))]));
        let places: Vec<u8> = chunks.iter().flat_map(|c| c.1.to_be_bytes()).collect();
        parts.push(named(b"co64", &[&[0; 4], &(chunks.len() as u32).to_be_bytes(), &places]));

        // (what it refers to is in this same file)
        let dinf = named(b"dinf", &[&named(b"dref", &[&[0, 0, 0, 0, 0, 0, 0, 1], &named(b"url ", &[&[0, 0, 0, 1]])])]);
        let minf = named(b"minf", &[&self.kind, &dinf, &named(b"stbl", &parts.iter().map(Vec::as_slice).collect::<Vec<_>>())]);
        let mut trak = vec![tkhd, edts, named(b"mdia", &[&mdhd, &self.hdlr, &minf])];
        if !self.name.is_empty() { trak.push(named(b"udta", &[&named(b"name", &[self.name.as_bytes()])])); }
        named(b"trak", &trak.iter().map(Vec::as_slice).collect::<Vec<_>>())
    }
}

/// Where in a file a part of the video is: from the first byte of its first piece to the end of its last one, and when that
/// first piece plays (ms).
pub struct Stretch { pub from: u64, pub to: u64, ms: u64 }

/// `head`: the file's first bytes, with its index in them. None: it has none that can be read, so all of it is needed.
pub fn stretch(head: &[u8], (a, b): (u64, u64)) -> Option<Stretch> {
    let all = crate::index::points(head)?;
    let when = |p: &crate::index::Point| u64::try_from(p.ms).unwrap_or(0);
    let first = all.iter().rev().find(|p| when(p) <= a).or(all.first())?;
    let last = all.iter().find(|p| when(p) >= b && p.at > first.at).or(all.last())?;
    (last.at > first.at).then(|| Stretch { from: first.at, to: last.at, ms: when(first) })
}

/// What a music player shows of a file.
fn labels(l: &Labels) -> Vec<u8> {
    let data = |kind: u32, b: &[u8]| named(b"data", &[&kind.to_be_bytes(), &[0; 4], b]);
    let mut all = Vec::new();
    for (name, text) in [(b"\xa9nam", &l.title), (b"\xa9ART", &l.artist), (b"\xa9alb", &l.album)] {
        if !text.is_empty() { all.extend(named(name, &[&data(1, text.as_bytes())])); }
    }
    // (13: JPEG, 14: PNG; no other kind can stand here)
    let kind = match l.cover.get(..4) { Some([0xff, 0xd8, ..]) => 13, Some([0x89, b'P', b'N', b'G']) => 14, _ => 0 };
    if kind > 0 { all.extend(named(b"covr", &[&data(kind, &l.cover)])); }
    if all.is_empty() { return all; }
    let hdlr = named(b"hdlr", &[&[0; 8], b"mdirappl", &[0; 9]]);
    named(b"udta", &[&named(b"meta", &[&[0; 4], &hdlr, &named(b"ilst", &[&all])])])
}

/// The samples of one piece: `moof` starts at `place`; `usual`: how long, how big and what kind they are unless it says so.
fn pieces(moof: &[u8], place: u64, usual: [u32; 3], out: &mut Vec<Sample>) -> Option<()> {
    let traf = inside(moof, &[b"traf"])?;
    let tfhd = inside(traf, &[b"tfhd"])?;
    let has = at(tfhd, 1, 3)?;
    let mut i = 8;
    let mut next = |bit: u64, n: usize| -> Option<Option<u64>> { if has & bit == 0 { return Some(None); } let v = at(tfhd, i, n)?; i += n; Some(Some(v)) };
    let base = next(0x1, 8)?.unwrap_or(place);
    next(0x2, 4)?;
    let mut usual = usual;
    for (k, bit) in [0x8, 0x10, 0x20].into_iter().enumerate() { if let Some(v) = next(bit, 4)? { usual[k] = v as u32; } }
    let mut from = base;
    for (name, b) in boxes(traf) {
        if &name != b"trun" { continue; }
        let b = &b[8..];
        let (has, n) = (at(b, 1, 3)?, at(b, 4, 4)?);
        let mut i = 8;
        let mut next = |bit: u64| -> Option<Option<u32>> { if has & bit == 0 { return Some(None); } let v = at(b, i, 4)? as u32; i += 4; Some(Some(v)) };
        if let Some(d) = next(0x1)? { from = base.checked_add_signed(i64::from(d as i32))?; }
        let first = next(0x4)?;
        for k in 0..n {
            let (long, size, flags, late) = (next(0x100)?, next(0x200)?, next(0x400)?, next(0x800)?);
            let flags = flags.or(first.filter(|_| k == 0)).unwrap_or(usual[2]);
            let size = size.unwrap_or(usual[1]);
            out.push(Sample { at: from, size, long: long.unwrap_or(usual[0]), late: late.unwrap_or(0) as i32, key: flags & 0x1_0000 == 0 });
            from += u64::from(size);
        }
    }
    Some(())
}

/// A stretch of one track: which samples, and when it plays (µs).
struct Chunk { track: usize, from: usize, to: usize, when: u64 }

/// Half a second of each in turn, so a player never has to go far for the other.
fn chunks(tracks: &[Track]) -> Vec<Chunk> {
    let mut all = Vec::new();
    for (track, t) in tracks.iter().enumerate() {
        let (mut from, mut start, mut now) = (0, 0u64, 0u64);
        let us = |ticks: u64| (u128::from(ticks) * 1_000_000 / u128::from(t.scale)) as u64;
        for (i, s) in t.samples.iter().enumerate() {
            now += u64::from(s.long);
            if us(now - start) >= 500_000 || i + 1 == t.samples.len() {
                all.push(Chunk { track, from, to: i + 1, when: us(start) });
                (from, start) = (i + 1, now);
            }
        }
    }
    all.sort_by_key(|c| (c.when, c.track));
    all
}

/// The start of the file: all but the frames themselves, the first of which is at `first`.
fn head(tracks: &[Track], order: &[Chunk], first: u64, labels: &[u8]) -> Vec<u8> {
    let mut places: Vec<Vec<(u32, u64)>> = tracks.iter().map(|_| Vec::new()).collect();
    let mut here = first;
    for c in order {
        places[c.track].push(((c.to - c.from) as u32, here));
        here += tracks[c.track].samples[c.from..c.to].iter().map(|s| u64::from(s.size)).sum::<u64>();
    }
    let longest = tracks.iter().map(Track::ms).max().unwrap_or(0) as u32;
    let matrix = list32([0x1_0000, 0, 0, 0, 0x1_0000, 0, 0, 0, 0x4000_0000]);
    let mvhd = named(b"mvhd", &[&[0; 12], &list32([CLOCK as u32, longest, 0x1_0000]), &[1, 0], &[0; 10], &matrix, &[0; 24], &(tracks.len() as u32 + 1).to_be_bytes()]);
    let traks: Vec<Vec<u8>> = tracks.iter().zip(&places).zip(1..).map(|((t, p), id)| t.table(id, p)).collect();
    named(b"moov", &std::iter::once(&mvhd).chain(&traks).map(Vec::as_slice).chain(std::iter::once(labels)).collect::<Vec<_>>())
}

/// Writes `picture` (none: only the sound) and `sound` as one file, with what `tags` says of them.
pub fn join(picture: Option<&Path>, sound: &Path, tags: &Tags, to: &Path) -> Result<(), Bad> {
    let mut tracks = picture.map(|p| Track::read(p, tags.part)).transpose()?.into_iter().collect::<Vec<_>>();
    let mut s = Track::read(sound, tags.part)?;
    if !tags.sound.is_empty() { s.lang.clone_from(&tags.sound); }
    tracks.push(s);
    if let Some(w) = &tags.words {
        let w = Track::words(&w.cues, &w.name, if w.lang.is_empty() { "und" } else { &w.lang });
        if !w.samples.is_empty() { tracks.push(w); }
    }
    write(tracks, picture.is_some(), &tags.labels.as_ref().map(labels).unwrap_or_default(), BufWriter::with_capacity(1 << 20, File::create(to)?))
}

fn write(mut tracks: Vec<Track>, picture: bool, labels: &[u8], mut out: impl Write) -> Result<(), Bad> {
    let order = chunks(&tracks);
    let kind = if picture { named(b"ftyp", &[b"isom", &[0, 0, 2, 0], b"isomiso2mp41"]) } else { named(b"ftyp", &[b"M4A ", &[0, 0, 2, 0], b"M4A isommp42"]) };
    // (where the frames start doesn't change how long the table is)
    let first = (kind.len() + head(&tracks, &order, 0, labels).len() + 16) as u64;
    let bytes: u64 = tracks.iter().flat_map(|t| &t.samples).map(|s| u64::from(s.size)).sum();
    out.write_all(&kind)?;
    out.write_all(&head(&tracks, &order, first, labels))?;
    out.write_all(&[&[0, 0, 0, 1][..], b"mdat", &(bytes + 16).to_be_bytes()].concat())?;
    for c in &order {
        let t = &mut tracks[c.track];
        let mut some = t.samples[c.from..c.to].iter().map(|s| (s.at, u64::from(s.size))).peekable();
        while let Some((at, mut n)) = some.next() {
            while let Some(more) = some.next_if(|s| s.0 == at + n) { n += more.1; }
            match &mut t.file {
                None => out.write_all(t.held.get(at as usize..(at + n) as usize).ok_or("a text that isn't there")?)?,
                Some(f) => {
                    f.seek(SeekFrom::Start(at))?;
                    if std::io::copy(&mut f.take(n), &mut out)? != n { return Err("the file is cut short".into()); }
                }
            }
        }
    }
    out.flush()?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    /// A header, and a piece of samples of (bytes, ticks).
    fn made(kind: &Name, scale: u32, samples: &[(&[u8], u32)]) -> Vec<u8> {
        let mdhd = named(b"mdhd", &[&[0; 12], &scale.to_be_bytes(), &[0; 8]]);
        let stbl = named(b"stbl", &[&named(b"stsd", &[b"how it is decoded"])]);
        let mdia = named(b"mdia", &[&mdhd, &named(b"hdlr", &[&[0; 24]]), &named(b"minf", &[&named(kind, &[&[0; 8]]), &stbl])]);
        let trex = named(b"trex", &[&list32([0, 1, 1, 0, 0, 0])]);
        let moov = named(b"moov", &[&named(b"trak", &[&named(b"tkhd", &[&[0; 84]]), &mdia]), &named(b"mvex", &[&trex])]);
        let run = |offset: u32| {
            let each: Vec<u32> = samples.iter().enumerate().flat_map(|(i, s)| [s.1, s.0.len() as u32, if i == 0 { 0 } else { 0x1_0000 }]).collect();
            let trun = named(b"trun", &[&[0, 0, 7, 1], &list32([samples.len() as u32, offset]), &list32(each)]);
            named(b"moof", &[&named(b"traf", &[&named(b"tfhd", &[&[0, 2, 0, 0, 0, 0, 0, 1]]), &trun])])
        };
        let moof = run(run(0).len() as u32 + 8);
        [moov, moof, named(b"mdat", &samples.iter().map(|s| s.0).collect::<Vec<_>>())].concat()
    }

    fn file(name: &str, b: &[u8]) -> std::path::PathBuf {
        let at = std::env::temp_dir().join(format!("tubehaus-{}-{name}", std::process::id()));
        std::fs::write(&at, b).unwrap();
        at
    }

    #[test]
    fn two_files_in_one() {
        let picture = file("v", &made(b"vmhd", 10, &[(b"KEY", 5), (b"ab", 5), (b"c", 5)]));
        let sound = file("a", &made(b"smhd", 100, &[(b"1", 50), (b"2", 50), (b"3", 50)]));
        let to = file("out", b"");
        join(Some(&picture), &sound, &Tags { sound: "kor".into(), ..Default::default() }, &to).unwrap();
        let b = std::fs::read(&to).unwrap();
        // half a second of each in turn
        assert!(b.ends_with(b"KEY1ab2c3"));
        let moov = inside(&b, &[b"moov"]).unwrap();
        let traks: Vec<&[u8]> = boxes(moov).filter(|x| &x.0 == b"trak").map(|x| x.1).collect();
        assert_eq!(traks.len(), 2);
        let stbl = inside(&traks[1][8..], &[b"mdia", b"minf", b"stbl"]).unwrap();
        let places = inside(stbl, &[b"co64"]).unwrap();
        assert_eq!(at(places, 4, 4), Some(3));
        assert_eq!(b[at(places, 16, 8).unwrap() as usize], b'2');
        for f in [picture, sound, to] { let _ = std::fs::remove_file(f); }
    }

    #[test]
    fn captions_with_nothing_between_them() {
        let t = Track::words(&[(1000, 2000, "안녕".into()), (1500, 3000, "hi".into())], "Korean", "kor");
        assert_eq!(t.samples.iter().map(|s| s.long).collect::<Vec<_>>(), [1000, 500, 1500]);
        assert_eq!((&t.held[..4], t.ms()), (&[0, 0, 0, 6][..], 3000));
    }

    #[test]
    fn only_a_part() {
        let mut t = Track::words(&[(0, 1000, "a".into()), (1000, 2000, "b".into()), (2000, 3000, "c".into())], "", "und");
        t.samples[1].key = false;
        // from the middle of the second, which needs the first: that much is left out when it plays
        t.cut(0, 1500, 2000);
        assert_eq!((t.samples.len(), t.skip, t.ms()), (2, 1500, 500));
        let mut t = Track::words(&[(0, 1000, "a".into()), (1000, 2000, "b".into())], "", "und");
        t.cut(10_000, 11_200, 12_000);
        assert_eq!((t.samples.len(), t.skip), (1, 200));
        let h = crate::index::tests::mp4(&[(100, 5000), (70, 4500), (30, 1000)]);
        let s = stretch(&h, (6000, 7000)).unwrap();
        assert_eq!((s.from - h.len() as u64, s.to - h.len() as u64, s.ms), (100, 170, 5000));
        assert!(stretch(b"no", (0, 1)).is_none());
    }

    #[test]
    fn what_a_song_is_called() {
        let b = labels(&Labels { title: "T".into(), artist: "A".into(), album: String::new(), cover: vec![0xff, 0xd8, 0xff, 0xe0, 1] });
        let ilst = inside(&b[8..], &[b"meta"]).and_then(|m| child(&m[4..], b"ilst")).unwrap();
        let names: Vec<Name> = boxes(&ilst[8..]).map(|x| x.0).collect();
        assert_eq!(names, [*b"\xa9nam", *b"\xa9ART", *b"covr"]);
        assert!(labels(&Labels::default()).is_empty());
    }

    #[test]
    fn a_file_cut_short() {
        let b = made(b"vmhd", 10, &[(b"KEY", 5)]);
        let at = file("cut", &b[..b.len() - 1]);
        assert!(Track::read(&at, None).is_err());
        let _ = std::fs::remove_file(at);
    }
}
