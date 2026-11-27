# Стенд, безопасная прошивка и деблоат YT5760B (`tools/bench/`)

> **Назначение документа:** пошаговое руководство по безопасному переносу **DriveDeck OS 3.0 (`tools.hulauncher`)** на референсное головное устройство **YT5760B** на столе (через ADB), обязательной проверке **Gate-0** против Pie-спуфинга до переключения `HOME`, обратимому деблоату по проверенной матрице **143 / 143 пакетов** и снятию живой диагностики.

---

## 1. Подтверждённый аппаратный паспорт YT5760B (по сырым дампам ГУ)

Данные подтверждены непосредственно по системным дампам устройства (`getprop`, `memory.txt`, `display.txt`, `package-manager.txt`, `processes-wifi-continue.txt`, `settings-*.txt`, `location.txt`, `bluetooth-manager.txt`) и дизассемблированным `GalaRadio.apk` / `BTSuite.apk` / `Launcher.apk`:

| Компонент | Подтверждённый факт на железе | Маркетинг / OEM-спуфинг | Практический вывод для стенда |
|---|---|---|---|
| **Платформа / SoC** | AutoChips **`AC8259SV`** (`ac8257`, `armeabi-v7a` 32-bit, 8 ядер) | YT5760B 8-Core | Собираем только `armeabi-v7a` (без `arm64-v8a` / `x86`) |
| **Ядро ОС (Pie-спуфинг!)** | **Настоящий Android 9.0 Pie**: `ro.build.id=PPR1.180610.011`, `ro.vndk.version=28`, `first_api_level=28`, **`PackageManager Database versions: sdkVersion=28`** (после `boot_count=135`), `com.android.bluetooth` `versionName=9`, 13 binder-сервисов A10 отсутствуют | `ro.build.version.sdk=29`, `release=10.0`, `sysinfo_android_verno=13` | **Обязателен Gate-0 Smoke Test ДО переключения HOME**; запрещено использовать `cmd role` (его нет в Pie) и `dumpsys meminfo --short` (для глобальной сводки RAM на Pie использовать обычный `dumpsys meminfo`, а флаг `-s` — только точечно для одного процесса `dumpsys meminfo -s <pkg>`, без медленного по-процессного IPC); для смены HOME использовать только `cmd package set-home-activity` |
| **Оперативная память (RAM)** | Реальная **3.0 GiB DRAM** (`ro.vendor.mtk_config_max_dram_size=0xc0000000`), доступно системе **~2.76 GiB** (`2 877–2 915 MiB` — двойная проверка по `CommitLimit/SwapTotal` и `Total − Lost RAM`), **`ro.config.low_ram=true`**, `heapgrowthlimit=128m`, ZRAM `134 MiB phys / 361.6 MiB swap` | `MemTotal: 8 GB` (`Lost RAM ~5.51 GiB`) | Строгая дисциплина PSS (`LruCache` тайлов `9 МБ`, `inBitmap`-пул, `64×64` кэш иконок, отсутствие `WebView`), обязательный ART `speed-profile` |
| **Накопитель (Flash)** | **64 GB eMMC** (`vold.atc.emmc_total_size=122126336` секторов ≈ `58.2 GiB`), `pm.dexopt.install=speed-profile` | `256 GB` | Zero-copy `FileChannel.transferTo` + SQLite `mmap_size=8MB` (встроенная БД) / `0` (внешний `/sdcard` против `SIGBUS`), без лишнего `fd.sync()` |
| **Экран и плотность** | Реальная физическая панель **`1280×720 @ 60 Hz, 160 dpi`** (`dumpsys display`); рабочий UI viewport в `Launcher` — `1280×720 @ 213 dpi` (`961.5 × 480.75dp`, `~414.75dp` net над 82px-панелью `com.bumblebee.remindeasy`) | `wm size 2000×1200` (OEM-подмена) | Не доверять `wm size` как физическому разрешению матрицы; проверять реальный зазор над панелью EasyRemind по `gate0.png` |
| **Безопасность / ADB** | `ro.debuggable=1`, SELinux `Permissive`, `verifiedbootstate=green`, shell `uid=2000` (без root) | — | Доступен `pm disable-user --user 0`, `cmd package`, `cmd notification allow_listener`, `adb pull` системных APK/библиотек |
| **Тюнер / Звук / CAN** | `GalaRadio` (`com.acloud.stub.extradio`, `targetSdk=32`, строки `NXP6856`, `radio_area=1`), `BTSuite` (`com.autochips.bluetooth`) + `MtkBluetooth` (`com.android.bluetooth`, AutoChips AVRCP + `BluetoothMediaBrowserService`), `Headlamp` / `Lamplet_state` (`1=Day, 2=Night` в `Settings.System`, а extra в `xy.xygala.lamplet` — `0=Day, 1=Night`) / `theme_mode` | — | Подтверждено вживую: холодный headless-старт FM требует `startForegroundService()` первым на API ≥ 26 (`RadioService.onCreate()` вызывает `startForeground(1, notif)` и берёт `AUDIOFOCUS_GAIN` без ANR) |

---

## 2. Инструментарий стенда (`tools/bench/`, PowerShell 5.1+)

Все 5 скриптов совместимы с предустановленным в Windows **PowerShell 5.1+** (без синтаксиса PS 7, без бинарного повреждения PNG через `exec-out`, без деструктивных значений по умолчанию). Каталоги `tools/bench/backups/` и `tools/bench/logs/` добавлены в `.gitignore`, чтобы живые дампы магнитолы никогда не попадали в Git.

| Скрипт | Назначение | Ключевые гарантии безопасности |
|---|---|---|
| [`tools/bench/bench-common.ps1`](../tools/bench/bench-common.ps1) | Общая библиотека | Автопоиск `adb.exe` (`..\..\.android-sdk\...` → `ANDROID_HOME` → `PATH`); автовыбор устройства **только** при ровно 1 онлайн-USB `device` (TCP и заблокированные цели отклоняются); POSIX-экранирование ключей `settings get`; точный парсер пакетов по regex `^package:([A-Za-z0-9_.]+)$`; бинарно-безопасные скриншоты (`screencap -p /data/local/tmp/bench_screen.png` → `adb pull` → `rm -f`); баннер проверки Pie-спуфинга (`ro.build.id` vs `ro.build.version.sdk` vs `dumpsys package sdkVersion`) |
| [`tools/bench/Bench.Tests.ps1`](../tools/bench/Bench.Tests.ps1) | Офлайн-тесты Pester 6.2.0 | **19/19 PASS** без ADB: проверка `Format-WinArg`, `Format-PosixSingleQuoted`, `Test-ForbiddenAdbSerial`, `Test-TcpAdbSerial`, `Parse-PackageListLines`, замоканного `Get-AndroidSettingValue`, инварианта `Allowlist(24) ∩ DenyGuard(89) == ∅`, `Assert-PackageSafeToDisable`, `Get-LivePssByPackage` и `Test-SettingsMutationSucceeded` |
| [`tools/bench/01-backup.ps1`](../tools/bench/01-backup.ps1) | Полный пре-бэкап до любых изменений | Сохраняет в `tools/bench/backups/<yyyyMMdd-HHmmss>/`: `prev-launcher.apk` + SHA-256 + `dumpsys package tools.hulauncher` + нефатальный `run-as`, `HOME`-резолвер, `enabled_notification_listeners`, `default_input_method`, `dumpsys display`, `wm size`/`density`, `pm list packages -f -u/-e/-d`, `settings list system/global/secure`, `getprop`, `dumpsys meminfo`, `dumpsys location`. С ключом `-PullRomBinaries` выгружает `framework.jar`, `libRadioInterface.so`, `XyautoServices.apk`, `XyautoSettings.apk`, `PvCanset.apk`, `CanBus1.apk`, `MtkBluetooth.apk` в `rom-binaries/` |
| [`tools/bench/02-install-and-smoke.ps1`](../tools/bench/02-install-and-smoke.ps1) | Установка + обязательный Gate-0 Smoke Test | Сверка SHA-256 с `out/apk-sha256.txt`; требует свежий бэкап (без `-Force`); отключает `verifier_verify_adb_installs`; `adb install -r -d` (на `INSTALL_FAILED_UPDATE_INCOMPATIBLE` **останавливается** без `-AllowUninstall`); выдаёт GPS/Storage и `MediaNotificationListener`; прогоняет **Gate-0** (`am start -W -S`, 4 с, проверка процесса и `logcat -b crash -b main -b system` на `FATAL EXCEPTION` / `NoClassDefFoundError` / `NoSuchMethodError` / `AndroidRuntime`, `gate0.png`, нефатальный `uiautomator dump`). На FAIL **не трогает HOME** и печатает точную команду отката. Только при PASS + `-SetDefaultHome` вызывает `cmd package set-home-activity` (не `cmd role`!), проверяет `com.bumblebee.remindeasy` и компилирует `speed-profile` |
| [`tools/bench/03-debloat.ps1`](../tools/bench/03-debloat.ps1) | Обратимый деблоат (`Preview` / `ApplySafe` / `Rollback`) | Режим по умолчанию — безопасный `Preview` (0 изменений). Жёсткий allowlist = **ровно 24 пакета Кат. A**; жёсткий **Deny-Guard** = **89 пакетов** (все 82 пакета Кат. C + `ru.kinopoisk`, `com.baony.avm360`, `com.pve.xy360view`, `com.xy.brakecheck`, `com.android.dialer`, `com.android.messaging`, `tools.hulauncher`; самопроверка `allowlist ∩ deny-guard == ∅` при старте до обращения к ADB). В `ApplySafe` **до любых изменений** пишет `tools/bench/backups/debloat-rollback-<ts>.json`, отключает только реально включённые пакеты allowlist, проверяет `pm list packages -d`, печатает `dumpsys meminfo` до/после. В `Rollback` автовыбор сначала фильтрует манифесты по совпадению серийника `$deviceSerial`, проверяет серийник, включает **только** отключённые скриптом пакеты и восстанавливает настройки, никогда не трогая 4 исходно отключённых системных заглушки |
| [`tools/bench/04-diag-and-hotfix.ps1`](../tools/bench/04-diag-and-hotfix.ps1) | Живой сбор диагностики и пробы | Сохраняет в `tools/bench/logs/<ts>-<Tag>/`: `screencap.png`, нефатальный `window_dump.xml` (ретрай + `activity-top.txt`), `meminfo-launcher.txt`, `meminfo-summary.txt` (обычный `dumpsys meminfo`), `gfxinfo.txt` (`framestats`), фильтрованный `logcat`, `hardware-state.txt` (`Headlamp`, `Lamplet_state`, `theme_mode`, `radio_area`, `DebugService`, `CURNAVIAPP`, `enabled_notification_listeners`, `media_session`, `location`). Опционально: `-ColdStartBench` (3× `force-stop` + `am start -W`) и `-RadioProbe` (FGS-first `am start-foreground-service` с фоллбэком на `am startservice` для обоих шагов: `isplay=1` и `method_setFreq=102300`, с захватом `-b crash -b main -b system` и живой проверкой `pidof` + `dumpsys activity services` + `dumpsys audio` `GAIN`, работающей даже при системном `persist.log.tag=FATAL`) |

---

## 3. Пошаговый сценарий прошивки на столе (Playbook)

Все команды выполняются из корневого каталога репозитория `lacetti-drive-os`:

### Шаг 1. Полный бэкап + выгрузка OEM-бинарников ROM
```powershell
powershell -ExecutionPolicy Bypass -File .\tools\bench\01-backup.ps1 -PullRomBinaries
```
- Проверьте в выводе **баннер Pie-спуфинга** (`ro.build.id` / `ro.build.version.sdk` vs `dumpsys package sdkVersion`) и наличие `prev-launcher.apk` + `rom-binaries/framework.jar` и `libRadioInterface.so`.

### Шаг 2. Установка APK и Gate-0 Smoke Test (БЕЗ переключения HOME!)
```powershell
powershell -ExecutionPolicy Bypass -File .\tools\bench\02-install-and-smoke.ps1
```
- Откройте сохранённый скриншот `tools\bench\logs\<ts>-gate0\gate0.png` и убедитесь визуально:
  1. Лаунчер отрисовался чисто без чёрного экрана, `NoClassDefFoundError` и `AndroidRuntime` в `gate0-logcat.txt`.
  2. Карта Сибири отрисована корректно, нижняя панель `com.bumblebee.remindeasy` не перекрывает элементы управления.
- **Если Gate-0 упал:** HOME не изменён. Выполните напечатанную скриптом команду отката на `prev-launcher.apk`, а для анализа причины используйте выгруженный на Шаге 1 `rom-binaries/framework.jar`.

### Шаг 3. Назначение лаунчером по умолчанию + ART `speed-profile`
Запускайте **только после визуального подтверждения `gate0.png`**:
```powershell
powershell -ExecutionPolicy Bypass -File .\tools\bench\02-install-and-smoke.ps1 -SetDefaultHome
```
- Скрипт повторно пройдёт Gate-0, выполнит `cmd package set-home-activity tools.hulauncher/.MainActivity`, проверит `resolve-activity` и живой процесс `com.bumblebee.remindeasy`, затем скомпилирует встроенный `baseline.prof` командой `cmd package compile -m speed-profile -f tools.hulauncher`.

### Шаг 4. Предпросмотр и обратимый безопасный деблоат (24 пакета Кат. A)
```powershell
# 1) Только чтение — посмотреть, что реально включено и сколько PSS занимает:
powershell -ExecutionPolicy Bypass -File .\tools\bench\03-debloat.ps1 -Mode Preview

# 2) Применить строго 24 пакета Кат. A + 3 безопасные настройки (создаст debloat-rollback-<ts>.json ДО изменений):
powershell -ExecutionPolicy Bypass -File .\tools\bench\03-debloat.ps1 -Mode ApplySafe -ApplySafeSettings
```
- После `ApplySafe` проверьте: «Настройки автомобиля» (`com.xyauto.Settings`) открываются чисто (после отключения `com.xyauto.theme`), кнопка `NAVI` открывает Яндекс Карты, Car Scanner запускается по тапу, но больше не стартует сам при включении ГУ.

### Шаг 5. Живая диагностика, замер холодного старта и проба FM-радио
```powershell
# Общий срез + 3x cold-start benchmark:
powershell -ExecutionPolicy Bypass -File .\tools\bench\04-diag-and-hotfix.ps1 -Tag post-debloat -ColdStartBench

# Проверка GalaRadio (FGS-first start-foreground-service с фоллбэком на startservice: isplay=1 + 102.3 МГц):
powershell -ExecutionPolicy Bypass -File .\tools\bench\04-diag-and-hotfix.ps1 -Tag fm-probe -RadioProbe -LogSeconds 10
```

### Живые замеры стенда на YT5760B (Pre-Departure Verified, `speed-profile`) и замеры До / После (сборка `3c67574a...540b`)

| Метрика | Legacy v2.1 / До Audit v2 | DriveDeck OS 3.0 (Pre-Departure Verified, zero-FBO) | Результат |
|---|---:|---:|---|
| **Gate-0 + Холодный `adb reboot`** | — | PASS (`0` крашей за полный прогон 22 приложений, всех 3 скинов, 9-виджетных раскладок, E2E Android AppWidget, всех вкладок Кастомайзера, FM/BT/Media и холодного `adb reboot` прямо в `HOME`; Pie-спуфинг `SDK=29` / `PM=28`) | `HOME = tools.hulauncher/.MainActivity` |
| **Лаунчер PSS (`dumpsys meminfo`)** | `143.6 MiB` (legacy) / `57.4 MiB` (до FBO-фикса) | **`33.68 MiB`** (`34 492 KB` foreground / **`30.78 MiB`** `31 516 KB` bg, `Swap PSS: 0 KB`, `WebViews: 0` после ребута); на эталонном эмуляторе Phase 3 оптимизации снизили Settled Idle PSS ещё на **`−26.0%`** (`49.6 → 36.7 MiB`, потоки `35 → 28`) | **−76%..−78% RAM** vs legacy + ещё **−26%** PSS |
| **Холодный старт (`am start -W`)** | — | **`552 / 636 ms`** (средн. `594 ms`, `speed-profile` на YT5760B); Phase 3 на эмуляторе: медиана **`860 → 545 ms` (`−36.6%`)**, первый старт `pm clear` **`1 620 → 738 ms` (`−54.4%`)** | Pure-DEX (`0` `.so`, `classes.dex` `2 359 304 Б`) |
| **GPU `Scratch RenderTarget` (`gfxinfo`)** | `154` entries (`8.44 MB`), GPU `15.86 MB` | **`0` entries (`0.00 KB`)**, `Layers Total: 0.00 KB`, **`0` Missed Vsync**; Phase 3 на эмуляторе: CPU `p95` **`48 → 16 ms` (`−66.7%`)**, GPU `p95` **`13 → 1 ms` (`−92.3%`)** | **−100% offscreen FBO** |
| **Фоновый `AnimatedRadioBars` (`onStop`)** | ~12 Гц тики в фоне при открытых навигаторах/радио | `31` кадр / 2.5 с в foreground (`0%` jank, `p50=8ms/p90=8ms`) → **`0` кадров / 4.0–5.0 с** в background (`GalaRadio` на экране) → **`31` кадр / 2.5 с** после возврата (`repeatOnLifecycle(STARTED)`) | **0 Гц фон на Main Looper + чистое возобновление** |
| **FM Radio (`GalaRadio` warm + cold + teardown)** | Cold `startService()` терял частоту; `isplay=0` оставлял `RadioService` живым с устаревшим `mIsRadioExtGetFocus` | Cold/Warm/Reverse sync + чистое завершение `RadioService`/`QtActivity` по Mute и потере фокуса (`MAINUI_UPDATE` `KillAppSync` + `xy.fmradio.quit`, пакетно к `com.acloud.stub.extradio`) | Устраняет самопроизвольный старт FM при выезде задним ходом |
| **Предвыездные баги До/После + E2E AppWidget** | AOSP BT `"Not Provided"` + затенение fallback-тегов + цикл `AvrcpMediaParser <-> NavMediaHub`; тайлы оставались в Галерее при обновлении; AppWidget не проверялся E2E | Ациклический `AvrcpMediaParser` (`sanitizeMediaText` + `firstMeaningfulText` + симметричный `isEmptyAospBtStub`); `TileDiskCache` создаёт `.nomedia` и неразрушающе скрывает старые записи `MediaStore` (`media_type=0`); E2E AppWidget bind → `M→L` → cancel → replace → clear | Все фиксы и E2E подтверждены скриншотами До/После и после `adb reboot` |
| **BT-стабильность + `ru.vk.store` + AOSP IME** | 15-с рестарты BT при поиске телефона; `ru.vk.store` в `deviceidle whitelist` + GPS; Gboard `43.8 MiB` | `bt_pair_ssp_auto=0` (`0` рестартов/крашей, стабильный `OBD BLE`); `ru.vk.store` **`0` PID / фоновые appops = `ignore`**; AOSP русская клавиатура (`ЙЦУКЕН`) подтверждена в Chrome | Все твики обратимы (`backups/os-tweaks-rollback-*.ps1`) |

### Устранение самозапуска FM-радио (`GalaRadio`) при начале движения

По JADX-анализу прошивки `GalaRadio.apk` (`com.acloud.stub.extradio`) установлены две причины спонтанного включения FM при трогании с места:
1. **Зомби-процесс `RadioService` после паузы/переключения звука:** стандартный `isplay=0` не останавливал foreground-сервис `RadioService` и оставлял устаревший флаг `mIsRadioExtGetFocus`, из-за чего выход из заднего хода (`xy.android.mcu.backcar.out`), `PHONE_STATE=IDLE`, `ZLink PHONE_CALL_OFF` или `bt_music_pause` мгновенно переключали DSP-мультиплексор на FM. **Исправлено в DriveDeck OS (`RadioController.kt`)**: при нажатии **Mute** или перехвате аудиофокуса (Я.Музыка / BT / ZLink) лаунчер очищает `pendingOemSyncTenths`, инкрементирует `syncGeneration` и отправляет пакетно-ограниченные broadcast-ы на `com.acloud.stub.extradio`:
   - `com.acloud.intent.android.MAINUI_UPDATE` с `extras = ["KillAppSync", "", "?com.acloud.stub.extradio?"]` → вызывает `RadioService.quitApp()` (`scanStop(); closeRadioDevice(); interfaceSetAudioToGps(); killSelf();`);
   - `xy.fmradio.quit` → закрывает остановленный `QtActivity` из стека задач.
2. **OEM-флаг автовозобновления `boot_xyapkstart=1` на YT5760B:** если в системе ранее сохранилось `boot_xyapk_class=com.acloud.stub.extradio.QtActivity`, прошивка сама поднимает `GalaRadio` после пробуждения. Сброс полностью обратим:
```powershell
adb shell "settings put system boot_xyapkstart 0; settings put system boot_xyapk_class ''; settings put system boot_xyapk ''"
```
Живая диагностика состояния `GalaRadio` и аудиофокуса на магнитоле:
```powershell
adb shell "settings get system boot_xyapkstart; settings get system boot_xyapk_class; settings get system xy_voice_index; pidof com.acloud.stub.extradio; dumpsys activity services com.acloud.stub.extradio; dumpsys audio | grep -E 'extradio|Audio Focus|requestAudioFocus'"
```

### Шаг 6. Мгновенный откат (если что-то пошло не так)
```powershell
# Откат деблоата (возвращает ровно то, что отключил 03-debloat.ps1, и исходные настройки):
powershell -ExecutionPolicy Bypass -File .\tools\bench\03-debloat.ps1 -Mode Rollback

# Полный возврат предыдущего лаунчера и штатного HOME:
.\.android-sdk\platform-tools\adb.exe install -r -d .\tools\bench\backups\<ts>\prev-launcher.apk
.\.android-sdk\platform-tools\adb.exe shell cmd package set-home-activity com.android.launcher/com.xyauto.common.activity.MainActivity
```

### Чек-лист живых проверок на стенде (до установки в торпедо)
1. **Холодный старт `GalaRadio` (проверено вживую):** после перезагрузки ГУ тап по кнопке `▶` / пресету FM `102.3` в карточке радио запускает `RadioService` через FGS-first (`startForegroundService()`) без открытия штатного окна `GalaRadio`, берёт `AUDIOFOCUS_GAIN`, включает звук FM и синхронизируется с `setaudiotogps`/`setaudiotoradio`. При желании дополнительно проверить возврат из AM при `method_setFreq(102300)`.
2. **AutoChips AVRCP (треки по BT без `BTSuite`):** подключите телефон по BT A2DP, не открывая `BTSuite`, включите трек — проверьте появление названия/исполнителя и статус `dumpsys media_session` (`BluetoothMediaBrowserService`) + `logcat-filtered.txt`.
3. **Габариты / День-Ночь:** переключите провод ILL / штатную тему и проверьте `hardware-state.txt` (`Headlamp`, `Lamplet_state`, `theme_mode`) и мгновенную реакцию `ContentObserver` в лаунчере.
4. **3D-карта и память:** быстро покрутите/помасштабируйте 3D-карту 15–20 с, затем соберите `04-diag-and-hotfix.ps1 -Tag map-stress` и оцените `gfxinfo.txt` и `meminfo-launcher.txt` (работа `inBitmap`-пула на Android 9 Pie HWUI и SQLite PRAGMAs).
5. **Кандидат стенда `DebugService=0`:** при `Canset_itemStr=No protocol` можно протестировать `adb shell settings put system DebugService 0` + перезагрузка: если `com.kyhero.car.myhost2/.service.DebugService` (`26.3 MiB B Services`) остановится без потери кнопок руля SWC и CAN — оставить; при любом сбое вернуть `settings put system DebugService 1`.

---

## 4. Полная верифицированная матрица деблоата YT5760B (**143 / 143 пакетов**)

> **Честная оценка экономии RAM (без маркетинговых приписок):**
> - Отключение 24 пакетов **Категории A** + очистка `xy_ext_bootstart0 ""` высвобождает **`10.4 MiB` прямого `Used RAM`** (`B Services`: `com.xyauto.theme`) **+** **`208.9 MiB` `Cached` PSS и загрузочной/ZRAM-нагрузки** (`131.5 MiB` автозапуск CarScanner + его 37-минутный фоновый BLE GATT-линк, `74.0 MiB` `googlequicksearchbox:interactor` со связкой GMS `PersistentApiService`, `3.4 MiB` `calllogbackup`), итого **~219.3 MiB суммарного PSS/кэш-давления** плюс снятие 6 `BOOT_COMPLETED`-ресиверов и будильников синхронизации календаря.
> - Крупнейший *опциональный* резерв — стек **360° AVM** (`com.baony.avm360` в Категории B): **`~54.6 MiB` `Perceptible RAM` + непрерывный `0ms` GPS-слушатель + ~36% CPU** — отключается **только в Factory Settings (`8888`)**, если на автомобиле нет комплекта кругового обзора 360°.

### 4.1. Безопасные настройки `settings` (`-ApplySafeSettings`)

| Команда | Исходное значение | Подтверждённый эффект | Точный откат |
|---|---|---|---|
| `settings put global xy_ext_bootstart0 ""` | `com.ovz.carscanner.rustore/crc647a6de7401447064c.MainApplication` | Убирает автозапуск CarScanner (**131.5 MiB Cached**, I/O старта, 37-мин BLE GATT). Приложение продолжает запускаться вручную по иконке | `settings put global xy_ext_bootstart0 "com.ovz.carscanner.rustore/crc647a6de7401447064c.MainApplication"` |
| `settings put system CURNAVIAPP ru.yandex.yandexmaps` | `com.google.android.apps.maps` (отключён) | Привязывает аппаратную кнопку `NAVI` к Яндекс Картам | `settings put system CURNAVIAPP com.google.android.apps.maps` |
| `settings put global verifier_verify_adb_installs 0` | не задано (`null`) | Исключает зависания Play Protect при установке APK по ADB | `settings delete global verifier_verify_adb_installs` |
| *(Только ручная проба на стенде)* `settings put system DebugService 0` | `1` | Кандидат на остановку `CanBus2` (`26.3 MiB B Services`) при `Canset_itemStr=No protocol`; проверять SWC/CAN после ребута | `settings put system DebugService 1` |

### 4.2. Категория A — SAFE TO DISABLE (ровно **24 пакета**, жёсткий allowlist `03-debloat.ps1`)

Откат для любого пакета: `adb shell pm enable --user 0 <package>`.

| № | Пакет | Расположение / заметки | Влияние в дампе | Обоснование безопасности и оговорки |
|---:|---|---|---|---|
| 1 | `com.google.android.googlequicksearchbox` | `/data/app/...` (`UPDATED_SYSTEM_APP`, `tgt=36`) | **74.0 MiB** `Cached` (`:interactor`), `BOOT`, 2 будильника, связь с GMS `PersistentApiService` | Поиск/Ассистент Google (не IME). *Оговорка:* отключает системный голосовой ввод Google (`voice_recognition_service`); голосовой поиск внутри Яндекс Карт работает независимо |
| 2 | `com.xyauto.theme` | `/system/app/PveThemeSetting` (`uid=1000`) | **10.4 MiB** `B Services` (`AppListService`), `BOOT`/WorkManager | Обслуживает только выбор тем/списка программ штатного Launcher (`startService` возвращает `null` безопасно); НЕ управляет `theme_mode`. *Проверить меню Car Settings на стенде* |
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

### 4.3. Категория B — OPTIONAL / НА УСМОТРЕНИЕ ВОДИТЕЛЯ (**37 пакетов**, НЕ входят в автоприменение)

Скрипт `03-debloat.ps1` **никогда** не отключает эти пакеты автоматически:

1. **Стек 360° AVM (2 пакета — ГЛАВНЫЙ ОПЦИОНАЛЬНЫЙ РЕЗЕРВ, если нет комплекта камер 360°; оба дополнительно защищены жёстким Deny-Guard скрипта `03-debloat.ps1`):**
   - `com.baony.avm360` (**`54.6 MiB Perceptible RAM`**, непрерывный **`0ms` GPS-запрос** в `dumpsys location`, **~36% суммарного CPU** с `camhal3lite`/`cameraserver`), `com.pve.xy360view`.
   - **Важная ловушка прошивки:** на старте `init` проверяет `persist.xy.dvr.360.state=true` (`cam.sensor.ic=TP2815`) и принудительно вызывает `pm enable com.baony.avm360`! Поэтому простое `pm disable-user` слетает при перезагрузке.
   - **Правильный порядок отключения (ТОЛЬКО если на Lacetti стоит одна штатная камера заднего вида, без блока 360°):**
     1. Откройте **Настройки автомобиля (`com.xyauto.Settings`) → Заводские настройки (Factory Settings)**.
     2. Введите PIN **`8888`**.
     3. В разделе камеры / 360 AVM переведите переключатель 360° в **Выкл / Off**, сохраните и перезагрузите ГУ (обычная камера заднего вида обслуживается отдельным критическим `com.autochips.dvrmipi2` и продолжит работать).
2. **Google Play и GMS (5 пакетов):** `com.android.vending` (**191.1 MiB** Cached в 3 процессах — является `Required` package verifier!), `com.google.android.gms` (**166.8 MiB** Visible+Cached, `fused` location overlay), `com.google.android.gsf`, `com.google.android.gms.policy_sidecar_aps`, `com.google.android.configupdater`. *(Никогда не отключать `vending`, не выставив предварительно `package_verifier_enable=0` и `verifier_verify_adb_installs=0`.)*
3. **Поиск в Настройках (1 пакет — перенесён из Кат. A):** `com.android.settings.intelligence` (`0 МБ` PSS; отключение ломает строку поиска в Android Settings).
4. **Клавиатура Gboard (1 пакет):** `com.google.android.inputmethod.latin` (**43.8 MiB `Perceptible`**, `BOOT`). Отключать **только после** переключения на резервную клавиатуру: `adb shell ime set com.android.inputmethod.latin/.LatinIME`.
5. **Потребительские приложения Google (3 пакета):** `com.google.android.gm`, `com.google.android.youtube`, `com.google.android.tts`.
6. **Штатные USB-медиаплееры и галереи (6 пакетов):** `com.acloud.stub.localmusic`, `com.acloud.stub.video`, `com.acloud.xy.search` (`5.0 MiB PERSISTENT`, `GalaProvider` — отключать только вместе с GalaMusic/Video), `com.android.gallery3d`, `com.mediatek.gallery.op01`, `com.android.soundrecorder`.
7. **Клиентские заглушки сотовой связи/SIM (11 пакетов):** **`com.android.dialer`** (**20.7 MiB `PERSISTENT`**, пассивный GPS-слушатель — *внесён в жёсткий Deny-Guard скрипта `03-debloat.ps1`*), **`com.android.messaging`** (*внесён в жёсткий Deny-Guard скрипта `03-debloat.ps1`*), `com.android.contacts`, `com.android.cellbroadcastreceiver`, `com.android.simappdialog`, `com.android.smspush`, `com.mediatek.callrecorder`, `com.android.stk`, `org.simalliance.openmobileapi.service`, `org.simalliance.openmobileapi.uicc1terminal`, `org.simalliance.openmobileapi.uicc2terminal`.
8. **Контроль ручника и ТВ (2 пакета):** **`com.xy.brakecheck`** (*внесён в жёсткий Deny-Guard скрипта `03-debloat.ps1`*), `com.teamsmart.videomanager.tv` (SmartTube).
9. **Приложения водителя (6 пакетов):** `ru.yandex.yandexmaps` (`67.9 MiB` `:AppMetrica`), `ru.yandex.music`, `com.ovz.carscanner.rustore` (убран только автозапуск через `xy_ext_bootstart0`, само приложение остаётся), `ru.vk.store`, `com.vk.vkvideo`, **`ru.kinopoisk` (строго не трогается — дополнительно внесён в жёсткий Deny-Guard скрипта `03-debloat.ps1`)**.

### 4.4. Категория C — DO NOT TOUCH (КРИТИЧНО — **82 пакета**, жёсткий Deny-Guard `03-debloat.ps1`)

Все **82 пакета** ниже (+ `ru.kinopoisk`, `com.baony.avm360`, `com.pve.xy360view`, `com.xy.brakecheck`, `com.android.dialer`, `com.android.messaging`, `tools.hulauncher` = **89** в `$DenyGuardPackages`, сверено посимвольно с `packages-full.txt` + скрытый `com.android.fmradio`) заблокированы жёстким Deny-Guard и никогда не могут быть отключены:

- **4 исходно отключённые системные заглушки (сохранять как есть, `Rollback` их тоже не трогает):**
  `com.google.android.apps.maps`, `com.google.android.apps.work.oobconfig`, `com.google.android.ims`, `com.google.android.webview` *(активный WebView — `com.android.chrome`)*.
- **1 скрытый legacy-пакет:**
  `com.android.fmradio`.
- **22 пакета XYAuto / AutoChips (аудио, радио, BT, CAN/MCU, нижняя панель, ZLink, резервный HOME):**
  `com.acloud.stub.extradio` (`GalaRadio`), `com.autochips.bluetooth` (`BTSuite`), `com.android.bluetooth` (`MtkBluetooth`), `com.bumblebee.remindeasy` (нижний навбар `57 MiB`), `com.xyauto.services`, `com.xyauto.Settings`, `com.xyauto.sysconfig`, `com.xyauto.dspSetting`, `com.xygala.pvcanset`, `com.kyhero.car.myhost`, `com.kyhero.car.myhost2`, `com.example.tmedia` (`CopyCanbus`, `uid=1000` — критичен для CAN!), `com.autochips.dvrmipi2` (`BackCarService`, камера заднего вида), `com.autochips.quickbootmanager`, `com.zjinnova.zlink`, `com.xy.zlinkactivationcode`, `com.android.launcher` (**обязательный аварийный HOME!**), `com.acloud.stub.logoselector`, `com.pve.naviguide`, `com.pve.apsbridge`, `com.pve.appsetting`, `com.pve.installapk`.
- **55 системных пакетов Android Core, WebView, Telephony Core и MTK GNSS/BSP:**
  `android`, `android.auto_generated_rro__`, `android.ext.services`, `android.ext.shared`, `com.google.android.ext.services`, `com.google.android.ext.shared`, `com.android.systemui`, `com.android.systemui.theme.dark`, `com.android.settings`, `com.android.providers.settings`, `com.android.providers.downloads`, `com.android.providers.downloads.ui`, `com.android.providers.media`, `com.android.providers.calendar`, `com.android.providers.contacts`, `com.android.providers.blockednumber`, `com.android.providers.userdictionary`, `com.android.providers.telephony`, `com.android.shell`, `com.google.android.packageinstaller`, `com.android.defcontainer`, `com.android.chrome` (**активный системный WebView-провайдер!**), `com.android.inputmethod.latin` (резервная клавиатура), `com.android.inputdevices`, `com.android.keychain`, `com.android.certinstaller`, `com.android.captiveportallogin`, `com.android.companiondevicemanager`, `com.android.htmlviewer`, `com.android.pacprocessor`, `com.android.proxyhandler`, `com.android.se`, `com.android.statementservice`, `com.android.storagemanager`, `com.android.vpndialogs`, `com.android.wallpapercropper`, `com.android.wallpaperpicker`, `com.android.documentsui`, `com.android.externalstorage`, `com.android.location.fused`, `com.android.phone`, `com.android.server.telecom`, `com.android.mms.service`, `com.android.carrierconfig`, `com.android.carrierdefaultapp`, `com.mediatek.simprocessor`, `com.mediatek`, `com.mediatek.location.lppe.main`, `com.mediatek.location.mtknlp` (`network` location overlay!), `com.mediatek.nlpservice`, `com.mediatek.ygps`, `com.mediatek.lbs.em2.ui`, `com.mediatek.miravision.ui`, `com.mediatek.engineermode`, `com.mediatek.filemanager`.

*(Контрольная сумма: **24 Кат. A + 37 Кат. B + 82 Кат. C = 143 / 143**, 0 пропусков, 0 дубликатов.)*
