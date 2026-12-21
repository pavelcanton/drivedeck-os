package tools.hulauncher.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.NavParseResult
import tools.hulauncher.domain.YandexNavParser
import kotlin.random.Random

class YandexNavParserTest {

    @Test
    fun exhaustiveManeuverDistanceStreetEtaMatrixAcrossAllFourPackages() {
        assertEquals(
            setOf(
                "ru.yandex.yandexmaps",
                "ru.yandex.yandexnavi",
                "ru.dublgis.dgismobile",
                "com.google.android.apps.maps",
                "net.osmand.plus",
                "net.osmand",
                "app.organicmaps",
                "app.comaps",
                "com.generalmagic.magicearth"
            ),
            YandexNavParser.NAV_PACKAGES
        )

        data class Case(
            val pkg: String,
            val title: String?,
            val text: String?,
            val subText: String?,
            val expectedIcon: String,
            val expectedDist: String,
            val expectedStreet: String,
            val expectedEta: String
        )

        val cases = listOf(
            Case("ru.yandex.yandexmaps", "250 м • Поверните направо", "проспект Ленина", "18:45", "↱", "250 м", "проспект Ленина", "18:45"),
            Case("ru.yandex.yandexnavi", "1,5 км • Разворот", "Трасса Р-255", "1 ч 15 мин", "↶", "1,5 км", "Трасса Р-255", "1 ч 15 мин"),
            Case("ru.dublgis.dgismobile", "400 м • Держитесь левее", "ул. Советская", "12 мин", "↖", "400 м", "ул. Советская", "12 мин"),
            Case("com.google.android.apps.maps", "500 m • Turn right", "45 min • Highway 1", null, "↱", "500 m", "45 min • Highway 1", "45 min"),
            Case("com.google.android.apps.maps", "1.2 km • Keep right", "Exit 42", "2 h", "↗", "1.2 km", "Exit 42", "2 h"),
            Case("ru.yandex.yandexmaps", "200 м • Круговое движение", "2-й съезд на ул. Кольцевая", "09:05", "⟲", "200 м", "2-й съезд на ул. Кольцевая", "09:05"),
            Case("ru.yandex.yandexmaps", "400 м • Направо", "Прибытие 18:45 • ул. Советская", "12 мин", "↱", "400 м", "Прибытие 18:45 • ул. Советская", "12 мин"),
            Case("ru.yandex.yandexnavi", "1.2 км • Прямо", "пр. Шахтёров", "Прибытие 18:45", "↑", "1.2 км", "пр. Шахтёров", "18:45"),
            // Multi-line notification + emojis + punctuation
            Case("ru.yandex.yandexmaps", "🚗 350 м • Поверните налево", "ул. Кирова\n2-я полоса 🚦", "⏱ 7 мин", "↰", "350 м", "ул. Кирова\n2-я полоса 🚦", "7 мин"),
            // Distance-only fallback & distanceless fallback
            Case("ru.yandex.yandexmaps", "350 м", "", null, "➤", "350 м", "Двигайтесь по маршруту", ""),
            Case("ru.yandex.yandexmaps", "Поверните налево", "ул. Кирова", null, "↰", "Скоро", "ул. Кирова", ""),
            Case("ru.yandex.yandexmaps", "200 м • Направо", "⛽ Заправка Газпромнефть", null, "↱", "200 м", "⛽ Заправка Газпромнефть", "")
        )

        for ((idx, c) in cases.withIndex()) {
            val res = YandexNavParser.parse(c.pkg, c.title, c.text, c.subText)
            assertTrue("Case #$idx expected Maneuver, got $res", res is NavParseResult.Maneuver)
            val nav = (res as NavParseResult.Maneuver).instruction
            assertEquals("Case #$idx icon", c.expectedIcon, nav.icon)
            assertEquals("Case #$idx distance", c.expectedDist, nav.distance)
            assertEquals("Case #$idx streetOrAction", c.expectedStreet, nav.streetOrAction)
            assertEquals("Case #$idx eta", c.expectedEta, nav.eta)
            assertEquals("Case #$idx sourcePackage", c.pkg, nav.sourcePackage)
        }
    }

    @Test
    fun parsesDistancesAndEtasWithUnicodeNonBreakingThinAndZeroWidthSpaces() {
        // Real Android ICU/Russian notifications from Yandex Maps & Google Maps frequently format
        // distances/ETAs with U+00A0 (NBSP), U+202F (NNBSP), U+2009 (thin space), or zero-width marks.
        val nbspCases = listOf(
            Triple("250\u00A0м • Поверните направо", "ул. Ленина", "12\u00A0мин") to ("250\u00A0м" to "12\u00A0мин"),
            Triple("1,5\u00A0км • Прямо", "пр. Шахтёров", "1\u00A0ч\u00A015\u00A0мин") to ("1,5\u00A0км" to "1\u00A0ч\u00A015\u00A0мин"),
            Triple("300\u202Fм • Поверните налево", "ул. Кирова", "8\u202Fмин") to ("300\u202Fм" to "8\u202Fмин"),
            Triple("450\u2009м • Держитесь правее", "Трасса Р-255", "5\u2009мин") to ("450\u2009м" to "5\u2009мин")
        )
        for ((input, expected) in nbspCases) {
            val (title, text, sub) = input
            val res = YandexNavParser.parse("ru.yandex.yandexmaps", title, text, sub)
            assertTrue("Unicode-space input '$title' must parse as Maneuver", res is NavParseResult.Maneuver)
            val nav = (res as NavParseResult.Maneuver).instruction
            assertEquals(
                "Unicode-space distance failed to parse for '$title' (degraded to '${nav.distance}')",
                expected.first.replace(Regex("[\u00A0\u2009\u202F]"), " "),
                nav.distance.replace(Regex("[\u00A0\u2009\u202F]"), " ")
            )
            assertEquals(
                "Unicode-space ETA failed to parse for '$sub'",
                expected.second.replace(Regex("[\u00A0\u2009\u202F]"), " "),
                nav.eta.replace(Regex("[\u00A0\u2009\u202F]"), " ")
            )
        }

        // Distance-only notification with NBSP ("350\u00A0м") MUST NOT be dropped as Ignored!
        val nbspDistOnly = YandexNavParser.parse("ru.yandex.yandexmaps", "350\u00A0м", "ул. Советская")
        assertTrue("Distance-only NBSP notification must not be dropped as Ignored", nbspDistOnly is NavParseResult.Maneuver)

        // Zero-width space / BOM inside notification must not break parsing
        val zwsp = YandexNavParser.parse("ru.yandex.yandexmaps", "\uFEFF250 м\u200B • Поверните направо", "ул. Ленина")
        assertTrue(zwsp is NavParseResult.Maneuver)
        assertEquals("250 м", (zwsp as NavParseResult.Maneuver).instruction.distance)
        assertEquals("↱", zwsp.instruction.icon)
    }

    @Test
    fun streetNameStrippingPreventsIconHijackAndFalseSpamAcrossRussianAndEnglishStreets() {
        val streetCases = listOf(
            Triple("300 м • Поверните направо", "ул. Кольцевая", "↱"),
            Triple("300 м", "Поверните направо на ул. Кольцевая", "↱"),
            Triple("150 м", "Поверните налево на ул. Кольцевая", "↰"),
            Triple("500 м", "ул. Кольцевая", "➤"),
            Triple("200 м", "Круговое движение, 2-й съезд на ул. Кольцевая", "⟲"),
            Triple("300 м", "Поверните направо на ул. Большая Кольцевая", "↱"),
            Triple("150 м", "Поверните налево на ул. 1-я Кольцевая", "↰"),
            Triple("250 м", "Поверните направо на 2-ю Кольцевую улицу", "↱"),
            Triple("400 м", "ул. Кольцевая, затем поверните направо", "↱"),
            Triple("350 м • Поверните направо", "ул. Погодаева", "↱")
        )
        for ((title, text, expectedIcon) in streetCases) {
            val res = YandexNavParser.parse("ru.yandex.yandexmaps", title, text)
            assertTrue("Expected Maneuver for '$title' / '$text', got $res", res is NavParseResult.Maneuver)
            assertEquals("Icon hijack for '$title' / '$text'", expectedIcon, (res as NavParseResult.Maneuver).instruction.icon)
        }

        // English street names containing "right"/"left" substrings ("Brighton") must not hijack icon
        val g1 = YandexNavParser.parse("com.google.android.apps.maps", "300 m", "Continue on Brighton Ave") as NavParseResult.Maneuver
        assertEquals("↑", g1.instruction.icon)
        val g2 = YandexNavParser.parse("com.google.android.apps.maps", "200 m", "Turn left onto Brighton Rd") as NavParseResult.Maneuver
        assertEquals("↰", g2.instruction.icon)

        // All maneuver icon branches (Russian & English)
        val iconMatrix = mapOf(
            "разворот через 100 м" to "↶",
            "make a u-turn ahead" to "↶",
            "круговое движение 2 съезд" to "⟲",
            "enter the roundabout" to "⟲",
            "держитесь правее" to "↗",
            "keep right onto ramp" to "↗",
            "slight right" to "↗",
            "держитесь левее" to "↖",
            "keep left at fork" to "↖",
            "slight left" to "↖",
            "поверните направо" to "↱",
            "въезд справа" to "↱",
            "turn right" to "↱",
            "поверните налево" to "↰",
            "съезд слева" to "↰",
            "turn left" to "↰",
            "прямо 2 км" to "↑",
            "go straight" to "↑",
            "continue ahead" to "↑",
            "финиш через 50 м" to "🏁",
            "finish line" to "🏁",
            "ул. Советская" to "➤"
        )
        for ((phrase, expected) in iconMatrix) {
            assertEquals("Icon mismatch for '$phrase'", expected, YandexNavParser.resolveManeuverIcon(phrase))
        }
    }

    @Test
    fun filtersSpamPackagesFinishKeywordsAndNotificationRemovalKeysStrictly() {
        // Non-navigation packages always ignored
        assertEquals(NavParseResult.Ignored, YandexNavParser.parse("com.whatsapp", "250 м направо", "Чат"))
        assertEquals(NavParseResult.Ignored, YandexNavParser.parse("", "250 м направо", "ул. Ленина"))

        // Spam notifications always ignored
        val spamPayloads = listOf(
            "Яндекс Карты" to "Яндекс Карты работают в фоне",
            "Навигатор" to "Работает в фоне",
            "Поиск спутников" to "Подождите",
            "Скидка на заправку 10%" to "Оплата заправки в приложении",
            "Кэшбэк на заправку" to "Акция дня",
            "Погода в Кемерово" to "+5°C, ясно",
            "Оцените поездку" to "5 звёзд"
        )
        for ((title, text) in spamPayloads) {
            assertEquals("Spam '$title' / '$text' must be Ignored", NavParseResult.Ignored, YandexNavParser.parse("ru.yandex.yandexmaps", title, text))
        }

        // All finish keywords detected across title, text, and subText
        val finishPhrases = listOf(
            "Вы приехали",
            "Вы прибыли на место",
            "Маршрут завершён",
            "Точка назначения достигнута",
            "You have arrived",
            "Destination reached"
        )
        for (phrase in finishPhrases) {
            assertEquals(NavParseResult.RouteFinished, YandexNavParser.parse("ru.yandex.yandexmaps", phrase, "ул. Ленина"))
            assertEquals(NavParseResult.RouteFinished, YandexNavParser.parse("ru.dublgis.dgismobile", "50 м", phrase))
            assertEquals(NavParseResult.RouteFinished, YandexNavParser.parse("com.google.android.apps.maps", "50 m", "Main St", phrase))
        }

        // Exact key matching on notification removal
        val keyA = "0|ru.yandex.yandexmaps|42|null|101"
        val keyB = "0|ru.yandex.yandexmaps|99|null|101"
        assertTrue(YandexNavParser.shouldClearOnNotificationRemoved(keyA, keyA))
        assertFalse(YandexNavParser.shouldClearOnNotificationRemoved(keyA, keyB))
        assertFalse(YandexNavParser.shouldClearOnNotificationRemoved(null, keyA))
        assertFalse(YandexNavParser.shouldClearOnNotificationRemoved(keyA, null))
        assertFalse(YandexNavParser.shouldClearOnNotificationRemoved(null, null))
    }

    @Test
    fun adversarial10000CharRedosStressBenchmarkCompletesUnder50Ms() {
        val vectors = listOf(
            "10k_digits_distance_eta" to Triple("9".repeat(10_000) + "!", "", null),
            "10k_cyrillic_street_suffix" to Triple("100 м", "а".repeat(10_000) + " !", null),
            "10k_street_prefix_repeat" to Triple("100 м", "ул ".repeat(3_333), null),
            "10k_spaces_after_digit" to Triple("1" + " ".repeat(10_000) + "!", "ул. Ленина", null),
            "10k_mixed_alnum_hyphens" to Triple("a-".repeat(5_000) + " !", "9.".repeat(5_000) + "!", "1:".repeat(5_000))
        )

        // Warm up JIT on tiny benign input before timing
        YandexNavParser.parse("ru.yandex.yandexmaps", "100 м • Направо", "ул. Ленина", "12:00")

        for ((name, payload) in vectors) {
            val (title, text, sub) = payload
            val t0 = System.nanoTime()
            YandexNavParser.parse("ru.yandex.yandexmaps", title, text, sub)
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
            assertTrue(
                "ReDoS vulnerability on vector '$name': took ${elapsedMs.toLong()} ms (strict limit < 50 ms)",
                elapsedMs < 50.0
            )
        }
    }

    @Test
    fun nullEmptyAnd500RandomMalformedInputsNeverThrowOrEmitBlankFields() {
        assertEquals(NavParseResult.Ignored, YandexNavParser.parse("ru.yandex.yandexmaps", null, null, null))
        assertEquals(NavParseResult.Ignored, YandexNavParser.parse("ru.yandex.yandexmaps", "   ", "\t\n  ", "  "))
        assertEquals(NavParseResult.Ignored, YandexNavParser.parse("ru.yandex.yandexmaps", "Кемерово", "Центр"))

        val rng = Random(20261128)
        val alphabet = "абвгдеёжзийклмнопрстуфхцчшщъыьэюяАБВГДЕЁЖЗИЙКЛМНОПРСТУФХЦЧШЩ0123456789 .,•·-:\n\t!@#\$%^&*()[]{}kmмчмин"
        val packages = YandexNavParser.NAV_PACKAGES.toList()

        for (i in 0 until 500) {
            fun randStr(): String? = if (rng.nextInt(10) == 0) null else buildString {
                repeat(rng.nextInt(0, 80)) { append(alphabet[rng.nextInt(alphabet.length)]) }
            }
            val pkg = packages[i % packages.size]
            val result = YandexNavParser.parse(pkg, randStr(), randStr(), randStr())
            if (result is NavParseResult.Maneuver) {
                val nav = result.instruction
                assertTrue("icon must be non-empty", nav.icon.isNotEmpty())
                assertTrue("distance must be non-empty", nav.distance.isNotEmpty())
                assertTrue("streetOrAction must be non-empty", nav.streetOrAction.isNotEmpty())
                assertEquals(pkg, nav.sourcePackage)
            }
        }
    }
}
