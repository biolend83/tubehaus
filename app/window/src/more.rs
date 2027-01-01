//! What only a computer's app asks: saving videos as files, the videos kept here, live chat, screens to send to,
//! watching together, captions and titles in another language, the program's own switches, and a TubeHaus server of the
//! person's own. (The answers for everything else: `bridge`.)
use std::time::Duration;

use serde_json::{Value, json};

use crate::engine::{self, EngineError, Got, Place, escape, query, tr};

const LONG: Duration = Duration::from_secs(45);
const SHORT: Duration = Duration::from_secs(8);
/// A question that is held until something happens (25 s at most).
const HELD: Duration = Duration::from_secs(40);

fn str(v: &Value) -> &str { v.as_str().unwrap_or("") }
fn int(v: &Value) -> i64 { v.as_i64().or_else(|| v.as_f64().map(|n| n as i64)).or_else(|| str(v).trim().parse().ok()).unwrap_or(0) }
fn yes(v: &Value) -> bool { v.as_bool().unwrap_or(false) }
fn list(v: &Value) -> &[Value] { v.as_array().map_or(&[], Vec::as_slice) }

pub fn call(what: &str, a: &Value) -> Got<Value> {
    let s = |k: &str| str(&a[k]);
    let here = engine::here;
    let yt = |p: &str| format!("/api/p/yt/{p}");
    match what {
        // -------------------------------------------------- saving, always on this computer
        "saveChoices" => engine::get_from(&here(), &format!("/api/v1/videos/{}", escape(s("id"))), LONG).map(|v| choices(&v)),
        "save" => engine::post_to(&here(), &yt("dl"), a, LONG),
        "saves" => engine::get_from(&here(), &yt("dl/all"), SHORT).map(|v| v["items"].clone()),
        "saveTell" => match s("what") {
            w @ ("pause" | "resume" | "remove" | "show") => engine::post_to(&here(), &yt(&format!("dl/{w}")), &json!({ "job": a["job"] }), SHORT),
            _ => Err(bad()),
        },
        "kept" => engine::get_from(&here(), &yt("saved"), SHORT),
        "keptRemove" => engine::post_to(&here(), &yt("saved/del"), &json!({ "id": a["id"] }), LONG),

        // -------------------------------------------------- screens
        "screens" => ask(&yt("cast/devices"), &[], SHORT).map(|v| v["devices"].clone()),
        "screenTell" => tell(&yt("cast/send"), &json!({ "to": a["to"], "cmd": a["cmd"], "from": a["from"] })),
        "screenSays" => ask(&yt("cast/state"), &[("id", s("id"))], SHORT),
        "screenIs" => tell(&yt("cast/state"), a),
        "screenWait" => {
            let since = int(&a["since"]).to_string();
            ask(&yt("cast/wait"), &[("id", s("id")), ("since", &since), ("name", s("name"))], HELD)
        }

        // -------------------------------------------------- watching together
        "roomOpen" => tell(&yt("party/create"), a),
        "roomJoin" => tell(&yt("party/join"), a),
        "roomTell" => tell(&yt("party/update"), a),
        "roomWait" => {
            let since = int(&a["since"]).to_string();
            ask(&yt("party/wait"), &[("code", s("code")), ("me", s("me")), ("since", &since)], HELD)
        }

        // -------------------------------------------------- captions in another language
        // (translated a part at a time: `done` says whether there is more to come)
        "captionIn" => {
            let p = engine::place();
            let at = format!("/api/p/sub/{}.vtt?{}", escape(s("id")), query(&[("tl", s("lang")), ("part", "1")]));
            engine::marked(&p, &at, "x-sub-done", LONG).map(|(text, done)| json!({ "text": text, "done": done != "0" }))
        }

        // -------------------------------------------------- the program
        "desk" => engine::get_from(&here(), "/api/p/desk", SHORT),
        "deskSet" => engine::post_to(&here(), "/api/p/desk", a, SHORT),
        "deskDo" => match s("what") {
            // (an update is fetched meanwhile)
            w @ ("again" | "update" | "remind" | "server" | "home") => engine::post_to(&here(), &format!("/api/p/desk/{w}"), &a["with"], Duration::from_secs(600)),
            _ => Err(bad()),
        },

        // -------------------------------------------------- a server of one's own
        // is it there, and who am I there
        "serverIs" => {
            let p = Place { origin: s("origin").into(), cookie: s("cookie").into() };
            let h = engine::get_from(&p, "/api/p/health", SHORT).or_else(|e| if e.kind == "SIGN_IN" { Ok(json!({ "ok": true, "accounts": true })) } else { Err(e) })?;
            // (one that says nothing to strangers still says that it has accounts)
            Ok(engine::get_from(&p, "/api/p/auth/me", SHORT).unwrap_or_else(|_| json!({ "accounts": h["accounts"], "user": null })))
        }
        "codeAsk" | "codeSays" => {
            let p = Place { origin: s("origin").into(), cookie: s("cookie").into() };
            // an app's own sign-in, where the server has it
            if what == "codeAsk" {
                match engine::post_to(&Place { cookie: String::new(), ..p.clone() }, "/api/p/auth/app/start", &json!({ "name": "TubeHaus desktop" }), SHORT) {
                    Ok(v) if !str(&v["code"]).is_empty() => return Ok(json!({ "code": v["code"], "app": true, "expires_in": 600, "interval": 3, "cookie": "" })),
                    Err(e) if e.kind == "NETWORK" => return Err(e),
                    _ => {}
                }
            } else if yes(&a["app"]) {
                let v = engine::get_from(&Place { cookie: String::new(), ..p }, &format!("/api/p/auth/app/poll?{}", query(&[("c", s("code"))])), SHORT)?;
                let token = str(&v["token"]);
                return Ok(if token.is_empty() { json!({ "state": "wait" }) } else { json!({ "state": "ok", "user": v["user"], "cookie": format!("Bearer {token}") }) });
            }
            let (path, body) = if what == "codeAsk" { ("/api/p/auth/code/start", json!({ "new": true })) } else { ("/api/p/auth/code/poll", json!({})) };
            let (mut v, new) = engine::sign(&p, path, &body)?;
            if !v.is_object() { return Err(bad()); }
            v["cookie"] = join(&p.cookie, &new).into();
            Ok(v)
        }
        "signOut" => engine::post_to(&engine::place(), "/api/p/auth/logout", &json!({}), SHORT),
        _ => Err(EngineError::new(format!("Nothing answers to {what}"), "OTHER")),
    }
}

fn bad() -> EngineError { EngineError::new(tr("Something went wrong"), "OTHER") }

fn ask(path: &str, q: &[(&str, &str)], wait: Duration) -> Got<Value> {
    let q = query(q);
    engine::get_from(&engine::place(), &if q.is_empty() { path.to_owned() } else { format!("{path}?{q}") }, wait)
}
fn tell(path: &str, b: &Value) -> Got<Value> { engine::post_to(&engine::place(), path, b, SHORT) }

/// Cookies after an answer: a new one takes the place of the old one of its name; an empty one is gone.
pub fn join(old: &str, new: &str) -> String {
    let mut all: Vec<(String, String)> = Vec::new();
    for (k, v) in old.split("; ").chain(new.split("; ")).filter_map(|c| c.split_once('=')) {
        all.retain(|x| x.0 != k);
        if !v.is_empty() && v != "\"\"" { all.push((k.to_owned(), v.to_owned())); }
    }
    all.into_iter().map(|(k, v)| format!("{k}={v}")).collect::<Vec<_>>().join("; ")
}

/// 123 MB, 1.25 GB
pub fn size(n: i64) -> String {
    match n { ..=0 => String::new(), 1..=1_073_741_823 => format!("{} MB", ((n as f64 / 1_048_576.0).round() as i64).max(1)), _ => format!("{:.2} GB", n as f64 / 1_073_741_824.0) }
}

/// A title as the name of a file.
pub fn file_name(s: &str) -> String {
    let mut out = String::new();
    for c in s.chars() {
        let c = if "\\/:*?\"<>|".contains(c) || c.is_control() { ' ' } else { c };
        if c != ' ' || !out.ends_with(' ') { out.push(c); }
    }
    out.trim().chars().take(120).collect()
}

/// What a video can be saved as: one picture for each height (H.264, which plays everywhere, else AV1, else VP9), each sound
/// track of its own, and the captions that can go in.
fn choices(v: &Value) -> Value {
    let all = list(&v["adaptiveFormats"]);
    let kind = |f: &Value, k: &str| str(&f["type"]).contains(k);
    let height = |f: &Value| -> i64 {
        let digits = |s: &str| s.chars().take_while(char::is_ascii_digit).collect::<String>().parse::<i64>().unwrap_or(0);
        match digits(str(&f["qualityLabel"])) { 0 => digits(str(&f["resolution"])), h => h }
    };
    let pictures: Vec<&Value> = all.iter().filter(|f| str(&f["type"]).starts_with("video/") && int(&f["clen"]) > 0).collect();
    let mut heights: Vec<i64> = pictures.iter().map(|f| height(f)).filter(|h| *h > 0).collect();
    heights.sort_unstable_by(|a, b| b.cmp(a));
    heights.dedup();
    let video: Vec<Value> = heights.iter().filter_map(|h| {
        let of = |codecs: &[&str]| pictures.iter().filter(|f| height(f) == *h && codecs.iter().any(|c| kind(f, c))).max_by_key(|f| (int(&f["fps"]), int(&f["bitrate"]))).copied();
        let f = of(&["avc1"]).or_else(|| of(&["av01"])).or_else(|| of(&["vp9", "vp09"]))?;
        let sub = if kind(f, "avc1") { "H.264 · plays anywhere" } else if kind(f, "av01") { "AV1 · newer devices" } else { "VP9 · computers and Android" };
        let label = Some(str(&f["qualityLabel"])).filter(|l| !l.is_empty()).map_or_else(|| format!("{h}p"), str::to_owned);
        Some(json!({ "itag": int(&f["itag"]), "h": h, "label": label, "sub": sub, "webm": kind(f, "webm"), "size": int(&f["clen"]) }))
    }).collect();

    // (the copies with an even loudness are left out, as the player does)
    let sounds: Vec<&Value> = all.iter().filter(|f| str(&f["type"]).starts_with("audio/")).collect();
    let even = |f: &&&Value| yes(&f["isDrc"]) || str(&f["xtags"]).contains("drc") || str(&f["xtags"]).contains("vb=");
    let plain: Vec<&Value> = sounds.iter().filter(|f| !even(f)).copied().collect();
    let sounds = if plain.is_empty() { sounds } else { plain };
    let mut tracks: Vec<Value> = Vec::new();
    for f in &sounds {
        let id = str(&f["audioTrack"]["id"]);
        if tracks.iter().any(|t| str(&t["id"]) == id) { continue; }
        let best = |k: &str| sounds.iter().filter(|x| str(&x["audioTrack"]["id"]) == id && kind(x, k)).max_by_key(|x| int(&x["bitrate"]))
            .map(|x| json!({ "itag": int(&x["itag"]), "kbps": int(&x["bitrate"]) / 1000, "size": int(&x["clen"]) }));
        tracks.push(json!({
            "id": id, "name": str(&f["audioTrack"]["displayName"]), "lang": id.split('.').next().unwrap_or(""), "own": id.is_empty() || id.ends_with(".4"),
            "m4a": best("mp4"), "opus": best("webm"),
        }));
    }
    tracks.sort_by_key(|t| !yes(&t["own"]));
    let live = yes(&v["liveNow"]);
    let captions: Vec<Value> = if live { vec![] } else { list(&v["captions"]).iter().map(|c| json!({ "label": str(&c["label"]), "lang": c["language_code"].as_str().or(c["languageCode"].as_str()).unwrap_or("") })).collect() };
    json!({
        "id": v["videoId"], "title": str(&v["title"]), "author": str(&v["author"]), "authorId": str(&v["authorId"]), "len": int(&v["lengthSeconds"]), "live": live,
        "video": video, "tracks": tracks, "captions": captions,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn cookies_after_an_answer() {
        assert_eq!(join("", "a=1; b=2"), "a=1; b=2");
        assert_eq!(join("a=1; b=2", "a=3"), "b=2; a=3");
        assert_eq!(join("a=1; b=x=y", "a="), "b=x=y");
    }

    #[test]
    fn names_of_files() {
        assert_eq!(file_name("AC/DC: \"Back\"  in | Black?"), "AC DC Back in Black");
        assert_eq!(file_name(&"가".repeat(200)).chars().count(), 120);
        assert_eq!([size(0), size(10), size(5 << 20), size(5 << 29)], ["", "1 MB", "5 MB", "2.50 GB"].map(str::to_owned));
    }

    #[test]
    fn one_for_each_height() {
        let f = |itag: i64, kind: &str, label: &str, rate: i64| json!({ "itag": itag, "type": kind, "qualityLabel": label, "clen": "1048576", "bitrate": rate, "fps": 30 });
        let sound = |itag: i64, kind: &str, track: &str| json!({ "itag": itag, "type": kind, "clen": "100", "bitrate": "128000", "audioTrack": { "id": track, "displayName": track } });
        let v = choices(&json!({ "videoId": "x", "title": "t", "adaptiveFormats": [
            f(137, "video/mp4; codecs=\"avc1.64\"", "1080p", 4), f(248, "video/webm; codecs=\"vp9\"", "1080p", 9), f(313, "video/webm; codecs=\"vp9\"", "2160p", 9),
            sound(140, "audio/mp4; codecs=\"mp4a\"", "en.3"), sound(140, "audio/mp4; codecs=\"mp4a\"", "ko.4"), sound(251, "audio/webm; codecs=\"opus\"", "ko.4"),
        ] }));
        assert_eq!(list(&v["video"]).iter().map(|f| (int(&f["itag"]), yes(&f["webm"]))).collect::<Vec<_>>(), [(313, true), (137, false)]);
        assert_eq!(list(&v["tracks"]).iter().map(|t| str(&t["id"])).collect::<Vec<_>>(), ["ko.4", "en.3"]);
        assert!(v["tracks"][1]["opus"].is_null() && int(&v["tracks"][0]["opus"]["itag"]) == 251);
    }
}
