"""The log, and caches with a size limit."""
import collections
import json
import sys
import threading
import time

# ---------- journal logging ----------
# Failures here used to be silent, so a dead proxy or an expired live URL
# looked like "the video just doesn't play". One compact line per event, and
# rate-limited per tag because a retrying player can hammer the same path.
LOG_EVERY = 60
_log_at, _log_lk = {}, threading.Lock()


def log(tag, msg, t0=None, every=LOG_EVERY):
    """every=0 logs every time (rare events); otherwise at most once per `every` s per tag."""
    now = time.time()
    if every:
        with _log_lk:
            if now - _log_at.get(tag, 0) < every:
                return
            _log_at[tag] = now
            if len(_log_at) > 500:
                for k in [k for k, v in _log_at.items() if now - v > 3600]:
                    del _log_at[k]
    print("[%s] %s%s" % (tag, msg, "" if t0 is None else " %dms" % ((now - t0) * 1000)), flush=True)


# ---------- caches: one class, each kind of answer with its own budget in bytes ----------
# Each hand-written dict used to count entries, never bytes, and kept them until enough had piled up; one
# kind of answer could hold hundreds of MB. A Cache keeps values as JSON bytes (about a quarter of the
# memory of the Python objects, and every read gets its own copy), drops the least recently used past its
# budget, and asks YouTube once when several requests miss the same key. mem_gc sweeps them all.
CACHES = {}               # name -> Cache, for mem_gc's sweep and the stats lines in the log
CACHE_STATS_EVERY = 1800  # seconds between two stats lines of one cache
# an entry's own tuple, its OrderedDict node and its blob's header: measured 200 bytes in a cache of a thousand
# entries, up to 327 in one of twenty-two thousand (the dict's table grows with it)
CACHE_ENTRY_BYTES = 340


def _footprint(o):
    """the bytes a key keeps alive: the object, and what a tuple holds"""
    return sys.getsizeof(o) + (sum(_footprint(x) for x in o) if isinstance(o, tuple) else 0)


class Cache:
    """ttl: seconds an answer is served as it is, or a function of the value giving them.
    stale: seconds past that it is still served by get_or_fetch, with one refresh behind it.
    keep: seconds past ttl it is still kept for get(allow_expired=True), the answer when YouTube fails.
    store: "json" (any JSON value) or "bytes" (values that are bytes already).
    count_keys: the key and the entry's own bytes count against the budget too, for keys made from what a client
    sent: a short answer under a long query (?pad=… on /api/v1/resolveurl) would keep its key for free, and
    there's no cap on entries. And for values of a few bytes, where the entry is most of the memory."""

    def __init__(self, name, max_mb, ttl, stale=0, keep=0, store="json", count_keys=False):
        self.name, self.ttl, self.stale, self.keep, self.store = name, ttl, stale, keep, store
        self.count_keys = count_keys
        self.max_bytes = int(max_mb * 1024 * 1024)
        self._data = collections.OrderedDict()   # key -> (expires, size, blob), least recently used first
        self._busy = {}                          # key being fetched now -> threading.Event
        self._lk = threading.Lock()
        self.bytes = self.hits = self.misses = self.evictions = 0
        CACHES[name] = self

    def __len__(self):
        return len(self._data)

    def _encode(self, value):
        if self.store == "bytes":
            return bytes(value)
        return json.dumps(value, ensure_ascii=False, separators=(",", ":")).encode()

    def _decode(self, blob):
        return blob if self.store == "bytes" else json.loads(blob)

    def _lookup(self, key, now, count=True):
        """under the lock: (blob, past_ttl) of an answer still to be served, or (None, False)"""
        e = self._data.get(key)
        if e is None or now >= e[0] + self.stale:
            self.misses += count
            return None, False
        self._data.move_to_end(key)
        self.hits += count
        return e[2], now >= e[0]

    def get(self, key, allow_expired=False):
        """the value, fresh or within stale; with allow_expired also one past both, until the sweep drops it"""
        with self._lk:
            if allow_expired:                    # the fallback read: not counted as a hit or a miss
                e = self._data.get(key)
                blob = e and e[2]
            else:
                blob = self._lookup(key, time.time())[0]
        return None if blob is None else self._decode(blob)

    def put(self, key, value, ttl=None, keep=None):
        """keep(old, new): True keeps the value already there (even past its time) instead of the new one, at least
        for the new one's ttl; decided under the lock, so a writer can't undo another's. Returns the value kept."""
        ttl = self.ttl if ttl is None else ttl
        if callable(ttl):
            ttl = ttl(value)
        blob = self._encode(value)
        with self._lk:
            expires = time.time() + ttl
            old = self._data.pop(key, None)
            if old:
                self.bytes -= old[1]
                if keep is not None and keep(self._decode(old[2]), value):
                    blob, value, expires = old[2], self._decode(old[2]), max(old[0], expires)
            size = len(blob) + (_footprint(key) + CACHE_ENTRY_BYTES if self.count_keys else 0)
            if size > self.max_bytes:            # would push out everything else and still not fit
                return value
            self._data[key] = (expires, size, blob)
            self.bytes += size
            while self.bytes > self.max_bytes:
                _, (_, s, _) = self._data.popitem(last=False)
                self.bytes -= s
                self.evictions += 1
        return value

    def get_or_fetch(self, key, fetch, ttl=None, wait=20, keep=None):
        """the kept value; else fetch() once however many ask at the same time. Past ttl but within stale it
        is answered at once and fetched again behind. A fetch's exception reaches the caller that ran it;
        those waiting on it then fetch themselves. wait is longer than one request to YouTube takes. keep: as put's."""
        with self._lk:
            blob, past_ttl = self._lookup(key, time.time())
            mine = refresh = False
            ev = self._busy.get(key)
            if ev is None and (blob is None or past_ttl):
                ev = self._busy[key] = threading.Event()
                mine, refresh = blob is None, blob is not None
        if refresh:
            threading.Thread(target=self._fetch_put, args=(key, fetch, ttl, ev, True, keep),
                             name="cache-" + self.name, daemon=True).start()
        if blob is not None:
            return self._decode(blob)
        if mine:
            return self._fetch_put(key, fetch, ttl, ev, background=False, keep=keep)
        ev.wait(wait)                            # someone else is asking YouTube for this very key
        with self._lk:
            blob = self._lookup(key, time.time(), count=False)[0]
        if blob is not None:
            return self._decode(blob)
        value = fetch()                          # it failed or took too long: ask ourselves, once
        return self.put(key, value, ttl, keep)

    def _fetch_put(self, key, fetch, ttl, ev, background=True, keep=None):
        try:
            value = fetch()
            return self.put(key, value, ttl, keep)
        except Exception as e:
            if not background:
                raise
            # a tag of its own: the stats line's is rate-limited per tag, each failure would hold that line back 30 min
            log("cache:" + self.name + ":refresh", f"FAIL {repr(e)[:100]}")
        finally:
            with self._lk:
                self._busy.pop(key, None)
            ev.set()

    def sweep(self, now=None):
        """drops what can no longer be served, even read as expired; returns how many"""
        now = time.time() if now is None else now
        past = max(self.stale, self.keep)
        with self._lk:
            dead = [k for k, e in self._data.items() if now >= e[0] + past]
            for k in dead:
                self.bytes -= self._data.pop(k)[1]
        return len(dead)

    def clear(self):
        with self._lk:
            self._data.clear()
            self.bytes = 0

    def stats(self):
        with self._lk:
            return {"entries": len(self._data), "bytes": self.bytes, "hits": self.hits, "misses": self.misses,
                    "evictions": self.evictions, "max_bytes": self.max_bytes}
