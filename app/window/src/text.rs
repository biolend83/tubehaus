//! The app's own words (ui/Strings.kt, ui/Format.kt): tr, compact numbers and "3 days ago", in the app's language.
//! English is the key; strings/<lang>.json map it (made from Strings.kt). A missing translation shows English.

use std::collections::HashMap;
use std::sync::{Mutex, OnceLock};

macro_rules! langs { ($($l:literal),*) => { fn table_text(lang: &str) -> Option<&'static str> {
    match lang { $($l => Some(include_str!(concat!("../strings/", $l, ".json"))),)* _ => None }
} } }
langs!("ko", "es", "ja", "de", "zh", "zh-TW", "pt", "fr", "ru", "hi", "id", "tr", "bn", "uk", "vi", "pl", "ar", "it");

static TABLES: OnceLock<Mutex<HashMap<String, &'static HashMap<String, String>>>> = OnceLock::new();

fn table(lang: &str) -> Option<&'static HashMap<String, String>> {
    let m = TABLES.get_or_init(|| Mutex::new(HashMap::new()));
    let mut g = m.lock().unwrap();
    if let Some(t) = g.get(lang) { return Some(t); }
    let t: &'static HashMap<String, String> = Box::leak(Box::new(serde_json::from_str(table_text(lang)?).ok()?));
    g.insert(lang.to_string(), t);
    Some(t)
}

pub fn lang() -> String { crate::keep::language() }

pub fn tr(s: &str) -> String {
    table(&lang()).and_then(|t| t.get(s)).cloned().unwrap_or_else(|| s.to_string())
}

/// ui/Format.kt ago: "3 days ago" in the app's language
pub fn ago(epoch: i64) -> String {
    if epoch <= 0 { return String::new(); }
    let d = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|x| x.as_secs() as i64).unwrap_or(0) - epoch;
    let (n, unit) = if d < 3600 { ((d / 60).max(1), "minute") } else if d < 86400 { (d / 3600, "hour") } else if d < 7 * 86400 { (d / 86400, "day") }
        else if d < 30 * 86400 { (d / (7 * 86400), "week") } else if d < 365 * 86400 { (d / (30 * 86400), "month") } else { (d / (365 * 86400), "year") };
    if n == 1 { tr(&format!("1 {unit} ago")) } else { tr(&format!("{{n}} {unit}s ago")).replace("{n}", &n.to_string()) }
}

fn one_decimal(x: f64) -> String {
    let t = (x.abs() * 10.0).round() as i64;
    format!("{}{}.{}", if x < 0.0 && t != 0 { "-" } else { "" }, t / 10, t % 10)
}

fn en(n: i64) -> String {
    let f = |x: f64, u: &str| (one_decimal(x) + u).replace(&format!(".0{u}"), u);
    if n >= 1_000_000_000 { f(n as f64 / 1e9, "B") } else if n >= 1_000_000 { f(n as f64 / 1e6, "M") } else if n >= 1_000 { f(n as f64 / 1e3, "K") } else { n.to_string() }
}
fn ko(n: i64) -> String {
    let f = |x: f64, u: &str| (one_decimal(x) + u).replace(&format!(".0{u}"), u);
    if n >= 1_000_000_000 { format!("{}억", n / 100_000_000) } else if n >= 100_000_000 { f(n as f64 / 1e8, "억") }
    else if n >= 100_000 { format!("{}만", n / 10_000) } else if n >= 10_000 { f(n as f64 / 1e4, "만") }
    else if n >= 1_000 { f(n as f64 / 1e3, "천") } else { n.to_string() }
}
fn ja(n: i64) -> String {
    let f = |x: f64, u: &str| (one_decimal(x) + u).replace(&format!(".0{u}"), u);
    if n >= 1_000_000_000 { format!("{}億", n / 100_000_000) } else if n >= 100_000_000 { f(n as f64 / 1e8, "億") }
    else if n >= 100_000 { format!("{}万", n / 10_000) } else if n >= 10_000 { f(n as f64 / 1e4, "万") } else { n.to_string() }
}
fn with(n: i64, b: &str, m: &str, k: &str) -> String {
    let f = |x: f64, u: &str| { let s = one_decimal(x); s.strip_suffix(".0").unwrap_or(&s).replace('.', ",") + u };
    if n >= 1_000_000_000 { f(n as f64 / 1e9, b) } else if n >= 1_000_000 { f(n as f64 / 1e6, m) } else if n >= 1_000 { f(n as f64 / 1e3, k) } else { n.to_string() }
}
fn indic(n: i64, crore: &str, lakh: &str, k: &str) -> String {
    let f = |x: f64, u: &str| { let s = one_decimal(x); s.strip_suffix(".0").unwrap_or(&s).to_string() + u };
    if n >= 10_000_000 { f(n as f64 / 1e7, crore) } else if n >= 100_000 { f(n as f64 / 1e5, lakh) } else if n >= 1_000 { f(n as f64 / 1e3, k) } else { n.to_string() }
}

/// ui/Format.kt compact: "3.2M", "3.4만"
pub fn compact(n: i64) -> String {
    match lang().as_str() {
        "ko" => ko(n),
        "ja" => ja(n),
        "es" => with(n, " mil M", " M", " mil"),
        "de" => with(n, " Mrd.", " Mio.", " Tsd."),
        "zh" => ja(n).replace('億', "亿"),
        "zh-TW" => ja(n).replace('万', "萬"),
        "pt" => with(n, " bi", " mi", " mil"),
        "fr" => with(n, " Md", " M", " k"),
        "ru" => with(n, " млрд", " млн", " тыс."),
        "uk" => with(n, " млрд", " млн", " тис."),
        "pl" => with(n, " mld", " mln", " tys."),
        "id" => with(n, " M", " jt", " rb"),
        "tr" => with(n, " Mr", " Mn", " B"),
        "hi" => indic(n, " क॰", " लाख", " हज़ार"),
        "bn" => indic(n, " কোটি", " লাখ", " হাজার"),
        _ => en(n),
    }
}

/// One of the languages there are words for: "ko" of "ko-KR", "zh-TW" of what is written in the traditional way. Else "en".
pub fn known(l: &str) -> String {
    let l = l.replace('_', "-").to_lowercase();
    if ["zh-tw", "zh-hk", "zh-mo", "zh-hant"].iter().any(|t| l.starts_with(t)) { return "zh-TW".into(); }
    let two = l.split('-').next().unwrap_or("");
    if table_text(two).is_some() { two.to_owned() } else { "en".into() }
}

/// "1,234 subscribers" and its like, from a text or a number.
pub fn many(n: i64, words: &str) -> String { if n > 0 { tr(words).replace("{n}", &compact(n)) } else { String::new() } }
