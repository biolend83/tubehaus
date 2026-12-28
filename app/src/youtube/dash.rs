//! The list of a video's qualities for the player (DASH), every one YouTube has: H.264, VP9, AV1.
use std::collections::HashSet;
use std::fmt::Write;
use std::time::Duration;

use futures_util::StreamExt;
use serde_json::Value;

use super::formats::{Sound, codecs, sound};
use super::tree::{num, str};
use crate::pipe::{Pipe, at_home};

/// How long YouTube is waited for when a list needs something from the streams themselves.
const WAIT: Duration = Duration::from_secs(12);

/// A live stream that has just ended, until YouTube has made an ordinary video of it: pieces by number (&sq=0, 1, 2…), of
/// (nearly) the same length in every format.
#[derive(Clone, Copy, Debug, PartialEq)]
struct Pieces { first: i64, last: i64, secs: f64 }

fn mime(f: &Value) -> &str { str(&f["type"]).split(';').next().unwrap_or("").trim() }

fn has_index(f: &Value) -> bool { !str(&f["init"]).is_empty() && !str(&f["index"]).is_empty() }

/// The byte ranges of the header (up to the end of moov) and of the index (sidx) at the start of an MP4 file.
fn boxes(b: &[u8]) -> Option<(String, String)> {
    let (mut at, mut init) = (0usize, None);
    while let Some(h) = b.get(at..at + 8) {
        let mut size = u64::from(u32::from_be_bytes([h[0], h[1], h[2], h[3]]));
        if size == 1 && let Some(long) = b.get(at + 8..at + 16) { size = u64::from_be_bytes(long.try_into().ok()?); }
        let end = at.checked_add(usize::try_from(size).ok().filter(|s| *s >= 8)?)?;
        match &h[4..8] {
            b"moov" => init = Some(format!("0-{}", end - 1)),
            b"sidx" => return init.map(|i| (i, format!("{at}-{}", end - 1))),
            _ => {}
        }
        at = end;
    }
    None
}

/// Some recordings come without the ranges a player needs: they are read from each file's first bytes.
async fn fill(pipe: &Pipe, all: &mut [Value]) {
    let todo: Vec<(usize, String)> = all.iter().enumerate()
        .filter(|(_, f)| !has_index(f) && str(&f["url"]).starts_with("https://") && matches!(mime(f), "video/mp4" | "audio/mp4"))
        .map(|(i, f)| (i, str(&f["url"]).to_owned())).take(24).collect();
    if todo.is_empty() { return; }
    let mut found = futures_util::stream::iter(todo)
        .map(|(i, url)| async move { (i, pipe.some(&url, "bytes=0-262143", WAIT).await.ok().and_then(|(_, b)| boxes(&b))) })
        .buffer_unordered(6);
    let until = tokio::time::Instant::now() + WAIT;
    while let Ok(Some((i, got))) = tokio::time::timeout_at(until, found.next()).await {
        if let Some((init, index)) = got {
            all[i]["init"] = init.into();
            all[i]["index"] = index.into();
        }
    }
}

async fn pieces(pipe: &Pipe, all: &[Value], seconds: i64) -> Result<Pieces, String> {
    // (a sound's first piece is the smallest)
    let mut by_size: Vec<&Value> = all.iter().collect();
    by_size.sort_by_key(|f| !mime(f).starts_with("audio/"));
    let mut why = String::from("none");
    for f in by_size.into_iter().take(3) {
        let (head, _) = match pipe.some(&format!("{}&sq=0", str(&f["url"])), "bytes=0-1023", WAIT).await {
            Ok(x) => x,
            Err(e) => { why = e; continue; }
        };
        let n = |k: &str| head.get(k).and_then(|v| v.to_str().ok()).and_then(|v| v.parse::<i64>().ok()).filter(|n| *n > 0);
        // (the last one's number, and when it starts)
        if let (Some(last), Some(ms)) = (n("x-head-seqnum"), n("x-head-time-millis")) { return Ok(count(last, ms, seconds)); }
    }
    Err(format!("the ended stream's pieces: {why}"))
}

/// YouTube offers the last 12 hours of a longer stream; its length says how much.
fn count(last: i64, starts_ms: i64, seconds: i64) -> Pieces {
    let secs = starts_ms as f64 / 1000.0 / last as f64;
    let before = (last + 1) as f64 - seconds as f64 / secs;
    Pieces { first: if seconds > 0 && before > 3.0 { before as i64 } else { 0 }, last, secs }
}

fn esc(s: &str) -> String { s.replace('&', "&amp;").replace('"', "&quot;").replace('<', "&lt;") }

struct Group<'a> { kind: &'a str, mime: &'a str, sound: Sound, formats: Vec<&'a Value> }

/// The formats by kind and sound, in YouTube's order.
fn groups(all: &[Value]) -> Vec<Group<'_>> {
    let hdr = |f: &Value| str(&f["type"]).contains("vp9.2") || f["colorInfo"].to_string().contains("BT2020");
    let plain: HashSet<&str> = all.iter().filter(|f| mime(f).starts_with("video/") && !hdr(f)).map(|f| str(&f["size"])).collect();
    let (mut own, mut copies): (Vec<Group>, Vec<Group>) = (Vec::new(), Vec::new());
    let mut seen = HashSet::new();
    for f in all {
        let mime = mime(f);
        let kind = mime.split('/').next().unwrap_or("");
        if !matches!(kind, "audio" | "video") { continue; }
        // HDR looks washed out on other screens: it stays only where the size has nothing else (often 8K)
        if kind == "video" && hdr(f) && plain.contains(str(&f["size"])) { continue; }
        let sound = if kind == "audio" { sound(f) } else { Sound::default() };
        if !seen.insert((str(&f["itag"]), sound.id.clone(), sound.copy)) { continue; }
        let to = if sound.copy { &mut copies } else { &mut own };
        match to.iter_mut().find(|g| g.mime == mime && g.sound.id == sound.id) {
            Some(g) => g.formats.push(f),
            None => to.push(Group { kind, mime, sound, formats: vec![f] }),
        }
    }
    // a processed copy only where the sound itself isn't there
    for c in copies {
        if !own.iter().any(|g| g.mime == c.mime && g.sound.id == c.sound.id) { own.push(c); }
    }
    own.sort_by_key(|g| g.kind);
    own
}

/// None: nothing in it can be played.
fn write(all: &[Value], seconds: i64, pieces: Option<Pieces>) -> Option<String> {
    let usable: Vec<Value> = all.iter().filter(|f| pieces.is_some() || has_index(f)).cloned().collect();
    let groups = groups(&usable);
    if groups.is_empty() { return None; }
    let long = pieces.map_or_else(|| seconds.to_string(), |p| format!("{:.3}", (p.last - p.first + 1) as f64 * p.secs));
    let mut out = format!("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\" minBufferTime=\"PT1.500S\" \
        profiles=\"urn:mpeg:dash:profile:isoff-main:2011\" type=\"static\" mediaPresentationDuration=\"PT{long}S\"><Period>\n");
    for (n, g) in groups.iter().enumerate() {
        let lang = if g.sound.lang.is_empty() { String::new() } else { format!(" lang=\"{}\"", esc(&g.sound.lang)) };
        let _ = writeln!(out, "<AdaptationSet id=\"{n}\" mimeType=\"{}\" contentType=\"{}\" startWithSAP=\"1\" subsegmentAlignment=\"true\"{lang}>", esc(g.mime), g.kind);
        if g.kind == "audio" {
            // the player starts with "main"
            let role = if g.sound.original { "main" } else if g.sound.kind == "descriptive" { "description" } else { "dub" };
            let _ = writeln!(out, "<Role schemeIdUri=\"urn:mpeg:dash:role:2011\" value=\"{role}\"/>");
            if !g.sound.name.is_empty() { let _ = writeln!(out, "<Label>{}</Label>", esc(&g.sound.name)); }
        }
        for f in &g.formats { one(&mut out, f, g.kind, pieces); }
        out += "</AdaptationSet>\n";
    }
    Some(out + "</Period></MPD>\n")
}

fn one(out: &mut String, f: &Value, kind: &str, pieces: Option<Pieces>) {
    let n = |k: &str| num(&f[k]).unwrap_or(0);
    let _ = write!(out, "<Representation id=\"{}\" bandwidth=\"{}\" codecs=\"{}\"", esc(str(&f["itag"])), n("bitrate"), esc(codecs(str(&f["type"]))));
    if kind == "video" {
        if let Some((w, h)) = str(&f["size"]).split_once('x') { let _ = write!(out, " width=\"{}\" height=\"{}\"", esc(w), esc(h)); }
        if n("fps") > 0 { let _ = write!(out, " frameRate=\"{}\"", n("fps")); }
        *out += ">\n";
    } else {
        let or = |k: &str, d: i64| if n(k) > 0 { n(k) } else { d };
        let _ = writeln!(out, " audioSamplingRate=\"{}\">", or("audioSampleRate", 48_000));
        let _ = writeln!(out, "<AudioChannelConfiguration schemeIdUri=\"urn:mpeg:dash:23003:3:audio_channel_configuration:2011\" value=\"{}\"/>", or("audioChannels", 2));
    }
    let at = at_home(str(&f["url"]));
    let _ = if let Some(p) = pieces {
        writeln!(out, "<SegmentTemplate media=\"{}&amp;sq=$Number$\" startNumber=\"{}\" timescale=\"1000000\" duration=\"{}\" presentationTimeOffset=\"{}\"/></Representation>",
            esc(&at.replace('$', "$$")), p.first, (p.secs * 1e6).round() as i64, (p.first as f64 * p.secs * 1e6).round() as i64)
    } else {
        writeln!(out, "<BaseURL>{}</BaseURL>\n<SegmentBase indexRange=\"{}\"><Initialization range=\"{}\"/></SegmentBase></Representation>", esc(&at), esc(str(&f["index"])), esc(str(&f["init"])))
    };
}

/// `ended`: a live stream until just now.
pub async fn list(pipe: &Pipe, formats: &[Value], seconds: i64, ended: bool) -> Result<String, String> {
    let mut all = formats.to_vec();
    let by_number = ended && !all.iter().any(has_index) && all.first().is_some_and(|f| str(&f["url"]).starts_with("https://"));
    let pieces = if by_number { Some(pieces(pipe, &all, seconds).await?) } else { fill(pipe, &mut all).await; None };
    write(&all, seconds, pieces).ok_or_else(|| "no streams".into())
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn picture(itag: &str, size: &str, kind: &str) -> Value {
        json!({ "url": "https://rr1---sn-a.googlevideo.com/videoplayback?a=1&b=2", "itag": itag, "type": kind, "bitrate": "1000", "size": size, "fps": 30, "init": "0-9", "index": "10-99" })
    }

    fn heard(itag: &str, track: &str, copy: bool) -> Value {
        json!({ "url": "https://rr1---sn-a.googlevideo.com/videoplayback?a=1", "itag": itag, "type": "audio/mp4; codecs=\"mp4a.40.2\"", "bitrate": "128", "init": "0-9", "index": "10-99",
            "audioSampleRate": 44100, "audioTrack": { "id": track, "displayName": "A \"name\"" }, "isDrc": copy })
    }

    #[test]
    fn where_header_and_index_are() {
        let cut = |kind: &[u8], n: usize| [&u32::try_from(n + 8).unwrap().to_be_bytes()[..], kind, &vec![0; n]].concat();
        let file = [cut(b"ftyp", 12), cut(b"moov", 100), cut(b"sidx", 30), cut(b"moof", 5)].concat();
        assert_eq!(boxes(&file), Some(("0-127".into(), "128-165".into())));
        assert_eq!(boxes(&file[..120]), None);
        assert_eq!(boxes(&[0; 40]), None);
    }

    #[test]
    fn what_is_in_a_list() {
        let all = [
            picture("137", "1920x1080", "video/mp4; codecs=\"avc1.640028\""), picture("248", "1920x1080", "video/webm; codecs=\"vp9\""),
            picture("335", "1920x1080", "video/webm; codecs=\"vp9.2\""), picture("337", "7680x4320", "video/webm; codecs=\"vp9.2\""),
            heard("140", "en.4", true), heard("140", "en.4", false), heard("140", "ko.3", false), heard("139", "ja.3", true),
        ];
        let x = write(&all, 61, None).unwrap();
        assert!(x.contains("PT61S") && x.contains("/companion/videoplayback?a=1&amp;b=2&amp;host=rr1---sn-a.googlevideo.com</BaseURL>"));
        // HDR only where there is nothing else of its size; a processed sound only where the sound isn't there itself
        assert_eq!(["\"335\"", "\"337\"", "\"140\"", "\"139\""].map(|i| x.matches(&format!("id={i}")).count()), [0, 1, 2, 1]);
        assert_eq!((x.matches("value=\"main\"").count(), x.matches("value=\"dub\"").count()), (1, 2));
        assert!(x.contains("<Label>A &quot;name&quot;</Label>") && x.contains("audioSamplingRate=\"44100\""));
        assert!(x.find("contentType=\"audio\"") < x.find("contentType=\"video\""));
        assert_eq!(write(&[], 1, None), None);
    }

    #[test]
    fn an_ended_stream_by_number() {
        let p = count(1000, 5_000_000, 5005);
        assert_eq!(p, Pieces { first: 0, last: 1000, secs: 5.0 });
        assert_eq!(count(20_000, 100_000_000, 43_200).first, 11_361);
        let mut f = picture("137", "1920x1080", "video/mp4; codecs=\"avc1\"");
        f["init"] = Value::Null;
        let x = write(&[f], 5005, Some(p)).unwrap();
        assert!(x.contains("&amp;sq=$Number$\" startNumber=\"0\" timescale=\"1000000\" duration=\"5000000\"") && x.contains("PT5005.000S"));
    }
}
