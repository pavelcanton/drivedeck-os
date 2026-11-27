package tools.hulauncher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.data.WeatherInfo
import tools.hulauncher.domain.DriverAssistRules
import tools.hulauncher.domain.LauncherSkin
import tools.hulauncher.domain.MaintenanceConfig
import tools.hulauncher.domain.ObdGaugePreset
import tools.hulauncher.domain.ObdMetricKind
import tools.hulauncher.domain.ObdPid
import tools.hulauncher.domain.QuickActionKind
import tools.hulauncher.domain.SpeedSource
import tools.hulauncher.domain.SpeedoSubMetric
import tools.hulauncher.domain.TextTintMode
import tools.hulauncher.domain.TripCellKind
import tools.hulauncher.domain.TripSnapshot
import tools.hulauncher.domain.WeatherDetailMode
import tools.hulauncher.domain.WidgetLayoutEngine
import tools.hulauncher.domain.WidgetMetricsEngine
import tools.hulauncher.domain.WidgetPrefs
import tools.hulauncher.domain.WidgetSize
import tools.hulauncher.domain.WidgetType
import tools.hulauncher.service.ObdConnectionStatus
import tools.hulauncher.service.ObdLiveState
import tools.hulauncher.service.TelemetryState
import tools.hulauncher.ui.components.EditBarLayout
import tools.hulauncher.ui.components.SpeedoDisplay
import tools.hulauncher.ui.components.SpeedoObdSlice
import tools.hulauncher.ui.components.TripCardTier
import tools.hulauncher.ui.components.TripDisplay
import tools.hulauncher.ui.components.formatObdMetric
import tools.hulauncher.ui.components.formatTripCell
import tools.hulauncher.ui.components.formatWeatherDetailLine
import tools.hulauncher.ui.components.isOfflineIceCacheFresh
import tools.hulauncher.ui.components.resolveEditBarLayout
import tools.hulauncher.ui.components.resolveSpeedoSubMetric
import tools.hulauncher.ui.components.toTripDisplay
import tools.hulauncher.ui.screens.partitionTeyesColumns
import tools.hulauncher.ui.screens.resolveTeyesColumnWeights
import tools.hulauncher.ui.theme.buildLacettiPalette

class WidgetLayoutConfigTest {
    @Test
    fun ambientHorizonIncludesLive3dMapByDefault() {
        val defaults = WidgetLayoutEngine.defaultSlotsFor(LauncherSkin.AMBIENT_HORIZON)
        val mapSlot = defaults.first { it.type == WidgetType.MAP_3D }
        assertTrue(mapSlot.visible)
        assertEquals(WidgetSize.L, mapSlot.size)
    }

    @Test
    fun toggleCycleMoveAndSerializationRoundTripCleanly() {
        var slots = WidgetLayoutEngine.defaultSlotsFor(LauncherSkin.TEYES_COCKPIT)
        slots = WidgetLayoutEngine.toggleVisibility(slots, WidgetType.TRIP_COMPUTER)
        assertTrue(slots.first { it.type == WidgetType.TRIP_COMPUTER }.visible)

        slots = WidgetLayoutEngine.cycleSize(slots, WidgetType.TRIP_COMPUTER)
        assertEquals(WidgetSize.M, slots.first { it.type == WidgetType.TRIP_COMPUTER }.size)
        slots = WidgetLayoutEngine.cycleSize(slots, WidgetType.TRIP_COMPUTER)
        assertEquals(WidgetSize.L, slots.first { it.type == WidgetType.TRIP_COMPUTER }.size)
        slots = WidgetLayoutEngine.cycleSize(slots, WidgetType.TRIP_COMPUTER)
        assertEquals(WidgetSize.S, slots.first { it.type == WidgetType.TRIP_COMPUTER }.size)

        val firstBefore = slots.first().type
        slots = WidgetLayoutEngine.moveSlot(slots, firstBefore, +1)
        assertEquals(firstBefore, slots[1].type)

        val encoded = WidgetLayoutEngine.encode(slots)
        val decoded = WidgetLayoutEngine.decode(encoded, LauncherSkin.TEYES_COCKPIT)
        assertEquals(slots, decoded)

        // Forward compatibility: partial stored string still appends newly introduced defaults
        val partial = WidgetLayoutEngine.decode("MAP_3D:0:L", LauncherSkin.AMBIENT_HORIZON)
        assertFalse(partial.first { it.type == WidgetType.MAP_3D }.visible)
        assertTrue(partial.any { it.type == WidgetType.THIRD_PARTY_WIDGET })
    }

    @Test
    fun all10WidgetTypesExistOnEverySkinAndDecodeDeduplicatesCleanly() {
        val allTypes = WidgetType.entries.toSet()
        assertEquals(10, allTypes.size)

        for (skin in LauncherSkin.entries) {
            val defaults = WidgetLayoutEngine.defaultSlotsFor(skin)
            assertEquals("Skin $skin must contain all 10 unique widgets", 10, defaults.size)
            assertEquals(allTypes, defaults.map { it.type }.toSet())
            val obdSlot = defaults.first { it.type == WidgetType.OBD_GAUGES }
            assertFalse("OBD_GAUGES must default hidden on $skin so existing layouts stay untouched", obdSlot.visible)
            assertEquals(WidgetSize.M, obdSlot.size)
        }

        // Backward compatibility: legacy 9-widget saved string preserves exact order/visibility and appends OBD_GAUGES hidden
        val legacy9 = listOf(
            "MAP_3D:1:L",
            "MEDIA:1:M",
            "WEATHER:1:S",
            "SPEEDOMETER:1:S",
            "RADIO:0:M",
            "TRIP_COMPUTER:1:M",
            "PINNED_APPS:0:M",
            "QUICK_ACTIONS:0:S",
            "THIRD_PARTY_WIDGET:0:M"
        ).joinToString(";")
        val upgraded = WidgetLayoutEngine.decode(legacy9, LauncherSkin.AMBIENT_HORIZON)
        assertEquals(10, upgraded.size)
        assertEquals(WidgetType.OBD_GAUGES, upgraded.last().type)
        assertFalse(upgraded.last().visible)
        assertEquals(WidgetSize.M, upgraded.last().size)
        assertTrue(upgraded.first { it.type == WidgetType.TRIP_COMPUTER }.visible)

        // Duplicate + malformed entries in persisted string must be deduplicated cleanly
        val corrupted = "MAP_3D:0:S;MAP_3D:1:L;BAD_TYPE:1:M;MEDIA:1:L;MEDIA:0:S;malformed"
        val decoded = WidgetLayoutEngine.decode(corrupted, LauncherSkin.NIGHT_DRIVE)
        assertEquals(10, decoded.size)
        assertEquals(allTypes, decoded.map { it.type }.toSet())
        // First occurrence wins on deduplication
        val mapSlot = decoded.first { it.type == WidgetType.MAP_3D }
        assertFalse(mapSlot.visible)
        assertEquals(WidgetSize.S, mapSlot.size)
        val mediaSlot = decoded.first { it.type == WidgetType.MEDIA }
        assertTrue(mediaSlot.visible)
        assertEquals(WidgetSize.L, mediaSlot.size)

        // Boundary moveSlot clamping
        val atTop = WidgetLayoutEngine.moveSlot(decoded, decoded.first().type, -1)
        assertEquals(decoded, atTop)
        val atBottom = WidgetLayoutEngine.moveSlot(decoded, decoded.last().type, +1)
        assertEquals(decoded, atBottom)

        // Teyes Cockpit default visible slots are grouped by visual column (left before right)
        // so 1-tap reorder immediately swaps adjacent slots within each column
        val teyesVisible = WidgetLayoutEngine.defaultSlotsFor(LauncherSkin.TEYES_COCKPIT)
            .filter { it.visible }
            .map { it.type }
        assertEquals(
            listOf(
                WidgetType.MEDIA,
                WidgetType.PINNED_APPS,
                WidgetType.WEATHER,
                WidgetType.MAP_3D,
                WidgetType.RADIO
            ),
            teyesVisible
        )
    }

    @Test
    fun editBarLayoutAdaptsToUltraSlimNarrowAndStandardWidgetCards() {
        // Ultra-slim cards (heightDp < 68 && widthDp >= 132, e.g. Night Drive QuickActions ~52dp tall)
        assertEquals(EditBarLayout.ULTRA_SLIM, resolveEditBarLayout(widthDp = 460f, heightDp = 52f))
        assertEquals(EditBarLayout.ULTRA_SLIM, resolveEditBarLayout(widthDp = 240f, heightDp = 64f))
        assertEquals(EditBarLayout.ULTRA_SLIM, resolveEditBarLayout(widthDp = 132f, heightDp = 67.9f))

        // Narrow-and-short corner case (widthDp < 132 even when heightDp < 68) falls back to SPLIT_TOP_BOTTOM
        assertEquals(EditBarLayout.SPLIT_TOP_BOTTOM, resolveEditBarLayout(widthDp = 120f, heightDp = 64f))
        assertEquals(EditBarLayout.SPLIT_TOP_BOTTOM, resolveEditBarLayout(widthDp = 131.9f, heightDp = 67.9f))

        // Ultra-narrow cards (< 142dp wide, e.g. 7..9 widgets enabled) split TopStart/BottomCenter to avoid collisions
        assertEquals(EditBarLayout.SPLIT_TOP_BOTTOM, resolveEditBarLayout(widthDp = 110f, heightDp = 120f))
        assertEquals(EditBarLayout.SPLIT_TOP_BOTTOM, resolveEditBarLayout(widthDp = 141.9f, heightDp = 90f))

        // Compact cards (142..217.9dp wide, e.g. 8..9-widget rows) get full-width compact header strip without chopped titles
        assertEquals(EditBarLayout.COMPACT_HEADER, resolveEditBarLayout(widthDp = 142f, heightDp = 110f))
        assertEquals(EditBarLayout.COMPACT_HEADER, resolveEditBarLayout(widthDp = 193f, heightDp = 92f))
        assertEquals(EditBarLayout.COMPACT_HEADER, resolveEditBarLayout(widthDp = 217.9f, heightDp = 92f))

        // Standard cards (>= 218dp wide) get full-width opaque header strip with 32dp chips and centered widget title
        assertEquals(EditBarLayout.HEADER_WITH_TITLE, resolveEditBarLayout(widthDp = 218f, heightDp = 92f))
        assertEquals(EditBarLayout.HEADER_WITH_TITLE, resolveEditBarLayout(widthDp = 450f, heightDp = 240f))
    }

    @Test
    fun moveWithinGroupSwapsAdjacentVisibleSlotsInSingleTapSkippingHiddenSlots() {
        // Ambient Horizon default: MAP_3D(V), MEDIA(V), WEATHER(V), SPEEDOMETER(V), RADIO(H), TRIP(H), PINNED(H), QUICK(H), 3P(H)
        // Enable QUICK_ACTIONS (index 7, with 3 hidden widgets between SPEEDOMETER and QUICK_ACTIONS)
        var slots = WidgetLayoutEngine.defaultSlotsFor(LauncherSkin.AMBIENT_HORIZON)
        slots = WidgetLayoutEngine.toggleVisibility(slots, WidgetType.QUICK_ACTIONS)
        val visibleOrder = slots.filter { it.visible }.map { it.type }
        assertEquals(
            listOf(WidgetType.MAP_3D, WidgetType.MEDIA, WidgetType.WEATHER, WidgetType.SPEEDOMETER, WidgetType.QUICK_ACTIONS),
            visibleOrder
        )

        // Single-tap movePrev on QUICK_ACTIONS must immediately swap with SPEEDOMETER (not a hidden slot!)
        val moved = WidgetLayoutEngine.moveWithinGroup(slots, WidgetType.QUICK_ACTIONS, visibleOrder, -1)
        assertEquals(
            listOf(WidgetType.MAP_3D, WidgetType.MEDIA, WidgetType.WEATHER, WidgetType.QUICK_ACTIONS, WidgetType.SPEEDOMETER),
            moved.filter { it.visible }.map { it.type }
        )

        // Boundary clamp at start/end of group is a clean no-op
        assertEquals(moved, WidgetLayoutEngine.moveWithinGroup(moved, WidgetType.MAP_3D, visibleOrder, -1))
        assertEquals(slots, WidgetLayoutEngine.moveWithinGroup(slots, WidgetType.QUICK_ACTIONS, visibleOrder, +1))
    }

    @Test
    fun teyesCockpitPartitionAndDenseReorderHaveZeroDeadBoundaryTaps() {
        val baseSlots = WidgetLayoutEngine.defaultSlotsFor(LauncherSkin.TEYES_COCKPIT)

        // Default 5 visible widgets keep classic Teyes split: Left 3 (MEDIA, PINNED_APPS, WEATHER), Right 2 (MAP_3D, RADIO)
        val defaultVisible = baseSlots.filter { it.visible }
        val (defLeft, defRight) = partitionTeyesColumns(defaultVisible)
        assertEquals(listOf(WidgetType.MEDIA, WidgetType.PINNED_APPS, WidgetType.WEATHER), defLeft.map { it.type })
        assertEquals(listOf(WidgetType.MAP_3D, WidgetType.RADIO), defRight.map { it.type })

        // Verify 0..10 visible counts preserve all slots without drops and keep MAP_3D as right-column hero for 5..10
        for (count in 0..10) {
            val configured = baseSlots.mapIndexed { idx, slot -> slot.copy(visible = idx < count) }
            val visible = configured.filter { it.visible }
            val (left, right) = partitionTeyesColumns(visible)
            assertEquals("Count $count must preserve exact visible order", visible, left + right)
            if (count >= 5) {
                assertEquals(3, left.size)
                assertEquals(WidgetType.MAP_3D, right.first().type)
            }
        }

        // Verify column width ratios preserve classic 44/56 for 2..6 widgets and widen right column
        // to 38/62 for 7..10 widgets (whenever right column pairs cards) so YT5760B (845.5dp deck)
        // keeps left >= 320dp (6-in-1 PinnedApps) AND paired S+M cards on right >= 218dp (all titles visible).
        assertEquals(0.44f to 0.56f, resolveTeyesColumnWeights(leftCount = 3, rightCount = 2))
        assertEquals(0.44f to 0.56f, resolveTeyesColumnWeights(leftCount = 3, rightCount = 3))
        assertEquals(0.38f to 0.62f, resolveTeyesColumnWeights(leftCount = 3, rightCount = 4))
        assertEquals(0.38f to 0.62f, resolveTeyesColumnWeights(leftCount = 3, rightCount = 5))
        assertEquals(0.38f to 0.62f, resolveTeyesColumnWeights(leftCount = 3, rightCount = 6))
        assertEquals(0.38f to 0.62f, resolveTeyesColumnWeights(leftCount = 3, rightCount = 7))
        assertEquals(1f to 0f, resolveTeyesColumnWeights(leftCount = 1, rightCount = 0))
        val deckDp = 845.5f
        val (denseLeftW, denseRightW) = resolveTeyesColumnWeights(leftCount = 3, rightCount = 7)
        val leftDp = deckDp * denseLeftW
        val rightPairedUsableDp = (deckDp * denseRightW) - 8f
        val smallBesideMediumDp = rightPairedUsableDp * (WidgetSize.S.weight / (WidgetSize.S.weight + WidgetSize.M.weight))
        assertTrue("Dense left column ($leftDp dp) must stay >= 320dp for 6-icon PinnedApps", leftDp >= 320f)
        assertEquals(
            "Paired S beside M ($smallBesideMediumDp dp) must render full HEADER_WITH_TITLE",
            EditBarLayout.HEADER_WITH_TITLE,
            resolveEditBarLayout(widthDp = smallBesideMediumDp, heightDp = 90f)
        )

        // Dense layouts (6..10 visible widgets): EVERY non-boundary ▲/▼/◀/▶ tap across left/right
        // AND across former rightBase/leftOverflow boundary MUST visibly swap and be cleanly reversible
        for (count in 6..10) {
            val slots = baseSlots.mapIndexed { idx, slot -> slot.copy(visible = idx < count) }
            val visibleOrder = slots.filter { it.visible }.map { it.type }
            val (origLeft, origRight) = partitionTeyesColumns(slots.filter { it.visible })

            for (i in visibleOrder.indices) {
                val type = visibleOrder[i]
                if (i > 0) {
                    val movedUp = WidgetLayoutEngine.moveWithinGroup(slots, type, visibleOrder, -1)
                    val movedVisible = movedUp.filter { it.visible }
                    val (newLeft, newRight) = partitionTeyesColumns(movedVisible)
                    val movedOrder = movedVisible.map { it.type }
                    assertEquals(type, movedOrder[i - 1])
                    assertEquals(visibleOrder[i - 1], movedOrder[i])
                    assertTrue(
                        "Moving $type (-1) in $count-widget Teyes layout must visibly change columns",
                        newLeft != origLeft || newRight != origRight
                    )
                    // Reverse tap restores exact original layout
                    val restored = WidgetLayoutEngine.moveWithinGroup(movedUp, type, movedOrder, +1)
                    assertEquals(slots, restored)
                }
                if (i < visibleOrder.lastIndex) {
                    val movedDown = WidgetLayoutEngine.moveWithinGroup(slots, type, visibleOrder, +1)
                    val movedVisible = movedDown.filter { it.visible }
                    val (newLeft, newRight) = partitionTeyesColumns(movedVisible)
                    val movedOrder = movedVisible.map { it.type }
                    assertEquals(type, movedOrder[i + 1])
                    assertEquals(visibleOrder[i + 1], movedOrder[i])
                    assertTrue(
                        "Moving $type (+1) in $count-widget Teyes layout must visibly change columns",
                        newLeft != origLeft || newRight != origRight
                    )
                    val restored = WidgetLayoutEngine.moveWithinGroup(movedDown, type, movedOrder, -1)
                    assertEquals(slots, restored)
                }
            }
        }
    }

    @Test
    fun rightToLeftSwipeOpensDrawerSafelyWithoutMapPanConflict() {
        val width = 1280f
        val edgeZone = 58f
        val edgeThresh = 69f
        val bodyThresh = 96f

        // Right-edge right-to-left swipe opens drawer even if map sits on right (childConsumed = true)
        assertTrue(
            DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(
                startX = 1255f,
                containerWidthPx = width,
                totalDx = -80f,
                totalDy = 12f,
                edgeZonePx = edgeZone,
                edgeThresholdPx = edgeThresh,
                bodyThresholdPx = bodyThresh,
                childConsumed = true
            )
        )

        // Body swipe over non-scrolling widgets (unconsumed) opens drawer when clear horizontal left
        assertTrue(
            DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(
                startX = 900f,
                containerWidthPx = width,
                totalDx = -110f,
                totalDy = 15f,
                edgeZonePx = edgeZone,
                edgeThresholdPx = edgeThresh,
                bodyThresholdPx = bodyThresh,
                childConsumed = false
            )
        )

        // Map panning or LazyRow scrolling (childConsumed = true outside edge) MUST NOT open drawer
        assertFalse(
            DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(
                startX = 600f,
                containerWidthPx = width,
                totalDx = -140f,
                totalDy = 10f,
                edgeZonePx = edgeZone,
                edgeThresholdPx = edgeThresh,
                bodyThresholdPx = bodyThresh,
                childConsumed = true
            )
        )

        // Diagonal/vertical scroll or opposite direction MUST NOT open drawer
        assertFalse(
            DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(
                startX = 900f,
                containerWidthPx = width,
                totalDx = -100f,
                totalDy = 90f,
                edgeZonePx = edgeZone,
                edgeThresholdPx = edgeThresh,
                bodyThresholdPx = bodyThresh,
                childConsumed = false
            )
        )
        assertFalse(
            DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(
                startX = 1260f,
                containerWidthPx = width,
                totalDx = 120f,
                totalDy = 0f,
                edgeZonePx = edgeZone,
                edgeThresholdPx = edgeThresh,
                bodyThresholdPx = bodyThresh,
                childConsumed = false
            )
        )

        // Left-to-right close gesture from page 0 of AppDrawer
        assertTrue(
            DriverAssistRules.shouldTriggerLeftToRightDrawerClose(
                totalDx = 110f,
                totalDy = 15f,
                thresholdPx = bodyThresh,
                childConsumed = false
            )
        )
        assertFalse(
            DriverAssistRules.shouldTriggerLeftToRightDrawerClose(
                totalDx = 110f,
                totalDy = 15f,
                thresholdPx = bodyThresh,
                childConsumed = true
            )
        )
        assertFalse(
            DriverAssistRules.shouldTriggerLeftToRightDrawerClose(
                totalDx = -110f,
                totalDy = 0f,
                thresholdPx = bodyThresh,
                childConsumed = false
            )
        )
    }

    @Test
    fun widgetMetricsEngineSanitizeSmartSwapAndCodecHandleCorruptedInputs() {
        // Verify exact domain catalog cardinalities
        assertEquals(11, ObdPid.entries.size)
        assertEquals(15, ObdMetricKind.entries.size)
        assertEquals(4, ObdGaugePreset.entries.size)
        assertEquals(11, TripCellKind.entries.size)
        assertEquals(2, SpeedSource.entries.size)
        assertEquals(7, SpeedoSubMetric.entries.size)
        assertEquals(12, QuickActionKind.entries.size)
        assertEquals(3, WeatherDetailMode.entries.size)
        assertEquals(
            setOf(ObdPid.ENGINE_RPM, ObdPid.INTAKE_TEMP, ObdPid.MIL_STATUS),
            ObdPid.DEFAULT_DEMANDED
        )

        // sanitize() preserves valid defaults and repairs duplicates, short lists, and oversized lists
        val defaults = WidgetPrefs()
        assertEquals(defaults, WidgetMetricsEngine.sanitize(defaults))

        val dirty = WidgetPrefs(
            obdGaugeSlots = listOf(ObdMetricKind.OBD_SPEED, ObdMetricKind.OBD_SPEED),
            tripObdStripSlots = listOf(
                ObdMetricKind.INTAKE_MAP,
                ObdMetricKind.TIMING_ADVANCE,
                ObdMetricKind.SHORT_FUEL_TRIM
            ),
            tripCells = emptyList(),
            quickActionSlots = listOf(
                QuickActionKind.RADIO_FM,
                QuickActionKind.RADIO_FM,
                QuickActionKind.SETTINGS
            )
        )
        val clean = WidgetMetricsEngine.sanitize(dirty)
        assertEquals(
            listOf(
                ObdMetricKind.OBD_SPEED,
                ObdMetricKind.COOLANT_TEMP,
                ObdMetricKind.BATTERY_VOLTS,
                ObdMetricKind.ENGINE_RPM
            ),
            clean.obdGaugeSlots
        )
        assertEquals(
            listOf(ObdMetricKind.INTAKE_MAP, ObdMetricKind.TIMING_ADVANCE),
            clean.tripObdStripSlots
        )
        assertEquals(WidgetPrefs.DEFAULT_TRIP_CELLS, clean.tripCells)
        assertEquals(
            listOf(
                QuickActionKind.RADIO_FM,
                QuickActionKind.SETTINGS,
                QuickActionKind.ZLINK,
                QuickActionKind.YANDEX_MAPS,
                QuickActionKind.BT_AUDIO
            ),
            clean.quickActionSlots
        )

        // assignSlot() smart-swaps duplicates, replaces new values cleanly, and clamps out-of-range indices
        val initial = ObdGaugePreset.STANDARD.slots
        assertEquals(
            listOf(
                ObdMetricKind.ENGINE_RPM,
                ObdMetricKind.BATTERY_VOLTS,
                ObdMetricKind.COOLANT_TEMP,
                ObdMetricKind.INTAKE_TEMP
            ),
            WidgetMetricsEngine.assignSlot(initial, 0, ObdMetricKind.ENGINE_RPM)
        )
        assertEquals(
            listOf(
                ObdMetricKind.COOLANT_TEMP,
                ObdMetricKind.OBD_SPEED,
                ObdMetricKind.ENGINE_RPM,
                ObdMetricKind.INTAKE_TEMP
            ),
            WidgetMetricsEngine.assignSlot(initial, 1, ObdMetricKind.OBD_SPEED)
        )
        assertEquals(initial, WidgetMetricsEngine.assignSlot(initial, 0, ObdMetricKind.COOLANT_TEMP))
        assertEquals(initial, WidgetMetricsEngine.assignSlot(initial, -1, ObdMetricKind.OBD_SPEED))
        assertEquals(initial, WidgetMetricsEngine.assignSlot(initial, 4, ObdMetricKind.OBD_SPEED))

        // encodeList / decodeList round-trip & malformed/overflowing input resilience
        val encodedDrive = WidgetMetricsEngine.encodeList(ObdGaugePreset.DRIVE.slots)
        assertEquals(
            ObdGaugePreset.DRIVE.slots,
            WidgetMetricsEngine.decodeList(
                raw = encodedDrive,
                size = WidgetPrefs.OBD_GAUGE_SLOT_COUNT,
                defaults = WidgetPrefs.DEFAULT_OBD_GAUGE_SLOTS,
                allEntries = ObdMetricKind.entries
            )
        )
        assertEquals(
            WidgetPrefs.DEFAULT_OBD_GAUGE_SLOTS,
            WidgetMetricsEngine.decodeList(
                raw = null,
                size = 4,
                defaults = WidgetPrefs.DEFAULT_OBD_GAUGE_SLOTS,
                allEntries = ObdMetricKind.entries
            )
        )
        assertEquals(
            WidgetPrefs.DEFAULT_OBD_GAUGE_SLOTS,
            WidgetMetricsEngine.decodeList(
                raw = "A".repeat(600),
                size = 4,
                defaults = WidgetPrefs.DEFAULT_OBD_GAUGE_SLOTS,
                allEntries = ObdMetricKind.entries
            )
        )
        val decodedCorrupt = WidgetMetricsEngine.decodeList(
            raw = "BAD, OBD_DIST_DTC , OBD_DIST_DTC, ???, TIMING_ADVANCE",
            size = 4,
            defaults = WidgetPrefs.DEFAULT_OBD_GAUGE_SLOTS,
            allEntries = ObdMetricKind.entries
        )
        assertEquals(
            listOf(
                ObdMetricKind.OBD_DIST_DTC,
                ObdMetricKind.TIMING_ADVANCE,
                ObdMetricKind.COOLANT_TEMP,
                ObdMetricKind.BATTERY_VOLTS
            ),
            decodedCorrupt
        )
        // >16 overflowing comma tokens must not concatenate tail into last parsed slot
        val overflowRaw = (1..20).joinToString(",") { "INVALID_$it" } + ",OBD_SPEED"
        assertEquals(
            WidgetPrefs.DEFAULT_OBD_GAUGE_SLOTS,
            WidgetMetricsEngine.decodeList(
                raw = overflowRaw,
                size = 4,
                defaults = WidgetPrefs.DEFAULT_OBD_GAUGE_SLOTS,
                allEntries = ObdMetricKind.entries
            )
        )
    }

    @Test
    fun widgetMetricsEngineComputesDemandedPidsAndResolvesDisplaySpeedFallback() {
        // Hidden customizable widgets produce zero extra probes (only baseline ENGINE_RPM for moto-hours/alternator)
        assertEquals(
            setOf(ObdPid.ENGINE_RPM),
            WidgetMetricsEngine.computeRequestedObdPids(
                visibleWidgets = setOf(WidgetType.MAP_3D, WidgetType.MEDIA, WidgetType.WEATHER),
                widgetPrefs = WidgetPrefs(
                    obdGaugeSlots = ObdGaugePreset.DRIVE.slots,
                    speedSource = SpeedSource.OBD_WITH_GPS_FALLBACK,
                    speedoSubMetric = SpeedoSubMetric.OBD_DIST_DTC
                )
            )
        )

        // Default visible OBD_GAUGES matches legacy DEFAULT_DEMANDED (ENGINE_RPM, INTAKE_TEMP, MIL_STATUS)
        assertEquals(
            ObdPid.DEFAULT_DEMANDED,
            WidgetMetricsEngine.computeRequestedObdPids(
                visibleWidgets = setOf(WidgetType.OBD_GAUGES),
                widgetPrefs = WidgetPrefs()
            )
        )

        // DRIVE preset demands speed, RPM, throttle, load + header MIL (never core COOLANT_TEMP)
        assertEquals(
            setOf(
                ObdPid.ENGINE_RPM,
                ObdPid.MIL_STATUS,
                ObdPid.VEHICLE_SPEED,
                ObdPid.THROTTLE_POS,
                ObdPid.ENGINE_LOAD
            ),
            WidgetMetricsEngine.computeRequestedObdPids(
                visibleWidgets = setOf(WidgetType.OBD_GAUGES),
                widgetPrefs = WidgetPrefs(obdGaugeSlots = ObdGaugePreset.DRIVE.slots)
            )
        )

        // MILEAGE preset has hybrid GPS/TO tiles that require zero extra OBD PIDs beyond DIST_SINCE_DTC + MIL + RPM
        assertEquals(
            setOf(ObdPid.ENGINE_RPM, ObdPid.MIL_STATUS, ObdPid.DIST_SINCE_DTC),
            WidgetMetricsEngine.computeRequestedObdPids(
                visibleWidgets = setOf(WidgetType.OBD_GAUGES),
                widgetPrefs = WidgetPrefs(obdGaugeSlots = ObdGaugePreset.MILEAGE.slots)
            )
        )

        // Speedometer with GPS + GNSS adds zero extra PIDs; OBD speed + OBD_DIST_DTC sub-metric demands both
        assertEquals(
            setOf(ObdPid.ENGINE_RPM),
            WidgetMetricsEngine.computeRequestedObdPids(
                visibleWidgets = setOf(WidgetType.SPEEDOMETER),
                widgetPrefs = WidgetPrefs()
            )
        )
        assertEquals(
            setOf(ObdPid.ENGINE_RPM, ObdPid.VEHICLE_SPEED, ObdPid.DIST_SINCE_DTC),
            WidgetMetricsEngine.computeRequestedObdPids(
                visibleWidgets = setOf(WidgetType.SPEEDOMETER),
                widgetPrefs = WidgetPrefs(
                    speedSource = SpeedSource.OBD_WITH_GPS_FALLBACK,
                    speedoSubMetric = SpeedoSubMetric.OBD_DIST_DTC
                )
            )
        )

        // TripComputer with custom OBD strip & cells unions requested PIDs cleanly
        assertEquals(
            setOf(ObdPid.ENGINE_RPM, ObdPid.INTAKE_MAP, ObdPid.VEHICLE_SPEED, ObdPid.DIST_SINCE_DTC),
            WidgetMetricsEngine.computeRequestedObdPids(
                visibleWidgets = setOf(WidgetType.TRIP_COMPUTER),
                widgetPrefs = WidgetPrefs(
                    tripObdStripSlots = listOf(ObdMetricKind.COOLANT_TEMP, ObdMetricKind.INTAKE_MAP),
                    tripCells = listOf(
                        TripCellKind.OBD_SPEED,
                        TripCellKind.OBD_DIST_DTC,
                        TripCellKind.TRIP_DISTANCE
                    )
                )
            )
        )

        // resolveDisplaySpeed: GPS mode ignores OBD even when live
        assertEquals(
            65 to false,
            WidgetMetricsEngine.resolveDisplaySpeed(
                gpsSpeedKmh = 64.6,
                obdSpeedKmh = 62,
                obdHasLive = true,
                source = SpeedSource.GPS
            )
        )
        // OBD_WITH_GPS_FALLBACK uses OBD in tunnels (GPS = 0, OBD = 78) and at standstill (OBD = 0)
        assertEquals(
            78 to true,
            WidgetMetricsEngine.resolveDisplaySpeed(
                gpsSpeedKmh = 0.0,
                obdSpeedKmh = 78,
                obdHasLive = true,
                source = SpeedSource.OBD_WITH_GPS_FALLBACK
            )
        )
        assertEquals(
            0 to true,
            WidgetMetricsEngine.resolveDisplaySpeed(
                gpsSpeedKmh = 3.2,
                obdSpeedKmh = 0,
                obdHasLive = true,
                source = SpeedSource.OBD_WITH_GPS_FALLBACK
            )
        )
        // Fallback to GPS when OBD is offline, null, or out of SAE J1979 0..255 bounds
        assertEquals(
            72 to false,
            WidgetMetricsEngine.resolveDisplaySpeed(
                gpsSpeedKmh = 72.3,
                obdSpeedKmh = 78,
                obdHasLive = false,
                source = SpeedSource.OBD_WITH_GPS_FALLBACK
            )
        )
        assertEquals(
            72 to false,
            WidgetMetricsEngine.resolveDisplaySpeed(
                gpsSpeedKmh = 72.3,
                obdSpeedKmh = null,
                obdHasLive = true,
                source = SpeedSource.OBD_WITH_GPS_FALLBACK
            )
        )
        assertEquals(
            72 to false,
            WidgetMetricsEngine.resolveDisplaySpeed(
                gpsSpeedKmh = 72.3,
                obdSpeedKmh = 300,
                obdHasLive = true,
                source = SpeedSource.OBD_WITH_GPS_FALLBACK
            )
        )
        // Non-finite / negative GPS sanitizes to 0 without throwing
        assertEquals(0 to false, WidgetMetricsEngine.resolveDisplaySpeed(Double.NaN, null, false, SpeedSource.GPS))
        assertEquals(0 to false, WidgetMetricsEngine.resolveDisplaySpeed(Double.POSITIVE_INFINITY, null, false, SpeedSource.GPS))
        assertEquals(0 to false, WidgetMetricsEngine.resolveDisplaySpeed(-12.5, null, false, SpeedSource.GPS))
    }

    private fun testPalette(isNight: Boolean = true) = buildLacettiPalette(
        isNight = isNight,
        wallpaperEnabled = true,
        accentHue = 205f,
        textTintMode = TextTintMode.DEFAULT,
        textHue = 195f
    )

    private fun liveObdBase() = ObdLiveState(
        enabled = true,
        status = ObdConnectionStatus.CONNECTED,
        coolantTempC = 85
    )

    @Test
    fun telemetryStateToTripDisplayRoundsClampsAndPreventsIntOverflow() {
        val state = TelemetryState(
            trip = TripSnapshot(
                distanceKm = 12.36,
                elapsedMs = 119_999L,
                avgSpeedKmh = 42.6,
                maxSpeedKmh = 108.4
            ),
            lifetimeGpsKm = 1_234.56,
            lifetimeEngineSec = 3_659L
        )
        val display = state.toTripDisplay()
        assertEquals(124, display.distTenths)
        assertEquals(1, display.totalMinutes)
        assertEquals(43, display.avgInt)
        assertEquals(108, display.maxInt)
        assertEquals(12_346, display.lifetimeGpsTenthsKm)
        assertEquals(60, display.lifetimeEngineMins)

        val negativeAndOverflow = TelemetryState(
            trip = TripSnapshot(
                distanceKm = -5.0,
                elapsedMs = -60_000L,
                avgSpeedKmh = -10.0,
                maxSpeedKmh = -1.0
            ),
            lifetimeGpsKm = -20.0,
            lifetimeEngineSec = Long.MAX_VALUE
        ).toTripDisplay()
        assertEquals(0, negativeAndOverflow.distTenths)
        assertEquals(0, negativeAndOverflow.totalMinutes)
        assertEquals(0, negativeAndOverflow.avgInt)
        assertEquals(0, negativeAndOverflow.maxInt)
        assertEquals(0, negativeAndOverflow.lifetimeGpsTenthsKm)
        assertEquals(Int.MAX_VALUE, negativeAndOverflow.lifetimeEngineMins)
    }

    @Test
    fun formatObdMetricDisconnectedGatingAndHybridMetricsRemainLive() {
        val palette = testPalette()
        val offline = ObdLiveState(enabled = true, status = ObdConnectionStatus.SEARCHING, coolantTempC = 90)
        val cfg = MaintenanceConfig(odometerBaseKm = 150_000.0, serviceStartOdoKm = 148_000.0)

        for (kind in ObdMetricKind.entries) {
            val fmt = formatObdMetric(kind, offline, telemetry = null, maintenanceConfig = cfg, palette = palette)
            if (kind.requiresObd) {
                assertEquals("Disconnected ${kind.name} must show dash", "—", fmt.value)
                assertEquals("—", fmt.compactValue)
                assertEquals(palette.textMuted, fmt.valueColor)
                assertFalse(fmt.hasReading)
            } else {
                assertTrue("Hybrid ${kind.name} must stay live offline", fmt.hasReading)
                assertTrue(fmt.value != "—")
            }
        }
    }

    @Test
    fun formatObdMetricUnsupportedPidsShowNaAndTag() {
        val palette = testPalette()
        val cfg = MaintenanceConfig()
        val obd = liveObdBase().copy(unsupportedPids = ObdPid.entries.toSet())
        for (kind in ObdMetricKind.entries) {
            if (kind.requiresObd && kind.requiredPid != null) {
                val fmt = formatObdMetric(kind, obd, null, cfg, palette)
                assertEquals("Unsupported ${kind.name} must show Н/Д", "Н/Д", fmt.value)
                assertEquals("Н/Д", fmt.compactValue)
                assertEquals("Нет в ЭБУ", fmt.tag)
                assertEquals(palette.textSecondary, fmt.valueColor)
                assertFalse(fmt.hasReading)
            }
        }
    }

    @Test
    fun formatObdMetricCoolantTempAllFourThermalZonesAndNull() {
        val palette = testPalette()
        val cfg = MaintenanceConfig()
        val nullCool = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, batteryVolts = 14.0)
        val fmtNull = formatObdMetric(ObdMetricKind.COOLANT_TEMP, nullCool, null, cfg, palette)
        assertEquals("—", fmtNull.value)
        assertNull(fmtNull.tag)
        assertFalse(fmtNull.hasReading)

        val cold = formatObdMetric(ObdMetricKind.COOLANT_TEMP, liveObdBase().copy(coolantTempC = 49), null, cfg, palette)
        assertEquals("49°C", cold.value)
        assertEquals("49°", cold.compactValue)
        assertEquals("Прогрев", cold.tag)
        assertEquals(palette.cold, cold.valueColor)
        assertEquals(palette.cold, cold.barColor)
        assertFalse(cold.isAlerting)

        val norm = formatObdMetric(ObdMetricKind.COOLANT_TEMP, liveObdBase().copy(coolantTempC = 85), null, cfg, palette)
        assertEquals("Норма", norm.tag)
        assertEquals(palette.textHero, norm.valueColor)
        assertEquals(palette.success, norm.barColor)

        val warm = formatObdMetric(ObdMetricKind.COOLANT_TEMP, liveObdBase().copy(coolantTempC = 98), null, cfg, palette)
        assertEquals("Горячо", warm.tag)
        assertEquals(palette.warning, warm.valueColor)
        assertEquals(palette.warning, warm.barColor)

        val over = formatObdMetric(ObdMetricKind.COOLANT_TEMP, liveObdBase().copy(coolantTempC = 105), null, cfg, palette)
        assertEquals("Перегрев!", over.tag)
        assertEquals(palette.danger, over.valueColor)
        assertTrue(over.isAlerting)
    }

    @Test
    fun formatObdMetricBatteryVoltsAccChargingAlertAndNull() {
        val palette = testPalette()
        val cfg = MaintenanceConfig()
        val fmtNull = formatObdMetric(ObdMetricKind.BATTERY_VOLTS, liveObdBase(), null, cfg, palette)
        assertEquals("—", fmtNull.value)
        assertNull(fmtNull.tag)
        assertFalse(fmtNull.hasReading)

        val acc = formatObdMetric(ObdMetricKind.BATTERY_VOLTS, liveObdBase().copy(batteryVolts = 12.5, rpm = 0), null, cfg, palette)
        assertEquals("12.5V", acc.value)
        assertEquals("ACC", acc.tag)
        assertEquals(palette.textHero, acc.valueColor)
        assertFalse(acc.isAlerting)

        val chg = formatObdMetric(ObdMetricKind.BATTERY_VOLTS, liveObdBase().copy(batteryVolts = 14.2, rpm = 800), null, cfg, palette)
        assertEquals("Заряд", chg.tag)
        assertEquals(palette.success, chg.valueColor)

        val lowAlt = formatObdMetric(ObdMetricKind.BATTERY_VOLTS, liveObdBase().copy(batteryVolts = 12.0, rpm = 900), null, cfg, palette)
        assertEquals("Тревога", lowAlt.tag)
        assertEquals(palette.danger, lowAlt.valueColor)
        assertTrue(lowAlt.isAlerting)

        val high = formatObdMetric(ObdMetricKind.BATTERY_VOLTS, liveObdBase().copy(batteryVolts = 15.5), null, cfg, palette)
        assertEquals("Тревога", high.tag)
        assertTrue(high.isAlerting)
    }

    @Test
    fun formatObdMetricEngineRpmBoundariesAndBarColor() {
        val palette = testPalette()
        val cfg = MaintenanceConfig()
        assertEquals("—", formatObdMetric(ObdMetricKind.ENGINE_RPM, liveObdBase(), null, cfg, palette).value)

        val norm = formatObdMetric(ObdMetricKind.ENGINE_RPM, liveObdBase().copy(rpm = 2500), null, cfg, palette)
        assertEquals("2500 об", norm.value)
        assertEquals("2500", norm.compactValue)
        assertEquals(palette.textHero, norm.valueColor)
        assertEquals(palette.accent, norm.barColor)

        val warn = formatObdMetric(ObdMetricKind.ENGINE_RPM, liveObdBase().copy(rpm = 4200), null, cfg, palette)
        assertEquals(palette.warning, warn.barColor)
        assertEquals(palette.textHero, warn.valueColor)

        val red = formatObdMetric(ObdMetricKind.ENGINE_RPM, liveObdBase().copy(rpm = 5500), null, cfg, palette)
        assertEquals(palette.danger, red.barColor)
        assertEquals(palette.danger, red.valueColor)
        assertTrue(red.barFraction!! in 0.8f..1.0f)
    }

    @Test
    fun formatObdMetricSpeedAndIntakeTempZones() {
        val palette = testPalette()
        val cfg = MaintenanceConfig()
        assertEquals("—", formatObdMetric(ObdMetricKind.OBD_SPEED, liveObdBase(), null, cfg, palette).value)
        val spd = formatObdMetric(ObdMetricKind.OBD_SPEED, liveObdBase().copy(speedKmh = 95), null, cfg, palette)
        assertEquals("95 км/ч", spd.value)
        assertEquals("95", spd.compactValue)
        assertTrue(spd.hasReading)
        assertEquals(95f / 180f, spd.barFraction!!, 0.001f)

        assertEquals("—", formatObdMetric(ObdMetricKind.INTAKE_TEMP, liveObdBase(), null, cfg, palette).value)
        val iatCold = formatObdMetric(ObdMetricKind.INTAKE_TEMP, liveObdBase().copy(intakeTempC = -5), null, cfg, palette)
        assertEquals("-5°C", iatCold.value)
        assertEquals(palette.cold, iatCold.valueColor)
        val iatNorm = formatObdMetric(ObdMetricKind.INTAKE_TEMP, liveObdBase().copy(intakeTempC = 25), null, cfg, palette)
        assertEquals(palette.textHero, iatNorm.valueColor)
        val iatHot = formatObdMetric(ObdMetricKind.INTAKE_TEMP, liveObdBase().copy(intakeTempC = 55), null, cfg, palette)
        assertEquals(palette.warning, iatHot.valueColor)
    }

    @Test
    fun formatObdMetricEngineLoadAndThrottlePosThresholds() {
        val palette = testPalette()
        val cfg = MaintenanceConfig()
        assertEquals("—", formatObdMetric(ObdMetricKind.ENGINE_LOAD, liveObdBase(), null, cfg, palette).value)
        val loadNorm = formatObdMetric(ObdMetricKind.ENGINE_LOAD, liveObdBase().copy(engineLoadPct = 40), null, cfg, palette)
        assertEquals("40%", loadNorm.value)
        assertEquals(palette.accent, loadNorm.barColor)
        assertEquals(palette.warning, formatObdMetric(ObdMetricKind.ENGINE_LOAD, liveObdBase().copy(engineLoadPct = 65), null, cfg, palette).barColor)
        assertEquals(palette.danger, formatObdMetric(ObdMetricKind.ENGINE_LOAD, liveObdBase().copy(engineLoadPct = 85), null, cfg, palette).barColor)

        assertEquals("—", formatObdMetric(ObdMetricKind.THROTTLE_POS, liveObdBase(), null, cfg, palette).value)
        assertEquals(palette.accentSecondary, formatObdMetric(ObdMetricKind.THROTTLE_POS, liveObdBase().copy(throttlePct = 79), null, cfg, palette).barColor)
        assertEquals(palette.warning, formatObdMetric(ObdMetricKind.THROTTLE_POS, liveObdBase().copy(throttlePct = 80), null, cfg, palette).barColor)
    }

    @Test
    fun formatObdMetricIntakeMapIdleMidAndWot() {
        val palette = testPalette()
        val cfg = MaintenanceConfig()
        assertEquals("—", formatObdMetric(ObdMetricKind.INTAKE_MAP, liveObdBase(), null, cfg, palette).value)
        val idle = formatObdMetric(ObdMetricKind.INTAKE_MAP, liveObdBase().copy(intakeMapKpa = 38), null, cfg, palette)
        assertEquals("38 кПа", idle.value)
        assertEquals("38", idle.compactValue)
        assertEquals("ХХ", idle.tag)

        val mid = formatObdMetric(ObdMetricKind.INTAKE_MAP, liveObdBase().copy(intakeMapKpa = 60), null, cfg, palette)
        assertNull(mid.tag)

        val wot = formatObdMetric(ObdMetricKind.INTAKE_MAP, liveObdBase().copy(intakeMapKpa = 90), null, cfg, palette)
        assertEquals("Полн.", wot.tag)
    }

    @Test
    fun formatObdMetricTimingAdvanceAndSignedTenthsFormatting() {
        val palette = testPalette()
        val cfg = MaintenanceConfig()
        assertEquals("—", formatObdMetric(ObdMetricKind.TIMING_ADVANCE, liveObdBase().copy(timingAdvanceDeg = Double.NaN), null, cfg, palette).value)
        assertEquals("0.0°", formatObdMetric(ObdMetricKind.TIMING_ADVANCE, liveObdBase().copy(timingAdvanceDeg = 0.04), null, cfg, palette).value)
        assertEquals("0.0°", formatObdMetric(ObdMetricKind.TIMING_ADVANCE, liveObdBase().copy(timingAdvanceDeg = -0.04), null, cfg, palette).value)
        val adv = formatObdMetric(ObdMetricKind.TIMING_ADVANCE, liveObdBase().copy(timingAdvanceDeg = 12.5), null, cfg, palette)
        assertEquals("+12.5°", adv.value)
        assertEquals(palette.textHero, adv.valueColor)
        assertEquals(palette.textHero, formatObdMetric(ObdMetricKind.TIMING_ADVANCE, liveObdBase().copy(timingAdvanceDeg = -5.0), null, cfg, palette).valueColor)
        val retarded = formatObdMetric(ObdMetricKind.TIMING_ADVANCE, liveObdBase().copy(timingAdvanceDeg = -5.5), null, cfg, palette)
        assertEquals("-5.5°", retarded.value)
        assertEquals(palette.warning, retarded.valueColor)
    }

    @Test
    fun formatObdMetricShortFuelTrimNormWarnDeviationAndZero() {
        val palette = testPalette()
        val cfg = MaintenanceConfig()
        assertEquals("—", formatObdMetric(ObdMetricKind.SHORT_FUEL_TRIM, liveObdBase().copy(shortFuelTrimPct = Double.POSITIVE_INFINITY), null, cfg, palette).value)

        val zero = formatObdMetric(ObdMetricKind.SHORT_FUEL_TRIM, liveObdBase().copy(shortFuelTrimPct = -0.02), null, cfg, palette)
        assertEquals("0.0%", zero.value)
        assertEquals("Норма", zero.tag)
        assertEquals(palette.success, zero.valueColor)

        val warn = formatObdMetric(ObdMetricKind.SHORT_FUEL_TRIM, liveObdBase().copy(shortFuelTrimPct = -8.0), null, cfg, palette)
        assertEquals("-8.0%", warn.value)
        assertEquals("Вним.", warn.tag)
        assertEquals(palette.warning, warn.valueColor)

        val high = formatObdMetric(ObdMetricKind.SHORT_FUEL_TRIM, liveObdBase().copy(shortFuelTrimPct = 15.0), null, cfg, palette)
        assertEquals("+15.0%", high.value)
        assertEquals("Откл.", high.tag)
        assertEquals(palette.danger, high.valueColor)
    }

    @Test
    fun formatObdMetricDistSinceDtcAndDtcStatusAllFourCombinations() {
        val palette = testPalette()
        val cfg = MaintenanceConfig()
        assertEquals("—", formatObdMetric(ObdMetricKind.OBD_DIST_DTC, liveObdBase(), null, cfg, palette).value)
        val dist = formatObdMetric(ObdMetricKind.OBD_DIST_DTC, liveObdBase().copy(distSinceDtcKm = 65_535), null, cfg, palette)
        assertEquals("65 535 км", dist.value)
        assertEquals("65 535", dist.compactValue)
        assertEquals("DTC", dist.tag)

        val none = formatObdMetric(ObdMetricKind.DTC_STATUS, liveObdBase(), null, cfg, palette)
        assertEquals("—", none.value)
        assertEquals("—", none.compactValue)
        assertNull(none.tag)
        assertFalse(none.hasReading)

        val clean = formatObdMetric(ObdMetricKind.DTC_STATUS, liveObdBase().copy(milOn = false, dtcCount = 0), null, cfg, palette)
        assertEquals("OK (0)", clean.value)
        assertEquals("OK", clean.compactValue)
        assertEquals("Чисто", clean.tag)
        assertEquals(palette.success, clean.valueColor)
        assertFalse(clean.isAlerting)

        val milNoCount = formatObdMetric(ObdMetricKind.DTC_STATUS, liveObdBase().copy(milOn = true, dtcCount = 0), null, cfg, palette)
        assertEquals("CHECK", milNoCount.value)
        assertEquals("CHECK", milNoCount.compactValue)
        assertEquals("Ошибки", milNoCount.tag)
        assertTrue(milNoCount.isAlerting)

        val milWithCount = formatObdMetric(ObdMetricKind.DTC_STATUS, liveObdBase().copy(milOn = true, dtcCount = 9), null, cfg, palette)
        assertEquals("CHECK: 9", milWithCount.value)
        assertEquals("CHK:9", milWithCount.compactValue)
        assertEquals(palette.danger, milWithCount.valueColor)
        assertTrue(milWithCount.isAlerting)
    }

    @Test
    fun formatObdMetricHybridGpsOdometerOilRemainingAndTripDistance() {
        val palette = testPalette()
        val offline = ObdLiveState()
        val tele = TelemetryState(trip = TripSnapshot(distanceKm = 12.36), lifetimeGpsKm = 75.0)

        val odoCfg = MaintenanceConfig(odometerBaseKm = 157_900.0, serviceStartOdoKm = 155_000.0, serviceIntervalKm = 7_500)
        val odo = formatObdMetric(ObdMetricKind.GPS_ODOMETER, offline, tele, odoCfg, palette)
        assertEquals("157 975 км", odo.value)
        assertEquals("157 975", odo.compactValue)
        assertEquals("GPS", odo.tag)

        val oilOk = formatObdMetric(ObdMetricKind.OIL_REMAINING, offline, tele, odoCfg, palette)
        assertEquals("4 525 км", oilOk.value)
        assertEquals("Масло", oilOk.tag)
        assertFalse(oilOk.isAlerting)

        val oilWarn = formatObdMetric(
            ObdMetricKind.OIL_REMAINING, offline, tele,
            MaintenanceConfig(odometerBaseKm = 157_900.0, serviceStartOdoKm = 150_800.0, serviceIntervalKm = 7_500),
            palette
        )
        assertEquals("Скоро", oilWarn.tag)
        assertEquals(palette.warning, oilWarn.valueColor)

        val oilOver = formatObdMetric(
            ObdMetricKind.OIL_REMAINING, offline, tele,
            MaintenanceConfig(odometerBaseKm = 157_900.0, serviceStartOdoKm = 150_000.0, serviceIntervalKm = 7_500),
            palette
        )
        assertEquals("ТО!", oilOver.value)
        assertEquals("ТО!", oilOver.compactValue)
        assertEquals("Проср.", oilOver.tag)
        assertTrue(oilOver.isAlerting)

        val trip = formatObdMetric(ObdMetricKind.TRIP_DISTANCE, offline, tele, odoCfg, palette)
        assertEquals("12.4 км", trip.value)
        assertEquals("12.4", trip.compactValue)
        assertEquals("GPS", trip.tag)
    }

    @Test
    fun formatTripCellNonObdCellsCoverDistanceTimeSpeedOdoOilMoto() {
        val palette = testPalette()
        val display = TripDisplay(
            distTenths = 124,
            totalMinutes = 65,
            avgInt = 45,
            maxInt = 108,
            lifetimeGpsTenthsKm = 750,
            lifetimeEngineMins = 185
        )
        val cfg = MaintenanceConfig(odometerBaseKm = 157_900.0, serviceStartOdoKm = 155_000.0, serviceIntervalKm = 7_500)

        val dist = formatTripCell(TripCellKind.TRIP_DISTANCE, display, cfg, null, palette, ultraNarrow = false)
        assertEquals("12.4 км", dist.value)
        assertEquals("12.4", dist.compactValue)

        assertEquals("01:05", formatTripCell(TripCellKind.TRIP_TIME, display, cfg, null, palette, false).value)
        assertEquals("00:09", formatTripCell(TripCellKind.TRIP_TIME, display.copy(totalMinutes = 9), cfg, null, palette, false).value)

        val spdNorm = formatTripCell(TripCellKind.AVG_MAX_SPEED, display, cfg, null, palette, ultraNarrow = false)
        assertEquals("45/108", spdNorm.value)
        val spdNarrow = formatTripCell(TripCellKind.AVG_MAX_SPEED, display, cfg, null, palette, ultraNarrow = true)
        assertEquals("45/108 км/ч", spdNarrow.value)
        assertEquals("45/108", spdNarrow.compactValue)

        val odo = formatTripCell(TripCellKind.ODOMETER, display, cfg, null, palette, false)
        assertEquals("157 975 км", odo.value)
        assertEquals("157 975", odo.compactValue)

        val oilOk = formatTripCell(TripCellKind.OIL_REMAINING, display, cfg, null, palette, false)
        assertEquals("4 525 км", oilOk.value)
        val oilOver = formatTripCell(
            TripCellKind.OIL_REMAINING, display,
            MaintenanceConfig(odometerBaseKm = 157_900.0, serviceStartOdoKm = 150_000.0, serviceIntervalKm = 7_500),
            null, palette, false
        )
        assertEquals("ТО!", oilOver.value)
        assertEquals(palette.danger, oilOver.valueColor)

        assertEquals("3 ч", formatTripCell(TripCellKind.MOTO_HOURS, display, cfg, null, palette, false).value)
    }

    @Test
    fun formatTripCellObdCellsHandleLiveDisconnectedAndUnsupported() {
        val palette = testPalette()
        val display = TripDisplay(0, 0, 0, 0, 0, 0)
        val cfg = MaintenanceConfig()
        val live = ObdLiveState(
            enabled = true,
            status = ObdConnectionStatus.CONNECTED,
            coolantTempC = 92,
            batteryVolts = 14.1,
            rpm = 2100,
            speedKmh = 78,
            distSinceDtcKm = 12_345
        )
        assertEquals("92°C", formatTripCell(TripCellKind.COOLANT_TEMP, display, cfg, live, palette, false).value)
        assertEquals(palette.success, formatTripCell(TripCellKind.BATTERY_VOLTS, display, cfg, live, palette, false).valueColor)
        assertEquals(palette.danger, formatTripCell(TripCellKind.BATTERY_VOLTS, display, cfg, live.copy(batteryVolts = 11.4), palette, false).valueColor)
        assertEquals("2100 об", formatTripCell(TripCellKind.ENGINE_RPM, display, cfg, live, palette, false).value)
        assertEquals("78 км/ч", formatTripCell(TripCellKind.OBD_SPEED, display, cfg, live, palette, false).value)
        assertEquals("12 345 км", formatTripCell(TripCellKind.OBD_DIST_DTC, display, cfg, live, palette, false).value)

        // Disconnected returns dash for all OBD cells
        for (kind in TripCellKind.entries.filter { it.requiresObd }) {
            assertEquals("—", formatTripCell(kind, display, cfg, ObdLiveState(), palette, false).value)
        }

        // Unsupported PIDs return Н/Д
        val unsup = live.copy(unsupportedPids = setOf(ObdPid.ENGINE_RPM, ObdPid.VEHICLE_SPEED, ObdPid.DIST_SINCE_DTC))
        assertEquals("Н/Д", formatTripCell(TripCellKind.ENGINE_RPM, display, cfg, unsup, palette, false).value)
        assertEquals("Н/Д", formatTripCell(TripCellKind.OBD_SPEED, display, cfg, unsup, palette, false).value)
        assertEquals("Н/Д", formatTripCell(TripCellKind.OBD_DIST_DTC, display, cfg, unsup, palette, false).value)
    }

    @Test
    fun tripCardTierFromDpAllWidthHeightBreakpointsAndObdBuckets() {
        val tiny = TripCardTier.fromDp(wDp = 154.9f, hDp = 94.9f)
        assertTrue(tiny.compact)
        assertTrue(tiny.veryCompact)
        assertFalse(tiny.canShowObdStrip)
        assertFalse(tiny.largeObdStrip)
        assertFalse(tiny.showModePills)
        assertTrue(tiny.ultraNarrow)
        assertEquals(0, tiny.obdWidthBucket)

        val mid1 = TripCardTier.fromDp(wDp = 155f, hDp = 118f)
        assertEquals(1, mid1.obdWidthBucket)
        assertTrue(mid1.canShowObdStrip)
        assertFalse(mid1.showModePills)

        val pillEdge = TripCardTier.fromDp(wDp = 214.9f, hDp = 118f)
        assertEquals(1, pillEdge.obdWidthBucket)
        assertTrue(pillEdge.showModePills)
        assertTrue(pillEdge.ultraNarrow)

        val mid2 = TripCardTier.fromDp(wDp = 215f, hDp = 136f)
        assertEquals(2, mid2.obdWidthBucket)
        assertFalse(mid2.ultraNarrow)
        assertTrue(mid2.narrowTitle)
        assertFalse(mid2.largeObdStrip)

        val wide = TripCardTier.fromDp(wDp = 265f, hDp = 136f)
        assertEquals(3, wide.obdWidthBucket)
        assertTrue(wide.largeObdStrip)
        assertFalse(wide.compact)
        assertFalse(wide.narrowTitle)
        assertFalse(wide.narrowOdo)
        assertFalse(wide.narrowAlertStrip)
        assertFalse(wide.narrowHeaderWithLiveObd)
    }

    @Test
    fun resolveEditBarLayoutExactZeroAndFloatBoundaries() {
        assertEquals(EditBarLayout.SPLIT_TOP_BOTTOM, resolveEditBarLayout(0f, 0f))
        assertEquals(EditBarLayout.SPLIT_TOP_BOTTOM, resolveEditBarLayout(131.9f, 67.9f))
        assertEquals(EditBarLayout.ULTRA_SLIM, resolveEditBarLayout(132.0f, 67.9f))
        assertEquals(EditBarLayout.SPLIT_TOP_BOTTOM, resolveEditBarLayout(132.0f, 68.0f))
        assertEquals(EditBarLayout.SPLIT_TOP_BOTTOM, resolveEditBarLayout(141.9f, 68.0f))
        assertEquals(EditBarLayout.COMPACT_HEADER, resolveEditBarLayout(142.0f, 68.0f))
        assertEquals(EditBarLayout.COMPACT_HEADER, resolveEditBarLayout(217.9f, 68.0f))
        assertEquals(EditBarLayout.HEADER_WITH_TITLE, resolveEditBarLayout(218.0f, 68.0f))
    }

    @Test
    fun teyesCockpitPartitionAndColumnWeightsCoverZeroToTenAndLeftZero() {
        assertEquals(0f to 1f, resolveTeyesColumnWeights(leftCount = 0, rightCount = 2))
        assertEquals(0f to 1f, resolveTeyesColumnWeights(leftCount = -1, rightCount = 4))
        assertEquals(1f to 0f, resolveTeyesColumnWeights(leftCount = 3, rightCount = 0))

        val base = WidgetLayoutEngine.defaultSlotsFor(LauncherSkin.TEYES_COCKPIT)
        val expectedSplits = mapOf(
            0 to (0 to 0),
            1 to (1 to 0),
            2 to (1 to 1),
            3 to (1 to 2),
            4 to (2 to 2),
            5 to (3 to 2),
            6 to (3 to 3),
            7 to (3 to 4),
            8 to (3 to 5),
            9 to (3 to 6),
            10 to (3 to 7)
        )
        for ((count, expected) in expectedSplits) {
            val (left, right) = partitionTeyesColumns(base.take(count))
            assertEquals("Count $count split mismatch", expected, left.size to right.size)
        }
    }

    @Test
    fun formatWeatherDetailLineCoversAllThreeModesCompactAndNullOptionals() {
        val full = WeatherInfo(
            tempC = -2, feelsLikeC = -6, minC = -8, maxC = 1, windKmh = 14,
            wmoCode = 3, conditionRu = "Пасмурно", iconSymbol = "☁",
            updatedAtMs = 1_000L, humidityPercent = 78, pressureMmHg = 756
        )
        assertEquals("-8°..1° • Ветер 14 км/ч", formatWeatherDetailLine(full, WeatherDetailMode.RANGE_AND_WIND, false))
        assertEquals("-8°..1° • 14 км/ч", formatWeatherDetailLine(full, WeatherDetailMode.RANGE_AND_WIND, true))

        assertEquals("Ощущ. -6° • Влажн. 78%", formatWeatherDetailLine(full, WeatherDetailMode.FEELS_AND_HUMIDITY, false))
        assertEquals("Ощущ. -6° • 78%", formatWeatherDetailLine(full, WeatherDetailMode.FEELS_AND_HUMIDITY, true))
        val warmNoHum = full.copy(feelsLikeC = 5, humidityPercent = null)
        assertEquals("Ощущ. +5° • Ветер 14 км/ч", formatWeatherDetailLine(warmNoHum, WeatherDetailMode.FEELS_AND_HUMIDITY, false))
        assertEquals("Ощущ. +5° • 14 км/ч", formatWeatherDetailLine(warmNoHum, WeatherDetailMode.FEELS_AND_HUMIDITY, true))

        assertEquals("756 мм • Ветер 14 км/ч", formatWeatherDetailLine(full, WeatherDetailMode.PRESSURE_AND_WIND, false))
        assertEquals("756 мм • 14 км/ч", formatWeatherDetailLine(full, WeatherDetailMode.PRESSURE_AND_WIND, true))
        val noPress = full.copy(pressureMmHg = null)
        assertEquals("-8°..1° • Ветер 14 км/ч", formatWeatherDetailLine(noPress, WeatherDetailMode.PRESSURE_AND_WIND, false))
        assertEquals("-8°..1° • 14 км/ч", formatWeatherDetailLine(noPress, WeatherDetailMode.PRESSURE_AND_WIND, true))
    }

    @Test
    fun resolveSpeedoSubMetricCoversAllSevenMetricsAndStates() {
        val palette = testPalette()
        val cfg = MaintenanceConfig(odometerBaseKm = 150_000.0, serviceStartOdoKm = 148_000.0, serviceIntervalKm = 7_500)
        val disp = SpeedoDisplay(
            gpsSpeedInt = 60, compass = "С", satellitesVisible = 12, satellitesUsed = 9,
            hasFix = true, tripDistTenths = 124, tripMins = 65, lifetimeGpsTenthsKm = 0, lifetimeEngineMins = 0
        )
        val obdLive = SpeedoObdSlice(hasLive = true, coolantTempC = 88, batteryTenths = 141, rpm = 2300, distSinceDtcKm = 12_345)

        assertEquals("GNSS 9/12" to palette.success, resolveSpeedoSubMetric(SpeedoSubMetric.GNSS_STATUS, disp, obdLive, cfg, false, palette))
        assertEquals("GPS OK" to palette.success, resolveSpeedoSubMetric(SpeedoSubMetric.GNSS_STATUS, disp.copy(satellitesVisible = 0), obdLive, cfg, false, palette))
        assertEquals("Поиск GPS" to palette.warning, resolveSpeedoSubMetric(SpeedoSubMetric.GNSS_STATUS, disp.copy(satellitesVisible = 0, hasFix = false), obdLive, cfg, false, palette))

        assertEquals("88° • 14.1V" to palette.accentText, resolveSpeedoSubMetric(SpeedoSubMetric.COOLANT_BATTERY, disp, obdLive, cfg, false, palette))
        assertEquals("ОЖ 88°C" to palette.accentText, resolveSpeedoSubMetric(SpeedoSubMetric.COOLANT_BATTERY, disp, obdLive.copy(batteryTenths = null), cfg, false, palette))
        assertEquals("АКБ 14.1V" to palette.accentText, resolveSpeedoSubMetric(SpeedoSubMetric.COOLANT_BATTERY, disp, obdLive.copy(coolantTempC = null), cfg, false, palette))
        assertEquals("OBD —" to palette.textSecondary, resolveSpeedoSubMetric(SpeedoSubMetric.COOLANT_BATTERY, disp, SpeedoObdSlice(), cfg, false, palette))
        assertEquals(palette.danger, resolveSpeedoSubMetric(SpeedoSubMetric.COOLANT_BATTERY, disp, obdLive.copy(isCoolantAlerting = true), cfg, false, palette).second)

        assertEquals("2300 об" to palette.accentText, resolveSpeedoSubMetric(SpeedoSubMetric.ENGINE_RPM, disp, obdLive, cfg, false, palette))
        assertEquals("OBD —" to palette.textSecondary, resolveSpeedoSubMetric(SpeedoSubMetric.ENGINE_RPM, disp, SpeedoObdSlice(), cfg, false, palette))

        assertEquals("Путь 12.4 км" to palette.accentText, resolveSpeedoSubMetric(SpeedoSubMetric.TRIP_DISTANCE, disp, obdLive, cfg, false, palette))
        assertEquals("12.4 км" to palette.accentText, resolveSpeedoSubMetric(SpeedoSubMetric.TRIP_DISTANCE, disp, obdLive, cfg, true, palette))

        assertEquals("ТО 5 500 км" to palette.success, resolveSpeedoSubMetric(SpeedoSubMetric.OIL_REMAINING, disp, obdLive, cfg, false, palette))
        assertEquals("ТО 5 500" to palette.success, resolveSpeedoSubMetric(SpeedoSubMetric.OIL_REMAINING, disp, obdLive, cfg, true, palette))
        val overdueCfg = MaintenanceConfig(odometerBaseKm = 160_000.0, serviceStartOdoKm = 150_000.0, serviceIntervalKm = 7_500)
        assertEquals("ТО!" to palette.danger, resolveSpeedoSubMetric(SpeedoSubMetric.OIL_REMAINING, disp, obdLive, overdueCfg, false, palette))

        assertEquals("В пути 01:05" to palette.accentText, resolveSpeedoSubMetric(SpeedoSubMetric.TRIP_TIME, disp, obdLive, cfg, false, palette))
        assertEquals("01:05" to palette.accentText, resolveSpeedoSubMetric(SpeedoSubMetric.TRIP_TIME, disp, obdLive, cfg, true, palette))

        assertEquals("OBD 12 345 км" to palette.accentText, resolveSpeedoSubMetric(SpeedoSubMetric.OBD_DIST_DTC, disp, obdLive, cfg, false, palette))
        assertEquals("OBD Н/Д" to palette.textSecondary, resolveSpeedoSubMetric(SpeedoSubMetric.OBD_DIST_DTC, disp, obdLive.copy(distUnsupported = true), cfg, false, palette))
        assertEquals("OBD —" to palette.textSecondary, resolveSpeedoSubMetric(SpeedoSubMetric.OBD_DIST_DTC, disp, SpeedoObdSlice(), cfg, false, palette))
    }

    @Test
    fun widgetLayoutEngineSetVisibleAndDecodeFallbackEdges() {
        val base = WidgetLayoutEngine.defaultSlotsFor(LauncherSkin.AMBIENT_HORIZON)
        val shown = WidgetLayoutEngine.setVisible(base, WidgetType.RADIO, true)
        assertTrue(shown.first { it.type == WidgetType.RADIO }.visible)
        assertEquals(shown, WidgetLayoutEngine.setVisible(shown, WidgetType.RADIO, true))
        val hidden = WidgetLayoutEngine.setVisible(shown, WidgetType.RADIO, false)
        assertFalse(hidden.first { it.type == WidgetType.RADIO }.visible)

        assertEquals(base, WidgetLayoutEngine.decode(null, LauncherSkin.AMBIENT_HORIZON))
        assertEquals(base, WidgetLayoutEngine.decode("   ", LauncherSkin.AMBIENT_HORIZON))
        assertEquals(base, WidgetLayoutEngine.decode("UNKNOWN:1:L;BOGUS", LauncherSkin.AMBIENT_HORIZON))

        val badSize = WidgetLayoutEngine.decode("MAP_3D:1:GIGANTIC", LauncherSkin.AMBIENT_HORIZON)
        assertEquals(WidgetSize.M, badSize.first { it.type == WidgetType.MAP_3D }.size)
    }

    @Test
    fun widgetLayoutEngineMoveSlotAndMoveWithinGroupEdgeCases() {
        val base = WidgetLayoutEngine.defaultSlotsFor(LauncherSkin.AMBIENT_HORIZON)
        val shifted = WidgetLayoutEngine.moveSlot(base, WidgetType.MAP_3D, +3)
        assertEquals(WidgetType.MAP_3D, shifted[3].type)
        val shiftedBack = WidgetLayoutEngine.moveSlot(shifted, WidgetType.MAP_3D, -3)
        assertEquals(WidgetType.MAP_3D, shiftedBack[0].type)

        val subset = base.filter { it.type != WidgetType.RADIO }
        assertEquals(subset, WidgetLayoutEngine.moveSlot(subset, WidgetType.RADIO, +1))

        val group = listOf(WidgetType.MAP_3D, WidgetType.MEDIA)
        assertEquals(base, WidgetLayoutEngine.moveWithinGroup(base, WidgetType.MAP_3D, group, delta = 0))
        assertEquals(base, WidgetLayoutEngine.moveWithinGroup(base, WidgetType.MAP_3D, listOf(WidgetType.MAP_3D), +1))
        assertEquals(base, WidgetLayoutEngine.moveWithinGroup(base, WidgetType.RADIO, group, +1))
    }

    @Test
    fun widgetSizeNextCycleAndWeightsAreStrict() {
        assertEquals(WidgetSize.M, WidgetSize.S.next())
        assertEquals(WidgetSize.L, WidgetSize.M.next())
        assertEquals(WidgetSize.S, WidgetSize.L.next())
        assertTrue(WidgetSize.S.weight < WidgetSize.M.weight)
        assertTrue(WidgetSize.M.weight < WidgetSize.L.weight)
    }

    @Test
    fun widgetMetricsEngineDecodeListSizeZeroBlankLength512Vs513AndAllEntriesFallback() {
        assertEquals(emptyList<ObdMetricKind>(), WidgetMetricsEngine.decodeList("COOLANT_TEMP", 0, WidgetPrefs.DEFAULT_OBD_GAUGE_SLOTS, ObdMetricKind.entries))
        assertEquals(emptyList<ObdMetricKind>(), WidgetMetricsEngine.decodeList("COOLANT_TEMP", -2, WidgetPrefs.DEFAULT_OBD_GAUGE_SLOTS, ObdMetricKind.entries))
        assertEquals(WidgetPrefs.DEFAULT_OBD_GAUGE_SLOTS, WidgetMetricsEngine.decodeList("   ", 4, WidgetPrefs.DEFAULT_OBD_GAUGE_SLOTS, ObdMetricKind.entries))

        val valid512 = "OBD_SPEED," + " ".repeat(512 - "OBD_SPEED,".length)
        assertEquals(512, valid512.length)
        val parsed512 = WidgetMetricsEngine.decodeList(valid512, 4, WidgetPrefs.DEFAULT_OBD_GAUGE_SLOTS, ObdMetricKind.entries)
        assertEquals(ObdMetricKind.OBD_SPEED, parsed512.first())

        val invalid513 = valid512 + " "
        assertEquals(513, invalid513.length)
        assertEquals(
            WidgetPrefs.DEFAULT_OBD_GAUGE_SLOTS,
            WidgetMetricsEngine.decodeList(invalid513, 4, WidgetPrefs.DEFAULT_OBD_GAUGE_SLOTS, ObdMetricKind.entries)
        )

        // When both parsed & defaults are shorter than requested size, remaining slots fill from allEntries
        val filled = WidgetMetricsEngine.decodeList(
            raw = "TIMING_ADVANCE",
            size = 4,
            defaults = listOf(ObdMetricKind.SHORT_FUEL_TRIM),
            allEntries = ObdMetricKind.entries
        )
        assertEquals(4, filled.size)
        assertEquals(4, filled.toSet().size)
        assertEquals(ObdMetricKind.TIMING_ADVANCE, filled[0])
        assertEquals(ObdMetricKind.SHORT_FUEL_TRIM, filled[1])
    }

    @Test
    fun widgetMetricsEngineComputeRequestedObdPidsMultiWidgetUnionStripsCoolant() {
        val pids = WidgetMetricsEngine.computeRequestedObdPids(
            visibleWidgets = setOf(WidgetType.OBD_GAUGES, WidgetType.TRIP_COMPUTER, WidgetType.SPEEDOMETER),
            widgetPrefs = WidgetPrefs(
                obdGaugeSlots = listOf(
                    ObdMetricKind.COOLANT_TEMP,
                    ObdMetricKind.INTAKE_MAP,
                    ObdMetricKind.TIMING_ADVANCE,
                    ObdMetricKind.SHORT_FUEL_TRIM
                ),
                tripObdStripSlots = listOf(ObdMetricKind.COOLANT_TEMP, ObdMetricKind.THROTTLE_POS),
                tripCells = listOf(TripCellKind.COOLANT_TEMP, TripCellKind.OBD_DIST_DTC, TripCellKind.TRIP_DISTANCE),
                speedSource = SpeedSource.OBD_WITH_GPS_FALLBACK,
                speedoSubMetric = SpeedoSubMetric.COOLANT_BATTERY
            )
        )
        assertFalse("Core COOLANT_TEMP heartbeat must be stripped from demanded optional PIDs", ObdPid.COOLANT_TEMP in pids)
        assertEquals(
            setOf(
                ObdPid.ENGINE_RPM,
                ObdPid.MIL_STATUS,
                ObdPid.INTAKE_MAP,
                ObdPid.TIMING_ADVANCE,
                ObdPid.SHORT_FUEL_TRIM,
                ObdPid.THROTTLE_POS,
                ObdPid.DIST_SINCE_DTC,
                ObdPid.VEHICLE_SPEED
            ),
            pids
        )
    }

    @Test
    fun widgetMetricsEngineResolveDisplaySpeedExactBoundsAndClamping() {
        assertEquals(50 to false, WidgetMetricsEngine.resolveDisplaySpeed(50.0, obdSpeedKmh = -1, obdHasLive = true, source = SpeedSource.OBD_WITH_GPS_FALLBACK))
        assertEquals(255 to true, WidgetMetricsEngine.resolveDisplaySpeed(50.0, obdSpeedKmh = 255, obdHasLive = true, source = SpeedSource.OBD_WITH_GPS_FALLBACK))
        assertEquals(50 to false, WidgetMetricsEngine.resolveDisplaySpeed(50.0, obdSpeedKmh = 256, obdHasLive = true, source = SpeedSource.OBD_WITH_GPS_FALLBACK))
        assertEquals(300 to false, WidgetMetricsEngine.resolveDisplaySpeed(350.0, obdSpeedKmh = null, obdHasLive = false, source = SpeedSource.GPS))
        assertNotNull(WidgetMetricsEngine.resolveDisplaySpeed(299.6, obdSpeedKmh = null, obdHasLive = false, source = SpeedSource.GPS))
        assertEquals(300 to false, WidgetMetricsEngine.resolveDisplaySpeed(299.6, obdSpeedKmh = null, obdHasLive = false, source = SpeedSource.GPS))
    }

    @Test
    fun isOfflineIceCacheFreshHandlesSameMinuteFetchExact360BoundaryAndClockSkew() {
        val baseMin = 30_000_000L
        val baseMs = baseMin * 60_000L
        // Same-minute fetch with +59.999s ms offset must stay fresh (no negative-ms truncation false negative)
        assertTrue(isOfflineIceCacheFresh(minuteEpoch = baseMin, updatedAtMs = baseMs + 59_999L))
        // Exact 360-minute (6h) boundary is fresh; 361 minutes is stale
        assertTrue(isOfflineIceCacheFresh(minuteEpoch = baseMin + 360L, updatedAtMs = baseMs))
        assertFalse(isOfflineIceCacheFresh(minuteEpoch = baseMin + 361L, updatedAtMs = baseMs))
        // Future clock skew or invalid <= 0 timestamp is rejected
        assertFalse(isOfflineIceCacheFresh(minuteEpoch = baseMin - 1L, updatedAtMs = baseMs))
        assertFalse(isOfflineIceCacheFresh(minuteEpoch = baseMin, updatedAtMs = 0L))
    }
}
