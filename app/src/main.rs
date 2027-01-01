//! TubeHaus for the desktop: the engine behind the window. The window itself, its pages and its player are window/.
#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]
// (a video's answer is one long json!)
#![recursion_limit = "512"]

mod crew;
mod deliver;
mod desk;
mod disk;
mod index;
mod library;
mod live;
mod log;
mod music;
mod net;
mod own;
mod pictures;
mod pipe;
mod place;
mod rooms;
mod sabr;
mod save;
mod say;
mod serve;
mod taste;
mod token;
mod track;
mod update;
mod youtube;

use std::net::{Ipv4Addr, TcpListener};
use std::path::PathBuf;
use std::sync::{Arc, LazyLock};
use std::time::Duration;

use tubehaus_window::{Order, order};

use desk::Word;

/// One program for one library: two would write over each other. The file stays locked while this one runs; None: another
/// does, and has been told what was asked for.
fn only_one(data: &std::path::Path, asked: Option<&str>) -> std::io::Result<Option<std::fs::File>> {
    let f = std::fs::File::options().create(true).truncate(false).write(true).open(data.join("lock"))?;
    // (started by one that is about to end: that takes a moment)
    let mut wait = if std::env::var_os(AGAIN).is_some() { 50 } else { 0 };
    let locked = loop {
        match f.try_lock() {
            Err(std::fs::TryLockError::WouldBlock) if wait > 0 => { wait -= 1; std::thread::sleep(Duration::from_millis(100)); }
            r => break r,
        }
    };
    match locked {
        Ok(()) => { let _ = std::fs::remove_file(data.join("open.txt")); Ok(Some(f)) }
        Err(std::fs::TryLockError::WouldBlock) => {
            std::fs::write(data.join("open.new"), asked.unwrap_or_default())?;
            std::fs::rename(data.join("open.new"), data.join("open.txt"))?;
            Ok(None)
        }
        Err(std::fs::TryLockError::Error(e)) => Err(e),
    }
}

/// Set for a program that takes the place of this one.
const AGAIN: &str = "TUBEHAUS_AGAIN";

/// This program. (Asked at the start: after an update Linux names the file that was replaced.)
static ME: LazyLock<std::io::Result<PathBuf>> = LazyLock::new(std::env::current_exe);

/// A new window in the place of this one: an update is in, or something changed that is only read at the start.
fn anew() {
    let started = match &*ME { Ok(p) => std::process::Command::new(p).env(AGAIN, "1").spawn().map_err(|e| e.to_string()), Err(e) => Err(e.to_string()) };
    if let Err(e) = started { log::log!("[window] not started again: {e}"); }
}

/// Hears of the others.
async fn started_again(data: PathBuf) {
    let at = data.join("open.txt");
    loop {
        tokio::time::sleep(Duration::from_millis(400)).await;
        let Ok(s) = tokio::fs::read_to_string(&at).await else { continue };
        let _ = tokio::fs::remove_file(&at).await;
        // (read as a link once more: a file is only a file)
        order(Order::Open(link([String::new(), s].into_iter()).unwrap_or_default()));
    }
}

fn key() -> String {
    // two of std's keys, each seeded by the system
    use std::hash::{BuildHasher, Hasher};
    (0..4).map(|_| format!("{:016x}", std::collections::hash_map::RandomState::new().build_hasher().finish())).collect()
}

/// The same port every time it is free.
fn listen(data: &std::path::Path) -> std::io::Result<TcpListener> {
    let kept = data.join("port.txt");
    let last = std::fs::read_to_string(&kept).ok().and_then(|s| s.trim().parse::<u16>().ok());
    let on = last.and_then(|p| TcpListener::bind((Ipv4Addr::LOCALHOST, p)).ok()).map_or_else(|| TcpListener::bind((Ipv4Addr::LOCALHOST, 0)), Ok)?;
    std::fs::write(kept, on.local_addr()?.port().to_string())?;
    Ok(on)
}

/// What is to be opened: a video (tubehaus://, and YouTube's own links), or TubeHaus Music by itself (its shortcut's --music)
fn link(args: impl Iterator<Item = String>) -> Option<String> {
    let id_at = |s: &str| {
        let id: String = s.chars().take_while(|c| c.is_ascii_alphanumeric() || "-_".contains(*c)).collect();
        (id.len() == 11).then(|| format!("/watch?v={id}"))
    };
    args.skip(1).find_map(|a| if matches!(a.trim_end_matches('/'), "--music" | "/music" | "tubehaus:music" | "tubehaus://music") { Some("/music".to_owned()) } else { ["?v=", "&v=", "youtu.be/", "/shorts/", "tubehaus://", "tubehaus:"].iter().find_map(|m| a.split_once(m).and_then(|(_, r)| id_at(r))) })
}

fn main() -> Result<(), Box<dyn std::error::Error>> {
    let place = place::Place::find();
    std::fs::create_dir_all(place.data.join("library"))?;
    let asked = link(std::env::args());
    let Some(_only) = only_one(&place.data, asked.as_deref())? else { return Ok(()) };
    log::open(&place.data.join("log.txt"));
    LazyLock::force(&ME);
    let key = key();
    let on = listen(&place.data)?;
    let port = on.local_addr()?.port();
    let desk = desk::Desk::open(&place.data);
    let way = desk.way();
    net::set(way.clone());
    let deliver = deliver::Deliver::new(&place);
    let pipe = pipe::Pipe::new();
    let youtube = Arc::new(youtube::YouTube::new(deliver.clone(), pipe.clone(), &place));
    let own = own::Own::new(&place, deliver.clone(), pipe.clone(), youtube.clone(), desk.clone());
    let server = Arc::new(serve::Server::new(place.data.clone(), key.clone(), port, deliver.clone(), pipe, youtube, own.clone()));
    let rt = tokio::runtime::Builder::new_multi_thread().worker_threads(3).enable_all().build()?;
    rt.spawn(deliver.run());
    rt.spawn(own.run());
    rt.spawn(server.run(on));
    rt.spawn(started_again(place.data.clone()));
    desk.hears(Box::new(|w| order(match w { Word::Said(v) => Order::Said(v), Word::Tray(on) => Order::Tray(on), Word::Again(by_me) => Order::End(by_me) })));

    // (started with the computer: beside the clock, where there is an icon to open it with)
    let hidden = desk.on("tray") && std::env::args().any(|a| a == "--tray");
    let _ = tubehaus_window::engine::LOG.set(log::write);
    let start = tubehaus_window::engine::Start { origin: format!("http://127.0.0.1:{port}"), key, data: place.data, proxy: way.proxy.map(|p| p.said()), video: asked };
    let ended = tubehaus_window::run(start, hidden);
    rt.shutdown_timeout(Duration::from_secs(1));
    if ended.map_err(|e| { log::log!("[window] {e}"); e })? { anew(); }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::link;

    #[test]
    fn links_to_a_video_open_it() {
        let go = |s: &str| link(["tubehaus", s].into_iter().map(str::to_owned));
        for s in ["https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=5", "https://youtu.be/dQw4w9WgXcQ?si=x", "tubehaus://dQw4w9WgXcQ", "https://youtube.com/shorts/dQw4w9WgXcQ"] {
            assert_eq!(go(s).as_deref(), Some("/watch?v=dQw4w9WgXcQ"), "{s}");
        }
        for s in ["--music", "/music", "tubehaus://music", "tubehaus://music/"] { assert_eq!(go(s).as_deref(), Some("/music"), "{s}"); }
        assert_eq!(go("https://example.com/"), None);
        assert_eq!(go("tubehaus://nope"), None);
    }
}
