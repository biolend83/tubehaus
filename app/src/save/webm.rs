//! The same for WebM (VP9 and Opus): the blocks of both files in the order they play, in one.
use std::fs::File;
use std::io::{BufReader, BufWriter, Read, Seek, SeekFrom, Write};
use std::path::Path;

use super::{Bad, Tags};
use crate::index::{Cursor, child, whole};

const SEGMENT: u64 = 0x1853_8067;
const INFO: u64 = 0x1549_A966;
const TRACKS: u64 = 0x1654_AE6B;
const CLUSTER: u64 = 0x1F43_B675;
const CUES: u64 = 0x1C53_BB6B;
const HEAD: u64 = 64 << 20;
/// A cluster of blocks is at most this long (ms): a block's time is counted from its cluster's start.
const LONG: i64 = 5000;

/// An element: its id, how long what is in it is, and that.
fn element(id: u64, parts: &[&[u8]]) -> Vec<u8> {
    let size: usize = parts.iter().map(|p| p.len()).sum();
    let mut out = bytes(id);
    out.extend((size as u64 | 1 << 56).to_be_bytes());
    for p in parts { out.extend(*p); }
    out
}

/// A number without zeros in front.
fn bytes(n: u64) -> Vec<u8> { let b = n.to_be_bytes(); b[(n.leading_zeros() as usize / 8).min(7)..].to_vec() }

fn number(id: u64, n: u64) -> Vec<u8> { element(id, &[&bytes(n)]) }

/// A block: when it plays (ms), where its bytes are, and whether a player can start there.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct Block { ms: i64, at: u64, size: u64, key: bool }

struct Source { file: File, blocks: Vec<Block>, entry: Vec<u8>, ms: f64 }

struct Reader { f: BufReader<File>, end: u64 }

impl Reader {
    fn bytes(&mut self, at: u64, n: u64) -> Result<Vec<u8>, Bad> {
        if n > HEAD || at + n > self.end { return Err("the file is cut short".into()); }
        self.f.seek(SeekFrom::Start(at))?;
        let mut b = vec![0; n as usize];
        self.f.read_exact(&mut b)?;
        Ok(b)
    }

    /// The element at `at`: its id, where what is in it starts, and where it ends (None: not said).
    fn element(&mut self, at: u64) -> Result<(u64, u64, Option<u64>), Bad> {
        let b = self.bytes(at, 12u64.min(self.end - at))?;
        let mut c = Cursor::new(&b);
        let (id, size) = c.vint(4, true).zip(c.vint(8, false)).ok_or("an element that can't be read")?;
        let from = at + c.place() as u64;
        Ok((id.0, from, (!size.1).then(|| from + size.0)))
    }
}

impl Source {
    fn read(path: &Path) -> Result<Self, Bad> {
        let f = File::open(path)?;
        let end = f.metadata()?.len();
        let mut r = Reader { f: BufReader::new(f), end };
        let (mut at, mut scale, mut ms, mut entry, mut blocks) = (0, 1_000_000u64, 0.0, None, Vec::new());
        while at < end {
            let (id, from, to) = r.element(at)?;
            match id {
                SEGMENT => { at = from; continue; }        // (what is in it is read on)
                CLUSTER => { cluster(&mut r, from, to.unwrap_or(end), scale, &mut blocks)?; }
                INFO | TRACKS => {
                    let b = r.bytes(from, to.ok_or("a header without an end")? - from)?;
                    if id == TRACKS { entry = child(&b, 0xAE).map(<[u8]>::to_vec); } else {
                        if let Some(s) = child(&b, 0x2A_D7B1) { scale = whole(s).max(1); }
                        ms = child(&b, 0x4489).and_then(float).unwrap_or(0.0) * scale as f64 / 1e6;
                    }
                }
                _ => {}
            }
            let Some(to) = to else { break };
            if to > end { return Err("the file is cut short".into()); }
            at = to;
        }
        if blocks.is_empty() { return Err("nothing in it".into()); }
        Ok(Self { file: r.f.into_inner(), blocks, entry: entry.ok_or("no header")?, ms })
    }

    /// What its header says of it, as track `n` of the new file.
    fn track(&self, n: u64, lang: &str) -> Vec<u8> {
        let mut out = [number(0xD7, n), number(0x73C5, n)].concat();
        let mut c = Cursor::new(&self.entry);
        while let Some((id, b)) = c.element() {
            let ours = matches!(id, 0xD7 | 0x73C5) || (id == 0x22_B59C && !lang.is_empty());
            if !ours { out.extend(element(id, &[b])); }
        }
        if !lang.is_empty() { out.extend(element(0x22_B59C, &[lang.as_bytes()])); }
        element(0xAE, &[&out])
    }
}

fn float(b: &[u8]) -> Option<f64> {
    match b.len() { 4 => Some(f64::from(f32::from_be_bytes(b.try_into().ok()?))), 8 => Some(f64::from_be_bytes(b.try_into().ok()?)), _ => None }
}

fn cluster(r: &mut Reader, mut at: u64, to: u64, scale: u64, out: &mut Vec<Block>) -> Result<(), Bad> {
    let mut time = 0i64;
    while at < to {
        let (id, from, end) = r.element(at)?;
        let Some(end) = end.filter(|e| *e <= to) else { return Err("the file is cut short".into()) };
        let mut block = |r: &mut Reader, from: u64, end: u64, plain: bool| -> Result<(), Bad> {
            // whose it is, its time, what it is
            let b = r.bytes(from, 12u64.min(end - from))?;
            let mut c = Cursor::new(&b);
            let n = c.vint(8, false).map(|_| c.place()).filter(|n| b.len() >= n + 3).ok_or("a block that can't be read")?;
            let flags = b[n + 2];
            if flags & 6 != 0 { return Err("blocks laced together".into()); }
            let ticks = time + i64::from(i16::from_be_bytes([b[n], b[n + 1]]));
            let at = from + n as u64 + 3;
            out.push(Block { ms: (i128::from(ticks) * i128::from(scale) / 1_000_000) as i64, at, size: end - at, key: !plain || flags & 0x80 != 0 });
            Ok(())
        };
        match id {
            0xE7 => time = whole(&r.bytes(from, end - from)?) as i64,
            0xA3 => block(r, from, end, true)?,
            0xA0 => {
                let mut i = from;
                while i < end {
                    let (id, f, e) = r.element(i)?;
                    let Some(e) = e.filter(|e| *e <= end) else { return Err("the file is cut short".into()) };
                    // (sound's last one is wrapped like this; it can start anywhere)
                    if id == 0xA1 { block(r, f, e, false)?; }
                    i = e;
                }
            }
            _ => {}
        }
        at = end;
    }
    Ok(())
}

/// Writes `picture` (none: only the sound) and `sound` as one file, with what `tags` says of them.
pub fn join(picture: Option<&Path>, sound: &Path, tags: &Tags, to: &Path) -> Result<(), Bad> {
    let mut sources = picture.map(Source::read).transpose()?.into_iter().collect::<Vec<_>>();
    sources.push(Source::read(sound)?);
    let mut out = Out { f: BufWriter::with_capacity(1 << 20, File::create(to)?), at: 0 };
    write(&mut sources, tags, &mut out)
}

struct Out { f: BufWriter<File>, at: u64 }

impl Out {
    fn put(&mut self, b: &[u8]) -> Result<(), Bad> { self.f.write_all(b)?; self.at += b.len() as u64; Ok(()) }

    fn patch(&mut self, at: u64, b: &[u8]) -> Result<(), Bad> {
        self.f.seek(SeekFrom::Start(at))?;
        self.f.write_all(b)?;
        self.f.seek(SeekFrom::Start(self.at))?;
        Ok(())
    }
}

/// Where the other parts are, for a player that jumps: always as long, so it can be filled in at the end.
fn contents(places: &[(u64, u64)]) -> Vec<u8> {
    let all: Vec<u8> = places.iter().flat_map(|(id, at)| element(0x4DBB, &[&element(0x53AB, &[&bytes(*id)]), &element(0x53AC, &[&at.to_be_bytes()])])).collect();
    element(0x114D_9B74, &[&all])
}

fn write(sources: &mut [Source], tags: &Tags, out: &mut Out) -> Result<(), Bad> {
    let with_words = tags.words.as_ref().filter(|w| !w.cues.is_empty());
    out.put(&element(0x1A45_DFA3, &[
        &number(0x4286, 1), &number(0x42F7, 1), &number(0x42F2, 4), &number(0x42F3, 8), &element(0x4282, &[b"webm"]), &number(0x4287, 4), &number(0x4285, 2),
    ]))?;
    out.put(&bytes(SEGMENT))?;
    let size_at = out.at;
    out.put(&[1, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff])?;
    let base = out.at;
    out.put(&contents(&[(INFO, 0), (TRACKS, 0), (CUES, 0)]))?;
    let info_at = out.at - base;
    let ms = sources.iter().map(|s| s.ms).fold(0.0, f64::max);
    out.put(&element(INFO, &[&number(0x2A_D7B1, 1_000_000), &element(0x4489, &[&ms.to_be_bytes()]), &element(0x4D80, &[b"TubeHaus"]), &element(0x5741, &[b"TubeHaus"])]))?;
    let tracks_at = out.at - base;
    let last = sources.len();
    let mut tracks: Vec<Vec<u8>> = sources.iter().zip(1..).map(|(s, n)| s.track(n, if n as usize == last { &tags.sound } else { "" })).collect();
    if let Some(w) = with_words {
        let n = last as u64 + 1;
        let lang = if w.lang.is_empty() { "und" } else { &w.lang };
        tracks.push(element(0xAE, &[
            &number(0xD7, n), &number(0x73C5, n), &number(0x83, 0x11), &number(0x88, 0), &element(0x86, &[b"D_WEBVTT/SUBTITLES"]), &element(0x22_B59C, &[lang.as_bytes()]), &element(0x536E, &[w.name.as_bytes()]),
        ]));
    }
    out.put(&element(TRACKS, &tracks.iter().map(Vec::as_slice).collect::<Vec<_>>()))?;

    let picture = last == 2;
    let mut next = vec![0usize; last];
    let mut words = with_words.map_or(&[][..], |w| &w.cues[..]).iter().peekable();
    let (mut start, mut open_at, mut cues) = (i64::MIN, None::<u64>, Vec::new());
    loop {
        let soonest = (0..last).filter_map(|i| Some((sources[i].blocks.get(next[i])?.ms, i))).min();
        let word = words.next_if(|w| soonest.is_none_or(|s| (w.0 as i64) < s.0));
        let ms = match (&word, soonest) { (Some(w), _) => w.0 as i64, (None, Some(s)) => s.0, (None, None) => break };
        // a cluster starts where the picture can (or, with only sound, anywhere)
        let good = word.is_none() && soonest.is_some_and(|(_, i)| if picture { i == 0 && sources[0].blocks[next[0]].key } else { true });
        if start == i64::MIN || (good && ms - start >= if picture { 1000 } else { LONG }) || ms - start >= 30_000 {
            if let Some(o) = open_at { close(out, o)?; }
            if good { cues.push(element(0xBB, &[&number(0xB3, ms.max(0) as u64), &element(0xB7, &[&number(0xF7, 1), &number(0xF1, out.at - base)])])); }
            out.put(&bytes(CLUSTER))?;
            open_at = Some(out.at);
            out.put(&[1, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff])?;
            start = ms.max(0);
            out.put(&number(0xE7, start as u64))?;
        }
        let since = ((ms - start) as i16).to_be_bytes();
        if let Some((from, to, text)) = word {
            // its name, its settings (none of either), what is said
            let b = [&[0x80 | (last as u8 + 1), since[0], since[1], 0, b'\n', b'\n'][..], text.as_bytes()].concat();
            out.put(&element(0xA0, &[&element(0xA1, &[&b]), &number(0x9B, to.saturating_sub(*from))]))?;
            continue;
        }
        let Some((_, i)) = soonest else { break };
        let b = sources[i].blocks[next[i]];
        next[i] += 1;
        out.put(&[0xA3])?;
        out.put(&((b.size + 4) | 1 << 56).to_be_bytes())?;
        out.put(&[0x80 | (i as u8 + 1), since[0], since[1], if b.key { 0x80 } else { 0 }])?;
        let f = &mut sources[i].file;
        f.seek(SeekFrom::Start(b.at))?;
        if std::io::copy(&mut f.take(b.size), &mut out.f)? != b.size { return Err("the file is cut short".into()); }
        out.at += b.size;
    }
    if let Some(o) = open_at { close(out, o)?; }
    let cues_at = out.at - base;
    out.put(&element(CUES, &cues.iter().map(Vec::as_slice).collect::<Vec<_>>()))?;
    out.patch(size_at, &((out.at - base) | 1 << 56).to_be_bytes())?;
    out.patch(base, &contents(&[(INFO, info_at), (TRACKS, tracks_at), (CUES, cues_at)]))?;
    out.f.flush()?;
    Ok(())
}

/// Says how long the cluster is whose size stands at `at`.
fn close(out: &mut Out, at: u64) -> Result<(), Bad> { out.patch(at, &((out.at - at - 8) | 1 << 56).to_be_bytes()) }

#[cfg(test)]
mod tests {
    use super::super::Words;
    use super::*;

    /// Blocks of (ms, bytes, key) in one cluster.
    fn made(blocks: &[(i16, &[u8], bool)]) -> Vec<u8> {
        let all: Vec<u8> = blocks.iter().flat_map(|(ms, b, key)| { let t = ms.to_be_bytes(); element(0xA3, &[&[0x81, t[0], t[1], if *key { 0x80 } else { 0 }], b]) }).collect();
        let info = element(INFO, &[&number(0x2A_D7B1, 1_000_000), &element(0x4489, &[&3000f64.to_be_bytes()])]);
        let tracks = element(TRACKS, &[&element(0xAE, &[&number(0xD7, 1), &element(0x86, &[b"V_VP9"])])]);
        [element(0x1A45_DFA3, &[&number(0x4286, 1)]), element(SEGMENT, &[&info, &tracks, &element(CLUSTER, &[&number(0xE7, 0), &all])])].concat()
    }

    fn file(name: &str, b: &[u8]) -> std::path::PathBuf {
        let at = std::env::temp_dir().join(format!("tubehaus-webm-{}-{name}", std::process::id()));
        std::fs::write(&at, b).unwrap();
        at
    }

    #[test]
    fn two_files_in_one() {
        let picture = file("v", &made(&[(0, b"KEY", true), (40, b"ab", false), (2000, b"KEY2", true)]));
        let sound = file("a", &made(&[(0, b"1", true), (20, b"2", true), (2010, b"3", true)]));
        let to = file("out", b"");
        let words = Words { cues: vec![(30, 50, "hi".into())], name: "English".into(), lang: "eng".into() };
        join(Some(&picture), &sound, &Tags { sound: "kor".into(), words: Some(words), ..Default::default() }, &to).unwrap();
        let s = Source::read(&to).unwrap();
        let b = std::fs::read(&to).unwrap();
        let said: Vec<String> = s.blocks.iter().map(|x| format!("{} {}", x.ms, String::from_utf8_lossy(&b[x.at as usize..(x.at + x.size) as usize]))).collect();
        assert_eq!(said, ["0 KEY", "0 1", "20 2", "30 \n\nhi", "40 ab", "2000 KEY2", "2010 3"]);
        // the index says where the second cluster is
        let points = crate::index::points(&b);
        assert!(points.is_none_or(|p| p.last().unwrap().ms == 2000));
        for f in [picture, sound, to] { let _ = std::fs::remove_file(f); }
    }

    #[test]
    fn numbers() {
        assert_eq!((bytes(0), bytes(255), bytes(256)), (vec![0], vec![255], vec![1, 0]));
        assert_eq!(float(&1.5f32.to_be_bytes()), Some(1.5));
    }
}
