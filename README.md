# DriveDeck OS

**🇷🇺 Русский** | [🇬🇧 English](README.en.md)

[![Android CI](https://github.com/pavelcanton/drivedeck-os/actions/workflows/ci.yml/badge.svg)](https://github.com/pavelcanton/drivedeck-os/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/pavelcanton/drivedeck-os)](https://github.com/pavelcanton/drivedeck-os/releases/latest)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

Открытый автомобильный лаунчер для Android-магнитол на **Kotlin + Jetpack Compose** (без тормозного WebView и тяжёлых библиотек). Спроектирован и обкатан вживую на реальном головном устройстве **YT5760B** (`AutoChips AC8259SV`, 3 ГБ ОЗУ, экран `1280×720`) — быстро запускается, экономит память и стабильно держит 60 fps даже на скромном железе.

## Скриншоты

> **Примечание по скриншотам (`docs/images/*.png`):** все 14 эталонных скриншотов `v3.0.4` сняты вживую в эмуляторе Android с геометрией YT5760B (`1280×720 @ 213 dpi`, Кемерово GPS, бинарно-безопасный `adb shell screencap -p /data/local/tmp/...` + `adb pull` через [`tools/bench/capture-screenshots.ps1`](tools/bench/capture-screenshots.ps1) с проверкой Zero-FBO `Layers Total = 0.00 KB`). Аппаратные подсистемы ELM327 BLE и штатный FM-тюнер `GalaRadio` проверяются на физическом ГУ YT5760B.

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

## Что умеет лаунчер

- **3 стиля оформления + «Ночная трасса»**: **Ambient Horizon**, **Teyes Cockpit**, **Night Drive**, чистый чёрный OLED-режим для трассы (с тёмными антибликовыми уведомлениями), автоматическое переключение День/Ночь (по габаритам с CAN-шины или по солнцу), просторный 6-кнопочный док (`13.5sp`), 3-кнопочная панель правки и свободный выбор цветов акцента и текста (`1°` RGB-круг).
- **Офлайн 3D-карта, избранные места (`★`), 2ГИС и маршруты в 2 касания**: встроенная офлайн-карта работает без интернета, быстрый доступ к **8 сохранённым местам** (Дом, Работа, Гараж, Дача, АЗС, СТО) строит маршрут в одно касание даже офлайн, **долгое нажатие на `★` на карте** сразу ведёт **«Домой»**, а из **Яндекс Карт** или **2ГИС** (`2gis.ru`, `dgis://`) можно нажать **«Поделиться → На миникарту»** для отображения маршрута, живых подсказок манёвров, ETA, 2-шагового сброса и 5-секундной кнопки **«Вернуть»**.
- **Фоновый ассистент безопасности (Safety Co-Pilot) и мягкий Drive-Lock**: работает на уровне процесса (`SafetyCoPilotRuntime`), поэтому контроль усталости (2 ч / 3 ч с автосбросом) и мягкие звуковые сигналы без перехвата радио/музыки (перегрев ОЖ / АКБ, порог скорости) продолжают работать даже при открытых Яндекс Картах или ZLink; отключаемый **Drive-Lock** (`≥10 / <5 км/ч`, `DriveLockPolicy`) в движении скрывает правку виджетов (в Teyes заменяя `Правка` на `★ Места`), блокирует текстовый/клавиатурный ввод (название авто, одометр, ТО, ОСАГО, подписи радио), добавление/удаление избранных мест, пины в меню приложений, выбор слотов/пинов и перенаправляет вкладку `Виджеты` кастомайзера на `Стиль`, не ограничивая `Тема`, карту, радио, плеер и кнопки вождения.
- **Настраиваемый рабочий стол, WCAG 2.2 a11y и 5 модальных окон + панель уведомлений (Tier-2, `7` файлов в `ui/sheets/`)**: сетка виджетов S/M/L (карта с **1-тап кнопкой `Дом`** и всегда доступной `★` даже во время активной навигации, плеер с прогресс-баром трека и оптимистичной паузой, FM-радио с визуальным cue поиска, спидометр, поездка с **Dual Trip A/B** и прямым переходом в журнал, датчики OBD-II с кликабельным CHECK-бейджем, погода с **5-дневным офлайн-прогнозом и прогнозом гололёда на завтра**, быстрые кнопки, избранные программы и Android-виджеты), **1-тап чип Mute в шапке** (удержание открывает настройки звука и приложений), **2-рядная сетка «Инструменты автомобиля»** без горизонтальной прокрутки, фокус-кольца D-pad/TalkBack и контраст границ `≥ 3.0:1` (WCAG 2.2 SC 1.4.11), **журнал 30 поездок + авто-метка последней парковки**, **безопасное чтение ошибок ЭБУ (OBD Mode 03, только чтение)** + **диагностика `ObdDiagReason` с кнопкой «Настройки BT»** + **расчёт расхода топлива (Speed-Density MAP + учёт заправок)**, **универсальный Mute / громкость / защита от громкого старта ГУ + выбор Навигатора/Музыки** (`Яндекс Музыка`, `Звук`, `AIMP`, `Poweramp`, `Spotify`), **диагностика 6 подсистем ГУ** (включая реальное состояние `PrefsStore` и коды MBTiles) с 1-тап пересканированием SD и экспортом PII-обезличенного отчёта.
- **Бортовой компьютер OBD-II по Bluetooth (BLE)**: выключен по умолчанию; при включении работает тихо в фоне без помех для громкой связи (на Android 12+ запрашивает `BLUETOOTH_CONNECT` с кнопкой **«Разрешить BT»** при отказе), поддерживает 15 метрик (ОЖ, АКБ, обороты, скорость, дроссель, коррекция, ошибки Check Engine, пробег/ТО), 4 готовых пресета и безопасный просмотр кодов DTC (Mode 03, без сброса ЭБУ).
- **Штатное FM-радио и медиа**: управление встроенным FM-тюнером магнитолы YT5760B (`GalaRadio`), 4 редактируемых пресета с 2-тапным выбором подписей, интеграция с Яндекс Музыкой, Звуком, AIMP, Poweramp, Bluetooth Audio и кнопками на руле.
- **Учёт ТО и ОСАГО**: настраиваемое название автомобиля, точный одометр, напоминания по замене масла, ГРМ, свечей, тормозной жидкости и окончанию полиса ОСАГО (с кнопкой **`+1 год`** на цифровой клавиатуре).
- **Резервная копия настроек с ротацией и откатом**: сохранение и восстановление всех настроек, виджетов, **Dual Trip A/B (`dualTrip`)**, предпочитаемых приложений, калибровки расхода и одометра в `/sdcard/hulauncher/backup.json` (схема v4, ротация `backup.prev.json`, 6-причинная диагностика ошибок импорта и 60-секундный **«Откатить»**).

## Быстрая установка

### Способ 1 — Просто поставить APK с флешки (1 минута)

1. Скачайте актуальный `DriveDeck-OS-v3.0.4-armeabi-v7a.apk` из раздела **[Releases](https://github.com/pavelcanton/drivedeck-os/releases/latest)**.
2. Установите APK на магнитолу — обновления ставятся прямо поверх прошлых версий без потери настроек и одометра (`tools.hulauncher`).
3. При первом запуске выдайте доступ к геолокации и выберите **DriveDeck OS** лаунчером по умолчанию. **Важно для YT5760B (`Android 9`, `ro.config.low_ram=true`)**: при установке с флешки системные настройки Android блокируют ручной тумблер доступа к уведомлениям (при этом треки Bluetooth AVRCP и кнопки на руле работают сразу), а для полных обложек и подсказок Яндекс Навигатора выдайте доступ по ADB через `02-install-and-smoke.ps1` (см. Способ 2 и [FAQ](docs/USER_GUIDE.md#9-решение-проблем-faq)).

### Способ 2 — Установка и оптимизация такой же магнитолы за 3 минуты (`tools/bench/`)

Если у вас такая же магнитола на платформе **YT5760B / AutoChips AC8259 (XYAuto, Android 9 Pie / «Android 10»)**, в папке **[`tools/bench/`](tools/bench/)** уже лежат готовые PowerShell-скрипты, которыми мы сами ускоряли и чистили головное устройство. Все изменения **на 100% обратимы** и защищены бэкапом.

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
- Проверка скорости холодного старта, FM-радио, **7-проверочной ADB-диагностики** (`-Doctor`, быстрый read-only `-DoctorOnly`, структурированный `-Json`; в самом лаунчере экран `HealthDiagnosticsSheet` контролирует **6 встроенных подсистем**) и обезличивания PII (`-Redact`), бинарно-безопасная съёмка скриншотов с проверкой Zero-FBO (`capture-screenshots.ps1`), а также явный unsafe-обход проверки подписи в `02-install-and-smoke.ps1` (`-SkipSignatureVerification`):
  ```powershell
  powershell -ExecutionPolicy Bypass -File .\tools\bench\04-diag-and-hotfix.ps1 -ColdStartBench -RadioProbe
  powershell -ExecutionPolicy Bypass -File .\tools\bench\04-diag-and-hotfix.ps1 -DoctorOnly -Json -Redact
  powershell -ExecutionPolicy Bypass -File .\tools\bench\capture-screenshots.ps1 -VerifyZeroFbo -FreezeAnimations
  ```

Подробный список пакетов и настроек — в **[docs/BENCH_AND_DEBLOAT.md](docs/BENCH_AND_DEBLOAT.md)**.

## Результат на реальной YT5760B (3 ГБ ОЗУ)

| Показатель | До оптимизации | Сейчас (`v3.0.4`, `versionCode = 8`) | Эффект |
|---|---:|---:|---:|
| **Размер APK (несжатый `classes.dex` + карта WebP)** | `19.91 MB` (`18.99 MiB`) | **`16.34 MB` (`15.59 MiB`)** (`16 344 788 Б`, `classes.dex` `3 293 720 Б`, `25` zip-записей, `0` `.so`, `0` предупреждений `apksigner`) | **`−17.9%` + direct-`mmap` DEX** |
| **Первый запуск / Холодный старт** | `1.62 с` / `860 мс` | **`0.53 с`** / **`~550 мс`** (эмулятор API 30: медиана `581 мс`; `baseline.prof` `5 447 Б` / `profm` `696 Б`, `80` Frame-1 `HSPL`, `0` dead R8) | **`−67%` / `−36%`** |
| **Память в простое и рендер** | `~50 МБ`, лаги слоёв | **`~32–38 МБ` на YT5760B** (`40.7–51.3 МБ` на API 30 эмуляторе, `Layers Total = 0.00 KB` на API 28 Pie & API 30) | **Стабильные 60 fps** |
| **Автотесты и покрытие ядра** | — | **`1 975` тестов (`1 612` JVM + `318` Pester + `45` Node), JaCoCo BRANCH `95.17%`** | **`0` `Thread.sleep`, `0` `@Ignore`** |

## Сборка из исходников и документация

Для сборки требуется **JDK 17**, **Node.js 24+** (`node:sqlite` для проверки офлайн-карты и Node-тестов) и Android SDK (`API 34` / `build-tools 34.0.0`). Скопируйте [`local.properties.example`](local.properties.example) в `local.properties` и создайте локальный keystore по инструкции внутри файла. Детерминированный SHA-256 релизного APK `v3.0.4`: `87c0a8e32be8fc306a58080317ea290431866c532f4fc32a64562411d0cae6d0` (подпись V1+V2+V3, `0` предупреждений `apksigner`, cert `cf18fdc6...01da`).

При сборке собственным keystore укажите SHA-256 вашего сертификата в `DRIVEDECK_EXPECTED_CERT_SHA256` (в переменной окружения или в `local.properties`), получив отпечаток командой:
```bash
keytool -list -v -keystore keystore/launcher.keystore -alias hulauncher
```

```powershell
# Базовая сборка релизного APK + Node/JVM unit-тесты (поддерживает -SkipTests, -RebuildTiles, -WhatIf)
powershell -ExecutionPolicy Bypass -File .\build.ps1

# Полная локальная CI-верификация: Node (45) + Debug/Release JVM (1 611) + JaCoCo >=95% + lintRelease + single-DEX guard + Pester (318) + PSScriptAnalyzer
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
- Картографические тайлы: © [OpenStreetMap](https://www.openstreetmap.org/copyright) contributors (ODbL). Для пересборки и распространения офлайн-базы `siberia_base.mbtiles` через `scripts/build_siberia_mbtiles.mjs` **запрещён** массовый сбор с публичных серверов OSMF ([Tile Usage Policy](https://operations.osmfoundation.org/policies/tiles/)) — используйте локальный рендер из регионального `.osm.pbf` (например, Geofabrik) в `--cache` либо собственный/лицензированный сервер через `--tile-url`.
- Построение маршрутов (онлайн): [OSRM (Open Source Routing Machine)](https://project-osrm.org/) (лицензия **BSD-2-Clause**) по данным © OpenStreetMap contributors (ODbL; сообщить об ошибке на карте: [https://www.openstreetmap.org/fixthemap](https://www.openstreetmap.org/fixthemap)). Основной сервер: **FOSSGIS** (`https://routing.openstreetmap.de/routed-car/`, [условия использования FOSSGIS](https://www.fossgis.de/arbeitsgruppen/osm-server/nutzungsbedingungen/)); резервный: демо-сервер OSRM (`https://router.project-osrm.org/`). Оба публичных сервера предназначены только для некоммерческой/непроизводственной работы с ограничением 1 запрос/с — производные MIT-форки и коммерческие/массовые развёртывания обязаны развернуть собственный экземпляр OSRM (self-hosting) или переключиться на коммерческий сервис маршрутизации.
- Прогноз погоды: [Weather data by Open-Meteo.com (CC BY 4.0)](https://open-meteo.com/) — [https://creativecommons.org/licenses/by/4.0/](https://creativecommons.org/licenses/by/4.0/). Бесплатный API Open-Meteo предназначен только для некоммерческого использования; коммерческим производным MIT-форкам необходимо оформить платный тариф Open-Meteo либо переключиться на другого провайдера погоды.
