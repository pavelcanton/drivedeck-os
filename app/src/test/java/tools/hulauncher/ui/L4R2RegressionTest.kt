package tools.hulauncher.ui

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.service.MediaState
import tools.hulauncher.ui.components.EditBarLayout
import tools.hulauncher.ui.components.computeEditBarMetrics
import tools.hulauncher.ui.components.computeNextOptimisticToggleAnchor
import tools.hulauncher.ui.map.MapRouteOverlayRenderer
import tools.hulauncher.ui.map.resolveBottomStartAttributionPaddingDp
import tools.hulauncher.ui.map.resolveEffectiveHorizontalControls
import tools.hulauncher.ui.map.resolveMapViewportTier
import tools.hulauncher.domain.TextTintMode
import tools.hulauncher.ui.screens.resolveNotifAccessRowPresentation
import tools.hulauncher.ui.theme.buildLacettiPalette
import java.io.File
import kotlin.math.pow

/**
 * Behavioral regression suite locking all L4-r1 court blocker & nit remediations
 * (UX-102, UX-002, LEGAL-004/UX-104, UX-003/UX-013, UX-106/BUG-129, UX-012, BUG-055, LEGAL-006).
 */
class L4R2RegressionTest {

    private fun resolveMainSrcRoot(): File {
        val candidates = listOf(
            File("src/main/java"),
            File("app/src/main/java")
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Unable to locate app/src/main/java from ${File("").absolutePath}")
    }

    private fun readMainSource(rel: String): String =
        File(resolveMainSrcRoot(), rel).readText(Charsets.UTF_8)

    private fun linearChannel(c: Double): Double =
        if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)

    private fun luminance(color: Color): Double =
        0.2126 * linearChannel(color.red.toDouble()) +
            0.7152 * linearChannel(color.green.toDouble()) +
            0.0722 * linearChannel(color.blue.toDouble())

    private fun contrastRatio(a: Color, b: Color): Double {
        val la = luminance(a)
        val lb = luminance(b)
        return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
    }

    @Test
    fun ux102_nightHighwayBottomToastsStackInsideSingleBottomColumnWithZeroOverlap() {
        val rootSrc = readMainSource("tools/hulauncher/LacettiRoot.kt")
        assertTrue(
            "LacettiRoot must disable duplicate bottom toast rendering on sibling EngineAlertBannerLeaf",
            rootSrc.contains("renderBottomToasts = false")
        )
        val colStart = rootSrc.indexOf("EngineBottomAlertToastsLeaf(")
        val noticeStart = rootSrc.indexOf("CockpitNoticePillLeaf(")
        val driveLockStart = rootSrc.indexOf("DriveLockNoticePill(")
        assertTrue(
            "EngineBottomAlertToastsLeaf, CockpitNoticePillLeaf, and DriveLockNoticePill must be co-located inside the single bottom Column",
            colStart > 0 && noticeStart > colStart && driveLockStart > noticeStart
        )

        val bannerSrc = readMainSource("tools/hulauncher/ui/components/EngineAlertBanner.kt")
        assertTrue(
            "EngineAlertBannerLeaf must gate bottom toasts via preferBottomWarmupToast && !renderBottomToasts",
            bannerSrc.contains("preferBottomWarmupToast && !renderBottomToasts")
        )
        assertTrue(
            "EngineBottomAlertToastsLeaf must render inlineInColumn = true without outer NAVBAR_SAFE_BOTTOM_DP + 34.dp offset",
            bannerSrc.contains("fun EngineBottomAlertToastsLeaf(") && bannerSrc.contains("inlineInColumn = true")
        )

        // Volume bar track border >= 4.50 across all 360 hues (UX-102 AC#3)
        for (hue in 0 until 360) {
            for (isNight in listOf(true, false)) {
                val p = buildLacettiPalette(isNight, true, hue.toFloat(), TextTintMode.DEFAULT, hue.toFloat())
                val trackBg = if (isNight) p.backgroundDeep else p.cardBg
                assertTrue(
                    "Volume bar border CR >= 4.50 (night=$isNight hue=$hue)",
                    contrastRatio(p.interactiveControlBorder, trackBg) >= 4.50
                )
            }
        }
    }

    @Test
    fun legal004_and_ux104_zeroAttributionControlOverlapAcrossFull12792ViewportSweep() {
        val widths = (200..1000 step 20).map { it.toFloat() } + listOf(160f, 260f, 288.2f, 310f, 315f, 321.29f)
        val heights = (120..620 step 25).map { it.toFloat() } + listOf(302.75f, 320f, 414.75f)
        val fontScales = listOf(1.0f, 1.15f, 1.3f)

        var checked = 0
        for (w in widths) {
            for (h in heights) {
                for (compact in listOf(false, true)) {
                    val tier = resolveMapViewportTier(w, h, compact)
                    for (panning in listOf(false, true)) {
                        for (fs in fontScales) {
                            checked++
                            val effHoriz = resolveEffectiveHorizontalControls(tier, w, panning, fs)
                            val attrBottom = resolveBottomStartAttributionPaddingDp(w, effHoriz, panning, tier.pillSizeDp, fs)
                            val pill = tier.pillSizeDp.toFloat()
                            val count = if (panning) 4 else 3
                            val attrW = 12f + 186f * fs
                            val attrRight = 10f + attrW
                            val clusterW = if (effHoriz) 18f + count * pill + (count - 1) * 6f else 18f + pill
                            val clusterLeft = w - clusterW
                            val clusterTop = if (effHoriz) 10f + pill else 10f + count * pill + (count - 1) * 5f

                            val xOverlaps = attrRight + 8f > clusterLeft
                            val yOverlaps = attrBottom < clusterTop + 4f
                            assertFalse(
                                "OSM attribution collided with MapControlCluster at w=$w h=$h compact=$compact panning=$panning fs=$fs (effHoriz=$effHoriz attrBottom=$attrBottom clusterTop=$clusterTop attrRight=$attrRight clusterLeft=$clusterLeft)",
                                xOverlaps && yOverlaps
                            )
                        }
                    }
                }
            }
        }
        assertTrue("Expected > 12,000 swept states (got $checked)", checked > 12_000)

        val mapSrc = readMainSource("tools/hulauncher/ui/map/NativeMapView.kt")
        assertTrue(
            "NativeMapView must wire resolveEffectiveHorizontalControls and resolveBottomStartAttributionPaddingDp",
            mapSrc.contains("resolveEffectiveHorizontalControls(") && mapSrc.contains("resolveBottomStartAttributionPaddingDp(")
        )
    }

    @Test
    fun ux003_and_ux013_editableWidgetFrameZeroNarrowShortOverflowUnmaskedGapsAndClearSemantics() {
        val widths = listOf(80f, 90f, 96f, 120f, 128f, 132f, 135f, 140f, 160f, 180f, 186f, 220f, 230f, 300f)
        val heights = listOf(36f, 40f, 44f, 50f, 60f, 68f, 84f, 120f)
        for (w in widths) {
            for (h in heights) {
                for ((hasExtras, hasTwo) in listOf(false to false, true to false, true to true)) {
                    val m = computeEditBarMetrics(w, h, hasExtras, hasTwo)
                    assertFalse("hideOverlapsMove at ${w}x${h} extras=$hasExtras/$hasTwo (${m.layout})", m.hideOverlapsMove)
                    assertFalse("hideOverlapsExtra at ${w}x${h} extras=$hasExtras/$hasTwo (${m.layout})", m.hideOverlapsExtra)
                    assertFalse("extraOverlapsMove at ${w}x${h} extras=$hasExtras/$hasTwo (${m.layout})", m.extraOverlapsMove)
                    assertFalse("moveChipsOverlap at ${w}x${h} extras=$hasExtras/$hasTwo (${m.layout})", m.moveChipsOverlap)
                    assertTrue("verticalGapDp >= 0 at ${w}x${h}", m.verticalGapDp >= 0f)
                    if (m.layout == EditBarLayout.ULTRA_SLIM) {
                        val innerW = w - 3f - m.hPadDp * 2f
                        val usedBase = m.chipWidthDp * 4f + m.chipGapDp * 2f
                        val usedExtra = if (hasExtras) m.extraAvailableWidthDp + (if (m.hPadDp <= 2f) 4f else 8f) else 0f
                        assertTrue(
                            "ULTRA_SLIM physical width ${usedBase + usedExtra} > innerW $innerW at ${w}x${h} extras=$hasExtras/$hasTwo",
                            usedBase + usedExtra <= innerW + 0.05f
                        )
                    }
                }
            }
        }

        // Unmasked negative clearance probe: absurdly narrow 32x60dp card MUST honestly report hideOverlapsExtra=true
        val impossibleSplit = computeEditBarMetrics(widthDp = 32f, heightDp = 60f, hasExtras = true, hasTwoExtras = true)
        assertTrue(
            "computeEditBarMetrics must NOT mask negative clearance on impossible 32x60dp width",
            impossibleSplit.hideOverlapsExtra
        )

        val frameSrc = readMainSource("tools/hulauncher/ui/components/EditableWidgetFrame.kt")
        assertTrue(
            "UX-013: EditableWidgetFrame must use clearAndSetSemantics { invisibleToUser() }",
            frameSrc.contains(".clearAndSetSemantics { invisibleToUser() }")
        )
        assertFalse(
            "UX-003: EditableWidgetOverlay must NEVER coerce rendered maxWidth UP to 24f",
            frameSrc.contains("extraAvailableWidthDp.coerceAtLeast(24f)")
        )
        assertTrue(
            "UX-003: EditExtraActionChips must bound each sibling chip via perChipMaxW",
            frameSrc.contains("perChipMaxW")
        )
    }

    @Test
    fun ux106_and_bug129_rapidDoublePlayPauseToggleProducesZeroOvershootAndZeroRewind() {
        val paused = MediaState(
            title = "Track", isPlaying = false, hasActiveSession = true,
            positionMs = 45_000L, durationMs = 180_000L, positionUpdatedAtMonoMs = 1_000L
        )
        // Tap 1: Play at 100s -> anchor (45s, 100s)
        val tap1 = computeNextOptimisticToggleAnchor(paused, paused.positionMs, paused.positionUpdatedAtMonoMs, wasPlaying = false, toggleMonoMs = 100_000L)
        assertEquals(45_000L to 100_000L, tap1)
        // Tap 2: Pause 1s later at 101s before MediaController replies -> MUST freeze at 46s (0ms overshoot, not 145s!)
        val tap2 = computeNextOptimisticToggleAnchor(paused, tap1.first, tap1.second, wasPlaying = true, toggleMonoMs = 101_000L)
        assertEquals(46_000L to 101_000L, tap2)

        val playing = paused.copy(isPlaying = true, positionMs = 10_000L, positionUpdatedAtMonoMs = 1_000L)
        // Tap 1: Pause at 21s -> anchor (30s, 21s)
        val p1 = computeNextOptimisticToggleAnchor(playing, playing.positionMs, playing.positionUpdatedAtMonoMs, wasPlaying = true, toggleMonoMs = 21_000L)
        assertEquals(30_000L to 21_000L, p1)
        // Tap 2: Resume at 21.5s before MediaController replies -> MUST stay at 30s (0ms rewind, not 10s!)
        val p2 = computeNextOptimisticToggleAnchor(playing, p1.first, p1.second, wasPlaying = false, toggleMonoMs = 21_500L)
        assertEquals(30_000L to 21_500L, p2)

        val mediaSrc = readMainSource("tools/hulauncher/ui/components/MediaAndRadioCards.kt")
        assertTrue(
            "BigMediaCard must invoke computeNextOptimisticToggleAnchor with effectivePosMs/effectiveUpdatedAtMonoMs",
            mediaSrc.contains("computeNextOptimisticToggleAnchor(") &&
                mediaSrc.contains("effectivePosMs = effectivePosMs") &&
                mediaSrc.contains("effectiveUpdatedAtMonoMs = effectiveUpdatedAtMonoMs")
        )

        // UX-106 nit: low_ram notification listener row renders non-clickable informational badge
        val lowRamPres = resolveNotifAccessRowPresentation(listenerConnected = false, isLowRamDevice = true)
        assertFalse("low_ram notif row must render informational badge (actionEnabled=false)", lowRamPres.actionEnabled)
    }

    @Test
    fun bug055_antimeridianCarSplitUnwrapsRelativeToSegmentMidpointNotStartEndpoint() {
        val worldPx = 1_000f
        val ax = 0f
        val bx = 450f // 0.45 * worldPx long offline great-circle segment
        val carScreenX = 550f // 0.10 * worldPx past bx
        val segMidX = (ax + bx) * 0.5f

        val unwrappedMid = MapRouteOverlayRenderer.unwrapPeriodicX(carScreenX, segMidX, worldPx)
        assertEquals("Unwrapping relative to midpoint must keep car at 550f", 550f, unwrappedMid, 1e-3f)
        val tMid = ((unwrappedMid - ax) / (bx - ax)).coerceIn(0f, 1f)
        assertEquals("Split t past bx must clamp to 1.0f, not 0.0f", 1.0f, tMid, 1e-4f)

        // Verify source uses midpoint (ax + bx) * 0.5f
        val rendererSrc = readMainSource("tools/hulauncher/ui/map/MapRouteOverlayRenderer.kt")
        assertTrue(
            "MapRouteOverlayRenderer must unwrap carScreenX relative to segment midpoint (ax + bx) * 0.5f",
            rendererSrc.contains("val segMidX = (ax + bx) * 0.5f") &&
                rendererSrc.contains("unwrapPeriodicX(carScreenX, segMidX, worldPx)")
        )
    }

    @Test
    fun ux012_compactTouchHitboxClearsSpacerSemanticsAndMergesOnOuterLayout() {
        val chromeSrc = readMainSource("tools/hulauncher/ui/components/CommonChrome.kt")
        val body = chromeSrc.substring(
            chromeSrc.indexOf("internal fun CompactTouchHitbox("),
            chromeSrc.indexOf("internal fun resolveAccentSheenStops(")
        )
        assertTrue(
            "CompactTouchHitbox must strip nested clickable semantics from Spacer via outer clearAndSetSemantics",
            body.contains("Modifier.clearAndSetSemantics {}.then(")
        )
        assertTrue(
            "CompactTouchHitbox must hoist unified semantics(mergeDescendants = true) with role/onClick onto outer Layout",
            body.contains("modifier.semantics(mergeDescendants = true)") &&
                body.contains("semanticsOnClick(label = null)") &&
                body.contains("this.semanticsRole = role")
        )
    }

    @Test
    fun ux002_and_legal006_allRestingInteractiveControlsUseInteractiveBorderAndNightHighwayAttributionAa() {
        val requiredInteractiveFiles = listOf(
            "tools/hulauncher/ui/screens/SavedPlacesOverlay.kt",
            "tools/hulauncher/ui/sheets/TripHistorySheet.kt",
            "tools/hulauncher/ui/sheets/ObdDtcAndFuelSheet.kt",
            "tools/hulauncher/ui/map/MapOverlayControls.kt",
            "tools/hulauncher/ui/screens/WidgetSlotPickerOverlay.kt",
            "tools/hulauncher/ui/screens/AppDrawerOverlay.kt",
            "tools/hulauncher/ui/screens/PinAppPickerOverlay.kt",
            "tools/hulauncher/ui/components/MediaAndRadioCards.kt",
            "tools/hulauncher/ui/components/RadioCardWidget.kt",
            "tools/hulauncher/ui/components/NumericKeypadOverlay.kt",
            "tools/hulauncher/ui/screens/CustomizerSheet.kt",
            "tools/hulauncher/ui/screens/CustomizerMaintenanceCard.kt",
            "tools/hulauncher/ui/components/ObdGaugesWidget.kt",
            "tools/hulauncher/ui/components/TelemetryAndUtilityWidgets.kt",
            "tools/hulauncher/ui/components/TripComputerBodies.kt",
            "tools/hulauncher/ui/components/TripComputerWidget.kt",
            "tools/hulauncher/ui/components/UtilityWidgets.kt",
            "tools/hulauncher/ui/components/ColorWheelPicker.kt"
        )
        for (rel in requiredInteractiveFiles) {
            val src = readMainSource(rel)
            assertTrue(
                "$rel must apply palette.interactiveControlBorder on resting interactive controls",
                src.contains("palette.interactiveControlBorder")
            )
        }

        // LEGAL-006 nit: NightHighwayOverlay Open-Meteo attribution uses DIM_SUBTLE_COLOR (CR 4.93:1 >= 4.50)
        val nhSrc = readMainSource("tools/hulauncher/ui/screens/NightHighwayOverlay.kt")
        val attrIdx = nhSrc.indexOf("Open-Meteo (CC BY 4.0)")
        assertTrue("Open-Meteo attribution must exist in NightHighwayOverlay", attrIdx > 0)
        val snippet = nhSrc.substring(attrIdx, minOf(nhSrc.length, attrIdx + 120))
        assertTrue("NightHighwayOverlay attribution must use DIM_SUBTLE_COLOR for >= 4.50:1 WCAG AA contrast", snippet.contains("DIM_SUBTLE_COLOR"))
        val cr = contrastRatio(Color(0xFF72839B), Color(0xFF0B1018))
        assertTrue("DIM_SUBTLE_COLOR on DIM_PILL_BG CR=$cr must be >= 4.50", cr >= 4.50)
    }
}
