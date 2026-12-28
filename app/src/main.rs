//! TubeHaus for the desktop: a window (the browser engine the system has) around the web app, and the engine behind it.
#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]
// (a video's answer is one long json!)
#![recursion_limit = "512"]

mod deliver;
mod index;
mod live;
mod old;
mod pipe;
mod place;
mod sabr;
mod serve;
mod token;
mod track;
mod youtube;

use std::net::{Ipv4Addr, TcpListener};
use std::sync::Arc;

use tao::dpi::{LogicalSize, PhysicalPosition, PhysicalSize};
use tao::event::{Event, WindowEvent};
use tao::event_loop::{ControlFlow, EventLoopBuilder};
use tao::window::{Fullscreen, ResizeDirection, Window, WindowBuilder};
use wry::{NewWindowResponse, WebContext, WebViewBuilder};

enum Say {
    /// the page's own buttons and edges (desk.js)
    Window(String),
    Title(String),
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
    std::fs::create_dir_all(&place.data)?;
    let test = std::env::var_os("TUBEHAUS_TEST").is_some();       // beside the screen, for measuring while someone uses it
    let key = key();
    let on = listen(&place.data)?;
    let port = on.local_addr()?.port();
    let origin = format!("http://127.0.0.1:{port}");
    let streams = TcpListener::bind((Ipv4Addr::LOCALHOST, 0))?;
    let old = old::Old::start(&place, &key, port, streams.local_addr()?.port())?;
    let deliver = deliver::Deliver::new(&place);
    let pipe = pipe::Pipe::new();
    let youtube = Arc::new(youtube::YouTube::new(deliver.clone(), pipe.clone(), place.data.join("library/visitor.json")));
    let server = Arc::new(serve::Server::new(place.files.clone(), place.data.clone(), key.clone(), port, old.port, deliver.clone(), pipe, youtube));
    let rt = tokio::runtime::Builder::new_multi_thread().worker_threads(3).enable_all().build()?;
    rt.spawn(deliver.run(streams));
    rt.spawn(server.run(on));

    let events = EventLoopBuilder::<Say>::with_user_event().build();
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
    let own = move |u: &str| u.starts_with(&format!("{mine}/")) || u.starts_with(&format!("blob:{mine}")) || u == "about:blank";
    let first = format!("{origin}/desk/open?{key}");
    let view = WebViewBuilder::new_with_web_context(&mut context)
        .with_url(first)
        .with_background_color((15, 15, 15, 255))
        .with_devtools(std::env::var_os("TUBEHAUS_DEV").is_some())
        .with_autoplay(true)
        .with_ipc_handler(move |r| { let _ = say.send_event(Say::Window(r.body().clone())); })
        .with_document_title_changed_handler(move |t| { let _ = title.send_event(Say::Title(t)); })
        // links out of TubeHaus open in the browser, not in this window
        .with_navigation_handler(move |u| { let ok = own(&u); if !ok { outside(&u); } ok })
        .with_new_window_req_handler(move |u, _| { outside(&u); NewWindowResponse::Deny });
    #[cfg(windows)]
    let view = {
        use wry::WebViewBuilderExtWindows;
        let mut a = "--autoplay-policy=no-user-gesture-required --disable-features=msWebOOUI,msPdfOOUI,msSmartScreenProtection".to_owned();
        if test { a = a.replace("--disable-features=", "--remote-debugging-port=9333 --disable-features=CalculateNativeWinOcclusion,"); }
        view.with_additional_browser_args(a).with_scroll_bar_style(wry::ScrollBarStyle::Default)
    };
    let view = view.build(&window)?;
    if let Some(p) = link(std::env::args()) {
        let _ = view.load_url(&format!("{here}{p}"));
    }
    window.set_visible(true);

    let (data, mut old, mut rt, mut size) = (place.data, Some(old), Some(rt), (0, 0, 0u32, 0u32));
    events.run(move |event, _, flow| {
        *flow = ControlFlow::Wait;
        let tell = |s: &str| { let _ = view.evaluate_script(&format!("window.deskSays&&deskSays('{s}')")); };
        match event {
            Event::UserEvent(Say::Title(t)) => window.set_title(&t),
            Event::UserEvent(Say::Window(w)) => match w.as_str() {
                "min" => window.set_minimized(true),
                "max" => window.set_maximized(!window.is_maximized()),
                "drag" => { let _ = window.drag_window(); }
                "full" => window.set_fullscreen(Some(Fullscreen::Borderless(None))),
                "nofull" => window.set_fullscreen(None),
                "close" => *flow = ControlFlow::Exit,
                "ready" => tell(if window.is_maximized() { "max" } else { "normal" }),
                e => {
                    use ResizeDirection as D;
                    let d = match e { "n" => D::North, "s" => D::South, "e" => D::East, "w" => D::West, "ne" => D::NorthEast, "nw" => D::NorthWest, "se" => D::SouthEast, "sw" => D::SouthWest, _ => return };
                    let _ = window.drag_resize_window(d);
                }
            },
            Event::WindowEvent { event: WindowEvent::CloseRequested, .. } => *flow = ControlFlow::Exit,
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
                if !test && size.2 > 0 {
                    let _ = std::fs::write(data.join("place.txt"), format!("{} {} {} {} {}", size.0, size.1, size.2, size.3, u8::from(window.is_maximized())));
                }
                drop(old.take());
                if let Some(r) = rt.take() { r.shutdown_background(); }
            }
            _ => {}
        }
    });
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
        assert_eq!(go("https://example.com/"), None);
        assert_eq!(go("tubehaus://nope"), None);
    }
}
