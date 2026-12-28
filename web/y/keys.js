// The player's shortcuts can be given other keys (the list of shortcuts, "?"). settings.keys: the key as YouTube has it
// -> the one chosen instead. What is pressed is told on as YouTube's key, so the player knows nothing of this.

/** The ones that can be changed. A capital with Shift is written "Shift+N". */
export const CHANGE = ["k", "j", "l", "m", "f", "t", "i", "c", "Shift+N", "Shift+P", ",", ".", "<", ">", "/", "?"];
// what moves about a page or the video stays
const FIXED = /^([0-9 ]|Escape|Enter|Tab|Home|End|PageUp|PageDown|Arrow\w+)$/;
const ALONE = /^(Shift|Control|Alt|AltGraph|Meta|CapsLock|Fn|Dead|Process|Unidentified)$/;

/** What was pressed, as it is written here; "" for a key that says nothing by itself, or one with Ctrl, Alt or ⌘. */
export function pressed(e) {
  if ((e.ctrlKey || e.metaKey || e.altKey) && !e.getModifierState?.("AltGraph")) return "";
  const k = e.key || "";
  if (/^[a-z]$/i.test(k)) return e.shiftKey ? "Shift+" + k.toUpperCase() : k.toLowerCase();
  return ALONE.test(k) ? "" : k;
}

/** The press as the player should hear it. */
export function keyOf(e, map) {
  if (!map || !Object.keys(map).length) return e;
  const p = pressed(e);
  const id = p && CHANGE.find((x) => map[x] === p);
  if (!id && !(p && p in map)) return e;     // nothing changed about this one
  // (a key that was given up does nothing)
  const key = id || "";
  return { key: key.replace("Shift+", ""), code: "", shiftKey: key.startsWith("Shift+"), ctrlKey: false, metaKey: false, altKey: false, target: e.target, preventDefault: () => e.preventDefault() };
}

/** The changed list, or why not: "fixed", or the shortcut that has this key already. */
export function change(map, id, key) {
  if (FIXED.test(key)) return { no: "fixed" };
  const has = CHANGE.find((x) => x !== id && ((map || {})[x] || x) === key);
  if (has) return { no: has };
  const next = { ...map };
  if (key === id) delete next[id]; else next[id] = key;
  return { map: next };
}
