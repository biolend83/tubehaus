// Watch together: a room on this server that keeps everyone on the same video and moment. Open one from
// the watch page (or join with its six-letter code / link); whoever plays, pauses, seeks or opens another
// video moves everyone, and there is a short chat beside it. The server keeps rooms in memory only.
// Listen together is the same room opened from the music player: its songs are shared too, so everyone goes on to
// the same next one. A room is for videos or for music, as it was opened.
import { $, esc, icon, api, local, toast, el, GUEST } from "./util.js";
import { player, navigate, popup, mi } from "./core.js";
import { watchState as W } from "./watch.js";
import { $t } from "./i18n.js";

const P = { code: "", me: "", seq: 0, state: null, roomState: null, members: [], chat: [], box: null, polling: false, applying: 0, skew: 0, bound: false, reactAt: 0,
  kind: "video", lead: false, queue: null, hostQueue: null, sig: "", roomSig: "", out: null, touched: false, hearing: false, starting: "" };
const music = () => P.kind === "music";
let T = null;       // the music player's side (music.js), loaded with the first listening room
const theMusic = async () => (T ||= (await import("./music.js")).together);
const REACTS = ["❤️", "😂", "😮", "👏", "🔥"];
const saved = () => { try { return JSON.parse(sessionStorage.getItem("party") || "null"); } catch { return null; } };
const keep = () => { try { sessionStorage.setItem("party", JSON.stringify(P.code ? { code: P.code, me: P.me, kind: P.kind } : null)); } catch { } };

async function myName() {
  let n = local.get("party.name", "");
  if (n) return n;
  try { const d = await api("/api/p/auth/me", { quiet: true }); if (d && d.user) n = d.user; } catch { }
  if (!n) n = (prompt($t("같이 볼 때 보일 이름")) || "").trim().slice(0, 30);
  if (n) local.set("party.name", n);
  return n || $t("손님");
}

const now = () => Date.now() / 1000 + P.skew;
const shareUrl = () => music() ? `${location.origin}/feed/music?party=${P.code}` : `${location.origin}/watch?v=${encodeURIComponent(P.state?.v || W.id || "")}&party=${P.code}`;

/** the button on the watch page and in the music player: open a room, join one, or (in one) show it */
export function partyMenu(anchor, kind = "video") {
  if (P.code) { if (music() && P.box && !P.box.classList.contains("folded")) P.box.classList.add("folded"); else panel(true); return; }
  popup(anchor, mi("new", "add", kind === "music" ? $t("같이 듣기 방 만들기") : $t("같이 보기 방 만들기")) + mi("join", "link", $t("코드로 들어가기")), async (a) => {
    if (a === "new") create(kind);
    else if (a === "join") {
      const code = (prompt($t("방 코드 6자리")) || "").trim().toUpperCase();
      if (code) join(code);
    }
  });
}

async function create(kind) {
  const v = player.video;
  try {
    let at = null, sig = "";
    if (kind === "music") {
      await theMusic();
      const name = await myName();      // asked first: the song goes on meanwhile
      at = { kind, v: T.id(), t: T.pos() || 0, playing: !T.el.paused, name, ...T.songs() };
      sig = T.sig();
    }
    const d = await api("/api/p/yt/party/create", { method: "POST", body: at || { v: W.id, t: v.currentTime || 0, playing: !v.paused, name: await myName() } });
    P.sig = sig;
    await took(d);
    if (kind === "music") P.hostQueue = T.songs().queue;
    toast($t("방을 만들었어요. 링크를 보내 친구를 초대하세요"), $t("링크 복사"), copyLink, kind === "music" ? 4000 : 8000);
  } catch (e) { toast(e.message); }
}

export async function join(code) {
  try {
    const old = saved();
    const d = await api("/api/p/yt/party/join", { method: "POST", body: { code, name: await myName(), me: old && old.code === code ? old.me : "" } });
    P.queue = d.queue || null;
    await took(d);
    if (music()) hear(P.state, true); else follow();
  } catch (e) { toast(e.message); P.code = ""; keep(); }
}

/** just came in (or opened the room's video): follow the room, not the player's own autoplay or resume point,
 *  and say nothing to the others until it has caught up */
function follow() {
  P.quiet = Date.now() + 5000;
  apply(P.state, true);
  for (const ms of [1200, 2800, 4500]) setTimeout(() => { if (P.code) apply(P.state, true); }, ms);
}

async function took(d) {
  if (d.kind === "music") await theMusic();
  const kind = d.kind || "video";
  if (kind !== P.kind) { P.box?.remove(); P.box = null; }
  P.kind = kind; P.lead = !!d.lead; P.out = null; P.touched = false; P.hostQueue = null;
  P.code = d.code; P.me = d.me; P.seq = d.seq;
  P.state = d.state; P.roomState = d.state;
  P.roomSig = P.sig;
  P.members = d.members; P.chat = d.chat;
  if (d.now) P.skew = d.now - Date.now() / 1000;
  P.reactAt = d.now || Date.now() / 1000;
  keep();
  if (music()) { bindMusic(); T.join(HOOKS); } else { T?.join(null); bind(); }
  panel(true);
  poll();
}

async function leave() {
  const code = P.code, me = P.me;
  P.code = ""; P.me = ""; keep();
  P.box?.remove(); P.box = null;
  T?.join(null);
  toast(music() ? $t("같이 듣기에서 나왔어요") : $t("같이 보기에서 나왔어요"));
  try { await api("/api/p/yt/party/update", { method: "POST", body: { code, me, leave: true }, quiet: true }); } catch { }
}

function copyLink() {
  navigator.clipboard?.writeText(shareUrl()).then(() => toast($t("링크를 복사했어요")), () => prompt($t("이 링크를 보내세요"), shareUrl()));
}

// ------------------------------------------------------------------ keeping in step
async function poll() {
  if (P.polling) return;
  P.polling = true;
  while (P.code) {
    try {
      const d = await api(`/api/p/yt/party/wait?code=${P.code}&me=${P.me}&since=${P.seq}`, { quiet: true });
      if (!P.code) break;
      if (d.now) P.skew = d.now - Date.now() / 1000;
      const moved = d.state && (!P.state || d.state.at !== P.state.at);
      P.seq = d.seq; P.members = d.members; P.chat = d.chat; P.lead = !!d.lead;
      if (d.queue && d.queue.from !== P.me) P.queue = d.queue;
      for (const x of d.reacts || []) if (x.at > P.reactAt) { P.reactAt = x.at; if (x.from !== P.me) float(x.e); }
      if (moved) {
        P.state = d.state;
        P.roomState = d.state;
        if (d.state.from !== P.me) (music() ? hear : apply)(d.state);
      }
      if (music()) { catchUp(); if (P.lead) T.more(); }
      paint();
    } catch (e) {
      if (!P.code) break;
      if (e.status === 404) { P.code = ""; keep(); P.box?.remove(); P.box = null; T?.join(null); toast(music() ? $t("같이 듣기 방이 닫혔어요") : $t("같이 보기 방이 닫혔어요")); break; }
      await new Promise((ok) => setTimeout(ok, 3000));
    }
  }
  P.polling = false;
}

/** someone else moved: the same video, the same moment, playing or paused as they have it */
function apply(st, first = false) {
  if (!st) return;
  if (st.v !== W.id) { if (P.going !== st.v) { P.going = st.v; navigate(`/watch?v=${st.v}&party=${P.code}`); } return; }
  const v = player.video;
  const at = st.t + (st.playing ? Math.max(0, now() - st.at) : 0);
  P.applying = Date.now();
  if (Math.abs((v.currentTime || 0) - at) > 1.5) player.seek(at);
  if (st.playing && v.paused) v.play().catch(() => { });
  else if (!st.playing && !v.paused) v.pause();
  if (!first && st.by) toast($t("{0}님이 {1}", st.by, st.playing ? $t("재생했어요") : $t("멈췄어요")), null, null, 1800);
}

/** what this player did, for the others (not what it did because of them) */
function send() {
  if (GUEST || !P.code || music() || Date.now() - P.applying < 1200 || Date.now() < (P.quiet || 0) || !W.id) return;
  const v = player.video, st = P.state;
  // already where the room is (a late echo of a change that came from the room): nothing to tell
  if (st && st.v === W.id && st.playing === !v.paused && Math.abs((v.currentTime || 0) - (st.t + (st.playing ? Math.max(0, now() - st.at) : 0))) < 1.5) return;
  const { code, me } = P;
  api("/api/p/yt/party/update", { method: "POST", body: { code, me, v: W.id, t: v.currentTime || 0, playing: !v.paused }, quiet: true })
    .catch(err => {
      if (P.code !== code || P.me !== me) return;
      if (err.status === 403 && P.state) {
        apply(P.state, true);
        toast($t("방에 참여하려면 로그인이 필요해요"));
      }
    });
}


function bind() {
  if (P.bound) return;
  P.bound = true;
  const v = player.video;
  let timer = 0;
  const soon = () => { clearTimeout(timer); timer = setTimeout(send, 250); };
  // a guest can't move the room (the server says no): theirs is said to nobody, and Play goes to where the room is
  v.addEventListener("play", () => {
    if (!GUEST) soon();
    else if (P.code && !music() && P.state?.playing && P.state.v === W.id && Date.now() - P.applying > 1200) apply(P.state, true);
  });
  v.addEventListener("pause", soon);
  v.addEventListener("seeked", soon);
}

// ------------------------------------------------------------------ listening together
/** where the room's song is now (s) */
const roomAt = () => P.state.t + (P.state.playing ? Math.max(0, now() - P.state.at) : 0);
/** the room is playing the song that is on here, and hasn't come to its end */
const inStep = () => P.state.playing && P.state.v === T.id() && roomAt() < (T.dur() || 1e9) - 1;

/** the room's songs, when they changed */
function songsHere(st) {
  if (P.queue) {
    T.setSongs(P.queue, st.v, st.i);
    P.hostQueue = T.songs().queue;
    P.queue = null;
  }
  P.sig = T.sig();
  P.roomSig = P.sig;
}
/** restore confirmed playback only; queue changes stay pending for the next update */
function playbackHere(st) {
  if (!st || !P.code) return;
  if (P.out || T.busy()) { P.out ||= { id: T.id() }; return; }
  P.hearing = true; P.touched = false; P.starting = "";
  const at = roomAt();
  if (T.id() !== st.v || !T.ready()) T.play(st.v, st.i, at, st.playing);
  else {
    if (Math.abs((T.pos() || 0) - at) > 1.5) T.el.currentTime = at;
    if (st.playing && T.el.paused) T.begin();
    else if (!st.playing && !T.el.paused) T.el.pause();
  }
  P.hearing = false;
}
/** someone else moved: the room's songs, the same one from the same moment, playing or paused */
function hear(st, first = false) {
  if (!st || !P.code) return;
  // a video is on here, or this one stopped for itself (the sleep timer): the room again when the music plays here again
  if (P.out || T.busy()) { P.out ||= { id: T.id() }; return; }
  const was = T.id(), next = T.next(), had = T.sig(), paused = T.el.paused;
  P.hearing = true; P.touched = false; P.starting = "";
  songsHere(st);
  const at = roomAt();
  if (was !== st.v || !T.ready()) T.play(st.v, st.i, at, st.playing);
  else {
    if (Math.abs((T.pos() || 0) - at) > 1.5) T.el.currentTime = at;
    if (st.playing && T.el.paused) T.begin();
    else if (!st.playing && !T.el.paused) T.el.pause();
  }
  P.sig = T.sig();
  P.hearing = false;
  if (first || !st.by) return;
  // said when someone chose a song or pressed a button; not when the list just went on, or songs were added to it
  if (was !== st.v) { if (next !== st.v) toast(`${st.by}: ${T.title()}`, null, null, 2500); }
  else if (had === P.sig && paused === st.playing) toast($t("{0}님이 {1}", st.by, st.playing ? $t("재생했어요") : $t("멈췄어요")), null, null, 1800);
}

let tellT = 0;
const tell = () => { clearTimeout(tellT); tellT = setTimeout(tellNow, 250); };
/** what this player did, for the others: the song, the moment, and the songs when they changed */
function tellNow() {
  if (!P.code || !music() || P.out || !T.id()) return;
  if (T.ready()) say(T.pos() || 0, !T.el.paused); else P.starting = T.id();      // still loading: once it sounds
}
function say(t, playing) {
  clearTimeout(tellT);
  P.touched = false;
  if (GUEST) { P.starting = ""; return; }      // follows the room, whatever plays on here by itself
  const { code, me } = P;
  const { i, queue } = T.songs(), sig = T.sig();
  const pendingQueue = P.queue;
  const body = { code, me, v: T.id(), t, playing, i };
  if (sig !== P.sig) body.queue = queue;

  const nextState = { v: body.v, t: body.t, playing, i, at: now(), from: me };
  P.sig = sig;
  P.state = nextState;

  api("/api/p/yt/party/update", { method: "POST", body, quiet: true })
    .then(() => {
      if (P.code !== code || P.me !== me) return;
      if (!P.roomState || nextState.at >= P.roomState.at) P.roomState = nextState;
      if (body.queue && P.sig === sig) {
        P.hostQueue = body.queue;
        P.roomSig = sig;
        if (P.queue === pendingQueue) P.queue = null;
      }
    })
    .catch(err => {
      if (P.code !== code || P.me !== me) return;
      if (P.state === nextState) {
        P.state = P.roomState;
        if (err.status !== 403 && P.state) playbackHere(P.state);
      }
      if (err.status === 403) {
        if (P.sig === sig) P.sig = P.roomSig;
        if (P.state) {
          P.out = null;
          P.touched = false;
          P.starting = "";
          if (!P.queue && P.hostQueue) P.queue = P.hostQueue;
          hear(P.state, true);
          toast($t("방에 참여하려면 로그인이 필요해요"));
        }
      } else if (body.queue && P.sig === sig) {
        P.sig = "";
      }
    });
}



// what the music player says while it is in a room
const HOOKS = {
  lead: () => P.lead,
  changed: () => { if (!P.hearing && T.sig() !== P.sig) tell(); },     // the songs, or how they repeat
  moved: () => { P.touched = true; tell(); },                  // to another moment of the song
  // a song was chosen here: said at once, or another member's list, going on by itself meanwhile, would win; and once
  // more when it sounds, with where it is by then
  chose: (at) => {
    if (P.out && P.out.id === T.id()) return;
    P.out = null;
    P.starting = T.id();
    say(at, true);
  },
  away: () => { P.out = { id: T.id() }; },
  left: () => leave(),
  blocked: () => {
    P.out = { id: T.id() };
    toast($t("재생을 누르면 같이 들어요"), $t("재생"), () => T.begin(), 15000);
  },
};

/** to where the room is by now, when this one fell behind (it had to load); at most every 8 s */
function catchUp() {
  if (P.out || P.touched || P.starting || T.el.paused || T.el.readyState < 3 || !T.ready() || !inStep()) return;
  if (Date.now() - (P.caught || 0) < 8000 || Math.abs((T.pos() || 0) - roomAt()) < 0.5) return;
  P.caught = Date.now();
  T.el.currentTime = roomAt() + 0.2;
}

let boundMusic = false;
function bindMusic() {
  if (boundMusic) return;
  boundMusic = true;
  const on = (ev, f) => T.el.addEventListener(ev, () => { if (P.code && music()) f(); });
  on("play", () => {
    // back after it was out: with the room again, unless another song was chosen here
    if (P.out) {
      const same = P.out.id === T.id();
      P.out = null;
      if (same && P.state.playing) { hear(P.state, true); return; }
      if (same) songsHere(P.state);
    }
    // the room plays this song already (it came from there, or it had to load again): nothing to tell, "playing" catches up
    if (P.starting === T.id() || (inStep() && !P.touched)) return;
    if (T.el.readyState < 3) P.starting = T.id(); else tell();     // told once it sounds, or the others would be ahead by the wait
  });
  on("pause", () => {
    if (P.out || T.el.ended) return;
    if (T.busy() || !T.mine()) { P.out = { id: T.id() }; return; }     // a video was started here
    if (!T.ready()) return;                                            // the next song is on its way
    if (P.state.v === T.id() && !P.state.playing) return;
    tell();
  });
  on("playing", () => {
    const starting = P.starting === T.id();
    P.starting = "";
    // (not when someone else in the room got there first)
    if (starting && (!inStep() || P.state.from === P.me || T.sig() !== P.sig)) { tellNow(); return; }
    catchUp();
  });
}

/** the watch page opened a video: in a room, it is the room's video now (or it came from the room) */
export function onWatch(id, code) {
  P.going = "";
  if (!(code && code !== P.code) && (P.code ? music() : saved()?.kind === "music")) return;     // a listening room stays with the music
  if (code && code !== P.code) { join(code.toUpperCase()); return; }
  if (!P.code) { const s = saved(); if (s && s.code) { join(s.code); return; } return; }
  panel(false);
  if (P.state && P.state.v === id) { follow(); return; }
  // this one was opened here: everyone comes along (once it has started)
  setTimeout(send, 1500);
}

// ------------------------------------------------------------------ the panel
function panel(open) {
  if (!P.code) return;
  if (!P.box) {
    const name = music() ? $t("같이 듣기") : $t("같이 보기");
    P.box = el(`<div id="party" class="${music() ? "music" : ""}" role="region" aria-label="${name}">
      <div class="py-head"><button class="py-fold" aria-label="${$t("접기")}">${icon("person")}<b></b><span class="py-n"></span></button>
        <button class="ib py-link" title="${$t("링크 복사")}">${icon("link")}</button>
        <button class="ib py-x" title="${$t("나가기")}">${icon("close")}</button></div>
      <div class="py-body">
        <div class="py-who"></div>
        <div class="py-chat" aria-live="polite"></div>
        <div class="py-react" role="group" aria-label="${$t("반응 보내기")}">${REACTS.map((e) => `<button class="ib" data-e="${e}">${e}</button>`).join("")}</div>
        <form class="py-say"><input maxlength="300" placeholder="${$t("메시지 보내기")}" aria-label="${$t("메시지 보내기")}"><button class="ib">${icon("right")}</button></form>
      </div></div>`);
    document.body.append(P.box);
    $(".py-fold", P.box).onclick = () => P.box.classList.toggle("folded");
    $(".py-link", P.box).onclick = copyLink;
    $(".py-x", P.box).onclick = leave;
    $(".py-react", P.box).onclick = (e) => {
      const b = e.target.closest("[data-e]");
      if (!b) return;
      float(b.dataset.e);
      api("/api/p/yt/party/update", { method: "POST", body: { code: P.code, me: P.me, react: b.dataset.e }, quiet: true }).catch(() => { });
    };
    $(".py-say", P.box).onsubmit = (e) => {
      e.preventDefault();
      const i = $("input", P.box), text = i.value.trim();
      if (!text) return;
      i.value = "";
      api("/api/p/yt/party/update", { method: "POST", body: { code: P.code, me: P.me, say: text }, quiet: true }).catch((er) => toast(er.message));
    };
  }
  if (open) P.box.classList.remove("folded");
  paint();
}

let shown = 0;
function paint() {
  const b = P.box;
  if (!b) return;
  $(".py-head b", b).textContent = (music() ? $t("같이 듣기") : $t("같이 보기")) + " · " + P.code;
  $(".py-n", b).textContent = music() ? $t("{0}명 듣는 중", P.members.length) : $t("{0}명 보는 중", P.members.length);
  $(".py-who", b).innerHTML = P.members.map((n) => `<span class="chip">${esc(n)}</span>`).join("");
  const chat = $(".py-chat", b);
  chat.innerHTML = P.chat.length ? P.chat.map((m) => `<p><b><bdi>${esc(m.name)}</bdi></b> <bdi>${esc(m.text)}</bdi></p>`).join("")
    : `<p class="py-empty">${$t("링크를 보내 친구를 부르세요. 누가 재생·멈춤·이동해도 모두 같이 움직여요.")}</p>`;
  chat.scrollTop = chat.scrollHeight;
  if (P.chat.length > shown && shown && b.classList.contains("folded")) toast(`${P.chat.at(-1).name}: ${P.chat.at(-1).text}`, null, null, 2500);
  shown = P.chat.length;
}

/** a reaction rises over the video (anyone's, this one's at once) */
function float(e) {
  const host = (music() ? $("#mfull.in .mf-cover") : $(".w-playerbox")) || document.body;
  host.classList.add("py-fx-host");
  const fx = el(`<span class="py-fx" aria-hidden="true">${esc(e)}</span>`);
  fx.style.left = 55 + Math.random() * 35 + "%";
  host.append(fx);
  setTimeout(() => fx.remove(), 2500);
}
