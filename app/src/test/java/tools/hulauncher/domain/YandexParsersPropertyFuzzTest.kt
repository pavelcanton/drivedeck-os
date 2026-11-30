package tools.hulauncher.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import kotlin.random.Random

class YandexParsersPropertyFuzzTest {

    private val navPkg = "ru.yandex.yandexnavi"

    @Test
    fun navParser_all7RussianStreetSuffixes3WordLookbackAndAll14StopwordPrefixes() {
        val suffixes = listOf(
            "улица", "проспект", "переулок", "шоссе", "бульвар", "площадь", "набережная"
        )
        // 3-word lookback: "Кольцевая" is 3 words before each suffix -> must be stripped so icon != "⟲"
        for (suffix in suffixes) {
            val res = YandexNavParser.parse(
                packageName = navPkg,
                title = "300 м",
                text = "Кольцевая Большая Новая $suffix"
            )
            assertTrue("Expected Maneuver for suffix '$suffix'", res is NavParseResult.Maneuver)
            assertEquals(
                "3-word lookback must strip 'Кольцевая' before '$suffix'",
                "➤",
                (res as NavParseResult.Maneuver).instruction.icon
            )
        }

        // All 14 SUFFIX_STOPWORD_PREFIXES directly preceding street without "на"/"по":
        // Pattern: "справа <stopword> Кольцевая улица" ("справа" maps to "↱" and is NOT a stopword).
        // If <stopword> is in SUFFIX_STOPWORD_PREFIXES, lookback halts at word 2 and preserves "справа" -> "↱".
        // Deleting <stopword> eats all 3 words ("Кольцевая", <stopword>, "справа") and flips "↱" -> "➤".
        val neutralStopwords = listOf(
            "поверните", "держитесь", "возьмите", "съезд", "затем", "далее", "через"
        )
        for (sw in neutralStopwords) {
            val res = YandexNavParser.parse(
                packageName = navPkg,
                title = "200 м",
                text = "справа $sw Кольцевая улица"
            )
            assertTrue("Expected Maneuver for stopword '$sw'", res is NavParseResult.Maneuver)
            assertEquals(
                "Stopword '$sw' must halt suffix lookback and preserve 'справа'",
                "↱",
                (res as NavParseResult.Maneuver).instruction.icon
            )
        }

        val directionalStopwords = listOf(
            "разворот" to "↶",
            "круговое" to "⟲",
            "направо" to "↱",
            "налево" to "↰",
            "правее" to "↗",
            "левее" to "↖",
            "прямо" to "↑"
        )
        for ((sw, expectedIcon) in directionalStopwords) {
            // Place a decoy keyword "Кольцевая" (or "Левая" when testing круговое) as street name
            val streetWord = if (sw == "круговое") "Левая" else "Кольцевая"
            val res = YandexNavParser.parse(
                packageName = navPkg,
                title = "150 м",
                text = "$sw $streetWord улица"
            )
            assertTrue("Expected Maneuver for directional stopword '$sw'", res is NavParseResult.Maneuver)
            assertEquals(
                "Directional stopword '$sw' must not be consumed by street suffix lookback",
                expectedIcon,
                (res as NavParseResult.Maneuver).instruction.icon
            )
        }
    }

    @Test
    fun linkParser_300Seeded4QuadrantPairsRoundtripUnderUsAndRuLocalesWithoutLatLonSwap() {
        val rng = Random(0x7A4D_1001L)
        val prevLocale = Locale.getDefault()
        try {
            for (i in 0 until 300) {
                Locale.setDefault(if (i % 2 == 0) Locale.US else Locale("ru", "RU"))
                val q = i % 4
                val latSign = if (q == 0 || q == 1) 1.0 else -1.0
                val lonSign = if (q == 0 || q == 2) 1.0 else -1.0

                // Choose distinct |lat| vs |lon| so any lat/lon swap fails immediately
                val oLat = latSign * (5.0 + rng.nextDouble() * 35.0)
                val oLon = lonSign * (45.0 + rng.nextDouble() * 125.0)
                val dLat = latSign * (5.0 + rng.nextDouble() * 35.0)
                val dLon = lonSign * (45.0 + rng.nextDouble() * 125.0)

                val mapsUri = YandexLinkParser.buildYandexMapsRouteUri(oLat, oLon, dLat, dLon)
                assertFalse("Case #$i decimal comma leak in Maps URI: $mapsUri", mapsUri.contains("rtext=~,") || mapsUri.split("rtext=")[1].count { it == ',' } != 2)
                val parsedMaps = YandexLinkParser.parseSharedText(mapsUri)
                assertNotNull("Case #$i Maps URI parse null: $mapsUri", parsedMaps)
                parsedMaps!!
                assertEquals("Case #$i Maps destLat", dLat, parsedMaps.destLat, 1e-5)
                assertEquals("Case #$i Maps destLon", dLon, parsedMaps.destLon, 1e-5)
                assertEquals("Case #$i Maps originLat", oLat, parsedMaps.originLat!!, 1e-5)
                assertEquals("Case #$i Maps originLon", oLon, parsedMaps.originLon!!, 1e-5)

                val naviUri = YandexLinkParser.buildYandexNaviRouteUri(oLat, oLon, dLat, dLon)
                val parsedNavi = YandexLinkParser.parseSharedText(naviUri)
                assertNotNull("Case #$i Navi URI parse null: $naviUri", parsedNavi)
                parsedNavi!!
                assertEquals("Case #$i Navi destLat", dLat, parsedNavi.destLat, 1e-5)
                assertEquals("Case #$i Navi destLon", dLon, parsedNavi.destLon, 1e-5)
                assertEquals("Case #$i Navi originLat", oLat, parsedNavi.originLat!!, 1e-5)
                assertEquals("Case #$i Navi originLon", oLon, parsedNavi.originLon!!, 1e-5)

                // Verify LON,LAT order on Yandex web ll= / pt= query params (distinct from rtext= LAT,LON)
                val webLl = String.format(Locale.US, "https://yandex.ru/maps/?ll=%.6f%%2C%.6f&z=15", dLon, dLat)
                val parsedWeb = YandexLinkParser.parseSharedText(webLl)
                assertNotNull("Case #$i web ll= parse null", parsedWeb)
                assertEquals("Case #$i web ll destLat", dLat, parsedWeb!!.destLat, 1e-5)
                assertEquals("Case #$i web ll destLon", dLon, parsedWeb.destLon, 1e-5)
            }
        } finally {
            Locale.setDefault(prevLocale)
        }
    }

    @Test
    fun parsers_500HostileAdversarialStringsNeverThrowOrLeakBiDiControlOrUnpairedSurrogates() {
        val rng = Random(0x7A4D_2002L)
        val fragments = arrayOf(
            "Поверните направо ", "250 м ", "60 км/ч ", "120 km/h ", "15 мин ", "улица ",
            "https://yandex.ru/maps/?ll=86.08,55.35&text=", "geo:55.35,86.08?q=55.35,86.08(",
            "yandexnavi://build_route_on_map?lat_to=55.35&lon_to=86.08&text=",
            "%ZZ", "%2", "%20", ")))", "(((", "\u202E", "\u2066", "\u200F", "\uFEFF",
            "\u0000", "\u0007", "\u001B", "\u007F", "\u0085", "\u009F",
            "\uD83D", "\uDE00", "\uD83D\uDE97", "А".repeat(30), "x".repeat(60)
        )

        fun buildBoundaryStraddlingString(targetLen: Int): String = buildString {
            while (length < targetLen) {
                append(fragments[rng.nextInt(fragments.size)])
            }
            // Deliberately place surrogate pairs across 63/64, 511/512, 2047/2048 boundaries
            for (cap in intArrayOf(64, 512, 2048)) {
                if (length > cap + 2) {
                    setCharAt(cap - 1, '\uD83D')
                    setCharAt(cap, '\uDE97')
                }
            }
        }

        for (i in 0 until 500) {
            val targetLen = when (i % 4) {
                0 -> 70
                1 -> 530
                2 -> 2_100
                else -> 20 + rng.nextInt(150)
            }
            val hostileA = buildBoundaryStraddlingString(targetLen)
            val hostileB = buildBoundaryStraddlingString(10 + rng.nextInt(120))

            val navRes = YandexNavParser.parse(
                packageName = navPkg,
                title = hostileA,
                text = hostileB,
                subText = if (i % 3 == 0) hostileB else null,
                extraLines = listOf(hostileA, hostileB)
            )
            if (navRes is NavParseResult.Maneuver) {
                val ins = navRes.instruction
                assertCleanOutput("Nav#$i dist", ins.distance, allowNewlineTab = true)
                assertCleanOutput("Nav#$i street", ins.streetOrAction, allowNewlineTab = true)
                assertCleanOutput("Nav#$i eta", ins.eta, allowNewlineTab = true)
                assertCleanOutput("Nav#$i remDist", ins.remainingDistance, allowNewlineTab = true)
                assertCleanOutput("Nav#$i remTime", ins.remainingTime, allowNewlineTab = true)
                assertCleanOutput("Nav#$i arrTime", ins.arrivalTime, allowNewlineTab = true)
            }

            val linkRes = YandexLinkParser.parseSharedText(hostileA)
            if (linkRes != null) {
                assertCleanOutput("Link#$i label", linkRes.label, allowNewlineTab = false)
                if (linkRes.shortLinkUrl == null) {
                    assertTrue("Link#$i valid lat", linkRes.destLat.isFinite() && linkRes.destLat in -90.0..90.0)
                    assertTrue("Link#$i valid lon", linkRes.destLon.isFinite() && linkRes.destLon in -180.0..180.0)
                }
            }
        }
    }

    private fun assertCleanOutput(tag: String, s: String, allowNewlineTab: Boolean) {
        var idx = 0
        while (idx < s.length) {
            val ch = s[idx]
            assertFalse("$tag unpaired low surrogate at $idx", ch.isLowSurrogate())
            val cp = if (ch.isHighSurrogate()) {
                assertTrue("$tag dangling high surrogate at $idx", idx + 1 < s.length && s[idx + 1].isLowSurrogate())
                val pair = Character.toCodePoint(ch, s[idx + 1])
                idx += 2
                pair
            } else {
                idx++
                ch.code
            }
            val type = Character.getType(cp)
            assertFalse("$tag BiDi/FORMAT leak U+%04X".format(cp), type == Character.FORMAT.toInt())
            val allowedWs = allowNewlineTab && (cp == '\n'.code || cp == '\t'.code)
            assertFalse(
                "$tag ISO control leak U+%04X".format(cp),
                !allowedWs && (Character.isISOControl(cp) || type == Character.CONTROL.toInt())
            )
        }
    }
}
