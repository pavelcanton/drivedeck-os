/**
 * build_siberia_mbtiles.mjs
 * Reproducible Western Siberia offline map builder for Lacetti Drive OS 3.0.
 *
 * Covers Kemerovo, Tomsk, Novosibirsk regions + R-255 & Southern Kuzbass highways
 * across continuous zooms z6..z16 (including z11 corridor + z14..z16 Kemerovo detail),
 * and packs all verified PNGs into a single MBTiles 1.3 SQLite database using Node 24's node:sqlite.
 *
 * Usage:
 *   node scripts/build_siberia_mbtiles.mjs [--dry-run] [--out <file.mbtiles>] [--cache <dir>]
 */
import fs from 'node:fs';
import path from 'node:path';
import https from 'node:https';
import { fileURLToPath } from 'node:url';
import { DatabaseSync } from 'node:sqlite';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const PROJ_ROOT = path.resolve(__dirname, '..');

const args = process.argv.slice(2);
const dryRun = args.includes('--dry-run');
const outIdx = args.indexOf('--out');
const cacheIdx = args.indexOf('--cache');

const OUTPUT_MBTILES = path.resolve(
  outIdx !== -1 && args[outIdx + 1]
    ? args[outIdx + 1]
    : path.join(PROJ_ROOT, 'app/src/main/assets/map/siberia_base.mbtiles')
);
const LOCAL_CACHE = path.resolve(
  cacheIdx !== -1 && args[cacheIdx + 1]
    ? args[cacheIdx + 1]
    : path.join(PROJ_ROOT, '.tile-cache')
);
const LEGACY_TILES_DIR = path.resolve(PROJ_ROOT, '../launcher-apk/assets/map/tiles');

export function latLonToTile(lat, lon, zoom) {
  const n = Math.pow(2, zoom);
  const x = Math.floor(((lon + 180) / 360) * n);
  const latRad = (lat * Math.PI) / 180;
  const y = Math.floor(((1 - Math.log(Math.tan(latRad) + 1 / Math.cos(latRad)) / Math.PI) / 2) * n);
  return { x, y };
}

export function osmYToTmsY(y, zoom) {
  return (1 << zoom) - 1 - y;
}

export function isValidPngBuffer(buf) {
  if (!Buffer.isBuffer(buf) || buf.length <= 500) return false;
  // Reject known OSM / Carto rate-limit or hotlink block placeholder sizes
  if (buf.length === 6987 || buf.length === 6725 || buf.length === 2049) return false;
  return buf[0] === 0x89 && buf[1] === 0x50 && buf[2] === 0x4e && buf[3] === 0x47;
}

function addBbox(tiles, z, latMin, lonMin, latMax, lonMax) {
  const nw = latLonToTile(latMax, lonMin, z);
  const se = latLonToTile(latMin, lonMax, z);
  for (let x = Math.min(nw.x, se.x); x <= Math.max(nw.x, se.x); x++) {
    for (let y = Math.min(nw.y, se.y); y <= Math.max(nw.y, se.y); y++) {
      tiles.set(`${z}/${x}/${y}`, { z, x, y });
    }
  }
}

function addPatch(tiles, z, lat, lon, radius) {
  const c = latLonToTile(lat, lon, z);
  for (let dx = -radius; dx <= radius; dx++) {
    for (let dy = -radius; dy <= radius; dy++) {
      const x = c.x + dx;
      const y = c.y + dy;
      tiles.set(`${z}/${x}/${y}`, { z, x, y });
    }
  }
}

function addGrid(tiles, z, cx, cy, radius) {
  for (let x = cx - radius; x <= cx + radius; x++) {
    for (let y = cy - radius; y <= cy + radius; y++) {
      tiles.set(`${z}/${x}/${y}`, { z, x, y });
    }
  }
}

export function buildTilePlan() {
  const tiles = new Map();

  // 1. Wide overview z6-z7 across Novosibirsk, Tomsk, Kemerovo Oblasts
  for (const z of [6, 7]) addBbox(tiles, z, 52.5, 75.5, 58.5, 89.5);

  // 2. Regional overview z8
  addBbox(tiles, 8, 53.0, 80.5, 57.5, 89.2);

  // 3. Tri-region & Kuzbass corridor z9
  addBbox(tiles, 9, 53.4, 82.0, 57.0, 88.8);

  // 4. R-255 Highway spine + Southern Kuzbass z10
  addBbox(tiles, 10, 54.85, 82.55, 56.65, 88.05);
  addBbox(tiles, 10, 53.65, 86.0, 54.85, 87.5);

  // 5. Continuous z11 along R-255, Tomsk spur & Kuzbass arterial spine (eliminates z11 gap!)
  const z11Anchors = [
    [55.0302, 82.9204, 1], // Novosibirsk
    [55.3100, 83.6100, 1], // Moshkovo / Oyash
    [55.6710, 84.3980, 1], // Bolotnoye
    [55.7220, 84.8880, 1], // Yurga (R-255 / Tomsk fork)
    [56.1200, 84.9100, 1], // Yurga -> Tomsk highway
    [56.4846, 84.9476, 1], // Tomsk
    [55.4800, 85.4000, 1], // Yurga -> Kemerovo
    [55.2760, 85.6190, 1], // Topki
    [55.3598, 86.1627, 1], // Kemerovo
    [55.7800, 86.1000, 1], // Kemerovo -> Anzhero-Sudzhensk
    [56.0820, 86.0280, 1], // Anzhero-Sudzhensk
    [56.1500, 86.9000, 1], // R-255 east
    [56.2150, 87.7460, 1], // Mariinsk
    [54.9800, 86.1400, 1], // Kemerovo -> Leninsk-Kuznetsky
    [54.6610, 86.1620, 1], // Leninsk-Kuznetsky
    [54.3500, 86.4500, 1], // Belovo / Gramoteino
    [54.0500, 86.8000, 1], // Prokopyevsk / Kiselevsk
    [53.7575, 87.1360, 1]  // Novokuznetsk
  ];
  for (const [lat, lon, r] of z11Anchors) addPatch(tiles, 11, lat, lon, r);

  // 6. Major cities z12-z14
  const majorCities = [
    { lat: 55.0302, lon: 82.9204, r12: 1, r13: 2, r14: 1 }, // Novosibirsk
    { lat: 56.4846, lon: 84.9476, r12: 1, r13: 2, r14: 1 }, // Tomsk
    { lat: 55.3598, lon: 86.1627, r12: 1, r13: 2, r14: 0 }, // Kemerovo (z14-16 detailed below)
    { lat: 53.7575, lon: 87.1360, r12: 1, r13: 1, r14: 1 }  // Novokuznetsk
  ];
  for (const c of majorCities) {
    addPatch(tiles, 12, c.lat, c.lon, c.r12);
    addPatch(tiles, 13, c.lat, c.lon, c.r13);
    if (c.r14 > 0) addPatch(tiles, 14, c.lat, c.lon, c.r14);
  }

  // 7. Highway nodes z12-z13
  const nodes = [
    [55.7220, 84.8880], // Yurga
    [55.6710, 84.3980], // Bolotnoye
    [55.2760, 85.6190], // Topki
    [56.0820, 86.0280], // Anzhero-Sudzhensk
    [56.2150, 87.7460], // Mariinsk
    [54.6610, 86.1620]  // Leninsk-Kuznetsky
  ];
  for (const [lat, lon] of nodes) {
    addPatch(tiles, 12, lat, lon, 1);
    addPatch(tiles, 13, lat, lon, 0);
  }

  // 8. Kemerovo urban core z14-z16 (east urban core + Kemerovo default center 55.354968, 86.087314)
  addGrid(tiles, 14, 12113, 5153, 3);
  addGrid(tiles, 15, 24226, 10307, 4);
  addGrid(tiles, 16, 48453, 20614, 4);

  // Ensure default Kemerovo downtown center (55.354968, 86.087314) has direct z14..z16 tiles + surroundings
  const KEMEROVO_CENTER_LAT = 55.354968;
  const KEMEROVO_CENTER_LON = 86.087314;
  addPatch(tiles, 14, KEMEROVO_CENTER_LAT, KEMEROVO_CENTER_LON, 2);
  addPatch(tiles, 15, KEMEROVO_CENTER_LAT, KEMEROVO_CENTER_LON, 3);
  addPatch(tiles, 16, KEMEROVO_CENTER_LAT, KEMEROVO_CENTER_LON, 3);

  return Array.from(tiles.values());
}

function readExistingTile(z, x, y, existingDbStmt) {
  for (const root of [LOCAL_CACHE, LEGACY_TILES_DIR]) {
    const p = path.join(root, `${z}`, `${x}`, `${y}.png`);
    if (fs.existsSync(p)) {
      const buf = fs.readFileSync(p);
      if (isValidPngBuffer(buf)) return buf;
    }
  }
  if (existingDbStmt) {
    const row = existingDbStmt.get(z, x, osmYToTmsY(y, z));
    if (row && row.tile_data) {
      const buf = Buffer.from(row.tile_data);
      if (isValidPngBuffer(buf)) return buf;
    }
  }
  return null;
}

const HTTPS_AGENT = new https.Agent({ keepAlive: true, family: 4 });

function fetchUrl(url, z, x, y) {
  return new Promise((resolve, reject) => {
    const req = https.get(url, {
      agent: HTTPS_AGENT,
      family: 4,
      timeout: 7000,
      headers: {
        'User-Agent': 'LacettiDriveOS/3.0 (Android 10; YT5760B)',
        'Accept': 'image/png,image/*;q=0.8'
      }
    }, (res) => {
      if (res.statusCode !== 200) {
        res.resume();
        const err = new Error(`HTTP ${res.statusCode} for ${z}/${x}/${y}`);
        err.statusCode = res.statusCode;
        reject(err);
        return;
      }
      const chunks = [];
      let total = 0;
      res.on('data', (c) => {
        total += c.length;
        if (total > 512 * 1024) {
          req.destroy(new Error(`Response exceeded 512 KB for ${z}/${x}/${y}`));
          return;
        }
        chunks.push(c);
      });
      res.on('end', () => {
        const buf = Buffer.concat(chunks);
        if (!isValidPngBuffer(buf)) {
          reject(new Error(`Rejected invalid/stub PNG (${buf.length} B) for ${z}/${x}/${y}`));
          return;
        }
        resolve(buf);
      });
    });
    req.on('timeout', () => req.destroy(new Error(`Timeout for ${z}/${x}/${y}`)));
    req.on('error', reject);
  });
}

async function downloadTile(z, x, y) {
  const urls = [
    `https://tile.openstreetmap.org/${z}/${x}/${y}.png`,
    `https://tile.openstreetmap.de/${z}/${x}/${y}.png`
  ];
  let lastErr = null;
  for (let attempt = 0; attempt < 3; attempt++) {
    for (const url of urls) {
      try {
        const buf = await fetchUrl(url, z, x, y);
        const dir = path.join(LOCAL_CACHE, `${z}`, `${x}`);
        fs.mkdirSync(dir, { recursive: true });
        const target = path.join(dir, `${y}.png`);
        const tmp = `${target}.tmp`;
        fs.writeFileSync(tmp, buf);
        fs.renameSync(tmp, target);
        return buf;
      } catch (e) {
        lastErr = e;
        if (e.statusCode === 429 || e.statusCode === 503) {
          await sleep(1500 * (attempt + 1));
        }
      }
    }
    await sleep(500 * (attempt + 1));
  }
  throw lastErr || new Error(`Failed to download ${z}/${x}/${y}`);
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

async function main() {
  const plan = buildTilePlan();
  const byZoom = {};
  for (const t of plan) byZoom[t.z] = (byZoom[t.z] || 0) + 1;

  console.log(`Siberia MBTiles plan: ${plan.length} tiles across z6..z16`);
  console.log('Breakdown by zoom:', byZoom);
  if (dryRun) return;

  fs.mkdirSync(path.dirname(OUTPUT_MBTILES), { recursive: true });
  const tmpDbPath = `${OUTPUT_MBTILES}.tmp`;
  if (fs.existsSync(tmpDbPath)) fs.unlinkSync(tmpDbPath);

  const db = new DatabaseSync(tmpDbPath);
  db.exec(`
    PRAGMA synchronous = OFF;
    PRAGMA journal_mode = MEMORY;
    CREATE TABLE metadata (name TEXT, value TEXT);
    CREATE TABLE tiles (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_data BLOB);
    CREATE UNIQUE INDEX tile_index ON tiles (zoom_level, tile_column, tile_row);
  `);

  const insertMeta = db.prepare('INSERT INTO metadata (name, value) VALUES (?, ?)');
  const metaRows = [
    ['name', 'Lacetti Drive OS Siberia Base'],
    ['type', 'baselayer'],
    ['version', '3.0'],
    ['description', 'Kemerovo, Tomsk, Novosibirsk & R-255 corridor z6-z16'],
    ['format', 'png'],
    ['bounds', '75.5,52.5,89.5,58.5'],
    ['minzoom', '6'],
    ['maxzoom', '16']
  ];
  for (const [k, v] of metaRows) insertMeta.run(k, v);

  const insertTile = db.prepare(
    'INSERT OR REPLACE INTO tiles (zoom_level, tile_column, tile_row, tile_data) VALUES (?, ?, ?, ?)'
  );

  let existingDb = null;
  let existingDbStmt = null;
  if (fs.existsSync(OUTPUT_MBTILES)) {
    try {
      existingDb = new DatabaseSync(OUTPUT_MBTILES, { readOnly: true });
      existingDbStmt = existingDb.prepare(
        'SELECT tile_data FROM tiles WHERE zoom_level=? AND tile_column=? AND tile_row=? LIMIT 1'
      );
    } catch {
      existingDb = null;
      existingDbStmt = null;
    }
  }

  let reused = 0;
  let downloaded = 0;
  let failed = 0;

  db.exec('BEGIN TRANSACTION');
  for (let i = 0; i < plan.length; i++) {
    const { z, x, y } = plan[i];
    let buf = readExistingTile(z, x, y, existingDbStmt);
    if (buf) {
      reused++;
    } else {
      try {
        buf = await downloadTile(z, x, y);
        downloaded++;
        if (downloaded <= 5 || downloaded % 20 === 0) {
          console.log(`[DL ${downloaded}] ${z}/${x}/${y}.png (${buf.length} B)`);
        }
        await sleep(160);
      } catch (e) {
        failed++;
        console.error(`[FAIL] ${z}/${x}/${y}: ${e.message}`);
        await sleep(300);
      }
    }
    if (buf) {
      insertTile.run(z, x, osmYToTmsY(y, z), buf);
    }
  }
  db.exec('COMMIT');
  db.exec('VACUUM');
  db.close();
  if (existingDb) existingDb.close();

  if (fs.existsSync(OUTPUT_MBTILES)) fs.unlinkSync(OUTPUT_MBTILES);
  fs.renameSync(tmpDbPath, OUTPUT_MBTILES);

  const stat = fs.statSync(OUTPUT_MBTILES);
  console.log(`Built ${OUTPUT_MBTILES}: ${(stat.size / 1048576).toFixed(2)} MiB | reused=${reused}, downloaded=${downloaded}, failed=${failed}, total=${reused + downloaded}`);
  HTTPS_AGENT.destroy();
  if (failed > 0) process.exitCode = 1;
}

if (process.argv[1] && process.argv[1].endsWith('build_siberia_mbtiles.mjs')) {
  main().catch((err) => {
    console.error('Fatal:', err);
    process.exit(1);
  });
}
