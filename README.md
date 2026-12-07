# DriveDeck OS

**🇷🇺 Русский** | [🇬🇧 English](README.en.md)

[![Android CI](https://github.com/pavelcanton/drivedeck-os/actions/workflows/ci.yml/badge.svg)](https://github.com/pavelcanton/drivedeck-os/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/pavelcanton/drivedeck-os)](https://github.com/pavelcanton/drivedeck-os/releases/latest)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

Открытый автомобильный лаунчер для Android-магнитол на **Kotlin + Jetpack Compose** (без тормозного WebView и тяжёлых библиотек). Спроектирован и обкатан вживую на реальном головном устройстве **YT5760B** (`AutoChips AC8259SV`, 3 ГБ ОЗУ, экран `1280×720`) — быстро запускается, экономит память и стабильно держит 60 fps даже на скромном железе.

## Скриншоты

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
- **Офлайн 3D-карта, избранные места (`★`) и маршруты из Яндекс Карт в 2 касания**: встроенная офлайн-карта работает без интернета, быстрый доступ к **8 сохранённым местам** (Дом, Работа, Гараж, Дача, АЗС, СТО) строит маршрут в одно касание даже офлайн, **долгое нажатие на `★` на карте** сразу ведёт **«Домой»**, а из Яндекс Карт можно нажать **«Поделиться → На миникарту»** для отображения маршрута, живых подсказок манёвров и ETA.
- **Фоновый ассистент безопасности (Safety Co-Pilot) и мягкий Drive-Lock**: работает на уровне процесса (`SafetyCoPilotRuntime`), поэтому контроль усталости (2 ч / 3 ч с автосбросом) и звуковые сигналы поверх `STREAM_NOTIFICATION` (перегрев ОЖ / АКБ, порог скорости) продолжают работать даже при открытых Яндекс Картах или ZLink; отключаемый **Drive-Lock** (`≥10 / <5 км/ч`, `DriveLockPolicy`) в движении скрывает правку виджетов (в Teyes заменяя `Правка` на `★ Места`), блокирует текстовый/клавиатурный ввод (название авто, одометр, ТО, ОСАГО, подписи радио), добавление/удаление избранных мест, пины в меню приложений, выбор слотов/пинов и перенаправляет вкладку `Виджеты` кастомайзера на `Стиль`, не ограничивая `Тема`, карту, радио, плеер и кнопки вождения.
- **Настраиваемый рабочий стол**: сетка виджетов S/M/L (карта, плеер, FM-радио, спидометр, поездка с **двумя счётчиками Dual Trip A/B**, датчики OBD-II, погода, быстрые кнопки, избранные программы и обычные Android-виджеты), чип **«Виджеты»** в шапке `Ambient Horizon` и `Night Drive`, невидимые тач-зоны `≥44dp` на всех компактных кнопках, **удержание `1 с` + 6-секундная кнопка «Отменить» (Undo)** на деструктивных действиях (сброс поездки, отметка ТО, удаление избранного места) и встроенная карточка **«Лицензии и атрибуция»** (`assets/legal/OPEN_SOURCE_LICENSES.txt`).
- **Бортовой компьютер OBD-II по Bluetooth (BLE)**: выключен по умолчанию; при включении работает тихо в фоне без помех для громкой связи (на Android 12+ запрашивает `BLUETOOTH_CONNECT` с кнопкой **«Разрешить BT»** при отказе), поддерживает 15 метрик (ОЖ, АКБ, обороты, скорость, дроссель, коррекция, ошибки Check Engine, пробег/ТО) и 4 готовых пресета.
- **Штатное FM-радио и медиа**: управление встроенным FM-тюнером магнитолы YT5760B (`GalaRadio`), 4 редактируемых пресета, интеграция с Яндекс Музыкой, Bluetooth Audio и кнопками на руле.
- **Учёт ТО и ОСАГО**: настраиваемое название автомобиля, точный одометр, напоминания по замене масла, ГРМ, свечей, тормозной жидкости и окончанию полиса ОСАГО.
- **Резервная копия настроек**: сохранение и восстановление всех настроек, виджетов, **Dual Trip A/B (`dualTrip`)** и одометра в `/sdcard/hulauncher/backup.json` (схема v4).

## Быстрая установка

### Способ 1 — Просто поставить APK с флешки (1 минута)

1. Скачайте актуальный `DriveDeck-OS-v3.0.4-armeabi-v7a.apk` из раздела **[Releases](https://github.com/pavelcanton/drivedeck-os/releases/latest)**.
2. Установите APK на магнитолу — обновления ставятся прямо поверх прошлых версий без потери настроек и одометра (`tools.hulauncher`).
3. При первом запуске выдайте доступ к геолокации и уведомлениям (для обложек музыки и подсказок навигатора) и выберите **DriveDeck OS** лаунчером по умолчанию.

### Способ 2 — Установка и оптимизация такой же магнитолы за 3 минуты (`tools/bench/`)

Если у вас такая же магнитола на платформе **YT5760B / AutoChips AC8259 (XYAuto, Android 9 Pie / «Android 10»)**, в папке **[`tools/bench/`](tools/bench/)** уже лежат готовые PowerShell-скрипты, которыми мы сами ускоряли и чистили головное устройство. Все изменения **на 100% обратимы** и защищены бэкапом.

**USB ADB (автовыбор без `-Serial`)** — работает **только** когда к ПК подключено ровно одно онлайн USB-устройство (`bench-common.ps1` намеренно отказывается автоматически выбирать TCP/Wi-Fi устройства для защиты от случайной прошивки):

```powershell
# 1. Полный бэкап настроек, списка пакетов и текущего лаунчера (обязательно до любых правок)
powershell -ExecutionPolicy Bypass -File .\tools\bench\01-backup.ps1

# 2. Установка APK + безопасная автопроверка запуска (пока без смены домашнего экрана)
powershell -ExecutionPolicy Bypass -File .\tools\bench\02-install-and-smoke.ps1 -ApkPath .\DriveDeck-OS-v3.0.4-armeabi-v7a.apk

# 3. Убедились, что лаунчер открылся красиво — назначаем домашним экраном и ускоряем ART-профилем
powershell -ExecutionPolicy Bypass -File .\tools\bench\02-install-and-smoke.ps1 -ApkPath .\DriveDeck-OS-v3.0.4-armeabi-v7a.apk -SetDefaultHome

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
powershell -ExecutionPolicy Bypass -File .\tools\bench\02-install-and-smoke.ps1 -Serial <IP_магнитолы>:5555 -ApkPath .\DriveDeck-OS-v3.0.4-armeabi-v7a.apk
powershell -ExecutionPolicy Bypass -File .\tools\bench\02-install-and-smoke.ps1 -Serial <IP_магнитолы>:5555 -ApkPath .\DriveDeck-OS-v3.0.4-armeabi-v7a.apk -SetDefaultHome
powershell -ExecutionPolicy Bypass -File .\tools\bench\03-debloat.ps1 -Serial <IP_магнитолы>:5555 -Mode Preview
powershell -ExecutionPolicy Bypass -File .\tools\bench\03-debloat.ps1 -Serial <IP_магнитолы>:5555 -Mode ApplySafe -ApplySafeSettings -ApplyBackgroundLockdown
powershell -ExecutionPolicy Bypass -File .\tools\bench\04-diag-and-hotfix.ps1 -Serial <IP_магнитолы>:5555 -ColdStartBench -RadioProbe
```

Дополнительные возможности скриптов:
- Все скрипты `tools/bench/01..04*.ps1` и `build.ps1` поддерживают безопасный предпросмотр **`-WhatIf`**, а `03-debloat.ps1` разделён на модули (`debloat-catalog.ps1`, `debloat-rollback.ps1`) и принимает `-SwitchToAospIme`, `-OptimizeDailyApps` и `-RollbackFile <путь>`.
- **Мгновенный откат всех изменений в 1 команду** (для Wi-Fi ADB добавьте `-Serial <IP_магнитолы>:5555`):
  ```powershell
  powershell -ExecutionPolicy Bypass -File .\tools\bench\03-debloat.ps1 -Mode Rollback
  ```
- Проверка скорости холодного старта, FM-радио, 7-подсистемной диагностики (`-Doctor`) и обезличивания PII (`-Redact`):
  ```powershell
  powershell -ExecutionPolicy Bypass -File .\tools\bench\04-diag-and-hotfix.ps1 -ColdStartBench -RadioProbe
  powershell -ExecutionPolicy Bypass -File .\tools\bench\04-diag-and-hotfix.ps1 -Doctor -Redact
  ```

Подробный список пакетов и настроек — в **[docs/BENCH_AND_DEBLOAT.md](docs/BENCH_AND_DEBLOAT.md)**.

## Результат на реальной YT5760B (3 ГБ ОЗУ)

| Показатель | До оптимизации | Сейчас (`v3.0.4`, `versionCode = 8`) | Эффект |
|---|---:|---:|---:|
| **Размер APK (несжатый `classes.dex` + карта WebP)** | `19.91 MB` (`18.99 MiB`) | **`15.83 MB` (`15.09 MiB`)** (`15 827 879 Б`, `classes.dex` `2 851 548 Б`, `15` zip-записей, `0` `.so`) | **`−20.5%` + direct-`mmap` DEX** |
| **Первый запуск / Холодный старт** | `1.62 с` / `860 мс` | **`0.53 с`** / **`~550 мс`** (`baseline.prof` `4 982 Б` / `profm` `648 Б`, `65` Frame-1 `HSPL`, `0` dead R8) | **`−67%` / `−36%`** |
| **Память в простое и рендер** | `~50 МБ`, лаги слоёв | **`~32–38 МБ` (`−1.28 MiB` Pie pool + `−2.67 MiB` `.vdex`), `Layers Total = 0.00 KB`** | **Стабильные 60 fps** |
| **Автотесты и покрытие ядра** | — | **`1 499` тестов (`1 235` JVM + `252` Pester + `12` Node), JaCoCo BRANCH `95.13%`** | **`0` `Thread.sleep`, `0` `@Ignore`** |

## Сборка из исходников и документация

Для сборки требуется **JDK 17** и Android SDK. Скопируйте [`local.properties.example`](local.properties.example) в `local.properties` и создайте локальный keystore по инструкции внутри файла. Детерминированный SHA-256 релизного APK `v3.0.4`: `13f8923a24e7ea5f7c8b2125ef454315ca1980220cb9a6b5c8721fe0cb85ba8a` (подпись V1+V2+V3, cert `cf18fdc6...01da`).

При сборке собственным keystore укажите SHA-256 вашего сертификата в `DRIVEDECK_EXPECTED_CERT_SHA256` (в переменной окружения или в `local.properties`), получив отпечаток командой:
```bash
keytool -list -v -keystore keystore/launcher.keystore -alias hulauncher
```

```powershell
# Сборка релизного APK + прогон unit-тестов (поддерживает -SkipTests, -RebuildTiles, -WhatIf)
powershell -ExecutionPolicy Bypass -File .\build.ps1

# Офлайн-тесты PowerShell-скриптов оптимизации (без подключения магнитолы)
powershell -ExecutionPolicy Bypass -Command "Import-Module Pester -MinimumVersion 5.0 -Force; Invoke-Pester .\tools\bench"

# Верификация встроенной офлайн-карты MBTiles и Node-тесты сборщика карт
node scripts/build_siberia_mbtiles.mjs --verify-only --out app/src/main/assets/map/siberia_base.mbtiles
node --test scripts/build_siberia_mbtiles.test.mjs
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

## Лицензия и атрибуция данных

- Код распространяется по лицензии **[MIT](LICENSE)**.
- Картографические тайлы: © [OpenStreetMap](https://www.openstreetmap.org/copyright) contributors (ODbL). Для пересборки и распространения офлайн-базы `siberia_base.mbtiles` через `scripts/build_siberia_mbtiles.mjs` **запрещён** массовый сбор с публичных серверов OSMF ([Tile Usage Policy](https://operations.osmfoundation.org/policies/tiles/)) — используйте локальный рендер из регионального `.osm.pbf` (например, Geofabrik) в `--cache` либо собственный/лицензированный сервер через `--tile-url`.
- Построение маршрутов (онлайн): [OSRM (Open Source Routing Machine)](https://project-osrm.org/) (`router.project-osrm.org`, BSD-2-Clause) по данным © OpenStreetMap contributors (ODbL).
- Прогноз погоды: [Weather data by Open-Meteo.com (CC BY 4.0)](https://open-meteo.com/) — [https://creativecommons.org/licenses/by/4.0/](https://creativecommons.org/licenses/by/4.0/). Бесплатный API Open-Meteo предназначен только для некоммерческого использования; коммерческим производным MIT-форкам необходимо оформить платный тариф Open-Meteo либо переключиться на другого провайдера погоды.
