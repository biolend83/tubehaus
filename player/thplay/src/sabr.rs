//! YouTube's SABR streaming, without JavaScript: the request the player POSTs to googlevideo (protobuf) and the
//! UMP answer it gets back (picture and sound pieces mixed with control messages). Only the protocol and its state;
//! fetching is the caller's (any HTTP client), so this builds and is tested without FFmpeg.
//!
//! The loop, as YouTube's own web player runs it:
//! 1. first request: player state + the player answer's ustreamer config + client info + PO token, no buffers;
//! 2. the answer: init metadata (42) per format, the policy (35) with a cookie, then segments (20, 21…, 22);
//! 3. each next request repeats the formats, says what is buffered, returns the cookie and any SABR contexts (57);
//! 4. an answer without media carries a backoff (35.4): wait at least that long before asking again.

use std::collections::{BTreeMap, HashMap};

// ------------------------------------------------------------------ protobuf, the little that's needed

pub mod pb {
    #[derive(Default)]
    pub struct W(pub Vec<u8>);

    impl W {
        pub fn varint(&mut self, mut v: u64) {
            while v >= 0x80 { self.0.push((v as u8) | 0x80); v >>= 7; }
            self.0.push(v as u8);
        }
        fn tag(&mut self, field: u32, wire: u8) { self.varint(((field as u64) << 3) | wire as u64); }
        pub fn int(&mut self, field: u32, v: i64) { self.tag(field, 0); self.varint(v as u64); }
        pub fn bool(&mut self, field: u32, v: bool) { self.int(field, v as i64); }
        pub fn bytes(&mut self, field: u32, b: &[u8]) { self.tag(field, 2); self.varint(b.len() as u64); self.0.extend_from_slice(b); }
        pub fn str(&mut self, field: u32, s: &str) { self.bytes(field, s.as_bytes()); }
        pub fn msg(&mut self, field: u32, f: impl FnOnce(&mut W)) { let mut w = W::default(); f(&mut w); self.bytes(field, &w.0); }
    }

    #[derive(Clone, Copy, Debug, PartialEq)]
    pub enum V<'a> { Int(u64), Bytes(&'a [u8]), Fixed64(u64), Fixed32(u32) }

    impl<'a> V<'a> {
        pub fn int(&self) -> i64 { match *self { V::Int(v) | V::Fixed64(v) => v as i64, V::Fixed32(v) => v as i64, _ => 0 } }
        pub fn bytes(&self) -> &'a [u8] { match *self { V::Bytes(b) => b, _ => &[] } }
        pub fn str(&self) -> String { String::from_utf8_lossy(self.bytes()).into_owned() }
    }

    fn varint(b: &[u8], i: &mut usize) -> Option<u64> {
        let mut v = 0u64;
        for s in 0..10 {
            let x = *b.get(*i)?;
            *i += 1;
            v |= ((x & 0x7f) as u64) << (7 * s);
            if x < 0x80 { return Some(v); }
        }
        None
    }

    /// every (field, value) in [b], in order; stops at the first thing that doesn't parse
    pub fn fields(b: &[u8]) -> Vec<(u32, V<'_>)> {
        let mut out = Vec::new();
        let mut i = 0;
        while i < b.len() {
            let Some(key) = varint(b, &mut i) else { break };
            let field = (key >> 3) as u32;
            let v = match key & 7 {
                0 => match varint(b, &mut i) { Some(v) => V::Int(v), None => break },
                1 => { let Some(s) = b.get(i..i + 8) else { break }; i += 8; V::Fixed64(u64::from_le_bytes(s.try_into().unwrap())) }
                2 => {
                    let Some(n) = varint(b, &mut i) else { break };
                    let Some(s) = b.get(i..i + n as usize) else { break };
                    i += n as usize;
                    V::Bytes(s)
                }
                5 => { let Some(s) = b.get(i..i + 4) else { break }; i += 4; V::Fixed32(u32::from_le_bytes(s.try_into().unwrap())) }
                _ => break,
            };
            out.push((field, v));
        }
        out
    }

    pub fn get<'a>(f: &[(u32, V<'a>)], n: u32) -> Option<V<'a>> { f.iter().find(|(k, _)| *k == n).map(|(_, v)| *v) }
}

use pb::{fields, get, W};

// ------------------------------------------------------------------ UMP framing

/// UMP's own variable-length number: the first byte's high bits say how many bytes follow (not protobuf's)
pub fn ump_varint(b: &[u8], i: &mut usize) -> Option<u64> {
    let b0 = *b.get(*i)? as u64;
    let len = if b0 < 0x80 { 1 } else if b0 < 0xC0 { 2 } else if b0 < 0xE0 { 3 } else if b0 < 0xF0 { 4 } else { 5 };
    let s = b.get(*i..*i + len)?;
    *i += len;
    Some(match len {
        1 => b0,
        2 => (b0 & 0x3F) + 64 * s[1] as u64,
        3 => (b0 & 0x1F) + 32 * (s[1] as u64 + 256 * s[2] as u64),
        4 => (b0 & 0x0F) + 16 * (s[1] as u64 + 256 * s[2] as u64 + 65536 * s[3] as u64),
        _ => u32::from_le_bytes([s[1], s[2], s[3], s[4]]) as u64,
    })
}

/// the parts of a whole answer: (type, payload); a cut-off last part is left out
pub fn ump_parts(b: &[u8]) -> Vec<(u32, &[u8])> {
    let mut out = Vec::new();
    let mut i = 0;
    while i < b.len() {
        let (Some(t), Some(n)) = (ump_varint(b, &mut i), ump_varint(b, &mut i)) else { break };
        let Some(p) = b.get(i..i + n as usize) else { break };
        i += n as usize;
        out.push((t as u32, p));
    }
    out
}

pub mod part {
    pub const MEDIA_HEADER: u32 = 20;
    pub const MEDIA: u32 = 21;
    pub const MEDIA_END: u32 = 22;
    pub const NEXT_REQUEST_POLICY: u32 = 35;
    pub const FORMAT_INITIALIZATION_METADATA: u32 = 42;
    pub const SABR_REDIRECT: u32 = 43;
    pub const SABR_ERROR: u32 = 44;
    pub const SABR_CONTEXT_UPDATE: u32 = 57;
    pub const STREAM_PROTECTION_STATUS: u32 = 58;
    pub const SABR_CONTEXT_SENDING_POLICY: u32 = 67;
}

// ------------------------------------------------------------------ what goes back and forth

#[derive(Clone, Debug, Default, PartialEq, Eq, Hash, PartialOrd, Ord)]
pub struct FormatId {
    pub itag: i32,
    pub lmt: u64,
    pub xtags: String,
}

impl FormatId {
    fn parse(b: &[u8]) -> FormatId {
        let f = fields(b);
        FormatId {
            itag: get(&f, 1).map_or(0, |v| v.int() as i32),
            lmt: get(&f, 2).map_or(0, |v| v.int() as u64),
            xtags: get(&f, 3).map(|v| v.str()).unwrap_or_default(),
        }
    }
    fn write(&self, w: &mut W) {
        w.int(1, self.itag as i64);
        w.int(2, self.lmt as i64);
        if !self.xtags.is_empty() { w.str(3, &self.xtags); }
    }
}

/// a format the server describes before its first segment (part 42)
#[derive(Clone, Debug, Default)]
pub struct FormatInit {
    pub id: FormatId,
    pub mime: String,
    pub end_ms: i64,
    pub end_segment: i64,
    pub init_range: (i64, i64),
    pub index_range: (i64, i64),
}

/// one piece of a format: its header plus the bytes, whole once MEDIA_END came
#[derive(Clone, Debug, Default)]
pub struct Segment {
    pub id: FormatId,
    pub init: bool,
    pub number: i64,
    pub start_ms: i64,
    pub duration_ms: i64,
    pub data: Vec<u8>,
}

#[derive(Clone, Debug, Default, PartialEq)]
pub struct Policy {
    pub audio_readahead_ms: i64,
    pub video_readahead_ms: i64,
    pub max_gap_ms: i64,
    pub backoff_ms: i64,
}

#[derive(Debug)]
pub enum Event {
    Init(FormatInit),
    Segment(Segment),
    /// the stream lives elsewhere now: ask there from the next request on
    Redirect(String),
    /// the server turned the stream down (e.g. "sabr.malformed_request")
    Error(String, i64),
    /// 1 fine, 2 the token is wanted soon, 3 refused (no PO token or a bad one)
    Protection(i64),
}

/// the player as it says it is, each request
#[derive(Clone, Debug)]
pub struct PlayerState {
    pub position_ms: i64,
    pub viewport: (i32, i32),
    /// what this computer can play, for the server's choice (YouTube's codec numbers: 2 H.264, 4 VP9, 8 AV1)
    pub video_caps: Vec<(i32, i32, i32, i32)>,   // codec, max height, max width, max fps
    /// HDR is welcome (the player tone maps it)
    pub hdr: bool,
    pub drc: bool,
    pub audio_only: bool,
}

impl Default for PlayerState {
    fn default() -> Self {
        PlayerState {
            position_ms: 0,
            viewport: (1280, 720),
            video_caps: vec![(8, 2160, 3840, 60), (4, 2160, 3840, 60), (2, 1080, 1920, 60)],
            hdr: false,
            drc: false,
            audio_only: false,
        }
    }
}

/// what is fixed for the whole playback
#[derive(Clone, Debug, Default)]
pub struct Setup {
    /// streamingData.serverAbrStreamingUrl, its n already worked out
    pub url: String,
    /// streamingData.videoPlaybackUstreamerConfig, base64-decoded
    pub ustreamer: Vec<u8>,
    pub client_name: i32,
    pub client_version: String,
    pub os_name: String,
    pub os_version: String,
    pub hl: String,
    pub po_token: Vec<u8>,
    /// 16 letters, the same in this playback's stats
    pub cpn: String,
}

#[derive(Clone, Debug, Default)]
struct Context { value: Vec<u8>, send: bool }

#[derive(Clone, Debug, Default)]
struct Buffered { start_ms: i64, end_ms: i64, first: i64, last: i64 }

/// one playback's protocol state
pub struct Session {
    pub setup: Setup,
    pub rn: u64,
    cookie: Option<Vec<u8>>,
    contexts: BTreeMap<i32, Context>,
    buffered: BTreeMap<FormatId, Buffered>,
    inits: HashMap<FormatId, FormatInit>,
    /// formats pinned by the app (a quality picked by hand); else the server chooses
    pub audio: Vec<FormatId>,
    pub video: Vec<FormatId>,
    pub policy: Policy,
    /// measured from the answers, bits a second (the web player starts at 655360)
    pub bandwidth: i64,
    started: std::time::Instant,
    last_seek: std::time::Instant,
    /// headers waiting for their MEDIA_END, by header id
    open: HashMap<u64, Segment>,
}

impl Session {
    pub fn new(setup: Setup) -> Session {
        let now = std::time::Instant::now();
        Session {
            setup, rn: 1, cookie: None, contexts: BTreeMap::new(), buffered: BTreeMap::new(), inits: HashMap::new(),
            audio: Vec::new(), video: Vec::new(), policy: Policy::default(), bandwidth: 655_360,
            started: now, last_seek: now, open: HashMap::new(),
        }
    }

    /// after a seek outside what is buffered: the server starts again from the new place
    pub fn seeked(&mut self) {
        self.buffered.clear();
        self.open.clear();
        self.last_seek = std::time::Instant::now();
    }

    /// the address of the next request
    pub fn url(&self) -> String {
        let sep = if self.setup.url.contains('?') { '&' } else { '?' };
        format!("{}{sep}cpn={}&cver={}&rn={}&alr=yes", self.setup.url, self.setup.cpn, self.setup.client_version, self.rn)
    }

    /// the next request's body; call [url] first, then this (which counts the request)
    pub fn request(&mut self, p: &PlayerState) -> Vec<u8> {
        let elapsed = self.started.elapsed().as_millis() as i64;
        let since_seek = self.last_seek.elapsed().as_millis() as i64;
        let mut w = W::default();
        w.msg(1, |s| {
            s.int(18, p.viewport.0 as i64);
            s.int(19, p.viewport.1 as i64);
            s.int(21, 0);
            s.int(23, self.bandwidth);
            s.int(28, p.position_ms);
            s.int(29, since_seek);
            s.int(34, 0);
            s.int(36, elapsed);
            s.msg(38, |c| {
                for &(codec, h, wd, fps) in &p.video_caps {
                    c.msg(1, |v| { v.int(1, codec as i64); v.bool(2, true); v.int(3, h as i64); v.int(4, wd as i64); v.int(11, fps as i64); v.bool(15, p.hdr); });
                }
                c.msg(2, |a| { a.int(1, 1); a.int(2, 2); a.int(6, 0); });
                c.msg(2, |a| { a.int(1, 3); a.int(2, 2); a.int(6, 0); });
                // the HDR modes this player takes: none, or both (as Chrome on an HDR-capable machine says)
                c.int(5, if p.hdr { 3 } else { 0 });
            });
            s.int(39, since_seek);
            s.int(40, if p.audio_only { 1 } else { 3 });
            s.bool(46, p.drc);
        });
        // formats already started (2) and what of them is buffered (3)
        for id in self.buffered.keys() { w.msg(2, |f| id.write(f)); }
        for (id, b) in &self.buffered {
            w.msg(3, |r| {
                r.msg(1, |f| id.write(f));
                r.int(2, b.start_ms);
                r.int(3, b.end_ms - b.start_ms);
                r.int(4, b.first);
                r.int(5, b.last);
            });
        }
        w.bytes(5, &self.setup.ustreamer);
        for id in &self.audio { w.msg(16, |f| id.write(f)); }
        if !p.audio_only { for id in &self.video { w.msg(17, |f| id.write(f)); } }
        w.msg(19, |c| {
            c.msg(1, |i| {
                if !self.setup.hl.is_empty() { i.str(1, &self.setup.hl); }
                i.int(16, self.setup.client_name as i64);
                i.str(17, &self.setup.client_version);
                if !self.setup.os_name.is_empty() { i.str(18, &self.setup.os_name); i.str(19, &self.setup.os_version); }
            });
            if !self.setup.po_token.is_empty() { c.bytes(2, &self.setup.po_token); }
            if let Some(k) = &self.cookie { c.bytes(3, k); }
            for (t, x) in self.contexts.iter().filter(|(_, x)| x.send) {
                c.msg(5, |s| { s.int(1, *t as i64); s.bytes(2, &x.value); });
            }
            for (t, _) in self.contexts.iter().filter(|(_, x)| !x.send) { c.int(6, *t as i64); }
        });
        self.rn += 1;
        w.0
    }

    /// reads one whole answer; [took_ms]: how long it took, for the bandwidth estimate
    pub fn answer(&mut self, body: &[u8], took_ms: i64) -> Vec<Event> {
        let mut out = Vec::new();
        let mut media_bytes = 0usize;
        let mut policy_seen = false;
        for (t, p) in ump_parts(body) {
            match t {
                part::FORMAT_INITIALIZATION_METADATA => {
                    let f = fields(p);
                    let range = |n| get(&f, n).map(|v| { let r = fields(v.bytes()); (get(&r, 3).map_or(0, |x| x.int()), get(&r, 4).map_or(0, |x| x.int())) }).unwrap_or((0, 0));
                    let init = FormatInit {
                        id: get(&f, 2).map(|v| FormatId::parse(v.bytes())).unwrap_or_default(),
                        end_ms: get(&f, 3).map_or(0, |v| v.int()),
                        end_segment: get(&f, 4).map_or(0, |v| v.int()),
                        mime: get(&f, 5).map(|v| v.str()).unwrap_or_default(),
                        init_range: range(6),
                        index_range: range(7),
                    };
                    self.inits.insert(init.id.clone(), init.clone());
                    out.push(Event::Init(init));
                }
                part::MEDIA_HEADER => {
                    let f = fields(p);
                    let id = get(&f, 13).map(|v| FormatId::parse(v.bytes())).unwrap_or_else(|| FormatId {
                        itag: get(&f, 3).map_or(0, |v| v.int() as i32),
                        lmt: get(&f, 4).map_or(0, |v| v.int() as u64),
                        xtags: get(&f, 5).map(|v| v.str()).unwrap_or_default(),
                    });
                    let seg = Segment {
                        id,
                        init: get(&f, 8).is_some_and(|v| v.int() != 0),
                        number: get(&f, 9).map_or(0, |v| v.int()),
                        start_ms: get(&f, 11).map_or(0, |v| v.int()),
                        duration_ms: get(&f, 12).map_or(0, |v| v.int()),
                        data: Vec::with_capacity(get(&f, 14).map_or(0, |v| v.int().clamp(0, 64 << 20) as usize)),
                    };
                    self.open.insert(get(&f, 1).map_or(0, |v| v.int() as u64), seg);
                }
                part::MEDIA => {
                    // the first byte is the header id (a protobuf varint), the rest the media
                    let mut i = 0;
                    let mut id = 0u64;
                    for s in 0..10 { let Some(&x) = p.get(i) else { break }; i += 1; id |= ((x & 0x7f) as u64) << (7 * s); if x < 0x80 { break; } }
                    if let Some(seg) = self.open.get_mut(&id) { seg.data.extend_from_slice(&p[i..]); media_bytes += p.len() - i; }
                }
                part::MEDIA_END => {
                    let id = p.first().copied().unwrap_or(0) as u64;
                    if let Some(seg) = self.open.remove(&id) {
                        if !seg.init { self.note_buffered(&seg); }
                        out.push(Event::Segment(seg));
                    }
                }
                part::NEXT_REQUEST_POLICY => {
                    let f = fields(p);
                    let n = |k| get(&f, k).map_or(0, |v| v.int());
                    self.policy = Policy { audio_readahead_ms: n(1), video_readahead_ms: n(2), max_gap_ms: n(3), backoff_ms: n(4) };
                    if let Some(c) = get(&f, 7) { self.cookie = Some(c.bytes().to_vec()); }
                    policy_seen = true;
                }
                part::SABR_CONTEXT_UPDATE => {
                    let f = fields(p);
                    let (Some(t), Some(v)) = (get(&f, 1), get(&f, 3)) else { continue };
                    let keep = get(&f, 5).is_some_and(|v| v.int() == 2);
                    let t = t.int() as i32;
                    if keep && self.contexts.contains_key(&t) { continue; }
                    let send = get(&f, 4).is_some_and(|v| v.int() != 0);
                    self.contexts.insert(t, Context { value: v.bytes().to_vec(), send });
                }
                part::SABR_CONTEXT_SENDING_POLICY => {
                    let f = fields(p);
                    for (k, v) in f {
                        let t = v.int() as i32;
                        match k {
                            1 => if let Some(c) = self.contexts.get_mut(&t) { c.send = true },
                            2 => if let Some(c) = self.contexts.get_mut(&t) { c.send = false },
                            3 => { self.contexts.remove(&t); }
                            _ => {}
                        }
                    }
                }
                part::STREAM_PROTECTION_STATUS => out.push(Event::Protection(get(&fields(p), 1).map_or(0, |v| v.int()))),
                part::SABR_REDIRECT => if let Some(u) = get(&fields(p), 1) {
                    self.setup.url = u.str();
                    out.push(Event::Redirect(u.str()));
                },
                part::SABR_ERROR => {
                    let f = fields(p);
                    out.push(Event::Error(get(&f, 1).map(|v| v.str()).unwrap_or_default(), get(&f, 2).map_or(0, |v| v.int())));
                }
                _ => {}
            }
        }
        // an answer with media and no new policy: no backoff left over from the one before
        if !policy_seen { self.policy.backoff_ms = 0; }
        if media_bytes > 64 << 10 && took_ms > 0 {
            let bps = media_bytes as i64 * 8 * 1000 / took_ms;
            self.bandwidth = if self.bandwidth == 655_360 { bps } else { (self.bandwidth * 7 + bps * 3) / 10 };
        }
        out
    }

    fn note_buffered(&mut self, s: &Segment) {
        let end = s.start_ms + s.duration_ms;
        let b = self.buffered.entry(s.id.clone()).or_insert(Buffered { start_ms: s.start_ms, end_ms: end, first: s.number, last: s.number });
        // a run of segments: a gap (after a seek) starts it again
        if s.number == b.last + 1 || s.number == b.last {
            b.end_ms = b.end_ms.max(end);
            b.last = b.last.max(s.number);
        } else {
            *b = Buffered { start_ms: s.start_ms, end_ms: end, first: s.number, last: s.number };
        }
    }

    /// how far ahead of [position_ms] everything is buffered (the shortest of the formats)
    pub fn ahead_ms(&self, position_ms: i64) -> i64 {
        self.buffered.values().map(|b| b.end_ms - position_ms).min().unwrap_or(0).max(0)
    }

    /// whether everything up to the end has come
    pub fn done(&self) -> bool {
        !self.buffered.is_empty() && self.buffered.iter().all(|(id, b)| self.inits.get(id).is_some_and(|i| i.end_segment > 0 && b.last >= i.end_segment))
    }

    /// how long to wait before the next request: the backoff if there is one, else until the buffer drops a
    /// segment's length under the server's target (as the web player does: ~every 5 s while playing)
    pub fn wait_ms(&self, position_ms: i64) -> i64 {
        let target = self.policy.audio_readahead_ms.max(self.policy.video_readahead_ms).max(10_000);
        let ahead = self.ahead_ms(position_ms);
        let fill = if ahead + 5_000 < target { 0 } else { (ahead + 5_000 - target).min(self.policy.max_gap_ms.max(10_000)) };
        self.policy.backoff_ms.max(fill)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn ump(t: u32, p: &[u8]) -> Vec<u8> {
        // the 1- and 2-byte forms are enough for tests
        let enc = |v: u64, out: &mut Vec<u8>| if v < 0x80 { out.push(v as u8) } else { out.push(0x80 | (v % 64) as u8); out.push((v / 64) as u8) };
        let mut out = Vec::new();
        enc(t as u64, &mut out);
        enc(p.len() as u64, &mut out);
        out.extend_from_slice(p);
        out
    }

    #[test]
    fn ump_varints() {
        let cases: [(&[u8], u64); 5] = [
            (&[0x2A], 42),
            (&[0x81, 0x02], 1 + 64 * 2),
            (&[0xC3, 0x01, 0x01], 3 + 32 * (1 + 256)),
            (&[0xE5, 0x01, 0x00, 0x01], 5 + 16 * (1 + 65536)),
            (&[0xF0, 0x78, 0x56, 0x34, 0x12], 0x12345678),
        ];
        for (b, want) in cases {
            let mut i = 0;
            assert_eq!(ump_varint(b, &mut i), Some(want));
            assert_eq!(i, b.len());
        }
    }

    #[test]
    fn a_whole_answer() {
        let mut s = Session::new(Setup { url: "https://rr1.googlevideo.com/videoplayback?id=x".into(), cpn: "c".into(), client_version: "2".into(), ..Default::default() });
        let mut fid = W::default();
        fid.int(1, 251); fid.int(2, 99); fid.str(3, "lang=ko");
        let mut init = W::default();
        init.str(1, "vid"); init.bytes(2, &fid.0); init.int(3, 6000); init.int(4, 3); init.str(5, "audio/webm; codecs=\"opus\"");
        let mut head = W::default();
        head.int(1, 0); head.int(3, 251); head.int(9, 1); head.int(11, 0); head.int(12, 2000); head.bytes(13, &fid.0); head.int(14, 5);
        let mut pol = W::default();
        pol.int(1, 15000); pol.int(2, 15000); pol.int(3, 60000); pol.bytes(7, b"cookie");
        let mut ctx = W::default();
        ctx.int(1, 5); ctx.bytes(3, b"signed"); ctx.int(4, 1); ctx.int(5, 2);
        let mut body = Vec::new();
        body.extend(ump(part::STREAM_PROTECTION_STATUS, &[8, 1]));
        body.extend(ump(part::SABR_CONTEXT_UPDATE, &ctx.0));
        body.extend(ump(part::FORMAT_INITIALIZATION_METADATA, &init.0));
        body.extend(ump(part::NEXT_REQUEST_POLICY, &pol.0));
        body.extend(ump(part::MEDIA_HEADER, &head.0));
        body.extend(ump(part::MEDIA, &[0, 1, 2, 3]));
        body.extend(ump(part::MEDIA, &[0, 4, 5]));
        body.extend(ump(part::MEDIA_END, &[0]));
        let ev = s.answer(&body, 100);
        assert!(matches!(ev[0], Event::Protection(1)));
        assert!(matches!(&ev[1], Event::Init(i) if i.mime.starts_with("audio/webm") && i.end_segment == 3 && i.id.xtags == "lang=ko"));
        assert!(matches!(&ev[2], Event::Segment(g) if g.data == [1, 2, 3, 4, 5] && g.number == 1 && g.duration_ms == 2000));
        assert_eq!(s.policy.audio_readahead_ms, 15000);
        assert_eq!(s.ahead_ms(500), 1500);
        assert!(!s.done());

        // the next request carries the cookie, the context, the buffered range, and counts on
        assert_eq!(s.url(), "https://rr1.googlevideo.com/videoplayback?id=x&cpn=c&cver=2&rn=1&alr=yes");
        let req = s.request(&PlayerState { position_ms: 500, ..Default::default() });
        assert_eq!(s.rn, 2);
        let f = fields(&req);
        let st = fields(get(&f, 19).unwrap().bytes());
        assert_eq!(get(&st, 3).unwrap().bytes(), b"cookie");
        let c = fields(get(&st, 5).unwrap().bytes());
        assert_eq!((get(&c, 1).unwrap().int(), get(&c, 2).unwrap().bytes()), (5, &b"signed"[..]));
        let br = fields(get(&f, 3).unwrap().bytes());
        assert_eq!((get(&br, 2).unwrap().int(), get(&br, 3).unwrap().int(), get(&br, 5).unwrap().int()), (0, 2000, 1));
        let abr = fields(get(&f, 1).unwrap().bytes());
        assert_eq!(get(&abr, 28).unwrap().int(), 500);
    }

    #[test]
    fn waits_out_a_backoff() {
        let mut s = Session::new(Setup::default());
        let mut pol = W::default();
        pol.int(1, 15000); pol.int(2, 15000); pol.int(3, 60000); pol.int(4, 2000);
        s.answer(&ump(part::NEXT_REQUEST_POLICY, &pol.0), 10);
        assert_eq!(s.wait_ms(0), 2000);
    }
}
