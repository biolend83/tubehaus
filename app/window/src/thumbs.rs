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

static POOL: OnceLock<Pool> = OnceLock::new();

/// "//yt3.ggpht.com/..." → "https://yt3.ggpht.com/..."
pub fn https(u: &str) -> String { if u.starts_with("//") { format!("https:{u}") } else { u.to_string() } }

fn pool() -> &'static Pool {
    POOL.get_or_init(|| {
        let jobs: Arc<(Mutex<Vec<(String, bool, Done)>>, Condvar)> = Arc::new((Mutex::new(Vec::new()), Condvar::new()));
        // decoded pixels by address (Slint images can't cross threads; their pixels can)
        let cache: Arc<Mutex<HashMap<String, Pixels>>> = Arc::new(Mutex::new(HashMap::new()));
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
                let hit = cache.lock().unwrap().get(&key).cloned();
                let px = hit.or_else(|| {
                    let px = fetch(&url, full)?;
                    let mut c = cache.lock().unwrap();
                    if c.len() > 600 { c.clear(); }
                    c.insert(key, px.clone());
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
