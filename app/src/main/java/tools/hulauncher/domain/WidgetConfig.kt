package tools.hulauncher.domain

import androidx.compose.runtime.Immutable
import java.util.Locale

enum class LauncherSkin(val titleRu: String, val subtitleRu: String) {
    AMBIENT_HORIZON("Ambient Horizon", "Атмосферные часы, приветствие и настраиваемая полка с 3D-картой"),
    TEYES_COCKPIT("Teyes Cockpit", "Левый рельс, большой плеер, 3D-карта и радио-волна"),
    NIGHT_DRIVE("Night Drive", "Классический 2-колоночный кокпит с нижней панелью")
}

enum class WidgetType(val titleRu: String, val shortRu: String) {
    MAP_3D("3D-Карта Сибири", "Карта"),
    MEDIA("Музыка (Большие кнопки)", "Музыка"),
    RADIO("FM Радио", "Радио"),
    SPEEDOMETER("Спидометр GPS", "Скорость"),
    WEATHER("Погода (4G / кэш)", "Погода"),
    TRIP_COMPUTER("Поездка / OBD", "Поездка"),
    PINNED_APPS("Закреплённые приложения", "Приложения"),
    QUICK_ACTIONS("Быстрый старт (ZLink / BT)", "Быстрый старт"),
    THIRD_PARTY_WIDGET("Виджет Android (Car Scanner и др.)", "Android виджет"),
    OBD_GAUGES("Приборы OBD-II (ОЖ / АКБ / об)", "OBD Приборы")
}

enum class WidgetSize(val label: String, val weight: Float) {
    S("S", 0.85f),
    M("M", 1.15f),
    L("L", 1.65f);

    fun next(): WidgetSize = when (this) {
        S -> M
        M -> L
        L -> S
    }
}

enum class TextTintMode(val labelRu: String) {
    DEFAULT("Стандарт"),
    ACCENT_TINTED("В цвет акцента"),
    CUSTOM_HUE("Свой цвет текста")
}

@Immutable
data class WidgetSlotConfig(
    val type: WidgetType,
    val visible: Boolean = true,
    val size: WidgetSize = WidgetSize.M
)

/**
 * Pure state manipulation & compact serialization for per-skin modular widget layouts.
 */
object WidgetLayoutEngine {
    const val MAX_ENCODED_LEN = 2048
    private const val MAX_DECODE_TOKENS = 64
    private val WIDGET_TYPE_BY_NAME: Map<String, WidgetType> = WidgetType.entries.associateBy { it.name }
    private val WIDGET_SIZE_BY_NAME: Map<String, WidgetSize> = WidgetSize.entries.associateBy { it.name }

    fun defaultSlotsFor(skin: LauncherSkin): List<WidgetSlotConfig> = when (skin) {
        LauncherSkin.AMBIENT_HORIZON -> listOf(
            WidgetSlotConfig(WidgetType.MAP_3D, visible = true, size = WidgetSize.L),
            WidgetSlotConfig(WidgetType.MEDIA, visible = true, size = WidgetSize.M),
            WidgetSlotConfig(WidgetType.WEATHER, visible = true, size = WidgetSize.S),
            WidgetSlotConfig(WidgetType.SPEEDOMETER, visible = true, size = WidgetSize.S),
            WidgetSlotConfig(WidgetType.RADIO, visible = false, size = WidgetSize.M),
            WidgetSlotConfig(WidgetType.TRIP_COMPUTER, visible = false, size = WidgetSize.S),
            WidgetSlotConfig(WidgetType.PINNED_APPS, visible = false, size = WidgetSize.M),
            WidgetSlotConfig(WidgetType.QUICK_ACTIONS, visible = false, size = WidgetSize.S),
            WidgetSlotConfig(WidgetType.THIRD_PARTY_WIDGET, visible = false, size = WidgetSize.M),
            WidgetSlotConfig(WidgetType.OBD_GAUGES, visible = false, size = WidgetSize.M)
        )
        LauncherSkin.TEYES_COCKPIT -> listOf(
            // Grouped by visual columns (Left: MEDIA, PINNED_APPS, WEATHER; Right: MAP_3D, RADIO) so 1-tap reorder works immediately
            WidgetSlotConfig(WidgetType.MEDIA, visible = true, size = WidgetSize.M),
            WidgetSlotConfig(WidgetType.PINNED_APPS, visible = true, size = WidgetSize.M),
            WidgetSlotConfig(WidgetType.WEATHER, visible = true, size = WidgetSize.S),
            WidgetSlotConfig(WidgetType.MAP_3D, visible = true, size = WidgetSize.L),
            WidgetSlotConfig(WidgetType.RADIO, visible = true, size = WidgetSize.M),
            WidgetSlotConfig(WidgetType.SPEEDOMETER, visible = false, size = WidgetSize.S),
            WidgetSlotConfig(WidgetType.TRIP_COMPUTER, visible = false, size = WidgetSize.S),
            WidgetSlotConfig(WidgetType.QUICK_ACTIONS, visible = false, size = WidgetSize.S),
            WidgetSlotConfig(WidgetType.THIRD_PARTY_WIDGET, visible = false, size = WidgetSize.M),
            WidgetSlotConfig(WidgetType.OBD_GAUGES, visible = false, size = WidgetSize.M)
        )
        LauncherSkin.NIGHT_DRIVE -> listOf(
            WidgetSlotConfig(WidgetType.MAP_3D, visible = true, size = WidgetSize.L),
            WidgetSlotConfig(WidgetType.RADIO, visible = true, size = WidgetSize.M),
            WidgetSlotConfig(WidgetType.QUICK_ACTIONS, visible = true, size = WidgetSize.S),
            WidgetSlotConfig(WidgetType.MEDIA, visible = true, size = WidgetSize.M),
            WidgetSlotConfig(WidgetType.TRIP_COMPUTER, visible = true, size = WidgetSize.S),
            WidgetSlotConfig(WidgetType.WEATHER, visible = true, size = WidgetSize.S),
            WidgetSlotConfig(WidgetType.SPEEDOMETER, visible = false, size = WidgetSize.S),
            WidgetSlotConfig(WidgetType.PINNED_APPS, visible = false, size = WidgetSize.M),
            WidgetSlotConfig(WidgetType.THIRD_PARTY_WIDGET, visible = false, size = WidgetSize.M),
            WidgetSlotConfig(WidgetType.OBD_GAUGES, visible = false, size = WidgetSize.M)
        )
    }

    fun toggleVisibility(slots: List<WidgetSlotConfig>, type: WidgetType): List<WidgetSlotConfig> =
        slots.map { if (it.type == type) it.copy(visible = !it.visible) else it }

    internal fun setVisible(slots: List<WidgetSlotConfig>, type: WidgetType, visible: Boolean): List<WidgetSlotConfig> =
        slots.map { if (it.type == type) it.copy(visible = visible) else it }

    fun cycleSize(slots: List<WidgetSlotConfig>, type: WidgetType): List<WidgetSlotConfig> =
        slots.map { if (it.type == type) it.copy(size = it.size.next()) else it }

    fun moveSlot(slots: List<WidgetSlotConfig>, type: WidgetType, delta: Int): List<WidgetSlotConfig> {
        val idx = slots.indexOfFirst { it.type == type }
        if (idx < 0) return slots
        val targetIdx = (idx.toLong() + delta.toLong()).coerceIn(0L, slots.lastIndex.toLong()).toInt()
        if (targetIdx == idx) return slots
        val mutable = slots.toMutableList()
        val item = mutable.removeAt(idx)
        mutable.add(targetIdx, item)
        return mutable.toList()
    }

    /**
     * Swaps [type] with its immediate visible neighbor at `groupIdx + delta` inside [groupTypes]
     * (e.g. a single rendered column in Teyes Cockpit or all visible widgets in Ambient/Night Drive),
     * so every on-screen Edit Mode tap produces an immediate visible swap instead of stepping over
     * hidden slots or widgets in another column.
     */
    fun moveWithinGroup(
        slots: List<WidgetSlotConfig>,
        type: WidgetType,
        groupTypes: List<WidgetType>,
        delta: Int
    ): List<WidgetSlotConfig> {
        if (delta == 0 || groupTypes.size < 2) return slots
        val groupIdx = groupTypes.indexOf(type)
        if (groupIdx < 0) return slots
        val neighborGroupIdx = (groupIdx.toLong() + delta.toLong()).coerceIn(0L, groupTypes.lastIndex.toLong()).toInt()
        if (neighborGroupIdx == groupIdx) return slots
        val neighborType = groupTypes[neighborGroupIdx]
        val idxA = slots.indexOfFirst { it.type == type }
        val idxB = slots.indexOfFirst { it.type == neighborType }
        if (idxA < 0 || idxB < 0 || idxA == idxB) return slots
        val mutable = slots.toMutableList()
        val tmp = mutable[idxA]
        mutable[idxA] = mutable[idxB]
        mutable[idxB] = tmp
        return mutable.toList()
    }

    fun encode(slots: List<WidgetSlotConfig>): String =
        slots.distinctBy { it.type }
            .joinToString(";") { "${it.type.name}:${if (it.visible) 1 else 0}:${it.size.name}" }

    fun decode(raw: String?, skin: LauncherSkin): List<WidgetSlotConfig> {
        val defaults = defaultSlotsFor(skin)
        if (raw.isNullOrBlank() || raw.length > MAX_ENCODED_LEN) return defaults
        val seen = LinkedHashSet<WidgetType>()
        val parsed = raw.split(';', limit = MAX_DECODE_TOKENS + 1)
            .take(MAX_DECODE_TOKENS)
            .mapNotNull { entry ->
                val parts = entry.split(':', limit = 4)
                if (parts.size != 3) return@mapNotNull null
                val type = WIDGET_TYPE_BY_NAME[parts[0].trim()] ?: return@mapNotNull null
                val visible = parseVisibilityToken(parts[1]) ?: return@mapNotNull null
                if (!seen.add(type)) return@mapNotNull null
                val size = WIDGET_SIZE_BY_NAME[parts[2].trim()] ?: WidgetSize.M
                WidgetSlotConfig(type, visible, size)
            }
        if (parsed.isEmpty()) return defaults
        // Append any missing or newly introduced widget types so all 10 are always configurable
        val missing = defaults.filter { it.type !in seen }
        return parsed + missing
    }

    private fun parseVisibilityToken(raw: String): Boolean? = when (raw.trim().lowercase(Locale.ROOT)) {
        "1", "true" -> true
        "0", "false" -> false
        else -> null
    }
}
