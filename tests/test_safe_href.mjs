// node tests/test_safe_href.mjs
import { safeHref } from "../web/y/safe-href.js";
let bad = 0;
const eq = (got, want, what) => { if (got !== want) { bad++; console.log("FAIL", JSON.stringify(what), "->", JSON.stringify(got), "want", JSON.stringify(want)); } };
for (const ok of ["https://example.com/a?b=1", "http://x.y", "HTTPS://X.Y", "mailto:a@b.c", "/watch?v=dQw4w9WgXcQ", "/channel/UC123", "#t=10"]) eq(safeHref(ok), ok, ok);
eq(safeHref(" https://x.y "), "https://x.y", "trimmed");
eq(safeHref("ht\ttps://x.y"), "https://x.y", "tab inside");
for (const b of ["javascript:alert(1)", " javascript:alert(1)", "JavaScript:alert(1)", "java\tscript:alert(1)", "java\nscript:alert(1)",
  "\u0000javascript:alert(1)", "\u0005javascript:alert(1)", " javascript:alert(1)", " javascript:alert(1)", "​javascript:alert(1)",
  "vbscript:x", "data:text/html,<script>alert(1)</script>", "ftp://x", "tel:123", "example.com", "//evil.example/x",
  "/\\evil.example/x", "/\\/evil.example", "\\/evil.example", "", null, undefined]) eq(safeHref(b), "#", b);
for (const ok of ["/watch?v=abc", "/channel/UC123", "/results?search_query=a%5Cb"]) eq(safeHref(ok), ok, ok);
console.log(bad ? `${bad} failed` : "all passed");
process.exit(bad ? 1 : 0);
