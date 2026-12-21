// node tests/test_buffer_seek.mjs
import assert from "node:assert/strict";
import { fitBufferRange, createSeekCoalescer } from "../web/y/buffer.js";

// Normal 1080p (~5 Mbps): keeps full 30s back-buffer and 120s ahead
assert.deepEqual(fitBufferRange(5e6), { goal: 120, behind: 30 });

// High-bitrate 4K (~25 Mbps, ~38s MSE budget): keeps >= 15s back-buffer without exceeding budget
const b4k = fitBufferRange(25e6);
assert.ok(b4k.behind >= 15, `expected >= 15s behind, got ${b4k.behind}`);
assert.ok(b4k.goal + b4k.behind <= Math.floor((120e6 * 8) / 25e6));

// Very high bitrate 8K (~58 Mbps, ~16s MSE budget): stays under budget without starving goal
const b8k = fitBufferRange(58e6);
assert.ok(b8k.behind >= 3 && b8k.goal >= 8);
assert.ok(b8k.goal + b8k.behind <= Math.floor((120e6 * 8) / 58e6));

// TV devices stay capped at 10s behind / 20s ahead
assert.deepEqual(fitBufferRange(5e6, { tvDevice: true }), { goal: 20, behind: 10 });

// Data saver caps ahead at 30s
assert.deepEqual(fitBufferRange(5e6, { dataSaver: true }), { goal: 30, behind: 30 });

// Explicit user Buffer ahead setting is respected within MSE budget
assert.equal(fitBufferRange(5e6, { bufferSetting: 60 }).goal, 60);

// Seek coalescer: rapid relative taps accumulate and commit once
const commits = [];
let nextId = 1;
const timers = new Map();
const fakeSet = (fn) => {
  const id = nextId++;
  timers.set(id, fn);
  return id;
};
const fakeClear = (id) => timers.delete(id);
const flush = () => {
  for (const [id, fn] of [...timers.entries()]) {
    timers.delete(id);
    fn();
  }
};

const c = createSeekCoalescer((t) => commits.push(t), { setTimer: fakeSet, clearTimer: fakeClear });
c.schedule(100, -5, 0, 200);
c.schedule(100, -5, 0, 200);
c.schedule(100, -5, 0, 200);
assert.equal(commits.length, 0);
assert.equal(c.pending(), true);
assert.equal(timers.size, 1);

// Flush pending timer: single jump to 85
flush();
assert.deepEqual(commits, [85]);
assert.equal(c.pending(), false);

// Clamps to [lo, hi] and cancels cleanly
c.schedule(5, -10, 0, 200);
c.schedule(5, -10, 0, 200);
flush();
assert.deepEqual(commits, [85, 0]);

c.schedule(50, -5, 0, 200);
c.cancel();
assert.equal(c.pending(), false);
assert.equal(timers.size, 0);

console.log("buffer & seek OK");
