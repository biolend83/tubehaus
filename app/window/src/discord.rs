//! What is playing, told to the Discord app on this computer (Settings → System → Discord Rich Presence; off until it is
//! switched on), after DiscordPresence.kt. It goes over Discord's own pipe to that app, and nowhere else.
use std::io::{Error, ErrorKind, Read, Result, Write};
use std::sync::mpsc::{channel, RecvTimeoutError, Sender};
use std::time::{Duration, Instant};

use serde_json::{json, Value};

use crate::{now_secs, Ui};

/// TubeHaus, as Discord knows it.
const APP: &str = "768680278604382238";
const AGAIN: Duration = Duration::from_secs(15);
/// An answer takes no longer than this, or Discord hangs.
const WAIT: Duration = Duration::from_secs(2);
/// A pause this long isn't watching any more.
const LEFT: Duration = Duration::from_secs(120);
/// Its longest line.
const LINE: usize = 128;

#[derive(Default)]
pub struct Discord {
    to: Option<Sender<Value>>,
    last: Value,
    start: i64,
    paused: Option<Instant>,
    due: Option<Instant>,
}

fn line(s: &str) -> String {
    let s: String = s.chars().filter(|c| !c.is_control()).take(LINE).collect();
    // (one letter alone is refused)
    if s.trim().chars().count() < 2 { format!("{}  ", s.trim()) } else { s }
}

/// What is shown for it. `start`: when it would have begun, had it played without a stop, on this computer's clock.
fn activity(title: &str, author: &str, picture: &str, music: bool, playing: bool, start: i64, len_sec: i64, speed: f64) -> Value {
    let mut a = json!({
        "name": "TubeHaus", "type": if music { 2 } else { 3 }, "details": line(title),
        "state": line(&if playing { author.to_owned() } else if author.is_empty() { "Paused".to_owned() } else { format!("{} • Paused", author.chars().take(LINE - 9).collect::<String>()) }),
    });
    if picture.starts_with("https://") && picture.len() <= 256 { a["assets"] = json!({ "large_image": picture }); }
    if playing {
        a["timestamps"] = json!({ "start": start });
        if len_sec > 0 { a["timestamps"]["end"] = (start + (len_sec as f64 / speed.max(0.1)) as i64).into(); }
    }
    a
}

impl Ui {
    /// Once a second: Discord hears only of what changed.
    pub fn discord_tick(&mut self) {
        if self.discord.due.is_some_and(|t| Instant::now() < t) { return; }
        self.discord.due = Some(Instant::now() + Duration::from_secs(1));
        let on = self.flag("discordRpc") && !self.w.global::<crate::Nav>().get_incognito();
        if !on && self.discord.to.is_none() { return; }
        let now = if on { self.discord_now() } else { Value::Null };
        if !on {
            // (its thread ends with this, and takes back what is shown)
            self.discord = Discord::default();
            return;
        }
        if now == self.discord.last { return; }
        let to = self.discord.to.get_or_insert_with(|| { let (to, from) = channel(); std::thread::spawn(move || talk(&from)); to });
        if to.send(now.clone()).is_ok() { self.discord.last = now; } else { self.discord.to = None; }
    }

    fn discord_now(&mut self) -> Value {
        let Some(s) = self.player.stream() else {
            // (between two songs: what was said stands a moment longer)
            if self.music.playing_song && self.player.wants() && !self.steady.c.stopped() && !self.steady.c.waiting() { return self.discord.last.clone(); }
            self.discord.paused = None;
            return Value::Null;
        };
        let st = self.player.state();
        if st.ended { return Value::Null; }
        let playing = st.playing || st.buffering;
        if playing { self.discord.paused = None; }
        else if self.discord.paused.get_or_insert_with(Instant::now).elapsed() > LEFT { return Value::Null; }
        let music = self.music.playing_song;
        let speed = if music { 1.0 } else { self.player_speed_now() };
        let (title, author, picture) = match &self.music.now {
            Some(n) if music => (n.title.clone(), n.artist.clone(), n.art.clone()),
            _ => (self.watch.video.title.clone(), self.watch.video.author.clone(), format!("https://i.ytimg.com/vi/{}/hqdefault.jpg", s.id)),
        };
        if title.is_empty() { return Value::Null; }
        let begun = now_secs() - (st.pos_ms as f64 / 1000.0 / speed.max(0.1)) as i64;
        // (a second's difference is the clock's, not a jump)
        if (begun - self.discord.start).abs() > 2 { self.discord.start = begun; }
        activity(&title, &author, &picture, music, playing, self.discord.start, if s.live { 0 } else { st.len_ms / 1000 }, speed)
    }
}

use slint::ComponentHandle;

// ---------------------------------------------------------------------------------------------- the pipe

/// Hears what is to be shown until the window has nothing more to say.
fn talk(from: &std::sync::mpsc::Receiver<Value>) {
    let (mut pipe, mut shown, mut want): (Option<Pipe>, Value, Value) = (None, Value::Null, Value::Null);
    let mut tried: Option<Instant> = None;
    loop {
        match from.recv_timeout(AGAIN) {
            Ok(v) => { want = v; while let Ok(v) = from.try_recv() { want = v; } }
            Err(RecvTimeoutError::Timeout) => {}
            Err(RecvTimeoutError::Disconnected) => { if let Some(mut p) = pipe { let _ = say(&mut p, &Value::Null); } return; }
        }
        if want == shown && pipe.is_some() { continue; }
        if pipe.is_none() {
            // (Discord isn't running: looked for again in a while)
            if want.is_null() || tried.is_some_and(|t| t.elapsed() < AGAIN) { continue; }
            tried = Some(Instant::now());
            pipe = open();
        }
        let Some(p) = pipe.as_mut() else { continue };
        match say(p, &want) { Ok(()) => shown = want.clone(), Err(_) => { pipe = None; shown = Value::Null; } }
    }
}

/// opcode, length, JSON
fn frame(op: u32, v: &Value) -> Vec<u8> {
    let b = v.to_string();
    let mut out = Vec::with_capacity(8 + b.len());
    out.extend(op.to_le_bytes());
    out.extend((b.len() as u32).to_le_bytes());
    out.extend(b.as_bytes());
    out
}

fn answer(p: &mut Pipe) -> Result<(u32, Value)> {
    let mut head = [0u8; 8];
    p.fill(&mut head)?;
    let (op, len) = (u32::from_le_bytes([head[0], head[1], head[2], head[3]]), u32::from_le_bytes([head[4], head[5], head[6], head[7]]) as usize);
    if len > 1 << 20 { return Err(Error::new(ErrorKind::InvalidData, "too long")); }
    let mut b = vec![0; len];
    p.fill(&mut b)?;
    Ok((op, serde_json::from_slice(&b).unwrap_or(Value::Null)))
}

fn say(p: &mut Pipe, what: &Value) -> Result<()> {
    let nonce = format!("{:x}", std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map_or(0, |d| d.as_nanos()));
    p.0.write_all(&frame(1, &json!({ "cmd": "SET_ACTIVITY", "args": { "pid": std::process::id(), "activity": what }, "nonce": nonce })))?;
    p.0.flush()?;
    match answer(p)? { (1, _) => Ok(()), _ => Err(Error::new(ErrorKind::ConnectionAborted, "closed")) }
}

fn greet(mut p: Pipe) -> Option<Pipe> {
    p.0.write_all(&frame(0, &json!({ "v": 1, "client_id": APP }))).ok()?;
    p.0.flush().ok()?;
    let (op, v) = answer(&mut p).ok()?;
    (op == 1 && v["evt"] == "READY").then_some(p)
}

#[cfg(windows)]
struct Pipe(std::fs::File);

#[cfg(windows)]
impl Pipe {
    /// Reads all of `b`, or gives up: a read of a pipe itself waits forever.
    fn fill(&mut self, b: &mut [u8]) -> Result<()> {
        use std::os::windows::io::AsRawHandle;
        #[link(name = "kernel32")]
        extern "system" { fn PeekNamedPipe(pipe: *mut core::ffi::c_void, buf: *mut u8, size: u32, read: *mut u32, there: *mut u32, left: *mut u32) -> i32; }
        let until = Instant::now() + WAIT;
        loop {
            let mut there = 0u32;
            let ok = unsafe { PeekNamedPipe(self.0.as_raw_handle().cast(), std::ptr::null_mut(), 0, std::ptr::null_mut(), &mut there, std::ptr::null_mut()) };
            if ok == 0 { return Err(Error::last_os_error()); }
            if there as usize >= b.len() { return self.0.read_exact(b); }
            if Instant::now() > until { return Err(Error::new(ErrorKind::TimedOut, "no answer")); }
            std::thread::sleep(Duration::from_millis(20));
        }
    }
}

#[cfg(windows)]
fn open() -> Option<Pipe> {
    (0..10).find_map(|i| std::fs::File::options().read(true).write(true).open(format!(r"\\?\pipe\discord-ipc-{i}")).ok().and_then(|f| greet(Pipe(f))))
}

#[cfg(unix)]
struct Pipe(std::os::unix::net::UnixStream);

#[cfg(unix)]
impl Pipe {
    fn fill(&mut self, b: &mut [u8]) -> Result<()> { self.0.read_exact(b) }
}

#[cfg(unix)]
fn open() -> Option<Pipe> {
    let mut dirs: Vec<std::path::PathBuf> = ["XDG_RUNTIME_DIR", "TMPDIR", "TMP", "TEMP"].iter().filter_map(|k| std::env::var_os(k)).map(Into::into).collect();
    dirs.push("/tmp".into());
    // (as a package of its own, Discord has its pipe one folder further down)
    let subs = ["", "app/com.discordapp.Discord", "app/com.discordapp.DiscordCanary", "app/com.discordapp.DiscordPTB", "snap.discord", "snap.discord-canary"];
    dirs.iter().flat_map(|d| subs.iter().map(move |s| d.join(s))).flat_map(|d| (0..10).map(move |i| d.join(format!("discord-ipc-{i}")))).find_map(|at| {
        let s = std::os::unix::net::UnixStream::connect(at).ok()?;
        s.set_read_timeout(Some(WAIT)).ok()?;
        s.set_write_timeout(Some(WAIT)).ok()?;
        greet(Pipe(s))
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_frame_has_its_length_in_front() {
        let f = frame(1, &json!({ "a": 1 }));
        assert_eq!((&f[..8], &f[8..]), (&[1, 0, 0, 0, 7, 0, 0, 0][..], &b"{\"a\":1}"[..]));
    }

    #[test]
    fn what_is_shown() {
        let a = activity("A video", "Someone", "https://i.ytimg.com/vi/x/hqdefault.jpg", false, true, 1000, 120, 2.0);
        assert_eq!((&a["type"], &a["timestamps"]["start"], &a["timestamps"]["end"]), (&json!(3), &json!(1000), &json!(1060)));
        let p = activity(&"x".repeat(300), "Someone", "", true, false, 0, 0, 1.0);
        assert_eq!(p["details"].as_str().unwrap().len(), LINE);
        assert_eq!(p["state"], "Someone • Paused");
        assert!(p["timestamps"].is_null() && p["assets"].is_null());
    }
}
