package tools.hulauncher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.DriverAssistRules
import tools.hulauncher.domain.LauncherSkin
import tools.hulauncher.domain.ObdGaugePreset
import tools.hulauncher.domain.ObdMetricKind
import tools.hulauncher.domain.ObdPid
import tools.hulauncher.domain.QuickActionKind
import tools.hulauncher.domain.SpeedSource
import tools.hulauncher.domain.SpeedoSubMetric
import tools.hulauncher.domain.TripCellKind
import tools.hulauncher.domain.WeatherDetailMode
import tools.hulauncher.domain.WidgetLayoutEngine
import tools.hulauncher.domain.WidgetMetricsEngine
import tools.hulauncher.domain.WidgetPrefs
import tools.hulauncher.domain.WidgetSize
import tools.hulauncher.domain.WidgetType
import tools.hulauncher.ui.components.EditBarLayout
import tools.hulauncher.ui.components.resolveEditBarLayout
import tools.hulauncher.ui.screens.partitionTeyesColumns
import tools.hulauncher.ui.screens.resolveTeyesColumnWeights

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
}
