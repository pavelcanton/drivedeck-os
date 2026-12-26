package tools.hulauncher.service

import androidx.compose.runtime.Immutable
import tools.hulauncher.automotive.DtcEntry
import tools.hulauncher.automotive.FuelCalibration
import tools.hulauncher.automotive.FuelEconomyEstimator
import tools.hulauncher.automotive.FuelInstantReading
import tools.hulauncher.domain.Elm327Protocol
import tools.hulauncher.domain.Elm327SessionMachine
import tools.hulauncher.domain.ObdDiagReason
import tools.hulauncher.domain.ObdPid
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

internal enum class GattPhase { IDLE, CONNECTING, DISCOVERING_SERVICES, ENABLING_NOTIFY, READY }

internal enum class NotifyEnableResult { WRITE_STARTED, NO_CCCD, FAILED }

internal interface ObdGattCallbacks {
    fun onConnectionStateChange(handle: ObdGattHandle, status: Int, newState: Int)
    fun onServicesDiscovered(handle: ObdGattHandle, status: Int)
    fun onDescriptorWrite(handle: ObdGattHandle, status: Int)
    fun onCharacteristicWrite(handle: ObdGattHandle, status: Int)
    fun onCharacteristicChanged(handle: ObdGattHandle, bytes: ByteArray)
}

internal interface ObdGattHandle {
    fun discoverServices(): Boolean
    fun resolveUart(): Boolean
    fun enableNotifications(): NotifyEnableResult
    fun writeCommand(bytes: ByteArray): Boolean
    fun close()
}

internal data class ObdProbeDiagnostics(
    val diagReason: ObdDiagReason = ObdDiagReason.NO_BONDED_ADAPTER,
    val bondedMatchCount: Int = 0
)

internal fun defaultObdDiagReason(enabled: Boolean, status: ObdConnectionStatus): ObdDiagReason = when {
    !enabled || status == ObdConnectionStatus.DISABLED -> ObdDiagReason.DISABLED
    status == ObdConnectionStatus.PAUSED_FOR_APP -> ObdDiagReason.YIELDED_TO_SCANNER
    else -> ObdDiagReason.NONE
}

internal interface ObdActorRuntime {
    val postConnectDiscoveryDelayMs: Long get() = 0L
    fun setBluetoothStateListener(listener: ((Boolean) -> Unit)?) = Unit
    fun postControl(block: () -> Unit)
    fun postIfStarted(block: () -> Unit)
    fun postWorkDelayed(delayMs: Long, block: () -> Unit)
    fun cancelPendingWork()
    fun shutdown(onWorkerCleanup: () -> Unit)
    fun connectBondedObd(callbacks: ObdGattCallbacks): Pair<ObdGattHandle, String>?
    fun lastProbeDiagnostics(): ObdProbeDiagnostics = ObdProbeDiagnostics()
    fun logWarn(message: String)
}

internal data class ObdBondedCandidate<T>(
    val device: T,
    val displayName: String,
    val address: String,
    val typeRank: Int
)

internal fun sliceTrailingObdRxBytes(bytes: ByteArray): ByteArray {
    if (bytes.isEmpty()) return bytes
    val max = Elm327Protocol.MAX_RX_BUFFER_CHARS
    return if (bytes.size > max) bytes.copyOfRange(bytes.size - max, bytes.size) else bytes.copyOf()
}

internal fun extractNonEmptyDtcFrame(buffer: StringBuilder, incoming: String, maxChars: Int): String? {
    if (incoming.isNotEmpty()) {
        buffer.append(incoming)
        if (buffer.length > maxChars) {
            buffer.delete(0, buffer.length - maxChars)
        }
    }
    while (true) {
        val promptIdx = buffer.indexOf('>')
        if (promptIdx < 0) return null
        val frame = buffer.substring(0, promptIdx)
        buffer.delete(0, promptIdx + 1)
        if (frame.any { it > ' ' }) return frame
    }
}

internal fun formatDtcErrorReason(rawResp: String): String {
    val cleaned = rawResp.replace('\r', ' ').replace('\n', ' ').trim()
    return if (cleaned.isEmpty()) "Пустой ответ ЭБУ" else cleaned.take(48)
}

internal fun isDtcResetBanner(frame: String): Boolean =
    Elm327Protocol.isAdapterResetBanner(frame, includeElmvBanner = true) ||
        (frame.length > 512 && Elm327Protocol.isAdapterResetBanner(frame.takeLast(512), includeElmvBanner = true))

internal fun isDtcSearchingChunk(buf: String): Boolean =
    Elm327Protocol.isSearchingChunk(buf) ||
        (buf.length > 512 && Elm327Protocol.isSearchingChunk(buf.takeLast(512)))

internal fun formatDtcScanAbortError(diagReason: ObdDiagReason, lastGattStatus: Int): String = when {
    diagReason == ObdDiagReason.BT_OFF -> "Bluetooth выключен"
    diagReason == ObdDiagReason.INIT_TIMEOUT -> "Сброс адаптера (LV RESET)"
    lastGattStatus != 0 -> "Ошибка GATT ($lastGattStatus)"
    else -> "Потеряна связь с ELM327"
}

internal fun <T> rankObdBondedCandidates(
    candidates: List<ObdBondedCandidate<T>>
): List<ObdBondedCandidate<T>> = candidates.sortedWith(
    compareBy<ObdBondedCandidate<T>>(
        { it.typeRank },
        { it.address.uppercase(Locale.ROOT) },
        { it.displayName }
    )
)

enum class ObdConnectionStatus(val labelRu: String) {
    DISABLED("Выкл"),
    SEARCHING("Поиск ELM327"),
    CONNECTING("Подключение"),
    CONNECTED("Подключён"),
    PAUSED_FOR_APP("Передан Car Scanner"),
    UNAVAILABLE("Нет адаптера")
}

/**
 * Immutable live snapshot emitted by [ObdBleManager] for dashboard gauges, Trip strip, Speedometer,
 * emergency thermal/alternator banner, and smart moto-hours tracking.
 */
@Immutable
data class ObdLiveState(
    val enabled: Boolean = false,
    val status: ObdConnectionStatus = ObdConnectionStatus.DISABLED,
    val deviceName: String = "",
    val coolantTempC: Int? = null,
    val batteryVolts: Double? = null,
    val rpm: Int? = null,
    val intakeTempC: Int? = null,
    val milOn: Boolean? = null,
    val dtcCount: Int? = null,
    val speedKmh: Int? = null,
    val engineLoadPct: Int? = null,
    val throttlePct: Int? = null,
    val intakeMapKpa: Int? = null,
    val timingAdvanceDeg: Double? = null,
    val shortFuelTrimPct: Double? = null,
    val distSinceDtcKm: Int? = null,
    val unsupportedPids: Set<ObdPid> = emptySet(),
    val diagReason: ObdDiagReason = defaultObdDiagReason(enabled, status),
    val lastGattStatus: Int = 0,
    val bondedMatchCount: Int = 0,
    val dtcEntries: List<DtcEntry> = emptyList(),
    val dtcScanInProgress: Boolean = false,
    val lastDtcScanEpochMs: Long = 0L,
    val dtcScanError: String? = null
) {
    private val finiteVolts: Double?
        get() = batteryVolts?.takeIf { it.isFinite() }

    private val finiteTiming: Double?
        get() = timingAdvanceDeg?.takeIf { it.isFinite() }

    private val finiteStft: Double?
        get() = shortFuelTrimPct?.takeIf { it.isFinite() }

    val hasLiveReadings: Boolean
        get() = enabled && status == ObdConnectionStatus.CONNECTED && (
            coolantTempC != null ||
                finiteVolts != null ||
                rpm != null ||
                intakeTempC != null ||
                milOn != null ||
                dtcCount != null ||
                speedKmh != null ||
                engineLoadPct != null ||
                throttlePct != null ||
                intakeMapKpa != null ||
                finiteTiming != null ||
                finiteStft != null ||
                distSinceDtcKm != null
            )

    val isEngineRunning: Boolean
        get() {
            if (!hasLiveReadings) return false
            val curRpm = rpm
            if (curRpm != null) return curRpm > ENGINE_RUNNING_MIN_RPM
            val volts = finiteVolts
            return volts != null && volts >= ENGINE_RUNNING_MIN_VOLTS
        }

    /**
     * Tri-state engine-running signal for [TelemetryHub] smart moto-hours:
     * `null` when `!hasLiveReadings` or neither RPM nor voltage evidence is available
     * (fallback to ignition-on timer), `true` when engine is running, `false` in ACC-only parking.
     */
    val engineRunningForMotoHours: Boolean?
        get() = if (!hasLiveReadings || (rpm == null && finiteVolts == null)) null else isEngineRunning

    val isAlerting: Boolean
        get() = hasLiveReadings && Elm327Protocol.isAbnormalReading(coolantTempC, finiteVolts, isEngineRunning)

    val isCoolantAlerting: Boolean
        get() = hasLiveReadings && Elm327Protocol.isAbnormalReading(coolantTempC, null, false)

    val isBatteryAlerting: Boolean
        get() = hasLiveReadings && Elm327Protocol.isAbnormalReading(null, finiteVolts, isEngineRunning)

    val coolantText: String?
        get() = coolantTempC?.let { "${it}°C" }

    val batteryText: String?
        get() = finiteVolts?.let { formatVolts(it).ifEmpty { null } }

    val rpmText: String?
        get() = rpm?.let { "$it об" }

    val intakeText: String?
        get() = intakeTempC?.let { "${it}°C" }

    fun formatCompact(ultraNarrow: Boolean = false): String {
        val voltsText = batteryText
        return when {
            coolantTempC != null && voltsText != null && !ultraNarrow ->
                "${coolantTempC}° $voltsText"
            coolantTempC != null -> "${coolantTempC}°C"
            voltsText != null -> voltsText
            rpm != null -> "$rpm об"
            else -> ""
        }
    }

    fun formatDetailed(): String = buildList {
        coolantTempC?.let { add("ОЖ ${it}°C") }
        batteryText?.let { add("АКБ $it") }
        if (isEmpty()) {
            rpm?.let { add("$it об") }
        }
    }.joinToString(" • ")

    /** Estimates instantaneous fuel rate (L/h & L/100km) via Speed-Density MAP+IAT+RPM when live. */
    fun estimateFuelReading(
        gpsOrObdSpeedKmh: Double,
        cal: FuelCalibration = FuelCalibration()
    ): FuelInstantReading? {
        if (!hasLiveReadings) return null
        val curRpm = rpm ?: return null
        val curMap = intakeMapKpa ?: return null
        val curIat = intakeTempC ?: 20
        val speed = speedKmh?.toDouble() ?: gpsOrObdSpeedKmh
        return FuelEconomyEstimator.fromSpeedDensity(curRpm, curMap, curIat, speed, cal)
    }

    internal fun applyFrameOutcome(outcome: Elm327SessionMachine.FrameOutcome): ObdLiveState {
        val volts = outcome.batteryVolts?.takeIf { it.isFinite() }
        val timing = outcome.timingAdvanceDeg?.takeIf { it.isFinite() }
        val stft = outcome.shortFuelTrimPct?.takeIf { it.isFinite() }
        val hasAnyData = outcome.initializedNow ||
            volts != null ||
            outcome.coolantTempC != null ||
            outcome.rpm != null ||
            outcome.intakeTempC != null ||
            outcome.milStatus != null ||
            outcome.speedKmh != null ||
            outcome.engineLoadPct != null ||
            outcome.throttlePct != null ||
            outcome.intakeMapKpa != null ||
            timing != null ||
            stft != null ||
            outcome.distSinceDtcKm != null
        val cleared = outcome.clearedPids
        return copy(
            status = if (hasAnyData) ObdConnectionStatus.CONNECTED else status,
            diagReason = if (hasAnyData) ObdDiagReason.NONE else diagReason,
            lastGattStatus = if (hasAnyData) 0 else lastGattStatus,
            batteryVolts = volts ?: if (outcome.clearBatteryVolts) null else batteryVolts,
            coolantTempC = outcome.coolantTempC ?: if (ObdPid.COOLANT_TEMP in cleared) null else coolantTempC,
            rpm = outcome.rpm ?: if (ObdPid.ENGINE_RPM in cleared) null else rpm,
            intakeTempC = outcome.intakeTempC ?: if (ObdPid.INTAKE_TEMP in cleared) null else intakeTempC,
            milOn = outcome.milStatus?.milOn ?: if (ObdPid.MIL_STATUS in cleared) null else milOn,
            dtcCount = outcome.milStatus?.dtcCount ?: if (ObdPid.MIL_STATUS in cleared) null else dtcCount,
            speedKmh = outcome.speedKmh ?: if (ObdPid.VEHICLE_SPEED in cleared) null else speedKmh,
            engineLoadPct = outcome.engineLoadPct ?: if (ObdPid.ENGINE_LOAD in cleared) null else engineLoadPct,
            throttlePct = outcome.throttlePct ?: if (ObdPid.THROTTLE_POS in cleared) null else throttlePct,
            intakeMapKpa = outcome.intakeMapKpa ?: if (ObdPid.INTAKE_MAP in cleared) null else intakeMapKpa,
            timingAdvanceDeg = timing ?: if (ObdPid.TIMING_ADVANCE in cleared) null else timingAdvanceDeg,
            shortFuelTrimPct = stft ?: if (ObdPid.SHORT_FUEL_TRIM in cleared) null else shortFuelTrimPct,
            distSinceDtcKm = outcome.distSinceDtcKm ?: if (ObdPid.DIST_SINCE_DTC in cleared) null else distSinceDtcKm,
            unsupportedPids = outcome.unsupportedPids
        )
    }

    internal fun applyClearedPids(
        clearedPids: Set<ObdPid>,
        clearBatteryVolts: Boolean = false,
        nextUnsupportedPids: Set<ObdPid>? = null
    ): ObdLiveState {
        val resolvedUnsupported = nextUnsupportedPids ?: (unsupportedPids - clearedPids)
        if (clearedPids.isEmpty() && !clearBatteryVolts && resolvedUnsupported == unsupportedPids) {
            return this
        }
        return copy(
            batteryVolts = if (clearBatteryVolts) null else batteryVolts,
            coolantTempC = if (ObdPid.COOLANT_TEMP in clearedPids) null else coolantTempC,
            rpm = if (ObdPid.ENGINE_RPM in clearedPids) null else rpm,
            intakeTempC = if (ObdPid.INTAKE_TEMP in clearedPids) null else intakeTempC,
            milOn = if (ObdPid.MIL_STATUS in clearedPids) null else milOn,
            dtcCount = if (ObdPid.MIL_STATUS in clearedPids) null else dtcCount,
            speedKmh = if (ObdPid.VEHICLE_SPEED in clearedPids) null else speedKmh,
            engineLoadPct = if (ObdPid.ENGINE_LOAD in clearedPids) null else engineLoadPct,
            throttlePct = if (ObdPid.THROTTLE_POS in clearedPids) null else throttlePct,
            intakeMapKpa = if (ObdPid.INTAKE_MAP in clearedPids) null else intakeMapKpa,
            timingAdvanceDeg = if (ObdPid.TIMING_ADVANCE in clearedPids) null else timingAdvanceDeg,
            shortFuelTrimPct = if (ObdPid.SHORT_FUEL_TRIM in clearedPids) null else shortFuelTrimPct,
            distSinceDtcKm = if (ObdPid.DIST_SINCE_DTC in clearedPids) null else distSinceDtcKm,
            unsupportedPids = resolvedUnsupported
        )
    }

    /**
     * Clears volatile live readings (RPM/coolant/voltage/etc.) on disconnect, BT-off, or reconnect
     * while consistently preserving Mode 03 DTC diagnostics and bonded adapter match count (BUG-007).
     */
    internal fun clearedForReconnect(
        status: ObdConnectionStatus,
        deviceName: String = this.deviceName,
        diagReason: ObdDiagReason = defaultObdDiagReason(enabled = true, status = status),
        lastGattStatus: Int = 0,
        bondedMatchCount: Int = this.bondedMatchCount,
        dtcScanErrorOverride: String? = null
    ): ObdLiveState {
        val effectiveErr = dtcScanErrorOverride ?: this.dtcScanError
        return ObdLiveState(
            enabled = true,
            status = status,
            deviceName = deviceName,
            diagReason = diagReason,
            lastGattStatus = lastGattStatus,
            bondedMatchCount = bondedMatchCount,
            dtcEntries = this.dtcEntries,
            lastDtcScanEpochMs = if (this.milOn == true || effectiveErr != null) 0L else this.lastDtcScanEpochMs,
            dtcScanError = effectiveErr
        )
    }

    companion object {
        private const val ENGINE_RUNNING_MIN_RPM = 300
        private const val ENGINE_RUNNING_MIN_VOLTS = 13.3

        internal fun formatVolts(volts: Double): String {
            if (!volts.isFinite()) return ""
            val scaled = volts * 10.0
            if (!scaled.isFinite()) return ""
            val tenths = scaled.roundToLong()
            val isNeg = tenths < 0L
            val absTenths = if (tenths == Long.MIN_VALUE) Long.MAX_VALUE else abs(tenths)
            val sign = if (isNeg) "-" else ""
            return "$sign${absTenths / 10L}.${absTenths % 10L}V"
        }
    }
}
