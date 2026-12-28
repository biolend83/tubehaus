//! "Send to TV", and watching together: screens and rooms ask, and are answered when something happens. In memory only;
//! nothing of it is written anywhere. Here one window asks, so both serve its own tabs and what is told to it.
use std::collections::HashMap;
use std::sync::{LazyLock, Mutex, MutexGuard, PoisonError};
use std::time::{Duration, Instant};

use regex::Regex;
use serde_json::{Map, Value, json};
use tokio::sync::Notify;
use tokio::time::timeout_at;

use crate::library::{text, whole, yes};
use crate::youtube::tree::{is_video, list, str};
use crate::youtube::{Asked, asked};

/// A question is held this long, and who asks counts as here for a while longer.
const HOLD: Duration = Duration::from_secs(25);
const SCREEN: Duration = Duration::from_secs(75);
const HERE: Duration = Duration::from_secs(60);
/// A command older than this isn't followed any more, and at most this many wait.
const COMMAND: Duration = Duration::from_secs(60);
const COMMANDS: usize = 50;
/// A room without anyone for this long is closed.
const EMPTY: Duration = Duration::from_secs(1800);
const ROOMS: usize = 200;
const PEOPLE: usize = 20;
const CHAT: usize = 50;
const SONGS: usize = 200;
const DAY: i64 = 86_400;
const LETTERS: &[u8] = b"ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
const REACTS: [&str; 5] = ["❤️", "😂", "😮", "👏", "🔥"];

type Said = (u16, Value);

fn no(status: u16, says: &str) -> Said { (status, json!({ "error": says })) }

/// Seconds since 1970, with their parts: the page counts a video on from there.
fn clock() -> f64 { std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map_or(0.0, |d| d.as_secs_f64()) }

fn random(n: usize) -> Vec<u8> { let mut b = vec![0u8; n]; getrandom::getrandom(&mut b).expect("random bytes"); b }

fn is_id(s: &str) -> bool { (8..=64).contains(&s.len()) && s.bytes().all(|b| b.is_ascii_alphanumeric() || b"_-".contains(&b)) }

/// A text without line breaks and the like.
fn line(v: &Value, most: usize) -> String { str(v).replace(|c: char| c.is_control(), " ").trim().chars().take(most).collect() }

// ------------------------------------------------------------------ screens

struct Screen { name: String, tv: bool, remote: bool, seen: Instant, now: Value, told: Instant }

struct Command { seq: i64, to: String, cmd: Value, from: String, at: Instant }

#[derive(Default)]
struct Screens { all: HashMap<String, Screen>, queue: Vec<Command>, seq: i64 }

/// A command as it is passed on. Err: what is wrong with it.
fn command(c: &Value) -> Result<Value, &'static str> {
    let kind = str(&c["type"]);
    let mut out = json!({ "type": kind });
    let number = |v: &Value, from: i64, to: i64| if v.is_null() || v.is_number() || str(v).parse::<f64>().is_ok() { Ok(whole(v).clamp(from, to)) } else { Err("Bad request") };
    match kind {
        "toggle" | "stop" | "pause" | "resume" => {}
        "play" => {
            if !is_video(str(&c["id"])) { return Err("Invalid video ID"); }
            out["id"] = c["id"].clone();
            out["t"] = number(&c["t"], 0, DAY)?.into();
            let l = str(&c["list"]);
            if (2..=64).contains(&l.len()) && crate::youtube::tree::is_name(l) { out["list"] = l.into(); }
        }
        // to a moment, or this far on
        "seek" => if c["to"].is_null() { out["d"] = number(&c["d"], -3600, 3600)?.into() } else { out["to"] = number(&c["to"], 0, DAY)?.into() },
        _ => return Err("Bad request"),
    }
    Ok(out)
}

// ------------------------------------------------------------------ rooms

struct Person { id: String, name: String, seen: Instant }

struct Room {
    seq: i64,
    /// {v, t, playing, at, by, from, i?}: the video and where it was at that time, and who said so
    state: Value,
    /// in the order they came
    people: Vec<Person>,
    chat: Vec<Value>,
    reacts: Vec<Value>,
    music: bool,
    /// a listening room's songs, and since when they are these
    queue: Value,
    queue_at: i64,
}

fn name(v: &Value) -> String {
    let n: String = line(v, 200).replace(['<', '>'], "").trim().chars().take(30).collect();
    if n.is_empty() { "Guest".into() } else { n }
}

/// What someone's player says it does. None: with no video.
fn state(b: &Value, old: &Value) -> Option<Value> {
    let v = [&b["v"], &old["v"]].into_iter().map(str).find(|v| !v.is_empty()).filter(|v| is_video(v))?;
    let t = b["t"].as_f64().or_else(|| str(&b["t"]).parse().ok()).filter(|t| t.is_finite()).unwrap_or(0.0).clamp(0.0, DAY as f64);
    let mut s = json!({ "v": v, "t": t, "playing": yes(&b["playing"]), "at": clock() });
    if let Some(i) = b["i"].as_i64().filter(|i| (0..SONGS as i64).contains(i)) { s["i"] = i.into(); }
    Some(s)
}

fn song(x: &Value) -> Option<Value> {
    static ART: LazyLock<Regex> = LazyLock::new(|| Regex::new(r#"^https://[^\s"'<>\\]{1,500}$"#).expect("a pattern"));
    let id = Some(str(&x["id"])).filter(|i| is_video(i))?;
    let mut s = json!({ "id": id, "len": whole(&x["len"]).clamp(0, DAY), "art": Some(str(&x["art"])).filter(|a| ART.is_match(a)).unwrap_or("") });
    for k in ["title", "artist", "album"] { s[k] = line(&x[k], 200).into(); }
    for k in ["artistId", "albumId"] { s[k] = Some(str(&x[k])).filter(|i| i.len() <= 64 && crate::youtube::tree::is_name(i)).unwrap_or("").into(); }
    if yes(&x["auto"]) { s["auto"] = true.into(); }
    Some(s)
}

/// The songs as the one who changed them has them. Null: none were sent.
fn queue(b: &Value, me: &str) -> Value {
    let q = &b["queue"];
    let songs: Vec<Value> = list(&q["songs"]).iter().take(SONGS).filter_map(song).collect();
    if songs.is_empty() { return Value::Null; }
    let rep = Some(str(&q["rep"])).filter(|r| matches!(*r, "all" | "one")).unwrap_or("off");
    json!({ "songs": songs, "rep": rep, "from": me })
}

impl Room {
    fn here(&self) -> impl Iterator<Item = &Person> { self.people.iter().filter(|p| p.seen.elapsed() < HERE) }

    /// Who adds songs when the list runs out: whoever moved the room last or, once they are gone, the first one here.
    fn lead(&self) -> Option<&str> {
        let last = str(&self.state["from"]);
        self.here().find(|p| p.id == last).or_else(|| self.here().next()).map(|p| p.id.as_str())
    }

    fn view(&self, me: &str, since: i64) -> Map<String, Value> {
        let now = clock();
        let mut v = json!({
            "seq": self.seq, "state": self.state, "me": me, "now": now, "kind": if self.music { "music" } else { "video" }, "lead": self.lead() == Some(me),
            "members": self.here().map(|p| p.name.as_str()).collect::<Vec<_>>(), "chat": self.chat,
            "reacts": self.reacts.iter().filter(|r| now - r["at"].as_f64().unwrap_or(0.0) < 10.0).collect::<Vec<_>>(),
        });
        // (the songs only when they changed: a chat message needn't carry them)
        if !self.queue.is_null() && self.queue_at > since { v["queue"] = self.queue.clone(); }
        if let Value::Object(o) = v { o } else { Map::new() }
    }
}

fn with_code(code: &str, view: Map<String, Value>) -> Value {
    let mut o = Map::from_iter([("code".to_owned(), code.into())]);
    o.extend(view);
    Value::Object(o)
}

fn keep_last<T>(l: &mut Vec<T>, most: usize) { let over = l.len().saturating_sub(most); l.drain(..over); }

#[derive(Default)]
pub struct Rooms { screens: Mutex<Screens>, sent: Notify, rooms: Mutex<HashMap<String, Room>>, moved: Notify }

fn code_in(s: &str) -> String { s.trim().to_uppercase() }

impl Rooms {
    fn screens(&self) -> MutexGuard<'_, Screens> { self.screens.lock().unwrap_or_else(PoisonError::into_inner) }

    fn rooms(&self) -> MutexGuard<'_, HashMap<String, Room>> { self.rooms.lock().unwrap_or_else(PoisonError::into_inner) }

    // -------------------------------------------------------------- screens

    fn devices(&self) -> Said {
        let s = self.screens();
        let on: Vec<Value> = s.all.iter().filter(|(_, d)| d.seen.elapsed() < SCREEN).map(|(id, d)| json!({ "id": id, "name": d.name, "tv": d.tv, "mine": true, "remote": d.remote })).collect();
        (200, json!({ "devices": on }))
    }

    fn send(&self, b: &Value) -> Said {
        let to = str(&b["to"]);
        if !is_id(to) { return no(400, "Bad request"); }
        let cmd = match command(&b["cmd"]) { Ok(c) => c, Err(e) => return no(400, e) };
        let mut s = self.screens();
        if s.all.get(to).is_none_or(|d| d.seen.elapsed() > SCREEN) { return no(404, "That device is off"); }
        s.seq += 1;
        let c = Command { seq: s.seq, to: to.to_owned(), cmd, from: text(&b["from"], 40), at: Instant::now() };
        s.queue.push(c);
        keep_last(&mut s.queue, COMMANDS);
        self.sent.notify_waiters();
        (200, json!({ "ok": true }))
    }

    /// A screen says what it plays.
    fn plays(&self, b: &Value) -> Said {
        let v = str(&b["v"]);
        if !v.is_empty() && !is_video(v) { return no(400, "Invalid video ID"); }
        let ms = |k: &str| whole(&b[k]).clamp(0, DAY * 1000);
        let now = if v.is_empty() { Value::Null } else {
            json!({ "v": v, "pos": ms("pos"), "len": ms("len"), "playing": yes(&b["playing"]), "ended": yes(&b["ended"]), "title": text(&b["title"], 200) })
        };
        let mut s = self.screens();
        let Some(d) = s.all.get_mut(str(&b["id"])) else { return no(404, "That device is off") };
        (d.now, d.told) = (now, Instant::now());
        (200, json!({ "ok": true }))
    }

    fn playing(&self, q: &Asked) -> Said {
        let s = self.screens();
        match s.all.get(asked(q, "id")).filter(|d| d.seen.elapsed() <= SCREEN) {
            Some(d) => (200, json!({ "now": d.now, "age": d.told.elapsed().as_millis() as u64 })),
            None => no(404, "That device is off"),
        }
    }

    /// A screen waits for commands; while it does it is listed.
    async fn commands(&self, q: &Asked) -> Said {
        let id = asked(q, "id");
        if !is_id(id) { return no(400, "bad id"); }
        let since: i64 = asked(q, "since").parse().unwrap_or(-1);
        let name = Some(asked(q, "name")).filter(|n| !n.is_empty()).unwrap_or("Device").chars().take(40).collect();
        {
            let mut s = self.screens();
            let old = s.all.remove(id);
            let (now, told) = old.map_or((Value::Null, Instant::now()), |o| (o.now, o.told));
            s.all.retain(|_, d| d.seen.elapsed() < EMPTY);
            s.all.insert(id.to_owned(), Screen { name, tv: asked(q, "tv") == "1", remote: asked(q, "remote") == "1", seen: Instant::now(), now, told });
            // the first time: what was sent before isn't for it
            if since < 0 { return (200, json!({ "seq": s.seq, "cmds": [] })); }
        }
        let until = tokio::time::Instant::now() + HOLD;
        loop {
            let news = self.sent.notified();
            tokio::pin!(news);
            news.as_mut().enable();
            let late = tokio::time::Instant::now() >= until;
            {
                let mut s = self.screens();
                if let Some(d) = s.all.get_mut(id) { d.seen = Instant::now(); }
                let mine: Vec<Value> = s.queue.iter().filter(|c| c.seq > since && c.to == id && c.at.elapsed() < COMMAND).map(|c| json!({ "cmd": c.cmd, "from": c.from })).collect();
                if late || !mine.is_empty() { return (200, json!({ "seq": s.seq, "cmds": mine })); }
            }
            let _ = timeout_at(until, news).await;
        }
    }

    // -------------------------------------------------------------- rooms

    fn create(&self, b: &Value) -> Said {
        let Some(mut state) = state(b, &Value::Null) else { return no(400, "Invalid video ID") };
        let mut rooms = self.rooms();
        rooms.retain(|_, r| r.people.iter().any(|p| p.seen.elapsed() < EMPTY));
        if rooms.len() >= ROOMS { return no(503, "Too many rooms are open. Please try again later"); }
        let code = loop {
            let c: String = random(6).iter().map(|b| char::from(LETTERS[usize::from(*b) % LETTERS.len()])).collect();
            if !rooms.contains_key(&c) { break c; }
        };
        let me = Person { id: random(8).iter().map(|x| format!("{x:02x}")).collect(), name: name(&b["name"]), seen: Instant::now() };
        (state["by"], state["from"]) = (me.name.clone().into(), me.id.clone().into());
        let music = b["kind"] == "music";
        let (id, queue) = (me.id.clone(), if music { queue(b, &me.id) } else { Value::Null });
        let r = Room { seq: 1, state, people: vec![me], chat: Vec::new(), reacts: Vec::new(), music, queue, queue_at: 1 };
        let said = with_code(&code, r.view(&id, 0));
        rooms.insert(code, r);
        (200, said)
    }

    fn join(&self, b: &Value) -> Said {
        let (code, me) = (code_in(str(&b["code"])), str(&b["me"]));
        let mut rooms = self.rooms();
        let Some(r) = rooms.get_mut(&code) else { return no(404, "That room is closed") };
        r.people.retain(|p| p.id == me || p.seen.elapsed() < EMPTY);
        let known = r.people.iter().position(|p| p.id == me);
        if known.is_none() && r.here().count() >= PEOPLE { return no(403, "That room is full"); }
        let id = known.map_or_else(|| random(8).iter().map(|x| format!("{x:02x}")).collect(), |_| me.to_owned());
        let p = Person { id: id.clone(), name: name(&b["name"]), seen: Instant::now() };
        match known { Some(i) => r.people[i] = p, None => r.people.push(p) }
        r.seq += 1;
        self.moved.notify_waiters();
        (200, with_code(&code, r.view(&id, 0)))
    }

    /// Someone played, paused, went elsewhere, picked another video, said something or left.
    fn update(&self, b: &Value) -> Said {
        let (code, me) = (code_in(str(&b["code"])), str(&b["me"]));
        let mut rooms = self.rooms();
        let Some((r, at)) = rooms.get_mut(&code).and_then(|r| { let i = r.people.iter().position(|p| p.id == me)?; Some((r, i)) }) else { return no(404, "That room is closed") };
        r.people[at].seen = Instant::now();
        let by = r.people[at].name.clone();
        if yes(&b["leave"]) {
            r.people.remove(at);
        } else if yes(&b["say"]) {
            let says = line(&b["say"], 300);
            if !says.is_empty() { r.chat.push(json!({ "name": by, "text": says, "at": clock() })); }
            keep_last(&mut r.chat, CHAT);
        } else if REACTS.contains(&str(&b["react"])) {
            r.reacts.push(json!({ "e": b["react"], "from": me, "at": clock() }));
            keep_last(&mut r.reacts, 20);
        } else {
            let Some(mut s) = state(b, &r.state) else { return no(400, "Invalid video ID") };
            (s["by"], s["from"]) = (by.into(), me.into());
            r.state = s;
            let songs = if r.music { queue(b, me) } else { Value::Null };
            if !songs.is_null() { (r.queue, r.queue_at) = (songs, r.seq + 1); }
        }
        r.seq += 1;
        self.moved.notify_waiters();
        (200, json!({ "ok": true, "seq": r.seq }))
    }

    async fn changes(&self, q: &Asked) -> Said {
        let (code, me) = (code_in(asked(q, "code")), asked(q, "me"));
        let since: i64 = asked(q, "since").parse().unwrap_or(0);
        let until = tokio::time::Instant::now() + HOLD;
        loop {
            let news = self.moved.notified();
            tokio::pin!(news);
            news.as_mut().enable();
            let late = tokio::time::Instant::now() >= until;
            {
                let mut rooms = self.rooms();
                let Some(r) = rooms.get_mut(&code) else { return no(404, "That room is closed") };
                let Some(p) = r.people.iter_mut().find(|p| p.id == me) else { return no(404, "That room is closed") };
                p.seen = Instant::now();
                if late || r.seq > since { return (200, Value::Object(r.view(me, since))); }
            }
            let _ = timeout_at(until, news).await;
        }
    }

    // -------------------------------------------------------------- their addresses, after /api/p/yt/

    pub async fn get(&self, what: &str, q: &Asked) -> Option<Said> {
        Some(match what {
            "cast/devices" => self.devices(),
            "cast/state" => self.playing(q),
            "cast/wait" => self.commands(q).await,
            "party/wait" => self.changes(q).await,
            _ => return None,
        })
    }

    pub fn post(&self, what: &str, b: &Value) -> Option<Said> {
        Some(match what {
            "cast/send" => self.send(b),
            "cast/state" => self.plays(b),
            "party/create" => self.create(b),
            "party/join" => self.join(b),
            "party/update" => self.update(b),
            _ => return None,
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn q(all: &[(&str, &str)]) -> Asked { all.iter().map(|(k, v)| ((*k).to_owned(), (*v).to_owned())).collect() }

    #[tokio::test]
    async fn a_screen_is_sent_a_video() {
        let r = Rooms::default();
        assert_eq!(r.send(&json!({ "to": "screen-12", "cmd": { "type": "stop" } })).0, 404);
        let seq = r.commands(&q(&[("id", "screen-12"), ("name", "TV")])).await.1["seq"].to_string();
        assert_eq!(r.devices().1["devices"][0]["name"], "TV");
        assert_eq!(r.send(&json!({ "to": "screen-12", "cmd": { "type": "play", "id": "dQw4w9WgXcQ", "t": "7" }, "from": "phone" })).0, 200);
        let got = r.commands(&q(&[("id", "screen-12"), ("since", &seq)])).await.1;
        assert_eq!(got["cmds"], json!([{ "cmd": { "type": "play", "id": "dQw4w9WgXcQ", "t": 7 }, "from": "phone" }]));
    }

    #[test]
    fn commands_are_checked() {
        assert_eq!(command(&json!({ "type": "seek", "to": 1e9 })), Ok(json!({ "type": "seek", "to": 86400 })));
        assert_eq!(command(&json!({ "type": "seek", "d": -10 })), Ok(json!({ "type": "seek", "d": -10 })));
        assert!(command(&json!({ "type": "play", "id": "x" })).is_err() && command(&json!({ "type": "other" })).is_err() && command(&json!({ "type": "seek", "d": "a" })).is_err());
    }

    #[tokio::test]
    async fn two_in_a_room() {
        let r = Rooms::default();
        let a = r.create(&json!({ "v": "dQw4w9WgXcQ", "t": 5, "name": "<Kim>" })).1;
        let (code, first) = (str(&a["code"]).to_owned(), str(&a["me"]).to_owned());
        assert_eq!((code.len(), &a["members"]), (6, &json!(["Kim"])));
        let b = r.join(&json!({ "code": code.to_lowercase() })).1;
        assert_eq!((&b["members"], &b["lead"]), (&json!(["Kim", "Guest"]), &json!(false)));
        r.update(&json!({ "code": code, "me": first, "say": "hi\nyou" }));
        let seen = r.changes(&q(&[("code", &code), ("me", str(&b["me"])), ("since", "2")])).await.1;
        assert_eq!((&seen["chat"][0]["text"], &seen["state"]["t"]), (&json!("hi you"), &json!(5.0)));
        assert_eq!(r.update(&json!({ "code": code, "me": "someone" })).0, 404);
    }

    #[test]
    fn a_listening_room_has_songs() {
        let r = Rooms::default();
        let song = json!({ "id": "dQw4w9WgXcQ", "title": "A", "art": "javascript:x", "len": 200 });
        let a = r.create(&json!({ "v": "dQw4w9WgXcQ", "kind": "music", "queue": { "songs": [song, { "id": "bad" }], "rep": "all" } })).1;
        assert_eq!((a["queue"]["songs"].as_array().unwrap().len(), &a["queue"]["songs"][0]["art"], &a["queue"]["rep"]), (1, &json!(""), &json!("all")));
    }
}
