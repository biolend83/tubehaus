const ECC = { L: [0, 1], M: [1, 0], Q: [2, 3], H: [3, 2] };
const ECC_PER_BLOCK = [
  [-1, 7, 10, 15, 20, 26, 18, 20, 24, 30, 18, 20, 24, 26, 30, 22, 24, 28, 30, 28, 28, 28, 28, 30, 30, 26, 28, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30],
  [-1, 10, 16, 26, 18, 24, 16, 18, 22, 22, 26, 30, 22, 22, 24, 24, 28, 28, 26, 26, 26, 26, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28],
  [-1, 13, 22, 18, 26, 18, 24, 18, 22, 20, 24, 28, 26, 24, 20, 30, 24, 28, 28, 26, 30, 28, 30, 30, 30, 30, 28, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30],
  [-1, 17, 28, 22, 16, 22, 28, 26, 26, 24, 28, 24, 28, 22, 24, 24, 30, 28, 28, 26, 28, 30, 24, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30]
];
const NUM_BLOCKS = [
  [-1, 1, 1, 1, 1, 1, 2, 2, 2, 2, 4, 4, 4, 4, 4, 6, 6, 6, 6, 7, 8, 8, 9, 9, 10, 12, 12, 12, 13, 14, 15, 16, 17, 18, 19, 19, 20, 21, 22, 24, 25],
  [-1, 1, 1, 1, 2, 2, 4, 4, 4, 5, 5, 5, 8, 9, 9, 10, 10, 11, 13, 14, 16, 17, 17, 18, 20, 21, 23, 25, 26, 28, 29, 31, 33, 35, 37, 38, 40, 43, 45, 47, 49],
  [-1, 1, 1, 2, 2, 4, 4, 6, 6, 8, 8, 8, 10, 12, 16, 12, 17, 16, 18, 21, 20, 23, 23, 25, 27, 29, 34, 34, 35, 38, 40, 43, 45, 48, 51, 53, 56, 59, 62, 65, 68],
  [-1, 1, 1, 2, 4, 4, 4, 5, 6, 8, 8, 11, 11, 16, 16, 18, 16, 19, 21, 25, 25, 25, 34, 30, 32, 35, 37, 40, 42, 45, 48, 51, 54, 57, 60, 63, 66, 70, 74, 77, 81]
];
const bit = (x, i) => (x >>> i & 1) !== 0;
function rawModules(ver) {
  let n = (16 * ver + 128) * ver + 64;
  if (ver >= 2) {
    const align = Math.floor(ver / 7) + 2;
    n -= (25 * align - 10) * align - 55;
    if (ver >= 7) n -= 36;
  }
  return n;
}
function dataCodewords(ver, ecc) {
  const e = ECC[ecc][0];
  return Math.floor(rawModules(ver) / 8) - ECC_PER_BLOCK[e][ver] * NUM_BLOCKS[e][ver];
}
function mul(x, y) {
  let z = 0;
  for (let i = 7; i >= 0; i--) {
    z = z << 1 ^ (z >>> 7) * 285;
    z ^= (y >>> i & 1) * x;
  }
  return z;
}
function rsDivisor(degree) {
  const out = new Array(degree).fill(0);
  out[degree - 1] = 1;
  let root = 1;
  for (let i = 0; i < degree; i++) {
    for (let j = 0; j < out.length; j++) {
      out[j] = mul(out[j], root);
      if (j + 1 < out.length) out[j] ^= out[j + 1];
    }
    root = mul(root, 2);
  }
  return out;
}
function rsRemainder(data, divisor) {
  const out = divisor.map(() => 0);
  for (const b of data) {
    const f = b ^ out.shift();
    out.push(0);
    divisor.forEach((c, i) => {
      out[i] ^= mul(c, f);
    });
  }
  return out;
}
function addEccAndInterleave(data, ver, ecc) {
  const e = ECC[ecc][0];
  if (data.length !== dataCodewords(ver, ecc)) throw new RangeError("Wrong number of data codewords");
  const blocks = NUM_BLOCKS[e][ver], eccLen = ECC_PER_BLOCK[e][ver];
  const raw = Math.floor(rawModules(ver) / 8);
  const short = blocks - raw % blocks, shortLen = Math.floor(raw / blocks);
  const div = rsDivisor(eccLen);
  const all = [];
  for (let i = 0, k = 0; i < blocks; i++) {
    const dat = data.slice(k, k + shortLen - eccLen + (i < short ? 0 : 1));
    k += dat.length;
    const ec = rsRemainder(dat, div);
    if (i < short) dat.push(0);
    all.push(dat.concat(ec));
  }
  const out = [];
  for (let i = 0; i < all[0].length; i++) {
    all.forEach((b, j) => {
      if (i !== shortLen - eccLen || j >= short) out.push(b[i]);
    });
  }
  return out;
}
function formatBits(ecc, mask) {
  const data = ECC[ecc][1] << 3 | mask;
  let rem = data;
  for (let i = 0; i < 10; i++) rem = rem << 1 ^ (rem >>> 9) * 1335;
  return (data << 10 | rem) ^ 21522;
}
function versionBits(ver) {
  let rem = ver;
  for (let i = 0; i < 12; i++) rem = rem << 1 ^ (rem >>> 11) * 7973;
  return ver << 12 | rem;
}
function alignmentPositions(ver) {
  if (ver === 1) return [];
  const n = Math.floor(ver / 7) + 2, size = ver * 4 + 17;
  const step = Math.floor((ver * 8 + n * 3 + 5) / (n * 4 - 4)) * 2;
  const out = [6];
  for (let pos = size - 7; out.length < n; pos -= step) out.splice(1, 0, pos);
  return out;
}
const MASKS = [
  (x, y) => (x + y) % 2 === 0,
  (x, y) => y % 2 === 0,
  (x) => x % 3 === 0,
  (x, y) => (x + y) % 3 === 0,
  (x, y) => (Math.floor(x / 3) + Math.floor(y / 2)) % 2 === 0,
  (x, y) => x * y % 2 + x * y % 3 === 0,
  (x, y) => (x * y % 2 + x * y % 3) % 2 === 0,
  (x, y) => ((x + y) % 2 + x * y % 3) % 2 === 0
];
function penalty(m) {
  const size = m.length;
  let out = 0;
  const push = (run, hist) => {
    if (hist[0] === 0) run += size;
    hist.pop();
    hist.unshift(run);
  };
  const finders = (h) => {
    const n = h[1];
    const core = n > 0 && h[2] === n && h[3] === n * 3 && h[4] === n && h[5] === n;
    return (core && h[0] >= n * 4 && h[6] >= n ? 1 : 0) + (core && h[6] >= n * 4 && h[0] >= n ? 1 : 0);
  };
  const end = (dark, run, hist) => {
    if (dark) {
      push(run, hist);
      run = 0;
    }
    push(run + size, hist);
    return finders(hist);
  };
  for (let pass = 0; pass < 2; pass++) {
    for (let a = 0; a < size; a++) {
      let dark = false, run = 0;
      const hist = [0, 0, 0, 0, 0, 0, 0];
      for (let b = 0; b < size; b++) {
        const c = pass ? m[b][a] : m[a][b];
        if (c === dark) {
          run++;
          if (run === 5) out += 3;
          else if (run > 5) out++;
        } else {
          push(run, hist);
          if (!dark) out += finders(hist) * 40;
          dark = c;
          run = 1;
        }
      }
      out += end(dark, run, hist) * 40;
    }
  }
  for (let y = 0; y < size - 1; y++) {
    for (let x = 0; x < size - 1; x++) {
      const c = m[y][x];
      if (c === m[y][x + 1] && c === m[y + 1][x] && c === m[y + 1][x + 1]) out += 3;
    }
  }
  let darkCount = 0;
  for (const row of m) for (const c of row) if (c) darkCount++;
  const total = size * size;
  out += (Math.ceil(Math.abs(darkCount * 20 - total * 10) / total) - 1) * 10;
  return out;
}
function qrMatrix(text, ecc = "M", mask = -1) {
  if (!(ecc in ECC) || !Number.isInteger(mask) || mask < -1 || mask > 7) throw new RangeError("Bad level or mask");
  const data = Array.from(typeof text === "string" ? new TextEncoder().encode(text) : text);
  let ver = 1, used = 0;
  for (; ; ver++) {
    if (ver > 40) throw new RangeError("Too long for a QR code");
    const count = ver < 10 ? 8 : 16;
    used = 4 + count + data.length * 8;
    if (data.length < 1 << count && used <= dataCodewords(ver, ecc) * 8) break;
  }
  for (const e of ["M", "Q", "H"]) if (used <= dataCodewords(ver, e) * 8) ecc = e;
  const bits = [];
  const put = (v, n) => {
    for (let i2 = n - 1; i2 >= 0; i2--) bits.push(v >>> i2 & 1);
  };
  put(4, 4);
  put(data.length, ver < 10 ? 8 : 16);
  for (const b of data) put(b, 8);
  const cap = dataCodewords(ver, ecc) * 8;
  put(0, Math.min(4, cap - bits.length));
  put(0, (8 - bits.length % 8) % 8);
  for (let pad = 236; bits.length < cap; pad ^= 236 ^ 17) put(pad, 8);
  const words = new Array(bits.length / 8).fill(0);
  bits.forEach((b, i2) => {
    words[i2 >>> 3] |= b << 7 - (i2 & 7);
  });
  const size = ver * 4 + 17;
  const m = [], fn = [];
  for (let i2 = 0; i2 < size; i2++) {
    m.push(new Array(size).fill(false));
    fn.push(new Array(size).fill(false));
  }
  const set = (x, y, dark) => {
    m[y][x] = dark;
    fn[y][x] = true;
  };
  for (let i2 = 0; i2 < size; i2++) {
    set(6, i2, i2 % 2 === 0);
    set(i2, 6, i2 % 2 === 0);
  }
  for (const [cx, cy] of [[3, 3], [size - 4, 3], [3, size - 4]]) {
    for (let dy = -4; dy <= 4; dy++) {
      for (let dx = -4; dx <= 4; dx++) {
        const d = Math.max(Math.abs(dx), Math.abs(dy)), x = cx + dx, y = cy + dy;
        if (x >= 0 && x < size && y >= 0 && y < size) set(x, y, d !== 2 && d !== 4);
      }
    }
  }
  const al = alignmentPositions(ver), last = al.length - 1;
  al.forEach((x, i2) => al.forEach((y, j) => {
    if (i2 === 0 && j === 0 || i2 === 0 && j === last || i2 === last && j === 0) return;
    for (let dy = -2; dy <= 2; dy++) for (let dx = -2; dx <= 2; dx++) set(x + dx, y + dy, Math.max(Math.abs(dx), Math.abs(dy)) !== 1);
  }));
  const drawFormat = (msk) => {
    const f = formatBits(ecc, msk);
    for (let i2 = 0; i2 <= 5; i2++) set(8, i2, bit(f, i2));
    set(8, 7, bit(f, 6));
    set(8, 8, bit(f, 7));
    set(7, 8, bit(f, 8));
    for (let i2 = 9; i2 < 15; i2++) set(14 - i2, 8, bit(f, i2));
    for (let i2 = 0; i2 < 8; i2++) set(size - 1 - i2, 8, bit(f, i2));
    for (let i2 = 8; i2 < 15; i2++) set(8, size - 15 + i2, bit(f, i2));
    set(8, size - 8, true);
  };
  drawFormat(0);
  if (ver >= 7) {
    const v = versionBits(ver);
    for (let i2 = 0; i2 < 18; i2++) {
      const a = size - 11 + i2 % 3, b = Math.floor(i2 / 3);
      set(a, b, bit(v, i2));
      set(b, a, bit(v, i2));
    }
  }
  const all = addEccAndInterleave(words, ver, ecc);
  let i = 0;
  for (let right = size - 1; right >= 1; right -= 2) {
    if (right === 6) right = 5;
    for (let vert = 0; vert < size; vert++) {
      for (let j = 0; j < 2; j++) {
        const x = right - j, y = (right + 1 & 2) === 0 ? size - 1 - vert : vert;
        if (!fn[y][x] && i < all.length * 8) {
          m[y][x] = bit(all[i >>> 3], 7 - (i & 7));
          i++;
        }
      }
    }
  }
  const flip = (msk) => {
    const f = MASKS[msk];
    for (let y = 0; y < size; y++) for (let x = 0; x < size; x++) if (!fn[y][x] && f(x, y)) m[y][x] = !m[y][x];
  };
  if (mask === -1) {
    let best = Infinity;
    for (let k = 0; k < 8; k++) {
      flip(k);
      drawFormat(k);
      const p = penalty(m);
      if (p < best) {
        best = p;
        mask = k;
      }
      flip(k);
    }
  }
  flip(mask);
  drawFormat(mask);
  return m;
}
function qrSvg(m, { quiet = 4 } = {}) {
  const n = m.length, w = n + 2 * quiet;
  let d = "";
  for (let y = 0; y < n; y++) {
    for (let x = 0; x < n; ) {
      if (!m[y][x]) {
        x++;
        continue;
      }
      let run = 1;
      while (x + run < n && m[y][x + run]) run++;
      d += `M${x + quiet} ${y + quiet}h${run}v1h-${run}z`;
      x += run;
    }
  }
  return `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${w} ${w}" shape-rendering="crispEdges"><rect width="${w}" height="${w}" fill="#fff"/><path d="${d}" fill="#000"/></svg>`;
}
export {
  addEccAndInterleave,
  alignmentPositions,
  dataCodewords,
  formatBits,
  qrMatrix,
  qrSvg,
  rsDivisor,
  rsRemainder,
  versionBits
};
