import { settings } from "./util.js";
import { $t } from "./i18n.js";
import { sha256Prefix } from "./sha256.js";
const byPrefix = /* @__PURE__ */ new Map();
const brands = /* @__PURE__ */ new Map();
let running = 0;
const waiting = [];
function limited(fn) {
  return new Promise((ok) => {
    const go = () => {
      running++;
      fn().then(ok, () => ok({})).finally(() => {
        var _a;
        running--;
        (_a = waiting.shift()) == null ? void 0 : _a();
      });
    };
    running < 4 ? go() : waiting.push(go);
  });
}
const clean = (s) => String(s || "").replace(/(^|\s)>(?=\S)/g, "$1").trim();
function pickBranding(b) {
  if (!b) return null;
  const ok = (x) => x && (x.locked || x.votes >= 0);
  const t = (b.titles || []).find(ok), th = (b.thumbnails || []).find(ok);
  const title = t && !t.original ? clean(t.title) : "";
  const time = th && !th.original && typeof th.timestamp === "number" && th.timestamp >= 0 ? th.timestamp : null;
  return title || time != null ? { title, time } : null;
}
async function branding(id) {
  if (brands.has(id)) return brands.get(id);
  const p = sha256Prefix(id);
  if (!byPrefix.has(p)) {
    byPrefix.set(p, limited(() => fetch(`https://sponsor.ajay.app/api/branding/${p}`, { referrerPolicy: "no-referrer" }).then((r) => r.ok ? r.json() : {})));
  }
  const all = await byPrefix.get(p);
  const b = pickBranding(all && all[id]);
  brands.set(id, b);
  return b;
}
function apply(node, id, b) {
  if (!b || node.dataset.da === "done") return;
  node.dataset.da = "done";
  const t = node.matches("[data-da-vid]") ? node : node.querySelector(".t");
  if (b.title && t) {
    const orig = t.textContent;
    t.textContent = b.title;
    t.title = $t("원래 제목: {0}", orig);
  }
  const img = node.querySelector(":scope > .th img, :scope > a.th img");
  if (b.time != null && img && settings.dearrowThumbs && !node.classList.contains("short")) {
    const orig = img.getAttribute("src");
    img.onerror = () => {
      img.onerror = null;
      img.src = orig;
    };
    img.src = `/api/p/yt/dathumb?v=${encodeURIComponent(id)}&t=${+b.time.toFixed(3)}`;
  }
}
function want(node) {
  const id = node.dataset.vid || node.dataset.daVid;
  if (!id || node.dataset.da || !/^[\w-]{11}$/.test(id)) return;
  node.dataset.da = "asked";
  branding(id).then((b) => {
    if (node.isConnected) apply(node, id, b);
  }).catch(() => {
  });
}
const SEL = ".card[data-vid], [data-da-vid]";
function scan(root) {
  var _a, _b;
  if ((_a = root.matches) == null ? void 0 : _a.call(root, SEL)) want(root);
  (_b = root.querySelectorAll) == null ? void 0 : _b.call(root, SEL).forEach(want);
}
function initDeArrow() {
  new MutationObserver((ms) => {
    if (!settings.dearrow) return;
    for (const m of ms) for (const n of m.addedNodes) if (n.nodeType === 1) scan(n);
  }).observe(document.body, { childList: true, subtree: true });
  if (settings.dearrow) scan(document.body);
}
export {
  branding,
  initDeArrow,
  pickBranding
};
