//! The programs of YouTube's that are given a video's streams as plain addresses, and what their answers say.
use std::sync::LazyLock;

use regex::Regex;
use serde_json::Value;

use super::ask::Client;
use super::tree::{all, first, list, str, txt};

/// In the order they are asked. When YouTube stops answering one, its version here is the first thing to look at.
pub const PLAYERS: [Client; 2] = [
    Client {
        name: "VISIONOS", version: "1.02", id: 101,
        agent: "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15",
        device: &[("deviceMake", "Apple"), ("deviceModel", "RealityDevice17,1"), ("osName", "visionOS"), ("osVersion", "26.5.23O471")], sdk: None,
    },
    // YouTube Studio on the iPhone: H.264 and AAC up to 1080p
    Client {
        name: "IOS_PRODUCER", version: "0.147.945", id: 92,
        agent: "com.google.ios.youtubeproducer/0.147.945 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
        device: &[("deviceMake", "Apple"), ("deviceModel", "iPhone16,2"), ("osName", "iPhone"), ("osVersion", "18.3.2.22D82")], sdk: None,
    },
];

/// Its streams stop a minute in; it is asked only for the captions the one before leaves out.
pub const VR: Client = Client {
    name: "ANDROID_VR", version: "1.65.10", id: 28,
    agent: "com.google.android.apps.youtube.vr.oculus/1.65.10 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
    device: &[("deviceMake", "Oculus"), ("deviceModel", "Quest 3"), ("osName", "Android"), ("osVersion", "12L")], sdk: Some(32),
};

/// YouTube Kids: what it allows is what the others are told isn't available.
pub const KIDS: Client = Client {
    name: "ANDROID_KIDS", version: "7.36.1", id: 18,
    agent: "com.google.android.apps.youtube.kids/7.36.1 (Linux; U; Android 11) gzip",
    device: &[("osName", "Android"), ("osVersion", "11")], sdk: Some(30),
};

/// Who a stream's address was made for (its c=) is who asks for it: YouTube may refuse another.
pub fn agent(name: &str) -> &'static str { PLAYERS.iter().chain([&VR, &KIDS, &super::tv::TV]).find(|c| c.name == name).unwrap_or(&PLAYERS[0]).agent }

fn status(answer: &Value) -> &str { str(&answer["playabilityStatus"]["status"]) }

pub fn reason(answer: &Value) -> &str { str(&answer["playabilityStatus"]["reason"]) }

/// What to tell the viewer.
pub fn why(answer: &Value) -> String {
    let said = [reason(answer).to_owned(), txt(first(&answer["playabilityStatus"]["errorScreen"], "reason"))];
    said.into_iter().find(|r| !r.is_empty()).unwrap_or_else(|| "This video is unavailable".into())
}

pub fn plays(answer: &Value) -> bool {
    let s = &answer["streamingData"];
    status(answer) == "OK" && (list(&s["adaptiveFormats"]).iter().any(|f| !str(&f["url"]).is_empty()) || !str(&s["hlsManifestUrl"]).is_empty())
}

/// The bot wall, not something about the video.
pub fn walled(answer: &Value) -> bool {
    let text = answer["playabilityStatus"].to_string().to_lowercase();
    text.contains("protect our community") || (status(answer) == "LOGIN_REQUIRED" && (text.contains("bot") || reason(answer).is_empty()))
}

/// Removed, private or never there: any other would say the same.
pub fn gone(answer: &Value) -> bool {
    static GONE: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"(?i)private|removed|terminated|does not exist|no longer available").expect("a pattern"));
    if matches!(status(answer), "" | "OK") || walled(answer) { return false; }
    let more = all(&answer["playabilityStatus"], "messages");
    status(answer) == "ERROR" || GONE.is_match(reason(answer)) || more.iter().flat_map(|m| list(m)).any(|m| GONE.is_match(str(m)))
}

/// For adults: "Sign in to confirm your age", and not any word with "age" in it.
pub fn aged(answer: &Value) -> bool {
    static AGE: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"(?i)\bage\b").expect("a pattern"));
    AGE.is_match(reason(answer))
}

/// "Not available" to those asked, and perhaps to them only: made for kids, or some labels' music videos.
pub fn shut(answer: &Value) -> bool { status(answer) == "UNPLAYABLE" || (status(answer) == "LOGIN_REQUIRED" && !aged(answer)) }

/// The status to answer with.
pub fn code(answer: &Value) -> u16 {
    match status(answer) { "LOGIN_REQUIRED" => 403, "ERROR" | "UNPLAYABLE" => 404, _ => 500 }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn said(status: &str, reason: &str) -> Value { json!({ "playabilityStatus": { "status": status, "reason": reason } }) }

    #[test]
    fn why_a_video_doesnt_play() {
        let bot = said("LOGIN_REQUIRED", "Sign in to confirm you're not a bot");
        assert!(walled(&bot) && !gone(&bot) && !aged(&bot));
        let age = said("LOGIN_REQUIRED", "Sign in to confirm your age");
        assert!(!walled(&age) && aged(&age) && !shut(&age));
        assert!(gone(&said("UNPLAYABLE", "This video is private")) && gone(&said("ERROR", "?")) && !gone(&said("OK", "")));
        let kids = said("UNPLAYABLE", "This video is not available");
        assert!(shut(&kids) && !gone(&kids));
        assert!(!aged(&said("UNPLAYABLE", "A message on this page")));
        assert_eq!([&bot, &kids, &said("FAILED", "")].map(code), [403, 404, 500]);
        assert_eq!(why(&json!({ "playabilityStatus": { "errorScreen": { "x": { "reason": { "simpleText": "Gone" } } } } })), "Gone");
    }

    #[test]
    fn one_that_plays() {
        assert!(plays(&json!({ "playabilityStatus": { "status": "OK" }, "streamingData": { "adaptiveFormats": [{}, { "url": "https://x/" }] } })));
        assert!(plays(&json!({ "playabilityStatus": { "status": "OK" }, "streamingData": { "hlsManifestUrl": "https://x/" } })));
        assert!(!plays(&json!({ "playabilityStatus": { "status": "OK" }, "streamingData": { "adaptiveFormats": [{}] } })));
    }

    #[test]
    fn a_stream_is_asked_for_by_whom_it_was_made_for() {
        assert!(agent("ANDROID_KIDS").contains("kids"));
        assert_eq!(agent("anything"), PLAYERS[0].agent);
    }
}
