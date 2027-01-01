//! What a video's title and channel say about the song. YouTube's titles carry extras ("[MV] IU(아이유) _ Blueming(블루밍)",
//! "Palette (feat. G-DRAGON)") and so do channels ("이지금 [IU Official]", "IU - Topic"); lyrics and albums are under the
//! plain title and artist. The same rules as the apps' and the server's.
use std::sync::LazyLock;

use regex::Regex;

fn pattern(p: &str) -> Regex { Regex::new(p).expect("a pattern") }

macro_rules! patterns { ($($name:ident = $p:expr;)*) => { $(static $name: LazyLock<Regex> = LazyLock::new(|| pattern($p));)* } }

patterns! {
    QUOTES = "[\"'“”‘’|]";
    SQUARE = r"[\[【].*?[\]】]";
    QUOTED = r#"^(?:(.*?)\s)?['‘"“](.+?)['’"”](?:(\s.*)|)$"#;
    DASHED = r"^(.+?)\s+[-_–]\s+(.+)$";
    EXTRAS = r"(?i)\b(official|music video|m/?v|lyrics?( video)?|audio|visualizer|performance video|live clip)\b";
    ROUND = r"\(.*?\)+|（.*?）";
    INNER = r"\(([^()]+)\)";
    GUEST = r"(?i)^(feat|ft|prod|with|from|ost)\b";
    CHANNEL = r"(?i)vevo|official|\bchannel\b";
    BRACKETS = r"[\[(（].*?[\])）]";
    BRACKET = r"[\[(（]([^\])）]+)[\])）]";
    ANY_BRACKETS = r"\(.*?\)|\[.*?\]|（.*?）";
    NOT_WORD = r"\W";
    KEEPS = concat!(r"(?i)live|cover|remix|acoustic|\bver\b|ver\.|version|perform|stage|practice|dance|sped|slowed|\binst|karaoke|",
        r"piano|concert|fancam|teaser|relay|mashup|nightcore|medley|full album|playlist|커버|라이브|무대|직캠|교차|리믹스|연습");
}

/// A version of its own: a live stage, a cover, a remix.
pub fn keeps(title: &str) -> bool { KEEPS.is_match(title) }

/// What a title gives away of pictures: a music video, a stage, words on the screen.
pub fn in_sight(title: &str) -> bool { EXTRAS.is_match(title) || KEEPS.is_match(title) }

/// Whether `s` is written in the letters of this language (those that have their own).
fn native(s: &str, hl: &str) -> bool {
    match hl.split('-').next().unwrap_or("") {
        "ko" => s.chars().any(|c| ('\u{AC00}'..='\u{D7A3}').contains(&c)),
        "ja" => s.chars().any(|c| ('\u{3040}'..='\u{30FF}').contains(&c) || ('\u{4E00}'..='\u{9FFF}').contains(&c)),
        "zh" => s.chars().any(|c| ('\u{4E00}'..='\u{9FFF}').contains(&c)),
        _ => false,
    }
}

/// "Good Day (좋은 날)": both names of a song. What is in brackets may also be who else is on it: then it has one name.
pub fn halves(title: &str) -> Option<(&str, &str)> {
    let (a, b) = title.trim().strip_suffix(')')?.split_once('(')?;
    let (a, b) = (a.trim(), b.trim());
    (!a.is_empty() && !b.is_empty() && !GUEST.is_match(b)).then_some((a, b))
}

/// YouTube writes a recording's title twice, "Every End of the Day (하루 끝)": one of them, where they are the same or the
/// second one is in the person's own language.
pub fn once(title: &str, hl: &str) -> String {
    let t = title.trim();
    let Some((a, b)) = halves(t) else { return t.to_owned() };
    if flat(a) == flat(b) { return a.to_owned(); }
    if native(b, hl) && !native(a, hl) { b.to_owned() } else { t.to_owned() }
}

/// Who a channel stands for: "IU - Topic", "이지금 [IU Official]".
pub fn performer(channel: &str) -> String {
    let c = channel.strip_suffix(" - Topic").unwrap_or(channel).trim();
    // (a band may be called Official something)
    if CHANNEL.is_match(c) && !c.to_lowercase().starts_with("official") { parts("", c).1.into_iter().next().unwrap_or_else(|| c.to_owned()) } else { c.to_owned() }
}

/// Letters and digits only, small.
pub fn flat(s: &str) -> String { NOT_WORD.replace_all(&s.to_lowercase(), "").into_owned() }

/// The same without what is in brackets.
pub fn plain(s: &str) -> String { flat(&ANY_BRACKETS.replace_all(s, " ")) }

pub fn clean(s: &str) -> String { QUOTES.replace_all(s, " ").split_whitespace().collect::<Vec<_>>().join(" ") }

fn add(to: &mut Vec<String>, s: String) { if !s.is_empty() && !to.contains(&s) { to.push(s); } }

/// The titles and the artists a video's title and channel stand for, the likeliest first.
pub fn parts(title: &str, channel: &str) -> (Vec<String>, Vec<String>) {
    let mut t = SQUARE.replace_all(title, " ").trim().to_owned();
    let mut artist = None;
    if let Some(m) = QUOTED.captures(&t) {
        let of = |i: usize| m.get(i).map_or("", |x| x.as_str().trim());
        if !of(1).is_empty() { artist = Some(of(1).to_owned()); }
        t = format!("{} {}", of(2), of(3));
    }
    if artist.is_none() && let Some(m) = DASHED.captures(t.trim()) {
        artist = Some(m[1].trim().to_owned());
        t = m[2].to_owned();
    }
    let t = EXTRAS.replace_all(&t, " ");
    let (mut titles, mut artists) = (Vec::new(), Vec::new());
    add(&mut titles, clean(&ROUND.replace_all(&t, " ")));
    if let Some(x) = INNER.captures_iter(&t).map(|m| clean(&m[1])).find(|x| !x.is_empty() && !GUEST.is_match(x)) { add(&mut titles, x); }
    if let Some(a) = artist { add(&mut artists, clean(&ROUND.replace_all(&a, " "))); }
    let channel = CHANNEL.replace_all(channel.strip_suffix(" - Topic").unwrap_or(channel), " ");
    if let Some(m) = BRACKET.captures(&channel) { add(&mut artists, clean(&m[1])); }
    add(&mut artists, clean(&BRACKETS.replace_all(&channel, " ")));
    (titles, artists)
}

/// What to look lyrics up by, the likeliest first.
pub fn searches(title: &str, channel: &str) -> Vec<String> {
    let (titles, artists) = parts(title, channel);
    let mut out = Vec::new();
    for a in artists.iter().take(2) { for t in &titles { add(&mut out, format!("{t} {a}")); } }
    if let Some(t) = titles.first() { add(&mut out, t.clone()); }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_title_and_a_channel() {
        let p = |t: &str, c: &str| { let (t, a) = parts(t, c); (t.join("|"), a.join("|")) };
        assert_eq!(p("[MV] IU(아이유) _ Blueming(블루밍)", "1theK (원더케이)"), ("Blueming|블루밍".into(), "IU|원더케이|1theK".into()));
        assert_eq!(p("IU 'Palette (feat. G-DRAGON)' MV", "이지금 [IU Official]"), ("Palette".into(), "IU|이지금".into()));
        assert_eq!(p("Palette", "IU - Topic"), ("Palette".into(), "IU".into()));
    }

    #[test]
    fn a_recordings_title_and_artist() {
        assert_eq!(once("Celebrity (Celebrity)", "en"), "Celebrity");
        assert_eq!(once("Every End of the Day (하루 끝)", "ko"), "하루 끝");
        assert_eq!(once("Every End of the Day (하루 끝)", "en"), "Every End of the Day (하루 끝)");
        assert_eq!(once("Nitpicking (잔소리 (with 2AM 슬옹))", "ko"), "잔소리 (with 2AM 슬옹)");
        assert_eq!(once("Palette (feat. 지드래곤)", "ko"), "Palette (feat. 지드래곤)");
        assert_eq!((performer("이지금 [IU Official]"), performer("Maroon 5 - Topic"), performer("아이유(IU)")), ("IU".into(), "Maroon 5".into(), "아이유(IU)".into()));
        assert!(in_sight("[MV] IU(아이유) _ Palette") && in_sight("IU 직캠") && !in_sight("Blueming"));
    }

    #[test]
    fn what_to_look_for() {
        assert_eq!(searches("Palette", "IU - Topic"), ["Palette IU", "Palette"]);
        assert!(keeps("좋은 날 (Live)") && keeps("커버") && !keeps("Palette"));
        assert_eq!((plain("좋은 날 (Good Day)"), flat("A-b (c)")), ("좋은날".into(), "abc".into()));
    }
}
