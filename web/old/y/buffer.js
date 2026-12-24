function fitBufferRange(bandwidth, { bufferSetting = 0, dataSaver = false, tvDevice = false } = {}) {
  const secs = 12e7 * 8 / (bandwidth || 5e6);
  const budget = Math.floor(secs);
  const maxBehind = tvDevice ? 10 : 30;
  const oldBehind = Math.max(3, Math.min(maxBehind, Math.floor(secs * 0.2)));
  const wantedGoal = +bufferSetting || (tvDevice ? 20 : dataSaver ? 30 : 120);
  const oldGoal = Math.max(8, Math.min(wantedGoal, Math.floor(secs * 0.8)));
  let goal;
  let behind;
  if (+bufferSetting > 0) {
    goal = Math.max(8, Math.min(wantedGoal, Math.max(8, budget - oldBehind)));
    const targetBehind = Math.min(maxBehind, Math.max(oldBehind, Math.min(15, budget - goal)));
    behind = Math.max(3, Math.min(targetBehind, budget - 8));
  } else {
    const minBehind = Math.min(maxBehind, 15);
    const desiredBehind = Math.max(oldBehind, Math.min(maxBehind, Math.max(minBehind, Math.floor(secs * 0.25))));
    behind = Math.max(3, Math.min(desiredBehind, budget - 8));
    goal = Math.max(8, Math.min(wantedGoal, budget - behind));
    if (goal < oldGoal && tvDevice) {
      goal = Math.max(8, Math.min(oldGoal, budget - 3));
      behind = Math.max(3, Math.min(maxBehind, budget - goal));
    }
  }
  return { goal, behind };
}
export {
  fitBufferRange
};
