//! What the player does under the hand: the picture over the seek bar, the signs over the picture (volume, speed, play),
//! held down twice as fast, picture by picture, the size of the captions, the notes that can be undone, the next video
//! asked for before this one ends, and trying again by itself when the connection was gone.

use std::time::{Duration, Instant};

use serde_json::{json, Value};
use slint::{ComponentHandle, Image};

use crate::icons::icon;
use crate::models::Video;
use crate::thumbs::{self, Pixels};
use crate::{bg, bridge, dur, engine, trs, with, Player, Ui};

/// what the button of a note does
#[derive(Clone, Copy, Debug, PartialEq)]
pub enum Act { Restart, Back(i64) }

/// a piece of a storyboard's sheet
#[derive(Clone, Debug, Default, PartialEq)]
struct Piece { sheet: String, x: u32, y: u32, w: u32, h: u32 }

#[derive(Default)]
pub struct Stage {
    /// the sheet last loaded, the one on its way, and the piece wanted and shown
    sheet: Option<(String, Pixels)>,
    coming: String,
    want: Piece,
    shown: Piece,
    note: Option<(Act, Instant)>,
    /// it played when it was held down
    played: bool,
    /// the video whose next one was asked for already
    warmed: String,
    /// tried again by itself: which video, how often, and whether a try is under way
    again: (String, usize, bool),
}

const SIZES: &[i64] = &[50, 75, 100, 150, 200];
/// seconds until it is tried again by itself
const WAITS: &[u64] = &[3, 6, 12, 25, 45, 60];

fn cut(sheet: &Pixels, p: &Piece) -> Option<Pixels> {
    let (sw, sh) = (sheet.width(), sheet.height());
    if p.w == 0 || p.h == 0 || p.x + p.w > sw || p.y + p.h > sh { return None; }
    let mut out = Pixels::new(p.w, p.h);
    let (from, to) = (sheet.as_slice(), out.make_mut_slice());
    for (y, line) in to.chunks_exact_mut(p.w as usize).enumerate() {
        let a = (p.y as usize + y) * sw as usize + p.x as usize;
        line.copy_from_slice(&from[a..a + p.w as usize]);
    }
    Some(out)
}

/// the next of [all] above or below [now]
fn next_of(all: &[i64], now: i64, by: i32) -> i64 {
    let found = if by > 0 { all.iter().find(|x| **x > now) } else { all.iter().rev().find(|x| **x < now) };
    found.copied().unwrap_or(if by > 0 { all[all.len() - 1] } else { all[0] })
}

impl Ui {
    /// a new video: nothing of the old one stays over the picture
    pub(crate) fn stage_new_video(&mut self, v: &Video) {
        let s = &mut self.watch.stage;
        s.note = None;
        s.want = Piece::default();
        s.shown = Piece::default();
        if s.again.0 != v.id { s.again = (v.id.clone(), 0, false); }
        let w = self.w.clone_strong(); let p = w.global::<Player>();
        p.set_note("".into());
        p.set_scrubbing(false);
        p.set_holding(false);
        p.set_zoom(1.0); p.set_pan_x(0.0); p.set_pan_y(0.0);
        // (the card it was opened from had it: no black in between)
        let still = thumbs::have(&v.thumb()).map(Image::from_rgba8).unwrap_or_default();
        p.set_poster(still.clone());
        self.w.global::<crate::Watch>().set_still(still);
        self.w.global::<crate::Watch>().set_beside(if self.text("sideTab") == "comments" { 2 } else { 0 });
        let wg = self.wgen;
        thumbs::load(v.thumb(), false, Box::new(move |px| { let _ = slint::invoke_from_event_loop(move || with(move |u| if u.wgen == wg { let still = Image::from_rgba8(px); u.w.global::<crate::Watch>().set_still(still.clone()); u.w.global::<Player>().set_poster(still); })); }));
    }

    // ------------------------------------------------------------------ signs over the picture
    /// told over the picture for a second; [level] below 0: no bar
    pub(crate) fn osd(&self, d: &str, text: &str, level: f32) {
        let p = self.w.global::<Player>();
        p.set_osd_icon(if d.is_empty() { "".into() } else { icon(d).into() });
        p.set_osd_text(text.into());
        p.set_osd_level(level);
        p.set_osd_tick(p.get_osd_tick().wrapping_add(1));
    }

    fn bezel(&self, d: &str) {
        let p = self.w.global::<Player>();
        p.set_bezel_icon(icon(d).into());
        p.set_bezel_tick(p.get_bezel_tick().wrapping_add(1));
    }

    /// play or pause by hand
    pub(crate) fn press_play(&mut self) {
        if self.player.stream().is_none() { return; }
        let st = self.player.state();
        let stops = self.player.wants() && !st.ended && st.error.is_none();
        self.player.toggle();
        self.bezel(if stops { "pause-fill" } else { "play-arrow-fill" });
    }

    pub(crate) fn volume_step(&mut self, by: i32) {
        let w = self.w.clone_strong(); let p = w.global::<Player>();
        let now = if p.get_muted() { 0.0 } else { p.get_volume() };
        let v = ((now * 100.0).round() as i32 + by).clamp(0, 100) as f32 / 100.0;
        p.set_volume(v);
        p.set_muted(false);
        self.player.set_muted(false);
        self.player.set_volume(v as f64);
        self.watch.volume_dirty = Some(Instant::now());
        self.osd(if v == 0.0 { "volume-off-fill" } else if v < 0.5 { "volume-down-fill" } else { "volume-up-fill" }, &format!("{}%", (v * 100.0).round()), v);
    }

    /// held down: twice as fast; let go: as before
    pub(crate) fn hold(&mut self, on: bool) {
        let w = self.w.clone_strong(); let p = w.global::<Player>();
        if !on {
            if !p.get_holding() { return; }
            p.set_holding(false);
            self.player.rush(self.player_speed_now());
            if !self.watch.stage.played { self.player.pause(); }
            return;
        }
        let st = self.player.state();
        if self.player.stream().is_none() || p.get_live() || p.get_holding() || st.ended || st.error.is_some() { return; }
        self.watch.stage.played = self.player.wants();
        if !self.watch.stage.played { self.player.play(); }
        let x = (self.player_speed_now() * 2.0).clamp(2.0, 4.0);
        self.player.rush(x);
        p.set_hold_text(format!("{x}x").into());
        p.set_holding(true);
    }

    /// paused: one picture on or back
    pub(crate) fn picture_step(&mut self, back: bool) {
        if self.watch.stream.as_ref().is_some_and(|s| s.live) { return; }
        self.player.step(back);
    }

    pub(crate) fn caption_step(&mut self, by: i32) {
        let x = next_of(SIZES, self.num("captionSize", 100.0) as i64, by);
        self.w.global::<Player>().set_caption_scale(x as f32 / 100.0);
        self.patch(json!({ "captionSize": x }));
        self.osd("closed-caption-fill", &format!("{x}%"), -1.0);
    }

    pub(crate) fn unzoom(&mut self) {
        let w = self.w.clone_strong(); let p = w.global::<Player>();
        if p.get_zoom() == 1.0 { return; }
        p.set_zoom(1.0); p.set_pan_x(0.0); p.set_pan_y(0.0);
        self.osd("fullscreen", "100%", -1.0);
    }

    /// the next quality below the one playing
    pub(crate) fn lower_quality(&mut self) {
        let Some(s) = self.player.stream() else { return };
        let now = self.playing_height();
        if let Some(h) = s.video.iter().map(|f| f.height).filter(|h| *h > 0 && *h < now).max() {
            self.player.set_height(h);
            self.osd("high-quality", &format!("{h}p"), -1.0);
            self.fill_player_menus();
        }
    }

    // ------------------------------------------------------------------ notes with a button
    pub(crate) fn note(&mut self, text: &str, button: &str, act: Act, secs: u64) {
        self.watch.stage.note = Some((act, Instant::now() + Duration::from_secs(secs)));
        let p = self.w.global::<Player>();
        p.set_note(text.into());
        p.set_note_act(button.into());
    }

    pub(crate) fn note_press(&mut self) {
        let Some((act, _)) = self.watch.stage.note.take() else { return };
        self.w.global::<Player>().set_note("".into());
        match act {
            Act::Restart => self.seek_to(0),
            Act::Back(ms) => self.seek_to(ms),
        }
    }

    // ------------------------------------------------------------------ ten times a second
    pub(crate) fn stage_tick(&mut self, pos: i64, len: i64) {
        if self.watch.stage.note.as_ref().is_some_and(|n| Instant::now() > n.1) {
            self.watch.stage.note = None;
            self.w.global::<Player>().set_note("".into());
        }
        // the next one's addresses are asked for shortly before this one ends: it begins without a wait
        if len < 60_000 || len - pos > 25_000 || !self.player.wants() || self.watch.stage.warmed == self.watch.video.id { return; }
        self.watch.stage.warmed = self.watch.video.id.clone();
        if let Some(v) = self.comes_next() { bg(move || { let _ = engine::call_raw("stream", json!({ "id": v.id })); }, |_, _| {}); }
    }

    /// what plays by itself after this one, if anything
    fn comes_next(&self) -> Option<Video> {
        let w = &self.watch;
        if self.shorts.active || w.up_next_off || self.w.global::<Player>().get_loop() { return None; }
        if !w.queue.is_empty() && (w.queue_at + 1 < w.queue.len() || w.loop_list) { return w.queue.get((w.queue_at + 1) % w.queue.len()).cloned(); }
        if !self.settings["autoplay"].as_bool().unwrap_or(true) { return None; }
        w.related.iter().find(|v| !v.live && self.watched(&v.id) < 0.9).cloned()
    }

    // ------------------------------------------------------------------ the connection was gone
    /// Said to have failed: tried again by itself, later each time, while its page is open. [anew]: it never came as far
    /// as the player.
    pub(crate) fn later_again(&mut self, anew: bool) {
        let id = self.watch.video.id.clone();
        let a = &mut self.watch.stage.again;
        if a.0 != id { *a = (id.clone(), 0, false); }
        if a.2 || a.1 >= WAITS.len() || id.is_empty() { return; }
        let wait = WAITS[a.1];
        a.1 += 1;
        a.2 = true;
        let wg = self.wgen;
        slint::Timer::single_shot(Duration::from_secs(wait), move || with(move |u| {
            if u.watch.stage.again.0 == id { u.watch.stage.again.2 = false; }
            if u.wgen != wg || u.w.global::<Player>().get_error().is_empty() { return; }
            if anew { u.show_watch(&id); } else { u.try_again(); }
        }));
    }

    /// it plays well: counted anew when it fails the next time
    pub(crate) fn plays_well(&mut self) { self.watch.stage.again.1 = 0; }

    // ------------------------------------------------------------------ the picture over the seek bar
    pub(crate) fn hover_bar(&mut self, f: f32) {
        let len = self.len_ms();
        let ms = (f as f64 * len as f64) as i64;
        let w = self.w.clone_strong(); let p = w.global::<Player>();
        let peak = self.watch.details.as_ref().and_then(|d| d.heat.as_ref()).and_then(|h| h.peak_ms);
        let hot = peak.is_some_and(|pk| (ms - pk).abs() <= (len * 12 / 1000).max(2000));
        // a moment from the comments near the pointer: what was said there (Moments.near: within 1.5% of the bar, 3 s at least)
        let reach = (len * 15 / 1000).max(3000);
        let said = self.watch.moments.iter().filter(|m| (m.0 - ms).abs() <= reach).min_by_key(|m| (m.0 - ms).abs())
            .map(|m| if m.2 > 1 { format!("{} (+{})", m.1, m.2 - 1) } else { m.1.clone() });
        let title = if let Some(s) = said { s } else if hot { trs("Most replayed") } else { self.watch.chapters.iter().rev().find(|c| c.start_ms <= ms).map(|c| c.title.clone()).unwrap_or_default() };
        p.set_preview_title(title.into());
        p.set_preview_time(dur(ms / 1000).into());
        let Some(b) = self.watch.stream.as_ref().and_then(|s| s.storyboard.as_ref()).map(|spec| bridge::board(spec, ms, len)).filter(|b| !b.is_null()) else { return };
        let n = |k: &str| b[k].as_i64().unwrap_or(0).max(0) as u32;
        let url = b["url"].as_str().unwrap_or("");
        if url.is_empty() { return; }
        let want = Piece { sheet: thumbs::https(url), x: n("col") * n("w"), y: n("row") * n("h"), w: n("w"), h: n("h") };
        self.watch.stage.want = want.clone();
        self.put_piece();
        // its sheet isn't here: asked for once, however far the pointer moves on it
        let s = &mut self.watch.stage;
        if s.sheet.as_ref().is_some_and(|x| x.0 == want.sheet) || s.coming == want.sheet { return; }
        s.coming = want.sheet.clone();
        let wg = self.wgen;
        thumbs::load(want.sheet.clone(), true, Box::new(move |px| { let _ = slint::invoke_from_event_loop(move || with(move |u| {
            if u.watch.stage.coming == want.sheet { u.watch.stage.coming.clear(); }
            if u.wgen != wg || u.watch.stage.want.sheet != want.sheet { return; }
            u.watch.stage.sheet = Some((want.sheet, px));
            u.put_piece();
        })); }));
    }

    /// the piece wanted, when its sheet is here
    fn put_piece(&mut self) {
        let s = &mut self.watch.stage;
        if s.shown == s.want { return; }
        let Some(px) = s.sheet.as_ref().filter(|x| x.0 == s.want.sheet).and_then(|x| cut(&x.1, &s.want)) else { return };
        s.shown = s.want.clone();
        self.w.global::<Player>().set_preview(Image::from_rgba8(px));
    }

    // ------------------------------------------------------------------
    pub(crate) fn toggle_left(&mut self) { let on = !self.flag("timeLeft"); self.patch(json!({ "timeLeft": on })); }

    pub(crate) fn time_line(&self, pos: i64, len: i64) -> String {
        if self.flag("timeLeft") { format!("-{} / {}", dur((len - pos).max(0) / 1000), dur(len / 1000)) } else { format!("{} / {}", dur(pos / 1000), dur(len / 1000)) }
    }

    fn in_browser(&mut self) {
        let id = self.watch.video.id.clone();
        if !id.is_empty() { crate::open_url(&format!("https://www.youtube.com/watch?v={id}")); }
    }
}

pub fn wire(w: &crate::AppWindow) {
    let p = w.global::<Player>();
    p.on_toggle(|| with(|u| u.press_play()));
    p.on_pause(|| with(|u| u.player.pause()));
    p.on_hover_bar(|f| with(move |u| u.hover_bar(f)));
    p.on_volume_step(|by| with(move |u| u.volume_step(by)));
    p.on_hold(|on| with(move |u| u.hold(on)));
    p.on_note_do(|| with(|u| u.note_press()));
    p.on_zoomed(|| with(|u| { let z = u.w.global::<Player>().get_zoom(); u.osd("fullscreen", &format!("{}%", (z * 100.0).round()), -1.0); }));
    p.on_toggle_left(|| with(|u| u.toggle_left()));
    p.on_speed_set(|x| with(move |u| u.pick_speed((x as f64 * 100.0).round() / 100.0)));
    p.on_toggle_speed_channel(|| with(|u| {
        let on = !u.settings["speedPerChannel"].as_bool().unwrap_or(true);
        u.patch(json!({ "speedPerChannel": on }));
        let x = u.player_speed_now();
        u.player.set_speed(x);
        u.fill_player_menus();
    }));
    p.on_caption_lifted(|f| with(move |u| u.patch(json!({ "captionLift": (f as f64 * 1000.0).round() / 1000.0 }))));
    p.on_browser(|| with(|u| u.in_browser()));
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_piece_of_a_sheet() {
        let mut s = Pixels::new(8, 4);
        for (i, p) in s.make_mut_slice().iter_mut().enumerate() { p.r = i as u8; }
        let c = cut(&s, &Piece { sheet: String::new(), x: 4, y: 2, w: 4, h: 2 }).unwrap();
        assert_eq!(c.as_slice().iter().map(|p| p.r).collect::<Vec<_>>(), [20, 21, 22, 23, 28, 29, 30, 31]);
        assert!(cut(&s, &Piece { sheet: String::new(), x: 6, y: 0, w: 4, h: 2 }).is_none());
    }

    #[test]
    fn the_next_size() {
        assert_eq!((next_of(SIZES, 100, 1), next_of(SIZES, 100, -1), next_of(SIZES, 200, 1), next_of(SIZES, 50, -1), next_of(SIZES, 120, 1)), (150, 75, 200, 50, 150));
    }
}
