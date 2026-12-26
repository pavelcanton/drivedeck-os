# DriveDeck OS (`tools.hulauncher`) — Handoff

Актуальная сводка статуса релиза **DriveDeck OS `v3.0.4`** после полной обкатки на живых эмуляторах Android (API 30 + Android 9 Pie API 28), закрытия всех P0/P1 дефектов и Quick Wins, и обновления всех 14 скриншотов GitHub.

---

## 1. Текущий статус

- **Проект:** DriveDeck OS `v3.0.4` (`versionCode = 8`, Kotlin `2.0.21` + Jetpack Compose, Gradle `8.14.3`, AGP `8.7.3`, `minSdk = 26`, `targetSdk = 28`, `compileSdk = 34`, ABI `armeabi-v7a`) для Android 9 Pie ГУ **YT5760B** (`1280×720 @ 213 dpi`, 3 ГБ ОЗУ, `ro.config.low_ram=true`, Chevrolet Lacetti J200).
- **Статус релиза:** **Готово к публикации в GitHub (ожидает подтверждения пользователя на `LEGAL-001` и `git push origin main`)**.
- **Активная ветка:** `main` (включает все фиксы `cc7_20261226_0251`, 14 свежих скриншотов и синхронизацию документации).
  - Ветки аудитов `audit/20261213-1100-carcu-v7` и `audit/cc7_20261226_0251` сохранены нетронутыми.
  - `git push origin main` не выполнялся — ожидает явного одобрения пользователя.
- **Финальный подписанный релизный APK (`out/launcher.apk`, V1+V2+V3, `0` предупреждений `apksigner`, cert `cf18fdc623588d040a1514fc50677ab29f8dfa3c7bb3629d38d2f77f744601da`):**
  - Размер: **`16 344 788` Б** (`15.59 MiB` / `16.34 MB`), **`25` zip-записей** (очищены неподписанный `app-metadata.properties` и 2 мёртвых `META-INF/services/*`)
  - `classes.dex`: **`3 293 472` Б** (`Stored`, 1 DEX, запас `6 528` Б до `3 300 000` Б), **`0` `.so`**
  - `baseline.prof`: **`5 460` Б** / `baseline.profm`: **`696` Б** (`234` правила, `80` Frame-1 `HSPL`, `0` dead R8)
  - Детерминированный SHA-256: `f727afbff93412042402f847be615f8198b57bd8711c406d589eeb22809962a5`

---

## 2. Что выполнено и подтверждено

- **Все исправляемые дефекты и Quick Wins закрыты:** все P0 (`SEC-001`, `BUG-001`), все P1 (`SEC-002..005`, `SEC-010`, `ARCH-002`, `BUG-002..022`, `CONCURRENCY-001..013`, `PROTO-001..006`, `PERF-001..011`, `TEST-001`, `UX-001..004`, `LEGAL-002`) и все 10 Quick Wins (`UX-QW-01..06`, `FEAT-QW-01..04`).
- **Полная верификация (`build.ps1 -FullVerify` = 100% PASS):**
  - **`1 974` уникальных теста PASS:** `1 611` JVM Debug + `1 611` JVM Release (`124` файла, `0` failed, `0` skipped), `318` Pester 6.2.0 (`7` наборов), `45` Node MBTiles (`4` набора).
  - **JaCoCo pure-JVM:** BRANCH **`95.01%`** (`11 202 / 11 790`), LINE **`98.14%`**, INSTRUCTION **`97.27%`**, CLASS **`100.00%`**.
  - **Статический анализ и бюджеты:** `:app:lintRelease` **`0` errors**, `PSScriptAnalyzer` **`0` errors / `0` non-`Write-Host` warnings** (`23` файла), `114` main `.kt` файлов (макс. `799` LOC `<= 800`, все директории `<= 15`, `0` циклов), `org.gradle.dependency.verification=strict`.
- **Живая обкатка на Android-эмуляторах (`1280×720 @ 213 dpi`, `3072 MB` RAM):**
  - **API 30 (`drivedeck_hu_1280x720_api30`):** 3× cold-start `[609, 565, 581] ms` (медиана **`581 ms`**), `Layers Total = 0.00 KB (numLayers = 0)`, PSS `40.7–51.3 MiB`, `WebViews = 0`, `fontScale=1.3` без дефектов, `0` крашей/ANR; **все 14/14 `docs/images/*.png`** пересняты вживую и проверены визуально.
  - **Android 9 Pie (`drivedeck_hu_1280x720_api28`, API 28 — точная ОС YT5760B):** установка и первый холодный запуск `1 155 ms`, `Layers total 0 (numLayers = 0)`, офлайн-карта `siberia_base_v3.mbtiles` (`12 640 KB`) смонтирована и отрендерена на SQLite 3.22, `WebViews = 0`, `0` крашей/ANR.
- **Юридическое решение (`LEGAL-001`, требует явного решения владельца перед публичным релизом APK):**
  - Файл `app/src/main/assets/map/siberia_base.mbtiles` (`12 943 360` Б, SHA-256 `88de078c...`) оставлен без правок. В UI, `OPEN_SOURCE_LICENSES.txt`, `README.md` и `README.en.md` раскрыты полная ODbL 1.0 атрибуция, ссылка `fixthemap`, основной сервер маршрутизации FOSSGIS (`routing.openstreetmap.de`) + резервный OSRM (`router.project-osrm.org`), условия FOSSGIS и требования self-hosting (`LEGAL-002` закрыт). Для личного ГУ `siberia_base.mbtiles` можно оставить как есть; перед публичной раздачей бинарника — пересобрать из Geofabrik PBF / собственного тайл-сервера либо вынести на `/sdcard`.

---

## 3. Следующие шаги

1. **Решение по `LEGAL-001` и публикация в GitHub:** подтвердить статус `siberia_base.mbtiles` и выполнить `git push origin main` (и при желании выложить `out/launcher.apk` в GitHub Releases).
2. **Финальная проверка аппаратных подсистем на физическом ГУ YT5760B:**
   - Установить `out/launcher.apk` через `tools/bench/02-install-and-smoke.ps1` (подпись `cf18fdc6...` обновляет поверх без потери настроек и одометра).
   - Проверить физическое железо: ELM327 BLE GATT (Lacetti J200), FM-тюнер `GalaRadio`, CANBUS-фары + автояркость, `NotificationListener` на `ro.config.low_ram=true`.

---

## 4. Ключевые файлы репозитория

- Обзор и быстрый старт: [`README.md`](README.md) · [`README.en.md`](README.en.md)
- Документация: [`docs/USER_GUIDE.md`](docs/USER_GUIDE.md) · [`docs/BENCH_AND_DEBLOAT.md`](docs/BENCH_AND_DEBLOAT.md) · [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md)
- Сборка и верификация: [`build.ps1`](build.ps1) (`-FullVerify`) · [`app/build.gradle.kts`](app/build.gradle.kts) · [`gradle.properties`](gradle.properties) · [`local.properties.example`](local.properties.example)
- Скрипты стенда YT5760B, съёмка скриншотов и 318 Pester-тестов: [`tools/bench/`](tools/bench/)
- Сборщик/верификатор офлайн-карты MBTiles и 45 Node-тестов: [`scripts/build_siberia_mbtiles.mjs`](scripts/build_siberia_mbtiles.mjs) · [`scripts/mbtiles/`](scripts/mbtiles/)
- Не в Git (лежат локально): `keystore/launcher.keystore`, `local.properties`, `out/launcher.apk`, `out/apk-sha256.txt`
