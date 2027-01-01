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
    was: i64,
}

impl SelfTest {
    pub fn from_args(args: &[String]) -> Option<SelfTest> {
        let i = args.iter().position(|a| a == "--selftest")?;
        let id = args.get(i + 1).cloned().unwrap_or_else(|| "jNQXAC9IVRw".into());
        let out = args.get(i + 2).map(PathBuf::from).unwrap_or_else(|| std::env::temp_dir().join("tubehaus-selftest"));
        let _ = std::fs::create_dir_all(&out);
        let pf = out.join("panic.txt");
        std::panic::set_hook(Box::new(move |i| { let _ = std::fs::write(&pf, format!("{i}\n{}", std::backtrace::Backtrace::force_capture())); }));
        Some(SelfTest { id, out, t0: Instant::now(), step: 0, at: Instant::now(), log: vec![], played_from: None, was: 0 })
    }
}

fn shot(u: &Ui, out: &PathBuf, name: &str) -> bool { shot_of(u.w.window(), out, name) }

fn shot_of(w: &slint::Window, out: &PathBuf, name: &str) -> bool {
    let Ok(px) = w.take_snapshot() else { return false };
    let img = image::RgbaImage::from_raw(px.width(), px.height(), px.as_bytes().to_vec());
    img.map(|i| i.save(out.join(name)).is_ok()).unwrap_or(false)
}

/// How long the window takes to another size with its video: until the picture is drawn for it, and the longest time nothing
/// else could happen meanwhile (milliseconds).
#[derive(Default)]
struct Turn { began: Option<Instant>, last: Option<Instant>, from: (u32, u32), took: Option<u128>, held: u128 }
thread_local! { static TURN: std::cell::RefCell<Turn> = Default::default(); static WATCH: slint::Timer = slint::Timer::default(); }

fn turn(u: &Ui, how: impl FnOnce(&slint::Window)) {
    let w = u.w.window();
    let s = w.size();
    let now = Instant::now();
    TURN.with(|t| *t.borrow_mut() = Turn { began: Some(now), last: Some(now), from: (s.width, s.height), took: None, held: 0 });
    let weak = u.w.as_weak();
    WATCH.with(|t| t.start(slint::TimerMode::Repeated, Duration::from_millis(4), move || {
        let Some(w) = weak.upgrade() else { return };
        let s = w.window().size();
        let (vw, vh, _) = crate::watch::view_of(&w);
        let p = w.global::<Player>().get_picture().size();
        TURN.with(|t| {
            let mut t = t.borrow_mut();
            let now = Instant::now();
            t.held = t.held.max(t.last.replace(now).map(|l| (now - l).as_millis()).unwrap_or(0));
            let fits = (p.width as i32 - vw).abs() <= 2 || (p.height as i32 - vh).abs() <= 2;
            if t.took.is_none() && (s.width, s.height) != t.from && fits { t.took = t.began.map(|b| b.elapsed().as_millis()); }
        });
    }));
    how(w);
}

fn turned(what: &str) -> serde_json::Value {
    WATCH.with(|t| t.stop());
    TURN.with(|t| { let t = t.borrow(); json!({ "what": what, "picture_ms": t.took.map(|x| x as u64), "held_ms": t.held as u64 }) })
}

/// twice a second
pub fn step(u: &mut Ui) {
    let Some(mut t) = u.selftest.take() else { return };
    let since = t.at.elapsed();
    { use std::io::Write; if let Ok(mut f) = std::fs::OpenOptions::new().create(true).append(true).open(t.out.join("steps.txt")) { let _ = writeln!(f, "{:.1} step {}", t.t0.elapsed().as_secs_f32(), t.step); } }
    let note = |t: &mut SelfTest, what: &str, extra: serde_json::Value| {
        let img: Vec<usize> = crate::IMG_STAT.iter().map(|a| a.load(std::sync::atomic::Ordering::Relaxed)).collect();
        t.log.push(json!({ "at": t.t0.elapsed().as_secs_f32(), "what": what, "extra": extra, "img": img, "kinds": serde_json::to_value(&*crate::IMG_KINDS.lock().unwrap()).unwrap_or_default() }));
    };
    match t.step {
        // Home, once it has something
        0 => {
            let l_win = u.w.clone_strong(); let l = l_win.global::<Lists>();
            let n = l.get_items().row_count();
            if (n > 0 && since > Duration::from_secs(4)) || since > Duration::from_secs(25) {
                let ok = shot(u, &t.out, "1-home.png");
                note(&mut t, "home", json!({ "rows": n, "error": l.get_error().to_string(), "shot": ok }));
                if std::env::var_os("TUBEHAUS_QUIET").is_some() { u.toggle_mute(); }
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
                    "first_frame": st.first_frame, "error": st.error, "sound": st.sound_issue, "hw": st.hw, "drawn_by": crate::gpu::how(), "draw_us": crate::gpu::took(), "dry": st.dry, "late": st.late, "passed": st.passed,
                    "has_picture": p.get_has_picture(), "title": w.get_title().to_string(), "channel": w.get_channel().to_string(),
                    "related": w.get_related().row_count(), "comments": w.get_comments().row_count(),
                    "more_calls": crate::watch::MORE_CALLS.load(std::sync::atomic::Ordering::Relaxed), "scroll_y": w.get_scroll_y(), "scroll_h": w.get_scroll_h(), "view_h": w.get_view_h(), "time": p.get_time().to_string(),
                    "quality": p.get_quality_now().to_string(), "shot": ok, "frame": frame,
                }));
                // paused, the controls stay up
                u.player.pause();
                // the extra buttons on, to see them on the bar
                { let p = u.w.global::<Player>(); p.set_btn_speed(true); p.set_btn_shot(true); p.set_btn_picture(true); p.set_btn_boost(true); }
                t.step = 10;
                t.at = Instant::now();
            }
        }
        10 => {
            if since > Duration::from_secs(1) {
                shot(u, &t.out, "2b-controls.png");
                u.w.global::<Player>().set_menu("speed".into());
                u.volume_step(-5);
                u.hover_bar(0.5);
                t.step = 40;
                t.at = Instant::now();
            }
        }
        // the speed's own menu, the sign of the volume, and the picture of the bar's middle
        40 => {
            if since > Duration::from_millis(900) {
                shot(u, &t.out, "2b1-speed.png");
                u.volume_step(5);
                let w = u.w.clone_strong(); let p = w.global::<Player>();
                let n = p.get_preview().size();
                note(&mut t, "preview", json!({ "w": n.width, "h": n.height, "time": p.get_preview_time().to_string(), "title": p.get_preview_title().to_string() }));
                p.set_menu("".into());
                p.set_scrubbing(true);
                t.step = 41;
                t.at = Instant::now();
            }
        }
        41 => {
            if since > Duration::from_millis(400) {
                shot(u, &t.out, "2b2-scrub.png");
                let w = u.w.clone_strong(); let p = w.global::<Player>();
                p.set_scrubbing(false);
                // picture by picture, back and on; then twice as fast for a moment
                let a = u.player.state().pos_ms;
                u.picture_step(true);
                t.was = a;
                t.step = 42;
                t.at = Instant::now();
            }
        }
        42 => {
            if since > Duration::from_millis(900) {
                let b = u.player.state().pos_ms;
                let a = t.was;
                note(&mut t, "step-back", json!({ "from_ms": a, "to_ms": b }));
                t.was = b;
                u.picture_step(false);
                t.step = 43;
                t.at = Instant::now();
            }
        }
        43 => {
            if since > Duration::from_millis(500) {
                let b = u.player.state().pos_ms;
                let a = t.was;
                note(&mut t, "step-on", json!({ "from_ms": a, "to_ms": b }));
                u.seek_to(2000);
                u.hold(true);
                t.step = 44;
                t.at = Instant::now();
            }
        }
        44 => {
            if since > Duration::from_millis(3000) {
                shot(u, &t.out, "2b3-hold.png");
                let b = u.player.state().pos_ms;
                let held = u.w.global::<Player>().get_holding();
                note(&mut t, "hold", json!({ "holding": held, "from_ms": 2000, "after_3s_ms": b }));
                u.hold(false);
                u.seek_to(u.len_ms() - 400);
                u.player.play();
                u.watch.up_next_off = true;
                t.step = 45;
                t.at = Instant::now();
            }
        }
        // the end: what to watch next lies over the picture
        45 => {
            if since > Duration::from_secs(4) {
                shot(u, &t.out, "2b4-end.png");
                let w = u.w.clone_strong(); let p = w.global::<Player>();
                note(&mut t, "end", json!({ "ended": p.get_ended() }));
                u.seek_to(3000);
                u.player.play();
                p.set_zoom(2.5);
                t.step = 46;
                t.at = Instant::now();
            }
        }
        46 => {
            if since > Duration::from_secs(2) {
                shot(u, &t.out, "2b5-zoom.png");
                u.player.pause();
                let w = u.w.clone_strong(); let p = w.global::<Player>();
                p.set_zoom(1.0);
                p.set_menu("main".into());
                t.step = 11;
                t.at = Instant::now();
            }
        }
        11 => {
            if since > Duration::from_millis(700) {
                shot(u, &t.out, "2c-menu.png");
                u.w.global::<Player>().set_menu("".into());
                u.pick_main("transcript");
                u.player.play();
                t.step = 12;
                t.at = Instant::now();
            }
        }
        12 => {
            if since > Duration::from_secs(3) {
                shot(u, &t.out, "2d-transcript.png");
                let p = u.w.global::<Player>();
                p.set_ctx_x(500.0);
                p.set_ctx_y(200.0);
                p.set_ctx_open(true);
                t.step = 13;
                t.at = Instant::now();
            }
        }
        13 => {
            if since > Duration::from_millis(700) {
                shot(u, &t.out, "2e-ctx.png");
                u.ctx("keys");
                t.step = 14;
                t.at = Instant::now();
            }
        }
        14 => {
            if since > Duration::from_millis(700) {
                shot(u, &t.out, "2f-keys.png");
                u.w.global::<Player>().set_keys_open(false);
                u.player.seek(2000);
                u.key("l", false, false);
                t.step = 15;
                t.at = Instant::now();
            }
        }
        15 => {
            if since > Duration::from_millis(250) {
                shot(u, &t.out, "2g-jump.png");
                u.player.pause();
                { let p = u.w.global::<Player>(); p.set_btn_speed(true); p.set_btn_shot(true); p.set_btn_picture(true); p.set_btn_boost(true); p.set_menu("picture".into()); }
                t.step = 16;
                t.at = Instant::now();
            }
        }
        16 => {
            if since > Duration::from_millis(600) {
                shot(u, &t.out, "2h-picture.png");
                u.w.global::<Player>().set_menu("".into());
                let w = u.w.global::<Watch>(); w.set_desc_open(true); w.set_scroll_to(560.0);
                // the first thread's replies open too
                if let Some(c) = u.watch.comments.iter().find(|c| c.replies_token.is_some()) { let id = c.id.clone(); u.w.global::<Watch>().invoke_replies(id.into()); }
                t.step = 17;
                t.at = Instant::now();
            }
        }
        17 => {
            if since > Duration::from_millis(1500) {
                shot(u, &t.out, "2i-under.png");
                u.w.global::<Watch>().set_scroll_to(1150.0);
                t.step = 18;
                t.at = Instant::now();
            }
        }
        18 => {
            if since > Duration::from_millis(1200) {
                shot(u, &t.out, "2j-comments.png");
                u.w.global::<Watch>().set_scroll_to(0.0);
                if let Some(v) = u.watch.related.first().cloned() { u.video_menu(v, 1500.0, 200.0); }
                t.step = 19;
                t.at = Instant::now();
            }
        }
        19 => {
            if since > Duration::from_millis(600) {
                shot(u, &t.out, "2k-video-menu.png");
                u.w.global::<crate::Popup>().set_open(false);
                u.w.global::<Watch>().set_scroll_to(0.0);
                u.player.seek(5000);
                u.player.play();
                t.step = 50;
                t.at = Instant::now();
            }
        }
        // the window as large as the screen, back, and over all of the screen, while it plays
        50 => if since > Duration::from_secs(3) { turn(u, |w| w.set_maximized(true)); t.step = 51; t.at = Instant::now(); },
        51 => if since > Duration::from_millis(1400) {
            note(&mut t, "turn", turned("maximized"));
            shot(u, &t.out, "2l-maximized.png");
            u.w.global::<Watch>().set_beside(1);
            turn(u, |w| w.set_maximized(false));
            t.step = 52;
            t.at = Instant::now();
        },
        52 => if since > Duration::from_millis(1400) { shot(u, &t.out, "2n-chapters.png"); note(&mut t, "turn", turned("back")); turn(u, |_| {}); u.set_full(true); t.step = 53; t.at = Instant::now(); },
        53 => if since > Duration::from_millis(1400) {
            note(&mut t, "turn", turned("full screen"));
            shot(u, &t.out, "2m-full.png");
            u.set_full(false);
            t.step = 54;
            t.at = Instant::now();
        },
        54 => {
            if since > Duration::from_secs(1) {
                let st = u.player.state();
                note(&mut t, "after", json!({ "drawn_by": crate::gpu::how(), "draw_us": crate::gpu::took(), "dry": st.dry, "late": st.late, "passed": st.passed, "pos_ms": st.pos_ms, "playing": st.playing }));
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
            if since > Duration::from_secs(5) {
                let ok = shot(u, &t.out, "4-library.png");
                note(&mut t, "library", json!({ "rows": u.w.global::<Lists>().get_items().row_count(), "shot": ok, "mini": u.w.global::<crate::Mini>().get_shown() }));
                u.music_open(None);
                t.step = 4;
                t.at = Instant::now();
            }
        }
        4 => {
            if since > Duration::from_secs(4) {
                let ok = shot_of(u.music.w.window(), &t.out, "5-music.png");
                let (page, rows) = { let m = u.music.w.global::<crate::Music>(); (m.get_page().to_string(), m.get_rows().row_count()) };
                note(&mut t, "music", json!({ "shot": ok, "page": page, "rows": rows }));
                // a song, for a while (one that is free to be played)
                u.player.pause();
                if std::env::var_os("TUBEHAUS_QUIET").is_some() { u.song_mute(); }
                u.play_songs(vec![crate::models::Song { id: "K4DyBUG242c".into(), title: "On & On".into(), artist: "Cartoon".into(), ..Default::default() }], 0, false, false);
                t.step = 60;
                t.at = Instant::now();
            }
        }
        60 => {
            if since > Duration::from_secs(20) {
                let ok = shot_of(u.music.w.window(), &t.out, "5b-song.png");
                let st = u.deck().state();
                note(&mut t, "song", json!({ "shot": ok, "pos_ms": st.pos_ms, "len_ms": st.len_ms, "buffered_ms": st.buffered_ms, "playing": st.playing, "error": st.error, "sound": st.sound_issue, "dry": st.dry }));
                u.music_close();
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
                u.search("how to boil eggs".into());
                t.step = 100;
                t.at = Instant::now();
            }
        }
        // Search, its Filters, Ask
        100 => {
            let n = u.w.global::<Lists>().get_items().row_count();
            if (n > 0 && since > Duration::from_secs(5)) || since > Duration::from_secs(25) {
                let ok = shot(u, &t.out, "7-search.png");
                note(&mut t, "search", json!({ "rows": n, "mid": u.w.global::<Lists>().get_mid().row_count(), "error": u.w.global::<Lists>().get_error().to_string(), "shot": ok }));
                u.search_chip("filters");
                t.step = 101;
                t.at = Instant::now();
            }
        }
        101 => {
            if since > Duration::from_secs(1) {
                let ok = shot(u, &t.out, "8-filters.png");
                note(&mut t, "filters", json!({ "groups": u.w.global::<Lists>().get_filter_groups().row_count(), "shot": ok }));
                u.w.global::<Lists>().set_filters_open(false);
                u.search_chip("ask");
                t.step = 102;
                t.at = Instant::now();
            }
        }
        102 => {
            let l_win = u.w.clone_strong(); let l = l_win.global::<Lists>();
            if (!l.get_ask_busy() && since > Duration::from_secs(1)) || since > Duration::from_secs(60) {
                let ok = shot(u, &t.out, "9-ask.png");
                note(&mut t, "ask", json!({ "rows": l.get_ask_rows().row_count(), "busy": l.get_ask_busy(), "shot": ok }));
                l.set_ask_open(false);
                u.go(Screen::Playlists);
                t.step = 103;
                t.at = Instant::now();
            }
        }
        103 => {
            if since > Duration::from_secs(4) {
                let ok = shot(u, &t.out, "10-playlists.png");
                note(&mut t, "playlists", json!({ "tiles": u.w.global::<Lists>().get_items().row_count(), "shot": ok }));
                u.go(Screen::Local("hist".into()));
                t.step = 104;
                t.at = Instant::now();
            }
        }
        104 => {
            if since > Duration::from_secs(4) {
                let ok = shot(u, &t.out, "11-list.png");
                note(&mut t, "list", json!({ "rows": u.w.global::<Lists>().get_items().row_count(), "shot": ok }));
                u.local_action("sort");
                t.step = 105;
                t.at = Instant::now();
            }
        }
        105 => {
            if since > Duration::from_secs(1) {
                shot(u, &t.out, "12-list-sort.png");
                u.w.global::<crate::Popup>().set_open(false);
                // the small player as a bar under the page
                u.patch(json!({ "miniDock": true }));
                u.update_mini();
                u.w.window().set_maximized(true);
                t.step = 106;
                t.at = Instant::now();
            }
        }
        106 => {
            if since > Duration::from_secs(2) {
                let s = u.w.window().size();
                let ok = shot(u, &t.out, "13-maximized.png");
                note(&mut t, "maximized", json!({ "w": s.width, "h": s.height, "max": u.w.window().is_maximized(), "shot": ok }));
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
