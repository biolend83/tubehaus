//! Songs that go on. conductor.rs decides what becomes of one that doesn't play; here that is done: the song asked for, given
//! to the player, tried again where it stopped, or passed over. The engine holds the song and the next two on this computer
//! (../../src/music/hold.rs), so a lost connection is heard only when it lasts longer than what is there.
//!
//! There are two players: while one plays, the other has the next song ready, paused at its start. So one song follows the
//! other without a gap, or runs over into it (Crossfade). Videos have a player of their own, and only one of the two is
//! heard: what was begun last; the other one pauses where it is.
//!
//! Whether a song is *meant* to play is its player's to know (`wants`), also while there is nothing in it: Pause holds while a
//! song is waited for. The queue is written down as it goes, and is there again after a restart, paused.
use std::collections::{HashMap, HashSet};
use std::sync::{Arc, OnceLock};
use std::time::{Duration, Instant};

use serde_json::{json, Value};
use slint::ComponentHandle;

use crate::conductor::{Conductor, Do, Fail};
use crate::models::*;
use crate::player::{Open, Player, State};
use crate::{bg, dur, engine, keep, tr, trs, with, Deck, Img, Ui};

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

/// When the music stops by itself.
#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub(crate) enum Sleep {
    #[default]
    Off,
    At(Instant),
    /// with the song that plays
    Song,
}

/// The song after this one, in the player that rests.
struct Spare { id: String, stream: Option<Arc<Stream>> }

/// The song before is still heard: it fades, or (`flat`) only its last moment rings out.
struct Fade { began: Instant, ms: f64, flat: bool }

/// What was heard of a song and isn't counted yet.
#[derive(Default)]
struct Count { started: bool, pending_ms: i64, last: i64, heard_ms: i64, played: bool }

/// More songs are being looked for, as the queue is through.
#[derive(Default)]
struct Look { tries: u32, again: Option<Instant> }

pub struct Steady {
    pub c: Conductor,
    players: [Player; 2],
    /// which of them has the song
    on: usize,
    /// the sound in it
    stream: Option<Arc<Stream>>,
    spare: Option<Spare>,
    fade: Option<Fade>,
    /// the moment to hand over is near, and a timer set for it
    handing: bool,
    /// its end was dealt with
    ended: bool,
    count: Count,
    /// a song was begun last, and not a video
    pub front: bool,
    /// whether a video, and a song, were to be heard when last looked at
    heard: (bool, bool),
    pub volume: f64,
    pub muted: bool,
    pub(crate) sleep: Sleep,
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
    /// songs that were asked whether they are recordings (true: answered)
    looked: HashMap<String, bool>,
    /// songs whose album was asked for
    named: HashSet<String>,
}

impl Steady {
    pub fn new() -> Self {
        let one = |n: usize| Player::sound(move |st| { let _ = slint::invoke_from_event_loop(move || with(move |u| u.deck_state(n, &st))); });
        let kept = keep::part("musicwin");
        Steady {
            c: Conductor::default(), players: [one(0), one(1)], on: 0, stream: None, spare: None, fade: None, handing: false, ended: false, count: Count::default(),
            front: false, heard: (false, false),
            // (until it is set here, as loud as the videos)
            volume: kept["volume"].as_f64().or_else(|| keep::setting("volume").as_f64()).unwrap_or(1.0).clamp(0.0, 1.0), muted: false, sleep: Sleep::Off,
            why: None, moved: false, wanted: false, told: String::new(), looking: None, brought: false, wrote: String::new(), wrote_at: None, looked: HashMap::new(), named: HashSet::new(),
        }
    }
    pub fn stop(&self) { for p in &self.players { p.stop(); } }
    /// both players
    pub fn each(&self, f: impl Fn(&Player)) { for p in &self.players { f(p); } }
    fn other(&self) -> &Player { &self.players[1 - self.on] }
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
/// The next song is made ready so long before this one is over (ms), besides the time they run into each other.
const AHEAD: i64 = 20_000;
/// From here on (ms) the moment of the change is waited for exactly, not looked for ten times a second.
const CLOSE: i64 = 260;
/// The song before is stopped so long after the next one began (ms).
const TAIL: f64 = 400.0;

/// ms of a clock that only goes forward
fn now() -> u64 {
    static T: OnceLock<Instant> = OnceLock::new();
    T.get_or_init(Instant::now).elapsed().as_millis() as u64
}

fn queue_file() -> std::path::PathBuf { crate::data_dir().join("queue.json") }

/// How loud the two are, `t` (0..1) of the way from one into the other: together always as loud as one.
fn across(t: f64) -> (f64, f64) { let a = t.clamp(0.0, 1.0) * std::f64::consts::FRAC_PI_2; (a.cos(), a.sin()) }

/// How long a song runs over into the next (ms): as set, but of a short song no more than a quarter; and the songs of an
/// album one after the other as they are on it.
fn overlap(secs: f64, len_ms: i64, a: &Song, b: &Song) -> i64 {
    if secs <= 0.0 || !a.album_id.is_empty() && a.album_id == b.album_id { return 0; }
    ((secs.min(12.0) * 1000.0) as i64).min(len_ms / 4).min(if b.length_sec > 0 { b.length_sec * 250 } else { i64::MAX })
}

/// A song's sound, as a player takes it: from the engine on this computer, which holds it (`q`: in this quality), or as any
/// video's. `anew`: also when it was found before that it can't be played. (On a thread: it waits.)
fn sound_of(s: &Song, q: Option<&str>, anew: bool) -> Result<Stream, (Fail, String)> {
    let Some(q) = q else {
        return engine::call::<Stream>("stream", json!({ "id": s.id })).map_err(|e| (match e.kind.as_str() { "NETWORK" => Fail::Offline, "UNAVAILABLE" => Fail::Gone, _ => Fail::Other }, e.text));
    };
    let here = engine::here();
    if anew { let _ = engine::post_to(&here, "/api/p/songs/again", &json!({ "id": s.id }), Duration::from_secs(5)); }
    let v = engine::get_from(&here, &format!("/api/p/songs/ready?{}", engine::query(&[("id", &s.id), ("q", q)])), ASKS).map_err(|e| (Fail::Other, e.text))?;
    if v["ok"] != true { return Err((Fail::of(v["kind"].as_str().unwrap_or("")), v["error"].as_str().unwrap_or("").to_owned())); }
    let url = format!("{}/api/p/song/{}?{}", here.origin, s.id, engine::query(&[("q", q)]));
    Ok(stream_of(s, &v, url))
}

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
    /// The player that has the song.
    pub(crate) fn deck(&self) -> &Player { &self.steady.players[self.steady.on] }

    /// The engine on this computer holds the songs: not with a server of the person's own, and not in incognito (nothing of
    /// that stays on the disk).
    fn own_songs(&self) -> bool { engine::place().origin == engine::here().origin && !self.w.global::<crate::Nav>().get_incognito() }

    fn song_quality(&self) -> String { match self.text("audioQuality") { q if q.is_empty() => "best".into(), q => q } }

    fn level(&self) -> f64 { if self.steady.muted { 0.0 } else { self.steady.volume } }

    /// [st] into a player: from `at` on, begun or only made ready.
    fn into_player(&self, p: &Player, st: &Arc<Stream>, at: i64, begin: bool) {
        let want = Want { cap: 1080, audio_only: true, audio_quality: self.text("audioQuality"), ..Default::default() };
        p.load(st.clone(), Open { want, start_ms: at, speed: 1.0, volume: 1.0, autoplay: begin, looping: self.music.repeat == 2 });
        p.set_sound(&crate::tone::sound_for(&self.settings, st.loudness_db, true));
        p.set_muted(false);
        p.set_gain(self.level());
    }

    // ------------------------------------------------------------------ one song
    /// The queue's [i]th song plays now.
    pub(crate) fn song(&mut self, i: usize, how: How) { self.song_over(i, how, 0); }

    /// The same, running over out of the song before (ms).
    fn song_over(&mut self, i: usize, how: How, over: i64) {
        let Some(mut s) = self.music.queue.get(i).cloned() else { return };
        if let Some(r) = self.music.instead.get(&s.id).cloned() { self.music.queue[i] = r.clone(); s = r; }
        self.count_song();
        self.end_blend();
        let was = self.deck().wants();
        let wants = match how { How::Chosen => true, How::Next => was, How::Back(_) => false };
        let at = if let How::Back(ms) = how { ms } else { 0 };
        // it may be in the other player already
        let ready = self.steady.spare.take().filter(|p| p.id == s.id).and_then(|p| p.stream);
        if ready.is_some() {
            let near = how == How::Next && self.deck().state().playing;
            self.steady.on = 1 - self.steady.on;
            self.deck().set_loop(self.music.repeat == 2);
            if near && wants {
                self.deck().set_gain(if over > 0 { 0.0 } else { self.level() });
                self.steady.fade = Some(Fade { began: Instant::now(), ms: if over > 0 { over as f64 } else { TAIL }, flat: over <= 0 });
            } else {
                self.steady.other().stop();
                self.deck().set_gain(self.level());
            }
            if wants { self.deck().play(); } else { self.deck().set_wants(false); }
        } else {
            self.steady.stop();
            self.deck().set_wants(wants);
        }
        if wants {
            // only one of them is heard
            if self.player.stream().is_some() { self.player.pause(); }
            self.steady.front = true;
            self.steady.heard = (false, true);
        }

        let m = &mut self.music;
        m.at = i;
        m.now = Some(s.clone());
        m.playing_song = true;
        m.turn += 1;
        m.lyrics.clear();
        m.lyric_at = -1;
        m.lyrics_due = true;
        let turn = m.turn;
        let st = &mut self.steady;
        st.count = Count { last: at, ..Count::default() };
        (st.ended, st.handing) = (false, false);
        st.c.song(how == How::Chosen, at, now());
        (st.why, st.looking, st.moved, st.wanted) = (None, None, false, wants);
        st.stream = ready;
        if st.stream.is_some() { st.c.in_player(now()); }
        else if matches!(how, How::Back(_)) { st.c.park(); }
        else { self.ask_song(how == How::Chosen); }

        self.about_song(&s, turn);
        self.song_bar();
        self.say_waiting();
        if self.music.radio && i + 3 >= self.music.queue.len() { self.more_radio(); }
    }

    /// Its lyrics, its cover and its name.
    fn about_song(&mut self, s: &Song, turn: u64) {
        let (id, song) = (s.id.clone(), json!({ "id": s.id, "title": s.title, "artist": s.artist, "artistId": s.artist_id, "album": s.album, "albumId": s.album_id, "lengthSec": s.length_sec, "art": s.art }));
        bg(move || engine::call_raw("lyrics", json!({ "song": song })).unwrap_or(Value::Null), move |u, r| {
            if u.music.turn == turn && u.music.now.as_ref().is_some_and(|n| n.id == id) { u.got_lyrics(&r); }
        });
        self.image(&crate::music::cover(s), Img::NowCover(s.id.clone()));
        self.fill_now();
        self.name_song(s);
    }

    /// A song that came without its album gets that, its proper name and the album's cover.
    fn name_song(&mut self, s: &Song) {
        if !s.album_id.is_empty() || self.kept_here(&s.id) == 2 || !self.steady.named.insert(s.id.clone()) { return; }
        let id = s.id.clone();
        bg(move || crate::bridge::about_recording(&id), |u, r| {
            let Some(r) = r else { return };
            let m = &mut u.music;
            for s in m.queue.iter_mut().chain(&mut m.before) { if s.id == r.id { *s = r.clone(); } }
            m.instead.insert(r.id.clone(), r.clone());
            let plays = m.now.as_ref().is_some_and(|n| n.id == r.id);
            if plays {
                m.now = Some(r.clone());
                u.fill_now();
                u.image(&crate::music::cover(&r), Img::NowCover(r.id.clone()));
            }
            u.fill_queue_anew();
        });
    }

    /// Whether it isn't known yet that this is a recording (one saved here is played as it is).
    fn to_look_at(&self, s: &Song) -> bool { self.steady.looked.get(&s.id) != Some(&true) && self.kept_here(&s.id) != 2 }

    /// It was looked at: a music video gives way to the recording it is of, wherever it comes in the queue.
    fn looked_at(&mut self, id: &str, r: Option<Song>) {
        self.steady.looked.insert(id.to_owned(), true);
        let Some(r) = r.filter(|r| r.id != id) else { return };
        self.steady.looked.insert(r.id.clone(), true);
        let m = &mut self.music;
        // (what plays already plays on)
        let plays = m.now.as_ref().is_some_and(|n| n.id == id) && self.steady.stream.is_some();
        let at = m.at;
        for (i, s) in m.queue.iter_mut().enumerate() { if s.id == id && !(plays && i == at) { *s = r.clone(); } }
        for s in &mut m.before { if s.id == id { *s = r.clone(); } }
        m.instead.insert(id.to_owned(), r.clone());
        if !plays && m.now.as_ref().is_some_and(|n| n.id == id) {
            m.now = Some(r.clone());
            let turn = m.turn;
            self.about_song(&r, turn);
        } else { self.fill_queue_songs(); }
    }

    /// The songs that come next are looked at while there is time.
    fn look_ahead(&mut self) {
        if self.steady.stream.is_none() { return; }
        let m = &self.music;
        // (one that was looked at, and is the recording: what it is called)
        let known: Vec<Song> = coming(m.queue.len(), m.at, m.repeat).into_iter().filter_map(|i| m.queue.get(i)).filter(|s| s.album_id.is_empty() && self.steady.looked.get(&s.id) == Some(&true) && !self.steady.named.contains(&s.id)).cloned().collect();
        for s in known { self.name_song(&s); }
        let m = &self.music;
        let next: Vec<Song> = coming(m.queue.len(), m.at, m.repeat).into_iter().filter_map(|i| m.queue.get(i)).filter(|s| !self.steady.looked.contains_key(&s.id) && self.kept_here(&s.id) != 2).cloned().collect();
        for s in next {
            self.steady.looked.insert(s.id.clone(), false);
            bg(move || (crate::bridge::recording_of(&s), s.id), |u, (r, id)| u.looked_at(&id, r));
        }
    }

    /// Asks for the sound. [anew]: also when it was found before that it can't be played.
    fn ask_song(&mut self, anew: bool) {
        let Some(s) = self.music.now.clone() else { return };
        let turn = self.steady.c.turn();
        let q = self.own_songs().then(|| self.song_quality());
        let (look, id) = (self.to_look_at(&s), s.id.clone());
        bg(move || {
            if !look { return (sound_of(&s, q.as_deref(), anew), None); }
            // both at once: most are recordings, and then nothing was waited for
            let sound = std::thread::spawn({ let (s, q) = (s.clone(), q.clone()); move || sound_of(&s, q.as_deref(), anew) });
            match crate::bridge::recording_of(&s) {
                Some(r) => (sound_of(&r, q.as_deref(), anew), Some(r)),
                None => (sound.join().unwrap_or_else(|_| Err((Fail::Other, String::new()))), None),
            }
        }, move |u, (r, other)| {
            if !u.steady.c.is_now(turn) { return; }
            if look { u.looked_at(&id, other); }
            match r { Ok(st) => u.song_in(st), Err((why, says)) => u.song_failed(why, &says) }
        });
    }

    /// Its sound is there: into the player, from where it goes on.
    fn song_in(&mut self, st: Stream) {
        let st = Arc::new(st);
        self.steady.stream = Some(st.clone());
        self.steady.why = None;
        self.steady.moved = false;
        self.steady.ended = false;
        // (one paused while it was waited for stays so)
        let p = self.deck();
        self.into_player(p, &st, self.steady.c.at(), p.wants());
        self.steady.c.in_player(now());
        self.say_waiting();
    }

    /// It doesn't play, or plays no longer. [says]: why, for the person; "" when there is nothing to say.
    fn song_failed(&mut self, why: Fail, says: &str) {
        self.deck().stop();
        self.steady.stream = None;
        let id = self.music.now.as_ref().map_or_else(String::new, |s| s.id.clone());
        let what = self.steady.c.failed(why, now());
        crate::bridge::note(&format!("song {id} at {} s: {why:?} {says}: {what:?}", self.steady.c.at() / 1000));
        self.steady.why = Some(why);
        match what {
            Do::Wait => {}
            Do::Skip => {
                if !says.is_empty() { self.say(&format!("{}: {}", trs("Can't play this song"), trs(says))); }
                // (into another song: what is said then is about that one)
                self.go_on(How::Next);
            }
            Do::Stop => self.deck().set_wants(false),
        }
        self.song_bar();
        self.say_waiting();
    }

    /// A video begins: the song waits where it is.
    pub(crate) fn pause_song(&mut self) {
        if !self.music.playing_song { return; }
        self.end_blend();
        self.deck().pause();
        self.steady.wanted = false;
    }

    /// No song any more.
    pub(crate) fn leave_song(&mut self) {
        if !self.music.playing_song { return; }
        self.keep_queue();
        self.count_song();
        self.music.playing_song = false;
        self.end_blend();
        self.steady.stop();
        self.steady.c.leave();
        let st = &mut self.steady;
        (st.why, st.looking, st.spare, st.stream, st.sleep, st.front) = (None, None, None, None, Sleep::Off, false);
        self.say_waiting();
        self.tell_ahead();
        // (Now playing has nothing to show)
        if matches!(self.music.stack.last(), Some((crate::music::Page::Now, _))) { self.music_back(); }
        self.fill_now();
    }

    /// The person is done with it: it doesn't come back by itself either.
    pub(crate) fn music_stop(&mut self) {
        self.leave_song();
        self.music.queue.clear();
        self.music.at = 0;
        self.music.now = None;
        self.fill_now();
        self.steady.wrote.clear();
        engine::later(|| { let _ = std::fs::remove_file(queue_file()); });
    }

    // ------------------------------------------------------------------ one after the other
    /// The song after this one; at the queue's end its first again, or a radio from its last.
    pub(crate) fn go_on(&mut self, how: How) {
        let at = self.music.at;
        if at + 1 < self.music.queue.len() { self.song(at + 1, how); return; }
        if self.music.repeat == 1 { self.song(0, how); return; }
        if how == How::Chosen { self.deck().set_wants(true); }
        self.music.radio = true;
        self.steady.looking = Some(Look::default());
        self.look();
    }

    pub(crate) fn music_next(&mut self) { if !self.music.queue.is_empty() { self.go_on(How::Chosen); } }

    /// Back to its start; in its first seconds, the song before.
    pub(crate) fn music_prev(&mut self) {
        if !self.music.playing_song { return; }
        if self.song_place().0 > 3000 || self.music.at == 0 { self.seek_song(0); return; }
        self.song(self.music.at - 1, How::Chosen);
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
        if !self.steady.c.loaded() { self.deck().set_wants(false); }
        self.song_bar();
        self.say_waiting();
    }

    /// The player says it is over.
    fn music_ended(&mut self) {
        let st = self.deck().state();
        if Conductor::cut_short(st.pos_ms, st.len_ms) {
            self.steady.c.seek(st.pos_ms);
            self.song_failed(Fail::Other, "");
            return;
        }
        // (the next one is there, and waits for the morning)
        if self.steady.sleep == Sleep::Song { self.steady.sleep = Sleep::Off; self.fill_sleep(); self.deck().set_wants(false); }
        if self.music.repeat == 2 { let p = self.deck(); if p.wants() { p.seek(0); p.play(); } return; }
        self.go_on(How::Next);
    }

    /// The queue's next song, as far as it is known.
    fn after(&self) -> Option<usize> {
        let m = &self.music;
        coming(m.queue.len(), m.at, m.repeat).first().copied()
    }

    /// The next song into the player that rests.
    fn get_ready(&mut self, s: &Song) {
        if self.steady.spare.as_ref().is_some_and(|p| p.id == s.id) { return; }
        self.steady.other().stop();
        self.steady.spare = Some(Spare { id: s.id.clone(), stream: None });
        let (s, q) = (s.clone(), self.own_songs().then(|| self.song_quality()));
        bg(move || (sound_of(&s, q.as_deref(), false), s.id), |u, (r, id)| {
            // (if it can't be had now it is asked for again in its turn: nothing is said before)
            let Ok(st) = r else { return };
            if u.steady.fade.is_some() || !u.steady.spare.as_ref().is_some_and(|p| p.id == id && p.stream.is_none()) { return; }
            let st = Arc::new(st);
            u.into_player(u.steady.other(), &st, 0, false);
            if let Some(p) = &mut u.steady.spare { p.stream = Some(st); }
        });
    }

    /// The end of the song comes near: the next one is made ready, and begun at the right moment.
    fn near_the_end(&mut self, pos: i64, len: i64) {
        let next = self.after().and_then(|i| self.music.queue.get(i).cloned().map(|s| (i, s)));
        // the queue was changed meanwhile: that one isn't the next any more
        if self.steady.spare.as_ref().is_some_and(|p| next.as_ref().is_none_or(|n| n.1.id != p.id)) {
            self.steady.spare = None;
            self.steady.other().stop();
        }
        let (Some((i, s)), Some(had)) = (next, self.music.now.clone()) else { return };
        if len <= 0 || self.steady.fade.is_some() || !self.deck().wants() { return; }
        let over = overlap(self.num("crossfade", 0.0), len, &had, &s);
        let left = len - pos;
        if left < over + AHEAD { self.get_ready(&s); }
        // (with the sleep timer on it, the song plays to its end)
        if self.steady.sleep == Sleep::Song || self.steady.spare.as_ref().is_none_or(|p| p.stream.is_none()) { return; }
        if over > 0 {
            if left <= over && left > 300 { self.song_over(i, How::Next, left); }
        } else if left <= CLOSE && !self.steady.handing {
            self.steady.handing = true;
            let turn = self.music.turn;
            let wait = (len - self.deck().now_ms()).clamp(0, CLOSE) as u64;
            slint::Timer::single_shot(Duration::from_millis(wait), move || with(move |u| u.hand_over(turn)));
        }
    }

    fn hand_over(&mut self, turn: u64) {
        if self.music.turn != turn { return; }
        self.steady.handing = false;
        let st = self.deck().state();
        // (paused, or moved back, in this last moment)
        if !self.deck().wants() || st.len_ms - self.deck().now_ms() > CLOSE { return; }
        if let Some(i) = self.after() { self.song_over(i, How::Next, 0); }
    }

    /// The song before is heard no longer.
    fn end_blend(&mut self) {
        if self.steady.fade.take().is_none() { return; }
        self.steady.other().stop();
        self.deck().set_gain(self.level());
    }

    fn fade_step(&mut self) {
        let Some(f) = &self.steady.fade else { return };
        let t = f.began.elapsed().as_secs_f64() * 1000.0 / f.ms;
        if t >= 1.0 || !self.deck().wants() { self.end_blend(); return; }
        if f.flat { return; }
        let (out, in_) = across(t);
        self.steady.other().set_gain(out * self.level());
        self.deck().set_gain(in_ * self.level());
    }

    /// A video and a song: what was begun last is heard, the other one pauses.
    fn one_at_a_time(&mut self) {
        let vs = self.player.state();
        let video = self.player.stream().is_some() && self.player.wants() && !vs.ended && vs.error.is_none();
        let song = self.music.playing_song && self.deck().wants() && !self.steady.c.stopped();
        let (video_was, song_was) = self.steady.heard;
        self.steady.heard = (video, song);
        if video && song {
            let song_wins = if song_was != video_was { video_was } else { self.steady.front };
            if song_wins { self.player.pause(); self.steady.heard.0 = false; } else { self.pause_song(); self.steady.heard.1 = false; }
        }
        match self.steady.heard { (true, _) => self.steady.front = false, (_, true) => self.steady.front = true, _ => {} }
    }

    // ------------------------------------------------------------------ what a person does with it
    pub(crate) fn song_toggle(&mut self) {
        if !self.music.playing_song { return; }
        self.deck().toggle();
        self.steady.front = true;
        self.song_bar();
    }

    pub(crate) fn song_play(&mut self, on: bool) {
        if !self.music.playing_song { return; }
        if on { self.deck().play(); self.steady.front = true; } else { self.deck().pause(); }
        self.song_bar();
    }

    /// To another place, in the player or not.
    pub(crate) fn seek_song(&mut self, ms: i64) {
        if !self.music.playing_song { return; }
        self.end_blend();
        (self.steady.handing, self.steady.ended) = (false, false);
        if self.steady.c.loaded() { self.deck().seek(ms); } else { self.steady.c.seek(ms); self.song_bar(); }
    }

    pub(crate) fn song_volume(&mut self, v: f64) {
        (self.steady.volume, self.steady.muted) = (v.clamp(0.0, 1.0), false);
        self.fill_volume();
    }
    pub(crate) fn song_mute(&mut self) { self.steady.muted = !self.steady.muted; self.fill_volume(); }

    pub(crate) fn fill_volume(&self) {
        // (while two are heard the next step of it sets both)
        if self.steady.fade.is_none() { self.deck().set_gain(self.level()); }
        let d = self.music.w.global::<Deck>();
        d.set_volume(self.steady.volume as f32);
        d.set_muted(self.steady.muted);
    }

    pub(crate) fn sleep_at(&mut self, s: Sleep) { self.steady.sleep = s; self.fill_sleep(); }

    fn fill_sleep(&self) {
        let says = match self.steady.sleep {
            Sleep::Off => String::new(),
            Sleep::Song => trs("End of the song"),
            Sleep::At(t) => trs("{n} min").replace("{n}", &(t.saturating_duration_since(Instant::now()).as_secs() / 60 + 1).to_string()),
        };
        let d = self.music.w.global::<Deck>();
        if d.get_sleep().as_str() != says { d.set_sleep(says.into()); }
    }

    // ------------------------------------------------------------------ while it plays
    /// What a player says of itself. (An error isn't shown: it is dealt with.)
    fn deck_state(&mut self, n: usize, st: &State) {
        if n != self.steady.on || !self.music.playing_song || !self.steady.c.loaded() || self.deck().stream().is_none() { return; }
        let w = self.music.w.clone_strong(); let d = w.global::<Deck>();
        d.set_playing(st.playing);
        d.set_buffering(st.buffering && !st.ended && self.deck().wants());
        if !st.ended { self.steady.ended = false; } else if !std::mem::replace(&mut self.steady.ended, true) { self.music_ended(); }
    }

    /// Ten times a second: where it is, its words, the seconds heard, and what comes after it.
    pub(crate) fn deck_tick(&mut self) {
        self.fade_step();
        self.one_at_a_time();
        if !self.music.playing_song || !self.steady.c.loaded() { return; }
        let st = self.deck().state();
        let (pos, len) = self.song_place();
        {
            let w = self.music.w.clone_strong(); let d = w.global::<Deck>();
            if len > 0 {
                d.set_at((pos as f32 / len as f32).clamp(0.0, 1.0));
                d.set_buffered((st.buffered_ms.max(pos) as f32 / len as f32).clamp(0.0, 1.0));
            }
            self.song_times(pos, len);
        }
        self.lyrics_tick(pos);
        let step = pos - std::mem::replace(&mut self.steady.count.last, pos);
        if st.playing && step > 0 && step < 2000 { self.count_on(step); }
        if st.playing { self.near_the_end(pos, len); }
    }

    fn song_times(&self, pos: i64, len: i64) {
        let d = self.music.w.global::<Deck>();
        let (a, b) = (dur(pos / 1000), if len > 0 { dur(len / 1000) } else { String::new() });
        if d.get_time().as_str() != a { d.set_time(a.into()); }
        if d.get_length().as_str() != b { d.set_length(b.into()); d.set_seconds(len.max(0) as f32 / 1000.0); }
    }

    /// So many more ms of it were heard.
    fn count_on(&mut self, ms: i64) {
        let Some(s) = self.music.now.clone() else { return };
        if !std::mem::replace(&mut self.steady.count.started, true) {
            // (only what really plays is there to listen to again)
            let s = s.clone();
            engine::later(move || {
                let _ = engine::call_raw("rememberSong", json!({ "song": s.meta() }));
                let _ = engine::call_raw("addWatch", json!({ "video": s.video(), "sec": 0, "music": true, "started": true }));
            });
        }
        self.streak(ms);
        let c = &mut self.steady.count;
        c.heard_ms += ms;
        if !c.played && crate::heard::enough(c.heard_ms, s.length_sec * 1000) {
            c.played = true;
            if !crate::keep::quiet() { self.music.heard.add(&s, crate::heard::today()); }
        }
        self.steady.count.pending_ms += ms;
        if self.steady.count.pending_ms >= 30_000 { self.count_song(); self.check_reminders(true); }
    }

    /// The seconds heard and not counted yet.
    pub(crate) fn count_song(&mut self) {
        let ms = self.steady.count.pending_ms;
        if ms < 1000 || !self.music.playing_song { return; }
        self.steady.count.pending_ms = ms % 1000;
        if let Some(v) = self.music.now.as_ref().map(Song::video) { engine::later(move || { let _ = engine::call_raw("addWatch", json!({ "video": v, "sec": ms / 1000, "music": true })); }); }
    }

    /// Five times a second.
    pub(crate) fn song_tick(&mut self) {
        if let Sleep::At(t) = self.steady.sleep {
            if Instant::now() >= t { self.steady.sleep = Sleep::Off; self.pause_song(); self.say(&trs("The sleep timer stopped the music")); }
            self.fill_sleep();
        }
        if !self.music.playing_song { return; }
        let wants = self.deck().wants();
        let wanted = std::mem::replace(&mut self.steady.wanted, wants);
        let pressed = wants && !wanted;
        if self.steady.looking.as_ref().and_then(|l| l.again).is_some_and(|t| Instant::now() >= t) { self.look(); }
        if self.steady.c.loaded() {
            let st = self.deck().state();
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
        self.look_ahead();
        self.tell_ahead();
        if self.steady.wrote_at.is_none_or(|t| t.elapsed() >= WRITES) { self.keep_queue(); }
    }

    /// Where the song is, and its length (ms), also while it isn't in the player.
    pub(crate) fn song_place(&self) -> (i64, i64) {
        let own = self.music.now.as_ref().map_or(0, |s| s.length_sec * 1000);
        if !self.steady.c.loaded() { return (self.steady.c.at(), own); }
        let st = self.deck().state();
        (if self.steady.moved { st.pos_ms.max(0) } else { self.steady.c.at() }, if st.len_ms > 0 { st.len_ms } else { self.steady.stream.as_ref().map_or(own, |s| s.length_sec * 1000) })
    }

    /// It is meant to be heard, and is, or will be in a moment.
    pub(crate) fn song_sounds(&self) -> bool {
        if !self.music.playing_song || !self.deck().wants() { return false; }
        if self.steady.c.loaded() { let st = self.deck().state(); st.playing || st.buffering } else { !self.steady.c.stopped() }
    }

    /// The bar, while the song isn't in the player (which fills it otherwise).
    fn song_bar(&mut self) {
        if !self.music.playing_song || self.steady.c.loaded() { return; }
        let (at, len) = self.song_place();
        let on = self.deck().wants() && !self.steady.c.stopped();
        let w = self.music.w.clone_strong(); let d = w.global::<Deck>();
        d.set_at(if len > 0 { (at as f32 / len as f32).clamp(0.0, 1.0) } else { 0.0 });
        d.set_buffered(0.0);
        self.song_times(at, len);
        d.set_playing(on);
        d.set_buffering(on);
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
        let d = self.music.w.global::<Deck>();
        let says = if says.is_empty() { "".into() } else { tr(says) };
        if d.get_waiting() != says { d.set_waiting(says); }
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
        let t = json!({ "queue": queue, "at": m.at - from, "ms": self.song_place().0, "shuffle": m.shuffle, "repeat": m.repeat, "radio": m.radio }).to_string();
        if t == self.steady.wrote { return; }
        self.steady.wrote = t.clone();
        engine::later(move || if let Err(e) = keep::write(&queue_file(), t.as_bytes()) { crate::bridge::note(&format!("the queue wasn't written down: {e}")); });
    }

    /// The queue of the last time, paused where it was: once, when the music window is first opened.
    pub(crate) fn bring_queue(&mut self) {
        if std::mem::replace(&mut self.steady.brought, true) { return; }
        if self.music.playing_song || keep::quiet() { return; }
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
    fn two_songs_are_as_loud_as_one() {
        for n in 0..=20 { let (a, b) = across(n as f64 / 20.0); assert!((a * a + b * b - 1.0).abs() < 1e-9); }
        assert_eq!((across(-1.0).0, across(0.0).1), (1.0, 0.0));
        assert!(across(2.0).0.abs() < 1e-9 && (across(2.0).1 - 1.0).abs() < 1e-9);
    }

    #[test]
    fn how_far_a_song_runs_into_the_next() {
        let s = |album: &str, sec: i64| Song { album_id: album.into(), length_sec: sec, ..Default::default() };
        assert_eq!(overlap(0.0, 200_000, &s("", 200), &s("", 200)), 0);
        assert_eq!(overlap(6.0, 200_000, &s("", 200), &s("", 200)), 6_000);
        assert_eq!(overlap(6.0, 200_000, &s("x", 200), &s("y", 200)), 6_000);
        // an album's songs as they are on it; a short one isn't all fade
        assert_eq!(overlap(6.0, 200_000, &s("x", 200), &s("x", 200)), 0);
        assert_eq!(overlap(12.0, 20_000, &s("", 20), &s("", 200)), 5_000);
        assert_eq!(overlap(12.0, 200_000, &s("", 200), &s("", 8)), 2_000);
    }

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
