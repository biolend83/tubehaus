// node tests/test_sabr_makers.mjs
// Several token makers (HT_SABR_MINTER): the one that has a token now is asked before one that is still making its own or
// hangs, and a maker that is gone costs nothing but the next one's turn.
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import http from "node:http";

const src = readFileSync(new URL("../server/sabr/sabr.mjs", import.meta.url), "utf8").replace(/\r\n/g, "\n");
const cut = (a, b) => { const i = src.indexOf(a); assert.ok(i >= 0, a); return src.slice(i, src.indexOf(b, i)); };
const make = (urls) => new Function("REMOTE", cut("async function ask(", "\n}\n") + "\n}\nreturn ask;")(urls);
const asked = [];
const maker = (name, how) => new Promise((ok) => {
  const s = http.createServer((q, r) => { asked.push(name + q.url); how(q, r); });
  s.listen(0, "127.0.0.1", () => ok({ s, u: "http://127.0.0.1:" + s.address().port }));
});
const json = (r, o) => { r.setHeader("Content-Type", "application/json"); r.end(JSON.stringify(o)); };
const ready = await maker("ready", (_, r) => json(r, { tok: "T" }));
const making = await maker("making", (q, r) => { if (q.url.includes("now=1")) { r.statusCode = 503; r.end("not yet"); } else setTimeout(() => json(r, { tok: "M" }), 300); });
const gone = await maker("gone", () => { });
gone.s.close();

assert.equal((await make([making.u, ready.u])(() => "/mint?v=x")).j.tok, "T");
assert.deepEqual(asked.splice(0), ["making/mint?v=x&now=1", "ready/mint?v=x&now=1"]);
assert.equal((await make([gone.u, ready.u])(() => "/minter")).j.tok, "T");
assert.deepEqual(asked.splice(0), ["ready/minter?now=1"]);
assert.equal((await make([gone.u, making.u])(() => "/minter")).j.tok, "M");      // nobody has one: then it is waited for
assert.deepEqual(asked.splice(0), ["making/minter?now=1", "making/minter"]);
assert.equal((await make([making.u])(() => "/minter")).j.tok, "M");                // the only one: waited for at once
assert.deepEqual(asked.splice(0), ["making/minter"]);
await assert.rejects(make([gone.u])(() => "/minter"));
for (const x of [ready, making]) { x.s.closeAllConnections(); x.s.close(); }
console.log("SABR token makers: ok");
