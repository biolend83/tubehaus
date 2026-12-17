//! `tubehaus --selftest <video id> [folder]`: the app tries itself as a person would and writes down what it saw,
//! so a build can be checked without anyone at the screen: Home is shown, the video opened and played for about
//! fifteen seconds, then Settings, then Music; each page is saved as a picture, the player's state as JSON
//! (selftest.json), and the app quits.

use std::path::PathBuf;
use std::time::{Duration, Instant};

use serde_json::json;
use slint::{ComponentHandle, Model};

use crate::models::Video;
use crate::{Lists, Player, Screen, Ui, Watch};

pub struct SelfTest {
    id: String,
    out: PathBuf,
    t0: Instant,
    step: u32,
    at: Instant,
    log: Vec<serde_json::Value>,
    played_from: Option<(Instant, i64)>,
}

impl SelfTest {
    pub fn from_args(args: &[String]) -> Option<SelfTest> {
        let i = args.iter().position(|a| a == "--selftest")?;
        let id = args.get(i + 1).cloned().unwrap_or_else(|| "jNQXAC9IVRw".into());
        let out = args.get(i + 2).map(PathBuf::from).unwrap_or_else(|| std::env::temp_dir().join("tubehaus-selftest"));
        let _ = std::fs::create_dir_all(&out);
        Some(SelfTest { id, out, t0: Instant::now(), step: 0, at: Instant::now(), log: vec![], played_from: None })
    }
}

fn shot(u: &Ui, out: &PathBuf, name: &str) -> bool {
    let Ok(px) = u.w.window().take_snapshot() else { return false };
    let img = image::RgbaImage::from_raw(px.width(), px.height(), px.as_bytes().to_vec());
    img.map(|i| i.save(out.join(name)).is_ok()).unwrap_or(false)
}

/// twice a second
pub fn step(u: &mut Ui) {
    let Some(mut t) = u.selftest.take() else { return };
    let since = t.at.elapsed();
    let note = |t: &mut SelfTest, what: &str, extra: serde_json::Value| {
        t.log.push(json!({ "at": t.t0.elapsed().as_secs_f32(), "what": what, "extra": extra }));
    };
    match t.step {
        // Home, once it has something
        0 => {
            let l_win = u.w.clone_strong(); let l = l_win.global::<Lists>();
            let n = l.get_items().row_count();
            if (n > 0 && since > Duration::from_secs(4)) || since > Duration::from_secs(25) {
                let ok = shot(u, &t.out, "1-home.png");
                note(&mut t, "home", json!({ "rows": n, "error": l.get_error().to_string(), "shot": ok }));
                let id = t.id.clone();
                u.open_video(Video { id, ..Default::default() }, None);
                t.step = 1;
                t.at = Instant::now();
            }
        }
        // the video: playing, fifteen seconds on
        1 => {
            let st = u.player.state();
            if st.playing && st.pos_ms > 0 && t.played_from.is_none() { t.played_from = Some((Instant::now(), st.pos_ms)); }
            let long = t.played_from.map(|(i, _)| i.elapsed() > Duration::from_secs(15)).unwrap_or(false);
            if long || since > Duration::from_secs(60) || st.error.is_some() {
                let ok = shot(u, &t.out, "2-watch.png");
                let frame = u.player.snapshot().map(|f| {
                    image::RgbaImage::from_raw(f.width(), f.height(), f.as_bytes().to_vec()).map(|i| i.save(t.out.join("2-frame.png")).is_ok()).unwrap_or(false)
                }).unwrap_or(false);
                let p_win = u.w.clone_strong(); let p = p_win.global::<Player>();
                let w_win = u.w.clone_strong(); let w = w_win.global::<Watch>();
                let moved = t.played_from.map(|(_, p0)| st.pos_ms - p0).unwrap_or(0);
                note(&mut t, "watch", json!({
                    "pos_ms": st.pos_ms, "len_ms": st.len_ms, "moved_ms": moved, "playing": st.playing, "buffering": st.buffering,
                    "first_frame": st.first_frame, "error": st.error, "sound": st.sound_issue, "hw": st.hw,
                    "has_picture": p.get_has_picture(), "title": w.get_title().to_string(), "channel": w.get_channel().to_string(),
                    "related": w.get_related().row_count(), "comments": w.get_comments().row_count(), "time": p.get_time().to_string(),
                    "quality": p.get_quality_now().to_string(), "shot": ok, "frame": frame,
                }));
                u.go(Screen::Settings(String::new()));
                t.step = 2;
                t.at = Instant::now();
            }
        }
        2 => {
            if since > Duration::from_secs(2) {
                let ok = shot(u, &t.out, "3-settings.png");
                note(&mut t, "settings", json!({ "rows": u.w.global::<crate::Prefs>().get_rows().row_count(), "shot": ok }));
                u.go(Screen::Library);
                t.step = 3;
                t.at = Instant::now();
            }
        }
        3 => {
            if since > Duration::from_secs(2) {
                let ok = shot(u, &t.out, "4-library.png");
                note(&mut t, "library", json!({ "rows": u.w.global::<Lists>().get_items().row_count(), "shot": ok, "mini": u.w.global::<crate::Mini>().get_shown() }));
                u.go(Screen::Music);
                t.step = 4;
                t.at = Instant::now();
            }
        }
        4 => {
            if since > Duration::from_secs(4) {
                let ok = shot(u, &t.out, "5-music.png");
                note(&mut t, "music", json!({ "shot": ok, "page": u.w.global::<crate::Music>().get_page().to_string() }));
                // the light theme, on Home
                u.patch(json!({ "dark": 1 }));
                u.go(Screen::Home);
                t.step = 5;
                t.at = Instant::now();
            }
        }
        5 => {
            if since > Duration::from_secs(5) {
                let ok = shot(u, &t.out, "6-home-light.png");
                note(&mut t, "light", json!({ "shot": ok, "rows": u.w.global::<Lists>().get_items().row_count() }));
                let _ = std::fs::write(t.out.join("selftest.json"), serde_json::to_string_pretty(&t.log).unwrap_or_default());
                u.left_watch();
                u.player.stop();
                let _ = crate::engine::call_raw("flush", json!({}));
                let _ = slint::quit_event_loop();
                t.step = 6;
            }
        }
        _ => {}
    }
    u.selftest = Some(t);
}
