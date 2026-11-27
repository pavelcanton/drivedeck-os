# Архитектура DriveDeck OS 3.0

Проект построен по строго ациклической слоистой архитектуре с разделением чистой доменной логики (`100%` JVM-тестируемой), слоя данных, фоновых сервисов и декларативного UI на Jetpack Compose без Material3 и без FBO-масок. Целевой референсный профиль — **YT5760B (`AutoChips AC8259SV`, Android 9.0 Pie core со спуфингом SDK 29 / Android 10, 3.0 GiB DRAM, `ro.config.low_ram=true`)** в автомобиле **Chevrolet Lacetti (J200)**; `applicationId = "tools.hulauncher"` и `PREFS_NAME = "lacetti_drive_os_v3"` сохранены для бесшовного обновления поверх предыдущих сборок.

```mermaid
flowchart LR
    subgraph Services["Слой сервисов (service/)"]
        TS["TelemetryService\n(HandlerThread, GPS/GNSS)"]
        MNL["MediaNotificationListener\n(MediaSession 96x96 + Я.Навигатор HUD)"]
        RC["RadioController\n(GalaRadio FGS-first + kHz)"]
        OBD["ObdBleManager + ObdLiveState\n(Demand-driven BLE GATT Actor)"]
        SBCtrl["ScreenBrightnessController +\nSoftChimePlayer"]
    end

    subgraph Hubs["Реактивные StateFlow-хабы (LacettiApp)"]
        TH["TelemetryHub\n(7 methods: GPS + Smart OBD Moto)"]
        NMH["NavMediaHub\n(BT + AutoChips AVRCP 60s TTL)"]
        PS["PrefsStore\n(7 methods + LauncherPrefsModels)"]
    end

    subgraph Domain["Чистая доменная логика (domain/, 15/15)"]
        GM["GeoMath + SpeedAdaptiveZoom"]
        DN["DayNightController + NoaaSolarCalculator\n(CAN / Lamplet_state=2 / theme_mode)"]
        TC["TripComputer + MaintenanceTracker +\nServiceSchedule (Oil/ГРМ/Свечи/Торм/ОСАГО)"]
        DAR["DriverAssistRules\n(Speed Limits, Black-Ice, AutoBrightness)"]
        ELM["Elm327Protocol + Elm327SessionMachine +\nEngineThermalMonitor (11 Mode 01 PIDs)"]
        WMC["WidgetMetricsConfig + WidgetMetricsEngine\n(6 methods: OBD/Trip/Speedo/Quick/Weather slots)"]
        YNP["YandexNavParser + TileValidation"]
        WLE["WidgetLayoutEngine (10 WidgetTypes)"]
        FRP["FmRadioPresets + KemerovoFmDirectory"]
    end

    subgraph Data["Слой данных (data/, 12/15)"]
        TR["TileRepository + MbtilesReader\n(2-phase init + inBitmap pool + RWLock)"]
        WR["WeatherRepository\n(Open-Meteo %.2f + Humidity/mmHg)"]
        ACR["AppCatalogRepository\n(64x64 lazy ImageBitmap LruCache)"]
        SBC["SettingsBackupCodec\n(Atomic NOFOLLOW fsync JSON v3)"]
    end

    subgraph UI["Jetpack Compose UI (ui/)"]
        NMV["NativeMapView\n(Draw-phase Canvas + LocalDashboardActive)"]
        CMP["WidgetMetricFormatters + ObdGaugesWidget +\nTripComputer (+Bodies) + Speedo/Weather/Quick"]
        OV["3 Скина + WidgetSlotPickerOverlay +\nCustomizerSheet + NightHighway + EngineAlert"]
    end

    TS --> TH
    TH --> GM
    TH --> TC
    OBD --> ELM
    OBD --> WMC
    MNL --> YNP
    MNL --> NMH
    TR --> YNP
    PS --> SBC
    PS --> WMC
    PS --> WLE
    TH --> UI
    NMH --> UI
    RC --> UI
    OBD --> UI
    SBCtrl --> UI
    PS --> UI
    WR --> UI
    ACR --> UI
    TR --> NMV
    DN --> UI
    DAR --> UI
    FRP --> UI
```

## 1. Нативный 3D-движок карт (`ui/map/NativeMapView.kt` + `data/TileRepository.kt` + `data/MbtilesReader.kt`)

Вместо `WebView` + Leaflet используется аппаратно-ускоренный Compose `Canvas`:

- **Draw-phase рендер и Frustum Culling**: `android.graphics.Camera` с `setLocation(0f, 0f, -18f)` и наклоном `rotateX(44°)` вокруг точки привязки автомобиля `(0.50W, 0.65H)`. Обратная матрица `matrix.invert(invMatrix)` проецирует 4 угла экрана на плоскость карты, а `MapFrustumCuller` (SAT) отбрасывает невидимые тайлы (`<= 32` тайла на `1280×720 @ 213 dpi` вместо 121). `animatedBearing` и `animatedZoom` читаются строго в фазе отрисовки (`Canvas.onDraw` + `.graphicsLayer()`), без 60 FPS subcomposition.
- **Course-Up, ночной режим и жесты**: `BearingEmaFilter` (deadband `< 3 км/ч`, `alpha = 0.20`) + `AngleUnwrapper` вращают карту через `0°/360°`. Ночной режим использует предвычисленную 64K `RGB_565` LUT-таблицу на IO (`NightTileTinter`) и инкапсулированный шлюз **`TilePaletteGate` (`paletteLock`)**, исключающий TOCTOU-гонку между сменой палитры и `bitmapCache.put()`.
- **2-фазная инициализация и 5 уровней загрузки тайлов (`Dispatchers.IO`)**:
  1. `EXTERNAL_MBTILES`: `/sdcard/Maps/siberia_auto.mbtiles`, `/sdcard/hulauncher/siberia_auto.mbtiles` (проверка `!Files.isSymbolicLink`).
  2. `DISK_CACHE`: `/sdcard/hulauncher/cache/{z}/{x}/{y}.png` (фоллбэк `cacheDir/map_tiles`), `.nomedia` + неразрушающее скрытие записей `MediaStore` (`media_type = MEDIA_TYPE_NONE`), `readBounded`, атомарная запись `.tmp -> .png` и fail-closed LRU-прунинг `256 МБ` (`maxDepth(3)`).
  3. `EMBEDDED_SIBERIA`: `assets/map/siberia_base.mbtiles` (`18 726 912 Б` / `17.86 MiB`, `z6–z16`, **1 072 тайла**, zero-copy `FileChannel.transferTo()`).
  4. `ONLINE_OSM`: `Semaphore(2)`, таймауты `3 с / 4 с`, лимит `512 КБ`, защита `Retry-After` от `Long`-переполнения, `OsmTileBackoffGate` (сохраняет активный `429/503 Retry-After` при переключении сетей и применяет короткий клиентский backoff `15 с → 60 с` при серийных сетевых/TLS-сбоях), проверка PNG IHDR (`1..1024 px`), отсев заглушек (`2049`, `6725`, `6987` Б), `User-Agent: DriveDeckOS/3.0`.
  5. `ANCESTOR_FALLBACK`: синхронный GPU-кроп предка из `LruCache` (до **12 уровней** вверх от `z18` до `z6`), `9 МБ` при `isLowRamDevice`, пул `inBitmap` с карантином HWUI `RenderThread`, `MbtilesReader` с `ReentrantReadWriteLock`, защитой `@Volatile closed` (исключает повторное открытие после `close()`) и `mmap_size=8MB` (встроенная БД) / `0` (`/sdcard`).

## 2. Доменная модель слотов виджетов, Demand-Driven KWP2000 и сервисы

- **`domain/WidgetMetricsConfig.kt` (`WidgetMetricsEngine`, 6/7 публичных методов)**:
  - Определяет 8 персистентных enum (все защищены в `app/proguard-rules.pro` от R8-обфускации): `ObdPid` (11 Mode 01 PIDs + `DEFAULT_DEMANDED`), `ObdMetricKind` (15 метрик: 12 OBD-II + 3 гибридных GPS/ТО), `ObdGaugePreset` (4 пресета), `TripCellKind` (11 метрик), `SpeedSource` (`GPS` / `OBD_WITH_GPS_FALLBACK`), `SpeedoSubMetric` (7 под-метрик), `QuickActionKind` (12 действий лаунчера), `WeatherDetailMode` (3 режима детализации) и `@Immutable data class WidgetPrefs`.
  - `WidgetMetricsEngine` предоставляет `sanitize`, `assignSlot` (smart-swap дублей), `encodeList`, ограниченный `decodeList`, `computeRequestedObdPids(visibleWidgets, widgetPrefs)` и `resolveDisplaySpeed(...)`.
- **`domain/Elm327Protocol.kt` (`3/7` + `Elm327SessionMachine` `5/7`) + `service/ObdLiveState.kt` + `service/ObdBleManager.kt` (`5/7`)**:
  - `Elm327Protocol` декодирует `ATRV` (АКБ) и все 11 SAE J1979 Mode 01 PIDs (`0105` ОЖ, `010C` RPM, `010D` скорость, `0104` нагрузка, `0111` дроссель, `010B` ДАД/MAP, `010E` УОЗ, `0106` STFT, `010F` впуск IAT, `0131` пробег после сброса DTC, `0101` MIL/DTC) с проверкой границ и конечности.
  - Табличная машина состояний `Elm327SessionMachine` (`EnumMap<ObdPid, PidProbeState>`) опрашивает строго `[ATRV, 0105]` до захвата KWP2000 (окно `10 с` + однократное продление по `rxBuffer` против split-chunk `BUS INIT`), после захвата держит `<= 3` быстрых PID за цикл (round-robin при переполнении, ускоренный интервал `1 000 мс` только при активном `010D`/`0111`, иначе `3 000 мс`) и `<= 1` медленного piggyback за цикл (`010F`, `0101`, `0106`, `0131`, с немедленным первичным опросом нового медленного PID в свободное окно). На 2 пропусках PID очищается (`clearedPids`), на 3 пропусках мягко отключается (`unsupportedPids` → `Н/Д` / `Нет в ЭБУ`) без сброса KWP/GATT; `0105` на 2 пропусках очищает все ECU-метрики и перезапускает пробы при пробуждении ЭБУ.
  - `ObdBleManager` (`connectGatt(..., handler = null)` + синхронный `copyOf()` на Binder-потоке) принимает динамические обновления спроса `setRequestedPids(Set<ObdPid>)` на актёр-потоке (0 потоков при выключённом OBD) с немедленной очисткой снятых PID без переподключения GATT; `LacettiApp.syncObdPollingDemand()` синхронизирует спрос при старте, изменении скина/слотов и импорте бэкапа (сохраняя `010C` при включённом OBD ради умных моточасов и детекции отказа генератора `< 12.2V`).
  - `EngineThermalMonitor` (4 тепловые зоны, однократный `EngineWarmupTracker` с гистерезисом `<42°C`, аварийные алерты `OVERHEAT > VOLTAGE_HIGH > ALTERNATOR_LOW > BATTERY_LOW`) + `SoftChimePlayer` (`ToneGenerator(STREAM_NOTIFICATION, 45)` без аудиофокуса).
- **`data/LauncherPrefsModels.kt` + `data/PrefsStore.kt` (`7/7`) + `data/SettingsBackupCodec.kt` (`6/7`, схема v3)**:
  - Модели `WeatherInfo` (+`humidityPercent`, `pressureMmHg`), `LauncherPrefs` (+`widgetPrefs: WidgetPrefs`, `vehicleName: String`, `sanitizeVehicleName` `<= 24` симв. без control-символов), `BackgroundPrefsSnapshot`, `LayoutCommand` выделены в `LauncherPrefsModels.kt`, сохранив `PrefsStore` строго в **7 публичных методах** (`701` LOC) и без циклов с `SettingsBackupCodec` (`BackupOp`/`BackupOutcome` в `SettingsBackupCodec.kt`). В `applyBackupSnapshot()` запись разделена на два непересекающихся редактора под `writeLock`: реактивные/радио/ТО-настройки применяются синхронно (`apply()`), а накопительные `KEY_TOTAL_GPS_KM` и `KEY_TOTAL_ENGINE_SEC` сериализуются строго FIFO на `LacettiPrefsIO` (`enqueueBackgroundCommit()`).
  - `SettingsBackupCodec` (схема **`v3`**, обратно совместимая с `v1..v3`) атомарно сериализует `widgetPrefs` и `vehicleName` через `FileChannel.open(..., NOFOLLOW_LINKS)` + `force(true)` + `.bak`-откат с жёсткими лимитами массивов (`<= 16`) и санитизацией.
- **`data/WeatherRepository.kt` (`5/7`) + `data/AppCatalogRepository.kt`**:
  - `WeatherRepository` запрашивает `relative_humidity_2m,surface_pressure` у Open-Meteo (`%.2f`, `User-Agent: DriveDeckOS/3.0`), валидирует влажность (`0..100%`) и переводит давление `hPa -> mmHg` (`* 0.750062`, `650..850`, отбрасывая нефизические/NaN значения как `null`), логируя сбои сети/TLS/парсинга без PII (`Log.w`).
  - `AppCatalogRepository.launchForPackage()` перенаправляет напрямую в `QuickApp.BLUETOOTH_AUDIO` только `com.android.bluetooth`, а для всех остальных приложений (включая 2GIS, Spotify, VK, Torque) сначала запускает выбранный пакет `launchPackage(packageName)` и возвращает связанный `QuickApp`, сохраняя системные хуки `onRadioAppOpened()` и `yieldForExternalScanner()`.
- **`TelemetryService` + `TelemetryHub` (`7/7`) + `MaintenanceTracker` + `ServiceSchedule` + `DriverAssistRules`**: фоновый `HandlerThread`, умные OBD-моточасы (`engineRunningProvider`), защита от дрейфа на стоянке, 4 регламента ТО + ОСАГО (`DATE_DDMMYYYY`, единые `MaintenanceItemKind.presetIntervalsKm` с `CustomizerMaintenanceCard`), и пошаговая проверка актуальности индикатора гололёда (`isOfflineIceCacheFresh` по целым минутам).
- **`RadioController` + `FmRadioPresets` + `KemerovoFmDirectory` / `MediaNotificationListener` + `NavMediaHub` + `AvrcpMediaParser` / `DayNightController` + `ScreenBrightnessController`**: проверенная на живом YT5760B интеграция FGS-first `GalaRadio`, 28 станций Кемерово + до 16 своих подписей, ациклический парсер AutoChips AVRCP (TTL 60 с, фильтр `"Not Provided"`), 4-уровневый арбитр День/Ночь (`parseThemeModeSetting(<= 0)` корректно снимает CAN Night override) + change-only `ContentObserver` и безопасная автояркость.
- **UI-компоненты и zero-FBO архитектура (PowerVR GE8320)**:
  - `ui/components/WidgetMetricFormatters.kt` (единый презентационный слой `MetricTilePresentation` + `TripDisplay`), `ui/components/TripComputerBodies.kt`, `ui/components/TripComputerWidget.kt`, `ui/components/ObdGaugesWidget.kt` (гибридный рендер GPS/ТО при отключённом OBD + узкие компактные значения), `ui/components/TelemetryAndUtilityWidgets.kt` (`SpeedometerWidget` с изолированным сбором `obdFlow` через `emptyFlow()` + `WeatherWidget` с 3 режимами), `ui/components/UtilityWidgets.kt` (`QuickActionsWidget` на 5 настраиваемых слотов), `ui/screens/WidgetSlotPickerOverlay.kt` (единый zero-FBO пикер слотов, приоритет `BackHandler` перед `CustomizerOverlay` и под `EngineAlertBannerLeaf`), `VehicleNameSettingsCard` (`BasicTextField` без Material3 + `adjustPan` тёмная клавиатура IME).
  - **Гейтинг рекомпозиций, жесты и 360° WCAG AA**: 10 листовых гейтов `LocalDashboardActive` + `HybridTelemetrySlice` (отсечение 1–3 Гц обновлений OBD от не-OBD карточек), арбитраж свайпа меню на правом крае `22dp` через `PointerEventPass.Initial` без конфликта с панорамированием 3D-карты, автомобильные тач-таргеты `>= 42dp` и гарантированный контраст `>= 4.51:1` на всём 360° цветовом круге в Day и Night (`LacettiTheme`).

## 3. Реальные JVM JUnit-тесты (**15 наборов / 275 тестов PASS**)

Запускаются командой `.\gradlew.bat testDebugUnitTest testReleaseUnitTest lintRelease --no-daemon --console=plain` (автоматически в `build.ps1`):

| Набор тестов | Тестов | Покрываемые производственные классы и сценарии |
|---|---:|---|
| `WidgetLayoutConfigTest` | 36 | `WidgetLayoutEngine` (10 `WidgetType`, миграции, `partitionTeyesColumns`, `moveWithinGroup`), `resolveEditBarLayout`, арбитраж `22dp` свайпа меню vs карты, `WidgetMetricsEngine` (все 6 методов: `sanitize`, smart-swap `assignSlot`, `encodeList`/`decodeList`, `computeRequestedObdPids`, `resolveDisplaySpeed` OBD→GPS), `WidgetMetricFormatters`, `HybridTelemetrySlice`, `LacettiTheme` 360° WCAG AA `>= 4.51:1` |
| `ObdAndThermalMonitorTest` | 27 | `EngineThermalMonitor` (4 зоны, `EngineWarmupTracker`, приоритет алертов), `Elm327Protocol` (все 11 Mode 01 PIDs, мусор/неконечные значения, multi-frame), `Elm327SessionMachine` (demand-driven fast/slow cadence, `1s` vs `3s`, динамический `setDemandedPids`, 2-miss clear / 3-miss `unsupportedPids`, `0105` wake re-enable, `BUS INIT` split-chunk), `ObdLiveState`, `TelemetryHub` smart moto-hours, `SoftChimePlayer` |
| `TileValidationAndRadioTest` | 26 | `TileValidation` (PNG/IHDR `<=1024px`, битые/заглушки), `NightTileTinter` (65 536-LUT), `TileDiskCache` (`.nomedia` + `MediaStore`, границы размера), `TilePaletteGate` (стресс-тест TOCTOU под 6 потоками), `RadioController` + `FmRadioPresets` (FGS-first, кГц, DSP mux, отсев AM, `frd`/`rev` + 450 мс фоллбэк), `QuickApp` 100% покрытие |
| `NavMediaHubTest` | 25 | `NavMediaHub` + `AvrcpMediaParser` + `MediaNotificationListener.isViableController` (BT `play_status`, защита ROM BT, AutoChips AVRCP 60 с TTL, фильтр `"Not Provided"`/`"<unknown>"`, `firstMeaningfulText`, `isEmptyAospBtStub`, гонки смены источника и очистки обложек) |
| `MaintenanceFmBrightnessTest` | 24 | `ServiceSchedule` (ГРМ/Свечи/Торм/ОСАГО + единые `presetIntervalsKm`), `KemerovoFmDirectory` (28 станций + свои подписи), `DriverAssistRules.sanitizeAutoBrightness` и `isOfflineIceCacheFresh` (поминутная актуальность гололёда), `NumericKeypadOverlay` `DATE_DDMMYYYY` и граничные даты |
| `DriverFeaturesAndObdTest` | 19 | `MaintenanceTracker`, `NumericKeypadOverlay`, `TelemetryHub`, `DriverAssistRules`, `Elm327Protocol` + `ObdLiveState`, `SettingsBackupCodec` (v3 round-trip с `widgetPrefs` и `vehicleName`, миграция v1/v2, `.bak`-откат, лимит 65 536 Б, symlink/dirty-encode), `LauncherPrefs.sanitizeVehicleName`, `PrefsStore` FM-подписи, `hsvColor` |
| `HardeningRegressionTest` | 18 | Регрессии аудита: `MbtilesReader.close()` closed-guard, `OsmTileHttpClient` / `OsmTileBackoffGate` (429/503 `Retry-After` + сеть/TLS backoff), `TileDiskCache.pruneDirectory`, `MediaNotificationListener`, `NavMediaHub.playPause`, `RadioController`, `TelemetryService.shouldDispatchStart`, `AppCatalogRepository` direct-first launch |
| `DayNightAndSolarTest` | 17 | `NoaaSolarCalculator` (северные широты, полярные границы, смена часовых поясов), `DayNightController` (4 уровня приоритета, `Lamplet_state +1`, `theme_mode` включая `-1` → `ReleaseOverride`, `headlamp`), `resolveRussianGreeting` (нейтральный пустой `vehicleName`, пользовательский `vehicleName`, санитизация) |
| `GeoMathTest` | 15 | `AngleUnwrapper` (`0°/360°`, экстремальные скачки), `BearingEmaFilter`, `TileCoordMath` (антимеридиан/полюса), `MapFrustumCuller` (SAT), `TileAncestorMath` (`z18 -> z6`) |
| `TelemetryHubTest` | 14 | `TelemetryHub` (приоритет GPS над `NETWORK_PROVIDER`, монотонные метки, таймаут `> 12 с`, тоннель, конкурентность и границы спутников/точности) |
| `WeatherRepositoryTest` | 13 | `WeatherRepository.parseOpenMeteoJson` (все 15 WMO-кодов, влажность `0..100%`, `hPa -> mmHg` `650..850`, отсев `NaN`/нефизических значений, legacy-JSON), `buildForecastUrl` `%.2f`, триггер 5 км |
| `YandexNavParserTest` | 12 | `YandexNavParser` (манёвры, круговые/съезды, ETA, спам vs АЗС, очистка улиц, удаление по `activeNavKey`, граничные тексты) |
| `TripComputerTest` | 11 | `TripComputer` (пробег, дрейф `<2 м`, зимняя стоянка с `accuracyMeters`, спайк, тоннель, паузы и сброс) |
| `SpeedAdaptiveZoomTest` | 10 | `SpeedAdaptiveZoom` (4 диапазона, гистерезис 3.5 с, cooldown 20 с, резкое торможение, `NaN`/`Infinity`/отрицательные скорости) |
| `TelemetryServiceLifecycleTest` | 8 | `TelemetryServiceLifecycle` (`startForeground()`, `NotificationChannel`, апгрейд `COARSE -> FINE`, раздельный ретрай GPS/GNSS, повторный старт и остановка) |
| **Итого** | **275** | **0 failures, 0 errors, 0 skipped (`66` файлов `main` / `24 917` LOC, макс. `760` LOC; `15` файлов `test` / `11 266` LOC; `lintRelease`: `0 errors`; Deslop Please `6/6 APPROVE`; GSD UI `24/24 APPROVE`)** |

## 4. Детерминированная сборка, ART-профили и гигиена APK (`app/build.gradle.kts`, `proguard-rules.pro`)

- **Детерминизм**: `vcsInfo { include = false }` и `dependenciesInfo { includeInApk = false; includeInBundle = false }`; релизный артефакт воспроизводит SHA-256 `400f011026fb0ca0389bd32e74a33654dbab86dfc5dc52c477a6f51e5b84520c` (`19 935 456 Б` / `19.01 MiB`).
- **Single-DEX + ART Baseline Profile**:
  - Весь байткод укладывается в **единый `classes.dex` (`2 362 184 Б`, `14 996` методов, `2 836` классов)** без `classes2.dex` (`0` Material3, `0` `Log.v|d|i`).
  - `app/src/main/baseline-prof.txt` (включая `WidgetSlotPickerOverlayKt`, `WidgetMetricFormattersKt`, `TripComputerBodiesKt`, `ObdGaugesWidgetKt`, `EngineAlertBannerKt` и `CustomizerMaintenanceCardKt`) компилируется в `assets/dexopt/baseline.prof` (`4 299 Б`) + `baseline.profm` (`556 Б`).
- **Гигиена и безопасность сборки**: R8 `-keep enum` для всех персистентных enum, `-assumenosideeffects` для `Log.v/d/i/isLoggable` и `Intrinsics.checkNotNullParameter`, только `armeabi-v7a` (`7 252 Б`), учётные данные подписи исключительно в gitignored `local.properties` / `-P` / env, `distributionSha256Sum` в `gradle-wrapper.properties`.

## 5. Стендовый контур (`tools/bench/` и `docs/BENCH_AND_DEBLOAT.md`)

- 5 PowerShell 5.1+ скриптов ([`bench-common.ps1`](../tools/bench/bench-common.ps1), [`01-backup.ps1`](../tools/bench/01-backup.ps1), [`02-install-and-smoke.ps1`](../tools/bench/02-install-and-smoke.ps1), [`03-debloat.ps1`](../tools/bench/03-debloat.ps1), [`04-diag-and-hotfix.ps1`](../tools/bench/04-diag-and-hotfix.ps1)) обеспечивают запрет автовыбора TCP ADB-устройств (плюс опциональный блок-лист `DRIVEDECK_BLOCKED_ADB_SERIALS`), проверку `Assert-Yt5760bDevice`, полный пре-бэкап, обязательный **Gate-0 Smoke Test**, обратимый деблоат (`24` Кат. A / `89` Deny-Guard) и сбор метрик. См. [docs/BENCH_AND_DEBLOAT.md](BENCH_AND_DEBLOAT.md).
