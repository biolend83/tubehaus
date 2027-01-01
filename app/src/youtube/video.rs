//! A video: its streams, what is written about it, and what comes next to it.
use std::collections::HashMap;
use std::future::Future;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use std::time::{Duration, Instant};

use bytes::Bytes;
use futures_util::future::{BoxFuture, FutureExt, Shared};
use serde_json::{Value, json};

use super::ask::{Ask, BROWSER, Client, Got, Kind, Place, Trouble};
use super::beside::{heat, music};
use super::cache::Cache;
use super::captions::{self, Caption};
use super::dash;
use super::formats::{formats, loudness, sound, storyboards};
use super::items::{html, pictures};
use super::lists::{Lists, related};
use super::players::{KIDS, PLAYERS, VR, aged, code, gone, plays, shut, walled, why};
use super::tree::{empty, escape, faces_of, first, list, num, str, txt};
use super::tv::{TV, Tv};
use super::words::{ago, count, now, when};
use crate::deliver::Deliver;
use crate::log::log;
use crate::pipe::{Addresses, Pipe, arg, file, same};

/// An answer younger than this is given as it is; an older one is given too, while YouTube is asked again; and from the
/// two together on it no longer holds, for its addresses do for only six hours.
const FRESH: Duration = Duration::from_secs(900);
const STALE: Duration = Duration::from_secs(6300);
/// What was asked of YouTube for the quick answer serves the whole one, which the page asks for right after it.
const SHARED: Duration = Duration::from_secs(30);
/// A video whose plain streams were cut off is had another way for this long.
const CUT: Duration = Duration::from_secs(6 * 3600);
/// New addresses are looked up for a video this often within that time, and waited for this long: the player gives up soon
/// after.
const LOOKED: (u32, Duration) = (3, Duration::from_secs(600));
const LOOK: Duration = Duration::from_secs(9);
/// Behind YouTube's bot wall the same refusal is told again for this long instead of asking.
const REFUSED: Duration = Duration::from_secs(90);
const HEAT: Duration = Duration::from_secs(6 * 3600);
const NO_HEAT: Duration = Duration::from_secs(600);
/// Videos remembered.
const MANY: usize = 200;

/// Something asked for once, for everyone who wants it; it goes on when they no longer do.
type Later<T> = Shared<BoxFuture<'static, T>>;

fn later<T: Clone + Send + Sync + 'static>(ask: impl Future<Output = T> + Send + 'static, else_: T) -> Later<T> {
    let going = tokio::spawn(ask);
    async move { going.await.unwrap_or(else_) }.boxed().shared()
}

/// A player answer with streams, and who gave it.
struct Played { answer: Value, by: &'static str }

/// The questions about a video, asked at the same time: its streams, the web player's details, and the watch page.
#[derive(Clone)]
struct Asking { at: Instant, played: Later<Got<Arc<Played>>>, web: Later<Arc<Value>>, next: Later<Arc<Value>> }

/// What the player needs of a video beside its answer.
pub struct Held {
    at: Instant,
    adaptive: Vec<Value>,
    /// the ones with picture and sound together
    whole: Vec<Value>,
    seconds: i64,
    ended: bool,
    pub captions: Vec<Caption>,
    dash: tokio::sync::OnceCell<String>,
}

/// YouTube's "confirm you're not a bot" for everyone who asks: until when it is taken to stand, and how often it was met.
#[derive(Default)]
struct Wall { until: Option<Instant>, times: u32, refused: HashMap<String, (Instant, Value)> }

/// A video whose addresses were refused: how often they were looked up again, and since when that is counted; how often its
/// streams were cut off, and when last.
struct Lost { looked: u32, since: Instant, cut: u32, at: Instant }

pub struct Videos {
    lists: Arc<Lists>,
    deliver: Arc<Deliver>,
    pipe: Arc<Pipe>,
    tv: Tv,
    kept: Arc<Cache>,
    heat: Arc<Cache>,
    asking: Mutex<HashMap<(String, Place), Asking>>,
    held: Mutex<HashMap<String, Arc<Held>>>,
    wall: Mutex<Wall>,
    lost: Mutex<HashMap<String, Lost>>,
    /// one look-up at a time: picture and sound are refused together
    anew: tokio::sync::Mutex<()>,
    /// a stream's own name (id= in its address), and the video it is of
    streams: Mutex<HashMap<String, (Instant, String)>>,
    warming: AtomicU64,
}

fn open<T>(m: &Mutex<T>) -> MutexGuard<'_, T> { m.lock().unwrap_or_else(PoisonError::into_inner) }

/// Makes room: the oldest go, beyond `most`.
fn trim<K: Clone + Eq + std::hash::Hash, V>(m: &mut HashMap<K, V>, most: usize, at: impl Fn(&V) -> Instant) {
    while m.len() > most {
        let Some(k) = m.iter().min_by_key(|(_, v)| at(v)).map(|(k, _)| k.clone()) else { return };
        m.remove(&k);
    }
}

fn key(id: &str, at: &Place, quick: bool) -> String { format!("{id} {} {} {quick}", at.hl, at.gl) }

fn is_live(web: &Value) -> bool { web["videoDetails"]["isLive"] == true || !web["playabilityStatus"]["liveStreamability"].is_null() }

/// A video's answer, from what the player, the web player and the watch page (Null: not here yet) said.
fn answer(id: &str, played: &Played, web: &Value, next: &Value, captions: &[Caption]) -> Value {
    let (d, v) = (&played.answer, &played.answer["videoDetails"]);
    let about = &web["microformat"]["playerMicroformatRenderer"];
    let watch = &next["contents"]["twoColumnWatchNextResults"];
    let (head, below, owner) = (first(watch, "videoPrimaryInfoRenderer"), first(watch, "videoSecondaryInfoRenderer"), first(watch, "videoOwnerRenderer"));
    let said_when = [&head["relativeDateText"], &head["dateText"]].into_iter().map(txt).find(|t| !t.is_empty()).unwrap_or_default();
    let published = ["publishDate", "uploadDate"].iter().find_map(|k| when(str(&about[*k]))).unwrap_or_else(|| ago(&said_when));
    let likes = num(&about["likeCount"]).unwrap_or_else(|| {
        let button = first(watch, "likeButtonViewModel");
        ["accessibilityText", "title"].iter().map(|k| txt(first(button, k))).find(|t| !t.is_empty()).and_then(|t| count(&t)).unwrap_or(0)
    });
    let live = v["isLive"] == true;
    // the player counts every view since a stream began; the watch page has who is watching now (0: not known yet)
    let seen = num(&head["viewCount"]["videoViewCountRenderer"]["originalViewCount"]);
    let views = if live { seen } else { num(&v["viewCount"]).or(seen) }.unwrap_or(0);
    let about_it = [&v["shortDescription"], &about["description"], &below["attributedDescription"]["content"]].into_iter().map(txt).find(|t| !t.is_empty()).unwrap_or_default();
    // the watch page's title is in the asked language, the player's as it was uploaded
    let title = [&head["title"], &v["title"]].into_iter().map(txt).find(|t| !t.is_empty()).unwrap_or_default();
    let author = [&v["author"], &owner["title"]].into_iter().map(txt).find(|t| !t.is_empty()).unwrap_or_default();
    // (a video nobody plays has only its watch page)
    let author_id = [str(&v["channelId"]), str(first(owner, "browseId"))].into_iter().find(|t| !t.is_empty()).unwrap_or_default();
    let or_none = |v: &Value| if v.is_array() { v.clone() } else { json!([]) };
    let (mut vids, lists, more) = related(&watch["secondaryResults"]["secondaryResults"]);
    vids.truncate(20);
    let mut out = json!({
        "type": "video", "title": title, "videoId": id, "aiMade": false, "videoThumbnails": pictures(id),
        "storyboards": storyboards(str(&d["storyboards"]["playerStoryboardSpecRenderer"]["spec"]), id),
        "description": about_it, "descriptionHtml": html(&below["attributedDescription"]).filter(|h| !h.is_empty()).unwrap_or_else(|| escape(&about_it)),
        "published": published, "publishedText": said_when, "keywords": or_none(&v["keywords"]), "viewCount": views, "likeCount": likes, "dislikeCount": 0,
        "paid": false, "premium": false, "isFamilyFriendly": about["isFamilySafe"].as_bool().unwrap_or(true),
        "allowedRegions": or_none(&about["availableCountries"]), "genre": str(&about["category"]), "genreUrl": null,
        "author": author, "authorId": author_id, "authorUrl": format!("/channel/{author_id}"),
        "authorVerified": owner["badges"].to_string().contains("VERIFIED"), "authorThumbnails": faces_of(&owner["thumbnail"]),
        "subCountText": subscribers(&txt(&owner["subscriberCountText"])),
        "lengthSeconds": num(&v["lengthSeconds"]).unwrap_or(0), "allowRatings": v["allowRatings"].as_bool().unwrap_or(true), "rating": 0,
        "isListed": about["isUnlisted"] != true, "liveNow": live, "isPostLiveDvr": v["isPostLiveDvr"] == true, "latencyClass": v["latencyClass"],
        "loudnessDb": loudness(&[d, web]), "isUpcoming": v["isUpcoming"] == true, "dashUrl": format!("/api/manifest/dash/id/{id}"),
        "adaptiveFormats": formats(&d["streamingData"]["adaptiveFormats"]), "formatStreams": formats(&d["streamingData"]["formats"]),
        "captions": captions.iter().map(|c| c.said(id)).collect::<Vec<_>>(),
        "recommendedVideos": vids, "recommendedLists": lists, "client": played.by,
    });
    if live { out["hlsUrl"] = format!("/api/p/live/{id}.m3u8").into(); }
    if let Some(t) = more { out["relatedContinuation"] = t.into(); }
    let songs = music(next);
    if !songs.is_empty() { out["music"] = songs.into(); }
    // the chat beside it (or its replay), asked for with this
    let chat = &watch["conversationBar"]["liveChatRenderer"];
    let token = first(&chat["continuations"][0], "continuation");
    if !str(token).is_empty() {
        out["chatToken"] = token.clone();
        out["chatReplay"] = (chat["isReplay"] == true).into();
    }
    if v["isUpcoming"] == true && let Some(t) = when(str(&about["liveBroadcastDetails"]["startTimestamp"])) { out["premiereTimestamp"] = t.into(); }
    out
}

/// "1.2M subscribers" without the word.
fn subscribers(text: &str) -> String {
    static WORD: std::sync::LazyLock<regex::Regex> = std::sync::LazyLock::new(|| regex::Regex::new(r"(?i)\s*(subscribers?|구독자|명)\s*").expect("a pattern"));
    WORD.replace_all(text, "").trim().to_owned()
}

impl Videos {
    pub fn new(lists: Arc<Lists>, deliver: Arc<Deliver>, pipe: Arc<Pipe>, tv: Tv) -> Arc<Self> {
        Arc::new(Self {
            lists, deliver, pipe, tv, kept: Cache::new(96 << 20, STALE), heat: Cache::new(6 << 20, Duration::from_secs(7 * 86_400)),
            asking: Mutex::default(), held: Mutex::default(), wall: Mutex::default(), lost: Mutex::default(), anew: tokio::sync::Mutex::new(()), streams: Mutex::default(), warming: AtomicU64::new(0),
        })
    }

    fn ask(&self) -> &Ask { &self.lists.ask }

    /// While YouTube asks everyone to sign in, nothing is asked for that nobody has clicked on: that keeps the wall up.
    fn at_wall(&self) -> bool { self.ask().turned_away() || open(&self.wall).until.is_some_and(|t| t > Instant::now()) }

    fn is_cut(&self, id: &str) -> bool { open(&self.lost).get(id).is_some_and(|l| l.cut > 1 && l.at.elapsed() < CUT) }

    // ------------------------------------------------------------------ who plays it

    async fn player(&self, id: &str, who: &Client, at: &Place) -> Got<Value> {
        self.ask().call_as("player", json!({ "videoId": id, "contentCheckOk": true, "racyCheckOk": true }), at, who).await
    }

    /// The first with plain addresses, else what is said instead of them.
    async fn plain(&self, id: &str) -> Got<Result<Played, Value>> {
        let anywhere = Place { hl: "en".into(), gl: "US".into() };
        if let Some((at, d)) = open(&self.wall).refused.get(id) && at.elapsed() < REFUSED { return Ok(Err(d.clone())); }
        let mut said: Option<Value> = None;
        for again in [!self.at_wall(), false] {
            let (mut all_walled, mut refused) = (true, 0);
            for who in &PLAYERS {
                let d = match self.player(id, who, &anywhere).await {
                    Ok(d) => d,
                    Err(t) if t.status == 404 => return Err(t),
                    Err(t) => {
                        let away = t.kind == Kind::Refused && self.ask().turned_away();
                        if t.kind == Kind::Refused { refused += 1 } else { all_walled = false }
                        said.get_or_insert_with(|| json!({ "playabilityStatus": { "status": "FAILED", "reason": t.says } }));
                        // (the others would be told the same)
                        if away { break; }
                        continue;
                    }
                };
                // now and then the answer is about another video
                let of = str(&d["videoDetails"]["videoId"]);
                if !of.is_empty() && of != id { continue; }
                if plays(&d) {
                    let mut w = open(&self.wall);
                    (w.until, w.times) = (None, 0);
                    w.refused.remove(id);
                    return Ok(Ok(Played { answer: d, by: who.name }));
                }
                if gone(&d) { return Ok(Err(d)); }
                let wall = walled(&d);
                all_walled &= wall;
                // (what is said about the video tells more than the wall)
                if said.as_ref().is_none_or(|s| !wall && walled(s)) { said = Some(d); }
            }
            // the wall goes with the identity: once more with a new one. (Refused as an address, that changes nothing.)
            if !all_walled || refused == PLAYERS.len() || !again || self.ask().turned_away() || !self.ask().renew().await { break; }
        }
        let d = said.unwrap_or_default();
        if walled(&d) {
            let mut w = open(&self.wall);
            w.until = Some(Instant::now() + Duration::from_secs(60 << w.times.min(5)).min(Duration::from_secs(1800)));
            w.times += 1;
            w.refused.insert(id.to_owned(), (Instant::now(), d.clone()));
            trim(&mut w.refused, MANY, |r| r.0);
        }
        Ok(Err(d))
    }

    /// What YouTube's own web player gets, read by `deliver`.
    async fn sabr(&self, id: &str, at: &Place) -> Option<Played> {
        let d = match self.deliver.page(id, &at.hl, &at.gl, false).await {
            Ok(d) => d,
            Err(e) => { log!("[video] {id}: no page: {e}"); return None; }
        };
        (d["playabilityStatus"]["status"] == "OK" && !empty(&d["streamingData"]["adaptiveFormats"])).then_some(Played { answer: d, by: "WEB_SABR" })
    }

    /// Whoever plays it.
    async fn find(self: Arc<Self>, id: String, at: Place, web: Later<Arc<Value>>) -> Got<Arc<Played>> {
        let cut = self.is_cut(&id);
        if cut {
            let web = web.await;
            if !is_live(&web) && !aged(&web) && let Some(p) = self.sabr(&id, &at).await { return Ok(Arc::new(p)); }
        }
        let d = match self.plain(&id).await? { Ok(p) => return Ok(Arc::new(p)), Err(d) => d };
        if shut(&d) && let Ok(k) = self.player(&id, &KIDS, &at).await && plays(&k) { return Ok(Arc::new(Played { answer: k, by: KIDS.name })); }
        if !cut && !aged(&d) && let Some(p) = self.sabr(&id, &at).await { return Ok(Arc::new(p)); }
        // (what is for adults it isn't given either)
        if shut(&d) {
            match self.tv.answer(self.ask(), &id, &at).await {
                Ok(a) if plays(&a) => return Ok(Arc::new(Played { answer: a, by: TV.name })),
                Ok(_) => {}
                Err(e) => log!("[video] {id}: the TV's: {e}"),
            }
        }
        Err(Trouble::new(code(&d), why(&d)))
    }

    // ------------------------------------------------------------------ its answer

    fn asking(self: &Arc<Self>, id: &str, at: &Place) -> Asking {
        let mut all = open(&self.asking);
        all.retain(|_, a| a.at.elapsed() < SHARED);
        all.entry((id.to_owned(), at.clone())).or_insert_with(|| {
            let of = |what: &'static str, more: bool| {
                let (me, id, at) = (self.clone(), id.to_owned(), at.clone());
                let ask = async move {
                    let body = if more { json!({ "videoId": id, "contentCheckOk": true, "racyCheckOk": true }) } else { json!({ "videoId": id }) };
                    Arc::new(me.ask().call(what, body, &at).await.unwrap_or_default())
                };
                later(ask, Arc::default())
            };
            let web = of("player", true);
            let find = self.clone().find(id.to_owned(), at.clone(), web.clone());
            Asking { at: Instant::now(), played: later(find, Err(Trouble::new(500, "Something went wrong asking YouTube"))), next: of("next", false), web }
        }).clone()
    }

    async fn captions(&self, id: &str, played: &Played, web: &Value) -> Vec<Caption> {
        let of = |d: &Value| captions::read(&d["captions"]["playerCaptionsTracklistRenderer"]["captionTracks"]);
        let own = of(&played.answer);
        if !own.is_empty() || played.by != PLAYERS[1].name { return own; }
        // (YouTube Studio's answer leaves them out)
        let known = of(web);
        if known.is_empty() && !web.is_null() { return known; }
        let more = self.player(id, &VR, &Place { hl: "en".into(), gl: "US".into() }).await.map(|d| of(&d)).unwrap_or_default();
        if more.is_empty() { known } else { more }
    }

    /// `quick`: without waiting for the watch page, half a second more: no related videos and subscribers yet.
    async fn make(self: Arc<Self>, id: String, at: Place, quick: bool) -> Got<(Bytes, Duration)> {
        let asked = self.asking(&id, &at);
        let played = asked.played.clone().await?;
        let web = asked.web.clone().await;
        let next = if quick { asked.next.clone().now_or_never().unwrap_or_default() } else { asked.next.clone().await };
        if !next.is_null() { self.keep_heat(&id, &next); }
        let captions = self.captions(&id, &played, &web).await;
        let mut v = answer(&id, &played, &web, &next, &captions);
        if quick { v["partial"] = true.into(); }
        self.hold(&id, &v, captions, &played);
        let passing = v["liveNow"] == true || v["isUpcoming"] == true;
        if !quick && !passing { open(&self.asking).remove(&(id, at)); }
        Ok((Bytes::from(v.to_string()), if passing { Duration::ZERO } else { FRESH }))
    }

    /// What is known of a video that YouTube won't play here: its title, its channel, what comes next. None: nothing is.
    pub async fn about(self: &Arc<Self>, id: &str, at: &Place) -> Option<Bytes> {
        let asked = self.asking(id, at);
        let (web, next) = (asked.web.clone().await, asked.next.clone().await);
        if empty(first(&next, "videoPrimaryInfoRenderer")) { return None; }
        let none = Played { answer: json!({ "videoDetails": web["videoDetails"] }), by: "" };
        Some(Bytes::from(answer(id, &none, &web, &next, &[]).to_string()))
    }

    fn hold(&self, id: &str, v: &Value, captions: Vec<Caption>, played: &Played) {
        let adaptive = list(&v["adaptiveFormats"]).to_vec();
        if played.by != "WEB_SABR" {
            let mut s = open(&self.streams);
            for name in adaptive.iter().chain(list(&v["formatStreams"])).filter_map(|f| arg(str(&f["url"]), "id")) { s.insert(name, (Instant::now(), id.to_owned())); }
            trim(&mut s, 4 * MANY, |s| s.0);
        }
        let new = Held { at: Instant::now(), adaptive, whole: list(&v["formatStreams"]).to_vec(), seconds: num(&v["lengthSeconds"]).unwrap_or(0), ended: v["isPostLiveDvr"] == true, captions, dash: tokio::sync::OnceCell::new() };
        let mut all = open(&self.held);
        all.insert(id.to_owned(), Arc::new(new));
        trim(&mut all, MANY, |h| h.at);
    }

    /// The answer, and whether YouTube was asked for it just now.
    pub async fn answer(self: &Arc<Self>, id: &str, at: &Place, quick: bool) -> Got<(Bytes, bool)> {
        // the quick one is asked for when the whole one isn't at hand; when it is, that one
        if quick && let Some((b, _)) = self.kept.get(&key(id, at, false)) { return Ok((b, false)); }
        let key = key(id, at, quick);
        let fresh = self.kept.get(&key).is_none();
        let (me, id, at) = (self.clone(), id.to_owned(), at.clone());
        let b = self.kept.or_for(key, move || me.make(id, at, quick)).await?;
        Ok((b, fresh))
    }

    /// What the player needs of a video, looked up when it isn't known.
    pub async fn held(self: &Arc<Self>, id: &str) -> Got<Arc<Held>> {
        let known = || open(&self.held).get(id).filter(|h| h.at.elapsed() < FRESH + STALE).cloned();
        if let Some(h) = known() { return Ok(h); }
        self.kept.forget(|k| k.starts_with(id));
        self.answer(id, &Place { hl: "en".into(), gl: "US".into() }, false).await?;
        known().ok_or_else(|| Trouble::new(500, "Something went wrong asking YouTube"))
    }

    /// The address of one of its streams: its itag, and the id of its sound track ("": the video's own). A sound's evened-out
    /// copy only when there is no other.
    pub async fn stream(self: &Arc<Self>, id: &str, itag: &str, track: &str) -> Got<String> {
        let h = self.held(id).await?;
        let sounds = || h.adaptive.iter().chain(&h.whole).filter(|f| str(&f["itag"]) == itag).map(|f| (f, sound(f)));
        let of = |copy: bool| sounds().find(|(_, s)| s.copy == copy && if track.is_empty() { s.original } else { s.id == track });
        let found = of(false).or_else(|| of(true)).or_else(|| sounds().next().filter(|_| track.is_empty()));
        let no = if track.is_empty() { "That quality isn't there any more" } else { "That audio track isn't there any more" };
        found.map(|(f, _)| str(&f["url"]).to_owned()).filter(|u| !u.is_empty()).ok_or_else(|| Trouble::gone(no))
    }

    /// An address that no longer serves: the video is looked up again.
    pub fn forget(&self, id: &str) {
        self.kept.forget(|k| k.starts_with(id));
        open(&self.held).remove(id);
        open(&self.asking).retain(|(v, _), _| v != id);
    }

    pub async fn dash(self: &Arc<Self>, id: &str) -> Got<String> {
        let h = self.held(id).await?;
        let made = h.dash.get_or_try_init(|| dash::list(&self.pipe, &h.adaptive, h.seconds, h.ended)).await;
        made.cloned().map_err(|e| Trouble::new(502, format!("Couldn't make the stream list: {e}")))
    }

    /// A caption file, by its label or language.
    pub async fn caption(self: &Arc<Self>, id: &str, label: &str, lang: &str) -> Got<String> {
        let h = self.held(id).await?;
        let c = captions::pick(&h.captions, label, lang).ok_or_else(|| Trouble::gone("No such caption track"))?;
        let no = |e: String| Trouble::new(502, format!("No captions ({e})"));
        let at = c.file().ok_or_else(|| no("no address".into()))?;
        let b = if c.locked() {
            self.deliver.words(id, &at).await.map_err(no)?
        } else {
            let r = self.ask().http.get(at).header("User-Agent", BROWSER).timeout(Duration::from_secs(30)).send().await.map_err(|e| no(e.without_url().to_string()))?;
            if !r.status().is_success() { return Err(no(format!("YouTube answered {}", r.status().as_u16()))); }
            r.bytes().await.map_err(|e| no(e.without_url().to_string()))?
        };
        Ok(captions::clean(&String::from_utf8_lossy(&b)))
    }

    // ------------------------------------------------------------------ the most replayed parts

    /// An answer without them (behind a bot wall) doesn't take the place of one with them.
    fn keep_heat(&self, id: &str, next: &Value) -> Bytes {
        let h = heat(next);
        let none = empty(&h["heat"]);
        if none && let Some((old, _)) = self.heat.get(id) && !old.starts_with(b"{\"heat\":[]") {
            self.heat.put(id, old.clone(), NO_HEAT);
            return old;
        }
        let b = Bytes::from(h.to_string());
        self.heat.put(id, b.clone(), if none { NO_HEAT } else { HEAT });
        b
    }

    pub async fn heat(&self, id: &str) -> Bytes {
        let kept = self.heat.get(id);
        if let Some((b, false)) = kept { return b; }
        // on its way for the video's own answer?
        let going = open(&self.asking).iter().find(|((v, _), _)| v == id).map(|(_, a)| a.next.clone());
        let mut next = match going { Some(n) => n.await, None => Arc::default() };
        if next.is_null() {
            let r = self.ask().call("next", json!({ "videoId": id }), &Place { hl: "en".into(), gl: "US".into() }).await;
            next = Arc::new(r.unwrap_or_default());
        }
        if next.is_null() && let Some((old, _)) = kept { return old; }
        self.keep_heat(id, &next)
    }

    // ------------------------------------------------------------------ ahead, and when a stream is refused

    /// Looks up videos that are likely to be clicked next. A newer list takes the place of an older one.
    pub fn warm(self: &Arc<Self>, ids: Vec<String>, at: Place) {
        let mine = self.warming.fetch_add(1, Ordering::Relaxed) + 1;
        let me = self.clone();
        tokio::spawn(async move {
            for id in ids {
                if me.kept.get(&key(&id, &at, false)).is_some() { continue; }
                tokio::time::sleep(Duration::from_secs(1)).await;
                if me.warming.load(Ordering::Relaxed) != mine || me.at_wall() { return; }
                let _ = me.answer(&id, &at, false).await;
            }
        });
    }

    /// The video a stream's address is of.
    fn whose(&self, url: &str) -> Option<String> { open(&self.streams).get(&arg(url, "id")?).map(|x| x.1.clone()) }
}

impl Addresses for Videos {
    fn current(&self, url: &str) -> Option<String> {
        let (mine, id) = (file(url)?, self.whose(url)?);
        let held = open(&self.held).get(&id).cloned()?;
        held.adaptive.iter().chain(&held.whole).map(|f| str(&f["url"])).find(|u| file(u).is_some_and(|f| f == mine) && !same(u, url)).map(str::to_owned)
    }

    /// An address runs out after six hours, and holds only for the connection it was given to: a new one goes on where it
    /// stopped. A stream that is cut off on the way is so for the identity it was given to, mostly: once more with a new
    /// one, and if that is cut off too, the video is had another way from then on, which the player has to open anew.
    fn refused(self: Arc<Self>, url: &str, from: u64) -> BoxFuture<'static, Option<String>> {
        let url = url.to_owned();
        async move {
            let id = self.whose(&url)?;
            let _turn = self.anew.lock().await;
            // (looked up just now, for the sound of this picture)
            if let Some(u) = self.current(&url) { return Some(u); }
            let ran_out = arg(&url, "expire").and_then(|e| e.parse::<i64>().ok()).is_some_and(|e| e <= now() + 30);
            let cut_off = from > 0 && !ran_out;
            let (looked, cut) = {
                let (mut all, t) = (open(&self.lost), Instant::now());
                trim(&mut all, 4 * MANY, |l| l.since);
                let l = all.entry(id.clone()).or_insert(Lost { looked: 0, since: t, cut: 0, at: t });
                if l.since.elapsed() > LOOKED.1 { (l.looked, l.since) = (0, t); }
                l.looked += 1;
                if cut_off {
                    if l.at.elapsed() > CUT { l.cut = 0; }
                    (l.cut, l.at) = (l.cut + 1, t);
                }
                (l.looked, l.cut)
            };
            if cut_off {
                log!("[video] {id}: its stream was cut off at {from} ({cut})");
                if cut == 1 && !self.ask().renew().await && let Some(l) = open(&self.lost).get_mut(&id) { l.cut = 2; }
            }
            self.forget(&id);
            if looked > LOOKED.0 { return None; }
            tokio::time::timeout(LOOK, self.held(&id)).await.ok()?.ok()?;
            self.current(&url)
        }.boxed()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn played() -> Played {
        Played { by: "VISIONOS", answer: json!({
            "playabilityStatus": { "status": "OK" },
            "videoDetails": { "title": "Uploaded title", "author": "Someone", "channelId": "UCabcdefghijklmnopqrstuv", "lengthSeconds": "61", "viewCount": "1234", "shortDescription": "a < b", "keywords": ["x"] },
            "streamingData": { "adaptiveFormats": [{ "itag": 137, "url": "https://x/", "mimeType": "video/mp4; codecs=\"avc1\"" }] },
        }) }
    }

    fn web() -> Value {
        json!({ "microformat": { "playerMicroformatRenderer": { "publishDate": "2026-12-01T03:00:05-08:00", "likeCount": "77", "category": "Music", "isUnlisted": true } } })
    }

    #[test]
    fn a_quick_answer() {
        let v = answer("dQw4w9WgXcQ", &played(), &web(), &Value::Null, &[]);
        assert_eq!((str(&v["title"]), str(&v["genre"]), str(&v["descriptionHtml"])), ("Uploaded title", "Music", "a &lt; b"));
        assert_eq!([&v["published"], &v["likeCount"], &v["viewCount"], &v["lengthSeconds"]], [&json!(1_796_122_805), &json!(77), &json!(1234), &json!(61)]);
        assert_eq!((list(&v["adaptiveFormats"]).len(), &v["recommendedVideos"], &v["isListed"]), (1, &json!([]), &json!(false)));
        assert!(v["hlsUrl"].is_null() && v["music"].is_null() && v["chatToken"].is_null());
    }

    #[test]
    fn with_its_watch_page() {
        let next = json!({ "contents": { "twoColumnWatchNextResults": {
            "results": { "results": { "contents": [
                { "videoPrimaryInfoRenderer": { "title": { "runs": [{ "text": "번역된 제목" }] }, "relativeDateText": { "simpleText": "3 days ago" },
                    "viewCount": { "videoViewCountRenderer": { "originalViewCount": "42" } } } },
                { "videoSecondaryInfoRenderer": { "owner": { "videoOwnerRenderer": { "subscriberCountText": { "simpleText": "1.2M subscribers" } } } } },
            ] } },
            "conversationBar": { "liveChatRenderer": { "continuations": [{ "reloadContinuationData": { "continuation": "tok" } }], "isReplay": false } },
        } } });
        let mut p = played();
        p.answer["videoDetails"]["isLive"] = true.into();
        let v = answer("dQw4w9WgXcQ", &p, &Value::Null, &next, &[]);
        assert_eq!((str(&v["title"]), str(&v["subCountText"]), str(&v["publishedText"])), ("번역된 제목", "1.2M", "3 days ago"));
        assert_eq!((&v["viewCount"], str(&v["hlsUrl"]), str(&v["chatToken"]), &v["chatReplay"]), (&json!(42), "/api/p/live/dQw4w9WgXcQ.m3u8", "tok", &json!(false)));
    }

    #[test]
    fn one_that_wont_play() {
        let next = json!({ "contents": { "twoColumnWatchNextResults": { "results": { "results": { "contents": [
            { "videoPrimaryInfoRenderer": { "title": { "runs": [{ "text": "A title" }] }, "viewCount": { "videoViewCountRenderer": { "originalViewCount": "42" } } } },
            { "videoSecondaryInfoRenderer": { "attributedDescription": { "content": "words" }, "owner": { "videoOwnerRenderer": {
                "title": { "runs": [{ "text": "Someone", "navigationEndpoint": { "browseEndpoint": { "browseId": "UCabcdefghijklmnopqrstuv" } } }] } } } } },
        ] } } } } });
        let v = answer("dQw4w9WgXcQ", &Played { answer: json!({ "videoDetails": null }), by: "" }, &Value::Null, &next, &[]);
        assert_eq!((str(&v["title"]), str(&v["author"]), str(&v["authorId"]), str(&v["description"])), ("A title", "Someone", "UCabcdefghijklmnopqrstuv", "words"));
        assert_eq!((&v["viewCount"], list(&v["adaptiveFormats"]).len()), (&json!(42), 0));
    }

    #[test]
    fn the_oldest_make_room() {
        let t = Instant::now();
        let mut m: HashMap<i32, Instant> = (0..5).map(|n| (n, t + Duration::from_secs(n as u64))).collect();
        trim(&mut m, 2, |t| *t);
        assert!(m.len() == 2 && m.contains_key(&3) && m.contains_key(&4));
    }
}
