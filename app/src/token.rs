//! The JavaScript YouTube asks of a web player, without a browser: the watch page's answer with its streaming address
//! worked out (yt-dlp's solver), and the PO token from BotGuard, a program YouTube hands out fresh for each challenge. Both
//! run in QuickJS inside the bundle the apps use (js/sabr-lite.js: a jsdom page around it). The network is this program's.
use std::cell::RefCell;
use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::rc::Rc;
use std::sync::mpsc::{Receiver, RecvTimeoutError, Sender, channel};
use std::sync::{Mutex, PoisonError};
use std::time::{Duration, Instant};

use futures_util::StreamExt;
use rquickjs::convert::Coerced;
use rquickjs::function::Rest;
use rquickjs::{CatchResultExt, Context, Function, Persistent, Runtime, Value};
use tokio::sync::oneshot;

use crate::log::log;

/// This long without a question and the thread ends.
const REST: Duration = Duration::from_secs(40 * 60);

type Reply = oneshot::Sender<Result<String, String>>;

/// What the thread hears: the app's questions, and its page's requests as they are answered.
enum Say {
    Ask(String, Reply),
    Head(u32, u16, String),
    Data(u32, Vec<u8>),
    End(u32, String),
}

struct Sources {
    polyfill: String,
    bundle: String,
    /// yt-dlp's n solver, lib and core joined as the apps join them
    solver: String,
    /// worked-out player code is kept between runs: it takes QuickJS seconds for each new player version
    cache: PathBuf,
}

/// yt-dlp's solver of the puzzles in YouTube's addresses, as one script: it is `jsc` once that has run.
pub fn solver(files: &Path) -> std::io::Result<String> {
    let js = |p: &str| std::fs::read_to_string(files.join("server/ejs").join(p));
    Ok(js("yt.solver.lib.min.js")?
        + "\n;var meriyah=lib.meriyah,astring={generate:function(a,o){var w={p:[],write:function(s){this.p.push(s)}};lib.astring.generate(a,Object.assign({},o,{output:w}));return w.p.join(\"\")}};\n"
        + &js("yt.solver.core.min.js")?)
}

impl Sources {
    fn read(files: &Path, cache: PathBuf) -> std::io::Result<Self> {
        let js = |p: &str| std::fs::read_to_string(files.join(p));
        let solver = solver(files)?;
        Ok(Self { polyfill: js("js/sabr-lite-polyfill.js")?, bundle: js("js/sabr-lite.js")?, solver, cache })
    }
}

/// A video as YouTube's page answers it, ready for a SABR session when `url` is there.
#[derive(Debug, Default)]
pub struct Video {
    /// the whole player answer
    pub answer: serde_json::Value,
    pub url: String,
    pub ustreamer: String,
    pub client: i32,
    pub version: String,
    pub user_agent: String,
    /// bound to the video; empty while BotGuard isn't ready (`Tokens::mint` waits for it)
    pub token: String,
}

/// The JavaScript's thread, started by the first question.
pub struct Tokens {
    files: PathBuf,
    cache: PathBuf,
    http: reqwest::Client,
    thread: Mutex<Option<Sender<Say>>>,
}

impl Tokens {
    pub fn new(files: PathBuf, cache: PathBuf, http: reqwest::Client) -> Self {
        Self { files, cache, http, thread: Mutex::new(None) }
    }

    fn start(&self) -> Result<Sender<Say>, String> {
        let (tell, heard) = channel();
        let net = tokio::runtime::Handle::try_current().map_err(|e| e.to_string())?;
        let (files, cache, http, back) = (self.files.clone(), self.cache.clone(), self.http.clone(), tell.clone());
        std::thread::Builder::new()
            .name("js".into())
            .stack_size(256 << 20) // jsdom and BotGuard go deep
            .spawn(move || {
                let r = Sources::read(&files, cache).map_err(|e| e.to_string()).and_then(|src| Host::run(&src, &back, &heard, http, net));
                if let Err(e) = r { log!("js: {e}"); }
            })
            .map_err(|e| e.to_string())?;
        Ok(tell)
    }

    /// Asks the page: `code` is a call on its `__thSabr`.
    async fn ask(&self, code: String) -> Result<String, String> {
        for _ in 0..2 {
            let (reply, answer) = oneshot::channel();
            let sent = {
                let mut thread = self.thread.lock().unwrap_or_else(PoisonError::into_inner);
                if thread.is_none() { *thread = Some(self.start()?); }
                let sent = thread.as_ref().is_some_and(|t| t.send(Say::Ask(code.clone(), reply)).is_ok());
                if !sent { *thread = None; }        // it had ended: started again
                sent
            };
            if sent {
                return match tokio::time::timeout(Duration::from_secs(90), answer).await {
                    Ok(Ok(a)) => a,
                    Ok(Err(_)) => {
                        *self.thread.lock().unwrap_or_else(PoisonError::into_inner) = None;
                        Err("the JavaScript stopped".into())
                    }
                    Err(_) => Err("the JavaScript took too long".into()),
                };
            }
        }
        Err("the JavaScript didn't start".into())
    }

    /// `again`: not the answer kept; `other`: YouTube turned its address down, so n is worked out another way.
    pub async fn video(&self, id: &str, hl: &str, gl: &str, again: bool, other: bool) -> Result<Video, String> {
        let j = self.ask(format!("full({},{},{},{again},{other})", js(id), js(hl), js(gl))).await?;
        let mut j: serde_json::Value = serde_json::from_str(&j).map_err(|e| e.to_string())?;
        let s = |k: &str| j[k].as_str().unwrap_or_default().to_owned();
        let v = Video {
            url: s("url"),
            ustreamer: s("ustreamer"),
            client: j["cn"].as_i64().and_then(|n| i32::try_from(n).ok()).unwrap_or(1),
            version: s("ver"),
            user_agent: s("ua"),
            token: s("pot"),
            answer: serde_json::Value::Null,
        };
        Ok(Video { answer: j["answer"].take(), ..v })
    }

    /// A token for `id`, once BotGuard is ready.
    pub async fn mint(&self, id: &str) -> Result<String, String> { self.ask(format!("mint({})", js(id))).await }

    /// YouTube turned the token down: the next one answers a new challenge.
    pub async fn refused(&self) { let _ = self.ask("refused()".into()).await; }
}

type Timers = Rc<RefCell<Vec<(Instant, Persistent<Function<'static>>)>>>;

struct Host;

impl Host {
    fn run(src: &Sources, tell: &Sender<Say>, heard: &Receiver<Say>, http: reqwest::Client, rt_net: tokio::runtime::Handle) -> Result<(), String> {
        let rt = Runtime::new().map_err(|e| e.to_string())?;
        rt.set_memory_limit(1 << 30);
        rt.set_max_stack_size(200 << 20);
        let ctx = Context::full(&rt).map_err(|e| e.to_string())?;
        let t0 = Instant::now();
        let timers: Timers = Rc::new(RefCell::new(Vec::new()));
        let done: Rc<RefCell<Vec<(u32, bool, String)>>> = Rc::new(RefCell::new(Vec::new()));
        let aborts: Rc<RefCell<HashMap<u32, tokio::task::AbortHandle>>> = Rc::new(RefCell::new(HashMap::new()));
        let log = std::env::var_os("TUBEHAUS_JS_LOG").is_some();

        ctx.with(|ctx| -> Result<(), String> {
            let g = ctx.globals();
            macro_rules! set { ($n:expr, $f:expr) => { g.set($n, $f.map_err(|e| e.to_string())?).map_err(|e| e.to_string()) }; }
            set!("__log", Function::new(ctx.clone(), move |a: Rest<Coerced<String>>| {
                if log {
                    log!("[js {:.2}s] {}", t0.elapsed().as_secs_f64(), a.0.into_iter().map(|c| c.0).collect::<Vec<_>>().join(" "));
                }
            }))?;
            let tm = timers.clone();
            set!("__timer", Function::new(ctx.clone(), move |f: Function, ms: Option<f64>| {
                let ctx = f.ctx().clone();
                let at = Instant::now() + Duration::from_micros((ms.unwrap_or(0.0).max(0.0) * 1000.0) as u64);
                tm.borrow_mut().push((at, Persistent::save(&ctx, f)));
            }))?;
            set!("__now", Function::new(ctx.clone(), move || t0.elapsed().as_secs_f64() * 1000.0))?;
            set!("__rand", Function::new(ctx.clone(), |n: f64| {
                let mut b = vec![0u8; n.max(0.0) as usize];
                getrandom::getrandom(&mut b).expect("random bytes");
                b.iter().map(|x| format!("{x:02x}")).collect::<String>()
            }))?;
            let (ab, tx) = (aborts.clone(), tell.clone());
            set!("__fetchAbort", Function::new(ctx.clone(), move |id: f64| {
                if let Some(f) = ab.borrow_mut().remove(&(id as u32)) {
                    f.abort();
                    let _ = tx.send(Say::End(id as u32, "AbortError".into()));
                }
            }))?;
            let (ab, tx) = (aborts.clone(), tell.clone());
            set!("__fetch", Function::new(ctx.clone(), move |id: f64, json: String| {
                let id = id as u32;
                let (http, tx) = (http.clone(), tx.clone());
                let going = rt_net.spawn(async move {
                    let end = fetch(&http, id, &json, &tx).await.err().unwrap_or_default();
                    let _ = tx.send(Say::End(id, end));
                });
                ab.borrow_mut().insert(id, going.abort_handle());
            }))?;
            set!("__thHost", Function::new(ctx.clone(), move |s: String| {
                if log { log!("[page {:.2}s] {}", t0.elapsed().as_secs_f64(), s.chars().take(200).collect::<String>()); }
            }))?;
            // the page's disk cache (the worked-out player per version): keys are letters, digits and _ only
            let file = |dir: &Path, k: &str| dir.join(k.chars().map(|c| if c.is_ascii_alphanumeric() || c == '-' { c } else { '_' }).collect::<String>() + ".js");
            {
                let (d, dir) = (src.cache.clone(), src.cache.clone());
                set!("__cacheGet", Function::new(ctx.clone(), move |k: String| std::fs::read_to_string(file(&d, &k)).ok()))?;
                set!("__cacheSet", Function::new(ctx.clone(), move |k: String, v: String| {
                    let f = file(&dir, &k);
                    let tmp = f.with_extension("new");
                    let _ = std::fs::create_dir_all(&dir).and_then(|_| std::fs::write(&tmp, v)).and_then(|_| std::fs::rename(&tmp, &f));
                }))?;
            }
            let dn = done.clone();
            set!("__done", Function::new(ctx.clone(), move |id: f64, ok: bool, v: Coerced<String>| { dn.borrow_mut().push((id as u32, ok, v.0)); }))?;
            Ok(())
        })?;
        eval(&ctx, &src.polyfill, "polyfill")?;
        eval(&ctx, &src.bundle, "sabr-lite.js")?;
        ctx.with(|ctx| -> Result<(), String> {
            let sabr: rquickjs::Object = ctx.globals().get::<_, rquickjs::Object>("window").and_then(|w| w.get("__thSabr")).map_err(|e| e.to_string())?;
            let f: Function = sabr.get("setSolver").map_err(|e| e.to_string())?;
            f.call::<_, ()>((rquickjs::function::This(sabr.clone()), src.solver.as_str())).map_err(|e| e.to_string())
        })?;
        eval(&ctx, "globalThis.__go=(id,f)=>Promise.resolve().then(f).then(v=>__done(id,true,String(v)),e=>__done(id,false,String(e&&e.message||e)));1", "go")?;

        let mut waiting: HashMap<u32, Reply> = HashMap::new();
        let mut next = 0u32;
        loop {
            // promise jobs, then a timer that's due
            loop {
                match rt.execute_pending_job() {
                    Ok(true) => {}
                    Ok(false) => break,
                    Err(e) => log!("js: job: {e:?}"),
                }
            }
            let due = {
                let mut t = timers.borrow_mut();
                t.sort_by_key(|x| x.0);
                if t.first().is_some_and(|x| x.0 <= Instant::now()) { Some(t.remove(0).1) } else { None }
            };
            if let Some(f) = due {
                ctx.with(|ctx| {
                    if let Err(e) = f.restore(&ctx).and_then(|f| f.call::<_, ()>(())).catch(&ctx) { log!("js: timer: {e}"); }
                });
            }
            for (id, ok, v) in done.borrow_mut().drain(..) {
                if let Some(r) = waiting.remove(&id) { let _ = r.send(if ok { Ok(v) } else { Err(v) }); }
            }
            // sleep until the next timer, the network or the app
            let first = timers.borrow().first().map(|x| x.0);
            let until = if rt.is_job_pending() { Duration::ZERO } else { first.map_or(REST, |t| t.saturating_duration_since(Instant::now()).min(REST)) };
            let said = match heard.recv_timeout(until) {
                Ok(s) => s,
                // nobody asked for a token in a long while: the memory goes back, and the next one starts it again
                Err(RecvTimeoutError::Timeout) if until == REST && waiting.is_empty() => break,
                Err(RecvTimeoutError::Timeout) => continue,
                Err(RecvTimeoutError::Disconnected) => break,
            };
            let from_net = |name: &str, call: &dyn Fn(Function) -> rquickjs::Result<()>| {
                ctx.with(|ctx| {
                    if let Err(e) = ctx.globals().get::<_, Function>(name).and_then(call).catch(&ctx) { log!("js: {name}: {e}"); }
                });
            };
            match said {
                Say::Ask(code, reply) => {
                    next += 1;
                    waiting.insert(next, reply);
                    if let Err(e) = eval(&ctx, &format!("__go({next},()=>window.__thSabr.{code})"), "ask")
                        && let Some(r) = waiting.remove(&next) { let _ = r.send(Err(e)); }
                }
                Say::Head(id, status, head) => from_net("__thFetchHead", &|f| f.call((id, status, head.as_str()))),
                Say::Data(id, b) => { let b = base64(&b); from_net("__thFetchData", &|f| f.call((id, b.as_str()))); }
                Say::End(id, e) => { aborts.borrow_mut().remove(&id); from_net("__thFetchEnd", &|f| f.call((id, e.as_str()))); }
            }
        }
        for (_, going) in aborts.borrow_mut().drain() { going.abort(); }
        timers.borrow_mut().clear();
        Ok(())
    }
}

fn eval(ctx: &Context, code: &str, name: &str) -> Result<(), String> {
    ctx.with(|ctx| ctx.eval::<Value, _>(code).catch(&ctx).map(|_| ()).map_err(|e| format!("{name}: {e}")))
}

fn js(s: &str) -> String { serde_json::Value::String(s.into()).to_string() }

/// One request of the page's: the head, then the body in pieces.
async fn fetch(http: &reqwest::Client, id: u32, json: &str, tx: &Sender<Say>) -> Result<(), String> {
    let o: serde_json::Value = serde_json::from_str(json).map_err(|e| e.to_string())?;
    let method = o["method"].as_str().unwrap_or("GET").parse().unwrap_or(reqwest::Method::GET);
    let mut r = http.request(method, o["url"].as_str().unwrap_or_default());
    for (k, v) in o["headers"].as_object().into_iter().flatten() {
        // these are the client's own to say
        if ["accept-encoding", "content-length", "host"].iter().any(|own| k.eq_ignore_ascii_case(own)) { continue; }
        if let Some(v) = v.as_str() { r = r.header(k, v); }
    }
    if let Some(b) = o["body"].as_str() { r = r.body(unbase64(b)); }
    let r = r.send().await.map_err(|e| e.without_url().to_string())?;
    let head: serde_json::Map<_, _> = r.headers().iter().filter_map(|(k, v)| Some((k.to_string(), v.to_str().ok()?.into()))).collect();
    let _ = tx.send(Say::Head(id, r.status().as_u16(), serde_json::Value::Object(head).to_string()));
    let mut body = r.bytes_stream();
    while let Some(b) = body.next().await {
        if tx.send(Say::Data(id, b.map_err(|e| e.without_url().to_string())?.to_vec())).is_err() { break; }
    }
    Ok(())
}

fn base64(b: &[u8]) -> String {
    use base64::Engine;
    base64::engine::general_purpose::STANDARD.encode(b)
}

/// Either alphabet, padded or not.
pub fn unbase64(s: &str) -> Vec<u8> {
    use base64::Engine;
    let s: String = s.trim_end_matches('=').chars().map(|c| match c { '-' => '+', '_' => '/', c => c }).collect();
    base64::engine::general_purpose::STANDARD_NO_PAD.decode(s).unwrap_or_default()
}
