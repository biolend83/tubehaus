#!/usr/bin/env python3
"""The other pages in TV mode, driven like a remote does it: playlists, history, trends, a channel and its posts, the
filters, the notifications, Shorts, and what the details and the end of a video offer. Set up as watch.py and home.py:

    python3 tests/tv/pages.py               # about three minutes; pictures of the screens in tests/tv/.cache
    python3 tests/tv/pages.py lists shorts  # only these of: lists search posts shorts details end arabic pointer"""
import asyncio, re, sys, threading, urllib.parse
from http.server import ThreadingHTTPServer
from playwright.async_api import async_playwright
import home, watch
from home import WHERE, choose, to_menu
from watch import CHANNEL, CHROME, LG, NOW, TV, VIDEOS, ok, open_page

LIST = {"title": "Trains", "updated": NOW, "items": [{"id": v["videoId"], "title": v["title"], "author": v["author"], "authorId": CHANNEL, "len": 300} for v in VIDEOS[:12]]}
WORDS = "WEBVTT\n\n" + "\n".join(f"00:{i // 6:02d}:{i % 6 * 10:02d}.000 --> 00:{i // 6:02d}:{i % 6 * 10 + 9:02d}.000\nThe {t} leaves for the northern valley station, part {i}.\n"
                                 for i, t in enumerate(["sleeper", "dining car", "locomotive", "mountain railway"] * 7))
POSTS = [{"author": "Night Train", "publishedText": "2 days ago", "likeCount": 12, "content": "", "contentHtml": h, **({"attachment": {"type": "video", **VIDEOS[n]}} if n else {})}
         for h, n in ((f'The new one: <a href="/watch?v={VIDEOS[2]["videoId"]}">here</a>', 0), (f'Two at once: <a href="/watch?v={VIDEOS[3]["videoId"]}">the first</a>', 4),
                      ("A long story.<br>" * 60, 0), ("Good night.", 0))]
CHAT = [{"id": i, "author": f"Guest {i}", "text": "Hello from the platform", "offsetMs": 0} for i in range(60)]


class Server(home.Server):
    def do_GET(self):
        u = urllib.parse.urlparse(self.path); p = u.path; q = dict(urllib.parse.parse_qsl(u.query))
        lib = [x["id"] for x in LIST["items"]]
        if p in ("/api/p/yt/lib", "/api/p/yt/subs"):
            subs = {"UC%022d" % i: {"name": f"Channel {i}", "thumb": "/pic.svg", "at": NOW} for i in range(1, 16)}
            return self.out({"subs": subs, "wl": LIST["items"], "likes": LIST["items"][:3], "dislikes": [], "playlists": {"HP1": {**LIST, "count": len(lib)}}, "groups": []})
        if p == "/api/p/yt/feed": return self.out({"items": [{**x, "published": NOW - 3600 * (i + 1)} for i, x in enumerate(LIST["items"])], "at": NOW})
        if p == "/api/p/yt/pl": return self.out(LIST)
        if p == "/api/p/yt/hist": return self.out({"items": [{**x, "at": NOW - 40000 * i} for i, x in enumerate(LIST["items"])]})
        if p.endswith("/community"): return self.out({"comments": POSTS})
        if p.endswith("/playlists") and "/channels/" in p: return self.out({"playlists": [{"type": "playlist", "playlistId": "PL%d" % i, "title": f"Line {i}", "videoCount": 9, "videos": []} for i in range(5)]})
        if p.startswith("/api/v1/channels/") and p.count("/") == 4:
            return self.out({"author": "Night Train", "authorId": CHANNEL, "subCount": 128000, "description": "All about trains.", "authorThumbnails": [], "latestVideos": VIDEOS, "tabs": ["videos", "playlists", "community"]})
        if p == "/api/v1/search" and "%23shorts" in u.query: return self.out([{**v, "lengthSeconds": 30} for v in VIDEOS])
        if p == "/api/v1/search": return self.out([{"type": "channel", "author": "Night Train", "authorId": CHANNEL, "subCount": 128000, "description": "All about trains.", "authorThumbnails": []}] + VIDEOS)
        if p.startswith(("/api/v1/captions/", "/api/p/sub/")): return self.out(WORDS, "text/vtt")
        if p == "/api/v1/chat": return self.out({"items": CHAT, "next": None})
        m = re.match(r"/api/v1/videos/vid(\d+)$", p)
        if m:
            v = watch.video(int(m[1]) % 40, bool(q.get("fast")))
            v["captions"].append({"label": "German", "language_code": "de", "url": "/api/v1/captions/x?label=German"})
            return self.out({**v, "adaptiveFormats": [], **({"chatToken": "c", "chatReplay": True} if m[1].endswith("5") else {})})      # every one of them the same file
        super().do_GET()
    do_POST = do_HEAD = do_GET


at = lambda r: r.page.evaluate(WHERE)
cls = lambda r: r.page.evaluate("document.activeElement.className")
path = lambda r: urllib.parse.urlparse(r.page.url).path
wide = lambda r: r.page.evaluate("document.documentElement.scrollWidth <= innerWidth")
setting = lambda r, k, v: r.page.evaluate("async ([k, v]) => { (await import('/y/util.js')).settings[k] = v; }", [k, v])


async def go(r, url, ms=2200):
    await r.page.evaluate("async (u) => (await import('/y/core.js')).navigate(u)", url)
    await r.wait(ms)


async def lists(r):
    """every page has something in focus, is not wider than the screen, and the menu is beside it"""
    for name, url in (("playlist", "/playlist?list=HP1"), ("history", "/feed/history"), ("trends", "/feed/trending"), ("subscriptions", "/feed/subscriptions"), ("playlists", "/feed/playlists"),
                      ("channel", "/channel/" + CHANNEL), ("channel-playlists", f"/channel/{CHANNEL}/playlists"), ("channels", "/feed/channels"), ("you", "/feed/you"), ("music", "/feed/music"), ("settings", "/settings")):
        await go(r, url); a = await at(r); await r.shot("page-" + name)
        ok(name + ": something is in focus", a["in"] == "page" and a["seen"], a)
        ok(name + ": not wider than the screen", await wide(r))
        for _ in range(3): await r.key("ArrowDown")
        await r.wait(500); b = await at(r); ok(name + ": down goes on, in sight", b["seen"] and b["in"] == "page" and ((b["y"], b["x"]) != (a["y"], a["x"]) or name in ("music", "playlists")), (a, b))
        for _ in range(16):
            if (await at(r))["menu"]: break
            await r.key("ArrowLeft")
        ok(name + ": beside it, the menu", (await at(r))["menu"], await at(r))
        await r.key("ArrowRight"); ok(name + ": and back", (await at(r))["in"] == "page", await at(r))
    await go(r, "/playlist?list=HP1")
    gap = await r.page.evaluate("""() => { const row = document.querySelectorAll('.plrow')[1], t = row.querySelector('.th').getBoundingClientRect(), n = row.nextElementSibling.querySelector('.th').getBoundingClientRect();
        return [n.top - t.bottom, t.left - row.querySelector('.idx').getBoundingClientRect().right, t.width]; }""")
    ok("a playlist: room round the picture for the ring", gap[0] > 18 and gap[1] > 12 and gap[2] > 300, gap)
    await r.page.evaluate("document.querySelector('.pl-btns .ren').focus()")
    await r.key("Enter"); await r.wait(300); ok("a new name is asked for in a box of its own", await r.count("#modal .asktext input") == 1 and await r.page.evaluate("document.activeElement.matches('.asktext input')")); await r.shot("ask")
    await r.key("Escape"); ok("Back leaves it, and is on its button again", await r.count("#modal.show") == 0 and "ren" in await cls(r), await cls(r))
    # offline: said so, and tried again with OK
    await r.page.context.set_offline(True); await go(r, "/channel/UC%022d" % 5); ok("no connection: Try again is in focus", "again" in await cls(r), await cls(r)); await r.shot("offline")
    await r.page.context.set_offline(False); await r.key("Enter"); await r.wait(1800); ok("and it loads", await r.count(".again") == 0 and await r.count(".ch-head") == 1)


async def search(r):
    await go(r, "/results?search_query=ridge"); await r.shot("results")
    a = await at(r); ok("results: the first in focus", a["in"] == "page" and a["seen"], a)
    ok("three in a row", await r.page.evaluate("getComputedStyle(document.querySelector('#page .results')).gridTemplateColumns.split(' ').length") == 3)
    for _ in range(4): await r.key("ArrowUp")
    ok("over them, the words", "sp-q" in await cls(r) or "filt" in await cls(r), await cls(r))
    if "filt" in await cls(r): await r.key("ArrowLeft")
    await r.key("Enter"); await r.wait(300); ok("OK: they can be changed", await r.page.evaluate("document.activeElement.id === 'q' && document.activeElement.value === 'ridge'")); await r.shot("words")
    await r.key("Escape"); ok("Back: on the words again", "sp-q" in await cls(r), await cls(r))
    await r.key("ArrowRight"); ok("beside them, the filters", "filt" in await cls(r), await cls(r))
    await r.key("Enter"); await r.wait(300); await r.shot("filters"); rows = await r.count(".tf-r")
    row = "[...document.querySelectorAll('.tf-r')].findIndex((x) => x.contains(document.activeElement))"
    seen = [await r.page.evaluate(row)]
    for _ in range(rows + 6):
        await r.key("ArrowDown"); n = await r.page.evaluate(row)
        if n != seen[-1]: seen.append(n)
    ok("down goes through every kind of filter, then to Apply", rows > 4 and [x for x in seen if x >= 0] == list(range(rows)) and seen[-1] == -1, seen)
    await r.key("Escape"); ok("Back: nothing changed", "filt" in await cls(r) and "sort" not in r.page.url)
    await r.key("Enter"); await r.wait(200)
    await r.page.evaluate("document.querySelector('.tf .chip[data-k=duration][data-v=long]').focus()"); await r.key("Enter")
    ok("a filter picked is marked, the dialog stays", await r.count(".tf .chip.on[data-v=long]") == 1 and "duration" not in r.page.url)
    await r.page.evaluate("document.querySelector('.tf-b .go').focus()"); await r.key("Enter"); await r.wait(1800)
    ok("Apply searches with it", "duration=long" in r.page.url and "(1)" in await r.page.locator(".filt").inner_text(), r.page.url)
    # an old search is deleted with the remote
    await r.page.evaluate("localStorage.setItem('yt.sh', JSON.stringify(['old one', 'older one']))")
    await to_menu(r); await choose(r, "Search"); await r.key("Enter"); await r.wait(300)
    await r.page.keyboard.press("Control+a"); await r.key("Delete"); await r.wait(500)
    await r.key("ArrowDown", "ArrowRight", "ArrowDown")
    ok("moving to the next search leaves Delete", await r.count("#sugg .sg-x.on") == 0 and await r.page.locator("#q").input_value() == "older one")
    await r.key("ArrowDown"); ok("past the last search the box is empty again", await r.page.locator("#q").input_value() == "")
    await r.key("ArrowDown", "ArrowRight"); await r.shot("history-delete"); await r.key("Enter"); await r.wait(200)
    ok("an old search: right and OK delete it", await r.page.evaluate("localStorage.getItem('yt.sh')") == '["older one"]', await r.page.evaluate("localStorage.getItem('yt.sh')"))
    await r.key("Escape")


async def posts(r):
    await go(r, f"/channel/{CHANNEL}/community")
    ix = lambda: r.page.evaluate("[...document.querySelectorAll('.post')].indexOf(document.activeElement)")
    ok("posts: the first in focus", await ix() == 0, await at(r)); await r.shot("posts")
    seen, moved = [0], 0
    for _ in range(12):
        y = await r.page.evaluate("scrollY"); await r.key("ArrowDown"); await r.wait(600); n = await ix()
        if n == 2 and n == seen[-1] and await r.page.evaluate("scrollY") > y: moved += 1
        if n != seen[-1]: seen.append(n)
    ok("every post, a long one scrolls through first", seen == [0, 1, 2, 3] and moved, (seen, moved))
    await r.page.evaluate("document.querySelectorAll('.post')[1].focus()"); await r.key("Enter"); await r.wait(300)
    ok("two things in a post: a menu to choose from", await r.count("#popup.show .mi") == 2); await r.shot("post-menu")
    await r.key("Escape"); ok("Back: on the post", await ix() == 1, await ix())
    await r.page.evaluate("document.querySelectorAll('.post')[0].focus()"); await r.key("Enter"); await r.wait(1500)
    ok("one thing: at once", VIDEOS[2]["videoId"] in r.page.url, r.page.url)


async def shorts(r):
    await go(r, "/shorts", 3000); u = r.page.url; await r.shot("short")
    video = lambda: r.page.evaluate("document.activeElement.matches('.ytp')")
    ok("a Short, with the keys on the video", await video(), await cls(r))
    await r.key("ArrowDown"); await r.wait(1800); ok("down: the next", r.page.url != u, r.page.url)
    await r.key("ArrowUp"); await r.wait(1800); ok("up: the one before", r.page.url == u, r.page.url)
    await r.key("Enter"); ok("OK pauses", await r.player("player.video.paused")); await r.key("Enter")
    await r.key("ArrowRight"); ok("right: its buttons", "sa" in await cls(r), await cls(r)); await r.shot("short-buttons")
    for _ in range(5):
        if "cmt" in await cls(r): break
        await r.key("ArrowDown")
    await r.key("Enter"); await r.wait(900); ok("its comments", await r.count(".sheet") == 1); await r.shot("short-comments")
    await r.key("ArrowDown", "Escape"); ok("Back closes them", await r.count(".sheet") == 0 and path(r).startswith("/shorts"))
    await r.key("ArrowLeft"); ok("left: the video again", await video(), await cls(r))
    await r.key("ArrowLeft"); ok("and the menu", (await at(r))["menu"]); await r.key("ArrowRight"); ok("and back", await video())


async def details(r):
    await go(r, "/watch?v=vid00000005&list=HP1&index=6", 3500)
    await r.key("ArrowDown", "ArrowDown"); await r.wait(2500)
    tabs = await r.page.evaluate("[...document.querySelectorAll('.tvd-tabs button')].map((b) => b.dataset.tab)")
    ok("the tabs", tabs[:3] == ["info", "list", "chat"] and {"comments", "related", "words"} <= set(tabs), tabs)
    ok("no tab is cut off", await r.page.evaluate("(() => { const t = document.querySelector('.tvd-tabs'); return t.scrollWidth <= t.clientWidth || getComputedStyle(t).overflowX === 'auto'; })()"))
    await r.shot("details-info")
    ok("at a glance, under the description", await r.count("#tvd .gl-place .glance") == 1)
    async def tab(name):
        await r.page.evaluate("(k) => document.querySelector(`.tvd-tabs [data-tab=${k}]`).click()", name); await r.wait(900)
        await r.page.evaluate("(k) => document.querySelector(`.tvd-tabs [data-tab=${k}]`).focus()", name); await r.key("ArrowDown"); await r.wait(300); await r.shot("details-" + name)
    await r.page.evaluate("document.querySelector('.tvd-tabs button').focus()"); seen = []
    for _ in range(40):
        await r.key("ArrowDown"); seen.append(await cls(r))
    ok("down through the description into it", any("gl-h" in x for x in seen) and any("gl-it" in x or "chip" in x for x in seen), sorted(set(seen)))
    await tab("list"); ok("the list, on the video that plays", "cur" in await cls(r) and await r.count("#tvd .plp-it") == 12, await cls(r))
    await tab("chat"); y = await r.page.evaluate("document.querySelector('.chat-list').scrollTop"); await r.key("ArrowUp"); await r.wait(500)
    ok("the chat, to scroll", "chat-list" in await cls(r) and await r.page.evaluate("document.querySelector('.chat-list').scrollTop") < y, (await cls(r), y))
    await tab("words"); a = await cls(r); ok("the words, on the one that is said", "tr-it" in a, a)
    await r.key("ArrowDown", "Enter"); await r.wait(500); t = await r.time(); ok("OK on a line: there in the video", t >= 9, t)
    for _ in range(6):
        if "tr-pick" in await cls(r): break
        await r.key("ArrowUp")
    await r.key("Enter"); await r.wait(300); ok("another language", await r.count("#popup.show .mi") == 2); await r.key("ArrowDown", "Enter"); await r.wait(700)
    ok("its words", "German" in await r.page.locator(".tr-pick").inner_text())
    await tab("related"); ok("related videos", (await at(r))["vid"] and await r.count("#tvd [data-p=related] .card") > 10, await at(r))
    await r.page.evaluate("document.querySelector('[data-more]').focus()"); await r.key("Enter"); await r.wait(300); await r.shot("details-more")
    ok("more: on to the list, watched", await r.count("#popup.show [data-a=queue]") == 1 and await r.count("#popup.show [data-a=watched]") == 1)
    await r.key("Escape"); ok("Back: on the button", await r.page.evaluate("'more' in document.activeElement.dataset"), await cls(r))
    await r.key("Escape"); await r.wait(300); ok("Back: only the video", await r.count("#tvd") == 0 and await r.focus() == "video")


async def end(r):
    showing = lambda: r.count(".ytp-end.show")
    async def over(url):
        await go(r, url, 3500); await r.player("(player.play(), player.video.currentTime = player.video.duration - 1)"); await r.wait(2800)
    await setting(r, "autoplay", True)
    await go(r, "/feed/history"); await over("/watch?v=vid00000003"); await r.shot("end-next")
    ok("the next one is announced: Play now is in focus", await showing() and "go" in await cls(r), await cls(r))
    ok("and others under it", await r.count(".ytp-end .tve .card") == 4)
    await r.key("ArrowDown"); ok("down goes to them", (await at(r))["vid"], await at(r)); await r.key("ArrowUp")
    if "cancel" not in await cls(r): await r.key("ArrowLeft")
    u = r.page.url; await r.key("Enter"); await r.wait(500); await r.shot("end-related")
    ok("Cancel: it stays, with the related videos", r.page.url == u and await r.count(".ytp-end.show .cnt") == 0 and await r.count(".ytp-end .tve .card") == 8, await cls(r))
    await r.key("Escape"); await r.wait(1500); ok("Back leaves the video at once", path(r) == "/feed/history", r.page.url)
    await over("/watch?v=vid00000003"); await r.key("ArrowDown"); v = (await at(r))["vid"]; await r.key("Enter"); await r.wait(2500)
    ok("one of them, chosen", v in r.page.url, r.page.url); await r.key("Escape"); await r.wait(1500); ok("Back from it: the page before both", path(r) == "/feed/history", r.page.url)
    await over("/watch?v=vid00000003&list=HP1&index=4"); await r.wait(1500); ok("a playlist goes on by itself", "vid00000004" in r.page.url, r.page.url)
    # switched off in the player's menu, a list and the queue stop too
    await r.key("ArrowDown"); await r.player("player.openMenu('main')"); await r.page.evaluate("document.querySelector('.ytp-menu [data-a=autoplay]').click()"); await r.player("player.closeMenu()")
    await over("/watch?v=vid00000003&list=HP1&index=4"); await r.wait(1500); await r.shot("end-list")
    ok("Autoplay off: it stops, in a playlist too", "vid00000003" in r.page.url and await r.player("player.ended") and await showing(), r.page.url)
    ok("the next of the list is in focus", await cls(r) == "on", await cls(r))
    await r.key("ArrowLeft", "Enter"); await r.wait(900); ok("Watch again", not await showing() and await r.time() < 5, await r.time())
    await over("/watch?v=vid00000003&list=HP1&index=4"); await r.key("Enter"); await r.wait(2500); ok("on with the list", "vid00000004" in r.page.url, r.page.url)
    # it ends while the details are open
    await go(r, "/watch?v=vid00000003", 3000); await r.key("ArrowDown", "ArrowDown"); await r.wait(500); await r.player("(player.video.currentTime = player.video.duration - 1)"); await r.wait(2500)
    ok("the details stay open over the end", await r.count("#tvd") == 1 and not await showing()); await r.key("Escape"); await r.wait(300)
    ok("closed: the related videos", await showing() and (await at(r))["vid"], await at(r))


async def late(r):
    """Autoplay off: what is offered at the end when the next one is known late, comes from the queue, or is all there is"""
    showing = lambda: r.count(".ytp-end.show")
    async def over(url):
        await go(r, url, 3500); await r.player("(player.play(), player.video.currentTime = player.video.duration - 1)"); await r.wait(2800)
    await setting(r, "autoplay", False)
    # the next one is on a page of the list that comes later, and one from the queue without a list
    await go(r, "/watch?v=vid00000003&list=HP1&index=4", 3500)
    late_page = lambda: r.page.evaluate("""async () => { const { watchState: W } = await import('/y/watch.js'), { player } = await import('/y/core.js'), pl = W.pl, all = pl.videos;
        pl.videos = all.slice(0, W.plIndex + 1); pl.next = 'x'; player.next = null;
        pl.more = async () => { await new Promise((f) => setTimeout(f, 3000)); pl.videos = all; pl.next = null; dispatchEvent(new CustomEvent('plmore', { detail: pl })); return true; }; }""")
    await late_page()
    await r.player("(player.play(), player.video.currentTime = player.video.duration - 1)"); await r.wait(2200); ok("the next one is not known yet", await showing() and await r.count(".ytp-end .on") == 0)
    await r.wait(3000); ok("then it is offered, and in focus", await cls(r) == "on", await cls(r)); await r.key("Enter"); await r.wait(2500); ok("and played", "vid00000004" in r.page.url, r.page.url)
    await r.page.evaluate("sessionStorage.setItem('yt.queue', JSON.stringify([{ id: 'vid00000009', title: 'Queued' }]))"); await over("/watch?v=vid00000003")
    ok("Autoplay off: the next of the queue is offered", await cls(r) == "on", await cls(r)); await r.page.evaluate("async () => (await import('/y/core.js')).queue.set([])"); await r.wait(300)
    ok("taken out of the queue: not any more", await showing() and await r.count(".ytp-end .on") == 0 and (await at(r))["vid"], await cls(r))
    # calm mode has no suggestions: only the next one of the list, or nothing at all
    await setting(r, "calm", True); await r.page.evaluate("sessionStorage.setItem('yt.queue', JSON.stringify([{ id: 'vid00000009', title: 'Queued' }]))"); await over("/watch?v=vid00000003")
    ok("calm: the next of the queue alone", await cls(r) == "on" and await r.count(".ytp-end .card") == 0, await cls(r)); await r.page.evaluate("async () => (await import('/y/core.js')).queue.set([])"); await r.wait(300)
    ok("calm: nothing left, the video has the keys", not await showing() and "ytp" in await cls(r), await cls(r))
    await go(r, "/watch?v=vid00000003&list=HP1&index=4", 3500); await late_page()
    await r.player("(player.play(), player.video.currentTime = player.video.duration - 1)"); await r.wait(2200); ok("calm: no end screen yet", not await showing())
    await r.wait(3000); ok("calm: the late one is offered", await showing() and await cls(r) == "on", await cls(r)); await setting(r, "calm", False)
    # a dialog is open meanwhile
    await go(r, "/watch?v=vid00000003&list=HP1&index=4", 3500); await late_page(); await r.player("(player.play(), player.video.currentTime = player.video.duration - 1)"); await r.wait(1800)
    await r.page.evaluate("async () => { (await import('/y/core.js')).askText('Name'); }"); await r.wait(3500)
    ok("the late one under a dialog: the focus stays in it", await r.count(".ytp-end.show .on") == 1 and await r.page.evaluate("document.activeElement.matches('#modal input')"), await cls(r))
    await r.key("Escape"); await r.key("ArrowLeft"); ok("closed: the end has the keys", await r.page.evaluate("!!document.activeElement.closest('.ytp-end')"), await cls(r))
    # opened on a video: one chosen at its end takes its place, and there is only Home to go back to.
    await setting(r, "autoplay", True); u = urllib.parse.urlparse(r.page.url); f = await watch.open_page(r.page.context.browser, f"{u.scheme}://{u.netloc}", TV, "/watch?v=vid00000003")
    await f.player("(player.play(), player.video.currentTime = player.video.duration - 1)"); await f.wait(2800); await f.key("ArrowDown"); v = (await at(f))["vid"]
    await f.key("Enter"); await f.wait(2500); ok("chosen at the end of the first page", v and v in f.page.url, (v, f.page.url))
    await f.player("(player.play(), player.video.currentTime = player.video.duration - 1)"); await f.wait(2800); await f.key("Escape"); await f.wait(1500)
    ok("Back from it: Home", path(f) == "/", f.page.url); await f.page.context.close(); await setting(r, "autoplay", False)


async def arabic(r):
    """right to left: the menu is on the right, and left goes on where right does elsewhere"""
    for name, url in (("playlist", "/playlist?list=HP1"), ("results", "/results?search_query=ridge"), ("history", "/feed/history"), ("channel", "/channel/" + CHANNEL), ("posts", f"/channel/{CHANNEL}/community"), ("settings", "/settings"), ("you", "/feed/you")):
        await go(r, url); await r.shot("arabic-" + name); ok(f"Arabic, {name}: in focus, not wider than the screen", (await at(r))["in"] == "page" and await wide(r), await at(r))
        for _ in range(16):
            if (await at(r))["menu"]: break
            await r.key("ArrowRight")
        ok(f"Arabic, {name}: the menu is on the right", (await at(r))["menu"], await at(r)); await r.key("ArrowLeft")
    await go(r, "/results?search_query=ridge"); await r.page.evaluate("document.querySelector('.sp-q').focus()"); await r.key("ArrowLeft"); ok("Arabic: the filters left of the words", "filt" in await cls(r), await cls(r))
    await r.key("Enter"); await r.wait(300); await r.shot("arabic-filters"); await r.key("Escape")
    await r.page.evaluate("document.querySelector('.tv-bell').click()"); await r.wait(500); await r.shot("arabic-bell"); await r.key("Escape")
    await go(r, "/shorts", 3000); await r.key("ArrowLeft"); await r.shot("arabic-short"); a = await cls(r)
    side = await r.page.evaluate("document.querySelector('.ss-act').getBoundingClientRect().left < document.querySelector('.short-slide .ytp').getBoundingClientRect().left")
    ok("Arabic, Shorts: the buttons on the side the key says", side and "sa" in a, (side, a))
    await go(r, "/watch?v=vid00000005&list=HP1&index=6", 3500); await r.key("ArrowDown", "ArrowDown"); await r.wait(1800)
    for t in ("info", "list", "words", "chat"):
        await r.page.evaluate("(k) => document.querySelector(`.tvd-tabs [data-tab=${k}]`).click()", t); await r.wait(800); await r.shot("arabic-details-" + t)
    await r.key("Escape"); await r.player("(player.video.currentTime = player.video.duration - 1)"); await setting(r, "autoplay", False); await r.wait(2600); await r.shot("arabic-end"); ok("Arabic: the end", await r.count(".ytp-end.show") == 1)


async def bell(r):
    """the notifications: what was watched is not new, and what happens while the server is slow or away"""
    new = lambda: r.page.evaluate("[...document.querySelectorAll('.bl-it.new')].map((x) => x.dataset.id)")
    forget = lambda: r.page.evaluate("async () => (await import('/y/util.js')).dropCache('/yt/feed')")
    press = lambda: r.page.evaluate("document.querySelector('.tv-bell').focus(); document.querySelector('.tv-bell').click()")
    await go(r, "/feed/history"); await press(); await r.wait(500); a = await new(); ok("new ones are listed", len(a) > 3, a); await r.key("Escape")
    await r.page.evaluate("async (id) => (await import('/y/core.js')).setPosCache(id, 300, 300)", a[1]); await r.wait(300)
    await press(); await r.wait(500); b = await new(); ok("one that was watched is not new", b == [x for x in a if x != a[1]], (a, b)); await r.key("Escape")
    feed = re.compile(r"/api/p/yt/feed")
    await r.page.route(feed, lambda x: x.abort()); await forget(); await press(); await r.wait(500)
    ok("the server is away: it says so, Try again is in focus", "again" in await cls(r) and await r.count(".bl-it") == 0, await cls(r)); await r.shot("bell-away")
    await r.page.unroute(feed); await r.key("Enter"); await r.wait(600); ok("and there they are", len(await new()) == len(b) and "bl-it" in await cls(r), await cls(r)); await r.key("Escape")
    async def late(x): await asyncio.sleep(1.5); await x.continue_()
    await r.page.route(feed, late); await forget(); await press(); await r.wait(300)
    ok("a slow answer: the box is there at once", await r.count("#modal.show .bell .spinner") == 1); await r.key("Escape")
    ok("Back closes it", await r.count("#modal.show") == 0); await r.wait(1800); ok("and the answer does not open it again", await r.count("#modal.show") == 0)
    await r.page.unroute(feed)
    # The first unread video can be below the visible part of the list.
    await r.page.evaluate("async ids => (await import('/y/util.js')).local.set('bellRead', ids)", a[:8])
    await press(); await r.page.wait_for_selector(".bl-it.new")
    visible = lambda: r.page.evaluate("""() => { const a = document.activeElement, row = a.getBoundingClientRect(), list = document.querySelector('.bl').getBoundingClientRect();
        return row.top >= list.top && row.bottom <= list.bottom && a.dataset.id; }""")
    ok("the first unread video is in focus and in view", await visible() == a[8])
    await r.page.locator(".allread").focus(); await r.key("Enter")
    ok("after Mark all as read the first video is in view again", await visible() == a[0])
    await r.key("Escape")


async def pointer(r):
    """the pointer of an LG remote: held on a video it opens the menu, and letting go opens nothing"""
    await go(r, "/feed/history"); b = await r.page.locator("#page .card .th").first.bounding_box(); x, y = b["x"] + 90, b["y"] + 60; m = r.page.mouse
    await m.move(x, y); await m.down(); await r.wait(700); await m.up(); await r.wait(300); await r.shot("hold")
    ok("held: the menu, and no video", await r.count("#popup.show .mi") > 3 and path(r) == "/feed/history")
    t = await r.page.locator("#popup").inner_text(); ok("without what a TV cannot do", "Share" not in t and "Send to" not in t, t); await r.key("Escape")
    await r.wait(300); await m.down(); await m.move(x + 200, y, steps=4); await r.wait(600); await m.up(); await r.wait(300); ok("moved on meanwhile: no menu", await r.count("#popup.show") == 0); await go(r, "/feed/history")
    await m.move(x, y); await m.down(); await m.up(); await r.wait(1500); ok("a short press: the video", path(r) == "/watch", r.page.url)


PARTS = {"lists": lists, "search": search, "posts": posts, "shorts": shorts, "details": details, "end": end, "late": late, "arabic": arabic, "bell": bell, "pointer": pointer}

async def main():
    watch.media()
    server = ThreadingHTTPServer(("127.0.0.1", 0), Server)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    origin = "http://localhost:%d" % server.server_port
    async with async_playwright() as pw:
        b = await pw.chromium.launch(executable_path=CHROME, args=["--no-sandbox", "--autoplay-policy=no-user-gesture-required"])
        for name in sys.argv[1:] or PARTS:
            print("==", name)
            await PARTS[name](await open_page(b, origin, LG if name == "pointer" else TV, "/", settings={"lang": "ar"} if name == "arabic" else None))
        await b.close()
    print("failed: " + ", ".join(watch.bad) if watch.bad else "all good")

if __name__ == "__main__":
    asyncio.run(main())
    sys.exit(bool(watch.bad))
