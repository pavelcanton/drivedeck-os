/**
 * build_siberia_mbtiles.mjs
 * Reproducible Western Siberia offline map builder & verifier for DriveDeck OS 3.0.4.
 *
 * Thin CLI entrypoint & narrow public facade over cohesive internal modules under scripts/mbtiles/:
 *   - paths.mjs      (Windows reserved/ADS/long-path guards, symlink checks, lockfile & fsync swap)
 *   - validators.mjs (ISO/IEC 15948 PNG, RFC 9649 WebP, WebP encoder probe/invoke)
 *   - plan.mjs       (Web Mercator math, contiguous parent-closed tile plan, continuity analysis)
 *   - fetcher.mjs       (IPv6-safe proxy/NO_PROXY, HTTP/CONNECT fetcher, native PNG/WebP cache)
 *   - sqlite_schema.mjs (Pre-open SQLite header/WAL guard, zero-expression DDL & sqlite_master allowlist)
 *   - verifier.mjs      (Single-scan archive verification, continuity checks, --doctor)
 *   - cli.mjs        (CLI argument & env parsing, usage formatting)
 *   - builder.mjs    (Transactional SQLite staging, circuit breaker, atomic commit)
 */
import path from 'node:path';
import { fileURLToPath } from 'node:url';

import { main } from './mbtiles/builder.mjs';
import { formatCliUsage, parseCliArgs } from './mbtiles/cli.mjs';
import { parseRetryAfterMs, readExistingTile, resolveProxyForUrl } from './mbtiles/fetcher.mjs';
import { analyzePyramidContinuity, buildTilePlan, latLonToTile, osmYToTmsY } from './mbtiles/plan.mjs';
import {
  WEBP_QUALITY as MODULE_WEBP_QUALITY,
  detectTileFormat,
  isValidPngBuffer,
  isValidTileBuffer,
  isValidWebpBuffer
} from './mbtiles/validators.mjs';
import { verifyArchive } from './mbtiles/verifier.mjs';

const __filename = fileURLToPath(import.meta.url);
// Retain explicit WEBP_QUALITY = 88 constant for build contract checks
const WEBP_QUALITY = 88;
if (WEBP_QUALITY !== MODULE_WEBP_QUALITY) {
  throw new Error(`WEBP_QUALITY drift: facade=${WEBP_QUALITY}, validators=${MODULE_WEBP_QUALITY}`);
}

export {
  analyzePyramidContinuity,
  buildTilePlan,
  detectTileFormat,
  formatCliUsage,
  isValidPngBuffer,
  isValidTileBuffer,
  isValidWebpBuffer,
  latLonToTile,
  main,
  osmYToTmsY,
  parseCliArgs,
  parseRetryAfterMs,
  readExistingTile,
  resolveProxyForUrl,
  verifyArchive
};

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
  main()
    .then((res) => {
      if (res && typeof res.exitCode === 'number' && res.exitCode !== 0) {
        process.exitCode = res.exitCode;
      }
    })
    .catch((err) => {
      const msg = err && err.message ? err.message : String(err);
      console.error(`Error: ${msg}`);
      process.exit(1);
    });
}
