//! Answers kept for a while, so a page seen again (Back, another tab) is there at once instead of after YouTube's half a
//! second. Past its time an answer is still given straight away and asked for again behind it.
use std::collections::HashMap;
use std::future::Future;
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use std::time::{Duration, Instant};

use bytes::Bytes;

use super::ask::Got;

struct Entry { until: Instant, used: Instant, body: Bytes }

#[derive(Default)]
struct Inner {
    kept: HashMap<String, Entry>,
    size: usize,
    /// being asked for: who else wants it waits here
    busy: HashMap<String, Arc<tokio::sync::Mutex<()>>>,
}

pub struct Cache { most: usize, stale: Duration, inner: Mutex<Inner> }

/// (What was asked counts too: a short answer to a long question is no free place.)
fn size(k: &str, e: &Entry) -> usize { k.len() + e.body.len() + 200 }

impl Cache {
    pub fn new(most: usize, stale: Duration) -> Arc<Self> { Arc::new(Self { most, stale, inner: Mutex::default() }) }

    fn inner(&self) -> MutexGuard<'_, Inner> { self.inner.lock().unwrap_or_else(PoisonError::into_inner) }

    /// What is kept, and whether its time is past.
    pub fn get(&self, key: &str) -> Option<(Bytes, bool)> {
        let now = Instant::now();
        let mut i = self.inner();
        let e = i.kept.get_mut(key).filter(|e| now < e.until + self.stale)?;
        e.used = now;
        Some((e.body.clone(), now >= e.until))
    }

    pub fn put(&self, key: &str, body: Bytes, good: Duration) {
        let now = Instant::now();
        let mut i = self.inner();
        if let Some(old) = i.kept.remove(key) { i.size -= size(key, &old); }
        let e = Entry { until: now + good, used: now, body };
        if size(key, &e) > self.most { return; }
        i.size += size(key, &e);
        i.kept.insert(key.to_owned(), e);
        while i.size > self.most {
            let Some(oldest) = i.kept.iter().min_by_key(|(_, e)| e.used).map(|(k, _)| k.clone()) else { return };
            if let Some(e) = i.kept.remove(&oldest) { i.size -= size(&oldest, &e); }
        }
    }

    /// Lets go of what no longer holds.
    pub fn forget(&self, gone: impl Fn(&str) -> bool) {
        let mut i = self.inner();
        let keys: Vec<String> = i.kept.keys().filter(|k| gone(k)).cloned().collect();
        for k in keys {
            if let Some(e) = i.kept.remove(&k) { i.size -= size(&k, &e); }
        }
    }

    /// What is kept, else what `ask` gives, once however many want it at the same time.
    pub async fn or<F>(self: &Arc<Self>, key: String, good: Duration, ask: impl FnOnce() -> F) -> Got<Bytes>
    where F: Future<Output = Got<Bytes>> + Send + 'static {
        self.or_for(key, move || { let f = ask(); async move { f.await.map(|b| (b, good)) } }).await
    }

    /// The same, with an answer that says how long it is good. Not at all: it isn't kept.
    pub async fn or_for<F>(self: &Arc<Self>, key: String, ask: impl FnOnce() -> F) -> Got<Bytes>
    where F: Future<Output = Got<(Bytes, Duration)>> + Send + 'static {
        let kept = self.get(&key);
        if let Some((body, false)) = kept { return Ok(body); }
        let turn = self.inner().busy.entry(key.clone()).or_default().clone();
        if let Some((body, true)) = kept {
            if let Ok(mine) = turn.try_lock_owned() {
                let (me, ask) = (self.clone(), ask());
                tokio::spawn(async move {
                    if let Ok((b, good)) = ask.await && !good.is_zero() { me.put(&key, b, good); }
                    drop(mine);
                    me.inner().busy.remove(&key);
                });
            }
            return Ok(body);
        }
        let mine = turn.lock_owned().await;
        if let Some((body, _)) = self.get(&key) { return Ok(body); }
        let got = ask().await;
        if let Ok((b, good)) = &got && !good.is_zero() { self.put(&key, b.clone(), *good); }
        drop(mine);
        self.inner().busy.remove(&key);
        got.map(|(b, _)| b)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::youtube::ask::Trouble;
    use std::sync::atomic::{AtomicU32, Ordering};

    #[tokio::test]
    async fn asked_once_for_everyone() {
        let c = Cache::new(10_000, Duration::from_secs(60));
        let n = Arc::new(AtomicU32::new(0));
        let ask = || { let n = n.clone(); c.or("k".into(), Duration::from_secs(60), move || async move {
            n.fetch_add(1, Ordering::SeqCst);
            tokio::time::sleep(Duration::from_millis(20)).await;
            Ok(Bytes::from_static(b"x"))
        }) };
        let (a, b) = tokio::join!(ask(), ask());
        assert_eq!((a.unwrap(), b.unwrap(), n.load(Ordering::SeqCst)), (Bytes::from_static(b"x"), Bytes::from_static(b"x"), 1));
    }

    #[tokio::test]
    async fn a_failure_isnt_kept() {
        let c = Cache::new(10_000, Duration::from_secs(60));
        let bad = c.or("k".into(), Duration::from_secs(60), || async { Err(Trouble::gone("no")) }).await;
        assert_eq!(bad, Err(Trouble::gone("no")));
        assert!(c.get("k").is_none() && c.inner().busy.is_empty());
    }

    #[tokio::test]
    async fn an_answer_for_now_only_isnt_kept() {
        let c = Cache::new(10_000, Duration::from_secs(60));
        let live = c.or_for("k".into(), || async { Ok((Bytes::from_static(b"x"), Duration::ZERO)) }).await;
        assert_eq!(live, Ok(Bytes::from_static(b"x")));
        assert!(c.get("k").is_none());
    }

    #[test]
    fn some_are_let_go() {
        let c = Cache::new(10_000, Duration::ZERO);
        for k in ["a 1", "a 2", "b 1"] { c.put(k, Bytes::from_static(b"x"), Duration::from_secs(9)); }
        c.forget(|k| k.starts_with("a "));
        assert!(c.get("a 1").is_none() && c.get("a 2").is_none() && c.get("b 1").is_some());
        assert_eq!(c.inner().size, 3 + 1 + 200);
    }

    #[test]
    fn the_longest_unused_goes_first() {
        let c = Cache::new(1000, Duration::ZERO);
        for k in ["a", "b", "c"] { c.put(k, Bytes::from(vec![0; 200]), Duration::from_secs(9)); }
        assert!(c.get("a").is_none() && c.get("b").is_some() && c.get("c").is_some());
        c.put("d", Bytes::from(vec![0; 5000]), Duration::from_secs(9));
        assert!(c.get("d").is_none() && c.get("c").is_some());
    }
}
