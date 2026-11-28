# DriveDeck OS 3.0

**🇷🇺 Русский** | [🇬🇧 English](README.en.md)

[![Android CI](https://github.com/pavelcanton/drivedeck-os/actions/workflows/ci.yml/badge.svg)](https://github.com/pavelcanton/drivedeck-os/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/pavelcanton/drivedeck-os)](https://github.com/pavelcanton/drivedeck-os/releases/latest)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

Открытый универсальный автомобильный лаунчер для Android-магнитол (**Kotlin 2.0.21 + Jetpack Compose**, без WebView, без Leaflet и без Material3), спроектированный и проверенный на реальном железе **YT5760B (`AutoChips AC8259SV`, реальное ядро Android 9.0 Pie со спуфингом Android 10 / SDK 29, 3.0 GiB DRAM / `low_ram=true`, панель `1280×720 @ 60 Hz 160 dpi`, UI viewport `1280×720 @ 213 dpi`)** в референсном автомобиле **Chevrolet Lacetti (J200)**.

Для бесшовного обновления поверх существующих установок на ГУ сохранены `applicationId = "tools.hulauncher"`, ключ подписи и `SharedPreferences` (`lacetti_drive_os_v3`), а отображаемое название автомобиля на рабочем столе и в карточке ТО свободно задаётся пользователем (по умолчанию — нейтральное).

## Скриншоты (`1280×720 @ 213 dpi`, актуальная сборка `930d7542`)

| Ambient Horizon (Ночь, 3D-карта + 160×90 Aurora) | Гибридная 3D-миникарта маршрута Яндекс Карт (`.RouteShareAlias`) |
|---|---|
| ![Ambient Horizon Night](docs/images/home-ambient-night.png) | ![Hybrid Yandex 3D Route Overlay](docs/images/route-yandex-3d.png) |

| Ambient Horizon (День + гибридный OBD-II и Погода) | Teyes Cockpit (Ночь, левый рельс + FM-волна) |
|---|---|
| ![Ambient Horizon + Hybrid OBD-II](docs/images/home-ambient-obd-hybrid.png) | ![Teyes Cockpit Night](docs/images/skin-teyes-cockpit.png) |

| Night Drive (Ночь, живое FM + Поездка и Медиа) | Режим «Ночная трасса» (`#000000` OLED) |
|---|---|
| ![Night Drive + Live FM](docs/images/skin-night-drive.png) | ![Night Highway OLED](docs/images/night-highway-oled.png) |

| Меню приложений 4×3 (App Drawer + Закрепление) | Кастомайзер: 3 скина и двойной 360° RGB-круг |
|---|---|
| ![App Drawer 4x3](docs/images/app-drawer.png) | ![Customizer Dual 360 RGB Wheels](docs/images/customizer-rgb-wheels.png) |

| Настройка слотов и 4 пресетов OBD-II (15 метрик) | Настройка 5 кнопок «Быстрый старт» |
|---|---|
| ![OBD-II Slot Picker](docs/images/picker-obd-slots.png) | ![Quick Actions Picker](docs/images/picker-quick-actions.png) |

| Название авто, ТО, точный одометр и ОСАГО |
|---|
| ![Vehicle Name & Maintenance](docs/images/settings-vehicle-name.png) |

## Паспорт текущего релизного артефакта

| Параметр | Фактическое значение |
|---|---|
| Имя приложения | `DriveDeck OS` (нейтральное, готово к публикации на GitHub; название авто задаётся в настройках) |
| Артефакт | `DriveDeck-OS-v3.0.0-armeabi-v7a.apk` ([GitHub Releases](https://github.com/pavelcanton/drivedeck-os/releases/latest)) / локальный `out/launcher.apk` |
| Package ID | `tools.hulauncher` (прямое обновление поверх старых сборок без потери настроек и одометра) |
| Версия | `versionCode = 4`, `versionName = 3.0.0-compose` |
| SDK | `minSdk = 26`, `targetSdk = 28`, `compileSdk = 34` |
| Размер APK | **`14 206 739 байт` (`13.55 MiB`, `−28.6%` vs PNG-сборки `18.99 MiB`)**, из них **`12 943 360 байт` (`12.34 MiB`)** — встроенная WebP-база карт Сибири |
| SHA-256 APK | `930d754227cd760ad54a877d28ec6accbe419695177c0f84792ea037194beb9d` |
| DEX (Single-DEX) | Единый **`classes.dex` (`2 508 004 Б` raw / `1 235 886 Б` zip, `15 497` методов, `2 939` классов)**, `14` zip-записей, без `classes2.dex`; Material3 полностью удалён (`LacettiText` на `foundation.text.BasicText`); R8 + `isShrinkResources = true`, узкие `-keep enum` для всех 16 персистентных enum (`98/98` констант), **`0` вызовов `Log.v/d/i/isLoggable`**, R8 `-assumenosideeffects` для `Intrinsics` (`checkNotNullParameter`, `checkParameterIsNotNull`, `checkNotNullExpressionValue`, `checkExpressionValueIsNotNull`, `checkReturnedValueIsNotNull`) + `-convertchecknotnull` + `-Xno-param/call/receiver-assertions`, `composeCompiler` без source/trace metadata, `EmojiCompat` + `ProcessLifecycleInitializer` удалены (с сохранением `ProfileInstallerInitializer`), `.RouteShareAlias` (`ACTION_SEND` `text/plain` + `ACTION_VIEW` `geo:`, без `https`), `WRITE_SETTINGS` добавлен для опциональной автояркости, `usesCleartextTraffic="false"` + `network_security_config.xml`, `taskAffinity=""`, исключены `DebugProbesKt.bin`, `kotlin/**`, `kotlin-tooling-metadata.json`, `META-INF/*.version`, `META-INF/version-control-info.textproto` (`vcsInfo.include = false`) и блок Play `SDKP` (`dependenciesInfo.includeInApk = false`) |
| ART Profiles | `assets/dexopt/baseline.prof` (`4 645 Б`, `271` исходное правило, холодные оверлеи/сервисы понижены `HSPL → HPL`) + `assets/dexopt/baseline.profm` (`586 Б`) |
| ABI / Native `.so` | **Pure-DEX (`0` `.so` файлов)** — `libandroidx.graphics.path.so` полностью вырезан (`abiFilters = ["armeabi-v7a"]`) |
| Локали | `ru`, default (`en`) (`resourceConfigurations += listOf("ru", "en")`) |
| Подпись | v1/v2/v3 (`CN=Lacetti Drive Launcher`, SHA-256 сертификата `cf18fdc623588d040a1514fc50677ab29f8dfa3c7bb3629d38d2f77f744601da`), `apksigner verify --min-sdk-version 21` PASS, `zipalign` PASS; пароли подписи вынесены в gitignored `local.properties` / `-P` / env (`LACETTI_KS_PASS`, `LACETTI_KEY_PASS`) |
| Встроенная карта | `assets/map/siberia_base.mbtiles` — **`1 072` валидных WebP `q88` тайла** (`12 943 360 Б` / `12.34 MiB`, `−30.9%` vs PNG, `tile_count=1072`, `format=webp`), непрерывные **`z6–z16`** (вкл. 159 тайлов коридора `z11` и прямое покрытие центра Кемерово `55.354968, 86.087314` на всех `z6–z16`), 0 битых, 0 заглушек, `PRAGMA integrity_check = ok` |
| Тесты (JVM + Bench) | **977 автоматических тестов PASS (100%)**: **51 набор в 7 подпакетах / 808 pure-JVM JUnit тестов PASS** (Debug `808/808` + Release `808/808`: 0 failures, 0 errors, 0 skipped, `0` `@Ignore`, **`0` предупреждений компилятора**, **`lintRelease: 0 errors`**, `0` `StateFlowValueCalledInComposition` — независимые оракулы Jean Meeus J2000.0 `52 560` эпох, 3-way geodesic Vincenty, полный `0x00..0xFF` SAE J1979 BigDecimal + 1 200-case ELM327 fuzzer + `ObdBleActorResilienceTest`, SSRF IPv4/IPv6/NAT64/Teredo и symlink hardening `DataSecurityHardeningTest`, `ServiceSecurityAndComponentHardeningTest`, `SoftChimeAndBrightnessTest`, `360°×360°` WCAG 2.1 sRGB + `UiContrastAndErgonomicsContractTest`, `CockpitViewportLayoutMathTest`, `UiZeroFboAndDeslopGuardrailTest`, 80-летний календарь Howard Hinnant, 65 536-цветный `RGB_565` `NightTileTinter`, ISO 15948 PNG & RFC 6386 WebP парсеры, live pure-JVM SQLite3 B-tree проверка `siberia_base.mbtiles`, 500-шаговый `RadioController` фаззер, 16 000-op стресс `TelemetryHub`, гибридный роутинг `YandexLinkParser`/`RouteGeometryMath`/`RouteRepository`, `YandexNavParserTest` ReDoS `< 50 ms` за **`2 ms` Release** + `YandexNavInteractionsTest` `< 50 ms`) + **169 офлайн-тестов Pester 6.2.0 PASS** (`58` `Bench.Tests.ps1` + `111` `Bench.Interactions.Tests.ps1`, 0 ADB, `0/7` AST-ошибок, `PSScriptAnalyzer: 0 Errors` во всех 7 скриптах, `0E/0W/0I` на обоих тестовых наборах) |
| Кодовая база | `72` файла `main` (`31 555` строк, все `<= 800` строк: макс. `RadioController.kt` `790`, `ObdBleManager.kt` `783` — **Deslop Please 6/6 APPROVE**, каждая папка `<= 15`: `domain=15` с `0` `android.*`, `ui/components=15`, `data=13`, `ui/screens=11`, `service=11`, `PrefsStore` `7/7`, `0` циклов/`tangle`/`field-leak`/`shallow-module`, `0` `.clip()`/`Modifier.shadow`/FBO-масок, живой `1280×720` AVD `dumpsys gfxinfo`: **`Layers Total = 0.00 KB (numLayers = 0)`**, **Wave 3 OEM UI Council 2/2 APPROVE**, `360°×360°` cross-hue WCAG 2.1 AA+ `>= 4.50:1`) + `51` файл `test` в `7` подпакетах (`32 682` строк, `0` в корне `test/`) + `7` файлов `tools/bench/*.ps1`, `0` предупреждений компилятора, полный `lintRelease`: **`0` errors** |

## Ключевые возможности и оптимизации версии 3.0

- **Настраиваемый бортовой компьютер OBD-II + опрос KWP2000 строго по требованию (`WidgetMetricsConfig` + `Elm327Protocol` + `ObdBleManager` + `ObdGaugesWidget`, ВЫКЛ по умолчанию)**:
  - Однопоточный BLE GATT-актор (`connectGatt(..., handler = null)` + синхронный `copyOf()` на Binder-потоке против гонки `mValue` в Android 9 Pie) без LE-сканирования и без помех для `BTSuite`.
  - **15 назначаемых метрик** для **4 слотов** виджета «Приборы OBD-II» и **2 слотов** живой OBD-ленты в «Поездке»: **12 метрик OBD-II** (11 Mode 01 PIDs: `0105` ОЖ, `010C` обороты RPM, `010D` скорость OBD, `010F` впуск IAT, `0104` нагрузка ДВС, `0111` дроссель TPS, `010B` давление ДАД/MAP, `010E` УОЗ, `0106` коррекция топлива STFT, `0131` пробег OBD после сброса DTC, `0101` Check Engine MIL/DTC + `ATRV` напряжение АКБ) и **3 гибридных GPS/ТО-метрики** (`Одометр GPS`, `До замены масла`, `Пробег поездки` — отображаются в реальном времени даже при выключенном/отключённом OBD).
  - **4 пресета в одно касание**: `Стандарт` (`ОЖ / АКБ / Обороты / Впуск`), `Драйв` (`Скорость OBD / Обороты / Дроссель / Нагрузка`), `Диагностика` (`ОЖ / ДАД / УОЗ / STFT`), `Пробег и ТО` (`Пробег OBD / Одометр / До ТО / ОЖ`).
  - **Demand-driven KWP2000-планировщик**: базовые `[ATRV, 0105]` всегда опрашиваются первыми (строго `[ATRV, 0105]` до захвата KWP2000 в режиме ACC); после захвата ЭБУ опрашиваются только реально активные на текущем скине PIDs — быстрый пул ограничен `<= 3` PID за цикл (с round-robin при переполнении и ускоренным интервалом `1.0 с` при активной скорости/дросселе вместо базовых `3.0 с`), медленный пул — строго `<= 1` piggyback за цикл (`010F`, `0101`, `0106`, `0131`). При 2 пропусках значение очищается, при 3 пропусках неподдерживаемый PID мягко отключается на сессию с индикацией `Н/Д` (`Нет в ЭБУ`) без сброса KWP2000 и без переподключения GATT.
- **Гибкая настройка слотов во всех 5 ключевых виджетах через единый zero-FBO `WidgetSlotPickerOverlay`**:
  - Единый автомобильный пикер (3 точки входа: кнопка `⚙` / долгое нажатие прямо на виджете, кнопка **`⚙ Слоты`** в режиме правки `✎ Виджеты`, кнопка **`⚙`** во вкладке **⊞ Виджеты (S/M/L)**) с умным обменом слотов (smart-swap) и сбросом каждого виджета:
    1. **Приборы OBD-II (`ObdGaugesWidget`)**: 4 слота из 15 метрик + 4 пресета.
    2. **Поездка / OBD (`TripComputerWidget`)**: 3 настраиваемые ячейки режима «Поездка» из 11 метрик (`Пробег`, `В пути`, `Ср/Макс`, `Одометр`, `До ТО`, `Моточасы`, `ОЖ`, `АКБ`, `Обороты`, `Скорость OBD`, `Пробег OBD`) + 2 настраиваемых слота живой OBD-ленты.
    3. **Спидометр (`SpeedometerWidget`)**: выбор источника скорости (**`GPS (GNSS)`** или **`OBD → авто GPS`** с автоматическим переходом на GPS при отключении адаптера и работой OBD-скорости в тоннелях — также поддерживается в `NightHighwayOverlay`) + 7 нижних под-метрик (`Спутники GNSS`, `ОЖ и АКБ`, `Обороты RPM`, `Пробег поездки`, `До ТО`, `Время в пути`, `Пробег OBD`).
    4. **Быстрый старт (`QuickActionsWidget`)**: 5 настраиваемых кнопок из 12 реальных действий лаунчера (`ZLink`, `Я.Карты`, `Я.Музыка`, `BT Audio`, `Радио FM`, `Car Scanner`, `DSP`, `Настройки ГУ`, `Ночная трасса`, `День/Ночь`, `Все приложения`, `Обновить погоду`).
    5. **Погода (`WeatherWidget`)**: 3 режима детализации (`Мин/Макс и Ветер`, `Ощущается и Влажность`, `Давление мм рт.ст. и Ветер`) с получением влажности и атмосферного давления из Open-Meteo.
- **Редактируемое название автомобиля (`vehicleName`) и JSON-бэкап v3**:
  - Во вкладке **⚙ Система и Карты** доступно поле «Название авто» (до `24` символов, санитизация управляющих символов, сохранение по «Применить» / `✕` сброс в нейтральный вид), которое мгновенно обновляет приветствие в шапке (`Доброе утро • <Авто>` / нейтральное `Хорошей дороги`), строку в `Night Drive` и заголовок карточки ТО (`ТО <Авто>...` / `ТО авто...`).
  - **Атомарный JSON-бэкап v3 (`SettingsBackupCodec`, обратная совместимость `v1..v3`)**: сохраняет и восстанавливает `/sdcard/hulauncher/backup.json` (`FileChannel.open(..., NOFOLLOW_LINKS)` + `force(true)`, `.bak`-откат, лимит `64 КБ`, защита восстановления долгим нажатием `1 с`), включая `vehicleName` и все `widgetPrefs` (старые бэкапы v1/v2 импортируются чисто с дефолтами), а при импорте `PrefsStore` разделяет запись на синхронные реактивные ключи и строго FIFO-очередь накопительного одометра/моточасов на `LacettiPrefsIO`.
- **Нативный 3D-движок карт на Compose `Canvas` + `android.graphics.Camera` + WebP офлайн-база (−29% APK)**:
  - Полный отказ от `WebView` и Leaflet (экономия ~35–45 МБ RAM на `low_ram=true`): 3D-наклон `44°` и 2D, непрерывный Course-Up через `0°/360°` на `Animatable` с 0 рекомпозициями в движении, статические Skia `Path` (`beamPath`/`chevronPath`, 0 сбросов на кадр), inverse-matrix SAT frustum culling (`<= 32` тайла на `1280×720 @ 213 dpi`), автозум по скорости с гистерезисом `3.5 с`, IO-пре-тонирование ночных тайлов (`NightTileTinter`: 64K `RGB_565` LUT + 768 Б `ARGB_8888` LUT + ограниченный 3-слотовый пул буферов, очищаемый по `onTrimMemory()`) под `TilePaletteGate`.
  - **Синхронизация стартовой палитры Day/Night и изоляция сети**: `LacettiApp` считывает начальное состояние фар до создания `TileRepository(initialNight = ...)`, а `NativeMapView` применяет `setNightMode` через защищённый `SideEffect` до отрисовки Frame 1 — полностью устранён двойной декод тайлов при дневном холодном старте; выделенный ленивый `networkFetchDispatcher = Dispatchers.IO.limitedParallelism(2)` гарантирует, что медленный 4G никогда не блокирует локальное декодирование MBTiles; `TileValidation` строго проверяет заголовки `RIFF/WEBP` (`VP8`/`VP8L`/`VP8X`, `<= 512 px`) и `PNG` (`<= 1024 px`) с защитой от OOM-бомб (`<= 1 MiB`), а `MbtilesReader` блокирует `VIRTUAL TABLE` и симлинки (`NOFOLLOW_LINKS`).
- **Производительность Compose, холодный старт, PSS и WCAG AA под `low_ram=true` / `armeabi-v7a` / PowerVR GE8320**:
  - **Полное устранение FBO-сталла (`0` `Scratch RenderTarget`) и оптимизация холодного старта/PSS**: `0` `.clip()`, `0` `Modifier.shadow`, `0` Material3; отложенная регистрация 6 ROM-ресиверов/observer-ов по `IdleHandler` (+500 мс фоллбэк) и защита `MainActivity.isFirstResume` от двойных pre-Frame-1 IPC; `AuroraBackdrop` (`160×90 RGB_565`, 4× быстрее на Frame 1); кэш `TextStyle` в `LacettiText`; узкие `distinctUntilChanged` срезы для OBD/тайлов и удаление `DashboardState.installedApps`; `limitedParallelism(2)` для иконок и ленивые сервисы/экзекьюторы (`PrefsStore`, `NavMediaHub`); чистый single-DEX (`0` `.so`) + расширенный startup-профиль `baseline.prof` (`271` правило Frame 1).
  - **Автомобильная эргономика и надёжность запуска**: `360°×360°` cross-hue контраст WCAG 2.1 AA `>= 4.50:1` для всех пар `(accentHue, textHue)` на карточках и `accentSoft`-пилюлях (Day и Night), тач-таргеты `>= 42dp`, тёмная клавиатура `adjustPan` IME, прямой запуск выбранных сторонних приложений (2GIS, Spotify, VK, Torque) с сохранением хуков `GalaRadio`/`Car Scanner` и пошаговая актуальность индикатора гололёда (`isOfflineIceCacheFresh` по целым минутам).
- **Подтверждённая интеграция с прошивкой YT5760B (`GalaRadio`, `BTSuite`, `MtkBluetooth`, CAN/ILL) и защита от гонок FM-радио**:
  - `RadioController`: FGS-first `startForegroundService(isplay=1)` при включении; защёлкнутый флаг `oemRadioPotentiallyAlive` (подтверждено по манифесту `GalaRadio.apk`: `0` статических `<receiver>`, поэтому пакетный teardown — `0`-cost no-op при мёртвом сервисе) закрывает гонку зомби-процесса при `ACTION_SET_AUDIO_TO_GPS` и холодном старте с OEM-флагом `boot_xyapkstart=1`; при **Mute** или перехвате аудиофокуса Я.Музыкой/BT/ZLink (включая rising-edge из fallback-уведомлений и legacy AOSP в `NavMediaHub` строго вне `stateLock`) чисто завершает `RadioService`/`QtActivity` пакетными `MAINUI_UPDATE` (`KillAppSync` / `?com.acloud.stub.extradio?`) + `xy.fmradio.quit`, а при быстром Mute→Play/Tune/Seek откладывает старт на `350 мс` (со снятием устаревшего `ACTION_SET_AUDIO_TO_GPS` в окне `400 мс`).
  - Также: пакетный `xy.update.freq`, 4 редактируемых пресета + 28 станций Кемерово + до 16 подписей, безопасные `rev`/`frd` + 450 мс фоллбэк, ациклический `AvrcpMediaParser`, `DayNightController`, опциональная автояркость, расширенное ТО (`Масло`/`ГРМ`/`Свечи`/`Тормозная`/`ОСАГО`), зимний термомонитор + `EngineAlertBanner`, `NightHighwayOverlay`, пороги спидометра и однократный автостарт (`2.5 с`).
- **Гибридная миникарта маршрута Яндекс Карт (Live TBT HUD + 2-тапный «Поделиться → На миникарту»)**:
  - **Автоматический живой TBT HUD** (`MediaNotificationListener` + `YandexNavParser` + `NavHudBanner`): отображает `48×48` растровую иконку манёвра, оставшиеся км/мин и расчётное время прибытия (ETA) с безопасным fallback-разбором `RemoteViews`.
  - **Отрисовка маршрута поверх 2D/3D-миникарты в 2 касания**: выберите **«Поделиться → На миникарту»** в Яндекс Картах (`ACTION_SEND` `text/plain`) или откройте `geo:`-точку — неинвазивный `activity-alias` **`.RouteShareAlias`** (без перехвата `https://`) передаёт цель в `YandexLinkParser` + `RouteGeometryMath` + `RouteRepository` (дорожный маршрут по 4G через OSRM или мгновенный офлайн-фоллбэк по дуге большого круга great-circle), zero-FBO рендерер `MapRouteOverlayRenderer` рисует светящуюся пунктирную полилинию маршрута прямо в 2D/3D-проекции, а компактная панель (`2.0 км • 2 мин | Офлайн Маршрут | Я.Карты ↗ | ✕`) позволяет вернуться в Яндекс Карты в 1 касание.
- **4-волновое состязательное усиление безопасности, надёжности и OEM-полировка UI (977 тестов PASS)**:
  - **Волна 1 (Домен / OBD / Гео-карты):** состязательные гарды `YandexLinkParser`/`YandexNavParser` (ReDoS `2 ms` Release, отсев портов/path-traversal), антиподные/антимеридианные и IEEE-754 ULP гарды `GeoMath`/`RouteGeometryMath`, `MapFrustumCuller`, `SpeedAdaptiveZoom` и `TripComputer`, 1 200-case фаззер ELM327/KWP2000 и детерминированные актор-тесты `ObdBleManager` (`ObdBleActorResilienceTest`).
  - **Волна 2 (Сервисы / Data-IO / Bench-PS):** `DataNetSecurity` с исчерпывающим SSRF-фильтром (IPv4/IPv6/CGNAT/ULA/IPv4-mapped/NAT64/6to4/Teredo + жёсткие лимиты редиректов/ответа), защита `TileDiskCache`/`MbtilesStorage`/`SettingsBackupCodec` от симлинков (`NOFOLLOW_LINKS`), >1 MiB payload и `.tmp`, защита `MainActivity.extractSanitizedRouteShareText` от враждебных `BadParcelableException` и history-флага, многопоточные тесты `SoftChimePlayer`/`ScreenBrightnessController`/`RadioController`/`NavMediaHub`, и 26 новых interaction-тестов `tools/bench/*.ps1` (10 нормализованных IPv4/IPv6/octal/hex/mDNS вариантов, NUL-byte guard, атомарный `Save-Utf8File`, проверка PNG `IHDR`/`IEND`, StrictMode, отказ подменённых rollback-манифестов, гарантированный `RadioProbe` teardown в `finally`).
  - **Волна 3 (Automotive UI/UX Council `2/2 APPROVE`, 0 FBO):** кэшированные зеркальные градиенты/контуры `GlassCard` и `accentSheenBrush`, табличные цифры `tabularNums = true` (`fontFeatureSettings = "tnum"`) по всем приборам и часам, единый zero-FBO векторный пакет иконок `CockpitIcons.kt` вместо разношёрстных растровых эмодзи, цифровой кластер `SpeedometerWidget` (9 крупных + 8 малых делений, янтарная метка лимита, бейдж `≤108`), `NightHighwayOverlay` с акцентом скорости (`102sp` vs `66sp` часов), обновлённый `AppDrawerOverlay` (`58dp` tonal-контейнеры и `56×48dp` стрелки), перебалансированный `NightDriveScreen` + `RadioCardWidget` + 4 неподрезанные строки в `WidgetSlotPickerOverlay`, усиленный контраст WCAG 2.1 AA+ (вкл. Day `danger` `#C62828` / `warning` `#92400E`), `46–48dp` тач-таргеты, **0** чтений `StateFlow.value` внутри `@Composable`, исправленный реальный RPM в OBD-срезах и 3 автоматических UI-контрактных набора (`UiZeroFboAndDeslopGuardrailTest`, `CockpitViewportLayoutMathTest`, `UiContrastAndErgonomicsContractTest`).
- **3 кураторских скина + 10 модульных виджетов + 4×3 App Drawer**: **Ambient Horizon**, **Teyes Cockpit** и **Night Drive** под `961.5 × 480.75dp` (`~414.75dp` net над 52dp EasyRemind), быстрая кнопка `☀ День / 🌙 Ночь`, свайп справа налево в меню приложений с арбитражем правого края `22dp` (`PointerEventPass.Initial`) против панорамирования 3D-карты, 360° RGB-круг акцента и текста.

## Паспорт референсного железа (YT5760B / Chevrolet Lacetti J200)

Подтверждено по сырым ADB-дампам и прошивке ГУ (подробнее в [docs/BENCH_AND_DEBLOAT.md](docs/BENCH_AND_DEBLOAT.md)):
- **Платформа / SoC**: `ZHANGXUN-YT5760B` (`AutoChips AC8259SV` / `ac8257`, 8× `armeabi-v7a` 32-bit).
- **ОС (Pie-спуфинг)**: настоящее ядро **Android 9.0 Pie** (`ro.build.id=PPR1.180610.011`, `vndk=28`, `PackageManager sdkVersion=28`, `Linux 4.9.117`), маскирующееся под `Android 10 / SDK 29`.
- **Память (RAM и Flash)**: реальные **3.0 GiB DRAM** (`~2.76 GiB` доступно системе, `ro.config.low_ram=true`, `heapgrowthlimit=128m`, ZRAM) и **64 GB eMMC** (`~58.2 GiB`).
- **Экран**: физическая матрица **`1280×720 @ 60 Hz, 160 dpi`** (`wm size 2000×1200` — OEM-спуфинг), рабочий UI viewport лаунчера `1280×720 @ 213 dpi` (`961.5 × 480.75dp`), нижний навбар `com.bumblebee.remindeasy`.
- **Модули**: SIM 4G, беспроводной `ZLink`, штатные `GalaRadio` (`com.acloud.stub.extradio`, `NXP6856`), `BTSuite` (`com.autochips.bluetooth`) и `MtkBluetooth` (`com.android.bluetooth`).

## Сборка, стенд и установка

### Сборка с автоопределением JDK 17 и прогоном всех 808 pure-JVM тестов
```powershell
powershell -ExecutionPolicy Bypass -File .\build.ps1
```
Офлайн-тесты стендовых PowerShell-скриптов (169 тестов Pester 6.2.0, 0 ADB):
```powershell
powershell -ExecutionPolicy Bypass -Command "Import-Module Pester -MinimumVersion 5.0 -Force; Invoke-Pester .\tools\bench -Output Detailed"
```
Пересборка офлайн-базы карт `siberia_base.mbtiles` (требует Node 24+ с `node:sqlite`):
```powershell
powershell -ExecutionPolicy Bypass -File .\build.ps1 -RebuildTiles
```
> **Настройка подписи:** учётные данные `LACETTI_KS_PASS` / `LACETTI_KEY_PASS` считываются из gitignored `local.properties`, параметров Gradle `-P` или переменных окружения (без захардкоженных секретов в репозитории).

### Безопасная заливка на стенде, Gate-0 и обратимый деблоат (`tools/bench/`)
Полная инструкция, матрица 145 пакетов, 19 Pie-настроек, опциональные обратимые твики и потолок non-root описаны в **[docs/BENCH_AND_DEBLOAT.md](docs/BENCH_AND_DEBLOAT.md)**:
```powershell
# 1. Полный пре-бэкап + выгрузка framework.jar / libRadioInterface.so / OEM APK (вкл. QuickBootManager, GalaRadio, BTSuite, EasyRemind)
powershell -ExecutionPolicy Bypass -File .\tools\bench\01-backup.ps1 -PullRomBinaries

# 2. Установка APK + обязательный Gate-0 Smoke Test (БЕЗ смены HOME; ART speed-profile и восстановление verifier выполняются автоматически)
powershell -ExecutionPolicy Bypass -File .\tools\bench\02-install-and-smoke.ps1

# 3. После визуальной проверки gate0.png — переключить HOME + ART speed-profile
powershell -ExecutionPolicy Bypass -File .\tools\bench\02-install-and-smoke.ps1 -SetDefaultHome

# 4. Предпросмотр и обратимый деблоат 24 пакетов Кат. A + 19 Pie-настроек + опциональные обратимые твики
powershell -ExecutionPolicy Bypass -File .\tools\bench\03-debloat.ps1 -Mode Preview
powershell -ExecutionPolicy Bypass -File .\tools\bench\03-debloat.ps1 -Mode ApplySafe -ApplySafeSettings -ApplyBackgroundLockdown
# Дополнительно (100% обратимы через -Mode Rollback): -SwitchToAospIme -OptimizeDailyApps

# 5. Диагностика, 3x замер холодного старта и проба GalaRadio FGS (с чистым teardown)
powershell -ExecutionPolicy Bypass -File .\tools\bench\04-diag-and-hotfix.ps1 -Tag post-debloat -ColdStartBench -RadioProbe
```

## Статус верификации и замеры До / После

- **Финальный QA Gate 6/6 PASS — локально, JADX/SAST и на эмуляторе `1280×720 @ 213 dpi` (сборка `930d7542...9d`)**:
  - **Тесты, Lint, SAST и JADX (977/977 PASS)**:
    - `.\gradlew.bat testDebugUnitTest testReleaseUnitTest lintRelease --no-daemon --console=plain`: **51 набор в 7 подпакетах / 808 pure-JVM тестов PASS** в Debug (`808/808`) и Release (`808/808`) (`0` failures/errors/skipped, `0` `@Ignore`), **`0`** предупреждений компилятора, `lintRelease`: **`0` errors**, **`0` `StateFlowValueCalledInComposition`**; `YandexNavParserTest` ReDoS на 10 000 симв. **`2 ms` Release** (`< 50 ms`) + `YandexNavInteractionsTest` `< 50 ms`.
    - `Invoke-Pester .\tools\bench`: **169/169 PASS** (`58` `Bench.Tests.ps1` + `111` `Bench.Interactions.Tests.ps1`, Pester 6.2.0, 0 ADB); `0/7` AST-ошибок; `PSScriptAnalyzer`: **`0` Errors** во всех 7 скриптах (`0E/0W/0I` на обоих тестовых наборах).
    - **Deslop Please `6/6 APPROVE` & Wave 3 OEM UI Council `2/2 APPROVE`**: `72` файла `main` (`31 555` LOC, все `<= 800`: макс. `RadioController.kt` `790`, `ObdBleManager.kt` `783`), каждая папка `<= 15` (`domain/` `15/15` с `0` `android.*`, `ui/components/` `15/15`, `data/` `13/15`, `ui/screens/` `11/15`, `service/` `11/15`, `ui/map/` `3/15`), `51` файл `test` в `7` подпакетах (`32 682` LOC, `0` в корне `test/`, макс. `9/15`), `PrefsStore` `7/7`, `0` циклов, `0` `.clip()`/`Modifier.shadow`/Material3/`Log.v|d|i|isLoggable`.
    - **JADX 1.5.7 + DEX релизного APK**: **`14 206 739` Б (`13.55 MiB`, `−28.6%` vs `18.99 MiB`)**, `14` zip-записей, SHA-256 `930d754227cd760ad54a877d28ec6accbe419695177c0f84792ea037194beb9d`, `apksigner verify --min-sdk-version 21` v1+v2+v3 PASS (`cf18fdc6...601da`), единый `classes.dex` (`2 508 004` Б raw / `1 235 886` Б zip / `15 497` методов / `2 939` классов), `baseline.prof` `4 645` Б / `baseline.profm` `586` Б, **`0` `.so` (pure-DEX)**, `0` `ProcessLifecycleInitializer`/`EmojiCompatInitializer` (при сохранённом `ProfileInstallerInitializer`), `4/4` компонента манифеста + `.RouteShareAlias` (`ACTION_SEND` `text/plain` + `ACTION_VIEW` `geo:`, без `https`), **`16/16` персистентных enum (`98/98` констант)**, `lacetti_drive_os_v3`, `siberia_base.mbtiles`, **`0` PII/MAC/LAN-IP утечек**.
  - **Замеры До / После и визуальная QA на эмуляторе `1280×720 @ 213 dpi` (`0` ошибок `logcat`, `0` крашей, живой `.RouteShareAlias` 3D-оверлей маршрута + Wave 3 OEM UI `Layers Total = 0.00 KB`)**:
    | Метрика | До оптимизации | Текущая сборка (`930d7542`) | Эффект |
    |---|---:|---:|---:|
    | **Размер релизного APK (`out/launcher.apk`)** | `19.91 MB` (`19 909 364 Б`) | **`13.55 MiB`** (`14 206 739 Б`) | **`−28.6%` (`−5.70 MB`)** |
    | **Офлайн-карта `siberia_base.mbtiles` (`1 072` тайла)** | `18.73 MB` PNG (`18 726 912 Б`) | **`12.34 MiB`** WebP `q88` (`12 943 360 Б`) | **`−30.9%` (`−5.78 MB`)** |
    | **Первый запуск (`pm clear` + MBTiles)** | `1 620 ms` (v3.0 PNG: `738 ms`) | **`528 ms`** | **`−67.4%` (`−28.5%` vs `738 ms`)** |
    | **Холодный старт (медиана `TotalTime`)** | `860 ms` | **`545–551 ms`** | **`−36%`** |
    | **Settled Idle `TOTAL PSS` / Потоки** | `49.6 MiB` / `35` | **`36.7–61.9 MiB` (профиль)** / **`25`** | **Zero-FBO, `−28.6%` потоков** |
    | **Рендер `gfxinfo` (`p50/p90` GPU + `Layers Total`)** | CPU `p95` `48 ms`, GPU `p95` `13 ms` | **CPU `p50` `8 ms`, GPU `p50/p90` `2/3 ms`, `Layers Total = 0.00 KB`** | **Zero FBO (`numLayers = 0`)** |
- **Подтверждено вживую на реальном ГУ YT5760B (Chevrolet Lacetti J200 — PASS)**:
  - Предвыездной прогон (91 скриншот, все 22 безопасных приложения, 3 скина, E2E Android AppWidget, 0-Hz фоновый `AnimatedRadioBars`, двусторонняя синхронизация `GalaRadio` warm/cold, холодный `adb reboot` прямо в `HOME`, PSS `33.68 MiB`, `0` `Scratch RenderTarget`, `0` Missed Vsync) + подтверждённая работа на живом автомобиле (OBD BLE `80°C / 14.6V` по KWP2000, `22/31` спутников GNSS, 3D-карта `Z17 Кэш SD`, `+2° Пасмурно ❄ Гололёд`, FM `⏮`/`⏭`).
- **Остаётся проверить в движении на автомобиле**:
  - Обновить APK `930d7542...9d` с USB-флешки и проверить в реальной поездке: обновлённый Wave 3 OEM UI (векторные иконки, цифровой кластер спидометра, табличные цифры), гибридную миникарту маршрута («Поделиться → На миникарту» по 4G OSRM и в офлайне + live TBT HUD с `48×48` иконками манёвра), чистоту офлайн-карт WebP `q88` на экране ГУ, отсутствие самозапуска FM после заднего хода `backcar.out` (вкл. `seekUp`/`seekDown` на Mute + сброс `boot_xyapkstart=0`), переключение слотов `ObdGaugesWidget`, источник скорости `OBD → авто GPS` в тоннеле и экспорт/импорт `backup.json` v3.

Подробности: [Стенд и деблоат (docs/BENCH_AND_DEBLOAT.md)](docs/BENCH_AND_DEBLOAT.md) • [Архитектура (docs/ARCHITECTURE.md)](docs/ARCHITECTURE.md) • [Руководство пользователя (docs/USER_GUIDE.md)](docs/USER_GUIDE.md) • [Скрипты стенда (tools/bench/)](tools/bench/).

## Лицензия и атрибуция данных

- Код распространяется по лицензии **[MIT](LICENSE)**.
- Картографические тайлы: © [OpenStreetMap](https://www.openstreetmap.org/copyright) contributors (ODbL).
- Прогноз погоды: [Open-Meteo](https://open-meteo.com/) (CC BY 4.0).
