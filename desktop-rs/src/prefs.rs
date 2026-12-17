//! Settings' rows, after SettingsScreen.kt (cats, SettingsRows): the categories and, in each, the rows a computer
//! has, in the same order, with the same words (translated by the engine) and the same Settings fields. The
//! settings themselves live in the engine's store (settings.json, shared with the Kotlin app); a change is sent
//! as the changed fields only (settingsPatch).

use serde_json::{json, Value};

pub struct Cat { pub key: &'static str, pub icon: &'static str, pub title: &'static str, pub sub: &'static str }

pub const CATS: &[Cat] = &[
    Cat { key: "display", icon: "palette", title: "Display & theme", sub: "Theme, text size, tabs" },
    Cat { key: "language", icon: "language", title: "Language & region", sub: "The app's language, the region of videos" },
    Cat { key: "player", icon: "play-circle", title: "Player & playback", sub: "Speed, autoplay, captions, background play" },
    Cat { key: "quality", icon: "high-quality", title: "Quality", sub: "Resolution, mobile data, video codec" },
    Cat { key: "music", icon: "music", title: "Music", sub: "Sound only, lyrics" },
    Cat { key: "focus", icon: "feed", title: "Feeds & focus", sub: "Home, Shorts, thumbnails, what's under the video" },
    Cat { key: "home", icon: "home", title: "Home page", sub: "Continue watching, Shorts, your interests, its rows" },
    Cat { key: "integrations", icon: "extension", title: "Integrations", sub: "SponsorBlock, DeArrow, dislikes" },
    Cat { key: "wellbeing", icon: "wellbeing", title: "Wellbeing", sub: "Watch time and break reminders" },
    Cat { key: "data", icon: "database", title: "Your data", sub: "History, import and export, TubeHaus server" },
    Cat { key: "system", icon: "tune", title: "System", sub: "Start with Windows, the tray, new video notifications" },
    Cat { key: "about", icon: "info", title: "About", sub: "Version, updates, source code" },
];

#[derive(Clone)]
pub enum Kind {
    /// a Settings field that is a Boolean; [invert]: the row says the opposite (Logo in the top bar = !hideLogo)
    Toggle { field: &'static str, invert: bool },
    /// a field with one of these values
    Choice { field: &'static str, opts: Vec<(Value, String)> },
    /// opens a page or does something
    Item { action: &'static str },
    Note,
}

#[derive(Clone)]
pub struct Def {
    pub cat: &'static str,
    pub key: String,
    pub title: String,
    pub sub: String,
    pub kind: Kind,
    pub enabled: bool,
    pub danger: bool,
    /// shown as a segmented row (a few short choices)
    pub seg: bool,
}

fn t(s: &str) -> String { crate::engine::tr(s) }

fn toggle(cat: &'static str, field: &'static str, title: &str, sub: &str) -> Def {
    Def { cat, key: field.into(), title: t(title), sub: if sub.is_empty() { String::new() } else { t(sub) }, kind: Kind::Toggle { field, invert: false }, enabled: true, danger: false, seg: false }
}
fn toggle_not(cat: &'static str, field: &'static str, title: &str, sub: &str) -> Def {
    Def { kind: Kind::Toggle { field, invert: true }, ..toggle(cat, field, title, sub) }
}
fn choice(cat: &'static str, field: &'static str, title: &str, opts: Vec<(Value, String)>) -> Def {
    Def { cat, key: field.into(), title: t(title), sub: String::new(), kind: Kind::Choice { field, opts }, enabled: true, danger: false, seg: false }
}
fn seg(cat: &'static str, field: &'static str, title: &str, opts: Vec<(Value, String)>) -> Def {
    Def { seg: true, ..choice(cat, field, title, opts) }
}
fn item(cat: &'static str, action: &'static str, title: &str, sub: &str) -> Def {
    Def { cat, key: action.into(), title: t(title), sub: if sub.is_empty() { String::new() } else { t(sub) }, kind: Kind::Item { action }, enabled: true, danger: false, seg: false }
}
fn raw_item(cat: &'static str, action: &'static str, title: String, sub: String) -> Def {
    Def { cat, key: action.into(), title, sub, kind: Kind::Item { action }, enabled: true, danger: false, seg: false }
}
fn o(v: Value, label: &str) -> (Value, String) { (v, t(label)) }
fn ol(v: Value, label: String) -> (Value, String) { (v, label) }

pub const LANGS: &[(&str, &str)] = &[
    ("en", "English"), ("ko", "한국어"), ("es", "Español"), ("ja", "日本語"), ("de", "Deutsch"), ("zh", "简体中文"),
    ("zh-TW", "繁體中文"), ("pt", "Português"), ("fr", "Français"), ("ru", "Русский"), ("hi", "हिन्दी"),
    ("id", "Bahasa Indonesia"), ("tr", "Türkçe"), ("bn", "বাংলা"), ("uk", "Українська"), ("vi", "Tiếng Việt"),
    ("pl", "Polski"), ("ar", "العربية"), ("it", "Italiano"),
];

pub const REGIONS: &[&str] = &["", "US", "KR", "JP", "GB", "DE", "FR", "ES", "IT", "BR", "IN", "ID", "MX", "CA", "AU", "RU", "TR", "VN", "PL", "UA", "TW", "HK", "NL", "SE", "PH", "TH", "AR", "SA", "EG", "NG"];

fn minutes(m: i64) -> String {
    if m >= 60 && m % 60 == 0 { t("{n} h").replace("{n}", &(m / 60).to_string()) }
    else if m >= 60 { format!("{} {}", t("{n} h").replace("{n}", &(m / 60).to_string()), t("{n} min").replace("{n}", &(m % 60).to_string())) }
    else { t("{n} min").replace("{n}", &m.to_string()) }
}

/// every row a computer has, in SettingsScreen.kt's order; [s] the settings as they are now
pub fn all(s: &Value, version: &str, devices: &[String]) -> Vec<Def> {
    let b = |k: &str| s[k].as_bool().unwrap_or(false);
    let mut r: Vec<Def> = Vec::new();

    // ---------------------------------------------------------------- display
    r.push(seg("display", "dark", "Theme", vec![o(json!(0), "Follow the system"), o(json!(1), "Light"), o(json!(2), "Dark"), o(json!(3), "Black (AMOLED)")]));
    if s["dark"].as_i64().unwrap_or(0) == 0 {
        r.push(seg("display", "nightTheme", "When it's dark", vec![o(json!(2), "Dark"), o(json!(3), "Black (AMOLED)")]));
    }
    r.push(seg("display", "look", "Design", vec![o(json!(3), "TubeHaus 1.5"), o(json!(0), "Classic"), ol(json!(4), "YouTube".into())]));
    r.push(seg("display", "corners", "Corners", vec![o(json!(0), "Square"), o(json!(50), "Less round"), o(json!(100), "Normal"), o(json!(150), "Rounder"), o(json!(200), "Round")]));
    r.push(toggle("display", "compactList", "Compact list", "Videos as small rows, the picture beside the title, so more fit on the screen"));
    r.push(toggle("display", "relatedCards", "Big cards under the video", "What comes next as big pictures, not a list"));
    r.push(seg("display", "textScale", "Text size", vec![o(json!(1.0), "Normal"), o(json!(1.15), "Large"), o(json!(1.3), "Larger"), o(json!(1.5), "Largest")]));
    r.push(choice("display", "sideTab", "Beside the video", vec![o(json!("next"), "Up next"), o(json!("comments"), "Comments")]));
    r.push(toggle_not("display", "hideMusicTab", "Music tab", "Music in the tabs"));
    r.push(toggle_not("display", "hideLogo", "Logo in the top bar", "The TubeHaus name and house at the top"));
    r.push(toggle_not("display", "noIntro", "Opening animation", "The TubeHaus logo for about two seconds when the app opens"));

    // ---------------------------------------------------------------- language
    r.push(choice("language", "lang", "Language", LANGS.iter().map(|(k, n)| (json!(k), n.to_string())).collect()));
    r.push(choice("language", "region", "Region", REGIONS.iter().map(|c| if c.is_empty() { o(json!(""), "From this device") } else { (json!(c), c.to_string()) }).collect()));
    let mut langs = vec![o(json!(""), "The original")];
    langs.extend(LANGS.iter().map(|(k, n)| (json!(k), n.to_string())));
    r.push(choice("language", "audioLang", "Audio language", langs));

    // ---------------------------------------------------------------- player
    r.push(toggle("player", "leaveVideoPause", "Pause when leaving the video page", "No mini player: the video pauses"));
    let speeds = [0.25, 0.5, 0.75, 1.0, 1.25, 1.5, 1.75, 2.0, 2.5, 3.0, 4.0];
    r.push(choice("player", "speed", "Default speed", speeds.iter().map(|x| if *x == 1.0 { o(json!(1.0), "Normal") } else { ol(json!(x), format!("{x}x")) }).collect()));
    r.push(toggle("player", "speedPerChannel", "Remember the speed for each channel", "A speed you pick while watching is kept for that channel's videos"));
    r.push(toggle("player", "autoplay", "Autoplay", "Play the next video when one ends; off, a Short you open plays alone"));
    r.push(toggle("player", "captions", "Captions", "Turn captions on when a video has them"));
    r.push(choice("player", "captionSize", "Caption size", [50, 75, 100, 150, 200].iter().map(|x| ol(json!(x), format!("{x}%"))).collect()));
    r.push(choice("player", "captionBg", "Caption background", [0, 50, 75, 100].iter().map(|x| ol(json!(x), format!("{x}%"))).collect()));
    r.push(choice("player", "captionPos", "Caption position", vec![o(json!(0), "At the bottom"), o(json!(1), "A little higher"), o(json!(2), "At the top")]));
    r.push(toggle("player", "heatmap", "Most replayed", "A wave over the seek bar shows the parts people watch again"));
    r.push(toggle("player", "watchFocus", "Only the video", "No up next beside it; the comments open with a button"));
    r.push(toggle("player", "longBuffer", "Read further ahead", "About 20 minutes of the video instead of 5, for fewer stops on a fast connection. Uses more memory"));
    r.push(toggle("player", "lightPicture", "Lower processor use", "The picture is drawn at most 720p with a quicker scaler: less work for an older processor, a little less sharp"));
    let mut outs = vec![o(json!(""), "System default")];
    outs.extend(devices.iter().map(|d| (json!(d), d.clone())));
    r.push(choice("player", "audioDevice", "Sound output", outs));
    r.push(toggle("player", "soundNorm", "Loudness matching", "Uses the loudness YouTube gives for each video: loud videos and songs are turned down so everything plays at a similar level"));

    // ---------------------------------------------------------------- quality
    let hl = |h: i64| if h == 0 { t("Best available") } else { format!("{h}p") };
    r.push(choice("quality", "maxHeight", "Quality", [0, 2160, 1440, 1080, 720, 480, 360, 240, 144].iter().map(|h| (json!(h), hl(*h))).collect()));
    r.push(choice("quality", "fpsPref", "Frame rate", vec![o(json!(""), "Automatic"), o(json!("res"), "Resolution first, 60 fps at the same size"), o(json!("fps"), "60 fps first, then the highest resolution")]));
    r.push(choice("quality", "codec", "Video codec", vec![o(json!(""), "Automatic"), ol(json!("h264"), "H.264 (AVC)".into()), ol(json!("vp9"), "VP9".into()), ol(json!("av1"), "AV1".into())]));
    r.push(choice("quality", "audioQuality", "Sound quality", vec![o(json!(""), "Best"), ol(json!("opus"), "Opus".into()), ol(json!("m4a"), "M4A (AAC)".into()), o(json!("low"), "Data saver")]));
    r.push(toggle("quality", "hdr", "Play HDR videos", "HDR is shown toned down to fit an ordinary screen"));

    // ---------------------------------------------------------------- music
    r.push(toggle("music", "musicAudioOnly", "Sound only for music", "Songs from the Music tab load only their sound, which saves data. \"Watch video\" brings the picture back."));
    r.push(choice("music", "lyricsAt", "Lyrics position", [25, 35, 45, 55, 65].iter().map(|x| ol(json!(x), if *x == 45 { format!("{x}% ({})", t("Default")) } else { format!("{x}%") })).collect()));
    r.push(choice("music", "lyricsShift", "Lyrics timing", [-1000, -500, 0, 250, 500, 750, 1000, 1500, 2000, 3000].iter()
        .map(|x| ol(json!(x), if *x == 0 { t("As it comes") } else { format!("{}{:.2} s", if *x > 0 { "+" } else { "" }, *x as f64 / 1000.0) })).collect()));
    r.push(item("music", "clear-music", "Clear music history", "Recently played songs, searches and opened albums"));

    // ---------------------------------------------------------------- focus
    r.push(toggle("focus", "calm", "Calm mode", "No view counts, no Shorts, nothing plays by itself"));
    r.push(toggle("focus", "hideThumbs", "Hide thumbnails", "Titles only, no pictures to click on"));
    r.push(toggle("focus", "hideComments", "Hide comments", "No comments under videos"));
    r.push(toggle("focus", "hideWatched", "Hide watched videos", "Videos you've watched to the end are left out of Home, Subscriptions, search and related videos"));
    r.push(seg("focus", "homeStart", "Home opens on", vec![o(json!(0), "All"), o(json!(2), "New to you"), o(json!(1), "Discover")]));
    r.push(toggle("focus", "homeOff", "Turn off the home feed", "Home becomes a search page"));
    r.push(toggle("focus", "dimWatched", "Fade watched videos", "In Subscriptions, videos you've watched are drawn faded"));
    r.push(toggle("focus", "subsFeedOff", "Turn off the subscription feed", "Subscriptions shows your channels, not their new videos"));
    r.push(toggle("focus", "hideShorts", "Hide Shorts", "No Shorts tab, no Shorts in lists"));
    r.push(toggle("focus", "hideRelated", "Hide related videos", "Nothing suggested next to or under a video"));
    r.push(choice("focus", "underVideo", "Under the video", vec![o(json!(0), "Everything"), o(json!(1), "Only the title"), o(json!(2), "Nothing, just the player")]));

    // ---------------------------------------------------------------- home
    r.push(item("home", "interests", "Your interests", "Add or remove the topics Home and recommendations start from"));
    r.push(toggle("home", "homeFocused", "Focused Home", "Only videos close to what you watch and subscribe to: no starter topics or exploring. Discover still has the rest"));
    r.push(toggle("home", "continueHome", "Continue watching on Home", "Home starts with the video you stopped in the middle, even after TubeHaus was closed"));

    // ---------------------------------------------------------------- integrations
    r.push(Def { title: "SponsorBlock".into(), ..toggle("integrations", "sponsor", "SponsorBlock", "Skips sponsors and other parts people marked inside videos (sponsor.ajay.app). Only 4 characters of a hash are sent, not the video") });
    r.push(Def { title: "DeArrow".into(), ..toggle("integrations", "dearrow", "DeArrow", "Titles and thumbnails people chose instead of clickbait (dearrow.ajay.app). Only 4 characters of a hash are sent, not the video") });
    let mut dt = toggle("integrations", "dearrowThumbs", "DeArrow thumbnails", "A frame people picked, straight from DeArrow's server");
    dt.enabled = b("dearrow");
    r.push(dt);
    r.push(toggle("integrations", "showDislikes", "Show dislikes", "An estimate from Return YouTube Dislike (returnyoutubedislikeapi.com), which is sent the video's ID"));

    // ---------------------------------------------------------------- wellbeing
    r.push(item("wellbeing", "stats", "Watch time", "By day, channel and month"));
    r.push(choice("wellbeing", "breakMinutes", "Remind me to take a break", [0, 15, 30, 45, 60, 90, 120].iter()
        .map(|m| if *m == 0 { o(json!(0), "Off") } else { ol(json!(m), t("Every {t}").replace("{t}", &minutes(*m))) }).collect()));
    r.push(choice("wellbeing", "dailyMinutes", "Daily reminder", [0, 30, 60, 90, 120, 180, 240].iter()
        .map(|m| if *m == 0 { o(json!(0), "Off") } else { ol(json!(m), t("After {t} a day").replace("{t}", &minutes(*m))) }).collect()));

    // ---------------------------------------------------------------- data
    r.push(toggle("data", "historyOff", "Pause watch history", "Videos you watch aren't added to history and don't shape recommendations"));
    r.push(toggle("data", "learnOff", "Don't learn from what I watch", "History stays, but Home and recommendations don't change from it"));
    r.push(item("data", "learned", "What TubeHaus learned about you", "See and change what your recommendations are based on"));
    r.push(item("data", "manage-subs", "Manage subscriptions", "Remove channels, or all of them"));
    r.push(item("data", "clear-history", "Clear watch history", ""));
    let mut erase = item("data", "erase", "Erase everything", "Subscriptions, history, playlists, what TubeHaus learned and settings, on this device");
    erase.danger = true;
    r.push(erase);

    // ---------------------------------------------------------------- system
    r.push(toggle("system", "closeToTray", "Close button minimizes to the tray", "TubeHaus keeps running by the clock; Quit in its icon's menu closes it"));
    r.push(toggle("system", "uploadAlerts", "New video notifications", "While TubeHaus is in the tray or in the background, a notification when a channel you follow uploads"));
    r.push(toggle("system", "onTop", "Always on top", "The TubeHaus window stays over the other windows"));

    // ---------------------------------------------------------------- about
    r.push(toggle("about", "checkUpdates", "Check for updates", "Each time the app opens, on GitHub: a newer version, and fixes for when YouTube changes something. Nothing about you is sent."));
    r.push(raw_item("about", "version", format!("TubeHaus {version}"), t("The desktop app, written in Rust")));
    r.push(item("about", "github", "Source code and updates", ""));
    if let Some(d) = r.last_mut() { d.sub = "github.com/biolend83/tubehaus".into(); }
    r.push(item("about", "kofi", "Support on Ko-fi", "Supporters get new versions to try first and a monthly note on what's coming"));
    r.push(raw_item("about", "discord", "Discord".into(), t("Help, bug reports, ideas and news")));
    r.push(item("about", "disclaimer", "Disclaimer", "TubeHaus is independent, free, open-source software, not affiliated with YouTube or Google. It doesn't host any videos and comes with no warranty."));

    // the toggles that stand for a field with more than two values
    for d in r.iter_mut() {
        if d.key == "leaveVideoPause" { d.kind = Kind::Toggle { field: "leaveVideo", invert: false }; }
    }
    r
}

/// the value shown for a row and whether a toggle is on
pub fn value(d: &Def, s: &Value) -> (bool, String) {
    match &d.kind {
        Kind::Toggle { field, invert } => {
            let v = &s[*field];
            let on = if *field == "leaveVideo" { v.as_i64() == Some(1) } else { v.as_bool().unwrap_or(false) };
            (on != *invert, String::new())
        }
        Kind::Choice { field, opts } => {
            let v = &s[*field];
            let label = opts.iter().find(|(k, _)| same(k, v)).map(|(_, l)| l.clone())
                .unwrap_or_else(|| match v { Value::String(x) => x.clone(), Value::Null => String::new(), x => x.to_string() });
            (false, label)
        }
        _ => (false, String::new()),
    }
}

/// a JSON number 1 and 1.0 are the same setting
pub fn same(a: &Value, b: &Value) -> bool {
    match (a.as_f64(), b.as_f64()) {
        (Some(x), Some(y)) => (x - y).abs() < 1e-6,
        _ => a == b,
    }
}

/// the patch a toggle makes
pub fn toggled(d: &Def, on: bool) -> Option<Value> {
    let Kind::Toggle { field, invert } = &d.kind else { return None };
    if *field == "leaveVideo" { return Some(json!({ "leaveVideo": if on { 1 } else { 0 } })); }
    let mut m = serde_json::Map::new();
    m.insert(field.to_string(), json!(on != *invert));
    // Fade watched videos and Hide watched videos go together as in the Kotlin app
    if *field == "dimWatched" && on { m.insert("hideWatched".into(), json!(false)); }
    Some(Value::Object(m))
}
