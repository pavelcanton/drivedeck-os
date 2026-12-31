# DriveDeck OS (`tools.hulauncher`) — Handoff

Актуальная сводка статуса релиза **DriveDeck OS `v3.0.5` (`versionCode = 9`)** после закрытия всех **36 подтверждённых находок** комплексного аудита, 4× расширения запаса Single-DEX, живой ре-верификации на Android 9 Pie (`API 28`) и обновления документации и скриншотов GitHub.

---

## 1. Текущий статус

- **Проект:** DriveDeck OS `v3.0.5` (`versionCode = 9`, Kotlin `2.0.21` + Jetpack Compose, Gradle `8.14.3`, AGP `8.7.3`, `minSdk = 26`, `targetSdk = 28`, `compileSdk = 34`, ABI `armeabi-v7a`) для Android 9 Pie ГУ **YT5760B** (`1280×720 @ 213 dpi`, 3 ГБ ОЗУ, `ro.config.low_ram=true`, Chevrolet Lacetti J200).
- **Статус релиза:** **Готово к публикации в `origin/main` и GitHub Release `v3.0.5`** (`build.ps1 -FullVerify` 100% GREEN; документация синхронизирована с финальным паспортом APK и обновлёнными скриншотами `docs/images/*.png`).
- **Активная ветка:** `main` (включает все 36 фиксов `v3.0.5`, Zero-Overlap UI при `1.0× / 1.3× / 1.5×`, обновлённые user-friendly `README.md`/`README.en.md` со Shields.io бейджами и синхронизированную документацию).
  - Ветки аудитов `audit/20261213-1100-carcu-v7` и `audit/cc7_20261226_0251` сохранены нетронутыми.
- **Финальный подписанный релизный APK (`out/launcher.apk`, V1+V2+V3, `0` предупреждений `apksigner`, cert `cf18fdc623588d040a1514fc50677ab29f8dfa3c7bb3629d38d2f77f744601da`):**
  - Размер: **`16 328 469` Б** (`15.57 MiB` / `16.33 MB`, **`−18.0%`** vs `19.91 MB` / `18.99 MiB`), **`26` zip-записей** (`0` `.so`)
  - `classes.dex`: **`3 274 564` Б** (`3.12 MiB`, `Stored`, 1 DEX, запас **`25 436` Б / `24.84 KiB`** до `3 300 000` Б — в 4× шире `v3.0.4`)
  - `baseline.prof`: **`7 528` Б** (`7.35 KiB`) / `baseline.profm`: **`910` Б** (`0` dead R8 rules)
  - Встроенная офлайн-карта: `siberia_base.mbtiles` = **`12 943 360` Б** (`12.34 MiB`, `1 072` WebP `q88` тайла, `z6–z16`)
  - Детерминированный SHA-256: `8d3c4412b32eee544d84d7bdc99b6fd957914dbe3caa4812f270715a15fe1961`

---

## 2. Что выполнено и подтверждено (`v3.0.5`)

- **Закрыты все 36 подтверждённых находок аудита (`0` P0, `5` P1 + риск DEX-бюджета, `22` P2, `9` P3, `0` ложных срабатываний):**
  - **Ядро, данные и сервисы:** самовосстановление иконок `AppCatalogRepository` (6 сценариев гонок/жизненного цикла); `TelemetryService.dump()` с PII-обезличенным срезом; прозрачная монохромная векторная GPS-иконка уведомления для Android 9 Pie; 2ГИС-ссылки с `|`, русские подписи («Ж/д вокзал», «д.12/1», «08:00-22:00») и Яндекс `m.maps`/`www` редиректы; per-host OSRM mirror failover (`routing.openstreetmap.de` → `router.project-osrm.org`); PII-редакция `lon,lat` восточнее `90°E` / западнее `90°W` (Красноярск, Иркутск и вся Сибирь); автообновление 5-дневной погоды при `> 25 км` дрейфе GPS + единый гололёд при переохлаждённых осадках до `−12°C`; `MediaProgressLeaf` `0 Гц` в фоне (`repeatOnLifecycle(STARTED)`); выделенный `HandlerThread` для `RemoteViews`; 2-значный `ATRV`; кросс-хранилищная ротация бэкапов и `PrefsCommitCoordinator`.
  - **Zero-Overlap UI (`1.0× / 1.3× / 1.5×`) и Single-DEX:** исправлены `CockpitIcon.VOLUME_ON` и центрирование `AudioMuteHeaderChipLeaf`, `TripComputerWidget` (`>= 44dp` хитбоксы и целый заголовок «ПОЕЗДКА»), масштабирование `WeatherWidget`/`SpeedometerWidget`/`ObdGaugesWidget`/`AmbientHorizonScreen`/`TeyesCockpitScreen`, `EditableWidgetFrame` (`56/66 dp` маскировка, `>= 44dp` чипы), нижняя маршрутизация некритичных тостов `WarmupToastBanner`/`FatigueRestBanner` и коллизии `NativeMapView`; запас Single-DEX увеличен в **4×** (**`25 436 Б` / `24.84 KiB`** под порогом `3 300 000 Б`), обновлён `baseline-prof.txt` (`7 528 Б` / `profm` `910 Б`, `0` dead R8 rules), предупреждения `:app:lintRelease` снижены с `24` до `18` (`0` errors).
  - **Сборка, стенд и CI:** `build.ps1 -FullVerify` выполняет Pester и манифестную проверку `PSScriptAnalyzer` по всем 23 скриптам + 7 тест-наборам (устойчивую к `[bracket]`-путям) **до** публикации `out/launcher.apk` и пробрасывает `DRIVEDECK_ALLOW_DEX_OVER_BUDGET=1`; CI включает `.ps1xml` в `TreeSha256`, делает `assert merged_jni.is_dir()` fail-closed и запускает Windows-паритет Node-тестов MBTiles; усилены `capture-screenshots.ps1`, `ApkSignerVerify.ps1`, `DiagPiiRedactor.ps1`, `scripts/mbtiles/fetcher.mjs` и `04-diag-and-hotfix.ps1`.
- **Полная верификация (`build.ps1 -FullVerify` = 100% PASS):**
  - **`2 007` уникальных тестов PASS (`3 645` с учётом Release JVM):** `1 638` JVM Debug + `1 638` JVM Release (`3 276` прогонов, `126` `.kt` файлов / `127` JUnit-классов, `0` failed, `0` skipped), `323` Pester 6.2.0 (`7` наборов), `46` Node MBTiles (`4` набора + `--verify-only` / `--doctor` PASS).
  - **JaCoCo pure-JVM:** BRANCH **`95.20%`** (`11 268 / 11 836`), LINE **`98.18%`** (`9 345 / 9 518`), INSTRUCTION **`97.33%`** (`77 123 / 79 240`), METHOD **`93.79%`** (`1 781 / 1 899`), CLASS **`100.00%`** (`238 / 238`), COMPLEXITY **`91.43%`** (`7 200 / 7 875`).
  - **Статический анализ и бюджеты:** `:app:lintRelease` **`0` errors / `18` warnings** (снижено с 24), `PSScriptAnalyzer` (`1.25.0`) **`0` findings** (`23/23` скриптов + `7/7` тест-наборов), `114` main `.kt` файлов (макс. `799` LOC `<= 800`, все директории `<= 15`, `0` циклов), `org.gradle.dependency.verification=strict`.
- **Живая обкатка на Android 9 Pie (`drivedeck_hu_1280x720_api28`, `1280×720 @ 213 dpi` — точная ОС YT5760B):**
  - `0` крашей/ANR/StrictMode/Skia, `Layers total 0 (numLayers = 0, 0.0 KB)` на всех 11 экранах, cold PSS `45.4 МБ`, `WebViews = 0`, `Activities = 1`.
  - Подтверждены вживую: `TelemetryService.dump()` (без сырых координат), прозрачная монохромная GPS-иконка в шторке Pie, автообновление 5-дневной погоды через 11.3 с после переезда `> 25 км`, принятие 2ГИС-ссылки с русской прозой («Ж/д вокзал Кемерово»), самовосстановление 15/15 иконок App Drawer после `RUNNING_CRITICAL` и **12/12 high-res визуальная приёмка Zero-Overlap при `1.0× / 1.3× / 1.5×`**.
- **Юридическое решение (`LEGAL-001` & `LEGAL-002`):**
  - Файл `app/src/main/assets/map/siberia_base.mbtiles` (`12 943 360` Б, SHA-256 `88de078c...`) оставлен без правок. В UI, `OPEN_SOURCE_LICENSES.txt`, `README.md` и `README.en.md` раскрыты полная ODbL 1.0 атрибуция, ссылка `fixthemap`, основной сервер маршрутизации FOSSGIS (`routing.openstreetmap.de`) + резервный OSRM (`router.project-osrm.org`), условия FOSSGIS и требования self-hosting (`LEGAL-002` закрыт). Для личного ГУ `siberia_base.mbtiles` можно оставить как есть; перед публичной раздачей бинарника — пересобрать из Geofabrik PBF / собственного тайл-сервера либо вынести на `/sdcard`.

---

## 3. Следующие шаги

1. **Финальная проверка аппаратных подсистем на физическом ГУ YT5760B:**
   - Установить `out/launcher.apk` через `tools/bench/02-install-and-smoke.ps1` (подпись `cf18fdc6...` обновляет поверх без потери настроек и одометра).
   - Проверить физическое железо: ELM327 BLE GATT (Lacetti J200), FM-тюнер `GalaRadio`, CANBUS-фары + автояркость, `NotificationListener` на `ro.config.low_ram=true`.
2. **Опционально по `LEGAL-001`:** при следующем обновлении карты пересобрать `siberia_base.mbtiles` из Geofabrik PBF / собственного тайл-сервера с `cwebp`/`ffmpeg` и закрыть `LEGAL-001` окончательно.

---

## 4. Ключевые файлы репозитория

- Обзор и быстрый старт: [`README.md`](README.md) · [`README.en.md`](README.en.md)
- Документация: [`docs/USER_GUIDE.md`](docs/USER_GUIDE.md) · [`docs/BENCH_AND_DEBLOAT.md`](docs/BENCH_AND_DEBLOAT.md) · [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md)
- Сборка и верификация: [`build.ps1`](build.ps1) (`-FullVerify`) · [`app/build.gradle.kts`](app/build.gradle.kts) · [`gradle.properties`](gradle.properties) · [`local.properties.example`](local.properties.example)
- Скрипты стенда YT5760B, съёмка скриншотов и 323 Pester-теста: [`tools/bench/`](tools/bench/)
- Сборщик/верификатор офлайн-карты MBTiles и 46 Node-тестов: [`scripts/build_siberia_mbtiles.mjs`](scripts/build_siberia_mbtiles.mjs) · [`scripts/mbtiles/`](scripts/mbtiles/)
- Не в Git (лежат локально): `keystore/launcher.keystore`, `local.properties`, `out/launcher.apk`, `out/apk-sha256.txt`
