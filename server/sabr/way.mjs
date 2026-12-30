// How this helper reaches YouTube: from the address of its worker's tunnel (server/ways.py), when it has one. HT_YT_FROM, or
// a thread's own setting (box.mjs), names the file that holds the address; it may change at any time, and without it nothing
// goes out: never another way.
export const THREAD = globalThis.name?.startsWith?.("{") ? JSON.parse(globalThis.name) : null;
export const FROM = (THREAD ? THREAD.from : Deno.env.get("HT_YT_FROM")) || "";
let client = null, address = "", looked = 0;
export function way() {
  const now = Date.now();
  if (now - looked > 1000) {
    looked = now;
    let a = "";
    try { a = Deno.readTextFileSync(FROM).trim(); } catch { /* the tunnel is down */ }
    if (a !== address) { address = a; client = a ? Deno.createHttpClient({ localAddress: a }) : null; }      // (what runs over the old one ends by itself)
  }
  if (!client) throw new TypeError("no way out just now");
  return client;
}
const here = (u) => String(u?.url || u).startsWith("http://127.0.0.1:");
export const fetch = FROM ? async (u, o) => globalThis.fetch(u, here(u) ? o : { ...o, client: way() }) : globalThis.fetch;
