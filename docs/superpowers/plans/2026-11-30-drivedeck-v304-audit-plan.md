# DriveDeck OS v3.0.4 — Пошаговый план реализации (Implementation Plan)

> **Для агентов-исполнителей:** Следуйте методологии «Параллельные `workspace:"share"` ворктри → Двойной Независимый Суд `2/2 APPROVE` на каждую волну → `git merge --no-ff` → kill ворктри → Верховный Суд → Релизные ворота (`git push` строго по команде пользователя)». Мелкие правки (`<= 35–40` строк за патч против SSE EOF), атомарный коммит после каждой задачи.

**Goal:** Реализовать и верифицировать релиз **DriveDeck OS `v3.0.4`** (`versionCode = 8`): починить P0 GitHub CI, закрыть уязвимости Android 9 Pie (SQLite 3.22, OkHttp/SSLSocket, API 26–27 Icon), перенести Safety Co-Pilot в фоновый сервис, ускорить холодный старт и снизить RAM на YT5760B, выполнить UX-апгрейд кокпита (6-кнопочный док `13.5sp`, неблокирующий Drive-Lock, долгий тап `★` → «Домой», `>=44dp` hit-box), достичь **JaCoCo branch coverage ≥ 95%** на pure-JVM ядре и убрать все `Thread.sleep` в тестах.

**Architecture:** Строго ациклическая слоистая архитектура (`domain` → `data` / `service` → `ui`) с выносом фонового ассистента в `service/SafetyCoPilotRuntime.kt` (`service/` = 14/15), 0 пересечения файлов между параллельными `share`-ворктри, 0 FBO (`Layers Total = 0.00 KB`) и 0 новых runtime-зависимостей APK.

**Tech Stack:** Kotlin 2.0.21, Jetpack Compose BOM `2024.10.01`, AGP `8.7.3`, Gradle `8.11.1`, JDK 17, JaCoCo, JUnit 4 + `org.xerial:sqlite-jdbc` (только `testImplementation`), PowerShell 5.1+ / Pester 6.2.0 / PSScriptAnalyzer, Node.js (`scripts/build_siberia_mbtiles.mjs`).

**Spec:** [`docs/superpowers/specs/2026-11-30-drivedeck-v304-audit-design.md`](../specs/2026-11-30-drivedeck-v304-audit-design.md)

## Global Constraints

- Версия: `versionCode = 8`, `versionName = "3.0.4"`, `applicationId = "tools.hulauncher"`, сертификат `cf18fdc623588d040a1514fc50677ab29f8dfa3c7bb3629d38d2f77f744601da`.
- APK-гигиена: pure-DEX (`0` `.so`, 1 `classes.dex`, `useLegacyPackaging = false`), `0` Material3, `0` `ProcessLifecycle`, `0` `Log.v|d|i` в release DEX, `0` новых runtime-зависимостей.
- Deslop 6/6: каждый `main` `.kt` `<= 800` LOC; каждая папка `main` и `test` `<= 15` файлов (`domain/` = 15/15, `ui/components/` = 15/15 — не добавлять файлы; `w1-core-runtime` владеет слотом #15 в `data/` при необходимости; `w1-build-sec` использует `data/security/` при разбиении `DataSecurityGuards.kt`; `LacettiRoot.kt` принадлежит только Волне 2).
- Сложность: затрагиваемые не-Compose функции `< 50` LOC, вложенность `<= 4`; `0` `StateFlow.value` в `@Composable`; `0` Kotlin warnings; `0` `lintRelease` errors.
- Drive-Lock: НЕ блокирует `⚙ Тема`, навигацию, медиа, радио, меню приложений, карту и кнопки вождения; скрывает только `Виджеты` в шапке и `⚙` слотов на карточках при `>= 10 км/ч` (гистерезис `< 5 км/ч`), в `TeyesCockpitScreen` подменяет `Правка` на `★ Места` без скачка высоты, и отключается тумблером `hideEditControlsWhileDriving` в настройках.
- Модели и квота: строго `gemini-4-neon-xhigh` (модель не менять), пауза при квоте `<= 4%` и сбросе `> 2ч`. `git push` — только по команде пользователя.

## Review Focus (5 критических граничных сценариев для тестов и судей)

1. **Валидный MBTiles с `PRIMARY KEY` (`sqlite_autoindex_*`, `sql IS NULL`) vs вредоносный MBTiles с `TRIGGER`/`VIEW`/expression-index** → закреплено за **Задачей 3** (`w1-build-sec`) и real-SQLite тестом в **Задаче 16** (`w3-hardcore-qa`).
2. **GeoDNS/CDN смена публичного IP на Pie OkHttp vs DNS-rebinding на `127.0.0.1`/`169.254.169.254` и вызов zero-arg `createSocket()`** → закреплено за **Задачей 4** (`w1-build-sec`).
3. **Гонка быстрого `clearRoute()` → `startRoute()` на Main + IO потоках** (старый delete не должен стереть новый сохранённый маршрут) → закреплено за **Задачей 9** (`w1-core-runtime`) и **Задачей 16** (`w3-hardcore-qa`).
4. **Перехват BT Audio → пауза плеера → повторный Play того же трека** + **фоновая езда >15 мин с открытыми Яндекс Картами (UI в `onStop`)** → закреплено за **Задачами 6 и 7** (`w1-core-runtime`).
5. **Переход скорости `9.9 → 10.0 → 5.0 → 4.9 км/ч` при активном `editMode` во всех 3 скинах** (автовыход из `editMode`, ноль скачка вертикальной панели `TeyesCockpit`, `⚙ Тема` остаётся доступной, тумблер `hideEditControlsWhileDriving=false` мгновенно всё возвращает) → закреплено за **Задачами 6 и 12** (`w1-core-runtime` + `w2-ui-ux`).

---

## Волна 1 (2 параллельных `workspace:"share"` ворктри, 0 пересечения файлов)

### Ворктри 1A: `w1-build-sec`

**Эксклюзивное владение файлами:** `.github/workflows/ci.yml`, `app/build.gradle.kts`, `app/proguard-rules.pro`, `app/src/main/baseline-prof.txt`, `app/src/main/java/tools/hulauncher/data/DataSecurityGuards.kt` (+ `data/security/` при разбиении), `MbtilesReader.kt`, `MbtilesStorage.kt`, `scripts/build_siberia_mbtiles.mjs`, `build.ps1`, `tools/bench/*`, `app/src/test/.../data/DataSecurityHardeningTest.kt`, `app/src/test/.../data/MbtilesPieSecurityTest.kt` (новый, `test/data/` 14/15).

#### Task 1: P0 CI Signing Guard, `useLegacyPackaging=false`, v3.0.4 bump, JaCoCo & CI Pinning
- **Files:** Modify `app/build.gradle.kts`, `.github/workflows/ci.yml`
- **Interfaces:** Produces Gradle tasks `jacocoPureJvmBranchReport`, `jacocoPureJvmBranchCheck`; `testImplementation("org.xerial:sqlite-jdbc:3.46.1.3")`.
- [ ] **Step 1:** В `app/build.gradle.kts` заменить substring-гарду `gradle.taskGraph.whenReady` на точный allowlist `setOf("assembleRelease", "bundleRelease", "packageRelease", "signReleaseBundle", "validateSigningRelease")`; задать `versionCode = 8`, `versionName = "3.0.4"`, `packaging { dex { useLegacyPackaging = false } }`.
- [ ] **Step 2:** Подключить плагин `jacoco`, создать `jacocoPureJvmBranchReport` (XML/HTML) и `jacocoPureJvmBranchCheck` (`BRANCH >= 0.95` на pure-JVM фильтрах из Спеки §4 #3; в Волне 1 report работает всегда, `check` активируется/проходит в Волне 3 — либо сразу проверить текущее значение), добавить `testImplementation("org.xerial:sqlite-jdbc:3.46.1.3")`.
- [ ] **Step 3:** В `.github/workflows/ci.yml` зафиксировать версии `Pester` и `PSScriptAnalyzer`, убрать ненужный `-SkipPublisherCheck` (если поддерживается), проверить Node 24-совместимые SHA actions, добавить `jacocoPureJvmBranchReport` в CI.
- [ ] **Step 4:** Проверить запуск `./gradlew testDebugUnitTest testReleaseUnitTest lintRelease compileReleaseArtProfile minifyReleaseWithR8 --no-daemon` БЕЗ env-секретов подписи и с временно убранными signing-свойствами (симуляция GitHub CI) → PASS.
- [ ] **Step 5:** Атомарный коммит `fix(build,ci): narrow release signing guard, enable uncompressed DEX & JaCoCo`.

#### Task 2: `baseline-prof.txt` Frame-1 Startup Alignment
- **Files:** Modify `app/src/main/baseline-prof.txt`, `app/proguard-rules.pro` (при необходимости).
- [ ] **Step 1:** Перевести дефолтный скин `AmbientHorizonScreenKt` (+ Frame-1 листья) в `L` + `HSPL`, перевести `TeyesCockpitScreenKt` в `HPL`, добавить `HPL` для `SavedPlacesOverlayKt`, `CustomizerSafetyCardKt`, `PinAppPickerOverlayKt`, `ObdBleAndroidRuntime`, `SafetyCoPilotRuntime`, удалить 18 мёртвых правил на R8-инлайненные классы, обновить заголовок на `3.0.4`.
- [ ] **Step 2:** Прогнать `compileReleaseArtProfile` + `verifyReleaseNoGraphicsPathJni` → PASS.
- [ ] **Step 3:** Атомарный коммит `perf(art): align baseline-prof.txt S-startup with default AmbientHorizon skin`.

#### Task 3: Pie SQLite 3.22.0 External MBTiles Defense & Private Staging
- **Files:** Modify `MbtilesReader.kt`, `MbtilesStorage.kt`; Create `app/src/test/.../data/MbtilesPieSecurityTest.kt`.
- **Interfaces:** Produces `MbtilesReader.isAllowedExternalMasterRow(type: String?, name: String?, tblName: String?, sql: String?): Boolean` (pure-JVM!), `MbtilesStorage.prepareExternalMbtiles(...)` (выполняется вне `storageLock`, staging в `noBackupFilesDir/ext_mbtiles_stage/`, cap `<= 512 MiB`, `StatFs` запас `>= fileSize + 256 MiB`, fail-closed).
- [ ] **Step 1:** Написать failing-тесты в `MbtilesPieSecurityTest.kt`: реальный SQLite (`sqlite-jdbc`) с `PRIMARY KEY` (`sqlite_autoindex_metadata_1`, `sql=NULL`) → ALLOW; с `TRIGGER`, `VIEW tiles`, `CREATE VIRTUAL TABLE`, expression-index `LOWER(tile_data)` → REJECT; size > 512 MiB / symlink → fail-closed.
- [ ] **Step 2:** Реализовать полный `sqlite_master` allowlist в `MbtilesReader.kt` и приватный staging (`noBackupFilesDir`, `StatFs`, mtime+size cache) в `MbtilesStorage.kt` (функции `< 50L`, nest `<= 4`, обновить комментарий `12.34 MiB WebP`).
- [ ] **Step 3:** Прогнать `./gradlew testDebugUnitTest --tests "*Mbtiles*"` → PASS; атомарный коммит.

#### Task 4: Pie OkHttp `PublicOnlySslSocketFactory` Hardening
- **Files:** Modify `DataSecurityGuards.kt` (при приближении к 800 LOC вынести сетевые гарды в `data/security/`), `DataSecurityHardeningTest.kt`.
- [ ] **Step 1:** Написать failing-тесты в `DataSecurityHardeningTest.kt`: `createSocket()` без аргументов бросает `IOException` (fail-closed, никогда не возвращает не-`SSLSocket`); перегрузки `createSocket(InetAddress/host, ...)` отклоняют не-pinned IP; `createSocket(Socket, ...)` разрешает альтернативный публичный CDN IP и блокирует `127.0.0.1` / `169.254.169.254` / `10.0.0.1`.
- [ ] **Step 2:** Реализовать фикс в `DataSecurityGuards.kt` (удалить `PinningSocket`, проверить `pinnedSet` во всех `InetAddress`/`host` перегрузках, разбить длинные функции `< 50L`, nest `<= 4`).
- [ ] **Step 3:** Прогнать `DataSecurityHardeningTest` + `DataPass2HardeningTest` → PASS; атомарный коммит.

#### Task 5: `build_siberia_mbtiles.mjs` WebP + `build.ps1` & `tools/bench/*.ps1` Hardening
- **Files:** Modify `scripts/build_siberia_mbtiles.mjs`, `build.ps1`, `tools/bench/*.ps1`.
- [ ] **Step 1:** В `build_siberia_mbtiles.mjs` добавить `isValidTileBuffer()` (PNG + RIFF/VP8(L) WebP), сохранение существующих WebP тайлов, `--format webp|png`, `--allow-mixed`, `--verify-only`, автодетект `cwebp`/`ffmpeg` с fail-closed при отсутствии кодировщика, UA `'DriveDeckOS/3.0'`.
- [ ] **Step 2:** В `build.ps1` задать дефолтный cert pin `cf18fdc6...01da` (переопределяемый env var) и прогон Debug + Release unit-тестов; в `02-install-and-smoke.ps1` и `03-debloat.ps1` проверять `primary.prof`/`cur.prof` и триггерить `INSTALL_PROFILE` в `-OptimizeDailyApps`; в `04-diag-and-hotfix.ps1` убрать лишнюю респаун-петлю активного `HOME`; исправить 7 non-`Write-Host` предупреждений `PSScriptAnalyzer`.
- [ ] **Step 3:** Добавить/обновить Pester-тесты в `Bench.Pass2.Tests.ps1`; прогнать `Invoke-Pester .\tools\bench`, `PSScriptAnalyzer`, `node --check scripts/build_siberia_mbtiles.mjs` → 0 ошибок; атомарный коммит.

---

### Ворктри 1B: `w1-core-runtime`

**Эксклюзивное владение файлами:** `LacettiApp.kt`, `MainActivity.kt`, `domain/DriverAssistRules.kt`, `domain/WidgetMetricsConfig.kt`, `domain/Elm327Protocol.kt`, `data/TileRepository.kt`, `data/TileDiskCache.kt`, `data/RouteRepository.kt`, `data/SettingsBackupCodec.kt`, `data/PrefsStore.kt`, `service/MediaNotificationListener.kt`, `service/NavMediaHub.kt`, `service/TelemetryHub.kt`, **NEW** `service/SafetyCoPilotRuntime.kt` (`service/` 14/15), соответствующие тесты (кроме `DataSecurityHardeningTest.kt` и `MbtilesPieSecurityTest.kt`).

#### Task 6: Process-Scoped `SafetyCoPilotRuntime` & Non-Blocking Drive-Lock State Machine
- **Files:** Create `service/SafetyCoPilotRuntime.kt`; Modify `domain/DriverAssistRules.kt`, `data/PrefsStore.kt`, `data/SettingsBackupCodec.kt`, `LacettiApp.kt`; Test `domain/SafetyAndSavedPlacesTest.kt`.
- **Interfaces:** Produces `SafetyAlertsConfig.hideEditControlsWhileDriving: Boolean = true`; `SafetyUiState(criticalAlert, dismissedAlertKey, warmupToastVisible, fatigueReminderActive, fatigueDrivingMinutes, driveLockActive)`; `SafetyCoPilotRuntime(chimePlayer, clock)` with `state: StateFlow<SafetyUiState>`, `onSample(...)`, `dismissCriticalAlert()`, `dismissWarmupToast()`, `snoozeFatigueReminder(nowMs)`, `dismissFatigueReminder(nowMs)`; `LacettiApp.safetyCoPilot: SafetyCoPilotRuntime`.
- [ ] **Step 1:** Написать failing-тесты: фоновая езда >15 мин (без UI) не сбрасывает `continuousDrivingMs` и триггерит chime; Drive-Lock включается на `10.0 km/h`, держится на `5.0 km/h`, выключается на `4.9 km/h`, и отключается при `hideEditControlsWhileDriving = false`; backup v4 round-trip сохраняет `hideEditControlsWhileDriving` (а старые v1–v4 без поля дефолтят `true`).
- [ ] **Step 2:** Реализовать `SafetyCoPilotRuntime.kt` (`<= 6` публичных методов, функции `< 50L`, nest `<= 4`), добавить `hideEditControlsWhileDriving` в `DriverAssistRules.kt`/`PrefsStore.kt`/`SettingsBackupCodec.kt`, подключить фоновый коллектор в `LacettiApp.kt` (удерживая `LacettiApp.kt <= 795L`!).
- [ ] **Step 3:** Прогнать тесты `SafetyAndSavedPlacesTest` + `SettingsBackup*` → PASS; атомарный коммит.

#### Task 7: Media BT Takeover Resume Fix, API 26–27 `Icon` Guard & `cachedPkgContexts`
- **Files:** Modify `service/MediaNotificationListener.kt`, `service/NavMediaHub.kt`; Test `service/ServicePass3AuditHardeningTest.kt`.
- [ ] **Step 1:** Написать failing-тесты: BT takeover → pause `controllerA` (`APPLY_REJECTED`) → повторный `PLAYING` того же трека пробивает фильтр и возвращает медиакарточку; API 26–27 `Icon` fail-closed без вызова `loadDrawable()`; очистка `cachedPkgContexts` при ошибке/апдейте пакета.
- [ ] **Step 2:** Внедрить фиксы + узкие `internal` testability seams для `MediaNotificationListener` (вынос скейлинга `TYPE_BITMAP` с Main, кэш с лимитом, функции `< 50L`, nest `<= 4`).
- [ ] **Step 3:** Прогнать `service/*` тесты → PASS; атомарный коммит.

#### Task 8: `TileRepository.reusePool` Offline Pie Gating (`-1.28 MiB` PSS)
- **Files:** Modify `data/TileRepository.kt`; Test `data/TileValidationAndTinterInteractionsTest.kt`.
- [ ] **Step 1:** Написать failing-тест: при `SDK <= 29` и 100% WebP тайлах `reusePool` остаётся `0` после эвикций; при первом PNG-декоде (или `SDK >= 30`) пул активируется.
- [ ] **Step 2:** Добавить флаг `hasNonWebpInBitmapDemand` + узкий `internal` test seam для 5-уровневой загрузки/night-flip; вызов `MbtilesStorage.prepareExternalMbtiles()` выполнять вне `storageLock` (чтобы staging не блокировал кэш).
- [ ] **Step 3:** Прогнать `Tile*` тесты → PASS; атомарный коммит.

#### Task 9: Async `RouteRepository.clearRoute()`, ELM327 `LV RESET`, OBD Speed Demand & API 31+ BT
- **Files:** Modify `data/RouteRepository.kt`, `domain/Elm327Protocol.kt`, `domain/WidgetMetricsConfig.kt`, `LacettiApp.kt`, `MainActivity.kt`.
- [ ] **Step 1:** Написать failing-тесты: `clearRoute()` не блокирует caller и не стирает более новый `startRoute()` (generation guard); `LV RESET` посреди опционального PID сбрасывает `kwpProtocolAcquired=false` без инкремента `unsupportedMisses` и перезапускает `0105`; `computeRequestedObdPids` оставляет `VEHICLE_SPEED` при `OBD_WITH_GPS_FALLBACK` + активном Co-Pilot даже со скрытым `SPEEDOMETER`.
- [ ] **Step 2:** Реализовать все 4 фикса (удерживая `Elm327Protocol.kt <= 800L`, `RouteRepository.kt <= 800L`, `LacettiApp.kt <= 800L`).
- [ ] **Step 3:** Прогнать `Route*`, `Elm327*`, `WidgetMetrics*` тесты → PASS; атомарный коммит.

#### Task 10: Core Complexity Cleanup (`< 50L`, `nest <= 4`, Deslop `6/6`)
- **Files:** Modify `SettingsBackupCodec.kt`, `TelemetryHub.kt`, `TileDiskCache.kt`, `RouteRepository.kt` (при необходимости слот #15 в `data/` или подпакет `data/storage/`).
- [ ] **Step 1:** Разбить `SettingsBackupCodec.decode` (161L) и `writeAtomic` (nest 8), `TelemetryHub.onLocationUpdate` (142L), `TileDiskCache.pruneDirectory` (115L, nest 7), `RouteRepository.writePersistedRoute` (nest 9) на чистые приватные хелперы `< 50L` / `nest <= 4`.
- [ ] **Step 2:** Прогнать `./gradlew testDebugUnitTest testReleaseUnitTest --no-daemon` + скрипт проверки Deslop/LOC/nest → 0 нарушений; атомарный коммит.

**Ворота Волны 1:** Двойной Независимый Суд (`judge1-w1-sec` + `judge2-w1-rt`, read-only `workspace:"inherit"`) проверяет ОБЕ ветки → `2/2 APPROVE` на каждую → координатор делает `git merge --no-ff` в `main` → проверка компиляции `main` → `swarm kill` обоих `share`-ворктри.

---

## Волна 2: UI/UX Апгрейд и полировка кокпита (`w2-ui-ux`, `workspace:"share"` от обновлённого `main`)

**Эксклюзивное владение файлами:** `app/src/main/java/tools/hulauncher/LacettiRoot.kt`, `app/src/main/java/tools/hulauncher/ui/**`, `app/src/test/java/tools/hulauncher/ui/**`.

#### Task 11: Wire `SafetyCoPilotRuntime` + `EngineAlertBanner` Cleanup + `CustomizerSafetyCard` Fixes
- **Files:** Modify `LacettiRoot.kt`, `ui/screens/DashboardModels.kt`, `ui/components/EngineAlertBanner.kt`, `ui/components/CockpitIcons.kt`, `ui/screens/CustomizerSafetyCard.kt`, `ui/screens/PinAppPickerOverlay.kt`.
- [ ] **Step 1:** Удалить 4 `remember {}` гарда из `EngineAlertBannerLeaf` (`366L → <180L`), подключить `state.safetyFlow`; добавить `CockpitIcon.COFFEE_CUP` (0 FBO `drawWithCache`) вместо сырого `"☕"`; форсировать тёмный не-бликующий фон тоста поверх `#000000` `NightHighwayOverlay` даже днём; заменить raw `✓/✕/★` в `PinAppPickerOverlay.kt` на `CockpitVectorIcon`.
- [ ] **Step 2:** В `CustomizerSafetyCard.kt:49` исправить `"при ≤${limitKmh}"` → `"при ≥${limitKmh} км/ч"` и добавить тумблер **«Скрывать правку виджетов в движении (≥10 км/ч)»** (`hideEditControlsWhileDriving`).
- [ ] **Step 3:** Прогнать `ui/*` тесты → PASS; атомарный коммит.

#### Task 12: 6-Button `13.5sp` Dock, Multi-Skin Edit Entry & Non-Blocking Drive-Lock
- **Files:** Modify `ui/screens/DashboardModels.kt`, `ui/screens/AmbientHorizonScreen.kt`, `ui/screens/NightDriveScreen.kt`, `ui/screens/TeyesCockpitScreen.kt`, `ui/components/EditableWidgetFrame.kt`.
- [ ] **Step 1:** Обновить `BottomAutomotiveDock`: 6 кнопок `13.5sp` (`Меню` | `Карты` | `Музыка` | `Радио` | `ZLink` | `Тема`), в `editMode` — 3 кнопки (`✓ Готово` | `⊞ Виджеты (S/M/L)` | `⚙ Тема`).
- [ ] **Step 2:** Добавить в шапку `NightDriveScreen` чип `Виджеты` (аналогично `AmbientHorizonScreen`); подключить `driveLockActive` узким `distinctUntilChanged` листом: при `driveLockActive == true` скрывать только чип `Виджеты` + `⚙` слотов на карточках + автовыход из `editMode`, а в `TeyesCockpitScreen` подменять слот `Правка` в левом рельсе на `★ Места` (0 скачка высоты; `⚙ Тема` и все кнопки вождения всегда работают!).
- [ ] **Step 3:** Обновить `UiZeroFboAndDeslopGuardrailTest.kt` + `UiContrastAndErgonomicsContractTest.kt` → PASS; атомарный коммит.

#### Task 13: Map `★` Long-Press Home, `SavedPlacesOverlay` IME Fix & Visual Polish
- **Files:** Modify `LacettiRoot.kt`, `ui/map/MapOverlayControls.kt`, `ui/map/NativeMapView.kt`, `ui/screens/SavedPlacesOverlay.kt`, `ui/components/ColorWheelPicker.kt`, `ui/screens/CustomizerSheet.kt`.
- [ ] **Step 1:** Добавить `DashboardAction.RouteToHomePlace` и долгий тап (`onLongClick`) на кнопку `★` в `MapOverlayControls.kt` (старт маршрута к первой `HOME`-закладке или открытие `SavedPlacesOverlay` если «Дом» ещё не сохранён).
- [ ] **Step 2:** В `SavedPlacesOverlay.kt` обернуть `BasicTextField` в полноширинный `48dp` `decorationBox` с рамкой фокуса, добавить `DisposableEffect { clearFocus(true); keyboardController?.hide() }` и `end = 6.dp` отступ скроллбара.
- [ ] **Step 3:** Выровнять `[-]` на `10.dp` и ETA-строку в `MapOverlayControls.kt`; квантовать drag цветового круга до `1°` в `ColorWheelPicker.kt`; разбить `NativeMapView` (`639L`) на чистые внутренние helper-функции (0 FBO, `<= 750L`).
- [ ] **Step 4:** Прогнать `ui/*` и `geo/*` тесты → PASS; атомарный коммит.

#### Task 14: Invisible `>= 44dp` Hit-Boxes Across All Compact Controls
- **Files:** Modify `ui/components/RadioCardWidget.kt`, `MediaAndRadioCards.kt`, `TripComputerWidget.kt`, `TripComputerBodies.kt`, `ObdGaugesWidget.kt`, `UtilityWidgets.kt`, `EditableWidgetFrame.kt`, `ui/screens/AppDrawerOverlay.kt`, `ui/map/MapOverlayControls.kt`.
- [ ] **Step 1:** Обеспечить минимальный тач-таргет `>= 44dp` (прозрачные hit-обёртки без визуального раздувания и без FBO) на всех отмеченных `scout-ui` контролах (`SourcePill`, `RadioPreset`/Play/transport, Trip/OBD чипы, Map-пилюли, Pinned `+`, Drawer dots, Edit чипы).
- [ ] **Step 2:** Прогнать `./gradlew testDebugUnitTest testReleaseUnitTest lintRelease` + живой `1280×720` AVD smoke (проверить `Layers Total = 0.00 KB`, `0` клиппинга) → PASS; атомарный коммит.

**Ворота Волны 2:** Двойной Независимый Суд (`judge1-w2-sec` + `judge2-w2-ui` с живым `1280×720` AVD + `gfxinfo` + визуальной проверкой PNG) → `2/2 APPROVE` → `git merge --no-ff` в `main` → `swarm kill w2-ui-ux`.

---

## Волна 3: Hardcore QA, JaCoCo `≥ 95%` и ликвидация `Thread.sleep` (`w3-hardcore-qa`, `workspace:"share"`)

**Эксклюзивное владение файлами:** `app/src/test/**` (каждая подпапка строго `<= 15` файлов!).

#### Task 15: JaCoCo Branch Coverage `>= 95.0%` по всему Pure-JVM ядру
- [ ] **Step 1:** Прогнать `./gradlew jacocoPureJvmBranchReport`, проанализировать XML-отчёт по всем missed branches в `domain/**`, pure-JVM `data/` и `service/` (`RadioProtocol`, `AvrcpMediaParser`, `SafetyCoPilotRuntime`).
- [ ] **Step 2:** Дописать целевые hard-oracle и edge-case тесты (никаких пустых/тавтологических проверок!), чтобы `./gradlew jacocoPureJvmBranchCheck` проходил с **`>= 95.0%` branch coverage** и `0` skipped.
- [ ] **Step 3:** Атомарный коммит `test(coverage): achieve >= 95% JaCoCo branch coverage on pure-JVM core`.

#### Task 16: Runtime Orchestrator, Concurrency & Real-SQLite Property Tests
- [ ] **Step 1:** Дописать runtime-тесты для `TileRepository` (5 уровней, ancestor crop, Pie WebP `reusePool` gating, live Day/Night flush), `MbtilesReader` (real `sqlite-jdbc` PoCs), `MediaNotificationListener` (BT takeover resume + API 26–27 Icon + cache), `SafetyCoPilotRuntime` (фоновая езда >15 мин + Drive-Lock гистерезис), `RouteRepository` (`clearRoute` vs `startRoute` гонка), `Elm327Protocol` (`LV RESET`).
- [ ] **Step 2:** Прогнать `./gradlew testDebugUnitTest testReleaseUnitTest --no-daemon` → 100% PASS; атомарный коммит.

#### Task 17: Ликвидация всех 37 хрупких `Thread.sleep` в тестах
- [ ] **Step 1:** Заменить `Thread.sleep` во всех 10 тестовых наборах на `CountDownLatch`, `CompletableDeferred` или инъектированные виртуальные часы.
- [ ] **Step 2:** Прогнать `testDebugUnitTest testReleaseUnitTest` дважды подряд, подтвердить `0` флаков и `0` `Thread.sleep` в assertions; атомарный коммит.

**Ворота Волны 3:** Двойной Независимый Суд (`judge1-w3-sec` + `judge2-w3-qa`, проверка JaCoCo XML `>= 95%`, 0 skipped, 0 `Thread.sleep`, реальные PoC) → `2/2 APPROVE` → `git merge --no-ff` в `main` → `swarm kill w3-hardcore-qa`.

---

## Волна 4: Верховный Двойной Суд и Релизные ворота `v3.0.4`

#### Task 18: Верховный Двойной Суд по всему `git diff a33d703..HEAD`
- [ ] Два свежих read-only Верховных Судьи (`supreme-judge-1` Безопасность/PoC/Secrets + `supreme-judge-2` Рантайм/AVD/Deslop/JaCoCo/Bench/CI) проверяют ВЕСЬ совокупный diff с начала релиза. При любом P0/P1/P2 — фикс-ворктри + ре-аудит до `2/2 APPROVE`.

#### Task 19: Финальные автоскриншоты, документация, релизные ворота и артефакты (БЕЗ `git push`)
- [ ] Снять свежие `1280×720` скриншоты на AVD (с программной валидацией PNG magic/IHDR/dimensions и визуальным осмотром + `dumpsys gfxinfo` `Layers Total = 0.00 KB` + `logcat` 0 errors) и обновить `docs/images/*.png`.
- [ ] Синхронизировать `README.md`, `README.en.md`, `docs/ARCHITECTURE.md`, `docs/BENCH_AND_DEBLOAT.md`, `docs/USER_GUIDE.md` с точными цифрами `v3.0.4` (размер APK, SHA-256, JaCoCo branch %, количество тестов).
- [ ] Прогнать ВСЕ финальные ворота:
  1. `./gradlew testDebugUnitTest testReleaseUnitTest lintRelease jacocoPureJvmBranchCheck compileReleaseArtProfile minifyReleaseWithR8 --no-daemon --console=plain` (плюс симуляция CI без env-секретов подписи!).
  2. `Invoke-Pester .\tools\bench` (`0` failed / `0` skipped) + `PSScriptAnalyzer` (`0` Errors, `0` non-WriteHost warnings, `0E/0W/0I` на тестах).
  3. `node --check scripts/build_siberia_mbtiles.mjs`.
  4. `build.ps1` + `apksigner` V1/V2/V3 verify + повторный `build.ps1 -SkipTests` для подтверждения **100% побитового детерминизма SHA-256**.
  5. Живой smoke-тест подписанного APK `v3.0.4` на AVD.
  6. Скопировать в `d:\AntigravityProjects\car-cu\apk\DriveDeck-OS-v3.0.4-armeabi-v7a.apk` и `DriveDeck-OS-v3.0.4-sha256.txt`.
- [ ] **СТОП перед `git push`** — доложить пользователю полную сводку и ждать явной команды на пуш/релиз.
