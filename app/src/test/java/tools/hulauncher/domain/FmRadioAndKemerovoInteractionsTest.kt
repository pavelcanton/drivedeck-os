package tools.hulauncher.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal
import kotlin.random.Random

class FmRadioAndKemerovoInteractionsTest {

    // -------------------------------------------------------------------------
    // Group 1: FmRadioPresets codec / bounds / slots (5 interaction tests)
    // -------------------------------------------------------------------------

    @Test
    fun fmRadioPresets_nominalFormatClampSlotSaveAndEncodeParse() {
        assertEquals("87.5", FmRadioPresets.formatTenths(875))
        assertEquals("101.8", FmRadioPresets.formatTenths(1018))
        assertEquals("108.0", FmRadioPresets.formatTenths(1080))

        assertEquals(1018, FmRadioPresets.clampTenths(1018))
        assertEquals(101.8, FmRadioPresets.clampMhz(101.8), 1e-9)

        val updated = FmRadioPresets.withSlot(FmRadioPresets.DEFAULTS, slotIndex = 1, freqTenths = 921)
        assertEquals(listOf(1018, 921, 1043, 1058), updated)

        val encoded = FmRadioPresets.encode(updated)
        assertEquals("1018,921,1043,1058", encoded)
        assertEquals(updated, FmRadioPresets.parse(encoded))
        assertEquals(encoded, FmRadioPresets.encodeNormalized(updated))
    }

    @Test
    fun fmRadioPresets_exactBand875To1080Slot0To3AndMaxLen128Vs129Boundaries() {
        // Band edges
        assertEquals(875, FmRadioPresets.clampTenths(874))
        assertEquals(875, FmRadioPresets.clampTenths(875))
        assertEquals(1080, FmRadioPresets.clampTenths(1080))
        assertEquals(1080, FmRadioPresets.clampTenths(1081))
        assertEquals(87.5, FmRadioPresets.clampMhz(87.499), 1e-9)
        assertEquals(108.0, FmRadioPresets.clampMhz(108.001), 1e-9)

        // Slot index boundaries: 0..3 valid; -1 and 4 out-of-range
        val base = listOf(900, 950, 1000, 1050)
        assertEquals(listOf(875, 950, 1000, 1050), FmRadioPresets.withSlot(base, 0, 800))
        assertEquals(listOf(900, 950, 1000, 1080), FmRadioPresets.withSlot(base, 3, 1200))
        assertEquals(base, FmRadioPresets.withSlot(base, -1, 910))
        assertEquals(base, FmRadioPresets.withSlot(base, 4, 910))
        // Same frequency in slot returns equal list
        assertEquals(base, FmRadioPresets.withSlot(base, 2, 1000))

        // Exact MAX_ENCODED_LEN = 128 vs 129 boundary
        val exact128 = "880,884,888,892".padEnd(FmRadioPresets.MAX_ENCODED_LEN, ' ')
        val over129 = exact128 + " "
        assertEquals(128, exact128.length)
        assertEquals(129, over129.length)
        assertEquals(listOf(880, 884, 888, 892), FmRadioPresets.parse(exact128))
        assertEquals(FmRadioPresets.DEFAULTS, FmRadioPresets.parse(over129))
    }

    @Test
    fun fmRadioPresets_invalidSlotNullBlankCorruptCsvPipeAndInfinityNanMhzSafe() {
        assertEquals(FmRadioPresets.DEFAULTS, FmRadioPresets.parse(null))
        assertEquals(FmRadioPresets.DEFAULTS, FmRadioPresets.parse(""))
        assertEquals(FmRadioPresets.DEFAULTS, FmRadioPresets.parse("   "))
        assertEquals(FmRadioPresets.DEFAULTS, FmRadioPresets.parse("abc,def,ghi,jkl"))

        // Partial & pipe-delimited with out-of-band items fall back per-slot to DEFAULTS
        assertEquals(
            listOf(910, FmRadioPresets.DEFAULTS[1], 1053, FmRadioPresets.DEFAULTS[3]),
            FmRadioPresets.parse("910|700|1053|1200")
        )
        assertEquals(
            listOf(876, FmRadioPresets.DEFAULTS[1], FmRadioPresets.DEFAULTS[2], FmRadioPresets.DEFAULTS[3]),
            FmRadioPresets.normalize(listOf(876))
        )

        // Infinity & NaN MHz clamping never throw and never propagate NaN (DOM-1)
        assertEquals(87.5, FmRadioPresets.clampMhz(Double.NEGATIVE_INFINITY), 0.0)
        assertEquals(108.0, FmRadioPresets.clampMhz(Double.POSITIVE_INFINITY), 0.0)
        assertEquals(87.5, FmRadioPresets.clampMhz(Double.NaN), 0.0)
    }

    @Test
    fun fmRadioPresets_multiSlotSaveEncodeParseNormalizeWorkflow() {
        var presets = FmRadioPresets.DEFAULTS
        presets = FmRadioPresets.withSlot(presets, 0, 880)  // Europa+
        presets = FmRadioPresets.withSlot(presets, 1, 921)  // Record
        presets = FmRadioPresets.withSlot(presets, 2, 1053) // Avtoradio
        presets = FmRadioPresets.withSlot(presets, 3, 1079) // Retro FM

        val encoded = FmRadioPresets.encode(presets)
        val restored = FmRadioPresets.parse(encoded)
        assertEquals(listOf(880, 921, 1053, 1079), restored)
        assertEquals(restored, FmRadioPresets.normalize(restored + listOf(999, 1001)))
    }

    @Test
    fun fmRadioPresets_codecRoundTripAndNormalizeIdempotency() {
        val rawLists = listOf(
            emptyList(),
            listOf(875, 1080),
            listOf(100, 921, 9999, 1053, 1079),
            listOf(1058, 1043, 1023, 1018)
        )
        for (raw in rawLists) {
            val norm1 = FmRadioPresets.normalize(raw)
            val norm2 = FmRadioPresets.normalize(norm1)
            assertEquals(norm1, norm2)
            assertEquals(norm1, FmRadioPresets.parse(FmRadioPresets.encode(raw)))
            assertEquals(FmRadioPresets.encode(raw), FmRadioPresets.encodeNormalized(norm1))
        }
    }

    // -------------------------------------------------------------------------
    // Group 2: FmRadioPresets.resolveNextPresetTenths (5 interaction tests)
    // -------------------------------------------------------------------------

    @Test
    fun resolveNextPresetTenths_nominalForwardAndBackwardStepInSortedAndUnsortedSlotOrder() {
        val sorted = listOf(880, 921, 1018, 1053)
        assertEquals(921, FmRadioPresets.resolveNextPresetTenths(880, sorted, forward = true))
        assertEquals(1018, FmRadioPresets.resolveNextPresetTenths(921, sorted, forward = true))
        assertEquals(921, FmRadioPresets.resolveNextPresetTenths(1018, sorted, forward = false))

        // Unsorted presets: stepping from a preset follows exact slot order!
        val unsorted = listOf(1053, 880, 1018, 921)
        assertEquals(880, FmRadioPresets.resolveNextPresetTenths(1053, unsorted, forward = true))
        assertEquals(1018, FmRadioPresets.resolveNextPresetTenths(880, unsorted, forward = true))
        assertEquals(921, FmRadioPresets.resolveNextPresetTenths(1053, unsorted, forward = false))
    }

    @Test
    fun resolveNextPresetTenths_exactWrapAroundEndsAndSinglePresetBoundaries() {
        val presets = listOf(880, 921, 1018, 1053)
        // Forward from last wraps to first; backward from first wraps to last
        assertEquals(880, FmRadioPresets.resolveNextPresetTenths(1053, presets, forward = true))
        assertEquals(1053, FmRadioPresets.resolveNextPresetTenths(880, presets, forward = false))

        // Single distinct preset: returns it when tuned elsewhere, returns null when already on it
        assertEquals(1018, FmRadioPresets.resolveNextPresetTenths(950, listOf(1018), forward = true))
        assertEquals(1018, FmRadioPresets.resolveNextPresetTenths(950, listOf(1018, 1018), forward = false))
        assertNull(FmRadioPresets.resolveNextPresetTenths(1018, listOf(1018), forward = true))
        assertNull(FmRadioPresets.resolveNextPresetTenths(1018, listOf(1018), forward = false))
    }

    @Test
    fun resolveNextPresetTenths_emptyDuplicateAndOutOfBandPresetsFilteredSafely() {
        assertNull(FmRadioPresets.resolveNextPresetTenths(1018, emptyList(), forward = true))
        assertNull(FmRadioPresets.resolveNextPresetTenths(1018, listOf(500, 1200, -10), forward = true))

        // Duplicates & out-of-band entries stripped cleanly
        val messy = listOf(700, 921, 921, 1053, 1500, 921)
        assertEquals(1053, FmRadioPresets.resolveNextPresetTenths(921, messy, forward = true))
        assertEquals(921, FmRadioPresets.resolveNextPresetTenths(1053, messy, forward = true))
        assertEquals(1053, FmRadioPresets.resolveNextPresetTenths(921, messy, forward = false))
    }

    @Test
    fun resolveNextPresetTenths_fullCyclicSeekUpThenSeekDownReturnsToOrigin() {
        val presets = listOf(1018, 1023, 1043, 1058)
        var cur = presets.first()
        val upPath = mutableListOf<Int>()
        repeat(presets.size) {
            cur = FmRadioPresets.resolveNextPresetTenths(cur, presets, forward = true)!!
            upPath.add(cur)
        }
        assertEquals(listOf(1023, 1043, 1058, 1018), upPath)
        assertEquals(presets.first(), cur)

        val downPath = mutableListOf<Int>()
        repeat(presets.size) {
            cur = FmRadioPresets.resolveNextPresetTenths(cur, presets, forward = false)!!
            downPath.add(cur)
        }
        assertEquals(listOf(1058, 1043, 1023, 1018), downPath)
        assertEquals(presets.first(), cur)
    }

    @Test
    fun resolveNextPresetTenths_betweenPresetDirectionalJumpAndDeterminism() {
        val presets = listOf(1053, 880, 1018, 921) // sorted: 880, 921, 1018, 1053
        // Tuned between 921 and 1018 (at 960): forward -> 1018, backward -> 921
        assertEquals(1018, FmRadioPresets.resolveNextPresetTenths(960, presets, forward = true))
        assertEquals(921, FmRadioPresets.resolveNextPresetTenths(960, presets, forward = false))
        // Above highest preset (1070): forward wraps to lowest (880), backward goes to highest (1053)
        assertEquals(880, FmRadioPresets.resolveNextPresetTenths(1070, presets, forward = true))
        assertEquals(1053, FmRadioPresets.resolveNextPresetTenths(1070, presets, forward = false))
        // Below lowest preset (875): forward goes to lowest (880), backward wraps to highest (1053)
        assertEquals(880, FmRadioPresets.resolveNextPresetTenths(875, presets, forward = true))
        assertEquals(1053, FmRadioPresets.resolveNextPresetTenths(875, presets, forward = false))
    }

    // -------------------------------------------------------------------------
    // Group 3: KemerovoFmDirectory (all 5 functions, 5 interaction tests)
    // -------------------------------------------------------------------------

    @Test
    fun kemerovoFmDirectory_knownStations1038AliasAndUnknownLookup() {
        assertEquals(28, KemerovoFmDirectory.KEMEROVO_STATIONS.size)

        val dfm = KemerovoFmDirectory.lookupStation(1018)
        assertNotNull(dfm)
        assertEquals("DFM", dfm!!.fullName)
        assertEquals("DFM", dfm.shortLabel)

        val avto = KemerovoFmDirectory.lookupStation(1053)
        assertEquals("Авторадио", avto!!.fullName)
        assertEquals("Авторадио", KemerovoFmDirectory.resolveChipLabel(1053))
        assertEquals("Авторадио", KemerovoFmDirectory.resolveHeaderLabel(1053))

        // Adjacent 103.8 MHz step alias matches 103.7 MHz Радио России / Кузбасс
        val r1037 = KemerovoFmDirectory.lookupStation(1037)
        val r1038 = KemerovoFmDirectory.lookupStation(1038)
        assertNotNull(r1037)
        assertNotNull(r1038)
        assertEquals(r1037!!.fullName, r1038!!.fullName)
        assertEquals(r1037.shortLabel, r1038.shortLabel)

        // Unknown frequency returns null
        assertNull(KemerovoFmDirectory.lookupStation(999))
        assertNull(KemerovoFmDirectory.resolveChipLabel(999))
        assertNull(KemerovoFmDirectory.resolveHeaderLabel(999))
    }

    @Test
    fun kemerovoFmDirectory_exactMaxLabelLen12MaxMapSize16AndBandBoundaries() {
        val exact12 = "123456789012"
        val over15 = "123456789012345"
        assertEquals(exact12, KemerovoFmDirectory.sanitizeCustomLabel(exact12))
        assertEquals(exact12, KemerovoFmDirectory.sanitizeCustomLabel(over15))
        // Trailing space inside 12-char truncation trimmed cleanly
        assertEquals("12345678901", KemerovoFmDirectory.sanitizeCustomLabel("12345678901   X"))

        // Map cap at exact MAX_CUSTOM_LABELS = 16 and band 875..1080 boundaries
        val oversized = linkedMapOf<Int, String>()
        oversized[874] = "TooLow"
        oversized[1081] = "TooHigh"
        for (i in 0 until 20) {
            oversized[875 + i * 5] = "Station$i"
        }
        val cleaned = KemerovoFmDirectory.sanitizeCustomLabelsMap(oversized)
        assertEquals(KemerovoFmDirectory.MAX_CUSTOM_LABELS, cleaned.size)
        assertNull(cleaned[874])
        assertNull(cleaned[1081])
        assertEquals("Station0", cleaned[875])
    }

    @Test
    fun kemerovoFmDirectory_nullBlankControlDelimitersAndOutOfBandMapEntriesStripped() {
        assertNull(KemerovoFmDirectory.sanitizeCustomLabel(null))
        assertNull(KemerovoFmDirectory.sanitizeCustomLabel(""))
        assertNull(KemerovoFmDirectory.sanitizeCustomLabel("   \t\n\r  "))
        assertNull(KemerovoFmDirectory.sanitizeCustomLabel("|||==="))
        assertNull(KemerovoFmDirectory.sanitizeCustomLabel("\u0000\u0007\u001F"))

        // Control chars and codec delimiters '|' and '=' stripped while keeping Cyrillic text
        assertEquals("Кемерово FM", KemerovoFmDirectory.sanitizeCustomLabel(" |Кемерово\u0000= FM\n "))

        val dirtyMap = mapOf(
            874 to "OutLow",
            880 to "   ",
            921 to "Рекорд|=1",
            1080 to "Верхний",
            1081 to "OutHigh"
        )
        assertEquals(mapOf(921 to "Рекорд1", 1080 to "Верхний"), KemerovoFmDirectory.sanitizeCustomLabelsMap(dirtyMap))
        assertEquals(emptyMap<Int, String>(), KemerovoFmDirectory.sanitizeCustomLabelsMap(emptyMap()))
    }

    @Test
    fun kemerovoFmDirectory_customLabelOverridesDirectoryAndRemovalRestoresFallback() {
        // Default directory labels for 88.0 (Европа Плюс / Европа+)
        assertEquals("Европа+", KemerovoFmDirectory.resolveChipLabel(880))
        assertEquals("Европа Плюс", KemerovoFmDirectory.resolveHeaderLabel(880))

        // Custom label overrides BOTH chip and header
        val custom = mapOf(880 to "Моя Волна", 999 to "Гараж FM")
        assertEquals("Моя Волна", KemerovoFmDirectory.resolveChipLabel(880, custom))
        assertEquals("Моя Волна", KemerovoFmDirectory.resolveHeaderLabel(880, custom))
        assertEquals("Гараж FM", KemerovoFmDirectory.resolveChipLabel(999, custom))
        assertEquals("Гараж FM", KemerovoFmDirectory.resolveHeaderLabel(999, custom))

        // Blank/corrupt custom override or removal restores Kemerovo directory fallback
        val blankOverride = mapOf(880 to "|||\n")
        assertEquals("Европа+", KemerovoFmDirectory.resolveChipLabel(880, blankOverride))
        assertEquals("Европа Плюс", KemerovoFmDirectory.resolveHeaderLabel(880, blankOverride))
    }

    @Test
    fun kemerovoFmDirectory_sanitizeCustomLabelsMapIdempotencyAndDirectoryIntegrity() {
        val raw = mapOf(
            875 to "  Радио|1=  ",
            910 to "Кузбасс FM 91.0 MHz",
            1080 to "Край"
        )
        val once = KemerovoFmDirectory.sanitizeCustomLabelsMap(raw)
        val twice = KemerovoFmDirectory.sanitizeCustomLabelsMap(once)
        assertEquals(once, twice)

        // All 28 Kemerovo directory stations must be unique, in FM band, with non-blank names
        val seenFreqs = mutableSetOf<Int>()
        for (station in KemerovoFmDirectory.KEMEROVO_STATIONS) {
            assertTrue("Out-of-band station ${station.freqTenths}", station.freqTenths in FmRadioPresets.MIN_TENTHS..FmRadioPresets.MAX_TENTHS)
            assertTrue("Duplicate station ${station.freqTenths}", seenFreqs.add(station.freqTenths))
            assertTrue(station.fullName.isNotBlank() && station.shortLabel.isNotBlank())
            assertEquals(station, KemerovoFmDirectory.lookupStation(station.freqTenths))
        }
    }

    // -------------------------------------------------------------------------
    // Group 4: Hardened negative/extreme formatting, Unicode fuzzing & end-to-end chain
    // -------------------------------------------------------------------------

    @Test
    fun formatTenths_negativeAndExtremeValuesMatchBigDecimalOracle() {
        val critical = intArrayOf(
            Int.MIN_VALUE,
            Int.MIN_VALUE + 1,
            -1_000_000,
            -1085,
            -1080,
            -875,
            -10,
            -9,
            -5,
            -1,
            0,
            1,
            5,
            9,
            10,
            875,
            1080,
            1_000_000,
            Int.MAX_VALUE - 1,
            Int.MAX_VALUE
        )
        for (t in critical) {
            assertEquals(
                "formatTenths($t) diverged from BigDecimal oracle",
                BigDecimal.valueOf(t.toLong(), 1).toPlainString(),
                FmRadioPresets.formatTenths(t)
            )
        }
        val rng = Random(20261129)
        repeat(200) {
            val t = rng.nextInt()
            assertEquals(
                "formatTenths($t) diverged from BigDecimal oracle",
                BigDecimal.valueOf(t.toLong(), 1).toPlainString(),
                FmRadioPresets.formatTenths(t)
            )
        }
    }

    @Test
    fun sanitizeCustomLabel_seededUnicodeSurrogateZwspNbspBidiFuzzerAndInvariants() {
        fun hasLoneSurrogate(s: String): Boolean {
            var i = 0
            while (i < s.length) {
                val c = s[i]
                if (c.isHighSurrogate()) {
                    if (i + 1 >= s.length || !s[i + 1].isLowSurrogate()) return true
                    i += 2
                } else if (c.isLowSurrogate()) {
                    return true
                } else {
                    i++
                }
            }
            return false
        }

        // Invisible-only, control-only, bidi-only, NBSP/space-separator-only, and lone surrogates return null
        val invisibleInputs = listOf(
            "\u200B",
            "\u200C\u200D\uFEFF",
            "\u202E\u2066\u200E\u200F",
            "\u00A0\u2003\u3000",
            "\u2028\u2029",
            "\uD83D",
            "\uDCFB",
            "\uDCFB\uD83D",
            "\u00A0\u200B\u202E|=\n\uD83D"
        )
        for (raw in invisibleInputs) {
            assertNull("Invisible/hostile input must sanitize to null", KemerovoFmDirectory.sanitizeCustomLabel(raw))
        }

        // Surrogate pairs across exact 12-char and 64-char truncation boundaries never split
        assertEquals("12345678901", KemerovoFmDirectory.sanitizeCustomLabel("12345678901\uD83D\uDCFB"))
        assertEquals("1234567890\uD83D\uDCFB", KemerovoFmDirectory.sanitizeCustomLabel("1234567890\uD83D\uDCFB"))
        assertEquals("1234567890", KemerovoFmDirectory.sanitizeCustomLabel("1234567890 \uD83D\uDCFB"))
        assertEquals("A".repeat(12), KemerovoFmDirectory.sanitizeCustomLabel("A".repeat(63) + "\uD83D\uDCFB"))
        assertEquals("Радио FM", KemerovoFmDirectory.sanitizeCustomLabel("Радио\u00A0FM\u200B\u202E"))

        // 300-step seeded Unicode fuzzer
        val tokens = listOf(
            "A", "Z", "0", "9", "Р", "ф", " ", "|", "=",
            "\u0000", "\n", "\t",
            "\u200B", "\u200C", "\u200D", "\uFEFF", "\u202E", "\u2066",
            "\u00A0", "\u2003", "\u3000", "\u2028", "\u2029",
            "\uD83D\uDCFB", "\uD83C\uDFB5", "\uD83D", "\uDCFB"
        )
        val rng = Random(20261129)
        repeat(300) { step ->
            val count = rng.nextInt(0, 80)
            val raw = buildString {
                repeat(count) { append(tokens[rng.nextInt(tokens.size)]) }
            }
            val cleaned = KemerovoFmDirectory.sanitizeCustomLabel(raw)
            if (cleaned != null) {
                assertTrue("step=$step len out of bounds: ${cleaned.length}", cleaned.length in 1..KemerovoFmDirectory.MAX_CUSTOM_LABEL_LEN)
                assertFalse("step=$step leaked lone surrogate", hasLoneSurrogate(cleaned))
                assertEquals("step=$step not trimmed", cleaned, cleaned.trim())
                assertEquals("step=$step not idempotent", cleaned, KemerovoFmDirectory.sanitizeCustomLabel(cleaned))
                for (ch in cleaned) {
                    assertFalse("step=$step leaked forbidden char", ch == '|' || ch == '=' || ch.isISOControl())
                    assertFalse(
                        "step=$step leaked format/line/paragraph separator",
                        ch.category == CharCategory.FORMAT ||
                            ch.category == CharCategory.LINE_SEPARATOR ||
                            ch.category == CharCategory.PARAGRAPH_SEPARATOR
                    )
                    if (ch.category == CharCategory.SPACE_SEPARATOR) {
                        assertEquals("step=$step non-ASCII space separator leaked", ' ', ch)
                    }
                }
            }
        }
    }

    @Test
    fun presetEditCodecCyclicSeekAndKemerovoDirectoryAliasEvictionChain() {
        // 1. Edit all 4 preset slots, encode & parse losslessly
        var presets = FmRadioPresets.DEFAULTS
        presets = FmRadioPresets.withSlot(presets, 0, 1038) // 103.8 MHz alias -> Радио России / Кузбасс
        presets = FmRadioPresets.withSlot(presets, 1, 880)  // Европа Плюс
        presets = FmRadioPresets.withSlot(presets, 2, 921)  // Радио Рекорд
        presets = FmRadioPresets.withSlot(presets, 3, 1053) // Авторадио
        val restored = FmRadioPresets.parse(FmRadioPresets.encode(presets))
        assertEquals(listOf(1038, 880, 921, 1053), restored)

        // 2. Full cyclic forward seek visits all 4 presets and returns to origin
        var tuned = 1038
        val visited = mutableListOf<Int>()
        repeat(4) {
            tuned = requireNotNull(FmRadioPresets.resolveNextPresetTenths(tuned, restored, forward = true))
            visited.add(tuned)
        }
        assertEquals(listOf(880, 921, 1053, 1038), visited)

        // 3. Sanitize custom labels map with out-of-band, invisible-only, and >16 entries (eviction)
        val rawLabels = linkedMapOf<Int, String>()
        rawLabels[874] = "TooLow"
        rawLabels[1081] = "TooHigh"
        rawLabels[1038] = "\u200B\u00A0\u202E" // invisible-only -> skipped so 103.8 alias survives
        rawLabels[880] = "  Европа\u00A0Хит\u200B  "
        for (i in 1..15) {
            rawLabels[885 + (i - 1) * 5] = "Custom$i"
        }
        rawLabels[1053] = "Evicted1"
        rawLabels[1079] = "Evicted2"

        val cleanLabels = KemerovoFmDirectory.sanitizeCustomLabelsMap(rawLabels)
        assertEquals(KemerovoFmDirectory.MAX_CUSTOM_LABELS, cleanLabels.size)
        assertEquals("Европа Хит", cleanLabels[880])
        assertNull(cleanLabels[1038])
        assertNull(cleanLabels[1053])
        assertNull(cleanLabels[1079])

        // 4. Verify directory + alias + custom override + eviction fallback chain
        assertEquals("Европа Хит", KemerovoFmDirectory.resolveChipLabel(880, cleanLabels))
        assertEquals("Европа Хит", KemerovoFmDirectory.resolveHeaderLabel(880, cleanLabels))
        assertEquals("Р.России", KemerovoFmDirectory.resolveChipLabel(1038, cleanLabels))
        assertEquals("Радио России / Кузбасс", KemerovoFmDirectory.resolveHeaderLabel(1038, cleanLabels))
        assertEquals("Авторадио", KemerovoFmDirectory.resolveChipLabel(1053, cleanLabels))
        assertEquals("Ретро FM", KemerovoFmDirectory.resolveChipLabel(1079, cleanLabels))
    }
}
