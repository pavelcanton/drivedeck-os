package tools.hulauncher.automotive

import androidx.compose.runtime.Immutable
import tools.hulauncher.domain.ObdDiagReason
import java.util.Locale
import kotlin.math.round

enum class HealthStatus(val labelRu: String) {
    OK("ОК"),
    WARN("Внимание"),
    OFFLINE("Нет связи"),
    RESTRICTED("Ограничено ОС")
}

enum class MbtilesDiagnosticCode(val labelRu: String, val hintRu: String) {
    OK("Карта активна", "Оффлайн-архив готов к работе."),
    UNVALIDATED("Не проверен", "Нажмите «Обновить SD» для проверки архива."),
    MISSING_FILE("Файл не найден", "Положите .mbtiles в /sdcard/Maps и нажмите «Обновить SD»."),
    PERMISSION_DENIED("Нет доступа к SD", "Разрешите доступ к хранилищу в настройках Android."),
    CORRUPT_SQLITE("Повреждённый SQLite", "Перезапишите архив .mbtiles на SD-карту без обрыва копирования."),
    EMPTY_TILES("Пустой архив", "Таблица tiles не содержит валидных WebP/PNG тайлов."),
    SYMLINK_BLOCKED("Заблокирован symlink", "Используйте обычный файл .mbtiles, а не символическую ссылку."),
    WAL_UNSUPPORTED("Архив в режиме WAL", "Пересоберите .mbtiles с journal_mode=DELETE (WAL не поддерживается)."),
    OVERSIZE_ARCHIVE("Превышен лимит 512 МБ", "Уменьшите регион внешнего .mbtiles до 512 МБ."),
    INSUFFICIENT_SPACE("Недостаточно памяти", "Освободите размер архива + 256 МБ во внутренней памяти.")
}

@Immutable
data class SubsystemHealthItem(
    val id: String,
    val titleRu: String,
    val status: HealthStatus,
    val detailRu: String,
    val actionHintRu: String? = null
)

@Immutable
data class HealthDiagnosticsInput(
    val hasGpsFix: Boolean,
    val satellitesUsed: Int,
    val hasLocationPermission: Boolean,
    val obdEnabled: Boolean,
    val obdConnected: Boolean,
    val obdPermissionDenied: Boolean,
    val mbtilesCode: MbtilesDiagnosticCode,
    val externalMbtilesTileCount: Int,
    val notifListenerBound: Boolean,
    val isLowRamDevice: Boolean,
    val fmRadioAvailable: Boolean,
    val audioMuted: Boolean,
    val canLightActive: Boolean,
    val prefsHealthy: Boolean,
    val backupExists: Boolean,
    val obdDiagReason: ObdDiagReason = ObdDiagReason.NONE,
    val obdLastGattStatus: Int = 0,
    val tileLastTierLabel: String = ""
)

/**
 * Pure-JVM 6-subsystem in-car health strip evaluator (truthful GPS, low_ram-aware
 * NotificationListener, reason-coded MBTiles, CAN-light) and PII-redacted support report builder.
 */
object SubsystemHealthDiagnostics {
    private val MAC_RE = Regex("""(?i)\b(?:[0-9A-F]{2}([-:]))(?:[0-9A-F]{2}\1){4}[0-9A-F]{2}\b""")
    private val IPV4_EMBEDDED_IPV6_RE = Regex(
        """(?i)(?<![0-9A-F:])(?:(?:[0-9A-F]{1,4}:){6}|(?:[0-9A-F]{1,4}:){1,5}:(?:[0-9A-F]{1,4}:){0,4}|::(?:[0-9A-F]{1,4}:){0,5})(?:(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)\.){3}(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)(?:%[A-Za-z0-9_-]++(?:\.[A-Za-z0-9_-]++)*+|(?!\d)(?!\.\d))"""
    )
    private val IPV4_RE = Regex(
        """(?<!\d)(?<!\d\.)(?:(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)\.){3}(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)(?!\d)(?!\.\d)"""
    )
    private val IPV6_RE = Regex(
        """(?i)(?<![0-9A-F:])(?:(?:[0-9A-F]{1,4}:){7}[0-9A-F]{1,4}|(?:[0-9A-F]{1,4}:){1,7}:|(?:[0-9A-F]{1,4}:){1,6}:[0-9A-F]{1,4}|(?:[0-9A-F]{1,4}:){1,5}(?::[0-9A-F]{1,4}){1,2}|(?:[0-9A-F]{1,4}:){1,4}(?::[0-9A-F]{1,4}){1,3}|(?:[0-9A-F]{1,4}:){1,3}(?::[0-9A-F]{1,4}){1,4}|(?:[0-9A-F]{1,4}:){1,2}(?::[0-9A-F]{1,4}){1,5}|[0-9A-F]{1,4}:(?::[0-9A-F]{1,4}){1,6}|:(?::[0-9A-F]{1,4}){1,7})(?:%[A-Za-z0-9_-]++(?:\.[A-Za-z0-9_-]++)*+|(?![0-9A-F:]))"""
    )
    private val EMAIL_RE = Regex("""\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}\b""")
    private val PHONE_RE = Regex(
        """(?<!\d)(?:\+7|8)(?:[ \t\-()]*\d){10}(?!\d)|(?<![\dA-Za-z])\+[1-9](?:[ \t\-()]*\d){9,14}(?!\d)"""
    )
    private val KEYED_LAT_LON_RE = Regex(
        """(?i)(?<![A-Za-z0-9_])["']?(?:m?lat(?:itude)?|lat_(?:to|from))["']?[ \t]*+[:=][ \t]*+["']?([+-]?\d{1,3}[.,]\d{3,}+)["']?[ \t\r\n,;+&]*+["']?(?:m?lon(?:gitude)?|lng|lon_(?:to|from))["']?[ \t]*+[:=][ \t]*+["']?([+-]?\d{1,3}[.,]\d{3,}+)["']?(?![\dA-Za-z_])"""
    )
    private val KEYED_LON_LAT_RE = Regex(
        """(?i)(?<![A-Za-z0-9_])["']?(?:m?lon(?:gitude)?|lng|lon_(?:to|from))["']?[ \t]*+[:=][ \t]*+["']?([+-]?\d{1,3}[.,]\d{3,}+)["']?[ \t\r\n,;+&]*+["']?(?:m?lat(?:itude)?|lat_(?:to|from))["']?[ \t]*+[:=][ \t]*+["']?([+-]?\d{1,3}[.,]\d{3,}+)["']?(?![\dA-Za-z_])"""
    )
    private val SINGLE_KEYED_LAT_RE = Regex(
        """(?i)(?<![A-Za-z0-9_])(["']?(?:m?lat(?:itude)?|lat_(?:to|from))["']?[ \t]*+[:=][ \t]*+)(["']?)([+-]?\d{1,3}[.,]\d{3,}+)\2(?![\dA-Za-z_])"""
    )
    private val SINGLE_KEYED_LON_RE = Regex(
        """(?i)(?<![A-Za-z0-9_])(["']?(?:m?lon(?:gitude)?|lng|lon_(?:to|from))["']?[ \t]*+[:=][ \t]*+)(["']?)([+-]?\d{1,3}[.,]\d{3,}+)\2(?![\dA-Za-z_])"""
    )
    private val EXACT_COORD_RE = Regex(
        """(?<![\dA-Za-z_+-])([+-]?\d{1,3}\.\d{3,}+)(?:[ \t]|%20)*+(?:[,;]|%2[Cc])(?:[ \t]|%20)*+([+-]?\d{1,3}\.\d{3,}+)\b|(?<![\dA-Za-z_+-])([+-]?\d{1,3},\d{3,}+)[ \t]*+[,;][ \t]*+([+-]?\d{1,3},\d{3,}+)\b"""
    )
    private val AUTH_HEADER_RE = Regex("""(?i)(?<![A-Za-z0-9_-])["']?(authorization)["']?[ \t]*+[:=][ \t]*+[^\r\n]++""")
    private val COOKIE_HEADER_RE = Regex("""(?i)(?<![A-Za-z0-9_-])["']?(set-cookie|cookie)["']?[ \t]*+[:=][ \t]*+[^\r\n]++""")
    private val TOKEN_RE = Regex(
        """(?i)(?<![A-Za-z0-9_-])["']?(x[-_]?api[-_]?key|api[-_]?key|apikey|access[-_]?token|refresh[-_]?token|id[-_]?token|auth[-_]?token|client[-_]?secret|session[-_]?id|passwd|password|secret|token)["']?[ \t]*+[:=][ \t]*+(?:(?:bearer|basic|token|digest|ntlm|apikey)[ \t]++)?(?:"(?:\\[^\r\n]|[^"\\\r\n])*+(?:\\)?"?+|'(?:\\[^\r\n]|[^'\\\r\n])*+(?:\\)?'?+|\[SECRET_REDACTED\]|[^\s,;"'}\]]++)"""
    )
    private val BEARER_RE = Regex(
        """(?i)\b(bearer)[ \t]++(?:"(?:\\[^\r\n]|[^"\\\r\n])*+(?:\\)?"?+|'(?:\\[^\r\n]|[^'\\\r\n])*+(?:\\)?'?+|\[SECRET_REDACTED\]|[A-Za-z0-9._~+/=-]++)"""
    )
    private val JWT_RE = Regex("""(?<![A-Za-z0-9_-])eyJ[A-Za-z0-9_-]{6,}+\.eyJ[A-Za-z0-9_-]{6,}+\.[A-Za-z0-9_-]{6,}+(?![A-Za-z0-9_-])""")

    fun evaluate(input: HealthDiagnosticsInput): List<SubsystemHealthItem> {
        val gps = when {
            !input.hasLocationPermission -> SubsystemHealthItem(
                "gps", "GPS / ГЛОНАСС", HealthStatus.WARN,
                "Нет разрешения на геолокацию", "Выдайте доступ к геопозиции в Настройках"
            )
            input.hasGpsFix -> SubsystemHealthItem(
                "gps", "GPS / ГЛОНАСС", HealthStatus.OK,
                "Фикс активен (${input.satellitesUsed} спутн.)"
            )
            else -> SubsystemHealthItem(
                "gps", "GPS / ГЛОНАСС", HealthStatus.OFFLINE,
                "Поиск спутников (${input.satellitesUsed} исп.)", "Проверьте антенну GPS / выезд из паркинга"
            )
        }

        val obd = when {
            !input.obdEnabled -> SubsystemHealthItem(
                "obd", "OBD-II BLE", HealthStatus.OFFLINE,
                "Отключён в настройках", "Включите OBD-II в Настройках → Система"
            )
            input.obdPermissionDenied -> SubsystemHealthItem(
                "obd", "OBD-II BLE", HealthStatus.WARN,
                "Нет разрешения Bluetooth", "Нажмите «Разрешить BT»"
            )
            input.obdConnected -> SubsystemHealthItem(
                "obd", "OBD-II BLE", HealthStatus.OK,
                "Адаптер ELM327 подключён"
            )
            input.obdDiagReason != ObdDiagReason.NONE -> SubsystemHealthItem(
                "obd", "OBD-II BLE", HealthStatus.WARN,
                if (input.obdLastGattStatus != 0) "${input.obdDiagReason.causeRu} (GATT ${input.obdLastGattStatus})"
                else input.obdDiagReason.causeRu,
                if (input.obdDiagReason.showBluetoothSettings) "Откройте «Настройки BT» для проверки ELM327"
                else "Проверьте питание и подключение адаптера ELM327"
            )
            else -> SubsystemHealthItem(
                "obd", "OBD-II BLE", HealthStatus.OFFLINE,
                "Ожидание адаптера ELM327", "Проверьте питание адаптера в разъёме OBD"
            )
        }

        val maps = when (input.mbtilesCode) {
            MbtilesDiagnosticCode.OK -> SubsystemHealthItem(
                "maps", "Оффлайн-карты", HealthStatus.OK,
                if (input.externalMbtilesTileCount > 0) "Внешний MBTiles (${input.externalMbtilesTileCount} тайл.)"
                else "Встроенная карта Сибири активна"
            )
            MbtilesDiagnosticCode.MISSING_FILE -> SubsystemHealthItem(
                "maps", "Оффлайн-карты", HealthStatus.OK,
                "Встроенная карта (внешний SD не найден)", input.mbtilesCode.hintRu
            )
            else -> SubsystemHealthItem(
                "maps", "Оффлайн-карты", HealthStatus.WARN,
                input.mbtilesCode.labelRu, input.mbtilesCode.hintRu
            )
        }

        val media = when {
            input.notifListenerBound -> SubsystemHealthItem(
                "media", "Медиа и навигация", HealthStatus.OK,
                "Доступ к уведомлениям активен"
            )
            input.isLowRamDevice -> SubsystemHealthItem(
                "media", "Медиа и навигация", HealthStatus.RESTRICTED,
                "Android low_ram блокирует UI-переключатель",
                "Используйте BT/AVRCP или системный плеер; доступ к уведомлениям открывается через ADB"
            )
            else -> SubsystemHealthItem(
                "media", "Медиа и навигация", HealthStatus.WARN,
                "Нет доступа к уведомлениям", "Откройте «Доступ к уведомлениям»"
            )
        }

        val audio = SubsystemHealthItem(
            "audio", "Радио и звук",
            if (input.audioMuted) HealthStatus.WARN else HealthStatus.OK,
            buildString {
                append(if (input.fmRadioAvailable) "FM-тюнер готов" else "FM без OEM-сервиса")
                if (input.audioMuted) append(" • Звук выкл")
                if (input.canLightActive) append(" • CAN-габариты")
            }
        )

        val storage = if (input.prefsHealthy) {
            SubsystemHealthItem(
                "storage", "Хранилище и бэкап",
                HealthStatus.OK,
                if (input.backupExists) "Настройки в норме • backup.json найден" else "Настройки в норме • бэкап не создан",
                if (!input.backupExists) "Создайте бэкап в Настройках → Система" else null
            )
        } else {
            SubsystemHealthItem(
                "storage", "Хранилище и бэкап",
                HealthStatus.WARN,
                if (input.backupExists) "Ошибка чтения настроек • доступен backup.json" else "Ошибка чтения настроек • бэкап не создан",
                if (input.backupExists) {
                    "Восстановите настройки из backup.json в Настройках → Система"
                } else {
                    "Проверьте память устройства и пересохраните настройки в Настройках → Система"
                }
            )
        }

        return listOf(gps, obd, maps, media, audio, storage)
    }

    /** Scrubs PII (exact/keyed GPS coordinates, MACs, phones, emails, tokens/Authorization headers) from text. */
    fun redactPii(raw: String): String {
        var out = raw
        out = AUTH_HEADER_RE.replace(out) { m -> "${m.groupValues[1]}=[SECRET_REDACTED]" }
        out = COOKIE_HEADER_RE.replace(out) { m -> "${m.groupValues[1]}=[SECRET_REDACTED]" }
        out = TOKEN_RE.replace(out) { m -> "${m.groupValues[1]}=[SECRET_REDACTED]" }
        out = BEARER_RE.replace(out) { m -> "${m.groupValues[1]} [SECRET_REDACTED]" }
        out = JWT_RE.replace(out, "[SECRET_REDACTED]")
        out = MAC_RE.replace(out, "[MAC_REDACTED]")
        out = IPV4_EMBEDDED_IPV6_RE.replace(out, "[IP_REDACTED]")
        out = IPV6_RE.replace(out, "[IP_REDACTED]")
        out = IPV4_RE.replace(out, "[IP_REDACTED]")
        out = EMAIL_RE.replace(out, "[EMAIL_REDACTED]")
        out = PHONE_RE.replace(out, "[PHONE_REDACTED]")
        out = KEYED_LAT_LON_RE.replace(out) { m -> formatApproxCoordOrKeep(m.groupValues[1], m.groupValues[2], m.value, allowSwapped = false) }
        out = KEYED_LON_LAT_RE.replace(out) { m -> formatApproxCoordOrKeep(m.groupValues[2], m.groupValues[1], m.value, allowSwapped = false) }
        out = EXACT_COORD_RE.replace(out) { m ->
            val latRaw = m.groupValues[1].ifEmpty { m.groupValues[3] }
            val lonRaw = m.groupValues[2].ifEmpty { m.groupValues[4] }
            formatApproxCoordOrKeep(latRaw, lonRaw, m.value, allowSwapped = true)
        }
        out = SINGLE_KEYED_LAT_RE.replace(out) { m ->
            formatApproxSingleCoordOrKeep(m.groupValues[1], m.groupValues[2], m.groupValues[3], 90.0, m.value)
        }
        out = SINGLE_KEYED_LON_RE.replace(out) { m ->
            formatApproxSingleCoordOrKeep(m.groupValues[1], m.groupValues[2], m.groupValues[3], 180.0, m.value)
        }
        return out
    }

    private fun formatApproxSingleCoordOrKeep(
        prefix: String,
        quote: String,
        rawVal: String,
        maxAbs: Double,
        original: String
    ): String {
        val v = rawVal.replace(',', '.').toDoubleOrNull()
        if (v != null && v in -maxAbs..maxAbs) {
            val rounded = StrictJsonGuard.canonicalizeZero(round(v * 10.0) / 10.0)
            return "$prefix$quote[COORD_APPROX_${"%.1f".format(Locale.ROOT, rounded)}]$quote"
        }
        return original
    }

    private fun formatApproxCoordOrKeep(
        aRaw: String,
        bRaw: String,
        original: String,
        allowSwapped: Boolean = false
    ): String {
        val a = aRaw.replace(',', '.').toDoubleOrNull()
        val b = bRaw.replace(',', '.').toDoubleOrNull()
        if (a != null && b != null) {
            val (lat, lon) = when {
                a in -90.0..90.0 && b in -180.0..180.0 -> a to b
                allowSwapped && a in -180.0..180.0 && b in -90.0..90.0 -> b to a
                else -> return original
            }
            val rLat = StrictJsonGuard.canonicalizeZero(round(lat * 10.0) / 10.0)
            val rLon = StrictJsonGuard.canonicalizeZero(round(lon * 10.0) / 10.0)
            return "[COORD_APPROX_${"%.1f".format(Locale.ROOT, rLat)},${"%.1f".format(Locale.ROOT, rLon)}]"
        }
        return original
    }

    private fun truncateRedactedSafely(redacted: String, maxChars: Int): String {
        if (redacted.length <= maxChars) return redacted
        var cut = if (redacted[maxChars - 1].isHighSurrogate()) maxChars - 1 else maxChars
        val openBracket = redacted.lastIndexOf('[', cut - 1)
        val closeBracket = redacted.lastIndexOf(']', cut - 1)
        if (openBracket > closeBracket) cut = openBracket
        return redacted.substring(0, cut).trimEnd()
    }

    /** Formats a human-readable, PII-redacted support report safe to share in GitHub issues. */
    fun formatRedactedSupportReport(
        appVersion: String,
        sdkInt: Int,
        deviceModel: String,
        items: List<SubsystemHealthItem>,
        extraNotes: String = "",
        utcTimestamp: String = "",
        buildId: String = "",
        isLowRamDevice: Boolean? = null,
        tileLastTierLabel: String = "",
        obdDiagLabel: String = ""
    ): String {
        val safeModel = truncateRedactedSafely(redactPii(deviceModel.trim()), 48)
        val sb = StringBuilder(512)
        sb.appendLine("=== DriveDeck OS Redacted Support Report ===")
        sb.appendLine("Version: ${redactPii(appVersion)} | Android API: $sdkInt | Device: $safeModel")
        if (utcTimestamp.isNotBlank() || buildId.isNotBlank() || isLowRamDevice != null) {
            val utcPart = if (utcTimestamp.isNotBlank()) "UTC: ${redactPii(utcTimestamp)}" else ""
            val buildPart = if (buildId.isNotBlank()) "Build: ${redactPii(buildId)}" else ""
            val ramPart = if (isLowRamDevice != null) "low_ram: $isLowRamDevice" else ""
            sb.appendLine(listOf(utcPart, buildPart, ramPart).filter { it.isNotEmpty() }.joinToString(" | "))
        }
        if (tileLastTierLabel.isNotBlank() || obdDiagLabel.isNotBlank()) {
            val tierPart = "Map Tier: ${redactPii(tileLastTierLabel.ifBlank { "unknown" })}"
            val obdPart = "OBD Diag: ${redactPii(obdDiagLabel.ifBlank { ObdDiagReason.NONE.name })}"
            sb.appendLine("$tierPart | $obdPart")
        }
        sb.appendLine("Subsystems (${items.size}):")
        for (it in items) {
            sb.appendLine("  [${it.status.name}] ${redactPii(it.titleRu)}: ${redactPii(it.detailRu)}")
            if (!it.actionHintRu.isNullOrBlank()) {
                sb.appendLine("         hint: ${redactPii(it.actionHintRu)}")
            }
        }
        if (extraNotes.isNotBlank()) {
            sb.appendLine("Notes:")
            sb.appendLine(truncateRedactedSafely(redactPii(extraNotes.trim()), 1_024))
        }
        return redactPii(sb.toString())
    }
}
