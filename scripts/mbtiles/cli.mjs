import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

import {
  USER_AGENT,
  validateTileUrlTemplate
} from './fetcher.mjs';
import {
  assertNotWindowsReservedPath,
  normalizeCliPath
} from './paths.mjs';
import { WEBP_QUALITY } from './validators.mjs';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const PROJ_ROOT = path.resolve(__dirname, '..', '..');

export const DEFAULT_OUTPUT_MBTILES = path.resolve(
  PROJ_ROOT,
  'app/src/main/assets/map/siberia_base.mbtiles'
);
export const DEFAULT_LOCAL_CACHE = path.join(os.tmpdir(), 'drivedeck-tile-cache');

export function formatCliUsage() {
  return [
    `DriveDeck OS Siberia MBTiles 1.3 Builder (WebP q=${WEBP_QUALITY})`,
    '',
    'Usage:',
    '  node scripts/build_siberia_mbtiles.mjs [options]',
    '',
    'Options:',
    '  -h, --help                 Show this help text and exit 0',
    '  --doctor                   Inspect environment, proxy, archive SQLite health & pyramid continuity',
    '  --dry-run                  Print tile plan breakdown without writing or fetching',
    '  --verify-only              Verify SQLite header, schema allowlist, metadata, continuity & tiles',
    '  --allow-legacy-shipped     Permit frozen LEGAL-001 legacy plan/attribution with [WARN] on --verify-only/--doctor',
    '  --format <webp|png>        Target or expected tile format (default: existing DB or png)',
    '  --allow-mixed              Permit mixed WebP/PNG tiles (metadata format stays webp or png)',
    '  --allow-partial            Write archive when >0 tiles succeed (never overwrites with 0 tiles)',
    '  --tile-url <template>      Compliant self-hosted/licensed tile URL with {z}/{x}/{y}',
    '                             (or set DRIVEDECK_TILE_URL; OSMF public tile hosts are blocked)',
    '  --user-agent <string>      Custom versioned contact User-Agent header',
    `  --out <file.mbtiles>       Output/verify archive path (default: ${DEFAULT_OUTPUT_MBTILES})`,
    `  --cache <dir>              Out-of-repo tile cache dir (default: ${DEFAULT_LOCAL_CACHE})`,
    '',
    'Environment:',
    '  HTTP_PROXY / HTTPS_PROXY / NO_PROXY   Standard proxy settings (fail-closed if unreachable)',
    '  DRIVEDECK_TILE_URL                    Default compliant tile URL template',
    '  DRIVEDECK_TILE_USER_AGENT             Default User-Agent header',
    ''
  ].join('\n');
}

export function parseCliArgs(argv, env = process.env) {
  if (!Array.isArray(argv)) {
    throw new TypeError('argv must be an array of CLI arguments');
  }
  let help = false;
  let doctor = false;
  let dryRun = false;
  let verifyOnly = false;
  let allowLegacyShipped = false;
  let allowPartial = false;
  let allowMixed = false;
  let format = null;
  let outputMbtiles = DEFAULT_OUTPUT_MBTILES;
  let localCache = DEFAULT_LOCAL_CACHE;
  let tileUrl = null;
  let explicitUserAgent = null;

  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg === '--help' || arg === '-h') {
      help = true;
    } else if (arg === '--doctor') {
      doctor = true;
    } else if (arg === '--dry-run') {
      dryRun = true;
    } else if (arg === '--verify-only') {
      verifyOnly = true;
    } else if (arg === '--allow-legacy-shipped') {
      allowLegacyShipped = true;
    } else if (arg === '--allow-partial') {
      allowPartial = true;
    } else if (arg === '--allow-mixed') {
      allowMixed = true;
    } else if (arg === '--format') {
      const next = argv[i + 1];
      if (next !== 'webp' && next !== 'png') {
        throw new Error(`Invalid --format value '${next ?? '<none>'}' (expected 'webp' or 'png')`);
      }
      format = next;
      i++;
    } else if (arg === '--out') {
      const next = argv[i + 1];
      if (!next || next.trim() === '' || next.startsWith('-')) {
        throw new Error(`Missing or invalid path value after --out (got: ${next ?? '<none>'})`);
      }
      assertNotWindowsReservedPath(next, '--out');
      outputMbtiles = normalizeCliPath(next);
      i++;
    } else if (arg === '--cache') {
      const next = argv[i + 1];
      if (!next || next.trim() === '' || next.startsWith('-')) {
        throw new Error(`Missing or invalid directory value after --cache (got: ${next ?? '<none>'})`);
      }
      assertNotWindowsReservedPath(next, '--cache');
      localCache = normalizeCliPath(next);
      i++;
    } else if (arg === '--tile-url') {
      const next = argv[i + 1];
      if (!next || next.trim() === '' || next.startsWith('-')) {
        throw new Error(`Missing or invalid URL template after --tile-url (got: ${next ?? '<none>'})`);
      }
      tileUrl = validateTileUrlTemplate(next);
      i++;
    } else if (arg === '--user-agent') {
      const next = argv[i + 1];
      if (!next || next.trim() === '' || next.startsWith('-')) {
        throw new Error(`Missing or invalid value after --user-agent (got: ${next ?? '<none>'})`);
      }
      if (/[\r\n\x00]/.test(next)) {
        throw new Error('Disallowed control characters in --user-agent');
      }
      explicitUserAgent = next.trim();
      i++;
    } else {
      throw new Error(`Unknown CLI argument: ${arg} (run with --help for usage)`);
    }
  }

  // SEC-024: handle --help BEFORE validating DRIVEDECK_TILE_URL / DRIVEDECK_TILE_USER_AGENT env vars
  if (help) {
    return {
      help: true, doctor, dryRun, verifyOnly, allowLegacyShipped,
      allowPartial, allowMixed, format, outputMbtiles, localCache,
      tileUrl, userAgent: explicitUserAgent || USER_AGENT
    };
  }

  const modeCount = Number(doctor) + Number(verifyOnly) + Number(dryRun);
  if (modeCount > 1) {
    throw new Error('Cannot combine --doctor, --verify-only, and --dry-run (mutually exclusive options)');
  }

  let userAgent = explicitUserAgent;
  if (!userAgent) {
    const envUa = env.DRIVEDECK_TILE_USER_AGENT;
    if (envUa != null && String(envUa) !== '') {
      if (/[\r\n\x00]/.test(String(envUa))) {
        throw new Error('Disallowed control characters in DRIVEDECK_TILE_USER_AGENT');
      }
      userAgent = String(envUa).trim() || USER_AGENT;
    } else {
      userAgent = USER_AGENT;
    }
  }

  if (!tileUrl && env.DRIVEDECK_TILE_URL && String(env.DRIVEDECK_TILE_URL).trim() !== '') {
    tileUrl = validateTileUrlTemplate(String(env.DRIVEDECK_TILE_URL));
  }

  return {
    help, doctor, dryRun, verifyOnly, allowLegacyShipped,
    allowPartial, allowMixed, format, outputMbtiles, localCache, tileUrl, userAgent
  };
}
