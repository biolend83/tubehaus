//! YouTube on a TV: it serves what the other programs are told isn't available (some made for kids, some labels' music
//! videos), but its addresses come locked. Two of their parts are puzzles set by YouTube's player script, which changes
//! every week or two; yt-dlp's solver (server/ejs) works them out from the script itself, in QuickJS.
use std::collections::{BTreeSet, HashMap};
use std::path::{Path, PathBuf};
use std::sync::LazyLock;
use std::time::{Duration, Instant};

use regex::Regex;
use rquickjs::{CatchResultExt, Context, Runtime};
use serde_json::{Value, json};

use super::ask::{Ask, BROWSER, Client, Place};
use super::tree::{all, list, num, str};
use crate::library::write;
use crate::pipe::arg;

pub const TV: Client = Client {
    name: "TVHTML5", version: "5.20260707", id: 7,
    agent: "Mozilla/5.0 (SMART-TV; Linux; Tizen 2.4.0) AppleWebKit/538.1 (KHTML, like Gecko) Version/2.4.0 TV Safari/538.1",
    device: &[("deviceMake", "Samsung"), ("deviceModel", "SmartTV"), ("osName", "Tizen"), ("osVersion", "2.4.0")], sdk: None,
};

/// Whether there is a newer player script is looked up this often.
const LOOK: Duration = Duration::from_secs(6 * 3600);
/// The TV's own script, else the web page's (which the solver often can't read).
const SCRIPTS: [&str; 2] = ["tv-player-ias.vflset/tv-player-ias.js", "player_ias.vflset/en_US/base.js"];
/// An ad at the start keeps the addresses shut; at most this long.
const AD: Duration = Duration::from_secs(8);

/// A player script the solver has read, and the number YouTube knows it by.
#[derive(Clone)]
struct Player { id: String, number: u64, at: Instant }

pub struct Tv { files: PathBuf, folder: PathBuf, http: reqwest::Client, player: tokio::sync::Mutex<Option<Player>> }

/// The parts of a locked address: the address itself, the name its signature goes by, and the signature's puzzle.
#[derive(Debug, PartialEq, Eq)]
struct Locked { url: String, name: String, puzzle: Option<String> }

impl Locked {
    fn read(f: &Value) -> Option<Self> {
        if let Some(u) = f["url"].as_str() { return Some(Self { url: u.to_owned(), name: String::new(), puzzle: None }); }
        let q: HashMap<String, String> = url::form_urlencoded::parse(str(&f["signatureCipher"]).as_bytes()).into_owned().collect();
        Some(Self { url: q.get("url")?.clone(), name: q.get("sp").cloned().unwrap_or_else(|| "signature".into()), puzzle: q.get("s").cloned() })
    }

    /// The address with its puzzles' answers. None: one of them wasn't answered.
    fn open(&self, n: &HashMap<String, String>, signatures: &HashMap<String, String>) -> Option<String> {
        let mut u = url::Url::parse(&self.url).ok()?;
        let mut all: Vec<(String, String)> = u.query_pairs().into_owned().collect();
        for (k, v) in &mut all { if k == "n" { *v = n.get(v)?.clone(); } }
        if let Some(p) = &self.puzzle { all.push((self.name.clone(), signatures.get(p)?.clone())); }
        u.query_pairs_mut().clear().extend_pairs(all);
        Some(u.into())
    }
}

/// Runs the solver on `input` (its own questions, as JSON; `script`: the player's, put in at `at`), and gives what it says.
/// On a thread of its own: reading a script goes deep.
async fn solve(files: &Path, mut input: Value, at: &'static str, script: String) -> Result<Value, String> {
    let solver = crate::token::solver(files).map_err(|e| e.to_string())?;
    let (tell, said) = tokio::sync::oneshot::channel();
    let work = move || -> Result<Value, String> {
        input[at] = script.into();
        let rt = Runtime::new().map_err(|e| e.to_string())?;
        rt.set_memory_limit(1 << 30);
        rt.set_max_stack_size(200 << 20);
        let ctx = Context::full(&rt).map_err(|e| e.to_string())?;
        ctx.with(|ctx| {
            ctx.eval::<(), _>(solver).catch(&ctx).map_err(|e| e.to_string())?;
            ctx.globals().set("__input", input.to_string()).map_err(|e| e.to_string())?;
            let out: String = ctx.eval("JSON.stringify((typeof jsc==='object'&&jsc.default?jsc.default:jsc)(JSON.parse(__input)))").catch(&ctx).map_err(|e| e.to_string())?;
            serde_json::from_str(&out).map_err(|e| e.to_string())
        })
    };
    std::thread::Builder::new().name("solver".into()).stack_size(256 << 20).spawn(move || { let _ = tell.send(work()); }).map_err(|e| e.to_string())?;
    match tokio::time::timeout(Duration::from_secs(90), said).await {
        Ok(Ok(r)) => r,
        _ => Err("the solver took too long".into()),
    }
}

/// How long an ad at the start keeps the addresses shut: about 0.8 of the time until it can be skipped.
fn ad(answer: &Value) -> Duration {
    list(&answer["adPlacements"]).iter().map(|p| &p["adPlacementRenderer"])
        .filter(|r| r["config"]["adPlacementConfig"]["kind"] == "AD_PLACEMENT_KIND_START")
        .map(|r| num(&r["renderer"]["instreamVideoAdRenderer"]["skipOffsetMilliseconds"]).filter(|n| *n > 0).map_or(AD, |n| Duration::from_millis(n as u64 * 4 / 5).min(AD)))
        .max().unwrap_or_default()
}

impl Tv {
    pub fn new(files: PathBuf, folder: PathBuf, http: reqwest::Client) -> Self { Self { files, folder, http, player: tokio::sync::Mutex::new(None) } }

    async fn get(&self, at: &str) -> Result<String, String> {
        let r = self.http.get(at).header("User-Agent", BROWSER).timeout(Duration::from_secs(30)).send().await.map_err(|e| e.without_url().to_string())?;
        if !r.status().is_success() { return Err(format!("answered {}", r.status().as_u16())); }
        r.text().await.map_err(|e| e.without_url().to_string())
    }

    fn read_script(&self, id: &str) -> PathBuf { self.folder.join(format!("{id}.js")) }

    /// Reads player script `id`, unless it is here from another time.
    async fn learn(&self, id: &str) -> Result<u64, String> {
        static NUMBER: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"signatureTimestamp[=:](\d{5})").expect("a pattern"));
        let (read, number) = (self.read_script(id), self.folder.join(format!("{id}.txt")));
        if let Ok(n) = tokio::fs::read_to_string(&number).await && let Ok(n) = n.trim().parse() && read.is_file() { return Ok(n); }
        let mut why = String::new();
        for script in SCRIPTS {
            let learned = async {
                let js = self.get(&format!("https://www.youtube.com/s/player/{id}/{script}")).await?;
                let n: u64 = NUMBER.captures(&js).and_then(|m| m[1].parse().ok()).ok_or("no number in it")?;
                let out = solve(&self.files, json!({ "type": "player", "requests": [], "output_preprocessed": true }), "player", js).await?;
                let done = out["preprocessed_player"].as_str().ok_or("the solver couldn't read it")?;
                Ok::<_, String>((n, done.to_owned()))
            };
            match learned.await {
                Ok((n, js)) => {
                    // (only the newest is kept)
                    if let Ok(old) = std::fs::read_dir(&self.folder) { for f in old.flatten() { let _ = std::fs::remove_file(f.path()); } }
                    write(&read, js.as_bytes()).and_then(|()| write(&number, n.to_string().as_bytes())).map_err(|e| e.to_string())?;
                    return Ok(n);
                }
                Err(e) => why = e,
            }
        }
        Err(why)
    }

    /// The player script in use.
    async fn player(&self) -> Result<Player, String> {
        static ID: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"player\\?/([0-9a-f]{8})").expect("a pattern"));
        let mut known = self.player.lock().await;
        if let Some(p) = known.as_ref().filter(|p| p.at.elapsed() < LOOK) { return Ok(p.clone()); }
        let new = async {
            let page = self.get("https://www.youtube.com/iframe_api").await?;
            let id = ID.captures(&page).ok_or("no player named")?[1].to_owned();
            Ok::<_, String>(Player { number: self.learn(&id).await?, id, at: Instant::now() })
        };
        match new.await {
            Ok(p) => { *known = Some(p.clone()); Ok(p) }
            // the one before still opens what was made for it
            Err(e) => match known.as_mut() { Some(p) => { p.at = Instant::now(); Ok(p.clone()) } None => Err(e) },
        }
    }

    /// Opens every address in a player answer; the ones that can't be are left without.
    async fn open(&self, answer: &mut Value, player: &Player) -> Result<(), String> {
        let formats = |a: &Value| ["adaptiveFormats", "formats"].map(|k| list(&a["streamingData"][k]).iter().map(Locked::read).collect::<Vec<_>>());
        let locked = formats(answer);
        let each = || locked.iter().flatten().flatten();
        let ns: BTreeSet<String> = each().filter_map(|l| arg(&l.url, "n")).collect();
        let signatures: BTreeSet<String> = each().filter_map(|l| l.puzzle.clone()).collect();
        let asked: Vec<Value> = [("n", ns), ("sig", signatures)].into_iter().map(|(k, c)| json!({ "type": k, "challenges": c })).collect();
        let script = tokio::fs::read_to_string(self.read_script(&player.id)).await.map_err(|e| e.to_string())?;
        let out = solve(&self.files, json!({ "type": "preprocessed", "requests": asked }), "preprocessed_player", script).await?;
        let said = |i: usize| -> HashMap<String, String> { out["responses"][i]["data"].as_object().into_iter().flatten().filter_map(|(k, v)| Some((k.clone(), v.as_str()?.to_owned()))).collect() };
        let (n, signatures) = (said(0), said(1));
        for (k, of) in ["adaptiveFormats", "formats"].into_iter().zip(&locked) {
            for (f, l) in answer["streamingData"][k].as_array_mut().into_iter().flatten().zip(of) {
                let Some(f) = f.as_object_mut() else { continue };
                f.shift_remove("signatureCipher");
                match l.as_ref().and_then(|l| l.open(&n, &signatures)) { Some(u) => { f.insert("url".into(), u.into()); } None => { f.shift_remove("url"); } }
            }
        }
        Ok(())
    }

    /// Until the ad at the start would be over; often the addresses open sooner than that.
    async fn wait(&self, answer: &Value, answered: Instant) {
        let long = ad(answer);
        let Some(url) = all(&answer["streamingData"]["adaptiveFormats"], "url").into_iter().find_map(Value::as_str) else { return };
        while answered.elapsed() < long {
            let r = self.http.get(format!("{url}&range=0-0")).header("User-Agent", TV.agent).timeout(Duration::from_secs(5)).send().await;
            if r.is_ok_and(|r| r.status().is_success()) { return; }
            tokio::time::sleep(Duration::from_millis(500)).await;
        }
    }

    /// The TV's answer for a video, its addresses open.
    pub async fn answer(&self, ask: &Ask, id: &str, at: &Place) -> Result<Value, String> {
        let player = self.player().await?;
        let body = json!({
            "videoId": id, "contentCheckOk": true, "racyCheckOk": true,
            "playbackContext": { "contentPlaybackContext": { "signatureTimestamp": player.number } },
        });
        let mut a = ask.call_as("player", body, at, &TV).await.map_err(|t| t.says)?;
        let answered = Instant::now();
        if a["playabilityStatus"]["status"] != "OK" { return Err(super::players::why(&a)); }
        self.open(&mut a, &player).await?;
        self.wait(&a, answered).await;
        Ok(a)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn an_address_is_opened_with_both_answers() {
        let l = Locked::read(&json!({ "signatureCipher": "s=AB&sp=sig&url=https%3A%2F%2Fx.googlevideo.com%2Fvideoplayback%3Fn%3Dold%26id%3D1" })).unwrap();
        let of = |k: &str, v: &str| HashMap::from([(k.to_owned(), v.to_owned())]);
        assert_eq!(l.open(&of("old", "new"), &of("AB", "BA")).as_deref(), Some("https://x.googlevideo.com/videoplayback?n=new&id=1&sig=BA"));
        assert_eq!(l.open(&of("other", "new"), &of("AB", "BA")), None);
        assert_eq!(l.open(&of("old", "new"), &HashMap::new()), None);
        assert_eq!(Locked::read(&json!({ "url": "https://x/" })).unwrap().puzzle, None);
        assert_eq!(Locked::read(&json!({})), None);
    }

    #[test]
    fn an_ad_at_the_start() {
        let of = |kind: &str, skip: Value| ad(&json!({ "adPlacements": [{ "adPlacementRenderer": {
            "config": { "adPlacementConfig": { "kind": kind } }, "renderer": { "instreamVideoAdRenderer": { "skipOffsetMilliseconds": skip } } } }] })).as_millis();
        assert_eq!((of("AD_PLACEMENT_KIND_START", json!(5000)), of("AD_PLACEMENT_KIND_START", Value::Null), of("AD_PLACEMENT_KIND_END", json!(5000))), (4000, 8000, 0));
    }
}
