//! Asking YouTube: its own JSON API, as its web page does, with the identity a browser's visitor would have.
use std::path::PathBuf;
use std::sync::{LazyLock, Mutex, PoisonError};
use std::time::{Duration, Instant};

use regex::Regex;
use serde_json::{Map, Value, json};

use super::words::now;
use crate::log::log;

pub const BROWSER: &str = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/160.0.0.0 Safari/537.36";
const VERSION: &str = "2.20261210.10.00";
const HOME: &str = "https://www.youtube.com";

/// The regions YouTube serves (its Location menu); any other gets empty pages or a refusal.
const REGIONS: &str = "AE AM AR AT AU AZ BA BD BE BG BH BO BR BY CA CH CL CO CR CY CZ DE DK DO DZ EC EE EG ES FI FR GB GE GH GR GT \
HK HN HR HU ID IE IL IN IQ IS IT JM JO JP KE KH KR KW KZ LA LB LI LK LT LU LV LY MA MD ME MK MT MX MY NG NI NL NO NP NZ \
OM PA PE PG PH PK PL PR PT PY QA RO RS RU SA SE SG SI SK SN SV TH TN TR TW TZ UA UG US UY VE VN YE ZA ZW";

pub fn region(gl: &str) -> String {
    let gl = gl.to_uppercase();
    if gl.len() == 2 && REGIONS.split(' ').any(|r| r == gl) { gl } else { "US".into() }
}

/// Which of YouTube's own programs asks: each is answered its own way.
#[derive(Debug)]
pub struct Client {
    pub name: &'static str,
    pub version: &'static str,
    pub id: u8,
    pub agent: &'static str,
    /// what else it says about the device it runs on
    pub device: &'static [(&'static str, &'static str)],
    pub sdk: Option<u32>,
}

/// The web page.
pub const WEB: Client = Client { name: "WEB", version: VERSION, id: 1, agent: BROWSER, device: &[], sdk: None };

/// YouTube Music's page; it asks its own address.
pub const REMIX: Client = Client { name: "WEB_REMIX", version: "1.20261104.00.00", id: 67, agent: BROWSER, device: &[], sdk: None };
/// YouTube Music's app on a phone: only that one is told when each line of the lyrics is sung.
pub const MUSIC_APP: Client = Client {
    name: "ANDROID_MUSIC", version: "7.21.50", id: 21, agent: "com.google.android.apps.youtube.music/7.21.50 (Linux; U; Android 14) gzip",
    device: &[("osName", "Android"), ("osVersion", "14")], sdk: Some(34),
};
const MUSIC: &str = "https://music.youtube.com";

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum Kind {
    #[default]
    Plain,
    /// a bare refusal (403, 429): this address, not what was asked
    Refused,
}

/// YouTube refused or failed: the status to answer with, and what to say.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Trouble { pub status: u16, pub says: String, pub kind: Kind }

impl Trouble {
    pub fn new(status: u16, says: impl Into<String>) -> Self { Self { status, says: says.into(), kind: Kind::Plain } }
    pub fn gone(says: impl Into<String>) -> Self { Self::new(404, says) }
}

pub type Got<T> = Result<T, Trouble>;

/// The language and country texts and lists are asked for in.
#[derive(Clone, Debug, PartialEq, Eq, Hash)]
pub struct Place { pub hl: String, pub gl: String }

/// An identity from YouTube (None: there was none to get), and until when it is used.
struct Visitor { id: Option<String>, until: Instant }

/// Google's page for an address that asks too much. Everything asked from there gets it, for a while, and asking on can
/// keep it there.
fn is_sorry(status: u16, url: &str, body: &[u8]) -> bool {
    let page = url.split_once("://").and_then(|(_, r)| r.split_once('/'));
    if page.is_some_and(|(host, path)| (host == "google.com" || host.ends_with(".google.com")) && path.starts_with("sorry")) { return true; }
    let says = || String::from_utf8_lossy(&body[..body.len().min(20_000)]).to_lowercase();
    matches!(status, 403 | 429) && { let s = says(); ["/sorry/", "unusual traffic", "automated queries", "<title>sorry"].iter().any(|x| s.contains(x)) }
}

/// Minutes without asking for what nobody waits for: the first time, the second in a row, and from then on.
const AWAY: [u64; 3] = [15, 30, 60];

#[derive(Default)]
struct Away { until: Option<Instant>, times: usize, last: Option<Instant> }

/// After a refusal nothing but a video itself is asked for this long: one click asks a dozen questions, and each of them counts.
const HUSH: Duration = Duration::from_secs(20);

pub struct Ask {
    pub http: reqwest::Client,
    /// where the identity is kept between starts (one for the whole program)
    kept: PathBuf,
    visitor: tokio::sync::Mutex<Option<Visitor>>,
    /// when a walled identity was given up for a new one
    renewed: Mutex<Vec<Instant>>,
    away: Mutex<Away>,
}

/// A signed identity (from the home page) serves for a week. A short one, all there is when that page fails, for an hour:
/// once such a one sat in a trial of YouTube's that cut streams short.
fn serves(id: &str) -> u64 { if id.len() >= 200 { 7 * 86_400 } else { 3600 } }

async fn pause(from_ms: u64, to_ms: u64) {
    // (not all at the same moment: a few bits of the clock are chance enough)
    let some = u64::from(std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map_or(0, |d| d.subsec_nanos())) / 1000;
    tokio::time::sleep(Duration::from_millis(from_ms + some % (to_ms - from_ms))).await;
}

impl Ask {
    pub fn new(http: reqwest::Client, kept: PathBuf) -> Self { Self { http, kept, visitor: tokio::sync::Mutex::new(None), renewed: Mutex::default(), away: Mutex::default() } }

    fn away(&self) -> std::sync::MutexGuard<'_, Away> { self.away.lock().unwrap_or_else(PoisonError::into_inner) }

    /// YouTube doesn't answer this address for now.
    pub fn turned_away(&self) -> bool { self.away().until.is_some_and(|t| t > Instant::now()) }

    fn hushed(&self) -> bool { self.away().last.is_some_and(|t| t.elapsed() < HUSH) }

    fn sent_away(&self) {
        let mut a = self.away();
        a.last = Some(Instant::now());
        // (questions asked together are turned away together: that is once)
        if a.until.is_some_and(|t| t > Instant::now()) { return; }
        let minutes = AWAY[a.times.min(AWAY.len() - 1)];
        a.times += 1;
        a.until = Some(Instant::now() + Duration::from_secs(minutes * 60));
        log!("[youtube] too many questions from this address, it says: only what is clicked on is asked for {minutes} minutes");
    }

    async fn new_visitor(&self) -> Option<String> {
        static SAID: LazyLock<Regex> = LazyLock::new(|| Regex::new(r#""VISITOR_DATA":"([^"]{20,})""#).expect("a pattern"));
        let page = self.http.get(format!("{HOME}/?hl=en&gl=US&persist_gl=1&persist_hl=1")).header("User-Agent", BROWSER)
            .header("Accept-Language", "en").header("X-Browser-Channel", "stable").header("X-Browser-Year", "2026")
            .timeout(Duration::from_secs(15)).send().await;
        let mut id = None;
        if let Ok(r) = page && let Ok(t) = r.text().await { id = SAID.captures(&t).map(|m| m[1].to_owned()); }
        if id.is_none() {
            let body = json!({ "context": { "client": { "clientName": "WEB", "clientVersion": VERSION, "hl": "en", "gl": "US" } } });
            let r = self.http.post(format!("{HOME}/youtubei/v1/visitor_id?prettyPrint=false")).header("User-Agent", BROWSER)
                .header("Content-Type", "application/json").body(body.to_string()).timeout(Duration::from_secs(15)).send().await.ok()?;
            id = serde_json::from_slice::<Value>(&r.bytes().await.ok()?).ok()?["responseContext"]["visitorData"].as_str().map(str::to_owned);
        }
        if let Some(id) = &id {
            let new = self.kept.with_extension("new");
            if tokio::fs::write(&new, json!({ "visitorData": id, "at": now() }).to_string()).await.is_ok() {
                let _ = tokio::fs::rename(&new, &self.kept).await;
            }
        }
        id
    }

    /// The identity in use. One question at a time gets a new one, the others wait for it.
    pub async fn visitor(&self) -> Option<String> {
        let mut v = self.visitor.lock().await;
        if let Some(v) = v.as_ref() && v.until > Instant::now() { return v.id.clone(); }
        if v.is_none()
            && let Ok(b) = tokio::fs::read(&self.kept).await
            && let Ok(j) = serde_json::from_slice::<Value>(&b)
            && let (Some(id), Some(at)) = (j["visitorData"].as_str(), j["at"].as_i64())
            && let Some(left) = u64::try_from(now() - at).ok().and_then(|age| serves(id).checked_sub(age)).filter(|l| *l > 0)
        {
            *v = Some(Visitor { id: Some(id.to_owned()), until: Instant::now() + Duration::from_secs(left) });
            return Some(id.to_owned());
        }
        let new = self.new_visitor().await;
        // (without a new one: the old one, or none, for ten minutes)
        let good = new.as_deref().map_or(600, serves);
        let id = new.or_else(|| v.take()?.id);
        *v = Some(Visitor { id: id.clone(), until: Instant::now() + Duration::from_secs(good) });
        id
    }

    /// A new identity for one YouTube has walled. At most twice in six hours: a walled network can't go round in circles.
    pub async fn renew(&self) -> bool {
        let often = || {
            let mut r = self.renewed.lock().unwrap_or_else(PoisonError::into_inner);
            r.retain(|t| t.elapsed() < Duration::from_secs(6 * 3600));
            r.len() >= 2
        };
        let mut v = self.visitor.lock().await;
        if often() { return false; }
        let Some(id) = self.new_visitor().await else { return false };
        self.renewed.lock().unwrap_or_else(PoisonError::into_inner).push(Instant::now());
        *v = Some(Visitor { until: Instant::now() + Duration::from_secs(serves(&id)), id: Some(id) });
        true
    }

    pub async fn call(&self, what: &str, body: Value, at: &Place) -> Got<Value> { self.call_as(what, body, at, &WEB).await }

    /// One question. `body`: what is asked beside who asks; an empty (null) entry isn't sent.
    pub async fn call_as(&self, what: &str, body: Value, at: &Place, who: &Client) -> Got<Value> {
        // (videos are often still given when lists and searches aren't)
        let video = what == "player";
        if !video && self.hushed() { return Err(Trouble { kind: Kind::Refused, ..Trouble::new(502, "YouTube answered 429") }); }
        let visitor = self.visitor().await;
        let mut client = json!({ "clientName": who.name, "clientVersion": who.version, "hl": at.hl, "gl": region(&at.gl), "userAgent": who.agent });
        for (k, v) in who.device { client[*k] = (*v).into(); }
        if let Some(n) = who.sdk { client["androidSdkVersion"] = n.into(); }
        if let Some(v) = &visitor { client["visitorData"] = v.clone().into(); }
        let mut all = Map::new();
        all.insert("context".into(), json!({ "client": client }));
        if let Value::Object(o) = body { all.extend(o.into_iter().filter(|(_, v)| !v.is_null())); }
        let all = Value::Object(all).to_string();
        let home = if [REMIX.id, MUSIC_APP.id].contains(&who.id) { MUSIC } else { HOME };
        for tried in 0..3 {
            let mut r = self.http.post(format!("{home}/youtubei/v1/{what}?prettyPrint=false")).timeout(Duration::from_secs(20))
                .header("Content-Type", "application/json").header("User-Agent", who.agent).header("X-YouTube-Client-Name", who.id.to_string())
                .header("X-YouTube-Client-Version", who.version).header("Origin", home).header("Referer", format!("{home}/")).header("Accept-Language", &at.hl);
            if let Some(v) = &visitor { r = r.header("X-Goog-Visitor-Id", v); }
            let r = match r.body(all.clone()).send().await {
                Ok(r) => r,
                Err(_) if tried < 2 => { pause(500 * (tried + 1), 1000 * (tried + 1)).await; continue; }
                Err(e) => return Err(Trouble::new(502, format!("No connection to YouTube ({})", e.without_url()))),
            };
            let (status, url) = (r.status().as_u16(), r.url().to_string());
            let wait = r.headers().get("Retry-After").and_then(|v| v.to_str().ok()?.trim().parse::<u64>().ok());
            let b = r.bytes().await;
            if is_sorry(status, &url, b.as_deref().unwrap_or_default()) {
                self.sent_away();
                return Err(Trouble { kind: Kind::Refused, ..Trouble::new(502, "YouTube answered 429") });
            }
            match status {
                200..=299 => {}
                // (asked to come back later than anyone waits: no more now)
                429 | 503 if tried < 2 && wait.is_none_or(|s| s <= 10) => {
                    let first = wait.map_or(if tried == 0 { 1000 } else { 3000 }, |s| (s * 1000).max(500));
                    pause(first, first * 2).await;
                    continue;
                }
                // a hiccup that a second try usually gets past
                500 | 502 | 504 if tried < 1 => { pause(400, 800).await; continue; }
                400 | 404 => return Err(Trouble::gone("YouTube didn't find that")),
                n => {
                    if n == 429 { self.sent_away(); }
                    return Err(Trouble { kind: if matches!(n, 403 | 429) { Kind::Refused } else { Kind::Plain }, ..Trouble::new(502, format!("YouTube answered {n}")) });
                }
            }
            // an answer cut off on the way is asked for once more
            if let Ok(b) = b && let Ok(j) = serde_json::from_slice(&b) {
                if !video { *self.away() = Away::default(); }
                return Ok(j);
            }
        }
        Err(Trouble::new(502, "YouTube sent something that isn't JSON"))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn an_address_that_asks_too_much() {
        assert!(is_sorry(200, "https://www.google.com/sorry/index?continue=x", b""));
        assert!(is_sorry(429, "https://www.youtube.com/youtubei/v1/next", b"<html>Our systems have detected Unusual Traffic from"));
        assert!(!is_sorry(429, "https://www.youtube.com/youtubei/v1/next", b"{\"error\":{}}"));
        assert!(is_sorry(403, "https://www.youtube.com/youtubei/v1/search", b"<html><head><title>Sorry...</title>"));
        // (a video about it)
        assert!(!is_sorry(200, "https://www.youtube.com/youtubei/v1/next", b"unusual traffic") && !is_sorry(403, "https://evilgoogle.com/sorry/", b""));
        let ask = Ask::new(reqwest::Client::new(), PathBuf::new());
        assert!(!ask.turned_away());
        ask.sent_away();
        ask.sent_away();
        assert!(ask.turned_away() && ask.hushed() && ask.away().times == 1);
    }

    #[test]
    fn only_regions_youtube_knows() {
        assert_eq!((region("kr").as_str(), region("MM").as_str(), region("").as_str(), region("A Z").as_str()), ("KR", "US", "US", "US"));
    }
}
