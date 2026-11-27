# DriveDeck OS 3.0

[🇷🇺 Русский](README.md) | **🇬🇧 English**

[![Android CI](https://github.com/pavelcanton/drivedeck-os/actions/workflows/ci.yml/badge.svg)](https://github.com/pavelcanton/drivedeck-os/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/pavelcanton/drivedeck-os)](https://github.com/pavelcanton/drivedeck-os/releases/latest)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

Open-source universal automotive launcher for Android head units (**Kotlin 2.0.21 + Jetpack Compose**, zero WebView, zero Leaflet, zero Material3), engineered and field-verified on real **YT5760B (`AutoChips AC8259SV`, real Android 9.0 Pie core spoofing Android 10 / SDK 29, 3.0 GiB DRAM / `low_ram=true`, physical panel `1280×720 @ 60 Hz 160 dpi`, UI viewport `1280×720 @ 213 dpi`)** hardware in a reference **Chevrolet Lacetti (J200)**.

To keep in-place upgrades seamless on existing head-unit installations, `applicationId = "tools.hulauncher"`, the release signing certificate, and `SharedPreferences` (`lacetti_drive_os_v3`) are preserved, while the displayed vehicle name on the dashboard and maintenance card is freely user-editable (neutral by default).

## Screenshots (`1280×720 @ 213 dpi`)

| Home Screen (Ambient Horizon + Hybrid OBD-II) | OBD-II Slot & Preset Picker |
|---|---|
| ![Ambient Horizon + Hybrid OBD-II](docs/images/home-ambient-obd-hybrid.png) | ![OBD-II Slot Picker](docs/images/picker-obd-slots.png) |

| Editable Vehicle Name & Maintenance Card | 5-Slot Quick Actions Picker |
|---|---|
| ![Vehicle Name & Maintenance](docs/images/settings-vehicle-name.png) | ![Quick Actions Picker](docs/images/picker-quick-actions.png) |

## Verified Release Artifact Passport

| Property | Verified Value |
|---|---|
| App Label | `DriveDeck OS` (neutral open-source brand; vehicle name is user-editable in Settings) |
| Release APK | `DriveDeck-OS-v3.0.0-armeabi-v7a.apk` ([GitHub Releases](https://github.com/pavelcanton/drivedeck-os/releases/latest)) / local `out/launcher.apk` |
| Package ID | `tools.hulauncher` (in-place upgrade over previous installs without losing preferences or odometer) |
| Version | `versionCode = 4`, `versionName = 3.0.0-compose` |
| SDK | `minSdk = 26`, `targetSdk = 28`, `compileSdk = 34` |
| APK Size | `19,935,456 bytes` (`19.01 MiB`), including `18,726,912 bytes` (`17.86 MiB`) offline Siberia base map |
| APK SHA-256 | `400f011026fb0ca0389bd32e74a33654dbab86dfc5dc52c477a6f51e5b84520c` |
| Single-DEX | Single **`classes.dex` (`2,362,184 B`, `14,996` methods, `2,836` classes)**, no `classes2.dex`; Material3 completely removed (`LacettiText` on `foundation.text.BasicText`); R8 + `isShrinkResources = true`, **`0` `Log.v/d/i/isLoggable` calls**, `usesCleartextTraffic="false"` + `network_security_config.xml`, deterministic APK (`vcsInfo.include = false`, `dependenciesInfo.includeInApk = false`) |
| ART Profiles | `assets/dexopt/baseline.prof` (`4,299 B`) + `assets/dexopt/baseline.profm` (`556 B`) |
| Native ABI | **`armeabi-v7a` only** (`7,252 B`) for 32-bit AC8259 userspace (`arm64-v8a`/`x86`/`x86_64` stripped) |
| Locales | `ru`, default (`en`) (`resourceConfigurations += listOf("ru", "en")`) |
| Signing | v1/v2/v3 (`apksigner verify --min-sdk-version 21` PASS, `zipalign` PASS); signing credentials loaded strictly from gitignored `local.properties` / Gradle `-P` / env (`LACETTI_KS_PASS`, `LACETTI_KEY_PASS`) |
| Bundled Offline Map | `assets/map/siberia_base.mbtiles` — **1,072 valid PNG tiles** (`17.86 MiB`), continuous **`z6–z16`**, 0 corrupt/placeholder tiles, `PRAGMA integrity_check = ok` |
| JVM JUnit Tests | **15 suites / 275 tests PASS** (Debug + Release: 0 failures, 0 errors, 0 skipped) |
| Codebase Quality | `66` `main` Kotlin files (`24,917` LOC, every file `<= 760` LOC — **Deslop Please 6/6 APPROVE**, `0` package cycles, `0` file tangles, `0` `.clip()` FBO masks, **GSD 6-Pillar Automotive UI 24/24 APPROVE** Day & Night, 360° WCAG AA `>= 4.51:1`) + `15` test files (`11,266` LOC) + `5` PowerShell bench scripts (`6/6` AST PASS), `0` compiler warnings, `lintRelease`: **`0` errors** |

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
- **Native 3D Canvas Map Engine (No WebView / No Leaflet)**:
  - Compose `Canvas` + `android.graphics.Camera` (`44°` 3D tilt & 2D mode, wrap-safe Course-Up, draw-phase `State<Float>` reads, inverse-matrix SAT frustum culling `<= 32` tiles, speed-adaptive zoom with `3.5 s` hysteresis, IO-side 64K `RGB_565` LUT night tinting, `MbtilesReader` `@Volatile closed` guard under `rwLock.write`, 5-tier tile pipeline with external `/sdcard` MBTiles, `256 MB` disk cache + `.nomedia`, bundled `siberia_base.mbtiles`, 4G OSM `Semaphore(2)` + `OsmTileBackoffGate`, and GPU ancestor crop).
- **PowerVR GE8320 Zero-FBO, Ergonomics & `low_ram=true` Discipline**:
  - **0** `.clip(RoundedCornerShape / CircleShape)` FBO masks, **0** `Modifier.shadow`, **0** Material3, `0` `Scratch RenderTarget` confirmed on hardware (`33.68 MiB` PSS, `594 ms` cold start, `0` Missed Vsync) and emulator (`18/18` PNGs, `Layers Total: 0.00 KB`, `0` `logcat` errors); 10 `LocalDashboardActive` leaf gates + `HybridTelemetrySlice` isolating widgets from 1–3 Hz OBD emissions; lifecycle-gated `AnimatedRadioBars` (`0 Hz` background), event-driven clock/Day-Night ticks, 360° WCAG AA contrast (`>= 4.51:1`) across Day & Night, `>= 42dp` automotive touch targets, direct secondary app launch (2GIS, Spotify, VK, Torque) preserving `GalaRadio`/`Car Scanner` hooks, and live whole-minute black-ice cache freshness.
- **Verified YT5760B Firmware Integration (`GalaRadio`, `BTSuite`, `MtkBluetooth`, CAN/ILL)**:
  - FGS-first `RadioController` (4 editable FM presets + station directory), acyclic `AvrcpMediaParser` (AutoChips AVRCP with `60 s` TTL and AOSP stub filtering), 4-tier `DayNightController` (`MANUAL → CAN_BUS → SOLAR → CLOCK`), optional `ScreenBrightnessController`, multi-item maintenance tracker (Oil + OBD moto-hours, Timing belt, Spark plugs, Brake fluid, Insurance with numeric keypad), winter `EngineThermalMonitor` + `SoftChimePlayer` + global `EngineAlertBanner`, `NightHighwayOverlay`, black-ice indicator, and `22dp` right-bezel App Drawer swipe arbitration (`PointerEventPass.Initial`) that coexists cleanly with 3D-map panning.
- **3 Curated Skins + 10 Modular Widgets + 4×3 App Drawer**: **Ambient Horizon**, **Teyes Cockpit**, and **Night Drive** tailored to `961.5 × 480.75dp` (`~414.75dp` net above the 52dp EasyRemind navbar), quick Day/Night header pill, and 360° RGB accent/text wheel.

## Reference Hardware Passport (`YT5760B`)

- **SoC / ABI**: `ZHANGXUN-YT5760B` (`AutoChips AC8259SV` / `ac8257`, 8× `armeabi-v7a` 32-bit).
- **OS (Pie Spoofing)**: real **Android 9.0 Pie** core (`ro.build.id=PPR1.180610.011`, `vndk=28`, `PackageManager sdkVersion=28`, `Linux 4.9.117`) spoofing `Android 10 / SDK 29`.
- **Memory & Storage**: real **3.0 GiB DRAM** (`~2.76 GiB` usable, `ro.config.low_ram=true`, `heapgrowthlimit=128m`) and **64 GB eMMC**.
- **Display**: physical **`1280×720 @ 60 Hz, 160 dpi`** (`wm size 2000×1200` OEM spoof), launcher UI viewport `1280×720 @ 213 dpi`.

## Building & Installation

### Build Release APK (JDK 17 + 275 JVM JUnit Tests)
1. Copy [`local.properties.example`](local.properties.example) to gitignored `local.properties` and generate your local signing keystore (`keystore/launcher.keystore`) using the `keytool` command inside that file.
2. Run:
```powershell
powershell -ExecutionPolicy Bypass -File .\build.ps1
```
Rebuild the bundled offline map `siberia_base.mbtiles` (requires Node 24+ with `node:sqlite`):
```powershell
powershell -ExecutionPolicy Bypass -File .\build.ps1 -RebuildTiles
```
On Linux/macOS (unit tests & debug lint without signing credentials):
```bash
./gradlew testDebugUnitTest lintDebug --no-daemon --console=plain
```

### Bench Deployment, Gate-0 Smoke Test & Reversible Debloat (`tools/bench/`)
Full instructions and the verified 143-package matrix are documented in [docs/BENCH_AND_DEBLOAT.md](docs/BENCH_AND_DEBLOAT.md) (Russian):
```powershell
# 1. Full pre-backup + optional ROM binary pull
powershell -ExecutionPolicy Bypass -File .\tools\bench\01-backup.ps1 -PullRomBinaries

# 2. Install APK + mandatory Gate-0 Smoke Test (WITHOUT switching HOME)
powershell -ExecutionPolicy Bypass -File .\tools\bench\02-install-and-smoke.ps1

# 3. After inspecting gate0.png — set default HOME + ART speed-profile
powershell -ExecutionPolicy Bypass -File .\tools\bench\02-install-and-smoke.ps1 -SetDefaultHome

# 4. Preview & apply reversible Category-A debloat (24 packages) + safe settings
powershell -ExecutionPolicy Bypass -File .\tools\bench\03-debloat.ps1 -Mode Preview
powershell -ExecutionPolicy Bypass -File .\tools\bench\03-debloat.ps1 -Mode ApplySafe -ApplySafeSettings
```

## Documentation (Russian)

- [Bench & Debloat Playbook (`docs/BENCH_AND_DEBLOAT.md`)](docs/BENCH_AND_DEBLOAT.md)
- [Architecture (`docs/ARCHITECTURE.md`)](docs/ARCHITECTURE.md)
- [User Guide (`docs/USER_GUIDE.md`)](docs/USER_GUIDE.md)

## License & Data Attribution

- Source code is licensed under the **[MIT License](LICENSE)**.
- Map tiles: © [OpenStreetMap](https://www.openstreetmap.org/copyright) contributors (ODbL).
- Weather data: [Open-Meteo](https://open-meteo.com/) (CC BY 4.0).
