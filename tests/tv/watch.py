#!/usr/bin/env python3
"""The watch page in TV mode, driven like a remote does it, in a real browser. No TubeHaus server, YouTube or TV needed:
the web files come from web/, every answer of the server is invented here.

    pip install playwright        # the browser is the installed Chrome or Chromium (or CHROME=/path)
    python3 tests/tv/watch.py     # about a minute

Needs ffmpeg for two small test videos (made once, kept in tests/tv/.cache; pictures of the screens go there too)."""
import asyncio, json, mimetypes, os, re, shutil, subprocess, sys, threading, time, urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from playwright.async_api import async_playwright

HERE = os.path.dirname(os.path.abspath(__file__))
WEB, CACHE = os.path.normpath(HERE + "/../../web"), HERE + "/.cache"
CHROME = os.environ.get("CHROME") or next(filter(None, map(shutil.which, ("google-chrome", "chromium", "chromium-browser"))), None)
LG = "Mozilla/5.0 (Web0S; Linux/SmartTV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
TV = "Mozilla/5.0 (Linux; Android 12; SmartTV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
PHONE = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
NOW = int(time.time())
CHANNEL = "UC%022d" % 1
# video 0 is one file with picture and sound, video 1 plays over DASH in two qualities
VIDEOS = [{"type": "video", "videoId": "vid%08d" % i, "title": t, "author": "Night Train", "authorId": CHANNEL, "lengthSeconds": 300,
           "viewCount": 1200 * (i + 3), "published": NOW - 90000 * (i + 1)} for i, t in enumerate(
    ["By night train to the north", "Three days on the ridge", "A garden of pixels", "Making a home server quiet", "Shelves without screws", "The longest platform"])]


def media():
    if os.path.exists(CACHE + "/dash/m.mpd") and os.path.exists(CACHE + "/v.mp4"):
        return
    os.makedirs(CACHE + "/dash", exist_ok=True)
    run = lambda *a: subprocess.run(["ffmpeg", "-loglevel", "error", "-y", *a], check=True)
    run("-f", "lavfi", "-i", "testsrc=s=640x360:r=10:d=300", "-f", "lavfi", "-i", "sine=d=300", "-c:v", "libx264", "-preset", "ultrafast",
        "-pix_fmt", "yuv420p", "-g", "20", "-c:a", "aac", "-b:a", "48k", "-movflags", "+faststart", CACHE + "/v.mp4")
    run("-f", "lavfi", "-i", "testsrc=s=1280x720:r=10:d=40", "-f", "lavfi", "-i", "sine=d=40", "-filter_complex", "[0:v]split[a][b];[a]scale=640:360[l]",
        "-map", "[l]", "-map", "[b]", "-map", "1:a", "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", "-g", "20", "-sc_threshold", "0",
        "-c:a", "aac", "-seg_duration", "2", "-adaptation_sets", "id=0,streams=0,1 id=1,streams=2", "-f", "dash", CACHE + "/dash/m.mpd")


def video(i, fast):
    text = 'From <a href="/watch?v=vid00000000&t=2m10s">2:10</a> on it goes into the compartment.<br><br>' + "More in the next part.<br>" * 60
    return {**VIDEOS[i], "partial": fast, "authorThumbnails": [{"url": "/pic.svg", "width": 88}], "subCountText": "128K", "likeCount": 1904,
            "description": "0:00 Leaving in the evening\n2:10 The compartment\n3:20 Dining car\n", "descriptionHtml": text, "keywords": ["night train"],
            "captions": [{"label": "English", "language_code": "en", "url": "/api/v1/captions/x?label=English"}],
            "adaptiveFormats": [{"x": 1}] if i else [], "formatStreams": [{"itag": "18", "url": "x"}], "recommendedVideos": [] if fast else VIDEOS[1:] if i == 0 else VIDEOS[:1] + VIDEOS[2:]}


def comments(q):
    c = q.get("continuation", "p0")
    if c == "replies":
        return {"comments": [{"author": "Reply %d" % k, "authorId": CHANNEL, "content": "I think so too.", "published": NOW - 9000} for k in range(3)]}
    n = int(c[1:])
    texts = ["The dining car is the best part.", "A tip: take the compartment on the left, in the morning you see the sea from there. " * 7, "How did you get the sound so clean?"]
    return {"commentCount": 60, "continuation": "p%d" % (n + 1) if n < 2 else None, "comments": [
        {"author": "Guest %d" % (n * 20 + k), "authorId": CHANNEL, "content": texts[k % 3], "likeCount": 214 - k, "published": NOW - 86400 * (k + 2),
         **({"replies": {"replyCount": 3, "continuation": "replies"}} if k == 0 else {})} for k in range(20)]}


class Server(BaseHTTPRequestHandler):
    def log_message(self, *a): pass

    def out(self, body, kind="application/json", status=200, head=()):
        if not isinstance(body, (bytes, str)): body = json.dumps(body)
        if isinstance(body, str): body = body.encode()
        self.send_response(status)
        for k, v in (("Content-Type", kind), ("Content-Length", str(len(body))), *head): self.send_header(k, v)
        self.end_headers()
        try: self.wfile.write(body)
        except OSError: pass

    def file(self, path):
        if not os.path.isfile(path): return self.out("", "text/plain", 404)
        kind = {"js": "text/javascript", "mpd": "application/dash+xml", "m4s": "video/mp4"}.get(path.rsplit(".", 1)[-1]) or mimetypes.guess_type(path)[0]
        with open(path, "rb") as f: b = f.read()
        r = re.match(r"bytes=(\d+)-(\d*)", self.headers.get("Range") or "")
        if not r: return self.out(b, kind or "application/octet-stream", 200, [("Accept-Ranges", "bytes")])
        a = int(r[1]); e = min(int(r[2] or a + 2000000), len(b) - 1)
        self.out(b[a:e + 1], kind, 206, [("Content-Range", f"bytes {a}-{e}/{len(b)}"), ("Accept-Ranges", "bytes")])

    def do_GET(self):
        u = urllib.parse.urlparse(self.path); p = u.path; q = dict(urllib.parse.parse_qsl(u.query))
        n = int(self.headers.get("Content-Length") or 0)
        if n: self.rfile.read(n)
        if p.startswith("/y/") and ".." not in p: return self.file(WEB + p)
        if p == "/latest_version": return self.file(CACHE + "/v.mp4")
        if p.startswith("/api/p/dash/"): return self.file(CACHE + "/dash/" + ("m.mpd" if p.endswith(".mpd") else os.path.basename(p)))
        if p.endswith(".svg") or p.startswith("/vi"): return self.out('<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 16 9"><rect width="16" height="9" fill="#357"/></svg>', "image/svg+xml")
        m = re.match(r"/api/v1/videos/vid(\d+)$", p)
        if m: return self.out(video(int(m[1]), bool(q.get("fast"))))
        if p.startswith("/api/v1/comments/"): return self.out(comments(q))
        if p.startswith("/api/v1/captions/"): return self.out("WEBVTT\n\n00:00:00.000 --> 00:04:00.000\nThe train leaves on time.\n", "text/vtt")
        if p.startswith("/api/v1/channels/"): return self.out({"author": "Night Train", "authorId": CHANNEL, "subCount": 128000, "authorThumbnails": [], "latestVideos": VIDEOS, "videos": VIDEOS, "tabs": ["videos"]})
        if p.startswith("/api/v1/"): return self.out(VIDEOS)
        if p in ("/api/p/yt/lib", "/api/p/yt/subs"): return self.out({"subs": {}, "wl": [], "likes": [], "dislikes": [], "playlists": {}, "groups": []})
        if p == "/api/p/yt/feed": return self.out({"items": [], "at": NOW})
        if p.startswith("/api/"): return self.out({"ok": True})
        with open(WEB + "/index.html") as f: self.out(f.read().replace("__V__", "x"), "text/html; charset=utf-8")
    do_POST = do_HEAD = do_GET


bad = []
def ok(name, good, got=""):
    print("ok  " if good else "FAIL", name, "" if good else got)
    if not good: bad.append(name)


class Remote:
    """a page in a browser that says it is `ua`, and the keys of a remote"""
    def __init__(self, page): self.page = page

    async def key(self, *keys):
        for k in keys:
            await self.page.keyboard.press(k)
            await self.page.wait_for_timeout(120)

    async def player(self, js): return await self.page.evaluate("async () => { const { player } = await import('/y/core.js'); return %s; }" % js)
    async def shot(self, name): await self.page.screenshot(path=f"{CACHE}/{name}.png")
    async def bar(self): return await self.player("player.root.classList.contains('ctl')")
    async def time(self): return await self.player("player.video.currentTime")
    async def count(self, sel): return await self.page.locator(sel).count()
    async def wait(self, ms): await self.page.wait_for_timeout(ms)

    async def focus(self):
        return await self.page.evaluate("""() => { const a = document.activeElement, d = a.dataset;
            return d.b || d.tab || d.vote || ("save" in d ? "save" : "sub" in d ? "sub" : a.matches(".ytp") ? "video" : a.className || a.tagName); }""")

    async def until(self, name, key="ArrowRight", most=12):
        for _ in range(most):
            if await self.focus() == name: return True
            await self.key(key)
        return await self.focus() == name


async def open_page(browser, origin, ua, path, size=(1920, 1080), settings=None):
    c = await browser.new_context(viewport={"width": size[0], "height": size[1]}, user_agent=ua, locale="en-US", service_workers="block")
    s = {"lang": "en", "dislikes": False, "sponsorblock": False, **(settings or {})}
    await c.add_init_script("localStorage.kofiNever = 1; localStorage.getItem('yt.settings') || localStorage.setItem('yt.settings', %s);" % json.dumps(json.dumps(s)))
    await c.route(lambda u: not u.startswith(origin), lambda r: r.abort())
    page = await c.new_page()
    page.on("pageerror", lambda e: ok("no error on the page", False, str(e)[:300]))
    await page.goto(origin + path)
    await page.wait_for_timeout(3500)
    return Remote(page)


async def bar(r):
    ok("plays, with nothing over the video", await r.time() > 0 and not await r.bar())
    await r.key("Enter")
    ok("OK pauses and shows the bar", await r.player("player.video.paused") and await r.bar() and await r.focus() == "play", await r.focus())
    label = "(() => { const b = document.querySelector('.tvb [data-b=play]'); return b.title + '/' + b.getAttribute('aria-label'); })()"
    ok("the button says what it does: Play", await r.page.evaluate(label) == "Play/Play", await r.page.evaluate(label))
    await r.shot("bar")
    await r.key("ArrowUp")
    ok("up: the timeline", "ytp-prog" in await r.focus(), await r.focus())
    t = await r.time()
    await r.key("ArrowRight", "ArrowRight", "ArrowRight")
    ok("the video jumps only once the mark rests", abs(await r.time() - t) < 1)
    await r.wait(1100)
    ok("30 s on", abs(await r.time() - t - 30) < 2, await r.time())
    t = await r.time()
    await r.key("ArrowRight", "Escape")
    await r.wait(900)
    ok("Back gives up seeking, the bar stays", abs(await r.time() - t) < 1 and await r.bar())
    await r.key("ArrowDown", "Escape")
    ok("Back hides the bar, still on the video", not await r.bar() and "/watch" in r.page.url and await r.focus() == "video")
    await r.key("Enter")
    ok("OK plays on", not await r.player("player.video.paused"))
    ok("the button says Pause", await r.page.evaluate(label) == "Pause/Pause", await r.page.evaluate(label))
    await r.wait(3000)
    ok("the bar is there after 3 s", await r.bar())
    await r.wait(4500)
    ok("and gone after 7 s", not await r.bar() and await r.focus() == "video", await r.focus())
    t = await r.time()
    await r.key("ArrowRight")
    ok("right: 10 s on", 8 < await r.time() - t < 13)
    await r.key("ArrowDown")
    ok("down shows the bar and plays on", await r.focus() == "play" and not await r.player("player.video.paused"))
    ok("the captions' button", await r.until("cc"))
    await r.key("Enter")
    ok("opens their menu", await r.player("player.menuOpen"))
    await r.key("Escape")
    ok("Back closes the menu, its button has the focus", not await r.player("player.menuOpen") and await r.focus() == "cc", await r.focus())
    lit = lambda: r.count(".tvb [data-b=cc].on")
    await r.key("Enter"); await r.page.locator(".ytp-menu [data-a=cc]").nth(1).click(); await r.wait(200)
    ok("captions chosen: their button is lit", await lit() == 1 and not await r.player("player.menuOpen"))
    await r.key("Enter"); await r.page.locator(".ytp-menu [data-a=cc]").nth(0).click(); await r.wait(200)
    ok("captions off: it is not", await lit() == 0)
    await r.until("more"); await r.key("Enter")
    ok("autoplay and mute are in the menu", await r.count(".ytp-menu [data-a=autoplay]") == 1 and await r.count(".ytp-menu [data-a=mute]") == 1)
    await r.key("Escape")
    ok("Details is the last button", await r.until("details"))


async def details(r):
    await r.key("Enter"); await r.wait(400)
    ok("Details opens them, the video plays on", await r.count("#tvd") == 1 and not await r.player("player.video.paused"))
    box = await r.page.evaluate("(() => { const a = document.querySelector('.ytp').getBoundingClientRect(), b = document.querySelector('.tvd-r').getBoundingClientRect(), l = document.querySelector('.tvd-l').getBoundingClientRect(); return a.right <= b.left && a.bottom <= l.top && l.bottom <= innerHeight; })()")
    ok("nothing covers the video", box)
    ok("description first", await r.focus() == "info", await r.focus())
    await r.shot("details")
    await r.page.locator('#tvd a[href*="t=2m10s"]').first.evaluate("a => a.click()")
    ok("2m10s in the description keeps the seconds", abs(await r.time() - 130) < 4, await r.time())
    await r.key("ArrowDown", "ArrowDown", "Enter")
    for _ in range(4): await r.key("ArrowDown")
    ok("the description can be read to its end", await r.page.evaluate("document.querySelector('.tvd-p:not([hidden])').scrollTop") > 0)
    for _ in range(14): await r.page.keyboard.down("ArrowUp"); await r.wait(50)
    await r.page.keyboard.up("ArrowUp")
    ok("holding up stops at the tabs", await r.count("#tvd") == 1 and await r.focus() == "info", await r.focus())
    full = "(async () => { const { watchState: W } = await import('/y/watch.js'); W.info = { ...W.info, descriptionHtml: 'The whole text' }; dispatchEvent(new Event('watchinfo')); })()"
    text = "document.querySelector('.tvd-p[data-p=info]').textContent.includes('The whole text')"
    await r.key("ArrowDown"); await r.page.evaluate(full)
    ok("the full answer leaves the text alone while the focus is in it", not await r.page.evaluate(text))
    await r.page.evaluate("document.querySelector('.tvd-p[data-p=info]').scrollTop = 0")
    await r.until("info", "ArrowUp")
    ok("and is there once it has left", await r.page.evaluate(text))
    await r.key("ArrowRight"); await r.wait(900)
    ok("comments", await r.count("#tvd .cm") == 20, await r.count("#tvd .cm"))
    await r.key("ArrowDown", "Enter"); await r.wait(500)
    ok("OK opens the replies", await r.count("#tvd .replies .cm") == 3)
    await r.shot("comments")
    who = "document.activeElement.querySelector('.cm-a a')?.textContent"
    seen = []
    for _ in range(4): await r.key("ArrowDown"); seen.append(await r.page.evaluate(who))
    ok("down goes through the replies, then to the next comment", seen == ["Reply 0", "Reply 1", "Reply 2", "Guest 1"], seen)
    seen = []
    for _ in range(4): await r.key("ArrowUp"); seen.append(await r.page.evaluate(who))
    ok("and up the same way", seen == ["Reply 2", "Reply 1", "Reply 0", "Guest 0"], seen)
    await r.key("Enter", "ArrowDown")
    h = await r.page.evaluate("document.activeElement.offsetHeight")
    await r.key("Enter")
    ok("OK unfolds a long comment", await r.page.evaluate("document.activeElement.offsetHeight") > h)
    for _ in range(26): await r.key("ArrowDown")
    await r.wait(800)
    ok("more comments come", await r.count("#tvd .cm-list > .cm") > 25, await r.count("#tvd .cm-list > .cm"))
    await r.key("ArrowLeft")
    ok("left: the buttons under the video", await r.page.evaluate("!!document.activeElement.closest('.tvd-l')"))
    ok("like", await r.until("likes", "ArrowLeft"))
    await r.key("Enter"); await r.wait(300)
    ok("is on", await r.count("#tvd [data-vote=likes].on") == 1)
    await r.until("save"); await r.key("Enter"); await r.wait(400)
    ok("the save dialog", await r.count("#modal.show") == 1)
    await r.key("Escape")
    ok("Back closes only the dialog", await r.count("#modal.show") == 0 and await r.count("#tvd") == 1)
    await r.page.focus("#tvd [data-tab=chapters]"); await r.key("Enter"); await r.wait(250)
    await r.shot("chapters")
    await r.key("ArrowDown", "ArrowDown", "Enter"); await r.wait(400)
    ok("a chapter jumps there", abs(await r.time() - 130) < 4, await r.time())
    await r.key("Escape"); await r.wait(300)
    ok("Back: the video is large again", await r.count("#tvd") == 0 and await r.player("player.root.offsetWidth") == 1920 and "/watch" in r.page.url)
    await r.key("ArrowDown", "ArrowDown"); await r.wait(300)
    await r.page.focus("#tvd [data-tab=related]"); await r.key("Enter"); await r.wait(250); await r.shot("related")
    await r.key("ArrowDown", "Enter"); await r.wait(3500)
    ok("a related video plays, large", "vid00000001" in r.page.url and await r.count("#tvd") == 0 and await r.time() > 0, r.page.url)
    ok("the quality button, where there is a choice", await r.player("player.native || document.querySelector('.tvb [data-b=quality]').classList.contains('off') === false"))
    await r.key("Escape"); await r.wait(1500)
    ok("Back: the video before", "vid00000000" in r.page.url, r.page.url)


async def change(r):
    """another video comes while the mark is being moved, and while the details are open"""
    go = "(async (id) => { const { navigate } = await import('/y/core.js'); navigate('/watch?v=' + id); return document.querySelectorAll('#tvd').length; })('%s')"
    await r.key("ArrowDown", "ArrowUp", *["ArrowRight"] * 8)
    await r.page.evaluate("(async () => { const { player } = await import('/y/core.js'); player.load({ ...player.info, videoId: 'vid00000002' }, { start: 0 }); })()")
    await r.wait(1500)
    ok("a mark set in one video does not move the next", await r.time() < 10, await r.time())
    await r.page.evaluate(go % "vid00000000"); await r.wait(3500)
    await r.key("ArrowDown", "ArrowDown"); await r.wait(300)
    ok("the details are open", await r.count("#tvd") == 1)
    ok("and gone as soon as another video is on its way", await r.page.evaluate(go % "vid00000002") == 0)
    await r.wait(3500)


async def beside(r):
    """what happens to the video while the details are open"""
    await r.key("ArrowDown", "ArrowDown"); await r.wait(300)
    votes = lambda: r.page.evaluate("(async () => { const { inList } = await import('/y/core.js'); const { watchState: W } = await import('/y/watch.js'); return [W.vote, !!inList('likes', W.id), !!inList('dislikes', W.id)]; })()")
    await r.page.evaluate("(async () => { const { player, setList } = await import('/y/core.js'); const { watchState: W } = await import('/y/watch.js'); await setList('likes', W.v, false, true); await setList('dislikes', W.v, true, true); W.vote = ''; player.setVote(null); })()")
    await r.page.locator("#tvd [data-vote=likes]").click(); await r.wait(200)
    ok("like, before the library is there: waits", await votes() == ["", False, True], await votes())
    await r.page.evaluate("(async () => { const { player } = await import('/y/core.js'); const { watchState: W } = await import('/y/watch.js'); W.vote = 'dislikes'; player.setVote('dislikes'); })()"); await r.wait(400)
    ok("then likes, and takes the dislike back", await votes() == ["likes", True, False], await votes())
    early = "(async () => { const { player, setList, inList } = await import('/y/core.js'); const { watchState: W } = await import('/y/watch.js'); await setList('likes', W.v, false, true); W.vote = ''; player.setVote(null); document.querySelector('#tvd [data-vote=likes]').click(); })()"
    await r.page.evaluate(early)
    await r.key("Escape")
    await r.player("player.setVote('')"); await r.wait(400)
    ok("a like still waiting counts with the details closed, too", await r.count("#tvd") == 0 and (await votes())[:2] == ["likes", True], await votes())
    await r.key("ArrowDown", "ArrowDown"); await r.wait(300)
    await r.page.evaluate(early)
    await r.page.evaluate("(async () => { const { navigate } = await import('/y/core.js'); navigate('/watch?v=vid00000003'); })()"); await r.wait(3500)
    liked = await r.page.evaluate("(async () => { const { inList } = await import('/y/core.js'); return ['vid00000002', 'vid00000003'].map((id) => inList('likes', id)); })()")
    ok("and goes to its own video when another one plays", liked == [True, False], liked)
    await r.key("ArrowDown", "ArrowDown"); await r.wait(300)
    await r.page.focus("#tvd [data-tab=info]")
    await r.player("player.showEnd({ id: 'vid00000001', title: 'Next' }, 9, () => { window.went2 = 1; }, () => { window.left2 = 1; })")
    await r.key("Escape")
    ok("Back stops the next video, the details stay", await r.page.evaluate("window.left2 === 1 && !window.went2 && !document.querySelector('.ytp-end.show')") and await r.count("#tvd") == 1 and await r.focus() == "info", await r.focus())
    await r.key("Escape")
    ok("Back again closes them", await r.count("#tvd") == 0)


async def arabic(r):
    """the rows run from right to left there, and left on the remote is still left on the screen"""
    await r.key("ArrowDown", "ArrowDown"); await r.wait(400)
    ok("Arabic: the page runs from right to left", await r.page.evaluate("document.documentElement.dir") == "rtl")
    await r.shot("arabic")
    x = "(() => { const b = document.activeElement.getBoundingClientRect(); return b.left + b.width / 2; })()"
    wrong, seen = [], []
    for key, sign, times in (("ArrowLeft", -1, 9), ("ArrowRight", 1, 9)):
        for _ in range(times):
            a, f = await r.page.evaluate(x), await r.focus()
            await r.key(key)
            b, g = await r.page.evaluate(x), await r.focus()
            if f != g: seen.append(g)
            if f != g and (b - a) * sign <= 0: wrong.append(f"{f} {key} {g}")
    ok("Arabic: left goes left and right goes right", not wrong, wrong)
    ok("Arabic: every tab and button on the way", {"info", "comments", "chapters", "related", "likes", "dislikes", "save"} <= set(seen), seen)


async def end(r):
    await r.player("player.showEnd({ id: 'vid00000001', title: 'Next' }, 9, () => { window.went = 1; }, () => { window.left = 1; })")
    ok("the next video: Play now has the focus", "go" in await r.focus(), await r.focus())
    await r.shot("end")
    await r.key("ArrowLeft", "Enter")
    await r.player("player.showErr('Oops', 'Again', () => {})")
    look = "(() => { const b = document.querySelector('.ytp-err button'); b.blur(); const a = getComputedStyle(b).boxShadow; b.focus(); return a !== getComputedStyle(b).boxShadow; })()"
    ok("the focus shows on the button of an error", await r.page.evaluate(look))
    await r.player("player.hideErr()")
    ok("left and OK cancel it", await r.page.evaluate("window.left === 1 && !window.went"))


async def main():
    media()
    server = ThreadingHTTPServer(("127.0.0.1", 0), Server)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    origin = "http://localhost:%d" % server.server_port
    async with async_playwright() as pw:
        b = await pw.chromium.launch(executable_path=CHROME, args=["--no-sandbox", "--autoplay-policy=no-user-gesture-required"])
        for name, ua in (("TV", TV), ("LG", LG)):
            print("==", name)
            r = await open_page(b, origin, ua, "/watch?v=vid00000000")
            await bar(r); await details(r); await change(r); await beside(r); await end(r)
        r = await open_page(b, origin, TV, "/watch?v=vid00000000", settings={"lang": "ar"})
        await arabic(r)
        print("== not a TV")
        for name, ua, size in (("computer", None, (1440, 900)), ("phone", PHONE, (412, 915))):
            r = await open_page(b, origin, ua, "/watch?v=vid00000000&t=1m30s", size)
            t = await r.time()
            ok(f"{name}: a link with t=1m30s starts at 90 seconds", 90 <= t < 100, t)
            await r.page.locator('.w-desc a[href*="t=2m10s"]').first.evaluate("a => a.click()")
            ok(f"{name}: 2m10s in the description keeps the seconds", abs(await r.time() - 130) < 4, await r.time())
            ok(f"{name}: the ordinary player and page", await r.count(".tvb, .tvb-h, .tvb-tm") == 0 and await r.count(".ytp-bar .b-play") == 1 and await r.count(".w-info .like") == 1)
            await r.player("player.openMenu('main')")
            ok(f"{name}: its menu is as it was", await r.count(".ytp-menu [data-a=autoplay], .ytp-menu [data-a=mute]") == 0)
        await b.close()
    print("failed: " + ", ".join(bad) if bad else "all good")

if __name__ == "__main__":
    asyncio.run(main())
    sys.exit(bool(bad))
