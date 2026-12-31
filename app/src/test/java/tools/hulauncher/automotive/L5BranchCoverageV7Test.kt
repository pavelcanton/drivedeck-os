package tools.hulauncher.automotive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.ObdDiagReason

/**
 * Pure-JVM branch-coverage companion tests for L5 SubsystemHealthDiagnostics additions
 * (ObdDiagReason + GATT status rendering, new MbtilesDiagnosticCode branches,
 * out-of-range coordinate preservation, safe redaction-token truncation, and
 * optional support-report metadata combinations).
 */
class L5BranchCoverageV7Test {

    private fun baseInput(
        obdEnabled: Boolean = true,
        obdConnected: Boolean = false,
        obdPermissionDenied: Boolean = false,
        obdDiagReason: ObdDiagReason = ObdDiagReason.NONE,
        obdLastGattStatus: Int = 0,
        mbtilesCode: MbtilesDiagnosticCode = MbtilesDiagnosticCode.OK,
        prefsHealthy: Boolean = true,
        backupExists: Boolean = true
    ) = HealthDiagnosticsInput(
        hasGpsFix = true,
        satellitesUsed = 9,
        hasLocationPermission = true,
        obdEnabled = obdEnabled,
        obdConnected = obdConnected,
        obdPermissionDenied = obdPermissionDenied,
        mbtilesCode = mbtilesCode,
        externalMbtilesTileCount = 0,
        notifListenerBound = true,
        isLowRamDevice = false,
        fmRadioAvailable = true,
        audioMuted = false,
        canLightActive = false,
        prefsHealthy = prefsHealthy,
        backupExists = backupExists,
        obdDiagReason = obdDiagReason,
        obdLastGattStatus = obdLastGattStatus,
        tileLastTierLabel = ""
    )

    @Test
    fun evaluate_obdDiagReasonWithAndWithoutGattStatusAndBtSettingsHint() {
        val btOff = SubsystemHealthDiagnostics.evaluate(
            baseInput(obdDiagReason = ObdDiagReason.BT_OFF, obdLastGattStatus = 0)
        ).first { it.id == "obd" }
        assertEquals(HealthStatus.WARN, btOff.status)
        assertEquals(ObdDiagReason.BT_OFF.causeRu, btOff.detailRu)
        assertFalse(btOff.detailRu.contains("GATT"))
        assertTrue(btOff.actionHintRu!!.contains("Настройки BT"))

        val gattFail = SubsystemHealthDiagnostics.evaluate(
            baseInput(obdDiagReason = ObdDiagReason.GATT_CONNECT_FAILED, obdLastGattStatus = 133)
        ).first { it.id == "obd" }
        assertEquals(HealthStatus.WARN, gattFail.status)
        assertTrue(gattFail.detailRu.contains("GATT 133"))
        assertTrue(gattFail.detailRu.contains(ObdDiagReason.GATT_CONNECT_FAILED.causeRu))
        assertFalse(gattFail.actionHintRu!!.contains("Настройки BT"))

        val waiting = SubsystemHealthDiagnostics.evaluate(
            baseInput(obdDiagReason = ObdDiagReason.NONE, obdLastGattStatus = 0)
        ).first { it.id == "obd" }
        assertEquals(HealthStatus.OFFLINE, waiting.status)
    }

    @Test
    fun evaluate_newMbtilesCodesAndStorageUnhealthyWithAndWithoutBackup() {
        for (code in listOf(
            MbtilesDiagnosticCode.WAL_UNSUPPORTED,
            MbtilesDiagnosticCode.OVERSIZE_ARCHIVE,
            MbtilesDiagnosticCode.INSUFFICIENT_SPACE
        )) {
            val item = SubsystemHealthDiagnostics.evaluate(baseInput(mbtilesCode = code)).first { it.id == "maps" }
            assertEquals(HealthStatus.WARN, item.status)
            assertEquals(code.labelRu, item.detailRu)
            assertEquals(code.hintRu, item.actionHintRu)
        }

        val unhealthyNoBackup = SubsystemHealthDiagnostics.evaluate(
            baseInput(prefsHealthy = false, backupExists = false)
        ).first { it.id == "storage" }
        assertEquals(HealthStatus.WARN, unhealthyNoBackup.status)
        assertTrue(unhealthyNoBackup.detailRu.contains("бэкап не создан"))
        assertTrue(unhealthyNoBackup.actionHintRu!!.contains("пересохраните"))

        val unhealthyWithBackup = SubsystemHealthDiagnostics.evaluate(
            baseInput(prefsHealthy = false, backupExists = true)
        ).first { it.id == "storage" }
        assertEquals(HealthStatus.WARN, unhealthyWithBackup.status)
        assertTrue(unhealthyWithBackup.detailRu.contains("backup.json"))
        assertTrue(unhealthyWithBackup.actionHintRu!!.contains("Восстановите"))
    }

    @Test
    fun redactPii_keepsOutOfRangeLatLonAndTruncationNeverSplitsRedactionToken() {
        val outOfRangeLat = SubsystemHealthDiagnostics.redactPii("sensor=95.1234,96.0873")
        assertTrue("Pair invalid in both lat,lon and lon,lat (>90 both) must be preserved verbatim", outOfRangeLat.contains("95.1234,96.0873"))
        val outOfRangeLon = SubsystemHealthDiagnostics.redactPii("sensor=55.3550,-185.1234")
        assertTrue("Lon < -180 must be preserved verbatim", outOfRangeLon.contains("55.3550,-185.1234"))

        // Force deviceModel truncation right in the middle of "[MAC_REDACTED]" (len 48 boundary)
        val paddedModel = "A".repeat(42) + "AA:BB:CC:DD:EE:FF"
        val report = SubsystemHealthDiagnostics.formatRedactedSupportReport(
            appVersion = "3.0.4",
            sdkInt = 30,
            deviceModel = paddedModel,
            items = listOf(SubsystemHealthItem("gps", "GPS", HealthStatus.OK, "OK", actionHintRu = "   "))
        )
        assertFalse("Redaction token must not be sliced mid-bracket", report.contains("[MAC_RE"))
        assertFalse("MAC address must never leak", report.contains("AA:BB:CC:DD:EE:FF"))
        assertFalse("Blank actionHintRu must not print hint line", report.contains("hint:"))
    }

    @Test
    fun formatRedactedSupportReport_coversAllOptionalMetadataCombinations() {
        val okItem = SubsystemHealthItem("gps", "GPS", HealthStatus.OK, "OK", actionHintRu = null)
        assertNull(okItem.actionHintRu)

        val bare = SubsystemHealthDiagnostics.formatRedactedSupportReport(
            appVersion = "3.0.4",
            sdkInt = 30,
            deviceModel = "YT5760B",
            items = listOf(okItem)
        )
        assertFalse(bare.contains("UTC:"))
        assertFalse(bare.contains("Build:"))
        assertFalse(bare.contains("low_ram:"))
        assertFalse(bare.contains("Map Tier:"))
        assertFalse(bare.contains("OBD Diag:"))

        val utcOnly = SubsystemHealthDiagnostics.formatRedactedSupportReport(
            appVersion = "3.0.4",
            sdkInt = 30,
            deviceModel = "YT5760B",
            items = listOf(okItem),
            utcTimestamp = "2026-12-21T16:00:00Z"
        )
        assertTrue(utcOnly.contains("UTC: 2026-12-21T16:00:00Z"))
        assertFalse(utcOnly.contains("Build:"))
        assertFalse(utcOnly.contains("low_ram:"))

        val buildOnly = SubsystemHealthDiagnostics.formatRedactedSupportReport(
            appVersion = "3.0.4",
            sdkInt = 30,
            deviceModel = "YT5760B",
            items = listOf(okItem),
            buildId = "QP1A.190711"
        )
        assertTrue(buildOnly.contains("Build: QP1A.190711"))
        assertFalse(buildOnly.contains("UTC:"))

        val lowRamOnly = SubsystemHealthDiagnostics.formatRedactedSupportReport(
            appVersion = "3.0.4",
            sdkInt = 30,
            deviceModel = "YT5760B",
            items = listOf(okItem),
            isLowRamDevice = true
        )
        assertTrue(lowRamOnly.contains("low_ram: true"))

        val tierOnly = SubsystemHealthDiagnostics.formatRedactedSupportReport(
            appVersion = "3.0.4",
            sdkInt = 30,
            deviceModel = "YT5760B",
            items = listOf(okItem),
            tileLastTierLabel = "MBTiles (внешний)"
        )
        assertTrue(tierOnly.contains("Map Tier: MBTiles (внешний) | OBD Diag: NONE"))

        val obdOnly = SubsystemHealthDiagnostics.formatRedactedSupportReport(
            appVersion = "3.0.4",
            sdkInt = 30,
            deviceModel = "YT5760B",
            items = listOf(okItem),
            obdDiagLabel = "BT_OFF"
        )
        assertTrue(obdOnly.contains("Map Tier: unknown | OBD Diag: BT_OFF"))
    }
}
