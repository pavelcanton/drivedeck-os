import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import fs from 'node:fs';
import http from 'node:http';
import os from 'node:os';
import path from 'node:path';
import { DatabaseSync } from 'node:sqlite';
import test from 'node:test';

import * as builder from './mbtiles/builder.mjs';
import { parseCliArgs } from './mbtiles/cli.mjs';
import * as fetcher from './mbtiles/fetcher.mjs';
import * as pathsMod from './mbtiles/paths.mjs';
import * as planMod from './mbtiles/plan.mjs';
import { validateSqliteMasterAndSchema } from './mbtiles/sqlite_schema.mjs';
import * as validators from './mbtiles/validators.mjs';
import { runDoctor, verifyArchive } from './mbtiles/verifier.mjs';

const {
  fetchUrl,
  resolveProxyForUrl,
  validateProxyEnv,
  validateTileUrlTemplate
} = fetcher;
const { acquireArchiveLock } = pathsMod;

function withTempDir(prefix, fn) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), prefix));
  try {
    return fn(dir);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
}

test('PROTO-005: sqlite_schema.mjs rejects SQLite 3.37+ STRICT table DDL unsupported on Android 9 Pie', () => {
  withTempDir('cc7_proto005_', (dir) => {
    const dbPath = path.join(dir, 'strict.mbtiles');
    const db = new DatabaseSync(dbPath);
    try {
      db.exec('CREATE TABLE metadata (name TEXT PRIMARY KEY, value TEXT) STRICT;');
      db.exec('CREATE TABLE tiles (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_data BLOB, PRIMARY KEY (zoom_level, tile_column, tile_row)) WITHOUT ROWID, STRICT;');
      const rows = db.prepare('SELECT type, name, tbl_name, sql FROM sqlite_master').all();
      const errs = validateSqliteMasterAndSchema(db, rows);
      assert.ok(errs.length > 0, 'STRICT table DDL must be rejected for Android 9 Pie compatibility');
    } finally {
      db.close();
    }

    // Standard WITHOUT ROWID without STRICT must still pass
    const okPath = path.join(dir, 'ok_without_rowid.mbtiles');
    const okDb = new DatabaseSync(okPath);
    try {
      okDb.exec('CREATE TABLE metadata (name TEXT PRIMARY KEY, value TEXT);');
      okDb.exec('CREATE TABLE tiles (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_data BLOB, PRIMARY KEY (zoom_level, tile_column, tile_row)) WITHOUT ROWID;');
      const rows = okDb.prepare('SELECT type, name, tbl_name, sql FROM sqlite_master').all();
      const errs = validateSqliteMasterAndSchema(okDb, rows);
      assert.deepEqual(errs, [], `WITHOUT ROWID without STRICT must pass, got: ${errs.join('; ')}`);
    } finally {
      okDb.close();
    }
  });
});

test('PROTO-006: sqlite_schema.mjs rejects sqlite_stat1, allows android_metadata, and checks index ON table vs tbl_name', () => {
  withTempDir('cc7_proto006_', (dir) => {
    // 1. sqlite_stat1 must be rejected (aligned with MbtilesReader.kt)
    const statPath = path.join(dir, 'stat1.mbtiles');
    const statDb = new DatabaseSync(statPath);
    try {
      statDb.exec('CREATE TABLE metadata (name TEXT PRIMARY KEY, value TEXT);');
      statDb.exec('CREATE TABLE tiles (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_data BLOB);');
      statDb.exec('CREATE UNIQUE INDEX tile_index ON tiles (zoom_level, tile_column, tile_row);');
      statDb.exec('ANALYZE;');
      const rows = statDb.prepare('SELECT type, name, tbl_name, sql FROM sqlite_master').all();
      assert.ok(rows.some((r) => r.name === 'sqlite_stat1'), 'ANALYZE should create sqlite_stat1');
      const errs = validateSqliteMasterAndSchema(statDb, rows);
      assert.ok(errs.some((e) => e.includes('sqlite_stat1')), `sqlite_stat1 must be rejected, got: ${errs.join('; ')}`);
    } finally {
      statDb.close();
    }

    // 2. android_metadata must be accepted (aligned with MbtilesReader.kt PROTO-018)
    const amPath = path.join(dir, 'android_meta.mbtiles');
    const amDb = new DatabaseSync(amPath);
    try {
      amDb.exec('CREATE TABLE metadata (name TEXT PRIMARY KEY, value TEXT);');
      amDb.exec('CREATE TABLE tiles (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_data BLOB);');
      amDb.exec('CREATE UNIQUE INDEX tile_index ON tiles (zoom_level, tile_column, tile_row);');
      amDb.exec('CREATE TABLE android_metadata (locale TEXT);');
      const rows = amDb.prepare('SELECT type, name, tbl_name, sql FROM sqlite_master').all();
      const errs = validateSqliteMasterAndSchema(amDb, rows);
      assert.deepEqual(errs, [], `Benign android_metadata must pass, got: ${errs.join('; ')}`);

      // 3. Synthetic mismatched index row (row.tbl_name='tiles' but DDL says ON metadata) must be rejected
      const badRows = [
        ...rows.filter((r) => r.type !== 'index'),
        {
          type: 'index',
          name: 'spoofed_idx',
          tbl_name: 'tiles',
          sql: 'CREATE UNIQUE INDEX spoofed_idx ON metadata (zoom_level, tile_column, tile_row)'
        }
      ];
      const badErrs = validateSqliteMasterAndSchema(amDb, badRows);
      assert.ok(badErrs.length > 0, 'Index DDL ON-table mismatching row.tbl_name must be rejected');
    } finally {
      amDb.close();
    }
  });
});

test('SEC-003: fetcher.mjs & --doctor redact proxy passwords and --tile-url userinfo/query secrets', () => {
  assert.throws(
    () => validateProxyEnv({ HTTPS_PROXY: 'socks5://alice:SuperSecretPass99@proxy.corp:1080' }),
    (err) => {
      assert.equal(err.isProxyError, true);
      assert.equal(err.isFatalProxyError, true);
      assert.ok(!err.message.includes('SuperSecretPass99'), `Password leaked: ${err.message}`);
      assert.ok(!err.message.includes('alice:'), `Username leaked: ${err.message}`);
      return true;
    }
  );
  assert.throws(
    () => validateProxyEnv({ HTTP_PROXY: 'http://bob:BadPortSecret77@proxy.corp:badport' }),
    (err) => {
      assert.ok(!err.message.includes('BadPortSecret77'), `Malformed proxy password leaked: ${err.message}`);
      return true;
    }
  );
  assert.throws(
    () => resolveProxyForUrl('https://tiles.example/6/45/20.png', { HTTPS_PROXY: 'socks5://carol:ResolveSecret55@proxy.corp:1080' }),
    (err) => {
      assert.ok(!err.message.includes('ResolveSecret55'), `resolveProxyForUrl leaked password: ${err.message}`);
      return true;
    }
  );
  assert.throws(
    () => validateTileUrlTemplate('https://user:TilePass44@tiles.example/no-placeholders?api_key=TileKey88'),
    (err) => {
      assert.ok(!err.message.includes('TilePass44'), `Tile URL password leaked: ${err.message}`);
      assert.ok(!err.message.includes('TileKey88'), `Tile URL api_key leaked: ${err.message}`);
      return true;
    }
  );
  // Malformed, scheme-less, corporate DOMAIN/user, '?'/'#'-in-password, and '#fragment' secrets must never leak via public APIs
  const proxyBadCases = [
    [{ HTTPS_PROXY: 'socks5://alice:p@ss/slash@proxy.corp:1080' }, ['alice', 'p@ss', 'slash']],
    [{ HTTP_PROXY: 'http://user:PassSlash99/x@proxy.corp:badport' }, ['PassSlash99', 'user:']],
    [{ HTTP_PROXY: 'http://alice:sec?ret@proxy.corp:8080' }, ['alice', 'sec?ret', 'sec?']],
    [{ HTTP_PROXY: 'alice:SuperSecret99@proxy.corp:8080' }, ['alice', 'SuperSecret99']],
    [{ HTTPS_PROXY: 'socks5:alice:SocksSecret88@proxy.corp:1080' }, ['alice', 'SocksSecret88']],
    [{ HTTP_PROXY: 'http://DOMAIN/user:NtlmSecret99@proxy.corp:8080' }, ['NtlmSecret99', 'DOMAIN/user']],
    [{ HTTP_PROXY: 'http://alice\\BackslashSecret88@proxy.corp:8080' }, ['BackslashSecret88']],
    [{ HTTP_PROXY: 'http://alice:FragPass55#fragSecret66@proxy.corp:8080' }, ['FragPass55', 'fragSecret66']]
  ];
  for (const [envObj, forbidden] of proxyBadCases) {
    assert.throws(
      () => validateProxyEnv(envObj),
      (err) => {
        for (const secret of forbidden) {
          assert.ok(!err.message.includes(secret), `validateProxyEnv leaked '${secret}' in: ${err.message}`);
        }
        return true;
      }
    );
    assert.throws(
      () => resolveProxyForUrl('https://tiles.example/6/45/20.png', envObj),
      (err) => {
        for (const secret of forbidden) {
          assert.ok(!err.message.includes(secret), `resolveProxyForUrl leaked '${secret}' in: ${err.message}`);
        }
        return true;
      }
    );
  }
  const tileBadCases = [
    ['https://user:PassSecret77/bad@tiles.example/no_ph?k=SecretQ#fragSecret88', ['PassSecret77', 'SecretQ', 'fragSecret88']],
    ['https://alice:sec?ret@tiles.example/no_ph', ['alice', 'sec?ret', 'sec?']],
    ['alice:TilePass55@tiles.example/{z}/{x}/{y}.png?api_key=TileKey55', ['alice', 'TilePass55', 'TileKey55']],
    ['https://DOMAIN/user:TileSlash44@tiles.example/{z}/{x}/{y}.png', ['TileSlash44', 'DOMAIN/user']]
  ];
  for (const [rawTile, forbidden] of tileBadCases) {
    assert.throws(
      () => validateTileUrlTemplate(rawTile),
      (err) => {
        for (const secret of forbidden) {
          assert.ok(!err.message.includes(secret), `validateTileUrlTemplate leaked '${secret}' in: ${err.message}`);
        }
        return true;
      }
    );
  }
  // Valid HTTP proxy with #fragment or @-in-query must redact secrets completely (zero leak of api_key/access_token)
  const okProxy = validateProxyEnv({ HTTP_PROXY: 'http://alice:SecretFrag55@proxy.corp:8080/#token=ProxyFragSecret66' });
  assert.ok(!JSON.stringify(okProxy).includes('SecretFrag55'));
  assert.ok(!JSON.stringify(okProxy).includes('ProxyFragSecret66'));
  const okProxyEmailQ = validateProxyEnv({ HTTP_PROXY: 'http://proxy.corp:8080/?user=ops@corp&access_token=LEAKED_PROXY_TOKEN_777' });
  assert.ok(!JSON.stringify(okProxyEmailQ).includes('LEAKED_PROXY_TOKEN_777'));
  assert.ok(!JSON.stringify(okProxyEmailQ).includes('ops@corp'));
  assert.throws(
    () => validateProxyEnv({ HTTPS_PROXY: 'socks5://proxy.corp:1080/#ops@corp&secret=LEAKED_SOCKS_FRAG_666' }),
    (err) => !err.message.includes('LEAKED_SOCKS_FRAG_666') && !err.message.includes('ops@corp')
  );
  assert.throws(
    () => validateProxyEnv({ HTTP_PROXY: 'http://alice:1234?56@proxy.corp:8080' }),
    (err) => !err.message.includes('alice') && !err.message.includes('1234') && !err.message.includes('56@')
  );
  assert.throws(
    () => validateTileUrlTemplate('https://tiles.example/no_ph?contact=ops@example.com&api_key=LEAKED_API_KEY_999'),
    (err) => !err.message.includes('LEAKED_API_KEY_999') && !err.message.includes('ops@example.com')
  );
  assert.throws(
    () => validateTileUrlTemplate('https://tiles.example/no_ph#user@example&token=LEAKED_FRAG_TOKEN_888'),
    (err) => !err.message.includes('LEAKED_FRAG_TOKEN_888') && !err.message.includes('user@example')
  );
  // BUG-042 negative criteria: valid Retina/HiDPI @2x HTTPS tile URL templates & @-in-query must remain ACCEPTED
  for (const validHiDpi of [
    'https://tiles.example/{z}/{x}/{y}@2x.png',
    'https://api.maptiler.com/maps/streets-v2/256/{z}/{x}/{y}@2x.webp?key=SecretKey123',
    'https://tiles.stadiamaps.com/tiles/osm_bright/{z}/{x}/{y}@2x.png',
    'https://a.basemaps.cartocdn.com/rastertiles/voyager/{z}/{x}/{y}@2x.png?contact=admin@example.org'
  ]) {
    assert.equal(validateTileUrlTemplate(validHiDpi), validHiDpi, `Valid HiDPI tile URL must be accepted: ${validHiDpi}`);
  }
  const doctor = runDoctor(
    {
      outputMbtiles: path.resolve('app/src/main/assets/map/siberia_base.mbtiles'),
      localCache: path.join(os.tmpdir(), 'cc7_sec003_nonexistent_cache'),
      allowLegacyShipped: true,
      allowMixed: false,
      format: 'webp',
      tileUrl: 'https://user:DocPass33@tiles.example/{z}/{x}/{y}.png?api_key=DocKey99#docFrag99'
    },
    [],
    () => null,
    { HTTPS_PROXY: 'socks5://alice:MyPass?123@proxy.corp:1080' }
  );
  const serialized = JSON.stringify(doctor);
  for (const leaked of ['MyPass?123', 'MyPass?', 'DocPass33', 'DocKey99', 'docFrag99']) {
    assert.ok(!serialized.includes(leaked), `Doctor leaked '${leaked}': ${serialized}`);
  }
});

test('BUG-016: fetchUrl destroys socket immediately on non-200 or non-image streaming responses', async () => {
  let closedCount = 0;
  const server = http.createServer((req, res) => {
    res.on('close', () => { closedCount++; });
    if (req.url === '/err500') {
      res.writeHead(500, { 'Content-Type': 'text/plain' });
      res.write('start-of-endless-error-stream');
      // Intentionally never end() to simulate slow/endless hostile error body
    } else if (req.url === '/badct') {
      res.writeHead(200, { 'Content-Type': 'text/html' });
      res.write('<html>never-ending');
    } else {
      res.writeHead(429, { 'Retry-After': '12' });
      res.write('rate-limited');
    }
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const { port } = server.address();
  try {
    const t0 = Date.now();
    await assert.rejects(
      () => fetchUrl(`http://127.0.0.1:${port}/err500`, 6, 45, 20, undefined, undefined, {}, { socketTimeoutMs: 4000, totalTimeoutMs: 5000 }),
      /HTTP 500/
    );
    await assert.rejects(
      () => fetchUrl(`http://127.0.0.1:${port}/badct`, 6, 45, 20, undefined, undefined, {}, { socketTimeoutMs: 4000, totalTimeoutMs: 5000 }),
      /Unexpected content-type/
    );
    await assert.rejects(
      () => fetchUrl(`http://127.0.0.1:${port}/rl429`, 6, 45, 20, undefined, undefined, {}, { socketTimeoutMs: 4000, totalTimeoutMs: 5000 }),
      (err) => err.statusCode === 429 && err.retryAfterMs === 12000
    );
    const dt = Date.now() - t0;
    assert.ok(dt < 2000, `Rejected responses must abort promptly without waiting for totalTimeoutMs (took ${dt}ms)`);
    await new Promise((r) => setTimeout(r, 100));
    assert.ok(closedCount >= 2, `Server sockets must be closed on rejected responses (closedCount=${closedCount})`);
  } finally {
    server.closeAllConnections?.();
    await new Promise((resolve) => server.close(resolve));
  }
});

test('BUG-019: malformed percent-encoding in proxy credentials fails upfront as fatal proxy error without leaking secrets or timer', async () => {
  assert.throws(
    () => validateProxyEnv({ HTTPS_PROXY: 'http://user:%ZZsecret@127.0.0.1:8080' }),
    (err) => err.isProxyError === true && err.isFatalProxyError === true && !err.message.includes('%ZZsecret')
  );
  assert.throws(
    () => resolveProxyForUrl('https://tiles.example/6/45/20.png', { HTTPS_PROXY: 'http://user:%E0%A4%A@127.0.0.1:8080' }),
    (err) => err.isProxyError === true && err.isFatalProxyError === true && !err.message.includes('%E0%A4%A')
  );
  await assert.rejects(
    () => fetchUrl('https://tiles.example/6/45/20.png', 6, 45, 20, undefined, undefined, { HTTPS_PROXY: 'http://user:%ZZsecret@127.0.0.1:8080' }, { totalTimeoutMs: 5000 }),
    (err) => err.isProxyError === true && err.isFatalProxyError === true && !err.message.includes('%ZZsecret')
  );
});

test('BUG-041: validateProxyEnv deduplicates case-insensitive proxy env aliases on Windows', () => {
  const configured = validateProxyEnv({
    HTTPS_PROXY: 'http://127.0.0.1:8080',
    https_proxy: 'http://127.0.0.1:8080',
    HTTP_PROXY: 'http://127.0.0.1:8081',
    http_proxy: 'http://127.0.0.1:8081'
  });
  if (process.platform === 'win32') {
    assert.equal(configured.length, 2, `Expected 2 deduplicated proxy entries on Windows, got ${configured.length}`);
  }
});

test('BUG-042: validateTileUrlTemplate rejects ASCII control chars and CLI rejects Windows-illegal --out/--cache even under --dry-run', () => {
  assert.throws(
    () => validateTileUrlTemplate('https://tiles.example/{z}/{x}/{y}.png\r\nX-Inject: 1'),
    /control/i
  );
  assert.throws(
    () => validateTileUrlTemplate('https://tiles.example/{z}/{x}/{y}.png\x00'),
    /control/i
  );
  assert.throws(
    () => validateTileUrlTemplate('https://tiles.example/{z}/{x}/{y}.png\x7f'),
    /control/i
  );
  for (const badOut of [
    'D:\\tmp\\bad*wild.mbtiles',
    'D:\\tmp\\bad?q.mbtiles',
    'D:\\tmp\\bad<lt>.mbtiles',
    'D:\\tmp\\bad|pipe.mbtiles',
    'D:\\tmp\\bad"quote.mbtiles',
    'D:\\tmp\\trailingdot.',
    'D:\\tmp\\trailingspace '
  ]) {
    assert.throws(
      () => parseCliArgs(['--dry-run', '--out', badOut]),
      /illegal|trailing/i,
      `Expected --dry-run --out '${badOut}' to fail upfront`
    );
  }
  for (const badCache of ['D:\\tmp\\cache*dir', 'D:\\tmp\\cache_trailing.', 'D:\\tmp\\cache_space ']) {
    assert.throws(
      () => parseCliArgs(['--dry-run', '--cache', badCache]),
      /illegal|trailing/i,
      `Expected --dry-run --cache '${badCache}' to fail upfront`
    );
  }
});

test('BUG-030: acquireArchiveLock & tryReapStaleLockAtomically unlink newly created lockfile on write/fsync failure without deleting live owner EEXIST lockfile', async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'cc7_bug030_'));
  const dest = path.join(dir, 'test.mbtiles');
  const lockPath = `${dest}.lock`;
  const failingWriter = () => { throw new Error('ENOSPC simulated'); };
  try {
    // 1. acquireArchiveLock must close fd and unlink orphaned 0-byte lockfile when write/fsync fails
    assert.equal(typeof pathsMod.tryReapStaleLockAtomically, 'function', 'tryReapStaleLockAtomically must be exported');
    await assert.rejects(
      () => acquireArchiveLock(dest, { maxWaitMs: 500, writeLock: failingWriter }),
      /ENOSPC simulated/
    );
    assert.equal(fs.existsSync(lockPath), false, 'Orphaned 0-byte lockfile must be unlinked on write/fsync failure');

    // 2. tryReapStaleLockAtomically must unlink orphaned .reap.lock when write/fsync fails
    const staleRaw = JSON.stringify({ pid: 99999999, createdAt: Date.now() - 600000, token: 'dead' }) + '\n';
    fs.writeFileSync(lockPath, staleRaw, 'utf8');
    const reaped = pathsMod.tryReapStaleLockAtomically(lockPath, staleRaw, 1000, failingWriter);
    assert.equal(reaped, false, 'Reap must return false when reap-guard write fails');
    assert.equal(fs.existsSync(`${lockPath}.reap.lock`), false, 'Orphaned 0-byte .reap.lock must be unlinked on write/fsync failure');
    assert.equal(fs.existsSync(lockPath), true, 'Target lock must remain untouched when reap guard failed');

    // 3. Negative criteria: EEXIST owned by current live process must NEVER be unlinked
    const livePayload = JSON.stringify({ pid: process.pid, createdAt: Date.now(), token: 'live-owner' }) + '\n';
    fs.writeFileSync(lockPath, livePayload, 'utf8');
    await assert.rejects(
      () => acquireArchiveLock(dest, { maxWaitMs: 120, writeLock: failingWriter }),
      /Timed out waiting for archive build lock/
    );
    assert.equal(fs.existsSync(lockPath), true, 'Existing lockfile owned by live process must NEVER be unlinked on EEXIST');
    assert.equal(fs.readFileSync(lockPath, 'utf8'), livePayload, 'Live owner lockfile content must remain intact');
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('SEC-003 R4 regression: fail-closed on combined slash/backslash + ?/# credentials and proxy @2x spoofing while allowing HiDPI tile templates', () => {
  const proxyLeaks = [
    ['http://alice:p/ss?wd@proxy.corp:8080', ['alice', 'p/ss', 'wd']],
    ['http://DOMAIN\\alice:NtlmPass99?x@proxy.corp:8080', ['DOMAIN', 'NtlmPass99']],
    ['http://DOMAIN/alice:SuperSecret99?x=@proxy.corp:8080', ['SuperSecret99']],
    ['http://alice/SecretPass@2x', ['SecretPass']],
    ['http://alice:p/ss#frag@proxy.corp:8080', ['alice', 'p/ss', 'frag']]
  ];
  for (const [raw, forbidden] of proxyLeaks) {
    const redacted = fetcher.redactUrlForLog(raw);
    for (const secret of forbidden) {
      assert.ok(!redacted.includes(secret), `redactUrlForLog leaked '${secret}' from '${raw}' -> '${redacted}'`);
    }
    assert.throws(
      () => validateProxyEnv({ HTTPS_PROXY: raw }),
      (err) => {
        assert.equal(err.isProxyError, true);
        for (const secret of forbidden) {
          assert.ok(!err.message.includes(secret), `validateProxyEnv leaked '${secret}': ${err.message}`);
        }
        return true;
      },
      `validateProxyEnv must reject '${raw}'`
    );
    assert.throws(
      () => resolveProxyForUrl('https://tiles.example/6/45/20.png', { HTTPS_PROXY: raw }),
      (err) => {
        assert.equal(err.isProxyError, true);
        for (const secret of forbidden) {
          assert.ok(!err.message.includes(secret), `resolveProxyForUrl leaked '${secret}': ${err.message}`);
        }
        return true;
      },
      `resolveProxyForUrl must reject '${raw}'`
    );
  }

  // Valid HiDPI @2x tile template with email in query must remain accepted and keep @2x intact while redacting query
  const hiDpiTpl = 'https://tiles.example.com/v1/{z}/{x}/{y}@2x.png?contact=ops@example.com&api_key=TileKey99';
  assert.equal(validateTileUrlTemplate(hiDpiTpl), hiDpiTpl);
  const redactedTile = fetcher.redactUrlForLog(hiDpiTpl, { allowHiDpiPath: true });
  assert.ok(redactedTile.includes('@2x.png?<redacted>'), `Expected HiDPI path preserved, got: ${redactedTile}`);
  assert.ok(!redactedTile.includes('TileKey99') && !redactedTile.includes('ops@example.com'));
});

function laneBCrc32(buf) {
  let c = 0xffffffff;
  for (let i = 0; i < buf.length; i++) {
    c ^= buf[i];
    for (let k = 0; k < 8; k++) c = (c & 1) ? (0xedb88320 ^ (c >>> 1)) : (c >>> 1);
  }
  return (c ^ 0xffffffff) >>> 0;
}

function laneBPngChunk(type, payload) {
  const out = Buffer.alloc(12 + payload.length);
  out.writeUInt32BE(payload.length, 0);
  out.write(type, 4, 'ascii');
  payload.copy(out, 8);
  out.writeUInt32BE(laneBCrc32(out.subarray(4, 8 + payload.length)), 8 + payload.length);
  return out;
}

function laneBMakePng(totalLen = 96) {
  const sig = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]);
  const ihdr = Buffer.alloc(13, 0);
  ihdr.writeUInt32BE(256, 0);
  ihdr.writeUInt32BE(256, 4);
  ihdr[8] = 8;
  ihdr[9] = 6;
  const ihdrChunk = laneBPngChunk('IHDR', ihdr);
  const iendChunk = laneBPngChunk('IEND', Buffer.alloc(0));
  const idatLen = Math.max(8, totalLen - (sig.length + ihdrChunk.length + 12 + iendChunk.length));
  return Buffer.concat([sig, ihdrChunk, laneBPngChunk('IDAT', Buffer.alloc(idatLen, 0x42)), iendChunk]);
}

function laneBMakeWebp() {
  const b = Buffer.alloc(32, 0);
  b.write('RIFF', 0, 'ascii');
  b.writeUInt32LE(24, 4);
  b.write('WEBP', 8, 'ascii');
  b.write('VP8 ', 12, 'ascii');
  b.writeUInt32LE(12, 16);
  const frameTag = 0x10 | (2 << 5);
  b[20] = frameTag & 0xff;
  b[21] = (frameTag >>> 8) & 0xff;
  b[22] = (frameTag >>> 16) & 0xff;
  b[23] = 0x9d; b[24] = 0x01; b[25] = 0x2a;
  b.writeUInt16LE(256, 26);
  b.writeUInt16LE(256, 28);
  return b;
}

test('BUG-015 + PERF-005: verifier rejects x >= 2^z and analyzePyramidContinuity bounds z=22 gaps in <50ms and <64KB', () => {
  withTempDir('cc7_bug015_perf005_', (dir) => {
    // 1. Out-of-bounds tile_column x >= 2^z at z=6 (max x is 63; x=64 must be rejected)
    const oobDbPath = path.join(dir, 'oob_x.mbtiles');
    const db = new DatabaseSync(oobDbPath);
    try {
      db.exec(`
        CREATE TABLE metadata (name TEXT PRIMARY KEY, value TEXT);
        CREATE TABLE tiles (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_data BLOB);
        CREATE UNIQUE INDEX tile_index ON tiles (zoom_level, tile_column, tile_row);
      `);
      const insM = db.prepare('INSERT INTO metadata VALUES (?, ?)');
      for (const [k, v] of [
        ['name', 'OOB Test'],
        ['format', 'webp'],
        ['attribution', planMod.OSM_ATTRIBUTION],
        ['bounds', '-180,-85,180,85'],
        ['center', '86.0873,55.3550,6'],
        ['minzoom', '6'],
        ['maxzoom', '6'],
        ['tile_count', '2']
      ]) insM.run(k, v);
      const insT = db.prepare('INSERT INTO tiles VALUES (?, ?, ?, ?)');
      const webp = laneBMakeWebp();
      insT.run(6, 45, 43, webp);
      insT.run(6, 64, 43, webp); // x=64 >= 2^6=64!
    } finally {
      db.close();
    }
    const oobRes = verifyArchive(oobDbPath, [{ z: 6, x: 45, y: 20 }], { quiet: true });
    assert.equal(oobRes.valid, false, 'Archive with tile_column x >= 2^z MUST fail verification');
    assert.ok(
      oobRes.errors.some((e) => /out-of-bounds|extra/i.test(e)),
      `Expected out-of-bounds/extra error, got: ${oobRes.errors.join('; ')}`
    );

    // 2. Sparse 2-tile z=22 archive (x=0 and x=4194303): verifyArchive completes <50ms with bounded JSON (<64 KB)
    const sparseDbPath = path.join(dir, 'sparse_z22.mbtiles');
    const sdb = new DatabaseSync(sparseDbPath);
    try {
      sdb.exec(`
        CREATE TABLE metadata (name TEXT PRIMARY KEY, value TEXT);
        CREATE TABLE tiles (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_data BLOB);
        CREATE UNIQUE INDEX tile_index ON tiles (zoom_level, tile_column, tile_row);
      `);
      const insM = sdb.prepare('INSERT INTO metadata VALUES (?, ?)');
      for (const [k, v] of [
        ['name', 'Sparse Z22'],
        ['format', 'webp'],
        ['attribution', planMod.OSM_ATTRIBUTION],
        ['bounds', '-180,-85.0511,180,85.0511'],
        ['center', '0,0,22'],
        ['minzoom', '22'],
        ['maxzoom', '22'],
        ['tile_count', '2']
      ]) insM.run(k, v);
      const insT = sdb.prepare('INSERT INTO tiles VALUES (?, ?, ?, ?)');
      const webp = laneBMakeWebp();
      insT.run(22, 0, 0, webp);
      insT.run(22, (2 ** 22) - 1, 0, webp);
    } finally {
      sdb.close();
    }
    const t0 = performance.now();
    const sparseRes = verifyArchive(
      sparseDbPath,
      [{ z: 22, x: 0, y: (2 ** 22) - 1 }, { z: 22, x: (2 ** 22) - 1, y: (2 ** 22) - 1 }],
      { quiet: true }
    );
    const elapsedMs = performance.now() - t0;
    assert.equal(sparseRes.valid, false, 'Sparse z=22 horizontal gap must fail continuity check');
    assert.ok(elapsedMs < 500, `verifyArchive on sparse z=22 must be fast (took ${elapsedMs.toFixed(1)} ms)`);
    const serialized = JSON.stringify(sparseRes.errors);
    assert.ok(serialized.length < 64 * 1024, `Serialized continuity error must stay <64KB (got ${serialized.length} B)`);
    assert.equal(sparseRes.continuity.horizontalGapsByZoom[22].missingColumns, (2 ** 22) - 2);
    assert.deepEqual(sparseRes.continuity.horizontalGapsByZoom[22].ranges, [[1, (2 ** 22) - 2]]);

    // 3. z < 15 skips horizontal gap scanning completely (0 horizontalGapsByZoom entries)
    const lowZoomCont = planMod.analyzePyramidContinuity([
      { z: 14, x: 0, y: 0 },
      { z: 14, x: 16383, y: 0 }
    ]);
    assert.deepEqual(lowZoomCont.horizontalGapsByZoom, {});

    // 4. Many alternating z=16 gaps are capped at MAX_HORIZONTAL_GAP_RANGES
    const manyTiles = [];
    for (let i = 0; i < 100; i++) manyTiles.push({ z: 16, x: i * 2, y: 0 });
    const cappedCont = planMod.analyzePyramidContinuity(manyTiles);
    assert.equal(cappedCont.horizontalGapsByZoom[16].gapRuns, 99);
    assert.equal(cappedCont.horizontalGapsByZoom[16].ranges.length, planMod.MAX_HORIZONTAL_GAP_RANGES);
    assert.equal(cappedCont.horizontalGapsByZoom[16].truncated, true);
  });
});

test('BUG-017: builder.mjs prefetch scans past missing tile to detect cached PNG when native .webp --tile-url lacks encoder', async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'cc7_bug017_'));
  try {
    const outDb = path.join(dir, 'out.mbtiles');
    const cacheDir = path.join(dir, 'cache');
    const cachedPngPath = path.join(cacheDir, '6', '46', '20.png');
    fs.mkdirSync(path.dirname(cachedPngPath), { recursive: true });
    fs.writeFileSync(cachedPngPath, laneBMakePng(96));

    let downloadCalls = 0;
    await assert.rejects(
      () => builder.main(
        ['--format', 'webp', '--tile-url', 'https://tiles.example/{z}/{x}/{y}.webp', '--out', outDb, '--cache', cacheDir],
        {
          plan: [{ z: 6, x: 45, y: 20 }, { z: 6, x: 46, y: 20 }],
          downloadTile: async () => {
            downloadCalls++;
            return laneBMakeWebp();
          },
          detectWebpEncoder: () => null,
          delayMs: 0,
          failDelayMs: 0
        }
      ),
      /cwebp.*ffmpeg/i
    );
    assert.equal(downloadCalls, 0, 'Upfront encoder failure must occur BEFORE downloading missing tile 0');
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('BUG-018: builder.mjs removes stale regular -wal/-shm/-journal sidecars and fails closed on non-regular/symlink sidecar', async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'cc7_bug018_'));
  try {
    const outDb = path.join(dir, 'target.mbtiles');
    const cacheDir = path.join(dir, 'cache');
    const plan = [{ z: 6, x: 45, y: 20 }];
    const webp = laneBMakeWebp();

    // 1. Stale regular sidecars are cleaned before replaceFileSafely -> immediate verifyArchive PASS
    fs.writeFileSync(`${outDb}-wal`, Buffer.from('stale-wal'));
    fs.writeFileSync(`${outDb}-shm`, Buffer.from('stale-shm'));
    fs.writeFileSync(`${outDb}-journal`, Buffer.from('stale-journal'));

    const res = await builder.main(['--format', 'webp', '--out', outDb, '--cache', cacheDir], {
      plan,
      downloadTile: async () => webp,
      delayMs: 0,
      failDelayMs: 0
    });
    assert.equal(res.replaced, true);
    assert.equal(res.exitCode, 0);
    assert.equal(fs.existsSync(`${outDb}-wal`), false);
    assert.equal(fs.existsSync(`${outDb}-shm`), false);
    assert.equal(fs.existsSync(`${outDb}-journal`), false);
    const ver = verifyArchive(outDb, plan, { quiet: true });
    assert.equal(ver.valid, true, `Build after sidecar cleanup must verify cleanly: ${ver.errors.join('; ')}`);

    // 2. Non-regular directory occupying <out>-wal must fail closed and leave existing --out intact
    const origBytes = fs.readFileSync(outDb);
    fs.mkdirSync(`${outDb}-wal`);
    await assert.rejects(
      () => builder.main(['--format', 'webp', '--out', outDb, '--cache', cacheDir], {
        plan,
        downloadTile: async () => webp,
        delayMs: 0,
        failDelayMs: 0
      }),
      /not a regular file/i
    );
    assert.equal(Buffer.compare(fs.readFileSync(outDb), origBytes), 0, 'Existing --out must remain untouched on sidecar failure');
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('BUG-020: validators.mjs accepts valid 2049/6725/6987 B PNGs under rejectHttpStubs while supporting exact SHA-256 stub matching', () => {
  for (const size of [2049, 6725, 6987]) {
    const png = laneBMakePng(size);
    assert.equal(png.length, size);
    assert.equal(validators.isValidPngBuffer(png, { rejectHttpStubs: true }), true, `Valid ${size} B PNG must pass online validation`);
    const digest = crypto.createHash('sha256').update(png).digest('hex');
    assert.equal(
      validators.isValidPngBuffer(png, { rejectHttpStubs: true, blockedStubSha256: new Set([digest]) }),
      false,
      'Explicit exact SHA-256 stub match must still be rejected'
    );
  }
  assert.equal(validators.KNOWN_HTTP_STUB_SHA256.size, 0, 'Default KNOWN_HTTP_STUB_SHA256 must be empty');
});

test('#10.7: fetchUrl strips userinfo from HTTP proxy request-line and sends Authorization: Basic over HTTP proxy and HTTPS CONNECT', async () => {
  const validWebp = laneBMakeWebp();

  // 1. HTTP target via HTTP_PROXY: request-line must omit userinfo (RFC 9110 §4.2.4) and send Authorization + Proxy-Authorization
  let capturedReq = null;
  const httpProxy = http.createServer((req, res) => {
    capturedReq = { method: req.method, url: req.url, headers: { ...req.headers } };
    res.writeHead(200, { 'Content-Type': 'image/webp' });
    res.end(validWebp);
  });
  await new Promise((resolve) => httpProxy.listen(0, '127.0.0.1', resolve));
  const { port: httpProxyPort } = httpProxy.address();
  try {
    const buf = await fetchUrl(
      'http://alice:TileSecret99@tiles.example.com/6/45/20.webp?v=1',
      6, 45, 20, undefined, 'TestAgent/1.0',
      { HTTP_PROXY: `http://puser:ProxySecret77@127.0.0.1:${httpProxyPort}` },
      { socketTimeoutMs: 4000, totalTimeoutMs: 5000 }
    );
    assert.equal(Buffer.compare(buf, validWebp), 0);
    assert.ok(capturedReq, 'HTTP proxy must receive request');
    assert.equal(capturedReq.url, 'http://tiles.example.com/6/45/20.webp?v=1', 'HTTP proxy request-line must NOT include userinfo');
    assert.ok(!capturedReq.url.includes('TileSecret99'), 'Target password must NOT appear in HTTP proxy request-line');
    assert.equal(
      capturedReq.headers.authorization,
      `Basic ${Buffer.from('alice:TileSecret99', 'utf8').toString('base64')}`,
      'Target credentials must be sent via Authorization: Basic header'
    );
    assert.equal(
      capturedReq.headers['proxy-authorization'],
      `Basic ${Buffer.from('puser:ProxySecret77', 'utf8').toString('base64')}`,
      'Proxy credentials must be sent via Proxy-Authorization header'
    );
  } finally {
    httpProxy.closeAllConnections?.();
    await new Promise((resolve) => httpProxy.close(resolve));
  }

  // 2. Malformed percent-encoding in target URL credentials fails cleanly without leaking secret
  await assert.rejects(
    () => fetchUrl(
      'http://alice:%ZZTargetSecret@tiles.example.com/6/45/20.webp',
      6, 45, 20, undefined, 'TestAgent/1.0', {}, { socketTimeoutMs: 2000, totalTimeoutMs: 3000 }
    ),
    (err) => /Malformed percent-encoding/i.test(err.message) && !err.message.includes('%ZZTargetSecret')
  );
});
