// Self-contained PNG decode/encode + pixel-diff metrics for the M6 paired
// baseline. No dependencies (same discipline as e2e/harness/png.mjs, kept
// separate so the M6 harness never edits or couples to the shared harness).
//
// Supports the subset Playwright emits: non-interlaced, 8-bit, color types
// 2 (RGB) and 6 (RGBA). Encoding emits color type 6 with filter-0 rows.
import zlib from "node:zlib";
import crypto from "node:crypto";

const CRC_TABLE = (() => {
  const t = new Int32Array(256);
  for (let n = 0; n < 256; n++) {
    let c = n;
    for (let k = 0; k < 8; k++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1;
    t[n] = c;
  }
  return t;
})();

function crc32(buf) {
  let c = 0xffffffff;
  for (let i = 0; i < buf.length; i++) c = CRC_TABLE[(c ^ buf[i]) & 0xff] ^ (c >>> 8);
  return (c ^ 0xffffffff) >>> 0;
}

function chunk(type, data) {
  const out = Buffer.alloc(8 + data.length + 4);
  out.writeUInt32BE(data.length, 0);
  out.write(type, 4, "ascii");
  data.copy(out, 8);
  out.writeUInt32BE(crc32(out.subarray(4, 8 + data.length)), 8 + data.length);
  return out;
}

/** Decode to { width, height, bpp, pixels: Buffer } (raw RGBA-normalized
 *  rows are NOT normalized — pixels keep the source bpp). */
export function decodePngRaw(buf) {
  if (buf.length < 8 || buf.readUInt32BE(0) !== 0x89504e47) throw new Error("not a PNG");
  let pos = 8;
  let width = 0, height = 0, colorType = 0;
  const idat = [];
  while (pos + 8 <= buf.length) {
    const len = buf.readUInt32BE(pos);
    const type = buf.toString("ascii", pos + 4, pos + 8);
    const data = buf.subarray(pos + 8, pos + 8 + len);
    if (type === "IHDR") {
      width = data.readUInt32BE(0);
      height = data.readUInt32BE(4);
      if (data[8] !== 8) throw new Error("only 8-bit PNG supported");
      colorType = data[9];
      if (data[12] !== 0) throw new Error("interlaced PNG not supported");
    } else if (type === "IDAT") idat.push(data);
    else if (type === "IEND") break;
    pos += 12 + len;
  }
  if (!width || !height) throw new Error("empty PNG");
  const bpp = colorType === 6 ? 4 : colorType === 2 ? 3 : colorType === 0 ? 1 :
    (() => { throw new Error(`unsupported PNG color type ${colorType}`); })();
  const raw = zlib.inflateSync(Buffer.concat(idat));
  const stride = width * bpp;
  const out = Buffer.alloc(height * stride);
  let prev = Buffer.alloc(stride);
  for (let y = 0; y < height; y++) {
    const filter = raw[y * (stride + 1)];
    const line = raw.subarray(y * (stride + 1) + 1, (y + 1) * (stride + 1));
    const cur = out.subarray(y * stride, (y + 1) * stride);
    for (let x = 0; x < stride; x++) {
      const a = x >= bpp ? cur[x - bpp] : 0;
      const b = prev[x];
      const c = x >= bpp ? prev[x - bpp] : 0;
      let v = line[x];
      if (filter === 1) v += a;
      else if (filter === 2) v += b;
      else if (filter === 3) v += (a + b) >> 1;
      else if (filter === 4) {
        const p = a + b - c;
        const pa = Math.abs(p - a), pb = Math.abs(p - b), pc = Math.abs(p - c);
        v += pa <= pb && pa <= pc ? a : pb <= pc ? b : c;
      }
      cur[x] = v & 0xff;
    }
    prev = cur;
  }
  return { width, height, bpp, pixels: out };
}

/** Encode an RGBA image ({width, height, data: Uint8Array w*h*4}) to PNG. */
export function encodeRgbaPng({ width, height, data }) {
  const stride = width * 4;
  const rawBuf = Buffer.alloc(height * (stride + 1));
  for (let y = 0; y < height; y++) {
    rawBuf[y * (stride + 1)] = 0; // filter none
    Buffer.from(data.buffer, data.byteOffset + y * stride, stride)
      .copy(rawBuf, y * (stride + 1) + 1);
  }
  const ihdr = Buffer.alloc(13);
  ihdr.writeUInt32BE(width, 0);
  ihdr.writeUInt32BE(height, 4);
  ihdr[8] = 8; ihdr[9] = 6; // 8-bit RGBA
  return Buffer.concat([
    Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]),
    chunk("IHDR", ihdr),
    chunk("IDAT", zlib.deflateSync(rawBuf, { level: 9 })),
    chunk("IEND", Buffer.alloc(0)),
  ]);
}

/** Distinct-color census (decodePng-compatible summary). */
export function census(img) {
  const counts = new Map();
  for (let i = 0; i < img.pixels.length; i += img.bpp) {
    const key = `${img.pixels[i]},${img.pixels[i + 1] ?? 0},${img.pixels[i + 2] ?? 0}`;
    counts.set(key, (counts.get(key) ?? 0) + 1);
  }
  const top = [...counts.entries()].sort((x, y) => y[1] - x[1]).slice(0, 6)
    .map(([color, n]) => ({ color, pixels: n }));
  return { width: img.width, height: img.height, distinct: counts.size, top };
}

/** Pixel-diff metrics between two same-size images + an RGBA diff image:
 *  red where the per-channel max diff exceeds `threshold`, faint otherwise. */
export function diffImages(aBuf, bBuf, { threshold = 12 } = {}) {
  const a = decodePngRaw(aBuf);
  const b = decodePngRaw(bBuf);
  if (a.width !== b.width || a.height !== b.height) {
    throw new Error(`size mismatch: ${a.width}x${a.height} vs ${b.width}x${b.height}`);
  }
  const { width, height } = a;
  const data = new Uint8Array(width * height * 4);
  let diffPixels = 0, sumDiff = 0, maxDiff = 0;
  const samples = [];
  for (let y = 0; y < height; y++) {
    for (let x = 0; x < width; x++) {
      const oa = (y * width + x) * a.bpp;
      const ob = (y * width + x) * b.bpp;
      const d = Math.max(
        Math.abs(a.pixels[oa] - b.pixels[ob]),
        Math.abs((a.pixels[oa + 1] ?? 255) - (b.pixels[ob + 1] ?? 255)),
        Math.abs((a.pixels[oa + 2] ?? 255) - (b.pixels[ob + 2] ?? 255)),
      );
      const o = (y * width + x) * 4;
      if (d > threshold) {
        diffPixels++;
        data[o] = 220; data[o + 1] = 30; data[o + 2] = 30; data[o + 3] = 255;
        if (samples.length < 24) samples.push({ x, y, maxDiff: d });
      } else {
        const g = 235 - Math.min(d * 4, 90); // faint shading for near-equal pixels
        data[o] = g; data[o + 1] = g; data[o + 2] = g; data[o + 3] = 255;
      }
      sumDiff += d;
      if (d > maxDiff) maxDiff = d;
    }
  }
  const total = width * height;
  return {
    width, height, threshold,
    pixelsCompared: total,
    diffPixels,
    diffRatio: diffPixels / total,
    meanChannelDiff: sumDiff / total,
    maxChannelDiff: maxDiff,
    samples,
    diffPng: encodeRgbaPng({ width, height, data }),
  };
}

/** Compose a labeled side-by-side pair PNG (originals' pixels only — never
 *  modified) with a shared gutter; labels ride in the returned metadata so
 *  the verification tool can render them. Returns {width,height,data}. */
export function composeLabeledPair(imgA, imgB, labels) {
  const w = Math.max(imgA.width, imgB.width);
  const gap = 24;
  const outW = w * 2 + gap * 3;
  const outH = Math.max(imgA.height, imgB.height) + gap * 2;
  const data = new Uint8Array(outW * outH * 4);
  for (let i = 0; i < data.length; i += 4) {
    data[i] = 32; data[i + 1] = 36; data[i + 2] = 42; data[i + 3] = 255;
  }
  const put = (img, x0, y0) => {
    const bpp = img.bpp >= 3 ? img.bpp : 4;
    for (let y = 0; y < img.height; y++) {
      for (let x = 0; x < img.width; x++) {
        const s = (y * img.width + x) * bpp;
        const d = ((y0 + y) * outW + (x0 + x)) * 4;
        data[d] = img.pixels[s]; data[d + 1] = img.pixels[s + 1]; data[d + 2] = img.pixels[s + 2]; data[d + 3] = 255;
      }
    }
  };
  put(imgA, gap, gap);
  put(imgB, gap * 2 + w, gap);
  return { width: outW, height: outH, data, labels, gap, contentWidth: w };
}

export function sha256(buf) { return crypto.createHash("sha256").update(buf).digest("hex"); }
