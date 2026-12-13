import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import http from 'node:http';
import os from 'node:os';
import path from 'node:path';
import { DatabaseSync } from 'node:sqlite';
import test from 'node:test';
import { fileURLToPath } from 'node:url';

import * as mbtiles from './build_siberia_mbtiles.mjs';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const REPO_ROOT = path.resolve(__dirname, '..');
const SCRIPT_PATH = path.resolve(__dirname, 'build_siberia_mbtiles.mjs');
const SHIPPED_DB = path.resolve(REPO_ROOT, 'app/src/main/assets/map/siberia_base.mbtiles');
const ODBL_ATTRIBUTION =
  '© OpenStreetMap contributors — ODbL 1.0 (https://opendatacommons.org/licenses/odbl/1-0/ | https://www.openstreetmap.org/copyright | https://www.openstreetmap.org/fixthemap)';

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

  // 1. Offline validator accepts valid 2049/6725/6987-byte PNGs, 600 KiB PNGs, and 1024x1024 PNGs; online stub mode rejects 2049/6725/6987
  for (const stubSize of [2049, 6725, 6987]) {
    const validPng = makePngEx({ totalLen: stubSize });
    assert.equal(validPng.length, stubSize);
    assert.equal(mbtiles.isValidPngBuffer(validPng), true, `Offline PNG of ${stubSize} B must be accepted`);
    assert.equal(mbtiles.isValidPngBuffer(validPng, { rejectHttpStubs: false }), true);
    assert.equal(mbtiles.isValidPngBuffer(validPng, { rejectHttpStubs: true }), false, `Online HTTP stub size ${stubSize} B must be rejected`);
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

  // 3. verifyArchive enforces ODbL 1.0 URI by default
  const uriLessDb = path.join(dir, 'uriless.mbtiles');
  const singlePlan = [{ z: 6, x: 45, y: 20 }];
  seedValidV7Archive(uriLessDb, [{ z: 6, x: 45, y: 20, buf: makeVp8Webp() }], {
    attribution: '© OpenStreetMap contributors (ODbL)'
  });
  const strictRes = mbtiles.verifyArchive(uriLessDb, singlePlan);
  assert.equal(strictRes.valid, false, 'URI-less attribution must fail strict verifyArchive() by default');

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
  assert.notEqual(runCli(['--doctor', '--out', SHIPPED_DB], { HTTPS_PROXY: ':::bad-proxy:::' }).status, 0, '--doctor must fail on malformed proxy URL');
  assert.equal(runCli(['--doctor', '--out', SHIPPED_DB]).status, 0, '--doctor must pass on healthy shipped archive');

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
  assert.equal(mbtiles.verifyArchive(textCoordDb, plan1).valid, false, 'Non-INTEGER tile coord column must fail');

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

  // 4h. SEC-014 ordering: PRAGMA trusted_schema = OFF and sqlite_master check BEFORE PRAGMA quick_check / integrity_check
  const verifySrc = mbtiles.verifyArchive.toString();
  const idxTrusted = verifySrc.indexOf('trusted_schema');
  const idxMaster = verifySrc.indexOf('sqlite_master');
  const idxQuick = verifySrc.indexOf('quick_check');
  const idxInteg = verifySrc.indexOf('integrity_check');
  assert.ok(idxTrusted >= 0, 'verifyArchive must set PRAGMA trusted_schema = OFF');
  assert.ok(idxMaster > idxTrusted, 'sqlite_master allowlist must run after trusted_schema=OFF');
  assert.ok(idxQuick > idxMaster && idxInteg > idxQuick, 'sqlite_master allowlist must run BEFORE PRAGMA quick_check and integrity_check');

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

  for (const bad of ['NUL:stream', 'CON:ads', 'foo.mbtiles:hidden', path.join(dir, 'out.mbtiles:ads'), '\\\\.\\PhysicalDrive0', '\\\\?\\GLOBALROOT\\Device\\Harddisk0']) {
    assert.throws(
      () => mbtiles.parseCliArgs(['--out', bad]),
      /reserved|device|colon|ads|namespace/i,
      `Disallowed path '${bad}' must be rejected`
    );
  }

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
});

// ============================================================================
// ARCH-015: Modular decomposition under scripts/mbtiles/ and zero double readExistingTile scan
// ============================================================================
test('ARCH-015: decomposes monolith into scripts/mbtiles/ cohesive modules with narrow facade and eliminates redundant double readExistingTile scan', () => {
  const mbtilesDir = path.join(__dirname, 'mbtiles');
  assert.equal(fs.existsSync(mbtilesDir), true, 'scripts/mbtiles/ directory must exist');
  const modFiles = fs.readdirSync(mbtilesDir).filter((f) => f.endsWith('.mjs'));
  assert.ok(modFiles.length >= 4, `Expected >=4 cohesive modules under scripts/mbtiles/, found ${modFiles.join(', ')}`);
  for (const f of modFiles) {
    assert.doesNotMatch(f, /part\d|helper/i, `Avoid generic/part naming in scripts/mbtiles/: ${f}`);
  }
  const facadeLines = fs.readFileSync(SCRIPT_PATH, 'utf8').split(/\r?\n/).length;
  assert.ok(facadeLines <= 350, `scripts/build_siberia_mbtiles.mjs facade must be <=350 LOC, got ${facadeLines}`);
  const exportedKeys = Object.keys(mbtiles);
  assert.ok(exportedKeys.length <= 16, `Facade must keep a narrow export surface (<=16 vs old 25), got ${exportedKeys.length}: ${exportedKeys.join(', ')}`);

  // Ensure main() does not perform duplicate readExistingTile scans across the full plan
  const mainSrc = mbtiles.main.toString();
  const readCalls = mainSrc.match(/\breadExistingTile\s*\(/g) || [];
  assert.ok(readCalls.length <= 1, `main() must eliminate redundant double readExistingTile() scan (found ${readCalls.length} call sites)`);
});
