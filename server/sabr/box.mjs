// The streams of a group of workers of one machine (server/box.py) in one deno: each worker's SABR helper (sabr.mjs) is a
// thread of its own, through that worker's WARP address, begun when somebody watches there and ended, with all it held, when
// they have left. The workers ask for it here (/start?x=<n>) and hear the port on which the thread itself listens: a new one
// for each thread, because the one before may hold its own a while longer.
// A thread that fails or hangs is ended and leaves the others alone.
const env = (k, d = "") => Deno.env.get(k) || d;
const PORT = +env("HT_BOX_PORT", "3400"), EXIT = env("HT_BOX_EXIT"), DIR = env("HT_BOX_DIR", "/tmp/tubehaus-sabr");
const DISK_MB = +env("HT_BOX_DISK_MB", "2000"), START_MS = +env("HT_BOX_START_MS", "20000"), SILENT_MS = +env("HT_BOX_SILENT_MS", "60000");
const SCRIPT = new URL(env("HT_BOX_SCRIPT", "./sabr.mjs"), import.meta.url);
const up = new Map();   // n -> { ready (its port), w, seen }
const gone = new Map();   // n -> its files are being taken away
let found = { fast: null, at: 0 };   // YouTube's player script and versions as a thread last saw them, for the ones after it
const log = (...a) => console.log("[sabr]", ...a);

// the disk is for all of them together: as threads come and go, each hears its share
function share() { for (const x of up.values()) try { x.w.postMessage({ disk: DISK_MB / up.size }); } catch { /* just ended */ } }

async function begin(n) {
  while (gone.has(n)) { const p = gone.get(n); await p; if (gone.get(n) === p) gone.delete(n); }
  return await (up.get(n)?.ready ?? thread(n));
}
function thread(n) {
  const x = { w: null, ready: null, seen: Date.now(), over: null };
  x.ready = new Promise((ok, no) => {
    const settings = { dir: `${DIR}/w${n}`, proxy: EXIT && "http://" + EXIT.replace("%d", n), tag: "w" + n,
      fast: Date.now() - found.at < 3600e3 ? found.fast : null };
    const w = x.w = new Worker(SCRIPT, { type: "module", name: JSON.stringify(settings) });
    let ended = false;
    x.over = (why) => {
      if (ended) return;
      ended = true;
      clearTimeout(slow);
      if (up.get(n) === x) up.delete(n);
      w.terminate();
      if (why) log(`w${n} ended: ${why}`);
      no(new Error(why || "nobody watched"));          // (after "up": nobody hears it)
      gone.set(n, Deno.remove(`${DIR}/w${n}`, { recursive: true }).catch(() => {}));
      share();
      if (!up.size) setTimeout(() => globalThis.gc?.(), 100);
    };
    const slow = setTimeout(() => x.over("did not start"), START_MS);
    w.onmessage = (e) => {
      x.seen = Date.now();
      if (e.data?.up) { clearTimeout(slow); ok(e.data.up); share(); } else if (e.data === "left") x.over(); else if (e.data?.fast) found = e.data;
    };
    w.onerror = (e) => { e.preventDefault(); x.over(String(e.message || "error").slice(0, 200)); };
    w.onmessageerror = () => {};
  });
  x.ready.catch(() => {});
  up.set(n, x);
  return x.ready;
}
// one that fails as it begins: once more
async function start(n) {
  const had = up.get(n);
  if (had) return await had.ready;
  try { return await begin(n); } catch {
    await new Promise((r) => setTimeout(r, 500));
    return await begin(n);
  }
}
// every thread says every 5 s that it goes on; one that has stopped (a script that never ends) is ended. Not when this
// thread itself was held up, as on a machine that slept: then all of them get their time again
let looked = Date.now();
setInterval(() => {
  const now = Date.now(), late = now - looked > SILENT_MS / 2;
  looked = now;
  for (const x of [...up.values()]) if (late) x.seen = now; else if (now - x.seen > SILENT_MS) x.over("silent");
}, Math.min(5e3, SILENT_MS / 4));

globalThis.addEventListener("unhandledrejection", (e) => { e.preventDefault(); log("error:", String(e.reason?.message || e.reason).slice(0, 200)); });
globalThis.addEventListener("error", (e) => { e.preventDefault(); log("error:", String(e.message).slice(0, 200)); });

Deno.serve({ hostname: "127.0.0.1", port: PORT, onListen: () => log("streams for the workers on port " + PORT) }, async (req) => {
  const url = new URL(req.url), n = +(url.searchParams.get("x") || 0);
  if (url.pathname === "/health") return Response.json({ ok: true, up: [...up.keys()] });
  if (url.pathname !== "/start" || !Number.isInteger(n) || n < 1 || n > 99) return new Response("not found", { status: 404 });
  try { return new Response(String(await start(n))); } catch (e) { return new Response(String(e.message), { status: 503 }); }
});
