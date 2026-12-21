package tools.hulauncher.ui

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.TextTintMode
import tools.hulauncher.service.MediaState
import tools.hulauncher.ui.components.EditBarLayout
import tools.hulauncher.ui.components.computeEditBarMetrics
import tools.hulauncher.ui.components.computeNextOptimisticToggleAnchor
import tools.hulauncher.ui.map.MapRouteOverlayRenderer
import tools.hulauncher.ui.map.resolveBottomStartAttributionPaddingDp
import tools.hulauncher.ui.map.resolveEffectiveHorizontalControls
import tools.hulauncher.ui.map.resolveMapViewportTier
import tools.hulauncher.ui.screens.resolveNotifAccessRowPresentation
import tools.hulauncher.ui.sheets.resolveCockpitNoticeColors
import tools.hulauncher.ui.theme.CockpitMetrics
import tools.hulauncher.ui.theme.buildLacettiPalette
import java.io.File
import kotlin.math.pow

/**
 * Behavioral regression suite locking all L4-r1 and L4-r2 court blocker & nit remediations
 * (UX-102, UX-002, LEGAL-004/UX-104, UX-003/UX-013, UX-106/BUG-129, UX-012, BUG-055, LEGAL-006, BUG-127).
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

    private fun linearChannel(c: Double): Double =
        if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)

    private fun luminance(color: Color): Double =
        0.2126 * linearChannel(color.red.toDouble()) +
            0.7152 * linearChannel(color.green.toDouble()) +
            0.0722 * linearChannel(color.blue.toDouble())

    private fun compositedContrastRatio(fg: Color, bg: Color): Double {
        val opaqueBg = if (bg.alpha < 1f) compositeOver(bg, Color.Black) else bg
        val compFg = if (fg.alpha < 1f) compositeOver(fg, opaqueBg) else fg
        val la = luminance(compFg)
        val lb = luminance(opaqueBg)
        return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
    }

    @Test
    fun ux102_nightHighwayBottomToastsStackAndMaintain7To1AcrossAllModesAndTints() {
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

        // DriveLockNoticePill and resolveCockpitNoticeColors MUST gate OLED tokens unconditionally on forceDarkSurface
        val pillSrc = readMainSource("tools/hulauncher/ui/sheets/CockpitNoticePill.kt")
        assertFalse(
            "CockpitNoticePill must NOT gate OLED tokens on forceDarkSurface && !palette.isNight",
            pillSrc.contains("forceDarkSurface && !palette.isNight")
        )

        // Volume bar track border >= 4.50 AND OLED NightHighway notice >= 7.0 across Day/Night x all TextTintModes x 360 hues
        for (hue in 0 until 360) {
            for (isNight in listOf(true, false)) {
                for (wp in listOf(true, false)) {
                    val p = buildLacettiPalette(isNight, wp, hue.toFloat(), TextTintMode.DEFAULT, hue.toFloat())
                    val trackBg = if (isNight) p.backgroundDeep else p.cardBg
                    assertTrue(
                        "Composited volume bar border CR >= 4.50 (night=$isNight wp=$wp hue=$hue)",
                        compositedContrastRatio(p.interactiveControlBorder, trackBg) >= 4.50
                    )
                    assertTrue(
                        "Composited interactiveControlBorder vs cardElevated CR >= 3.00 (night=$isNight wp=$wp hue=$hue)",
                        compositedContrastRatio(p.interactiveControlBorder, p.cardElevated) >= 3.00
                    )
                    assertTrue(
                        "Composited interactiveControlBorder vs cardBg CR >= 3.00 (night=$isNight wp=$wp hue=$hue)",
                        compositedContrastRatio(p.interactiveControlBorder, p.cardBg) >= 3.00
                    )
                    for (tint in TextTintMode.entries) {
                        val tp = buildLacettiPalette(isNight, wp, hue.toFloat(), tint, hue.toFloat())
                        for (isErr in listOf(false, true)) {
                            val oled = resolveCockpitNoticeColors(tp, isError = isErr, forceDarkSurface = true)
                            assertTrue(
                                "NightHighway notice bg L <= 0.025 (night=$isNight wp=$wp tint=$tint hue=$hue)",
                                luminance(oled.bg) <= 0.025
                            )
                            assertTrue(
                                "NightHighway notice ink CR >= 7.0 (night=$isNight wp=$wp tint=$tint hue=$hue err=$isErr)",
                                compositedContrastRatio(oled.text, oled.bg) >= 7.0
                            )
                        }
                    }
                }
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
        assertTrue(
            "BUG-127 nit: NativeMapView must pass sanitized initialLat/initialLon to MapInteractionState",
            mapSrc.contains("MapInteractionState(initialLat, initialLon, initialAutoZoom)")
        )
    }

    @Test
    fun ux003_and_ux013_editableWidgetFrameZeroOverlapBoundedExtraHitboxAcross80To500DpAndClearSemantics() {
        val target = CockpitMetrics.COMPACT_TOUCH_MIN_DP.value
        val widths = listOf(80f, 90f, 96f, 120f, 128f, 132f, 135f, 140f, 160f, 180f, 186f, 220f, 230f, 300f, 360f, 420f, 460f, 500f)
        val heights = listOf(36f, 40f, 44f, 50f, 58f, 60f, 68f, 84f, 120f)
        for (w in widths) {
            for (h in heights) {
                for ((hasExtras, hasTwo) in listOf(false to false, true to false, true to true)) {
                    val m = computeEditBarMetrics(w, h, hasExtras, hasTwo)
                    assertFalse("hideOverlapsMove at ${w}x${h} extras=$hasExtras/$hasTwo (${m.layout})", m.hideOverlapsMove)
                    assertFalse("hideOverlapsExtra at ${w}x${h} extras=$hasExtras/$hasTwo (${m.layout})", m.hideOverlapsExtra)
                    assertFalse("extraOverlapsMove at ${w}x${h} extras=$hasExtras/$hasTwo (${m.layout})", m.extraOverlapsMove)
                    assertFalse("moveChipsOverlap at ${w}x${h} extras=$hasExtras/$hasTwo (${m.layout})", m.moveChipsOverlap)
                    assertFalse("extraChipsOverlap at ${w}x${h} extras=$hasExtras/$hasTwo (${m.layout})", m.extraChipsOverlap)
                    assertTrue("verticalGapDp >= 0 at ${w}x${h}", m.verticalGapDp >= 0f)
                    assertTrue(
                        "extraHitWidthDp (${m.extraHitWidthDp}) must NEVER exceed COMPACT_TOUCH_MIN_DP ($target) at ${w}x${h} extras=$hasExtras/$hasTwo",
                        m.extraHitWidthDp <= target + 0.01f
                    )
                    if (hasExtras && hasTwo) {
                        val gap = if (m.layout == EditBarLayout.ULTRA_SLIM && m.hPadDp <= 2f) 2f else 4f
                        // Verify ZERO sibling overlap for BOTH compact 20dp icon pills AND 62dp 'Сменить'/'Удалить' pills
                        for (actualVisW in listOf(20f, 62f)) {
                            val hitW = maxOf(actualVisW, m.extraHitWidthDp)
                            val overhang = (hitW - actualVisW) * 0.5f
                            assertTrue(
                                "Two ${actualVisW}dp extra pills overlap by ${2f * overhang - gap}dp at ${w}x${h} (extraHitW=${m.extraHitWidthDp})",
                                2f * overhang <= gap + 0.01f
                            )
                        }
                    }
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
        val tap1 = computeNextOptimisticToggleAnchor(paused, paused.positionMs, paused.positionUpdatedAtMonoMs, wasPlaying = false, toggleMonoMs = 100_000L)
        assertEquals(45_000L to 100_000L, tap1)
        val tap2 = computeNextOptimisticToggleAnchor(paused, tap1.first, tap1.second, wasPlaying = true, toggleMonoMs = 101_000L)
        assertEquals(46_000L to 101_000L, tap2)

        val playing = paused.copy(isPlaying = true, positionMs = 10_000L, positionUpdatedAtMonoMs = 1_000L)
        val p1 = computeNextOptimisticToggleAnchor(playing, playing.positionMs, playing.positionUpdatedAtMonoMs, wasPlaying = true, toggleMonoMs = 21_000L)
        assertEquals(30_000L to 21_000L, p1)
        val p2 = computeNextOptimisticToggleAnchor(playing, p1.first, p1.second, wasPlaying = false, toggleMonoMs = 21_500L)
        assertEquals(30_000L to 21_500L, p2)

        val mediaSrc = readMainSource("tools/hulauncher/ui/components/MediaAndRadioCards.kt")
        assertTrue(
            "BigMediaCard must invoke computeNextOptimisticToggleAnchor with effectivePosMs/effectiveUpdatedAtMonoMs",
            mediaSrc.contains("computeNextOptimisticToggleAnchor(") &&
                mediaSrc.contains("effectivePosMs = effectivePosMs") &&
                mediaSrc.contains("effectiveUpdatedAtMonoMs = effectiveUpdatedAtMonoMs")
        )

        val lowRamPres = resolveNotifAccessRowPresentation(listenerConnected = false, isLowRamDevice = true)
        assertFalse("low_ram notif row must render informational badge (actionEnabled=false)", lowRamPres.actionEnabled)
    }

    @Test
    fun bug055_antimeridianCarSplitUnwrapsRelativeToSegmentMidpointNotStartEndpoint() {
        val worldPx = 1_000f
        val ax = 0f
        val bx = 450f
        val carScreenX = 550f
        val segMidX = (ax + bx) * 0.5f

        val unwrappedMid = MapRouteOverlayRenderer.unwrapPeriodicX(carScreenX, segMidX, worldPx)
        assertEquals("Unwrapping relative to midpoint must keep car at 550f", 550f, unwrappedMid, 1e-3f)
        val tMid = ((unwrappedMid - ax) / (bx - ax)).coerceIn(0f, 1f)
        assertEquals("Split t past bx must clamp to 1.0f, not 0.0f", 1.0f, tMid, 1e-4f)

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
    fun ux002_and_legal006_zeroRestingEnabledInteractiveControlsOnCardOrSpecularBorder() {
        // Explicit regression checks for EVERY control site previously caught on cardBorder or specular brush
        val tripSrc = readMainSource("tools/hulauncher/ui/components/TripComputerWidget.kt")
        assertFalse(
            "TripComputerWidget Trip A/B toggle chip must use interactiveControlBorder, not cardBorder",
            tripSrc.contains("if (display.activeLeg == TripLegId.TRIP_B) palette.accent else palette.cardBorder")
        )
        assertTrue(
            "TripComputerWidget SERVICE reset chip must dim border to cardBorder when serviceResetLocked",
            tripSrc.contains("if (serviceResetLocked) palette.cardBorder else if (chipDisp.isPrompting)")
        )

        val pickerSrc = readMainSource("tools/hulauncher/ui/screens/WidgetSlotPickerOverlay.kt")
        val pickerOptBody = pickerSrc.substring(pickerSrc.indexOf("private fun PickerOptionCard("))
        assertFalse(
            "PickerOptionCard must not use cardBorder or accent.copy(alpha = 0.45f) for interactive radio borders",
            pickerOptBody.contains("else -> palette.cardBorder") || pickerOptBody.contains("palette.accent.copy(alpha = 0.45f)")
        )

        val keypadSrc = readMainSource("tools/hulauncher/ui/components/NumericKeypadOverlay.kt")
        assertTrue(
            "NumericKeypadOverlay display input box must use palette.inputBorder",
            keypadSrc.contains("digits.isEmpty() -> palette.inputBorder") && keypadSrc.contains("else -> palette.inputBorder")
        )

        // Resting enabled interactive controls must NOT use rememberSpecularBorderBrush
        val specularInteractiveProhibited = listOf(
            "tools/hulauncher/ui/screens/AmbientHorizonScreen.kt",
            "tools/hulauncher/ui/screens/NightDriveScreen.kt",
            "tools/hulauncher/ui/screens/AppDrawerOverlay.kt"
        )
        for (rel in specularInteractiveProhibited) {
            assertFalse(
                "$rel must not style resting interactive controls with rememberSpecularBorderBrush",
                readMainSource(rel).contains("rememberSpecularBorderBrush(")
            )
        }
        val chromeSrc = readMainSource("tools/hulauncher/ui/components/CommonChrome.kt")
        val thumbSection = chromeSrc.substring(chromeSrc.indexOf("fun LargeThumbButton("))
        assertFalse(
            "LargeThumbButton / LargeThumbIconButton must use interactiveControlBorder, not rememberSpecularBorderBrush",
            thumbSection.contains("rememberSpecularBorderBrush(")
        )
        val dashSrc = readMainSource("tools/hulauncher/ui/screens/DashboardModels.kt")
        val obdChipSection = dashSrc.substring(
            dashSrc.indexOf("internal fun SharedObdHeaderChipLeaf("),
            dashSrc.indexOf("fun BottomAutomotiveDock(")
        )
        assertFalse(
            "SharedObdHeaderChipLeaf must use interactiveControlBorder, not rememberSpecularBorderBrush or cardBorder",
            obdChipSection.contains("rememberSpecularBorderBrush(") || obdChipSection.contains("palette.cardBorder")
        )

        // LEGAL-006 nit: NightHighwayOverlay Open-Meteo attribution uses DIM_SUBTLE_COLOR (CR 4.93:1 >= 4.50)
        val nhSrc = readMainSource("tools/hulauncher/ui/screens/NightHighwayOverlay.kt")
        val attrIdx = nhSrc.indexOf("Open-Meteo (CC BY 4.0)")
        assertTrue("Open-Meteo attribution must exist in NightHighwayOverlay", attrIdx > 0)
        val snippet = nhSrc.substring(attrIdx, minOf(nhSrc.length, attrIdx + 120))
        assertTrue("NightHighwayOverlay attribution must use DIM_SUBTLE_COLOR for >= 4.50:1 WCAG AA contrast", snippet.contains("DIM_SUBTLE_COLOR"))
        val cr = compositedContrastRatio(Color(0xFF72839B), Color(0xFF0B1018))
        assertTrue("DIM_SUBTLE_COLOR on DIM_PILL_BG CR=$cr must be >= 4.50", cr >= 4.50)
    }
}
