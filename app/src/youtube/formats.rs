//! A video's formats: as YouTube's player answer has them, and as the pages read them.
use std::collections::{HashMap, HashSet};
use std::sync::LazyLock;

use regex::Regex;
use serde_json::{Value, json};

use super::tree::{empty, list, num, str};
use crate::pipe::arg;
use crate::sabr::pb::{fields, get};
use crate::token::unbase64;

/// Which sound a format is: the video's own, a dub, one with the picture described, or a processed copy of one.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Sound {
    pub id: String,
    pub lang: String,
    /// original, dubbed, dubbed-auto, descriptive
    pub kind: String,
    pub original: bool,
    /// "stable volume" or "voice boost"
    pub copy: bool,
    pub name: String,
}

/// A format's tags: written out in its address (acont=dubbed:lang=ko), or packed (a protobuf of pairs, in base64).
fn tags(f: &Value) -> HashMap<String, String> {
    let packed = |s: &str| -> HashMap<String, String> {
        fields(&unbase64(s)).iter().filter(|(n, _)| *n == 1).filter_map(|(_, v)| {
            let pair = fields(v.bytes());
            Some((get(&pair, 1)?.str(), get(&pair, 2).map_or_else(String::new, |v| v.str())))
        }).collect()
    };
    let raw = arg(str(&f["url"]), "xtags").unwrap_or_default();
    // (the "=" that fills up base64 isn't a tag's)
    let plain: HashMap<_, _> = raw.split(':').filter(|p| p.trim_end_matches('=').contains('=')).filter_map(|p| p.split_once('=')).map(|(k, v)| (k.to_owned(), v.to_owned())).collect();
    [plain, packed(&raw), packed(str(&f["xtags"]))].into_iter().find(|t| !t.is_empty()).unwrap_or_default()
}

pub fn sound(f: &Value) -> Sound {
    let (x, t) = (tags(f), &f["audioTrack"]);
    let tag = |k: &str| x.get(k).map_or("", String::as_str);
    let id = str(&t["id"]);
    let lang = if tag("lang").is_empty() { id.split('.').next().unwrap_or("") } else { tag("lang") };
    // YouTube marks the one in the asked language as the default (a Korean dub, asked in Korean): the tags say which is the
    // original, else the id (".4" the original, ".3" a dub), and only then that mark
    let marked = [&t["isDefault"], &t["audioIsDefault"]].iter().any(|v| **v == true || **v == "true");
    let kind = match () {
        () if x.contains_key("acont") => tag("acont"),
        () if id.ends_with(".4") || (marked && !id.ends_with(".3")) => "original",
        () if id.ends_with(".3") || !empty(t) => "dubbed",
        () => "",
    };
    Sound {
        id: if id.is_empty() && !lang.is_empty() { format!("{lang}.{kind}") } else { id.to_owned() },
        original: kind == "original" || lang.is_empty(),
        copy: tag("drc") == "1" || tag("vb") == "1" || f["isDrc"] == true || f["isVb"] == true,
        name: str(&t["displayName"]).to_owned(), lang: lang.to_owned(), kind: kind.to_owned(),
    }
}

/// Text or a number, as text.
fn word(v: &Value) -> String { v.as_str().map_or_else(|| if v.is_number() { v.to_string() } else { String::new() }, str::to_owned) }

/// What is between `codecs="` and `"`.
pub fn codecs(mime: &str) -> &str { mime.split_once("codecs=\"").and_then(|(_, r)| r.split_once('"')).map_or("", |x| x.0) }

/// One of YouTube's formats as the pages list it.
fn format(f: &Value) -> Value {
    static KIND: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"^(\w+)/(\w+)").expect("a pattern"));
    const CODECS: [(&str, &str); 8] = [("avc1", "h264"), ("av01", "av1"), ("vp9", "vp9"), ("vp09", "vp9"), ("mp4a", "aac"), ("opus", "opus"), ("ac-3", "ac3"), ("ec-3", "eac3")];
    let mime = str(&f["mimeType"]);
    let (kind, holder) = KIND.captures(mime).map_or_else(Default::default, |m| (m[1].to_owned(), m[2].to_owned()));
    let codec = codecs(mime);
    let mut out = json!({
        "url": f["url"], "itag": word(&f["itag"]), "type": mime, "bitrate": num(&f["bitrate"]).unwrap_or(0).to_string(),
        "clen": word(&f["contentLength"]), "lmt": word(&f["lastModified"]),
        "projectionType": f["projectionType"].as_str().unwrap_or("RECTANGULAR"),
        "container": if holder == "mp4" && kind == "audio" { "m4a" } else { holder.as_str() },
        "encoding": CODECS.iter().find(|(k, _)| codec.starts_with(k)).map_or_else(|| codec.split('.').next().unwrap_or(""), |x| x.1),
    });
    let part = |r: &Value| Some(format!("{}-{}", num(&r["start"])?, num(&r["end"])?));
    if let (Some(init), Some(index)) = (part(&f["initRange"]), part(&f["indexRange"])) {
        out["init"] = init.into();
        out["index"] = index.into();
    }
    if kind == "video" {
        out["fps"] = num(&f["fps"]).unwrap_or(0).into();
        out["size"] = format!("{}x{}", num(&f["width"]).unwrap_or(0), num(&f["height"]).unwrap_or(0)).into();
        out["resolution"] = str(&f["qualityLabel"]).into();
        out["qualityLabel"] = str(&f["qualityLabel"]).into();
        if !empty(&f["colorInfo"]) { out["colorInfo"] = f["colorInfo"].clone(); }
        // (one with sound and picture together)
        if !empty(&f["quality"]) && !f["audioQuality"].is_null() { out["quality"] = f["quality"].clone(); }
    } else {
        out["audioQuality"] = str(&f["audioQuality"]).into();
        out["audioSampleRate"] = num(&f["audioSampleRate"]).unwrap_or(0).into();
        out["audioChannels"] = num(&f["audioChannels"]).unwrap_or(2).into();
        let t = &f["audioTrack"];
        if t.is_object() { out["audioTrack"] = json!({ "id": str(&t["id"]), "displayName": str(&t["displayName"]), "isDefault": t["audioIsDefault"] == true }); }
    }
    if f["isDrc"] == true || f["isVb"] == true { out["isDrc"] = true.into(); }
    // (a SABR address doesn't say its tags)
    if !str(&f["xtags"]).is_empty() { out["xtags"] = f["xtags"].clone(); }
    out
}

/// The formats that can be played, without a sound's processed copies where the sound itself is there too.
pub fn formats(all: &Value) -> Vec<Value> {
    let playable = || list(all).iter().filter(|f| !str(&f["url"]).is_empty());
    let copy = |f: &Value| f["isDrc"] == true || f["isVb"] == true;
    let key = |f: &Value| (num(&f["itag"]), sound(f).id);
    let own: HashSet<_> = playable().filter(|f| !copy(f)).map(key).collect();
    playable().filter(|f| !copy(f) || !own.contains(&key(f))).map(format).collect()
}

/// The small pictures over the progress bar, from the player's own description of them.
pub fn storyboards(spec: &str, id: &str) -> Vec<Value> {
    let mut parts = spec.split('|');
    let base = parts.next().unwrap_or("");
    parts.enumerate().filter_map(|(level, p)| {
        let f: Vec<&str> = p.split('#').collect();
        if f.len() < 8 { return None; }
        let n: Vec<i64> = f[..6].iter().map(|x| x.parse().ok()).collect::<Option<_>>()?;
        let [wide, high, count, across, down, every] = n[..] else { return None };
        let at = base.replace("$L", &level.to_string()).replace("$N", f[6]);
        let sign = percent_encoding::utf8_percent_encode(f[7], percent_encoding::NON_ALPHANUMERIC);
        let sheet = (across * down).max(1);
        Some(json!({
            "url": format!("/api/v1/storyboards/{id}?width={wide}&height={high}"),
            "templateUrl": format!("{at}{}sigh={sign}", if at.contains('?') { '&' } else { '?' }),
            "width": wide, "height": high, "count": count, "interval": every, "storyboardWidth": across, "storyboardHeight": down,
            "storyboardCount": ((count + sheet - 1) / sheet).max(1),
        }))
    }).collect()
}

/// How many dB louder than YouTube plays things a video is (below nothing: quieter), from the first answer that says.
pub fn loudness(answers: &[&Value]) -> Option<f64> {
    let round = |n: f64| (n * 100.0).round() / 100.0;
    answers.iter().find_map(|d| {
        let c = &d["playerConfig"]["audioConfig"];
        let aim = c["loudnessTargetLkfs"].as_f64().unwrap_or(-14.0);
        ["perceptualLoudnessDb", "trackAbsoluteLoudnessLkfs"].iter().find_map(|k| c[*k].as_f64()).map(|n| n - aim)
            .or_else(|| c["loudnessDb"].as_f64())
            .or_else(|| list(&d["streamingData"]["adaptiveFormats"]).iter().filter(|f| str(&f["mimeType"]).starts_with("audio")).find_map(|f| f["loudnessDb"].as_f64()))
    }).map(round)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn which_sound_it_is() {
        let of = |url: &str, track: Value| sound(&json!({ "url": url, "audioTrack": track }));
        let dub = of("https://x/?xtags=acont%3Ddubbed-auto%3Alang%3Dko", json!({ "id": "ko.3", "displayName": "Korean", "audioIsDefault": true }));
        assert_eq!((dub.lang.as_str(), dub.kind.as_str(), dub.original, dub.copy), ("ko", "dubbed-auto", false, false));
        // asked in Korean, the dub is YouTube's default; the original is known by its id
        assert!(of("https://x/", json!({ "id": "en.4", "audioIsDefault": false })).original);
        assert!(!of("https://x/", json!({ "id": "ko.3", "audioIsDefault": true })).original);
        // the only sound says nothing
        assert!(of("https://x/", Value::Null).original);
        assert!(of("https://x/?xtags=drc%3D1", Value::Null).copy);
        // packed: {1: {1: "lang", 2: "en"}}, {1: {1: "vb", 2: "1"}}
        let b = [&[0x0a, 10, 0x0a, 4][..], b"lang", &[0x12, 2], b"en", &[0x0a, 7, 0x0a, 2], b"vb", &[0x12, 1], b"1"].concat();
        use base64::Engine;
        let packed = sound(&json!({ "xtags": base64::engine::general_purpose::URL_SAFE.encode(b) }));
        assert_eq!((packed.lang.as_str(), packed.copy), ("en", true));
    }

    #[test]
    fn copies_give_way_to_the_sound_itself() {
        let f = |itag: i64, drc: bool| json!({ "itag": itag, "url": "https://x/", "mimeType": "audio/mp4; codecs=\"mp4a.40.2\"", "isDrc": drc });
        let got = formats(&json!([f(140, true), f(140, false), f(251, true), { "itag": 18, "mimeType": "video/mp4" }]));
        assert_eq!(got.iter().map(|f| (str(&f["itag"]), f["isDrc"] == true)).collect::<Vec<_>>(), [("140", false), ("251", true)]);
        assert_eq!((str(&got[0]["container"]), str(&got[0]["encoding"])), ("m4a", "aac"));
    }

    #[test]
    fn a_picture_format() {
        let got = formats(&json!([{ "itag": 137, "url": "https://x/", "mimeType": "video/mp4; codecs=\"avc1.640028\"", "bitrate": 5, "contentLength": "9", "width": 1920, "height": 1080,
            "fps": 30, "qualityLabel": "1080p", "initRange": { "start": "0", "end": "740" }, "indexRange": { "start": "741", "end": "900" } }]));
        let f = &got[0];
        assert_eq!((str(&f["size"]), str(&f["init"]), str(&f["index"]), str(&f["bitrate"]), str(&f["encoding"])), ("1920x1080", "0-740", "741-900", "5", "h264"));
    }

    #[test]
    fn small_pictures() {
        let s = storyboards("https://i.ytimg.com/sb/x/storyboard3_L$L/$N.jpg?sqp=a|48#27#100#10#10#0#default#rs$A|80#45#101#10#10#2000#M$M#rs$B|bad", "abcdefghijk");
        assert_eq!(s.len(), 2);
        assert_eq!(str(&s[1]["templateUrl"]), "https://i.ytimg.com/sb/x/storyboard3_L1/M$M.jpg?sqp=a&sigh=rs%24B");
        assert_eq!((&s[0]["storyboardCount"], &s[1]["storyboardCount"]), (&json!(1), &json!(2)));
    }

    #[test]
    fn how_loud() {
        let by = |c: Value| loudness(&[&Value::Null, &json!({ "playerConfig": { "audioConfig": c } })]);
        assert_eq!(by(json!({ "perceptualLoudnessDb": -9.5, "loudnessTargetLkfs": -14 })), Some(4.5));
        assert_eq!(by(json!({ "loudnessDb": 2.345 })), Some(2.35));
        assert_eq!(by(json!({})), None);
    }
}
