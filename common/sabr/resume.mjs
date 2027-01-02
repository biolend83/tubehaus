// (the same file as server/sabr/resume.mjs on main)
// A piece that was cut off halfway (the connection dropped, or its tunnel was made anew) goes on from where it stopped:
// the next request says how many of its bytes came (partial_segment), and YouTube sends only the rest, as its own player
// does. The library asks for the whole piece again, up to some ten megabytes at 4K.
import { VideoPlaybackAbrRequest } from "googlevideo/protos";
const TRIES = 2;      // asked for the rest this often, then for the whole piece as before

const key = (h) => (h.formatId?.itag ?? h.itag) + "|" + (h.formatId?.xtags ?? h.xtags ?? "") + "|" + h.segmentNum;
const bytes = (chunks) => chunks.reduce((n, c) => n + c.length, 0);

/** makes a SabrStream go on with cut-off pieces; say(h, kept) is told when one does. Before start() */
export function resumable(stream, say = () => {}) {
  const sb = stream.segmentBuffer, build = stream.buildRequestBody.bind(stream), queue = sb.queueMediaHeader.bind(sb);
  let cut = null;      // { h: its header, chunks, n: how many bytes, asked }
  stream.buildRequestBody = (...a) => {
    for (const p of [...sb.pendingSegments.values()].sort((x, y) => x.startTimeMs - y.startTimeMs)) {
      const h = p.mediaHeader, n = bytes(p.bufferedChunks), all = +(h.segmentLengthBytes || 0);
      // (without its length nothing could tell whether it came whole)
      if (h.isInitializationSegment || !(h.segmentNum > 0) || !n || !(all > n)) continue;
      cut = { h, chunks: p.bufferedChunks, n, asked: cut && key(cut.h) === key(h) && cut.n === n ? cut.asked : 0 };
      break;
    }
    sb.pendingSegments.clear();        // (of the answer before: this one's headers have the same numbers)
    if (cut && cut.asked++ >= TRIES) cut = null;
    const body = build(...a);
    if (!cut) return body;
    const h = cut.h, start = String(h.startMs ?? 0);
    const part = VideoPlaybackAbrRequest.encode({
      initializationFormatIds: [], bufferedRanges: [], selectedAudioFormatIds: [], selectedVideoFormatIds: [], selectedCaptionFormatIds: [], ssapPlaybackInfos: [], field1000: [],
      partialSegments: [{
        formatId: h.formatId ?? { itag: h.itag, lastModified: h.lmt, xtags: h.xtags }, lmt: h.segmentLmt, sequenceNumber: h.segmentNum,
        timeRange: { startTicks: start, durationTicks: String(h.durationMs ?? 0), timescale: 1000 }, offsetFromStartOfSegment: cut.n,
      }],
    }).finish();
    const out = new Uint8Array(body.length + part.length);      // (two messages one after the other are one with the fields of both)
    out.set(body); out.set(part, body.length);
    return out;
  };
  sb.queueMediaHeader = (h) => {
    const from = +(h.offsetFromStartOfSegment || 0), id = h.headerId ?? 0;
    if (!from) {
      if (cut && !h.isInitializationSegment && key(cut.h) === key(h)) cut = null;      // it sends the whole piece
      return queue(h);
    }
    const c = cut && key(cut.h) === key(h) && cut.n === from ? cut : null;
    if (!c) return void sb.pendingSegments.delete(id);         // the end of a piece whose beginning isn't here
    cut = null;
    // the header is the piece's own again: its place in the file and its length are what everything goes by
    queue({ ...h, segmentByteRangeStart: c.h.segmentByteRangeStart, segmentLengthBytes: c.h.segmentLengthBytes, startMs: c.h.startMs, durationMs: c.h.durationMs, timeRange: c.h.timeRange });
    const p = sb.pendingSegments.get(id);
    if (!p) return;
    p.bufferedChunks = [...c.chunks];
    p.loadedLengthBytes = c.n;
    say(c.h, c.n);
  };
  return stream;
}
