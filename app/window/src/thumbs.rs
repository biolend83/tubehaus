//! Pictures for the results: fetched and decoded on a few worker threads, kept in memory by address.

use std::collections::{HashMap, VecDeque};
use std::io::Read;
use std::sync::{Arc, Condvar, Mutex, OnceLock};

pub type Pixels = slint::SharedPixelBuffer<slint::Rgba8Pixel>;
pub type Done = Box<dyn FnOnce(Pixels) + Send>;

struct Job { url: String, full: bool, done: Done, tries: u32 }

/// the jobs waiting: of a page, newest last, and the newest go first, so the page on screen isn't stuck behind one left long
/// ago; and those of a long list beside it, one after another when nothing else waits
#[derive(Default)]
struct Waiting { page: Vec<Job>, turn: VecDeque<Job> }

struct Pool {
    jobs: Arc<(Mutex<Waiting>, Condvar)>,
}

/// Workers, and how many of them see to the pages only.
const WORKERS: usize = 8;
const FOR_PAGES: usize = 4;
/// Of a page's pictures wait at most; then the oldest are for pages long gone.
const MOST_WAIT: usize = 900;
const TRIES: u32 = 3;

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
/// decoded pixels by address (Slint images can't cross threads; their pixels can)
static CACHE: OnceLock<Arc<Mutex<Cache>>> = OnceLock::new();

/// The picture when it is here already.
pub fn have(url: &str) -> Option<Pixels> { CACHE.get()?.lock().unwrap().get(url) }

/// "//yt3.ggpht.com/..." → "https://yt3.ggpht.com/..."
pub fn https(u: &str) -> String { if u.starts_with("//") { format!("https:{u}") } else { u.to_string() } }

fn pool() -> &'static Pool {
    POOL.get_or_init(|| {
        let jobs: Arc<(Mutex<Waiting>, Condvar)> = Arc::default();
        let cache = CACHE.get_or_init(Arc::default).clone();
        for n in 0..WORKERS {
            let (jobs, cache) = (jobs.clone(), cache.clone());
            std::thread::spawn(move || loop {
                let Job { url, full, done, tries } = {
                    let mut q = jobs.0.lock().unwrap();
                    loop {
                        if let Some(j) = q.page.pop() { break j; }
                        if n >= FOR_PAGES { if let Some(j) = q.turn.pop_front() { break j; } }
                        q = jobs.1.wait(q).unwrap();
                    }
                };
                let key = if full { format!("{url}#full") } else { url.clone() };
                let hit = cache.lock().unwrap().get(&key);
                let px = match hit {
                    Some(px) => Ok(px),
                    None => fetch(&url, full).inspect(|px| cache.lock().unwrap().put(key, px.clone())),
                };
                match px {
                    // made into an Image where it is used, on the UI thread
                    Ok(px) => done(px),
                    // no answer: once more a little later, behind the others
                    Err(true) if tries + 1 < TRIES => {
                        let jobs = jobs.clone();
                        std::thread::spawn(move || {
                            std::thread::sleep(std::time::Duration::from_millis(700 << tries));
                            jobs.0.lock().unwrap().turn.push_back(Job { url, full, done, tries: tries + 1 });
                            jobs.1.notify_all();
                        });
                    }
                    Err(_) => {}
                }
            });
        }
        Pool { jobs }
    })
}

/// Err: whether it is worth another try (nobody answered, or had no time).
fn fetch(url: &str, full: bool) -> Result<Pixels, bool> {
    // (the server in use has pictures of its own, and may ask who wants them)
    let u = crate::engine::address(url);
    let mut r = crate::engine::agent_for(&u).get(&u).timeout(std::time::Duration::from_secs(15));
    if let Some((k, v)) = crate::engine::headers(&u).split_once(": ") { r = r.set(k, v.trim()); }
    let r = r.call().map_err(|e| match e { ureq::Error::Status(s, _) => s == 429 || s >= 500, _ => true })?;
    let mut b = Vec::new();
    r.into_reader().take(8 << 20).read_to_end(&mut b).map_err(|_| true)?;
    let img = image::load_from_memory(&b).map_err(|_| false)?;
    // small enough for a card: no need to keep 1280-wide pictures around
    let cap = if full { 1600 } else { 480 };
    let img = if img.width() > cap { img.thumbnail(cap, cap) } else { img };
    let rgba = img.to_rgba8();
    Ok(slint::SharedPixelBuffer::clone_from_slice(rgba.as_raw(), rgba.width(), rgba.height()))
}

/// [done] gets the picture at [url] (a banner or a preview sheet [full] size); nothing when it can't be had
pub fn load(url: String, full: bool, done: Done) {
    if url.is_empty() { return; }
    let p = pool();
    let mut q = p.jobs.0.lock().unwrap();
    if q.page.len() > MOST_WAIT { q.page.drain(..MOST_WAIT / 2); }
    q.page.push(Job { url, full, done, tries: 0 });
    // (all: the one woken could be one that doesn't see to this kind)
    p.jobs.1.notify_all();
}

/// The same for a long list beside the page: none is ever left out.
pub fn load_in_turn(url: String, full: bool, done: Done) {
    if url.is_empty() { return; }
    let p = pool();
    p.jobs.0.lock().unwrap().turn.push_back(Job { url, full, done, tries: 0 });
    p.jobs.1.notify_all();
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
