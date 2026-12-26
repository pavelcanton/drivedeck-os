import { DatabaseSync } from 'node:sqlite';

import { validateProxyEnv } from './fetcher.mjs';
import { toLongSafeFsPath } from './paths.mjs';
import {
  analyzePyramidContinuity,
  buildLegacyShippedTilePlan,
  computeTilePlanBounds,
  deduplicatePlan,
  osmYToTmsY,
  packTileKey
} from './plan.mjs';
import {
  MAX_MASTER_ROWS,
  validateSqliteFilePreOpen,
  validateSqliteMasterAndSchema
} from './sqlite_schema.mjs';
import {
  detectTileFormat,
  detectWebpEncoder
} from './validators.mjs';

const STRICT_DECIMAL_RE = /^[+-]?(?:\d+\.?\d*|\.\d+)$/;

function parseStrictDecimalList(raw, expectedCount) {
  if (typeof raw !== 'string') return null;
  const parts = raw.split(',');
  if (parts.length !== expectedCount) return null;
  const nums = [];
  for (const p of parts) {
    const tok = p.trim();
    if (!STRICT_DECIMAL_RE.test(tok)) return null;
    const val = Number(tok);
    if (!Number.isFinite(val)) return null;
    nums.push(val);
  }
  return nums;
}

function hasValidOdblAttributionUri(attr) {
  return /OpenStreetMap/i.test(attr) &&
    /https?:\/\/opendatacommons\.org\/licenses\/odbl\/1-0\/?/i.test(attr) &&
    /https?:\/\/(?:www\.)?openstreetmap\.org\/copyright/i.test(attr);
}

function hasContinuityDefect(c) {
  return c.missingZooms.length > 0 || Object.keys(c.orphansByZoom).length > 0 || Object.keys(c.horizontalGapsByZoom).length > 0;
}

function formatContinuityDetail(c, source) {
  return JSON.stringify({ source, missingZooms: c.missingZooms, orphansByZoom: c.orphansByZoom, horizontalGapsByZoom: c.horizontalGapsByZoom });
}

function loadAndValidateMetadata(db, errors) {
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
  if (metaFmt !== 'webp' && metaFmt !== 'png') {
    errors.push(`metadata 'format' must be 'webp' or 'png' for raster MBTiles (got '${metaMap.get('format') ?? ''}')`);
  }

  const metaAttr = (metaMap.get('attribution') || '').trim();
  if (!/OpenStreetMap/i.test(metaAttr)) {
    errors.push(`metadata 'attribution' missing OpenStreetMap ODbL credit: '${metaMap.get('attribution') ?? ''}'`);
  }

  const parsedBounds = metaMap.has('bounds') ? parseStrictDecimalList(metaMap.get('bounds'), 4) : null;
  if (!metaMap.has('bounds')) {
    errors.push("metadata missing required 'bounds'");
  } else if (
    !parsedBounds ||
    parsedBounds[0] < -180 || parsedBounds[2] > 180 || parsedBounds[0] > parsedBounds[2] ||
    parsedBounds[1] < -90 || parsedBounds[3] > 90 || parsedBounds[1] > parsedBounds[3]
  ) {
    errors.push(`Invalid metadata bounds: '${metaMap.get('bounds')}'`);
  }

  const parsedCenter = metaMap.has('center') ? parseStrictDecimalList(metaMap.get('center'), 3) : null;
  if (!metaMap.has('center')) {
    errors.push("metadata missing required 'center'");
  } else if (
    !parsedCenter ||
    parsedCenter[0] < -180 || parsedCenter[0] > 180 ||
    parsedCenter[1] < -90 || parsedCenter[1] > 90 ||
    parsedCenter[2] < 0 || parsedCenter[2] > 22
  ) {
    errors.push(`Invalid metadata center: '${metaMap.get('center')}'`);
  }

  return { metaMap, metaFmt, metaAttr, parsedBounds };
}

function scanArchiveTiles(scanStmt, dedupPlan, allowLegacyShipped) {
  const pendingKeys = new Set();
  for (const { z, x, y } of dedupPlan) {
    pendingKeys.add(packTileKey(z, x, osmYToTmsY(y, z)));
  }
  const legacyPlan = allowLegacyShipped ? buildLegacyShippedTilePlan() : null;
  const legacyPendingKeys = legacyPlan
    ? new Set(legacyPlan.map(({ z, x, y }) => packTileKey(z, x, osmYToTmsY(y, z))))
    : null;

  let totalRows = 0;
  let minActualZ = Infinity;
  let maxActualZ = -Infinity;
  let hasNonNumericZoom = false;
  let webpCount = 0;
  let pngCount = 0;
  let invalid = 0;
  let invalidCoordRows = 0;
  let matchedRows = 0;
  let legacyMatchedRows = 0;
  const actualTiles = [];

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
    const maxAxis = (Number.isInteger(z) && z >= 0 && z <= 22) ? (2 ** z) : 0;
    const validCoords =
      maxAxis > 0 &&
      Number.isInteger(x) && x >= 0 && x < maxAxis &&
      Number.isInteger(tmsY) && tmsY >= 0 && tmsY < maxAxis;
    if (!validCoords) {
      invalidCoordRows++;
      continue;
    }

    const key = packTileKey(z, x, tmsY);
    actualTiles.push({ z, x, y: maxAxis - 1 - tmsY });

    const matchedStrict = pendingKeys.delete(key);
    const matchedLegacy = legacyPendingKeys ? legacyPendingKeys.delete(key) : false;
    if (matchedStrict) matchedRows++;
    if (matchedLegacy) legacyMatchedRows++;

    if (matchedStrict || matchedLegacy) {
      const fmt = detectTileFormat(data, { rejectHttpStubs: false });
      if (fmt === 'webp') webpCount++;
      else if (fmt === 'png') pngCount++;
      else invalid++;
    }
  }

  const strictMissing = pendingKeys.size;
  const strictExtra = totalRows - matchedRows;
  const matchedFrozenLegacy = Boolean(
    allowLegacyShipped &&
    legacyPlan &&
    legacyPendingKeys.size === 0 &&
    legacyMatchedRows === totalRows &&
    totalRows === legacyPlan.length
  );

  return {
    totalRows, minActualZ, maxActualZ, hasNonNumericZoom, webpCount, pngCount, invalid, invalidCoordRows,
    matchedRows, actualTiles, matchedFrozenLegacy,
    effectivePlan: matchedFrozenLegacy ? legacyPlan : dedupPlan,
    missing: matchedFrozenLegacy ? 0 : strictMissing,
    extraRows: matchedFrozenLegacy ? 0 : strictExtra
  };
}

function validatePostScanMetadata(metaMap, parsedBounds, scan, errors) {
  if (parsedBounds && scan.effectivePlan.length > 0) {
    const expectedBounds = computeTilePlanBounds(scan.effectivePlan).split(',').map(Number);
    const tol = 0.001;
    if (
      parsedBounds[0] > expectedBounds[0] + tol ||
      parsedBounds[1] > expectedBounds[1] + tol ||
      parsedBounds[2] < expectedBounds[2] - tol ||
      parsedBounds[3] < expectedBounds[3] - tol
    ) {
      errors.push(`metadata bounds '${metaMap.get('bounds')}' do not cover planned tiles '${expectedBounds.join(',')}'`);
    }
  }

  const metaCountRaw = metaMap.get('tile_count');
  if (metaCountRaw == null || !/^\d+$/.test(metaCountRaw.trim()) || Number(metaCountRaw.trim()) !== scan.totalRows) {
    errors.push(`metadata tile_count mismatch (meta='${metaCountRaw ?? '<missing>'}', actual=${scan.totalRows})`);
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
    } else if (scan.totalRows > 0 && (scan.hasNonNumericZoom || scan.minActualZ !== minZ || scan.maxActualZ !== maxZ)) {
      errors.push(`metadata zoom range (${minZ}..${maxZ}) != actual tiles zoom range (${scan.minActualZ}..${scan.maxActualZ})`);
    }
  }

  if (scan.invalidCoordRows > 0) {
    errors.push(`out-of-bounds tile coordinates detected: ${scan.invalidCoordRows} row(s) outside [0, 2^z)`);
  }

  if (scan.extraRows !== 0) {
    errors.push(`unexpected extra/unplanned tile rows: ${scan.extraRows} (total=${scan.totalRows}, matched=${scan.matchedRows})`);
  }
}

function validateFormatConsistency(metaFmt, expectedFormat, allowMixed, webpCount, pngCount, errors) {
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
}

function evaluateAttributionAndContinuity(metaAttr, actualTiles, matchedFrozenLegacy, quiet, warnings, errors) {
  if (/OpenStreetMap/i.test(metaAttr) && !hasValidOdblAttributionUri(metaAttr)) {
    if (matchedFrozenLegacy) {
      const warnMsg = `[WARN] Frozen LEGAL-001 legacy shipped attribution lacks ODbL 1.0 URI: '${metaAttr}'`;
      warnings.push(warnMsg);
      if (!quiet) console.warn(warnMsg);
    } else {
      errors.push(`metadata 'attribution' missing mandatory ODbL 1.0 URI (https://opendatacommons.org/licenses/odbl/1-0/ & https://www.openstreetmap.org/copyright): '${metaAttr}'`);
    }
  }

  const continuity = analyzePyramidContinuity(actualTiles);
  if (hasContinuityDefect(continuity)) {
    const detail = JSON.stringify({
      missingZooms: continuity.missingZooms,
      orphansByZoom: continuity.orphansByZoom,
      horizontalGapsByZoom: continuity.horizontalGapsByZoom
    });
    if (matchedFrozenLegacy) {
      const warnMsg = `[WARN] Frozen LEGAL-001 legacy shipped pyramid continuity warning: ${detail}`;
      warnings.push(warnMsg);
      if (!quiet) console.warn(warnMsg);
    } else {
      errors.push(`pyramid continuity check failed: ${detail}`);
    }
  }
  return continuity;
}

export function verifyArchive(mbtilesPath, plan, opts = {}) {
  const expectedFormat = opts && opts.format ? String(opts.format).trim().toLowerCase() : null;
  const allowMixed = Boolean(opts && opts.allowMixed);
  const allowLegacyShipped = Boolean(opts && opts.allowLegacyShipped);
  const quiet = Boolean(opts && opts.quiet);
  const dedupPlan = deduplicatePlan(plan);
  const warnings = [];

  const failResult = (reason) => {
    if (!quiet) console.error(`Verify failed (${mbtilesPath}): ${reason}`);
    return {
      verifyOnly: true, valid: false, exitCode: 1, planned: dedupPlan.length,
      webpCount: 0, pngCount: 0, missing: dedupPlan.length, invalid: 0, extraRows: 0,
      matchedFrozenLegacy: false, continuity: null, errors: [reason], warnings
    };
  };

  let pre;
  try {
    pre = validateSqliteFilePreOpen(mbtilesPath);
  } catch (err) {
    return failResult(err && err.message ? err.message : String(err));
  }
  if (!pre.ok) return failResult(pre.reason);

  let db = null;
  try {
    db = new DatabaseSync(toLongSafeFsPath(mbtilesPath), { readOnly: true });
    const errors = [];

    // 1. SEC-014 & CONCURRENCY-028: harden SQLite session IMMEDIATELY upon open
    db.exec('PRAGMA trusted_schema = OFF; PRAGMA busy_timeout = 5000;');

    // 2. SEC-014 & PROTO-006: validate sqlite_master & DDL allowlist BEFORE integrity PRAGMAs or table reads
    const masterRows = db.prepare(`SELECT type, name, tbl_name, sql FROM sqlite_master LIMIT ${MAX_MASTER_ROWS + 1}`).all();
    const schemaErrors = validateSqliteMasterAndSchema(db, masterRows);
    if (schemaErrors.length > 0) return failResult(schemaErrors.join('; '));

    // 3. PERF-005: unconditional PRAGMA integrity_check (full B-tree & index validation in a single pass)
    const integRows = db.prepare('PRAGMA integrity_check').all();
    if (integRows.length !== 1 || Object.values(integRows[0])[0] !== 'ok') {
      errors.push(`PRAGMA integrity_check failed: ${JSON.stringify(integRows)}`);
    }
    if (errors.length > 0) return failResult(errors.join('; '));

    // 4. Validate metadata rows
    const { metaMap, metaFmt, metaAttr, parsedBounds } = loadAndValidateMetadata(db, errors);

    // 5-6. Single sequential scan over tiles with zero-copy Uint8Array validation
    const scanStmt = db.prepare('SELECT zoom_level, tile_column, tile_row, tile_data FROM tiles');
    const scan = scanArchiveTiles(scanStmt, dedupPlan, allowLegacyShipped);
    if (scan.matchedFrozenLegacy) {
      const warnMsg = '[WARN] Verified against frozen LEGAL-001 legacy shipped 1,072-tile plan (plan update awaits LEGAL-001 decision).';
      warnings.push(warnMsg);
      if (!quiet) console.warn(warnMsg);
    }

    validatePostScanMetadata(metaMap, parsedBounds, scan, errors);

    // 7. ODbL URI & pyramid continuity strictly gated on matchedFrozenLegacy
    const continuity = evaluateAttributionAndContinuity(
      metaAttr, scan.actualTiles, scan.matchedFrozenLegacy, quiet, warnings, errors
    );

    // 8. Format consistency and --format / --allow-mixed
    validateFormatConsistency(metaFmt, expectedFormat, allowMixed, scan.webpCount, scan.pngCount, errors);

    const valid = scan.missing === 0 && scan.invalid === 0 && errors.length === 0;
    if (!quiet) {
      if (valid) {
        console.log(`Verified ${mbtilesPath}: valid=true (format=${metaFmt}, webp=${scan.webpCount}, png=${scan.pngCount}, missing=0, invalid=0, extra=0, planned=${scan.effectivePlan.length})`);
      } else {
        console.error(`Verified ${mbtilesPath}: valid=false (webp=${scan.webpCount}, png=${scan.pngCount}, missing=${scan.missing}, invalid=${scan.invalid}, extra=${scan.extraRows}, planned=${scan.effectivePlan.length})${errors.length ? ` | ${errors.join('; ')}` : ''}`);
      }
    }
    return {
      verifyOnly: true, valid, exitCode: valid ? 0 : 1, planned: scan.effectivePlan.length,
      webpCount: scan.webpCount, pngCount: scan.pngCount, missing: scan.missing,
      invalid: scan.invalid, extraRows: scan.extraRows, matchedFrozenLegacy: scan.matchedFrozenLegacy,
      continuity, errors, warnings
    };
  } catch (err) {
    return failResult(err && err.message ? err.message : String(err));
  } finally {
    if (db) {
      try { db.close(); } catch { /* ignore */ }
    }
  }
}

function inspectDoctorArchive(cli, plan, allowLegacyShipped, planContinuity) {
  let archiveExists = false;
  let effectiveContinuity = planContinuity;
  let continuitySource = 'plan';
  let matchedFrozenLegacy = false;
  let archiveCheck;
  try {
    const pre = validateSqliteFilePreOpen(cli.outputMbtiles);
    if (!pre.ok) {
      if (pre.missing) {
        archiveCheck = { name: 'archive_file', status: 'WARN', detail: `missing (${cli.outputMbtiles})` };
      } else {
        archiveExists = true;
        archiveCheck = { name: 'archive_file', status: 'FAIL', detail: `${cli.outputMbtiles}: ${pre.reason}` };
      }
    } else {
      archiveExists = true;
      const ver = verifyArchive(cli.outputMbtiles, plan, {
        format: cli.format, allowMixed: cli.allowMixed, allowLegacyShipped, quiet: true
      });
      if (ver.continuity) {
        effectiveContinuity = ver.continuity;
        continuitySource = 'archive';
        matchedFrozenLegacy = Boolean(ver.matchedFrozenLegacy);
      }
      if (ver.valid) {
        const base = `${cli.outputMbtiles} (${pre.size} B, webp=${ver.webpCount}, png=${ver.pngCount})`;
        archiveCheck = ver.warnings.length > 0
          ? { name: 'archive_file', status: 'WARN', detail: `${base} | ${ver.warnings.join('; ')}` }
          : { name: 'archive_file', status: 'OK', detail: base };
      } else {
        const errDetail = ver.errors.join('; ') || `missing=${ver.missing}, invalid=${ver.invalid}, extra=${ver.extraRows}`;
        archiveCheck = { name: 'archive_file', status: 'FAIL', detail: `${cli.outputMbtiles}: ${errDetail}` };
      }
    }
  } catch (err) {
    archiveCheck = { name: 'archive_file', status: 'FAIL', detail: err && err.message ? err.message : String(err) };
  }
  return { archiveExists, archiveCheck, effectiveContinuity, continuitySource, matchedFrozenLegacy };
}

export function runDoctor(cli, plan, probeEncoderFn = detectWebpEncoder, env = process.env) {
  const rawEncoder = probeEncoderFn();
  const encoderName = typeof rawEncoder === 'string' && rawEncoder.length > 0 ? rawEncoder : null;
  const allowLegacyShipped = Boolean(cli.allowLegacyShipped);

  let proxyCheck;
  try {
    const proxies = validateProxyEnv(env);
    const detail = proxies.length > 0 ? `valid proxy env configured (${proxies.map((p) => p.name).join(', ')})` : 'direct (no proxy env)';
    proxyCheck = { name: 'proxy_env', status: 'OK', detail };
  } catch (err) {
    proxyCheck = { name: 'proxy_env', status: 'FAIL', detail: err && err.message ? err.message : String(err) };
  }

  const { archiveExists, archiveCheck, effectiveContinuity, continuitySource, matchedFrozenLegacy } =
    inspectDoctorArchive(cli, plan, allowLegacyShipped, analyzePyramidContinuity(plan));

  const contOk = !hasContinuityDefect(effectiveContinuity);
  const contJson = formatContinuityDetail(effectiveContinuity, continuitySource);
  let continuityCheck;
  if (contOk) {
    continuityCheck = { name: 'pyramid_continuity', status: 'OK', detail: contJson };
  } else if (continuitySource === 'archive') {
    continuityCheck = (allowLegacyShipped && matchedFrozenLegacy)
      ? { name: 'pyramid_continuity', status: 'WARN', detail: `Frozen LEGAL-001 legacy shipped archive continuity warning: ${contJson}` }
      : { name: 'pyramid_continuity', status: 'FAIL', detail: `Archive pyramid continuity defect: ${contJson}` };
  } else {
    continuityCheck = { name: 'pyramid_continuity', status: 'WARN', detail: contJson };
  }

  const checks = [
    { name: 'node_runtime', status: 'OK', detail: process.version },
    { name: 'webp_encoder', status: encoderName ? 'OK' : 'WARN', detail: encoderName || 'none on PATH (install cwebp/ffmpeg for PNG->WebP)' },
    archiveCheck,
    { name: 'tile_url_policy', status: 'OK', detail: cli.tileUrl ? 'compliant custom endpoint configured' : 'no --tile-url (offline/cache-only; OSMF public scraping blocked)' },
    proxyCheck,
    continuityCheck
  ];

  const hasFail = checks.some((c) => c.status === 'FAIL');
  console.log('=== DriveDeck OS MBTiles Doctor ===');
  for (const c of checks) {
    console.log(`  [${c.status.padEnd(4)}] ${c.name}: ${c.detail}`);
  }
  return { doctor: true, ok: !hasFail, exitCode: hasFail ? 1 : 0, checks, continuity: effectiveContinuity, encoder: encoderName, archiveExists };
}
