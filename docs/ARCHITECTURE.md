# Архитектура DriveDeck OS 3.0

Проект построен по строго ациклической слоистой архитектуре с разделением чистой доменной логики (`100%` JVM-тестируемой), слоя данных, фоновых сервисов и декларативного UI на Jetpack Compose без Material3 и без FBO-масок. Целевой референсный профиль — **YT5760B (`AutoChips AC8259SV`, Android 9.0 Pie core со спуфингом SDK 29 / Android 10, 3.0 GiB DRAM, `ro.config.low_ram=true`)** в автомобиле **Chevrolet Lacetti (J200)**; `applicationId = "tools.hulauncher"` и `PREFS_NAME = "lacetti_drive_os_v3"` сохранены для бесшовного обновления поверх предыдущих сборок.

```mermaid
flowchart LR
    subgraph Services["Слой сервисов (service/, 13/15)"]
        TS["TelemetryService\n(HandlerThread, GPS/GNSS)"]
        MNL["MediaNotificationListener\n(MediaSession 96x96 + Я.Навигатор HUD)"]
        RC["RadioController + RadioProtocol\n(GalaRadio FGS-first + kHz)"]
        OBD["ObdBleManager + ObdLiveState\n(Demand-driven BLE GATT Actor)"]
        SBCtrl["ScreenBrightnessController +\nSoftChimePlayer + SafetyCoPilot"]
    end

    subgraph Hubs["Реактивные StateFlow-хабы (LacettiApp)"]
        TH["TelemetryHub\n(7 methods: GPS + Smart OBD Moto)"]
        NMH["NavMediaHub\n(BT + AutoChips AVRCP 60s TTL)"]
        PS["PrefsStore\n(7 methods + LauncherPrefsModels)"]
    end

    subgraph Domain["Чистая доменная логика (domain/, 15/15)"]
        GM["GeoMath + RouteGeometryMath +\nSpeedAdaptiveZoom"]
        DN["DayNightController + NoaaSolarCalculator\n(CAN / Lamplet_state=2 / theme_mode)"]
        TC["TripComputer + MaintenanceTracker +\nServiceSchedule (Oil/ГРМ/Свечи/Торм/ОСАГО)"]
        DAR["DriverAssistRules + SafetyCoPilot\n(Speed Limits, Black-Ice, Fatigue, AutoBrightness)"]
        ELM["Elm327Protocol + Elm327SessionMachine +\nEngineThermalMonitor (11 Mode 01 PIDs)"]
        WMC["WidgetMetricsConfig + WidgetMetricsEngine\n(6 methods: OBD/Trip/Speedo/Quick/Weather slots)"]
        YNP["YandexNavParser + YandexLinkParser +\nTileValidation"]
        WLE["WidgetLayoutEngine (10 WidgetTypes)"]
        FRP["FmRadioPresets + KemerovoFmDirectory"]
    end

    subgraph Data["Слой данных (data/, 14/15)"]
        TR["TileRepository + MbtilesReader\n(2-phase init + inBitmap pool + RWLock)"]
        RR["RouteRepository\n(OSRM 4G + Offline Great-Circle Fallback)"]
        WR["WeatherRepository\n(Open-Meteo %.2f + Humidity/mmHg)"]
        ACR["AppCatalogRepository\n(64x64 lazy ImageBitmap LruCache)"]
        SBC["SettingsBackupCodec + DataSecurityGuards\n(Atomic NOFOLLOW fsync JSON v3 + SSRF)"]
    end

    subgraph UI["Jetpack Compose UI (ui/)"]
        NMV["NativeMapView + MapRouteOverlayRenderer\n(Zero-FBO 2D/3D Canvas + LocalDashboardActive)"]
        CMP["WidgetMetricFormatters + ObdGaugesWidget +\nTripComputer (+Bodies) + Speedo/Weather/Quick"]
        OV["3 Скина + SavedPlacesOverlay (★) +\nCustomizer (+SafetyCard) + NightHighway + EngineAlert"]
    end

    TS --> TH
    TH --> GM
    TH --> TC
    OBD --> ELM
    OBD --> WMC
    MNL --> YNP
    MNL --> NMH
    TR --> YNP
    RR --> GM
    RR --> YNP
    RR --> NMV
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

- **Draw-phase рендер и Frustum Culling**: `android.graphics.Camera` с `setLocation(0f, 0f, -18f)` и наклоном `rotateX(44°)` вокруг точки привязки автомобиля `(0.50W, 0.65H)`. Обратная матрица `matrix.invert(invMatrix)` проецирует 4 угла экрана на плоскость карты, а `MapFrustumCuller` (SAT) отбрасывает невидимые тайлы (`<= 32` тайла на `1280×720 @ 213 dpi` вместо 121). `beamPath`/`chevronPath` создаются один раз в `remember` (0 сбросов Skia `Path` на кадр), а азимут `Animatable` обновляется в `LaunchedEffect` с `repeatOnLifecycle(STARTED)` и читается строго в `Canvas.onDraw` (0 рекомпозиций в движении).
- **Course-Up, ночной режим и жесты**: `BearingEmaFilter` (deadband `< 3 км/ч`, `alpha = 0.20`) + `AngleUnwrapper` вращают карту через `0°/360°`. Ночной режим использует разделяемую **512 Б `RGB_565` LUT** (`32 + 64 + 32` `Int`, 8 cache lines L1D, побитово эквивалентна всем `65 536` значениям, экономия `128 КБ` кучи) + 768 Б `ARGB_8888` LUT и ограниченный 3-слотовый пул буферов (`NightTileTinter`, `0` `ThreadLocal` в `TileRepository` — все scratch-пулы очищаются в `onTrimMemory()`/`close()`) под шлюзом **`TilePaletteGate`** (`@Volatile` fast-path + `paletteLock`). `LacettiApp` считывает начальное состояние фар однократно (`initialHeadlightChecked`) до инициализации `TileRepository(initialNight = ...)` и `TilePaletteGate`, а `NativeMapView` консолидирует подписку `telemetryFlow` в единый lifecycle-коллектор, читает `displayZoomState` строго внутри листа `MapSpeedBadgeLeaf` и применяет `setNightMode` через защищённый `SideEffect` до Frame 1.
- **2-фазная инициализация и 5 уровней загрузки тайлов (`Dispatchers.IO` + выделенный сетевой диспетчер)**:
  1. `EXTERNAL_MBTILES`: `/sdcard/Maps/siberia_auto.mbtiles`, `/sdcard/hulauncher/siberia_auto.mbtiles` (проверка родительской папки и файла через `Files.readAttributes(..., NOFOLLOW_LINKS)`; `MbtilesReader` отвергает `CREATE VIRTUAL TABLE`, включает `PRAGMA cell_size_check = ON` на внешних БД и проверяет все 4 колонки `zoom_level/tile_column/tile_row/tile_data` через `PRAGMA table_info(tiles)`).
  2. `DISK_CACHE`: `/sdcard/hulauncher/cache/{z}/{x}/{y}.png` (фоллбэк `cacheDir/map_tiles`), **0-syscall** битовая маска `presentZoomDirs` (`z0..z22`) мгновенно пропускает пустые/отсутствующие zoom-папки до любого `lstat`, `.nomedia` + неразрушающее скрытие записей `MediaStore` (`media_type = MEDIA_TYPE_NONE`), `readBounded`, атомарная запись `.tmp -> .png` без лишнего `fdatasync` на регенерируемых тайлах и отложенный на 15 с LRU-прунинг `256 МБ`.
  3. `EMBEDDED_SIBERIA`: `assets/map/siberia_base.mbtiles` (**`12 943 360 Б` / `12.34 MiB`**, `−30.9%` vs PNG, `z6–z16`, **`1 072` WebP `q88` тайла**, `tile_count=1072`, `format=webp`, zero-copy `FileChannel.transferTo()`, **`mmap_size = 16 MiB`** с автоматическим фоллбэком `cache_size = -1536` при `mmap <= 0`); `OsmTileHttpClient.start()` перенесён в Фазу 2 после монтирования встроенной базы.
  4. `ONLINE_OSM`: выделенный ленивый `networkFetchDispatcher = Dispatchers.IO.limitedParallelism(2)` + `Semaphore(2)`, ленивый `connectivityManager`, HTTP/1.1 keep-alive и переиспользование TLS-сессий (`PublicOnlySslSocketFactory.equals/hashCode` по делегату/хосту/набору публичных IP/таймауту + exact-length `readBounded(expectedContentLength)` без лишнего `disconnect()` после чистого HTTP 200 EOF), таймауты `3 с / 4 с`, лимит `512 КБ`, защита `Retry-After` от `Long`-переполнения, `OsmTileBackoffGate`, строгая валидация `TileValidation.parseValidTileDimensions` / `isValidTile` для **`RIFF/WEBP`** и **PNG IHDR**, `User-Agent: DriveDeckOS/3.0`.
  5. `ANCESTOR_FALLBACK`: синхронный GPU-кроп предка из `LruCache` (до **12 уровней** вверх от `z18` до `z6`), **`8 MiB`** (`64` тайла = `2×` максимального 32-тайлового viewport) при `isLowRamDevice`, пул `inBitmap` (`10` слотов / `1.25 MiB`) с карантином HWUI `RenderThread` и защитой **`shouldUseInBitmapForPayload` (`SDK <= 29` отключает `inBitmap` для RIFF/WebP против `SkWebpCodec`/`libhwui` faults на Pie и спуфе SDK 29, сохраняя `inBitmap` для всех PNG и API 30+)**, `0` `ThreadLocal`, `MbtilesReader` с `ReentrantReadWriteLock` и `mmap_size=16MB` (встроенная БД) / `0` (`/sdcard`).
- **Гибридная миникарта маршрута Яндекс Карт (`AndroidManifest` `.RouteShareAlias` + `YandexNavParser` / `YandexLinkParser` + `RouteGeometryMath` + `RouteRepository` + `MapRouteOverlayRenderer`)**:
  - **Автоматический live TBT HUD**: `MediaNotificationListener` извлекает `48×48` растровую иконку манёвра (с безопасной software-копией для `Bitmap.Config.HARDWARE`), дистанцию/время до финиша и расчётное время прибытия (ETA) с fallback-разбором `RemoteViews` в `YandexNavParser` (`NavHudBanner`).
  - **2-тапный маршрут «Поделиться → На миникарту»**: экспортированный `activity-alias` `.RouteShareAlias` принимает строго `ACTION_SEND` (`text/plain`) и `ACTION_VIEW` (`geo:`) без перехвата `https://`; `RouteRepository` восстанавливает сохранённый маршрут асинхронно на `Dispatchers.IO` под защитой `requestGeneration == 0L`, использует `===` fast-path в `Active.equals()`, запрашивает дорожную геометрию по 4G через OSRM (с keep-alive и мгновенным офлайн-фоллбэком great-circle); `MapTopOverlayLeaf` коллекционирует узкий `@Immutable RouteHeaderSlice` с `distinctUntilChanged()`, а zero-FBO `MapRouteOverlayRenderer` предрассчитывает полуплоскости квада и точный AABB 1 раз за кадр (`0` аллокаций, без `hypot()` в цикле сегментов).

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
  - Модели `WeatherInfo` (+`humidityPercent`, `pressureMmHg`), `LauncherPrefs` (+`widgetPrefs: WidgetPrefs`, `vehicleName: String`), `BackgroundPrefsSnapshot`, `LayoutCommand` выделены в `LauncherPrefsModels.kt`, сохранив `PrefsStore` строго в **7 публичных методах** (`<= 800` LOC) и без циклов с `SettingsBackupCodec`. **Все** записи `SharedPreferences` (включая `updatePrefs`, `editLayout`, `editPinnedPackage`, `recordRadioState`, `applyBackupSnapshot`, телеметрию и погоду) сериализуются через ленивый FIFO-экзекьютор `LacettiPrefsIO` (`commit()`, `0` вызовов `.apply()`, 0 потоков на холодном старте), полностью исключая `QueuedWork`-блокировки Main Thread в `Activity.onStop()` на Android 9 Pie.
  - `SettingsBackupCodec` (схема **`v3`**, обратно совместимая с `v1..v3`) атомарно сериализует `widgetPrefs` и `vehicleName` через `FileChannel.open(..., NOFOLLOW_LINKS)` + `force(true)` + `.bak`-откат с жёсткими лимитами массивов (`<= 16`) и санитизацией.
- **`data/WeatherRepository.kt` (`Closeable`) + `data/AppCatalogRepository.kt` (`Closeable`) + `LacettiApp` / `MainActivity` холодный старт**:
  - `WeatherRepository` использует ленивый `connectivityManager`, HTTP keep-alive + exact-length `readBounded`, запрашивает `relative_humidity_2m,surface_pressure` у Open-Meteo (`%.2f`), зажимает конечные выбросы и закрывает `CoroutineScope` в `close()`.
  - `AppCatalogRepository` ограничивает кэш иконок до **`1 MiB`** при `isLowRamDevice` (`2.5 MiB` на обычных устройствах), не поднимает `iconRevision` в фоновом `onTrimMemory()` (обновление перенесено в `onForegroundResume()`), ограничивает параллелизм декодирования (`Dispatchers.IO.limitedParallelism(2)`) и регистрирует `packageReceiver` отложенно после Frame 1. `LacettiRoot` выносит подписки `installedApps`/`loadedOnce` в листья оверлеев и держит `pinnedApps` через `combine + distinctUntilChanged`, устраняя рекомпозицию корня на `T+2s`.
  - `LacettiApp` пропускает `syncObdPollingDemand()` при выключённом OBD, не повторяет `readInitialHeadlightState()` в `runPostFrameSystemInit()`, запускает `ProfileInstaller.writeProfile(this)` асинхронно на `Dispatchers.IO` после Frame 1 и переносит все 6 ROM-ресиверов/observer-ов на `Looper.myQueue().addIdleHandler`.
- **`TelemetryService` + `TelemetryHub` (`7/7`) + `MaintenanceTracker` + `ServiceSchedule` + `DriverAssistRules`**: фоновый `HandlerThread`, умные OBD-моточасы (`engineRunningProvider`), защита от дрейфа на стоянке, 4 регламента ТО + ОСАГО (`DATE_DDMMYYYY`, единые `MaintenanceItemKind.presetIntervalsKm` с `CustomizerMaintenanceCard`), и пошаговая проверка актуальности индикатора гололёда (`isOfflineIceCacheFresh` по целым минутам).
- **`RadioController` + `RadioProtocol` + `FmRadioPresets` + `KemerovoFmDirectory` / `MediaNotificationListener` + `NavMediaHub` + `AvrcpMediaParser` / `DayNightController` + `ScreenBrightnessController`**: чистый протокольный слой `service/RadioProtocol.kt` выделен отдельно от контроллера (`RadioState`, `RadioServiceCommand` и сборка интентов XYAuto `GalaRadio`); FGS-first `startForegroundService(isplay=1)` при запуске FM; защёлкнутый `oemRadioPotentiallyAlive` (по манифесту `GalaRadio.apk` `0` статических `<receiver>` → безопасный 0-cost teardown при `setaudiotogps` и холодном старте с `boot_xyapkstart=1`), полное завершение `RadioService`/`QtActivity` пакетными `MAINUI_UPDATE` (`KillAppSync` / `?com.acloud.stub.extradio?`) + `xy.fmradio.quit` при Mute или перехвате фокуса, неблокирующая отсрочка `350 мс` при быстром Mute→Play/Tune/Seek (`syncGeneration` + `pendingDeferredPlay`) и `400 мс` защита от устаревшего `ACTION_SET_AUDIO_TO_GPS`; в `NavMediaHub` rising-edge `onBtStartedPlaying` срабатывает в том числе для fallback-уведомлений и legacy AOSP строго вне `stateLock`; пакетный `xy.update.freq`; ленивый `audioManager`; 28 станций Кемерово + до 16 подписей; ациклический `AvrcpMediaParser`; 4-уровневый арбитр День/Ночь + change-only `ContentObserver`.
- **UI-компоненты и zero-FBO архитектура (PowerVR GE8320, Pass-3 OEM UI Polish)**:
  - `GlassCard` с кэшированными вертикальными градиентами, ceramic-поверхностями дневной темы и specular-контурами, `accentSheenBrush`, `tabularNums = true` (`tnum`) в `LacettiText` с кэшем `TextStyle`, единый zero-FBO векторный набор иконок `CockpitIcons.kt` (`drawWithCache`, 0 FBO, 0 аллокаций на кадр), цифровой кластер `SpeedometerWidget` (предрассчитанные 9 крупных + 8 малых делений без `cos`/`sin` в `onDraw`, метка порога скорости, бейдж `≤108`), `AuroraBackdrop` (`160×90 RGB_565`, 4× быстрее на Frame 1), выделенные `RadioCardWidget`, `EditableWidgetFrame`, `PinAppPickerOverlay`, `CustomizerSafetyCard`, `SavedPlacesOverlay`, `service/RadioProtocol.kt` и `data/DataSecurityGuards.kt` (удерживая все `77` файлов `main` строго `<= 800` LOC — макс. `796`, и все подпапки `<= 15`), узкие `distinctUntilChanged` срезы без единого чтения `StateFlow.value` внутри `@Composable` (с передачей реального `rpm` в OBD-срезы), мемоизация `visibleSlots` во всех 3 скинах, `LocalDashboardActive`-гейтинг `PinnedAppTile`, арбитраж свайпа меню `22dp` (`PointerEventPass.Initial`), 5×3 сетка `AppDrawerOverlay`, тач-таргеты `46–48dp`, `360°×360°` контраст WCAG 2.1 AA+ и живой `dumpsys gfxinfo`: **`Layers Total = 0.00 KB (numLayers = 0)`**.

## 3. Реальные hard-oracle, security и interaction тесты (**70 наборов в 7 подпакетах / 988 pure-JVM JUnit + 207 офлайн Pester 6.2.0 = 1 195 тестов PASS**)

Запускаются командой `.\gradlew.bat testDebugUnitTest testReleaseUnitTest lintRelease --no-daemon --console=plain` (автоматически в `build.ps1`) и `Invoke-Pester .\tools\bench`:

| Подпакет `app/src/test/.../hulauncher/` | Наборов | Тестов | LOC | Покрытие, независимые оракулы, security и фаззеры |
|---|---:|---:|---:|---|
| `data/` | 13 | 183 | 11 041 | `DataSecurityHardeningTest`, `DataPass2HardeningTest`, `DataPass3HardeningTest`, `DataSecurityAndJsonPropertyFuzzTest` и `SettingsBackupAndRouteCodecPropertyFuzzTest` (`DataSecurityGuards`: строгая SSRF/DNS-rebinding матрица, `Proxy.NO_PROXY`, slowloris-safe чтение, защита `TileDiskCache`/`MbtilesStorage`/`SettingsBackupCodec` v1–v4 от симлинков, `>1 MiB` и `.tmp` атак), ISO 15948 PNG & RFC 6386/RIFF WebP парсеры + live SQLite3 B-tree проверка `siberia_base.mbtiles` (`1 072` тайла), 65 536-цветный `RGB_565` `NightTileTinter`, `MbtilesReader`/`MbtilesStorage`/`OsmTileBackoffGate`, `RouteRepository`, `WeatherRepository`, `PrefsStore` |
| `domain/` | 15 | 200 | 7 839 | Независимый астрономический оракул Jean Meeus J2000.0 (`52 560` эпох), `DayNightController`, 80-летний календарь Howard Hinnant (`2020..2099`), `MaintenanceAndSolarPropertyTest`, `MaintenanceTracker`/`ServiceSchedule`, `FmRadioPresets`/`KemerovoFmDirectory`, `DriverAssistRules`, `SafetyAndSavedPlacesTest` + `SafetyAndSavedPlacesPropertyFuzzTest`, `WidgetMetricsConfig` (`MIL_STATUS`/слоты/пресеты), `YandexNavParser` + `YandexLinkParser` + `YandexParsersPropertyFuzzTest`, `DomainPass2HardeningTest` + `DomainPass3AuditHardeningTest` |
| `geo/` | 10 | 125 | 5 033 | EPSG:3857 Web Mercator round-trip, 3-way geodesic Vincenty, `GeoMathPropertyFuzzTest`, `AngleUnwrapper`/`BearingEmaFilter`, 3D-камера и SAT `MapFrustumCuller`, `TileAncestorMath`, `RouteGeometryMath` (антиподы/антимеридиан/exact-endpoint ULP), `SpeedAdaptiveZoom`, кинематический интегратор `TripComputer`, `GeoDomainPass2AdversarialTest` и `MapRenderingAndControlsPass2Test` |
| `integration/` | 6 | 76 | 3 899 | Сквозные многомодульные сценарии: холодный/тёплый старт, смена скинов, OBD+Trip+Speedo арбитраж, `MapTileAndRoutePipelineIntegrationTest`, `ObdManagerLifecycleTelemetryIntegrationTest`, сквозной пайплайн `.RouteShareAlias` → `YandexLinkParser` → `RouteRepository` → `RouteGeometryMath`, конкурентные стресс-тесты `PrefsStore` и `BackupCodec` |
| `obd/` | 7 | 129 | 5 777 | `ObdBleActorResilienceTest` (детерминированные и конкурентные тесты реального GATT-актора через `ObdActorRuntime`), `Elm327ProtocolPropertyFuzzTest`, полный `0x00..0xFF` SAE J1979 BigDecimal прогон всех 11 Mode 01 PIDs, 1 200-case фаззер ELM327/KWP2000 + 1-байтовый BLE стрим, 200-цикловый demand-driven KWP2000-планировщик, `ObdLiveState.hasLiveReadings`, 4 800-точечный `EngineThermalMonitor` и гистерезис прогрева |
| `service/` | 11 | 143 | 7 447 | `ServiceSecurityAndComponentHardeningTest`, `ServicePass2HardeningTest`, `ServicePass3AuditHardeningTest`, `ServiceConcurrencyStressTest`, `SoftChimeAndBrightnessTest`, `RadioProtocol` и 500-шаговый фаззер `RadioController`, `AvrcpMediaParser`, `NavMediaHub` (lock-free rising-edge + 60 с TTL), `MediaNotificationListener` (реентрантность + `Bitmap.Config.HARDWARE`), `TelemetryHub` (`16 000`-op стресс) и `TelemetryService` |
| `ui/` | 8 | 132 | 4 479 | `UiZeroFboAndDeslopGuardrailTest` (автопроверка 0 FBO, Deslop `<= 800` LOC / `<= 15` dir, 0 `StateFlow.value` в `@Composable`, 0 Material3/verbose logs), `CockpitViewportLayoutMathTest`, `UiContrastAndErgonomicsContractTest` (WCAG 2.1 AA+, `46–48dp` тач-таргеты, a11y), `360°×360°` Double WCAG 2.1 sRGB оракул `LacettiTheme`, фаззер `WidgetLayoutEngine` / smart-swap, `WidgetMetricFormatters`, `MapRouteOverlayRenderer` |
| **Итого JVM + Bench** | **70 + 3** | **988 + 207 (1 195)** | **45 515** | **988 pure-JVM тестов (Debug `988/988` + Release `988/988` PASS, 0 fail/err/skip, 0 `@Ignore`, 0 Kotlin warnings; все `77` `main` файлов `<= 800` LOC — макс. `796`; `lintRelease: 0 errors`; Deslop `6/6`) + 207 офлайн Pester 6.2.0 (`58` `Bench.Tests.ps1` + `111` `Bench.Interactions.Tests.ps1` + `38` `Bench.Pass2.Tests.ps1`, 0 ADB, `0/9` AST, `PSScriptAnalyzer: 0 Errors` во всех скриптах, `0E/0W/0I` на тестовых наборах)** |

### 3.1. Итоги аудита и усиления надёжности (`v3.0.1` → `v3.0.3`)

- **Проход 1 (`v3.0.1`, 4 волны):** состязательный аудит домена, OBD, гео-карт, сервисов, data-IO, `tools/bench/` и zero-FBO OEM UI (`808` JVM + `169` Pester = `977` тестов).
- **Проход 2 (`v3.0.2`, глубокая закалка и полировка UI):** выделен общий модуль `data/DataSecurityGuards.kt` и `service/RadioProtocol.kt`, усилены `build.ps1`/`tools/bench/*.ps1`, унифицированы векторные иконки `CockpitIcons.kt` (`891` JVM + `195` Pester = `1 086` тестов).
- **Проход 3 (`v3.0.3`, независимый двойной аудит всех модулей, оптимизации `PERF-01..11`, новые функции и property-тесты):**
  - **Закалка `domain/`, `data/`, `service/` и `tools/bench/`:** устранены 22 пограничных дефекта в доменной и data-логике (симлинки `NOFOLLOW_LINKS`, JSON/SSRF, КWP2000/ELM327, `MbtilesReader`, OSRM/погода), 11 дефектов сервисов (`SVC-1..11`: реентрантность `MediaNotificationListener`, гонки `RadioController`, потокобезопасность `ObdBleManager`/`TelemetryService`/`SoftChimePlayer`) и 16 дефектов стендового контура (`BENCH-1..16`, `build.ps1`, CI).
  - **Оптимизации под YT5760B (`PERF-01..11`):** zero-trig `SpeedometerWidget` + предрассчитанные делений, кэш градиентов/стилей `GlassCard`/`LacettiText`, `512 Б` `RGB_565` LUT без `ThreadLocal`, zero-syscall битовая маска `TileDiskCache`, `mmap_size = 16 MiB` с автофоллбэком, узкий `baseline-prof.txt` (`146` app `S`-методов), `100%` асинхронный `PrefsStore` (`0` `.apply()`).
  - **OEM UI и новые функции:** 5×3 `AppDrawerOverlay`, `360°×360°` WCAG 2.1 AA+ контраст, **Звуковой ассистент безопасности (`SafetyCoPilot`)** поверх `STREAM_NOTIFICATION` без перехвата аудиофокуса и **Офлайн избранные места (`★`, до 8 точек)** + схема бэкапа **`v4`** (`v1..v4`).
  - **12 новых mutant-killing и property-наборов (`988/988` Debug + Release JVM + `207/207` Pester = `1 195` тестов, `0` warnings, `0` `lintRelease` errors, Deslop `6/6`, live `1280×720` AVD `Layers Total = 0.00 KB`).**

## 4. Детерминированная сборка, ART-профили и гигиена APK (`app/build.gradle.kts`, `proguard-rules.pro`)

- **Детерминизм**: `vcsInfo { include = false }` и `dependenciesInfo { includeInApk = false; includeInBundle = false }`; релизный артефакт `v3.0.3` (`versionCode = 7`) верифицируется `apksigner` (V1+V2+V3, cert SHA-256 `cf18fdc6...01da`): **`14 286 945 Б` (`13.63 MiB`)**, SHA-256 `5594a4b7a392dc7ea658957b5ac7dad938fd48a4bb9ead2e2a3e6a3b62db3e0e`.
- **Single-DEX Pure-DEX + ART Baseline Profile**:
  - Весь байткод укладывается в **единый `classes.dex` (`2 673 420 Б` raw / `1 316 760 Б` zip)** без `classes2.dex`, `14` zip-записей и **`0` `.so` файлов** (`libandroidx.graphics.path.so` исключён, `0` Material3, `0` `Log.v|d|i`).
  - `app/src/main/baseline-prof.txt` маркирует `HSPL` строго на Frame-1 холодном пути (`146` app `S`-методов против `~1 261` до оптимизации; вторичные скины, оверлеи, роутинг, безопасность и фоновые сервисы переведены в `HPL`), компилируясь с профилями Compose/Coroutines AAR в `assets/dexopt/baseline.prof` (`4 150 Б`) + `baseline.profm` (`611 Б`).
- **Гигиена и безопасность сборки**: узкие R8 `-keep enum ...` для всех 16 персистентных enum, `-assumenosideeffects` для `Log.v/d/i/isLoggable` и `EmojiCompat.isConfigured() return false`, `-convertchecknotnull` (AGP `8.7.3`, `0` вызовов `Intrinsics.checkNotNull*` в DEX), `-Xno-receiver-assertions`, `composeCompiler` без source/trace metadata, исключение `androidx.lifecycle:lifecycle-process` и `androidx.startup:startup-runtime` + удаление `InitializationProvider` из манифеста (R8 вычищает `0` `ProcessLifecycle*` и `29/30` мёртвых `emoji2` классов, оставляя лишь 1 `EmojiSpan` интерфейс; `ProfileInstallReceiver` сохранён, а `ProfileInstaller.writeProfile()` вызывается отложенно после Frame 1), `distributionSha256Sum` в `gradle-wrapper.properties`.

## 5. Стендовый контур (`tools/bench/` и `docs/BENCH_AND_DEBLOAT.md`)

- 5 PowerShell 5.1+ скриптов ([`bench-common.ps1`](../tools/bench/bench-common.ps1), [`01-backup.ps1`](../tools/bench/01-backup.ps1), [`02-install-and-smoke.ps1`](../tools/bench/02-install-and-smoke.ps1), [`03-debloat.ps1`](../tools/bench/03-debloat.ps1), [`04-diag-and-hotfix.ps1`](../tools/bench/04-diag-and-hotfix.ps1)) + 3 офлайн-набора [`Bench.Tests.ps1`](../tools/bench/Bench.Tests.ps1), [`Bench.Interactions.Tests.ps1`](../tools/bench/Bench.Interactions.Tests.ps1) и [`Bench.Pass2.Tests.ps1`](../tools/bench/Bench.Pass2.Tests.ps1) (**207/207 Pester 6.2.0 PASS**: `58` + `111` + `38`, `0/9` AST-ошибок, `0` `PSScriptAnalyzer` Errors, `0E/0W/0I` на тестовых наборах + `node --check scripts/build_siberia_mbtiles.mjs`) обеспечивают защиту от случайного TCP/IPv6/mDNS автовыбора, проверку `Assert-Yt5760bDevice`, POSIX-экранирование ключей `settings`, обязательный **Gate-0 Smoke Test** с fail-closed `logcat` и `speed-profile`, обратимый деблоат (`24` Кат. A / `89` Deny-Guard, **`21` Pie-настройка** включая `window_animation_scale=0.5` и `transition_animation_scale=0.5` при нетронутом `animator_duration_scale` + опциональные `-ApplyBackgroundLockdown`, `-SwitchToAospIme`, `-OptimizeDailyApps`) и диагностику. См. [docs/BENCH_AND_DEBLOAT.md](BENCH_AND_DEBLOAT.md).
