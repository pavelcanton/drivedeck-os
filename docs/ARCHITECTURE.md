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

## 3. Реальные hard-oracle тесты (**15 наборов / 91 плотный pure-JVM JUnit + 58 офлайн Pester 6.2.0 PASS**)

Запускаются командой `.\gradlew.bat testDebugUnitTest testReleaseUnitTest lintRelease --no-daemon --console=plain` (автоматически в `build.ps1`) и `Invoke-Pester .\tools\bench\Bench.Tests.ps1`:

| Набор тестов | Тестов | Независимые оракулы, фаззеры и покрываемые производственные классы |
|---|---:|---|
| `TileValidationAndRadioTest` | 9 | Независимые бинарные билдеры ISO 15948 PNG и RFC 6386/RIFF WebP (`VP8`/`VP8L`/`VP8X`, OOM-бомбы, усечения `0..32`, 400-case fuzzer), live pure-JVM SQLite3 B-tree валидатор встроенного `siberia_base.mbtiles` (`1 072` валидных `256×256` WebP), полный 65 536-цветный Double ColorMatrix оракул `NightTileTinter` + 8-поточный стресс пула/gate, `MbtilesReader`/`MbtilesStorage`/`TileDiskCache`/`OsmTileBackoffGate`, 500-шаговый детерминированный фаззер состояний `RadioController` |
| `DriverFeaturesAndObdTest` | 8 | Пре-лок ACC `[ATRV, 0105]`, 200-цикловые инварианты KWP2000-планировщика по всем 4 OBD-пресетам (`<= 3` быстрых, round-robin `<= 1`, `<= 1` медленный, `1s`/`3s`), деградация всех 10 опциональных PID (`1/2/3` промаха, `Н/Д`, без сброса KWP), `BigDecimal` zero-alloc integer-tenths оракул (`-500..+500`), 5 100-ячеечная матрица гололёда, 500-case swipe-slope fuzzer, `SettingsBackupCodec` v1/v2/v3 и `TelemetryHub` |
| `GeoMathTest` | 8 | Независимый EPSG:3857 Web Mercator forward/inverse round-trip (`< 1e-6°`, 1 000 выборок), 3-сторонний геодезический оракул (Law-of-Cosines + Spherical/WGS84 Vincenty + 500 троек метрических аксиом), `atan2` кратчайшая дельта, замкнутая сходимость `BearingEmaFilter`, subnormal/NaN фаззер `AngleUnwrapper`, 3D-камера, SAT-ромб, монотонный `MapFrustumCuller`, точное разбиение `4^step` `TileAncestorMath` (`z18 → z6`) |
| `ObdAndThermalMonitorTest` | 7 | Полный `0x00..0xFF` SAE J1979 прогон всех 9 однобайтовых PID (`BigDecimal` Load/TPS/Timing/STFT `HALF_EVEN`, bit-7/mod-128 MIL+DTC, потолок `150°C`), 1 500 пар `(A,B)` для `010C`/`0131`, прогон `0.0..25.0V` ATRV с отсевом 3-значных и отрицательных строк, 1 200+ фаззер ELM327/KWP2000 + 1-байтовый BLE стрим, 4 800-точечная матрица `EngineThermalMonitor`, 1 000-шаговый гистерезис прогрева и 4-поточный race-стресс |
| `DayNightAndSolarTest` | 6 | Независимый астрономический оракул Jean Meeus J2000.0 на 365 дней × 24 ч (`52 560` эпох по 6 широтам: Кемерово, Москва, Экватор, Мурманск, Сидней, Сан-Франциско, `|Δzenith| <= 0.65°`) + локальные 1 440-минутные суточные прогоны без дребезга, 72-состояния `DayNightController`, CAN/settings-матрица, славянская плюрализация `0..250` |
| `NavMediaHubTest` | 6 | Полная матрица `AvrcpMediaParser` (256 BT-масок, AVRCP статусы, AOSP `NaN`/`±Inf`, `MAX_AVRCP_ATTR_COUNT=16`, 16-строчная `isEmptyAospBtStub`), кросс-поточное доказательство отсутствия deadlock вне `stateLock`, 1 500-op 6-поточный стресс, 60 с AVRCP TTL и 300-шаговый фаззер арбитража |
| `TelemetryHubTest` | 6 | 8-поточный × 2 000-op (`16 000` ops) высококонкурентный стресс + 8-поточный тест монотонности `lifetimeGpsKm`/`lifetimeEngineSec`, арбитраж GPS vs `NETWORK_PROVIDER` (`14 999`/`15 000 мс`) и `OBD → авто GPS`, свежесть `12 000`/`12 001 мс`, умные OBD-моточасы и `persistEpoch`-гонка |
| `TripComputerTest` | 6 | Независимый сферический кинематический интегратор `∫v dt` (ползком 6 км/ч, старт-стоп, спайк, трасса 108 км/ч), 3-фиксовый re-anchor после тоннеля, отсев зимнего дрейфа на стоянке vs езда без скорости, защита от 1-с 5-км GPS-телепорта после 60 с стоянки и отката часов на стоянке |
| `WeatherRepositoryTest` | 6 | Независимый барометрический оракул (`760 / 1013.25`, `500..1300 hPa`), точные границы зажимов (`-90..70°C`, `0..300 км/ч`, `0..100%`), все 28 WMO-кодов, байтовый JSON-фаззер (усечения, глубина 600, 256 КБ, 250 мутаций), 4 551-ячеечная матрица гололёда, точные границы `isOfflineIceCacheFresh` и 5 км триггер |
| `YandexNavParserTest` | 6 | Полная матрица 4 навигаторов (RU/EN, эмодзи, многострочность, защита улиц `ул. Кольцевая`/`ул. Погодаева`/`Brighton`), Unicode NBSP/NNBSP/thin/zero-width пробелы (`250\u00A0м`, `1,5\u00A0км`, `300\u202Fм`), 500-case malformed fuzzer и 10 000-символьный ReDoS бенчмарк (`< 50 ms`, фактически **`7 ms`**) |
| `HardeningRegressionTest` | 5 | 100-конфигурационный lossless round-trip фаззер `SettingsBackupCodec` v3 со 100% покрытием всех enum, точные границы `65 536`/`65 537` Б ASCII/UTF-8, симлинки, миграция v1/v2, 6-поточный стресс `PrefsStore` (`apply()` vs `LacettiPrefsIO` FIFO `commit()`), 64-строчная таблица `TelemetryService.shouldDispatchStart` |
| `MaintenanceFmBrightnessTest` | 5 | Независимый григорианский оракул Howard Hinnant (0 вызовов `java.time`) на все 80 лет `2020..2099`, 300-case фаззер ТО/калибровки, 500-шаговый фаззер клавиатуры, полная 206-шаговая FM-орбита (`87.5..108.0 MHz`), 200-case алгебра пресетов, 28 станций Кемерово и монотонность автояркости |
| `WidgetLayoutConfigTest` | 5 | Независимый Double WCAG 2.1 sRGB оракул по всем `360°` × Day/Night × Wallpaper/OLED × все `TextTintMode` + cross-hue `CUSTOM_HUE` матрица (`accentHue × textHue`) на `accentSoft@cardElevated`, 500-шаговый алгебраический фаззер биекций/инволюций/smart-swap/`Z3`, геометрия Teyes/EditBar/TripCardTier и форматтеры |
| `SpeedAdaptiveZoomTest` | 4 | Независимый `ReferenceZoomOracle` на 600-шаговой симуляции поездки, 2 001-точечная проверка антитонности, доказательство отсутствия дребезга на границах `30/70/90 км/ч`, dwell `1/3.5/5 с` и emergency-unlock |
| `TelemetryServiceLifecycleTest` | 4 | Полная 64-состояния таблица `shouldDispatchStart`, 300-шаговый случайный фаззер переходов, точная трассировка вызовов (`COARSE→FINE`, ретраи GPS/GNSS, teardown/cold restart) и 8-поточная гонка main-looper |
| **Итого JVM + Bench** | **91 + 58** | **91 плотный hard-oracle JVM (Debug + Release PASS, 0 fail/err/skip, 0 `@Ignore`, 0 warnings; `66` `main` / `25 571` LOC, макс. `773`; `15` `test` / `9 429` LOC; `lintRelease: 0 errors`; Deslop `6/6`; GSD `24/24`) + 58 офлайн Pester 6.2.0 (`tools/bench/Bench.Tests.ps1`, 0 ADB, `PSScriptAnalyzer: 0 Errors`, `Bench.Tests.ps1: 0/0/0`)** |

### 3.1. 10 реальных багов, выявленных hard-oracle тестами и исправленных

1. **`GeoMath.kt` (`AngleUnwrapper.normalizeAngle360` + `MapFrustumCuller.computeVisibleBoundsInto`)**: отрицательные субнормалы (`-Double.MIN_VALUE`, `-1e-15`) округлялись в `360.0` (нарушая `[0.0, 360.0)`), а асимметричный Y-clamp мог инвертировать `minTy > maxTy` на внеякорных квадах → канонизация `>= 360.0 || == 0.0 -> +0.0` и симметричный `[minAllowedY, maxAllowedY]`.
2. **`SettingsBackupCodec.kt` (`normalizeHue`) + `LacettiTheme.kt` (`hsvColor`)**: безусловное `((hue % 360f) + 360f) % 360f` переходило `512f` в `Float` и теряло 1 LSB мантиссы на экспорте/импорте (`326.1f → 326.09998f`) → условное `+360f` только при `< 0f`.
3. **`AvrcpMediaParser.kt` (`parseLegacyMediaBroadcast`)**: ветка `ACTION_AOSP_METACHANGED`/`PLAYSTATECHANGED` не проверяла `.isFinite()`, превращая `NaN`/`±Inf` в `isPlaying = false` → добавлена проверка `d.isFinite()`.
4-5. **`Elm327Protocol.kt` (`parseBatteryVoltage` & `extractMode01PayloadHex`)**: regex напряжения подстрокой матчил `"114.2V"`/`"-12.5V"` (`14.2V`/`12.5V`), а компактная ветка `ATS0` вырезала мусор `NON_HEX_REGEX.replace`, склеивая `"4105ZZ82"` в `90°C` → добавлены строгие границы `(?<![\d.,\-+])...(?!\d)` и валидация `compact.all(::isHexDigitUpper)` (с безопасным `isMode01HeaderToken` после BLE-флуда).
6-7. **`TripComputer.kt` (`onLocationFix`)**: замороженный на стоянке `lastFixMs` принимал 1-секундный 5-км GPS-телепорт после 60 с ожидания (деля `5000 м / 61 с = 82 м/с <= 120`), а запоздалый пакет откатывал `lastMovingCheckMs` → разделены дистанционный якорь `(lastLat, lastLon)` и последний валидный фикс `(lastValidLat, lastValidLon, lastFixMs)` с единой монотонной проверкой.
8. **`LacettiTheme.kt` (`buildLacettiPalette`)**: cross-hue `TextTintMode.CUSTOM_HUE` падал ниже WCAG 2.1 AA на `accentSoft@cardElevated` (до `3.25:1` в Night `(60°, 240°)` и `4.21:1` в Day `(240°, 60°)`) → добавлены динамические солверы `nightLegibleText`/`dayLegibleText` (`>= 4.70:1` по худшему композитному фону на всех `360°×360°` парах).
9-10. **`YandexNavParser.kt` (`DISTANCE_REGEX`/`ETA_REGEX`/`STREET_SUFFIX_REGEX` + `normalizeField`)**: квадратичный ReDoS (`12 994 ms` на 10 000-символьных строках) и слепота `\s*` к русским пробелам `\u00A0`/`\u2009`/`\u202F` и zero-width символам → ввод ограничен `512` символами с нормализацией Unicode-пробелов/ZWSP, а все regex переписаны в строго линейные O(n) с посессивными квантификаторами (**`12 994 ms → 7 ms`**, ускорение **1 856×**).

## 4. Детерминированная сборка, ART-профили и гигиена APK (`app/build.gradle.kts`, `proguard-rules.pro`)

- **Детерминизм**: `vcsInfo { include = false }` и `dependenciesInfo { includeInApk = false; includeInBundle = false }`; релизный артефакт воспроизводит SHA-256 `75907bd626f1ab06a3ada7cecf2a94a0031799fe8508fa048dc6ab7534e782be` (**`14 130 027 Б` / `13.48 MiB`**).
- **Single-DEX Pure-DEX + ART Baseline Profile**:
  - Весь байткод укладывается в **единый `classes.dex` (`2 366 064 Б`, `15 018` методов, `2 848` классов)** без `classes2.dex` и **`0` `.so` файлов** (`libandroidx.graphics.path.so` исключён, `0` Material3, `0` `Log.v|d|i`).
  - `app/src/main/baseline-prof.txt` (`271` активное правило → `9 613` R8-развёрнутых) сохраняет `HSPL` строго на критическом пути Frame 1 (вкл. value/tier/slice-классы и `ComposableSingletons`, холодные оверлеи/сервисы понижены `HSPL → HPL`) и компилируется в `assets/dexopt/baseline.prof` (`4 316 Б`) + `baseline.profm` (`562 Б`).
- **Гигиена и безопасность сборки**: узкие R8 `-keep enum ... { <fields>; values(); valueOf(String); }` для всех 16 персистентных enum (`98/98` констант), `-assumenosideeffects` для `Log.v/d/i/isLoggable`, `Intrinsics` и `EmojiCompat.isConfigured() return false`, `-convertchecknotnull` (AGP `8.7.3`), `-Xno-param/call/receiver-assertions`, `composeCompiler` без source/trace metadata, удаление `ProcessLifecycleInitializer` и `EmojiCompatInitializer` из `InitializationProvider` (с сохранением `ProfileInstallerInitializer`), `distributionSha256Sum` в `gradle-wrapper.properties`.

## 5. Стендовый контур (`tools/bench/` и `docs/BENCH_AND_DEBLOAT.md`)

- 5 PowerShell 5.1+ скриптов ([`bench-common.ps1`](../tools/bench/bench-common.ps1), [`01-backup.ps1`](../tools/bench/01-backup.ps1), [`02-install-and-smoke.ps1`](../tools/bench/02-install-and-smoke.ps1), [`03-debloat.ps1`](../tools/bench/03-debloat.ps1), [`04-diag-and-hotfix.ps1`](../tools/bench/04-diag-and-hotfix.ps1)) + офлайн-набор [`Bench.Tests.ps1`](../tools/bench/Bench.Tests.ps1) (**58/58 Pester 6.2.0 PASS**, `0` `PSScriptAnalyzer` Errors across all 6 scripts, `0/0/0` on `Bench.Tests.ps1`) обеспечивают защиту от случайного TCP автовыбора, проверку `Assert-Yt5760bDevice`, POSIX-экранирование ключей `settings`, восстановление `verifier_verify_adb_installs` в `finally`, обязательный **Gate-0 Smoke Test** с детекцией native-крашей (`SIGSEGV`/`SIGABRT`/`SIGBUS`/`SIGILL`/`SIGFPE`/`Fatal signal`) и безусловным `speed-profile`, обратимый деблоат (`24` Кат. A / `89` Deny-Guard, `19` Pie-настроек + опциональные `-ApplyBackgroundLockdown`, `-SwitchToAospIme`, `-OptimizeDailyApps`) и диагностику с чистым teardown `GalaRadio`. См. [docs/BENCH_AND_DEBLOAT.md](BENCH_AND_DEBLOAT.md).
