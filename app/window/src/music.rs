//! TubeHaus Music's pages: Home (YouTube Music's shelves and mixes beside what you played), Explore, search, the library,
//! playlists, albums and artists; and the queue. The window they are in is musicwin.rs, what plays is steady.rs, the
//! drawing ui/music.slint.
//!
//! A page is a list of parts ([Build]); the screen gets it as rows, a long list of songs one row each. Pictures are asked
//! for when a row comes on screen.
use std::collections::{HashMap, HashSet};
use std::rc::Rc;

use serde_json::{json, Value};
use slint::{ComponentHandle, Image, Model, ModelRc, SharedString, VecModel};

use crate::heard::{Heard, Kind};
use crate::models::*;
use crate::pages::shuffle_vec;
use crate::steady::How;
use crate::{bg, dur, engine, tr, trs, Img, Ui};
use crate::{CardItem, LyricLine, Music, MusicRow, MusicWindow, PlaylistLink, SongItem};

/// The pages of the music window.
#[derive(Clone, Debug, PartialEq)]
pub enum Page {
    Home,
    Explore,
    Search,
    Library,
    Liked,
    /// songs saved on this computer
    Saved,
    /// what was played
    Heard,
    /// a playlist of yours
    Mine(String),
    /// a playlist of YouTube Music's
    List { id: String, title: String },
    Album(String),
    Artist(String),
    /// one that makes itself from what was listened to
    Own(Kind),
    /// what was listened to, in numbers
    Stats,
    /// playlists from other apps
    Bring,
    /// over whatever page is under it
    Now,
}

impl Page {
    fn name(&self) -> &'static str {
        match self {
            Page::Home => "home", Page::Explore => "explore", Page::Search => "search", Page::Library => "library",
            Page::Liked | Page::Saved | Page::Heard | Page::Mine(_) | Page::List { .. } | Page::Own(_) => "list", Page::Stats => "stats", Page::Bring => "bring",
            Page::Album(_) => "album", Page::Artist(_) => "artist", Page::Now => "now",
        }
    }
    /// the side's entry lit for it
    fn lit(&self) -> &str {
        match self {
            Page::Home | Page::Explore | Page::Library => self.name(),
            Page::Liked => "liked",
            Page::Mine(id) => id,
            Page::Stats | Page::Bring => self.name(),
            _ => "",
        }
    }
    /// a page made of what is kept here: drawn again when that changes
    fn of_mine(&self) -> bool { matches!(self, Page::Library | Page::Liked | Page::Saved | Page::Mine(_)) }
}

/// How a shelf is drawn.
#[derive(Clone, Copy, PartialEq, Debug)]
pub(crate) enum Look { Rows, Numbered, Quick, Cards, Grid }

#[derive(Clone, Debug)]
pub(crate) struct Shelf { title: String, note: String, look: Look, songs: Vec<Song>, cards: Vec<Card>, more: &'static str, notes: Vec<String> }

#[derive(Clone, Debug)]
enum Part { Plain(&'static str, String), Row(MusicRow), Shelf(Shelf) }

/// A page as it is being put together.
#[derive(Clone, Default, Debug)]
pub(crate) struct Build { parts: Vec<Part> }

impl Build {
    /// one row, as it is
    pub(crate) fn row(mut self, r: MusicRow) -> Self { self.parts.push(Part::Row(r)); self }
    /// numbered songs, each with a word of its own at its end
    pub(crate) fn noted(&mut self, title: &str, songs: Vec<Song>, notes: Vec<String>) {
        if !songs.is_empty() { self.parts.push(Part::Shelf(Shelf { title: title.into(), note: String::new(), look: Look::Numbered, songs, cards: vec![], more: "", notes })); }
    }
    pub(crate) fn plain(mut self, kind: &'static str, title: &str) -> Self { self.parts.push(Part::Plain(kind, title.into())); self }
    pub(crate) fn songs(&mut self, look: Look, title: &str, note: &str, songs: Vec<Song>, more: &'static str) {
        if !songs.is_empty() { self.parts.push(Part::Shelf(Shelf { title: title.into(), note: note.into(), look, songs, cards: vec![], more, notes: vec![] })); }
    }
    pub(crate) fn cards(&mut self, look: Look, title: &str, cards: Vec<Card>, more: &'static str) {
        if !cards.is_empty() { self.parts.push(Part::Shelf(Shelf { title: title.into(), note: String::new(), look, songs: vec![], cards, more, notes: vec![] })); }
    }
    pub(crate) fn has_shelves(&self) -> bool { self.parts.iter().any(|p| matches!(p, Part::Shelf(_))) }
    /// the engine's shelves; many songs go four rows high
    fn shelves(&mut self, v: &Value, may: impl Fn(&Song) -> bool) {
        for s in v["shelves"].as_array().into_iter().flatten().take(16) {
            // (the engine's own titles are words of ours; YouTube's come back as they are)
            let title = trs(text(&s["title"]));
            if s["kind"] == "cards" {
                self.cards(Look::Cards, &title, cards_of(&s["cards"]).into_iter().take(30).collect(), "");
            } else {
                let songs: Vec<Song> = songs_of(&s["songs"]).into_iter().filter(|s| may(s)).take(24).collect();
                self.songs(if songs.len() > 6 { Look::Quick } else { Look::Rows }, &title, text(&s["sub"]), songs, "");
            }
        }
    }
}

/// One kind of thing that is searched for, as far as it came.
#[derive(Default)]
struct Tab { q: String, only: String, songs: Vec<Song>, cards: Vec<Card>, next: Option<String>, busy: bool }

/// Where a song of the page is drawn.
enum Spot { Row(usize), In(Rc<VecModel<SongItem>>, usize) }

pub struct MusicState {
    pub w: MusicWindow,
    /// the pages on the way back, each with where it was scrolled to
    pub stack: Vec<(Page, f32)>,
    forward: Vec<Page>,
    /// bumped by every page shown: an answer for one left behind is dropped
    pub gen: u64,
    /// the page that is drawn (also while Now playing is over it)
    shown: Option<Page>,
    start: f32,
    build: Build,
    rows: Rc<VecModel<MusicRow>>,
    song_at: Vec<Spot>,
    card_at: Vec<(Rc<VecModel<CardItem>>, usize)>,
    /// each part's songs among all of the page: from where, how many
    ranges: Vec<(usize, usize)>,
    pub songs: Vec<Song>,
    pub cards: Vec<Card>,
    /// what the search box suggests
    hits: Vec<Song>,
    hit_cards: Vec<Card>,
    hit_model: Rc<VecModel<SongItem>>,
    hit_card_model: Rc<VecModel<CardItem>>,
    found: Option<(String, Value)>,
    /// the mood picked on Home (its params), and all of them: title, params
    mood: String,
    moods: Vec<(String, String)>,
    /// the mixes on Home: id, its songs
    mixes: Vec<(String, Vec<Song>)>,
    /// the album, artist or playlist on screen: id, name, picture; and what a radio of it is asked with
    pub head: (String, String, String),
    radio_id: String,
    tab: Tab,
    /// the list on screen: which, all its songs in their own order, how it is sorted, and what it says when it is empty
    pub(crate) list_of: Option<Page>,
    pub(crate) whole: Vec<Song>,
    pub(crate) sort: String,
    pub(crate) none: &'static str,
    /// what was listened to; of which time the numbers are
    pub(crate) heard: Heard,
    pub(crate) span: i32,
    /// liked, kept on this computer, on their way there
    liked_ids: HashSet<String>,
    pub(crate) saved_ids: HashSet<String>,
    pub(crate) saving: HashSet<String>,
    /// playlists from other apps: a link is being read, what it says, how far they are
    pub(crate) bring_busy: bool,
    pub(crate) bring_says: String,
    pub(crate) bring_at: Option<(usize, usize, bool)>,
    /// the page's own things as they were last drawn
    sig: String,

    // what plays
    pub now: Option<Song>,
    pub playing_song: bool,
    pub queue: Vec<Song>,
    /// the queue as it was before it was shuffled
    before: Vec<Song>,
    pub at: usize,
    pub shuffle: bool,
    /// 0 off, 1 the whole queue, 2 this song
    pub repeat: i32,
    pub radio: bool,
    /// bumped by every song
    pub turn: u64,
    /// the lyrics: ms (-1 when not timed), line
    pub lyrics: Vec<(i64, String)>,
    pub lyric_at: i32,
    /// they were asked for and not answered yet
    pub lyrics_due: bool,
    queue_model: Rc<VecModel<SongItem>>,
    /// what makes it a window (musicwin.rs)
    pub(crate) win: crate::musicwin::Win,
}

impl MusicState {
    pub fn new(w: MusicWindow) -> Self {
        let (rows, hit_model, hit_card_model, queue_model) = (Rc::new(VecModel::default()), Rc::new(VecModel::default()), Rc::new(VecModel::default()), Rc::new(VecModel::default()));
        let m = w.global::<Music>();
        m.set_rows(ModelRc::from(rows.clone()));
        m.set_hits(ModelRc::from(hit_model.clone()));
        m.set_hit_cards(ModelRc::from(hit_card_model.clone()));
        m.set_queue(ModelRc::from(queue_model.clone()));
        MusicState {
            w, stack: vec![], forward: vec![], gen: 0, shown: None, start: 0.0, build: Build::default(), rows, song_at: vec![], card_at: vec![], ranges: vec![],
            songs: vec![], cards: vec![], hits: vec![], hit_cards: vec![], hit_model, hit_card_model, found: None, mood: String::new(), moods: vec![], mixes: vec![],
            head: Default::default(), radio_id: String::new(), sig: String::new(), tab: Tab::default(),
            list_of: None, whole: vec![], sort: String::new(), none: "Nothing found", heard: Heard::default(), span: 0,
            liked_ids: HashSet::new(), saved_ids: HashSet::new(), saving: HashSet::new(), bring_busy: false, bring_says: String::new(), bring_at: None,
            now: None, playing_song: false, queue: vec![], before: vec![], at: 0, shuffle: false, repeat: 0, radio: false, turn: 0,
            lyrics: vec![], lyric_at: -1, lyrics_due: false, queue_model, win: Default::default(),
        }
    }
}

impl MusicState {
    /// That page is the one drawn.
    pub(crate) fn on_page(&self, p: &Page) -> bool { self.shown.as_ref() == Some(p) }
}

pub(crate) fn model<T: Clone + 'static>(v: Vec<T>) -> ModelRc<T> { ModelRc::new(VecModel::from(v)) }
pub(crate) fn text(v: &Value) -> &str { v.as_str().unwrap_or("") }
pub(crate) fn songs_of(v: &Value) -> Vec<Song> { serde_json::from_value(v.clone()).unwrap_or_default() }
fn cards_of(v: &Value) -> Vec<Card> { serde_json::from_value(v.clone()).unwrap_or_default() }
pub(crate) fn metas_songs(v: &Value) -> Vec<Song> { v.as_array().map(|a| a.iter().map(Song::from_meta).filter(|s| !s.id.is_empty()).collect()).unwrap_or_default() }
pub(crate) fn song_of_video(v: Video) -> Song { Song { id: v.id, title: v.title, artist: v.author, artist_id: v.channel_id, length_sec: v.length_sec, ..Default::default() } }

pub(crate) fn cover(s: &Song) -> String {
    if !s.art.is_empty() { s.art.clone() } else { format!("https://i.ytimg.com/vi/{}/hqdefault.jpg", s.id) }
}

/// "12 songs · 48:10"
fn how_many(songs: &[Song]) -> String {
    let n = trs("{n} songs").replace("{n}", &songs.len().to_string());
    let sec: i64 = songs.iter().map(|s| s.length_sec).sum();
    if sec > 0 { format!("{n} · {}", dur(sec)) } else { n }
}

/// Where the song that plays is once the one at [from] was put at [to].
fn carried(at: usize, from: usize, to: usize) -> usize {
    if at == from { to } else if from < at && to >= at { at - 1 } else if from > at && to <= at { at + 1 } else { at }
}

/// The queue in its order from before the shuffle: without what was taken out since, what was put in since at the end.
fn unshuffled(before: &[Song], now: &[Song]) -> Vec<Song> {
    let mut left: Vec<&Song> = now.iter().collect();
    let mut out: Vec<Song> = vec![];
    for b in before {
        if let Some(i) = left.iter().position(|s| s.id == b.id) { out.push(left.remove(i).clone()); }
    }
    out.extend(left.into_iter().cloned());
    out
}

fn card_item(c: &Card) -> CardItem {
    CardItem { id: c.id.clone().into(), title: c.title.clone().into(), subtitle: c.subtitle.clone().into(), art: Image::default(), kind: c.kind.clone().into(), round: matches!(c.kind.as_str(), "artist" | "words") }
}

fn has(i: &Image) -> bool { i.size().width > 0 }

impl Ui {
    pub(crate) fn liked_song(&self, id: &str) -> bool {
        self.music.liked_ids.contains(id)
    }

    /// Which songs are liked and kept here, for a list of thousands to ask about.
    pub(crate) fn music_ids(&mut self) {
        let ids = |v: &Value| v.as_array().into_iter().flatten().filter_map(|s| s["id"].as_str()).map(str::to_owned).collect();
        self.music.liked_ids = ids(&self.music_data["liked"]);
        self.music.saved_ids = ids(&self.music_data["saved"]);
    }

    fn song_item(&self, s: &Song, number: i32) -> SongItem {
        let line: Vec<&str> = [s.artist.as_str(), s.album.as_str()].into_iter().filter(|x| !x.is_empty()).collect();
        SongItem {
            id: s.id.clone().into(), title: s.title.clone().into(), line: line.join(" · ").into(), cover: Image::default(),
            length: if s.length_sec > 0 { dur(s.length_sec).into() } else { "".into() },
            liked: self.liked_song(&s.id), playing: self.music.playing_song && self.music.now.as_ref().is_some_and(|n| n.id == s.id), number, kept: self.kept_here(&s.id),
        }
    }

    /// An artist you don't want to hear: none of their songs come by themselves.
    pub(crate) fn may_play(&self, s: &Song) -> bool {
        !self.settings["musicBlocked"].as_array().is_some_and(|a| a.iter().any(|b| {
            let (id, name) = (text(&b["id"]), text(&b["name"]));
            !id.is_empty() && id == s.artist_id || !name.is_empty() && name.eq_ignore_ascii_case(&s.artist)
        }))
    }

    // ------------------------------------------------------------------ going places
    pub(crate) fn music_go(&mut self, p: Page) {
        self.music_left();
        if self.music.stack.last().is_some_and(|x| x.0 == Page::Now) { self.music.stack.pop(); }
        if p != Page::Now { self.music.shown = None; }
        if self.music.stack.last().map(|x| &x.0) != Some(&p) { self.music.stack.push((p.clone(), 0.0)); }
        if self.music.stack.len() > 50 { self.music.stack.remove(0); }
        self.music.forward.clear();
        self.music.start = 0.0;
        self.music_show(p);
    }

    /// Where the page was scrolled to, for when it is come back to.
    fn music_left(&mut self) {
        let y = self.music.w.global::<Music>().get_place();
        if let Some(t) = self.music.stack.last_mut() { if t.0 != Page::Now { t.1 = y; } }
    }

    pub(crate) fn music_back(&mut self) {
        if self.music.stack.len() <= 1 { return; }
        self.music_left();
        if let Some((p, _)) = self.music.stack.pop() { if p != Page::Now { self.music.forward.push(p); } }
        let Some((p, y)) = self.music.stack.last().cloned() else { return };
        self.music.start = y;
        self.music_show(p);
    }

    pub(crate) fn music_forward(&mut self) {
        let Some(p) = self.music.forward.pop() else { return };
        self.music_left();
        self.music.stack.push((p.clone(), 0.0));
        self.music.start = 0.0;
        self.music_show(p);
    }

    /// Now playing opens, and closes again.
    pub(crate) fn music_now(&mut self) {
        if matches!(self.music.stack.last(), Some((Page::Now, _))) { self.music_back(); } else if self.music.now.is_some() { self.music_go(Page::Now); }
    }

    /// The page once more, from the start of it.
    pub(crate) fn music_again(&mut self) {
        let Some(p) = self.music.stack.iter().rev().map(|x| x.0.clone()).find(|p| *p != Page::Now) else { return };
        self.music.shown = None;
        self.music.found = None;
        self.music_show(p);
    }

    /// The side: what is lit, the way back and on, your music playlists.
    pub(crate) fn music_side(&mut self) {
        let m = self.music.w.global::<Music>();
        m.set_can_back(self.music.stack.len() > 1);
        m.set_can_forward(!self.music.forward.is_empty());
        let mut lists: Vec<(String, String)> = self.lib["playlists"].as_object().map(|o| o.iter()
            .filter(|(_, p)| p["music"] == true).map(|(k, p)| (k.clone(), text(&p["title"]).to_string())).collect()).unwrap_or_default();
        lists.sort_by_key(|l| l.1.to_lowercase());
        let have = m.get_lists();
        if have.row_count() == lists.len() && lists.iter().enumerate().all(|(i, l)| have.row_data(i).is_some_and(|h| h.id.as_str() == l.0 && h.title.as_str() == l.1)) { return; }
        m.set_lists(model(lists.into_iter().map(|(id, title)| PlaylistLink { id: id.into(), title: title.into() }).collect()));
    }

    fn music_show(&mut self, p: Page) {
        self.music.w.global::<crate::Popup>().set_open(false);
        self.music_side();
        let w = self.music.w.clone_strong(); let m = w.global::<Music>();
        m.set_page(p.name().into());
        if p == Page::Now { return; }
        m.set_lit(p.lit().into());
        // (it was only under Now playing)
        if self.music.shown.as_ref() == Some(&p) { return; }
        self.music.gen += 1;
        self.music.shown = Some(p.clone());
        self.music.sig = self.page_sig(&p);
        self.music.radio_id.clear();
        self.music.head = Default::default();
        for f in [Music::set_title, Music::set_subtitle, Music::set_about, Music::set_kind_line] { f(&m, "".into()); }
        m.set_cover(Image::default());
        m.set_tint(slint::Color::default());
        m.set_mine(false);
        m.set_followed(false);
        m.set_start(0.0);
        m.set_keepable(false);
        m.set_can_pull(false);
        self.list_opens(&p);
        m.set_turn(m.get_turn() + 1);
        match p {
            Page::Home => self.page_home(),
            Page::Explore => self.page_explore(),
            Page::Search => self.page_search(),
            Page::Library => self.page_library(),
            Page::Liked => { let s = metas_songs(&self.music_data["liked"]); self.page_kept("Liked songs", s); }
            Page::Saved => { let s = metas_songs(&self.music_data["saved"]); self.page_kept("Saved songs", s); }
            Page::Heard => { let s = metas_songs(&self.music_data["recent"]); self.page_kept("Listen again", s); }
            Page::Own(k) => self.page_own(k),
            Page::Stats => self.page_stats(),
            Page::Bring => self.page_bring(),
            Page::Mine(id) => self.page_mine(&id),
            Page::List { id, title } => self.page_list(id, title),
            Page::Album(id) => self.page_album(id),
            Page::Artist(id) => self.page_artist(id),
            Page::Now => {}
        }
    }

    /// What a page made of things kept here is made of, in short.
    fn page_sig(&self, p: &Page) -> String {
        if !p.of_mine() { return String::new(); }
        let ids = |v: &Value| v.as_array().map_or_else(String::new, |a| a.iter().filter_map(|s| s["id"].as_str()).collect::<Vec<_>>().join(","));
        match p {
            Page::Liked => ids(&self.music_data["liked"]),
            Page::Saved => ids(&self.music_data["saved"]),
            Page::Mine(id) => format!("{} {}", self.local_title(id), ids(&self.lib["playlists"][id.as_str()]["items"])),
            _ => {
                let lists: Vec<String> = self.lib["playlists"].as_object().into_iter().flatten().filter(|(_, l)| l["music"] == true)
                    .map(|(k, l)| format!("{k} {} {}", l["title"], l["items"].as_array().map_or(0, Vec::len))).collect();
                format!("{}|{}|{}|{}", lists.join(","), ids(&self.music_data["liked"]), ids(&self.music_data["saved"]), ids(&self.music_data["opened"]))
            }
        }
    }

    /// The library changed, here or in the other window.
    pub(crate) fn music_store_changed(&mut self) {
        self.music_side();
        if let Some(p) = self.music.shown.clone() {
            if p.of_mine() && self.page_sig(&p) != self.music.sig {
                let under = self.music.w.global::<Music>().get_page();
                self.music.start = self.music.w.global::<Music>().get_place();
                self.music.shown = None;
                self.music_show(p);
                // (Now playing stays over it)
                self.music.w.global::<Music>().set_page(under);
            }
        }
        self.mark_songs();
    }

    // ------------------------------------------------------------------ a page onto the screen
    /// [done]: nothing more comes, so a page that was come back to goes to where it was.
    pub(crate) fn put(&mut self, b: Build, done: bool) {
        self.music.build = b;
        self.lay_out();
        self.mark_songs();
        if !done { return; }
        let y = std::mem::take(&mut self.music.start);
        if y < 0.0 {
            let m = self.music.w.global::<Music>();
            m.set_start(y);
            m.set_turn(m.get_turn() + 1);
        }
    }

    fn lay_out(&mut self) {
        let columns = self.music.w.global::<Music>().get_columns().clamp(2, 12) as usize;
        let (mut rows, mut songs, mut cards): (Vec<MusicRow>, Vec<Song>, Vec<Card>) = (vec![], vec![], vec![]);
        let (mut song_at, mut card_at, mut ranges) = (vec![], vec![], vec![]);
        // the pictures that are there stay
        let mut have: HashMap<SharedString, Image> = HashMap::new();
        for r in self.music.rows.iter() {
            if has(&r.song.cover) { have.insert(r.song.id.clone(), r.song.cover.clone()); }
            have.extend(r.songs.iter().filter(|s| has(&s.cover)).map(|s| (s.id.clone(), s.cover.clone())));
            have.extend(r.cards.iter().filter(|c| has(&c.art)).map(|c| (c.id.clone(), c.art.clone())));
        }
        let song_of = |x: &Song, n: i32| { let mut s = self.song_item(x, n); if let Some(c) = have.get(&s.id) { s.cover = c.clone(); } s };
        let card_of = |x: &Card| { let mut c = card_item(x); if let Some(a) = have.get(&c.id) { c.art = a.clone(); } c };
        for (n, p) in self.music.build.parts.iter().enumerate() {
            ranges.push((songs.len(), 0));
            let s = match p {
                Part::Plain(kind, title) => {
                    rows.push(MusicRow { kind: (*kind).into(), title: title.as_str().into(), new: self.music.shown == Some(Page::Library), ..Default::default() });
                    continue;
                }
                Part::Row(r) => { rows.push(r.clone()); continue; }
                Part::Shelf(s) => s,
            };
            let from = songs.len();
            ranges[n].1 = s.songs.len();
            if !s.title.is_empty() {
                rows.push(MusicRow { kind: "title".into(), title: s.title.as_str().into(), note: s.note.as_str().into(), shelf: n as i32, at: from as i32,
                    play: s.songs.len() > 1, shuffle: s.songs.len() > 3, more: !s.more.is_empty(), ..Default::default() });
            }
            match s.look {
                Look::Rows | Look::Numbered => for (i, x) in s.songs.iter().enumerate() {
                    song_at.push(Spot::Row(rows.len()));
                    let song = song_of(x, if s.look == Look::Numbered { i as i32 + 1 } else { 0 });
                    let note = s.notes.get(i).map_or_else(SharedString::default, |t| t.as_str().into());
                    rows.push(MusicRow { kind: "song".into(), shelf: n as i32, at: (from + i) as i32, song, note, ..Default::default() });
                },
                Look::Quick => {
                    let m = Rc::new(VecModel::from(s.songs.iter().map(|x| song_of(x, 0)).collect::<Vec<_>>()));
                    song_at.extend((0..s.songs.len()).map(|i| Spot::In(m.clone(), i)));
                    rows.push(MusicRow { kind: "quick".into(), shelf: n as i32, at: from as i32, songs: ModelRc::from(m), ..Default::default() });
                }
                Look::Cards | Look::Grid => {
                    let wide = if s.look == Look::Cards { s.cards.len() } else { columns };
                    for part in s.cards.chunks(wide.max(1)) {
                        let m = Rc::new(VecModel::from(part.iter().map(card_of).collect::<Vec<_>>()));
                        card_at.extend((0..part.len()).map(|i| (m.clone(), i)));
                        rows.push(MusicRow { kind: if s.look == Look::Cards { "cards" } else { "grid" }.into(), shelf: n as i32, at: cards.len() as i32, cards: ModelRc::from(m), ..Default::default() });
                        cards.extend(part.iter().cloned());
                    }
                }
            }
            songs.extend(s.songs.iter().cloned());
        }
        rows.push(MusicRow { kind: "gap".into(), ..Default::default() });
        let m = &mut self.music;
        (m.songs, m.cards, m.song_at, m.card_at, m.ranges) = (songs, cards, song_at, card_at, ranges);
        // What is the same stays what it is: a field that is typed in keeps its cursor, a row its picture.
        let old = &m.rows;
        let same = |o: &MusicRow, n: &MusicRow| o.kind == n.kind && match o.kind.as_str() {
            "song" => o.at == n.at && o.song.id == n.song.id,
            "head" | "tools" | "filters" | "hello" | "moods" | "big" | "bring" | "bringlist" | "bringgo" | "spans" => true,
            _ => false,
        };
        let stay = rows.iter().zip(old.iter()).take_while(|(n, o)| same(o, n)).count();
        if stay == 0 { old.set_vec(rows); return; }
        while old.row_count() > stay { old.remove(old.row_count() - 1); }
        let after = rows.split_off(stay);
        for (i, r) in rows.into_iter().enumerate() { if old.row_data(i).as_ref() != Some(&r) { old.set_row_data(i, r); } }
        old.extend(after);
    }

    /// Another number of cards fits beside each other.
    pub(crate) fn recut(&mut self) {
        if self.music.build.parts.iter().any(|p| matches!(p, Part::Shelf(s) if s.look == Look::Grid)) { self.lay_out(); }
    }

    fn change_song(&self, i: usize, f: impl FnOnce(&mut SongItem) -> bool) {
        match self.music.song_at.get(i) {
            Some(Spot::Row(r)) => if let Some(mut x) = self.music.rows.row_data(*r) { if f(&mut x.song) { self.music.rows.set_row_data(*r, x); } },
            Some(Spot::In(m, k)) => if let Some(mut x) = m.row_data(*k) { if f(&mut x) { m.set_row_data(*k, x); } },
            None => {}
        }
    }

    /// Which songs play and are liked, on the page and in the queue.
    pub(crate) fn mark_songs(&mut self) {
        let now = self.music.now.as_ref().filter(|_| self.music.playing_song).map_or("", |s| s.id.as_str());
        for (i, s) in self.music.songs.iter().enumerate() {
            let (liked, playing) = (self.liked_song(&s.id), s.id == now);
            let kept = self.kept_here(&s.id);
            self.change_song(i, |x| { let other = x.liked != liked || x.playing != playing || x.kept != kept; (x.liked, x.playing, x.kept) = (liked, playing, kept); other });
        }
        let here = self.head_songs();
        self.music.w.global::<Music>().set_head_kept(here.iter().map(|s| self.kept_here(&s.id)).min().unwrap_or(0));
        let q = &self.music.queue_model;
        for (i, s) in self.music.queue.iter().enumerate() {
            let (liked, playing) = (self.liked_song(&s.id), i == self.music.at && self.music.playing_song);
            if let Some(mut x) = q.row_data(i) { if x.liked != liked || x.playing != playing { (x.liked, x.playing) = (liked, playing); q.set_row_data(i, x); } }
        }
        let m = self.music.w.global::<Music>();
        let mut n = m.get_now();
        let liked = self.liked_song(&n.id);
        if n.liked != liked { n.liked = liked; m.set_now(n); }
    }

    /// Rows came on screen: their pictures.
    pub(crate) fn music_seen(&mut self, kind: &str, from: usize, n: usize) {
        for i in from..from + n.min(60) {
            match kind {
                "song" => {
                    let Some(s) = self.music.songs.get(i) else { return };
                    let mut there = false;
                    self.change_song(i, |x| { there = has(&x.cover); false });
                    if !there { self.image(&cover(s), Img::Song(i, s.id.clone())); }
                }
                "card" => {
                    let (Some(c), Some((m, k))) = (self.music.cards.get(i), self.music.card_at.get(i)) else { return };
                    if !m.row_data(*k).is_some_and(|x| has(&x.art)) { self.image(&c.art, Img::Card(i, c.id.clone())); }
                }
                _ => {
                    let Some(s) = self.music.queue.get(i) else { return };
                    if !self.music.queue_model.row_data(i).is_some_and(|x| has(&x.cover)) { self.image(&cover(s), Img::QueueSong(i, s.id.clone())); }
                }
            }
        }
    }

    /// A picture that was asked for came.
    pub(crate) fn put_music_picture(&mut self, to: &Img, img: Image) {
        let m = &self.music;
        match to {
            Img::Song(i, id) => self.change_song(*i, |x| { let same = x.id.as_str() == id; if same { x.cover = img; } same }),
            Img::Card(i, id) => if let Some((m, k)) = m.card_at.get(*i) {
                if let Some(mut x) = m.row_data(*k) { if x.id.as_str() == id { x.art = img; m.set_row_data(*k, x); } }
            },
            Img::QueueSong(i, id) => {
                // (the queue may have been moved about meanwhile)
                let q = &m.queue_model;
                let at = if q.row_data(*i).is_some_and(|x| x.id.as_str() == id) { Some(*i) } else { (0..q.row_count()).find(|&k| q.row_data(k).is_some_and(|x| x.id.as_str() == id)) };
                if let Some(k) = at { if let Some(mut x) = q.row_data(k) { x.cover = img; q.set_row_data(k, x); } }
            }
            Img::Hit(i, id) => if let Some(mut x) = m.hit_model.row_data(*i) { if x.id.as_str() == id { x.cover = img; m.hit_model.set_row_data(*i, x); } },
            Img::HitCard(i, id) => if let Some(mut x) = m.hit_card_model.row_data(*i) { if x.id.as_str() == id { x.art = img; m.hit_card_model.set_row_data(*i, x); } },
            Img::MusicCover => { let w = m.w.global::<Music>(); w.set_tint(crate::musicwin::tint(&img)); w.set_cover(img); }
            Img::NowCover(id) => {
                let w = m.w.global::<Music>();
                let mut n = w.get_now();
                if n.id.as_str() == id { w.set_now_tint(crate::musicwin::tint(&img)); n.cover = img; w.set_now(n); }
            }
            _ => {}
        }
    }

    // ------------------------------------------------------------------ the pages
    fn recent(&self, n: usize) -> Vec<Song> { metas_songs(&self.music_data["recent"]).into_iter().filter(|s| self.may_play(s)).take(n).collect() }

    fn home_top(&self) -> Build {
        let b = Build::default().plain("hello", "");
        if self.music.moods.is_empty() { b } else { b.plain("moods", "") }
    }

    fn page_home(&mut self) {
        let w = self.music.w.clone_strong(); let m = w.global::<Music>();
        m.set_greeting(tr(match crate::prefs::hour() { 0..=4 => "Late-night music", 5..=11 => "Good morning", 12..=17 => "Afternoon music", _ => "Music for tonight" }));
        m.set_mood_at(self.music.moods.iter().position(|x| x.1 == self.music.mood).map_or(-1, |i| i as i32));
        let mood = self.music.mood.clone();
        let mut b = self.home_top();
        if mood.is_empty() { b.songs(Look::Quick, &trs("Listen again"), "", self.recent(20), "heard"); }
        self.put(b.plain("busy", ""), false);
        let gen = self.music.gen;
        bg(move || {
            let front = engine::call_raw("musicFront", json!({ "mood": mood }));
            let mixes = if mood.is_empty() && front.is_ok() { engine::call_raw("musicMixes", json!({})).ok() } else { None };
            (front, mixes, mood)
        }, move |u, (front, mixes, mood)| {
            if u.music.gen != gen { return; }
            let front = match front {
                Ok(v) => v,
                Err(e) if mood.is_empty() => return u.home_without(&e.text),
                Err(e) => { let b = u.home_top().plain("wrong", &e.text); return u.put(b, true); }
            };
            if mood.is_empty() {
                u.music.moods = front["moods"].as_array().into_iter().flatten()
                    .map(|x| (text(&x["title"]).to_string(), text(&x["params"]).to_string()))
                    .filter(|x| !x.0.is_empty() && !x.1.is_empty()).collect();
                u.music.w.global::<Music>().set_moods(model(u.music.moods.iter().map(|x| tr(&x.0)).collect()));
            }
            let mut b = u.home_top();
            if mood.is_empty() { b.songs(Look::Quick, &trs("Listen again"), "", u.recent(20), "heard"); }
            u.music.mixes.clear();
            let mut cards = vec![];
            for x in mixes.iter().flat_map(|m| m["mixes"].as_array()).flatten() {
                let id = text(&x["id"]).to_string();
                let songs: Vec<Song> = songs_of(&x["songs"]).into_iter().filter(|s| u.may_play(s)).collect();
                if id.is_empty() || songs.is_empty() { continue; }
                let art = match text(&x["art"]) { "" => cover(&songs[0]), a => a.to_string() };
                cards.push(Card { id: id.clone(), title: trs(text(&x["title"])), subtitle: text(&x["sub"]).into(), art, kind: "mix".into() });
                u.music.mixes.push((id, songs));
            }
            b.cards(Look::Cards, &trs("Mixes"), cards, "");
            // (the engine puts what was played first of all: that shelf is there already)
            let mut rest = front;
            if let Some(a) = rest["shelves"].as_array_mut() { a.retain(|s| s["title"] != "Listen again"); }
            b.shelves(&rest, |s| u.may_play(s));
            if mood.is_empty() {
                let liked = metas_songs(&u.music_data["liked"]);
                let n = liked.len().to_string();
                let often = u.own_songs_of(Kind::Repeat);
                if often.len() > 4 { b.songs(Look::Quick, &trs("On repeat"), "", often.into_iter().take(20).collect(), "repeat"); }
                b.songs(Look::Quick, &trs("Liked songs"), &n, liked.into_iter().take(20).collect(), "liked");
                b.cards(Look::Cards, &trs("Albums and artists you opened"), cards_of(&u.music_data["opened"]), "");
            }
            if !b.has_shelves() { b = b.plain("text", &trs("Search for a song, an artist or an album")); }
            u.put(b, true);
        });
    }

    /// Home when the shelves don't come: what you played, and a radio from the last song.
    fn home_without(&mut self, why: &str) {
        let heard = self.recent(20);
        let Some(seed) = heard.first().cloned() else {
            let mut b = self.home_top();
            b.songs(Look::Quick, &trs("Saved songs"), "", metas_songs(&self.music_data["saved"]), "saved");
            return self.put(b.plain("wrong", why), true);
        };
        let (gen, id, why) = (self.music.gen, seed.id.clone(), why.to_string());
        bg(move || engine::call::<Vec<Song>>("musicRadio", json!({ "id": id })).unwrap_or_default(), move |u, r| {
            if u.music.gen != gen { return; }
            let picks: Vec<Song> = r.into_iter().filter(|s| s.id != seed.id && u.may_play(s)).take(20).collect();
            let alone = picks.is_empty();
            let mut b = u.home_top();
            b.songs(Look::Quick, &trs("Quick picks"), &trs("Based on ‘{0}’").replace("{0}", &seed.title), picks, "");
            b.songs(Look::Quick, &trs("Listen again"), "", heard, "heard");
            // (these play without a connection)
            b.songs(Look::Quick, &trs("Saved songs"), "", metas_songs(&u.music_data["saved"]).into_iter().take(20).collect(), "saved");
            b.cards(Look::Cards, &trs("Albums and artists you opened"), cards_of(&u.music_data["opened"]), "");
            if alone { b = b.plain("wrong", &why); }
            u.put(b, true);
        });
    }

    pub(crate) fn pick_mood(&mut self, i: usize) {
        let Some(p) = self.music.moods.get(i).map(|x| x.1.clone()) else { return };
        self.music.mood = if self.music.mood == p { String::new() } else { p };
        self.music_go(Page::Home);
    }

    fn page_explore(&mut self) {
        let top = || Build::default().plain("big", &trs("Explore"));
        self.put(top().plain("busy", ""), false);
        let gen = self.music.gen;
        bg(|| engine::call_raw("musicExplore", json!({})), move |u, r| {
            if u.music.gen != gen { return; }
            match r {
                Ok(v) => {
                    let mut b = top();
                    b.shelves(&v, |s| u.may_play(s));
                    if !b.has_shelves() { b = b.plain("text", &trs("Nothing found")); }
                    u.put(b, true);
                }
                // a server from before this page
                Err(e) if e.kind == "UNAVAILABLE" => {
                    u.music.w.global::<Music>().set_no_explore(true);
                    u.music.stack.retain(|x| x.0 != Page::Explore);
                    u.music_go(Page::Home);
                }
                Err(e) => u.put(top().plain("wrong", &e.text), true),
            }
        });
    }

    fn page_search(&mut self) {
        let q = self.music.w.global::<Music>().get_query().trim().to_string();
        if q.is_empty() {
            let mut b = Build::default().plain("big", &trs("Recent searches"));
            for s in self.searches() { b = b.plain("words", &s); }
            return self.put(b, true);
        }
        if let Some((of, v)) = self.music.found.clone() { if of == q { return self.put_found(&v); } }
        self.put(Build::default().plain("filters", "").plain("busy", ""), false);
        let (gen, asked) = (self.music.gen, q.clone());
        bg(move || engine::call_raw("musicSearch", json!({ "q": asked })), move |u, r| {
            if u.music.gen != gen { return; }
            match r {
                Ok(v) => { u.music.found = Some((q, v.clone())); u.put_found(&v); }
                Err(e) => u.put(Build::default().plain("filters", "").plain("wrong", &e.text), true),
            }
        });
    }

    fn put_found(&mut self, v: &Value) {
        let only = self.music.w.global::<Music>().get_filter().to_string();
        let (songs, albums, artists) = (songs_of(&v["songs"]), cards_of(&v["albums"]), cards_of(&v["artists"]));
        let mut b = Build::default().plain("filters", "");
        match only.as_str() {
            f @ ("songs" | "videos" | "albums" | "artists" | "playlists") => {
                let q = self.music.w.global::<Music>().get_query().trim().to_string();
                if self.music.tab.q != q || self.music.tab.only != f {
                    // (the songs' first page is here already, and the better one)
                    let (songs, cards) = match f { "songs" => (songs, vec![]), "albums" => (vec![], albums), "artists" => (vec![], artists), _ => (vec![], vec![]) };
                    self.music.tab = Tab { q, only: f.into(), songs, cards, next: Some(if f == "songs" { "1" } else { "" }.into()), busy: false };
                }
                return self.put_tab();
            }
            _ => {
                let q = self.music.w.global::<Music>().get_query().trim().to_string();
                b.songs(Look::Rows, &trs("In your library"), "", self.mine_like(&q), "");
                let words = q.to_lowercase();
                b.cards(Look::Cards, "", self.my_lists().into_iter().filter(|c| c.title.to_lowercase().contains(&words)).collect(), "");
                // someone searched for by name comes before songs that only mention them
                let (first, artists) = if artists.first().is_some_and(|a| a.title.to_lowercase() == words) { (artists, vec![]) } else { (vec![], artists) };
                b.cards(Look::Cards, &trs("Artists"), first, "artists");
                let more = songs.len() > 6;
                b.songs(Look::Rows, &trs("Songs"), "", songs.into_iter().take(6).collect(), if more { "songs" } else { "" });
                b.cards(Look::Cards, &trs("Artists"), artists, "artists");
                b.cards(Look::Cards, &trs("Albums"), albums, "albums");
            }
        }
        if !b.has_shelves() { b = b.plain("text", &trs("Nothing found")); }
        self.put(b, true);
    }

    fn put_tab(&mut self) {
        let t = &self.music.tab;
        let mut b = Build::default().plain("filters", "");
        b.songs(Look::Rows, "", "", t.songs.clone(), "");
        b.cards(Look::Grid, "", t.cards.clone(), "");
        // (once this row is in sight, the next page is asked for)
        if t.next.is_some() { b = b.plain("onward", ""); } else if !b.has_shelves() { b = b.plain("text", &trs("Nothing found")); }
        self.put(b, true);
    }

    /// The end of what was found came in sight: the next page of it.
    pub(crate) fn music_onward(&mut self) {
        if self.music.tab.busy || self.music.shown != Some(Page::Search) { return; }
        let Some(next) = self.music.tab.next.clone() else { return };
        self.music.tab.busy = true;
        let (q, only) = (self.music.tab.q.clone(), self.music.tab.only.clone());
        bg(move || (engine::call_raw("musicFind", json!({ "q": q, "only": only, "next": next })), q, only), |u, (r, q, only)| {
            let on = u.music.shown == Some(Page::Search) && u.music.w.global::<Music>().get_filter().as_str() == only;
            let t = &mut u.music.tab;
            if t.q != q || t.only != only { return; }
            t.busy = false;
            let why = match r {
                Ok(v) => {
                    let had: HashSet<String> = t.songs.iter().map(|s| s.id.clone()).chain(t.cards.iter().map(|c| c.id.clone())).collect();
                    t.songs.extend(songs_of(&v["songs"]).into_iter().filter(|s| !had.contains(&s.id)));
                    t.cards.extend(cards_of(&v["cards"]).into_iter().filter(|c| !had.contains(&c.id)));
                    // (nobody looks through more than this)
                    t.next = Some(text(&v["next"]).to_string()).filter(|n| !n.is_empty() && t.songs.len() + t.cards.len() < 600);
                    String::new()
                }
                // what is there stays there
                Err(e) => { t.next = None; if t.songs.is_empty() && t.cards.is_empty() { e.text } else { String::new() } }
            };
            if !on { return; }
            if why.is_empty() { u.put_tab(); } else { u.music.tab = Tab::default(); u.put(Build::default().plain("filters", "").plain("wrong", &why), true); }
        });
    }

    pub(crate) fn pick_filter(&mut self, f: &str) {
        self.music.w.global::<Music>().set_filter(f.into());
        self.music.shown = None;
        self.music.start = 0.0;
        self.music_show(Page::Search);
    }

    fn searches(&self) -> Vec<String> { self.music_data["searches"].as_array().into_iter().flatten().filter_map(|q| q.as_str()).take(12).map(String::from).collect() }

    pub(crate) fn music_search(&mut self, q: &str) {
        let q = q.trim().to_string();
        if q.is_empty() { return; }
        if self.follow_link(&q) { self.music.w.global::<Music>().set_query("".into()); return; }
        let w = self.music.w.clone_strong(); let m = w.global::<Music>();
        m.set_query(q.clone().into());
        m.set_filter("".into());
        let _ = engine::call_raw("rememberMusicSearch", json!({ "q": q }));
        self.music_go(Page::Search);
    }

    pub(crate) fn forget_search(&mut self, q: &str) {
        let _ = engine::call_raw("forgetMusicSearch", json!({ "q": q }));
        self.refresh_store(true);
        self.fill_searches();
        if self.music.shown == Some(Page::Search) && self.music.w.global::<Music>().get_query().is_empty() { self.music_again(); }
    }

    pub(crate) fn fill_searches(&mut self) { self.music.w.global::<Music>().set_recent(model(self.searches().into_iter().map(SharedString::from).collect())); }

    /// What the search box suggests for what is being typed.
    pub(crate) fn music_typed(&mut self, q: String) {
        let w = self.music.w.clone_strong(); let m = w.global::<Music>();
        if q.trim().is_empty() || crate::carry::link(&q).is_some() {
            m.set_words(model(vec![]));
            self.fill_hits(vec![], vec![]);
            self.fill_searches();
            return;
        }
        let asked = q.clone();
        bg(move || {
            // (still typing: only the last of it is asked about)
            std::thread::sleep(std::time::Duration::from_millis(120));
            engine::call_raw("musicSuggest", json!({ "q": q })).unwrap_or_else(|_| json!({ "words": engine::call::<Vec<String>>("suggestions", json!({ "q": q })).unwrap_or_default() }))
        }, move |u, v| {
            if u.music.w.global::<Music>().get_query().as_str() != asked { return; }
            u.music.w.global::<Music>().set_words(model(v["words"].as_array().into_iter().flatten().filter_map(|w| w.as_str()).take(7).map(SharedString::from).collect()));
            u.fill_hits(songs_of(&v["songs"]).into_iter().take(4).collect(), cards_of(&v["cards"]).into_iter().take(3).collect());
        });
    }

    fn fill_hits(&mut self, songs: Vec<Song>, cards: Vec<Card>) {
        self.music.hit_model.set_vec(songs.iter().map(|s| self.song_item(s, 0)).collect::<Vec<_>>());
        self.music.hit_card_model.set_vec(cards.iter().map(card_item).collect::<Vec<_>>());
        for (i, s) in songs.iter().enumerate() { self.image(&cover(s), Img::Hit(i, s.id.clone())); }
        for (i, c) in cards.iter().enumerate() { self.image(&c.art, Img::HitCard(i, c.id.clone())); }
        (self.music.hits, self.music.hit_cards) = (songs, cards);
    }

    pub(crate) fn play_hit(&mut self, i: usize) { if let Some(s) = self.music.hits.get(i).cloned() { self.play_songs(vec![s], 0, false, true); } }

    fn my_lists(&self) -> Vec<Card> {
        let mut all: Vec<(i64, Card)> = self.lib["playlists"].as_object().into_iter().flatten().filter(|(_, p)| p["music"] == true).map(|(k, p)| (p["updated"].as_i64().unwrap_or(0), Card {
            id: k.clone(), title: text(&p["title"]).into(),
            subtitle: trs("{n} songs").replace("{n}", &p["items"].as_array().map_or(0, Vec::len).to_string()),
            art: p["items"][0]["art"].as_str().filter(|a| !a.is_empty()).map(str::to_owned)
                .or_else(|| p["items"][0]["id"].as_str().map(|id| format!("https://i.ytimg.com/vi/{id}/hqdefault.jpg"))).unwrap_or_default(),
            kind: "local".into(),
        })).collect();
        all.sort_by_key(|x| std::cmp::Reverse(x.0));
        all.into_iter().map(|x| x.1).collect()
    }

    fn page_library(&mut self) {
        let mut b = Build::default().plain("big", &trs("Library")).plain("doors", "");
        b.cards(Look::Grid, &trs("Playlists"), self.my_lists(), "");
        b.cards(Look::Cards, &trs("From what you listen to"), self.own_cards(), "");
        for (name, key, more) in [("Liked songs", "liked", "liked"), ("Saved songs", "saved", "saved"), ("Listen again", "recent", "heard")] {
            let s = metas_songs(&self.music_data[key]);
            let n = if key == "recent" { String::new() } else { s.len().to_string() };
            b.songs(Look::Quick, &trs(name), &n, s.into_iter().take(20).collect(), more);
        }
        b.cards(Look::Cards, &trs("Albums and artists you opened"), cards_of(&self.music_data["opened"]), "");
        if !b.has_shelves() { b = b.plain("text", &trs("Songs you like and play show up here")); }
        self.put(b, true);
    }

    /// Liked, saved or played songs, all of them.
    pub(crate) fn page_kept(&mut self, name: &str, songs: Vec<Song>) {
        let m = self.music.w.global::<Music>();
        m.set_title(tr(name));
        m.set_subtitle(how_many(&songs).into());
        m.set_mine(true);
        self.music.head = (String::new(), trs(name), String::new());
        self.put_songs(songs, "Songs you like and play show up here");
    }

    fn put_songs(&mut self, songs: Vec<Song>, none: &'static str) {
        if let Some(s) = songs.first() { self.image(&cover(s), Img::MusicCover); }
        (self.music.whole, self.music.none) = (songs, none);
        self.show_songs();
    }

    fn page_mine(&mut self, id: &str) {
        let songs = self.local_songs(id);
        let title = self.local_title(id);
        let m = self.music.w.global::<Music>();
        m.set_kind_line(tr("Playlist"));
        m.set_title(title.as_str().into());
        m.set_subtitle(how_many(&songs).into());
        m.set_mine(true);
        self.music.head = (id.into(), title, String::new());
        self.put_songs(songs, "Nothing in this playlist yet. Songs are put in from the menu beside them");
    }

    fn page_list(&mut self, id: String, title: String) {
        let w = self.music.w.clone_strong(); let m = w.global::<Music>();
        m.set_kind_line(tr("Playlist"));
        m.set_title(title.as_str().into());
        self.music.head = (id.clone(), title, String::new());
        self.put(Build::default().plain("head", "").plain("busy", ""), false);
        let gen = self.music.gen;
        bg(move || {
            engine::call_raw("musicList", json!({ "id": id })).or_else(|e| {
                // (without that address: as an ordinary playlist)
                if e.kind != "UNAVAILABLE" { return Err(e); }
                let v = engine::call_raw("playlist", json!({ "id": id }))?;
                let songs: Vec<Song> = serde_json::from_value::<Vec<Video>>(v["items"]["items"].clone()).unwrap_or_default().into_iter().map(song_of_video).collect();
                Ok(json!({ "title": v["title"], "songs": songs }))
            })
        }, move |u, r| {
            if u.music.gen != gen { return; }
            match r {
                Ok(v) => {
                    let w = u.music.w.clone_strong(); let m = w.global::<Music>();
                    let songs = songs_of(&v["songs"]);
                    if m.get_title().is_empty() { m.set_title(text(&v["title"]).into()); u.music.head.1 = text(&v["title"]).into(); }
                    m.set_subtitle(how_many(&songs).into());
                    if let Some(s) = songs.first() { u.music.radio_id = s.id.clone(); }
                    let art = match text(&v["art"]) { "" => songs.first().map(cover).unwrap_or_default(), a => a.to_string() };
                    u.image(&art, Img::MusicCover);
                    u.music.head.2 = art;
                    m.set_keepable(!songs.is_empty());
                    (u.music.whole, u.music.none) = (songs, "Nothing found");
                    u.show_songs();
                }
                Err(e) => u.put(Build::default().plain("head", "").plain("wrong", &e.text), true),
            }
        });
    }

    fn page_album(&mut self, id: String) {
        self.music.w.global::<Music>().set_kind_line(tr("Album"));
        self.put(Build::default().plain("busy", ""), false);
        let gen = self.music.gen;
        bg(move || (engine::call_raw("album", json!({ "id": id })), id), move |u, (r, id)| {
            if u.music.gen != gen { return; }
            match r {
                Ok(a) => {
                    let w = u.music.w.clone_strong(); let m = w.global::<Music>();
                    let songs = album_songs(&a, &id);
                    m.set_title(text(&a["title"]).into());
                    m.set_subtitle([text(&a["subtitle"]), text(&a["info"])].into_iter().filter(|x| !x.is_empty()).collect::<Vec<_>>().join(" · ").into());
                    u.image(text(&a["art"]), Img::MusicCover);
                    u.music.head = (id, text(&a["title"]).into(), text(&a["art"]).into());
                    u.music.radio_id = songs.first().map(|s| s.id.clone()).unwrap_or_default();
                    let mut b = Build::default().plain("head", "");
                    b.songs(Look::Numbered, "", "", songs, "");
                    if !b.has_shelves() { b = b.plain("text", &trs("Nothing found")); }
                    u.put(b, true);
                }
                Err(e) => u.put(Build::default().plain("wrong", &e.text), true),
            }
        });
    }

    fn page_artist(&mut self, id: String) {
        self.put(Build::default().plain("busy", ""), false);
        let gen = self.music.gen;
        bg(move || (engine::call_raw("artist", json!({ "id": id })), id), move |u, (r, id)| {
            if u.music.gen != gen { return; }
            match r {
                Ok(a) => {
                    let w = u.music.w.clone_strong(); let m = w.global::<Music>();
                    m.set_title(text(&a["name"]).into());
                    m.set_subtitle(text(&a["audience"]).into());
                    m.set_about(text(&a["about"]).into());
                    m.set_followed(u.lib["subs"][id.as_str()].is_object());
                    u.image(text(&a["art"]), Img::MusicCover);
                    u.music.head = (id, text(&a["name"]).into(), text(&a["art"]).into());
                    u.music.radio_id = a["radioId"].as_str().or(a["shuffleId"].as_str()).unwrap_or("").to_string();
                    let mut b = Build::default().plain("head", "");
                    b.songs(Look::Rows, &trs("Songs"), "", songs_of(&a["songs"]), "");
                    for s in a["shelves"].as_array().into_iter().flatten() { b.cards(Look::Cards, text(&s["title"]), cards_of(&s["cards"]), ""); }
                    if !b.has_shelves() { b = b.plain("text", &trs("Nothing found")); }
                    u.put(b, true);
                }
                Err(e) => u.put(Build::default().plain("wrong", &e.text), true),
            }
        });
    }

    // ------------------------------------------------------------------ what is pressed on a page
    /// A song of the page was pressed: it, and the rest of its shelf after it.
    pub(crate) fn play_here(&mut self, i: usize) {
        let Some(&(from, n)) = self.music.ranges.iter().find(|r| i >= r.0 && i < r.0 + r.1) else { return };
        let songs = self.music.songs[from..from + n].to_vec();
        // (one found by searching is followed by a radio from it, not by the others that were found)
        if self.music.shown == Some(Page::Search) { self.play_songs(vec![songs[i - from].clone()], 0, false, true); return; }
        self.play_songs(songs, i - from, false, false);
    }

    pub(crate) fn play_shelf(&mut self, n: usize, shuffled: bool) {
        let Some(Part::Shelf(s)) = self.music.build.parts.get(n) else { return };
        let songs = match s.more {
            // (the shelf has only the first of them)
            "liked" => metas_songs(&self.music_data["liked"]),
            "saved" => metas_songs(&self.music_data["saved"]),
            "repeat" => self.own_songs_of(Kind::Repeat),
            _ => s.songs.clone(),
        };
        self.play_all(songs, shuffled);
    }

    /// From the first, or from any one of them.
    pub(crate) fn play_all(&mut self, songs: Vec<Song>, shuffled: bool) {
        if songs.is_empty() { return; }
        let at = if shuffled { crate::pages::some_number(songs.len()) } else { 0 };
        self.play_songs(songs, at, shuffled, false);
    }

    pub(crate) fn more_of(&mut self, n: usize) {
        let Some(Part::Shelf(s)) = self.music.build.parts.get(n) else { return };
        match s.more {
            "liked" => self.music_go(Page::Liked),
            "saved" => self.music_go(Page::Saved),
            "heard" => self.music_go(Page::Heard),
            "repeat" => self.music_go(Page::Own(Kind::Repeat)),
            f @ ("songs" | "albums" | "artists") => self.pick_filter(f),
            _ => {}
        }
    }

    /// All the songs of the album, playlist or artist on screen.
    pub(crate) fn head_songs(&self) -> Vec<Song> {
        self.music.ranges.iter().find(|r| r.1 > 0).map(|r| self.music.songs[r.0..r.0 + r.1].to_vec()).unwrap_or_default()
    }

    pub(crate) fn head_action(&mut self, a: &str) {
        match a {
            "play" => { let s = self.head_songs(); self.play_all(s, false); }
            "shuffle" => { let s = self.head_songs(); self.play_all(s, true); }
            "radio" => { let id = self.music.radio_id.clone(); self.play_radio(&id, None); }
            "offline" => self.head_offline(),
            "keep" => { let (title, songs) = (self.music.head.1.clone(), self.music.whole.clone()); self.keep_list(title, songs); }
            "follow" => {
                let (id, name, art) = self.music.head.clone();
                if id.is_empty() { return; }
                let on = !self.lib["subs"][id.as_str()].is_object();
                match engine::call_raw("subscribe", json!({ "id": id, "name": name, "thumb": art, "on": on })) {
                    Ok(_) => { self.refresh_store(true); self.music.w.global::<Music>().set_followed(on); }
                    Err(e) => self.say(&trs(&e.text)),
                }
            }
            _ => {}
        }
    }

    /// Songs like this one, after it.
    pub(crate) fn play_radio(&mut self, id: &str, first: Option<Song>) {
        if id.is_empty() { return; }
        // (the song itself doesn't wait for the others)
        if let Some(s) = first { self.play_songs(vec![s], 0, false, true); return; }
        let (id, turn) = (id.to_string(), self.music.turn);
        bg(move || engine::call::<Vec<Song>>("musicRadio", json!({ "id": id })), move |u, r| {
            if u.music.turn != turn { return; }
            match r {
                Ok(s) => { let s: Vec<Song> = s.into_iter().filter(|s| u.may_play(s)).collect(); if s.is_empty() { u.say(&trs("Nothing found")); } else { u.play_songs(s, 0, false, true); } }
                Err(e) => u.say(&trs(&e.text)),
            }
        });
    }

    pub(crate) fn card_by(&self, c: &CardItem) -> Option<Card> {
        self.music.cards.iter().chain(&self.music.hit_cards).find(|x| x.id.as_str() == c.id.as_str() && x.kind.as_str() == c.kind.as_str()).cloned()
    }

    pub(crate) fn open_card(&mut self, card: Card) {
        if !matches!(card.kind.as_str(), "local" | "mix" | "own" | "words") { let _ = engine::call_raw("rememberCard", json!({ "card": card })); }
        match card.kind.as_str() {
            "mix" => self.play_card(card, "play"),
            "artist" => self.music_go(Page::Artist(card.id)),
            "own" => if let Some(k) = Kind::of(&card.id) { self.music_go(Page::Own(k)); },
            "words" => self.music_search(&card.id),
            "local" => self.music_go(Page::Mine(card.id)),
            "playlist" => self.music_go(Page::List { id: card.id, title: card.title }),
            _ => self.music_go(Page::Album(card.id)),
        }
    }

    /// An album's, a playlist's, an artist's or a mix's songs: played, shuffled, or put into the queue, without opening it.
    /// Or kept: on this computer ("save"), among your playlists ("keep").
    pub(crate) fn play_card(&mut self, c: Card, how: &'static str) {
        let title = c.title.clone();
        let put = move |u: &mut Ui, songs: Vec<Song>| {
            if songs.is_empty() { u.say(&trs("Nothing found")); return; }
            match how {
                "next" => u.queue_in(songs, true),
                "queue" => u.queue_in(songs, false),
                "save" => u.save_songs(songs, true),
                "keep" => u.keep_list(title, songs),
                _ => u.play_all(songs, how == "shuffle"),
            }
        };
        match c.kind.as_str() {
            "mix" => {
                let songs = self.music.mixes.iter().find(|x| x.0 == c.id).map(|x| x.1.clone()).unwrap_or_default();
                if how == "play" { if !songs.is_empty() { self.play_songs(songs, 0, false, true); } } else { put(self, songs); }
            }
            "local" => { let s = self.local_songs(&c.id); put(self, s); }
            "own" => { let s = Kind::of(&c.id).map(|k| self.own_songs_of(k)).unwrap_or_default(); put(self, s); }
            "words" => self.music_search(&c.id),
            kind => {
                let (kind, turn) = (kind.to_string(), self.music.turn);
                bg(move || match kind.as_str() {
                    "artist" => engine::call_raw("artist", json!({ "id": c.id })).map(|a| songs_of(&a["songs"])),
                    "playlist" => engine::call_raw("musicList", json!({ "id": c.id })).map(|a| songs_of(&a["songs"])),
                    _ => engine::call_raw("album", json!({ "id": c.id })).map(|a| album_songs(&a, &c.id)),
                }, move |u, r| {
                    // (something else was begun meanwhile)
                    if u.music.turn != turn && matches!(how, "play" | "shuffle") { return; }
                    match r { Ok(s) => put(u, s), Err(e) => u.say(&trs(&e.text)) }
                });
            }
        }
    }

    // ------------------------------------------------------------------ the queue
    /// Plays [list] from [at] on. [radio]: others like them come after the last.
    pub fn play_songs(&mut self, mut list: Vec<Song>, at: usize, shuffled: bool, radio: bool) {
        if list.is_empty() { return; }
        let mut at = at.min(list.len() - 1);
        self.music.before = list.clone();
        if shuffled {
            let first = list.remove(at);
            shuffle_vec(&mut list);
            list.insert(0, first);
            at = 0;
        }
        self.music.queue = list;
        self.music.shuffle = shuffled;
        self.music.radio = radio;
        self.song(at, How::Chosen);
    }

    pub(crate) fn more_radio(&mut self) {
        let Some(last) = self.music.queue.last().cloned() else { return };
        bg(move || engine::call::<Vec<Song>>("musicRadio", json!({ "id": last.id })).unwrap_or_default(), move |u, r| u.add_songs(r));
    }

    /// At the queue's end, those that aren't in it and may play.
    pub(crate) fn add_songs(&mut self, songs: Vec<Song>) {
        for s in songs { if !s.id.is_empty() && self.may_play(&s) && !self.music.queue.iter().any(|q| q.id == s.id) { self.music.queue.push(s); } }
        self.fill_queue_songs();
    }

    /// A person puts songs into the queue: after the one that plays, or last.
    pub(crate) fn queue_in(&mut self, songs: Vec<Song>, next: bool) {
        if songs.is_empty() { return; }
        if !self.music.playing_song { self.play_songs(songs, 0, false, false); return; }
        let at = if next { (self.music.at + 1).min(self.music.queue.len()) } else { self.music.queue.len() };
        self.music.queue.splice(at..at, songs);
        self.fill_queue_songs();
        self.say(&trs(if next { "Plays next" } else { "Added to the queue" }));
    }

    pub(crate) fn queue_drop(&mut self, i: usize) {
        if i >= self.music.queue.len() { return; }
        if self.music.queue.len() == 1 { self.music_stop(); return; }
        self.music.queue.remove(i);
        if i < self.music.at { self.music.at -= 1; }
        else if i == self.music.at { let to = i.min(self.music.queue.len() - 1); self.song(to, How::Next); }
        self.fill_queue_songs();
    }

    pub(crate) fn queue_move(&mut self, from: usize, to: usize) {
        let n = self.music.queue.len();
        if from >= n || to >= n || from == to { return; }
        let s = self.music.queue.remove(from);
        self.music.queue.insert(to, s);
        self.music.at = carried(self.music.at, from, to);
        self.fill_queue_songs();
    }

    /// Only what plays is left.
    pub(crate) fn queue_clear(&mut self) {
        let Some(s) = self.music.queue.get(self.music.at).cloned() else { return };
        self.music.queue = vec![s];
        (self.music.at, self.music.radio) = (0, false);
        self.fill_queue_songs();
    }

    pub(crate) fn toggle_shuffle(&mut self) {
        self.music.shuffle = !self.music.shuffle;
        if self.music.queue.len() > 1 {
            let at = self.music.at;
            let id = self.music.queue[at].id.clone();
            if self.music.shuffle {
                self.music.before = self.music.queue.clone();
                let cur = self.music.queue.remove(at);
                shuffle_vec(&mut self.music.queue);
                self.music.queue.insert(0, cur);
                self.music.at = 0;
            } else {
                self.music.queue = unshuffled(&self.music.before, &self.music.queue);
                self.music.at = self.music.queue.iter().position(|s| s.id == id).unwrap_or(0);
            }
        }
        self.music.w.global::<Music>().set_shuffle(self.music.shuffle);
        self.fill_queue_songs();
    }

    pub(crate) fn cycle_repeat(&mut self) {
        self.music.repeat = (self.music.repeat + 1) % 3;
        self.deck().set_loop(self.music.repeat == 2);
        self.music.w.global::<Music>().set_repeat(self.music.repeat);
    }

    pub(crate) fn fill_queue_songs(&mut self) {
        let (at, on) = (self.music.at, self.music.playing_song);
        let m = self.music.w.global::<Music>();
        m.set_queue_at(at as i32);
        m.set_queue_note(how_many(&self.music.queue).into());
        let q = &self.music.queue_model;
        let same = q.row_count() == self.music.queue.len() && self.music.queue.iter().enumerate().all(|(i, s)| q.row_data(i).is_some_and(|r| r.id.as_str() == s.id));
        if same { self.mark_songs(); return; }
        // the pictures that are there stay
        let have: std::collections::HashMap<SharedString, Image> = q.iter().filter(|x| has(&x.cover)).map(|x| (x.id.clone(), x.cover.clone())).collect();
        let items: Vec<SongItem> = self.music.queue.iter().enumerate().map(|(i, s)| {
            let mut x = self.song_item(s, 0);
            x.playing = on && i == at;
            if let Some(c) = have.get(&x.id) { x.cover = c.clone(); }
            x
        }).collect();
        q.set_vec(items);
    }

    // ------------------------------------------------------------------ what plays, on screen
    pub(crate) fn fill_now(&mut self) {
        let w = self.music.w.clone_strong(); let m = w.global::<Music>();
        m.set_has_now(self.music.playing_song && self.music.now.is_some());
        if let Some(s) = self.music.now.clone() {
            let mut x = self.song_item(&s, 0);
            x.line = s.artist.as_str().into();
            let had = m.get_now();
            if had.id == x.id { x.cover = had.cover; }
            m.set_now(x);
            m.set_album(s.album.as_str().into());
        }
        m.set_shuffle(self.music.shuffle);
        m.set_repeat(self.music.repeat);
        self.fill_lyrics();
        self.fill_queue_songs();
        self.mark_songs();
    }

    pub(crate) fn got_lyrics(&mut self, r: &Value) {
        let synced = r["synced"] == true;
        self.music.lyrics_due = false;
        self.music.lyrics = r["lines"].as_array().map(|a| a.iter().map(|l| (if synced { l["ms"].as_i64().unwrap_or(0) } else { -1 }, text(&l["text"]).to_string())).collect()).unwrap_or_default();
        self.fill_lyrics();
    }

    fn fill_lyrics(&mut self) {
        let m = self.music.w.global::<Music>();
        let l = &self.music.lyrics;
        m.set_timed(l.first().is_some_and(|x| x.0 >= 0));
        m.set_lyrics(model(l.iter().map(|(ms, t)| LyricLine { text: t.as_str().into(), ms: *ms as i32 }).collect()));
        m.set_lyric_at(self.music.lyric_at);
        m.set_lyrics_note(if !l.is_empty() || self.music.lyrics_due { "".into() } else { tr("No lyrics found for this song") });
    }

    pub(crate) fn lyrics_tick(&mut self, pos: i64) {
        if self.music.lyrics.first().is_none_or(|l| l.0 < 0) { return; }
        let pos = pos + self.num("lyricsShift", 0.0) as i64;
        let at = self.music.lyrics.iter().rposition(|l| l.0 <= pos).map_or(-1, |i| i as i32);
        if at != self.music.lyric_at {
            self.music.lyric_at = at;
            self.music.w.global::<Music>().set_lyric_at(at);
        }
    }
}

/// An album's songs, each with the album's own picture and name.
fn album_songs(a: &Value, id: &str) -> Vec<Song> {
    let mut all = songs_of(&a["songs"]);
    for s in &mut all {
        if s.art.is_empty() { s.art = text(&a["art"]).into(); }
        if s.album.is_empty() { s.album = text(&a["title"]).into(); }
        if s.album_id.is_empty() { s.album_id = id.into(); }
        if s.artist.is_empty() { s.artist = text(&a["artist"]).into(); s.artist_id = text(&a["artistId"]).into(); }
    }
    all
}

#[cfg(test)]
mod tests {
    use super::*;

    fn song(id: &str) -> Song { Song { id: id.into(), ..Default::default() } }

    #[test]
    fn the_one_that_plays_stays_the_same() {
        // every move in a queue of six: the song at [at] is found again
        for at in 0..6 { for from in 0..6 { for to in 0..6 {
            let mut q: Vec<usize> = (0..6).collect();
            let x = q.remove(from);
            q.insert(to, x);
            assert_eq!(q[carried(at, from, to)], at, "{at} {from} {to}");
        } } }
    }

    #[test]
    fn back_in_order() {
        let before = [song("a"), song("b"), song("c"), song("d")];
        let now = [song("c"), song("x"), song("a"), song("d")];
        let ids: Vec<String> = unshuffled(&before, &now).into_iter().map(|s| s.id).collect();
        assert_eq!(ids, ["a", "c", "d", "x"]);
    }

    #[test]
    fn a_song_of_an_album_knows_it() {
        let a = json!({ "title": "Palette", "art": "p", "artist": "IU", "artistId": "UC1", "songs": [{ "id": "1", "title": "T" }, { "id": "2", "artist": "IU, G-DRAGON" }] });
        let s = album_songs(&a, "MPREb_1");
        assert_eq!((s[0].album.as_str(), s[0].artist_id.as_str(), s[1].artist.as_str(), s[1].album_id.as_str()), ("Palette", "UC1", "IU, G-DRAGON", "MPREb_1"));
    }
}
