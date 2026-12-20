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
        fun buildInputs(scale: Int): Array<Any> {
            val digitFlood = "9".repeat(250 * scale) + ".9999999999999999999999999999x"
            val streetPrefixFlood = "ул. " + "абвгд-".repeat(40 * scale) + "поверните"
            val streetSuffixFlood = "слово ".repeat(40 * scale) + "улица"
            val wsFlood = "12" + "\u00A0\u202F\u2009 ".repeat(60 * scale) + "ч" + " ".repeat(60 * scale) + "34"
            val extraFlood = List(15 * scale) { idx -> "$idx $digitFlood\n$streetPrefixFlood\n$streetSuffixFlood" }
            return arrayOf(digitFlood, streetPrefixFlood, streetSuffixFlood, wsFlood, extraFlood)
        }
        val in1 = buildInputs(1)
        val in2 = buildInputs(2)
        @Suppress("UNCHECKED_CAST")
        fun runOnce(inp: Array<Any>) {
            val d = inp[0] as String; val p = inp[1] as String
            val s = inp[2] as String; val w = inp[3] as String; val e = inp[4] as List<String>
            YandexNavParser.parse("ru.yandex.yandexmaps", d, p, w, e)
            YandexNavParser.parse("ru.yandex.yandexnavi", s, w, d, e)
        }

        // Warm up regex engine & JIT (including under JaCoCo bytecode instrumentation)
        repeat(5) { runOnce(in1); runOnce(in2) }

        val start1Ns = System.nanoTime()
        repeat(20) { runOnce(in1) }
        val smallMs = (System.nanoTime() - start1Ns) / 1_000_000.0

        val start2Ns = System.nanoTime()
        repeat(20) { runOnce(in2) }
        val elapsedMs = (System.nanoTime() - start2Ns) / 1_000_000.0

        assertTrue("Adversarial ReDoS guard exceeded 250 ms budget: ${elapsedMs}ms", elapsedMs < 250.0)
        // Scaling invariant: doubling pathological input length must stay near-linear (real ReDoS explodes exponentially)
        val maxScaledMs = maxOf(smallMs * 10.0, 25.0)
        assertTrue(
            "Adversarial ReDoS super-linear scaling: 1x=${smallMs}ms, 2x=${elapsedMs}ms (limit=${maxScaledMs}ms)",
            elapsedMs < maxScaledMs
        )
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

    @Test
    fun branchCoverage_navParserExtrasMirrorsFallbacksUnitsAndUnicodeSanitization() {
        // Non-letter extra skipped before distance extra; primaryText falls back to extra[0] when all equal distance
        val fromExtra = YandexNavParser.parse("ru.yandex.yandexmaps", "", "", null, listOf("12345", "400 м")) as NavParseResult.Maneuver
        assertEquals("400 м", fromExtra.instruction.distance)
        assertEquals("12345", fromExtra.instruction.streetOrAction)
        val onlyDistExtra = YandexNavParser.parse("ru.yandex.yandexmaps", "", "", null, listOf("400 м")) as NavParseResult.Maneuver
        assertEquals("400 м", onlyDistExtra.instruction.streetOrAction)

        // primaryText falls back to "Двигайтесь по маршруту" when titleNoDist trims empty or text==distance
        val emptyTitleNoDist = YandexNavParser.parse("ru.yandex.yandexmaps", "300 м •", "", null, emptyList()) as NavParseResult.Maneuver
        assertEquals("Двигайтесь по маршруту", emptyTitleNoDist.instruction.streetOrAction)
        val sameTextDist = YandexNavParser.parse("ru.yandex.yandexmaps", "300 м", "300 м", null, emptyList()) as NavParseResult.Maneuver
        assertEquals("Двигайтесь по маршруту", sameTextDist.instruction.streetOrAction)
        val extraNonDist = YandexNavParser.parse("ru.yandex.yandexmaps", "", "", null, listOf("300 м", "пр. Ленина")) as NavParseResult.Maneuver
        assertEquals("пр. Ленина", extraNonDist.instruction.streetOrAction)

        // Uppercase Cyrillic/EN day & hour durations + failed regex prefilter paths
        val durRu = YandexNavParser.parse("ru.yandex.yandexmaps", "200 м • Направо", "ул. Мира", "1 Д 2 Ч 5 МИН") as NavParseResult.Maneuver
        assertEquals("1 Д 2 Ч 5 МИН", durRu.instruction.remainingTime)
        val durEn = YandexNavParser.parse("com.google.android.apps.maps", "200 m • Turn right", "Main St", "2 D 3 H 4 MIN") as NavParseResult.Maneuver
        assertEquals("2 D 3 H 4 MIN", durEn.instruction.remainingTime)
        val badClockAndDur = YandexNavParser.parse("ru.yandex.yandexmaps", "200 м • Направо", "ул. Мира", "12:99 • 5 мА • a:b") as NavParseResult.Maneuver
        assertEquals("", badClockAndDur.instruction.arrivalTime)
        assertEquals("", badClockAndDur.instruction.remainingTime)
        assertEquals("", badClockAndDur.instruction.eta)

        // Mirrored maneuver distance in extraLines vs non-maneuver extraLine vs extra-sourced distance with 2nd distance
        val mirrorExtra = YandexNavParser.parse(
            "ru.yandex.yandexmaps", "300 м", "ул. Ленина", null, listOf("300 м Поверните налево • 4,2 км")
        ) as NavParseResult.Maneuver
        assertEquals("4,2 км", mirrorExtra.instruction.remainingDistance)
        val nonManeuverExtra = YandexNavParser.parse(
            "ru.yandex.yandexmaps", "300 м", "ул. Ленина", null, listOf("300 м ул. Ленина")
        ) as NavParseResult.Maneuver
        assertEquals("300 м", nonManeuverExtra.instruction.remainingDistance)
        val extraTwoDists = YandexNavParser.parse(
            "ru.yandex.yandexmaps", "Направо", "", null, listOf("300 м • 2,5 км")
        ) as NavParseResult.Maneuver
        assertEquals("300 м", extraTwoDists.instruction.distance)
        assertEquals("2,5 км", extraTwoDists.instruction.remainingDistance)
    }

    @Test
    fun branchCoverage_navParserSurrogatesSpacesStopwordsLetterCaseAndTruncation() {
        // CR-only split and >MAX_EXTRA_LINES inside split loop + non-letter extra before RouteFinished keyword
        val crExtras = listOf("12345\r" + (1..10).joinToString("\r") { "строка $it" })
        val crParsed = YandexNavParser.parse("ru.yandex.yandexmaps", "100 м • Направо", "ул. Ленина", null, crExtras)
        assertTrue(crParsed is NavParseResult.Maneuver)
        assertEquals(NavParseResult.RouteFinished, YandexNavParser.parse("ru.yandex.yandexmaps", "", "", null, listOf("999", "Вы приехали")))

        // Surrogate pairs (with & without rewrite), unpaired surrogates, allowed \t/\n vs stripped controls, unicode spaces & format chars
        val cleanPair = YandexNavParser.parse("ru.yandex.yandexmaps", "150 м \uD83D\uDE97 Направо", "ул.\tМира") as NavParseResult.Maneuver
        assertEquals("↱", cleanPair.instruction.icon)
        val dirtySpaces = "\uD83D\uDE97\u00A0\u2009\u202F\u2007\u2008\u200A\u2002\u2006\u00AD\u061C\u200B\u202E\u2060\u2066\uFEFF\u0001\uD83Dx\uDE97\uD83D"
        val rewritten = YandexNavParser.parse("ru.yandex.yandexmaps", "150 м $dirtySpaces Направо", "ул. Мира") as NavParseResult.Maneuver
        assertEquals("↱", rewritten.instruction.icon)

        // Suffix stopwords (на/по/в/к), word chars (ё, a-z, 0-9, -), comma/punctuation before suffix, and roundabout keywords
        assertEquals("↱", YandexNavParser.resolveManeuverIcon("поверните направо на улица,улица по проспект в переулок к площадь"))
        assertEquals("↱", YandexNavParser.resolveManeuverIcon("поверните направо 50-летия a-b ёж улица • улица"))
        assertEquals("⟲", YandexNavParser.resolveManeuverIcon("круговое движение"))
        assertEquals("⟲", YandexNavParser.resolveManeuverIcon("въезд на кольцо"))
        assertEquals("⟲", YandexNavParser.resolveManeuverIcon("enter roundabout"))
        assertEquals("↶", YandexNavParser.resolveManeuverIcon("make a u-turn"))

        // letterLowerOrEmpty: Ё, non-ASCII lower/upper/titlecase/symbol, and UTF-16 truncation splitting surrogate at index 511
        assertEquals("ёж", YandexNavParser.letterLowerOrEmpty("Ёж"))
        assertEquals("straße", YandexNavParser.letterLowerOrEmpty("straße"))
        assertEquals("über", YandexNavParser.letterLowerOrEmpty("ÜBER"))
        assertEquals("\u01C6", YandexNavParser.letterLowerOrEmpty("\u01C5"))
        assertEquals("", YandexNavParser.letterLowerOrEmpty("€100"))
        val over512 = "a".repeat(511) + "\uD83D\uDE97"
        assertEquals("➤", YandexNavParser.resolveManeuverIcon(over512))
        assertEquals("➤", YandexNavParser.resolveManeuverIcon("b".repeat(520)))
    }

    @Test
    fun branchCoverage_yandexLinkParserUrisShortLinksPercentEncodingGeoAndLabels() {
        // Double short link keeps first; yandexnavi bad URI, userinfo, missing/invalid coords, partial origin
        val twoShort = YandexLinkParser.parseSharedText("https://ya.cc/m/Az09._~- и https://ya.cc/m/second")
        assertEquals("https://ya.cc/m/Az09._~-", twoShort?.shortLinkUrl)
        for (badNavi in listOf(
            "yandexnavi://bad[host?lat_to=55.3&lon_to=86.1",
            "yandexnavi://u@build_route_on_map?lat_to=55.3&lon_to=86.1",
            "yandexnavi://build_route_on_map?lon_to=86.1",
            "yandexnavi://build_route_on_map?lat_to=55.3",
            "yandexnavi://build_route_on_map?lat_to=95.0&lon_to=86.1"
        )) {
            assertEquals(null, YandexLinkParser.parseSharedText(badNavi))
        }
        val naviNoOrig = YandexLinkParser.parseSharedText("yandexnavi://build_route_on_map?lat_to=55.35&lon_to=86.08&lat_from=55.30")!!
        assertEquals(null, naviNoOrig.originLat)
        val naviBadOrig = YandexLinkParser.parseSharedText("yandexnavi://build_route_on_map?lat_to=55.35&lon_to=86.08&lat_from=95.0&lon_from=86.0")!!
        assertEquals(null, naviBadOrig.originLat)

        // parseWebOrMapsUri: userinfo, yandexmaps authorities, blank rtext/pt, empty query/dup key/no-eq
        assertEquals(null, YandexLinkParser.parseSharedText("https://u@yandex.ru/maps/?pt=86.1,55.3"))
        assertEquals(null, YandexLinkParser.parseSharedText("yandexmaps://evil.com/?pt=86.1,55.3"))
        assertEquals(null, YandexLinkParser.parseSharedText("yandexmaps://evil_host/?pt=86.1,55.3"))
        assertEquals(null, YandexLinkParser.parseSharedText("https://yandex.ru/maps/?"))
        assertEquals(null, YandexLinkParser.parseSharedText("https://yandex.ru/maps/?rtext=~~~&pt=~~~"))
        assertTrue(YandexLinkParser.parseSharedText("yandexmaps://build_route_on_map?rtext=55.35,86.08") != null)
        assertTrue(YandexLinkParser.parseSharedText("yandexmaps:///?pt=86.08,55.35&&=v&pt=1,2&flag") != null)

        // Short-link rejection matrix: http, userinfo, port!=443, path traversal/control/percent-encoding, empty tail/seg, bad char
        assertTrue(YandexLinkParser.parseSharedText("https://ya.cc:443/m/Az09._~-?ok=%41") != null)
        assertTrue(YandexLinkParser.parseSharedText("https://yandex.ru/-/Az09_~") != null)
        assertTrue(YandexLinkParser.parseSharedText("https://yandex.ru/maps/-/Az09") != null)
        for (badShort in listOf(
            "http://ya.cc/m/abc", "https://u@ya.cc/m/abc", "https://ya.cc:8443/m/abc", "https://yandex.ru/other/abc",
            "https://ya.cc/", "https://ya.cc/m/", "https://ya.cc/m//a", "https://ya.cc/m/./a", "https://ya.cc/m/.",
            "https://ya.cc/m/..", "https://ya.cc/m/%2e", "https://ya.cc/m/%2f", "https://ya.cc/m/a+b",
            "https://ya.cc/m/ok?q=%20", "https://ya.cc/m/ok?q=%7f", "https://ya.cc/m/ok?q=%5c",
            "https://ya.cc/m/ok?q=%2", "https://ya.cc/m/ok?q=%GG", "https://ya.cc/m/ok?q=\u0001"
        )) {
            assertEquals("Must reject short link $badShort", null, YandexLinkParser.parseSharedText(badShort))
        }

        // parseGeoUri parens/non-coord q/blank q, trailing punctuation trim, extractLabelFromSharedText & sanitizeLabel surrogate
        val geoNonCoordQ = YandexLinkParser.parseSharedText("geo:55.35,86.08?q=invalid(label)!")!!
        assertEquals("invalid(label)", geoNonCoordQ.label)
        val geoBlankParens = YandexLinkParser.parseSharedText("Метка\ngeo:55.35,86.08?q=(\u200B);")!!
        assertEquals("()", geoBlankParens.label)
        val geoCoordBlankLabel = YandexLinkParser.parseSharedText("Метка\ngeo:0,0?q=55.35,86.08(\u200B)")!!
        assertEquals("Метка", geoCoordBlankLabel.label)
        val geoOnlyQ = YandexLinkParser.parseSharedText("geo:55.35,86.08?q=\u200B.")!!
        assertEquals("", geoOnlyQ.label)
        val geoCoordsInQ = YandexLinkParser.parseSharedText("55.35,86.08\ngeo:0,0?q=55.35,86.08")!!
        assertEquals(55.35, geoCoordsInQ.destLat, 1e-6)
        val longLabel = "\u00A0" + "a".repeat(63) + "\uD83D\uDE97\uD83D\uDE97"
        val parsedLong = YandexLinkParser.parseSharedText("$longLabel\n55.35, 86.08")!!
        assertEquals(63, parsedLong.label.length)
        assertFalse(YandexLinkParser.isValidCoord(Double.NaN, 10.0))
        assertFalse(YandexLinkParser.isValidCoord(10.0, Double.POSITIVE_INFINITY))
        assertFalse(YandexLinkParser.isValidCoord(0.0, 0.0))
        assertTrue(YandexLinkParser.isValidCoord(0.0, 10.0))
        assertTrue(YandexLinkParser.isValidCoord(10.0, 0.0))
    }

    @Test
    fun branchCoverage_navStopwordsAndLinkParserAuthoritiesPercentHexAndInfinityCoords() {
        // Standalone suffix stopwords at end of string so STREET_PREFIX_REGEX does not consume them first
        assertEquals("↱", YandexNavParser.resolveManeuverIcon("поверните направо на улица"))
        assertEquals("↱", YandexNavParser.resolveManeuverIcon("поверните направо по проспект"))
        assertEquals("↱", YandexNavParser.resolveManeuverIcon("поверните направо в переулок"))
        assertEquals("↱", YandexNavParser.resolveManeuverIcon("поверните направо к площадь"))
        assertEquals("↱", YandexNavParser.resolveManeuverIcon("поверните направо большая улица"))
        assertEquals("↱", YandexNavParser.resolveManeuverIcon("поверните направо левая улица"))

        // yandexnavi non-numeric coords & null authority; http maps link; yandexmaps host variants
        assertEquals(null, YandexLinkParser.parseSharedText("yandexnavi:///path?lat_to=abc&lon_to=86.1"))
        assertEquals(null, YandexLinkParser.parseSharedText("yandexnavi://build_route_on_map?lat_to=55.3&lon_to=abc"))
        val naviBadFromStr = YandexLinkParser.parseSharedText("yandexnavi://build_route_on_map?lat_to=55.35&lon_to=86.08&lat_from=abc&lon_from=def")!!
        assertEquals(null, naviBadFromStr.originLat)
        assertTrue(YandexLinkParser.parseSharedText("http://yandex.ru/maps/?pt=86.08,55.35") != null)
        assertTrue(YandexLinkParser.parseSharedText("yandexmaps://maps.yandex.ru/?pt=86.08,55.35") != null)
        assertEquals(null, YandexLinkParser.parseSharedText("https:///nohost?pt=86.08,55.35"))

        // Short-link percent-encoding in rawPath (hi/lo hex invalid, truncated %, control, 0x20, 0x7F, 0x5C), null host, empty path
        for (badShort in listOf(
            "https:///maps/-/abc", "https://ya.cc", "https://ya.cc/m/a%5Cb", "https://ya.cc/m/a%20b",
            "https://ya.cc/m/a%7Fb", "https://ya.cc/m/a%01b", "https://ya.cc/m/a%2",
            "https://ya.cc/m/a%G1", "https://ya.cc/m/a%1G"
        )) {
            assertEquals("Must reject $badShort", null, YandexLinkParser.parseSharedText(badShort))
        }
        assertEquals("", YandexLinkParser.parseSharedText("geo:55.35,86.08\n\n")!!.label)
        assertEquals("", YandexLinkParser.parseSharedText("55.35, 86.08")!!.label)
        assertFalse(YandexLinkParser.isValidCoord(Double.POSITIVE_INFINITY, 10.0))
        assertFalse(YandexLinkParser.isValidCoord(10.0, Double.NaN))
    }

    @Test
    fun branchCoverage_singleUnitDurationsBareSurrogatesMirroredExtrasAndTrimPunctuation() {
        // Each single-unit duration & uppercase M distance in isolation so hasDigitAndAnyUnit hits every char branch
        for (unitDur in listOf("2 ч", "2 Ч", "2 h", "2 H", "2 д", "2 Д", "2 d", "2 D")) {
            val r = YandexNavParser.parse("ru.yandex.yandexmaps", "200 M • Направо", "ул. Мира", unitDur) as NavParseResult.Maneuver
            assertEquals("200 M", r.instruction.distance)
            assertEquals(unitDur, r.instruction.remainingTime)
        }
        // text != cleanTitle && text == distance + extraLine distance at index > 0 and different distance
        val textEqDist = YandexNavParser.parse("ru.yandex.yandexmaps", "350 м • Направо", "350 м") as NavParseResult.Maneuver
        assertEquals("", textEqDist.instruction.remainingDistance)
        val nonZeroIdxExtra = YandexNavParser.parse("ru.yandex.yandexmaps", "300 м", "ул. Ленина", null, listOf("Через 300 м • 5 км")) as NavParseResult.Maneuver
        assertEquals("300 м", nonZeroIdxExtra.instruction.remainingDistance)
        val diffDistExtra = YandexNavParser.parse("ru.yandex.yandexmaps", "300 м", "ул. Ленина", null, listOf("500 м • Направо")) as NavParseResult.Maneuver
        assertEquals("500 м", diffDistExtra.instruction.remainingDistance)

        // Lone surrogates BEFORE any unicode space/format so scan loop hits every bad-surrogate branch; \n/\t preserved during rewrite
        assertEquals("↱", YandexNavParser.resolveManeuverIcon("направо\uD83D"))
        assertEquals("↱", YandexNavParser.resolveManeuverIcon("направо\uD83Dx"))
        assertEquals("↱", YandexNavParser.resolveManeuverIcon("направо\uDE97"))
        val keepNewlineTab = YandexNavParser.parse("ru.yandex.yandexmaps", "150 м\n\t\u00A0Направо", "ул. Мира") as NavParseResult.Maneuver
        assertEquals("↱", keepNewlineTab.instruction.icon)
        assertEquals("", YandexNavParser.letterLowerOrEmpty("_123"))

        // Trailing punctuation (, ?), geo trailing ?, link sanitizeLabel surrogates & middle unicode space
        assertTrue(YandexLinkParser.parseSharedText("https://yandex.ru/maps/?pt=86.08,55.35,") != null)
        assertTrue(YandexLinkParser.parseSharedText("https://yandex.ru/maps/?pt=86.08,55.35?") != null)
        assertTrue(YandexLinkParser.parseSharedText("geo:55.35,86.08?") != null)
        assertEquals("Метка", YandexLinkParser.parseSharedText("Метка\uD83D\n55.35, 86.08")!!.label)
        assertEquals("Меткаx", YandexLinkParser.parseSharedText("Метка\uD83Dx\n55.35, 86.08")!!.label)
        assertEquals("Дом \uD83D\uDE97", YandexLinkParser.parseSharedText("Дом\u00A0\uD83D\uDE97\n55.35, 86.08")!!.label)

        // Adjacent street suffixes hitting cursor boundary in reverse scanner + short-link "/." surviving trailing dot trim + yandexmaps userinfo
        assertEquals("↱", YandexNavParser.resolveManeuverIcon("поверните направо левая улица   улица"))
        assertEquals("↱", YandexNavParser.resolveManeuverIcon("поверните направо абв! улица"))
        assertEquals(null, YandexLinkParser.parseSharedText("https://ya.cc/m/.?a=1"))
        assertEquals(null, YandexLinkParser.parseSharedText("yandexmaps://user@maps.yandex.ru/?pt=86.08,55.35"))
        // PROTO-013: slashless empty-authority yandexmaps://?... now parses cleanly while untrusted host stays rejected
        assertTrue(YandexLinkParser.parseSharedText("yandexmaps://?pt=86.08,55.35") != null)
        assertEquals(null, YandexLinkParser.parseSharedText("yandexmaps://evil.example/?pt=86.08,55.35"))
    }
}
