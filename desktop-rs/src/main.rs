//! TubeHaus for the desktop, in Rust: the Kotlin desktop app's screens (common/src/app/tubehaus/ui) drawn with
//! Slint (ui/), over the shared Kotlin engine and data (libtubehaus: YouTube, the library, recommendations,
//! settings, all in the same files as the Kotlin app) and the Rust player (thplay).
//!
//! The UI thread owns [Ui]; work that waits (the engine's calls, pictures) runs on threads and comes back with
//! [bg] / [with]. Every page load bumps a generation, so an answer for a page left behind is dropped.

#![cfg_attr(all(windows, not(debug_assertions)), windows_subsystem = "windows")]

slint::include_modules!();

mod engine;
mod icons;
mod models;
mod music;
mod pages;
mod player;
mod prefs;
mod selftest;
mod thumbs;
mod watch;

use std::cell::RefCell;
use std::collections::HashMap;
use std::rc::Rc;
use std::time::{Duration, Instant};

use serde_json::{json, Value};
use slint::{ComponentHandle, Image, Model, ModelRc, SharedString, VecModel};

use models::*;

pub const VERSION: &str = env!("CARGO_PKG_VERSION");

/// the pages, as AppState.kt's Screen
#[derive(Clone, Debug, PartialEq)]
pub enum Screen {
    Home,
    Shorts,
    Subs,
    Search(String),
    Watch(String),
    Channel { id: String, name: String, tab: String },
    Playlist { id: String, title: String },
    /// watch later ("wl"), liked videos ("likes") or a playlist of yours (its id)
    Local(String),
    History,
    Playlists,
    Library,
    ManageSubs,
    Stats,
    Learned,
    Topic(String),
    Settings(String),
    Music,
    MusicSearch,
    MusicLib,
    Album(String),
    Artist(String),
    NowPlaying,
}

impl Screen {
    /// Nav.page
    pub fn page(&self) -> &'static str {
        match self {
            Screen::Home => "home", Screen::Shorts => "shorts", Screen::Subs => "subs", Screen::Search(_) => "search",
            Screen::Watch(_) => "watch", Screen::Channel { .. } => "channel", Screen::Playlist { .. } => "playlist",
            Screen::Local(_) => "local", Screen::History => "history", Screen::Playlists => "playlists",
            Screen::Library => "library", Screen::ManageSubs => "manage-subs", Screen::Stats => "stats",
            Screen::Learned => "learned", Screen::Topic(_) => "topic", Screen::Settings(_) => "settings",
            Screen::Music => "music", Screen::MusicSearch => "music-search", Screen::MusicLib => "music-lib",
            Screen::Album(_) => "album", Screen::Artist(_) => "artist", Screen::NowPlaying => "now-playing",
        }
    }
    /// the guide's entry lit for it
    pub fn lit(&self) -> String {
        match self {
            Screen::Local(k) if k == "wl" || k == "likes" => k.clone(),
            Screen::Local(_) | Screen::Playlist { .. } => "playlists".into(),
            Screen::Channel { id, .. } => id.clone(),
            Screen::Album(_) | Screen::Artist(_) => "music".into(),
            Screen::Topic(_) | Screen::Search(_) | Screen::Watch(_) => String::new(),
            s => s.page().to_string(),
        }
    }
}

/// a row of a list page, with what it stands for
#[derive(Clone, Debug)]
pub enum Entry {
    Video(Video),
    Channel(Channel),
    Playlist(Playlist),
    /// a playlist of yours: its id, its title
    Local(String, String),
    /// a shelf's title; its key opens it
    Heading(String, String),
    Text(String, String),
}

/// where a picture goes when it comes
#[derive(Clone, Debug)]
pub enum Img {
    /// a row of a model: the model, its index, the id the row must still have, the avatar (not the thumbnail)
    Row(Slot, usize, String, bool),
    Banner,
    ListAvatar,
    WatchAvatar,
    ShortsAvatar,
    MusicCover,
    NowCover,
    MiniCover,
    Preview,
    Resume,
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub enum Slot { List, Shorts, Related, Queue, Comments, Songs, Cards, MusicQueue, Guide }

pub struct Ui {
    pub w: AppWindow,
    pub stack: Vec<Screen>,
    /// bumped by every page shown
    pub gen: u64,
    /// bumped by every video opened
    pub wgen: u64,
    pub settings: Value,
    pub lib: Value,
    pub music_data: Value,
    pub rev: i64,
    pub player: player::Player,

    // the list page
    pub items: Rc<VecModel<VideoItem>>,
    pub entries: Vec<Entry>,
    pub shorts_row: Rc<VecModel<VideoItem>>,
    pub shorts_entries: Vec<Video>,
    pub more: pages::More,
    pub resume_video: Option<Video>,
    pub home_tab: String,
    pub subs_group: String,
    pub search_filter: String,
    pub channel_tabs: Vec<ChannelTab>,
    pub guide_subs: Rc<VecModel<GuideSub>>,
    pub guide_all: bool,

    // the watch page
    pub watch: watch::WatchState,
    pub related: Rc<VecModel<VideoItem>>,
    pub queue_model: Rc<VecModel<VideoItem>>,
    pub comments: Rc<VecModel<CommentItem>>,

    // Shorts
    pub shorts: watch::ShortsState,

    // music
    pub music: music::MusicState,
    pub songs: Rc<VecModel<SongItem>>,
    pub cards: Rc<VecModel<CardItem>>,
    pub music_queue_model: Rc<VecModel<SongItem>>,

    // settings
    pub pref_defs: Vec<prefs::Def>,
    pub devices: Vec<String>,

    pub popup_for: Option<pages::Menu>,
    pub ask_for: Option<pages::AskFor>,
    pub toast_until: Option<Instant>,
    pub selftest: Option<selftest::SelfTest>,
}

thread_local! {
    static UI: RefCell<Option<Ui>> = const { RefCell::new(None) };
    static TR: RefCell<HashMap<String, SharedString>> = RefCell::new(HashMap::new());
}

/// runs [f] with the app's state; when it is busy (a callback inside a callback), a moment later
pub fn with(f: impl FnOnce(&mut Ui) + 'static) {
    let f = UI.with(|cell| match cell.try_borrow_mut() {
        Ok(mut u) => { if let Some(u) = u.as_mut() { f(u); } None }
        Err(_) => Some(f),
    });
    if let Some(f) = f { slint::Timer::single_shot(Duration::from_millis(1), move || with(f)); }
}

/// [work] on a thread, then [then] with its answer back on the UI thread
pub fn bg<R: Send + 'static>(work: impl FnOnce() -> R + Send + 'static, then: impl FnOnce(&mut Ui, R) + Send + 'static) {
    std::thread::spawn(move || {
        let r = work();
        let _ = slint::invoke_from_event_loop(move || with(move |u| then(u, r)));
    });
}

/// a word in the app's language, kept once asked
pub fn tr(s: &str) -> SharedString {
    if let Some(v) = TR.with(|t| t.borrow().get(s).cloned()) { return v; }
    let v: SharedString = engine::tr(s).into();
    TR.with(|t| t.borrow_mut().insert(s.to_string(), v.clone()));
    v
}
pub fn trs(s: &str) -> String { tr(s).to_string() }

/// 1:02:03, 4:05
pub fn dur(sec: i64) -> String {
    let sec = sec.max(0);
    let (h, m, s) = (sec / 3600, sec / 60 % 60, sec % 60);
    if h > 0 { format!("{h}:{m:02}:{s:02}") } else { format!("{m}:{s:02}") }
}

pub fn now_secs() -> i64 { std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_secs() as i64).unwrap_or(0) }

impl Ui {
    pub fn flag(&self, k: &str) -> bool { self.settings[k].as_bool().unwrap_or(false) }
    pub fn num(&self, k: &str, d: f64) -> f64 { self.settings[k].as_f64().unwrap_or(d) }
    pub fn text(&self, k: &str) -> String { self.settings[k].as_str().unwrap_or("").to_string() }

    pub fn toast(&mut self, text: &str) {
        self.w.global::<Nav>().set_toast(text.into());
        self.toast_until = Some(Instant::now() + Duration::from_millis(2500));
    }

    /// a picture for [target]; dropped if the page moved on meanwhile
    pub fn image(&self, url: &str, target: Img) {
        if url.is_empty() { return; }
        let watchy = matches!(&target, Img::Row(Slot::Related | Slot::Queue | Slot::Comments, ..) | Img::WatchAvatar | Img::Preview);
        let gen = if watchy { self.wgen } else { self.gen };
        let lasting = matches!(&target, Img::MiniCover | Img::NowCover | Img::Row(Slot::Guide | Slot::MusicQueue, ..));
        let full = matches!(&target, Img::Banner | Img::Preview);
        thumbs::load(thumbs::https(url), full, move |px| {
            let _ = slint::invoke_from_event_loop(move || with(move |u| {
                let now = if watchy { u.wgen } else { u.gen };
                if !lasting && now != gen { return; }
                u.put_image(target, Image::from_rgba8(px));
            }));
        });
    }

    pub fn put_image(&mut self, target: Img, img: Image) {
        fn set_row<T: Clone + 'static>(m: &VecModel<T>, i: usize, ok: impl Fn(&T) -> bool, f: impl FnOnce(&mut T)) {
            if let Some(mut r) = m.row_data(i) { if ok(&r) { f(&mut r); m.set_row_data(i, r); } }
        }
        match target {
            Img::Row(slot, i, id, avatar) => {
                let vi = |m: &VecModel<VideoItem>| set_row(m, i, |r| r.id.as_str() == id, |r| if avatar { r.avatar = img.clone() } else { r.thumb = img.clone() });
                match slot {
                    Slot::List => vi(&self.items),
                    Slot::Shorts => vi(&self.shorts_row),
                    Slot::Related => vi(&self.related),
                    Slot::Queue => vi(&self.queue_model),
                    Slot::Comments => set_row(&self.comments, i, |r| r.id.as_str() == id, |r| r.avatar = img.clone()),
                    Slot::Songs => set_row(&self.songs, i, |r| r.id.as_str() == id, |r| r.cover = img.clone()),
                    Slot::Cards => set_row(&self.cards, i, |r| r.id.as_str() == id, |r| r.art = img.clone()),
                    Slot::MusicQueue => set_row(&self.music_queue_model, i, |r| r.id.as_str() == id, |r| r.cover = img.clone()),
                    Slot::Guide => set_row(&self.guide_subs, i, |r| r.id.as_str() == id, |r| r.avatar = img.clone()),
                }
            }
            Img::Banner => self.w.global::<Lists>().set_banner(img),
            Img::ListAvatar => self.w.global::<Lists>().set_avatar(img),
            Img::WatchAvatar => self.w.global::<Watch>().set_avatar(img),
            Img::ShortsAvatar => self.w.global::<Shorts>().set_avatar(img),
            Img::MusicCover => self.w.global::<Music>().set_cover(img),
            Img::NowCover => {
                let m_win = self.w.clone_strong(); let m = m_win.global::<Music>();
                let mut n = m.get_now();
                n.cover = img.clone();
                m.set_now(n);
                self.w.global::<Mini>().set_cover(img);
            }
            Img::MiniCover => self.w.global::<Mini>().set_cover(img),
            Img::Preview => self.w.global::<Player>().set_preview(img),
            Img::Resume => {
                let l_win = self.w.clone_strong(); let l = l_win.global::<Lists>();
                let mut r = l.get_resume();
                r.thumb = img;
                l.set_resume(r);
            }
        }
    }

    // ------------------------------------------------------------------ the store
    /// reads the library, the settings and music's memory again when the store changed
    pub fn refresh_store(&mut self, force: bool) { self.sync_store(force, !force); }

    /// reads the library and the settings again when they changed; [reshow]: the page on screen too, when it
    /// shows them (History, Playlists...)
    fn sync_store(&mut self, force: bool, reshow: bool) {
        let rev = engine::call_raw("rev", json!({})).ok().and_then(|v| v.as_i64().or_else(|| v.as_str().and_then(|s| s.parse().ok()))).unwrap_or(0);
        if !force && rev == self.rev { return; }
        self.rev = rev;
        let old_lang = self.settings["lang"].clone();
        if let Ok(s) = engine::call_raw("settings", json!({})) { self.settings = s; }
        if let Ok(l) = engine::call_raw("lib", json!({})) { self.lib = l; }
        if let Ok(m) = engine::call_raw("music", json!({})) { self.music_data = m; }
        self.apply_settings();
        self.fill_guide();
        if old_lang != self.settings["lang"] {
            let lang = self.text("lang");
            let _ = engine::call_raw("setLang", json!({ "lang": if lang.is_empty() { "en".to_string() } else { lang } }));
            TR.with(|t| t.borrow_mut().clear());
            // every text on screen again
            let s = self.stack.last().cloned().unwrap_or(Screen::Home);
            if !matches!(s, Screen::Watch(_)) { self.show(s); }
        } else if reshow {
            let s = self.stack.last().cloned();
            // the short pages made of the library (a long list keeps where it was scrolled to)
            if let Some(s @ (Screen::Library | Screen::Playlists | Screen::Stats | Screen::MusicLib)) = s { self.show(s); }
        }
    }

    pub fn patch(&mut self, p: Value) {
        let _ = engine::call_raw("settingsPatch", json!({ "patch": p }));
        self.refresh_store(true);
    }

    /// the theme, the text size, the player's settings
    pub fn apply_settings(&mut self) {
        let th_win = self.w.clone_strong(); let th = th_win.global::<Theme>();
        th.set_mode(self.num("dark", 0.0) as i32);
        th.set_look(match self.num("look", 3.0) as i32 { 0 => 0, 4 => 4, _ => 3 });
        th.set_corners((self.num("corners", 100.0) / 100.0) as f32);
        th.set_night_black(self.num("nightTheme", 2.0) as i32 == 3);
        th.set_text_scale(self.num("textScale", 1.0) as f32);
        th.set_system_dark(system_dark());
        self.w.global::<Nav>().set_music_tab(!self.flag("hideMusicTab"));
        self.player.set_light(self.flag("lightPicture"));
        self.player.set_buffer(self.flag("longBuffer"));
        self.player.set_audio_device(&self.text("audioDevice"));
        self.w.global::<Lists>().set_hide_thumbs(self.flag("hideThumbs"));
        let wt_win = self.w.clone_strong(); let wt = wt_win.global::<Watch>();
        wt.set_hide_comments(self.flag("hideComments") || self.num("underVideo", 0.0) as i32 >= 1);
        wt.set_hide_related(self.flag("hideRelated") || self.flag("watchFocus"));
        wt.set_big_related(self.flag("relatedCards"));
    }

    /// your channels down the guide: seven, the rest behind Show more
    pub fn fill_guide(&mut self) {
        let mut subs: Vec<(String, String, String)> = self.lib["subs"].as_object().map(|m| m.iter().map(|(id, s)| (
            id.clone(), s["name"].as_str().unwrap_or("").to_string(), s["thumb"].as_str().unwrap_or("").to_string(),
        )).collect()).unwrap_or_default();
        subs.sort_by(|a, b| a.1.to_lowercase().cmp(&b.1.to_lowercase()));
        let nav_win = self.w.clone_strong(); let nav = nav_win.global::<Nav>();
        nav.set_subs_total(subs.len() as i32);
        nav.set_subs_more(trs("Show {n} more").replace("{n}", &subs.len().saturating_sub(7).to_string()).into());
        let shown: Vec<_> = if self.guide_all || subs.len() <= 8 { subs } else { subs.into_iter().take(7).collect() };
        let lit = self.stack.last().map(|s| s.lit()).unwrap_or_default();
        let same = self.guide_subs.row_count() == shown.len()
            && shown.iter().enumerate().all(|(i, s)| self.guide_subs.row_data(i).map(|r| r.id.as_str() == s.0).unwrap_or(false));
        if same {
            for (i, s) in shown.iter().enumerate() {
                if let Some(mut r) = self.guide_subs.row_data(i) {
                    if r.selected != (s.0 == lit) { r.selected = s.0 == lit; self.guide_subs.set_row_data(i, r); }
                }
            }
            return;
        }
        self.guide_subs.set_vec(shown.iter().map(|(id, name, _)| GuideSub { id: id.into(), name: name.into(), avatar: Image::default(), selected: *id == lit }).collect::<Vec<_>>());
        for (i, (id, _, thumb)) in shown.iter().enumerate() { self.image(thumb, Img::Row(Slot::Guide, i, id.clone(), true)); }
    }

    // ------------------------------------------------------------------ going places
    pub fn go(&mut self, s: Screen) {
        // a page under the main tabs starts the way back over
        if matches!(s, Screen::Home | Screen::Shorts | Screen::Subs | Screen::Music) { self.stack.clear(); }
        if let (Some(Screen::Watch(_)), Screen::Watch(_)) = (self.stack.last(), &s) { self.stack.pop(); }
        if self.stack.last() != Some(&s) { self.stack.push(s.clone()); }
        if self.stack.len() > 50 { self.stack.remove(0); }
        self.show(s);
    }

    pub fn back(&mut self) {
        if self.w.global::<Nav>().get_full_screen() { self.set_full(false); return; }
        if self.stack.len() <= 1 {
            if self.stack.last() != Some(&Screen::Home) { self.stack = vec![Screen::Home]; self.show(Screen::Home); }
            return;
        }
        self.stack.pop();
        let s = self.stack.last().cloned().unwrap_or(Screen::Home);
        self.show(s);
    }

    /// draws [s], loading what it shows
    pub fn show(&mut self, s: Screen) {
        self.sync_store(false, false);
        self.gen += 1;
        let nav_win = self.w.clone_strong(); let nav = nav_win.global::<Nav>();
        let leaving_watch = nav.get_page() == "watch" && !matches!(s, Screen::Watch(_));
        nav.set_page(s.page().into());
        nav.set_lit(s.lit().into());
        nav.set_can_back(self.stack.len() > 1);
        self.w.global::<Popup>().set_open(false);
        if leaving_watch { self.left_watch_page(); }
        if !matches!(s, Screen::Shorts) && self.shorts.active { self.leave_shorts(); }
        self.fill_guide();
        match s {
            Screen::Watch(id) => self.show_watch(&id),
            Screen::Shorts => self.show_shorts(),
            Screen::Settings(cat) => self.show_settings(&cat),
            Screen::Music | Screen::MusicSearch | Screen::MusicLib | Screen::Album(_) | Screen::Artist(_) | Screen::NowPlaying => self.show_music(s),
            other => self.show_list(other),
        }
        self.update_mini();
    }

    pub fn set_full(&mut self, on: bool) {
        self.w.global::<Nav>().set_full_screen(on);
        self.w.global::<Player>().set_full(on);
        self.w.window().set_fullscreen(on);
    }

    // ------------------------------------------------------------------ the search box
    pub fn typed(&mut self, q: String) {
        let recent: Vec<String> = self.settings["recentSearches"].as_array().map(|a| a.iter().filter_map(|v| v.as_str().map(String::from)).collect()).unwrap_or_default();
        let ql = q.trim().to_lowercase();
        let mine: Vec<String> = recent.iter().filter(|r| ql.is_empty() || r.to_lowercase().starts_with(&ql)).take(if ql.is_empty() { 12 } else { 3 }).cloned().collect();
        self.set_suggestions(mine.clone(), vec![]);
        if ql.is_empty() { return; }
        let at = self.w.global::<Nav>().get_query().to_string();
        bg(move || engine::call::<Vec<String>>("suggestions", json!({ "q": q })).unwrap_or_default(), move |u, more| {
            if u.w.global::<Nav>().get_query().as_str() != at { return; }
            let more: Vec<String> = more.into_iter().filter(|s| !mine.iter().any(|m| m.eq_ignore_ascii_case(s))).take(10).collect();
            u.set_suggestions(mine, more);
        });
    }

    fn set_suggestions(&self, recent: Vec<String>, more: Vec<String>) {
        let nav_win = self.w.clone_strong(); let nav = nav_win.global::<Nav>();
        let flags: Vec<bool> = recent.iter().map(|_| true).chain(more.iter().map(|_| false)).collect();
        let all: Vec<SharedString> = recent.into_iter().chain(more).map(SharedString::from).collect();
        nav.set_suggestions(ModelRc::new(VecModel::from(all)));
        nav.set_suggestion_recent(ModelRc::new(VecModel::from(flags)));
    }

    pub fn search(&mut self, q: String) {
        let q = q.trim().to_string();
        if q.is_empty() { return; }
        self.w.global::<Nav>().set_query(q.clone().into());
        // a YouTube link opens what it points at
        if q.contains("youtube.com/") || q.contains("youtu.be/") {
            let gen = self.gen;
            bg(move || {
                let r = engine::call::<Option<Vec<String>>>("resolve", json!({ "url": q.clone() })).ok().flatten();
                (r, q)
            }, move |u, (r, q)| {
                if u.gen != gen { return; }
                match r {
                    Some(v) if v.len() == 2 => match v[0].as_str() {
                        "video" => u.open_video(Video { id: v[1].clone(), ..Default::default() }, None),
                        "channel" => u.go(Screen::Channel { id: v[1].clone(), name: String::new(), tab: String::new() }),
                        "playlist" => u.go(Screen::Playlist { id: v[1].clone(), title: String::new() }),
                        _ => u.go(Screen::Search(q)),
                    },
                    _ => u.go(Screen::Search(q)),
                }
            });
            return;
        }
        let _ = engine::call_raw("searched", json!({ "q": q }));
        self.search_filter = String::new();
        self.go(Screen::Search(q));
    }

    // ------------------------------------------------------------------ the clock
    /// five times a second: the store, the toast
    fn tick(&mut self) {
        if let Some(t) = self.toast_until { if Instant::now() > t { self.toast_until = None; self.w.global::<Nav>().set_toast("".into()); } }
        self.refresh_store(false);
    }

    /// a guide entry or a page by its key
    pub fn go_key(&mut self, k: &str) {
        let s = match k {
            "home" => Screen::Home, "shorts" => Screen::Shorts, "subs" => Screen::Subs, "library" => Screen::Library,
            "history" => Screen::History, "playlists" => Screen::Playlists, "wl" => Screen::Local("wl".into()),
            "likes" => Screen::Local("likes".into()), "stats" => Screen::Stats, "manage-subs" => Screen::ManageSubs,
            "settings" => Screen::Settings(String::new()), "music" => Screen::Music, "music-search" => Screen::MusicSearch,
            "music-lib" => Screen::MusicLib, "now-playing" => Screen::NowPlaying, "learned" => Screen::Learned,
            _ => Screen::Home,
        };
        self.go(s);
    }

    /// the keyboard, as YouTube's: k/space play, j/l 10 s, ←/→ 5 s, f full screen, t theater, m mute, c captions,
    /// shift+n next, 0-9 a tenth of the way
    fn key(&mut self, k: &str, shift: bool, ctrl: bool) -> bool {
        let page = self.w.global::<Nav>().get_page();
        if ctrl || self.player.stream().is_none() || !(page == "watch" || page == "shorts" || page == "now-playing") { return false; }
        let st = self.player.state();
        match k {
            " " | "k" => self.player.toggle(),
            "j" => self.player.seek(st.pos_ms - 10_000),
            "l" => self.player.seek(st.pos_ms + 10_000),
            "\u{f702}" => self.player.seek(st.pos_ms - 5_000),
            "\u{f703}" => self.player.seek(st.pos_ms + 5_000),
            "f" => { let on = !self.w.global::<Nav>().get_full_screen(); self.set_full(on); }
            "t" => { let p_win = self.w.clone_strong(); let p = p_win.global::<Player>(); p.set_theater(!p.get_theater()); }
            "m" => self.toggle_mute(),
            "c" => self.toggle_captions(),
            "N" if shift => self.next(),
            "P" if shift => self.previous(),
            d if d.len() == 1 && d.as_bytes()[0].is_ascii_digit() && st.len_ms > 0 => {
                let n = (d.as_bytes()[0] - b'0') as i64;
                self.player.seek(st.len_ms * n / 10);
            }
            _ => return false,
        }
        true
    }
}

/// Windows: AppsUseLightTheme = 0 under Personalize
fn system_dark() -> bool {
    thread_local! { static DARK: std::cell::Cell<Option<(bool, Instant)>> = const { std::cell::Cell::new(None) }; }
    if let Some((d, t)) = DARK.with(|c| c.get()) { if t.elapsed() < Duration::from_secs(10) { return d; } }
    let mut d = false;
    #[cfg(windows)]
    {
        let out = quiet(std::process::Command::new("reg")
            .args(["query", r"HKCU\Software\Microsoft\Windows\CurrentVersion\Themes\Personalize", "/v", "AppsUseLightTheme"]))
            .output();
        if let Ok(o) = out { d = String::from_utf8_lossy(&o.stdout).contains("0x0"); }
    }
    DARK.with(|c| c.set(Some((d, Instant::now()))));
    d
}

/// no console window flashing up for a helper program
pub fn quiet(c: &mut std::process::Command) -> &mut std::process::Command {
    #[cfg(windows)]
    { use std::os::windows::process::CommandExt; c.creation_flags(0x0800_0000); }
    c
}

/// %APPDATA%\TubeHaus, as the Kotlin app keeps it: the library carries over
fn data_dir() -> std::path::PathBuf {
    let base = std::env::var_os("APPDATA").map(std::path::PathBuf::from)
        .or_else(|| std::env::var_os("XDG_CONFIG_HOME").map(std::path::PathBuf::from))
        .or_else(|| std::env::var_os("HOME").map(|h| std::path::PathBuf::from(h).join(".config")))
        .unwrap_or_else(|| ".".into());
    let d = base.join("TubeHaus");
    let _ = std::fs::create_dir_all(&d);
    d
}

pub fn open_url(u: &str) {
    #[cfg(windows)]
    { let _ = quiet(std::process::Command::new("cmd").args(["/C", "start", "", u])).spawn(); }
    #[cfg(target_os = "macos")]
    { let _ = std::process::Command::new("open").arg(u).spawn(); }
    #[cfg(all(unix, not(target_os = "macos")))]
    { let _ = std::process::Command::new("xdg-open").arg(u).spawn(); }
}

pub fn copy_text(t: &str) {
    #[cfg(windows)]
    {
        use std::io::Write;
        if let Ok(mut c) = quiet(std::process::Command::new("clip").stdin(std::process::Stdio::piped())).spawn() {
            if let Some(i) = c.stdin.as_mut() { let _ = i.write_all(t.as_bytes()); }
            let _ = c.wait();
        }
    }
    #[cfg(not(windows))]
    { let _ = t; }
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let selftest = selftest::SelfTest::from_args(&args);

    // the engine, with the same data folder as the Kotlin app
    let dir = data_dir();
    let started = engine::start("en", "");
    if let Err(e) = &started { eprintln!("engine: {e}"); }
    let _ = engine::call_raw("open", json!({ "dir": dir.to_string_lossy() }));
    let settings = engine::call_raw("settings", json!({})).unwrap_or(json!({}));
    let lang = settings["lang"].as_str().filter(|s| !s.is_empty()).unwrap_or("en").to_string();
    let _ = engine::call_raw("setLang", json!({ "lang": lang }));

    let w = AppWindow::new().expect("window");
    w.global::<T>().on_tr(|s| tr(&s));
    w.global::<Nav>().set_version(VERSION.into());

    // the player hands each picture and its state over to the UI thread
    let player = player::Player::new(
        |frame, serial| { let _ = slint::invoke_from_event_loop(move || with(move |u| u.got_frame(frame, serial))); },
        |st| { let _ = slint::invoke_from_event_loop(move || with(move |u| u.got_state(st))); },
    );

    let items = Rc::new(VecModel::default());
    let shorts_row = Rc::new(VecModel::default());
    let related = Rc::new(VecModel::default());
    let queue_model = Rc::new(VecModel::default());
    let comments = Rc::new(VecModel::default());
    let songs = Rc::new(VecModel::default());
    let cards = Rc::new(VecModel::default());
    let music_queue_model = Rc::new(VecModel::default());
    let guide_subs = Rc::new(VecModel::default());
    w.global::<Lists>().set_items(ModelRc::from(items.clone()));
    w.global::<Lists>().set_shorts(ModelRc::from(shorts_row.clone()));
    w.global::<Watch>().set_related(ModelRc::from(related.clone()));
    w.global::<Watch>().set_queue(ModelRc::from(queue_model.clone()));
    w.global::<Watch>().set_comments(ModelRc::from(comments.clone()));
    w.global::<Music>().set_songs(ModelRc::from(songs.clone()));
    w.global::<Music>().set_cards(ModelRc::from(cards.clone()));
    w.global::<Music>().set_queue(ModelRc::from(music_queue_model.clone()));
    w.global::<Nav>().set_subs(ModelRc::from(guide_subs.clone()));

    let ui = Ui {
        w: w.clone_strong(),
        stack: vec![],
        gen: 0,
        wgen: 0,
        settings,
        lib: json!({}),
        music_data: json!({}),
        rev: -1,
        player,
        items, entries: vec![], shorts_row, shorts_entries: vec![], more: pages::More::None,
        resume_video: None, home_tab: "all".into(), subs_group: String::new(), search_filter: String::new(), channel_tabs: vec![],
        guide_subs, guide_all: false,
        watch: Default::default(), related, queue_model, comments,
        shorts: Default::default(),
        music: Default::default(), songs, cards, music_queue_model,
        pref_defs: vec![], devices: player::Player::audio_devices(),
        popup_for: None, ask_for: None, toast_until: None,
        selftest,
    };
    UI.with(|c| *c.borrow_mut() = Some(ui));

    wire(&w);

    with(move |u| {
        u.refresh_store(true);
        let first = if u.flag("homeOff") { Screen::Subs } else { Screen::Home };
        u.go(first);
        if let Err(e) = &started { u.toast(&format!("TubeHaus engine: {e}")); }
        else if !player::Player::available() { u.toast("This build has no video player"); }
    });

    // the clock: the store and the toast; the player's position, captions and lyrics; the self-test
    let clock = slint::Timer::default();
    clock.start(slint::TimerMode::Repeated, Duration::from_millis(200), || with(|u| u.tick()));
    let fast = slint::Timer::default();
    fast.start(slint::TimerMode::Repeated, Duration::from_millis(100), || with(|u| u.player_tick()));
    let test = slint::Timer::default();
    test.start(slint::TimerMode::Repeated, Duration::from_millis(500), || with(selftest::step));

    w.window().on_close_requested(|| {
        with(|u| { u.left_watch(); let _ = engine::call_raw("flush", json!({})); });
        slint::CloseRequestResponse::HideWindow
    });
    w.run().expect("run");
    with(|u| { u.left_watch(); u.player.stop(); let _ = engine::call_raw("flush", json!({})); });
}

/// the window's own callbacks; each page wires its own
fn wire(w: &AppWindow) {
    let nav = w.global::<Nav>();
    nav.on_go(|p| { let p = p.to_string(); with(move |u| u.go_key(&p)) });
    nav.on_open_channel(|id, name| { let (id, name) = (id.to_string(), name.to_string()); with(move |u| u.go(Screen::Channel { id, name, tab: String::new() })) });
    nav.on_back(|| with(|u| u.back()));
    nav.on_search(|q| { let q = q.to_string(); with(move |u| u.search(q)) });
    nav.on_typed(|q| { let q = q.to_string(); with(move |u| u.typed(q)) });
    nav.on_forget_search(|q| {
        let q = q.to_string();
        with(move |u| {
            let _ = engine::call_raw("forgetSearch", json!({ "q": q }));
            u.refresh_store(true);
            let t = u.w.global::<Nav>().get_query().to_string();
            u.typed(t);
        })
    });
    nav.on_toggle_subs(|| with(|u| { u.guide_all = !u.guide_all; u.w.global::<Nav>().set_subs_all(u.guide_all); u.guide_subs.set_vec(vec![]); u.fill_guide(); }));
    nav.on_leave_incognito(|| with(|u| { let _ = engine::call_raw("incognito", json!({ "on": false })); u.w.global::<Nav>().set_incognito(false); }));
    nav.on_key(|k, shift, ctrl| {
        let k = k.to_string();
        UI.with(|c| c.try_borrow_mut().ok().and_then(|mut u| u.as_mut().map(|u| u.key(&k, shift, ctrl)))).unwrap_or(false)
    });

    w.global::<Popup>().on_chose(|k| { let k = k.to_string(); with(move |u| u.menu_chose(&k)) });
    w.global::<Ask>().on_done(|ok| with(move |u| u.ask_done(ok)));
    w.global::<Mini>().on_open(|| with(|u| u.open_mini()));
    w.global::<Mini>().on_close(|| with(|u| u.close_mini()));

    pages::wire(w);
    watch::wire(w);
    music::wire(w);
}
