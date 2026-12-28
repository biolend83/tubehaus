//! A video's captions: which there are, and their files as plain WebVTT.
use std::sync::LazyLock;

use regex::Regex;
use serde_json::{Value, json};

use super::tree::{list, str, txt};

#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Caption {
    /// "English (auto-generated)": it is asked for by this
    pub label: String,
    pub lang: String,
    /// "asr": made by YouTube
    pub kind: String,
    /// at YouTube
    pub at: String,
}

pub fn read(tracks: &Value) -> Vec<Caption> {
    static MARK: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"\s*[(（][^()（）]*[)）]\s*$").expect("a pattern"));
    list(tracks).iter().filter(|t| !str(&t["baseUrl"]).is_empty()).map(|t| {
        let (lang, kind) = (str(&t["languageCode"]).to_owned(), str(&t["kind"]).to_owned());
        let mut label = txt(&t["name"]);
        if label.is_empty() { label.clone_from(&lang); }
        // YouTube's own mark is in the viewer's language ("영어 (자동 생성됨)"); the pages look for this one
        if kind == "asr" && !label.contains("auto-generated") { label = MARK.replace(&label, "").into_owned() + " (auto-generated)"; }
        Caption { label, lang, kind, at: str(&t["baseUrl"]).to_owned() }
    }).collect()
}

impl Caption {
    pub fn home(&self, id: &str) -> String {
        format!("/companion/api/v1/captions/{id}?label={}", url::form_urlencoded::byte_serialize(self.label.as_bytes()).collect::<String>())
    }

    /// As a video's answer lists it.
    pub fn said(&self, id: &str) -> Value { json!({ "label": self.label, "language_code": self.lang, "url": self.home(id) }) }

    /// Its address as a WebVTT file.
    pub fn file(&self) -> Option<String> {
        let mut u = url::Url::parse(&self.at).ok().filter(|u| u.scheme() == "https")?;
        let rest: Vec<(String, String)> = u.query_pairs().filter(|(k, _)| k != "fmt").map(|(k, v)| (k.into_owned(), v.into_owned())).collect();
        u.query_pairs_mut().clear().extend_pairs(rest).append_pair("fmt", "vtt");
        Some(u.into())
    }

    /// Its address says it wants a token (exp=xpe or xpv).
    pub fn locked(&self) -> bool {
        self.at.split(['?', '&']).filter_map(|p| p.strip_prefix("exp=")).any(|v| v.contains("xpe") || v.contains("xpv"))
    }
}

/// By its label, else by language: one made by people first.
pub fn pick<'a>(all: &'a [Caption], label: &str, lang: &str) -> Option<&'a Caption> {
    let short = |l: &'a str| l.split('-').next().unwrap_or("");
    all.iter().find(|c| !label.is_empty() && c.label == label)
        .or_else(|| all.iter().find(|c| !lang.is_empty() && c.lang == lang && c.kind != "asr"))
        .or_else(|| all.iter().find(|c| !lang.is_empty() && short(&c.lang) == lang.split('-').next().unwrap_or("")))
}

/// &amp; and the like as what they stand for.
pub fn unescape(s: &str) -> String {
    static ENTITY: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"&(#[0-9]{1,7}|#[xX][0-9a-fA-F]{1,6}|[a-z]{2,5});").expect("a pattern"));
    ENTITY.replace_all(s, |m: &regex::Captures| {
        let number = |n: u32| char::from_u32(n).map(String::from);
        let is = match &m[1] {
            "amp" => Some("&".into()),
            "lt" => Some("<".into()),
            "gt" => Some(">".into()),
            "quot" => Some("\"".into()),
            "apos" => Some("'".into()),
            "nbsp" => Some("\u{a0}".into()),
            "lrm" | "rlm" => Some(String::new()),
            e => match e.strip_prefix('#') {
                Some(x) if x.starts_with(['x', 'X']) => u32::from_str_radix(&x[1..], 16).ok().and_then(number),
                Some(d) => d.parse().ok().and_then(number),
                None => None,
            },
        };
        is.unwrap_or_else(|| m[0].to_owned())
    }).into_owned()
}

/// "00:01:02.345" in seconds.
fn seconds(t: &str) -> Option<f64> { t.trim().replace(',', ".").split(':').try_fold(0.0, |n, p| Some(n * 60.0 + p.parse::<f64>().ok()?)) }

/// A plain caption file's cues: from and to (thousandths of a second), and what is said.
pub fn cues(vtt: &str) -> Vec<(u64, u64, String)> {
    vtt.split("\n\n").filter_map(|c| {
        let (time, text) = c.trim_matches('\n').split_once('\n')?;
        let (a, b) = time.split_once("-->")?;
        let ms = |t: &str| seconds(t).map(|s| (s * 1000.0).round() as u64);
        Some((ms(a)?, ms(b)?, text.to_owned()))
    }).collect()
}

/// A caption file as plain WebVTT. YouTube's automatic ones have a time before every word, and roll: each cue repeats the
/// one before, with cues of 10 ms between them.
pub fn clean(raw: &str) -> String {
    static TAG: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"<[^>]*>").expect("a pattern"));
    let mut cues: Vec<(&str, Vec<&str>)> = Vec::new();
    let mut open = false;
    for line in raw.lines() {
        if line.contains("-->") {
            cues.push((line, Vec::new()));
            open = true;
        } else if line.is_empty() {
            open = false;                            // (one with a space in it is the empty upper line of two, not the end)
        } else if open && !line.trim().is_empty() && let Some(c) = cues.last_mut() {
            c.1.push(line);
        }
    }
    let (mut out, mut last) = (String::from("WEBVTT\n"), String::new());
    for (time, lines) in cues {
        let Some((from, rest)) = time.split_once("-->") else { continue };
        let (from, to) = (from.trim(), rest.split_whitespace().next().unwrap_or(""));
        let (Some(a), Some(b)) = (seconds(from), seconds(to)) else { continue };
        if b - a < 0.05 { continue; }
        let said = lines.into_iter().map(|l| {
            let l: String = unescape(&TAG.replace_all(l, "")).chars().filter(|c| !matches!(c, '\u{200b}'..='\u{200f}' | '\u{feff}')).collect();
            l.trim().to_owned()
        }).filter(|l| !l.is_empty()).skip_while(|l| *l == last).collect::<Vec<_>>();
        let Some(end) = said.last().cloned() else { continue };
        out += &format!("\n{from} --> {to}\n{}\n", said.join("\n"));
        last = end;
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    fn some() -> Vec<Caption> {
        read(&json!([
            { "baseUrl": "https://www.youtube.com/api/timedtext?v=x&fmt=srv3&lang=en", "name": { "simpleText": "English" }, "languageCode": "en" },
            { "baseUrl": "https://www.youtube.com/api/timedtext?v=x&exp=xpe&lang=ko", "name": { "simpleText": "한국어 (자동 생성됨)" }, "languageCode": "ko", "kind": "asr" },
            { "baseUrl": "https://www.youtube.com/api/timedtext?v=x", "languageCode": "pt-BR" }, { "languageCode": "no address" },
        ]))
    }

    #[test]
    fn which_there_are() {
        let all = some();
        assert_eq!(all.iter().map(|c| c.label.as_str()).collect::<Vec<_>>(), ["English", "한국어 (auto-generated)", "pt-BR"]);
        assert_eq!(all[0].file().as_deref(), Some("https://www.youtube.com/api/timedtext?v=x&lang=en&fmt=vtt"));
        assert_eq!((all[0].locked(), all[1].locked()), (false, true));
        assert_eq!(all[0].home("abc"), "/companion/api/v1/captions/abc?label=English");
    }

    #[test]
    fn the_one_asked_for() {
        let all = some();
        let of = |label: &str, lang: &str| pick(&all, label, lang).map(|c| c.lang.as_str());
        assert_eq!((of("English", ""), of("", "ko"), of("", "pt"), of("", "fr"), of("", "")), (Some("en"), Some("ko"), Some("pt-BR"), None, None));
    }

    #[test]
    fn rolling_captions_said_once() {
        let raw = "WEBVTT\nKind: captions\n\n00:00:00.000 --> 00:00:02.000 align:start position:0%\n \nhello<00:00:00.500><c> there</c>\n\n\
            00:00:02.000 --> 00:00:02.010 align:start\nhello there\n \n\n00:00:02.010 --> 00:00:04.000\nhello there\nTom &amp; Jerry&#39;s\n";
        assert_eq!(clean(raw), "WEBVTT\n\n00:00:00.000 --> 00:00:02.000\nhello there\n\n00:00:02.010 --> 00:00:04.000\nTom & Jerry's\n");
        assert_eq!(clean("not captions"), "WEBVTT\n");
    }

    #[test]
    fn entities() {
        assert_eq!(unescape("a &lt;b&gt; &#x41;&#66; &unknown; &amp;lt;"), "a <b> AB &unknown; &lt;");
    }

    #[test]
    fn cues_with_their_times() {
        assert_eq!(cues("WEBVTT\n\n00:00:01.500 --> 00:00:02.000\nHi\nyou\n\n01:00.000 --> 01:01.000\nBye\n"), [(1500, 2000, "Hi\nyou".to_owned()), (60_000, 61_000, "Bye".to_owned())]);
    }
}
