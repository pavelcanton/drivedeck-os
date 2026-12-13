import fs from 'node:fs';
import path from 'node:path';
import { DatabaseSync } from 'node:sqlite';

import { validateProxyEnv } from './fetcher.mjs';
import {
  assertNoSymlinkAncestors,
  assertNotSymlink,
  toLongSafeFsPath
} from './paths.mjs';
import {
  TILE_KEY_X_MUL,
  analyzePyramidContinuity,
  buildLegacyShippedTilePlan,
  computeTilePlanBounds,
  deduplicatePlan,
  osmYToTmsY,
  packTileKey
} from './plan.mjs';
import {
  detectTileFormat,
  detectWebpEncoder
} from './validators.mjs';

const SQLITE_HEADER_BYTES = 100;
const SQLITE_HEADER_MAGIC = Buffer.from('SQLite format 3\0', 'ascii');
const SQLITE_SIDECAR_SUFFIXES = ['-wal', '-shm', '-journal'];
const MAX_MASTER_ROWS = 128;
const MAX_DDL_CHARS = 8192;
const MAX_IDENT_CHARS = 128;
const STRICT_DECIMAL_RE = /^[+-]?(?:\d+\.?\d*|\.\d+)$/;

const ALLOWED_TABLES = new Set(['tiles', 'metadata', 'sqlite_stat1']);
const ALLOWED_INDEX_TABLES = new Set(['tiles', 'metadata']);
const REQUIRED_TILES_COLS = new Set(['zoom_level', 'tile_column', 'tile_row', 'tile_data']);
const REQUIRED_TILE_COORD_COLS = new Set(['zoom_level', 'tile_column', 'tile_row']);
const REQUIRED_METADATA_COLS = new Set(['name', 'value']);
const INTEGER_AFFINITY_TYPE_WORDS = new Set([
  'INTEGER', 'INT', 'TINYINT', 'SMALLINT', 'MEDIUMINT', 'BIGINT', 'INT2', 'INT8'
]);
const ALLOWED_SQL_TYPE_WORDS = new Set([
  'INTEGER', 'INT', 'TINYINT', 'SMALLINT', 'MEDIUMINT', 'BIGINT', 'UNSIGNED', 'BIG',
  'INT2', 'INT8', 'TEXT', 'CHARACTER', 'VARCHAR', 'VARYING', 'NCHAR', 'NVARCHAR',
  'NATIVE', 'CLOB', 'BLOB', 'REAL', 'DOUBLE', 'PRECISION', 'FLOAT', 'NUMERIC',
  'DECIMAL', 'BOOLEAN', 'ANY'
]);
const FORBIDDEN_BARE_COLUMN_NAMES = new Set([
  'CHECK', 'CONSTRAINT', 'FOREIGN', 'PRIMARY', 'UNIQUE', 'GENERATED', 'DEFAULT', 'AS'
]);
const SQL_IDENT_SRC = '(?:"[A-Za-z0-9_]+"|\\[[A-Za-z0-9_]+\\]|`[A-Za-z0-9_]+`|[A-Za-z_][A-Za-z0-9_]*)';
const SQL_INDEX_COL_SRC = `${SQL_IDENT_SRC}(?:\\s+(?:ASC|DESC))?`;
const ALLOWED_INDEX_SQL_RE = new RegExp(
  `^CREATE\\s+(UNIQUE\\s+)?INDEX\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?${SQL_IDENT_SRC}\\s+ON\\s+(?:"(?:tiles|metadata)"|\\[(?:tiles|metadata)\\]|` +
    '`(?:tiles|metadata)`|(?:tiles|metadata))\\s*\\(\\s*' +
    `${SQL_INDEX_COL_SRC}(?:\\s*,\\s*${SQL_INDEX_COL_SRC})*\\s*\\)\\s*;?$`,
  'i'
);

function isSimpleSqlIdent(s) {
  return typeof s === 'string' && s.length > 0 && s.length <= MAX_IDENT_CHARS && /^[A-Za-z_][A-Za-z0-9_]*$/.test(s);
}

function stripSqlComments(sql) {
  let out = '';
  let i = 0;
  const len = sql.length;
  while (i < len) {
    const ch = sql[i];
    if (ch === "'" || ch === '"' || ch === '`') {
      out += ch;
      i++;
      let closed = false;
      while (i < len) {
        const c = sql[i];
        out += c;
        if (c === ch) {
          if (i + 1 < len && sql[i + 1] === ch) {
            out += ch;
            i += 2;
            continue;
          }
          i++;
          closed = true;
          break;
        }
        i++;
      }
      if (!closed) return null;
    } else if (ch === '[') {
      const close = sql.indexOf(']', i + 1);
      if (close < 0) return null;
      out += sql.slice(i, close + 1);
      i = close + 1;
    } else if (ch === '/' && i + 1 < len && sql[i + 1] === '*') {
      const end = sql.indexOf('*/', i + 2);
      if (end < 0) return null;
      out += ' ';
      i = end + 2;
    } else if (ch === '-' && i + 1 < len && sql[i + 1] === '-') {
      const nl = sql.indexOf('\n', i + 2);
      out += ' ';
      i = nl < 0 ? len : nl + 1;
    } else {
      out += ch;
      i++;
    }
  }
  return out;
}

function tokenizePlainCreateTable(stripped) {
  const tokens = [];
  let i = 0;
  const len = stripped.length;
  while (i < len) {
    const ch = stripped[i];
    if (/\s/.test(ch)) {
      i++;
    } else if (ch === '(' || ch === ')' || ch === ',') {
      tokens.push({ kind: 'punct', ch });
      i++;
    } else if (ch === '"' || ch === '`' || ch === '[') {
      const closeCh = ch === '[' ? ']' : ch;
      const end = stripped.indexOf(closeCh, i + 1);
      if (end < 0) return null;
      const inner = stripped.slice(i + 1, end);
      if (!isSimpleSqlIdent(inner)) return null;
      tokens.push({ kind: 'ident', text: inner, upper: inner.toUpperCase(), lower: inner.toLowerCase(), quoted: true });
      i = end + 1;
    } else if (/[A-Za-z_]/.test(ch)) {
      const start = i;
      i++;
      while (i < len && /[A-Za-z0-9_]/.test(stripped[i])) i++;
      const word = stripped.slice(start, i);
      if (word.length > MAX_IDENT_CHARS) return null;
      tokens.push({ kind: 'ident', text: word, upper: word.toUpperCase(), lower: word.toLowerCase(), quoted: false });
    } else if (/[0-9]/.test(ch)) {
      const start = i;
      while (i < len && /[0-9]/.test(stripped[i])) i++;
      if (i - start > 10) return null;
      tokens.push({ kind: 'digits', text: stripped.slice(start, i) });
    } else {
      return null;
    }
  }
  return tokens;
}

/** Strict zero-expression CREATE TABLE parser mirroring Kotlin MbtilesReader.parseValidExternalCreateTable. */
function parseValidCreateTable(sql) {
  if (typeof sql !== 'string' || sql.trim() === '' || sql.length > MAX_DDL_CHARS) return null;
  const stripped = stripSqlComments(sql);
  if (stripped == null || stripped.includes(';') || stripped.includes("'")) return null;
  const tokens = tokenizePlainCreateTable(stripped);
  if (!tokens) return null;
  let idx = 0;
  const peek = () => tokens[idx] ?? null;
  const matchKeyword = (kw) => {
    const tok = peek();
    if (!tok || tok.kind !== 'ident' || tok.quoted || tok.upper !== kw) return false;
    idx++;
    return true;
  };
  const matchPunct = (ch) => {
    const tok = peek();
    if (!tok || tok.kind !== 'punct' || tok.ch !== ch) return false;
    idx++;
    return true;
  };
  const consumeIdent = () => {
    const tok = peek();
    if (!tok || tok.kind !== 'ident') return null;
    idx++;
    return tok;
  };

  if (!matchKeyword('CREATE') || !matchKeyword('TABLE')) return null;
  if (matchKeyword('IF')) {
    if (!matchKeyword('NOT') || !matchKeyword('EXISTS')) return null;
  }
  const tableName = consumeIdent();
  if (!tableName || !matchPunct('(')) return null;

  const columns = new Set();
  const inlineUniqueKeys = [];
  const primaryKeys = [];
  const integerCoordCols = new Set();
  let itemCount = 0;

  while (true) {
    itemCount++;
    if (itemCount > 64) return null;
    const startIdx = idx;
    const savedConstraint = matchKeyword('CONSTRAINT');
    if (savedConstraint && !consumeIdent()) return null;

    const isTablePk = matchKeyword('PRIMARY') && matchKeyword('KEY');
    const isTableUnique = !isTablePk && matchKeyword('UNIQUE');
    if (isTablePk || isTableUnique) {
      if (!matchPunct('(')) return null;
      const keyCols = [];
      while (true) {
        const col = consumeIdent();
        if (!col) return null;
        keyCols.push(col.lower);
        matchKeyword('ASC') || matchKeyword('DESC');
        if (matchPunct(',')) continue;
        if (matchPunct(')')) break;
        return null;
      }
      if (keyCols.length === 0) return null;
      inlineUniqueKeys.push(keyCols);
      if (isTablePk) primaryKeys.push(keyCols);
    } else {
      if (savedConstraint || idx !== startIdx) return null;
      const colName = consumeIdent();
      if (!colName) return null;
      if (!colName.quoted && FORBIDDEN_BARE_COLUMN_NAMES.has(colName.upper)) return null;
      columns.add(colName.lower);

      let typeWords = 0;
      let hasIntAffinity = false;
      while (typeWords < 3) {
        const next = peek();
        if (!next || next.kind !== 'ident' || next.quoted || !ALLOWED_SQL_TYPE_WORDS.has(next.upper)) break;
        if (INTEGER_AFFINITY_TYPE_WORDS.has(next.upper)) hasIntAffinity = true;
        idx++;
        typeWords++;
      }
      if (tableName.lower === 'tiles' && REQUIRED_TILE_COORD_COLS.has(colName.lower)) {
        if (!hasIntAffinity) return null;
        integerCoordCols.add(colName.lower);
      }
      if (typeWords > 0 && matchPunct('(')) {
        if (!peek() || peek().kind !== 'digits') return null;
        idx++;
        if (matchPunct(',')) {
          if (!peek() || peek().kind !== 'digits') return null;
          idx++;
        }
        if (!matchPunct(')')) return null;
      }

      let constraints = 0;
      while (constraints < 4) {
        if (matchKeyword('NOT')) {
          if (!matchKeyword('NULL')) return null;
        } else if (matchKeyword('NULL')) {
          // allowed
        } else if (matchKeyword('PRIMARY')) {
          if (!matchKeyword('KEY')) return null;
          matchKeyword('ASC') || matchKeyword('DESC');
          matchKeyword('AUTOINCREMENT');
          inlineUniqueKeys.push([colName.lower]);
          primaryKeys.push([colName.lower]);
        } else if (matchKeyword('UNIQUE')) {
          inlineUniqueKeys.push([colName.lower]);
        } else {
          break;
        }
        constraints++;
      }
    }

    if (matchPunct(',')) continue;
    if (matchPunct(')')) break;
    return null;
  }

  let opts = 0;
  while (idx < tokens.length && opts < 2) {
    if (opts > 0) matchPunct(',');
    if (matchKeyword('WITHOUT')) {
      if (!matchKeyword('ROWID')) return null;
    } else if (matchKeyword('STRICT')) {
      // allowed
    } else {
      return null;
    }
    opts++;
  }
  if (idx !== tokens.length) return null;

  return { tableNameLower: tableName.lower, columns, inlineUniqueKeys, primaryKeys, integerCoordCols };
}

function extractIndexColumns(normalizedSql) {
  const open = normalizedSql.indexOf('(');
  const close = normalizedSql.lastIndexOf(')');
  if (open < 0 || close <= open + 1) return null;
  const parts = normalizedSql.slice(open + 1, close).split(',');
  const cols = [];
  for (const part of parts) {
    const firstTok = part.trim().split(/\s+/, 1)[0] || '';
    if (!firstTok) return null;
    let unquoted = firstTok;
    if (
      firstTok.length >= 2 &&
      ((firstTok.startsWith('"') && firstTok.endsWith('"')) ||
        (firstTok.startsWith('`') && firstTok.endsWith('`')) ||
        (firstTok.startsWith('[') && firstTok.endsWith(']')))
    ) {
      unquoted = firstTok.slice(1, -1);
    }
    cols.push(unquoted.toLowerCase());
  }
  return cols;
}

function isCoveringTileCoordKey(cols) {
  if (!Array.isArray(cols) || cols.length !== 3) return false;
  const set = new Set(cols);
  return set.size === 3 &&
    set.has('zoom_level') &&
    set.has('tile_column') &&
    set.has('tile_row');
}

function setsEqual(a, b) {
  if (a.size !== b.size) return false;
  for (const item of a) {
    if (!b.has(item)) return false;
  }
  return true;
}

/**
 * Pre-open SQLite file & 100-byte header validator (BUG-065 / PROTO-006):
 * Rejects symlinks, non-regular files, <100B files, lingering -wal/-shm/-journal sidecars,
 * bad SQLite magic/page-size, and WAL journal mode (hdr[18..19] != 1) BEFORE opening DatabaseSync.
 */
export function validateSqliteFilePreOpen(filePath) {
  const resolved = path.resolve(String(filePath).startsWith('\\\\?\\') ? String(filePath).slice(4) : filePath);
  const dir = path.dirname(resolved);
  assertNoSymlinkAncestors(dir);
  const st = assertNotSymlink(filePath);
  if (!st) {
    return { ok: false, missing: true, reason: `archive not found at ${filePath}` };
  }
  if (!st.isFile()) {
    return { ok: false, missing: false, reason: `path is not a regular file: ${filePath}` };
  }
  if (st.size < SQLITE_HEADER_BYTES) {
    return { ok: false, missing: false, reason: `file too small (${st.size} B < ${SQLITE_HEADER_BYTES} B) to be a valid SQLite database` };
  }
  for (const suffix of SQLITE_SIDECAR_SUFFIXES) {
    const sidecarPath = `${filePath}${suffix}`;
    let sidecarSt = null;
    try {
      sidecarSt = fs.lstatSync(toLongSafeFsPath(sidecarPath));
    } catch (err) {
      if (!err || err.code !== 'ENOENT') {
        return { ok: false, missing: false, reason: `failed inspecting SQLite sidecar ${sidecarPath}: ${err.message}` };
      }
    }
    if (sidecarSt) {
      return { ok: false, missing: false, reason: `lingering SQLite sidecar '${path.basename(sidecarPath)}' is disallowed for read-only MBTiles archives` };
    }
  }
  const hdr = Buffer.alloc(SQLITE_HEADER_BYTES);
  let fd = null;
  try {
    fd = fs.openSync(toLongSafeFsPath(filePath), 'r');
    const bytesRead = fs.readSync(fd, hdr, 0, SQLITE_HEADER_BYTES, 0);
    if (bytesRead < SQLITE_HEADER_BYTES) {
      return { ok: false, missing: false, reason: `short SQLite header read (${bytesRead} B)` };
    }
  } finally {
    if (fd !== null) {
      try { fs.closeSync(fd); } catch { /* ignore */ }
    }
  }
  if (!hdr.subarray(0, 16).equals(SQLITE_HEADER_MAGIC)) {
    return { ok: false, missing: false, reason: 'file is not a valid SQLite format 3 database (magic mismatch)' };
  }
  const pageSize = (hdr[16] << 8) | hdr[17];
  const validPageSize = pageSize === 1 || (pageSize >= 512 && pageSize <= 32768 && (pageSize & (pageSize - 1)) === 0);
  if (!validPageSize) {
    return { ok: false, missing: false, reason: `invalid SQLite header page size: ${pageSize}` };
  }
  const writeVer = hdr[18];
  const readVer = hdr[19];
  if (writeVer !== 1 || readVer !== 1) {
    return {
      ok: false,
      missing: false,
      reason: `disallowed SQLite journal/format version (writeVer=${writeVer}, readVer=${readVer}); WAL mode is forbidden for MBTiles archives`
    };
  }
  return { ok: true, missing: false, size: st.size };
}

/**
 * Validates sqlite_master rows and table_info against the strict MbtilesReader.kt contract
 * BEFORE running any integrity PRAGMA or querying table rows (SEC-014 / PROTO-006).
 */
export function validateSqliteMasterAndSchema(db, masterRows) {
  const errors = [];
  if (masterRows.length > MAX_MASTER_ROWS) {
    errors.push(`sqlite_master exceeded ${MAX_MASTER_ROWS} rows`);
    return errors;
  }

  const foundTables = new Set();
  let hasUniqueTilesCoordIndex = false;
  let hasValidMetadataSinglePk = false;

  for (const row of masterRows) {
    const typ = String(row.type || '').trim().toLowerCase();
    const name = String(row.name || '').trim();
    const tbl = String(row.tbl_name || '').trim().toLowerCase();
    const sql = typeof row.sql === 'string' ? row.sql : null;

    if (!name || name.length > MAX_IDENT_CHARS) {
      errors.push(`Invalid sqlite_master identifier: '${name}'`);
      continue;
    }
    if (sql != null && sql.length > MAX_DDL_CHARS) {
      errors.push(`sqlite_master DDL too large for ${name}`);
      continue;
    }

    if (typ === 'table') {
      const nameLower = name.toLowerCase();
      if (sql && /\bCREATE\s+VIRTUAL\s+TABLE\b/i.test(sql)) {
        errors.push(`Disallowed VIRTUAL TABLE in sqlite_master: ${name}`);
      } else if (!ALLOWED_TABLES.has(nameLower) || tbl !== nameLower) {
        errors.push(`Disallowed table in sqlite_master: ${name}`);
      } else {
        const parsed = parseValidCreateTable(sql);
        if (!parsed || parsed.tableNameLower !== nameLower) {
          errors.push(`Disallowed or complex CREATE TABLE DDL for '${name}' (CHECK/DEFAULT/GENERATED/expressions forbidden)`);
        } else {
          foundTables.add(nameLower);
          if (nameLower === 'tiles') {
            if (!setsEqual(parsed.columns, REQUIRED_TILES_COLS)) {
              errors.push(`tiles table must have exact columns (zoom_level, tile_column, tile_row, tile_data)`);
            }
            if (!setsEqual(parsed.integerCoordCols, REQUIRED_TILE_COORD_COLS)) {
              errors.push('tiles coordinate columns must have INTEGER affinity');
            }
            if (parsed.inlineUniqueKeys.some(isCoveringTileCoordKey)) {
              hasUniqueTilesCoordIndex = true;
            }
          } else if (nameLower === 'metadata') {
            if (!setsEqual(parsed.columns, REQUIRED_METADATA_COLS)) {
              errors.push('metadata table must have exact columns (name, value)');
            }
            if (parsed.primaryKeys.length === 1 && parsed.primaryKeys[0].length === 1 && parsed.primaryKeys[0][0] === 'name') {
              hasValidMetadataSinglePk = true;
            } else {
              errors.push("metadata table must declare a single-column PRIMARY KEY on 'name'");
            }
          }
        }
      }
    } else if (typ === 'index') {
      if (!ALLOWED_INDEX_TABLES.has(tbl)) {
        errors.push(`Disallowed index target table '${tbl}' for index '${name}'`);
      } else if (sql === null) {
        if (!name.startsWith('sqlite_autoindex_')) {
          errors.push(`Disallowed NULL-SQL index in sqlite_master: ${name}`);
        }
      } else {
        const stripped = stripSqlComments(sql);
        const normalized = stripped ? stripped.trim().replace(/\s+/g, ' ') : '';
        if (!normalized || /\bWHERE\b/i.test(normalized) || !ALLOWED_INDEX_SQL_RE.test(normalized)) {
          errors.push(`Disallowed index in sqlite_master: ${name}`);
        } else if (tbl === 'tiles') {
          const cols = extractIndexColumns(normalized);
          const isUnique = /^CREATE\s+UNIQUE\s+INDEX\b/i.test(normalized);
          if (isUnique && cols && isCoveringTileCoordKey(cols)) {
            hasUniqueTilesCoordIndex = true;
          } else {
            errors.push(`Unallowlisted index on tiles '${name}': only a UNIQUE index on (zoom_level, tile_column, tile_row) is permitted`);
          }
        } else {
          errors.push(`Unallowlisted explicit index on metadata: ${name}`);
        }
      }
    } else {
      errors.push(`Disallowed sqlite_master object type '${typ}': ${name}`);
    }
  }

  if (!foundTables.has('metadata')) errors.push('Missing mandatory MBTiles table: metadata');
  if (!foundTables.has('tiles')) errors.push('Missing mandatory MBTiles table: tiles');
  if (foundTables.has('tiles') && !hasUniqueTilesCoordIndex) {
    errors.push('Missing mandatory UNIQUE index on tiles(zoom_level, tile_column, tile_row)');
  }
  if (foundTables.has('metadata') && !hasValidMetadataSinglePk) {
    errors.push("metadata table missing single-column PRIMARY KEY on 'name'");
  }
  if (errors.length > 0) return errors;

  // Cross-verify live PRAGMA table_info column sets & PK metadata
  const tileInfo = db.prepare('PRAGMA table_info(tiles)').all();
  const tileColSet = new Set(tileInfo.map((c) => String(c.name).toLowerCase()));
  if (!setsEqual(tileColSet, REQUIRED_TILES_COLS)) {
    errors.push(`tiles PRAGMA table_info columns mismatch: [${Array.from(tileColSet).join(', ')}]`);
  }
  const metaInfo = db.prepare('PRAGMA table_info(metadata)').all();
  const metaColSet = new Set(metaInfo.map((c) => String(c.name).toLowerCase()));
  if (!setsEqual(metaColSet, REQUIRED_METADATA_COLS)) {
    errors.push(`metadata PRAGMA table_info columns mismatch: [${Array.from(metaColSet).join(', ')}]`);
  }
  const metaPkCols = metaInfo.filter((c) => Number(c.pk) > 0).map((c) => String(c.name).toLowerCase());
  if (metaPkCols.length !== 1 || metaPkCols[0] !== 'name') {
    errors.push(`metadata table must have single-column PRIMARY KEY on 'name' (got: [${metaPkCols.join(', ')}])`);
  }
  return errors;
}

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

/**
 * Opens and verifies an existing MBTiles archive safely (used by main() for existingDb reuse).
 * Returns `{ db, stmt }` or `null` if missing/corrupt/hostile.
 */
export function openSafeExistingMbtiles(mbtilesPath) {
  const pre = validateSqliteFilePreOpen(mbtilesPath);
  if (!pre.ok) return null;
  let db = null;
  try {
    db = new DatabaseSync(toLongSafeFsPath(mbtilesPath), { readOnly: true });
    db.exec('PRAGMA trusted_schema = OFF; PRAGMA busy_timeout = 5000;');
    const masterRows = db.prepare(`SELECT type, name, tbl_name, sql FROM sqlite_master LIMIT ${MAX_MASTER_ROWS + 1}`).all();
    const schemaErrors = validateSqliteMasterAndSchema(db, masterRows);
    if (schemaErrors.length > 0) {
      db.close();
      return null;
    }
    const stmt = db.prepare('SELECT tile_data FROM tiles WHERE zoom_level=? AND tile_column=? AND tile_row=? LIMIT 1');
    return { db, stmt };
  } catch {
    if (db) {
      try { db.close(); } catch { /* ignore */ }
    }
    return null;
  }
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
      verifyOnly: true,
      valid: false,
      exitCode: 1,
      planned: dedupPlan.length,
      webpCount: 0,
      pngCount: 0,
      missing: dedupPlan.length,
      invalid: 0,
      extraRows: 0,
      errors: [reason],
      warnings
    };
  };

  let pre;
  try {
    pre = validateSqliteFilePreOpen(mbtilesPath);
  } catch (err) {
    return failResult(err && err.message ? err.message : String(err));
  }
  if (!pre.ok) {
    return failResult(pre.reason);
  }

  let db = null;
  try {
    db = new DatabaseSync(toLongSafeFsPath(mbtilesPath), { readOnly: true });
    const errors = [];

    // 1. SEC-014 & CONCURRENCY-028: harden SQLite session IMMEDIATELY upon open
    db.exec('PRAGMA trusted_schema = OFF; PRAGMA busy_timeout = 5000;');

    // 2. SEC-014 & PROTO-006: validate sqlite_master & DDL allowlist BEFORE integrity PRAGMAs or table reads
    const masterRows = db.prepare(`SELECT type, name, tbl_name, sql FROM sqlite_master LIMIT ${MAX_MASTER_ROWS + 1}`).all();
    const schemaErrors = validateSqliteMasterAndSchema(db, masterRows);
    if (schemaErrors.length > 0) {
      return failResult(schemaErrors.join('; '));
    }

    // 3. SQLite integrity checks (PRAGMA quick_check retained before PRAGMA integrity_check for Phase 4.3 PERF-005)
    const quickRows = db.prepare('PRAGMA quick_check').all();
    if (quickRows.length !== 1 || Object.values(quickRows[0])[0] !== 'ok') {
      errors.push(`PRAGMA quick_check failed: ${JSON.stringify(quickRows)}`);
    }
    const integRows = db.prepare('PRAGMA integrity_check').all();
    if (integRows.length !== 1 || Object.values(integRows[0])[0] !== 'ok') {
      errors.push(`PRAGMA integrity_check failed: ${JSON.stringify(integRows)}`);
    }
    if (errors.length > 0) {
      return failResult(errors.join('; '));
    }

    // 4. Validate metadata rows (duplicate keys, name, raster format token, attribution/ODbL URI, strict decimal bounds & center)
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
    } else if (!hasValidOdblAttributionUri(metaAttr)) {
      if (allowLegacyShipped) {
        const warnMsg = `[WARN] Frozen LEGAL-001 legacy shipped attribution lacks ODbL 1.0 URI: '${metaAttr}'`;
        warnings.push(warnMsg);
        if (!quiet) console.warn(warnMsg);
      } else {
        errors.push(`metadata 'attribution' missing mandatory ODbL 1.0 URI (https://opendatacommons.org/licenses/odbl/1-0/ & https://www.openstreetmap.org/copyright): '${metaAttr}'`);
      }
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

    // 5-6. Single sequential scan over tiles: counts, zoom range, continuity coords, zero-copy Uint8Array validation
    const pendingKeys = new Set();
    for (const { z, x, y } of dedupPlan) {
      pendingKeys.add(packTileKey(z, x, osmYToTmsY(y, z)));
    }
    const legacyPlan = allowLegacyShipped ? buildLegacyShippedTilePlan() : null;
    const legacyPendingKeys = legacyPlan ? new Set(legacyPlan.map(({ z, x, y }) => packTileKey(z, x, osmYToTmsY(y, z)))) : null;

    const scanStmt = db.prepare('SELECT zoom_level, tile_column, tile_row, tile_data FROM tiles');
    let totalRows = 0;
    let minActualZ = Infinity;
    let maxActualZ = -Infinity;
    let hasNonNumericZoom = false;
    let webpCount = 0;
    let pngCount = 0;
    let invalid = 0;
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
      const validCoords =
        Number.isInteger(z) && z >= 0 && z <= 22 &&
        Number.isInteger(x) && x >= 0 && x < TILE_KEY_X_MUL &&
        Number.isInteger(tmsY) && tmsY >= 0 && tmsY < (2 ** z);
      if (!validCoords) continue;

      const key = packTileKey(z, x, tmsY);
      const osmY = (2 ** z) - 1 - tmsY;
      actualTiles.push({ z, x, y: osmY });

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
      (strictMissing > 0 || strictExtra > 0) &&
      legacyPendingKeys.size === 0 &&
      legacyMatchedRows === totalRows
    );

    const effectivePlan = matchedFrozenLegacy ? legacyPlan : dedupPlan;
    const missing = matchedFrozenLegacy ? 0 : strictMissing;
    const extraRows = matchedFrozenLegacy ? 0 : strictExtra;
    if (matchedFrozenLegacy) {
      const warnMsg = `[WARN] Verified against frozen LEGAL-001 legacy shipped 1,072-tile plan (plan update awaits LEGAL-001 decision).`;
      warnings.push(warnMsg);
      if (!quiet) console.warn(warnMsg);
    }

    if (parsedBounds && effectivePlan.length > 0) {
      const expectedBounds = computeTilePlanBounds(effectivePlan).split(',').map(Number);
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
    if (metaCountRaw == null || !/^\d+$/.test(metaCountRaw.trim()) || Number(metaCountRaw.trim()) !== totalRows) {
      errors.push(`metadata tile_count mismatch (meta='${metaCountRaw ?? '<missing>'}', actual=${totalRows})`);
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
      } else if (totalRows > 0 && (hasNonNumericZoom || minActualZ !== minZ || maxActualZ !== maxZ)) {
        errors.push(`metadata zoom range (${minZ}..${maxZ}) != actual tiles zoom range (${minActualZ}..${maxActualZ})`);
      }
    }
    if (extraRows !== 0) {
      errors.push(`unexpected extra/unplanned tile rows: ${extraRows} (total=${totalRows}, matched=${matchedRows})`);
    }

    // 7. Pyramid continuity check (orphans, missing intermediate zooms, z>=15 horizontal gaps)
    const continuity = analyzePyramidContinuity(actualTiles);
    const hasContinuityDefect =
      continuity.missingZooms.length > 0 ||
      Object.keys(continuity.orphansByZoom).length > 0 ||
      Object.keys(continuity.horizontalGapsByZoom).length > 0;
    if (hasContinuityDefect) {
      const detail = JSON.stringify({
        missingZooms: continuity.missingZooms,
        orphansByZoom: continuity.orphansByZoom,
        horizontalGapsByZoom: continuity.horizontalGapsByZoom
      });
      if (allowLegacyShipped) {
        const warnMsg = `[WARN] Frozen LEGAL-001 legacy shipped pyramid continuity warning: ${detail}`;
        warnings.push(warnMsg);
        if (!quiet) console.warn(warnMsg);
      } else {
        errors.push(`pyramid continuity check failed: ${detail}`);
      }
    }

    // 8. Format consistency and --format / --allow-mixed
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

    const valid = missing === 0 && invalid === 0 && errors.length === 0;
    if (!quiet) {
      if (valid) {
        console.log(`Verified ${mbtilesPath}: valid=true (format=${metaFmt}, webp=${webpCount}, png=${pngCount}, missing=0, invalid=0, extra=0, planned=${effectivePlan.length})`);
      } else {
        console.error(`Verified ${mbtilesPath}: valid=false (webp=${webpCount}, png=${pngCount}, missing=${missing}, invalid=${invalid}, extra=${extraRows}, planned=${effectivePlan.length})${errors.length ? ` | ${errors.join('; ')}` : ''}`);
      }
    }
    return {
      verifyOnly: true,
      valid,
      exitCode: valid ? 0 : 1,
      planned: effectivePlan.length,
      webpCount,
      pngCount,
      missing,
      invalid,
      extraRows,
      errors,
      warnings
    };
  } catch (err) {
    return failResult(err && err.message ? err.message : String(err));
  } finally {
    if (db) {
      try { db.close(); } catch { /* ignore */ }
    }
  }
}

export function runDoctor(cli, plan, probeEncoderFn = detectWebpEncoder, env = process.env) {
  const rawEncoder = probeEncoderFn();
  const encoderName = typeof rawEncoder === 'string' && rawEncoder.length > 0 ? rawEncoder : null;
  const continuity = analyzePyramidContinuity(plan);

  let proxyCheck;
  try {
    const proxies = validateProxyEnv(env);
    proxyCheck = {
      name: 'proxy_env',
      status: 'OK',
      detail: proxies.length > 0 ? `valid proxy env configured (${proxies.map((p) => p.name).join(', ')})` : 'direct (no proxy env)'
    };
  } catch (err) {
    proxyCheck = {
      name: 'proxy_env',
      status: 'FAIL',
      detail: err && err.message ? err.message : String(err)
    };
  }

  let archiveExists = false;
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
        format: cli.format,
        allowMixed: cli.allowMixed,
        allowLegacyShipped: true,
        quiet: true
      });
      if (ver.valid) {
        const warnSuffix = ver.warnings.length > 0 ? ` [${ver.warnings.length} legacy WARN]` : '';
        archiveCheck = {
          name: 'archive_file',
          status: 'OK',
          detail: `${cli.outputMbtiles} (${pre.size} B, webp=${ver.webpCount}, png=${ver.pngCount})${warnSuffix}`
        };
      } else {
        archiveCheck = {
          name: 'archive_file',
          status: 'FAIL',
          detail: `${cli.outputMbtiles}: ${ver.errors.join('; ') || `missing=${ver.missing}, invalid=${ver.invalid}, extra=${ver.extraRows}`}`
        };
      }
    }
  } catch (err) {
    archiveCheck = {
      name: 'archive_file',
      status: 'FAIL',
      detail: err && err.message ? err.message : String(err)
    };
  }

  const contOk =
    continuity.missingZooms.length === 0 &&
    Object.keys(continuity.orphansByZoom).length === 0 &&
    Object.keys(continuity.horizontalGapsByZoom).length === 0;

  const checks = [
    { name: 'node_runtime', status: 'OK', detail: process.version },
    { name: 'webp_encoder', status: encoderName ? 'OK' : 'WARN', detail: encoderName ? encoderName : 'none on PATH (install cwebp/ffmpeg for PNG->WebP)' },
    archiveCheck,
    { name: 'tile_url_policy', status: 'OK', detail: cli.tileUrl ? 'compliant custom endpoint configured' : 'no --tile-url (offline/cache-only; OSMF public scraping blocked)' },
    proxyCheck,
    {
      name: 'pyramid_continuity',
      status: contOk ? 'OK' : 'WARN',
      detail: JSON.stringify({
        missingZooms: continuity.missingZooms,
        orphansByZoom: continuity.orphansByZoom,
        horizontalGapsByZoom: continuity.horizontalGapsByZoom
      })
    }
  ];

  const hasFail = checks.some((c) => c.status === 'FAIL');
  console.log('=== DriveDeck OS MBTiles Doctor ===');
  for (const c of checks) {
    console.log(`  [${c.status.padEnd(4)}] ${c.name}: ${c.detail}`);
  }
  return {
    doctor: true,
    ok: !hasFail,
    exitCode: hasFail ? 1 : 0,
    checks,
    continuity,
    encoder: encoderName,
    archiveExists
  };
}
