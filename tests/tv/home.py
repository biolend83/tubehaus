#!/usr/bin/env python3
"""The menu, Home and the search in TV mode, driven like a remote does it. Set up as watch.py, whose invented server it uses:

    python3 tests/tv/home.py             # under two minutes; pictures of the screens in tests/tv/.cache
    python3 tests/tv/home.py lg arabic   # only these of: tv lg arabic half others (at the same time, in shells of their own)"""
import asyncio, json, os, re, sys, threading, urllib.parse
from http.server import ThreadingHTTPServer
from playwright.async_api import async_playwright
import watch
from watch import CACHE, CHANNEL, CHROME, LG, NOW, PHONE, TV, VIDEOS, ok, open_page

VIDEOS.extend({**VIDEOS[i % 6], "videoId": "vid%08d" % i, "title": f"{VIDEOS[i % 6]['title']} ({i})"} for i in range(6, 40))
FEED = [{"id": v["videoId"], "title": v["title"], "author": v["author"], "authorId": CHANNEL, "published": NOW - 3600 * (i + 1), "len": 300} for i, v in enumerate(VIDEOS[:3])]


# left half-watched: where each video stopped and its length; the last two were hardly begun and as good as over.
# The history is a list of its own: taking a place out of POS leaves it alone, as on the server
POS, HIST, DELETED = {}, [], []
def half_watched(n=6):
    POS.clear(); DELETED.clear()
    POS.update({"vid%08d" % i: [300 - 20 * (i - 20), 600] for i in range(20, 20 + n)})
    if n == 6: POS.update(vid00000026=[10, 600], vid00000027=[590, 600])
    HIST[:] = list(POS)

# these play the longer file, which goes beyond the places above
video = watch.video
watch.video = lambda i, fast: {**video(i, fast), **({"adaptiveFormats": []} if i >= 20 else {})}


class Server(watch.Server):
    def do_GET(self):
        u = urllib.parse.urlparse(self.path); p, q = u.path, urllib.parse.parse_qs(u.query)
        if p == "/api/p/yt/hist" and HIST: return self.out({"items": [{**FEED[0], "id": i, "title": "Half " + i, "at": NOW} for i in HIST[:int(q.get("n", ["200"])[0])]]})
        if p == "/api/p/yt/pos" and self.command == "GET": return self.out(POS)
        if p == "/api/p/yt/pos/del":
            d = json.loads(self.rfile.read(int(self.headers["Content-Length"]))); DELETED.append(d)
            for i in list(POS) if d.get("all") else d["ids"]: POS.pop(i, None)
            return self.out({"ok": True})
        if p == "/api/p/yt/hist/del":
            d = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            HIST[:] = [] if d.get("all") else [i for i in HIST if i != d.get("id")]
            return self.out({"ok": True})
        if p == "/api/p/yt/feed": return self.out({"items": FEED, "at": NOW})
        if p == "/api/p/yt/hist": return self.out({"items": []})
        if p == "/api/v1/search/suggestions": return self.out({"suggestions": ["night train", "night sky"]})
        super().do_GET()
    do_POST = do_HEAD = do_GET


NAMES = ["Search", "Home", "Shorts", "Subscriptions", "Music", "Trending", "You", "Notifications", "Settings", "Account"]
WHERE = """() => { const a = document.activeElement, r = a.getBoundingClientRect(), m = a.closest('#mguide');
    return { id: a.id, menu: !!m, name: m ? a.querySelector('span').textContent : '', vid: a.closest('.card')?.dataset.vid || '', chip: a.matches('.chip'), in: a.closest('#popup, #page')?.id || '',
        x: r.left + r.width / 2, y: r.top + r.height / 2, seen: r.top >= 0 && r.bottom <= innerHeight && r.left >= 0 && r.right <= innerWidth, ring: getComputedStyle(a).outlineStyle }; }"""
at = lambda r: r.page.evaluate(WHERE)
is_open = lambda r: r.page.evaluate("document.body.classList.contains('railopen')")
shown = lambda r, s: r.page.locator(s).is_visible()


async def to_menu(r, out="ArrowLeft"):
    for _ in range(8):
        if (await at(r))["menu"]: return
        await r.key(out)


async def choose(r, name):
    """to an item of the menu, from anywhere in it"""
    for _ in NAMES: await r.key("ArrowUp")
    for _ in NAMES:
        if (await at(r))["name"] == name: return
        await r.key("ArrowDown")


async def grid(r, tag, out="ArrowLeft", back="ArrowRight"):
    a = await at(r)
    ok("Home starts on its first video", a["vid"] == await r.page.evaluate("document.querySelector('#page .card').dataset.vid"), a)
    ok("no header", not await shown(r, "#mast"))
    ok("three videos in a row", await r.page.evaluate("getComputedStyle(document.querySelector('#page .vgrid')).gridTemplateColumns.split(' ').length") == 3)
    ok("nothing wider than the screen", await r.page.evaluate("document.documentElement.scrollWidth <= innerWidth"))
    ok("the page keeps clear of the menu", await r.page.evaluate("""() => { const m = document.querySelector('#mguide').getBoundingClientRect(), c = document.querySelector('#page .vgrid').getBoundingClientRect();
        return m.width > 60 && (m.left > 200 ? c.right < m.left : c.left > m.right); }"""))
    await r.shot("home-" + tag)
    await r.key(back, back); b = await at(r)
    ok("two steps on: the end of the row", abs(b["y"] - a["y"]) < 2 and abs(b["x"] - a["x"]) > 900, b)
    await r.key(back); ok("and no further", (await at(r))["vid"] == b["vid"], await at(r))
    await r.key("ArrowDown"); await r.wait(500); b = await at(r)
    ok("down: the next row, to be seen in full", b["seen"] and b["vid"] != a["vid"], b)
    await r.key(out, out)
    b = await at(r); await r.key(out); c = await at(r)
    ok("beside the first video of a row: the menu, on the page it is", c["menu"] and c["name"] == NAMES_OF[tag][1] and await is_open(r), c)
    await r.shot("menu-" + tag)
    ok("its names are drawn", await r.page.evaluate("getComputedStyle(document.querySelector('#mguide a span')).opacity") == "1")
    await r.key(out); ok("nothing beyond it", (await at(r))["name"] == c["name"])
    await r.key(back); d = await at(r)
    ok("and back to the same video", d["vid"] == b["vid"] and not await is_open(r), d)
    await r.key("ArrowUp", "ArrowUp"); ok("over the videos: the topics", (await at(r))["chip"], await at(r))
    for _ in range(20): await r.key(back)
    e = await at(r); ok("the last topic is drawn in", e["chip"] and e["seen"], e)
    for _ in range(24):
        if (await at(r))["menu"]: break
        await r.key(out)
    ok("left of the topics is the menu, too", (await at(r))["menu"], await at(r))


async def menu(r):
    await choose(r, "Search")
    seen = [(await at(r))["name"]]
    for _ in range(12):
        await r.key("ArrowDown")
        n = (await at(r))["name"]
        if n != seen[-1]: seen.append(n)
    ok("the menu, from top to bottom", seen == NAMES, seen)
    ok("the number of new videos at the bell", await r.page.locator(".tv-bell i").inner_text() == "3")
    await choose(r, "Notifications"); await r.key("Enter"); await r.wait(400)
    new = lambda: r.page.evaluate("[document.activeElement.matches('.bl-it.new'), document.querySelectorAll('.bl-it.new').length]")
    ok("the notifications open with the first new one in focus", await new() == [True, 3], await new())
    await r.shot("bell")
    await r.key("Escape"); ok("Back: the menu again", (await at(r))["name"] == "Notifications" and not await shown(r, "#modal"), await at(r))
    ok("looked at only: still new", await r.page.locator(".tv-bell i").inner_text() == "3")
    await r.key("Enter"); await r.wait(400); await r.key("ArrowUp", "Enter"); await r.wait(400)
    ok("all read: no number, and the button is gone", await r.page.locator(".tv-bell i").inner_text() == "" and await r.count(".allread") == 0 and (await new())[1] == 0, await new())
    await r.key("Escape")
    await choose(r, "Account"); await r.key("Enter"); await r.wait(300); await r.shot("account")
    ok("the account's list", (await at(r))["in"] == "popup" and await r.count("#popup [data-a=incognito]") == 1, await at(r))
    ok("beside the menu, on the screen", await r.page.evaluate("""() => { const p = document.querySelector('#popup').getBoundingClientRect(), m = document.querySelector('#mguide').getBoundingClientRect();
        return p.left >= m.right && p.top >= 0 && p.bottom <= innerHeight && p.right <= innerWidth; }""") and await is_open(r))
    await r.page.evaluate("document.querySelector('#popup [data-a=incognito]').click()"); await r.wait(300)
    ok("incognito shows in the menu while it is on", await shown(r, ".tv-incog"))
    await r.page.evaluate("document.querySelector('.tv-incog').focus()")
    await r.key("Enter"); await r.wait(200)
    ok("and a press ends it", not await shown(r, ".tv-incog") and (await at(r))["name"] == "Notifications", await at(r))
    await choose(r, "Home"); await r.key("Enter"); await r.wait(300)
    ok("the page it already is: back into it", not await is_open(r), await at(r))
    await to_menu(r); await choose(r, "Settings"); await r.key("Enter"); await r.wait(1500)
    a = await at(r)
    ok("Settings, with the focus in it", r.page.url.endswith("/settings") and a["in"] == "page" and not await is_open(r), a)
    await r.shot("settings")
    await r.key("Escape"); await r.wait(1500)


async def search(r, out="ArrowLeft"):
    await to_menu(r, out)
    for _ in NAMES: await r.key("ArrowUp")
    await r.key("Enter"); await r.wait(200)
    ok("the search opens, ready to type", (await at(r))["id"] == "q" and await shown(r, "#mast"), await at(r))
    await r.page.keyboard.type("night"); await r.wait(500); await r.shot("search")
    await r.key("ArrowDown"); ok("down goes into the suggestions", await r.page.locator("#q").input_value() == "night train")
    await r.key("ArrowUp"); ok("up past the first suggestion restores what was typed", await r.page.locator("#q").input_value() == "night")
    # Edit the preview back to the same text before new suggestions arrive.
    suggestions = "**/api/v1/search/suggestions?*"
    await r.page.route(suggestions, lambda x: x.abort())
    await r.key("ArrowDown", "Backspace", "n", "ArrowUp")
    ok("up keeps the edited search", await r.page.locator("#q").input_value() == "night train")
    await r.page.unroute(suggestions)
    await r.key("Escape"); a = await at(r)
    ok("Back: the menu, nothing searched", a["menu"] and not await shown(r, "#mast") and "/results" not in r.page.url and await r.page.locator("#q").input_value() == "", a)
    await r.key("Enter"); await r.page.keyboard.type("ridge"); await r.key("Enter"); await r.wait(1800)
    a = await at(r)
    ok("the results, with the first in focus", "search_query=ridge" in r.page.url and a["vid"] and not await shown(r, "#mast"), (r.page.url, a))
    await r.shot("results")
    await r.key("Escape"); await r.wait(1500)
    ok("Back: Home", urllib.parse.urlparse(r.page.url).path == "/", r.page.url)


async def shorts(r):
    """the row of Shorts over the videos: its ring is not cut off, and it goes on beyond the screen"""
    if not await r.page.evaluate("!!document.activeElement.closest('.shorts-row')"): await r.key("ArrowUp")      # it came after the videos
    await r.shot("shorts")
    cut = """() => { const a = document.activeElement.getBoundingClientRect(), b = document.activeElement.closest('.shorts-row').getBoundingClientRect();
        return a.left - b.left > 8 && b.right - a.right > 8 && a.top - b.top > 8; }"""
    ok("Shorts: the ring has room", await r.page.evaluate(cut))
    for _ in range(14): await r.key("ArrowRight")
    ok("Shorts: the last one, too", await r.page.evaluate(cut) and (await at(r))["seen"], await at(r))


async def way_back(r, down=2):
    """Home mixes its videos anew each time: going back, it is the one that was left, at its place"""
    await r.key(*["ArrowDown"] * down); a = await at(r); order = "[...document.querySelectorAll('#page .card')].slice(0, 24).map((x) => x.dataset.vid).join()"; before = await r.page.evaluate(order)
    await r.key("Enter"); await r.wait(2500)
    ok("OK plays the video, without the menu", a["vid"] in r.page.url and not await shown(r, "#mguide"), r.page.url)
    await r.key("Escape"); await r.wait(2500)
    if "/watch" in r.page.url: await r.key("Escape"); await r.wait(2500)
    ok("Back stands on it again", (await at(r))["vid"] == a["vid"] and await r.page.evaluate(order) == before, (a, await at(r)))


ROW = "[...document.querySelectorAll('#page .h2-cont .card')].map((x) => x.dataset.vid)"
IN_ROW = "!!document.activeElement.closest('.h2-cont-row')"


async def half(r, name="", on="ArrowRight"):
    """Home starts with what was left half-watched"""
    row = lambda: r.page.evaluate(ROW); in_row = lambda: r.page.evaluate(IN_ROW); a = await at(r); v = await row()
    ok(name + "what was left half-watched comes first", v == ["vid%08d" % i for i in range(20, 26)], v)
    ok(name + "and has the focus", a["vid"] == v[0] and await in_row() and a["seen"], a); await r.shot("half" + name[:1])
    ok(name + "how far each one got", await r.page.evaluate("[...document.querySelectorAll('.h2-cont .resume i')].map((x) => parseInt(x.style.width)).join()") == "50,46,43,40,36,33")
    for i in range(1, 6): await r.key(on); await r.wait(350); a = await at(r); ok(f"{name}the next one, {i}", a["vid"] == v[i] and a["seen"], a)
    await r.key(on); ok(name + "and no further", (await at(r))["vid"] == v[5], await at(r))
    await r.key("ArrowDown"); await r.wait(400); ok(name + "down: the list", not await in_row() and (await at(r))["vid"], await at(r)); await r.key("ArrowUp"); await r.wait(400); ok(name + "up: the row again", await in_row(), await at(r))
    if name: return
    a = await at(r); await r.key("Enter"); await r.wait(2500); ok("OK: on from where it stopped", a["vid"] in r.page.url and "&t=%d" % POS[a["vid"]][0] in r.page.url, r.page.url)
    p = POS[a["vid"]][0]; t = await r.time(); await r.wait(1000); u = await r.time(); ok("and it plays from there", p - 1 <= t < p + 15 and u > t, (p, t, u))
    async def leave():
        await r.key("Escape"); await r.wait(2500)
        if "/watch" in r.page.url: await r.key("Escape"); await r.wait(2500)
    await r.player("player.video.currentTime = %d" % (p + 40)); await r.wait(600); await leave()
    ok("Back stands on it again", (await at(r))["vid"] == a["vid"] and await in_row(), await at(r))
    n = await r.player("player.mode"); await r.key("Enter"); await r.wait(1500); t = await r.time()
    ok("OK on what goes on in the mini player: on from where that is", n == "mini" and a["vid"] in r.page.url and t >= p + 40, (n, r.page.url, t))
    await leave()
    await r.page.evaluate("async () => (await import('/y/watch.js')).stopPlayer()"); half_watched(); await r.page.reload(); await r.wait(2500)
    # one of them out of it, by its menu and with the pointer
    v = await row(); a = (await at(r))["vid"]; await r.key("ContextMenu"); await r.wait(300); n = await r.count("#popup.show .mi[data-a=uncont]")
    for _ in range(14):
        if await r.page.evaluate("document.activeElement.dataset.a === 'uncont'"): break
        await r.key("ArrowDown")
    await r.shot("half-menu"); await r.key("Enter"); await r.wait(600); i = v.index(a); v.remove(a); b = await at(r)
    ok("its menu: out of the row, only the place it stopped at", n == 1 and await row() == v and DELETED == [{"ids": [a]}], (n, await row(), DELETED)); ok("the one beside it has the focus", b["vid"] == v[min(i, len(v) - 1)] and await in_row(), b)
    await r.page.locator(".h2-ci").first.hover(); await r.page.locator(".h2-ci .h2-c-x").first.click(); await r.wait(400); ok("with the pointer: its button", await row() == v[1:] and DELETED[-1] == {"ids": v[:1]}, DELETED)
    await r.page.evaluate("document.querySelector('.vgrid .card[data-vid] .dots').click()"); await r.wait(200); ok("not in the menu of other videos", await r.count("#popup.show .mi") > 3 and await r.count("#popup .mi[data-a=uncont]") == 0); await r.key("Escape")
    # all of them
    await r.page.evaluate("[...document.querySelectorAll('.h2-cont .th')].at(-1).focus()"); await r.wait(400); await r.key("ArrowUp"); ok("over the end of the row: clear all", await r.page.evaluate("document.activeElement.matches('.h2-cont-clear')"), await at(r)); await r.key("Enter"); await r.wait(400); await r.shot("half-clear")
    await r.page.evaluate("[...document.querySelectorAll('#modal button')].at(-1).focus()"); await r.key("Enter"); await r.wait(600); b = await at(r)
    ok("gone, and the list has the focus", await r.count(".h2-cont") == 0 and DELETED[-1] == {"all": True} and b["in"] == "page" and b["vid"], (DELETED, b))
    ok("the history is as it was", len(HIST) == 8, HIST)
    # again, with an answer that comes only once the remote has gone on
    asked, answer = asyncio.Event(), asyncio.Event()
    async def held(x): asked.set(); await answer.wait(); await x.continue_()
    half_watched(); await r.page.reload(); await r.page.wait_for_selector(".h2-cont"); await r.wait(1500); await r.page.route("**/api/p/yt/pos/del", held)
    await r.page.evaluate("document.querySelector('.h2-cont-clear').focus()"); await r.key("Enter"); await r.page.wait_for_selector("#modal button")
    await r.page.evaluate("[...document.querySelectorAll('#modal button')].at(-1).focus()"); await r.key("Enter"); await asyncio.wait_for(asked.wait(), 10); await r.wait(300)
    await r.page.evaluate("document.querySelectorAll('#page .vgrid .card .th')[2].focus()"); a = await at(r); n = await r.count(".h2-cont"); answer.set()
    await r.page.wait_for_selector(".h2-cont", state="detached", timeout=10000); await r.wait(200); b = await at(r)
    ok("a slow answer: the focus stays where the remote went", n == 1 and a["vid"] and b["vid"] == a["vid"], (n, a, b)); await r.page.unroute("**/api/p/yt/pos/del")
    ok("and the history as it was", len(HIST) == 8, HIST)
    # more than the row holds, and some of them hidden
    half_watched(13); await r.page.reload(); await r.wait(2500); v = await row(); ok("ten at most", v == HIST[:10], v)
    # watched to its end it leaves the row. The list below has it, too (not the last six, and all of it loaded: its order is a new one each time)
    await r.page.evaluate("scrollTo(0, 99999)"); await r.wait(800); await r.page.evaluate("scrollTo(0, 0)"); await r.wait(300)
    await r.page.evaluate("document.querySelectorAll('.h2-cont .card .th')[7].focus()"); await r.key("Enter"); await r.wait(2500); n = v[7] in r.page.url; old = POS[v[7]]; POS[v[7]] = [590, 600]; await leave(); await r.wait(600); b = await at(r)
    ok("watched to its end: Back stands on it in the list", n and b["vid"] == v[7] and not await in_row() and b["seen"] and v[7] not in await row(), b); POS[v[7]] = old
    await r.page.evaluate("async () => (await import('/y/watch.js')).stopPlayer()")
    await r.page.evaluate("async (ids) => { const c = await import('/y/core.js'); ids.forEach((i) => c.state.hidden.add(i)); c.navigate('/?'); }", HIST[:3]); await r.wait(2500); v = await row()
    ok("the next ones take the place of hidden ones", v == HIST[3:], v)
    # a server that takes its time, and the setting
    slow = re.compile(r"/api/p/yt/pos\?"); half_watched()
    async def later(x): await asyncio.sleep(4); await x.continue_()
    await r.page.route(slow, later); await r.page.reload(); await r.wait(3800); a = await at(r); n = await r.count("#page .vgrid .card"); await r.wait(3000)
    ok("a slow answer: the list is there, and nothing moves", n > 3 and a["vid"] and await r.count(".h2-cont") == 0 and (await at(r))["y"] == a["y"], (n, a, await at(r))); await r.page.unroute(slow)
    await r.page.reload(); await r.wait(2500); n = await r.count(".h2-cont"); await r.page.evaluate("async () => { (await import('/y/util.js')).settings.homeContinue = false; }"); await r.wait(300); await r.page.reload(); await r.wait(2500)
    ok("switched off it stays away", n == 1 and await r.count(".h2-cont") == 0, n)
    await r.page.evaluate("async () => (await import('/y/core.js')).navigate('/settings')"); await r.wait(1000); t = await r.page.evaluate("document.querySelector('[data-k=homeContinue]').closest('.sx-row').textContent")
    ok("the setting says where it is on a TV", "at the top of Home" in t, t)


NAMES_OF = {"tv": NAMES, "lg": NAMES, "arabic": [None, None]}      # Arabic: read from the page
PARTS = sys.argv[1:] or ["tv", "lg", "arabic", "half", "others"]

async def main():
    watch.media()
    server = ThreadingHTTPServer(("127.0.0.1", 0), Server)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    origin = "http://localhost:%d" % server.server_port
    async with async_playwright() as pw:
        b = await pw.chromium.launch(executable_path=CHROME, args=["--no-sandbox", "--autoplay-policy=no-user-gesture-required"])
        for name, ua in (("tv", TV), ("lg", LG)):
            if name not in PARTS: continue
            print("==", name)
            r = await open_page(b, origin, ua, "/", settings={"homeShorts": False})
            await grid(r, name); await menu(r); await search(r); await way_back(r); await way_back(r, 6)
        if "arabic" in PARTS:
            print("== Arabic")
            r = await open_page(b, origin, TV, "/", settings={"lang": "ar", "homeShorts": False})
            NAMES_OF["arabic"][1] = await r.page.evaluate("document.querySelector('#mguide a[data-r=home] span').textContent")
            ok("the menu is on the right", await r.page.evaluate("document.querySelector('#mguide').getBoundingClientRect().right === innerWidth"))
            await grid(r, "arabic", "ArrowRight", "ArrowLeft"); await search(r, "ArrowRight")
        if "lg" in PARTS: await shorts(await open_page(b, origin, LG, "/"))
        if "half" in PARTS:
            print("== half-watched"); half_watched()
            r = await open_page(b, origin, TV, "/", settings={"lang": "ar", "homeShorts": False}); await half(r, "Arabic: ", "ArrowLeft"); await r.page.context.close()
            await half(await open_page(b, origin, TV, "/", settings={"homeShorts": False})); POS.clear(); HIST.clear()
        if "others" in PARTS: print("== not a TV")
        for name, ua, size in (("computer", None, (1440, 900)), ("phone", PHONE, (412, 915))) if "others" in PARTS else ():
            r = await open_page(b, origin, ua, "/", size)
            ok(f"{name}: the header, and the menu as it was", await shown(r, "#mast") and await r.count("#mguide button") == 0 and await r.count("#mguide a") == 5)
            await r.shot(name)
        await b.close()
    print("failed: " + ", ".join(watch.bad) if watch.bad else "all good")

if __name__ == "__main__":
    asyncio.run(main())
    sys.exit(bool(watch.bad))
