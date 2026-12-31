# DriveDeck OS

**🇷🇺 Русский** | [🇬🇧 English](README.en.md)

[![Скачивания](https://img.shields.io/github/downloads/pavelcanton/drivedeck-os/total?style=flat-square&label=Скачиваний&color=22C55E)](https://github.com/pavelcanton/drivedeck-os/releases)
[![Релиз](https://img.shields.io/github/v/release/pavelcanton/drivedeck-os?style=flat-square&label=Релиз&color=3B82F6)](https://github.com/pavelcanton/drivedeck-os/releases/latest)
[![Android CI](https://github.com/pavelcanton/drivedeck-os/actions/workflows/ci.yml/badge.svg)](https://github.com/pavelcanton/drivedeck-os/actions/workflows/ci.yml)
[![Android 9+](https://img.shields.io/badge/Android-9%2B%20%28API%2026%2B%29-0F766E?style=flat-square)](https://github.com/pavelcanton/drivedeck-os/releases/latest)
[![Pure-DEX](https://img.shields.io/badge/Pure--DEX-0%20.so%20%7C%20Zero--FBO-6366F1?style=flat-square)](docs/ARCHITECTURE.md)
[![Лицензия: MIT](https://img.shields.io/badge/Лицензия-MIT-64748B?style=flat-square)](LICENSE)

Лёгкий и быстрый открытый лаунчер для Android-магнитол на **Kotlin + Jetpack Compose** — удобная замена тяжёлым штатным оболочкам с рекламой и тормозным WebView. Запускается за доли секунды, работает без интернета, держит плавные 60 fps даже на скромных ГУ с 3 ГБ ОЗУ (спроектирован и обкатан на **YT5760B** / `AutoChips AC8259SV`, `1280×720`) и объединяет на одном экране карту, музыку, радио, OBD-II, погоду и учёт ТО.

> ### Скачать DriveDeck OS `v3.0.5` APK
> **[Скачать последнюю версию в GitHub Releases →](https://github.com/pavelcanton/drivedeck-os/releases/latest)**
> Единый файл `DriveDeck-OS-v3.0.5-armeabi-v7a.apk` (**`16.33 МБ`** / `15.57 MiB`, pure-DEX `0` `.so`). Ставится **прямо поверх прошлых версий** (`tools.hulauncher`) — все настройки, одометр, ТО и пресеты сохраняются.

## Установка за 2 минуты

- **С USB-флешки (без ПК):** скачайте актуальный `DriveDeck-OS-v3.0.5-armeabi-v7a.apk` из **[Releases](https://github.com/pavelcanton/drivedeck-os/releases/latest)**, откройте файл через «Проводник» на магнитоле, разрешите геолокацию при первом запуске и выберите **DriveDeck OS** домашним экраном («Всегда»).
  - *Заметка для YT5760B (`Android 9`, `ro.config.low_ram=true`):* треки Bluetooth AVRCP и кнопки на руле работают сразу; чтобы дополнительно видеть обложки Яндекс Музыки и живые подсказки поворотов Яндекс Навигатора (Android на `low_ram` блокирует ручной тумблер в Настройках), выдайте доступ к уведомлениям по ADB через `02-install-and-smoke.ps1` (см. [настройку через ПК](#оптимизация-магнитолы-yt5760b-через-toolsbench) и [FAQ](docs/USER_GUIDE.md#9-решение-проблем-faq)).
- **Через ПК по ADB (рекомендуется для YT5760B):** готовые обратимые скрипты в [`tools/bench/`](tools/bench/) сделают полный бэкап, установят APK с автопроверкой запуска (Gate-0), выдадут права, включат ART-ускорение и безопасно отключат лишний фоновый хлам за 3 минуты.

## Что внутри для водителя

- **🗺️ Офлайн 3D-карта + маршруты из 2ГИС и Яндекс Карт в 2 касания** — встроенная офлайн-карта Сибири работает без SIM и интернета; быстрый список **8 избранных мест (`★`)** (Дом, Работа, Гараж, Дача, АЗС, СТО) с 1-тап кнопкой **`Дом`** и долгим нажатием на `★` для мгновенного маршрута домой. Из **Яндекс Карт** и **2ГИС** (`2gis.ru`, `dgis://`, включая тексты вроде «Ж/д вокзал» и ссылки маршрутов с `|`) жмите **«Поделиться → На миникарту»** — получите линию маршрута, подсказки манёвров, время прибытия `→ HH:MM` и 5-секундный **«Вернуть»** при случайном сбросе. Онлайн-маршруты строятся через FOSSGIS с автоматическим переключением на резервное зеркало OSRM, а без сети — мгновенно офлайн.
- **🎵 Штатное FM-радио, музыка и 1-тап кнопка `Mute`** — управление встроенным FM-тюнером YT5760B (`GalaRadio`, 4 редактируемых пресета с подписями) без самопроизвольного включения после заднего хода; поддержка **Яндекс Музыки**, **Звука**, **AIMP**, **Poweramp**, **Spotify**, Bluetooth Audio и кнопок на руле; плавный прогресс-бар трека (`0 Гц` в фоне и паузе); **кнопка `Mute` в 1 касание** прямо в шапке экрана (удержание открывает настройки громкости, защиту от громкого старта ГУ и выбор любимых приложений).
- **🔧 Бортовой компьютер OBD-II (BLE), коды ошибок и расход топлива** — выключен по умолчанию и не мешает громкой связи; при включении тихо опрашивает Bluetooth BLE-адаптер по 15 метрикам (ОЖ, АКБ, обороты, скорость в тоннелях, нагрузка, дроссель, коррекция и др.) в 4 готовых пресетах, показывает ошибки **Check Engine** строго в режиме чтения (**OBD Mode 03**, без сброса ЭБУ), объясняет точную причину сбоя подключения (`ObdDiagReason` + кнопка **«Настройки BT»**) и рассчитывает расход топлива (Speed-Density MAP + история заправок).
- **🧭 Журнал поездок, «Где припарковался» и учёт ТО / ОСАГО** — два независимых счётчика **Dual Trip A/B**, офлайн-журнал **30 последних поездок** и автоматическая GPS-метка последней парковки; настраиваемое название авто, точный одометр, умные моточасы и напоминания по замене масла, ГРМ, свечей, тормозной жидкости и окончанию полиса ОСАГО (со сбросом по удержанию `1 с` и кнопкой «Отменить»).
- **❄️ Погода на 5 дней и предупреждение о гололёде** — виджет с честным возрастом кэша и 5-дневным офлайн-прогнозом, предупреждение о гололёде (`❄ Гололёд!`) на сегодня и завтра (включая переохлаждённый дождь/морось до `−12°C`) и автоматическое обновление прогноза при смене города (`> 25 км`).
- **🌗 Автотема День/Ночь, 3 скина и «Ночная трасса» (OLED)** — **Ambient Horizon**, **Teyes Cockpit** и **Night Drive** с настраиваемой сеткой виджетов `S/M/L`, свободным 360° выбором цветов акцента и текста, переключением День/Ночь по габаритам с CAN-шины или по солнцу, раздельной автояркостью и чисто-чёрным экраном «Ночная трасса» без бликов.
- **🛡️ Фоновый Safety Co-Pilot и мягкий Drive-Lock** — звуковой ассистент безопасности (перегрев ОЖ, АКБ, порог скорости, напоминание об отдыхе через 2/3 ч) работает в фоне даже поверх Яндекс Карт и ZLink без перехвата музыки; отключаемый **Drive-Lock** (`≥ 10 / < 5 км/ч`) на ходу мягко скрывает правку виджетов и блокирует клавиатурный ввод, не ограничивая карту, радио, плеер и кнопки вождения.
- **💾 Бэкап настроек, диагностика и чистая вёрстка на любом шрифте** — 2-рядная сетка **«Инструменты автомобиля»** (6 встроенных проверок подсистем, пересканирование SD, экспорт PII-обезличенного отчёта), резервное копирование в `/sdcard/hulauncher/backup.json` (схема v4, ротация `backup.prev.json`, 60-секундный откат), D-pad/TalkBack фокус-кольца (WCAG 2.2) и Zero-Overlap вёрстка при масштабе шрифта `1.0× / 1.3× / 1.5×`.

## Как это выглядит на экране

> **Примечание по скриншотам (`docs/images/*.png`):** все 14 эталонных скриншотов сняты вживую в эмуляторе Android с геометрией YT5760B (`1280×720 @ 213 dpi`, Кемерово GPS, бинарно-безопасный `adb shell screencap -p /data/local/tmp/...` + `adb pull` через [`tools/bench/capture-screenshots.ps1`](tools/bench/capture-screenshots.ps1) с проверкой Zero-FBO `Layers Total = 0.00 KB`). Аппаратные подсистемы ELM327 BLE и штатный FM-тюнер `GalaRadio` проверяются на физическом ГУ YT5760B.

| Ambient Horizon (Ночь, 3D-карта и `★` места) | Ambient Horizon (День, Ceramic UI и `★` места) |
|---|---|
| ![Ambient Horizon Night](docs/images/home-ambient-night.png) | ![Ambient Horizon Day](docs/images/home-ambient-day.png) |

| Маршрут из Яндекс Карт на 3D-миникарте | Избранные места `★` (100% офлайн, до 8 точек) |
|---|---|
| ![Yandex 3D Route Overlay](docs/images/route-yandex-3d.png) | ![Offline Saved Places](docs/images/saved-places-overlay.png) |

| Ambient Horizon (День + OBD-II и Погода) | Teyes Cockpit (Ночь, левая панель и FM) |
|---|---|
| ![Ambient Horizon Day + OBD](docs/images/home-ambient-obd-hybrid.png) | ![Teyes Cockpit](docs/images/skin-teyes-cockpit.png) |

| Night Drive (Ночь, радио, поездка и медиа) | Режим «Ночная трасса» (OLED) |
|---|---|
| ![Night Drive](docs/images/skin-night-drive.png) | ![Night Highway](docs/images/night-highway-oled.png) |

| Меню приложений 5×3 | Настройка скинов и цветов (360° RGB) |
|---|---|
| ![App Drawer](docs/images/app-drawer.png) | ![Customizer](docs/images/customizer-rgb-wheels.png) |

| Звуковой ассистент безопасности (Safety Co-Pilot) | Название авто, ТО, одометр и ОСАГО |
|---|---|
| ![Safety Co-Pilot](docs/images/customizer-safety-copilot.png) | ![Vehicle & Maintenance](docs/images/settings-vehicle-name.png) |

| Выбор датчиков OBD-II (4 пресета) | Настройка кнопок быстрого старта |
|---|---|
| ![OBD-II Picker](docs/images/picker-obd-slots.png) | ![Quick Actions Picker](docs/images/picker-quick-actions.png) |

## Что нового в `v3.0.5` (`versionCode = 9`)

Релиз закрывает **36 подтверждённых находок** глубокого аудита (0 P0, 0 ложных срабатываний) и живой обкатки на Android 9 Pie:
- **Самовосстанавливающиеся иконки меню приложений:** иконки больше не остаются пустыми после закрепления программ, нехватки памяти (`onTrimMemory`), переполнения кэша или обновления приложений.
- **Чистый интерфейс без наплывов при `1.0× / 1.3× / 1.5×`:** исправлены иконка громкости и выравнивание кнопки `Mute`, тач-зоны и заголовок «ПОЕЗДКА» в Night Drive (`>= 44dp`), отступы Weather/Speedometer/OBD-карточек, перекрытия баннеров карты и маскировка верхних кнопок в режиме правки (`56/66 dp`); некритичные тосты прогрева и усталости вынесены вниз и не закрывают шапку и вкладки.
- **Монохромная иконка GPS в статус-баре Android 9 Pie** (вместо белого квадрата), **0 Гц в фоне** для прогресс-бара плеера (`MediaProgressLeaf`), выделенный `HandlerThread` для разбора `RemoteViews` уведомлений и живая PII-обезличенная диагностика **`TelemetryService.dump()`**.
- **Улучшенные маршруты, погода и приватность:** поддержка 2ГИС-ссылок с символом `|`, русских подписей («Ж/д вокзал», «д.12/1») и редиректов `m.maps`/`www` Яндекса; независимый отказ и переключение между зеркалами OSRM (`routing.openstreetmap.de` → `router.project-osrm.org`); автообновление 5-дневного прогноза при переезде `> 25 км` и согласованный риск гололёда при ледяном дожде до `−12°C`; скрытие координат восточнее `90°E` (Красноярск, Иркутск и вся Сибирь) в отчётах поддержки; чтение 2-значных показаний `ATRV` (`12.65V`).
- **Запас Single-DEX увеличен в 4×** (`3 274 564 / 3 300 000 Б`, свободный запас **`25 436 Б` / `24.84 KiB`**) + обновлённый `baseline.prof` (`7 528 Б` / `profm` `910 Б`, `0` dead R8); усилены `build.ps1 -FullVerify` (проверка всех 23 скриптов до публикации APK), CI-контроль `.ps1xml` и паритет Windows-тестов MBTiles.

---

## Оптимизация магнитолы YT5760B через `tools/bench/`

Если у вас магнитола на платформе **YT5760B / AutoChips AC8259 (XYAuto, Android 9 Pie / «Android 10»)**, в папке **[`tools/bench/`](tools/bench/)** лежат готовые PowerShell-скрипты для безопасной установки и ускорения ГУ. Все изменения **на 100% обратимы** и защищены бэкапом.

**USB ADB (автовыбор без `-Serial`)** — работает **только** когда к ПК подключено ровно одно онлайн USB-устройство (`bench-common.ps1` намеренно отказывается автоматически выбирать TCP/Wi-Fi устройства для защиты от случайной прошивки):

```powershell
# 1. Полный бэкап настроек, списка пакетов и текущего лаунчера (обязательно до любых правок)
powershell -ExecutionPolicy Bypass -File .\tools\bench\01-backup.ps1

# 2. Установка APK + безопасная автопроверка запуска (пока без смены домашнего экрана)
#    По умолчанию используется .\out\launcher.apk и проверяется SHA-256 по соседнему apk-sha256.txt;
#    при передаче релизного APK через -ApkPath положите рядом файл apk-sha256.txt с его SHA-256 (или используйте сборку из .\out\)
powershell -ExecutionPolicy Bypass -File .\tools\bench\02-install-and-smoke.ps1 -ApkPath .\out\launcher.apk

# 3. Убедились, что лаунчер открылся красиво — назначаем домашним экраном и ускоряем ART-профилем
powershell -ExecutionPolicy Bypass -File .\tools\bench\02-install-and-smoke.ps1 -ApkPath .\out\launcher.apk -SetDefaultHome

# 4. Предпросмотр очистки (ничего не меняет, просто показывает список из 24 лишних пакетов)
powershell -ExecutionPolicy Bypass -File .\tools\bench\03-debloat.ps1 -Mode Preview

# 5. Безопасная оптимизация: заморозка 24 лишних фоновых пакетов + быстрые системные настройки
#    (радио, Bluetooth, CAN-шина, камера заднего вида, звук и ZLink под жёсткой защитой — не трогаются)
powershell -ExecutionPolicy Bypass -File .\tools\bench\03-debloat.ps1 -Mode ApplySafe -ApplySafeSettings -ApplyBackgroundLockdown
```

**Wi-Fi / TCP ADB (`-Serial <IP_магнитолы>:5555` обязателен для каждого скрипта):**

```powershell
adb connect <IP_магнитолы>:5555
powershell -ExecutionPolicy Bypass -File .\tools\bench\01-backup.ps1 -Serial <IP_магнитолы>:5555
powershell -ExecutionPolicy Bypass -File .\tools\bench\02-install-and-smoke.ps1 -Serial <IP_магнитолы>:5555 -ApkPath .\out\launcher.apk
powershell -ExecutionPolicy Bypass -File .\tools\bench\02-install-and-smoke.ps1 -Serial <IP_магнитолы>:5555 -ApkPath .\out\launcher.apk -SetDefaultHome
powershell -ExecutionPolicy Bypass -File .\tools\bench\03-debloat.ps1 -Serial <IP_магнитолы>:5555 -Mode Preview
powershell -ExecutionPolicy Bypass -File .\tools\bench\03-debloat.ps1 -Serial <IP_магнитолы>:5555 -Mode ApplySafe -ApplySafeSettings -ApplyBackgroundLockdown
powershell -ExecutionPolicy Bypass -File .\tools\bench\04-diag-and-hotfix.ps1 -Serial <IP_магнитолы>:5555 -ColdStartBench -RadioProbe
```

Дополнительные возможности скриптов:
- Все скрипты `tools/bench/01..04*.ps1`, `capture-screenshots.ps1` и `build.ps1` поддерживают безопасный предпросмотр **`-WhatIf`**, а `03-debloat.ps1` разделён на модули (`debloat-catalog.ps1`, `debloat-rollback.ps1`) и принимает `-SwitchToAospIme`, `-OptimizeDailyApps` и `-RollbackFile <путь>`.
- **Мгновенный откат всех изменений в 1 команду** (для Wi-Fi ADB добавьте `-Serial <IP_магнитолы>:5555`):
  ```powershell
  powershell -ExecutionPolicy Bypass -File .\tools\bench\03-debloat.ps1 -Mode Rollback
  ```
- Проверка скорости холодного старта, FM-радио, **7-проверочной ADB-диагностики** (`-Doctor`, быстрый read-only `-DoctorOnly`, структурированный `-Json`, живой `TelemetryService.dump()`; в самом лаунчере экран `HealthDiagnosticsSheet` контролирует **6 встроенных подсистем**) и обезличивания PII (`-Redact`), бинарно-безопасная съёмка скриншотов с проверкой Zero-FBO (`capture-screenshots.ps1`), а также явный unsafe-обход проверки подписи в `02-install-and-smoke.ps1` (`-SkipSignatureVerification`):
  ```powershell
  powershell -ExecutionPolicy Bypass -File .\tools\bench\04-diag-and-hotfix.ps1 -ColdStartBench -RadioProbe
  powershell -ExecutionPolicy Bypass -File .\tools\bench\04-diag-and-hotfix.ps1 -DoctorOnly -Json -Redact
  powershell -ExecutionPolicy Bypass -File .\tools\bench\capture-screenshots.ps1 -VerifyZeroFbo -FreezeAnimations
  ```

Подробный список пакетов и настроек — в **[docs/BENCH_AND_DEBLOAT.md](docs/BENCH_AND_DEBLOAT.md)**.

## Результаты на реальной YT5760B (3 ГБ ОЗУ)

| Показатель | До оптимизации | Сейчас (`v3.0.5`, `versionCode = 9`) | Эффект |
|---|---:|---:|---:|
| **Размер APK (несжатый `classes.dex` + карта WebP)** | `19.91 MB` (`18.99 MiB`) | **`16.33 MB` (`15.57 MiB`)** (`16 328 469 Б`, `classes.dex` `3 274 564 Б` / запас `25 436 Б`, `26` zip-записей, `0` `.so`, `0` предупреждений `apksigner`) | **`−18.0%` + direct-`mmap` DEX** |
| **Первый запуск / Холодный старт** | `1.62 с` / `860 мс` | **`0.53 с`** / **`~550 мс`** на YT5760B (эмулятор API 30: медиана `581 мс`; эмулятор API 28 Pie: `1 227 мс`; `baseline.prof` `7 528 Б` / `profm` `910 Б`, `0` dead R8) | **`−67%` / `−36%`** |
| **Память в простое и рендер** | `~50 МБ`, лаги слоёв | **`~32–38 МБ` на YT5760B** (`45.4 МБ` cold PSS на API 28 Pie эмуляторе, `Layers Total = 0.00 KB` на API 28 Pie & API 30) | **Стабильные 60 fps** |
| **Автотесты и покрытие ядра** | — | **`2 007` тестов (`1 638` JVM + `323` Pester + `46` Node), JaCoCo BRANCH `95.20%` / LINE `98.18%` / CLASS `100%`, `lintRelease` `0` errors (`18` warnings)** | **`0` `Thread.sleep`, `0` `@Ignore`** |

## Сборка из исходников и документация

Для сборки требуется **JDK 17**, **Node.js 24+** (`node:sqlite` для проверки офлайн-карты и Node-тестов) и Android SDK (`API 34` / `build-tools 34.0.0`). Скопируйте [`local.properties.example`](local.properties.example) в `local.properties` и создайте локальный keystore по инструкции внутри файла. Детерминированный SHA-256 релизного APK `v3.0.5`: `8d3c4412b32eee544d84d7bdc99b6fd957914dbe3caa4812f270715a15fe1961` (подпись V1+V2+V3, `0` предупреждений `apksigner`, cert `cf18fdc6...01da`).

При сборке собственным keystore укажите SHA-256 вашего сертификата в `DRIVEDECK_EXPECTED_CERT_SHA256` (в переменной окружения или в `local.properties`), получив отпечаток командой:
```bash
keytool -list -v -keystore keystore/launcher.keystore -alias hulauncher
```

```powershell
# Базовая сборка релизного APK + Node/JVM unit-тесты (поддерживает -SkipTests, -RebuildTiles, -WhatIf)
powershell -ExecutionPolicy Bypass -File .\build.ps1

# Полная локальная CI-верификация: Node (46) + Debug/Release JVM (1 638) + JaCoCo >=95% + lintRelease + single-DEX guard + Pester (323) + PSScriptAnalyzer (все 23 скрипта) ДО публикации APK
powershell -ExecutionPolicy Bypass -File .\build.ps1 -FullVerify

# Отдельный запуск офлайн-тестов PowerShell-скриптов оптимизации (без подключения магнитолы)
powershell -ExecutionPolicy Bypass -Command "Import-Module Pester -MinimumVersion 5.0 -Force; Invoke-Pester .\tools\bench"

# Верификация встроенной офлайн-карты MBTiles, диагностика пирамиды и Node-тесты сборщика карт
node scripts/build_siberia_mbtiles.mjs --verify-only --allow-legacy-shipped --out app/src/main/assets/map/siberia_base.mbtiles
node scripts/build_siberia_mbtiles.mjs --doctor --allow-legacy-shipped --out app/src/main/assets/map/siberia_base.mbtiles
node --test scripts/build_siberia_mbtiles.test.mjs scripts/build_siberia_mbtiles.v7.test.mjs scripts/build_siberia_mbtiles.perf005.test.mjs scripts/build_siberia_mbtiles.cc7_41.test.mjs
```

```bash
# Проверка тестов, JaCoCo >= 95% branch и release lint на Linux / macOS
./gradlew testDebugUnitTest testReleaseUnitTest jacocoPureJvmBranchCheck lintRelease --no-daemon --console=plain
```

Подробная документация:
- **[Руководство пользователя](docs/USER_GUIDE.md)** — настройка скинов, виджетов, OBD-II, радио, маршрутов и ТО.
- **[FAQ / Решение проблем](docs/USER_GUIDE.md#9-решение-проблем-faq)** — 7 типовых сценариев YT5760B (`low_ram`, внешние MBTiles, ELM327 BLE vs SPP, Drive-Lock, подпись APK, `backup.json`, `https://`).
- **[Оптимизация и деблоат ГУ](docs/BENCH_AND_DEBLOAT.md)** — подробный справочник по скриптам `tools/bench/` и железу YT5760B.
- **[Архитектура проекта](docs/ARCHITECTURE.md)** — устройство модулей, карты, сервисов и тестов.
- **[Handoff / статус проекта](HANDOFF.md)** — актуальный статус ветки, релизный APK, список следующих шагов и проверка окружения.

## Лицензия и атрибуция данных

- Код распространяется по лицензии **[MIT](LICENSE)**.
- Картографические тайлы: © [OpenStreetMap](https://www.openstreetmap.org/copyright) contributors (**ODbL 1.0**). Для пересборки и распространения офлайн-базы `siberia_base.mbtiles` через `scripts/build_siberia_mbtiles.mjs` **запрещён** массовый сбор с публичных серверов OSMF ([Tile Usage Policy](https://operations.osmfoundation.org/policies/tiles/)) — используйте локальный рендер из регионального `.osm.pbf` (например, Geofabrik) в `--cache` либо собственный/лицензированный сервер через `--tile-url`. *Заметка `LEGAL-001`:* встроенный архив `app/src/main/assets/map/siberia_base.mbtiles` оставлен для личного использования на ГУ; при публичной дистрибуции или коммерческом распространении бинарника пересоберите архив из собственного рендера/лицензированного источника либо вынесите на `/sdcard`.
- Построение маршрутов (онлайн): [OSRM (Open Source Routing Machine)](https://project-osrm.org/) (лицензия **BSD-2-Clause**) по данным © OpenStreetMap contributors (ODbL 1.0; сообщить об ошибке на карте: [https://www.openstreetmap.org/fixthemap](https://www.openstreetmap.org/fixthemap)). Основной сервер: **FOSSGIS** (`https://routing.openstreetmap.de/routed-car/`, [условия использования FOSSGIS](https://www.fossgis.de/arbeitsgruppen/osm-server/nutzungsbedingungen/)); резервный: демо-сервер OSRM (`https://router.project-osrm.org/`). Оба публичных сервера предназначены только для некоммерческой/непроизводственной работы с ограничением 1 запрос/с — производные MIT-форки и коммерческие/массовые развёртывания обязаны развернуть собственный экземпляр OSRM (self-hosting) или переключиться на коммерческий сервис маршрутизации.
- Прогноз погоды: [Weather data by Open-Meteo.com (CC BY 4.0)](https://open-meteo.com/) — [https://creativecommons.org/licenses/by/4.0/](https://creativecommons.org/licenses/by/4.0/). Бесплатный API Open-Meteo предназначен только для некоммерческого использования; коммерческим производным MIT-форкам необходимо оформить платный тариф Open-Meteo либо переключиться на другого провайдера погоды.
