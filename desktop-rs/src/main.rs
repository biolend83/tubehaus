//! TubeHaus for the desktop, in Rust: Slint screens, the shared Kotlin engine for YouTube, thplay for playing.
//! Engine calls block, so each runs on a worker thread and hands its answer back to the UI thread.

#![cfg_attr(all(windows, not(debug_assertions)), windows_subsystem = "windows")]

mod engine;
mod models;
mod player;
mod settings;
mod thumbs;

use std::cell::RefCell;
use std::rc::Rc;
use std::time::Duration;

use models::{ChannelPage, ChannelTab, Comment, Details, Item, Page, PlaylistPage, Stream};
use serde_json::{json, Value};
use slint::{ComponentHandle, Model, ModelRc, SharedString, VecModel};

slint::include_modules!();

/// where "Show more" goes for the results on screen
#[derive(Clone)]
enum More {
    Search(String),
    Browse(String),
}

/// what the UI thread keeps between callbacks
struct Ui {
    results: Rc<VecModel<Card>>,
    related: Rc<VecModel<Card>>,
    comments: Rc<VecModel<CommentRow>>,
    more: Option<More>,
    comments_next: Option<String>,
    /// the newest list and the newest video: answers to older ones are dropped
    list_gen: u64,
    open_gen: u64,
    suggest_gen: u64,
    player: player::Player,
    opts: player::Options,
    size: (i32, i32),
    /// the video on screen, its channel, and the ones before it (Back)
    current: Option<String>,
    channel_id: String,
    history: Vec<String>,
    /// the channel on screen and its tabs
    channel: Option<(String, Vec<ChannelTab>)>,
}

type Shared = Rc<RefCell<Ui>>;

thread_local! {
    static UI: RefCell<Option<Shared>> = const { RefCell::new(None) };
}

fn duration(sec: i64) -> String {
    if sec <= 0 { return String::new(); }
    let (h, m, s) = (sec / 3600, sec / 60 % 60, sec % 60);
    if h > 0 { format!("{h}:{m:02}:{s:02}") } else { format!("{m}:{s:02}") }
}

/// a position on the player's bar: "0:00" at the start
fn clock(sec: i64) -> String { if sec <= 0 { "0:00".into() } else { duration(sec) } }

fn joined(parts: &[&str]) -> SharedString {
    parts.iter().filter(|s| !s.is_empty()).copied().collect::<Vec<_>>().join(" · ").into()
}

/// a result as the screens show it, and where its picture comes from
fn card(i: &Item) -> (Card, String) {
    match i {
        Item::Video(v) => (Card {
            kind: "video".into(), id: v.id.as_str().into(), title: v.title.as_str().into(), sub: v.author.as_str().into(),
            meta: joined(&[&v.views_text, &v.published_text]),
            length: if v.live { "LIVE".into() } else { duration(v.length_sec).into() },
            thumb: Default::default(), round: false,
        }, v.thumb()),
        Item::Channel(c) => (Card {
            kind: "channel".into(), id: c.id.as_str().into(), title: c.name.as_str().into(), sub: c.subs_text.as_str().into(),
            meta: c.handle.as_str().into(), length: "".into(), thumb: Default::default(), round: true,
        }, thumbs::https(&c.avatar)),
        Item::Playlist(p) => (Card {
            kind: "playlist".into(), id: p.id.as_str().into(), title: p.title.as_str().into(), sub: p.author.as_str().into(),
            meta: p.count_text.as_str().into(), length: "".into(), thumb: Default::default(), round: false,
        }, thumbs::https(&p.thumb)),
    }
}

/// a picture for one row of a model, put in when it arrives if the row still holds the same thing
fn picture_for<T: Clone + 'static>(app: &App, url: String, row: usize, which: fn(&Ui) -> Rc<VecModel<T>>,
                                   same: fn(&T) -> SharedString, key: SharedString, put: fn(&mut T, slint::Image)) {
    let weak = app.as_weak();
    thumbs::load(url, move |px| {
        let _ = weak.upgrade_in_event_loop(move |_| {
            let Some(ui) = UI.with(|u| u.borrow().clone()) else { return };
            let m = which(&ui.borrow());
            if let Some(mut c) = m.row_data(row).filter(|c| same(c) == key) {
                put(&mut c, slint::Image::from_rgba8(px));
                m.set_row_data(row, c);
            }
        });
    });
}

fn fill(app: &App, model: &Rc<VecModel<Card>>, items: &[Item], which: fn(&Ui) -> Rc<VecModel<Card>>) {
    let start = model.row_count();
    for (n, it) in items.iter().enumerate() {
        let (c, url) = card(it);
        let id = c.id.clone();
        model.push(c);
        picture_for(app, url, start + n, which, |c| c.id.clone(), id, |c, i| c.thumb = i);
    }
}

fn fill_comments(app: &App, ui: &Shared, items: &[Comment]) {
    let model = ui.borrow().comments.clone();
    let start = model.row_count();
    for (n, c) in items.iter().enumerate() {
        let likes = if c.likes.is_empty() || c.likes == "0" { String::new() } else { format!("👍 {}", c.likes) };
        let author: SharedString = c.author.as_str().into();
        model.push(CommentRow {
            author: author.clone(), text: c.text.as_str().into(),
            meta: joined(&[&c.published, &likes]), avatar: Default::default(), pinned: c.pinned, creator: c.by_creator,
        });
        picture_for(app, thumbs::https(&c.avatar), start + n, |u| u.comments.clone(), |c| c.author.clone(), author, |c, i| c.avatar = i);
    }
}

/// runs [work] on a worker thread and [then] with its answer on the UI thread
fn background<T: Send + 'static>(app: &App, work: impl FnOnce() -> T + Send + 'static,
                                 then: impl FnOnce(&App, &Shared, T) + Send + 'static) {
    let weak = app.as_weak();
    std::thread::spawn(move || {
        let v = work();
        let _ = weak.upgrade_in_event_loop(move |app| {
            if let Some(ui) = UI.with(|u| u.borrow().clone()) { then(&app, &ui, v) }
        });
    });
}

fn translate(app: &App) {
    let w = app.global::<Words>();
    w.set_search(engine::tr("Search").into());
    w.set_settings(engine::tr("Settings").into());
    w.set_more(engine::tr("Show more").into());
    w.set_hdr(engine::tr("Play HDR videos").into());
    w.set_hdr_note(engine::tr("HDR is shown toned down to fit an ordinary screen").into());
    w.set_quality(engine::tr("Maximum quality").into());
    w.set_nothing(engine::tr("Nothing found").into());
    w.set_back(engine::tr("Back").into());
    w.set_comments(engine::tr("Comments").into());
    w.set_pinned(engine::tr("Pinned").into());
}

const HEIGHTS: [i32; 5] = [480, 720, 1080, 1440, 2160];

// ------------------------------------------------------------------ lists: search, channels, playlists

/// starts a new list on the home page; the number to check answers against
fn new_list(app: &App, ui: &Shared, kind: &str) -> u64 {
    let gen = {
        let mut u = ui.borrow_mut();
        u.list_gen += 1;
        u.results.clear();
        u.more = None;
        if kind != "channel" { u.channel = None; }
        u.list_gen
    };
    app.set_page("home".into());
    app.set_list_kind(kind.into());
    if kind != "channel" { app.set_list_tabs(ModelRc::default()); }
    app.set_results_more(false);
    app.set_loading(true);
    app.set_error("".into());
    app.set_suggestions(ModelRc::default());
    gen
}

fn show_page(app: &App, ui: &Shared, gen: u64, r: Result<Page<Item>, engine::EngineError>, more: fn(String) -> More) {
    if ui.borrow().list_gen != gen { return; }
    app.set_loading(false);
    match r {
        Ok(p) => {
            let model = ui.borrow().results.clone();
            fill(app, &model, &p.items, |u| u.results.clone());
            app.set_results_more(p.next.is_some());
            ui.borrow_mut().more = p.next.map(more);
        }
        Err(e) => app.set_error(e.text.into()),
    }
}

fn search(app: &App, ui: &Shared, q: String) {
    let gen = new_list(app, ui, "");
    background(app, move || engine::call::<Page<Item>>("search", json!({ "q": q })),
               move |app, ui, r| show_page(app, ui, gen, r, More::Search));
}

fn more(app: &App, ui: &Shared) {
    let Some(m) = ui.borrow_mut().more.take() else { return };
    let gen = ui.borrow().list_gen;
    app.set_loading(true);
    let (method, args, again): (&'static str, Value, fn(String) -> More) = match m {
        More::Search(t) => ("searchMore", json!({ "token": t }), More::Search),
        More::Browse(t) => ("browseMore", json!({ "token": t }), More::Browse),
    };
    background(app, move || engine::call::<Page<Item>>(method, args), move |app, ui, r| show_page(app, ui, gen, r, again));
}

fn channel(app: &App, ui: &Shared, id: String, params: Option<String>) {
    let same = ui.borrow().channel.as_ref().is_some_and(|(c, _)| *c == id);
    let gen = new_list(app, ui, "channel");
    if !same { app.set_list_tab(0); }
    let args = match &params { Some(p) => json!({ "id": id, "params": p }), None => json!({ "id": id }) };
    background(app, move || engine::call::<ChannelPage>("channel", args), move |app, ui, r| {
        if ui.borrow().list_gen != gen { return; }
        match r {
            Ok(c) => {
                app.set_list_title(c.name.as_str().into());
                app.set_list_sub(joined(&[&c.handle, &c.subs_text, &c.video_count_text]));
                if !same {
                    let tabs: Vec<SharedString> = c.tabs.iter().map(|t| SharedString::from(t.title.as_str())).collect();
                    app.set_list_tabs(ModelRc::from(Rc::new(VecModel::from(tabs))));
                    ui.borrow_mut().channel = Some((c.id.clone(), c.tabs.clone()));
                    app.set_list_avatar(Default::default());
                    app.set_list_banner(Default::default());
                    header_picture(app, thumbs::https(&c.avatar), |a, i| a.set_list_avatar(i));
                    header_picture(app, thumbs::https(&c.banner), |a, i| a.set_list_banner(i));
                }
                show_page(app, ui, gen, Ok(c.items), More::Browse);
            }
            Err(e) => show_page(app, ui, gen, Err(e), More::Browse),
        }
    });
}

fn playlist(app: &App, ui: &Shared, id: String) {
    let gen = new_list(app, ui, "playlist");
    background(app, move || engine::call::<PlaylistPage>("playlist", json!({ "id": id })), move |app, ui, r| {
        if ui.borrow().list_gen != gen { return; }
        match r {
            Ok(p) => {
                app.set_list_title(p.title.as_str().into());
                app.set_list_sub(joined(&[&p.author, &p.count_text]));
                show_page(app, ui, gen, Ok(p.items), More::Browse);
            }
            Err(e) => show_page(app, ui, gen, Err(e), More::Browse),
        }
    });
}

fn header_picture(app: &App, url: String, put: fn(&App, slint::Image)) {
    let weak = app.as_weak();
    thumbs::load(url, move |px| { let _ = weak.upgrade_in_event_loop(move |a| put(&a, slint::Image::from_rgba8(px))); });
}

// ------------------------------------------------------------------ watching

/// opens a video: its streams start playing as soon as they come, the page around it follows
fn watch(app: &App, ui: &Shared, id: String, remember: bool) {
    let gen = {
        let mut u = ui.borrow_mut();
        if remember && app.get_page() == "watch" {
            if let Some(prev) = u.current.take() { u.history.push(prev); }
        }
        u.current = Some(id.clone());
        u.open_gen += 1;
        u.player.stop();
        u.related.clear();
        u.comments.clear();
        u.comments_next = None;
        u.channel_id.clear();
        u.open_gen
    };
    app.set_page("watch".into());
    app.set_suggestions(ModelRc::default());
    for f in [App::set_video_title, App::set_video_author, App::set_video_meta, App::set_video_description,
              App::set_quality_now, App::set_error, App::set_comments_count, App::set_time] {
        f(app, "".into());
    }
    app.set_picture(Default::default());
    app.set_position(0.0);
    app.set_buffering(true);
    app.set_comments_more(false);
    {
        let id = id.clone();
        background(app, move || engine::call::<Stream>("stream", json!({ "id": id })), move |app, ui, r| {
            if ui.borrow().open_gen != gen { return; }
            match r {
                Ok(s) => {
                    if app.get_video_title().is_empty() { app.set_video_title(s.title.as_str().into()); }
                    if app.get_video_author().is_empty() { app.set_video_author(s.author.as_str().into()); }
                    if app.get_video_description().is_empty() { app.set_video_description(s.description.as_str().into()); }
                    let mut u = ui.borrow_mut();
                    if u.channel_id.is_empty() { u.channel_id = s.channel_id.clone(); }
                    let o = u.opts;
                    match u.player.load(&s, &o, 0) {
                        Ok(h) if h > 0 => app.set_quality_now(format!("{h}p").into()),
                        Ok(_) => {}
                        Err(e) => { app.set_buffering(false); app.set_error(e.into()) }
                    }
                }
                Err(e) => { app.set_buffering(false); app.set_error(e.text.into()); }
            }
        });
    }
    background(app, move || engine::call::<Details>("details", json!({ "id": id })), move |app, ui, r| {
        if ui.borrow().open_gen != gen { return; }
        let Ok(d) = r else { return };
        if !d.title.is_empty() { app.set_video_title(d.title.as_str().into()); }
        if !d.author.is_empty() { app.set_video_author(d.author.as_str().into()); }
        if !d.channel_id.is_empty() { ui.borrow_mut().channel_id = d.channel_id.clone(); }
        app.set_video_meta(joined(&[&d.views_text, &d.published_text, &d.likes_text]));
        if !d.description.is_empty() { app.set_video_description(d.description.as_str().into()); }
        app.set_comments_count(d.comments_count.as_str().into());
        let model = ui.borrow().related.clone();
        fill(app, &model, &d.related, |u| u.related.clone());
        ui.borrow_mut().comments_next = d.comments_token;
        more_comments(app, ui);
    });
}

fn more_comments(app: &App, ui: &Shared) {
    let token = ui.borrow_mut().comments_next.take();
    app.set_comments_more(false);
    let Some(token) = token else { return };
    let gen = ui.borrow().open_gen;
    background(app, move || engine::call::<Page<Comment>>("comments", json!({ "token": token })), move |app, ui, r| {
        if ui.borrow().open_gen != gen { return; }
        let Ok(p) = r else { return };
        fill_comments(app, ui, &p.items);
        app.set_comments_more(p.next.is_some());
        ui.borrow_mut().comments_next = p.next;
    });
}

// ------------------------------------------------------------------ the app

fn main() -> Result<(), slint::PlatformError> {
    let app = App::new()?;
    let set = settings::load();
    let lang = std::env::var("LANG").ok().and_then(|l| l.split(['.', '_']).next().map(String::from))
        .filter(|l| !l.is_empty() && l != "C").unwrap_or_else(|| "en".into());
    match engine::start(set.lang.as_deref().unwrap_or(&lang), set.region.as_deref().unwrap_or("US")) {
        Ok(()) => translate(&app),
        Err(e) => app.set_error(format!("TubeHaus engine: {e}").into()),
    }

    let ui: Shared = Rc::new(RefCell::new(Ui {
        results: Rc::new(VecModel::default()),
        related: Rc::new(VecModel::default()),
        comments: Rc::new(VecModel::default()),
        more: None,
        comments_next: None,
        list_gen: 0,
        open_gen: 0,
        suggest_gen: 0,
        player: player::Player::new(),
        opts: player::Options { max_height: set.max_height, hdr: set.hdr, ..Default::default() },
        size: (0, 0),
        current: None,
        channel_id: String::new(),
        history: Vec::new(),
        channel: None,
    }));
    UI.with(|u| *u.borrow_mut() = Some(ui.clone()));
    app.set_results(ModelRc::from(ui.borrow().results.clone()));
    app.set_related(ModelRc::from(ui.borrow().related.clone()));
    app.set_comments(ModelRc::from(ui.borrow().comments.clone()));
    app.set_hdr(set.hdr);
    app.set_max_height_index(HEIGHTS.iter().position(|h| *h == set.max_height).unwrap_or(2) as i32);

    // each callback gets the window back from a weak handle and the shared state from the UI thread
    macro_rules! on {
        ($name:ident, |$app:ident, $ui:ident $(, $arg:ident)*| $body:expr) => {{
            let weak = app.as_weak();
            app.$name(move |$($arg),*| {
                let (Some(a), Some(u)) = (weak.upgrade(), UI.with(|u| u.borrow().clone())) else { return Default::default() };
                let ($app, $ui) = (&a, &u);
                // kept in a statement so borrows made in it end before [u] does
                #[allow(clippy::let_unit_value)]
                let r = $body;
                r
            });
        }};
    }

    on!(on_search, |app, ui, q| {
        let q = q.trim().to_string();
        if !q.is_empty() { search(app, ui, q) }
    });
    on!(on_more, |app, ui| more(app, ui));
    on!(on_suggest, |app, ui, q| {
        let q = q.trim().to_string();
        let gen = { let mut u = ui.borrow_mut(); u.suggest_gen += 1; u.suggest_gen };
        if q.is_empty() { app.set_suggestions(ModelRc::default()); return; }
        // a short wait so each letter typed doesn't ask
        let weak = app.as_weak();
        slint::Timer::single_shot(Duration::from_millis(180), move || {
            let (Some(app), Some(ui)) = (weak.upgrade(), UI.with(|u| u.borrow().clone())) else { return };
            if ui.borrow().suggest_gen != gen { return; }
            background(&app, move || engine::call::<Vec<String>>("suggestions", json!({ "q": q })), move |app, ui, r| {
                if ui.borrow().suggest_gen != gen { return; }
                let list: Vec<SharedString> = r.unwrap_or_default().into_iter().take(8).map(Into::into).collect();
                app.set_suggestions(ModelRc::from(Rc::new(VecModel::from(list))));
            });
        });
    });
    on!(on_open, |app, ui, c| match c.kind.as_str() {
        "video" => watch(app, ui, c.id.to_string(), true),
        "channel" => channel(app, ui, c.id.to_string(), None),
        "playlist" => playlist(app, ui, c.id.to_string()),
        _ => {}
    });
    on!(on_open_channel, |app, ui| {
        let id = ui.borrow().channel_id.clone();
        if !id.is_empty() { ui.borrow_mut().player.stop(); channel(app, ui, id, None) }
    });
    on!(on_tab_picked, |app, ui, i| {
        let picked = ui.borrow().channel.as_ref().and_then(|(id, tabs)| tabs.get(i as usize).map(|t| (id.clone(), t.params.clone())));
        if let Some((id, params)) = picked {
            app.set_list_tab(i);
            channel(app, ui, id, Some(params));
        }
    });
    on!(on_back, |app, ui| {
        if app.get_page() == "watch" {
            ui.borrow_mut().player.stop();
            let prev = ui.borrow_mut().history.pop();
            if let Some(prev) = prev { watch(app, ui, prev, false); return; }
            ui.borrow_mut().current = None;
        }
        app.set_page("home".into());
    });
    on!(on_toggle, |_app, ui| ui.borrow_mut().player.toggle());
    on!(on_seek, |_app, ui, v| {
        let mut u = ui.borrow_mut();
        let len = u.player.state().len_ms;
        if len > 0 { u.player.seek((v as f64 * len as f64) as i64); }
    });
    on!(on_picture_size, |app, ui, w, h| {
        let scale = app.window().scale_factor();
        ui.borrow_mut().size = ((w * scale) as i32, (h * scale) as i32);
    });
    on!(on_more_comments, |app, ui| more_comments(app, ui));
    on!(on_hdr_changed, |_app, ui, on| {
        ui.borrow_mut().opts.hdr = on;
        settings::update(|s| s.hdr = on);
    });
    on!(on_height_changed, |_app, ui, i| {
        let h = HEIGHTS.get(i as usize).copied().unwrap_or(1080);
        ui.borrow_mut().opts.max_height = h;
        settings::update(|s| s.max_height = h);
    });

    // the picture, ~60 times a second while a video is open
    let timer = slint::Timer::default();
    {
        let weak = app.as_weak();
        timer.start(slint::TimerMode::Repeated, Duration::from_millis(16), move || {
            let (Some(app), Some(ui)) = (weak.upgrade(), UI.with(|u| u.borrow().clone())) else { return };
            if app.get_page() != "watch" { return; }
            let mut u = ui.borrow_mut();
            let (w, h) = u.size;
            if let Some(img) = u.player.frame(w, h) { app.set_picture(img); }
            let s = u.player.state();
            app.set_paused(s.paused);
            app.set_buffering(s.buffering);
            if s.len_ms > 0 {
                app.set_position((s.pos_ms as f64 / s.len_ms as f64) as f32);
                app.set_time(format!("{} / {}", clock(s.pos_ms / 1000), clock(s.len_ms / 1000)).into());
            }
        });
    }

    app.run()
}
