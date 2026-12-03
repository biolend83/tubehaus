// The link filter for HTML we don't write (descriptions, comments, posts). No imports and no DOM, so Node can test it
// (util.js pulls in i18n.js, which needs a document).

/** What is safe in an href: http(s), mailto, a path from the root or a #anchor. Whitespace and control characters
 *  are removed first (browsers ignore them inside a URL), and the cleaned value is what comes back. Else "#". */
export function safeHref(h) {
  h = String(h ?? "").replace(/[\s\p{Cc}\p{Cf}]/gu, "");
  if (h.startsWith("//")) return "#";      // another site without its scheme: not ours to open in place
  return /^(https?:|mailto:|\/|#)/i.test(h) ? h : "#";
}
