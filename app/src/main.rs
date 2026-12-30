//! TubeHaus for the desktop: a window (the browser engine the system has) around the web app, and the engine behind it.
#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]
// (a video's answer is one long json!)
#![recursion_limit = "512"]

mod crew;
mod deliver;
mod desk;
mod disk;
#[cfg(target_os = "linux")]
mod graphics;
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
mod tray;
mod update;
mod youtube;

use std::net::{Ipv4Addr, TcpListener};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, LazyLock};
use std::time::{Duration, Instant};

use tao::dpi::{LogicalSize, PhysicalPosition, PhysicalSize};
use tao::event::{Event, WindowEvent};
use tao::event_loop::{ControlFlow, EventLoopBuilder};
use tao::window::{Fullscreen, ResizeDirection, Window, WindowBuilder};
use wry::{NewWindowResponse, PermissionKind, PermissionResponse, WebContext, WebViewBuilder};

use desk::Word;

enum Say {
    /// the page's own buttons and edges (desk.js)
    Window(String),
    Title(String),
    /// started once more: this window comes to the front, with the video that was asked for
    Open(String),
    /// the page's process ended by itself; true: the whole browser engine did
    Broken(bool),
    /// from the engine: what an app does beside its pages
    Desk(Word),
    /// a line of the menu beside the clock
    Tray(String),
}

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

/// A new window in the place of this one: the browser engine is gone, or something it can only be told at its start changed.
fn anew() {
    let started = match &*ME { Ok(p) => std::process::Command::new(p).env(AGAIN, "1").spawn().map_err(|e| e.to_string()), Err(e) => Err(e.to_string()) };
    if let Err(e) = started { log::log!("[window] not started again: {e}"); }
}

/// A Mac takes copy, paste and quit from the bar at the top: without these lines the keys do nothing.
#[cfg(target_os = "macos")]
fn bar() -> tray_icon::menu::Result<tray_icon::menu::Menu> {
    use tray_icon::menu::{Menu, PredefinedMenuItem as P, Submenu};
    let app = Submenu::with_items("TubeHaus", true, &[&P::hide(None), &P::hide_others(None), &P::show_all(None), &P::separator(), &P::quit(None)])?;
    let edit = Submenu::with_items("Edit", true, &[&P::undo(None), &P::redo(None), &P::separator(), &P::cut(None), &P::copy(None), &P::paste(None), &P::select_all(None)])?;
    let window = Submenu::with_items("Window", true, &[&P::minimize(None), &P::fullscreen(None)])?;
    let bar = Menu::with_items(&[&app, &edit, &window])?;
    bar.init_for_nsapp();
    Ok(bar)
}

/// A word beside the clock on a Mac, whose engine has no notifications for a page. (Its words are given apart from the
/// script: they are other people's titles.)
#[cfg(target_os = "macos")]
fn note(title: &str, text: &str) {
    let script = ["on run argv", "display notification (item 2 of argv) with title (item 1 of argv)", "end run"];
    let mut c = std::process::Command::new("/usr/bin/osascript");
    for s in script { c.args(["-e", s]); }
    if let Err(e) = c.arg("--").arg(title).arg(text).spawn() { log::log!("[note] {e}"); }
}

/// The icon beside the clock. (On Linux the library for it may be missing, which it says by falling over.)
fn icon(words: &[String], tell: &tao::event_loop::EventLoopProxy<Say>) -> Option<tray::Tray> {
    let tell = tell.clone();
    let made = std::panic::catch_unwind(std::panic::AssertUnwindSafe(move || tray::Tray::new(words, move |w| { let _ = tell.send_event(Say::Tray(w.to_owned())); })));
    match made {
        Ok(Ok(t)) => Some(t),
        Ok(Err(e)) => { log::log!("[tray] {e}"); None }
        Err(_) => { log::log!("[tray] there is no place for it on this system"); None }
    }
}

/// The page lives in a process of its own. When that ends, the window stays as it was and answers nothing.
#[cfg(windows)]
fn watch(view: &wry::WebView, tell: tao::event_loop::EventLoopProxy<Say>) {
    use webview2_com::Microsoft::Web::WebView2::Win32 as w;
    use wry::WebViewExtWindows;
    let heard = webview2_com::ProcessFailedEventHandler::create(Box::new(move |_, e| {
        let mut kind = w::COREWEBVIEW2_PROCESS_FAILED_KIND::default();
        if let Some(e) = e { unsafe { e.ProcessFailedKind(&mut kind)?; } }
        // (the others it starts again by itself)
        match kind {
            w::COREWEBVIEW2_PROCESS_FAILED_KIND_BROWSER_PROCESS_EXITED => { let _ = tell.send_event(Say::Broken(true)); }
            w::COREWEBVIEW2_PROCESS_FAILED_KIND_RENDER_PROCESS_EXITED => { let _ = tell.send_event(Say::Broken(false)); }
            _ => log::log!("[window] a part of the browser engine failed ({})", kind.0),
        }
        Ok(())
    }));
    let mut token = 0;
    if let Err(e) = unsafe { view.webview().add_ProcessFailed(&heard, &mut token) } { log::log!("[window] {e}"); }
}

#[cfg(target_os = "linux")]
fn watch(view: &wry::WebView, tell: tao::event_loop::EventLoopProxy<Say>) {
    use webkit2gtk::WebViewExt;
    use wry::WebViewExtUnix;
    view.webview().connect_web_process_terminated(move |_, why| {
        log::log!("[window] {why:?}");
        let _ = tell.send_event(Say::Broken(false));
    });
}

/// Hears of the others.
async fn started_again(data: std::path::PathBuf, tell: tao::event_loop::EventLoopProxy<Say>) {
    let at = data.join("open.txt");
    loop {
        tokio::time::sleep(std::time::Duration::from_millis(400)).await;
        let Ok(s) = tokio::fs::read_to_string(&at).await else { continue };
        let _ = tokio::fs::remove_file(&at).await;
        if tell.send_event(Say::Open(s)).is_err() { return; }
    }
}

fn key() -> String {
    // two of std's keys, each seeded by the system
    use std::hash::{BuildHasher, Hasher};
    (0..4).map(|_| format!("{:016x}", std::collections::hash_map::RandomState::new().build_hasher().finish())).collect()
}

/// The same port every time it is free: what the page keeps in the browser belongs to its address.
fn listen(data: &std::path::Path) -> std::io::Result<TcpListener> {
    let kept = data.join("port.txt");
    let last = std::fs::read_to_string(&kept).ok().and_then(|s| s.trim().parse::<u16>().ok());
    let on = last.and_then(|p| TcpListener::bind((Ipv4Addr::LOCALHOST, p)).ok()).map_or_else(|| TcpListener::bind((Ipv4Addr::LOCALHOST, 0)), Ok)?;
    std::fs::write(kept, on.local_addr()?.port().to_string())?;
    Ok(on)
}

/// tubehaus://, and YouTube's own links
fn link(args: impl Iterator<Item = String>) -> Option<String> {
    let id_at = |s: &str| {
        let id: String = s.chars().take_while(|c| c.is_ascii_alphanumeric() || "-_".contains(*c)).collect();
        (id.len() == 11).then(|| format!("/watch?v={id}"))
    };
    args.skip(1).find_map(|a| ["?v=", "&v=", "youtu.be/", "/shorts/", "tubehaus://", "tubehaus:"].iter().find_map(|m| a.split_once(m).and_then(|(_, r)| id_at(r))))
}

/// The window's own script and look, for the pages of the person's server: those know nothing of this program. (Its own
/// pages have them already, from serve.rs.)
fn abroad(origin: &str) -> String {
    let look = include_str!("../desk/desk.css").replace("html.desk", "html.deskaway");
    format!("if (location.origin !== {} && /^https?:$/.test(location.protocol)) {{ window.deskAway = {};\n{}\n}}",
        serde_json::json!(origin), serde_json::json!(look), include_str!("../desk/desk.js"))
}

/// What a page that isn't this program's may ask of the window: only what its frame does.
fn frame(w: &str) -> bool {
    matches!(w, "min" | "max" | "drag" | "full" | "nofull" | "close" | "ready" | "here" | "n" | "s" | "e" | "w" | "ne" | "nw" | "se" | "sw") || w.starts_with("words\n")
}

fn outside(url: &str) {
    if !(url.starts_with("https://") || url.starts_with("http://")) || url.contains(['"', '\'', ' ', '\n']) {
        return;
    }
    let (p, a): (&str, &[&str]) = if cfg!(windows) { ("rundll32", &["url.dll,FileProtocolHandler"]) } else if cfg!(target_os = "macos") { ("open", &[]) } else { ("xdg-open", &[]) };
    let _ = std::process::Command::new(p).args(a).arg(url).spawn();
}

fn place_window(w: &Window, data: &std::path::Path) {
    let Some(v) = std::fs::read_to_string(data.join("place.txt")).ok().map(|s| s.split_whitespace().filter_map(|n| n.parse::<i32>().ok()).collect::<Vec<_>>()) else { return };
    let [x, y, wide, high, max] = v[..] else { return };
    let seen = w.available_monitors().any(|m| {
        let (p, s) = (m.position(), m.size());
        x + wide / 2 >= p.x && x + wide / 2 < p.x + s.width as i32 && y >= p.y - 8 && y < p.y + s.height as i32 - 60
    });
    if seen && wide > 300 && high > 200 {
        w.set_inner_size(PhysicalSize::new(wide as u32, high as u32));
        w.set_outer_position(PhysicalPosition::new(x, y));
    }
    w.set_maximized(max == 1);
}

fn main() -> Result<(), Box<dyn std::error::Error>> {
    let place = place::Place::find();
    std::fs::create_dir_all(place.data.join("library"))?;
    let asked = link(std::env::args());
    let Some(_only) = only_one(&place.data, asked.as_deref())? else { return Ok(()) };
    log::open(&place.data.join("log.txt"));
    LazyLock::force(&ME);
    #[cfg(windows)]
    if wry::webview_version().is_err() {
        rfd::MessageDialog::new().set_title("TubeHaus")
            .set_description("TubeHaus needs Microsoft Edge WebView2, which this computer doesn't have. Its download page opens now: install it, then start TubeHaus again.").show();
        outside("https://developer.microsoft.com/microsoft-edge/webview2/");
        return Ok(());
    }
    #[cfg(target_os = "linux")]
    let graphics = graphics::Graphics::choose(&place.data);
    let test = std::env::var_os("TUBEHAUS_TEST").is_some();       // beside the screen, for measuring while someone uses it
    let key = key();
    let on = listen(&place.data)?;
    let port = on.local_addr()?.port();
    let origin = format!("http://127.0.0.1:{port}");
    let desk = desk::Desk::open(&place.data);
    let way = desk.way();
    net::set(way.clone());
    let deliver = deliver::Deliver::new(&place);
    let pipe = pipe::Pipe::new();
    let youtube = Arc::new(youtube::YouTube::new(deliver.clone(), pipe.clone(), &place));
    let own = own::Own::new(&place, deliver.clone(), pipe.clone(), youtube.clone(), desk.clone());
    let server = Arc::new(serve::Server::new(place.files.clone(), place.data.clone(), key.clone(), port, deliver.clone(), pipe, youtube, own.clone()));
    let rt = tokio::runtime::Builder::new_multi_thread().worker_threads(3).enable_all().build()?;
    rt.spawn(deliver.run());
    rt.spawn(own.run());
    rt.spawn(server.run(on));

    let events = EventLoopBuilder::<Say>::with_user_event().build();
    rt.spawn(started_again(place.data.clone(), events.create_proxy()));
    // (behind a lock: whether it may be used from several threads at once differs from system to system)
    let words = std::sync::Mutex::new(events.create_proxy());
    desk.hears(Box::new(move |w| { let _ = words.lock().unwrap_or_else(std::sync::PoisonError::into_inner).send_event(Say::Desk(w)); }));
    let window = WindowBuilder::new()
        .with_title("TubeHaus")
        .with_decorations(false)
        .with_inner_size(LogicalSize::new(1400.0, 860.0))
        .with_min_inner_size(LogicalSize::new(480.0, 360.0))
        .with_background_color((15, 15, 15, 255))
        .with_visible(false);
    #[cfg(windows)]
    let window = {
        use tao::platform::windows::WindowBuilderExtWindows;
        window.with_undecorated_shadow(true).with_skip_taskbar(test)
    };
    let window = window.build(&events)?;
    if test {
        window.set_inner_size(PhysicalSize::new(1920, 1080));
        window.set_outer_position(PhysicalPosition::new(-6000, 0));
    } else {
        place_window(&window, &place.data);
    }

    let mut context = WebContext::new(Some(place.data.join("webview")));
    let (say, title) = (events.create_proxy(), events.create_proxy());
    let (mine, here) = (origin.clone(), origin.clone());
    // whether the window shows the person's own server
    let out = Arc::new(AtomicBool::new(false));
    let (going, theirs, asks) = (out.clone(), desk.clone(), origin.clone());
    let own = move |u: &str| {
        if u.starts_with(&format!("{mine}/")) || u.starts_with(&format!("blob:{mine}")) { going.store(false, Ordering::Relaxed); return true; }
        if u == "about:blank" { return true; }
        if let Some(s) = theirs.away().map(|s| s.origin().ascii_serialization()) {
            if u.starts_with(&format!("{s}/")) || u.starts_with(&format!("blob:{s}")) { going.store(true, Ordering::Relaxed); return true; }
            // (from there a sign-in elsewhere, and back; the window's button for this computer is on every page)
            return going.load(Ordering::Relaxed) && u.starts_with("https://");
        }
        false
    };
    let first = format!("{origin}/desk/open?{key}");
    let begin = asked.as_ref().map_or_else(|| first.clone(), |p| format!("{first}&{p}"));
    // a server at home isn't reached through a proxy
    #[cfg(not(target_os = "macos"))]
    let beside = desk.away().and_then(|s| s.host_str().filter(|h| net::near(h)).map(str::to_owned));
    let view = WebViewBuilder::new_with_web_context(&mut context)
        .with_url(begin)
        .with_initialization_script(abroad(&origin))
        .with_background_color((15, 15, 15, 255))
        .with_devtools(std::env::var_os("TUBEHAUS_DEV").is_some())
        .with_autoplay(true)
        .with_ipc_handler(move |r| {
            let mine = r.uri().scheme_str().zip(r.uri().authority()).is_some_and(|(s, a)| format!("{s}://{a}") == asks);
            if mine || frame(r.body()) { let _ = say.send_event(Say::Window(r.body().clone())); }
        })
        .with_document_title_changed_handler(move |t| { let _ = title.send_event(Say::Title(t)); })
        // (it asks only once the person has turned something on that says so)
        .with_permission_handler(|k| if matches!(k, PermissionKind::Notifications) { PermissionResponse::Allow } else { PermissionResponse::Default })
        // links out of TubeHaus open in the browser, not in this window
        .with_navigation_handler(move |u| { let ok = own(&u); if !ok { outside(&u); } ok })
        .with_new_window_req_handler(move |u, _| { outside(&u); NewWindowResponse::Deny });
    #[cfg(windows)]
    let view = {
        use wry::WebViewBuilderExtWindows;
        let mut a = "--autoplay-policy=no-user-gesture-required --disable-features=msWebOOUI,msPdfOOUI,msSmartScreenProtection".to_owned();
        if let Some(p) = &way.proxy {
            a = format!("{a} --proxy-server={}", p.said());
            if let Some(h) = &beside { a = format!("{a} --proxy-bypass-list={h}"); }
        }
        if test { a = a.replace("--disable-features=", "--remote-debugging-port=9333 --disable-features=CalculateNativeWinOcclusion,"); }
        view.with_additional_browser_args(a).with_scroll_bar_style(wry::ScrollBarStyle::Default)
    };
    // (Windows' own shows what is being saved, and where; the others have none, and save nothing without this)
    #[cfg(not(windows))]
    let view = view.with_download_started_handler(|_, _| true);
    #[cfg(target_os = "macos")]
    let view = {
        use wry::WebViewBuilderExtDarwin;
        let tell = events.create_proxy();
        view.with_on_web_content_process_terminate_handler(move || { let _ = tell.send_event(Say::Broken(false)); })
    };
    #[cfg(target_os = "linux")]
    let view = {
        use tao::platform::unix::WindowExtUnix;
        use wry::WebViewBuilderExtUnix;
        view.build_gtk(window.default_vbox().ok_or("the window has no room for the page")?)?
    };
    #[cfg(not(target_os = "linux"))]
    let view = view.build(&window)?;
    #[cfg(any(windows, target_os = "linux"))]
    watch(&view, events.create_proxy());
    // (what the page asks others for itself goes the same way; this program's own address, all it has asked so far, doesn't)
    #[cfg(target_os = "linux")]
    if let Some(p) = &way.proxy {
        use webkit2gtk::{NetworkProxyMode, NetworkProxySettings, WebContextExt, WebViewExt, WebsiteDataManagerExt};
        use wry::WebViewExtUnix;
        let mut s = NetworkProxySettings::new(Some(&p.said()), &["127.0.0.1", beside.as_deref().unwrap_or("localhost")]);
        if let Some(m) = view.webview().context().and_then(|c| c.website_data_manager()) { m.set_network_proxy_settings(NetworkProxyMode::Custom, Some(&mut s)); }
    }
    window.set_visible(true);

    let (data, mut rt, mut size, mut broken) = (place.data, Some(rt), (0, 0, 0u32, 0u32), Vec::<Instant>::new());
    // the icon beside the clock, and its words in the person's language
    let (mut tray, mut words, mine) = (None::<tray::Tray>, Vec::<String>::new(), events.create_proxy());
    #[cfg(target_os = "macos")]
    let mut _bar = None;
    events.run(move |event, _, flow| {
        *flow = ControlFlow::Wait;
        let tell = |s: &str| { let _ = view.evaluate_script(&format!("window.deskSays&&deskSays('{s}')")); };
        // (what is in this computer's library is not for the server's page)
        let page = |v: &serde_json::Value| if !out.load(Ordering::Relaxed) || v.get("do").is_some() { let _ = view.evaluate_script(&format!("window.deskHears&&deskHears({v})")); };
        let show = || { window.set_visible(true); window.set_minimized(false); window.set_focus(); };
        match event {
            #[cfg(target_os = "macos")]
            Event::NewEvents(tao::event::StartCause::Init) => _bar = bar().map_err(|e| log::log!("[window] {e}")).ok(),
            #[cfg(target_os = "macos")]
            Event::Reopen { .. } => show(),
            Event::UserEvent(Say::Desk(w)) => match w {
                Word::Page(v) => page(&v),
                Word::Tray(true) => if tray.is_none() { tray = icon(&words, &mine); if tray.is_none() { page(&serde_json::json!({ "notray": true })); } },
                Word::Tray(false) => tray = None,
                Word::Folder => {
                    // (asked for here, answered elsewhere: the window goes on meanwhile)
                    let asked = rfd::AsyncFileDialog::new().set_directory(desk.folder()).set_parent(&window).pick_folder();
                    let desk = desk.clone();
                    if let Some(rt) = &rt { rt.spawn(async move { if let Some(f) = asked.await { desk.choose(f.path()); } }); }
                }
                Word::Enter => { let _ = view.load_url(&first); }
                Word::Again(by_me) => { if by_me { anew(); } *flow = ControlFlow::Exit; }
            },
            Event::UserEvent(Say::Tray(w)) => match w.as_str() {
                "show" => show(),
                "quit" => *flow = ControlFlow::Exit,
                w => page(&serde_json::json!({ "do": w })),
            },
            Event::UserEvent(Say::Title(t)) => window.set_title(&t),
            Event::UserEvent(Say::Open(s)) => {
                show();
                // (read as a link once more: a file is only a file)
                if let Some(p) = link([String::new(), s].into_iter()) {
                    let at = desk.away().filter(|_| out.load(Ordering::Relaxed)).map_or_else(|| here.clone(), |s| s.origin().ascii_serialization());
                    let _ = view.load_url(&format!("{at}{p}"));
                }
            }
            Event::UserEvent(Say::Broken(all)) => {
                broken.retain(|t| t.elapsed() < Duration::from_secs(60));
                broken.push(Instant::now());
                log::log!("[window] the page's process ended ({} in a minute)", broken.len());
                // one that keeps ending isn't helped by the same page again
                if broken.len() > 3 {
                    #[cfg(target_os = "linux")]
                    graphics.badly();
                    *flow = ControlFlow::Exit;
                } else if all {
                    anew();
                    *flow = ControlFlow::Exit;
                } else {
                    let _ = view.reload();
                }
            }
            Event::UserEvent(Say::Window(w)) => match w.as_str() {
                "min" => window.set_minimized(true),
                "max" => window.set_maximized(!window.is_maximized()),
                "drag" => { let _ = window.drag_window(); }
                "full" => window.set_fullscreen(Some(Fullscreen::Borderless(None))),
                "nofull" => window.set_fullscreen(None),
                "close" if tray.is_some() => window.set_visible(false),
                "close" => *flow = ControlFlow::Exit,
                "show" => show(),
                "here" => desk.home(),
                "ready" => {
                    #[cfg(target_os = "linux")]
                    graphics.well();
                    tell(if window.is_maximized() { "max" } else { "normal" });
                }
                // the menu's words, one on a line: the page has come up
                w if w.starts_with("words\n") => {
                    words = w.lines().skip(1).take(tray::LINES.len()).map(|l| l.chars().take(60).collect()).collect();
                    match &tray { Some(t) => t.words(&words), None if desk.on("tray") => tray = icon(&words, &mine), None => {} }
                }
                #[cfg(target_os = "macos")]
                w if w.starts_with("note\n") => { let mut l = w.lines().skip(1); note(l.next().unwrap_or("TubeHaus"), l.next().unwrap_or_default()); }
                e => {
                    use ResizeDirection as D;
                    let d = match e { "n" => D::North, "s" => D::South, "e" => D::East, "w" => D::West, "ne" => D::NorthEast, "nw" => D::NorthWest, "se" => D::SouthEast, "sw" => D::SouthWest, _ => return };
                    let _ = window.drag_resize_window(d);
                }
            },
            Event::WindowEvent { event: WindowEvent::CloseRequested, .. } => if tray.is_some() { window.set_visible(false) } else { *flow = ControlFlow::Exit },
            Event::WindowEvent { event: WindowEvent::Resized(_) | WindowEvent::Moved(_), .. } => {
                tell(if window.is_maximized() { "max" } else { "normal" });
                if !window.is_maximized() && !window.is_minimized() && window.fullscreen().is_none()
                    && let Ok(p) = window.outer_position()
                {
                    let s = window.inner_size();
                    size = (p.x, p.y, s.width, s.height);
                }
            }
            Event::LoopDestroyed => {
                // (Windows leaves an icon whose program is gone until the mouse passes over it)
                tray = None;
                #[cfg(target_os = "linux")]
                graphics.closed();
                if !test && size.2 > 0 {
                    let _ = std::fs::write(data.join("place.txt"), format!("{} {} {} {} {}", size.0, size.1, size.2, size.3, u8::from(window.is_maximized())));
                }
                if let Some(r) = rt.take() { r.shutdown_background(); }
            }
            _ => {}
        }
    });
}

#[cfg(test)]
mod tests {
    use super::{frame, link};

    #[test]
    fn another_page_only_moves_the_window() {
        for w in ["min", "drag", "nw", "here", "words\na\nb"] { assert!(frame(w), "{w}"); }
        for w in ["show", "note\nhello\nthere", "", "quit"] { assert!(!frame(w), "{w}"); }
    }

    #[test]
    fn links_to_a_video_open_it() {
        let go = |s: &str| link(["tubehaus", s].into_iter().map(str::to_owned));
        for s in ["https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=5", "https://youtu.be/dQw4w9WgXcQ?si=x", "tubehaus://dQw4w9WgXcQ", "https://youtube.com/shorts/dQw4w9WgXcQ"] {
            assert_eq!(go(s).as_deref(), Some("/watch?v=dQw4w9WgXcQ"), "{s}");
        }
        assert_eq!(go("https://example.com/"), None);
        assert_eq!(go("tubehaus://nope"), None);
    }
}
