// node tests/test_linkify.mjs
// Verify linkify() and safeHtml() link rewriting without swallowing HTML entities or trailing punctuation.
import assert from "node:assert/strict";

globalThis.localStorage = { getItem: () => null, setItem() {}, removeItem() {} };
Object.defineProperty(globalThis, "navigator", {
  value: { userAgent: "", languages: ["en"], maxTouchPoints: 0 },
  configurable: true,
});
globalThis.document = {
  documentElement: { lang: "en", dir: "ltr", classList: { toggle() {} } },
  cookie: "",
};
globalThis.addEventListener = () => {};
globalThis.fetch = async () => ({ ok: false, json: async () => ({}) });
globalThis.DOMParser = class {
  parseFromString(html) {
    const m = html.match(/href="([^"]*)"/);
    const attrs = new Map([["href", m ? m[1] : ""]]);
    const a = {
      nodeType: 1,
      tagName: "A",
      childNodes: [],
      attributes: [{ name: "href" }],
      getAttribute: (k) => attrs.get(k),
      setAttribute: (k, v) => attrs.set(k, v),
      removeAttribute: (k) => attrs.delete(k),
    };
    const root = {
      nodeType: 1,
      tagName: "DIV",
      childNodes: [a],
      get innerHTML() {
        return `<a href="${attrs.get("href")}"></a>`;
      },
    };
    return { body: { firstChild: root } };
  }
};

const { linkify, safeHtml } = await import("../web/y/util.js");

const aTag = (url) => `<a href="${url}" target="_blank" rel="noopener noreferrer">${url}</a>`;

// Escaped quotes, angle brackets, and trailing punctuation stay outside the anchor.
assert.equal(
  linkify('See "https://example.com"'),
  `See &quot;${aTag("https://example.com")}&quot;`,
);
assert.equal(
  linkify("'https://example.com'"),
  `&#39;${aTag("https://example.com")}&#39;`,
);
assert.equal(
  linkify("<https://example.com>"),
  `&lt;${aTag("https://example.com")}&gt;`,
);
assert.equal(
  linkify("(https://example.com/a?x=1&y=2)."),
  `(${aTag("https://example.com/a?x=1&amp;y=2")}).`,
);
assert.equal(
  linkify("https://en.wikipedia.org/wiki/Foo_(bar))."),
  `${aTag("https://en.wikipedia.org/wiki/Foo_(bar)")}).`,
);
assert.equal(
  linkify("Visit https://example.com/docs, or https://example.org/faq!"),
  `Visit ${aTag("https://example.com/docs")}, or ${aTag("https://example.org/faq")}!`,
);
assert.equal(
  linkify("https://example.com/?x=1&"),
  aTag("https://example.com/?x=1&amp;"),
);
assert.equal(
  linkify("https://example.com/?x=1&;"),
  `${aTag("https://example.com/?x=1&amp;")};`,
);
assert.equal(
  linkify("https://example.com/Foo_(bar!)"),
  aTag("https://example.com/Foo_(bar!)"),
);
assert.equal(
  linkify("(https://example.com/Foo_(bar!))."),
  `(${aTag("https://example.com/Foo_(bar!)")}).`,
);
assert.equal(
  linkify("(https://example.com/a!)"),
  `(${aTag("https://example.com/a")}!)`,
);

// safeHtml() rewrites youtu.be and youtube.com links without stray "&" and case-insensitively.
const rewrite = (href) => safeHtml(`<a href="${href}">x</a>`).match(/href="([^"]*)"/)[1];
assert.equal(rewrite("https://youtu.be/dQw4w9WgXcQ"), "/watch?v=dQw4w9WgXcQ");
assert.equal(rewrite("https://youtu.be/dQw4w9WgXcQ?"), "/watch?v=dQw4w9WgXcQ");
assert.equal(rewrite("https://youtu.be/dQw4w9WgXcQ#t=30"), "/watch?v=dQw4w9WgXcQ#t=30");
assert.equal(rewrite("https://youtu.be/dQw4w9WgXcQ?t=30"), "/watch?v=dQw4w9WgXcQ&t=30");
assert.equal(rewrite("https://youtu.be/dQw4w9WgXcQ?si=abc&t=42"), "/watch?v=dQw4w9WgXcQ&si=abc&t=42");
assert.equal(rewrite("https://YOUTU.BE/dQw4w9WgXcQ?t=5#frag"), "/watch?v=dQw4w9WgXcQ&t=5#frag");
assert.equal(rewrite("https://WWW.YouTube.com/watch?v=dQw4w9WgXcQ"), "/watch?v=dQw4w9WgXcQ");
assert.equal(rewrite("https://youtu.be/dQw4w9WgXcQ/extra"), "https://youtu.be/dQw4w9WgXcQ/extra");

console.log("linkify & safeHtml: ok");
