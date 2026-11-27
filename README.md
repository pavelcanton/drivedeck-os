# DriveDeck OS 3.0

**🇷🇺 Русский** | [🇬🇧 English](README.en.md)

[![Android CI](https://github.com/pavelcanton/drivedeck-os/actions/workflows/ci.yml/badge.svg)](https://github.com/pavelcanton/drivedeck-os/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/pavelcanton/drivedeck-os)](https://github.com/pavelcanton/drivedeck-os/releases/latest)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

Открытый универсальный автомобильный лаунчер для Android-магнитол (**Kotlin 2.0.21 + Jetpack Compose**, без WebView, без Leaflet и без Material3), спроектированный и проверенный на реальном железе **YT5760B (`AutoChips AC8259SV`, реальное ядро Android 9.0 Pie со спуфингом Android 10 / SDK 29, 3.0 GiB DRAM / `low_ram=true`, панель `1280×720 @ 60 Hz 160 dpi`, UI viewport `1280×720 @ 213 dpi`)** в референсном автомобиле **Chevrolet Lacetti (J200)**.

Для бесшовного обновления поверх существующих установок на ГУ сохранены `applicationId = "tools.hulauncher"`, ключ подписи и `SharedPreferences` (`lacetti_drive_os_v3`), а отображаемое название автомобиля на рабочем столе и в карточке ТО свободно задаётся пользователем (по умолчанию — нейтральное).

## Скриншоты (`1280×720 @ 213 dpi`)

| Главный экран (Ambient Horizon + гибридный OBD-II) | Настройка слотов и пресетов OBD-II |
|---|---|
| ![Ambient Horizon + Hybrid OBD-II](docs/images/home-ambient-obd-hybrid.png) | ![OBD-II Slot Picker](docs/images/picker-obd-slots.png) |

| Редактируемое название авто и карточка ТО | Настройка 5 кнопок «Быстрый старт» |
|---|---|
| ![Vehicle Name & Maintenance](docs/images/settings-vehicle-name.png) | ![Quick Actions Picker](docs/images/picker-quick-actions.png) |

## Паспорт текущего релизного артефакта

| Параметр | Фактическое значение |
|---|---|
| Имя приложения | `DriveDeck OS` (нейтральное, готово к публикации на GitHub; название авто задаётся в настройках) |
| Артефакт | `out/launcher.apk` |
| Package ID | `tools.hulauncher` (прямое обновление поверх старых сборок без потери настроек и одометра) |
| Версия | `versionCode = 4`, `versionName = 3.0.0-compose` |
| SDK | `minSdk = 26`, `targetSdk = 28`, `compileSdk = 34` |
| Размер APK | `19 935 456 байт` (`19.01 MiB`), из них `18 726 912 байт` (`17.86 MiB`) — встроенная база карт Сибири |
| SHA-256 APK | `400f011026fb0ca0389bd32e74a33654dbab86dfc5dc52c477a6f51e5b84520c` |
| DEX (Single-DEX) | Единый **`classes.dex` (`2 362 184 Б`, `14 996` методов, `2 836` классов)**, без `classes2.dex`; Material3 полностью удалён (`LacettiText` на `foundation.text.BasicText`); R8 + `isShrinkResources = true`, сохранены только персистентные enum (вкл. 8 enum слотов виджетов), **`0` вызовов `Log.v/d/i/isLoggable`**, R8 `-assumenosideeffects` для `Intrinsics.checkNotNullParameter`, `EmojiCompatInitializer`, `BLUETOOTH_ADMIN` и `ACCESS_BACKGROUND_LOCATION` удалены, `WRITE_SETTINGS` добавлен для опциональной автояркости (с безопасным фоллбэком на яркость окна), `usesCleartextTraffic="false"` + `network_security_config.xml`, `taskAffinity=""`, исключены `DebugProbesKt.bin`, `kotlin/**`, `kotlin-tooling-metadata.json`, `META-INF/*.version`, `META-INF/version-control-info.textproto` (`vcsInfo.include = false`) и шифрованный блок Play `SDKP` (`dependenciesInfo.includeInApk = false`) |
| ART Profiles | `assets/dexopt/baseline.prof` (`4 299 Б`) + `assets/dexopt/baseline.profm` (`556 Б`) |
| ABI | Только **`armeabi-v7a`** (`7 252 Б`) под 32-битный userspace AC8259; `arm64-v8a`/`x86`/`x86_64` вырезаны |
| Локали | `ru`, default (`en`) (`resourceConfigurations += listOf("ru", "en")`) |
| Подпись | v1/v2/v3 (`CN=Lacetti Drive Launcher`, SHA-256 сертификата `cf18fdc623588d040a1514fc50677ab29f8dfa3c7bb3629d38d2f77f744601da`), `apksigner verify --min-sdk-version 21` PASS, `zipalign` PASS; пароли подписи вынесены в gitignored `local.properties` / `-P` / env (`LACETTI_KS_PASS`, `LACETTI_KEY_PASS`) |
| Встроенная карта | `assets/map/siberia_base.mbtiles` — **1 072 валидных PNG-тайла** (`17.86 MiB`), непрерывные **`z6–z16`** (вкл. 159 тайлов коридора `z11` и прямое покрытие центра Кемерово `55.354968, 86.087314` на всех `z6–z16`), 0 битых, 0 заглушек, `PRAGMA integrity_check = ok` |
| JVM JUnit-тесты | **15 наборов / 275 тестов PASS** (Debug + Release: 0 failures, 0 errors, 0 skipped), проверяют реальные Kotlin-классы |
| Кодовая база | `66` файлов `main` (`24 917` строк, каждый файл `<= 760` строк — Deslop Please **6/6 APPROVE**, макс. `15/15` файлов/папка в `domain` и `test`, `0` циклов/`tangle`/`field-leak`/`shallow-module`, `0` `.clip()` FBO-масок, GSD 6-Pillar Automotive UI **24/24 APPROVE** в Day и Night, 360° WCAG AA `>= 4.51:1`) + `15` файлов `test` (`11 266` строк) + `5` стендовых скриптов `tools/bench/*.ps1`, `0` предупреждений компилятора, полный `lintRelease`: **`0` errors** (8 базовых платформенных предупреждений Android 9) |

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
- **Нативный 3D-движок карт на Compose `Canvas` + `android.graphics.Camera`** — полный отказ от `WebView` и Leaflet (экономия ~35–45 МБ RAM на `low_ram=true`): 3D-наклон `44°` и 2D, непрерывный Course-Up через `0°/360°`, draw-phase чтение `State<Float>`, inverse-matrix SAT frustum culling (`<= 32` тайла на `1280×720 @ 213 dpi`), автозум по скорости с гистерезисом `3.5 с`, IO-пре-тонирование ночных тайлов 64K `RGB_565` LUT (`NightTileTinter`) под `TilePaletteGate` (`paletteLock`), `MbtilesReader` с `@Volatile closed`-защитой под `rwLock.write`, 5 уровней загрузки тайлов (внешний `/sdcard` MBTiles → кэш диска `256 МБ` с `.nomedia` и неразрушающим скрытием `MediaStore` → встроенный `siberia_base.mbtiles` `1 072` тайла `z6–z16` → 4G OSM `Semaphore(2)` + `OsmTileBackoffGate` + PNG IHDR `<= 1024 px` → GPU-кроп предка до 12 уровней).
- **Производительность Compose, эргономика и WCAG AA под `low_ram=true` / `armeabi-v7a` / PowerVR GE8320**:
  - **Полное устранение FBO-сталла (`0` `Scratch RenderTarget`) и 0-Hz фон**: `0` вызовов `.clip(RoundedCornerShape / CircleShape)`, `0` `Modifier.shadow`, `0` Material3; 10 листовых гейтов `LocalDashboardActive` + `HybridTelemetrySlice` (изоляция рекомпозиций виджетов от 1–3 Гц OBD-потока); `AnimatedRadioBars` привязан к `repeatOnLifecycle(STARTED)` + `LocalDashboardActive`; часы и День/Ночь синхронизируются по системным broadcast-ам `ACTION_TIME_TICK`/`TIME_CHANGED`/`TIMEZONE_CHANGED`/`SCREEN_ON`; записи `PrefsStore` выполняются на выделенном потоке `LacettiPrefsIO`; `AuroraBackdrop` (`320×180 RGB_565`) + `window.setBackgroundDrawable(null)`; единый `classes.dex` + ART `baseline.prof`.
  - **Автомобильная эргономика и надёжность запуска**: 360° контраст WCAG AA `>= 4.51:1` на всём цветовом круге (Day и Night), тач-таргеты `>= 42dp`, тёмная клавиатура `adjustPan` IME, прямой запуск выбранных сторонних приложений (2GIS, Spotify, VK, Torque) с сохранением хуков `GalaRadio`/`Car Scanner` и пошаговая актуальность индикатора гололёда (`isOfflineIceCacheFresh` по целым минутам).
- **Подтверждённая интеграция с прошивкой YT5760B (`GalaRadio`, `BTSuite`, `MtkBluetooth`, CAN/ILL)**:
  - Ресиверы уровня процесса в `LacettiApp`: `RadioController` (FGS-first `startForegroundService`, 4 редактируемых пресета + 28 станций Кемерово `KemerovoFmDirectory` + до 16 своих подписей, безопасные `rev`/`frd` + 450 мс фоллбэк), `NavMediaHub` + ациклический `AvrcpMediaParser` (AutoChips AVRCP с 60 с TTL, фильтр AOSP `"Not Provided"`/`"<unknown>"`, предскруглённые обложки `96×96`), `DayNightController` (4-уровневый арбитр `MANUAL → CAN_BUS → SOLAR → CLOCK` + change-only `ContentObserver` для `Headlamp` / `Lamplet_state` / `theme_mode`), опциональная автояркость `ScreenBrightnessController`, расширенное ТО (`Масло` + умные OBD-моточасы, `ГРМ`, `Свечи`, `Тормозная`, `ОСАГО` с `NumericKeypadOverlay`), зимний термомонитор (`EngineThermalMonitor` + тост прогрева `50°C` + `SoftChimePlayer` + глобальный `EngineAlertBanner`), `NightHighwayOverlay`, пороги спидометра (`78/108/128/Выкл`), индикатор `❄ Гололёд` и однократный автостарт (`2.5 с`).
- **3 кураторских скина + 10 модульных виджетов + 4×3 App Drawer**: **Ambient Horizon**, **Teyes Cockpit** и **Night Drive** под `961.5 × 480.75dp` (`~414.75dp` net над 52dp EasyRemind), быстрая кнопка `☀ День / 🌙 Ночь`, свайп справа налево в меню приложений с арбитражем правого края `22dp` (`PointerEventPass.Initial`) против панорамирования 3D-карты, 360° RGB-круг акцента и текста.

## Паспорт референсного железа (YT5760B / Chevrolet Lacetti J200)

Подтверждено по сырым ADB-дампам и прошивке ГУ (подробнее в [docs/BENCH_AND_DEBLOAT.md](docs/BENCH_AND_DEBLOAT.md)):
- **Платформа / SoC**: `ZHANGXUN-YT5760B` (`AutoChips AC8259SV` / `ac8257`, 8× `armeabi-v7a` 32-bit).
- **ОС (Pie-спуфинг)**: настоящее ядро **Android 9.0 Pie** (`ro.build.id=PPR1.180610.011`, `vndk=28`, `PackageManager sdkVersion=28`, `Linux 4.9.117`), маскирующееся под `Android 10 / SDK 29`.
- **Память (RAM и Flash)**: реальные **3.0 GiB DRAM** (`~2.76 GiB` доступно системе, `ro.config.low_ram=true`, `heapgrowthlimit=128m`, ZRAM) и **64 GB eMMC** (`~58.2 GiB`).
- **Экран**: физическая матрица **`1280×720 @ 60 Hz, 160 dpi`** (`wm size 2000×1200` — OEM-спуфинг), рабочий UI viewport лаунчера `1280×720 @ 213 dpi` (`961.5 × 480.75dp`), нижний навбар `com.bumblebee.remindeasy`.
- **Модули**: SIM 4G, беспроводной `ZLink`, штатные `GalaRadio` (`com.acloud.stub.extradio`, `NXP6856`), `BTSuite` (`com.autochips.bluetooth`) и `MtkBluetooth` (`com.android.bluetooth`).

## Сборка, стенд и установка

### Сборка с автоопределением JDK 17 и прогоном всех 275 тестов
```powershell
powershell -ExecutionPolicy Bypass -File .\build.ps1
```
Пересборка офлайн-базы карт `siberia_base.mbtiles` (требует Node 24+ с `node:sqlite`):
```powershell
powershell -ExecutionPolicy Bypass -File .\build.ps1 -RebuildTiles
```
> **Настройка подписи:** учётные данные `LACETTI_KS_PASS` / `LACETTI_KEY_PASS` считываются из gitignored `local.properties`, параметров Gradle `-P` или переменных окружения (без захардкоженных секретов в репозитории).

### Безопасная заливка на стенде, Gate-0 и обратимый деблоат (`tools/bench/`)
Полная инструкция, матрица 143/143 пакетов и откат описаны в **[docs/BENCH_AND_DEBLOAT.md](docs/BENCH_AND_DEBLOAT.md)**:
```powershell
# 1. Полный пре-бэкап + выгрузка framework.jar / libRadioInterface.so / OEM APK
powershell -ExecutionPolicy Bypass -File .\tools\bench\01-backup.ps1 -PullRomBinaries

# 2. Установка APK + обязательный Gate-0 Smoke Test (БЕЗ смены HOME)
powershell -ExecutionPolicy Bypass -File .\tools\bench\02-install-and-smoke.ps1

# 3. После визуальной проверки gate0.png — переключить HOME + ART speed-profile
powershell -ExecutionPolicy Bypass -File .\tools\bench\02-install-and-smoke.ps1 -SetDefaultHome

# 4. Предпросмотр и обратимый деблоат строго 24 пакетов Кат. A + безопасные settings
powershell -ExecutionPolicy Bypass -File .\tools\bench\03-debloat.ps1 -Mode Preview
powershell -ExecutionPolicy Bypass -File .\tools\bench\03-debloat.ps1 -Mode ApplySafe -ApplySafeSettings

# 5. Диагностика, 3x замер холодного старта и проба GalaRadio FGS
powershell -ExecutionPolicy Bypass -File .\tools\bench\04-diag-and-hotfix.ps1 -Tag post-debloat -ColdStartBench -RadioProbe
```

## Статус верификации и живые замеры на YT5760B

- **Проверено локально и на эмуляторе `1280×720 @ 213 dpi` (UNANIMOUS PASS, сборка `400f0110...520c`)**:
  - **Gate 1 (JVM-тесты + Lint + Статический аудит + UI/GPU аудит)**:
    - `.\gradlew.bat testDebugUnitTest testReleaseUnitTest lintRelease --no-daemon --console=plain`: **15 наборов / 275 тестов PASS** в Debug и Release (`0` failures, `0` errors, `0` skipped), **`0`** предупреждений компилятора, `lintRelease`: **`0` errors** (`8` базовых платформенных предупреждений Android 9).
    - **Deslop Please `6/6 APPROVE`**: `66` файлов `main` (`24 917` LOC, макс. `CommonChrome.kt` = `760` LOC `<= 800`), `15` файлов `test` (`11 266` LOC), все папки `<= 15` (`domain/` `15/15`, `test/` `15/15`), `0` циклов пакетов, `0` file-level tangles, `0` field leaks, все фасады `<= 7` публичных методов, `6/6` PowerShell AST PASS (`build.ps1` + 5 `tools/bench/*.ps1`).
    - **GSD 6-Pillar Automotive UI `24/24 APPROVE`**: `0` `.clip()` / FBO-масок, `0` `Modifier.shadow`, `0` Material3, 360° контраст WCAG AA `>= 4.51:1` в Day и Night, `>= 42dp` тач-таргеты, адаптивные узкие/широкие карточки без клиппинга.
  - **Gate 2 (Релизный APK + Подпись + Профили + Эмулятор 18/18 PNG)**:
    - `build.ps1`: `out/launcher.apk` (`19 935 456` Б / `19.01 MiB`, SHA-256 `400f011026fb0ca0389bd32e74a33654dbab86dfc5dc52c477a6f51e5b84520c`), `apksigner verify` PASS (v1/v2/v3, cert `cf18fdc6...601da`), `aapt2`: `application-label: 'DriveDeck OS'`, единый `classes.dex` (`2 362 184` Б, `14 996` методов, `2 836` классов, `0` Material3, `0` `Log.v|d|i`), `baseline.prof` (`4 299` Б) + `baseline.profm` (`556` Б), только `armeabi-v7a` (`7 252` Б), `siberia_base.mbtiles` (`18 726 912` Б) нетронут.
    - **Эмулятор `1280×720 @ 213 dpi` (18/18 скриншотов PASS, `0` ошибок `logcat`)**: холодный старт `868 ms`, `gfxinfo` `p50=6 ms` (GPU `p50/p90/p95 = 1/2/3 ms`), **`Layers Total: 0.00 KB (numLayers = 0)`**, PSS `134 735 KB`; проверены ярлык `DriveDeck OS`, нейтральное приветствие `Хорошей дороги`, смена имени авто + тёмная `adjustPan` IME, вкладка `Виджеты`, `WidgetSlotPickerOverlay` (`OBD-II` / `Быстрый старт` / `Спидометр`), свайп меню справа налево, скины `Ambient Horizon`, `Teyes Cockpit` и `Night Drive` в Day/Night и 360° WCAG-контраст.
- **Подтверждено вживую на реальном ГУ YT5760B (Chevrolet Lacetti J200 — PASS)**:
  - Предвыездной прогон (91 скриншот, все 22 безопасных приложения, 3 скина, E2E Android AppWidget, 0-Hz фоновый `AnimatedRadioBars`, двусторонняя синхронизация `GalaRadio` warm/cold, холодный `adb reboot` прямо в `HOME`, PSS `33.68 MiB`, `0` `Scratch RenderTarget`, `0` Missed Vsync) + подтверждённая работа на живом автомобиле (OBD BLE `80°C / 14.6V` по KWP2000, `22/31` спутников GNSS, 3D-карта `Z17 Кэш SD`, `+2° Пасмурно ❄ Гололёд`, FM `⏮`/`⏭`).
- **Остаётся проверить в движении на автомобиле**:
  - Обновить APK `400f0110...520c` с USB-флешки и проверить в реальной поездке: переключение слотов `ObdGaugesWidget` (`Драйв` / `Диагностика` / `Пробег и ТО` с PID `010D`/`0111`/`0104`/`010B`/`010E`/`0106`/`0131` и `Нет в ЭБУ` при неподдерживаемых PID), источник скорости `OBD → авто GPS` в тоннеле, настраиваемые 3 ячейки «Поездки» + 5 слотов «Быстрого старта», ввод собственного названия авто и экспорт/импорт `backup.json` v3.

Подробности: [Стенд и деблоат (docs/BENCH_AND_DEBLOAT.md)](docs/BENCH_AND_DEBLOAT.md) • [Архитектура (docs/ARCHITECTURE.md)](docs/ARCHITECTURE.md) • [Руководство пользователя (docs/USER_GUIDE.md)](docs/USER_GUIDE.md) • [Скрипты стенда (tools/bench/)](tools/bench/).

## Лицензия и атрибуция данных

- Код распространяется по лицензии **[MIT](LICENSE)**.
- Картографические тайлы: © [OpenStreetMap](https://www.openstreetmap.org/copyright) contributors (ODbL).
- Прогноз погоды: [Open-Meteo](https://open-meteo.com/) (CC BY 4.0).
