# TubeHaus server, part "saved": loaded by tubehaus_server.py into its one namespace, in order
# ---------- videos kept on the server (#126): one file each in STATE/saved, listed in index.json ----------
saved_lock = threading.Lock()


def _saved_dir():
    return os.path.join(STATE, "saved")


def _saved_index():
    d = jload(os.path.join(_saved_dir(), "index.json"), {})
    return d if isinstance(d, dict) else {}


def saved_size():
    return sum(int(v.get("size") or 0) for v in _saved_index().values())


def saved_add(vid, path, ext, meta):
    """a finished download (path) kept as <id>.<ext> (a hard link where it can, else a copy)"""
    import shutil
    if not re.fullmatch(r"[\w-]{11}", vid) or ext not in ("mp4", "webm", "m4a"):
        raise ValueError("bad id or type")
    d = os.path.realpath(_saved_dir())
    os.makedirs(d, exist_ok=True)
    dst = os.path.realpath(os.path.join(d, f"{vid}.{ext}"))
    if not dst.startswith(d + os.sep):
        raise ValueError("bad id or type")
    tmp = dst + ".part"
    try:
        os.link(path, tmp)
    except OSError:
        shutil.copyfile(path, tmp)
    with saved_lock:
        idx = _saved_index()
        old = os.path.basename(str(idx.get(vid, {}).get("file") or ""))
        os.replace(tmp, dst)
        if old and old != os.path.basename(dst) and os.path.exists(os.path.join(d, old)):
            os.remove(os.path.join(d, old))
        idx[vid] = dict(meta, id=vid, file=os.path.basename(dst), size=os.path.getsize(dst), at=int(time.time()))
        jsave(os.path.join(d, "index.json"), idx)
    log("saved", f"{vid} kept {idx[vid]['size']}B", every=0)


def saved_list():
    items = sorted(_saved_index().values(), key=lambda v: -int(v.get("at") or 0))
    return {"items": [{k: v.get(k) for k in ("id", "title", "author", "authorId", "len", "height", "size", "at", "by", "file")} for v in items],
            "used": sum(int(v.get("size") or 0) for v in items), "max": SAVED_MAX_GB * 1_000_000_000}


def saved_del(b):
    vid = str(b.get("id") or "")
    if not re.fullmatch(r"[\w-]{11}", vid):
        return 400, {"error": "Bad request"}
    with saved_lock:
        idx = _saved_index()
        v = idx.pop(vid, None)
        if not v:
            return 404, {"error": "Not kept on the server"}
        f = os.path.join(_saved_dir(), os.path.basename(v.get("file") or ""))
        if os.path.isfile(f):
            os.remove(f)
        jsave(os.path.join(_saved_dir(), "index.json"), idx)
    return 200, {"ok": True}


def saved_file(vid):
    """(path, content type) of a kept video, or None"""
    if not re.fullmatch(r"[\w-]{11}", vid or ""):
        return None
    v = _saved_index().get(vid)
    if not v:
        return None
    f = os.path.join(_saved_dir(), os.path.basename(v.get("file") or ""))
    if not os.path.isfile(f):
        return None
    return f, "video/webm" if f.endswith(".webm") else "video/mp4"


def ytdl_gc():
    # Delete files two hours after they finished. A restart empties the job list, so
    # judge by each folder's last change instead (folders in use keep changing).
    try:
        names = os.listdir(YTDL_DIR)
    except FileNotFoundError:
        return
    for k in names:
        d = f"{YTDL_DIR}/{k}"
        j = ytdl_jobs.get(k)
        if j and j["status"] in ("download", "merge"):
            continue
        try:
            newest = max([os.path.getmtime(d)] + [os.path.getmtime(f"{d}/{f}") for f in os.listdir(d)])
        except OSError:
            continue
        last = max(newest, (j or {}).get("done_at") or 0)
        if time.time() - last > 7200:
            subprocess.run(["rm", "-rf", d])
            ytdl_jobs.pop(k, None)


def ytdl_gc_loop():
    while True:
        try:
            ytdl_gc()
        except Exception as e:
            log("ytdl", f"gc FAIL {repr(e)[:120]}")
        time.sleep(1800)
