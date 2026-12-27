// TubeHaus in its own window (desktop-web/window.cs): the window's buttons, back and forward, and what a new library
// starts with. Loaded first in the page's head, before the theme is read; web/ itself knows nothing of it.
(() => {
  // the window in Rust (app/) hears through ipc, and speaks by calling deskSays; the first one, in C#, through chrome.webview
  const ipc = window.ipc, root = document.documentElement, host = !ipc && window.chrome && chrome.webview;
  root.classList.add("desk");
  try { if (!localStorage.getItem("yt.settings")) localStorage.setItem("yt.settings", JSON.stringify({ theme: "dark" })); } catch { }
  const say = (w) => (ipc || host)?.postMessage(w);
  const ko = (navigator.language || "").startsWith("ko");
  const icon = { min: "M0 5.5h10", max: "M.5.5h9v9h-9z", back: "M2.5 2.5v-2h7v7h-2M.5 2.5h7v7h-7z", close: "M0 0l10 10M10 0L0 10" };
  const svg = (p) => `<svg viewBox="0 0 10 10" aria-hidden="true"><path d="${p}"/></svg>`;
  const arrow = '<svg class="ic" viewBox="0 -960 960 960" aria-hidden="true"><path d="m313-440 196 196q12 12 11.5 28T508-188q-12 11-28 11.5T452-188L188-452q-6-6-8.5-13t-2.5-15q0-8 2.5-15t8.5-13l264-264q11-11 27.5-11t28.5 11q12 12 12 28.5T508-715L313-520h447q17 0 28.5 11.5T800-480q0 17-11.5 28.5T760-440H313Z"/></svg>';

  addEventListener("DOMContentLoaded", () => {
    const b = document.createElement("div");
    b.id = "deskbtns";
    b.innerHTML = `<button data-w="min" aria-label="${ko ? "최소화" : "Minimize"}">${svg(icon.min)}</button><button data-w="max" aria-label="${ko ? "최대화" : "Maximize"}">${svg(icon.max)}</button><button data-w="close" aria-label="${ko ? "닫기" : "Close"}">${svg(icon.close)}</button>`;
    b.onclick = (e) => { const w = e.target.closest("[data-w]"); if (w) say(w.dataset.w); };
    document.body.append(b);
    let max = false;
    window.deskSays = (w) => { max = w === "max"; b.children[1].innerHTML = svg(max ? icon.back : icon.max); };
    host?.addEventListener("message", (e) => deskSays(e.data));
    if (ipc) {
      // the bar moves the window, twice pressed it fills the screen; its edges are pulled
      const edge = (e) => { if (max || document.fullscreenElement) return ""; const k = 5; return (e.clientY < k ? "n" : e.clientY > innerHeight - k ? "s" : "") + (e.clientX < k ? "w" : e.clientX > innerWidth - k ? "e" : ""); };
      const cur = { n: "ns", s: "ns", e: "ew", w: "ew", ne: "nesw", sw: "nesw", nw: "nwse", se: "nwse" };
      let was = "";
      addEventListener("mousemove", (e) => { const d = e.buttons ? was : edge(e); if (d !== was) { was = d; root.style.cursor = d ? cur[d] + "-resize" : ""; } }, { passive: true });
      addEventListener("mousedown", (e) => {
        if (e.button) return;
        const d = edge(e);
        if (d) { e.preventDefault(); e.stopPropagation(); return say(d); }
        if (e.target.closest("#mast, .mf-top") && !e.target.closest("a, button, input, form, #sugg")) { e.preventDefault(); say(e.detail === 2 ? "max" : "drag"); }
      }, true);
      document.addEventListener("fullscreenchange", () => say(document.fullscreenElement ? "full" : "nofull"));
      say("ready");
    }

    const n = document.createElement("div");
    n.id = "desknav";
    n.innerHTML = `<button class="ib" aria-label="${ko ? "뒤로" : "Back"}">${arrow}</button><button class="ib fwd" aria-label="${ko ? "앞으로" : "Forward"}">${arrow}</button>`;
    document.querySelector("#mast .m-start")?.append(n);
    const [back, fwd] = n.children, nav = window.navigation;
    back.onclick = () => history.back();
    fwd.onclick = () => history.forward();
    const can = () => { if (nav) { back.disabled = !nav.canGoBack; fwd.disabled = !nav.canGoForward; } };
    nav?.addEventListener("currententrychange", can);
    can();

    // incognito and settings, one press away
    const bell = document.querySelector("#bell");
    if (bell) {
      const t = document.createElement("div");
      t.id = "desktools";
      bell.after(t);
      import("/y/util.js").then(({ icon: ic, incognito }) => {
        t.innerHTML = `<button class="ib" aria-label="${ko ? "시크릿 모드" : "Incognito"}">${ic("incognito")}</button><a class="ib" href="/settings" data-nav aria-label="${ko ? "설정" : "Settings"}">${ic("gear")}</a>`;
        const g = t.firstChild, show = () => g.classList.toggle("on", incognito.on);
        g.onclick = () => { incognito.set(!incognito.on); show(); };
        new MutationObserver(show).observe(root, { attributes: true, attributeFilter: ["class"] });
        show();
      });
    }

    // what plays: "1080p60", counted from the pictures themselves
    let last = 0, frames = 0;
    setInterval(() => {
      const v = document.querySelector(".ytp video, .w-playerbox video, #mini video"), at = document.querySelector(".ytp-r");
      if (!v || !at) return;
      let q = at.querySelector(".desk-q");
      if (!q) { q = document.createElement("span"); q.className = "desk-q"; at.prepend(q); }
      const f = v.getVideoPlaybackQuality ? v.getVideoPlaybackQuality().totalVideoFrames : 0, t = performance.now();
      const fps = !v.paused && last ? (f - frames) / ((t - last) / 1000) / (v.playbackRate || 1) : 0;
      last = t; frames = f;
      if (fps > 45) q.dataset.fast = "1"; else if (fps > 15) delete q.dataset.fast;
      const h = Math.min(v.videoWidth, v.videoHeight) ? (v.videoWidth >= v.videoHeight ? Math.max(v.videoHeight, Math.round(v.videoWidth * 9 / 16)) : v.videoWidth) : 0;
      const step = [4320, 2160, 1440, 1080, 720, 480, 360, 240, 144].find((x) => h >= x * 0.95);
      const w = step ? step + "p" + (q.dataset.fast && step >= 720 ? "60" : "") : "";
      if (q.textContent !== w) q.textContent = w;
    }, 1500);
  });
})();
