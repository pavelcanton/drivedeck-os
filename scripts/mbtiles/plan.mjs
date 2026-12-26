const MAX_MERCATOR_LAT = 85.05112878;

export const TILE_KEY_X_MUL = 4194304;          // 2^22 (max zoom 22 tile axis)
export const TILE_KEY_Z_MUL = 17592186044416;   // 2^44 (fits safely under Number.MAX_SAFE_INTEGER)
export const MAX_HORIZONTAL_GAP_RANGES = 32;    // Bounds continuity report against O(2^z) RAM/JSON DoS (PERF-005)
export const OSM_ATTRIBUTION =
  '© OpenStreetMap contributors — ODbL 1.0 (https://opendatacommons.org/licenses/odbl/1-0/ | https://www.openstreetmap.org/copyright | https://www.openstreetmap.org/fixthemap)';

export function packTileKey(z, x, tmsY) {
  return z * TILE_KEY_Z_MUL + x * TILE_KEY_X_MUL + tmsY;
}

export function latLonToTile(lat, lon, zoom) {
  if (!Number.isInteger(zoom) || zoom < 0 || zoom > 22) {
    throw new RangeError(`zoom must be an integer in [0, 22], got ${zoom}`);
  }
  if (!Number.isFinite(lat) || !Number.isFinite(lon)) {
    throw new RangeError(`lat/lon must be finite numbers, got lat=${lat}, lon=${lon}`);
  }
  const clampedLat = Math.max(-MAX_MERCATOR_LAT, Math.min(MAX_MERCATOR_LAT, lat));
  const n = 2 ** zoom;
  const rawX = Math.floor(((lon + 180) / 360) * n);
  const latRad = (clampedLat * Math.PI) / 180;
  const rawY = Math.floor(
    ((1 - Math.log(Math.tan(latRad) + 1 / Math.cos(latRad)) / Math.PI) / 2) * n
  );
  const x = Math.max(0, Math.min(n - 1, rawX));
  const y = Math.max(0, Math.min(n - 1, rawY));
  return { x, y };
}

export function osmYToTmsY(y, zoom) {
  if (!Number.isInteger(zoom) || zoom < 0 || zoom > 22) {
    throw new RangeError(`zoom must be an integer in [0, 22], got ${zoom}`);
  }
  const n = 2 ** zoom;
  if (!Number.isInteger(y) || y < 0 || y >= n) {
    throw new RangeError(`y must be an integer in [0, ${n - 1}] for zoom ${zoom}, got ${y}`);
  }
  return n - 1 - y;
}

export function computeTilePlanBounds(tiles) {
  if (!Array.isArray(tiles) || tiles.length === 0) {
    return '73.1250,52.4828,90.0000,58.8137';
  }
  let minLon = Infinity;
  let minLat = Infinity;
  let maxLon = -Infinity;
  let maxLat = -Infinity;
  for (const { z, x, y } of tiles) {
    const n = 2 ** z;
    const w = (x / n) * 360 - 180;
    const e = ((x + 1) / n) * 360 - 180;
    const s = (Math.atan(Math.sinh(Math.PI * (1 - (2 * (y + 1)) / n))) * 180) / Math.PI;
    const north = (Math.atan(Math.sinh(Math.PI * (1 - (2 * y) / n))) * 180) / Math.PI;
    if (w < minLon) minLon = w;
    if (e > maxLon) maxLon = e;
    if (s < minLat) minLat = s;
    if (north > maxLat) maxLat = north;
  }
  return `${minLon.toFixed(4)},${minLat.toFixed(4)},${maxLon.toFixed(4)},${maxLat.toFixed(4)}`;
}

export function deduplicatePlan(tiles) {
  if (!Array.isArray(tiles)) return [];
  const unique = new Map();
  for (const t of tiles) {
    if (!t || !Number.isInteger(t.z) || !Number.isInteger(t.x) || !Number.isInteger(t.y)) continue;
    const key = `${t.z}/${t.x}/${t.y}`;
    if (!unique.has(key)) unique.set(key, { z: t.z, x: t.x, y: t.y });
  }
  return Array.from(unique.values());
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
  const maxIdx = 2 ** z - 1;
  for (let dx = -radius; dx <= radius; dx++) {
    for (let dy = -radius; dy <= radius; dy++) {
      const x = c.x + dx;
      const y = c.y + dy;
      if (x >= 0 && x <= maxIdx && y >= 0 && y <= maxIdx) {
        tiles.set(`${z}/${x}/${y}`, { z, x, y });
      }
    }
  }
}

function addGrid(tiles, z, cx, cy, radius) {
  const maxIdx = 2 ** z - 1;
  for (let x = cx - radius; x <= cx + radius; x++) {
    for (let y = cy - radius; y <= cy + radius; y++) {
      if (x >= 0 && x <= maxIdx && y >= 0 && y <= maxIdx) {
        tiles.set(`${z}/${x}/${y}`, { z, x, y });
      }
    }
  }
}

function populateBaseSiberiaTiles(tiles) {
  // 1. Wide overview z6-z7 across Novosibirsk, Tomsk, Kemerovo Oblasts
  for (const z of [6, 7]) addBbox(tiles, z, 52.5, 75.5, 58.5, 89.5);

  // 2. Regional overview z8
  addBbox(tiles, 8, 53.0, 80.5, 57.5, 89.2);

  // 3. Tri-region & Kuzbass corridor z9
  addBbox(tiles, 9, 53.4, 82.0, 57.0, 88.8);

  // 4. R-255 Highway spine + Southern Kuzbass z10
  addBbox(tiles, 10, 54.85, 82.55, 56.65, 88.05);
  addBbox(tiles, 10, 53.65, 86.0, 54.85, 87.5);

  // 5. Continuous z11 along R-255, Tomsk spur & Kuzbass arterial spine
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

  // 8. Kemerovo urban core z14-z16
  addGrid(tiles, 14, 12113, 5153, 3);
  addGrid(tiles, 15, 24226, 10307, 4);
  addGrid(tiles, 16, 48453, 20614, 4);

  const KEMEROVO_CENTER_LAT = 55.354968;
  const KEMEROVO_CENTER_LON = 86.087314;
  addPatch(tiles, 14, KEMEROVO_CENTER_LAT, KEMEROVO_CENTER_LON, 2);
  addPatch(tiles, 15, KEMEROVO_CENTER_LAT, KEMEROVO_CENTER_LON, 3);
  addPatch(tiles, 16, KEMEROVO_CENTER_LAT, KEMEROVO_CENTER_LON, 3);
}

/** Frozen 1,072-tile layout shipped in legacy siberia_base.mbtiles (used only with --allow-legacy-shipped). */
export function buildLegacyShippedTilePlan() {
  const tiles = new Map();
  populateBaseSiberiaTiles(tiles);
  return Array.from(tiles.values());
}

/**
 * Contiguous, parent-closed Western Siberia tile plan (BUG-063 / PROTO-011):
 * - Bridges central Kemerovo / Kuzbassky Bridge z16 footprint (0 horizontal gaps).
 * - Runs bottom-up pyramid parent closure across z16..z7 (0 orphan tiles).
 */
export function buildTilePlan() {
  const tiles = new Map();
  populateBaseSiberiaTiles(tiles);

  // Bridge central Kemerovo / Kuzbassky Bridge between downtown (48436..48442) and east core (48449..48457)
  for (let x = 48443; x <= 48448; x++) {
    for (let y = 20612; y <= 20618; y++) {
      tiles.set(`16/${x}/${y}`, { z: 16, x, y });
    }
  }

  // Bottom-up parent closure guarantees every tile at z > 6 has its parent tile at z - 1
  for (let z = 16; z > 6; z--) {
    for (const t of Array.from(tiles.values())) {
      if (t.z !== z) continue;
      const px = Math.floor(t.x / 2);
      const py = Math.floor(t.y / 2);
      const key = `${z - 1}/${px}/${py}`;
      if (!tiles.has(key)) tiles.set(key, { z: z - 1, x: px, y: py });
    }
  }

  return Array.from(tiles.values());
}

export function analyzePyramidContinuity(tiles) {
  const byZoom = new Map();
  for (const t of tiles) {
    if (!byZoom.has(t.z)) byZoom.set(t.z, []);
    byZoom.get(t.z).push(t);
  }
  const keySet = new Set(tiles.map((t) => `${t.z}/${t.x}/${t.y}`));
  const orphansByZoom = {};
  const horizontalGapsByZoom = {};
  const zooms = Array.from(byZoom.keys()).sort((a, b) => a - b);
  const missingZooms = [];
  if (zooms.length > 1) {
    for (let z = zooms[0] + 1; z < zooms[zooms.length - 1]; z++) {
      if (!byZoom.has(z)) missingZooms.push(z);
    }
  }

  for (const z of zooms) {
    const zTiles = byZoom.get(z);
    if (z > zooms[0]) {
      let orphanCount = 0;
      for (const t of zTiles) {
        const px = Math.floor(t.x / 2);
        const py = Math.floor(t.y / 2);
        if (!keySet.has(`${z - 1}/${px}/${py}`)) orphanCount++;
      }
      if (orphanCount > 0) orphansByZoom[z] = orphanCount;
    }
    if (z >= 15 && zTiles.length > 1) {
      const xs = Array.from(new Set(zTiles.map((t) => t.x))).sort((a, b) => a - b);
      let missingColumns = 0;
      let gapRuns = 0;
      const ranges = [];
      for (let i = 1; i < xs.length; i++) {
        const gapCount = xs[i] - xs[i - 1] - 1;
        if (gapCount > 0) {
          missingColumns += gapCount;
          gapRuns++;
          if (ranges.length < MAX_HORIZONTAL_GAP_RANGES) {
            ranges.push([xs[i - 1] + 1, xs[i] - 1]);
          }
        }
      }
      if (missingColumns > 0) {
        horizontalGapsByZoom[z] = {
          missingColumns,
          gapRuns,
          ranges,
          truncated: gapRuns > ranges.length
        };
      }
    }
  }
  return {
    totalTiles: tiles.length,
    zoomRange: zooms.length > 0 ? [zooms[0], zooms[zooms.length - 1]] : [],
    missingZooms,
    orphansByZoom,
    horizontalGapsByZoom
  };
}
