/**
 * build_siberia_mbtiles.mjs
 * Reproducible Western Siberia offline map builder for DriveDeck OS 3.0.
 *
 * Covers Kemerovo, Tomsk, Novosibirsk regions + R-255 & Southern Kuzbass highways
 * across continuous zooms z6..z16 (including z11 corridor + z14..z16 Kemerovo detail),
 * and packs all verified WebP/PNG tiles into a single MBTiles 1.3 SQLite database using Node's node:sqlite.
 *
 * Tile provenance & OSMF Tile Usage Policy compliance (LEGAL-002):
 *   Bulk scraping from OSMF public tile servers is prohibited by
 *   https://operations.osmfoundation.org/policies/tiles/ and is actively rejected by this script.
 *   To generate or redistribute siberia_base.mbtiles, either:
 *     1) Render tiles locally from a regional OpenStreetMap .osm.pbf extract (e.g. Geofabrik
 *        Siberian Federal District PBF via Tilemaker / Mapnik / switch2osm) into --cache, OR
 *     2) Pass a self-hosted / licensed raster tile endpoint via --tile-url (or DRIVEDECK_TILE_URL)
 *        and retain "© OpenStreetMap contributors (ODbL)" attribution.
 *
 * Usage:
 *   node scripts/build_siberia_mbtiles.mjs [--help|-h] [--dry-run] [--verify-only]
 *     [--format webp|png] [--allow-mixed] [--allow-partial]
 *     [--tile-url <https://host/{z}/{x}/{y}.png>] [--user-agent <ua>]
 *     [--out <file.mbtiles>] [--cache <dir>]
 */
import { spawnSync } from 'node:child_process';
import crypto from 'node:crypto';
import fs from 'node:fs';
import http from 'node:http';
import https from 'node:https';
import os from 'node:os';
import path from 'node:path';
import tls from 'node:tls';
import { fileURLToPath } from 'node:url';
import { DatabaseSync } from 'node:sqlite';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const PROJ_ROOT = path.resolve(__dirname, '..');

const DEFAULT_OUTPUT_MBTILES = path.resolve(
  PROJ_ROOT,
  'app/src/main/assets/map/siberia_base.mbtiles'
);
const DEFAULT_LOCAL_CACHE = path.join(os.tmpdir(), 'drivedeck-tile-cache');

const MAX_MERCATOR_LAT = 85.05112878;
const MAX_PNG_BYTES = 512 * 1024;
const MAX_PNG_DIM = 512;
const MAX_WEBP_DIM = 512;
const MIN_WEBP_BYTES = 25;
const WEBP_QUALITY = 88;
const VALID_PNG_COLOR_TYPES = new Set([0, 2, 3, 4, 6]);
const MIN_RETRY_AFTER_SEC = 5;
const MAX_RETRY_AFTER_SEC = 300;
const USER_AGENT = 'DriveDeckOS/3.0.4 (+https://github.com/pavelcanton/drivedeck-os)';
const OSM_ATTRIBUTION = '© OpenStreetMap contributors (ODbL)';
const WIN_RESERVED_DEVICE_RE = /^(?:CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(?:\..*)?$/i;
const FORBIDDEN_OSMF_HOST_RE = /^(?:[^.]+\.)*tile\.(?:openstreetmap\.(?:org|de)|osm\.org)$/i;
const MBTILES_13_FORMATS = new Set(['pbf', 'jpg', 'png', 'webp']);
const IETF_MEDIA_TYPE_RE = /^(?:image|application)\/[a-z0-9][a-z0-9.+-]*$/i;
const TILE_KEY_X_MUL = 4194304;          // 2^22 (max zoom 22 tile axis)
const TILE_KEY_Z_MUL = 17592186044416;   // 2^44 (fits safely under Number.MAX_SAFE_INTEGER)

export function formatCliUsage() {
  return [
    'DriveDeck OS Siberia MBTiles 1.3 Builder',
    '',
    'Usage:',
    '  node scripts/build_siberia_mbtiles.mjs [options]',
    '',
    'Options:',
    '  -h, --help                 Show this help text and exit 0',
    '  --doctor                   Inspect environment, WebP encoder, archive health & pyramid continuity',
    '  --dry-run                  Print tile plan breakdown without writing or fetching',
    '  --verify-only              Verify SQLite integrity, schema allowlist, metadata & tiles',
    '  --format <webp|png>        Target or expected tile format (default: existing DB or png)',
    '  --allow-mixed              Permit mixed WebP/PNG tiles (metadata format stays valid 1.3 token)',
    '  --allow-partial            Write archive even if some tiles fail to download or encode',
    '  --tile-url <template>      Compliant self-hosted/licensed tile URL with {z}/{x}/{y}',
    '                             (or set DRIVEDECK_TILE_URL; OSMF public tile hosts are blocked)',
    '  --user-agent <string>      Custom versioned contact User-Agent header',
    `  --out <file.mbtiles>       Output/verify archive path (default: ${DEFAULT_OUTPUT_MBTILES})`,
    `  --cache <dir>              Out-of-repo tile cache dir (default: ${DEFAULT_LOCAL_CACHE})`,
    '',
    'Environment:',
    '  HTTP_PROXY / HTTPS_PROXY / NO_PROXY   Standard proxy settings (fail-closed if unreachable)',
    '  DRIVEDECK_TILE_URL                    Default compliant tile URL template',
    '  DRIVEDECK_TILE_USER_AGENT             Default User-Agent header',
    ''
  ].join('\n');
}

export function assertNotWindowsReservedPath(rawPath, flagName = 'path') {
  if (typeof rawPath !== 'string' || rawPath.trim() === '') {
    throw new Error(`Missing or invalid path value after ${flagName}`);
  }
  if (/^\\\\[.?]\\/.test(rawPath) || /^\/\/[.?]\//.test(rawPath)) {
    throw new Error(`Refusing Windows device namespace path for ${flagName}: ${rawPath}`);
  }
  const segments = rawPath.split(/[\\/]+/);
  for (const seg of segments) {
    if (!seg) continue;
    const stripped = seg.replace(/[. ]+$/, '');
    if (WIN_RESERVED_DEVICE_RE.test(seg) || WIN_RESERVED_DEVICE_RE.test(stripped)) {
      throw new Error(`Refusing Windows reserved device name '${seg}' in ${flagName}: ${rawPath}`);
    }
  }
}

export function validateTileUrlTemplate(template) {
  if (typeof template !== 'string' || template.trim() === '') {
    throw new Error('Missing or empty tile URL template for --tile-url');
  }
  const trimmed = template.trim();
  if (!trimmed.includes('{z}') || !trimmed.includes('{x}') || !trimmed.includes('{y}')) {
    throw new Error(`--tile-url must include {z}, {x}, and {y} placeholders (got: ${trimmed})`);
  }
  const sample = trimmed.replaceAll('{z}', '6').replaceAll('{x}', '45').replaceAll('{y}', '20');
  let parsed;
  try {
    parsed = new URL(sample);
  } catch {
    throw new Error(`Invalid URL in --tile-url: ${trimmed}`);
  }
  if (parsed.protocol !== 'https:' && parsed.protocol !== 'http:') {
    throw new Error(`--tile-url must use https:// or http:// (got: ${parsed.protocol})`);
  }
  const host = parsed.hostname.toLowerCase().replace(/\.$/, '');
  if (FORBIDDEN_OSMF_HOST_RE.test(host)) {
    throw new Error(
      `Refusing bulk download from OSMF public tile server '${host}' per OSMF Tile Usage Policy (https://operations.osmfoundation.org/policies/tiles/). Use a self-hosted PBF-rendered or compliant tile server via --tile-url, or supply local tiles via --cache.`
    );
  }
  return trimmed;
}

export function isValidMbtiles13Format(fmt) {
  if (typeof fmt !== 'string') return false;
  const f = fmt.trim().toLowerCase();
  if (!f || f === 'mixed') return false;
  return MBTILES_13_FORMATS.has(f) || IETF_MEDIA_TYPE_RE.test(f);
}

export function resolveProxyForUrl(targetUrl, env = process.env) {
  const target = new URL(targetUrl);
  const host = target.hostname.toLowerCase();
  const port = target.port || (target.protocol === 'https:' ? '443' : '80');
  const noProxyRaw = String(env.NO_PROXY ?? env.no_proxy ?? '').trim();
  if (noProxyRaw !== '') {
    for (const part of noProxyRaw.split(',')) {
      const rule = part.trim().toLowerCase();
      if (!rule) continue;
      if (rule === '*') return null;
      let ruleHost = rule;
      let rulePort = '';
      if (rule.startsWith('[')) {
        const closeIdx = rule.indexOf(']');
        if (closeIdx > 0) {
          ruleHost = rule.slice(1, closeIdx);
          if (rule[closeIdx + 1] === ':') rulePort = rule.slice(closeIdx + 2);
        }
      } else {
        const colonIdx = rule.lastIndexOf(':');
        if (colonIdx > 0 && /^\d+$/.test(rule.slice(colonIdx + 1))) {
          ruleHost = rule.slice(0, colonIdx);
          rulePort = rule.slice(colonIdx + 1);
        }
      }
      if (rulePort && rulePort !== port) continue;
      if (ruleHost.startsWith('.')) {
        const bare = ruleHost.slice(1);
        if (host === bare || host.endsWith(ruleHost)) return null;
      } else if (host === ruleHost || host.endsWith(`.${ruleHost}`)) {
        return null;
      }
    }
  }
  const rawProxy = target.protocol === 'https:'
    ? (env.HTTPS_PROXY || env.https_proxy || env.HTTP_PROXY || env.http_proxy || '')
    : (env.HTTP_PROXY || env.http_proxy || '');
  const trimmed = String(rawProxy).trim();
  if (!trimmed) return null;
  let parsedProxy;
  try {
    parsedProxy = new URL(trimmed);
  } catch {
    throw new Error(`Invalid proxy URL configured in HTTP_PROXY/HTTPS_PROXY: '${trimmed}'`);
  }
  if (parsedProxy.protocol !== 'http:' && parsedProxy.protocol !== 'https:') {
    throw new Error(`Unsupported proxy protocol '${parsedProxy.protocol}' in '${trimmed}'`);
  }
  return trimmed;
}

export function parseCliArgs(argv) {
  if (!Array.isArray(argv)) {
    throw new TypeError('argv must be an array of CLI arguments');
  }
  let help = false;
  let doctor = false;
  let dryRun = false;
  let verifyOnly = false;
  let allowPartial = false;
  let allowMixed = false;
  let format = null;
  let outputMbtiles = DEFAULT_OUTPUT_MBTILES;
  let localCache = DEFAULT_LOCAL_CACHE;
  let tileUrl = null;
  let userAgent = (process.env.DRIVEDECK_TILE_USER_AGENT || '').trim() || USER_AGENT;

  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg === '--help' || arg === '-h') {
      help = true;
    } else if (arg === '--doctor') {
      doctor = true;
    } else if (arg === '--dry-run') {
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
      assertNotWindowsReservedPath(next, '--out');
      outputMbtiles = path.resolve(next);
      i++;
    } else if (arg === '--cache') {
      const next = argv[i + 1];
      if (!next || next.trim() === '' || next.startsWith('-')) {
        throw new Error(`Missing or invalid directory value after --cache (got: ${next ?? '<none>'})`);
      }
      assertNotWindowsReservedPath(next, '--cache');
      localCache = path.resolve(next);
      i++;
    } else if (arg === '--tile-url') {
      const next = argv[i + 1];
      if (!next || next.trim() === '' || next.startsWith('-')) {
        throw new Error(`Missing or invalid URL template after --tile-url (got: ${next ?? '<none>'})`);
      }
      tileUrl = validateTileUrlTemplate(next);
      i++;
    } else if (arg === '--user-agent') {
      const next = argv[i + 1];
      if (!next || next.trim() === '' || next.startsWith('-')) {
        throw new Error(`Missing or invalid value after --user-agent (got: ${next ?? '<none>'})`);
      }
      if (/[\r\n\x00]/.test(next)) {
        throw new Error('Disallowed control characters in --user-agent');
      }
      userAgent = next.trim();
      i++;
    } else {
      throw new Error(`Unknown CLI argument: ${arg} (run with --help for usage)`);
    }
  }

  if (verifyOnly && dryRun) {
    throw new Error('Cannot combine --verify-only and --dry-run (mutually exclusive options)');
  }
  if (!tileUrl && process.env.DRIVEDECK_TILE_URL && process.env.DRIVEDECK_TILE_URL.trim() !== '') {
    tileUrl = validateTileUrlTemplate(process.env.DRIVEDECK_TILE_URL);
  }

  return { help, doctor, dryRun, verifyOnly, allowPartial, allowMixed, format, outputMbtiles, localCache, tileUrl, userAgent };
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
  const n = 2 ** zoom;
  if (!Number.isInteger(y) || y < 0 || y >= n) {
    throw new RangeError(`y must be an integer in [0, ${n - 1}] for zoom ${zoom}, got ${y}`);
  }
  return n - 1 - y;
}

export function computeTilePlanBounds(tiles) {
  if (!Array.isArray(tiles) || tiles.length === 0) {
    return '73.1250,52.4828,90.0000,58.8137';
  }
  let minLon = Infinity;
  let minLat = Infinity;
  let maxLon = -Infinity;
  let maxLat = -Infinity;
  for (const { z, x, y } of tiles) {
    const n = 2 ** z;
    const w = (x / n) * 360 - 180;
    const e = ((x + 1) / n) * 360 - 180;
    const s = (Math.atan(Math.sinh(Math.PI * (1 - (2 * (y + 1)) / n))) * 180) / Math.PI;
    const north = (Math.atan(Math.sinh(Math.PI * (1 - (2 * y) / n))) * 180) / Math.PI;
    if (w < minLon) minLon = w;
    if (e > maxLon) maxLon = e;
    if (s < minLat) minLat = s;
    if (north > maxLat) maxLat = north;
  }
  return `${minLon.toFixed(4)},${minLat.toFixed(4)},${maxLon.toFixed(4)},${maxLat.toFixed(4)}`;
}

function isValidPngBitDepth(colorType, bitDepth) {
  if (colorType === 0) return bitDepth === 1 || bitDepth === 2 || bitDepth === 4 || bitDepth === 8 || bitDepth === 16;
  if (colorType === 3) return bitDepth === 1 || bitDepth === 2 || bitDepth === 4 || bitDepth === 8;
  if (colorType === 2 || colorType === 4 || colorType === 6) return bitDepth === 8 || bitDepth === 16;
  return false;
}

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

function matchesPngSignature(buf) {
  return (
    buf[0] === 0x89 && buf[1] === 0x50 && buf[2] === 0x4e && buf[3] === 0x47 &&
    buf[4] === 0x0d && buf[5] === 0x0a && buf[6] === 0x1a && buf[7] === 0x0a
  );
}

function packTileKey(z, x, tmsY) {
  return z * TILE_KEY_Z_MUL + x * TILE_KEY_X_MUL + tmsY;
}

export function isValidPngBuffer(buf) {
  if (!(buf instanceof Uint8Array) || buf.length < 67 || buf.length > MAX_PNG_BYTES) return false;
  // Reject known OSM / Carto rate-limit or hotlink block placeholder sizes (aligned with TileValidation.kt)
  if (buf.length === 6987 || buf.length === 6725 || buf.length === 2049) return false;
  if (!matchesPngSignature(buf)) return false;
  if (readU32BE(buf, 8) !== 13) return false;
  if (!matchesFourCc(buf, 12, 0x49, 0x48, 0x44, 0x52)) return false;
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
  // Enforce IEEE 802.3 CRC-32 over IHDR type + 13-byte payload (bytes 12..28)
  if (crc32Range(buf, 12, 29) !== readU32BE(buf, 29)) return false;

  // Walk PNG chunks from offset 33 enforcing >=1 contiguous IDAT, PLTE for indexed colorType=3, and trailing IEND
  let pos = 33;
  let idatCount = 0;
  let sawPlte = false;
  let sawIdatEnded = false;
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
    if (matchesFourCc(buf, tOff, 0x49, 0x48, 0x44, 0x52)) { // duplicate IHDR
      return false;
    } else if (matchesFourCc(buf, tOff, 0x50, 0x4c, 0x54, 0x45)) { // PLTE
      if (sawPlte || idatCount > 0 || chunkLen === 0 || chunkLen % 3 !== 0 || chunkLen > 768) {
        return false;
      }
      sawPlte = true;
    } else if (matchesFourCc(buf, tOff, 0x49, 0x44, 0x41, 0x54)) { // IDAT
      if (sawIdatEnded) return false;
      idatCount++;
    } else if (matchesFourCc(buf, tOff, 0x49, 0x45, 0x4e, 0x44)) { // IEND must be last
      return (
        chunkLen === 0 &&
        readU32BE(buf, pos + 8) === 0xae426082 &&
        nextPos === buf.length &&
        idatCount >= 1 &&
        (colorType !== 3 || sawPlte)
      );
    } else if (idatCount > 0) {
      sawIdatEnded = true;
    }
    pos = nextPos;
  }
  return false;
}

function parseVp8LossyDims(buf, payloadOff, chunkSize) {
  if (payloadOff < 0 || chunkSize < 10 || payloadOff + chunkSize > buf.length) return null;
  const frameTag = buf[payloadOff] | (buf[payloadOff + 1] << 8) | (buf[payloadOff + 2] << 16);
  if ((frameTag & 1) !== 0 || ((frameTag >>> 1) & 7) > 3) return null;
  if (((frameTag >>> 4) & 1) !== 1) return null; // RFC 6386 show_frame must be 1
  if (10 + (frameTag >>> 5) > chunkSize) return null;
  if (buf[payloadOff + 3] !== 0x9d || buf[payloadOff + 4] !== 0x01 || buf[payloadOff + 5] !== 0x2a) return null;
  const w = readU16LE(buf, payloadOff + 6) & 0x3fff;
  const h = readU16LE(buf, payloadOff + 8) & 0x3fff;
  if (w < 1 || w > MAX_WEBP_DIM || h < 1 || h > MAX_WEBP_DIM) return null;
  return { w, h };
}

function parseVp8lDims(buf, payloadOff, chunkSize) {
  if (payloadOff < 0 || chunkSize < 5 || payloadOff + chunkSize > buf.length || buf[payloadOff] !== 0x2f) return null;
  const bits = readU32LE(buf, payloadOff + 1);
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
    const innerSize = readU32LE(buf, innerPos + 4);
    const innerPad = innerSize & 1;
    if (innerPos + 8 + innerSize + innerPad > anmfEnd) return false;
    if (innerPad === 1 && buf[innerPos + 8 + innerSize] !== 0) return false;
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
    innerPos += 8 + innerSize + innerPad;
  }
  return imageChunks === 1 && innerPos === anmfEnd;
}

function validateVp8xSubChunks(buf, riffEnd, canvasW, canvasH, isAnimated) {
  let pos = 30;
  let staticImageChunks = 0;
  let animChunks = 0;
  let anmfChunks = 0;
  while (pos + 8 <= riffEnd) {
    const subSize = readU32LE(buf, pos + 4);
    const pad = subSize & 1;
    if (pos + 8 + subSize + pad > riffEnd) return false;
    if (pad === 1 && buf[pos + 8 + subSize] !== 0) return false;
    const payloadOff = pos + 8;
    if (matchesFourCc(buf, pos, 0x56, 0x50, 0x38, 0x20)) { // "VP8 "
      if (isAnimated) return false;
      const dims = parseVp8LossyDims(buf, payloadOff, subSize);
      if (!dims || dims.w !== canvasW || dims.h !== canvasH) return false;
      staticImageChunks++;
    } else if (matchesFourCc(buf, pos, 0x56, 0x50, 0x38, 0x4c)) { // "VP8L"
      if (isAnimated) return false;
      const dims = parseVp8lDims(buf, payloadOff, subSize);
      if (!dims || dims.w !== canvasW || dims.h !== canvasH) return false;
      staticImageChunks++;
    } else if (matchesFourCc(buf, pos, 0x41, 0x4e, 0x49, 0x4d)) { // "ANIM"
      if (!isAnimated || subSize !== 6 || animChunks > 0) return false;
      animChunks++;
    } else if (matchesFourCc(buf, pos, 0x41, 0x4e, 0x4d, 0x46)) { // "ANMF"
      if (!isAnimated) return false;
      if (!validateAnmfChunk(buf, payloadOff, subSize, canvasW, canvasH)) return false;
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
  if (!(buf instanceof Uint8Array) || buf.length < MIN_WEBP_BYTES || buf.length > MAX_PNG_BYTES) return false;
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
    const w = (buf[24] | (buf[25] << 8) | (buf[26] << 16)) + 1;
    const h = (buf[27] | (buf[28] << 8) | (buf[29] << 16)) + 1;
    if (w < 1 || w > MAX_WEBP_DIM || h < 1 || h > MAX_WEBP_DIM || w * h > 0xffffffff) return false;
    return validateVp8xSubChunks(buf, 8 + riffSize, w, h, isAnimated);
  }
  return false;
}

export function detectTileFormat(buf) {
  if (!(buf instanceof Uint8Array) || buf.length < MIN_WEBP_BYTES) return null;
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

export function parseRetryAfterMs(headerVal, nowMs = Date.now()) {
  if (headerVal == null) return null;
  const raw = Array.isArray(headerVal) ? String(headerVal[0] ?? '') : String(headerVal);
  const trimmed = raw.trim();
  if (!trimmed) return null;
  if (/^\d+$/.test(trimmed)) {
    if (/^0+$/.test(trimmed)) return null;
    const parsed = Number(trimmed);
    if (!Number.isFinite(parsed) || parsed > MAX_RETRY_AFTER_SEC) {
      return MAX_RETRY_AFTER_SEC * 1000;
    }
    const clampedSec = Math.max(MIN_RETRY_AFTER_SEC, Math.floor(parsed));
    return clampedSec * 1000;
  }
  // Support RFC 7231 / RFC 9110 HTTP-date Retry-After headers
  if (!/^[A-Za-z]{3},?\s/.test(trimmed)) return null;
  const dateMs = Date.parse(trimmed);
  if (!Number.isFinite(dateMs)) return null;
  const deltaSec = Math.ceil((dateMs - nowMs) / 1000);
  if (deltaSec <= 0) return null;
  const clampedSec = Math.max(MIN_RETRY_AFTER_SEC, Math.min(MAX_RETRY_AFTER_SEC, deltaSec));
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

export function readExistingTile(z, x, y, existingDbStmt, localCache, preferredFormat, allowMixed = false) {
  const roots = Array.isArray(localCache) ? localCache : [localCache];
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
    for (const ext of exts) {
      for (const root of roots) {
        if (!root) continue;
        const p = path.join(root, `${z}`, `${x}`, `${y}.${ext}`);
        try {
          const st = fs.lstatSync(p);
          if (st.isSymbolicLink() || !st.isFile() || st.size <= 0 || st.size > MAX_PNG_BYTES) continue;
          const buf = fs.readFileSync(p);
          if (detectTileFormat(buf) === ext) return buf;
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
  const cachedPng = tryReadCache(['png']);
  if (cachedPng) return cachedPng;
  const dbTile = tryReadDb();
  if (dbTile && detectTileFormat(dbTile) === 'png') return dbTile;
  if (allowMixed) {
    const cachedWebp = tryReadCache(['webp']);
    if (cachedWebp) return cachedWebp;
    if (dbTile && detectTileFormat(dbTile) === 'webp') return dbTile;
  }
  return null;
}

function buildProxyAuthHeader(proxyParsed) {
  if (!proxyParsed.username && !proxyParsed.password) return null;
  const user = decodeURIComponent(proxyParsed.username || '');
  const pass = decodeURIComponent(proxyParsed.password || '');
  return `Basic ${Buffer.from(`${user}:${pass}`, 'utf8').toString('base64')}`;
}

function attachTileResponseHandlers(req, res, z, x, y, finishResolve, finishReject, isSettled) {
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
    if (total > MAX_PNG_BYTES) {
      const sizeErr = new Error(`Response exceeded 512 KB for ${z}/${x}/${y}`);
      req.destroy(sizeErr);
      finishReject(sizeErr);
      return;
    }
    chunks.push(c);
  });
  res.on('error', (err) => finishReject(err));
  res.on('close', () => {
    if (!isSettled() && !res.complete) {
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
}

function fetchUrl(url, z, x, y, httpsAgent, userAgent = USER_AGENT, env = process.env) {
  let proxyUrl = null;
  try {
    proxyUrl = resolveProxyForUrl(url, env);
  } catch (err) {
    err.isProxyError = true;
    return Promise.reject(err);
  }
  const target = new URL(url);
  const headers = {
    'User-Agent': userAgent,
    'Accept': 'image/png,image/*;q=0.8'
  };

  return new Promise((resolve, reject) => {
    let settled = false;
    let totalTimer = null;
    let activeReq = null;
    let activeSocket = null;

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
      if (activeSocket && !activeSocket.destroyed) activeSocket.destroy();
      reject(err);
    };

    totalTimer = setTimeout(() => {
      const deadlineErr = new Error(`Total request timeout (15s) for ${z}/${x}/${y}`);
      if (proxyUrl) deadlineErr.isProxyError = true;
      if (activeReq) activeReq.destroy(deadlineErr);
      finishReject(deadlineErr);
    }, 15000);
    if (typeof totalTimer.unref === 'function') totalTimer.unref();

    const wireReq = (req, markProxyError) => {
      activeReq = req;
      req.on('timeout', () => {
        const idleErr = new Error(`Socket timeout for ${z}/${x}/${y}`);
        if (markProxyError) idleErr.isProxyError = true;
        req.destroy(idleErr);
        finishReject(idleErr);
      });
      req.on('error', (err) => {
        if (markProxyError) err.isProxyError = true;
        finishReject(err);
      });
    };

    if (proxyUrl) {
      const proxy = new URL(proxyUrl);
      const proxyTransport = proxy.protocol === 'https:' ? https : http;
      const proxyPort = Number(proxy.port || (proxy.protocol === 'https:' ? 443 : 80));
      const proxyAuth = buildProxyAuthHeader(proxy);
      if (target.protocol === 'http:') {
        const reqHeaders = { ...headers, Host: target.host };
        if (proxyAuth) reqHeaders['Proxy-Authorization'] = proxyAuth;
        const req = proxyTransport.request({
          hostname: proxy.hostname,
          port: proxyPort,
          method: 'GET',
          path: url,
          family: 4,
          timeout: 7000,
          headers: reqHeaders
        }, (res) => attachTileResponseHandlers(req, res, z, x, y, finishResolve, finishReject, () => settled));
        wireReq(req, true);
        req.end();
        return;
      }
      // HTTPS target via HTTP CONNECT tunnel
      const targetPort = Number(target.port || 443);
      const authority = `${target.hostname}:${targetPort}`;
      const connectHeaders = { Host: authority };
      if (proxyAuth) connectHeaders['Proxy-Authorization'] = proxyAuth;
      const connectReq = proxyTransport.request({
        hostname: proxy.hostname,
        port: proxyPort,
        method: 'CONNECT',
        path: authority,
        family: 4,
        timeout: 7000,
        headers: connectHeaders
      });
      wireReq(connectReq, true);
      connectReq.on('connect', (res, socket) => {
        activeSocket = socket;
        if (res.statusCode !== 200) {
          socket.destroy();
          const pErr = new Error(`Proxy CONNECT failed with HTTP ${res.statusCode} for ${authority}`);
          pErr.isProxyError = true;
          finishReject(pErr);
          return;
        }
        const tlsSocket = tls.connect({ socket, servername: target.hostname });
        activeSocket = tlsSocket;
        const innerReq = https.request({
          hostname: target.hostname,
          port: targetPort,
          method: 'GET',
          path: `${target.pathname}${target.search}`,
          headers,
          createConnection: () => tlsSocket,
          agent: false,
          timeout: 7000
        }, (innerRes) => attachTileResponseHandlers(innerReq, innerRes, z, x, y, finishResolve, finishReject, () => settled));
        wireReq(innerReq, false);
        innerReq.end();
      });
      connectReq.end();
      return;
    }

    const transport = target.protocol === 'http:' ? http : https;
    const reqOpts = {
      family: 4,
      timeout: 7000,
      headers
    };
    if (target.protocol === 'https:') reqOpts.agent = httpsAgent;
    const req = transport.get(url, reqOpts, (res) =>
      attachTileResponseHandlers(req, res, z, x, y, finishResolve, finishReject, () => settled)
    );
    wireReq(req, false);
  });
}

export function persistTileToCache(buf, z, x, y, localCache) {
  const dir = path.join(localCache, `${z}`, `${x}`);
  // Check ALL ancestors up to filesystem root (no stopAt skip — prevents junctioned --cache parent escape)
  assertNoSymlinkAncestors(dir);
  fs.mkdirSync(dir, { recursive: true });
  assertNoSymlinkAncestors(dir);
  const target = path.join(dir, `${y}.png`);
  assertNotSymlink(target);
  const tmp = `${target}.${crypto.randomBytes(8).toString('hex')}.tmp`;
  try {
    fs.writeFileSync(tmp, buf, { flag: 'wx' });
    assertNotSymlink(target);
    fs.renameSync(tmp, target);
  } catch (ioErr) {
    if (!ioErr || ioErr.code !== 'EEXIST') {
      try {
        const tmpSt = fs.lstatSync(tmp);
        if (!tmpSt.isSymbolicLink() && tmpSt.isFile()) fs.unlinkSync(tmp);
      } catch {
        // ignore cleanup failure when tmp was never created
      }
    }
    ioErr.isLocalCacheError = true;
    throw ioErr;
  }
}

async function downloadTile(z, x, y, localCache, httpsAgent, opts = {}) {
  const validatedTemplate = validateTileUrlTemplate(opts.tileUrl);
  const userAgent = opts.userAgent || USER_AGENT;
  const url = validatedTemplate
    .replaceAll('{z}', String(z))
    .replaceAll('{x}', String(x))
    .replaceAll('{y}', String(y));

  let fetchedBuf = null;
  let lastErr = null;
  for (let attempt = 0; attempt < 3; attempt++) {
    try {
      fetchedBuf = await fetchUrl(url, z, x, y, httpsAgent, userAgent);
      break;
    } catch (e) {
      lastErr = e;
      if (e && e.isProxyError) {
        throw e;
      }
      if (e && (e.statusCode === 429 || e.statusCode === 503)) {
        const waitMs = Number.isFinite(e.retryAfterMs) ? e.retryAfterMs : 1500 * (attempt + 1);
        await sleep(waitMs);
      } else if (attempt < 2) {
        await sleep(500 * (attempt + 1));
      }
    }
  }
  if (!fetchedBuf) {
    throw lastErr || new Error(`Failed to download ${z}/${x}/${y}`);
  }
  // Persist AFTER HTTP retry loop so symlink/ENOSPC/cache errors fail fast without re-fetching over the network
  persistTileToCache(fetchedBuf, z, x, y, localCache);
  return fetchedBuf;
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
    if (row && row.tile_data) return detectTileFormat(row.tile_data);
  } catch { /* ignore */ }
  return null;
}

function isAllowedSqliteIndex(row) {
  const name = String(row.name || '');
  const tbl = String(row.tbl_name || '');
  if (tbl !== 'tiles' && tbl !== 'metadata') return false;
  if (name.startsWith('sqlite_autoindex_') && row.sql == null) return true;
  if (typeof row.sql !== 'string') return false;
  const sql = row.sql.trim();
  if (/\bWHERE\b/i.test(sql)) return false;
  return /^CREATE\s+(?:UNIQUE\s+)?INDEX\s+(?:IF\s+NOT\s+EXISTS\s+)?["`[]?[A-Za-z_][A-Za-z0-9_]*["`\]]?\s+ON\s+["`[]?(?:tiles|metadata)["`\]]?\s*\(\s*["`[]?[A-Za-z_][A-Za-z0-9_]*["`\]]?(?:\s+(?:ASC|DESC))?(?:\s*,\s*["`[]?[A-Za-z_][A-Za-z0-9_]*["`\]]?(?:\s+(?:ASC|DESC))?)*\s*\)\s*;?$/i.test(sql);
}

export function verifyArchive(mbtilesPath, plan, opts = {}) {
  const expectedFormat = opts && opts.format ? String(opts.format).trim().toLowerCase() : null;
  const allowMixed = Boolean(opts && opts.allowMixed);
  const failResult = (reason) => {
    console.error(`Verify failed (${mbtilesPath}): ${reason}`);
    process.exitCode = 1;
    return {
      verifyOnly: true,
      valid: false,
      planned: plan.length,
      webpCount: 0,
      pngCount: 0,
      missing: plan.length,
      invalid: 0,
      extraRows: 0,
      errors: [reason]
    };
  };

  let st = null;
  try {
    assertNoSymlinkAncestors(path.dirname(path.resolve(mbtilesPath)));
    st = assertNotSymlink(mbtilesPath);
  } catch (err) {
    return failResult(err && err.message ? err.message : String(err));
  }
  if (!st) {
    return failResult(`archive not found at ${mbtilesPath}`);
  }
  if (!st.isFile()) {
    return failResult(`path is not a regular file: ${mbtilesPath}`);
  }

  let db = null;
  try {
    db = new DatabaseSync(mbtilesPath, { readOnly: true });
    const errors = [];

    // 1. SQLite integrity checks
    const quickRows = db.prepare('PRAGMA quick_check').all();
    if (quickRows.length !== 1 || Object.values(quickRows[0])[0] !== 'ok') {
      errors.push(`PRAGMA quick_check failed: ${JSON.stringify(quickRows)}`);
    }
    const integRows = db.prepare('PRAGMA integrity_check').all();
    if (integRows.length !== 1 || Object.values(integRows[0])[0] !== 'ok') {
      errors.push(`PRAGMA integrity_check failed: ${JSON.stringify(integRows)}`);
    }

    // 2. Strict sqlite_master allowlist (reject VIEW, TRIGGER, VIRTUAL TABLE, unknown tables, expr indexes)
    const allowedTables = new Set(['tiles', 'metadata', 'sqlite_stat1']);
    const masterRows = db.prepare('SELECT type, name, tbl_name, sql FROM sqlite_master').all();
    const foundTables = new Set();
    for (const row of masterRows) {
      const typ = String(row.type || '').toLowerCase();
      const name = String(row.name || '');
      const sql = typeof row.sql === 'string' ? row.sql : '';
      if (typ === 'table') {
        if (/\bCREATE\s+VIRTUAL\s+TABLE\b/i.test(sql)) {
          errors.push(`Disallowed VIRTUAL TABLE in sqlite_master: ${name}`);
        } else if (!allowedTables.has(name)) {
          errors.push(`Disallowed table in sqlite_master: ${name}`);
        } else {
          foundTables.add(name);
        }
      } else if (typ === 'index') {
        if (!isAllowedSqliteIndex(row)) {
          errors.push(`Disallowed index in sqlite_master: ${name}`);
        }
      } else {
        errors.push(`Disallowed sqlite_master object type '${typ}': ${name}`);
      }
    }
    if (!foundTables.has('metadata')) errors.push('Missing mandatory MBTiles table: metadata');
    if (!foundTables.has('tiles')) errors.push('Missing mandatory MBTiles table: tiles');
    if (errors.length > 0) {
      return failResult(errors.join('; '));
    }

    // 3. Validate tiles columns and metadata PRIMARY KEY schema (PROTO-019)
    const tileCols = new Set(db.prepare('PRAGMA table_info(tiles)').all().map((c) => String(c.name)));
    for (const reqCol of ['zoom_level', 'tile_column', 'tile_row', 'tile_data']) {
      if (!tileCols.has(reqCol)) errors.push(`tiles table missing required column '${reqCol}'`);
    }
    const metaInfo = db.prepare('PRAGMA table_info(metadata)').all();
    const metaNameCol = metaInfo.find((c) => String(c.name) === 'name');
    if (!metaNameCol || Number(metaNameCol.pk) !== 1) {
      errors.push("metadata table missing PRIMARY KEY on 'name'");
    }
    if (errors.length > 0) {
      return failResult(errors.join('; '));
    }

    // 4. Validate metadata rows (duplicate keys, mandatory keys, MBTiles 1.3 format token, center, attribution, bounds coverage)
    const metaMap = new Map();
    const rawMeta = db.prepare('SELECT name, value FROM metadata').all();
    for (const m of rawMeta) {
      const k = typeof m.name === 'string' ? m.name : String(m.name ?? '');
      const v = typeof m.value === 'string' ? m.value : String(m.value ?? '');
      if (metaMap.has(k)) {
        errors.push(`Duplicate metadata key '${k}'`);
      } else {
        metaMap.set(k, v);
      }
    }
    const metaName = (metaMap.get('name') || '').trim();
    if (!metaName) errors.push("metadata missing non-empty 'name'");
    const metaFmt = (metaMap.get('format') || '').trim().toLowerCase();
    if (!isValidMbtiles13Format(metaFmt)) {
      errors.push(`metadata 'format' is missing or not a valid MBTiles 1.3 format token: '${metaMap.get('format') ?? ''}'`);
    }
    const metaAttr = (metaMap.get('attribution') || '').trim();
    if (!/OpenStreetMap/i.test(metaAttr)) {
      errors.push(`metadata 'attribution' missing OpenStreetMap ODbL credit: '${metaMap.get('attribution') ?? ''}'`);
    }
    if (!metaMap.has('bounds')) {
      errors.push("metadata missing required 'bounds'");
    } else {
      const bp = metaMap.get('bounds').split(',').map((s) => Number(s.trim()));
      if (bp.length !== 4 || bp.some((n) => !Number.isFinite(n)) ||
          bp[0] < -180 || bp[2] > 180 || bp[0] > bp[2] ||
          bp[1] < -90 || bp[3] > 90 || bp[1] > bp[3]) {
        errors.push(`Invalid metadata bounds: '${metaMap.get('bounds')}'`);
      } else if (plan.length > 0) {
        const expectedBounds = computeTilePlanBounds(plan).split(',').map(Number);
        const tol = 0.001;
        if (
          bp[0] > expectedBounds[0] + tol ||
          bp[1] > expectedBounds[1] + tol ||
          bp[2] < expectedBounds[2] - tol ||
          bp[3] < expectedBounds[3] - tol
        ) {
          errors.push(`metadata bounds '${metaMap.get('bounds')}' do not cover planned tiles '${expectedBounds.join(',')}'`);
        }
      }
    }
    if (!metaMap.has('center')) {
      errors.push("metadata missing required 'center'");
    } else {
      const cp = metaMap.get('center').split(',').map((s) => Number(s.trim()));
      if (cp.length !== 3 || cp.some((n) => !Number.isFinite(n)) ||
          cp[0] < -180 || cp[0] > 180 || cp[1] < -90 || cp[1] > 90 || cp[2] < 0 || cp[2] > 22) {
        errors.push(`Invalid metadata center: '${metaMap.get('center')}'`);
      }
    }

    // 5-6. Single sequential scan over tiles: computes counts, zoom range, and zero-copy Uint8Array validation
    const pendingKeys = new Set();
    for (const { z, x, y } of plan) {
      pendingKeys.add(packTileKey(z, x, osmYToTmsY(y, z)));
    }
    const scanStmt = db.prepare('SELECT zoom_level, tile_column, tile_row, tile_data FROM tiles');
    let totalRows = 0;
    let minActualZ = Infinity;
    let maxActualZ = -Infinity;
    let hasNonNumericZoom = false;
    let webpCount = 0;
    let pngCount = 0;
    let invalid = 0;
    let matchedRows = 0;
    for (const row of scanStmt.iterate()) {
      totalRows++;
      const z = row.zoom_level;
      if (typeof z === 'number' && Number.isFinite(z)) {
        if (z < minActualZ) minActualZ = z;
        if (z > maxActualZ) maxActualZ = z;
      } else {
        hasNonNumericZoom = true;
      }
      const data = row.tile_data;
      if (!data) continue;
      const x = row.tile_column;
      const tmsY = row.tile_row;
      if (
        Number.isInteger(z) && z >= 0 && z <= 22 &&
        Number.isInteger(x) && x >= 0 && x < TILE_KEY_X_MUL &&
        Number.isInteger(tmsY) && tmsY >= 0 && tmsY < TILE_KEY_X_MUL &&
        pendingKeys.delete(packTileKey(z, x, tmsY))
      ) {
        matchedRows++;
        const fmt = detectTileFormat(data);
        if (fmt === 'webp') webpCount++;
        else if (fmt === 'png') pngCount++;
        else invalid++;
      }
    }
    const missing = pendingKeys.size;
    const extraRows = totalRows - matchedRows;

    const metaCountRaw = metaMap.get('tile_count');
    if (metaCountRaw == null || !/^\d+$/.test(metaCountRaw.trim()) || Number(metaCountRaw.trim()) !== totalRows) {
      errors.push(`metadata tile_count mismatch (meta='${metaCountRaw ?? '<missing>'}', actual=${totalRows})`);
    }
    const minZRaw = metaMap.get('minzoom');
    const maxZRaw = metaMap.get('maxzoom');
    if (minZRaw == null || !/^\d+$/.test(minZRaw.trim()) || maxZRaw == null || !/^\d+$/.test(maxZRaw.trim())) {
      errors.push(`metadata minzoom/maxzoom missing or non-integer (min='${minZRaw ?? ''}', max='${maxZRaw ?? ''}')`);
    } else {
      const minZ = Number(minZRaw.trim());
      const maxZ = Number(maxZRaw.trim());
      if (minZ < 0 || maxZ > 22 || minZ > maxZ) {
        errors.push(`metadata minzoom/maxzoom out of range (${minZ}..${maxZ})`);
      } else if (totalRows > 0 && (hasNonNumericZoom || minActualZ !== minZ || maxActualZ !== maxZ)) {
        errors.push(`metadata zoom range (${minZ}..${maxZ}) != actual tiles zoom range (${minActualZ}..${maxActualZ})`);
      }
    }
    if (extraRows !== 0) {
      errors.push(`unexpected extra/unplanned tile rows: ${extraRows} (total=${totalRows}, matched=${matchedRows})`);
    }

    // 7. Enforce format consistency and --format / --allow-mixed
    const hasMixed = webpCount > 0 && pngCount > 0;
    if (hasMixed && !allowMixed) {
      errors.push(`mixed tile formats found (webp=${webpCount}, png=${pngCount}); pass --allow-mixed to permit`);
    }
    if (expectedFormat === 'webp') {
      if (metaFmt !== 'webp') errors.push(`expected --format webp, but metadata.format='${metaFmt}'`);
      if (pngCount > 0 && !allowMixed) errors.push(`expected --format webp, but found ${pngCount} png tile(s)`);
    } else if (expectedFormat === 'png') {
      if (metaFmt !== 'png') errors.push(`expected --format png, but metadata.format='${metaFmt}'`);
      if (webpCount > 0 && !allowMixed) errors.push(`expected --format png, but found ${webpCount} webp tile(s)`);
    } else if (!hasMixed) {
      if (webpCount > 0 && metaFmt !== 'webp') errors.push(`all tiles are webp but metadata.format='${metaFmt}'`);
      if (pngCount > 0 && metaFmt !== 'png') errors.push(`all tiles are png but metadata.format='${metaFmt}'`);
    }

    const valid = missing === 0 && invalid === 0 && errors.length === 0;
    if (valid) {
      console.log(`Verified ${mbtilesPath}: valid=true (format=${metaFmt}, webp=${webpCount}, png=${pngCount}, missing=0, invalid=0, extra=0, planned=${plan.length})`);
    } else {
      console.error(`Verified ${mbtilesPath}: valid=false (webp=${webpCount}, png=${pngCount}, missing=${missing}, invalid=${invalid}, extra=${extraRows}, planned=${plan.length})${errors.length ? ` | ${errors.join('; ')}` : ''}`);
      process.exitCode = 1;
    }
    return { verifyOnly: true, valid, planned: plan.length, webpCount, pngCount, missing, invalid, extraRows, errors };
  } catch (err) {
    return failResult(err && err.message ? err.message : String(err));
  } finally {
    if (db) {
      try { db.close(); } catch { /* ignore */ }
    }
  }
}

export function analyzePyramidContinuity(tiles) {
  const byZoom = new Map();
  for (const t of tiles) {
    if (!byZoom.has(t.z)) byZoom.set(t.z, []);
    byZoom.get(t.z).push(t);
  }
  const keySet = new Set(tiles.map((t) => `${t.z}/${t.x}/${t.y}`));
  const orphansByZoom = {};
  const horizontalGapsByZoom = {};
  const zooms = Array.from(byZoom.keys()).sort((a, b) => a - b);
  for (const z of zooms) {
    const zTiles = byZoom.get(z);
    if (z > zooms[0] && byZoom.has(z - 1)) {
      let orphanCount = 0;
      for (const t of zTiles) {
        const px = Math.floor(t.x / 2);
        const py = Math.floor(t.y / 2);
        if (!keySet.has(`${z - 1}/${px}/${py}`)) orphanCount++;
      }
      if (orphanCount > 0) orphansByZoom[z] = orphanCount;
    }
    const xs = Array.from(new Set(zTiles.map((t) => t.x))).sort((a, b) => a - b);
    const missingXs = [];
    for (let i = 1; i < xs.length; i++) {
      if (xs[i] - xs[i - 1] > 1) {
        for (let mx = xs[i - 1] + 1; mx < xs[i]; mx++) missingXs.push(mx);
      }
    }
    if (missingXs.length > 0 && z >= 15) {
      horizontalGapsByZoom[z] = missingXs;
    }
  }
  return {
    totalTiles: tiles.length,
    zoomRange: zooms.length > 0 ? [zooms[0], zooms[zooms.length - 1]] : [],
    orphansByZoom,
    horizontalGapsByZoom
  };
}

export function runDoctor(cli, plan, probeEncoderFn = detectWebpEncoder) {
  const rawEncoder = probeEncoderFn();
  const encoderName = typeof rawEncoder === 'string' && rawEncoder.length > 0 ? rawEncoder : null;
  const archiveExists = fs.existsSync(cli.outputMbtiles);
  const continuity = analyzePyramidContinuity(plan);
  const proxyConfigured = Boolean(process.env.HTTPS_PROXY || process.env.https_proxy || process.env.HTTP_PROXY || process.env.http_proxy);
  const checks = [
    { name: 'node_runtime', status: 'OK', detail: process.version },
    { name: 'webp_encoder', status: encoderName ? 'OK' : 'WARN', detail: encoderName ? encoderName : 'none on PATH (install cwebp/ffmpeg for PNG->WebP)' },
    { name: 'archive_file', status: archiveExists ? 'OK' : 'WARN', detail: archiveExists ? `${cli.outputMbtiles} (${fs.statSync(cli.outputMbtiles).size} B)` : `missing (${cli.outputMbtiles})` },
    { name: 'tile_url_policy', status: 'OK', detail: cli.tileUrl ? `compliant custom endpoint configured` : 'no --tile-url (offline/cache-only; OSMF public scraping blocked)' },
    { name: 'proxy_env', status: 'OK', detail: proxyConfigured ? 'proxy env configured (fail-closed)' : 'direct (no proxy env)' },
    { name: 'pyramid_continuity', status: (Object.keys(continuity.orphansByZoom).length === 0 && Object.keys(continuity.horizontalGapsByZoom).length === 0) ? 'OK' : 'WARN', detail: JSON.stringify({ orphansByZoom: continuity.orphansByZoom, horizontalGapsByZoom: continuity.horizontalGapsByZoom }) }
  ];
  console.log('=== DriveDeck OS MBTiles Doctor ===');
  for (const c of checks) {
    console.log(`  [${c.status.padEnd(4)}] ${c.name}: ${c.detail}`);
  }
  return { doctor: true, checks, continuity, encoder: encoderName, archiveExists };
}

export async function main(argv = process.argv.slice(2), options = {}) {
  const cli = parseCliArgs(argv);
  if (cli.help) {
    process.stdout.write(formatCliUsage());
    return { help: true };
  }
  const plan = Array.isArray(options.plan) ? options.plan : buildTilePlan();
  const probeEncoder = typeof options.detectWebpEncoder === 'function' ? options.detectWebpEncoder : detectWebpEncoder;
  if (cli.doctor) {
    return runDoctor(cli, plan, probeEncoder);
  }
  const hasCustomDownloader = typeof options.downloadTile === 'function';
  const downloader = hasCustomDownloader
    ? options.downloadTile
    : (z, x, y, cache, agent) => downloadTile(z, x, y, cache, agent, { tileUrl: cli.tileUrl, userAgent: cli.userAgent });
  const webpEncoderFn = typeof options.encodePngToWebp === 'function' ? options.encodePngToWebp : encodePngToWebp;
  const delayMs = Number.isFinite(options.delayMs) ? options.delayMs : 160;
  const failDelayMs = Number.isFinite(options.failDelayMs) ? options.failDelayMs : 300;

  const byZoom = {};
  for (const t of plan) byZoom[t.z] = (byZoom[t.z] || 0) + 1;

  console.log(`Siberia MBTiles plan: ${plan.length} tiles across z6..z16`);
  console.log('Breakdown by zoom:', byZoom);
  if (cli.dryRun) return { dryRun: true, planned: plan.length };
  if (cli.verifyOnly) {
    return verifyArchive(cli.outputMbtiles, plan, { format: cli.format, allowMixed: cli.allowMixed });
  }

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
      ['version', '3.0.4'],
      ['description', 'Kemerovo, Tomsk, Novosibirsk & R-255 corridor z6-z16'],
      ['attribution', OSM_ATTRIBUTION]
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

    // Pre-check required WebP encoder & compliant --tile-url BEFORE issuing any network request
    let planNeedsDownload = false;
    let planNeedsWebpEncode = false;
    for (const { z, x, y } of plan) {
      const preBuf = readExistingTile(z, x, y, existingDbStmt, cli.localCache, targetFormat, cli.allowMixed);
      if (!preBuf) {
        planNeedsDownload = true;
        if (targetFormat === 'webp') planNeedsWebpEncode = true;
      } else if (targetFormat === 'webp' && detectTileFormat(preBuf) === 'png') {
        planNeedsWebpEncode = true;
      }
      if (planNeedsDownload && (targetFormat !== 'webp' || planNeedsWebpEncode)) break;
    }
    if (planNeedsWebpEncode && !cli.allowMixed && !ensureWebpEncoder()) {
      throw new Error(
        `Cannot build/update WebP archive without encoder: neither 'cwebp' nor 'ffmpeg' was found on PATH. Install cwebp/ffmpeg, pass --allow-mixed, or use --verify-only.`
      );
    }
    if (planNeedsDownload && !hasCustomDownloader && !cli.tileUrl) {
      throw new Error(
        'Network tile download required, but no compliant --tile-url (or DRIVEDECK_TILE_URL) was configured. OSMF public tile scraping is disabled per OSMF Tile Usage Policy; pass a self-hosted/compliant --tile-url or supply local tiles via --cache.'
      );
    }

    let reused = 0;
    let downloaded = 0;
    let failed = 0;
    let written = 0;
    let webpCount = 0;
    let pngCount = 0;
    const writtenTiles = [];

    db.exec('BEGIN TRANSACTION');
    txOpen = true;
    for (let i = 0; i < plan.length; i++) {
      const { z, x, y } = plan[i];
      let buf = readExistingTile(z, x, y, existingDbStmt, cli.localCache, targetFormat, cli.allowMixed);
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
            try {
              const encoded = webpEncoderFn(buf, enc);
              if (detectTileFormat(encoded) !== 'webp') {
                throw new Error(`WebP encoder returned non-WebP buffer for ${z}/${x}/${y}`);
              }
              buf = encoded;
              tileFmt = 'webp';
            } catch (encErr) {
              failed++;
              console.error(`[FAIL] encode ${z}/${x}/${y}: ${encErr && encErr.message ? encErr.message : String(encErr)}`);
              continue;
            }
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
        writtenTiles.push({ z, x, y });
        written++;
      }
    }
    // MBTiles 1.3 requires a standard format token (webp/png/jpg/pbf or IETF media type); NEVER emit 'mixed'.
    const effectiveFormat = webpCount > 0 && pngCount === 0
      ? 'webp'
      : (pngCount > 0 && webpCount === 0 ? 'png' : targetFormat);
    const boundsSource = writtenTiles.length > 0 ? writtenTiles : plan;
    const minZoomActual = boundsSource.reduce((acc, t) => Math.min(acc, t.z), 22);
    const maxZoomActual = boundsSource.reduce((acc, t) => Math.max(acc, t.z), 0);
    insertMeta.run('format', effectiveFormat);
    insertMeta.run('minzoom', String(boundsSource.length > 0 ? minZoomActual : 6));
    insertMeta.run('maxzoom', String(boundsSource.length > 0 ? maxZoomActual : 16));
    insertMeta.run('bounds', computeTilePlanBounds(boundsSource));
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
    const msg = err && err.message ? err.message : String(err);
    console.error(`Error: ${msg}`);
    process.exit(1);
  });
}
