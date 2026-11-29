package tools.hulauncher.domain

import kotlin.math.abs
import kotlin.math.roundToLong

enum class CoolantThermalZone(val labelRu: String) {
    COLD("Прогрев"),
    NORMAL("Норма"),
    WARM("Горячо"),
    OVERHEAT("Перегрев!")
}

enum class EngineEmergencyAlert(
    val priority: Int,
    val titleRu: String,
    val hintRu: String
) {
    OVERHEAT(
        priority = 4,
        titleRu = "ПЕРЕГРЕВ ОЖ",
        hintRu = "Остановите двигатель и проверьте охлаждение"
    ),
    VOLTAGE_HIGH(
        priority = 3,
        titleRu = "ПЕРЕЗАРЯД АКБ",
        hintRu = "Напряжение выше 15.2V — проверьте регулятор"
    ),
    ALTERNATOR_LOW(
        priority = 2,
        titleRu = "НЕТ ЗАРЯДА ГЕНЕРАТОРА",
        hintRu = "Ниже 12.2V при работающем двигателе"
    ),
    BATTERY_LOW(
        priority = 1,
        titleRu = "НИЗКИЙ ЗАРЯД АКБ",
        hintRu = "Напряжение ниже 11.8V"
    )
}

sealed interface WarmupEvent {
    data class WarmedUp(val tempC: Int) : WarmupEvent
}

/**
 * Pure JVM one-shot engine warmup tracker for Chevrolet Lacetti winter starts.
 * Starts [State.UNKNOWN] so reconnecting to an already-warm engine (or returning from Car Scanner)
 * never emits a false warmup banner; arms [State.ARMED_COLD] on `< 50°C`, fires once at `>= 50°C`,
 * and re-arms only after cooling strictly below `42°C` (`<= 41°C`).
 */
class EngineWarmupTracker {
    enum class State {
        UNKNOWN,
        ARMED_COLD,
        NOTIFIED
    }

    @Volatile
    var state: State = State.UNKNOWN
        private set

    fun onReading(hasLiveReadings: Boolean, coolantTempC: Int?): WarmupEvent? {
        if (!hasLiveReadings || coolantTempC == null) return null
        synchronized(this) {
            return when (state) {
                State.UNKNOWN -> {
                    state = if (coolantTempC < EngineThermalMonitor.WARMUP_THRESHOLD_C) {
                        State.ARMED_COLD
                    } else {
                        State.NOTIFIED
                    }
                    null
                }
                State.ARMED_COLD -> {
                    if (coolantTempC >= EngineThermalMonitor.WARMUP_THRESHOLD_C) {
                        state = State.NOTIFIED
                        if (coolantTempC < EngineThermalMonitor.OVERHEAT_COOLANT_C) {
                            WarmupEvent.WarmedUp(coolantTempC)
                        } else {
                            null
                        }
                    } else {
                        null
                    }
                }
                State.NOTIFIED -> {
                    if (coolantTempC < EngineThermalMonitor.WARMUP_REARM_BELOW_C) {
                        state = State.ARMED_COLD
                    }
                    null
                }
            }
        }
    }

    fun reset() {
        synchronized(this) {
            state = State.UNKNOWN
        }
    }
}

/**
 * Pure 4-method facade classifying Lacetti J200 coolant thermal zones and prioritizing
 * live OBD emergency alerts (`OVERHEAT > VOLTAGE_HIGH > ALTERNATOR_LOW > BATTERY_LOW`).
 */
object EngineThermalMonitor {
    const val WARMUP_THRESHOLD_C = 50
    const val WARMUP_REARM_BELOW_C = 42
    const val WARM_COOLANT_C = 98
    const val OVERHEAT_COOLANT_C = 103
    const val VOLTAGE_HIGH_V = 15.2
    const val ALTERNATOR_LOW_V = 12.2
    const val BATTERY_LOW_V = 11.8

    fun classifyCoolant(tempC: Int?): CoolantThermalZone? {
        if (tempC == null) return null
        return when {
            tempC < WARMUP_THRESHOLD_C -> CoolantThermalZone.COLD
            tempC < WARM_COOLANT_C -> CoolantThermalZone.NORMAL
            tempC < OVERHEAT_COOLANT_C -> CoolantThermalZone.WARM
            else -> CoolantThermalZone.OVERHEAT
        }
    }

    fun evaluateEmergencyAlert(
        hasLiveReadings: Boolean,
        coolantTempC: Int?,
        batteryVolts: Double?,
        engineRunning: Boolean
    ): EngineEmergencyAlert? {
        if (!hasLiveReadings) return null
        if (coolantTempC != null && coolantTempC >= OVERHEAT_COOLANT_C) {
            return EngineEmergencyAlert.OVERHEAT
        }
        val volts = batteryVolts?.takeIf { it.isFinite() } ?: return null
        return when {
            volts > VOLTAGE_HIGH_V -> EngineEmergencyAlert.VOLTAGE_HIGH
            engineRunning && volts < ALTERNATOR_LOW_V -> EngineEmergencyAlert.ALTERNATOR_LOW
            volts < BATTERY_LOW_V -> EngineEmergencyAlert.BATTERY_LOW
            else -> null
        }
    }

    fun shouldShowAlert(
        active: EngineEmergencyAlert?,
        dismissed: EngineEmergencyAlert?
    ): Boolean = active != null && (dismissed == null || active.priority > dismissed.priority)

    fun formatAlertMessage(
        alert: EngineEmergencyAlert,
        coolantTempC: Int?,
        batteryVolts: Double?
    ): String {
        val metric = when (alert) {
            EngineEmergencyAlert.OVERHEAT -> coolantTempC?.let { "${it}°C" }
            EngineEmergencyAlert.VOLTAGE_HIGH,
            EngineEmergencyAlert.ALTERNATOR_LOW,
            EngineEmergencyAlert.BATTERY_LOW -> batteryVolts
                ?.takeIf { it.isFinite() && (it * 10.0).isFinite() && abs(it) <= 999.9 }
                ?.let { v ->
                    val tenths = (v * 10.0).roundToLong()
                    val sign = if (tenths < 0L) "-" else ""
                    val a = abs(tenths)
                    "$sign${a / 10L}.${a % 10L}V"
                }
        }
        return if (metric != null) "${alert.titleRu} • $metric" else alert.titleRu
    }
}
