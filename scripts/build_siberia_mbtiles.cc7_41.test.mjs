import assert from 'node:assert/strict';
import fs from 'node:fs';
import http from 'node:http';
import os from 'node:os';
import path from 'node:path';
import { DatabaseSync } from 'node:sqlite';
import test from 'node:test';

import { parseCliArgs } from './mbtiles/cli.mjs';
import * as fetcher from './mbtiles/fetcher.mjs';
import * as pathsMod from './mbtiles/paths.mjs';
import { validateSqliteMasterAndSchema } from './mbtiles/sqlite_schema.mjs';
import { runDoctor } from './mbtiles/verifier.mjs';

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
