//! Songs that go on. conductor.rs decides what becomes of one that doesn't play; here that is done: the song asked for, given
//! to the player, tried again where it stopped, or passed over. The engine holds the song and the next two on this computer
//! (../../src/music/hold.rs), so a lost connection is heard only when it lasts longer than what is there.
//!
//! Whether it is *meant* to play is the player's to know (`wants`), also while there is nothing in it: Pause holds while a
//! song is waited for. The queue is written down as it goes, and is there again after a restart, paused.
use std::sync::{Arc, OnceLock};
use std::time::{Duration, Instant};

use serde_json::{json, Value};
use slint::ComponentHandle;

use crate::conductor::{Conductor, Do, Fail};
use crate::models::*;
use crate::player::State;
use crate::{bg, dur, engine, keep, tr, trs, Img, Music, Nav, Player, Ui};

/// How a song comes to play.
#[derive(Clone, Copy, Debug, PartialEq)]
pub(crate) enum How {
    /// a person chose it
    Chosen,
    /// the one before is over, or didn't play
    Next,
    /// it was there when the program ended, at this place (ms)
    Back(i64),
}

/// More songs are being looked for, as the queue is through.
#[derive(Default)]
struct Look { tries: u32, again: Option<Instant> }

#[derive(Default)]
pub struct Steady {
    pub c: Conductor,
    /// why it doesn't play, while it doesn't
    why: Option<Fail>,
    /// the song in the player has begun: its place counts
    moved: bool,
    /// it was meant to play when last looked at
    wanted: bool,
    /// what the engine was last told to hold
    told: String,
    looking: Option<Look>,
    /// the queue of the last time was looked for
    brought: bool,
    wrote: String,
    wrote_at: Option<Instant>,
}

/// The queue is written down this often, when it changed.
const WRITES: Duration = Duration::from_secs(5);
/// A song's first piece is waited for 30 s by the engine: a little longer here.
const ASKS: Duration = Duration::from_secs(45);
/// Less than this left to play (ms) is as good as nothing.
const DRY: i64 = 1_500;
/// So many songs before and after the one that plays are written down.
const BEFORE: usize = 100;
const AFTER: usize = 400;
/// So often more songs are looked for, then it ends there.
const LOOKS: u32 = 20;

/// ms of a clock that only goes forward
fn now() -> u64 {
    static T: OnceLock<Instant> = OnceLock::new();
    T.get_or_init(Instant::now).elapsed().as_millis() as u64
}

fn queue_file() -> std::path::PathBuf { crate::data_dir().join("queue.json") }

/// What comes after `at`: the next two, as far as there are any.
fn coming(n: usize, at: usize, repeat: i32) -> Vec<usize> {
    match repeat {
        2 => vec![],
        1 if n > 1 => (1..=2).map(|k| (at + k) % n).filter(|i| *i != at).collect(),
        _ => (at + 1..n).take(2).collect(),
    }
}

/// What the engine says of a song, as the player takes it.
fn stream_of(s: &Song, v: &Value, url: String) -> Stream {
    let mime = v["mime"].as_str().unwrap_or("").to_string();
    let codecs = mime.split_once("codecs=\"").and_then(|x| x.1.split_once('"')).map_or("", |x| x.0).to_string();
    Stream {
        id: s.id.clone(), title: s.title.clone(), author: s.artist.clone(), channel_id: s.artist_id.clone(),
        length_sec: v["lengthSec"].as_i64().filter(|l| *l > 0).unwrap_or(s.length_sec),
        audio: vec![Format { url, mime, codecs, bitrate: v["bitrate"].as_i64().unwrap_or(0), audio_default: true, ..Default::default() }],
        loudness_db: v["loudnessDb"].as_f64().map(|l| l as f32),
        ..Default::default()
    }
}

/// A queue as it was written down. None: it isn't one.
struct Kept { queue: Vec<Song>, at: usize, ms: i64, shuffle: bool, repeat: i32, radio: bool }

fn read(t: &str) -> Option<Kept> {
    let v: Value = serde_json::from_str(t).ok()?;
    let queue: Vec<Song> = v["queue"].as_array()?.iter().map(Song::from_meta).filter(|s| !s.id.is_empty()).collect();
    let at = (v["at"].as_u64()? as usize).min(queue.len().checked_sub(1)?);
    let (ms, len) = (v["ms"].as_i64().unwrap_or(0).max(0), queue[at].length_sec * 1000);
    // (it was as good as over: from its start)
    let ms = if len > 0 && ms + 5_000 > len { 0 } else { ms };
    Some(Kept { queue, at, ms, shuffle: v["shuffle"] == true, repeat: v["repeat"].as_i64().unwrap_or(0).clamp(0, 2) as i32, radio: v["radio"] == true })
}

impl Ui {
    /// The engine on this computer holds the songs: not with a server of the person's own, nor with their pictures, and not in
    /// incognito (nothing of that stays on the disk).
    fn own_songs(&self) -> bool {
        engine::place().origin == engine::here().origin && self.want(true).audio_only && !self.w.global::<Nav>().get_incognito()
    }

    fn song_quality(&self) -> String { match self.text("audioQuality") { q if q.is_empty() => "best".into(), q => q } }

    // ------------------------------------------------------------------ one song
    /// The queue's [i]th song plays now.
    pub(crate) fn song(&mut self, i: usize, how: How) {
        let Some(s) = self.music.queue.get(i).cloned() else { return };
        if self.shorts.active { self.leave_shorts(); }
        if self.music.playing_song { self.count_song(); } else { self.left_watch(); }
        self.player.stop();
        let at = match how {
            How::Chosen => { self.player.set_wants(true); 0 }
            How::Next => 0,
            How::Back(ms) => { self.player.set_wants(false); ms }
        };
        self.music.at = i;
        self.music.now = Some(s.clone());
        self.music.playing_song = true;
        self.music.lyrics.clear();
        self.music.lyric_at = -1;
        self.wgen += 1;
        let wg = self.wgen;
        let w = &mut self.watch;
        w.video = s.video();
        w.stream = None;
        (w.counted_start, w.ended_handled) = (false, false);
        (w.pending_ms, w.watched_ms, w.last_pos) = (0, 0, at);
        w.cues.clear();
        w.sponsor.clear();
        w.chapters.clear();

        self.steady.c.song(how == How::Chosen, at, now());
        (self.steady.why, self.steady.looking, self.steady.moved) = (None, None, false);
        self.steady.wanted = self.player.wants();
        if matches!(how, How::Back(_)) { self.steady.c.park(); } else { self.ask_song(how == How::Chosen); }

        let song = json!({ "id": s.id, "title": s.title, "artist": s.artist, "artistId": s.artist_id, "album": s.album, "albumId": s.album_id, "lengthSec": s.length_sec, "art": s.art });
        bg(move || engine::call_raw("lyrics", json!({ "song": song })).unwrap_or(Value::Null), move |u, r| if u.wgen == wg { u.got_lyrics(&r); });
        self.image(&crate::music::cover(&s), Img::NowCover);
        self.fill_now();
        self.song_bar();
        self.say_waiting();
        self.update_mini();
        if self.music.radio && i + 3 >= self.music.queue.len() { self.more_radio(); }
    }

    /// Asks for the sound. [anew]: also when it was found before that it can't be played.
    fn ask_song(&mut self, anew: bool) {
        let Some(s) = self.music.now.clone() else { return };
        let (turn, id) = (self.steady.c.turn(), s.id.clone());
        if self.own_songs() {
            let q = self.song_quality();
            let path = format!("/api/p/songs/ready?{}", engine::query(&[("id", &id), ("q", &q)]));
            bg(move || {
                let here = engine::here();
                if anew { let _ = engine::post_to(&here, "/api/p/songs/again", &json!({ "id": id }), Duration::from_secs(5)); }
                engine::get_from(&here, &path, ASKS)
            }, move |u, r| {
                if !u.steady.c.is_now(turn) { return; }
                match r {
                    Ok(v) if v["ok"] == true => {
                        let url = format!("{}/api/p/song/{}?{}", engine::here().origin, s.id, engine::query(&[("q", &q)]));
                        u.song_in(stream_of(&s, &v, url));
                    }
                    Ok(v) => u.song_failed(Fail::of(v["kind"].as_str().unwrap_or("")), v["error"].as_str().unwrap_or("")),
                    Err(e) => u.song_failed(Fail::Other, &e.text),
                }
            });
            return;
        }
        bg(move || engine::call::<Stream>("stream", json!({ "id": id })), move |u, r| {
            if !u.steady.c.is_now(turn) { return; }
            match r {
                Ok(st) => u.song_in(st),
                Err(e) => u.song_failed(match e.kind.as_str() { "NETWORK" => Fail::Offline, "UNAVAILABLE" => Fail::Gone, _ => Fail::Other }, &e.text),
            }
        });
    }

    /// Its sound is there: into the player, from where it goes on.
    fn song_in(&mut self, st: Stream) {
        let st = Arc::new(st);
        self.watch.stream = Some(st.clone());
        self.steady.why = None;
        self.steady.moved = false;
        let one = self.music.repeat == 2;
        self.play_stream(st, true, one);
        self.steady.c.in_player(now());
        self.say_waiting();
        self.update_mini();
    }

    /// It doesn't play, or plays no longer. [says]: why, for the person; "" when there is nothing to say.
    fn song_failed(&mut self, why: Fail, says: &str) {
        self.player.stop();
        let id = self.music.now.as_ref().map_or_else(String::new, |s| s.id.clone());
        let what = self.steady.c.failed(why, now());
        crate::bridge::note(&format!("song {id} at {} s: {why:?} {says}: {what:?}", self.steady.c.at() / 1000));
        self.steady.why = Some(why);
        match what {
            Do::Wait => {}
            Do::Skip => {
                if !says.is_empty() { self.toast(&format!("{}: {}", trs("Can't play this song"), trs(says))); }
                // (into another song: what is said then is about that one)
                self.go_on(How::Next);
            }
            Do::Stop => self.player.set_wants(false),
        }
        self.song_bar();
        self.say_waiting();
    }

    /// No song any more: a video, a Short, or nothing.
    pub(crate) fn leave_song(&mut self) {
        if !self.music.playing_song { return; }
        self.keep_queue();
        self.count_song();
        self.music.playing_song = false;
        self.player.stop();
        self.steady.c.leave();
        (self.steady.why, self.steady.looking) = (None, None);
        // nothing of the song counts for what comes next: neither its place nor its time
        let w = &mut self.watch;
        w.video = Video::default();
        w.stream = None;
        w.counted_start = false;
        (w.watched_ms, w.last_pos) = (0, 0);
        self.say_waiting();
        self.tell_ahead();
        self.fill_now();
    }

    /// The seconds heard and not counted yet.
    pub(crate) fn count_song(&mut self) {
        let ms = std::mem::take(&mut self.watch.pending_ms);
        if ms < 1000 || !self.music.playing_song { return; }
        if let Some(s) = &self.music.now { let _ = engine::call_raw("addWatch", json!({ "video": s.video(), "sec": ms / 1000, "music": true })); }
    }

    // ------------------------------------------------------------------ one after the other
    /// The song after this one; at the queue's end its first again, or a radio from its last.
    pub(crate) fn go_on(&mut self, how: How) {
        let at = self.music.at;
        if at + 1 < self.music.queue.len() { self.song(at + 1, how); return; }
        if self.music.repeat == 1 { self.song(0, how); return; }
        if how == How::Chosen { self.player.set_wants(true); }
        self.music.radio = true;
        self.steady.looking = Some(Look::default());
        self.look();
    }

    fn look(&mut self) {
        let Some(last) = self.music.queue.last().map(|s| s.id.clone()) else { return };
        let turn = self.steady.c.turn();
        if let Some(l) = &mut self.steady.looking { l.again = None; }
        bg(move || engine::call::<Vec<Song>>("musicRadio", json!({ "id": last })), move |u, r| {
            if u.steady.c.turn() != turn || u.steady.looking.is_none() { return; }
            match r {
                Ok(songs) => {
                    u.add_songs(songs);
                    u.steady.looking = None;
                    let next = u.music.at + 1;
                    if next < u.music.queue.len() { u.song(next, How::Next); return; }
                    u.nothing_more();
                }
                Err(e) => {
                    let over = match &mut u.steady.looking {
                        Some(l) => {
                            l.tries += 1;
                            l.again = Some(Instant::now() + Duration::from_secs((5u64 << l.tries.min(4)).min(60)));
                            l.tries >= LOOKS
                        }
                        None => true,
                    };
                    crate::bridge::note(&format!("no songs to go on with: {}", e.text));
                    if over { u.steady.looking = None; u.nothing_more(); }
                }
            }
            u.say_waiting();
        });
    }

    /// The queue is through. (A song that only ended stays in the player, and Play begins it again.)
    fn nothing_more(&mut self) {
        if !self.steady.c.loaded() { self.player.set_wants(false); }
        self.song_bar();
        self.say_waiting();
    }

    /// At the queue's end, those that aren't in it.
    pub(crate) fn add_songs(&mut self, songs: Vec<Song>) {
        for s in songs { if !s.id.is_empty() && !self.music.queue.iter().any(|q| q.id == s.id) { self.music.queue.push(s); } }
        self.fill_music_queue();
    }

    /// The player says it is over.
    pub fn music_ended(&mut self) {
        let st = self.player.state();
        if Conductor::cut_short(st.pos_ms, st.len_ms) {
            self.steady.c.seek(st.pos_ms);
            self.song_failed(Fail::Other, "");
            return;
        }
        self.music_next(false);
    }

    // ------------------------------------------------------------------ while it plays
    /// The player's state, when what it has is a song. (An error isn't shown: it is dealt with.)
    pub(crate) fn song_state(&mut self, st: &State) {
        let p_win = self.w.clone_strong(); let p = p_win.global::<Player>();
        p.set_playing(st.playing);
        p.set_buffering(st.buffering && !st.ended);
        p.set_ended(st.ended);
        p.set_error("".into());
        p.set_sound_note(st.sound_issue.clone().unwrap_or_default().into());
    }

    /// Five times a second.
    pub(crate) fn song_tick(&mut self) {
        if !self.music.playing_song { return; }
        let wants = self.player.wants();
        let wanted = std::mem::replace(&mut self.steady.wanted, wants);
        let pressed = wants && !wanted;
        if self.steady.looking.as_ref().and_then(|l| l.again).is_some_and(|t| Instant::now() >= t) { self.look(); }
        if self.steady.c.loaded() {
            let st = self.player.state();
            if !st.buffering { self.steady.moved = true; }
            // (until it has begun, the player doesn't know its place yet)
            let pos = if self.steady.moved { st.pos_ms } else { self.steady.c.at() };
            let stuck = self.steady.c.watch(pos, wants && !st.ended, now());
            // after an error, what was loaded is played to its end first
            let dry = st.error.is_some() && (!st.playing || st.buffered_ms - st.pos_ms < DRY);
            if stuck || dry { self.song_failed(Fail::Other, st.error.as_deref().unwrap_or("")); }
        } else {
            // Play pressed: what waits is tried at once, and what was left is begun
            if pressed && self.steady.c.waiting() || wants && self.steady.c.stopped() && self.steady.looking.is_none() { self.steady.c.again(); }
            if self.steady.c.due(now()) { self.ask_song(false); self.say_waiting(); }
            self.song_bar();
        }
        self.tell_ahead();
        if self.steady.wrote_at.map_or(true, |t| t.elapsed() >= WRITES) { self.keep_queue(); }
    }

    /// Where the song is, and its length (ms), also while it isn't in the player; of a video what the player says.
    pub(crate) fn whereabouts(&self) -> (i64, i64) {
        if self.music.playing_song && !self.steady.c.loaded() {
            return (self.steady.c.at(), self.music.now.as_ref().map_or(0, |s| s.length_sec * 1000));
        }
        let st = self.player.state();
        (st.pos_ms, st.len_ms)
    }

    /// To another place, in the player or not.
    pub(crate) fn seek_to(&mut self, ms: i64) {
        if self.music.playing_song && !self.steady.c.loaded() {
            self.steady.c.seek(ms);
            self.song_bar();
        } else {
            self.player.seek(ms);
        }
    }

    /// The bar, while the song isn't in the player (which fills it otherwise).
    fn song_bar(&mut self) {
        if !self.music.playing_song || self.steady.c.loaded() { return; }
        let (at, len) = self.whereabouts();
        let on = self.player.wants() && !self.steady.c.stopped();
        let p_win = self.w.clone_strong(); let p = p_win.global::<Player>();
        p.set_at(if len > 0 { (at as f32 / len as f32).clamp(0.0, 1.0) } else { 0.0 });
        p.set_buffered(0.0);
        p.set_time(format!("{} / {}", dur(at / 1000), dur(len / 1000)).into());
        p.set_playing(on);
        p.set_buffering(on);
        p.set_ended(false);
        p.set_error("".into());
        p.set_can_next(true);
    }

    /// Why it doesn't play yet, under the song's name.
    fn say_waiting(&mut self) {
        let s = &self.steady;
        let says = if !self.music.playing_song { "" }
            else if s.looking.as_ref().is_some_and(|l| l.tries > 0) { "Couldn't get more songs yet. Trying again" }
            else if s.c.gave_up() { "Several songs in a row didn't play. Press Play to try again" }
            else if s.c.loaded() { "" }
            else {
                match s.why {
                    Some(Fail::Offline) => "No connection. The song goes on when it is back",
                    Some(Fail::Later) => "YouTube refuses for now. The song goes on by itself",
                    Some(_) if s.c.stopped() => "Can't play this song",
                    _ => "",
                }
            };
        let m_win = self.w.clone_strong(); let m = m_win.global::<Music>();
        let says = if says.is_empty() { "".into() } else { tr(says) };
        if m.get_waiting() != says { m.set_waiting(says); }
    }

    // ------------------------------------------------------------------ held ahead, and written down
    /// The engine hears which songs to hold, when that changed.
    fn tell_ahead(&mut self) {
        let mut b = json!({ "now": "", "next": [], "q": "" });
        if self.music.playing_song && !self.steady.c.stopped() && self.own_songs() {
            let m = &self.music;
            let next: Vec<&str> = coming(m.queue.len(), m.at, m.repeat).into_iter().filter_map(|i| m.queue.get(i)).map(|s| s.id.as_str()).collect();
            b = json!({ "now": m.now.as_ref().map_or("", |s| s.id.as_str()), "next": next, "q": self.song_quality() });
        } else if self.steady.told.is_empty() { return; }
        let t = b.to_string();
        if t == self.steady.told { return; }
        self.steady.told = t;
        engine::later(move || { let _ = engine::post_to(&engine::here(), "/api/p/songs/ahead", &b, Duration::from_secs(10)); });
    }

    /// The queue as it is now, for after a restart. (Not with the history off or in incognito.)
    pub(crate) fn keep_queue(&mut self) {
        self.steady.wrote_at = Some(Instant::now());
        if !self.music.playing_song || keep::quiet() { return; }
        let m = &self.music;
        let from = m.at.saturating_sub(BEFORE);
        let queue: Vec<Value> = m.queue.iter().skip(from).take(BEFORE + AFTER).map(Song::meta).collect();
        let t = json!({ "queue": queue, "at": m.at - from, "ms": self.whereabouts().0, "shuffle": m.shuffle, "repeat": m.repeat, "radio": m.radio }).to_string();
        if t == self.steady.wrote { return; }
        self.steady.wrote = t.clone();
        engine::later(move || if let Err(e) = keep::write(&queue_file(), t.as_bytes()) { crate::bridge::note(&format!("the queue wasn't written down: {e}")); });
    }

    /// The person closed the song: it doesn't come back by itself.
    pub(crate) fn forget_queue(&mut self) {
        self.steady.wrote.clear();
        engine::later(|| { let _ = std::fs::remove_file(queue_file()); });
    }

    /// The queue of the last time, paused where it was: once, when music mode is first opened and nothing else is on.
    pub(crate) fn bring_queue(&mut self) {
        if std::mem::replace(&mut self.steady.brought, true) { return; }
        if self.music.playing_song || self.player.stream().is_some() || keep::quiet() { return; }
        let Ok(t) = std::fs::read_to_string(queue_file()) else { return };
        let Some(k) = read(&t) else {
            crate::bridge::note("the queue of the last time can't be read, and was put aside");
            let _ = std::fs::rename(queue_file(), queue_file().with_extension("bad"));
            return;
        };
        let m = &mut self.music;
        (m.queue, m.shuffle, m.repeat, m.radio) = (k.queue, k.shuffle, k.repeat, k.radio);
        self.song(k.at, How::Back(k.ms));
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn what_comes_next() {
        assert_eq!(coming(5, 1, 0), [2, 3]);
        assert_eq!(coming(5, 3, 0), [4]);
        assert!(coming(5, 4, 0).is_empty());
        assert_eq!(coming(5, 4, 1), [0, 1]);
        assert_eq!(coming(2, 0, 1), [1]);
        assert!(coming(1, 0, 1).is_empty() && coming(5, 0, 2).is_empty() && coming(0, 0, 0).is_empty());
    }

    #[test]
    fn a_queue_comes_back() {
        let song = |id: &str| Song { id: id.into(), title: format!("t{id}"), length_sec: 200, ..Default::default() };
        let t = |at: u64, ms: i64| json!({ "queue": [song("a").meta(), song("b").meta()], "at": at, "ms": ms, "shuffle": true, "repeat": 1, "radio": false }).to_string();
        let k = read(&t(1, 61_000)).unwrap();
        assert_eq!((k.queue.len(), k.queue[1].title.as_str(), k.at, k.ms, k.shuffle, k.repeat, k.radio), (2, "tb", 1, 61_000, true, 1, false));
        // one that isn't there, and one that was over
        assert_eq!(read(&t(9, 0)).unwrap().at, 1);
        assert_eq!(read(&t(0, 199_000)).unwrap().ms, 0);
        for bad in ["", "{", "[]", "{\"queue\":[],\"at\":0}", "{\"queue\":[{}],\"at\":0}"] { assert!(read(bad).is_none(), "{bad}"); }
    }

    #[test]
    fn the_engines_word_for_the_player() {
        let s = Song { id: "abc".into(), title: "T".into(), length_sec: 100, ..Default::default() };
        let st = stream_of(&s, &json!({ "mime": "audio/webm; codecs=\"opus\"", "lengthSec": 0, "loudnessDb": 3.5, "bitrate": 140_000 }), "http://x/api".into());
        assert_eq!((st.length_sec, st.audio[0].codecs.as_str(), st.loudness_db), (100, "opus", Some(3.5)));
        for q in ["", "low", "m4a", "opus"] {
            let w = Want { audio_only: true, audio_quality: q.into(), ..Default::default() };
            assert_eq!(choose(&st, &w).unwrap().video, "http://x/api");
        }
    }
}
