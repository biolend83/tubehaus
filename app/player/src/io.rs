//! Reading: files, and HTTP(S) in pieces (YouTube crawls on one long request, so 10 MB at a time, as the app's local
//! proxy did for mpv), handed to FFmpeg as its input. A live playlist's segments come through here too (io_open).

use crate::ff::{averror, sys, AVERROR_EOF};
use std::ffi::{c_char, c_int, c_void, CStr};
use std::fs::File;
use std::io::{Read, Seek, SeekFrom};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, OnceLock};
use std::time::Duration;

const PIECE: u64 = 10 << 20;
const TRIES: u32 = 3;
const NEAR: u64 = 256 << 10;

pub trait Source: Send {
    fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize>;
    fn seek(&mut self, pos: u64) -> std::io::Result<()>;
    fn size(&self) -> Option<u64>;
    fn pos(&self) -> u64;
}

struct FileSource {
    f: File,
    pos: u64,
    size: u64,
}

impl Source for FileSource {
    fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
        let n = self.f.read(buf)?;
        self.pos += n as u64;
        Ok(n)
    }
    fn seek(&mut self, pos: u64) -> std::io::Result<()> {
        self.f.seek(SeekFrom::Start(pos))?;
        self.pos = pos;
        Ok(())
    }
    fn size(&self) -> Option<u64> { Some(self.size) }
    fn pos(&self) -> u64 { self.pos }
}

/// this computer's own addresses (the app's SABR server) never go through a proxy
fn agent_for(url: &str) -> &'static ureq::Agent {
    let local = ["http://127.0.0.1", "http://localhost", "http://[::1]"].iter().any(|p| url.starts_with(p));
    agent(local)
}

fn agent(direct: bool) -> &'static ureq::Agent {
    static A: OnceLock<ureq::Agent> = OnceLock::new();
    static D: OnceLock<ureq::Agent> = OnceLock::new();
    (if direct { &D } else { &A }).get_or_init(|| {
        let b = ureq::AgentBuilder::new()
            .timeout_connect(Duration::from_secs(10))
            // the app's own server on this computer (SABR) keeps a request open while it waits for YouTube
            .timeout_read(Duration::from_secs(40))
            .redirects(5)
            .user_agent("Mozilla/5.0");
        // the system's proxy setting, as the engine follows it (the stream's address is tied to where it was asked from)
        let b = match std::env::var("HTTPS_PROXY").ok().or_else(|| std::env::var("https_proxy").ok()).filter(|p| !p.is_empty() && !direct) {
            Some(p) => match ureq::Proxy::new(p) { Ok(p) => b.proxy(p), Err(_) => b },
            None => b,
        };
        b.build()
    })
}

fn io_err(s: impl Into<String>) -> std::io::Error { std::io::Error::new(std::io::ErrorKind::Other, s.into()) }

struct HttpSource {
    url: String,
    headers: Arc<Vec<(String, String)>>,
    abort: Arc<AtomicBool>,
    pos: u64,
    size: Option<u64>,
    /// the open answer and where its bytes end (exclusive)
    body: Option<Box<dyn Read + Send>>,
    end: u64,
    /// the server answers ranges; until a first answer says otherwise, assumed
    ranged: bool,
}

impl HttpSource {
    fn open(&mut self) -> std::io::Result<bool> {
        let mut last = io_err("no answer");
        for i in 0..TRIES {
            if self.abort.load(Ordering::Relaxed) { return Err(io_err("stopped")); }
            if i > 0 { std::thread::sleep(Duration::from_millis(400 * i as u64)); }
            let mut req = agent_for(&self.url).get(&self.url);
            for (k, v) in self.headers.iter() { req = req.set(k, v); }
            if self.ranged {
                let to = self.size.map(|s| (self.pos + PIECE).min(s) - 1).unwrap_or(self.pos + PIECE - 1);
                req = req.set("Range", &format!("bytes={}-{}", self.pos, to));
            }
            match req.call() {
                Ok(r) => {
                    if r.status() == 206 {
                        // "bytes a-b/total"
                        let cr = r.header("Content-Range").unwrap_or("").to_string();
                        let (span, total) = cr.trim_start_matches("bytes ").split_once('/').unwrap_or(("", ""));
                        if let Ok(t) = total.parse::<u64>() { self.size = Some(t); }
                        let b = span.split_once('-').and_then(|(_, b)| b.parse::<u64>().ok()).map(|b| b + 1).unwrap_or(u64::MAX);
                        self.end = b;
                        self.body = Some(Box::new(r.into_reader()));
                    } else {
                        // the whole thing: no ranges here; read past what comes before pos
                        self.ranged = false;
                        self.size = r.header("Content-Length").and_then(|l| l.parse().ok());
                        let mut rd = r.into_reader();
                        if self.pos > 0 { std::io::copy(&mut (&mut rd).take(self.pos), &mut std::io::sink())?; }
                        self.end = u64::MAX;
                        self.body = Some(Box::new(rd));
                    }
                    return Ok(true);
                }
                // past the end
                Err(ureq::Error::Status(416, _)) => return Ok(false),
                Err(ureq::Error::Status(c, _)) if c == 403 || c == 404 || c == 410 => return Err(io_err(format!("HTTP {c}"))),
                Err(e) => last = io_err(e.to_string()),
            }
        }
        Err(last)
    }
}

impl Source for HttpSource {
    fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
        let mut fails = 0;
        loop {
            if self.abort.load(Ordering::Relaxed) { return Err(io_err("stopped")); }
            if self.size.is_some_and(|s| self.pos >= s) { return Ok(0); }
            if self.body.is_none() && !self.open()? { return Ok(0); }
            let r = self.body.as_mut().unwrap().read(buf);
            match r {
                Ok(0) => {
                    self.body = None;
                    // the end of a piece: the next one, unless that was all
                    if !self.ranged || self.size.is_none() && self.end == u64::MAX { return Ok(0); }
                }
                Ok(n) => { self.pos += n as u64; return Ok(n); }
                Err(e) => {
                    self.body = None;
                    fails += 1;
                    if fails >= TRIES { return Err(e); }
                }
            }
        }
    }
    fn seek(&mut self, pos: u64) -> std::io::Result<()> {
        // a little further on: the bytes between are read and dropped, which is quicker than asking again
        if pos > self.pos && pos - self.pos <= NEAR && pos < self.end {
            if let Some(b) = self.body.as_mut() {
                let gap = pos - self.pos;
                if std::io::copy(&mut b.take(gap), &mut std::io::sink()).is_ok_and(|n| n == gap) { self.pos = pos; }
            }
        }
        if pos != self.pos {
            self.body = None;
            self.pos = pos;
        }
        Ok(())
    }
    fn size(&self) -> Option<u64> { self.size }
    fn pos(&self) -> u64 { self.pos }
}

/// [url]: a path, a file: URL, or http(s)
pub fn open_source(url: &str, headers: Arc<Vec<(String, String)>>, abort: Arc<AtomicBool>) -> std::io::Result<Box<dyn Source>> {
    if url.starts_with("http://") || url.starts_with("https://") {
        return Ok(Box::new(HttpSource { url: url.to_string(), headers, abort, pos: 0, size: None, body: None, end: 0, ranged: true }));
    }
    let path = url.strip_prefix("file://").map(|p| if cfg!(windows) { p.trim_start_matches('/') } else { p }).unwrap_or(url);
    let path = percent_decode(path);
    let f = File::open(&path)?;
    let size = f.metadata()?.len();
    Ok(Box::new(FileSource { f, pos: 0, size }))
}

fn percent_decode(s: &str) -> String {
    if !s.contains('%') { return s.to_string(); }
    let b = s.as_bytes();
    let mut out = Vec::with_capacity(b.len());
    let mut i = 0;
    while i < b.len() {
        if b[i] == b'%' && i + 2 < b.len() {
            if let Ok(v) = u8::from_str_radix(&s[i + 1..i + 3], 16) { out.push(v); i += 3; continue; }
        }
        out.push(b[i]);
        i += 1;
    }
    String::from_utf8_lossy(&out).into_owned()
}

// ------------------------------------------------------------------ FFmpeg's side

struct Io {
    src: Box<dyn Source>,
}

unsafe extern "C" fn io_read(op: *mut c_void, buf: *mut u8, size: c_int) -> c_int {
    let io = &mut *(op as *mut Io);
    let s = std::slice::from_raw_parts_mut(buf, size.max(0) as usize);
    match io.src.read(s) {
        Ok(0) => AVERROR_EOF,
        Ok(n) => n as c_int,
        Err(_) => averror(libc::EIO),
    }
}

unsafe extern "C" fn io_seek(op: *mut c_void, offset: i64, whence: c_int) -> i64 {
    let io = &mut *(op as *mut Io);
    let w = whence & !(sys::AVSEEK_FORCE as c_int);
    if w & sys::AVSEEK_SIZE as c_int != 0 { return io.src.size().map(|s| s as i64).unwrap_or(-1); }
    let target = match w {
        0 => offset,
        1 => io.src.pos() as i64 + offset,
        2 => match io.src.size() { Some(s) => s as i64 + offset, None => return -1 },
        _ => return -1,
    };
    if target < 0 { return -1; }
    match io.src.seek(target as u64) { Ok(()) => target, Err(_) => -1 }
}

/// an FFmpeg reader over [src]; freed with [free_avio]
pub unsafe fn avio_for(src: Box<dyn Source>) -> *mut sys::AVIOContext {
    const BUF: usize = 256 << 10;
    let seekable = src.size().is_some();
    let buf = sys::av_malloc(BUF) as *mut u8;
    let op = Box::into_raw(Box::new(Io { src })) as *mut c_void;
    let pb = sys::avio_alloc_context(buf, BUF as c_int, 0, op, Some(io_read), None, Some(io_seek));
    if !seekable { (*pb).seekable = 0; }
    pb
}

pub unsafe fn free_avio(pb: &mut *mut sys::AVIOContext) {
    if pb.is_null() { return; }
    let op = (**pb).opaque as *mut Io;
    if !op.is_null() { drop(Box::from_raw(op)); }
    sys::av_freep(&mut (**pb).buffer as *mut *mut u8 as *mut c_void);
    sys::avio_context_free(pb);
}

/// "https://host:port"
fn origin(u: &str) -> &str { let from = u.find("://").map_or(0, |i| i + 3); u[from..].find(['/', '?', '#']).map_or(u, |i| &u[..from + i]) }

/// what an input's extra files (a live playlist's segments) are opened with: in the AVFormatContext's opaque
pub struct Env {
    /// what was opened: only its own server gets the headers (a playlist may name files of others)
    pub url: String,
    pub headers: Arc<Vec<(String, String)>>,
    pub abort: Arc<AtomicBool>,
}

pub unsafe extern "C" fn io_open(s: *mut sys::AVFormatContext, pb: *mut *mut sys::AVIOContext, url: *const c_char, flags: c_int,
                                 _opts: *mut *mut sys::AVDictionary) -> c_int {
    if flags & sys::AVIO_FLAG_WRITE as c_int != 0 { return averror(libc::EPERM); }
    let env = &*((*s).opaque as *const Env);
    let u = CStr::from_ptr(url).to_string_lossy();
    let headers = if origin(&u) == origin(&env.url) { env.headers.clone() } else { Arc::default() };
    match open_source(&u, headers, env.abort.clone()) {
        Ok(src) => { *pb = avio_for(src); 0 }
        Err(_) => averror(libc::EIO),
    }
}

pub unsafe extern "C" fn io_close2(_s: *mut sys::AVFormatContext, pb: *mut sys::AVIOContext) -> c_int {
    let mut p = pb;
    free_avio(&mut p);
    0
}

pub unsafe extern "C" fn interrupted(op: *mut c_void) -> c_int {
    (*(op as *const AtomicBool)).load(Ordering::Relaxed) as c_int
}
