# DriveDeck OS (`tools.hulauncher`) — Handoff

Компактная точка входа для продолжения работы в чистом чате на новом ПК (**Ryzen 9 9950X3D, Windows 11**, проектный диск перенесён 1-в-1).

---

## 1. Текущий статус

- **Проект:** DriveDeck OS `v3.0.4` (`versionCode = 8`, Kotlin `2.0.21` + Jetpack Compose, Gradle `8.14.3`, AGP `8.7.3`, `minSdk = 26`, `targetSdk = 28`, `compileSdk = 34`, ABI `armeabi-v7a`) для Android 9 Pie ГУ **YT5760B** (`1280×720 @ 213 dpi`, 3 ГБ ОЗУ, `ro.config.low_ram=true`, Chevrolet Lacetti J200).
- **Статус релиза:** **Crystal Clean v7 `RELEASE_APPROVED`** (единогласный Верховный Суд `4/4`, независимый `gate --mode release --verify-live-tree == 0`). Архитектурное решение: **`STAY` (87/100)** на Kotlin/Compose.
- **Активная ветка:** `main` (от релизного коммита `92cd19f8df53d2cbca3b605ac22a9e1c7f873a15` + этот docs/handoff коммит поверх).
  - Ветка аудита `audit/20261213-1100-carcu-v7` сохранена нетронутой на `92cd19f`.
  - **Внимание:** `main` локально опережает `origin/main` (`github.com/pavelcanton/drivedeck-os`) на **113+ коммитов** (`git push` не выполнялся).
- **Готовые подписанные APK (`v3.0.4`, V1+V2+V3, cert `cf18fdc623588d040a1514fc50677ab29f8dfa3c7bb3629d38d2f77f744601da`):**
  - Свежая сборка `main` (`out/launcher.apk`, включает fail-closed фикс symlink в `PrefsStore.kt`): **`16,298,847` Б** (`15.54 MiB`), SHA-256 `9b1eb1cfc86852d78024c3fda3bc4cf419a48a5933e0d4f137de63c1c77faa9e`.
  - Запечатанный архив Crystal Clean v7 (`../apk/DriveDeck-OS-v3.0.4-cc7-release.apk`, коммит `92cd19f`): **`16,298,798` Б** (`15.54 MiB`), `classes.dex = 3,248,024` Б (`Stored`), `28` zip-записей, `0` `.so`, `baseline.prof = 5,366` Б (`80` Frame-1 `HSPL`), SHA-256 `e17e59953f547e113ace2134498b17bf086249a740e3ea974a358363b912a8de`.

---

## 2. Что уже сделано

- **Crystal Clean v7 (Stage 1 → 2A → Blind Stage 3 QA & W6 Court):** закрыто **`351 / 352`** дефектов и улучшений (`11/11` исправляемых `P0`, все `P1`/`P2`, Quick Wins `UX-101..106` и `FEAT-001..004`, 16 находок Stage 3 remediation); `0` открытых `P0`/`P1`, `traceability_gaps = 0`.
- **Качество и тесты:** **`1,902`** уникальных теста PASS (`1,560` JVM Debug + `1,560` JVM Release + `310` Pester 6.2.0 + `32` Node MBTiles), JaCoCo pure-JVM branch **`95.03%`**, `:app:lintRelease` **`0` errors**, domain-critical mutation **`25/25 = 100%`**, blind sabotage **`10/10 = 100%`**, zero-retry flake **`0.0%`**, `114` main `.kt` файлов (макс. `799` LOC, `0` циклов).
- **Юридическое решение (`LEGAL_USER_DECISION`, не блокирует локальное использование):** `LEGAL-001` — файл `app/src/main/assets/map/siberia_base.mbtiles` (`12,943,360` Б, SHA-256 `88de078c...`) оставлен без правок. В UI, `app/src/main/assets/legal/OPEN_SOURCE_LICENSES.txt` и `scripts/build_siberia_mbtiles.mjs` добавлена полная ODbL 1.0 атрибуция и блок OSMF scraping (`LEGAL-002` удалён). Для личного ГУ можно оставить как есть; перед публичным распространением APK — пересобрать тайлы из Geofabrik PBF / своего тайл-сервера либо вынести карту на `/sdcard`.

---

## 3. Следующие шаги

1. **Живая проверка RC APK на магнитоле YT5760B** (закрыть 5 пунктов `HARDWARE_PENDING`):
   - Установить `out/launcher.apk` (или `../apk/DriveDeck-OS-v3.0.4-cc7-release.apk`) поверх текущей версии на ГУ (ключ `cf18fdc6...` сохраняет настройки и одометр).
   - Проверить: Compose `60 fps` (`dumpsys gfxinfo`), `1280×720 @ 213 dpi`, память на 3 ГБ `low_ram`, живой OBD-II BLE GATT (ELM327 + Lacetti J200), `GalaRadio` FM teardown, CANBUS-фары + автояркость, `NotificationListener`, `/sdcard` MBTiles и скрипты `tools/bench/01..04*.ps1`.
2. **Публикация в GitHub (по желанию):** проверить `LEGAL-001` решение и при готовности выполнить `git push origin main` (113+ локальных коммитов).
3. **Опциональное развитие (выбирать по желанию, строго отдельной веткой):**
   - **Карты:** либо лёгкий переключатель стилей `EPSG:3857` (Carto Voyager / Dark Matter — `0` `.so`, совместим с офлайн-кэшем), либо отдельная ветка `feat/yandex-mapkit` с гибридом Yandex MapKit Lite (онлайн + пробки по личному API-ключу; учитывать `+10–15 МБ` `.so`, `+80–150 МБ` RAM, нет офлайна на бесплатном ключе, MultiDEX).
   - **High Impact Bets** (11 крупных идей `UX-107..108`, `FEAT-005..013`): см. `../.audit_runs/20261213-1100-carcu-v7/spec/candidates_high_impact.json`.
   - **Мелкий `P2` бэклог:** см. `../.audit_runs/20261213-1100-carcu-v7/gates_summary.json` (`post_release_backlog`: разбиение `Phase42DataTest.kt`, `MbtilesStorage.stageAndMountExternal` close вне lock, обновление скриншота `docs/images/skin-night-drive.png` с живого ГУ, мониторинг запаса `51.9 КБ` до потолка single-DEX `3.30 MB`).

---

## 4. Ключевые файлы репозитория

- Обзор и быстрый старт: [`README.md`](README.md) · [`README.en.md`](README.en.md)
- Документация: [`docs/USER_GUIDE.md`](docs/USER_GUIDE.md) · [`docs/BENCH_AND_DEBLOAT.md`](docs/BENCH_AND_DEBLOAT.md) · [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md)
- Сборка и конфиг Gradle: [`build.ps1`](build.ps1) · [`app/build.gradle.kts`](app/build.gradle.kts) · [`gradle.properties`](gradle.properties) · [`local.properties.example`](local.properties.example)
- Скрипты стенда YT5760B и 310 Pester-тестов: [`tools/bench/`](tools/bench/)
- Сборщик/верификатор офлайн-карты MBTiles и 32 Node-теста: [`scripts/build_siberia_mbtiles.mjs`](scripts/build_siberia_mbtiles.mjs) · [`scripts/mbtiles/`](scripts/mbtiles/)
- Не в Git (лежат локально на `D:`): `keystore/launcher.keystore` (SHA-256 `f648160d...`), `local.properties` (пароли подписи + `sdk.dir`), `out/launcher.apk`

---

## 5. Проверить после переезда на новый ПК

1. **Авторизация GitHub CLI / Git (Windows DPAPI keyring не переносится с другого C:):**
   ```powershell
   gh auth status
   # Если сессия не активна — заново авторизоваться перед git push / релизами:
   gh auth login
   ```
2. **Пути JDK 17 и Android SDK (на новом ПК стоят JDK 17 и JDK 25 одновременно):**
   - Проверить `local.properties` → строка `sdk.dir` должна указывать на локальный Android SDK (`%LOCALAPPDATA%/Android/Sdk`, в формате `local.properties` с экранированными разделителями) с установленными `platforms;android-34`, `build-tools;34.0.0`, `platform-tools`.
   - Задать пользовательскую переменную `DRIVEDECK_JDK17_HOME` на каталог JDK 17 (или убедиться, что `build.ps1` находит JDK 17 автоматически), проверить `node -v` (нужен `node:sqlite`, Node 24+/26) и `Get-Module -ListAvailable Pester` (нужен Pester 5+/6+).
   - Проверить наличие приватного ключа `keystore/launcher.keystore` (`Get-FileHash keystore\launcher.keystore -Algorithm SHA256` → `f648160d...`).
3. **ADB и внешние устройства в LAN:**
   - Проверить `adb version` и USB-драйвер ГУ YT5760B; для Wi-Fi ADB всегда передавать `-Serial <IP_ГУ>:5555`.
   - Если в домашней сети есть Android TV / приставка, которую нельзя случайно задеть по ADB, задать пользовательскую переменную `DRIVEDECK_BLOCKED_ADB_SERIALS`.
4. **CPU / потоки и Android Emulator (Ryzen 9 9950X3D):**
   - В `gradle.properties` уже включены `org.gradle.parallel=true` и `org.gradle.caching=true` без жёстких лимитов на слабый CPU; при желании можно увеличить `-Xmx2048m` до `-Xmx4096m`.
   - На Ryzen 9 9950X3D (SVM / Windows Hypervisor Platform) при необходимости можно перепроверить запуск Android Emulator (API 28–34 x86_64) — жёстких ограничений старого железа больше нет.
5. **Быстрый smoke-чек на новом ПК:**
   ```powershell
   powershell -ExecutionPolicy Bypass -File .\build.ps1
   powershell -ExecutionPolicy Bypass -Command "Import-Module Pester -MinimumVersion 5.0 -Force; Invoke-Pester .\tools\bench"
   ```
