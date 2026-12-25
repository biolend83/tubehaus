"""Machine-translated subtitles, for videos that have none in your language."""
import json
import os
import re
import threading
import time
import urllib.parse
import urllib.request

from ..core import base
from ..core.base import LT, STATE
from ..core.logs_caches import log

# ---------- machine-translated subtitles ----------
SUBS = f"{STATE}/subs"
SUB_MAX = 1200                        # cues; longer videos get truncated, not dropped
SUB_PAR = 6                           # chunks translated at once
sub_busy, sub_busy_lk = {}, threading.Lock()   # (video, language) -> the translation under way
sub_part = {}                                  # (video, language) -> the VTT so far, original lines where not yet translated


def _inv(path, timeout=60):
    """an Invidious API path, answered by the built-in engine"""
    from ..streams.googlevideo import eng_json
    return eng_json(path, timeout)


def _vtt_cues(text):
    """[(timing line, [text lines])] in file order."""
    out, cur = [], None
    for line in text.replace("\r\n", "\n").split("\n"):
        if "-->" in line:
            cur = (line, [])
            out.append(cur)
        elif cur is not None:
            # only an empty line ends a cue: automatic captions start a line after a pause with " " (the empty top
            # line of two), and ending the cue there lost the words below it
            if line == "":
                cur = None
            elif line.strip():
                cur[1].append(line)
    return out


def _translate(lines, tl=base.SUB_LANG, on_chunk=None, sl="auto"):
    """Google first - a small local model turns "All right" into nonsense - and fall
    back to LibreTranslate (if configured) when Google refuses. Google's dict-chrome endpoint
    takes repeated q= parameters and answers one string per line, in order.
    (translate.googleapis.com/gtx often answers 429 from cloud addresses; this
    one does not.)"""
    UA = {"User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                        "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"}
    src = sl if isinstance(sl, str) and re.fullmatch(r"[A-Za-z]{2,3}(?:-[A-Za-z]{2,4})?", sl) else "auto"
    GOOGLE = "https://clients5.google.com/translate_a/t?client=dict-chrome-ex&sl=" + urllib.parse.quote(src) + "&tl=" + urllib.parse.quote(tl)

    def google(chunk):
        url = GOOGLE + "".join("&q=" + urllib.parse.quote(x) for x in chunk)
        if len(url) > 7000:
            raise ValueError("too long")
        r = json.loads(urllib.request.urlopen(
            urllib.request.Request(url, headers=UA), timeout=60).read())
        out = [x if isinstance(x, str) else (x[0] if x else "") for x in r]
        if len(out) != len(chunk):
            raise ValueError("line count %d != %d" % (len(out), len(chunk)))
        return out

    def libre(chunk):
        if not LT:
            return chunk
        body = json.dumps({"q": chunk, "source": src.split("-")[0].lower(), "target": tl,
                           "format": "text"}).encode()
        req = urllib.request.Request(LT + "/translate", data=body,
                                     headers={"Content-Type": "application/json"})
        t = json.loads(urllib.request.urlopen(req, timeout=120).read()).get("translatedText")
        return t if isinstance(t, list) and len(t) == len(chunk) else chunk

    engine = ["google"]

    def one(chunk):
        try:
            return google(chunk)
        except Exception as ex:
            log("sub", "google FAIL %s (falling back)" % repr(ex)[:70])
            engine[0] = "libretranslate"
            try:
                return libre(chunk)
            except Exception as ex2:
                log("sub", "libre FAIL %s" % repr(ex2)[:70])
                return chunk
    # a few chunks at once: one after another a long video took a minute and a half
    import concurrent.futures
    chunks = []
    i = 0
    while i < len(lines):
        start, chunk, size = i, [], len(GOOGLE)
        while i < len(lines) and len(chunk) < 20:
            q_len = 3 + len(urllib.parse.quote(lines[i]))
            if chunk and size + q_len > 6000:
                break
            size += q_len
            chunk.append(lines[i])
            i += 1
        chunks.append((start, chunk))
    parts = [None] * len(chunks)
    with concurrent.futures.ThreadPoolExecutor(SUB_PAR) as ex:
        futs = {ex.submit(one, c): i for i, (_, c) in enumerate(chunks)}
        for fu in concurrent.futures.as_completed(futs):
            i = futs[fu]
            parts[i] = fu.result()
            if on_chunk:
                on_chunk(chunks[i][0], parts[i])
    done = [x for part in parts for x in part]
    engine = engine[0]
    log("sub", "translated %d lines via %s" % (len(lines), engine), every=0)
    return done


# ---------- titles in the viewer's language ----------
# The web app can show video titles written in another script in the viewer's language (Settings ->
# Translate titles, off by default). The titles go to the translator the captions use, and the
# answers are kept, so a title is only ever asked once. Not on public instances.
TR_FILE = os.path.join(STATE, "titles-tr.json")      # {language: {title: its translation}}
TR_KEEP = 5000                                        # titles kept per language; the oldest go first
tr_lock = threading.Lock()
tr_mem = None
tr_saved = 0.0


def _translate_auto(lines, tl):
    """[(translation or None, answered)] for each line, whatever language it is in. None with
    answered=True: the line is in tl already (or came back unchanged). answered=False: the
    translator didn't answer, ask again another time."""
    UA = {"User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                        "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"}
    out, i = [], 0
    while i < len(lines):
        url = "https://clients5.google.com/translate_a/t?client=dict-chrome-ex&sl=auto&tl=" + urllib.parse.quote(tl)
        chunk = []
        while i < len(lines) and len(chunk) < 20:
            q = "&q=" + urllib.parse.quote(lines[i])
            if chunk and len(url) + len(q) > 6000:
                break
            url += q
            chunk.append(lines[i])
            i += 1
        try:
            r = json.loads(urllib.request.urlopen(urllib.request.Request(url, headers=UA), timeout=30).read())
            if not isinstance(r, list) or len(r) != len(chunk):
                raise ValueError("an answer of another length")
            for src, x in zip(chunk, r):
                text, lang = (x[0], x[1] if len(x) > 1 else "") if isinstance(x, list) and x else (x if isinstance(x, str) else "", "")
                same = str(lang).lower().split("-")[0] == tl.lower().split("-")[0]
                out.append((None if same or not text or text.strip() == src.strip() else str(text), True))
        except Exception as ex:
            log("tr", "titles FAIL %s" % repr(ex)[:80])
            out += [(None, False)] * len(chunk)
        if i < len(lines):
            time.sleep(0.2)
    return out


def titles_tr(b):
    """{"tl": "ko", "q": [titles]} -> {"t": [the same titles in that language]}; a title that is
    in that language already, or that couldn't be translated just now, comes back as it is."""
    from .ytdlp import jload, jsave
    global tr_mem, tr_saved
    tl, q = str(b.get("tl") or ""), b.get("q")
    if not re.fullmatch(r"[a-z]{2,3}(-[A-Za-z]{2,4})?", tl) or not isinstance(q, list):
        return 400, {"error": "Bad request"}
    q = [str(x)[:300] for x in q[:60]]
    with tr_lock:
        if tr_mem is None:
            d = jload(TR_FILE, {})
            tr_mem = {k: v for k, v in d.items() if isinstance(v, dict)} if isinstance(d, dict) else {}
        have = tr_mem.setdefault(tl, {})
        need = list(dict.fromkeys(x for x in q if x.strip() and x not in have))
    if need:
        got = _translate_auto(need, tl)
        with tr_lock:
            have = tr_mem.setdefault(tl, {})
            for src, (text, answered) in zip(need, got):
                if answered:
                    have[src] = text or src
            while len(have) > TR_KEEP:
                have.pop(next(iter(have)))
            if time.time() - tr_saved > 30:
                tr_saved = time.time()
                try:
                    jsave(TR_FILE, tr_mem)
                except OSError as ex:
                    log("tr", "save FAIL %s" % repr(ex)[:80])
    with tr_lock:
        have = tr_mem.get(tl, {})
        return 200, {"t": [have.get(x, x) for x in q]}


def sub_vtt(vid, tl=base.SUB_LANG):
    """Translated VTT for one video id, cached on disk. Asked again while it's being made (the
    player, the prefetch and a second tab often ask at once), it waits for that one."""
    key = (vid, tl)
    with sub_busy_lk:
        fut = sub_busy.get(key)
        mine = fut is None
        if mine:
            import concurrent.futures
            fut = sub_busy[key] = concurrent.futures.Future()
    if not mine:
        return fut.result(timeout=300)
    try:
        data = _sub_vtt(vid, tl)
        fut.set_result(data)
        return data
    except BaseException as ex:
        fut.set_exception(ex)
        raise
    finally:
        with sub_busy_lk:
            sub_busy.pop(key, None)


def _sub_vtt(vid, tl):
    from .ytdlp import cap_direct
    from ..youtube.tv_client import eng_caption
    from ..streams.googlevideo import eng_caption_list
    # both end up in a file name: only a video id and a language code may get through
    if not re.fullmatch(r"[\w-]{11}", vid) or not re.fullmatch(r"[a-z]{2}(-[A-Za-z]{2,4})?", tl):
        raise ValueError("bad video id or language")
    os.makedirs(SUBS, exist_ok=True)
    base = os.path.abspath(SUBS) + os.sep
    cache = os.path.normpath(os.path.join(base, "%s.%s.vtt" % (vid, tl)))
    if not cache.startswith(base):
        raise ValueError("bad cache path")
    if os.path.exists(cache):
        return open(cache, "rb").read()
    t0 = time.time()
    try:
        tracks = eng_caption_list(vid)
        # prefer English, else whatever the video has
        pick = next((c for c in tracks if (c.get("languageCode") or "").startswith("en")), None) \
            or (tracks[0] if tracks else None)
        if not pick:
            raise LookupError("This video has no captions to translate")
        raw = eng_caption(vid, pick["label"]).decode("utf-8", "replace")
        src = pick.get("languageCode", "?")
    except LookupError:
        raise
    except Exception:
        # refused (429): the English track straight from YouTube, as made by people, else the automatic one
        raw = None
        for lang, auto in (("en", False), ("en", True)):
            try:
                raw, src = cap_direct(vid, lang, auto).decode("utf-8", "replace"), lang
                break
            except Exception:
                pass
        if raw is None:
            raise ValueError("Couldn't get the captions")
    cues = _vtt_cues(raw)[:SUB_MAX]
    if not cues:
        raise ValueError("Couldn't read the captions")
    flat, idx = [], []
    for ci, (_, lines) in enumerate(cues):
        for li, ln in enumerate(lines):
            if ln.strip():
                idx.append((ci, li))
                flat.append(re.sub(r"<[^>]+>", "", ln).strip())
    def vtt():
        out = ["WEBVTT", ""]
        for timing, lines in cues:
            out += [timing] + lines + [""]
        return "\n".join(out).encode("utf-8")
    key = (vid, tl)

    def landed(at, texts):
        # the player shows what is translated while the rest is still on its way
        for (ci, li), text in zip(idx[at:at + len(texts)], texts):
            cues[ci][1][li] = text
        sub_part[key] = vtt()
    sub_part[key] = vtt()
    try:
        _translate(flat, tl, landed, sl=src)
    finally:
        sub_part.pop(key, None)
    data = vtt()
    tmp = cache + ".part"
    open(tmp, "wb").write(data)
    os.replace(tmp, cache)
    log("sub", "%s %s->%s %d cues" % (vid, src, tl, len(cues)), t0, every=0)
    return data
