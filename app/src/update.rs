//! A newer TubeHaus: looked for among the releases on GitHub once a day, fetched and put in place when the person says so.
//! What is fetched has to be the file GitHub lists, to the last byte.
use std::path::{Path, PathBuf};
use std::process::Command;
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use std::time::Duration;

use futures_util::StreamExt;
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use tokio::io::AsyncWriteExt;

use crate::log::log;
use crate::youtube::tree::{list, str};

const LIST: &str = "https://api.github.com/repos/biolend83/tubehaus/releases?per_page=30";
const FILES: &str = "https://github.com/biolend83/tubehaus/releases/download/";
const PAGE: &str = "https://github.com/biolend83/tubehaus/releases/tag/";
/// The apps' releases; the server's are called v….
const TAG: &str = "app-v";
const VERSION: &str = env!("CARGO_PKG_VERSION");

/// How this one was put here, and so how a newer one is.
#[derive(Clone, Debug, PartialEq, Eq)]
enum Way {
    /// Windows' setup
    Setup,
    /// TubeHaus.app
    App(PathBuf),
    /// Linux: a folder that was unpacked
    Folder(PathBuf),
    /// by something else (a package, a folder on Windows whose files are in use): only its page is shown
    Page,
}

impl Way {
    fn find() -> Self {
        let Some(exe) = std::env::current_exe().ok() else { return Self::Page };
        let Some(folder) = exe.parent() else { return Self::Page };
        if cfg!(windows) { return if folder.join("unins000.exe").is_file() { Self::Setup } else { Self::Page }; }
        if cfg!(target_os = "macos") {
            return exe.ancestors().find(|p| p.extension().is_some_and(|e| e == "app")).filter(|p| p.parent().is_some_and(may_write)).map_or(Self::Page, |p| Self::App(p.to_path_buf()));
        }
        if folder.join("js/sabr-lite.js").is_file() && may_write(folder) { Self::Folder(folder.to_path_buf()) } else { Self::Page }
    }

    fn file(&self) -> Option<String> {
        let chip = if cfg!(target_arch = "aarch64") { "arm64" } else { "x64" };
        match self { Self::Setup => Some(format!("-win-{chip}-setup.exe")), Self::App(_) => Some(format!("-mac-{chip}.zip")), Self::Folder(_) => Some(format!("-linux-{chip}.tar.gz")), Self::Page => None }
    }
}

fn may_write(folder: &Path) -> bool {
    let at = folder.join(".tubehaus-may-write");
    let may = std::fs::write(&at, b"").is_ok();
    let _ = std::fs::remove_file(at);
    may
}

#[derive(Clone, Debug, PartialEq, Eq)]
struct New { version: String, url: String, sha: String, size: u64 }

#[derive(Default)]
struct State { new: Option<New>, looked: bool, got: u64, busy: bool }

pub struct Update { folder: PathBuf, way: Way, state: Mutex<State> }

/// To compare two: the numbers, and a finished one comes after its own tries (4.0.0-dev).
fn rank(v: &str) -> Option<([u32; 3], bool)> {
    let (n, more) = v.split_once('-').map_or((v, None), |(n, m)| (n, Some(m)));
    let n: Vec<u32> = n.split('.').map(|x| x.parse().ok()).collect::<Option<_>>()?;
    Some((<[u32; 3]>::try_from(n).ok()?, more.is_none()))
}

/// The newest release that is newer than `mine`, with this computer's file of it, if it has one. (app/install.mjs names
/// them; the releases hold the older desktop app's files too.)
fn newest(all: &Value, mine: &str, file: Option<&str>) -> Option<New> {
    let mine = rank(mine)?;
    let best = list(all).iter().filter(|r| r["draft"] != true && r["prerelease"] != true)
        .filter_map(|r| { let v = str(&r["tag_name"]).strip_prefix(TAG)?; Some((rank(v).filter(|k| *k > mine && k.1)?, v, r)) }).max_by_key(|x| x.0)?;
    let a = file.and_then(|f| list(&best.2["assets"]).iter().find(|a| str(&a["name"]) == format!("TubeHaus-desktop-{}{f}", best.1))).filter(|a| str(&a["browser_download_url"]).starts_with(FILES));
    let sha = a.and_then(|a| str(&a["digest"]).strip_prefix("sha256:")).filter(|s| s.len() == 64).unwrap_or("").to_lowercase();
    // (without its sum it can't be told from another: its page, then)
    let url = a.filter(|_| !sha.is_empty()).map_or("", |a| str(&a["browser_download_url"]));
    Some(New { version: best.1.to_owned(), url: url.to_owned(), sha, size: a.and_then(|a| a["size"].as_u64()).unwrap_or(0) })
}

impl Update {
    pub fn new(data: &Path) -> Arc<Self> { Arc::new(Self { folder: data.join("update"), way: Way::find(), state: Mutex::default() }) }

    fn state(&self) -> MutexGuard<'_, State> { self.state.lock().unwrap_or_else(PoisonError::into_inner) }

    /// {mine, new, page, can, pct, looked}
    pub fn said(&self) -> Value {
        let s = self.state();
        let pct = s.busy.then(|| s.new.as_ref().map_or(0, |n| (s.got * 100).checked_div(n.size).unwrap_or(0).min(100)));
        json!({
            "mine": VERSION, "new": s.new.as_ref().map(|n| &n.version), "page": s.new.as_ref().map(|n| format!("{PAGE}{TAG}{}", n.version)),
            "can": s.new.as_ref().is_some_and(|n| !n.url.is_empty()), "pct": pct, "looked": s.looked,
        })
    }

    pub async fn look(&self, asked: bool) {
        if self.state().busy { return; }
        let ask = async {
            let r = crate::net::client().build()?.get(LIST).header("User-Agent", "TubeHaus").header("Accept", "application/vnd.github+json").timeout(Duration::from_secs(20)).send().await?;
            r.error_for_status()?.bytes().await
        };
        let all: Value = match ask.await {
            Ok(b) => serde_json::from_slice(&b).unwrap_or_default(),
            Err(e) => { log!("[update] {}", e.without_url()); if asked { self.state().looked = false; } return; }
        };
        let mut s = self.state();
        s.looked = all.is_array();
        s.new = newest(&all, VERSION, self.way.file().as_deref());
    }

    /// Fetches it and puts it in place. true: what was started starts TubeHaus itself.
    pub async fn install(self: &Arc<Self>) -> Result<bool, String> {
        let new = {
            let mut s = self.state();
            if s.busy { return Err("It is being fetched already".into()); }
            let n = s.new.clone().filter(|n| !n.url.is_empty()).ok_or("There is nothing to install")?;
            (s.busy, s.got) = (true, 0);
            n
        };
        let r = async {
            let file = self.fetch(&new).await?;
            let me = self.clone();
            tokio::task::spawn_blocking(move || me.put(&file)).await.map_err(|e| e.to_string())?
        }.await;
        self.state().busy = false;
        if let Err(e) = &r { log!("[update] {}: {e}", new.version); }
        r
    }

    async fn fetch(&self, new: &New) -> Result<PathBuf, String> {
        let name = new.url.rsplit('/').next().filter(|n| n.bytes().all(|b| b.is_ascii_alphanumeric() || b"._-".contains(&b)) && !n.starts_with('.')).ok_or("A strange file name")?;
        // (this folder holds nothing else)
        let _ = tokio::fs::remove_dir_all(&self.folder).await;
        tokio::fs::create_dir_all(&self.folder).await.map_err(|e| e.to_string())?;
        let at = self.folder.join(name);
        let r = crate::net::client().build().map_err(|e| e.to_string())?.get(&new.url).header("User-Agent", "TubeHaus").send().await.and_then(reqwest::Response::error_for_status).map_err(|e| e.without_url().to_string())?;
        let (mut all, mut sum, mut file) = (r.bytes_stream(), Sha256::new(), tokio::fs::File::create(&at).await.map_err(|e| e.to_string())?);
        while let Some(b) = tokio::time::timeout(Duration::from_secs(60), all.next()).await.map_err(|_| "GitHub stopped sending")? {
            let b = b.map_err(|e| e.without_url().to_string())?;
            sum.update(&b);
            file.write_all(&b).await.map_err(|e| e.to_string())?;
            self.state().got += b.len() as u64;
        }
        file.sync_all().await.map_err(|e| e.to_string())?;
        drop(file);
        let sum: String = sum.finalize().iter().map(|b| format!("{b:02x}")).collect();
        if sum != new.sha {
            let _ = tokio::fs::remove_file(&at).await;
            return Err("The file that came is not the one that was published".into());
        }
        Ok(at)
    }

    fn put(&self, file: &Path) -> Result<bool, String> {
        let run = |c: &mut Command| match c.status() { Ok(s) if s.success() => Ok(()), Ok(s) => Err(format!("unpacking failed ({s})")), Err(e) => Err(e.to_string()) };
        let said = |e: std::io::Error| e.to_string();
        match &self.way {
            Way::Setup => {
                // (it waits for this window to be gone, and opens the new one)
                Command::new(file).args(["/VERYSILENT", "/SUPPRESSMSGBOXES", "/NORESTART", "/CLOSEAPPLICATIONS", "/UPDATE=1"]).spawn().map_err(said)?;
                Ok(true)
            }
            Way::App(app) => {
                let beside = app.parent().ok_or("no folder")?;
                let (new, old) = (beside.join(".TubeHaus-new"), beside.join(".TubeHaus-old.app"));
                let _ = std::fs::remove_dir_all(&new);
                run(Command::new("/usr/bin/ditto").args(["-x", "-k"]).arg(file).arg(&new))?;
                let fresh = new.join("TubeHaus.app");
                if !fresh.join("Contents/MacOS/tubehaus").is_file() { let _ = std::fs::remove_dir_all(&new); return Err("There is no TubeHaus in it".into()); }
                let _ = std::fs::remove_dir_all(&old);
                std::fs::rename(app, &old).map_err(said)?;
                if let Err(e) = std::fs::rename(&fresh, app) { let _ = std::fs::rename(&old, app); return Err(e.to_string()); }
                for d in [&new, &old] { let _ = std::fs::remove_dir_all(d); }
                Ok(false)
            }
            Way::Folder(at) => {
                let new = self.folder.join("new");
                std::fs::create_dir_all(&new).map_err(said)?;
                run(Command::new("tar").arg("-xzf").arg(file).arg("-C").arg(&new))?;
                let fresh = new.join("TubeHaus");
                if !fresh.join("tubehaus").is_file() { return Err("There is no TubeHaus in it".into()); }
                // over the files there, and nothing else in that folder is touched: it may hold the person's own
                run(Command::new("cp").args(["-a", "--remove-destination"]).arg(fresh.join(".")).arg(at))?;
                let _ = std::fs::remove_dir_all(&self.folder);
                Ok(false)
            }
            Way::Page => Err("This one is updated the way it was installed".into()),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn versions_in_order() {
        assert!(rank("4.0.1") > rank("4.0.0") && rank("4.0.0") > rank("4.0.0-dev") && rank("4.0.0-dev") > rank("3.9.12") && rank("4.10.0") > rank("4.9.0"));
        assert_eq!((rank("4.0"), rank("x"), rank("4.0.0.1")), (None, None, None));
    }

    #[test]
    fn the_newest_that_has_a_file_for_this_computer() {
        let sha = "a".repeat(64);
        let file = |v: &str, sha: &str| json!({ "name": format!("TubeHaus-desktop-{v}-win-x64-setup.exe"), "size": 5, "digest": format!("sha256:{sha}"), "browser_download_url": format!("{FILES}app-v{v}/TubeHaus-desktop-{v}-win-x64-setup.exe") });
        let older = json!({ "name": "TubeHaus-4.0.1-win-x64-setup.exe", "size": 9, "digest": format!("sha256:{sha}"), "browser_download_url": format!("{FILES}app-v4.0.1/TubeHaus-4.0.1-win-x64-setup.exe") });
        let all = json!([
            { "tag_name": "v9.9.9", "assets": [] }, { "tag_name": "app-v5.0.0", "prerelease": true, "assets": [] },
            { "tag_name": "app-v4.0.1", "assets": [older, file("4.0.1", &sha)] }, { "tag_name": "app-v4.0.0", "assets": [file("4.0.0", &sha)] },
        ]);
        let end = Some("-win-x64-setup.exe");
        let n = newest(&all, "4.0.0-dev", end).unwrap();
        assert_eq!((n.version.as_str(), n.sha.as_str(), n.size), ("4.0.1", sha.as_str(), 5));
        assert_eq!(newest(&all, "4.0.1", end), None);
        assert_eq!(newest(&all, "4.0.0", None).unwrap().url, "");
        // one without its sum isn't fetched
        assert_eq!(newest(&json!([{ "tag_name": "app-v4.0.1", "assets": [file("4.0.1", "")] }]), "4.0.0", end).unwrap().url, "");
    }
}
