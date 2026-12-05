// QR codes for invite links (server settings): byte mode only, drawn as an SVG string. No imports and no DOM, so
// Node can test it (tests/test_qr.mjs). Plain ES2020 for the TVs' older browsers (Chromium 85): no .at(),
// Object.hasOwn, structuredClone or top-level await.
//
// Shortened and modified from Project Nayuki's QR Code generator library (the TypeScript version):
// only byte mode, functions instead of classes, a mask that tests can choose, and our own SVG output.
// https://www.nayuki.io/page/qr-code-generator-library
//
// Copyright (c) Project Nayuki. (MIT License)
//
// Permission is hereby granted, free of charge, to any person obtaining a copy of
// this software and associated documentation files (the "Software"), to deal in
// the Software without restriction, including without limitation the rights to
// use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of
// the Software, and to permit persons to whom the Software is furnished to do so,
// subject to the following conditions:
// - The above copyright notice and this permission notice shall be included in
//   all copies or substantial portions of the Software.
// - The Software is provided "as is", without warranty of any kind, express or
//   implied, including but not limited to the warranties of merchantability,
//   fitness for a particular purpose and noninfringement. In no event shall the
//   authors or copyright holders be liable for any claim, damages or other
//   liability, whether in an action of contract, tort or otherwise, arising from,
//   out of or in connection with the Software or the use or other dealings in the
//   Software.

// error correction level -> [row in the tables below, its two format bits]
const ECC = { L: [0, 1], M: [1, 0], Q: [2, 3], H: [3, 2] };

// per version 1-40 (index 0 unused), for L, M, Q, H (ISO/IEC 18004 table 9)
const ECC_PER_BLOCK = [
  [-1, 7, 10, 15, 20, 26, 18, 20, 24, 30, 18, 20, 24, 26, 30, 22, 24, 28, 30, 28, 28, 28, 28, 30, 30, 26, 28, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30],
  [-1, 10, 16, 26, 18, 24, 16, 18, 22, 22, 26, 30, 22, 22, 24, 24, 28, 28, 26, 26, 26, 26, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28],
  [-1, 13, 22, 18, 26, 18, 24, 18, 22, 20, 24, 28, 26, 24, 20, 30, 24, 28, 28, 26, 30, 28, 30, 30, 30, 30, 28, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30],
  [-1, 17, 28, 22, 16, 22, 28, 26, 26, 24, 28, 24, 28, 22, 24, 24, 30, 28, 28, 26, 28, 30, 24, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30],
];
const NUM_BLOCKS = [
  [-1, 1, 1, 1, 1, 1, 2, 2, 2, 2, 4, 4, 4, 4, 4, 6, 6, 6, 6, 7, 8, 8, 9, 9, 10, 12, 12, 12, 13, 14, 15, 16, 17, 18, 19, 19, 20, 21, 22, 24, 25],
  [-1, 1, 1, 1, 2, 2, 4, 4, 4, 5, 5, 5, 8, 9, 9, 10, 10, 11, 13, 14, 16, 17, 17, 18, 20, 21, 23, 25, 26, 28, 29, 31, 33, 35, 37, 38, 40, 43, 45, 47, 49],
  [-1, 1, 1, 2, 2, 4, 4, 6, 6, 8, 8, 8, 10, 12, 16, 12, 17, 16, 18, 21, 20, 23, 23, 25, 27, 29, 34, 34, 35, 38, 40, 43, 45, 48, 51, 53, 56, 59, 62, 65, 68],
  [-1, 1, 1, 2, 4, 4, 4, 5, 6, 8, 8, 11, 11, 16, 16, 18, 16, 19, 21, 25, 25, 25, 34, 30, 32, 35, 37, 40, 42, 45, 48, 51, 54, 57, 60, 63, 66, 70, 74, 77, 81],
];

const bit = (x, i) => ((x >>> i) & 1) !== 0;

/** modules for data and error correction in a version, after the function patterns (remainder bits included) */
function rawModules(ver) {
  let n = (16 * ver + 128) * ver + 64;
  if (ver >= 2) {
    const align = Math.floor(ver / 7) + 2;
    n -= (25 * align - 10) * align - 55;
    if (ver >= 7) n -= 36;
  }
  return n;
}

/** how many 8-bit data codewords (not error correction) a version and level hold */
export function dataCodewords(ver, ecc) {
  const e = ECC[ecc][0];
  return Math.floor(rawModules(ver) / 8) - ECC_PER_BLOCK[e][ver] * NUM_BLOCKS[e][ver];
}

/** product of two elements of GF(2^8) with the polynomial 0x11D */
function mul(x, y) {
  let z = 0;
  for (let i = 7; i >= 0; i--) {
    z = (z << 1) ^ ((z >>> 7) * 0x11d);
    z ^= ((y >>> i) & 1) * x;
  }
  return z;
}

/** Reed-Solomon generator polynomial of a degree, highest power first, without the leading 1 */
export function rsDivisor(degree) {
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

/** the error correction codewords of one block */
export function rsRemainder(data, divisor) {
  const out = divisor.map(() => 0);
  for (const b of data) {
    const f = b ^ out.shift();
    out.push(0);
    divisor.forEach((c, i) => { out[i] ^= mul(c, f); });
  }
  return out;
}

/** data codewords split into the version's blocks, each with its error correction, interleaved for drawing */
export function addEccAndInterleave(data, ver, ecc) {
  const e = ECC[ecc][0];
  if (data.length !== dataCodewords(ver, ecc)) throw new RangeError("Wrong number of data codewords");
  const blocks = NUM_BLOCKS[e][ver], eccLen = ECC_PER_BLOCK[e][ver];
  const raw = Math.floor(rawModules(ver) / 8);
  const short = blocks - (raw % blocks), shortLen = Math.floor(raw / blocks);
  const div = rsDivisor(eccLen);
  const all = [];
  for (let i = 0, k = 0; i < blocks; i++) {
    const dat = data.slice(k, k + shortLen - eccLen + (i < short ? 0 : 1));
    k += dat.length;
    const ec = rsRemainder(dat, div);
    if (i < short) dat.push(0);         // a gap, so every block lines up; skipped below
    all.push(dat.concat(ec));
  }
  const out = [];
  for (let i = 0; i < all[0].length; i++) {
    all.forEach((b, j) => { if (i !== shortLen - eccLen || j >= short) out.push(b[i]); });
  }
  return out;
}

/** the 15 format bits (level, mask and their BCH code, masked with 0x5412) */
export function formatBits(ecc, mask) {
  const data = (ECC[ecc][1] << 3) | mask;
  let rem = data;
  for (let i = 0; i < 10; i++) rem = (rem << 1) ^ ((rem >>> 9) * 0x537);
  return ((data << 10) | rem) ^ 0x5412;
}

/** the 18 version bits (versions 7-40) */
export function versionBits(ver) {
  let rem = ver;
  for (let i = 0; i < 12; i++) rem = (rem << 1) ^ ((rem >>> 11) * 0x1f25);
  return (ver << 12) | rem;
}

/** the centres of the alignment patterns, the same along x and y */
export function alignmentPositions(ver) {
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
  (x, y) => ((x * y) % 2) + ((x * y) % 3) === 0,
  (x, y) => (((x * y) % 2) + ((x * y) % 3)) % 2 === 0,
  (x, y) => (((x + y) % 2) + ((x * y) % 3)) % 2 === 0,
];

/** the penalty of ISO/IEC 18004 7.8.3 for a finished matrix: the mask with the lowest one is used */
function penalty(m) {
  const size = m.length;
  let out = 0;
  // a run is pushed to the front of the history; the first and the last one get the light border added
  const push = (run, hist) => {
    if (hist[0] === 0) run += size;
    hist.pop();
    hist.unshift(run);
  };
  // 1:1:3:1:1 (dark light dark light dark) with 4 light on one side: 0, 1 or 2 such patterns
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
  for (let pass = 0; pass < 2; pass++) {          // rows, then columns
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

/** text (UTF-8) or bytes as a QR code: rows of booleans, true = dark, without the quiet zone. The smallest version
 *  that holds it, the error correction raised while it still fits. mask 0-7 picks one (tests), -1 the best. */
export function qrMatrix(text, ecc = "M", mask = -1) {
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

  // the bit stream: byte mode, the length, the bytes, a terminator, then the pad bytes
  const bits = [];
  const put = (v, n) => { for (let i = n - 1; i >= 0; i--) bits.push((v >>> i) & 1); };
  put(4, 4);
  put(data.length, ver < 10 ? 8 : 16);
  for (const b of data) put(b, 8);
  const cap = dataCodewords(ver, ecc) * 8;
  put(0, Math.min(4, cap - bits.length));
  put(0, (8 - (bits.length % 8)) % 8);
  for (let pad = 0xec; bits.length < cap; pad ^= 0xec ^ 0x11) put(pad, 8);
  const words = new Array(bits.length / 8).fill(0);
  bits.forEach((b, i) => { words[i >>> 3] |= b << (7 - (i & 7)); });

  const size = ver * 4 + 17;
  const m = [], fn = [];
  for (let i = 0; i < size; i++) {
    m.push(new Array(size).fill(false));
    fn.push(new Array(size).fill(false));
  }
  const set = (x, y, dark) => { m[y][x] = dark; fn[y][x] = true; };
  for (let i = 0; i < size; i++) {               // timing patterns
    set(6, i, i % 2 === 0);
    set(i, 6, i % 2 === 0);
  }
  for (const [cx, cy] of [[3, 3], [size - 4, 3], [3, size - 4]]) {     // finder patterns with their separators
    for (let dy = -4; dy <= 4; dy++) {
      for (let dx = -4; dx <= 4; dx++) {
        const d = Math.max(Math.abs(dx), Math.abs(dy)), x = cx + dx, y = cy + dy;
        if (x >= 0 && x < size && y >= 0 && y < size) set(x, y, d !== 2 && d !== 4);
      }
    }
  }
  const al = alignmentPositions(ver), last = al.length - 1;
  al.forEach((x, i) => al.forEach((y, j) => {
    if ((i === 0 && j === 0) || (i === 0 && j === last) || (i === last && j === 0)) return;     // the finders' corners
    for (let dy = -2; dy <= 2; dy++) for (let dx = -2; dx <= 2; dx++) set(x + dx, y + dy, Math.max(Math.abs(dx), Math.abs(dy)) !== 1);
  }));
  const drawFormat = (msk) => {
    const f = formatBits(ecc, msk);
    for (let i = 0; i <= 5; i++) set(8, i, bit(f, i));
    set(8, 7, bit(f, 6));
    set(8, 8, bit(f, 7));
    set(7, 8, bit(f, 8));
    for (let i = 9; i < 15; i++) set(14 - i, 8, bit(f, i));
    for (let i = 0; i < 8; i++) set(size - 1 - i, 8, bit(f, i));
    for (let i = 8; i < 15; i++) set(8, size - 15 + i, bit(f, i));
    set(8, size - 8, true);                       // the dark module
  };
  drawFormat(0);
  if (ver >= 7) {
    const v = versionBits(ver);
    for (let i = 0; i < 18; i++) {
      const a = size - 11 + (i % 3), b = Math.floor(i / 3);
      set(a, b, bit(v, i));
      set(b, a, bit(v, i));
    }
  }

  // the codewords, two columns at a time from the right, up and down in turn (the vertical timing column skipped)
  const all = addEccAndInterleave(words, ver, ecc);
  let i = 0;
  for (let right = size - 1; right >= 1; right -= 2) {
    if (right === 6) right = 5;
    for (let vert = 0; vert < size; vert++) {
      for (let j = 0; j < 2; j++) {
        const x = right - j, y = ((right + 1) & 2) === 0 ? size - 1 - vert : vert;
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
      flip(k);                                    // undone: XOR twice
    }
  }
  flip(mask);
  drawFormat(mask);
  return m;
}

/** a matrix as an SVG: black on white, with a quiet zone of 4 modules (the standard's) around it. Only numbers go
 *  in, so it can be put into a page as it is; it scales to whatever size the page gives it. */
export function qrSvg(m, { quiet = 4 } = {}) {
  const n = m.length, w = n + 2 * quiet;
  let d = "";
  for (let y = 0; y < n; y++) {
    for (let x = 0; x < n; ) {
      if (!m[y][x]) { x++; continue; }
      let run = 1;
      while (x + run < n && m[y][x + run]) run++;
      d += `M${x + quiet} ${y + quiet}h${run}v1h-${run}z`;
      x += run;
    }
  }
  return `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${w} ${w}" shape-rendering="crispEdges">` +
    `<rect width="${w}" height="${w}" fill="#fff"/><path d="${d}" fill="#000"/></svg>`;
}
