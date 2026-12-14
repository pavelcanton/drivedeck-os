package tools.hulauncher.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.LauncherSkin
import tools.hulauncher.domain.ObdGaugePreset
import tools.hulauncher.domain.ObdMetricKind
import tools.hulauncher.domain.ObdPid
import tools.hulauncher.domain.QuickActionKind
import tools.hulauncher.domain.SpeedSource
import tools.hulauncher.domain.SpeedoSubMetric
import tools.hulauncher.domain.TripCellKind
import tools.hulauncher.domain.WidgetLayoutEngine
import tools.hulauncher.domain.WidgetMetricsEngine
import tools.hulauncher.domain.WidgetPrefs
import tools.hulauncher.domain.WidgetSize
import tools.hulauncher.domain.WidgetSlotConfig
import tools.hulauncher.domain.WidgetType

class WidgetConfigAndMetricsInteractionsTest {

    // =========================================================================
    // Group 1: WidgetLayoutEngine structure (5 tests)
    // =========================================================================

    @Test
    fun defaultSlotsForAllSkinsContainUniqueBijectionAndExpectedDefaults() {
        val allTypes = WidgetType.entries.toSet()
        assertEquals(10, allTypes.size)
        assertTrue(WidgetSize.S.weight < WidgetSize.M.weight && WidgetSize.M.weight < WidgetSize.L.weight)

        for (skin in LauncherSkin.entries) {
            val defaults = WidgetLayoutEngine.defaultSlotsFor(skin)
            assertEquals("Skin $skin must expose all 10 widget types", 10, defaults.size)
            assertEquals("Skin $skin must contain unique bijection", allTypes, defaults.map { it.type }.toSet())
            assertFalse("OBD_GAUGES defaults hidden on $skin", defaults.first { it.type == WidgetType.OBD_GAUGES }.visible)
            assertTrue("MAP_3D defaults visible on $skin", defaults.first { it.type == WidgetType.MAP_3D }.visible)
        }

        val ambientVisible = WidgetLayoutEngine.defaultSlotsFor(LauncherSkin.AMBIENT_HORIZON).filter { it.visible }.map { it.type }
        assertEquals(listOf(WidgetType.MAP_3D, WidgetType.MEDIA, WidgetType.WEATHER, WidgetType.SPEEDOMETER), ambientVisible)

        val teyesVisible = WidgetLayoutEngine.defaultSlotsFor(LauncherSkin.TEYES_COCKPIT).filter { it.visible }.map { it.type }
        assertEquals(listOf(WidgetType.MEDIA, WidgetType.PINNED_APPS, WidgetType.WEATHER, WidgetType.MAP_3D, WidgetType.RADIO), teyesVisible)

        val nightVisible = WidgetLayoutEngine.defaultSlotsFor(LauncherSkin.NIGHT_DRIVE).filter { it.visible }.map { it.type }
        assertEquals(
            listOf(WidgetType.MAP_3D, WidgetType.RADIO, WidgetType.QUICK_ACTIONS, WidgetType.MEDIA, WidgetType.TRIP_COMPUTER, WidgetType.WEATHER),
            nightVisible
        )
    }

    @Test
    fun widgetSizeNextAndCycleSizeExactCyclicGroupOrder3() {
        assertEquals(WidgetSize.M, WidgetSize.S.next())
        assertEquals(WidgetSize.L, WidgetSize.M.next())
        assertEquals(WidgetSize.S, WidgetSize.L.next())

        val base = WidgetLayoutEngine.defaultSlotsFor(LauncherSkin.AMBIENT_HORIZON)
        val initialSize = base.first { it.type == WidgetType.MEDIA }.size
        val c1 = WidgetLayoutEngine.cycleSize(base, WidgetType.MEDIA)
        val c2 = WidgetLayoutEngine.cycleSize(c1, WidgetType.MEDIA)
        val c3 = WidgetLayoutEngine.cycleSize(c2, WidgetType.MEDIA)

        assertEquals(initialSize.next(), c1.first { it.type == WidgetType.MEDIA }.size)
        assertEquals(initialSize.next().next(), c2.first { it.type == WidgetType.MEDIA }.size)
        assertEquals(base, c3)
        // Untargeted slots unchanged
        assertEquals(
            base.filter { it.type != WidgetType.MEDIA },
            c1.filter { it.type != WidgetType.MEDIA }
        )
    }

    @Test
    fun structureOpsResilientToEmptyListAndMissingWidgetType() {
        val empty = emptyList<WidgetSlotConfig>()
        assertEquals(empty, WidgetLayoutEngine.toggleVisibility(empty, WidgetType.MAP_3D))
        assertEquals(empty, WidgetLayoutEngine.setVisible(empty, WidgetType.MAP_3D, true))
        assertEquals(empty, WidgetLayoutEngine.cycleSize(empty, WidgetType.MAP_3D))

        val partial = listOf(WidgetSlotConfig(WidgetType.MAP_3D, visible = true, size = WidgetSize.L))
        assertEquals(partial, WidgetLayoutEngine.toggleVisibility(partial, WidgetType.RADIO))
        assertEquals(partial, WidgetLayoutEngine.setVisible(partial, WidgetType.RADIO, false))
        assertEquals(partial, WidgetLayoutEngine.cycleSize(partial, WidgetType.RADIO))
    }

    @Test
    fun toggleVisibilitySetVisibleAndCycleSizeMultiStepSequence() {
        var slots = WidgetLayoutEngine.defaultSlotsFor(LauncherSkin.NIGHT_DRIVE)
        assertFalse(slots.first { it.type == WidgetType.OBD_GAUGES }.visible)

        slots = WidgetLayoutEngine.setVisible(slots, WidgetType.OBD_GAUGES, true)
        assertTrue(slots.first { it.type == WidgetType.OBD_GAUGES }.visible)

        slots = WidgetLayoutEngine.cycleSize(slots, WidgetType.OBD_GAUGES)
        assertEquals(WidgetSize.L, slots.first { it.type == WidgetType.OBD_GAUGES }.size)

        slots = WidgetLayoutEngine.toggleVisibility(slots, WidgetType.MAP_3D)
        assertFalse(slots.first { it.type == WidgetType.MAP_3D }.visible)

        // Setting already-false visible=false is idempotent
        val afterIdem = WidgetLayoutEngine.setVisible(slots, WidgetType.MAP_3D, false)
        assertEquals(slots, afterIdem)

        slots = WidgetLayoutEngine.toggleVisibility(afterIdem, WidgetType.MAP_3D)
        assertTrue(slots.first { it.type == WidgetType.MAP_3D }.visible)
    }

    @Test
    fun structureOpsPreserveInputImmutabilityAndInvolution() {
        for (skin in LauncherSkin.entries) {
            val original = WidgetLayoutEngine.defaultSlotsFor(skin)
            val snapshot = original.toList()
            for (type in WidgetType.entries) {
                val toggled = WidgetLayoutEngine.toggleVisibility(original, type)
                assertEquals("toggleVisibility must be an involution", original, WidgetLayoutEngine.toggleVisibility(toggled, type))
                val setTrue = WidgetLayoutEngine.setVisible(original, type, true)
                assertEquals(setTrue, WidgetLayoutEngine.setVisible(setTrue, type, true))
            }
            assertEquals("Original list must remain unmutated", snapshot, original)
        }
    }

    // =========================================================================
    // Group 2: WidgetLayoutEngine ordering & codec (5 tests)
    // =========================================================================

    @Test
    fun moveSlotAndMoveWithinGroupNominalReorderAndAdjacentSwap() {
        val base = WidgetLayoutEngine.defaultSlotsFor(LauncherSkin.AMBIENT_HORIZON)
        // Index 0 = MAP_3D, 1 = MEDIA, 2 = WEATHER, 3 = SPEEDOMETER
        val moved = WidgetLayoutEngine.moveSlot(base, WidgetType.MAP_3D, +2)
        assertEquals(WidgetType.MEDIA, moved[0].type)
        assertEquals(WidgetType.WEATHER, moved[1].type)
        assertEquals(WidgetType.MAP_3D, moved[2].type)

        // Hide MEDIA (idx 0) so visible group skips hidden slot seamlessly
        val withHidden = WidgetLayoutEngine.setVisible(moved, WidgetType.MEDIA, false)
        val visibleGroup = withHidden.filter { it.visible }.map { it.type }
        val swapped = WidgetLayoutEngine.moveWithinGroup(withHidden, visibleGroup[0], visibleGroup, +1)
        val newVisible = swapped.filter { it.visible }.map { it.type }
        assertEquals(visibleGroup[1], newVisible[0])
        assertEquals(visibleGroup[0], newVisible[1])
    }

    @Test
    fun moveSlotAndMoveWithinGroupBoundaryClampingAndZeroDelta() {
        val base = WidgetLayoutEngine.defaultSlotsFor(LauncherSkin.TEYES_COCKPIT)
        assertEquals(base, WidgetLayoutEngine.moveSlot(base, base.first().type, 0))
        assertEquals(base, WidgetLayoutEngine.moveSlot(base, base.first().type, -1))
        assertEquals(base, WidgetLayoutEngine.moveSlot(base, base.first().type, -50))
        assertEquals(base, WidgetLayoutEngine.moveSlot(base, base.last().type, +1))
        assertEquals(base, WidgetLayoutEngine.moveSlot(base, base.last().type, +50))
        assertEquals(emptyList<WidgetSlotConfig>(), WidgetLayoutEngine.moveSlot(emptyList(), WidgetType.MAP_3D, +1))

        val visibleGroup = base.filter { it.visible }.map { it.type }
        assertEquals(base, WidgetLayoutEngine.moveWithinGroup(base, visibleGroup.first(), visibleGroup, 0))
        assertEquals(base, WidgetLayoutEngine.moveWithinGroup(base, visibleGroup.first(), visibleGroup, -1))
        assertEquals(base, WidgetLayoutEngine.moveWithinGroup(base, visibleGroup.last(), visibleGroup, +1))
        assertEquals(base, WidgetLayoutEngine.moveWithinGroup(base, WidgetType.MAP_3D, listOf(WidgetType.MAP_3D), +1))
        assertEquals(base, WidgetLayoutEngine.moveWithinGroup(base, WidgetType.OBD_GAUGES, visibleGroup, +1))
    }

    @Test
    fun decodeCorruptPartialDuplicateAndUnknownTokensRepairsToCompleteLayout() {
        val allTypes = WidgetType.entries.toSet()
        for (blank in listOf(null, "", "   ", ";;;")) {
            assertEquals(WidgetLayoutEngine.defaultSlotsFor(LauncherSkin.AMBIENT_HORIZON), WidgetLayoutEngine.decode(blank, LauncherSkin.AMBIENT_HORIZON))
        }

        val corrupt = "RADIO:1:L;RADIO:0:S;BOGUS:1:M;MEDIA:1:HUGE;OBD_GAUGES:false:S;MAP_3D:yes:S;BROKEN_TOKEN"
        val decoded = WidgetLayoutEngine.decode(corrupt, LauncherSkin.NIGHT_DRIVE)
        assertEquals(10, decoded.size)
        assertEquals(allTypes, decoded.map { it.type }.toSet())
        // First duplicate wins (RADIO:1:L)
        assertEquals(WidgetSlotConfig(WidgetType.RADIO, visible = true, size = WidgetSize.L), decoded[0])
        // Invalid size defaults to M
        assertEquals(WidgetSlotConfig(WidgetType.MEDIA, visible = true, size = WidgetSize.M), decoded[1])
        // Strict "false" visibility parses as false
        assertEquals(WidgetSlotConfig(WidgetType.OBD_GAUGES, visible = false, size = WidgetSize.S), decoded[2])
        // Malformed "yes" visibility falls back to NIGHT_DRIVE skin default (BUG-101)
        val nightMapDefault = WidgetLayoutEngine.defaultSlotsFor(LauncherSkin.NIGHT_DRIVE).first { it.type == WidgetType.MAP_3D }
        assertEquals(nightMapDefault, decoded.first { it.type == WidgetType.MAP_3D })
        // Remaining 7 missing/malformed widget types appended from NIGHT_DRIVE defaults
        assertTrue(decoded.drop(3).map { it.type }.toSet().size == 7)
    }

    @Test
    fun multiStepEditReorderSequencePreservesExactBijection() {
        val allTypes = WidgetType.entries.toSet()
        var slots = WidgetLayoutEngine.defaultSlotsFor(LauncherSkin.TEYES_COCKPIT)
        slots = WidgetLayoutEngine.setVisible(slots, WidgetType.OBD_GAUGES, true)
        slots = WidgetLayoutEngine.setVisible(slots, WidgetType.TRIP_COMPUTER, true)
        val visBefore = slots.filter { it.visible }.map { it.type }
        val movedUp = WidgetLayoutEngine.moveWithinGroup(slots, WidgetType.OBD_GAUGES, visBefore, -1)
        val visMid = movedUp.filter { it.visible }.map { it.type }
        assertEquals(visBefore.indexOf(WidgetType.OBD_GAUGES) - 1, visMid.indexOf(WidgetType.OBD_GAUGES))
        // Reverse move within group restores exact prior slot order
        val movedBack = WidgetLayoutEngine.moveWithinGroup(movedUp, WidgetType.OBD_GAUGES, visMid, +1)
        assertEquals(slots, movedBack)
        assertEquals(10, movedBack.size)
        assertEquals(allTypes, movedBack.map { it.type }.toSet())
    }

    @Test
    fun encodeDecodeLosslessRoundTripAcrossAllSkinsAndPermutations() {
        for (skin in LauncherSkin.entries) {
            val defaults = WidgetLayoutEngine.defaultSlotsFor(skin)
            val encodedDefault = WidgetLayoutEngine.encode(defaults)
            assertEquals(defaults, WidgetLayoutEngine.decode(encodedDefault, skin))

            val custom = defaults.reversed().mapIndexed { idx, slot ->
                slot.copy(visible = idx % 2 == 0, size = WidgetSize.entries[idx % WidgetSize.entries.size])
            }
            val encodedCustom = WidgetLayoutEngine.encode(custom)
            assertTrue(encodedCustom.contains(":1:") && encodedCustom.contains(":0:"))
            assertEquals(custom, WidgetLayoutEngine.decode(encodedCustom, skin))
        }
    }

    // =========================================================================
    // Group 3: WidgetMetricsEngine sanitization & slots (5 tests)
    // =========================================================================

    @Test
    fun sanitizeDefaultPrefsAndAssignSlotNominalSmartSwap() {
        val defaults = WidgetPrefs()
        assertEquals(defaults, WidgetMetricsEngine.sanitize(defaults))

        // Assigning non-present metric replaces target slot directly
        val slots = listOf(
            ObdMetricKind.COOLANT_TEMP,
            ObdMetricKind.BATTERY_VOLTS,
            ObdMetricKind.ENGINE_RPM,
            ObdMetricKind.INTAKE_TEMP
        )
        val replaced = WidgetMetricsEngine.assignSlot(slots, 3, ObdMetricKind.OBD_SPEED)
        assertEquals(
            listOf(ObdMetricKind.COOLANT_TEMP, ObdMetricKind.BATTERY_VOLTS, ObdMetricKind.ENGINE_RPM, ObdMetricKind.OBD_SPEED),
            replaced
        )

        // Assigning an already-present metric swaps positions (zero duplicates!)
        val swapped = WidgetMetricsEngine.assignSlot(replaced, 0, ObdMetricKind.OBD_SPEED)
        assertEquals(
            listOf(ObdMetricKind.OBD_SPEED, ObdMetricKind.BATTERY_VOLTS, ObdMetricKind.ENGINE_RPM, ObdMetricKind.COOLANT_TEMP),
            swapped
        )
        assertEquals(4, swapped.toSet().size)
    }

    @Test
    fun assignSlotOutOfBoundsAndDecodeListSizeAndCharCapBoundaries() {
        val std = ObdGaugePreset.STANDARD.slots
        assertEquals(std, WidgetMetricsEngine.assignSlot(std, -1, ObdMetricKind.OBD_SPEED))
        assertEquals(std, WidgetMetricsEngine.assignSlot(std, 4, ObdMetricKind.OBD_SPEED))
        assertEquals(std, WidgetMetricsEngine.assignSlot(std, 0, ObdMetricKind.COOLANT_TEMP))

        assertEquals(emptyList<ObdMetricKind>(), WidgetMetricsEngine.decodeList("COOLANT_TEMP", 0, WidgetPrefs.DEFAULT_OBD_GAUGE_SLOTS, ObdMetricKind.entries))
        assertEquals(emptyList<ObdMetricKind>(), WidgetMetricsEngine.decodeList("COOLANT_TEMP", -3, WidgetPrefs.DEFAULT_OBD_GAUGE_SLOTS, ObdMetricKind.entries))

        // Exact 512-char boundary accepted vs 513-char rejected back to defaults
        val exact512 = "OBD_SPEED" + " ".repeat(512 - "OBD_SPEED".length)
        val dec512 = WidgetMetricsEngine.decodeList(exact512, 4, WidgetPrefs.DEFAULT_OBD_GAUGE_SLOTS, ObdMetricKind.entries)
        assertEquals(ObdMetricKind.OBD_SPEED, dec512[0])

        val over513 = "OBD_SPEED" + " ".repeat(513 - "OBD_SPEED".length)
        assertEquals(
            WidgetPrefs.DEFAULT_OBD_GAUGE_SLOTS,
            WidgetMetricsEngine.decodeList(over513, 4, WidgetPrefs.DEFAULT_OBD_GAUGE_SLOTS, ObdMetricKind.entries)
        )

        // Token cap MAX_DECODE_TOKENS=16: token at position 16 (17th) ignored
        val sixteenBadThenGood = (1..16).joinToString(",") { "NOPE_$it" } + ",OBD_SPEED"
        assertEquals(
            WidgetPrefs.DEFAULT_OBD_GAUGE_SLOTS,
            WidgetMetricsEngine.decodeList(sixteenBadThenGood, 4, WidgetPrefs.DEFAULT_OBD_GAUGE_SLOTS, ObdMetricKind.entries)
        )
    }

    @Test
    fun sanitizeAndDecodeListRepairCorruptDuplicateEmptyAndOverlongInputs() {
        val corrupt = WidgetPrefs(
            obdGaugeSlots = listOf(ObdMetricKind.COOLANT_TEMP, ObdMetricKind.COOLANT_TEMP),
            tripObdStripSlots = emptyList(),
            tripCells = listOf(TripCellKind.MOTO_HOURS, TripCellKind.MOTO_HOURS, TripCellKind.MOTO_HOURS, TripCellKind.ODOMETER, TripCellKind.COOLANT_TEMP),
            quickActionSlots = listOf(QuickActionKind.DSP, QuickActionKind.DSP)
        )
        val clean = WidgetMetricsEngine.sanitize(corrupt)
        assertEquals(WidgetPrefs.OBD_GAUGE_SLOT_COUNT, clean.obdGaugeSlots.size)
        assertEquals(WidgetPrefs.OBD_GAUGE_SLOT_COUNT, clean.obdGaugeSlots.toSet().size)
        assertEquals(WidgetPrefs.DEFAULT_TRIP_OBD_STRIP_SLOTS, clean.tripObdStripSlots)
        assertEquals(WidgetPrefs.TRIP_CELL_COUNT, clean.tripCells.size)
        assertEquals(WidgetPrefs.TRIP_CELL_COUNT, clean.tripCells.toSet().size)
        assertEquals(TripCellKind.MOTO_HOURS, clean.tripCells[0])
        assertEquals(WidgetPrefs.QUICK_ACTION_SLOT_COUNT, clean.quickActionSlots.size)
        assertEquals(WidgetPrefs.QUICK_ACTION_SLOT_COUNT, clean.quickActionSlots.toSet().size)

        // Blank / null / unknown tokens decode cleanly to defaults
        assertEquals(WidgetPrefs.DEFAULT_TRIP_CELLS, WidgetMetricsEngine.decodeList(null, 3, WidgetPrefs.DEFAULT_TRIP_CELLS, TripCellKind.entries))
        assertEquals(WidgetPrefs.DEFAULT_TRIP_CELLS, WidgetMetricsEngine.decodeList("   ", 3, WidgetPrefs.DEFAULT_TRIP_CELLS, TripCellKind.entries))
        assertEquals(
            listOf(TripCellKind.MOTO_HOURS, TripCellKind.TRIP_DISTANCE, TripCellKind.TRIP_TIME),
            WidgetMetricsEngine.decodeList(" BAD , MOTO_HOURS , ALSO_BAD ", 3, WidgetPrefs.DEFAULT_TRIP_CELLS, TripCellKind.entries)
        )
    }

    @Test
    fun obdGaugePresetSwitchingAndMultiPickerAssignmentSequence() {
        for (preset in ObdGaugePreset.entries) {
            assertEquals(WidgetPrefs.OBD_GAUGE_SLOT_COUNT, preset.slots.size)
            assertEquals(WidgetPrefs.OBD_GAUGE_SLOT_COUNT, preset.slots.toSet().size)
            val prefs = WidgetPrefs(obdGaugeSlots = preset.slots)
            assertEquals(prefs, WidgetMetricsEngine.sanitize(prefs))
        }

        // Sequential smart-swap across quick actions & trip cells preserves exact cardinality
        var actions = WidgetPrefs.DEFAULT_QUICK_ACTION_SLOTS
        actions = WidgetMetricsEngine.assignSlot(actions, 0, QuickActionKind.NIGHT_HIGHWAY)
        actions = WidgetMetricsEngine.assignSlot(actions, 4, QuickActionKind.NIGHT_HIGHWAY)
        assertEquals(QuickActionKind.NIGHT_HIGHWAY, actions[4])
        assertEquals(QuickActionKind.DSP, actions[0])
        assertEquals(WidgetPrefs.QUICK_ACTION_SLOT_COUNT, actions.toSet().size)
    }

    @Test
    fun sanitizeIdempotencyAndEncodeDecodeListLosslessRoundTrip() {
        val raw = WidgetPrefs(
            obdGaugeSlots = listOf(ObdMetricKind.TIMING_ADVANCE, ObdMetricKind.TIMING_ADVANCE),
            tripObdStripSlots = listOf(ObdMetricKind.SHORT_FUEL_TRIM),
            tripCells = listOf(TripCellKind.OBD_DIST_DTC, TripCellKind.OBD_SPEED, TripCellKind.COOLANT_TEMP),
            quickActionSlots = listOf(QuickActionKind.RADIO_FM, QuickActionKind.SETTINGS, QuickActionKind.APP_DRAWER, QuickActionKind.ZLINK, QuickActionKind.REFRESH_WEATHER)
        )
        val once = WidgetMetricsEngine.sanitize(raw)
        val twice = WidgetMetricsEngine.sanitize(once)
        assertEquals(once, twice)

        assertEquals(
            once.obdGaugeSlots,
            WidgetMetricsEngine.decodeList(WidgetMetricsEngine.encodeList(once.obdGaugeSlots), 4, WidgetPrefs.DEFAULT_OBD_GAUGE_SLOTS, ObdMetricKind.entries)
        )
        assertEquals(
            once.tripCells,
            WidgetMetricsEngine.decodeList(WidgetMetricsEngine.encodeList(once.tripCells), 3, WidgetPrefs.DEFAULT_TRIP_CELLS, TripCellKind.entries)
        )
        assertEquals(
            once.quickActionSlots,
            WidgetMetricsEngine.decodeList(WidgetMetricsEngine.encodeList(once.quickActionSlots), 5, WidgetPrefs.DEFAULT_QUICK_ACTION_SLOTS, QuickActionKind.entries)
        )
    }

    // =========================================================================
    // Group 4: computeRequestedObdPids — explicitly verifying [HIGH-1] (5 tests)
    // =========================================================================

    @Test
    fun computeRequestedObdPidsAlwaysIncludesMilStatusAndRpmEvenWhenObdHiddenHigh1() {
        // [HIGH-1]: MIL_STATUS must ALWAYS be included on default layouts where OBD_GAUGES is hidden
        for (skin in LauncherSkin.entries) {
            val defaultVisible = WidgetLayoutEngine.defaultSlotsFor(skin).filter { it.visible }.map { it.type }.toSet()
            assertFalse("OBD_GAUGES is hidden by default on $skin", WidgetType.OBD_GAUGES in defaultVisible)
            val pids = WidgetMetricsEngine.computeRequestedObdPids(defaultVisible, WidgetPrefs())
            assertTrue("Skin $skin must always request MIL_STATUS ([HIGH-1])", ObdPid.MIL_STATUS in pids)
            assertTrue("Skin $skin must always request ENGINE_RPM", ObdPid.ENGINE_RPM in pids)
            assertFalse("COOLANT_TEMP is core heartbeat and stripped from optional set", ObdPid.COOLANT_TEMP in pids)
        }

        // Even with zero visible widgets, base set is exact {ENGINE_RPM, MIL_STATUS}
        assertEquals(
            setOf(ObdPid.ENGINE_RPM, ObdPid.MIL_STATUS),
            WidgetMetricsEngine.computeRequestedObdPids(emptySet(), WidgetPrefs(obdGaugeSlots = ObdGaugePreset.DIAGNOSTICS.slots))
        )
    }

    @Test
    fun computeRequestedObdPidsIncludesAllDemandedPidsFromVisibleObdTripAndSpeedo() {
        val prefs = WidgetPrefs(
            obdGaugeSlots = listOf(
                ObdMetricKind.COOLANT_TEMP,
                ObdMetricKind.INTAKE_MAP,
                ObdMetricKind.TIMING_ADVANCE,
                ObdMetricKind.SHORT_FUEL_TRIM
            ),
            tripObdStripSlots = listOf(ObdMetricKind.THROTTLE_POS, ObdMetricKind.ENGINE_LOAD),
            tripCells = listOf(TripCellKind.OBD_DIST_DTC, TripCellKind.TRIP_DISTANCE, TripCellKind.MOTO_HOURS),
            speedSource = SpeedSource.OBD_WITH_GPS_FALLBACK,
            speedoSubMetric = SpeedoSubMetric.OBD_DIST_DTC
        )
        val pids = WidgetMetricsEngine.computeRequestedObdPids(
            visibleWidgets = setOf(WidgetType.OBD_GAUGES, WidgetType.TRIP_COMPUTER, WidgetType.SPEEDOMETER),
            widgetPrefs = prefs
        )
        assertEquals(
            setOf(
                ObdPid.ENGINE_RPM,
                ObdPid.MIL_STATUS,
                ObdPid.INTAKE_MAP,
                ObdPid.TIMING_ADVANCE,
                ObdPid.SHORT_FUEL_TRIM,
                ObdPid.THROTTLE_POS,
                ObdPid.ENGINE_LOAD,
                ObdPid.DIST_SINCE_DTC,
                ObdPid.VEHICLE_SPEED
            ),
            pids
        )
    }

    @Test
    fun computeRequestedObdPidsIgnoresHiddenWidgetsAndSanitizesCorruptPrefs() {
        val aggressivePrefs = WidgetPrefs(
            obdGaugeSlots = ObdGaugePreset.DRIVE.slots,
            tripObdStripSlots = listOf(ObdMetricKind.INTAKE_MAP, ObdMetricKind.TIMING_ADVANCE),
            tripCells = listOf(TripCellKind.OBD_SPEED, TripCellKind.OBD_DIST_DTC, TripCellKind.COOLANT_TEMP),
            speedSource = SpeedSource.OBD_WITH_GPS_FALLBACK,
            speedoSubMetric = SpeedoSubMetric.OBD_DIST_DTC
        )
        // None of OBD_GAUGES / TRIP_COMPUTER / SPEEDOMETER are visible -> only base {ENGINE_RPM, MIL_STATUS}
        val pids = WidgetMetricsEngine.computeRequestedObdPids(
            visibleWidgets = setOf(WidgetType.MAP_3D, WidgetType.MEDIA, WidgetType.RADIO, WidgetType.WEATHER),
            widgetPrefs = aggressivePrefs
        )
        assertEquals(setOf(ObdPid.ENGINE_RPM, ObdPid.MIL_STATUS), pids)

        // Corrupt empty obdGaugeSlots gets sanitized to STANDARD (includes INTAKE_TEMP) when OBD_GAUGES visible
        val corruptPrefs = WidgetPrefs(obdGaugeSlots = emptyList())
        val repairedPids = WidgetMetricsEngine.computeRequestedObdPids(setOf(WidgetType.OBD_GAUGES), corruptPrefs)
        assertEquals(setOf(ObdPid.ENGINE_RPM, ObdPid.MIL_STATUS, ObdPid.INTAKE_TEMP), repairedPids)
    }

    @Test
    fun computeRequestedObdPidsSkinAndPresetSwitchingSequence() {
        val visible = setOf(WidgetType.OBD_GAUGES)
        val expectedByPreset = mapOf(
            ObdGaugePreset.STANDARD to setOf(ObdPid.ENGINE_RPM, ObdPid.MIL_STATUS, ObdPid.INTAKE_TEMP),
            ObdGaugePreset.DRIVE to setOf(ObdPid.ENGINE_RPM, ObdPid.MIL_STATUS, ObdPid.VEHICLE_SPEED, ObdPid.THROTTLE_POS, ObdPid.ENGINE_LOAD),
            ObdGaugePreset.DIAGNOSTICS to setOf(ObdPid.ENGINE_RPM, ObdPid.MIL_STATUS, ObdPid.INTAKE_MAP, ObdPid.TIMING_ADVANCE, ObdPid.SHORT_FUEL_TRIM),
            ObdGaugePreset.MILEAGE to setOf(ObdPid.ENGINE_RPM, ObdPid.MIL_STATUS, ObdPid.DIST_SINCE_DTC)
        )
        for ((preset, expected) in expectedByPreset) {
            assertEquals(
                "Preset ${preset.name} PID set mismatch",
                expected,
                WidgetMetricsEngine.computeRequestedObdPids(visible, WidgetPrefs(obdGaugeSlots = preset.slots))
            )
        }
    }

    @Test
    fun computeRequestedObdPidsDeterminismAndHybridNonObdNeutrality() {
        val hybridOnlyPrefs = WidgetPrefs(
            obdGaugeSlots = listOf(ObdMetricKind.GPS_ODOMETER, ObdMetricKind.OIL_REMAINING, ObdMetricKind.TRIP_DISTANCE, ObdMetricKind.BATTERY_VOLTS),
            tripObdStripSlots = listOf(ObdMetricKind.GPS_ODOMETER, ObdMetricKind.BATTERY_VOLTS),
            tripCells = listOf(TripCellKind.TRIP_DISTANCE, TripCellKind.TRIP_TIME, TripCellKind.MOTO_HOURS),
            speedSource = SpeedSource.GPS,
            speedoSubMetric = SpeedoSubMetric.GNSS_STATUS
        )
        val allVisible = WidgetType.entries.toSet()
        val first = WidgetMetricsEngine.computeRequestedObdPids(allVisible, hybridOnlyPrefs)
        val second = WidgetMetricsEngine.computeRequestedObdPids(allVisible, hybridOnlyPrefs)
        assertEquals(setOf(ObdPid.ENGINE_RPM, ObdPid.MIL_STATUS), first)
        assertEquals(first, second)
    }

    // =========================================================================
    // Group 5: resolveDisplaySpeed (5 tests)
    // =========================================================================

    @Test
    fun resolveDisplaySpeedNominalGpsAndObdSelection() {
        assertEquals(82 to false, WidgetMetricsEngine.resolveDisplaySpeed(82.3, obdSpeedKmh = 85, obdHasLive = true, source = SpeedSource.GPS))
        assertEquals(85 to true, WidgetMetricsEngine.resolveDisplaySpeed(82.3, obdSpeedKmh = 85, obdHasLive = true, source = SpeedSource.OBD_WITH_GPS_FALLBACK))
    }

    @Test
    fun resolveDisplaySpeedExactBounds0And255ObdAnd300Gps() {
        // OBD exact [0..255] accepted; -1 and 256 fall back to GPS
        assertEquals(0 to true, WidgetMetricsEngine.resolveDisplaySpeed(50.0, obdSpeedKmh = 0, obdHasLive = true, source = SpeedSource.OBD_WITH_GPS_FALLBACK))
        assertEquals(255 to true, WidgetMetricsEngine.resolveDisplaySpeed(50.0, obdSpeedKmh = 255, obdHasLive = true, source = SpeedSource.OBD_WITH_GPS_FALLBACK))
        assertEquals(50 to false, WidgetMetricsEngine.resolveDisplaySpeed(50.0, obdSpeedKmh = -1, obdHasLive = true, source = SpeedSource.OBD_WITH_GPS_FALLBACK))
        assertEquals(50 to false, WidgetMetricsEngine.resolveDisplaySpeed(50.0, obdSpeedKmh = 256, obdHasLive = true, source = SpeedSource.OBD_WITH_GPS_FALLBACK))

        // GPS rounding & 300 km/h ceiling clamp
        assertEquals(64 to false, WidgetMetricsEngine.resolveDisplaySpeed(64.4, obdSpeedKmh = null, obdHasLive = false, source = SpeedSource.GPS))
        assertEquals(65 to false, WidgetMetricsEngine.resolveDisplaySpeed(64.5, obdSpeedKmh = null, obdHasLive = false, source = SpeedSource.GPS))
        assertEquals(300 to false, WidgetMetricsEngine.resolveDisplaySpeed(299.6, obdSpeedKmh = null, obdHasLive = false, source = SpeedSource.GPS))
        assertEquals(300 to false, WidgetMetricsEngine.resolveDisplaySpeed(420.0, obdSpeedKmh = null, obdHasLive = false, source = SpeedSource.GPS))
    }

    @Test
    fun resolveDisplaySpeedHandlesNanInfinityNegativeGpsAndNullObd() {
        for (badGps in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, -0.1, -120.0)) {
            assertEquals(
                "Bad GPS $badGps must clamp to 0",
                0 to false,
                WidgetMetricsEngine.resolveDisplaySpeed(badGps, obdSpeedKmh = null, obdHasLive = true, source = SpeedSource.OBD_WITH_GPS_FALLBACK)
            )
            assertEquals(
                "Bad GPS $badGps in GPS mode must clamp to 0",
                0 to false,
                WidgetMetricsEngine.resolveDisplaySpeed(badGps, obdSpeedKmh = 60, obdHasLive = true, source = SpeedSource.GPS)
            )
        }
        // Valid live OBD still works even if GPS speed is NaN
        assertEquals(60 to true, WidgetMetricsEngine.resolveDisplaySpeed(Double.NaN, obdSpeedKmh = 60, obdHasLive = true, source = SpeedSource.OBD_WITH_GPS_FALLBACK))
    }

    @Test
    fun resolveDisplaySpeedLiveObdConnectDisconnectReconnectSequence() {
        // 1. OBD searching -> falls back to GPS
        assertEquals(82 to false, WidgetMetricsEngine.resolveDisplaySpeed(82.0, obdSpeedKmh = 84, obdHasLive = false, source = SpeedSource.OBD_WITH_GPS_FALLBACK))
        // 2. OBD connected -> uses OBD
        assertEquals(84 to true, WidgetMetricsEngine.resolveDisplaySpeed(82.0, obdSpeedKmh = 84, obdHasLive = true, source = SpeedSource.OBD_WITH_GPS_FALLBACK))
        // 3. OBD speed PID unsupported (null) -> seamless fallback to GPS
        assertEquals(82 to false, WidgetMetricsEngine.resolveDisplaySpeed(82.0, obdSpeedKmh = null, obdHasLive = true, source = SpeedSource.OBD_WITH_GPS_FALLBACK))
        // 4. OBD disconnects -> GPS
        assertEquals(82 to false, WidgetMetricsEngine.resolveDisplaySpeed(82.0, obdSpeedKmh = null, obdHasLive = false, source = SpeedSource.OBD_WITH_GPS_FALLBACK))
        // 5. OBD reconnects -> OBD resumes
        assertEquals(86 to true, WidgetMetricsEngine.resolveDisplaySpeed(82.0, obdSpeedKmh = 86, obdHasLive = true, source = SpeedSource.OBD_WITH_GPS_FALLBACK))
        // 6. User switches preference back to GPS -> GPS wins
        assertEquals(82 to false, WidgetMetricsEngine.resolveDisplaySpeed(82.0, obdSpeedKmh = 86, obdHasLive = true, source = SpeedSource.GPS))
    }

    @Test
    fun resolveDisplaySpeedStationaryZeroAndDeterminism() {
        val a = WidgetMetricsEngine.resolveDisplaySpeed(0.0, obdSpeedKmh = 0, obdHasLive = true, source = SpeedSource.OBD_WITH_GPS_FALLBACK)
        val b = WidgetMetricsEngine.resolveDisplaySpeed(0.0, obdSpeedKmh = 0, obdHasLive = true, source = SpeedSource.OBD_WITH_GPS_FALLBACK)
        assertEquals(0 to true, a)
        assertEquals(a, b)
        assertEquals(0 to false, WidgetMetricsEngine.resolveDisplaySpeed(0.0, obdSpeedKmh = 0, obdHasLive = true, source = SpeedSource.GPS))
    }

    // =========================================================================
    // Group 6: Security caps, overflow clamping, OOM guard & cross-engine pipeline
    // =========================================================================

    @Test
    fun decodeLayout_exact2048Vs2049CharCapTokenLimitAnd50kTokenDosFallback() {
        assertEquals(2048, WidgetLayoutEngine.MAX_ENCODED_LEN)
        val defaultsAmbient = WidgetLayoutEngine.defaultSlotsFor(LauncherSkin.AMBIENT_HORIZON)
        val defaultsNight = WidgetLayoutEngine.defaultSlotsFor(LauncherSkin.NIGHT_DRIVE)

        // Exact 2048-char boundary accepted vs 2049-char rejected back to defaults
        val prefix = "RADIO:1:L;MEDIA:0:S;"
        val exact2048 = prefix + "X".repeat(WidgetLayoutEngine.MAX_ENCODED_LEN - prefix.length)
        assertEquals(2048, exact2048.length)
        val dec2048 = WidgetLayoutEngine.decode(exact2048, LauncherSkin.AMBIENT_HORIZON)
        assertEquals(10, dec2048.size)
        assertEquals(WidgetSlotConfig(WidgetType.RADIO, visible = true, size = WidgetSize.L), dec2048[0])
        assertEquals(WidgetSlotConfig(WidgetType.MEDIA, visible = false, size = WidgetSize.S), dec2048[1])

        val over2049 = exact2048 + "X"
        assertEquals(2049, over2049.length)
        assertEquals(defaultsAmbient, WidgetLayoutEngine.decode(over2049, LauncherSkin.AMBIENT_HORIZON))

        // Token cap MAX_DECODE_TOKENS = 64: 64th token parsed, 65th token ignored
        val token64 = "BAD;".repeat(63) + "RADIO:1:L"
        assertEquals(
            WidgetSlotConfig(WidgetType.RADIO, visible = true, size = WidgetSize.L),
            WidgetLayoutEngine.decode(token64, LauncherSkin.AMBIENT_HORIZON)[0]
        )
        val token65 = "BAD;".repeat(64) + "RADIO:1:L"
        assertEquals(defaultsAmbient, WidgetLayoutEngine.decode(token65, LauncherSkin.AMBIENT_HORIZON))

        // 50k-token DoS payloads & colon-flooded single token fall back immediately to defaults
        assertEquals(defaultsNight, WidgetLayoutEngine.decode(";".repeat(50_000), LauncherSkin.NIGHT_DRIVE))
        assertEquals(
            defaultsNight,
            WidgetLayoutEngine.decode((1..50_000).joinToString(";") { "MAP_3D:1:L" }, LauncherSkin.NIGHT_DRIVE)
        )
        assertEquals(
            defaultsNight,
            WidgetLayoutEngine.decode("MAP_3D:1:L" + ":extra".repeat(300), LauncherSkin.NIGHT_DRIVE)
        )
    }

    @Test
    fun moveSlotAndMoveWithinGroup_intMaxAndIntMinMonotonicClamping() {
        val base = WidgetLayoutEngine.defaultSlotsFor(LauncherSkin.AMBIENT_HORIZON)
        // MEDIA starts at index 1, SPEEDOMETER at index 3
        val mediaEnd = WidgetLayoutEngine.moveSlot(base, WidgetType.MEDIA, Int.MAX_VALUE)
        assertEquals(base.lastIndex, mediaEnd.indexOfFirst { it.type == WidgetType.MEDIA })
        assertEquals(10, mediaEnd.map { it.type }.toSet().size)

        val mediaStart = WidgetLayoutEngine.moveSlot(base, WidgetType.MEDIA, Int.MIN_VALUE)
        assertEquals(0, mediaStart.indexOfFirst { it.type == WidgetType.MEDIA })

        val speedoEnd = WidgetLayoutEngine.moveSlot(base, WidgetType.SPEEDOMETER, Int.MAX_VALUE)
        assertEquals(base.lastIndex, speedoEnd.indexOfFirst { it.type == WidgetType.SPEEDOMETER })

        val speedoStart = WidgetLayoutEngine.moveSlot(base, WidgetType.SPEEDOMETER, Int.MIN_VALUE)
        assertEquals(0, speedoStart.indexOfFirst { it.type == WidgetType.SPEEDOMETER })

        // moveWithinGroup clamps Int.MAX_VALUE monotonically to group lastIndex and Int.MIN_VALUE to 0
        val visibleGroup = base.filter { it.visible }.map { it.type }
        assertEquals(listOf(WidgetType.MAP_3D, WidgetType.MEDIA, WidgetType.WEATHER, WidgetType.SPEEDOMETER), visibleGroup)

        val groupEnd = WidgetLayoutEngine.moveWithinGroup(base, WidgetType.MEDIA, visibleGroup, Int.MAX_VALUE)
        assertEquals(
            listOf(WidgetType.MAP_3D, WidgetType.SPEEDOMETER, WidgetType.WEATHER, WidgetType.MEDIA),
            groupEnd.filter { it.visible }.map { it.type }
        )

        val groupStart = WidgetLayoutEngine.moveWithinGroup(base, WidgetType.WEATHER, visibleGroup, Int.MIN_VALUE)
        assertEquals(
            listOf(WidgetType.WEATHER, WidgetType.MEDIA, WidgetType.MAP_3D, WidgetType.SPEEDOMETER),
            groupStart.filter { it.visible }.map { it.type }
        )
    }

    @Test
    fun decodeList_intMaxValueSizeOomGuardReturnsBoundedUniqueEntries() {
        val obdAll = WidgetMetricsEngine.decodeList(
            raw = "OBD_SPEED,TIMING_ADVANCE",
            size = Int.MAX_VALUE,
            defaults = WidgetPrefs.DEFAULT_OBD_GAUGE_SLOTS,
            allEntries = ObdMetricKind.entries
        )
        assertEquals(ObdMetricKind.entries.size, obdAll.size)
        assertEquals(ObdMetricKind.entries.toSet(), obdAll.toSet())
        assertEquals(listOf(ObdMetricKind.OBD_SPEED, ObdMetricKind.TIMING_ADVANCE), obdAll.take(2))

        val tripAll = WidgetMetricsEngine.decodeList(
            raw = null,
            size = Int.MAX_VALUE,
            defaults = WidgetPrefs.DEFAULT_TRIP_CELLS,
            allEntries = TripCellKind.entries
        )
        assertEquals(TripCellKind.entries.size, tripAll.size)
        assertEquals(WidgetPrefs.DEFAULT_TRIP_CELLS, tripAll.take(WidgetPrefs.DEFAULT_TRIP_CELLS.size))

        val quickAll = WidgetMetricsEngine.decodeList(
            raw = "A".repeat(600),
            size = Int.MAX_VALUE,
            defaults = WidgetPrefs.DEFAULT_QUICK_ACTION_SLOTS,
            allEntries = QuickActionKind.entries
        )
        assertEquals(QuickActionKind.entries.size, quickAll.size)
        assertEquals(WidgetPrefs.DEFAULT_QUICK_ACTION_SLOTS, quickAll.take(WidgetPrefs.DEFAULT_QUICK_ACTION_SLOTS.size))
    }

    @Test
    fun crossEnginePipeline_decodeToggleMoveAssignSlotToRequestedObdPidsWithNightHighwayOverlay() {
        val rawLayout = "MAP_3D:1:L;RADIO:1:M;QUICK_ACTIONS:1:S;MEDIA:1:M;TRIP_COMPUTER:1:S;WEATHER:1:S;OBD_GAUGES:0:M;SPEEDOMETER:0:S"
        var slots = WidgetLayoutEngine.decode(rawLayout, LauncherSkin.NIGHT_DRIVE)
        assertEquals(10, slots.size)
        assertFalse(slots.first { it.type == WidgetType.OBD_GAUGES }.visible)
        assertFalse(slots.first { it.type == WidgetType.SPEEDOMETER }.visible)

        // Show OBD_GAUGES and move it up within the visible group
        slots = WidgetLayoutEngine.toggleVisibility(slots, WidgetType.OBD_GAUGES)
        val visBefore = slots.filter { it.visible }.map { it.type }
        val obdIdxBefore = visBefore.indexOf(WidgetType.OBD_GAUGES)
        slots = WidgetLayoutEngine.moveWithinGroup(slots, WidgetType.OBD_GAUGES, visBefore, -1)
        val visAfter = slots.filter { it.visible }.map { it.type }
        assertEquals(obdIdxBefore - 1, visAfter.indexOf(WidgetType.OBD_GAUGES))
        assertEquals(10, slots.map { it.type }.toSet().size)

        // Customize gauge slots & trip cells via assignSlot and round-trip encodeList/decodeList
        var gaugeSlots = WidgetPrefs.DEFAULT_OBD_GAUGE_SLOTS
        gaugeSlots = WidgetMetricsEngine.assignSlot(gaugeSlots, 0, ObdMetricKind.INTAKE_MAP)
        gaugeSlots = WidgetMetricsEngine.assignSlot(gaugeSlots, 1, ObdMetricKind.SHORT_FUEL_TRIM)
        val restoredGauges = WidgetMetricsEngine.decodeList(
            WidgetMetricsEngine.encodeList(gaugeSlots),
            WidgetPrefs.OBD_GAUGE_SLOT_COUNT,
            WidgetPrefs.DEFAULT_OBD_GAUGE_SLOTS,
            ObdMetricKind.entries
        )
        assertEquals(gaugeSlots, restoredGauges)

        val tripCells = WidgetMetricsEngine.assignSlot(WidgetPrefs.DEFAULT_TRIP_CELLS, 2, TripCellKind.OBD_DIST_DTC)
        val prefs = WidgetMetricsEngine.sanitize(
            WidgetPrefs(
                obdGaugeSlots = restoredGauges,
                tripCells = tripCells,
                speedSource = SpeedSource.OBD_WITH_GPS_FALLBACK,
                speedoSubMetric = SpeedoSubMetric.COOLANT_BATTERY
            )
        )

        // Dashboard visible set has OBD_GAUGES + TRIP_COMPUTER, while SPEEDOMETER stays hidden
        val dashboardVisible = visAfter.toSet()
        assertFalse(WidgetType.SPEEDOMETER in dashboardVisible)
        val dashPids = WidgetMetricsEngine.computeRequestedObdPids(dashboardVisible, prefs)
        assertEquals(
            setOf(
                ObdPid.ENGINE_RPM,
                ObdPid.MIL_STATUS,
                ObdPid.INTAKE_MAP,
                ObdPid.SHORT_FUEL_TRIM,
                ObdPid.INTAKE_TEMP,
                ObdPid.DIST_SINCE_DTC
            ),
            dashPids
        )
        assertFalse(ObdPid.VEHICLE_SPEED in dashPids)
        assertFalse(ObdPid.COOLANT_TEMP in dashPids)

        // Night Highway overlay exposes SPEEDOMETER -> immediately demands VEHICLE_SPEED PID
        val highwayPids = WidgetMetricsEngine.computeRequestedObdPids(
            visibleWidgets = dashboardVisible + WidgetType.SPEEDOMETER,
            widgetPrefs = prefs
        )
        assertEquals(dashPids + ObdPid.VEHICLE_SPEED, highwayPids)
        assertFalse(ObdPid.COOLANT_TEMP in highwayPids)
    }
}
