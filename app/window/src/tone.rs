//! The sound: the equalizer with its ready-made settings, the width of the two sides, the balance, the quiet parts brought up
//! at night, every song as loud as the other, and how long one runs over into the next. The same settings as in the apps
//! (Sound.kt) and in the browser. For songs; for videos too when that is switched on.
use std::time::{Duration, Instant};

use serde_json::{json, Value};
use slint::{ComponentHandle, Model, ModelRc, VecModel};

use crate::player::Sound;
use crate::{tr, with, Tone, Ui};

pub(crate) const PRESETS: &[(&str, [i8; 10])] = &[
    ("Flat", [0; 10]),
    ("More bass", [6, 5, 4, 2, 0, 0, 0, 0, 0, 0]),
    ("More treble", [0, 0, 0, 0, 0, 1, 2, 4, 5, 6]),
    ("Vocals", [-2, -2, -1, 1, 3, 4, 3, 1, 0, -1]),
    ("Pop", [-1, 1, 2, 3, 2, 0, -1, -1, 0, 1]),
    ("Rock", [4, 3, 2, 0, -1, -1, 1, 2, 3, 4]),
    ("Jazz", [3, 2, 1, 2, -1, -1, 0, 1, 2, 3]),
    ("Classical", [3, 2, 1, 0, 0, 0, -1, -1, 1, 2]),
    ("Electronic", [5, 4, 1, 0, -2, 1, 0, 1, 4, 5]),
    ("Acoustic", [3, 3, 2, 1, 1, 1, 2, 2, 2, 1]),
    ("Hip-hop", [5, 4, 2, 3, -1, -1, 1, 0, 1, 2]),
    ("Speech", [-4, -3, -1, 1, 3, 4, 4, 2, 0, -2]),
];

/// what belongs to the equalizer among the settings
const KEYS: [&str; 8] = ["eqOn", "eqGains", "soundWidth", "soundBalance", "nightSound", "soundNorm", "soundVideo", "crossfade"];

fn bands(s: &Value) -> [f32; 10] {
    let mut g = [0.0; 10];
    if let Some(a) = s["eqGains"].as_array().filter(|a| a.len() == 10) { for (to, v) in g.iter_mut().zip(a) { *to = (v.as_f64().unwrap_or(0.0) as f32).clamp(-12.0, 12.0); } }
    g
}

fn preset_of(g: &[f32; 10]) -> Option<usize> { PRESETS.iter().position(|p| p.1.iter().zip(g).all(|(a, b)| (f32::from(*a) - b).abs() < 0.05)) }

/// What is done to a song's or a video's sound. `loud`: how many dB louder than the rest YouTube says it is.
pub(crate) fn sound_for(s: &Value, loud: Option<f32>, song: bool) -> Sound {
    let even = s["soundNorm"].as_bool().unwrap_or(true);
    // (quieter ones stay as they are)
    let gain = if even { loud.map_or(0.0, |l| -f64::from(l.clamp(0.0, 20.0))) } else { 0.0 };
    let night = s["nightSound"] == true;
    if !song && s["soundVideo"] != true { return Sound { gain_db: gain, night, ..Default::default() }; }
    let bands = if s["eqOn"] == true { bands(s) } else { [0.0; 10] };
    // room for what is raised, or it would be cut off at the top
    let most = f64::from(bands.iter().copied().fold(0.0, f32::max));
    Sound {
        gain_db: gain - 0.75 * most, bands, night,
        width: s["soundWidth"].as_i64().unwrap_or(100).clamp(0, 200) as i32,
        balance: s["soundBalance"].as_i64().unwrap_or(0).clamp(-100, 100) as i32,
    }
}

impl Ui {
    /// The sound of what plays, as the settings are now.
    pub(crate) fn apply_sound(&self) {
        if let Some(s) = self.player.stream() { self.player.set_sound(&sound_for(&self.settings, s.loudness_db, false)); }
        self.steady.each(|p| if let Some(s) = p.stream() { p.set_sound(&sound_for(&self.settings, s.loudness_db, true)); });
    }

    /// Both windows have the box.
    pub(crate) fn fill_tone(&self) {
        let g = bands(&self.settings);
        let num = |k: &str, d: i64| self.settings[k].as_f64().map_or(d as i32, |n| n as i32);
        for t in [self.w.global::<Tone>(), self.music.w.global::<Tone>()] {
            t.set_on(self.flag("eqOn"));
            // (in their places: a band drawn anew would slip out of the hand that moves it)
            let have = t.get_bands();
            if have.row_count() == g.len() { for (i, v) in g.iter().enumerate() { if have.row_data(i) != Some(*v) { have.set_row_data(i, *v); } } }
            else { t.set_bands(ModelRc::new(VecModel::from(g.to_vec()))); }
            let (names, had): (Vec<_>, _) = (PRESETS.iter().map(|p| tr(p.0)).collect(), t.get_presets());
            if had.row_count() != names.len() || had.row_data(0) != names.first().cloned() { t.set_presets(ModelRc::new(VecModel::from(names))); }
            t.set_preset(preset_of(&g).map_or(-1, |i| i as i32));
            t.set_width(num("soundWidth", 100).clamp(0, 200));
            t.set_balance(num("soundBalance", 0).clamp(-100, 100));
            t.set_night(self.flag("nightSound"));
            t.set_even(self.settings["soundNorm"].as_bool().unwrap_or(true));
            t.set_video(self.flag("soundVideo"));
            t.set_fade(num("crossfade", 0).clamp(0, 12));
        }
    }

    /// Heard at once, and written down when the hand rests.
    fn tone_set(&mut self, changes: Value) {
        let Some(c) = changes.as_object() else { return };
        for (k, v) in c { self.settings[k.as_str()] = v.clone(); }
        self.music.win.tone_due = Some(Instant::now() + Duration::from_millis(500));
        self.apply_sound();
        self.fill_tone();
    }

    pub(crate) fn tone_tick(&mut self, now: bool) {
        if !self.music.win.tone_due.is_some_and(|t| now || Instant::now() >= t) { return; }
        self.music.win.tone_due = None;
        let all: serde_json::Map<String, Value> = KEYS.iter().filter(|k| !self.settings[**k].is_null()).map(|k| ((*k).to_owned(), self.settings[*k].clone())).collect();
        self.patch(Value::Object(all));
    }

    fn tone_band(&mut self, i: usize, db: f32) {
        let mut g = bands(&self.settings);
        let Some(b) = g.get_mut(i) else { return };
        let db = db.clamp(-12.0, 12.0);
        if *b == db && self.flag("eqOn") { return; }
        *b = db;
        // (whoever moves a band wants to hear it)
        self.tone_set(json!({ "eqGains": g.to_vec(), "eqOn": true }));
    }
}

pub(crate) fn wire(t: &Tone<'_>) {
    t.on_set_on(|on| with(move |u| u.tone_set(json!({ "eqOn": on }))));
    t.on_band(|i, db| with(move |u| if i >= 0 { u.tone_band(i as usize, db) }));
    t.on_pick_preset(|i| with(move |u| if let Some(p) = PRESETS.get(i.max(0) as usize) { u.tone_set(json!({ "eqGains": p.1.to_vec(), "eqOn": true })) }));
    t.on_set_width(|n| with(move |u| u.tone_set(json!({ "soundWidth": n }))));
    t.on_set_balance(|n| with(move |u| u.tone_set(json!({ "soundBalance": n }))));
    t.on_set_night(|on| with(move |u| u.tone_set(json!({ "nightSound": on }))));
    t.on_set_even(|on| with(move |u| u.tone_set(json!({ "soundNorm": on }))));
    t.on_set_video(|on| with(move |u| u.tone_set(json!({ "soundVideo": on }))));
    t.on_set_fade(|n| with(move |u| u.tone_set(json!({ "crossfade": n }))));
    t.on_reset(|| with(|u| u.tone_set(json!({ "eqGains": PRESETS[0].1.to_vec(), "eqOn": false, "soundWidth": 100, "soundBalance": 0, "nightSound": false, "soundNorm": true, "crossfade": 0 }))));
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_video_keeps_its_sound_unless_told_otherwise() {
        let s = json!({ "eqOn": true, "eqGains": [6, 5, 4, 2, 0, 0, 0, 0, 0, 0], "soundWidth": 150, "soundBalance": -20 });
        let v = sound_for(&s, Some(4.0), false);
        assert_eq!((v.gain_db, v.bands, v.width, v.balance), (-4.0, [0.0; 10], 100, 0));
        let m = sound_for(&s, Some(4.0), true);
        // (4 dB louder than the rest, and the highest band raised by 6)
        assert_eq!((m.gain_db, m.bands[0], m.width, m.balance), (-8.5, 6.0, 150, -20));
        let mut both = s;
        both["soundVideo"] = true.into();
        assert_eq!(sound_for(&both, Some(4.0), false), m);
    }

    #[test]
    fn what_is_written_down_may_be_anything() {
        for bad in [json!({}), json!({ "eqOn": true, "eqGains": [1, 2] }), json!({ "eqOn": true, "eqGains": "x" })] { assert_eq!(sound_for(&bad, None, true), Sound::default()); }
        let wild = sound_for(&json!({ "eqOn": true, "eqGains": [99, null, 0, 0, 0, 0, 0, 0, 0, -99], "soundWidth": 900 }), Some(-3.0), true);
        assert_eq!((wild.bands[0], wild.bands[1], wild.bands[9], wild.width, wild.gain_db), (12.0, 0.0, -12.0, 200, -9.0));
    }

    #[test]
    fn a_preset_is_known_again() {
        for (i, p) in PRESETS.iter().enumerate() { assert_eq!(preset_of(&bands(&json!({ "eqGains": p.1.to_vec() }))), Some(i)); }
        assert_eq!(preset_of(&[0.5; 10]), None);
    }
}
