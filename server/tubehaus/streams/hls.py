"""Ordinary videos as HLS, for Apple's players."""
import base64
import json
import re
import threading
import time
import urllib.parse

from .video_cache import VID_FRESH, VID_STALE, vid_cache, vid_fetch_once, vid_lk

# ---------- HLS for ordinary videos (the iPad/iPhone app) ----------
# Apple's player plays HLS, not DASH, and YouTube's own HLS is only handed to its
# iOS client. The same MP4 streams the DASH manifest lists work as HLS too: each
# format's index (sidx box) gives its segments as byte ranges of the one file,
# fetched through this server's stream proxy like everything else.
HLS_KEEP = 300
hls_cache = {}         # (id, itag) -> (ts, playlist text, or what makes it)
hls_lk = threading.Lock()
hls_wait = {}          # (id, itag) -> Event: an in-flight build shared between warmup and client requests
HLS_WAIT_TIMEOUT = 65  # longer than _video_json + 30s gv_open so a follower does not duplicate an active build


def _video_json_whole(vid):
    key = "/api/v1/videos/" + vid
    now = time.time()
    with vid_lk:
        # the streams are the same in every language (?hl=): any full copy will do, the newest. Else the quick one
        # (?fast=1, the same streams without the watch page), so the player's list of qualities doesn't wait for
        # YouTube's watch page when the player started on the quick answer
        # (not an answer cut down to some ?fields=: it may have no streams at all)
        hits = [("fast=1" not in k, h) for k, h in vid_cache.items()
                if k.split("?")[0] == key and "fields" not in urllib.parse.parse_qs(urllib.parse.urlsplit(k).query) and now - h[0] < VID_STALE]
        hit = max(hits, key=lambda x: (x[0], x[1][0]), default=(False, None))[1]
    code, body = (hit[1], hit[2]) if hit else vid_fetch_once(key)
    if code != 200:
        raise ValueError("HTTP %d" % code)
    return json.loads(body)


def _companion_url_plain(url):
    """a googlevideo.com stream address as this server's proxy path for it (/companion/videoplayback, the path
    Invidious' companion used, so the apps' server mode finds it where it always did)"""
    if url.startswith("/"):
        return url        # already on this server (/companion/sabr)
    u = urllib.parse.urlsplit(url)
    return "/companion/videoplayback?%s&host=%s" % (u.query, u.netloc)


def _qarg(url, name):
    """name's first non-empty value in url's query, decoded as parse_qs does, without parsing the other parameters
    (a stream address has about 40)"""
    m = re.search(r"(?:^|&)%s=([^&]+)" % re.escape(name), (url or "").split("#", 1)[0].partition("?")[2])
    return urllib.parse.unquote_plus(m.group(1)) if m else ""


def _atrack(f):
    """an audio format's track: {"id", "lang", "kind" (original, dubbed, dubbed-auto, descriptive), "orig", "drc", "name"}.
    From audioTrack when YouTube gives it, else from the stream's xtags (acont=dubbed:lang=ko, drc=1 = stable volume, vb=1 = voice boost;
    isDrc too, as a SABR URL has no readable tags)."""
    raw = _qarg(f.get("url"), "xtags")
    # readable tags (acont=dubbed:lang=ko), else base64 ones (a SABR URL's; the "=" of their padding isn't a tag)
    x = dict(p.split("=", 1) for p in raw.split(":") if "=" in p.rstrip("=")) or _xtags(raw) or _xtags(f.get("xtags") or "")
    t = f.get("audioTrack") or {}
    tid = t.get("id") or ""
    lang = x.get("lang") or tid.split(".")[0]
    # YouTube marks the track in the request's language as the default (a Korean dub when asked in Korean):
    # the tags say which one is the original, else the id (".4" the original, ".3" a dub), the default flag last
    dflt = t.get("isDefault", t.get("audioIsDefault"))
    dflt = dflt is True or dflt == "true"
    kind = x.get("acont") or ("original" if tid.endswith(".4") else "dubbed" if tid.endswith(".3") else
                              "original" if dflt else "dubbed" if t else "")
    return {"id": tid or ("%s.%s" % (lang, kind) if lang else ""), "lang": lang, "kind": kind,
            "orig": kind == "original" or not lang, "drc": "1" in (x.get("drc"), x.get("vb")) or f.get("isDrc") is True or f.get("isVb") is True,
            "name": t.get("displayName") or ""}


def _xtags(b64):
    """a format's "xtags" field (url-safe base64 of key/value pairs, as on SABR formats whose URL has none) as a dict"""
    out = {}
    try:
        b = base64.urlsafe_b64decode(b64 + "=" * (-len(b64) % 4))

        def varint(i):
            r = sh = 0
            while True:
                c = b[i]; i += 1; r |= (c & 0x7f) << sh
                if c < 0x80:
                    return r, i
                sh += 7
        i = 0
        while i < len(b):
            tag, i = varint(i)
            n, i = varint(i)
            end, j, kv = i + n, i, {}
            if tag & 7 != 2:
                break
            while j < end:
                t2, j = varint(j)
                m, j = varint(j)
                kv[t2 >> 3] = b[j:j + m].decode("utf-8", "replace"); j += m
            i = end
            if 1 in kv:
                out[kv[1]] = kv.get(2, "")
    except Exception:
        pass
    return out


def _mp4_ranges(head):
    """(init, index) byte ranges ("0-740", "741-56188") from the first bytes of an MP4 stream: everything up to
    the end of its moov box, then its sidx box; None when they aren't both there"""
    p, init, index = 0, None, None
    while p + 8 <= len(head):
        size, kind = int.from_bytes(head[p:p + 4], "big"), head[p + 4:p + 8]
        if size == 1 and p + 16 <= len(head):
            size = int.from_bytes(head[p + 8:p + 16], "big")
        if size < 8:
            return None
        if kind == b"moov":
            init = "0-%d" % (p + size - 1)
        elif kind == b"sidx":
            index = "%d-%d" % (p, p + size - 1)
            break
        p += size
    return (init, index) if init and index else None


# ---------- a live stream that has just ended ----------
# Until YouTube has made an ordinary video of it (minutes to hours), its formats are still the live stream's pieces:
# without an index, and asked for whole they never answer. By number (&sq=0, 1, 2...) each comes at once, a small file
# of its own that starts with the format's header. Every format has the same pieces, all of (nearly) the same length.
SQ_FRESH, SQ_TRIES = 600, 3
sq_cache = {}          # id -> (ts, {"first", "last", "secs"})


def ended_live(d):
    """d is a stream that has just ended and has only its live pieces"""
    fs = [f for f in d.get("adaptiveFormats") or [] if f.get("url")]
    return bool(d.get("isPostLiveDvr") and fs) and not any(f.get("index") for f in fs) and fs[0]["url"].startswith("https://")


def _sq_open(f, n, rng=None):
    from .googlevideo import gv_open
    return gv_open("%s&sq=%d" % (f["url"], n), rng, 8)


def sq_pieces(d):
    """an ended stream's pieces: the numbers of the first and the last one, and the seconds each lasts"""
    vid, now = d.get("videoId"), time.time()
    hit = sq_cache.get(vid)
    if hit and now - hit[0] < SQ_FRESH:
        return hit[1]
    # (an audio format's first piece: the smallest)
    fs = sorted((f for f in d["adaptiveFormats"] if f.get("url")), key=lambda f: not (f.get("type") or "").startswith("audio/"))
    err = None
    for f in fs[:SQ_TRIES]:
        try:
            r = _sq_open(f, 0, "bytes=0-1023")
            r.read()
            last, at = int(r.headers["X-Head-Seqnum"]), int(r.headers["X-Head-Time-Millis"]) / 1000    # the last one's start
            if last < 1 or at <= 0:
                raise ValueError("no pieces")
        except Exception as ex:
            err = ex
            continue
        secs = at / last
        # YouTube offers the last 12 hours of a longer stream: its length says how much
        n = int(d.get("lengthSeconds") or 0) / secs
        first = max(0, int(last + 1 - n)) if n and last + 1 - n > 3 else 0
        got = {"first": first, "last": last, "secs": secs}
        sq_cache[vid] = (now, got)
        for k in sorted(list(sq_cache), key=lambda k: sq_cache.get(k, (0,))[0])[:-200]:
            sq_cache.pop(k, None)
        return got
    raise ValueError("the ended stream's pieces: %s" % repr(err)[:80])


def _fill_ranges(d):
    """Some recordings come without YouTube's initRange/indexRange for their formats (#86), and the HLS and DASH
    lists need both: read them from each MP4 stream's first bytes."""
    todo = [f for f in d.get("adaptiveFormats") or [] if f.get("url") and not (f.get("init") and f.get("index"))
            and (f.get("type") or "").split(";")[0] in ("video/mp4", "audio/mp4")]
    if not todo or ended_live(d):
        return
    late = []                                            # formats that didn't answer in time: the others won't either

    def one(f):
        from ..core.logs_caches import log
        from .googlevideo import gv_open
        if len(late) >= 3:
            return
        try:
            got = _mp4_ranges(gv_open(f["url"], "bytes=0-262143", 10).read())
            if got:
                f["init"], f["index"] = got
        except Exception as ex:
            if isinstance(ex, TimeoutError):
                late.append(f)
            log("ranges", "itag %s: %s" % (f.get("itag"), repr(ex)[:80]), every=60)
    from concurrent.futures import ThreadPoolExecutor
    with ThreadPoolExecutor(6) as ex:
        list(ex.map(one, todo[:24]))


def _hls_formats(d):
    """(video formats, [the best AAC audio per language, the original first]) Apple's player can take: H.264 and AAC in MP4"""
    _fill_ranges(d)
    pieces = ended_live(d)
    fs = [f for f in d.get("adaptiveFormats") or [] if f.get("url") and (pieces or f.get("init") and f.get("index"))]
    video = [f for f in fs if (f.get("type") or "").startswith("video/mp4") and 'codecs="avc1' in f["type"]]
    best, drc_best = {}, {}
    for f in fs:
        if not (f.get("type") or "").startswith("audio/mp4"):
            continue
        t = _atrack(f)
        k = (t["lang"], t["kind"])
        target = drc_best if t["drc"] else best
        if k not in target or int(f.get("bitrate") or 0) > int(target[k].get("bitrate") or 0):
            target[k] = f
    for k, f in drc_best.items():
        best.setdefault(k, f)
    audio = sorted(best.values(), key=lambda f: not _atrack(f)["orig"])
    return video, audio


def _codecs(f):
    m = re.search(r'codecs="([^"]+)"', f.get("type") or "")
    return m.group(1) if m else ""


def hls_master(vid, h=0):
    """all qualities, or with h only the best one up to h high (so the player can't step down on its own)"""
    from ..youtube.client import HLS_WARM_POOL
    from ..core.workers import _video_json
    d = _video_json(vid)
    video, audios = _hls_formats(d)
    if not video or not audios:
        raise ValueError("no H.264/AAC streams")
    audio = audios[0]
    if h:
        def height(f):
            m = re.search(r"x(\d+)", f.get("size") or "")
            return int(m.group(1)) if m else 0
        fit = [f for f in video if height(f) <= h] or [min(video, key=height)]
        video = [max(fit, key=lambda f: (height(f), int(f.get("fps") or 0), int(f.get("bitrate") or 0)))]
    out = ["#EXTM3U", "#EXT-X-VERSION:7", "#EXT-X-INDEPENDENT-SEGMENTS"]
    # one audio per language, the original as the default; the device's own player lists them in its audio menu
    names = set()
    for a in audios:
        t = _atrack(a)
        if len(audios) == 1 or not t["lang"]:
            name, ref, lang = "Audio", a["itag"], ""
        else:
            name = t["name"] or t["lang"] + {"original": " (original)", "descriptive": " (audio description)"}.get(t["kind"], "")
            ref, lang = "%s-%s" % (a["itag"], t["lang"]), ',LANGUAGE="%s"' % t["lang"]
            if t["kind"] == "descriptive":
                ref += "-ad"
        if name in names:
            continue
        names.add(name)
        # only the original may be picked on its own: with AUTOSELECT on a dub, Safari starts in the dub of
        # the device's language instead (#233); the dubs stay in the list for the audio menu
        out.append('#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="%s"%s,DEFAULT=%s,AUTOSELECT=%s%s,URI="%s/%s.m3u8"' % (
            name.replace('"', "'"), lang, "YES" if a is audio else "NO", "YES" if a is audio else "NO",
            ',CHARACTERISTICS="public.accessibility.describes-video"' if t["kind"] == "descriptive" else "", vid, ref))
    for f in sorted(video, key=lambda f: int(f.get("bitrate") or 0)):
        bw = int(f.get("bitrate") or 0) + int(audio.get("bitrate") or 0)
        attrs = 'BANDWIDTH=%d,CODECS="%s,%s",AUDIO="a"' % (bw, _codecs(f), _codecs(audio))
        if f.get("size"):
            attrs += ",RESOLUTION=" + f["size"]
        if f.get("fps"):
            attrs += ",FRAME-RATE=%d" % int(f["fps"])
        out += ["#EXT-X-STREAM-INF:" + attrs, "%s/%s.m3u8" % (vid, f["itag"])]
    # Warm the selected video + default audio media playlists in parallel while the client parses the master playlist
    try:
        a0t = _atrack(audio)
        if len(audios) == 1 or not a0t["lang"]:
            aref = str(audio["itag"])
        else:
            aref = "%s-%s%s" % (audio["itag"], a0t["lang"], "-ad" if a0t["kind"] == "descriptive" else "")
        warm_tags = [str(video[0]["itag"]), aref]
        def _warm_hls(v, tag):
            try:
                hls_media(v, tag)
            except Exception:
                pass
        for tag in warm_tags:
            with hls_lk:
                hit = hls_cache.get((vid, tag))
                busy = (vid, tag) in hls_wait
            if not busy and (not hit or time.time() - hit[0] >= VID_FRESH):
                HLS_WARM_POOL.submit(_warm_hls, vid, tag)
    except Exception:
        pass
    return "\n".join(out) + "\n"


def _sidx(b):
    """[(size, duration in seconds)] and the offset of the first segment after the box, from an MP4 sidx box"""
    i = b.find(b"sidx")
    if i < 4:
        raise ValueError("no sidx box")
    box_end = i - 4 + int.from_bytes(b[i - 4:i], "big")
    p = i + 4
    version = b[p]
    p += 4 + 4                                           # version+flags, reference_ID
    scale = int.from_bytes(b[p:p + 4], "big"); p += 4
    n = 8 if version else 4
    p += n                                               # earliest_presentation_time
    first = int.from_bytes(b[p:p + n], "big"); p += n
    p += 2
    count = int.from_bytes(b[p:p + 2], "big"); p += 2
    refs = []
    for _ in range(count):
        size = int.from_bytes(b[p:p + 4], "big") & 0x7FFFFFFF
        dur = int.from_bytes(b[p + 4:p + 8], "big")
        refs.append((size, dur / scale))
        p += 12
    return refs, box_end + first


def dash_mpd(vid):
    """the DASH list of qualities for the web player, with every SDR video format: H.264 and AV1 (MP4)
    and VP9 (WebM). (The companion's list, used before the built-in engine, had only the MP4 ones.) HDR (VP9.2, BT.2020) is left out where the same size exists
    in SDR (HDR looks washed out on SDR screens); where it is the only one, as 8K often is, it stays."""
    from ..core.workers import _companion_url, _video_json
    d = _video_json(vid)
    _fill_ranges(d)
    sq = sq_pieces(d) if ended_live(d) else None
    fs = [f for f in d.get("adaptiveFormats") or [] if f.get("url") and (sq or f.get("init") and f.get("index"))]
    if not fs:
        raise ValueError("no streams")
    esc = lambda s: str(s).replace("&", "&amp;").replace('"', "&quot;").replace("<", "&lt;")
    sets, drc_sets = {}, {}                    # (kind, mime, track) -> [formats], in YouTube's order
    seen, drc_seen = set(), set()
    hdr = lambda f: "vp9.2" in (f.get("type") or "") or "BT2020" in str(f.get("colorInfo") or "")
    sdr_h = {f.get("size") for f in fs if (f.get("type") or "").startswith("video/") and not hdr(f)}
    for f in fs:
        mime = (f.get("type") or "").split(";")[0].strip()
        kind = mime.split("/")[0]
        if kind not in ("audio", "video"):
            continue
        if kind == "video" and hdr(f) and f.get("size") in sdr_h:   # HDR stays only where it's the sole one (often 8K)
            continue
        tr = _atrack(f) if kind == "audio" else {}
        key = (str(f.get("itag")), tr.get("id") or "")
        if tr.get("drc"):                      # YouTube's "stable volume" copy: keep only as fallback
            if key not in drc_seen:
                drc_seen.add(key)
                drc_sets.setdefault((kind, mime, tr.get("id") or ""), []).append(f)
            continue
        if key in seen:                        # (when the copy isn't marked: the second one of an itag)
            continue
        seen.add(key)
        sets.setdefault((kind, mime, tr.get("id") or ""), []).append(f)
    for gkey, group in drc_sets.items():
        sets.setdefault(gkey, group)
    out = ['<?xml version="1.0" encoding="utf-8"?>',
           '<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" minBufferTime="PT1.500S" profiles="urn:mpeg:dash:profile:isoff-main:2011" '
           'type="static" mediaPresentationDuration="PT%sS"><Period>' % (
               "%.3f" % ((sq["last"] - sq["first"] + 1) * sq["secs"]) if sq else int(d.get("lengthSeconds") or 0))]
    for n, ((kind, mime, tid), group) in enumerate(sorted(sets.items(), key=lambda x: x[0][0])):
        tr = _atrack(group[0]) if kind == "audio" else {}
        lang = ' lang="%s"' % esc(tr["lang"]) if tr.get("lang") else ""
        out.append('<AdaptationSet id="%d" mimeType="%s" contentType="%s" startWithSAP="1" subsegmentAlignment="true"%s>' % (n, mime, kind, lang))
        if kind == "audio":
            # the original is "main" (the player starts with it); dubs are "dub", audio description "description"
            role = "main" if tr["orig"] else "description" if tr["kind"] == "descriptive" else "dub"
            out.append('<Role schemeIdUri="urn:mpeg:dash:role:2011" value="%s"/>' % role)
            if tr.get("name"):
                out.append("<Label>%s</Label>" % esc(tr["name"]))
        for f in group:
            attrs = 'id="%s" bandwidth="%d" codecs="%s"' % (esc(f.get("itag")), int(f.get("bitrate") or 0), esc(_codecs(f)))
            if kind == "video":
                m = re.match(r"(\d+)x(\d+)", f.get("size") or "")
                if m:
                    attrs += ' width="%s" height="%s"' % m.groups()
                if f.get("fps"):
                    attrs += ' frameRate="%d"' % int(f["fps"])
            else:
                attrs += ' audioSamplingRate="%d"' % int(f.get("audioSampleRate") or 48000)
            out.append("<Representation %s>" % attrs)
            if kind == "audio":
                out.append('<AudioChannelConfiguration schemeIdUri="urn:mpeg:dash:23003:3:audio_channel_configuration:2011" value="%d"/>' % int(f.get("audioChannels") or 2))
            if sq:
                out.append('<SegmentTemplate media="%s&amp;sq=$Number$" startNumber="%d" timescale="1000000" duration="%d" '
                           'presentationTimeOffset="%d"/></Representation>' % (
                               esc(_companion_url(f["url"]).replace("$", "$$")), sq["first"], round(sq["secs"] * 1e6), round(sq["first"] * sq["secs"] * 1e6)))
                continue
            out.append("<BaseURL>%s</BaseURL>" % esc(_companion_url(f["url"])))
            out.append('<SegmentBase indexRange="%s"><Initialization range="%s"/></SegmentBase></Representation>' % (esc(f["index"]), esc(f["init"])))
        out.append("</AdaptationSet>")
    out.append("</Period></MPD>")
    return "\n".join(out) + "\n"


def _hls_media_build(vid, itag):
    from .googlevideo import gv_open
    from ..core.workers import _companion_url, _video_json
    d = _video_json(vid)
    pieces = ended_live(d)
    num, _, lang = itag.partition("-")
    ad = lang.endswith("-ad")
    lang = lang[:-3] if ad else lang
    cands = [f for f in d.get("adaptiveFormats") or [] if str(f.get("itag")) == num and (f.get("index") or pieces) and f.get("url")]
    if cands and (cands[0].get("type") or "").startswith("audio/"):
        tr = lambda f: _atrack(f)
        if lang:
            cands = [f for f in cands if tr(f)["lang"] == lang and (tr(f)["kind"] == "descriptive") == ad] or cands
        else:       # the bare reference is the original track (hls_master's default), even when its only copy is DRC
            cands.sort(key=lambda f: (not tr(f)["orig"], tr(f)["drc"]))
            first = tr(cands[0])
            cands = [f for f in cands if (tr(f)["lang"], tr(f)["kind"]) == (first["lang"], first["kind"])]
        cands = [f for f in cands if not tr(f)["drc"]] or cands     # within the track: a DRC copy only when it's the sole one
    f = cands[0] if cands else None
    if not f:
        raise ValueError("no such format")
    url = _companion_url(f["url"])
    if pieces:
        return _hls_text(_hls_keep(vid, itag, _hls_pieces(f, url, sq_pieces(d))))
    i0, i1 = (int(x) for x in f["index"].split("-"))
    init_end = int(f["init"].split("-")[1])
    refs, pos = _sidx(gv_open(f["url"], "bytes=%d-%d" % (i0, i1), 30).read())
    pos += i0                                            # the box was read from the index range's start
    out = ["#EXTM3U", "#EXT-X-VERSION:7", "#EXT-X-TARGETDURATION:%d" % max(1, int(max(r[1] for r in refs) + 0.999)),
           "#EXT-X-PLAYLIST-TYPE:VOD", "#EXT-X-INDEPENDENT-SEGMENTS",
           '#EXT-X-MAP:URI="%s",BYTERANGE="%d@0"' % (url, init_end + 1)]
    for size, dur in refs:
        out += ["#EXTINF:%.3f," % dur, "#EXT-X-BYTERANGE:%d@%d" % (size, pos), url]
        pos += size
    out.append("#EXT-X-ENDLIST")
    return _hls_keep(vid, itag, "\n".join(out) + "\n")


def _hls_pieces(f, url, sq):
    """the list of an ended stream's pieces; the header each starts with, from the first one. (What makes the list:
    with thousands of pieces it can be 12 MB, too much to keep.)"""
    head, p = _sq_open(f, sq["first"], "bytes=0-1023").read(), 0     # (more than the piece has would wait for more)
    while p + 8 <= len(head) and head[p + 4:p + 8] in (b"ftyp", b"moov"):
        p += max(8, int.from_bytes(head[p:p + 4], "big"))
    if not p:
        raise ValueError("no header in the stream's first piece")
    return lambda: _hls_pieces_text(url, sq, p)


def _hls_text(kept):
    return kept() if callable(kept) else kept


def _hls_pieces_text(url, sq, p):
    out = ["#EXTM3U", "#EXT-X-VERSION:7", "#EXT-X-TARGETDURATION:%d" % max(1, int(sq["secs"] + 1.999)),
           "#EXT-X-PLAYLIST-TYPE:VOD", "#EXT-X-MEDIA-SEQUENCE:%d" % sq["first"], "#EXT-X-INDEPENDENT-SEGMENTS",
           '#EXT-X-MAP:URI="%s&sq=%d",BYTERANGE="%d@0"' % (url, sq["first"], p)]
    for n in range(sq["first"], sq["last"] + 1):
        out += ["#EXTINF:%.3f," % sq["secs"], "%s&sq=%d" % (url, n)]
    out.append("#EXT-X-ENDLIST")
    return "\n".join(out) + "\n"


def _hls_keep(vid, itag, text):
    with hls_lk:
        hls_cache[(vid, itag)] = (time.time(), text)
        if len(hls_cache) > HLS_KEEP:
            for k in sorted(hls_cache, key=lambda k: hls_cache[k][0])[:len(hls_cache) - HLS_KEEP]:
                del hls_cache[k]
    return text


def hls_media(vid, itag):
    """one format's list; itag is "140", or "140-ko" / "140-en-ad" for one language of a dubbed audio format"""
    key = (vid, itag)
    for attempt in range(2):
        with hls_lk:
            hit = hls_cache.get(key)
            if hit and time.time() - hit[0] < VID_FRESH:
                return _hls_text(hit[1])
            ev = hls_wait.get(key)
            mine = ev is None
            if mine:
                ev = hls_wait[key] = threading.Event()
        if mine:
            try:
                return _hls_media_build(vid, itag)
            finally:
                with hls_lk:
                    hls_wait.pop(key, None)
                ev.set()
        if not ev.wait(HLS_WAIT_TIMEOUT):
            raise TimeoutError("HLS playlist build timed out")
        with hls_lk:
            hit = hls_cache.get(key)
        if hit and time.time() - hit[0] < VID_FRESH:
            return _hls_text(hit[1])
    raise RuntimeError("HLS playlist build failed")
