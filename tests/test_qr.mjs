// node tests/test_qr.mjs
// The invite QR code (web/y/qr.js) against ISO/IEC 18004: format and version information, Reed-Solomon codewords
// (annex I), block interleaving, capacities, the fixed patterns, and whole symbols made by libqrencode (an encoder
// not derived from Project Nayuki's) at the same version, level and mask.
import assert from "node:assert/strict";
import { qrMatrix, qrSvg, formatBits, versionBits, rsDivisor, rsRemainder, addEccAndInterleave, dataCodewords,
  alignmentPositions } from "../web/y/qr.js";

const hex = (s) => s.match(/../g).map((h) => parseInt(h, 16));

// format information after masking with 101010000010010, annex C (table C.1), masks 0-7 per level
const FORMAT = {
  L: ["111011111000100", "111001011110011", "111110110101010", "111100010011101", "110011000101111", "110001100011000", "110110001000001", "110100101110110"],
  M: ["101010000010010", "101000100100101", "101111001111100", "101101101001011", "100010111111001", "100000011001110", "100111110010111", "100101010100000"],
  Q: ["011010101011111", "011000001101000", "011111100110001", "011101000000110", "010010010110100", "010000110000011", "010111011011010", "010101111101101"],
  H: ["001011010001001", "001001110111110", "001110011100111", "001100111010000", "000011101100010", "000001001010101", "000110100001100", "000100000111011"],
};
for (const [ecc, list] of Object.entries(FORMAT)) list.forEach((b, mask) => assert.equal(formatBits(ecc, mask), parseInt(b, 2), `format ${ecc}${mask}`));

// version information, annex D (table D.1)
assert.equal(versionBits(7), 0x07c94);
assert.equal(versionBits(8), 0x085bc);
assert.equal(versionBits(40), 0x28c69);

// Reed-Solomon: annex I, "01234567" as 1-M (16 data codewords, 10 for error correction)
assert.deepEqual(rsRemainder(hex("10200c566180" + "ec11".repeat(5)), rsDivisor(10)), hex("a524d4c1ed36c7872c55"));
// and the well-known "HELLO WORLD" 1-M (alphanumeric data, same block size)
assert.deepEqual(rsRemainder(hex("205b0b78d172dc4d4340ec11ec11ec11"), rsDivisor(10)), hex("c4232777ebd7e7e25d17"));

// data codewords per version and level, table 7
for (const [ver, ecc, n] of [[1, "L", 19], [1, "M", 16], [1, "Q", 13], [1, "H", 9], [5, "Q", 62], [7, "M", 124], [10, "M", 216],
  [40, "L", 2956], [40, "H", 1276]]) assert.equal(dataCodewords(ver, ecc), n, `${ver}-${ecc}`);

// interleaving: the block structure written out from table 9, not from qr.js' own tables
// [version, level, error correction per block, [blocks, data codewords each], ...]
for (const [ver, ecc, ecLen, ...groups] of [[1, "M", 10, [1, 16]], [5, "Q", 18, [2, 15], [2, 16]], [10, "M", 26, [4, 43], [1, 44]],
  [7, "H", 26, [4, 13], [1, 14]]]) {
  const total = groups.reduce((s, [n, k]) => s + n * k, 0);
  const data = Array.from({ length: total }, (_, i) => (i * 37 + 11) & 255);
  const blocks = [];
  let k = 0;
  for (const [n, len] of groups) for (let b = 0; b < n; b++) { blocks.push(data.slice(k, k + len)); k += len; }
  const want = [];
  const longest = Math.max(...blocks.map((b) => b.length));
  for (let i = 0; i < longest; i++) for (const b of blocks) if (i < b.length) want.push(b[i]);
  const ecs = blocks.map((b) => rsRemainder(b, rsDivisor(ecLen)));
  for (let i = 0; i < ecLen; i++) for (const e of ecs) want.push(e[i]);
  assert.deepEqual(addEccAndInterleave(data, ver, ecc), want, `interleave ${ver}-${ecc}`);
}

// alignment pattern centres, annex E
assert.deepEqual(alignmentPositions(1), []);
assert.deepEqual(alignmentPositions(2), [6, 18]);
assert.deepEqual(alignmentPositions(7), [6, 22, 38]);
assert.deepEqual(alignmentPositions(14), [6, 26, 46, 66]);
assert.deepEqual(alignmentPositions(32), [6, 34, 60, 86, 112, 138]);
assert.deepEqual(alignmentPositions(40), [6, 30, 58, 86, 114, 142, 170]);

// the smallest version that holds the bytes (table 7, byte mode capacities)
const version = (m) => (m.length - 17) / 4;
for (const [ver, ecc, cap] of [[1, "L", 17], [1, "M", 14], [1, "Q", 11], [1, "H", 7], [2, "M", 26], [5, "Q", 60], [9, "M", 180],
  [10, "M", 213], [40, "L", 2953], [40, "H", 1273]]) {
  assert.equal(version(qrMatrix("a".repeat(cap), ecc)), ver, `${cap} bytes at ${ecc}`);
  if (ver < 40) assert.equal(version(qrMatrix("a".repeat(cap + 1), ecc)), ver + 1, `${cap + 1} bytes at ${ecc}`);
}
assert.throws(() => qrMatrix("a".repeat(2954), "L"), RangeError);
assert.throws(() => qrMatrix("x", "X"), RangeError);
assert.throws(() => qrMatrix("x", "M", 8), RangeError);

// the fixed parts of a symbol, read back from the matrix
const fmtAt = (m) => {
  const n = m.length, g = (x, y) => (m[y][x] ? 1 : 0);
  let a = 0, b = 0;
  for (let i = 0; i <= 5; i++) a |= g(8, i) << i;
  a |= (g(8, 7) << 6) | (g(8, 8) << 7) | (g(7, 8) << 8);
  for (let i = 9; i < 15; i++) a |= g(14 - i, 8) << i;
  for (let i = 0; i < 8; i++) b |= g(n - 1 - i, 8) << i;
  for (let i = 8; i < 15; i++) b |= g(8, n - 15 + i) << i;
  return [a, b];
};
const finder = (m, x0, y0) => {
  for (let dy = -1; dy <= 7; dy++) {
    for (let dx = -1; dx <= 7; dx++) {
      const x = x0 + dx, y = y0 + dy;
      if (x < 0 || y < 0 || x >= m.length || y >= m.length) continue;
      const d = Math.max(Math.abs(dx - 3), Math.abs(dy - 3));
      assert.equal(m[y][x], d === 0 || d === 1 || d === 3, `finder at ${x0},${y0}: ${x},${y}`);
    }
  }
};
for (const [text, ecc, mask] of [["https://tube.example.org/signup#invite=ABCD-EFGH-JKLM-NPQR", "M", 3], ["hi", "L", 6],
  ["x".repeat(150), "Q", 0], ["한글 QR 코드", "H", 5]]) {
  const m = qrMatrix(text, ecc, mask), n = m.length, v = version(m);
  assert.ok(Number.isInteger(v) && v >= 1 && v <= 40);
  m.forEach((row) => assert.equal(row.length, n));
  finder(m, 0, 0);
  finder(m, n - 7, 0);
  finder(m, 0, n - 7);
  for (let i = 8; i < n - 8; i++) {
    assert.equal(m[6][i], i % 2 === 0, `timing row ${i}`);
    assert.equal(m[i][6], i % 2 === 0, `timing column ${i}`);
  }
  assert.equal(m[n - 8][8], true, "dark module");
  // the level may be raised while the data still fits: the format says which one was used
  const [a, b] = fmtAt(m);
  assert.equal(a, b, "both copies of the format information");
  const used = Object.keys(FORMAT).find((e) => formatBits(e, mask) === a);
  assert.ok(used, `format information of mask ${mask}`);
  if (v >= 7) {
    let p = 0, q = 0;
    for (let i = 0; i < 18; i++) {
      p |= (m[Math.floor(i / 3)][n - 11 + (i % 3)] ? 1 : 0) << i;
      q |= (m[n - 11 + (i % 3)][Math.floor(i / 3)] ? 1 : 0) << i;
    }
    assert.equal(p, versionBits(v));
    assert.equal(q, versionBits(v));
  }
}
// raised level: 5 bytes fit 1-H, so asking for L gives H
assert.equal(fmtAt(qrMatrix("hello", "L", 0))[0], formatBits("H", 0));
// text is UTF-8: the same as its bytes
assert.deepEqual(qrMatrix("한글", "M", 2), qrMatrix(new TextEncoder().encode("한글"), "M", 2));
// the automatic mask is one of the eight, and the matrix is the one that mask gives
{
  const m = qrMatrix("https://tube.example.org/signup#invite=ABCD-EFGH-JKLM-NPQR");
  const mask = FORMAT.M.findIndex((b) => parseInt(b, 2) === fmtAt(m)[0]);
  assert.ok(mask >= 0);
  assert.deepEqual(m, qrMatrix("https://tube.example.org/signup#invite=ABCD-EFGH-JKLM-NPQR", "M", mask));
}

// whole symbols from libqrencode 4 (qrencode -8 -l <level> -m 0), each row as hex, padded with 0 bits
const GOLDEN = [
  { text: "hello", ecc: "H", mask: 2, rows: [
    "febbf8",
    "82c208",
    "baf2e8",
    "ba42e8",
    "ba2ae8",
    "82d208",
    "feabf8",
    "00b000",
    "3ad738",
    "9d8068",
    "f24770",
    "d13c60",
    "223508",
    "00e948",
    "fe06b0",
    "8217f0",
    "baba90",
    "bacd40",
    "ba8120",
    "8238e0",
    "fe0090",
  ] },
  { text: "http://192.168.1.20:8080/signup#invite=WXYZ-2345-6789-ABCD", ecc: "Q", mask: 7, rows: [
    "fe8eb21bf8",
    "8231dfba08",
    "bab3708ae8",
    "bab549bae8",
    "ba2d5e32e8",
    "82d08c7a08",
    "feaaaaabf8",
    "00a3652000",
    "57baa4d768",
    "594d50c348",
    "b3ef5062f8",
    "34826f5050",
    "7b7d787258",
    "f93cbc6348",
    "4691298738",
    "9c3b04d598",
    "8b2c51ba70",
    "40f524c7c8",
    "4f69dc8c78",
    "65081e3e78",
    "bf0a9f5b90",
    "a82cd7a248",
    "27b6264f88",
    "a48a7fcac8",
    "c6e5741208",
    "096932ca28",
    "b74a0f0528",
    "41ad6cee58",
    "efdeadaff0",
    "0097795888",
    "feb25cbaa8",
    "82acf208b0",
    "ba7569cfd0",
    "bae0119da8",
    "ba4a1250a8",
    "82969e4a40",
    "fe19e608d8",
  ] },
  { text: "https://tubehaus.example.net/signup#invite=ABCD-EFGH-JKLM-NPQR&xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx", ecc: "M", mask: 1, rows: [
    "febdad3acbf8",
    "82372e6e1208",
    "ba8962de52e8",
    "ba5849135ae8",
    "ba071fb3bae8",
    "82c928f0c208",
    "feaaaaaaabf8",
    "0040088bc800",
    "a365ffaee128",
    "c48813c451d8",
    "0ebc86d11988",
    "2902f45a29c0",
    "1aa6390eb0d0",
    "4db26bc55458",
    "db3566f19548",
    "651c943cb3c0",
    "b22a396ae690",
    "0dadce445428",
    "df4fdc910178",
    "e1c514a1bac8",
    "6fa72fe8ef98",
    "98e168d458c8",
    "7a928a8f0ae8",
    "38f9b8fbc8d0",
    "afda0faebf90",
    "e06f9ad44068",
    "d75cf10943c8",
    "fdeb893a5e50",
    "af23d3eefc10",
    "c488b9854338",
    "c2c71c5047e8",
    "61b3e138ba40",
    "038983e8fc10",
    "c893bec15d30",
    "0a86dc148be8",
    "7833c125b2d0",
    "9b488feeff98",
    "00b908d058c8",
    "feb5ca850ae8",
    "825b688b98d8",
    "ba75ffeecf98",
    "ba61544c5bd8",
    "baad01414ea8",
    "820f4e7bc440",
    "fe92ecafb108",
  ] },
];
const rowsHex = (m) => m.map((row) => {
  let s = "";
  for (let i = 0; i < row.length; i += 4) {
    let v = 0;
    for (let j = 0; j < 4; j++) v = v * 2 + (row[i + j] ? 1 : 0);
    s += v.toString(16);
  }
  return s;
});
for (const g of GOLDEN) assert.deepEqual(rowsHex(qrMatrix(g.text, g.ecc, g.mask)), g.rows, `golden ${g.ecc} ${g.text}`);

// the SVG: black on white with a 4-module quiet zone, only numbers inside
{
  const m = qrMatrix("hello", "M", 0), n = m.length;
  const svg = qrSvg(m);
  assert.match(svg, new RegExp(`^<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${n + 8} ${n + 8}"`));
  assert.ok(svg.includes(`<rect width="${n + 8}" height="${n + 8}" fill="#fff"/>`));
  const d = svg.match(/ d="([^"]*)"/)[1];
  assert.match(d, /^(M\d+ \d+h\d+v1h-\d+z)+$/);
  let dark = 0, area = 0;
  for (const row of m) for (const c of row) if (c) dark++;
  for (const [, x, y, w] of d.matchAll(/M(\d+) (\d+)h(\d+)/g)) {
    area += +w;
    assert.ok(+x >= 4 && +y >= 4 && +x + +w <= n + 4 && +y < n + 4);
  }
  assert.equal(area, dark);
  assert.ok(qrSvg(m, { quiet: 0 }).includes(`viewBox="0 0 ${n} ${n}"`));
}

console.log("qr: ok");
