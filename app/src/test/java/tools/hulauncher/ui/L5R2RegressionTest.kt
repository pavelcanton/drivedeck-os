package tools.hulauncher.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.data.MbtilesReader
import tools.hulauncher.ui.sheets.SupportExportCoordinator
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

/**
 * Targeted L5-r2 regression tests covering all L5-r1 court blockers and nits:
 * - BUG-001: SupportExportCoordinator.executeExportSafely direct invocation (re-entrancy,
 *   SecurityException/IOException catch + finally release, CancellationException rethrow + finally release)
 *   and HealthDiagnosticsSheet delegation with CoroutineStart.UNDISPATCHED (zero inline duplicate try/catch).
 * - UX-105 & UX-101: >=48dp (PRIMARY_TOUCH_MIN_DP) touch target enforcement on CockpitToolsQuickCard
 *   (2-row equal-weight grid) and ObdLiveSettingsCard 'Настройки BT' CTA, clickable BT action in
 *   HealthDiagnosticsSheet, and CompactTouchHitbox on MapStatusPillLeaf & ObdGaugesWidget MIL badge.
 * - UX-101 WAL header check: MbtilesReader.isWalModeSqliteHeader distinguishes WAL bytes/-wal/-shm
 *   from DELETE-mode archives with a stray -journal sidecar.
 * - UX-103: CustomizerMaintenanceCard MarkDone hold button keeps enabled=true for reachable Drive-Lock.
 * - CONCURRENCY-041: Live prefsHealthyFlow collected via collectAsStateWithLifecycle in LacettiRootOverlays.
 */
class L5R2RegressionTest {

    private fun locateRepoRoot(): File {
        val candidates = listOf(File("."), File(".."))
        return candidates.firstOrNull { File(it, "app/src/main/java").isDirectory }
            ?: error("Could not locate repo root from ${File(".").absolutePath}")
    }

    private fun readMainSource(relPath: String): String =
        File(locateRepoRoot(), "app/src/main/java/$relPath").readText(StandardCharsets.UTF_8)

    private fun stripComments(src: String): String = src
        .replace(Regex("/\\*[\\s\\S]*?\\*/"), "")
        .replace(Regex("//[^\\n]*"), "")

    @Test
    fun bug001_supportExportCoordinatorExecuteSafelyHandlesReentrancySecurityIoAndCancellation() = runBlocking {
        val coord = SupportExportCoordinator()
        val stateTransitions = mutableListOf<Boolean>()

        // 1) Normal success + concurrent re-entrancy rejection
        val started = CompletableDeferred<Unit>()
        val releaseGate = CompletableDeferred<Unit>()
        val runs = AtomicInteger(0)
        val first = async(Dispatchers.Default) {
            coord.executeExportSafely(
                exportAction = {
                    runs.incrementAndGet()
                    started.complete(Unit)
                    releaseGate.await()
                    "Отчёт сохранён"
                },
                onStateChanged = { synchronized(stateTransitions) { stateTransitions.add(it) } }
            )
        }
        withTimeout(3_000L) { started.await() }
        val rejected = coord.executeExportSafely(exportAction = { "duplicate" })
        assertNull("Concurrent call while export in flight must return null", rejected)
        releaseGate.complete(Unit)
        assertEquals("Отчёт сохранён", withTimeout(3_000L) { first.await() })
        assertEquals(1, runs.get())
        assertEquals(listOf(true, false), stateTransitions)

        // 2) SecurityException caught cleanly & lock released in finally
        stateTransitions.clear()
        val secResult = coord.executeExportSafely(
            exportAction = { throw SecurityException("scoped storage denied") },
            onStateChanged = { stateTransitions.add(it) }
        )
        assertEquals("Ошибка экспорта диагностического отчёта", secResult)
        assertEquals(listOf(true, false), stateTransitions)
        assertTrue("Lock must be released after SecurityException", coord.tryAcquire())
        coord.release()

        // 3) IOException caught cleanly & lock released in finally
        stateTransitions.clear()
        val ioResult = coord.executeExportSafely(
            exportAction = { throw IOException("ENOSPC") },
            onStateChanged = { stateTransitions.add(it) }
        )
        assertEquals("Ошибка экспорта диагностического отчёта", ioResult)
        assertEquals(listOf(true, false), stateTransitions)
        assertTrue("Lock must be released after IOException", coord.tryAcquire())
        coord.release()

        // 4) CancellationException MUST be rethrown & lock released in finally
        stateTransitions.clear()
        var caughtCancel = false
        try {
            coord.executeExportSafely(
                exportAction = { throw CancellationException("sheet closed") },
                onStateChanged = { stateTransitions.add(it) }
            )
        } catch (_: CancellationException) {
            caughtCancel = true
        }
        assertTrue("CancellationException must propagate out of executeExportSafely", caughtCancel)
        assertEquals(listOf(true, false), stateTransitions)
        assertTrue("Lock must be released in finally after CancellationException", coord.tryAcquire())
        coord.release()

        // 5) HealthDiagnosticsSheet delegates export directly through executeExportSafely with UNDISPATCHED start
        val sheetSrc = stripComments(readMainSource("tools/hulauncher/ui/sheets/HealthDiagnosticsSheet.kt"))
        val composableBody = sheetSrc.substring(sheetSrc.indexOf("fun HealthDiagnosticsSheet("))
        assertTrue(
            "HealthDiagnosticsSheet must delegate to exportCoordinator.executeExportSafely",
            composableBody.contains("exportCoordinator.executeExportSafely(")
        )
        assertTrue(
            "HealthDiagnosticsSheet must launch export UNDISPATCHED for synchronous double-tap guard",
            composableBody.contains("CoroutineStart.UNDISPATCHED")
        )
        assertFalse(
            "HealthDiagnosticsSheet must not duplicate inline catch (ce: CancellationException) outside SupportExportCoordinator",
            composableBody.contains("catch (ce: CancellationException)")
        )
    }

    @Test
    fun ux105AndUx101_toolsGridAndBtCtaEnforce48dpPrimaryTouchHeightAndHealthSheetWiresBtAction() {
        val sysTabSrc = stripComments(readMainSource("tools/hulauncher/ui/screens/CustomizerSystemTab.kt"))
        val sysCardsSrc = stripComments(readMainSource("tools/hulauncher/ui/screens/CustomizerSystemCards.kt"))

        // SysPill must accept minHeight and enforce heightIn(min = minHeight)
        val sysPillBody = sysCardsSrc.substring(sysCardsSrc.indexOf("internal fun SysPill("))
        assertTrue("SysPill must expose minHeight parameter", sysPillBody.contains("minHeight: Dp = CockpitMetrics.HEADER_CHIP_MIN_DP"))
        assertTrue("SysPill must apply heightIn(min = minHeight)", sysPillBody.contains(".heightIn(min = minHeight)"))

        // CockpitToolsQuickCard: all 3 SysPill call sites (covering all 6 buttons) pass PRIMARY_TOUCH_MIN_DP (48dp)
        val toolsBody = sysTabSrc.substring(
            sysTabSrc.indexOf("private fun CockpitToolsQuickCard("),
            sysTabSrc.indexOf("private fun MapsInfoRowLeaf(")
        )
        val toolsPillCount = Regex("SysPill\\(").findAll(toolsBody).count()
        val tools48Count = Regex("minHeight\\s*=\\s*CockpitMetrics\\.PRIMARY_TOUCH_MIN_DP").findAll(toolsBody).count()
        assertEquals("All 3 SysPill call sites in CockpitToolsQuickCard must enforce PRIMARY_TOUCH_MIN_DP (48dp)", toolsPillCount, tools48Count)
        assertTrue(toolsPillCount >= 3)

        // ObdLiveSettingsCard 'Настройки BT' CTA enforces PRIMARY_TOUCH_MIN_DP (48dp)
        val btIdx = sysTabSrc.indexOf("if (pres.showBluetoothSettingsAction)")
        assertTrue(btIdx > 0)
        val btWindow = sysTabSrc.substring(btIdx, minOf(sysTabSrc.length, btIdx + 420))
        assertTrue("ObdLiveSettingsCard 'Настройки BT' must enforce PRIMARY_TOUCH_MIN_DP (48dp)",
            btWindow.contains("Настройки BT") && btWindow.contains("PRIMARY_TOUCH_MIN_DP"))

        // HealthDiagnosticsSheet wires clickable 'Настройки BT' DiagActionPill (48dp) when showBluetoothSettings
        val sheetSrc = stripComments(readMainSource("tools/hulauncher/ui/sheets/HealthDiagnosticsSheet.kt"))
        assertTrue("HealthDiagnosticsSheet must wire clickable 'Настройки BT' action for showBluetoothSettings",
            sheetSrc.contains("obdDiagReason.showBluetoothSettings") && sheetSrc.contains("Настройки BT"))
        val hostSrc = stripComments(readMainSource("tools/hulauncher/ui/sheets/Tier2SheetHost.kt"))
        val healthIdx = hostSrc.indexOf("HealthDiagnosticsSheet(")
        assertTrue(hostSrc.substring(healthIdx, minOf(hostSrc.length, healthIdx + 450)).contains("onOpenBluetoothSettings = onOpenBluetoothSettings"))

        // Secondary contextual triggers use CompactTouchHitbox (44dp invisible touch expansion)
        val pillsSrc = stripComments(readMainSource("tools/hulauncher/ui/map/MapTopOverlayPills.kt"))
        val statusBody = pillsSrc.substring(pillsSrc.indexOf("internal fun MapStatusPillLeaf("))
        assertTrue("MapStatusPillLeaf clickable trigger must use CompactTouchHitbox", statusBody.contains("CompactTouchHitbox("))
        val obdSrc = stripComments(readMainSource("tools/hulauncher/ui/components/ObdGaugesWidget.kt"))
        val milIdx = obdSrc.indexOf("Открыть ошибки ЭБУ")
        assertTrue(milIdx > 0)
        assertTrue("ObdGaugesWidget MIL badge must use CompactTouchHitbox",
            obdSrc.substring(maxOf(0, milIdx - 250), milIdx).contains("CompactTouchHitbox("))
    }

    @Test
    fun ux101_isWalModeSqliteHeaderDistinguishesWalFromRollbackJournalSidecar() {
        val dir = Files.createTempDirectory("l5r2_wal_").toFile()
        try {
            fun writeSqliteHeader(file: File, writeVer: Byte, readVer: Byte) {
                val hdr = ByteArray(100)
                "SQLite format 3\u0000".toByteArray(StandardCharsets.US_ASCII).copyInto(hdr, 0)
                hdr[16] = 0x10 // pageSize = 4096
                hdr[17] = 0x00
                hdr[18] = writeVer
                hdr[19] = readVer
                file.writeBytes(hdr)
            }

            val deleteDb = File(dir, "delete_ok.mbtiles")
            writeSqliteHeader(deleteDb, 1, 1)
            assertFalse("Clean DELETE-mode DB must not be classified as WAL", MbtilesReader.isWalModeSqliteHeader(deleteDb))

            // Stray -journal rollback sidecar belongs to DELETE mode, NOT WAL
            val journalDb = File(dir, "delete_with_journal.mbtiles")
            writeSqliteHeader(journalDb, 1, 1)
            File(dir, "delete_with_journal.mbtiles-journal").writeBytes(byteArrayOf(1, 2, 3, 4))
            assertFalse("DELETE-mode DB with stray -journal sidecar must NOT be classified as WAL_UNSUPPORTED",
                MbtilesReader.isWalModeSqliteHeader(journalDb))

            // Header version bytes 2/2 -> WAL
            val walHdrDb = File(dir, "wal_hdr.mbtiles")
            writeSqliteHeader(walHdrDb, 2, 2)
            assertTrue("WAL header bytes (2,2) must be classified as WAL", MbtilesReader.isWalModeSqliteHeader(walHdrDb))

            // -wal sidecar next to DB -> WAL
            val walSidecarDb = File(dir, "wal_sidecar.mbtiles")
            writeSqliteHeader(walSidecarDb, 1, 1)
            File(dir, "wal_sidecar.mbtiles-wal").writeBytes(byteArrayOf(1, 2, 3, 4))
            assertTrue("DB with -wal sidecar must be classified as WAL", MbtilesReader.isWalModeSqliteHeader(walSidecarDb))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun ux103AndConcurrency041_maintenanceMarkDoneReachableDriveLockAndLivePrefsHealthyFlow() {
        val maintSrc = stripComments(readMainSource("tools/hulauncher/ui/screens/CustomizerMaintenanceCard.kt"))
        val markIdx = maintSrc.indexOf("Отметить ТО выполненным, удерживайте 1 секунду")
        assertTrue(markIdx > 0)
        val markWindow = maintSrc.substring(maxOf(0, markIdx - 220), markIdx)
        assertTrue("Maintenance MarkDone destructiveHoldClickable must set enabled = true for reachable Drive-Lock",
            markWindow.contains("enabled = true"))

        val overlaysSrc = stripComments(readMainSource("tools/hulauncher/LacettiRootOverlays.kt"))
        assertTrue("LacettiRootOverlays must collect live prefsHealthyFlow via collectAsStateWithLifecycle",
            overlaysSrc.contains("handle.prefsHealthyFlow.collectAsStateWithLifecycle()"))
    }
}
