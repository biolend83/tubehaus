"""Live captions, transcribed with whisper.cpp."""
import os
import re
import subprocess
import threading
import time

from ..core import base
from ..core.base import LIVECC_ALT, WHISPER_BIN, WHISPER_MODEL
from ..core.logs_caches import log
from .ytdlp import live_entry
from ..streams.live_pull import live_pull

# ---------- live captions: YouTube gives none for live streams, so transcribe them ----------
# whisper.cpp + a small ggml model (base-q5_1 keeps up with real time on 2 ARM cores).
# Audio of the lightest variant is cut into ~10 s chunks (two segments); the text is
# stored per segment number (sq), relative to that segment's start. The player knows
# which sq it is playing and asks /api/p/live/<id>/cc.json for that range.
# A captioner stops 2 minutes after nobody asks for it.
LIVE_CC, LIVE_CC_LOCK = {}, threading.Lock()


def _livecc_engines():
    out = {}
    if WHISPER_BIN and WHISPER_MODEL:
        out["whisper"] = WHISPER_BIN
    for item in LIVECC_ALT.split(","):
        name, _, path = item.strip().partition("=")
        if re.fullmatch(r"[a-z0-9_-]{1,20}", name.strip()) and path.strip():
            out[name.strip()] = path.strip()
    return out


LIVECC_ENGINES = _livecc_engines()     # name -> program; the first is the default
CC_TAG = re.compile(r"(?:\s*(?:\[[^\[\]]*\]|\([^()]*\)|（[^（）]*）|【[^【】]*】|♪[^♪]*♪|\*[^*]*\*))+\s*")   # sound tags like [Music] (applause)
# phrases whisper invents over music or silence (mostly Korean broadcast sign-offs)
CC_JUNK = re.compile(r"^(감사합니다|시청해 ?주셔서 감사합니다|구독과 좋아요|자막 제공|"
                     r"Thanks? (you )?for watching|Subscribe|[.\-…♪\s]*)[.!]?$", re.I)


def _cc_time(t):
    h, m, rest = t.split(":")
    return int(h) * 3600 + int(m) * 60 + float(rest)


class LiveCaptioner:
    def __init__(self, vid, engine="whisper"):
        self.vid = vid
        self.engine = engine
        self.bin = LIVECC_ENGINES.get(engine) or WHISPER_BIN
        self.cues = {}          # sq -> [[start, end, text]] (seconds from the segment start)
        self.used = time.time()
        self.status = "starting"
        self.lag = None
        self.want = None        # the segment the viewer is watching: transcribe from there
        threading.Thread(target=self.run, name="cc-" + vid, daemon=True).start()

    def _itag(self):
        e = live_entry(self.vid)

        def bw(item):
            m = re.search(r"BANDWIDTH=(\d+)", item[1][0])
            return int(m.group(1)) if m else 1 << 40
        return min(e["variants"].items(), key=bw)[0]

    def run(self):
        # Transcription runs at about real-time speed, so starting where the viewer is
        # would always be one step late. Start 3 segments (~15 s) ahead of the viewer
        # and jump ahead again whenever it falls behind.
        itag, nxt = None, None
        fail_at, fails = None, 0
        while time.time() - self.used < 120:
            try:
                if itag is None:
                    itag = self._itag()
                pl = live_pull(self.vid, itag)
                pl.used = time.time()                      # keep the segments coming meanwhile
                want = self.want
                with pl.cond:
                    last = pl.last
                    if want is None:
                        want = last - 20
                    if nxt is None or nxt < want or nxt > want + 30:
                        nxt = min(want + 3, last - 1)
                    chunk = [k for k in (nxt, nxt + 1) if k in pl.segs]
                    data = {k: pl.segs[k][1] for k in chunk}
                    meta = {k: pl.meta.get(k, {}).get("dur") for k in chunk}
                if not chunk or chunk[0] != nxt:
                    if nxt < last - 3:
                        nxt += 1                            # a segment we never got: skip it
                    else:
                        time.sleep(1)
                    continue
                if len(chunk) < 2 and nxt + 1 >= last - 3:
                    time.sleep(1)                           # next segment still coming: wait to make 10 s
                    continue
                try:
                    self.transcribe(chunk, [data[k] for k in chunk], [meta.get(k) or 5.0 for k in chunk])
                    fails = 0
                except Exception as ex:
                    fails = fails + 1 if fail_at == nxt else 1
                    fail_at = nxt
                    if fails < 3:
                        raise                               # retried below, same chunk
                    log("livecc", f"{self.vid} sq {chunk[0]}-{chunk[-1]} skipped after {fails} failures: {repr(ex)[:120]}", every=0)
                    fails = 0
                nxt = chunk[-1] + 1
                self.lag = last - chunk[-1]
                self.status = "ok"
                for old in [k for k in self.cues if k < last - 80]:
                    del self.cues[old]
            except Exception as ex:
                self.status = "error"
                log("livecc", f"{self.vid} FAIL {repr(ex)[:160]}", every=30)
                time.sleep(3)
        with LIVE_CC_LOCK:
            if LIVE_CC.get((self.vid, self.engine)) is self:
                del LIVE_CC[(self.vid, self.engine)]
        log("livecc", f"{self.vid} {self.engine} stopped", every=0)

    def transcribe(self, sqs, blobs, durs):
        t0 = time.time()
        d = f"/var/tmp/tubehaus-cc-{self.vid}-{self.engine}"
        os.makedirs(d, exist_ok=True)
        wav = f"{d}/chunk.wav"
        r = subprocess.run(["ffmpeg", "-nostdin", "-v", "error", "-y", "-f", "mpegts", "-i", "pipe:0", "-vn",
                            "-ar", "16000", "-ac", "1", wav], input=b"".join(blobs), capture_output=True, timeout=30)
        if r.returncode != 0:
            raise RuntimeError("ffmpeg " + r.stderr.decode()[-120:])
        # one thread and a 768-frame audio window (~15 s instead of 30 s): same speed
        # on a 10 s chunk, never more than one core, and no 100 % CPU bursts
        r = subprocess.run(["nice", "-n", "10", self.bin, "-m", WHISPER_MODEL, "-f", wav, "-l", base.WHISPER_LANG,
                            "-t", "1", "-ac", "768", "-np", "-sns"], capture_output=True, timeout=60)
        if r.returncode != 0:     # e.g. a bad model path or a crash: no text is not "silence"
            raise RuntimeError("%s exit %d: %s" % (self.engine, r.returncode, r.stderr.decode("utf-8", "replace").strip()[-160:]))
        starts, acc = [], 0.0
        for dd in durs:
            starts.append(acc)
            acc += dd
        n = 0
        for line in r.stdout.decode("utf-8", "replace").splitlines():
            m = re.match(r"\[(\d+:\d+:[\d.]+) --> (\d+:\d+:[\d.]+)\]\s*(.*)$", line.strip())
            if not m:
                continue
            a, b, text = _cc_time(m.group(1)), _cc_time(m.group(2)), m.group(3).strip()
            text = re.sub(r"^[-–]\s*", "", text).strip()
            if not text or CC_JUNK.match(text) or CC_TAG.fullmatch(text):
                continue
            i = max(i for i, st in enumerate(starts) if st <= a + 0.01)   # the segment the line starts in
            self.cues.setdefault(sqs[i], []).append([round(a - starts[i], 2), round(b - starts[i], 2), text[:200]])
            n += 1
        log("livecc", f"{self.vid} {self.engine} sq {sqs[0]}-{sqs[-1]} {n} cues", t0, every=60)

    def get(self, lo, hi):
        self.used = time.time()
        self.want = lo
        return {str(k): v for k, v in self.cues.items() if lo <= k <= hi}


def live_cc(vid, engine=None):
    engine = engine if engine in LIVECC_ENGINES else next(iter(LIVECC_ENGINES), "whisper")
    with LIVE_CC_LOCK:
        c = LIVE_CC.get((vid, engine))
        if c is None:
            c = LIVE_CC[(vid, engine)] = LiveCaptioner(vid, engine)
        return c
