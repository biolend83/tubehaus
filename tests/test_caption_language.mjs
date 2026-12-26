// node tests/test_caption_language.mjs
// The caption picked in the menu is the language later videos start with; a live stream's transcript isn't one.
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { runInNewContext } from "node:vm";

const src = readFileSync(new URL("../web/y/player.js", import.meta.url), "utf8");
const from = src.indexOf('if (a === "cc") {'), body = src.slice(from, src.indexOf('if (a === "voice")', from));
const pick = (track) => {
  const settings = { capLang: "en", captions: false };
  runInNewContext(`(function (a, val) { ${body} })`, { settings }).call({ captionList: () => [track], setCaption() { }, closeMenu() { } }, "cc", track ? "0" : "");
  return settings.capLang;
};
assert.equal(pick({ lang: "ko" }), "ko");
assert.equal(pick({ lang: "pt-BR" }), "pt");
assert.equal(pick({ lang: "fil" }), "fil");                        // not "fi", Finnish
assert.equal(pick({ lang: "auto", liveCc: true }), "en");
assert.equal(pick({ lang: "ja", poll() { } }), "en");
// what is chosen by itself: the creator's own captions before YouTube's automatic ones
const Player = runInNewContext("(" + src.slice(src.indexOf("class Player {")) + ")", { settings: { captions: true, capLang: "en" }, LANG: "en" });
const p = Object.create(Player.prototype);
let got; p.setCaption = (c) => { got = c; }; p.q = () => ({ style: {} });
p.captionList = () => [{ label: "English (auto-generated)", lang: "en" }, { label: "English (United Kingdom) - with jokes", lang: "en-GB" }];
p.setupCaptions();
assert.equal(got.lang, "en-GB");
