# DriveDeck OS

[🇷🇺 Русский](README.md) | **🇬🇧 English**

[![Downloads](https://img.shields.io/github/downloads/pavelcanton/drivedeck-os/total?style=flat-square&label=Downloads&color=22C55E)](https://github.com/pavelcanton/drivedeck-os/releases)
[![Release](https://img.shields.io/github/v/release/pavelcanton/drivedeck-os?style=flat-square&label=Release&color=3B82F6)](https://github.com/pavelcanton/drivedeck-os/releases/latest)
[![Android CI](https://github.com/pavelcanton/drivedeck-os/actions/workflows/ci.yml/badge.svg)](https://github.com/pavelcanton/drivedeck-os/actions/workflows/ci.yml)
[![Android 9+](https://img.shields.io/badge/Android-9%2B%20%28API%2026%2B%29-0F766E?style=flat-square)](https://github.com/pavelcanton/drivedeck-os/releases/latest)
[![Pure-DEX](https://img.shields.io/badge/Pure--DEX-0%20.so%20%7C%20Zero--FBO-6366F1?style=flat-square)](docs/ARCHITECTURE.md)
[![License: MIT](https://img.shields.io/badge/License-MIT-64748B?style=flat-square)](LICENSE)

Fast, clean open-source automotive launcher for Android head units built with **Kotlin + Jetpack Compose** — designed as a lightweight, ad-free replacement for sluggish stock shells and heavy WebView dashboards. It boots in half a second, works fully offline, holds smooth 60 fps even on modest 3 GB RAM head units (road-tested on **YT5760B** / `AutoChips AC8259SV`, `1280×720`), and brings maps, music, FM radio, OBD-II, weather, and maintenance together on one glare-free screen.

> **UI Language Note:** All on-screen automotive UI controls, alerts, and dialogs inside the APK are currently localized in **Russian (`ru_RU`)**; English labels quoted below describe the corresponding Russian UI controls.

> ### Download DriveDeck OS `v3.0.5` APK
> **[Download the latest release on GitHub →](https://github.com/pavelcanton/drivedeck-os/releases/latest)**
> Single `DriveDeck-OS-v3.0.5-armeabi-v7a.apk` package (**`16.33 MB`** / `15.57 MiB`, pure-DEX `0` `.so`). Upgrades **in place over older versions** (`tools.hulauncher`) without losing your settings, odometer, maintenance history, or presets.

## 2-Minute Installation

- **From a USB flash drive (no PC required):** download `DriveDeck-OS-v3.0.5-armeabi-v7a.apk` from **[Releases](https://github.com/pavelcanton/drivedeck-os/releases/latest)**, open it in your head unit's File Manager, grant Location access on first launch, and set **DriveDeck OS** as your default Home app ("Always").
  - *YT5760B (`Android 9`, `ro.config.low_ram=true`) note:* Bluetooth AVRCP tracks and steering-wheel keys work right away; because Android on `low_ram` blocks the manual Notification Access toggle in Settings, grant Notification Access via ADB using `02-install-and-smoke.ps1` if you want full Yandex Music artwork and Yandex Navigator turn banners (see [PC ADB Setup](#head-unit-setup--optimization-via-toolsbench) and the [FAQ](docs/USER_GUIDE.md#9-решение-проблем-faq)).
- **From a PC via ADB (recommended for YT5760B):** the reversible PowerShell toolkit in [`tools/bench/`](tools/bench/) creates a full backup, installs the APK with a Gate-0 smoke check, grants permissions, compiles ART `speed-profile`, and safely trims background bloat in 3 minutes.

## What Drivers Get

- **🗺️ Offline 3D Map + 2-Tap 2GIS & Yandex Maps Routing** — built-in offline Siberia map works with zero SIM/internet; **8 Offline Saved Places (`★`)** (Home, Work, Garage, Dacha, Gas, Service) with an explicit 1-tap **Home** pill and long-press `★` instant route home. Tap **Share → Mini-map** in **Yandex Maps** or **2GIS** (`2gis.ru`, `dgis://`, including Russian prose captions like `"Ж/д вокзал"` and `|` route URLs) to overlay the road polyline, live turn banners, arrival clock `→ HH:MM`, and a 5 s **Undo** pill. Online routing automatically fails over from FOSSGIS to the backup OSRM mirror, with instant offline great-circle fallback.
- **🎵 Stock FM Radio, Music & 1-Tap `Mute`** — controls the stock YT5760B FM tuner (`GalaRadio`, 4 editable presets with labels) without unexpected FM wakeups after reverse gear; integrates with **Yandex Music**, **Zvuk**, **AIMP**, **Poweramp**, **Spotify**, Bluetooth Audio, and steering-wheel keys; smooth track progress bar (`0 Hz` when paused or backgrounded); plus a **1-tap `Mute` chip** right in the top bar (long press opens Audio volume, Cold-Boot Safe Volume Cap, and preferred Nav/Music pickers).
- **🔧 OBD-II Trip Computer (BLE), Read-Only DTCs & Fuel Economy** — off by default so it never disturbs hands-free calls; when enabled, quietly polls Bluetooth BLE adapters across 15 metrics (coolant, battery, RPM, tunnel-safe OBD speed, load, throttle, trim, etc.) in 4 presets, inspects **Check Engine** codes strictly read-only (**OBD Mode 03**, never clears ECU), surfaces exact failure diagnostics (`ObdDiagReason` + **BT Settings** CTA), and estimates fuel economy (Speed-Density MAP + fill-up log).
- **🧭 Trip History, Last-Parked Pin & Maintenance / Insurance** — independent **Dual Trip A/B** counters, offline **30-trip history**, and automatic **Last-Parked** GPS pin; editable vehicle name, exact odometer, smart engine-running moto-hours, and reminders for oil, timing belt, spark plugs, brake fluid, and insurance renewal (protected by 1 s hold + Undo).
- **❄️ 5-Day Weather & Black-Ice Alerts** — honest cache-age badge, offline 5-day forecast with today/tomorrow black-ice risk (`❄ Гололёд!` including freezing rain/drizzle down to `−12°C`), and automatic refresh when driving `> 25 km` into a new area.
- **🌗 Auto Day/Night, 3 Skins & Night Highway (OLED)** — **Ambient Horizon**, **Teyes Cockpit**, and **Night Drive** with resizable `S/M/L` widgets, 360° RGB accent/text customization, automatic Day/Night switching via CAN headlights or sunrise/sunset, separate day/night brightness, and a pure-black `#000000` Night Highway OLED screen.
- **🛡️ Background Safety Co-Pilot & Soft Drive-Lock** — process-scoped audio alerts (coolant/battery emergencies, speed threshold, 2h / 3h fatigue rest prompt) keep working even while navigating in Yandex Maps or ZLink without stealing music audio focus; toggleable **Drive-Lock** (`≥ 10 / < 5 km/h`) hides layout editing and blocks typing while moving without blocking the map, radio, media, or driving actions.
- **💾 Settings Backup, Diagnostics & Zero-Overlap Scaling** — non-scrolling 2-row **Car Tools** grid (6 built-in health checks, SD rescan, PII-redacted support report), `/sdcard/hulauncher/backup.json` export/import (schema v4, `backup.prev.json` rotation, 60 s rollback), WCAG 2.2 D-pad/TalkBack focus rings, and Zero-Overlap layouts across `1.0× / 1.3× / 1.5×` system font scales.

## Screenshots

> **Screenshot Environment Note (`docs/images/*.png`):** All 14 reference screenshots are captured live on a YT5760B-geometry Android Emulator (`1280×720 @ 213 dpi`, Kemerovo mock GPS, binary-safe `adb shell screencap -p /data/local/tmp/...` + `adb pull` via [`tools/bench/capture-screenshots.ps1`](tools/bench/capture-screenshots.ps1) with Zero-FBO `Layers Total = 0.00 KB` verification). Hardware-bound subsystems (ELM327 BLE GATT adapter and stock `GalaRadio` FM tuner) are verified on physical YT5760B head-unit hardware.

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

## What's New in `v3.0.5` (`versionCode = 9`)

Resolves all **36 confirmed findings** from a comprehensive audit (0 P0, 0 false positives) verified live on Android 9 Pie:
- **Self-healing App Drawer icons:** icons no longer get stuck blank after pinning during decode, `onTrimMemory()`, LRU eviction, in-flight overflow, or in-place app updates.
- **Zero-Overlap UI across `1.0× / 1.3× / 1.5×` font scales:** centered `Mute` chip with clean `VOLUME_ON` arcs, `>= 44dp` TripComputer header hitboxes & untruncated title in Night Drive, font-scaled Weather/Speedometer/OBD cards, map overlay collision guards, `56/66 dp` Edit Mode header masking, and bottom-routed non-critical warmup/fatigue toasts that never cover top headers or sheet tabs.
- **Transparent monochrome GPS status-bar icon on Android 9 Pie** (replaces solid white square), **`0 Hz` background `MediaProgressLeaf`** (`repeatOnLifecycle(STARTED)`), dedicated `HandlerThread` for `RemoteViews` inflation, and live PII-redacted **`TelemetryService.dump()`**.
- **Stronger routing, weather & privacy:** 2GIS `|` redirect escaping, Russian prose-safe link parsing, Yandex `m.maps`/`www` redirect hosts, per-host OSRM mirror failover (`routing.openstreetmap.de` → `router.project-osrm.org`), `> 25 km` Weather GPS drift auto-refresh without wiping the 5-day sheet, aligned freezing-rain black-ice alerts down to `−12°C`, full `> 90°E` Siberian coordinate PII redaction, and 2-decimal `ATRV` voltage parsing (`12.65V`).
- **4× wider single-DEX headroom** (`3,274,564 / 3,300,000 B`, **`25,436 B` / `24.84 KiB`** free) + refreshed `baseline.prof` (`7,528 B` / `profm` `910 B`, `0` dead R8 rules); hardened `build.ps1 -FullVerify` (manifest-checked PSScriptAnalyzer across all 23 scripts before APK promotion), CI `.ps1xml` `TreeSha256` pinning, and Windows Node MBTiles CI parity.

---

## Head-Unit Setup & Optimization via `tools/bench/`

If you have a **YT5760B / AutoChips AC8259 (XYAuto, Android 9 Pie / "Android 10")** head unit, [`tools/bench/`](tools/bench/) provides ready-to-use PowerShell scripts to install the launcher and safely optimize the unit. Every change is **100% reversible** and backed up automatically before touching the device.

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
- Cold-start benchmark, FM radio check, **7-check ADB Doctor** (`-Doctor`, fast read-only `-DoctorOnly`, structured `-Json`, live `TelemetryService.dump()`; inside the app `HealthDiagnosticsSheet` tracks **6 runtime subsystems**), PII sanitization (`-Redact`), binary-safe Zero-FBO screenshot capture (`capture-screenshots.ps1`), plus explicit unsafe signature-pin override (`-SkipSignatureVerification` on `02-install-and-smoke.ps1`):
  ```powershell
  powershell -ExecutionPolicy Bypass -File .\tools\bench\04-diag-and-hotfix.ps1 -ColdStartBench -RadioProbe
  powershell -ExecutionPolicy Bypass -File .\tools\bench\04-diag-and-hotfix.ps1 -DoctorOnly -Json -Redact
  powershell -ExecutionPolicy Bypass -File .\tools\bench\capture-screenshots.ps1 -VerifyZeroFbo -FreezeAnimations
  ```

See **[docs/BENCH_AND_DEBLOAT.md](docs/BENCH_AND_DEBLOAT.md)** (Russian) for the full package matrix and device notes.

## Real-World Results on YT5760B (3 GB RAM)

| Metric | Before Optimization | Now (`v3.0.5`, `versionCode = 9`) | Impact |
|---|---:|---:|---:|
| **APK Size (uncompressed `classes.dex` + WebP map)** | `19.91 MB` (`18.99 MiB`) | **`16.33 MB` (`15.57 MiB`)** (`16,328,469 B`, `classes.dex` `3,274,564 B` / headroom `25,436 B`, `26` zip entries, `0` `.so`, `0` `apksigner` warnings) | **`−18.0%` + direct-`mmap` DEX** |
| **First Launch / Cold Start** | `1.62 s` / `860 ms` | **`0.53 s`** / **`~550 ms`** on YT5760B (API 30 emulator median `581 ms`; API 28 Pie emulator `1,227 ms`; `baseline.prof` `7,528 B` / `profm` `910 B`, `0` dead R8) | **`−67%` / `−36%`** |
| **Idle Memory & Rendering** | `~50 MB`, GPU layer stalls | **`~32–38 MB` on YT5760B** (`45.4 MB` cold PSS on API 28 Pie emulator, `Layers Total = 0.00 KB` on API 28 Pie & API 30) | **Smooth 60 fps** |
| **Automated Tests & Core Coverage** | — | **`2,007` tests (`1,638` JVM + `323` Pester + `46` Node), JaCoCo BRANCH `95.20%` / LINE `98.18%` / CLASS `100%`, `lintRelease` `0` errors (`18` warnings)** | **`0` `Thread.sleep`, `0` `@Ignore`** |

## Building from Source & Documentation

Requires **JDK 17**, **Node.js 24+** (`node:sqlite` for offline map verification and Node tests), and Android SDK (`API 34` / `build-tools 34.0.0`). Copy [`local.properties.example`](local.properties.example) to `local.properties` and create a local keystore following the instructions inside. Deterministic `v3.0.5` release APK SHA-256: `8d3c4412b32eee544d84d7bdc99b6fd957914dbe3caa4812f270715a15fe1961` (V1+V2+V3 signed, `0` `apksigner` warnings, cert `cf18fdc6...01da`).

When building with your own keystore, set `DRIVEDECK_EXPECTED_CERT_SHA256` (in your environment or `local.properties`) to your certificate's SHA-256 fingerprint obtained via:
```bash
keytool -list -v -keystore keystore/launcher.keystore -alias hulauncher
```

```powershell
# Standard release APK build + Node/JVM unit tests (supports -SkipTests, -RebuildTiles, -WhatIf)
powershell -ExecutionPolicy Bypass -File .\build.ps1

# Full local CI-parity verification: Node (46) + Debug/Release JVM (1,638) + JaCoCo >=95% + lintRelease + single-DEX guard + Pester (323) + PSScriptAnalyzer (all 23 scripts) BEFORE promoting APK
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
- Map tiles: © [OpenStreetMap](https://www.openstreetmap.org/copyright) contributors (**ODbL 1.0**). When rebuilding or redistributing `siberia_base.mbtiles` via `scripts/build_siberia_mbtiles.mjs`, bulk scraping from OSMF public tile servers is **prohibited** ([Tile Usage Policy](https://operations.osmfoundation.org/policies/tiles/)) and actively blocked — render locally from a regional `.osm.pbf` extract (e.g. Geofabrik) into `--cache`, or configure a self-hosted / licensed raster tile endpoint via `--tile-url`. *`LEGAL-001` notice:* the embedded `app/src/main/assets/map/siberia_base.mbtiles` archive is retained as-is for personal head-unit use; before public binary redistribution or commercial deployment, rebuild it from a local PBF render or licensed tile source, or move it to `/sdcard`.
- Online routing: [OSRM (Open Source Routing Machine)](https://project-osrm.org/) (**BSD-2-Clause**) using © OpenStreetMap contributors data (ODbL 1.0; report map errors at [https://www.openstreetmap.org/fixthemap](https://www.openstreetmap.org/fixthemap)). Primary endpoint: **FOSSGIS** (`https://routing.openstreetmap.de/routed-car/`, [FOSSGIS Terms of Use](https://www.fossgis.de/arbeitsgruppen/osm-server/nutzungsbedingungen/)); fallback endpoint: OSRM demo server (`https://router.project-osrm.org/`). Both volunteer endpoints are non-production only (1 req/s rate limit) — downstream MIT forks and commercial/production deployments must self-host OSRM or switch to a commercial routing service.
- Weather data: [Weather data by Open-Meteo.com (CC BY 4.0)](https://open-meteo.com/) — [https://creativecommons.org/licenses/by/4.0/](https://creativecommons.org/licenses/by/4.0/). Open-Meteo's free API is non-commercial only; commercial downstream MIT forks must obtain a paid Open-Meteo plan or switch weather providers.
