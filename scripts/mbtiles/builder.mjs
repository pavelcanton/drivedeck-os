import crypto from 'node:crypto';
import fs from 'node:fs';
import https from 'node:https';
import path from 'node:path';
import { DatabaseSync } from 'node:sqlite';

import { formatCliUsage, parseCliArgs } from './cli.mjs';
import {
  downloadTile,
  isConnectFailureError,
  readExistingTile,
  validateProxyEnv
} from './fetcher.mjs';
import {
  acquireArchiveLock,
  assertNoSymlinkAncestors,
  assertNotSymlink,
  fsyncFile,
  replaceFileSafely,
  toLongSafeFsPath
} from './paths.mjs';
import {
  OSM_ATTRIBUTION,
  buildTilePlan,
  computeTilePlanBounds,
  deduplicatePlan,
  osmYToTmsY
} from './plan.mjs';
import { openSafeExistingMbtiles } from './sqlite_schema.mjs';
import {
  detectTileFormat,
  detectWebpEncoder,
  encodePngToWebp,
  isValidTileBuffer
} from './validators.mjs';
import {
  runDoctor,
  verifyArchive
} from './verifier.mjs';

const CIRCUIT_BREAKER_THRESHOLD = 3;
const SQLITE_SIDECAR_SUFFIXES = ['-wal', '-shm', '-journal'];
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

/**
 * BUG-018: Inspects and removes stale regular SQLite sidecars under the archive lock before
 * atomically replacing --out, failing closed on symlink/non-regular/unremovable sidecars.
 */
function cleanLingeringSidecarsSafely(destPath) {
  const destDir = path.dirname(destPath);
  assertNoSymlinkAncestors(destDir);
  for (const suffix of SQLITE_SIDECAR_SUFFIXES) {
    const sidecarPath = `${destPath}${suffix}`;
    const st = assertNotSymlink(sidecarPath);
    if (!st) continue;
    if (!st.isFile()) {
      throw new Error(
        `Refusing to replace archive: lingering SQLite sidecar '${path.basename(sidecarPath)}' is not a regular file`
      );
    }
    try {
      fs.unlinkSync(toLongSafeFsPath(sidecarPath));
    } catch (err) {
      if (err && err.code === 'ENOENT') continue;
      throw new Error(
        `Refusing to replace archive: failed to remove lingering SQLite sidecar '${path.basename(sidecarPath)}': ${err.message}`
      );
    }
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

export async function main(argv = process.argv.slice(2), options = {}) {
  const env = options.env || process.env;
  const cli = parseCliArgs(argv, env);
  if (cli.help) {
    process.stdout.write(formatCliUsage());
    return { help: true, exitCode: 0 };
  }
  const plan = deduplicatePlan(Array.isArray(options.plan) ? options.plan : buildTilePlan());
  const hasExplicitEncoderProbe = typeof options.detectWebpEncoder === 'function';
  const probeEncoder = hasExplicitEncoderProbe ? options.detectWebpEncoder : detectWebpEncoder;
  if (cli.doctor) {
    return runDoctor(cli, plan, probeEncoder, env);
  }
  const hasCustomDownloader = typeof options.downloadTile === 'function';
  const downloader = hasCustomDownloader
    ? options.downloadTile
    : (z, x, y, cache, agent) => downloadTile(z, x, y, cache, agent, { tileUrl: cli.tileUrl, userAgent: cli.userAgent, env });
  const webpEncoderFn = typeof options.encodePngToWebp === 'function' ? options.encodePngToWebp : encodePngToWebp;
  const delayMs = Number.isFinite(options.delayMs) ? options.delayMs : 160;
  const failDelayMs = Number.isFinite(options.failDelayMs) ? options.failDelayMs : 300;

  const byZoom = {};
  for (const t of plan) byZoom[t.z] = (byZoom[t.z] || 0) + 1;
  console.log(`Siberia MBTiles plan: ${plan.length} tiles across z6..z16`);
  console.log('Breakdown by zoom:', byZoom);
  if (cli.dryRun) return { dryRun: true, planned: plan.length, exitCode: 0 };
  if (cli.verifyOnly) {
    return verifyArchive(cli.outputMbtiles, plan, {
      format: cli.format,
      allowMixed: cli.allowMixed,
      allowLegacyShipped: cli.allowLegacyShipped
    });
  }

  // BUG-060: validate proxy URLs upfront before opening SQLite or iterating tiles
  if (!hasCustomDownloader) {
    validateProxyEnv(env);
  }

  const outDir = path.dirname(cli.outputMbtiles);
  assertNoSymlinkAncestors(outDir);
  fs.mkdirSync(toLongSafeFsPath(outDir), { recursive: true });
  assertNoSymlinkAncestors(outDir);
  assertNotSymlink(cli.outputMbtiles);

  const lock = await acquireArchiveLock(cli.outputMbtiles);
  // Reap any orphaned staging *.tmp regular non-symlink files left behind by prior hard-killed runs
  try {
    const outBase = path.basename(cli.outputMbtiles);
    const outDirFs = toLongSafeFsPath(outDir);
    for (const entry of fs.readdirSync(outDirFs)) {
      if (entry.startsWith(`${outBase}.`) && entry.endsWith('.tmp')) {
        const orphanFs = toLongSafeFsPath(path.join(outDir, entry));
        try {
          const st = fs.lstatSync(orphanFs);
          if (!st.isSymbolicLink() && st.isFile()) fs.unlinkSync(orphanFs);
        } catch {
          // ignore concurrent removal or active lock
        }
      }
    }
  } catch {
    // Non-fatal orphan staging cleanup
  }
  const tmpDbPath = `${cli.outputMbtiles}.${crypto.randomBytes(8).toString('hex')}.tmp`;
  const tmpFsPath = toLongSafeFsPath(tmpDbPath);
  const httpsAgent = new https.Agent({ keepAlive: true, family: 4 });
  let db = null;
  let existingDb = null;
  let existingDbStmt = null;
  let txOpen = false;

  const cleanupResources = () => {
    if (db) {
      if (txOpen) {
        try { db.exec('ROLLBACK'); } catch { /* ignore */ }
        txOpen = false;
      }
      try { db.close(); } catch { /* ignore */ }
      db = null;
    }
    if (existingDb) {
      try { existingDb.close(); } catch { /* ignore */ }
      existingDb = null;
      existingDbStmt = null;
    }
    httpsAgent.destroy();
    try {
      const tmpSt = fs.lstatSync(tmpFsPath);
      if (!tmpSt.isSymbolicLink() && tmpSt.isFile()) fs.unlinkSync(tmpFsPath);
    } catch { /* ignore */ }
    lock.release();
  };

  const onSignal = (sig) => {
    cleanupResources();
    process.exit(sig === 'SIGINT' ? 130 : 143);
  };
  process.on('SIGINT', onSignal);
  process.on('SIGTERM', onSignal);

  try {
    fs.writeFileSync(tmpFsPath, Buffer.alloc(0), { flag: 'wx' });
    db = new DatabaseSync(tmpFsPath);
    db.exec(`
      PRAGMA synchronous = NORMAL;
      PRAGMA journal_mode = MEMORY;
      CREATE TABLE metadata (name TEXT PRIMARY KEY, value TEXT);
      CREATE TABLE tiles (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_data BLOB);
      CREATE UNIQUE INDEX tile_index ON tiles (zoom_level, tile_column, tile_row);
    `);

    const insertMeta = db.prepare('INSERT OR REPLACE INTO metadata (name, value) VALUES (?, ?)');
    for (const [k, v] of [
      ['name', 'DriveDeck OS Siberia Base'],
      ['type', 'baselayer'],
      ['version', '3.0.4'],
      ['description', 'Kemerovo, Tomsk, Novosibirsk & R-255 corridor z6-z16'],
      ['attribution', OSM_ATTRIBUTION]
    ]) {
      insertMeta.run(k, v);
    }
    const insertTile = db.prepare(
      'INSERT OR REPLACE INTO tiles (zoom_level, tile_column, tile_row, tile_data) VALUES (?, ?, ?, ?)'
    );

    // SEC-014: validate existingDb header/WAL/sqlite_master schema BEFORE reusing any tile
    const safeExisting = openSafeExistingMbtiles(cli.outputMbtiles);
    if (safeExisting) {
      existingDb = safeExisting.db;
      existingDbStmt = safeExisting.stmt;
    }

    const existingFormat = detectExistingDbFormat(existingDb);
    const targetFormat = cli.format ?? existingFormat ?? 'png';
    const tileUrlIsNativeWebp = Boolean(cli.tileUrl && /\.webp(?:$|\?)/i.test(cli.tileUrl));
    const downloadsRequireWebpEncode = targetFormat === 'webp' && !tileUrlIsNativeWebp &&
      (!hasCustomDownloader || hasExplicitEncoderProbe);
    let encoderResolved = false;
    let activeWebpEncoder = null;
    const ensureWebpEncoder = () => {
      if (!encoderResolved) {
        encoderResolved = true;
        activeWebpEncoder = probeEncoder();
      }
      return activeWebpEncoder;
    };

    // ARCH-015: single readExistingTile lookup per tile via prefetched cache map
    const prefetched = new Map();
    const fetchExistingOnce = (idx, z, x, y) => {
      if (prefetched.has(idx)) {
        const cached = prefetched.get(idx);
        prefetched.delete(idx);
        return cached;
      }
      return readExistingTile(z, x, y, existingDbStmt, cli.localCache, targetFormat, cli.allowMixed);
    };

    let planNeedsDownload = false;
    let planNeedsWebpEncode = false;
    for (let i = 0; i < plan.length; i++) {
      const { z, x, y } = plan[i];
      const preBuf = fetchExistingOnce(i, z, x, y);
      prefetched.set(i, preBuf);
      if (!preBuf) {
        planNeedsDownload = true;
        if (downloadsRequireWebpEncode) planNeedsWebpEncode = true;
      } else if (targetFormat === 'webp' && detectTileFormat(preBuf) === 'png') {
        planNeedsWebpEncode = true;
      }
      if (planNeedsDownload && (targetFormat !== 'webp' || cli.allowMixed || planNeedsWebpEncode)) break;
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
    let consecutiveConnectFailures = 0;
    let aborted = false;
    const writtenTiles = [];

    db.exec('BEGIN TRANSACTION');
    txOpen = true;
    for (let i = 0; i < plan.length; i++) {
      const { z, x, y } = plan[i];
      let buf = fetchExistingOnce(i, z, x, y);
      const isReused = buf !== null;
      if (!buf) {
        try {
          buf = await downloader(z, x, y, cli.localCache, httpsAgent);
          if (!isValidTileBuffer(buf)) {
            throw new Error(`Downloaded tile failed validation for ${z}/${x}/${y}`);
          }
          downloaded++;
          consecutiveConnectFailures = 0;
          if (downloaded <= 5 || downloaded % 20 === 0) {
            console.log(`[DL ${downloaded}] ${z}/${x}/${y} (${buf.length} B)`);
          }
          if (delayMs > 0) await sleep(delayMs);
        } catch (e) {
          buf = null;
          failed++;
          const msg = e && e.message ? e.message : String(e);
          console.error(`[FAIL] ${z}/${x}/${y}: ${msg}`);
          if (e && e.isLocalCacheError) {
            console.error(`[ABORT] Fatal local cache error (${msg}); stopping tile loop.`);
            aborted = true;
            break;
          }
          if (e && e.isFatalProxyError) {
            console.error(`[ABORT] Fatal proxy configuration/auth error (${msg}); stopping tile loop.`);
            aborted = true;
            break;
          }
          if (isConnectFailureError(e)) {
            consecutiveConnectFailures++;
            if (!cli.allowPartial && consecutiveConnectFailures >= CIRCUIT_BREAKER_THRESHOLD) {
              console.error(
                `[ABORT] Circuit breaker tripped after ${consecutiveConnectFailures} consecutive proxy/connect failures (${msg}).`
              );
              aborted = true;
              break;
            }
          } else {
            consecutiveConnectFailures = 0;
          }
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
      existingDbStmt = null;
    }

    // CONCURRENCY-028: fsync staging SQLite database before atomic replace
    fsyncFile(tmpDbPath);

    // BUG-061: refuse to overwrite existing archive with 0 tiles even under --allow-partial
    if (written === 0) {
      console.error(
        `Refusing to replace ${cli.outputMbtiles}: 0 tiles written (planned=${plan.length}, failed=${failed}); preserving prior archive.`
      );
      return {
        replaced: false, aborted, reused, downloaded, failed, written,
        planned: plan.length, format: effectiveFormat, webpCount, pngCount, exitCode: 1
      };
    }

    if ((failed > 0 || written !== plan.length || aborted) && !cli.allowPartial) {
      console.error(
        `Refusing to replace ${cli.outputMbtiles}: incomplete tile set (written=${written}/${plan.length}, failed=${failed}). Pass --allow-partial to override.`
      );
      return {
        replaced: false, aborted, reused, downloaded, failed, written,
        planned: plan.length, format: effectiveFormat, webpCount, pngCount, exitCode: 1
      };
    }

    cleanLingeringSidecarsSafely(cli.outputMbtiles);
    replaceFileSafely(tmpDbPath, cli.outputMbtiles);
    const stat = fs.statSync(toLongSafeFsPath(cli.outputMbtiles));
    console.log(
      `Built ${cli.outputMbtiles}: ${(stat.size / 1048576).toFixed(2)} MiB | format=${effectiveFormat} (webp=${webpCount}, png=${pngCount}) | reused=${reused}, downloaded=${downloaded}, failed=${failed}, total=${written}`
    );
    return {
      replaced: true, aborted, reused, downloaded, failed, written,
      planned: plan.length, format: effectiveFormat, webpCount, pngCount, exitCode: failed > 0 ? 1 : 0
    };
  } finally {
    process.removeListener('SIGINT', onSignal);
    process.removeListener('SIGTERM', onSignal);
    cleanupResources();
  }
}
