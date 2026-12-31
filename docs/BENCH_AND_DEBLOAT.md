# Стенд, безопасная прошивка и деблоат YT5760B (`tools/bench/`)

> **Назначение документа:** пошаговое руководство по безопасному переносу **DriveDeck OS 3.0 (`tools.hulauncher`, `v3.0.5`)** на референсное головное устройство **YT5760B** на столе (через ADB), обязательной проверке **Gate-0** против Pie-спуфинга до переключения `HOME`, обратимому деблоату и оптимизации Android 9 Pie по проверенной матрице **145 пакетов** и снятию живой диагностики.

---

## 1. Подтверждённый аппаратный паспорт YT5760B (по сырым дампам ГУ)

Данные подтверждены непосредственно по системным дампам устройства (`getprop`, `memory.txt`, `display.txt`, `package-manager.txt`, `processes-wifi-continue.txt`, `settings-*.txt`, `location.txt`, `bluetooth-manager.txt`) и дизассемблированным `GalaRadio.apk` / `BTSuite.apk` / `Launcher.apk`:

| Компонент | Подтверждённый факт на железе | Маркетинг / OEM-спуфинг | Практический вывод для стенда |
|---|---|---|---|
| **Платформа / SoC** | AutoChips **`AC8259SV`** (`ac8257`, `armeabi-v7a` 32-bit, 8 ядер) | YT5760B 8-Core | Собираем только `armeabi-v7a` (без `arm64-v8a` / `x86`) |
| **Ядро ОС (Pie-спуфинг!)** | **Настоящий Android 9.0 Pie**: `ro.build.id=PPR1.180610.011`, `ro.vndk.version=28`, `first_api_level=28`, **`PackageManager Database versions: sdkVersion=28`** (после `boot_count=135`), `com.android.bluetooth` `versionName=9`, 13 binder-сервисов A10 отсутствуют | `ro.build.version.sdk=29`, `release=10.0`, `sysinfo_android_verno=13` | **Обязателен Gate-0 Smoke Test ДО переключения HOME**; запрещено использовать `cmd role`, `cmd device_config` и `cached_apps_freezer` (их нет в Pie / ядре `4.9.117`) и `dumpsys meminfo --short`; для смены HOME использовать только `cmd package set-home-activity` |
| **Оперативная память (RAM)** | Реальная **3.0 GiB DRAM** (`ro.vendor.mtk_config_max_dram_size=0xc0000000`), доступно системе **~2.81–2.85 GiB** (`2 877–2 915 MiB` — двойная проверка по `CommitLimit/SwapTotal` и `Total − Lost RAM`), **`ro.config.low_ram=true`**, `heapgrowthlimit=128m`, `zram0=2.02 GiB` | `MemTotal: 8 GB` (`Lost RAM ~5.51 GiB`) | Строгая дисциплина PSS (`LruCache` тайлов **`8 MiB`** / `64` тайла + Pie-гейтинг `TileRepository.reusePool` — `0` битмапов офлайн, `−1.28 MiB` PSS + несжатый direct-`mmap` `classes.dex`, `−2.67 MiB` `.vdex` RAM + **`512 Б`** LUT `NightTileTinter` + **`1 MiB`** кэш иконок на `low_ram`, `0` `ThreadLocal`, без `WebView`), обязательный ART `speed-profile` |
| **Накопитель (Flash)** | **64 GB eMMC** (`vold.atc.emmc_total_size=122126336` секторов = `62.53 GB` ≈ `58.23 GiB`), `pm.dexopt.install=speed-profile` | `256 GB` | Zero-copy `FileChannel.transferTo` + SQLite **`mmap_size=16MB`** (с проверкой возврата и фоллбэком `cache_size=-1536`, встроенная WebP БД `12.94 MB` / `12.34 MiB`) / приватный стейджинг внешнего MBTiles в `noBackupFilesDir/ext_mbtiles_stage` (`NOFOLLOW_LINKS`, `<= 512 MiB`, Pie SQLite 3.22 `sqlite_master` allowlist, `mmap_size=0`, `cell_size_check=ON`), 0-syscall битовая маска `TileDiskCache` |
| **Экран и плотность** | Реальная физическая панель **`1280×720 @ 60 Hz, 160 dpi`** (`dumpsys display`); рабочий UI viewport в `Launcher` — `1280×720 @ 213 dpi` (**`961.5 × 540.85 dp`**, чистая высота **`479.25 dp`** над `82 px` = **`61.60 dp`** панелью `com.bumblebee.remindeasy`) | `wm size 2000×1200` (OEM-подмена) | Не доверять `wm size` как физическому разрешению матрицы; проверять реальный зазор над панелью EasyRemind по `gate0.png` |
| **Безопасность / ADB** | `ro.debuggable=1`, SELinux `Permissive`, `verifiedbootstate=green`, shell `uid=2000` (без root) | — | Доступен `pm disable-user --user 0`, `cmd package`, `cmd appops`, `am set-standby-bucket`, `dumpsys deviceidle whitelist`, `cmd notification allow_listener`, `adb pull` системных APK/библиотек |
| **Тюнер / Звук / CAN** | `GalaRadio` (`com.acloud.stub.extradio`, `targetSdk=32`, **`0` статических `<receiver>`**, строки `NXP6856`, `radio_area=1`), `BTSuite` (`com.autochips.bluetooth`) + `MtkBluetooth` (`com.android.bluetooth`, AutoChips AVRCP + `BluetoothMediaBrowserService`), `Headlamp` / `Lamplet_state` (`1=Day, 2=Night` в `Settings.System`, а extra в `xy.xygala.lamplet` — `0=Day, 1=Night`) / `theme_mode` | — | Подтверждено вживую: холодный headless-старт FM требует `startForegroundService()` первым на API ≥ 26 (`RadioService.onCreate()` вызывает `startForeground(1, notif)` и берёт `AUDIOFOCUS_GAIN` без ANR) |

---

## 2. Инструментарий стенда (`tools/bench/`, PowerShell 5.1+)

Все **8** корневых рабочих скриптов (`bench-common.ps1`, `01-backup.ps1`, `02-install-and-smoke.ps1`, `03-debloat.ps1`, `debloat-catalog.ps1`, `debloat-rollback.ps1`, `04-diag-and-hotfix.ps1`, `capture-screenshots.ps1`), **7** модулей `tools/bench/lib/*.ps1` и корневой `build.ps1` совместимы с предустановленным в Windows **PowerShell 5.1+** (без синтаксиса PS 7, без бинарного повреждения PNG через `exec-out`, без деструктивных значений по умолчанию, с явным `[CmdletBinding(SupportsShouldProcess = $true, PositionalBinding = $false)]` и поддержкой **`-WhatIf`**; `build.ps1` также поддерживает `-SkipTests`, `-RebuildTiles`, `-FullVerify`, `-WhatIf`, проверяет все 23 скрипта через манифест `Invoke-BuildPsaChildVerification` **до** `Publish-StagedBuildArtifact` и пробрасывает `DRIVEDECK_ALLOW_DEX_OVER_BUDGET=1` в Gradle `-PallowDexOverBudget=true`). Каталоги `tools/bench/backups/` и `tools/bench/logs/` добавлены в `.gitignore`, чтобы живые дампы магнитолы никогда не попадали в Git.

| Скрипт | Назначение | Ключевые гарантии безопасности |
|---|---|---|
| [`tools/bench/bench-common.ps1`](../tools/bench/bench-common.ps1) + `lib/*.ps1` | Общая библиотека и модули безопасности | Автопоиск `adb.exe` (`..\..\.android-sdk\...` → `$env:ANDROID_HOME` → `$env:ANDROID_SDK_ROOT` → `local.properties` `sdk.dir` → `$env:LOCALAPPDATA\Android\Sdk` → `PATH`); автовыбор устройства **только** при ровно 1 онлайн-USB `device` (TCP, эмуляторы и заблокированные цели отклоняются); POSIX-экранирование ключей `settings`; fail-closed парсер пакетов `^package:([A-Za-z0-9_.]+)$`; бинарно-безопасные скриншоты (`screencap -p /data/local/tmp/bench_screen.png` → `adb pull` → `rm -f`); `ApkSignerVerify.ps1` (fail-closed при truncation stdout/stderr `MaxOutputBytes` и любых неожиданных `WARNING:`); `DiagPiiRedactor.ps1` (маскировка GPS/MAC/IP/Serial/SSID/`Proxy-Authorization`/`X-*-Token`/`X-Session-Id`/`scheme://user:pass@`); ограниченный баннер Pie-спуфинга |
| [`tools/bench/Bench.Tests.ps1`](../tools/bench/Bench.Tests.ps1) + `Bench.Interactions` + `Bench.Pass2` + `Bench.Phase41..43` + `Bench.V7Contracts.Tests.ps1` (7 наборов) | Офлайн-тесты Pester 6.2.0 | **323/323 PASS** без ADB (`0` AST-ошибок, `PSScriptAnalyzer: 0 Errors`, `0` non-`Write-Host` warnings across 23 файла + **`46/46` Node-тестов** `scripts/build_siberia_mbtiles*.test.mjs`, включая Windows CI-паритет, proxy auth/userinfo и CI `.ps1xml` `TreeSha256`): независимые POSIX.1-2017 и MS CRT `CommandLineToArgvW` лексеры/фаззеры, `Find-AdbExecutable`, `Show-PieSpoofBanner`, защита `Invoke-Adb`, атомарный `Save-Utf8File`, E2E мок-транскрипты `01..04*.ps1` и `capture-screenshots.ps1` (`-WhatIf`, `-RollbackFile`, `-DoctorOnly`, `-Json`, `-AllowEmulator`, `-VerifyZeroFbo`, ART-профиль, V1+V2+V3 `apksigner`), `build.ps1` (`-SkipTests`/`-RebuildTiles`/`-FullVerify`/`-WhatIf`) |
| [`tools/bench/01-backup.ps1`](../tools/bench/01-backup.ps1) | Полный пре-бэкап до любых изменений | Поддерживает `-WhatIf`. Сохраняет в `tools/bench/backups/<yyyyMMdd-HHmmss>/`: `prev-launcher.apk` + SHA-256 + `dumpsys package tools.hulauncher` + нефатальный `run-as`, `HOME`-резолвер, `enabled_notification_listeners`, `default_input_method`, `dumpsys display`, `wm size`/`density`, `pm list packages -f -u/-e/-d`, `settings list system/global/secure`, `getprop`, `dumpsys meminfo`, `dumpsys location`, **`dumpsys activity services`**, **`dumpsys bluetooth_manager`**, **`dumpsys appops`**, **`dumpsys deviceidle`** (сохраняя и логируя `StdErr` при ненулевом коде возврата + `snapshotWarnings` в `backup-manifest.json`). С ключом `-PullRomBinaries` выгружает `framework.jar`, `libRadioInterface.so`, `XyautoServices.apk`, `XyautoSettings.apk`, `PvCanset.apk`, `CanBus1.apk`, `MtkBluetooth.apk` + **`QuickBootManager.apk`**, **`GalaRadio.apk`**, **`BTSuite.apk`**, **`EasyRemind.apk`** (через `pm path <pkg>`) в `rom-binaries/` |
| [`tools/bench/02-install-and-smoke.ps1`](../tools/bench/02-install-and-smoke.ps1) | Установка + обязательный Gate-0 Smoke Test | Поддерживает `-WhatIf`. Сверка SHA-256 с `out/apk-sha256.txt` и V1+V2+V3 `apksigner` cert-pin; требует свежий бэкап (без `-Force`); сохраняет исходный `global/verifier_verify_adb_installs`, временно выставляет `0` на время установки и **гарантированно восстанавливает исходное значение (или `settings delete`, если ключ был не задан) до Gate-0/ART и в блоке `finally`** — включая Gate-0 FAIL и abort; `adb install -r -d` (на `INSTALL_FAILED_UPDATE_INCOMPATIBLE` **останавливается** без `-AllowUninstall`); выдаёт GPS/Storage и `MediaNotificationListener`; прогоняет **Gate-0** (`am start -W -S`, 4 с, проверка процесса и `logcat` на Java-исключения, `ANR` и **native-краши `SIGSEGV`/`SIGABRT`/`Fatal signal`/`ools.hulauncher`/`DEBUG`-дампы**); после Gate-0 PASS **всегда** запускает `cmd package compile -m speed-profile -f tools.hulauncher`. На FAIL **не трогает HOME**; при PASS + `-SetDefaultHome` вызывает `cmd package set-home-activity` (не `cmd role`!) и проверяет `com.bumblebee.remindeasy` |
| [`tools/bench/03-debloat.ps1`](../tools/bench/03-debloat.ps1) + [`debloat-catalog.ps1`](../tools/bench/debloat-catalog.ps1) + [`debloat-rollback.ps1`](../tools/bench/debloat-rollback.ps1) | Обратимый деблоат и оптимизация Pie (`Preview` / `ApplySafe` / `Rollback`) | Декомпозирован на 3 модуля (`<= 2 000` LOC каждый): каталог/инварианты (`debloat-catalog.ps1`), движок отката (`debloat-rollback.ps1`) и CLI-оркестратор (`03-debloat.ps1`, поддерживает `-WhatIf` и `-RollbackFile <путь>`). Режим по умолчанию — безопасный `Preview` (0 изменений). `ApplySafe` требует валидный бэкап от `01-backup.ps1` (без `-Force`). Жёсткий allowlist = **ровно 24 пакета Кат. A**; жёсткий **Deny-Guard** = **89 пакетов** (`allowlist ∩ deny-guard == ∅` проверяется до ADB); жёсткий запрет на non-Pie/защищённые настройки (`animator_duration_scale` не трогается) и на ограничение Yandex Maps / Yandex Music / ZLink / `tools.hulauncher`. В `ApplySafe` **до любых изменений** пишет `debloat-rollback-<ts>.json` (`schemaVersion=2`, обратно совместим с `v1`), пропускает уже совпадающие настройки (`applied=false`) и POSIX-квотирует все ключи. Опциональные обратимые ключи: `-ApplySafeSettings` (**20 Pie-настроек**; `verifier_verify_adb_installs` постоянно не отключается — временно переключается только в `02-install-and-smoke.ps1`), `-ApplyBackgroundLockdown`, `-SwitchToAospIme`, `-OptimizeDailyApps`. `Rollback` фильтрует манифест по серийнику (или берёт `-RollbackFile`) и безопасно откатывает все применённые подсистемы (сохраняя AOSP IME при ошибке `pm enable` Gboard и не трогая 4 системные заглушки) |
| [`tools/bench/04-diag-and-hotfix.ps1`](../tools/bench/04-diag-and-hotfix.ps1) | Живой сбор диагностики и пробы | Поддерживает `-WhatIf`. Сохраняет в `tools/bench/logs/<ts>-<Tag>/` (каталог создаётся только после проверки YT5760B): `screencap.png`, нефатальный `window_dump.xml` (`activity-top.txt`), `meminfo-launcher.txt`, `meminfo-summary.txt`, `gfxinfo.txt`, `hardware-state.txt`, **`telemetry-service-dump.txt`** (живой PII-обезличенный вывод `TelemetryService.dump()`) и свежий `logcat` (с записью `STDERR` в `logcat-filtered.txt` при сбое; в режиме `-Doctor` / `-Doctor -RadioProbe` не очищает буфер через `logcat -c` и не опирается на часы ПК `-T`). `-ColdStartBench` форматирует метрики в `InvariantCulture`, требует `Status: ok` и `COLD` (исключая `WARM`/ошибки из средних); `-RadioProbe` выполняет чистый teardown (`MAINUI_UPDATE` `KillAppSync` + `xy.fmradio.quit`). Опциональные ключи: **`-Doctor`** (7-проверочная матрица `PASS`/`WARN`/`FAIL` в `doctor-report.txt`), **`-DoctorOnly`** (быстрый read-only срез без очистки logcat/скриншотов), **`-Json`** (структурированный JSON-вывод) и **`-Redact`** (маскировка GPS/MAC/IP/Serial/SSID/медиа/токенов/userinfo и исключение `logcat-full.txt`/`screencap.png` с `redaction-notice.txt`) |
| [`tools/bench/capture-screenshots.ps1`](../tools/bench/capture-screenshots.ps1) | Воспроизводимая съёмка скриншотов и проверка Zero-FBO | Поддерживает `-WhatIf`, `-OutDir`, `-Tag`, `-VerifyZeroFbo`, `-FreezeAnimations` (в `v3.0.5` фиксирует каждый ключ анимаций до мутации и громко падает при ошибке восстановления, не оставляя `animator_duration_scale=0`) и явный read-only `-AllowEmulator` для локальных AVD (при сохранении HARD SAFETY BLOCK на `01..04*.ps1`). Использует бинарно-безопасный `Save-BinarySafeScreenshot` (`/data/local/tmp + adb pull` + валидация PNG magic/IHDR/IEND и `std_dev >= 2.0`), проверяет `1280×720 @ 213 dpi`, Zero-FBO (`Layers Total = 0` на API 28 Pie и API 30+) и `0` fatal-строк `tools.hulauncher` (включая 15-символьные native-краши `ools.hulauncher`, многострочные `debuggerd` tombstones и перемешанный `FATAL EXCEPTION`) |

---

## 3. Пошаговый сценарий прошивки на столе (Playbook)

Все команды выполняются из корневого каталога репозитория `drivedeck-os`. Автовыбор без `-Serial` работает **только для одного USB ADB устройства**; при подключении по **Wi-Fi ADB** (`adb connect <IP>:5555`) обязательно добавляйте `-Serial <IP>:5555` к каждой команде ниже:

### Шаг 1. Полный бэкап + выгрузка OEM-бинарников ROM
```powershell
powershell -ExecutionPolicy Bypass -File .\tools\bench\01-backup.ps1 -PullRomBinaries
```
- Проверьте в выводе **баннер Pie-спуфинга** (`ro.build.id` / `ro.build.version.sdk` vs `dumpsys package sdkVersion`) и наличие `prev-launcher.apk` + `rom-binaries/framework.jar`, `libRadioInterface.so`, `QuickBootManager.apk`, `GalaRadio.apk`, `BTSuite.apk`, `EasyRemind.apk`.

### Шаг 2. Установка APK и Gate-0 Smoke Test (БЕЗ переключения HOME!)
```powershell
powershell -ExecutionPolicy Bypass -File .\tools\bench\02-install-and-smoke.ps1
```
- Откройте сохранённый скриншот `tools\bench\logs\<ts>-gate0\gate0.png` и убедитесь визуально:
  1. Лаунчер отрисовался чисто без чёрного экрана, Java-исключений и native-крашей (`SIGSEGV`/`SIGABRT`) в `gate0-logcat.txt`.
  2. Карта Сибири (WebP `q88`) отрисована корректно, нижняя панель `com.bumblebee.remindeasy` не перекрывает элементы управления.
  3. После Gate-0 PASS `tools.hulauncher` автоматически компилируется в `speed-profile`, а `global/verifier_verify_adb_installs` восстанавливается до Gate-0/ART и в `finally`.
- **Если Gate-0 упал:** HOME не изменён, `verifier_verify_adb_installs` восстановлен. Выполните напечатанную скриптом команду отката на `prev-launcher.apk`, а для анализа причины используйте выгруженный на Шаге 1 `rom-binaries/framework.jar`.

### Шаг 3. Назначение лаунчером по умолчанию + ART `speed-profile`
Запускайте **только после визуального подтверждения `gate0.png`**:
```powershell
powershell -ExecutionPolicy Bypass -File .\tools\bench\02-install-and-smoke.ps1 -SetDefaultHome
```
- Скрипт повторно пройдёт Gate-0, скомпилирует встроенный `baseline.prof` (`cmd package compile -m speed-profile -f tools.hulauncher`), выполнит `cmd package set-home-activity tools.hulauncher/.MainActivity`, проверит `resolve-activity` и живой процесс `com.bumblebee.remindeasy`.

### Шаг 4. Предпросмотр и обратимый деблоат + оптимизация Pie
```powershell
# 1) Только чтение — посмотреть 24 пакета Кат. A, 20 Pie-настроек, Background Lockdown, AOSP IME и ART speed-profile:
powershell -ExecutionPolicy Bypass -File .\tools\bench\03-debloat.ps1 -Mode Preview

# 2) Применить 24 пакета Кат. A + 20 Pie-настроек + обратимый Background Lockdown (пишет debloat-rollback-<ts>.json ДО изменений; требует валидный бэкап от 01-backup.ps1):
powershell -ExecutionPolicy Bypass -File .\tools\bench\03-debloat.ps1 -Mode ApplySafe -ApplySafeSettings -ApplyBackgroundLockdown

# 3) Дополнительно (по желанию, 100% обратимо через -Mode Rollback):
#    -SwitchToAospIme   -> переключение на AOSP LatinIME + отключение Gboard (-40..93 MiB RAM)
#    -OptimizeDailyApps -> ART speed-profile для 10 повседневных/OEM приложений (откат через --reset)
powershell -ExecutionPolicy Bypass -File .\tools\bench\03-debloat.ps1 -Mode ApplySafe -ApplySafeSettings -ApplyBackgroundLockdown -SwitchToAospIme -OptimizeDailyApps
```
- После `ApplySafe` проверьте: «Настройки автомобиля» (`com.xyauto.Settings`) открываются чисто, кнопка `NAVI` открывает Яндекс Карты, Car Scanner запускается по тапу, но не стартует сам при включении ГУ, `bt_pair_ssp_auto=0` исключает 15-секундные рестарты BT, а `boot_xyapkstart=0` не поднимает `GalaRadio` (`48.5 MiB`) при старте.

### Шаг 5. Живая диагностика, замер холодного старта и проба FM-радио
```powershell
# Общий срез + 3x cold-start benchmark:
powershell -ExecutionPolicy Bypass -File .\tools\bench\04-diag-and-hotfix.ps1 -Tag post-debloat -ColdStartBench

# Проверка GalaRadio (FGS-first start-foreground-service + чистый teardown KillAppSync/xy.fmradio.quit):
powershell -ExecutionPolicy Bypass -File .\tools\bench\04-diag-and-hotfix.ps1 -Tag fm-probe -RadioProbe -LogSeconds 10
# Быстрый read-only Doctor + TelemetryService.dump() без очистки logcat/скриншотов, с JSON и PII-редакцией:
powershell -ExecutionPolicy Bypass -File .\tools\bench\04-diag-and-hotfix.ps1 -DoctorOnly -Json -Redact
```
*(Для `02-install-and-smoke.ps1` также доступен явный unsafe-переключатель `-SkipSignatureVerification` для отладки без проверки SHA-256/сертификата.)*

### Живые замеры стенда на YT5760B и эмуляторах API 28/30 (сборка `v3.0.5` / `versionCode = 9` / `8d3c4412...1961`)

| Метрика | Legacy v2.1 / До оптимизаций | DriveDeck OS `v3.0.5` (`8d3c4412`, `versionCode = 9`, 36 audit fixes + 4× DEX headroom + Zero-Overlap `1.0/1.3/1.5` + Live Android 9 Pie QA) | Результат |
|---|---:|---:|---|
| **Размер APK / Офлайн-карта** | `19.91 MB` (`18.99 MiB`) / `18.73 MB` (`17.86 MiB`) PNG | **`16.33 MB` (`15.57 MiB`)** (`16 328 469 Б`, `26` zip-записей, несжатый `classes.dex` `3 274 564 Б` `Stored` / запас `25 436 Б`, `0` `.so`, `0` предупреждений `apksigner`, `baseline.prof` `7 528 Б` / `profm` `910 Б`) / **`12.94 MB` (`12.34 MiB`)** WebP `q88` (`1 072` тайла) | **`−18.0%` APK + `−2.67 MiB` `.vdex` RAM / `−30.9%` карта** |
| **Gate-0 + Живая проверка Android 9 Pie (API 28)** | — | PASS (`0` крашей/ANR/StrictMode/Skia; `TelemetryService.dump()` PII-обезличен; прозрачная монохромная GPS-иконка; `WeatherRepository` `> 25 км` автообновление за 11.3 с; русская проза 2ГИС; самовосстановление иконок App Drawer после `RUNNING_CRITICAL`; 12/12 high-res скриншотов Zero-Overlap при `1.0/1.3/1.5`) | `HOME = tools.hulauncher/.MainActivity` |
| **Лаунчер PSS (`dumpsys meminfo`)** | `143.6 MiB` (legacy) / `57.4 MiB` (до FBO-фикса) | **`~30–33 MiB`** на YT5760B (`45.4 MiB` cold PSS на API 28 Pie эмуляторе, `Views=53, Activities=1, WebViews=0`, `low_ram` тайлы `8 MiB`, иконки `1 MiB`, `512 Б` LUT, `0` `ThreadLocal`) | **−77%..−79% RAM** vs legacy |
| **Холодный / Первый старт** | `1 620 ms` первый старт / `860 ms` cold | **`528 ms`** первый старт (`pm clear` + WebP MBTiles); **`545–551 ms`** cold на YT5760B (`581 ms` медиана на API 30 эмуляторе, `1 227 ms` на API 28 Pie эмуляторе); `baseline.prof` `7 528 Б` / `profm` `910 Б` (`0` dead R8) | **Uncompressed Pure-DEX (`0` `.so`, `0` `ProcessLifecycle`)** |
| **GPU `Scratch RenderTarget` (`gfxinfo`)** | `154` entries (`8.44 MB`), GPU `15.86 MB` | **`Layers Total: 0.00 KB (numLayers = 0)`** (YT5760B, Android 9 Pie API 28 across all 11 screens, API 30), `1°` RGB-круг, `>= 44dp` тач-зоны, `CockpitIcon.COFFEE_CUP` (0 raw emoji) | **−100% offscreen FBO** |
| **Фоновый `AnimatedRadioBars` и `MediaProgressLeaf` (`onStop`)** | ~12 Гц / 1 Гц тики в фоне при открытых навигаторах/радио | **`0` Гц в background (`ON_STOP`)** для обоих индикаторов (`repeatOnLifecycle(STARTED)`); фоновый `SafetyCoPilotRuntime` продолжает работать под Я.Картами/ZLink | **0 Гц фон на Main Looper** |
| **Автотесты и покрытие (`v3.0.5`)** | — | **`1 638` JVM** (`126` файлов / `127` JUnit-классов, Debug+Release = `3 276` прогонов, JaCoCo pure-JVM **BRANCH `95.20%`** `11 268/11 836`, LINE `98.18%`, INSTRUCTION `97.33%`, CLASS `100%`, `lintRelease: 0 errors / 18 warnings`, `0` `Thread.sleep`, `0` `@Ignore`) + **`323` Pester 6.2.0** (`7` наборов, `23/23` + `7/7` PSA `0` findings) + **`46` Node** (`4` набора) = **`2 007` уникальных тестов** | **`build.ps1 -FullVerify` + CI `.ps1xml` + Windows MBTiles** |
| **FM Radio (`GalaRadio` teardown & races)** | Cold `startService()` терял частоту; `isplay=0` и `boot_xyapkstart=1` оставляли зомби `RadioService` | Защёлкнутый `oemRadioPotentiallyAlive` (`0` static receivers) + `MAINUI_UPDATE` `KillAppSync` + `xy.fmradio.quit` + `350 мс` Mute→Play defer + `400 мс` stale-GPS guard | Устраняет самопроизвольный старт FM при выезде задним ходом и гонки при переключении |
| **BT-стабильность + `ru.vk.store` + AOSP IME** | 15-с рестарты BT (`bt_pair_ssp_auto=1`); `ru.vk.store` `49.6 MiB` + GPS; Gboard `43.8–118 MiB` | Кодифицировано в `03-debloat.ps1`: `bt_pair_ssp_auto=0` (`0` рестартов), `-ApplyBackgroundLockdown`, `-SwitchToAospIme`, `-OptimizeDailyApps` | 100% обратимый JSON-манифест `schemaVersion=2` |

### Устранение самозапуска FM-радио (`GalaRadio`) при начале движения

По JADX-анализу прошивки `GalaRadio.apk` (`com.acloud.stub.extradio`, `0` статических `<receiver>`) установлены две причины спонтанного включения FM при трогании с места:
1. **Зомби-процесс `RadioService` после паузы/переключения звука:** стандартный `isplay=0` не останавливал foreground-сервис `RadioService` и оставлял устаревший флаг `mIsRadioExtGetFocus`, из-за чего выход из заднего хода (`xy.android.mcu.backcar.out`), `PHONE_STATE=IDLE`, `ZLink PHONE_CALL_OFF` или `bt_music_pause` мгновенно переключали DSP-мультиплексор на FM. **Исправлено в DriveDeck OS (`RadioController.kt` + `NavMediaHub.kt`)**: флаг `oemRadioPotentiallyAlive` (по умолчанию `true` на старте для закрытия cold-boot гонки) гарантирует отправку пакетно-ограниченных broadcast-ов на `com.acloud.stub.extradio` при нажатии **Mute** или перехвате аудиофокуса (Я.Музыка / BT / ZLink, вкл. fallback-уведомления и legacy AOSP):
   - `com.acloud.intent.android.MAINUI_UPDATE` с `extras = ["KillAppSync", "", "?com.acloud.stub.extradio?"]` → вызывает `RadioService.quitApp()` (`scanStop(); closeRadioDevice(); interfaceSetAudioToGps(); killSelf();`);
   - `xy.fmradio.quit` → закрывает остановленный `QtActivity` из стека задач.
2. **OEM-флаг автовозобновления `boot_xyapkstart=1` на YT5760B:** теперь входит прямо в `03-debloat.ps1 -Mode ApplySafe -ApplySafeSettings` (и может быть сброшен вручную одной командой):
```powershell
adb shell "settings put system boot_xyapkstart 0; settings put system boot_xyapk_class ''; settings put system boot_xyapk ''"
```
*(Примечание: `QuickBootManager.apk` выгружается ключом `-PullRomBinaries` для проверки, не перезаписывает ли он `boot_xyapkstart` при уходе в сон по ACC.)*

### Шаг 6. Мгновенный откат (если что-то пошло не так)
```powershell
# Откат деблоата, 20 настроек, background lockdown, AOSP IME и ART speed-profile:
powershell -ExecutionPolicy Bypass -File .\tools\bench\03-debloat.ps1 -Mode Rollback

# Полный возврат предыдущего лаунчера и штатного HOME (adb из PATH или найденный bench-common.ps1):
adb install -r -d .\tools\bench\backups\<ts>\prev-launcher.apk
adb shell cmd package set-home-activity com.android.launcher/com.xyauto.common.activity.MainActivity
```

---

## 4. Границы потолка оптимизации YT5760B (Non-Root ADB vs Root)

| Область | Невозможно без Root / перепрошивки (`uid=2000`, ro `/system` и `/vendor`, `ro.boot.flash.locked=1`) | Достижимо стандартным обратимым Non-Root ADB / OEM UI |
|---|---|---|
| **RAM / ZRAM / VM** | Изменение размера/алгоритма `zram0` (`2.02 GiB`), `vm.swappiness`, `vfs_cache_pressure`, `ro.config.low_ram`, `dalvik.vm.heapgrowthlimit` (`128m`), физический потолок **3.0 GiB DRAM** | Сброс автозапусков (`xy_ext_bootstart0`, `boot_xyapkstart=0`), Gboard→AOSP IME (`−40..93 MiB`), lockdown `ru.vk.store`/`ru.kinopoisk`/`com.vk.vkvideo` (`−40..85 MiB`), отключение 24 не-persistent пакетов Кат. A |
| **LMK / Freezer** | Тюнинг `ro.lmk.*` / `/sys/module/lowmemorykiller/parameters/minfree`; `cached_apps_freezer` и `device_config` (отсутствуют в Android 9 Pie / ядре `4.9.117`) | `am set-standby-bucket`, `dumpsys deviceidle whitelist`, `cmd appops set` (`-ApplyBackgroundLockdown`) |
| **CPU / Thermal / GPU** | Governor (`cfinteractive`), DVFS/HPS (`hps_main`), `thermald`, частоты PowerVR GPU (`ged_srv`), `ro.hwui.*` | ART `cmd package compile -m speed-profile -f` (`-OptimizeDailyApps`); ускорение переходов `window_animation_scale=0.5` и `transition_animation_scale=0.5` (`animator_duration_scale` не трогается); остановка фоновых пробуждений (`bt_pair_ssp_auto=0`, `ble_scan_always_enabled=0`, `wifi_wakeup_enabled=0`) |
| **Init-демоны и `FLAG_PERSISTENT` APK** | Остановка нативных init-демонов (`mtkfusionrild`, `media.codec`, `z-link`, `camerahalserver`/`avm@1.0`) и отключение `FLAG_PERSISTENT` системных APK (`SystemUI`, `QuickBootManager`, `GalaProvider`, `MtkDialer` — в Pie `AMS` запускает `FLAG_PERSISTENT` даже при `disabled-user`) | Штатный UI **Заводские настройки (PIN `8888`) → 360 AVM OFF** (единственный чистый способ снять `persist.xy.dvr.360.state=true`); `pm disable-user` для не-persistent Кат. A |

---

## 5. Полная верифицированная матрица деблоата и настроек YT5760B (**145 пакетов**)

> **Синхронизация счётчика пакетов (145 vs исходные 143):** в живом дампе `packages-f-u.txt` на YT5760B присутствуют **145** пакетов (`24` Кат. A allowlist + `89` Deny-Guard + `32` оставшихся Кат. B). Два пакета сверх раннего среза 143 — сам активный лаунчер `tools.hulauncher` (в `$DenyGuardPackages`) и предварительно отключённый `com.google.android.verifier`.

### 5.1. 20 Pie-верифицированных безопасных настроек `settings` (`-ApplySafeSettings`)

Скрипт пропускает уже совпадающие ключи (`applied=false`), пропускает `system/CURNAVIAPP` если `ru.yandex.yandexmaps` не установлен/отключён, и POSIX-квотирует все ключи. `global/verifier_verify_adb_installs` намеренно **не** отключается навсегда (временно ставится `0` только на время `adb install` в `02-install-and-smoke.ps1` и гарантированно восстанавливается в `finally`; старые манифесты отката с этим ключом по-прежнему поддерживаются). **Строго запрещены и заблокированы стартовым инвариантом:** `cached_apps_freezer`, `device_config`, `assisted_gps_enabled` (нужен для 4G SIM), `xy_ext_bootstart1` (автозапуск ZLink), `xyauto_copycanbus_resume` (CAN), **`animator_duration_scale`** (остаётся `1.0`, чтобы не ломать Compose `Animatable`-пружины).

| № | Namespace / Key | Цель | Подтверждённый эффект на Android 9 Pie (`vndk=28`) |
|---:|---|---|---|
| 1 | `global/xy_ext_bootstart0` | `""` | Убирает автозапуск CarScanner (~131.5 MiB Cached + BLE GATT); запуск по иконке сохранён |
| 2 | `system/CURNAVIAPP` | `ru.yandex.yandexmaps` | Привязывает аппаратную кнопку `NAVI` к Яндекс Картам *(только если пакет установлен и включён)* |
| 3 | `system/bt_pair_ssp_auto` | `0` | Останавливает 15-секундный шторм рестартов Bluetooth (`BTSuite`), стабилизирует OBD BLE и A2DP |
| 4 | `system/boot_xyapkstart` | `0` | Отключает OEM-автозапуск FM-радио при старте/выходе из сна (экономит ~48.5 MiB `GalaRadio`) |
| 5 | `system/boot_xyapk_class` | `""` | Очищает сохранённый класс автозапуска (`com.acloud.stub.extradio.QtActivity`) |
| 6 | `system/boot_xyapk` | `""` | Очищает сохранённый пакет автозапуска |
| 7 | `global/wifi_wakeup_enabled` | `0` | Отключает фоновые пробуждения Wi-Fi |
| 8 | `global/wifi_networks_available_notification_on` | `0` | Отключает фоновый поиск открытых Wi-Fi сетей |
| 9 | `global/ble_scan_always_enabled` | `0` | Останавливает непрерывное фоновое BLE-сканирование (вкл. GMS); прямой OBD BLE GATT не затрагивается |
| 10 | `global/network_recommendations_enabled` | `0` | Останавливает фоновые пробы GMS Wi-Fi scorer без скрытия пункта в Settings |
| 11 | `global/network_scoring_ui_enabled` | `0` | Отключает UI оценки сетей |
| 12 | `global/upload_apk_enable` | `0` | Останавливает фоновую отправку APK в Play Protect (Play Store и `package_verifier_enable=1` сохранены) |
| 13 | `global/send_action_app_error` | `0` | Отключает глобальный запрос отправки отчётов об ошибках |
| 14 | `secure/send_action_app_error` | `0` | Отключает системный запрос отправки отчётов об ошибках |
| 15 | `secure/screensaver_enabled` | `0` | Отключает Android Daydream screensaver |
| 16 | `secure/screensaver_activate_on_dock` | `0` | Отключает запуск screensaver в док-режиме |
| 17 | `global/network_watchlist_enabled` | `0` | Отключает ежедневные отчёты `NetworkWatchlistService` |
| 18 | `secure/spell_checker_enabled` | `0` | Отключает binder-сервис проверки орфографии при фокусе клавиатуры |
| 19 | `global/window_animation_scale` | `0.5` | Ускоряет в 2× оконные переходы WindowManager на PowerVR GE8320 (обратимо) |
| 20 | `global/transition_animation_scale` | `0.5` | Ускоряет в 2× переключение Activity `~350 мс → ~175 мс` (`animator_duration_scale` не трогается) |

### 5.2. Опциональные обратимые ключи `03-debloat.ps1` (поддерживаются в `Preview` / `ApplySafe` / `Rollback`)

- **`-ApplyBackgroundLockdown`** *(никогда не ограничивает `ru.yandex.yandexmaps`, `ru.yandex.music`, `com.zjinnova.zlink`, `tools.hulauncher` — проверяется стартовым инвариантом; примечание: на Android 9 Pie `am set-standby-bucket rare` приостанавливается при питании от 12В ACC/AC, поэтому основное немедленное ограничение фона обеспечивают `cmd appops` и `deviceidle whitelist`)*:
  - `ru.vk.store`: `deviceidle whitelist -`, `standby-bucket rare`, AppOps `START_FOREGROUND` / `RUN_IN_BACKGROUND` / `RUN_ANY_IN_BACKGROUND` / `WAKE_LOCK` = `ignore`, `COARSE_LOCATION` = `deny` (последним по правилам switched-ops в Pie) — экономит `40–50 MiB` B Services и убирает 2-с GPS-цикл.
  - `ru.kinopoisk` и `com.vk.vkvideo`: `standby-bucket rare` + `RUN_ANY_IN_BACKGROUND ignore` — убирает фоновый спавн `:passport`/`:AppMetrica` (~35.6 MiB); **сами пакеты никогда не отключаются**, воспроизведение на переднем плане работает на 100%.
  - `com.ovz.carscanner.rustore`: **только** `standby-bucket rare` (AppOps не трогаются, чтобы не мешать активной OBD BLE-сессии).
- **`-SwitchToAospIme`**: проверяет, что `com.android.inputmethod.latin` установлен и включён, переключает `default_input_method` на `com.android.inputmethod.latin/.LatinIME`, подтверждает активность и лишь затем отключает `com.google.android.inputmethod.latin` (`−40..93 MiB` `Perceptible` RAM). `Rollback` сначала включает Gboard, затем возвращает исходный IME.
- **`-OptimizeDailyApps`**: запускает `cmd package compile -m speed-profile -f` на установленных повседневных приложениях и OEM-сервисах (`tools.hulauncher` с встроенным `baseline.prof`, `ru.yandex.yandexmaps`, `ru.yandex.music`, `com.zjinnova.zlink`, `com.ovz.carscanner.rustore`, `ru.kinopoisk`, `com.android.inputmethod.latin`, `com.bumblebee.remindeasy`, `com.acloud.stub.extradio`, `com.android.bluetooth`; примечание: для непрофилированных OEM APK без `.prof` `speed-profile` компилирует только собранные ART-профили, тогда как для `tools.hulauncher` компилирует встроенный `baseline.prof`); откат через `cmd package compile --reset`.

### 5.3. Категория A — SAFE TO DISABLE (ровно **24 пакета**, жёсткий allowlist `03-debloat.ps1`)

Откат для любого пакета: `adb shell pm enable --user 0 <package>`.

| № | Пакет | Расположение / заметки | Влияние в дампе | Обоснование безопасности и оговорки |
|---:|---|---|---|---|
| 1 | `com.google.android.googlequicksearchbox` | `/data/app/...` (`UPDATED_SYSTEM_APP`, `tgt=36`) | **74.0 MiB** `Cached` (`:interactor`), `BOOT`, 2 будильника, связь с GMS `PersistentApiService` | Поиск/Ассистент Google (не IME). *Оговорка:* отключает системный голосовой ввод Google (`voice_recognition_service`); голосовой поиск внутри Яндекс Карт работает независимо |
| 2 | `com.xyauto.theme` | `/system/app/PveThemeSetting` (`uid=1000`) | **10.4 MiB** `B Services` (`AppListService`), `BOOT`/WorkManager | Обслуживает только выбор тем/списка программ штатного Launcher (`startService` возвращает `null` безопасно); НЕ управляет `theme_mode` |
| 3 | `com.android.calllogbackup` | `/system/priv-app/CallLogBackup` | **3.4 MiB** `Cached` | Облачный бэкап журнала звонков; не нужен на ГУ |
| 4 | `com.xyauto.android.autotest` | `/system/app/AutoTest` (`uid=1000`, `DEBUGGABLE`) | Idle (3 QC-сервиса) | Заводской тест контроля качества XYAuto |
| 5 | `com.example` | `/system/app/AutoDialer` | Idle (1 activity) | Заводская тестовая заглушка автонабора |
| 6 | `com.xyauto.screensaver` | `/vendor/app/screensaver` (`uid=1000`, `tgt=34`) | Idle | Штатная заставка простоя; не используется с нашим лаунчером |
| 7 | `com.xyauto.wallpaper` | `/vendor/app/WallpaperChooser` (`tgt=30`) | Idle (0 экспортируемых компонентов) | Заглушка выбора обоев |
| 8 | `com.xy.lockscreen` | `/system/app/LockScreen` | Idle (1 activity) | Ярлык блокировки экрана |
| 9 | `com.android.bookmarkprovider` | `/system/app/BookmarkProvider` | Idle | Провайдер закладок AOSP-браузера |
| 10 | `com.android.providers.partnerbookmarks` | `/system/app/PartnerBookmarksProvider` | Idle | Провайдер партнёрских закладок |
| 11 | `com.android.emergency` | `/system/priv-app/MtkEmergencyInfo` | Idle | Медкарта экрана блокировки |
| 12 | `com.android.sharedstoragebackup` | `/system/priv-app/SharedStorageBackup` | Idle | Облачный агент бэкапа общего хранилища |
| 13 | `com.android.wallpaperbackup` | `/system/app/WallpaperBackup` (`uid=1000`) | Idle | Облачный агент бэкапа обоев (активен `LocalTransport`) |
| 14 | `com.google.android.printservice.recommendation` | `/system/app/GooglePrintRecommendationService` | Idle | Поиск Wi-Fi принтеров |
| 15 | `com.google.android.onetimeinitializer` | `/system/priv-app/GoogleOneTimeInitializer` | `BOOT` | Однократный инициализатор после OOBE |
| 16 | `com.google.android.partnersetup` | `/data/app/...` (`UPDATED_SYSTEM_APP`, `tgt=36`) | `BOOT` | Партнёрская заглушка Google RLZ |
| 17 | `com.google.android.feedback` | `/system/priv-app/GoogleFeedback` | Idle | UI отправки отчётов о сбоях в Google |
| 18 | `com.google.android.apps.restore` | `/system/priv-app/GoogleRestore` | Idle | Мастер переноса данных Google |
| 19 | `com.google.android.backuptransport` | `/system/priv-app/GoogleBackupTransport` | Idle | Не используется (`backup_transport=LocalTransport`) |
| 20 | `com.google.android.syncadapters.calendar` | `/system/app/GoogleCalendarSyncAdapter` | Idle | Убирает пробуждения `MtkCalendarProvider` |
| 21 | `com.google.android.syncadapters.contacts` | `/system/app/GoogleContactsSyncAdapter` | `BOOT` | BT HFP использует `com.android.bluetooth/...BluetoothContactsProvider`, а не Google-синхронизацию |
| 22 | `com.android.internal.display.cutout.emulation.corner` | `/vendor/overlay/DisplayCutoutEmulationCorner` | Idle | Оверлей эмуляции выреза экрана (для разработчиков) |
| 23 | `com.android.internal.display.cutout.emulation.double` | `/vendor/overlay/DisplayCutoutEmulationDouble` | Idle | Оверлей эмуляции выреза экрана |
| 24 | `com.android.internal.display.cutout.emulation.tall` | `/vendor/overlay/DisplayCutoutEmulationTall` | Idle | Оверлей эмуляции выреза экрана |

### 5.4. Категория B — OPTIONAL / НА УСМОТРЕНИЕ ВОДИТЕЛЯ (НЕ отключаются автоматически)

Скрипт `03-debloat.ps1` **никогда** не отключает пакеты Категории B в базовом `-Mode ApplySafe` (единственное явное opt-in исключение — Gboard при `-SwitchToAospIme` после подтверждения AOSP IME):

1. **Стек 360° AVM (2 пакета — защищены жёстким Deny-Guard):** `com.baony.avm360` (`54.6 MiB Perceptible` + `0ms` GPS + ~36% CPU), `com.pve.xy360view`. Отключать **только** через **Настройки автомобиля (`com.xyauto.Settings`) → Заводские настройки (PIN `8888`) → 360 AVM OFF**, иначе `init` повторно включает пакет при загрузке (`persist.xy.dvr.360.state=true`).
2. **Google Play и GMS (6 пакетов):** `com.android.vending`, `com.google.android.gms`, `com.google.android.gsf`, `com.google.android.gms.policy_sidecar_aps`, `com.google.android.configupdater`, `com.google.android.verifier`.
3. **Поиск в Настройках (1 пакет):** `com.android.settings.intelligence` (отключение ломает поиск в Settings).
4. **Клавиатура Gboard (1 пакет):** `com.google.android.inputmethod.latin` (`43.8–118 MiB Perceptible`) — обратимо переводится на AOSP IME через `-SwitchToAospIme`.
5. **Потребительские приложения Google (3 пакета):** `com.google.android.gm`, `com.google.android.youtube`, `com.google.android.tts`.
6. **Штатные USB-медиаплееры и галереи (6 пакетов):** `com.acloud.stub.localmusic`, `com.acloud.stub.video`, `com.acloud.xy.search` (`GalaProvider`, `FLAG_PERSISTENT` — не отключать: продолжает работать в Pie даже при `disabled-user`!), `com.android.gallery3d`, `com.mediatek.gallery.op01`, `com.android.soundrecorder`.
7. **Клиентские заглушки сотовой связи/SIM (11 пакетов):** **`com.android.dialer`** (`FLAG_PERSISTENT`, в Deny-Guard), **`com.android.messaging`** (в Deny-Guard), `com.android.contacts`, `com.android.cellbroadcastreceiver`, `com.android.simappdialog`, `com.android.smspush`, `com.mediatek.callrecorder`, `com.android.stk`, `org.simalliance.openmobileapi.service`, `org.simalliance.openmobileapi.uicc1terminal`, `org.simalliance.openmobileapi.uicc2terminal`.
8. **Контроль ручника и ТВ (2 пакета):** **`com.xy.brakecheck`** (в Deny-Guard), `com.teamsmart.videomanager.tv`.
9. **Приложения водителя (6 пакетов):** `ru.yandex.yandexmaps`, `ru.yandex.music`, `com.ovz.carscanner.rustore` (убран автозапуск; опционально `standby-bucket rare`), `ru.vk.store` и `com.vk.vkvideo` (опциональный `-ApplyBackgroundLockdown`), **`ru.kinopoisk` (никогда не отключается — в жёстком Deny-Guard; при явном `-ApplyBackgroundLockdown` ограничивается только фон `standby-bucket rare` + `RUN_ANY_IN_BACKGROUND ignore` с полным сохранением просмотра на переднем плане)**.

### 5.5. Категория C — DO NOT TOUCH (КРИТИЧНО — **82 базовых пакета + 7 явных гардов = 89 в `$DenyGuardPackages`**)

Все **89 пакетов** в `$DenyGuardPackages` (`82` Кат. C + `ru.kinopoisk`, `com.baony.avm360`, `com.pve.xy360view`, `com.xy.brakecheck`, `com.android.dialer`, `com.android.messaging`, `tools.hulauncher`) заблокированы жёстким Deny-Guard и никогда не могут быть отключены:

- **4 исходно отключённые системные заглушки (сохранять как есть, `Rollback` их тоже не трогает):**
  `com.google.android.apps.maps`, `com.google.android.apps.work.oobconfig`, `com.google.android.ims`, `com.google.android.webview` *(активный WebView — `com.android.chrome`)*.
- **1 скрытый legacy-пакет:**
  `com.android.fmradio`.
- **22 пакета XYAuto / AutoChips (аудио, радио, BT, CAN/MCU, нижняя панель, ZLink, резервный HOME):**
  `com.acloud.stub.extradio` (`GalaRadio`), `com.autochips.bluetooth` (`BTSuite`), `com.android.bluetooth` (`MtkBluetooth`), `com.bumblebee.remindeasy` (нижний навбар `54 MiB`), `com.xyauto.services`, `com.xyauto.Settings`, `com.xyauto.sysconfig`, `com.xyauto.dspSetting`, `com.xygala.pvcanset`, `com.kyhero.car.myhost`, `com.kyhero.car.myhost2`, `com.example.tmedia` (`CopyCanbus`, `uid=1000` — критичен для CAN!), `com.autochips.dvrmipi2` (`BackCarService`, камера заднего вида), `com.autochips.quickbootmanager`, `com.zjinnova.zlink`, `com.xy.zlinkactivationcode`, `com.android.launcher` (**обязательный аварийный HOME!**), `com.acloud.stub.logoselector`, `com.pve.naviguide`, `com.pve.apsbridge`, `com.pve.appsetting`, `com.pve.installapk`.
- **55 системных пакетов Android Core, WebView, Telephony Core и MTK GNSS/BSP:**
  `android`, `android.auto_generated_rro__`, `android.ext.services`, `android.ext.shared`, `com.google.android.ext.services`, `com.google.android.ext.shared`, `com.android.systemui`, `com.android.systemui.theme.dark`, `com.android.settings`, `com.android.providers.settings`, `com.android.providers.downloads`, `com.android.providers.downloads.ui`, `com.android.providers.media`, `com.android.providers.calendar`, `com.android.providers.contacts`, `com.android.providers.blockednumber`, `com.android.providers.userdictionary`, `com.android.providers.telephony`, `com.android.shell`, `com.google.android.packageinstaller`, `com.android.defcontainer`, `com.android.chrome` (**активный системный WebView-провайдер!**), `com.android.inputmethod.latin` (резервная клавиатура), `com.android.inputdevices`, `com.android.keychain`, `com.android.certinstaller`, `com.android.captiveportallogin`, `com.android.companiondevicemanager`, `com.android.htmlviewer`, `com.android.pacprocessor`, `com.android.proxyhandler`, `com.android.se`, `com.android.statementservice`, `com.android.storagemanager`, `com.android.vpndialogs`, `com.android.wallpapercropper`, `com.android.wallpaperpicker`, `com.android.documentsui`, `com.android.externalstorage`, `com.android.location.fused`, `com.android.phone`, `com.android.server.telecom`, `com.android.mms.service`, `com.android.carrierconfig`, `com.android.carrierdefaultapp`, `com.mediatek.simprocessor`, `com.mediatek`, `com.mediatek.location.lppe.main`, `com.mediatek.location.mtknlp` (`network` location overlay!), `com.mediatek.nlpservice`, `com.mediatek.ygps`, `com.mediatek.lbs.em2.ui`, `com.mediatek.miravision.ui`, `com.mediatek.engineermode`, `com.mediatek.filemanager`.

*(Контрольная сумма живого среза YT5760B: **24 Кат. A allowlist + 89 Deny-Guard + 32 оставшихся Кат. B = 145 пакетов**, `Allowlist(24) ∩ DenyGuard(89) == ∅`, 0 дубликатов.)*
