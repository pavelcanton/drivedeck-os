# Архитектура DriveDeck OS 3.0

Проект построен по строго ациклической слоистой архитектуре с разделением чистой доменной логики (`100%` JVM-тестируемой), слоя данных, фоновых сервисов и декларативного UI на Jetpack Compose без Material3 и без FBO-масок. Целевой референсный профиль — **YT5760B (`AutoChips AC8259SV`, Android 9.0 Pie core со спуфингом SDK 29 / Android 10, 3.0 GiB DRAM, `ro.config.low_ram=true`)** в автомобиле **Chevrolet Lacetti (J200)**; `applicationId = "tools.hulauncher"` и `PREFS_NAME = "lacetti_drive_os_v3"` сохранены для бесшовного обновления поверх предыдущих сборок.

```mermaid
flowchart LR
    subgraph Services["Слой сервисов (service/, 14/15)"]
        TS["TelemetryService\n(HandlerThread, GPS/GNSS)"]
        MNL["MediaNotificationListener\n(MediaSession 96x96 + Я.Навигатор HUD)"]
        RC["RadioController + RadioProtocol\n(GalaRadio FGS-first + kHz)"]
        OBD["ObdBleManager + ObdLiveState\n(Demand-driven BLE GATT Actor)"]
        SBCtrl["ScreenBrightnessController +\nSoftChimePlayer + SafetyCoPilotRuntime"]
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

    subgraph Data["Слой данных (data/, 15/15)"]
        TR["TileRepository + MbtilesReader\n(2-phase init + Pie-gated pool + RWLock)"]
        RR["RouteRepository\n(OSRM 4G + Offline Great-Circle + Async IO)"]
        WR["WeatherRepository\n(Open-Meteo %.2f + Humidity/mmHg)"]
        ACR["AppCatalogRepository\n(64x64 lazy ImageBitmap LruCache)"]
        SBC["SettingsBackupCodec + AtomicJsonFileStore +\nDataSecurityGuards (NOFOLLOW JSON v4 + SSRF)"]
    end

    subgraph UI["Jetpack Compose UI (ui/)"]
        NMV["NativeMapView + MapCanvasEngine +\nMapRouteOverlayRenderer (Zero-FBO 2D/3D)"]
        CMP["WidgetMetricFormatters + ObdGaugesWidget +\nTripComputer (+Bodies) + Speedo/Weather/Quick"]
        OV["3 Скина + 6-кн. док + SavedPlaces (★) +\nCustomizer (Drive-Lock) + NightHighway"]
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

## 1. Нативный 3D-движок карт (`ui/map/NativeMapView.kt` + `ui/map/MapCanvasEngine.kt` + `data/TileRepository.kt` + `data/MbtilesReader.kt`)

Вместо `WebView` + Leaflet используется аппаратно-ускоренный Compose `Canvas` (отрисовка вынесена в `MapCanvasEngine.kt`):

- **Draw-phase рендер и Frustum Culling**: `android.graphics.Camera` с `setLocation(0f, 0f, -18f)` и наклоном `rotateX(44°)` вокруг точки привязки автомобиля `(0.50W, 0.65H)`. Обратная матрица `matrix.invert(invMatrix)` проецирует 4 угла экрана на плоскость карты, а `MapFrustumCuller` (SAT) отбрасывает невидимые тайлы (`<= 32` тайла на `1280×720 @ 213 dpi` вместо 121). `beamPath`/`chevronPath` создаются один раз в `remember` (0 сбросов Skia `Path` на кадр), а азимут `Animatable` обновляется в `LaunchedEffect` с `repeatOnLifecycle(STARTED)` и читается строго в `Canvas.onDraw` (0 рекомпозиций в движении).
- **Course-Up, ночной режим и жесты**: `BearingEmaFilter` (deadband `< 3 км/ч`, `alpha = 0.20`) + `AngleUnwrapper` вращают карту через `0°/360°`. Ночной режим использует разделяемую **512 Б `RGB_565` LUT** (`32 + 64 + 32` `Int`, 8 cache lines L1D, побитово эквивалентна всем `65 536` значениям, экономия `128 КБ` кучи) + 768 Б `ARGB_8888` LUT и ограниченный 3-слотовый пул буферов (`NightTileTinter`, `0` `ThreadLocal` в `TileRepository` — все scratch-пулы очищаются в `onTrimMemory()`/`close()`) под шлюзом **`TilePaletteGate`** (`@Volatile` fast-path + `paletteLock`). `LacettiApp` считывает начальное состояние фар однократно (`initialHeadlightChecked`) до инициализации `TileRepository(initialNight = ...)` и `TilePaletteGate`, а `NativeMapView` консолидирует подписку `telemetryFlow` в единый lifecycle-коллектор, читает `displayZoomState` строго внутри листа `MapSpeedBadgeLeaf` и применяет `setNightMode` через защищённый `SideEffect` до Frame 1.
- **2-фазная инициализация и 5 уровней загрузки тайлов (`Dispatchers.IO` + выделенный сетевой диспетчер)**:
  1. `EXTERNAL_MBTILES`: `/sdcard/Maps/siberia_auto.mbtiles`, `/sdcard/hulauncher/siberia_auto.mbtiles` (проверка родительской папки и файла через `Files.readAttributes(..., NOFOLLOW_LINKS)`, лимит `<= 512 MiB` и проверка свободного места `StatFs >= fileSize + 256 MiB`, атомарный стейджинг в приватный `noBackupFilesDir/ext_mbtiles_stage` вне `storageLock` против TOCTOU; для Android 9 Pie SQLite 3.22 `MbtilesReader` проверяет **все** строки `sqlite_master` по строгому allowlist — разрешены только обычные таблицы `tiles`/`metadata`/`sqlite_stat1`, автоиндексы `sqlite_autoindex_*` и простые колоночные индексы, а `VIRTUAL TABLE`, триггеры, `VIEW` и expression-индексы отклоняются немедленно; `PRAGMA cell_size_check = ON` и проверка 4 колонок `PRAGMA table_info(tiles)`).
  2. `DISK_CACHE`: `/sdcard/hulauncher/cache/{z}/{x}/{y}.png` (фоллбэк `cacheDir/map_tiles`), **0-syscall** битовая маска `presentZoomDirs` (`z0..z22`) мгновенно пропускает пустые/отсутствующие zoom-папки до любого `lstat`, `.nomedia` + неразрушающее скрытие записей `MediaStore` (`media_type = MEDIA_TYPE_NONE`), `readBounded`, атомарная запись `.tmp -> .png` без лишнего `fdatasync` на регенерируемых тайлах и отложенный на 15 с LRU-прунинг `256 МБ`.
  3. `EMBEDDED_SIBERIA`: `assets/map/siberia_base.mbtiles` (**`12 943 360 Б` / `12.34 MiB`**, `−30.9%` vs PNG, `z6–z16`, **`1 072` WebP `q88` тайла**, `tile_count=1072`, `format=webp`, zero-copy `FileChannel.transferTo()`, **`mmap_size = 16 MiB`** с автоматическим фоллбэком `cache_size = -1536` при `mmap <= 0`); `OsmTileHttpClient.start()` перенесён в Фазу 2 после монтирования встроенной базы.
  4. `ONLINE_OSM`: выделенный ленивый `networkFetchDispatcher = Dispatchers.IO.limitedParallelism(2)` + `Semaphore(2)`, ленивый `connectivityManager`, HTTP/1.1 keep-alive и переиспользование TLS-сессий (`PublicOnlySslSocketFactory`: zero-arg `createSocket()` fail-closed с `IOException`, строгая проверка `pinnedSet` + `isPublicInternetAddress` во всех `InetAddress`/`host` перегрузках, защита от private/loopback/link-local/CGNAT в Pie OkHttp `createSocket(Socket, ...)` до TLS-рукопожатия + exact-length `readBounded(expectedContentLength)` без лишнего `disconnect()`), таймауты `3 с / 4 с`, лимит `512 КБ`, защита `Retry-After` от `Long`-переполнения, `OsmTileBackoffGate`, строгая валидация `TileValidation.parseValidTileDimensions` / `isValidTile` для **`RIFF/WEBP`** и **PNG IHDR**, `User-Agent: DriveDeckOS/3.0`.
  5. `ANCESTOR_FALLBACK`: синхронный GPU-кроп предка из `LruCache` (до **12 уровней** вверх от `z18` до `z6`), **`8 MiB`** (`64` тайла = `2×` максимального 32-тайлового viewport) при `isLowRamDevice`, пул `inBitmap` (`10` слотов / `1.25 MiB`) с карантином HWUI `RenderThread`, защитой `shouldUseInBitmapForPayload` (`SDK <= 29` отключает `inBitmap` для RIFF/WebP против `SkWebpCodec`/`libhwui` faults) и **Pie-гейтингом `TileRepository.reusePool`** (`SDK <= 29` удерживает `0` битмапов в пуле офлайн до реального PNG-спроса — **экономия `−1.28 MiB` PSS** на YT5760B), `0` `ThreadLocal`, `MbtilesReader` с `ReentrantReadWriteLock` и `mmap_size=16MB` (встроенная БД) / `0` (staged внешний файл).
- **Гибридная миникарта маршрута Яндекс Карт (`AndroidManifest` `.RouteShareAlias` + `YandexNavParser` / `YandexLinkParser` + `RouteGeometryMath` + `RouteRepository` + `MapRouteOverlayRenderer`)**:
  - **Автоматический live TBT HUD**: `MediaNotificationListener` извлекает `48×48` растровую иконку манёвра (fail-closed для `Icon` на API 26–27 без загрузки произвольных `TYPE_URI`, кэш-эвикция `cachedPkgContexts`, вне-Main масштабирование `TYPE_BITMAP` и безопасная software-копия для `Bitmap.Config.HARDWARE`), дистанцию/время до финиша и расчётное время прибытия (ETA) с fallback-разбором `RemoteViews` в `YandexNavParser` (`NavHudBanner`).
  - **2-тапный маршрут «Поделиться → На миникарту» и `★` долгое нажатие «Домой»**: экспортированный `activity-alias` `.RouteShareAlias` принимает строго `ACTION_SEND` (`text/plain`) и `ACTION_VIEW` (`geo:`) без перехвата `https://`; `RouteRepository` восстанавливает сохранённый маршрут асинхронно на `Dispatchers.IO`, а `clearRoute()` обновляет `Idle` синхронно и сериализует удаление файла на `Dispatchers.IO` (0 блокировок Main Thread); `MapTopOverlayLeaf` коллекционирует узкий `@Immutable RouteHeaderSlice` с `distinctUntilChanged()`, а zero-FBO `MapRouteOverlayRenderer` предрассчитывает полуплоскости квада и точный AABB 1 раз за кадр (`0` аллокаций, без `hypot()` в цикле сегментов).

## 2. Доменная модель слотов виджетов, Demand-Driven KWP2000 и сервисы

- **`domain/WidgetMetricsConfig.kt` (`WidgetMetricsEngine`, 6/7 публичных методов)**:
  - Определяет 8 персистентных enum (все защищены в `app/proguard-rules.pro` от R8-обфускации): `ObdPid` (11 Mode 01 PIDs + `DEFAULT_DEMANDED`), `ObdMetricKind` (15 метрик: 12 OBD-II + 3 гибридных GPS/ТО), `ObdGaugePreset` (4 пресета), `TripCellKind` (11 метрик), `SpeedSource` (`GPS` / `OBD_WITH_GPS_FALLBACK`), `SpeedoSubMetric` (7 под-метрик), `QuickActionKind` (14 действий лаунчера), `WeatherDetailMode` (3 режима детализации) и `@Immutable data class WidgetPrefs`.
  - `WidgetMetricsEngine` предоставляет `sanitize`, `assignSlot` (smart-swap дублей), `encodeList`, ограниченный `decodeList`, `computeRequestedObdPids(visibleWidgets, widgetPrefs)` и `resolveDisplaySpeed(...)`.
- **`domain/Elm327Protocol.kt` (`3/7` + `Elm327SessionMachine` `5/7`) + `service/ObdLiveState.kt` + `service/ObdBleManager.kt` (`5/7`)**:
  - `Elm327Protocol` декодирует `ATRV` (АКБ) и все 11 SAE J1979 Mode 01 PIDs (`0105` ОЖ, `010C` RPM, `010D` скорость, `0104` нагрузка, `0111` дроссель, `010B` ДАД/MAP, `010E` УОЗ, `0106` STFT, `010F` впуск IAT, `0131` пробег после сброса DTC, `0101` MIL/DTC) с проверкой границ и конечности.
  - Табличная машина состояний `Elm327SessionMachine` (`EnumMap<ObdPid, PidProbeState>`) опрашивает строго `[ATRV, 0105]` до захвата KWP2000 (окно `10 с` + однократное продление по `rxBuffer` против split-chunk `BUS INIT`), при получении `LV RESET` / `BUS INIT` / `SEARCHING...` в середине цикла сбрасывает захват KWP2000 без ложного инкремента `unsupportedMisses` и чисто перезапускает опрос с `0105`. После захвата держит `<= 3` быстрых PID за цикл (round-robin при переполнении, ускоренный интервал `1 000 мс` только при активном `010D`/`0111`, иначе `3 000 мс`) и `<= 1` медленного piggyback за цикл (`010F`, `0101`, `0106`, `0131`, с немедленным первичным опросом нового медленного PID в свободное окно). На 2 пропусках PID очищается (`clearedPids`), на 3 пропусках мягко отключается (`unsupportedPids` → `Н/Д` / `Нет в ЭБУ`) без сброса KWP/GATT; `0105` на 2 пропусках очищает все ECU-метрики и перезапускает пробы при пробуждении ЭБУ.
  - `ObdBleManager` (`connectGatt(..., handler = null)` + синхронный `copyOf()` на Binder-потоке, проверка `BLUETOOTH_CONNECT` на API 31+) принимает динамические обновления спроса `setRequestedPids(Set<ObdPid>)` на актёр-потоке (0 потоков при выключённом OBD) с немедленной очисткой снятых PID без переподключения GATT; `LacettiApp.syncObdPollingDemand()` синхронизирует спрос при старте, изменении скина/слотов и импорте бэкапа (сохраняя `010C` ради умных моточасов и детекции отказа генератора `< 12.2V`, а также `010D` при `OBD_WITH_GPS_FALLBACK` для спидометра, `NightHighway` и `SafetyCoPilotRuntime` на всех скинах).
  - **`service/SafetyCoPilotRuntime.kt` + `EngineThermalMonitor` + `SoftChimePlayer`**: процессорный фоновый рантайм в `LacettiApp` (`SafetyUiState`), объединяющий 4 тепловые зоны, однократный `EngineWarmupTracker` (`<42°C`), аварийные алерты (`OVERHEAT > VOLTAGE_HIGH > ALTERNATOR_LOW > BATTERY_LOW`), сигнал превышения скорости (`гистерезис 5 км/ч`, пауза `30 с`), трекер усталости (`2 ч / 3 ч`, автосброс через `15 мин` стоянки) и неблокирующий **Drive-Lock** (`≥10 / <5 км/ч`, тумблер `hideEditControlsWhileDriving`) — не сбрасывается и продолжает звучать поверх `STREAM_NOTIFICATION` без аудиофокуса даже при навигации в Яндекс Картах или ZLink.
- **`data/LauncherPrefsModels.kt` + `data/PrefsStore.kt` (`7/7`) + `data/SettingsBackupCodec.kt` + `data/AtomicJsonFileStore.kt` (схема v4)**:
  - Модели `WeatherInfo` (+`humidityPercent`, `pressureMmHg`), `LauncherPrefs` (+`widgetPrefs: WidgetPrefs`, `vehicleName: String`, `safetyAlerts.hideEditControlsWhileDriving`), `BackgroundPrefsSnapshot`, `LayoutCommand` выделены в `LauncherPrefsModels.kt`, сохранив `PrefsStore` строго в **7 публичных методах** (`<= 800` LOC). **Все** записи `SharedPreferences` сериализуются через ленивый FIFO-экзекьютор `LacettiPrefsIO` (`commit()`, `0` вызовов `.apply()`, 0 потоков на холодном старте), исключая `QueuedWork`-блокировки Main Thread в `Activity.onStop()` на Android 9 Pie.
  - `SettingsBackupCodec` + `AtomicJsonFileStore` (схема **`v4`**, обратно совместимая с `v1..v4`) атомарно сериализуют `widgetPrefs`, `safetyAlerts` (вкл. `hideEditControlsWhileDriving`), `savedPlaces` и `vehicleName` через `FileChannel.open(..., NOFOLLOW_LINKS)` + `force(true)` + `.bak`-откат с жёсткими лимитами массивов (`<= 16`) и санитизацией.
- **`data/WeatherRepository.kt` (`Closeable`) + `data/AppCatalogRepository.kt` (`Closeable`) + `LacettiApp` / `MainActivity` холодный старт**:
  - `WeatherRepository` использует ленивый `connectivityManager`, HTTP keep-alive + exact-length `readBounded`, запрашивает `relative_humidity_2m,surface_pressure` у Open-Meteo (`%.2f`), зажимает конечные выбросы и закрывает `CoroutineScope` в `close()`.
  - `AppCatalogRepository` ограничивает кэш иконок до **`1 MiB`** при `isLowRamDevice` (`2.5 MiB` на обычных устройствах), не поднимает `iconRevision` в фоновом `onTrimMemory()` (обновление перенесено в `onForegroundResume()`), ограничивает параллелизм декодирования (`Dispatchers.IO.limitedParallelism(2)`) и регистрирует `packageReceiver` отложенно после Frame 1. `LacettiRoot` выносит подписки `installedApps`/`loadedOnce` в листья оверлеев и держит `pinnedApps` через `combine + distinctUntilChanged`, устраняя рекомпозицию корня на `T+2s`.
  - `LacettiApp` пропускает `syncObdPollingDemand()` при выключённом OBD, не повторяет `readInitialHeadlightState()` в `runPostFrameSystemInit()`, запускает `ProfileInstaller.writeProfile(this)` асинхронно на `Dispatchers.IO` после Frame 1 и переносит все 6 ROM-ресиверов/observer-ов на `Looper.myQueue().addIdleHandler`.
- **`TelemetryService` + `TelemetryHub` (`7/7`) + `MaintenanceTracker` + `ServiceSchedule` + `DriverAssistRules`**: фоновый `HandlerThread`, умные OBD-моточасы (`engineRunningProvider`), защита от дрейфа на стоянке, 4 регламента ТО + ОСАГО (`DATE_DDMMYYYY`, единые `MaintenanceItemKind.presetIntervalsKm` с `CustomizerMaintenanceCard`), и пошаговая проверка актуальности индикатора гололёда (`isOfflineIceCacheFresh` по целым минутам).
- **`RadioController` + `RadioProtocol` + `FmRadioPresets` + `KemerovoFmDirectory` / `MediaNotificationListener` + `NavMediaHub` + `AvrcpMediaParser` / `DayNightController` + `ScreenBrightnessController`**: чистый протокольный слой `service/RadioProtocol.kt` выделен отдельно от контроллера (`RadioState`, `RadioServiceCommand` и сборка интентов XYAuto `GalaRadio`); FGS-first `startForegroundService(isplay=1)` при запуске FM; защёлкнутый `oemRadioPotentiallyAlive` (`0` статических `<receiver>` в `GalaRadio.apk`), полное завершение `RadioService`/`QtActivity` пакетными `MAINUI_UPDATE` (`KillAppSync` / `?com.acloud.stub.extradio?`) + `xy.fmradio.quit` при Mute или перехвате фокуса, неблокирующая отсрочка `350 мс` при быстром Mute→Play/Tune/Seek и `400 мс` защита от устаревшего `ACTION_SET_AUDIO_TO_GPS`; в `NavMediaHub` + `MediaNotificationListener` при перехвате BT сбрасывается dedupe публикации, поэтому возобновление того же трека всегда возвращает карточку плеера; rising-edge `onBtStartedPlaying` срабатывает вне `stateLock`; 28 станций Кемерово + до 16 подписей; ациклический `AvrcpMediaParser`; 4-уровневый арбитр День/Ночь + change-only `ContentObserver`.
- **UI-компоненты и zero-FBO архитектура (PowerVR GE8320, `v3.0.4` Cockpit UX)**:
  - `GlassCard` с кэшированными вертикальными градиентами, ceramic-поверхностями дневной темы и specular-контурами, `tabularNums = true` (`tnum`) в `LacettiText`, единый zero-FBO векторный набор иконок `CockpitIcons.kt` (вкл. `CockpitIcon.COFFEE_CUP`, 0 raw emoji и 0 raw `⚙` в UI, `drawWithCache`, 0 FBO), цифровой кластер `SpeedometerWidget`, `AuroraBackdrop` (`160×90 RGB_565`), `MapCanvasEngine`, `SafetyCoPilotRuntime`-подписка в `EngineAlertBanner` (с тёмными антибликовыми уведомлениями поверх `#000000` `NightHighwayOverlay`), 6-кнопочный `13.5sp` нижний док (`Меню`/`Карты`/`Музыка`/`Радио`/`ZLink`/`Тема`), 3-кнопочная панель правки (`✓ Готово` / `⊞ Виджеты (S/M/L)` / `⚙ Тема`), чип `Виджеты` в шапке `Ambient Horizon` и `Night Drive`, swap `Правка`↔`★ Места` на левом рельсе `Teyes Cockpit` при активном Drive-Lock, долгое нажатие `★` на карте → «Домой», `SavedPlacesOverlay` с `48dp` полем ввода и автозакрытием IME, `1°` квантизация RGB-круга `ColorWheelPicker`, невидимые тач-зоны `>= 44dp` на компактных кнопках, **все `80` файлов `main` строго `<= 800` LOC (макс. `798`) и все директории `<= 15`**, `0` `StateFlow.value` внутри `@Composable`, `360°×360°` контраст WCAG 2.1 AA+ и живой `dumpsys gfxinfo`: **`Layers Total = 0.00 KB (numLayers = 0)`**.

## 3. Реальные hard-oracle, security и runtime тесты (**74 набора в 7 подпакетах / 1 042 pure-JVM JUnit + 211 офлайн Pester 6.2.0 = 1 253 теста PASS**)

Запускаются в CI командой `.\gradlew.bat testDebugUnitTest testReleaseUnitTest jacocoPureJvmBranchCheck lintRelease --no-daemon --console=plain`
(локальный `build.ps1` запускает `testDebugUnitTest testReleaseUnitTest assembleRelease`) и `Invoke-Pester .\tools\bench`:

| Подпакет `app/src/test/.../hulauncher/` | Наборов | Тестов | LOC | Покрытие, независимые оракулы, security и runtime-тесты |
|---|---:|---:|---:|---|
| `data/` | 15 | 199 | 12 186 | `MbtilesPieSecurityTest` (реальный SQLite JDBC PoC: триггеры, `VIEW`, expression-индексы, `sqlite_autoindex_*`, TOCTOU стейджинг `ext_mbtiles_stage`), `TileRepositoryRuntimeTest` (5-tier load, `reusePool` Pie WebP gating, `TilePaletteGate`), `DataSecurityHardeningTest` (zero-arg `createSocket()` fail-closed, `pinnedSet`, SSRF/DNS-rebinding), `DataPass2/3`, property-фаззеры `SettingsBackupCodec` v1–v4, live B-tree `siberia_base.mbtiles` (`1 072` тайла), `NightTileTinter`, `RouteRepository`, `WeatherRepository`, `PrefsStore` |
| `domain/` | 15 | 209 | 8 308 | Независимый астрономический оракул Jean Meeus J2000.0 (`52 560` эпох), `DayNightController`, 80-летний календарь Howard Hinnant (`2020..2099`), `MaintenanceTracker`/`ServiceSchedule`, `FmRadioPresets`/`KemerovoFmDirectory`, `DriverAssistRules` (вкл. `DriveLockGuard` `≥10 / <5 км/ч`), `SafetyAndSavedPlacesTest` + фаззеры, `WidgetMetricsConfig` (`010D` speed demand), `YandexNavParser` + `YandexLinkParser`, `DomainPass2/3` |
| `geo/` | 10 | 133 | 5 327 | EPSG:3857 Web Mercator round-trip, 3-way geodesic Vincenty, `GeoMathPropertyFuzzTest`, `AngleUnwrapper`/`BearingEmaFilter`, 3D-камера и SAT `MapFrustumCuller`, `TileAncestorMath`, `RouteGeometryMath` (антиподы/антимеридиан/exact-endpoint ULP), `SpeedAdaptiveZoom`, кинематический интегратор `TripComputer`, `GeoDomainPass2AdversarialTest`, `MapRenderingAndControlsPass2Test` |
| `integration/` | 6 | 76 | 3 899 | Сквозные многомодульные сценарии: холодный/тёплый старт, смена скинов, OBD+Trip+Speedo арбитраж, `MapTileAndRoutePipelineIntegrationTest`, `ObdManagerLifecycleTelemetryIntegrationTest`, сквозной пайплайн `.RouteShareAlias` → `YandexLinkParser` → `RouteRepository` → `RouteGeometryMath`, конкурентные стресс-тесты `PrefsStore` и `BackupCodec` |
| `obd/` | 7 | 136 | 6 078 | `ObdBleActorResilienceTest` (детерминированные и конкурентные тесты реального GATT-актора через `ObdActorRuntime`), `Elm327ProtocolPropertyFuzzTest`, `LV RESET` mid-cycle recovery, полный `0x00..0xFF` SAE J1979 BigDecimal прогон всех 11 Mode 01 PIDs, 1 200-case фаззер ELM327/KWP2000 + 1-байтовый BLE стрим, 200-цикловый demand-driven планировщик, `EngineThermalMonitor` |
| `service/` | 13 | 155 | 8 163 | `SafetyCoPilotRuntimeTest` (фоновое вождение >15 мин, Drive-Lock гистерезис, snooze/dismiss, chimes), `MediaNotificationListenerRuntimeTest` (BT takeover resume, API 26–27 `Icon` fail-closed, `cachedPkgContexts`), `ServiceSecurityAndComponentHardeningTest`, `ServicePass2/3`, `ServiceConcurrencyStressTest`, `SoftChimeAndBrightnessTest`, `RadioProtocol` + 500-шаговый фаззер `RadioController`, `AvrcpMediaParser`, `NavMediaHub`, `TelemetryHub`/`TelemetryService` |
| `ui/` | 8 | 134 | 4 653 | `UiZeroFboAndDeslopGuardrailTest` (0 FBO, Deslop `<= 800` LOC / `<= 15` dir, 0 `StateFlow.value` в `@Composable`, 6-кнопочный док, 0 raw emoji/`⚙`, `≥` copy), `CockpitViewportLayoutMathTest`, `UiContrastAndErgonomicsContractTest` (WCAG 2.1 AA+, `>= 44dp` hit-boxes, a11y), `360°×360°` Double WCAG 2.1 sRGB оракул `LacettiTheme`, `WidgetLayoutEngine`, `WidgetMetricFormatters`, `MapRouteOverlayRenderer` |
| **Итого JVM + Bench** | **74 + 3** | **1 042 + 211 (1 253)** | **48 614** | **1 042 pure-JVM теста (Debug + Release PASS, `0` `Thread.sleep`, `0` `@Ignore`, `0` Kotlin warnings; JaCoCo pure-JVM BRANCH `95.10%` `5450/5731`, LINE `97.68%`, INSTRUCTION `97.38%`; `80` `main` `.kt` `<= 800` LOC — макс. `798`, все папки `<= 15`; `lintRelease: 0 errors`) + 211 офлайн Pester 6.2.0 (`58` + `111` + `42`, `PSScriptAnalyzer 1.25.0: 0 Errors`, `0` non-`Write-Host` warnings, `0E/0W/0I` на тестах)** |

### 3.1. Итоги аудита и усиления надёжности (`v3.0.1` → `v3.0.4`)

- **Проход 1 (`v3.0.1`, 4 волны):** состязательный аудит домена, OBD, гео-карт, сервисов, data-IO, `tools/bench/` и zero-FBO OEM UI (`808` JVM + `169` Pester = `977` тестов).
- **Проход 2 (`v3.0.2`, глубокая закалка и полировка UI):** выделены `data/DataSecurityGuards.kt`, `service/RadioProtocol.kt`, унифицированы `CockpitIcons.kt`, усилены `build.ps1`/`tools/bench/*.ps1` (`891` JVM + `195` Pester = `1 086` тестов).
- **Проход 3 (`v3.0.3`, двойной аудит, `PERF-01..11`, Safety Co-Pilot и Saved Places):** 22 доменных/data-фикса, `SVC-1..11`, `BENCH-1..16`, `PERF-01..11`, схема бэкапа `v4` (`988` JVM + `207` Pester = `1 195` тестов).
- **Проход 4 (`v3.0.4`, 4 волны + Supreme Double Court `2/2 APPROVE`, `1 253` теста, JaCoCo `95.10%` BRANCH):**
  - **Безопасность Android 9 Pie и сборка:** allowlist `sqlite_master` для SQLite 3.22 + приватный `noBackupFilesDir/ext_mbtiles_stage` (`NOFOLLOW_LINKS`, `<= 512 MiB` + `StatFs`); fail-closed zero-arg `PublicOnlySslSocketFactory.createSocket()` + строгий `pinnedSet`; API 26–27 `Icon` fail-closed; несжатый `classes.dex` (`useLegacyPackaging = false`, `−2.67 MiB` `.vdex` RAM); Pie-гейтинг `TileRepository.reusePool` (`−1.28 MiB` PSS офлайн); WebP/PNG и `--verify-only` в `build_siberia_mbtiles.mjs`; CI `jacocoPureJvmBranchCheck` (`>= 95%`), узкий allowlist подписи и SHA-pinned Node-24 actions.
  - **Фоновый рантайм и UX кокпита:** процессорный `SafetyCoPilotRuntime` (работает в фоне под Я.Картами/ZLink), отключаемый неблокирующий **Drive-Lock** (`≥10 / <5 км/ч`, `hideEditControlsWhileDriving`, swap `Правка`↔`★ Места` в Teyes), 6-кнопочный `13.5sp` док, 3-кнопочный edit-док, чип `Виджеты` в `NightDrive`, долгое нажатие `★` → «Домой», `SavedPlacesOverlay` `48dp` IME box, `1°` RGB-круг, `>= 44dp` тач-зоны, векторный `CockpitIcon.COFFEE_CUP`, тёмный тост поверх `NightHighwayOverlay`, async `RouteRepository.clearRoute()`, восстановление ELM327 после `LV RESET`, `0` `Thread.sleep` в тестах (`1 042` JVM + `211` Pester = `1 253` теста).

## 4. Детерминированная сборка, ART-профили и гигиена APK (`app/build.gradle.kts`, `proguard-rules.pro`)

- **Детерминизм**: `vcsInfo { include = false }` и `dependenciesInfo { includeInApk = false; includeInBundle = false }`; релизный артефакт `v3.0.4` (`versionCode = 8`) верифицируется `apksigner` (V1+V2+V3, cert SHA-256 `cf18fdc6...01da`): **`15 675 800 Б` (`14.95 MiB`)**, SHA-256 `ac57f39750449ba4ab08036541f60efa12d5e02d6e4e11b8b6c79c6411b3db2c` (100% побитово воспроизводим).
- **Single-DEX Uncompressed Direct-mmap + ART Baseline Profile**:
  - Весь байткод укладывается в **единый несжатый `classes.dex` (`2 705 632 Б`, `Stored = true`, `packaging { dex { useLegacyPackaging = false } }`)** без `classes2.dex` (прямой `mmap` на Android 9 Pie экономит `~2.67 MiB` грязных страниц `.vdex`), `14` zip-записей и **`0` `.so` файлов** (`libandroidx.graphics.path.so` исключён с задачей `verifyReleaseNoGraphicsPathJni`, `0` Material3, `0` `Log.v|d|i`).
  - `app/src/main/baseline-prof.txt` маркирует **`47` Frame-1 `HSPL`** правил строго на холодном пути дефолтного `AmbientHorizonScreen` + `MapCanvasEngine` (вторичные скины, оверлеи и фоновые сервисы переведены в `HPL`), компилируясь с профилями Compose/Coroutines AAR в `assets/dexopt/baseline.prof` (**`4 108 Б`**) + `baseline.profm` (**`625 Б`**).
- **Гигиена, CI и безопасность сборки**: узкий allowlist задач подписи (`assembleRelease`/`bundleRelease`/`packageRelease`/`signReleaseBundle`/`validateSigningRelease`) для зелёного CI без секретов, `jacocoPureJvmBranchCheck` (`>= 95.0%` BRANCH, фактически **`95.10%` `5450/5731`**, LINE **`97.68%`**, INSTRUCTION **`97.38%`**), SHA-pinned Node-24 compatible GitHub Actions, R8 `-keep enum ...` для персистентных enum, `-assumenosideeffects` для `Log.v/d/i/isLoggable` и `EmojiCompat.isConfigured() return false`, `-convertchecknotnull`, `-Xno-receiver-assertions`, исключение `lifecycle-process` и `startup-runtime` (`ProfileInstaller.writeProfile()` отложенно после Frame 1), `distributionSha256Sum` в `gradle-wrapper.properties`.

## 5. Стендовый контур (`tools/bench/` и `docs/BENCH_AND_DEBLOAT.md`)

- 5 PowerShell 5.1+ скриптов ([`bench-common.ps1`](../tools/bench/bench-common.ps1), [`01-backup.ps1`](../tools/bench/01-backup.ps1), [`02-install-and-smoke.ps1`](../tools/bench/02-install-and-smoke.ps1), [`03-debloat.ps1`](../tools/bench/03-debloat.ps1), [`04-diag-and-hotfix.ps1`](../tools/bench/04-diag-and-hotfix.ps1)) + 3 офлайн-набора [`Bench.Tests.ps1`](../tools/bench/Bench.Tests.ps1), [`Bench.Interactions.Tests.ps1`](../tools/bench/Bench.Interactions.Tests.ps1) и [`Bench.Pass2.Tests.ps1`](../tools/bench/Bench.Pass2.Tests.ps1) (**211/211 Pester 6.2.0 PASS**: `58` + `111` + `42`, `0/9` AST-ошибок, `PSScriptAnalyzer 1.25.0`: `0` Errors, `0` non-`Write-Host` warnings, `0E/0W/0I` на тестовых наборах + `scripts/build_siberia_mbtiles.mjs` с поддержкой WebP/PNG, `--format webp|png` и `--verify-only`) обеспечивают защиту от случайного TCP/IPv6/mDNS автовыбора, проверку `Assert-Yt5760bDevice`, POSIX-экранирование ключей `settings`, обязательный **Gate-0 Smoke Test** с fail-closed `logcat` и проверкой `primary.prof`/`cur.prof` для `speed-profile`, обратимый деблоат (`24` Кат. A / `89` Deny-Guard, **`20` Pie-настроек** + опциональные `-ApplyBackgroundLockdown`, `-SwitchToAospIme`, `-OptimizeDailyApps`) и диагностику (`-Doctor`, `-Redact`). См. [docs/BENCH_AND_DEBLOAT.md](BENCH_AND_DEBLOAT.md).
