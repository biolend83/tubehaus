//! Pictures for the results: fetched and decoded on a few worker threads, kept in memory by address.

use std::collections::HashMap;
use std::io::Read;
use std::sync::mpsc::{channel, Sender};
use std::sync::{Arc, Mutex, OnceLock};

pub type Pixels = slint::SharedPixelBuffer<slint::Rgba8Pixel>;
type Done = Box<dyn FnOnce(Pixels) + Send>;

struct Pool {
    jobs: Sender<(String, bool, Done)>,
}

static POOL: OnceLock<Pool> = OnceLock::new();

/// "//yt3.ggpht.com/..." → "https://yt3.ggpht.com/..."
pub fn https(u: &str) -> String { if u.starts_with("//") { format!("https:{u}") } else { u.to_string() } }

fn pool() -> &'static Pool {
    POOL.get_or_init(|| {
        let (tx, rx) = channel::<(String, bool, Done)>();
        let rx = Arc::new(Mutex::new(rx));
        // decoded pixels by address (Slint images can't cross threads; their pixels can)
        let cache: Arc<Mutex<HashMap<String, Pixels>>> = Arc::new(Mutex::new(HashMap::new()));
        for _ in 0..6 {
            let (rx, cache) = (rx.clone(), cache.clone());
            std::thread::spawn(move || loop {
                let Ok((url, full, done)) = rx.lock().unwrap().recv() else { return };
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
        Pool { jobs: tx }
    })
}

fn fetch(url: &str, full: bool) -> Option<Pixels> {
    let r = ureq::get(url).timeout(std::time::Duration::from_secs(15)).call().ok()?;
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
    let _ = pool().jobs.send((url, full, Box::new(done)));
}
