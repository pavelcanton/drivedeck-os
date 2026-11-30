# DriveDeck OS

[🇷🇺 Русский](README.md) | **🇬🇧 English**

[![Android CI](https://github.com/pavelcanton/drivedeck-os/actions/workflows/ci.yml/badge.svg)](https://github.com/pavelcanton/drivedeck-os/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/pavelcanton/drivedeck-os)](https://github.com/pavelcanton/drivedeck-os/releases/latest)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

Open-source automotive launcher for Android head units built with **Kotlin + Jetpack Compose** (no heavy WebView or bloated UI toolkits). Designed and road-tested on real **YT5760B** hardware (`AutoChips AC8259SV`, 3 GB RAM, `1280×720`) to boot fast, stay light on memory, and hold smooth 60 fps even on modest head units.

## Screenshots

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

- **3 Skins + Night Highway OLED**: **Ambient Horizon**, **Teyes Cockpit**, **Night Drive**, pure-black Night Highway mode, automatic Day/Night switching (CAN headlights or sunrise/sunset), and full 360° accent/text color customization.
- **Offline 3D Map, Saved Places (`★`) & 2-Tap Yandex Maps Route Overlay**: built-in offline map works with zero internet, **Offline Saved Places** (up to 8 Home/Work/Garage/Gas/Service bookmarks) launches one-tap offline routing, and **Share → Mini-map** from Yandex Maps draws your route on the home screen alongside live turn-by-turn banners and ETA.
- **Acoustic Safety Co-Pilot**: non-intrusive audio cues over `STREAM_NOTIFICATION` (zero audio-focus interruption to FM radio or music) for OBD coolant/battery emergencies, speed-threshold exceedance (with hysteresis), and highway fatigue break reminders (2h / 3h with auto-reset).
- **Modular Home Grid**: resizable S/M/L widgets (3D map, media player, FM radio, speedometer, trip computer, OBD-II gauges, weather, quick actions, pinned apps, and standard Android widgets).
- **Bluetooth OBD-II Trip Computer (BLE)**: disabled by default; runs quietly without disturbing hands-free calls, supporting 15 assignable metrics (coolant, battery, RPM, speed, throttle, fuel trim, MIL codes, plus hybrid GPS/service stats) and 4 one-tap presets.
- **Stock FM Radio & Media Controls**: integrates with YT5760B stock FM (`GalaRadio`), 4 editable presets, Yandex Music, Bluetooth Audio, and steering-wheel media keys.
- **Maintenance & Insurance Tracker**: editable vehicle name, exact odometer, and reminders for oil, timing belt, spark plugs, brake fluid, and insurance renewal.
- **JSON Backup**: export and restore all preferences, widget layouts, and odometer state via `/sdcard/hulauncher/backup.json`.

## Quick Start

### Option 1 — Simple USB APK Install (1 Minute)

1. Download the latest `DriveDeck-OS-v3.0.3-armeabi-v7a.apk` from **[Releases](https://github.com/pavelcanton/drivedeck-os/releases/latest)**.
2. Install it on your head unit — upgrades cleanly in place without losing settings or odometer data (`tools.hulauncher`).
3. Grant location and notification access on first launch (for album art and navigation banners), then set **DriveDeck OS** as your default Home app.

### Option 2 — Full Head-Unit Setup & Optimization in 3 Minutes (`tools/bench/`)

If you have a similar **YT5760B / AutoChips AC8259 (XYAuto, Android 9 Pie / "Android 10")** head unit, [`tools/bench/`](tools/bench/) includes ready-to-use PowerShell scripts to install the launcher and safely speed up the unit. Every change is **100% reversible** and backed up automatically before touching the device.

Connect your PC over USB or Wi-Fi ADB (`adb connect <head-unit-ip>:5555`) and run:

```powershell
# 1. Full backup of settings, packages, and current Home launcher (run first)
powershell -ExecutionPolicy Bypass -File .\tools\bench\01-backup.ps1

# 2. Install APK + automatic startup smoke check (does not change Home yet)
powershell -ExecutionPolicy Bypass -File .\tools\bench\02-install-and-smoke.ps1 -ApkPath .\DriveDeck-OS-v3.0.3-armeabi-v7a.apk

# 3. Once verified on screen — set as default Home and compile ART speed-profile
powershell -ExecutionPolicy Bypass -File .\tools\bench\02-install-and-smoke.ps1 -ApkPath .\DriveDeck-OS-v3.0.3-armeabi-v7a.apk -SetDefaultHome

# 4. Dry-run preview (read-only; shows the 24 safe-to-disable bloat packages)
powershell -ExecutionPolicy Bypass -File .\tools\bench\03-debloat.ps1 -Mode Preview

# 5. Apply safe optimization: disables 24 background bloat packages + verified speed tweaks
#    (FM radio, Bluetooth, CAN bus, reverse camera, audio, and ZLink are hard-protected)
powershell -ExecutionPolicy Bypass -File .\tools\bench\03-debloat.ps1 -Mode ApplySafe -ApplySafeSettings -ApplyBackgroundLockdown
```

Extra options:
- Add `-SwitchToAospIme` (lightweight keyboard) and `-OptimizeDailyApps` (faster daily app launches) to step 5 if desired.
- **One-command full rollback** anytime:
  ```powershell
  powershell -ExecutionPolicy Bypass -File .\tools\bench\03-debloat.ps1 -Mode Rollback
  ```
- Cold-start benchmark & FM radio check:
  ```powershell
  powershell -ExecutionPolicy Bypass -File .\tools\bench\04-diag-and-hotfix.ps1 -ColdStartBench -RadioProbe
  ```

See **[docs/BENCH_AND_DEBLOAT.md](docs/BENCH_AND_DEBLOAT.md)** (Russian) for the full package matrix and device notes.

## Real-World Results on YT5760B (3 GB RAM)

| Metric | Before Optimization | Now (`v3.0.3`) | Impact |
|---|---:|---:|---:|
| **APK Size (with offline map)** | `19.9 MB` | **`13.63 MiB`** (`14,286,945 B`) | **`−28%`** |
| **First Launch** | `1.62 s` | **`0.53 s`** | **`−67%`** |
| **Cold Start** | `860 ms` | **`~550 ms`** | **`−36%`** |
| **Idle Memory & Rendering** | `~50 MB`, GPU layer stalls | **`~35–40 MB`, 0 offscreen GPU layers** | **Smooth 60 fps** |

## Building from Source & Documentation

Requires **JDK 17** and Android SDK. Copy [`local.properties.example`](local.properties.example) to `local.properties` and create a local keystore following the instructions inside.

```powershell
# Build release APK + run unit tests (Windows)
powershell -ExecutionPolicy Bypass -File .\build.ps1

# Run offline tests for the PowerShell head-unit scripts (no ADB needed)
powershell -ExecutionPolicy Bypass -Command "Import-Module Pester -MinimumVersion 5.0 -Force; Invoke-Pester .\tools\bench"
```

```bash
# Run unit tests & lint on Linux / macOS
./gradlew testDebugUnitTest lintDebug --no-daemon --console=plain
```

Detailed guides (Russian):
- **[User Guide](docs/USER_GUIDE.md)** — skins, widgets, OBD-II, FM radio, routes, and maintenance.
- **[Bench & Debloat Playbook](docs/BENCH_AND_DEBLOAT.md)** — full guide to `tools/bench/` scripts and YT5760B hardware.
- **[Architecture](docs/ARCHITECTURE.md)** — modules, offline map engine, services, and test suite.

## License & Data Attribution

- Source code is licensed under the **[MIT License](LICENSE)**.
- Map tiles: © [OpenStreetMap](https://www.openstreetmap.org/copyright) contributors (ODbL).
- Weather data: [Open-Meteo](https://open-meteo.com/) (CC BY 4.0).
