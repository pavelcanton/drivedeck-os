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

function makeVp8Webp(w = 256, h = 256) {
  const b = Buffer.alloc(32, 0);
  b.write('RIFF', 0, 'ascii');
  b.writeUInt32LE(24, 4);
  b.write('WEBP', 8, 'ascii');
  b.write('VP8 ', 12, 'ascii');
  b.writeUInt32LE(12, 16);
  b[20] = 0x00; b[21] = 0x00; b[22] = 0x00;
  b[23] = 0x9d; b[24] = 0x01; b[25] = 0x2a;
  b.writeUInt16LE(w, 26);
  b.writeUInt16LE(h, 28);
  return b;
}

function makePng(totalLen = 96) {
  const b = Buffer.alloc(totalLen, 0x41);
  Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]).copy(b, 0);
  Buffer.from([0x00, 0x00, 0x00, 0x0d, 0x49, 0x48, 0x44, 0x52]).copy(b, 8);
  b.writeUInt32BE(256, 16);
  b.writeUInt32BE(256, 20);
  b[24] = 8; b[25] = 6; b[26] = 0; b[27] = 0; b[28] = 0;
  Buffer.from([0x00, 0x00, 0x00, 0x00, 0x49, 0x45, 0x4e, 0x44, 0xae, 0x42, 0x60, 0x82]).copy(b, totalLen - 12);
  return b;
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
    attribution: '© OpenStreetMap contributors (ODbL)',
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
  assert.equal(process.exitCode, 1, '--verify-only --format png must set exitCode=1');

  // 2. Shipped baseline fails --format png and passes default --verify-only
  const shippedWrong = runCli(['--verify-only', '--format', 'png', '--out', SHIPPED_DB]);
  assert.notEqual(shippedWrong.status, 0, 'CLI --verify-only --format png on WebP shipped DB must exit non-zero');
  const shippedOk = runCli(['--verify-only', '--out', SHIPPED_DB]);
  assert.equal(shippedOk.status, 0, 'CLI --verify-only on clean shipped WebP DB must exit 0');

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
  assert.equal(process.exitCode, 1);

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
  assert.equal(process.exitCode, 1);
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
