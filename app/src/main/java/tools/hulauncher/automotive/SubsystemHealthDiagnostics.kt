package tools.hulauncher.automotive

import androidx.compose.runtime.Immutable

enum class HealthStatus(val labelRu: String) {
    OK("ОК"),
    WARN("Внимание"),
    OFFLINE("Нет связи"),
    RESTRICTED("Ограничено ОС")
}

enum class MbtilesDiagnosticCode(val labelRu: String, val hintRu: String) {
    OK("Карта активна", "Оффлайн-архив готов к работе."),
    UNVALIDATED("Не проверен", "Нажмите «Пересканировать SD» для проверки архива."),
    MISSING_FILE("Файл не найден", "Положите .mbtiles в /sdcard/Maps и нажмите «Пересканировать SD»."),
    PERMISSION_DENIED("Нет доступа к SD", "Разрешите доступ к хранилищу в настройках Android."),
    CORRUPT_SQLITE("Повреждённый SQLite", "Перезапишите архив .mbtiles на SD-карту без обрыва копирования."),
    EMPTY_TILES("Пустой архив", "Таблица tiles не содержит валидных WebP/PNG тайлов."),
    SYMLINK_BLOCKED("Заблокирован symlink", "Используйте обычный файл .mbtiles, а не символическую ссылку.")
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
    val backupExists: Boolean
)

/**
 * Pure-JVM 6-subsystem in-car health strip evaluator (truthful GPS, low_ram-aware
 * NotificationListener, reason-coded MBTiles, CAN-light) and PII-redacted support report builder.
 */
object SubsystemHealthDiagnostics {
    private val MAC_RE = Regex("""(?i)\b(?:[0-9A-F]{2}:){5}[0-9A-F]{2}\b""")
    private val EMAIL_RE = Regex("""\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}\b""")
    private val PHONE_RE = Regex("""(?<!\d)(?:\+7|8)[\s\-()]*(?:\d[\s\-()]*){10}(?!\d)""")
    private val EXACT_COORD_RE = Regex("""(?<![\dA-Za-z_-])(-?\d{1,3}\.\d{3,})\s*,\s*(-?\d{1,3}\.\d{3,})\b""")
    private val TOKEN_RE = Regex("""(?i)(token|apikey|api_key|secret|password|authorization)\s*[:=]\s*\S+""")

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
                "Включите через ADB (02-install-and-smoke.ps1)"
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

        val storage = SubsystemHealthItem(
            "storage", "Хранилище и бэкап",
            if (input.prefsHealthy) HealthStatus.OK else HealthStatus.WARN,
            if (input.backupExists) "Настройки в норме • backup.json найден" else "Настройки в норме • бэкап не создан",
            if (!input.backupExists) "Создайте бэкап в Настройках → Система" else null
        )

        return listOf(gps, obd, maps, media, audio, storage)
    }

    /** Scrubs PII (exact GPS coordinates, MACs, phones, emails, tokens) from diagnostic text. */
    fun redactPii(raw: String): String {
        var out = raw
        out = MAC_RE.replace(out, "[MAC_REDACTED]")
        out = EMAIL_RE.replace(out, "[EMAIL_REDACTED]")
        out = PHONE_RE.replace(out, "[PHONE_REDACTED]")
        out = TOKEN_RE.replace(out) { m -> "${m.groupValues[1]}=[SECRET_REDACTED]" }
        out = EXACT_COORD_RE.replace(out) { m ->
            val lat = m.groupValues[1].toDoubleOrNull()
            val lon = m.groupValues[2].toDoubleOrNull()
            if (lat != null && lon != null && lat in -90.0..90.0 && lon in -180.0..180.0) {
                "[COORD_APPROX_${"%.1f".format(java.util.Locale.ROOT, lat)},${"%.1f".format(java.util.Locale.ROOT, lon)}]"
            } else {
                m.value
            }
        }
        return out
    }

    /** Formats a human-readable, PII-redacted support report safe to share in GitHub issues. */
    fun formatRedactedSupportReport(
        appVersion: String,
        sdkInt: Int,
        deviceModel: String,
        items: List<SubsystemHealthItem>,
        extraNotes: String = ""
    ): String {
        val sb = StringBuilder(512)
        sb.appendLine("=== DriveDeck OS Redacted Support Report ===")
        sb.appendLine("Version: $appVersion | Android API: $sdkInt | Device: ${deviceModel.trim().take(48)}")
        sb.appendLine("Subsystems (${items.size}):")
        for (it in items) {
            sb.appendLine("  [${it.status.name}] ${it.titleRu}: ${it.detailRu}")
            if (!it.actionHintRu.isNullOrBlank()) {
                sb.appendLine("         hint: ${it.actionHintRu}")
            }
        }
        if (extraNotes.isNotBlank()) {
            sb.appendLine("Notes:")
            sb.appendLine(extraNotes.trim().take(1_024))
        }
        return redactPii(sb.toString())
    }
}
