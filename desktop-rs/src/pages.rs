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
    Discover,
}

/// what a menu was opened for
#[derive(Clone, Debug)]
pub enum Menu {
    Video(Video),
    /// a playlist to add the video to
    AddTo(Video),
    Song(Song),
    Channel(String, String),
    LocalList(String),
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

pub const TAB_VIDEOS: &str = "EgZ2aWRlb3PyBgQKAjoA";
pub const TAB_SHORTS: &str = "EgZzaG9ydHPyBgUKA5oBAA%3D%3D";
pub const TAB_LIVE: &str = "EgdzdHJlYW1z8gYECgJ6AA%3D%3D";
pub const TAB_PLAYLISTS: &str = "EglwbGF5bGlzdHPyBgQKAkIA";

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
            title: v.title.clone().into(),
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
        }
    }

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
                if !self.flag("hideThumbs") { self.image(&v.thumb(), Img::Row(slot, i, v.id.clone(), false)); }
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

    /// what a list hides: watched videos, Shorts, blocked words (Settings → Feeds & focus)
    fn keep(&self, v: &Video, page: &str) -> bool {
        if self.flag("hideShorts") && v.short && page != "channel" { return false; }
        if self.flag("hideWatched") && matches!(page, "home" | "subs") && self.watched(&v.id) > 0.9 { return false; }
        let words: Vec<String> = self.settings["blockWords"].as_array().map(|a| a.iter().filter_map(|w| w.as_str()).map(|w| w.to_lowercase()).filter(|w| !w.is_empty()).collect()).unwrap_or_default();
        if !words.is_empty() {
            let t = format!("{} {}", v.title, v.author).to_lowercase();
            if words.iter().any(|w| t.contains(w.as_str())) { return false; }
        }
        true
    }

    /// adds rows to the list page
    pub fn add_entries(&mut self, es: Vec<Entry>) {
        let page = self.w.global::<Nav>().get_page().to_string();
        let have: std::collections::HashSet<String> = self.entries.iter().filter_map(|e| if let Entry::Video(v) = e { Some(v.id.clone()) } else { None }).collect();
        for e in es {
            if let Entry::Video(v) = &e {
                if !self.keep(v, &page) || have.contains(&v.id) && page != "history" { continue; }
            }
            let i = self.entries.len();
            self.items.push(self.entry_item(&e));
            self.entry_pictures(i, &e, Slot::List);
            self.entries.push(e);
        }
        self.apply_filter();
    }

    fn set_entries(&mut self, es: Vec<Entry>) {
        self.entries.clear();
        self.items.set_vec(vec![]);
        self.add_entries(es);
    }

    /// the Shorts row on Home and a channel
    fn set_shorts_row(&mut self, title: &str, vs: Vec<Video>) {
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
        let keep: Vec<(VideoItem, usize)> = self.entries.iter().enumerate()
            .filter(|(_, e)| match e { Entry::Video(v) => format!("{} {}", v.title, v.author).to_lowercase().contains(&f), _ => true })
            .map(|(i, e)| { let _ = i; (self.entry_item(e), i) }).collect();
        let entries: Vec<Entry> = keep.iter().map(|(_, i)| self.entries[*i].clone()).collect();
        self.entries = entries;
        self.items.set_vec(keep.into_iter().map(|(it, _)| it).collect::<Vec<_>>());
        for (i, e) in self.entries.clone().iter().enumerate() { self.entry_pictures(i, e, Slot::List); }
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
        l.set_has_avatar(false);
        l.set_can_sub(false);
        l.set_chips(model(vec![]));
        l.set_actions(model(vec![]));
        l.set_has_resume(false);
        l.set_grid(true);
        l.set_big_rows(false);
        l.set_loading(false);
        l.set_more(false);
        l.set_error("".into());
        l.set_empty("".into());
        l.set_has_filter(false);
        l.set_filter("".into());
        l.set_top(l.get_top() + 1);
        self.entries.clear();
        self.items.set_vec(vec![]);
        self.shorts_row.set_vec(vec![]);
        self.shorts_entries.clear();
        self.more = More::None;
        let gen = self.gen;

        match s {
            Screen::Home => {
                let mut chips = vec![chip("all", &trs("All"), self.home_tab == "all"), chip("discover", &trs("New to you"), self.home_tab == "discover")];
                for (k, _) in TOPICS { chips.push(chip(k, &trs(k), self.home_tab == *k)); }
                l.set_chips(model(chips));
                self.show_resume();
                if self.home_tab == "all" || self.home_tab == "discover" {
                    if !self.flag("hideShorts") {
                        bg(|| engine::call::<Vec<Video>>("shortsFeed", json!({ "n": 12 })).unwrap_or_default(), move |u, vs| {
                            if u.gen == gen && !vs.is_empty() { u.set_shorts_row(&trs("Shorts"), vs.into_iter().take(12).collect()); }
                        });
                    }
                    self.load_videos(if self.home_tab == "discover" { "discover" } else { "home" }, json!({ "n": 60 }), gen);
                    self.more = if self.home_tab == "discover" { More::Discover } else { More::Home };
                } else {
                    let id = TOPICS.iter().find(|t| t.0 == self.home_tab).map(|t| t.1).unwrap_or("");
                    self.load_channel(id.to_string(), None, gen, false);
                }
            }
            Screen::Topic(k) => {
                l.set_title(tr(&k));
                let id = TOPICS.iter().find(|t| t.0 == k).map(|t| t.1).unwrap_or("");
                self.load_channel(id.to_string(), None, gen, false);
            }
            Screen::Subs => {
                let groups: Vec<String> = self.lib["groups"].as_array().map(|a| a.iter().filter_map(|g| g["name"].as_str().map(String::from)).collect()).unwrap_or_default();
                if !groups.contains(&self.subs_group) { self.subs_group.clear(); }
                let mut chips = vec![chip("", &trs("All"), self.subs_group.is_empty())];
                for g in &groups { chips.push(chip(g, g, *g == self.subs_group)); }
                if groups.is_empty() || true { chips.push(ListChip { key: "+group".into(), label: tr("New group"), selected: false, icon: icon("add").into() }); }
                l.set_chips(model(chips));
                l.set_actions(model(vec![action("manage-subs", &trs("Manage"), "subscriptions"), action("refresh", &trs("Refresh"), "refresh")]));
                if self.lib["subs"].as_object().map(|m| m.is_empty()).unwrap_or(true) {
                    l.set_empty(tr("Subscribe to channels to see their new videos here"));
                    return;
                }
                if let Ok(vs) = engine::call::<Vec<Video>>("subsCached", json!({})) {
                    let es = self.subs_entries(vs);
                    self.set_entries(es);
                }
                self.load_subs(false, gen);
            }
            Screen::Search(q) => {
                l.set_title(q.clone().into());
                let f = self.search_filter.clone();
                l.set_chips(model(vec![
                    chip("", &trs("All"), f.is_empty()), chip("VIDEOS", &trs("Videos"), f == "VIDEOS"),
                    chip("SHORT", &trs("Under 4 minutes"), f == "SHORT"),
                    chip("CHANNELS", &trs("Channels"), f == "CHANNELS"), chip("PLAYLISTS", &trs("Playlists"), f == "PLAYLISTS"),
                ]));
                l.set_grid(self.flag("searchGrid"));
                l.set_big_rows(true);
                l.set_loading(true);
                let mut args = json!({ "q": q });
                if !f.is_empty() { args["filter"] = json!(f); }
                bg(move || engine::call::<Page<Item>>("search", args), move |u, r| u.got_page(gen, r.map_err(|e| e.text), More::Search));
            }
            Screen::Channel { id, name, tab } => {
                l.set_title(name.clone().into());
                l.set_has_avatar(true);
                l.set_can_sub(true);
                l.set_subbed(self.lib["subs"][&id].is_object());
                let tab = if tab.is_empty() { TAB_VIDEOS.to_string() } else { tab };
                l.set_chips(model(vec![
                    chip(TAB_VIDEOS, &trs("Videos"), tab == TAB_VIDEOS), chip(TAB_SHORTS, &trs("Shorts"), tab == TAB_SHORTS),
                    chip(TAB_LIVE, &trs("Live"), tab == TAB_LIVE), chip(TAB_PLAYLISTS, &trs("Playlists"), tab == TAB_PLAYLISTS),
                ]));
                self.load_channel(id, Some(tab), gen, true);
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
            Screen::Local(id) => {
                l.set_title(self.local_title(&id).into());
                l.set_grid(false);
                l.set_has_filter(true);
                let vs = self.local_list(&id);
                l.set_subtitle(trs("{n} videos").replace("{n}", &vs.len().to_string()).into());
                let mut acts = vec![action("play", &trs("Play all"), "play-arrow-fill"), action("shuffle", &trs("Shuffle"), "shuffle")];
                if id != "wl" && id != "likes" {
                    acts.push(action("rename", &trs("Rename"), "edit"));
                    acts.push(action("delete", &trs("Delete playlist"), "delete"));
                }
                l.set_actions(model(acts));
                if vs.is_empty() {
                    l.set_empty(tr(match id.as_str() { "wl" => "Videos you save for later show up here", "likes" => "Videos you like show up here", _ => "This playlist is empty" }));
                }
                self.set_entries(vs.into_iter().map(Entry::Video).collect());
            }
            Screen::History => {
                l.set_title(tr("History"));
                l.set_grid(false);
                l.set_has_filter(true);
                l.set_actions(model(vec![action("clear-history", &trs("Clear all watch history"), "delete")]));
                let vs = self.local_list("hist");
                if vs.is_empty() { l.set_empty(tr(if self.flag("historyOff") { "Watch history is off" } else { "Videos you watch show up here" })); }
                self.set_entries(vs.into_iter().map(Entry::Video).collect());
            }
            Screen::Playlists => {
                l.set_title(tr("Playlists"));
                l.set_actions(model(vec![action("new-playlist", &trs("New playlist"), "add")]));
                let mut es = vec![Entry::Local("wl".into(), trs("Watch later")), Entry::Local("likes".into(), trs("Liked videos"))];
                let mut pls: Vec<(String, String, i64)> = self.lib["playlists"].as_object().map(|m| m.iter().map(|(k, p)| (
                    k.clone(), p["title"].as_str().unwrap_or("").to_string(), p["updated"].as_i64().unwrap_or(0),
                )).collect()).unwrap_or_default();
                pls.sort_by(|a, b| b.2.cmp(&a.2));
                es.extend(pls.into_iter().map(|(k, t, _)| Entry::Local(k, t)));
                self.set_entries(es);
            }
            Screen::Library => {
                l.set_title(tr("You"));
                l.set_grid(false);
                let mut es = Vec::new();
                for (key, title) in [("hist", "History"), ("wl", "Watch later"), ("likes", "Liked videos")] {
                    let vs = self.local_list(key);
                    if vs.is_empty() { continue; }
                    es.push(Entry::Heading(trs(title), if key == "hist" { "history".into() } else { key.into() }));
                    es.extend(vs.into_iter().take(6).map(Entry::Video));
                }
                let pls: Vec<(String, String)> = self.lib["playlists"].as_object().map(|m| m.iter().map(|(k, p)| (k.clone(), p["title"].as_str().unwrap_or("").to_string())).collect()).unwrap_or_default();
                if !pls.is_empty() {
                    es.push(Entry::Heading(trs("Playlists"), "playlists".into()));
                    es.extend(pls.into_iter().map(|(k, t)| Entry::Local(k, t)));
                }
                if es.is_empty() { l.set_empty(tr("Videos you watch, like and save show up here")); }
                self.set_entries(es);
            }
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
                l.set_title(tr("What TubeHaus learned"));
                l.set_grid(false);
                l.set_actions(model(vec![action("reset-taste", &trs("Forget all of it"), "delete")]));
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

    /// Home's "Continue watching" card: the last video stopped in the middle
    fn show_resume(&mut self) {
        let l_win = self.w.clone_strong(); let l = l_win.global::<Lists>();
        if !self.flag("continueHome") { return; }
        let hidden = self.settings["resumeHidden"].as_str().unwrap_or("").to_string();
        let hist = self.local_list("hist");
        let Some(v) = hist.into_iter().take(10).find(|v| {
            let p = &self.lib["pos"][&v.id];
            let (s, len) = (p[0].as_f64().unwrap_or(0.0), p[1].as_f64().unwrap_or(0.0));
            v.id != hidden && !v.live && s > 30.0 && len > 0.0 && s < len * 0.95
        }) else { return };
        let mut it = self.video_item(&v);
        let p = &self.lib["pos"][&v.id];
        let left = p[1].as_i64().unwrap_or(0) - p[0].as_i64().unwrap_or(0);
        it.details = trs("{t} left").replace("{t}", &dur(left)).into();
        l.set_resume(it);
        l.set_has_resume(true);
        self.image(&v.thumb(), Img::Resume);
        self.resume_video = Some(v);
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
        vs.into_iter().filter(|v| group.is_empty() || group.contains(&v.channel_id)).map(Entry::Video).collect()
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
                    u.set_entries(es);
                    if u.entries.is_empty() { l.set_empty(tr("No new videos")); }
                }
                Err(e) => if u.entries.is_empty() { l.set_error(e.text.into()) },
            }
        });
    }

    /// a channel's tab, or a topic's page (no tab: the channel's own home)
    fn load_channel(&mut self, id: String, tab: Option<String>, gen: u64, head: bool) {
        let l_win = self.w.clone_strong(); let l = l_win.global::<Lists>();
        l.set_loading(true);
        let is_shorts = tab.as_deref() == Some(TAB_SHORTS);
        let args = json!({ "id": id, "params": tab });
        bg(move || engine::call::<ChannelPage>("channel", args), move |u, r| {
            if u.gen != gen { return; }
            let l_win = u.w.clone_strong(); let l = l_win.global::<Lists>();
            l.set_loading(false);
            match r {
                Ok(p) => {
                    if head {
                        l.set_title(p.name.clone().into());
                        let mut sub = vec![];
                        if !p.handle.is_empty() { sub.push(p.handle.clone()); }
                        if !p.subs_text.is_empty() { sub.push(p.subs_text.clone()); }
                        if !p.video_count_text.is_empty() { sub.push(p.video_count_text.clone()); }
                        l.set_subtitle(sub.join(" · ").into());
                        l.set_info(p.description.lines().next().unwrap_or("").to_string().into());
                        u.image(&p.banner, Img::Banner);
                        u.image(&p.avatar, Img::ListAvatar);
                        u.watch.channel_thumb = p.avatar.clone();
                    }
                    u.more = p.items.next.clone().map(More::Browse).unwrap_or(More::None);
                    l.set_more(p.items.next.is_some());
                    let mut es = items_entries(p.items.items);
                    if is_shorts {
                        for e in es.iter_mut() { if let Entry::Video(v) = e { v.short = true; } }
                    }
                    u.set_entries(es);
                    if u.entries.is_empty() { l.set_empty(tr("This channel has nothing here")); }
                }
                Err(e) => l.set_error(e.text.into()),
            }
        });
    }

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
        if l.get_loading() || !l.get_more() { return; }
        let gen = self.gen;
        let skip: Vec<String> = self.entries.iter().filter_map(|e| if let Entry::Video(v) = e { Some(v.id.clone()) } else { None }).collect();
        match self.more.clone() {
            More::None => l.set_more(false),
            More::Home => self.load_videos("home", json!({ "n": 40, "skip": skip }), gen),
            More::Discover => self.load_videos("discover", json!({ "n": 40, "skip": skip }), gen),
            More::Search(t) => {
                l.set_loading(true);
                bg(move || engine::call::<Page<Item>>("searchMore", json!({ "token": t })), move |u, r| u.got_page(gen, r.map_err(|e| e.text), More::Search));
            }
            More::Browse(t) => {
                l.set_loading(true);
                bg(move || engine::call::<Page<Item>>("browseMore", json!({ "token": t })), move |u, r| u.got_page(gen, r.map_err(|e| e.text), More::Browse));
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
        for (title, map, named) in [("Channels you watched most", ch, true), ("Artists you listened to most", art, false)] {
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
    fn entry_of(&self, id: &str) -> Option<Entry> {
        self.entries.iter().find(|e| match e {
            Entry::Video(v) => v.id == id, Entry::Channel(c) => c.id == id, Entry::Playlist(p) => p.id == id,
            Entry::Local(k, _) => k == id, Entry::Heading(_, k) | Entry::Text(_, k) => k == id,
        }).cloned()
    }

    fn list_open(&mut self, it: VideoItem) {
        let id = it.id.to_string();
        if it.kind == "short" {
            if let Some(i) = self.shorts_entries.iter().position(|v| v.id == id) {
                let vs = self.shorts_entries.clone();
                self.shorts.list = vs;
                self.shorts.at = i;
                self.shorts.started_with = true;
                self.go(Screen::Shorts);
                return;
            }
        }
        match self.entry_of(&id) {
            Some(Entry::Video(v)) => {
                if v.short {
                    let list: Vec<Video> = self.entries.iter().filter_map(|e| if let Entry::Video(x) = e { if x.short { Some(x.clone()) } else { None } } else { None }).collect();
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

    fn play_list(&mut self, shuffle: bool) {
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
        match k {
            "play" => self.play_list(false),
            "shuffle" => self.play_list(true),
            "manage-subs" => self.go(Screen::ManageSubs),
            "refresh" => { let gen = self.gen; self.load_subs(true, gen); }
            "clear-history" => self.ask(AskFor::ClearHistory, "Clear all watch history?", "This can't be undone.", false, "Clear", true),
            "new-playlist" => self.ask(AskFor::NewPlaylist(None, false), "New playlist", "", true, "Create", false),
            "unsub-all" => self.ask(AskFor::UnsubscribeAll, "Unsubscribe from all channels?", "This can't be undone.", false, "Unsubscribe", true),
            "reset-taste" => self.ask(AskFor::ResetTaste, "Forget what TubeHaus learned?", "Home starts over from what you watch next.", false, "Forget", true),
            "rename" => if let Some(Screen::Local(id)) = page {
                let t = self.local_title(&id);
                self.ask(AskFor::Rename(id), "Rename playlist", "", true, "Save", false);
                self.w.global::<Ask>().set_input(t.into());
            },
            "delete" => if let Some(Screen::Local(id)) = page {
                self.ask(AskFor::DeletePlaylist(id), "Delete playlist?", "This can't be undone.", false, "Delete", true);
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
            Some(Screen::Home) => { self.home_tab = k.to_string(); self.show(Screen::Home); }
            Some(Screen::Subs) => {
                if k == "+group" { self.ask(AskFor::NewGroup, "New group", "", true, "Create", false); return; }
                self.subs_group = k.to_string();
                self.show(Screen::Subs);
            }
            Some(Screen::Search(q)) => { self.search_filter = k.to_string(); self.show(Screen::Search(q)); }
            Some(Screen::Channel { id, name, .. }) => {
                let title = self.w.global::<Lists>().get_title().to_string();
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
        let page = self.stack.last().cloned();
        let in_wl = self.in_list("wl", &v.id);
        let mut items = vec![
            opt("wl", &trs(if in_wl { "Remove from Watch later" } else { "Save to Watch later" }), "watch-later"),
            opt("add", &trs("Save to playlist"), "playlist-play"),
            opt("share", &trs("Copy link"), "share"),
        ];
        if !v.channel_id.is_empty() { items.push(opt("channel", &trs("Go to channel"), "person")); }
        let w = self.watched(&v.id);
        items.push(opt("watched", &trs(if w > 0.9 { "Mark as unwatched" } else { "Mark as watched" }), "check"));
        if matches!(page, Some(Screen::Home)) {
            items.push(opt("not-interested", &trs("Not interested"), "close"));
            items.push(opt("not-channel", &trs("Don't recommend channel"), "close"));
        }
        if matches!(page, Some(Screen::History)) { items.push(opt("remove-hist", &trs("Remove from watch history"), "delete")); }
        if let Some(Screen::Local(id)) = &page { if id != "wl" { items.push(opt("remove-list", &trs("Remove from this list"), "delete")); } }
        self.popup(Menu::Video(v), items, x, y);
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
                    self.toast(&trs("You won't see this again"));
                }
                "remove-hist" => {
                    let _ = engine::call_raw("removeFromHistory", json!({ "id": v.id }));
                    self.refresh_store(true);
                    self.drop_rows(|e| matches!(e, Entry::Video(x) if x.id == v.id));
                }
                "remove-list" => if let Some(Screen::Local(id)) = self.stack.last().cloned() {
                    self.set_in_list(&id, &v, false);
                    self.drop_rows(|e| matches!(e, Entry::Video(x) if x.id == v.id));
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
            Menu::Song(s) => self.song_menu_chose(s, k),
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
        }
    }

    /// the list page drawn again (watched marks)
    fn redraw_rows(&mut self) {
        for (i, e) in self.entries.iter().enumerate() {
            if let (Entry::Video(v), Some(mut r)) = (e, self.items.row_data(i)) {
                r.progress = self.watched(&v.id);
                self.items.set_row_data(i, r);
            }
        }
    }

    fn drop_rows(&mut self, gone: impl Fn(&Entry) -> bool) {
        let mut i = 0;
        while i < self.entries.len() {
            if gone(&self.entries[i]) { self.entries.remove(i); self.items.remove(i); } else { i += 1; }
        }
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
        a.set_open(true);
        self.ask_for = Some(f);
    }

    pub fn ask_done(&mut self, ok: bool) {
        let a_win = self.w.clone_strong(); let a = a_win.global::<Ask>();
        a.set_open(false);
        let Some(f) = self.ask_for.take() else { return };
        if !ok { return; }
        let input = a.get_input().trim().to_string();
        match f {
            AskFor::NewPlaylist(v, music) => {
                if input.is_empty() { return; }
                let r = engine::call::<String>("newPlaylist", json!({ "title": input, "video": v, "music": music }));
                self.refresh_store(true);
                if r.is_ok() && v.is_some() { self.toast(&trs("Saved to {name}").replace("{name}", &input)); }
                if matches!(self.stack.last(), Some(Screen::Playlists | Screen::MusicLib)) { let s = self.stack.last().cloned().unwrap(); self.show(s); }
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
                self.toast(&trs("Watch history cleared"));
            }
            AskFor::EraseAll => {
                let _ = engine::call_raw("eraseAll", json!({}));
                self.refresh_store(true);
                self.toast(&trs("Everything erased"));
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
            AskFor::NewGroup => {
                if input.is_empty() { return; }
                let _ = engine::call_raw("newGroup", json!({ "name": input }));
                self.refresh_store(true);
                self.subs_group = input;
                self.show(Screen::Subs);
            }
        }
    }

    // ------------------------------------------------------------------ Settings
    pub fn show_settings(&mut self, cat: &str) {
        let p_win = self.w.clone_strong(); let p = p_win.global::<Prefs>();
        p.set_cats(model(prefs::CATS.iter().map(|c| PrefCat { key: c.key.into(), title: tr(c.title), sub: tr(c.sub), icon: icon(c.icon).into() }).collect()));
        if !cat.is_empty() { p.set_cat(cat.into()); }
        p.set_picking("".into());
        self.fill_prefs();
    }

    pub fn fill_prefs(&mut self) {
        self.devices = crate::player::Player::audio_devices();
        self.pref_defs = prefs::all(&self.settings, crate::VERSION, &self.devices);
        let p_win = self.w.clone_strong(); let p = p_win.global::<Prefs>();
        let q = p.get_query().to_lowercase();
        let cat = p.get_cat().to_string();
        let rows: Vec<PrefRow> = self.pref_defs.iter()
            .filter(|d| if q.is_empty() { d.cat == cat } else { d.title.to_lowercase().contains(&q) || d.sub.to_lowercase().contains(&q) })
            .map(|d| {
                let (on, value) = prefs::value(d, &self.settings);
                PrefRow {
                    key: d.key.clone().into(),
                    kind: match &d.kind {
                        prefs::Kind::Toggle { .. } => "toggle",
                        prefs::Kind::Choice { .. } if d.seg => "seg",
                        prefs::Kind::Choice { .. } => "choice",
                        prefs::Kind::Item { .. } => "item",
                        prefs::Kind::Note => "note",
                    }.into(),
                    title: d.title.clone().into(),
                    sub: d.sub.clone().into(),
                    on,
                    value: value.into(),
                    enabled: d.enabled,
                    danger: d.danger,
                }
            }).collect();
        p.set_rows(model(rows));
    }

    fn pref_toggled(&mut self, key: &str, on: bool) {
        let Some(d) = self.pref_defs.iter().find(|d| d.key == key).cloned() else { return };
        if let Some(patch) = prefs::toggled(&d, on) { self.patch(patch); }
        self.fill_prefs();
    }

    fn pref_pick(&mut self, key: &str) {
        let Some(d) = self.pref_defs.iter().find(|d| d.key == key).cloned() else { return };
        match &d.kind {
            prefs::Kind::Choice { field, opts } => {
                let cur = &self.settings[*field];
                let p_win = self.w.clone_strong(); let p = p_win.global::<Prefs>();
                p.set_picking_title(d.title.clone().into());
                p.set_options(model(opts.iter().enumerate().map(|(i, (v, l))| PrefOption { key: i.to_string().into(), label: l.clone().into(), on: prefs::same(v, cur) }).collect()));
                p.set_picking(key.into());
            }
            prefs::Kind::Item { action } => self.pref_item(action),
            _ => {}
        }
    }

    fn pref_chose(&mut self, key: &str, opt: &str) {
        self.w.global::<Prefs>().set_picking("".into());
        let Some(d) = self.pref_defs.iter().find(|d| d.key == key).cloned() else { return };
        let prefs::Kind::Choice { field, opts } = &d.kind else { return };
        let Some((v, _)) = opt.parse::<usize>().ok().and_then(|i| opts.get(i)) else { return };
        let mut m = serde_json::Map::new();
        m.insert(field.to_string(), v.clone());
        self.patch(Value::Object(m));
        self.fill_prefs();
    }

    fn pref_item(&mut self, a: &str) {
        match a {
            "clear-music" => self.ask(AskFor::ClearMusic, "Clear the music tab's memory?", "Songs played, searches, albums and artists opened.", false, "Clear", true),
            "interests" | "learned" => self.go(Screen::Learned),
            "stats" => self.go(Screen::Stats),
            "manage-subs" => self.go(Screen::ManageSubs),
            "clear-history" => self.ask(AskFor::ClearHistory, "Clear all watch history?", "This can't be undone.", false, "Clear", true),
            "erase" => self.ask(AskFor::EraseAll, "Erase everything?", "Your subscriptions, history, playlists and what TubeHaus learned. This can't be undone.", false, "Erase", true),
            "github" => crate::open_url("https://github.com/biolend83/tubehaus"),
            "kofi" => crate::open_url("https://ko-fi.com/tubehaus"),
            "discord" => crate::open_url("https://discord.gg/GX88xUZMgm"),
            "version" => crate::open_url("https://github.com/biolend83/tubehaus/releases"),
            _ => {}
        }
    }

    // ------------------------------------------------------------------ the mini player
    /// shown when a video or a song plays and its page isn't in front
    pub fn update_mini(&mut self) {
        let m_win = self.w.clone_strong(); let m = m_win.global::<Mini>();
        let page = self.w.global::<Nav>().get_page();
        let playing = self.player.stream().is_some() && !self.player.state().ended;
        let song = self.music.now.is_some() && self.music.playing_song;
        self.w.global::<Nav>().set_playing_song(song);
        let shown = playing && page != "watch" && page != "shorts" && !(song && page == "now-playing");
        m.set_shown(shown);
        m.set_song(song);
        if song {
            if let Some(s) = &self.music.now { m.set_title(s.title.clone().into()); m.set_author(s.artist.clone().into()); }
        } else {
            m.set_title(self.watch.video.title.clone().into());
            m.set_author(self.watch.video.author.clone().into());
        }
    }

    pub fn open_mini(&mut self) {
        if self.music.playing_song { self.go(Screen::NowPlaying); return; }
        let id = self.watch.video.id.clone();
        if !id.is_empty() { self.go(Screen::Watch(id)); }
    }

    pub fn close_mini(&mut self) {
        self.left_watch();
        self.player.stop();
        self.music.playing_song = false;
        self.music.now = None;
        self.w.global::<Music>().set_has_now(false);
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

pub fn shuffle_vec<T>(v: &mut [T]) {
    // xorshift from the clock: enough to shuffle a queue
    let mut x = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_nanos() as u64).unwrap_or(7) | 1;
    for i in (1..v.len()).rev() {
        x ^= x << 13; x ^= x >> 7; x ^= x << 17;
        v.swap(i, (x % (i as u64 + 1)) as usize);
    }
}

use crate::Music;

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
                Screen::Local(id) => u.local_list(id).into_iter().map(Entry::Video).collect(),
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
    l.on_hide_resume(|| with(|u| {
        if let Some(v) = u.resume_video.take() { u.patch(json!({ "resumeHidden": v.id })); }
        u.w.global::<Lists>().set_has_resume(false);
    }));

    let p = w.global::<Prefs>();
    p.on_open_cat(|k| { let k = k.to_string(); with(move |u| { u.w.global::<Prefs>().set_cat(k.into()); u.w.global::<Prefs>().set_query("".into()); u.fill_prefs(); }) });
    p.on_toggled(|k, on| { let k = k.to_string(); with(move |u| u.pref_toggled(&k, on)) });
    p.on_pick(|k| { let k = k.to_string(); with(move |u| u.pref_pick(&k)) });
    p.on_chose(|k, o| { let (k, o) = (k.to_string(), o.to_string()); with(move |u| u.pref_chose(&k, &o)) });
    p.on_searched(|q| { let q = q.to_string(); with(move |u| { u.w.global::<Prefs>().set_query(q.into()); u.fill_prefs(); }) });
}
