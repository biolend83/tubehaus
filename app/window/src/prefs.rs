//! Settings' rows, after SettingsScreen.kt (cats, SettingsRows): the categories and, in each, the rows a computer
//! has, in the same order, with the same words (translated by the engine) and the same Settings fields, the
//! group titles between them as Material 3's segmented lists. The settings themselves live in the engine's store
//! (settings.json, shared with the Kotlin app); a change is sent as the changed fields only (settingsPatch).

use serde_json::{json, Value};

pub struct Cat { pub key: &'static str, pub icon: &'static str, pub title: &'static str, pub sub: &'static str }

pub const CATS: &[Cat] = &[
    Cat { key: "display", icon: "palette", title: "Display & theme", sub: "Theme, text size, tabs" },
    Cat { key: "language", icon: "language", title: "Language & region", sub: "The app's language, the region of videos" },
    Cat { key: "player", icon: "play-circle", title: "Player & playback", sub: "Speed, autoplay, captions, background play" },
    Cat { key: "quality", icon: "high-quality", title: "Quality", sub: "Resolution, mobile data, video codec" },
    Cat { key: "music", icon: "music", title: "Music", sub: "TubeHaus Music, equalizer, lyrics" },
    Cat { key: "focus", icon: "feed", title: "Feeds & focus", sub: "Home, Shorts, thumbnails, what's under the video" },
    Cat { key: "home", icon: "home", title: "Home page", sub: "Continue watching, Shorts, your interests, its rows" },
    Cat { key: "integrations", icon: "extension", title: "Integrations", sub: "SponsorBlock, DeArrow, dislikes" },
    Cat { key: "wellbeing", icon: "wellbeing", title: "Wellbeing", sub: "Watch time and break reminders" },
    Cat { key: "data", icon: "database", title: "Your data", sub: "History, import and export, TubeHaus server" },
    Cat { key: "system", icon: "tune", title: "System", sub: "Start with Windows, the tray, new video notifications" },
    Cat { key: "about", icon: "info", title: "About", sub: "Version, updates, source code" },
];

pub fn cat_title(key: &str) -> &'static str {
    CATS.iter().find(|c| c.key == key).map(|c| c.title).unwrap_or("Settings")
}
pub fn cat_icon(key: &str) -> &'static str {
    CATS.iter().find(|c| c.key == key).map(|c| c.icon).unwrap_or("info")
}

/// what a row is and what it changes
#[derive(Clone)]
pub enum Kind {
    /// a Settings field that is a Boolean; [invert]: the row says the opposite (Logo in the top bar = !hideLogo)
    Toggle { field: &'static str, invert: bool },
    /// a number field: on while it is [val], off puts it back to 0 (leaveVideo: 1 pause, 2 stop)
    Eq { field: &'static str, val: i64 },
    /// a list field: on while [item] is in it ([present]) or while it isn't (homeHidden, hideUnder)
    InList { field: &'static str, item: &'static str, present: bool },
    /// a field with one of these values
    Choice { field: &'static str, opts: Vec<(Value, String)> },
    /// one SponsorBlock category: by itself, a button, or not shown (sponsorCats, sponsorIgnore)
    Sponsor { cat: &'static str },
    /// a switch the app keeps itself, not in Settings (Start with Windows)
    Act { action: &'static str },
    /// opens a page or does something
    Item { action: &'static str },
    /// a grey explanation in a lighter box
    Note,
    /// a title over a group, outside the cards
    Group,
    /// a text box: [list] the words separated by commas (blockWords), [secret] dots for the letters
    Text { field: &'static str, list: bool, secret: bool, hint: &'static str },
    /// the keyboard shortcuts, a key and what it does on each line
    Keys,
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
    /// shown as a segmented row (a few short choices side by side)
    pub seg: bool,
    /// set in under the row before (the parts of a group that a switch above turns on)
    pub indent: bool,
    /// a switch's state when the app knows it, not Settings (Act)
    pub on: Option<bool>,
    /// the shortcuts of a Keys row
    pub keys: Vec<(String, String)>,
}

/// what the rows need besides Settings
pub struct Ctx<'a> {
    pub version: &'a str,
    pub devices: &'a [String],
    pub autostart: bool,
    /// minutes watched today, video and music
    pub today_min: i64,
    /// the region of this computer (ko-KR → KR)
    pub device_region: String,
    /// the program's own switches (../../src/desk.rs), the person's own server when it is in use, and who is signed in there
    pub desk: &'a Value,
    pub away: String,
    pub user: String,
}

/// "ko" → "한국어"
pub fn language_name(l: &str) -> String { LANGS.iter().find(|x| x.0 == l).map_or(l, |x| x.1).to_owned() }

fn t(s: &str) -> String { crate::engine::tr(s) }

fn def(cat: &'static str, key: &str, title: String, sub: String, kind: Kind) -> Def {
    Def { cat, key: key.into(), title, sub, kind, enabled: true, danger: false, seg: false, indent: false, on: None, keys: vec![] }
}
fn ts(sub: &str) -> String { if sub.is_empty() { String::new() } else { t(sub) } }
fn toggle(cat: &'static str, field: &'static str, title: &str, sub: &str) -> Def {
    def(cat, field, t(title), ts(sub), Kind::Toggle { field, invert: false })
}
fn toggle_not(cat: &'static str, field: &'static str, title: &str, sub: &str) -> Def {
    def(cat, field, t(title), ts(sub), Kind::Toggle { field, invert: true })
}
fn choice(cat: &'static str, field: &'static str, title: &str, opts: Vec<(Value, String)>) -> Def {
    def(cat, field, t(title), String::new(), Kind::Choice { field, opts })
}
fn seg(cat: &'static str, field: &'static str, title: &str, opts: Vec<(Value, String)>) -> Def {
    Def { seg: true, ..choice(cat, field, title, opts) }
}
fn item(cat: &'static str, action: &'static str, title: &str, sub: &str) -> Def {
    def(cat, action, t(title), ts(sub), Kind::Item { action })
}
fn note(cat: &'static str, key: &str, text: String) -> Def {
    def(cat, key, String::new(), text, Kind::Note)
}
fn group(cat: &'static str, key: &str, title: String) -> Def {
    def(cat, &format!("group:{key}"), title, String::new(), Kind::Group)
}
fn in_list(cat: &'static str, field: &'static str, item: &'static str, present: bool, title: String, sub: String) -> Def {
    def(cat, &format!("{field}:{item}"), title, sub, Kind::InList { field, item, present })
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

/// the side menu's extra entries (App.kt RAIL_EXTRAS, railExtra)
pub const RAIL_EXTRAS: &[(&str, &str)] = &[
    ("wl", "Watch later"), ("history", "History"), ("likes", "Liked videos"), ("downloads", "Downloads"), ("channels", "Channels"), ("stats", "Watch time"),
];

/// what's under a video, each part on its own (SettingsScreen.kt UNDER_PARTS)
pub const UNDER_PARTS: &[(&str, &str)] = &[
    ("title", "Title"), ("views", "View count"), ("date", "Upload date"), ("channel", "Channel"),
    ("subscribers", "Subscriber count"), ("subscribe", "Subscribe button"), ("likes", "Like and dislike"),
    ("later", "Watch later"), ("save", "Save to playlist"), ("share", "Share"), ("download", "Download"),
    ("description", "Description"),
];

/// Home's rows (Home2.kt HOME_PARTS); the greeting is a touch screen's
pub const HOME_PARTS: &[(&str, &str)] = &[
    ("shorts", "Shorts row"), ("interests", "Your interests"), ("subs", "New from your subscriptions"),
    ("related", "More like what you watched"), ("channels", "Channels you might like"), ("picked", "Rows picked for a topic"),
];

/// SponsorBlock's categories (SponsorBlock.kt CATS) and the highlight
pub const SPONSOR_CATS: &[(&str, &str)] = &[
    ("sponsor", "Sponsor"), ("selfpromo", "Self-promotion"), ("interaction", "Subscribe and like reminders"), ("intro", "Intro"),
    ("outro", "Endcards and credits"), ("preview", "Preview and recap"), ("music_offtopic", "Non-music part"), ("filler", "Filler"),
];
pub const HIGHLIGHT: &str = "poi_highlight";

/// "1 h 25 min", "40 min" (SettingsScreen.kt minutesText)
pub fn minutes_text(m: i64) -> String {
    if m >= 60 { t("{h} h {m} min").replace("{h}", &(m / 60).to_string()).replace("{m}", &(m % 60).to_string()) }
    else { t("{m} min").replace("{m}", &m.to_string()) }
}

/// "1.5 s" (SettingsScreen.kt shortSecs)
fn short_secs(ms: i64) -> String {
    (if ms % 1000 == 0 { format!("{}", ms / 1000) } else { format!("{}.{}", ms / 1000, ms % 1000 / 100) }) + " s"
}

fn hh(h: i64) -> String { format!("{h:02}:00") }

/// every row a computer has, in SettingsScreen.kt's order; [s] the settings as they are now
pub fn all(s: &Value, c: &Ctx) -> Vec<Def> {
    let b = |k: &str| s[k].as_bool().unwrap_or(false);
    let n = |k: &str| s[k].as_i64().unwrap_or(0);
    let mut r: Vec<Def> = Vec::new();

    // ---------------------------------------------------------------- display
    r.push(seg("display", "motion", "Motion", vec![o(json!(0), "Full"), o(json!(1), "Reduced"), o(json!(2), "Off")]));
    r.push(seg("display", "dark", "Theme", vec![o(json!(0), "Follow the system"), o(json!(1), "Light"), o(json!(2), "Dark"), o(json!(3), "Black (AMOLED)")]));
    if n("dark") == 0 {
        r.push(seg("display", "nightTheme", "When it's dark", vec![o(json!(2), "Dark"), o(json!(3), "Black (AMOLED)")]));
    }
    r.push(seg("display", "deskLook", "Design", vec![ol(json!(5), "TubeHaus 4".into()), ol(json!(4), "YouTube".into()), o(json!(3), "TubeHaus 1.5"), o(json!(0), "Classic")]));
    r.push(seg("display", "corners", "Corners", vec![o(json!(0), "Square"), o(json!(50), "Less round"), o(json!(100), "Normal"), o(json!(150), "Rounder"), o(json!(200), "Round")]));
    r.push(seg("display", "textScale", "Text size", vec![o(json!(1.0), "Normal"), o(json!(1.15), "Large"), o(json!(1.3), "Larger"), o(json!(1.5), "Largest")]));
    r.push(toggle("display", "miniDetails", "Title under the mini player", "Off: the video alone, its buttons on it when tapped"));
    r.push(toggle("display", "miniDock", "Mini player at the bottom", "A bar under the page instead of a small video over it"));
    r.push(choice("display", "sideTab", "Beside the video", vec![o(json!("next"), "Up next"), o(json!("comments"), "Comments")]));
    r.push(toggle_not("display", "noNeon", "Neon frame", "Lights running round the video playing, in its list"));
    r.push(toggle("display", "openInMusic", "Start with TubeHaus Music", "Only the music window opens when the app starts (Ctrl+Shift+M goes from one to the other)"));
    for (k, label) in RAIL_EXTRAS {
        r.push(in_list("display", "railExtra", k, true, t(label), t("Show in the side menu, below the tabs")));
    }
    r.push(toggle_not("display", "hideLogo", "Logo in the top bar", "The TubeHaus name and house at the top"));
    r.push(toggle_not("display", "noIntro", "Opening animation", "The TubeHaus logo for about two seconds when the app opens"));

    // ---------------------------------------------------------------- language
    r.push(choice("language", "lang", "Language", LANGS.iter().map(|(k, n)| (json!(k), n.to_string())).collect()));
    let here = if c.device_region.is_empty() { t("From this device") } else { format!("{} ({})", c.device_region, t("from this device")) };
    r.push(choice("language", "region", "Region", REGIONS.iter().map(|x| if x.is_empty() { ol(json!(""), here.clone()) } else { (json!(x), x.to_string()) }).collect()));
    let mut langs = vec![o(json!(""), "The original")];
    langs.extend(LANGS.iter().map(|(k, n)| (json!(k), n.to_string())));
    r.push(choice("language", "audioLang", "Audio language", langs));
    r.push(toggle("language", "trTitles", "Translate titles", "Titles written in another script are shown in your language. They go to Google's translator"));

    // ---------------------------------------------------------------- player
    r.push(def("player", "leaveVideo:1", t("Pause when leaving the video page"), t("No mini player: the video pauses"), Kind::Eq { field: "leaveVideo", val: 1 }));
    r.push(def("player", "leaveVideo:2", t("Stop when leaving the video page"), t("No mini player: the video closes"), Kind::Eq { field: "leaveVideo", val: 2 }));
    r.push(item("player", "perks", "Your benefits", "No ads, background play, downloads and more"));
    let speeds = [0.25, 0.5, 0.75, 1.0, 1.25, 1.5, 1.75, 2.0, 2.5, 3.0, 4.0];
    r.push(choice("player", "speed", "Default speed", speeds.iter().map(|x| if *x == 1.0 { o(json!(1.0), "Normal") } else { ol(json!(x), format!("{x}x")) }).collect()));
    r.push(toggle("player", "speedPerChannel", "Remember the speed for each channel", "A speed you pick while watching is kept for that channel's videos"));
    let ch_speeds = s["channelSpeed"].as_object().map(|m| m.len()).unwrap_or(0);
    if ch_speeds > 0 {
        r.push(def("player", "forget-speeds", t("Forget the channel speeds"), t("{n} channels have a speed of their own").replace("{n}", &ch_speeds.to_string()), Kind::Item { action: "forget-speeds" }));
    }
    let mut auto = toggle("player", "autoplay", "Autoplay", if b("calm") { "Off while Calm mode is on" } else { "Play the next video when one ends; off, a Short you open plays alone" });
    auto.on = Some(b("autoplay") && !b("calm"));
    r.push(auto);
    r.push(toggle("player", "chapterSkip", "Next and Previous by chapters", "In a video split into chapters, such as an album: Next goes to the next chapter, and pressed twice quickly to the next video. Previous goes back to the start of the chapter, or near its start to the one before"));
    if b("chapterSkip") {
        r.push(Def { indent: true, ..choice("player", "chapterDoubleMs", "Press Next twice within", [300, 500, 700, 1000, 1500, 2000].iter().map(|x| ol(json!(x), short_secs(*x))).collect()) });
        r.push(Def { indent: true, ..choice("player", "chapterBackMs", "Previous restarts the chapter after", [1000, 2000, 3000, 4000, 5000, 7000, 10000, 15000].iter().map(|x| ol(json!(x), short_secs(*x))).collect()) });
    }
    r.push(toggle("player", "prevVideo", "Previous goes to the video before", "In a video's first 3 seconds, Previous opens the one you watched before it, where you left it"));
    r.push(toggle("player", "captions", "Captions", "Turn captions on when a video has them"));
    r.push(choice("player", "captionSize", "Caption size", [50, 75, 100, 150, 200].iter().map(|x| ol(json!(x), format!("{x}%"))).collect()));
    r.push(choice("player", "captionBg", "Caption background", [0, 50, 75, 100].iter().map(|x| ol(json!(x), format!("{x}%"))).collect()));
    r.push(choice("player", "captionPos", "Caption position", vec![o(json!(0), "At the bottom"), o(json!(1), "A little higher"), o(json!(2), "At the top")]));
    r.push(toggle("player", "heatmap", "Most replayed", "A wave over the seek bar shows the parts people watch again"));
    r.push(toggle("player", "commentMoments", "Moments from comments", "Times people mention in the top comments show as dots on the seek bar with what they said, and a comment that lists the parts gives chapters"));
    // null: on a touch screen only (PlayerControls.kt progressLine)
    let mut pl = toggle("player", "progressLine", "Progress line under the video", "A thin line shows how far the video has played while the controls are hidden");
    pl.on = Some(s["progressLine"].as_bool().unwrap_or(false));
    r.push(pl);
    r.push(toggle("player", "watchFocus", "Only the video", "No up next beside it; the comments open with a button"));
    r.push(toggle("player", "longBuffer", "Read further ahead", "About 20 minutes of the video instead of 5, for fewer stops on a fast connection. Uses more memory"));
    r.push(toggle("player", "lightPicture", "Lower processor use", "The picture is drawn at most 720p with a quicker scaler: less work for an older processor, a little less sharp"));
    if !c.devices.is_empty() {
        let mut outs = vec![o(json!(""), "System default")];
        outs.extend(c.devices.iter().map(|d| (json!(d), d.clone())));
        r.push(choice("player", "audioDevice", "Sound output", outs));
    }
    r.push(toggle("player", "soundNorm", "Loudness matching", "Uses the loudness YouTube gives for each video: loud videos and songs are turned down so everything plays at a similar level"));
    r.push(group("player", "buttons", t("Buttons on the video")));
    r.push(toggle("player", "btnSpeed", "Speed button", "The speed: the mouse wheel over it changes it by 0.1x, a click puts it back to 1x"));
    r.push(toggle("player", "btnShot", "Screenshot button", "Saves the frame showing now in Pictures › TubeHaus and copies it"));
    r.push(toggle("player", "btnPicture", "Picture button", "Brightness, contrast, colour and sharpness of the video"));
    r.push(toggle("player", "btnBoost", "Volume boost button", "Louder than the slider's highest, up to twice"));

    // ---------------------------------------------------------------- quality
    let hl = |h: i64| if h == 0 { t("Best available") } else { format!("{h}p") };
    r.push(choice("quality", "maxHeight", "Quality", [0, 2160, 1440, 1080, 720, 480, 360, 240, 144].iter().map(|h| (json!(h), hl(*h))).collect()));
    r.push(choice("quality", "fpsPref", "Frame rate", vec![o(json!(""), "Automatic"), o(json!("res"), "Resolution first, 60 fps at the same size"), o(json!("fps"), "60 fps first, then the highest resolution")]));
    r.push(choice("quality", "codec", "Video codec", vec![o(json!(""), "Automatic"), ol(json!("h264"), "H.264 (AVC)".into()), ol(json!("vp9"), "VP9".into()), ol(json!("av1"), "AV1".into())]));
    r.push(choice("quality", "audioQuality", "Sound quality", vec![o(json!(""), "Best"), ol(json!("opus"), "Opus".into()), ol(json!("m4a"), "M4A (AAC)".into()), o(json!("low"), "Data saver")]));
    r.push(toggle("quality", "hdr", "Play HDR videos", "HDR is shown toned down to fit an ordinary screen"));
    r.push(note("quality", "note:codec", t("Automatic picks what this device decodes best. H.264 is the most compatible, VP9 and AV1 look better for the same data but need a newer device. A video without the codec plays in another.")));

    // ---------------------------------------------------------------- music
    r.push(item("music", "music-window", "Open TubeHaus Music", "Music has a window of its own, and plays on while you do something else"));
    if crate::shortcut::CAN { r.push(item("music", "music-shortcut", "Add a TubeHaus Music shortcut", "Starts only the music, without this window")); }
    r.push(item("music", "equalizer", "Equalizer", "Bass, treble, ready-made sounds, balance, the same loudness for every song"));
    r.push(choice("music", "crossfade", "Crossfade", [0, 2, 4, 6, 8, 10, 12].iter().map(|x| ol(json!(x), if *x == 0 { t("Off") } else { format!("{x} s") })).collect()));
    r.push(choice("music", "lyricsAt", "Lyrics position", [25, 35, 45, 55, 65].iter().map(|x| ol(json!(x), if *x == 45 { format!("{x}% ({})", t("Default")) } else { format!("{x}%") })).collect()));
    let shift = |ms: i64| if ms == 0 { format!("0 ({})", t("Default")) } else { format!("{}{}.{} s", if ms > 0 { "+" } else { "-" }, ms.abs() / 1000, ms.abs() % 1000 / 100) };
    r.push(choice("music", "lyricsShift", "Lyrics timing", [-1000, -500, 0, 250, 500, 750, 1000, 1500, 2000, 3000].iter().map(|x| ol(json!(x), shift(*x))).collect()));
    r.push(note("music", "note:lyrics", t("Lyrics are looked for first on YouTube Music (only the song's video id is sent), then on LRCLIB (lrclib.net), a free database of lyrics (the song's title and artist are sent). Only when you open the lyrics.")));
    r.push(item("music", "clear-music", "Clear music history", "Recently played songs, searches and opened albums"));

    // ---------------------------------------------------------------- focus
    r.push(toggle("focus", "calm", "Calm mode", "No view counts, no Shorts, nothing plays by itself"));
    r.push(toggle("focus", "hideThumbs", "Hide thumbnails", "Titles only, no pictures to click on"));
    r.push(toggle("focus", "hideComments", "Hide comments", "No comments under videos"));
    r.push(toggle("focus", "hideWatched", "Hide watched videos", "Videos you've watched to the end are left out of Home, Subscriptions, search and related videos"));
    if !b("homeOff") {
        r.push(seg("focus", "homeStart", "Home opens on", vec![o(json!(0), "All"), o(json!(2), "New to you"), o(json!(1), "Discover")]));
    }
    r.push(toggle("focus", "homeOff", "Turn off the home feed", "Home becomes a search page"));
    r.push(toggle("focus", "dimWatched", "Fade watched videos", "In Subscriptions, videos you've watched are drawn faded"));
    let mut gd = toggle("focus", "groupDays", "Group feeds: last 30 days", "A subscription group shows the last 30 days instead of 7");
    gd.on = Some(n("groupDays") >= 30);
    r.push(gd);
    r.push(toggle("focus", "subsFeedOff", "Turn off the subscription feed", "Subscriptions shows your channels, not their new videos"));
    r.push(toggle("focus", "subsHideAll", "Only my groups in Subscriptions", "With subscription groups: no \"All\" tab, just the groups"));
    r.push(toggle("focus", "shortsSameChannel", "Shorts from the same channel", "A Short opened on a channel goes on with that channel's Shorts"));
    let mut hs = toggle("focus", "hideShorts", "Hide Shorts", "No Shorts tab, no Shorts in lists");
    hs.on = Some(b("hideShorts") || b("calm"));
    r.push(hs);
    r.push(def("focus", "blockWords", t("Hide videos with these words"),
        t("Separated by commas. A video whose title or channel has one of them is left out of Home, Subscriptions, search and related videos"),
        Kind::Text { field: "blockWords", list: true, secret: false, hint: "" }));
    r.push(toggle("focus", "aiSlop", "Hide AI-made channels", "Channels on AiSList, a community list of AI-generated channels, are left out of Home, search and related videos, and others it warns about are marked. Not your subscriptions. The list (CC BY-NC 4.0) is fetched from GitHub once a day"));
    r.push(toggle("focus", "hideRelated", "Hide related videos", "Nothing suggested next to or under a video"));
    r.push(group("focus", "immersive", t("Immersive mode")));
    r.push(note("focus", "note:immersive", t("Choose what shows under a video while you watch: everything, only the title, or just the player. With everything, switch off the parts you don't want one by one.")));
    r.push(choice("focus", "underVideo", "Under the video", vec![o(json!(0), "Everything"), o(json!(1), "Only the title"), o(json!(2), "Nothing, just the player")]));
    let all_under = n("underVideo") == 0;
    for (k, label) in UNDER_PARTS {
        let mut d = in_list("focus", "hideUnder", k, false, t(label), String::new());
        d.indent = true;
        d.enabled = all_under;
        r.push(d);
    }

    // ---------------------------------------------------------------- home
    r.push(item("home", "interests", "Your interests", "Add or remove the topics Home and recommendations start from"));
    r.push(toggle("home", "homeFocused", "Focused Home", "Only videos close to what you watch and subscribe to: no starter topics or exploring. Discover still has the rest"));
    r.push(toggle("home", "continueHome", "Continue watching on Home", "Home starts with the video you stopped in the middle, even after TubeHaus was closed"));
    for (k, label) in HOME_PARTS {
        r.push(in_list("home", "homeHidden", k, false, t(label), t("Shown on Home")));
    }

    // ---------------------------------------------------------------- integrations
    r.push(group("integrations", "sponsorblock", "SponsorBlock".into()));
    r.push(def("integrations", "sponsor", "SponsorBlock".into(), t("Skips sponsors and other parts people marked inside videos (sponsor.ajay.app). Only 4 characters of a hash are sent, not the video"), Kind::Toggle { field: "sponsor", invert: false }));
    let sb = b("sponsor");
    for (k, label) in SPONSOR_CATS {
        let mut d = def("integrations", &format!("sb:{k}"), t(label), String::new(), Kind::Sponsor { cat: k });
        d.indent = true;
        d.enabled = sb;
        r.push(d);
    }
    let mut hl = in_list("integrations", "sponsorIgnore", HIGHLIGHT, false, t("Jump to the highlight"), String::new());
    hl.indent = true;
    hl.enabled = sb;
    r.push(hl);
    r.push(group("integrations", "votes", t("Titles and votes")));
    r.push(def("integrations", "dearrow", "DeArrow".into(), t("Titles and thumbnails people chose instead of clickbait (dearrow.ajay.app). Only 4 characters of a hash are sent, not the video"), Kind::Toggle { field: "dearrow", invert: false }));
    let mut dt = toggle("integrations", "dearrowThumbs", "DeArrow thumbnails", "A frame people picked, straight from DeArrow's server");
    dt.enabled = b("dearrow");
    dt.indent = true;
    r.push(dt);
    r.push(toggle("integrations", "showDislikes", "Show dislikes", "An estimate from Return YouTube Dislike (returnyoutubedislikeapi.com), which is sent the video's ID"));

    // ---------------------------------------------------------------- wellbeing
    r.push(def("wellbeing", "stats", t("Watch time"),
        format!("{} · {}", t("Today: {t}").replace("{t}", &minutes_text(c.today_min)), t("By day, channel and month")), Kind::Item { action: "stats" }));
    r.push(choice("wellbeing", "breakMinutes", "Remind me to take a break", [0, 15, 30, 45, 60, 90, 120].iter()
        .map(|m| if *m == 0 { o(json!(0), "Off") } else { ol(json!(m), t("Every {t}").replace("{t}", &minutes_text(*m))) }).collect()));
    let bed = s["bedStart"].as_i64().unwrap_or(-1);
    r.push(choice("wellbeing", "bedStart", "Remind me when it's bedtime", [-1, 20, 21, 22, 23, 0, 1].iter()
        .map(|h| if *h < 0 { o(json!(-1), "Off") } else { ol(json!(h), t("From {t}").replace("{t}", &hh(*h))) }).collect()));
    if bed >= 0 {
        r.push(Def { indent: true, ..choice("wellbeing", "bedEnd", "Until", [4, 5, 6, 7, 8].iter().map(|h| ol(json!(h), hh(*h))).collect()) });
    }
    r.push(choice("wellbeing", "dailyMinutes", "Daily reminder", [0, 30, 60, 90, 120, 180, 240].iter()
        .map(|m| if *m == 0 { o(json!(0), "Off") } else { ol(json!(m), t("After {t} a day").replace("{t}", &minutes_text(*m))) }).collect()));
    r.push(note("wellbeing", "note:watch", t("Watch time is counted on this device only and is never sent anywhere. Pausing watch history pauses it too.")));

    // ---------------------------------------------------------------- data
    r.push(toggle("data", "historyOff", "Pause watch history", "Videos you watch aren't added to history and don't shape recommendations"));
    r.push(toggle("data", "learnOff", "Don't learn from what I watch", "History stays, but nothing goes into what TubeHaus learned about you"));
    r.push(item("data", "learned", "What TubeHaus learned about you", "See and change what your recommendations are based on"));
    r.push(item("data", "import", "Import", "Subscriptions, history and playlists from YouTube (Google Takeout), NewPipe, FreeTube, Invidious, TubeHaus, OPML or a list of video links"));
    r.push(item("data", "takeout", "Import from Google Takeout", "Pick which file it is, so it works in any language"));
    r.push(item("data", "manage-subs", "Manage subscriptions", "Remove channels, or all of them"));
    r.push(item("data", "export", "Export", "A backup you can import here, into TubeHaus on a server, or into other apps"));
    r.push(item("data", "clear-history", "Clear watch history", ""));
    let mut erase = item("data", "erase", "Erase everything", "Subscriptions, history, playlists, what TubeHaus learned and settings, on this device");
    erase.danger = true;
    r.push(erase);

    // ---------------------------------------------------------------- system
    let mut auto_start = def("system", "autostart", t("Start with Windows"), t("TubeHaus waits in the tray from when you sign in, so new video notifications can come"), Kind::Act { action: "autostart" });
    auto_start.on = Some(c.autostart);
    let act = |key: &'static str, title: &str, sub: &str| Def { on: Some(c.desk[key].as_bool().unwrap_or(false)), ..def("system", key, t(title), t(sub), Kind::Act { action: key }) };
    r.push(group("system", "computer", t("This computer")));
    if cfg!(windows) { r.push(auto_start); }
    r.push(act("tray", "Keep running when the window is closed", "An icon by the clock; Quit in its menu closes TubeHaus"));
    r.push(act("news", "New video notifications", "While TubeHaus runs, a notification when a channel you follow uploads"));
    r.push(toggle("system", "onTop", "Always on top", "The TubeHaus window stays over the other windows"));
    r.push(toggle_not("system", "bellOff", "Notification bell", "New videos from your subscriptions, on the bell beside the search box"));
    r.push(toggle("system", "discordRpc", "Discord Rich Presence", "Shows what you watch or listen to in your Discord profile"));
    r.push(def("system", "folder", t("Folder for saved files"), c.desk["folder"].as_str().unwrap_or("").to_owned(), Kind::Item { action: "folder" }));
    r.push(group("system", "my-server-head", t("My server")));
    r.push(def("system", "my-server", t("My server"), if c.away.is_empty() { t("Use this app with a TubeHaus server of your own") } else if c.user.is_empty() { c.away.clone() } else { format!("{} · {}", c.away, c.user) }, Kind::Item { action: "my-server" }));
    if !c.away.is_empty() {
        r.push(toggle("system", "castReceive", "Receive on this device", "Other devices on your server can send a video to this window"));
        r.push(toggle_not("system", "hideCastButton", "Send to TV button", "Under the video, to play it on another screen of your server"));
    }
    r.push(group("system", "network", t("Network")));
    r.push(def("system", "proxy", t("Proxy"), match c.desk["proxy"].as_str() { Some(p) if !p.is_empty() => p.to_owned(), _ => t("Off") }, Kind::Item { action: "proxy" }));
    r.push(act("v4", "Use IPv4 only", "For a network where IPv6 doesn't work well"));

    // ---------------------------------------------------------------- about
    r.push(group("about", "keys", t("Keyboard shortcuts")));
    let mut keys = def("about", "keys", t("Keyboard shortcuts"), String::new(), Kind::Keys);
    keys.keys = [
        ("Space / K", "Play / pause"), ("J / L", "Back / forward 10 s"), ("← / →", "Back / forward 5 s"),
        ("↑ / ↓", "Volume"), ("M", "Mute"), ("F", "Full screen"), ("C", "Captions"),
        (", / .", "Slower / faster"), ("N / P", "Next / previous video"), ("0–9", "Jump to 0–90%"),
        ("F5", "Refresh the page"), ("F11", "Full screen window"), ("Esc", "Back"), ("Alt+← / Alt+→", "Back / forward"),
    ].iter().map(|(k, d)| (k.to_string(), t(d))).collect();
    r.push(keys);
    r.push(Def { cat: "about", ..act("update", "Check for new versions", "On GitHub, while the app is open. Nothing about you is sent.") });
    r.push(item("about", "check-now", "Check now", "See if a newer version is out"));
    r.push(item("about", "copy-log", "Copy error log", "The errors TubeHaus got past lately, to paste into a bug report. It stays on this device"));
    r.push(item("about", "whats-new", "What's new", "What changed in the last versions"));
    r.push(def("about", "version", format!("TubeHaus {}", c.version),
        t("Everything happens on this device: it talks to YouTube directly, with no TubeHaus server, no account and no tracking. Your library and recommendations never leave it."),
        Kind::Item { action: "version" }));
    r.push(item("about", "kofi", "Support on Ko-fi", "Supporters get new versions to try first and a monthly note on what's coming"));
    r.push(def("about", "discord", "Discord".into(), t("Help, bug reports, ideas and news"), Kind::Item { action: "discord" }));
    r.push(note("about", "note:disclaimer", t("TubeHaus is independent, free, open-source software, not affiliated with YouTube or Google. It doesn't host any videos and comes with no warranty.")));

    r
}

/// the value shown for a row and whether a switch is on
pub fn value(d: &Def, s: &Value) -> (bool, String) {
    if let Some(on) = d.on { return (on, String::new()); }
    match &d.kind {
        Kind::Toggle { field, invert } => (s[*field].as_bool().unwrap_or(false) != *invert, String::new()),
        Kind::Eq { field, val } => (s[*field].as_i64() == Some(*val), String::new()),
        Kind::InList { field, item, present } => {
            let inside = s[*field].as_array().map(|a| a.iter().any(|x| x.as_str() == Some(item))).unwrap_or(false);
            (inside == *present, String::new())
        }
        Kind::Choice { field, opts } => {
            let v = &s[*field];
            let label = opts.iter().find(|(k, _)| same(k, v)).map(|(_, l)| l.clone())
                .unwrap_or_else(|| match v { Value::String(x) => x.clone(), Value::Null => String::new(), x => x.to_string() });
            (false, label)
        }
        Kind::Sponsor { cat } => {
            let now = sponsor_now(s, cat);
            (false, sponsor_opts().into_iter().find(|(k, _)| *k == now).map(|(_, l)| l).unwrap_or_default())
        }
        Kind::Text { field, list, .. } => {
            let v = if *list {
                s[*field].as_array().map(|a| a.iter().filter_map(|x| x.as_str()).collect::<Vec<_>>().join(", ")).unwrap_or_default()
            } else { s[*field].as_str().unwrap_or("").to_string() };
            (false, v)
        }
        _ => (false, String::new()),
    }
}

/// the choices of a row: its label and whether it is the one now
pub fn options(d: &Def, s: &Value) -> Vec<(String, bool)> {
    match &d.kind {
        Kind::Choice { field, opts } => {
            let cur = &s[*field];
            // Corners: the nearest step is the one lit
            if *field == "corners" {
                let c = cur.as_f64().unwrap_or(100.0);
                let near = opts.iter().map(|(v, _)| v.as_f64().unwrap_or(0.0)).min_by(|a, b| (a - c).abs().total_cmp(&(b - c).abs())).unwrap_or(100.0);
                return opts.iter().map(|(v, l)| (l.clone(), v.as_f64() == Some(near))).collect();
            }
            // Design: anything but the three of before is the app's own
            if *field == "deskLook" {
                let l = match cur.as_i64().unwrap_or(5) { l @ (0 | 3 | 4) => l, _ => 5 };
                return opts.iter().map(|(v, lb)| (lb.clone(), v.as_i64() == Some(l))).collect();
            }
            opts.iter().map(|(v, l)| (l.clone(), same(v, cur))).collect()
        }
        Kind::Sponsor { cat } => {
            let now = sponsor_now(s, cat);
            sponsor_opts().into_iter().map(|(k, l)| (l, k == now)).collect()
        }
        _ => vec![],
    }
}

fn sponsor_opts() -> Vec<(&'static str, String)> {
    vec![("auto", t("Skip by itself")), ("ask", t("Skip button")), ("off", t("Not shown"))]
}

fn list_has(s: &Value, field: &str, item: &str) -> bool {
    s[field].as_array().map(|a| a.iter().any(|x| x.as_str() == Some(item))).unwrap_or(false)
}

fn sponsor_now(s: &Value, cat: &str) -> &'static str {
    if list_has(s, "sponsorIgnore", cat) { "off" } else if list_has(s, "sponsorCats", cat) { "auto" } else { "ask" }
}

/// [list] with [item] in it or not, as a JSON array (no doubles)
fn with_item(s: &Value, field: &str, item: &str, on: bool) -> Value {
    let mut v: Vec<Value> = s[field].as_array().cloned().unwrap_or_default().into_iter().filter(|x| x.as_str() != Some(item)).collect();
    if on { v.push(json!(item)); }
    Value::Array(v)
}

/// a JSON number 1 and 1.0 are the same setting
pub fn same(a: &Value, b: &Value) -> bool {
    match (a.as_f64(), b.as_f64()) {
        (Some(x), Some(y)) => (x - y).abs() < 1e-6,
        _ => a == b,
    }
}

/// the patch a switch makes, as the Kotlin rows do it (some switches change another field with them)
pub fn toggled(d: &Def, on: bool, s: &Value) -> Option<Value> {
    let mut m = serde_json::Map::new();
    match &d.kind {
        Kind::Toggle { field, invert } => {
            match *field {
                "groupDays" => { m.insert("groupDays".into(), json!(if on { 30 } else { 7 })); }
                "autoplay" => {
                    m.insert("autoplay".into(), json!(on));
                    if on { m.insert("calm".into(), json!(false)); }
                }
                f => {
                    m.insert(f.to_string(), json!(on != *invert));
                    // Fade watched videos and Hide watched videos: one or the other
                    if f == "dimWatched" && on { m.insert("hideWatched".into(), json!(false)); }
                    if f == "hideWatched" && on { m.insert("dimWatched".into(), json!(false)); }
                    if f == "continueHome" { m.insert("resumeHidden".into(), json!("")); }
                }
            }
        }
        Kind::Eq { field, val } => { m.insert(field.to_string(), json!(if on { *val } else { 0 })); }
        Kind::InList { field, item, present } => { m.insert(field.to_string(), with_item(s, field, item, on == *present)); }
        _ => return None,
    }
    Some(Value::Object(m))
}

/// the patch a choice makes ([i] the option's place)
pub fn chose(d: &Def, i: usize, s: &Value) -> Option<Value> {
    let mut m = serde_json::Map::new();
    match &d.kind {
        Kind::Choice { field, opts } => { m.insert(field.to_string(), opts.get(i)?.0.clone()); }
        Kind::Sponsor { cat } => {
            if !s["sponsor"].as_bool().unwrap_or(false) { return None; }
            let (k, _) = sponsor_opts().into_iter().nth(i)?;
            m.insert("sponsorCats".into(), with_item(s, "sponsorCats", cat, k == "auto"));
            m.insert("sponsorIgnore".into(), with_item(s, "sponsorIgnore", cat, k == "off"));
        }
        _ => return None,
    }
    Some(Value::Object(m))
}

/// the patch a text box makes
pub fn edited(d: &Def, text: &str) -> Option<Value> {
    let Kind::Text { field, list, .. } = &d.kind else { return None };
    let mut m = serde_json::Map::new();
    if *list {
        let mut words: Vec<String> = Vec::new();
        for w in text.chars().take(2000).collect::<String>().split(',') {
            let w = w.trim();
            if !w.is_empty() && !words.iter().any(|x| x == w) { words.push(w.to_string()); }
        }
        m.insert(field.to_string(), json!(words));
    } else {
        let max = if *field == "aiModel" { 200 } else { 500 };
        m.insert(field.to_string(), json!(text.chars().take(max).collect::<String>().trim()));
    }
    Some(Value::Object(m))
}

/// the row's kind as settings.slint draws it
pub fn kind_name(d: &Def) -> &'static str {
    match &d.kind {
        Kind::Toggle { .. } | Kind::Eq { .. } | Kind::InList { .. } | Kind::Act { .. } => "toggle",
        Kind::Choice { .. } if d.seg => "seg",
        Kind::Choice { .. } | Kind::Sponsor { .. } => "choice",
        Kind::Item { .. } => "item",
        Kind::Note => "note",
        Kind::Group => "heading",
        Kind::Text { secret: true, .. } => "secret",
        Kind::Text { .. } => "text",
        Kind::Keys => "keys",
    }
}

pub fn hint(d: &Def) -> &'static str {
    if let Kind::Text { hint, .. } = &d.kind { hint } else { "" }
}

/// Start with Windows: the Run key, as the Kotlin app (desktop Autostart.kt) writes it
pub fn autostart_on() -> bool {
    #[cfg(windows)]
    {
        crate::quiet(std::process::Command::new("reg").args(["query", r"HKCU\Software\Microsoft\Windows\CurrentVersion\Run", "/v", "TubeHaus Next"]))
            .stdout(std::process::Stdio::null()).stderr(std::process::Stdio::null())
            .status().map(|s| s.success()).unwrap_or(false)
    }
    #[cfg(not(windows))]
    { false }
}

pub fn set_autostart(on: bool) -> bool {
    #[cfg(windows)]
    {
        let Ok(exe) = std::env::current_exe() else { return false };
        let key = r"HKCU\Software\Microsoft\Windows\CurrentVersion\Run";
        let mut c = std::process::Command::new("reg");
        if on { c.args(["add", key, "/v", "TubeHaus Next", "/t", "REG_SZ", "/d", &format!("\"{}\" --tray", exe.display()), "/f"]); }
        else { c.args(["delete", key, "/v", "TubeHaus Next", "/f"]); }
        crate::quiet(&mut c).stdout(std::process::Stdio::null()).stderr(std::process::Stdio::null())
            .status().map(|s| s.success()).unwrap_or(false)
    }
    #[cfg(not(windows))]
    { let _ = on; false }
}

/// this computer's locale, "ko-KR"; "" when it doesn't say
fn locale() -> String {
    #[cfg(windows)]
    {
        #[link(name = "kernel32")]
        extern "system" { fn GetUserDefaultLocaleName(name: *mut u16, len: i32) -> i32; }
        let mut buf = [0u16; 85];
        let n = unsafe { GetUserDefaultLocaleName(buf.as_mut_ptr(), buf.len() as i32) };
        if n > 1 { String::from_utf16_lossy(&buf[..(n - 1) as usize]) } else { String::new() }
    }
    #[cfg(target_os = "macos")]
    {
        // (a program started from the Finder has no LANG)
        std::process::Command::new("defaults").args(["read", "-g", "AppleLocale"]).output().ok()
            .map(|o| String::from_utf8_lossy(&o.stdout).trim().split('@').next().unwrap_or("").replace('_', "-")).unwrap_or_default()
    }
    #[cfg(all(unix, not(target_os = "macos")))]
    {
        ["LC_ALL", "LC_MESSAGES", "LANG"].iter().filter_map(|k| std::env::var(k).ok()).find(|v| !v.is_empty() && v != "C" && v != "POSIX")
            .and_then(|l| l.split('.').next().map(|x| x.replace('_', "-"))).unwrap_or_default()
    }
}

/// the region of this computer's locale (ko-KR → KR)
pub fn device_region() -> String {
    locale().split('-').skip(1).find(|r| r.len() == 2 && r.chars().all(|c| c.is_ascii_alphabetic())).map(|r| r.to_uppercase()).unwrap_or_default()
}

/// the language this computer is in
pub fn device_language() -> String { locale() }

/// the hour now on this computer's clock, 0-23 (bedtime)
pub fn hour() -> i32 {
    #[cfg(windows)]
    {
        #[repr(C)]
        struct St { y: u16, mo: u16, dw: u16, d: u16, h: u16, mi: u16, s: u16, ms: u16 }
        extern "system" { fn GetLocalTime(t: *mut St); }
        let mut t = St { y: 0, mo: 0, dw: 0, d: 0, h: 0, mi: 0, s: 0, ms: 0 };
        unsafe { GetLocalTime(&mut t) };
        t.h as i32
    }
    #[cfg(not(windows))]
    { ((crate::now_secs() / 3600) % 24) as i32 }
}

/// today, as the engine's watch time keys it (2026-12-18), on this computer's clock
pub fn today() -> String {
    #[cfg(windows)]
    {
        #[repr(C)]
        struct St { y: u16, mo: u16, dw: u16, d: u16, h: u16, mi: u16, s: u16, ms: u16 }
        extern "system" { fn GetLocalTime(t: *mut St); }
        let mut t = St { y: 0, mo: 0, dw: 0, d: 0, h: 0, mi: 0, s: 0, ms: 0 };
        unsafe { GetLocalTime(&mut t) };
        format!("{:04}-{:02}-{:02}", t.y, t.mo, t.d)
    }
    #[cfg(not(windows))]
    {
        // days since 1970 → a date (UTC)
        let days = (crate::now_secs() / 86400) as i64;
        let z = days + 719468; let era = z.div_euclid(146097); let doe = z - era * 146097;
        let yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365; let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
        let mp = (5 * doy + 2) / 153; let d = doy - (153 * mp + 2) / 5 + 1; let m = if mp < 10 { mp + 3 } else { mp - 9 };
        let y = yoe + era * 400 + if m <= 2 { 1 } else { 0 };
        format!("{y:04}-{m:02}-{d:02}")
    }
}
