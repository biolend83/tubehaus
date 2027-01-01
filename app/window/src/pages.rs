//! The list pages (Home, Subscriptions, Search, a channel, a playlist, your lists, History, Library...), the menus
//! by a video, the asking dialog, Settings and the mini player: what the Kotlin screens do (HomeScreen.kt,
//! SubsScreen.kt, SearchScreen.kt, ChannelScreen.kt, PlaylistScreen.kt, LibraryScreen.kt, SettingsScreen.kt),
//! filled from the engine and the shared store.

use serde_json::{json, Value};
use slint::{ComponentHandle, Image, Model, ModelRc, VecModel};

use crate::models::*;
use crate::{bg, dur, engine, icons::icon, prefs, tr, trs, with, Entry, Img, Screen, Slot, Ui};
use crate::{AppWindow, Ask, ListChip, Lists, MenuOption, Mini, Nav, Popup, PrefCat, PrefOption, PrefRow, Prefs, VideoItem};

/// what "load more" asks for
#[derive(Clone, Debug)]
pub enum More {
    None,
    Search(String),
    Browse(String),
    /// Home's next 60, without the ones shown
    Home,
    /// more rows of a channel's Home tab (the token, the channel)
    Shelves(String, String),
    /// more of a channel's posts
    Posts(String),
    Discover,
}

/// what a menu was opened for
#[derive(Clone, Debug)]
pub enum Menu {
    Video(Video),
    /// a playlist to add the video to
    AddTo(Video),
    Channel(String, String),
    LocalList(String),
    /// the slim menu's: the pages that have no key there
    More,
    /// a list of yours: its order, Fit my time, More
    ListSort(String),
    ListFit(String),
    ListMore(String),
}

/// what the asking dialog is for
#[derive(Clone, Debug)]
pub enum AskFor {
    NewPlaylist(Option<Video>, bool),
    Rename(String),
    DeletePlaylist(String),
    ClearHistory,
    EraseAll,
    ResetTaste,
    ClearMusic,
    UnsubscribeAll,
    NewGroup,
    Import,
    /// Settings → Wellbeing: OK, or the watch time
    Reminder,
    /// a list of yours: the videos watched to the end, or all of them
    RemoveWatched(String),
    RemoveAll(String),
    /// the address of the person's own server, a room's code, the name shown in it, the proxy
    Server,
    RoomCode,
    RoomName,
    Proxy,
    /// a video kept on this computer, to be deleted
    DropKept(String),
}

pub const TOPICS: &[(&str, &str)] = &[
    ("Music", "UC-9-kyTW8ZkZNDHQJ6FgpwQ"),
    ("Live", "UC4R8DWoMoI7CAwX8_LjQHig"),
    ("News", "UCYfdidRxbB8Qhf0Nx7ioOYw"),
    ("Sports", "UCEgdi0XIXXZ-qJOFPf4JSKw"),
    ("Learning", "UCtFRv9O2AHqOZjjynzrv-xg"),
    ("Gaming", "UCOpNcN46UbXVtpKMrmU4Abg"),
    ("Fashion & beauty", "UCrpQ4p1Ql_hG8rKXIKM1MOQ"),
];

/// how many cards or rows come at once
pub(crate) const AT_ONCE: usize = 36;

/// a channel's first tab, asked for with no params
pub const HOME_TAB: &str = "home";

fn chip(key: &str, label: &str, selected: bool) -> ListChip {
    ListChip { key: key.into(), label: label.into(), selected, icon: "".into() }
}
fn action(key: &str, label: &str, ic: &str) -> ListChip {
    ListChip { key: key.into(), label: label.into(), selected: false, icon: icon(ic).into() }
}
pub fn opt(key: &str, label: &str, ic: &str) -> MenuOption {
    MenuOption { key: key.into(), label: label.into(), icon: icon(ic).into(), on: false }
}
fn model<T: Clone + 'static>(v: Vec<T>) -> ModelRc<T> { ModelRc::new(VecModel::from(v)) }

pub fn metas(v: &Value) -> Vec<Video> {
    v.as_array().map(|a| a.iter().filter_map(|m| serde_json::from_value::<Meta>(m.clone()).ok()).map(|m| m.video()).collect()).unwrap_or_default()
}

impl Ui {
    // ------------------------------------------------------------------ rows
    /// how far [id] was watched, 0..1; -1 when not started
    pub fn watched(&self, id: &str) -> f32 {
        let p = &self.lib["pos"][id];
        let (s, l) = (p[0].as_f64().unwrap_or(0.0), p[1].as_f64().unwrap_or(0.0));
        if s <= 0.0 || l <= 0.0 { -1.0 } else { (s / l).clamp(0.0, 1.0) as f32 }
    }

    pub fn video_item(&self, v: &Video) -> VideoItem {
        let mut details = Vec::new();
        if !v.views_text.is_empty() { details.push(v.views_text.clone()); }
        else if v.views > 0 {
            let n = engine::call_raw("compact", json!({ "n": v.views.to_string() })).ok().and_then(|x| x.as_str().map(String::from)).unwrap_or_default();
            details.push(trs("{n} views").replace("{n}", &n));
        }
        if !v.published_text.is_empty() { details.push(v.published_text.clone()); }
        else if v.published_at > 0 {
            if let Some(a) = engine::call_raw("ago", json!({ "epoch": v.published_at.to_string() })).ok().and_then(|x| x.as_str().map(String::from)) { details.push(a); }
        }
        VideoItem {
            kind: if v.short { "short" } else { "video" }.into(),
            id: v.id.clone().into(),
            title: self.title_of(v).into(),
            author: v.author.clone().into(),
            channel_id: v.channel_id.clone().into(),
            details: details.join(" · ").into(),
            badge: if v.live { trs("LIVE") } else if v.short && v.length_sec <= 0 { "SHORTS".into() } else if v.length_sec > 0 { dur(v.length_sec) } else { String::new() }.into(),
            live: v.live,
            thumb: Image::default(),
            avatar: Image::default(),
            progress: self.watched(&v.id),
            round: false,
            square: false,
            selected: false,
            dim: self.dims(&v.id),
            seen: self.seen_to_end(&v.id),
        }
    }

    /// watched to the end, on Subscriptions, where Settings fades those
    fn dims(&self, id: &str) -> bool { self.flag("dimWatched") && self.w.global::<Nav>().get_page() == "subs" && self.seen_to_end(id) }

    fn entry_item(&self, e: &Entry) -> VideoItem {
        match e {
            Entry::Video(v) => self.video_item(v),
            Entry::Channel(c) => VideoItem {
                kind: "channel".into(), id: c.id.clone().into(), title: c.name.clone().into(), author: c.handle.clone().into(),
                channel_id: c.id.clone().into(), details: c.subs_text.clone().into(), round: true, progress: -1.0, ..Default::default()
            },
            Entry::Playlist(p) => VideoItem {
                kind: "playlist".into(), id: p.id.clone().into(), title: p.title.clone().into(), author: p.author.clone().into(),
                details: p.author.clone().into(), badge: p.count_text.clone().into(), progress: -1.0, ..Default::default()
            },
            Entry::Local(id, title) => {
                let n = self.local_list(id).len();
                VideoItem {
                    kind: "playlist".into(), id: id.clone().into(), title: title.clone().into(),
                    details: trs("{n} videos").replace("{n}", &n.to_string()).into(), badge: n.to_string().into(), progress: -1.0, ..Default::default()
                }
            }
            Entry::Heading(t, k) => VideoItem { kind: "heading".into(), id: k.clone().into(), title: t.clone().into(), progress: -1.0, ..Default::default() },
            Entry::Text(t, k) => VideoItem { kind: "text".into(), id: k.clone().into(), title: t.clone().into(), progress: -1.0, ..Default::default() },
        }
    }

    fn entry_pictures(&self, i: usize, e: &Entry, slot: Slot) {
        match e {
            Entry::Video(v) => {
                if !self.flag("hideThumbs") { self.image(&self.thumb_of(v), Img::Row(slot, i, v.id.clone(), false)); }
                self.image(&v.avatar, Img::Row(slot, i, v.id.clone(), true));
            }
            Entry::Channel(c) => self.image(&c.avatar, Img::Row(slot, i, c.id.clone(), false)),
            Entry::Playlist(p) => self.image(&p.thumb, Img::Row(slot, i, p.id.clone(), false)),
            Entry::Local(id, _) => {
                if let Some(v) = self.local_list(id).first() { self.image(&v.thumb(), Img::Row(slot, i, id.clone(), false)); }
            }
            _ => {}
        }
    }

    /// a resume point at the end, or within its last 30 s: the video was watched (VideoMenus.kt seenToEnd)
    pub fn seen_to_end(&self, id: &str) -> bool {
        let p = &self.lib["pos"][id];
        let (t, len) = (p[0].as_i64().unwrap_or(-1), p[1].as_i64().unwrap_or(0));
        t >= 0 && len > 0 && t >= len - 30
    }

    /// what a list hides (VideoMenus.kt dismissed): Shorts when hidden, watched videos, blocked words, AI-made
    /// channels (not those you subscribe to, nothing on Subscriptions); never in your own lists
    pub fn keep(&self, v: &Video, page: &str) -> bool {
        if matches!(page, "history" | "local" | "downloads") { return true; }
        if (self.flag("hideShorts") || self.flag("calm")) && v.short && page != "channel" && page != "shorts-feed" { return false; }
        if self.flag("hideWatched") && self.seen_to_end(&v.id) { return false; }
        let words: Vec<String> = self.settings["blockWords"].as_array().map(|a| a.iter().filter_map(|w| w.as_str()).map(|w| w.trim().to_lowercase()).filter(|w| !w.is_empty()).collect()).unwrap_or_default();
        if !words.is_empty() {
            let (t, a) = (v.title.to_lowercase(), v.author.to_lowercase());
            if words.iter().any(|w| t.contains(w.as_str()) || a.contains(w.as_str())) { return false; }
        }
        if self.flag("aiSlop") && page != "subs" && !v.channel_id.is_empty() && self.ai_block.contains(&v.channel_id)
            && self.lib["subs"].get(&v.channel_id).is_none() { return false; }
        true
    }

    /// AiSList's lists, read once a day while Hide AI-made channels is on
    pub fn load_ai_slop(&mut self) {
        if !self.flag("aiSlop") || self.ai_loading { return; }
        self.ai_loading = true;
        bg(|| engine::call_raw("aiSlop", json!({})).unwrap_or(json!({})), |u, r| {
            let ids = |k: &str| r[k].as_array().map(|a| a.iter().filter_map(|x| x.as_str().map(String::from)).collect()).unwrap_or_default();
            u.ai_block = ids("block");
            u.ai_warn = ids("warn");
            u.ai_loading = false;
        });
    }

    /// adds rows to the list page
    /// [es] after those that are here. Only the first of them are drawn, the others as the page is scrolled: hundreds of
    /// cards at once (the feed of some hundred channels) held the window for seconds.
    pub fn add_entries(&mut self, es: Vec<Entry>) {
        if self.items.row_count() == self.entries.len() { self.showing = self.entries.len() + AT_ONCE; }
        let page = self.w.global::<Nav>().get_page().to_string();
        let have: std::collections::HashSet<String> = self.entries.iter().filter_map(|e| if let Entry::Video(v) = e { Some(v.id.clone()) } else { None }).collect();
        for e in es {
            if let Entry::Video(v) = &e {
                if !self.keep(v, &page) || have.contains(&v.id) && page != "history" { continue; }
            }
            let i = self.entries.len();
            if i < self.showing && i == self.items.row_count() {
                self.items.push(self.entry_item(&e));
                self.entry_pictures(i, &e, Slot::List);
            }
            self.entries.push(e);
        }
        self.apply_filter();
        self.w.global::<Lists>().set_held(self.items.row_count() < self.entries.len());
    }

    /// The next of those that are here and not drawn yet.
    pub(crate) fn show_held(&mut self) {
        let from = self.items.row_count();
        self.showing = from + AT_ONCE;
        for i in from..self.showing.min(self.entries.len()) {
            self.items.push(self.entry_item(&self.entries[i]));
            self.entry_pictures(i, &self.entries[i], Slot::List);
        }
        self.w.global::<Lists>().set_held(self.items.row_count() < self.entries.len());
    }

    pub(crate) fn set_entries(&mut self, es: Vec<Entry>) {
        self.entries.clear();
        self.items.set_vec(vec![]);
        self.add_entries(es);
    }

    /// the Shorts row on Home and a channel
    pub(crate) fn set_shorts_row(&mut self, title: &str, vs: Vec<Video>) {
        let l_win = self.w.clone_strong(); let l = l_win.global::<Lists>();
        l.set_shorts_title(title.into());
        self.shorts_row.set_vec(vs.iter().map(|v| { let mut it = self.video_item(v); it.kind = "short".into(); it }).collect::<Vec<_>>());
        for (i, v) in vs.iter().enumerate() {
            self.image(&format!("https://i.ytimg.com/vi/{}/oardefault.jpg", v.id), Img::Row(Slot::Shorts, i, v.id.clone(), false));
        }
        self.shorts_entries = vs;
    }

    /// the filter box of History and your lists
    fn apply_filter(&mut self) {
        let l_win = self.w.clone_strong(); let l = l_win.global::<Lists>();
        if !l.get_has_filter() { return; }
        let f = l.get_filter().to_lowercase();
        if f.is_empty() { return; }
        self.entries.retain(|e| match e { Entry::Video(v) => format!("{} {}", v.title, v.author).to_lowercase().contains(&f), _ => true });
        self.items.set_vec(vec![]);
        self.show_held();
    }

    /// a list of yours: "wl", "likes", "hist" or a playlist's id
    pub fn local_list(&self, id: &str) -> Vec<Video> {
        match id {
            "wl" | "likes" | "hist" => metas(&self.lib[id]),
            _ => metas(&self.lib["playlists"][id]["items"]),
        }
    }
    pub fn local_title(&self, id: &str) -> String {
        match id {
            "wl" => trs("Watch later"),
            "likes" => trs("Liked videos"),
            "hist" => trs("History"),
            _ => self.lib["playlists"][id]["title"].as_str().unwrap_or("").to_string(),
        }
    }

    // ------------------------------------------------------------------ the pages
    pub fn show_list(&mut self, s: Screen) {
        let l_win = self.w.clone_strong(); let l = l_win.global::<Lists>();
        l.set_kind(s.page().into());
        l.set_title("".into());
        l.set_subtitle("".into());
        l.set_info("".into());
        l.set_banner(Image::default());
        l.set_avatar(Image::default());
        l.set_tint(slint::Color::default());
        l.set_has_avatar(false);
        l.set_can_sub(false);
        l.set_chips(model(vec![]));
        l.set_actions(model(vec![]));
        l.set_has_resume(false);
        l.set_grid(true);
        l.set_big_rows(false);
        l.set_loading(false);
        l.set_more(false);
        l.set_held(false);
        l.set_error("".into());
        l.set_empty("".into());
        l.set_has_filter(false);
        l.set_filter("".into());
        l.set_top(l.get_top() + 1);
        // a channel's parts
        let same_channel = matches!((&s, &self.channel), (Screen::Channel { id, .. }, Some(c)) if c.id == *id);
        if !same_channel {
            l.set_rhythm("".into());
            l.set_has_about(false);
            l.set_link_text("".into());
            l.set_link_more("".into());
            l.set_searchable(false);
        }
        l.set_searching(false);
        l.set_query("".into());
        l.set_about_open(false);
        l.set_avatar_big(false);
        self.clear_channel_body();
        self.entries.clear();
        self.items.set_vec(vec![]);
        self.shorts_row.set_vec(vec![]);
        self.shorts_entries.clear();
        self.more = More::None;
        self.reset_page_parts();
        let gen = self.gen;

        match s {
            Screen::Home => {
                if self.flag("kids") { self.stack = vec![Screen::Subs]; self.show(Screen::Subs); return; }
                self.show_home();
            }
            Screen::Topic(k) => {
                l.set_title(tr(&k));
                let id = TOPICS.iter().find(|t| t.0 == k).map(|t| t.1).unwrap_or("");
                self.load_channel(id.to_string(), None, gen, false);
            }
            Screen::Subs => {
                let groups: Vec<String> = self.lib["groups"].as_array().map(|a| a.iter().filter_map(|g| g["name"].as_str().map(String::from)).collect()).unwrap_or_default();
                if !groups.contains(&self.subs_group) { self.subs_group.clear(); }
                // "All" first unless it's switched off (Settings → Focus): then the first group
                let hide_all = self.flag("subsHideAll") && !groups.is_empty();
                if hide_all && self.subs_group.is_empty() { self.subs_group = groups[0].clone(); }
                let mut chips = if hide_all { vec![] } else { vec![chip("", &trs("All"), self.subs_group.is_empty())] };
                for g in &groups { chips.push(chip(g, g, *g == self.subs_group)); }
                if groups.is_empty() || true { chips.push(ListChip { key: "+group".into(), label: tr("New group"), selected: false, icon: icon("add").into() }); }
                l.set_chips(model(chips));
                l.set_actions(model(vec![action("manage-subs", &trs("Manage"), "subscriptions"), action("refresh", &trs("Refresh"), "refresh")]));
                if self.lib["subs"].as_object().map(|m| m.is_empty()).unwrap_or(true) {
                    l.set_empty(tr("Subscribe to channels to see their new videos here"));
                    return;
                }
                l.set_loading(true);
                bg(|| engine::call::<Vec<Video>>("subsCached", json!({})).unwrap_or_default(), move |u, vs| {
                    if u.gen != gen { return; }
                    let es = u.subs_entries(vs);
                    u.set_entries(es);
                    u.load_subs(false, gen);
                });
            }
            Screen::Search(q) => self.show_search(q),
            Screen::Channel { id, name, tab } => {
                l.set_title(name.clone().into());
                l.set_has_avatar(true);
                l.set_can_sub(true);
                l.set_subbed(self.lib["subs"][&id].is_object());
                l.set_actions(model(vec![action("share-channel", &trs("Share"), "share")]));
                // no tab asked for: the one last open on this channel ("" is Home)
                let tab = if tab.is_empty() { self.channel_tab_of.get(&id).cloned().unwrap_or_default() } else if tab == HOME_TAB { String::new() } else { tab };
                self.channel_tab_of.insert(id.clone(), tab.clone());
                // the same channel, another tab: its head stays as it was
                match self.channel.clone().filter(|c| c.id == id) {
                    Some(h) => self.fill_channel_head(&h, &tab),
                    None => { self.channel = None; self.channel_tabs.clear(); self.about = None; }
                }
                self.load_channel(id, if tab.is_empty() { None } else { Some(tab) }, gen, true);
            }
            Screen::Playlist { id, title } => {
                l.set_title(title.into());
                l.set_grid(false);
                l.set_actions(model(vec![action("play", &trs("Play all"), "play-arrow-fill"), action("shuffle", &trs("Shuffle"), "shuffle"), action("save-list", &trs("Save"), "library-add")]));
                l.set_loading(true);
                bg(move || engine::call::<PlaylistPage>("playlist", json!({ "id": id })), move |u, r| {
                    if u.gen != gen { return; }
                    let l_win = u.w.clone_strong(); let l = l_win.global::<Lists>();
                    l.set_loading(false);
                    match r {
                        Ok(p) => {
                            l.set_title(p.title.clone().into());
                            l.set_subtitle(format!("{}{}{}", p.author, if p.author.is_empty() || p.count_text.is_empty() { "" } else { " · " }, p.count_text).into());
                            u.more = p.items.next.clone().map(More::Browse).unwrap_or(More::None);
                            l.set_more(p.items.next.is_some());
                            u.set_entries(items_entries(p.items.items));
                        }
                        Err(e) => l.set_error(e.text.into()),
                    }
                });
            }
            Screen::Local(id) => self.show_local(id),
            Screen::History => {
                l.set_title(tr("History"));
                l.set_grid(false);
                l.set_has_filter(true);
                l.set_actions(model(vec![action("clear-history", &trs("Clear watch history"), "delete")]));
                let vs = self.local_list("hist");
                if vs.is_empty() { l.set_empty(tr(if self.flag("historyOff") { "Watch history is paused" } else { "Videos you watch show up here" })); }
                self.set_entries(vs.into_iter().map(Entry::Video).collect());
            }
            Screen::Playlists => self.show_playlists(),
            Screen::Library => self.show_you(),
            Screen::ManageSubs => {
                l.set_title(tr("Manage subscriptions"));
                l.set_grid(false);
                l.set_has_filter(true);
                l.set_actions(model(vec![action("unsub-all", &trs("Unsubscribe from all"), "delete")]));
                let mut subs: Vec<Channel> = self.lib["subs"].as_object().map(|m| m.iter().map(|(id, s)| Channel {
                    id: id.clone(), name: s["name"].as_str().unwrap_or("").into(), avatar: s["thumb"].as_str().unwrap_or("").into(), ..Default::default()
                }).collect()).unwrap_or_default();
                subs.sort_by(|a, b| a.name.to_lowercase().cmp(&b.name.to_lowercase()));
                l.set_subtitle(trs("{n} channels").replace("{n}", &subs.len().to_string()).into());
                self.set_entries(subs.into_iter().map(Entry::Channel).collect());
            }
            Screen::Stats => {
                l.set_title(tr("Watch time"));
                l.set_grid(false);
                let es = self.stats_entries();
                self.set_entries(es);
            }
            Screen::Learned => {
                l.set_title(tr("What TubeHaus learned about you"));
                l.set_grid(false);
                l.set_actions(model(vec![action("reset-taste", &trs("Forget"), "delete")]));
                let t = engine::call_raw("taste", json!({})).unwrap_or(json!({}));
                let mut es = Vec::new();
                for (k, title) in [("topics", "Topics"), ("channels", "Channels"), ("words", "Words")] {
                    let mut rows: Vec<(String, f64)> = t[k].as_object().map(|m| m.iter().map(|(n, w)| (n.clone(), w.as_f64().unwrap_or(0.0))).collect()).unwrap_or_default();
                    if rows.is_empty() { continue; }
                    rows.sort_by(|a, b| b.1.partial_cmp(&a.1).unwrap_or(std::cmp::Ordering::Equal));
                    es.push(Entry::Heading(trs(title), String::new()));
                    let names = engine::call_raw("stats", json!({})).ok().map(|s| s["names"].clone()).unwrap_or(json!({}));
                    for (n, w) in rows.into_iter().take(30) {
                        let shown = names[&n].as_str().map(String::from).unwrap_or(n);
                        es.push(Entry::Text(format!("{shown}  ·  {:.1}", w), String::new()));
                    }
                }
                if es.is_empty() { l.set_empty(tr("Nothing yet: watch a few videos")); }
                self.set_entries(es);
            }
            _ => {}
        }
    }

    fn load_videos(&mut self, method: &'static str, args: Value, gen: u64) {
        let l_win = self.w.clone_strong(); let l = l_win.global::<Lists>();
        l.set_loading(true);
        bg(move || engine::call::<Vec<Video>>(method, args), move |u, r| {
            if u.gen != gen { return; }
            let l_win = u.w.clone_strong(); let l = l_win.global::<Lists>();
            l.set_loading(false);
            match r {
                Ok(vs) => {
                    let n = vs.len();
                    u.add_entries(vs.into_iter().map(Entry::Video).collect());
                    l.set_more(n > 0 && matches!(u.more, More::Home | More::Discover));
                    if u.entries.is_empty() {
                        l.set_empty(tr(if method == "home" { "Watch a few videos and TubeHaus learns what you like" } else { "Nothing here" }));
                    }
                }
                Err(e) => if u.entries.is_empty() { l.set_error(e.text.into()) },
            }
        });
    }

    fn subs_entries(&self, vs: Vec<Video>) -> Vec<Entry> {
        let group: Vec<String> = if self.subs_group.is_empty() { vec![] } else {
            self.lib["groups"].as_array().and_then(|a| a.iter().find(|g| g["name"].as_str() == Some(&self.subs_group)))
                .and_then(|g| g["channels"].as_array()).map(|a| a.iter().filter_map(|c| c.as_str().map(String::from)).collect()).unwrap_or_default()
        };
        if group.is_empty() { return vs.into_iter().map(Entry::Video).collect(); }
        // a group: each channel's newest video from the last 7 (or 30) days, if you haven't watched it (LibraryScreens.kt groupFeed)
        let days = self.num("groupDays", 7.0).max(1.0) as i64;
        let since = crate::now_secs() - days * 86400;
        let mut newest: Vec<Video> = vec![];
        for v in vs.into_iter().filter(|v| group.contains(&v.channel_id) && !v.members) {
            match newest.iter_mut().find(|x| x.channel_id == v.channel_id) {
                Some(x) => if v.published_at > x.published_at { *x = v; },
                None => newest.push(v),
            }
        }
        let watched: std::collections::HashSet<String> = self.local_list("hist").into_iter().map(|v| v.id).collect();
        newest.retain(|v| !watched.contains(&v.id) && (v.published_at == 0 || v.published_at >= since));
        newest.sort_by(|a, b| b.published_at.cmp(&a.published_at));
        newest.into_iter().map(Entry::Video).collect()
    }

    fn load_subs(&mut self, force: bool, gen: u64) {
        let l_win = self.w.clone_strong(); let l = l_win.global::<Lists>();
        l.set_loading(true);
        bg(move || engine::call::<Vec<Video>>("subsFeed", json!({ "force": force })), move |u, r| {
            if u.gen != gen { return; }
            let l_win = u.w.clone_strong(); let l = l_win.global::<Lists>();
            l.set_loading(false);
            match r {
                Ok(vs) => {
                    let es = u.subs_entries(vs);
                    // (somebody reads on below, or it is what is here already: it stays)
                    let id = |e: &Entry| if let Entry::Video(v) = e { v.id.clone() } else { String::new() };
                    let same = es.iter().filter(|e| matches!(e, Entry::Video(v) if u.keep(v, "subs"))).map(id).eq(u.entries.iter().map(id));
                    if !same && (force || u.items.row_count() <= AT_ONCE) { u.set_entries(es); }
                    if u.entries.is_empty() { l.set_empty(tr("No new videos")); }
                }
                Err(e) => if u.entries.is_empty() { l.set_error(e.text.into()) },
            }
        });
    }

    // ------------------------------------------------------------------ a channel (ChannelScreens.kt)
    /// what the open tab shows: "featured" (Home), "posts", "search", or a tab of items ("videos", "shorts", "playlists"...)
    fn channel_kind(&self, tab: &str) -> String {
        if self.w.global::<Lists>().get_searching() && !self.w.global::<Lists>().get_query().is_empty() { return "search".into(); }
        let tabs = &self.channel_tabs;
        if tab.is_empty() { return tabs.first().map(|t| t.kind.clone()).unwrap_or_else(|| "featured".into()); }
        tabs.iter().find(|t| t.params == tab).map(|t| t.kind.clone()).unwrap_or_else(|| "videos".into())
    }

    /// the channel's head from its Home page: name, numbers, description, links, tabs (the open one filled)
    fn fill_channel_head(&mut self, p: &ChannelPage, tab: &str) {
        let l_win = self.w.clone_strong(); let l = l_win.global::<Lists>();
        let calm = self.flag("calm");
        if !p.name.is_empty() { l.set_title(p.name.clone().into()); }
        let mut sub = vec![];
        if !p.handle.is_empty() { sub.push(p.handle.clone()); }
        if !p.subs_text.is_empty() && !calm { sub.push(p.subs_text.clone()); }
        if !p.video_count_text.is_empty() { sub.push(p.video_count_text.clone()); }
        l.set_subtitle(sub.join(" · ").into());
        l.set_info(p.description.lines().map(str::trim).find(|x| !x.is_empty()).unwrap_or("").to_string().into());
        l.set_has_about(p.about_token.is_some() || !p.description.is_empty());
        l.set_link_text(p.link_text.clone().into());
        l.set_link_more(p.link_more.clone().into());
        l.set_searchable(p.searchable);
        let no_shorts = self.flag("hideShorts") || self.flag("calm");
        self.channel_tabs = p.tabs.iter().filter(|t| t.kind != "store" && !(no_shorts && t.kind == "shorts")).cloned().collect();
        let first = p.tabs.first().map(|t| t.params.clone()).unwrap_or_default();
        let open = if tab.is_empty() { first.clone() } else { tab.to_string() };
        // the first tab is always asked for with no params, so the page that fills the head is the Home one
        let chips: Vec<ListChip> = self.channel_tabs.iter().map(|t| {
            let key = if t.params == first { String::new() } else { t.params.clone() };
            chip(&key, &t.title, t.params == open)
        }).collect();
        l.set_chips(model(chips));
        self.image(&p.banner, Img::Banner);
        self.image(&p.avatar, Img::ListAvatar);
        self.watch.channel_thumb = p.avatar.clone();
        self.channel_rhythm(p.id.clone());
    }

    /// when the channel uploads, from the times its videos came out in the subscriptions feed (Rhythm.kt)
    fn channel_rhythm(&mut self, id: String) {
        self.w.global::<Lists>().set_rhythm("".into());
        if !self.lib["subs"][&id].is_object() { return; }
        let gen = self.gen;
        let cid = id.clone();
        bg(move || engine::call::<Vec<Video>>("subsFeed", json!({ "force": false })).unwrap_or_default(), move |u, vs| {
            if u.gen != gen { return; }
            let times: Vec<i64> = vs.iter().filter(|v| v.channel_id == cid && !v.live).map(|v| v.published_at).collect();
            if let Some(line) = rhythm_line(&times, local_offset()) { u.w.global::<Lists>().set_rhythm(line.into()); }
        });
    }

    /// a channel's tab: Home (rows), Posts, or a tab of items; or a topic's page (no head: its items in one grid)
    fn load_channel(&mut self, id: String, tab: Option<String>, gen: u64, head: bool) {
        let l_win = self.w.clone_strong(); let l = l_win.global::<Lists>();
        l.set_loading(true);
        let args = json!({ "id": id, "params": tab });
        let tab = tab.unwrap_or_default();
        bg(move || engine::call::<ChannelPage>("channel", args), move |u, r| {
            if u.gen != gen { return; }
            let l_win = u.w.clone_strong(); let l = l_win.global::<Lists>();
            l.set_loading(false);
            let p = match r {
                Ok(p) => p,
                Err(e) => { l.set_error(e.text.into()); return; }
            };
            if !head {
                // a topic: everything on its page, in the grid
                let mut es = items_entries(p.items.items);
                for s in p.shelves.items { es.extend(items_entries(s.items)); }
                u.more = p.items.next.clone().map(More::Browse).unwrap_or(More::None);
                l.set_more(p.items.next.is_some());
                u.set_entries(es);
                if u.entries.is_empty() { l.set_empty(tr("Nothing here")); }
                return;
            }
            if u.channel.as_ref().map(|c| c.id != p.id).unwrap_or(true) || tab.is_empty() {
                let mut h = p.clone();
                h.items = Page::empty(); h.shelves = Page::empty(); h.posts = Page::empty();
                u.fill_channel_head(&h, &tab);
                u.channel = Some(h);
            }
            let kind = u.channel_kind(&tab);
            match kind.as_str() {
                "featured" => {
                    if let Some(f) = p.featured.clone().filter(|f| u.keep(f, "channel")) {
                        l.set_featured(u.video_item(&f));
                        l.set_featured_text(p.featured_text.clone().into());
                        l.set_has_featured(true);
                        if !u.flag("hideThumbs") { u.image(&f.thumb(), Img::Featured); }
                    }
                    u.more = p.shelves.next.clone().map(|t| More::Shelves(t, p.id.clone())).unwrap_or(More::None);
                    l.set_more(p.shelves.next.is_some());
                    u.add_shelves(p.shelves.items);
                    if u.shelves.is_empty() && p.featured.is_none() {
                        // a channel whose Home has no rows: its items, as a grid
                        u.set_entries(items_entries(p.items.items));
                        if u.entries.is_empty() { l.set_empty(tr("Nothing here")); }
                    }
                }
                "posts" => {
                    u.more = p.posts.next.clone().map(More::Posts).unwrap_or(More::None);
                    l.set_more(p.posts.next.is_some());
                    u.add_posts(p.posts.items);
                    if u.posts.is_empty() { l.set_empty(tr("Nothing here")); }
                }
                k => {
                    l.set_grid(!matches!(k, "playlists" | "courses" | "releases" | "podcasts"));
                    l.set_big_rows(true);
                    let mut es = items_entries(p.items.items);
                    if k == "shorts" {
                        for e in es.iter_mut() { if let Entry::Video(v) = e { v.short = true; } }
                        l.set_tall(true);
                    }
                    u.more = p.items.next.clone().map(More::Browse).unwrap_or(More::None);
                    l.set_more(p.items.next.is_some());
                    u.set_entries(es);
                    u.channel_play_all(k);
                    if u.entries.is_empty() { l.set_empty(tr("Nothing here")); }
                }
            }
        });
    }

    /// "Play all" over a tab of videos or streams with more than one that isn't live (#395)
    fn channel_play_all(&mut self, kind: &str) {
        let n = self.entries.iter().filter(|e| matches!(e, Entry::Video(v) if !v.live)).count();
        self.w.global::<Lists>().set_play_all(matches!(kind, "videos" | "streams") && n > 1);
    }

    fn shelf_item(&self, it: &Item) -> Option<(VideoItem, String)> {
        match it {
            Item::Video(v) => {
                if !self.keep(v, "channel") { return None; }
                let mut vi = self.video_item(v);
                if v.short { vi.kind = "short".into(); }
                let pic = if v.short { format!("https://i.ytimg.com/vi/{}/oardefault.jpg", v.id) } else { v.thumb() };
                Some((vi, pic))
            }
            Item::Playlist(p) => Some((VideoItem {
                kind: "playlist".into(), id: p.id.clone().into(), title: p.title.clone().into(), author: p.author.clone().into(),
                badge: p.count_text.clone().into(), progress: -1.0, ..Default::default()
            }, p.thumb.clone())),
            Item::Channel(c) => Some((VideoItem {
                kind: "channel".into(), id: c.id.clone().into(), title: c.name.clone().into(), channel_id: c.id.clone().into(),
                details: c.subs_text.clone().into(), round: true, progress: -1.0, ..Default::default()
            }, c.avatar.clone())),
            Item::Other => None,
        }
    }

    /// rows of the Home tab, each its own little model so its pictures land in it
    fn add_shelves(&mut self, shelves: Vec<Shelf>) {
        let thumbs = !self.flag("hideThumbs");
        for s in shelves {
            let mut seen = std::collections::HashSet::new();
            let rows: Vec<(VideoItem, String)> = s.items.iter()
                .filter(|it| seen.insert(match it { Item::Video(v) => v.id.clone(), Item::Playlist(p) => p.id.clone(), Item::Channel(c) => c.id.clone(), Item::Other => String::new() }))
                .filter_map(|it| self.shelf_item(it)).collect();
            if rows.is_empty() { continue; }
            let si = self.shelves.len();
            let m = std::rc::Rc::new(VecModel::from(rows.iter().map(|(v, _)| v.clone()).collect::<Vec<_>>()));
            let has_videos = s.items.iter().any(|i| matches!(i, Item::Video(_)));
            self.shelves_model.push(crate::ShelfRow {
                title: s.title.clone().into(),
                idx: si as i32,
                play: s.playlist_id.is_some() && has_videos,
                view_all: s.tab_params.is_some(),
                linked: s.playlist_id.is_some(),
                items: ModelRc::from(m.clone()),
                ..Default::default()
            });
            self.shelf_models.push(m);
            self.shelves.push(s);
            for (i, (v, pic)) in rows.iter().enumerate() {
                if thumbs || v.kind == "channel" { self.image(pic, Img::Shelf(si, i, v.id.to_string())); }
            }
        }
    }

    fn add_posts(&mut self, posts: Vec<Post>) {
        let thumbs = !self.flag("hideThumbs");
        for p in posts {
            let i = self.posts.len();
            let video = p.video.as_ref().map(|v| self.video_item(v)).unwrap_or_default();
            self.posts_model.push(crate::PostItem {
                id: p.id.clone().into(), author: p.author.clone().into(), avatar: Image::default(), published: p.published.clone().into(),
                text: p.text.clone().into(), likes: p.likes.clone().into(), replies: p.replies.clone().into(),
                image: Image::default(), has_image: !p.images.is_empty() && thumbs, more_images: p.images.len().saturating_sub(1) as i32,
                has_video: p.video.is_some(), video,
                poll: model(p.poll.iter().map(|c| slint::SharedString::from(c.as_str())).collect()), poll_votes: p.poll_votes.clone().into(),
            });
            if thumbs { if let Some(img) = p.images.first() { self.image(img, Img::Post(i, p.id.clone(), 0)); } }
            self.image(&p.avatar, Img::Post(i, p.id.clone(), 1));
            if let Some(v) = &p.video { if thumbs { self.image(&v.thumb(), Img::Post(i, p.id.clone(), 2)); } }
            self.posts.push(p);
        }
    }

    /// a row's Play all, View all, or its title
    fn shelf_action(&mut self, si: usize, what: &str) {
        if si >= 1000 { self.mid_action(si - 1000, what); return; }
        let Some(s) = self.shelves.get(si).cloned() else { return };
        match what {
            "play" => {
                let vs: Vec<Video> = s.items.iter().filter_map(|i| if let Item::Video(v) = i { Some(v.clone()) } else { None }).collect();
                if let Some(first) = vs.first().cloned() { self.open_video(first, Some((vs, s.title.clone(), 0))); }
            }
            "view" => if let Some(tp) = s.tab_params { self.list_chip(&tp); },
            _ => if let Some(pid) = s.playlist_id { self.go(Screen::Playlist { id: pid, title: s.title }); }
                 else if let Some(tp) = s.tab_params { self.list_chip(&tp); },
        }
    }

    /// a tile of a row: a video goes on with the row's others, a short with the row's shorts
    fn shelf_open(&mut self, si: usize, it: VideoItem) {
        if si >= 1000 { self.mid_open(si - 1000, it); return; }
        let Some(s) = self.shelves.get(si).cloned() else { return };
        let id = it.id.to_string();
        let Some(found) = s.items.iter().find(|i| match i { Item::Video(v) => v.id == id, Item::Playlist(p) => p.id == id, Item::Channel(c) => c.id == id, _ => false }).cloned() else { return };
        match found {
            Item::Video(v) if v.short => {
                let list: Vec<Video> = s.items.iter().filter_map(|i| if let Item::Video(x) = i { if x.short { Some(x.clone()) } else { None } } else { None }).collect();
                let same = self.flag("shortsSameChannel");
                let (list, at) = if same { let at = list.iter().position(|x| x.id == v.id).unwrap_or(0); (list, at) } else { (vec![v.clone()], 0) };
                self.shorts.list = list;
                self.shorts.at = at;
                self.shorts.started_with = true;
                self.go(Screen::Shorts);
            }
            Item::Video(v) => {
                let vs: Vec<Video> = s.items.iter().filter_map(|i| if let Item::Video(x) = i { if !x.short { Some(x.clone()) } else { None } } else { None }).collect();
                let at = vs.iter().position(|x| x.id == v.id).unwrap_or(0);
                self.open_video(v, Some((vs, s.title.clone(), at)));
            }
            Item::Playlist(p) => self.go(Screen::Playlist { id: p.id, title: p.title }),
            Item::Channel(c) => self.go(Screen::Channel { id: c.id, name: c.name, tab: String::new() }),
            Item::Other => {}
        }
    }

    fn post_open(&mut self, id: &str) {
        let Some(p) = self.posts.iter().find(|p| p.id == id).cloned() else { return };
        if let Some(v) = p.video { self.open_video(v, None); }
        else if let Some(pl) = p.playlist { self.go(Screen::Playlist { id: pl.id, title: pl.title }); }
    }

    /// the channel's address to share: its handle's, or its id's
    fn channel_link(&self) -> String {
        match &self.channel {
            Some(c) if c.handle.starts_with('@') => format!("https://www.youtube.com/{}", c.handle),
            Some(c) => format!("https://www.youtube.com/channel/{}", c.id),
            None => match self.stack.last() { Some(Screen::Channel { id, .. }) => format!("https://www.youtube.com/channel/{id}"), _ => String::new() },
        }
    }

    fn share_link(&mut self, url: &str) {
        if url.is_empty() { return; }
        crate::copy_text(url);
        self.toast(&trs("Link copied"));
    }

    /// "...more": the whole description, the links, More info and Share channel (ChannelAboutSheet)
    fn channel_about(&mut self) {
        let Some(h) = self.channel.clone() else { return };
        let l_win = self.w.clone_strong(); let l = l_win.global::<Lists>();
        l.set_about_open(true);
        l.set_about_failed(false);
        if let Some(a) = self.about.clone().filter(|_| self.about_for == h.id) { self.fill_about(&h, Some(&a)); return; }
        self.fill_about(&h, None);
        let Some(token) = h.about_token.clone() else { return };
        l.set_about_loading(true);
        let gen = self.gen;
        bg(move || engine::call::<ChannelAbout>("channelAbout", json!({ "token": token })), move |u, r| {
            if u.gen != gen { return; }
            u.w.global::<Lists>().set_about_loading(false);
            match r {
                Ok(a) => { u.about = Some(a.clone()); u.about_for = h.id.clone(); u.fill_about(&h, Some(&a)); }
                Err(_) => u.w.global::<Lists>().set_about_failed(true),
            }
        });
    }

    fn fill_about(&mut self, h: &ChannelPage, a: Option<&ChannelAbout>) {
        let l_win = self.w.clone_strong(); let l = l_win.global::<Lists>();
        let calm = self.flag("calm");
        let desc = a.map(|a| a.description.clone()).filter(|d| !d.is_empty()).unwrap_or_else(|| h.description.clone());
        l.set_about_desc(desc.into());
        let links: Vec<crate::AboutLink> = a.map(|a| a.links.iter().map(|x| crate::AboutLink {
            title: x.title.clone().into(), text: x.text.clone().into(), url: x.url.clone().into(), icon: Image::default(),
        }).collect()).unwrap_or_default();
        l.set_about_links(model(links));
        if let Some(a) = a { for (i, x) in a.links.iter().enumerate() { if !x.icon.is_empty() { self.image(&x.icon, Img::AboutLink(i)); } } }
        let row = |d: &str, t: &str, k: &str| crate::AboutRow { d: icon(d).into(), text: t.into(), key: k.into() };
        let mut rows = vec![];
        if let Some(a) = a {
            if !a.url.is_empty() { rows.push(row("public", &a.url, "url")); }
            if !a.country.is_empty() { rows.push(row("explore", &a.country, "")); }
            if !a.joined_text.is_empty() { rows.push(row("history", &a.joined_text, "")); }
            if !a.views_text.is_empty() && !calm { rows.push(row("play-arrow", &a.views_text, "")); }
            if !a.subs_text.is_empty() && !calm { rows.push(row("subscriptions", &a.subs_text, "")); }
            if !a.video_count_text.is_empty() { rows.push(row("video-library", &a.video_count_text, "")); }
        }
        rows.push(row("share", &trs("Share channel"), "share"));
        l.set_about_rows(model(rows));
    }

    fn about_row(&mut self, k: &str) {
        match k {
            "share" => { let u = self.channel_link(); self.share_link(&u); }
            "url" => {
                let url = self.about.as_ref().map(|a| a.url.clone()).unwrap_or_default();
                let url = if url.starts_with("http") { url } else { format!("https://{url}") };
                self.share_link(&url);
            }
            // the link line under the description: the panel with all the links
            "firstlink" => self.channel_about(),
            k if k.starts_with("post:") => { let u = format!("https://www.youtube.com/post/{}", &k[5..]); self.share_link(&u); }
            _ => {}
        }
    }

    /// the search inside the channel; its results in rows
    fn search_channel(&mut self, q: String) {
        let Some(Screen::Channel { id, .. }) = self.stack.last().cloned() else { return };
        self.gen += 1;
        let gen = self.gen;
        let l_win = self.w.clone_strong(); let l = l_win.global::<Lists>();
        self.clear_channel_body();
        l.set_grid(false);
        l.set_big_rows(true);
        l.set_loading(true);
        l.set_error("".into());
        l.set_empty("".into());
        self.channel_chips_open("\u{0}");
        bg(move || engine::call::<Page<Item>>("channelSearch", json!({ "id": id, "q": q })), move |u, r| u.got_page(gen, r.map_err(|e| e.text), More::Browse));
    }

    /// no chip filled while searching; the open tab's again after
    fn channel_chips_open(&mut self, key: &str) {
        let l_win = self.w.clone_strong(); let l = l_win.global::<Lists>();
        let chips = l.get_chips();
        for i in 0..chips.row_count() {
            if let Some(mut c) = chips.row_data(i) { c.selected = c.key.as_str() == key; chips.set_row_data(i, c); }
        }
    }

    /// what a tab shows below the head, emptied for the next
    fn clear_channel_body(&mut self) {
        let l_win = self.w.clone_strong(); let l = l_win.global::<Lists>();
        self.entries.clear();
        self.items.set_vec(vec![]);
        self.shelves.clear();
        self.shelf_models.clear();
        self.shelves_model.set_vec(vec![]);
        self.posts.clear();
        self.posts_model.set_vec(vec![]);
        l.set_has_featured(false);
        l.set_featured(VideoItem::default());
        l.set_featured_text("".into());
        l.set_play_all(false);
        l.set_tall(false);
        l.set_more(false);
        self.more = More::None;
    }

    fn play_tab(&mut self) {
        let vs: Vec<Video> = self.entries.iter().filter_map(|e| if let Entry::Video(v) = e { if !v.live { Some(v.clone()) } else { None } } else { None }).collect();
        let Some(first) = vs.first().cloned() else { return };
        let title = self.w.global::<Lists>().get_title().to_string();
        self.open_video(first, Some((vs, title, 0)));
    }
}

/// this computer's offset from UTC in seconds, to the hour (Rhythm.kt localOffset)
fn local_offset() -> i64 {
    let now = crate::now_secs();
    let t = prefs::today();
    let p: Vec<i64> = t.split('-').filter_map(|x| x.parse().ok()).collect();
    if p.len() != 3 { return 0; }
    let (y, m, d) = (p[0], p[1], p[2]);
    // days from 1970-01-01 to y-m-d
    let y2 = if m <= 2 { y - 1 } else { y };
    let era = y2.div_euclid(400);
    let yoe = y2 - era * 400;
    let mp = (m + 9) % 12;
    let doy = (153 * mp + 2) / 5 + d - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    let days = era * 146097 + doe - 719468;
    let local_now = days * 86400 + prefs::hour() as i64 * 3600 + now % 3600;
    let diff = local_now - now;
    let r = diff.rem_euclid(3600);
    if r * 2 >= 3600 { diff - r + 3600 } else { diff - r }
}

/// when a channel uploads, from [times] (epoch seconds) in a zone [offset] seconds from UTC (Rhythm.kt line)
pub fn rhythm_line(times: &[i64], offset: i64) -> Option<String> {
    const DAYS: [&str; 7] = ["Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"];
    let mut t: Vec<i64> = times.iter().copied().filter(|x| *x > 0).collect();
    t.sort();
    t.dedup();
    if t.len() < 5 { return None; }
    let n = t.len() as i64;
    let local: Vec<i64> = t.iter().map(|x| x + offset).collect();
    let mut parts: Vec<String> = vec![];
    let mut by_day = [0i64; 7];
    for x in &local { by_day[((x.div_euclid(86400) % 7 + 7 + 3) % 7) as usize] += 1; }
    let mut gaps: Vec<i64> = t.windows(2).map(|w| w[1] - w[0]).collect();
    gaps.sort();
    let gap_days = gaps[gaps.len() / 2] as f64 / 86400.0;
    let days: Vec<usize> = (0..7).filter(|&i| by_day[i] * 7 >= n * 2).collect();
    if gap_days <= 1.3 { parts.push(trs("Uploads almost every day")); }
    else if !days.is_empty() && days.len() <= 3 && days.iter().map(|&i| by_day[i]).sum::<i64>() * 4 >= n * 3 {
        let names: Vec<String> = days.iter().map(|&i| trs(DAYS[i])).collect();
        parts.push(trs("Usually uploads on {d}").replace("{d}", &names.join(", ")));
    } else if gap_days <= 45.0 {
        parts.push(trs("Uploads about every {n} days").replace("{n}", &(gap_days.round() as i64).max(2).to_string()));
    }
    let mut by_hour = [0i64; 24];
    for x in &local { by_hour[(x.rem_euclid(86400) / 3600) as usize] += 1; }
    let window = |h: usize| by_hour[(h + 23) % 24] + by_hour[h] + by_hour[(h + 1) % 24];
    // the first of the best, as Kotlin's maxWith keeps it
    let mut best = 0usize;
    for h in 1..24 { if (window(h), by_hour[h]) > (window(best), by_hour[best]) { best = h; } }
    if window(best) * 2 >= n {
        let key = if parts.is_empty() { "Usually uploads around {t}" } else { "around {t}" };
        parts.push(trs(key).replace("{t}", &format!("{best:02}:00")));
    }
    if parts.is_empty() { None } else { Some(parts.join(" · ")) }
}

impl Ui {

    fn got_page(&mut self, gen: u64, r: Result<Page<Item>, String>, more: fn(String) -> More) {
        if self.gen != gen { return; }
        let l_win = self.w.clone_strong(); let l = l_win.global::<Lists>();
        l.set_loading(false);
        match r {
            Ok(p) => {
                self.more = p.next.clone().map(more).unwrap_or(More::None);
                l.set_more(p.next.is_some());
                self.add_entries(items_entries(p.items));
                if self.entries.is_empty() { l.set_empty(tr("No results")); }
            }
            Err(e) => if self.entries.is_empty() { l.set_error(e.into()) },
        }
    }

    pub fn load_more(&mut self) {
        let l_win = self.w.clone_strong(); let l = l_win.global::<Lists>();
        if l.get_held() { self.show_held(); return; }
        if l.get_loading() || !l.get_more() { return; }
        // refined results load more only when asked (SearchScreen.kt)
        if matches!(self.stack.last(), Some(Screen::Search(_))) { if l.get_refine_text().is_empty() { self.search_more(); } return; }
        let gen = self.gen;
        let skip: Vec<String> = self.entries.iter().filter_map(|e| if let Entry::Video(v) = e { Some(v.id.clone()) } else { None }).collect();
        match self.more.clone() {
            More::None => l.set_more(false),
            More::Home => self.home_load(true),
            More::Discover => self.load_videos("discover", json!({ "n": 40, "skip": skip }), gen),
            More::Search(t) => {
                l.set_loading(true);
                bg(move || engine::call::<Page<Item>>("searchMore", json!({ "token": t })), move |u, r| u.got_page(gen, r.map_err(|e| e.text), More::Search));
            }
            More::Browse(t) => {
                l.set_loading(true);
                bg(move || engine::call::<Page<Item>>("browseMore", json!({ "token": t })), move |u, r| {
                    u.got_page(gen, r.map_err(|e| e.text), More::Browse);
                    if u.gen == gen && matches!(u.stack.last(), Some(Screen::Channel { .. })) {
                        let tab = match u.stack.last() { Some(Screen::Channel { id, .. }) => u.channel_tab_of.get(id).cloned().unwrap_or_default(), _ => String::new() };
                        let k = u.channel_kind(&tab);
                        if k == "shorts" { for e in u.entries.iter_mut() { if let Entry::Video(v) = e { v.short = true; } } }
                        u.channel_play_all(&k);
                    }
                });
            }
            More::Shelves(t, cid) => {
                l.set_loading(true);
                bg(move || engine::call::<Page<Shelf>>("shelvesMore", json!({ "token": t, "channelId": cid.clone() })).map(|p| (p, cid)), move |u, r| {
                    if u.gen != gen { return; }
                    let l_win = u.w.clone_strong(); let l = l_win.global::<Lists>();
                    l.set_loading(false);
                    match r {
                        Ok((p, cid)) => {
                            u.more = p.next.clone().map(|t| More::Shelves(t, cid)).unwrap_or(More::None);
                            l.set_more(p.next.is_some());
                            u.add_shelves(p.items);
                        }
                        Err(_) => l.set_more(false),
                    }
                });
            }
            More::Posts(t) => {
                l.set_loading(true);
                bg(move || engine::call::<Page<Post>>("postsMore", json!({ "token": t })), move |u, r| {
                    if u.gen != gen { return; }
                    let l_win = u.w.clone_strong(); let l = l_win.global::<Lists>();
                    l.set_loading(false);
                    match r {
                        Ok(p) => {
                            u.more = p.next.clone().map(More::Posts).unwrap_or(More::None);
                            l.set_more(p.next.is_some());
                            u.add_posts(p.items);
                        }
                        Err(_) => l.set_more(false),
                    }
                });
            }
        }
    }

    fn stats_entries(&self) -> Vec<Entry> {
        let s = engine::call_raw("stats", json!({})).unwrap_or(json!({}));
        let days = s["days"].as_object().cloned().unwrap_or_default();
        let mut keys: Vec<&String> = days.keys().collect();
        keys.sort();
        keys.reverse();
        let mins = |sec: i64| -> String {
            if sec >= 3600 { trs("{n} h").replace("{n}", &format!("{:.1}", sec as f64 / 3600.0)) } else { trs("{n} min").replace("{n}", &(sec / 60).to_string()) }
        };
        let total = |d: &Value| d["video"].as_i64().unwrap_or(0) + d["music"].as_i64().unwrap_or(0);
        let mut es = Vec::new();
        let today = keys.first().map(|k| total(&days[*k])).unwrap_or(0);
        let week: i64 = keys.iter().take(7).map(|k| total(&days[*k])).sum();
        let month: i64 = keys.iter().take(30).map(|k| total(&days[*k])).sum();
        es.push(Entry::Heading(trs("Watch time"), String::new()));
        es.push(Entry::Text(format!("{}: {}", trs("Today"), mins(today)), String::new()));
        es.push(Entry::Text(format!("{}: {}  ({}: {})", trs("Last 7 days"), mins(week), trs("a day"), mins(week / 7)), String::new()));
        es.push(Entry::Text(format!("{}: {}", trs("Last 30 days"), mins(month)), String::new()));
        let mut ch: std::collections::HashMap<String, i64> = Default::default();
        let mut art: std::collections::HashMap<String, i64> = Default::default();
        for k in keys.iter().take(30) {
            if let Some(m) = days[*k]["ch"].as_object() { for (c, n) in m { *ch.entry(c.clone()).or_default() += n.as_i64().unwrap_or(0); } }
            if let Some(m) = days[*k]["art"].as_object() { for (c, n) in m { *art.entry(c.clone()).or_default() += n.as_i64().unwrap_or(0); } }
        }
        for (title, map, named) in [("Channels you watched most (30 days)", ch, true), ("Artists you listened to most (30 days)", art, false)] {
            if map.is_empty() { continue; }
            let mut rows: Vec<(String, i64)> = map.into_iter().collect();
            rows.sort_by(|a, b| b.1.cmp(&a.1));
            es.push(Entry::Heading(trs(title), String::new()));
            for (c, n) in rows.into_iter().take(10) {
                let name = if named { s["names"][&c].as_str().map(String::from).unwrap_or(c) } else { c };
                es.push(Entry::Text(format!("{name}  ·  {}", mins(n)), String::new()));
            }
        }
        es
    }

    // ------------------------------------------------------------------ the list page's buttons
    pub(crate) fn entry_of(&self, id: &str) -> Option<Entry> {
        self.entries.iter().find(|e| match e {
            Entry::Video(v) => v.id == id, Entry::Channel(c) => c.id == id, Entry::Playlist(p) => p.id == id,
            Entry::Local(k, _) => k == id, Entry::Heading(_, k) | Entry::Text(_, k) => k == id,
        }).cloned()
    }

    /// The video a card or a row on screen is for, wherever that is.
    fn video_of(&self, it: &VideoItem) -> Option<Video> {
        let id = it.id.as_str();
        if let Some(Entry::Video(v)) = self.entry_of(id) { return Some(v); }
        self.related_or_queue(id).or_else(|| self.resume_video.clone().filter(|v| v.id == id))
            .or_else(|| (it.kind == "video" && !id.is_empty()).then(|| Video { id: id.into(), title: it.title.to_string(), author: it.author.to_string(), channel_id: it.channel_id.to_string(), ..Default::default() }))
    }

    /// The buttons over a picture.
    fn quick_later(&mut self, it: VideoItem, on: bool) {
        let Some(v) = self.video_of(&it) else { return };
        // (it may be there already: then it is taken out the second time it is pressed, like any other)
        self.set_in_list("wl", &v, on);
        self.toast(&trs(if on { "Saved to Watch later" } else { "Removed from Watch later" }));
    }

    fn quick_queue(&mut self, it: VideoItem) {
        let Some(v) = self.video_of(&it) else { return };
        // nothing plays: it is the first to
        if self.watch.video.id.is_empty() { self.open_video(v, None); return; }
        self.popup_for = Some(Menu::Video(v));
        self.menu_chose("queue");
    }

    fn list_open(&mut self, it: VideoItem) {
        let id = it.id.to_string();
        if it.kind == "short" {
            if let Some(i) = self.shorts_entries.iter().position(|v| v.id == id) {
                // a channel's Shorts row goes on with that channel only when Settings says so
                let same = !matches!(self.stack.last(), Some(Screen::Channel { .. })) || self.flag("shortsSameChannel");
                let (vs, i) = if same { (self.shorts_entries.clone(), i) } else { (vec![self.shorts_entries[i].clone()], 0) };
                self.shorts.list = vs;
                self.shorts.at = i;
                self.shorts.started_with = true;
                self.go(Screen::Shorts);
                return;
            }
        }
        // the resume card and the Shorts row aren't in the page's entries
        let found = self.entry_of(&id).or_else(|| self.resume_video.as_ref().filter(|r| r.id == id).cloned().map(Entry::Video))
            .or_else(|| self.shorts_entries.iter().find(|v| v.id == id).cloned().map(Entry::Video));
        // You's history and playlists, the New playlist tile
        if found.is_none() { self.open_other(&it); return; }
        match found {
            Some(Entry::Video(v)) => {
                if v.short {
                    // opened on a channel with Shorts from the same channel on: that channel's next Shorts; otherwise
                    // this one, then the Shorts feed (AppState.kt watch shortsNext)
                    let same = matches!(self.stack.last(), Some(Screen::Channel { .. })) && self.flag("shortsSameChannel");
                    let list: Vec<Video> = if !same { vec![v.clone()] } else {
                        self.entries.iter().filter_map(|e| if let Entry::Video(x) = e { if x.short { Some(x.clone()) } else { None } } else { None }).collect()
                    };
                    self.shorts.at = list.iter().position(|x| x.id == v.id).unwrap_or(0);
                    self.shorts.list = list;
                    self.shorts.started_with = true;
                    self.go(Screen::Shorts);
                    return;
                }
                // a playlist page plays on through its videos
                let page = self.stack.last().cloned();
                let queue = match &page {
                    Some(Screen::Playlist { .. }) | Some(Screen::Local(_)) => {
                        let vs: Vec<Video> = self.entries.iter().filter_map(|e| if let Entry::Video(x) = e { Some(x.clone()) } else { None }).collect();
                        let at = vs.iter().position(|x| x.id == v.id).unwrap_or(0);
                        Some((vs, self.w.global::<Lists>().get_title().to_string(), at))
                    }
                    _ => None,
                };
                self.open_video(v, queue);
            }
            Some(Entry::Channel(c)) => self.go(Screen::Channel { id: c.id, name: c.name, tab: String::new() }),
            Some(Entry::Playlist(p)) => self.go(Screen::Playlist { id: p.id, title: p.title }),
            Some(Entry::Local(k, _)) => self.go(Screen::Local(k)),
            Some(Entry::Heading(_, k)) if !k.is_empty() => self.go_key(&k),
            _ => {}
        }
    }

    pub(crate) fn play_list(&mut self, shuffle: bool) {
        let mut vs: Vec<Video> = self.entries.iter().filter_map(|e| if let Entry::Video(v) = e { Some(v.clone()) } else { None }).collect();
        if vs.is_empty() { return; }
        if shuffle { shuffle_vec(&mut vs); }
        let title = self.w.global::<Lists>().get_title().to_string();
        let first = vs[0].clone();
        self.open_video(first, Some((vs, title, 0)));
        self.watch.shuffle = shuffle;
    }

    fn list_action(&mut self, k: &str) {
        let page = self.stack.last().cloned();
        let done = match &page {
            Some(Screen::Home) => self.home_action(k),
            Some(Screen::Search(_)) => self.search_action(k),
            Some(Screen::Library) => self.you_action(k),
            Some(Screen::Local(_)) => self.local_action(k),
            _ => false,
        };
        if done { return; }
        match k {
            "play" => self.play_list(false),
            "shuffle" => self.play_list(true),
            "manage-subs" => self.go(Screen::ManageSubs),
            "share-channel" => { let u = self.channel_link(); self.share_link(&u); }
            "refresh" => { let gen = self.gen; self.load_subs(true, gen); }
            "clear-history" => self.ask(AskFor::ClearHistory, "Clear all watch history?", "Resume points are cleared too. This can't be undone.", false, "Clear", true),
            "new-playlist" => self.ask(AskFor::NewPlaylist(None, false), "New playlist", "", true, "Create", false),
            "unsub-all" => {
                let n = self.lib["subs"].as_object().map(|m| m.len()).unwrap_or(0);
                self.ask(AskFor::UnsubscribeAll, "Unsubscribe from all {n} channels?", "Your history and playlists stay. You can import subscriptions again at any time.", false, "Unsubscribe from all", true);
                self.w.global::<Ask>().set_title(trs("Unsubscribe from all {n} channels?").replace("{n}", &n.to_string()).into());
            }
            "reset-taste" => self.ask(AskFor::ResetTaste, "Forget everything TubeHaus learned?", "Your subscriptions, history and playlists stay.", false, "Start over", true),
            "rename" => if let Some(Screen::Local(id)) = page {
                let t = self.local_title(&id);
                self.ask(AskFor::Rename(id), "Rename playlist", "", true, "Save", false);
                self.w.global::<Ask>().set_input(t.into());
            },
            "delete" => if let Some(Screen::Local(id)) = page {
                self.ask(AskFor::DeletePlaylist(id), "Delete this playlist?", "", false, "Delete", true);
            },
            "save-list" => {
                // a copy of a YouTube playlist among yours
                let title = self.w.global::<Lists>().get_title().to_string();
                let vs: Vec<Video> = self.entries.iter().filter_map(|e| if let Entry::Video(v) = e { Some(v.clone()) } else { None }).collect();
                if let Ok(id) = engine::call::<String>("newPlaylist", json!({ "title": title, "music": false })) {
                    for v in &vs { let _ = engine::call_raw("setInList", json!({ "list": id, "video": v, "on": true })); }
                    self.toast(&trs("Saved to {name}").replace("{name}", &title));
                }
            }
            _ => {}
        }
    }

    fn list_chip(&mut self, k: &str) {
        match self.stack.last().cloned() {
            Some(Screen::Home) => self.home_chip(k),
            Some(Screen::Subs) => {
                if k == "+group" { self.ask(AskFor::NewGroup, "New group", "", true, "Create", false); return; }
                self.subs_group = k.to_string();
                self.show(Screen::Subs);
            }
            Some(Screen::Search(_)) => self.search_chip(k),
            Some(Screen::Channel { id, name, .. }) => {
                let title = self.w.global::<Lists>().get_title().to_string();
                // "" is the first tab, Home
                let k = if k.is_empty() { HOME_TAB } else { k };
                let s = Screen::Channel { id, name: if title.is_empty() { name } else { title }, tab: k.to_string() };
                if let Some(top) = self.stack.last_mut() { *top = s.clone(); }
                self.show(s);
            }
            _ => {}
        }
    }

    fn subscribe_list(&mut self) {
        let Some(Screen::Channel { id, .. }) = self.stack.last().cloned() else { return };
        let l_win = self.w.clone_strong(); let l = l_win.global::<Lists>();
        let on = !l.get_subbed();
        let name = l.get_title().to_string();
        let thumb = self.watch.channel_thumb.clone();
        let _ = engine::call_raw("subscribe", json!({ "id": id, "name": name, "thumb": thumb, "on": on }));
        l.set_subbed(on);
        self.refresh_store(true);
    }

    // ------------------------------------------------------------------ the menu by a video
    pub fn video_menu(&mut self, v: Video, x: f32, y: f32) {
        // in YouTube's order: queue, watched, save, share, then what to see less of (VideoMenus.kt)
        let page = self.stack.last().cloned();
        let in_wl = self.in_list("wl", &v.id);
        let own = matches!(page, Some(Screen::Local(_)) | Some(Screen::Playlist { .. }) | Some(Screen::History));
        let mut items = vec![];
        // while a video plays: line this one up after it
        if !self.watch.video.id.is_empty() && self.watch.video.id != v.id {
            items.push(opt("next", &trs("Play next"), "skip-next"));
            items.push(opt("queue", &trs("Add to queue"), "queue-music"));
        }
        if crate::musicwin::sings(&v) { items.push(opt("listen", &trs("Listen as a song"), "music")); }
        let w = self.watched(&v.id) > 0.9;
        items.push(opt("watched", &trs(if w { "Mark as not watched" } else { "Mark as watched" }), if w { "replay" } else { "check" }));
        items.push(opt("wl", &trs(if in_wl { "Remove from Watch later" } else { "Save to Watch later" }), "watch-later"));
        items.push(opt("add", &trs("Save to playlist"), "library-add"));
        items.push(opt("share", &trs("Share"), "share"));
        if !v.live { items.push(opt("save-file", &trs("Download"), "download")); }
        if !v.channel_id.is_empty() { items.push(opt("channel", &trs("Go to channel"), "person")); }
        if matches!(page, Some(Screen::History)) { items.push(opt("remove-hist", &trs("Remove from history"), "close")); }
        if let Some(Screen::Local(id)) = &page { items.extend(self.local_video_items(id, &v)); }
        if !own {
            items.push(opt("not-interested", &trs("Not interested"), "thumb-down"));
            if !v.channel_id.is_empty() { items.push(opt("not-channel", &trs("Don't recommend this channel"), "close")); }
        }
        self.popup(Menu::Video(v), items, x, y);
    }

    /// the slim menu's last key
    pub(crate) fn more_menu(&mut self, x: f32, y: f32) {
        let items = vec![opt("downloads", &trs("Downloads"), "download"), opt("stats", &trs("Watch time"), "bar-chart"), opt("settings", &trs("Settings"), "settings")];
        self.popup(Menu::More, items, x, y);
    }

    pub fn popup(&mut self, m: Menu, items: Vec<MenuOption>, x: f32, y: f32) {
        let p_win = self.w.clone_strong(); let p = p_win.global::<Popup>();
        p.set_items(model(items));
        p.set_at_x(x);
        p.set_at_y(y);
        p.set_open(true);
        self.popup_for = Some(m);
    }

    pub fn in_list(&self, list: &str, id: &str) -> bool {
        match list {
            "dislikes" => self.lib["dislikes"].as_array().map(|a| a.iter().any(|x| x.as_str() == Some(id))).unwrap_or(false),
            "wl" | "likes" => self.lib[list].as_array().map(|a| a.iter().any(|m| m["id"].as_str() == Some(id))).unwrap_or(false),
            p => self.lib["playlists"][p]["items"].as_array().map(|a| a.iter().any(|m| m["id"].as_str() == Some(id))).unwrap_or(false),
        }
    }

    pub fn set_in_list(&mut self, list: &str, v: &Video, on: bool) {
        let _ = engine::call_raw("setInList", json!({ "list": list, "video": v, "on": on }));
        self.refresh_store(true);
    }

    pub fn add_to_menu(&mut self, v: Video, x: f32, y: f32) {
        let mut items = vec![opt("wl", &trs("Watch later"), "watch-later")];
        items[0].on = self.in_list("wl", &v.id);
        let mut pls: Vec<(String, String, i64)> = self.lib["playlists"].as_object().map(|m| m.iter().map(|(k, p)| (
            k.clone(), p["title"].as_str().unwrap_or("").to_string(), p["updated"].as_i64().unwrap_or(0),
        )).collect()).unwrap_or_default();
        pls.sort_by(|a, b| b.2.cmp(&a.2));
        for (k, t, _) in pls {
            let mut o = opt(&format!("pl:{k}"), &t, "playlist-play");
            o.on = self.in_list(&k, &v.id);
            items.push(o);
        }
        items.push(opt("new", &trs("New playlist"), "add"));
        self.popup(Menu::AddTo(v), items, x, y);
    }

    pub fn menu_chose(&mut self, k: &str) {
        let Some(m) = self.popup_for.take() else { return };
        match m {
            Menu::Video(v) => match k {
                "wl" => { let on = !self.in_list("wl", &v.id); self.set_in_list("wl", &v, on); self.toast(&trs(if on { "Saved to Watch later" } else { "Removed from Watch later" })); }
                "add" => { let p_win = self.w.clone_strong(); let p = p_win.global::<Popup>(); let (x, y) = (p.get_at_x(), p.get_at_y()); self.add_to_menu(v, x, y); }
                "share" => { crate::copy_text(&format!("https://youtu.be/{}", v.id)); self.toast(&trs("Link copied")); }
                "save-file" => self.save_video(&v.id),
                "listen" => self.listen_to(&v),
                "next" | "queue" => {
                    // the queue starts with what plays now
                    if self.watch.queue.is_empty() {
                        self.watch.queue = vec![self.watch.video.clone()]; self.watch.queue_at = 0; self.watch.queue_title = trs("Queue");
                    }
                    self.watch.queue.retain(|x| x.id != v.id || x.id == self.watch.video.id);
                    self.watch.queue_at = self.watch.queue.iter().position(|x| x.id == self.watch.video.id).unwrap_or(0);
                    if k == "next" { let at = (self.watch.queue_at + 1).min(self.watch.queue.len()); self.watch.queue.insert(at, v); self.toast(&trs("Plays next")); }
                    else { self.watch.queue.push(v); self.toast(&trs("Added to the queue")); }
                    self.fill_queue();
                }
                "channel" => self.go(Screen::Channel { id: v.channel_id.clone(), name: v.author.clone(), tab: String::new() }),
                "watched" => {
                    let on = self.watched(&v.id) <= 0.9;
                    let _ = engine::call_raw("markWatched", json!({ "video": v, "on": on }));
                    self.refresh_store(true);
                    self.redraw_rows();
                }
                "not-interested" | "not-channel" => {
                    let _ = engine::call_raw("notInterested", json!({ "video": v, "channel": k == "not-channel" }));
                    self.drop_rows(|e| match e { Entry::Video(x) => x.id == v.id || (k == "not-channel" && x.channel_id == v.channel_id), _ => false });
                    self.toast(&trs(if k == "not-channel" { "This channel won't be recommended" } else { "Got it. You'll see less like this" }));
                }
                "remove-hist" => {
                    let _ = engine::call_raw("removeFromHistory", json!({ "id": v.id }));
                    self.refresh_store(true);
                    self.drop_rows(|e| matches!(e, Entry::Video(x) if x.id == v.id));
                }
                "remove-list" => if let Some(Screen::Local(id)) = self.stack.last().cloned() { self.local_remove_one(id, v); },
                "move-up" | "move-down" => if let Some(Screen::Local(id)) = self.stack.last().cloned() {
                    self.local_move(&id, &v, if k == "move-up" { -1 } else { 1 });
                },
                _ => {}
            },
            Menu::AddTo(v) => {
                if k == "new" { self.ask(AskFor::NewPlaylist(Some(v), false), "New playlist", "", true, "Create", false); return; }
                let list = if k == "wl" { "wl".to_string() } else { k.trim_start_matches("pl:").to_string() };
                let on = !self.in_list(&list, &v.id);
                self.set_in_list(&list, &v, on);
                let name = self.local_title(&list);
                self.toast(&trs(if on { "Saved to {name}" } else { "Removed from {name}" }).replace("{name}", &name));
            }
            Menu::Channel(id, name) => match k {
                "open" => self.go(Screen::Channel { id, name, tab: String::new() }),
                "unsub" => {
                    let _ = engine::call_raw("subscribe", json!({ "id": id, "name": name, "thumb": "", "on": false }));
                    self.refresh_store(true);
                    self.drop_rows(|e| matches!(e, Entry::Channel(c) if c.id == id));
                }
                _ => {}
            },
            Menu::LocalList(_) => {}
            Menu::More => self.go_key(k),
            m @ (Menu::ListSort(_) | Menu::ListFit(_) | Menu::ListMore(_)) => self.local_menu(m, k),
        }
    }

    /// the list page drawn again (watched marks)
    fn redraw_rows(&mut self) {
        for (i, e) in self.entries.iter().enumerate() {
            if let (Entry::Video(v), Some(mut r)) = (e, self.items.row_data(i)) {
                r.progress = self.watched(&v.id);
                r.dim = self.dims(&v.id);
                r.seen = self.seen_to_end(&v.id);
                self.items.set_row_data(i, r);
            }
        }
    }

    pub(crate) fn drop_rows(&mut self, gone: impl Fn(&Entry) -> bool) {
        let mut i = 0;
        while i < self.entries.len() {
            if gone(&self.entries[i]) { self.entries.remove(i); if i < self.items.row_count() { self.items.remove(i); } } else { i += 1; }
        }
        if self.items.row_count() < AT_ONCE.min(self.entries.len()) { self.show_held(); }
    }

    // ------------------------------------------------------------------ the asking dialog
    pub fn ask(&mut self, f: AskFor, title: &str, text: &str, input: bool, ok: &str, danger: bool) {
        let a_win = self.w.clone_strong(); let a = a_win.global::<Ask>();
        a.set_title(tr(title));
        a.set_text(if text.is_empty() { "".into() } else { tr(text) });
        a.set_has_input(input);
        a.set_input("".into());
        a.set_ok(tr(ok));
        a.set_danger(danger);
        a.set_cancel("".into());
        a.set_open(true);
        self.ask_for = Some(f);
    }

    pub fn ask_done(&mut self, ok: bool) {
        let a_win = self.w.clone_strong(); let a = a_win.global::<Ask>();
        a.set_open(false);
        let Some(f) = self.ask_for.take() else { return };
        if !ok { if matches!(f, AskFor::Reminder) { self.go(Screen::Stats); } return; }
        let input = a.get_input().trim().to_string();
        match f {
            AskFor::NewPlaylist(v, music) => {
                if input.is_empty() { return; }
                let r = engine::call::<String>("newPlaylist", json!({ "title": input, "video": v, "music": music }));
                self.refresh_store(true);
                if r.is_ok() && v.is_some() { self.toast(&trs("Saved to {name}").replace("{name}", &input)); }
                if matches!(self.stack.last(), Some(Screen::Playlists | Screen::Library)) { let s = self.stack.last().cloned().unwrap(); self.show(s); }
            }
            AskFor::Rename(id) => {
                if input.is_empty() { return; }
                let _ = engine::call_raw("renamePlaylist", json!({ "id": id, "title": input }));
                self.refresh_store(true);
                self.w.global::<Lists>().set_title(input.into());
            }
            AskFor::DeletePlaylist(id) => {
                let _ = engine::call_raw("deletePlaylist", json!({ "id": id }));
                self.refresh_store(true);
                self.back();
            }
            AskFor::ClearHistory => {
                let _ = engine::call_raw("clearHistory", json!({}));
                self.refresh_store(true);
                if matches!(self.stack.last(), Some(Screen::History)) { self.show(Screen::History); }
            }
            AskFor::EraseAll => {
                let _ = engine::call_raw("eraseAll", json!({}));
                self.refresh_store(true);
                self.toast(&trs("Done"));
            }
            AskFor::ResetTaste => {
                let _ = engine::call_raw("resetTaste", json!({}));
                self.refresh_store(true);
                if matches!(self.stack.last(), Some(Screen::Learned)) { self.show(Screen::Learned); }
            }
            AskFor::ClearMusic => {
                let _ = engine::call_raw("clearMusic", json!({}));
                self.refresh_store(true);
            }
            AskFor::UnsubscribeAll => {
                let _ = engine::call_raw("unsubscribeAll", json!({}));
                self.refresh_store(true);
                self.show(Screen::ManageSubs);
            }
            AskFor::RemoveWatched(id) => { let vs = self.local_watched(&id); self.local_remove(&id, vs); }
            AskFor::RemoveAll(id) => { let vs = self.local_all(&id); self.local_remove(&id, vs); }
            AskFor::NewGroup => {
                if input.is_empty() { return; }
                let _ = engine::call_raw("newGroup", json!({ "name": input }));
                self.refresh_store(true);
                self.subs_group = input;
                self.show(Screen::Subs);
            }
            AskFor::Import => self.import_apply(),
            AskFor::Server => self.use_server(&input),
            AskFor::RoomCode => self.join_room(&input),
            AskFor::RoomName => self.name_me(&input),
            AskFor::Proxy => self.desk_set(json!({ "proxy": input })),
            AskFor::DropKept(id) => self.drop_kept(id),
            AskFor::Reminder => {}
        }
    }

    // ------------------------------------------------------------------ Settings
    pub fn show_settings(&mut self, cat: &str) {
        let p_win = self.w.clone_strong(); let p = p_win.global::<Prefs>();
        p.set_cats(model(prefs::CATS.iter().map(|c| PrefCat { key: c.key.into(), title: tr(c.title), sub: tr(c.sub), icon: icon(c.icon).into() }).collect()));
        if !cat.is_empty() { p.set_cat(cat.into()); }
        p.set_picking("".into());
        // what the rows need from outside Settings, read once as the page opens
        self.autostart = prefs::autostart_on();
        if self.device_region.is_empty() { self.device_region = prefs::device_region(); }
        let st = engine::call_raw("stats", json!({})).unwrap_or(json!({}));
        let d = &st["days"][prefs::today()];
        self.today_min = (d["video"].as_i64().unwrap_or(0) + d["music"].as_i64().unwrap_or(0)) / 60;
        self.fill_prefs();
    }

    pub fn fill_prefs(&mut self) {
        self.devices = crate::player::Player::audio_devices();
        let desk = self.ex.desk.clone();
        let ctx = prefs::Ctx {
            version: crate::VERSION, devices: &self.devices, autostart: self.autostart,
            today_min: self.today_min, device_region: self.device_region.clone(),
            desk: &desk, away: engine::away().map_or_else(String::new, |p| p.origin), user: self.ex.user.clone(),
        };
        self.pref_defs = prefs::all(&self.settings, &ctx);
        let p_win = self.w.clone_strong(); let p = p_win.global::<Prefs>();
        let q = p.get_query().to_lowercase();
        let cat = p.get_cat().to_string();
        p.set_cat_title(tr(prefs::cat_title(&cat)));
        p.set_cat_icon(icon(prefs::cat_icon(&cat)).into());
        // searching: every word has to be in the row; the group titles and notes only on their own page
        let words: Vec<&str> = q.split_whitespace().collect();
        let shown: Vec<&prefs::Def> = self.pref_defs.iter()
            .filter(|d| if words.is_empty() { d.cat == cat } else {
                !matches!(d.kind, prefs::Kind::Group | prefs::Kind::Note) && {
                    let hay = format!("{} {} {}", d.title, d.sub, d.key).to_lowercase();
                    words.iter().all(|w| hay.contains(w))
                }
            })
            .collect();
        // Material 3's segmented lists: the rows between two group titles are one card, its outer corners round
        let mut rows: Vec<PrefRow> = Vec::with_capacity(shown.len());
        for (i, d) in shown.iter().enumerate() {
            let (on, value) = prefs::value(d, &self.settings);
            let head = |j: usize| shown.get(j).map(|x| matches!(x.kind, prefs::Kind::Group)).unwrap_or(true);
            let is_head = matches!(d.kind, prefs::Kind::Group);
            let opts: Vec<PrefOption> = if d.seg {
                prefs::options(d, &self.settings).into_iter().enumerate()
                    .map(|(k, (label, lit))| PrefOption { key: k.to_string().into(), label: label.into(), on: lit, sub: "".into() }).collect()
            } else if let prefs::Kind::Keys = d.kind {
                d.keys.iter().map(|(k, v)| PrefOption { key: k.clone().into(), label: v.clone().into(), on: false, sub: "".into() }).collect()
            } else { vec![] };
            rows.push(PrefRow {
                key: d.key.clone().into(),
                kind: prefs::kind_name(d).into(),
                title: d.title.clone().into(),
                sub: d.sub.clone().into(),
                on,
                value: value.into(),
                hint: prefs::hint(d).into(),
                enabled: d.enabled,
                danger: d.danger,
                indent: d.indent,
                first: !is_head && (i == 0 || head(i - 1)),
                last: !is_head && head(i + 1),
                opts: model(opts),
            });
        }
        // the same rows: changed in place, so a switch keeps its animation and a text box its caret
        let cur = p.get_rows();
        let same = cur.row_count() == rows.len() && rows.iter().enumerate().all(|(i, r)| cur.row_data(i).map(|c| c.key == r.key).unwrap_or(false));
        if same {
            for (i, r) in rows.into_iter().enumerate() { cur.set_row_data(i, r); }
        } else {
            p.set_rows(model(rows));
        }
    }

    fn pref_def(&self, key: &str) -> Option<prefs::Def> {
        self.pref_defs.iter().find(|d| d.key == key).cloned()
    }

    fn pref_toggled(&mut self, key: &str, on: bool) {
        let Some(d) = self.pref_def(key) else { return };
        if !d.enabled { return; }
        if let prefs::Kind::Act { action } = d.kind {
            if action == "autostart" {
                if prefs::set_autostart(on) { self.autostart = on; } else { self.toast(&trs("Something went wrong")); }
            } else {
                // (the program's: it says how they stand once it has them)
                self.desk_set(json!({ action: on }));
            }
        } else if let Some(patch) = prefs::toggled(&d, on, &self.settings) {
            self.patch(patch);
        }
        self.fill_prefs();
    }

    fn pref_pick(&mut self, key: &str) {
        let Some(d) = self.pref_def(key) else { return };
        if !d.enabled { return; }
        match &d.kind {
            prefs::Kind::Choice { .. } | prefs::Kind::Sponsor { .. } => {
                let p_win = self.w.clone_strong(); let p = p_win.global::<Prefs>();
                p.set_picking_title(d.title.clone().into());
                p.set_picking_plain(false);
                p.set_options(model(prefs::options(&d, &self.settings).into_iter().enumerate()
                    .map(|(i, (l, on))| PrefOption { key: i.to_string().into(), label: l.into(), on, sub: "".into() }).collect()));
                p.set_picking(key.into());
            }
            prefs::Kind::Item { action } => self.pref_item(action),
            _ => {}
        }
    }

    fn pref_chose(&mut self, key: &str, opt: &str) {
        self.w.global::<Prefs>().set_picking("".into());
        // the dialogs Settings opens (Export, Google Takeout): an action, not a value
        if let Some(what) = key.strip_prefix("dlg:") {
            match what {
                "export" => self.export_file(opt),
                "takeout" => self.import_files(if opt == "folder" { Some("folder".into()) } else { Some(opt.to_string()) }),
                _ => {}
            }
            return;
        }
        let Some(d) = self.pref_def(key) else { return };
        let Some(i) = opt.parse::<usize>().ok() else { return };
        if let Some(patch) = prefs::chose(&d, i, &self.settings) { self.patch(patch); }
        self.fill_prefs();
    }

    fn pref_edited(&mut self, key: &str, text: &str) {
        let Some(d) = self.pref_def(key) else { return };
        if let Some(patch) = prefs::edited(&d, text) {
            // not filled again: the box being typed in keeps its caret
            self.patch(patch);
        }
    }

    /// a list of choices that each do something (Export's formats, Takeout's files)
    fn pref_dialog(&mut self, key: &str, title: &str, opts: Vec<(&str, String, String)>) {
        let p_win = self.w.clone_strong(); let p = p_win.global::<Prefs>();
        p.set_picking_title(tr(title));
        p.set_picking_plain(true);
        p.set_options(model(opts.into_iter().map(|(k, l, s)| PrefOption { key: k.into(), label: l.into(), on: false, sub: s.into() }).collect()));
        p.set_picking(format!("dlg:{key}").into());
    }

    pub(crate) fn pref_item(&mut self, a: &str) {
        match a {
            // as the Kotlin app: no question, then Done
            "clear-music" => { self.music.heard.forget(); let _ = engine::call_raw("clearMusic", json!({})); self.refresh_store(true); self.toast(&trs("Done")); }
            "equalizer" => self.w.global::<crate::Tone>().set_open(true),
            "music-window" => self.music_open(None),
            "music-shortcut" => bg(crate::shortcut::make, |u, r| match r {
                Ok(()) => u.toast(&trs(crate::shortcut::MADE)),
                Err(e) => { crate::bridge::note(&format!("shortcut: {e}")); u.toast(&trs("The shortcut couldn't be made")); }
            }),
            "interests" | "learned" => self.go(Screen::Learned),
            "stats" => self.go(Screen::Stats),
            "manage-subs" => self.go(Screen::ManageSubs),
            "clear-history" => self.ask(AskFor::ClearHistory, "Clear all watch history?", "Resume points are cleared too. This can't be undone.", false, "Clear", true),
            "erase" => self.ask(AskFor::EraseAll, "Erase everything?", "TubeHaus starts over as if it was just installed. Export a backup first if you may want it back. This can't be undone.", false, "Erase", true),
            "forget-speeds" => { self.patch(json!({ "channelSpeed": {} })); self.toast(&trs("Done")); self.fill_prefs(); }
            "perks" => crate::open_url("https://github.com/biolend83/tubehaus#your-benefits"),
            "import" => self.import_files(None),
            "takeout" => self.pref_dialog("takeout", "Import from Google Takeout", vec![
                ("folder", trs("Whole Takeout folder"), trs("Pick the Takeout folder: subscriptions, history and playlists in it all come in")),
                ("subs", trs("Subscriptions"), "subscriptions.csv".into()),
                ("history", trs("History"), "watch-history.html / .json".into()),
                ("playlist", trs("Playlists"), trs("One CSV per playlist; pick several")),
                ("liked", trs("Liked videos"), "Liked videos.csv".into()),
                ("later", trs("Watch later"), "Watch later.csv".into()),
                ("music", trs("YouTube Music library"), "music library songs.csv".into()),
            ]),
            "export" => self.pref_dialog("export", "Export", vec![
                ("tubehaus", trs("TubeHaus backup (everything)"), String::new()),
                ("invidious", trs("Invidious (subscriptions, history, playlists)"), String::new()),
                ("csv", trs("CSV subscriptions (YouTube / Google Takeout format)"), String::new()),
                ("opml", trs("OPML subscriptions (feed readers)"), String::new()),
            ]),
            "check-now" => self.check_updates(),
            "folder" => self.choose_folder(),
            "my-server" => self.server_sheet(),
            "proxy" => {
                self.ask(AskFor::Proxy, "Proxy", "Its address, such as socks5://127.0.0.1:1080. Empty: none.", true, "OK", false);
                let was = self.ex.desk["proxy"].as_str().unwrap_or("").to_owned();
                self.w.global::<Ask>().set_input(was.into());
            }
            "copy-log" => {
                let log = engine::call_raw("errorLog", json!({})).ok().and_then(|v| v.as_str().map(String::from)).unwrap_or_default();
                if log.is_empty() { self.toast(&trs("No errors so far")); }
                else { crate::copy_text(&format!("TubeHaus {} · desktop\n{log}", crate::VERSION)); self.toast(&trs("Copied")); }
            }
            "whats-new" => crate::open_url("https://github.com/biolend83/tubehaus/releases"),
            "github" => crate::open_url("https://github.com/biolend83/tubehaus"),
            "kofi" => crate::open_url("https://ko-fi.com/tubehaus"),
            "discord" => crate::open_url("https://discord.gg/GX88xUZMgm"),
            "version" => crate::open_url("https://github.com/biolend83/tubehaus"),
            _ => {}
        }
    }

    /// Settings → Export: the file in the format picked, saved where the user says
    fn export_file(&mut self, fmt: &str) {
        let Ok(v) = engine::call_raw("exportFile", json!({ "fmt": fmt })) else { self.toast(&trs("Something went wrong")); return };
        let name = v["name"].as_str().unwrap_or("tubehaus.json").to_string();
        let text = v["text"].as_str().unwrap_or("").to_string();
        let d = rfd::AsyncFileDialog::new().set_file_name(&name).set_parent(&self.w.window().window_handle());
        crate::extra::pick(d.save_file(), move |_, f| bg(move || std::fs::write(f.path(), text), |u, r| match r {
            Ok(()) => u.toast(&trs("Saved")),
            Err(e) => u.toast(&format!("{} {e}", trs("Couldn't save it:"))),
        }));
    }

    /// Settings → Import (and Google Takeout's files): read, asked about, then added
    fn import_files(&mut self, takeout: Option<String>) {
        let folder = takeout.as_deref() == Some("folder");
        let d = rfd::AsyncFileDialog::new().set_parent(&self.w.window().window_handle());
        let takeout = takeout.unwrap_or_default();
        if folder { crate::extra::pick(d.pick_folder(), move |u, f| u.import_from(vec![f.path().to_owned()], takeout)); }
        else {
            let d = d.add_filter("TubeHaus, Takeout, NewPipe, FreeTube, Invidious, OPML", &["json", "csv", "html", "xml", "opml", "db", "txt", "zip"]).add_filter("*", &["*"]);
            crate::extra::pick(d.pick_files(), move |u, all| u.import_from(all.into_iter().map(|f| f.path().to_owned()).collect(), takeout));
        }
    }

    /// The files picked (or everything a folder has), read and asked about.
    fn import_from(&mut self, picked: Vec<std::path::PathBuf>, takeout: String) {
        self.toast(&trs("Reading the files…"));
        bg(move || {
            let files: Vec<Value> = files_of(picked).iter().filter_map(|p| {
                if std::fs::metadata(p).ok()?.len() > 200_000_000 { return None; }
                let text = std::fs::read(p).ok()?;
                Some(json!({ "name": p.to_string_lossy(), "text": String::from_utf8_lossy(&text) }))
            }).collect();
            if files.is_empty() { return None; }
            engine::call_raw("importRead", json!({ "files": files, "takeout": takeout })).ok()
        }, |u, found| {
            let Some(f) = found else { u.toast(&trs("Couldn't find anything to import in this file")); return };
            let num = |k: &str| f[k].as_i64().unwrap_or(0);
            let mut lines: Vec<String> = Vec::new();
            if num("subs") > 0 { lines.push(format!("{}: {}", trs("Subscriptions"), num("subs"))); }
            if num("likes") > 0 { lines.push(format!("{}: {}", trs("Liked videos"), num("likes"))); }
            if num("wl") > 0 { lines.push(format!("{}: {}", trs("Watch later"), num("wl"))); }
            if num("hist") > 0 { lines.push(format!("{}: {}", trs("History"), trs("{n} videos").replace("{n}", &num("hist").to_string()))); }
            if num("lists") > 0 {
                let names: Vec<String> = f["listNames"].as_array().map(|a| a.iter().filter_map(|x| x.as_str()).map(|x| format!("“{x}”")).collect()).unwrap_or_default();
                lines.push(format!("{}: {} · {} ({}{})", trs("Playlists"), num("lists"), trs("{n} videos").replace("{n}", &num("listVideos").to_string()),
                    names.join(", "), if num("lists") > 3 { ", …" } else { "" }));
            }
            if num("songs") > 0 { lines.push(format!("{}: {}", trs("Songs"), num("songs"))); }
            if lines.is_empty() {
                u.toast(&trs(if f["notSubs"].as_bool().unwrap_or(false) { "This file is a list of videos, not subscriptions" } else { "Couldn't find anything to import in this file" }));
                return;
            }
            let from = f["from"].as_str().unwrap_or("").to_string();
            u.ask(AskFor::Import, "Import", &format!("{from}\n\n{}", lines.join("\n")), false, "Import", false);
        });
    }

    pub fn import_apply(&mut self) {
        let Ok(r) = engine::call_raw("importApply", json!({})) else { self.toast(&trs("Something went wrong")); return };
        let num = |k: &str| r[k].as_i64().unwrap_or(0);
        let mut t = trs("Imported from {f}: {s} subscriptions, {h} history, {p} playlists")
            .replace("{f}", r["format"].as_str().unwrap_or("")).replace("{s}", &num("subs").to_string())
            .replace("{h}", &num("hist").to_string()).replace("{p}", &num("playlists").to_string());
        if num("videos") > 0 { t += &format!(", {}", trs("{n} videos").replace("{n}", &num("videos").to_string())); }
        if num("songs") > 0 { t += &format!(", {}", trs("{n} songs").replace("{n}", &num("songs").to_string())); }
        self.toast(&t);
        self.refresh_store(true);
    }

    // ------------------------------------------------------------------ the mini player
    /// shown when a video plays and its page isn't in front
    pub fn update_mini(&mut self) {
        let m_win = self.w.clone_strong(); let m = m_win.global::<Mini>();
        let page = self.w.global::<Nav>().get_page();
        let playing = self.player.stream().is_some() && !self.player.state().ended;
        let shown = playing && page != "watch" && page != "shorts";
        if shown && !m.get_shown() { m.set_off_x(0.0); m.set_off_y(0.0); }
        m.set_shown(shown);
        m.set_details(self.settings["miniDetails"].as_bool().unwrap_or(true));
        m.set_docked(self.flag("miniDock"));
        let mw = self.settings["miniWidth"].as_i64().unwrap_or(0);
        if mw > 0 { m.set_card_width(mw as f32); }
        m.set_title(self.watch.video.title.clone().into());
        m.set_author(self.watch.video.author.clone().into());
        self.w.global::<crate::Watch>().set_is_song(crate::musicwin::sings(&self.watch.video));
    }

    pub fn open_mini(&mut self) {
        let id = self.watch.video.id.clone();
        if !id.is_empty() { self.go(Screen::Watch(id)); }
    }

    pub fn close_mini(&mut self) {
        self.left_watch();
        self.player.stop();
        self.watch.video = Video::default();
        self.update_mini();
    }
}

pub fn items_entries(items: Vec<Item>) -> Vec<Entry> {
    items.into_iter().filter_map(|i| match i {
        Item::Video(v) => Some(Entry::Video(v)),
        Item::Channel(c) => Some(Entry::Channel(c)),
        Item::Playlist(p) => Some(Entry::Playlist(p)),
        Item::Other => None,
    }).collect()
}

/// any of 0..n
pub fn some_number(n: usize) -> usize {
    let t = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map_or(7, |d| d.as_nanos() as u64);
    // (the clock's last digits alone go in steps)
    (t.wrapping_mul(0x9E37_79B9_7F4A_7C15) >> 32) as usize % n.max(1)
}

pub fn shuffle_vec<T>(v: &mut [T]) {
    // xorshift from the clock: enough to shuffle a queue
    let mut x = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_nanos() as u64).unwrap_or(7) | 1;
    for i in (1..v.len()).rev() {
        x ^= x << 13; x ^= x >> 7; x ^= x << 17;
        v.swap(i, (x % (i as u64 + 1)) as usize);
    }
}

pub fn wire(w: &AppWindow) {
    let l = w.global::<Lists>();
    l.on_open(|it| with(move |u| u.list_open(it)));
    l.on_open_channel(|it| {
        let (id, name) = (it.channel_id.to_string(), it.author.to_string());
        with(move |u| if !id.is_empty() { u.go(Screen::Channel { id, name, tab: String::new() }) })
    });
    l.on_menu(|it, x, y| {
        let id = it.id.to_string();
        let kind = it.kind.to_string();
        with(move |u| {
            if kind == "channel" {
                let name = u.entry_of(&id).and_then(|e| if let Entry::Channel(c) = e { Some(c.name) } else { None }).unwrap_or_default();
                u.popup(Menu::Channel(id, name), vec![opt("open", &trs("Go to channel"), "person"), opt("unsub", &trs("Unsubscribe"), "close")], x, y);
                return;
            }
            let v = match u.entry_of(&id) {
                Some(Entry::Video(v)) => Some(v),
                _ => u.shorts_entries.iter().find(|v| v.id == id).cloned().or_else(|| if u.resume_video.as_ref().map(|r| r.id == id).unwrap_or(false) { u.resume_video.clone() } else { None }),
            };
            if let Some(v) = v { u.video_menu(v, x, y); }
        })
    });
    let q = w.global::<crate::Quick>();
    q.on_later(|it, on| with(move |u| u.quick_later(it, on)));
    q.on_queue(|it| with(move |u| u.quick_queue(it)));
    l.on_chip(|k| { let k = k.to_string(); with(move |u| u.list_chip(&k)) });
    l.on_action(|k| { let k = k.to_string(); with(move |u| u.list_action(&k)) });
    l.on_load_more(|| with(|u| u.load_more()));
    l.on_subscribe(|| with(|u| u.subscribe_list()));
    l.on_retry(|| with(|u| { let s = u.stack.last().cloned().unwrap_or(Screen::Home); u.show(s); }));
    l.on_filtered(|f| {
        let f = f.to_string();
        with(move |u| {
            u.w.global::<Lists>().set_filter(f.into());
            // from the whole list again, then filtered
            let s = u.stack.last().cloned().unwrap_or(Screen::Home);
            let filter = u.w.global::<Lists>().get_filter();
            let es: Vec<Entry> = match &s {
                Screen::History => u.local_list("hist").into_iter().map(Entry::Video).collect(),
                Screen::Local(id) => { let id = id.clone(); u.local_fill(&id); return; }
                Screen::Playlists => { u.fill_playlist_tiles(); return; }
                Screen::ManageSubs => {
                    let f = filter.to_lowercase();
                    let mut subs: Vec<Channel> = u.lib["subs"].as_object().map(|m| m.iter().map(|(id, s)| Channel {
                        id: id.clone(), name: s["name"].as_str().unwrap_or("").into(), avatar: s["thumb"].as_str().unwrap_or("").into(), ..Default::default()
                    }).filter(|c| c.name.to_lowercase().contains(&f)).collect()).unwrap_or_default();
                    subs.sort_by(|a, b| a.name.to_lowercase().cmp(&b.name.to_lowercase()));
                    subs.into_iter().map(Entry::Channel).collect()
                }
                _ => return,
            };
            u.gen += 1;
            u.set_entries(es);
        })
    });
    // a channel
    l.on_about(|| with(|u| u.channel_about()));
    l.on_share(|| with(|u| { let link = u.channel_link(); u.share_link(&link); }));
    l.on_search_channel(|q| { let q = q.trim().to_string(); with(move |u| if !q.is_empty() { u.search_channel(q) }) });
    l.on_close_search(|| with(|u| { let s = u.stack.last().cloned().unwrap_or(Screen::Home); u.show(s); }));
    l.on_play_tab(|| with(|u| u.play_tab()));
    l.on_shelf(|i, what| { let what = what.to_string(); with(move |u| u.shelf_action(i.max(0) as usize, &what)) });
    l.on_shelf_open(|i, it| with(move |u| u.shelf_open(i.max(0) as usize, it)));
    l.on_post_open(|p| { let id = p.id.to_string(); with(move |u| u.post_open(&id)) });
    l.on_about_link(|url| { let url = url.to_string(); with(move |_| crate::open_url(&url)) });
    l.on_about_row(|k| { let k = k.to_string(); with(move |u| u.about_row(&k)) });
    l.on_hide_resume(|| with(|u| {
        if let Some(v) = u.resume_video.take() { u.patch(json!({ "resumeHidden": v.id })); }
        u.w.global::<Lists>().set_has_resume(false);
    }));

    let p = w.global::<Prefs>();
    p.on_open_cat(|k| { let k = k.to_string(); with(move |u| { u.w.global::<Prefs>().set_cat(k.into()); u.w.global::<Prefs>().set_query("".into()); u.fill_prefs(); }) });
    p.on_toggled(|k, on| { let k = k.to_string(); with(move |u| u.pref_toggled(&k, on)) });
    p.on_pick(|k| { let k = k.to_string(); with(move |u| u.pref_pick(&k)) });
    p.on_chose(|k, o| { let (k, o) = (k.to_string(), o.to_string()); with(move |u| u.pref_chose(&k, &o)) });
    p.on_edited(|k, t| { let (k, t) = (k.to_string(), t.to_string()); with(move |u| u.pref_edited(&k, &t)) });
    p.on_searched(|q| { let q = q.to_string(); with(move |u| { u.w.global::<Prefs>().set_query(q.into()); u.fill_prefs(); }) });
}

/// The files themselves; of a folder (a whole Google Takeout), those in it that may be read. Their paths tell which is which.
fn files_of(picked: Vec<std::path::PathBuf>) -> Vec<std::path::PathBuf> {
    let (mut dirs, mut out): (Vec<_>, Vec<_>) = picked.into_iter().partition(|p| p.is_dir());
    while let Some(d) = dirs.pop() {
        for e in std::fs::read_dir(&d).into_iter().flatten().flatten() {
            let p = e.path();
            if e.file_type().is_ok_and(|t| t.is_dir()) { dirs.push(p); }
            else if p.extension().and_then(|x| x.to_str()).is_some_and(|x| ["csv", "json", "html"].contains(&x.to_lowercase().as_str())) && out.len() < 2000 { out.push(p); }
        }
    }
    out
}
