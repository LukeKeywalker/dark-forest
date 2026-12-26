// Minimal PNG decoder (non-interlaced, 8-bit, color types 2/6) for the e2e
// "real WebGL2 nonblank rendered card" pixel check. No dependencies.
import zlib from "node:zlib";

/** Decode to raw pixels. Shared by decodePng (summary) and decodePngPixels
 *  (region sampling for the M2 clipped-edge / context-loss pixel evidence). */
function decodeRaw(buf) {
  if (buf.length < 8 || buf.readUInt32BE(0) !== 0x89504e47) throw new Error("not a PNG");
  let pos = 8;
  let width = 0;
  let height = 0;
  let colorType = 0;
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
  if (width === 0 || height === 0) throw new Error("empty PNG");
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
        const pa = Math.abs(p - a);
        const pb = Math.abs(p - b);
        const pc = Math.abs(p - c);
        v += pa <= pb && pa <= pc ? a : pb <= pc ? b : c;
      }
      cur[x] = v & 0xff;
    }
    prev = cur;
  }
  return { width, height, bpp, pixels: out };
}

/** Sample a pixel region: counts pixels whose RGB distance from `bg` exceeds
 *  `threshold` (per-channel max difference). Returns { nonBg, total, maxDiff,
 *  samples } — `nonBg` is the FULL offending-pixel count (fill ratios are
 *  meaningful for large regions); `samples` carries at most 24 offending
 *  (x,y,rgb) tuples for evidence. */
export function sampleRegion(buf, x0, y0, x1, y1, bg, { threshold = 12 } = {}) {
  const { width, height, bpp, pixels } = decodeRaw(buf);
  const samples = [];
  let nonBg = 0;
  let maxDiff = 0;
  for (let y = Math.max(0, y0); y < Math.min(height, y1); y++) {
    for (let x = Math.max(0, x0); x < Math.min(width, x1); x++) {
      const o = y * width * bpp + x * bpp;
      const r = pixels[o], g = pixels[o + 1] ?? 0, b = pixels[o + 2] ?? 0;
      const diff = Math.max(Math.abs(r - bg[0]), Math.abs(g - bg[1]), Math.abs(b - bg[2]));
      if (diff > maxDiff) maxDiff = diff;
      if (diff > threshold) {
        nonBg++;
        if (samples.length < 24) samples.push({ x, y, rgb: [r, g, b] });
      }
    }
  }
  const total = Math.max(0, Math.min(height, y1) - Math.max(0, y0)) *
    Math.max(0, Math.min(width, x1) - Math.max(0, x0));
  return { nonBg, total, maxDiff, samples };
}

export function decodePng(buf) {
  const { width, height, bpp, pixels } = decodeRaw(buf);
  // Distinct RGB colors + a coarse histogram of the most common colors.
  const counts = new Map();
  for (let i = 0; i < pixels.length; i += bpp) {
    const key = `${pixels[i]},${pixels[i + 1] ?? 0},${pixels[i + 2] ?? 0}`;
    counts.set(key, (counts.get(key) ?? 0) + 1);
  }
  const top = [...counts.entries()].sort((x, y) => y[1] - x[1]).slice(0, 6)
    .map(([color, n]) => ({ color, pixels: n }));
  return { width, height, bpp, distinct: counts.size, top };
}
