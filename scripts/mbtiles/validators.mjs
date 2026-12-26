import { spawnSync } from 'node:child_process';
import crypto from 'node:crypto';

export const MAX_PNG_BYTES = 1024 * 1024; // Aligned with Kotlin TileValidation.MAX_PNG_BYTES (1 MiB)
export const MAX_TILE_BYTES = MAX_PNG_BYTES;
export const MAX_PNG_DIM = 1024;          // Aligned with Kotlin TileValidation.MAX_PNG_DIMENSION
export const MAX_WEBP_DIM = 512;          // Aligned with Kotlin TileValidation.MAX_WEBP_DIMENSION
export const MIN_VALID_PNG_BYTES = 67;
export const MIN_VALID_WEBP_BYTES = 26;   // RFC 9649 minimum even RIFF WebP length (>=26B)
export const MAX_ANMF_FRAMES = 256;
export const WEBP_QUALITY = 88;

const VALID_PNG_COLOR_TYPES = new Set([0, 2, 3, 4, 6]);
// BUG-020: Byte-size-only HTTP stub filtering (2049/6725/6987 B) is prohibited; align with Kotlin
// TileValidation.KNOWN_HTTP_STUB_SHA256 exact SHA-256 digest matching (empty default set).
export const KNOWN_HTTP_STUB_SHA256 = new Set();
const MBTILES_13_FORMATS = new Set(['pbf', 'jpg', 'png', 'webp']);
const IETF_MEDIA_TYPE_RE = /^(?:image|application)\/[a-z0-9][a-z0-9.+-]*$/i;

const PNG_CRC32_TABLE = (() => {
  const table = new Uint32Array(256);
  for (let i = 0; i < 256; i++) {
    let c = i;
    for (let k = 0; k < 8; k++) {
      c = (c & 1) ? (0xedb88320 ^ (c >>> 1)) : (c >>> 1);
    }
    table[i] = c >>> 0;
  }
  return table;
})();

function crc32Range(buf, start, end) {
  let c = 0xffffffff;
  for (let i = start; i < end; i++) {
    c = PNG_CRC32_TABLE[(c ^ buf[i]) & 0xff] ^ (c >>> 8);
  }
  return (c ^ 0xffffffff) >>> 0;
}

function readU32BE(buf, off) {
  return ((buf[off] << 24) | (buf[off + 1] << 16) | (buf[off + 2] << 8) | buf[off + 3]) >>> 0;
}

function readU32LE(buf, off) {
  return (buf[off] | (buf[off + 1] << 8) | (buf[off + 2] << 16) | (buf[off + 3] << 24)) >>> 0;
}

function readU16LE(buf, off) {
  return buf[off] | (buf[off + 1] << 8);
}

function matchesFourCc(buf, off, a, b, c, d) {
  return buf[off] === a && buf[off + 1] === b && buf[off + 2] === c && buf[off + 3] === d;
}

function matchesPngSignature(buf) {
  return (
    buf[0] === 0x89 && buf[1] === 0x50 && buf[2] === 0x4e && buf[3] === 0x47 &&
    buf[4] === 0x0d && buf[5] === 0x0a && buf[6] === 0x1a && buf[7] === 0x0a
  );
}

function isValidPngBitDepth(colorType, bitDepth) {
  if (colorType === 0) return bitDepth === 1 || bitDepth === 2 || bitDepth === 4 || bitDepth === 8 || bitDepth === 16;
  if (colorType === 3) return bitDepth === 1 || bitDepth === 2 || bitDepth === 4 || bitDepth === 8;
  if (colorType === 2 || colorType === 4 || colorType === 6) return bitDepth === 8 || bitDepth === 16;
  return false;
}

export function isValidMbtiles13Format(fmt) {
  if (typeof fmt !== 'string') return false;
  const f = fmt.trim().toLowerCase();
  if (!f || f === 'mixed') return false;
  return MBTILES_13_FORMATS.has(f) || IETF_MEDIA_TYPE_RE.test(f);
}

/**
 * Full ISO/IEC 15948 PNG validator aligned with Kotlin TileValidation:
 * - Separates online HTTP throttle-stub filtering (`rejectHttpStubs = true`) from offline validation (`false`).
 * - Verifies IEEE 802.3 CRC-32 on ALL critical chunks (IHDR, PLTE, IDAT, IEND).
 * - Enforces non-empty concatenated IDAT (>= 6 bytes min zlib stream), legal PLTE colorType & entry count,
 *   rejection of unknown critical chunks and lowercase reserved 3rd type bytes.
 */
export function isValidPngBuffer(buf, opts = {}) {
  const rejectHttpStubs = Boolean(opts && opts.rejectHttpStubs);
  const blockedStubSha256 = (opts && opts.blockedStubSha256 instanceof Set)
    ? opts.blockedStubSha256
    : KNOWN_HTTP_STUB_SHA256;
  if (!(buf instanceof Uint8Array) || buf.length < MIN_VALID_PNG_BYTES || buf.length > MAX_PNG_BYTES) return false;
  if (rejectHttpStubs && blockedStubSha256.size > 0) {
    const digest = crypto.createHash('sha256').update(buf).digest('hex');
    if (blockedStubSha256.has(digest)) return false;
  }
  if (!matchesPngSignature(buf)) return false;
  if (readU32BE(buf, 8) !== 13) return false;
  if (!matchesFourCc(buf, 12, 0x49, 0x48, 0x44, 0x52)) return false; // IHDR
  const width = readU32BE(buf, 16);
  const height = readU32BE(buf, 20);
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
  if (crc32Range(buf, 12, 29) !== readU32BE(buf, 29)) return false;

  let pos = 33;
  let idatCount = 0;
  let totalIdatBytes = 0;
  let sawPlte = false;
  let sawIdatEnded = false;
  const maxPlteBytesForIndexed = 3 * Math.min(256, 1 << bitDepth);

  while (pos + 12 <= buf.length) {
    const chunkLen = readU32BE(buf, pos);
    if (chunkLen > 0x7fffffff) return false;
    const nextPos = pos + 12 + chunkLen;
    if (nextPos > buf.length) return false;
    const tOff = pos + 4;
    for (let k = 0; k < 4; k++) {
      const b = buf[tOff + k];
      const isAsciiLetter = (b >= 0x41 && b <= 0x5a) || (b >= 0x61 && b <= 0x7a);
      if (!isAsciiLetter) return false;
    }
    // ISO/IEC 15948 §5.4: 3rd byte reserved bit MUST be 0 (uppercase ASCII letter)
    if (buf[tOff + 2] < 0x41 || buf[tOff + 2] > 0x5a) return false;

    const isCritical = buf[tOff] >= 0x41 && buf[tOff] <= 0x5a;
    const crcEnd = pos + 8 + chunkLen;

    if (matchesFourCc(buf, tOff, 0x49, 0x48, 0x44, 0x52)) { // duplicate IHDR
      return false;
    } else if (matchesFourCc(buf, tOff, 0x50, 0x4c, 0x54, 0x45)) { // PLTE
      if (colorType === 0 || colorType === 4) return false;
      if (sawPlte || idatCount > 0 || chunkLen === 0 || chunkLen % 3 !== 0 || chunkLen > 768) {
        return false;
      }
      if (colorType === 3 && chunkLen > maxPlteBytesForIndexed) return false;
      if (crc32Range(buf, tOff, crcEnd) !== readU32BE(buf, crcEnd)) return false;
      sawPlte = true;
    } else if (matchesFourCc(buf, tOff, 0x49, 0x44, 0x41, 0x54)) { // IDAT
      if (sawIdatEnded) return false;
      if (crc32Range(buf, tOff, crcEnd) !== readU32BE(buf, crcEnd)) return false;
      idatCount++;
      totalIdatBytes += chunkLen;
    } else if (matchesFourCc(buf, tOff, 0x49, 0x45, 0x4e, 0x44)) { // IEND must be last
      return (
        chunkLen === 0 &&
        readU32BE(buf, pos + 8) === 0xae426082 &&
        nextPos === buf.length &&
        idatCount >= 1 &&
        totalIdatBytes >= 6 &&
        (colorType !== 3 || sawPlte)
      );
    } else {
      if (isCritical) return false; // Unknown critical chunk (e.g. CgBI, XXXX)
      if (idatCount > 0) sawIdatEnded = true;
    }
    pos = nextPos;
  }
  return false;
}

function parseVp8LossyDims(buf, payloadOff, chunkSize) {
  // RFC 9649 / RFC 6386: require non-header payload (chunkSize > 10) and first_part_size > 0
  if (payloadOff < 0 || chunkSize <= 10 || payloadOff + chunkSize > buf.length) return null;
  const frameTag = buf[payloadOff] | (buf[payloadOff + 1] << 8) | (buf[payloadOff + 2] << 16);
  if ((frameTag & 1) !== 0 || ((frameTag >>> 1) & 7) > 3) return null;
  if (((frameTag >>> 4) & 1) !== 1) return null; // show_frame must be 1
  const firstPartSize = frameTag >>> 5;
  if (firstPartSize <= 0 || 10 + firstPartSize > chunkSize) return null;
  if (buf[payloadOff + 3] !== 0x9d || buf[payloadOff + 4] !== 0x01 || buf[payloadOff + 5] !== 0x2a) return null;
  const w = readU16LE(buf, payloadOff + 6) & 0x3fff;
  const h = readU16LE(buf, payloadOff + 8) & 0x3fff;
  if (w < 1 || w > MAX_WEBP_DIM || h < 1 || h > MAX_WEBP_DIM) return null;
  return { w, h };
}

function parseVp8lDims(buf, payloadOff, chunkSize) {
  // RFC 9649 §2.7: require non-header lossless bitstream payload (chunkSize > 5)
  if (payloadOff < 0 || chunkSize <= 5 || payloadOff + chunkSize > buf.length || buf[payloadOff] !== 0x2f) return null;
  const bits = readU32LE(buf, payloadOff + 1);
  if (((bits >>> 29) & 7) !== 0) return null;
  const w = (bits & 0x3fff) + 1;
  const h = ((bits >>> 14) & 0x3fff) + 1;
  if (w < 1 || w > MAX_WEBP_DIM || h < 1 || h > MAX_WEBP_DIM) return null;
  return { w, h };
}

function validateAnmfChunk(buf, payloadOff, subSize, canvasW, canvasH, hasAlphaFlag) {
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
  let alphChunks = 0;
  while (innerPos + 8 <= anmfEnd) {
    const innerSize = readU32LE(buf, innerPos + 4);
    const innerPad = innerSize & 1;
    if (innerPos + 8 + innerSize + innerPad > anmfEnd) return false;
    if (innerPad === 1 && buf[innerPos + 8 + innerSize] !== 0) return false;
    const innerPayloadOff = innerPos + 8;
    if (matchesFourCc(buf, innerPos, 0x41, 0x4c, 0x50, 0x48)) { // "ALPH"
      if (!hasAlphaFlag || innerSize < 1 || alphChunks > 0 || imageChunks > 0) return false;
      alphChunks++;
    } else if (matchesFourCc(buf, innerPos, 0x56, 0x50, 0x38, 0x20)) { // "VP8 "
      const dims = parseVp8LossyDims(buf, innerPayloadOff, innerSize);
      if (!dims || dims.w !== frameW || dims.h !== frameH) return false;
      imageChunks++;
    } else if (matchesFourCc(buf, innerPos, 0x56, 0x50, 0x38, 0x4c)) { // "VP8L"
      if (alphChunks > 0) return false; // ALPH is forbidden with VP8L
      const dims = parseVp8lDims(buf, innerPayloadOff, innerSize);
      if (!dims || dims.w !== frameW || dims.h !== frameH) return false;
      imageChunks++;
    } else if (
      matchesFourCc(buf, innerPos, 0x41, 0x4e, 0x49, 0x4d) || // nested "ANIM"
      matchesFourCc(buf, innerPos, 0x41, 0x4e, 0x4d, 0x46) || // nested "ANMF"
      matchesFourCc(buf, innerPos, 0x56, 0x50, 0x38, 0x58)    // nested "VP8X"
    ) {
      return false;
    }
    innerPos += 8 + innerSize + innerPad;
  }
  return imageChunks === 1 && innerPos === anmfEnd;
}

function validateVp8xSubChunks(buf, riffEnd, canvasW, canvasH, isAnimated, hasAlphaFlag) {
  let pos = 30;
  let staticImageChunks = 0;
  let animChunks = 0;
  let anmfChunks = 0;
  let alphChunks = 0;
  while (pos + 8 <= riffEnd) {
    const subSize = readU32LE(buf, pos + 4);
    const pad = subSize & 1;
    if (pos + 8 + subSize + pad > riffEnd) return false;
    if (pad === 1 && buf[pos + 8 + subSize] !== 0) return false;
    const payloadOff = pos + 8;
    if (matchesFourCc(buf, pos, 0x41, 0x4c, 0x50, 0x48)) { // "ALPH"
      if (isAnimated || !hasAlphaFlag || subSize < 1 || alphChunks > 0 || staticImageChunks > 0) return false;
      alphChunks++;
    } else if (matchesFourCc(buf, pos, 0x56, 0x50, 0x38, 0x20)) { // "VP8 "
      if (isAnimated) return false;
      const dims = parseVp8LossyDims(buf, payloadOff, subSize);
      if (!dims || dims.w !== canvasW || dims.h !== canvasH) return false;
      staticImageChunks++;
    } else if (matchesFourCc(buf, pos, 0x56, 0x50, 0x38, 0x4c)) { // "VP8L"
      if (isAnimated || alphChunks > 0) return false;
      const dims = parseVp8lDims(buf, payloadOff, subSize);
      if (!dims || dims.w !== canvasW || dims.h !== canvasH) return false;
      staticImageChunks++;
    } else if (matchesFourCc(buf, pos, 0x41, 0x4e, 0x49, 0x4d)) { // "ANIM"
      if (!isAnimated || subSize !== 6 || animChunks > 0 || anmfChunks > 0) return false;
      animChunks++;
    } else if (matchesFourCc(buf, pos, 0x41, 0x4e, 0x4d, 0x46)) { // "ANMF"
      if (!isAnimated || animChunks !== 1 || anmfChunks >= MAX_ANMF_FRAMES) return false;
      if (!validateAnmfChunk(buf, payloadOff, subSize, canvasW, canvasH, hasAlphaFlag)) return false;
      anmfChunks++;
    } else if (matchesFourCc(buf, pos, 0x56, 0x50, 0x38, 0x58)) { // duplicate "VP8X"
      return false;
    }
    pos += 8 + subSize + pad;
  }
  if (pos !== riffEnd) return false;
  return isAnimated ? (animChunks === 1 && anmfChunks >= 1) : (staticImageChunks === 1);
}

export function isValidWebpBuffer(buf) {
  if (!(buf instanceof Uint8Array) || buf.length < MIN_VALID_WEBP_BYTES || buf.length > MAX_TILE_BYTES) return false;
  if (!matchesFourCc(buf, 0, 0x52, 0x49, 0x46, 0x46) || !matchesFourCc(buf, 8, 0x57, 0x45, 0x42, 0x50)) return false;
  const riffSize = readU32LE(buf, 4);
  if (riffSize < 12 || riffSize + 8 !== buf.length) return false;
  if (buf[12] !== 0x56 || buf[13] !== 0x50 || buf[14] !== 0x38) return false; // "VP8"
  const chunkSize = readU32LE(buf, 16);
  const chunkPad = chunkSize & 1;
  if (12 + chunkSize + chunkPad > riffSize) return false;
  const tag = buf[15];
  if (tag === 0x20) { // "VP8 " lossy
    if (12 + chunkSize + chunkPad !== riffSize) return false;
    if (chunkPad === 1 && buf[20 + chunkSize] !== 0) return false;
    return parseVp8LossyDims(buf, 20, chunkSize) !== null;
  }
  if (tag === 0x4c) { // "VP8L" lossless
    if (12 + chunkSize + chunkPad !== riffSize) return false;
    if (chunkPad === 1 && buf[20 + chunkSize] !== 0) return false;
    return parseVp8lDims(buf, 20, chunkSize) !== null;
  }
  if (tag === 0x58) { // "VP8X" extended
    if (buf.length < 30 || chunkSize !== 10) return false;
    const isAnimated = (buf[20] & 0x02) !== 0;
    const hasAlphaFlag = (buf[20] & 0x10) !== 0;
    const w = (buf[24] | (buf[25] << 8) | (buf[26] << 16)) + 1;
    const h = (buf[27] | (buf[28] << 8) | (buf[29] << 16)) + 1;
    if (w < 1 || w > MAX_WEBP_DIM || h < 1 || h > MAX_WEBP_DIM || w * h > 0xffffffff) return false;
    return validateVp8xSubChunks(buf, 8 + riffSize, w, h, isAnimated, hasAlphaFlag);
  }
  return false;
}

export function detectTileFormat(buf, opts = {}) {
  if (!(buf instanceof Uint8Array) || buf.length < MIN_VALID_WEBP_BYTES) return null;
  if (buf[0] === 0x89 && isValidPngBuffer(buf, opts)) return 'png';
  if (buf[0] === 0x52 && isValidWebpBuffer(buf)) return 'webp';
  return null;
}

export function isValidTileBuffer(buf, opts = {}) {
  return detectTileFormat(buf, opts) !== null;
}

export function detectWebpEncoder() {
  for (const [cmd, args] of [['cwebp', ['-version']], ['ffmpeg', ['-version']]]) {
    const res = spawnSync(cmd, args, { encoding: 'utf8', timeout: 5000, windowsHide: true });
    if (!res.error && res.status === 0) return cmd;
  }
  return null;
}

export function encodePngToWebp(pngBuf, encoder, opts = {}) {
  if (!isValidPngBuffer(pngBuf)) throw new Error('Refusing to encode invalid PNG buffer to WebP');
  if (encoder !== 'cwebp' && encoder !== 'ffmpeg') {
    throw new Error(`Unsupported WebP encoder: ${encoder}`);
  }
  const runSpawn = typeof opts?.spawnSync === 'function' ? opts.spawnSync : spawnSync;
  const args = encoder === 'cwebp'
    ? ['-quiet', '-q', String(WEBP_QUALITY), '-m', '4', '-o', '-', '--', '-']
    : ['-v', 'error', '-f', 'png_pipe', '-i', 'pipe:0', '-c:v', 'libwebp', '-quality', String(WEBP_QUALITY), '-f', 'webp', 'pipe:1'];
  const res = runSpawn(encoder, args, {
    input: pngBuf,
    timeout: 15000,
    windowsHide: true,
    maxBuffer: MAX_TILE_BYTES * 2
  });
  if (res.error || res.status !== 0) {
    const stderrText = Buffer.isBuffer(res.stderr) ? res.stderr.toString('utf8') : String(res.stderr || '');
    throw new Error(`${encoder} failed (status=${res.status}): ${(stderrText || res.error?.message || '').trim()}`);
  }
  const webpBuf = Buffer.isBuffer(res.stdout) ? res.stdout : Buffer.from(res.stdout || '');
  if (!isValidWebpBuffer(webpBuf)) {
    throw new Error(`${encoder} produced invalid WebP buffer (${webpBuf.length} B)`);
  }
  return webpBuf;
}
