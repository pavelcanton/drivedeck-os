package tools.hulauncher.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import tools.hulauncher.domain.TripLegId
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Regression suite for Phase 2 service, host, icon, ProGuard, and ART baseline-profile fixes:
 * - TelemetryService.dump() PII-redacted diagnostics & ServiceHost.obdDumpSummary() compatibility
 * - LatestWinsSerialExecutor Looper-backed RemoteViews worker + JVM fallback + clean shutdown
 * - Monochrome transparent status-bar notification icon (ic_stat_drivedeck_gps.xml)
 * - Unconditional bottom safety toast routing in LacettiRoot
 * - ProGuard non-enum optimization rules & ART baseline-prof active-class coverage
 */
class SwarmFixServiceRegressionTest {

    private companion object {
        const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
    }

    private fun locateAppDir(): File {
        val cwd = File(System.getProperty("user.dir") ?: ".")
        return listOfNotNull(cwd, File(cwd, "app"), cwd.parentFile?.let { File(it, "app") })
            .firstOrNull { File(it, "src/main/AndroidManifest.xml").isFile }
            ?: error("Unable to locate app/ directory from user.dir=$cwd")
    }

    @Test
    fun telemetryDumpRedactsCoordinatesAndCoversAllSnapshotBranches() {
        val activeState = TelemetryState(
            lat = 55.354712,
            lon = 86.087314,
            speedKmh = 64.5,
            accuracyMeters = 4.2f,
            satellitesVisible = 12,
            satellitesUsed = 8,
            hasFix = true,
            autoZoom = 15,
            manualZoomLocked = true,
            canHeadlightsOn = true,
            activeTripLeg = TripLegId.TRIP_B
        )
        val activeDump = formatTelemetryServiceDump(
            TelemetryDumpSnapshot(
                isRunning = true,
                isListeningAny = true,
                isListeningWithFine = true,
                isGnssRegistered = true,
                destroyed = false,
                hasWorkerThread = true,
                uptimeMs = 12_345L,
                state = activeState,
                obdSummary = "enabled=true status=CONNECTED reason=NONE gatt=0 live=true"
            )
        )
        assertTrue(activeDump.contains("DriveDeck TelemetryService:"))
        assertTrue(activeDump.contains("running=true listeningAny=true fine=true gnss=true destroyed=false worker=true uptimeMs=12345"))
        assertTrue(activeDump.contains("hasFix=true sats=8/12 speedKmh=64.5 accM=4.2 autoZoom=15 manualZoomLock=true leg=TRIP_B canHeadlights=true"))
        assertTrue(activeDump.contains("coords: redacted"))
        assertTrue(activeDump.contains("obd: enabled=true status=CONNECTED reason=NONE gatt=0 live=true"))
        assertFalse("Raw latitude must never appear in dumpsys output", activeDump.contains("55.35"))
        assertFalse("Raw longitude must never appear in dumpsys output", activeDump.contains("86.08"))

        val edgeDump = formatTelemetryServiceDump(
            TelemetryDumpSnapshot(
                isRunning = true,
                isListeningAny = false,
                isListeningWithFine = false,
                isGnssRegistered = false,
                destroyed = false,
                hasWorkerThread = false,
                uptimeMs = -50L,
                state = TelemetryState(
                    speedKmh = Double.NaN,
                    accuracyMeters = Float.POSITIVE_INFINITY,
                    canHeadlightsOn = null
                ),
                obdSummary = "  \r\n  "
            )
        )
        assertTrue(edgeDump.contains("uptimeMs=0"))
        assertTrue(edgeDump.contains("speedKmh=n/a accM=inf"))
        assertTrue(edgeDump.contains("canHeadlights=unknown"))
        assertTrue(edgeDump.contains("obd: unknown"))

        val longObd = "line1\nline2\r" + "X".repeat(220)
        val detachedDump = formatTelemetryServiceDump(
            TelemetryDumpSnapshot(
                isRunning = false,
                isListeningAny = false,
                isListeningWithFine = false,
                isGnssRegistered = false,
                destroyed = true,
                hasWorkerThread = false,
                uptimeMs = 0L,
                state = null,
                obdSummary = longObd
            )
        )
        assertTrue(detachedDump.contains("destroyed=true"))
        assertTrue(detachedDump.contains("fix: unavailable (host/hub not attached)"))
        val obdLine = detachedDump.lines().last()
        assertTrue(obdLine.startsWith("  obd: line1 line2 "))
        assertTrue("OBD summary line must be bounded", obdLine.length <= "  obd: ".length + 160)
    }

    @Test
    fun serviceHostDefaultObdDumpSummaryAndTelemetryDumpContractsHold() {
        val minimalHost = object : ServiceHost {
            override val telemetryHub = TelemetryHub()
            override val navMediaHub = NavMediaHub()
            override val notifAppName = "DriveDeck"
            override val notifChannelName = "GPS"
            override val notifGpsText = "Running"
            override val notifSmallIconRes = 1
            override fun onLocationFixedForPolicies(lat: Double, lon: Double, monotonicMs: Long) = Unit
        }
        assertEquals("unavailable", minimalHost.obdDumpSummary())

        val appDir = locateAppDir()
        val serviceSrc = File(appDir, "src/main/java/tools/hulauncher/service/TelemetryService.kt").readText(Charsets.UTF_8)
        assertTrue(serviceSrc.contains("protected override fun dump(fd: FileDescriptor?, writer: PrintWriter?, args: Array<out String>?)"))
        assertTrue(serviceSrc.contains("formatTelemetryServiceDump("))

        val appSrc = File(appDir, "src/main/java/tools/hulauncher/LacettiApp.kt").readText(Charsets.UTF_8)
        assertTrue(appSrc.contains("override fun obdDumpSummary(): String"))
        val obdDumpLine = appSrc.lines().first { "override fun obdDumpSummary()" in it }
        assertFalse("obdDumpSummary must not leak BLE deviceName/MAC", obdDumpLine.contains("deviceName"))
    }

    @Test
    fun latestWinsSerialExecutorSupportsLooperBackendFallbackAndLifecycle() {
        val createdNames = mutableListOf<String>()
        val shutdownCalls = AtomicInteger(0)
        val allowPost = AtomicBoolean(true)
        val customPool = Executors.newSingleThreadExecutor { r -> Thread(r, "FakeLooperWorker").apply { isDaemon = true } }
        try {
            val worker = LatestWinsSerialExecutor(
                threadName = "LacettiNotifRv",
                useAndroidLooper = true,
                looperBackendFactory = { name ->
                    createdNames.add(name)
                    object : SerialTaskBackend {
                        override fun post(task: Runnable): Boolean {
                            if (!allowPost.get()) return false
                            customPool.execute(task)
                            return true
                        }
                        override fun shutdown() {
                            shutdownCalls.incrementAndGet()
                        }
                    }
                }
            )
            // Lazy: no backend created before first submitLatest
            assertTrue(createdNames.isEmpty())

            // Burst coalescing: block first task, flood 25 tasks, verify latest wins
            val firstStarted = CountDownLatch(1)
            val releaseFirst = CountDownLatch(1)
            val lastRan = CountDownLatch(1)
            val executed = mutableListOf<Int>()
            assertTrue(
                worker.submitLatest {
                    synchronized(executed) { executed.add(0) }
                    firstStarted.countDown()
                    releaseFirst.await(2, TimeUnit.SECONDS)
                }
            )
            assertTrue(firstStarted.await(2, TimeUnit.SECONDS))
            assertEquals(listOf("LacettiNotifRv"), createdNames)
            for (i in 1..24) {
                assertTrue(worker.submitLatest { synchronized(executed) { executed.add(i) } })
            }
            assertTrue(
                worker.submitLatest {
                    synchronized(executed) { executed.add(25) }
                    lastRan.countDown()
                }
            )
            releaseFirst.countDown()
            assertTrue(lastRan.await(2, TimeUnit.SECONDS))
            synchronized(executed) {
                assertEquals(0, executed.first())
                assertEquals(25, executed.last())
                assertTrue("Burst tasks must be coalesced (ran ${executed.size})", executed.size <= 3)
            }

            // Failed post resets scheduled flag so a subsequent post recovers cleanly
            allowPost.set(false)
            assertFalse(worker.submitLatest { })
            allowPost.set(true)
            val recovered = CountDownLatch(1)
            assertTrue(worker.submitLatest { recovered.countDown() })
            assertTrue(recovered.await(2, TimeUnit.SECONDS))

            // clearPending drops pending work without sticking scheduled state
            worker.clearPending()
            val afterClear = CountDownLatch(1)
            assertTrue(worker.submitLatest { afterClear.countDown() })
            assertTrue(afterClear.await(2, TimeUnit.SECONDS))

            // Shutdown tears down backend and rejects further tasks
            worker.shutdown()
            assertEquals(1, shutdownCalls.get())
            assertFalse(worker.submitLatest { })
        } finally {
            customPool.shutdownNow()
        }

        // Pure-JVM fallback when HandlerThread.looper returns null (useAndroidLooper = true without custom factory)
        val fallbackWorker = LatestWinsSerialExecutor("LacettiNotifRvFallback", useAndroidLooper = true)
        val ranThread = AtomicReference<String?>()
        val done = CountDownLatch(1)
        assertTrue(
            fallbackWorker.submitLatest {
                ranThread.set(Thread.currentThread().name)
                done.countDown()
            }
        )
        assertTrue(done.await(2, TimeUnit.SECONDS))
        assertEquals("LacettiNotifRvFallback", ranThread.get())
        fallbackWorker.shutdown()
        assertFalse(fallbackWorker.submitLatest { })

        // Throwing custom factory also falls back cleanly
        val throwingFactoryWorker = LatestWinsSerialExecutor(
            threadName = "LacettiNotifRvThrow",
            useAndroidLooper = true,
            looperBackendFactory = { error("simulated looper error") }
        )
        val done2 = CountDownLatch(1)
        assertTrue(throwingFactoryWorker.submitLatest { done2.countDown() })
        assertTrue(done2.await(2, TimeUnit.SECONDS))
        throwingFactoryWorker.shutdown()

        val listenerSrc = File(locateAppDir(), "src/main/java/tools/hulauncher/service/MediaNotificationListener.kt")
            .readText(Charsets.UTF_8)
        assertTrue(
            "remoteViewsWorker must enable useAndroidLooper = true",
            listenerSrc.contains("LatestWinsSerialExecutor(\"LacettiNotifRv\", useAndroidLooper = true)")
        )
        assertTrue(listenerSrc.contains("remoteViewsWorker.shutdown()"))
    }

    @Test
    fun monochromeStatusBarNotificationIconIsValid24dpTransparentWhiteVector() {
        val appDir = locateAppDir()
        val iconFile = File(appDir, "src/main/res/drawable/ic_stat_drivedeck_gps.xml")
        assertTrue("ic_stat_drivedeck_gps.xml must exist", iconFile.isFile)

        val dbf = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val doc = dbf.newDocumentBuilder().parse(iconFile)
        val root = doc.documentElement
        assertEquals("vector", root.tagName)
        assertEquals("24dp", root.getAttributeNS(ANDROID_NS, "width"))
        assertEquals("24dp", root.getAttributeNS(ANDROID_NS, "height"))
        assertEquals("24", root.getAttributeNS(ANDROID_NS, "viewportWidth"))
        assertEquals("24", root.getAttributeNS(ANDROID_NS, "viewportHeight"))

        val paths = root.getElementsByTagName("path")
        assertTrue("Expected >= 2 vector paths in status bar icon", paths.length >= 2)
        for (i in 0 until paths.length) {
            val el = paths.item(i) as Element
            val pathData = el.getAttributeNS(ANDROID_NS, "pathData")
            assertFalse("Status bar icon must have transparent background (no full-bleed M0,0 rect)", pathData.startsWith("M0,0"))
            val fill = el.getAttributeNS(ANDROID_NS, "fillColor")
            val stroke = el.getAttributeNS(ANDROID_NS, "strokeColor")
            assertTrue("Each path must specify fillColor or strokeColor", fill.isNotEmpty() || stroke.isNotEmpty())
            if (fill.isNotEmpty()) assertEquals("Monochrome white fill required", "#FFFFFFFF", fill.uppercase())
            if (stroke.isNotEmpty()) assertEquals("Monochrome white stroke required", "#FFFFFFFF", stroke.uppercase())
        }

        val appSrc = File(appDir, "src/main/java/tools/hulauncher/LacettiApp.kt").readText(Charsets.UTF_8)
        assertTrue(
            "LacettiApp.notifSmallIconRes must reference R.drawable.ic_stat_drivedeck_gps",
            appSrc.contains("override val notifSmallIconRes: Int get() = R.drawable.ic_stat_drivedeck_gps")
        )
        assertFalse(
            "LacettiApp.notifSmallIconRes must no longer use adaptive R.mipmap.ic_launcher",
            appSrc.contains("notifSmallIconRes: Int get() = R.mipmap.ic_launcher")
        )
    }

    @Test
    fun rootSafetyToastRoutingProguardAndBaselineProfileContractsHold() {
        val appDir = locateAppDir()

        // 1. LacettiRoot routes non-critical safety toasts to bottom Column across all screens & modals
        val rootSrc = File(appDir, "src/main/java/tools/hulauncher/LacettiRoot.kt").readText(Charsets.UTF_8)
        assertTrue(rootSrc.contains("preferBottomWarmupToast = true, renderBottomToasts = false"))
        val bottomColIdx = rootSrc.indexOf("EngineBottomAlertToastsLeaf(")
        assertTrue(bottomColIdx > 0)
        val beforeBottomLeaf = rootSrc.substring((bottomColIdx - 120).coerceAtLeast(0), bottomColIdx)
        assertFalse(
            "EngineBottomAlertToastsLeaf must render unconditionally (not gated on if (nightHighwayOpen))",
            beforeBottomLeaf.contains("if (nightHighwayOpen)")
        )
        val noticeIdx = rootSrc.indexOf("CockpitNoticePillLeaf(", bottomColIdx)
        assertTrue("CockpitNoticePillLeaf must follow EngineBottomAlertToastsLeaf", noticeIdx > bottomColIdx)
        val afterBottomLeaf = rootSrc.substring(bottomColIdx, noticeIdx)
        assertTrue(
            "EngineBottomAlertToastsLeaf must forward forceDarkSurface = nightHighwayOpen",
            afterBottomLeaf.contains("forceDarkSurface = nightHighwayOpen")
        )

        // 2. ProGuard self-contained non-enum rules (drops blanket enum keep while preserving 17 persisted enums)
        val proguard = File(appDir, "proguard-rules.pro").readText(Charsets.UTF_8)
        assertTrue(proguard.contains("-allowaccessmodification"))
        assertTrue(proguard.contains("-keepattributes AnnotationDefault"))
        assertTrue(proguard.contains("implements android.os.Parcelable"))
        assertTrue(proguard.contains("native <methods>;"))
        assertFalse(
            "proguard-rules.pro must NOT reintroduce blanket -keepclassmembers enum * rule",
            proguard.lines().any { it.trim().startsWith("-keepclassmembers enum *") }
        )

        // 3. ART baseline-prof.txt covers active coordinators/pills/Tier-2 sheets and omits unpersisted enums
        val prof = File(appDir, "src/main/baseline-prof.txt").readText(Charsets.UTF_8)
        val requiredRules = listOf(
            "HSPLtools/hulauncher/CanLightEpochCoordinator;->**(**)**",
            "HSPLtools/hulauncher/ProcessAutoBrightnessRunner*;->**(**)**",
            "HSPLtools/hulauncher/LacettiRootBridge*;->**(**)**",
            "HSPLtools/hulauncher/ui/map/MapTopOverlayPillsKt;->**(**)**",
            "HSPLtools/hulauncher/ui/sheets/CockpitNoticePillKt;->**(**)**",
            "HPLtools/hulauncher/ui/sheets/Tier2SheetHostKt*;->**(**)**",
            "HPLtools/hulauncher/ui/sheets/HealthDiagnosticsSheetKt;->**(**)**",
            "HPLtools/hulauncher/ui/sheets/ObdDtcAndFuelSheetKt;->**(**)**",
            "HPLtools/hulauncher/ui/sheets/PreferredAppsAndAudioSheetKt;->**(**)**",
            "HPLtools/hulauncher/ui/sheets/TripHistorySheetKt;->**(**)**",
            "HPLtools/hulauncher/ui/sheets/WeatherForecastSheetKt;->**(**)**",
            "HPLtools/hulauncher/ui/sheets/SupportExportCoordinator*;->**(**)**"
        )
        for (rule in requiredRules) {
            assertTrue("baseline-prof.txt missing rule: $rule", prof.contains(rule))
        }
        for (unpersistedEnum in listOf("TileSourceTier;", "QuickApp;->", "CockpitIcon;")) {
            assertFalse(
                "baseline-prof.txt should omit unpersisted enum eligible for R8 EnumUnboxing: $unpersistedEnum",
                prof.contains(unpersistedEnum)
            )
        }
    }
}
