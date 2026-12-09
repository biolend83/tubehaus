// node tests/test_speed.mjs
import assert from "node:assert/strict";
import { SPEEDS, startRate, isPick, readPick } from "../web/y/speed.js";

// the player's speeds, normal among them
assert.ok(SPEEDS.includes(1) && SPEEDS.includes(2));

// a video starts at the default speed (#367): a pick on another video doesn't carry over
assert.equal(startRate("B", 1, { id: "A", r: 1.5 }), 1);
assert.equal(startRate("B", 1.25, { id: "A", r: 1.5 }), 1.25);
assert.equal(startRate("B", 1.25, null), 1.25);
// the same video again (a reload after an error, the page reloaded): its pick
assert.equal(startRate("A", 1, { id: "A", r: 1.5 }), 1.5);
// a default from an older or hand-written setting: a number in a string works, nonsense is normal speed
assert.equal(startRate("A", "1.5", null), 1.5);
for (const d of [0, -1, "", "x", null, undefined, NaN, Infinity]) assert.equal(startRate("A", d, null), 1, String(d));
// a broken pick falls back to the default
assert.equal(startRate("A", 1.25, { id: "A", r: 0 }), 1.25);
assert.equal(startRate("A", 1.25, { id: "A", r: "x" }), 1.25);

// a pick: a rate the viewer changed while watching
assert.equal(isPick(1.5, 1), true);
assert.equal(isPick(1, 1.5), true);   // back to normal is a pick too
// not a pick: while loading, held down for 2x, the rate the load set (a late event), 0 (waiting for data)
assert.equal(isPick(1.5, 1, { loading: true }), false);
assert.equal(isPick(2, 1, { held: true }), false);
assert.equal(isPick(1.25, 1.25), false);
assert.equal(isPick(0, 1.5), false);
assert.equal(isPick(NaN, 1), false);

// the pick in sessionStorage
assert.deepEqual(readPick(JSON.stringify({ id: "dQw4w9WgXcQ", r: 1.75 })), { id: "dQw4w9WgXcQ", r: 1.75 });
// an older plain number, nothing stored, or junk: no pick
for (const s of ["1.5", null, "", "{", "[]", '{"id":1,"r":2}', '{"id":"A","r":0}', '{"id":"A"}']) assert.equal(readPick(s), null, String(s));

console.log("speed OK");
