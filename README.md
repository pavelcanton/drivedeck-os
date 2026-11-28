# DriveDeck OS 3.0

**🇷🇺 Русский** | [🇬🇧 English](README.en.md)

[![Android CI](https://github.com/pavelcanton/drivedeck-os/actions/workflows/ci.yml/badge.svg)](https://github.com/pavelcanton/drivedeck-os/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/pavelcanton/drivedeck-os)](https://github.com/pavelcanton/drivedeck-os/releases/latest)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

Открытый универсальный автомобильный лаунчер для Android-магнитол (**Kotlin 2.0.21 + Jetpack Compose**, без WebView, без Leaflet и без Material3), спроектированный и проверенный на реальном железе **YT5760B (`AutoChips AC8259SV`, реальное ядро Android 9.0 Pie со спуфингом Android 10 / SDK 29, 3.0 GiB DRAM / `low_ram=true`, панель `1280×720 @ 60 Hz 160 dpi`, UI viewport `1280×720 @ 213 dpi`)** в референсном автомобиле **Chevrolet Lacetti (J200)**.

Для бесшовного обновления поверх существующих установок на ГУ сохранены `applicationId = "tools.hulauncher"`, ключ подписи и `SharedPreferences` (`lacetti_drive_os_v3`), а отображаемое название автомобиля на рабочем столе и в карточке ТО свободно задаётся пользователем (по умолчанию — нейтральное).

## Скриншоты (`1280×720 @ 213 dpi`, актуальная сборка `75907bd6`)

| Ambient Horizon (Ночь, 3D-карта + 160×90 Aurora) | Ambient Horizon (День + гибридный OBD-II и Погода) |
|---|---|
| ![Ambient Horizon Night](docs/images/home-ambient-night.png) | ![Ambient Horizon + Hybrid OBD-II](docs/images/home-ambient-obd-hybrid.png) |

| Teyes Cockpit (Ночь, левый рельс + FM-волна) | Night Drive (Ночь, живое FM 104.3 + Поездка) |
|---|---|
| ![Teyes Cockpit Night](docs/images/skin-teyes-cockpit.png) | ![Night Drive + Live FM](docs/images/skin-night-drive.png) |

| Режим «Ночная трасса» (`#000000` OLED) | Меню приложений 4×3 (App Drawer + Закрепление) |
|---|---|
| ![Night Highway OLED](docs/images/night-highway-oled.png) | ![App Drawer 4x3](docs/images/app-drawer.png) |

| Кастомайзер: 3 скина и двойной 360° RGB-круг | Настройка слотов и 4 пресетов OBD-II (15 метрик) |
|---|---|
| ![Customizer Dual 360 RGB Wheels](docs/images/customizer-rgb-wheels.png) | ![OBD-II Slot Picker](docs/images/picker-obd-slots.png) |

| Настройка 5 кнопок «Быстрый старт» | Название авто, ТО, точный одометр и ОСАГО |
|---|---|
| ![Quick Actions Picker](docs/images/picker-quick-actions.png) | ![Vehicle Name & Maintenance](docs/images/settings-vehicle-name.png) |

## Паспорт текущего релизного артефакта

| Параметр | Фактическое значение |
|---|---|
| Имя приложения | `DriveDeck OS` (нейтральное, готово к публикации на GitHub; название авто задаётся в настройках) |
| Артефакт | `DriveDeck-OS-v3.0.0-armeabi-v7a.apk` ([GitHub Releases](https://github.com/pavelcanton/drivedeck-os/releases/latest)) / локальный `out/launcher.apk` |
| Package ID | `tools.hulauncher` (прямое обновление поверх старых сборок без потери настроек и одометра) |
| Версия | `versionCode = 4`, `versionName = 3.0.0-compose` |
| SDK | `minSdk = 26`, `targetSdk = 28`, `compileSdk = 34` |
| Размер APK | **`14 130 027 байт` (`13.48 MiB`, `−29.0%` vs PNG-сборки `18.99 MiB`)**, из них **`12 943 360 байт` (`12.34 MiB`)** — встроенная WebP-база карт Сибири |
| SHA-256 APK | `75907bd626f1ab06a3ada7cecf2a94a0031799fe8508fa048dc6ab7534e782be` |
| DEX (Single-DEX) | Единый **`classes.dex` (`2 366 064 Б`, `15 018` методов, `2 848` классов)**, без `classes2.dex`; Material3 полностью удалён (`LacettiText` на `foundation.text.BasicText`); R8 + `isShrinkResources = true`, узкие `-keep enum` для всех 16 персистентных enum (`98/98` констант), **`0` вызовов `Log.v/d/i/isLoggable`**, R8 `-assumenosideeffects` для `Intrinsics` (`checkNotNullParameter`, `checkParameterIsNotNull`, `checkNotNullExpressionValue`, `checkExpressionValueIsNotNull`, `checkReturnedValueIsNotNull`) + `-convertchecknotnull` + `-Xno-param/call/receiver-assertions`, `composeCompiler` без source/trace metadata, `EmojiCompat` + `ProcessLifecycleInitializer` удалены (с сохранением `ProfileInstallerInitializer`), `WRITE_SETTINGS` добавлен для опциональной автояркости, `usesCleartextTraffic="false"` + `network_security_config.xml`, `taskAffinity=""`, исключены `DebugProbesKt.bin`, `kotlin/**`, `kotlin-tooling-metadata.json`, `META-INF/*.version`, `META-INF/version-control-info.textproto` (`vcsInfo.include = false`) и блок Play `SDKP` (`dependenciesInfo.includeInApk = false`) |
| ART Profiles | `assets/dexopt/baseline.prof` (`4 316 Б`, `271` исходное правило → `9 613` R8-развёрнутых, холодные оверлеи/сервисы понижены `HSPL → HPL`) + `assets/dexopt/baseline.profm` (`562 Б`) |
| ABI / Native `.so` | **Pure-DEX (`0` `.so` файлов)** — `libandroidx.graphics.path.so` полностью вырезан (`abiFilters = ["armeabi-v7a"]`) |
| Локали | `ru`, default (`en`) (`resourceConfigurations += listOf("ru", "en")`) |
| Подпись | v1/v2/v3 (`CN=Lacetti Drive Launcher`, SHA-256 сертификата `cf18fdc623588d040a1514fc50677ab29f8dfa3c7bb3629d38d2f77f744601da`), `apksigner verify --min-sdk-version 21` PASS, `zipalign` PASS; пароли подписи вынесены в gitignored `local.properties` / `-P` / env (`LACETTI_KS_PASS`, `LACETTI_KEY_PASS`) |
| Встроенная карта | `assets/map/siberia_base.mbtiles` — **`1 072` валидных WebP `q88` тайла** (`12 943 360 Б` / `12.34 MiB`, `−30.9%` vs PNG, `tile_count=1072`, `format=webp`), непрерывные **`z6–z16`** (вкл. 159 тайлов коридора `z11` и прямое покрытие центра Кемерово `55.354968, 86.087314` на всех `z6–z16`), 0 битых, 0 заглушек, `PRAGMA integrity_check = ok` |
| Тесты (JVM + Bench) | **15 наборов / 91 плотный pure-JVM hard-oracle JUnit тест PASS** (Debug + Release: 0 failures, 0 errors, 0 skipped, `0` `@Ignore`, `0` предупреждений компилятора, `lintRelease: 0 errors` — независимые оракулы Jean Meeus J2000.0 `52 560` эпох, 3-way geodesic Vincenty, полный `0x00..0xFF` SAE J1979 BigDecimal + 1 200-case ELM327 fuzzer, `360°×360°` WCAG 2.1 sRGB, 80-летний календарь Howard Hinnant, 65 536-цветный `RGB_565` `NightTileTinter`, ISO 15948 PNG & RFC 6386 WebP парсеры, live pure-JVM SQLite3 B-tree проверка `siberia_base.mbtiles`, 500-шаговый `RadioController` фаззер, 16 000-op стресс `TelemetryHub`, 10 000-символьный `YandexNavParser` ReDoS `< 50 ms` за **`7 ms`**) + **58 офлайн-тестов Pester 6.2.0 PASS** (`tools/bench/Bench.Tests.ps1`, 0 ADB, `PSScriptAnalyzer: 0 Errors`, `Bench.Tests.ps1: 0/0/0`) |
| Кодовая база | `66` файлов `main` (`25 571` строка, каждый файл `<= 773` строк — Deslop Please **6/6 APPROVE**, макс. `15/15` файлов/папка в `domain` и `test`, `0` циклов/`tangle`/`field-leak`/`shallow-module`, `0` `.clip()` FBO-масок, GSD 6-Pillar Automotive UI **24/24 APPROVE** в Day и Night, `360°×360°` cross-hue WCAG 2.1 AA `>= 4.50:1`) + `15` файлов `test` (`9 429` строк) + `6` файлов `tools/bench/*.ps1`, `0` предупреждений компилятора, полный `lintRelease`: **`0` errors** |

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
- **Усиление надёжности (10 реальных багов, выявленных независимыми hard-oracle тестами и исправленных)**:
  - `GeoMath`: строгий диапазон `[0.0, 360.0)` в `normalizeAngle360` для отрицательных субнормалов (`-Double.MIN_VALUE`, `-1e-15`, `-0.0`) и симметричный Y-clamp в `MapFrustumCuller` (`minTy <= maxTy`).
  - `SettingsBackupCodec` + `LacettiTheme`: lossless нормализация угла `Float`-оттенка без потери LSB при пересечении `512f` на экспорте/импорте (`326.1f`).
  - `AvrcpMediaParser`: защита `isFinite()` для `ACTION_AOSP_METACHANGED`/`PLAYSTATECHANGED` (исключает ложную паузу от `NaN`/`±Infinity`).
  - `Elm327Protocol`: строгие границы напряжения `ATRV` (отсев 3-значных `"114.2V"` и отрицательных `"-12.5V"`) и строгий hex-контроль в компактном режиме `ATS0` (запрет склейки битых `"4105ZZ82"`).
  - `TripComputer`: раздельное отслеживание последнего валидного фикса и дистанционного якоря — блокировка 1-с 5-км GPS-телепорта после 60 с стоянки и защита от отката часов на стоянке.
  - `LacettiTheme`: динамические солверы контраста `nightLegibleText`/`dayLegibleText`, гарантирующие WCAG 2.1 AA (`>= 4.50:1`) на всех `360°×360°` кросс-парах `CUSTOM_HUE` поверх `accentSoft@cardElevated` (подтверждено визуально на `60°/240°` и `240°/60°`).
  - `YandexNavParser`: лимит входа `512` симв., строго линейные O(n) посессивные regex (ускорение ReDoS **`12 994 ms → 7 ms`**, **1 856×**) и нормализация русских пробелов `\u00A0`/`\u2009`/`\u202F` и zero-width символов.
- **3 кураторских скина + 10 модульных виджетов + 4×3 App Drawer**: **Ambient Horizon**, **Teyes Cockpit** и **Night Drive** под `961.5 × 480.75dp` (`~414.75dp` net над 52dp EasyRemind), быстрая кнопка `☀ День / 🌙 Ночь`, свайп справа налево в меню приложений с арбитражем правого края `22dp` (`PointerEventPass.Initial`) против панорамирования 3D-карты, 360° RGB-круг акцента и текста.

## Паспорт референсного железа (YT5760B / Chevrolet Lacetti J200)

Подтверждено по сырым ADB-дампам и прошивке ГУ (подробнее в [docs/BENCH_AND_DEBLOAT.md](docs/BENCH_AND_DEBLOAT.md)):
- **Платформа / SoC**: `ZHANGXUN-YT5760B` (`AutoChips AC8259SV` / `ac8257`, 8× `armeabi-v7a` 32-bit).
- **ОС (Pie-спуфинг)**: настоящее ядро **Android 9.0 Pie** (`ro.build.id=PPR1.180610.011`, `vndk=28`, `PackageManager sdkVersion=28`, `Linux 4.9.117`), маскирующееся под `Android 10 / SDK 29`.
- **Память (RAM и Flash)**: реальные **3.0 GiB DRAM** (`~2.76 GiB` доступно системе, `ro.config.low_ram=true`, `heapgrowthlimit=128m`, ZRAM) и **64 GB eMMC** (`~58.2 GiB`).
- **Экран**: физическая матрица **`1280×720 @ 60 Hz, 160 dpi`** (`wm size 2000×1200` — OEM-спуфинг), рабочий UI viewport лаунчера `1280×720 @ 213 dpi` (`961.5 × 480.75dp`), нижний навбар `com.bumblebee.remindeasy`.
- **Модули**: SIM 4G, беспроводной `ZLink`, штатные `GalaRadio` (`com.acloud.stub.extradio`, `NXP6856`), `BTSuite` (`com.autochips.bluetooth`) и `MtkBluetooth` (`com.android.bluetooth`).

## Сборка, стенд и установка

### Сборка с автоопределением JDK 17 и прогоном всех 91 hard-oracle JVM тестов
```powershell
powershell -ExecutionPolicy Bypass -File .\build.ps1
```
Офлайн-тесты стендовых PowerShell-скриптов (Pester 6.2.0, 0 ADB):
```powershell
powershell -ExecutionPolicy Bypass -Command "Import-Module Pester -MinimumVersion 5.0 -Force; Invoke-Pester .\tools\bench\Bench.Tests.ps1 -Output Detailed"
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

- **Проверено локально, JADX/SAST и на эмуляторе `1280×720 @ 213 dpi` (UNANIMOUS APPROVE, сборка `75907bd6...82be`)**:
  - **Тесты, Lint, SAST и JADX**:
    - `.\gradlew.bat testDebugUnitTest testReleaseUnitTest lintRelease --no-daemon --console=plain`: **15 наборов / 91 плотный hard-oracle pure-JVM тест PASS** в Debug и Release (`0` failures/errors/skipped, `0` `@Ignore`), **`0`** предупреждений компилятора, `lintRelease`: **`0` errors**; `YandexNavParserTest` ReDoS на 10 000 симв. ускорен с **`12 994 ms` до `7 ms`** (`< 50 ms`).
    - `Invoke-Pester .\tools\bench\Bench.Tests.ps1`: **58/58 PASS** (Pester 6.2.0, 0 ADB); `PSScriptAnalyzer 1.25.0`: **`0` Errors** во всех 6 скриптах (`Bench.Tests.ps1`: `0/0/0`).
    - **Deslop Please `6/6 APPROVE` & GSD Automotive UI `24/24 APPROVE`**: `66` файлов `main` (`25 571` LOC, макс. `773` LOC `<= 800`), `15/15` `domain/`, `15/15` `test/` (`9 429` LOC), `PrefsStore` `7/7`, `0` циклов, `0` `.clip()`/`Modifier.shadow`/Material3/`Log.v|d|i|isLoggable`.
    - **JADX 1.5.7 + DEX релизного APK**: **`14 130 027` Б (`13.48 MiB`, `−29.0%` vs `18.99 MiB`)**, SHA-256 `75907bd626f1ab06a3ada7cecf2a94a0031799fe8508fa048dc6ab7534e782be`, `apksigner verify` v1+v2+v3 PASS (`cf18fdc6...601da`), единый `classes.dex` (`2 366 064` Б / `15 018` методов / `2 848` классов), `baseline.prof` `4 316` Б / `baseline.profm` `562` Б, **`0` `.so` (pure-DEX)**, `0` `ProcessLifecycleInitializer`/`EmojiCompatInitializer` (при сохранённом `ProfileInstallerInitializer`), `4/4` компонентов манифеста и **`16/16` персистентных enum (`98/98` констант + `values()` + `valueOf()`)** полностью сохранены.
  - **Замеры До / После на эмуляторе `1280×720 @ 213 dpi` (`0` ошибок `logcat`, `0` `IllegalArgumentException` WebP/`inBitmap`, Day/Night WebP и cross-hue `60°/240°` / `240°/60°` WCAG AA без артефактов)**:
    | Метрика | До оптимизации | Текущая сборка (`75907bd6`) | Эффект |
    |---|---:|---:|---:|
    | **Размер релизного APK (`out/launcher.apk`)** | `19.91 MB` (`19 909 364 Б`) | **`13.48 MiB`** (`14 130 027 Б`) | **`−29.0%` (`−5.78 MB`)** |
    | **Офлайн-карта `siberia_base.mbtiles` (`1 072` тайла)** | `18.73 MB` PNG (`18 726 912 Б`) | **`12.34 MiB`** WebP `q88` (`12 943 360 Б`) | **`−30.9%` (`−5.78 MB`)** |
    | **Первый запуск (`pm clear` + MBTiles)** | `1 620 ms` (v3.0 PNG: `738 ms`) | **`528 ms`** | **`−67.4%` (`−28.5%` vs `738 ms`)** |
    | **Холодный старт (медиана `TotalTime`)** | `860 ms` | **`545–551 ms`** | **`−36%`** |
    | **Settled Idle `TOTAL PSS` / Потоки** | `49.6 MiB` / `35` | **`36.7–61.9 MiB` (профиль)** / **`25`** | **Zero-FBO, `−28.6%` потоков** |
    | **Рендер `gfxinfo` (`p50/p90` GPU + `Layers Total`)** | CPU `p95` `48 ms`, GPU `p95` `13 ms` | **CPU `p50/p90` `6/9 ms`, GPU `p99` `3 ms`, `Layers Total = 0.00 KB`** | **Zero FBO (`numLayers = 0`)** |
- **Подтверждено вживую на реальном ГУ YT5760B (Chevrolet Lacetti J200 — PASS)**:
  - Предвыездной прогон (91 скриншот, все 22 безопасных приложения, 3 скина, E2E Android AppWidget, 0-Hz фоновый `AnimatedRadioBars`, двусторонняя синхронизация `GalaRadio` warm/cold, холодный `adb reboot` прямо в `HOME`, PSS `33.68 MiB`, `0` `Scratch RenderTarget`, `0` Missed Vsync) + подтверждённая работа на живом автомобиле (OBD BLE `80°C / 14.6V` по KWP2000, `22/31` спутников GNSS, 3D-карта `Z17 Кэш SD`, `+2° Пасмурно ❄ Гололёд`, FM `⏮`/`⏭`).
- **Остаётся проверить в движении на автомобиле**:
  - Обновить APK `75907bd6...82be` с USB-флешки и проверить в реальной поездке: чистоту офлайн-карт WebP `q88` на экране ГУ, отсутствие самозапуска FM после заднего хода `backcar.out` (с защёлкнутым `oemRadioPotentiallyAlive` + сбросом `boot_xyapkstart=0` через `03-debloat.ps1 -Mode ApplySafe -ApplySafeSettings`), переключение слотов `ObdGaugesWidget`, источник скорости `OBD → авто GPS` в тоннеле и экспорт/импорт `backup.json` v3.

Подробности: [Стенд и деблоат (docs/BENCH_AND_DEBLOAT.md)](docs/BENCH_AND_DEBLOAT.md) • [Архитектура (docs/ARCHITECTURE.md)](docs/ARCHITECTURE.md) • [Руководство пользователя (docs/USER_GUIDE.md)](docs/USER_GUIDE.md) • [Скрипты стенда (tools/bench/)](tools/bench/).

## Лицензия и атрибуция данных

- Код распространяется по лицензии **[MIT](LICENSE)**.
- Картографические тайлы: © [OpenStreetMap](https://www.openstreetmap.org/copyright) contributors (ODbL).
- Прогноз погоды: [Open-Meteo](https://open-meteo.com/) (CC BY 4.0).
