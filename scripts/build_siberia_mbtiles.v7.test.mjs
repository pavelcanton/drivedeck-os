import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import crypto from 'node:crypto';
import fs from 'node:fs';
import http from 'node:http';
import https from 'node:https';
import net from 'node:net';
import os from 'node:os';
import path from 'node:path';
import { DatabaseSync } from 'node:sqlite';
import test from 'node:test';
import tls from 'node:tls';
import { fileURLToPath, pathToFileURL } from 'node:url';

import * as mbtiles from './build_siberia_mbtiles.mjs';
import * as fetcher from './mbtiles/fetcher.mjs';
import * as paths from './mbtiles/paths.mjs';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const REPO_ROOT = path.resolve(__dirname, '..');
const SCRIPT_PATH = path.resolve(__dirname, 'build_siberia_mbtiles.mjs');
const SHIPPED_DB = path.resolve(REPO_ROOT, 'app/src/main/assets/map/siberia_base.mbtiles');
const ODBL_ATTRIBUTION =
  '© OpenStreetMap contributors — ODbL 1.0 (https://opendatacommons.org/licenses/odbl/1-0/ | https://www.openstreetmap.org/copyright | https://www.openstreetmap.org/fixthemap)';

function makeLocalTlsCert() {
  const derLen = (n) => {
    if (n < 0x80) return Buffer.from([n]);
    const bytes = [];
    for (let v = n; v > 0; v >>= 8) bytes.unshift(v & 0xff);
    return Buffer.from([0x80 | bytes.length, ...bytes]);
  };
  const derTag = (tag, content) => Buffer.concat([Buffer.from([tag]), derLen(content.length), content]);
  const derSeq = (...items) => derTag(0x30, Buffer.concat(items));
  const derSet = (...items) => derTag(0x31, Buffer.concat(items));
  const derOid = (parts) => {
    const out = [parts[0] * 40 + parts[1]];
    for (let i = 2; i < parts.length; i++) {
      let v = parts[i];
      const enc = [v & 0x7f];
      while (v >= 0x80) { v >>= 7; enc.unshift((v & 0x7f) | 0x80); }
      out.push(...enc);
    }
    return derTag(0x06, Buffer.from(out));
  };
  const derUtcTime = (d) => {
    const p = (n) => String(n).padStart(2, '0');
    const s = p(d.getUTCFullYear() % 100) + p(d.getUTCMonth() + 1) + p(d.getUTCDate()) +
      p(d.getUTCHours()) + p(d.getUTCMinutes()) + p(d.getUTCSeconds()) + 'Z';
    return derTag(0x17, Buffer.from(s, 'ascii'));
  };
  const { privateKey, publicKey } = crypto.generateKeyPairSync('rsa', { modulusLength: 2048 });
  const sha256WithRsa = derSeq(derOid([1, 2, 840, 113549, 1, 1, 11]), Buffer.from([0x05, 0x00]));
  const cn = derSeq(derSet(derSeq(derOid([2, 5, 4, 3]), derTag(0x0c, Buffer.from('tiles.local.test', 'utf8')))));
  const nowMs = Date.now();
  const validity = derSeq(derUtcTime(new Date(nowMs - 60_000)), derUtcTime(new Date(nowMs + 86_400_000)));
  const bcExt = derSeq(derOid([2, 5, 29, 19]), Buffer.from([0x01, 0x01, 0xff]), derTag(0x04, derSeq(Buffer.from([0x01, 0x01, 0xff]))));
  const sanExt = derSeq(
    derOid([2, 5, 29, 17]),
    derTag(0x04, derSeq(
      derTag(0x87, Buffer.from([127, 0, 0, 1])),
      derTag(0x82, Buffer.from('tiles.local.test', 'ascii'))
    ))
  );
  const tbs = derSeq(
    derTag(0xa0, derTag(0x02, Buffer.from([2]))),
    derTag(0x02, Buffer.from([1])),
    sha256WithRsa,
    cn,
    validity,
    cn,
    publicKey.export({ type: 'spki', format: 'der' }),
    derTag(0xa3, derSeq(bcExt, sanExt))
  );
  const sig = crypto.sign('sha256', tbs, privateKey);
  const certDer = derSeq(tbs, sha256WithRsa, derTag(0x03, Buffer.concat([Buffer.from([0]), sig])));
  const cert = `-----BEGIN CERTIFICATE-----\n${certDer.toString('base64').match(/.{1,64}/g).join('\n')}\n-----END CERTIFICATE-----\n`;
  const key = privateKey.export({ type: 'pkcs8', format: 'pem' });
  return { cert, key };
}

function makeTempDir(prefix) {
  return fs.mkdtempSync(path.join(os.tmpdir(), prefix));
}

function crc32Bytes(buf) {
  let c = 0xffffffff;
  for (let i = 0; i < buf.length; i++) {
    c ^= buf[i];
    for (let k = 0; k < 8; k++) {
      c = (c & 1) ? (0xedb88320 ^ (c >>> 1)) : (c >>> 1);
    }
  }
  return (c ^ 0xffffffff) >>> 0;
}

function makePngChunk(type, payload, badCrc = false) {
  const typeBuf = Buffer.from(type, 'ascii');
  const lenBuf = Buffer.alloc(4);
  lenBuf.writeUInt32BE(payload.length, 0);
  const crcVal = crc32Bytes(Buffer.concat([typeBuf, payload])) ^ (badCrc ? 0x00000001 : 0);
  const crcBuf = Buffer.alloc(4);
  crcBuf.writeUInt32BE(crcVal >>> 0, 0);
  return Buffer.concat([lenBuf, typeBuf, payload, crcBuf]);
}

function makePngEx({
  width = 256,
  height = 256,
  bitDepth = 8,
  colorType = 6,
  idatLen = 24,
  totalLen = null,
  pltePayload = null,
  extraBeforeIdat = [],
  extraAfterIdat = [],
  badIdatCrc = false,
  badPlteCrc = false
} = {}) {
  const sig = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]);
  const ihdrPayload = Buffer.alloc(13, 0);
  ihdrPayload.writeUInt32BE(width, 0);
  ihdrPayload.writeUInt32BE(height, 4);
  ihdrPayload[8] = bitDepth;
  ihdrPayload[9] = colorType;
  const ihdr = makePngChunk('IHDR', ihdrPayload);
  const plte = pltePayload ? makePngChunk('PLTE', pltePayload, badPlteCrc) : Buffer.alloc(0);
  const beforeBuf = Buffer.concat(extraBeforeIdat);
  const afterBuf = Buffer.concat(extraAfterIdat);
  const iend = makePngChunk('IEND', Buffer.alloc(0));
  const computedIdatLen = totalLen != null
    ? totalLen - (sig.length + ihdr.length + plte.length + beforeBuf.length + 12 + afterBuf.length + iend.length)
    : idatLen;
  assert.ok(computedIdatLen >= 0, `Invalid computedIdatLen=${computedIdatLen}`);
  const idatPayload = Buffer.alloc(computedIdatLen, 0x78);
  const idat = makePngChunk('IDAT', idatPayload, badIdatCrc);
  return Buffer.concat([sig, ihdr, plte, beforeBuf, idat, afterBuf, iend]);
}

function buildRiff(chunks) {
  const riffSize = 4 + chunks.length;
  const out = Buffer.alloc(8 + riffSize);
  out.write('RIFF', 0, 'ascii');
  out.writeUInt32LE(riffSize, 4);
  out.write('WEBP', 8, 'ascii');
  chunks.copy(out, 12);
  return out;
}

function makeVp8Chunk(w = 256, h = 256, { chunkSize = 16, firstPartSize = 2, showFrame = 1 } = {}) {
  const pad = chunkSize & 1;
  const out = Buffer.alloc(8 + chunkSize + pad, 0);
  out.write('VP8 ', 0, 'ascii');
  out.writeUInt32LE(chunkSize, 4);
  const frameTag = ((firstPartSize & 0x7ffff) << 5) | (showFrame ? 0x10 : 0);
  out[8] = frameTag & 0xff;
  out[9] = (frameTag >>> 8) & 0xff;
  out[10] = (frameTag >>> 16) & 0xff;
  out[11] = 0x9d;
  out[12] = 0x01;
  out[13] = 0x2a;
  out.writeUInt16LE(w, 14);
  out.writeUInt16LE(h, 16);
  return out;
}

function makeVp8Webp(w = 256, h = 256, opts = {}) {
  return buildRiff(makeVp8Chunk(w, h, opts));
}

function makeVp8lChunk(w = 256, h = 256, chunkSize = 8) {
  const pad = chunkSize & 1;
  const out = Buffer.alloc(8 + chunkSize + pad, 0);
  out.write('VP8L', 0, 'ascii');
  out.writeUInt32LE(chunkSize, 4);
  out[8] = 0x2f;
  const bits = (((w - 1) & 0x3fff) | (((h - 1) & 0x3fff) << 14)) >>> 0;
  out.writeUInt32LE(bits, 9);
  return out;
}

function makeVp8xChunk(w = 256, h = 256, flags = 0) {
  const out = Buffer.alloc(18, 0);
  out.write('VP8X', 0, 'ascii');
  out.writeUInt32LE(10, 4);
  out[8] = flags & 0xff;
  out[12] = (w - 1) & 0xff; out[13] = ((w - 1) >>> 8) & 0xff; out[14] = ((w - 1) >>> 16) & 0xff;
  out[15] = (h - 1) & 0xff; out[16] = ((h - 1) >>> 8) & 0xff; out[17] = ((h - 1) >>> 16) & 0xff;
  return out;
}

function makeAlphChunk(size = 4) {
  const pad = size & 1;
  const out = Buffer.alloc(8 + size + pad, 0);
  out.write('ALPH', 0, 'ascii');
  out.writeUInt32LE(size, 4);
  return out;
}

function makeAnimChunk() {
  const out = Buffer.alloc(14, 0);
  out.write('ANIM', 0, 'ascii');
  out.writeUInt32LE(6, 4);
  return out;
}

function makeAnmfChunk(w, h, innerChunks) {
  const inner = Buffer.concat(innerChunks);
  const payloadLen = 16 + inner.length;
  const pad = payloadLen & 1;
  const out = Buffer.alloc(8 + payloadLen + pad, 0);
  out.write('ANMF', 0, 'ascii');
  out.writeUInt32LE(payloadLen, 4);
  out[14] = (w - 1) & 0xff; out[15] = ((w - 1) >>> 8) & 0xff; out[16] = ((w - 1) >>> 16) & 0xff;
  out[17] = (h - 1) & 0xff; out[18] = ((h - 1) >>> 8) & 0xff; out[19] = ((h - 1) >>> 16) & 0xff;
  inner.copy(out, 24);
  return out;
}

function runCli(args, envExtra = {}, timeout = 15000) {
  return spawnSync(process.execPath, [SCRIPT_PATH, ...args], {
    cwd: REPO_ROOT,
    encoding: 'utf8',
    timeout,
    windowsHide: true,
    env: { ...process.env, ...envExtra }
  });
}

function seedValidV7Archive(dbPath, tiles, metaOverrides = {}, ddlOverride = null) {
  const db = new DatabaseSync(dbPath);
  if (ddlOverride) {
    db.exec(ddlOverride);
  } else {
    db.exec(`
      CREATE TABLE metadata (name TEXT PRIMARY KEY, value TEXT);
      CREATE TABLE tiles (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_data BLOB);
      CREATE UNIQUE INDEX tile_index ON tiles (zoom_level, tile_column, tile_row);
    `);
  }
  const insT = db.prepare('INSERT INTO tiles (zoom_level, tile_column, tile_row, tile_data) VALUES (?, ?, ?, ?)');
  let minZ = 99;
  let maxZ = -1;
  for (const t of tiles) {
    insT.run(t.z, t.x, 2 ** t.z - 1 - t.y, t.buf);
    if (t.z < minZ) minZ = t.z;
    if (t.z > maxZ) maxZ = t.z;
  }
  const meta = {
    name: 'Test V7 Siberia',
    type: 'baselayer',
    version: '3.0.4',
    format: 'webp',
    minzoom: String(minZ),
    maxzoom: String(maxZ),
    tile_count: String(tiles.length),
    bounds: '-180,-85,180,85',
    center: '86.0873,55.3550,10',
    attribution: ODBL_ATTRIBUTION,
    ...metaOverrides
  };
  const insM = db.prepare('INSERT INTO metadata (name, value) VALUES (?, ?)');
  for (const [k, v] of Object.entries(meta)) {
    if (v !== null) insM.run(k, v);
  }
  db.close();
}

// ============================================================================
// BUG-060 & PERF-012: Upfront proxy validation, fatal abort, fail-fast breaker
// ============================================================================
test('BUG-060 + PERF-012: upfront proxy validation, fatal isLocalCacheError/isProxyError abort, and <5s unreachable-proxy circuit breaker', async (t) => {
  const dir = makeTempDir('dd-v7-bug060-');
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  const bigPlan = Array.from({ length: 40 }, (_, i) => ({ z: 6, x: i % 64, y: 20 }));

  // 1. Malformed HTTP_PROXY / HTTPS_PROXY fails upfront BEFORE iterating any tile
  const origHttps = process.env.HTTPS_PROXY;
  const origHttp = process.env.HTTP_PROXY;
  const origNoProxy = process.env.NO_PROXY;
  try {
    process.env.HTTPS_PROXY = 'not-a-valid-proxy-url';
    process.env.HTTP_PROXY = '';
    process.env.NO_PROXY = '';
    await assert.rejects(
      () => mbtiles.main([
        '--format', 'png',
        '--out', path.join(dir, 'bad-proxy.mbtiles'),
        '--cache', path.join(dir, 'c-badproxy'),
        '--tile-url', 'https://tiles.example.test/{z}/{x}/{y}.png'
      ], { plan: bigPlan, delayMs: 0, failDelayMs: 0 }),
      /proxy/i,
      'Malformed HTTPS_PROXY must fail upfront before tile loop'
    );

    // 2. Unreachable proxy (HTTPS_PROXY=http://127.0.0.1:1) trips fail-fast circuit breaker in <5s (<< 40 tiles)
    process.env.HTTPS_PROXY = 'http://127.0.0.1:1';
    process.env.HTTP_PROXY = 'http://127.0.0.1:1';
    const t0 = Date.now();
    const breakerRes = await mbtiles.main([
      '--format', 'png',
      '--out', path.join(dir, 'dead-proxy.mbtiles'),
      '--cache', path.join(dir, 'c-deadproxy'),
      '--tile-url', 'https://tiles.example.test/{z}/{x}/{y}.png'
    ], { plan: bigPlan, delayMs: 0, failDelayMs: 50 });
    const elapsedMs = Date.now() - t0;
    assert.equal(breakerRes.replaced, false);
    assert.equal(breakerRes.exitCode, 1);
    assert.ok(elapsedMs < 5000, `Circuit breaker must fail in <5000ms, took ${elapsedMs}ms`);
    assert.ok(breakerRes.failed <= 3, `Circuit breaker must trip after <=3 consecutive proxy failures, got failed=${breakerRes.failed}`);
  } finally {
    if (origHttps === undefined) delete process.env.HTTPS_PROXY; else process.env.HTTPS_PROXY = origHttps;
    if (origHttp === undefined) delete process.env.HTTP_PROXY; else process.env.HTTP_PROXY = origHttp;
    if (origNoProxy === undefined) delete process.env.NO_PROXY; else process.env.NO_PROXY = origNoProxy;
  }

  // 3. Fatal isLocalCacheError aborts loop immediately on first tile instead of trying all 40 tiles
  let hits = 0;
  const server = http.createServer((req, res) => {
    hits++;
    res.writeHead(200, { 'Content-Type': 'image/png' });
    res.end(makePngEx());
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  t.after(() => server.close());
  const blockedCache = path.join(dir, 'blocked-cache');
  fs.mkdirSync(path.join(blockedCache, '6'), { recursive: true });
  fs.writeFileSync(path.join(blockedCache, '6', '0'), 'regular-file-blocking-dir');

  const cacheAbortRes = await mbtiles.main([
    '--format', 'png',
    '--out', path.join(dir, 'cache-abort.mbtiles'),
    '--cache', blockedCache,
    '--tile-url', `http://127.0.0.1:${server.address().port}/{z}/{x}/{y}.png`
  ], { plan: bigPlan, delayMs: 0, failDelayMs: 0 });
  assert.equal(cacheAbortRes.replaced, false);
  assert.equal(hits, 1, `Fatal isLocalCacheError must abort after 1 tile, saw ${hits} HTTP fetches`);
  assert.equal(cacheAbortRes.failed, 1);
});

// ============================================================================
// BUG-061: --allow-partial MUST NOT overwrite existing archive with 0 tiles
// ============================================================================
test('BUG-061: --allow-partial refuses to overwrite existing valid archive when writtenTileCount == 0', async (t) => {
  const dir = makeTempDir('dd-v7-bug061-');
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  const outDb = path.join(dir, 'existing.mbtiles');
  seedValidV7Archive(outDb, [{ z: 6, x: 45, y: 20, buf: makeVp8Webp() }], { format: 'webp' });
  const beforeBytes = fs.readFileSync(outDb);

  const res = await mbtiles.main([
    '--format', 'png',
    '--allow-partial',
    '--out', outDb,
    '--cache', path.join(dir, 'empty-cache')
  ], {
    plan: [{ z: 6, x: 1, y: 1 }],
    downloadTile: async () => { throw new Error('ALL_DOWN'); },
    delayMs: 0,
    failDelayMs: 0
  });

  assert.equal(res.replaced, false, 'Must refuse to replace existing archive when 0 tiles written');
  assert.equal(res.written, 0);
  assert.equal(res.exitCode, 1, 'Must return non-zero exitCode when 0 tiles written');
  assert.equal(Buffer.compare(fs.readFileSync(outDb), beforeBytes), 0, 'Existing archive bytes must remain completely intact');
});

// ============================================================================
// BUG-062 + PROTO-008 + PROTO-009: ISO/IEC 15948 PNG, offline/online stub split, native WebP HTTP+cache
// ============================================================================
test('BUG-062 + PROTO-008 + PROTO-009: ISO/IEC 15948 PNG CRC/IDAT/PLTE/chunk rules, offline/online stub split, ceilings, and native WebP HTTP+cache', async (t) => {
  const dir = makeTempDir('dd-v7-pngwebp-');
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  // 1. BUG-020: Valid 2049/6725/6987-byte PNGs pass BOTH offline and online (rejectHttpStubs: true)
  // validation (byte-size-only filtering is prohibited); exact SHA-256 stub set rejects only matching digests.
  for (const stubSize of [2049, 6725, 6987]) {
    const validPng = makePngEx({ totalLen: stubSize });
    assert.equal(validPng.length, stubSize);
    assert.equal(mbtiles.isValidPngBuffer(validPng), true, `Offline PNG of ${stubSize} B must be accepted`);
    assert.equal(mbtiles.isValidPngBuffer(validPng, { rejectHttpStubs: false }), true);
    assert.equal(mbtiles.isValidPngBuffer(validPng, { rejectHttpStubs: true }), true, `BUG-020: structurally valid ${stubSize} B PNG must NOT be rejected by byte size alone`);
  }
  const png600KiB = makePngEx({ totalLen: 600 * 1024 });
  assert.equal(mbtiles.isValidPngBuffer(png600KiB), true, '600 KiB valid PNG must be accepted (ceiling aligned to TileValidation 1 MiB)');
  const png1024 = makePngEx({ width: 1024, height: 1024 });
  assert.equal(mbtiles.isValidPngBuffer(png1024), true, '1024x1024 valid PNG must be accepted (ceiling aligned to TileValidation 1024px)');

  // 2. ISO/IEC 15948 rejections: 0-byte IDAT, <6B IDAT, bad IDAT CRC, bad PLTE CRC, PLTE on grayscale 0/4, oversized PLTE, unknown critical chunk, lowercase 3rd reserved byte
  assert.equal(mbtiles.isValidPngBuffer(makePngEx({ idatLen: 0, extraBeforeIdat: [makePngChunk('tEXt', Buffer.alloc(16, 0x41))] })), false, '0-byte IDAT must fail');
  assert.equal(mbtiles.isValidPngBuffer(makePngEx({ idatLen: 4, extraBeforeIdat: [makePngChunk('tEXt', Buffer.alloc(16, 0x41))] })), false, '<6B IDAT must fail');
  assert.equal(mbtiles.isValidPngBuffer(makePngEx({ badIdatCrc: true })), false, 'Corrupt IDAT CRC-32 must fail');
  assert.equal(mbtiles.isValidPngBuffer(makePngEx({ colorType: 3, bitDepth: 8, pltePayload: Buffer.from([1, 2, 3, 4, 5, 6]), badPlteCrc: true })), false, 'Corrupt PLTE CRC-32 must fail');
  assert.equal(mbtiles.isValidPngBuffer(makePngEx({ colorType: 0, bitDepth: 8, pltePayload: Buffer.from([1, 2, 3]) })), false, 'PLTE in grayscale colorType=0 must fail');
  assert.equal(mbtiles.isValidPngBuffer(makePngEx({ colorType: 4, bitDepth: 8, pltePayload: Buffer.from([1, 2, 3]) })), false, 'PLTE in grayscale+alpha colorType=4 must fail');
  assert.equal(mbtiles.isValidPngBuffer(makePngEx({ colorType: 3, bitDepth: 1, pltePayload: Buffer.alloc(9, 1) })), false, 'PLTE with 3 entries (>2^1) for bitDepth=1 must fail');
  assert.equal(mbtiles.isValidPngBuffer(makePngEx({ colorType: 3, bitDepth: 1, pltePayload: Buffer.alloc(6, 1) })), true, 'PLTE with 2 entries (==2^1) for bitDepth=1 must pass');
  assert.equal(mbtiles.isValidPngBuffer(makePngEx({ extraBeforeIdat: [makePngChunk('CgBI', Buffer.alloc(4, 1))] })), false, 'Unknown critical chunk CgBI must fail');
  assert.equal(mbtiles.isValidPngBuffer(makePngEx({ extraBeforeIdat: [makePngChunk('tExt', Buffer.alloc(8, 0x41))] })), false, 'Lowercase reserved 3rd byte tExt must fail');
  assert.equal(mbtiles.isValidPngBuffer(makePngEx({ extraBeforeIdat: [makePngChunk('tEXt', Buffer.alloc(8, 0x41)), makePngChunk('gAMA', Buffer.alloc(4, 0))] })), true, 'Valid ancillary chunks tEXt/gAMA must pass');

  // 3. Native WebP HTTP download + .webp cache persistence and read-back
  const webpTile = makeVp8Webp(256, 256);
  let reqCount = 0;
  const server = http.createServer((req, res) => {
    reqCount++;
    res.writeHead(200, { 'Content-Type': 'image/webp' });
    res.end(webpTile);
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  t.after(() => server.close());

  const cacheDir = path.join(dir, 'webp-cache');
  const outDb = path.join(dir, 'native-webp.mbtiles');
  const res = await mbtiles.main([
    '--format', 'webp',
    '--out', outDb,
    '--cache', cacheDir,
    '--tile-url', `http://127.0.0.1:${server.address().port}/{z}/{x}/{y}.webp`
  ], {
    plan: [{ z: 6, x: 45, y: 20 }],
    detectWebpEncoder: () => null, // No cwebp needed when server delivers native WebP!
    delayMs: 0,
    failDelayMs: 0
  });
  assert.equal(res.replaced, true, 'Native WebP HTTP download must succeed');
  assert.equal(res.webpCount, 1);
  assert.equal(reqCount, 1);
  assert.equal(fs.existsSync(path.join(cacheDir, '6', '45', '20.webp')), true, 'WebP tile must persist with .webp extension');
  assert.equal(fs.existsSync(path.join(cacheDir, '6', '45', '20.png')), false, 'WebP tile must NOT be saved with .png extension');
  const cachedRead = mbtiles.readExistingTile(6, 45, 20, null, cacheDir, 'webp', false);
  assert.ok(cachedRead && mbtiles.detectTileFormat(cachedRead) === 'webp', 'Persisted .webp tile must read back cleanly from cache');
});

// ============================================================================
// PROTO-010: Full RFC 9649 §2.7 WebP validation
// ============================================================================
test('PROTO-010: isValidWebpBuffer enforces full RFC 9649 §2.7 VP8/VP8L payload, ANIM/ANMF/ALPH ordering & flags, and bounded frames', () => {
  // Valid fixtures
  assert.equal(mbtiles.isValidWebpBuffer(makeVp8Webp(256, 256)), true, 'Valid VP8 with first_part_size>0 and chunkSize>10 must pass');
  assert.equal(mbtiles.isValidWebpBuffer(buildRiff(makeVp8lChunk(256, 256, 6))), true, 'Valid 26B VP8L (chunkSize=6) must pass');
  const validVp8xAlphVp8 = buildRiff(Buffer.concat([
    makeVp8xChunk(256, 256, 0x10),
    makeAlphChunk(4),
    makeVp8Chunk(256, 256)
  ]));
  assert.equal(mbtiles.isValidWebpBuffer(validVp8xAlphVp8), true, 'Valid VP8X(alpha)+ALPH+VP8 must pass');

  // Invalid fixtures
  assert.equal(mbtiles.isValidWebpBuffer(makeVp8Webp(256, 256, { chunkSize: 10, firstPartSize: 0 })), false, 'Header-only VP8 (chunkSize=10) must fail');
  assert.equal(mbtiles.isValidWebpBuffer(makeVp8Webp(256, 256, { chunkSize: 12, firstPartSize: 0 })), false, 'VP8 with first_part_size=0 must fail');
  assert.equal(mbtiles.isValidWebpBuffer(buildRiff(makeVp8lChunk(256, 256, 5))), false, 'Header-only VP8L (chunkSize=5) must fail');
  assert.equal(
    mbtiles.isValidWebpBuffer(buildRiff(Buffer.concat([
      makeVp8xChunk(256, 256, 0x02),
      makeAnmfChunk(256, 256, [makeVp8lChunk(256, 256, 6)]),
      makeAnimChunk()
    ]))),
    false,
    'ANMF before ANIM must fail'
  );
  assert.equal(
    mbtiles.isValidWebpBuffer(buildRiff(Buffer.concat([
      makeVp8xChunk(256, 256, 0x02),
      makeAnimChunk(),
      makeAnmfChunk(256, 256, [makeAnimChunk(), makeVp8lChunk(256, 256, 6)])
    ]))),
    false,
    'Nested ANIM inside ANMF must fail'
  );
  assert.equal(
    mbtiles.isValidWebpBuffer(buildRiff(Buffer.concat([
      makeVp8xChunk(256, 256, 0x10),
      makeAlphChunk(0),
      makeVp8Chunk(256, 256)
    ]))),
    false,
    '0-byte ALPH chunk must fail'
  );
  assert.equal(
    mbtiles.isValidWebpBuffer(buildRiff(Buffer.concat([
      makeVp8xChunk(256, 256, 0x10),
      makeAlphChunk(4),
      makeAlphChunk(4),
      makeVp8Chunk(256, 256)
    ]))),
    false,
    'Duplicate ALPH chunk must fail'
  );
  assert.equal(
    mbtiles.isValidWebpBuffer(buildRiff(Buffer.concat([
      makeVp8xChunk(256, 256, 0x10),
      makeVp8Chunk(256, 256),
      makeAlphChunk(4)
    ]))),
    false,
    'ALPH after VP8 must fail'
  );
  assert.equal(
    mbtiles.isValidWebpBuffer(buildRiff(Buffer.concat([
      makeVp8xChunk(256, 256, 0x10),
      makeAlphChunk(4),
      makeVp8lChunk(256, 256, 6)
    ]))),
    false,
    'ALPH paired with VP8L must fail'
  );
  assert.equal(
    mbtiles.isValidWebpBuffer(buildRiff(Buffer.concat([
      makeVp8xChunk(256, 256, 0x00),
      makeAlphChunk(4),
      makeVp8Chunk(256, 256)
    ]))),
    false,
    'ALPH without VP8X alpha flag 0x10 must fail'
  );
  // Bounded ANMF count (> 256 frames rejected)
  const manyFrames = Array.from({ length: 260 }, () => makeAnmfChunk(16, 16, [makeVp8lChunk(16, 16, 6)]));
  assert.equal(
    mbtiles.isValidWebpBuffer(buildRiff(Buffer.concat([makeVp8xChunk(16, 16, 0x02), makeAnimChunk(), ...manyFrames]))),
    false,
    'Excessive ANMF frame count (>256) must fail'
  );
});

// ============================================================================
// BUG-063 + PROTO-011 + LEGAL-003: Plan continuity, ODbL URI, and --allow-legacy-shipped
// ============================================================================
test('BUG-063 + PROTO-011 + LEGAL-003: contiguous parent-closed plan, absent-zoom detection, ODbL URI enforcement, and --allow-legacy-shipped', async (t) => {
  const dir = makeTempDir('dd-v7-plan-');
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  // 1. buildTilePlan() has 0 orphans across z7..z16 and 0 horizontal gaps in z15/z16
  const plan = mbtiles.buildTilePlan();
  const cont = mbtiles.analyzePyramidContinuity(plan);
  assert.deepEqual(cont.orphansByZoom, {}, `buildTilePlan must have 0 orphans, got ${JSON.stringify(cont.orphansByZoom)}`);
  assert.deepEqual(cont.horizontalGapsByZoom, {}, `buildTilePlan must have 0 z15/z16 gaps, got ${JSON.stringify(cont.horizontalGapsByZoom)}`);
  assert.deepEqual(cont.missingZooms, [], `buildTilePlan must have 0 missing intermediate zooms`);

  // 2. analyzePyramidContinuity flags missing intermediate zoom levels (e.g., z6 + z8 without z7)
  const skippedZoomCont = mbtiles.analyzePyramidContinuity([
    { z: 6, x: 45, y: 20 },
    { z: 8, x: 180, y: 80 }
  ]);
  assert.deepEqual(skippedZoomCont.missingZooms, [7], 'Missing intermediate zoom 7 must be reported');
  assert.equal(skippedZoomCont.orphansByZoom[8], 1, 'z8 tile without z7 parent must be counted as orphan');

  // 3. verifyArchive enforces ODbL 1.0 URI by default AND rejects non-frozen archives even with allowLegacyShipped: true
  const uriLessDb = path.join(dir, 'uriless.mbtiles');
  const singlePlan = [{ z: 6, x: 45, y: 20 }];
  seedValidV7Archive(uriLessDb, [{ z: 6, x: 45, y: 20, buf: makeVp8Webp() }], {
    attribution: '© OpenStreetMap contributors (ODbL)'
  });
  const strictRes = mbtiles.verifyArchive(uriLessDb, singlePlan);
  assert.equal(strictRes.valid, false, 'URI-less attribution must fail strict verifyArchive() by default');
  const nonFrozenLegacyRes = mbtiles.verifyArchive(uriLessDb, singlePlan, { allowLegacyShipped: true });
  assert.equal(
    nonFrozenLegacyRes.valid,
    false,
    'Non-frozen URI-less archive must STILL fail even when allowLegacyShipped=true (legacy tolerance strictly gated on matchedFrozenLegacy)'
  );

  // 3b. Non-frozen archive with pyramid orphan MUST fail both strict and --allow-legacy-shipped (and --doctor)
  const orphanDb = path.join(dir, 'orphan.mbtiles');
  const orphanPlan = [{ z: 6, x: 45, y: 20 }, { z: 8, x: 180, y: 80 }];
  seedValidV7Archive(orphanDb, [
    { z: 6, x: 45, y: 20, buf: makeVp8Webp() },
    { z: 8, x: 180, y: 80, buf: makeVp8Webp() }
  ]);
  assert.equal(mbtiles.verifyArchive(orphanDb, orphanPlan).valid, false, 'Orphan archive must fail strict verifyArchive()');
  assert.equal(
    mbtiles.verifyArchive(orphanDb, orphanPlan, { allowLegacyShipped: true }).valid,
    false,
    'Non-frozen orphan archive must STILL fail even with allowLegacyShipped=true'
  );
  const docUriLessStrict = await mbtiles.main(['--doctor', '--out', uriLessDb], { plan: singlePlan, detectWebpEncoder: () => 'cwebp' });
  assert.equal(docUriLessStrict.ok, false, '--doctor without --allow-legacy-shipped must fail on URI-less archive');
  assert.equal(docUriLessStrict.exitCode, 1);
  assert.equal(docUriLessStrict.checks.find((c) => c.name === 'archive_file')?.status, 'FAIL');
  const docUriLessLegacy = await mbtiles.main(['--doctor', '--allow-legacy-shipped', '--out', uriLessDb], { plan: singlePlan, detectWebpEncoder: () => 'cwebp' });
  assert.equal(docUriLessLegacy.ok, false, '--doctor --allow-legacy-shipped must STILL fail on non-frozen URI-less archive');
  assert.equal(docUriLessLegacy.exitCode, 1);
  const docOrphanStrict = await mbtiles.main(['--doctor', '--out', orphanDb], { plan: orphanPlan, detectWebpEncoder: () => 'cwebp' });
  assert.equal(docOrphanStrict.ok, false, '--doctor without --allow-legacy-shipped must fail on orphan archive');
  assert.equal(docOrphanStrict.exitCode, 1);
  assert.equal(docOrphanStrict.checks.find((c) => c.name === 'pyramid_continuity')?.status, 'FAIL');

  // 4. Built archive writes ODbL 1.0 URI + copyright + fixthemap and passes strict verifyArchive()
  const builtDb = path.join(dir, 'built-odbl.mbtiles');
  const buildRes = await mbtiles.main(['--format', 'webp', '--out', builtDb, '--cache', path.join(dir, 'c-odbl')], {
    plan: singlePlan,
    downloadTile: async () => makeVp8Webp(),
    delayMs: 0,
    failDelayMs: 0
  });
  assert.equal(buildRes.replaced, true);
  const bdb = new DatabaseSync(builtDb, { readOnly: true });
  const attrRow = bdb.prepare("SELECT value FROM metadata WHERE name='attribution'").get();
  bdb.close();
  assert.match(attrRow.value, /opendatacommons\.org\/licenses\/odbl\/1-0\//i);
  assert.match(attrRow.value, /openstreetmap\.org\/copyright/i);
  assert.match(attrRow.value, /openstreetmap\.org\/fixthemap/i);
  const builtVer = mbtiles.verifyArchive(builtDb, singlePlan);
  assert.equal(builtVer.valid, true, `Freshly built archive must pass strict verifyArchive: ${builtVer.errors.join('; ')}`);

  // 5. Frozen shipped archive fails strict default verifyArchive(), passes --allow-legacy-shipped with warnings
  const strictShipped = runCli(['--verify-only', '--out', SHIPPED_DB]);
  assert.notEqual(strictShipped.status, 0, 'Frozen legacy shipped DB must fail strict default --verify-only');
  const legacyShipped = runCli(['--verify-only', '--allow-legacy-shipped', '--out', SHIPPED_DB]);
  assert.equal(legacyShipped.status, 0, `Frozen legacy shipped DB must pass --allow-legacy-shipped, stderr=${legacyShipped.stderr}`);
  assert.match(`${legacyShipped.stdout}\n${legacyShipped.stderr}`, /WARN/i, '--allow-legacy-shipped must emit WARN notice for frozen legacy state');
});

// ============================================================================
// BUG-064 + BUG-065 + SEC-014 + PROTO-006: --doctor, WAL/header pre-open, schema/DDL parity
// ============================================================================
test('BUG-064 + BUG-065 + SEC-014 + PROTO-006: exclusive flags, real --doctor checks, pre-open WAL rejection (0 sidecars), and MbtilesReader schema/DDL parity', async (t) => {
  const dir = makeTempDir('dd-v7-sec014-');
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
  const webp = makeVp8Webp();
  const plan1 = [{ z: 6, x: 45, y: 20 }];

  // 1. Mutually exclusive CLI flags rejected
  assert.throws(() => mbtiles.parseCliArgs(['--doctor', '--verify-only']), /mutually exclusive|combine/i);
  assert.throws(() => mbtiles.parseCliArgs(['--doctor', '--dry-run']), /mutually exclusive|combine/i);
  assert.throws(() => mbtiles.parseCliArgs(['--verify-only', '--dry-run']), /mutually exclusive|combine/i);

  // 2. WAL archive rejected BEFORE opening DatabaseSync (creating ZERO -wal/-shm sidecars!)
  const walDb = path.join(dir, 'wal.mbtiles');
  seedValidV7Archive(walDb, [{ z: 6, x: 45, y: 20, buf: webp }]);
  const wdb = new DatabaseSync(walDb);
  wdb.exec('PRAGMA journal_mode = WAL;');
  wdb.close();
  // Remove any sidecars left by creation so we verify verifyArchive creates 0 new sidecars!
  for (const sfx of ['-wal', '-shm', '-journal']) {
    if (fs.existsSync(walDb + sfx)) fs.unlinkSync(walDb + sfx);
  }
  const walRes = mbtiles.verifyArchive(walDb, plan1);
  assert.equal(walRes.valid, false, 'WAL-mode MBTiles archive must be rejected');
  assert.equal(fs.existsSync(`${walDb}-wal`), false, 'verifyArchive must NOT create -wal sidecar');
  assert.equal(fs.existsSync(`${walDb}-shm`), false, 'verifyArchive must NOT create -shm sidecar');

  // 3. --doctor exits non-zero on 0-byte, non-SQLite garbage, WAL, directory, and malformed proxy URL
  const zeroDb = path.join(dir, 'zero.mbtiles');
  fs.writeFileSync(zeroDb, Buffer.alloc(0));
  assert.notEqual(runCli(['--doctor', '--out', zeroDb]).status, 0, '--doctor must fail on 0-byte archive');
  const garbageDb = path.join(dir, 'garbage.mbtiles');
  fs.writeFileSync(garbageDb, 'NOT_SQLITE_GARBAGE_BYTES_0123456789');
  assert.notEqual(runCli(['--doctor', '--out', garbageDb]).status, 0, '--doctor must fail on garbage file');
  assert.notEqual(runCli(['--doctor', '--out', walDb]).status, 0, '--doctor must fail on WAL archive');
  assert.notEqual(runCli(['--doctor', '--out', dir]).status, 0, '--doctor must fail on directory');
  assert.notEqual(runCli(['--doctor', '--allow-legacy-shipped', '--out', SHIPPED_DB], { HTTPS_PROXY: ':::bad-proxy:::' }).status, 0, '--doctor must fail on malformed proxy URL');
  const docShippedStrict = runCli(['--doctor', '--out', SHIPPED_DB]);
  assert.notEqual(docShippedStrict.status, 0, '--doctor WITHOUT --allow-legacy-shipped must fail on frozen legacy shipped archive');
  assert.match(docShippedStrict.stdout, /\[FAIL\]\s+archive_file:/, '--doctor strict must print [FAIL] archive_file on frozen legacy shipped archive');
  assert.match(docShippedStrict.stdout, /\[FAIL\]\s+pyramid_continuity:/, '--doctor strict must check actual archive tiles and print [FAIL] pyramid_continuity on frozen legacy shipped archive');

  const docShippedLegacy = runCli(['--doctor', '--allow-legacy-shipped', '--out', SHIPPED_DB]);
  assert.equal(docShippedLegacy.status, 0, `--doctor --allow-legacy-shipped must exit 0 on frozen LEGAL-001 shipped archive, stdout=${docShippedLegacy.stdout}`);
  assert.match(docShippedLegacy.stdout, /\[WARN\]\s+archive_file:.*LEGAL-001/, '--doctor --allow-legacy-shipped must print [WARN] archive_file with LEGAL-001 warning details');
  assert.doesNotMatch(docShippedLegacy.stdout, /\[OK\s+\]\s+archive_file:/, '--doctor --allow-legacy-shipped must NOT hide legacy warnings under [OK  ] archive_file');
  assert.match(docShippedLegacy.stdout, /\[WARN\]\s+pyramid_continuity:.*LEGAL-001/, '--doctor --allow-legacy-shipped must print [WARN] pyramid_continuity with LEGAL-001 details');

  // Healthy compliant archive passes --doctor WITHOUT --allow-legacy-shipped with [OK  ]
  const healthyDocDb = path.join(dir, 'healthy-doctor.mbtiles');
  seedValidV7Archive(healthyDocDb, [{ z: 6, x: 45, y: 20, buf: webp }]);
  const docHealthy = await mbtiles.main(['--doctor', '--out', healthyDocDb], { plan: plan1, detectWebpEncoder: () => 'cwebp' });
  assert.equal(docHealthy.ok, true, 'Compliant ODbL+continuous archive must pass strict --doctor');
  assert.equal(docHealthy.exitCode, 0);
  assert.equal(docHealthy.checks.find((c) => c.name === 'archive_file')?.status, 'OK');
  assert.equal(docHealthy.checks.find((c) => c.name === 'pyramid_continuity')?.status, 'OK');

  // 4. Schema/DDL parity with MbtilesReader.kt
  // 4a. Missing mandatory unique index on tiles(zoom_level, tile_column, tile_row)
  const noIdxDb = path.join(dir, 'noidx.mbtiles');
  seedValidV7Archive(noIdxDb, [{ z: 6, x: 45, y: 20, buf: webp }], {}, `
    CREATE TABLE metadata (name TEXT PRIMARY KEY, value TEXT);
    CREATE TABLE tiles (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_data BLOB);
  `);
  assert.equal(mbtiles.verifyArchive(noIdxDb, plan1).valid, false, 'Missing unique tile_index must fail');

  // 4b. Non-INTEGER coordinate affinity (TEXT zoom_level)
  const textCoordDb = path.join(dir, 'textcoord.mbtiles');
  seedValidV7Archive(textCoordDb, [{ z: 6, x: 45, y: 20, buf: webp }], {}, `
    CREATE TABLE metadata (name TEXT PRIMARY KEY, value TEXT);
    CREATE TABLE tiles (zoom_level TEXT, tile_column INTEGER, tile_row INTEGER, tile_data BLOB);
    CREATE UNIQUE INDEX tile_index ON tiles (zoom_level, tile_column, tile_row);
  `);
  const textCoordVer = mbtiles.verifyArchive(textCoordDb, plan1, { quiet: true });
  assert.equal(textCoordVer.valid, false, 'Non-INTEGER tile coord column must fail');
  assert.ok(
    textCoordVer.errors.some((e) => /INTEGER|CREATE TABLE|schema|affinity/i.test(e)),
    `Expected explicit INTEGER/DDL schema error for TEXT zoom_level, got: ${JSON.stringify(textCoordVer.errors)}`
  );
  const { openSafeExistingMbtiles } = await import('./mbtiles/sqlite_schema.mjs');
  assert.equal(
    openSafeExistingMbtiles(textCoordDb),
    null,
    'openSafeExistingMbtiles must reject tiles table with TEXT coordinate affinity'
  );

  // 4c. Composite metadata PRIMARY KEY (name, value)
  const compPkDb = path.join(dir, 'comppk.mbtiles');
  seedValidV7Archive(compPkDb, [{ z: 6, x: 45, y: 20, buf: webp }], {}, `
    CREATE TABLE metadata (name TEXT, value TEXT, PRIMARY KEY (name, value));
    CREATE TABLE tiles (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_data BLOB);
    CREATE UNIQUE INDEX tile_index ON tiles (zoom_level, tile_column, tile_row);
  `);
  assert.equal(mbtiles.verifyArchive(compPkDb, plan1).valid, false, 'Composite metadata PRIMARY KEY must fail');

  // 4d. CHECK/DEFAULT DDL expressions forbidden
  const checkDdlDb = path.join(dir, 'checkddl.mbtiles');
  seedValidV7Archive(checkDdlDb, [{ z: 6, x: 45, y: 20, buf: webp }], {}, `
    CREATE TABLE metadata (name TEXT PRIMARY KEY, value TEXT DEFAULT 'x');
    CREATE TABLE tiles (zoom_level INTEGER CHECK(zoom_level >= 0), tile_column INTEGER, tile_row INTEGER, tile_data BLOB);
    CREATE UNIQUE INDEX tile_index ON tiles (zoom_level, tile_column, tile_row);
  `);
  assert.equal(mbtiles.verifyArchive(checkDdlDb, plan1).valid, false, 'CHECK/DEFAULT DDL must fail');

  // 4e. Extra column on tiles
  const extraColDb = path.join(dir, 'extracol.mbtiles');
  seedValidV7Archive(extraColDb, [{ z: 6, x: 45, y: 20, buf: webp }], {}, `
    CREATE TABLE metadata (name TEXT PRIMARY KEY, value TEXT);
    CREATE TABLE tiles (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_data BLOB, extra_col TEXT);
    CREATE UNIQUE INDEX tile_index ON tiles (zoom_level, tile_column, tile_row);
  `);
  assert.equal(mbtiles.verifyArchive(extraColDb, plan1).valid, false, 'Extra column on tiles must fail');

  // 4f. Empty fields in bounds/center (',,' / '-180,,180,90')
  const emptyBoundsDb = path.join(dir, 'emptybounds.mbtiles');
  seedValidV7Archive(emptyBoundsDb, [{ z: 6, x: 45, y: 20, buf: webp }], { bounds: '-180,,180,90' });
  assert.equal(mbtiles.verifyArchive(emptyBoundsDb, plan1).valid, false, 'Empty token in bounds must fail');
  const emptyCenterDb = path.join(dir, 'emptycenter.mbtiles');
  seedValidV7Archive(emptyCenterDb, [{ z: 6, x: 45, y: 20, buf: webp }], { center: ',,' });
  assert.equal(mbtiles.verifyArchive(emptyCenterDb, plan1).valid, false, 'Empty token in center must fail');

  // 4g. metadata.format='pbf' rejected even under --allow-mixed
  const pbfDb = path.join(dir, 'pbf.mbtiles');
  seedValidV7Archive(pbfDb, [
    { z: 6, x: 45, y: 20, buf: webp },
    { z: 6, x: 46, y: 20, buf: makePngEx() }
  ], { format: 'pbf' });
  assert.equal(
    mbtiles.verifyArchive(pbfDb, [{ z: 6, x: 45, y: 20 }, { z: 6, x: 46, y: 20 }], { allowMixed: true }).valid,
    false,
    "metadata.format='pbf' must fail even with --allow-mixed"
  );

  // 4h. SEC-014 + PERF-005 ordering: PRAGMA trusted_schema = OFF and sqlite_master check BEFORE PRAGMA integrity_check (redundant quick_check removed)
  const verifySrc = mbtiles.verifyArchive.toString();
  const idxTrusted = verifySrc.indexOf('trusted_schema');
  const idxMaster = verifySrc.indexOf('sqlite_master');
  const idxQuick = verifySrc.indexOf('quick_check');
  const idxInteg = verifySrc.indexOf('integrity_check');
  assert.ok(idxTrusted >= 0, 'verifyArchive must set PRAGMA trusted_schema = OFF');
  assert.ok(idxMaster > idxTrusted, 'sqlite_master allowlist must run after trusted_schema=OFF');
  assert.ok(idxInteg > idxMaster && idxQuick === -1, 'sqlite_master allowlist must run BEFORE PRAGMA integrity_check with redundant quick_check removed');

  // 4i. main() existingDb rejects hostile DB with VIEW/TRIGGER without reusing poisoned rows
  const hostileExisting = path.join(dir, 'hostile-existing.mbtiles');
  seedValidV7Archive(hostileExisting, [{ z: 6, x: 45, y: 20, buf: webp }]);
  const hdb = new DatabaseSync(hostileExisting);
  hdb.exec('CREATE TRIGGER evil_tr AFTER INSERT ON tiles BEGIN SELECT 1; END;');
  hdb.close();
  let dlCalled = 0;
  const rebuildRes = await mbtiles.main(['--format', 'webp', '--out', hostileExisting, '--cache', path.join(dir, 'c-hostile')], {
    plan: plan1,
    downloadTile: async () => { dlCalled++; return webp; },
    delayMs: 0,
    failDelayMs: 0
  });
  assert.equal(rebuildRes.replaced, true);
  assert.equal(dlCalled, 1, 'main() must refuse to reuse tiles from hostile existingDb with TRIGGER and re-fetch cleanly');
});

// ============================================================================
// PROTO-007: IPv6 NO_PROXY, final 429/503 attempt no-sleep, CONNECT cleanup
// ============================================================================
test('PROTO-007: IPv6 NO_PROXY normalization, no sleep after final 429/503 attempt, and CONNECT socket lifecycle', async (t) => {
  const dir = makeTempDir('dd-v7-proto007-');
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  // 1. IPv6 NO_PROXY rules
  assert.equal(
    mbtiles.resolveProxyForUrl('http://[::1]:8080/6/1/2.png', { HTTP_PROXY: 'http://127.0.0.1:9999', NO_PROXY: '[::1]:8080' }),
    null,
    'NO_PROXY=[::1]:8080 must match http://[::1]:8080'
  );
  assert.equal(
    mbtiles.resolveProxyForUrl('http://[::1]:8080/6/1/2.png', { HTTP_PROXY: 'http://127.0.0.1:9999', NO_PROXY: '[::1]' }),
    null,
    'NO_PROXY=[::1] must match http://[::1]:8080'
  );
  assert.equal(
    mbtiles.resolveProxyForUrl('http://[::1]:8080/6/1/2.png', { HTTP_PROXY: 'http://127.0.0.1:9999', NO_PROXY: '::1' }),
    null,
    'Unbracketed NO_PROXY=::1 must match http://[::1]:8080'
  );
  assert.equal(
    mbtiles.resolveProxyForUrl('http://[::1]:8080/6/1/2.png', { HTTP_PROXY: 'http://127.0.0.1:9999', NO_PROXY: '[::1]:9090' }),
    'http://127.0.0.1:9999',
    'Port-mismatched NO_PROXY=[::1]:9090 must NOT bypass proxy for :8080'
  );

  // 2. Final 429 attempt with Retry-After: 12 must NOT sleep 12s after attempt 3 fails
  let reqs = 0;
  const server429 = http.createServer((req, res) => {
    reqs++;
    // Use no Retry-After on attempts 1-2 (1.5s + 3s = 4.5s), 12s on final attempt 3!
    const headers = reqs >= 3 ? { 'Retry-After': '12' } : {};
    res.writeHead(429, headers);
    res.end();
  });
  await new Promise((resolve) => server429.listen(0, '127.0.0.1', resolve));
  t.after(() => server429.close());

  const t0 = Date.now();
  const res429 = await mbtiles.main([
    '--format', 'png',
    '--out', path.join(dir, 'r429.mbtiles'),
    '--cache', path.join(dir, 'c-429'),
    '--tile-url', `http://127.0.0.1:${server429.address().port}/{z}/{x}/{y}.png`
  ], { plan: [{ z: 6, x: 1, y: 1 }], delayMs: 0, failDelayMs: 0 });
  const elapsed = Date.now() - t0;
  assert.equal(res429.replaced, false);
  assert.equal(reqs, 3);
  assert.ok(elapsed < 8000, `Final 429 attempt must NOT sleep on Retry-After=12s (elapsed=${elapsed}ms)`);

  // 3. Real local 127.0.0.1:0 HTTP CONNECT tunnel exercising all three CONNECT lifecycle fixes:
  //    (a) Late CONNECT socket destruction when already settled before CONNECT completes;
  //    (b) Buffered `head` bytes after HTTP/1.1 200 Connection Established\r\n\r\n forwarded via socket.unshift(head);
  //    (c) Clean tunneled socket destruction/closure when tunneled HTTPS request resolves (closeSocketOnResolve).
  const { cert, key } = makeLocalTlsCert();
  const webpTile = makeVp8Webp(256, 256);
  const tlsServerSockets = new Set();
  // Use a real keep-alive TLS origin server that does NOT send FIN after Content-Length completes,
  // so ONLY client-side closeSocketOnResolve (activeSocket.destroy()) closes the CONNECT tunnel!
  const httpsServer = tls.createServer({ cert, key }, (srvSock) => {
    tlsServerSockets.add(srvSock);
    srvSock.on('close', () => tlsServerSockets.delete(srvSock));
    srvSock.on('error', () => { /* ignore client RST on destroy */ });
    srvSock.once('data', () => {
      const hdr =
        `HTTP/1.1 200 OK\r\n` +
        `Content-Type: image/webp\r\n` +
        `Content-Length: ${webpTile.length}\r\n` +
        `Connection: keep-alive\r\n\r\n`;
      srvSock.write(Buffer.concat([Buffer.from(hdr, 'ascii'), webpTile]));
    });
  });
  await new Promise((resolve) => httpsServer.listen(0, '127.0.0.1', resolve));
  const httpsPort = httpsServer.address().port;

  let proxyMode = 'normal';
  const proxySockets = new Set();
  let lastProxyConnectLine = '';
  let lastProxyClosed = null;
  let resolveLastProxyClosed = null;
  let lastPostConnectBytes = 0;

  const resetProxyTracker = () => {
    lastProxyConnectLine = '';
    lastPostConnectBytes = 0;
    lastProxyClosed = new Promise((resolve) => { resolveLastProxyClosed = resolve; });
  };

  const proxyServer = net.createServer((clientSock) => {
    proxySockets.add(clientSock);
    const closedResolver = resolveLastProxyClosed;
    let upstream = null;
    clientSock.on('close', () => {
      proxySockets.delete(clientSock);
      if (upstream && !upstream.destroyed) upstream.destroy();
      if (closedResolver) closedResolver(true);
    });
    clientSock.on('error', () => { /* ignore test teardown RSTs */ });
    clientSock.once('data', (chunk) => {
      lastProxyConnectLine = chunk.toString('utf8').split('\r\n')[0];
      if (proxyMode === 'hang') {
        // Hold tunnel open without replying to exercise real timeout teardown
        return;
      }
      if (proxyMode === 'late-connect') {
        clientSock.on('data', (postChunk) => { lastPostConnectBytes += postChunk.length; });
        clientSock.write('HTTP/1.1 200 Connection Established\r\n\r\n');
        return;
      }
      upstream = net.connect(httpsPort, '127.0.0.1', () => {
        if (proxyMode === 'head-alert') {
          // Send 200 + 7-byte TLS 1.2 Fatal Alert (handshake_failure = 40) in ONE TCP write,
          // then pipe subsequent bytes to the real HTTPS server. If socket.unshift(head) is
          // missing/reverted, the alert is dropped and the piped HTTPS handshake falsely succeeds!
          const tlsFatalAlert = Buffer.from([0x15, 0x03, 0x03, 0x00, 0x02, 0x02, 0x28]);
          clientSock.write(Buffer.concat([Buffer.from('HTTP/1.1 200 Connection Established\r\n\r\n'), tlsFatalAlert]));
        } else {
          clientSock.write('HTTP/1.1 200 Connection Established\r\n\r\n');
        }
        clientSock.pipe(upstream);
        upstream.pipe(clientSock);
      });
      upstream.on('error', () => clientSock.destroy());
    });
  });
  await new Promise((resolve) => proxyServer.listen(0, '127.0.0.1', resolve));
  const proxyPort = proxyServer.address().port;

  const caAgent = new https.Agent({ ca: cert, keepAlive: true });
  t.after(() => {
    caAgent.destroy();
    for (const s of proxySockets) s.destroy();
    for (const s of tlsServerSockets) s.destroy();
    proxyServer.close();
    httpsServer.close();
  });

  const proxyEnv = { HTTPS_PROXY: `http://127.0.0.1:${proxyPort}`, NO_PROXY: '' };
  const waitClosed = (ms) => Promise.race([
    lastProxyClosed,
    new Promise((resolve) => setTimeout(() => resolve(false), ms))
  ]);

  // 3c. Clean tunneled socket closure on resolve (closeSocketOnResolve) through unresolvable DNS name
  //     (proves request genuinely traversed CONNECT tunnel and destroyed tunnel socket synchronously on resolve!)
  proxyMode = 'normal';
  resetProxyTracker();
  const connectCache = path.join(dir, 'c-connect');
  let resolvedConnectSock = null;
  const origAddForResolve = http.globalAgent.addRequest;
  http.globalAgent.addRequest = function captureResolveConnect(req, opts) {
    if (req.method === 'CONNECT') {
      req.prependOnceListener('connect', (_res, sock) => { resolvedConnectSock = sock; });
    }
    return origAddForResolve.call(this, req, opts);
  };
  let dlBuf;
  try {
    dlBuf = await fetcher.downloadTile(6, 45, 20, connectCache, caAgent, {
      tileUrl: `https://tiles.local.test:${httpsPort}/{z}/{x}/{y}.webp`,
      env: proxyEnv
    });
  } finally {
    http.globalAgent.addRequest = origAddForResolve;
  }
  assert.ok(resolvedConnectSock !== null, 'Must capture real CONNECT tunnel socket during downloadTile');
  assert.equal(
    resolvedConnectSock.destroyed,
    true,
    'Tunneled socket must be destroyed synchronously upon resolve (closeSocketOnResolve)'
  );
  assert.equal(Buffer.compare(dlBuf, webpTile), 0, 'Tunneled HTTPS downloadTile must return exact WebP tile');
  assert.equal(lastProxyConnectLine, `CONNECT tiles.local.test:${httpsPort} HTTP/1.1`);
  assert.equal(fs.existsSync(path.join(connectCache, '6', '45', '20.webp')), true);
  assert.equal(
    await waitClosed(500),
    true,
    'Proxy must observe immediate closure of destroyed CONNECT tunnel socket'
  );

  // Also verify IP-literal HTTPS target via CONNECT does not crash with ERR_INVALID_ARG_VALUE on TLS SNI
  assert.equal(typeof fetcher.fetchUrl, 'function', 'fetcher.fetchUrl must be exported for CONNECT tunnel testing');
  resetProxyTracker();
  const ipBuf = await fetcher.fetchUrl(
    `https://127.0.0.1:${httpsPort}/6/45/20.webp`, 6, 45, 20, caAgent, undefined, proxyEnv
  );
  assert.equal(Buffer.compare(ipBuf, webpTile), 0, 'IP-literal HTTPS over CONNECT must succeed without SNI error');
  assert.equal(await waitClosed(500), true, 'IP-literal tunneled socket must close immediately on resolve');

  // 3b. Buffered `head` bytes right after CONNECT 200 MUST be forwarded via socket.unshift(head)
  proxyMode = 'head-alert';
  resetProxyTracker();
  await assert.rejects(
    () => fetcher.fetchUrl(`https://tiles.local.test:${httpsPort}/6/45/20.webp`, 6, 45, 20, caAgent, undefined, proxyEnv),
    /alert|handshake|ERR_SSL/i,
    'Buffered head bytes after HTTP/1.1 200 Connection Established must be unshifted into TLS stream, not dropped'
  );
  assert.equal(await waitClosed(500), true, 'Failed CONNECT TLS socket must be closed cleanly');

  // 3a. Late CONNECT socket destruction when request already settled before CONNECT listener executes
  proxyMode = 'late-connect';
  resetProxyTracker();
  let capturedLateSock = null;
  const origAddRequest = http.globalAgent.addRequest;
  http.globalAgent.addRequest = function wrappedAddRequest(req, opts) {
    if (req.method === 'CONNECT') {
      req.prependOnceListener('connect', (_res, sock) => {
        capturedLateSock = sock;
        // Settle fetchUrl via error right before fetchUrl's own 'connect' listener runs
        req.emit('error', new Error('simulated pre-connect timeout settlement'));
      });
    }
    return origAddRequest.call(this, req, opts);
  };
  try {
    await assert.rejects(
      () => fetcher.fetchUrl(`https://tiles.local.test:${httpsPort}/6/45/20.webp`, 6, 45, 20, caAgent, undefined, proxyEnv),
      /simulated pre-connect timeout settlement/i
    );
  } finally {
    http.globalAgent.addRequest = origAddRequest;
  }
  assert.ok(capturedLateSock !== null, 'Test must have captured real CONNECT socket');
  assert.equal(capturedLateSock.destroyed, true, 'Late CONNECT handler must immediately destroy socket when already settled');
  assert.equal(await waitClosed(500), true, 'Proxy must observe immediate closure of late CONNECT socket');
  assert.equal(lastPostConnectBytes, 0, 'Late CONNECT handler must NOT start an orphaned TLS handshake after settlement');

  // Also verify hanging CONNECT proxy tears down cleanly on real timeout
  proxyMode = 'hang';
  resetProxyTracker();
  await assert.rejects(
    () => fetcher.fetchUrl(
      `https://tiles.local.test:${httpsPort}/6/45/20.webp`, 6, 45, 20, caAgent, undefined, proxyEnv,
      { totalTimeoutMs: 120, socketTimeoutMs: 120 }
    ),
    /timeout/i
  );
  assert.equal(await waitClosed(500), true, 'Timed-out CONNECT socket must close cleanly');
});

// ============================================================================
// SEC-015: readExistingTile validates --cache root & ancestors against symlinks
// ============================================================================
test('SEC-015: readExistingTile refuses symlinked/junctioned --cache root and ancestor directories', (t) => {
  const dir = makeTempDir('dd-v7-sec015-');
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  const realDir = path.join(dir, 'real-cache');
  fs.mkdirSync(path.join(realDir, '6', '45'), { recursive: true });
  fs.writeFileSync(path.join(realDir, '6', '45', '20.png'), makePngEx());

  // 1. Direct symlinked cache root
  const symRoot = path.join(dir, 'sym-cache');
  fs.symlinkSync(realDir, symRoot, process.platform === 'win32' ? 'junction' : 'dir');
  assert.equal(
    mbtiles.readExistingTile(6, 45, 20, null, symRoot, 'png', false),
    null,
    'readExistingTile must refuse symlinked/junctioned --cache root'
  );

  // 2. Symlinked intermediate zoom/x subdir inside normal cache root
  const mixedRoot = path.join(dir, 'mixed-cache');
  fs.mkdirSync(path.join(mixedRoot, '6'), { recursive: true });
  fs.symlinkSync(path.join(realDir, '6', '45'), path.join(mixedRoot, '6', '45'), process.platform === 'win32' ? 'junction' : 'dir');
  assert.equal(
    mbtiles.readExistingTile(6, 45, 20, null, mixedRoot, 'png', false),
    null,
    'readExistingTile must refuse symlinked ancestor directory under --cache'
  );
});

// ============================================================================
// SEC-024: DRIVEDECK_TILE_USER_AGENT CR/LF/NUL validation + --help before URL validation
// ============================================================================
test('SEC-024: validates DRIVEDECK_TILE_USER_AGENT for CR/LF/NUL and allows --help even when DRIVEDECK_TILE_URL is invalid', () => {
  const origUrl = process.env.DRIVEDECK_TILE_URL;
  const origUa = process.env.DRIVEDECK_TILE_USER_AGENT;
  try {
    process.env.DRIVEDECK_TILE_URL = 'https://tile.openstreetmap.org/{z}/{x}/{y}.png';
    process.env.DRIVEDECK_TILE_USER_AGENT = '';
    const helpCli = mbtiles.parseCliArgs(['--help']);
    assert.equal(helpCli.help, true, '--help must parse cleanly even when DRIVEDECK_TILE_URL is forbidden/invalid');
    const helpRun = runCli(['--help'], { DRIVEDECK_TILE_URL: 'not-a-url' });
    assert.equal(helpRun.status, 0, 'CLI --help must exit 0 even with invalid DRIVEDECK_TILE_URL');

    process.env.DRIVEDECK_TILE_URL = '';
    for (const badUa of ['BadUA\r\nX-Injected: 1', 'BadUA\nEvil', 'BadUA\rCarriage']) {
      process.env.DRIVEDECK_TILE_USER_AGENT = badUa;
      assert.throws(
        () => mbtiles.parseCliArgs([]),
        /control|user-agent/i,
        `DRIVEDECK_TILE_USER_AGENT with CR/LF must be rejected`
      );
    }
    // Win32 SetEnvironmentVariableW truncates NUL in process.env, so test NUL via injected env & CLI arg
    assert.throws(
      () => mbtiles.parseCliArgs([], { DRIVEDECK_TILE_USER_AGENT: 'BadUA\x00Null' }),
      /control|user-agent/i,
      'DRIVEDECK_TILE_USER_AGENT with NUL must be rejected'
    );
    assert.throws(
      () => mbtiles.parseCliArgs(['--user-agent', 'BadUA\x00Null']),
      /control|user-agent/i,
      '--user-agent with NUL must be rejected'
    );
  } finally {
    if (origUrl === undefined) delete process.env.DRIVEDECK_TILE_URL; else process.env.DRIVEDECK_TILE_URL = origUrl;
    if (origUa === undefined) delete process.env.DRIVEDECK_TILE_USER_AGENT; else process.env.DRIVEDECK_TILE_USER_AGENT = origUa;
  }
});

// ============================================================================
// BUG-132: Deduplicate plan keys and never mutate global process.exitCode in library exports
// ============================================================================
test('BUG-132: deduplicates options.plan before counting/writing tile_count and library exports never mutate process.exitCode', async (t) => {
  const dir = makeTempDir('dd-v7-bug132-');
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
  const webp = makeVp8Webp();

  const outDb = path.join(dir, 'dedup.mbtiles');
  const dupPlan = [
    { z: 6, x: 45, y: 20 },
    { z: 6, x: 45, y: 20 },
    { z: 6, x: 46, y: 20 }
  ];
  const res = await mbtiles.main(['--format', 'webp', '--out', outDb, '--cache', path.join(dir, 'c-dedup')], {
    plan: dupPlan,
    downloadTile: async () => webp,
    delayMs: 0,
    failDelayMs: 0
  });
  assert.equal(res.replaced, true);
  assert.equal(res.written, 2, 'Duplicate plan entries must be deduplicated to 2 unique tiles');
  const db = new DatabaseSync(outDb, { readOnly: true });
  const metaCount = db.prepare("SELECT value FROM metadata WHERE name='tile_count'").get().value;
  const actualCount = db.prepare('SELECT COUNT(*) AS c FROM tiles').get().c;
  db.close();
  assert.equal(Number(metaCount), actualCount, 'metadata.tile_count must equal unique DB rows');
  assert.equal(actualCount, 2);

  // Library exports must NOT mutate global process.exitCode
  process.exitCode = 0;
  const badVer = mbtiles.verifyArchive(path.join(dir, 'nonexistent.mbtiles'), [{ z: 6, x: 45, y: 20 }]);
  assert.equal(badVer.valid, false);
  assert.equal(badVer.exitCode, 1);
  assert.equal(process.exitCode, 0, 'verifyArchive() must NOT mutate global process.exitCode');

  const failMain = await mbtiles.main(['--verify-only', '--out', path.join(dir, 'nonexistent.mbtiles')], {
    plan: [{ z: 6, x: 45, y: 20 }]
  });
  assert.equal(failMain.exitCode, 1);
  assert.equal(process.exitCode, 0, 'main() library call must NOT mutate global process.exitCode');
});

// ============================================================================
// BUG-133: NTFS ADS / illegal colon guard + >260 char extended-length path support
// ============================================================================
test('BUG-133: rejects NTFS ADS/colon payloads (NUL:stream, CON:ads, file:ads) and supports extended-length paths >260 chars', (t) => {
  const dir = makeTempDir('dd-v7-bug133-');
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  for (const bad of [
    'NUL:stream', 'CON:ads', 'foo.mbtiles:hidden', path.join(dir, 'out.mbtiles:ads'),
    '\\\\.\\PhysicalDrive0', '\\\\?\\GLOBALROOT\\Device\\Harddisk0',
    'CON .txt', 'NUL .mbtiles', 'AUX   .db', 'COM1 .mbtiles', path.join(dir, 'LPT9 .mbtiles')
  ]) {
    assert.throws(
      () => mbtiles.parseCliArgs(['--out', bad]),
      /reserved|device|colon|ads|namespace/i,
      `Disallowed path '${bad}' must be rejected`
    );
  }
  assert.doesNotThrow(
    () => mbtiles.parseCliArgs(['--out', path.join(dir, 'console.mbtiles')]),
    'Non-reserved filename console.mbtiles must remain allowed'
  );

  if (process.platform === 'win32') {
    const driveRoot = path.parse(dir).root; // e.g. C:\
    const validExt = `\\\\?\\${driveRoot}Temp\\valid.mbtiles`;
    assert.doesNotThrow(() => mbtiles.parseCliArgs(['--out', validExt]), 'Validated \\\\?\\<Drive>:\\ path must be permitted');

    // Deep >260 char local path should be accepted by parseCliArgs and verifyArchive/main
    const seg = 'long_segment_1234567890_abcdef';
    const deepDir = path.join(dir, seg, seg, seg, seg, seg, seg, seg);
    const deepFile = path.join(deepDir, 'deep.mbtiles');
    assert.ok(deepFile.length > 260, `Expected path length > 260, got ${deepFile.length}`);
    assert.doesNotThrow(() => mbtiles.parseCliArgs(['--out', deepFile]));
    const longFsDir = `\\\\?\\${deepDir}`;
    fs.mkdirSync(longFsDir, { recursive: true });
    seedValidV7Archive(`\\\\?\\${deepFile}`, [{ z: 6, x: 45, y: 20, buf: makeVp8Webp() }]);
    const deepVer = mbtiles.verifyArchive(deepFile, [{ z: 6, x: 45, y: 20 }]);
    assert.equal(deepVer.valid, true, `verifyArchive must support >260 char Windows paths: ${deepVer.errors.join('; ')}`);
  }
});

// ============================================================================
// CONCURRENCY-028: busy_timeout, fsync, lock/retry atomic replace, SIGINT/SIGTERM cleanup
// ============================================================================
test('CONCURRENCY-028: sets busy_timeout, fsyncs staging DB, handles concurrent builds, and cleans .tmp on SIGTERM/SIGINT', async (t) => {
  const dir = makeTempDir('dd-v7-conc028-');
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  // 1. Source/verifier checks for busy_timeout and fsync
  const verifySrc = mbtiles.verifyArchive.toString();
  assert.match(verifySrc, /busy_timeout/i, 'verifyArchive must configure SQLite busy_timeout');

  // 2. Concurrent builds targeting the same output archive must both succeed cleanly or fail gracefully with 0 corrupt files / 0 leftover .tmp/.lock
  const sharedOut = path.join(dir, 'shared.mbtiles');
  const webp = makeVp8Webp();
  const plan = [{ z: 6, x: 45, y: 20 }, { z: 6, x: 46, y: 20 }];
  const [r1, r2] = await Promise.all([
    mbtiles.main(['--format', 'webp', '--out', sharedOut, '--cache', path.join(dir, 'c1')], {
      plan, downloadTile: async () => webp, delayMs: 5, failDelayMs: 0
    }),
    mbtiles.main(['--format', 'webp', '--out', sharedOut, '--cache', path.join(dir, 'c2')], {
      plan, downloadTile: async () => webp, delayMs: 5, failDelayMs: 0
    })
  ]);
  assert.equal(r1.replaced, true, 'Concurrent build 1 must complete cleanly via lock/retry');
  assert.equal(r2.replaced, true, 'Concurrent build 2 must complete cleanly via lock/retry');
  assert.equal(mbtiles.verifyArchive(sharedOut, plan).valid, true, 'Final concurrent archive must be 100% valid');
  const leftovers = fs.readdirSync(dir).filter((f) => f.endsWith('.tmp') || f.endsWith('.lock') || f.endsWith('.bak'));
  assert.deepEqual(leftovers, [], `No leftover .tmp/.lock/.bak files allowed, found: ${leftovers}`);

  // 3. SIGINT/SIGTERM cleanup handlers are registered during build and removed cleanly on exit
  const sigOut = path.join(dir, 'sig.mbtiles');
  const sigCache = path.join(dir, 'c-sig');
  const beforeSigint = process.listenerCount('SIGINT');
  const beforeSigterm = process.listenerCount('SIGTERM');
  let activeSigintDelta = 0;
  let activeSigtermDelta = 0;
  const sigRes = await mbtiles.main(['--format', 'webp', '--out', sigOut, '--cache', sigCache], {
    plan: [{ z: 6, x: 45, y: 20 }],
    downloadTile: async () => {
      activeSigintDelta = process.listenerCount('SIGINT') - beforeSigint;
      activeSigtermDelta = process.listenerCount('SIGTERM') - beforeSigterm;
      return webp;
    },
    delayMs: 0,
    failDelayMs: 0
  });
  assert.equal(sigRes.replaced, true);
  assert.ok(activeSigintDelta >= 1, 'main() must register SIGINT cleanup handler while staging .tmp DB');
  assert.ok(activeSigtermDelta >= 1, 'main() must register SIGTERM cleanup handler while staging .tmp DB');
  assert.equal(process.listenerCount('SIGINT'), beforeSigint, 'main() must remove SIGINT handler in finally');
  assert.equal(process.listenerCount('SIGTERM'), beforeSigterm, 'main() must remove SIGTERM handler in finally');
  const mainSrc = mbtiles.main.toString();
  assert.match(mainSrc, /fsync/i, 'main() must fsync staging DB before atomic swap');

  // 4. acquireArchiveLock verifies PID liveness before treating old lockfile as stale
  const liveLockTarget = path.join(dir, 'live-lock.mbtiles');
  const liveLockFile = `${liveLockTarget}.lock`;
  fs.writeFileSync(liveLockFile, JSON.stringify({ pid: process.pid, createdAt: 1 }) + '\n', 'utf8');
  const tenMinAgo = new Date(Date.now() - 600_000);
  fs.utimesSync(liveLockFile, tenMinAgo, tenMinAgo);
  await assert.rejects(
    () => paths.acquireArchiveLock(liveLockTarget, { maxWaitMs: 120, staleMs: 50 }),
    /Timed out waiting for archive build lock/i,
    'acquireArchiveLock must NOT steal a lockfile older than staleMs while its owning PID is alive'
  );
  assert.equal(fs.existsSync(liveLockFile), true, 'Live-PID lockfile must remain untouched');
  fs.unlinkSync(liveLockFile);

  // Dead PID lockfile IS reclaimed cleanly
  const deadChild = spawnSync(process.execPath, ['-e', 'process.exit(0)'], { windowsHide: true });
  assert.ok(Number.isInteger(deadChild.pid) && deadChild.pid > 0, 'Expected dead child PID');
  const deadLockTarget = path.join(dir, 'dead-lock.mbtiles');
  const deadLockFile = `${deadLockTarget}.lock`;
  fs.writeFileSync(deadLockFile, JSON.stringify({ pid: deadChild.pid, createdAt: 1 }) + '\n', 'utf8');
  fs.utimesSync(deadLockFile, tenMinAgo, tenMinAgo);
  const reclaimedDead = await paths.acquireArchiveLock(deadLockTarget, { maxWaitMs: 1000, staleMs: 50 });
  const deadLockPayload = JSON.parse(fs.readFileSync(deadLockFile, 'utf8'));
  assert.equal(deadLockPayload.pid, process.pid, 'Reclaimed lockfile must record current process PID in JSON');
  reclaimedDead.release();
  assert.equal(fs.existsSync(deadLockFile), false, 'Released lockfile must be removed');

  // Corrupt/unreadable lockfile: NOT stolen while fresh, reclaimed once older than staleMs
  const corruptLockTarget = path.join(dir, 'corrupt-lock.mbtiles');
  const corruptLockFile = `${corruptLockTarget}.lock`;
  fs.writeFileSync(corruptLockFile, 'unreadable-partial-lock', 'utf8');
  await assert.rejects(
    () => paths.acquireArchiveLock(corruptLockTarget, { maxWaitMs: 120, staleMs: 60_000 }),
    /Timed out waiting for archive build lock/i,
    'Fresh unreadable lockfile must not be prematurely unlinked'
  );
  fs.utimesSync(corruptLockFile, tenMinAgo, tenMinAgo);
  const reclaimedCorrupt = await paths.acquireArchiveLock(corruptLockTarget, { maxWaitMs: 1000, staleMs: 50 });
  reclaimedCorrupt.release();
  assert.equal(fs.existsSync(corruptLockFile), false);
});

// ============================================================================
// ARCH-015: Modular decomposition under scripts/mbtiles/ and zero double readExistingTile scan
// ============================================================================
test('ARCH-015: decomposes monolith into scripts/mbtiles/ cohesive modules with narrow facade and eliminates redundant double readExistingTile scan', () => {
  const mbtilesDir = path.join(__dirname, 'mbtiles');
  assert.equal(fs.existsSync(mbtilesDir), true, 'scripts/mbtiles/ directory must exist');
  const modFiles = fs.readdirSync(mbtilesDir).filter((f) => f.endsWith('.mjs'));
  assert.ok(modFiles.length >= 4 && modFiles.length <= 15, `Expected 4..15 cohesive modules under scripts/mbtiles/, found ${modFiles.length}: ${modFiles.join(', ')}`);
  assert.equal(modFiles.includes('sqlite_schema.mjs'), true, 'SQLite pre-open header & DDL allowlist must be extracted into scripts/mbtiles/sqlite_schema.mjs');
  const importGraph = new Map();
  for (const f of modFiles) {
    assert.doesNotMatch(f, /part\d|helper/i, `Avoid generic/part naming in scripts/mbtiles/: ${f}`);
    const content = fs.readFileSync(path.join(mbtilesDir, f), 'utf8');
    const lines = content.split(/\r?\n/).length;
    assert.ok(lines <= 800, `Module scripts/mbtiles/${f} must stay <=800 LOC (got ${lines})`);
    if (f === 'verifier.mjs') {
      assert.ok(lines <= 500, `scripts/mbtiles/verifier.mjs must stay <=500 LOC after extraction (got ${lines})`);
    }
    if (f === 'sqlite_schema.mjs') {
      assert.ok(lines <= 600, `scripts/mbtiles/sqlite_schema.mjs must stay <=600 LOC (got ${lines})`);
    }
    const deps = [];
    for (const m of content.matchAll(/from\s+['"]\.\/([^'"]+\.mjs)['"]/g)) {
      deps.push(m[1]);
    }
    importGraph.set(f, deps);
  }
  // Enforce 0 circular imports across scripts/mbtiles/*.mjs
  const visiting = new Set();
  const visited = new Set();
  const dfsCycle = (node, trail) => {
    if (visiting.has(node)) {
      assert.fail(`Circular import detected in scripts/mbtiles/: ${[...trail, node].join(' -> ')}`);
    }
    if (visited.has(node)) return;
    visiting.add(node);
    for (const dep of importGraph.get(node) || []) {
      dfsCycle(dep, [...trail, node]);
    }
    visiting.delete(node);
    visited.add(node);
  };
  for (const f of modFiles) dfsCycle(f, []);
  const facadeLines = fs.readFileSync(SCRIPT_PATH, 'utf8').split(/\r?\n/).length;
  assert.ok(facadeLines <= 350, `scripts/build_siberia_mbtiles.mjs facade must be <=350 LOC, got ${facadeLines}`);
  const exportedKeys = Object.keys(mbtiles);
  assert.ok(exportedKeys.length <= 16, `Facade must keep a narrow export surface (<=16 vs old 25), got ${exportedKeys.length}: ${exportedKeys.join(', ')}`);

  // Ensure main() does not perform duplicate readExistingTile scans across the full plan
  const mainSrc = mbtiles.main.toString();
  const readCalls = mainSrc.match(/\breadExistingTile\s*\(/g) || [];
  assert.ok(readCalls.length <= 1, `main() must eliminate redundant double readExistingTile() scan (found ${readCalls.length} call sites)`);
});

// ============================================================================
// Stage 3 Wave 5 P1 Remediation: lockfile race, atomic replace, cache retry, UNC/ctrl path guard
// ============================================================================
test('Stage3-R1: assertNotWindowsReservedPath rejects bare UNC paths and ASCII control chars (W5-3-F05)', async () => {
  const paths = await import('./mbtiles/paths.mjs');
  for (const bad of [
    '\\\\127.0.0.1\\share\\evil.mbtiles',
    '//127.0.0.1/share/evil.mbtiles',
    'C:\\tmp\\bad\nfile.mbtiles',
    'C:\\tmp\\bad\rfile.mbtiles',
    'C:\\tmp\\bad\x00file.mbtiles',
    'C:\\tmp\\bad\x1ffile.mbtiles'
  ]) {
    assert.throws(
      () => paths.assertNotWindowsReservedPath(bad, '--out'),
      /UNC|control|reserved|namespace|illegal/i,
      `Must reject unsafe path: ${JSON.stringify(bad)}`
    );
  }
});

test('Stage3-R1: acquireArchiveLock token-checks release() and reaps stale PID via atomic rename without clobbering live owner (W5-2-F01)', async (t) => {
  const dir = makeTempDir('cc7-s3-lock-');
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  const target = path.join(dir, 'lock-token.mbtiles');
  const lockFile = `${target}.lock`;

  // 1. Token verification on release(): if lockfile ownership changed to another token, stale handle release() must NOT delete live lock
  const lockA = await paths.acquireArchiveLock(target, { maxWaitMs: 1000, staleMs: 60_000 });
  const livePayload = JSON.stringify({ pid: process.pid, createdAt: Date.now(), token: 'foreign-live-owner-token' }) + '\n';
  fs.writeFileSync(lockFile, livePayload, 'utf8');
  lockA.release();
  assert.equal(fs.existsSync(lockFile), true, 'release() must NOT unlink lockfile whose token no longer matches');
  assert.equal(JSON.parse(fs.readFileSync(lockFile, 'utf8')).token, 'foreign-live-owner-token');
  fs.unlinkSync(lockFile);

  // 2. Multi-process stale-PID barrier race (6 OS processes contending simultaneously for a dead-PID lockfile)
  const pathsUrl = pathToFileURL(path.join(__dirname, 'mbtiles', 'paths.mjs')).href;
  const workerCode = `
    import fs from 'node:fs';
    import { acquireArchiveLock } from ${JSON.stringify(pathsUrl)};
    const target = process.argv[2];
    const goFile = process.argv[3];
    const outFile = process.argv[4];
    while (!fs.existsSync(goFile)) { Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, 2); }
    const lk = await acquireArchiveLock(target, { maxWaitMs: 10000, staleMs: 60000 });
    const t0 = process.hrtime.bigint();
    Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, 25);
    const t1 = process.hrtime.bigint();
    lk.release();
    fs.writeFileSync(outFile, JSON.stringify({ pid: process.pid, t0: t0.toString(), t1: t1.toString() }));
  `;
  const workerScript = path.join(dir, 'worker.mjs');
  fs.writeFileSync(workerScript, workerCode, 'utf8');

  const { spawn } = await import('node:child_process');
  for (let round = 0; round < 5; round++) {
    const rTarget = path.join(dir, `race_${round}.mbtiles`);
    const rLock = `${rTarget}.lock`;
    const goFile = path.join(dir, `go_${round}.flag`);
    const deadChild = spawnSync(process.execPath, ['-e', 'process.exit(0)'], { windowsHide: true });
    fs.writeFileSync(rLock, JSON.stringify({ pid: deadChild.pid, createdAt: 1, token: 'dead-token' }) + '\n', 'utf8');
    const procs = [];
    const exitPromises = [];
    const outs = [];
    for (let i = 0; i < 6; i++) {
      const of = path.join(dir, `out_${round}_${i}.json`);
      outs.push(of);
      const p = spawn(process.execPath, [workerScript, rTarget, goFile, of], { windowsHide: true, stdio: ['ignore', 'ignore', 'pipe'] });
      procs.push(p);
      let stderrBuf = '';
      p.stderr.on('data', (d) => { stderrBuf += d.toString(); });
      exitPromises.push(new Promise((res) => p.on('close', (code) => res({ code, stderr: stderrBuf }))));
    }
    await new Promise((r) => setTimeout(r, 80));
    fs.writeFileSync(goFile, 'GO', 'utf8');
    const results = await Promise.all(exitPromises);
    assert.ok(results.every((r) => r.code === 0), `Round ${round} worker failures: ${JSON.stringify(results)}`);
    const intervals = outs.map((of) => {
      const d = JSON.parse(fs.readFileSync(of, 'utf8'));
      return { pid: d.pid, t0: BigInt(d.t0), t1: BigInt(d.t1) };
    }).sort((a, b) => (a.t0 < b.t0 ? -1 : a.t0 > b.t0 ? 1 : 0));
    for (let i = 1; i < intervals.length; i++) {
      assert.ok(
        intervals[i].t0 >= intervals[i - 1].t1,
        `Round ${round} mutex violation! PID ${intervals[i - 1].pid} [${intervals[i - 1].t0}..${intervals[i - 1].t1}] overlapped PID ${intervals[i].pid} [${intervals[i].t0}..${intervals[i].t1}]`
      );
    }
    assert.equal(fs.existsSync(rLock), false, `Round ${round} stale lockfile leaked`);
  }

  // 3. Reap-guard liveness & deadline enforcement: blocked reapGuard (directory/live-owner) must respect maxWaitMs (no infinite loop!)
  const blockedTarget = path.join(dir, 'blocked-reap.mbtiles');
  const blockedLock = `${blockedTarget}.lock`;
  const blockedGuard = `${blockedLock}.reap.lock`;
  const deadForBlock = spawnSync(process.execPath, ['-e', 'process.exit(0)'], { windowsHide: true });
  fs.writeFileSync(blockedLock, JSON.stringify({ pid: deadForBlock.pid, createdAt: 1, token: 'dead-tok' }) + '\n', 'utf8');
  fs.mkdirSync(blockedGuard);
  const tStartBlock = Date.now();
  await assert.rejects(
    () => paths.acquireArchiveLock(blockedTarget, { maxWaitMs: 250, staleMs: 60_000 }),
    /Timed out waiting for archive build lock/i,
    'Blocked reapGuard must fall through to maxWaitMs deadline instead of infinite-looping'
  );
  const blockElapsed = Date.now() - tStartBlock;
  assert.ok(blockElapsed >= 200 && blockElapsed < 2000, `Deadline enforcement elapsed=${blockElapsed}ms`);
  fs.rmdirSync(blockedGuard);
  fs.unlinkSync(blockedLock);

  // 4. Live-owner reapGuard must NOT be deleted even when its mtime is older than staleMs
  const liveGuardTarget = path.join(dir, 'live-guard.mbtiles');
  const liveGuardLock = `${liveGuardTarget}.lock`;
  const liveGuardPath = `${liveGuardLock}.reap.lock`;
  fs.writeFileSync(liveGuardLock, JSON.stringify({ pid: deadForBlock.pid, createdAt: 1, token: 'dead-tok2' }) + '\n', 'utf8');
  fs.writeFileSync(liveGuardPath, JSON.stringify({ pid: process.pid, createdAt: 1, token: 'live-reap-tok' }) + '\n', 'utf8');
  const oldDate = new Date(Date.now() - 600_000);
  fs.utimesSync(liveGuardPath, oldDate, oldDate);
  await assert.rejects(
    () => paths.acquireArchiveLock(liveGuardTarget, { maxWaitMs: 180, staleMs: 50 }),
    /Timed out waiting for archive build lock/i
  );
  assert.equal(fs.existsSync(liveGuardPath), true, 'Live-PID reapGuard must NEVER be deleted just because it is aged');
  fs.unlinkSync(liveGuardPath);
  fs.unlinkSync(liveGuardLock);
});

test('Stage3-R1: replaceFileSafely performs direct single-syscall overwrite without .bak gap (W5-2-F02), persistTileToCache retries EPERM (W5-2-F04), and builder reaps orphan .tmp (W5-2-F05)', async (t) => {
  const dir = makeTempDir('cc7-s3-atomic-');
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  // 1. replaceFileSafely source must perform direct single-op overwrite with ZERO .bak / backupPath 2-step swap
  const pathsSrc = fs.readFileSync(path.join(__dirname, 'mbtiles', 'paths.mjs'), 'utf8');
  const replIdx = pathsSrc.indexOf('export function replaceFileSafely');
  const nextFnIdx = pathsSrc.indexOf('\nfunction ', replIdx + 1);
  const replBody = pathsSrc.slice(replIdx, nextFnIdx > replIdx ? nextFnIdx : replIdx + 1200);
  assert.match(
    replBody,
    /renameWithWindowsRetry\s*\(\s*srcPath\s*,\s*destPath\s*\)/,
    'replaceFileSafely must perform direct single-operation overwrite rename(srcPath, destPath)'
  );
  assert.doesNotMatch(
    replBody,
    /backupPath|\.bak\b/,
    'replaceFileSafely must NOT perform a 2-step .bak rename swap that leaves an ENOENT crash window'
  );
  // Count rename calls inside replaceFileSafely: strictly 1 direct rename (no dest->bak->src->dest)
  const renameCalls = replBody.match(/renameWithWindowsRetry\s*\(/g) || [];
  assert.equal(renameCalls.length, 1, `replaceFileSafely must issue strictly 1 atomic rename, found ${renameCalls.length}`);

  // Functional overwrite check (verifying zero .bak files created in dir)
  const src = path.join(dir, 'staging.tmp');
  const dst = path.join(dir, 'live.mbtiles');
  fs.writeFileSync(dst, 'OLD_CONTENT', 'utf8');
  fs.writeFileSync(src, 'NEW_CONTENT', 'utf8');
  paths.replaceFileSafely(src, dst);
  assert.equal(fs.readFileSync(dst, 'utf8'), 'NEW_CONTENT');
  assert.equal(fs.existsSync(src), false);
  assert.deepEqual(fs.readdirSync(dir).filter((f) => f.endsWith('.bak')), [], 'No .bak file may exist after replaceFileSafely');

  // 2. persistTileToCache must use retryable rename (not raw single fs.renameSync) and validate coordinates
  const fetcherSrc = fs.readFileSync(path.join(__dirname, 'mbtiles', 'fetcher.mjs'), 'utf8');
  const persistIdx = fetcherSrc.indexOf('export function persistTileToCache');
  const persistBody = fetcherSrc.slice(persistIdx, persistIdx + 1500);
  assert.match(
    persistBody,
    /renameWithWindowsRetry\s*\(/,
    'persistTileToCache must use renameWithWindowsRetry to survive Windows EPERM/EACCES/EBUSY contention'
  );
  const validPng = makePngEx();
  const cacheDir = path.join(dir, 'cache');
  fetcher.persistTileToCache(validPng, 10, 750, 320, cacheDir);
  assert.equal(fs.existsSync(path.join(cacheDir, '10', '750', '320.png')), true);
  assert.throws(() => fetcher.persistTileToCache(validPng, -1, 0, 0, cacheDir), /invalid coordinates/i);

  // 3. builder.mjs reaps orphaned staging *.tmp files left behind by prior hard-killed runs (W5-2-F05)
  const orphanOut = path.join(dir, 'orphan-reap.mbtiles');
  const orphanTmp = `${orphanOut}.deadbeef00112233.tmp`;
  fs.writeFileSync(orphanTmp, 'STALE_ORPHAN_STAGING', 'utf8');
  const validWebp = makeVp8Webp();
  const buildRes = await mbtiles.main(['--out', orphanOut, '--cache', path.join(dir, 'reap-cache'), '--format', 'webp'], {
    plan: [{ z: 6, x: 45, y: 20 }],
    downloadTile: async () => validWebp,
    probeEncoder: () => 'cwebp'
  });
  assert.equal(buildRes.exitCode, 0);
  assert.equal(fs.existsSync(orphanTmp), false, 'builder.mjs must reap orphaned staging *.tmp files on next build');
});
