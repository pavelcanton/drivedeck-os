# DriveDeck OS v3.0.4 — Full Audit, Hardening, Perf & Cockpit UX Spec

**Date:** 2026-11-30
**Baseline:** `HEAD a33d703` (`v3.0.3`, `versionCode = 7`, 77 main `.kt`, 70 test `.kt` / 988 JVM + 207 Pester = 1,195 tests)
**Target Release:** `v3.0.4` (`versionCode = 8`, package `tools.hulauncher`, same signing cert `cf18fdc6...01da`)
**Target Hardware:** YT5760B (`AutoChips AC8259SV`, 32-bit `armeabi-v7a`, Android 9.0 Pie core spoofing SDK 29, `ro.config.low_ram=true`, 3.0 GiB DRAM, 64 GB eMMC, `1280×720 @ 213 dpi`, net UI height `~414.75 dp` above 82 px EasyRemind navbar, PowerVR GE8320 GPU)

---

## 1. Intent & Why

Fresh 4-scout read-only reconnaissance on `v3.0.3` (`a33d703`) uncovered:
1. A broken GitHub Actions CI (`test-and-lint` fails in 19 s due to overbroad signing guard matching non-signing AGP tasks).
2. Real Android 9 Pie security & correctness gaps (`SQLite 3.22.0` ignoring `PRAGMA trusted_schema=OFF` + `sqlite_master` / TOCTOU on external MBTiles; Pie `com.android.okhttp` pre-TLS TCP & missing `pinnedSet` checks in 3 `createSocket` overloads; API 26–27 `Icon` bypass).
3. Real in-car runtime bugs (Safety Co-Pilot tied to UI lifecycle so fatigue resets & chimes stop while navigating in Yandex Maps/ZLink; media resume dropped after BT takeover; Main-thread disk I/O + lock contention on `clearRoute()`; ELM327 `LV RESET` mid-cycle false PID disable).
4. Measurable YT5760B RAM/startup/tooling waste (`TileRepository.reusePool` pinning `1.28 MiB` dead RAM offline on Pie; compressed `classes.dex` duplicating `2.67 MiB` `.vdex` dirty pages; `baseline-prof.txt` missing `S` startup on default skin `AmbientHorizonScreenKt` + 18 stale R8-inlined rules; `build_siberia_mbtiles.mjs` rejecting the shipped WebP map DB; silent empty-profile `speed-profile` in `tools/bench/`).
5. On-road cockpit UX friction (crammed 8-button `11.5sp` dock duplicating controls already on cards; `<44dp` tap zones on radio/media/OBD/map pills; `SavedPlacesOverlay` ~18dp `BasicTextField` hit target + stuck Pie IME; inverted `"≤108"` copy vs `>= 108` logic; raw `"☕"` emoji under `EmojiSupportMatch.None`; bright toasts glaring over `#000000` `NightHighwayOverlay` during Day).
6. Test/verification blind spots (0 runtime tests on `TileRepository` 5-tier load/evict/night-flip, `MbtilesReader`, `MediaNotificationListener`, background `SafetyCoPilot`; 37 `Thread.sleep` waits; no JaCoCo branch-coverage measurement).

## 2. Goals, Non-Goals & Anti-Goals

### Goals
- **CI Green & Secure:** Restore GitHub Actions `test-and-lint` + `bench-tests` to 100% green, pin PSGallery modules, eliminate Pie SQLite/OkHttp/Icon attack vectors.
- **Background-Safe Driving Co-Pilot & Audio:** Move Safety Co-Pilot out of UI into a process-scoped service runtime so chimes and fatigue tracking keep working while Yandex Maps / ZLink are in foreground; fix BT resume drop and ELM327 crank reset.
- **Leaner & Faster YT5760B Footprint:** Reclaim `1.28 MiB` dead `reusePool` RAM offline, enable `packaging { dex { useLegacyPackaging = false } }` (`-2.67 MiB` dirty RAM / direct-mmap cold boot on Pie), fix `baseline-prof.txt` Frame-1 `S` coverage for `AmbientHorizonScreenKt`, repair WebP support in `build_siberia_mbtiles.mjs`, harden `tools/bench/*.ps1`.
- **Glanceable, Road-Safe Cockpit UX:** Clean 6-button `13.5sp` dock (`AmbientHorizonScreen` & `NightDriveScreen`), invisible `>= 44dp` touch targets on all compact controls, non-blocking **Drive-Lock** toggle (`hideEditControlsWhileDriving`, default ON), long-press `★` on map → 1-tap Route Home, fix IME/copy/emoji/glare/alignment/drag-quantization defects.
- **Hardcore Verification:** Add JaCoCo branch coverage (`>= 95%` on pure-JVM core), close runtime test gaps, eliminate brittle `Thread.sleep` waits, enforce **Double Independent Court (`2/2 APPROVE`) on EVERY wave** + **Supreme Double Court** over the entire release diff + live `1280×720` AVD verification.

### Non-Goals
- No third-party runtime dependencies added to APK (keep pure-DEX, 0 `.so`, 0 Material3, 0 WebView, 0 Google Play Services).
- No wholesale shredding of untouched declarative Jetpack Compose UI functions across all 77 files (would create shallow wrappers violating `deslop-please`).
- No `git push` or GitHub Release publishing until the user explicitly commands it.

### Anti-Goals (Unacceptable Failure Modes)
- **Drive-Lock MUST NEVER block any driving, navigation, media, radio, drawer, night-mode, or `⚙ Тема` input at any speed.** It ONLY hides small widget-editing affordances (`Виджеты` header chip + per-card `⚙` slot gears + disables starting drag/edit mode accidentally on bumps) when speed `>= 10 km/h` (restored below `< 5 km/h` hysteresis) AND is freely toggleable in **⚙ Тема → Система и Карты → Звуковой ассистент / Безопасность** (`hideEditControlsWhileDriving`).
- Zero regressions to PowerVR GE8320 zero-FBO (`Layers Total = 0.00 KB`, 0 `.shadow` / `.blur` / `.clip(RoundedCornerShape)` / `saveLayer`).
- Zero regressions to Deslop 6/6 (`<= 800` LOC per main `.kt`, `<= 15` files per directory, 0 module cycles, 0 field leaks, 0 `StateFlow.value` reads inside `@Composable`, 0 Kotlin compiler warnings, 0 `lintRelease` errors).
- Zero hardcoded private LAN IPs (`192.168.*`), personal paths, keystores, or `local.properties` in Git.

## 3. Approaches Considered

| Approach | Summary | Tradeoffs | Decision |
|---|---|---|---|
| **A (Selected)** | **4 Waves with Parallel `share` Worktrees + Double Court (`2/2 APPROVE`) per Wave + Supreme Court:** Full P0/P1/P2 hardening + `useLegacyPackaging = false` + JaCoCo `>= 95%` pure-JVM core + `<50L / nest <= 4` refactoring in core & touched files + Cockpit UX Upgrade (6-btn dock, non-blocking toggleable Drive-Lock, `★` long-press Home, `>= 44dp` hit-boxes). | Slightly larger APK (`~15.0 MiB` vs `13.6 MiB` on 64 GB eMMC) in exchange for `-2.67 MiB` cold-boot dirty RAM & direct-mmap; cleaner dock moves `BT Audio` to Media card and `Правка` into `Виджеты` header chip. | **APPROVED** by user (with explicit per-wave Court & non-blocking toggleable Drive-Lock). |
| **B (Rejected)** | Conservative bugfix-only: keep 8-button crammed dock (`11.5sp`), no Drive-Lock, keep compressed DEX. | Leaves duplicate chrome/tiny dock typography on 1280×720 and leaves `-2.67 MiB` Pie mmap RAM savings on the table. | Rejected — user wants full audit + real upgrades. |

## 4. Hard Architectural & Quality Invariants

1. **Deslop 6/6 & File-Slot Allocation [Engineering Call]:** Every main `.kt` `<= 800` LOC; every main & test directory `<= 15` files (`domain/` = 15/15, `ui/components/` = 15/15 — do NOT add files there; `service/` has 2 free slots → `service/SafetyCoPilotRuntime.kt` brings it to `14/15`). New subpackages (`data/security/`, `data/storage/`, `domain/obd/`) ARE permitted if a 793–796 LOC file requires extraction during `<50L / nest <= 4` refactoring without violating `<= 15` files/dir. `w1-core-runtime` exclusively owns `data/` slot #15 if needed; `w1-build-sec` must NOT add a file directly inside `data/` (use `data/security/` if splitting `DataSecurityGuards.kt`). `LacettiRoot.kt` is explicitly owned by **Wave 2 (`w2-ui-ux`)**. Zero circular imports, zero `android.*` imports in `domain/`.
2. **Complexity Discipline:** Refactor core functions (`domain/`, `data/`, `service/`) and all touched non-Compose functions to `< 50` LOC and nesting depth `<= 4` (explicitly targeting `SettingsBackupCodec.decode`, `TelemetryHub.onLocationUpdate`, `TileDiskCache.pruneDirectory`, `RouteRepository.writePersistedRoute`, `MbtilesReader`, `DataSecurityGuards`, `MediaNotificationListener`), plus decompose `NativeMapView` (`639L`) and `EngineAlertBannerLeaf` (`366L`) into cohesive internal helpers without violating Deslop shallow-module rules.
3. **JaCoCo Branch Coverage & Test Dependencies [Engineering Call]:**
   - Configure JaCoCo in `app/build.gradle.kts` (`jacocoPureJvmBranchReport` + `jacocoPureJvmBranchCheck`) enforcing **`>= 95.0%` branch coverage** on pure-JVM bytecode classes: `tools/hulauncher/domain/**` (which includes `TileValidation`), `tools/hulauncher/data/DataJsonSecurity*`, `tools/hulauncher/data/DataTextSanitizer*`, `tools/hulauncher/data/DataTileGuards*`, `tools/hulauncher/data/SettingsBackupCodec*`, `tools/hulauncher/data/NightTileTinter*`, `tools/hulauncher/data/OsmTileBackoffGate*`, `tools/hulauncher/service/RadioProtocol*`, `tools/hulauncher/service/AvrcpMediaParser*`, and `tools/hulauncher/service/SafetyCoPilotRuntime*` (plus report total JVM coverage across all classes).
   - **JVM-only `testImplementation("org.xerial:sqlite-jdbc:3.46.1.3")` IS permitted** (zero runtime APK footprint — never packaged into APK) so Wave 3 executes REAL SQLite trigger/view/expression-index/autoindex PoCs against `MbtilesReader` validation. Do NOT add Robolectric; use narrow `internal` testability seams in `TileRepository` and `MediaNotificationListener` so `testDebugUnitTest` stays fast (~15s).
4. **Zero-FBO & Performance:** `dumpsys gfxinfo` on `1280×720 @ 213 dpi` AVD MUST report `Layers Total = 0.00 KB (numLayers = 0)`; `0` `Log.v|d|i` in release DEX; `0` `.so` in APK; single `classes.dex`; `0` Material3; `0` `ProcessLifecycle`.
5. **Process & Court Discipline:**
   - Coordinator writes **0 lines of product code**; manages file ownership, worktree merges (`git merge --no-ff`), model drift (`gemini-4-neon-xhigh` ONLY, pause if quota `<= 4%` and reset `> 2h`), and `@monitor`.
   - Parallel builders work in isolated `workspace:"share"` worktrees with **strictly disjoint file ownership**, small incremental edits (`<= 35–40` lines per patch against SSE EOF), atomic commits.
   - **Double Independent Court (`2/2 APPROVE`)** on **EVERY** wave before merging into `main`:
     - **Judge 1 (Security & Invariants):** PoC-tests attack surfaces (SQLite Pie schema/TOCTOU, SSRF/DNS rebinding, symlink/traversal, API 26–27 `Icon`, signing/CI, secrets/LAN IP hygiene, static analysis).
     - **Judge 2 (Runtime, Edge Cases, UX/AVD, Deslop & Coverage):** Independently runs tests, JaCoCo branch coverage, complexity/Deslop check, PSScriptAnalyzer/Pester, `node --check`, and (on UI/Final waves) live `1280×720` AVD visual & `gfxinfo` verification.
   - Judges NEVER edit files; they issue `[CHANGES_REQUESTED]` with exact `file:line` + evidence or `[APPROVE]`. Builder fixes all P0/P1/P2 + adds regression tests → re-audit → merge strictly at `2/2 APPROVE` → `kill` share-worktree ONLY after confirmed merge.
   - **Supreme Double Court** audits the full `git diff a33d703..HEAD` before final release gates. **`git push` ONLY on explicit user command.**

---

## 5. Detailed Technical Specification (4 Waves, Disjoint Ownership)

### Wave 1 — Two Parallel `workspace:"share"` Worktrees (Zero File Overlap)

#### Worktree `w1-build-sec` (Build, CI, Security Guards, Pie SQLite, Map Builder, Bench)
**Exclusive Owned Files:**
- `.github/workflows/ci.yml`
- `app/build.gradle.kts`, `app/proguard-rules.pro`, `app/src/main/baseline-prof.txt`
- `app/src/main/java/tools/hulauncher/data/DataSecurityGuards.kt`
- `app/src/main/java/tools/hulauncher/data/MbtilesReader.kt`
- `app/src/main/java/tools/hulauncher/data/MbtilesStorage.kt`
- `scripts/build_siberia_mbtiles.mjs`
- `build.ps1`
- `tools/bench/bench-common.ps1`, `01-backup.ps1`, `02-install-and-smoke.ps1`, `03-debloat.ps1`, `04-diag-and-hotfix.ps1`, `Bench*.Tests.ps1`
- Corresponding tests: `DataSecurityHardeningTest.kt`, `DataPass3HardeningTest.kt` (or new `MbtilesPieSecurityTest.kt` — keep `test/data/` `<= 15`, currently 13/15 → 2 free slots).

**Exact Requirements:**
1. **[P0] CI Signing Guard Fix (`app/build.gradle.kts:136-151`):** Replace substring check with exact signing-task allowlist `setOf("assembleRelease", "bundleRelease", "packageRelease", "signReleaseBundle", "validateSigningRelease")`. Verify `./gradlew testDebugUnitTest testReleaseUnitTest lintRelease compileReleaseArtProfile minifyReleaseWithR8` succeeds with `LACETTI_KS_PASS`/`LACETTI_KEY_PASS` unset (simulate CI without `local.properties` signing props).
2. **[P1] Uncompressed DEX for Pie Direct-mmap (`app/build.gradle.kts`):** Add `packaging { dex { useLegacyPackaging = false } }`. Bump `versionCode = 8`, `versionName = "3.0.4"` (note: final bump can land here or in Wave 4 — lock `versionCode = 8`, `versionName = "3.0.4"` in Wave 1 so all wave builds & tests match `3.0.4` consistently).
3. **[P1] JaCoCo Plugin & Branch Verification (`app/build.gradle.kts`):** Apply `jacoco` plugin, configure `jacocoPureJvmBranchReport` (XML + HTML) and `jacocoPureJvmBranchCheck` over `testDebugUnitTest` classes filtered to pure-JVM core (`domain/**`, `data/DataSecurityGuards*`, `data/DataTextSanitizer*`, `data/SettingsBackupCodec*`, `data/NightTileTinter*`, `data/OsmTileBackoffGate*`, `data/TileValidation*`, `service/RadioProtocol*`, `service/AvrcpMediaParser*`, `service/SafetyCoPilotRuntime*`). Exclude Kotlin synthetic/inline/Companion-bridge noise only via standard JaCoCo rules (no hiding real logic). Wire JaCoCo XML check into CI `.github/workflows/ci.yml`.
4. **[P1] CI Hardening (`.github/workflows/ci.yml`):** Pin exact Pester (`-RequiredVersion 5.6.1` or `6.2.0`) and PSScriptAnalyzer (`-RequiredVersion 1.25.0`) versions, drop `-SkipPublisherCheck` unless needed on Windows runner (verify), upgrade Node 20 deprecated actions (`actions/checkout`, `gradle/actions`) to latest Node 24-compatible pinned commit SHAs if available (verify via `search_web` or GitHub API; keep SHA-pinned).
5. **[P1] `baseline-prof.txt` Frame-1 Fix (`app/src/main/baseline-prof.txt`):** Promote default skin `AmbientHorizonScreenKt` (and its Frame-1 leaves) to `L` + `HSPL` (`S` startup flag); demote non-default `TeyesCockpitScreenKt` to `HPL`; add `HPL` entries for new classes (`SavedPlacesOverlayKt`, `CustomizerSafetyCardKt`, `PinAppPickerOverlayKt`, `ObdBleAndroidRuntime`, `SafetyCoPilotRuntime`); remove the 18 dead rules targeting R8-inlined classes. *(Note [Engineering Call]: `w1-build-sec` verifies `compileReleaseArtProfile` without failing on not-yet-merged `SafetyCoPilotRuntime`; exact `mapping.txt` verification of all Wave 1–2 classes runs post-Wave-1 merge and in Wave 4.)*
6. **[P1] Pie SQLite 3.22.0 External MBTiles Defense (`MbtilesReader.kt`, `MbtilesStorage.kt`) [Engineering Call]:**
   - Inspect **ALL** rows of `sqlite_master` on external DBs:
     - Allow ONLY plain `table` named `tiles`, `metadata`, or `sqlite_stat1` (reject `VIRTUAL TABLE`, triggers, views — including MBTiles 1.3 `tiles` VIEWs).
     - For `type == "index"`: explicitly allow SQLite's auto-generated `sqlite_autoindex_*` rows where `sql == null && name.startsWith("sqlite_autoindex_") && tblName in setOf("tiles", "metadata")` (required for `PRIMARY KEY` on `metadata`/`tiles`, including our own `build_siberia_mbtiles.mjs`!), AND for explicit indexes require simple column-list SQL matching `^CREATE\s+(?:UNIQUE\s+)?INDEX\s+...ON\s+"?(?:tiles|metadata)"?\s*\(\s*(?:"?[A-Za-z0-9_]+"?\s*(?:ASC|DESC)?\s*,?\s*)+\)\s*$` (rejecting expression/partial/function indexes).
     - Reject any other `sqlite_master` row immediately and close DB.
   - Mitigate TOCTOU on external `/sdcard` MBTiles: validate parent dir + file with `NOFOLLOW_LINKS`, enforce size cap (`<= 512 MiB`) and `/data` `StatFs` free-space margin (`>= fileSize + 256 MiB`), and copy/stage atomically into **`context.noBackupFilesDir/ext_mbtiles_stage/`** (not eviction-prone `cacheDir`; skip re-copy when `sourceSize + sourceMtimeMs` match). If the external file exceeds 512 MiB, free space is insufficient, or validation/copy fails, **fail closed** (skip external map, log warning, seamlessly serve embedded Siberia MBTiles). `MbtilesStorage.prepareExternalMbtiles()` performs the copy outside `storageLock` so disk-cache/init aren't blocked. Keep `mmap_size = 0` + `PRAGMA cell_size_check = ON` on staged external DB. Update stale `18.7 MiB` comment in `MbtilesStorage.kt:18` → `12.34 MiB WebP`.
7. **[P1] Pie OkHttp DNS-Rebinding & `SSLSocket` Contract (`DataSecurityGuards.kt`) [Engineering Call — Option A]:**
   - Keep standard `HttpsURLConnection` (preserving HTTP/1.1 keep-alive and GeoDNS CDN compatibility for `tile.openstreetmap.org`, `api.open-meteo.com`, `routing.openstreetmap.de`, `ya.cc`).
   - In `createSocket(Socket, host, port, autoClose)`, keep `isPublicInternetAddress(socket.inetAddress)` (so valid alternate public CDN IPs returned by Pie OkHttp succeed while all private/loopback/link-local/CGNAT IPs are blocked before TLS handshake).
   - Enforce strict `pinnedSet` membership + `isPublicInternetAddress` in ALL `InetAddress`/`host` `createSocket` overloads (`:291`, `:302`, `:306`).
   - Remove the non-`SSLSocket` `PinningSocket` wrapper returned by zero-arg `createSocket()`: fail closed by throwing `IOException("Unpinned zero-arg createSocket is disabled")` (so every socket returned by `PublicOnlySslSocketFactory` is strictly a validated `SSLSocket`). Document Pie's pre-TLS raw TCP kernel boundary transparently in code comments.
   - Keep `DataSecurityGuards.kt` `< 50L` per function, nesting `<= 4` (splitting into `data/security/` if needed to stay `<= 800` LOC).
8. **[P1] WebP Support in `scripts/build_siberia_mbtiles.mjs` [Engineering Call]:**
   - Keep **zero `package.json` / `node_modules`** dependencies.
   - Accept BOTH valid PNG and valid RIFF/VP8(L) WebP tiles (`isValidTileBuffer()`), preserve all 1,072 existing WebP tiles when reading/verifying/incremental-updating `siberia_base.mbtiles`, support `--format webp|png` and `--allow-mixed` / `--verify-only`, update User-Agent `'DriveDeckOS/3.0'`.
   - For encoding newly fetched OSM PNG tiles to WebP (`--format webp`), auto-detect external `cwebp` or `ffmpeg` CLI on `PATH`; if neither is installed on a host running an incremental update against an existing WebP archive (without `--allow-mixed`), **fail closed** with a clear actionable error (never silently corrupt/overwrite WebP tiles with PNG!). Keep `node --check` passing + offline Pester/Node harness tests.
9. **[P2] `build.ps1` & `tools/bench/*.ps1` Hardening:**
   - `build.ps1`: default `DRIVEDECK_EXPECTED_CERT_SHA256` to the known project release cert `cf18fdc623588d040a1514fc50677ab29f8dfa3c7bb3629d38d2f77f744601da` (overridable via env var for forks, fail-closed on mismatch); run BOTH `testDebugUnitTest` and `testReleaseUnitTest` (when `-SkipTests` is not set).
   - `02-install-and-smoke.ps1` & `03-debloat.ps1`: when `INSTALL_PROFILE` broadcast returns unexpected code (`!= 1` and `!= 2`), log explicit warning and verify `primary.prof` / `cur.prof` is non-empty before claiming ART `speed-profile` compiled real methods; in `03-debloat.ps1 -OptimizeDailyApps`, trigger `ProfileInstallReceiver` broadcast for `tools.hulauncher` before `cmd package compile -m speed-profile -f`.
   - `04-diag-and-hotfix.ps1`: in `-ColdStartBench`, avoid redundant 2s respawn waste when `tools.hulauncher` is active HOME (use `am start -W -S` cleanly without extra `force-stop` + sleep loop when active HOME auto-respawns).
   - Fix the 7 non-`Write-Host` `PSScriptAnalyzer` warnings (`PSUseApprovedVerbs` / `PSUseSingularNouns` via clean renamed internal helpers with backward-compatible aliases if exported/tested) while keeping all 207+ Pester tests green and `0E/0W/0I` on all `Bench*.Tests.ps1`.

---

#### Worktree `w1-core-runtime` (Background Safety Co-Pilot, Media/BT, TilePool, RouteIO, ELM327, Core Refactoring)
**Exclusive Owned Files:**
- `app/src/main/java/tools/hulauncher/LacettiApp.kt`
- `app/src/main/java/tools/hulauncher/MainActivity.kt`
- `app/src/main/java/tools/hulauncher/domain/DriverAssistRules.kt`
- `app/src/main/java/tools/hulauncher/domain/WidgetMetricsConfig.kt`
- `app/src/main/java/tools/hulauncher/domain/Elm327Protocol.kt`
- `app/src/main/java/tools/hulauncher/data/TileRepository.kt`
- `app/src/main/java/tools/hulauncher/data/TileDiskCache.kt`
- `app/src/main/java/tools/hulauncher/data/RouteRepository.kt`
- `app/src/main/java/tools/hulauncher/data/SettingsBackupCodec.kt`
- `app/src/main/java/tools/hulauncher/data/PrefsStore.kt`
- `app/src/main/java/tools/hulauncher/service/MediaNotificationListener.kt`
- `app/src/main/java/tools/hulauncher/service/NavMediaHub.kt`
- `app/src/main/java/tools/hulauncher/service/TelemetryHub.kt`
- **NEW:** `app/src/main/java/tools/hulauncher/service/SafetyCoPilotRuntime.kt` (`service/` becomes `14/15`, strictly `<= 15`)
- Corresponding tests in `app/src/test/.../{domain,data,service,obd,integration}/` (disjoint from `w1-build-sec`'s `DataSecurityHardeningTest.kt` / `MbtilesPieSecurityTest.kt`).

**Exact Requirements:**
1. **[P1] Process-Scoped `SafetyCoPilotRuntime` (`service/SafetyCoPilotRuntime.kt` + `LacettiApp.kt` + `DriverAssistRules.kt`):**
   - Extract ALL 4 safety guards (`EngineWarmupTracker`, `EngineAlertChimeGuard`, `SpeedLimitChimeGuard`, `FatigueDrivingTracker`) from UI `remember {}` into a single deep, pure-JVM-testable class `SafetyCoPilotRuntime` owned by `LacettiApp` (surviving background navigation in Yandex Maps / ZLink and `low_ram` Activity recreation!).
   - Exposes narrow interface (`<= 6` public members):
     - `val state: StateFlow<SafetyUiState>` (where `SafetyUiState` holds `criticalAlert: EngineAlert?`, `dismissedAlertKey: String?`, `warmupToastVisible: Boolean`, `fatigueReminderActive: Boolean`, `fatigueDrivingMinutes: Int`, `driveLockActive: Boolean`).
     - `fun onSample(telemetry: TelemetryState, obd: ObdLiveState, prefs: LauncherPrefs, nowMs: Long)` (driven continuously from `LacettiApp` background collector on `telemetryFlow` + `obdFlow` + `prefsFlow`, firing `SoftChimePlayer` even when UI is backgrounded!).
     - `fun dismissCriticalAlert()`
     - `fun dismissWarmupToast()`
     - `fun snoozeFatigueReminder(nowMs: Long)`
     - `fun dismissFatigueReminder(nowMs: Long)`
   - **Drive-Lock state machine inside `DriverAssistRules.kt` + `SafetyCoPilotRuntime`:**
     - Add `val hideEditControlsWhileDriving: Boolean = true` to `SafetyAlertsConfig` (persisted in `PrefsStore` & `SettingsBackupCodec` v4 cleanly with default `true`, backward-compatible with v1..v4).
     - Hysteresis: `driveLockActive` becomes `true` when `prefs.safetyAlerts.hideEditControlsWhileDriving && effectiveSpeedKmh >= 10f`, returns to `false` when `!hideEditControlsWhileDriving || effectiveSpeedKmh < 5f` (or no fix / stationary).
     - `LacettiApp` exposes `val safetyCoPilot: SafetyCoPilotRuntime` for Wave 2 UI (`EngineAlertBannerLeaf` & `DashboardState` simply collect `safetyCoPilot.state`!).
2. **[P1] Media Resume Dropped After BT Takeover (`MediaNotificationListener.kt:414-416,561-566`, `NavMediaHub.kt:349-354`):**
   - When `updateMediaSessionAccepted(...)` returns `false` (or when BT takeover supersedes active session), clear/invalidate `lastPublishedController` & `lastPublishedStateCode` (or store the actually-accepted state instead of keeping stale `PLAYING`) so pressing Play on the same track after BT takeover ALWAYS republishes and reclaims the media card!
   - **[P2] API 26–27 `Icon` Security Fix (`MediaNotificationListener.kt:331-348`):** On `SDK_INT < 28`, fail closed on `Icon.loadDrawable()` (never load arbitrary `TYPE_URI` icons; fall back safely to `EXTRA_LARGE_ICON` `Bitmap` only).
   - **[P2] Stale `cachedPkgContexts` & Main-Thread Bitmap Scaling (`MediaNotificationListener.kt:60,271-371`):** Evict `cachedPkgContexts` entry on `loadDrawable`/inflation failure or package-version mismatch (`PackageInfo.lastUpdateTime`), and cache/scale `TYPE_BITMAP` icons off the Main thread (bounded `LruCache` / background executor).
3. **[P1] `TileRepository.reusePool` Dead RAM Fix (`TileRepository.kt:117-128,529-531,686-692`):**
   - Track whether any `inBitmap`-eligible decode has occurred (or gate `reusePool.offer()` strictly on `Build.VERSION.SDK_INT >= 30 || hasNonWebpInBitmapDemand`, where `hasNonWebpInBitmapDemand` flips `true` ONLY when a PNG tile is actually decoded via disk cache/online OSM). Offline on YT5760B (`SDK <= 29`, 100% WebP MBTiles), `reusePool` stays at **0 bitmaps (`-1.28 MiB` PSS saved!)**. When online PNG tiles arrive, pooling activates seamlessly!
4. **[P2] Main-Thread Disk IO Elimination (`RouteRepository.kt:261-304`, `LacettiApp.kt:160`):**
   - Make `RouteRepository.clearRoute()` update in-memory `StateFlow` (`RouteState.Idle`) and bump `requestGeneration` synchronously on caller thread, then dispatch file deletion under `fileIoLock` asynchronously onto `Dispatchers.IO` (serialized with `writePersistedRoute` so a fast `clear` → `startRoute` cannot delete the newer route!).
5. **[P2] ELM327 `LV RESET` Mid-Cycle Recovery (`Elm327Protocol.kt:532-542,584,762-766`):**
   - When `LV RESET` / `BUS INIT` / `SEARCHING...` reset signal arrives during any optional PID response, set `kwpProtocolAcquired = false`, clear the in-flight optional PID without incrementing `unsupportedMisses`, and restart cleanly from `0105` with the `10 s` KWP acquisition timeout.
6. **[P2] OBD Speed Demand & API 31+ BT Permission (`LacettiApp.kt:210-221`, `WidgetMetricsConfig.kt:316-321`, `MainActivity.kt:415-439`):**
   - Ensure `computeRequestedObdPids` retains `ObdPid.VEHICLE_SPEED` when `widgetPrefs.speedSource == SpeedSource.OBD_WITH_GPS_FALLBACK` AND (speed limit chime enabled OR fatigue reminder enabled OR speedo/NightHighway visible), even on `TEYES_COCKPIT`/`NIGHT_DRIVE` with hidden `SPEEDOMETER`.
   - On API 31+, check `BLUETOOTH_CONNECT` before starting OBD BLE GATT (no behavior change on Android 9 Pie).
7. **[P2] Core Function Complexity Cleanup (`< 50L`, nesting `<= 4`, keeping every file `<= 800` LOC):**
   - Decompose the deepest core hotspots touched in Wave 1: `SettingsBackupCodec.decode` (`161L` → helpers `< 50L`, nest `<= 4`), `SettingsBackupCodec.writeAtomic` (nest `8 → <= 4`), `TelemetryHub.onLocationUpdate` (`142L` → helpers `< 50L`), `TileDiskCache.pruneDirectory` (`115L`, nest `7 → <= 4`), `RouteRepository.writePersistedRoute` (nest `9 → <= 4`), `LacettiApp.kt` (keep `<= 795L`!).

**Wave 1 Gate:** Double Independent Court (`judge1-w1-sec` + `judge2-w1-rt`) audits BOTH `w1-build-sec` and `w1-core-runtime` → `2/2 APPROVE` each → `git merge --no-ff` into `main` → kill both share-worktrees.

---

### Wave 2 — UI/UX Hardening & Cockpit Upgrade (`w2-ui-ux`, `workspace:"share"` branched after Wave 1 merge)

**Exclusive Owned Files:**
- `app/src/main/java/tools/hulauncher/LacettiRoot.kt`
- `app/src/main/java/tools/hulauncher/ui/**` (`screens/`, `components/`, `map/`, `theme/`)
- `app/src/test/java/tools/hulauncher/ui/**`

**Exact Requirements (matching the interactive prototype & multi-skin UX contract [Engineering Call]):**
1. **[P1] Wire `SafetyCoPilotRuntime` into `EngineAlertBanner.kt` & `LacettiRoot.kt` / `DashboardModels.kt`:**
   - Remove the 4 `remember {}` guards and duplicate `LaunchedEffect` loops from `EngineAlertBannerLeaf` (cuts `EngineAlertBannerLeaf` from `366L` down to `< 180L` decomposed cleanly!). Simply collect `state.safetyFlow` (`SafetyUiState`) and dispatch callbacks (`DismissCriticalAlert`, `DismissWarmupToast`, `SnoozeFatigue`, `DismissFatigue`).
   - Add `driveLockActive` flow slice into `DashboardState` / `AmbientHorizonScreen` / `NightDriveScreen` / `TeyesCockpitScreen` (collected narrowly at the header/widget leaf, **0 root recompositions per km/h!**).
   - Add toggle **«Скрывать правку виджетов в движении (≥10 км/ч)»** inside `CustomizerSafetyCard.kt` (bound to `SafetyAlertsConfig.hideEditControlsWhileDriving`).
2. **[P1] Clean 6-Button Dock, Multi-Skin Edit Entry & Non-Blocking Drive-Lock (`DashboardModels.kt`, `AmbientHorizonScreen.kt`, `NightDriveScreen.kt`, `TeyesCockpitScreen.kt`):**
   - **Normal mode dock (shared by `AmbientHorizonScreen` & `NightDriveScreen`):** Replace the crammed 8-button `11.5sp` dock with **6 spacious `13.5sp` buttons**: `Меню` (highlighted) | `Карты` | `Музыка` | `Радио` | `ZLink` | `Тема` (all `48dp` tall, crisp vector icons, zero duplicates — `BT Audio` stays in Media card).
   - **Edit mode dock:** When `editMode == true`, replace the 6-button bar with a clear 3-button edit bar: prominent accent **`✓ Готово`** (`weight(2f)`) | **`⊞ Виджеты (S/M/L)`** (`weight(1.5f)`) | **`⚙ Тема`** (`weight(1f)`).
   - **Edit-mode entry on BOTH `AmbientHorizonScreen` and `NightDriveScreen`:** Add matching compact **`Виджеты`** header chip to `NightDriveScreen` (next to `Ночь/День`, identical to `AmbientHorizonScreen`); short tap toggles `editMode` (or opens Customizer Tab 1 when long-pressed, and Customizer Tab 1 still has `"Правка на экране"`).
   - **Non-blocking Drive-Lock (`driveLockActive == true` at `>= 10 km/h`, hysteresis `< 5 km/h`, toggleable in Settings):**
     - On `AmbientHorizonScreen` & `NightDriveScreen`: hide ONLY the header `Виджеты` chip and per-card `⚙` slot-picker icons, and auto-exit active `editMode` if driving begins.
     - On `TeyesCockpitScreen` vertical `weight(1f)` left rail: do NOT remove the 6th tile (zero vertical layout jump!); instead swap the `Правка` tile in-place into a **`★ Места`** shortcut while `driveLockActive == true` and restore `Правка` below `< 5 km/h`.
     - **NEVER block** `⚙ Тема`, Customizer, `PinnedAppsWidget`'s `+`, card long-presses, map, radio, media, drawer, OBD, or any driving input!
3. **[P1] Map `★` Long-Press → 1-Tap Route "Домой" (`MapOverlayControls.kt`, `LacettiRoot.kt`, `DashboardModels.kt`):**
   - Short tap on `★` opens `SavedPlacesOverlay` (unchanged).
   - Long press (`0.5s`) on `★` triggers `DashboardAction.RouteToHomePlace`: finds first `SavedPlace` with category `HOME` and immediately starts route (`StartRouteToSavedPlace`); if no `HOME` bookmark exists, opens `SavedPlacesOverlay` directly so the user can save Home in 1 tap.
4. **[P1] Invisible `>= 44dp` Touch Hit-Boxes (`RadioCardWidget.kt`, `MediaAndRadioCards.kt`, `TripComputerWidget.kt`, `TripComputerBodies.kt`, `ObdGaugesWidget.kt`, `MapOverlayControls.kt`, `UtilityWidgets.kt`, `AppDrawerOverlay.kt`, `EditableWidgetFrame.kt`):**
   - Expand touch hit areas of all compact pills/chips/dots (`26–38dp` → `>= 44dp` via `minimumInteractiveComponentSize` / outer `44dp` transparent hit wrapper around the unchanged visual pill) with zero layout overflow at `961.5 × 414.75dp` and zero FBO.
5. **[P1] Specific UI/IME/Copy/Emoji Fixes:**
   - `SavedPlacesOverlay.kt`: wrap `BasicTextField` with a full-width `48dp` `decorationBox` + focus border + `DisposableEffect(Unit) { onDispose { focusManager.clearFocus(force = true); keyboardController?.hide() } }` so Pie IME always closes cleanly; add `end = 6.dp` padding so scrollbar never overlaps `×`.
   - `CustomizerSafetyCard.kt:49`: fix inverted copy `"при ≤${limitKmh}"` → `"при ≥${limitKmh} км/ч"` (and check `SpeedometerWidget` badge consistency).
   - `EngineAlertBanner.kt:422` & `CockpitIcons.kt` & `PinAppPickerOverlay.kt`: add `CockpitIcon.COFFEE_CUP` pure-vector icon (`drawWithCache`, 0 FBO) replacing raw `"☕"`; replace raw `✓`/`✕`/`★` in `PinAppPickerOverlay.kt` with `CockpitVectorIcon`.
   - `EngineAlertBanner.kt:333,400`: when `NightHighwayOverlay` is active (pure `#000000` OLED), force dark high-contrast toast surface even during Day mode (zero glare!).
   - `ColorWheelPicker.kt`: quantize drag hue updates to `1°` integer steps (`roundToInt().toFloat()`) so 60 Hz drags only rebuild palette when hue actually changes.
   - `MapOverlayControls.kt:217,502-504`: align `[-]` bottom margin (`10.dp`) with zoom badge and give compact ETA row proper breathing room.
   - Decompose `NativeMapView` (`639L`) into clean helper composables/functions while keeping `NativeMapView.kt <= 750L` and `ui/map/` well under 15 files.
   - Update `UiZeroFboAndDeslopGuardrailTest.kt` and `UiContrastAndErgonomicsContractTest.kt` to enforce the new 6-button dock, `>= 44dp` hit targets, `0` raw emoji in banners, and `≥` copy.

**Wave 2 Gate:** Double Independent Court (`judge1-w2-sec` + `judge2-w2-ui` with live `1280×720` AVD visual inspection + `dumpsys gfxinfo Layers Total = 0.00 KB`) → `2/2 APPROVE` → `git merge --no-ff` → kill `w2-ui-ux`.

---

### Wave 3 — Hardcore QA, JaCoCo `>= 95%` & Flakiness Elimination (`w3-hardcore-qa`, `workspace:"share"`)

**Exclusive Owned Files:**
- `app/src/test/**` (keep every test subpackage `<= 15` files!)
- Minimal testability seams in production code ONLY if genuinely needed (must stay strictly scoped and reviewed by Court 3).

**Exact Requirements:**
1. Run `./gradlew jacocoPureJvmBranchReport` and drive **branch coverage `>= 95.0%`** across the entire pure-JVM core (`domain/` + pure-JVM `data/` codecs/guards/validators + `service/RadioProtocol`, `service/AvrcpMediaParser`, `service/SafetyCoPilotRuntime`).
2. Close all runtime orchestrator test blind spots:
   - `TileRepository` 5-tier loading, ancestor crop fallback, `reusePool` Pie WebP gating (`0` pooled bitmaps offline on `SDK <= 29`, pooling active on PNG/API 30+), live Day/Night `TilePaletteGate` flush & eviction.
   - `MbtilesReader` SQLite 3.22 `sqlite_master` allowlist (reject triggers/views/expression-indexes/vtabs) & external TOCTOU staging.
   - `MediaNotificationListener` BT takeover → pause → same-track Play resume, API 26–27 `Icon` fail-closed, `cachedPkgContexts` invalidation.
   - `SafetyCoPilotRuntime` background driving >15 min (while UI absent), Drive-Lock `10 / 5 km/h` hysteresis & toggle off, fatigue snooze/dismiss, chime triggers.
   - `RouteRepository.clearRoute()` async IO ordering vs rapid `startRoute()` race.
   - `Elm327Protocol` `LV RESET` mid-cycle recovery without false `unsupportedMisses`.
   - Multi-threaded concurrency stress tests + deterministic property-based fuzzing.
3. Replace all 37 brittle `Thread.sleep` waits across the 10 test suites with `CountDownLatch` / `CompletableDeferred` / injected virtual clocks so tests run faster and 0% flaky under CI load.

**Wave 3 Gate:** Double Independent Court (`judge1-w3-sec` + `judge2-w3-qa` verifying JaCoCo XML `>= 95%`, 0 skipped, 0 `Thread.sleep` flakiness, zero tautological tests) → `2/2 APPROVE` → `git merge --no-ff` → kill `w3-hardcore-qa`.

---

### Wave 4 — Supreme Double Court & Release Gates (`v3.0.4`, NO `git push` until user command)

1. **Supreme Double Court (`supreme-judge-1` + `supreme-judge-2`):** Fresh read-only judges audit the ENTIRE cumulative diff `git diff a33d703..HEAD` against every invariant in this Spec (Security/PoC + Runtime/AVD/Deslop/JaCoCo/Bench/CI). Any P0/P1/P2 finding is fixed via a dedicated fixer worktree and re-audited to `2/2 APPROVE`.
2. **Final Release Polish & Gates (`w4-release`):**
   - Capture fresh `1280×720` AVD screenshots for every changed screen (Night + Day with 6-button dock, Drive-Lock active preview, `SavedPlacesOverlay` 48dp focus input, `CustomizerSafetyCard` with `≥108` + Drive-Lock toggle, `NightHighwayOverlay`, etc.) with programmatic PNG header/dimension validation AND visual inspection + `dumpsys gfxinfo` (`Layers Total = 0.00 KB`) + live `logcat` 0 errors.
   - Sync `README.md`, `README.en.md`, `docs/ARCHITECTURE.md`, `docs/BENCH_AND_DEBLOAT.md`, `docs/USER_GUIDE.md` with exact `v3.0.4` APK size, SHA-256, JaCoCo branch coverage, and test counts.
   - Run ALL gates:
     - `./gradlew testDebugUnitTest testReleaseUnitTest lintRelease jacocoPureJvmBranchCheck compileReleaseArtProfile minifyReleaseWithR8 --no-daemon --console=plain` (ALSO verified once with signing env vars unset to prove CI passes!).
     - `Invoke-Pester .\tools\bench` (`0` failed / `0` skipped) + `PSScriptAnalyzer` (`0` Errors; `0E/0W/0I` on tests; `0` non-WriteHost warnings).
     - `node --check scripts/build_siberia_mbtiles.mjs`.
     - `build.ps1` + `apksigner` V1/V2/V3 verify + `build.ps1 -SkipTests` bit-for-bit SHA-256 determinism check.
     - Copy signed APK + SHA-256 to `d:\AntigravityProjects\car-cu\apk\DriveDeck-OS-v3.0.4-armeabi-v7a.apk` & `DriveDeck-OS-v3.0.4-sha256.txt`.
   - **STOP BEFORE `git push`** and present full final verification report + release artifacts to the user, awaiting explicit push/publish command.

## 6. Left to Builder Discretion
- Exact helper function names and private visibility within each file (as long as public interfaces in Section 5 & Deslop limits are respected).
- Exact vector path coordinates for `CockpitIcon.COFFEE_CUP` (must match `CockpitIcons.kt` stroke style & `drawWithCache` zero-FBO convention).
- Exact JaCoCo XML task formatting and Pester test helper structure.
