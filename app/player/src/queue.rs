//! The queues between the threads: packets from a file to a decoder, pictures from the video decoder to the screen.
//! Each carries the generation it belongs to (a new video or a seek starts a new one): what is left from an older
//! one is dropped instead of played.

use crate::ff::{Frame, Packet};
use std::collections::VecDeque;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::time::Duration;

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
            q: Mutex::new(Q { items: VecDeque::new(), bytes: 0, gen, first: f64::NAN, last: f64::NAN, reached: f64::NAN, eof: false }),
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
                if let Item::Pkt(p, ..) = &it { q.bytes = q.bytes.saturating_sub(p.size()); }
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
        q.gen = gen;
        q.items.push_back(Item::Flush(gen, target));
        self.cv.notify_all();
    }

    /// how far this stream is read (seconds), and whether it is read to its end
    pub fn reached(&self) -> (f64, bool) {
        let q = self.q.lock().unwrap();
        (q.reached, q.eof)
    }

    /// seconds of packets waiting
    pub fn waiting_secs(&self) -> f64 {
        let q = self.q.lock().unwrap();
        if q.first.is_nan() { 0.0 } else { q.last - q.first }
    }

    pub fn wake(&self) { self.cv.notify_all(); }
}

/// a decoded picture and its time
pub struct VFrame {
    pub f: Frame,
    pub pts: f64,
    pub gen: u64,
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
