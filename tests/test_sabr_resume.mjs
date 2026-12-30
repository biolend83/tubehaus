// node tests/test_sabr_resume.mjs: a piece cut off halfway goes on from where it stopped (server/sabr/resume.mjs), against a
// server that speaks YouTube's format (UMP) as recorded: the answer's header says from which byte, and only the rest comes
import assert from "node:assert/strict";
import { SabrStream, VideoPlaybackAbrRequest } from "../server/sabr/vendor-sabr.mjs";
import { resumable } from "../server/sabr/resume.mjs";
const cat = (...a) => new Uint8Array(a.flatMap((x) => [...x]));
const vi = (n) => { const o = []; n = BigInt(n); do { let b = Number(n & 127n); n >>= 7n; if (n) b |= 128; o.push(b); } while (n); return o; };
const int = (f, n) => [...vi(f << 3), ...vi(n)], raw = (f, b) => [...vi((f << 3) | 2), ...vi(b.length), ...b], str = (f, s) => raw(f, new TextEncoder().encode(s));
const size = (n) => n < 128 ? [n] : n < 16384 ? [128 | (n & 63), n >> 6] : [0xe0 | 0, n & 255, (n >> 8) & 255, (n >> 16) & 255].slice(0, 0).concat([0xf0, n & 255, (n >> 8) & 255, (n >> 16) & 255, n >>> 24]);
const part = (type, b) => [...size(type), ...size(b.length), ...b];
const V = "aaaaaaaaaaa", N = 3, LEN = 50000, fmt = (itag) => [...int(1, itag), ...int(2, 7)];
const piece = (i) => Uint8Array.from({ length: LEN }, (_, k) => (k * 31 + i * 7) & 255);
const init = (itag, mime) => part(42, [...str(1, V), ...raw(2, fmt(itag)), ...int(4, N), ...str(5, mime), ...int(9, N * 5000), ...int(10, 1000)]);
const head = (i, from, len = LEN) => part(20, [...int(1, 1), ...str(2, V), ...int(3, 137), ...int(4, 7), ...int(6, from ? 999 : 1000 + (i - 1) * LEN), ...int(9, i), ...int(11, (i - 1) * 5000), ...int(12, 5000), ...raw(13, fmt(137)), ...int(14, len), ...(from ? int(17, from) : [])]);
const media = (b) => part(21, [1, ...b]), end = part(22, [1]);

async function play(answer) {
  const asked = [], said = [];
  const stream = new SabrStream({
    videoId: V, serverAbrStreamingUrl: "https://r1---sn-x.googlevideo.com/videoplayback?expire=9999999999", videoPlaybackUstreamerConfig: "AAAA",
    clientInfo: { clientName: 1 },
    formats: [{ itag: 137, lastModified: "7", mimeType: "video/mp4", bitrate: 9, height: 1080, width: 1920, hasVideo: true, hasAudio: false }, { itag: 140, lastModified: "7", mimeType: "audio/mp4", bitrate: 1, hasAudio: true, hasVideo: false }],
    fetchFunction: async (_, o) => {
      const p = VideoPlaybackAbrRequest.decode(new Uint8Array(o.body)), part = p.partialSegments;
      asked.push(part.map((x) => [x.formatId.itag, x.sequenceNumber, x.offsetFromStartOfSegment, x.timeRange.startTicks]));
      const a = answer(asked.length, part[0], Math.max(0, ...p.bufferedRanges.filter((b) => b.formatId.itag === 137).map((b) => b.endSegmentIndex)));
      if (a.fails) throw new TypeError("no connection");
      const b = Uint8Array.from(a.b);
      let i = 0;
      return new Response(new ReadableStream({ pull(c) { if (i < b.length) c.enqueue(b.slice(i, i += 6000)); else if (a.cut) c.error(new TypeError("cut")); else c.close(); } }), { headers: { "content-type": "application/vnd.yt-ump" } });
    },
  });
  stream.logger.setLogLevels(0);
  stream.on("error", () => {});
  resumable(stream, (h, n) => said.push([h.segmentNum, n, +h.segmentByteRangeStart]));
  const heads = [], sb = stream.segmentBuffer, fin = sb.finalizeSegment.bind(sb);
  sb.finalizeSegment = (id) => { const h = sb.pendingSegments.get(id)?.mediaHeader, ok = fin(id); if (ok) heads.push([h.segmentNum, +h.segmentByteRangeStart]); return ok; };
  const { videoStream } = stream.start({ videoFormat: stream.formats[0], audioFormat: stream.formats[1], enabledTrackTypes: 2, maxRetries: 6 });
  const r = videoStream.getReader(), got = [];
  const stop = setTimeout(() => stream.abort().catch(() => {}), 12000);
  try { for (;;) { const { done, value } = await r.read(); if (done) break; got.push(value); if (got.length === N) break; } } finally { clearTimeout(stop); await stream.abort().catch(() => {}); }
  assert.deepEqual(Buffer.from(cat(...got)), Buffer.from(cat(piece(1), piece(2), piece(3))), "every byte once, in order");
  assert.deepEqual(heads, [[1, 1000], [2, 51000], [3, 101000]], "each piece at its own place in the file");
  return { asked, said };
}
const whole = (i) => [...head(i, 0), ...media(piece(i)), ...end], I = init(137, "video/mp4");
const cutAt2 = [...I, ...whole(1), ...head(2, 0), ...media(piece(2).slice(0, 20000)), ...media(piece(2).slice(20000, 32000))];

// what YouTube does: the rest alone (the header's length: of the whole piece, or of what is still to come)
const runs = [LEN, 18000].map((len) => play((n, p) => n === 1 ? { b: cutAt2, cut: true } : { b: [...I, ...head(2, p.offsetFromStartOfSegment, len), ...media(piece(2).slice(p.offsetFromStartOfSegment)), ...end, ...whole(3)] })
  .then(({ asked, said }) => { assert.deepEqual(asked.slice(0, 2), [[], [[137, 2, 32000, "5000"]]]); assert.deepEqual(said, [[2, 32000, 51000]]); }));
// it sends the whole piece instead: that one counts
runs.push(play((n) => n === 1 ? { b: cutAt2, cut: true } : { b: [...I, ...whole(2), ...whole(3)] }).then(({ said }) => assert.deepEqual(said, [])));
// cut off a second time: from the later place
runs.push(play((n, p) => n === 1 ? { b: cutAt2, cut: true } : n === 2 ? { b: [...I, ...head(2, 32000), ...media(piece(2).slice(32000, 41000))], cut: true }
  : { b: [...I, ...head(2, p.offsetFromStartOfSegment), ...media(piece(2).slice(41000)), ...end, ...whole(3)] })
  .then(({ asked, said }) => { assert.equal(asked[2][0][2], 41000); assert.equal(said.length, 2); }));
// no connection for a while, and then an answer from another place: after two tries the whole piece is asked for
runs.push(play((n, p) => n === 1 ? { b: cutAt2, cut: true } : n === 2 ? { fails: true } : p ? { b: [...I, ...head(2, 100), ...media(piece(2).slice(100)), ...end] } : { b: [...I, ...whole(2), ...whole(3)] })
  .then(({ asked, said }) => { assert.deepEqual(asked.map((a) => a.length), [0, 1, 1, 0]); assert.deepEqual(said, []); }));
// nothing cut: nothing is asked for differently
runs.push(play(() => ({ b: [...I, ...whole(1), ...whole(2), ...whole(3)] })).then(({ asked }) => assert.deepEqual(asked[0], [])));
await Promise.all(runs);
console.log("cut-off pieces go on: ok");
process.exit(0);
