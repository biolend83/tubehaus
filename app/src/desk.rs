//! What only an app on a computer has: where files are saved, whether it stays beside the clock when its window is
//! closed, the way out, what it says by itself (new videos, a stream about to begin), and its own updates. Kept in
//! desk.json; the page's part is web/y/desktop.js.
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, MutexGuard, OnceLock, PoisonError};
use std::time::Duration;

use serde_json::{Map, Value, json};

use crate::library::{read, text, whole, write, yes};
use crate::log::log;
use crate::net::{Proxy, Way};
use crate::update::Update;
use crate::youtube::YouTube;
use crate::youtube::tree::{is_video, list, str};
use crate::youtube::words::now;

/// What the window is asked to do.
pub enum Word {
    /// for the page (deskHears)
    Page(Value),
    /// the icon beside the clock comes, or goes
    Tray(bool),
    /// a folder is to be chosen
    Folder,
    /// started anew; false: it ends, and something else starts it
    Again(bool),
}

/// The switches, and how they are at first.
const SWITCHES: [(&str, bool); 4] = [("tray", false), ("v4", false), ("news", false), ("update", true)];
/// Streams and premieres waited for, at most.
const WAITED: usize = 100;
/// Told this long before it begins.
const BEFORE: i64 = 60;

type Tell = Box<dyn Fn(Word) + Send + Sync>;

pub struct Desk {
    file: PathBuf,
    state: Mutex<Map<String, Value>>,
    tell: OnceLock<Tell>,
    pub update: Arc<Update>,
}

fn no(says: &str) -> (u16, Value) { (400, json!({ "error": says })) }

impl Desk {
    pub fn open(data: &Path) -> Arc<Self> {
        let file = data.join("desk.json");
        let state = read(&file).as_object().cloned().unwrap_or_default();
        Arc::new(Self { file, state: Mutex::new(state), tell: OnceLock::new(), update: Update::new(data) })
    }

    fn state(&self) -> MutexGuard<'_, Map<String, Value>> { self.state.lock().unwrap_or_else(PoisonError::into_inner) }

    fn change(&self, f: impl FnOnce(&mut Map<String, Value>)) {
        let mut s = self.state();
        f(&mut s);
        if let Err(e) = write(&self.file, Value::Object(s.clone()).to_string().as_bytes()) { log!("[desk] not kept: {e}"); }
    }

    /// The window is there, and hears.
    pub fn hears(&self, tell: Tell) { let _ = self.tell.set(tell); }

    pub fn tell(&self, w: Word) { if let Some(t) = self.tell.get() { t(w); } }

    pub fn on(&self, what: &str) -> bool {
        let first = SWITCHES.iter().any(|s| s.0 == what && s.1);
        self.state().get(what).map_or(first, yes)
    }

    pub fn way(&self) -> Way {
        // (one after the other: both lock)
        let proxy = self.state().get("proxy").and_then(|p| Proxy::read(str(p)));
        Way { proxy, v4: self.on("v4") }
    }

    /// Where saved files go: the folder that was chosen, else the system's for downloads.
    pub fn folder(&self) -> PathBuf {
        let chosen = self.state().get("folder").map(|f| PathBuf::from(str(f))).filter(|f| f.is_absolute() && f.is_dir());
        chosen.or_else(dirs::download_dir).or_else(dirs::home_dir).unwrap_or_default()
    }

    pub fn choose(&self, folder: &Path) {
        self.change(|s| { s.insert("folder".into(), folder.to_string_lossy().into()); });
        self.tell(Word::Page(json!({ "folder": folder.to_string_lossy() })));
    }

    /// /api/p/desk
    pub fn said(&self) -> Value {
        let mut out = json!({
            "folder": self.folder().to_string_lossy(), "proxy": self.state().get("proxy").cloned().unwrap_or_else(|| "".into()),
            "again": self.way() != crate::net::way(), "updated": self.update.said(),
            "remind": self.state().get("remind").map(|r| list(r).iter().map(|x| x["id"].clone()).collect::<Vec<_>>()).unwrap_or_default(),
        });
        for (k, _) in SWITCHES { out[k] = self.on(k).into(); }
        out
    }

    /// What of `/api/p/desk/…` is asked for. None: nothing of that name.
    pub async fn post(self: &Arc<Self>, what: &str, b: &Value, youtube: &YouTube) -> Option<(u16, Value)> {
        match what {
            "desk" => {
                if let Some(p) = b["proxy"].as_str() {
                    let p = if p.trim().is_empty() { String::new() } else {
                        let Some(p) = Proxy::read(p) else { return Some(no("That is not a proxy address. It looks like http://host:port or socks5://host:port")) };
                        p.said()
                    };
                    self.change(|s| { s.insert("proxy".into(), p.into()); });
                }
                for (k, _) in SWITCHES {
                    let Some(on) = b[k].as_bool() else { continue };
                    self.change(|s| { s.insert(k.into(), on.into()); });
                    if k == "tray" { self.tell(Word::Tray(on)); }
                }
            }
            "desk/folder" => self.tell(Word::Folder),
            "desk/again" => self.tell(Word::Again(true)),
            "desk/update" => {
                if str(&b["go"]) == "install" {
                    match self.update.install().await { Ok(starts_itself) => self.tell(Word::Again(!starts_itself)), Err(e) => return Some((502, json!({ "error": e }))) }
                } else {
                    self.look(true).await;
                }
            }
            "desk/remind" => return Some(self.remind(b, youtube).await),
            _ => return None,
        }
        Some((200, self.said()))
    }

    // ------------------------------------------------------------------ what it says by itself

    /// The videos the followed channels have put out since the last look.
    pub fn news(&self, new: Vec<Value>) {
        if new.is_empty() || !self.on("news") { return; }
        self.tell(Word::Page(json!({ "news": new })));
    }

    /// {id, on}: a stream or premiere is waited for, or no longer.
    async fn remind(&self, b: &Value, youtube: &YouTube) -> (u16, Value) {
        let id = str(&b["id"]);
        if !is_video(id) { return no("Bad request"); }
        let mut new = None;
        if yes(&b["on"]) {
            let Some((at, title, author)) = youtube.begins(id).await.filter(|x| x.0 > now()) else { return no("YouTube doesn't say when this one begins") };
            new = Some(json!({ "id": id, "at": at, "title": text(&title.into(), 300), "author": text(&author.into(), 200) }));
        }
        self.keep(id, new);
        (200, self.said())
    }

    fn keep(&self, id: &str, new: Option<Value>) {
        self.change(|s| {
            let mut all: Vec<Value> = s.get("remind").map(|r| list(r).to_vec()).unwrap_or_default();
            all.retain(|x| str(&x["id"]) != id);
            all.extend(new);
            let over = all.len().saturating_sub(WAITED);
            all.drain(..over);
            s.insert("remind".into(), all.into());
        });
    }

    /// Says when one that is waited for begins. Asked once more just before: they are often put off.
    async fn due(&self, youtube: &YouTube) {
        let due: Vec<Value> = self.state().get("remind").map(|r| list(r).iter().filter(|x| whole(&x["at"]) - BEFORE <= now()).cloned().collect()).unwrap_or_default();
        for mut x in due {
            let id = str(&x["id"]).to_owned();
            // (long over: the computer was off)
            if now() - whole(&x["at"]) > 3 * 3600 { self.keep(&id, None); continue; }
            if let Some((at, ..)) = youtube.begins(&id).await && at - BEFORE > now() + 60 {
                x["at"] = at.into();
                self.keep(&id, Some(x));
                continue;
            }
            self.keep(&id, None);
            self.tell(Word::Page(json!({ "soon": x })));
        }
    }

    /// Whether there is a newer TubeHaus. `asked`: by the person, who wants to hear either way.
    async fn look(&self, asked: bool) {
        self.update.look(asked).await;
        self.tell(Word::Page(json!({ "updated": self.update.said() })));
    }

    pub async fn run(self: Arc<Self>, youtube: Arc<YouTube>) {
        let me = self.clone();
        tokio::spawn(async move {
            tokio::time::sleep(Duration::from_secs(120)).await;
            loop {
                if me.on("update") { me.look(false).await; }
                tokio::time::sleep(Duration::from_secs(86_400)).await;
            }
        });
        tokio::time::sleep(Duration::from_secs(15)).await;
        loop {
            self.due(&youtube).await;
            tokio::time::sleep(Duration::from_secs(20)).await;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn desk(name: &str) -> (Arc<Desk>, PathBuf) {
        let at = std::env::temp_dir().join(format!("tubehaus-desk-{name}-{}", std::process::id()));
        std::fs::create_dir_all(&at).unwrap();
        (Desk::open(&at), at)
    }

    #[test]
    fn switches_are_kept() {
        let (d, at) = desk("switches");
        assert!(d.on("update") && !d.on("tray"));
        d.change(|s| { s.insert("tray".into(), true.into()); s.insert("proxy".into(), "socks5://a:1".into()); });
        let d = Desk::open(&at);
        assert!(d.on("tray") && d.way().proxy.is_some_and(|p| p.socks));
        std::fs::remove_dir_all(at).unwrap();
    }

    #[test]
    fn one_is_waited_for_once() {
        let (d, at) = desk("remind");
        for t in [5, 7] { d.keep("dQw4w9WgXcQ", Some(json!({ "id": "dQw4w9WgXcQ", "at": t }))); }
        assert_eq!(d.said()["remind"], json!(["dQw4w9WgXcQ"]));
        d.keep("dQw4w9WgXcQ", None);
        assert_eq!(d.said()["remind"], json!([]));
        std::fs::remove_dir_all(at).unwrap();
    }
}
