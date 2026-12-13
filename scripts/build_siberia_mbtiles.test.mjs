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

function makePngChunk(type, payload) {
  const typeBuf = Buffer.from(type, 'ascii');
  const lenBuf = Buffer.alloc(4);
  lenBuf.writeUInt32BE(payload.length, 0);
  const crcBuf = Buffer.alloc(4);
  crcBuf.writeUInt32BE(crc32Bytes(Buffer.concat([typeBuf, payload])), 0);
  return Buffer.concat([lenBuf, typeBuf, payload, crcBuf]);
}

function makeVp8Webp(w = 256, h = 256, showFrame = 1) {
  const b = Buffer.alloc(32, 0);
  b.write('RIFF', 0, 'ascii');
  b.writeUInt32LE(24, 4);
  b.write('WEBP', 8, 'ascii');
  b.write('VP8 ', 12, 'ascii');
  b.writeUInt32LE(12, 16);
  // RFC 9649 / RFC 6386: non-zero first_part_size (bits 5..23) = 1 (0x20) + show_frame (0x10)
  b[20] = showFrame ? 0x30 : 0x20; b[21] = 0x00; b[22] = 0x00;
  b[23] = 0x9d; b[24] = 0x01; b[25] = 0x2a;
  b.writeUInt16LE(w, 26);
  b.writeUInt16LE(h, 28);
  return b;
}

function makePng(totalLen = 96) {
  const sig = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]);
  const ihdrPayload = Buffer.alloc(13, 0);
  ihdrPayload.writeUInt32BE(256, 0);
  ihdrPayload.writeUInt32BE(256, 4);
  ihdrPayload[8] = 8; ihdrPayload[9] = 6; ihdrPayload[10] = 0; ihdrPayload[11] = 0; ihdrPayload[12] = 0;
  const ihdr = makePngChunk('IHDR', ihdrPayload);
  const idatPayloadLen = Math.max(10, totalLen - (8 + 25 + 12 + 12));
  const idat = makePngChunk('IDAT', Buffer.alloc(idatPayloadLen, 0x41));
  const iend = makePngChunk('IEND', Buffer.alloc(0));
  return Buffer.concat([sig, ihdr, idat, iend]);
}

function runCli(args, envExtra = {}) {
  return spawnSync(process.execPath, [SCRIPT_PATH, ...args], {
    cwd: REPO_ROOT,
    encoding: 'utf8',
    timeout: 15000,
    windowsHide: true,
    env: { ...process.env, ...envExtra }
  });
}

function seedCleanArchive(dbPath, tiles, metaOverrides = {}) {
  const db = new DatabaseSync(dbPath);
  db.exec(`
    CREATE TABLE metadata (name TEXT PRIMARY KEY, value TEXT);
    CREATE TABLE tiles (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_data BLOB);
    CREATE UNIQUE INDEX tile_index ON tiles (zoom_level, tile_column, tile_row);
  `);
  const insT = db.prepare('INSERT INTO tiles (zoom_level, tile_column, tile_row, tile_data) VALUES (?, ?, ?, ?)');
  let minZ = 99;
  let maxZ = -1;
  for (const t of tiles) {
    insT.run(t.z, t.x, 2 ** t.z - 1 - t.y, t.buf);
    if (t.z < minZ) minZ = t.z;
    if (t.z > maxZ) maxZ = t.z;
  }
  const meta = {
    name: 'Test Siberia',
    type: 'baselayer',
    version: '3.0',
    format: 'webp',
    minzoom: String(minZ),
    maxzoom: String(maxZ),
    tile_count: String(tiles.length),
    bounds: '-180,-85,180,85',
    center: '86.0873,55.3550,10',
    attribution: '© OpenStreetMap contributors — ODbL 1.0 (https://opendatacommons.org/licenses/odbl/1-0/ | https://www.openstreetmap.org/copyright | https://www.openstreetmap.org/fixthemap)',
    ...metaOverrides
  };
  const insM = db.prepare('INSERT INTO metadata (name, value) VALUES (?, ?)');
  for (const [k, v] of Object.entries(meta)) {
    if (v !== null) insM.run(k, v);
  }
  db.close();
}

test('BUG-002: verifyArchive rejects wrong --format, missing metadata, rogue VIEW/TRIGGER, extra invalid rows, mixed tiles, and corrupt SQLite', async (t) => {
  const dir = makeTempDir('dd-bug002-');
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
  const webp = makeVp8Webp();
  const png = makePng();
  const plan = [{ z: 6, x: 45, y: 20 }];

  // 1. Clean WebP archive passes with --format webp and fails with --format png
  const cleanDb = path.join(dir, 'clean.mbtiles');
  seedCleanArchive(cleanDb, [{ z: 6, x: 45, y: 20, buf: webp }], { format: 'webp' });
  process.exitCode = 0;
  const okRes = await mbtiles.main(['--verify-only', '--format', 'webp', '--out', cleanDb], { plan });
  assert.equal(okRes.valid, true, 'Clean WebP archive must verify valid for --format webp');

  process.exitCode = 0;
  const wrongFmt = await mbtiles.main(['--verify-only', '--format', 'png', '--out', cleanDb], { plan });
  assert.equal(wrongFmt.valid, false, '--verify-only --format png must reject WebP archive');
  assert.equal(wrongFmt.exitCode, 1, '--verify-only --format png must return exitCode=1');

  // 2. Shipped baseline fails --format png and strict default (frozen LEGAL-001), passes --allow-legacy-shipped
  const shippedWrong = runCli(['--verify-only', '--allow-legacy-shipped', '--format', 'png', '--out', SHIPPED_DB]);
  assert.notEqual(shippedWrong.status, 0, 'CLI --verify-only --format png on WebP shipped DB must exit non-zero');
  const shippedStrict = runCli(['--verify-only', '--out', SHIPPED_DB]);
  assert.notEqual(shippedStrict.status, 0, 'CLI strict --verify-only on frozen legacy shipped DB must fail closed by default');
  const shippedOk = runCli(['--verify-only', '--allow-legacy-shipped', '--out', SHIPPED_DB]);
  assert.equal(shippedOk.status, 0, 'CLI --verify-only --allow-legacy-shipped on frozen shipped WebP DB must exit 0');

  // 3. Dropped metadata table + rogue TRIGGER + extra zoom=999 garbage row MUST fail
  const rogueDb = path.join(dir, 'rogue.mbtiles');
  seedCleanArchive(rogueDb, [{ z: 6, x: 45, y: 20, buf: webp }]);
  const rdb = new DatabaseSync(rogueDb);
  rdb.exec('DROP TABLE metadata;');
  rdb.exec('CREATE TRIGGER rogue_trig AFTER INSERT ON tiles BEGIN SELECT 1; END;');
  rdb.prepare('INSERT INTO tiles VALUES (999, 1, 1, ?)').run(Buffer.from('garbage'));
  rdb.close();
  process.exitCode = 0;
  const rogueRes = await mbtiles.main(['--verify-only', '--out', rogueDb], { plan });
  assert.equal(rogueRes.valid, false, 'Archive without metadata / with TRIGGER / extra zoom=999 row must fail');
  assert.equal(rogueRes.exitCode, 1);

  // 4. Rogue VIEW MUST fail
  const viewDb = path.join(dir, 'view.mbtiles');
  seedCleanArchive(viewDb, [{ z: 6, x: 45, y: 20, buf: webp }]);
  const vdb = new DatabaseSync(viewDb);
  vdb.exec('CREATE VIEW evil_view AS SELECT 1 AS a;');
  vdb.close();
  process.exitCode = 0;
  const viewRes = await mbtiles.main(['--verify-only', '--out', viewDb], { plan });
  assert.equal(viewRes.valid, false, 'Archive containing a VIEW must be rejected');

  // 5. Extra valid tile row beyond plan MUST fail
  const extraDb = path.join(dir, 'extra.mbtiles');
  seedCleanArchive(extraDb, [
    { z: 6, x: 45, y: 20, buf: webp },
    { z: 6, x: 46, y: 20, buf: webp }
  ]);
  process.exitCode = 0;
  const extraRes = await mbtiles.main(['--verify-only', '--out', extraDb], { plan });
  assert.equal(extraRes.valid, false, 'Archive containing unexpected extra rows must fail');

  // 6. Metadata mismatch (tile_count / minzoom / maxzoom) MUST fail
  const badMetaDb = path.join(dir, 'badmeta.mbtiles');
  seedCleanArchive(badMetaDb, [{ z: 6, x: 45, y: 20, buf: webp }], { tile_count: '999', maxzoom: '16' });
  process.exitCode = 0;
  const badMetaRes = await mbtiles.main(['--verify-only', '--out', badMetaDb], { plan });
  assert.equal(badMetaRes.valid, false, 'Archive with mismatched tile_count/maxzoom must fail');

  // 7. Mixed WebP+PNG rejected unless --allow-mixed
  const mixPlan = [{ z: 6, x: 45, y: 20 }, { z: 6, x: 46, y: 20 }];
  const mixDb = path.join(dir, 'mixed.mbtiles');
  seedCleanArchive(mixDb, [
    { z: 6, x: 45, y: 20, buf: webp },
    { z: 6, x: 46, y: 20, buf: png }
  ], { format: 'webp' });
  process.exitCode = 0;
  const mixStrict = await mbtiles.main(['--verify-only', '--out', mixDb], { plan: mixPlan });
  assert.equal(mixStrict.valid, false, 'Mixed WebP+PNG archive must fail without --allow-mixed');
  process.exitCode = 0;
  const mixAllowed = await mbtiles.main(['--verify-only', '--allow-mixed', '--out', mixDb], { plan: mixPlan });
  assert.equal(mixAllowed.valid, true, 'Mixed WebP+PNG archive with valid MBTiles 1.3 format passes with --allow-mixed');

  // 8. Truncated/corrupt non-SQLite file fails cleanly without throwing
  const corruptFile = path.join(dir, 'corrupt.mbtiles');
  fs.writeFileSync(corruptFile, Buffer.from('NOT A SQLITE DATABASE AT ALL 1234567890'));
  process.exitCode = 0;
  const corruptRes = await mbtiles.main(['--verify-only', '--out', corruptFile], { plan });
  assert.equal(corruptRes.valid, false, 'Corrupt non-SQLite archive must report valid=false');
  assert.equal(corruptRes.exitCode, 1);
  process.exitCode = 0;
});

test('BUG-003: honors HTTP_PROXY/HTTPS_PROXY/NO_PROXY, pre-checks WebP encoder before download, and defaults cache outside repo', async (t) => {
  const dir = makeTempDir('dd-bug003-');
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  // 1. Default local cache is OUTSIDE the git repo root (not REPO_ROOT/.tile-cache)
  const parsedDefault = mbtiles.parseCliArgs([]);
  const relFromRepo = path.relative(REPO_ROOT, path.resolve(parsedDefault.localCache));
  assert.equal(
    relFromRepo === '.tile-cache' || (!relFromRepo.startsWith('..') && !path.isAbsolute(relFromRepo)),
    false,
    `Default cache path must be outside repo root, got: ${parsedDefault.localCache}`
  );

  // 2. Proxy resolution honors HTTPS_PROXY / HTTP_PROXY / NO_PROXY
  assert.equal(typeof mbtiles.resolveProxyForUrl, 'function', 'resolveProxyForUrl helper must be exported');
  const pxHttps = mbtiles.resolveProxyForUrl('https://tiles.example.com/6/1/2.png', {
    HTTPS_PROXY: 'http://127.0.0.1:18080',
    NO_PROXY: 'localhost,127.0.0.1'
  });
  assert.equal(pxHttps, 'http://127.0.0.1:18080');
  const pxBypass = mbtiles.resolveProxyForUrl('https://tiles.example.com/6/1/2.png', {
    HTTPS_PROXY: 'http://127.0.0.1:18080',
    NO_PROXY: '.example.com'
  });
  assert.equal(pxBypass, null, 'NO_PROXY suffix must bypass proxy');

  // 3. Unreachable proxy fails fast instead of bypassing to direct target server
  let targetHitCount = 0;
  const directServer = http.createServer((req, res) => {
    targetHitCount++;
    res.writeHead(200, { 'Content-Type': 'image/png' });
    res.end(makePng(96));
  });
  await new Promise((resolve) => directServer.listen(0, '127.0.0.1', resolve));
  t.after(() => directServer.close());
  const directPort = directServer.address().port;

  // Bind and immediately close a socket to obtain a guaranteed-refused local proxy port
  const closedProxy = http.createServer();
  await new Promise((resolve) => closedProxy.listen(0, '127.0.0.1', resolve));
  const deadProxyPort = closedProxy.address().port;
  await new Promise((resolve) => closedProxy.close(resolve));

  const outProxyDb = path.join(dir, 'proxy.mbtiles');
  const cacheProxyDir = path.join(dir, 'cache-proxy');
  const origHttpProxy = process.env.HTTP_PROXY;
  const origNoProxy = process.env.NO_PROXY;
  process.env.HTTP_PROXY = `http://127.0.0.1:${deadProxyPort}`;
  process.env.NO_PROXY = '';
  try {
    process.exitCode = 0;
    const proxyRes = await mbtiles.main([
      '--format', 'png',
      '--out', outProxyDb,
      '--cache', cacheProxyDir,
      '--tile-url', `http://127.0.0.1:${directPort}/{z}/{x}/{y}.png`
    ], {
      plan: [{ z: 6, x: 1, y: 1 }],
      delayMs: 0,
      failDelayMs: 0
    });
    assert.equal(proxyRes.replaced, false, 'Build must fail when configured HTTP_PROXY is unreachable');
    assert.equal(targetHitCount, 0, 'Must NOT bypass unreachable HTTP_PROXY to hit target server directly');
  } finally {
    if (origHttpProxy === undefined) delete process.env.HTTP_PROXY; else process.env.HTTP_PROXY = origHttpProxy;
    if (origNoProxy === undefined) delete process.env.NO_PROXY; else process.env.NO_PROXY = origNoProxy;
    process.exitCode = 0;
  }

  // 4. Missing WebP encoder MUST fail BEFORE calling downloadTile (0 network fetches)
  let downloadCalls = 0;
  const outEncDb = path.join(dir, 'enc.mbtiles');
  await assert.rejects(
    () => mbtiles.main(['--format', 'webp', '--out', outEncDb, '--cache', path.join(dir, 'c-enc')], {
      plan: [{ z: 6, x: 1, y: 1 }],
      detectWebpEncoder: () => null,
      downloadTile: async () => {
        downloadCalls++;
        return makePng(96);
      },
      delayMs: 0,
      failDelayMs: 0
    }),
    /cwebp.*ffmpeg/i
  );
  assert.equal(downloadCalls, 0, 'Encoder pre-check must abort BEFORE invoking downloadTile');
});

test('UX-006: --help/-h exits 0, rejects --verify-only + --dry-run, rejects Windows reserved names, and omits raw stack traces', (t) => {
  const dir = makeTempDir('dd-ux006-');
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  // 1. --help and -h exit 0 with usage text
  for (const flag of ['--help', '-h']) {
    const r = runCli([flag]);
    assert.equal(r.status, 0, `${flag} must exit 0, stderr=${r.stderr}`);
    assert.match(r.stdout, /Usage:/i, `${flag} output must include Usage:`);
    assert.match(r.stdout, /--verify-only/, `${flag} output must document --verify-only`);
  }

  // 2. --verify-only + --dry-run conflict exits non-zero
  const conflict = runCli(['--verify-only', '--dry-run', '--out', path.join(dir, 'missing.mbtiles')]);
  assert.notEqual(conflict.status, 0, '--verify-only + --dry-run must exit non-zero');
  assert.doesNotMatch(conflict.stderr, /\n\s+at\s+/, 'Conflict error must not dump raw stack trace');

  // 3. Windows reserved device names and \\.\ device prefixes rejected on --out and --cache
  for (const bad of ['CON.mbtiles', 'PRN', 'AUX.db', 'NUL', 'COM1.mbtiles', 'LPT9', '\\\\.\\CON', path.join(dir, 'con.mbtiles')]) {
    assert.throws(
      () => mbtiles.parseCliArgs(['--out', bad]),
      /reserved|device/i,
      `--out ${bad} must be rejected`
    );
    assert.throws(
      () => mbtiles.parseCliArgs(['--cache', bad]),
      /reserved|device/i,
      `--cache ${bad} must be rejected`
    );
  }

  // 4. Concise error without raw stack traces for unknown flag, directory input, corrupt file
  const badFlag = runCli(['--does-not-exist']);
  assert.notEqual(badFlag.status, 0);
  assert.doesNotMatch(badFlag.stderr, /\n\s+at\s+/, 'Unknown flag must not dump raw stack trace');

  const dirOut = runCli(['--verify-only', '--out', dir]);
  assert.notEqual(dirOut.status, 0);
  assert.doesNotMatch(dirOut.stderr, /\n\s+at\s+/, 'Directory --out must not dump raw stack trace');

  const badDb = path.join(dir, 'notdb.mbtiles');
  fs.writeFileSync(badDb, 'corrupt-bytes');
  const corruptRun = runCli(['--verify-only', '--out', badDb]);
  assert.notEqual(corruptRun.status, 0);
  assert.doesNotMatch(corruptRun.stderr, /\n\s+at\s+/, 'Corrupt DB --verify-only must not dump raw stack trace');
});

test('BUG-035: osmYToTmsY enforces range, parseRetryAfterMs supports HTTP-date, cache error does not retry HTTP, encode failure works with --allow-partial', async (t) => {
  const dir = makeTempDir('dd-bug035-');
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  // 1. osmYToTmsY range check [0, 2**zoom - 1]
  assert.throws(() => mbtiles.osmYToTmsY(-5, 6), RangeError);
  assert.throws(() => mbtiles.osmYToTmsY(64, 6), RangeError);
  assert.throws(() => mbtiles.osmYToTmsY(999, 6), RangeError);
  assert.equal(mbtiles.osmYToTmsY(0, 6), 63);
  assert.equal(mbtiles.osmYToTmsY(63, 6), 0);

  // 2. parseRetryAfterMs supports RFC 7231 HTTP-date
  const now = Date.UTC(2026, 11, 6, 12, 0, 0);
  const futureDate = new Date(now + 45_000).toUTCString();
  const msFuture = mbtiles.parseRetryAfterMs(futureDate, now);
  assert.equal(msFuture, 45_000, `Expected 45000ms for HTTP-date '${futureDate}', got ${msFuture}`);
  const pastDate = new Date(now - 10_000).toUTCString();
  assert.equal(mbtiles.parseRetryAfterMs(pastDate, now), null, 'Past HTTP-date must return null');
  const farFutureDate = new Date(now + 900_000).toUTCString();
  assert.equal(mbtiles.parseRetryAfterMs(farFutureDate, now), 300_000, 'Far-future HTTP-date must clamp to 300s');

  // 3. Cache persistence error fails fast without retrying HTTP and leaves zero .tmp files
  let httpRequests = 0;
  const tileServer = http.createServer((req, res) => {
    httpRequests++;
    res.writeHead(200, { 'Content-Type': 'image/png' });
    res.end(makePng(96));
  });
  await new Promise((resolve) => tileServer.listen(0, '127.0.0.1', resolve));
  t.after(() => tileServer.close());
  const port = tileServer.address().port;

  // Create a regular file blocking cache subdir creation (EEXIST/ENOTDIR on local cache write)
  const blockedCache = path.join(dir, 'blocked-cache');
  fs.mkdirSync(path.join(blockedCache, '6'), { recursive: true });
  fs.writeFileSync(path.join(blockedCache, '6', '1'), 'not-a-directory');

  const outDb = path.join(dir, 'no-retry.mbtiles');
  process.exitCode = 0;
  const dlRes = await mbtiles.main([
    '--format', 'png',
    '--out', outDb,
    '--cache', blockedCache,
    '--tile-url', `http://127.0.0.1:${port}/{z}/{x}/{y}.png`
  ], {
    plan: [{ z: 6, x: 1, y: 2 }],
    delayMs: 0,
    failDelayMs: 0
  });
  assert.equal(dlRes.replaced, false);
  assert.equal(httpRequests, 1, `Local cache write error must NOT retry HTTP (saw ${httpRequests} requests)`);
  const tmps = fs.readdirSync(path.join(blockedCache, '6')).filter((f) => f.endsWith('.tmp'));
  assert.equal(tmps.length, 0, 'Must not leak .tmp files on cache failure');

  // 4. Per-tile encodePngToWebp exception accounted in --allow-partial without aborting batch
  const goodPng = makePng(96);
  const goodWebp = makeVp8Webp();
  const partialDb = path.join(dir, 'partial.mbtiles');
  let encIdx = 0;
  process.exitCode = 0;
  const partialRes = await mbtiles.main([
    '--format', 'webp',
    '--allow-partial',
    '--out', partialDb,
    '--cache', path.join(dir, 'c-part')
  ], {
    plan: [{ z: 6, x: 1, y: 1 }, { z: 6, x: 1, y: 2 }],
    detectWebpEncoder: () => 'cwebp',
    downloadTile: async () => goodPng,
    encodePngToWebp: () => {
      encIdx++;
      if (encIdx === 1) throw new Error('Simulated cwebp failure on tile 1');
      return goodWebp;
    },
    delayMs: 0,
    failDelayMs: 0
  });
  assert.equal(partialRes.replaced, true, '--allow-partial must write surviving tiles even if one encode throws');
  assert.equal(partialRes.written, 1);
  assert.equal(partialRes.failed, 1);
  process.exitCode = 0;
});

test('BUG-039: --format png ignores existing WebP MBTiles and downloads PNG; tryReadCache prioritizes format across roots and validates payload matches ext', async (t) => {
  const dir = makeTempDir('dd-bug039-');
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
  const webp = makeVp8Webp();
  const png = makePng(96);

  // 1. Existing WebP DB rebuilt with --format png MUST invoke downloader instead of crashing
  const dbPath = path.join(dir, 'switch-to-png.mbtiles');
  seedCleanArchive(dbPath, [{ z: 6, x: 2, y: 3, buf: webp }], { format: 'webp' });
  let downloadedCount = 0;
  process.exitCode = 0;
  const res = await mbtiles.main([
    '--format', 'png',
    '--out', dbPath,
    '--cache', path.join(dir, 'c-png')
  ], {
    plan: [{ z: 6, x: 2, y: 3 }],
    downloadTile: async () => {
      downloadedCount++;
      return png;
    },
    delayMs: 0,
    failDelayMs: 0
  });
  assert.equal(res.replaced, true);
  assert.equal(downloadedCount, 1, '--format png must call downloader when only WebP exists');
  assert.equal(res.pngCount, 1);
  assert.equal(res.webpCount, 0);

  // 2. Cache root 1 has misnamed WebP inside .png AND valid .webp; root 2 has genuine .png
  assert.equal(typeof mbtiles.readExistingTile, 'function', 'readExistingTile must be exported');
  const root1 = path.join(dir, 'r1');
  const root2 = path.join(dir, 'r2');
  fs.mkdirSync(path.join(root1, '6', '2'), { recursive: true });
  fs.mkdirSync(path.join(root2, '6', '2'), { recursive: true });
  fs.writeFileSync(path.join(root1, '6', '2', '3.webp'), webp);
  fs.writeFileSync(path.join(root1, '6', '2', '3.png'), webp); // spoofed/misnamed extension!
  fs.writeFileSync(path.join(root2, '6', '2', '3.png'), png);

  const picked = mbtiles.readExistingTile(6, 2, 3, null, [root1, root2], 'png', false);
  assert.ok(picked !== null, 'Must find genuine PNG in root2');
  assert.equal(mbtiles.detectTileFormat(picked), 'png', 'Must prioritize requested format across roots and reject spoofed .png');

  // With only root1 (no real PNG) and allowMixed=false, must return null
  const pickedStrict = mbtiles.readExistingTile(6, 2, 3, null, [root1], 'png', false);
  assert.equal(pickedStrict, null, 'Must reject WebP-as-.png and WebP when preferredFormat=png and allowMixed=false');
});

test('SEC-006: downloadTile checks ALL ancestors up to filesystem root including junctioned --cache parent', async (t) => {
  const dir = makeTempDir('dd-sec006-');
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  const realTarget = path.join(dir, 'real-target');
  fs.mkdirSync(realTarget, { recursive: true });
  const junctionParent = path.join(dir, 'junc-parent');
  fs.symlinkSync(realTarget, junctionParent, process.platform === 'win32' ? 'junction' : 'dir');
  const cacheUnderJunction = path.join(junctionParent, 'tile-cache');

  const tileServer = http.createServer((req, res) => {
    res.writeHead(200, { 'Content-Type': 'image/png' });
    res.end(makePng(96));
  });
  await new Promise((resolve) => tileServer.listen(0, '127.0.0.1', resolve));
  t.after(() => tileServer.close());
  const port = tileServer.address().port;

  const outDb = path.join(dir, 'sec.mbtiles');
  process.exitCode = 0;
  const res = await mbtiles.main([
    '--format', 'png',
    '--out', outDb,
    '--cache', cacheUnderJunction,
    '--tile-url', `http://127.0.0.1:${port}/{z}/{x}/{y}.png`
  ], {
    plan: [{ z: 6, x: 4, y: 5 }],
    delayMs: 0,
    failDelayMs: 0
  });
  assert.equal(res.replaced, false, 'Writing through junctioned --cache parent must fail closed');
  assert.equal(
    fs.existsSync(path.join(realTarget, 'tile-cache', '6', '4', '5.png')),
    false,
    'Must NOT write any tile into the junction target directory'
  );
  process.exitCode = 0;
});

test('LEGAL-002: removes hardcoded OSMF public tile scraping URLs, actively rejects OSMF hosts, requires explicit --tile-url, and uses versioned contact User-Agent', async (t) => {
  const dir = makeTempDir('dd-legal002-');
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  const src = fs.readFileSync(SCRIPT_PATH, 'utf8');
  assert.doesNotMatch(src, /https:\/\/tile\.openstreetmap\.org\/.*\$\{z\}/, 'Must not hardcode tile.openstreetmap.org bulk fetch URL');
  assert.doesNotMatch(src, /https:\/\/tile\.openstreetmap\.de\/.*\$\{z\}/, 'Must not hardcode tile.openstreetmap.de bulk fetch URL');

  // Actively reject OSMF public tile server hostnames
  for (const forbidden of [
    'https://tile.openstreetmap.org/{z}/{x}/{y}.png',
    'https://a.tile.openstreetmap.org/{z}/{x}/{y}.png',
    'https://tile.openstreetmap.de/{z}/{x}/{y}.png',
    'https://b.tile.osm.org/{z}/{x}/{y}.png'
  ]) {
    assert.throws(
      () => mbtiles.parseCliArgs(['--tile-url', forbidden]),
      /OSMF|policy|openstreetmap|bulk/i,
      `Must actively reject OSMF public tile server URL: ${forbidden}`
    );
  }

  // Missing --tile-url fails fast when download is required
  const origEnvUrl = process.env.DRIVEDECK_TILE_URL;
  delete process.env.DRIVEDECK_TILE_URL;
  try {
    await assert.rejects(
      () => mbtiles.main(['--format', 'png', '--out', path.join(dir, 'no-url.mbtiles'), '--cache', path.join(dir, 'c')], {
        plan: [{ z: 6, x: 1, y: 1 }],
        delayMs: 0,
        failDelayMs: 0
      }),
      /--tile-url/i
    );
  } finally {
    if (origEnvUrl !== undefined) process.env.DRIVEDECK_TILE_URL = origEnvUrl;
  }

  // Compliant local tile server receives versioned contact User-Agent
  let seenUa = '';
  const server = http.createServer((req, res) => {
    seenUa = String(req.headers['user-agent'] || '');
    res.writeHead(200, { 'Content-Type': 'image/png' });
    res.end(makePng(96));
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  t.after(() => server.close());
  const port = server.address().port;

  process.exitCode = 0;
  const okRes = await mbtiles.main([
    '--format', 'png',
    '--out', path.join(dir, 'ok.mbtiles'),
    '--cache', path.join(dir, 'c-ok'),
    '--tile-url', `http://127.0.0.1:${port}/{z}/{x}/{y}.png`
  ], {
    plan: [{ z: 6, x: 1, y: 1 }],
    delayMs: 0,
    failDelayMs: 0
  });
  assert.equal(okRes.replaced, true);
  assert.match(seenUa, /^DriveDeckOS\/3\.0\.4\s+\(\+https?:\/\//, `User-Agent must include version and contact URL, got: ${seenUa}`);
});

test('PROTO-019: disallows non-standard format=mixed, writes valid MBTiles 1.3 metadata (PK, attribution, center, accurate bounds)', async (t) => {
  const dir = makeTempDir('dd-proto019-');
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
  const webp = makeVp8Webp();
  const png = makePng(96);

  // 1. Seed a WebP tile and build with --allow-mixed + new PNG tile: format MUST NOT be 'mixed'
  const dbPath = path.join(dir, 'proto.mbtiles');
  seedCleanArchive(dbPath, [{ z: 6, x: 45, y: 20, buf: webp }], { format: 'webp' });
  const mixPlan = [{ z: 6, x: 45, y: 20 }, { z: 6, x: 46, y: 20 }];
  process.exitCode = 0;
  const rMix = await mbtiles.main(['--out', dbPath, '--cache', path.join(dir, 'c-mix'), '--allow-mixed'], {
    plan: mixPlan,
    downloadTile: async () => png,
    detectWebpEncoder: () => null,
    delayMs: 0,
    failDelayMs: 0
  });
  assert.equal(rMix.replaced, true);
  assert.notEqual(rMix.format, 'mixed', 'MBTiles 1.3 forbids non-standard format="mixed"');
  assert.ok(['webp', 'png'].includes(rMix.format), `Expected valid MBTiles 1.3 format token, got: ${rMix.format}`);

  const db = new DatabaseSync(dbPath, { readOnly: true });
  const metaSql = db.prepare("SELECT sql FROM sqlite_master WHERE type='table' AND name='metadata'").get().sql;
  assert.match(metaSql, /PRIMARY KEY/i, 'metadata table must have PRIMARY KEY');
  const rows = Object.fromEntries(db.prepare('SELECT name, value FROM metadata').all().map((r) => [r.name, r.value]));
  db.close();

  assert.notEqual(rows.format, 'mixed', 'metadata.format must not be "mixed"');
  assert.ok(rows.center && rows.center.split(',').length === 3, 'metadata.center must be present');
  assert.match(rows.attribution || '', /OpenStreetMap/i, 'metadata.attribution must credit OpenStreetMap');
  // Tiles (6,45,20) and (6,46,20) span lon [73.125, 84.375]
  const [minLon, minLat, maxLon, maxLat] = rows.bounds.split(',').map(Number);
  assert.ok(minLon <= 73.1251 && maxLon >= 84.3749, `bounds must cover written tiles [73.125..84.375], got ${rows.bounds}`);
  assert.ok(minLat < maxLat && minLat >= -85.06 && maxLat <= 85.06, `bounds lat must be valid, got ${rows.bounds}`);

  // 2. verifyArchive rejects archive with non-standard metadata.format = 'mixed'
  const badFmtDb = path.join(dir, 'bad-mixed.mbtiles');
  seedCleanArchive(badFmtDb, [{ z: 6, x: 45, y: 20, buf: webp }], { format: 'mixed' });
  process.exitCode = 0;
  const badVer = await mbtiles.main(['--verify-only', '--allow-mixed', '--out', badFmtDb], {
    plan: [{ z: 6, x: 45, y: 20 }]
  });
  assert.equal(badVer.valid, false, 'verifyArchive must reject non-standard metadata.format="mixed"');
  process.exitCode = 0;
});

test('PROTO-014: isValidPngBuffer enforces IHDR CRC-32, >=1 IDAT chunk, PLTE for indexed, and trailing IEND', () => {
  // Valid W3C PNG passes
  const validPng = makePng(96);
  assert.equal(mbtiles.isValidPngBuffer(validPng), true, 'Valid W3C PNG with valid IHDR CRC + IDAT + IEND must pass');

  // 67B corrupt PNG with garbage IHDR CRC (0x00000000) and 0 IDAT chunks MUST be rejected
  const corrupt67 = Buffer.alloc(67, 0x00);
  Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]).copy(corrupt67, 0);
  Buffer.from([0x00, 0x00, 0x00, 0x0d, 0x49, 0x48, 0x44, 0x52]).copy(corrupt67, 8);
  corrupt67.writeUInt32BE(256, 16);
  corrupt67.writeUInt32BE(256, 20);
  corrupt67[24] = 8; corrupt67[25] = 6;
  Buffer.from([0x00, 0x00, 0x00, 0x00, 0x49, 0x45, 0x4e, 0x44, 0xae, 0x42, 0x60, 0x82]).copy(corrupt67, 55);
  assert.equal(mbtiles.isValidPngBuffer(corrupt67), false, '67B corrupt PNG with garbage IHDR CRC and 0 IDAT must fail');

  // Valid PNG with 1-bit flipped in IHDR CRC MUST be rejected
  const badCrc = Buffer.from(validPng);
  badCrc[32] ^= 0xff;
  assert.equal(mbtiles.isValidPngBuffer(badCrc), false, 'PNG with corrupted IHDR CRC-32 must fail');

  // Valid IHDR CRC + tEXt + IEND with 0 IDAT chunks MUST be rejected
  const sig = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]);
  const ihdrPayload = Buffer.alloc(13, 0);
  ihdrPayload.writeUInt32BE(256, 0);
  ihdrPayload.writeUInt32BE(256, 4);
  ihdrPayload[8] = 8; ihdrPayload[9] = 6;
  const noIdat = Buffer.concat([
    sig,
    makePngChunk('IHDR', ihdrPayload),
    makePngChunk('tEXt', Buffer.alloc(24, 0x41)),
    makePngChunk('IEND', Buffer.alloc(0))
  ]);
  assert.equal(mbtiles.isValidPngBuffer(noIdat), false, 'PNG with valid IHDR CRC and IEND but 0 IDAT chunks must fail');

  // Indexed colorType=3 without PLTE MUST be rejected; with PLTE passes
  const idxIhdr = Buffer.from(ihdrPayload);
  idxIhdr[8] = 8; idxIhdr[9] = 3;
  const indexedNoPlte = Buffer.concat([
    sig,
    makePngChunk('IHDR', idxIhdr),
    makePngChunk('IDAT', Buffer.alloc(24, 0x42)),
    makePngChunk('IEND', Buffer.alloc(0))
  ]);
  assert.equal(mbtiles.isValidPngBuffer(indexedNoPlte), false, 'Indexed PNG (colorType=3) without PLTE must fail');
  const indexedWithPlte = Buffer.concat([
    sig,
    makePngChunk('IHDR', idxIhdr),
    makePngChunk('PLTE', Buffer.from([0x10, 0x20, 0x30, 0x40, 0x50, 0x60])),
    makePngChunk('IDAT', Buffer.alloc(24, 0x42)),
    makePngChunk('IEND', Buffer.alloc(0))
  ]);
  assert.equal(mbtiles.isValidPngBuffer(indexedWithPlte), true, 'Indexed PNG (colorType=3) with valid PLTE + IDAT + IEND must pass');
});

test('PROTO-015: isValidWebpBuffer enforces RIFF exact-end, mandatory 0x00 odd pad, VP8 show_frame==1, and VP8X anim/static consistency', () => {
  const buildRiff = (chunks, trailing = Buffer.alloc(0)) => {
    const riffSize = 4 + chunks.length;
    const out = Buffer.alloc(8 + riffSize + trailing.length);
    out.write('RIFF', 0, 'ascii');
    out.writeUInt32LE(riffSize, 4);
    out.write('WEBP', 8, 'ascii');
    chunks.copy(out, 12);
    trailing.copy(out, 12 + chunks.length);
    return out;
  };
  const buildVp8l = (w, h) => {
    const bits = (((w - 1) & 0x3fff) | (((h - 1) & 0x3fff) << 14)) >>> 0;
    // RFC 9649 §2.7: odd chunkSize=7 (>5) with 2 payload bytes so odd-pad & payload checks both apply
    const out = Buffer.alloc(15, 0);
    out.write('VP8L', 0, 'ascii');
    out.writeUInt32LE(7, 4);
    out[8] = 0x2f;
    out.writeUInt32LE(bits, 9);
    out[13] = 0x10;
    out[14] = 0x00;
    return out;
  };
  const buildVp8x = (w, h, flags = 0) => {
    const out = Buffer.alloc(18, 0);
    out.write('VP8X', 0, 'ascii');
    out.writeUInt32LE(10, 4);
    out[8] = flags & 0xff;
    out[12] = (w - 1) & 0xff; out[13] = ((w - 1) >>> 8) & 0xff; out[14] = ((w - 1) >>> 16) & 0xff;
    out[15] = (h - 1) & 0xff; out[16] = ((h - 1) >>> 8) & 0xff; out[17] = ((h - 1) >>> 16) & 0xff;
    return out;
  };
  const buildAnim = () => {
    const out = Buffer.alloc(14, 0);
    out.write('ANIM', 0, 'ascii');
    out.writeUInt32LE(6, 4);
    return out;
  };
  const buildAnmf = (w, h, inner) => {
    const innerPad = (inner.length & 1) ? Buffer.from([0]) : Buffer.alloc(0);
    const payloadLen = 16 + inner.length + innerPad.length;
    const pad = payloadLen & 1;
    const out = Buffer.alloc(8 + payloadLen + pad, 0);
    out.write('ANMF', 0, 'ascii');
    out.writeUInt32LE(payloadLen, 4);
    out[14] = (w - 1) & 0xff; out[15] = ((w - 1) >>> 8) & 0xff; out[16] = ((w - 1) >>> 16) & 0xff;
    out[17] = (h - 1) & 0xff; out[18] = ((h - 1) >>> 8) & 0xff; out[19] = ((h - 1) >>> 16) & 0xff;
    inner.copy(out, 24);
    innerPad.copy(out, 24 + inner.length);
    return out;
  };

  const vp8l = buildVp8l(256, 256);
  const vp8lPad = Buffer.concat([vp8l, Buffer.from([0x00])]);

  // All 7 invalid WebP fixtures from RFC 9649 / RFC 6386 MUST fail
  assert.equal(mbtiles.isValidWebpBuffer(makeVp8Webp(256, 256, 0)), false, '1. VP8 show_frame=0 must be rejected');
  assert.equal(mbtiles.isValidWebpBuffer(buildRiff(Buffer.concat([buildVp8x(256, 256, 0), vp8lPad]), Buffer.from([1, 2, 3, 4]))), false, '2. +4B trailing RIFF junk must be rejected');
  assert.equal(mbtiles.isValidWebpBuffer(buildRiff(vp8l)), false, '3. Missing odd-chunk RIFF pad must be rejected');
  assert.equal(mbtiles.isValidWebpBuffer(buildRiff(Buffer.concat([vp8l, Buffer.from([0x01])]))), false, '4. Non-zero 0x01 odd-chunk pad must be rejected');
  assert.equal(mbtiles.isValidWebpBuffer(buildRiff(Buffer.concat([buildVp8x(256, 256, 0), buildAnmf(256, 256, vp8l)]))), false, '5. VP8X flags=0 with ANMF must be rejected');
  assert.equal(mbtiles.isValidWebpBuffer(buildRiff(Buffer.concat([buildVp8x(256, 256, 0x02), buildAnim(), vp8lPad]))), false, '6. VP8X flags=0x02 with static VP8L must be rejected');
  assert.equal(mbtiles.isValidWebpBuffer(buildRiff(Buffer.concat([buildVp8x(256, 256, 0), vp8lPad, vp8lPad]))), false, '7. Duplicate static VP8L must be rejected');

  // Compliant WebP fixtures MUST pass
  assert.equal(mbtiles.isValidWebpBuffer(makeVp8Webp(256, 256, 1)), true, 'Valid VP8 show_frame=1 must pass');
  assert.equal(mbtiles.isValidWebpBuffer(buildRiff(vp8lPad)), true, 'Valid odd VP8L with 0x00 pad must pass');
  assert.equal(mbtiles.isValidWebpBuffer(buildRiff(Buffer.concat([buildVp8x(256, 256, 0), vp8lPad]))), true, 'Valid static VP8X must pass');
  assert.equal(mbtiles.isValidWebpBuffer(buildRiff(Buffer.concat([buildVp8x(256, 256, 0x02), buildAnim(), buildAnmf(256, 256, vp8l)]))), true, 'Valid animated VP8X+ANIM+ANMF must pass');
});

test('PROTO-019 R1: shipped siberia_base.mbtiles has metadata PK, center, attribution, exact z6-z16 bounds, and --verify-only enforces them', async (t) => {
  const dir = makeTempDir('dd-proto019-r1-');
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
  const webp = makeVp8Webp();
  const singlePlan = [{ z: 6, x: 45, y: 20 }];

  // 1. Verify shipped siberia_base.mbtiles directly
  const sdb = new DatabaseSync(SHIPPED_DB, { readOnly: true });
  const metaSql = sdb.prepare("SELECT sql FROM sqlite_master WHERE type='table' AND name='metadata'").get().sql;
  const metaRows = Object.fromEntries(sdb.prepare('SELECT name, value FROM metadata').all().map((r) => [r.name, r.value]));
  const tileCnt = sdb.prepare('SELECT COUNT(*) AS c FROM tiles').get().c;
  sdb.close();

  assert.match(metaSql, /PRIMARY KEY/i, 'Shipped siberia_base.mbtiles metadata table must have PRIMARY KEY');
  assert.ok(metaRows.center && metaRows.center.split(',').length === 3, 'Shipped siberia_base.mbtiles must include metadata.center');
  assert.match(metaRows.attribution || '', /OpenStreetMap contributors \(ODbL\)/, 'Shipped siberia_base.mbtiles must include ODbL attribution');
  assert.equal(metaRows.bounds, '73.1250,52.4828,90.0000,58.8137', `Shipped bounds must match exact z6-z16 plan bounds, got ${metaRows.bounds}`);
  assert.equal(tileCnt, 1072, 'Shipped siberia_base.mbtiles must preserve all 1,072 tiles');

  // 2. --verify-only MUST reject archive missing metadata PK, center, attribution, or with clipped bounds
  const noPkDb = path.join(dir, 'nopk.mbtiles');
  const db1 = new DatabaseSync(noPkDb);
  db1.exec(`
    CREATE TABLE metadata (name TEXT, value TEXT);
    CREATE TABLE tiles (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_data BLOB);
    CREATE UNIQUE INDEX tile_index ON tiles (zoom_level, tile_column, tile_row);
  `);
  db1.prepare('INSERT INTO tiles VALUES (6, 45, 43, ?)').run(webp);
  for (const [k, v] of [['name', 'T'], ['format', 'webp'], ['minzoom', '6'], ['maxzoom', '6'], ['tile_count', '1'], ['bounds', '73.1250,52.4828,78.7500,55.7766'], ['center', '75.0,54.0,6'], ['attribution', '© OpenStreetMap contributors (ODbL)']]) {
    db1.prepare('INSERT INTO metadata VALUES (?, ?)').run(k, v);
  }
  db1.close();
  process.exitCode = 0;
  const rNoPk = await mbtiles.main(['--verify-only', '--out', noPkDb], { plan: singlePlan });
  assert.equal(rNoPk.valid, false, '--verify-only must reject metadata table without PRIMARY KEY');

  const noCenterDb = path.join(dir, 'nocenter.mbtiles');
  seedCleanArchive(noCenterDb, [{ z: 6, x: 45, y: 20, buf: webp }], { center: null });
  process.exitCode = 0;
  const rNoCenter = await mbtiles.main(['--verify-only', '--out', noCenterDb], { plan: singlePlan });
  assert.equal(rNoCenter.valid, false, '--verify-only must reject missing metadata.center');

  const noAttrDb = path.join(dir, 'noattr.mbtiles');
  seedCleanArchive(noAttrDb, [{ z: 6, x: 45, y: 20, buf: webp }], { attribution: null });
  process.exitCode = 0;
  const rNoAttr = await mbtiles.main(['--verify-only', '--out', noAttrDb], { plan: singlePlan });
  assert.equal(rNoAttr.valid, false, '--verify-only must reject missing metadata.attribution');

  const clippedBoundsDb = path.join(dir, 'clipped.mbtiles');
  seedCleanArchive(clippedBoundsDb, [{ z: 6, x: 45, y: 20, buf: webp }], { bounds: '75.5,52.5,76.0,53.0' });
  process.exitCode = 0;
  const rClipped = await mbtiles.main(['--verify-only', '--out', clippedBoundsDb], { plan: singlePlan });
  assert.equal(rClipped.valid, false, '--verify-only must reject clipped metadata.bounds not covering actual tiles');
  process.exitCode = 0;
});

test('PERF-009: verifyArchive uses single sequential SELECT + zero-copy Uint8Array validation with exact equivalence', async (t) => {
  const dir = makeTempDir('dd-perf009-');
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
  const webpBuf = makeVp8Webp(256, 256, 1);
  const pngBuf = makePng(96);

  // 1. Plain non-Buffer Uint8Array (as returned by node:sqlite) validates cleanly without Buffer.from copies
  const webpU8 = new Uint8Array(webpBuf.buffer.slice(webpBuf.byteOffset, webpBuf.byteOffset + webpBuf.byteLength));
  const pngU8 = new Uint8Array(pngBuf.buffer.slice(pngBuf.byteOffset, pngBuf.byteOffset + pngBuf.byteLength));
  const badU8 = new Uint8Array([0x52, 0x49, 0x46, 0x46, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0]);
  assert.equal(Buffer.isBuffer(webpU8), false, 'Fixture must be plain Uint8Array (not Buffer)');
  assert.equal(Buffer.isBuffer(pngU8), false, 'Fixture must be plain Uint8Array (not Buffer)');
  assert.equal(mbtiles.isValidWebpBuffer(webpU8), true, 'isValidWebpBuffer must accept zero-copy Uint8Array');
  assert.equal(mbtiles.isValidPngBuffer(pngU8), true, 'isValidPngBuffer must accept zero-copy Uint8Array');
  assert.equal(mbtiles.detectTileFormat(webpU8), 'webp', 'detectTileFormat must accept zero-copy WebP Uint8Array');
  assert.equal(mbtiles.detectTileFormat(pngU8), 'png', 'detectTileFormat must accept zero-copy PNG Uint8Array');
  assert.equal(mbtiles.isValidTileBuffer(webpU8), true);
  assert.equal(mbtiles.isValidTileBuffer(pngU8), true);
  assert.equal(mbtiles.isValidWebpBuffer(badU8), false, 'Corrupt Uint8Array must fail WebP validation');
  assert.equal(mbtiles.detectTileFormat(badU8), null, 'Corrupt Uint8Array must return null format');

  // 2. Single sequential table scan in verifyArchive() (no per-tile point SELECTs or Buffer.from(row.tile_data))
  const verifySrc = mbtiles.verifyArchive.toString();
  assert.doesNotMatch(
    verifySrc,
    /SELECT\s+tile_data\s+FROM\s+tiles\s+WHERE/i,
    'verifyArchive must NOT run per-tile point SELECTs'
  );
  assert.doesNotMatch(
    verifySrc,
    /Buffer\.from\(\s*row\.tile_data\s*\)/,
    'verifyArchive must NOT copy tile_data via Buffer.from(row.tile_data)'
  );
  assert.match(
    verifySrc,
    /SELECT\s+zoom_level\s*,\s*tile_column\s*,\s*tile_row\s*,\s*tile_data\s+FROM\s+tiles/i,
    'verifyArchive must scan tiles sequentially via a single SELECT'
  );

  // 3. Exact counts on shipped siberia_base.mbtiles (1,072 valid WebP tiles; strict rejects frozen legacy, --allow-legacy-shipped verifies)
  process.exitCode = 0;
  const shippedStrictRes = mbtiles.verifyArchive(SHIPPED_DB, mbtiles.buildTilePlan());
  assert.equal(shippedStrictRes.valid, false, 'Frozen legacy shipped DB must fail strict default verifyArchive()');
  const shippedRes = mbtiles.verifyArchive(SHIPPED_DB, mbtiles.buildTilePlan(), { allowLegacyShipped: true });
  assert.equal(shippedRes.valid, true);
  assert.equal(shippedRes.planned, 1072);
  assert.equal(shippedRes.webpCount, 1072);
  assert.equal(shippedRes.pngCount, 0);
  assert.equal(shippedRes.missing, 0);
  assert.equal(shippedRes.invalid, 0);
  assert.equal(shippedRes.extraRows, 0);

  // 4. Negative equivalence: missing tile, corrupt tile, NULL tile_data, extra out-of-range row, and duplicate coord row
  const plan2 = [{ z: 6, x: 45, y: 20 }, { z: 6, x: 46, y: 20 }];

  const missDb = path.join(dir, 'missing.mbtiles');
  seedCleanArchive(missDb, [{ z: 6, x: 45, y: 20, buf: webpBuf }], { tile_count: '1' });
  process.exitCode = 0;
  const rMiss = mbtiles.verifyArchive(missDb, plan2);
  assert.equal(rMiss.valid, false);
  assert.equal(rMiss.missing, 1);
  assert.equal(rMiss.webpCount, 1);

  const corruptDb = path.join(dir, 'corrupt_tile.mbtiles');
  seedCleanArchive(corruptDb, [
    { z: 6, x: 45, y: 20, buf: webpBuf },
    { z: 6, x: 46, y: 20, buf: Buffer.from('CORRUPT_TILE_PAYLOAD_BYTES_123456') }
  ]);
  process.exitCode = 0;
  const rCorrupt = mbtiles.verifyArchive(corruptDb, plan2);
  assert.equal(rCorrupt.valid, false);
  assert.equal(rCorrupt.invalid, 1);
  assert.equal(rCorrupt.webpCount, 1);
  assert.equal(rCorrupt.missing, 0);

  const nullBlobDb = path.join(dir, 'null_blob.mbtiles');
  seedCleanArchive(nullBlobDb, [{ z: 6, x: 45, y: 20, buf: webpBuf }], { tile_count: '2' });
  const ndb = new DatabaseSync(nullBlobDb);
  ndb.prepare('INSERT INTO tiles (zoom_level, tile_column, tile_row, tile_data) VALUES (?, ?, ?, NULL)')
    .run(6, 46, mbtiles.osmYToTmsY(20, 6));
  ndb.close();
  process.exitCode = 0;
  const rNull = mbtiles.verifyArchive(nullBlobDb, plan2);
  assert.equal(rNull.valid, false);
  assert.equal(rNull.missing, 1);

  const dupDb = path.join(dir, 'dup_row.mbtiles');
  const ddb = new DatabaseSync(dupDb);
  ddb.exec(`
    CREATE TABLE metadata (name TEXT PRIMARY KEY, value TEXT);
    CREATE TABLE tiles (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_data BLOB);
  `);
  const insT = ddb.prepare('INSERT INTO tiles VALUES (?, ?, ?, ?)');
  insT.run(6, 45, mbtiles.osmYToTmsY(20, 6), webpBuf);
  insT.run(6, 45, mbtiles.osmYToTmsY(20, 6), webpBuf);
  for (const [k, v] of [
    ['name', 'Dup'], ['format', 'webp'], ['minzoom', '6'], ['maxzoom', '6'],
    ['tile_count', '2'], ['bounds', '-180,-85,180,85'], ['center', '86.0873,55.3550,6'],
    ['attribution', '© OpenStreetMap contributors (ODbL)']
  ]) {
    ddb.prepare('INSERT INTO metadata VALUES (?, ?)').run(k, v);
  }
  ddb.close();
  process.exitCode = 0;
  const rDup = mbtiles.verifyArchive(dupDb, [{ z: 6, x: 45, y: 20 }]);
  assert.equal(rDup.valid, false, 'Archive lacking mandatory UNIQUE tile index / containing duplicate coord row must fail');
  assert.match(rDup.errors.join('; '), /UNIQUE index|extra/i);
  process.exitCode = 0;
});

test('TIER2-CLI: --doctor reports environment, pyramid continuity, and parses cleanly', async () => {
  const cli = mbtiles.parseCliArgs(['--doctor']);
  assert.equal(cli.doctor, true);
  assert.match(mbtiles.formatCliUsage(), /--doctor/);

  const cont = mbtiles.analyzePyramidContinuity(mbtiles.buildTilePlan());
  assert.ok(cont.totalTiles > 1072, `Contiguous parent-closed plan must exceed legacy 1072 tiles, got ${cont.totalTiles}`);
  assert.deepEqual(cont.zoomRange, [6, 16]);
  assert.deepEqual(cont.horizontalGapsByZoom, {});
  assert.deepEqual(cont.orphansByZoom, {});
  assert.deepEqual(cont.missingZooms, []);

  const doc = await mbtiles.main(['--doctor', '--allow-legacy-shipped', '--out', SHIPPED_DB], {
    detectWebpEncoder: () => 'cwebp'
  });
  assert.equal(doc.doctor, true);
  assert.equal(doc.ok, true);
  assert.equal(doc.exitCode, 0);
  assert.equal(doc.archiveExists, true);
  assert.equal(doc.encoder, 'cwebp');
  assert.ok(doc.checks.length >= 6);
  const webpCheck = doc.checks.find((c) => c.name === 'webp_encoder');
  assert.equal(webpCheck?.status, 'OK');
  assert.equal(webpCheck?.detail, 'cwebp');

  const docNoEnc = await mbtiles.main(['--doctor', '--allow-legacy-shipped', '--out', SHIPPED_DB], {
    detectWebpEncoder: () => null
  });
  assert.equal(docNoEnc.encoder, null);
  assert.equal(docNoEnc.checks.find((c) => c.name === 'webp_encoder')?.status, 'WARN');
  process.exitCode = 0;
});
