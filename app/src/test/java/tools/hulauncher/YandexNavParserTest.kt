package tools.hulauncher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.NavParseResult
import tools.hulauncher.domain.YandexNavParser

class YandexNavParserTest {
    @Test
    fun parsesYandexMapsTurnRightWithDistanceAndEta() {
        val result = YandexNavParser.parse(
            packageName = "ru.yandex.yandexmaps",
            title = "250 м • Поверните направо",
            text = "проспект Ленина",
            subText = "18:45"
        )
        assertTrue(result is NavParseResult.Maneuver)
        val nav = (result as NavParseResult.Maneuver).instruction
        assertEquals("↱", nav.icon)
        assertEquals("250 м", nav.distance)
        assertEquals("проспект Ленина", nav.streetOrAction)
        assertEquals("18:45", nav.eta)
    }

    @Test
    fun mapsAllKeyManeuverIcons() {
        assertEquals("↶", YandexNavParser.resolveManeuverIcon("разворот через 100 м"))
        assertEquals("⟲", YandexNavParser.resolveManeuverIcon("круговое движение 2 съезд"))
        assertEquals("↗", YandexNavParser.resolveManeuverIcon("держитесь правее"))
        assertEquals("↖", YandexNavParser.resolveManeuverIcon("держитесь левее"))
        assertEquals("↰", YandexNavParser.resolveManeuverIcon("поверните налево"))
        assertEquals("↑", YandexNavParser.resolveManeuverIcon("прямо 2 км"))
    }

    @Test
    fun filtersSpamAndDetectsRouteCompletion() {
        assertEquals(
            NavParseResult.Ignored,
            YandexNavParser.parse("ru.yandex.yandexmaps", "Яндекс Карты", "Яндекс Карты работают в фоне")
        )
        assertEquals(
            NavParseResult.RouteFinished,
            YandexNavParser.parse("ru.yandex.yandexnavi", "Вы приехали", "Точка назначения справа")
        )
        assertEquals(
            NavParseResult.Ignored,
            YandexNavParser.parse("com.whatsapp", "250 м направо", "Чат")
        )
    }

    @Test
    fun etaArrivalTimeIsNotTreatedAsRouteFinished() {
        val result = YandexNavParser.parse(
            packageName = "ru.yandex.yandexmaps",
            title = "400 м • Направо",
            text = "Прибытие 18:45 • ул. Советская",
            subText = "12 мин"
        )
        assertTrue("Expected Maneuver, got $result", result is NavParseResult.Maneuver)
        val nav = (result as NavParseResult.Maneuver).instruction
        assertEquals("↱", nav.icon)
        assertEquals("400 м", nav.distance)
        assertEquals("12 мин", nav.eta)

        // ETA in subText with "Прибытие 18:45"
        val res2 = YandexNavParser.parse(
            packageName = "ru.yandex.yandexnavi",
            title = "1.2 км • Прямо",
            text = "пр. Шахтёров",
            subText = "Прибытие 18:45"
        )
        assertTrue("Expected Maneuver for Прибытие ETA, got $res2", res2 is NavParseResult.Maneuver)
        assertEquals("18:45", (res2 as NavParseResult.Maneuver).instruction.eta)
    }

    @Test
    fun gasStationWaypointIsNotDroppedAsSpamWhilePromoAdsAreFiltered() {
        val validGasWaypoint = YandexNavParser.parse(
            packageName = "ru.yandex.yandexmaps",
            title = "200 м • Направо",
            text = "Заправка Газпромнефть"
        )
        assertTrue("Real maneuver to gas station must not be dropped", validGasWaypoint is NavParseResult.Maneuver)
        assertEquals("↱", (validGasWaypoint as NavParseResult.Maneuver).instruction.icon)

        val promoAd = YandexNavParser.parse(
            packageName = "ru.yandex.yandexmaps",
            title = "Скидка на заправку 10%",
            text = "Оплата заправки в приложении"
        )
        assertEquals(NavParseResult.Ignored, promoAd)

        // Street names containing spam substrings ("ул. Погодаева") must NOT be filtered as weather spam
        val validPogodaevaStreet = YandexNavParser.parse(
            packageName = "ru.yandex.yandexmaps",
            title = "350 м • Поверните направо",
            text = "ул. Погодаева"
        )
        assertTrue("Valid street ul. Pogodaeva must not be dropped", validPogodaevaStreet is NavParseResult.Maneuver)
        assertEquals("↱", (validPogodaevaStreet as NavParseResult.Maneuver).instruction.icon)
    }

    @Test
    fun koltsevayaStreetNameDoesNotHijackTurnIcon() {
        // Case 1: turn in title, "ул. Кольцевая" in text
        val r1 = YandexNavParser.parse(
            packageName = "ru.yandex.yandexmaps",
            title = "300 м • Поверните направо",
            text = "ул. Кольцевая"
        )
        assertTrue(r1 is NavParseResult.Maneuver)
        assertEquals("↱", (r1 as NavParseResult.Maneuver).instruction.icon)

        // Case 2: distance in title, turn + "ул. Кольцевая" together in text
        val r2 = YandexNavParser.parse(
            packageName = "ru.yandex.yandexmaps",
            title = "300 м",
            text = "Поверните направо на ул. Кольцевая"
        )
        assertTrue(r2 is NavParseResult.Maneuver)
        assertEquals("↱", (r2 as NavParseResult.Maneuver).instruction.icon)

        // Case 3: left turn onto "ул. Кольцевая"
        val r3 = YandexNavParser.parse(
            packageName = "ru.yandex.yandexmaps",
            title = "150 м",
            text = "Поверните налево на ул. Кольцевая"
        )
        assertTrue(r3 is NavParseResult.Maneuver)
        assertEquals("↰", (r3 as NavParseResult.Maneuver).instruction.icon)

        // Case 4: driving along "ул. Кольцевая" without roundabout cue must NOT falsely show roundabout icon
        val r4 = YandexNavParser.parse(
            packageName = "ru.yandex.yandexmaps",
            title = "500 м",
            text = "ул. Кольцевая"
        )
        assertTrue(r4 is NavParseResult.Maneuver)
        assertEquals("➤", (r4 as NavParseResult.Maneuver).instruction.icon)

        // Case 5: genuine roundabout exiting onto "ул. Кольцевая" still shows roundabout icon
        val r5 = YandexNavParser.parse(
            packageName = "ru.yandex.yandexmaps",
            title = "200 м",
            text = "Круговое движение, 2-й съезд на ул. Кольцевая"
        )
        assertTrue(r5 is NavParseResult.Maneuver)
        assertEquals("⟲", (r5 as NavParseResult.Maneuver).instruction.icon)

        // Case 6: multi-word street names ("ул. Большая Кольцевая", "ул. 1-я Кольцевая", "2-ю Кольцевую улицу")
        val r6 = YandexNavParser.parse(
            packageName = "ru.yandex.yandexmaps",
            title = "300 м",
            text = "Поверните направо на ул. Большая Кольцевая"
        )
        assertTrue(r6 is NavParseResult.Maneuver)
        assertEquals("↱", (r6 as NavParseResult.Maneuver).instruction.icon)

        val r7 = YandexNavParser.parse(
            packageName = "ru.yandex.yandexmaps",
            title = "150 м",
            text = "Поверните налево на ул. 1-я Кольцевая"
        )
        assertTrue(r7 is NavParseResult.Maneuver)
        assertEquals("↰", (r7 as NavParseResult.Maneuver).instruction.icon)

        val r8 = YandexNavParser.parse(
            packageName = "ru.yandex.yandexmaps",
            title = "250 м",
            text = "Поверните направо на 2-ю Кольцевую улицу"
        )
        assertTrue(r8 is NavParseResult.Maneuver)
        assertEquals("↱", (r8 as NavParseResult.Maneuver).instruction.icon)

        val r9 = YandexNavParser.parse(
            packageName = "ru.yandex.yandexmaps",
            title = "400 м",
            text = "ул. Кольцевая, затем поверните направо"
        )
        assertTrue(r9 is NavParseResult.Maneuver)
        assertEquals("↱", (r9 as NavParseResult.Maneuver).instruction.icon)

        // Case 7: English street names containing "right"/"left" substrings ("Brighton") must not hijack icon
        val r10 = YandexNavParser.parse(
            packageName = "com.google.android.apps.maps",
            title = "300 m",
            text = "Continue on Brighton Ave"
        )
        assertTrue(r10 is NavParseResult.Maneuver)
        assertEquals("↑", (r10 as NavParseResult.Maneuver).instruction.icon)

        val r11 = YandexNavParser.parse(
            packageName = "com.google.android.apps.maps",
            title = "200 m",
            text = "Turn left onto Brighton Rd"
        )
        assertTrue(r11 is NavParseResult.Maneuver)
        assertEquals("↰", (r11 as NavParseResult.Maneuver).instruction.icon)
    }

    @Test
    fun notificationRemovalClearsOnlyMatchingNavKey() {
        assertTrue(YandexNavParser.shouldClearOnNotificationRemoved("0|ru.yandex.yandexmaps|42|null|101", "0|ru.yandex.yandexmaps|42|null|101"))
        assertFalse(YandexNavParser.shouldClearOnNotificationRemoved("0|ru.yandex.yandexmaps|42|null|101", "0|ru.yandex.yandexmaps|99|null|101"))
        assertFalse(YandexNavParser.shouldClearOnNotificationRemoved(null, "0|ru.yandex.yandexmaps|42|null|101"))
    }

    @Test
    fun supportsAllFourVerifiedNavigationPackages() {
        assertEquals(
            setOf(
                "ru.yandex.yandexmaps",
                "ru.yandex.yandexnavi",
                "ru.dublgis.dgismobile",
                "com.google.android.apps.maps"
            ),
            YandexNavParser.NAV_PACKAGES
        )
        for (pkg in YandexNavParser.NAV_PACKAGES) {
            val res = YandexNavParser.parse(pkg, "300 м • Направо", "ул. Кирова")
            assertTrue("Expected Maneuver for $pkg", res is NavParseResult.Maneuver)
            assertEquals(pkg, (res as NavParseResult.Maneuver).instruction.sourcePackage)
        }
    }

    @Test
    fun detectsAllFinishKeywordsAcrossTitleTextAndSubText() {
        val finishPhrases = listOf(
            "Вы приехали",
            "Вы прибыли на место",
            "Маршрут завершён",
            "Точка назначения достигнута",
            "You have arrived",
            "Destination reached"
        )
        for (phrase in finishPhrases) {
            assertEquals("Title '$phrase'", NavParseResult.RouteFinished, YandexNavParser.parse("ru.yandex.yandexmaps", phrase, "ул. Ленина"))
            assertEquals("Text '$phrase'", NavParseResult.RouteFinished, YandexNavParser.parse("ru.dublgis.dgismobile", "50 м", phrase))
            assertEquals("SubText '$phrase'", NavParseResult.RouteFinished, YandexNavParser.parse("com.google.android.apps.maps", "50 m", "Main St", phrase))
        }
    }

    @Test
    fun resolveManeuverIconCoversAllEnglishRussianAndFinishBranches() {
        assertEquals("↶", YandexNavParser.resolveManeuverIcon("make a u-turn ahead"))
        assertEquals("⟲", YandexNavParser.resolveManeuverIcon("enter the roundabout"))
        assertEquals("↗", YandexNavParser.resolveManeuverIcon("keep right onto ramp"))
        assertEquals("↗", YandexNavParser.resolveManeuverIcon("slight right"))
        assertEquals("↖", YandexNavParser.resolveManeuverIcon("keep left at fork"))
        assertEquals("↖", YandexNavParser.resolveManeuverIcon("slight left"))
        assertEquals("↱", YandexNavParser.resolveManeuverIcon("въезд справа"))
        assertEquals("↱", YandexNavParser.resolveManeuverIcon("turn right"))
        assertEquals("↰", YandexNavParser.resolveManeuverIcon("съезд слева"))
        assertEquals("↰", YandexNavParser.resolveManeuverIcon("turn left"))
        assertEquals("↑", YandexNavParser.resolveManeuverIcon("go straight"))
        assertEquals("↑", YandexNavParser.resolveManeuverIcon("continue ahead"))
        assertEquals("🏁", YandexNavParser.resolveManeuverIcon("финиш через 50 м"))
        assertEquals("🏁", YandexNavParser.resolveManeuverIcon("finish line"))
        assertEquals("➤", YandexNavParser.resolveManeuverIcon("ул. Советская"))
    }

    @Test
    fun handlesEmptyCuelessDistanceOnlyDistancelessAndMultiFormatEtaFallbacks() {
        assertEquals(NavParseResult.Ignored, YandexNavParser.parse("ru.yandex.yandexmaps", null, null))
        assertEquals(NavParseResult.Ignored, YandexNavParser.parse("ru.yandex.yandexmaps", "   ", "  "))
        assertEquals(NavParseResult.Ignored, YandexNavParser.parse("ru.yandex.yandexmaps", "Кемерово", "Центр"))

        // Distance-only -> fallback streetOrAction "Двигайтесь по маршруту"
        val distOnly = YandexNavParser.parse("ru.yandex.yandexmaps", "350 м", "") as NavParseResult.Maneuver
        assertEquals("350 м", distOnly.instruction.distance)
        assertEquals("Двигайтесь по маршруту", distOnly.instruction.streetOrAction)
        assertEquals("➤", distOnly.instruction.icon)

        // Distanceless maneuver -> fallback distance "Скоро"
        val noDist = YandexNavParser.parse("ru.yandex.yandexmaps", "Поверните налево", "ул. Кирова") as NavParseResult.Maneuver
        assertEquals("Скоро", noDist.instruction.distance)
        assertEquals("↰", noDist.instruction.icon)
        assertEquals("ул. Кирова", noDist.instruction.streetOrAction)

        // Multi-format ETAs: "1 ч 15 мин", "45 min"
        val ruEta = YandexNavParser.parse("ru.yandex.yandexmaps", "1.5 км • Прямо", "Трасса Р-255", "1 ч 15 мин") as NavParseResult.Maneuver
        assertEquals("1 ч 15 мин", ruEta.instruction.eta)
        val enEta = YandexNavParser.parse("com.google.android.apps.maps", "500 m • Turn right", "45 min • Highway") as NavParseResult.Maneuver
        assertEquals("45 min", enEta.instruction.eta)
    }

    @Test
    fun shouldClearOnNotificationRemovedHandlesNullRemovedKeyAndBothNull() {
        assertFalse(YandexNavParser.shouldClearOnNotificationRemoved("0|ru.yandex.yandexmaps|42|null|101", null))
        assertFalse(YandexNavParser.shouldClearOnNotificationRemoved(null, null))
    }
}
