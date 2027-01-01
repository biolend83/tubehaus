//! The player's settings menu as in the Kotlin app (PlayerSettingsSheet.kt): Video (quality, codec, audio track,
//! captions, transcript), Playback (speed, fit to screen, dim screen, loop, sound only, A-B repeat, sleep timer,
//! sound) and More (stats for nerds); and what those keep doing while the video plays.

use std::time::{Duration, Instant};

use serde_json::json;
use slint::{ComponentHandle, Model, ModelRc, VecModel};

use crate::icons::icon;
use crate::{dur, tr, trs, MenuOption, MenuRow, Player, Ui, Watch};

#[derive(Clone, Copy, PartialEq, Debug)]
pub enum Sleep { At(Instant), EndOfVideo, EndOfChapter }

#[derive(Default)]
pub struct MenuState {
    pub dim: f32,
    pub fit: String,
    pub ab_a: Option<i64>,
    pub ab_b: Option<i64>,
    pub sleep: Option<Sleep>,
    /// the volume before the sleep timer began fading it
    pub faded_from: Option<f64>,
    pub audio_only: bool,
    pub transcript: bool,
}

const FITS: &[(&str, &str, &str)] = &[
    ("fit", "Best fit", "contain"), ("zoom", "Zoom to fill", "cover"), ("stretch", "Stretch to fill", "fill"), ("16:9", "16:9", "16:9"), ("4:3", "4:3", "4:3"),
];
const SLEEPS: &[i64] = &[10, 15, 20, 30, 45, 60, 90];

fn codec_name(c: &str) -> String { match c { "h264" => "H.264", "vp9" => "VP9", "av1" => "AV1", _ => "" }.into() }
fn model<T: Clone + 'static>(v: Vec<T>) -> ModelRc<T> { ModelRc::new(VecModel::from(v)) }
fn opt(key: &str, label: String, on: bool) -> MenuOption { MenuOption { key: key.into(), label: label.into(), icon: "".into(), on } }
fn row(key: &str, d: &str, label: &str, value: String) -> MenuRow {
    MenuRow { key: key.into(), d: icon(d).into(), label: tr(label), value: value.into(), head: false }
}
fn head(label: &str) -> MenuRow { MenuRow { key: "".into(), d: "".into(), label: tr(label), value: "".into(), head: true } }

impl Ui {
    fn fit_key(&self) -> &str { if self.watch.menu.fit.is_empty() { "fit" } else { &self.watch.menu.fit } }

    /// the menu's first page, from what the video has
    pub fn fill_menu_rows(&mut self) {
        let Some(s) = self.player.stream() else { return };
        let p_win = self.w.clone_strong(); let p = p_win.global::<Player>();
        let m = &self.watch.menu;
        let codec = self.player.want().codec;
        let mut families: Vec<&str> = s.video.iter().map(|f| f.family()).collect();
        families.sort(); families.dedup();
        let mut r = vec![head("Video")];
        let q = p.get_quality_now().to_string();
        r.push(row("quality", "high-quality", "Quality", if codec_name(&codec).is_empty() { q } else { format!("{q} · {}", codec_name(&codec)) }));
        if families.len() > 1 { r.push(row("codec", "tune", "Video codec", { let c = codec_name(&codec); if c.is_empty() { trs("Auto") } else { c } })); }
        if p.get_audio_options().iter().count() > 1 { r.push(row("audio", "volume-up", "Audio track", p.get_audio_now().to_string())); }
        if !s.captions.is_empty() {
            r.push(row("captions", "closed-caption-fill", "Captions", p.get_caption_now().to_string()));
            r.push(row("transcript", "transcript", "Transcript", String::new()));
        }
        r.push(head("Playback"));
        r.push(row("speed", "speed", "Speed", p.get_speed_now().to_string()));
        if p.get_full() {
            let f = FITS.iter().find(|x| x.0 == self.fit_key()).map(|x| trs(x.1)).unwrap_or_default();
            r.push(row("fit", "fullscreen", "Fit to screen", f));
        }
        r.push(row("dim", "brightness-medium-fill", "Dim screen", if m.dim > 0.0 { format!("{}%", (m.dim * 100.0).round() as i32) } else { trs("Off") }));
        r.push(row("loop", "replay", "Loop video", trs(if p.get_loop() { "On" } else { "Off" })));
        if !s.audio.is_empty() && !s.live { r.push(row("audioOnly", "music", "Audio only", trs(if m.audio_only { "On" } else { "Off" }))); }
        r.push(row("ab", "swap-vert", "A-B repeat", match (m.ab_a, m.ab_b) {
            (Some(a), Some(b)) => format!("{}–{}", dur(a / 1000), dur(b / 1000)),
            (Some(a), None) => format!("A {}", dur(a / 1000)),
            _ => trs("Off"),
        }));
        r.push(row("sleep", "watch-later", "Sleep timer", match m.sleep {
            Some(Sleep::EndOfVideo) => trs("End of video"),
            Some(Sleep::EndOfChapter) => trs("End of chapter"),
            Some(Sleep::At(t)) => trs("{n} min left").replace("{n}", &(t.saturating_duration_since(Instant::now()).as_secs() / 60 + 1).to_string()),
            None => trs("Off"),
        }));
        r.push(row("sound", "tune", "Sound & equalizer", trs(if self.flag("soundVideo") && self.flag("eqOn") { "Equalizer" } else if self.settings["soundNorm"].as_bool().unwrap_or(true) { "Loudness matching" } else { "Off" })));
        r.push(head("More"));
        r.push(row("stats", "bolt", "Stats for nerds", String::new()));
        p.set_rows(model(r));
    }

    fn sub(&self, key: &str, head: &str, options: Vec<MenuOption>, note: &str) {
        let p_win = self.w.clone_strong(); let p = p_win.global::<Player>();
        p.set_sub_key(key.into());
        p.set_sub_head(tr(head));
        p.set_sub_options(model(options));
        p.set_sub_note(if note.is_empty() { "".into() } else { tr(note) });
        p.set_menu("sub".into());
    }

    /// a row of the first page pressed
    pub fn pick_main(&mut self, key: &str) {
        let p_win = self.w.clone_strong(); let p = p_win.global::<Player>();
        let pos = self.player.state().pos_ms;
        match key {
            "quality" | "speed" | "captions" | "audio" => p.set_menu(key.into()),
            "codec" => {
                let Some(s) = self.player.stream() else { return };
                let now = self.player.want().codec;
                let mut o = vec![opt("", trs("Auto"), now.is_empty())];
                for f in ["h264", "vp9", "av1"] { if s.video.iter().any(|x| x.family() == f) { o.push(opt(f, codec_name(f), now == f)); } }
                self.sub("codec", "Video codec", o, "");
            }
            "fit" => {
                let now = self.fit_key().to_string();
                self.sub("fit", "Fit to screen", FITS.iter().map(|(k, l, _)| opt(k, trs(l), now == *k)).collect(), "");
            }
            "dim" => {
                let d = self.watch.menu.dim;
                let mut o = vec![opt("0", trs("Off"), d == 0.0)];
                for x in [0.4f32, 0.6, 0.8] { o.push(opt(&x.to_string(), format!("{}%", (x * 100.0) as i32), (d - x).abs() < 0.01)); }
                o.push(opt("1", trs("Screen off"), d >= 1.0));
                self.sub("dim", "Dim screen", o, "");
            }
            "sleep" => {
                let s = self.watch.menu.sleep;
                let mut o = vec![opt("0", trs("Off"), s.is_none())];
                for m in SLEEPS { o.push(opt(&m.to_string(), trs("{n} minutes").replace("{n}", &m.to_string()), false)); }
                if self.watch.chapters.len() > 1 { o.push(opt("-2", trs("End of chapter"), s == Some(Sleep::EndOfChapter))); }
                o.push(opt("-1", trs("End of video"), s == Some(Sleep::EndOfVideo)));
                self.sub("sleep", "Sleep timer", o, "The sound fades out over the last 10 seconds");
            }
            "loop" => { let on = !p.get_loop(); p.set_loop(on); self.player.set_loop(on); p.set_menu("".into()); }
            "audioOnly" => {
                let on = !self.watch.menu.audio_only;
                self.watch.menu.audio_only = on;
                self.player.change_want(|w| w.audio_only = on);
                if on { p.set_has_picture(false); }
                p.set_menu("".into());
            }
            "ab" => {
                let len = self.len_ms().max(1) as f32;
                let m = &mut self.watch.menu;
                match (m.ab_a, m.ab_b) {
                    (None, _) => { m.ab_a = Some(pos); }
                    (Some(a), None) if pos > a + 500 => { m.ab_b = Some(pos); self.player.seek(a); }
                    _ => { m.ab_a = None; m.ab_b = None; }
                }
                p.set_ab_a(m.ab_a.map(|x| x as f32 / len).unwrap_or(-1.0));
                p.set_ab_b(m.ab_b.map(|x| x as f32 / len).unwrap_or(-1.0));
                p.set_menu("".into());
            }
            "transcript" => {
                self.watch.menu.transcript = true;
                if self.watch.caption.is_none() { self.load_captions_for_transcript(); }
                self.w.global::<Watch>().set_transcript_open(true);
                self.w.global::<Watch>().set_beside(3);
                p.set_menu("".into());
            }
            "sound" => { p.set_menu("".into()); self.w.global::<crate::Tone>().set_open(true); }
            "stats" => { p.set_menu("stats".into()); self.fill_stats(); }
            _ => {}
        }
        self.fill_menu_rows();
    }

    /// a choice on one of the pages above
    pub fn pick_sub(&mut self, menu: &str, key: &str) -> bool {
        let p_win = self.w.clone_strong(); let p = p_win.global::<Player>();
        match menu {
            "codec" => {
                let c = key.to_string();
                self.patch(json!({ "codec": c }));
                self.player.change_want(move |w| w.codec = c);
            }
            "fit" => {
                self.watch.menu.fit = key.to_string();
                p.set_fit(FITS.iter().find(|x| x.0 == key).map(|x| x.2).unwrap_or("contain").into());
            }
            "dim" => {
                let d: f32 = key.parse().unwrap_or(0.0);
                self.watch.menu.dim = d;
                p.set_dim(d);
                if d >= 1.0 { self.toast(&trs("Tap twice to turn the screen back on")); }
            }
            "sleep" => {
                let n: i64 = key.parse().unwrap_or(0);
                self.end_fade();
                self.watch.menu.sleep = match n { 0 => None, -1 => Some(Sleep::EndOfVideo), -2 => Some(Sleep::EndOfChapter), m => Some(Sleep::At(Instant::now() + Duration::from_secs(m as u64 * 60))) };
            }
            _ => return false,
        }
        p.set_menu("".into());
        self.fill_menu_rows();
        true
    }

    fn end_fade(&mut self) {
        if let Some(v) = self.watch.menu.faded_from.take() { self.player.volume_scale(v); }
    }

    /// a new video: what belongs to the old one goes (A-B, sound only); the dim and fit stay as in the Kotlin app
    pub fn menu_new_video(&mut self) {
        let m = &mut self.watch.menu;
        m.ab_a = None; m.ab_b = None; m.audio_only = false;
        if m.sleep == Some(Sleep::EndOfChapter) { m.sleep = None; }
        let p_win = self.w.clone_strong(); let p = p_win.global::<Player>();
        p.set_ab_a(-1.0); p.set_ab_b(-1.0);
    }

    /// ten times a second: A-B repeat, the sleep timer and its fade, the stats
    pub fn menu_tick(&mut self, pos: i64) {
        if let (Some(a), Some(b)) = (self.watch.menu.ab_a, self.watch.menu.ab_b) { if pos >= b { self.player.seek(a); } }
        let left_ms: Option<i64> = match self.watch.menu.sleep {
            None => None,
            Some(Sleep::At(t)) => Some(t.saturating_duration_since(Instant::now()).as_millis() as i64),
            Some(Sleep::EndOfVideo) => Some(self.len_ms() - pos),
            Some(Sleep::EndOfChapter) => {
                let next = self.watch.chapters.iter().find(|c| c.start_ms > pos).map(|c| c.start_ms).unwrap_or(self.len_ms());
                Some(next - pos)
            }
        };
        if let Some(left) = left_ms {
            let p_win = self.w.clone_strong(); let p = p_win.global::<Player>();
            let vol = if p.get_muted() { 0.0 } else { p.get_volume() as f64 };
            if left <= 250 {
                self.player.pause();
                self.end_fade();
                self.watch.menu.sleep = None;
                self.toast(&trs("Sleep timer: paused"));
                self.fill_menu_rows();
            } else if left < 10_000 {
                self.watch.menu.faded_from.get_or_insert(vol);
                self.player.volume_scale(vol * left as f64 / 10_000.0);
            }
        }
        if self.w.global::<Player>().get_menu() == "stats" { self.fill_stats(); }
    }

    fn fill_stats(&mut self) {
        let Some(s) = self.player.stream() else { return };
        let st = self.player.state();
        let want = { let mut w = self.player.want(); let h = self.player.pinned(); if h > 0 { w.cap = h; } w };
        let v = crate::models::pick_video(&s, &want).filter(|_| !want.audio_only);
        let a = crate::models::pick_audio(&s, &want);
        let mut l: Vec<(String, String)> = vec![
            (trs("Video ID"), s.id.clone()),
            (trs("Through"), s.client.clone()),
        ];
        if let Some(v) = v {
            l.push((trs("Resolution"), format!("{}x{}@{}", v.width, v.height, v.fps)));
            l.push((trs("Video codec"), format!("{} (itag {}, {} kbps){}", v.codecs, v.itag, v.bitrate / 1000, if st.hw { " · GPU" } else { "" })));
            #[cfg(feature = "player")]
            l.push((trs("Drawn by"), trs(match crate::gpu::how() { "processor" => "Processor", "card" => "Graphics card", _ => "Graphics card (copied)" })));
        }
        if let Some(a) = a { l.push((trs("Audio codec"), format!("{} (itag {}, {} kbps)", a.codecs, a.itag, a.bitrate / 1000))); }
        l.push((trs("Buffer health"), format!("{:.1} s", (st.buffered_ms - st.pos_ms).max(0) as f64 / 1000.0)));
        l.push((trs("Dropped frames"), (st.late + st.passed).to_string()));
        if st.dry > 0 { l.push((trs("Sound dropouts"), st.dry.to_string())); }
        { let (w, p) = (self.w.window().scale_factor(), self.w.global::<Player>()); l.push((trs("Viewport"), format!("{}x{}", (p.get_view_w() * w) as i32, (p.get_view_h() * w) as i32))); }
        l.push((trs("Speed"), format!("{}x", self.player_speed_now())));
        if s.live { l.push((trs("LIVE"), if s.hls.is_some() { "HLS".into() } else { String::new() })); }
        let rows: Vec<MenuOption> = l.into_iter().filter(|x| !x.1.is_empty()).map(|(k, v)| MenuOption { key: k.into(), label: v.into(), icon: "".into(), on: false }).collect();
        self.w.global::<Player>().set_stats(model(rows));
    }

    /// the transcript: every line of the captions with its time, the one now marked, a press goes there
    pub fn fill_transcript(&mut self, pos: i64) {
        if !self.watch.menu.transcript { return; }
        let now = self.watch.cues.iter().rposition(|c| c.0 <= pos);
        let w_win = self.w.clone_strong(); let w = w_win.global::<Watch>();
        let text = |i: usize| self.watch.cues[i].2.replace('\n', " ");
        let (shown, n) = (w.get_cues(), self.watch.cues.len());
        let now_i = now.map(|x| x as i32).unwrap_or(-1);
        // the same lines as before: only the two that change are touched, so the list stays where it is
        let same = n > 0 && shown.row_count() == n && [0, n / 2, n - 1].iter().all(|&i| shown.row_data(i).is_some_and(|r| r.text == text(i).as_str()));
        if same {
            let was = w.get_cue_now();
            if was == now_i { return; }
            w.set_cue_now(now_i);
            for (i, on) in [(was, false), (now_i, true)] {
                let Ok(i) = usize::try_from(i) else { continue };
                if let Some(mut r) = shown.row_data(i) { r.now = on; shown.set_row_data(i, r); }
            }
            return;
        }
        if n == 0 && shown.row_count() == 0 { return; }
        let lines: Vec<crate::CueLine> = self.watch.cues.iter().enumerate().map(|(i, c)| crate::CueLine {
            at_ms: c.0 as i32, time: dur(c.0 / 1000).into(), text: text(i).into(), now: Some(i) == now,
        }).collect();
        w.set_cue_now(now_i);
        w.set_cues(model(lines));
    }

    fn load_captions_for_transcript(&mut self) {
        let Some(s) = self.player.stream() else { return };
        // the video's own language first, else the first one
        let i = s.captions.iter().position(|c| !c.auto).unwrap_or(0);
        if !s.captions.is_empty() { self.load_captions(i); }
    }
}

impl Ui {
    /// < and >: the next speed down or up, told in a toast
    pub fn speed_step(&mut self, d: i32) {
        const SPEEDS: &[f64] = &[0.25, 0.5, 0.75, 1.0, 1.25, 1.5, 1.75, 2.0, 2.5, 3.0, 4.0];
        let now = self.player_speed_now();
        let i = SPEEDS.iter().position(|x| *x >= now - 0.01).unwrap_or(SPEEDS.len() - 1) as i32;
        let x = SPEEDS[(i + d).clamp(0, SPEEDS.len() as i32 - 1) as usize];
        self.pick_speed(x);
        self.osd("speed", &if x == 1.0 { trs("Normal") } else { format!("{x}x") }, -1.0);
    }

    /// the video's right-click menu
    pub fn ctx(&mut self, what: &str) {
        let p_win = self.w.clone_strong(); let p = p_win.global::<Player>();
        p.set_ctx_open(false);
        let id = self.watch.video.id.clone();
        match what {
            "loop" => { let on = !p.get_loop(); p.set_loop(on); self.player.set_loop(on); self.fill_menu_rows(); }
            "url" => { crate::copy_text(&format!("https://www.youtube.com/watch?v={id}")); self.toast(&trs("Link copied")); }
            "url-time" => {
                let sec = self.player.state().pos_ms / 1000;
                crate::copy_text(&format!("https://www.youtube.com/watch?v={id}&t={sec}s"));
                self.toast(&trs("Link copied"));
            }
            "shot" => self.screenshot(),
            "zoom" => self.unzoom(),
            "small" => self.small_window(true),
            "stats" => self.pick_main("stats"),
            "keys" => p.set_keys_open(true),
            _ => {}
        }
    }

    /// the picture on screen at the video's own size, into Pictures › TubeHaus
    pub fn screenshot(&mut self) {
        let Some(f) = self.player.snapshot() else { self.toast(&trs("Couldn't take a screenshot")); return };
        let home = std::env::var_os("USERPROFILE").or_else(|| std::env::var_os("HOME")).map(std::path::PathBuf::from).unwrap_or_else(|| ".".into());
        let dir = home.join("Pictures").join("TubeHaus");
        let _ = std::fs::create_dir_all(&dir);
        let pos = self.player.state().pos_ms / 1000;
        let safe: String = self.watch.video.title.chars().map(|c| if "\\/:*?\"<>|".contains(c) { '_' } else { c }).take(80).collect();
        let file = dir.join(format!("{} {}-{:02}.png", safe.trim(), pos / 60, pos % 60));
        let ok = image::RgbaImage::from_raw(f.width(), f.height(), f.as_bytes().to_vec()).map(|i| i.save(&file).is_ok()).unwrap_or(false);
        if !ok { self.toast(&trs("Couldn't take a screenshot")); return; }
        crate::clipboard(move |c| c.set_image(arboard::ImageData { width: f.width() as usize, height: f.height() as usize, bytes: f.as_bytes().to_vec().into() }));
        self.toast(&trs("Screenshot saved and copied"));
    }
}

/// the Picture button's ready-made looks (PlayerExtras.kt LOOKS)
const LOOKS: &[(&str, [i32; 5])] = &[
    ("Normal", [0, 0, 0, 0, 0]),
    ("Vivid", [0, 15, 40, 0, 20]),
    ("Cinema", [0, 20, -15, -10, 0]),
    ("Brighter", [15, 0, 0, 25, 0]),
    ("Black and white", [0, 10, -100, 0, 0]),
];
const FX_KEYS: [&str; 5] = ["brightness", "contrast", "saturation", "gamma", "sharpness"];

impl Ui {
    fn picture_fx(&self) -> [i32; 5] {
        let p = &self.settings["picture"];
        FX_KEYS.map(|k| p[k].as_i64().unwrap_or(0) as i32)
    }

    /// the extra buttons as Settings has them; the Picture filter and the boost go when their button does
    pub fn apply_extras(&mut self) {
        let p_win = self.w.clone_strong(); let p = p_win.global::<Player>();
        p.set_btn_speed(self.flag("btnSpeed"));
        p.set_btn_shot(self.flag("btnShot"));
        p.set_btn_picture(self.flag("btnPicture"));
        p.set_btn_boost(self.flag("btnBoost"));
        let fx = if self.flag("btnPicture") { self.picture_fx() } else { [0; 5] };
        p.set_pic(std::rc::Rc::new(slint::VecModel::from(fx.to_vec())).into());
        p.set_pic_look(LOOKS.iter().find(|(_, l)| *l == fx).map(|(n, _)| *n).unwrap_or("").into());
        self.player.set_picture(fx);
        if !self.flag("btnBoost") && crate::player::boost() > 1.0 { self.player.set_boost(1.0); p.set_boost(1.0); }
    }

    fn put_picture(&mut self, fx: [i32; 5]) {
        let mut m = serde_json::Map::new();
        for (k, v) in FX_KEYS.iter().zip(fx) { m.insert(k.to_string(), json!(v)); }
        self.patch(json!({ "picture": m }));
    }

    pub fn pic_set(&mut self, i: usize, v: i32) {
        let mut fx = self.picture_fx();
        if i >= 5 || fx[i] == v { return; }
        fx[i] = v;
        self.put_picture(fx);
    }

    pub fn pic_look(&mut self, name: &str) {
        if let Some((_, l)) = LOOKS.iter().find(|(n, _)| *n == name) { self.put_picture(*l); }
    }
}
