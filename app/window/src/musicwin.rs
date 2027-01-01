//! TubeHaus Music: a window of its own, beside TubeHaus's. It is opened from there (Music at the side, Ctrl+Shift+M), from
//! its own entry in the Start menu, or by `--music`, and then nothing else opens. Here is what makes it a window: where it
//! stands, its bar, its name on the taskbar, the small one over the others, its keys, menus and questions. Its pages are
//! music.rs, what plays is steady.rs, its sound tone.rs, the drawing ui/musicwin.slint.
//!
//! Both windows belong to the one program: one library, one engine, and only one of them is heard at a time.
use std::time::{Duration, Instant};

use serde_json::{json, Value};
use slint::winit_030::{winit, EventResult, WinitWindowAccessor};
use slint::{ComponentHandle, ModelRc, PhysicalPosition, PhysicalSize, VecModel};

use crate::models::*;
use crate::music::Page;
use crate::pages::opt;
use crate::steady::Sleep;
use crate::{bg, engine, keep, shortcut, tr, trs, with, Ui};
use crate::{Ask, Deck, MenuOption, Music, MusicWindow, Popup, Screen, Theme, Tone, T};

/// Where a song was when its menu was opened.
#[derive(Clone, Copy, Debug, PartialEq)]
enum At { Page(usize), Queue(usize), Now }

/// What the open menu is about.
#[derive(Clone, Debug)]
enum Menu {
    Song(Song, At),
    /// these into a playlist
    Add(Vec<Song>),
    Card(Card),
    /// the album, artist or playlist on screen
    Head,
    Window,
    Sleep,
    /// how a list is sorted
    Sort,
    /// the artists that aren't played
    Blocked,
    /// the + over the library, and how that is sorted
    SideNew,
    SideSort,
}

/// What the open question is about.
#[derive(Clone, Debug)]
enum Question {
    /// a new playlist with these in it
    NewList(Vec<Song>),
    Rename(String),
    Delete(String),
    Reminder,
}

struct Before { size: PhysicalSize, at: PhysicalPosition, big: bool }

#[derive(Default)]
pub struct Win {
    /// it was opened, in this run
    begun: bool,
    /// it has its name on the taskbar
    named: bool,
    checked: bool,
    /// where it is: x, y, width, height, in the screen's own pixels
    place: Option<[i64; 4]>,
    big: bool,
    before: Option<Before>,
    bar: crate::frame::Bar,
    /// the system was told how a window without its bar is to look
    framed: bool,
    toast_until: Option<Instant>,
    undo: Option<Box<dyn FnOnce(&mut Ui)>>,
    menu: Option<Menu>,
    question: Option<Question>,
    /// the equalizer was moved: written down then
    pub tone_due: Option<Instant>,
}

const PLACE: &str = "music-place.txt";
const SMALL: f32 = 300.0;
/// The lyrics' sizes.
const WORDS: (f32, f32) = (0.7, 1.6);

fn model<T: Clone + 'static>(v: Vec<T>) -> ModelRc<T> { ModelRc::new(VecModel::from(v)) }

/// On YouTube Music's own site.
fn web(kind: &str, id: &str) -> String {
    let at = match kind {
        "song" => format!("watch?v={id}"),
        "artist" => format!("channel/{id}"),
        "playlist" => format!("playlist?list={}", id.strip_prefix("VL").unwrap_or(id)),
        _ => format!("browse/{id}"),
    };
    format!("https://music.youtube.com/{at}")
}

/// What a key does here.
#[derive(Debug, PartialEq)]
enum Key { Toggle, By(i64), Start, Next, Previous, Louder(f64), Mute, Shuffle, Repeat, Side(&'static str), Now, Small, Scroll(f32), Again, Sound, Other, Close, Quit, All }

/// As on YouTube Music: space and k play, j and l ten seconds, the arrows five, N and P the next and the one before, + and -
/// how loud, m quiet, s shuffle, r repeat, u what comes next, y the words, v the song over all of it, i the small window,
/// e the equalizer. `high`: of the page. None: not one of these.
fn key_of(k: &str, shift: bool, ctrl: bool, high: f32) -> Option<Key> {
    if ctrl {
        return Some(match k {
            "m" | "M" if shift => Key::Other,
            "a" | "A" => Key::All,
            "w" | "W" => Key::Close,
            "q" | "Q" => Key::Quit,
            "r" | "R" => Key::Again,
            "\u{f702}" => Key::Previous,
            "\u{f703}" => Key::Next,
            _ => return None,
        });
    }
    Some(match k {
        " " | "k" | "K" => Key::Toggle,
        "j" | "J" => Key::By(-10_000), "l" | "L" => Key::By(10_000),
        "\u{f702}" => Key::By(-5_000), "\u{f703}" => Key::By(5_000),
        "0" => Key::Start,
        "n" | "N" => Key::Next, "p" | "P" => Key::Previous,
        "+" | "=" => Key::Louder(0.05), "-" | "_" => Key::Louder(-0.05),
        "m" | "M" => Key::Mute, "s" | "S" => Key::Shuffle, "r" | "R" => Key::Repeat,
        "u" | "U" => Key::Side("queue"), "y" | "Y" => Key::Side("lyrics"),
        "v" | "V" => Key::Now, "i" | "I" => Key::Small, "e" | "E" => Key::Sound,
        "\u{f708}" => Key::Again,
        "\u{f700}" => Key::Scroll(-60.0), "\u{f701}" => Key::Scroll(60.0),
        "\u{f72c}" => Key::Scroll(-0.9 * high), "\u{f72d}" => Key::Scroll(0.9 * high),
        // (further than any page is long)
        "\u{f729}" => Key::Scroll(-4e6), "\u{f72b}" => Key::Scroll(4e6),
        _ => return None,
    })
}

impl Ui {
    // ------------------------------------------------------------------ the window
    pub(crate) fn music_shown(&self) -> bool { self.music.win.begun && self.music.w.window().is_visible() }

    /// The music window in front; what is on it comes with [Self::music_open].
    pub(crate) fn music_up(&mut self) {
        let first = !std::mem::replace(&mut self.music.win.begun, true);
        if first {
            self.music.win.big = crate::extra::place_window(self.music.w.window(), PLACE);
            let kept = keep::part("musicwin");
            let w = self.music.w.clone_strong(); let m = w.global::<Music>();
            // (kept by a version from before the panel: it is shown once)
            m.set_side(kept["side"].as_str().filter(|_| !kept["panelWide"].is_null()).unwrap_or("now").into());
            m.set_side_thin(kept["sideThin"] == true);
            if let Some(w) = kept["sideWide"].as_f64() { m.set_side_wide((w as f32).clamp(220.0, 460.0)); }
            if let Some(w) = kept["panelWide"].as_f64() { m.set_panel_wide((w as f32).clamp(280.0, 560.0)); }
            self.fill_side();
            m.set_on_top(kept["onTop"] == true);
            m.set_lyrics_size((kept["words"].as_f64().unwrap_or(1.0) as f32).clamp(WORDS.0, WORDS.1));
            self.fill_volume();
            self.fill_tone();
        }
        if let Err(e) = self.music.w.show() { crate::bridge::note(&format!("the music window: {e}")); return; }
        let win = self.music.w.window();
        win.set_minimized(false);
        let _ = win.with_winit_window(|w| w.focus_window());
    }

    /// The same at [to], or where it was. The first time with the queue of the last time.
    pub(crate) fn music_open(&mut self, to: Option<Page>) {
        self.music_up();
        self.bring_queue();
        match to {
            Some(p) => self.music_go(p),
            None => if self.music.stack.is_empty() { self.music_go(Page::Home); },
        }
    }

    /// Its close button. With the icon beside the clock the music goes on; without it, there would be nothing left to stop
    /// it with.
    pub(crate) fn music_close(&mut self) {
        if self.music.win.before.is_some() { self.music_small(false); return; }
        self.music_keep();
        self.keep_queue();
        let _ = self.music.w.hide();
        if self.ex.tray.is_some() { return; }
        self.pause_song();
        if !self.w.window().is_visible() { let _ = slint::quit_event_loop(); }
    }

    /// The window's own keys, in its top row.
    fn music_frame(&mut self, k: &str) {
        let w = self.music.w.clone_strong();
        let win = w.window();
        match k {
            "least" => win.set_minimized(true),
            "most" => { let on = !win.is_maximized(); win.set_maximized(on); w.global::<Music>().set_big(on); }
            "whole" => { let on = !win.is_fullscreen(); win.set_fullscreen(on); w.global::<Music>().set_whole(on); }
            _ => self.music_close(),
        }
    }

    /// How it was left, for the next time.
    pub(crate) fn music_keep(&mut self) {
        if !self.music.win.begun { return; }
        self.tone_tick(true);
        if let Some(p) = self.music.win.place { crate::extra::write_place(PLACE, p, self.music.win.big); }
        let m = self.music.w.global::<Music>();
        let (left, right, thin) = (f64::from(m.get_side_wide()), f64::from(m.get_panel_wide()), m.get_side_thin());
        let (side, top, words, volume) = (m.get_side().to_string(), m.get_on_top(), f64::from(m.get_lyrics_size()), self.steady.volume);
        keep::change("musicwin", |k| {
            if !k.is_object() { *k = json!({}); }
            (k["side"], k["onTop"], k["words"], k["volume"]) = (side.into(), top.into(), words.into(), volume.into());
            (k["sideWide"], k["panelWide"], k["sideThin"]) = (left.into(), right.into(), thin.into());
        });
    }

    /// Five times a second.
    pub(crate) fn music_tick(&mut self) {
        self.tone_tick(false);
        self.bring_glance(false);
        if self.music.win.toast_until.is_some_and(|t| Instant::now() > t) { self.hush(); }
        if !self.music_shown() { return; }
        let win = self.music.w.window();
        // its own name on the taskbar, once it is there to be named
        if !self.music.win.named { self.music.win.named = shortcut::name(win); }
        crate::frame::paint(win, &self.music.w.global::<Theme>(), &mut self.music.win.bar);
        #[cfg(windows)]
        if !self.music.win.framed {
            use winit::platform::windows::{CornerPreference, WindowExtWindows};
            self.music.win.framed = win.with_winit_window(|w| { w.set_undecorated_shadow(true); w.set_corner_preference(CornerPreference::Round); }).is_some();
        }
        if win.is_minimized() || self.music.win.before.is_some() { return; }
        let m = self.music.w.global::<Music>();
        // (the system can end it by itself)
        m.set_whole(win.is_fullscreen());
        if m.get_whole() { return; }
        self.music.win.big = win.is_maximized();
        m.set_big(self.music.win.big);
        if !self.music.win.big {
            let (p, s) = (win.position(), win.size());
            if s.width > 200 && s.height > 200 { self.music.win.place = Some([p.x.into(), p.y.into(), s.width.into(), s.height.into()]); }
        }
        if !self.music.win.checked { self.music.win.checked = true; if let Some(p) = self.music.win.place { crate::extra::on_a_screen(win, p); } }
    }

    /// The small window: the cover with the buttons on it, over the others; and back again.
    pub(crate) fn music_small(&mut self, on: bool) {
        if on == self.music.win.before.is_some() || on && !self.music.playing_song { return; }
        let w = self.music.w.clone_strong();
        let (win, m) = (w.window(), w.global::<Music>());
        if !on {
            let Some(b) = self.music.win.before.take() else { return };
            let (at, s) = (win.position(), win.size());
            keep::change("small-music", |k| *k = json!({ "x": at.x, "y": at.y, "w": s.width, "h": s.height }));
            m.set_small(false);
            // (a moment later, once its smallest size is the large window's again)
            let w = self.music.w.clone_strong();
            slint::Timer::single_shot(Duration::from_millis(30), move || {
                w.window().set_size(b.size);
                w.window().set_position(b.at);
                if b.big { w.window().set_maximized(true); }
            });
            return;
        }
        let big = win.is_maximized();
        // (still as large as the screen at this moment: its own size is the one it had before that)
        let (size, at) = match self.music.win.place { Some([x, y, w, h]) if big => (PhysicalSize::new(w as u32, h as u32), PhysicalPosition::new(x as i32, y as i32)), _ => (win.size(), win.position()) };
        if big { win.set_maximized(false); }
        self.music.win.before = Some(Before { size, at, big });
        m.set_small(true);
        let (to, at) = crate::frame::small_place(win, "small-music", (SMALL, SMALL), (24, 72));
        win.set_size(to);
        if let Some(at) = at { win.set_position(at); }
    }

    // ------------------------------------------------------------------ what it says and asks
    /// A word at the foot of the music window; of TubeHaus's own when that isn't there.
    pub(crate) fn say(&mut self, text: &str) {
        if !self.music_shown() || self.music.win.before.is_some() { self.toast(text); return; }
        self.music.win.undo = None;
        let m = self.music.w.global::<Music>();
        m.set_toast_action("".into());
        m.set_toast(text.into());
        self.music.win.toast_until = Some(Instant::now() + Duration::from_millis(2500));
    }

    /// The same with a button.
    pub(crate) fn say_do(&mut self, text: &str, label: &str, f: impl FnOnce(&mut Ui) + 'static) {
        self.say(text);
        if !self.music_shown() { return; }
        self.music.win.undo = Some(Box::new(f));
        self.music.w.global::<Music>().set_toast_action(tr(label));
        self.music.win.toast_until = Some(Instant::now() + Duration::from_secs(6));
    }

    fn hush(&mut self) {
        (self.music.win.toast_until, self.music.win.undo) = (None, None);
        let m = self.music.w.global::<Music>();
        m.set_toast("".into());
        m.set_toast_action("".into());
    }

    fn music_menu(&mut self, about: Menu, items: Vec<MenuOption>, x: f32, y: f32) {
        let p = self.music.w.global::<Popup>();
        // (one menu out of another: drawn anew, at its own size)
        p.set_open(false);
        p.set_items(model(items));
        p.set_at_x(x);
        p.set_at_y(y);
        p.set_open(true);
        self.music.win.menu = Some(about);
    }

    fn menu_at(&self) -> (f32, f32) { let p = self.music.w.global::<Popup>(); (p.get_at_x(), p.get_at_y()) }

    fn music_ask(&mut self, about: Question, title: &str, text: &str, input: Option<&str>, ok: &str, danger: bool) {
        let a = self.music.w.global::<Ask>();
        a.set_title(tr(title));
        a.set_text(text.into());
        a.set_has_input(input.is_some());
        a.set_input(input.unwrap_or("").into());
        a.set_ok(tr(ok));
        a.set_danger(danger);
        a.set_cancel("".into());
        a.set_open(true);
        self.music.win.question = Some(about);
    }

    /// Settings → Wellbeing, while music plays.
    pub(crate) fn music_remind(&mut self, text: &str) {
        self.music_ask(Question::Reminder, "Wellbeing", text, None, "OK", false);
        self.music.w.global::<Ask>().set_cancel(tr("Watch time"));
    }

    fn music_asked(&mut self, ok: bool) {
        let w = self.music.w.clone_strong(); let a = w.global::<Ask>();
        a.set_open(false);
        let Some(q) = self.music.win.question.take() else { return };
        if !ok { if matches!(q, Question::Reminder) { self.come(); self.go(Screen::Stats); } return; }
        let typed = a.get_input().trim().to_string();
        match q {
            Question::NewList(songs) => if !typed.is_empty() { self.make_list(typed, songs); },
            Question::Rename(id) => {
                if typed.is_empty() { return; }
                match engine::call_raw("renamePlaylist", json!({ "id": id, "title": typed })) { Ok(_) => { self.refresh_store(true); self.music_again(); } Err(e) => self.say(&trs(&e.text)) }
            }
            Question::Delete(id) => match engine::call_raw("deletePlaylist", json!({ "id": id })) {
                Ok(_) => {
                    self.refresh_store(true);
                    // (nor is it found by going back)
                    self.music.stack.retain(|p| p.0 != Page::Mine(id.clone()));
                    let to = self.music.stack.last().map_or(Page::Library, |p| p.0.clone());
                    self.music_go(to);
                    self.say(&trs("Done"));
                }
                Err(e) => self.say(&trs(&e.text)),
            },
            Question::Reminder => {}
        }
    }

    // ------------------------------------------------------------------ playlists
    /// A playlist with these in it.
    pub(crate) fn make_list(&mut self, title: String, songs: Vec<Song>) {
        bg(move || {
            (engine::call_raw("newMusicList", json!({ "title": title, "songs": songs })), title, songs.is_empty())
        }, |u, (r, title, empty)| match r {
            Ok(id) => {
                u.refresh_store(true);
                u.music_store_changed();
                let id = id.as_str().unwrap_or("").to_string();
                if id.is_empty() { return; }
                if empty { u.music_go(Page::Mine(id)); return; }
                u.say_do(&trs("Saved to {name}").replace("{name}", &title), "Open", move |u| u.music_go(Page::Mine(id)));
            }
            Err(e) => u.say(&trs(&e.text)),
        });
    }

    /// Into a playlist, without those that are in it.
    pub(crate) fn put_in(&mut self, list: String, songs: Vec<Song>) {
        let new: Vec<Song> = songs.into_iter().filter(|s| !self.in_list(&list, &s.id)).collect();
        let name = self.local_title(&list);
        if new.is_empty() { self.say(&trs("Already in {name}").replace("{name}", &name)); return; }
        bg(move || {
            engine::call_raw("putSongs", json!({ "id": list, "songs": new })).map(|_| list)
        }, move |u, r| {
            u.refresh_store(true);
            u.music_store_changed();
            match r { Ok(list) => u.say_do(&trs("Saved to {name}").replace("{name}", &name), "Open", move |u| u.music_go(Page::Mine(list))), Err(e) => u.say(&trs(&e.text)) }
        });
    }

    pub(crate) fn add_menu(&mut self, songs: Vec<Song>, x: f32, y: f32) {
        if songs.is_empty() { return; }
        let mut items = vec![opt("new", &trs("New playlist"), "add")];
        let mut all: Vec<(i64, String, String)> = self.lib["playlists"].as_object().into_iter().flatten().filter(|(_, p)| p["music"] == true)
            .map(|(k, p)| (p["updated"].as_i64().unwrap_or(0), k.clone(), p["title"].as_str().unwrap_or("").to_string())).collect();
        all.sort_by_key(|p| std::cmp::Reverse(p.0));
        for (_, k, t) in all {
            let mut o = opt(&k, &t, "playlist-play");
            o.on = songs.iter().all(|s| self.in_list(&k, &s.id));
            items.push(o);
        }
        self.music_menu(Menu::Add(songs), items, x, y);
    }

    fn like_song(&mut self, s: &Song) {
        let on = !self.liked_song(&s.id);
        if let Err(e) = engine::call_raw("likeSong", json!({ "song": s.meta(), "on": on })) { self.say(&trs(&e.text)); return; }
        self.refresh_store(true);
        self.music_store_changed();
        self.say(&trs(if on { "Added to your liked songs" } else { "Removed from your liked songs" }));
    }

    // ------------------------------------------------------------------ artists that aren't played
    fn block_artist(&mut self, id: &str, name: &str, on: bool) {
        let mut all: Vec<Value> = self.settings["musicBlocked"].as_array().cloned().unwrap_or_default();
        all.retain(|b| !(b["id"].as_str() == Some(id) && b["name"].as_str() == Some(name)));
        if on { all.push(json!({ "id": id, "name": name })); }
        self.patch(json!({ "musicBlocked": all }));
        if on {
            // what comes next is theirs no longer either; what plays plays on
            let at = self.music.at;
            let keep: Vec<bool> = self.music.queue.iter().enumerate().map(|(i, s)| i <= at || self.may_play(s)).collect();
            let mut k = keep.iter();
            self.music.queue.retain(|_| *k.next().unwrap_or(&true));
            self.fill_queue_songs();
            let (id, back) = (id.to_owned(), name.to_owned());
            self.say_do(&trs("{name} won't be played by itself any more").replace("{name}", name), "Undo", move |u| u.block_artist(&id, &back, false));
        }
        if matches!(self.music.stack.last(), Some((Page::Home | Page::Explore, _))) { self.music_again(); }
    }

    // ------------------------------------------------------------------ the menus
    fn song_menu(&mut self, s: Song, at: At, x: f32, y: f32) {
        let mut i = vec![];
        if at != At::Now {
            i.push(opt("next", &trs("Play next"), "queue-music"));
            i.push(opt("queue", &trs("Add to queue"), "playlist-play"));
        }
        i.push(opt("radio", &trs("Start radio"), "sparkle"));
        i.push(opt("like", &trs(if self.liked_song(&s.id) { "Unlike" } else { "Like" }), "favorite"));
        i.push(opt("add", &trs("Save to playlist"), "library-add"));
        if !s.album_id.is_empty() { i.push(opt("album", &trs("Go to album"), "album")); }
        if !s.artist_id.is_empty() { i.push(opt("artist", &trs("Go to artist"), "person")); }
        i.push(match self.kept_here(&s.id) {
            2 => opt("unsave", &trs("Remove from this computer"), "download-done"),
            1 => opt("unsave", &trs("Stop saving"), "close"),
            _ => opt("save", &trs("Save on this computer"), "download"),
        });
        i.push(opt("watch", &trs("Watch video"), "music-video"));
        i.push(opt("share", &trs("Copy link"), "share"));
        match at {
            // (a proposed one isn't in it)
            At::Page(n) if n as i32 >= self.music.w.global::<Music>().get_list_count() => {}
            At::Page(n) => if let Some((Page::Mine(_), _)) = self.music.stack.last() {
                if self.music.w.global::<Music>().get_can_pull() {
                    if n > 0 { i.push(opt("top", &trs("Move to the top"), "keyboard-arrow-up")); }
                    if n + 1 < self.music.songs.len() { i.push(opt("end", &trs("Move to the end"), "keyboard-arrow-down")); }
                }
                i.push(opt("out", &trs("Remove from playlist"), "delete"));
            },
            At::Queue(_) => i.push(opt("drop", &trs("Remove from queue"), "close")),
            At::Now => {
                i.push(opt("sleep", &trs("Sleep timer"), "timer"));
                i.push(opt("small", &trs("Mini player"), "pip"));
            }
        }
        if !s.artist.is_empty() { i.push(opt("block", &trs("Don't play this artist"), "close")); }
        self.music_menu(Menu::Song(s, at), i, x, y);
    }

    fn song_chose(&mut self, s: Song, at: At, k: &str) {
        match k {
            "next" => self.queue_in(vec![s], true),
            "queue" => self.queue_in(vec![s], false),
            // (what plays plays on, and what comes after it changes)
            "radio" if at == At::Now => { self.queue_clear(); self.music.radio = true; self.more_radio(); self.say(&trs("Songs like this one come next")); }
            "radio" => { let id = s.id.clone(); self.play_radio(&id, Some(s)); }
            "like" => self.like_song(&s),
            "add" => { let (x, y) = self.menu_at(); self.add_menu(vec![s], x, y); }
            "album" => self.music_go(Page::Album(s.album_id)),
            "artist" => self.music_go(Page::Artist(s.artist_id)),
            "share" => self.share("song", &s.id),
            "watch" => self.watch_song(s),
            "save" => self.save_songs(vec![s], true),
            "unsave" => self.save_songs(vec![s], false),
            "top" => if let At::Page(n) = at { self.move_song(n, 0); },
            "end" => if let At::Page(n) = at { self.move_song(n, self.music.whole.len().saturating_sub(1)); },
            "out" => if let Some((Page::Mine(list), _)) = self.music.stack.last().cloned() { self.take_out(list, s); },
            "drop" => if let At::Queue(i) = at { if self.music.queue.get(i).is_some_and(|q| q.id == s.id) { self.queue_drop(i); } },
            "sleep" => { let (x, y) = self.menu_at(); self.sleep_menu(x, y); }
            "small" => self.music_small(true),
            "block" => self.block_artist(&s.artist_id, &s.artist, true),
            _ => {}
        }
    }

    /// A video's song here, and songs like it after it. (A music video gives way to the recording by itself.)
    pub(crate) fn listen_to(&mut self, v: &Video) {
        if v.id.is_empty() { return; }
        self.player.pause();
        self.music_open(None);
        let artist = v.author.trim_end_matches(" - Topic").trim_end_matches("VEVO").to_owned();
        self.play_radio(&v.id, Some(Song { id: v.id.clone(), title: v.title.clone(), artist, artist_id: v.channel_id.clone(), length_sec: v.length_sec, ..Default::default() }));
        if !matches!(self.music.stack.last(), Some((Page::Now, _))) { self.music_now(); }
    }

    /// Its video, in the other window: the first that YouTube finds under its name.
    fn watch_song(&mut self, s: Song) {
        let q = format!("{} {}", s.artist, s.title);
        self.pause_song();
        self.come();
        let (gen, q2) = (self.gen, q.clone());
        crate::bg(move || crate::engine::call::<crate::models::Page<crate::models::Item>>("search", json!({ "q": q2, "params": "" })).ok(), move |u, r| {
            if u.gen != gen { return; }
            let found = r.into_iter().flat_map(|p| p.items).find_map(|i| match i { crate::models::Item::Video(v) if v.id != s.id && !v.short && !v.live && !v.author.ends_with(" - Topic") => Some(v), _ => None });
            match found { Some(v) => u.open_video(v, None), None => u.search(q) }
        });
    }

    fn share(&mut self, kind: &str, id: &str) { crate::copy_text(&web(kind, id)); self.say(&trs("Link copied")); }

    fn card_menu(&mut self, c: Card, x: f32, y: f32) {
        let mut i = vec![opt("play", &trs("Play"), "play-arrow"), opt("shuffle", &trs("Shuffle"), "shuffle"), opt("next", &trs("Play next"), "queue-music"), opt("queue", &trs("Add to queue"), "playlist-play")];
        match c.kind.as_str() {
            "local" => {
                i.push(opt("save", &trs("Save on this computer"), "download"));
                i.push(opt("rename", &trs("Rename"), "edit"));
                i.push(opt("delete", &trs("Delete playlist"), "delete"));
            }
            "mix" | "own" => { i.push(opt("keep", &trs("Save as a playlist"), "library-add")); i.push(opt("save", &trs("Save on this computer"), "download")); }
            "liked" | "saved" => {}
            "radio" => { i.truncate(1); i.push(opt("keep", &trs("Save as a playlist"), "library-add")); }
            "words" | "genre" => i.clear(),
            kind => {
                if kind == "artist" {
                    i.push(opt("follow", &trs(if self.lib["subs"][c.id.as_str()].is_object() { "Unfollow" } else { "Follow" }), "person"));
                } else {
                    i.push(if self.on_shelf(&c.id) { opt("unshelve", &trs("Remove from library"), "check") } else { opt("shelve", &trs("Save to library"), "library-add") });
                }
                if kind == "playlist" { i.push(opt("keep", &trs("Save as a playlist"), "playlist-play")); }
                if kind != "artist" { i.push(opt("save", &trs("Save on this computer"), "download")); }
                i.push(opt("share", &trs("Copy link"), "share"));
                if kind == "artist" { i.push(opt("block", &trs("Don't play this artist"), "close")); }
            }
        }
        if c.kind == "local" || self.on_shelf(&c.id) { i.push(if self.pinned(&c.id) { opt("unpin", &trs("Unpin"), "keyboard-arrow-down") } else { opt("pin", &trs("Pin to the top"), "keyboard-arrow-up") }); }
        if !i.is_empty() { self.music_menu(Menu::Card(c), i, x, y); }
    }

    fn card_chose(&mut self, c: Card, k: &str) {
        match k {
            "play" => self.play_card(c, "play"),
            "shuffle" => self.play_card(c, "shuffle"),
            "next" => self.play_card(c, "next"),
            "queue" => self.play_card(c, "queue"),
            "save" => self.play_card(c, "save"),
            "keep" => self.play_card(c, "keep"),
            "follow" => self.follow_artist(c.id, c.title, c.art),
            "shelve" | "unshelve" => { self.shelve(&c, k == "shelve"); self.say(&trs(if k == "shelve" { "Added to your library" } else { "Removed from your library" })); }
            "pin" | "unpin" => self.pin(&c.id, k == "pin"),
            "rename" => self.ask_rename(c.id, &c.title),
            "delete" => self.ask_delete(c.id, &c.title),
            "share" => self.share(&c.kind, &c.id),
            "block" => self.block_artist(&c.id, &c.title, true),
            _ => {}
        }
    }

    fn ask_rename(&mut self, id: String, name: &str) { self.music_ask(Question::Rename(id), "Rename playlist", "", Some(name), "Save", false); }
    fn ask_delete(&mut self, id: String, name: &str) { self.music_ask(Question::Delete(id), "Delete playlist", name, None, "Delete", true); }

    fn head_menu(&mut self, x: f32, y: f32) {
        let (id, page) = (self.music.head.0.clone(), self.music.stack.last().map(|p| p.0.clone()));
        let mut i = vec![opt("next", &trs("Play next"), "queue-music"), opt("queue", &trs("Add to queue"), "playlist-play"), opt("add", &trs("Save to playlist"), "library-add")];
        if matches!(page, Some(Page::Mine(_) | Page::List { .. } | Page::Liked | Page::Saved | Page::Heard | Page::Own(_) | Page::Album(_))) { i.push(opt("write", &trs("Save as a file"), "download")); }
        match page {
            Some(Page::Mine(_)) => { i.push(opt("doubles", &trs("Remove duplicates"), "remove")); i.push(opt("rename", &trs("Rename"), "edit")); i.push(opt("delete", &trs("Delete playlist"), "delete")); }
            Some(Page::List { .. }) => { i.push(opt("copy", &trs("Save as a playlist"), "library-add")); i.push(opt("share", &trs("Copy link"), "share")); }
            Some(Page::Artist(_)) => { i.push(opt("share", &trs("Copy link"), "share")); i.push(opt("block", &trs("Don't play this artist"), "close")); }
            _ if !id.is_empty() => i.push(opt("share", &trs("Copy link"), "share")),
            _ => {}
        }
        self.music_menu(Menu::Head, i, x, y);
    }

    fn head_chose(&mut self, k: &str) {
        let (id, name, _) = self.music.head.clone();
        let page = self.music.stack.last().map(|p| p.0.clone());
        match k {
            "next" => { let s = self.head_songs(); self.queue_in(s, true); }
            "queue" => { let s = self.head_songs(); self.queue_in(s, false); }
            "add" => { let (s, (x, y)) = (self.head_songs(), self.menu_at()); self.add_menu(s, x, y); }
            "write" => self.write_list(),
            "copy" => { let s = self.music.whole.clone(); self.keep_list(name, s); }
            "doubles" => self.remove_doubles(id),
            "rename" => self.ask_rename(id, &name),
            "delete" => self.ask_delete(id, &name),
            "share" => self.share(match page { Some(Page::Artist(_)) => "artist", Some(Page::List { .. }) => "playlist", _ => "album" }, &id),
            "block" => self.block_artist(&id, &name, true),
            _ => {}
        }
    }

    fn sleep_menu(&mut self, x: f32, y: f32) {
        let now = self.steady.sleep;
        let mut i: Vec<MenuOption> = [15, 30, 45, 60, 90].iter().map(|n| opt(&n.to_string(), &trs("{n} min").replace("{n}", &n.to_string()), "timer")).collect();
        let mut song = opt("song", &trs("End of the song"), "music");
        song.on = now == Sleep::Song;
        i.push(song);
        if now != Sleep::Off { i.push(opt("off", &trs("Turn off the sleep timer"), "close")); }
        self.music_menu(Menu::Sleep, i, x, y);
    }

    fn window_menu(&mut self, x: f32, y: f32) {
        let m = self.music.w.global::<Music>();
        let words = m.get_side() == "lyrics" || m.get_page() == "now";
        let mut top = opt("top", &trs("Always on top"), "pip");
        top.on = m.get_on_top();
        let mut i = vec![opt("tone", &trs("Equalizer"), "tune"), opt("sleep", &trs("Sleep timer"), "timer")];
        if self.music.playing_song { i.push(opt("small", &trs("Mini player"), "pip")); }
        i.push(top);
        if words { i.push(opt("larger", &trs("Larger lyrics"), "add")); i.push(opt("smaller", &trs("Smaller lyrics"), "remove")); }
        if self.settings["musicBlocked"].as_array().is_some_and(|a| !a.is_empty()) { i.push(opt("blocked", &trs("Artists that aren't played"), "person")); }
        if shortcut::CAN { i.push(opt("shortcut", &trs("Add a TubeHaus Music shortcut"), "download")); }
        i.push(opt("settings", &trs("Settings"), "settings"));
        i.push(opt("main", &trs("Open TubeHaus"), "live-tv"));
        self.music_menu(Menu::Window, i, x, y);
    }

    fn window_chose(&mut self, k: &str) {
        let w = self.music.w.clone_strong(); let m = w.global::<Music>();
        let (x, y) = self.menu_at();
        match k {
            "tone" => w.global::<Tone>().set_open(true),
            "sleep" => self.sleep_menu(x, y),
            "small" => self.music_small(true),
            "top" => m.set_on_top(!m.get_on_top()),
            "larger" | "smaller" => m.set_lyrics_size((m.get_lyrics_size() + if k == "larger" { 0.15 } else { -0.15 }).clamp(WORDS.0, WORDS.1)),
            "blocked" => {
                let i = self.settings["musicBlocked"].as_array().into_iter().flatten().enumerate().map(|(n, b)| opt(&n.to_string(), b["name"].as_str().unwrap_or(""), "close")).collect();
                self.music_menu(Menu::Blocked, i, x, y);
            }
            "shortcut" => bg(shortcut::make, |u, r| match r {
                Ok(()) => u.say(&trs(shortcut::MADE)),
                Err(e) => { crate::bridge::note(&format!("shortcut: {e}")); u.say(&trs("The shortcut couldn't be made")); }
            }),
            "settings" => { self.come(); self.go(Screen::Settings("music".into())); }
            "main" => self.come(),
            _ => {}
        }
    }

    fn music_chose(&mut self, k: &str) {
        let Some(m) = self.music.win.menu.take() else { return };
        match m {
            Menu::Song(s, at) => self.song_chose(s, at, k),
            Menu::Add(songs) => if k == "new" { self.music_ask(Question::NewList(songs), "New playlist", "", Some(""), "Create", false); } else { self.put_in(k.to_string(), songs); },
            Menu::Card(c) => self.card_chose(c, k),
            Menu::Head => self.head_chose(k),
            Menu::Window => self.window_chose(k),
            Menu::Sort => self.sort_list(k),
            Menu::SideSort => self.side_sort(k),
            Menu::SideNew => if k == "bring" { self.music_go(Page::Bring); } else { self.music_ask(Question::NewList(vec![]), "New playlist", "", Some(""), "Create", false); },
            Menu::Sleep => self.sleep_at(match k {
                "song" => Sleep::Song,
                n => n.parse().ok().map_or(Sleep::Off, |n: u64| Sleep::At(Instant::now() + Duration::from_secs(n * 60))),
            }),
            Menu::Blocked => if let Some(b) = k.parse().ok().and_then(|n: usize| self.settings["musicBlocked"].get(n).cloned()) {
                let name = b["name"].as_str().unwrap_or("").to_string();
                self.block_artist(b["id"].as_str().unwrap_or(""), &name, false);
                self.say(&trs("{name} may be played again").replace("{name}", &name));
            },
        }
    }

    /// What stands at the right of the page: "" nothing, "now", "queue", "lyrics".
    fn pick_side(&mut self, to: &str) {
        self.music.w.global::<Music>().set_side(to.into());
        self.fill_singer();
        self.music_keep();
    }

    fn side_menu(&mut self, what: &str, x: f32, y: f32) {
        if what == "sort" { let i = self.side_sorts(); self.music_menu(Menu::SideSort, i, x, y); return; }
        self.music_menu(Menu::SideNew, vec![opt("new", &trs("New playlist"), "add"), opt("bring", &trs("Bring in playlists"), "link")], x, y);
    }

    // ------------------------------------------------------------------ the keys
    fn music_key(&mut self, k: &str, shift: bool, ctrl: bool) -> bool {
        let win = self.music.w.window();
        let high = (win.size().height as f32 / win.scale_factor().max(0.1) - 144.0).max(100.0);
        let Some(key) = key_of(k, shift, ctrl, high) else { return false };
        let w = self.music.w.clone_strong(); let m = w.global::<Music>();
        match key {
            Key::Toggle => self.song_toggle(),
            Key::By(ms) => { let (at, len) = self.song_place(); self.seek_song((at + ms).clamp(0, (len - 500).max(0))); }
            Key::Start => self.seek_song(0),
            Key::Next => self.music_next(),
            Key::Previous => self.music_prev(),
            Key::Louder(by) => {
                let v = (if self.steady.muted { 0.0 } else { self.steady.volume } + by).clamp(0.0, 1.0);
                self.song_volume(v);
                self.say(&format!("{}%", (v * 100.0).round() as i32));
            }
            Key::Mute => self.song_mute(),
            Key::Shuffle => self.toggle_shuffle(),
            Key::Repeat => self.cycle_repeat(),
            Key::Side(s) => self.pick_side(if m.get_side() == s { "" } else { s }),
            Key::All => self.pick_all(),
            Key::Now => self.music_now(),
            Key::Small => { let on = self.music.win.before.is_none(); self.music_small(on); }
            Key::Scroll(by) => self.glide_in(by, true),
            Key::Again => self.music_again(),
            Key::Sound => { let t = w.global::<Tone>(); t.set_open(!t.get_open()); }
            Key::Other => self.come(),
            // (this is a key's callback: the window goes once that is over)
            Key::Close => slint::Timer::single_shot(Duration::ZERO, || with(|u| u.music_close())),
            Key::Quit => { let _ = slint::quit_event_loop(); }
        }
        true
    }
}

/// Whether a video is a song's, by its channel and its title.
pub(crate) fn sings(v: &Video) -> bool {
    if v.id.is_empty() || v.live || v.short || v.length_sec > 1200 { return false; }
    let t = v.title.to_lowercase();
    v.author.ends_with(" - Topic") || v.author.ends_with("VEVO")
        || ["official video", "official music", "music video", "official audio", "official lyric", "lyric video", "lyrics", "official mv", "m/v", " mv", "[mv]", "(mv)", "가사", "뮤직비디오", "歌詞"].iter().any(|w| t.contains(w))
}

pub(crate) fn wire(w: &MusicWindow) {
    w.global::<T>().on_tr(|s| tr(&s));
    let m = w.global::<Music>();
    m.on_go(|p| {
        let p = p.to_string();
        with(move |u| match p.as_str() {
            "now" => u.music_now(),
            "explore" => u.music_go(Page::Explore),
            "library" => u.music_go(Page::Library),
            "liked" => u.music_go(Page::Liked),
            "saved" => u.music_go(Page::Saved),
            "stats" => u.music_go(Page::Stats),
            "bring" => u.music_go(Page::Bring),
            _ => { u.music.w.global::<Music>().set_query("".into()); u.music_go(Page::Home) }
        })
    });
    m.on_back(|| with(|u| u.music_back()));
    m.on_forward(|| with(|u| u.music_forward()));
    m.on_open_list(|id| { let id = id.to_string(); with(move |u| u.music_go(Page::Mine(id))) });
    m.on_retry(|| with(|u| u.music_again()));
    m.set_own_frame(cfg!(windows));
    m.on_frame(|k| { let k = k.to_string(); with(move |u| u.music_frame(&k)) });
    m.on_recut(|| with(|u| u.recut()));
    m.on_seen(|kind, from, n| { let kind = kind.to_string(); with(move |u| u.music_seen(&kind, from.max(0) as usize, n.max(0) as usize)) });
    m.on_toast_act(|| with(|u| { let f = u.music.win.undo.take(); u.hush(); if let Some(f) = f { f(u); } }));
    m.on_pick_mood(|i| with(move |u| u.pick_mood(i)));
    m.on_pick_filter(|f| { let f = f.to_string(); with(move |u| u.pick_filter(&f)) });
    m.on_search(|q| { let q = q.to_string(); with(move |u| u.music_search(&q)) });
    m.on_typed(|q| { let q = q.to_string(); with(move |u| u.music_typed(q)) });
    m.on_forget_search(|q| { let q = q.to_string(); with(move |u| u.forget_search(&q)) });
    m.on_play(|i| with(move |u| u.play_here(i.max(0) as usize)));
    m.on_play_shelf(|n, shuffled| with(move |u| u.play_shelf(n.max(0) as usize, shuffled)));
    m.on_more_of(|n| with(move |u| u.more_of(n.max(0) as usize)));
    m.on_head_action(|a| { let a = a.to_string(); with(move |u| u.head_action(&a)) });
    m.on_head_menu(|x, y| with(move |u| u.head_menu(x, y)));
    m.on_open_card(|c| with(move |u| if let Some(c) = u.card_by(&c) { u.open_card(c) }));
    m.on_play_card(|c| with(move |u| if let Some(c) = u.card_by(&c) { u.play_card(c, "play") }));
    m.on_card_menu(|c, x, y| with(move |u| if let Some(c) = u.card_by(&c) { u.card_menu(c, x, y) }));
    m.on_play_hit(|i| with(move |u| u.play_hit(i.max(0) as usize)));
    m.on_like(|i| with(move |u| {
        let s = if i < 0 { u.music.now.clone() } else { u.music.songs.get(i as usize).cloned() };
        if let Some(s) = s { u.like_song(&s); }
    }));
    m.on_song_menu(|i, x, y| with(move |u| {
        let (s, at) = if i < 0 { (u.music.now.clone(), At::Now) } else { (u.music.songs.get(i as usize).cloned(), At::Page(i as usize)) };
        if let Some(s) = s { u.song_menu(s, at, x, y); }
    }));
    m.on_onward(|| with(|u| u.music_onward()));
    m.on_list_typed(|| with(|u| u.show_songs()));
    m.on_sort_menu(|x, y| with(move |u| { let i = u.sort_menu(); u.music_menu(Menu::Sort, i, x, y); }));
    m.on_move_song(|from, to| with(move |u| u.move_song(from.max(0) as usize, to.max(0) as usize)));
    m.on_pick_span(|i| with(move |u| u.pick_span(i)));
    m.on_bring(|a, i| { let a = a.to_string(); with(move |u| u.bring(&a, i.max(0) as usize)) });
    m.on_side_pick(|k| { let k = k.to_string(); with(move |u| { u.music.w.global::<Music>().set_side_only(k.as_str().into()); u.fill_side(); }) });
    m.on_side_typed(|| with(|u| u.fill_side()));
    m.on_side_menu(|k, x, y| { let k = k.to_string(); with(move |u| u.side_menu(&k, x, y)) });
    m.on_widths(|| with(|u| u.music_keep()));
    m.on_pick_side(|k| { let k = k.to_string(); with(move |u| u.pick_side(&k)) });
    m.on_pick_song(|i, range| with(move |u| u.pick_song(i.max(0) as usize, range)));
    m.on_picks_do(|k, x, y| { let k = k.to_string(); with(move |u| u.picks_do(&k, x, y)) });
    m.on_haul_song(|i| with(move |u| u.haul_song(i.max(0) as usize)));
    m.on_drop_song(|_| with(|u| u.drop_song()));
    m.on_song_go(|i, k| { let k = k.to_string(); with(move |u| u.song_go(i.max(0) as usize, &k)) });
    m.on_follow_singer(|| with(|u| u.follow_singer()));
    m.on_sort_by(|k| { let k = k.to_string(); with(move |u| u.sort_list(&k)) });
    m.on_queue_like(|i| with(move |u| if let Some(s) = u.music.queue.get(i.max(0) as usize).cloned() { u.like_song(&s) }));
    m.on_add_idea(|i| with(move |u| u.add_idea(i.max(0) as usize)));
    m.on_new_list(|| with(|u| u.music_ask(Question::NewList(vec![]), "New playlist", "", Some(""), "Create", false)));
    m.on_play_queue(|i| with(move |u| u.song(i.max(0) as usize, crate::steady::How::Chosen)));
    m.on_queue_drop(|i| with(move |u| u.queue_drop(i.max(0) as usize)));
    m.on_queue_move(|from, to| with(move |u| u.queue_move(from.max(0) as usize, to.max(0) as usize)));
    m.on_queue_clear(|| with(|u| u.queue_clear()));
    m.on_queue_save(|| with(|u| { let q = u.music.queue.clone(); if !q.is_empty() { u.music_ask(Question::NewList(q), "New playlist", "", Some(""), "Create", false); } }));
    m.on_queue_menu(|i, x, y| with(move |u| if let Some(s) = u.music.queue.get(i.max(0) as usize).cloned() { u.song_menu(s, At::Queue(i.max(0) as usize), x, y) }));
    m.on_seek_lyric(|ms| with(move |u| { let by = u.num("lyricsShift", 0.0) as i64; u.seek_song((i64::from(ms) - by).max(0)); }));
    m.on_toggle_shuffle(|| with(|u| u.toggle_shuffle()));
    m.on_cycle_repeat(|| with(|u| u.cycle_repeat()));
    m.on_open_artist(|| with(|u| if let Some(s) = u.music.now.clone().filter(|s| !s.artist_id.is_empty()) { u.music_go(Page::Artist(s.artist_id)) }));
    m.on_open_album(|| with(|u| if let Some(s) = u.music.now.clone().filter(|s| !s.album_id.is_empty()) { u.music_go(Page::Album(s.album_id)) }));
    m.on_small_window(|on| with(move |u| u.music_small(on)));
    m.on_open_main(|| with(|u| u.come()));
    m.on_window_menu(|x, y| with(move |u| u.window_menu(x, y)));
    m.on_key(|k, shift, ctrl| crate::UI.with(|c| c.try_borrow_mut().ok().and_then(|mut u| u.as_mut().map(|u| u.music_key(&k, shift, ctrl)))).unwrap_or(false));

    let d = w.global::<Deck>();
    d.on_toggle(|| with(|u| u.song_toggle()));
    d.on_next(|| with(|u| u.music_next()));
    d.on_previous(|| with(|u| u.music_prev()));
    d.on_seek(|f| with(move |u| { let len = u.song_place().1; u.seek_song((f64::from(f) * len as f64) as i64); }));
    d.on_volume_to(|v| with(move |u| u.song_volume(f64::from(v))));
    d.on_mute(|| with(|u| u.song_mute()));
    d.on_sleep_menu(|x, y| with(move |u| u.sleep_menu(x, y)));

    crate::tone::wire(&w.global::<Tone>());
    w.global::<Popup>().on_chose(|k| { let k = k.to_string(); with(move |u| u.music_chose(&k)) });
    w.global::<Ask>().on_done(|ok| with(move |u| u.music_asked(ok)));

    w.window().on_close_requested(|| {
        with(|u| u.music_close());
        slint::CloseRequestResponse::KeepWindowShown
    });
    // the mouse's own buttons for back and forward
    w.window().on_winit_window_event(|_, e| {
        use winit::event::{ElementState, MouseButton, WindowEvent};
        if let WindowEvent::MouseInput { state: ElementState::Pressed, button, .. } = e {
            match button {
                MouseButton::Back => { with(|u| u.music_back()); return EventResult::PreventDefault; }
                MouseButton::Forward => { with(|u| u.music_forward()); return EventResult::PreventDefault; }
                _ => {}
            }
        }
        EventResult::Propagate
    });
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn links_to_youtube_music() {
        assert_eq!(web("song", "abc"), "https://music.youtube.com/watch?v=abc");
        assert_eq!(web("playlist", "VLPL1"), "https://music.youtube.com/playlist?list=PL1");
        assert_eq!(web("album", "MPREb_1"), "https://music.youtube.com/browse/MPREb_1");
        assert_eq!(web("artist", "UC1"), "https://music.youtube.com/channel/UC1");
    }

    #[test]
    fn the_keys() {
        assert_eq!(key_of(" ", false, false, 500.0), Some(Key::Toggle));
        assert_eq!(key_of("M", true, true, 500.0), Some(Key::Other));
        assert_eq!(key_of("m", false, false, 500.0), Some(Key::Mute));
        assert_eq!(key_of("\u{f72d}", false, false, 500.0), Some(Key::Scroll(450.0)));
        assert_eq!(key_of("m", false, true, 500.0), None);
        assert_eq!(key_of("q", false, false, 500.0), None);
    }
}
