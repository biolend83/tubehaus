//! The queues between the threads: packets from a file to a decoder, pictures from the video decoder to the screen.
//! Each carries the generation it belongs to (a new video or a seek starts a new one): what is left from an older
//! one is dropped instead of played.

use crate::ff::{sys, Frame, Packet};
use std::collections::VecDeque;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::time::{Duration, Instant};

pub enum Item {
    /// a packet, its time and length in seconds (NaN when unknown)
    Pkt(Packet, f64, f64),
    /// start over (a seek or a new start): decoders forget what they have, and drop what comes before [1]
    Flush(u64, f64),
    /// the end of this stream
    Eof,
}

struct Q {
    items: VecDeque<Item>,
    bytes: usize,
    gen: u64,
    /// the times of the first and last packets waiting
    first: f64,
    last: f64,
    /// the last packet's time ever queued in this generation (what the buffer reaches)
    reached: f64,
    eof: bool,
    /// packets already given to the decoder, kept a while: a seek back into them (or on into what waits) needs no reading
    past: VecDeque<(Packet, f64, f64)>,
    past_bytes: usize,
    /// where the reading began, while everything since is still here
    from: Option<f64>,
    /// when the first packet since the last flush came
    came: Option<Instant>,
}

/// how much is kept of what was played: seconds, and bytes at most
const PAST_SECS: f64 = 30.0;
const PAST_BYTES: usize = 40 << 20;

fn is_key(p: &Packet) -> bool { unsafe { (*p.0).flags & sys::AV_PKT_FLAG_KEY as i32 != 0 } }

impl Q {
    /// where in (the past, then what waits) a decoder has to begin for [t]; None when it isn't all here
    fn place(&self, t: f64) -> Option<usize> {
        if !self.eof && !(self.reached > t) { return None; }
        let waiting = self.items.iter().filter_map(|i| match i { Item::Pkt(p, t, _) => Some((p, *t)), _ => None });
        let all = self.past.iter().map(|x| (&x.0, x.1)).chain(waiting);
        let mut found = None;
        let mut first = None;
        for (i, (p, at)) in all.enumerate() {
            if at.is_nan() || !is_key(p) { continue; }
            if first.is_none() { first = Some(i); }
            if at <= t + 0.001 { found = Some(i); }
        }
        // the very beginning: a stream may start a little after the time asked for
        found.or_else(|| first.filter(|_| self.from.is_some_and(|f| t >= f)))
    }

    fn measure(&mut self) {
        let (mut bytes, mut first, mut last) = (0, f64::NAN, f64::NAN);
        for i in &self.items {
            let Item::Pkt(p, t, _) = i else { continue };
            bytes += p.size();
            if t.is_nan() { continue; }
            if first.is_nan() { first = *t; }
            last = *t;
        }
        (self.bytes, self.first, self.last) = (bytes, first, last);
    }

    fn forget_past(&mut self) {
        self.past.clear();
        self.past_bytes = 0;
    }

    fn keep(&mut self, p: Packet, t: f64, d: f64) {
        self.past_bytes += p.size();
        self.past.push_back((p, t, d));
        while let Some((q, at, _)) = self.past.front() {
            if self.past_bytes <= PAST_BYTES && !(t - at > PAST_SECS) { break; }
            self.past_bytes = self.past_bytes.saturating_sub(q.size());
            self.past.pop_front();
            self.from = None;
        }
    }
}

pub struct PacketQueue {
    q: Mutex<Q>,
    cv: Condvar,
    abort: Arc<AtomicBool>,
}

pub struct Limits {
    pub max_bytes: usize,
    pub max_secs: f64,
}

impl PacketQueue {
    pub fn new(gen: u64, abort: Arc<AtomicBool>) -> Self {
        PacketQueue {
            q: Mutex::new(Q { items: VecDeque::new(), bytes: 0, gen, first: f64::NAN, last: f64::NAN, reached: f64::NAN, eof: false, past: VecDeque::new(), past_bytes: 0, from: None, came: None }),
            cv: Condvar::new(),
            abort,
        }
    }

    fn aborted(&self) -> bool { self.abort.load(Ordering::Relaxed) }

    /// waits while full; false when stopped or the generation moved on (the item is dropped)
    pub fn push(&self, gen: u64, item: Item, lim: &Limits) -> bool {
        let mut q = self.q.lock().unwrap();
        loop {
            if self.aborted() || q.gen != gen { return false; }
            let secs = if q.first.is_nan() { 0.0 } else { q.last - q.first };
            let full = !q.items.is_empty() && (q.bytes >= lim.max_bytes || secs >= lim.max_secs);
            if !full || !matches!(item, Item::Pkt(..)) { break; }
            q = self.cv.wait_timeout(q, Duration::from_millis(100)).unwrap().0;
        }
        match &item {
            Item::Pkt(p, t, _) => {
                if q.came.is_none() { q.came = Some(Instant::now()); }
                q.bytes += p.size();
                if !t.is_nan() {
                    if q.first.is_nan() { q.first = *t; }
                    q.last = *t;
                    q.reached = if q.reached.is_nan() { *t } else { q.reached.max(*t) };
                }
            }
            Item::Eof => q.eof = true,
            Item::Flush(..) => {}
        }
        q.items.push_back(item);
        self.cv.notify_all();
        true
    }

    /// waits for the next item; None when stopped
    pub fn pop(&self) -> Option<Item> {
        let mut q = self.q.lock().unwrap();
        loop {
            if self.aborted() { return None; }
            if let Some(it) = q.items.pop_front() {
                if let Item::Pkt(p, t, d) = &it {
                    q.bytes = q.bytes.saturating_sub(p.size());
                    match p.clone_ref() {
                        Some(c) => q.keep(c, *t, *d),
                        None => { q.forget_past(); q.from = None; }
                    }
                }
                q.first = q.items.iter().find_map(|i| match i { Item::Pkt(_, t, _) if !t.is_nan() => Some(*t), _ => None }).unwrap_or(f64::NAN);
                if q.first.is_nan() { q.last = f64::NAN; }
                self.cv.notify_all();
                return Some(it);
            }
            q = self.cv.wait_timeout(q, Duration::from_millis(100)).unwrap().0;
        }
    }

    /// a seek: everything waiting goes, the decoder is told to start over at [target]
    pub fn flush(&self, gen: u64, target: f64) {
        let mut q = self.q.lock().unwrap();
        q.items.clear();
        q.bytes = 0;
        q.first = f64::NAN;
        q.last = f64::NAN;
        q.reached = f64::NAN;
        q.eof = false;
        q.came = None;
        q.gen = gen;
        q.forget_past();
        q.from = Some(target);
        q.items.push_back(Item::Flush(gen, target));
        self.cv.notify_all();
    }

    /// where the first reading begins
    pub fn starts_at(&self, t: f64) { self.q.lock().unwrap().from = Some(t); }

    /// whether a seek to [t] can be played from what is here
    pub fn covers(&self, t: f64) -> bool { self.q.lock().unwrap().place(t).is_some() }

    /// a seek to [t] without reading anything again: the decoder starts over ([gen] is what it plays as from now on) at
    /// the key packet before it. The reader goes on where it is. false when it isn't here any more
    pub fn again(&self, gen: u64, t: f64) -> bool {
        let mut q = self.q.lock().unwrap();
        let Some(at) = q.place(t) else { return false };
        let mut all: Vec<(Packet, f64, f64)> = q.past.drain(..).collect();
        all.extend(std::mem::take(&mut q.items).into_iter().filter_map(|i| match i { Item::Pkt(p, t, d) => Some((p, t, d)), _ => None }));
        let rest = all.split_off(at);
        q.past_bytes = all.iter().map(|x| x.0.size()).sum();
        q.past = all.into();
        q.items.push_back(Item::Flush(gen, t));
        q.items.extend(rest.into_iter().map(|(p, t, d)| Item::Pkt(p, t, d)));
        if q.eof { q.items.push_back(Item::Eof); }
        q.measure();
        self.cv.notify_all();
        true
    }

    pub fn came(&self) -> Option<Instant> { self.q.lock().unwrap().came }

    /// nothing waits
    pub fn dry(&self) -> bool { !self.q.lock().unwrap().items.iter().any(|i| matches!(i, Item::Pkt(..))) }

    /// how far this stream is read (seconds), and whether it is read to its end
    pub fn reached(&self) -> (f64, bool) {
        let q = self.q.lock().unwrap();
        (q.reached, q.eof)
    }

    pub fn wake(&self) { self.cv.notify_all(); }
}

/// a decoded picture and its time
pub struct VFrame {
    pub f: Frame,
    pub pts: f64,
    pub gen: u64,
    /// on the way to the place asked for, which takes a while: shown until that is there
    pub early: bool,
}

pub struct FrameQueue {
    q: Mutex<(VecDeque<VFrame>, u64)>,
    cv: Condvar,
    pub cap: usize,
    /// pictures passed over because a later one was already due
    pub passed: AtomicU64,
}

impl FrameQueue {
    pub fn new(gen: u64) -> Self { FrameQueue { q: Mutex::new((VecDeque::new(), gen)), cv: Condvar::new(), cap: 4, passed: AtomicU64::new(0) } }

    /// waits for room; false when [stop] says so or the generation moved on
    pub fn push(&self, f: VFrame, stop: &dyn Fn() -> bool) -> bool {
        let mut q = self.q.lock().unwrap();
        loop {
            if stop() || q.1 != f.gen { return false; }
            if q.0.len() < self.cap { break; }
            q = self.cv.wait_timeout(q, Duration::from_millis(50)).unwrap().0;
        }
        q.0.push_back(f);
        true
    }

    pub fn clear(&self, gen: u64) {
        let mut q = self.q.lock().unwrap();
        q.0.clear();
        q.1 = gen;
        self.cv.notify_all();
    }

    /// the frame to show at [t]: the latest one due (those passed over are dropped); with [first], the first one whatever its time
    pub fn take(&self, t: f64, first: bool) -> Option<VFrame> {
        let mut q = self.q.lock().unwrap();
        let mut pick = None;
        if first {
            pick = q.0.pop_front();
        }
        while let Some(f) = q.0.front() {
            if f.pts <= t + 0.004 {
                if pick.is_some() { self.passed.fetch_add(1, Ordering::Relaxed); }
                pick = q.0.pop_front();
            } else { break; }
        }
        if pick.is_some() { self.cv.notify_all(); }
        pick
    }

    /// the next frame's time
    pub fn next_pts(&self) -> Option<f64> { self.q.lock().unwrap().0.front().map(|f| f.pts) }
    pub fn len(&self) -> usize { self.q.lock().unwrap().0.len() }
    pub fn wake(&self) { self.cv.notify_all(); }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn packet(t: f64, key: bool) -> Item {
        unsafe {
            let p = sys::av_packet_alloc();
            assert!(sys::av_new_packet(p, 100) >= 0);
            if key { (*p).flags |= sys::AV_PKT_FLAG_KEY as i32; }
            Item::Pkt(Packet(p), t, 0.1)
        }
    }

    /// ten seconds, ten packets a second, a key packet every second
    fn filled() -> PacketQueue {
        let q = PacketQueue::new(1, Arc::new(AtomicBool::new(false)));
        q.starts_at(0.0);
        for i in 0..100 { assert!(q.push(1, packet(i as f64 / 10.0, i % 10 == 0), &Limits { max_bytes: 1 << 20, max_secs: 60.0 })); }
        q
    }

    fn next(q: &PacketQueue) -> f64 { match q.pop() { Some(Item::Pkt(_, t, _)) => t, Some(Item::Flush(_, t)) => -t, _ => f64::NAN } }

    #[test]
    fn a_seek_back_and_on_needs_no_reading() {
        let q = filled();
        for _ in 0..50 { q.pop(); }
        assert!(q.covers(2.35) && q.covers(8.05) && !q.covers(9.95));
        assert!(q.again(2, 2.35));
        assert_eq!(next(&q), -2.35);
        assert_eq!(next(&q), 2.0);
        // on, past what was waiting
        assert!(q.again(3, 8.05));
        assert_eq!(next(&q), -8.05);
        assert_eq!(next(&q), 8.0);
        // and the reader, still of the first reading, goes on after what is here
        assert!(q.push(1, packet(10.0, true), &Limits { max_bytes: 1 << 20, max_secs: 60.0 }));
        assert!(q.covers(9.95));
    }

    #[test]
    fn the_end_comes_again() {
        let q = filled();
        q.push(1, Item::Eof, &Limits { max_bytes: 1 << 20, max_secs: 60.0 });
        for _ in 0..101 { q.pop(); }
        assert!(q.dry());
        assert!(q.again(2, 9.5));
        let mut n = 0;
        loop { match q.pop() { Some(Item::Eof) => break, Some(Item::Pkt(..)) => n += 1, _ => {} } }
        assert_eq!(n, 10);
    }

    #[test]
    fn a_new_reading_forgets() {
        let q = filled();
        for _ in 0..50 { q.pop(); }
        q.flush(2, 60.0);
        assert!(!q.covers(2.0));
        assert!(!q.push(1, packet(10.0, true), &Limits { max_bytes: 1 << 20, max_secs: 60.0 }));
    }
}
