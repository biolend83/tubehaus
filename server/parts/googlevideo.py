# TubeHaus server, part "googlevideo": loaded by tubehaus_server.py into its one namespace, in order
def gv_url(path):
    """/companion/videoplayback?<query>&host=<YouTube's host> (the stream addresses the web player and the apps use) ->
    YouTube's address of that stream, or None when it isn't one"""
    u = urllib.parse.urlsplit(path)
    q = urllib.parse.parse_qsl(u.query, keep_blank_values=True)
    host = next((v for k, v in q if k == "host"), "")
    if not re.fullmatch(r"[\w-]+(\.[\w-]+)*\.googlevideo\.com", host or ""):
        return None
    rest = urllib.parse.urlencode([(k, v) for k, v in q if k != "host"])
    return "https://%s/videoplayback?%s" % (host, rest)


def gv_agent(url):
    """the User-Agent of the client a stream address was made for (its c=): YouTube may refuse another one"""
    c = _qarg(url, "c") or ""
    for client, _cid, ua in ENG_PLAYERS + [ENG_VR]:
        if client["clientName"] == c:
            return ua
    return VIS_UA


def gv_open(url, rng=None, timeout=60):
    """one stream (a googlevideo.com address or our /companion/ path for it) through YT_PROXY, the address it was given to"""
    if url.startswith("/companion/sabr?"):
        m = re.search(r"&range=(\d+-\d*)$", url)
        if m:
            url, rng = url[:m.start()], "bytes=" + m.group(1)
        return sabr_get("/track?" + url.split("?", 1)[1], rng, timeout)
    if url.startswith("/"):
        url = gv_url(url) or ""
    if not url.startswith("https://"):
        raise ValueError("not a stream address")
    h = {"User-Agent": gv_agent(url), "Origin": "https://www.youtube.com", "Referer": "https://www.youtube.com/"}
    if rng:
        h["Range"] = rng
    return gv_fetch(url, h, timeout)


_gv_idle = {}                 # host -> [(when, connection)]: kept-open tunnels to googlevideo.com servers
# a stream YouTube sends slower than this (bytes a second, over GV_SLOW_S seconds of waiting for it) while more than
# GV_SLOW_LEFT bytes are still to come goes on over a new connection (#286)
GV_SLOW_S, GV_SLOW_BPS, GV_SLOW_LEFT = 3.0, 256e3, 1 << 20
_gv_lk = threading.Lock()
GV_KEEP, GV_IDLE_S = 6, 50    # per host; YouTube drops an idle connection after about a minute


def _gv_conn(host, timeout):
    now = time.time()
    with _gv_lk:
        kept = _gv_idle.get(host) or []
        while kept:
            at, c = kept.pop()
            if now - at < GV_IDLE_S and c.sock:
                c.timeout = timeout
                c.sock.settimeout(timeout)
                return c, True
            c.close()
    if YT_PROXY:
        ph, _, pp = YT_PROXY.rpartition(":")
        c = http.client.HTTPSConnection(ph, int(pp), timeout=timeout, context=TLS)
        c.set_tunnel(host, 443)
    else:
        c = http.client.HTTPSConnection(host, 443, timeout=timeout, context=TLS)
    return c, False


def _gv_keep(host, c):
    with _gv_lk:
        kept = _gv_idle.setdefault(host, [])
        if len(kept) < GV_KEEP:
            kept.append((time.time(), c))
            return
    c.close()


class _GvResp:
    """an answer on a kept-open connection; the connection goes back to the pool once the body is read to its end,
    and is closed if the reader stops early"""
    def __init__(self, url, host, c, r):
        self.url, self.host, self.c, self.r = url, host, c, r
        self.status = self.code = r.status
        self.headers = r.headers
        self.done = False

    def read(self, n=-1, _one=False):
        try:
            data = self.r.read1(n) if _one else self.r.read() if n is None or n < 0 else self.r.read(n)
        except Exception:
            self.close()
            raise
        # the whole body read: Python before 3.12 (the Docker image has 3.11) leaves an answer read with read1 open
        # at its end, so the connection never went back to the pool and every chunk paid for a new TLS connection
        if not self.done and (self.r.isclosed() or self.r.length == 0):
            self.r.close()
            self.done = True
            if self.r.will_close:
                self.c.close()
            else:
                _gv_keep(self.host, self.c)
        return data

    def read1(self, n=-1):
        # what has arrived (up to n), without waiting for all n: the player sees each piece as it comes
        return self.read(n, True)

    def geturl(self):
        return self.url

    def close(self):
        if not self.done:
            self.done = True
            self.c.close()

    def __enter__(self):
        return self

    def __exit__(self, *a):
        self.close()


def gv_fetch(url, headers, timeout=60):
    """GET a googlevideo.com stream on a kept-open tunnel (a new one costs ~150 ms of CONNECT + TLS through WARP,
    a kept one ~35 ms); redirects and anything odd go the old way. HTTPError like urllib for 4xx/5xx."""
    u = urllib.parse.urlsplit(url)
    host = u.hostname or ""
    if u.scheme != "https" or not host.endswith(".googlevideo.com"):
        return YT.open(urllib.request.Request(url, headers=headers), timeout=timeout)
    path = u.path + ("?" + u.query if u.query else "")
    for attempt in range(2):
        c, reused = _gv_conn(host, timeout)
        try:
            c.request("GET", path, headers=headers)
            r = c.getresponse()
        except (http.client.HTTPException, OSError):
            c.close()
            if reused and attempt == 0:
                continue
            raise
        if 300 <= r.status < 400:
            c.close()
            return YT.open(urllib.request.Request(url, headers=headers), timeout=timeout)
        resp = _GvResp(url, host, c, r)
        if r.status >= 400:
            body = resp.read()
            raise urllib.error.HTTPError(url, r.status, r.reason, r.headers, __import__("io").BytesIO(body))
        return resp
    raise OSError("no connection")


def eng_format_url(vid, itag):
    """YouTube's address of one format of a video (for downloads). A sound itag may come once per audio track (dubs,
    auto-dubs, stable volume), and YouTube does not always list the original first: the original track, not drc"""
    d = _video_json(vid)
    same = [f for f in (d.get("adaptiveFormats") or []) + (d.get("formatStreams") or []) if str(f.get("itag")) == str(itag) and f.get("url")]
    if not same:
        raise ValueError("no such format")
    for f in same:
        t = _atrack(f) if f.get("audioTrack") or "xtags=" in f["url"] else None
        if t and t["orig"] and not t["drc"]:
            return f["url"]
    for f in same:                                      # no original marked: at least not the stable-volume copy
        t = _atrack(f) if f.get("audioTrack") or "xtags=" in f["url"] else None
        if not t or not t["drc"]:
            return f["url"]
    return same[0]["url"]




def eng_format_size(vid, itag, url):
    """the byte size of one format: in its address (clen=), or, for one that has none there (a SABR format at
    /companion/sabr), in the format's own entry; None when neither says"""
    m = re.search(r"clen=(\d+)", url or "")
    if m:
        return int(m.group(1))
    try:
        d = _video_json(vid)
    except Exception:
        return None
    for f in (d.get("adaptiveFormats") or []) + (d.get("formatStreams") or []):
        if str(f.get("itag")) == str(itag) and f.get("url") == url:
            n = str(f.get("clen") or f.get("contentLength") or "")
            return int(n) if n.isdigit() and int(n) > 0 else None
    return None


def eng_json(path, timeout=None):
    """an Invidious API path as the JSON text Invidious would have sent (for the parts of this file that used to ask it)"""
    u = urllib.parse.urlsplit(path)
    code, obj = eng_api(u.path, dict(urllib.parse.parse_qsl(u.query)))
    if code != 200:
        raise EngError((obj or {}).get("error") or "HTTP %d" % code, code)
    return json.dumps(obj, ensure_ascii=False).encode()


def eng_caption_list(vid):
    """the caption tracks of a video: [{"label", "languageCode", "kind"}] (the original language's first)"""
    with eng_caps_lk:
        hit = eng_caps.get(vid)
    if not hit or time.time() - hit[0] > 3 * 3600:
        _video_json(vid)
        with eng_caps_lk:
            hit = eng_caps.get(vid)
    return [{"label": c["label"], "languageCode": c["language_code"], "kind": c["kind"],
             "url": "/companion/api/v1/captions/%s?label=%s" % (vid, urllib.parse.quote_plus(c["label"]))} for c in (hit[1] if hit else [])]
