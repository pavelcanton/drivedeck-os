import crypto from 'node:crypto';
import fs from 'node:fs';
import http from 'node:http';
import https from 'node:https';
import net from 'node:net';
import path from 'node:path';
import tls from 'node:tls';

import {
  assertNoSymlinkAncestors,
  assertNotSymlink,
  renameWithWindowsRetry,
  toLongSafeFsPath
} from './paths.mjs';
import { osmYToTmsY } from './plan.mjs';
import {
  MAX_TILE_BYTES,
  detectTileFormat,
  isValidTileBuffer
} from './validators.mjs';

export const USER_AGENT = 'DriveDeckOS/3.0.4 (+https://github.com/pavelcanton/drivedeck-os)';
const FORBIDDEN_OSMF_HOST_RE = /^(?:[^.]+\.)*tile\.(?:openstreetmap\.(?:org|de)|osm\.org)$/i;
const MIN_RETRY_AFTER_SEC = 5;
const MAX_RETRY_AFTER_SEC = 300;
const TRANSIENT_CONNECT_CODES = new Set([
  'ECONNREFUSED',
  'EHOSTUNREACH',
  'ENETUNREACH',
  'ETIMEDOUT',
  'ECONNRESET',
  'ENOTFOUND',
  'EAI_AGAIN'
]);

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

function stripBrackets(hostname) {
  if (typeof hostname !== 'string') return '';
  if (hostname.startsWith('[') && hostname.endsWith(']')) {
    return hostname.slice(1, -1);
  }
  return hostname;
}

const BENIGN_HIDPI_PATH_RE = /^\/(?:[^@:\\]*\/)*[^@:\\]+@\d+(?:\.\d+)?x(?:\.[A-Za-z0-9]+)?$/;

function hasSpilledCredentialsInPath(rawBeforeQf, parsedPathname, allowHiDpiPath = false) {
  if (rawBeforeQf.includes('\\')) return true;
  if (!parsedPathname.includes('@')) return false;
  return !(allowHiDpiPath && BENIGN_HIDPI_PATH_RE.test(parsedPathname));
}

function hasCredentialSpillIntoQueryOrHash(trimmed, allowHiDpiPath = false) {
  const schemeSep = trimmed.indexOf('://');
  if (schemeSep < 0) return false;
  const qIdx = trimmed.indexOf('?', schemeSep + 3);
  const hIdx = trimmed.indexOf('#', schemeSep + 3);
  const firstQf = qIdx >= 0 && hIdx >= 0 ? Math.min(qIdx, hIdx) : Math.max(qIdx, hIdx);
  if (firstQf < 0) return false;
  const afterQf = trimmed.slice(firstQf);
  if (!afterQf.includes('@')) return false;
  const beforeQf = trimmed.slice(0, firstQf);
  const beforeQfRest = trimmed.slice(schemeSep + 3, firstQf);
  if (!beforeQfRest.includes('/') || beforeQfRest.includes('\\')) return true;
  try {
    const parsedBeforeQf = new URL(beforeQf);
    if (parsedBeforeQf.username || parsedBeforeQf.password) return true;
    if (parsedBeforeQf.pathname.includes(':')) return true;
    if (hasSpilledCredentialsInPath(beforeQf, parsedBeforeQf.pathname, allowHiDpiPath)) return true;
    if (!allowHiDpiPath && parsedBeforeQf.pathname !== '/' && parsedBeforeQf.pathname !== '') return true;
    return false;
  } catch {
    return true;
  }
}

export function redactUrlForLog(rawUrl, options = {}) {
  if (typeof rawUrl !== 'string') return '';
  const trimmed = rawUrl.trim();
  if (!trimmed) return '';
  const allowHiDpiPath = Boolean(options && options.allowHiDpiPath);

  // Step 1: Isolate query/fragment FIRST so nothing after '?' or '#' can EVER leak (including
  // emails/tokens in ?contact=ops@example.com&api_key=SECRET or #ops@corp&token=SECRET).
  const qIdx = trimmed.indexOf('?');
  const hIdx = trimmed.indexOf('#');
  const firstQf = qIdx >= 0 && hIdx >= 0 ? Math.min(qIdx, hIdx) : Math.max(qIdx, hIdx);
  const beforeQf = firstQf >= 0 ? trimmed.slice(0, firstQf) : trimmed;
  const afterQf = firstQf >= 0 ? trimmed.slice(firstQf) : '';
  let qfSuffix = '';
  if (afterQf.startsWith('#')) {
    qfSuffix = '#<redacted>';
  } else if (afterQf.startsWith('?')) {
    qfSuffix = afterQf.includes('#') ? '?<redacted>#<redacted>' : '?<redacted>';
  }

  // Step 2: Handle scheme-less URLs (e.g. 'alice:Secret@proxy.corp:8080' or 'socks5:alice:Secret@proxy.corp:1080').
  const schemeSep = beforeQf.indexOf('://');
  if (schemeSep < 0) {
    const lastAt = beforeQf.lastIndexOf('@');
    if (lastAt >= 0) {
      return `***@${beforeQf.slice(lastAt + 1)}${qfSuffix}`;
    }
    if (afterQf.includes('@') || beforeQf.includes(':') || beforeQf.includes('\\')) {
      return `***${qfSuffix}`;
    }
    return `${beforeQf}${qfSuffix}`;
  }

  const prefix = beforeQf.slice(0, schemeSep + 3);
  const rest = beforeQf.slice(schemeSep + 3);

  // Step 3: If '?' or '#' appeared inside credentials BEFORE '@host' (including combined '/' or '\' + '?'/'#',
  // e.g. 'http://alice:p/ss?wd@proxy:8080', 'http://DOMAIN\alice:NtlmPass?x@proxy:8080',
  // 'http://DOMAIN/alice:Secret?x=@proxy:8080'), fail closed to '${prefix}***${qfSuffix}'.
  if (hasCredentialSpillIntoQueryOrHash(trimmed, allowHiDpiPath)) {
    return `${prefix}***${qfSuffix}`;
  }

  // Step 4: Try structured WHATWG URL parsing on beforeQf; keep benign HiDPI '@2x' paths intact ONLY when
  // allowHiDpiPath is explicitly enabled for tile templates, while falling back to fail-closed redaction on
  // any spilled credentials (DOMAIN/user:pass@host, alice\pass@host, alice:p@ss/slash@host, proxy path ':', or invalid ports).
  try {
    const u = new URL(beforeQf);
    const hasCanonicalSep = beforeQf.toLowerCase().startsWith(`${u.protocol.toLowerCase()}//`);
    const hasSuspiciousProxyPath = !allowHiDpiPath && u.pathname.includes(':');
    if (hasCanonicalSep && !hasSuspiciousProxyPath && !hasSpilledCredentialsInPath(beforeQf, u.pathname, allowHiDpiPath)) {
      const auth = (u.username || u.password) ? '***@' : '';
      return `${u.protocol}//${auth}${u.host}${u.pathname}${qfSuffix}`;
    }
  } catch {
    // Fall through to fail-closed malformed authority/userinfo redaction below.
  }

  const lastAt = rest.lastIndexOf('@');
  if (lastAt >= 0) {
    return `${prefix}***@${rest.slice(lastAt + 1)}${qfSuffix}`;
  }
  // Fail closed whenever structured URL parsing failed or spilled-credential checks fired without an '@' in rest.
  return `${prefix}***${qfSuffix}`;
}

function validateProxyUserinfo(parsed, label, rawUrl) {
  if (!parsed.username && !parsed.password) return;
  try {
    decodeURIComponent(parsed.username || '');
    decodeURIComponent(parsed.password || '');
  } catch {
    const err = new Error(`Malformed percent-encoding in proxy credentials (${label}): '${redactUrlForLog(rawUrl)}'`);
    err.isProxyError = true;
    err.isFatalProxyError = true;
    throw err;
  }
}

export function isConnectFailureError(err) {
  if (!err) return false;
  if (err.isProxyError) return true;
  if (err.code && TRANSIENT_CONNECT_CODES.has(err.code)) return true;
  return /socket timeout|total request timeout|ECONNREFUSED|ENOTFOUND|EHOSTUNREACH|ENETUNREACH/i.test(
    String(err.message || '')
  );
}

export function validateTileUrlTemplate(template) {
  if (typeof template !== 'string' || template.trim() === '') {
    throw new Error('Missing or empty tile URL template for --tile-url');
  }
  if (/[\x00-\x1F\x7F]/.test(template)) {
    throw new Error(`Invalid ASCII control characters in --tile-url: '${redactUrlForLog(template.replace(/[\x00-\x1F\x7F]/g, '?'), { allowHiDpiPath: true })}'`);
  }
  const trimmed = template.trim();
  if (!trimmed.includes('{z}') || !trimmed.includes('{x}') || !trimmed.includes('{y}')) {
    throw new Error(`--tile-url must include {z}, {x}, and {y} placeholders (got: ${redactUrlForLog(trimmed, { allowHiDpiPath: true })})`);
  }
  const sample = trimmed.replaceAll('{z}', '6').replaceAll('{x}', '45').replaceAll('{y}', '20');
  if (!sample.includes('://')) {
    throw new Error(`--tile-url must use https:// or http:// (got: ${redactUrlForLog(trimmed, { allowHiDpiPath: true })})`);
  }
  let parsed;
  try {
    parsed = new URL(sample);
  } catch {
    throw new Error(`Invalid URL in --tile-url: ${redactUrlForLog(trimmed, { allowHiDpiPath: true })}`);
  }
  if (parsed.protocol !== 'https:' && parsed.protocol !== 'http:') {
    throw new Error(`--tile-url must use https:// or http:// (got: ${redactUrlForLog(trimmed, { allowHiDpiPath: true })})`);
  }
  const qIdx = sample.indexOf('?');
  const hIdx = sample.indexOf('#');
  const firstQf = qIdx >= 0 && hIdx >= 0 ? Math.min(qIdx, hIdx) : Math.max(qIdx, hIdx);
  const sampleBeforeQf = firstQf >= 0 ? sample.slice(0, firstQf) : sample;
  if (hasCredentialSpillIntoQueryOrHash(sample, true) || hasSpilledCredentialsInPath(sampleBeforeQf, parsed.pathname, true)) {
    throw new Error(`Invalid URL in --tile-url: ${redactUrlForLog(trimmed, { allowHiDpiPath: true })}`);
  }
  const host = stripBrackets(parsed.hostname.toLowerCase()).replace(/\.$/, '');
  if (FORBIDDEN_OSMF_HOST_RE.test(host)) {
    throw new Error(
      `Refusing bulk download from OSMF public tile server '${host}' per OSMF Tile Usage Policy (https://operations.osmfoundation.org/policies/tiles/). Use a self-hosted PBF-rendered or compliant tile server via --tile-url, or supply local tiles via --cache.`
    );
  }
  return trimmed;
}

export function validateProxyEnv(env = process.env) {
  const vars = ['HTTPS_PROXY', 'https_proxy', 'HTTP_PROXY', 'http_proxy'];
  const seenWin = new Set();
  const configured = [];
  for (const name of vars) {
    if (process.platform === 'win32') {
      const upper = name.toUpperCase();
      if (seenWin.has(upper)) continue;
    }
    const raw = env[name];
    if (raw == null || String(raw).trim() === '') continue;
    if (process.platform === 'win32') {
      seenWin.add(name.toUpperCase());
    }
    const trimmed = String(raw).trim();
    if (!trimmed.includes('://')) {
      const err = new Error(`Invalid proxy URL configured in ${name}: '${redactUrlForLog(trimmed)}'`);
      err.isProxyError = true;
      err.isFatalProxyError = true;
      throw err;
    }
    let parsed;
    try {
      parsed = new URL(trimmed);
    } catch {
      const err = new Error(`Invalid proxy URL configured in ${name}: '${redactUrlForLog(trimmed)}'`);
      err.isProxyError = true;
      err.isFatalProxyError = true;
      throw err;
    }
    if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') {
      const err = new Error(`Unsupported proxy protocol '${parsed.protocol}' in ${name}: '${redactUrlForLog(trimmed)}'`);
      err.isProxyError = true;
      err.isFatalProxyError = true;
      throw err;
    }
    if (
      trimmed.includes('\\') ||
      parsed.pathname.includes('@') ||
      parsed.pathname.includes(':') ||
      hasCredentialSpillIntoQueryOrHash(trimmed, false)
    ) {
      const err = new Error(`Invalid proxy URL configured in ${name}: '${redactUrlForLog(trimmed)}'`);
      err.isProxyError = true;
      err.isFatalProxyError = true;
      throw err;
    }
    validateProxyUserinfo(parsed, name, trimmed);
    configured.push({ name, url: redactUrlForLog(trimmed) });
  }
  return configured;
}

export function resolveProxyForUrl(targetUrl, env = process.env) {
  const target = new URL(targetUrl);
  const host = stripBrackets(target.hostname.toLowerCase());
  const port = target.port || (target.protocol === 'https:' ? '443' : '80');
  const noProxyRaw = String(env.NO_PROXY ?? env.no_proxy ?? '').trim();
  if (noProxyRaw !== '') {
    for (const part of noProxyRaw.split(',')) {
      const rule = part.trim().toLowerCase();
      if (!rule) continue;
      if (rule === '*') return null;
      let ruleHost = rule;
      let rulePort = '';
      if (rule.startsWith('[')) {
        const closeIdx = rule.indexOf(']');
        if (closeIdx > 0) {
          ruleHost = rule.slice(1, closeIdx);
          if (rule[closeIdx + 1] === ':') rulePort = rule.slice(closeIdx + 2);
        }
      } else {
        const colonCount = (rule.match(/:/g) || []).length;
        if (colonCount >= 2) {
          // Unbracketed IPv6 literal (e.g., "::1" or "fe80::1"): do not split on last colon
          ruleHost = rule;
          rulePort = '';
        } else if (colonCount === 1) {
          const colonIdx = rule.indexOf(':');
          if (colonIdx > 0 && /^\d+$/.test(rule.slice(colonIdx + 1))) {
            ruleHost = rule.slice(0, colonIdx);
            rulePort = rule.slice(colonIdx + 1);
          }
        }
      }
      if (rulePort && rulePort !== port) continue;
      if (ruleHost.includes(':')) {
        if (host === ruleHost) return null;
      } else if (ruleHost.startsWith('.')) {
        const bare = ruleHost.slice(1);
        if (host === bare || host.endsWith(ruleHost)) return null;
      } else if (host === ruleHost || host.endsWith(`.${ruleHost}`)) {
        return null;
      }
    }
  }
  const rawProxy = target.protocol === 'https:'
    ? (env.HTTPS_PROXY || env.https_proxy || env.HTTP_PROXY || env.http_proxy || '')
    : (env.HTTP_PROXY || env.http_proxy || '');
  const trimmed = String(rawProxy).trim();
  if (!trimmed) return null;
  if (!trimmed.includes('://')) {
    const err = new Error(`Invalid proxy URL configured in HTTP_PROXY/HTTPS_PROXY: '${redactUrlForLog(trimmed)}'`);
    err.isProxyError = true;
    err.isFatalProxyError = true;
    throw err;
  }
  let parsedProxy;
  try {
    parsedProxy = new URL(trimmed);
  } catch {
    const err = new Error(`Invalid proxy URL configured in HTTP_PROXY/HTTPS_PROXY: '${redactUrlForLog(trimmed)}'`);
    err.isProxyError = true;
    err.isFatalProxyError = true;
    throw err;
  }
  if (parsedProxy.protocol !== 'http:' && parsedProxy.protocol !== 'https:') {
    const err = new Error(`Unsupported proxy protocol '${parsedProxy.protocol}' in '${redactUrlForLog(trimmed)}'`);
    err.isProxyError = true;
    err.isFatalProxyError = true;
    throw err;
  }
  if (
    trimmed.includes('\\') ||
    parsedProxy.pathname.includes('@') ||
    parsedProxy.pathname.includes(':') ||
    hasCredentialSpillIntoQueryOrHash(trimmed, false)
  ) {
    const err = new Error(`Invalid proxy URL configured in HTTP_PROXY/HTTPS_PROXY: '${redactUrlForLog(trimmed)}'`);
    err.isProxyError = true;
    err.isFatalProxyError = true;
    throw err;
  }
  validateProxyUserinfo(parsedProxy, 'HTTP_PROXY/HTTPS_PROXY', trimmed);
  return trimmed;
}

export function parseRetryAfterMs(headerVal, nowMs = Date.now()) {
  if (headerVal == null) return null;
  const raw = Array.isArray(headerVal) ? String(headerVal[0] ?? '') : String(headerVal);
  const trimmed = raw.trim();
  if (!trimmed) return null;
  if (/^\d+$/.test(trimmed)) {
    if (/^0+$/.test(trimmed)) return null;
    const parsed = Number(trimmed);
    if (!Number.isFinite(parsed) || parsed > MAX_RETRY_AFTER_SEC) {
      return MAX_RETRY_AFTER_SEC * 1000;
    }
    const clampedSec = Math.max(MIN_RETRY_AFTER_SEC, Math.floor(parsed));
    return clampedSec * 1000;
  }
  if (!/^[A-Za-z]{3},?\s/.test(trimmed)) return null;
  const dateMs = Date.parse(trimmed);
  if (!Number.isFinite(dateMs)) return null;
  const deltaSec = Math.ceil((dateMs - nowMs) / 1000);
  if (deltaSec <= 0) return null;
  const clampedSec = Math.max(MIN_RETRY_AFTER_SEC, Math.min(MAX_RETRY_AFTER_SEC, deltaSec));
  return clampedSec * 1000;
}

export function readExistingTile(z, x, y, existingDbStmt, localCache, preferredFormat, allowMixed = false) {
  const roots = Array.isArray(localCache) ? localCache : [localCache];
  const tryReadDb = () => {
    if (!existingDbStmt) return null;
    try {
      const row = existingDbStmt.get(z, x, osmYToTmsY(y, z));
      if (row && row.tile_data) {
        const buf = Buffer.from(row.tile_data);
        if (isValidTileBuffer(buf)) return buf;
      }
    } catch {
      // Corrupt row or unreadable DB entry: skip cleanly
    }
    return null;
  };
  const tryReadCache = (exts) => {
    for (const ext of exts) {
      for (const root of roots) {
        if (!root) continue;
        const p = path.join(root, `${z}`, `${x}`, `${y}.${ext}`);
        try {
          // SEC-015: validate --cache root and ALL tile ancestors against symlinks/junctions
          assertNoSymlinkAncestors(path.dirname(p));
          const st = assertNotSymlink(p);
          if (!st || !st.isFile() || st.size <= 0 || st.size > MAX_TILE_BYTES) continue;
          const buf = fs.readFileSync(toLongSafeFsPath(p));
          if (detectTileFormat(buf) === ext) return buf;
        } catch {
          // Missing, symlinked, or unreadable cache tile: fail closed for this cache entry
        }
      }
    }
    return null;
  };

  if (preferredFormat === 'webp') {
    const dbTile = tryReadDb();
    if (dbTile && detectTileFormat(dbTile) === 'webp') return dbTile;
    const cachedWebp = tryReadCache(['webp']);
    if (cachedWebp) return cachedWebp;
    if (dbTile) return dbTile;
    return tryReadCache(['png']);
  }
  const cachedPng = tryReadCache(['png']);
  if (cachedPng) return cachedPng;
  const dbTile = tryReadDb();
  if (dbTile && detectTileFormat(dbTile) === 'png') return dbTile;
  if (allowMixed) {
    const cachedWebp = tryReadCache(['webp']);
    if (cachedWebp) return cachedWebp;
    if (dbTile && detectTileFormat(dbTile) === 'webp') return dbTile;
  }
  return null;
}

export function persistTileToCache(buf, z, x, y, localCache) {
  if (!Number.isInteger(z) || z < 0 || z > 22 || !Number.isInteger(x) || x < 0 || !Number.isInteger(y) || y < 0) {
    const err = new Error(`Refusing to cache tile with invalid coordinates ${z}/${x}/${y}`);
    err.isLocalCacheError = true;
    throw err;
  }
  const tileFmt = detectTileFormat(buf);
  if (tileFmt !== 'png' && tileFmt !== 'webp') {
    const err = new Error(`Refusing to cache invalid tile payload for ${z}/${x}/${y}`);
    err.isLocalCacheError = true;
    throw err;
  }
  const dir = path.join(localCache, `${z}`, `${x}`);
  const target = path.join(dir, `${y}.${tileFmt}`);
  const tmp = `${target}.${crypto.randomBytes(8).toString('hex')}.tmp`;
  try {
    assertNoSymlinkAncestors(dir);
    fs.mkdirSync(toLongSafeFsPath(dir), { recursive: true });
    assertNoSymlinkAncestors(dir);
    assertNotSymlink(target);
    fs.writeFileSync(toLongSafeFsPath(tmp), buf, { flag: 'wx' });
    assertNotSymlink(target);
    renameWithWindowsRetry(tmp, target);
  } catch (ioErr) {
    if (!ioErr || ioErr.code !== 'EEXIST') {
      try {
        const tmpFs = toLongSafeFsPath(tmp);
        const tmpSt = fs.lstatSync(tmpFs);
        if (!tmpSt.isSymbolicLink() && tmpSt.isFile()) fs.unlinkSync(tmpFs);
      } catch {
        // ignore cleanup failure when tmp was never created
      }
    }
    ioErr.isLocalCacheError = true;
    throw ioErr;
  }
}

function buildBasicAuthHeader(parsedUrl, label = 'URL', rawUrl = '') {
  if (!parsedUrl || (!parsedUrl.username && !parsedUrl.password)) return null;
  let user;
  let pass;
  try {
    user = decodeURIComponent(parsedUrl.username || '');
    pass = decodeURIComponent(parsedUrl.password || '');
  } catch {
    throw new Error(`Malformed percent-encoding in ${label} credentials: '${redactUrlForLog(rawUrl || parsedUrl.href, { allowHiDpiPath: true })}'`);
  }
  return `Basic ${Buffer.from(`${user}:${pass}`, 'utf8').toString('base64')}`;
}

function buildProxyAuthHeader(proxyParsed) {
  return buildBasicAuthHeader(proxyParsed, 'proxy');
}

function attachTileResponseHandlers(req, res, z, x, y, finishResolve, finishReject, isSettled) {
  if (res.statusCode !== 200) {
    const err = new Error(`HTTP ${res.statusCode} for ${z}/${x}/${y}`);
    err.statusCode = res.statusCode;
    if (res.statusCode === 407) {
      err.isProxyError = true;
      err.isFatalProxyError = true;
    }
    if (res.statusCode === 429 || res.statusCode === 503) {
      err.retryAfterMs = parseRetryAfterMs(res.headers['retry-after']);
    }
    // BUG-016: destroy rejected response/request immediately so slow/endless error streams never leak sockets or outlive totalTimeoutMs.
    res.destroy();
    req.destroy();
    finishReject(err);
    return;
  }
  const contentType = res.headers['content-type'];
  if (contentType && !/^(?:image\/|application\/octet-stream\b)/i.test(String(contentType).trim())) {
    const ctErr = new Error(`Unexpected content-type '${contentType}' for ${z}/${x}/${y}`);
    res.destroy();
    req.destroy();
    finishReject(ctErr);
    return;
  }
  const chunks = [];
  let total = 0;
  res.on('data', (c) => {
    total += c.length;
    if (total > MAX_TILE_BYTES) {
      const sizeErr = new Error(`Response exceeded ${MAX_TILE_BYTES} B for ${z}/${x}/${y}`);
      req.destroy(sizeErr);
      finishReject(sizeErr);
      return;
    }
    chunks.push(c);
  });
  res.on('error', (err) => finishReject(err));
  res.on('close', () => {
    if (!isSettled() && !res.complete) {
      finishReject(new Error(`Truncated HTTP response for ${z}/${x}/${y}`));
    }
  });
  res.on('end', () => {
    const buf = Buffer.concat(chunks);
    // Online HTTP download accepts native WebP or valid PNG (rejecting known HTTP throttle stubs)
    if (detectTileFormat(buf, { rejectHttpStubs: true }) === null) {
      finishReject(new Error(`Rejected invalid/stub tile (${buf.length} B) for ${z}/${x}/${y}`));
      return;
    }
    finishResolve(buf);
  });
}

export function fetchUrl(url, z, x, y, httpsAgent, userAgent = USER_AGENT, env = process.env, opts = {}) {
  const socketTimeoutMs = Number.isFinite(opts?.socketTimeoutMs) && opts.socketTimeoutMs > 0 ? opts.socketTimeoutMs : 7000;
  const totalTimeoutMs = Number.isFinite(opts?.totalTimeoutMs) && opts.totalTimeoutMs > 0 ? opts.totalTimeoutMs : 15000;
  let proxyUrl = null;
  let proxyParsed = null;
  let proxyAuthHeader = null;
  try {
    proxyUrl = resolveProxyForUrl(url, env);
    if (proxyUrl) {
      proxyParsed = new URL(proxyUrl);
      proxyAuthHeader = buildProxyAuthHeader(proxyParsed);
    }
  } catch (err) {
    err.isProxyError = true;
    err.isFatalProxyError = true;
    return Promise.reject(err);
  }
  const target = new URL(url);
  let targetAuthHeader = null;
  try {
    targetAuthHeader = buildBasicAuthHeader(target, 'target URL', url);
  } catch (err) {
    return Promise.reject(err);
  }
  const sanitizedTargetUrl = `${target.protocol}//${target.host}${target.pathname}${target.search}`;
  const headers = {
    'User-Agent': userAgent,
    'Accept': 'image/webp,image/png,image/*;q=0.8'
  };

  return new Promise((resolve, reject) => {
    let settled = false;
    let totalTimer = null;
    let activeReq = null;
    let activeSocket = null;
    let closeSocketOnResolve = false;

    const finishResolve = (val) => {
      if (settled) return;
      settled = true;
      if (totalTimer) clearTimeout(totalTimer);
      if (closeSocketOnResolve && activeSocket && !activeSocket.destroyed) {
        activeSocket.destroy();
      }
      resolve(val);
    };
    const finishReject = (err) => {
      if (settled) return;
      settled = true;
      if (totalTimer) clearTimeout(totalTimer);
      if (activeSocket && !activeSocket.destroyed) activeSocket.destroy();
      reject(err);
    };

    totalTimer = setTimeout(() => {
      const deadlineErr = new Error(`Total request timeout (${Math.round(totalTimeoutMs / 1000)}s) for ${z}/${x}/${y}`);
      if (proxyUrl) deadlineErr.isProxyError = true;
      if (activeReq) activeReq.destroy(deadlineErr);
      finishReject(deadlineErr);
    }, totalTimeoutMs);
    if (typeof totalTimer.unref === 'function') totalTimer.unref();

    const wireReq = (req, markProxyError) => {
      activeReq = req;
      req.on('timeout', () => {
        const idleErr = new Error(`Socket timeout for ${z}/${x}/${y}`);
        if (markProxyError) idleErr.isProxyError = true;
        req.destroy(idleErr);
        finishReject(idleErr);
      });
      req.on('error', (err) => {
        if (markProxyError) err.isProxyError = true;
        finishReject(err);
      });
    };

    if (proxyUrl) {
      const proxy = proxyParsed;
      const proxyTransport = proxy.protocol === 'https:' ? https : http;
      const proxyPort = Number(proxy.port || (proxy.protocol === 'https:' ? 443 : 80));
      const proxyAuth = proxyAuthHeader;
      const proxyHost = stripBrackets(proxy.hostname);
      if (target.protocol === 'http:') {
        const reqHeaders = { ...headers, Host: target.host };
        if (targetAuthHeader) reqHeaders['Authorization'] = targetAuthHeader;
        if (proxyAuth) reqHeaders['Proxy-Authorization'] = proxyAuth;
        const req = proxyTransport.request({
          hostname: proxyHost,
          port: proxyPort,
          method: 'GET',
          path: sanitizedTargetUrl,
          family: 4,
          timeout: socketTimeoutMs,
          headers: reqHeaders
        }, (res) => attachTileResponseHandlers(req, res, z, x, y, finishResolve, finishReject, () => settled));
        wireReq(req, true);
        req.end();
        return;
      }
      // HTTPS target via HTTP CONNECT tunnel
      const targetPort = Number(target.port || 443);
      const targetHost = stripBrackets(target.hostname);
      const authority = `${target.hostname}:${targetPort}`;
      const connectHeaders = { Host: authority };
      if (proxyAuth) connectHeaders['Proxy-Authorization'] = proxyAuth;
      const connectReq = proxyTransport.request({
        hostname: proxyHost,
        port: proxyPort,
        method: 'CONNECT',
        path: authority,
        family: 4,
        timeout: socketTimeoutMs,
        headers: connectHeaders
      });
      wireReq(connectReq, true);
      connectReq.on('connect', (res, socket, head) => {
        if (settled) {
          socket.destroy();
          return;
        }
        activeSocket = socket;
        closeSocketOnResolve = true;
        if (res.statusCode !== 200) {
          socket.destroy();
          const pErr = new Error(`Proxy CONNECT failed with HTTP ${res.statusCode} for ${authority}`);
          pErr.isProxyError = true;
          if (res.statusCode === 407) pErr.isFatalProxyError = true;
          finishReject(pErr);
          return;
        }
        if (head && head.length > 0) {
          socket.unshift(head);
        }
        const tlsOpts = { socket, host: targetHost };
        // RFC 6066 §3 forbids IP literals in TLS SNI servername
        if (!net.isIP(targetHost)) {
          tlsOpts.servername = targetHost;
        }
        if (httpsAgent && httpsAgent.options && httpsAgent.options.ca) {
          tlsOpts.ca = httpsAgent.options.ca;
        }
        const tlsSocket = tls.connect(tlsOpts);
        activeSocket = tlsSocket;
        tlsSocket.on('error', (err) => finishReject(err));
        // NOTE: agent MUST be undefined (not false) so Node invokes createConnection() over tlsSocket
        // rather than constructing a fresh https.Agent that bypasses the CONNECT tunnel.
        const innerHeaders = targetAuthHeader ? { ...headers, Authorization: targetAuthHeader } : headers;
        const innerReq = https.request({
          hostname: targetHost,
          port: targetPort,
          method: 'GET',
          path: `${target.pathname}${target.search}`,
          headers: innerHeaders,
          createConnection: () => tlsSocket,
          agent: undefined,
          timeout: socketTimeoutMs
        }, (innerRes) => attachTileResponseHandlers(innerReq, innerRes, z, x, y, finishResolve, finishReject, () => settled));
        wireReq(innerReq, false);
        innerReq.end();
      });
      connectReq.end();
      return;
    }

    const transport = target.protocol === 'http:' ? http : https;
    const reqOpts = {
      family: 4,
      timeout: socketTimeoutMs,
      headers
    };
    if (target.protocol === 'https:') reqOpts.agent = httpsAgent;
    const req = transport.get(url, reqOpts, (res) =>
      attachTileResponseHandlers(req, res, z, x, y, finishResolve, finishReject, () => settled)
    );
    wireReq(req, false);
  });
}

export async function downloadTile(z, x, y, localCache, httpsAgent, opts = {}) {
  const validatedTemplate = validateTileUrlTemplate(opts.tileUrl);
  const userAgent = opts.userAgent || USER_AGENT;
  const env = opts.env || process.env;
  const url = validatedTemplate
    .replaceAll('{z}', String(z))
    .replaceAll('{x}', String(x))
    .replaceAll('{y}', String(y));

  let fetchedBuf = null;
  let lastErr = null;
  for (let attempt = 0; attempt < 3; attempt++) {
    try {
      fetchedBuf = await fetchUrl(url, z, x, y, httpsAgent, userAgent, env);
      break;
    } catch (e) {
      lastErr = e;
      if (e && e.isProxyError) {
        throw e;
      }
      if (attempt < 2) {
        if (e && (e.statusCode === 429 || e.statusCode === 503)) {
          const waitMs = Number.isFinite(e.retryAfterMs) ? e.retryAfterMs : 1500 * (attempt + 1);
          await sleep(waitMs);
        } else {
          await sleep(500 * (attempt + 1));
        }
      }
    }
  }
  if (!fetchedBuf) {
    throw lastErr || new Error(`Failed to download ${z}/${x}/${y}`);
  }
  persistTileToCache(fetchedBuf, z, x, y, localCache);
  return fetchedBuf;
}
