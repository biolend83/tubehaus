//! What becomes of a song that doesn't play. Only decides: no clock, no connection and no window in here, so all of it can
//! be tested. Times are ms of a clock that only goes forward.
//!
//! - No connection, or YouTube refuses for now: the song is kept, it waits, and goes on by itself at the same second.
//! - It can't be played at all (removed, private, blocked): the next one.
//! - Anything else: twice more, then the next one.
//! - Several songs in a row that don't play: it stops and says so, and doesn't run through the whole queue.
//! - What a person chooses comes at once, and everything is counted anew.

/// Why a song doesn't play.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Fail { Gone, Offline, Later, Other }

impl Fail {
    /// As the engine says it.
    pub fn of(kind: &str) -> Fail { match kind { "gone" => Fail::Gone, "offline" => Fail::Offline, "later" => Fail::Later, _ => Fail::Other } }
}

/// What to do now.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Do {
    /// the same song again when `due` says so
    Wait,
    /// the next one
    Skip,
    /// nothing more until someone asks
    Stop,
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
enum Phase {
    #[default]
    Idle,
    /// asked for, not in the player yet
    Asked,
    /// in the player
    Loaded,
    /// until then nothing is tried
    Waiting(u64),
    Stopped,
}

/// Tries of a song that fails for no known reason.
const TRIES: u32 = 2;
/// Songs in a row that don't play.
const ROW: u32 = 5;
/// Played for so long, a song counts as one that plays.
const PLAYS: u64 = 5_000;
/// It should play and doesn't move, without a word: as good as an error. (More than a piece is waited for.)
const STUCK: u64 = 45_000;
/// Ended so long before its end, it was cut short.
const SHORT: i64 = 10_000;

#[derive(Debug, Default)]
pub struct Conductor {
    /// which song this is about: an answer about an earlier one is passed over
    turn: u64,
    phase: Phase,
    /// where it goes on (ms)
    at: i64,
    tries: u32,
    /// waits in a row for the same song
    waits: u32,
    row: u32,
    /// the place last seen and when it last moved, and for how long it has played
    seen: (i64, u64),
    played: u64,
}

impl Conductor {
    /// Another song, from `at` on. `chosen`: by a person, and not because the last one ended or failed.
    pub fn song(&mut self, chosen: bool, at: i64, now: u64) -> u64 {
        if chosen { self.row = 0; }
        *self = Conductor { turn: self.turn + 1, phase: Phase::Asked, at: at.max(0), row: self.row, seen: (at.max(0), now), ..Conductor::default() };
        self.turn
    }

    /// No song any more: a video plays, or nothing.
    pub fn leave(&mut self) { *self = Conductor { turn: self.turn + 1, ..Conductor::default() }; }

    pub fn is_now(&self, turn: u64) -> bool { self.turn == turn && self.phase != Phase::Idle }
    pub fn turn(&self) -> u64 { self.turn }
    /// Where the song goes on, or would.
    pub fn at(&self) -> i64 { self.at }
    pub fn loaded(&self) -> bool { self.phase == Phase::Loaded }
    /// Neither playing nor about to: Play has to begin it.
    pub fn stopped(&self) -> bool { self.phase == Phase::Stopped }
    /// It goes on by itself, later.
    pub fn waiting(&self) -> bool { matches!(self.phase, Phase::Waiting(_)) }
    /// So many in a row didn't play that it was left at that.
    pub fn gave_up(&self) -> bool { self.stopped() && self.row >= ROW }

    /// Brought back from the last time: it is there, and waits for Play.
    pub fn park(&mut self) { if self.phase != Phase::Idle { self.phase = Phase::Stopped; } }

    /// Its sound is there, and the player has it now.
    pub fn in_player(&mut self, now: u64) { (self.phase, self.seen) = (Phase::Loaded, (self.at, now)); }

    /// Another place in it was asked for while it isn't in the player.
    pub fn seek(&mut self, at: i64) { self.at = at.max(0); }

    /// How the song in the player is doing. True: it is stuck.
    pub fn watch(&mut self, pos: i64, should_play: bool, now: u64) -> bool {
        if self.phase != Phase::Loaded { return false; }
        let (last, when) = self.seen;
        if pos != last || !should_play {
            // (a jump isn't playing)
            if pos > last && pos - last < 3_000 { self.played += (pos - last) as u64; }
            if self.played >= PLAYS { (self.tries, self.waits, self.row) = (0, 0, 0); }
            self.seen = (pos, now);
            self.at = pos;
            return false;
        }
        now.saturating_sub(when) >= STUCK
    }

    /// It doesn't play, or plays no longer.
    pub fn failed(&mut self, why: Fail, now: u64) -> Do {
        self.played = 0;
        let wait = match why {
            Fail::Offline => { self.waits += 1; Some(1_000 << (self.waits - 1).min(5)).map(|w: u64| w.min(30_000)) }
            Fail::Later => { self.waits += 1; Some((30_000 << (self.waits - 1).min(4)).min(300_000)) }
            Fail::Other if self.tries < TRIES => { self.tries += 1; Some(1_000 * u64::from(self.tries)) }
            Fail::Other | Fail::Gone => None,
        };
        if let Some(w) = wait { self.phase = Phase::Waiting(now + w); return Do::Wait; }
        self.row += 1;
        self.phase = Phase::Stopped;
        if self.row >= ROW { Do::Stop } else { Do::Skip }
    }

    /// The wait is over: the same song is to be asked for (and counts as asked for).
    pub fn due(&mut self, now: u64) -> bool {
        let Phase::Waiting(until) = self.phase else { return false };
        if now < until { return false; }
        self.phase = Phase::Asked;
        true
    }

    /// Try again, now. (One that plays or was just asked for is left alone.)
    pub fn again(&mut self) {
        if !(self.waiting() || self.stopped()) { return; }
        (self.phase, self.tries, self.waits, self.row) = (Phase::Waiting(0), 0, 0, 0);
    }

    /// The player says it is over: whether it was cut short. `len` 0: not known.
    pub fn cut_short(pos: i64, len: i64) -> bool { len > 0 && pos + SHORT < len }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn playing(at: i64) -> Conductor {
        let mut c = Conductor::default();
        c.song(true, at, 0);
        c.in_player(0);
        c
    }

    #[test]
    fn a_lost_connection_never_skips() {
        let mut c = playing(0);
        for s in 1..=8 { assert!(!c.watch(s * 1_000, true, s as u64 * 1_000)); }
        let mut now = 8_000;
        for n in 0..50 {
            assert_eq!(c.failed(Fail::Offline, now), Do::Wait, "{n}");
            assert!(!c.due(now));
            now += 30_000;
            assert!(c.due(now));
            assert!(!c.due(now), "asked for once");
        }
        // and it goes on where it was
        assert_eq!(c.at(), 8_000);
    }

    #[test]
    fn it_waits_longer_each_time_and_anew_once_it_plays() {
        let mut c = playing(0);
        let mut waits = Vec::new();
        for _ in 0..7 { c.failed(Fail::Offline, 0); let Phase::Waiting(w) = c.phase else { panic!() }; waits.push(w / 1_000); }
        assert_eq!(waits, [1, 2, 4, 8, 16, 30, 30]);
        c.in_player(0);
        for s in 1..=6 { c.watch(s * 1_000, true, s as u64 * 1_000); }
        c.failed(Fail::Offline, 10_000);
        assert_eq!(c.phase, Phase::Waiting(11_000));
        for (n, s) in [30, 60, 120, 240, 300, 300].into_iter().enumerate() {
            let mut c = playing(0);
            for _ in 0..=n { c.failed(Fail::Later, 0); }
            assert_eq!(c.phase, Phase::Waiting(s * 1_000));
        }
    }

    #[test]
    fn a_song_that_is_gone_is_passed_over_and_others_get_two_more_tries() {
        assert_eq!(playing(0).failed(Fail::Gone, 0), Do::Skip);
        let mut c = playing(0);
        assert_eq!([0; 3].map(|_| c.failed(Fail::Other, 0)), [Do::Wait, Do::Wait, Do::Skip]);
    }

    #[test]
    fn five_in_a_row_stop_it_and_a_choice_begins_anew() {
        let mut c = Conductor::default();
        c.song(true, 0, 0);
        for n in 1..=5 {
            assert_eq!(c.failed(Fail::Gone, 0), if n == 5 { Do::Stop } else { Do::Skip });
            if n < 5 { c.song(false, 0, 0); }
        }
        assert!(c.stopped() && c.gave_up());
        c.song(true, 0, 0);
        assert_eq!(c.failed(Fail::Gone, 0), Do::Skip);
        assert!(!c.gave_up());
    }

    #[test]
    fn one_that_plays_in_between_counts_anew() {
        let mut c = Conductor::default();
        c.song(true, 0, 0);
        for _ in 0..4 { c.failed(Fail::Gone, 0); c.song(false, 0, 0); }
        c.in_player(0);
        for s in 1..=5 { c.watch(s * 1_000, true, s as u64 * 1_000); }
        c.song(false, 0, 0);
        assert_eq!(c.failed(Fail::Gone, 0), Do::Skip);
    }

    #[test]
    fn answers_about_an_earlier_song_are_passed_over() {
        let mut c = Conductor::default();
        let first = c.song(true, 0, 0);
        let second = c.song(true, 0, 0);
        assert!(!c.is_now(first) && c.is_now(second));
        c.leave();
        assert!(!c.is_now(second) && !c.is_now(c.turn()));
    }

    #[test]
    fn stuck_only_when_it_should_play() {
        let mut c = playing(3_000);
        assert!(!c.watch(3_000, true, 44_000));
        assert!(c.watch(3_000, true, 45_000));
        // paused: for as long as one likes, and then counted from there
        assert!(!c.watch(3_000, false, 900_000));
        assert!(!c.watch(3_000, true, 901_000));
    }

    #[test]
    fn cut_short_or_over() {
        assert!(Conductor::cut_short(60_000, 200_000));
        assert!(!Conductor::cut_short(195_000, 200_000));
        assert!(!Conductor::cut_short(60_000, 0));
    }

    #[test]
    fn try_again_is_now() {
        let mut c = playing(7_000);
        c.failed(Fail::Later, 100);
        c.again();
        assert!(c.due(100));
        assert_eq!(c.at(), 7_000);
        // asked for now: not a second time
        c.again();
        assert!(!c.due(200));
    }

    #[test]
    fn brought_back_it_waits_for_play() {
        let mut c = Conductor::default();
        c.park();
        assert!(!c.stopped(), "there is no song");
        c.song(true, 61_000, 0);
        c.park();
        assert!(c.stopped() && !c.due(1_000_000));
        c.again();
        assert!(c.due(1_000_000));
        assert_eq!(c.at(), 61_000);
    }
}
