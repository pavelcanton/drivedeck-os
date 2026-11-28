package tools.hulauncher.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class YandexNavInteractionsTest {

    // -------------------------------------------------------------------------
    // Group 1: YandexNavParser.parse (5 interaction tests)
    // -------------------------------------------------------------------------

    @Test
    fun parse_nominalAllFourNavPackagesWithSeparatedDistanceRemainingAndArrivalTime() {
        // Yandex Maps RU with extraLines separating next-maneuver distance from total remaining distance/time/arrival
        val ym = YandexNavParser.parse(
            packageName = "ru.yandex.yandexmaps",
            title = "300 м • Поверните направо",
            text = "проспект Ленина",
            subText = null,
            extraLines = listOf("12 мин · 8,4 км · 19:20")
        )
        assertTrue(ym is NavParseResult.Maneuver)
        val ymInstr = (ym as NavParseResult.Maneuver).instruction
        assertEquals("↱", ymInstr.icon)
        assertEquals("300 м", ymInstr.distance)
        assertEquals("проспект Ленина", ymInstr.streetOrAction)
        assertEquals("8,4 км", ymInstr.remainingDistance)
        assertEquals("12 мин", ymInstr.remainingTime)
        assertEquals("19:20", ymInstr.arrivalTime)
        assertEquals("12 мин", ymInstr.eta)
        assertEquals("ru.yandex.yandexmaps", ymInstr.sourcePackage)

        // Yandex Navigator RU
        val yn = YandexNavParser.parse(
            packageName = "ru.yandex.yandexnavi",
            title = "1,2 км • Держитесь левее",
            text = "Трасса Р-255",
            subText = "1 ч 15 мин • 94 км • 20:45"
        ) as NavParseResult.Maneuver
        assertEquals("↖", yn.instruction.icon)
        assertEquals("1,2 км", yn.instruction.distance)
        assertEquals("94 км", yn.instruction.remainingDistance)
        assertEquals("1 ч 15 мин", yn.instruction.remainingTime)
        assertEquals("20:45", yn.instruction.arrivalTime)

        // 2GIS RU
        val dgis = YandexNavParser.parse(
            packageName = "ru.dublgis.dgismobile",
            title = "450 м • Круговое движение",
            text = "ул. Советская",
            subText = "8 мин"
        ) as NavParseResult.Maneuver
        assertEquals("⟲", dgis.instruction.icon)
        assertEquals("450 м", dgis.instruction.distance)
        assertEquals("8 мин", dgis.instruction.remainingTime)

        // Google Maps EN
        val gmaps = YandexNavParser.parse(
            packageName = "com.google.android.apps.maps",
            title = "600 m • Turn left",
            text = "Main Ave",
            subText = "22 min · 14.5 km · 18:05"
        ) as NavParseResult.Maneuver
        assertEquals("↰", gmaps.instruction.icon)
        assertEquals("600 m", gmaps.instruction.distance)
        assertEquals("14.5 km", gmaps.instruction.remainingDistance)
        assertEquals("22 min", gmaps.instruction.remainingTime)
        assertEquals("18:05", gmaps.instruction.arrivalTime)
    }

    @Test
    fun parse_unicodeSpacesDistanceEtaClock24hBoundariesAndStreetNameAntiSpam() {
        // NBSP (\u00A0), NNBSP (\u202F), thin space (\u2009), and zero-width chars (\u200B, \uFEFF)
        val unicodeRes = YandexNavParser.parse(
            packageName = "ru.yandex.yandexmaps",
            title = "\uFEFF1\u200B,5\u00A0км • Поверните\u202Fнаправо",
            text = "ул. Погодаева", // Must NOT trigger "погода" promo spam!
            subText = "23:59 • 2\u2009ч\u00A05\u202Fмин"
        ) as NavParseResult.Maneuver
        assertEquals("↱", unicodeRes.instruction.icon)
        assertEquals("1,5 км", unicodeRes.instruction.distance)
        assertEquals("23:59", unicodeRes.instruction.arrivalTime)
        assertEquals("2 ч 5 мин", unicodeRes.instruction.remainingTime)

        // Invalid 24h clock "25:99" must NOT match arrivalTime while valid "0:05" does
        val badClock = YandexNavParser.parse(
            packageName = "ru.yandex.yandexmaps",
            title = "200 м • Прямо",
            text = "пр. Шахтёров",
            subText = "25:99"
        ) as NavParseResult.Maneuver
        assertEquals("", badClock.instruction.arrivalTime)

        val earlyClock = YandexNavParser.parse(
            packageName = "ru.yandex.yandexmaps",
            title = "200 м • Прямо",
            text = "пр. Шахтёров",
            subText = "0:05"
        ) as NavParseResult.Maneuver
        assertEquals("0:05", earlyClock.instruction.arrivalTime)
    }

    @Test
    fun parse_nonNavPackagesSpamPromoBlankAndFinishKeywordsHandled() {
        assertEquals(NavParseResult.Ignored, YandexNavParser.parse("com.whatsapp", "300 м • Направо", "ул. Ленина"))
        assertEquals(NavParseResult.Ignored, YandexNavParser.parse("ru.yandex.yandexmaps", null, null, null))
        assertEquals(NavParseResult.Ignored, YandexNavParser.parse("ru.yandex.yandexmaps", "   ", "\u200B"))
        assertEquals(NavParseResult.Ignored, YandexNavParser.parse("ru.yandex.yandexmaps", "Яндекс Карты работают в фоне", "Поиск спутников"))
        assertEquals(NavParseResult.Ignored, YandexNavParser.parse("ru.yandex.yandexnavi", "Скидка на заправке 10%", "Яндекс Заправки"))
        assertEquals(NavParseResult.Ignored, YandexNavParser.parse("ru.yandex.yandexmaps", "Просто текст без маневра", "без дистанции"))

        // Finish keywords in title, text, subText, or extraLines -> RouteFinished
        assertEquals(NavParseResult.RouteFinished, YandexNavParser.parse("ru.yandex.yandexmaps", "Вы приехали", "ул. Весенняя, 10"))
        assertEquals(NavParseResult.RouteFinished, YandexNavParser.parse("ru.yandex.yandexnavi", "Маршрут завершён", null))
        assertEquals(NavParseResult.RouteFinished, YandexNavParser.parse("com.google.android.apps.maps", "You have arrived", "Destination reached"))
        assertEquals(NavParseResult.RouteFinished, YandexNavParser.parse("ru.yandex.yandexmaps", "10 м", "Дом", extraLines = listOf("Точка назначения")))
    }

    @Test
    fun parse_multiTurnTripStreamFromStartThroughTurnsToRouteFinished() {
        val stream = listOf(
            YandexNavParser.parse("ru.yandex.yandexmaps", "1,4 км • Прямо", "проспект Октябрьский", "14 мин · 6,2 км · 18:30"),
            YandexNavParser.parse("ru.yandex.yandexmaps", "300 м • Поверните направо", "ул. Терешковой", "10 мин · 4,8 км · 18:30"),
            YandexNavParser.parse("ru.yandex.yandexmaps", "150 м • Разворот", "Кузнецкий проспект", "4 мин · 1,2 км · 18:31"),
            YandexNavParser.parse("ru.yandex.yandexmaps", "Поверните налево", "Во двор", "1 мин"),
            YandexNavParser.parse("ru.yandex.yandexmaps", "Вы прибыли", "Пункт назначения")
        )
        assertEquals("↑", (stream[0] as NavParseResult.Maneuver).instruction.icon)
        assertEquals("↱", (stream[1] as NavParseResult.Maneuver).instruction.icon)
        assertEquals("↶", (stream[2] as NavParseResult.Maneuver).instruction.icon)
        // Maneuver without distance still parses with fallback distance "Скоро"
        val noDist = (stream[3] as NavParseResult.Maneuver).instruction
        assertEquals("↰", noDist.icon)
        assertEquals("Скоро", noDist.distance)
        assertEquals(NavParseResult.RouteFinished, stream[4])
    }

    @Test
    fun parse_deterministicRepeatedCallsAcrossIdenticalInputs() {
        val first = YandexNavParser.parse(
            packageName = "ru.yandex.yandexmaps",
            title = "750 м • Держитесь правее",
            text = "съезд на ул. Кольцевая",
            subText = "19:15",
            extraLines = listOf("750 м • Держитесь правее", "22 мин · 15,3 км")
        )
        repeat(20) {
            val again = YandexNavParser.parse(
                packageName = "ru.yandex.yandexmaps",
                title = "750 м • Держитесь правее",
                text = "съезд на ул. Кольцевая",
                subText = "19:15",
                extraLines = listOf("750 м • Держитесь правее", "22 мин · 15,3 км")
            )
            assertEquals(first, again)
        }
    }

    // -------------------------------------------------------------------------
    // Group 2: YandexNavParser.shouldClearOnNotificationRemoved (5 interaction tests)
    // -------------------------------------------------------------------------

    @Test
    fun shouldClearOnNotificationRemoved_exactMatchingKeyClearsActiveHud() {
        val key = "0|ru.yandex.yandexmaps|1001|nav_ongoing|10123"
        assertTrue(YandexNavParser.shouldClearOnNotificationRemoved(key, key))
    }

    @Test
    fun shouldClearOnNotificationRemoved_caseWhitespaceAndPrefixMismatchPreservesHud() {
        val active = "0|ru.yandex.yandexmaps|1001|nav|10123"
        assertFalse(YandexNavParser.shouldClearOnNotificationRemoved(active, "0|ru.yandex.yandexmaps|1002|promo|10123"))
        assertFalse(YandexNavParser.shouldClearOnNotificationRemoved(active, active.uppercase()))
        assertFalse(YandexNavParser.shouldClearOnNotificationRemoved(active, "$active "))
        assertFalse(YandexNavParser.shouldClearOnNotificationRemoved(active, active.dropLast(1)))
    }

    @Test
    fun shouldClearOnNotificationRemoved_nullAndEmptyKeyCombinationsHandledSafely() {
        assertFalse(YandexNavParser.shouldClearOnNotificationRemoved(null, null))
        assertFalse(YandexNavParser.shouldClearOnNotificationRemoved(null, "0|ru.yandex.yandexmaps|1|null|100"))
        assertFalse(YandexNavParser.shouldClearOnNotificationRemoved("0|ru.yandex.yandexmaps|1|null|100", null))
        assertTrue(YandexNavParser.shouldClearOnNotificationRemoved("", ""))
        assertFalse(YandexNavParser.shouldClearOnNotificationRemoved("", "nonempty"))
    }

    @Test
    fun shouldClearOnNotificationRemoved_midRouteKeySwitchIgnoresStaleOldKeyRemoval() {
        val oldKey = "0|ru.yandex.yandexmaps|1001|null|10123"
        val newKey = "0|ru.yandex.yandexnavi|2002|null|10124"

        // User switches from Yandex Maps to Yandex Navigator; removing old Maps notification must NOT clear new HUD
        var activeKey: String? = newKey
        if (YandexNavParser.shouldClearOnNotificationRemoved(activeKey, oldKey)) {
            activeKey = null
        }
        assertEquals(newKey, activeKey)

        // Removing the active Navigator notification DOES clear HUD
        if (YandexNavParser.shouldClearOnNotificationRemoved(activeKey, newKey)) {
            activeKey = null
        }
        assertEquals(null, activeKey)
    }

    @Test
    fun shouldClearOnNotificationRemoved_repeatedRemovalsIdempotent() {
        val key = "0|ru.dublgis.dgismobile|55|nav|10099"
        repeat(10) {
            assertTrue(YandexNavParser.shouldClearOnNotificationRemoved(key, key))
            assertFalse(YandexNavParser.shouldClearOnNotificationRemoved(key, "other"))
        }
    }

    // -------------------------------------------------------------------------
    // Group 3: YandexNavParser.resolveManeuverIcon (5 interaction tests)
    // -------------------------------------------------------------------------

    @Test
    fun resolveManeuverIcon_allNineIconCategoriesInRussianAndEnglish() {
        assertEquals("↶", YandexNavParser.resolveManeuverIcon("выполните разворот"))
        assertEquals("↶", YandexNavParser.resolveManeuverIcon("make a u-turn"))
        assertEquals("⟲", YandexNavParser.resolveManeuverIcon("круговое движение, 2-й съезд"))
        assertEquals("⟲", YandexNavParser.resolveManeuverIcon("enter the roundabout"))
        assertEquals("↗", YandexNavParser.resolveManeuverIcon("держитесь правее"))
        assertEquals("↗", YandexNavParser.resolveManeuverIcon("keep right onto ramp"))
        assertEquals("↗", YandexNavParser.resolveManeuverIcon("slight right"))
        assertEquals("↖", YandexNavParser.resolveManeuverIcon("возьмите левее"))
        assertEquals("↖", YandexNavParser.resolveManeuverIcon("keep left"))
        assertEquals("↱", YandexNavParser.resolveManeuverIcon("поверните направо"))
        assertEquals("↱", YandexNavParser.resolveManeuverIcon("turn right"))
        assertEquals("↰", YandexNavParser.resolveManeuverIcon("поверните налево"))
        assertEquals("↰", YandexNavParser.resolveManeuverIcon("turn left"))
        assertEquals("↑", YandexNavParser.resolveManeuverIcon("двигайтесь прямо"))
        assertEquals("↑", YandexNavParser.resolveManeuverIcon("continue straight"))
        assertEquals("🏁", YandexNavParser.resolveManeuverIcon("финиш через 50 м"))
        assertEquals("🏁", YandexNavParser.resolveManeuverIcon("finish ahead"))
        assertEquals("➤", YandexNavParser.resolveManeuverIcon("проспект ленина"))
    }

    @Test
    fun resolveManeuverIcon_priorityOrderingAndWordBoundaryRejectsSubstrings() {
        // Priority: u-turn > roundabout > keep-right/left > turn-right/left > straight > finish
        assertEquals("↶", YandexNavParser.resolveManeuverIcon("разворот после кругового движения налево"))
        assertEquals("⟲", YandexNavParser.resolveManeuverIcon("круговое движение, затем направо"))
        assertEquals("↗", YandexNavParser.resolveManeuverIcon("держитесь правее, затем прямо"))
        assertEquals("↖", YandexNavParser.resolveManeuverIcon("держитесь левее, затем направо"))

        // English \bright\b and \bleft\b word boundaries must NOT match substrings like "brighton" / "cleft"
        assertEquals("➤", YandexNavParser.resolveManeuverIcon("brighton road"))
        assertEquals("➤", YandexNavParser.resolveManeuverIcon("copyright notice"))
        assertEquals("➤", YandexNavParser.resolveManeuverIcon("cleft avenue"))
        assertEquals("↱", YandexNavParser.resolveManeuverIcon("exit right now"))
        assertEquals("↰", YandexNavParser.resolveManeuverIcon("exit left lane"))
    }

    @Test
    fun resolveManeuverIcon_streetNameHijackImmunityPrefixAndSuffixStreets() {
        // Prefix street names containing maneuver words must be stripped before matching
        assertEquals("↱", YandexNavParser.resolveManeuverIcon("поверните направо на ул. кольцевая"))
        assertEquals("↰", YandexNavParser.resolveManeuverIcon("поверните налево на пр. правый берег"))
        assertEquals("➤", YandexNavParser.resolveManeuverIcon("ул. кольцевая"))
        assertEquals("➤", YandexNavParser.resolveManeuverIcon("проспект левый"))

        // Suffix street names ("кольцевая улица", "правое шоссе") must also be stripped
        assertEquals("↰", YandexNavParser.resolveManeuverIcon("поверните налево на кольцевая улица"))
        assertEquals("➤", YandexNavParser.resolveManeuverIcon("кольцевая улица"))
        assertEquals("➤", YandexNavParser.resolveManeuverIcon("правое шоссе"))
    }

    @Test
    fun resolveManeuverIcon_emptySymbolsZeroWidthAndMixedCaseNormalization() {
        assertEquals("➤", YandexNavParser.resolveManeuverIcon(""))
        assertEquals("➤", YandexNavParser.resolveManeuverIcon("   • · — 12345  "))
        assertEquals("↱", YandexNavParser.resolveManeuverIcon("на\u200Bправо"))
        assertEquals("⟲", YandexNavParser.resolveManeuverIcon("кру\uFEFFговое движение"))
        // resolveManeuverIcon expects lowercase (as passed by parse()), while English WORD_RIGHT_REGEX is IGNORE_CASE
        assertEquals("↱", YandexNavParser.resolveManeuverIcon("TURN RIGHT"))
        assertEquals("↰", YandexNavParser.resolveManeuverIcon("LEFT"))
    }

    @Test
    fun resolveManeuverIcon_deterministicPurityAcrossAllCategories() {
        val inputs = listOf(
            "разворот", "круговое", "правее", "левее", "направо", "налево", "прямо", "финиш", "ул. советская"
        )
        for (input in inputs) {
            val expected = YandexNavParser.resolveManeuverIcon(input)
            repeat(5) {
                assertEquals(expected, YandexNavParser.resolveManeuverIcon(input))
            }
        }
    }

    // -------------------------------------------------------------------------
    // Group 4: Multi-line bigText/textLines/RemoteViews adversarial + <50ms ReDoS (5 tests)
    // -------------------------------------------------------------------------

    @Test
    fun extraLines_bigTextNewlinesAndDuplicateTitleDedupSeparatesManeuverFromRemaining() {
        // Typical Android NotificationCompat.BigTextStyle + RemoteViews scraping duplicates title in extraLines
        val result = YandexNavParser.parse(
            packageName = "ru.yandex.yandexmaps",
            title = "400 м • Налево",
            text = "ул. Красноармейская",
            subText = null,
            extraLines = listOf(
                "400 м • Налево\nул. Красноармейская",
                "Осталось 25 мин • 18,7 км\r\nПрибытие 17:42"
            )
        ) as NavParseResult.Maneuver

        assertEquals("↰", result.instruction.icon)
        assertEquals("400 м", result.instruction.distance)
        assertEquals("18,7 км", result.instruction.remainingDistance)
        assertEquals("25 мин", result.instruction.remainingTime)
        assertEquals("17:42", result.instruction.arrivalTime)
    }

    @Test
    fun extraLines_exactMax8LinesCapAnd512CharTruncationBoundaries() {
        // Line 9+ (beyond MAX_EXTRA_LINES=8) is bounded and ignored, preventing unbounded RemoteViews scrape cost
        val manyExtras = List(8) { i -> "Линия $i" } + listOf("Вы приехали", "99 км • 22:00")
        val parsed = YandexNavParser.parse(
            packageName = "ru.yandex.yandexmaps",
            title = "500 м • Прямо",
            text = "проспект Кузнецкий",
            extraLines = manyExtras
        )
        // Because finish keyword sits at line index 8 (9th non-empty line), it is beyond the 8-line cap
        assertTrue("Expected Maneuver since 9th line is capped", parsed is NavParseResult.Maneuver)
        assertEquals("", (parsed as NavParseResult.Maneuver).instruction.remainingDistance)

        // Exact 512-char truncation boundary on title: maneuver after char 512 is truncated safely
        val padded = "A".repeat(515) + " поверните направо 300 м"
        assertEquals(NavParseResult.Ignored, YandexNavParser.parse("ru.yandex.yandexmaps", padded, null))
    }

    @Test
    fun extraLines_remoteViewsNoiseControlCharsSpamAndFinishInExtraLines() {
        // Extra lines contain maneuver distance when title & text lack it
        val fromExtrasOnly = YandexNavParser.parse(
            packageName = "ru.yandex.yandexmaps",
            title = null,
            text = null,
            subText = null,
            extraLines = listOf("", "   ", "\u200B\uFEFF", "250 м • Направо", "11,2 км • 14 мин • 16:50")
        ) as NavParseResult.Maneuver
        assertEquals("↱", fromExtrasOnly.instruction.icon)
        assertEquals("250 м", fromExtrasOnly.instruction.distance)
        assertEquals("11,2 км", fromExtrasOnly.instruction.remainingDistance)
        assertEquals("14 мин", fromExtrasOnly.instruction.remainingTime)
        assertEquals("16:50", fromExtrasOnly.instruction.arrivalTime)

        // Spam inside extraLines suppresses notification
        val spamInExtra = YandexNavParser.parse(
            packageName = "ru.yandex.yandexmaps",
            title = "300 м • Прямо",
            text = "проспект Ленина",
            extraLines = listOf("Оцените маршрут в приложении")
        )
        assertEquals(NavParseResult.Ignored, spamInExtra)
    }

    @Test
    fun extraLines_yandexMapsFullNotificationEvolutionSequenceFromGuidanceToArrival() {
        // Simulates real-time RemoteViews / InboxStyle updates while approaching a turn in Kemerovo
        val updates = listOf(
            YandexNavParser.parse("ru.yandex.yandexmaps", "800 м", "проспект Советский", null, listOf("800 м • Держитесь правее", "9 мин • 3,5 км • 14:15")),
            YandexNavParser.parse("ru.yandex.yandexmaps", "150 м", "проспект Советский", null, listOf("150 м • Держитесь правее", "8 мин • 2,8 км • 14:15")),
            YandexNavParser.parse("ru.yandex.yandexmaps", "40 м", "Вы приехали", null, listOf("Точка назначения слева"))
        )
        val u0 = (updates[0] as NavParseResult.Maneuver).instruction
        val u1 = (updates[1] as NavParseResult.Maneuver).instruction
        assertEquals("↗", u0.icon)
        assertEquals("800 м", u0.distance)
        assertEquals("3,5 км", u0.remainingDistance)
        assertEquals("150 м", u1.distance)
        assertEquals("2,8 км", u1.remainingDistance)
        assertEquals("14:15", u1.arrivalTime)
        assertEquals(NavParseResult.RouteFinished, updates[2])
    }

    @Test
    fun adversarialRedosGuard_pathologicalRegexInputsCompleteWellUnder50Ms() {
        val digitFlood = "9".repeat(500) + ".9999999999999999999999999999x"
        val streetPrefixFlood = "ул. " + "абвгд-".repeat(80) + "поверните"
        val streetSuffixFlood = "слово ".repeat(80) + "улица"
        val wsFlood = "12" + "\u00A0\u202F\u2009 ".repeat(120) + "ч" + " ".repeat(120) + "34"
        val extraFlood = List(30) { idx -> "$idx $digitFlood\n$streetPrefixFlood\n$streetSuffixFlood" }

        // Warm up regex engine once
        YandexNavParser.parse("ru.yandex.yandexmaps", digitFlood, streetPrefixFlood, wsFlood, extraFlood)

        val startNs = System.nanoTime()
        repeat(20) {
            YandexNavParser.parse("ru.yandex.yandexmaps", digitFlood, streetPrefixFlood, wsFlood, extraFlood)
            YandexNavParser.parse("ru.yandex.yandexnavi", streetSuffixFlood, wsFlood, digitFlood, extraFlood)
        }
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
        assertTrue("Adversarial ReDoS guard exceeded 50 ms budget: ${elapsedMs}ms", elapsedMs < 50.0)
    }

    @Test
    fun adversarialUppercaseCyrillicEnCompoundCollisionsInvalidClockAndObliqueStreets() {
        // 1. Uppercase Cyrillic units (UNICODE_CASE)
        val upperM = YandexNavParser.parse(
            "ru.yandex.yandexmaps", "250 М • Поверните направо", "ул. Ленина", "12 МИН"
        ) as NavParseResult.Maneuver
        assertEquals("↱", upperM.instruction.icon)
        assertEquals("250 М", upperM.instruction.distance)
        assertEquals("12 МИН", upperM.instruction.eta)
        assertEquals("12 МИН", upperM.instruction.remainingTime)

        val upperKm = YandexNavParser.parse(
            "ru.yandex.yandexnavi", "1,5 КМ • Прямо", "Трасса Р-255", "1 Ч 15 МИН"
        ) as NavParseResult.Maneuver
        assertEquals("↑", upperKm.instruction.icon)
        assertEquals("1,5 КМ", upperKm.instruction.distance)
        assertEquals("1 Ч 15 МИН", upperKm.instruction.eta)
        assertEquals("1 Ч 15 МИН", upperKm.instruction.remainingTime)

        val upperDistOnly = YandexNavParser.parse("ru.yandex.yandexmaps", "350 М", "ул. Советская")
        assertTrue(upperDistOnly is NavParseResult.Maneuver)
        assertEquals("350 М", (upperDistOnly as NavParseResult.Maneuver).instruction.distance)

        // 2. Mixed-case non-unit rejection ("10 мИН", "5 мА" must not match meters)
        val mixedMin = YandexNavParser.parse(
            "ru.yandex.yandexmaps", "10 мИН • Поверните направо", "ул. Ленина"
        ) as NavParseResult.Maneuver
        assertEquals("Скоро", mixedMin.instruction.distance)
        val mixedMa = YandexNavParser.parse(
            "ru.yandex.yandexmaps", "5 мА • Поверните направо", "ул. Ленина"
        ) as NavParseResult.Maneuver
        assertEquals("Скоро", mixedMa.instruction.distance)
        assertEquals(NavParseResult.Ignored, YandexNavParser.parse("ru.yandex.yandexmaps", "5 мА", "ул. Ленина"))

        // 3. English compound duration "1 h 15 min"
        val enCompound = YandexNavParser.parse(
            "com.google.android.apps.maps", "500 m • Turn right", "Highway 1", "1 h 15 min"
        ) as NavParseResult.Maneuver
        assertEquals("1 h 15 min", enCompound.instruction.eta)
        assertEquals("1 h 15 min", enCompound.instruction.remainingTime)

        // 4. Distance/duration/remaining substring collisions (no blind .replace/.replaceFirst corruption)
        val col1 = YandexNavParser.parse(
            "ru.yandex.yandexmaps", "5 м • Поверните направо", "15 мин • ул. Ленина"
        ) as NavParseResult.Maneuver
        assertEquals("5 м", col1.instruction.distance)
        assertEquals("15 мин", col1.instruction.eta)
        assertEquals("15 мин", col1.instruction.remainingTime)

        val col2 = YandexNavParser.parse(
            "ru.yandex.yandexmaps", "10 м • Поверните направо", "10 мин • ул. Ленина"
        ) as NavParseResult.Maneuver
        assertEquals("10 м", col2.instruction.distance)
        assertEquals("10 мин", col2.instruction.eta)
        assertEquals("10 мин", col2.instruction.remainingTime)

        val col3 = YandexNavParser.parse(
            "ru.yandex.yandexmaps", "50 м • Поверните направо", "250 м • ул. Ленина"
        ) as NavParseResult.Maneuver
        assertEquals("50 м", col3.instruction.distance)
        assertEquals("250 м", col3.instruction.remainingDistance)

        val colExtra = YandexNavParser.parse(
            "ru.yandex.yandexmaps", null, null, null, extraLines = listOf("15 мин • 5 м")
        ) as NavParseResult.Maneuver
        assertEquals("5 м", colExtra.instruction.distance)
        assertEquals("15 мин", colExtra.instruction.eta)
        assertEquals("15 мин", colExtra.instruction.remainingTime)
        assertEquals("", colExtra.instruction.remainingDistance)

        val colTitle = YandexNavParser.parse(
            "ru.yandex.yandexmaps", "5 м • 15 мин • Направо", "25 м"
        ) as NavParseResult.Maneuver
        assertEquals("5 м", colTitle.instruction.distance)
        assertEquals("15 мин", colTitle.instruction.eta)
        assertEquals("25 м", colTitle.instruction.remainingDistance)

        // 5. Invalid 24h clock rejected in ETA_REGEX as well as ARRIVAL_CLOCK_REGEX
        val badClockOnly = YandexNavParser.parse(
            "ru.yandex.yandexmaps", "200 м • Прямо", "пр. Шахтёров", "25:99"
        ) as NavParseResult.Maneuver
        assertEquals("", badClockOnly.instruction.arrivalTime)
        assertEquals("", badClockOnly.instruction.eta)

        val badClockWithDur = YandexNavParser.parse(
            "ru.yandex.yandexmaps", "200 м • Прямо", "пр. Шахтёров", "25:99 • 12 мин"
        ) as NavParseResult.Maneuver
        assertEquals("", badClockWithDur.instruction.arrivalTime)
        assertEquals("12 мин", badClockWithDur.instruction.eta)
        assertEquals("12 мин", badClockWithDur.instruction.remainingTime)

        // 6. Oblique Russian street inflections must not hijack maneuver icon
        val obliqueGen = YandexNavParser.parse(
            "ru.yandex.yandexmaps", "300 м", "Съезд с Кольцевой улицы направо"
        ) as NavParseResult.Maneuver
        assertEquals("↱", obliqueGen.instruction.icon)
        val obliqueNabPrefix = YandexNavParser.parse(
            "ru.yandex.yandexmaps", "200 м", "Поверните направо на набережную Кольцевую"
        ) as NavParseResult.Maneuver
        assertEquals("↱", obliqueNabPrefix.instruction.icon)
        val obliqueNabSuffix = YandexNavParser.parse(
            "ru.yandex.yandexmaps", "200 м", "Поверните налево на Кольцевую набережную"
        ) as NavParseResult.Maneuver
        assertEquals("↰", obliqueNabSuffix.instruction.icon)
        val obliqueIns = YandexNavParser.parse(
            "ru.yandex.yandexmaps", "250 м", "Двигайтесь прямо перед Кольцевой улицей"
        ) as NavParseResult.Maneuver
        assertEquals("↑", obliqueIns.instruction.icon)

        // 7. Mirrored maneuver distance in text must not leak into remainingDistance, while genuine remaining does
        val mirrorExact = YandexNavParser.parse(
            "ru.yandex.yandexmaps", "350 м • Направо", "350 м • Направо"
        ) as NavParseResult.Maneuver
        assertEquals("350 м", mirrorExact.instruction.distance)
        assertEquals("", mirrorExact.instruction.remainingDistance)

        val mirrorWithManeuver = YandexNavParser.parse(
            "ru.yandex.yandexmaps", "350 м", "350 м • Направо"
        ) as NavParseResult.Maneuver
        assertEquals("↱", mirrorWithManeuver.instruction.icon)
        assertEquals("350 м", mirrorWithManeuver.instruction.distance)
        assertEquals("", mirrorWithManeuver.instruction.remainingDistance)

        val mirrorDistOnly = YandexNavParser.parse(
            "ru.yandex.yandexmaps", "350 м", "350 м"
        ) as NavParseResult.Maneuver
        assertEquals("350 м", mirrorDistOnly.instruction.distance)
        assertEquals("", mirrorDistOnly.instruction.remainingDistance)

        val genuineRemainingSameValue = YandexNavParser.parse(
            "ru.yandex.yandexmaps", "50 м • Направо", "50 м • 12 мин"
        ) as NavParseResult.Maneuver
        assertEquals("50 м", genuineRemainingSameValue.instruction.distance)
        assertEquals("50 м", genuineRemainingSameValue.instruction.remainingDistance)
        assertEquals("12 мин", genuineRemainingSameValue.instruction.eta)
        assertEquals("12 мин", genuineRemainingSameValue.instruction.remainingTime)
    }
}
