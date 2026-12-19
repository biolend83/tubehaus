// engine.js without the network: what can be checked from answers written here.
//   node ios/engine/engine-offline-test.mjs
import fs from "node:fs";
import vm from "node:vm";

const src = fs.readFileSync(new URL("./engine.js", import.meta.url), "utf8");
const ctx = vm.createContext({ console });
vm.runInContext(src, ctx);
const js = (code) => vm.runInContext(code, ctx);

const ok = (cond, what) => { console.log((cond ? "  ok   " : "  FAIL ") + what); if (!cond) process.exitCode = 1; };

let answer = () => ({ error: "nothing here" });
let cid = 0;
async function run(op, ...args) {
  const id = ++cid;
  ctx.__args = JSON.stringify(args);
  ctx.__env = JSON.stringify({ hl: "en", gl: "US", players: null });
  js(`__run(${id}, ${JSON.stringify(op)}, __args, __env)`);
  for (let round = 0; round < 200; round++) {
    await new Promise((r) => setTimeout(r, 0));
    const done = JSON.parse(js(`__take(${id})`));
    if (done.state === "ok") return done.value;
    if (done.state === "error") throw Object.assign(new Error(done.message), done);
    for (const req of JSON.parse(js("__drain()"))) {
      ctx.__in = JSON.stringify(answer(req));
      js(`__reply(${req.rid}, __in)`);
    }
  }
  throw new Error("no answer");
}

console.log("engine version", js("ENGINE_VERSION"));

// In Indonesian YouTube writes a length "15.59", not "15:59" (#615), as Android's DottedLengthTest
for (const [s, n] of [["4:05", 245], ["1:02:03", 3723], ["4.05", 245], ["15.59", 959], ["1.02.03", 3723], [" 15.59 ", 959]]) {
  ok(js(`secondsOf(${JSON.stringify(s)})`) === n, `secondsOf("${s}") is ${n}`);
}
for (const s of ["4.5", "1.234", "1.2.3", "4K", "New", "Baru", ""]) {
  ok(js(`secondsOf(${JSON.stringify(s)})`) === 0 && !js(`isLength(${JSON.stringify(s)})`), `"${s}" is no length`);
}
ok(!js(`isLength("1975")`) && js(`isLength("3.38")`) && js(`isLength("3:38")`), "a plain number is no length, 3.38 and 3:38 are");

// a video on a channel's Videos tab as it came in Indonesian (hl=id, 2026-12-19), cut down: "Baru" ("New") first
const page = JSON.parse(`{"contents":[{"lockupViewModel":{"contentId":"h_eoe--f5Jk","contentType":"LOCKUP_CONTENT_TYPE_VIDEO",
  "contentImage":{"thumbnailViewModel":{"overlays":[{"thumbnailBottomOverlayViewModel":{"badges":[
    {"thumbnailBadgeViewModel":{"text":"Baru","badgeStyle":"THUMBNAIL_OVERLAY_BADGE_STYLE_DEFAULT"}},
    {"thumbnailBadgeViewModel":{"text":"15.59","badgeStyle":"THUMBNAIL_OVERLAY_BADGE_STYLE_DEFAULT"}}]}}]}},
  "metadata":{"lockupMetadataViewModel":{"title":{"content":"Video"},
    "metadata":{"contentMetadataViewModel":{"metadataRows":[{"metadataParts":[{"text":{"content":"1,2 rb x ditonton"}},{"text":{"content":"3 hari yang lalu"}}]}]}}}}}}]}`);
ctx.__page = page;
const items = js(`parseItems(__page.contents)`);
const v = (items.items || items).filter((x) => x.type === "video");
ok(v.length === 1 && v[0].lengthSec === 959, `a lockup with "Baru" and "15.59" is ${v[0]?.lengthSec} s`);

// A channel's RSS that hangs until the app gives up (the app answers {error} without a status) counts as down, as a
// 500 does: after 8 in a row, while the Videos tab still loads, RSS isn't asked for an hour
js(`channel = async function () {
  return { items: { items: [video({ id: "aaaaaaaaaaa", title: "x", channelId: "UCaaaaaaaaaaaaaaaaaaaaaa", publishedText: "1 day ago" })] } };
}`);
for (const [what, reply] of [["no answer in time", { error: "The request timed out." }], ["a 500", { status: 500, body: "" }]]) {
  js(`rssFails = 0; rssDownUntil = 0`);
  let asked = 0;
  answer = (req) => {
    if (req.kind === "http" && req.url.includes("/feeds/videos.xml")) { asked++; return reply; }
    return { error: "nothing here" };
  };
  for (let i = 0; i < 12; i++) await run("feed", "UCaaaaaaaaaaaaaaaaaaaaaa");
  ok(asked === 8, `RSS with ${what}: asked on ${asked} of 12 loads, then left for an hour`);
}

// a lost connection with the page not loading either says nothing about the feeds
js(`channel = async function () { throw ytError("No connection to YouTube", "NETWORK"); }`);
js(`rssFails = 0; rssDownUntil = 0`);
answer = () => ({ error: "The Internet connection appears to be offline." });
for (let i = 0; i < 12; i++) await run("feed", "UCaaaaaaaaaaaaaaaaaaaaaa").catch(() => {});
ok(js("rssFails") === 0 && js("rssDownUntil") === 0, "offline: RSS still counts as up");
