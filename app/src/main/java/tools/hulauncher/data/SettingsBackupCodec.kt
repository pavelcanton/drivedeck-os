package tools.hulauncher.data

import org.json.JSONArray
import org.json.JSONObject
import tools.hulauncher.domain.AutoBrightnessConfig
import tools.hulauncher.domain.AutoLaunchTarget
import tools.hulauncher.domain.DriverAssistRules
import tools.hulauncher.domain.FmRadioPresets
import tools.hulauncher.domain.KemerovoFmDirectory
import tools.hulauncher.domain.LauncherSkin
import tools.hulauncher.domain.MaintenanceConfig
import tools.hulauncher.domain.MaintenanceTracker
import tools.hulauncher.domain.ObdMetricKind
import tools.hulauncher.domain.QuickActionKind
import tools.hulauncher.domain.SafetyAlertsConfig
import tools.hulauncher.domain.SavedPlace
import tools.hulauncher.domain.SavedPlaceIcon
import tools.hulauncher.domain.SavedPlacesCatalog
import tools.hulauncher.domain.SpeedLimitPreset
import tools.hulauncher.domain.SpeedSource
import tools.hulauncher.domain.SpeedoSubMetric
import tools.hulauncher.domain.TextTintMode
import tools.hulauncher.domain.ThemeOverrideMode
import tools.hulauncher.domain.TripCardMode
import tools.hulauncher.domain.TripCellKind
import tools.hulauncher.domain.WeatherDetailMode
import tools.hulauncher.domain.WidgetLayoutEngine
import tools.hulauncher.domain.WidgetMetricsEngine
import tools.hulauncher.domain.WidgetPrefs
import tools.hulauncher.domain.WidgetSlotConfig
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes

/**
 * Full portable snapshot of user-configurable launcher settings (excluding device-local AppWidget IDs).
 */
data class SettingsBackupSnapshot(
    val skin: LauncherSkin,
    val accentHue: Float,
    val textTintMode: TextTintMode,
    val textHue: Float,
    val themeOverride: ThemeOverrideMode,
    val wallpaperEnabled: Boolean,
    val slotsBySkin: Map<LauncherSkin, List<WidgetSlotConfig>>,
    val pinnedPackages: List<String>,
    val radioPresetsTenths: List<Int>,
    val speedLimitPreset: SpeedLimitPreset,
    val autoLaunchTarget: AutoLaunchTarget,
    val obdLiveEnabled: Boolean,
    val tripCardMode: TripCardMode,
    val maintenanceConfig: MaintenanceConfig,
    val totalGpsDistanceKm: Double,
    val totalEngineSeconds: Long,
    val warmupChimeEnabled: Boolean = false,
    val autoBrightness: AutoBrightnessConfig = AutoBrightnessConfig(),
    val radioCustomLabels: Map<Int, String> = emptyMap(),
    val widgetPrefs: WidgetPrefs = WidgetPrefs(),
    val vehicleName: String = "",
    val safetyAlerts: SafetyAlertsConfig = SafetyAlertsConfig(),
    val savedPlaces: List<SavedPlace> = emptyList()
)

enum class BackupOp { EXPORT, IMPORT }

sealed interface BackupOutcome {
    data class Exported(val file: File, val isExternalSd: Boolean) : BackupOutcome
    data class Imported(val file: File, val snapshot: SettingsBackupSnapshot, val isExternalSd: Boolean) : BackupOutcome
    data class Failed(val reasonRu: String) : BackupOutcome
}

/**
 * Schema-versioned JSON codec and bounded atomic file store for `/sdcard/hulauncher/backup.json`.
 * Strict input limits prevent OOM/DoS on corrupt or crafted JSON files.
 */
object SettingsBackupCodec {
    const val SCHEMA_VERSION = 4
    const val MAX_BACKUP_BYTES = 65_536
    internal const val MAX_PINNED = 8
    private const val MAX_PKG_LEN = 128
    private const val MAX_WIDGET_PREF_ARRAY = 16
    private val SAFE_PACKAGE_REGEX = Regex("""^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+$""")
    private val fileIoLock = Any()

    fun encode(snapshot: SettingsBackupSnapshot): String {
        val root = JSONObject()
        root.put("schemaVersion", SCHEMA_VERSION)
        root.put("skin", snapshot.skin.name)
        root.put("accentHue", normalizeHue(snapshot.accentHue).toDouble())
        root.put("textTintMode", snapshot.textTintMode.name)
        root.put("textHue", normalizeHue(snapshot.textHue).toDouble())
        root.put("themeOverride", snapshot.themeOverride.name)
        root.put("wallpaperEnabled", snapshot.wallpaperEnabled)

        val slotsObj = JSONObject()
        for (skin in LauncherSkin.entries) {
            val slots = snapshot.slotsBySkin[skin] ?: WidgetLayoutEngine.defaultSlotsFor(skin)
            slotsObj.put(skin.name, WidgetLayoutEngine.encode(slots))
        }
        root.put("slotsBySkin", slotsObj)

        val pinnedArr = JSONArray()
        for (pkg in sanitizePinned(snapshot.pinnedPackages)) {
            pinnedArr.put(pkg)
        }
        root.put("pinnedPackages", pinnedArr)

        val presetsArr = JSONArray()
        for (tenths in FmRadioPresets.normalize(snapshot.radioPresetsTenths)) {
            presetsArr.put(tenths)
        }
        root.put("radioPresetsTenths", presetsArr)

        root.put("speedLimitPreset", snapshot.speedLimitPreset.name)
        root.put("autoLaunchTarget", snapshot.autoLaunchTarget.name)
        root.put("obdLiveEnabled", snapshot.obdLiveEnabled)
        root.put("tripCardMode", snapshot.tripCardMode.name)
        root.put("warmupChimeEnabled", snapshot.warmupChimeEnabled)

        val safeBright = DriverAssistRules.sanitizeAutoBrightness(snapshot.autoBrightness)
        root.put(
            "autoBrightness",
            JSONObject().apply {
                put("enabled", safeBright.enabled)
                put("dayPercent", safeBright.dayPercent)
                put("nightPercent", safeBright.nightPercent)
            }
        )

        val safeLabels = KemerovoFmDirectory.sanitizeCustomLabelsMap(snapshot.radioCustomLabels)
        val labelsObj = JSONObject()
        for ((freqTenths, label) in safeLabels) {
            labelsObj.put(freqTenths.toString(), label)
        }
        root.put("radioCustomLabels", labelsObj)

        val safeMaint = MaintenanceTracker.sanitizeConfig(snapshot.maintenanceConfig)
        val maintObj = JSONObject().apply {
            put("odometerBaseKm", safeMaint.odometerBaseKm)
            put("serviceIntervalKm", safeMaint.serviceIntervalKm)
            put("serviceIntervalHours", safeMaint.serviceIntervalHours)
            put("serviceStartOdoKm", safeMaint.serviceStartOdoKm)
            put("serviceStartEngineSec", safeMaint.serviceStartEngineSec)
            put("grmIntervalKm", safeMaint.grmIntervalKm)
            put("grmStartOdoKm", safeMaint.grmStartOdoKm)
            put("plugsIntervalKm", safeMaint.plugsIntervalKm)
            put("plugsStartOdoKm", safeMaint.plugsStartOdoKm)
            put("brakeFluidIntervalKm", safeMaint.brakeFluidIntervalKm)
            put("brakeFluidStartOdoKm", safeMaint.brakeFluidStartOdoKm)
            put("osagoExpiryEpochDay", safeMaint.osagoExpiryEpochDay)
            put("totalGpsDistanceKm", MaintenanceTracker.sanitizeKm(snapshot.totalGpsDistanceKm))
            put("totalEngineSeconds", MaintenanceTracker.sanitizeEngineSeconds(snapshot.totalEngineSeconds))
        }
        root.put("maintenance", maintObj)
        root.put("vehicleName", LauncherPrefs.sanitizeVehicleName(snapshot.vehicleName))
        root.put("widgetPrefs", encodeWidgetPrefs(WidgetMetricsEngine.sanitize(snapshot.widgetPrefs)))
        root.put("safetyAlerts", encodeSafetyAlerts(snapshot.safetyAlerts))
        root.put("savedPlaces", encodeSavedPlaces(snapshot.savedPlaces))

        return root.toString(2)
    }

    fun decode(rawJson: String?): SettingsBackupSnapshot? {
        if (rawJson.isNullOrBlank() || rawJson.length > MAX_BACKUP_BYTES) return null
        if (!DataJsonSecurity.isSafeJsonObject(rawJson)) return null
        return runCatching {
            val root = JSONObject(rawJson)
            val version = DataJsonSecurity.optExactInt(root, "schemaVersion", -1)
            if (version !in 1..SCHEMA_VERSION) return null

            val skin = parseEnum(root.optString("skin", ""), LauncherSkin.AMBIENT_HORIZON)
            val accentHue = normalizeHue(root.optDouble("accentHue", 205.0).toFloat(), 205f)
            val textTintMode = parseEnum(root.optString("textTintMode", ""), TextTintMode.DEFAULT)
            val textHue = normalizeHue(root.optDouble("textHue", 195.0).toFloat(), 195f)
            val themeOverride = parseEnum(root.optString("themeOverride", ""), ThemeOverrideMode.AUTO)
            val wallpaperEnabled = root.optBoolean("wallpaperEnabled", true)

            val slotsObj = root.optJSONObject("slotsBySkin")
            val slotsBySkin = LauncherSkin.entries.associateWith { s ->
                val encoded = slotsObj?.let { optNonNullString(it, s.name) }
                    ?.takeIf { it.isNotBlank() && it.length <= WidgetLayoutEngine.MAX_ENCODED_LEN }
                WidgetLayoutEngine.decode(encoded, s)
            }

            val pinnedArr = root.optJSONArray("pinnedPackages")
            val pinnedList = if (pinnedArr == null) {
                QuickApp.DEFAULT_PINNED_PACKAGES
            } else {
                val rawPins = mutableListOf<String>()
                val limit = minOf(pinnedArr.length(), MAX_PINNED * 2)
                for (i in 0 until limit) {
                    if (!pinnedArr.isNull(i)) {
                        rawPins += pinnedArr.optString(i, "")
                    }
                }
                sanitizePinned(rawPins)
            }

            val presetsArr = root.optJSONArray("radioPresetsTenths")
            val presetsList = if (presetsArr == null) {
                FmRadioPresets.DEFAULTS
            } else {
                val rawPresets = mutableListOf<Int>()
                val limit = minOf(presetsArr.length(), FmRadioPresets.PRESET_COUNT)
                for (i in 0 until limit) {
                    rawPresets += DataJsonSecurity.optSaturatedIntAt(presetsArr, i, -1)
                }
                FmRadioPresets.normalize(rawPresets)
            }

            val speedLimitPreset = parseEnum(root.optString("speedLimitPreset", ""), SpeedLimitPreset.HIGHWAY_108)
            val autoLaunchTarget = parseEnum(root.optString("autoLaunchTarget", ""), AutoLaunchTarget.NONE)
            val obdLiveEnabled = root.optBoolean("obdLiveEnabled", false)
            val tripCardMode = parseEnum(root.optString("tripCardMode", ""), TripCardMode.TRIP)
            val warmupChimeEnabled = root.optBoolean("warmupChimeEnabled", false)

            val brightObj = root.optJSONObject("autoBrightness")
            val autoBrightness = if (brightObj == null) {
                AutoBrightnessConfig()
            } else {
                DriverAssistRules.sanitizeAutoBrightness(
                    AutoBrightnessConfig(
                        enabled = brightObj.optBoolean("enabled", false),
                        dayPercent = DataJsonSecurity.optSaturatedInt(brightObj, "dayPercent", AutoBrightnessConfig.DEFAULT_DAY_PERCENT),
                        nightPercent = DataJsonSecurity.optSaturatedInt(brightObj, "nightPercent", AutoBrightnessConfig.DEFAULT_NIGHT_PERCENT)
                    )
                )
            }

            val labelsObj = root.optJSONObject("radioCustomLabels")
            val radioCustomLabels = if (labelsObj == null) {
                emptyMap()
            } else {
                val rawLabels = LinkedHashMap<Int, String>()
                val keys = labelsObj.keys()
                var scanned = 0
                val scanLimit = KemerovoFmDirectory.MAX_CUSTOM_LABELS * 2
                while (keys.hasNext() && scanned < scanLimit) {
                    scanned++
                    val k = keys.next()
                    val freqTenths = k.toIntOrNull() ?: continue
                    if (labelsObj.isNull(k)) continue
                    val v = labelsObj.optString(k, "").take(KemerovoFmDirectory.MAX_CUSTOM_LABEL_LEN * 2)
                    rawLabels[freqTenths] = v
                }
                KemerovoFmDirectory.sanitizeCustomLabelsMap(rawLabels)
            }

            val maintObj = root.optJSONObject("maintenance")
            val totalGpsKm = MaintenanceTracker.sanitizeKm(maintObj?.optDouble("totalGpsDistanceKm", 0.0) ?: 0.0)
            val maintConfig = if (maintObj == null) {
                MaintenanceConfig()
            } else {
                val rawOdoBase = maintObj.optDouble("odometerBaseKm", 0.0)
                val safeOdoBase = MaintenanceTracker.sanitizeKm(rawOdoBase)
                val fallbackStartOdo = MaintenanceTracker.sanitizeKm(safeOdoBase + totalGpsKm)
                fun optStartOdo(key: String): Double =
                    if (maintObj.has(key) && !maintObj.isNull(key)) {
                        val v = maintObj.optDouble(key, fallbackStartOdo)
                        if (v.isFinite()) MaintenanceTracker.sanitizeKm(v) else fallbackStartOdo
                    } else {
                        fallbackStartOdo
                    }
                MaintenanceTracker.sanitizeConfig(
                    MaintenanceConfig(
                        odometerBaseKm = safeOdoBase,
                        serviceIntervalKm = DataJsonSecurity.optSaturatedInt(maintObj, "serviceIntervalKm", MaintenanceConfig.DEFAULT_INTERVAL_KM),
                        serviceIntervalHours = DataJsonSecurity.optSaturatedInt(maintObj, "serviceIntervalHours", MaintenanceConfig.DEFAULT_INTERVAL_HOURS),
                        serviceStartOdoKm = MaintenanceTracker.sanitizeKm(maintObj.optDouble("serviceStartOdoKm", 0.0)),
                        serviceStartEngineSec = DataJsonSecurity.optSaturatedLong(maintObj, "serviceStartEngineSec", 0L),
                        grmIntervalKm = DataJsonSecurity.optSaturatedInt(maintObj, "grmIntervalKm", MaintenanceConfig.DEFAULT_GRM_INTERVAL_KM),
                        grmStartOdoKm = optStartOdo("grmStartOdoKm"),
                        plugsIntervalKm = DataJsonSecurity.optSaturatedInt(maintObj, "plugsIntervalKm", MaintenanceConfig.DEFAULT_PLUGS_INTERVAL_KM),
                        plugsStartOdoKm = optStartOdo("plugsStartOdoKm"),
                        brakeFluidIntervalKm = DataJsonSecurity.optSaturatedInt(
                            maintObj,
                            "brakeFluidIntervalKm",
                            MaintenanceConfig.DEFAULT_BRAKE_FLUID_INTERVAL_KM
                        ),
                        brakeFluidStartOdoKm = optStartOdo("brakeFluidStartOdoKm"),
                        osagoExpiryEpochDay = DataJsonSecurity.optSaturatedLong(maintObj, "osagoExpiryEpochDay", 0L)
                    )
                )
            }
            val totalEngineSec = MaintenanceTracker.sanitizeEngineSeconds(
                if (maintObj != null) DataJsonSecurity.optSaturatedLong(maintObj, "totalEngineSeconds", 0L) else 0L
            )
            val vehicleName = if (root.has("vehicleName") && !root.isNull("vehicleName")) {
                LauncherPrefs.sanitizeVehicleName(root.optString("vehicleName", ""))
            } else {
                ""
            }
            val widgetPrefs = decodeWidgetPrefs(root.optJSONObject("widgetPrefs"))
            val safetyAlerts = decodeSafetyAlerts(root.optJSONObject("safetyAlerts"))
            val savedPlaces = decodeSavedPlaces(root.optJSONArray("savedPlaces"))

            SettingsBackupSnapshot(
                skin = skin,
                accentHue = accentHue,
                textTintMode = textTintMode,
                textHue = textHue,
                themeOverride = themeOverride,
                wallpaperEnabled = wallpaperEnabled,
                slotsBySkin = slotsBySkin,
                pinnedPackages = pinnedList,
                radioPresetsTenths = presetsList,
                speedLimitPreset = speedLimitPreset,
                autoLaunchTarget = autoLaunchTarget,
                obdLiveEnabled = obdLiveEnabled,
                tripCardMode = tripCardMode,
                maintenanceConfig = maintConfig,
                totalGpsDistanceKm = totalGpsKm,
                totalEngineSeconds = totalEngineSec,
                warmupChimeEnabled = warmupChimeEnabled,
                autoBrightness = autoBrightness,
                radioCustomLabels = radioCustomLabels,
                widgetPrefs = widgetPrefs,
                vehicleName = vehicleName,
                safetyAlerts = safetyAlerts,
                savedPlaces = savedPlaces
            )
        }.getOrNull()
    }

    /**
     * Atomically writes JSON backup via NOFOLLOW + fsync'd `.tmp -> target` (refusing symlinks and
     * non-regular targets, and preserving an existing target via `.bak` rollback on FAT/Windows).
     */
    fun writeAtomic(targetFile: File, snapshot: SettingsBackupSnapshot): Boolean = synchronized(fileIoLock) {
        runCatching {
            val parent = targetFile.parentFile ?: return@runCatching false
            if (Files.isSymbolicLink(parent.toPath()) || Files.isSymbolicLink(targetFile.toPath())) {
                return@runCatching false
            }
            if (!parent.exists() && !parent.mkdirs()) return@runCatching false
            if (Files.isSymbolicLink(parent.toPath())) return@runCatching false
            val existingTarget = readAttributesNoFollow(targetFile)
            if (existingTarget != null && (existingTarget.isSymbolicLink || !existingTarget.isRegularFile)) {
                return@runCatching false
            }
            val encoded = encode(snapshot).toByteArray(Charsets.UTF_8)
            if (encoded.size > MAX_BACKUP_BYTES) return@runCatching false
            val bak = File(parent, "${targetFile.name}.bak")
            if (Files.isSymbolicLink(File(parent, "${targetFile.name}.tmp").toPath()) ||
                Files.isSymbolicLink(bak.toPath())
            ) {
                return@runCatching false
            }
            DataFileSecurity.reapStaleTempFiles(parent, targetFile.name)
            val tmp = DataFileSecurity.uniqueTempFile(parent, targetFile.name)
            var tmpCreated = false
            try {
                FileChannel.open(
                    tmp.toPath(),
                    StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS
                ).use { ch ->
                    tmpCreated = true
                    val buf = ByteBuffer.wrap(encoded)
                    while (buf.hasRemaining()) {
                        ch.write(buf)
                    }
                    ch.force(true)
                }
                if (tmp.renameTo(targetFile)) {
                    tmpCreated = false
                    DataFileSecurity.fsyncDirBestEffort(parent)
                    return@runCatching true
                }
                val targetAttrs = readAttributesNoFollow(targetFile)
                if (targetAttrs != null && targetAttrs.isRegularFile && !targetAttrs.isSymbolicLink) {
                    val preBak = readAttributesNoFollow(bak)
                    if (preBak == null || (preBak.isRegularFile && !preBak.isSymbolicLink)) {
                        if (preBak != null) runCatching { bak.delete() }
                        if (targetFile.renameTo(bak)) {
                            if (tmp.renameTo(targetFile)) {
                                tmpCreated = false
                                val postBak = readAttributesNoFollow(bak)
                                if (postBak != null && postBak.isRegularFile && !postBak.isSymbolicLink) {
                                    runCatching { bak.delete() }
                                }
                                DataFileSecurity.fsyncDirBestEffort(parent)
                                return@runCatching true
                            }
                            // Roll back previous valid backup so user never loses settings on FAT rename failure
                            runCatching { bak.renameTo(targetFile) }
                        }
                    }
                }
                false
            } finally {
                if (tmpCreated) {
                    val tmpAttrs = readAttributesNoFollow(tmp)
                    if (tmpAttrs != null && tmpAttrs.isRegularFile && !tmpAttrs.isSymbolicLink) {
                        runCatching { tmp.delete() }
                    }
                }
            }
        }.getOrDefault(false)
    }

    /** Reads backup JSON with single-syscall NOFOLLOW symlink rejection and strict byte limit. */
    fun readBounded(sourceFile: File): SettingsBackupSnapshot? = synchronized(fileIoLock) {
        runCatching {
            val parent = sourceFile.parentFile
            if (parent != null && Files.isSymbolicLink(parent.toPath())) return@runCatching null
            val attrs = Files.readAttributes(
                sourceFile.toPath(),
                BasicFileAttributes::class.java,
                LinkOption.NOFOLLOW_LINKS
            )
            if (!attrs.isRegularFile || attrs.isSymbolicLink || attrs.size() !in 1L..MAX_BACKUP_BYTES.toLong()) {
                return@runCatching null
            }
            val bytes = Files.newInputStream(sourceFile.toPath(), LinkOption.NOFOLLOW_LINKS).use { input ->
                val buf = ByteArray(MAX_BACKUP_BYTES + 1)
                var total = 0
                while (total < buf.size) {
                    val read = input.read(buf, total, buf.size - total)
                    if (read <= 0) break
                    total += read
                }
                if (total == 0 || total > MAX_BACKUP_BYTES) null else buf.copyOf(total)
            } ?: return@runCatching null
            decode(bytes.toString(Charsets.UTF_8))
        }.getOrNull()
    }

    private fun readAttributesNoFollow(file: File): BasicFileAttributes? =
        runCatching {
            Files.readAttributes(
                file.toPath(),
                BasicFileAttributes::class.java,
                LinkOption.NOFOLLOW_LINKS
            )
        }.getOrNull()

    fun isValidPackageName(pkg: String): Boolean =
        pkg.isNotEmpty() && pkg.length <= MAX_PKG_LEN && SAFE_PACKAGE_REGEX.matches(pkg)

    fun sanitizePinnedPackages(raw: List<String>): List<String> = sanitizePinned(raw)

    internal fun normalizeHue(hue: Float, fallback: Float = 205f): Float {
        if (!hue.isFinite()) return fallback
        var m = hue % 360f
        if (m < 0f) m += 360f
        if (m >= 360f || m == 0f) m = 0f
        return m
    }

    private fun sanitizePinned(raw: List<String>): List<String> =
        raw.asSequence()
            .map { it.trim() }
            .filter { isValidPackageName(it) }
            .distinct()
            .take(MAX_PINNED)
            .toList()

    private fun encodeWidgetPrefs(wp: WidgetPrefs): JSONObject = JSONObject().apply {
        put("obdGaugeSlots", encodeEnumArray(wp.obdGaugeSlots))
        put("tripObdStripSlots", encodeEnumArray(wp.tripObdStripSlots))
        put("tripCells", encodeEnumArray(wp.tripCells))
        put("speedSource", wp.speedSource.name)
        put("speedoSubMetric", wp.speedoSubMetric.name)
        put("quickActionSlots", encodeEnumArray(wp.quickActionSlots))
        put("weatherDetailMode", wp.weatherDetailMode.name)
    }

    private fun decodeWidgetPrefs(wpObj: JSONObject?): WidgetPrefs {
        if (wpObj == null) return WidgetPrefs()
        return WidgetMetricsEngine.sanitize(
            WidgetPrefs(
                obdGaugeSlots = decodeEnumArray(
                    wpObj.optJSONArray("obdGaugeSlots"),
                    WidgetPrefs.DEFAULT_OBD_GAUGE_SLOTS,
                    ObdMetricKind.entries
                ),
                tripObdStripSlots = decodeEnumArray(
                    wpObj.optJSONArray("tripObdStripSlots"),
                    WidgetPrefs.DEFAULT_TRIP_OBD_STRIP_SLOTS,
                    ObdMetricKind.entries
                ),
                tripCells = decodeEnumArray(
                    wpObj.optJSONArray("tripCells"),
                    WidgetPrefs.DEFAULT_TRIP_CELLS,
                    TripCellKind.entries
                ),
                speedSource = parseEnum(optNonNullString(wpObj, "speedSource"), SpeedSource.GPS),
                speedoSubMetric = parseEnum(optNonNullString(wpObj, "speedoSubMetric"), SpeedoSubMetric.GNSS_STATUS),
                quickActionSlots = decodeEnumArray(
                    wpObj.optJSONArray("quickActionSlots"),
                    WidgetPrefs.DEFAULT_QUICK_ACTION_SLOTS,
                    QuickActionKind.entries
                ),
                weatherDetailMode = parseEnum(
                    optNonNullString(wpObj, "weatherDetailMode"),
                    WeatherDetailMode.RANGE_AND_WIND
                )
            )
        )
    }

    private fun encodeEnumArray(items: List<Enum<*>>): JSONArray =
        JSONArray().apply { items.forEach { put(it.name) } }

    private fun <T : Enum<T>> decodeEnumArray(
        arr: JSONArray?,
        defaults: List<T>,
        entries: List<T>
    ): List<T> {
        if (arr == null) return defaults
        val byName = entries.associateBy { it.name }
        val limit = minOf(arr.length(), MAX_WIDGET_PREF_ARRAY)
        val out = ArrayList<T>(limit)
        for (i in 0 until limit) {
            if (!arr.isNull(i)) {
                byName[arr.optString(i, "").trim()]?.let { out.add(it) }
            }
        }
        return out
    }

    private fun encodeSafetyAlerts(cfg: SafetyAlertsConfig): JSONObject {
        val safe = DriverAssistRules.sanitizeSafetyAlerts(cfg)
        return JSONObject().apply {
            put("emergencyChimeEnabled", safe.emergencyChimeEnabled)
            put("overspeedChimeEnabled", safe.overspeedChimeEnabled)
            put("fatigueIntervalMinutes", safe.fatigueIntervalMinutes)
            put("hideEditControlsWhileDriving", safe.hideEditControlsWhileDriving)
        }
    }

    private fun decodeSafetyAlerts(obj: JSONObject?): SafetyAlertsConfig {
        if (obj == null) return SafetyAlertsConfig()
        return DriverAssistRules.sanitizeSafetyAlerts(
            SafetyAlertsConfig(
                emergencyChimeEnabled = obj.optBoolean("emergencyChimeEnabled", true),
                overspeedChimeEnabled = obj.optBoolean("overspeedChimeEnabled", false),
                fatigueIntervalMinutes = DataJsonSecurity.optSaturatedInt(
                    obj,
                    "fatigueIntervalMinutes",
                    SafetyAlertsConfig.DEFAULT_FATIGUE_MINUTES
                ),
                hideEditControlsWhileDriving = obj.optBoolean("hideEditControlsWhileDriving", true)
            )
        )
    }

    private fun encodeSavedPlaces(places: List<SavedPlace>): JSONArray = JSONArray().apply {
        for (p in SavedPlacesCatalog.sanitizeList(places)) {
            put(
                JSONObject().apply {
                    put("id", p.id)
                    put("label", p.label)
                    put("lat", p.lat)
                    put("lon", p.lon)
                    put("icon", p.icon.name)
                }
            )
        }
    }

    private fun decodeSavedPlaces(arr: JSONArray?): List<SavedPlace> {
        if (arr == null) return emptyList()
        val scanLimit = minOf(arr.length(), SavedPlacesCatalog.MAX_PLACES * 2)
        val out = ArrayList<SavedPlace>(minOf(scanLimit, SavedPlacesCatalog.MAX_PLACES))
        for (i in 0 until scanLimit) {
            val item = arr.optJSONObject(i) ?: continue
            val lat = item.optDouble("lat", Double.NaN)
            val lon = item.optDouble("lon", Double.NaN)
            if (!SavedPlacesCatalog.isValidMercatorCoord(lat, lon)) continue
            val icon = parseEnum(optNonNullString(item, "icon"), SavedPlaceIcon.PIN)
            val id = optNonNullString(item, "id").take(64)
            val label = optNonNullString(item, "label").take(64)
            out.add(SavedPlace(id = id, label = label, lat = lat, lon = lon, icon = icon))
        }
        return SavedPlacesCatalog.sanitizeList(out)
    }

    private fun optNonNullString(obj: JSONObject, key: String): String =
        if (obj.has(key) && !obj.isNull(key)) obj.optString(key, "") else ""

    private inline fun <reified T : Enum<T>> parseEnum(raw: String?, defaultValue: T): T {
        if (raw.isNullOrBlank()) return defaultValue
        return runCatching { enumValueOf<T>(raw.trim()) }.getOrDefault(defaultValue)
    }
}
