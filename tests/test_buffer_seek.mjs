// node tests/test_buffer_seek.mjs
import assert from "node:assert/strict";
import { fitBufferRange } from "../web/y/buffer.js";

// Normal 1080p (~5 Mbps): keeps full 30s back-buffer and 120s ahead
assert.deepEqual(fitBufferRange(5e6), { goal: 120, behind: 30 });

// High-bitrate 4K (~25 Mbps, ~38s MSE budget): keeps 15s back-buffer without exceeding budget
assert.deepEqual(fitBufferRange(25e6), { goal: 23, behind: 15 });

// ~35 Mbps (~27s MSE budget): keeps 15s back-buffer and allocates remaining 12s ahead
assert.deepEqual(fitBufferRange(35e6), { goal: 12, behind: 15 });

// Very high bitrate 8K (~58 Mbps, ~16s MSE budget): stays under budget with >= 8s ahead
const b8k = fitBufferRange(58e6);
assert.ok(b8k.behind >= 3 && b8k.goal >= 8);
assert.ok(b8k.goal + b8k.behind <= Math.floor((120e6 * 8) / 58e6));

// Extreme bitrate (~86 Mbps, ~11s MSE budget): reserves 8s forward minimum within budget
assert.deepEqual(fitBufferRange(86e6), { goal: 8, behind: 3 });

// TV devices stay capped at 10s behind / 20s ahead, including at 25 Mbps
assert.deepEqual(fitBufferRange(5e6, { tvDevice: true }), { goal: 20, behind: 10 });
assert.deepEqual(fitBufferRange(25e6, { tvDevice: true }), { goal: 20, behind: 10 });

// Data saver caps ahead at 30s
assert.deepEqual(fitBufferRange(5e6, { dataSaver: true }), { goal: 30, behind: 30 });

// Explicit user Buffer ahead setting wins first; extra back-buffer uses remaining capacity
assert.deepEqual(fitBufferRange(5e6, { bufferSetting: 60 }), { goal: 60, behind: 30 });
assert.deepEqual(fitBufferRange(25e6, { bufferSetting: 30 }), { goal: 30, behind: 8 });

console.log("buffer & seek OK");
