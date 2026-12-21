import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { DatabaseSync } from 'node:sqlite';
import test from 'node:test';
import { fileURLToPath } from 'node:url';

import * as mbtiles from './build_siberia_mbtiles.mjs';
import * as validators from './mbtiles/validators.mjs';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const REPO_ROOT = path.resolve(__dirname, '..');
const SHIPPED_DB = path.resolve(REPO_ROOT, 'app/src/main/assets/map/siberia_base.mbtiles');
const ODBL_ATTRIBUTION =
  '© OpenStreetMap contributors — ODbL 1.0 (https://opendatacommons.org/licenses/odbl/1-0/ | https://www.openstreetmap.org/copyright)';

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
  crcBuf.writeUInt32BE(crc32Bytes(Buffer.concat([typeBuf, payload])) >>> 0, 0);
  return Buffer.concat([lenBuf, typeBuf, payload, crcBuf]);
}

function makeValidPng() {
  const sig = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]);
  const ihdr = Buffer.alloc(13, 0);
  ihdr.writeUInt32BE(256, 0);
  ihdr.writeUInt32BE(256, 4);
  ihdr[8] = 8;
  ihdr[9] = 6;
  return Buffer.concat([
    sig,
    makePngChunk('IHDR', ihdr),
    makePngChunk('IDAT', Buffer.alloc(24, 0x78)),
    makePngChunk('IEND', Buffer.alloc(0))
  ]);
}

function makeValidWebp() {
  const chunkSize = 16;
  const vp8 = Buffer.alloc(8 + chunkSize, 0);
  vp8.write('VP8 ', 0, 'ascii');
  vp8.writeUInt32LE(chunkSize, 4);
  const frameTag = (2 << 5) | 0x10;
  vp8[8] = frameTag & 0xff;
  vp8[9] = (frameTag >>> 8) & 0xff;
  vp8[10] = (frameTag >>> 16) & 0xff;
  vp8[11] = 0x9d;
  vp8[12] = 0x01;
  vp8[13] = 0x2a;
  vp8.writeUInt16LE(256, 14);
  vp8.writeUInt16LE(256, 16);
  const out = Buffer.alloc(12 + vp8.length);
  out.write('RIFF', 0, 'ascii');
  out.writeUInt32LE(4 + vp8.length, 4);
  out.write('WEBP', 8, 'ascii');
  vp8.copy(out, 12);
  return out;
}

function seedArchive(dbPath, tiles) {
  const db = new DatabaseSync(dbPath);
  db.exec(`
    CREATE TABLE metadata (name TEXT PRIMARY KEY, value TEXT);
    CREATE TABLE tiles (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_data BLOB);
    CREATE UNIQUE INDEX tile_index ON tiles (zoom_level, tile_column, tile_row);
  `);
  const insT = db.prepare('INSERT INTO tiles (zoom_level, tile_column, tile_row, tile_data) VALUES (?, ?, ?, ?)');
  for (const t of tiles) {
    insT.run(t.z, t.x, (2 ** t.z) - 1 - t.y, t.buf);
  }
  const insM = db.prepare('INSERT INTO metadata (name, value) VALUES (?, ?)');
  const meta = {
    name: 'Perf005 Test Archive',
    format: 'webp',
    attribution: ODBL_ATTRIBUTION,
    bounds: '-180.0,-85.0,180.0,85.0',
    center: '86.0873,55.3550,10',
    minzoom: '6',
    maxzoom: '6',
    tile_count: String(tiles.length)
  };
  for (const [k, v] of Object.entries(meta)) insM.run(k, v);
  db.close();
}

test('PERF-005: drops redundant PRAGMA quick_check while preserving full PRAGMA integrity_check corruption detection', (t) => {
  const verifierSrc = fs.readFileSync(path.join(__dirname, 'mbtiles', 'verifier.mjs'), 'utf8');
  assert.doesNotMatch(
    verifierSrc,
    /PRAGMA\s+quick_check/i,
    'verifier.mjs must drop redundant PRAGMA quick_check when PRAGMA integrity_check runs unconditionally'
  );
  const verifyFnSrc = mbtiles.verifyArchive.toString();
  const idxTrusted = verifyFnSrc.indexOf('trusted_schema');
  const idxMaster = verifyFnSrc.indexOf('sqlite_master');
  const idxInteg = verifyFnSrc.indexOf('integrity_check');
  assert.ok(idxTrusted >= 0 && idxMaster > idxTrusted && idxInteg > idxMaster,
    'SEC-014 ordering preserved: trusted_schema=OFF -> sqlite_master -> PRAGMA integrity_check');

  // Verify real shipped legacy archive still verifies cleanly
  const shippedRes = mbtiles.verifyArchive(SHIPPED_DB, mbtiles.buildTilePlan(), {
    allowLegacyShipped: true,
    quiet: true
  });
  assert.equal(shippedRes.valid, true, 'Frozen shipped archive must remain valid under --allow-legacy-shipped');
  assert.equal(shippedRes.webpCount, 1072);

  // Verify real B-tree/page corruption is STILL caught by PRAGMA integrity_check
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'dd-perf005-corrupt-'));
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
  const corruptDb = path.join(dir, 'corrupt-btree.mbtiles');
  const webp = makeValidWebp();
  const tiles = Array.from({ length: 16 }, (_, i) => ({ z: 6, x: 40 + i, y: 20, buf: Buffer.concat([webp, Buffer.alloc(0)]) }));
  seedArchive(corruptDb, tiles);
  const okBefore = mbtiles.verifyArchive(corruptDb, tiles.map(({ z, x, y }) => ({ z, x, y })), { quiet: true });
  assert.equal(okBefore.valid, true);

  // Corrupt the B-tree page header of the final 4096-byte SQLite page (leaving page 1 header + sqlite_master intact)
  const raw = fs.readFileSync(corruptDb);
  assert.ok(raw.length >= 8192, `Expected multi-page SQLite file, got ${raw.length} B`);
  const pageOff = raw.length - 4096;
  for (let i = 0; i < 64; i++) raw[pageOff + i] ^= 0xff;
  fs.writeFileSync(corruptDb, raw);

  const afterCorrupt = mbtiles.verifyArchive(corruptDb, tiles.map(({ z, x, y }) => ({ z, x, y })), { quiet: true });
  assert.equal(afterCorrupt.valid, false, 'PRAGMA integrity_check must still detect corrupted SQLite pages without PRAGMA quick_check');
  assert.ok(
    afterCorrupt.errors.some((e) => /integrity_check|malformed|corrupt/i.test(e)),
    `Expected integrity_check/malformed error, got: ${afterCorrupt.errors.join('; ')}`
  );
});

test('PERF-005: encodePngToWebp uses zero per-tile mkdtempSync/rmSync via stdin/stdout pipe and validates output', () => {
  const validatorsSrc = fs.readFileSync(path.join(__dirname, 'mbtiles', 'validators.mjs'), 'utf8');
  assert.doesNotMatch(
    validatorsSrc,
    /\bmkdtempSync\s*\(/,
    'validators.mjs encodePngToWebp must NOT call mkdtempSync per tile'
  );
  assert.doesNotMatch(
    validatorsSrc,
    /\brmSync\s*\(/,
    'validators.mjs encodePngToWebp must NOT call rmSync per tile'
  );

  const png = makeValidPng();
  const expectedWebp = makeValidWebp();
  const seenCalls = [];
  const fakeSpawn = (cmd, args, opts) => {
    seenCalls.push({ cmd, args, hasInputBuffer: Buffer.isBuffer(opts?.input) && opts.input.equals(png) });
    return { status: 0, stdout: expectedWebp, stderr: Buffer.alloc(0), error: null };
  };

  for (const enc of ['cwebp', 'ffmpeg']) {
    const out = validators.encodePngToWebp(png, enc, { spawnSync: fakeSpawn });
    assert.equal(validators.isValidWebpBuffer(out), true, `encodePngToWebp(${enc}) must return valid WebP buffer`);
    assert.deepEqual(out, expectedWebp);
  }
  assert.equal(seenCalls.length, 2);
  assert.equal(seenCalls[0].cmd, 'cwebp');
  assert.equal(seenCalls[0].hasInputBuffer, true, 'cwebp must receive PNG bytes via stdin input buffer');
  assert.ok(seenCalls[0].args.includes('-o') && seenCalls[0].args.includes('-'), 'cwebp must write to stdout (-o -)');
  assert.equal(seenCalls[1].cmd, 'ffmpeg');
  assert.equal(seenCalls[1].hasInputBuffer, true, 'ffmpeg must receive PNG bytes via stdin input buffer');
  assert.ok(seenCalls[1].args.includes('pipe:0') && seenCalls[1].args.includes('pipe:1'), 'ffmpeg must use pipe:0 -> pipe:1');

  // Rejects bad stdout buffer, non-zero exit, invalid PNG, and unsupported encoder
  assert.throws(
    () => validators.encodePngToWebp(png, 'cwebp', { spawnSync: () => ({ status: 0, stdout: Buffer.from('not-webp'), stderr: Buffer.alloc(0) }) }),
    /invalid WebP buffer/i
  );
  assert.throws(
    () => validators.encodePngToWebp(png, 'ffmpeg', { spawnSync: () => ({ status: 1, stdout: Buffer.alloc(0), stderr: Buffer.from('boom') }) }),
    /ffmpeg failed.*boom/i
  );
  assert.throws(() => validators.encodePngToWebp(Buffer.from('bad'), 'cwebp', { spawnSync: fakeSpawn }), /invalid PNG/i);
  assert.throws(() => validators.encodePngToWebp(png, 'magick', { spawnSync: fakeSpawn }), /Unsupported WebP encoder/i);
});

test('PERF-005: builder.mjs eliminates duplicate readExistingTile() scan (<=1 call per tile)', async (t) => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'dd-perf005-build-'));
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
  const builderSrc = fs.readFileSync(path.join(__dirname, 'mbtiles', 'builder.mjs'), 'utf8');
  const readSites = builderSrc.match(/\breadExistingTile\s*\(/g) || [];
  assert.equal(readSites.length, 1, `builder.mjs must contain exactly 1 readExistingTile call site, got ${readSites.length}`);
  assert.match(builderSrc, /prefetched\.has\(/, 'builder.mjs must reuse prefetched tile cache without re-reading');

  // End-to-end build reusing existing tiles + downloading new tile
  const outDb = path.join(dir, 'reuse.mbtiles');
  const webp = makeValidWebp();
  const tileA = { z: 6, x: 45, y: 20 };
  const tileB = { z: 6, x: 46, y: 20 };
  seedArchive(outDb, [{ ...tileA, buf: webp }]);

  let downloads = 0;
  const res = await mbtiles.main(['--format', 'webp', '--out', outDb, '--cache', path.join(dir, 'cache')], {
    plan: [tileA, tileB],
    downloadTile: async () => { downloads++; return webp; },
    delayMs: 0,
    failDelayMs: 0
  });
  assert.equal(res.replaced, true);
  assert.equal(res.reused, 1);
  assert.equal(res.downloaded, 1);
  assert.equal(downloads, 1);
  assert.equal(mbtiles.verifyArchive(outDb, [tileA, tileB], { quiet: true }).valid, true);
});
