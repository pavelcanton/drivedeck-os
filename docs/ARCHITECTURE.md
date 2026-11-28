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

- **Draw-phase рендер и Frustum Culling**: `android.graphics.Camera` с `setLocation(0f, 0f, -18f)` и наклоном `rotateX(44°)` вокруг точки привязки автомобиля `(0.50W, 0.65H)`. Обратная матрица `matrix.invert(invMatrix)` проецирует 4 угла экрана на плоскость карты, а `MapFrustumCuller` (SAT) отбрасывает невидимые тайлы (`<= 32` тайла на `1280×720 @ 213 dpi` вместо 121). `beamPath`/`chevronPath` создаются один раз в `remember` (0 сбросов Skia `Path` на кадр), а азимут `Animatable` обновляется в `LaunchedEffect` с `repeatOnLifecycle(STARTED)` и читается строго в `Canvas.onDraw` (0 рекомпозиций в движении).
- **Course-Up, ночной режим и жесты**: `BearingEmaFilter` (deadband `< 3 км/ч`, `alpha = 0.20`) + `AngleUnwrapper` вращают карту через `0°/360°`. Ночной режим использует предвычисленную 64K `RGB_565` LUT + 768 Б `ARGB_8888` LUT и ограниченный 3-слотовый синхронизированный пул буферов (`NightTileTinter`, без `ThreadLocal`-утечек на эластичном `Dispatchers.IO`, очищается в `TileRepository.onTrimMemory()`) под шлюзом **`TilePaletteGate`** (`@Volatile` fast-path + `paletteLock`). `LacettiApp` считывает начальное состояние фар до инициализации `TileRepository(initialNight = ...)` и `TilePaletteGate`, а `NativeMapView` применяет `setNightMode` через защищённый `SideEffect` (`intArrayOf(-1)`) до отрисовки Frame 1 — полностью устранён двойной декод тайлов при дневном холодном старте.
- **2-фазная инициализация и 5 уровней загрузки тайлов (`Dispatchers.IO` + выделенный сетевой диспетчер)**:
  1. `EXTERNAL_MBTILES`: `/sdcard/Maps/siberia_auto.mbtiles`, `/sdcard/hulauncher/siberia_auto.mbtiles` (проверка родительской папки и файла через `Files.readAttributes(..., NOFOLLOW_LINKS)`; `MbtilesReader` отвергает `CREATE VIRTUAL TABLE` и проверяет все 4 колонки `zoom_level/tile_column/tile_row/tile_data` через `PRAGMA table_info(tiles)`).
  2. `DISK_CACHE`: `/sdcard/hulauncher/cache/{z}/{x}/{y}.png` (фоллбэк `cacheDir/map_tiles`), `.nomedia` + неразрушающее скрытие записей `MediaStore` (`media_type = MEDIA_TYPE_NONE`), `readBounded`, атомарная запись `.tmp -> .png` и отложенный на 15 с LRU-прунинг `256 МБ` (`maxDepth(3)` с одним `Files.readAttributes(..., NOFOLLOW_LINKS)` вызовом на файл).
  3. `EMBEDDED_SIBERIA`: `assets/map/siberia_base.mbtiles` (**`12 943 360 Б` / `12.34 MiB`**, `−30.9%` vs PNG, `z6–z16`, **`1 072` WebP `q88` тайла**, `tile_count=1072`, `format=webp`, zero-copy `FileChannel.transferTo()`); `OsmTileHttpClient.start()` перенесён в Фазу 2 после монтирования встроенной базы.
  4. `ONLINE_OSM`: выделенный ленивый `networkFetchDispatcher = Dispatchers.IO.limitedParallelism(2)` (медленный 4G не вытесняет локальное декодирование MBTiles) + `Semaphore(2)`, таймауты `3 с / 4 с`, лимит `512 КБ`, защита `Retry-After` от `Long`-переполнения, `OsmTileBackoffGate` (сохраняет активный `429/503 Retry-After` при переключении сетей и применяет короткий клиентский backoff `15 с → 60 с` при серийных сетевых/TLS-сбоях), строгая валидация `TileValidation.parseValidTileDimensions` / `isValidTile` для **`RIFF/WEBP`** (`VP8 `, `VP8L`, `VP8X`, `1..512 px`, лимит `1 MiB`) и **PNG IHDR** (`1..1024 px`), отсев заглушек (`2049`, `6725`, `6987` Б), `User-Agent: DriveDeckOS/3.0`.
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
  - Модели `WeatherInfo` (+`humidityPercent`, `pressureMmHg`), `LauncherPrefs` (+`widgetPrefs: WidgetPrefs`, `vehicleName: String`, `sanitizeVehicleName` `<= 24` симв. без control-символов), `BackgroundPrefsSnapshot`, `LayoutCommand` выделены в `LauncherPrefsModels.kt`, сохранив `PrefsStore` строго в **7 публичных методах** (`703` LOC) и без циклов с `SettingsBackupCodec`. Экзекьютор `LacettiPrefsIO` инициализируется лениво (`by lazy`, 0 потоков на холодном старте) и обслуживает в том числе первичный seed одометра ТО без `QueuedWork`-сталла на Android 9.
  - `SettingsBackupCodec` (схема **`v3`**, обратно совместимая с `v1..v3`) атомарно сериализует `widgetPrefs` и `vehicleName` через `FileChannel.open(..., NOFOLLOW_LINKS)` + `force(true)` + `.bak`-откат с жёсткими лимитами массивов (`<= 16`) и санитизацией.
- **`data/WeatherRepository.kt` (`Closeable`) + `data/AppCatalogRepository.kt` (`Closeable`) + `LacettiApp` / `MainActivity` холодный старт**:
  - `WeatherRepository` запрашивает `relative_humidity_2m,surface_pressure` у Open-Meteo (`%.2f`), зажимает конечные выбросы (`tempC/feels/min/max ∈ -90..70`, `windKmh ∈ 0..300`, `humidity ∈ 0..100`, `pressure ∈ 650..850 mmHg`) и закрывает свой `CoroutineScope` в `close()`.
  - `AppCatalogRepository` ограничивает параллелизм декодирования иконок (`Dispatchers.IO.limitedParallelism(2)`), сортирует через `String.CASE_INSENSITIVE_ORDER`, закрывает `scope` в `close()` и регистрирует `packageReceiver` отложенно после Frame 1.
  - `LacettiApp` переносит все 6 ROM-ресиверов/observer-ов на `Looper.myQueue().addIdleHandler` (+500 мс фоллбэк с `terminated`-гардом) и пропускает синхронное чтение фар/предзагрузку иконок, когда они не нужны на Frame 1; `MainActivity` (`isFirstResume` + `decorView.post`) устраняет двойные cold-start IPC (`TelemetryService.start`, `EasyRemind`, `applyStatusBarAppearance`).
- **`TelemetryService` + `TelemetryHub` (`7/7`) + `MaintenanceTracker` + `ServiceSchedule` + `DriverAssistRules`**: фоновый `HandlerThread`, умные OBD-моточасы (`engineRunningProvider`), защита от дрейфа на стоянке, 4 регламента ТО + ОСАГО (`DATE_DDMMYYYY`, единые `MaintenanceItemKind.presetIntervalsKm` с `CustomizerMaintenanceCard`), и пошаговая проверка актуальности индикатора гололёда (`isOfflineIceCacheFresh` по целым минутам).
- **`RadioController` + `FmRadioPresets` + `KemerovoFmDirectory` / `MediaNotificationListener` + `NavMediaHub` + `AvrcpMediaParser` / `DayNightController` + `ScreenBrightnessController`**: FGS-first `startForegroundService(isplay=1)` при запуске FM; защёлкнутый `oemRadioPotentiallyAlive` (по манифесту `GalaRadio.apk` `0` статических `<receiver>` → безопасный 0-cost teardown при `setaudiotogps` и холодном старте с `boot_xyapkstart=1`), полное завершение `RadioService`/`QtActivity` пакетными `MAINUI_UPDATE` (`KillAppSync` / `?com.acloud.stub.extradio?`) + `xy.fmradio.quit` при Mute или перехвате фокуса, неблокирующая отсрочка `350 мс` при быстром Mute→Play/Tune/Seek (`syncGeneration` + `pendingDeferredPlay`) и `400 мс` защита от устаревшего `ACTION_SET_AUDIO_TO_GPS`; в `NavMediaHub` rising-edge `onBtStartedPlaying` срабатывает в том числе для fallback-уведомлений и legacy AOSP строго вне `stateLock`; пакетный `xy.update.freq`; ленивый `audioManager`; 28 станций Кемерово + до 16 подписей; ациклический `AvrcpMediaParser`; 4-уровневый арбитр День/Ночь + change-only `ContentObserver`.
- **UI-компоненты и zero-FBO архитектура (PowerVR GE8320)**:
  - `AuroraBackdrop` (`160×90 RGB_565`, 4× быстрее на Frame 1), кэш `TextStyle` в `LacettiText`, удаление неиспользуемого `DashboardState.installedApps`, zero-alloc форматирование напряжения (`ObdLiveState`, `DashboardModels`, `TelemetryAndUtilityWidgets`) и hex-токенов (`Elm327Protocol`), узкие `distinctUntilChanged` срезы для `MapStatusPillLeaf`, `EngineAlertBannerLeaf`, `ObdActionChipLeaf`, `NightHighwayTelemetryPillsLeaf` и `HeaderObdSlice`, мемоизация `visibleSlots` во всех 3 скинах, `LocalDashboardActive`-гейтинг `PinnedAppTile`, арбитраж свайпа меню `22dp` (`PointerEventPass.Initial`), тач-таргеты `>= 42dp` и 360° контраст WCAG AA `>= 4.51:1`.

## 3. Реальные тесты (**15 наборов / 282 JVM JUnit + 47 офлайн Pester 6.2.0 PASS**)

Запускаются командой `.\gradlew.bat testDebugUnitTest testReleaseUnitTest lintRelease --no-daemon --console=plain` (автоматически в `build.ps1`) и `Invoke-Pester .\tools\bench\Bench.Tests.ps1`:

| Набор тестов | Тестов | Покрываемые производственные классы и сценарии |
|---|---:|---|
| `WidgetLayoutConfigTest` | 36 | `WidgetLayoutEngine` (10 `WidgetType`, миграции, `partitionTeyesColumns`, `moveWithinGroup`), `resolveEditBarLayout`, арбитраж `22dp` свайпа меню vs карты, `WidgetMetricsEngine` (все 6 методов), `WidgetMetricFormatters`, `HybridTelemetrySlice`, `LacettiTheme` 360° WCAG AA `>= 4.51:1` |
| `TileValidationAndRadioTest` | 31 | `TileValidation` (строгие заголовки `RIFF/WEBP` `VP8`/`VP8L`/`VP8X` `<=512px` + PNG/IHDR `<=1024px`, OOM-бомбы/усечения `<=1 MiB`), `NightTileTinter` (65 536-LUT, 3-слотовый пул буферов, 256-уровневый паритет ARGB LUT), `TileDiskCache` (`.nomedia` + `MediaStore`), `TilePaletteGate` (стресс-тест TOCTOU под 6 потоками), `MbtilesReader`/`MbtilesStorage` (запрет `VIRTUAL TABLE`, 4 колонки `PRAGMA table_info`, `NOFOLLOW_LINKS` родителя/файла), `RadioController` + `FmRadioPresets` (FGS-first, `oemRadioPotentiallyAlive`, Mute/фокус-лосс `KillAppSync` + `xy.fmradio.quit`, `350 мс` Mute→Play/Tune/Seek defer, `400 мс` stale-GPS guard, пакетный `xy.update.freq`, отсев AM, `frd`/`rev` + 450 мс фоллбэк) |
| `ObdAndThermalMonitorTest` | 27 | `EngineThermalMonitor`, `Elm327Protocol` (11 Mode 01 PIDs, zero-alloc hex check), `Elm327SessionMachine` (demand-driven cadence, `1s` vs `3s`, динамический `setDemandedPids`, `unsupportedPids`, `BUS INIT` split-chunk), `ObdLiveState`, `TelemetryHub` smart moto-hours, `SoftChimePlayer` |
| `NavMediaHubTest` | 26 | `NavMediaHub` + `AvrcpMediaParser` + `MediaNotificationListener.isViableController` (BT `play_status`, защита ROM BT, AutoChips AVRCP 60 с TTL, фильтр `"Not Provided"`/`"<unknown>"`, rising-edge `onBtStartedPlaying` для fallback-уведомлений и legacy AOSP вне `stateLock`, гонки смены источника) |
| `MaintenanceFmBrightnessTest` | 24 | `ServiceSchedule` (ГРМ/Свечи/Торм/ОСАГО + `presetIntervalsKm`), `KemerovoFmDirectory`, `DriverAssistRules.sanitizeAutoBrightness` и `isOfflineIceCacheFresh`, `NumericKeypadOverlay` `DATE_DDMMYYYY` |
| `DriverFeaturesAndObdTest` | 19 | `MaintenanceTracker`, `NumericKeypadOverlay`, `TelemetryHub`, `DriverAssistRules`, `Elm327Protocol` + `ObdLiveState`, `SettingsBackupCodec` (v3 round-trip, миграция v1/v2, `.bak`-откат, 65 536 Б, symlink), `LauncherPrefs.sanitizeVehicleName`, `PrefsStore` FM-подписи, `hsvColor` |
| `HardeningRegressionTest` | 18 | Регрессии аудита: `MbtilesReader.close()` closed-guard, `OsmTileHttpClient` / `OsmTileBackoffGate`, `TileDiskCache.pruneDirectory`, `MediaNotificationListener`, `NavMediaHub.playPause`, `RadioController`, `TelemetryService.shouldDispatchStart`, `AppCatalogRepository` direct-first launch |
| `DayNightAndSolarTest` | 17 | `NoaaSolarCalculator`, `DayNightController` (4 уровня приоритета, `Lamplet_state +1`, `theme_mode` включая `-1` → `ReleaseOverride`), `resolveRussianGreeting` |
| `GeoMathTest` | 15 | `AngleUnwrapper`, `BearingEmaFilter`, `TileCoordMath`, `MapFrustumCuller` (SAT), `TileAncestorMath` (`z18 -> z6`) |
| `TelemetryHubTest` | 14 | `TelemetryHub` (приоритет GPS над `NETWORK_PROVIDER`, монотонные метки, таймаут `> 12 с`, тоннель, конкурентность) |
| `WeatherRepositoryTest` | 14 | `WeatherRepository.parseOpenMeteoJson` (все 15 WMO-кодов, зажим температур `-90..70` и ветра `0..300`, влажность `0..100%`, `hPa -> mmHg` `650..850`, отсев `NaN`), `buildForecastUrl` `%.2f`, триггер 5 км |
| `YandexNavParserTest` | 12 | `YandexNavParser` (манёвры, круговые/съезды, ETA, спам vs АЗС, очистка улиц, удаление по `activeNavKey`) |
| `TripComputerTest` | 11 | `TripComputer` (пробег, дрейф `<2 м`, зимняя стоянка, спайк, тоннель, паузы и сброс) |
| `SpeedAdaptiveZoomTest` | 10 | `SpeedAdaptiveZoom` (4 диапазона, гистерезис 3.5 с, cooldown 20 с, резкое торможение, `NaN`/отрицательные скорости) |
| `TelemetryServiceLifecycleTest` | 8 | `TelemetryServiceLifecycle` (`startForeground()`, `NotificationChannel`, апгрейд `COARSE -> FINE`, раздельный ретрай GPS/GNSS) |
| **Итого JVM + Bench** | **282 + 47** | **282 JVM (0 fail/err/skip; `66` `main` / `25 451` LOC, макс. `773`; `15` `test` / `11 847` LOC; `lintRelease`: `0 errors`; Deslop `6/6`; GSD `24/24`) + 47 Pester 6.2.0 (`tools/bench/Bench.Tests.ps1`, 0 ADB, `PSScriptAnalyzer: 0 Errors`)** |

## 4. Детерминированная сборка, ART-профили и гигиена APK (`app/build.gradle.kts`, `proguard-rules.pro`)

- **Детерминизм**: `vcsInfo { include = false }` и `dependenciesInfo { includeInApk = false; includeInBundle = false }`; релизный артефакт воспроизводит SHA-256 `fa4a27704ec3b5881300ec2221bc7b66fd62ba19845f36dfdb3a27c5761f9b70` (**`14 129 122 Б` / `13.47 MiB`**).
- **Single-DEX Pure-DEX + ART Baseline Profile**:
  - Весь байткод укладывается в **единый `classes.dex` (`2 364 404 Б`, `15 010` методов, `2 848` классов)** без `classes2.dex` и **`0` `.so` файлов** (`libandroidx.graphics.path.so` исключён, `0` Material3, `0` `Log.v|d|i`).
  - `app/src/main/baseline-prof.txt` (`271` активное правило → `9 613` R8-развёрнутых) сохраняет `HSPL` строго на критическом пути Frame 1 (вкл. value/tier/slice-классы и `ComposableSingletons`, холодные оверлеи/сервисы понижены `HSPL → HPL`) и компилируется в `assets/dexopt/baseline.prof` (`4 315 Б`) + `baseline.profm` (`562 Б`).
- **Гигиена и безопасность сборки**: узкие R8 `-keep enum ... { <fields>; values(); valueOf(String); }` для всех 16 персистентных enum (`98/98` констант), `-assumenosideeffects` для `Log.v/d/i/isLoggable`, `Intrinsics` и `EmojiCompat.isConfigured() return false`, `-convertchecknotnull` (AGP `8.7.3`), `-Xno-param/call/receiver-assertions`, `composeCompiler` без source/trace metadata, удаление `ProcessLifecycleInitializer` и `EmojiCompatInitializer` из `InitializationProvider` (с сохранением `ProfileInstallerInitializer`), `distributionSha256Sum` в `gradle-wrapper.properties`.

## 5. Стендовый контур (`tools/bench/` и `docs/BENCH_AND_DEBLOAT.md`)

- 5 PowerShell 5.1+ скриптов ([`bench-common.ps1`](../tools/bench/bench-common.ps1), [`01-backup.ps1`](../tools/bench/01-backup.ps1), [`02-install-and-smoke.ps1`](../tools/bench/02-install-and-smoke.ps1), [`03-debloat.ps1`](../tools/bench/03-debloat.ps1), [`04-diag-and-hotfix.ps1`](../tools/bench/04-diag-and-hotfix.ps1)) + офлайн-набор [`Bench.Tests.ps1`](../tools/bench/Bench.Tests.ps1) (**47/47 Pester 6.2.0 PASS**, `0` `PSScriptAnalyzer` Errors) обеспечивают защиту от случайного TCP автовыбора, проверку `Assert-Yt5760bDevice`, POSIX-экранирование ключей `settings`, восстановление `verifier_verify_adb_installs` в `finally`, обязательный **Gate-0 Smoke Test** с детекцией native-крашей (`SIGSEGV`/`SIGABRT`/`Fatal signal`) и безусловным `speed-profile`, обратимый деблоат (`24` Кат. A / `89` Deny-Guard, `19` Pie-настроек + опциональные `-ApplyBackgroundLockdown`, `-SwitchToAospIme`, `-OptimizeDailyApps`) и диагностику с чистым teardown `GalaRadio`. См. [docs/BENCH_AND_DEBLOAT.md](BENCH_AND_DEBLOAT.md).
