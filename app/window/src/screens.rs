//! Home, Search, You, Playlists and your lists as the Kotlin app draws them on a computer: HomeScreen.kt (with
//! DeskUi.kt DeskShorts and Cards.kt ResumeCard), SearchScreen.kt with SearchOptions.kt and SearchRefine.kt, Ask.kt,
//! and LibraryScreens.kt (YouPage, PlaylistsScreen, LocalListScreen).

use std::collections::{HashMap, HashSet};
use std::rc::Rc;
use std::time::{Duration, Instant};

use serde_json::{json, Value};
use slint::{ComponentHandle, Model, ModelRc, VecModel};

use crate::models::*;
use crate::pages::{items_entries, opt, AskFor, Menu, More, TOPICS};
use crate::{bg, dur, engine, icons::icon, tr, trs, with, Entry, Img, Screen, Slot, Ui};
use crate::{AppWindow, Ask, AskRow, ChipRow, FilterGroup, ListChip, Lists, Nav, NavRow, ShelfRow, VideoItem};

fn model<T: Clone + 'static>(v: Vec<T>) -> ModelRc<T> { ModelRc::new(VecModel::from(v)) }
fn chip(key: &str, label: &str, selected: bool, ic: &str) -> ListChip {
    ListChip { key: key.into(), label: label.into(), selected, icon: if ic.is_empty() { "".into() } else { icon(ic).into() } }
}

/// the topics the first Home offers (rec/Recommender.kt R_TOPICS)
const R_TOPICS: &[&str] = &["Music", "Gaming", "News", "Science", "Technology", "Cooking", "Travel", "Sports", "Comedy",
    "Movies", "Podcasts", "Documentaries", "Fitness", "Art", "Nature", "Cars", "Anime", "Education", "DIY", "Finance"];
/// the topics with a tab of their own in the top row; the rest are under More (TopicScreen.kt TOP_TOPICS)
const TOP_TOPICS: &[&str] = &["Live"];
const MONTHS: &[&str] = &["January", "February", "March", "April", "May", "June", "July", "August", "September", "October", "November", "December"];
/// the ways a list's videos can be put in order; your own order first (LibraryScreens.kt LIST_SORTS)
const LIST_SORTS: &[&str] = &["Your order", "Title", "Channel", "Longest first", "Shortest first"];

// ---------------------------------------------------------------------------------------------- search's filters

/// YouTube's search filters (SearchOptions.kt)
#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub struct SearchOpts {
    /// 0 any, 1 videos, 2 channels, 3 playlists, 4 movies, 9 Shorts
    pub kind: u8,
    /// 0 any, 1 last hour, 2 today, 3 this week, 4 this month, 5 this year
    pub date: u8,
    /// 0 any, 1 under 4 minutes, 3 4-20 minutes, 2 over 20 minutes
    pub duration: u8,
    /// 0 relevance, 2 upload date, 3 view count, 1 rating
    pub sort: u8,
    pub live: bool,
    /// by its field number: 4 HD, 5 subtitles, 14 4K
    pub feature: u8,
}

impl SearchOpts {
    fn count(&self) -> usize { [self.date != 0, self.duration != 0, self.sort != 0, self.live, self.feature != 0].iter().filter(|x| **x).count() }

    /// the way YouTube's own search sends them: sort = 1, filters = 2 {date = 1, type = 2, duration = 3, live = 8}
    pub fn params(&self) -> Option<String> {
        fn field(f: &mut Vec<u8>, n: u8, v: u8) { if v != 0 { f.push(n << 3); f.push(v); } }
        let mut f = vec![];
        field(&mut f, 1, self.date);
        field(&mut f, 2, self.kind);
        field(&mut f, 3, self.duration);
        field(&mut f, 8, self.live as u8);
        if (1..=15).contains(&self.feature) && self.feature != 8 { field(&mut f, self.feature, 1); }
        let mut out = vec![];
        if self.sort != 0 { out.push(0x08); out.push(self.sort); }
        if !f.is_empty() { out.push(0x12); out.push(f.len() as u8); out.extend(f); }
        if out.is_empty() { None } else { Some(base64(&out)) }
    }
}

fn base64(b: &[u8]) -> String {
    const A: &[u8] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut s = String::new();
    for c in b.chunks(3) {
        let n = (c[0] as u32) << 16 | (*c.get(1).unwrap_or(&0) as u32) << 8 | *c.get(2).unwrap_or(&0) as u32;
        s.push(A[(n >> 18) as usize & 63] as char);
        s.push(A[(n >> 12) as usize & 63] as char);
        s.push(if c.len() > 1 { A[(n >> 6) as usize & 63] as char } else { '=' });
        s.push(if c.len() > 2 { A[n as usize & 63] as char } else { '=' });
    }
    s
}

/// what YouTube's search doesn't offer, done on the results loaded so far (SearchRefine.kt)
#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub struct Refine {
    /// 0 none, 1 fewest views first, 2 oldest first
    pub sort: u8,
    pub min: Option<i64>,
    pub max: Option<i64>,
}

impl Refine {
    fn ranged(&self) -> bool { self.min.is_some() || self.max.is_some() }
    pub fn active(&self) -> bool { self.sort != 0 || self.ranged() }
    fn count(&self) -> usize { (self.sort != 0) as usize + self.ranged() as usize }

    fn apply(&self, items: &[Item], now: i64) -> Vec<Item> {
        if !self.active() { return items.to_vec(); }
        let mut out: Vec<Video> = items.iter().filter_map(|i| if let Item::Video(v) = i { Some(v.clone()) } else { None })
            .filter(|v| {
                if !self.ranged() { return true; }
                match views(v) {
                    None => false,
                    Some(n) => self.min.map_or(true, |m| n >= m) && self.max.map_or(true, |m| n <= m),
                }
            }).collect();
        if self.sort != 0 {
            // an unknown count or date goes last
            let key = |v: &Video| if self.sort == 1 { views(v) } else { uploaded(v, now) };
            out.sort_by(|a, b| match (key(a), key(b)) {
                (None, None) => std::cmp::Ordering::Equal,
                (None, _) => std::cmp::Ordering::Greater,
                (_, None) => std::cmp::Ordering::Less,
                (Some(x), Some(y)) => x.cmp(&y),
            });
        }
        out.into_iter().map(Item::Video).collect()
    }
}

/// the view count when the card says it ("No views" is 0)
fn views(v: &Video) -> Option<i64> {
    if v.views > 0 { Some(v.views) }
    else if !v.views_text.trim().is_empty() && !v.views_text.chars().any(|c| c.is_numeric()) { Some(0) }
    else { None }
}

/// when it was uploaded (epoch seconds), from the exact time or the card's "3 days ago"
fn uploaded(v: &Video, now: i64) -> Option<i64> {
    if v.published_at > 0 { Some(v.published_at) } else { ago(&v.published_text).map(|s| now - s) }
}

/// (unit, seconds); a unit matches the start of the word after the number, short Latin ones only the whole word
const UNITS: &[(&str, i64)] = &[
    ("second", 1), ("segundo", 1), ("seconde", 1), ("sekunde", 1), ("секунд", 1), ("detik", 1), ("saniye", 1), ("초", 1), ("秒", 1),
    ("minute", 60), ("minuto", 60), ("minut", 60), ("минут", 60), ("хв", 60), ("menit", 60), ("dakika", 60), ("분", 60), ("分", 60),
    ("hour", 3600), ("hora", 3600), ("heure", 3600), ("stunde", 3600), ("час", 3600), ("годин", 3600), ("jam", 3600), ("saat", 3600),
    ("시간", 3600), ("時間", 3600), ("小时", 3600), ("小時", 3600),
    ("day", 86400), ("día", 86400), ("dia", 86400), ("jour", 86400), ("tag", 86400), ("день", 86400), ("дн", 86400),
    ("дня", 86400), ("hari", 86400), ("gün", 86400), ("일", 86400), ("日", 86400), ("天", 86400),
    ("week", 604800), ("semana", 604800), ("semaine", 604800), ("woche", 604800), ("недел", 604800), ("тиж", 604800), ("minggu", 604800),
    ("hafta", 604800), ("주", 604800), ("週", 604800), ("周", 604800),
    ("month", 2592000), ("mes", 2592000), ("mês", 2592000), ("mois", 2592000), ("monat", 2592000), ("месяц", 2592000), ("міс", 2592000),
    ("bulan", 2592000), ("ay", 2592000), ("개월", 2592000), ("달", 2592000), ("か月", 2592000), ("ヶ月", 2592000),
    ("ヵ月", 2592000), ("个月", 2592000), ("個月", 2592000),
    ("year", 31536000), ("año", 31536000), ("ano", 31536000), ("an", 31536000), ("ans", 31536000), ("jahr", 31536000),
    ("год", 31536000), ("лет", 31536000), ("рік", 31536000), ("рок", 31536000), ("р.", 31536000), ("tahun", 31536000), ("yıl", 31536000),
    ("년", 31536000), ("年", 31536000),
];

/// "3 days ago", "3일 전", "vor 3 Tagen", "3日前"... → seconds; None when it can't be read
pub fn ago(text: &str) -> Option<i64> {
    let low: Vec<char> = text.to_lowercase().chars().collect();
    let mut i = 0;
    while i < low.len() {
        if !low[i].is_ascii_digit() { i += 1; continue; }
        let s = i;
        while i < low.len() && low[i].is_ascii_digit() { i += 1; }
        let digits: String = low[s..i].iter().collect();
        let mut j = i;
        while j < low.len() && low[j].is_whitespace() { j += 1; }
        let w0 = j;
        while j < low.len() && !low[j].is_whitespace() && !low[j].is_ascii_digit() { j += 1; }
        if j == w0 { continue; }
        let Ok(n) = digits.parse::<i64>() else { continue };
        let word: String = low[w0..j].iter().collect();
        // "5 год тому" is hours in Ukrainian; "1 год назад" is a year in Russian
        if word == "год" && text.contains("тому") { return Some(n * 3600); }
        let unit = UNITS.iter().find(|(u, _)| {
            let f = u.chars().next().unwrap_or(' ');
            word == *u || (word.starts_with(u) && (u.chars().count() >= 3 || f as u32 >= 0x2E80 || ('а'..='я').contains(&f)))
        });
        if let Some((_, sec)) = unit { return Some(n * sec); }
    }
    None
}

// ---------------------------------------------------------------------------------------------- Ask (Ask.kt)

const SMALL: &[&str] = &["the", "a", "an", "is", "are", "was", "how", "what", "why", "when", "where", "who", "which", "do", "does", "did",
    "to", "of", "in", "on", "for", "and", "or", "it", "i", "you", "can", "should", "with", "my", "your", "be", "this", "that"];

fn ask_words(q: &str) -> Vec<String> {
    let mut out: Vec<String> = vec![];
    for w in q.to_lowercase().split(|c: char| " ,.?!:;\"'()/-".contains(c)) {
        let w = w.trim().to_string();
        if w.chars().count() >= 2 && !SMALL.contains(&w.as_str()) && !out.contains(&w) { out.push(w); }
    }
    out
}

/// a word said: the same word, or one that starts the same (a plural, "-ing")
fn has(text: &str, w: &str) -> bool {
    let mut from = 0;
    while let Some(p) = text[from..].find(w) {
        let i = from + p;
        if !text[..i].chars().next_back().map_or(false, |c| c.is_alphanumeric()) { return true; }
        from = i + text[i..].chars().next().map_or(1, |c| c.len_utf8());
    }
    false
}

/// the places in [lines] where most of [ws] are said: a window of three lines, its start 2 s early; the best 4
fn moments(lines: &[(i64, i64, String)], ws: &[String]) -> Vec<(i64, String, usize)> {
    if ws.is_empty() || lines.is_empty() { return vec![]; }
    let mut out = vec![];
    let mut i = 0;
    while i < lines.len() {
        let t = lines[i..(i + 3).min(lines.len())].iter().map(|l| l.2.as_str()).collect::<Vec<_>>().join(" ").replace('\n', " ");
        let low = t.to_lowercase();
        let n = ws.iter().filter(|w| has(&low, w)).count();
        if n > 0 && (n >= 2 || ws.len() == 1) {
            out.push(((lines[i].0 / 1000 - 2).max(0), t, n));
            i += 3;
        } else { i += 1; }
    }
    out.sort_by(|a, b| b.2.cmp(&a.2));
    out.truncate(4);
    out
}

/// what [v]'s captions say where the words are (on a thread)
fn ask_video(v: &Video, ws: &[String], want: &str) -> Vec<(i64, String, usize)> {
    let Ok(s) = engine::call::<Stream>("stream", json!({ "id": v.id })) else { return vec![] };
    if s.captions.is_empty() { return vec![]; }
    let i = s.captions.iter().position(|c| !want.is_empty() && c.lang.starts_with(want) && !c.auto)
        .or_else(|| s.captions.iter().position(|c| !want.is_empty() && c.lang.starts_with(want)))
        .or_else(|| s.captions.iter().position(|c| !c.auto))
        .unwrap_or(0);
    let c = &s.captions[i];
    let url = if c.url.contains("fmt=") { c.url.clone() } else { format!("{}&fmt=vtt", c.url) };
    let Ok(text) = engine::call::<String>("captionText", json!({ "url": url })) else { return vec![] };
    moments(&crate::watch::parse_vtt(&text), ws)
}

// ---------------------------------------------------------------------------------------------- what the pages keep

struct SearchMemo { opts: SearchOpts, refine: Refine, found: Vec<Item>, next: Option<String> }

/// Home's last feed and Search's results, kept while the app runs (HomeCache, SearchMemo)
pub struct PageState {
    /// Undo on the toast
    pub undo: Option<Box<dyn FnOnce(&mut Ui)>>,
    pub you_hist: Rc<VecModel<VideoItem>>,
    pub you_lists: Rc<VecModel<VideoItem>>,
    /// Search's rows between the results: Shorts, YouTube's suggestions; numbered from 1000
    pub mid: Rc<VecModel<ShelfRow>>,
    pub mid_models: Vec<Rc<VecModel<VideoItem>>>,
    mid_lists: Vec<Vec<Video>>,
    // ---- Home: 0 All, 1 Discover, 2 New to you
    pub home_mode: u8,
    home_items: Vec<Video>,
    home_at: Option<Instant>,
    home_loading: bool,
    home_for: (String, String),
    home_snap_tried: bool,
    home_shorts: Vec<Video>,
    topics_need: Option<bool>,
    topics_picked: Vec<String>,
    // ---- Search
    q: String,
    opts: SearchOpts,
    refine: Refine,
    found: Vec<Item>,
    next: Option<String>,
    search_run: u64,
    searching: bool,
    hidden: HashSet<String>,
    memos: HashMap<String, SearchMemo>,
    ask_gen: u64,
    ask_total: usize,
    ask_done: usize,
    ask_found: Vec<(usize, usize, Video, i64, String, usize)>,
    ask_shown: Vec<(Video, i64)>,
    /// a moment picked in Ask: the video starts there
    pub start_at: Option<(String, i64)>,
    /// what the You and Playlists pages were drawn from, so playing (which saves where it is) doesn't redraw them
    pub lib_sig: String,
    // ---- your lists
    list_key: String,
    list_sort: usize,
}

impl Default for PageState {
    fn default() -> Self {
        PageState {
            undo: None,
            you_hist: Rc::new(VecModel::default()),
            you_lists: Rc::new(VecModel::default()),
            mid: Rc::new(VecModel::default()),
            mid_models: vec![],
            mid_lists: vec![],
            home_mode: 0,
            home_items: vec![],
            home_at: None,
            home_loading: false,
            home_for: Default::default(),
            home_snap_tried: false,
            home_shorts: vec![],
            topics_need: None,
            topics_picked: vec![],
            q: String::new(),
            opts: Default::default(),
            refine: Default::default(),
            found: vec![],
            next: None,
            search_run: 0,
            searching: false,
            hidden: Default::default(),
            memos: Default::default(),
            ask_gen: 0,
            ask_total: 0,
            ask_done: 0,
            ask_found: vec![],
            ask_shown: vec![],
            start_at: None,
            lib_sig: String::new(),
            list_key: String::new(),
            list_sort: 0,
        }
    }
}

/// the last Home on disk, shown the moment the app opens while the fresh one loads (HomeScreen.kt HomeSnap)
fn snap_file() -> std::path::PathBuf { crate::data_dir().join("cache").join("home.json") }

fn read_snap(who: &(String, String)) -> Vec<Video> {
    let Ok(t) = std::fs::read_to_string(snap_file()) else { return vec![] };
    let Ok(v) = serde_json::from_str::<Value>(&t) else { return vec![] };
    if v["profile"].as_str().unwrap_or("") != who.0 || v["person"].as_str().unwrap_or("") != who.1 { return vec![]; }
    serde_json::from_value(v["videos"].clone()).unwrap_or_default()
}

fn save_snap(who: &(String, String), vs: &[Video]) {
    let f = snap_file();
    if let Some(d) = f.parent() { let _ = std::fs::create_dir_all(d); }
    let vs: Vec<&Video> = vs.iter().take(60).collect();
    let _ = std::fs::write(f, json!({ "profile": who.0, "person": who.1, "videos": vs }).to_string());
}

/// the home feed without subscribed channels and without anything watched: a few rounds of it until there are
/// enough (HomeScreen.kt newToYou); on a thread
fn new_to_you(mut seen: HashSet<String>, subs: HashSet<String>) -> Result<Vec<Video>, String> {
    let mut out = vec![];
    for _ in 0..4 {
        let skip: Vec<&String> = seen.iter().collect();
        let got = engine::call::<Vec<Video>>("home", json!({ "n": 40, "skip": skip })).map_err(|e| e.text)?;
        if got.is_empty() { break; }
        for v in got {
            if !seen.insert(v.id.clone()) { continue; }
            if !v.channel_id.is_empty() && subs.contains(&v.channel_id) { continue; }
            out.push(v);
        }
        if out.len() >= 24 { break; }
    }
    Ok(out)
}

/// "November 2026", "2026년 11월" (StatsScreen.kt monthName)
fn month_name(m: &str, lang: &str) -> String {
    let Some(i) = m.get(5..7).and_then(|x| x.parse::<usize>().ok()) else { return m.to_string() };
    let name = trs(MONTHS[i.clamp(1, 12) - 1]);
    let y = m.get(..4).unwrap_or("");
    match lang {
        "ko" => format!("{y}년 {name}"),
        "ja" | "zh" | "zh-TW" => format!("{y}年{name}"),
        _ => format!("{name} {y}"),
    }
}

impl Ui {
    /// the page models that live as long as the window
    pub fn bind_pages(&self) {
        let l = self.w.global::<Lists>();
        l.set_mid(ModelRc::from(self.pg.mid.clone()));
        l.set_you_hist(ModelRc::from(self.pg.you_hist.clone()));
        l.set_you_lists(ModelRc::from(self.pg.you_lists.clone()));
    }

    /// what one page put on the list page, gone before the next
    pub fn reset_page_parts(&mut self) {
        let l_win = self.w.clone_strong(); let l = l_win.global::<Lists>();
        l.set_filter_hint("".into());
        l.set_note("".into());
        l.set_note_action("".into());
        l.set_center(false);
        l.set_center_title("".into());
        l.set_center_text("".into());
        l.set_center_rows(model(vec![]));
        l.set_center_buttons(model(vec![]));
        l.set_center_link("".into());
        l.set_split_rows(0);
        l.set_split_items(0);
        l.set_shorts_all(false);
        l.set_view_toggle(false);
        l.set_refine_text("".into());
        l.set_refine_state("".into());
        l.set_filters_open(false);
        l.set_ask_open(false);
        l.set_you(false);
        l.set_tiles(false);
        self.pg.mid.set_vec(vec![]);
        self.pg.mid_models.clear();
        self.pg.mid_lists.clear();
        self.pg.you_hist.set_vec(vec![]);
        self.pg.you_lists.set_vec(vec![]);
        self.pg.ask_gen += 1;
    }

    /// a toast with Undo (LibraryScreens.kt, #495)
    pub fn toast_undo(&mut self, text: &str, undo: Box<dyn FnOnce(&mut Ui)>) {
        self.toast(text);
        self.pg.undo = Some(undo);
        self.w.global::<Nav>().set_toast_action(tr("Undo"));
        self.toast_until = Some(Instant::now() + Duration::from_secs(5));
    }

    fn on_page(&self, p: &str) -> bool { self.w.global::<Nav>().get_page() == p }

    // ------------------------------------------------------------------------------------------ Home
    pub fn show_home(&mut self) {
        let l_win = self.w.clone_strong(); let l = l_win.global::<Lists>();
        // switched off in Settings → Focus
        if self.flag("homeOff") {
            l.set_center(true);
            l.set_center_title(tr("The home feed is off"));
            l.set_center_text(tr("Search for what you came for, or open your subscriptions."));
            l.set_center_buttons(model(vec![chip("home-search", &trs("Search"), true, ""), chip("subs", &trs("Subscriptions"), false, "")]));
            return;
        }
        // the feed belongs to the taste profile and the person it was made for
        let person = engine::call_raw("people", json!({})).ok().and_then(|p| p["current"].as_str().map(String::from)).unwrap_or_default();
        let who = (self.text("profile"), person);
        if who != self.pg.home_for {
            self.pg.home_for = who;
            self.pg.home_items.clear();
            self.pg.home_at = None;
            self.pg.home_snap_tried = false;
            self.pg.topics_need = None;
        }
        // the first start: a few topics to begin with
        let need = match self.pg.topics_need {
            Some(n) => n,
            None => { let n = engine::call::<bool>("needsTopics", json!({})).unwrap_or(false); self.pg.topics_need = Some(n); n }
        };
        if need { self.topic_picker(); return; }

        let m = self.pg.home_mode;
        let mut chips = vec![chip("mode0", &trs("All"), m == 0, ""), chip("mode2", &trs("New to you"), m == 2, "bolt"), chip("mode1", &trs("Discover"), m == 1, "explore")];
        for t in TOP_TOPICS { chips.push(chip(&format!("topic:{t}"), &trs(t), false, "")); }
        chips.push(chip("more", &trs("More"), false, ""));
        l.set_chips(model(chips));
        match m {
            1 => l.set_note(tr("Videos from topics you don't usually watch. Your likes aren't used here.")),
            2 => l.set_note(tr("Only channels you aren't subscribed to, and nothing you've watched.")),
            _ => if self.flag("homeFocused") {
                l.set_note(tr("Focused: only what's close to what you watch"));
                l.set_note_action(tr("Discover"));
            },
        }
        if m == 0 { self.show_resume_card(); }
        // Shorts in one row after two rows of the grid, as YouTube's website (DeskShorts); not with Discover
        let shorts = m != 1 && !self.flag("hideShorts") && !self.flag("calm") && !self.flag("kids") && !self.in_setting("homeHidden", "shorts");
        if shorts {
            l.set_split_rows(2);
            l.set_shorts_all(true);
            if !self.pg.home_shorts.is_empty() {
                let vs = self.pg.home_shorts.clone();
                self.set_shorts_row("Shorts", vs);
            } else {
                let gen = self.gen;
                bg(|| engine::call::<Vec<Video>>("shortsFeed", json!({ "n": 12 })).unwrap_or_default(), move |u, vs| {
                    if vs.is_empty() { return; }
                    u.pg.home_shorts = vs.clone();
                    if u.gen == gen { u.set_shorts_row("Shorts", vs); }
                });
            }
        }
        self.more = More::Home;
        // the app just opened: the last Home at once, while the fresh one loads
        if self.pg.home_items.is_empty() && self.pg.home_at.is_none() && m == 0 && !self.pg.home_snap_tried {
            self.pg.home_snap_tried = true;
            self.pg.home_items = read_snap(&self.pg.home_for);
        }
        if !self.pg.home_items.is_empty() {
            let es = self.home_entries(&self.pg.home_items);
            self.set_entries(es);
            l.set_more(true);
        }
        // kept for half an hour, so coming back to Home doesn't reshuffle it
        let stale = self.pg.home_at.map_or(true, |t| t.elapsed() > Duration::from_secs(30 * 60));
        if self.pg.home_items.is_empty() || stale { self.home_load(false); }
        else if self.entries.is_empty() { l.set_empty(tr("Nothing to show yet. Search for something you like")); }
    }

    /// the grid's videos: Shorts are in their row (not with Discover, which has no row)
    fn home_entries(&self, vs: &[Video]) -> Vec<Entry> {
        let discover = self.pg.home_mode == 1;
        vs.iter().filter(|v| discover || !v.short).cloned().map(Entry::Video).collect()
    }

    pub fn home_load(&mut self, more: bool) {
        if self.pg.home_loading { return; }
        self.pg.home_loading = true;
        let gen = self.gen;
        if self.on_page("home") {
            let l = self.w.global::<Lists>();
            l.set_loading(true);
            l.set_error("".into());
        }
        let mode = self.pg.home_mode;
        let skip: Vec<String> = if more { self.pg.home_items.iter().map(|v| v.id.clone()).collect() } else { vec![] };
        let (seen, subs) = if mode == 2 {
            let mut seen: HashSet<String> = skip.iter().cloned().collect();
            for v in self.local_list("hist") { seen.insert(v.id); }
            if let Some(p) = self.lib["pos"].as_object() { seen.extend(p.keys().cloned()); }
            let subs: HashSet<String> = self.lib["subs"].as_object().map(|m| m.keys().cloned().collect()).unwrap_or_default();
            (seen, subs)
        } else { Default::default() };
        let who = self.pg.home_for.clone();
        bg(move || -> Result<Vec<Video>, String> {
            match mode {
                1 => engine::call::<Vec<Video>>("discover", json!({ "n": 40, "skip": skip })).map_err(|e| e.text),
                2 => new_to_you(seen, subs),
                _ => engine::call::<Vec<Video>>("home", json!({ "n": 40, "skip": skip })).map_err(|e| e.text),
            }
        }, move |u, r| {
            u.pg.home_loading = false;
            if u.pg.home_mode != mode || u.pg.home_for != who { return; }
            let here = u.gen == gen;
            let l_win = u.w.clone_strong(); let l = l_win.global::<Lists>();
            if here { l.set_loading(false); }
            match r {
                Ok(got) => {
                    if !more { u.pg.home_items.clear(); }
                    let mut have: HashSet<String> = u.pg.home_items.iter().map(|v| v.id.clone()).collect();
                    let new: Vec<Video> = got.into_iter().filter(|v| have.insert(v.id.clone())).collect();
                    u.pg.home_items.extend(new.iter().cloned());
                    // a focused Home ran out of what's close to you: Discover is the way further
                    if more && new.is_empty() && u.flag("homeFocused") && mode == 0 {
                        u.toast(&trs("That's everything close to what you watch. Discover has more"));
                    }
                    u.pg.home_at = Some(Instant::now());
                    if !more && mode == 0 { save_snap(&u.pg.home_for, &u.pg.home_items); }
                    if here {
                        if more { let es = u.home_entries(&new); u.add_entries(es); }
                        else { let es = u.home_entries(&u.pg.home_items); u.set_entries(es); }
                        l.set_more(!new.is_empty());
                        l.set_empty(if u.entries.is_empty() { tr("Nothing to show yet. Search for something you like") } else { "".into() });
                    }
                }
                Err(e) => if here && u.entries.is_empty() { l.set_error(e.into()); },
            }
        });
    }

    /// the first start's topics (HomeScreen.kt TopicPicker)
    fn topic_picker(&mut self) {
        let l_win = self.w.clone_strong(); let l = l_win.global::<Lists>();
        l.set_center(true);
        l.set_center_title(tr("What do you like to watch?"));
        l.set_center_text(tr("Pick a few topics to start. Your recommendations are worked out on this device, from what you watch - nothing leaves it."));
        let rows: Vec<ChipRow> = R_TOPICS.chunks(5).map(|c| ChipRow {
            chips: model(c.iter().map(|t| chip(t, &trs(t), self.pg.topics_picked.iter().any(|p| p == t), "")).collect()),
        }).collect();
        l.set_center_rows(model(rows));
        // Continue only with something picked
        let ok = if self.pg.topics_picked.is_empty() { "" } else { "topics-done" };
        l.set_center_buttons(model(vec![chip(ok, &trs("Continue"), true, "")]));
        l.set_center_link(tr("Import subscriptions from another app"));
    }

    fn topic_toggled(&mut self, t: &str) {
        if let Some(i) = self.pg.topics_picked.iter().position(|p| p == t) { self.pg.topics_picked.remove(i); }
        else { self.pg.topics_picked.push(t.to_string()); }
        self.topic_picker();
    }

    /// "Pick up where you left off": the last video watched, stopped in the middle (Cards.kt ResumeCard)
    pub fn show_resume_card(&mut self) {
        if !self.flag("continueHome") { return; }
        let Some(v) = self.local_list("hist").into_iter().next() else { return };
        let p = &self.lib["pos"][&v.id];
        let (t, len) = (p[0].as_i64().unwrap_or(0), p[1].as_i64().unwrap_or(0));
        if v.live || t <= 20 || len <= 0 || t >= len - 30 || v.id == self.text("resumeHidden") { return; }
        let l_win = self.w.clone_strong(); let l = l_win.global::<Lists>();
        let mut it = self.video_item(&v);
        it.details = format!("{} / {}", dur(t), dur(len)).into();
        it.progress = (t as f32 / len as f32).clamp(0.0, 1.0);
        l.set_resume(it);
        l.set_has_resume(true);
        if !self.flag("hideThumbs") { self.image(&v.thumb(), Img::Resume); }
        self.resume_video = Some(v);
    }

    pub fn home_chip(&mut self, k: &str) {
        match k {
            "mode0" | "mode1" | "mode2" => {
                let m: u8 = k[4..].parse().unwrap_or(0);
                // the chip already chosen, tapped again, brings a fresh feed
                if m != self.pg.home_mode { self.pg.home_mode = m; }
                self.pg.home_items.clear();
                self.pg.home_at = None;
                self.show(Screen::Home);
            }
            "more" => {
                let (x, y) = { let l = self.w.global::<Lists>(); (l.get_act_x(), l.get_act_y()) };
                let items = TOPICS.iter().filter(|(t, _)| !TOP_TOPICS.contains(t)).map(|(t, _)| opt(t, &trs(t), "")).collect();
                self.popup(Menu::HomeMore, items, x, y);
            }
            k if k.starts_with("topic:") => self.go(Screen::Topic(k[6..].to_string())),
            _ => {}
        }
    }

    /// Home's buttons; true when it was one
    pub fn home_action(&mut self, k: &str) -> bool {
        match k {
            "note-action" => self.home_chip("mode1"),
            "shorts-all" => self.go_key("shorts"),
            "home-search" => { let n = self.w.global::<Nav>(); n.set_focus_search(n.get_focus_search() + 1); }
            "subs" => self.go_key("subs"),
            "topics-done" => {
                let picked = self.pg.topics_picked.clone();
                let _ = engine::call_raw("setTopics", json!({ "picked": picked, "all": R_TOPICS }));
                self.pg.topics_need = Some(false);
                self.pg.home_items.clear();
                self.pg.home_at = None;
                self.show(Screen::Home);
            }
            "center-link" => self.go(Screen::Settings("data".into())),
            _ => return false,
        }
        true
    }

    // ------------------------------------------------------------------------------------------ Search
    /// a search typed again: its results again from the start (the filters stay on the same words)
    pub fn search_again(&mut self, q: &str) {
        self.pg.memos.remove(q);
        if self.pg.q == q { self.pg.q.clear(); self.pg.found.clear(); self.pg.next = None; }
    }

    pub fn show_search(&mut self, q: String) {
        let l_win = self.w.clone_strong(); let l = l_win.global::<Lists>();
        l.set_title(q.clone().into());
        l.set_big_rows(true);
        l.set_view_toggle(true);
        l.set_grid(self.flag("searchGrid"));
        // channels hidden with "Don't recommend this channel" stay out of the results too
        self.pg.hidden = engine::call_raw("taste", json!({})).ok()
            .and_then(|t| t["hiddenChannelIds"].as_array().map(|a| a.iter().filter_map(|x| x.as_str().map(String::from)).collect()))
            .unwrap_or_default();
        if self.pg.q != q {
            // the search left waits for Back with its filters and results
            if !self.pg.q.is_empty() {
                let m = SearchMemo { opts: self.pg.opts, refine: self.pg.refine, found: std::mem::take(&mut self.pg.found), next: self.pg.next.take() };
                self.pg.memos.insert(self.pg.q.clone(), m);
                if self.pg.memos.len() > 20 { if let Some(k) = self.pg.memos.keys().next().cloned() { self.pg.memos.remove(&k); } }
            }
            match self.pg.memos.remove(&q) {
                Some(m) => { self.pg.opts = m.opts; self.pg.refine = m.refine; self.pg.found = m.found; self.pg.next = m.next; }
                None => { self.pg.opts = Default::default(); self.pg.refine = Default::default(); self.pg.found.clear(); self.pg.next = None; }
            }
            self.pg.q = q;
            self.pg.searching = false;
        }
        if self.pg.found.is_empty() { self.search_fetch(); } else { self.search_render(); }
    }

    fn search_fetch(&mut self) {
        self.pg.found.clear();
        self.pg.next = None;
        self.pg.search_run += 1;
        self.pg.searching = true;
        let (run, gen) = (self.pg.search_run, self.gen);
        {
            let l = self.w.global::<Lists>();
            l.set_loading(true);
            l.set_error("".into());
            l.set_empty("".into());
        }
        self.search_render();
        let q = self.pg.q.clone();
        let p = self.pg.opts.params().unwrap_or_default();
        bg(move || engine::call::<Page<Item>>("search", json!({ "q": q, "params": p })), move |u, r| {
            if u.pg.search_run != run { return; }
            u.pg.searching = false;
            let here = u.gen == gen;
            let l_win = u.w.clone_strong(); let l = l_win.global::<Lists>();
            if here { l.set_loading(false); }
            match r {
                Ok(p) => { u.pg.found = p.items; u.pg.next = p.next; if here { u.search_render(); } }
                Err(e) => if here { l.set_error(e.text.into()); },
            }
        });
    }

    /// the next page of results, at the end of the list or asked for (refined)
    pub fn search_more(&mut self) {
        let Some(t) = self.pg.next.clone() else { return };
        if self.pg.searching { return; }
        self.pg.searching = true;
        let (run, gen) = (self.pg.search_run, self.gen);
        self.w.global::<Lists>().set_loading(true);
        bg(move || engine::call::<Page<Item>>("searchMore", json!({ "token": t })), move |u, r| {
            if u.pg.search_run != run { return; }
            u.pg.searching = false;
            let here = u.gen == gen;
            if here { u.w.global::<Lists>().set_loading(false); }
            match r {
                Ok(p) => { u.pg.found.extend(p.items); u.pg.next = p.next; if here { u.search_render(); } }
                Err(_) => { u.pg.next = None; if here { u.w.global::<Lists>().set_more(false); } }
            }
        });
    }

    /// the results as loaded, without hidden channels (and Shorts when hidden)
    fn search_loaded(&self) -> Vec<Item> {
        let no_shorts = self.flag("hideShorts") || self.flag("calm");
        self.pg.found.iter().filter(|i| match i {
            Item::Video(v) => !(no_shorts && v.short) && !self.pg.hidden.contains(&v.channel_id),
            Item::Channel(c) => !self.pg.hidden.contains(&c.id),
            _ => true,
        }).cloned().collect()
    }

    fn search_render(&mut self) {
        let l_win = self.w.clone_strong(); let l = l_win.global::<Lists>();
        let no_shorts = self.flag("hideShorts") || self.flag("calm");
        let (o, r) = (self.pg.opts, self.pg.refine);
        let loaded = self.search_loaded();
        let refined = if r.active() { r.apply(&loaded, crate::now_secs()) } else { loaded.clone() };
        let vids = |f: &dyn Fn(&Video) -> bool| -> Vec<Video> { refined.iter().filter_map(|i| if let Item::Video(v) = i { if f(v) { Some(v.clone()) } else { None } } else { None }).collect() };
        // "All": the Shorts YouTube sends with each page go in one row; its suggestion shelves in rows of their own
        let shelf_shorts = if o.kind == 0 && !r.active() { vids(&|v: &Video| v.short) } else { vec![] };
        let suggested = vids(&|v: &Video| !v.section.is_empty() && !v.short);
        let shown: Vec<Item> = refined.iter().filter(|i| match i {
            Item::Video(v) => !(!shelf_shorts.is_empty() && v.short) && !(!v.section.is_empty() && !v.short),
            _ => true,
        }).cloned().collect();

        let n = o.count() + r.count();
        let mut chips = vec![
            chip("filters", &(trs("Filters") + &if n > 0 { format!(" ({n})") } else { String::new() }), n > 0, ""),
            chip("ask", &trs("Ask"), false, "comment"),
        ];
        for (t, label) in [(0u8, "All"), (1, "Videos"), (9, "Shorts"), (2, "Channels"), (3, "Playlists"), (4, "Movies")] {
            if t == 9 && no_shorts { continue; }
            chips.push(chip(&format!("t{t}"), &trs(label), o.kind == t, ""));
        }
        l.set_chips(model(chips));

        self.pg.mid.set_vec(vec![]);
        self.pg.mid_models.clear();
        self.pg.mid_lists.clear();
        if !shelf_shorts.is_empty() { self.add_mid("Shorts", "", shelf_shorts, false, false); }
        if !suggested.is_empty() {
            if self.flag("searchHideSuggested") {
                let t = trs("{n} suggestions from YouTube hidden").replace("{n}", &suggested.len().to_string());
                self.add_mid(&t, "", vec![], false, true);
            } else {
                let mut groups: Vec<(String, Vec<Video>)> = vec![];
                for v in suggested {
                    match groups.iter_mut().find(|g| g.0 == v.section) { Some(g) => g.1.push(v), None => groups.push((v.section.clone(), vec![v])) }
                }
                let sub = trs("Suggested by YouTube, not results for your words");
                for (t, vs) in groups { self.add_mid(&t, &sub, vs, true, false); }
            }
        }
        l.set_split_items(if shown.is_empty() { 0 } else { 4 });
        if r.active() {
            let videos = loaded.iter().filter(|i| matches!(i, Item::Video(_))).count();
            l.set_refine_text(if shown.is_empty() { tr("No matching videos in the loaded results") } else {
                trs("{m} of {n} loaded videos match. This order and view range only apply to the results loaded so far.")
                    .replace("{n}", &videos.to_string()).replace("{m}", &shown.len().to_string()).into()
            });
            l.set_refine_state(if self.pg.next.is_some() { "more" } else { "end" }.into());
        } else {
            l.set_refine_text("".into());
            l.set_refine_state("".into());
        }
        self.set_entries(items_entries(shown));
        l.set_more(self.pg.next.is_some());
        l.set_empty(if self.pg.found.is_empty() && !self.pg.searching { tr("No results") } else { "".into() });
    }

    fn add_mid(&mut self, title: &str, sub: &str, vs: Vec<Video>, hide: bool, folded: bool) {
        let k = self.pg.mid_lists.len();
        let items: Vec<VideoItem> = vs.iter().map(|v| { let mut it = self.video_item(v); if v.short { it.kind = "short".into(); } it }).collect();
        let m = Rc::new(VecModel::from(items));
        self.pg.mid.push(ShelfRow {
            title: title.into(), idx: 1000 + k as i32, play: false, view_all: false, linked: false,
            items: ModelRc::from(m.clone()), sub: sub.into(), hide, folded, wide: true,
        });
        self.pg.mid_models.push(m);
        if !self.flag("hideThumbs") {
            for (i, v) in vs.iter().enumerate() {
                let pic = if v.short { format!("https://i.ytimg.com/vi/{}/oardefault.jpg", v.id) } else { v.thumb() };
                self.image(&pic, Img::Shelf(1000 + k, i, v.id.clone()));
            }
        }
        self.pg.mid_lists.push(vs);
    }

    /// Hide or Show by YouTube's suggestions (#409)
    pub fn mid_action(&mut self, _k: usize, what: &str) {
        match what {
            "hide" => self.patch(json!({ "searchHideSuggested": true })),
            "show" => self.patch(json!({ "searchHideSuggested": false })),
            _ => return,
        }
        self.search_render();
    }

    pub fn mid_open(&mut self, k: usize, it: VideoItem) {
        let Some(v) = self.pg.mid_lists.get(k).and_then(|l| l.iter().find(|v| v.id == it.id.as_str())).cloned() else { return };
        if v.short {
            self.shorts.list = vec![v];
            self.shorts.at = 0;
            self.shorts.started_with = true;
            self.go(Screen::Shorts);
        } else {
            self.open_video(v, None);
        }
    }

    pub fn search_chip(&mut self, k: &str) {
        match k {
            "filters" => {
                let l_win = self.w.clone_strong(); let l = l_win.global::<Lists>();
                let r = self.pg.refine;
                l.set_min_views(r.min.map(|x| x.to_string()).unwrap_or_default().into());
                l.set_max_views(r.max.map(|x| x.to_string()).unwrap_or_default().into());
                l.set_views_error("".into());
                self.fill_filters();
                l.set_filters_open(true);
            }
            "ask" => self.search_ask(),
            k if k.starts_with('t') => {
                let t: u8 = k[1..].parse().unwrap_or(0);
                if t != self.pg.opts.kind { self.pg.opts.kind = t; self.search_fetch(); }
            }
            _ => {}
        }
    }

    pub fn search_action(&mut self, k: &str) -> bool {
        match k {
            "toggle-view" => {
                let g = !self.flag("searchGrid");
                self.patch(json!({ "searchGrid": g }));
                self.w.global::<Lists>().set_grid(g);
            }
            "refine-more" => self.search_more(),
            _ => return false,
        }
        true
    }

    /// YouTube's Filters panel, and what it doesn't offer done here (SearchScreen.kt SearchFilters)
    fn fill_filters(&self) {
        let (o, r) = (self.pg.opts, self.pg.refine);
        let g = |key: &str, title: &str, opts: &[(u8, &str)], now: u8| FilterGroup {
            key: key.into(), title: tr(title),
            options: model(opts.iter().map(|(v, label)| chip(&v.to_string(), &trs(label), *v == now, "")).collect()),
        };
        let groups = vec![
            g("date", "Upload date", &[(0, "Any time"), (1, "Last hour"), (2, "Today"), (3, "This week"), (4, "This month"), (5, "This year")], o.date),
            g("duration", "Duration", &[(0, "Any length"), (1, "Under 4 minutes"), (3, "4 - 20 minutes"), (2, "Over 20 minutes")], o.duration),
            g("features", "Features", &[(0, "Any"), (1, "Live"), (4, "HD"), (5, "Captions"), (14, "4K")], if o.live { 1 } else { o.feature }),
            // the last two are done here: a "most viewed" list turned around never reaches the little-watched videos
            g("sort", "Sort by", &[(0, "Relevance"), (2, "Upload date"), (3, "View count"), (1, "Rating"), (11, "Fewest views"), (12, "Oldest first")],
                if r.sort != 0 { 10 + r.sort } else { o.sort }),
        ];
        self.w.global::<Lists>().set_filter_groups(model(groups));
    }

    fn filter_pick(&mut self, group: &str, key: &str) {
        let v: u8 = key.parse().unwrap_or(0);
        let (o0, r0) = (self.pg.opts, self.pg.refine);
        let (o, r) = (&mut self.pg.opts, &mut self.pg.refine);
        match group {
            "date" => o.date = v,
            "duration" => o.duration = v,
            "features" => { o.live = v == 1; o.feature = if v > 1 { v } else { 0 }; }
            "sort" => if v > 10 { r.sort = v - 10; o.sort = 0; } else { r.sort = 0; o.sort = v; },
            _ => {}
        }
        self.fill_filters();
        if self.pg.opts != o0 { self.search_fetch(); } else if self.pg.refine != r0 { self.search_render(); }
    }

    fn views_edited(&mut self, min: &str, max: &str) {
        let l_win = self.w.clone_strong(); let l = l_win.global::<Lists>();
        let clean = |s: &str| -> String { s.chars().filter(|c| c.is_ascii_digit()).take(15).collect() };
        let (a, b) = (clean(min), clean(max));
        if a != min { l.set_min_views(a.clone().into()); }
        if b != max { l.set_max_views(b.clone().into()); }
        let r0 = self.pg.refine;
        self.pg.refine.min = a.parse().ok();
        self.pg.refine.max = b.parse().ok();
        let r = self.pg.refine;
        l.set_views_error(match (r.min, r.max) { (Some(x), Some(y)) if y < x => tr("Maximum views must be at least the minimum"), _ => "".into() });
        if r != r0 { self.search_render(); }
    }

    fn filters_reset(&mut self) {
        let (o0, r0) = (self.pg.opts, self.pg.refine);
        self.pg.opts = SearchOpts { kind: o0.kind, ..Default::default() };
        self.pg.refine = Default::default();
        let l_win = self.w.clone_strong(); let l = l_win.global::<Lists>();
        l.set_min_views("".into());
        l.set_max_views("".into());
        l.set_views_error("".into());
        self.fill_filters();
        if self.pg.opts != o0 { self.search_fetch(); } else if self.pg.refine != r0 { self.search_render(); }
    }

    /// "Ask": where the first videos found say the words searched for, from their captions (Ask.kt)
    fn search_ask(&mut self) {
        let l_win = self.w.clone_strong(); let l = l_win.global::<Lists>();
        let q = self.pg.q.clone();
        l.set_ask_title(tr("Answers in the videos"));
        l.set_ask_sub(trs("Where the first videos found talk about \"{q}\", from their captions").replace("{q}", &q).into());
        l.set_ask_empty(tr("None of the first videos say these words in their captions."));
        l.set_ask_rows(model(vec![]));
        l.set_ask_progress(0.0);
        l.set_ask_busy(true);
        l.set_ask_open(true);
        self.pg.ask_gen += 1;
        let g = self.pg.ask_gen;
        let vids: Vec<Video> = self.search_loaded().into_iter().filter_map(|i| if let Item::Video(v) = i { Some(v) } else { None })
            .filter(|v| !v.short && !v.live).take(5).collect();
        self.pg.ask_total = vids.len();
        self.pg.ask_done = 0;
        self.pg.ask_found.clear();
        self.pg.ask_shown.clear();
        if vids.is_empty() { l.set_ask_busy(false); return; }
        let ws = ask_words(&q);
        let want = self.text("captionLang");
        for (vi, v) in vids.into_iter().enumerate() {
            let (ws, want) = (ws.clone(), want.clone());
            bg(move || { let m = ask_video(&v, &ws, &want); (v, m) }, move |u, (v, ms)| {
                if u.pg.ask_gen != g { return; }
                u.pg.ask_done += 1;
                for (j, (sec, t, n)) in ms.into_iter().enumerate() { u.pg.ask_found.push((vi, j, v.clone(), sec, t, n)); }
                let l_win = u.w.clone_strong(); let l = l_win.global::<Lists>();
                l.set_ask_progress(u.pg.ask_done as f32 / u.pg.ask_total.max(1) as f32);
                if u.pg.ask_done < u.pg.ask_total { return; }
                let mut all = std::mem::take(&mut u.pg.ask_found);
                all.sort_by(|a, b| b.5.cmp(&a.5).then(a.0.cmp(&b.0)).then(a.1.cmp(&b.1)));
                all.truncate(12);
                l.set_ask_rows(model(all.iter().map(|(_, _, v, sec, t, _)| AskRow {
                    time: dur(*sec).into(), title: v.title.clone().into(), text: t.trim().into(),
                }).collect()));
                u.pg.ask_shown = all.into_iter().map(|(_, _, v, sec, _, _)| (v, sec)).collect();
                l.set_ask_busy(false);
            });
        }
    }

    fn ask_pick(&mut self, i: usize) {
        let Some((v, sec)) = self.pg.ask_shown.get(i).cloned() else { return };
        self.w.global::<Lists>().set_ask_open(false);
        self.pg.start_at = Some((v.id.clone(), sec));
        self.open_video(v, None);
    }

    // ------------------------------------------------------------------------------------------ You
    /// your lists, Watch later and Liked first, then yours by when they changed
    fn playlist_tiles(&self) -> Vec<(String, String, Vec<Video>)> {
        let mut out = vec![("wl".to_string(), trs("Watch later"), self.local_list("wl")), ("likes".to_string(), trs("Liked videos"), self.local_list("likes"))];
        let mut pls: Vec<(String, String, i64)> = self.lib["playlists"].as_object().map(|m| m.iter().map(|(k, p)| (
            k.clone(), p["title"].as_str().unwrap_or("").to_string(), p["updated"].as_i64().unwrap_or(0),
        )).collect()).unwrap_or_default();
        pls.sort_by(|a, b| b.2.cmp(&a.2));
        for (k, t, _) in pls { let vs = self.local_list(&k); out.push((k, t, vs)); }
        out
    }

    /// a playlist as YouTube draws one: its first picture (or the list's icon), the count, "Private · Playlist"
    fn tile_item(&self, id: &str, title: &str, vs: &[Video]) -> VideoItem {
        let pic = !vs.is_empty() && !self.flag("hideThumbs");
        VideoItem {
            kind: "playlist".into(), id: id.into(), title: title.into(),
            details: format!("{} · {}", trs("Private"), trs("Playlist")).into(),
            badge: vs.len().to_string().into(),
            author: if pic { "".into() } else { icon(match id { "likes" => "thumb-up", "wl" => "watch-later", _ => "playlist-play" }).into() },
            progress: -1.0, ..Default::default()
        }
    }

    /// the parts of the library the You and Playlists pages show
    pub fn lib_sig(&self) -> String {
        let ids = |vs: Vec<Video>, n: usize| vs.into_iter().take(n).map(|v| v.id).collect::<Vec<_>>().join(",");
        let mut s = format!("{}|{}|{}|{}|{}", ids(self.local_list("hist"), 20), self.local_list("wl").len(), ids(self.local_list("wl"), 1),
            self.local_list("likes").len(), ids(self.local_list("likes"), 1));
        if let Some(m) = self.lib["playlists"].as_object() {
            for (k, p) in m { s += &format!("|{k}:{}:{}:{}", p["title"].as_str().unwrap_or(""), p["items"].as_array().map_or(0, |a| a.len()), ids(self.local_list(k), 1)); }
        }
        s + &self.text("profile")
    }

    /// LibraryScreens.kt YouPage: who, History and Playlists in rows, then the rest as a plain list
    pub fn show_you(&mut self) {
        self.pg.lib_sig = self.lib_sig();
        let l_win = self.w.clone_strong(); let l = l_win.global::<Lists>();
        let thumbs = !self.flag("hideThumbs");
        l.set_you(true);
        l.set_grid(false);
        let profile = self.text("profile");
        l.set_you_name(if profile.is_empty() { tr("You") } else { profile.clone().into() });
        let base = if profile.is_empty() { "TubeHaus".to_string() } else { profile };
        l.set_you_letter(base.chars().next().map(|c| c.to_uppercase().collect::<String>()).unwrap_or_default().into());
        let hist: Vec<Video> = self.local_list("hist").into_iter().take(20).collect();
        self.pg.you_hist.set_vec(hist.iter().map(|v| { let mut it = self.video_item(v); it.kind = "video".into(); it }).collect::<Vec<_>>());
        if thumbs { for (i, v) in hist.iter().enumerate() { self.image(&v.thumb(), Img::Row(Slot::YouHist, i, v.id.clone(), false)); } }
        let tiles = self.playlist_tiles();
        let mut items: Vec<VideoItem> = tiles.iter().map(|(id, t, vs)| self.tile_item(id, t, vs)).collect();
        items.push(VideoItem { kind: "new".into(), id: "+new".into(), title: tr("New playlist"), author: icon("add").into(), progress: -1.0, ..Default::default() });
        self.pg.you_lists.set_vec(items);
        if thumbs {
            for (i, (id, _, vs)) in tiles.iter().enumerate() {
                if let Some(v) = vs.first() { self.image(&v.thumb(), Img::Row(Slot::YouLists, i, id.clone(), false)); }
            }
        }
        let row = |k: &str, ic: &str, label: &str, sub: String| NavRow { key: k.into(), label: tr(label), sub: sub.into(), icon: icon(ic).into() };
        let month = month_name(prefs_month().as_str(), &self.text("lang"));
        l.set_you_rows(model(vec![
            row("stats", "bar-chart", "Recap", month),
            row("learned", "psychology", "What TubeHaus learned about you", String::new()),
            row("perks", "bolt", "Your benefits", trs("No ads, background play, downloads and more")),
            row("data", "swap-vert", "Import and export", String::new()),
        ]));
    }

    /// the You page's buttons; true when it was one
    pub fn you_action(&mut self, k: &str) -> bool {
        match k {
            "history" => self.go(Screen::History),
            "playlists" => self.go(Screen::Playlists),
            "learned" => self.go(Screen::Learned),
            "stats" => self.go(Screen::Stats),
            "perks" => crate::open_url("https://github.com/biolend83/tubehaus#your-benefits"),
            "data" => self.go(Screen::Settings("data".into())),
            _ => return false,
        }
        true
    }

    /// every playlist at once as tiles, to search when there are many (#284)
    pub fn show_playlists(&mut self) {
        self.pg.lib_sig = self.lib_sig();
        let l_win = self.w.clone_strong(); let l = l_win.global::<Lists>();
        l.set_title(tr("Playlists"));
        l.set_tiles(true);
        l.set_actions(model(vec![chip("new-playlist", &trs("New playlist"), false, "")]));
        if self.lib["playlists"].as_object().map_or(0, |m| m.len()) > 8 {
            l.set_has_filter(true);
            l.set_filter_hint(tr("Search playlists"));
        }
        self.fill_playlist_tiles();
    }

    pub fn fill_playlist_tiles(&mut self) {
        let f = self.w.global::<Lists>().get_filter().trim().to_lowercase();
        let tiles: Vec<(String, String, Vec<Video>)> = self.playlist_tiles().into_iter().filter(|t| f.is_empty() || t.1.to_lowercase().contains(&f)).collect();
        self.entries = tiles.iter().map(|(id, t, _)| Entry::Local(id.clone(), t.clone())).collect();
        self.items.set_vec(tiles.iter().map(|(id, t, vs)| self.tile_item(id, t, vs)).collect::<Vec<_>>());
        if !self.flag("hideThumbs") {
            for (i, (id, _, vs)) in tiles.iter().enumerate() {
                if let Some(v) = vs.first() { self.image(&v.thumb(), Img::Row(Slot::List, i, id.clone(), false)); }
            }
        }
    }

    // ------------------------------------------------------------------------------------------ your lists
    /// a video once (a list from before #499 can have the same one twice)
    pub(crate) fn local_all(&self, id: &str) -> Vec<Video> {
        let mut seen = HashSet::new();
        self.local_list(id).into_iter().filter(|v| seen.insert(v.id.clone())).collect()
    }

    /// the list as shown: searched, then in the order picked
    fn local_videos(&self, id: &str) -> Vec<Video> {
        let q = self.w.global::<Lists>().get_filter().trim().to_lowercase();
        let mut vs: Vec<Video> = self.local_all(id).into_iter()
            .filter(|v| q.is_empty() || v.title.to_lowercase().contains(&q) || v.author.to_lowercase().contains(&q)).collect();
        match self.pg.list_sort {
            1 => vs.sort_by_key(|v| v.title.to_lowercase()),
            2 => vs.sort_by_key(|v| v.author.to_lowercase()),
            3 => vs.sort_by(|a, b| b.length_sec.cmp(&a.length_sec)),
            4 => vs.sort_by_key(|v| if v.length_sec > 0 { v.length_sec } else { i64::MAX }),
            _ => {}
        }
        vs
    }

    /// moving by hand only in your own order, with the whole list showing
    fn local_movable(&self, id: &str) -> bool {
        (id == "wl" || self.lib["playlists"][id].is_object()) && self.pg.list_sort == 0
            && self.w.global::<Lists>().get_filter().trim().is_empty() && self.local_all(id).len() == self.local_list(id).len()
    }

    /// Watch later, liked videos or one of your playlists (LibraryScreens.kt LocalListScreen)
    pub fn show_local(&mut self, id: String) {
        if self.pg.list_key != id { self.pg.list_key = id.clone(); self.pg.list_sort = 0; }
        let l_win = self.w.clone_strong(); let l = l_win.global::<Lists>();
        l.set_title(self.local_title(&id).into());
        l.set_grid(false);
        if self.local_all(&id).len() > 8 {
            l.set_has_filter(true);
            l.set_filter_hint(tr("Search this list"));
        }
        self.local_fill(&id);
    }

    pub fn local_fill(&mut self, id: &str) {
        let l_win = self.w.clone_strong(); let l = l_win.global::<Lists>();
        let raw = self.local_list(id);
        let all = self.local_all(id);
        let total: i64 = all.iter().map(|v| v.length_sec.max(0)).sum();
        l.set_subtitle((trs("{n} videos").replace("{n}", &raw.len().to_string()) + &if total > 0 { format!(" · {}", dur(total)) } else { String::new() }).into());
        let user = self.lib["playlists"][id].is_object();
        let mut acts = vec![chip("play", &trs("Play all"), false, "play-arrow-fill"), chip("shuffle", &trs("Shuffle"), false, "shuffle")];
        if all.len() > 1 { acts.push(chip("sort", &trs(LIST_SORTS[self.pg.list_sort.min(4)]), false, "")); }
        // as many as fit in the time there is, each from where it was left
        if all.iter().any(|v| v.length_sec > 0) { acts.push(chip("fit", &trs("Fit my time"), false, "timer")); }
        if user {
            acts.push(chip("rename", &trs("Rename"), false, ""));
            acts.push(chip("delete", &trs("Delete"), false, ""));
        }
        if !all.is_empty() { acts.push(chip("more", &trs("More"), false, "")); }
        l.set_actions(model(acts));
        let vs = self.local_videos(id);
        l.set_empty(if raw.is_empty() {
            tr(match id { "wl" => "Videos you save for later show up here", "likes" => "Videos you like show up here", _ => "Nothing here" })
        } else if vs.is_empty() { tr("No results") } else { "".into() });
        self.entries.clear();
        self.items.set_vec(vec![]);
        self.add_entries(vs.into_iter().map(Entry::Video).collect());
    }

    /// how far into [v] it was left, in seconds
    fn left_at(&self, v: &Video) -> i64 { self.lib["pos"][&v.id][0].as_i64().unwrap_or(0) }

    /// what is left of [v] to watch, from where it was left
    fn left(&self, v: &Video) -> i64 {
        let at = self.left_at(v);
        (v.length_sec - if at > v.length_sec - 15 { 0 } else { at }).max(0)
    }

    /// the list page's own buttons; true when it was one
    pub fn local_action(&mut self, k: &str) -> bool {
        let Some(Screen::Local(id)) = self.stack.last().cloned() else { return false };
        let (x, y) = { let l = self.w.global::<Lists>(); (l.get_act_x(), l.get_act_y()) };
        match k {
            "sort" => {
                let items = LIST_SORTS.iter().enumerate().map(|(i, s)| { let mut o = opt(&i.to_string(), &trs(s), ""); o.on = i == self.pg.list_sort; o }).collect();
                self.popup(Menu::ListSort(id), items, x, y);
            }
            "fit" => {
                let items = [10, 20, 30, 45, 60, 90].iter().map(|m| opt(&m.to_string(), &trs("{n} minutes").replace("{n}", &m.to_string()), "")).collect();
                self.popup(Menu::ListFit(id), items, x, y);
            }
            "more" => {
                let mut items = vec![opt("queue", &trs("Add all to queue"), "queue-music")];
                if !self.local_watched(&id).is_empty() { items.push(opt("clean", &trs("Remove watched videos"), "check")); }
                items.push(opt("empty", &trs("Remove all videos"), "close"));
                self.popup(Menu::ListMore(id), items, x, y);
            }
            _ => return false,
        }
        true
    }

    /// watched to the end, as the resume point counts it
    pub(crate) fn local_watched(&self, id: &str) -> Vec<Video> {
        self.local_all(id).into_iter().filter(|v| {
            let p = &self.lib["pos"][&v.id];
            let (t, len) = (p[0].as_i64().unwrap_or(0), p[1].as_i64().unwrap_or(0));
            len > 0 && t > len - 15
        }).collect()
    }

    pub fn local_menu(&mut self, m: Menu, k: &str) {
        match m {
            Menu::ListSort(id) => {
                self.pg.list_sort = k.parse::<usize>().unwrap_or(0).min(4);
                self.local_fill(&id);
            }
            Menu::ListFit(id) => {
                let m: i64 = k.parse().unwrap_or(0);
                let mut room = m * 60;
                let mut picked: Vec<Video> = vec![];
                // in the list's order; one too long is passed over for later ones that still fit
                for v in self.local_videos(&id) {
                    if v.live || v.length_sec <= 0 { continue; }
                    let need = self.left(&v);
                    if need >= 1 && need <= room { room -= need; picked.push(v); }
                    if room < 60 { break; }
                }
                if picked.is_empty() { self.toast(&trs("Nothing here fits in {n} minutes").replace("{n}", &m.to_string())); return; }
                let total: i64 = picked.iter().map(|v| self.left(v)).sum();
                let n = picked.len();
                let title = self.local_title(&id);
                let first = picked[0].clone();
                self.open_video(first, Some((picked, title, 0)));
                self.toast(&trs("{n} videos that fit: {t}").replace("{n}", &n.to_string()).replace("{t}", &dur(total)));
            }
            Menu::ListMore(id) => match k {
                "queue" => {
                    let vs = self.local_videos(&id);
                    if vs.is_empty() { return; }
                    if self.watch.video.id.is_empty() || self.music.playing_song {
                        let title = self.local_title(&id);
                        let first = vs[0].clone();
                        self.open_video(first, Some((vs, title, 0)));
                    } else {
                        if self.watch.queue.is_empty() {
                            self.watch.queue = vec![self.watch.video.clone()]; self.watch.queue_at = 0; self.watch.queue_title = trs("Queue");
                        }
                        let n = vs.len();
                        for v in vs { if !self.watch.queue.iter().any(|x| x.id == v.id) { self.watch.queue.push(v); } }
                        self.fill_queue();
                        self.toast(&trs("Added {n} videos to the queue").replace("{n}", &n.to_string()));
                    }
                }
                "clean" => {
                    let n = self.local_watched(&id).len();
                    self.ask(AskFor::RemoveWatched(id), "Remove {n} watched videos from this list?", "Videos you've watched to the end. They stay in your history.", false, "Remove", true);
                    self.w.global::<Ask>().set_title(trs("Remove {n} watched videos from this list?").replace("{n}", &n.to_string()).into());
                }
                "empty" => {
                    let n = self.local_all(&id).len();
                    self.ask(AskFor::RemoveAll(id), "Remove all {n} videos from this list?", "The list stays, empty. This can't be undone.", false, "Remove", true);
                    self.w.global::<Ask>().set_title(trs("Remove all {n} videos from this list?").replace("{n}", &n.to_string()).into());
                }
                _ => {}
            },
            _ => {}
        }
    }

    /// takes [vs] out of the list [id]
    pub fn local_remove(&mut self, id: &str, vs: Vec<Video>) {
        for v in &vs { let _ = engine::call_raw("setInList", json!({ "list": id, "video": v, "on": false })); }
        self.refresh_store(true);
        if matches!(self.stack.last(), Some(Screen::Local(x)) if x == id) { self.local_fill(id); }
    }

    /// "Remove from this list", put back in its place with Undo
    pub fn local_remove_one(&mut self, id: String, v: Video) {
        let at = self.local_list(&id).iter().position(|x| x.id == v.id);
        self.local_remove(&id, vec![v.clone()]);
        let msg = trs(if id == "wl" { "Removed from Watch later" } else { "Removed from this list" });
        self.toast_undo(&msg, Box::new(move |u: &mut Ui| {
            let _ = engine::call_raw("setInList", json!({ "list": id, "video": v, "on": true }));
            u.refresh_store(true);
            let now = u.local_list(&id);
            if let (Some(at), Some(from)) = (at, now.iter().position(|x| x.id == v.id)) {
                let to = at.min(now.len().saturating_sub(1));
                if from != to { let _ = engine::call_raw("movePlaylistItem", json!({ "id": id, "from": from, "to": to })); u.refresh_store(true); }
            }
            if matches!(u.stack.last(), Some(Screen::Local(x)) if *x == id) { u.local_fill(&id); }
        }));
    }

    /// Move up / Move down by a video of your list ([by] -1 or 1)
    pub fn local_move(&mut self, id: &str, v: &Video, by: i64) {
        let all = self.local_list(id);
        let Some(i) = all.iter().position(|x| x.id == v.id) else { return };
        let to = i as i64 + by;
        if to < 0 || to >= all.len() as i64 { return; }
        let _ = engine::call_raw("movePlaylistItem", json!({ "id": id, "from": i, "to": to }));
        self.refresh_store(true);
        self.local_fill(id);
    }

    /// the menu's extra rows by a video of your list
    pub fn local_video_items(&self, id: &str, v: &Video) -> Vec<crate::MenuOption> {
        let mut items = vec![opt("remove-list", &trs("Remove from this list"), "close")];
        if self.local_movable(id) {
            let all = self.local_list(id);
            if let Some(i) = all.iter().position(|x| x.id == v.id) {
                if i > 0 { items.push(opt("move-up", &trs("Move up"), "")); }
                if i + 1 < all.len() { items.push(opt("move-down", &trs("Move down"), "")); }
            }
        }
        items
    }

    // ------------------------------------------------------------------------------------------ the list page's opening
    /// what the list page opens that isn't in its rows: You's history and playlists, the New playlist tile
    pub fn open_other(&mut self, it: &VideoItem) -> bool {
        let id = it.id.to_string();
        if it.kind == "new" {
            self.ask(AskFor::NewPlaylist(None, false), "New playlist", "", true, "Create", false);
            return true;
        }
        if it.kind == "playlist" && (id == "wl" || id == "likes" || self.lib["playlists"][&id].is_object()) {
            self.go(Screen::Local(id));
            return true;
        }
        if let Some(v) = self.local_list("hist").into_iter().find(|v| v.id == id) {
            self.open_video(v, None);
            return true;
        }
        false
    }
}

/// this month as "yyyy-mm"
fn prefs_month() -> String { crate::prefs::today().chars().take(7).collect() }

/// the callbacks of the parts above
pub fn wire(w: &AppWindow) {
    let l = w.global::<Lists>();
    l.on_center_chip(|k| { let k = k.to_string(); with(move |u| u.topic_toggled(&k)) });
    l.on_filter_pick(|g, k| { let (g, k) = (g.to_string(), k.to_string()); with(move |u| u.filter_pick(&g, &k)) });
    l.on_views_edited(|a, b| { let (a, b) = (a.to_string(), b.to_string()); with(move |u| u.views_edited(&a, &b)) });
    l.on_filters_reset(|| with(|u| u.filters_reset()));
    l.on_filters_done(|| with(|u| u.w.global::<Lists>().set_filters_open(false)));
    l.on_ask_pick(|i| with(move |u| u.ask_pick(i.max(0) as usize)));
    w.global::<Nav>().on_toast_act(|| with(|u| {
        let Some(f) = u.pg.undo.take() else { return };
        u.toast_until = None;
        u.w.global::<Nav>().set_toast("".into());
        u.w.global::<Nav>().set_toast_action("".into());
        f(u);
    }));
}
