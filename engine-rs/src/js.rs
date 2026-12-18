//! engine.js in QuickJS, on one thread of its own. Calls from any thread queue up here and wait for their answer;
//! what the script asks for (HTTP, the visitor) is done on other threads, so many calls run at once and the
//! app's UI thread never runs JavaScript.

use std::collections::HashMap;
use std::sync::mpsc::{channel, Receiver, RecvTimeoutError, Sender};
use std::sync::{Mutex, OnceLock};
use std::time::Duration;

use rquickjs::{CatchResultExt, Context, Function, Runtime};
use serde_json::{json, Value};

/// the copy built into the app; a newer one in the data folder (engine.js, higher ENGINE_VERSION) wins
const BUILT_IN: &str = include_str!("../../common/engine/engine.js");

/// what went wrong, with the engine's kind (NETWORK, UNAVAILABLE, AGE, ... or OTHER)
#[derive(Debug, Clone)]
pub struct Failure {
    pub message: String,
    pub kind: String,
}

struct Job {
    op: String,
    args: String,
    reply: Sender<Result<String, Failure>>,
}

enum Msg {
    Job(Job),
    Answer(u64, String),
}

static TX: OnceLock<Mutex<Sender<Msg>>> = OnceLock::new();

fn sender() -> Sender<Msg> {
    TX.get_or_init(|| {
        let (tx, rx) = channel::<Msg>();
        let back = tx.clone();
        std::thread::Builder::new()
            .name("engine-js".into())
            .stack_size(64 << 20)
            .spawn(move || {
                if let Err(e) = run(rx, back) { eprintln!("engine-js: {e}"); }
            })
            .expect("engine thread");
        Mutex::new(tx)
    }).lock().unwrap().clone()
}

/// runs one engine.js operation with positional [args] (a JSON array); blocks until it's done
pub fn call(op: &str, args: Value) -> Result<Value, Failure> {
    let (reply, rx) = channel();
    sender().send(Msg::Job(Job { op: op.into(), args: args.to_string(), reply }))
        .map_err(|_| Failure { message: "The engine stopped".into(), kind: "OTHER".into() })?;
    let text = rx.recv().map_err(|_| Failure { message: "The engine stopped".into(), kind: "OTHER".into() })??;
    serde_json::from_str(&text).map_err(|e| Failure { message: e.to_string(), kind: "OTHER".into() })
}

/// the engine.js to run: the data folder's copy when it's newer than the built-in one
pub fn source() -> (String, i64) {
    let built = (BUILT_IN.to_string(), version_of(BUILT_IN));
    let Some(dir) = crate::host::dir() else { return built };
    match std::fs::read_to_string(dir.join("engine.js")) {
        Ok(s) if version_of(&s) > built.1 => { let v = version_of(&s); (s, v) }
        _ => built,
    }
}

fn version_of(src: &str) -> i64 {
    src.lines().find_map(|l| l.trim().strip_prefix("var ENGINE_VERSION = ")).and_then(|r| r.trim_end_matches(';').trim().parse().ok()).unwrap_or(0)
}

fn env() -> String { json!({ "hl": crate::host::hl(), "gl": crate::host::gl(), "players": null }).to_string() }

fn run(rx: Receiver<Msg>, back: Sender<Msg>) -> Result<(), String> {
    let rt = Runtime::new().map_err(|e| e.to_string())?;
    rt.set_memory_limit(512 << 20);
    rt.set_max_stack_size(32 << 20);
    let ctx = Context::full(&rt).map_err(|e| e.to_string())?;
    let (src, _) = source();
    ctx.with(|ctx| {
        // console.log for the engine's own notes
        let g = ctx.globals();
        let log = Function::new(ctx.clone(), |s: rquickjs::convert::Coerced<String>| {
            if std::env::var_os("THCORE_LOG").is_some() { eprintln!("engine.js: {}", s.0); }
        }).map_err(|e| e.to_string())?;
        let console = rquickjs::Object::new(ctx.clone()).map_err(|e| e.to_string())?;
        console.set("log", log.clone()).map_err(|e| e.to_string())?;
        console.set("warn", log.clone()).map_err(|e| e.to_string())?;
        console.set("error", log).map_err(|e| e.to_string())?;
        g.set("console", console).map_err(|e| e.to_string())?;
        ctx.eval::<(), _>(src.as_str()).catch(&ctx).map_err(|e| format!("engine.js: {e}"))
    })?;

    let mut next: u64 = 1;
    let mut waiting: HashMap<u64, Sender<Result<String, Failure>>> = HashMap::new();
    let mut first: Option<Msg> = None;
    loop {
        // everything that arrived: new calls, answers to the script's requests
        let mut got = false;
        loop {
            let m = match first.take() {
                Some(m) => m,
                None => match rx.try_recv() { Ok(m) => m, Err(_) => break },
            };
            got = true;
            match m {
                Msg::Job(j) => {
                    let cid = next;
                    next += 1;
                    let r: Result<(), String> = ctx.with(|ctx| {
                        let f: Function = ctx.globals().get("__run").map_err(|e| e.to_string())?;
                        f.call::<_, ()>((cid as f64, j.op.as_str(), j.args.as_str(), env().as_str())).catch(&ctx).map_err(|e| e.to_string())
                    });
                    match r {
                        Ok(()) => { waiting.insert(cid, j.reply); }
                        Err(e) => { let _ = j.reply.send(Err(Failure { message: e, kind: "OTHER".into() })); }
                    }
                }
                Msg::Answer(rid, text) => {
                    ctx.with(|ctx| {
                        let r = ctx.globals().get::<_, Function>("__reply")
                            .and_then(|f| f.call::<_, ()>((rid as f64, text.as_str())));
                        if let Err(e) = r.catch(&ctx) { eprintln!("engine-js: reply: {e}"); }
                    });
                }
            }
        }
        // the promises that can move now
        loop {
            match rt.execute_pending_job() {
                Ok(true) => continue,
                Ok(false) => break,
                Err(_) => continue,
            }
        }
        // what the script wants from the app: each on a thread of its own
        let asks: String = ctx.with(|ctx| ctx.globals().get::<_, Function>("__drain").and_then(|f| f.call::<_, String>(())).unwrap_or_else(|_| "[]".into()));
        if let Ok(Value::Array(list)) = serde_json::from_str::<Value>(&asks) {
            for req in list {
                let rid = req["rid"].as_u64().unwrap_or(0);
                let back = back.clone();
                std::thread::spawn(move || {
                    let a = crate::host::answer(&req);
                    let _ = back.send(Msg::Answer(rid, a));
                });
            }
        }
        // the calls that finished
        if got && !waiting.is_empty() {
            let ids: Vec<u64> = waiting.keys().copied().collect();
            for cid in ids {
                let t: String = ctx.with(|ctx| ctx.globals().get::<_, Function>("__take").and_then(|f| f.call::<_, String>((cid as f64,))).unwrap_or_else(|_| "{\"state\":\"pending\"}".into()));
                let v: Value = serde_json::from_str(&t).unwrap_or(json!({ "state": "pending" }));
                let out = match v["state"].as_str() {
                    Some("ok") => Ok(v["value"].to_string()),
                    Some("error") => Err(Failure {
                        message: v["message"].as_str().unwrap_or("failed").into(),
                        kind: v["kind"].as_str().unwrap_or("OTHER").into(),
                    }),
                    _ => continue,
                };
                if let Some(r) = waiting.remove(&cid) { let _ = r.send(out); }
            }
        }
        // wait for the next thing to do
        match rx.recv_timeout(Duration::from_millis(250)) {
            Ok(m) => first = Some(m),
            Err(RecvTimeoutError::Timeout) => {}
            Err(RecvTimeoutError::Disconnected) => return Ok(()),
        }
    }
}
