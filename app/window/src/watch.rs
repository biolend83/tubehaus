//! The watch page and Shorts, after WatchScreen.kt, Playback.kt and ShortsScreen.kt: the video opened with the
//! settings' quality and codec where it was left, its details, comments and related videos, captions,
//! SponsorBlock, the storyboard over the seek bar, the queue of a playlist, up next; and what was watched goes
//! to the history, the watch time and what Home learns.

use std::collections::HashSet;
use std::sync::Arc;
use std::time::{Duration, Instant};

use serde_json::{json, Value};
use slint::{ComponentHandle, Image, Model, ModelRc, VecModel};

use crate::models::*;
use crate::pages::{shuffle_vec, AskFor};
use crate::prefs;
use crate::player::{Fit, Frame, Open, Sound, State};
pub static MORE_CALLS: std::sync::atomic::AtomicUsize = std::sync::atomic::AtomicUsize::new(0);
use crate::{bg, dur, engine, tr, trs, with, AppWindow, Img, Screen, Slot, Ui};
use crate::{Chapter as UiChapter, CommentItem, ListChipW, MenuOption, Nav, Player, Shorts, Watch};

#[derive(Default)]
pub struct WatchState {
    pub video: Video,
    pub stream: Option<Arc<Stream>>,
    pub details: Option<Details>,
    pub channel_thumb: String,
    pub queue: Vec<Video>,
    pub queue_title: String,
    pub queue_at: usize,
    pub shuffle: bool,
    pub loop_list: bool,
    pub related: Vec<Video>,
    pub related_next: Option<String>,
    pub comments: Vec<Comment>,
    pub comments_next: Option<String>,
    /// an open thread's next page of replies, held while the watch page is away (the mini player playing); for this video only
    pub replies_wait: Option<(u64, String, String)>,
    pub sorts: Vec<Pair>,
    /// SponsorBlock: start, end, category
    pub sponsor: Vec<(i64, i64, String)>,
    pub skipped: HashSet<i64>,
    pub skip_note_until: Option<Instant>,
    /// captions: from, to, text
    pub cues: Vec<(i64, i64, String)>,
    pub caption: Option<usize>,
    /// the language the captions are translated to, "" when they are not
    pub caption_in: String,
    pub chapters: Vec<Chapter>,
    pub up_next: Option<(Video, Instant)>,
    pub up_next_off: bool,
    pub counted_start: bool,
    pub pending_ms: i64,
    pub watched_ms: i64,
    pub last_pos: i64,
    pub last_save: Option<Instant>,
    pub ended_handled: bool,
    pub hover: u64,
    pub volume_dirty: Option<Instant>,
    /// the videos opened before, for Previous
    pub before: Vec<Video>,
    pub menu: crate::menu::MenuState,
    /// Next's last press: twice quickly goes past the chapters to the next video (chapterDoubleMs)
    pub next_press: Option<Instant>,
    /// Settings → Wellbeing: played in a row, when it last played, when bedtime was last said
    pub streak_ms: i64,
    pub last_playing: Option<Instant>,
    pub bed_said: Option<Instant>,
    /// moments from the comments: ms, what was said, how many said it
    pub moments: Vec<(i64, String, i32)>,
    /// a video that stopped with an error is asked for anew: which one, how often, where it was, and whether that is under way
    pub heal: Heal,
}

#[derive(Default)]
pub struct Heal {
    id: String,
    tries: u32,
    at_ms: i64,
    busy: bool,
}

/// so often by itself, then the person is asked
const HEALS: u32 = 2;

#[derive(Default)]
pub struct ShortsState {
    pub active: bool,
    pub list: Vec<Video>,
    pub at: usize,
    pub started_with: bool,
    pub loading: bool,
}

const SPEEDS: &[f64] = &[0.25, 0.5, 0.75, 1.0, 1.25, 1.5, 1.75, 2.0, 2.5, 3.0, 4.0];
const UP_NEXT: Duration = Duration::from_secs(5);

fn model<T: Clone + 'static>(v: Vec<T>) -> ModelRc<T> { ModelRc::new(VecModel::from(v)) }

/// "1:02:03" or "4:05" → ms
fn parse_time(t: &str) -> Option<i64> {
    let parts: Vec<i64> = t.trim().split(':').map(|p| p.parse::<i64>()).collect::<Result<_, _>>().ok()?;
    if parts.is_empty() || parts.len() > 3 { return None; }
    Some(parts.iter().fold(0, |a, p| a * 60 + p) * 1000)
}

/// a WebVTT file's cues
pub fn parse_vtt(s: &str) -> Vec<(i64, i64, String)> {
    fn ts(t: &str) -> Option<i64> {
        let t = t.trim().split(' ').next()?;
        let (hms, ms) = t.rsplit_once('.').unwrap_or((t, "0"));
        let parts: Vec<i64> = hms.split(':').map(|p| p.parse::<i64>()).collect::<Result<_, _>>().ok()?;
        Some(parts.iter().fold(0, |a, p| a * 60 + p) * 1000 + ms.parse::<i64>().unwrap_or(0))
    }
    fn strip(l: &str) -> String {
        let mut out = String::new();
        let mut tag = false;
        for c in l.chars() {
            match c { '<' => tag = true, '>' => tag = false, c if !tag => out.push(c), _ => {} }
        }
        out.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&nbsp;", " ").replace("&#39;", "'").replace("&quot;", "\"")
    }
    let mut cues: Vec<(i64, i64, String)> = Vec::new();
    let mut lines = s.lines().peekable();
    while let Some(l) = lines.next() {
        if let Some((a, b)) = l.split_once("-->") {
            let (Some(from), Some(to)) = (ts(a), ts(b)) else { continue };
            let mut text = Vec::new();
            while let Some(t) = lines.peek() {
                if t.trim().is_empty() { break; }
                let t = strip(lines.next().unwrap()).trim().to_string();
                if !t.is_empty() { text.push(t); }
            }
            // YouTube's automatic captions repeat the line before on top of each new one
            let text = text.join("\n");
            if let Some(last) = cues.last_mut() {
                if text.starts_with(&last.2) && !last.2.is_empty() && to - from < 50 { continue; }
                if last.2 == text { last.1 = to; continue; }
            }
            if !text.is_empty() { cues.push((from, to, text)); }
        }
    }
    // a rolling caption keeps only its newest line
    for c in cues.iter_mut() {
        let n = c.2.lines().count();
        if n > 2 { c.2 = c.2.lines().skip(n - 2).collect::<Vec<_>>().join("\n"); }
    }
    cues
}

impl Ui {
    /// the formats to play, from the settings
    pub fn want(&self, music: bool) -> Want {
        let h = self.num("maxHeight", 1080.0) as i32;
        Want {
            cap: if h <= 0 { 4320 } else { h },
            hdr: self.flag("hdr"),
            codec: self.text("codec"),
            lang: { let l = self.text("audioLang"); if l.is_empty() { None } else { Some(l) } },
            audio_only: music && (self.w.global::<crate::Nav>().get_music_mode() || self.settings["musicAudioOnly"].as_bool().unwrap_or(true)),
            audio_quality: self.text("audioQuality"),
            fps: self.text("fpsPref"),
        }
    }

    // ------------------------------------------------------------------ opening a video
    /// opens [v] on the watch page; [queue]: the list it plays on through (its videos, its title, where [v] is)
    pub fn open_video(&mut self, v: Video, queue: Option<(Vec<Video>, String, usize)>) {
        self.leave_song();
        match queue {
            Some((q, t, at)) => { self.watch.queue = q; self.watch.queue_title = t; self.watch.queue_at = at; self.watch.shuffle = false; }
            None => if !self.watch.queue.iter().any(|x| x.id == v.id) { self.watch.queue.clear(); },
        }
        if let Some(i) = self.watch.queue.iter().position(|x| x.id == v.id) { self.watch.queue_at = i; }
        if !self.watch.video.id.is_empty() && self.watch.video.id != v.id {
            let prev = self.watch.video.clone();
            self.watch.before.push(prev);
            if self.watch.before.len() > 50 { self.watch.before.remove(0); }
        }
        let id = v.id.clone();
        if self.watch.video.id != v.id { self.watch.video = v; }
        self.go(Screen::Watch(id));
    }

    pub fn show_watch(&mut self, id: &str) {
        self.leave_song();
        self.fill_queue();
        let playing = self.player.stream().map(|s| s.id == id).unwrap_or(false);
        if playing && self.watch.video.id == id { self.replies_resume(); return; }
        self.watch.replies_wait = None;
        self.left_watch();
        self.player.stop();
        self.wgen += 1;
        let wg = self.wgen;
        if self.watch.video.id != id { self.watch.video = Video { id: id.to_string(), ..Default::default() }; }
        let v = self.watch.video.clone();
        let ws = &mut self.watch;
        ws.stream = None; ws.details = None; ws.related.clear(); ws.related_next = None; ws.comments.clear(); ws.comments_next = None;
        ws.sorts.clear(); ws.sponsor.clear(); ws.skipped.clear(); ws.cues.clear(); ws.caption = None; ws.caption_in.clear(); ws.chapters.clear(); ws.moments.clear();
        ws.up_next = None; ws.up_next_off = false; ws.counted_start = false; ws.pending_ms = 0; ws.watched_ms = 0; ws.last_pos = 0;
        ws.last_save = None; ws.ended_handled = false;
        self.menu_new_video();
        self.side_new_video();
        if self.watch.menu.transcript { self.w.global::<Watch>().set_cues(ModelRc::default()); }

        let w_win = self.w.clone_strong(); let w = w_win.global::<Watch>();
        w.set_id(id.into());
        w.set_title(self.title(&v.title).into());
        w.set_channel(v.author.clone().into());
        w.set_channel_id(v.channel_id.clone().into());
        w.set_avatar(Image::default());
        w.set_subs("".into());
        w.set_views("".into());
        w.set_description("".into());
        w.set_description_rich(Default::default());
        w.set_desc_open(false);
        w.set_likes("".into());
        w.set_dislikes("".into());
        w.set_comments_count("".into());
        w.set_comments_more(false);
        w.set_comments_loading(false);
        w.set_comment_sorts(model(vec![]));
        w.set_related_more(false);
        w.set_related_loading(true);
        w.set_up_next("".into());
        w.set_note("".into());
        self.related.set_vec(vec![]);
        self.comments.set_vec(vec![]);
        self.fill_marks();

        let p_win = self.w.clone_strong(); let p = p_win.global::<Player>();
        p.set_picture(Image::default());
        p.set_has_picture(false);
        p.set_playing(false);
        p.set_buffering(true);
        p.set_ended(false);
        p.set_at(0.0);
        p.set_buffered(0.0);
        p.set_time("".into());
        p.set_chapter("".into());
        p.set_chapters(model(vec![]));
        p.set_moments(model(vec![]));
        p.set_sponsor_starts(model(vec![]));
        p.set_sponsor_ends(model(vec![]));
        p.set_sponsor_colors(model(vec![]));
        p.set_heat("".into());
        p.set_error("".into());
        p.set_caption("".into());
        p.set_captions_on(false);
        p.set_has_captions(false);
        p.set_sound_note("".into());
        p.set_skip_note("".into());
        p.set_menu("".into());
        p.set_preview(Image::default());
        p.set_volume(self.num("volume", 1.0) as f32);
        p.set_theater(self.flag("theater"));
        p.set_autoplay(self.settings["autoplay"].as_bool().unwrap_or(true) && !self.flag("calm"));

        let sid = id.to_string();
        bg(move || engine::call::<Stream>("stream", json!({ "id": sid })), move |u, r| u.got_stream(wg, r));
        let did = id.to_string();
        bg(move || engine::call::<Details>("details", json!({ "id": did })), move |u, r| u.got_details(wg, r.ok()));
        if self.flag("sponsor") || self.settings["sponsor"].is_null() {
            let cats: Vec<String> = self.settings["sponsorCats"].as_array().map(|a| a.iter().filter_map(|c| c.as_str().map(String::from)).collect()).unwrap_or_else(|| vec!["sponsor".into(), "selfpromo".into(), "interaction".into()]);
            let sid = id.to_string();
            bg(move || engine::call_raw("sponsor", json!({ "id": sid, "auto": cats })).unwrap_or(json!([])), move |u, r| {
                if u.wgen != wg { return; }
                u.watch.sponsor = r.as_array().map(|a| a.iter().map(|g| (g["startMs"].as_i64().unwrap_or(0), g["endMs"].as_i64().unwrap_or(0), g["category"].as_str().unwrap_or("").to_string())).collect()).unwrap_or_default();
                u.fill_sponsor_marks();
            });
        }
        if self.settings["showDislikes"].as_bool().unwrap_or(true) {
            let sid = id.to_string();
            bg(move || engine::call_raw("dislikes", json!({ "id": sid })).unwrap_or(Value::Null), move |u, r| {
                if u.wgen != wg || r.is_null() { return; }
                u.w.global::<Watch>().set_dislikes(count(r["dislikes"].as_i64().unwrap_or(0)).into());
            });
        }
        if self.settings["dearrow"].as_bool().unwrap_or(true) {
            let sid = id.to_string();
            bg(move || engine::call_raw("dearrow", json!({ "id": sid })).unwrap_or(Value::Null), move |u, r| {
                if u.wgen != wg { return; }
                if let Some(t) = r["title"].as_str().filter(|t| !t.is_empty()) { u.w.global::<Watch>().set_title(t.into()); }
            });
        }
    }

    fn got_stream(&mut self, wg: u64, r: engine::Got<Stream>) {
        if self.wgen != wg { return; }
        let p_win = self.w.clone_strong(); let p = p_win.global::<Player>();
        let s = match r {
            Ok(s) => Arc::new(s),
            Err(e) => {
                p.set_buffering(false);
                p.set_error(e.text.clone().into());
                self.w.global::<Watch>().set_note(e.text.into());
                if e.kind == "SOON" { let id = self.watch.video.id.clone(); self.not_begun(&id); }
                return;
            }
        };
        let w_win = self.w.clone_strong(); let w = w_win.global::<Watch>();
        if self.watch.video.title.is_empty() { self.watch.video.title = s.title.clone(); w.set_title(self.title(&s.title).into()); }
        if self.watch.video.author.is_empty() { self.watch.video.author = s.author.clone(); w.set_channel(s.author.clone().into()); }
        if self.watch.video.channel_id.is_empty() { self.watch.video.channel_id = s.channel_id.clone(); w.set_channel_id(s.channel_id.clone().into()); }
        if self.watch.video.length_sec <= 0 { self.watch.video.length_sec = s.length_sec; }
        self.watch.video.live = s.live;
        let about = if self.under_hidden("description") { "" } else { s.description.as_str() };
        w.set_description(about.into());
        w.set_description_rich(crate::rich::styled(about, !s.live));
        self.fill_marks();
        self.watch.stream = Some(s.clone());
        self.play_stream(s, false, false);
    }

    /// opens [s] in the player with the settings: where it was left, its channel's speed, the volume
    pub fn play_stream(&mut self, s: Arc<Stream>, music: bool, looping: bool) {
        let p_win = self.w.clone_strong(); let p = p_win.global::<Player>();
        let pos = &self.lib["pos"][&s.id];
        let (sec, len) = (pos[0].as_i64().unwrap_or(0), pos[1].as_i64().unwrap_or(0));
        let mut start_ms = if !s.live && !music && sec > 10 && (len <= 0 || sec < len - 10) { sec * 1000 } else { 0 };
        if music { start_ms = self.steady.c.at(); }
        // a moment picked in Search's Ask: from there (Ask.kt)
        if let Some((id, at)) = self.pg.start_at.take() { if id == s.id && !s.live { start_ms = at * 1000; } else if id != s.id { self.pg.start_at = Some((id, at)); } }
        let speed = if music { 1.0 } else {
            let ch = self.settings["channelSpeed"][&s.channel_id].as_f64();
            if self.settings["speedPerChannel"].as_bool().unwrap_or(true) { ch.unwrap_or_else(|| self.num("speed", 1.0)) } else { self.num("speed", 1.0) }
        };
        let volume = self.num("volume", 1.0);
        // (a song paused while it was waited for stays so)
        let autoplay = !music || self.player.wants();
        self.player.load(s.clone(), Open { want: self.want(music), start_ms, speed, volume, autoplay, looping: looping || !music && p.get_loop() });
        // the same loudness for every video (YouTube's own number for it)
        let gain = if self.settings["soundNorm"].as_bool().unwrap_or(true) { s.loudness_db.map(|l| -(l.max(0.0)) as f64).unwrap_or(0.0) } else { 0.0 };
        self.player.set_sound(&Sound { gain_db: gain, night: self.flag("nightSound"), ..Default::default() });
        p.set_live(s.live);
        p.set_error("".into());
        p.set_ended(false);
        self.fill_player_menus();
        // captions, on when Settings says so
        p.set_has_captions(!s.captions.is_empty());
        if self.flag("captions") && !s.captions.is_empty() && !music {
            let want = self.text("captionLang");
            let i = s.captions.iter().position(|c| !want.is_empty() && c.lang.starts_with(&want) && !c.auto)
                .or_else(|| s.captions.iter().position(|c| !want.is_empty() && c.lang.starts_with(&want)))
                .or_else(|| s.captions.iter().position(|c| !c.auto))
                .unwrap_or(0);
            self.load_captions(i);
        }
        self.watch.ended_handled = false;
    }

    fn got_details(&mut self, wg: u64, d: Option<Details>) {
        if self.wgen != wg { return; }
        let w_win = self.w.clone_strong(); let w = w_win.global::<Watch>();
        w.set_related_loading(false);
        let Some(d) = d else { return };
        if !d.title.is_empty() && self.watch.video.title.is_empty() { w.set_title(d.title.clone().into()); self.watch.video.title = d.title.clone(); }
        if !d.author.is_empty() { w.set_channel(d.author.clone().into()); if self.watch.video.author.is_empty() { self.watch.video.author = d.author.clone(); } }
        if !d.channel_id.is_empty() { w.set_channel_id(d.channel_id.clone().into()); if self.watch.video.channel_id.is_empty() { self.watch.video.channel_id = d.channel_id.clone(); } }
        w.set_subs(if self.flag("calm") || self.under_hidden("subscribers") { "".into() } else { d.subs_text.clone().into() });
        w.set_likes(d.likes_text.clone().into());
        let mut views = vec![];
        if !d.views_text.is_empty() && !self.flag("calm") && !self.under_hidden("views") { views.push(d.views_text.clone()); }
        if !d.published_text.is_empty() && !self.under_hidden("date") { views.push(d.published_text.clone()); }
        w.set_views(views.join("  ").into());
        w.set_comments_count(d.comments_count.clone().into());
        self.watch.channel_thumb = d.avatar.clone();
        self.image(&d.avatar, Img::WatchAvatar);
        // the channel's picture for the guide, as the Kotlin app keeps it fresh
        let related: Vec<Video> = d.related.iter().filter_map(|i| if let Item::Video(v) = i { Some(v.clone()) } else { None }).collect();
        let _ = engine::call_raw("rememberRelated", json!({ "id": self.watch.video.id, "related": related }));
        self.watch.related_next = d.related_next.clone();
        w.set_related_more(d.related_next.is_some());
        self.watch.related.clear();
        self.related.set_vec(vec![]);
        self.add_related(related);
        // chapters on the seek bar
        self.watch.chapters = d.chapters.clone();
        self.fill_chapters();
        // comments, and their orders
        self.watch.sorts = d.comment_sorts.clone();
        w.set_comment_sorts(model(d.comment_sorts.iter().enumerate().map(|(i, s)| ListChipW { key: s.second.clone().into(), label: s.first.clone().into(), selected: i == 0 }).collect()));
        if let Some(t) = d.comments_token.clone() {
            if !self.flag("hideComments") { self.load_comments(t, false); }
        }
        self.side_details(&d);
        self.watch.details = Some(d);
    }

    fn add_related(&mut self, vs: Vec<Video>) {
        let page = "related";
        for v in vs {
            if !self.keep(&v, page) { continue; }
            if self.watch.related.iter().any(|x| x.id == v.id) || v.id == self.watch.video.id { continue; }
            let i = self.watch.related.len();
            self.related.push(self.video_item(&v));
            if !self.flag("hideThumbs") { self.image(&v.thumb(), Img::Row(Slot::Related, i, v.id.clone(), false)); }
            self.image(&v.avatar, Img::Row(Slot::Related, i, v.id.clone(), true));
            self.watch.related.push(v);
        }
        let _ = page;
    }

    fn more_related(&mut self) {
        let w_win = self.w.clone_strong(); let w = w_win.global::<Watch>();
        let Some(t) = self.watch.related_next.take() else { return };
        if w.get_related_loading() { return; }
        w.set_related_loading(true);
        let wg = self.wgen;
        bg(move || engine::call::<Page<Item>>("relatedMore", json!({ "token": t })), move |u, r| {
            if u.wgen != wg { return; }
            let w_win = u.w.clone_strong(); let w = w_win.global::<Watch>();
            w.set_related_loading(false);
            if let Ok(p) = r {
                u.watch.related_next = p.next.clone();
                w.set_related_more(p.next.is_some());
                u.add_related(p.items.into_iter().filter_map(|i| if let Item::Video(v) = i { Some(v) } else { None }).collect());
            }
        });
    }

    fn load_comments(&mut self, token: String, more: bool) {
        self.load_comments_try(token, more, 0);
    }

    /// a page that didn't come is asked for again by itself, a little later each time (no button to press)
    fn load_comments_try(&mut self, token: String, more: bool, tries: u32) {
        let w_win = self.w.clone_strong(); let w = w_win.global::<Watch>();
        if !more && tries == 0 { self.watch.comments.clear(); self.comments.set_vec(vec![]); w.set_comments_done(false); }
        w.set_comments_loading(true);
        let wg = self.wgen;
        let t2 = token.clone();
        bg(move || engine::call::<Page<Comment>>("comments", json!({ "token": token })), move |u, r| {
            if u.wgen != wg { return; }
            let w_win = u.w.clone_strong(); let w = w_win.global::<Watch>();
            match r {
                Ok(p) => {
                    w.set_comments_loading(false);
                    w.set_comments_done(true);
                    u.watch.comments_next = p.next.clone();
                    w.set_comments_more(p.next.is_some());
                    // the top comments' moments on the seek bar (Settings → Player → Moments from comments)
                    if !more && u.flag("commentMoments") && !u.watch.video.live {
                        u.watch.moments = moments_of(&p.items);
                        u.fill_moments();
                    }
                    for c in p.items { u.push_comment(c, false, None); }
                }
                Err(_) if tries < 5 => {
                    let wait = std::time::Duration::from_millis(1000u64 << tries.min(4));
                    slint::Timer::single_shot(wait, move || with(move |u| { if u.wgen == wg { u.load_comments_try(t2, more, tries + 1); } }));
                }
                Err(_) => { w.set_comments_loading(false); w.set_comments_done(true); }
            }
        });
    }

    fn push_comment(&mut self, c: Comment, reply: bool, at: Option<usize>) {
        let item = CommentItem {
            id: c.id.clone().into(), author: c.author.clone().into(), channel_id: c.channel_id.clone().into(), text: c.text.clone().into(), rich: crate::rich::styled(&c.text, true),
            published: c.published.clone().into(), likes: if self.flag("calm") { "".into() } else { c.likes.clone().into() }, replies: c.replies, avatar: Image::default(),
            pinned: c.pinned, creator: c.by_creator, reply,
            threaded: !reply && c.replies_token.is_some(), open: false,
            replies_label: if c.replies > 0 { trs("{n} replies").replace("{n}", &c.replies.to_string()).into() } else { tr("View replies") },
            more: false,
        };
        let i = at.unwrap_or(self.watch.comments.len());
        if i >= self.watch.comments.len() { self.comments.push(item); self.watch.comments.push(c.clone()); } else { self.comments.insert(i, item); self.watch.comments.insert(i, c.clone()); }
        self.image(&c.avatar, Img::Row(Slot::Comments, i, c.id.clone(), true));
    }

    /// "More replies" at the end of a thread's replies: the next page comes when it's clicked, not all by themselves
    /// (a thread of thousands asked for every avatar at once)
    fn push_more(&mut self, parent: &str, token: String, i: usize) {
        let item = CommentItem { id: format!("more:{parent}").into(), reply: true, more: true, replies_label: tr("More replies"), ..Default::default() };
        let c = Comment { id: format!("more:{parent}"), replies_token: Some(token), ..Default::default() };
        if i >= self.watch.comments.len() { self.comments.push(item); self.watch.comments.push(c); } else { self.comments.insert(i, item); self.watch.comments.insert(i, c); }
    }

    /// a thread's replies open under it (and close again), every page of them coming by itself
    fn replies(&mut self, id: &str) {
        if let Some(parent) = id.strip_prefix("more:") {
            let Some(i) = self.watch.comments.iter().position(|c| c.id == id) else { return };
            let token = self.watch.comments[i].replies_token.clone().unwrap_or_default();
            self.comments.remove(i); self.watch.comments.remove(i);
            self.replies_page(parent.to_string(), token, 0);
            return;
        }
        let Some(i) = self.watch.comments.iter().position(|c| c.id == id && c.replies_token.is_some()) else { return };
        let Some(mut row) = self.comments.row_data(i) else { return };
        if row.open {
            row.open = false; self.comments.set_row_data(i, row);
            while i + 1 < self.watch.comments.len() && self.comments.row_data(i + 1).map(|r| r.reply).unwrap_or(false) {
                self.comments.remove(i + 1); self.watch.comments.remove(i + 1);
            }
            return;
        }
        row.open = true; self.comments.set_row_data(i, row);
        let t = self.watch.comments[i].replies_token.clone().unwrap_or_default();
        self.replies_page(id.to_string(), t, 0);
    }

    /// back on the watch page: the replies held meanwhile go on coming
    pub fn replies_resume(&mut self) {
        if let Some((wg, id, n)) = self.watch.replies_wait.take() { if wg == self.wgen { self.replies_page(id, n, 0); } }
    }

    fn replies_page(&mut self, id: String, token: String, tries: u32) {
        let wg = self.wgen;
        let t2 = token.clone();
        bg(move || engine::call::<Page<Comment>>("comments", json!({ "token": token })), move |u, r| {
            if u.wgen != wg { return; }
            let Some(at) = u.watch.comments.iter().position(|c| c.id == id && c.replies_token.is_some()) else { return };
            if !u.comments.row_data(at).map(|r| r.open).unwrap_or(false) { return; }   // closed meanwhile
            match r {
                Ok(p) => {
                    let mut end = at + 1;
                    while end < u.watch.comments.len() && u.comments.row_data(end).map(|r| r.reply).unwrap_or(false) { end += 1; }
                    let k = p.items.len();
                    for (j, c) in p.items.into_iter().enumerate() { u.push_comment(c, true, Some(end + j)); }
                    if let Some(n) = p.next { u.push_more(&id, n, end + k); }
                }
                Err(_) if tries < 3 => {
                    slint::Timer::single_shot(std::time::Duration::from_millis(1500), move || with(move |u| { if u.wgen == wg { u.replies_page(id, t2, tries + 1); } }));
                }
                Err(_) => {}
            }
        });
    }

    /// like, dislike, Watch later, subscribed: from the library
    pub fn fill_marks(&mut self) {
        let w_win = self.w.clone_strong(); let w = w_win.global::<Watch>();
        let id = self.watch.video.id.clone();
        w.set_liked(self.in_list("likes", &id));
        w.set_disliked(self.in_list("dislikes", &id));
        w.set_saved(self.in_list("wl", &id));
        w.set_subbed(self.lib["subs"][&self.watch.video.channel_id].is_object());
    }

    fn fill_chapters(&mut self) {
        let len = self.len_ms().max(1) as f32;
        let cs: Vec<UiChapter> = self.watch.chapters.iter().map(|c| UiChapter { title: c.title.clone().into(), start_ms: c.start_ms as i32, at: c.start_ms as f32 / len, time: dur(c.start_ms / 1000).into(), thumb: Image::default() }).collect();
        self.w.global::<Player>().set_chapters(model(cs));
        // each chapter's picture, for the cards under the description
        for (i, c) in self.watch.chapters.iter().enumerate() {
            if c.thumb.is_empty() { continue; }
            let wg = self.wgen;
            crate::thumbs::load(crate::thumbs::https(&c.thumb), false, move |px| { let _ = slint::invoke_from_event_loop(move || crate::with(move |u| {
                if u.wgen != wg { return; }
                let m = u.w.global::<Player>().get_chapters();
                if let Some(mut r) = m.row_data(i) { r.thumb = Image::from_rgba8(px); m.set_row_data(i, r); }
            })); });
        }
        // the wave of "Most replayed" (Settings → Feeds: heatmap), not on a live one
        let heat = self.watch.details.as_ref().and_then(|d| d.heat.clone()).filter(|_| self.settings["heatmap"].as_bool().unwrap_or(true));
        let live = self.watch.stream.as_ref().map(|s| s.live).unwrap_or(false);
        let p_win = self.w.clone_strong(); let p = p_win.global::<Player>();
        match heat.filter(|h| h.points.len() >= 2 && !live) {
            Some(h) => {
                let n = h.points.len() as f32;
                let mut c = String::from("M 0 100");
                for (i, v) in h.points.iter().enumerate() {
                    let x = (i as f32 + 0.5) * 1000.0 / n;
                    c.push_str(&format!(" L {:.1} {:.1}", x, 100.0 - v.clamp(0.0, 1.0) * 92.0));
                }
                c.push_str(" L 1000 100 Z");
                p.set_heat(c.into());
                p.set_heat_span((h.span_ms as f32 / self.len_ms().max(1) as f32).clamp(0.0, 1.0));
            }
            None => p.set_heat("".into()),
        }
    }

    fn fill_sponsor_marks(&mut self) {
        let len = self.len_ms().max(1) as f32;
        let p_win = self.w.clone_strong(); let p = p_win.global::<Player>();
        p.set_sponsor_starts(model(self.watch.sponsor.iter().map(|s| s.0 as f32 / len).collect()));
        p.set_sponsor_ends(model(self.watch.sponsor.iter().map(|s| s.1 as f32 / len).collect()));
        p.set_sponsor_colors(model(self.watch.sponsor.iter().map(|s| slint::Color::from_argb_encoded(match s.2.as_str() {
            "sponsor" => 0xFF00D400, "selfpromo" => 0xFFFFFF00, "interaction" => 0xFFCC00FF, "intro" => 0xFF00FFFF, "outro" => 0xFF0202ED,
            "preview" => 0xFF008FD6, "music_offtopic" => 0xFFFF9900, "filler" => 0xFF7300FF, _ => 0xFFFF1684,
        })).collect()));
    }

    pub(crate) fn len_ms(&self) -> i64 {
        let st = self.player.state();
        if st.len_ms > 0 { st.len_ms } else { self.watch.video.length_sec.max(self.watch.stream.as_ref().map(|s| s.length_sec).unwrap_or(0)) * 1000 }
    }

    // ------------------------------------------------------------------ the queue
    pub fn fill_queue(&mut self) {
        let w_win = self.w.clone_strong(); let w = w_win.global::<Watch>();
        let q = &self.watch.queue;
        if q.is_empty() { self.queue_model.set_vec(vec![]); w.set_queue_title("".into()); return; }
        w.set_queue_title(self.watch.queue_title.clone().into());
        w.set_queue_info(format!("{} / {}", self.watch.queue_at + 1, q.len()).into());
        w.set_shuffle(self.watch.shuffle);
        w.set_loop_list(self.watch.loop_list);
        let same = self.queue_model.row_count() == q.len() && q.iter().enumerate().all(|(i, v)| self.queue_model.row_data(i).map(|r| r.id.as_str() == v.id).unwrap_or(false));
        if !same {
            let items: Vec<_> = q.iter().map(|v| self.video_item(v)).collect();
            self.queue_model.set_vec(items);
            for (i, v) in q.clone().iter().enumerate() { self.image(&v.thumb(), Img::Row(Slot::Queue, i, v.id.clone(), false)); }
        }
        for i in 0..self.queue_model.row_count() {
            if let Some(mut r) = self.queue_model.row_data(i) {
                if r.selected != (i == self.watch.queue_at) { r.selected = i == self.watch.queue_at; self.queue_model.set_row_data(i, r); }
            }
        }
    }

    /// Next and Previous by the video's chapters (Settings → Player → Next and Previous by chapters)
    fn by_chapters(&self) -> bool { self.flag("chapterSkip") && self.watch.chapters.len() > 1 }

    pub fn next(&mut self) {
        if self.music.playing_song { self.music_next(true); return; }
        if self.shorts.active { self.short_step(1); return; }
        // by chapters: the next one; pressed again quickly, or in the last chapter, the next video (Playback.kt skipNext)
        let now = Instant::now();
        let quick = self.watch.next_press.map(|t| now.duration_since(t).as_millis() as f64 <= self.num("chapterDoubleMs", 500.0)).unwrap_or(false);
        self.watch.next_press = Some(now);
        if self.by_chapters() && !quick {
            let pos = self.player.state().pos_ms;
            if let Some(c) = self.watch.chapters.iter().find(|c| c.start_ms > pos + 500) { let to = c.start_ms; self.player.seek(to); return; }
        }
        self.next_video();
    }

    /// the next video, whatever chapters are left in this one
    pub fn next_video(&mut self) {
        let q = &self.watch.queue;
        if !q.is_empty() {
            let at = self.watch.queue_at + 1;
            if at < q.len() || self.watch.loop_list {
                let v = q[at % q.len()].clone();
                self.open_video(v, None);
                return;
            }
        }
        if let Some(v) = self.watch.related.first().cloned() { self.open_video(v, None); }
    }

    pub fn previous(&mut self) {
        if self.music.playing_song { self.music_prev(); return; }
        if self.shorts.active { self.short_step(-1); return; }
        let pos = self.player.state().pos_ms;
        // by chapters: more than the set time into one, back to its start; nearer its start, the one before
        if self.by_chapters() {
            let at = self.watch.chapters.iter().rposition(|c| c.start_ms <= pos + 500);
            if at.unwrap_or(0) == 0 && pos <= 3000 && self.back_to_earlier() { return; }
            let back_ms = self.num("chapterBackMs", 4000.0) as i64;
            let ch = &self.watch.chapters;
            let to = match at {
                None => 0,
                Some(0) => ch[0].start_ms,
                Some(i) if pos - ch[i].start_ms > back_ms => ch[i].start_ms,
                Some(i) => ch[i - 1].start_ms,
            };
            self.player.seek(to);
            return;
        }
        if pos > 3000 || !self.back_to_earlier() { self.player.seek(0); }
    }

    /// Previous's way back (Settings → Player → Previous goes to the video before): in the first seconds, the
    /// queue's one before, or the video watched before this one
    fn back_to_earlier(&mut self) -> bool {
        if !self.flag("prevVideo") { return false; }
        if !self.watch.queue.is_empty() && self.watch.queue_at > 0 {
            let v = self.watch.queue[self.watch.queue_at - 1].clone();
            self.open_video(v, None);
            return true;
        }
        if let Some(v) = self.watch.before.pop() {
            let cur = self.watch.video.id.clone();
            self.open_video(v, None);
            // Previous doesn't count as going on
            if self.watch.before.last().map(|b| b.id == cur).unwrap_or(false) { self.watch.before.pop(); }
            return true;
        }
        false
    }

    /// the reminders of Settings → Wellbeing (Playback.kt checkReminders): a break after so long in a row,
    /// bedtime, a daily amount
    fn check_reminders(&mut self, music: bool) {
        let brk = self.num("breakMinutes", 0.0) as i64;
        let mut say: Option<String> = None;
        if brk > 0 && self.watch.streak_ms >= brk * 60_000 {
            self.watch.streak_ms = 0;
            if !music { self.player.pause(); }
            say = Some(trs("You've been watching for {n} minutes. Time for a short break?").replace("{n}", &brk.to_string()));
        }
        let (bs, be) = (self.num("bedStart", -1.0) as i32, self.num("bedEnd", 6.0) as i32);
        let h = prefs::hour();
        let bed = bs >= 0 && bs != be && if bs < be { h >= bs && h < be } else { h >= bs || h < be };
        if bed && self.watch.bed_said.map(|t| t.elapsed() > Duration::from_secs(6 * 3600)).unwrap_or(true) {
            self.watch.bed_said = Some(Instant::now());
            say = Some(trs("It's your bedtime. Time to wind down?"));
        }
        let daily = self.num("dailyMinutes", 0.0) as i64;
        if daily > 0 {
            let st = engine::call_raw("stats", json!({})).unwrap_or(json!({}));
            let today = prefs::today();
            let d = &st["days"][&today];
            let secs = d["video"].as_i64().unwrap_or(0) + d["music"].as_i64().unwrap_or(0);
            if st["remindedOn"].as_str() != Some(today.as_str()) && secs >= daily * 60 {
                let _ = engine::call_raw("remindedOn", json!({ "day": today }));
                say = Some(trs("You've reached today's {n} minutes.").replace("{n}", &daily.to_string()));
            }
        }
        if let Some(msg) = say {
            self.ask(AskFor::Reminder, "Wellbeing", &msg, false, "OK", false);
            self.w.global::<crate::Ask>().set_cancel(tr("Watch time"));
        }
    }

    fn on_ended(&mut self) {
        if self.watch.ended_handled { return; }
        self.watch.ended_handled = true;
        if self.music.playing_song { self.music_ended(); return; }
        if self.shorts.active { return; }
        if self.w.global::<Player>().get_loop() { self.player.seek(0); self.player.play(); return; }
        // what comes next opens on the watch page only: one that ends in the mini player just stops
        if !matches!(self.stack.last(), Some(Screen::Watch(_))) { return; }
        let q = &self.watch.queue;
        if !q.is_empty() && (self.watch.queue_at + 1 < q.len() || self.watch.loop_list) { self.next_video(); return; }
        if !self.settings["autoplay"].as_bool().unwrap_or(true) || self.watch.up_next_off { return; }
        if let Some(v) = self.watch.related.iter().find(|v| !v.live && self.watched(&v.id) < 0.9).cloned() {
            let w_win = self.w.clone_strong(); let w = w_win.global::<Watch>();
            w.set_up_next(v.title.clone().into());
            w.set_up_next_author(v.author.clone().into());
            w.set_up_next_thumb(Image::default());
            let wg = self.wgen;
            crate::thumbs::load(v.thumb(), false, move |px| { let _ = slint::invoke_from_event_loop(move || crate::with(move |u| if u.wgen == wg { u.w.global::<Watch>().set_up_next_thumb(Image::from_rgba8(px)); })); });
            self.watch.up_next = Some((v, Instant::now()));
        }
    }

    // ------------------------------------------------------------------ the player's pictures and state
    pub fn got_frame(&mut self, f: Frame, serial: u32) {
        if serial != self.player.serial() { return; }
        let p_win = self.w.clone_strong(); let p = p_win.global::<Player>();
        p.set_picture(Image::from_rgba8(f));
        p.set_has_picture(true);
    }

    /// the video stopped with an error: its addresses are asked for anew and it goes on where it was. false: that was
    /// tried, and didn't help
    fn heal(&mut self) -> bool {
        let Some(s) = self.player.stream() else { return false };
        let pos = self.player.state().pos_ms;
        let h = &mut self.watch.heal;
        if h.id == s.id && h.busy { return true; }
        // another video, or this one after a good while: counted anew
        if h.id != s.id || pos > h.at_ms + 60_000 { *h = Heal { id: s.id.clone(), at_ms: pos, ..Default::default() }; }
        if h.tries >= HEALS { return false; }
        h.tries += 1;
        h.busy = true;
        let (id, wait) = (s.id.clone(), Duration::from_millis(500 * h.tries as u64 * h.tries as u64));
        crate::bridge::note(&format!("{id} stopped at {} s, asked for anew ({})", pos / 1000, h.tries));
        let serial = self.player.serial();
        bg(move || { std::thread::sleep(wait); engine::call::<Stream>("stream", json!({ "id": id })) }, move |u, r| {
            u.watch.heal.busy = false;
            if u.player.serial() != serial { return; }
            if let Ok(s) = r {
                let s = Arc::new(s);
                if u.watch.stream.as_ref().is_some_and(|x| x.id == s.id) { u.watch.stream = Some(s.clone()); }
                u.player.reload(s);
            }
        });
        true
    }

    /// Try again, after an error
    fn try_again(&mut self) {
        if self.music.playing_song { self.steady.c.again(); self.player.set_wants(true); return; }
        if self.player.stream().is_none() {
            // it never came as far as the player
            let id = self.watch.video.id.clone();
            if !id.is_empty() && !self.shorts.active { self.show_watch(&id); }
            return;
        }
        self.watch.heal.tries = 0;
        if self.heal() {
            let p = self.w.global::<Player>();
            p.set_error("".into());
            p.set_buffering(true);
        }
    }

    pub fn got_state(&mut self, st: State) {
        let p_win = self.w.clone_strong(); let p = p_win.global::<Player>();
        if self.player.stream().is_none() { return; }
        if self.music.playing_song {
            self.song_state(&st);
            if st.ended { self.on_ended(); } else { self.watch.ended_handled = false; }
            self.update_mini();
            return;
        }
        let healing = st.error.is_some() && self.heal();
        p.set_playing(st.playing);
        p.set_buffering((st.buffering || healing) && !st.ended);
        p.set_ended(st.ended);
        p.set_error(if healing { "".into() } else { st.error.clone().unwrap_or_default().into() });
        p.set_sound_note(st.sound_issue.clone().unwrap_or_default().into());
        if st.ended { self.on_ended(); } else { self.watch.ended_handled = false; }
        self.update_mini();
    }

    /// ten times a second: the seek bar, captions, sponsors skipped, the history, up next, lyrics
    pub fn player_tick(&mut self) {
        // the picture is drawn at the size the view has, in pixels
        let p_win = self.w.clone_strong(); let p = p_win.global::<Player>();
        let scale = self.w.window().scale_factor();
        let fit = match (self.w.global::<Nav>().get_page().as_str(), p.get_fit().as_str()) {
            ("shorts", _) | ("watch", "cover") => Fit::Cover,
            ("watch", "contain") | ("watch", "") => Fit::Whole,
            ("watch", _) => Fit::Stretch,
            _ => Fit::Whole,
        };
        self.player.set_view((p.get_view_w() * scale) as i32, (p.get_view_h() * scale) as i32, fit);
        if let Some(t) = self.watch.volume_dirty { if t.elapsed() > Duration::from_millis(600) { self.watch.volume_dirty = None; self.patch(json!({ "volume": p.get_volume() })); } }
        if let Some(t) = self.watch.skip_note_until { if Instant::now() > t { self.watch.skip_note_until = None; p.set_skip_note("".into()); } }
        if self.player.stream().is_none() { return; }
        let st = self.player.state();
        let len = self.len_ms();
        let pos = st.pos_ms.max(0);
        if len > 0 {
            p.set_at((pos as f32 / len as f32).clamp(0.0, 1.0));
            // (counted from the video's start, as the place is)
            p.set_buffered((st.buffered_ms.max(pos) as f32 / len as f32).clamp(0.0, 1.0));
        }
        let live = self.watch.stream.as_ref().map(|s| s.live).unwrap_or(false) && !self.music.playing_song;
        p.set_time(if live { trs("LIVE").into() } else { format!("{} / {}", dur(pos / 1000), dur(len / 1000)).into() });
        let ch = self.watch.chapters.iter().rev().find(|c| c.start_ms <= pos).map(|c| c.title.clone()).unwrap_or_default();
        if p.get_chapter().as_str() != ch { p.set_chapter(ch.into()); }
        let can_next = self.music.playing_song || self.shorts.active || !self.watch.related.is_empty() || self.watch.queue_at + 1 < self.watch.queue.len() || (self.watch.loop_list && !self.watch.queue.is_empty());
        if p.get_can_next() != can_next { p.set_can_next(can_next); }
        self.menu_tick(pos);
        self.fill_transcript(pos);
        if p.get_chapters().row_count() == 0 && !self.watch.chapters.is_empty() && len > 0 { self.fill_chapters(); }

        // captions
        let line = self.watch.cues.iter().find(|c| c.0 <= pos && pos < c.1).map(|c| c.2.clone()).unwrap_or_default();
        if p.get_caption().as_str() != line { p.set_caption(line.into()); }

        // SponsorBlock: past the parts it marks
        if st.playing {
            if let Some(seg) = self.watch.sponsor.iter().find(|s| s.0 <= pos && pos < s.1 - 500 && !self.watch.skipped.contains(&s.0)).cloned() {
                self.watch.skipped.insert(seg.0);
                self.player.seek(seg.1);
                let what = match seg.2.as_str() { "sponsor" => trs("Sponsor"), "selfpromo" => trs("Self-promotion"), "interaction" => trs("Reminder to subscribe"), "intro" => trs("Intro"), "outro" => trs("Endcards"), c => c.to_string() };
                p.set_skip_note(format!("{}: {what}", trs("Skipped")).into());
                self.watch.skip_note_until = Some(Instant::now() + Duration::from_secs(3));
            }
        }

        // the history and the watch time (Playback.kt: started once, then every 30 s watched)
        if st.playing && st.first_frame || st.playing && self.music.playing_song {
            let music = self.music.playing_song;
            let v = if music { self.music.now.as_ref().map(|s| s.video()).unwrap_or_default() } else { self.watch.video.clone() };
            if !self.watch.counted_start {
                self.watch.counted_start = true;
                // (only what really plays is there to listen to again)
                if let (true, Some(s)) = (music, &self.music.now) { let _ = engine::call_raw("rememberSong", json!({ "song": s.meta() })); }
                let _ = engine::call_raw("addWatch", json!({ "video": v, "sec": 0, "music": music, "started": true }));
            }
            let d = pos - self.watch.last_pos;
            // time played without a pause longer than 5 minutes, for the break reminder
            let now = Instant::now();
            if self.watch.last_playing.map(|t| now.duration_since(t) > Duration::from_secs(300)).unwrap_or(false) { self.watch.streak_ms = 0; }
            self.watch.last_playing = Some(now);
            if d > 0 && d < 2000 {
                self.watch.pending_ms += d;
                self.watch.watched_ms += d;
                self.watch.streak_ms += d;
            }
            if self.watch.pending_ms >= 30_000 {
                let _ = engine::call_raw("addWatch", json!({ "video": v, "sec": self.watch.pending_ms / 1000, "music": music }));
                self.watch.pending_ms %= 1000;
                self.check_reminders(music);
            }
            let due = self.watch.last_save.map(|t| t.elapsed() > Duration::from_secs(5)).unwrap_or(true);
            if due && !live && !music && pos > 0 {
                self.watch.last_save = Some(Instant::now());
                let _ = engine::call_raw("savePosition", json!({ "video": v, "sec": pos / 1000, "len": len / 1000 }));
            }
        }
        self.watch.last_pos = pos;

        // up next
        if self.watch.up_next.is_some() && !matches!(self.stack.last(), Some(Screen::Watch(_))) {
            self.watch.up_next = None;
            self.w.global::<Watch>().set_up_next("".into());
        }
        // seeked back from the end: the countdown stops
        if self.watch.up_next.is_some() && !self.player.state().ended && self.player.state().pos_ms + 1500 < self.player.state().len_ms {
            self.watch.up_next = None;
            self.watch.ended_handled = false;
            self.w.global::<Watch>().set_up_next("".into());
        }
        if let Some((v, t0)) = self.watch.up_next.clone() {
            let f = t0.elapsed().as_secs_f32() / UP_NEXT.as_secs_f32();
            self.w.global::<Watch>().set_up_next_at(f.min(1.0));
            if f >= 1.0 { self.watch.up_next = None; self.w.global::<Watch>().set_up_next("".into()); self.open_video(v, None); return; }
        }

        if self.music.playing_song { self.lyrics_tick(pos); }
    }

    /// what was watched, told to the history and to what Home learns (once, when the video is left)
    pub fn left_watch(&mut self) {
        let v = self.watch.video.clone();
        if v.id.is_empty() || self.music.playing_song { return; }
        let st = self.player.state();
        let len = self.len_ms();
        if self.watch.pending_ms >= 1000 {
            let _ = engine::call_raw("addWatch", json!({ "video": v, "sec": self.watch.pending_ms / 1000, "music": false }));
        }
        self.watch.pending_ms = 0;
        if st.pos_ms > 0 && !v.live && self.watch.counted_start {
            let _ = engine::call_raw("savePosition", json!({ "video": v, "sec": st.pos_ms / 1000, "len": len / 1000 }));
        }
        if self.watch.watched_ms > 0 {
            let kw = self.watch.stream.as_ref().map(|s| s.keywords.clone()).unwrap_or_default();
            let args = json!({ "video": v, "keywords": kw, "watchedSec": self.watch.watched_ms / 1000, "lengthSec": len / 1000, "short": v.short || self.shorts.active });
            std::thread::spawn(move || { let _ = engine::call_raw("learn", args); });
            self.watch.watched_ms = 0;
        }
    }

    /// the watch page left for another page: the video goes on in the mini player, or pauses (Settings)
    pub fn left_watch_page(&mut self) {
        if self.w.global::<Nav>().get_full_screen() { self.set_full(false); }
        self.w.global::<Player>().set_menu("".into());
        self.watch.up_next = None;
        self.w.global::<Watch>().set_up_next("".into());
        match self.num("leaveVideo", 0.0) as i32 { 1 => self.player.pause(), 2 => self.close_mini(), _ => {} }
    }

    // ------------------------------------------------------------------ the player's menus
    pub(crate) fn fill_player_menus(&mut self) {
        let Some(s) = self.player.stream() else { return };
        let p_win = self.w.clone_strong(); let p = p_win.global::<Player>();
        let pinned = self.player.pinned();
        let hdr = self.flag("hdr");
        let mut hs: Vec<(i32, i32)> = s.video.iter().filter(|f| hdr || !f.hdr()).map(|f| (f.height, f.fps)).collect();
        hs.sort_by(|a, b| b.cmp(a));
        hs.dedup_by_key(|h| h.0);
        let playing_h = crate::models::choose(&s, &Want { cap: if pinned > 0 { pinned } else { self.want(false).cap }, fps: if pinned > 0 { String::new() } else { self.text("fpsPref") }, ..self.want(false) }).map(|c| c.height).unwrap_or(0);
        let mut q = vec![MenuOption { key: "0".into(), label: if pinned == 0 && playing_h > 0 { format!("{} ({}p)", trs("Auto"), playing_h) } else { trs("Auto") }.into(), icon: "".into(), on: pinned == 0 }];
        for (h, fps) in &hs {
            if *h <= 0 { continue; }
            q.push(MenuOption { key: h.to_string().into(), label: format!("{h}p{}", if *fps > 30 { fps.to_string() } else { String::new() }).into(), icon: "".into(), on: pinned == *h });
        }
        p.set_qualities(model(q));
        p.set_quality_now(if pinned > 0 { format!("{pinned}p") } else if playing_h > 0 { format!("{} ({}p)", trs("Auto"), playing_h) } else { trs("Auto") }.into());
        if s.live || s.video.is_empty() { p.set_qualities(model(vec![])); }

        let speed = self.player_speed();
        p.set_speeds(model(SPEEDS.iter().map(|x| MenuOption { key: x.to_string().into(), label: if *x == 1.0 { trs("Normal") } else { format!("{x}") }.into(), icon: "".into(), on: (x - speed).abs() < 0.01 }).collect()));
        p.set_speed_now(if (speed - 1.0).abs() < 0.01 { tr("Normal") } else { format!("{speed}x").into() });
        p.set_speed_x(format!("{}x", ((speed * 100.0).round() / 100.0)).into());

        self.w.global::<Watch>().set_has_transcript(!s.captions.is_empty());
        let mut c = vec![MenuOption { key: "off".into(), label: tr("Off"), icon: "".into(), on: self.watch.caption.is_none() && self.watch.caption_in.is_empty() }];
        for (i, cap) in s.captions.iter().enumerate() {
            c.push(MenuOption { key: i.to_string().into(), label: if cap.auto && !cap.name.contains('(') { format!("{} ({})", cap.name, trs("auto-generated")) } else { cap.name.clone() }.into(), icon: "".into(), on: self.watch.caption == Some(i) });
        }
        // made here from the video's own, a part at a time
        if !s.captions.is_empty() && !s.live { c.push(MenuOption { key: "in".into(), label: match self.watch.caption_in.as_str() { "" => trs("Auto-translate"), l => format!("{} · {}", trs("Auto-translate"), prefs::language_name(l)) }.into(), icon: "".into(), on: !self.watch.caption_in.is_empty() }); }
        p.set_caption_options(model(c));
        let made = if self.watch.caption_in.is_empty() { trs("Off") } else { prefs::language_name(&self.watch.caption_in) };
        p.set_caption_now(self.watch.caption.and_then(|i| s.captions.get(i)).map(|c| c.name.clone()).unwrap_or(made).into());
        p.set_captions_on(self.watch.caption.is_some() || !self.watch.caption_in.is_empty());

        let mut langs: Vec<(String, String, bool)> = Vec::new();
        for f in &s.audio {
            if let Some(l) = f.lang() {
                if !langs.iter().any(|x| x.0 == l) { langs.push((l, f.audio_track_name.clone().unwrap_or_default(), f.audio_default)); }
            }
        }
        let cur = self.player.audio_lang();
        let cur_l = cur.clone().or_else(|| langs.iter().find(|x| x.2).map(|x| x.0.clone()));
        p.set_audio_options(model(langs.iter().map(|(l, n, _)| MenuOption { key: l.clone().into(), label: if n.is_empty() { l.clone() } else { n.clone() }.into(), icon: "".into(), on: cur_l.as_deref() == Some(l) }).collect()));
        p.set_audio_now(langs.iter().find(|x| Some(&x.0) == cur_l.as_ref()).map(|x| if x.1.is_empty() { x.0.clone() } else { x.1.clone() }).unwrap_or_default().into());

        self.fill_menu_rows();
    }

    pub(crate) fn player_speed_now(&self) -> f64 { self.player_speed() }
    /// a speed picked: kept for this channel (Settings → Player) or for all
    pub(crate) fn pick_speed(&mut self, x: f64) {
        self.player.set_speed(x);
        let cid = self.watch.video.channel_id.clone();
        if self.settings["speedPerChannel"].as_bool().unwrap_or(true) && !cid.is_empty() {
            let mut m = self.settings["channelSpeed"].as_object().cloned().unwrap_or_default();
            if (x - self.num("speed", 1.0)).abs() < 0.01 { m.remove(&cid); } else { m.insert(cid, json!(x)); }
            self.patch(json!({ "channelSpeed": m }));
        } else {
            self.patch(json!({ "speed": x }));
        }
        self.fill_player_menus();
    }
    fn player_speed(&self) -> f64 {
        let ch = self.settings["channelSpeed"][&self.watch.video.channel_id].as_f64();
        if self.settings["speedPerChannel"].as_bool().unwrap_or(true) { ch.unwrap_or_else(|| self.num("speed", 1.0)) } else { self.num("speed", 1.0) }
    }

    fn pick(&mut self, menu: &str, key: &str) {
        if menu == "main" { self.pick_main(key); return; }
        if self.pick_sub(menu, key) { return; }
        let p_win = self.w.clone_strong(); let p = p_win.global::<Player>();
        match menu {
            "quality" => { self.player.set_height(key.parse().unwrap_or(0)); p.set_menu("".into()); }
            "speed" => {
                let x: f64 = key.parse().unwrap_or(1.0);
                self.pick_speed(x);
                p.set_menu("".into());
            }
            "captions" => {
                if key == "in" {
                    // the languages, in the same box; the app's own first
                    let mine = crate::keep::language();
                    let mut l: Vec<&(&str, &str)> = prefs::LANGS.iter().collect();
                    l.sort_by_key(|x| x.0 != mine);
                    p.set_caption_options(model(l.iter().map(|(k, n)| MenuOption { key: format!("in:{k}").into(), label: (*n).into(), icon: "".into(), on: self.watch.caption_in == *k }).collect()));
                    return;
                }
                if let Some(l) = key.strip_prefix("in:") { self.captions_in(l.to_owned()); }
                else if key == "off" { self.captions_off(); } else if let Ok(i) = key.parse::<usize>() { self.load_captions(i); }
                p.set_menu("".into());
            }
            "audio" => { self.player.set_audio_lang(Some(key.to_string())); p.set_menu("".into()); }
            "loop" => { let on = !p.get_loop(); p.set_loop(on); self.player.set_loop(on); }
            _ => {}
        }
        self.fill_player_menus();
    }

    pub(crate) fn load_captions(&mut self, i: usize) {
        let Some(s) = self.player.stream() else { return };
        let Some(c) = s.captions.get(i) else { return };
        let url = if c.url.contains("fmt=") { c.url.clone() } else { format!("{}&fmt=vtt", c.url) };
        self.watch.caption = Some(i);
        self.watch.caption_in.clear();
        self.w.global::<Player>().set_captions_on(true);
        let lang = c.lang.clone();
        let wg = self.wgen;
        let _ = engine::call_raw("settingsPatch", json!({ "patch": { "captionLang": lang.split('-').next().unwrap_or("") } }));
        bg(move || engine::call::<String>("captionText", json!({ "url": url })).unwrap_or_default(), move |u, t| {
            if u.wgen != wg { return; }
            u.watch.cues = parse_vtt(&t);
            u.fill_player_menus();
        });
        self.fill_player_menus();
    }

    fn captions_off(&mut self) {
        self.watch.caption = None;
        self.watch.caption_in.clear();
        self.watch.cues.clear();
        let p_win = self.w.clone_strong(); let p = p_win.global::<Player>();
        p.set_caption("".into());
        p.set_captions_on(false);
        self.fill_player_menus();
    }

    pub fn toggle_captions(&mut self) {
        if self.watch.caption.is_some() || !self.watch.caption_in.is_empty() { self.captions_off(); self.patch(json!({ "captions": false })); return; }
        let Some(s) = self.player.stream() else { return };
        if s.captions.is_empty() { return; }
        let want = self.text("captionLang");
        let i = s.captions.iter().position(|c| !want.is_empty() && c.lang.starts_with(&want)).or_else(|| s.captions.iter().position(|c| !c.auto)).unwrap_or(0);
        self.load_captions(i);
        self.patch(json!({ "captions": true }));
    }

    pub fn toggle_mute(&mut self) {
        let p_win = self.w.clone_strong(); let p = p_win.global::<Player>();
        let on = !p.get_muted();
        p.set_muted(on);
        self.player.set_muted(on);
    }

    /// the moments' dots on the seek bar
    fn fill_moments(&mut self) {
        let len = self.len_ms();
        let ats: Vec<f32> = if len <= 0 { vec![] } else {
            self.watch.moments.iter().filter(|m| m.0 < len).map(|m| m.0 as f32 / len as f32).collect()
        };
        self.w.global::<Player>().set_moments(model(ats));
    }

    /// the storyboard's picture of where the pointer is over the seek bar
    fn hover_bar(&mut self, f: f32) {
        let len = self.len_ms();
        let ms = (f as f64 * len as f64) as i64;
        let p_win = self.w.clone_strong(); let p = p_win.global::<Player>();
        let peak = self.watch.details.as_ref().and_then(|d| d.heat.as_ref()).and_then(|h| h.peak_ms);
        let hot = peak.map(|pk| (ms - pk).abs() <= (len * 12 / 1000).max(2000)).unwrap_or(false);
        // a moment from the comments near the pointer: what was said there (Moments.near: within 1.5% of the bar, 3 s at least)
        let reach = (len * 15 / 1000).max(3000);
        let said = self.watch.moments.iter().filter(|m| (m.0 - ms).abs() <= reach).min_by_key(|m| (m.0 - ms).abs())
            .map(|m| if m.2 > 1 { format!("{} (+{})", m.1, m.2 - 1) } else { m.1.clone() });
        let title = if let Some(s) = said { s } else if hot { trs("Most replayed") } else { self.watch.chapters.iter().rev().find(|c| c.start_ms <= ms).map(|c| c.title.clone()).unwrap_or_default() };
        p.set_preview_title(title.into());
        p.set_preview_time(dur(ms / 1000).into());
        let Some(spec) = self.watch.stream.as_ref().and_then(|s| s.storyboard.clone()) else { return };
        self.watch.hover += 1;
        let (n, wg) = (self.watch.hover, self.wgen);
        bg(move || engine::call_raw("storyboard", json!({ "spec": spec, "ms": ms, "dur": len })).unwrap_or(Value::Null), move |u, r| {
            if u.wgen != wg || u.watch.hover != n || r.is_null() { return; }
            let url = r["url"].as_str().unwrap_or("").to_string();
            let (col, row, w, h) = (r["col"].as_i64().unwrap_or(0) as u32, r["row"].as_i64().unwrap_or(0) as u32, r["w"].as_i64().unwrap_or(0) as u32, r["h"].as_i64().unwrap_or(0) as u32);
            if url.is_empty() || w == 0 || h == 0 { return; }
            crate::thumbs::load(crate::thumbs::https(&url), true, move |sheet| {
                // one picture of the sheet
                let (sw, sh) = (sheet.width(), sheet.height());
                let (x0, y0) = (col * w, row * h);
                if x0 + w > sw || y0 + h > sh { return; }
                let src = sheet.as_slice();
                let mut out = slint::SharedPixelBuffer::<slint::Rgba8Pixel>::new(w, h);
                {
                    let dst = out.make_mut_slice();
                    for y in 0..h {
                        let a = ((y0 + y) * sw + x0) as usize;
                        dst[(y * w) as usize..((y + 1) * w) as usize].copy_from_slice(&src[a..a + w as usize]);
                    }
                }
                let _ = slint::invoke_from_event_loop(move || with(move |u| if u.watch.hover == n { u.put_image(Img::Preview, Image::from_rgba8(out)); }));
            });
        });
    }

    // ------------------------------------------------------------------ the buttons under the video
    fn subscribe_watch(&mut self) {
        let w_win = self.w.clone_strong(); let w = w_win.global::<Watch>();
        let on = !w.get_subbed();
        let (id, name) = (self.watch.video.channel_id.clone(), w.get_channel().to_string());
        if id.is_empty() { return; }
        let _ = engine::call_raw("subscribe", json!({ "id": id, "name": name, "thumb": self.watch.channel_thumb, "on": on }));
        self.refresh_store(true);
        w.set_subbed(on);
        let s_win = self.w.clone_strong(); let s = s_win.global::<Shorts>();
        s.set_subbed(on);
    }

    fn like(&mut self, dislike: bool) {
        let v = self.watch.video.clone();
        if dislike {
            let on = !self.in_list("dislikes", &v.id);
            if on && self.in_list("likes", &v.id) { self.set_in_list("likes", &v, false); }
            self.set_in_list("dislikes", &v, on);
        } else {
            let on = !self.in_list("likes", &v.id);
            if on && self.in_list("dislikes", &v.id) { self.set_in_list("dislikes", &v, false); }
            self.set_in_list("likes", &v, on);
            if on { self.toast(&trs("Added to Liked videos")); }
        }
        self.fill_marks();
        let s_win = self.w.clone_strong(); let s = s_win.global::<Shorts>();
        s.set_liked(self.in_list("likes", &v.id));
        s.set_disliked(self.in_list("dislikes", &v.id));
    }

    fn related_or_queue(&self, id: &str) -> Option<Video> {
        self.watch.related.iter().chain(self.watch.queue.iter()).find(|v| v.id == id).cloned()
    }

    // ------------------------------------------------------------------ Shorts
    pub fn show_shorts(&mut self) {
        self.leave_song();
        self.shorts.active = true;
        let s_win = self.w.clone_strong(); let s = s_win.global::<Shorts>();
        s.set_error("".into());
        if self.shorts.list.is_empty() || !self.shorts.started_with {
            self.shorts.list.clear();
            self.shorts.at = 0;
            s.set_loading(true);
            let gen = self.gen;
            bg(|| engine::call::<Vec<Video>>("shortsFeed", json!({ "n": 10 })), move |u, r| {
                if u.gen != gen { return; }
                let s_win = u.w.clone_strong(); let s = s_win.global::<Shorts>();
                s.set_loading(false);
                match r {
                    Ok(vs) if !vs.is_empty() => { u.shorts.list = vs; u.play_short(0); }
                    Ok(_) => s.set_error(tr("No Shorts found")),
                    Err(e) => s.set_error(e.text.into()),
                }
            });
        } else {
            let at = self.shorts.at;
            self.play_short(at);
        }
        self.shorts.started_with = false;
    }

    fn play_short(&mut self, i: usize) {
        let Some(v) = self.shorts.list.get(i).cloned() else { return };
        self.left_watch();
        self.player.stop();
        self.shorts.at = i;
        self.wgen += 1;
        let wg = self.wgen;
        self.watch.video = Video { short: true, ..v.clone() };
        self.watch.counted_start = false;
        self.watch.pending_ms = 0;
        self.watch.watched_ms = 0;
        self.watch.last_pos = 0;
        self.watch.cues.clear();
        self.watch.sponsor.clear();
        self.watch.chapters.clear();
        let s_win = self.w.clone_strong(); let s = s_win.global::<Shorts>();
        s.set_title(v.title.clone().into());
        s.set_channel(v.author.clone().into());
        s.set_avatar(Image::default());
        s.set_likes("".into());
        s.set_comments("".into());
        s.set_has_prev(i > 0);
        s.set_liked(self.in_list("likes", &v.id));
        s.set_disliked(self.in_list("dislikes", &v.id));
        s.set_subbed(self.lib["subs"][&v.channel_id].is_object());
        s.set_error("".into());
        self.image(&v.avatar, Img::ShortsAvatar);
        let p_win = self.w.clone_strong(); let p = p_win.global::<Player>();
        p.set_picture(Image::default());
        p.set_has_picture(false);
        p.set_caption("".into());
        let id = v.id.clone();
        bg(move || engine::call::<Stream>("stream", json!({ "id": id })), move |u, r| {
            if u.wgen != wg { return; }
            match r {
                Ok(st) => {
                    let st = Arc::new(st);
                    if u.watch.video.channel_id.is_empty() { u.watch.video.channel_id = st.channel_id.clone(); }
                    if u.watch.video.title.is_empty() { u.w.global::<Shorts>().set_title(st.title.clone().into()); u.watch.video.title = st.title.clone(); }
                    if u.watch.video.author.is_empty() { u.w.global::<Shorts>().set_channel(st.author.clone().into()); u.watch.video.author = st.author.clone(); }
                    u.watch.stream = Some(st.clone());
                    u.play_stream(st, false, true);
                    // the next one's addresses, so it begins at once (the engine keeps them)
                    if let Some(n) = u.shorts.list.get(u.shorts.at + 1).map(|v| v.id.clone()) {
                        std::thread::spawn(move || { let _ = engine::call_raw("stream", json!({ "id": n })); });
                    }
                }
                Err(e) => u.w.global::<Shorts>().set_error(e.text.into()),
            }
        });
        let id = v.id.clone();
        bg(move || engine::call::<Details>("details", json!({ "id": id })), move |u, r| {
            if u.wgen != wg { return; }
            let Ok(d) = r else { return };
            let s_win = u.w.clone_strong(); let s = s_win.global::<Shorts>();
            s.set_likes(d.likes_text.clone().into());
            s.set_comments(d.comments_count.clone().into());
            if !d.author.is_empty() { s.set_channel(d.author.clone().into()); }
            if u.watch.video.channel_id.is_empty() { u.watch.video.channel_id = d.channel_id.clone(); }
            s.set_subbed(u.lib["subs"][&u.watch.video.channel_id].is_object());
            u.watch.channel_thumb = d.avatar.clone();
            u.image(&d.avatar, Img::ShortsAvatar);
        });
        // the next ones, before they are needed
        if i + 3 >= self.shorts.list.len() && !self.shorts.loading {
            self.shorts.loading = true;
            let skip: Vec<String> = self.shorts.list.iter().map(|v| v.id.clone()).collect();
            let seeds: Vec<String> = self.shorts.list.iter().rev().take(3).map(|v| v.id.clone()).collect();
            bg(move || engine::call::<Vec<Video>>("shortsFeed", json!({ "n": 10, "skip": skip, "seeds": seeds })).unwrap_or_default(), move |u, vs| {
                u.shorts.loading = false;
                for v in vs { if !u.shorts.list.iter().any(|x| x.id == v.id) { u.shorts.list.push(v); } }
            });
        }
    }

    fn short_step(&mut self, d: i32) {
        let at = self.shorts.at as i32 + d;
        if at < 0 { return; }
        if at as usize >= self.shorts.list.len() { self.more_shorts(true); return; }
        self.play_short(at as usize);
        // a few from the end: more from the Shorts feed, as YouTube's keeps coming
        if self.shorts.at + 3 >= self.shorts.list.len() { self.more_shorts(false); }
    }

    /// more Shorts after the list (the feed, without the ones already in it); [go] plays the first new one
    fn more_shorts(&mut self, go: bool) {
        if self.shorts.loading { return; }
        self.shorts.loading = true;
        let gen = self.gen;
        let skip: Vec<String> = self.shorts.list.iter().map(|v| v.id.clone()).collect();
        let seeds: Vec<String> = self.shorts.list.iter().rev().take(3).map(|v| v.id.clone()).collect();
        bg(move || engine::call::<Vec<Video>>("shortsFeed", json!({ "n": 10, "skip": skip, "seeds": seeds })).unwrap_or_default(), move |u, vs| {
            u.shorts.loading = false;
            if u.gen != gen || !u.shorts.active { return; }
            let before = u.shorts.list.len();
            for v in vs {
                if !u.shorts.list.iter().any(|x| x.id == v.id) && u.keep(&v, "shorts-feed") { u.shorts.list.push(v); }
            }
            if go && u.shorts.list.len() > before { u.play_short(before); }
        });
    }

    pub fn leave_shorts(&mut self) {
        self.left_watch();
        self.shorts.active = false;
        self.player.stop();
        self.watch.video = Video::default();
    }
}

/// the times in a comment ("2:31 this part"), as Moments.kt's TIME: [h:]m:ss, not inside a longer number or time
fn times_in(t: &str) -> Vec<i64> {
    let b: Vec<char> = t.chars().collect();
    let mut out = vec![];
    let mut i = 0;
    while i < b.len() {
        if !b[i].is_ascii_digit() || (i > 0 && (b[i - 1].is_ascii_digit() || b[i - 1] == ':')) { i += 1; continue; }
        // up to three groups of digits joined by ':'
        let mut groups: Vec<String> = vec![];
        let mut j = i;
        loop {
            let st = j;
            while j < b.len() && b[j].is_ascii_digit() { j += 1; }
            groups.push(b[st..j].iter().collect());
            if j + 1 < b.len() && b[j] == ':' && b[j + 1].is_ascii_digit() && groups.len() < 4 { j += 1; } else { break; }
        }
        let ends_clean = j >= b.len() || !(b[j] == ':' || b[j].is_ascii_digit());
        let ok = ends_clean && (groups.len() == 2 || groups.len() == 3)
            && groups[0].len() <= 2 && groups[1..].iter().all(|g| g.len() == 2 || (groups.len() == 3 && g.len() <= 2))
            && groups.last().map(|g| g.len() == 2 && g.as_bytes()[0] <= b'5').unwrap_or(false);
        if ok {
            let n: Vec<i64> = groups.iter().map(|g| g.parse().unwrap_or(0)).collect();
            let (h, m, s) = if n.len() == 3 { (n[0], n[1], n[2]) } else { (0, n[0], n[1]) };
            out.push(((h * 60 + m) * 60 + s) * 1000);
        }
        i = j.max(i + 1);
    }
    out
}

/// moments from the top comments (Moments.kt of): a comment with one or two times; near ones (4 s) count as one
fn moments_of(cs: &[Comment]) -> Vec<(i64, String, i32)> {
    let mut found: Vec<(i64, String, i32)> = vec![];
    for c in cs {
        let mut ts = times_in(&c.text);
        if ts.is_empty() || ts.len() > 2 { continue; }
        ts.dedup();
        let words = c.text.split_whitespace().collect::<Vec<_>>().join(" ");
        let said = if words.chars().count() > 90 { format!("{}…", words.chars().take(88).collect::<String>().trim_end()) } else { words };
        for t in ts { found.push((t, said.clone(), 1)); }
    }
    found.sort_by_key(|m| m.0);
    let mut out: Vec<(i64, String, i32)> = vec![];
    for m in found {
        match out.last_mut() {
            Some(l) if m.0 - l.0 <= 4000 => l.2 += 1,
            _ => out.push(m),
        }
    }
    out
}

fn count(n: i64) -> String {
    if n >= 1_000_000 { format!("{:.1}M", n as f64 / 1e6).replace(".0M", "M") }
    else if n >= 1_000 { format!("{:.1}K", n as f64 / 1e3).replace(".0K", "K") }
    else { n.to_string() }
}

pub fn wire(w: &AppWindow) {
    let p = w.global::<Player>();
    p.on_toggle(|| with(|u| u.player.toggle()));
    p.on_seek(|f| with(move |u| { let len = u.len_ms(); u.seek_to((f as f64 * len as f64) as i64); }));
    p.on_seek_by(|s| with(move |u| { let pos = u.whereabouts().0; u.seek_to((pos + s as i64 * 1000).max(0)); }));
    p.on_hover_bar(|f| with(move |u| u.hover_bar(f)));
    p.on_volume_to(|v| with(move |u| {
        let p_win = u.w.clone_strong(); let p = p_win.global::<Player>();
        p.set_volume(v);
        p.set_muted(false);
        u.player.set_muted(false);
        u.player.set_volume(v as f64);
        u.watch.volume_dirty = Some(Instant::now());
    }));
    p.on_toggle_mute(|| with(|u| u.toggle_mute()));
    p.on_next(|| with(|u| u.next()));
    p.on_previous(|| with(|u| u.previous()));
    p.on_pick(|m, k| { let (m, k) = (m.to_string(), k.to_string()); with(move |u| u.pick(&m, &k)) });
    p.on_toggle_captions(|| with(|u| u.toggle_captions()));
    p.on_toggle_full(|| with(|u| { let on = !u.w.global::<Nav>().get_full_screen(); u.set_full(on); }));
    p.on_toggle_theater(|| with(|u| { let p_win = u.w.clone_strong(); let p = p_win.global::<Player>(); let on = !p.get_theater(); p.set_theater(on); u.patch(json!({ "theater": on })); }));
    p.on_toggle_autoplay(|| with(|u| { let p_win = u.w.clone_strong(); let p = p_win.global::<Player>(); let on = !p.get_autoplay(); p.set_autoplay(on);
        // Calm mode keeps it off; switching it on ends Calm mode too (#186)
        if on { u.patch(json!({ "autoplay": true, "calm": false })); } else { u.patch(json!({ "autoplay": false })); }
        u.toast(&trs(if on { "Autoplay is on" } else { "Autoplay is off" })); }));

    p.on_ctx(|w| { let w = w.to_string(); with(move |u| u.ctx(&w)) });
    p.on_speed_wheel(|d| with(move |u| { let x = ((u.player_speed_now() * 10.0).round() + d as f64).clamp(1.0, 40.0) / 10.0; u.pick_speed(x); }));
    p.on_speed_reset(|| with(|u| u.pick_speed(1.0)));
    p.on_pic_set(|i, v| with(move |u| u.pic_set(i as usize, v)));
    p.on_pic_look_set(|l| { let l = l.to_string(); with(move |u| u.pic_look(&l)) });
    p.on_boost_set(|x| with(move |u| { u.player.set_boost(x); u.w.global::<Player>().set_boost(x); }));
    p.on_replay(|| with(|u| {
        if !u.w.global::<Player>().get_error().is_empty() { u.try_again(); return; }
        u.seek_to(0); u.player.play(); u.watch.ended_handled = false; }));

    let wt = w.global::<Watch>();
    wt.on_close_transcript(|| with(|u| { u.watch.menu.transcript = false; u.w.global::<Watch>().set_transcript_open(false); }));
    wt.on_open_transcript(|| with(|u| u.pick_main("transcript")));
    wt.on_seek_ms(|ms| with(move |u| { u.player.seek(ms as i64); u.player.play(); }));
    wt.on_subscribe(|| with(|u| u.subscribe_watch()));
    wt.on_like(|| with(|u| u.like(false)));
    wt.on_dislike(|| with(|u| u.like(true)));
    wt.on_save(|| with(|u| {
        let v = u.watch.video.clone();
        let on = !u.in_list("wl", &v.id);
        u.set_in_list("wl", &v, on);
        u.fill_marks();
        u.toast(&trs(if on { "Saved to Watch later" } else { "Removed from Watch later" }));
    }));
    wt.on_add_to_playlist(|x, y| with(move |u| { let v = u.watch.video.clone(); u.add_to_menu(v, x, y); }));
    wt.on_share(|| with(|u| {
        let pos = u.player.state().pos_ms / 1000;
        let id = u.watch.video.id.clone();
        crate::copy_text(&if pos > 5 { format!("https://youtu.be/{id}?t={pos}") } else { format!("https://youtu.be/{id}") });
        u.toast(&trs("Link copied"));
    }));
    wt.on_open(|it| {
        let id = it.id.to_string();
        with(move |u| if let Some(v) = u.related_or_queue(&id) { u.open_video(v, None) })
    });
    wt.on_open_channel(|| with(|u| {
        let (id, name) = (u.watch.video.channel_id.clone(), u.w.global::<Watch>().get_channel().to_string());
        if !id.is_empty() { u.go(Screen::Channel { id, name, tab: String::new() }); }
    }));
    wt.on_open_comment_author(|id, name| { let (id, name) = (id.to_string(), name.to_string()); with(move |u| if !id.is_empty() { u.go(Screen::Channel { id, name, tab: String::new() }) }) });
    wt.on_menu(|it, x, y| { let id = it.id.to_string(); with(move |u| if let Some(v) = u.related_or_queue(&id) { u.video_menu(v, x, y) }) });
    // only while the watch page is on screen: its hidden scroll view (the mini player playing) asks on and on otherwise
    wt.on_more_related(|| with(|u| if u.w.global::<Nav>().get_page() == "watch" { u.more_related() }));
    wt.on_more_comments(|| with(|u| { MORE_CALLS.fetch_add(1, std::sync::atomic::Ordering::Relaxed); if u.w.global::<Nav>().get_page() != "watch" { return; } if let Some(t) = u.watch.comments_next.take() { u.load_comments(t, true); } }));
    wt.on_replies(|id| { let id = id.to_string(); with(move |u| u.replies(&id)) });
    wt.on_sort_comments(|k| {
        let k = k.to_string();
        with(move |u| {
            let w_win = u.w.clone_strong(); let w = w_win.global::<Watch>();
            let sorts: Vec<ListChipW> = u.watch.sorts.iter().map(|s| ListChipW { key: s.second.clone().into(), label: s.first.clone().into(), selected: s.second == k }).collect();
            w.set_comment_sorts(ModelRc::new(VecModel::from(sorts)));
            u.load_comments(k, false);
        })
    });
    wt.on_seek_text(|t| { let t = t.to_string(); with(move |u| if let Some(ms) = parse_time(&t) { u.player.seek(ms); u.player.play(); }) });
    wt.on_cancel_up_next(|| with(|u| { u.watch.up_next = None; u.watch.up_next_off = true; u.w.global::<Watch>().set_up_next("".into()); }));
    wt.on_play_up_next(|| with(|u| if let Some((v, _)) = u.watch.up_next.take() { u.w.global::<Watch>().set_up_next("".into()); u.open_video(v, None); }));
    wt.on_toggle_shuffle(|| with(|u| {
        u.watch.shuffle = !u.watch.shuffle;
        if u.watch.shuffle {
            let cur = u.watch.video.clone();
            let mut rest: Vec<Video> = u.watch.queue.iter().filter(|v| v.id != cur.id).cloned().collect();
            shuffle_vec(&mut rest);
            u.watch.queue = std::iter::once(cur).chain(rest).collect();
            u.watch.queue_at = 0;
        }
        u.fill_queue();
    }));
    wt.on_toggle_loop(|| with(|u| { u.watch.loop_list = !u.watch.loop_list; u.fill_queue(); }));
    wt.on_close_queue(|| with(|u| { u.watch.queue.clear(); u.fill_queue(); }));

    let s = w.global::<Shorts>();
    s.on_next(|| with(|u| u.short_step(1)));
    s.on_prev(|| with(|u| u.short_step(-1)));
    s.on_like(|| with(|u| u.like(false)));
    s.on_dislike(|| with(|u| u.like(true)));
    s.on_subscribe(|| with(|u| u.subscribe_watch()));
    s.on_open_channel(|| with(|u| {
        let (id, name) = (u.watch.video.channel_id.clone(), u.watch.video.author.clone());
        if !id.is_empty() { u.go(Screen::Channel { id, name, tab: String::new() }); }
    }));
    s.on_share(|| with(|u| { crate::copy_text(&format!("https://youtube.com/shorts/{}", u.watch.video.id)); u.toast(&trs("Link copied")); }));
    s.on_open_full(|| with(|u| { let v = u.watch.video.clone(); u.leave_shorts(); u.open_video(Video { short: false, ..v }, None); }));
}

