//! Pictures for the results: fetched and decoded on a few worker threads, kept in memory by address.

use std::collections::HashMap;
use std::io::Read;
use std::sync::{Arc, Condvar, Mutex, OnceLock};

pub type Pixels = slint::SharedPixelBuffer<slint::Rgba8Pixel>;
type Done = Box<dyn FnOnce(Pixels) + Send>;

/// the jobs waiting, newest last: the newest go first, so the page on screen isn't stuck behind one left long ago
struct Pool {
    jobs: Arc<(Mutex<Vec<(String, bool, Done)>>, Condvar)>,
}

/// Pictures kept at most, in bytes, and how much is left when there were more.
const MOST: usize = 96 << 20;
const LEFT: usize = 72 << 20;

/// Decoded pictures by address; the longest unused go first.
#[derive(Default)]
struct Cache { all: HashMap<String, (Pixels, u64)>, bytes: usize, turn: u64 }

impl Cache {
    fn size(p: &Pixels) -> usize { p.width() as usize * p.height() as usize * 4 }

    fn get(&mut self, k: &str) -> Option<Pixels> {
        self.turn += 1;
        let turn = self.turn;
        self.all.get_mut(k).map(|x| { x.1 = turn; x.0.clone() })
    }

    fn put(&mut self, k: String, p: Pixels) {
        self.turn += 1;
        self.bytes += Self::size(&p);
        if let Some((old, _)) = self.all.insert(k, (p, self.turn)) { self.bytes -= Self::size(&old); }
        if self.bytes <= MOST { return; }
        let mut old: Vec<(u64, String)> = self.all.iter().map(|(k, x)| (x.1, k.clone())).collect();
        old.sort_unstable();
        for (_, k) in old {
            if self.bytes <= LEFT { break; }
            if let Some((p, _)) = self.all.remove(&k) { self.bytes -= Self::size(&p); }
        }
    }
}

static POOL: OnceLock<Pool> = OnceLock::new();

/// "//yt3.ggpht.com/..." → "https://yt3.ggpht.com/..."
pub fn https(u: &str) -> String { if u.starts_with("//") { format!("https:{u}") } else { u.to_string() } }

fn pool() -> &'static Pool {
    POOL.get_or_init(|| {
        let jobs: Arc<(Mutex<Vec<(String, bool, Done)>>, Condvar)> = Arc::new((Mutex::new(Vec::new()), Condvar::new()));
        // decoded pixels by address (Slint images can't cross threads; their pixels can)
        let cache: Arc<Mutex<Cache>> = Arc::default();
        for _ in 0..6 {
            let (jobs, cache) = (jobs.clone(), cache.clone());
            std::thread::spawn(move || loop {
                let (url, full, done) = {
                    let mut q = jobs.0.lock().unwrap();
                    loop {
                        if let Some(j) = q.pop() { break j; }
                        q = jobs.1.wait(q).unwrap();
                    }
                };
                let key = if full { format!("{url}#full") } else { url.clone() };
                let hit = cache.lock().unwrap().get(&key);
                let px = hit.or_else(|| {
                    let px = fetch(&url, full)?;
                    cache.lock().unwrap().put(key, px.clone());
                    Some(px)
                });
                // made into an Image where it is used, on the UI thread
                if let Some(px) = px { done(px); }
            });
        }
        Pool { jobs }
    })
}

fn fetch(url: &str, full: bool) -> Option<Pixels> {
    // (the server in use has pictures of its own, and may ask who wants them)
    let u = crate::engine::address(url);
    let mut r = crate::engine::agent_for(&u).get(&u).timeout(std::time::Duration::from_secs(15));
    if let Some((k, v)) = crate::engine::headers(&u).split_once(": ") { r = r.set(k, v.trim()); }
    let r = r.call().ok()?;
    let mut b = Vec::new();
    r.into_reader().take(8 << 20).read_to_end(&mut b).ok()?;
    let img = image::load_from_memory(&b).ok()?;
    // small enough for a card: no need to keep 1280-wide pictures around
    let cap = if full { 1600 } else { 480 };
    let img = if img.width() > cap { img.thumbnail(cap, cap) } else { img };
    let rgba = img.to_rgba8();
    Some(slint::SharedPixelBuffer::clone_from_slice(rgba.as_raw(), rgba.width(), rgba.height()))
}

/// [done] gets the picture at [url] (a banner or a preview sheet [full] size); nothing when it can't be had
pub fn load(url: String, full: bool, done: impl FnOnce(Pixels) + Send + 'static) {
    if url.is_empty() { return; }
    let p = pool();
    let mut q = p.jobs.0.lock().unwrap();
    // far behind: the oldest are for pages long gone
    if q.len() > 400 { q.drain(..200); }
    q.push((url, full, Box::new(done)));
    p.jobs.1.notify_one();
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_longest_unused_goes_first() {
        let mut c = Cache::default();
        // 4 MB each
        for i in 0..24 { c.put(i.to_string(), Pixels::new(1024, 1024)); }
        assert!(c.get("0").is_some());
        c.put("more".into(), Pixels::new(1024, 1024));
        assert!(c.get("0").is_some() && c.get("1").is_none() && c.get("more").is_some());
        assert!(c.bytes <= LEFT);
    }
}
