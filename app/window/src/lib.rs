//! TubeHaus's window: its screens, drawn by Slint (ui/), and its player (../player). What they show comes from the engine
//! at an address of this computer (`engine`, `bridge`), or from a TubeHaus server of the person's own.
//!
//! The window's thread owns [Ui]; work that waits (the engine's answers, pictures) runs on threads and comes back with
//! [bg] / [with]. Every page load bumps a generation, so an answer for a page left behind is dropped.

slint::include_modules!();

mod art;
mod awake;
mod bridge;
mod carry;
mod conductor;
mod discord;
pub mod engine;
mod extra;
mod frame;
#[cfg(feature = "player")]
mod gpu;
#[cfg(not(feature = "player"))]
mod gpu { pub fn how() -> &'static str { "nobody" } pub fn took() -> [u64; 3] { [0; 3] } }
mod ground;
mod heard;
mod icons;
mod keep;
mod listing;
mod menu;
mod models;
mod more;
mod music;
mod musicwin;
mod offline;
mod pages;
#[cfg(all(windows, feature = "player"))]
mod passage;
mod player;
mod playing;
mod prefs;
mod rich;
mod screens;
mod selftest;
mod shortcut;
mod side;
mod stage;
mod steady;
mod still;
mod text;
mod thumbs;
mod tone;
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
    /// what is being saved, what was, and the videos kept here
    Downloads,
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
            Screen::Downloads => "downloads",
        }
    }
    /// the guide's entry lit for it
    pub fn lit(&self) -> String {
        match self {
            Screen::Local(k) if k == "wl" || k == "likes" => k.clone(),
            Screen::Local(k) if k == "hist" => "history".into(),
            Screen::Local(_) | Screen::Playlist { .. } => "playlists".into(),
            Screen::Channel { id, .. } => id.clone(),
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
    /// the music window's pictures: a song of the page (its index, its id), a card, one of the queue, what the search box
    /// suggests, the song that plays, the page's own
    Song(usize, String),
    Card(usize, String),
    QueueSong(usize, String),
    Hit(usize, String),
    HitCard(usize, String),
    NowCover(String),
    NextSong(String),
    /// at its side: a card of the library, one of a playlist's four covers (which, its address), the artist
    Kept(String),
    Four(String, usize, String),
    Singer(String),
    MusicCover,
    MiniCover,
    Resume,
    /// the large one at the top of Home
    Lead(String),
    /// a channel's Home tab: its featured video; a tile of its row [shelf] at [i] (the id it must still have)
    Featured,
    Shelf(usize, usize, String),
    /// a post's picture, or its author's (avatar), or the video it shares
    Post(usize, String, u8),
    /// a link's icon in the channel's About panel
    AboutLink(usize),
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub enum Slot { List, Shorts, Related, Queue, Comments, Guide, YouHist, YouLists, Saves, Side }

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
    /// the store is being read; and the page is to be drawn again after it
    reading: bool,
    reading_for_page: bool,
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
    /// the tab last open on each channel ("" is Home), as the Kotlin app keeps it
    pub channel_tab_of: HashMap<String, String>,
    /// the channel on screen: its head page, its Home rows and posts as they came, and what "more" of them asks
    pub channel: Option<ChannelPage>,
    pub shelves: Vec<Shelf>,
    pub shelf_models: Vec<Rc<VecModel<VideoItem>>>,
    pub shelves_model: Rc<VecModel<ShelfRow>>,
    pub posts: Vec<Post>,
    pub posts_model: Rc<VecModel<PostItem>>,
    pub about: Option<ChannelAbout>,
    pub about_for: String,
    pub guide_subs: Rc<VecModel<GuideSub>>,
    /// how many of the entries are drawn so far
    pub showing: usize,
    ticked: std::cell::Cell<Option<Instant>>,

    // the watch page
    pub watch: watch::WatchState,
    pub related: Rc<VecModel<VideoItem>>,
    pub queue_model: Rc<VecModel<VideoItem>>,
    pub comments: Rc<VecModel<CommentItem>>,

    // Shorts
    pub shorts: watch::ShortsState,

    // music
    pub music: music::MusicState,
    /// the song that plays goes on, whatever happens (steady.rs)
    pub steady: steady::Steady,

    // settings
    pub pref_defs: Vec<prefs::Def>,
    pub devices: Vec<String>,
    /// Settings' rows from outside Settings: Start with Windows, this computer's region, minutes watched today
    pub autostart: bool,
    pub device_region: String,
    pub today_min: i64,

    /// Hide AI-made channels: AiSList's block and warn lists
    pub ai_block: std::collections::HashSet<String>,
    pub ai_warn: std::collections::HashSet<String>,
    pub ai_loading: bool,

    pub popup_for: Option<pages::Menu>,
    pub ask_for: Option<pages::AskFor>,
    pub toast_until: Option<Instant>,
    pub selftest: Option<selftest::SelfTest>,
    /// Home's, Search's and the library's own state (screens.rs)
    pub pg: screens::PageState,
    /// what only a computer's app has: saving, sending, rooms, the person's own server, the tray (extra.rs)
    pub ex: extra::Extra,
    /// the frame round the pages (frame.rs)
    pub fr: frame::Frame,
    /// what Discord was told (discord.rs)
    pub discord: discord::Discord,
    /// the system's media controls (playing.rs)
    pub playing: playing::Playing,
}

thread_local! {
    static UI: RefCell<Option<Ui>> = const { RefCell::new(None) };
    static TR: RefCell<HashMap<String, SharedString>> = RefCell::new(HashMap::new());
}

/// runs [f] with the app's state; when it is busy (a callback inside a callback), a moment later
#[track_caller]
pub fn with(f: impl FnOnce(&mut Ui) + 'static) { with_from(std::panic::Location::caller(), f); }

fn with_from(from: &'static std::panic::Location<'static>, f: impl FnOnce(&mut Ui) + 'static) {
    let f = UI.with(|cell| match cell.try_borrow_mut() {
        Ok(mut u) => { let _took = still::Took::at(from); if let Some(u) = u.as_mut() { f(u); } None }
        Err(_) => Some(f),
    });
    if let Some(f) = f { slint::Timer::single_shot(Duration::from_millis(1), move || with_from(from, f)); }
}

/// [work] on a thread, then [then] with its answer back on the UI thread
#[track_caller]
pub fn bg<R: Send + 'static>(work: impl FnOnce() -> R + Send + 'static, then: impl FnOnce(&mut Ui, R) + Send + 'static) {
    let from = std::panic::Location::caller();
    std::thread::spawn(move || {
        let r = work();
        let _ = slint::invoke_from_event_loop(move || with_from(from, move |u| then(u, r)));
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

/// pictures asked for, fetched, dropped (the page moved on), put on screen; for the self-test
pub static IMG_KINDS: std::sync::Mutex<std::collections::BTreeMap<String, usize>> = std::sync::Mutex::new(std::collections::BTreeMap::new());
pub static IMG_STAT: [std::sync::atomic::AtomicUsize; 4] = [const { std::sync::atomic::AtomicUsize::new(0) }; 4];

pub fn now_secs() -> i64 { std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_secs() as i64).unwrap_or(0) }

impl Ui {
    pub fn flag(&self, k: &str) -> bool { self.settings[k].as_bool().unwrap_or(false) }
    pub fn num(&self, k: &str, d: f64) -> f64 { self.settings[k].as_f64().unwrap_or(d) }
    pub fn text(&self, k: &str) -> String { self.settings[k].as_str().unwrap_or("").to_string() }

    pub fn toast(&mut self, text: &str) {
        self.pg.undo = None;
        self.w.global::<Nav>().set_toast_action("".into());
        self.w.global::<Nav>().set_toast(text.into());
        self.toast_until = Some(Instant::now() + Duration::from_millis(2500));
    }

    /// a picture for [target]; dropped if the page moved on meanwhile
    pub fn image(&self, url: &str, target: Img) {
        if url.is_empty() { return; }
        let watchy = matches!(&target, Img::Row(Slot::Related | Slot::Queue | Slot::Comments | Slot::Side, ..) | Img::WatchAvatar);
        let of_music = matches!(&target, Img::MusicCover);
        let gen = if of_music { self.music.gen } else if watchy { self.wgen } else { self.gen };
        // (these are put only where the same song, card or channel still is)
        let lasting = matches!(&target, Img::MiniCover | Img::Lead(_) | Img::Song(..) | Img::Card(..) | Img::QueueSong(..) | Img::Hit(..) | Img::HitCard(..) | Img::NowCover(_) | Img::NextSong(_) | Img::Kept(_) | Img::Four(..) | Img::Singer(_) | Img::Row(Slot::Guide, ..));
        let full = matches!(&target, Img::Banner | Img::Lead(_) | Img::MusicCover | Img::NowCover(_));
        IMG_STAT[0].fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        {
            let k = match &target { Img::Row(s, ..) => format!("Row{s:?}"), t => format!("{t:?}").split('(').next().unwrap_or("").to_string() };
            *IMG_KINDS.lock().unwrap().entry(k).or_insert(0) += 1;
        }
        // (hundreds of channels at once: in their turn, behind what the page shows)
        let load = if matches!(&target, Img::Row(Slot::Guide, ..)) { thumbs::load_in_turn } else { thumbs::load };
        load(thumbs::https(url), full, Box::new(move |px| {
            IMG_STAT[1].fetch_add(1, std::sync::atomic::Ordering::Relaxed);
            let _ = slint::invoke_from_event_loop(move || with(move |u| {
                let now = if of_music { u.music.gen } else if watchy { u.wgen } else { u.gen };
                if !lasting && now != gen { IMG_STAT[2].fetch_add(1, std::sync::atomic::Ordering::Relaxed); return; }
                IMG_STAT[3].fetch_add(1, std::sync::atomic::Ordering::Relaxed);
                u.put_image(target, Image::from_rgba8(px));
            }));
        }));
    }

    /// the large picture of Home's first one (its small one is there until it comes)
    fn lead(&mut self, id: String) {
        let l_win = self.w.clone_strong(); let l = l_win.global::<Lists>();
        if id.is_empty() || l.get_lead_id().as_str() == id { return; }
        l.set_lead_art(Image::default());
        l.set_lead_id(id.as_str().into());
        // (DeArrow's picture is one of its own, and only that size)
        if self.flag("dearrow") && self.flag("dearrowThumbs") { return; }
        self.image(&format!("https://i.ytimg.com/vi/{id}/hq720.jpg"), Img::Lead(id));
    }

    pub fn put_image(&mut self, target: Img, img: Image) {
        fn set_row<T: Clone + 'static>(m: &VecModel<T>, i: usize, ok: impl Fn(&T) -> bool, f: impl FnOnce(&mut T)) {
            // the row may have moved (replies opened above it): then found by its id
            let at = if m.row_data(i).map(|r| ok(&r)).unwrap_or(false) { Some(i) } else { (0..m.row_count()).find(|&k| m.row_data(k).map(|r| ok(&r)).unwrap_or(false)) };
            if let Some(k) = at { if let Some(mut r) = m.row_data(k) { f(&mut r); m.set_row_data(k, r); } }
        }
        match target {
            Img::Row(slot, i, id, avatar) => {
                let vi = |m: &VecModel<VideoItem>| set_row(m, i, |r| r.id.as_str() == id, |r| if avatar { r.avatar = img.clone() } else { r.thumb = img.clone() });
                match slot {
                    Slot::List => {
                        // the first one's picture stands for a list without one of its own
                        let l = self.w.global::<Lists>();
                        if i == 0 && !avatar && !l.get_has_avatar() && matches!(l.get_kind().as_str(), "playlist" | "local" | "history") { l.set_tint(art::tint(&img)); }
                        vi(&self.items)
                    }
                    Slot::Shorts => vi(&self.shorts_row),
                    Slot::Related => vi(&self.related),
                    Slot::Queue => vi(&self.queue_model),
                    Slot::Comments => set_row(&self.comments, i, |r| r.id.as_str() == id, |r| r.avatar = img.clone()),
                    Slot::Guide => set_row(&self.guide_subs, i, |r| r.id.as_str() == id, |r| r.avatar = img.clone()),
                    Slot::YouHist => vi(&self.pg.you_hist),
                    Slot::YouLists => vi(&self.pg.you_lists),
                    Slot::Saves => self.put_save_picture(i, &id, img.clone()),
                    Slot::Side => self.put_side_picture(i, &id, img.clone()),
                }
            }
            Img::Banner => self.w.global::<Lists>().set_banner(img),
            Img::ListAvatar => { let l = self.w.global::<Lists>(); l.set_tint(art::tint(&img)); l.set_avatar(img); }
            Img::Lead(id) => { let l = self.w.global::<Lists>(); if l.get_lead_id().as_str() == id { l.set_lead_art(img); } }
            Img::WatchAvatar => self.w.global::<Watch>().set_avatar(img),
            Img::ShortsAvatar => self.w.global::<Shorts>().set_avatar(img),
            to @ (Img::Song(..) | Img::Card(..) | Img::QueueSong(..) | Img::Hit(..) | Img::HitCard(..) | Img::NowCover(_) | Img::NextSong(_) | Img::Kept(_) | Img::Four(..) | Img::Singer(_) | Img::MusicCover) => self.put_music_picture(&to, img),
            Img::MiniCover => self.w.global::<Mini>().set_cover(img),
            Img::Featured => {
                let l_win = self.w.clone_strong(); let l = l_win.global::<Lists>();
                let mut f = l.get_featured();
                f.thumb = img;
                l.set_featured(f);
            }
            Img::Shelf(si, i, id) => {
                // Search's rows in the middle of the results are numbered from 1000
                let m = if si >= 1000 { self.pg.mid_models.get(si - 1000).cloned() } else { self.shelf_models.get(si).cloned() };
                if let Some(m) = m { set_row(&m, i, |r| r.id.as_str() == id, |r| r.thumb = img.clone()); }
            }
            Img::Post(i, id, part) => {
                set_row(&self.posts_model, i, |r| r.id.as_str() == id, |r| match part {
                    0 => r.image = img.clone(),
                    1 => r.avatar = img.clone(),
                    _ => r.video.thumb = img.clone(),
                });
            }
            Img::AboutLink(i) => {
                let l_win = self.w.clone_strong(); let l = l_win.global::<Lists>();
                let links = l.get_about_links();
                if let Some(mut r) = links.row_data(i) { r.icon = img; links.set_row_data(i, r); }
            }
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
        if !force {
            // nobody pressed anything: what is on screen goes on meanwhile
            self.reading_for_page |= reshow;
            if self.reading { return; }
            self.reading = true;
            bg(|| ["settings", "lib", "music"].map(|k| engine::call_raw(k, json!({})).ok()), move |u, got| {
                u.reading = false;
                let reshow = std::mem::take(&mut u.reading_for_page);
                // (read anew meanwhile, after something was pressed)
                if u.rev >= rev { return; }
                u.rev = rev;
                u.take_store(got, reshow);
            });
            return;
        }
        self.rev = rev;
        self.take_store(["settings", "lib", "music"].map(|k| engine::call_raw(k, json!({})).ok()), reshow);
    }

    fn take_store(&mut self, [s, l, m]: [Option<Value>; 3], reshow: bool) {
        let old_lang = self.settings["lang"].clone();
        if let Some(s) = s { self.settings = s; }
        if let Some(l) = l {
            // (years of history take a moment to be thrown away, too)
            let old = std::mem::replace(&mut self.lib, l);
            std::thread::spawn(move || drop(old));
        }
        if let Some(m) = m { self.music_data = m; self.music_ids(); }
        self.apply_settings();
        self.fill_guide();
        let other_words = old_lang != self.settings["lang"];
        if !other_words { self.music_store_changed(); }
        if old_lang != self.settings["lang"] {
            let lang = self.text("lang");
            let _ = engine::call_raw("setLang", json!({ "lang": if lang.is_empty() { "en".to_string() } else { lang } }));
            TR.with(|t| t.borrow_mut().clear());
            // every text on screen again
            let s = self.stack.last().cloned().unwrap_or(Screen::Home);
            if !matches!(s, Screen::Watch(_)) { self.show(s); }
            self.music_again();
        } else if reshow {
            let s = self.stack.last().cloned();
            // the short pages made of the library (a long list keeps where it was scrolled to)
            let same = matches!(s, Some(Screen::Library | Screen::Playlists)) && self.lib_sig() == self.pg.lib_sig;
            if let Some(s @ (Screen::Library | Screen::Playlists | Screen::Stats)) = s { if !same { self.show(s); } }
        }
    }

    pub fn patch(&mut self, p: Value) {
        let _ = engine::call_raw("settingsPatch", json!({ "patch": p }));
        self.refresh_store(true);
    }

    /// the theme, the text size, the player's settings
    pub fn apply_settings(&mut self) {
        for (th, usual) in [(self.w.global::<Theme>(), 6), (self.music.w.global::<Theme>(), 5)] {
            th.set_mode(self.num("dark", 0.0) as i32);
            // (a setting of its own: "look" is the other apps', which have no such design)
            th.set_look(match self.num("deskLook", 5.0) as i32 { l @ (0 | 3 | 4) => l, _ => usual });
            th.set_corners((self.num("corners", 100.0) / 100.0) as f32);
            th.set_night_black(self.num("nightTheme", 2.0) as i32 == 3);
            th.set_text_scale(self.num("textScale", 1.0) as f32);
            th.set_motion(match self.num("motion", 0.0) as i32 { 0 => 1.0, 1 => 0.5, _ => 0.0 });
        }
        let nav_win = self.w.clone_strong(); let nav = nav_win.global::<Nav>();
        nav.set_guide_open(!self.flag("railCollapsed"));
        nav.set_home_off(self.flag("homeOff"));
        nav.set_no_shorts(self.flag("hideShorts") || self.flag("calm"));
        let extras: Vec<slint::SharedString> = prefs::RAIL_EXTRAS.iter().map(|(k, _)| *k)
            .filter(|k| self.settings["railExtra"].as_array().map(|a| a.iter().any(|x| x.as_str() == Some(k))).unwrap_or(false))
            .map(|k| k.into()).collect();
        nav.set_rail_extras(slint::ModelRc::new(slint::VecModel::from(extras)));
        self.player.set_light(self.flag("lightPicture"));
        self.player.set_buffer(self.flag("longBuffer"));
        self.player.set_audio_device(&self.text("audioDevice"));
        self.steady.each(|p| { p.set_buffer(self.flag("longBuffer")); p.set_audio_device(&self.text("audioDevice")); });
        self.apply_sound();
        self.fill_tone();
        self.w.global::<Lists>().set_hide_thumbs(self.flag("hideThumbs"));
        let wt_win = self.w.clone_strong(); let wt = wt_win.global::<Watch>();
        wt.set_hide_comments(self.flag("hideComments") || self.num("underVideo", 0.0) as i32 >= 1);
        wt.set_hide_related(self.flag("hideRelated") || self.flag("watchFocus"));
        wt.set_only_video(self.flag("watchFocus"));
        wt.set_big_related(self.flag("relatedCards"));
        self.w.global::<Player>().set_progress_line(self.flag("progressLine"));
        if self.flag("aiSlop") && self.ai_block.is_empty() { self.load_ai_slop(); }
        wt.set_neon(!self.flag("noNeon"));
        wt.set_under_mode(self.num("underVideo", 0.0) as i32);
        wt.set_show_title(!self.under_hidden("title"));
        wt.set_show_channel(!self.under_hidden("channel"));
        wt.set_show_subscribe(!self.under_hidden("subscribe"));
        wt.set_show_likes(!self.under_hidden("likes"));
        wt.set_show_later(!self.under_hidden("later"));
        wt.set_show_save(!self.under_hidden("save"));
        wt.set_show_share(!self.under_hidden("share"));
        self.apply_extras();
        self.apply_more();
    }

    /// a part under the video switched off in Settings (hideUnder)
    pub fn under_hidden(&self, part: &str) -> bool {
        self.settings["hideUnder"].as_array().map(|a| a.iter().any(|x| x.as_str() == Some(part))).unwrap_or(false)
    }

    /// in a list setting (railExtra, homeHidden...)
    pub fn in_setting(&self, field: &str, item: &str) -> bool {
        self.settings[field].as_array().map(|a| a.iter().any(|x| x.as_str() == Some(item))).unwrap_or(false)
    }

    /// your channels down the guide: seven, the rest on a page of their own
    pub fn fill_guide(&mut self) {
        let mut subs: Vec<(String, String, String)> = self.lib["subs"].as_object().map(|m| m.iter().map(|(id, s)| (
            id.clone(), s["name"].as_str().unwrap_or("").to_string(), s["thumb"].as_str().unwrap_or("").to_string(),
        )).collect()).unwrap_or_default();
        subs.sort_by(|a, b| a.1.to_lowercase().cmp(&b.1.to_lowercase()));
        let nav_win = self.w.clone_strong(); let nav = nav_win.global::<Nav>();
        nav.set_subs_total(subs.len() as i32);
        nav.set_subs_more(trs("Show {n} more").replace("{n}", &subs.len().saturating_sub(7).to_string()).into());
        let shown: Vec<_> = if subs.len() <= 8 { subs } else { subs.into_iter().take(7).collect() };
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
        // (the faces that are here already stay)
        let had: std::collections::HashMap<SharedString, Image> = (0..self.guide_subs.row_count()).filter_map(|i| self.guide_subs.row_data(i)).filter(|r| r.avatar.size().width > 0).map(|r| (r.id, r.avatar)).collect();
        let face = |id: &str| had.get(id).cloned();
        self.guide_subs.set_vec(shown.iter().map(|(id, name, _)| GuideSub { id: id.into(), name: name.into(), avatar: face(id).unwrap_or_default(), selected: *id == lit }).collect::<Vec<_>>());
        for (i, (id, _, thumb)) in shown.iter().enumerate() { if face(id).is_none() { self.image(thumb, Img::Row(Slot::Guide, i, id.clone(), true)); } }
    }

    // ------------------------------------------------------------------ going places
    pub fn go(&mut self, s: Screen) {
        // a page under the main tabs starts the way back over
        if matches!(s, Screen::Home | Screen::Shorts | Screen::Subs) { self.stack.clear(); }
        if let (Some(Screen::Watch(_)), Screen::Watch(_)) = (self.stack.last(), &s) { self.stack.pop(); }
        self.fr.forward.clear();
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
        if let Some(left) = self.stack.pop() { self.fr.forward.push(left); }
        let s = self.stack.last().cloned().unwrap_or(Screen::Home);
        self.show(s);
    }

    /// draws [s], loading what it shows
    pub fn show(&mut self, s: Screen) {
        self.sync_store(false, true);
        self.gen += 1;
        let nav_win = self.w.clone_strong(); let nav = nav_win.global::<Nav>();
        let leaving_watch = nav.get_page() == "watch" && !matches!(s, Screen::Watch(_));
        nav.set_page(s.page().into());
        nav.set_guide_over(false);
        nav.set_lit(s.lit().into());
        nav.set_can_back(self.stack.len() > 1);
        self.w.global::<Popup>().set_open(false);
        if leaving_watch { self.left_watch_page(); }
        if !matches!(s, Screen::Shorts) && self.shorts.active { self.leave_shorts(); }
        // Subscriptions without its feed (Settings → Focus): the channels
        let s = if matches!(s, Screen::Subs) && self.flag("subsFeedOff") { nav.set_page("manage-subs".into()); Screen::ManageSubs } else { s };
        self.fill_guide();
        match s {
            Screen::Watch(id) => self.show_watch(&id),
            Screen::Shorts => self.show_shorts(),
            Screen::Settings(cat) => self.show_settings(&cat),
            Screen::Downloads => self.show_saves(),
            other => self.show_list(other),
        }
        self.update_mini();
    }

    pub fn set_full(&mut self, on: bool) {
        // (the window first: what is in it is laid out once, for the size it has then)
        self.w.window().set_fullscreen(on);
        self.w.global::<Nav>().set_full_screen(on);
        self.w.global::<Player>().set_full(on);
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
        // typed again: fresh results, not the ones kept for Back
        self.search_again(&q);
        self.go(Screen::Search(q));
    }

    // ------------------------------------------------------------------ the clock
    /// five times a second: the store, the toast
    fn tick(&mut self) {
        // (what made the window stand still is told by the page it was on)
        let still = self.ticked.replace(Some(Instant::now())).map_or(0, |t| t.elapsed().as_millis());
        if (900..60_000).contains(&still) { bridge::note(&format!("[window] nothing moved for {still} ms on {}", self.w.global::<Nav>().get_page())); }
        self.hearing();
        if let Some(t) = self.toast_until { if Instant::now() > t { self.toast_until = None; self.pg.undo = None; self.w.global::<Nav>().set_toast("".into()); self.w.global::<Nav>().set_toast_action("".into()); } }
        self.refresh_store(false);
        { let _t = still::Took::by("extra_tick"); self.extra_tick(); }
        { let _t = still::Took::by("music_tick"); self.music_tick(); }
        { let _t = still::Took::by("song_tick"); self.song_tick(); }
        { let _t = still::Took::by("playing_tick"); self.playing_tick(); }
        self.discord_tick();
    }

    /// The song of the music window, at the foot of the guide.
    fn hearing(&self) {
        let w = self.w.clone_strong(); let h = w.global::<Hearing>();
        let m = self.music.w.global::<Music>();
        let has = m.get_has_now();
        if h.get_has() != has { h.set_has(has); }
        if !has { return; }
        let s = m.get_now();
        if h.get_title() != s.title { h.set_title(s.title.clone()); }
        if h.get_artist() != s.line { h.set_artist(s.line.clone()); }
        if h.get_cover() != s.cover { h.set_cover(s.cover); }
        let on = self.music.w.global::<Deck>().get_playing();
        if h.get_playing() != on { h.set_playing(on); }
    }

    /// a guide entry or a page by its key
    pub fn go_key(&mut self, k: &str) {
        if k == "music" { self.music_open(None); return; }
        let s = match k {
            "home" => Screen::Home, "shorts" => Screen::Shorts, "subs" => Screen::Subs, "library" => Screen::Library,
            "history" => Screen::History, "playlists" => Screen::Playlists, "wl" => Screen::Local("wl".into()),
            "likes" => Screen::Local("likes".into()), "stats" => Screen::Stats, "manage-subs" => Screen::ManageSubs,
            "settings" => Screen::Settings(String::new()), "downloads" => Screen::Downloads, "learned" => Screen::Learned,
            // the slim menu's Resume: the video playing, or the last one watched where it was left
            "resume" => {
                if self.player.stream().is_some() && !self.watch.video.id.is_empty() { Screen::Watch(self.watch.video.id.clone()) }
                else if let Some(v) = self.local_list("hist").into_iter().next() { self.open_video(v, None); return; }
                else { return; }
            }
            _ => Screen::Home,
        };
        self.go(s);
    }

    /// the keyboard, as YouTube's: k/space play, j/l 10 s, ←/→ 5 s, f full screen, t theater, m mute, c captions,
    /// n/p next and before, 0-9 a tenth of the way
    fn key(&mut self, k: &str, shift: bool, ctrl: bool) -> bool {
        if let Some(done) = self.frame_key(k, shift, ctrl) { return done; }
        let page = self.w.global::<Nav>().get_page();
        match k {
            // the page again
            "\u{f708}" => { let s = self.stack.last().cloned().unwrap_or(Screen::Home); if !matches!(s, Screen::Watch(_)) { self.pg.lib_sig = Default::default(); self.show(s); } return true; }
            // the window over the whole screen
            "\u{f70e}" => { let on = !self.w.global::<Nav>().get_full_screen(); self.set_full(on); return true; }
            _ => {}
        }
        if ctrl || self.player.stream().is_none() || !(page == "watch" || page == "shorts") { return false; }
        let (at_ms, len_ms) = self.whereabouts();
        let p_win = self.w.clone_strong(); let p = p_win.global::<Player>();
        let seek_by = |u: &mut Ui, sec: i64| {
            let to = (at_ms + sec * 1000).clamp(0, (len_ms - 500).max(0));
            u.seek_to(to);
            let p = u.w.global::<Player>();
            p.set_jump_side(if sec < 0 { -1 } else { 1 });
            p.set_jump_secs(sec.abs() as i32);
            p.set_jump_text(trs("{n} seconds").replace("{n}", &sec.abs().to_string()).into());
            p.set_jump_tick(p.get_jump_tick() + 1);
        };
        match k {
            "?" | "/" if shift => p.set_keys_open(true),
            "N" | "n" => self.next(),
            "P" | "p" => self.previous(),
            // (paused, the comma and the point go picture by picture)
            "," | "." if !self.player.wants() => self.picture_step(k == ","),
            "<" | "," => self.speed_step(-1),
            ">" | "." => self.speed_step(1),
            " " | "k" | "K" => self.press_play(),
            "s" => self.screenshot(),
            "z" => self.unzoom(),
            "+" | "=" => self.caption_step(1),
            "-" | "_" => self.caption_step(-1),
            "j" => seek_by(self, -10),
            "l" => seek_by(self, 10),
            "\u{f702}" => seek_by(self, if shift { -1 } else { -5 }),
            "\u{f703}" => seek_by(self, if shift { 1 } else { 5 }),
            "\u{f700}" => self.volume_step(5),
            "\u{f701}" => self.volume_step(-5),
            "\u{f729}" | "0" => self.seek_to(0),
            "f" => { let on = !self.w.global::<Nav>().get_full_screen(); self.set_full(on); }
            "t" => { let on = !p.get_theater(); p.set_theater(on); self.patch(json!({ "theater": on })); }
            "m" => self.toggle_mute(),
            "c" => self.toggle_captions(),
            d if d.len() == 1 && d.as_bytes()[0].is_ascii_digit() && len_ms > 0 => {
                let n = (d.as_bytes()[0] - b'0') as i64;
                self.seek_to(len_ms * n / 10);
            }
            _ => return false,
        }
        true
    }
}

/// no console window flashing up for a helper program
pub fn quiet(c: &mut std::process::Command) -> &mut std::process::Command {
    #[cfg(windows)]
    { use std::os::windows::process::CommandExt; c.creation_flags(0x0800_0000); }
    c
}

/// Where the app until now keeps its things: a first start takes its settings from there.
fn before() -> std::path::PathBuf {
    let base = std::env::var_os("APPDATA").map(std::path::PathBuf::from)
        .or_else(|| std::env::var_os("XDG_CONFIG_HOME").map(std::path::PathBuf::from))
        .or_else(|| std::env::var_os("HOME").map(|h| std::path::PathBuf::from(h).join(".config")));
    base.map(|b| b.join("TubeHaus")).unwrap_or_default()
}

/// This window's own folder.
pub(crate) fn data_dir() -> std::path::PathBuf { engine::started().data.clone() }

/// Opens a web address in the browser. (Titles and descriptions bring addresses too: only the web's, and nothing a shell reads.)
pub fn open_url(u: &str) {
    if !(u.starts_with("https://") || u.starts_with("http://")) || u.contains(['"', '\'', ' ', '\n']) { return; }
    let (p, a): (&str, &[&str]) = if cfg!(windows) { ("rundll32", &["url.dll,FileProtocolHandler"]) } else if cfg!(target_os = "macos") { ("open", &[]) } else { ("xdg-open", &[]) };
    let _ = quiet(std::process::Command::new(p).args(a).arg(u)).spawn();
}

/// What was copied stays there on Linux only while its owner lives: one for as long as the window does.
pub fn clipboard(f: impl FnOnce(&mut arboard::Clipboard) -> Result<(), arboard::Error>) -> bool {
    thread_local! { static C: RefCell<Option<arboard::Clipboard>> = const { RefCell::new(None) }; }
    C.with(|c| {
        let mut c = c.borrow_mut();
        if c.is_none() { *c = arboard::Clipboard::new().map_err(|e| bridge::note(&format!("clipboard: {e}"))).ok(); }
        c.as_mut().is_some_and(|c| f(c).map_err(|e| bridge::note(&format!("clipboard: {e}"))).is_ok())
    })
}
pub fn copy_text(t: &str) { let _ = clipboard(|c| c.set_text(t.to_owned())); }

/// What the program tells the window.
pub enum Order {
    /// started once more: this window comes to the front, with the video that was asked for ("/watch?v=…"); or TubeHaus
    /// Music's does ("/music")
    Open(String),
    /// from the engine: news, a stream about to begin, an update
    Said(Value),
    /// the icon beside the clock comes, or goes
    Tray(bool),
    /// it ends; true: and starts anew
    End(bool),
}

pub fn order(o: Order) { let _ = slint::invoke_from_event_loop(move || with(move |u| u.obey(o))); }

/// The window, until it ends. True: the program is to start anew.
pub fn run(start: engine::Start, hidden: bool) -> Result<bool, slint::PlatformError> {
    let args: Vec<String> = std::env::args().collect();
    let selftest = selftest::SelfTest::from_args(&args);
    let asked = start.video.clone();
    keep::open(&start.data, &before());
    engine::start(start);
    engine::draws_here();
    let settings = keep::settings();

    // (a card's own OpenGL, not the small one for phones Slint asks for by itself: with that the video goes another, slow way)
    #[cfg(all(windows, feature = "player"))]
    if passage::card_draws() { if let Err(e) = slint::BackendSelector::new().require_opengl().with_winit_custom_application_handler(frame::Quiet).select() { bridge::note(&format!("OpenGL: {e}")); } }
    let w = AppWindow::new()?;
    w.global::<T>().on_tr(|s| tr(&s));
    let music = music::MusicState::new(MusicWindow::new()?);
    // (started as TubeHaus Music: this window comes when it is asked for)
    let only_music = asked.as_deref() == Some(extra::MUSIC) || asked.is_none() && settings["openInMusic"] == true;
    w.global::<Nav>().set_version(VERSION.into());
    extra::place_window(w.window(), "place.txt");

    // the player hands each picture and its state over to the window's thread
    let shown = w.as_weak();
    let player = player::Player::new(
        |frame, serial| { let _ = slint::invoke_from_event_loop(move || with(move |u| u.got_frame(frame, serial))); },
        move || { let _ = shown.upgrade_in_event_loop(|w| w.window().request_redraw()); },
        |st| { let _ = slint::invoke_from_event_loop(move || with(move |u| u.got_state(st))); },
    );

    #[cfg(feature = "player")]
    gpu::attach(&w, player.source());
    #[cfg(feature = "player")]
    gpu::pace(music.w.window());
    { let weak = w.as_weak(); w.global::<Player>().on_view_moved(move || if let Some(w) = weak.upgrade() { w.window().request_redraw(); }); }

    let items = Rc::new(VecModel::default());
    let shorts_row = Rc::new(VecModel::default());
    let related = Rc::new(VecModel::default());
    let queue_model = Rc::new(VecModel::default());
    let comments = Rc::new(VecModel::default());
    let guide_subs = Rc::new(VecModel::default());
    let shelves_model = Rc::new(VecModel::default());
    let posts_model = Rc::new(VecModel::default());
    w.global::<Lists>().set_shelves(ModelRc::from(shelves_model.clone()));
    w.global::<Lists>().set_posts(ModelRc::from(posts_model.clone()));
    w.global::<Lists>().set_items(ModelRc::from(items.clone()));
    w.global::<Lists>().set_shorts(ModelRc::from(shorts_row.clone()));
    w.global::<Watch>().set_related(ModelRc::from(related.clone()));
    w.global::<Watch>().set_queue(ModelRc::from(queue_model.clone()));
    w.global::<Watch>().set_comments(ModelRc::from(comments.clone()));
    w.global::<Nav>().set_subs(ModelRc::from(guide_subs.clone()));

    let ui = Ui {
        w: w.clone_strong(),
        stack: vec![],
        gen: 0,
        wgen: 0,
        settings,
        lib: json!({}),
        music_data: json!({}),
        rev: -1, reading: false, reading_for_page: false,
        player,
        items, entries: vec![], shorts_row, shorts_entries: vec![], more: pages::More::None,
        resume_video: None, home_tab: "all".into(), subs_group: String::new(), search_filter: String::new(), channel_tabs: vec![],
        channel_tab_of: HashMap::new(), channel: None, shelves: vec![], shelf_models: vec![], shelves_model, posts: vec![], posts_model, about: None, about_for: String::new(),
        guide_subs, showing: 0, ticked: Default::default(),
        watch: Default::default(), related, queue_model, comments,
        shorts: Default::default(),
        music, steady: steady::Steady::new(),
        pref_defs: vec![], devices: player::Player::audio_devices(),
        autostart: false, device_region: String::new(), today_min: 0,
        ai_block: Default::default(), ai_warn: Default::default(), ai_loading: false,
        popup_for: None, ask_for: None, toast_until: None,
        selftest,
        pg: Default::default(),
        ex: Default::default(),
        fr: Default::default(),
        discord: Default::default(),
        playing: Default::default(),
    };
    UI.with(|c| *c.borrow_mut() = Some(ui));
    // what was being brought in, or saved, when it was closed
    carry::go_on();
    offline::go_on();

    wire(&w);
    with(|u| musicwin::wire(&u.music.w));

    with(move |u| {
        u.bind_pages();
        u.refresh_store(true);
        // (the person's own server is asked first, when that one is used: the pages come from there)
        if only_music && !hidden { u.music_up(); }
        u.begin(asked);
        if !only_music { u.welcome(); }
        if !player::Player::available() { u.toast("This build has no video player"); }
    });

    // the clock: the store and the toast; the player's position, captions and lyrics; the self-test
    let clock = slint::Timer::default();
    clock.start(slint::TimerMode::Repeated, Duration::from_millis(200), || with(|u| u.tick()));
    let fast = slint::Timer::default();
    fast.start(slint::TimerMode::Repeated, Duration::from_millis(100), || with(|u| { u.player_tick(); u.deck_tick(); ground::keep(u); }));
    let test = slint::Timer::default();
    test.start(slint::TimerMode::Repeated, Duration::from_millis(500), || with(selftest::step));
    // what the engine changed by itself is seen without anyone asking
    std::thread::spawn(|| loop { std::thread::sleep(Duration::from_secs(20)); bridge::look_again(); });

    w.window().on_close_requested(|| {
        // (a callback inside a callback can't have the app's state: then the window stays, and is closed a moment later)
        with(|u| u.close_window());
        slint::CloseRequestResponse::KeepWindowShown
    });
    if !hidden && !only_music { w.show()?; }
    let ended = slint::run_event_loop_until_quit();
    with(|u| { u.keep_place(); u.music_keep(); u.keep_queue(); u.count_song(); u.left_watch(); u.steady.stop(); u.player.stop(); u.leave_room(false); u.ex.tray = None; });
    engine::settle(Duration::from_secs(3));
    keep::flush();
    UI.with(|c| *c.borrow_mut() = None);
    ended?;
    Ok(extra::AGAIN.load(std::sync::atomic::Ordering::Relaxed))
}

/// the window's own callbacks; each page wires its own
fn wire(w: &AppWindow) {
    let nav = w.global::<Nav>();
    nav.on_go(|p| { let p = p.to_string(); with(move |u| u.go_key(&p)) });
    nav.on_open_music(|| with(|u| u.music_open(None)));
    nav.on_keep_folds(|| with(|u| {
        let n = u.w.global::<Nav>();
        let (you, subs, more) = (n.get_you_open(), n.get_subs_open(), n.get_more_open());
        keep::change("guide", |g| *g = json!({ "you": you, "subs": subs, "more": more }));
    }));
    let folds = keep::part("guide");
    nav.set_you_open(folds["you"] == true);
    nav.set_subs_open(folds["subs"] == true);
    nav.set_more_open(folds["more"] == true);
    nav.on_more(|x, y| with(move |u| u.more_menu(x, y)));
    let h = w.global::<Hearing>();
    h.on_open(|| with(|u| { u.music_open(None); if u.music.stack.last().is_none_or(|p| p.0 != crate::music::Page::Now) { u.music_now(); } }));
    h.on_toggle(|| with(|u| u.song_toggle()));
    h.on_next(|| with(|u| u.music_next()));
    nav.on_fold_guide(|fold| with(move |u| u.patch(json!({ "railCollapsed": fold }))));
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
    nav.on_leave_incognito(|| with(|u| { let _ = engine::call_raw("incognito", json!({ "on": false })); u.w.global::<Nav>().set_incognito(false); }));
    nav.on_key(|k, shift, ctrl| {
        let k = k.to_string();
        UI.with(|c| c.try_borrow_mut().ok().and_then(|mut u| u.as_mut().map(|u| u.key(&k, shift, ctrl)))).unwrap_or(false)
    });

    w.global::<Popup>().on_chose(|k| { let k = k.to_string(); with(move |u| u.menu_chose(&k)) });
    w.global::<Ask>().on_done(|ok| with(move |u| u.ask_done(ok)));
    w.global::<Mini>().on_open(|| with(|u| u.open_mini()));
    w.global::<Mini>().on_close(|| with(|u| u.close_mini()));
    // its width, pulled by the corner, kept for next time
    w.global::<Mini>().on_keep_docked(|on| with(move |u| { u.patch(serde_json::json!({ "miniDock": on })); u.update_mini(); }));
    // (told while the page is being put together, when the app's state may be in use)
    w.global::<Lists>().on_lead(|id| { let id = id.to_string(); slint::Timer::single_shot(Duration::ZERO, move || with(move |u| u.lead(id))); });
    w.global::<Mini>().on_keep_width(|px| with(move |u| { let n = px.round() as i64; if u.settings["miniWidth"].as_i64() != Some(n) { u.patch(serde_json::json!({ "miniWidth": n })); } }));

    w.global::<Watch>().on_follow(|link| { let link = link.to_string(); with(move |u| u.follow(&link)) });

    frame::wire(w);
    extra::wire(w);
    pages::wire(w);
    screens::wire(w);
    watch::wire(w);
    stage::wire(w);
    tone::wire(&w.global::<Tone>());
}
