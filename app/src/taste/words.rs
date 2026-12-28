//! A title's own words, and the words that describe a video. Cut exactly as the apps and the server cut them: what one
//! learned the other can use.
use std::collections::HashSet;
use std::sync::LazyLock;

use regex::Regex;

/// Words every Short has.
const EVERYWHERE: [&str; 6] = ["shorts", "short", "youtubeshorts", "viral", "fyp", "trending"];
/// Everyday words that say nothing about a video.
const EVERYDAY: &[&str] = &[
    "shorts", "short", "youtubeshorts", "viral", "fyp", "trending", "video", "youtube", "new", "official",
    "the", "and", "for", "with", "you", "your", "this", "that", "from", "are", "was", "how", "what", "why", "who", "when",
    "best", "top", "full", "part", "episode", "ep", "vs", "feat", "ft", "live", "music", "mv", "lyrics", "lyric", "audio",
    "hd", "4k", "1080p", "2024", "2025", "2026", "2027", "day", "time", "first", "last", "most", "ever", "all", "can", "will",
    "about", "just", "out", "not", "but", "one", "two", "my", "me", "we", "our", "his", "her", "they", "it", "is", "in", "on",
    "of", "to", "a", "an", "at", "by", "or", "be", "do", "so", "no", "up", "if", "as",
    "공식", "영상", "라이브", "풀버전", "하이라이트", "모음", "최신", "오늘", "이번", "그리고", "진짜", "너무", "정말", "가장",
    "하는", "있는", "없는", "되는", "하기", "보기", "합니다", "입니다", "ㅋㅋ", "ㅋㅋㅋ", "eng", "sub", "kor",
];
const PARTICLES: [&str; 18] = ["에서", "으로", "까지", "부터", "에게", "한테", "의", "를", "을", "이", "가", "은", "는", "에", "와", "과", "도", "로"];

fn letters(s: &str) -> usize { s.chars().count() }

/// A Korean word without its particle: "아이유의" and "아이유를" are "아이유".
fn bare(w: &str) -> &str {
    if !w.contains(|c| ('가'..='힣').contains(&c)) { return w; }
    PARTICLES.iter().find(|p| letters(w) > letters(p) + 1 && w.ends_with(*p)).map_or(w, |p| &w[..w.len() - p.len()])
}

/// The words of a title. Its #hashtags aren't among them: those are `tokens` already.
pub fn words(title: &str) -> Vec<String> {
    static TAG: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"#[^ \t\n\x0b\x0c\r#]+").expect("a pattern"));
    // (nothing past U+FFFF: to the apps such a letter is two halves, and neither is one)
    static RUN: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"[\p{L}\p{Nd}&&[\x{0}-\x{FFFF}]]+").expect("a pattern"));
    static NUMBER: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"^\p{Nd}+$").expect("a pattern"));
    let low = title.to_lowercase();
    let text = TAG.replace_all(&low, " ");
    let mut seen = HashSet::new();
    RUN.find_iter(&text).map(|m| bare(m.as_str())).filter(|w| letters(w) >= 2 && !EVERYDAY.contains(w) && !NUMBER.is_match(w))
        .filter(|w| seen.insert((*w).to_owned())).take(12).map(str::to_owned).collect()
}

/// What describes a video: its tags, the #hashtags in its title, its genre.
pub fn tokens<'a>(title: &str, tags: impl IntoIterator<Item = &'a str>, genre: &str) -> Vec<String> {
    static TAG: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"#([^\s#]{2,40})").expect("a pattern"));
    let mut seen = HashSet::new();
    let hash = TAG.captures_iter(title).map(|c| c[1].to_owned()).collect::<Vec<_>>();
    tags.into_iter().take(15).map(str::to_owned).chain(hash)
        .map(|t| t.trim().to_lowercase().trim_start_matches('#').to_owned()).filter(|t| (2..=40).contains(&letters(t)) && !EVERYWHERE.contains(&t.as_str()))
        .chain((!genre.is_empty()).then(|| format!("genre:{}", genre.to_lowercase()))).filter(|t| seen.insert(t.clone())).take(20).collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_titles_words() {
        assert_eq!(words("아이유의 새로운 노래 LIVE 2026 #shorts #아이유"), ["아이유", "새로운", "노래"]);
        assert_eq!(words("Minecraft: how to build a Castle, castle 100"), ["minecraft", "build", "castle"]);
        assert_eq!(words("가의 나를"), ["가의", "나를"]);              // too short without the particle
        assert!(words("").is_empty() && words("𝓑𝓮𝓼𝓽 1 2 3").is_empty());
    }

    #[test]
    fn what_describes_a_video() {
        assert_eq!(tokens("Look #Cats #shorts #c", ["#Kitten", "cats", "x"], "Pets"), ["kitten", "cats", "genre:pets"]);
    }
}
