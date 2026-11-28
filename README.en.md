# DriveDeck OS 3.0

[🇷🇺 Русский](README.md) | **🇬🇧 English**

[![Android CI](https://github.com/pavelcanton/drivedeck-os/actions/workflows/ci.yml/badge.svg)](https://github.com/pavelcanton/drivedeck-os/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/pavelcanton/drivedeck-os)](https://github.com/pavelcanton/drivedeck-os/releases/latest)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

Open-source universal automotive launcher for Android head units (**Kotlin 2.0.21 + Jetpack Compose**, zero WebView, zero Leaflet, zero Material3), engineered and field-verified on real **YT5760B (`AutoChips AC8259SV`, real Android 9.0 Pie core spoofing Android 10 / SDK 29, 3.0 GiB DRAM / `low_ram=true`, physical panel `1280×720 @ 60 Hz 160 dpi`, UI viewport `1280×720 @ 213 dpi`)** hardware in a reference **Chevrolet Lacetti (J200)**.

To keep in-place upgrades seamless on existing head-unit installations, `applicationId = "tools.hulauncher"`, the release signing certificate, and `SharedPreferences` (`lacetti_drive_os_v3`) are preserved, while the displayed vehicle name on the dashboard and maintenance card is freely user-editable (neutral by default).

## Screenshots (`1280×720 @ 213 dpi`, release build `930d7542`)

| Ambient Horizon (Night, 3D Map + 160×90 Aurora) | Hybrid Yandex Maps 3D Route Overlay (`.RouteShareAlias`) |
|---|---|
| ![Ambient Horizon Night](docs/images/home-ambient-night.png) | ![Hybrid Yandex 3D Route Overlay](docs/images/route-yandex-3d.png) |

| Ambient Horizon (Day + Hybrid OBD-II & Weather) | Teyes Cockpit (Night, Left Rail + FM Wave) |
|---|---|
| ![Ambient Horizon + Hybrid OBD-II](docs/images/home-ambient-obd-hybrid.png) | ![Teyes Cockpit Night](docs/images/skin-teyes-cockpit.png) |

| Night Drive (Night, Live FM + Trip & Media) | Night Highway Mode (`#000000` OLED) |
|---|---|
| ![Night Drive + Live FM](docs/images/skin-night-drive.png) | ![Night Highway OLED](docs/images/night-highway-oled.png) |

| 4×3 App Drawer & Pinning | Customizer: 3 Skins & Dual 360° RGB Wheels |
|---|---|
| ![App Drawer 4x3](docs/images/app-drawer.png) | ![Customizer Dual 360 RGB Wheels](docs/images/customizer-rgb-wheels.png) |

| OBD-II Slot & 4-Preset Picker (15 Metrics) | 5-Slot Quick Actions Picker |
|---|---|
| ![OBD-II Slot Picker](docs/images/picker-obd-slots.png) | ![Quick Actions Picker](docs/images/picker-quick-actions.png) |

| Vehicle Name, Maintenance, Odometer & Insurance |
|---|
| ![Vehicle Name & Maintenance](docs/images/settings-vehicle-name.png) |

## Verified Release Artifact Passport

| Property | Verified Value |
|---|---|
| App Label | `DriveDeck OS` (neutral open-source brand; vehicle name is user-editable in Settings) |
| Release APK | `DriveDeck-OS-v3.0.0-armeabi-v7a.apk` ([GitHub Releases](https://github.com/pavelcanton/drivedeck-os/releases/latest)) / local `out/launcher.apk` |
| Package ID | `tools.hulauncher` (in-place upgrade over previous installs without losing preferences or odometer) |
| Version | `versionCode = 4`, `versionName = 3.0.0-compose` |
| SDK | `minSdk = 26`, `targetSdk = 28`, `compileSdk = 34` |
| APK Size | **`14,206,739 bytes` (`13.55 MiB`, `−28.6%` vs PNG build `18.99 MiB`)**, including **`12,943,360 bytes` (`12.34 MiB`)** offline WebP Siberia base map |
| APK SHA-256 | `930d754227cd760ad54a877d28ec6accbe419695177c0f84792ea037194beb9d` |
| Single-DEX | Single **`classes.dex` (`2,508,004 B` raw / `1,235,886 B` zip, `15,497` methods, `2,939` classes)**, `14` zip entries, no `classes2.dex`; Material3 completely removed (`LacettiText` on `foundation.text.BasicText`); R8 + `isShrinkResources = true`, narrow `-keep enum` for all 16 persisted enums (`98/98` constants), **`0` `Log.v/d/i/isLoggable` calls**, Kotlin `Intrinsics` + `-convertchecknotnull` + `-Xno-param/call/receiver-assertions`, Compose source/trace stripping, `EmojiCompat` & `ProcessLifecycleInitializer` removed (keeping `ProfileInstallerInitializer`), `.RouteShareAlias` (`ACTION_SEND` `text/plain` + `ACTION_VIEW` `geo:`, no `https`), `usesCleartextTraffic="false"` + `network_security_config.xml`, deterministic APK (`vcsInfo.include = false`, `dependenciesInfo.includeInApk = false`) |
| ART Profiles | `assets/dexopt/baseline.prof` (`4,645 B`, `271` source rules, cold overlays/services trimmed `HSPL → HPL`) + `assets/dexopt/baseline.profm` (`586 B`) |
| Native ABI | **Pure-DEX (`0` `.so` files)** — dead `libandroidx.graphics.path.so` excluded (`abiFilters = ["armeabi-v7a"]`) |
| Locales | `ru`, default (`en`) (`resourceConfigurations += listOf("ru", "en")`) |
| Signing | v1/v2/v3 (`apksigner verify --min-sdk-version 21` PASS, `zipalign` PASS); signing credentials loaded strictly from gitignored `local.properties` / Gradle `-P` / env (`LACETTI_KS_PASS`, `LACETTI_KEY_PASS`) |
| Bundled Offline Map | `assets/map/siberia_base.mbtiles` — **`1,072` valid WebP `q88` tiles** (`12,943,360 B` / `12.34 MiB`, `−30.9%` vs PNG, `tile_count=1072`, `format=webp`), continuous **`z6–z16`**, 0 corrupt/placeholder tiles, `PRAGMA integrity_check = ok` |
| Tests (JVM + Bench) | **977 automated tests PASS (100%)**: **51 suites across 7 subpackages / 808 pure-JVM JUnit tests PASS** (Debug `808/808` + Release `808/808`: 0 failures/errors/skipped, `0` `@Ignore`, **`0` compiler warnings**, **`lintRelease: 0 errors`**, `0` `StateFlowValueCalledInComposition` — independent Jean Meeus J2000.0 52,560-epoch solar oracle, 3-way geodesic Vincenty, exhaustive `0x00..0xFF` SAE J1979 BigDecimal + 1,200-case ELM327 fuzzer + `ObdBleActorResilienceTest`, SSRF IPv4/IPv6/NAT64/Teredo & symlink `DataSecurityHardeningTest`, `ServiceSecurityAndComponentHardeningTest`, `SoftChimeAndBrightnessTest`, full `360°×360°` WCAG 2.1 sRGB + `UiContrastAndErgonomicsContractTest`, `CockpitViewportLayoutMathTest`, `UiZeroFboAndDeslopGuardrailTest`, 80-year Howard Hinnant Gregorian oracle, 65,536-color `RGB_565` `NightTileTinter` oracle, ISO 15948 PNG & RFC 6386 WebP binary parsers, live pure-JVM SQLite3 B-tree verification of `siberia_base.mbtiles`, 500-step `RadioController` concurrency fuzzer, 16,000-op `TelemetryHub` stress, hybrid Yandex route pipeline `YandexLinkParser`/`RouteGeometryMath`/`RouteRepository`, `YandexNavParserTest` ReDoS `< 50 ms` measured at **`2 ms` Release** + `YandexNavInteractionsTest` `< 50 ms`) + **169 offline Pester 6.2.0 bench tests PASS** (`58` `Bench.Tests.ps1` + `111` `Bench.Interactions.Tests.ps1`, 0 ADB, `0/7` AST errors, `PSScriptAnalyzer: 0 Errors` across all 7 scripts, `0E/0W/0I` on both test suites) |
| Codebase Quality | `72` `main` Kotlin files (`31,555` LOC, all `<= 800` LOC: max `RadioController.kt` `790`, `ObdBleManager.kt` `783` — **Deslop Please 6/6 APPROVE**, every directory `<= 15`: `domain=15` with `0` `android.*`, `ui/components=15`, `data=13`, `ui/screens=11`, `service=11`, `PrefsStore` `7/7`, `0` package cycles, `0` `.clip()`/`Modifier.shadow`/FBO masks, live `1280×720` AVD `dumpsys gfxinfo`: **`Layers Total = 0.00 KB (numLayers = 0)`**, **Wave 3 OEM UI Council 2/2 APPROVE**, `360°×360°` cross-hue WCAG 2.1 AA+ `>= 4.50:1`) + `51` test files across `7` subpackages (`32,682` LOC, `0` root `.kt`) + `7` PowerShell bench files (`0` PSScriptAnalyzer errors), `0` compiler warnings, `lintRelease`: **`0` errors** |

## Key Features & 3.0 Optimizations

- **Hybrid Yandex Route Mini-Map (Live TBT HUD + 2-Tap "Share → To Mini-Map")**:
  - **Automatic Live TBT HUD** (`MediaNotificationListener` + `YandexNavParser` + `NavHudBanner`): extracts `48×48` maneuver bitmaps (with safe software copy for `Bitmap.Config.HARDWARE`), remaining distance/time, and arrival ETA with a safe `RemoteViews` fallback parser.
  - **2-Tap 2D/3D Route Overlay**: tap **Share → To Mini-Map** (`ACTION_SEND` `text/plain`) in Yandex Maps or open any `geo:` URI — the non-intrusive `.RouteShareAlias` `activity-alias` (never intercepting `https://` links) routes the destination through `YandexLinkParser` + `RouteGeometryMath` + `RouteRepository` (4G OSRM road routing with instant offline great-circle fallback), draws a glowing dashed route polyline directly on the zero-FBO 2D/3D Canvas (`MapRouteOverlayRenderer`), and displays a compact active route bar (`9.5 км • 11 мин | Офлайн Маршрут | Я.Карты ↗ | ✕`) for 1-tap deep-link return to Yandex Maps.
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
- **Native 3D Canvas Map Engine + WebP Offline Map (`−28.6%` APK, No WebView / No Leaflet)**:
  - Compose `Canvas` + `android.graphics.Camera` (`44°` 3D tilt & 2D mode, wrap-safe `Animatable` Course-Up with 0 driving recompositions/sec, static `remember`ed `beamPath`/`chevronPath`, inverse-matrix SAT frustum culling `<= 32` tiles, speed-adaptive zoom with `3.5 s` hysteresis, IO-side 64K `RGB_565` + 768 B `ARGB_8888` LUT night tinting with bounded 3-slot scratch pools cleared on `onTrimMemory()`, `@Volatile` `TilePaletteGate` fast-path).
  - **Zero Daytime Cold-Boot Double-Decode & Isolated Network I/O**: `LacettiApp` resolves initial CAN headlight state before constructing `TileRepository(initialNight = ...)` and `NativeMapView` applies `setNightMode` via a guarded `SideEffect` prior to Frame 1; a dedicated lazy `networkFetchDispatcher = Dispatchers.IO.limitedParallelism(2)` ensures slow 4G never starves local MBTiles decoding; `TileValidation` strictly validates `RIFF/WEBP` (`VP8`/`VP8L`/`VP8X`, `<= 512 px`) and `PNG` (`<= 1024 px`) headers (`<= 1 MiB` cap), and `MbtilesReader` rejects `VIRTUAL TABLE` and symlinks (`NOFOLLOW_LINKS`).
- **4-Wave Adversarial Security/Reliability Hardening & Wave 3 OEM UI Craft (977 Tests PASS)**:
  - **Wave 1 (Domain / OBD / Geo-Map)**: adversarial hardening across solar/CAN parsers, O(n) `YandexNavParser`/`YandexLinkParser` (`2 ms` Release ReDoS, port/traversal rejection), `GeoMath`/`RouteGeometryMath` antipodal/antimeridian & exact-endpoint IEEE-754 ULP guards, `MapFrustumCuller`/`SpeedAdaptiveZoom`/`TripComputer` overflow & clock-rollback guards, 1,200-case ELM327 wire fuzzer, and deterministic `ObdBleActorResilienceTest`.
  - **Wave 2 (Services / Data-IO / Bench-PS)**: `DataNetSecurity` exhaustive SSRF filter (blocking IPv4/IPv6 private, CGNAT, ULA, IPv4-mapped, NAT64, 6to4, Teredo + redirect/size caps), `TileDiskCache`/`MbtilesStorage`/`SettingsBackupCodec` `NOFOLLOW_LINKS` & `>1 MiB`/`.tmp` hardening, `MainActivity.extractSanitizedRouteShareText` hostile `BadParcelableException`/history-flag defense, `SoftChimePlayer`/`ScreenBrightnessController`/`RadioController`/`NavMediaHub` concurrency hardening, plus 26 new `tools/bench/*.ps1` adversarial interaction tests (`169/169` Pester 6.2.0: 10 normalized IPv4/IPv6/octal/hex/mDNS variants, NUL-byte rejection, atomic UTF-8 manifests, PNG `IHDR`/`IEND` checks, StrictMode safety, tampered-rollback rejection, `RadioProbe` `finally` teardown).
  - **Wave 3 (Automotive UI/UX Council `2/2 APPROVE`, Zero-FBO)**: cached `GlassCard` specular gradients/hairlines & `accentSheenBrush`, `tabularNums = true` (`tnum`) across all clocks and instruments, uniform zero-FBO geometric vector icon set (`CockpitIcons.kt`) replacing raster emojis, digital cluster `SpeedometerWidget` (9 major + 8 minor precomputed ticks, amber speed-limit notch, `≤108` badge), speed-hero `NightHighwayOverlay` (`102sp` vs `66sp` clock), upgraded `AppDrawerOverlay` (`58dp` squircle wells, `56×48dp` page buttons), rebalanced `NightDriveScreen`/`RadioCardWidget`/`CustomizerSheet`/`WidgetSlotPickerOverlay` (4 unclipped OBD rows), deepened WCAG 2.1 AA+ contrast & `46–48dp` touch targets, **0** `StateFlow.value` reads inside `@Composable`, real RPM OBD slices, and 3 automated UI guardrail suites (`UiZeroFboAndDeslopGuardrailTest`, `CockpitViewportLayoutMathTest`, `UiContrastAndErgonomicsContractTest`).
  - **Wave 4 (Final QA 6/6 PASS)**: fresh `--rerun-tasks` verification (`808/808` Debug + Release, `0` warnings, `lintRelease: 0 errors`), `169/169` Pester 6.2.0 (`0/7` AST, `0` PSSA Errors), JADX 1.5.7 security/DEX verification, Deslop `6/6`, and live `1280×720` AVD smoke (`Layers Total = 0.00 KB (numLayers = 0)`, `0` crashes/`logcat` errors).
- **Verified YT5760B Firmware Integration (`GalaRadio`, `BTSuite`, `MtkBluetooth`, CAN/ILL) & FM Race Protection**:
  - `RadioController` uses FGS-first `startForegroundService(isplay=1)` on play/tune, a latched `oemRadioPotentiallyAlive` flag (verified against `GalaRadio.apk`'s `0` static `<receiver>` manifest entries -> closes cold-boot `boot_xyapkstart=1` and `setaudiotogps` zombie races), package-scoped `MAINUI_UPDATE` (`KillAppSync` / `?com.acloud.stub.extradio?`) + `xy.fmradio.quit` teardown on **Mute** and external audio focus loss (including `NavMediaHub` fallback-notification and legacy AOSP rising-edge takeovers strictly outside `stateLock`), non-blocking `350 ms` rapid Mute→Play/Tune/Seek deferral, and a `400 ms` stale-GPS guard. Includes acyclic `AvrcpMediaParser`, 4-tier `DayNightController`, `ScreenBrightnessController`, multi-item maintenance tracker, winter `EngineThermalMonitor` + `EngineAlertBanner`, `NightHighwayOverlay`, and `22dp` right-bezel App Drawer swipe arbitration.
- **3 Curated Skins + 10 Modular Widgets + 4×3 App Drawer**: **Ambient Horizon**, **Teyes Cockpit**, and **Night Drive** tailored to `961.5 × 480.75dp` (`~414.75dp` net above the 52dp EasyRemind navbar), quick Day/Night header pill, and 360° RGB accent/text wheel.

## Reference Hardware Passport (`YT5760B`)

- **SoC / ABI**: `ZHANGXUN-YT5760B` (`AutoChips AC8259SV` / `ac8257`, 8× `armeabi-v7a` 32-bit).
- **OS (Pie Spoofing)**: real **Android 9.0 Pie** core (`ro.build.id=PPR1.180610.011`, `vndk=28`, `PackageManager sdkVersion=28`, `Linux 4.9.117`) spoofing `Android 10 / SDK 29`.
- **Memory & Storage**: real **3.0 GiB DRAM** (`~2.76 GiB` usable, `ro.config.low_ram=true`, `heapgrowthlimit=128m`) and **64 GB eMMC**.
- **Display**: physical **`1280×720 @ 60 Hz, 160 dpi`** (`wm size 2000×1200` OEM spoof), launcher UI viewport `1280×720 @ 213 dpi`.

## Building & Installation

### Build Release APK (JDK 17 + 808 Pure-JVM JUnit Tests + 169 Offline Bench Pester Tests)
1. Copy [`local.properties.example`](local.properties.example) to gitignored `local.properties` and generate your local signing keystore (`keystore/launcher.keystore`) using the `keytool` command inside that file.
2. Run:
```powershell
powershell -ExecutionPolicy Bypass -File .\build.ps1
```
Run offline PowerShell bench tests (169 Pester 6.2.0 tests, 0 ADB):
```powershell
powershell -ExecutionPolicy Bypass -Command "Import-Module Pester -MinimumVersion 5.0 -Force; Invoke-Pester .\tools\bench -Output Detailed"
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
