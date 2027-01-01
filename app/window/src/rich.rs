//! Text with its links (LinkedText.kt): addresses open where they lead, #tags are searched for, and a time like 3:25 goes
//! there in the video. Slint draws it as styled text, written in a Markdown where every sign of the text itself is
//! escaped, so nothing a stranger wrote in a comment is read as markup.
use serde_json::json;
use slint::StyledText;

use crate::models::Video;
use crate::{bg, engine, Screen, Ui};

/// the parts of [text] that lead somewhere, as byte ranges in their order, and where: an address, "#tag" or "t:<ms>"
pub fn spans(text: &str, times: bool) -> Vec<(usize, usize, String)> {
    let mut out: Vec<(usize, usize, String)> = addresses(text);
    let mut add = |more: Vec<(usize, usize, String)>| for s in more { if out.iter().all(|x| s.1 <= x.0 || x.1 <= s.0) { out.push(s); } };
    add(tags(text));
    if times { add(self::times(text).into_iter().map(|(a, b, ms)| (a, b, format!("t:{ms}"))).collect()); }
    out.sort_by_key(|s| s.0);
    out
}

fn addresses(text: &str) -> Vec<(usize, usize, String)> {
    let mut out = vec![];
    let mut at = 0;
    while let Some((i, start)) = ["https://", "http://", "www."].iter().filter_map(|p| text[at..].find(p).map(|i| (at + i, p.len()))).min() {
        let end = text[i..].find(|c: char| c.is_whitespace() || matches!(c, '<' | '>' | '"')).map_or(text.len(), |e| i + e);
        let a = text[i..end].trim_end_matches(['.', ',', ')', ']', '!', '?', ';', ':', '\'']);
        if a.len() > start { out.push((i, i + a.len(), if a.starts_with("www.") { format!("https://{a}") } else { a.to_owned() })); }
        at = end.max(i + start);
    }
    out
}

/// #tags: a # not right after a letter, a digit, _, # or &, then letters, digits and _ of any script
fn tags(text: &str) -> Vec<(usize, usize, String)> {
    let word = |c: char| c.is_alphanumeric() || c == '_';
    let mut out = vec![];
    let mut before: Option<char> = None;
    let mut it = text.char_indices().peekable();
    while let Some((i, c)) = it.next() {
        if c != '#' || before.is_some_and(|b| word(b) || matches!(b, '#' | '&')) { before = Some(c); continue; }
        let mut end = i + 1;
        before = Some('#');
        while let Some((j, w)) = it.next_if(|x| word(x.1)) { end = j + w.len_utf8(); before = Some(w); }
        if end > i + 1 { out.push((i, end, text[i..end].to_owned())); }
    }
    out
}

/// 1:23 or 1:02:03 with where it stands, not a part of a longer number like a date
pub fn times(text: &str) -> Vec<(usize, usize, i64)> {
    let b = text.as_bytes();
    let mut out = vec![];
    let mut i = 0;
    while i < b.len() {
        if !b[i].is_ascii_digit() { i += 1; continue; }
        let mut j = i;
        while j < b.len() && (b[j].is_ascii_digit() || b[j] == b':') { j += 1; }
        let free = i == 0 || !matches!(b[i - 1], b':' | b'.');
        let g: Vec<&str> = text[i..j].split(':').collect();
        let fits = matches!(g.len(), 2 | 3) && matches!(g[0].len(), 1 | 2) && g[1..].iter().all(|x| x.len() == 2) || g.len() == 3 && g[2].len() == 2 && (1..=2).contains(&g[1].len()) && (1..=2).contains(&g[0].len());
        if free && fits { out.push((i, j, g.iter().fold(0i64, |a, x| a * 60 + x.parse::<i64>().unwrap_or(0)) * 1000)); }
        i = j;
    }
    out
}

fn escape(s: &str, to: &mut String) {
    for c in s.chars() {
        // (that one is Slint's own mark for something put in; the others would end a line)
        if matches!(c, '\u{e541}' | '\r' | '\n') { continue; }
        if c.is_ascii_punctuation() { to.push('\\'); }
        to.push(c);
    }
}

fn markdown(text: &str, times: bool) -> String {
    let links = spans(text, times);
    let mut out = String::with_capacity(text.len() * 5 / 4);
    let mut at = 0;
    for (n, line) in text.split('\n').enumerate() {
        if n > 0 { out.push('\n'); }
        let (from, to) = (at, at + line.len());
        at = to + 1;
        // an empty line would end the paragraph and vanish
        if line.trim().is_empty() { out.push('\u{a0}'); continue; }
        // (four spaces before a line would make it code)
        let mut p = to - line.trim_start().len();
        for (a, b, go) in links.iter().filter(|l| l.0 >= from && l.1 <= to) {
            escape(&text[p..*a], &mut out);
            out.push('[');
            escape(&text[*a..*b], &mut out);
            out.push_str("](<");
            escape(go, &mut out);
            out.push_str(">)");
            p = *b;
        }
        escape(&text[p..to], &mut out);
    }
    out
}

/// [text] as the screens show it; [times]: its times lead into the video
pub fn styled(text: &str, times: bool) -> StyledText {
    StyledText::from_markdown(&markdown(text, times)).unwrap_or_else(|_| StyledText::from_plain_text(text))
}

/// an address of YouTube's (the app shows those itself)
fn youtube(u: &str) -> bool {
    let host = u.split("://").nth(1).unwrap_or("").split(['/', '?', '#']).next().unwrap_or("").to_ascii_lowercase();
    let h = host.strip_prefix("www.").or_else(|| host.strip_prefix("m.")).unwrap_or(&host);
    matches!(h, "youtube.com" | "youtu.be" | "music.youtube.com")
}

/// where a link's video begins ("t=90", "t=1m30s"), in seconds
fn begins(u: &str) -> Option<i64> {
    let t = u.split(['?', '&', '#']).find_map(|p| p.strip_prefix("t=").or_else(|| p.strip_prefix("start=")))?;
    let (mut all, mut n) = (0i64, 0i64);
    for c in t.chars() {
        match c {
            '0'..='9' => n = (n * 10 + (c as i64 - '0' as i64)).min(1_000_000),
            'h' => { all += n * 3600; n = 0; }
            'm' => { all += n * 60; n = 0; }
            's' => { all += n; n = 0; }
            _ => return None,
        }
    }
    Some(all + n)
}

impl Ui {
    /// a link in a description, a comment or an answer was pressed
    pub fn follow(&mut self, link: &str) {
        if let Some(ms) = link.strip_prefix("t:").and_then(|t| t.parse::<i64>().ok()) {
            self.player.seek(ms);
            self.player.play();
            return;
        }
        if link.starts_with('#') { self.go(Screen::Search(link.to_owned())); return; }
        if !youtube(link) { crate::open_url(link); return; }
        let (u, gen) = (link.to_owned(), self.gen);
        bg(move || (engine::call::<Option<Vec<String>>>("resolve", json!({ "url": u })).ok().flatten(), u), move |ui, (r, u)| {
            if ui.gen != gen { return; }
            let r = r.unwrap_or_default();
            match (r.first().map(String::as_str), r.get(1).cloned()) {
                (Some("video"), Some(id)) => {
                    if let Some(sec) = begins(&u) {
                        if ui.watch.video.id == id && ui.player.stream().is_some() { ui.player.seek(sec * 1000); return; }
                        ui.pg.start_at = Some((id.clone(), sec));
                    }
                    ui.open_video(Video { id, ..Default::default() }, None);
                }
                (Some("channel"), Some(id)) => ui.go(Screen::Channel { id, name: String::new(), tab: String::new() }),
                (Some("playlist"), Some(id)) => ui.go(Screen::Playlist { id, title: String::new() }),
                _ => crate::open_url(&u),
            }
        });
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn what_leads_somewhere() {
        let t = "See https://example.com/a?b=1. And #제목 at 1:02:03 (www.x.org) 2024.10:30 a#b";
        let got: Vec<(&str, String)> = spans(t, true).into_iter().map(|(a, b, go)| (&t[a..b], go)).collect();
        assert_eq!(got, vec![
            ("https://example.com/a?b=1", "https://example.com/a?b=1".to_owned()), ("#제목", "#제목".to_owned()),
            ("1:02:03", "t:3723000".to_owned()), ("www.x.org", "https://www.x.org".to_owned()),
        ]);
        assert!(spans("1:23", false).is_empty());
        // a tag inside an address stays the address's
        assert_eq!(spans("https://a.b/#c", true).len(), 1);
    }

    #[test]
    fn times_and_not_dates() {
        let ms = |t: &str| times(t).into_iter().map(|x| x.2 / 1000).collect::<Vec<_>>();
        assert_eq!(ms("0:00 a 12:34 b 1:02:03"), vec![0, 754, 3723]);
        assert!(ms("123:45 1:2 1:23:45:67 2020: 12:").is_empty());
    }

    #[test]
    fn markup_is_only_text() {
        assert_eq!(markdown("*a* <b>", false), "\\*a\\* \\<b\\>");
        assert_eq!(markdown("a\n\nb 1:05", true), "a\n\u{a0}\nb [1\\:05](<t\\:65000>)");
        assert!(StyledText::from_markdown(&markdown("# x\n1. y\n> z\n```\n    q & &amp; | [a](b) \u{e541}", true)).is_ok());
    }

    #[test]
    fn where_a_link_begins() {
        assert_eq!(begins("https://youtu.be/x?t=1m30s"), Some(90));
        assert_eq!(begins("https://youtu.be/x?t=75"), Some(75));
        assert_eq!(begins("https://youtu.be/x"), None);
        assert!(youtube("https://www.youtube.com/watch?v=x") && !youtube("https://notyoutube.com/"));
    }
}
