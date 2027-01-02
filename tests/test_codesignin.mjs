// node tests/test_codesignin.mjs
// Verify codeView() listener cleanup and copy-link guard in web/y/codesignin.js.
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";

const src = readFileSync(new URL("../web/y/codesignin.js", import.meta.url), "utf8")
  .replace(/\r\n/g, "\n")
  .replace(/^import .*$/gm, "")
  .replace(/^export function codeView\b/m, "function codeView");

const loadCodeView = new Function(
  "$t", "$tMsg", "qrMatrix", "qrSvg", "document", "location", "navigator", "DOMParser",
  "fetch", "setTimeout", "clearTimeout", "setInterval", "clearInterval", "AbortController",
  `${src}\nreturn codeView;`,
);

function makeElement(tag) {
  const classes = new Set();
  const attrs = new Map();
  const children = [];
  const el = {
    tagName: tag.toUpperCase(),
    children,
    attrs,
    textContent: "",
    value: "",
    onclick: null,
    classList: {
      add: (...cs) => cs.forEach((c) => classes.add(c)),
      remove: (...cs) => cs.forEach((c) => classes.delete(c)),
      toggle: (c, on) => (on ? classes.add(c) : classes.delete(c)),
      contains: (c) => classes.has(c),
    },
    get className() { return [...classes].join(" "); },
    set className(v) {
      classes.clear();
      String(v || "").split(/\s+/).filter(Boolean).forEach((c) => classes.add(c));
    },
    setAttribute: (k, v) => attrs.set(k, String(v)),
    append: (...nodes) => children.push(...nodes),
    remove: () => {},
    focus: () => {},
    select: () => {},
    addEventListener: () => {},
    querySelectorAll: () => [],
  };
  return el;
}

function findButtons(root, out = []) {
  for (const child of root.children || []) {
    if (typeof child === "string") continue;
    if (child.tagName === "BUTTON") out.push(child);
    findButtons(child, out);
  }
  return out;
}

function createHarness(fetchImpl) {
  const listeners = new Map();
  const timeouts = new Map();
  let nextTimerId = 1;
  const copied = [];
  const calls = [];
  const redirects = [];

  const doc = {
    hidden: false,
    activeElement: null,
    documentElement: { dir: "ltr" },
    head: makeElement("head"),
    body: makeElement("body"),
    getElementById: () => null,
    createElement: makeElement,
    importNode: (n) => n,
    execCommand: () => { copied.push("execCommand"); return true; },
    addEventListener(type, fn) {
      if (!listeners.has(type)) listeners.set(type, new Set());
      listeners.get(type).add(fn);
    },
    removeEventListener(type, fn) {
      listeners.get(type)?.delete(fn);
    },
  };

  const loc = {
    host: "example.test",
    origin: "https://example.test",
    replace: (u) => redirects.push(u),
  };

  const nav = {
    clipboard: {
      writeText: async (text) => { copied.push(text); },
    },
  };

  class FakeDOMParser {
    parseFromString() {
      return { documentElement: makeElement("svg") };
    }
  }

  const fakeFetch = (url, opts) => {
    calls.push(url);
    return fetchImpl(url, opts);
  };

  const fakeSetTimeout = (fn, ms) => {
    const id = nextTimerId++;
    timeouts.set(id, { fn, ms });
    return id;
  };
  const fakeClearTimeout = (id) => timeouts.delete(id);
  const fakeSetInterval = () => nextTimerId++;
  const fakeClearInterval = () => {};

  const codeView = loadCodeView(
    (s, ...args) => args.reduce((acc, a, i) => acc.replace(`{${i}}`, String(a)), s),
    (s) => s,
    () => [[true]],
    () => "<svg></svg>",
    doc,
    loc,
    nav,
    FakeDOMParser,
    fakeFetch,
    fakeSetTimeout,
    fakeClearTimeout,
    fakeSetInterval,
    fakeClearInterval,
    AbortController,
  );

  const card = makeElement("div");
  const fireVis = () => {
    for (const fn of [...(listeners.get("visibilitychange") || [])]) fn();
  };
  const visCount = () => listeners.get("visibilitychange")?.size || 0;
  const runNextPollTimer = () => {
    for (const [id, entry] of [...timeouts.entries()]) {
      if (entry.ms <= 10000 && entry.fn.name === "poll") {
        timeouts.delete(id);
        entry.fn();
        return true;
      }
    }
    return false;
  };

  return { codeView, card, copied, calls, redirects, timeouts, fireVis, visCount, runNextPollTimer };
}

const flush = () => new Promise((r) => setTimeout(r, 0));

// 1. Opening and closing codeView removes the visibilitychange listener (no leaks across cycles).
{
  const h = createHarness(async () => ({ ok: true, status: 200, json: async () => ({ code: "ABCD2345", expires_in: 600, interval: 3 }) }));
  h.codeView(h.card, { back: "/", tv: false });
  await flush();
  assert.equal(h.visCount(), 1, "expected 1 visibilitychange listener while open");
  const buttons = findButtons(h.card.children[0]);
  buttons[2].onclick(); // otherBtn ("Sign in another way")
  assert.equal(h.visCount(), 0, "expected visibilitychange listener to be removed on close");

  h.codeView(h.card, { back: "/", tv: false });
  await flush();
  assert.equal(h.visCount(), 1, "expected 1 visibilitychange listener after reopening");
  findButtons(h.card.children[1])[2].onclick();
  assert.equal(h.visCount(), 0, "expected no leaked listeners after second close");
}

// 2. After signedIn, visibilitychange does not schedule another poll or keep the listener attached.
{
  let step = 0;
  const h = createHarness(async (url) => {
    if (url.endsWith("/start")) {
      return { ok: true, status: 200, json: async () => ({ code: "WXYZ6789", expires_in: 600, interval: 3 }) };
    }
    if (url.endsWith("/poll")) {
      step++;
      return { ok: true, status: 200, json: async () => ({ state: "ok", user: "alice" }) };
    }
    return { ok: true, status: 200, json: async () => ({}) };
  });
  h.codeView(h.card, { back: "/", tv: false });
  await flush();
  assert.equal(h.runNextPollTimer(), true, "expected poll timer after start");
  await flush();
  assert.equal(step, 1, "expected first poll to succeed with ok");
  assert.equal(h.visCount(), 0, "expected visibilitychange listener to be removed after signedIn");
  const callsBeforeVis = h.calls.length;
  h.fireVis();
  assert.equal(h.runNextPollTimer(), false, "expected no poll timer scheduled after signedIn");
  assert.equal(h.calls.length, callsBeforeVis, "expected no extra fetch after signedIn visibilitychange");
}

// 3. Copy link is a no-op before a code has loaded and after the view is marked off.
{
  let resolveStart;
  let pollMode = "denied";
  const h = createHarness((url) => {
    if (url.endsWith("/start")) {
      return new Promise((r) => { resolveStart = r; });
    }
    if (url.endsWith("/poll")) {
      return Promise.resolve({ ok: true, status: 200, json: async () => ({ state: pollMode }) });
    }
    return Promise.resolve({ ok: true, status: 200, json: async () => ({}) });
  });
  h.codeView(h.card, { back: "/", tv: false });
  const copyBtn = findButtons(h.card.children[0])[1];
  await copyBtn.onclick();
  assert.deepEqual(h.copied, [], "must not copy empty code before start resolves");

  resolveStart({ ok: true, status: 200, json: async () => ({ code: "QWER2345", expires_in: 600, interval: 3 }) });
  await flush();
  await copyBtn.onclick();
  assert.deepEqual(h.copied, ["https://example.test/activate?c=QWER2345"]);

  assert.equal(h.runNextPollTimer(), true);
  await flush();
  await copyBtn.onclick();
  assert.deepEqual(h.copied, ["https://example.test/activate?c=QWER2345"], "must not copy after code is denied/off");
}

console.log("codesignin lifecycle: ok");
