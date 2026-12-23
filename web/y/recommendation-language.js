// An estimate, not the spoken language. Keep short, ambiguous and mixed titles unknown.
// Use ordinary ranges rather than Unicode property escapes for older TV browsers.
const scripts = [
  ["ko", /[가-힣]/g], ["ja", /[ぁ-ヿ]/g], ["zh", /[一-鿿]/g],
  ["hi", /[ऀ-ॿ]/g], ["bn", /[ঀ-৿]/g], ["ar", /[ء-ي]/g],
  ["cyr", /[а-яёіїєґ]/g], ["latin", /[a-zà-öø-žơưạ-ỹ]/g],
];
// Common words in titles, especially tutorials and questions. A tie is not a match.
const words = {
  en: "the and for with from this that what why how your you are is to in of my best new explained review tutorial build make learn",
  es: "el la los las un una de del en para con que cómo por qué es este esta más hacer mejor guía",
  pt: "os as um uma de do da dos das em para com que como por não você seu sua melhor fazer é",
  fr: "le la les un une des du de dans avec pour sur comment pourquoi est que mon ma et faire",
  de: "der die das den dem und mit wie ist ein eine für von auf im was warum nicht ich mein",
  id: "yang di dan untuk dengan ini cara dari ke membuat belajar apa tidak terbaru terbaik",
  tr: "bir ve bu için nasıl neden en ile mi ne çok yeni hangi yapılır",
  vi: "và một của trong là cách làm với cho những nhất hướng dẫn mới không tại sao",
  pl: "jak na do się jest nie co dla czy to i z po dlaczego mój najlepszy",
  it: "il lo la le gli di del della per con come che un una in fare da non su perché",
  ru: "как что это почему для про из на по в не мой лучше сделать обзор видео новый привет мир",
  uk: "як що це чому для про на по в не огляд зробити новий привіт світ",
};
const cues = new Map();
for (const [lang, list] of Object.entries(words)) {
  for (const word of list.split(" ")) {
    if (!cues.has(word)) cues.set(word, []);
    cues.get(word).push(lang);
  }
}

function estimate(text) {
  const clean = text.toLowerCase().replace(/https?:\/\/\S+|[#@]\S+/g, " ");
  const counts = scripts.map(([lang, re]) => [lang, (clean.match(re) || []).length]);
  // Japanese uses both kana and kanji.
  const kana = counts.find(([lang]) => lang === "ja"), han = counts.find(([lang]) => lang === "zh");
  if (kana[1]) { kana[1] += han[1]; han[1] = 0; }
  const [[script, n], [, other]] = counts.sort((a, b) => b[1] - a[1]);
  if (n < 4 || other * 2 >= n) return "";
  if (script !== "latin" && script !== "cyr") return script;
  if (script === "cyr") {
    if (/[іїєґ]/.test(clean)) return "uk";
    if (/[ыэёъ]/.test(clean)) return "ru";
  }
  const tokens = clean.match(script === "latin" ? /[a-zà-öø-žơưạ-ỹ]+/g : /[а-яёіїєґ]+/g) || [];
  if (tokens.length < 2) return "";
  const scores = {};
  for (const word of new Set(tokens)) {
    const langs = cues.get(word);
    if (langs) for (const lang of langs) scores[lang] = (scores[lang] || 0) + 1 / langs.length;
  }
  const [best, second] = Object.entries(scores).sort((a, b) => b[1] - a[1]);
  return best && best[1] >= 1 && best[1] > (second?.[1] || 0) ? best[0] : "";
}

export function matchesLanguage(v, settings, { pendingDetails = false } = {}) {
  const selected = settings.recLanguages;
  if (!Array.isArray(selected) || !selected.length) return true;
  const audio = String(v.defaultAudioLanguage || "").toLowerCase().split(/[-_]/)[0];
  if (audio && audio !== "und") return selected.includes(audio);
  // A queued Short can still provide original audio that contradicts its title.
  if (pendingDetails) return true;
  const lang = estimate(v.title || "") || estimate((v.description || v.desc || "").slice(0, 300));
  return lang ? selected.includes(lang) : !settings.hideUnknownLanguage;
}

// Search-backed recommendations. Advance by raw pages even when every item is hidden.
// Stop on empty/repeated results or three sparse pages, including on infinite scroll.
export function recommendationPager(fetchPage, settings, target, options) {
  let page = 0, done = false;
  const seen = new Set();
  const nextBatch = async () => {
    const next = page + 1;
    const batch = await fetchPage(next);
    page = next;
    return batch;
  };
  return async () => {
    const items = [];
    if (!settings.recLanguages?.length) return nextBatch();
    for (let i = 0; !done && i < 3 && items.length < target; i++) {
      let batch;
      try { batch = await nextBatch(); }
      catch (e) { if (!items.length) throw e; break; }
      const before = seen.size;
      for (const v of batch) {
        const id = v.videoId || v.id;
        if (!id || seen.has(id)) continue;
        seen.add(id);
        if (matchesLanguage(v, settings, options)) items.push(v);
      }
      done = seen.size === before;
    }
    return items;
  };
}
