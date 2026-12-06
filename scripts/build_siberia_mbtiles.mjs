/**
 * build_siberia_mbtiles.mjs
 * Reproducible Western Siberia offline map builder for DriveDeck OS 3.0.
 *
 * Covers Kemerovo, Tomsk, Novosibirsk regions + R-255 & Southern Kuzbass highways
 * across continuous zooms z6..z16 (including z11 corridor + z14..z16 Kemerovo detail),
 * and packs all verified WebP/PNG tiles into a single MBTiles 1.3 SQLite database using Node 24's node:sqlite.
 *
 * Usage:
 *   node scripts/build_siberia_mbtiles.mjs [--dry-run] [--verify-only] [--format webp|png] [--allow-mixed] [--out <file.mbtiles>] [--cache <dir>] [--allow-partial]
 */
import { spawnSync } from 'node:child_process';
import crypto from 'node:crypto';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import https from 'node:https';
import { fileURLToPath } from 'node:url';
import { DatabaseSync } from 'node:sqlite';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const PROJ_ROOT = path.resolve(__dirname, '..');

const DEFAULT_OUTPUT_MBTILES = path.resolve(
  PROJ_ROOT,
  'app/src/main/assets/map/siberia_base.mbtiles'
);
const DEFAULT_LOCAL_CACHE = path.resolve(PROJ_ROOT, '.tile-cache');

const MAX_MERCATOR_LAT = 85.05112878;
const MAX_PNG_BYTES = 512 * 1024;
const MAX_PNG_DIM = 512;
const MAX_WEBP_DIM = 512;
const MIN_WEBP_BYTES = 25;
const WEBP_QUALITY = 88;
const VALID_PNG_COLOR_TYPES = new Set([0, 2, 3, 4, 6]);
const MIN_RETRY_AFTER_SEC = 5;
const MAX_RETRY_AFTER_SEC = 300;
const USER_AGENT = 'DriveDeckOS/3.0';
const PNG_SIGNATURE = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]);
const PNG_IHDR = Buffer.from([0x49, 0x48, 0x44, 0x52]);
const PNG_IEND_CHUNK = Buffer.from([
  0x00, 0x00, 0x00, 0x00, 0x49, 0x45, 0x4e, 0x44, 0xae, 0x42, 0x60, 0x82
]);
const RIFF_MAGIC = Buffer.from('RIFF', 'ascii');
const WEBP_MAGIC = Buffer.from('WEBP', 'ascii');

export function parseCliArgs(argv) {
  if (!Array.isArray(argv)) {
    throw new TypeError('argv must be an array of CLI arguments');
  }
  let dryRun = false;
  let verifyOnly = false;
  let allowPartial = false;
  let allowMixed = false;
  let format = null;
  let outputMbtiles = DEFAULT_OUTPUT_MBTILES;
  let localCache = DEFAULT_LOCAL_CACHE;

  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg === '--dry-run') {
      dryRun = true;
    } else if (arg === '--verify-only') {
      verifyOnly = true;
    } else if (arg === '--allow-partial') {
      allowPartial = true;
    } else if (arg === '--allow-mixed') {
      allowMixed = true;
    } else if (arg === '--format') {
      const next = argv[i + 1];
      if (next !== 'webp' && next !== 'png') {
        throw new Error(`Invalid --format value '${next ?? '<none>'}' (expected 'webp' or 'png')`);
      }
      format = next;
      i++;
    } else if (arg === '--out') {
      const next = argv[i + 1];
      if (!next || next.trim() === '' || next.startsWith('-')) {
        throw new Error(`Missing or invalid path value after --out (got: ${next ?? '<none>'})`);
      }
      outputMbtiles = path.resolve(next);
      i++;
    } else if (arg === '--cache') {
      const next = argv[i + 1];
      if (!next || next.trim() === '' || next.startsWith('-')) {
        throw new Error(`Missing or invalid directory value after --cache (got: ${next ?? '<none>'})`);
      }
      localCache = path.resolve(next);
      i++;
    } else {
      throw new Error(`Unknown CLI argument: ${arg}`);
    }
  }

  return { dryRun, verifyOnly, allowPartial, allowMixed, format, outputMbtiles, localCache };
}

export function latLonToTile(lat, lon, zoom) {
  if (!Number.isInteger(zoom) || zoom < 0 || zoom > 22) {
    throw new RangeError(`zoom must be an integer in [0, 22], got ${zoom}`);
  }
  if (!Number.isFinite(lat) || !Number.isFinite(lon)) {
    throw new RangeError(`lat/lon must be finite numbers, got lat=${lat}, lon=${lon}`);
  }
  const clampedLat = Math.max(-MAX_MERCATOR_LAT, Math.min(MAX_MERCATOR_LAT, lat));
  const n = 2 ** zoom;
  const rawX = Math.floor(((lon + 180) / 360) * n);
  const latRad = (clampedLat * Math.PI) / 180;
  const rawY = Math.floor(
    ((1 - Math.log(Math.tan(latRad) + 1 / Math.cos(latRad)) / Math.PI) / 2) * n
  );
  const x = Math.max(0, Math.min(n - 1, rawX));
  const y = Math.max(0, Math.min(n - 1, rawY));
  return { x, y };
}

export function osmYToTmsY(y, zoom) {
  if (!Number.isInteger(zoom) || zoom < 0 || zoom > 22) {
    throw new RangeError(`zoom must be an integer in [0, 22], got ${zoom}`);
  }
  if (!Number.isInteger(y)) {
    throw new RangeError(`y must be a finite integer, got ${y}`);
  }
  return 2 ** zoom - 1 - y;
}

function isValidPngBitDepth(colorType, bitDepth) {
  if (colorType === 0) return bitDepth === 1 || bitDepth === 2 || bitDepth === 4 || bitDepth === 8 || bitDepth === 16;
  if (colorType === 3) return bitDepth === 1 || bitDepth === 2 || bitDepth === 4 || bitDepth === 8;
  if (colorType === 2 || colorType === 4 || colorType === 6) return bitDepth === 8 || bitDepth === 16;
  return false;
}

export function isValidPngBuffer(buf) {
  if (!Buffer.isBuffer(buf) || buf.length < 67 || buf.length > MAX_PNG_BYTES) return false;
  // Reject known OSM / Carto rate-limit or hotlink block placeholder sizes (aligned with TileValidation.kt)
  if (buf.length === 6987 || buf.length === 6725 || buf.length === 2049) return false;
  if (!buf.subarray(0, 8).equals(PNG_SIGNATURE)) return false;
  if (buf.readUInt32BE(8) !== 13) return false;
  if (!buf.subarray(12, 16).equals(PNG_IHDR)) return false;
  const width = buf.readUInt32BE(16);
  const height = buf.readUInt32BE(20);
  if (width < 1 || width > MAX_PNG_DIM || height < 1 || height > MAX_PNG_DIM) return false;
  const bitDepth = buf[24];
  const colorType = buf[25];
  const compression = buf[26];
  const filter = buf[27];
  const interlace = buf[28];
  if (
    !VALID_PNG_COLOR_TYPES.has(colorType) ||
    !isValidPngBitDepth(colorType, bitDepth) ||
    compression !== 0 ||
    filter !== 0 ||
    (interlace !== 0 && interlace !== 1)
  ) {
    return false;
  }
  if (!buf.subarray(buf.length - 12).equals(PNG_IEND_CHUNK)) return false;
  return true;
}

function parseVp8LossyDims(buf, payloadOff, chunkSize) {
  if (payloadOff < 0 || chunkSize < 10 || payloadOff + chunkSize > buf.length) return null;
  const frameTag = buf[payloadOff] | (buf[payloadOff + 1] << 8) | (buf[payloadOff + 2] << 16);
  if ((frameTag & 1) !== 0 || ((frameTag >>> 1) & 7) > 3) return null;
  if (10 + (frameTag >>> 5) > chunkSize) return null;
  if (buf[payloadOff + 3] !== 0x9d || buf[payloadOff + 4] !== 0x01 || buf[payloadOff + 5] !== 0x2a) return null;
  const w = buf.readUInt16LE(payloadOff + 6) & 0x3fff;
  const h = buf.readUInt16LE(payloadOff + 8) & 0x3fff;
  if (w < 1 || w > MAX_WEBP_DIM || h < 1 || h > MAX_WEBP_DIM) return null;
  return { w, h };
}

function parseVp8lDims(buf, payloadOff, chunkSize) {
  if (payloadOff < 0 || chunkSize < 5 || payloadOff + chunkSize > buf.length || buf[payloadOff] !== 0x2f) return null;
  const bits = buf.readUInt32LE(payloadOff + 1);
  if (((bits >>> 29) & 7) !== 0) return null;
  const w = (bits & 0x3fff) + 1;
  const h = ((bits >>> 14) & 0x3fff) + 1;
  if (w < 1 || w > MAX_WEBP_DIM || h < 1 || h > MAX_WEBP_DIM) return null;
  return { w, h };
}

function matchesFourCc(buf, off, a, b, c, d) {
  return buf[off] === a && buf[off + 1] === b && buf[off + 2] === c && buf[off + 3] === d;
}

function validateAnmfChunk(buf, payloadOff, subSize, canvasW, canvasH) {
  if (subSize < 16 || payloadOff + subSize > buf.length) return false;
  const frameX = (buf[payloadOff] | (buf[payloadOff + 1] << 8) | (buf[payloadOff + 2] << 16)) * 2;
  const frameY = (buf[payloadOff + 3] | (buf[payloadOff + 4] << 8) | (buf[payloadOff + 5] << 16)) * 2;
  const frameW = (buf[payloadOff + 6] | (buf[payloadOff + 7] << 8) | (buf[payloadOff + 8] << 16)) + 1;
  const frameH = (buf[payloadOff + 9] | (buf[payloadOff + 10] << 8) | (buf[payloadOff + 11] << 16)) + 1;
  if (
    frameW < 1 || frameW > MAX_WEBP_DIM ||
    frameH < 1 || frameH > MAX_WEBP_DIM ||
    frameX + frameW > canvasW ||
    frameY + frameH > canvasH
  ) {
    return false;
  }
  let innerPos = payloadOff + 16;
  const anmfEnd = payloadOff + subSize;
  let imageChunks = 0;
  while (innerPos + 8 <= anmfEnd) {
    const innerSize = buf.readUInt32LE(innerPos + 4);
    if (innerPos + 8 + innerSize > anmfEnd) return false;
    const innerPayloadOff = innerPos + 8;
    if (matchesFourCc(buf, innerPos, 0x56, 0x50, 0x38, 0x20)) { // "VP8 "
      const dims = parseVp8LossyDims(buf, innerPayloadOff, innerSize);
      if (!dims || dims.w !== frameW || dims.h !== frameH) return false;
      imageChunks++;
    } else if (matchesFourCc(buf, innerPos, 0x56, 0x50, 0x38, 0x4c)) { // "VP8L"
      const dims = parseVp8lDims(buf, innerPayloadOff, innerSize);
      if (!dims || dims.w !== frameW || dims.h !== frameH) return false;
      imageChunks++;
    } else if (
      matchesFourCc(buf, innerPos, 0x41, 0x4e, 0x4d, 0x46) || // nested "ANMF"
      matchesFourCc(buf, innerPos, 0x56, 0x50, 0x38, 0x58) // nested "VP8X"
    ) {
      return false;
    }
    innerPos += 8 + innerSize + (innerSize & 1);
  }
  return imageChunks === 1 && innerPos >= anmfEnd;
}

function validateVp8xSubChunks(buf, riffEnd, canvasW, canvasH) {
  let pos = 30;
  let imageSubChunks = 0;
  while (pos + 8 <= riffEnd) {
    const subSize = buf.readUInt32LE(pos + 4);
    if (pos + 8 + subSize > riffEnd) return false;
    const payloadOff = pos + 8;
    if (matchesFourCc(buf, pos, 0x56, 0x50, 0x38, 0x20)) { // "VP8 "
      const dims = parseVp8LossyDims(buf, payloadOff, subSize);
      if (!dims || dims.w !== canvasW || dims.h !== canvasH) return false;
      imageSubChunks++;
    } else if (matchesFourCc(buf, pos, 0x56, 0x50, 0x38, 0x4c)) { // "VP8L"
      const dims = parseVp8lDims(buf, payloadOff, subSize);
      if (!dims || dims.w !== canvasW || dims.h !== canvasH) return false;
      imageSubChunks++;
    } else if (matchesFourCc(buf, pos, 0x41, 0x4e, 0x4d, 0x46)) { // "ANMF"
      if (!validateAnmfChunk(buf, payloadOff, subSize, canvasW, canvasH)) return false;
      imageSubChunks++;
    } else if (matchesFourCc(buf, pos, 0x56, 0x50, 0x38, 0x58)) { // duplicate "VP8X"
      return false;
    }
    pos += 8 + subSize + (subSize & 1);
  }
  return imageSubChunks >= 1 && pos >= riffEnd;
}

export function isValidWebpBuffer(buf) {
  if (!Buffer.isBuffer(buf) || buf.length < MIN_WEBP_BYTES || buf.length > MAX_PNG_BYTES) return false;
  if (!buf.subarray(0, 4).equals(RIFF_MAGIC) || !buf.subarray(8, 12).equals(WEBP_MAGIC)) return false;
  const riffSize = buf.readUInt32LE(4);
  if (riffSize < 12 || riffSize + 8 > buf.length) return false;
  if (buf[12] !== 0x56 || buf[13] !== 0x50 || buf[14] !== 0x38) return false; // "VP8"
  const chunkSize = buf.readUInt32LE(16);
  if (12 + chunkSize > riffSize) return false;
  const tag = buf[15];
  if (tag === 0x20) { // "VP8 " lossy
    return parseVp8LossyDims(buf, 20, chunkSize) !== null;
  }
  if (tag === 0x4c) { // "VP8L" lossless
    return parseVp8lDims(buf, 20, chunkSize) !== null;
  }
  if (tag === 0x58) { // "VP8X" extended
    if (buf.length < 30 || chunkSize !== 10) return false;
    const w = (buf[24] | (buf[25] << 8) | (buf[26] << 16)) + 1;
    const h = (buf[27] | (buf[28] << 8) | (buf[29] << 16)) + 1;
    if (w < 1 || w > MAX_WEBP_DIM || h < 1 || h > MAX_WEBP_DIM) return false;
    return validateVp8xSubChunks(buf, 8 + riffSize, w, h);
  }
  return false;
}

export function detectTileFormat(buf) {
  if (!Buffer.isBuffer(buf) || buf.length < MIN_WEBP_BYTES) return null;
  if (buf[0] === 0x89 && isValidPngBuffer(buf)) return 'png';
  if (buf[0] === 0x52 && isValidWebpBuffer(buf)) return 'webp';
  return null;
}

export function isValidTileBuffer(buf) {
  return detectTileFormat(buf) !== null;
}

export function detectWebpEncoder() {
  for (const [cmd, args] of [['cwebp', ['-version']], ['ffmpeg', ['-version']]]) {
    const res = spawnSync(cmd, args, { encoding: 'utf8', timeout: 5000, windowsHide: true });
    if (!res.error && res.status === 0) return cmd;
  }
  return null;
}

export function encodePngToWebp(pngBuf, encoder) {
  if (!isValidPngBuffer(pngBuf)) throw new Error('Refusing to encode invalid PNG buffer to WebP');
  if (encoder !== 'cwebp' && encoder !== 'ffmpeg') {
    throw new Error(`Unsupported WebP encoder: ${encoder}`);
  }
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'drivedeck-webp-'));
  const inPath = path.join(tmpDir, 'tile.png');
  const outPath = path.join(tmpDir, 'tile.webp');
  try {
    fs.writeFileSync(inPath, pngBuf, { flag: 'wx' });
    const args = encoder === 'cwebp'
      ? ['-quiet', '-q', String(WEBP_QUALITY), '-m', '4', inPath, '-o', outPath]
      : ['-y', '-v', 'error', '-i', inPath, '-c:v', 'libwebp', '-quality', String(WEBP_QUALITY), outPath];
    const res = spawnSync(encoder, args, { encoding: 'utf8', timeout: 15000, windowsHide: true });
    if (res.error || res.status !== 0) {
      throw new Error(`${encoder} failed (status=${res.status}): ${(res.stderr || res.error?.message || '').trim()}`);
    }
    const webpBuf = fs.readFileSync(outPath);
    if (!isValidWebpBuffer(webpBuf)) {
      throw new Error(`${encoder} produced invalid WebP buffer (${webpBuf.length} B)`);
    }
    return webpBuf;
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
}

export function parseRetryAfterMs(headerVal) {
  if (headerVal == null) return null;
  const raw = Array.isArray(headerVal) ? String(headerVal[0] ?? '') : String(headerVal);
  const trimmed = raw.trim();
  if (!/^\d+$/.test(trimmed) || /^0+$/.test(trimmed)) return null;
  const parsed = Number(trimmed);
  if (!Number.isFinite(parsed) || parsed > MAX_RETRY_AFTER_SEC) {
    return MAX_RETRY_AFTER_SEC * 1000;
  }
  const clampedSec = Math.max(MIN_RETRY_AFTER_SEC, Math.floor(parsed));
  return clampedSec * 1000;
}

function assertNotSymlink(targetPath) {
  let st = null;
  try {
    st = fs.lstatSync(targetPath);
  } catch (err) {
    if (err && err.code === 'ENOENT') return null;
    throw err;
  }
  if (st.isSymbolicLink()) {
    throw new Error(`Refusing to operate on symlink: ${targetPath}`);
  }
  return st;
}

export function assertNoSymlinkAncestors(targetDir, stopAt = null) {
  const resolved = path.resolve(targetDir);
  const stopResolved = stopAt != null ? path.resolve(stopAt) : path.parse(resolved).root;
  const chain = [];
  let cur = resolved;
  while (true) {
    chain.push(cur);
    if (cur === stopResolved) break;
    const parent = path.dirname(cur);
    if (parent === cur) break;
    cur = parent;
  }
  chain.reverse();
  const root = path.parse(resolved).root;
  for (const segment of chain) {
    if (segment === root) continue;
    if (stopAt != null && segment === stopResolved) continue;
    const st = assertNotSymlink(segment);
    if (st == null) break;
  }
}

function addBbox(tiles, z, latMin, lonMin, latMax, lonMax) {
  const nw = latLonToTile(latMax, lonMin, z);
  const se = latLonToTile(latMin, lonMax, z);
  for (let x = Math.min(nw.x, se.x); x <= Math.max(nw.x, se.x); x++) {
    for (let y = Math.min(nw.y, se.y); y <= Math.max(nw.y, se.y); y++) {
      tiles.set(`${z}/${x}/${y}`, { z, x, y });
    }
  }
}

function addPatch(tiles, z, lat, lon, radius) {
  const c = latLonToTile(lat, lon, z);
  const maxIdx = 2 ** z - 1;
  for (let dx = -radius; dx <= radius; dx++) {
    for (let dy = -radius; dy <= radius; dy++) {
      const x = c.x + dx;
      const y = c.y + dy;
      if (x >= 0 && x <= maxIdx && y >= 0 && y <= maxIdx) {
        tiles.set(`${z}/${x}/${y}`, { z, x, y });
      }
    }
  }
}

function addGrid(tiles, z, cx, cy, radius) {
  const maxIdx = 2 ** z - 1;
  for (let x = cx - radius; x <= cx + radius; x++) {
    for (let y = cy - radius; y <= cy + radius; y++) {
      if (x >= 0 && x <= maxIdx && y >= 0 && y <= maxIdx) {
        tiles.set(`${z}/${x}/${y}`, { z, x, y });
      }
    }
  }
}

export function buildTilePlan() {
  const tiles = new Map();

  // 1. Wide overview z6-z7 across Novosibirsk, Tomsk, Kemerovo Oblasts
  for (const z of [6, 7]) addBbox(tiles, z, 52.5, 75.5, 58.5, 89.5);

  // 2. Regional overview z8
  addBbox(tiles, 8, 53.0, 80.5, 57.5, 89.2);

  // 3. Tri-region & Kuzbass corridor z9
  addBbox(tiles, 9, 53.4, 82.0, 57.0, 88.8);

  // 4. R-255 Highway spine + Southern Kuzbass z10
  addBbox(tiles, 10, 54.85, 82.55, 56.65, 88.05);
  addBbox(tiles, 10, 53.65, 86.0, 54.85, 87.5);

  // 5. Continuous z11 along R-255, Tomsk spur & Kuzbass arterial spine (eliminates z11 gap!)
  const z11Anchors = [
    [55.0302, 82.9204, 1], // Novosibirsk
    [55.3100, 83.6100, 1], // Moshkovo / Oyash
    [55.6710, 84.3980, 1], // Bolotnoye
    [55.7220, 84.8880, 1], // Yurga (R-255 / Tomsk fork)
    [56.1200, 84.9100, 1], // Yurga -> Tomsk highway
    [56.4846, 84.9476, 1], // Tomsk
    [55.4800, 85.4000, 1], // Yurga -> Kemerovo
    [55.2760, 85.6190, 1], // Topki
    [55.3598, 86.1627, 1], // Kemerovo
    [55.7800, 86.1000, 1], // Kemerovo -> Anzhero-Sudzhensk
    [56.0820, 86.0280, 1], // Anzhero-Sudzhensk
    [56.1500, 86.9000, 1], // R-255 east
    [56.2150, 87.7460, 1], // Mariinsk
    [54.9800, 86.1400, 1], // Kemerovo -> Leninsk-Kuznetsky
    [54.6610, 86.1620, 1], // Leninsk-Kuznetsky
    [54.3500, 86.4500, 1], // Belovo / Gramoteino
    [54.0500, 86.8000, 1], // Prokopyevsk / Kiselevsk
    [53.7575, 87.1360, 1]  // Novokuznetsk
  ];
  for (const [lat, lon, r] of z11Anchors) addPatch(tiles, 11, lat, lon, r);

  // 6. Major cities z12-z14
  const majorCities = [
    { lat: 55.0302, lon: 82.9204, r12: 1, r13: 2, r14: 1 }, // Novosibirsk
    { lat: 56.4846, lon: 84.9476, r12: 1, r13: 2, r14: 1 }, // Tomsk
    { lat: 55.3598, lon: 86.1627, r12: 1, r13: 2, r14: 0 }, // Kemerovo (z14-16 detailed below)
    { lat: 53.7575, lon: 87.1360, r12: 1, r13: 1, r14: 1 }  // Novokuznetsk
  ];
  for (const c of majorCities) {
    addPatch(tiles, 12, c.lat, c.lon, c.r12);
    addPatch(tiles, 13, c.lat, c.lon, c.r13);
    if (c.r14 > 0) addPatch(tiles, 14, c.lat, c.lon, c.r14);
  }

  // 7. Highway nodes z12-z13
  const nodes = [
    [55.7220, 84.8880], // Yurga
    [55.6710, 84.3980], // Bolotnoye
    [55.2760, 85.6190], // Topki
    [56.0820, 86.0280], // Anzhero-Sudzhensk
    [56.2150, 87.7460], // Mariinsk
    [54.6610, 86.1620]  // Leninsk-Kuznetsky
  ];
  for (const [lat, lon] of nodes) {
    addPatch(tiles, 12, lat, lon, 1);
    addPatch(tiles, 13, lat, lon, 0);
  }

  // 8. Kemerovo urban core z14-z16 (east urban core + Kemerovo default center 55.354968, 86.087314)
  addGrid(tiles, 14, 12113, 5153, 3);
  addGrid(tiles, 15, 24226, 10307, 4);
  addGrid(tiles, 16, 48453, 20614, 4);

  // Ensure default Kemerovo downtown center (55.354968, 86.087314) has direct z14..z16 tiles + surroundings
  const KEMEROVO_CENTER_LAT = 55.354968;
  const KEMEROVO_CENTER_LON = 86.087314;
  addPatch(tiles, 14, KEMEROVO_CENTER_LAT, KEMEROVO_CENTER_LON, 2);
  addPatch(tiles, 15, KEMEROVO_CENTER_LAT, KEMEROVO_CENTER_LON, 3);
  addPatch(tiles, 16, KEMEROVO_CENTER_LAT, KEMEROVO_CENTER_LON, 3);

  return Array.from(tiles.values());
}

function readExistingTile(z, x, y, existingDbStmt, localCache, preferredFormat) {
  const tryReadDb = () => {
    if (!existingDbStmt) return null;
    try {
      const row = existingDbStmt.get(z, x, osmYToTmsY(y, z));
      if (row && row.tile_data) {
        const buf = Buffer.from(row.tile_data);
        if (isValidTileBuffer(buf)) return buf;
      }
    } catch {
      // Corrupt row or unreadable DB entry: skip cleanly
    }
    return null;
  };
  const tryReadCache = (exts) => {
    for (const root of [localCache]) {
      if (!root) continue;
      for (const ext of exts) {
        const p = path.join(root, `${z}`, `${x}`, `${y}.${ext}`);
        try {
          const st = fs.lstatSync(p);
          if (st.isSymbolicLink() || !st.isFile() || st.size <= 0 || st.size > MAX_PNG_BYTES) continue;
          const buf = fs.readFileSync(p);
          if (isValidTileBuffer(buf)) return buf;
        } catch {
          // Missing or unreadable cache tile: skip cleanly
        }
      }
    }
    return null;
  };

  if (preferredFormat === 'webp') {
    const dbTile = tryReadDb();
    if (dbTile && detectTileFormat(dbTile) === 'webp') return dbTile;
    const cachedWebp = tryReadCache(['webp']);
    if (cachedWebp) return cachedWebp;
    if (dbTile) return dbTile;
    return tryReadCache(['png']);
  }
  const cached = tryReadCache(['png', 'webp']);
  if (cached && detectTileFormat(cached) === preferredFormat) return cached;
  const dbTile = tryReadDb();
  if (dbTile && detectTileFormat(dbTile) === preferredFormat) return dbTile;
  return cached || dbTile;
}

function fetchUrl(url, z, x, y, httpsAgent) {
  return new Promise((resolve, reject) => {
    let settled = false;
    let totalTimer = null;

    const finishResolve = (val) => {
      if (settled) return;
      settled = true;
      if (totalTimer) clearTimeout(totalTimer);
      resolve(val);
    };
    const finishReject = (err) => {
      if (settled) return;
      settled = true;
      if (totalTimer) clearTimeout(totalTimer);
      reject(err);
    };

    const req = https.get(url, {
      agent: httpsAgent,
      family: 4,
      timeout: 7000,
      headers: {
        'User-Agent': USER_AGENT,
        'Accept': 'image/png,image/*;q=0.8'
      }
    }, (res) => {
      if (res.statusCode !== 200) {
        res.resume();
        const err = new Error(`HTTP ${res.statusCode} for ${z}/${x}/${y}`);
        err.statusCode = res.statusCode;
        if (res.statusCode === 429 || res.statusCode === 503) {
          err.retryAfterMs = parseRetryAfterMs(res.headers['retry-after']);
        }
        finishReject(err);
        return;
      }
      const contentType = res.headers['content-type'];
      if (contentType && !/^(?:image\/|application\/octet-stream\b)/i.test(String(contentType).trim())) {
        res.resume();
        finishReject(new Error(`Unexpected content-type '${contentType}' for ${z}/${x}/${y}`));
        return;
      }
      const chunks = [];
      let total = 0;
      res.on('data', (c) => {
        total += c.length;
        if (total > 512 * 1024) {
          const sizeErr = new Error(`Response exceeded 512 KB for ${z}/${x}/${y}`);
          req.destroy(sizeErr);
          finishReject(sizeErr);
          return;
        }
        chunks.push(c);
      });
      res.on('error', (err) => {
        finishReject(err);
      });
      res.on('close', () => {
        if (!settled && !res.complete) {
          finishReject(new Error(`Truncated HTTP response for ${z}/${x}/${y}`));
        }
      });
      res.on('end', () => {
        const buf = Buffer.concat(chunks);
        if (!isValidPngBuffer(buf)) {
          finishReject(new Error(`Rejected invalid/stub PNG (${buf.length} B) for ${z}/${x}/${y}`));
          return;
        }
        finishResolve(buf);
      });
    });

    totalTimer = setTimeout(() => {
      const deadlineErr = new Error(`Total request timeout (15s) for ${z}/${x}/${y}`);
      req.destroy(deadlineErr);
      finishReject(deadlineErr);
    }, 15000);
    if (typeof totalTimer.unref === 'function') {
      totalTimer.unref();
    }

    req.on('timeout', () => {
      const idleErr = new Error(`Socket timeout for ${z}/${x}/${y}`);
      req.destroy(idleErr);
      finishReject(idleErr);
    });
    req.on('error', (err) => {
      finishReject(err);
    });
  });
}

async function downloadTile(z, x, y, localCache, httpsAgent) {
  const urls = [
    `https://tile.openstreetmap.org/${z}/${x}/${y}.png`,
    `https://tile.openstreetmap.de/${z}/${x}/${y}.png`
  ];
  let lastErr = null;
  for (let attempt = 0; attempt < 3; attempt++) {
    for (const url of urls) {
      try {
        const buf = await fetchUrl(url, z, x, y, httpsAgent);
        const dir = path.join(localCache, `${z}`, `${x}`);
        const cacheStopAt = path.dirname(path.resolve(localCache));
        assertNoSymlinkAncestors(dir, cacheStopAt);
        fs.mkdirSync(dir, { recursive: true });
        assertNoSymlinkAncestors(dir, cacheStopAt);
        const target = path.join(dir, `${y}.png`);
        assertNotSymlink(target);
        const tmp = `${target}.${crypto.randomBytes(8).toString('hex')}.tmp`;
        let tmpCreated = false;
        try {
          fs.writeFileSync(tmp, buf, { flag: 'wx' });
          tmpCreated = true;
          assertNotSymlink(target);
          fs.renameSync(tmp, target);
          tmpCreated = false;
        } catch (ioErr) {
          if (tmpCreated) {
            try {
              const tmpSt = fs.lstatSync(tmp);
              if (!tmpSt.isSymbolicLink() && tmpSt.isFile()) fs.unlinkSync(tmp);
            } catch {
              // ignore cleanup failure
            }
          }
          throw ioErr;
        }
        return buf;
      } catch (e) {
        lastErr = e;
        if (e && (e.statusCode === 429 || e.statusCode === 503)) {
          const waitMs = Number.isFinite(e.retryAfterMs) ? e.retryAfterMs : 1500 * (attempt + 1);
          await sleep(waitMs);
        }
      }
    }
    await sleep(500 * (attempt + 1));
  }
  throw lastErr || new Error(`Failed to download ${z}/${x}/${y}`);
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

export function replaceFileSafely(srcPath, destPath) {
  assertNotSymlink(path.dirname(destPath));
  const srcSt = assertNotSymlink(srcPath);
  if (!srcSt || !srcSt.isFile()) {
    throw new Error(`Source path is not a regular file: ${srcPath}`);
  }
  const destSt = assertNotSymlink(destPath);
  if (!destSt) {
    fs.renameSync(srcPath, destPath);
    return;
  }
  if (!destSt.isFile()) {
    throw new Error(`Destination path is not a regular file: ${destPath}`);
  }
  const backupPath = `${destPath}.${crypto.randomBytes(8).toString('hex')}.bak`;
  assertNotSymlink(backupPath);
  fs.renameSync(destPath, backupPath);
  try {
    fs.renameSync(srcPath, destPath);
  } catch (renameErr) {
    try {
      fs.renameSync(backupPath, destPath);
    } catch {
      // Best-effort restore
    }
    throw renameErr;
  }
  try {
    const bakSt = fs.lstatSync(backupPath);
    if (!bakSt.isSymbolicLink() && bakSt.isFile()) fs.unlinkSync(backupPath);
  } catch {
    // Non-fatal backup cleanup failure
  }
}

function detectExistingDbFormat(existingDb) {
  if (!existingDb) return null;
  try {
    const meta = existingDb.prepare("SELECT value FROM metadata WHERE name='format' LIMIT 1").get();
    if (meta && typeof meta.value === 'string') {
      const f = meta.value.trim().toLowerCase();
      if (f === 'webp' || f === 'png') return f;
    }
  } catch { /* ignore */ }
  try {
    const row = existingDb.prepare('SELECT tile_data FROM tiles LIMIT 1').get();
    if (row && row.tile_data) return detectTileFormat(Buffer.from(row.tile_data));
  } catch { /* ignore */ }
  return null;
}

export function verifyArchive(mbtilesPath, plan) {
  assertNotSymlink(mbtilesPath);
  if (!fs.existsSync(mbtilesPath)) {
    console.error(`Verify failed: archive not found at ${mbtilesPath}`);
    process.exitCode = 1;
    return { verifyOnly: true, valid: false, planned: plan.length, webpCount: 0, pngCount: 0, missing: plan.length, invalid: 0 };
  }
  const db = new DatabaseSync(mbtilesPath, { readOnly: true });
  try {
    const stmt = db.prepare('SELECT tile_data FROM tiles WHERE zoom_level=? AND tile_column=? AND tile_row=? LIMIT 1');
    let webpCount = 0;
    let pngCount = 0;
    let missing = 0;
    let invalid = 0;
    for (const { z, x, y } of plan) {
      const row = stmt.get(z, x, osmYToTmsY(y, z));
      if (!row || !row.tile_data) {
        missing++;
        continue;
      }
      const fmt = detectTileFormat(Buffer.from(row.tile_data));
      if (fmt === 'webp') webpCount++;
      else if (fmt === 'png') pngCount++;
      else invalid++;
    }
    const valid = missing === 0 && invalid === 0;
    console.log(`Verified ${mbtilesPath}: valid=${valid} (webp=${webpCount}, png=${pngCount}, missing=${missing}, invalid=${invalid}, planned=${plan.length})`);
    if (!valid) process.exitCode = 1;
    return { verifyOnly: true, valid, planned: plan.length, webpCount, pngCount, missing, invalid };
  } finally {
    try { db.close(); } catch { /* ignore */ }
  }
}

export async function main(argv = process.argv.slice(2), options = {}) {
  const cli = parseCliArgs(argv);
  const plan = Array.isArray(options.plan) ? options.plan : buildTilePlan();
  const downloader = typeof options.downloadTile === 'function' ? options.downloadTile : downloadTile;
  const probeEncoder = typeof options.detectWebpEncoder === 'function' ? options.detectWebpEncoder : detectWebpEncoder;
  const webpEncoderFn = typeof options.encodePngToWebp === 'function' ? options.encodePngToWebp : encodePngToWebp;
  const delayMs = Number.isFinite(options.delayMs) ? options.delayMs : 160;
  const failDelayMs = Number.isFinite(options.failDelayMs) ? options.failDelayMs : 300;

  const byZoom = {};
  for (const t of plan) byZoom[t.z] = (byZoom[t.z] || 0) + 1;

  console.log(`Siberia MBTiles plan: ${plan.length} tiles across z6..z16`);
  console.log('Breakdown by zoom:', byZoom);
  if (cli.dryRun) return { dryRun: true, planned: plan.length };
  if (cli.verifyOnly) return verifyArchive(cli.outputMbtiles, plan);

  const outDir = path.dirname(cli.outputMbtiles);
  assertNoSymlinkAncestors(outDir);
  fs.mkdirSync(outDir, { recursive: true });
  assertNoSymlinkAncestors(outDir);
  assertNotSymlink(cli.outputMbtiles);
  const tmpDbPath = `${cli.outputMbtiles}.${crypto.randomBytes(8).toString('hex')}.tmp`;
  fs.writeFileSync(tmpDbPath, Buffer.alloc(0), { flag: 'wx' });

  const httpsAgent = new https.Agent({ keepAlive: true, family: 4 });
  let db = null;
  let existingDb = null;
  let existingDbStmt = null;
  let txOpen = false;

  try {
    db = new DatabaseSync(tmpDbPath);
    db.exec(`
      PRAGMA synchronous = OFF;
      PRAGMA journal_mode = MEMORY;
      CREATE TABLE metadata (name TEXT PRIMARY KEY, value TEXT);
      CREATE TABLE tiles (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_data BLOB);
      CREATE UNIQUE INDEX tile_index ON tiles (zoom_level, tile_column, tile_row);
    `);

    const insertMeta = db.prepare('INSERT OR REPLACE INTO metadata (name, value) VALUES (?, ?)');
    const metaRows = [
      ['name', 'DriveDeck OS Siberia Base'],
      ['type', 'baselayer'],
      ['version', '3.0'],
      ['description', 'Kemerovo, Tomsk, Novosibirsk & R-255 corridor z6-z16'],
      ['bounds', '75.5,52.5,89.5,58.5'],
      ['minzoom', '6'],
      ['maxzoom', '16']
    ];
    for (const [k, v] of metaRows) insertMeta.run(k, v);

    const insertTile = db.prepare(
      'INSERT OR REPLACE INTO tiles (zoom_level, tile_column, tile_row, tile_data) VALUES (?, ?, ?, ?)'
    );

    if (fs.existsSync(cli.outputMbtiles)) {
      try {
        existingDb = new DatabaseSync(cli.outputMbtiles, { readOnly: true });
        existingDbStmt = existingDb.prepare(
          'SELECT tile_data FROM tiles WHERE zoom_level=? AND tile_column=? AND tile_row=? LIMIT 1'
        );
      } catch {
        if (existingDb) {
          try { existingDb.close(); } catch { /* ignore */ }
        }
        existingDb = null;
        existingDbStmt = null;
      }
    }

    const existingFormat = detectExistingDbFormat(existingDb);
    const targetFormat = cli.format ?? existingFormat ?? 'png';
    let encoderResolved = false;
    let activeWebpEncoder = null;
    const ensureWebpEncoder = () => {
      if (!encoderResolved) {
        encoderResolved = true;
        activeWebpEncoder = probeEncoder();
      }
      return activeWebpEncoder;
    };

    let reused = 0;
    let downloaded = 0;
    let failed = 0;
    let written = 0;
    let webpCount = 0;
    let pngCount = 0;

    db.exec('BEGIN TRANSACTION');
    txOpen = true;
    for (let i = 0; i < plan.length; i++) {
      const { z, x, y } = plan[i];
      let buf = readExistingTile(z, x, y, existingDbStmt, cli.localCache, targetFormat);
      let isReused = buf !== null;
      if (!buf) {
        try {
          buf = await downloader(z, x, y, cli.localCache, httpsAgent);
          if (!isValidTileBuffer(buf)) {
            throw new Error(`Downloaded tile failed validation for ${z}/${x}/${y}`);
          }
          downloaded++;
          if (downloaded <= 5 || downloaded % 20 === 0) {
            console.log(`[DL ${downloaded}] ${z}/${x}/${y} (${buf.length} B)`);
          }
          if (delayMs > 0) await sleep(delayMs);
        } catch (e) {
          buf = null;
          failed++;
          console.error(`[FAIL] ${z}/${x}/${y}: ${e && e.message ? e.message : String(e)}`);
          if (failDelayMs > 0) await sleep(failDelayMs);
        }
      }
      if (buf) {
        let tileFmt = detectTileFormat(buf);
        if (targetFormat === 'webp' && tileFmt === 'png') {
          const enc = ensureWebpEncoder();
          if (enc) {
            buf = webpEncoderFn(buf, enc);
            tileFmt = detectTileFormat(buf);
            if (tileFmt !== 'webp') throw new Error(`WebP encoder returned non-WebP buffer for ${z}/${x}/${y}`);
          } else if (!cli.allowMixed) {
            throw new Error(
              `Cannot convert PNG tile ${z}/${x}/${y} for WebP archive: neither 'cwebp' nor 'ffmpeg' was found on PATH. Install cwebp/ffmpeg, pass --allow-mixed, or use --verify-only.`
            );
          }
        } else if (targetFormat === 'png' && tileFmt === 'webp' && !cli.allowMixed) {
          throw new Error(
            `Refusing to mix existing WebP tile ${z}/${x}/${y} into --format png archive without --allow-mixed.`
          );
        }
        if (isReused) reused++;
        if (tileFmt === 'webp') webpCount++;
        else if (tileFmt === 'png') pngCount++;
        insertTile.run(z, x, osmYToTmsY(y, z), buf);
        written++;
      }
    }
    const effectiveFormat = webpCount > 0 && pngCount === 0
      ? 'webp'
      : (pngCount > 0 && webpCount === 0 ? 'png' : (webpCount > 0 && pngCount > 0 ? 'mixed' : targetFormat));
    insertMeta.run('format', effectiveFormat);
    insertMeta.run('tile_count', String(written));
    insertMeta.run('center', '86.0873,55.3550,10');
    db.exec('COMMIT');
    txOpen = false;
    db.exec('VACUUM');
    db.close();
    db = null;

    if (existingDb) {
      existingDb.close();
      existingDb = null;
    }

    if ((failed > 0 || written !== plan.length) && !cli.allowPartial) {
      console.error(
        `Refusing to replace ${cli.outputMbtiles}: incomplete tile set (written=${written}/${plan.length}, failed=${failed}). Pass --allow-partial to override.`
      );
      process.exitCode = 1;
      return { replaced: false, reused, downloaded, failed, written, planned: plan.length, format: effectiveFormat, webpCount, pngCount };
    }

    replaceFileSafely(tmpDbPath, cli.outputMbtiles);

    const stat = fs.statSync(cli.outputMbtiles);
    console.log(
      `Built ${cli.outputMbtiles}: ${(stat.size / 1048576).toFixed(2)} MiB | format=${effectiveFormat} (webp=${webpCount}, png=${pngCount}) | reused=${reused}, downloaded=${downloaded}, failed=${failed}, total=${written}`
    );
    if (failed > 0) process.exitCode = 1;
    return { replaced: true, reused, downloaded, failed, written, planned: plan.length, format: effectiveFormat, webpCount, pngCount };
  } finally {
    if (db) {
      if (txOpen) {
        try { db.exec('ROLLBACK'); } catch { /* ignore */ }
      }
      try { db.close(); } catch { /* ignore */ }
    }
    if (existingDb) {
      try { existingDb.close(); } catch { /* ignore */ }
    }
    httpsAgent.destroy();
    try {
      const tmpSt = fs.lstatSync(tmpDbPath);
      if (!tmpSt.isSymbolicLink() && tmpSt.isFile()) fs.unlinkSync(tmpDbPath);
    } catch { /* ignore */ }
  }
}

function isDirectEntrypoint() {
  if (!process.argv[1]) return false;
  const entryPath = path.resolve(process.argv[1]);
  const selfPath = path.resolve(__filename);
  if (process.platform === 'win32') {
    return entryPath.toLowerCase() === selfPath.toLowerCase();
  }
  return entryPath === selfPath;
}

if (isDirectEntrypoint()) {
  main().catch((err) => {
    console.error('Fatal:', err);
    process.exit(1);
  });
}
