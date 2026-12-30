// How this helper reaches YouTube: from the address of its worker's tunnel (server/ways.py), when it has one. HT_YT_FROM, or
// a thread's own setting (box.mjs), names the file that holds the address and, below it, a number that is another one each
// time the tunnel was made anew. The file may change at any time, and without it nothing goes out: never another way.
export const THREAD = globalThis.name?.startsWith?.("{") ? JSON.parse(globalThis.name) : null;
export const FROM = (THREAD ? THREAD.from : Deno.env.get("HT_YT_FROM")) || "";
const PATIENCE = +(Deno.env.get("HT_YT_PATIENCE_MS") || 25e3);      // YouTube holds an answer back for five seconds at most
let line = null, said = "", looked = 0;
// Connections made through a tunnel that has since been made anew are dead, and say nothing: the address here is the same as
// before, so Linux goes on sending for a quarter of an hour, and every request on such a connection waits that long. So
// what runs over them ends at once, and the next request makes a new connection
function look() {
  looked = Date.now();
  let s = "";
  try { s = Deno.readTextFileSync(FROM).trim(); } catch { /* the tunnel is down */ }
  if (s === said) return;
  said = s;
  leave(line, "the tunnel was made anew");
  line = s ? open(s) : null;
}
function open(s) { return { client: Deno.createHttpClient({ localAddress: s.split(/\s+/)[0] }), on: new Set() }; }
function leave(l, why) {
  if (!l) return;
  for (const c of [...l.on]) c.abort(new TypeError(why));
  l.on.clear();
  try { l.client.close(); } catch { /* closed */ }
}
if (FROM) Deno.unrefTimer(setInterval(() => { if (line?.on.size) look(); }, 500));

async function through(u, o = {}) {
  if (Date.now() - looked > 500) look();
  if (!line) throw new TypeError("no way out just now");
  const l = line, c = new AbortController(), asked = o.signal;
  const stop = () => c.abort(asked.reason);
  if (asked?.aborted) throw asked.reason;
  asked?.addEventListener("abort", stop, { once: true });
  l.on.add(c);
  const over = () => { l.on.delete(c); asked?.removeEventListener("abort", stop); };
  // no answer: the connection may be dead without the tunnel having changed. The others on it have their own time; new
  // requests take a new one
  const late = setTimeout(() => { if (line === l) line = said ? open(said) : null; c.abort(new TypeError("no answer in " + PATIENCE / 1000 + " s")); }, PATIENCE);
  let r;
  try { r = await globalThis.fetch(u, { ...o, client: l.client, signal: c.signal }); } catch (e) { over(); throw e; } finally { clearTimeout(late); }
  if (!r.body) { over(); return r; }
  // (until its last byte it can be cut off, and is no longer held after it)
  const from = r.body.getReader();
  const body = new ReadableStream({
    type: "bytes",
    async pull(to) {
      try {
        const { done, value } = await from.read();
        if (done) { over(); to.close(); to.byobRequest?.respond(0); } else to.enqueue(value);
      } catch (e) { over(); throw e; }
    },
    cancel(why) { over(); return from.cancel(why); },
  });
  const a = new Response(body, { status: r.status, statusText: r.statusText, headers: r.headers });
  Object.defineProperty(a, "url", { value: r.url });
  return a;
}
const here = (u) => String(u?.url || u).startsWith("http://127.0.0.1:");
export const fetch = FROM ? (u, o) => here(u) ? globalThis.fetch(u, o) : through(u, o) : globalThis.fetch;
