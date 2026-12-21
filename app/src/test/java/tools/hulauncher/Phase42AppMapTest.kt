package tools.hulauncher

import android.Manifest
import android.content.ComponentCallbacks2
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.os.Build
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.runtime.MonotonicFrameClock
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import tools.hulauncher.domain.ObdBluetoothPermissionPolicy
import tools.hulauncher.data.ActiveRouteState
import tools.hulauncher.data.LauncherPrefs
import tools.hulauncher.data.LayoutCommand
import tools.hulauncher.data.QuickApp
import tools.hulauncher.data.TileRepository
import tools.hulauncher.domain.AutoBrightnessConfig
import tools.hulauncher.domain.AutoLaunchTarget
import tools.hulauncher.domain.CanLightEvent
import tools.hulauncher.domain.ClockTick
import tools.hulauncher.domain.LauncherSkin
import tools.hulauncher.domain.MaintenanceConfig
import tools.hulauncher.domain.MaintenanceItemKind
import tools.hulauncher.domain.ObdPid
import tools.hulauncher.domain.SafetyAlertsConfig
import tools.hulauncher.domain.SpeedSource
import tools.hulauncher.domain.SpeedoSubMetric
import tools.hulauncher.domain.TextTintMode
import tools.hulauncher.domain.ThemeOverrideMode
import tools.hulauncher.domain.WidgetLayoutEngine
import tools.hulauncher.domain.WidgetPrefs
import tools.hulauncher.domain.WidgetType
import tools.hulauncher.service.TelemetryState
import tools.hulauncher.ui.map.MapDrawScratch
import tools.hulauncher.ui.map.MapInteractionState
import tools.hulauncher.ui.map.MapPaletteColors
import tools.hulauncher.ui.map.MapRouteOverlayRenderer
import tools.hulauncher.ui.map.MapViewportTier
import tools.hulauncher.ui.map.resolveMapViewportTier
import tools.hulauncher.ui.map.shouldEnterPanOnTransform
import tools.hulauncher.ui.screens.CustomizerAction
import tools.hulauncher.ui.screens.DashboardAction
import tools.hulauncher.ui.screens.SystemTabAction
import tools.hulauncher.ui.screens.WidgetPickerTarget
import tools.hulauncher.ui.theme.buildLacettiPalette
import java.io.File
import java.lang.reflect.Method
import java.nio.charset.StandardCharsets
import java.sql.DriverManager
import java.time.Instant
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.pow

/**
 * Phase 4.2B (lane42d_app_and_map) mechanical Red->Green TDD regression & feature suite covering
 * all 21 assigned SPEC IDs:
 * UX-005, BUG-030, BUG-043, BUG-045, BUG-046, BUG-047, BUG-048, BUG-049, BUG-097, BUG-098,
 * UX-008, BUG-099, BUG-100, BUG-101, BUG-102, BUG-107, BUG-108, LEGAL-001, LEGAL-005, HW-001, UX-013.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Phase42AppMapTest {

    private fun resolveAppDir(): File {
        val candidates = listOf(File("."), File("app"))
        return candidates.firstOrNull { File(it, "src/main/AndroidManifest.xml").isFile }
            ?: error("Could not locate app module dir from cwd=${File("").absolutePath}")
    }

    private fun readMainSource(relPath: String): String =
        File(resolveAppDir(), "src/main/$relPath").readText(StandardCharsets.UTF_8)

    private fun findMethod(cls: Class<*>, baseName: String, paramCount: Int? = null): Method? =
        cls.declaredMethods.firstOrNull { m ->
            (m.name == baseName || m.name.startsWith("$baseName\$")) &&
                (paramCount == null || m.parameterCount == paramCount)
        }?.apply { isAccessible = true }

    private fun readProperty(target: Any, name: String): Any? {
        val getter = "get${name.replaceFirstChar { it.uppercaseChar() }}"
        val m = findMethod(target.javaClass, getter, 0) ?: findMethod(target.javaClass, name, 0)
        if (m != null) return m.invoke(target)
        val f = target.javaClass.declaredFields.firstOrNull { it.name == name }
            ?: error("Missing property '$name' on ${target.javaClass.name}")
        f.isAccessible = true
        return f.get(target)
    }

    private fun <T> allocateStub(cls: Class<T>): T {
        val unsafeField = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe")
        unsafeField.isAccessible = true
        val unsafe = unsafeField.get(null)
        val alloc = unsafe.javaClass.getMethod("allocateInstance", Class::class.java)
        @Suppress("UNCHECKED_CAST")
        return alloc.invoke(unsafe, cls) as T
    }

    private class TestMonotonicFrameClock(private val frameStepMs: Long = 16L) : MonotonicFrameClock {
        private var frameNanos = 0L
        override suspend fun <R> withFrameNanos(onFrame: (frameTimeNanos: Long) -> R): R {
            delay(frameStepMs)
            frameNanos += frameStepMs * 1_000_000L
            return onFrame(frameNanos)
        }
    }

    private fun srgbLinearize(channel: Double): Double =
        if (channel <= 0.03928) channel / 12.92 else ((channel + 0.055) / 1.055).pow(2.4)

    private fun wcagLuminance(c: Color): Double =
        0.2126 * srgbLinearize(c.red.toDouble()) +
            0.7152 * srgbLinearize(c.green.toDouble()) +
            0.0722 * srgbLinearize(c.blue.toDouble())

    private fun wcagContrast(a: Color, b: Color): Double {
        val l1 = wcagLuminance(a)
        val l2 = wcagLuminance(b)
        return (maxOf(l1, l2) + 0.05) / (minOf(l1, l2) + 0.05)
    }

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

    // -------------------------------------------------------------------------
    // UX-005: Night Highway pure OLED #000000 status/nav bars + clean restore
    // -------------------------------------------------------------------------

    @Test
    fun ux005_nightHighwaySwitchesSystemBarsToPureBlackAndRestoresNormalOnExit() {
        val resolveBar = findMethod(MainActivity.Companion::class.java, "resolveSystemBarAppearance", 1)
        assertNotNull("MainActivity.Companion.resolveSystemBarAppearance(Boolean) must exist", resolveBar)

        val blackout = resolveBar!!.invoke(MainActivity.Companion, true)!!
        assertEquals(AndroidColor.BLACK, readProperty(blackout, "statusBarColor"))
        assertEquals(AndroidColor.BLACK, readProperty(blackout, "navigationBarColor"))
        assertEquals(false, readProperty(blackout, "lightStatusBars"))
        assertEquals(true, readProperty(blackout, "dimSystemBars"))

        val normal = resolveBar.invoke(MainActivity.Companion, false)!!
        assertEquals(0xFF080D16.toInt(), readProperty(normal, "statusBarColor"))
        assertEquals(AndroidColor.TRANSPARENT, readProperty(normal, "navigationBarColor"))
        assertEquals(false, readProperty(normal, "lightStatusBars"))
        assertEquals(false, readProperty(normal, "dimSystemBars"))

        val mainSrc = readMainSource("java/tools/hulauncher/MainActivity.kt")
        assertTrue("MainActivity must apply navigationBarColor dynamically", mainSrc.contains("window.navigationBarColor"))
        assertTrue("MainActivity must pass NightHighway state callback to LacettiRoot", mainSrc.contains("onNightHighwayActiveChanged"))

        val rootSrc = readMainSource("java/tools/hulauncher/LacettiRoot.kt")
        assertTrue("LacettiRoot must notify MainActivity on nightHighwayOpen transitions", rootSrc.contains("onNightHighwayActiveChanged"))
    }

    // -------------------------------------------------------------------------
    // BUG-030: API 31+ OBD BLUETOOTH_CONNECT request on opt-in/import + onResume reconcile
    // -------------------------------------------------------------------------

    @Test
    fun bug030_obdBluetoothConnectRequestedOnOptInAndBackupImportAndReconciledOnResume() {
        val reconcileMethod = findMethod(ObdBluetoothPermissionPolicy::class.java, "resolveRuntimeReconcileAction", 3)
        assertNotNull("ObdBluetoothPermissionPolicy.resolveRuntimeReconcileAction must exist", reconcileMethod)
        val promptMethod = findMethod(LacettiApp.Companion::class.java, "shouldPromptObdBluetoothConnect", 3)
        assertNotNull("LacettiApp.Companion.shouldPromptObdBluetoothConnect must exist", promptMethod)

        // API 31+: enabled + denied -> disabled runtime, sync demand ready, prompt required
        val api31Denied = reconcileMethod!!.invoke(ObdBluetoothPermissionPolicy, Build.VERSION_CODES.S, true, false)!!
        assertEquals(false, readProperty(api31Denied, "shouldEnableObd"))
        assertEquals(false, readProperty(api31Denied, "shouldResumeObd"))
        assertEquals(true, readProperty(api31Denied, "shouldSyncDemand"))
        assertEquals(true, promptMethod!!.invoke(LacettiApp.Companion, Build.VERSION_CODES.S, true, false))

        // API 31+: enabled + granted later in Settings -> onResume reconciles and starts OBD
        val api31Granted = reconcileMethod.invoke(ObdBluetoothPermissionPolicy, Build.VERSION_CODES.TIRAMISU, true, true)!!
        assertEquals(true, readProperty(api31Granted, "shouldEnableObd"))
        assertEquals(true, readProperty(api31Granted, "shouldResumeObd"))
        assertEquals(true, readProperty(api31Granted, "shouldSyncDemand"))
        assertEquals(false, promptMethod.invoke(LacettiApp.Companion, Build.VERSION_CODES.TIRAMISU, true, true))

        // API 31+: disabled -> never prompts and never enables
        val api31Disabled = reconcileMethod.invoke(ObdBluetoothPermissionPolicy, Build.VERSION_CODES.S, false, false)!!
        assertEquals(false, readProperty(api31Disabled, "shouldEnableObd"))
        assertEquals(false, readProperty(api31Disabled, "shouldSyncDemand"))
        assertEquals(false, promptMethod.invoke(LacettiApp.Companion, Build.VERSION_CODES.S, false, false))

        // API 28 (Pie < 31): enabled with granted=false still enables OBD and NEVER prompts
        val api28Enabled = reconcileMethod.invoke(ObdBluetoothPermissionPolicy, Build.VERSION_CODES.P, true, false)!!
        assertEquals(true, readProperty(api28Enabled, "shouldEnableObd"))
        assertEquals(true, readProperty(api28Enabled, "shouldResumeObd"))
        assertEquals(false, promptMethod.invoke(LacettiApp.Companion, Build.VERSION_CODES.P, true, false))

        val appSrc = readMainSource("java/tools/hulauncher/LacettiApp.kt")
        assertTrue("LacettiApp must expose obdPermissionPromptToken for opt-in & backup import", appSrc.contains("obdPermissionPromptToken"))
        assertTrue("LacettiApp must expose reconcileObdRuntime()", appSrc.contains("fun reconcileObdRuntime("))
        val mainSrc = readMainSource("java/tools/hulauncher/MainActivity.kt")
        assertTrue("MainActivity.onResume must reconcile OBD permission & polling demand", mainSrc.contains("app.reconcileObdRuntime("))
        assertTrue("MainActivity must wire onRequestBluetoothConnect into LacettiRoot", mainSrc.contains("onRequestBluetoothConnect"))
    }

    // -------------------------------------------------------------------------
    // BUG-043: Cold-boot auto-launch survives config recreation & disarms on RouteShare / interaction
    // -------------------------------------------------------------------------

    @Test
    fun bug043_coldBootAutoLaunchSurvivesConfigRecreationAndDisarmsOnRouteShareOrUserInteraction() {
        val coordCls = runCatching { Class.forName("tools.hulauncher.ColdBootAutoLaunchCoordinator") }.getOrNull()
        assertNotNull("ColdBootAutoLaunchCoordinator must exist", coordCls)
        val ctor = coordCls!!.getDeclaredConstructor().apply { isAccessible = true }
        val peek = findMethod(coordCls, "peekTarget", 1)!!
        val disarm = findMethod(coordCls, "disarm", 0)!!
        val consumeIfReady = findMethod(coordCls, "consumeIfReady", 3)!!
        val isPending = findMethod(coordCls, "isPending", 0)!!

        // 1. Normal cold boot + config recreation mid-2.5s delay: peek does NOT consume flag
        val c1 = ctor.newInstance()
        assertEquals(QuickApp.YANDEX_MAPS, peek.invoke(c1, AutoLaunchTarget.YANDEX_MAPS))
        assertEquals(true, isPending.invoke(c1))
        // Simulated Activity recreation re-peeks after cancellation during delay(2_500L)
        assertEquals(QuickApp.YANDEX_MAPS, peek.invoke(c1, AutoLaunchTarget.YANDEX_MAPS))
        // Grace window actually fires -> consumes one-shot flag once
        assertEquals(QuickApp.YANDEX_MAPS, consumeIfReady.invoke(c1, AutoLaunchTarget.YANDEX_MAPS, true, false))
        assertEquals(false, isPending.invoke(c1))
        assertNull("One-shot flag must never fire twice", consumeIfReady.invoke(c1, AutoLaunchTarget.YANDEX_MAPS, true, false))

        // 2. Accepted RouteShareAlias cold-start intent disarms before auto-launch can hijack
        val c2 = ctor.newInstance()
        disarm.invoke(c2)
        assertNull(peek.invoke(c2, AutoLaunchTarget.ZLINK))
        assertNull(consumeIfReady.invoke(c2, AutoLaunchTarget.ZLINK, true, false))

        // 3. Blocking overlay / user interaction when grace window finishes suppresses & disarms
        val c3 = ctor.newInstance()
        assertNull(consumeIfReady.invoke(c3, AutoLaunchTarget.YANDEX_MUSIC, true, true))
        assertEquals(false, isPending.invoke(c3))

        // 4. AutoLaunchTarget.NONE returns null
        val c4 = ctor.newInstance()
        assertNull(peek.invoke(c4, AutoLaunchTarget.NONE))
        assertNull(consumeIfReady.invoke(c4, AutoLaunchTarget.NONE, true, false))

        val mainSrc = readMainSource("java/tools/hulauncher/MainActivity.kt")
        assertTrue(
            "MainActivity must disarm cold-boot auto-launch when RouteShare intent is accepted",
            mainSrc.contains("handleRouteShareIntent(intent)") && mainSrc.contains("disarmColdBootAutoLaunch()")
        )
        val rootSrc = readMainSource("java/tools/hulauncher/LacettiRoot.kt")
        val peekIdx = rootSrc.indexOf("peekColdBootAutoLaunch")
        val delayIdx = rootSrc.indexOf("delay(2_500L)")
        val consumeIdx = rootSrc.indexOf("consumeColdBootAutoLaunch")
        assertTrue("LacettiRoot must peek before delay(2_500L) and consume only after delay(2_500L)",
            peekIdx in 1 until delayIdx && delayIdx < consumeIdx)
    }

    // -------------------------------------------------------------------------
    // BUG-045: CAN-event epoch protects live broadcasts vs wake IO & honors theme_mode=0 ReleaseOverride
    // -------------------------------------------------------------------------

    @Test
    fun bug045_canLightEpochPreventsStaleWakeIoOverwriteAndHonorsExplicitThemeModeZero() {
        val resolveInitial = findMethod(LacettiApp.Companion::class.java, "resolveInitialHeadlightEvent", 3)
        assertNotNull("LacettiApp.Companion.resolveInitialHeadlightEvent must exist", resolveInitial)
        val coordCls = runCatching { Class.forName("tools.hulauncher.CanLightEpochCoordinator") }.getOrNull()
        assertNotNull("CanLightEpochCoordinator must exist", coordCls)

        // 1. Explicit theme_mode=0 emits ReleaseOverride; absent theme_mode=null emits Ignore
        assertEquals(
            CanLightEvent.ReleaseOverride,
            resolveInitial!!.invoke(LacettiApp.Companion, null, null, 0)
        )
        assertEquals(
            CanLightEvent.Ignore,
            resolveInitial.invoke(LacettiApp.Companion, null, null, null)
        )
        assertEquals(
            CanLightEvent.SetNight(true),
            resolveInitial.invoke(LacettiApp.Companion, 0, 2, null)
        )
        assertEquals(
            CanLightEvent.SetNight(false),
            resolveInitial.invoke(LacettiApp.Companion, 0, 1, 2)
        )
        assertEquals(
            CanLightEvent.SetNight(true),
            resolveInitial.invoke(LacettiApp.Companion, null, null, 2)
        )

        // 2. Monotonic CAN epoch rejects stale IO wake read after newer live broadcast
        val applied = mutableListOf<Boolean?>()
        val onApply: (Boolean?) -> Unit = { applied.add(it) }
        val coord = coordCls!!.getDeclaredConstructor(Function1::class.java)
            .apply { isAccessible = true }
            .newInstance(onApply)
        val currentEpoch = findMethod(coordCls, "currentEpoch", 0)!!
        val applyLive = findMethod(coordCls, "applyLiveEvent", 1)!!
        val applyInitial = findMethod(coordCls, "applyInitialReadIfCurrent", 2)!!

        val wakeEpoch = currentEpoch.invoke(coord) as Long
        // Live CAN broadcast arrives while IO wake read is still in flight
        assertEquals(true, applyLive.invoke(coord, CanLightEvent.SetNight(true)))
        // Stale IO read finishes with older wakeEpoch -> MUST be dropped
        assertEquals(false, applyInitial.invoke(coord, wakeEpoch, CanLightEvent.SetNight(false)))
        assertEquals(listOf<Boolean?>(true), applied)

        // Unraced wake read with fresh epoch succeeds, including ReleaseOverride -> null
        val freshEpoch = currentEpoch.invoke(coord) as Long
        assertEquals(true, applyInitial.invoke(coord, freshEpoch, CanLightEvent.ReleaseOverride))
        assertEquals(listOf<Boolean?>(true, null), applied)

        // Ignore (absent theme_mode) never clobbers live broadcast state
        val e3 = currentEpoch.invoke(coord) as Long
        assertEquals(true, applyLive.invoke(coord, CanLightEvent.SetNight(true)))
        assertEquals(false, applyInitial.invoke(coord, e3, CanLightEvent.Ignore))
        assertEquals(listOf<Boolean?>(true, null, true), applied)
    }

    // -------------------------------------------------------------------------
    // BUG-046: Weather refresh prefers live telemetryHub coords & syncs weatherPolicyLock
    // -------------------------------------------------------------------------

    @Test
    fun bug046_weatherRefreshPrefersLiveTelemetryCoordsAndSyncsWeatherPolicyLock() {
        val resolveCoords = findMethod(LacettiApp.Companion::class.java, "resolveBestWeatherCoords", 3)
        assertNotNull("LacettiApp.Companion.resolveBestWeatherCoords must exist", resolveCoords)
        val gateCls = runCatching { Class.forName("tools.hulauncher.WeatherRefreshPolicyGate") }.getOrNull()
        assertNotNull("WeatherRefreshPolicyGate must exist", gateCls)

        // 1. Live telemetry coordinates supersede stale prefsStore.background coords
        val tomskLive = TelemetryState(lat = 56.4846, lon = 84.9476, hasFix = true, lastFixEpochMs = 1_700_000_000_000L)
        assertEquals(
            56.4846 to 84.9476,
            resolveCoords!!.invoke(LacettiApp.Companion, tomskLive, 55.3549, 86.0873)
        )
        // Tunnel-lost recent fix (lastFixEpochMs > 0) still preferred over stale bg
        val tunnelFix = TelemetryState(lat = 56.10, lon = 85.20, hasFix = false, lastFixEpochMs = 1_700_000_005_000L)
        assertEquals(
            56.10 to 85.20,
            resolveCoords.invoke(LacettiApp.Companion, tunnelFix, 55.3549, 86.0873)
        )
        // Invalid/unfixed telemetry falls back cleanly to valid prefsStore.background
        val nanTele = TelemetryState(lat = Double.NaN, lon = Double.NaN, hasFix = true)
        assertEquals(
            55.3549 to 86.0873,
            resolveCoords.invoke(LacettiApp.Companion, nanTele, 55.3549, 86.0873)
        )
        val noFixDefault = TelemetryState(lat = 55.3549, lon = 86.0873, hasFix = false, lastFixEpochMs = 0L)
        assertEquals(
            55.41 to 86.15,
            resolveCoords.invoke(LacettiApp.Companion, noFixDefault, 55.41, 86.15)
        )

        // 2. WeatherRefreshPolicyGate preserves coldBootReadyMonoMs and synchronizes tracking state
        val gate = gateCls!!.getDeclaredConstructor(Long::class.javaPrimitiveType, Long::class.javaPrimitiveType, Double::class.javaPrimitiveType)
            .apply { isAccessible = true }
            .newInstance(3_000L, 60_000L, 5_000.0)
        val tryLoc = findMethod(gateCls, "tryAcquireForLocationFix", 3)!!
        val tryExplicit = findMethod(gateCls, "tryAcquireForExplicitRefresh", 3)!!

        // Cold boot gate respected before 3_000L
        assertEquals(false, tryExplicit.invoke(gate, 56.4846, 84.9476, 2_999L))
        assertEquals(false, tryLoc.invoke(gate, 56.4846, 84.9476, 2_999L))

        // Explicit refresh at 3_000L succeeds AND records (3_000L, 56.4846, 84.9476)
        assertEquals(true, tryExplicit.invoke(gate, 56.4846, 84.9476, 3_000L))
        // Location fix 5s later at same coords does NOT trigger duplicate fetch
        assertEquals(false, tryLoc.invoke(gate, 56.4846, 84.9476, 8_000L))
        // Moving >5km (0.1 deg lat ~11km) triggers immediately
        assertEquals(true, tryLoc.invoke(gate, 56.5846, 84.9476, 9_000L))
        // Waiting >= 60s at same coords triggers again
        assertEquals(true, tryLoc.invoke(gate, 56.5846, 84.9476, 69_000L))
    }

    // -------------------------------------------------------------------------
    // BUG-047: Batch dead-pin pruning under collectLatest & preserve QuickApp fallbacks
    // -------------------------------------------------------------------------

    @Test
    fun bug047_deadPinPrunerPreservesQuickAppFallbacksAndDeduplicatesUnderCollectLatest() {
        val rootKtCls = Class.forName("tools.hulauncher.LacettiRootKt")
        val findDead = findMethod(rootKtCls, "findDeadPinnedPackages", 3)
        assertNotNull("LacettiRootKt.findDeadPinnedPackages must exist", findDead)

        val pmProbeCount = AtomicInteger(0)
        val installed = setOf(
            "ru.yandex.yandexmaps",
            "com.carlink.e",          // QuickApp.ZLINK fallback
            "com.xyauto.btmusic",     // QuickApp.BLUETOOTH_AUDIO fallback
            "com.xyauto.radio"        // QuickApp.RADIO fallback
        )
        val pinned = listOf(
            "ru.yandex.yandexmaps",       // directly installed
            "com.zjinnova.zlink",         // ZLink alias -> preserved via com.carlink.e!
            "com.autochips.bluetooth",    // BT alias -> preserved via com.xyauto.btmusic!
            "com.acloud.stub.extradio",   // Radio alias -> preserved via com.xyauto.radio!
            "com.deleted.app1",           // uninstalled non-QuickApp -> MUST remove
            "com.deleted.app2",           // uninstalled non-QuickApp -> MUST remove
            "com.deleted.app1"            // duplicate -> probed at most once
        )
        val probe: (String) -> Boolean = {
            pmProbeCount.incrementAndGet()
            false
        }

        @Suppress("UNCHECKED_CAST")
        val dead = findDead!!.invoke(null, pinned, installed, probe) as List<String>
        assertEquals(listOf("com.deleted.app1", "com.deleted.app2"), dead)
        assertEquals("QuickApp fallbacks in installedSet should skip PM IPC; dead pkgs probed once each", 2, pmProbeCount.get())

        // Also preserve ZLink alias when one of the 4 extended CarLink packages (com.carletter.car) is installed
        @Suppress("UNCHECKED_CAST")
        val deadWithCarLetter = findDead.invoke(
            null,
            listOf("com.zjinnova.zlink", "com.orphan.gone"),
            setOf("com.carletter.car"),
            { _: String -> false }
        ) as List<String>
        assertEquals(listOf("com.orphan.gone"), deadWithCarLetter)

        // When NO candidate of a QuickApp is installed, remove it cleanly
        @Suppress("UNCHECKED_CAST")
        val deadNoFallback = findDead.invoke(
            null,
            listOf("com.ovz.carscanner.rustore"),
            setOf("ru.yandex.yandexmaps"),
            { _: String -> false }
        ) as List<String>
        assertEquals(listOf("com.ovz.carscanner.rustore"), deadNoFallback)

        val rootSrc = readMainSource("java/tools/hulauncher/LacettiRoot.kt")
        assertTrue("LacettiRoot dead-pin pruner must use collectLatest", rootSrc.contains(".collectLatest"))
        assertTrue("LacettiRoot must batch dead pins via pruneDeadPinnedPackages", rootSrc.contains("pruneDeadPinnedPackages"))
    }

    // -------------------------------------------------------------------------
    // BUG-048: Right-edge swipeOpenModifier drains post-trigger Move/Up & clamps touchSlop <= 0f
    // -------------------------------------------------------------------------

    @Test
    fun bug048_swipeOpenDrawerDrainsPostTriggerEventsAndClampsNonPositiveTouchSlop() {
        val rootKtCls = Class.forName("tools.hulauncher.LacettiRootKt")
        val clampSlop = findMethod(rootKtCls, "computeEdgeInterceptSlopPx", 1)
        assertNotNull("LacettiRootKt.computeEdgeInterceptSlopPx must exist", clampSlop)
        val machineCls = runCatching { Class.forName("tools.hulauncher.RightEdgeDrawerGestureMachine") }.getOrNull()
        assertNotNull("RightEdgeDrawerGestureMachine must exist", machineCls)

        // 1. Non-positive & non-finite touchSlop values clamp safely > 0f
        for (badSlop in listOf(0f, -1f, -50f, Float.NaN, Float.NEGATIVE_INFINITY)) {
            val clamped = clampSlop!!.invoke(null, badSlop) as Float
            assertTrue("edgeInterceptSlop for $badSlop must be finite and >= 1f (got $clamped)", clamped.isFinite() && clamped >= 1f)
        }

        val ctor = machineCls!!.getDeclaredConstructor(
            Float::class.javaPrimitiveType,
            Float::class.javaPrimitiveType,
            Float::class.javaPrimitiveType,
            Float::class.javaPrimitiveType,
            Float::class.javaPrimitiveType,
            Float::class.javaPrimitiveType,
            Float::class.javaPrimitiveType
        ).apply { isAccessible = true }
        val step = findMethod(machineCls, "onPointerEvent", 5)!!

        // 2. Right-edge swipe with touchSlop = 0f triggers OpenDrawer AND drains/consumes post-trigger Move & Up
        val edgeMachine = ctor.newInstance(1270f, 300f, 1280f, 22f, 52f, 72f, 0f)
        val s1 = step.invoke(edgeMachine, 1255f, 300f, true, 1, false)!!
        assertEquals(true, readProperty(s1, "shouldConsume"))
        assertEquals(false, readProperty(s1, "triggeredDrawer"))
        assertEquals(false, readProperty(s1, "shouldBreak"))

        // Crosses 52px threshold -> triggers OpenDrawer, consumes, and DOES NOT break while finger still pressed!
        val sTrigger = step.invoke(edgeMachine, 1210f, 302f, true, 1, false)!!
        assertEquals(true, readProperty(sTrigger, "shouldConsume"))
        assertEquals(true, readProperty(sTrigger, "triggeredDrawer"))
        assertEquals("Must stay in loop draining remaining pointer events until Up/Cancel", false, readProperty(sTrigger, "shouldBreak"))

        // Post-trigger Move -> consumed, does NOT re-trigger OpenDrawer
        val sPostMove = step.invoke(edgeMachine, 1180f, 305f, true, 1, false)!!
        assertEquals(true, readProperty(sPostMove, "shouldConsume"))
        assertEquals(false, readProperty(sPostMove, "triggeredDrawer"))
        assertEquals(false, readProperty(sPostMove, "shouldBreak"))

        // Pointer Up -> consumed AND breaks cleanly
        val sUp = step.invoke(edgeMachine, 1180f, 305f, false, 0, false)!!
        assertEquals(true, readProperty(sUp, "shouldConsume"))
        assertEquals(false, readProperty(sUp, "triggeredDrawer"))
        assertEquals(true, readProperty(sUp, "shouldBreak"))

        // 3. Normal map pan outside right-edge zone (childConsumed=true) NEVER blocks or triggers
        val mapPanMachine = ctor.newInstance(500f, 300f, 1280f, 22f, 52f, 72f, 8f)
        val pan1 = step.invoke(mapPanMachine, 400f, 300f, true, 1, true)!!
        assertEquals(false, readProperty(pan1, "shouldConsume"))
        assertEquals(false, readProperty(pan1, "triggeredDrawer"))
    }

    // -------------------------------------------------------------------------
    // BUG-049: Delta calibration flushes syncLifetimeCounters, clamps Double overflow, guards lateinit
    // -------------------------------------------------------------------------

    @Test
    fun bug049_deltaCalibrationFlushesLifetimeCountersClampsDoubleOverflowAndGuardsLateinit() {
        val calcKm = findMethod(LacettiApp.Companion::class.java, "computeCalibratedKm", 4)
        assertNotNull("LacettiApp.Companion.computeCalibratedKm must exist", calcKm)

        // 1. Exact normal semantics preserved
        assertEquals(142_500.0, calcKm!!.invoke(LacettiApp.Companion, 10_000.0, 142_500.0, false, MaintenanceConfig.MAX_ODOMETER_KM) as Double, 1e-6)
        assertEquals(0.0, calcKm.invoke(LacettiApp.Companion, 10_000.0, -50.0, false, MaintenanceConfig.MAX_ODOMETER_KM) as Double, 1e-6)
        // 2. Large finite Double delta clamps cleanly instead of overflowing to +Infinity
        assertEquals(
            MaintenanceConfig.MAX_ODOMETER_KM,
            calcKm.invoke(LacettiApp.Companion, 150_000.0, Double.MAX_VALUE, true, MaintenanceConfig.MAX_ODOMETER_KM) as Double,
            1e-6
        )
        assertEquals(
            0.0,
            calcKm.invoke(LacettiApp.Companion, 150_000.0, -Double.MAX_VALUE, true, MaintenanceConfig.MAX_ODOMETER_KM) as Double,
            1e-6
        )
        assertNull(calcKm.invoke(LacettiApp.Companion, 10_000.0, Double.NaN, true, MaintenanceConfig.MAX_ODOMETER_KM))
        assertNull(calcKm.invoke(LacettiApp.Companion, 10_000.0, Double.POSITIVE_INFINITY, false, MaintenanceConfig.MAX_ODOMETER_KM))

        // 3. Uninitialized LacettiApp survives onTrimMemory (all levels) & onTerminate without UninitializedPropertyAccessException
        val freshApp = LacettiApp()
        for (level in listOf(
            ComponentCallbacks2.TRIM_MEMORY_COMPLETE,
            ComponentCallbacks2.TRIM_MEMORY_BACKGROUND,
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
            ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN,
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW
        )) {
            freshApp.onTrimMemory(level)
        }
        freshApp.onTerminate()

        // 4. Both calibrateOdometerKm and calibrateServiceDoneKm flush syncLifetimeCounters unconditionally (not gated by !isDelta)
        val appSrc = readMainSource("java/tools/hulauncher/LacettiApp.kt")
        assertFalse(
            "LacettiApp must NOT skip telemetryHub.syncLifetimeCounters() when isDelta==true",
            appSrc.contains("if (!isDelta) telemetryHub.syncLifetimeCounters()")
        )
    }

    // -------------------------------------------------------------------------
    // BUG-097: NativeMapView viewportTier derives reactively from (IntSize, density, compactMode)
    // -------------------------------------------------------------------------

    @Test
    fun bug097_nativeMapViewViewportTierDerivesReactivelyFromSizeDensityCompactMode() {
        val mapKtCls = Class.forName("tools.hulauncher.ui.map.NativeMapViewKt")
        val initialTierFn = findMethod(mapKtCls, "initialMapViewportTier", 1)
        assertNotNull("initialMapViewportTier must exist", initialTierFn)
        val initialCompact = initialTierFn!!.invoke(null, true) as MapViewportTier
        val resolvedCompact = resolveMapViewportTier(600f, 360f, compactMode = true)
        assertEquals(
            "initialMapViewportTier(true).pillSizeDp must align with resolveMapViewportTier (42dp, not 44dp)",
            resolvedCompact.pillSizeDp,
            initialCompact.pillSizeDp
        )

        val effectiveTierFn = findMethod(mapKtCls, "resolveEffectiveMapViewportTier", 4)
        assertNotNull("resolveEffectiveMapViewportTier(Int, Int, Float, Boolean) must exist", effectiveTierFn)

        // Same Box pixel size (640x400): changing compactMode false->true updates tier immediately
        val fullTier = effectiveTierFn!!.invoke(null, 640, 400, 1.0f, false) as MapViewportTier
        val compactTier = effectiveTierFn.invoke(null, 640, 400, 1.0f, true) as MapViewportTier
        assertTrue(fullTier.showSpeedBadge)
        assertFalse(compactTier.showSpeedBadge)
        assertEquals(48, fullTier.pillSizeDp)
        assertEquals(42, compactTier.pillSizeDp)

        // Same Box pixel size (640x400): changing display density 1.0f -> 2.0f shrinks dp height 400 -> 200
        val highDensityTier = effectiveTierFn.invoke(null, 640, 400, 2.0f, false) as MapViewportTier
        assertTrue("200dp height at density=2.0 must activate veryCompactHeight", highDensityTier.veryCompactHeight)
        assertEquals(42, highDensityTier.pillSizeDp)
        assertFalse("320dp width < 370dp must hide speed badge", highDensityTier.showSpeedBadge)

        // Unmeasured 0x0 falls back to initialMapViewportTier
        assertEquals(initialCompact, effectiveTierFn.invoke(null, 0, 0, 1.33f, true))
    }

    // -------------------------------------------------------------------------
    // BUG-098: MapCanvasEngine active-zoom invariant holds pinch zoom until snapTo completes
    // -------------------------------------------------------------------------

    @Test
    fun bug098_mapInteractionStateActiveZoomPreservesPinchZoomUntilSnapToCompletes() = runTest {
        val state = MapInteractionState(initialLat = 55.3549, initialLon = 86.0873, initialZoom = 16)
        val lockedRef = AtomicBoolean(false)
        val reported = mutableListOf<Int>()

        // 1. Pinch out by 0.5x (zoom 16 -> 15) while zoomAnim.value remains at 16f
        state.applyTransformGesture(
            panX = 0f, panY = 0f, zoomChange = 0.5f,
            carLat = 55.3549, carLon = 86.0873, bearingDeg = 0.0, tiltDeg = 0.0,
            density = 1.33f, manualZoomLockedRef = lockedRef, onManualZoom = { reported.add(it) }
        )
        assertEquals(15f, state.activeZoom(), 1e-3f)
        assertEquals(16f, state.zoomAnim.value, 1e-3f)

        // 2. Pinch ends (isPinchZoomActive=false), BEFORE zoomAnim.snapTo completes
        state.isPinchZoomActive = false

        val activeZoomFn = findMethod(MapInteractionState::class.java, "activeZoom", 0)
        assertNotNull("MapInteractionState.activeZoom() invariant must exist", activeZoomFn)
        assertEquals(
            "activeZoom() must keep returning 15f while pinch handoff is pending (no 1-frame snap-back to 16f!)",
            15f,
            activeZoomFn!!.invoke(state) as Float,
            1e-3f
        )

        // 3. Re-pinching during pending handoff MUST continue from 15f -> 14f (NOT snap back to 16f -> 15f!)
        state.applyTransformGesture(
            panX = 0f, panY = 0f, zoomChange = 0.5f,
            carLat = 55.3549, carLon = 86.0873, bearingDeg = 0.0, tiltDeg = 0.0,
            density = 1.33f, manualZoomLockedRef = lockedRef, onManualZoom = { reported.add(it) }
        )
        assertEquals("Re-pinch during pending handoff must step 15f -> 14f", 14f, state.activeZoom(), 1e-3f)
        state.isPinchZoomActive = false

        // 4. Completing pinch handoff snaps zoomAnim to 14f and releases pending handoff
        val completeFn = findMethod(MapInteractionState::class.java, "completePendingPinchHandoff")
        assertNotNull("MapInteractionState.completePendingPinchHandoff must exist", completeFn)
        // Invoke suspend handoff directly via Kotlin reflection / coroutine continuation
        val completeRes = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Any?> { cont ->
            completeFn!!.invoke(state, cont)
        }
        assertEquals(14f, state.zoomAnim.value, 1e-3f)
        assertEquals(14f, activeZoomFn.invoke(state) as Float, 1e-3f)
        assertEquals(false, readProperty(state, "pendingPinchHandoff"))
        assertNotNull(completeRes)
    }

    // -------------------------------------------------------------------------
    // UX-008: Day palette.danger & warning pass WCAG 2.1 AA (>=4.59:1) across all surfaces & 360 hues
    // -------------------------------------------------------------------------

    @Test
    fun ux008_dayPaletteDangerAndWarningPassWcagAaAcrossAllSurfacesBadgesAnd360Hues() {
        for (wallpaper in listOf(true, false)) {
            for (hue in 0 until 360) {
                val p = buildLacettiPalette(
                    isNight = false,
                    wallpaperEnabled = wallpaper,
                    accentHue = hue.toFloat(),
                    textTintMode = TextTintMode.DEFAULT,
                    textHue = 195f
                )
                val ctx = "day wp=$wallpaper hue=$hue"
                val baseSurfaces = listOf(
                    "cardBg" to p.cardBg,
                    "cardElevated" to p.cardElevated,
                    "background" to p.background,
                    "backgroundDeep" to p.backgroundDeep
                )
                for ((name, bg) in baseSurfaces) {
                    val dCr = wcagContrast(p.danger, bg)
                    assertTrue("Day danger on $name CR=$dCr < 4.59 ($ctx)", dCr >= 4.59)
                    val wCr = wcagContrast(p.warning, bg)
                    assertTrue("Day warning on $name CR=$wCr < 4.59 ($ctx)", wCr >= 4.59)

                    for (alpha in listOf(0.14f, 0.16f)) {
                        val dTinted = compositeOver(p.danger.copy(alpha = alpha), bg)
                        val dTintCr = wcagContrast(p.danger, dTinted)
                        assertTrue("Day danger on ${alpha * 100}% self-tint $name CR=$dTintCr < 4.59 ($ctx)", dTintCr >= 4.59)
                        val wTinted = compositeOver(p.warning.copy(alpha = alpha), bg)
                        val wTintCr = wcagContrast(p.warning, wTinted)
                        assertTrue("Day warning on ${alpha * 100}% self-tint $name CR=$wTintCr < 4.59 ($ctx)", wTintCr >= 4.59)
                    }

                    val accChip = compositeOver(p.accentSoft, bg)
                    assertTrue("Day danger on accentSoft@$name CR=${wcagContrast(p.danger, accChip)} < 4.59 ($ctx)", wcagContrast(p.danger, accChip) >= 4.59)
                    assertTrue("Day warning on accentSoft@$name CR=${wcagContrast(p.warning, accChip)} < 4.59 ($ctx)", wcagContrast(p.warning, accChip) >= 4.59)
                }
                assertTrue("Day onDanger@danger CR >= 4.50 ($ctx)", wcagContrast(p.onDanger, p.danger) >= 4.50)
                // Semantic red vs amber distinction preserved
                assertTrue("Day danger must remain strongly red ($ctx)", p.danger.red > p.danger.green * 3f)
                assertTrue("Day warning must remain distinctly amber/yellow-brown vs red ($ctx)", p.warning.green > p.danger.green * 1.8f)
            }
        }
        // Night mode legibility preserved
        val night = buildLacettiPalette(true, true, 205f, TextTintMode.DEFAULT, 195f)
        assertTrue(wcagContrast(night.danger, Color(0xFF1A2538)) >= 4.50)
        assertTrue(wcagContrast(night.warning, Color(0xFF1A2538)) >= 4.50)
    }

    // -------------------------------------------------------------------------
    // BUG-099: MapDrawScratch try/finally save/restore, cornerRadiusPx clipCache, finite density/haze
    // -------------------------------------------------------------------------

    @Test
    fun bug099_mapDrawScratchGuardsSaveRestoreClipCornerRadiusAndNonFiniteDensityHaze() {
        val scratch = MapDrawScratch()
        val colors = MapPaletteColors(
            bg = Color.Black,
            gridArgb = 0x223B5374,
            beamArgb = 0x3300AACC,
            haloArgb = 0x4400AACC,
            chevronArgb = 0xFF00AACC.toInt(),
            horizonTopArgb = 0xDD070C15.toInt(),
            horizonColors = intArrayOf(0xDD070C15.toInt(), 0x44070C15, 0)
        )
        val interaction = MapInteractionState(55.3549, 86.0873, 16)
        val stubTileRepo = allocateStub(TileRepository::class.java)
        val routeRenderer = MapRouteOverlayRenderer(1f)

        // 1. Outer & inner native.save()/restore() balanced even when Canvas throws mid-frame
        class ThrowingBalanceCanvas(
            private val throwOnClip: Boolean = false,
            private val throwOnConcat: Boolean = false,
            private val throwOnDrawPath: Boolean = false
        ) : Canvas() {
            var saves = 0
            var restores = 0
            override fun save(): Int = ++saves
            override fun restore() { restores++ }
            override fun clipPath(path: Path): Boolean {
                if (throwOnClip) throw IllegalStateException("forced-clip-fail")
                return true
            }
            override fun concat(matrix: Matrix?) {
                if (throwOnConcat) throw IllegalStateException("forced-concat-fail")
            }
            override fun drawPath(path: Path, paint: Paint) {
                if (throwOnDrawPath) throw IllegalStateException("forced-chevron-fail")
            }
        }

        val outerCanvas = ThrowingBalanceCanvas(throwOnClip = true)
        runCatching {
            scratch.drawMapFrame(
                native = outerCanvas, w = 400f, h = 300f, density = 1.33f, cornerRadiusPx = 22f, hazeHeightPx = 40f,
                carLat = 55.3549, carLon = 86.0873, interaction = interaction, rawBearing = 0f, rawTilt = 0f, rawAnchorY = 0.52f,
                tileRepository = stubTileRepo, routeRenderer = routeRenderer, activeRoute = ActiveRouteState.Idle,
                isNight = true, colors = colors
            )
        }
        assertEquals("Outer save()/restore() leaked on exception", outerCanvas.saves, outerCanvas.restores)
        assertTrue("Expected outer save() to execute", outerCanvas.saves >= 1)

        val innerCanvas = ThrowingBalanceCanvas(throwOnConcat = true)
        runCatching {
            scratch.drawMapFrame(
                native = innerCanvas, w = 400f, h = 300f, density = 1.33f, cornerRadiusPx = 22f, hazeHeightPx = 40f,
                carLat = 55.3549, carLon = 86.0873, interaction = interaction, rawBearing = 0f, rawTilt = 0f, rawAnchorY = 0.52f,
                tileRepository = stubTileRepo, routeRenderer = routeRenderer, activeRoute = ActiveRouteState.Idle,
                isNight = true, colors = colors
            )
        }
        assertEquals("Nested save()/restore() leaked on exception", innerCanvas.saves, innerCanvas.restores)
        assertTrue("Expected nested save() calls", innerCanvas.saves >= 2)

        val chevronCanvas = ThrowingBalanceCanvas(throwOnDrawPath = true)
        val drawChevronFn = findMethod(MapDrawScratch::class.java, "drawCarChevron", 6)!!
        runCatching {
            drawChevronFn.invoke(scratch, chevronCanvas, 200f, 150f, 0f, false, colors)
        }
        assertEquals("Chevron save()/restore() leaked on exception", chevronCanvas.saves, chevronCanvas.restores)

        // 2. clipCache tracks cornerRadiusPx changes at constant (w, h) and guards negative/NaN cornerRadiusPx
        val prepClipFn = findMethod(MapDrawScratch::class.java, "prepareClipPath", 3)!!
        val rebuiltFirst = prepClipFn.invoke(scratch, 400f, 300f, 22f)
        assertEquals("prepareClipPath must rebuild on first (w,h,r) and return Boolean=true", true, rebuiltFirst)
        assertEquals("Identical (w,h,r) should hit clipCache", false, prepClipFn.invoke(scratch, 400f, 300f, 22f))
        assertEquals("Changed cornerRadiusPx at constant (w,h) MUST invalidate clipCache", true, prepClipFn.invoke(scratch, 400f, 300f, 8f))
        assertEquals("NaN cornerRadiusPx sanitizes safely to 0f", true, prepClipFn.invoke(scratch, 400f, 300f, Float.NaN))
        assertEquals("Negative cornerRadiusPx clamps to 0f (matching previous sanitized 0f)", false, prepClipFn.invoke(scratch, 400f, 300f, -12f))

        // 3. NaN / non-finite density and hazeHeightPx never throw IllegalArgumentException
        val drawHazeFn = findMethod(MapDrawScratch::class.java, "drawHorizonHaze", 6)!!
        val safeCanvas = ThrowingBalanceCanvas()
        for (badHaze in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, -10f, 0f)) {
            drawHazeFn.invoke(scratch, safeCanvas, 400f, badHaze, 30f, colors.horizonTopArgb, colors.horizonColors)
        }
        val sanitizeDensityFn = findMethod(MapDrawScratch::class.java, "sanitizeDensity", 1)
        assertNotNull("MapDrawScratch.sanitizeDensity(Float) must exist", sanitizeDensityFn)
        assertEquals(1f, sanitizeDensityFn!!.invoke(scratch, Float.NaN) as Float, 1e-4f)
        assertEquals(1f, sanitizeDensityFn.invoke(scratch, Float.POSITIVE_INFINITY) as Float, 1e-4f)
        assertEquals(1.5f, sanitizeDensityFn.invoke(scratch, 3.0f) as Float, 1e-4f)
    }

    // -------------------------------------------------------------------------
    // BUG-100: NativeMapView remember keys on telemetryFlow/interaction & dashboardActive gate
    // -------------------------------------------------------------------------

    @Test
    fun bug100_nativeMapViewKeysRememberOnTelemetryFlowAndGatesPendingZoomOnDashboardActive() {
        val mapKtCls = Class.forName("tools.hulauncher.ui.map.NativeMapViewKt")
        val shouldRunFn = findMethod(mapKtCls, "shouldRunPendingZoomTimeout", 3)
        assertNotNull("shouldRunPendingZoomTimeout(Int, Int, Boolean) must exist", shouldRunFn)

        // Gated OFF when dashboardActive == false
        assertEquals(false, shouldRunFn!!.invoke(null, 14, 16, false))
        // Runs when dashboardActive == true and pending differs from autoZoom
        assertEquals(true, shouldRunFn.invoke(null, 14, 16, true))
        // Skips when no pending target (< 0) or already converged
        assertEquals(false, shouldRunFn.invoke(null, -1, 16, true))
        assertEquals(false, shouldRunFn.invoke(null, 16, 16, true))

        val mapSrc = readMainSource("java/tools/hulauncher/ui/map/NativeMapView.kt")
        assertTrue("bearingAnim must be keyed on telemetryFlow", mapSrc.contains("val bearingAnim = remember(telemetryFlow)"))
        assertTrue("interaction must be keyed on telemetryFlow", mapSrc.contains("val interaction = remember(telemetryFlow)"))
        assertTrue("onZoomIn must be keyed on interaction", mapSrc.contains("val onZoomIn: () -> Unit = remember(interaction)"))
        assertTrue("onZoomOut must be keyed on interaction", mapSrc.contains("val onZoomOut: () -> Unit = remember(interaction)"))
        assertTrue("onRecenter must be keyed on interaction", mapSrc.contains("val onRecenter: () -> Unit = remember(interaction)"))
        assertTrue("onToggle3D must be keyed on interaction", mapSrc.contains("val onToggle3D: () -> Unit = remember(interaction)"))
        assertTrue(
            "pendingZoomTarget LaunchedEffect must key on dashboardActive",
            Regex("""LaunchedEffect\([^)]*pendingZoomTarget[^)]*dashboardActive[^)]*\)""").containsMatchIn(mapSrc)
        )
    }

    // -------------------------------------------------------------------------
    // BUG-101: Post-pinch panning exempt from 12px deadband & 1.5s pinch cooldown / single-finger clear
    // -------------------------------------------------------------------------

    @Test
    fun bug101_postPinchPanningExemptsActivePanFrom12pxDeadbandAndExpiresPinchAt1500ms() {
        // 1. Already panning while isPinchZoomActive=true uses normal 2px threshold (panDistSq=25f > 4f), NOT 144f!
        assertTrue(
            "Active pan (5px/frame -> distSq=25) MUST NOT freeze under 12px pinch deadband",
            shouldEnterPanOnTransform(panDistSq = 25f, didZoom = false, isUserPanning = true, isPinchZoomActive = true)
        )
        assertFalse(
            "Sub-2px jitter still filtered while panning",
            shouldEnterPanOnTransform(panDistSq = 3f, didZoom = false, isUserPanning = true, isPinchZoomActive = true)
        )
        // 2. Two-finger pinch gesture still prevents accidental pan jitter when NOT yet panning
        assertFalse(
            "Pinch zoom step must not accidentally enter pan",
            shouldEnterPanOnTransform(panDistSq = 100f, didZoom = true, isUserPanning = false, isPinchZoomActive = true)
        )
        assertFalse(
            "Post-pinch 10px jitter before panning still respects 12px deadband",
            shouldEnterPanOnTransform(panDistSq = 100f, didZoom = false, isUserPanning = false, isPinchZoomActive = true)
        )

        // 3. Single-finger pan immediately clears isPinchZoomActive while preserving panning
        val state = MapInteractionState(55.3549, 86.0873, 16)
        val lockedRef = AtomicBoolean(false)
        state.applyTransformGesture(0f, 0f, 1.4f, 55.3549, 86.0873, 0.0, 0.0, 1.33f, lockedRef) {}
        assertTrue(state.isPinchZoomActive)
        // Single-finger pan (> 12px) clears isPinchZoomActive immediately
        state.applyTransformGesture(20f, 0f, 1f, 55.3549, 86.0873, 0.0, 0.0, 1.33f, lockedRef) {}
        assertTrue(state.isUserPanning)
        assertFalse("Single-finger pan must clear isPinchZoomActive", state.isPinchZoomActive)

        // 4. Independent 1.5s pinch expiry while 10s pan window remains active
        val mapKtCls = Class.forName("tools.hulauncher.ui.map.NativeMapViewKt")
        val timeoutFn = findMethod(mapKtCls, "computeInteractionTimeoutAction", 5)
        assertNotNull("computeInteractionTimeoutAction must exist", timeoutFn)
        // At t=2_000L: lastPinch=200L (1.8s elapsed >= 1.5s), lastPan=1_500L (0.5s < 10s) -> expire pinch ONLY!
        val pinchExpired = timeoutFn!!.invoke(null, true, true, 2_000L, 1_500L, 200L) as Pair<*, *>
        assertEquals("EXPIRE_PINCH_ONLY", pinchExpired.first.toString())
        // At t=12_000L: lastPan=1_500L (10.5s >= 10s) -> recenter all!
        val panExpired = timeoutFn.invoke(null, true, false, 12_000L, 1_500L, 200L) as Pair<*, *>
        assertEquals("RECENTER_ALL", panExpired.first.toString())
    }

    // -------------------------------------------------------------------------
    // BUG-102: Deterministic sub-0.25 deg settling in NativeMapView.animateBearingStep
    // -------------------------------------------------------------------------

    @Test
    fun bug102_animateBearingStepCapturesWasRunningBeforeCancelDeterministically() = runTest(StandardTestDispatcher()) {
        val dispCls = runCatching { Class.forName("tools.hulauncher.ui.map.BearingStepDispatcher") }.getOrNull()
        assertNotNull("BearingStepDispatcher must exist in tools.hulauncher.ui.map", dispCls)

        val bearingAnim = Animatable(initialValue = 0f, visibilityThreshold = 0.25f)
        val springSpec = spring<Float>(stiffness = Spring.StiffnessLow, visibilityThreshold = 0.25f)
        val animScope = CoroutineScope(coroutineContext + Job() + TestMonotonicFrameClock())
        try {
            val dispatcher = dispCls!!.getDeclaredConstructor(
                CoroutineScope::class.java,
                Animatable::class.java,
                androidx.compose.animation.core.SpringSpec::class.java
            ).apply { isAccessible = true }.newInstance(animScope, bearingAnim, springSpec)
            val submit = findMethod(dispCls, "submitTarget", 1)!!

            // 1. Large turn (>= 0.25 deg) starts smooth spring animation (does NOT snap immediately)
            submit.invoke(dispatcher, 90.0)
            advanceTimeBy(32L)
            runCurrent()
            val midValue = bearingAnim.value
            assertTrue("Large turn must animate smoothly mid-flight (midValue=$midValue)", midValue > 0f && midValue < 89f)
            assertTrue("Bearing animation should be running mid-flight", bearingAnim.isRunning)

            // 2. While running, deliver a sub-0.25 deg target relative to current midValue -> MUST snap deterministically!
            val fineTarget = midValue.toDouble() + 0.12
            submit.invoke(dispatcher, fineTarget)
            runCurrent()
            assertEquals(
                "Sub-0.25 deg update while animation was running must deterministically snapTo(target)",
                fineTarget.toFloat(),
                bearingAnim.value,
                1e-3f
            )
            assertFalse("After snapTo settling, animation must no longer be running", bearingAnim.isRunning)

            // 3. When idle (not running), sub-0.25 deg micro-jitter does NOT snap or move bearingAnim
            val settledVal = bearingAnim.value
            submit.invoke(dispatcher, settledVal.toDouble() + 0.10)
            runCurrent()
            assertEquals("Idle sub-0.25 deg micro-jitter must be ignored", settledVal, bearingAnim.value, 1e-4f)
        } finally {
            animScope.coroutineContext[Job]?.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // BUG-107: Process-scoped System Auto-Brightness updates in background apps
    // -------------------------------------------------------------------------

    @Test
    fun bug107_processScopedAutoBrightnessUpdatesInBackgroundAndSkipsIpcWhenDisabled() = runTest(StandardTestDispatcher()) {
        val runnerCls = runCatching { Class.forName("tools.hulauncher.ProcessAutoBrightnessRunner") }.getOrNull()
        assertNotNull("ProcessAutoBrightnessRunner must exist in LacettiApp.kt", runnerCls)

        val canWrite = AtomicBoolean(true)
        val canWriteChecks = AtomicInteger(0)
        val writtenValues = mutableListOf<Int>()
        val runner = runnerCls!!.getDeclaredConstructor(Function0::class.java, Function1::class.java)
            .apply { isAccessible = true }
            .newInstance(
                { canWriteChecks.incrementAndGet(); canWrite.get() },
                { v: Int -> writtenValues.add(v); true }
            )
        val startFn = findMethod(runnerCls, "start", 4)!!

        // Noon in Kemerovo (UTC+7): 2026-06-15 06:00 UTC = 13:00 local -> Solar DAY
        val noonEpochMin = ZonedDateTime.of(2026, 6, 15, 6, 0, 0, 0, ZoneOffset.UTC).toEpochSecond() / 60L
        val prefsFlow = MutableStateFlow(
            LauncherPrefs(
                themeOverride = ThemeOverrideMode.AUTO,
                autoBrightness = AutoBrightnessConfig(enabled = false, dayPercent = 85, nightPercent = 25)
            )
        )
        val teleFlow = MutableStateFlow(TelemetryState(lat = 55.3549, lon = 86.0873, canHeadlightsOn = null))
        val clockFlow = MutableStateFlow(ClockTick(minuteEpoch = noonEpochMin, zoneId = "Asia/Krasnoyarsk"))

        val job = startFn.invoke(runner, this, prefsFlow, teleFlow, clockFlow) as Job
        try {
            runCurrent()
            // 1. Disabled -> 0 Settings IPC checks/writes even when CAN headlights toggle
            teleFlow.value = teleFlow.value.copy(canHeadlightsOn = true)
            runCurrent()
            assertEquals("Disabled autoBrightness must run 0 WRITE_SETTINGS checks", 0, canWriteChecks.get())
            assertTrue("Disabled autoBrightness must perform 0 writes", writtenValues.isEmpty())

            // 2. Enable autoBrightness while WRITE_SETTINGS not granted -> 0 writes
            canWrite.set(false)
            prefsFlow.value = prefsFlow.value.copy(
                autoBrightness = AutoBrightnessConfig(enabled = true, dayPercent = 85, nightPercent = 25)
            )
            runCurrent()
            assertTrue("Without WRITE_SETTINGS must perform 0 system writes", writtenValues.isEmpty())

            // 3. Grant WRITE_SETTINGS & switch headlights OFF (Solar Day 85% -> 217) then ON (Night 25% -> 64)
            canWrite.set(true)
            teleFlow.value = teleFlow.value.copy(canHeadlightsOn = false)
            runCurrent()
            assertEquals(listOf(217), writtenValues)

            // Duplicate minute tick still in Day -> 0 redundant writes
            clockFlow.value = ClockTick(minuteEpoch = noonEpochMin + 1L, zoneId = "Asia/Krasnoyarsk")
            runCurrent()
            assertEquals("Unchanged brightness value must not trigger redundant IPC", listOf(217), writtenValues)

            // Headlights ON in background app (Yandex Maps / ZLink) -> immediately writes Night 25% (64)
            teleFlow.value = teleFlow.value.copy(canHeadlightsOn = true)
            runCurrent()
            assertEquals(listOf(217, 64), writtenValues)
        } finally {
            job.cancel()
        }

        val appSrc = readMainSource("java/tools/hulauncher/LacettiApp.kt")
        assertTrue("LacettiApp must start process-scoped auto-brightness collector", appSrc.contains("ProcessAutoBrightnessRunner"))
        assertFalse("LacettiApp must never hold Activity Window references", appSrc.contains("android.view.Window"))
    }

    // -------------------------------------------------------------------------
    // BUG-108: NightHighwayOverlay OBD demand polls VEHICLE_SPEED without fake SPEEDOMETER
    // -------------------------------------------------------------------------

    @Test
    fun bug108_nightHighwayObdDemandPollsVehicleSpeedWithoutSpuriousSpeedoSubMetric() {
        val computePids = findMethod(LacettiApp.Companion::class.java, "computeAppRequestedObdPids", 2)
        assertNotNull("LacettiApp.Companion.computeAppRequestedObdPids must exist", computePids)

        // Hide SPEEDOMETER & OBD_GAUGES & TRIP_COMPUTER; configure speedoSubMetric = OBD_DIST_DTC
        val hiddenSlots = WidgetLayoutEngine.defaultSlotsFor(LauncherSkin.AMBIENT_HORIZON).map { slot ->
            if (slot.type == WidgetType.SPEEDOMETER || slot.type == WidgetType.OBD_GAUGES || slot.type == WidgetType.TRIP_COMPUTER) {
                slot.copy(visible = false)
            } else {
                slot
            }
        }
        val obdSpeedPrefs = LauncherPrefs(
            skin = LauncherSkin.AMBIENT_HORIZON,
            slotsBySkin = mapOf(LauncherSkin.AMBIENT_HORIZON to hiddenSlots),
            widgetPrefs = WidgetPrefs(
                speedSource = SpeedSource.OBD_WITH_GPS_FALLBACK,
                speedoSubMetric = SpeedoSubMetric.OBD_DIST_DTC
            ),
            safetyAlerts = SafetyAlertsConfig(
                overspeedChimeEnabled = false,
                fatigueIntervalMinutes = 0,
                hideEditControlsWhileDriving = false
            )
        )

        @Suppress("UNCHECKED_CAST")
        val nightPids = computePids!!.invoke(LacettiApp.Companion, obdSpeedPrefs, true) as Set<ObdPid>
        assertTrue("NightHighwayOverlay with OBD speedSource must poll VEHICLE_SPEED", ObdPid.VEHICLE_SPEED in nightPids)
        assertFalse(
            "NightHighwayOverlay must NOT spuriously poll unrendered speedoSubMetric DIST_SINCE_DTC",
            ObdPid.DIST_SINCE_DTC in nightPids
        )

        // GPS speedSource on NightHighwayOverlay polls neither VEHICLE_SPEED nor DIST_SINCE_DTC
        val gpsSpeedPrefs = obdSpeedPrefs.copy(
            widgetPrefs = obdSpeedPrefs.widgetPrefs.copy(speedSource = SpeedSource.GPS)
        )
        @Suppress("UNCHECKED_CAST")
        val gpsNightPids = computePids.invoke(LacettiApp.Companion, gpsSpeedPrefs, true) as Set<ObdPid>
        assertFalse(ObdPid.VEHICLE_SPEED in gpsNightPids)
        assertFalse(ObdPid.DIST_SINCE_DTC in gpsNightPids)

        val appSrc = readMainSource("java/tools/hulauncher/LacettiApp.kt")
        assertFalse(
            "LacettiApp must not inject fake WidgetType.SPEEDOMETER for includeNightHighway",
            appSrc.contains("visibleWidgets.add(WidgetType.SPEEDOMETER)")
        )
    }

    // -------------------------------------------------------------------------
    // LEGAL-001: Visible OSM/ODbL attribution on NativeMapView, strings.xml, licenses & MBTiles
    // -------------------------------------------------------------------------

    @Test
    fun legal001_mapSurfaceStringsXmlLicensesAndMbtilesContainOsmOdblAttribution() {
        val ctrlKtCls = Class.forName("tools.hulauncher.ui.map.MapOverlayControlsKt")
        val labelFn = findMethod(ctrlKtCls, "resolveMapAttributionLabel", 2)
        assertNotNull("MapOverlayControlsKt.resolveMapAttributionLabel(Boolean, Boolean) must exist", labelFn)

        val fullLabel = labelFn!!.invoke(null, false, true) as String
        assertEquals("© OpenStreetMap contributors (ODbL)", fullLabel)
        val compactLabel = labelFn.invoke(null, true, false) as String
        assertTrue("Compact attribution must retain © OpenStreetMap & ODbL: '$compactLabel'",
            compactLabel.contains("© OpenStreetMap") && compactLabel.contains("ODbL"))

        val mapSrc = readMainSource("java/tools/hulauncher/ui/map/NativeMapView.kt")
        assertTrue("NativeMapView must render MapOsmAttributionChip on map surface", mapSrc.contains("MapOsmAttributionChip"))

        val stringsXml = readMainSource("res/values/strings.xml")
        assertTrue("strings.xml must declare osm_map_attribution with OpenStreetMap ODbL",
            stringsXml.contains("osm_map_attribution") && stringsXml.contains("OpenStreetMap") && stringsXml.contains("ODbL"))

        val licensesTxt = readMainSource("assets/legal/OPEN_SOURCE_LICENSES.txt")
        assertTrue("OPEN_SOURCE_LICENSES.txt must point to https://www.openstreetmap.org/copyright",
            licensesTxt.contains("https://www.openstreetmap.org/copyright"))

        // Verify bundled siberia_base.mbtiles metadata contains 'attribution' row with OpenStreetMap ODbL
        val mbtilesFile = File(resolveAppDir(), "src/main/assets/map/siberia_base.mbtiles")
        assertTrue("siberia_base.mbtiles must exist", mbtilesFile.isFile)
        DriverManager.getConnection("jdbc:sqlite:${mbtilesFile.absolutePath}").use { conn ->
            conn.createStatement().use { st ->
                st.executeQuery("SELECT value FROM metadata WHERE name = 'attribution'").use { rs ->
                    assertTrue("siberia_base.mbtiles metadata must contain attribution row", rs.next())
                    val attr = rs.getString(1)
                    assertTrue("MBTiles attribution must credit OpenStreetMap ODbL (got: '$attr')",
                        attr.contains("OpenStreetMap") && attr.contains("ODbL"))
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // LEGAL-005: API 31+ OBD toggle requests BLUETOOTH_CONNECT only (never SCAN), preserves Pie API 28
    // -------------------------------------------------------------------------

    @Test
    fun legal005_togglingObdOnApi31RequestsOnlyBluetoothConnectAndShowsDeniedCueWithoutBreakingApi28() {
        val buildReq = findMethod(ObdBluetoothPermissionPolicy::class.java, "buildBluetoothConnectRequestPermissions", 3)
        assertNotNull("ObdBluetoothPermissionPolicy.buildBluetoothConnectRequestPermissions must exist", buildReq)
        val resolveRes = findMethod(ObdBluetoothPermissionPolicy::class.java, "resolvePermissionResultAction", 3)
        assertNotNull("ObdBluetoothPermissionPolicy.resolvePermissionResultAction must exist", resolveRes)

        // API 31+ toggle ON without grant -> requests ONLY BLUETOOTH_CONNECT (never BLUETOOTH_SCAN!)
        @Suppress("UNCHECKED_CAST")
        val req31 = buildReq!!.invoke(ObdBluetoothPermissionPolicy, Build.VERSION_CODES.S, true, false) as List<String>
        assertEquals(listOf(Manifest.permission.BLUETOOTH_CONNECT), req31)
        assertFalse("Must never request BLUETOOTH_SCAN", req31.any { it.contains("BLUETOOTH_SCAN") })

        // API 31+ already granted or disabled -> empty list
        @Suppress("UNCHECKED_CAST")
        assertTrue((buildReq.invoke(ObdBluetoothPermissionPolicy, Build.VERSION_CODES.S, true, true) as List<String>).isEmpty())
        @Suppress("UNCHECKED_CAST")
        assertTrue((buildReq.invoke(ObdBluetoothPermissionPolicy, Build.VERSION_CODES.S, false, false) as List<String>).isEmpty())

        // Android 9 Pie (API 28) -> never requests BLUETOOTH_CONNECT & preserves activation
        @Suppress("UNCHECKED_CAST")
        assertTrue((buildReq.invoke(ObdBluetoothPermissionPolicy, Build.VERSION_CODES.P, true, false) as List<String>).isEmpty())
        assertTrue(ObdBluetoothPermissionPolicy.hasBluetoothConnectPermission(Build.VERSION_CODES.P, granted = false))

        // Grant outcome -> starts OBD immediately with no error notice
        val grantedAct = resolveRes!!.invoke(ObdBluetoothPermissionPolicy, Build.VERSION_CODES.S, true, true)!!
        assertEquals(true, readProperty(grantedAct, "shouldEnableObd"))
        assertEquals(true, readProperty(grantedAct, "shouldResumeObd"))
        assertEquals(true, readProperty(grantedAct, "shouldSyncDemand"))
        assertNull(readProperty(grantedAct, "deniedNoticeRu"))

        // Denial outcome -> keeps OBD disabled & returns concise Russian rationale/status cue
        val deniedAct = resolveRes.invoke(ObdBluetoothPermissionPolicy, Build.VERSION_CODES.S, false, true)!!
        assertEquals(false, readProperty(deniedAct, "shouldEnableObd"))
        assertEquals(false, readProperty(deniedAct, "shouldResumeObd"))
        val notice = readProperty(deniedAct, "deniedNoticeRu") as? String
        assertTrue("Denial cue must explain Bluetooth permission in Russian (got: '$notice')",
            !notice.isNullOrBlank() && notice.contains("Bluetooth", ignoreCase = true))

        // MainActivity never references BLUETOOTH_SCAN
        val mainSrc = readMainSource("java/tools/hulauncher/MainActivity.kt")
        assertFalse("MainActivity must never request BLUETOOTH_SCAN", mainSrc.contains("BLUETOOTH_SCAN"))
    }

    // -------------------------------------------------------------------------
    // HW-001: Drive-Lock suppresses edit mode, pickers, builder mutations & text entry while moving
    // -------------------------------------------------------------------------

    @Test
    fun hw001_driveLockSuppressesEditPickersLayoutAndTextMutationsWhileKeepingDrivingControlsResponsive() {
        val policyCls = runCatching { Class.forName("tools.hulauncher.DriveLockPolicy") }.getOrNull()
        assertNotNull("DriveLockPolicy must exist in LacettiRoot.kt", policyCls)
        val instance = policyCls!!.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)
        val dashBlocked = findMethod(policyCls, "isDashboardActionBlocked", 3)!!
        val custBlocked = findMethod(policyCls, "isCustomizerActionBlocked", 3)!!
        val placesBlocked = findMethod(policyCls, "isSavedPlacesMutationBlocked", 1)!!
        val resolveTab = findMethod(policyCls, "resolveCustomizerInitialTab", 2)!!
        val noticeField = policyCls.getDeclaredField("NOTICE_RU").apply { isAccessible = true }.get(instance) as String
        assertTrue("Drive-Lock notice must contain 'Только на стоянке' (got: '$noticeField')", noticeField.contains("Только на стоянке"))

        // 1. Blocked Dashboard actions while moving (driveLockActive = true)
        val blockedDash = listOf(
            DashboardAction.ToggleEditMode,
            DashboardAction.EditLayout(LayoutCommand.Toggle(WidgetType.WEATHER)),
            DashboardAction.OpenPinPicker,
            DashboardAction.OpenWidgetPicker(WidgetPickerTarget.ObdGauges(0)),
            DashboardAction.OpenWidgetPicker(WidgetPickerTarget.TripComputer(0, 0)),
            DashboardAction.OpenWidgetPicker(WidgetPickerTarget.Speedometer),
            DashboardAction.OpenWidgetPicker(WidgetPickerTarget.QuickActions(0)),
            DashboardAction.OpenWidgetPicker(WidgetPickerTarget.Weather),
            DashboardAction.PickAppWidget,
            DashboardAction.ReplaceAppWidget,
            DashboardAction.ClearAppWidget
        )
        for (act in blockedDash) {
            assertEquals("Dashboard $act must be blocked under Drive-Lock", true, dashBlocked.invoke(instance, act, true, false))
            assertEquals("Dashboard $act must be allowed when parked", false, dashBlocked.invoke(instance, act, false, false))
        }
        // Exiting edit mode (isCurrentlyEditing=true) is always allowed
        assertEquals(false, dashBlocked.invoke(instance, DashboardAction.ToggleEditMode, true, true))

        // 2. Driving-safe Dashboard controls MUST stay responsive while moving
        val safeDash = listOf(
            DashboardAction.ManualZoom(15),
            DashboardAction.ClearRoute,
            DashboardAction.OpenActiveRouteInYandex,
            DashboardAction.PrevTrack,
            DashboardAction.PlayPause,
            DashboardAction.NextTrack,
            DashboardAction.RadioStep(+1),
            DashboardAction.RadioSeek(true),
            DashboardAction.RadioPresetSelect(1023),
            DashboardAction.RadioTogglePlay,
            DashboardAction.ToggleDayNight,
            DashboardAction.ResetDayNightAuto,
            DashboardAction.EnterNightHighway,
            DashboardAction.OpenDrawer,
            DashboardAction.OpenQuickApp(QuickApp.YANDEX_MAPS),
            DashboardAction.LaunchPackage("ru.yandex.yandexmaps"),
            DashboardAction.OpenSavedPlaces,
            DashboardAction.RouteToHomePlace
        )
        for (act in safeDash) {
            assertEquals("Driving-safe $act must stay responsive under Drive-Lock", false, dashBlocked.invoke(instance, act, true, false))
        }

        // 3. Blocked Customizer builder & text/keypad actions while moving
        val blockedCust = listOf(
            CustomizerAction.EditLayout(LayoutCommand.ResetToDefault),
            CustomizerAction.ToggleEditMode,
            CustomizerAction.PickAppWidget,
            CustomizerAction.ClearAppWidget,
            CustomizerAction.System(SystemTabAction.SetVehicleName("Lacetti")),
            CustomizerAction.System(SystemTabAction.SetExactOdometerKm(150_000.0)),
            CustomizerAction.System(SystemTabAction.AdjustOdometerKm(500.0)),
            CustomizerAction.System(SystemTabAction.SetMaintenanceDoneKm(MaintenanceItemKind.OIL, 1_000.0)),
            CustomizerAction.System(SystemTabAction.AdjustServiceDoneKm(100.0)),
            CustomizerAction.System(SystemTabAction.SetMaintenanceIntervalKm(MaintenanceItemKind.OIL, 7_500)),
            CustomizerAction.System(SystemTabAction.SetServiceIntervalHours(250)),
            CustomizerAction.System(SystemTabAction.SetOsagoExpiryEpochDay(20_500L))
        )
        for (act in blockedCust) {
            assertEquals("Customizer $act must be blocked under Drive-Lock", true, custBlocked.invoke(instance, act, true, false))
            assertEquals("Customizer $act must be allowed when parked", false, custBlocked.invoke(instance, act, false, false))
        }
        // Day/night toggle in Customizer remains responsive while moving
        assertEquals(false, custBlocked.invoke(instance, CustomizerAction.SelectThemeOverride(ThemeOverrideMode.NIGHT), true, false))
        assertEquals(true, placesBlocked.invoke(instance, true))
        assertEquals(false, placesBlocked.invoke(instance, false))
        // WidgetsBuilderTab (index 1) redirected when driving
        assertEquals(0, resolveTab.invoke(instance, 1, true))
        assertEquals(1, resolveTab.invoke(instance, 1, false))

        val rootSrc = readMainSource("java/tools/hulauncher/LacettiRoot.kt")
        assertTrue("LacettiRoot must enforce DriveLockPolicy", rootSrc.contains("DriveLockPolicy"))
        assertTrue("LacettiRoot must hide soft keyboard when Drive-Lock activates", rootSrc.contains("LocalSoftwareKeyboardController"))
    }

    // -------------------------------------------------------------------------
    // UX-013: GalaRadio teardown on ZLink launch + CarLetter/AutoKit/SpeedPlay/CarbitLink packages
    // -------------------------------------------------------------------------

    @Test
    fun ux013_zlinkLaunchTriggersGalaRadioTeardownAndResolvesAll7CarLinkPackages() {
        val isZlinkFn = findMethod(LacettiApp.Companion::class.java, "isZLinkPackage", 1)
        assertNotNull("LacettiApp.Companion.isZLinkPackage must exist", isZlinkFn)
        val labelFn = findMethod(LacettiApp.Companion::class.java, "resolveZLinkLabel", 1)
        assertNotNull("LacettiApp.Companion.resolveZLinkLabel must exist", labelFn)
        val execQuickFn = findMethod(LacettiApp.Companion::class.java, "executeQuickAppLaunch", 7)
        assertNotNull("LacettiApp.Companion.executeQuickAppLaunch must exist", execQuickFn)
        val execPkgFn = findMethod(LacettiApp.Companion::class.java, "executePackageLaunch", 8)
        assertNotNull("LacettiApp.Companion.executePackageLaunch must exist", execPkgFn)

        val expectedLabels = mapOf(
            "com.zjinnova.zlink" to "ZLink",
            "com.zjinnova.zlink5" to "ZLink",
            "com.carlink.e" to "ZLink",
            "com.carletter.car" to "CarLink",
            "cn.manstep.phonemirrorBox" to "AutoKit",
            "com.suding.speedplay" to "SpeedPlay",
            "net.easyconn" to "CarbitLink"
        )
        assertEquals(7, expectedLabels.size)
        for ((pkg, expectedLabel) in expectedLabels) {
            assertEquals("Package $pkg must resolve as ZLink", true, isZlinkFn!!.invoke(LacettiApp.Companion, pkg))
            assertEquals("Friendly label mismatch for $pkg", expectedLabel, labelFn!!.invoke(LacettiApp.Companion, pkg))
        }
        assertEquals(false, isZlinkFn!!.invoke(LacettiApp.Companion, "ru.yandex.yandexmaps"))

        // 1. launchQuickApp(ZLINK) -> teardown fires on success (including via new CarLetter/AutoKit packages), NOT on failure
        var radioOpened = 0
        var externalAudio = 0
        var yieldScanner = 0
        var resumeObd = 0
        val okZlink = execQuickFn!!.invoke(
            LacettiApp.Companion,
            QuickApp.ZLINK,
            { _: QuickApp -> false },
            { pkg: String -> pkg == "com.carletter.car" },
            { radioOpened++ },
            { externalAudio++ },
            { yieldScanner++ },
            { resumeObd++ }
        ) as Boolean
        assertTrue("launchQuickApp(ZLINK) must fall back to com.carletter.car", okZlink)
        assertEquals("Successful ZLink launch must trigger GalaRadio teardown once", 1, externalAudio)
        assertEquals(0, radioOpened)

        val failedZlink = execQuickFn.invoke(
            LacettiApp.Companion,
            QuickApp.ZLINK,
            { _: QuickApp -> false },
            { _: String -> false },
            { radioOpened++ },
            { externalAudio++ },
            { yieldScanner++ },
            { resumeObd++ }
        ) as Boolean
        assertFalse(failedZlink)
        assertEquals("Failed ZLink launch must NOT trigger GalaRadio teardown", 1, externalAudio)

        // 2. launchPackage for all 7 ZLink packages -> teardown on success, 0 on failure
        for (pkg in expectedLabels.keys) {
            val before = externalAudio
            val kind = execPkgFn!!.invoke(
                LacettiApp.Companion,
                pkg,
                { p: String -> QuickApp.forPackage(p) },
                { p: String -> p == pkg },
                { _: QuickApp -> false },
                { radioOpened++ },
                { externalAudio++ },
                { yieldScanner++ },
                { resumeObd++ }
            ) as QuickApp?
            assertEquals("launchPackage($pkg) must return QuickApp.ZLINK", QuickApp.ZLINK, kind)
            assertEquals("launchPackage($pkg) success must trigger GalaRadio teardown", before + 1, externalAudio)

            val failKind = execPkgFn.invoke(
                LacettiApp.Companion,
                pkg,
                { _: String -> null },
                { _: String -> false },
                { _: QuickApp -> false },
                { radioOpened++ },
                { externalAudio++ },
                { yieldScanner++ },
                { resumeObd++ }
            ) as QuickApp?
            assertNull("Failed launchPackage($pkg) must return null", failKind)
            assertEquals("Failed launchPackage($pkg) must NOT trigger GalaRadio teardown", before + 1, externalAudio)
        }

        // 3. Existing RADIO & CAR_SCANNER launch hooks preserved intact
        val beforeExt = externalAudio
        assertTrue(
            execQuickFn.invoke(
                LacettiApp.Companion, QuickApp.RADIO, { _: QuickApp -> true }, { _: String -> false },
                { radioOpened++ }, { externalAudio++ }, { yieldScanner++ }, { resumeObd++ }
            ) as Boolean
        )
        assertEquals(1, radioOpened)
        assertEquals("RADIO launch must NOT trigger external audio teardown", beforeExt, externalAudio)

        assertFalse(
            execQuickFn.invoke(
                LacettiApp.Companion, QuickApp.CAR_SCANNER, { _: QuickApp -> false }, { _: String -> false },
                { radioOpened++ }, { externalAudio++ }, { yieldScanner++ }, { resumeObd++ }
            ) as Boolean
        )
        assertEquals(1, yieldScanner)
        assertEquals(1, resumeObd)
    }
}
