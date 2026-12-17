// node test.mjs [videoId] [audio|video]: one format of a video through ../sabr-lite.js in QuickJS (quickjs-ng, wasm),
// with a host as the app's JsSabr is (fetch, timers, pieces put in their place); out-<id>-<itag>.mp4 should play.
import fs from "node:fs";
import { newQuickJSWASMModuleFromVariant } from "quickjs-emscripten-core"; import NG from "@jitl/quickjs-ng-wasmfile-release-sync"; const getQuickJS = () => newQuickJSWASMModuleFromVariant(NG);
const vid = process.argv[2] || "aqz-KE-bpKQ", want = process.argv[3] || "audio";
const EJS = new URL("../../ejs/", import.meta.url);
const solver = fs.readFileSync(new URL("yt.solver.lib.min.js", EJS), "utf8") + '\n;var meriyah=lib.meriyah,astring={generate:function(a,o){var w={p:[],write:function(s){this.p.push(s)}};lib.astring.generate(a,Object.assign({},o,{output:w}));return w.p.join("")}};\n' + fs.readFileSync(new URL("yt.solver.core.min.js", EJS), "utf8");

const QJS = await getQuickJS();
const rt = QJS.newRuntime(); rt.setMemoryLimit(1024 << 20);
const vm = rt.newContext();
const t0 = Date.now();
const timers = [];
const fn = (name, f) => vm.newFunction(name, f).consume((h) => vm.setProp(vm.global, name, h));
fn("__log", (...a) => { console.log("[qjs]", ...a.map((h) => vm.dump(h))); });
fn("__timer", (f, ms) => { timers.push({ fn: f.dup(), at: Date.now() + (vm.getNumber(ms) || 0) }); });
fn("__now", () => vm.newNumber(performance.now()));
fn("__rand", (n) => vm.newString(Buffer.from(crypto.getRandomValues(new Uint8Array(vm.getNumber(n)))).toString("hex")));
const events = [];   // host calls into QJS, done from the loop (not inside a host function)
const aborts = new Map();
let netBytes = 0;
fn("__fetchAbort", (id) => { aborts.get(vm.getNumber(id))?.abort(); });
fn("__fetch", (idH, jH) => {
  const id = vm.getNumber(idH), o = JSON.parse(vm.getString(jH));
  const ac = new AbortController(); aborts.set(id, ac); if (o.url.includes("videoplayback")) { reqs++; if (process.env.CAPTURE && reqs === 1) { fs.writeFileSync("cap-url.txt", o.url); fs.writeFileSync("cap-body.bin", Buffer.from(o.body, "base64")); console.log("captured the first request"); process.exit(0); } } if (process.env.DBG) console.log("fetch", id, o.method, o.url.slice(0, 120));
  (async () => {
    try {
      const r = await fetch(o.url, { method: o.method, headers: o.headers, body: o.body == null ? undefined : Buffer.from(o.body, "base64"), signal: ac.signal, redirect: "follow" });
      events.push(["__thFetchHead", id, r.status, JSON.stringify(Object.fromEntries(r.headers))]);
      for await (const c of r.body) { netBytes += c.length; events.push(["__thFetchData", id, Buffer.from(c).toString("base64")]); }
      events.push(["__thFetchEnd", id, ""]);
    } catch (e) { events.push(["__thFetchEnd", id, String(e.message || e)]); }
    aborts.delete(id);
  })();
});
const pieces = []; let ended = null;
const segs = [0, 0], eos = [false, false]; let reqs = 0;
fn("__thHost", (sH) => { const o = JSON.parse(vm.getString(sH)); if (o.t === "seg") segs[o.a ? 0 : 1]++; else if (o.t === "eos") eos[o.a ? 0 : 1] = true; else if (o.t !== "piece") console.log("[page]", (Date.now() - t0) / 1000, JSON.stringify(o).slice(0, 160)); });

const run = (code, name) => { const r = vm.evalCode(code, name); if (r.error) { const e = vm.dump(r.error); r.error.dispose(); throw new Error(name + ": " + JSON.stringify(e).slice(0, 800)); } const v = vm.dump(r.value); r.value.dispose(); return v; };
const call = (name, ...args) => { const f = vm.getProp(vm.global, name); const hs = args.map((a) => typeof a === "number" ? vm.newNumber(a) : vm.newString(a)); const r = vm.callFunction(f, vm.undefined, ...hs); hs.forEach((h) => h.dispose()); f.dispose(); if (r.error) { console.log(name, "error", vm.dump(r.error)); r.error.dispose(); } else r.value.dispose(); };
run(fs.readFileSync(new URL("../sabr-lite-polyfill.js", import.meta.url), "utf8"), "polyfill.js");
run(fs.readFileSync(new URL("../sabr-lite.js", import.meta.url), "utf8"), "sabr-lite.js");
console.log("loaded", Date.now() - t0, "ms");
run(`window.__thSabr.setSolver(${JSON.stringify(solver)})`, "solver");

// the loop: host events, pending jobs, due timers
async function pump(until) {
  for (;;) {
    while (events.length) { const [n, ...a] = events.shift(); call(n, ...a); }
    const j = rt.executePendingJobs(); if (j.error) { console.log("job error", vm.dump(j.error)); j.error.dispose(); }
    if (until()) return;
    timers.sort((a, b) => a.at - b.at);
    if (timers.length && timers[0].at <= Date.now()) { const t = timers.shift(); const r = vm.callFunction(t.fn, vm.undefined); t.fn.dispose(); if (r.error) { console.log("timer error", vm.dump(r.error)); r.error.dispose(); } else r.value.dispose(); continue; }
    if (!events.length) await new Promise((r) => setTimeout(r, timers.length ? Math.max(0, Math.min(5, timers[0].at - Date.now())) : 2));
  }
}
const pending = (expr) => { run(`globalThis.__r = undefined; Promise.resolve(${expr}).then((v) => { globalThis.__r = { v }; }, (e) => { globalThis.__r = { e: String(e) + " | " + (e && e.stack) }; }); 1`, "call"); };
const got = () => run("globalThis.__r", "r");
pending(`window.__thSabr.prepare(${JSON.stringify(vid)}, "en", "US")`);
await pump(() => got() !== undefined);
const pr = got(); if (pr.e) { console.log("prepare failed", pr.e); process.exit(1); }
const d = JSON.parse(pr.v);
console.log("prepare", d.playabilityStatus?.status, d.videoDetails?.title, d.videoDetails?.lengthSeconds, "s", Date.now() - t0, "ms");
const fmts = d.streamingData.adaptiveFormats;
const ai = fmts.findIndex((f) => f.mimeType.startsWith("audio/mp4"));
const vi = fmts.map((f, i) => [f, i]).filter(([f]) => f.mimeType.startsWith("video/mp4")).sort((a, b) => a[0].bitrate - b[0].bitrate)[0][1];
console.log("audio", fmts[ai].itag, "video", fmts[vi].itag, fmts[vi].qualityLabel);
// the app's player: one conversation; the playhead moves at [speed]x so a minute covers several
const speed = +(process.env.SPEED || 4), secs = +(process.env.SECS || 90);
const tp = Date.now();
run(`window.__thSabr.playOpen(1, ${JSON.stringify(vid)}, ${ai}, ${vi}, 0)`, "open");
let last = 0;
await pump(() => {
  const now = Date.now();
  if (now - last > 500) {
    last = now;
    const head = Math.round((now - tp) * speed);
    call("eval", `window.__thSabr.playHead(1, ${head})`);
    if ((now - tp) % 10000 < 500) console.log(`t=${((now - tp) / 1000).toFixed(0)}s head=${(head / 1000).toFixed(0)}s segs a=${segs[0]} v=${segs[1]} requests=${reqs} net=${(netBytes / 1e6).toFixed(1)}MB`);
  }
  return (eos[0] && eos[1]) || now - tp > secs * 1000;
});
console.log("done", (Date.now() - tp) / 1000, "s; segs", segs, "eos", eos, "requests", reqs, "net MB", (netBytes / 1e6).toFixed(1));
process.exit(0);
