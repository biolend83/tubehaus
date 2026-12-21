// Pure buffer-sizing and rapid-seek coalescing helpers for player.js.

// Size Shaka's bufferingGoal and bufferBehind to fit within the ~120 MB MSE budget
// while keeping enough back-buffer (~15-30s when bitrate allows) so rapid back-seeks stay in RAM.
export function fitBufferRange(bandwidth, { bufferSetting = 0, dataSaver = false, tvDevice = false } = {}) {
  const secs = (120e6 * 8) / (bandwidth || 5e6);
  const maxBehind = tvDevice ? 10 : 30;
  const minBehind = Math.min(maxBehind, 15);
  const behind = Math.max(3, Math.min(maxBehind, Math.max(minBehind, Math.floor(secs * 0.25)), Math.floor(secs * 0.4)));
  const wantedGoal = +bufferSetting || (tvDevice ? 20 : dataSaver ? 30 : 120);
  const goal = Math.max(8, Math.min(wantedGoal, Math.floor(secs) - behind));
  return { goal, behind };
}

// Coalesce rapid relative seeks (e.g. multiple ArrowLeft / j / double-tap presses)
// into one final jump while cancelling cleanly on absolute seeks or video unload.
export function createSeekCoalescer(commit, { delayMs = 140, setTimer = setTimeout, clearTimer = clearTimeout } = {}) {
  let timer = null;
  let target = 0;

  function clamp(x, lo, hi) {
    return Math.max(lo, Math.min(hi, x));
  }

  function schedule(currentTime, delta, lo, hi) {
    const base = timer !== null ? target : currentTime;
    target = clamp(base + delta, lo, hi);
    if (timer !== null) clearTimer(timer);
    timer = setTimer(() => {
      timer = null;
      commit(target);
    }, delayMs);
    return target;
  }

  function cancel() {
    if (timer !== null) {
      clearTimer(timer);
      timer = null;
    }
  }

  return { schedule, cancel, pending: () => timer !== null };
}
