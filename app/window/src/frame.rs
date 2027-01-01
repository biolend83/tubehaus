//! The window's frame around its pages, after the desktop app's Main.kt and Activity.kt: the way forward, the keys that
//! belong to no page, the title bar in the page's own colour, the small window that stays over the others, the bell.
use std::time::{Duration, Instant};

use serde_json::json;
use slint::winit_030::{winit, EventResult, WinitWindowAccessor};
use slint::{ComponentHandle, PhysicalPosition, PhysicalSize};

use crate::models::Video;
use crate::{bg, engine, keep, now_secs, trs, with, AppWindow, Ask, Nav, Popup, Screen, SearchUi, SheetRow, Theme, Ui};

/// How the window was before it became the small one.
struct Before { size: PhysicalSize, at: PhysicalPosition, big: bool }

/// A title bar as it was last told to be: its colour, dark or not, the theme's mode.
pub(crate) type Bar = Option<(u32, bool, i32)>;

#[derive(Default)]
pub struct Frame {
    /// the pages Back came from
    pub forward: Vec<Screen>,
    before: Option<Before>,
    /// the title bar's colour as it was last told
    bar: Bar,
    /// the subscriptions' newest, for the bell
    news: Vec<Video>,
    news_due: Option<Instant>,
    /// a scroll by keys under way: how much is left of it
    gliding: f32,
    /// ... in the music window
    of_music: bool,
    /// the first start's questions were asked, in this run
    welcomed: bool,
}

const SMALL: (f32, f32) = (480.0, 300.0);
/// The bell looks this far back.
const TWO_WEEKS: i64 = 14 * 86_400;

impl Ui {
    // ------------------------------------------------------------------ going forward
    /// Where Back came from.
    pub fn forward(&mut self) {
        let Some(s) = self.fr.forward.pop() else { return };
        // (one video in the place of another, as `go` does it)
        if let (Some(Screen::Watch(_)), Screen::Watch(_)) = (self.stack.last(), &s) { self.stack.pop(); }
        self.stack.push(s.clone());
        self.show(s);
    }

    // ------------------------------------------------------------------ the keys of no page
    /// None: not one of these.
    pub fn frame_key(&mut self, k: &str, shift: bool, ctrl: bool) -> Option<bool> {
        let page = self.w.global::<Nav>().get_page();
        let plays = matches!(page.as_str(), "watch" | "shorts");
        match k {
            "\u{1b}" => { self.escape(); return Some(true); }
            "q" | "Q" if ctrl => { let _ = slint::quit_event_loop(); return Some(true); }
            "\u{f702}" | "\u{f703}" if ctrl => {
                if plays && self.player.stream().is_some() { self.chapter_step(if k == "\u{f702}" { -1 } else { 1 }); }
                return Some(true);
            }
            "i" | "I" if !ctrl && page == "watch" && self.player.stream().is_some() => { self.small_window(true); return Some(true); }
            _ => {}
        }
        if ctrl || plays { return None; }
        let high = self.w.window().size().height as f32 / self.w.window().scale_factor().max(0.1) - 56.0;
        let by = match k {
            "\u{f72c}" => -0.9 * high,
            "\u{f72d}" => 0.9 * high,
            " " => if shift { -0.9 * high } else { 0.9 * high },
            "\u{f700}" => -48.0,
            "\u{f701}" => 48.0,
            // (further than any page is long)
            "\u{f729}" => -4e6,
            "\u{f72b}" => 4e6,
            _ => return None,
        };
        self.glide(by);
        Some(true)
    }

    /// Esc: what is open closes, the innermost first; then the page before.
    fn escape(&mut self) {
        let nav = self.w.global::<Nav>();
        if self.w.global::<Ask>().get_open() { self.ask_done(false); return; }
        if self.w.global::<Popup>().get_open() { self.w.global::<Popup>().set_open(false); self.popup_for = None; return; }
        if self.w.global::<SearchUi>().get_open() { self.w.global::<SearchUi>().set_open(false); return; }
        if nav.get_guide_over() { nav.set_guide_over(false); return; }
        if self.fr.before.is_some() { self.small_window(false); return; }
        self.back();
    }

    /// The chapter before or after; without chapters, the start or nothing.
    fn chapter_step(&mut self, by: i32) {
        let pos = self.player.state().pos_ms;
        let to = if by > 0 { self.watch.chapters.iter().map(|c| c.start_ms).find(|m| *m > pos + 500) } else {
            // (in its first seconds, the one before)
            self.watch.chapters.iter().rev().map(|c| c.start_ms).find(|m| *m < pos - 3000)
        };
        if let Some(to) = to {
            self.player.seek(to);
            if let Some(c) = self.watch.chapters.iter().find(|c| c.start_ms == to) { let t = c.title.clone(); self.toast(&t); }
        }
    }

    fn glide(&mut self, by: f32) { self.glide_in(by, false); }

    /// Moves the page by `by` as the wheel would, in a short glide. `music`: the music window's.
    pub(crate) fn glide_in(&mut self, by: f32, music: bool) {
        let running = self.fr.gliding != 0.0;
        // the other way, or in the other window: what was left of the first is forgotten
        if self.fr.gliding * by < 0.0 || self.fr.of_music != music { self.fr.gliding = 0.0; }
        self.fr.of_music = music;
        self.fr.gliding += by;
        if self.w.global::<Theme>().get_motion() <= 0.0 { let all = std::mem::take(&mut self.fr.gliding); self.wheel(all); return; }
        if !running { glide_on(); }
    }

    /// The wheel over the page. (Later: this may be a key's callback, and the page's own come out of it.)
    fn wheel(&self, by: f32) {
        let (main, music) = (self.w.as_weak(), self.fr.of_music.then(|| self.music.w.as_weak()));
        slint::Timer::single_shot(Duration::ZERO, move || {
            let roll = |w: &slint::Window, x: f32, y: f32| {
                let s = w.size().to_logical(w.scale_factor());
                let _ = w.try_dispatch_event(slint::platform::WindowEvent::PointerScrolled { position: slint::LogicalPosition::new(s.width * x, s.height * y), delta_x: 0.0, delta_y: -by });
            };
            // (in the music window the queue may be at the right)
            match music { Some(w) => if let Some(w) = w.upgrade() { roll(w.window(), 0.45, 0.5); }, None => if let Some(w) = main.upgrade() { roll(w.window(), 0.6, 0.6); } }
        });
    }

    fn paint_bar(&mut self) { paint(self.w.window(), &self.w.global::<Theme>(), &mut self.fr.bar); }

    // ------------------------------------------------------------------ the small window
    pub fn is_small(&self) -> bool { self.fr.before.is_some() }

    /// Picture in picture: this window made small, over the others, with nothing but the video; and back again.
    pub fn small_window(&mut self, on: bool) {
        if on == self.is_small() { return; }
        if on {
            if self.player.stream().is_none() { return; }
            if self.w.global::<Nav>().get_full_screen() { self.set_full(false); }
            let win = self.w.window();
            let big = win.is_maximized();
            if big { win.set_maximized(false); }
            // (still as large as the screen at this moment: its own size is the one it had before that)
            let own = if big { self.normal_place() } else { None };
            let before = match own { Some([x, y, w, h]) => Before { size: PhysicalSize::new(w as u32, h as u32), at: PhysicalPosition::new(x as i32, y as i32), big }, None => Before { size: win.size(), at: win.position(), big } };
            let (size, at) = small_place(win, "small", SMALL, (24, 72));
            self.fr.before = Some(before);
            self.w.global::<Nav>().set_small(true);
            self.w.window().set_size(size);
            if let Some(at) = at { self.w.window().set_position(at); }
            return;
        }
        let Some(b) = self.fr.before.take() else { return };
        let win = self.w.window();
        let (at, s) = (win.position(), win.size());
        keep::change("small", |k| *k = json!({ "x": at.x, "y": at.y, "w": s.width, "h": s.height }));
        self.w.global::<Nav>().set_small(false);
        // (a moment later, once its smallest size is the large window's again)
        let w = self.w.clone_strong();
        slint::Timer::single_shot(Duration::from_millis(30), move || {
            w.window().set_size(b.size);
            w.window().set_position(b.at);
            if b.big { w.window().set_maximized(true); }
        });
    }

    // ------------------------------------------------------------------ the bell
    fn bell_shown(&self) -> bool { !self.flag("bellOff") && !self.flag("subsFeedOff") && self.lib["subs"].as_object().is_some_and(|s| !s.is_empty()) }

    /// The newest of what the subscriptions uploaded, without the channels the bell was told to leave out.
    fn bell_items(&self) -> Vec<Video> {
        let from = now_secs() - TWO_WEEKS;
        self.fr.news.iter().filter(|v| v.published_at > from && !(v.short && (self.flag("hideShorts") || self.flag("calm"))) && self.lib["subs"][&v.channel_id].is_object()
            && !self.in_setting("bellMuted", &v.channel_id)).take(150).cloned().collect()
    }

    /// When it was last opened; the first time, two days ago.
    fn bell_seen(&self) -> i64 { match self.num("notifSeen", 0.0) as i64 { 0 => now_secs() - 2 * 86_400, n => n } }

    fn look_news(&mut self) {
        if self.fr.news_due.is_some_and(|t| Instant::now() < t) { return; }
        // (not in the way of the first page)
        let first = self.fr.news_due.is_none();
        self.fr.news_due = Some(Instant::now() + Duration::from_secs(if first { 8 } else { 180 }));
        if first { return; }
        if !self.bell_shown() { self.w.global::<Nav>().set_bell(false); return; }
        bg(|| engine::call::<Vec<Video>>("subsCached", json!({})), |u, r| {
            let Ok(all) = r else { return };
            u.fr.news = all;
            u.fill_bell();
        });
    }

    pub fn fill_bell(&mut self) {
        let (shown, seen) = (self.bell_shown(), self.bell_seen());
        let n = if shown { self.bell_items().iter().filter(|v| v.published_at > seen).count() } else { 0 };
        let nav = self.w.global::<Nav>();
        nav.set_bell(shown);
        nav.set_bell_count(n as i32);
    }

    /// The bell opened: what is new, then the rest of two weeks. From then on all of it was seen.
    fn open_bell(&mut self) {
        let (all, seen) = (self.bell_items(), self.bell_seen());
        let (new, old): (Vec<&Video>, Vec<&Video>) = all.iter().partition(|v| v.published_at > seen);
        let mut rows: Vec<SheetRow> = Vec::new();
        for (title, part) in [("New", &new), ("Earlier", &old)] {
            if part.is_empty() { continue; }
            rows.push(crate::extra::head(title));
            for v in part.iter().take(60) {
                let sub = format!("{} · {}", v.author, crate::text::ago(v.published_at));
                rows.push(crate::extra::row(&v.id, if v.live { "live-tv" } else { "play-circle" }, &self.title_of(v), &sub, &if v.length_sec > 0 { crate::dur(v.length_sec) } else { String::new() }));
            }
        }
        let text = if rows.is_empty() { "New videos from channels you subscribe to show up here" } else { "" };
        self.own_sheet("Notifications", text, rows, "", "", |u, k| {
            u.close_sheet();
            if let Some(v) = u.fr.news.iter().find(|v| v.id == k).cloned() { u.open_video(v, None); }
        });
        self.patch(json!({ "notifSeen": now_secs() }));
        self.fill_bell();
    }

    // ------------------------------------------------------------------ the clock
    /// Five times a second.
    pub fn frame_tick(&mut self) {
        self.paint_bar();
        self.look_news();
        // nothing plays any more: the small window has nothing to show
        if self.is_small() && self.player.stream().is_none() { self.small_window(false); }
    }

    /// The first start: the subscriptions of another app, if there are some.
    pub fn welcome(&mut self) {
        if self.fr.welcomed || self.flag("welcomed") || !keep::is_new() { return; }
        self.fr.welcomed = true;
        self.patch(json!({ "welcomed": true }));
        if self.lib["subs"].as_object().is_some_and(|s| !s.is_empty()) { return; }
        let rows = vec![
            crate::extra::row("import", "download", &trs("Import"), &trs("Subscriptions, history and playlists from YouTube (Google Takeout), NewPipe, FreeTube, Invidious, TubeHaus, OPML or a list of video links"), ""),
            crate::extra::row("takeout", "subscriptions", &trs("Import from Google Takeout"), &trs("Pick which file it is, so it works in any language"), ""),
        ];
        self.own_sheet("Welcome to TubeHaus", "", rows, "Start fresh", "", |u, k| {
            u.close_sheet();
            if k == "import" || k == "takeout" { u.go(Screen::Settings("data".into())); u.pref_item(k); }
        });
    }
}

/// A window's own bar (its name, its three buttons) in the page's colour, so it lines up with what is under it.
pub(crate) fn paint(win: &slint::Window, th: &Theme<'_>, had: &mut Bar) {
    let (colour, dark, mode) = (th.get_bg(), th.get_dark(), th.get_mode());
    let now = (colour.as_argb_encoded(), dark, mode);
    if *had == Some(now) || !win.is_visible() { return; }
    let told = win.with_winit_window(|w| {
        // (following the system it is left to it, or the system's change would never be heard of)
        w.set_theme(if mode == 0 { None } else if dark { Some(winit::window::Theme::Dark) } else { Some(winit::window::Theme::Light) });
        #[cfg(windows)]
        {
            use winit::platform::windows::{Color, WindowExtWindows};
            w.set_title_background_color(Some(Color::from_rgb(colour.red(), colour.green(), colour.blue())));
            w.set_title_text_color(if dark { Color::from_rgb(0xf1, 0xf1, 0xf1) } else { Color::from_rgb(0x0f, 0x0f, 0x0f) });
        }
    });
    if told.is_some() { *had = Some(now); }
}

/// How large a small window is, and where: as it was left ([kept]), if that is still on this screen; or in its corner,
/// so far from the right and from the bottom.
pub(crate) fn small_place(win: &slint::Window, kept: &str, size: (f32, f32), edge: (i32, i32)) -> (PhysicalSize, Option<PhysicalPosition>) {
    let kept = keep::part(kept);
    let n = |k: &str| kept[k].as_i64();
    let scale = win.scale_factor();
    let to = |px: i32| (px as f32 * scale) as i32;
    let size = match (n("w"), n("h")) { (Some(w), Some(h)) if w > 150 && h > 100 => PhysicalSize::new(w as u32, h as u32), _ => PhysicalSize::new((size.0 * scale) as u32, (size.1 * scale) as u32) };
    let Some((p, s)) = win.with_winit_window(|w| w.current_monitor().map(|m| (m.position(), m.size()))).flatten() else { return (size, None) };
    let on_it = |at: i64, from: i32, long: u32| at + 40 > i64::from(from) && at + 40 < i64::from(from) + i64::from(long);
    let at = match (n("x"), n("y")) {
        (Some(x), Some(y)) if on_it(x, p.x, s.width) && on_it(y, p.y, s.height) => PhysicalPosition::new(x as i32, y as i32),
        _ => PhysicalPosition::new(p.x + s.width as i32 - size.width as i32 - to(edge.0), p.y + s.height as i32 - size.height as i32 - to(edge.1)),
    };
    (size, Some(at))
}

/// One step of a glide, and the next in a moment: about a sixth of a second for all of it.
fn glide_on() {
    slint::Timer::single_shot(Duration::from_millis(16), || with(|u| {
        let left = u.fr.gliding;
        if left == 0.0 { return; }
        let step = if left.abs() < 2.0 { left } else { left * 0.35 };
        u.fr.gliding = left - step;
        u.wheel(step);
        if u.fr.gliding != 0.0 { glide_on(); }
    }));
}

/// Every mouse reports each of its moves twice: once as where the pointer is now, and once raw, up to a thousand times a
/// second, for games. Nobody here listens to the second.
pub(crate) struct Quiet;
impl slint::winit_030::CustomApplicationHandler for Quiet {
    fn resumed(&mut self, l: &winit::event_loop::ActiveEventLoop) -> EventResult {
        l.listen_device_events(winit::event_loop::DeviceEvents::Never);
        EventResult::Propagate
    }
}

/// how often the window was drawn (the self-test counts)
pub(crate) static DRAWN: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);

pub fn wire(w: &AppWindow) {
    let nav = w.global::<Nav>();
    nav.on_forward(|| with(|u| u.forward()));
    nav.on_open_bell(|| with(|u| u.open_bell()));
    nav.on_small_window(|on| with(move |u| u.small_window(on)));
    w.global::<crate::Player>().on_small_window(|| with(|u| u.small_window(true)));
    // the mouse's own buttons for back and forward
    w.window().on_winit_window_event(|_, e| {
        use winit::event::{ElementState, MouseButton, WindowEvent};
        if matches!(e, WindowEvent::RedrawRequested) { DRAWN.fetch_add(1, std::sync::atomic::Ordering::Relaxed); }
        if let WindowEvent::MouseInput { state: ElementState::Pressed, button, .. } = e {
            match button {
                MouseButton::Back => { with(|u| u.back()); return EventResult::PreventDefault; }
                MouseButton::Forward => { with(|u| u.forward()); return EventResult::PreventDefault; }
                _ => {}
            }
        }
        EventResult::Propagate
    });
}
