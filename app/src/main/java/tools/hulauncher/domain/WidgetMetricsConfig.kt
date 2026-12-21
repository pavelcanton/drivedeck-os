package tools.hulauncher.domain

import androidx.compose.runtime.Immutable
import java.util.EnumSet
import kotlin.math.roundToInt

/**
 * SAE J1979 Mode 01 PIDs supported by Lacetti Drive OS (Chevrolet Lacetti J200: Sirius D42 / MR-140).
 * [COOLANT_TEMP] (`0105`) is always polled as the core ECU heartbeat alongside adapter-local `ATRV`;
 * fast and slow tiers are polled strictly on demand by [Elm327SessionMachine].
 */
enum class ObdPid(
    val command: String,
    val pidHex: String,
    val isFast: Boolean
) {
    // Core ECU heartbeat (always polled alongside ATRV)
    COOLANT_TEMP("0105", "05", isFast = true),

    // Fast tier (demand-driven, capped at 3 per poll cycle with round-robin overflow)
    ENGINE_RPM("010C", "0C", isFast = true),
    VEHICLE_SPEED("010D", "0D", isFast = true),
    ENGINE_LOAD("0104", "04", isFast = true),
    THROTTLE_POS("0111", "11", isFast = true),
    INTAKE_MAP("010B", "0B", isFast = true),
    TIMING_ADVANCE("010E", "0E", isFast = true),

    // Slow tier (demand-driven, strictly max 1 piggyback per poll cycle)
    SHORT_FUEL_TRIM("0106", "06", isFast = false),
    INTAKE_TEMP("010F", "0F", isFast = false),
    DIST_SINCE_DTC("0131", "31", isFast = false),
    MIL_STATUS("0101", "01", isFast = false);

    companion object {
        /** Preserves legacy default cadence (`010C` fast + `010F`/`0101` slow). */
        val DEFAULT_DEMANDED: Set<ObdPid> = setOf(ENGINE_RPM, INTAKE_TEMP, MIL_STATUS)
    }
}

/**
 * Metrics assignable to the 4 `ObdGaugesWidget` tiles and 2 `TripComputerWidget` OBD strip slots.
 * Includes 12 OBD-II readings and 3 hybrid GPS/maintenance metrics (`requiresObd = false`).
 */
enum class ObdMetricKind(
    val titleRu: String,
    val shortRu: String,
    val requiredPid: ObdPid?,
    val requiresObd: Boolean
) {
    COOLANT_TEMP("Температура ОЖ", "ОЖ", ObdPid.COOLANT_TEMP, true),
    BATTERY_VOLTS("Напряжение АКБ", "АКБ", null, true),
    ENGINE_RPM("Обороты двигателя", "Обороты", ObdPid.ENGINE_RPM, true),
    OBD_SPEED("Скорость OBD", "OBD км/ч", ObdPid.VEHICLE_SPEED, true),
    INTAKE_TEMP("Темп. впуска", "Впуск", ObdPid.INTAKE_TEMP, true),
    ENGINE_LOAD("Нагрузка ДВС", "Нагрузка", ObdPid.ENGINE_LOAD, true),
    THROTTLE_POS("Дроссель", "Дроссель", ObdPid.THROTTLE_POS, true),
    INTAKE_MAP("Давление (ДАД)", "ДАД", ObdPid.INTAKE_MAP, true),
    TIMING_ADVANCE("УОЗ (зажигание)", "УОЗ", ObdPid.TIMING_ADVANCE, true),
    SHORT_FUEL_TRIM("Коррекция (STFT)", "STFT", ObdPid.SHORT_FUEL_TRIM, true),
    OBD_DIST_DTC("Пробег OBD (сброс DTC)", "OBD км", ObdPid.DIST_SINCE_DTC, true),
    DTC_STATUS("Ошибки ЭБУ (MIL)", "Ошибки", ObdPid.MIL_STATUS, true),
    GPS_ODOMETER("Одометр (GPS)", "Одометр", null, false),
    OIL_REMAINING("До замены масла", "До ТО", null, false),
    TRIP_DISTANCE("Пробег поездки", "Поездка", null, false)
}

/** One-tap 4-tile gauge presets for `ObdGaugesWidget`. */
enum class ObdGaugePreset(
    val labelRu: String,
    val slots: List<ObdMetricKind>
) {
    STANDARD(
        "Стандарт",
        listOf(
            ObdMetricKind.COOLANT_TEMP,
            ObdMetricKind.BATTERY_VOLTS,
            ObdMetricKind.ENGINE_RPM,
            ObdMetricKind.INTAKE_TEMP
        )
    ),
    DRIVE(
        "Драйв",
        listOf(
            ObdMetricKind.OBD_SPEED,
            ObdMetricKind.ENGINE_RPM,
            ObdMetricKind.THROTTLE_POS,
            ObdMetricKind.ENGINE_LOAD
        )
    ),
    DIAGNOSTICS(
        "Диагностика",
        listOf(
            ObdMetricKind.COOLANT_TEMP,
            ObdMetricKind.INTAKE_MAP,
            ObdMetricKind.TIMING_ADVANCE,
            ObdMetricKind.SHORT_FUEL_TRIM
        )
    ),
    MILEAGE(
        "Пробег и ТО",
        listOf(
            ObdMetricKind.OBD_DIST_DTC,
            ObdMetricKind.GPS_ODOMETER,
            ObdMetricKind.OIL_REMAINING,
            ObdMetricKind.COOLANT_TEMP
        )
    )
}

/** Metrics assignable to the 3 primary cells of `TripComputerWidget` (Trip mode). */
enum class TripCellKind(
    val titleRu: String,
    val shortRu: String,
    val requiredPid: ObdPid?,
    val requiresObd: Boolean
) {
    TRIP_DISTANCE("Пробег поездки", "Пробег", null, false),
    TRIP_TIME("Время в пути", "В пути", null, false),
    AVG_MAX_SPEED("Ср / макс скорость", "Ср / Макс", null, false),
    ODOMETER("Общий одометр", "Одометр", null, false),
    OIL_REMAINING("До замены масла", "До ТО", null, false),
    MOTO_HOURS("Моточасы ДВС", "Моточасы", null, false),
    COOLANT_TEMP("Температура ОЖ", "ОЖ", ObdPid.COOLANT_TEMP, true),
    BATTERY_VOLTS("Напряжение АКБ", "АКБ", null, true),
    ENGINE_RPM("Обороты ДВС", "Обороты", ObdPid.ENGINE_RPM, true),
    OBD_SPEED("Скорость OBD", "OBD км/ч", ObdPid.VEHICLE_SPEED, true),
    OBD_DIST_DTC("Пробег OBD (DTC)", "OBD км", ObdPid.DIST_SINCE_DTC, true)
}

/** Primary speed readout source for `SpeedometerWidget` and `NightHighwayOverlay`. */
enum class SpeedSource(val labelRu: String, val badgeRu: String) {
    GPS("GPS (GNSS)", "GPS"),
    OBD_WITH_GPS_FALLBACK("OBD → авто GPS", "OBD")
}

/** Secondary status line displayed beneath the big speed readout on `SpeedometerWidget`. */
enum class SpeedoSubMetric(
    val titleRu: String,
    val shortRu: String,
    val requiredPid: ObdPid?,
    val requiresObd: Boolean
) {
    GNSS_STATUS("Спутники GNSS", "GNSS", null, false),
    COOLANT_BATTERY("ОЖ и АКБ (OBD)", "ОЖ • АКБ", ObdPid.COOLANT_TEMP, true),
    ENGINE_RPM("Обороты ДВС", "Обороты", ObdPid.ENGINE_RPM, true),
    TRIP_DISTANCE("Пробег поездки", "Поездка", null, false),
    OIL_REMAINING("До замены масла", "До ТО", null, false),
    TRIP_TIME("Время в пути", "В пути", null, false),
    OBD_DIST_DTC("Пробег OBD (DTC)", "OBD км", ObdPid.DIST_SINCE_DTC, true)
}

/** Launcher shortcuts assignable to the 5 slots of `QuickActionsWidget`. */
enum class QuickActionKind(val titleRu: String, val subtitleRu: String) {
    ZLINK("ZLink", "AA/CP"),
    YANDEX_MAPS("Карты", "Нави"),
    YANDEX_MUSIC("Музыка", "Яндекс"),
    BT_AUDIO("BT", "Музыка"),
    RADIO_FM("Радио", "FM"),
    CAR_SCANNER("OBD", "Сканер"),
    DSP("DSP", "Звук"),
    SETTINGS("Настр.", "Тема"),
    NIGHT_HIGHWAY("Трасса", "Ночной"),
    TOGGLE_DAY_NIGHT("День/Ночь", "Режим"),
    APP_DRAWER("Прилож.", "Меню"),
    REFRESH_WEATHER("Погода", "Обнов."),
    SAVED_PLACES("Места", "Точки"),
    ROUTE_HOME("Домой", "Маршрут")
}

/** Secondary metric line displayed on `WeatherWidget`. */
enum class WeatherDetailMode(val labelRu: String, val subtitleRu: String) {
    RANGE_AND_WIND("Мин/Макс и ветер", "Диапазон °C + км/ч"),
    FEELS_AND_HUMIDITY("Ощущается и влажность", "Комфорт °C + %"),
    PRESSURE_AND_WIND("Давление и ветер", "мм рт. ст. + км/ч")
}

/**
 * Single persisted aggregate of all customizable widget slot and readout preferences.
 * Embedded as one nested field on `LauncherPrefs` so `PrefsStore` keeps its 7-method facade.
 */
@Immutable
data class WidgetPrefs(
    val obdGaugeSlots: List<ObdMetricKind> = DEFAULT_OBD_GAUGE_SLOTS,
    val tripObdStripSlots: List<ObdMetricKind> = DEFAULT_TRIP_OBD_STRIP_SLOTS,
    val tripCells: List<TripCellKind> = DEFAULT_TRIP_CELLS,
    val speedSource: SpeedSource = SpeedSource.GPS,
    val speedoSubMetric: SpeedoSubMetric = SpeedoSubMetric.GNSS_STATUS,
    val quickActionSlots: List<QuickActionKind> = DEFAULT_QUICK_ACTION_SLOTS,
    val weatherDetailMode: WeatherDetailMode = WeatherDetailMode.RANGE_AND_WIND
) {
    companion object {
        const val OBD_GAUGE_SLOT_COUNT = 4
        const val TRIP_OBD_STRIP_SLOT_COUNT = 2
        const val TRIP_CELL_COUNT = 3
        const val QUICK_ACTION_SLOT_COUNT = 5

        val DEFAULT_OBD_GAUGE_SLOTS: List<ObdMetricKind> = ObdGaugePreset.STANDARD.slots
        val DEFAULT_TRIP_OBD_STRIP_SLOTS: List<ObdMetricKind> = listOf(
            ObdMetricKind.COOLANT_TEMP,
            ObdMetricKind.BATTERY_VOLTS
        )
        val DEFAULT_TRIP_CELLS: List<TripCellKind> = listOf(
            TripCellKind.TRIP_DISTANCE,
            TripCellKind.TRIP_TIME,
            TripCellKind.AVG_MAX_SPEED
        )
        val DEFAULT_QUICK_ACTION_SLOTS: List<QuickActionKind> = listOf(
            QuickActionKind.ZLINK,
            QuickActionKind.YANDEX_MAPS,
            QuickActionKind.BT_AUDIO,
            QuickActionKind.CAR_SCANNER,
            QuickActionKind.DSP
        )
    }
}

/**
 * Narrow 6-method domain engine for widget metric sanitization, smart-swap slot editing,
 * bounded list serialization, demand-driven OBD PID calculation, and OBD/GPS speed fallback.
 */
object WidgetMetricsEngine {
    private const val MAX_RAW_LIST_CHARS = 512
    private const val MAX_DECODE_TOKENS = 16
    private const val MAX_DISPLAY_SPEED_KMH = 300
    private const val MAX_OBD_SPEED_KMH = 255

    fun sanitize(raw: WidgetPrefs): WidgetPrefs = raw.copy(
        obdGaugeSlots = normalizeSlots(
            items = raw.obdGaugeSlots,
            size = WidgetPrefs.OBD_GAUGE_SLOT_COUNT,
            defaults = WidgetPrefs.DEFAULT_OBD_GAUGE_SLOTS,
            allEntries = ObdMetricKind.entries
        ),
        tripObdStripSlots = normalizeSlots(
            items = raw.tripObdStripSlots,
            size = WidgetPrefs.TRIP_OBD_STRIP_SLOT_COUNT,
            defaults = WidgetPrefs.DEFAULT_TRIP_OBD_STRIP_SLOTS,
            allEntries = ObdMetricKind.entries
        ),
        tripCells = normalizeSlots(
            items = raw.tripCells,
            size = WidgetPrefs.TRIP_CELL_COUNT,
            defaults = WidgetPrefs.DEFAULT_TRIP_CELLS,
            allEntries = TripCellKind.entries
        ),
        quickActionSlots = normalizeSlots(
            items = raw.quickActionSlots,
            size = WidgetPrefs.QUICK_ACTION_SLOT_COUNT,
            defaults = WidgetPrefs.DEFAULT_QUICK_ACTION_SLOTS,
            allEntries = QuickActionKind.entries
        )
    )

    /**
     * Assigns [value] into [slotIndex], swapping positions if [value] already occupies another slot
     * so multi-slot widgets never show duplicate tiles.
     */
    fun <T> assignSlot(current: List<T>, slotIndex: Int, value: T): List<T> {
        if (slotIndex !in current.indices) return current
        if (current[slotIndex] == value) return current
        val next = current.toMutableList()
        val existingIdx = next.indexOf(value)
        if (existingIdx >= 0) {
            next[existingIdx] = next[slotIndex]
        }
        next[slotIndex] = value
        return next.toList()
    }

    fun encodeList(items: List<Enum<*>>): String = items.distinct().joinToString(",") { it.name }

    fun <T : Enum<T>> decodeList(
        raw: String?,
        size: Int,
        defaults: List<T>,
        allEntries: List<T>
    ): List<T> {
        if (size <= 0) return emptyList()
        if (raw.isNullOrBlank() || raw.length > MAX_RAW_LIST_CHARS) {
            return normalizeSlots(defaults, size, defaults, allEntries)
        }
        val parsed = raw.split(',', limit = MAX_DECODE_TOKENS + 1)
            .take(MAX_DECODE_TOKENS)
            .mapNotNull { token ->
                val trimmed = token.trim()
                if (trimmed.isEmpty()) null else allEntries.firstOrNull { it.name == trimmed }
            }
        return normalizeSlots(parsed, size, defaults, allEntries)
    }

    /**
     * Computes optional OBD-II Mode 01 PIDs demanded by [visibleWidgets] and [widgetPrefs].
     * Always includes [ObdPid.ENGINE_RPM] and [ObdPid.MIL_STATUS] so smart moto-hours,
     * dead-alternator (`< 12.2V`) alerts, and permanent header/rail Check Engine badges
     * remain live across all skins without wasting probes for hidden widgets.
     */
    @JvmOverloads
    fun computeRequestedObdPids(
        visibleWidgets: Set<WidgetType>,
        widgetPrefs: WidgetPrefs,
        requireSpeedForCoPilot: Boolean = false,
        requireFuelEconomyPids: Boolean = false
    ): Set<ObdPid> {
        val safe = sanitize(widgetPrefs)
        val result = EnumSet.of(ObdPid.ENGINE_RPM, ObdPid.MIL_STATUS)
        if (WidgetType.OBD_GAUGES in visibleWidgets) {
            safe.obdGaugeSlots.forEach { it.requiredPid?.let(result::add) }
        }
        if (WidgetType.TRIP_COMPUTER in visibleWidgets) {
            safe.tripObdStripSlots.forEach { it.requiredPid?.let(result::add) }
            safe.tripCells.forEach { it.requiredPid?.let(result::add) }
        }
        if (WidgetType.SPEEDOMETER in visibleWidgets) {
            if (safe.speedSource == SpeedSource.OBD_WITH_GPS_FALLBACK) result.add(ObdPid.VEHICLE_SPEED)
            safe.speedoSubMetric.requiredPid?.let(result::add)
        } else if (requireSpeedForCoPilot && safe.speedSource == SpeedSource.OBD_WITH_GPS_FALLBACK) {
            result.add(ObdPid.VEHICLE_SPEED)
        }
        if (requireFuelEconomyPids) {
            result.add(ObdPid.INTAKE_MAP)
            result.add(ObdPid.INTAKE_TEMP)
            result.add(ObdPid.ENGINE_RPM)
            result.add(ObdPid.VEHICLE_SPEED)
        }
        result.remove(ObdPid.COOLANT_TEMP)
        return result.toSet()
    }

    /**
     * Resolves display speed in km/h paired with `isFromObd`. Uses live OBD speed (`0..255`) when
     * [source] is [SpeedSource.OBD_WITH_GPS_FALLBACK] and OBD is connected, seamlessly falling back
     * to finite clamped GPS speed otherwise.
     */
    fun resolveDisplaySpeed(
        gpsSpeedKmh: Double,
        obdSpeedKmh: Int?,
        obdHasLive: Boolean,
        source: SpeedSource
    ): Pair<Int, Boolean> {
        if (source == SpeedSource.OBD_WITH_GPS_FALLBACK &&
            obdHasLive &&
            obdSpeedKmh != null &&
            obdSpeedKmh in 0..MAX_OBD_SPEED_KMH
        ) {
            return obdSpeedKmh to true
        }
        val safeGps = if (gpsSpeedKmh.isFinite() && gpsSpeedKmh >= 0.0) {
            gpsSpeedKmh.roundToInt().coerceIn(0, MAX_DISPLAY_SPEED_KMH)
        } else {
            0
        }
        return safeGps to false
    }

    private fun <T> normalizeSlots(
        items: List<T>,
        size: Int,
        defaults: List<T>,
        allEntries: List<T>
    ): List<T> {
        if (size <= 0) return emptyList()
        val initialCap = minOf(
            size.toLong(),
            items.size.toLong() + defaults.size.toLong() + allEntries.size.toLong()
        )
        val tableCap = ((initialCap * 4L) / 3L + 1L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val unique = LinkedHashSet<T>(tableCap)
        for (item in items) {
            if (unique.size >= size) break
            unique.add(item)
        }
        for (fallback in defaults) {
            if (unique.size >= size) break
            unique.add(fallback)
        }
        for (entry in allEntries) {
            if (unique.size >= size) break
            unique.add(entry)
        }
        return unique.toList()
    }
}
