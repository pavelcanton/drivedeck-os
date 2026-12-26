# DriveDeck OS

[🇷🇺 Русский](README.md) | **🇬🇧 English**

[![Android CI](https://github.com/pavelcanton/drivedeck-os/actions/workflows/ci.yml/badge.svg)](https://github.com/pavelcanton/drivedeck-os/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/pavelcanton/drivedeck-os)](https://github.com/pavelcanton/drivedeck-os/releases/latest)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

Open-source automotive launcher for Android head units built with **Kotlin + Jetpack Compose** (no heavy WebView or bloated UI toolkits). Designed and road-tested on real **YT5760B** hardware (`AutoChips AC8259SV`, 3 GB RAM, `1280×720`) to boot fast, stay light on memory, and hold smooth 60 fps even on modest head units.

> **UI Language Note:** All on-screen automotive UI controls, alerts, and dialogs inside the APK are currently localized in **Russian (`ru_RU`)**; English labels quoted below describe the corresponding Russian UI controls.

## Screenshots

> **Screenshot Environment Note (`docs/images/*.png`):** All 14 reference `v3.0.4` screenshots are captured live on a YT5760B-geometry Android Emulator (`1280×720 @ 213 dpi`, Kemerovo mock GPS, binary-safe `adb shell screencap -p /data/local/tmp/...` + `adb pull` via [`tools/bench/capture-screenshots.ps1`](tools/bench/capture-screenshots.ps1) with Zero-FBO `Layers Total = 0.00 KB` verification). Hardware-bound subsystems (ELM327 BLE GATT adapter and stock `GalaRadio` FM tuner) are verified on physical YT5760B head-unit hardware.

| Ambient Horizon (Night, 3D Map & `★` Places) | Ambient Horizon (Day, Ceramic UI & `★` Places) |
|---|---|
| ![Ambient Horizon Night](docs/images/home-ambient-night.png) | ![Ambient Horizon Day](docs/images/home-ambient-day.png) |

| Yandex Maps Route on 3D Mini-Map | Offline Saved Places `★` (Up to 8 Bookmarks) |
|---|---|
| ![Yandex 3D Route Overlay](docs/images/route-yandex-3d.png) | ![Offline Saved Places](docs/images/saved-places-overlay.png) |

| Ambient Horizon (Day + OBD-II & Weather) | Teyes Cockpit (Night, Left Rail & FM) |
|---|---|
| ![Ambient Horizon Day + OBD](docs/images/home-ambient-obd-hybrid.png) | ![Teyes Cockpit](docs/images/skin-teyes-cockpit.png) |

| Night Drive (Night, Radio, Trip & Media) | Night Highway Mode (OLED) |
|---|---|
| ![Night Drive](docs/images/skin-night-drive.png) | ![Night Highway](docs/images/night-highway-oled.png) |

| 5×3 App Drawer | Skin & 360° RGB Color Customizer |
|---|---|
| ![App Drawer](docs/images/app-drawer.png) | ![Customizer](docs/images/customizer-rgb-wheels.png) |

| Acoustic Safety Co-Pilot Settings | Vehicle Name, Maintenance, Odometer & Insurance |
|---|---|
| ![Safety Co-Pilot](docs/images/customizer-safety-copilot.png) | ![Vehicle & Maintenance](docs/images/settings-vehicle-name.png) |

| OBD-II Sensor & Preset Picker | Quick Actions Picker |
|---|---|
| ![OBD-II Picker](docs/images/picker-obd-slots.png) | ![Quick Actions Picker](docs/images/picker-quick-actions.png) |

## Key Features

- **3 Skins + Night Highway OLED**: **Ambient Horizon**, **Teyes Cockpit**, **Night Drive**, pure-black Night Highway mode (with dark non-glare toasts), automatic Day/Night switching (CAN headlights or sunrise/sunset), spacious 6-button `13.5sp` dock, 3-button edit dock, and `1°`-quantized 360° RGB accent/text color customization.
- **Offline 3D Map, Saved Places (`★`), 2GIS & 2-Tap Route Overlay**: built-in offline map works with zero internet, **Offline Saved Places** (up to 8 Home/Work/Garage/Gas/Service bookmarks with WCAG 2.2 SC 1.4.11 focus borders and 0dp-reflow delete buttons) launches one-tap offline routing, **long-pressing `★` on the map** starts a 1-tap route **Home**, and **Share → Mini-map** from **Yandex Maps** or **2GIS** (`2gis.ru`, `dgis://`) draws your route alongside live turn-by-turn banners, ETA, 2-step route clear confirmation, and a 5 s **Undo** pill.
- **Background Safety Co-Pilot & Drive-Lock**: runs process-scoped (`SafetyCoPilotRuntime`), so fatigue tracking (2h / 3h with auto-reset) and non-intrusive audio cues (coolant/battery emergencies, speed-threshold exceedance) keep working while navigating in Yandex Maps, 2GIS, or ZLink; toggleable **Drive-Lock** (`≥10 / <5 km/h`, `DriveLockPolicy`) hides widget-editing controls while moving (swapping `Edit` ↔ `★ Places` on Teyes's left rail), blocks text/keypad input, Saved Places mutations, App Drawer pin toggles, and widget/pin pickers without blocking `Theme`, map, radio, media, or driving controls.
- **Modular Home Grid, WCAG 2.2 Accessibility & 5 Tier-2 Automotive Sheets + Notice Pill (`7` files in `ui/sheets/`)**: resizable S/M/L widgets (3D map with always-reachable `★` during active nav, explicit 1-tap **Home** pill, and clickable GPS/map health pill, media card with track progress bar & optimistic play/pause, FM radio with seek cue, speedometer, **Dual Trip A/B** with header Trip History shortcut, OBD-II gauges with clickable MIL badge, weather with **5-day offline forecast & next-day Siberian black-ice outlook**, quick actions, pinned apps, and Android widgets), **1-tap header Audio Mute chip** (long press opens Audio & Apps sheet), **fixed non-scrolling 2-row Tools grid**, D-pad/TalkBack focus rings & modal focus containment, **30-trip offline history + automatic Last-Parked GPS pin**, **strictly read-only OBD-II Mode 03 DTC viewer + typed `ObdDiagReason` diagnostics & BT Settings CTA + Speed-Density / fill-up fuel economy estimator**, **universal Mute / Volume / opt-in Cold-Boot Safe Volume Cap + preferred Nav/Music bindings** (`Yandex Music`, `Zvuk`, `AIMP`, `Poweramp`, `Spotify`), and **6-subsystem health diagnostics** (live `PrefsStore` health & distinct MBTiles diagnostic codes) with 1-tap SD rescan and PII-redacted support report export.
- **Bluetooth OBD-II Trip Computer (BLE)**: disabled by default; runs quietly without disturbing hands-free calls (on Android 12+ requests `BLUETOOTH_CONNECT` with an inline **«Разрешить BT»** cue when denied), supporting 15 assignable metrics, 4 presets, and read-only Mode 03 DTC inspection (never issues Mode 04 clear).
- **Stock FM Radio & Media Controls**: integrates with YT5760B stock FM (`GalaRadio`), 4 editable presets with 2-tap inline label picker, Yandex Music, Zvuk, AIMP, Poweramp, Bluetooth Audio, and steering-wheel media keys.
- **Maintenance & Insurance Tracker**: editable vehicle name, exact odometer, and reminders for oil, timing belt, spark plugs, brake fluid, and insurance renewal (with a 1-tap **`+1 год`** keypad shortcut).
- **JSON Backup with Rotation & 60 s Undo**: export and restore all preferences, widget layouts, **Dual Trip A/B (`dualTrip`)**, preferred apps, fuel calibration, and odometer state via `/sdcard/hulauncher/backup.json` (schema v4, `backup.prev.json` rotation, 6-cause import diagnostics, and 60-second rollback).

## Quick Start

### Option 1 — Simple USB APK Install (1 Minute)

1. Download the latest `DriveDeck-OS-v3.0.4-armeabi-v7a.apk` from **[Releases](https://github.com/pavelcanton/drivedeck-os/releases/latest)**.
2. Install it on your head unit — upgrades cleanly in place without losing settings or odometer data (`tools.hulauncher`).
3. Grant location access on first launch and set **DriveDeck OS** as your default Home app. **YT5760B (`Android 9`, `ro.config.low_ram=true`) note**: on USB APK installs, Android blocks the manual Notification Access toggle in Settings (Bluetooth AVRCP tracks and steering-wheel keys still work out of the box); for full album art and Yandex Navigator turn banners, grant Notification Access via ADB using `02-install-and-smoke.ps1` (see Option 2 and the [FAQ](docs/USER_GUIDE.md#9-решение-проблем-faq)).

### Option 2 — Full Head-Unit Setup & Optimization in 3 Minutes (`tools/bench/`)

If you have a similar **YT5760B / AutoChips AC8259 (XYAuto, Android 9 Pie / "Android 10")** head unit, [`tools/bench/`](tools/bench/) includes ready-to-use PowerShell scripts to install the launcher and safely speed up the unit. Every change is **100% reversible** and backed up automatically before touching the device.

**USB ADB (auto-select without `-Serial`)** — works **only** when exactly one online USB ADB device is connected (`bench-common.ps1` intentionally refuses to auto-select TCP/Wi-Fi devices as a safety guard):

```powershell
# 1. Full backup of settings, packages, and current Home launcher (run first)
powershell -ExecutionPolicy Bypass -File .\tools\bench\01-backup.ps1

# 2. Install APK + automatic startup smoke check (does not change Home yet)
#    Defaults to .\out\launcher.apk and verifies SHA-256 against the sibling apk-sha256.txt;
#    if passing a downloaded release APK via -ApkPath, place its matching apk-sha256.txt beside it (or use .\out\launcher.apk)
powershell -ExecutionPolicy Bypass -File .\tools\bench\02-install-and-smoke.ps1 -ApkPath .\out\launcher.apk

# 3. Once verified on screen — set as default Home and compile ART speed-profile
powershell -ExecutionPolicy Bypass -File .\tools\bench\02-install-and-smoke.ps1 -ApkPath .\out\launcher.apk -SetDefaultHome

# 4. Dry-run preview (read-only; shows the 24 safe-to-disable bloat packages)
powershell -ExecutionPolicy Bypass -File .\tools\bench\03-debloat.ps1 -Mode Preview

# 5. Apply safe optimization: disables 24 background bloat packages + verified speed tweaks
#    (FM radio, Bluetooth, CAN bus, reverse camera, audio, and ZLink are hard-protected)
powershell -ExecutionPolicy Bypass -File .\tools\bench\03-debloat.ps1 -Mode ApplySafe -ApplySafeSettings -ApplyBackgroundLockdown
```

**Wi-Fi / TCP ADB (`-Serial <head-unit-ip>:5555` is mandatory on every script):**

```powershell
adb connect <head-unit-ip>:5555
powershell -ExecutionPolicy Bypass -File .\tools\bench\01-backup.ps1 -Serial <head-unit-ip>:5555
powershell -ExecutionPolicy Bypass -File .\tools\bench\02-install-and-smoke.ps1 -Serial <head-unit-ip>:5555 -ApkPath .\out\launcher.apk
powershell -ExecutionPolicy Bypass -File .\tools\bench\02-install-and-smoke.ps1 -Serial <head-unit-ip>:5555 -ApkPath .\out\launcher.apk -SetDefaultHome
powershell -ExecutionPolicy Bypass -File .\tools\bench\03-debloat.ps1 -Serial <head-unit-ip>:5555 -Mode Preview
powershell -ExecutionPolicy Bypass -File .\tools\bench\03-debloat.ps1 -Serial <head-unit-ip>:5555 -Mode ApplySafe -ApplySafeSettings -ApplyBackgroundLockdown
powershell -ExecutionPolicy Bypass -File .\tools\bench\04-diag-and-hotfix.ps1 -Serial <head-unit-ip>:5555 -ColdStartBench -RadioProbe
```

Extra options:
- All `tools/bench/01..04*.ps1` scripts, `capture-screenshots.ps1`, and `build.ps1` support safe dry-run **`-WhatIf`**; `03-debloat.ps1` is modularized (`debloat-catalog.ps1`, `debloat-rollback.ps1`) and also supports `-SwitchToAospIme`, `-OptimizeDailyApps`, and `-RollbackFile <path>`.
- **One-command full rollback** anytime (pass `-Serial <head-unit-ip>:5555` for Wi-Fi ADB):
  ```powershell
  powershell -ExecutionPolicy Bypass -File .\tools\bench\03-debloat.ps1 -Mode Rollback
  ```
- Cold-start benchmark, FM radio check, **7-check ADB Doctor** (`-Doctor`, fast read-only `-DoctorOnly`, structured `-Json`; inside the app `HealthDiagnosticsSheet` tracks **6 runtime subsystems**), PII sanitization (`-Redact`), binary-safe Zero-FBO screenshot capture (`capture-screenshots.ps1`), plus explicit unsafe signature-pin override (`-SkipSignatureVerification` on `02-install-and-smoke.ps1`):
  ```powershell
  powershell -ExecutionPolicy Bypass -File .\tools\bench\04-diag-and-hotfix.ps1 -ColdStartBench -RadioProbe
  powershell -ExecutionPolicy Bypass -File .\tools\bench\04-diag-and-hotfix.ps1 -DoctorOnly -Json -Redact
  powershell -ExecutionPolicy Bypass -File .\tools\bench\capture-screenshots.ps1 -VerifyZeroFbo -FreezeAnimations
  ```

See **[docs/BENCH_AND_DEBLOAT.md](docs/BENCH_AND_DEBLOAT.md)** (Russian) for the full package matrix and device notes.

## Real-World Results on YT5760B (3 GB RAM)

| Metric | Before Optimization | Now (`v3.0.4`, `versionCode = 8`) | Impact |
|---|---:|---:|---:|
| **APK Size (uncompressed `classes.dex` + WebP map)** | `19.91 MB` (`18.99 MiB`) | **`16.34 MB` (`15.59 MiB`)** (`16,344,788 B`, `classes.dex` `3,293,720 B`, `25` zip entries, `0` `.so`, `0` `apksigner` warnings) | **`−17.9%` + direct-`mmap` DEX** |
| **First Launch / Cold Start** | `1.62 s` / `860 ms` | **`0.53 s`** / **`~550 ms`** (API 30 emulator median `581 ms`; `baseline.prof` `5,447 B` / `profm` `696 B`, `80` Frame-1 `HSPL`, `0` dead R8) | **`−67%` / `−36%`** |
| **Idle Memory & Rendering** | `~50 MB`, GPU layer stalls | **`~32–38 MB` on YT5760B** (`40.7–51.3 MB` on API 30 emulator, `Layers Total = 0.00 KB` on API 28 Pie & API 30) | **Smooth 60 fps** |
| **Automated Tests & Core Coverage** | — | **`1,974` tests (`1,611` JVM + `318` Pester + `45` Node), JaCoCo BRANCH `95.02%`** | **`0` `Thread.sleep`, `0` `@Ignore`** |

## Building from Source & Documentation

Requires **JDK 17**, **Node.js 24+** (`node:sqlite` for offline map verification and Node tests), and Android SDK (`API 34` / `build-tools 34.0.0`). Copy [`local.properties.example`](local.properties.example) to `local.properties` and create a local keystore following the instructions inside. Deterministic `v3.0.4` release APK SHA-256: `87c0a8e32be8fc306a58080317ea290431866c532f4fc32a64562411d0cae6d0` (V1+V2+V3 signed, `0` `apksigner` warnings, cert `cf18fdc6...01da`).

When building with your own keystore, set `DRIVEDECK_EXPECTED_CERT_SHA256` (in your environment or `local.properties`) to your certificate's SHA-256 fingerprint obtained via:
```bash
keytool -list -v -keystore keystore/launcher.keystore -alias hulauncher
```

```powershell
# Standard release APK build + Node/JVM unit tests (supports -SkipTests, -RebuildTiles, -WhatIf)
powershell -ExecutionPolicy Bypass -File .\build.ps1

# Full local CI-parity verification: Node (45) + Debug/Release JVM (1,611) + JaCoCo >=95% + lintRelease + single-DEX guard + Pester (318) + PSScriptAnalyzer
powershell -ExecutionPolicy Bypass -File .\build.ps1 -FullVerify

# Run offline tests for the PowerShell head-unit scripts standalone (no ADB needed)
powershell -ExecutionPolicy Bypass -Command "Import-Module Pester -MinimumVersion 5.0 -Force; Invoke-Pester .\tools\bench"

# Verify embedded offline MBTiles archive, run doctor diagnostics & run Node map-builder tests
node scripts/build_siberia_mbtiles.mjs --verify-only --allow-legacy-shipped --out app/src/main/assets/map/siberia_base.mbtiles
node scripts/build_siberia_mbtiles.mjs --doctor --allow-legacy-shipped --out app/src/main/assets/map/siberia_base.mbtiles
node --test scripts/build_siberia_mbtiles.test.mjs scripts/build_siberia_mbtiles.v7.test.mjs scripts/build_siberia_mbtiles.perf005.test.mjs scripts/build_siberia_mbtiles.cc7_41.test.mjs
```

```bash
# Run unit tests, JaCoCo >= 95% branch check & release lint on Linux / macOS
./gradlew testDebugUnitTest testReleaseUnitTest jacocoPureJvmBranchCheck lintRelease --no-daemon --console=plain
```

Detailed guides (Russian):
- **[User Guide](docs/USER_GUIDE.md)** — skins, widgets, OBD-II, FM radio, routes, and maintenance.
- **[Troubleshooting FAQ](docs/USER_GUIDE.md#9-решение-проблем-faq)** — 7 real head-unit scenarios (`low_ram` notifications, external MBTiles, ELM327 BLE vs SPP, Drive-Lock, signing-key upgrades, `backup.json` fallback, `https://` intents).
- **[Bench & Debloat Playbook](docs/BENCH_AND_DEBLOAT.md)** — full guide to `tools/bench/` scripts and YT5760B hardware.
- **[Architecture](docs/ARCHITECTURE.md)** — modules, offline map engine, services, and test suite.
- **[Project Handoff](HANDOFF.md)** — current branch/release status, next steps, and workstation check list.

## License & Data Attribution

- Source code is licensed under the **[MIT License](LICENSE)**.
- Map tiles: © [OpenStreetMap](https://www.openstreetmap.org/copyright) contributors (ODbL). When rebuilding or redistributing `siberia_base.mbtiles` via `scripts/build_siberia_mbtiles.mjs`, bulk scraping from OSMF public tile servers is **prohibited** ([Tile Usage Policy](https://operations.osmfoundation.org/policies/tiles/)) and actively blocked — render locally from a regional `.osm.pbf` extract (e.g. Geofabrik) into `--cache`, or configure a self-hosted / licensed raster tile endpoint via `--tile-url`.
- Online routing: [OSRM (Open Source Routing Machine)](https://project-osrm.org/) (**BSD-2-Clause**) using © OpenStreetMap contributors data (ODbL; report map errors at [https://www.openstreetmap.org/fixthemap](https://www.openstreetmap.org/fixthemap)). Primary endpoint: **FOSSGIS** (`https://routing.openstreetmap.de/routed-car/`, [FOSSGIS Terms of Use](https://www.fossgis.de/arbeitsgruppen/osm-server/nutzungsbedingungen/)); fallback endpoint: OSRM demo server (`https://router.project-osrm.org/`). Both volunteer endpoints are non-production only (1 req/s rate limit) — downstream MIT forks and commercial/production deployments must self-host OSRM or switch to a commercial routing service.
- Weather data: [Weather data by Open-Meteo.com (CC BY 4.0)](https://open-meteo.com/) — [https://creativecommons.org/licenses/by/4.0/](https://creativecommons.org/licenses/by/4.0/). Open-Meteo's free API is non-commercial only; commercial downstream MIT forks must obtain a paid Open-Meteo plan or switch weather providers.
