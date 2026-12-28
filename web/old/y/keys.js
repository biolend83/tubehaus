const CHANGE = ["k", "j", "l", "m", "f", "t", "i", "c", "Shift+N", "Shift+P", ",", ".", "<", ">", "/", "?"];
const FIXED = /^([0-9 ]|Escape|Enter|Tab|Home|End|PageUp|PageDown|Arrow\w+)$/;
const ALONE = /^(Shift|Control|Alt|AltGraph|Meta|CapsLock|Fn|Dead|Process|Unidentified)$/;
function pressed(e) {
  var _a;
  if ((e.ctrlKey || e.metaKey || e.altKey) && !((_a = e.getModifierState) == null ? void 0 : _a.call(e, "AltGraph"))) return "";
  const k = e.key || "";
  if (/^[a-z]$/i.test(k)) return e.shiftKey ? "Shift+" + k.toUpperCase() : k.toLowerCase();
  return ALONE.test(k) ? "" : k;
}
function keyOf(e, map) {
  if (!map || !Object.keys(map).length) return e;
  const p = pressed(e);
  const id = p && CHANGE.find((x) => map[x] === p);
  if (!id && !(p && p in map)) return e;
  const key = id || "";
  return { key: key.replace("Shift+", ""), code: "", shiftKey: key.startsWith("Shift+"), ctrlKey: false, metaKey: false, altKey: false, target: e.target, preventDefault: () => e.preventDefault() };
}
function change(map, id, key) {
  if (FIXED.test(key)) return { no: "fixed" };
  const has = CHANGE.find((x) => x !== id && ((map || {})[x] || x) === key);
  if (has) return { no: has };
  const next = { ...map };
  if (key === id) delete next[id];
  else next[id] = key;
  return { map: next };
}
export {
  CHANGE,
  change,
  keyOf,
  pressed
};
