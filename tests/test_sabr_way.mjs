// deno run --allow-all tests/test_sabr_way.mjs
// The helper behind a tunnel (server/sabr/way.mjs): when the tunnel is made anew its address here stays the same, and the
// connections of before are dead without a word (2026-12-30: videos waited 15 minutes). They have to end at once.
import assert from "node:assert/strict";
const dir = Deno.makeTempDirSync({ prefix: "tubehaus-way-" }), file = dir + "/w1";
const set = (n) => Deno.writeTextFileSync(file, "127.0.0.1\n" + n);
let told; const held = [], froms = new Set();
const s = Deno.serve({ hostname: "0.0.0.0", port: 0, onListen: () => {} }, (req, info) => {
  froms.add(info.remoteAddr.port);
  const p = new URL(req.url).pathname;
  if (p === "/never") { told?.(); return new Promise((ok) => held.push(ok)); }
  if (p === "/half") return new Response(new ReadableStream({ start(c) { c.enqueue(new TextEncoder().encode("half")); held.push(() => { try { c.close(); } catch { /* gone */ } }); } }));
  if (p === "/none") return new Response(null, { status: 204 });
  return new Response("x".repeat(200000), { headers: { "X-A": "b" }, status: 206 });
});
const at = "http://127.0.0.2:" + s.addr.port;      // (127.0.0.1 is this machine's own and goes past the tunnel)
Deno.env.set("HT_YT_FROM", file); Deno.env.set("HT_YT_PATIENCE_MS", "2500");
const { fetch } = await import("../server/sabr/way.mjs");
const soon = async (p, ms, what) => { let t; const r = await Promise.race([p.then(() => "came", (e) => String(e?.message || e)), new Promise((ok) => { t = setTimeout(() => ok("LATE"), ms); })]); clearTimeout(t); assert.match(r, what); };
const nap = (ms) => new Promise((r) => setTimeout(r, ms));

await assert.rejects(fetch(at + "/a"), /no way out/);
set(1); await nap(1100);
const r = await fetch(at + "/a");
assert.deepEqual([r.status, r.headers.get("x-a"), r.ok, r.url, (await r.text()).length], [206, "b", true, at + "/a", 200000]);
assert.equal((await fetch(at + "/none")).status, 204);
for (let i = 0; i < 5; i++) assert.equal((await (await fetch(at + "/a")).arrayBuffer()).byteLength, 200000);
assert.ok(froms.size <= 3, "connections are used again");

// made anew, the address the same: what waits for its answer, or is halfway through it, ends within a second
const waits = fetch(at + "/never"); await new Promise((ok) => { told = ok; });
const half = (await fetch(at + "/half")).text();
const before = froms.size;
set(2);
await Promise.all([soon(waits, 1500, /made anew/), soon(half, 1500, /made anew/)]);
assert.equal((await (await fetch(at + "/a")).text()).length, 200000);
assert.ok(froms.size > before, "and the next goes over a new connection");

// no answer at all, the tunnel as before: given up after a while, and again a new connection
const n = froms.size;
await soon(fetch(at + "/never"), 4000, /no answer/);
await (await fetch(at + "/a")).text();
assert.ok(froms.size > n);

// who asked can still stop it, before and during the answer
await soon(fetch(at + "/never", { signal: AbortSignal.timeout(200) }), 1500, /timed out|timeout/i);
const c = new AbortController(), h = await fetch(at + "/half", { signal: c.signal }); setTimeout(() => c.abort(new Error("enough")), 100);
await soon(h.text(), 1500, /enough/);
await (await fetch(at + "/half")).body.cancel();

Deno.removeSync(file); await nap(600);
await assert.rejects(fetch(at + "/a"), /no way out/);
for (const x of held) x(new Response("late"));
await s.shutdown().catch(() => {}); Deno.removeSync(dir, { recursive: true });
console.log("the helper's way out: ok");
Deno.exit(0);
