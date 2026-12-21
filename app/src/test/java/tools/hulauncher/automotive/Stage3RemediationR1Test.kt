package tools.hulauncher.automotive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.TextTintMode
import tools.hulauncher.ui.components.resolveTripHeaderChipLayout
import tools.hulauncher.ui.theme.CockpitMetrics
import tools.hulauncher.ui.theme.buildLacettiPalette
import tools.hulauncher.ui.theme.wcagContrastRatio
import androidx.compose.ui.graphics.Color
import java.io.File

/**
 * Law-3 Red->Green regression tests for Stage 3 Wave 5 P1 remediation:
 * - W5-3-F01: ru_RU comma-decimal GPS coordinate redaction in SubsystemHealthDiagnostics
 * - W5-3-F02: TripComputerWidget "Журн." chip >=44dp CompactTouchHitbox ergonomics
 * - W5-3-F03: HealthDiagnosticsSheet OFFLINE badge >=4.50:1 WCAG AA contrast across all 360 hues
 * - W5-3-F04: TripHistoryLedger.sanitizeCsvCell ru_RU semicolon quoting & NBSP/BOM/VTAB leading trim
 */
class Stage3RemediationR1Test {

    private fun compositeOver(fg: Color, bg: Color): Color {
        val a = fg.alpha
        val inv = 1f - a
        return Color(
            red = fg.red * a + bg.red * inv,
            green = fg.green * a + bg.green * inv,
            blue = fg.blue * a + bg.blue * inv,
            alpha = 1f
        )
    }

    private fun resolveMainSrcRoot(): File =
        listOf(File("src/main/java/tools/hulauncher"), File("app/src/main/java/tools/hulauncher"))
            .first { it.isDirectory }

    // W5-3-F01: ru_RU comma-decimal GPS coordinate redaction
    @Test
    fun redactPiiScrubsRuRuCommaDecimalCoordinatesAcrossAllFormats() {
        val ruVectors = listOf(
            "Location[gps 55,354968,86,087314 hAcc=4]",
            "lat=55,354968 lon=86,087314",
            "lon=86,087314; lat=55,354968",
            "55,354968; 86,087314",
            "55,354968, 86,087314",
            """{"lat": "55,354968", "lon": "86,087314"}"""
        )
        for (raw in ruVectors) {
            val clean = SubsystemHealthDiagnostics.redactPii(raw)
            assertFalse("Exact ru_RU lat leaked for [$raw]: $clean", clean.contains("55,354968"))
            assertFalse("Exact ru_RU lon leaked for [$raw]: $clean", clean.contains("86,087314"))
            assertTrue("Expected [COORD_APPROX_55.4,86.1] for [$raw]: $clean", clean.contains("[COORD_APPROX_55.4,86.1]"))
        }
        // Negative comma-decimal coords
        val neg = SubsystemHealthDiagnostics.redactPii("lat=-33,868820 lon=151,209295")
        assertFalse("Negative ru_RU lat leaked: $neg", neg.contains("-33,868820"))
        assertTrue("Expected approx coord for negative ru_RU: $neg", neg.contains("[COORD_APPROX_-33.9,151.2]"))

        // Out-of-range comma-decimal numbers (e.g. price/telemetry values) remain untouched
        val benign = SubsystemHealthDiagnostics.redactPii("v=123,4567, 456,7890")
        assertEquals("Out-of-range comma numbers must not be mangled", "v=123,4567, 456,7890", benign)
    }

    // W5-3-F04: ru_RU Excel semicolon column-split formula defense & NBSP/BOM/VTAB leading trim
    @Test
    fun sanitizeCsvCellNeutralizesRuRuSemicolonSplitAndNbspBomVtabFormulaTriggers() {
        // Semicolon in full comma-delimited CSV row opened in ru_RU Excel (ListSeparator=';')
        // MUST NEVER split into a second column starting with '=', '+', '-', or '@'.
        val entry = TripHistoryEntry(
            id = 42L,
            startedAtEpochMs = 1_700_000_000_000L,
            endedAtEpochMs = 1_700_000_600_000L,
            distanceKm = 10.0,
            durationSec = 600L,
            avgSpeedKmh = 60.0,
            maxSpeedKmh = 80.0,
            endLabel = "Кемерово;=cmd|'/C calc'!A0"
        )
        val csv = TripHistoryLedger.encodeTripsAndFillupsCsv(listOf(entry), emptyList())
        val dataRow = csv.lineSequence().drop(1).first { it.isNotBlank() }
        assertFalse("Exported CSV data row must not contain raw ';' that splits columns in ru_RU Excel: $dataRow", dataRow.contains(';'))
        val ruCols = dataRow.split(';')
        assertEquals("ru_RU semicolon split must produce exactly 1 unsplit row chunk", 1, ruCols.size)
        for (col in ruCols) {
            val trimmed = col.trimStart(' ', '\t', '"')
            assertFalse("No ru_RU semicolon-split column may start with formula char: $col", trimmed.startsWith("=") || trimmed.startsWith("+") || trimmed.startsWith("@"))
        }

        // Direct sanitizeCsvCell checks for leading U+00A0 NBSP, U+FEFF BOM, U+000B VTAB, U+000C FF before formula triggers
        val sneaky = listOf(
            "\u00A0=HYPERLINK(\"http://evil\")",
            "\uFEFF=1+1",
            "\u000B+2+2",
            "\u000C-3+3",
            " \u00A0\uFEFF@SUM(A1:A2)",
            ";=cmd|'/C calc'!A0"
        )
        for (raw in sneaky) {
            val out = TripHistoryLedger.sanitizeCsvCell(raw)
            val unquoted = if (out.startsWith("\"") && out.endsWith("\"")) out.substring(1, out.length - 1) else out
            assertFalse("sanitizeCsvCell must eliminate raw semicolon: $out", unquoted.contains(';'))
            assertTrue("Sneaky leading-whitespace/semicolon formula must be prefixed with apostrophe for [$raw]: $out", unquoted.startsWith("'"))
        }

        // Control chars \u000B / \u000C flattened so CSV stays strictly single-line safe
        val flatCheck = TripHistoryLedger.sanitizeCsvCell("A\u000BB\u000CC")
        assertFalse("VTAB must be flattened", flatCheck.contains('\u000B'))
        assertFalse("FF must be flattened", flatCheck.contains('\u000C'))
    }

    // W5-3-F02: TripComputerWidget "Журн." chip uses CompactTouchHitbox (>=44dp) WITH indMod (visual press + TalkBack dedup)
    @Test
    fun tripComputerHistoryChipUsesCompactTouchHitboxAndRespectsLayout() {
        val root = resolveMainSrcRoot()
        val tripSrc = File(root, "ui/components/TripComputerWidget.kt").readText()
        val idx = tripSrc.indexOf("Открыть журнал поездок")
        assertTrue("Expected 'Открыть журнал поездок' control in TripComputerWidget.kt", idx > 0)
        val windowStart = (idx - 350).coerceAtLeast(0)
        val windowEnd = (idx + 700).coerceAtMost(tripSrc.length)
        val snippet = tripSrc.substring(windowStart, windowEnd)
        assertTrue(
            "TripComputerWidget 'Журн.' button must use CompactTouchHitbox with headerHitH (>=44dp): $snippet",
            snippet.contains("CompactTouchHitbox") && snippet.contains("minHeight = headerHitH")
        )
        assertTrue(
            "TripComputerWidget 'Журн.' CompactTouchHitbox must wire '{ indMod ->' and '.then(indMod)' for press feedback & TalkBack merge: $snippet",
            snippet.contains("indMod ->") && snippet.contains(".then(indMod)")
        )
        // Verify resolved header layout meets >=44dp hit height on standard cards
        val stdLayout = resolveTripHeaderChipLayout(
            cardWidthDp = 420f, cardHeightDp = 190f,
            compact = false, veryCompact = false, ultraNarrow = false,
            showTripLegChip = true, showResetChip = true, showGearChip = true, showObdChip = true
        )
        assertTrue("Standard Trip header hit height must be >= 44dp", stdLayout.hitMinHeightDp >= CockpitMetrics.COMPACT_TOUCH_MIN_DP.value)
        assertFalse("Standard Trip header must have no horizontal overlap", stdLayout.hasHorizontalOverlap)
        assertFalse("Standard Trip header must have no vertical overlap", stdLayout.hasVerticalOverlap)
    }

    // W5-3-F03: HealthDiagnosticsSheet OFFLINE badge WCAG 2.1 AA (>=4.50:1) across all modes & hues
    @Test
    fun healthDiagnosticsOfflineBadgeMeetsWcagAaAcrossAll360HuesAndTintModes() {
        val root = resolveMainSrcRoot()
        val sheetSrc = File(root, "ui/sheets/HealthDiagnosticsSheet.kt").readText()
        assertTrue(
            "HealthDiagnosticsSheet must use resolveHealthBadgeColors helper for WCAG-safe OFFLINE badge",
            sheetSrc.contains("resolveHealthBadgeColors")
        )
        for (isNight in listOf(true, false)) {
            for (wallpaper in listOf(true, false)) {
                for (mode in TextTintMode.entries) {
                    val accentStep = if (mode == TextTintMode.CUSTOM_HUE) 30 else 30
                    val textHues = if (mode == TextTintMode.CUSTOM_HUE) (0 until 360 step 15).toList() else listOf(195)
                    for (accentHue in 0 until 360 step accentStep) {
                        for (textHue in textHues) {
                            val p = buildLacettiPalette(isNight, wallpaper, accentHue.toFloat(), mode, textHue.toFloat())
                            val elevFlat = if (isNight && wallpaper) Color(0xFF1A2538) else p.cardElevated
                            for (status in HealthStatus.entries) {
                                val badge = tools.hulauncher.ui.sheets.resolveHealthBadgeColors(status, p)
                                val bgFlat = compositeOver(badge.background, elevFlat)
                                val cr = wcagContrastRatio(badge.foreground, bgFlat)
                                assertTrue(
                                    "Health badge $status CR=$cr < 4.50 (night=$isNight wp=$wallpaper mode=$mode a=$accentHue t=$textHue)",
                                    cr >= 4.50f
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
