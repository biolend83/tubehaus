function safeHref(h) {
  h = String(h != null ? h : "").replace(/[\s\p{Cc}\p{Cf}]/gu, "");
  if (/^\/[\\/]/.test(h)) return "#";
  return /^(https?:|mailto:|\/|#)/i.test(h) ? h : "#";
}
export {
  safeHref
};
