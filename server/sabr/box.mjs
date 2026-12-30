// The streams of every worker of one machine (server/box.py) in one deno: each worker's SABR helper (sabr.mjs) is a thread
// of its own, through that worker's WARP address, begun when somebody watches there and ended, with all it held, when they
// have left. The workers ask for it here (/start?x=<n>), then talk to the thread itself on port HT_BOX_FIRST + n.
const env = (k, d = "") => Deno.env.get(k) || d;
const PORT = +env("HT_BOX_PORT", "3035"), FIRST = +env("HT_BOX_FIRST", "3300"), EXIT = env("HT_BOX_EXIT"), DIR = env("HT_BOX_DIR", "/tmp/tubehaus-sabr");
const up = new Map();   // n -> { ready, w }
let found = { fast: null, at: 0 };   // YouTube's player script and versions as a thread last saw them, for the ones after it

function start(n) {
  const had = up.get(n);
  if (had) return had.ready;
  const x = { w: null, ready: null };
  x.ready = new Promise((ok, no) => {
    const settings = { port: FIRST + n, dir: `${DIR}/w${n}`, proxy: EXIT && "http://" + EXIT.replace("%d", n), tag: "w" + n,
      fast: Date.now() - found.at < 3600e3 ? found.fast : null };
    const w = x.w = new Worker(new URL("./sabr.mjs", import.meta.url), { type: "module", name: JSON.stringify(settings) });
    const over = (why) => {
      clearTimeout(slow);
      if (up.get(n) === x) up.delete(n);
      w.terminate();
      if (why) { console.log(`[sabr] w${n} ended: ${why}`); no(new Error(why)); }
      if (!up.size) globalThis.gc?.();
    };
    const slow = setTimeout(() => over("did not start"), 20e3);
    w.onmessage = (e) => { if (e.data === "up") { clearTimeout(slow); ok(); } else if (e.data === "left") over(); else if (e.data?.fast) found = e.data; };
    w.onerror = (e) => { e.preventDefault(); over(String(e.message || "error").slice(0, 200)); };
  });
  x.ready.catch(() => {});
  up.set(n, x);
  return x.ready;
}

Deno.serve({ hostname: "127.0.0.1", port: PORT, onListen: () => console.log("[sabr] streams for the workers on port " + PORT) }, async (req) => {
  const url = new URL(req.url), n = +(url.searchParams.get("x") || 0);
  if (url.pathname === "/health") return Response.json({ ok: true, up: [...up.keys()] });
  if (url.pathname !== "/start" || !Number.isInteger(n) || n < 1 || n > 99) return new Response("not found", { status: 404 });
  try { await start(n); return new Response("up"); } catch (e) { return new Response(String(e.message), { status: 503 }); }
});
