# DriveDeck OS 3.0

[🇷🇺 Русский](README.md) | **🇬🇧 English**

[![Android CI](https://github.com/pavelcanton/drivedeck-os/actions/workflows/ci.yml/badge.svg)](https://github.com/pavelcanton/drivedeck-os/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/pavelcanton/drivedeck-os)](https://github.com/pavelcanton/drivedeck-os/releases/latest)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

Open-source universal automotive launcher for Android head units (**Kotlin 2.0.21 + Jetpack Compose**, zero WebView, zero Leaflet, zero Material3), engineered and field-verified on real **YT5760B (`AutoChips AC8259SV`, real Android 9.0 Pie core spoofing Android 10 / SDK 29, 3.0 GiB DRAM / `low_ram=true`, physical panel `1280×720 @ 60 Hz 160 dpi`, UI viewport `1280×720 @ 213 dpi`)** hardware in a reference **Chevrolet Lacetti (J200)**.

To keep in-place upgrades seamless on existing head-unit installations, `applicationId = "tools.hulauncher"`, the release signing certificate, and `SharedPreferences` (`lacetti_drive_os_v3`) are preserved, while the displayed vehicle name on the dashboard and maintenance card is freely user-editable (neutral by default).

## Screenshots (`1280×720 @ 213 dpi`, release build `75907bd6`)

| Ambient Horizon (Night, 3D Map + 160×90 Aurora) | Ambient Horizon (Day + Hybrid OBD-II & Weather) |
|---|---|
| ![Ambient Horizon Night](docs/images/home-ambient-night.png) | ![Ambient Horizon + Hybrid OBD-II](docs/images/home-ambient-obd-hybrid.png) |

| Teyes Cockpit (Night, Left Rail + FM Wave) | Night Drive (Night, Live FM 104.3 + Trip) |
|---|---|
| ![Teyes Cockpit Night](docs/images/skin-teyes-cockpit.png) | ![Night Drive + Live FM](docs/images/skin-night-drive.png) |

| Night Highway Mode (`#000000` OLED) | 4×3 App Drawer & Pinning |
|---|---|
| ![Night Highway OLED](docs/images/night-highway-oled.png) | ![App Drawer 4x3](docs/images/app-drawer.png) |

| Customizer: 3 Skins & Dual 360° RGB Wheels | OBD-II Slot & 4-Preset Picker (15 Metrics) |
|---|---|
| ![Customizer Dual 360 RGB Wheels](docs/images/customizer-rgb-wheels.png) | ![OBD-II Slot Picker](docs/images/picker-obd-slots.png) |

| 5-Slot Quick Actions Picker | Vehicle Name, Maintenance, Odometer & Insurance |
|---|---|
| ![Quick Actions Picker](docs/images/picker-quick-actions.png) | ![Vehicle Name & Maintenance](docs/images/settings-vehicle-name.png) |

## Verified Release Artifact Passport

| Property | Verified Value |
|---|---|
| App Label | `DriveDeck OS` (neutral open-source brand; vehicle name is user-editable in Settings) |
| Release APK | `DriveDeck-OS-v3.0.0-armeabi-v7a.apk` ([GitHub Releases](https://github.com/pavelcanton/drivedeck-os/releases/latest)) / local `out/launcher.apk` |
| Package ID | `tools.hulauncher` (in-place upgrade over previous installs without losing preferences or odometer) |
| Version | `versionCode = 4`, `versionName = 3.0.0-compose` |
| SDK | `minSdk = 26`, `targetSdk = 28`, `compileSdk = 34` |
| APK Size | **`14,130,027 bytes` (`13.48 MiB`, `−29.0%` vs PNG build `18.99 MiB`)**, including **`12,943,360 bytes` (`12.34 MiB`)** offline WebP Siberia base map |
| APK SHA-256 | `75907bd626f1ab06a3ada7cecf2a94a0031799fe8508fa048dc6ab7534e782be` |
| Single-DEX | Single **`classes.dex` (`2,366,064 B`, `15,018` methods, `2,848` classes)**, no `classes2.dex`; Material3 completely removed (`LacettiText` on `foundation.text.BasicText`); R8 + `isShrinkResources = true`, narrow `-keep enum` for all 16 persisted enums (`98/98` constants), **`0` `Log.v/d/i/isLoggable` calls**, Kotlin `Intrinsics` + `-convertchecknotnull` + `-Xno-param/call/receiver-assertions`, Compose source/trace stripping, `EmojiCompat` & `ProcessLifecycleInitializer` removed (keeping `ProfileInstallerInitializer`), `usesCleartextTraffic="false"` + `network_security_config.xml`, deterministic APK (`vcsInfo.include = false`, `dependenciesInfo.includeInApk = false`) |
| ART Profiles | `assets/dexopt/baseline.prof` (`4,316 B`, `271` source rules → `9,613` R8-expanded, cold overlays/services trimmed `HSPL → HPL`) + `assets/dexopt/baseline.profm` (`562 B`) |
| Native ABI | **Pure-DEX (`0` `.so` files)** — dead `libandroidx.graphics.path.so` excluded (`abiFilters = ["armeabi-v7a"]`) |
| Locales | `ru`, default (`en`) (`resourceConfigurations += listOf("ru", "en")`) |
| Signing | v1/v2/v3 (`apksigner verify --min-sdk-version 21` PASS, `zipalign` PASS); signing credentials loaded strictly from gitignored `local.properties` / Gradle `-P` / env (`LACETTI_KS_PASS`, `LACETTI_KEY_PASS`) |
| Bundled Offline Map | `assets/map/siberia_base.mbtiles` — **`1,072` valid WebP `q88` tiles** (`12,943,360 B` / `12.34 MiB`, `−30.9%` vs PNG, `tile_count=1072`, `format=webp`), continuous **`z6–z16`**, 0 corrupt/placeholder tiles, `PRAGMA integrity_check = ok` |
| Tests (JVM + Bench) | **15 suites / 91 dense independent hard-oracle pure-JVM JUnit tests PASS** (Debug + Release: 0 failures/errors/skipped, `0` `@Ignore`, `0` compiler warnings, `lintRelease: 0 errors` — independent Jean Meeus J2000.0 52,560-epoch solar oracle, 3-way geodesic Vincenty, exhaustive `0x00..0xFF` SAE J1979 BigDecimal + 1,200-case ELM327 fuzzer, full `360°×360°` WCAG 2.1 sRGB contrast oracle, 80-year Howard Hinnant Gregorian oracle, 65,536-color `RGB_565` `NightTileTinter` oracle, ISO 15948 PNG & RFC 6386 WebP binary parsers, live pure-JVM SQLite3 B-tree verification of `siberia_base.mbtiles`, 500-step `RadioController` concurrency fuzzer, 16,000-op `TelemetryHub` multithreaded stress, 10,000-char `YandexNavParser` ReDoS `< 50 ms` measured at **`7 ms`**) + **58 offline Pester 6.2.0 bench tests PASS** (`tools/bench/Bench.Tests.ps1`, 0 ADB, `PSScriptAnalyzer: 0 Errors`, `0/0/0` on `Bench.Tests.ps1`) |
| Codebase Quality | `66` `main` Kotlin files (`25,571` LOC, every file `<= 773` LOC — **Deslop Please 6/6 APPROVE**, `0` package cycles, `0` file tangles, `0` `.clip()` FBO masks, **GSD 6-Pillar Automotive UI 24/24 APPROVE** Day & Night, `360°×360°` cross-hue WCAG 2.1 AA `>= 4.50:1`) + `15` test files (`9,429` LOC) + `6` PowerShell bench files (`0` PSScriptAnalyzer errors), `0` compiler warnings, `lintRelease`: **`0` errors** |

## Key Features & 3.0 Optimizations

- **Customizable OBD-II Board Computer & Demand-Driven KWP2000 Polling (`WidgetMetricsConfig` + `Elm327Protocol` + `ObdBleManager` + `ObdGaugesWidget`, OFF by default)**:
  - Single-threaded BLE GATT actor (`connectGatt(..., handler = null)` + synchronous `copyOf()` on the Binder thread against the Android 9 Pie `mValue` overwrite race) with zero active LE scanning and zero interference with `BTSuite`.
  - **15 selectable metrics** for **4 OBD-II widget slots** and **2 live OBD strip slots** in Trip Computer: **12 OBD-II readings** (11 Mode 01 PIDs: `0105` coolant, `010C` RPM, `010D` vehicle speed, `010F` intake air temp, `0104` engine load, `0111` throttle position, `010B` intake MAP, `010E` timing advance, `0106` short-term fuel trim STFT, `0131` distance since DTC cleared, `0101` MIL/DTC count + `ATRV` battery voltage) plus **3 hybrid GPS/Maintenance metrics** (GPS odometer, oil-service remaining, trip distance — live even when OBD is disabled/disconnected).
  - **4 one-tap presets**: `Стандарт` (Coolant / Battery / RPM / Intake), `Драйв` (OBD Speed / RPM / Throttle / Load), `Диагностика` (Coolant / MAP / Timing / STFT), and `Пробег и ТО` (OBD Distance / Odometer / Oil Service / Coolant).
  - **Demand-driven KWP2000 scheduler**: core `[ATRV, 0105]` are always polled first (strictly `[ATRV, 0105]` during ACC pre-lock); once KWP2000 locks, only PIDs required by active widgets are polled — fast pool capped at `<= 3` PIDs/cycle (with round-robin overflow and `1.0 s` driving cadence when speed/throttle is active vs `3.0 s` idle cadence), slow pool capped at `<= 1` piggyback/cycle. Values clear after 2 consecutive misses; unsupported PIDs soft-disable after 3 misses (`Нет в ЭБУ`) without resetting KWP2000 or dropping GATT.
- **Modular Slot Customization Across All 5 Core Widgets (`WidgetSlotPickerOverlay`)**:
  - Unified zero-FBO automotive picker (3 entry points: widget `⚙` button / long-press, **`⚙ Слоты`** in Edit Mode, and **`⚙`** in Customizer Tab 1) with smart slot-swapping and per-widget reset:
    1. **OBD-II Gauges (`ObdGaugesWidget`)**: 4 customizable slots out of 15 metrics + 4 presets.
    2. **Trip Computer / OBD (`TripComputerWidget`)**: 3 customizable Trip cells (from 11 metrics) + 2 customizable live OBD strip metrics.
    3. **Speedometer (`SpeedometerWidget`)**: selectable speed source (**`GPS (GNSS)`** or **`OBD → auto GPS`** with seamless OBD speed in tunnels — also wired into `NightHighwayOverlay`) + 7 selectable sub-metrics.
    4. **Quick Actions (`QuickActionsWidget`)**: 5 customizable shortcut slots chosen from 12 real launcher actions (`ZLink`, Maps, Music, BT Audio, FM Radio, Car Scanner, DSP, System Settings, Night Highway, Day/Night toggle, App Drawer, Refresh Weather).
    5. **Weather (`WeatherWidget`)**: 3 detail modes (Min/Max + Wind, Feels-like + Humidity, Atmospheric Pressure mmHg + Wind via Open-Meteo).
- **Editable Vehicle Name (`vehicleName`) & Atomic JSON Backup v3**:
  - Customizer System tab includes a `BasicTextField` vehicle name card (max `24` chars, control-char sanitized, dark `adjustPan` IME, Apply / `✕` Reset) that live-updates the dashboard greeting, `Night Drive` header, and maintenance card title (neutral defaults when blank).
  - Atomic `/sdcard/hulauncher/backup.json` codec (`SettingsBackupCodec`, schema **`v3`**, backward-compatible with `v1` & `v2`, `NOFOLLOW_LINKS`, `force(true)`, `.bak` rollback, `64 KB` cap, `1 s` long-press restore guard), paired with disjoint `PrefsStore` backup commits (reactive keys apply synchronously while lifetime odometer/moto-hours serialize FIFO on `LacettiPrefsIO`).
- **Native 3D Canvas Map Engine + WebP Offline Map (`−29.0%` APK, No WebView / No Leaflet)**:
  - Compose `Canvas` + `android.graphics.Camera` (`44°` 3D tilt & 2D mode, wrap-safe `Animatable` Course-Up with 0 driving recompositions/sec, static `remember`ed `beamPath`/`chevronPath`, inverse-matrix SAT frustum culling `<= 32` tiles, speed-adaptive zoom with `3.5 s` hysteresis, IO-side 64K `RGB_565` + 768 B `ARGB_8888` LUT night tinting with bounded 3-slot scratch pools cleared on `onTrimMemory()`, `@Volatile` `TilePaletteGate` fast-path).
  - **Zero Daytime Cold-Boot Double-Decode & Isolated Network I/O**: `LacettiApp` resolves initial CAN headlight state before constructing `TileRepository(initialNight = ...)` and `NativeMapView` applies `setNightMode` via a guarded `SideEffect` prior to Frame 1; a dedicated lazy `networkFetchDispatcher = Dispatchers.IO.limitedParallelism(2)` ensures slow 4G never starves local MBTiles decoding; `TileValidation` strictly validates `RIFF/WEBP` (`VP8`/`VP8L`/`VP8X`, `<= 512 px`) and `PNG` (`<= 1024 px`) headers (`<= 1 MiB` cap), and `MbtilesReader` rejects `VIRTUAL TABLE` and symlinks (`NOFOLLOW_LINKS`).
- **Cold-Start, Low-RAM PSS & PowerVR GE8320 Zero-FBO Discipline**:
  - Verified on reference `1280×720 @ 213 dpi` emulator (`0` `logcat` errors, `0` `IllegalArgumentException` on WebP/`inBitmap`, crisp Day & Night WebP tiles, plus visual WCAG AA verification of cross-hue `60°/240°` and `240°/60°` `CUSTOM_HUE`): **APK `18.99 → 13.48 MiB` (`−29.0%`)**, **first-boot `1,620 → 528 ms`** (`−28.5%` vs `738 ms` PNG v3.0), **cold-start median `860 → 545–551 ms`**, **threads `35 → 25`**, **CPU `p50/p90` `6/9 ms` / GPU `p99` `3 ms`**, **`Layers Total = 0.00 KB` (`numLayers = 0`)**. Driven by `IdleHandler` (+500 ms fallback) deferred receiver/observer registration, `MainActivity.isFirstResume` deduplication, `160×90` `AuroraBackdrop`, cached `LacettiText` `TextStyle`, narrow `distinctUntilChanged` telemetry slices, `limitedParallelism(2)` icon decoding, lazy `PrefsStore`/`NavMediaHub` services, pure-DEX packaging (`0` `.so`), and expanded `271`-rule Frame-1 `baseline.prof`.
- **Hard-Oracle Reliability Hardening (10 Production Bugs Caught & Fixed)**:
  - `GeoMath`: strict `[0.0, 360.0)` postcondition in `AngleUnwrapper.normalizeAngle360` for negative subnormals (`-Double.MIN_VALUE`, `-1e-15`, `-0.0`) + symmetric Y clamping in `MapFrustumCuller.computeVisibleBoundsInto` (`minTy <= maxTy`).
  - `SettingsBackupCodec` + `LacettiTheme`: lossless `Float` hue normalization without crossing `512f` (eliminates 1-LSB mantissa drift such as `326.1f → 326.09998f` across backup round-trips).
  - `AvrcpMediaParser`: `.isFinite()` guard for AOSP `ACTION_AOSP_METACHANGED`/`PLAYSTATECHANGED` numeric extras so `NaN`/`±Infinity` returns `null` instead of spuriously pausing playback.
  - `Elm327Protocol`: leading/trailing digit/sign boundaries on `ATRV` battery voltage (rejecting 3-digit `"114.2V"` and negative `"-12.5V"`) and strict hex validation in compact `ATS0` Mode 01 parsing (preventing mid-payload `"4105ZZ82"` corruption from being spliced into valid readings).
  - `TripComputer`: separate latest valid fix `(lastValidLat, lastValidLon, lastFixMs)` vs distance anchor `(lastLat, lastLon)` — rejects 1-second 5 km GPS teleports after extended parked waits and prevents out-of-order parked clock rollbacks from rewinding `movingMs`.
  - `LacettiTheme`: dynamic `nightLegibleText`/`dayLegibleText` contrast solvers enforcing WCAG 2.1 AA (`>= 4.50:1`) for `textHero`, `textPrimary`, `textSecondary`, and `accentText` across all `360°×360°` `(accentHue, textHue)` pairs on `accentSoft@cardElevated` (Day & Night, Wallpaper & OLED).
  - `YandexNavParser`: 512-char input cap, strictly O(n) possessive non-backtracking regexes (slashing 10,000-char ReDoS stress time from **`12,994 ms → 7 ms`**, **1,856× faster**), plus Unicode space (`\u00A0`, `\u2009`, `\u202F`) and zero-width char normalization for real Russian navigation notifications.
- **Verified YT5760B Firmware Integration (`GalaRadio`, `BTSuite`, `MtkBluetooth`, CAN/ILL) & FM Race Protection**:
  - `RadioController` uses FGS-first `startForegroundService(isplay=1)` on play/tune, a latched `oemRadioPotentiallyAlive` flag (verified against `GalaRadio.apk`'s `0` static `<receiver>` manifest entries -> closes cold-boot `boot_xyapkstart=1` and `setaudiotogps` zombie races), package-scoped `MAINUI_UPDATE` (`KillAppSync` / `?com.acloud.stub.extradio?`) + `xy.fmradio.quit` teardown on **Mute** and external audio focus loss (including `NavMediaHub` fallback-notification and legacy AOSP rising-edge takeovers strictly outside `stateLock`), non-blocking `350 ms` rapid Mute→Play/Tune/Seek deferral, and a `400 ms` stale-GPS guard. Includes acyclic `AvrcpMediaParser`, 4-tier `DayNightController`, `ScreenBrightnessController`, multi-item maintenance tracker, winter `EngineThermalMonitor` + `EngineAlertBanner`, `NightHighwayOverlay`, and `22dp` right-bezel App Drawer swipe arbitration.
- **3 Curated Skins + 10 Modular Widgets + 4×3 App Drawer**: **Ambient Horizon**, **Teyes Cockpit**, and **Night Drive** tailored to `961.5 × 480.75dp` (`~414.75dp` net above the 52dp EasyRemind navbar), quick Day/Night header pill, and 360° RGB accent/text wheel.

## Reference Hardware Passport (`YT5760B`)

- **SoC / ABI**: `ZHANGXUN-YT5760B` (`AutoChips AC8259SV` / `ac8257`, 8× `armeabi-v7a` 32-bit).
- **OS (Pie Spoofing)**: real **Android 9.0 Pie** core (`ro.build.id=PPR1.180610.011`, `vndk=28`, `PackageManager sdkVersion=28`, `Linux 4.9.117`) spoofing `Android 10 / SDK 29`.
- **Memory & Storage**: real **3.0 GiB DRAM** (`~2.76 GiB` usable, `ro.config.low_ram=true`, `heapgrowthlimit=128m`) and **64 GB eMMC**.
- **Display**: physical **`1280×720 @ 60 Hz, 160 dpi`** (`wm size 2000×1200` OEM spoof), launcher UI viewport `1280×720 @ 213 dpi`.

## Building & Installation

### Build Release APK (JDK 17 + 91 Hard-Oracle JVM JUnit Tests + 58 Bench Pester Tests)
1. Copy [`local.properties.example`](local.properties.example) to gitignored `local.properties` and generate your local signing keystore (`keystore/launcher.keystore`) using the `keytool` command inside that file.
2. Run:
```powershell
powershell -ExecutionPolicy Bypass -File .\build.ps1
```
Run offline PowerShell bench tests (Pester 6.2.0, 0 ADB):
```powershell
powershell -ExecutionPolicy Bypass -Command "Import-Module Pester -MinimumVersion 5.0 -Force; Invoke-Pester .\tools\bench\Bench.Tests.ps1 -Output Detailed"
```
Rebuild the bundled offline map `siberia_base.mbtiles` (requires Node 24+ with `node:sqlite`):
```powershell
powershell -ExecutionPolicy Bypass -File .\build.ps1 -RebuildTiles
```
On Linux/macOS (unit tests & debug lint without signing credentials):
```bash
./gradlew testDebugUnitTest lintDebug --no-daemon --console=plain
```

### Bench Deployment, Gate-0 Smoke Test & Reversible Pie Toolkit (`tools/bench/`)
Full instructions, the verified 145-package matrix, 19 Pie-verified reversible settings, optional reversible optimization switches (`-ApplyBackgroundLockdown`, `-SwitchToAospIme`, `-OptimizeDailyApps`), and non-root YT5760B ceiling boundaries are documented in [docs/BENCH_AND_DEBLOAT.md](docs/BENCH_AND_DEBLOAT.md) (Russian):
```powershell
# 1. Full pre-backup + optional ROM binary pull (incl. QuickBootManager, GalaRadio, BTSuite, EasyRemind)
powershell -ExecutionPolicy Bypass -File .\tools\bench\01-backup.ps1 -PullRomBinaries

# 2. Install APK + mandatory Gate-0 Smoke Test (native+Java crash checks, verifier restored in finally, always-on speed-profile)
powershell -ExecutionPolicy Bypass -File .\tools\bench\02-install-and-smoke.ps1

# 3. After inspecting gate0.png — set default HOME + ART speed-profile
powershell -ExecutionPolicy Bypass -File .\tools\bench\02-install-and-smoke.ps1 -SetDefaultHome

# 4. Preview & apply reversible Category-A debloat (24 packages) + 19 Pie settings + optional background lockdown
powershell -ExecutionPolicy Bypass -File .\tools\bench\03-debloat.ps1 -Mode Preview
powershell -ExecutionPolicy Bypass -File .\tools\bench\03-debloat.ps1 -Mode ApplySafe -ApplySafeSettings -ApplyBackgroundLockdown
```

## Documentation (Russian)

- [Bench & Debloat Playbook (`docs/BENCH_AND_DEBLOAT.md`)](docs/BENCH_AND_DEBLOAT.md)
- [Architecture (`docs/ARCHITECTURE.md`)](docs/ARCHITECTURE.md)
- [User Guide (`docs/USER_GUIDE.md`)](docs/USER_GUIDE.md)

## License & Data Attribution

- Source code is licensed under the **[MIT License](LICENSE)**.
- Map tiles: © [OpenStreetMap](https://www.openstreetmap.org/copyright) contributors (ODbL).
- Weather data: [Open-Meteo](https://open-meteo.com/) (CC BY 4.0).
