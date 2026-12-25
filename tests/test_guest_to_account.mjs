// node tests/test_guest_to_account.mjs
// Watched without an account, then signed up: this browser's library goes into the account, once, and leaves the browser.
import assert from "node:assert/strict";

const box = new Map();
globalThis.localStorage = {
  getItem: (k) => (box.has(k) ? box.get(k) : null), setItem: (k, v) => box.set(k, String(v)), removeItem: (k) => box.delete(k),
};
const L = await import("../web/y/locallib.js");
const id = "abcdefghijk", song = { id: "sssssssssss", title: "Song" };
let sent = [], fail = "";
const post = async (path, body) => { sent.push([path, body]); return { ok: path !== fail, text: async () => JSON.stringify(body.lib || {}) }; };
const paths = () => sent.map((x) => x[0]);
const guest = () => {
  box.clear(); sent = []; fail = "";
  L.markGuest();
  L.libPost("sub", { id: "UC" + "a".repeat(22), name: "Dogs", on: true });
  box.set("yt.library", JSON.stringify({ ...L.libAll(), hist: [{ id, title: "One", at: 5 }], pos: { [id]: [10, 100, 5] } }));
  box.set("yt.music.likes", JSON.stringify([song]));
};
const ALL = ["/api/p/yt/export", "/api/p/yt/import", "/api/p/yt/mstate"];

guest();
assert.equal(L.hasLib(), true);
assert.equal(await L.moveToAccount("anna", post), true);
assert.deepEqual(paths(), ALL);
assert.equal(sent[0][1].lib.hist[0].id, id);
assert.deepEqual(sent[0][1].lib.pos[id], [10, 100, 5]);
assert.deepEqual(sent[2][1].lists.likes, [song]);
assert.equal(L.hasLib(), false);                       // not for the next account here
sent = [];
assert.equal(await L.moveToAccount("anna", post), false);
assert.deepEqual(sent, []);                            // the account's own copy of its music isn't sent again

// a server that fails: nothing lost, tried again
for (const p of ALL) {
  guest(); fail = p;
  await L.moveToAccount("anna", post);
  assert.equal(box.get("yt.wasGuest"), "1", p);
  assert.equal(L.hasLib(), p !== ALL[2], p);   // (the library itself had gone through before the music lists)
  fail = ""; sent = [];
  await L.moveToAccount("anna", post);
  assert.ok(paths().includes("/api/p/yt/mstate"), p);
  assert.equal(L.hasLib(), false, p);
}

// signed in before with an earlier version (which left its copy here), then without an account again: moved too
guest(); box.set("tubehaus-lib-moved:anna", "1");
assert.equal(await L.moveToAccount("anna", post), true);
guest(); box.set("tubehaus-lib-moved:anna", "1"); box.delete("yt.wasGuest");
assert.equal(await L.moveToAccount("anna", post), false);

// signing out: only lists the server has are taken out
box.set("yt.hidden", "[1]"); box.set("yt.hiddenUp", "true"); box.set("yt.blockedCh", "{}");
L.forgetAccount(false);
assert.deepEqual([box.has("yt.hidden"), box.has("yt.blockedCh"), box.has("yt.music.likes")], [false, true, true]);
L.forgetAccount(true);
assert.equal(box.has("yt.music.likes"), false);
console.log("Guest to account: ok");
