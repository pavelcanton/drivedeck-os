import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';

const WIN_RESERVED_DEVICE_RE = /^(?:CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(?:\..*)?$/i;
const WIN_VALID_EXTENDED_DRIVE_RE = /^\\\\\?\\[A-Za-z]:\\/;
const WIN_STANDARD_DRIVE_RE = /^[A-Za-z]:\\/;
const TRANSIENT_RENAME_CODES = new Set(['EBUSY', 'EPERM', 'EACCES']);

export function syncSleepMs(ms) {
  if (!Number.isFinite(ms) || ms <= 0) return;
  const sab = new SharedArrayBuffer(4);
  Atomics.wait(new Int32Array(sab), 0, 0, Math.floor(ms));
}

export function toLongSafeFsPath(targetPath) {
  if (process.platform !== 'win32' || typeof targetPath !== 'string') return targetPath;
  if (targetPath.startsWith('\\\\?\\')) return targetPath;
  const resolved = path.resolve(targetPath);
  if (WIN_STANDARD_DRIVE_RE.test(resolved) && resolved.length >= 240) {
    return `\\\\?\\${resolved}`;
  }
  return resolved;
}

export function normalizeCliPath(rawPath) {
  if (process.platform === 'win32' && WIN_VALID_EXTENDED_DRIVE_RE.test(rawPath)) {
    return `\\\\?\\${path.resolve(rawPath.slice(4))}`;
  }
  return path.resolve(rawPath);
}

export function assertNotWindowsReservedPath(rawPath, flagName = 'path') {
  if (typeof rawPath !== 'string' || rawPath.trim() === '') {
    throw new Error(`Missing or invalid path value after ${flagName}`);
  }
  if (/^\\\\\.\\/.test(rawPath) || /^\/\/[.?]\//.test(rawPath)) {
    throw new Error(`Refusing Windows device namespace path for ${flagName}: ${rawPath}`);
  }
  let tail = rawPath;
  if (rawPath.startsWith('\\\\?\\')) {
    if (!WIN_VALID_EXTENDED_DRIVE_RE.test(rawPath)) {
      throw new Error(`Refusing non-drive Windows extended device namespace path for ${flagName}: ${rawPath}`);
    }
    tail = rawPath.slice(7); // Strip \\?\X:\
  } else if (/^[A-Za-z]:[\\/]/.test(rawPath)) {
    tail = rawPath.slice(3);
  } else if (/^[A-Za-z]:$/.test(rawPath)) {
    tail = '';
  }

  if (tail.includes(':')) {
    throw new Error(`Refusing illegal colon / NTFS ADS path segment in ${flagName}: ${rawPath}`);
  }

  const segments = tail.split(/[\\/]+/);
  for (const seg of segments) {
    if (!seg) continue;
    const beforeColon = seg.split(':')[0];
    const stripped = beforeColon.replace(/[. ]+$/, '');
    const beforeFirstDot = beforeColon.split('.')[0].replace(/[. ]+$/, '');
    if (
      WIN_RESERVED_DEVICE_RE.test(seg) ||
      WIN_RESERVED_DEVICE_RE.test(beforeColon) ||
      WIN_RESERVED_DEVICE_RE.test(stripped) ||
      WIN_RESERVED_DEVICE_RE.test(beforeFirstDot)
    ) {
      throw new Error(`Refusing Windows reserved device name '${seg}' in ${flagName}: ${rawPath}`);
    }
  }
}

export function assertNotSymlink(targetPath) {
  const fsPath = toLongSafeFsPath(targetPath);
  let st = null;
  try {
    st = fs.lstatSync(fsPath);
  } catch (err) {
    if (err && err.code === 'ENOENT') return null;
    throw err;
  }
  if (st.isSymbolicLink()) {
    throw new Error(`Refusing to operate on symlink: ${targetPath}`);
  }
  return st;
}

export function assertNoSymlinkAncestors(targetDir, stopAt = null) {
  const bareTarget = typeof targetDir === 'string' && targetDir.startsWith('\\\\?\\')
    ? targetDir.slice(4)
    : targetDir;
  const resolved = path.resolve(bareTarget);
  const stopResolved = stopAt != null
    ? path.resolve(String(stopAt).startsWith('\\\\?\\') ? String(stopAt).slice(4) : String(stopAt))
    : path.parse(resolved).root;
  const chain = [];
  let cur = resolved;
  while (true) {
    chain.push(cur);
    if (cur === stopResolved) break;
    const parent = path.dirname(cur);
    if (parent === cur) break;
    cur = parent;
  }
  chain.reverse();
  const root = path.parse(resolved).root;
  for (const segment of chain) {
    if (segment === root) continue;
    if (stopAt != null && segment === stopResolved) continue;
    const st = assertNotSymlink(segment);
    if (st == null) break;
  }
}

export function fsyncFile(filePath) {
  const fsPath = toLongSafeFsPath(filePath);
  let fd = null;
  try {
    fd = fs.openSync(fsPath, 'r+');
    fs.fsyncSync(fd);
  } finally {
    if (fd !== null) {
      try { fs.closeSync(fd); } catch { /* ignore */ }
    }
  }
}

export function fsyncDirBestEffort(dirPath) {
  let fd = null;
  try {
    fd = fs.openSync(toLongSafeFsPath(dirPath), 'r');
    fs.fsyncSync(fd);
  } catch {
    // Windows does not permit fsync on directory descriptors; best-effort on POSIX
  } finally {
    if (fd !== null) {
      try { fs.closeSync(fd); } catch { /* ignore */ }
    }
  }
}

function renameWithWindowsRetry(fromPath, toPath, maxAttempts = 8) {
  const fsFrom = toLongSafeFsPath(fromPath);
  const fsTo = toLongSafeFsPath(toPath);
  let lastErr = null;
  for (let attempt = 0; attempt < maxAttempts; attempt++) {
    try {
      fs.renameSync(fsFrom, fsTo);
      return;
    } catch (err) {
      lastErr = err;
      if (!err || !TRANSIENT_RENAME_CODES.has(err.code) || attempt === maxAttempts - 1) {
        throw err;
      }
      syncSleepMs(25 * (attempt + 1));
    }
  }
  throw lastErr;
}

export function replaceFileSafely(srcPath, destPath) {
  const destDir = path.dirname(destPath);
  assertNoSymlinkAncestors(destDir);
  const srcSt = assertNotSymlink(srcPath);
  if (!srcSt || !srcSt.isFile()) {
    throw new Error(`Source path is not a regular file: ${srcPath}`);
  }
  const destSt = assertNotSymlink(destPath);
  if (!destSt) {
    renameWithWindowsRetry(srcPath, destPath);
    fsyncDirBestEffort(destDir);
    return;
  }
  if (!destSt.isFile()) {
    throw new Error(`Destination path is not a regular file: ${destPath}`);
  }
  const backupPath = `${destPath}.${crypto.randomBytes(8).toString('hex')}.bak`;
  assertNotSymlink(backupPath);
  renameWithWindowsRetry(destPath, backupPath);
  try {
    renameWithWindowsRetry(srcPath, destPath);
  } catch (renameErr) {
    try {
      renameWithWindowsRetry(backupPath, destPath);
    } catch {
      // Best-effort restore
    }
    throw renameErr;
  }
  fsyncDirBestEffort(destDir);
  try {
    const bakFs = toLongSafeFsPath(backupPath);
    const bakSt = fs.lstatSync(bakFs);
    if (!bakSt.isSymbolicLink() && bakSt.isFile()) fs.unlinkSync(bakFs);
  } catch {
    // Non-fatal backup cleanup failure
  }
}

function parseLockOwnerPid(raw) {
  if (typeof raw !== 'string' || raw.trim() === '') return null;
  try {
    const parsed = JSON.parse(raw);
    if (parsed && Number.isInteger(parsed.pid) && parsed.pid > 0) {
      return parsed.pid;
    }
  } catch {
    // Fall back to legacy newline-delimited "<pid>\n<ts>\n" lockfile format
  }
  const nlIdx = raw.indexOf('\n');
  if (nlIdx > 0) {
    const firstLine = raw.slice(0, nlIdx).trim();
    if (/^\d+$/.test(firstLine)) {
      const pid = Number(firstLine);
      if (Number.isSafeInteger(pid) && pid > 0) return pid;
    }
  }
  return null;
}

function isPidAlive(pid) {
  if (!Number.isInteger(pid) || pid <= 0) return false;
  try {
    process.kill(pid, 0);
    return true;
  } catch (err) {
    // EPERM indicates the process exists (owned by another user/elevated session); ESRCH means dead
    return Boolean(err && err.code === 'EPERM');
  }
}

export async function acquireArchiveLock(destPath, { maxWaitMs = 15000, staleMs = 300000 } = {}) {
  const lockPath = `${destPath}.lock`;
  const lockFs = toLongSafeFsPath(lockPath);
  const deadline = Date.now() + maxWaitMs;
  while (true) {
    assertNotSymlink(lockPath);
    try {
      const lockToken = crypto.randomBytes(8).toString('hex');
      const lockPayload = JSON.stringify({ pid: process.pid, createdAt: Date.now(), token: lockToken }) + '\n';
      const fd = fs.openSync(lockFs, 'wx');
      try {
        fs.writeFileSync(fd, lockPayload, 'utf8');
        fs.fsyncSync(fd);
      } finally {
        fs.closeSync(fd);
      }
      const refreshMs = Math.max(1000, Math.min(30000, Math.floor(staleMs / 3)));
      const heartbeat = setInterval(() => {
        try {
          const now = new Date();
          fs.utimesSync(lockFs, now, now);
        } catch {
          // ignore if lockfile was already released
        }
      }, refreshMs);
      if (typeof heartbeat.unref === 'function') heartbeat.unref();

      let released = false;
      return {
        lockPath,
        release() {
          if (released) return;
          released = true;
          clearInterval(heartbeat);
          try {
            const st = fs.lstatSync(lockFs);
            if (!st.isSymbolicLink() && st.isFile()) fs.unlinkSync(lockFs);
          } catch {
            // ignore already-removed lockfile
          }
        }
      };
    } catch (err) {
      if (!err || err.code !== 'EEXIST') throw err;
      try {
        const st = fs.lstatSync(lockFs);
        if (!st.isSymbolicLink() && st.isFile()) {
          const ageMs = Date.now() - st.mtimeMs;
          let raw = '';
          try {
            raw = fs.readFileSync(lockFs, 'utf8');
          } catch {
            raw = '';
          }
          const ownerPid = parseLockOwnerPid(raw);
          if (ownerPid !== null) {
            if (!isPidAlive(ownerPid)) {
              fs.unlinkSync(lockFs);
              continue;
            }
          } else if (ageMs > staleMs) {
            fs.unlinkSync(lockFs);
            continue;
          }
        }
      } catch {
        // Lock disappeared concurrently; retry immediately
        continue;
      }
      if (Date.now() >= deadline) {
        throw new Error(`Timed out waiting for archive build lock: ${lockPath}`);
      }
      await new Promise((r) => setTimeout(r, 25));
    }
  }
}
