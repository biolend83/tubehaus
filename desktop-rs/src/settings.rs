//! The desktop app's own settings, a small JSON file in the user's config folder.

use serde::{Deserialize, Serialize};
use std::path::PathBuf;

#[derive(Serialize, Deserialize, Clone, Debug)]
#[serde(default)]
pub struct Settings {
    pub lang: Option<String>,
    pub region: Option<String>,
    pub max_height: i32,
    /// play HDR versions (tone mapped by thplay for an ordinary screen)
    pub hdr: bool,
}

impl Default for Settings {
    fn default() -> Self { Settings { lang: None, region: None, max_height: 1080, hdr: false } }
}

fn path() -> PathBuf {
    let base = if cfg!(windows) { std::env::var_os("APPDATA").map(PathBuf::from) }
        else if cfg!(target_os = "macos") { std::env::var_os("HOME").map(|h| PathBuf::from(h).join("Library/Application Support")) }
        else { std::env::var_os("XDG_CONFIG_HOME").map(PathBuf::from).or_else(|| std::env::var_os("HOME").map(|h| PathBuf::from(h).join(".config"))) };
    base.unwrap_or_else(|| ".".into()).join("TubeHaus").join("desktop.json")
}

pub fn load() -> Settings {
    std::fs::read(path()).ok().and_then(|b| serde_json::from_slice(&b).ok()).unwrap_or_default()
}

/// changes and saves at once: written beside, then renamed over, so a crash never leaves half a file
pub fn update(f: impl FnOnce(&mut Settings)) {
    let mut s = load();
    f(&mut s);
    let p = path();
    if let Some(dir) = p.parent() { let _ = std::fs::create_dir_all(dir); }
    let tmp = p.with_extension("json.new");
    if std::fs::write(&tmp, serde_json::to_vec_pretty(&s).unwrap_or_default()).is_ok() {
        let _ = std::fs::rename(&tmp, &p);
    }
}
