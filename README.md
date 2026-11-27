# DriveDeck OS 3.0

**🇷🇺 Русский** | [🇬🇧 English](README.en.md)

[![Android CI](https://github.com/pavelcanton/drivedeck-os/actions/workflows/ci.yml/badge.svg)](https://github.com/pavelcanton/drivedeck-os/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/pavelcanton/drivedeck-os)](https://github.com/pavelcanton/drivedeck-os/releases/latest)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

Открытый универсальный автомобильный лаунчер для Android-магнитол (**Kotlin 2.0.21 + Jetpack Compose**, без WebView, без Leaflet и без Material3), спроектированный и проверенный на реальном железе **YT5760B (`AutoChips AC8259SV`, реальное ядро Android 9.0 Pie со спуфингом Android 10 / SDK 29, 3.0 GiB DRAM / `low_ram=true`, панель `1280×720 @ 60 Hz 160 dpi`, UI viewport `1280×720 @ 213 dpi`)** в референсном автомобиле **Chevrolet Lacetti (J200)**.

Для бесшовного обновления поверх существующих установок на ГУ сохранены `applicationId = "tools.hulauncher"`, ключ подписи и `SharedPreferences` (`lacetti_drive_os_v3`), а отображаемое название автомобиля на рабочем столе и в карточке ТО свободно задаётся пользователем (по умолчанию — нейтральное).

## Скриншоты (`1280×720 @ 213 dpi`, актуальная сборка `3c67574a`)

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
| Артефакт | `out/launcher.apk` |
| Package ID | `tools.hulauncher` (прямое обновление поверх старых сборок без потери настроек и одометра) |
| Версия | `versionCode = 4`, `versionName = 3.0.0-compose` |
| SDK | `minSdk = 26`, `targetSdk = 28`, `compileSdk = 34` |
| Размер APK | `19 909 364 байт` (`18.99 MiB`), из них `18 726 912 байт` (`17.86 MiB`) — встроенная база карт Сибири |
| SHA-256 APK | `3c67574ac3c05c7eb031f047730d53c65a87be913eb76f1f36ba1115fc12540b` |
| DEX (Single-DEX) | Единый **`classes.dex` (`2 359 304 Б`, `14 996` методов, `2 845` классов)**, без `classes2.dex`; Material3 полностью удалён (`LacettiText` на `foundation.text.BasicText`); R8 + `isShrinkResources = true`, узкие `-keep enum` для всех 16 персистентных enum, **`0` вызовов `Log.v/d/i/isLoggable`**, R8 `-assumenosideeffects` для `Intrinsics` (`checkNotNullParameter`, `checkParameterIsNotNull`, `checkNotNullExpressionValue`, `checkExpressionValueIsNotNull`, `checkReturnedValueIsNotNull`) + `-convertchecknotnull` + `-Xno-param/call/receiver-assertions`, `composeCompiler` без source/trace metadata, `EmojiCompat` + `ProcessLifecycleInitializer` удалены (с сохранением `ProfileInstallerInitializer`), `WRITE_SETTINGS` добавлен для опциональной автояркости, `usesCleartextTraffic="false"` + `network_security_config.xml`, `taskAffinity=""`, исключены `DebugProbesKt.bin`, `kotlin/**`, `kotlin-tooling-metadata.json`, `META-INF/*.version`, `META-INF/version-control-info.textproto` (`vcsInfo.include = false`) и блок Play `SDKP` (`dependenciesInfo.includeInApk = false`) |
| ART Profiles | `assets/dexopt/baseline.prof` (`4 341 Б`, холодные оверлеи/сервисы понижены `HSPL → HPL`) + `assets/dexopt/baseline.profm` (`576 Б`) |
| ABI / Native `.so` | **Pure-DEX (`0` `.so` файлов)** — `libandroidx.graphics.path.so` полностью вырезан (`abiFilters = ["armeabi-v7a"]`) |
| Локали | `ru`, default (`en`) (`resourceConfigurations += listOf("ru", "en")`) |
| Подпись | v1/v2/v3 (`CN=Lacetti Drive Launcher`, SHA-256 сертификата `cf18fdc623588d040a1514fc50677ab29f8dfa3c7bb3629d38d2f77f744601da`), `apksigner verify --min-sdk-version 21` PASS, `zipalign` PASS; пароли подписи вынесены в gitignored `local.properties` / `-P` / env (`LACETTI_KS_PASS`, `LACETTI_KEY_PASS`) |
| Встроенная карта | `assets/map/siberia_base.mbtiles` — **1 072 валидных PNG-тайла** (`17.86 MiB`), непрерывные **`z6–z16`** (вкл. 159 тайлов коридора `z11` и прямое покрытие центра Кемерово `55.354968, 86.087314` на всех `z6–z16`), 0 битых, 0 заглушек, `PRAGMA integrity_check = ok` |
| Тесты (JVM + Bench) | **15 наборов / 279 pure-JVM JUnit тестов PASS** (Debug + Release: 0 failures, 0 errors, 0 skipped) + **19 офлайн-тестов Pester 6.2.0** (`tools/bench/Bench.Tests.ps1`, 0 ADB) |
| Кодовая база | `66` файлов `main` (`25 297` строк, каждый файл `<= 783` строк — Deslop Please **6/6 APPROVE**, макс. `15/15` файлов/папка в `domain` и `test`, `0` циклов/`tangle`/`field-leak`/`shallow-module`, `0` `.clip()` FBO-масок, GSD 6-Pillar Automotive UI **24/24 APPROVE** в Day и Night, 360° WCAG AA `>= 4.51:1`) + `15` файлов `test` (`11 522` строк) + `6` файлов `tools/bench/*.ps1`, `0` предупреждений компилятора, полный `lintRelease`: **`0` errors** |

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
- **Нативный 3D-движок карт на Compose `Canvas` + `android.graphics.Camera`** — полный отказ от `WebView` и Leaflet (экономия ~35–45 МБ RAM на `low_ram=true`): 3D-наклон `44°` и 2D, непрерывный Course-Up через `0°/360°` на `Animatable` с 0 рекомпозициями в движении, статические Skia `Path` (`beamPath`/`chevronPath`, 0 сбросов на кадр), inverse-matrix SAT frustum culling (`<= 32` тайла на `1280×720 @ 213 dpi`), автозум по скорости с гистерезисом `3.5 с`, IO-пре-тонирование ночных тайлов (`NightTileTinter`: 64K `RGB_565` LUT + 768 Б `ARGB_8888` LUT + ограниченный 3-слотовый пул буферов вместо `ThreadLocal`, очищаемый по `onTrimMemory()`) под `TilePaletteGate` (`@Volatile` fast-path + `paletteLock`), `MbtilesReader` с защитой от `VIRTUAL TABLE`, проверкой 4 колонок `PRAGMA table_info(tiles)` и родительских симлинков (`NOFOLLOW_LINKS`), отложенный на 15 с однопроходный `Files.readAttributes` прунинг кэша диска `256 МБ`.
- **Производительность Compose, холодный старт, PSS и WCAG AA под `low_ram=true` / `armeabi-v7a` / PowerVR GE8320**:
  - **Полное устранение FBO-сталла (`0` `Scratch RenderTarget`) и оптимизация холодного старта/PSS**: `0` `.clip()`, `0` `Modifier.shadow`, `0` Material3; отложенная регистрация 6 ROM-ресиверов/observer-ов по `IdleHandler` (+500 мс фоллбэк) и защита `MainActivity.isFirstResume` от двойных pre-Frame-1 IPC; `AuroraBackdrop` (`160×90 RGB_565`, 4× быстрее на Frame 1); кэш `TextStyle` в `LacettiText`; узкие `distinctUntilChanged` срезы для OBD/тайлов и удаление `DashboardState.installedApps`; `limitedParallelism(2)` для иконок и ленивые сервисы/экзекьюторы (`PrefsStore`, `NavMediaHub`); чистый single-DEX (`0` `.so`) + подрезанный startup-профиль `baseline.prof`.
  - **Автомобильная эргономика и надёжность запуска**: 360° контраст WCAG AA `>= 4.51:1` на всём цветовом круге (Day и Night), тач-таргеты `>= 42dp`, тёмная клавиатура `adjustPan` IME, прямой запуск выбранных сторонних приложений (2GIS, Spotify, VK, Torque) с сохранением хуков `GalaRadio`/`Car Scanner` и пошаговая актуальность индикатора гололёда (`isOfflineIceCacheFresh` по целым минутам).
- **Подтверждённая интеграция с прошивкой YT5760B (`GalaRadio`, `BTSuite`, `MtkBluetooth`, CAN/ILL) и защита от самозапуска FM-радио**:
  - Ресиверы уровня процесса в `LacettiApp`: `RadioController` (FGS-first `startForegroundService(isplay=1)` при включении; при **Mute** или перехвате аудиофокуса Я.Музыкой/BT/ZLink чисто завершает зомби-процесс `RadioService`/`QtActivity` пакетными broadcast-ами `com.acloud.intent.android.MAINUI_UPDATE` (`KillAppSync` / `?com.acloud.stub.extradio?`) + `xy.fmradio.quit`, устраняя самопроизвольное включение FM после выхода из заднего хода `backcar.out` / `PHONE_STATE` / `ZLink`; пакетный `xy.update.freq`; 4 редактируемых пресета + 28 станций Кемерово + до 16 подписей; безопасные `rev`/`frd` + 450 мс фоллбэк), `NavMediaHub` + ациклический `AvrcpMediaParser`, `DayNightController`, опциональная автояркость, расширенное ТО (`Масло`/`ГРМ`/`Свечи`/`Тормозная`/`ОСАГО`), зимний термомонитор + `EngineAlertBanner`, `NightHighwayOverlay`, пороги спидометра и однократный автостарт (`2.5 с`).
- **3 кураторских скина + 10 модульных виджетов + 4×3 App Drawer**: **Ambient Horizon**, **Teyes Cockpit** и **Night Drive** под `961.5 × 480.75dp` (`~414.75dp` net над 52dp EasyRemind), быстрая кнопка `☀ День / 🌙 Ночь`, свайп справа налево в меню приложений с арбитражем правого края `22dp` (`PointerEventPass.Initial`) против панорамирования 3D-карты, 360° RGB-круг акцента и текста.

## Паспорт референсного железа (YT5760B / Chevrolet Lacetti J200)

Подтверждено по сырым ADB-дампам и прошивке ГУ (подробнее в [docs/BENCH_AND_DEBLOAT.md](docs/BENCH_AND_DEBLOAT.md)):
- **Платформа / SoC**: `ZHANGXUN-YT5760B` (`AutoChips AC8259SV` / `ac8257`, 8× `armeabi-v7a` 32-bit).
- **ОС (Pie-спуфинг)**: настоящее ядро **Android 9.0 Pie** (`ro.build.id=PPR1.180610.011`, `vndk=28`, `PackageManager sdkVersion=28`, `Linux 4.9.117`), маскирующееся под `Android 10 / SDK 29`.
- **Память (RAM и Flash)**: реальные **3.0 GiB DRAM** (`~2.76 GiB` доступно системе, `ro.config.low_ram=true`, `heapgrowthlimit=128m`, ZRAM) и **64 GB eMMC** (`~58.2 GiB`).
- **Экран**: физическая матрица **`1280×720 @ 60 Hz, 160 dpi`** (`wm size 2000×1200` — OEM-спуфинг), рабочий UI viewport лаунчера `1280×720 @ 213 dpi` (`961.5 × 480.75dp`), нижний навбар `com.bumblebee.remindeasy`.
- **Модули**: SIM 4G, беспроводной `ZLink`, штатные `GalaRadio` (`com.acloud.stub.extradio`, `NXP6856`), `BTSuite` (`com.autochips.bluetooth`) и `MtkBluetooth` (`com.android.bluetooth`).

## Сборка, стенд и установка

### Сборка с автоопределением JDK 17 и прогоном всех 279 тестов
```powershell
powershell -ExecutionPolicy Bypass -File .\build.ps1
```
Офлайн-тесты стендовых PowerShell-скриптов (Pester 6.2.0, 0 ADB):
```powershell
powershell -ExecutionPolicy Bypass -Command "Invoke-Pester .\tools\bench\Bench.Tests.ps1 -Output Detailed"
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

## Статус верификации и замеры До / После

- **Проверено локально, JADX/SAST и на эмуляторе `1280×720 @ 213 dpi` (UNANIMOUS 3/3 APPROVE, сборка `3c67574a...540b`)**:
  - **Тесты, Lint, SAST и JADX**:
    - `.\gradlew.bat testDebugUnitTest testReleaseUnitTest lintRelease --no-daemon --console=plain`: **15 наборов / 279 pure-JVM тестов PASS** в Debug и Release (`0` failures/errors/skipped), **`0`** предупреждений компилятора, `lintRelease`: **`0` errors**.
    - `Invoke-Pester .\tools\bench\Bench.Tests.ps1`: **19/19 PASS** (Pester 6.2.0, 0 ADB); `PSScriptAnalyzer 1.25.0`: `0` Errors (`Bench.Tests.ps1`: `0` предупреждений).
    - **Deslop Please `6/6 APPROVE` & GSD Automotive UI `24/24 APPROVE`**: `66` файлов `main` (`25 297` LOC, макс. `783` LOC `<= 800`), `15/15` `domain/`, `15/15` `test/`, `PrefsStore` `7/7`, `0` циклов, `0` `.clip()`/`Modifier.shadow`/Material3/`Log.v|d|i|isLoggable`.
    - **JADX 1.5.7 + DEX релизного APK**: `19 909 364` Б (`18.99 MiB`), SHA-256 `3c67574ac3c05c7eb031f047730d53c65a87be913eb76f1f36ba1115fc12540b`, `apksigner verify` v1+v2+v3 PASS (`cf18fdc6...601da`), единый `classes.dex` (`2 359 304` Б), **`0` `.so` (pure-DEX)**, `0` `ProcessLifecycleInitializer`/`EmojiCompatInitializer` (при сохранённом `ProfileInstallerInitializer`), `4/4` компонентов манифеста и **`16/16` персистентных enum (`98/98` констант + `values()` + `valueOf()`)** полностью сохранены.
  - **Замеры До / После на эмуляторе `1280×720 @ 213 dpi` (`14/14` визуальных E2E PNG PASS, `0` ошибок `logcat`)**:
    | Метрика | До оптимизации | После (текущая сборка) | Эффект |
    |---|---:|---:|---:|
    | **Холодный старт (медиана 3× `TotalTime`)** | `860 ms` (`915/850/860`) | **`545 ms`** (`500/679/545`) | **`−36.6%`** |
    | **Первый запуск (`pm clear` + MBTiles)** | `1 620 ms` | **`738 ms`** | **`−54.4%`** |
    | **Settled Idle `TOTAL PSS`** | `49.6 MiB` (`50 746 KB`) | **`36.7 MiB`** (`37 537 KB`) | **`−26.0%`** |
    | **Потоки процесса (`/proc/<pid>/task`)** | `35` | **`28`** | **`−20.0%`** |
    | **CPU Frame `p95` / GPU Frame `p95`** | `48 ms` / `13 ms` | **`16 ms`** / **`1 ms`** | **`−66.7%` / `−92.3%`** |
    | **Offscreen `Layers Total` (Zero-FBO)** | `0.00 KB (0)` | **`0.00 KB (0)`** | **Zero FBO** |
- **Подтверждено вживую на реальном ГУ YT5760B (Chevrolet Lacetti J200 — PASS)**:
  - Предвыездной прогон (91 скриншот, все 22 безопасных приложения, 3 скина, E2E Android AppWidget, 0-Hz фоновый `AnimatedRadioBars`, двусторонняя синхронизация `GalaRadio` warm/cold, холодный `adb reboot` прямо в `HOME`, PSS `33.68 MiB`, `0` `Scratch RenderTarget`, `0` Missed Vsync) + подтверждённая работа на живом автомобиле (OBD BLE `80°C / 14.6V` по KWP2000, `22/31` спутников GNSS, 3D-карта `Z17 Кэш SD`, `+2° Пасмурно ❄ Гололёд`, FM `⏮`/`⏭`).
- **Остаётся проверить в движении на автомобиле**:
  - Обновить APK `3c67574a...540b` с USB-флешки и проверить в реальной поездке: чистое завершение `GalaRadio` по Mute / переключению на Я.Музыку/BT (отсутствие самозапуска FM после заднего хода `backcar.out` + однократный сброс OEM-флага `boot_xyapkstart=0`, см. [docs/BENCH_AND_DEBLOAT.md](docs/BENCH_AND_DEBLOAT.md)), переключение слотов `ObdGaugesWidget`, источник скорости `OBD → авто GPS` в тоннеле, настраиваемые слоты и экспорт/импорт `backup.json` v3.

Подробности: [Стенд и деблоат (docs/BENCH_AND_DEBLOAT.md)](docs/BENCH_AND_DEBLOAT.md) • [Архитектура (docs/ARCHITECTURE.md)](docs/ARCHITECTURE.md) • [Руководство пользователя (docs/USER_GUIDE.md)](docs/USER_GUIDE.md) • [Скрипты стенда (tools/bench/)](tools/bench/).

## Лицензия и атрибуция данных

- Код распространяется по лицензии **[MIT](LICENSE)**.
- Картографические тайлы: © [OpenStreetMap](https://www.openstreetmap.org/copyright) contributors (ODbL).
- Прогноз погоды: [Open-Meteo](https://open-meteo.com/) (CC BY 4.0).
