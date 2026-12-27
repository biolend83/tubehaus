// One BotGuard run in its own process, so several can run at once (each run sets up the page's globals, which
// runs sharing a process would overwrite). Started by makeJsdomMinter in botguard.mjs: reads the home page it
// was given on stdin, tries until its integrity token is trusted or it is told to stop, then, if chosen, mints
// PO tokens for the lines it is sent. Lines are JSON both ways.
import { jsdomOnce, bytes, mintFrom } from "./botguard.mjs";

const enc = new TextEncoder(), out = (o) => Deno.stdout.writeSync(enc.encode(JSON.stringify(o) + "\n"));
const lines = Deno.stdin.readable.pipeThrough(new TextDecoderStream()).getReader();
let buf = "";
async function next() {
  for (;;) {
    const i = buf.indexOf("\n");
    if (i >= 0) { const l = buf.slice(0, i); buf = buf.slice(i + 1); return JSON.parse(l); }
    const { value, done } = await lines.read();
    if (done) Deno.exit(0);
    buf += value;
  }
}
const { page, tries, want = 65, until = 0 } = await next();
let best = null;
// tries until the token is [want] bytes or smaller; past [until] (a time), a trusted one (65) will do
for (let n = 0; n < tries; n++) {
  const got = await jsdomOnce(page).catch(() => null);
  if (!got) continue;
  got.size = bytes(got.t.integrityToken);
  if (!best || got.size < best.size) { best?.close(); best = got; } else got.close();
  if (best.size <= want || (best.size <= 65 && Date.now() > until)) break;
}
if (!best) { out({ size: 0 }); Deno.exit(1); }
out({ size: best.size, ttl: best.t.estimatedTtlSecs || 3600 });
const pick = await next();
if (!pick.win) Deno.exit(0);
const m = await mintFrom(best);
// a minter that's been replaced is never asked again: gone after its token's time
setTimeout(() => Deno.exit(0), ((best.t.estimatedTtlSecs || 3600) + 600) * 1000);
for (;;) {
  const q = await next();
  try { out({ id: q.id, tok: await m.mintAsWebsafeString(q.vid) }); } catch (e) { out({ id: q.id, err: String(e.message || e) }); }
}
