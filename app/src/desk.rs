//! What only an app on a computer has: where files are saved, whether it stays beside the clock when its window is
//! closed, a TubeHaus server of one's own, the way out, what it says by itself (new videos, a stream about to begin), and its own updates. Kept in
//! desk.json; the page's part is web/y/desktop.js.
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, MutexGuard, OnceLock, PoisonError};
use std::time::Duration;

use serde_json::{Map, Value, json};

use crate::library::{read, text, whole, write, yes};
use crate::log::log;
use crate::net::{Proxy, Way, near};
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
    /// the window's first page once more: this computer's, or the person's own server's
    Enter,
    /// started anew; false: it ends, and something else starts it
    Again(bool),
}

/// The switches, and how they are at first.
const SWITCHES: [(&str, bool); 4] = [("tray", false), ("v4", false), ("news", false), ("update", true)];
/// Streams and premieres waited for, at most.
const WAITED: usize = 100;
/// Told this long before it begins.
const BEFORE: i64 = 60;

const NO_ANSWER: &str = "No TubeHaus server answered there. Check the address, and its certificate if it is https";

type Tell = Box<dyn Fn(Word) + Send + Sync>;

pub struct Desk {
    file: PathBuf,
    state: Mutex<Map<String, Value>>,
    tell: OnceLock<Tell>,
    pub update: Arc<Update>,
}

/// A server's address as people write it: `tube.example.com`, `192.168.0.5:3010`, or all of it. Only its origin is kept.
pub fn server(s: &str) -> Option<url::Url> {
    let s = s.trim();
    let whole = if s.contains("://") { s.to_owned() } else {
        let host = url::Url::parse(&format!("http://{s}")).ok()?.host_str()?.to_owned();
        format!("{}://{s}", if near(&host) { "http" } else { "https" })
    };
    let u = url::Url::parse(&whole).ok()?;
    (matches!(u.scheme(), "http" | "https") && u.username().is_empty() && u.password().is_none() && u.host_str().is_some_and(|h| !h.is_empty())).then_some(u)
}

fn origin(u: &url::Url) -> String { u.origin().ascii_serialization() }

/// Asks a server whether it is there. Its address, after what it leads to (http to https). Err: nothing there, or something else.
async fn there(u: &url::Url) -> Result<String, &'static str> {
    let c = if near(u.host_str().unwrap_or_default()) { reqwest::Client::builder().no_proxy() } else { crate::net::client() };
    let c = c.timeout(Duration::from_secs(6)).build().map_err(|_| NO_ANSWER)?;
    let r = c.get(format!("{}/api/p/health", origin(u))).send().await.map_err(|_| NO_ANSWER)?;
    // (a login in front of it: the window shows that)
    if matches!(r.status().as_u16(), 401 | 403) { return Ok(origin(u)); }
    let at = origin(r.url());
    let b: Value = r.bytes().await.ok().and_then(|b| serde_json::from_slice(&b).ok()).unwrap_or_default();
    // (one that only streams for another says whose it is)
    if b["ok"].is_boolean() && b.get("worker").is_some_and(Value::is_null) { Ok(at) } else { Err(NO_ANSWER) }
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

    /// The person's own server, while the window is to show that one.
    pub fn away(&self) -> Option<url::Url> {
        let s = self.state();
        if s.get("away").is_some_and(yes) { s.get("server").and_then(|a| server(str(a))) } else { None }
    }

    /// Where the window goes first, for a page of this app. A server that doesn't answer isn't waited for: this computer
    /// does it alone, and says so (web/y/desktop.js).
    pub async fn enter(&self, page: &str) -> String {
        let Some(u) = self.away() else { return page.to_owned() };
        match there(&u).await {
            Ok(_) => format!("{}{page}", origin(&u)),
            Err(e) => { log!("[server] {e}"); format!("{page}#noserver") }
        }
    }

    /// Back to this computer. The address is kept, for another time.
    pub fn home(&self) {
        self.change(|s| { s.insert("away".into(), false.into()); });
        self.tell(Word::Enter);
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
            "server": self.state().get("server").cloned().unwrap_or_else(|| "".into()),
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
            "desk/server" => {
                let Some(u) = server(str(&b["address"])) else { return Some(no("That doesn't look like a web address")) };
                match there(&u).await {
                    Ok(at) => self.change(|s| { s.insert("server".into(), at.into()); s.insert("away".into(), true.into()); }),
                    Err(e) => return Some((502, json!({ "error": e }))),
                }
                self.tell(Word::Enter);
            }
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
    fn a_server_as_people_write_it() {
        let of = |s: &str| server(s).map(|u| origin(&u));
        assert_eq!(of("tube.example.com").as_deref(), Some("https://tube.example.com"));
        assert_eq!(of(" 192.168.0.5:3010 ").as_deref(), Some("http://192.168.0.5:3010"));
        assert_eq!(of("nas:3010/watch?v=x").as_deref(), Some("http://nas:3010"));
        assert_eq!(of("http://tube.example.com/").as_deref(), Some("http://tube.example.com"));
        for bad in ["", "   ", "ftp://nas", "javascript:alert(1)", "https://me:pw@nas", "http://"] { assert_eq!(of(bad), None, "{bad}"); }
    }

    #[test]
    fn the_server_is_kept_when_left() {
        let (d, at) = desk("server");
        assert!(d.away().is_none());
        d.change(|s| { s.insert("server".into(), "http://nas:3010".into()); s.insert("away".into(), true.into()); });
        assert_eq!(d.away().map(|u| origin(&u)).as_deref(), Some("http://nas:3010"));
        d.home();
        assert!(d.away().is_none());
        assert_eq!(d.said()["server"], json!("http://nas:3010"));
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
