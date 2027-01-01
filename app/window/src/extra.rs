//! What only a computer's app has, behind ui/extra.slint: saving videos, sending one to another screen, the live chat,
//! watching together, a TubeHaus server of the person's own, the icon beside the clock, notifications, and where the
//! window was.
use std::collections::{HashMap, HashSet, VecDeque};
use std::rc::Rc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::{Duration, Instant};

use serde_json::{Value, json};
use slint::{ComponentHandle, Model, ModelRc, SharedString, VecModel};

use crate::icons::icon;
use crate::models::{Details, Video};
use crate::more::{file_name, join, size};
use crate::pages::AskFor;
use crate::playing::Press;
use crate::{AppTray, AppWindow, Ask, Img, Nav, Order, Player, SaveItem, Saves, Screen, Sheet, SheetRow, Side, SideLine, Slot, Ui, Watch};
use crate::{bg, bridge, engine, keep, now_secs, tr, trs, with};

/// The program is to start anew once the window is gone.
pub static AGAIN: AtomicBool = AtomicBool::new(false);

/// What the sheet over the page is for.
#[derive(Clone, Copy, PartialEq, Default)]
enum On { #[default] Nothing, Save, SaveTrack, SaveWords, Screens, Server, Code, Room, Own }

#[derive(Default)]
struct Save { of: Value, track: usize, words: Option<usize>, keep: bool }

#[derive(Default)]
struct Chat {
    first: String,
    next: Option<String>,
    replay: bool,
    ahead: VecDeque<Value>,
    seen: HashSet<String>,
    /// the times of what is shown, in the video
    shown: VecDeque<i64>,
    asking: bool,
    /// when to ask, or look, again
    due: Option<Instant>,
}

struct Room {
    code: String,
    me: String,
    seq: i64,
    /// how it stood when this window last told of it, or was told: video, playing
    video: String,
    playing: bool,
    /// where it was, and when that was looked at
    at: i64,
    looked: Instant,
    /// nothing is told until then: what was just changed came from the room
    quiet: Instant,
    /// to be caught up with as soon as the video is there: seconds, on the server's clock, playing
    want: Option<(f64, f64, bool)>,
    /// the server's clock, less this computer's
    ahead: f64,
    reacted: f64,
}

struct Screen2 { id: String, name: String, asked: Instant, pos: i64, video: String }

#[derive(Default)]
struct Code { origin: String, cookie: String, code: String, app: bool, ends: i64, every: i64, renewed: u32 }

#[derive(Default)]
pub struct Extra {
    pub tray: Option<AppTray>,
    /// the program's switches as it last said them (../src/desk.rs)
    pub desk: Value,
    /// who is signed in on the person's own server
    pub user: String,
    on: On,
    run: u64,
    /// what a sheet of another part of the frame does with the row chosen (its buttons: "ok", "other")
    own: Option<Rc<dyn Fn(&mut Ui, &str)>>,
    save: Save,
    screens: Vec<Value>,
    jobs: HashMap<String, String>,
    saves: Vec<Value>,
    kept: Value,
    saves_model: Option<Rc<VecModel<SaveItem>>>,
    looked: Option<Instant>,
    looking: bool,
    busy: bool,
    chat: Chat,
    chat_open: Option<bool>,
    chat_lines: Option<Rc<VecModel<SideLine>>>,
    room: Option<Room>,
    /// where the video was sent to
    screen: Option<Screen2>,
    receiving: bool,
    code: Code,
    /// where the window is: x, y, width, height, in the screen's own pixels
    place: Option<[i64; 4]>,
    big: bool,
    checked: bool,
    /// titles in the person's language, and those still to be asked about
    pub titles: HashMap<String, String>,
    pub untold: std::cell::RefCell<Vec<String>>,
    telling: bool,
    /// DeArrow's word on each video asked about: a title ("": none), the second its picture is taken at
    arrows: HashMap<String, (String, Option<f64>)>,
    arrows_due: std::cell::RefCell<Vec<String>>,
    arrowing: bool,
}

fn str(v: &Value) -> &str { v.as_str().unwrap_or("") }
fn int(v: &Value) -> i64 { v.as_i64().or_else(|| v.as_f64().map(|n| n as i64)).unwrap_or(0) }
fn yes(v: &Value) -> bool { v.as_bool().unwrap_or(false) }
fn list(v: &Value) -> &[Value] { v.as_array().map_or(&[], Vec::as_slice) }
pub(crate) fn model<T: Clone + 'static>(v: Vec<T>) -> ModelRc<T> { ModelRc::new(VecModel::from(v)) }
fn clock() -> f64 { std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map_or(0.0, |d| d.as_secs_f64()) }

pub(crate) fn head(label: &str) -> SheetRow { SheetRow { label: tr(label), head: true, ..Default::default() } }
pub(crate) fn row(key: &str, d: &str, label: &str, sub: &str, value: &str) -> SheetRow {
    SheetRow { key: key.into(), d: if d.is_empty() { "".into() } else { icon(d).into() }, label: label.into(), sub: sub.into(), value: value.into(), ..Default::default() }
}

/// "ab12" as an id that lasts: this window's, among the screens of a server.
fn my_id() -> String {
    let had = str(&keep::part("server")["screen"]).to_owned();
    if had.len() >= 8 { return had; }
    use sha2::Digest;
    let seed = format!("{:?}{}{:?}", std::time::SystemTime::now(), std::process::id(), std::thread::current().id());
    let id: String = sha2::Sha256::digest(seed).iter().take(8).map(|b| format!("{b:02x}")).collect();
    keep::change("server", |s| s["screen"] = id.clone().into());
    id
}
pub(crate) fn computer() -> String { std::env::var("COMPUTERNAME").or_else(|_| std::env::var("HOSTNAME")).ok().filter(|s| !s.is_empty()).unwrap_or_else(|| "TubeHaus".into()) }

/// A system's own box for files; its answer comes back to the window's thread.
pub fn pick<T: 'static>(asked: impl std::future::Future<Output = Option<T>> + 'static, then: impl FnOnce(&mut Ui, T) + 'static) {
    let _ = slint::spawn_local(async move { if let Some(r) = asked.await { with(move |u| then(u, r)); } });
}

// ---------------------------------------------------------------------------------------------- where the window is

const PLACE: &str = "place.txt";
/// What is asked for when TubeHaus Music is to open, and nothing else.
pub const MUSIC: &str = "/music";

/// As it was left. Before it is shown. True: over all of the screen.
pub fn place_window(w: &slint::Window, file: &str) -> bool {
    let Ok(t) = std::fs::read_to_string(crate::data_dir().join(file)) else { return false };
    let n: Vec<i64> = t.split_whitespace().filter_map(|x| x.parse().ok()).collect();
    let [x, y, wide, high, big] = n[..] else { return false };
    if wide < 200 || high < 200 { return false; }
    w.set_size(slint::PhysicalSize::new(wide as u32, high as u32));
    w.set_position(slint::PhysicalPosition::new(x as i32, y as i32));
    if big == 1 { w.set_maximized(true); }
    big == 1
}

pub fn write_place(file: &str, [x, y, w, h]: [i64; 4], big: bool) {
    if let Err(e) = std::fs::write(crate::data_dir().join(file), format!("{x} {y} {w} {h} {}", i32::from(big))) { bridge::note(&format!("{file}: {e}")); }
}

/// The screen it was on may be gone: then it comes to the first one.
pub fn on_a_screen(w: &slint::Window, [x, y, wide, _]: [i64; 4]) {
    use slint::winit_030::WinitWindowAccessor;
    let to = w.with_winit_window(|w| {
        let mut first = None;
        for m in w.available_monitors() {
            let (p, s) = (m.position(), m.size());
            let (l, t, r, b) = (i64::from(p.x), i64::from(p.y), i64::from(p.x) + i64::from(s.width), i64::from(p.y) + i64::from(s.height));
            // (its bar can be taken hold of)
            if x + wide > l + 80 && x < r - 80 && y >= t - 20 && y < b - 60 { return None; }
            first.get_or_insert((l + 60, t + 60));
        }
        first
    });
    if let Some(Some((x, y))) = to { w.set_position(slint::PhysicalPosition::new(x as i32, y as i32)); }
}

impl Ui {
    fn follow_place(&mut self) {
        let w = self.w.window();
        if !w.is_visible() || w.is_minimized() || self.w.global::<Nav>().get_full_screen() || self.is_small() { return; }
        self.ex.big = w.is_maximized();
        if !self.ex.big {
            let (p, s) = (w.position(), w.size());
            if s.width > 200 && s.height > 200 { self.ex.place = Some([p.x.into(), p.y.into(), s.width.into(), s.height.into()]); }
        }
        if !self.ex.checked { self.ex.checked = true; if let Some(p) = self.ex.place { on_a_screen(w, p); } }
    }

    /// Where it was before it filled the screen.
    pub fn normal_place(&self) -> Option<[i64; 4]> { self.ex.place }

    pub fn keep_place(&mut self) { if let Some(p) = self.ex.place { write_place(PLACE, p, self.ex.big); } }

    /// The window in front, wherever it was.
    pub fn come(&mut self) {
        use slint::winit_030::WinitWindowAccessor;
        if let Err(e) = self.w.show() { bridge::note(&format!("show: {e}")); }
        self.w.window().set_minimized(false);
        let _ = self.w.window().with_winit_window(|w| w.focus_window());
        // (only the music was there until now)
        if self.stack.is_empty() { self.first_page(); self.welcome(); }
    }

    /// Its close button: with the icon beside the clock it only goes out of sight, and what plays goes on.
    pub fn close_window(&mut self) {
        // (the small window's close button closes only that)
        if self.is_small() { self.small_window(false); return; }
        self.keep_place();
        if self.ex.tray.is_some() { let _ = self.w.hide(); return; }
        // TubeHaus Music is open still: only the video ends
        if self.music_shown() { self.player.pause(); let _ = self.w.hide(); return; }
        let _ = slint::quit_event_loop();
    }

    // ------------------------------------------------------------------ the program
    pub fn obey(&mut self, o: Order) {
        match o {
            Order::Open(at) if at == MUSIC => self.music_open(None),
            Order::Open(at) => { self.come(); self.open_at(&at); }
            Order::Tray(on) => self.tray(on),
            Order::End(again) => { AGAIN.store(again, Ordering::Relaxed); let _ = slint::quit_event_loop(); }
            Order::Said(v) => {
                if !v["folder"].is_null() || !v["soon"].is_null() || !v["updated"].is_null() { self.ask_desk(); }
                if let Some(new) = v["updated"]["new"].as_str() { self.newer(new); }
                if !v["news"].is_null() { self.news(list(&v["news"])); }
                if v["soon"].is_object() {
                    let (id, title) = (str(&v["soon"]["id"]).to_owned(), line(str(&v["soon"]["title"])));
                    notify(&trs("Starting soon"), &title, &id);
                    self.toast_do(&format!("{} · {title}", trs("Starting soon")), "Watch", 15, move |u| u.open_id(&id));
                }
            }
        }
    }

    /// "/watch?v=ID", or a page
    fn open_at(&mut self, at: &str) {
        let id: String = at.split_once("v=").map_or(at, |x| x.1).chars().take_while(|c| c.is_ascii_alphanumeric() || "-_".contains(*c)).collect();
        if id.len() == 11 { self.open_id(&id); }
    }
    pub fn open_id(&mut self, id: &str) { self.open_video(Video { id: id.to_owned(), ..Default::default() }, None); }

    /// The first page: from this computer, or from the person's own server when that is in use and answers.
    pub fn begin(&mut self, asked: Option<String>) {
        self.ex.desk = engine::call_raw("desk", json!({})).unwrap_or(Value::Null);
        self.tray(yes(&self.ex.desk["tray"]));
        let origin = str(&self.ex.desk["server"]).to_owned();
        if !yes(&self.ex.desk["away"]) || origin.is_empty() { self.first(asked); return; }
        let cookie = cookie_of(&origin);
        self.toast(&trs("Connecting to your server…"));
        bg(move || {
            let r = engine::call_raw("serverIs", json!({ "origin": origin, "cookie": cookie }));
            (r, origin, cookie)
        }, move |u, (r, origin, cookie)| {
            match r {
                Ok(me) => u.at_server(origin, cookie, &me, false),
                Err(e) => { bridge::note(&format!("server: {e}")); u.toast(&trs("Your server didn't answer, so this computer opened instead")); }
            }
            u.first(asked);
        });
    }

    fn first(&mut self, asked: Option<String>) {
        self.pg.home_mode = self.num("homeStart", 0.0).clamp(0.0, 2.0) as u8;
        // (this window's own page comes when the window does)
        if asked.as_deref() == Some(MUSIC) || asked.is_none() && self.flag("openInMusic") {
            // (started with the computer, it waits beside the clock)
            if self.music_shown() { self.music_open(None); }
            return;
        }
        if let Some(a) = asked { self.open_at(&a); }
        if self.stack.is_empty() { self.first_page(); }
    }

    fn first_page(&mut self) { self.go(if self.flag("homeOff") { Screen::Subs } else { Screen::Home }); }

    pub fn ask_desk(&mut self) { bg(|| engine::call_raw("desk", json!({})), |u, r| if let Ok(d) = r { u.desk_is(d); }); }

    fn desk_is(&mut self, d: Value) {
        self.ex.desk = d;
        if self.w.global::<Nav>().get_page() == "settings" { self.fill_prefs(); }
        if self.w.global::<Nav>().get_page() == "downloads" { self.w.global::<Saves>().set_folder(str(&self.ex.desk["folder"]).into()); }
    }

    /// One of the program's switches, or its folder, or the way out.
    pub fn desk_set(&mut self, p: Value) {
        bg(move || engine::call_raw("deskSet", p), |u, r| match r {
            Ok(d) => {
                let again = yes(&d["again"]);
                u.desk_is(d);
                if again { u.toast_do(&trs("Restart the app to apply this"), "Restart", 12, |u| u.desk_do("again", json!({}))); }
            }
            Err(e) => { u.toast(&trs(&e.text)); u.fill_prefs(); }
        });
    }

    pub fn desk_do(&mut self, what: &str, with: Value) {
        let what = what.to_owned();
        bg(move || engine::call_raw("deskDo", json!({ "what": what, "with": with })), |u, r| match r {
            Ok(d) => u.desk_is(d),
            Err(e) => u.toast(&trs(&e.text)),
        });
    }

    /// Where saved files go, chosen in the system's own box.
    pub fn choose_folder(&mut self) {
        let d = rfd::AsyncFileDialog::new().set_title(trs("Folder for saved files")).set_directory(str(&self.ex.desk["folder"])).set_parent(&self.w.window().window_handle());
        pick(d.pick_folder(), |u, f| u.desk_set(json!({ "folder": f.path().to_string_lossy() })));
    }

    /// A newer TubeHaus is out: said once for each.
    fn newer(&mut self, new: &str) {
        if str(&keep::part("server")["told"]) == new { return; }
        keep::change("server", |s| s["told"] = new.into());
        self.toast_do(&trs("Version {0} is out").replace("{0}", new), "Update", 15, |u| u.update_now());
    }

    pub fn update_now(&mut self) {
        let u = &self.ex.desk["updated"];
        // (put there by a package manager, or by hand: its page says how)
        if !yes(&u["can"]) { crate::open_url(u["page"].as_str().unwrap_or("https://github.com/biolend83/tubehaus/releases")); return; }
        self.toast(&trs("Downloading the update…"));
        self.desk_do("update", json!({ "go": "install" }));
    }

    /// Settings → About → Check now
    pub fn check_updates(&mut self) {
        bg(|| engine::call_raw("deskDo", json!({ "what": "update", "with": {} })), |u, r| match r {
            Ok(d) => {
                let new = d["updated"]["new"].as_str().map(str::to_owned);
                u.desk_is(d);
                match new {
                    Some(n) => u.toast_do(&trs("Version {0} is out").replace("{0}", &n), "Update", 15, |u| u.update_now()),
                    None => u.toast(&trs("You have the newest version")),
                }
            }
            Err(e) => { bridge::note(&format!("update: {e}")); u.toast(&trs("Couldn't reach GitHub. Try again later.")); }
        });
    }

    /// A toast with a button.
    pub fn toast_do(&mut self, text: &str, label: &str, secs: u64, f: impl FnOnce(&mut Ui) + 'static) {
        self.toast(text);
        self.pg.undo = Some(Box::new(f));
        self.w.global::<Nav>().set_toast_action(tr(label));
        self.toast_until = Some(Instant::now() + Duration::from_secs(secs));
    }

    // ------------------------------------------------------------------ the icon beside the clock
    fn tray(&mut self, on: bool) {
        if !on {
            if self.ex.tray.take().is_some() && !self.w.window().is_visible() && !self.music_shown() { self.come(); }
            return;
        }
        if self.ex.tray.is_some() { return; }
        match AppTray::new() {
            Ok(t) => {
                t.set_open_label(tr("Open TubeHaus"));
                t.set_music_label(tr("Open TubeHaus Music"));
                t.set_play_label(tr("Play / pause"));
                t.set_next_label(tr("Up next"));
                t.set_quit_label(tr("Quit"));
                t.on_open(|| with(|u| u.come()));
                t.on_music(|| with(|u| u.music_open(None)));
                t.on_play(|| with(|u| u.pressed(Press::Toggle)));
                t.on_next(|| with(|u| u.pressed(Press::Next)));
                t.on_quit(|| { let _ = slint::quit_event_loop(); });
                if let Err(e) = t.show() { bridge::note(&format!("tray: {e}")); }
                self.ex.tray = Some(t);
            }
            Err(e) => {
                bridge::note(&format!("tray: {e}"));
                self.toast(&trs("This system has no place for an icon by the clock"));
                self.come();
                self.desk_set(json!({ "tray": false }));
            }
        }
    }

    fn news(&mut self, all: &[Value]) {
        if all.len() > 3 {
            let mut by: Vec<&str> = Vec::new();
            for v in all { let a = str(&v["author"]); if !by.contains(&a) { by.push(a); } }
            notify(&trs("{0} new videos").replace("{0}", &all.len().to_string()), &line(&by.join(", ")), "");
            return;
        }
        for v in all { notify(&line(str(&v["author"])), &line(str(&v["title"])), str(&v["id"])); }
    }

    // ------------------------------------------------------------------ the clock
    /// Five times a second.
    pub fn extra_tick(&mut self) {
        self.follow_place();
        self.frame_tick();
        let every = if self.ex.busy { 1200 } else if self.w.global::<Nav>().get_page() == "downloads" { 4000 } else { 60_000 };
        if self.ex.looked.is_none_or(|t| t.elapsed() > Duration::from_millis(every)) { self.look_saves(); }
        self.chat_tick();
        self.room_tick();
        self.screen_tick();
        self.tell_titles();
        self.ask_arrows();
    }

    /// The settings changed.
    pub fn apply_more(&mut self) {
        let nav = self.w.global::<Nav>();
        nav.set_on_top(self.flag("onTop"));
        nav.set_hide_logo(self.flag("hideLogo"));
        nav.set_no_intro(self.flag("noIntro"));
        let p = self.w.global::<Player>();
        p.set_caption_scale((self.num("captionSize", 100.0) / 100.0).clamp(0.25, 4.0) as f32);
        p.set_caption_back((self.num("captionBg", 75.0) / 100.0).clamp(0.0, 1.0) as f32);
        p.set_caption_lift(self.num("captionLift", 0.0).clamp(-0.9, 0.9) as f32);
        p.set_caption_place(self.num("captionPos", 0.0) as i32);
        self.music.w.global::<crate::Music>().set_lyrics_at((self.num("lyricsAt", 45.0) / 100.0).clamp(0.1, 0.9) as f32);
        let away = engine::away().is_some();
        let s = self.w.global::<Side>();
        s.set_has_room(away);
        s.set_has_cast(away && !self.flag("hideCastButton"));
        self.receive(away && self.flag("castReceive"));
    }

    // ------------------------------------------------------------------ the sheet
    fn sheet(&mut self, on: On, title: &str) {
        self.ex.on = on;
        let s = self.w.global::<Sheet>();
        s.set_title(tr(title));
        s.set_text("".into());
        s.set_code("".into());
        s.set_state("".into());
        s.set_ok("".into());
        s.set_other("".into());
        s.set_bad(false);
        s.set_busy(false);
        s.set_can_back(false);
        s.set_rows(model(vec![]));
        s.set_open(true);
    }

    fn sheet_wrong(&self, text: &str) {
        let s = self.w.global::<Sheet>();
        s.set_busy(false);
        s.set_bad(true);
        s.set_state(tr(text));
    }

    /// A sheet for another part of the frame: `then` hears of the row chosen, and of its buttons as "ok" and "other".
    pub fn own_sheet(&mut self, title: &str, text: &str, rows: Vec<SheetRow>, ok: &str, other: &str, then: impl Fn(&mut Ui, &str) + 'static) {
        self.sheet(On::Own, title);
        self.ex.run += 1;
        self.ex.own = Some(Rc::new(then));
        let s = self.w.global::<Sheet>();
        if !text.is_empty() { s.set_text(tr(text)); }
        if !ok.is_empty() { s.set_ok(tr(ok)); }
        if !other.is_empty() { s.set_other(tr(other)); }
        s.set_rows(model(rows));
    }

    pub fn close_sheet(&mut self) {
        self.ex.own = None;
        self.ex.on = On::Nothing;
        self.ex.run += 1;
        self.w.global::<Sheet>().set_open(false);
    }

    fn sheet_chosen(&mut self, k: &str) {
        match self.ex.on {
            On::Save => self.save_chosen(k),
            On::SaveTrack => { self.ex.save.track = k.parse().unwrap_or(0); self.save_sheet(); }
            On::SaveWords => { self.ex.save.words = k.parse().ok(); self.save_sheet(); }
            On::Screens => self.send_to(k),
            On::Server => self.server_chosen(k),
            On::Room => match k {
                "open" => self.open_room(),
                "join" => { self.close_sheet(); self.ask(AskFor::RoomCode, "Join with a code", "The room's 6-letter code", true, "Join", false); }
                "name" => { self.close_sheet(); self.ask(AskFor::RoomName, "Your name for watching together", "", true, "OK", false); self.w.global::<Ask>().set_input(self.room_name().into()); }
                _ => {}
            },
            On::Own => if let Some(f) = self.ex.own.clone() { f(self, k); },
            On::Code | On::Nothing => {}
        }
    }

    // ------------------------------------------------------------------ saving a video
    pub fn save_video(&mut self, id: &str) {
        self.sheet(On::Save, "Save to this computer");
        self.w.global::<Sheet>().set_busy(true);
        self.ex.run += 1;
        let (run, id) = (self.ex.run, id.to_owned());
        bg(move || engine::call_raw("saveChoices", json!({ "id": id })), move |u, r| {
            if u.ex.run != run || u.ex.on != On::Save { return; }
            match r {
                Ok(v) if yes(&v["live"]) => u.sheet_wrong("A live stream can be saved once it is over"),
                Ok(v) if list(&v["tracks"]).is_empty() => u.sheet_wrong("Nothing to play"),
                Ok(v) => { u.ex.save = Save { of: v, ..Default::default() }; u.save_sheet(); }
                Err(e) => u.sheet_wrong(&e.text),
            }
        });
    }

    fn save_sheet(&mut self) {
        self.sheet(On::Save, "Save to this computer");
        let s = &self.ex.save;
        let (v, tracks, words) = (&s.of, list(&s.of["tracks"]), list(&s.of["captions"]));
        let track = &tracks[s.track.min(tracks.len() - 1)];
        let mut r = Vec::new();
        if tracks.len() > 1 { r.push(row("track", "volume-up", &trs("Audio track"), "", str(&track["name"]))); }
        if !words.is_empty() { r.push(row("words", "closed-caption-fill", &trs("Captions"), "", &s.words.and_then(|i| words.get(i)).map_or_else(|| trs("Off"), |c| str(&c["label"]).to_owned()))); }
        r.push(SheetRow { on: s.keep, switch: true, ..row("keep", "lock", &trs("Keep in the app"), &trs("It can be watched here even when it is gone from YouTube"), "") });
        r.push(head("Video"));
        for (i, f) in list(&v["video"]).iter().enumerate() {
            let sound = &track[if yes(&f["webm"]) { "opus" } else { "m4a" }];
            if sound.is_null() { continue; }
            r.push(row(&format!("v{i}"), "download", str(&f["label"]), &trs(str(&f["sub"])), &size(int(&f["size"]) + int(&sound["size"]))));
        }
        r.push(head("Audio only"));
        for (k, name) in [("m4a", "M4A"), ("opus", "Opus")] {
            if !track[k].is_null() { r.push(row(k, "music", &format!("{name} · {} kbps", int(&track[k]["kbps"])), "", &size(int(&track[k]["size"])))); }
        }
        self.w.global::<Sheet>().set_text(str(&v["title"]).into());
        self.w.global::<Sheet>().set_rows(model(r));
    }

    fn save_chosen(&mut self, k: &str) {
        match k {
            "keep" => { self.ex.save.keep = !self.ex.save.keep; self.save_sheet(); }
            "track" | "words" => {
                let of = k == "track";
                self.sheet(if of { On::SaveTrack } else { On::SaveWords }, if of { "Audio track" } else { "Captions" });
                let s = &self.ex.save;
                let mut r = Vec::new();
                if !of { r.push(SheetRow { on: s.words.is_none(), ..row("off", "", &trs("Off"), "", "") }); }
                for (i, x) in list(&s.of[if of { "tracks" } else { "captions" }]).iter().enumerate() {
                    let name = str(&x[if of { "name" } else { "label" }]);
                    r.push(SheetRow { on: if of { s.track == i } else { s.words == Some(i) }, ..row(&i.to_string(), "", name, "", "") });
                }
                self.w.global::<Sheet>().set_can_back(true);
                self.w.global::<Sheet>().set_rows(model(r));
            }
            _ => self.save_as(k),
        }
    }

    fn save_as(&mut self, k: &str) {
        let s = &self.ex.save;
        let (v, track) = (&s.of, &s.of["tracks"][s.track]);
        let picture = k.strip_prefix('v').and_then(|i| i.parse::<usize>().ok()).and_then(|i| list(&v["video"]).get(i));
        let words = picture.and(s.words).and_then(|i| list(&v["captions"]).get(i));
        let webm = picture.map_or(k == "opus", |f| yes(&f["webm"]));
        let sound = &track[if webm { "opus" } else { "m4a" }];
        let own = yes(&track["own"]);
        let more: Vec<&str> = [picture.map_or("", |f| str(&f["label"])), if own { "" } else { str(&track["name"]) }, words.map_or("", |c| str(&c["label"]))].into_iter().filter(|x| !x.is_empty()).collect();
        let name = file_name(str(&v["title"]));
        let name = if name.is_empty() { str(&v["id"]).to_owned() } else { name };
        let mut b = json!({
            "id": v["id"], "v": picture.map_or(json!(""), |f| f["itag"].clone()), "a": sound["itag"], "ext": match (picture.is_some(), webm) { (true, false) => "mp4", (false, false) => "m4a", _ => "webm" },
            "name": if more.is_empty() { name } else { format!("{name} ({})", more.join(", ")) }, "at": if own { "" } else { str(&track["id"]) }, "al": track["lang"],
            "sub": words.map_or("", |c| str(&c["label"])), "sl": words.map_or("", |c| str(&c["lang"])),
        });
        if let Some(f) = picture.filter(|_| s.keep) {
            b["keep"] = true.into();
            b["meta"] = json!({ "title": v["title"], "author": v["author"], "authorId": v["authorId"], "len": v["len"], "height": f["h"] });
        }
        self.w.global::<Sheet>().set_rows(model(vec![]));
        self.w.global::<Sheet>().set_busy(true);
        bg(move || engine::call_raw("save", b), |u, r| match r {
            Ok(v) => {
                u.close_sheet();
                u.ex.jobs.insert(str(&v["job"]).to_owned(), "new".into());
                u.ex.busy = true;
                u.look_saves();
                u.toast_do(&trs("Saving. It goes on while you watch something else"), "Downloads", 6, |u| u.go(Screen::Downloads));
            }
            Err(e) => u.sheet_wrong(&e.text),
        });
    }

    /// Saves → the page of them
    pub fn show_saves(&mut self) {
        let s = self.w.global::<Saves>();
        s.set_empty(tr("No saved files"));
        s.set_folder(str(&self.ex.desk["folder"]).into());
        s.set_loading(self.ex.looked.is_none());
        self.ex.saves_model = None;
        self.fill_saves();
        self.look_saves();
        self.ask_desk();
    }

    fn look_saves(&mut self) {
        if self.ex.looking { return; }
        self.ex.looking = true;
        self.ex.looked = Some(Instant::now());
        let page = self.w.global::<Nav>().get_page() == "downloads";
        bg(move || (engine::call_raw("saves", json!({})), page.then(|| engine::call_raw("kept", json!({})).ok()).flatten()), |u, (saves, kept)| {
            u.ex.looking = false;
            if let Some(k) = kept { u.ex.kept = k; }
            let Ok(all) = saves else { return };
            u.ex.saves = list(&all).to_vec();
            u.saves_changed();
            u.w.global::<Saves>().set_loading(false);
            if u.w.global::<Nav>().get_page() == "downloads" { u.fill_saves(); }
        });
    }

    /// What became of each since the last look.
    fn saves_changed(&mut self) {
        let mut on: Vec<&Value> = Vec::new();
        let mut say: Vec<Value> = Vec::new();
        for j in &self.ex.saves {
            let (job, now) = (str(&j["job"]), str(&j["status"]));
            if matches!(now, "wait" | "download" | "merge") { on.push(j); }
            let was = self.ex.jobs.insert(job.to_owned(), now.to_owned());
            if was.is_some_and(|w| w != now) && matches!(now, "done" | "error") { say.push(j.clone()); }
        }
        self.ex.busy = !on.is_empty();
        let s = self.w.global::<Saves>();
        let first = on.iter().find(|j| j["status"] != "wait").or(on.first());
        s.set_pill(first.map_or_else(String::new, |j| {
            let n = if on.len() > 1 { format!("  +{}", on.len() - 1) } else { String::new() };
            format!("{}%  {}{n}", int(&j["pct"]), str(&j["name"]))
        }).into());
        s.set_pill_at(first.map_or(0.0, |j| j["pct"].as_f64().unwrap_or(0.0) as f32 / 100.0));
        for j in say {
            let job = str(&j["job"]).to_owned();
            if j["status"] == "error" {
                self.toast_do(&format!("{} {}", trs("Couldn't save it:"), trs(str(&j["err"]))), "Try again", 10, move |u| u.save_tell("resume", &job));
            } else if !str(&j["warn"]).is_empty() {
                self.toast(&trs(str(&j["warn"])));
            } else if yes(&j["keep"]) {
                self.toast_do(&trs("Kept on this computer"), "Downloads", 8, |u| u.go(Screen::Downloads));
            } else {
                self.toast_do(&trs("Saved {0}").replace("{0}", str(&j["name"])), "Show in folder", 10, move |u| u.save_tell("show", &job));
            }
        }
    }

    fn save_tell(&mut self, what: &str, job: &str) {
        let (what, job) = (what.to_owned(), job.to_owned());
        if what == "remove" { self.ex.jobs.remove(&job); }
        bg(move || engine::call_raw("saveTell", json!({ "what": what, "job": job })), |u, r| {
            if let Err(e) = r { u.toast(&trs(&e.text)); }
            u.ex.looking = false;
            u.look_saves();
        });
    }

    fn fill_saves(&mut self) {
        let mut rows: Vec<SaveItem> = Vec::new();
        for j in &self.ex.saves {
            let (now, pct) = (str(&j["status"]), int(&j["pct"]).to_string());
            let line = match now {
                "wait" => trs("Waiting its turn"),
                "download" => trs("Downloading {0}%").replace("{0}", &pct),
                "merge" => trs("Putting picture and sound together…"),
                "paused" => trs("Paused · {0}%").replace("{0}", &pct),
                "error" => format!("{} {}", trs("Couldn't save it:"), trs(str(&j["err"]))),
                _ => trs(if yes(&j["keep"]) { "Kept on this computer" } else { "Saved" }),
            };
            let big = size(int(&j["size"]));
            rows.push(SaveItem {
                key: str(&j["job"]).into(), id: str(&j["id"]).into(), title: str(&j["name"]).into(), line: if big.is_empty() { line } else { format!("{line} · {big}") }.into(),
                pct: if matches!(now, "wait" | "download" | "merge" | "paused") { j["pct"].as_f64().unwrap_or(0.0) as f32 / 100.0 } else { -1.0 },
                bad: now == "error", go: match now { "wait" | "download" => "pause", "paused" | "error" => "resume", _ => "" }.into(),
                can_show: !str(&j["saved"]).is_empty(), can_remove: now != "merge", kept: false, head: false, thumb: Default::default(),
            });
        }
        let kept = list(&self.ex.kept["items"]);
        if !kept.is_empty() {
            let (used, max) = (size(int(&self.ex.kept["used"])), size(int(&self.ex.kept["max"])));
            rows.push(SaveItem { key: "kept".into(), title: tr("Kept in the app"), line: if max.is_empty() { used } else { format!("{used} / {max}") }.into(), head: true, pct: -1.0, ..Default::default() });
        }
        for v in kept {
            let parts: Vec<String> = [str(&v["author"]).to_owned(), if int(&v["len"]) > 0 { crate::dur(int(&v["len"])) } else { String::new() }, if int(&v["height"]) > 0 { format!("{}p", int(&v["height"])) } else { String::new() }, size(int(&v["size"]))]
                .into_iter().filter(|x| !x.is_empty()).collect();
            rows.push(SaveItem {
                key: format!("kept:{}", str(&v["id"])).into(), id: str(&v["id"]).into(), title: str(&v["title"]).into(), line: parts.join(" · ").into(), pct: -1.0, can_remove: true, kept: true, ..Default::default()
            });
        }
        // the same ones: changed where they are, with their pictures
        if let Some(m) = self.ex.saves_model.as_ref().filter(|m| m.row_count() == rows.len() && rows.iter().enumerate().all(|(i, r)| m.row_data(i).is_some_and(|o| o.key == r.key))) {
            for (i, mut r) in rows.into_iter().enumerate() {
                let Some(o) = m.row_data(i) else { continue };
                r.thumb = o.thumb.clone();
                if o != r { m.set_row_data(i, r); }
            }
            return;
        }
        let ids: Vec<String> = rows.iter().map(|r| r.id.to_string()).collect();
        let m = Rc::new(VecModel::from(rows));
        self.w.global::<Saves>().set_items(ModelRc::from(m.clone()));
        self.ex.saves_model = Some(m);
        let here = engine::here().origin;
        for (i, id) in ids.into_iter().enumerate().filter(|x| !x.1.is_empty()) { self.image(&format!("{here}/vi/{id}/mqdefault.jpg"), Img::Row(Slot::Saves, i, id.clone(), false)); }
    }

    pub fn put_save_picture(&self, i: usize, id: &str, img: slint::Image) {
        let Some(m) = &self.ex.saves_model else { return };
        let at = if m.row_data(i).is_some_and(|r| r.id == id) { Some(i) } else { (0..m.row_count()).find(|k| m.row_data(*k).is_some_and(|r| r.id == id)) };
        if let Some((k, mut r)) = at.and_then(|k| Some((k, m.row_data(k)?))) { r.thumb = img; m.set_row_data(k, r); }
    }

    /// Deleted once it was asked about.
    pub fn drop_kept(&mut self, id: String) {
        bg(move || engine::call_raw("keptRemove", json!({ "id": id })), |u, r| {
            if let Err(e) = r { u.toast(&trs(&e.text)); }
            u.ex.looking = false;
            u.look_saves();
        });
    }

    // ------------------------------------------------------------------ another screen
    pub fn cast_sheet(&mut self) {
        self.sheet(On::Screens, "Send where?");
        self.w.global::<Sheet>().set_busy(true);
        self.ex.run += 1;
        let (run, me) = (self.ex.run, my_id());
        bg(|| engine::call_raw("screens", json!({})), move |u, r| {
            if u.ex.run != run || u.ex.on != On::Screens { return; }
            let all = match r { Ok(v) => list(&v).iter().filter(|d| str(&d["id"]) != me).cloned().collect::<Vec<_>>(), Err(e) => { u.sheet_wrong(&e.text); return; } };
            let s = u.w.global::<Sheet>();
            s.set_busy(false);
            if all.is_empty() { s.set_text(tr("No other screen is there. Open your TubeHaus server on the TV, and let it be controlled")); }
            s.set_rows(model(all.iter().map(|d| row(str(&d["id"]), if yes(&d["tv"]) { "live-tv" } else { "cast" }, str(&d["name"]), "", "")).collect()));
            u.ex.screens = all;
        });
    }

    fn send_to(&mut self, id: &str) {
        let name = self.ex.screens.iter().find(|d| str(&d["id"]) == id).map_or_else(String::new, |d| str(&d["name"]).to_owned());
        let (video, pos) = (self.watch.video.id.clone(), self.player.state().pos_ms);
        if video.is_empty() { return; }
        self.close_sheet();
        self.player.pause();
        self.ex.screen = Some(Screen2 { id: id.to_owned(), name: name.clone(), asked: Instant::now(), pos: pos / 1000, video: video.clone() });
        self.w.global::<Side>().set_casting(trs("Playing on {0}").replace("{0}", &name).into());
        self.tell_screen(json!({ "type": "play", "id": video, "t": pos / 1000 }));
    }

    fn tell_screen(&mut self, cmd: Value) {
        let Some(s) = &self.ex.screen else { return };
        let b = json!({ "to": s.id, "cmd": cmd, "from": computer() });
        bg(move || engine::call_raw("screenTell", b), |u, r| if let Err(e) = r { u.toast(&trs(&e.text)); u.end_screen(false); });
    }

    fn end_screen(&mut self, resume: bool) {
        let Some(s) = self.ex.screen.take() else { return };
        self.w.global::<Side>().set_casting("".into());
        if resume && self.watch.video.id == s.video { self.player.seek(s.pos * 1000); }
    }

    fn cast_do(&mut self, k: &str) {
        match k {
            "back" => self.tell_screen(json!({ "type": "seek", "d": -10 })),
            "on" => self.tell_screen(json!({ "type": "seek", "d": 10 })),
            "toggle" => self.tell_screen(json!({ "type": "toggle" })),
            "stop" => { self.tell_screen(json!({ "type": "stop" })); self.end_screen(true); }
            _ => {}
        }
    }

    fn screen_tick(&mut self) {
        let Some(s) = &mut self.ex.screen else { return };
        if s.asked.elapsed() < Duration::from_secs(3) { return; }
        s.asked = Instant::now();
        let id = s.id.clone();
        bg(move || (engine::call_raw("screenSays", json!({ "id": id })), id), |u, (r, id)| {
            let Some(s) = u.ex.screen.as_mut().filter(|s| s.id == id) else { return };
            match r {
                Ok(v) => {
                    let n = &v["now"];
                    if str(&n["v"]) == s.video { s.pos = int(&n["pos"]); }
                    let text = trs("Playing on {0}").replace("{0}", &s.name);
                    let text = if int(&n["len"]) > 0 { format!("{text} · {} / {}", crate::dur(int(&n["pos"])), crate::dur(int(&n["len"]))) } else { text };
                    u.w.global::<Side>().set_casting(text.into());
                }
                // (it was switched off)
                Err(e) if e.kind == "UNAVAILABLE" => { u.toast(&trs("The other screen is gone")); u.end_screen(true); }
                Err(_) => {}
            }
        });
    }

    /// This window as a screen others may send to (Settings → System).
    fn receive(&mut self, on: bool) {
        if on == self.ex.receiving { return; }
        self.ex.receiving = on;
        if on { receive_next(my_id(), -1); }
    }

    fn told(&mut self, c: &Value) {
        let st = self.player.state();
        match str(&c["type"]) {
            "play" => {
                let id = str(&c["id"]).to_owned();
                self.come();
                if int(&c["t"]) > 0 { self.pg.start_at = Some((id.clone(), int(&c["t"]))); }
                self.open_id(&id);
            }
            "toggle" => self.player.toggle(),
            "pause" => self.player.pause(),
            "resume" => self.player.play(),
            "stop" => { self.player.pause(); if matches!(self.stack.last(), Some(Screen::Watch(_))) { self.back(); } }
            "seek" => self.player.seek((if c["to"].is_null() { st.pos_ms + int(&c["d"]) * 1000 } else { int(&c["to"]) * 1000 }).clamp(0, st.len_ms.max(0))),
            _ => {}
        }
    }

    // ------------------------------------------------------------------ the live chat
    /// A video left: its chat goes with it. (A room stays.)
    pub fn side_new_video(&mut self) {
        self.ex.chat = Chat::default();
        self.ex.chat_lines = None;
        let s = self.w.global::<Side>();
        s.set_has_chat(false);
        if s.get_kind() == "chat" { s.set_kind("".into()); s.set_lines(model(vec![])); }
    }

    pub fn side_details(&mut self, d: &Details) {
        let Some(token) = d.chat.clone().filter(|t| !t.is_empty()) else { return };
        // (the messages are comments too)
        if self.flag("hideComments") { return; }
        self.ex.chat = Chat { first: token.clone(), next: Some(token), replay: d.chat_replay, ..Default::default() };
        let s = self.w.global::<Side>();
        s.set_has_chat(true);
        s.set_chat_replay(d.chat_replay);
        if s.get_kind() == "" && self.ex.chat_open.unwrap_or(!d.chat_replay && !self.flag("calm")) { self.open_chat(); }
    }

    fn open_chat(&mut self) {
        let m = self.ex.chat_lines.get_or_insert_with(|| Rc::new(VecModel::default())).clone();
        let s = self.w.global::<Side>();
        s.set_kind("chat".into());
        s.set_title(tr(if self.ex.chat.replay { "Chat replay" } else { "Live chat" }));
        s.set_empty(tr("Nothing has been said yet"));
        s.set_loading(m.row_count() == 0 && !self.ex.chat.replay);
        s.set_lines(ModelRc::from(m));
        s.set_tick(s.get_tick() + 1);
        self.ex.chat.due = None;
    }

    fn chat_tick(&mut self) {
        if self.w.global::<Side>().get_kind() != "chat" || self.w.global::<Nav>().get_page() != "watch" { return; }
        let here = self.player.state().pos_ms;
        let c = &mut self.ex.chat;
        if c.due.is_some_and(|t| t > Instant::now()) { return; }
        c.due = Some(Instant::now() + Duration::from_millis(400));
        if c.replay {
            // gone somewhere else in the video: from there on
            let last = c.ahead.back().map(|m| int(&m["offsetMs"])).or(c.shown.back().copied()).unwrap_or(-1);
            if c.shown.front().is_some_and(|f| here < f - 5000 || here > last + 60_000) {
                *c = Chat { first: c.first.clone(), next: Some(c.first.clone()), replay: true, asking: c.asking, ..Default::default() };
                if let Some(m) = &self.ex.chat_lines { m.set_vec(vec![]); }
            }
            let mut out = Vec::new();
            while self.ex.chat.ahead.front().is_some_and(|m| int(&m["offsetMs"]) <= here) { out.extend(self.ex.chat.ahead.pop_front()); }
            self.chat_add(out);
        }
        let c = &mut self.ex.chat;
        if c.asking || (c.replay && c.ahead.back().map_or(-1, |m| int(&m["offsetMs"])) >= here + 15_000) { return; }
        let Some(token) = c.next.clone() else { return };
        c.asking = true;
        let (wg, replay) = (self.wgen, c.replay);
        bg(move || engine::call_raw("chat", json!({ "token": token, "replay": replay, "t": here })), move |u, r| {
            if u.wgen != wg { return; }
            u.w.global::<Side>().set_loading(false);
            let c = &mut u.ex.chat;
            c.asking = false;
            match r {
                Ok(v) => {
                    let new: Vec<Value> = list(&v["items"]).iter().filter(|m| c.seen.insert(str(&m["id"]).to_owned())).cloned().collect();
                    c.next = v["next"].as_str().map(str::to_owned);
                    if replay {
                        c.ahead.extend(new);
                        c.ahead.make_contiguous().sort_by_key(|m| int(&m["offsetMs"]));
                    } else {
                        c.due = Some(Instant::now() + Duration::from_millis(int(&v["waitMs"]).clamp(1000, 30_000) as u64));
                        u.chat_add(new);
                    }
                }
                Err(_) => { c.due = Some(Instant::now() + Duration::from_secs(5)); u.w.global::<Side>().set_empty(tr("The chat couldn't be loaded")); }
            }
        });
    }

    fn chat_add(&mut self, all: Vec<Value>) {
        let Some(m) = self.ex.chat_lines.clone() else { return };
        if all.is_empty() { return; }
        // (a fast chat: the last ones only)
        for v in &all[all.len().saturating_sub(200)..] {
            self.ex.chat.shown.push_back(int(&v["offsetMs"]));
            let id = str(&v["id"]).to_owned();
            m.push(SideLine { id: id.as_str().into(), author: str(&v["author"]).into(), text: str(&v["text"]).into(), paid: str(&v["paid"]).into(), note: false, photo: Default::default() });
            self.image(str(&v["photo"]), Img::Row(Slot::Side, m.row_count() - 1, id, false));
        }
        while m.row_count() > 200 { m.remove(0); self.ex.chat.shown.pop_front(); }
        let s = self.w.global::<Side>();
        s.set_tick(s.get_tick() + 1);
    }

    pub fn put_side_picture(&self, i: usize, id: &str, img: slint::Image) {
        let Some(m) = &self.ex.chat_lines else { return };
        // (the first ones went meanwhile: it is further up)
        let at = (0..=i.min(m.row_count().saturating_sub(1))).rev().find(|k| m.row_data(*k).is_some_and(|r| r.id == id));
        if let Some((k, mut r)) = at.and_then(|k| Some((k, m.row_data(k)?))) { r.photo = img; m.set_row_data(k, r); }
    }

    // ------------------------------------------------------------------ watching together
    fn room_name(&self) -> String {
        let n = str(&keep::part("server")["name"]).to_owned();
        if n.is_empty() { self.ex.user.clone() } else { n }
    }

    fn room_button(&mut self) {
        if self.ex.room.is_some() { self.show_room(); return; }
        self.sheet(On::Room, "Watch together");
        let name = self.room_name();
        self.w.global::<Sheet>().set_rows(model(vec![
            row("open", "add", &trs("Open a watch-together room"), &trs("Everyone in it sees the same moment"), ""),
            row("join", "link", &trs("Join with a code"), "", ""),
            row("name", "person", &trs("Your name for watching together"), "", &name),
        ]));
    }

    fn open_room(&mut self) {
        let st = self.player.state();
        let b = json!({ "v": self.watch.video.id, "t": st.pos_ms as f64 / 1000.0, "playing": st.playing, "name": self.room_name() });
        self.enter_room("roomOpen", b);
    }
    pub fn join_room(&mut self, code: &str) {
        // (or its whole link)
        let code = code.split_once("party=").map_or(code, |x| x.1);
        let code: String = code.chars().filter(char::is_ascii_alphanumeric).take(6).collect::<String>().to_uppercase();
        if code.len() != 6 { self.toast(&trs("That room is closed")); return; }
        self.enter_room("roomJoin", json!({ "code": code, "name": self.room_name() }));
    }
    pub fn name_me(&mut self, name: &str) { let n = line(name); keep::change("server", |s| s["name"] = n.into()); self.room_button(); }

    fn enter_room(&mut self, what: &'static str, b: Value) {
        self.leave_room(true);
        bg(move || engine::call_raw(what, b), move |u, r| match r {
            Ok(v) => {
                u.close_sheet();
                let far = Instant::now() + Duration::from_secs(if what == "roomJoin" { 5 } else { 1 });
                u.ex.room = Some(Room {
                    code: str(&v["code"]).to_owned(), me: str(&v["me"]).to_owned(), seq: -1, video: String::new(), playing: false, at: 0, looked: Instant::now(), quiet: far, want: None,
                    ahead: 0.0, reacted: v["now"].as_f64().unwrap_or(0.0),
                });
                u.show_room();
                u.room_says(&v, what == "roomJoin");
                u.wait_room();
            }
            Err(e) => { u.close_sheet(); u.toast(&trs(&e.text)); }
        });
    }

    fn show_room(&mut self) {
        let Some(r) = &self.ex.room else { return };
        let s = self.w.global::<Side>();
        s.set_kind("room".into());
        s.set_title(tr("Watch together"));
        s.set_code(r.code.as_str().into());
        s.set_empty(tr("Send the link to the people you want to watch with"));
        s.set_loading(false);
        s.set_in_room(true);
        // (its lines come with the next word from it)
        s.set_lines(model(vec![]));
    }

    fn wait_room(&mut self) {
        let Some(r) = &self.ex.room else { return };
        let (code, me, since) = (r.code.clone(), r.me.clone(), r.seq);
        bg(move || {
            let v = engine::call_raw("roomWait", json!({ "code": code, "me": me, "since": since }));
            if v.as_ref().is_err_and(|e| e.kind != "UNAVAILABLE") { std::thread::sleep(Duration::from_secs(3)); }
            (v, code)
        }, |u, (v, code)| {
            if u.ex.room.as_ref().is_none_or(|r| r.code != code) { return; }
            match v {
                Ok(v) => u.room_says(&v, true),
                Err(e) if e.kind == "UNAVAILABLE" => { u.toast(&trs("That room is closed")); u.leave_room(false); return; }
                Err(_) => {}
            }
            u.wait_room();
        });
    }

    fn room_says(&mut self, v: &Value, follow: bool) {
        let me = str(&v["me"]).to_owned();
        let Some(r) = &mut self.ex.room else { return };
        let new = int(&v["seq"]) != r.seq;
        r.seq = int(&v["seq"]);
        r.ahead = v["now"].as_f64().map_or(r.ahead, |n| n - clock());
        let (st, first) = (&v["state"], r.video.is_empty());
        let (video, playing) = (str(&st["v"]).to_owned(), yes(&st["playing"]));
        let turned = !first && r.playing != playing && r.video == video;
        (r.video, r.playing) = (video.clone(), playing);
        let theirs = str(&st["by"]) != me;
        let reacted = r.reacted;
        if let Some(last) = list(&v["reacts"]).iter().rfind(|x| x["at"].as_f64().unwrap_or(0.0) > reacted) {
            r.reacted = last["at"].as_f64().unwrap_or(reacted);
            let s = self.w.global::<Side>();
            s.set_burst(str(&last["e"]).into());
            s.set_burst_tick(s.get_burst_tick() + 1);
        }
        if follow && new && theirs && !video.is_empty() {
            r.want = Some((st["t"].as_f64().unwrap_or(0.0), st["at"].as_f64().unwrap_or(0.0), playing));
            r.quiet = Instant::now() + Duration::from_millis(1200);
            if self.watch.video.id != video || self.player.stream().is_none() { self.open_id(&video); }
            if turned && !str(&st["from"]).is_empty() {
                self.toast(&trs("{0} {1}").replace("{0}", str(&st["from"])).replace("{1}", &trs(if playing { "played" } else { "paused" })));
            }
        }
        let names: Vec<&str> = list(&v["members"]).iter().map(str).collect();
        let lines: Vec<SideLine> = list(&v["chat"]).iter().map(|c| SideLine { author: str(&c["name"]).into(), text: str(&c["text"]).into(), ..Default::default() }).collect();
        let s = self.w.global::<Side>();
        s.set_people(format!("{} · {}", trs("{0} watching").replace("{0}", &names.len().to_string()), names.join(", ")).into());
        if s.get_kind() == "room" && (!lines.is_empty() || s.get_lines().row_count() > 0) {
            s.set_lines(model(lines));
            s.set_tick(s.get_tick() + 1);
        }
    }

    /// Keeps up with the room, and tells it what was done here.
    fn room_tick(&mut self) {
        let Some(r) = &mut self.ex.room else { return };
        let (st, video) = (self.player.state(), self.watch.video.id.clone());
        let there = self.player.stream().is_some_and(|s| s.id == video) && st.first_frame && !st.ended;
        let playing = st.playing || st.buffering;
        if let Some((t, at, on)) = r.want.filter(|_| there && r.video == video) {
            let to = if on { t + (clock() + r.ahead - at).max(0.0) } else { t };
            if (to - st.pos_ms as f64 / 1000.0).abs() > 1.5 { self.player.seek((to * 1000.0) as i64); r.at = (to * 1000.0) as i64; } else { r.at = st.pos_ms; }
            if on != playing { if on { self.player.play(); } else { self.player.pause(); } }
            (r.want, r.playing, r.looked) = (None, on, Instant::now());
            r.quiet = Instant::now() + Duration::from_millis(1200);
            return;
        }
        let speed = self.player_speed_now();
        let Some(r) = &mut self.ex.room else { return };
        // where it would be by itself
        let by_itself = r.at + if playing { (r.looked.elapsed().as_millis() as f64 * speed) as i64 } else { 0 };
        let jumped = there && (st.pos_ms - by_itself).abs() > 2500 && !st.buffering;
        (r.at, r.looked) = (st.pos_ms, Instant::now());
        if !there || r.want.is_some() || Instant::now() < r.quiet { return; }
        if r.video == video && r.playing == playing && !jumped { return; }
        (r.video, r.playing) = (video.clone(), playing);
        r.quiet = Instant::now() + Duration::from_millis(400);
        let b = json!({ "code": r.code, "me": r.me, "v": video, "t": st.pos_ms as f64 / 1000.0, "playing": playing });
        bg(move || engine::call_raw("roomTell", b), |_, _| {});
    }

    fn room_tell(&mut self, k: &str, v: &str) {
        let Some(r) = &self.ex.room else { return };
        let mut b = json!({ "code": r.code, "me": r.me });
        b[k] = v.into();
        bg(move || engine::call_raw("roomTell", b), |u, r| if let Err(e) = r { u.toast(&trs(&e.text)); });
    }

    pub fn leave_room(&mut self, say: bool) {
        let Some(r) = self.ex.room.take() else { return };
        let b = json!({ "code": r.code, "me": r.me, "leave": true });
        if say { std::thread::spawn(move || { let _ = engine::call_raw("roomTell", b); }); } else { engine::later(move || { let _ = engine::call_raw("roomTell", b); }); }
        let s = self.w.global::<Side>();
        s.set_in_room(false);
        s.set_burst("".into());
        if s.get_kind() == "room" { s.set_kind("".into()); }
    }

    // ------------------------------------------------------------------ a server of one's own
    pub fn server_sheet(&mut self) {
        let Some(p) = engine::away() else { self.ask_server(); return };
        self.sheet(On::Server, "My server");
        self.w.global::<Sheet>().set_text(p.origin.as_str().into());
        let user = self.ex.user.clone();
        self.w.global::<Sheet>().set_rows(model(vec![
            if user.is_empty() { row("sign", "lock", &trs("Sign in with a code"), "", "") } else { row("out", "person", &trs("Sign out"), "", &user) },
            row("other", "link", &trs("Another address"), "", ""),
            row("home", "home", &trs("Back to this computer"), &trs("The address is kept for another time"), ""),
        ]));
    }

    fn ask_server(&mut self) {
        self.ask(AskFor::Server, "My server", "The address of your own TubeHaus server. The app then shows what is on it: its library, its accounts.", true, "Connect", false);
        self.w.global::<Ask>().set_input(str(&self.ex.desk["server"]).into());
    }

    pub fn use_server(&mut self, address: &str) {
        let a = address.to_owned();
        if a.is_empty() { return; }
        self.toast(&trs("Connecting to your server…"));
        bg(move || -> engine::Got<(Value, String, String, Value)> {
            let d = engine::call_raw("deskDo", json!({ "what": "server", "with": { "address": a } }))?;
            let origin = str(&d["server"]).to_owned();
            let cookie = cookie_of(&origin);
            let me = engine::call_raw("serverIs", json!({ "origin": origin, "cookie": cookie }))?;
            Ok((d, origin, cookie, me))
        }, |u, r| match r {
            Ok((d, origin, cookie, me)) => { u.desk_is(d); u.at_server(origin, cookie, &me, true); }
            Err(e) => u.toast(&trs(&e.text)),
        });
    }

    /// The server answers from now on.
    fn at_server(&mut self, origin: String, cookie: String, me: &Value, go: bool) {
        self.left_watch();
        engine::go_away(Some(engine::Place { origin: origin.clone(), cookie }));
        self.ex.user = me["user"].as_str().or(me["user"]["name"].as_str()).unwrap_or("").to_owned();
        self.moved();
        if yes(&me["accounts"]) && self.ex.user.is_empty() { self.sign_in(origin); }
        else if go { self.toast(&trs("Connected to {0}").replace("{0}", &origin)); }
        if go { self.go(Screen::Home); }
    }

    /// Everything known came from somewhere else.
    fn moved(&mut self) {
        self.leave_room(false);
        self.ex.screen = None;
        self.w.global::<Side>().set_casting("".into());
        self.channel = None;
        self.channel_tab_of.clear();
        self.guide_subs.set_vec(vec![]);
        bridge::forget();
        self.pg.lib_sig = Default::default();
        self.refresh_store(true);
        self.fill_guide();
        // (the song that plays plays on; the pages are the other place's)
        self.music.stack.clear();
        if self.music_shown() { self.music_go(crate::music::Page::Home); }
    }

    fn server_chosen(&mut self, k: &str) {
        self.close_sheet();
        match k {
            "sign" => if let Some(p) = engine::away() { self.sign_in(p.origin); },
            "other" => self.ask_server(),
            "out" => bg(|| engine::call_raw("signOut", json!({})), |u, _| {
                let Some(p) = engine::away() else { return };
                keep_cookie(&p.origin, "");
                u.ex.user.clear();
                engine::go_away(Some(engine::Place { origin: p.origin, cookie: String::new() }));
                u.moved();
                u.go(Screen::Home);
            }),
            "home" => {
                self.left_watch();
                self.player.stop();
                engine::go_away(None);
                self.ex.user.clear();
                self.moved();
                self.desk_do("home", json!({}));
                self.go(Screen::Home);
            }
            _ => {}
        }
    }

    /// A code, to be allowed in a browser that is signed in there. (No password is typed into this app.)
    fn sign_in(&mut self, origin: String) {
        self.ex.code = Code { cookie: cookie_of(&origin), origin, ..Default::default() };
        self.new_code();
    }

    fn new_code(&mut self) {
        self.sheet(On::Code, "Sign in with a code");
        self.w.global::<Sheet>().set_busy(true);
        self.ex.run += 1;
        let run = self.ex.run;
        let a = json!({ "origin": self.ex.code.origin, "cookie": self.ex.code.cookie });
        bg(move || engine::call_raw("codeAsk", a), move |u, r| {
            if u.ex.run != run || u.ex.on != On::Code { return; }
            let v = match r {
                Ok(v) => v,
                Err(e) => { u.sheet_wrong(&e.text); u.w.global::<Sheet>().set_ok(tr("Get a new code")); return; }
            };
            let c = &mut u.ex.code;
            (c.code, c.cookie, c.app) = (str(&v["code"]).to_owned(), str(&v["cookie"]).to_owned(), yes(&v["app"]));
            (c.ends, c.every) = (now_secs() + int(&v["expires_in"]).max(30), int(&v["interval"]).clamp(2, 30));
            let shown = if c.code.len() == 8 { format!("{}-{}", &c.code[..4], &c.code[4..]) } else { c.code.clone() };
            let s = u.w.global::<Sheet>();
            s.set_busy(false);
            s.set_text(trs("Go to {0} on a phone or computer that is signed in there, and enter this code").replace("{0}", &format!("{}/activate", c.origin)).into());
            s.set_code(shown.into());
            s.set_state(tr("Waiting for you to allow it…"));
            s.set_other(tr("Copy link"));
            s.set_ok(tr("Open in the browser"));
            u.code_later(run);
        });
    }

    fn code_later(&self, run: u64) { slint::Timer::single_shot(Duration::from_secs(self.ex.code.every as u64), move || with(move |u| u.code_look(run))); }

    fn code_look(&mut self, run: u64) {
        if self.ex.run != run || self.ex.on != On::Code { return; }
        let a = json!({ "origin": self.ex.code.origin, "cookie": self.ex.code.cookie, "app": self.ex.code.app, "code": self.ex.code.code });
        bg(move || engine::call_raw("codeSays", a), move |u, r| {
            if u.ex.run != run || u.ex.on != On::Code { return; }
            match r {
                Ok(v) if v["state"] == "ok" => {
                    let origin = u.ex.code.origin.clone();
                    let cookie = if u.ex.code.app { str(&v["cookie"]).to_owned() } else { join(&u.ex.code.cookie, str(&v["cookie"])) };
                    keep_cookie(&origin, &cookie);
                    let user = v["user"].as_str().or(v["user"]["name"].as_str()).unwrap_or("").to_owned();
                    u.close_sheet();
                    engine::go_away(Some(engine::Place { origin, cookie }));
                    u.ex.user = user.clone();
                    u.moved();
                    u.go(Screen::Home);
                    u.toast(&trs("Signed in as {0}").replace("{0}", &user));
                }
                Ok(v) if v["state"] == "denied" => {
                    let s = u.w.global::<Sheet>();
                    s.set_code("".into());
                    s.set_other("".into());
                    s.set_ok(tr("Get a new code"));
                    u.sheet_wrong("It wasn't allowed");
                }
                // the code is over: a new one, a few times
                Err(e) if e.kind == "UNAVAILABLE" => {
                    u.ex.code.renewed += 1;
                    if u.ex.code.renewed <= 3 { u.new_code(); } else { u.close_sheet(); }
                }
                Err(e) => { if e.kind == "OTHER" { u.ex.code.every = (u.ex.code.every + 3).min(30); } u.code_later(run); }
                Ok(_) => {
                    let left = u.ex.code.ends - now_secs();
                    if left > 0 { u.w.global::<Sheet>().set_state(format!("{} {}", trs("Waiting for you to allow it…"), trs("The code expires in {0}").replace("{0}", &crate::dur(left))).into()); }
                    u.code_later(run);
                }
            }
        });
    }

    fn sheet_done(&mut self, other: bool) {
        if self.ex.on == On::Own { self.sheet_chosen(if other { "other" } else { "ok" }); return; }
        if self.ex.on != On::Code { self.close_sheet(); return; }
        if self.ex.code.code.is_empty() || self.w.global::<Sheet>().get_code().is_empty() { self.new_code(); return; }
        let at = format!("{}/activate?c={}", self.ex.code.origin, self.ex.code.code);
        if other { crate::copy_text(&at); self.toast(&trs("Link copied")); } else { crate::open_url(&at); }
    }

    // ------------------------------------------------------------------ a stream that hasn't begun
    pub fn not_begun(&mut self, id: &str) {
        let on = list(&self.ex.desk["remind"]).iter().any(|x| str(x) == id);
        let id = id.to_owned();
        self.toast_do(&trs("This hasn't started yet"), if on { "Turn the reminder off" } else { "Remind me when it starts" }, 15, move |_| {
            bg(move || engine::call_raw("deskDo", json!({ "what": "remind", "with": { "id": id, "on": !on } })), move |u, r| match r {
                Ok(d) => { u.desk_is(d); u.toast(&trs(if on { "The reminder is off" } else { "You'll hear when it starts, while the app is open" })); }
                Err(e) => u.toast(&trs(&e.text)),
            });
        });
    }

    // ------------------------------------------------------------------ titles in the person's language
    /// The title as it is shown.
    pub fn title(&self, t: &str) -> String {
        if !self.flag("trTitles") || !foreign(t, &keep::language()) { return t.to_owned(); }
        if let Some(x) = self.ex.titles.get(t) { return x.clone(); }
        let mut all = self.ex.untold.borrow_mut();
        if all.len() < 400 && !all.iter().any(|x| x == t) { all.push(t.to_owned()); }
        t.to_owned()
    }

    fn tell_titles(&mut self) {
        if self.ex.telling || self.ex.untold.borrow().is_empty() { return; }
        self.ex.telling = true;
        let q: Vec<String> = { let mut all = self.ex.untold.borrow_mut(); let n = all.len().min(40); all.drain(..n).collect() };
        bg(move || (engine::call_raw("translate", json!({ "q": q })), q), |u, (r, q)| {
            u.ex.telling = false;
            let Ok(v) = r else { return };
            if u.ex.titles.len() > 5000 { u.ex.titles.clear(); }
            let new: HashMap<String, String> = q.into_iter().zip(list(&v["t"])).map(|(was, now)| { let now = str(now); let now = if now.is_empty() { was.clone() } else { now.to_owned() }; (was, now) }).collect();
            for m in [&u.items, &u.shorts_row, &u.related, &u.queue_model, &u.pg.you_hist] {
                for i in 0..m.row_count() {
                    let Some(mut row) = m.row_data(i) else { continue };
                    if let Some(now) = new.get(row.title.as_str()).filter(|n| n.as_str() != row.title.as_str()) { row.title = now.as_str().into(); m.set_row_data(i, row); }
                }
            }
            let w = u.w.global::<Watch>();
            if let Some(now) = new.get(w.get_title().as_str()) { w.set_title(now.as_str().into()); }
            u.ex.titles.extend(new);
        });
    }

    /// A video's title: DeArrow's when people wrote a better one (Settings → Integrations), in the person's language.
    pub fn title_of(&self, v: &Video) -> String {
        if self.flag("dearrow") && v.id.len() == 11 && !v.short {
            match self.ex.arrows.get(&v.id) {
                Some((t, _)) if !t.is_empty() => return self.title(t),
                Some(_) => {}
                None => { let mut due = self.ex.arrows_due.borrow_mut(); if due.len() < 300 && !due.contains(&v.id) { due.push(v.id.clone()); } }
            }
        }
        self.title(&v.title)
    }

    pub fn thumb_of(&self, v: &Video) -> String {
        match self.ex.arrows.get(&v.id) {
            Some((_, Some(at))) if self.flag("dearrow") && self.flag("dearrowThumbs") => arrow_picture(&v.id, *at),
            _ => v.thumb(),
        }
    }

    /// Those not asked about yet, some at a time.
    fn ask_arrows(&mut self) {
        if self.ex.arrowing || self.ex.arrows_due.borrow().is_empty() { return; }
        self.ex.arrowing = true;
        let ids: Vec<String> = { let mut due = self.ex.arrows_due.borrow_mut(); let n = due.len().min(8); due.drain(..n).collect() };
        bg(move || {
            let all: Vec<_> = ids.into_iter().map(|id| std::thread::spawn(move || { let v = engine::call_raw("dearrow", json!({ "id": id })).unwrap_or(Value::Null); (id, v) })).collect();
            all.into_iter().filter_map(|t| t.join().ok()).collect::<Vec<_>>()
        }, |u, got| {
            u.ex.arrowing = false;
            if u.ex.arrows.len() > 5000 { u.ex.arrows.clear(); }
            let pictures = u.flag("dearrowThumbs") && !u.flag("hideThumbs");
            for (id, v) in got {
                let (title, at) = (str(&v["title"]).to_owned(), v["timeSec"].as_f64());
                u.ex.arrows.insert(id.clone(), (title.clone(), at));
                if title.is_empty() && at.is_none() { continue; }
                for (slot, m) in [(Slot::List, &u.items), (Slot::Related, &u.related), (Slot::Queue, &u.queue_model), (Slot::YouHist, &u.pg.you_hist)] {
                    for i in 0..m.row_count() {
                        let Some(mut row) = m.row_data(i).filter(|r| r.id == id) else { continue };
                        if !title.is_empty() { row.title = u.title(&title).into(); m.set_row_data(i, row); }
                        if let Some(at) = at.filter(|_| pictures) { u.image(&arrow_picture(&id, at), Img::Row(slot, i, id.clone(), false)); }
                    }
                }
            }
        });
    }

    // ------------------------------------------------------------------ captions in another language
    pub fn captions_in(&mut self, lang: String) {
        let id = self.watch.video.id.clone();
        self.watch.caption = None;
        self.watch.cues.clear();
        self.watch.caption_in = lang.clone();
        self.w.global::<Player>().set_captions_on(true);
        self.toast(&trs("Translating the captions…"));
        captions_part(self.wgen, id, lang, 0);
    }
}

fn arrow_picture(id: &str, at: f64) -> String { format!("https://dearrow-thumb.ajay.app/api/v1/getThumbnail?videoID={id}&time={at}") }

/// A part of the translated captions, and the next as long as there is more to come.
fn captions_part(wg: u64, id: String, lang: String, tries: u32) {
    bg(move || (engine::call_raw("captionIn", json!({ "id": id, "lang": lang })), id, lang), move |u, (r, id, lang)| {
        if u.wgen != wg || u.watch.caption_in != lang { return; }
        match r {
            Ok(v) => {
                let cues = crate::watch::parse_vtt(str(&v["text"]));
                if !cues.is_empty() { u.watch.cues = cues; u.fill_player_menus(); }
                if !yes(&v["done"]) && tries < 200 { slint::Timer::single_shot(Duration::from_millis(1500), move || captions_part(wg, id, lang, tries + 1)); }
            }
            Err(e) => { u.watch.caption_in.clear(); u.w.global::<Player>().set_captions_on(false); u.toast(&trs(&e.text)); }
        }
    });
}

fn receive_next(id: String, since: i64) {
    let place = engine::away();
    bg(move || {
        let r = engine::call_raw("screenWait", json!({ "id": id, "since": since, "name": computer() }));
        if r.is_err() { std::thread::sleep(Duration::from_secs(5)); }
        (r, id)
    }, move |u, (r, id)| {
        if !u.ex.receiving || engine::away().map(|p| p.origin) != place.map(|p| p.origin) { if u.ex.receiving { receive_next(id, -1); } return; }
        let mut next = since;
        if let Ok(v) = r {
            next = int(&v["seq"]);
            // (what was sent before this window was there isn't for it)
            for c in list(&v["cmds"]) { u.told(&c["cmd"]); }
        }
        let st = u.player.state();
        let now = json!({ "id": id, "v": u.watch.video.id, "pos": st.pos_ms / 1000, "len": st.len_ms / 1000, "playing": st.playing, "ended": st.ended, "title": u.watch.video.title });
        engine::later(move || { let _ = engine::call_raw("screenIs", now); });
        receive_next(id, next);
    });
}

fn cookie_of(origin: &str) -> String { str(&keep::part("server")["cookies"][origin]).to_owned() }
fn keep_cookie(origin: &str, cookie: &str) {
    keep::change("server", |s| {
        if !s["cookies"].is_object() { s["cookies"] = json!({}); }
        s["cookies"][origin] = cookie.into();
    });
    keep::flush();
}

/// One line, without what a notification would trip over.
fn line(s: &str) -> String { s.split_whitespace().collect::<Vec<_>>().join(" ").chars().take(200).collect() }

/// Is a title written in letters somebody who reads `lang` may not read? (Between languages in the same letters that can't be told.)
fn foreign(t: &str, lang: &str) -> bool {
    let of = |c: char| match c as u32 {
        0x41..=0x5A | 0x61..=0x7A | 0xC0..=0x24F | 0x1E00..=0x1EFF => 'l',
        0xAC00..=0xD7A3 | 0x1100..=0x11FF | 0x3130..=0x318F => 'k',
        0x3040..=0x30FF => 'j',
        0x3400..=0x9FFF => 'h',
        0x400..=0x52F => 'c',
        0x600..=0x6FF | 0x750..=0x77F => 'a',
        0x900..=0x97F => 'd',
        0x980..=0x9FF => 'b',
        _ => 'x',
    };
    let mine = match lang.split('-').next().unwrap_or("") { "ko" => "k", "ja" => "jh", "zh" => "h", "ru" | "uk" => "c", "ar" => "a", "hi" => "d", "bn" => "b", _ => "" };
    let all: Vec<char> = t.chars().filter(|c| c.is_alphabetic()).map(of).collect();
    if all.len() < 2 { return false; }
    if mine.is_empty() { return all.iter().filter(|c| **c != 'l').count() >= 2; }
    (all.iter().filter(|c| mine.contains(**c)).count() as f64) < all.len() as f64 * 0.3
}

/// A notification of the system's own; a click on it opens the video.
pub fn notify(title: &str, text: &str, id: &str) {
    let (title, text, id) = (title.to_owned(), text.to_owned(), id.to_owned());
    std::thread::spawn(move || if let Err(e) = say(&title, &text, &id) { bridge::note(&format!("notification: {e}")); });
}

#[cfg(windows)]
fn say(title: &str, text: &str, id: &str) -> std::io::Result<()> {
    const SAY: &str = "[void][Windows.UI.Notifications.ToastNotificationManager,Windows.UI.Notifications,ContentType=WindowsRuntime];\
        [void][Windows.Data.Xml.Dom.XmlDocument,Windows.Data.Xml.Dom,ContentType=WindowsRuntime];\
        $k='HKCU:\\Software\\Classes\\AppUserModelId\\TubeHaus';if(!(Test-Path $k)){[void](New-Item $k -Force)};\
        Set-ItemProperty $k DisplayName 'TubeHaus';if(Test-Path $env:TH_ICON){Set-ItemProperty $k IconUri $env:TH_ICON};\
        $x=New-Object Windows.Data.Xml.Dom.XmlDocument;$x.LoadXml($env:TH_NOTE);\
        [Windows.UI.Notifications.ToastNotificationManager]::CreateToastNotifier('TubeHaus').Show([Windows.UI.Notifications.ToastNotification]::new($x))";
    let icon = crate::data_dir().join("icon.png");
    if !icon.is_file() { std::fs::write(&icon, include_bytes!("../icon.png"))?; }
    let plain = |s: &str| s.replace('&', "&amp;").replace('<', "&lt;").replace('>', "&gt;").replace('"', "&quot;").chars().filter(|c| !c.is_control()).collect::<String>();
    let to = if id.len() == 11 { format!(" activationType=\"protocol\" launch=\"tubehaus://{}\"", plain(id)) } else { String::new() };
    let note = format!("<toast{to}><visual><binding template=\"ToastGeneric\"><text>{}</text><text>{}</text></binding></visual></toast>", plain(title), plain(text));
    // (Windows' own PowerShell: the newer one doesn't know these)
    let out = crate::quiet(std::process::Command::new("powershell").args(["-NoProfile", "-NonInteractive", "-Command", SAY]).env("TH_NOTE", note).env("TH_ICON", icon)).output()?;
    if out.status.success() && out.stderr.is_empty() { Ok(()) } else { Err(std::io::Error::other(String::from_utf8_lossy(&out.stderr).chars().take(300).collect::<String>())) }
}

#[cfg(target_os = "macos")]
fn say(title: &str, text: &str, _: &str) -> std::io::Result<()> {
    std::process::Command::new("osascript").args(["-e", "on run argv", "-e", "display notification (item 2 of argv) with title (item 1 of argv)", "-e", "end run", "--", title, text]).output().map(|_| ())
}

#[cfg(not(any(windows, target_os = "macos")))]
fn say(title: &str, text: &str, _: &str) -> std::io::Result<()> {
    std::process::Command::new("notify-send").args(["-a", "TubeHaus", "-i", "tubehaus", "--", title, text]).output().map(|_| ())
}

pub fn wire(w: &AppWindow) {
    let s = w.global::<Sheet>();
    s.on_chosen(|k: SharedString| with(move |u| u.sheet_chosen(&k)));
    s.on_back(|| with(|u| u.save_sheet()));
    s.on_done(|| with(|u| u.sheet_done(false)));
    s.on_other_done(|| with(|u| u.sheet_done(true)));
    s.on_closed(|| with(|u| u.close_sheet()));

    let s = w.global::<Side>();
    s.on_open_chat(|| with(|u| {
        let open = u.w.global::<Side>().get_kind() == "chat";
        u.ex.chat_open = Some(!open);
        if open { u.w.global::<Side>().set_kind("".into()); } else { u.open_chat(); }
    }));
    s.on_open_room(|| with(|u| u.room_button()));
    s.on_close(|| with(|u| { let s = u.w.global::<Side>(); if s.get_kind() == "chat" { u.ex.chat_open = Some(false); } s.set_kind("".into()); }));
    s.on_leave(|| with(|u| u.leave_room(true)));
    s.on_copy(|| with(|u| {
        let (Some(r), Some(p)) = (&u.ex.room, engine::away()) else { return };
        crate::copy_text(&format!("{}/watch?v={}&party={}", p.origin, u.watch.video.id, r.code));
        u.toast(&trs("Link copied"));
    }));
    s.on_say(|t| with(move |u| u.room_tell("say", &line(&t))));
    s.on_react(|e| with(move |u| u.room_tell("react", &e)));
    s.on_save(|| with(|u| { let id = u.watch.video.id.clone(); u.save_video(&id); }));
    s.on_cast(|| with(|u| u.cast_sheet()));
    s.on_cast_do(|k| with(move |u| u.cast_do(&k)));

    let s = w.global::<Saves>();
    s.on_tell(|what, it| with(move |u| {
        if !it.kept { u.save_tell(&what, &it.key); return; }
        u.ask(AskFor::DropKept(it.id.to_string()), "Delete this video?", "It is kept on this computer only. This can't be undone.", false, "Delete", true);
    }));
    s.on_open(|it| with(move |u| u.open_id(&it.id)));
    s.on_open_folder(|| with(|u| show_folder(str(&u.ex.desk["folder"]))));
}

fn show_folder(at: &str) {
    if at.is_empty() { return; }
    let p = if cfg!(windows) { "explorer" } else if cfg!(target_os = "macos") { "open" } else { "xdg-open" };
    let _ = std::process::Command::new(p).arg(at).spawn();
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn titles_in_other_letters() {
        assert!(foreign("Hello world", "ko") && foreign("안녕하세요 여러분", "en") && foreign("こんにちは", "zh-TW"));
        assert!(!foreign("안녕 hello", "ko") && !foreign("Bonjour le monde", "en") && !foreign("1:23", "ko") && !foreign("東京タワー", "ja"));
    }

    #[test]
    fn a_line_for_a_notification() {
        assert_eq!(line("  two\nlines\tand  more "), "two lines and more");
    }
}
