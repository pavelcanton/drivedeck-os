package tools.hulauncher.data

import org.json.JSONArray
import org.json.JSONObject
import tools.hulauncher.automotive.AudioVolumePolicy
import tools.hulauncher.automotive.BackupDiagnostics
import tools.hulauncher.automotive.BackupFailureReason
import tools.hulauncher.automotive.FuelCalibration
import tools.hulauncher.automotive.JsonRootKind
import tools.hulauncher.automotive.PreferredAppsConfig
import tools.hulauncher.automotive.StrictJsonGuard
import tools.hulauncher.domain.AutoBrightnessConfig
import tools.hulauncher.domain.AutoLaunchTarget
import tools.hulauncher.domain.DriverAssistRules
import tools.hulauncher.domain.FmRadioPresets
import tools.hulauncher.domain.KemerovoFmDirectory
import tools.hulauncher.domain.LauncherSkin
import tools.hulauncher.domain.MaintenanceConfig
import tools.hulauncher.domain.MaintenanceTracker
import tools.hulauncher.domain.ObdMetricKind
import tools.hulauncher.domain.PersistedTripState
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
import tools.hulauncher.domain.TripLegId
import tools.hulauncher.domain.WeatherDetailMode
import tools.hulauncher.domain.WidgetLayoutEngine
import tools.hulauncher.domain.WidgetMetricsEngine
import tools.hulauncher.domain.WidgetPrefs
import tools.hulauncher.domain.WidgetSlotConfig
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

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
    val savedPlaces: List<SavedPlace> = emptyList(),
    val tripAState: PersistedTripState = PersistedTripState(),
    val tripBState: PersistedTripState = PersistedTripState(),
    val activeTripLeg: TripLegId = TripLegId.TRIP_A,
    val preferredApps: PreferredAppsConfig = PreferredAppsConfig(),
    val coldBootVolumeCapPct: Int = 0,
    val fuelCalibration: FuelCalibration = FuelCalibration()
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
        root.put("textHue", normalizeHue(snapshot.textHue, 195f).toDouble())
        root.put("themeOverride", snapshot.themeOverride.name)
        root.put("wallpaperEnabled", snapshot.wallpaperEnabled)
        root.put("slotsBySkin", encodeSlotsBySkin(snapshot.slotsBySkin))
        root.put("pinnedPackages", encodeStringArray(sanitizePinned(snapshot.pinnedPackages)))
        root.put("radioPresetsTenths", encodeIntArray(FmRadioPresets.normalize(snapshot.radioPresetsTenths)))
        root.put("speedLimitPreset", snapshot.speedLimitPreset.name)
        root.put("autoLaunchTarget", snapshot.autoLaunchTarget.name)
        root.put("obdLiveEnabled", snapshot.obdLiveEnabled)
        root.put("tripCardMode", snapshot.tripCardMode.name)
        root.put("warmupChimeEnabled", snapshot.warmupChimeEnabled)
        root.put("autoBrightness", encodeAutoBrightness(snapshot.autoBrightness))
        root.put("radioCustomLabels", encodeRadioCustomLabels(snapshot.radioCustomLabels))
        root.put("maintenance", encodeMaintenance(snapshot))
        root.put("vehicleName", LauncherPrefs.sanitizeVehicleName(snapshot.vehicleName))
        root.put("widgetPrefs", encodeWidgetPrefs(WidgetMetricsEngine.sanitize(snapshot.widgetPrefs)))
        root.put("safetyAlerts", encodeSafetyAlerts(snapshot.safetyAlerts))
        root.put("savedPlaces", encodeSavedPlaces(snapshot.savedPlaces))
        root.put(
            "dualTrip",
            JSONObject().apply {
                put("tripA", PersistedTripState.encode(snapshot.tripAState))
                put("tripB", PersistedTripState.encode(snapshot.tripBState))
                put("activeLeg", snapshot.activeTripLeg.wireCode)
            }
        )
        root.put("preferredApps", JSONObject(PreferredAppsConfig.encodeJson(snapshot.preferredApps)))
        root.put("coldBootVolumeCapPct", AudioVolumePolicy.clampCapPct(snapshot.coldBootVolumeCapPct))
        val safeFuelCal = snapshot.fuelCalibration.normalized()
        root.put(
            "fuelCalibration",
            JSONObject()
                .put("displacementLiters", safeFuelCal.displacementLiters)
                .put("volumetricEfficiencyPct", safeFuelCal.volumetricEfficiencyPct)
                .put("stoichAfr", safeFuelCal.stoichAfr)
                .put("fuelDensityGPerL", safeFuelCal.fuelDensityGPerL)
        )
        return root.toString(2)
    }

    private fun encodeSlotsBySkin(slotsBySkin: Map<LauncherSkin, List<WidgetSlotConfig>>): JSONObject =
        JSONObject().apply {
            for (skin in LauncherSkin.entries) {
                val slots = slotsBySkin[skin] ?: WidgetLayoutEngine.defaultSlotsFor(skin)
                put(skin.name, WidgetLayoutEngine.encode(slots))
            }
        }

    private fun encodeStringArray(items: List<String>): JSONArray = JSONArray().apply { items.forEach(::put) }
    private fun encodeIntArray(items: List<Int>): JSONArray = JSONArray().apply { items.forEach(::put) }

    private fun encodeAutoBrightness(raw: AutoBrightnessConfig): JSONObject {
        val safe = DriverAssistRules.sanitizeAutoBrightness(raw)
        return JSONObject().apply {
            put("enabled", safe.enabled)
            put("dayPercent", safe.dayPercent)
            put("nightPercent", safe.nightPercent)
        }
    }

    private fun encodeRadioCustomLabels(raw: Map<Int, String>): JSONObject = JSONObject().apply {
        for ((freqTenths, label) in KemerovoFmDirectory.sanitizeCustomLabelsMap(raw)) {
            put(freqTenths.toString(), label)
        }
    }

    private fun encodeMaintenance(snapshot: SettingsBackupSnapshot): JSONObject {
        val safe = MaintenanceTracker.sanitizeConfig(snapshot.maintenanceConfig)
        return JSONObject().apply {
            put("odometerBaseKm", safe.odometerBaseKm)
            put("serviceIntervalKm", safe.serviceIntervalKm)
            put("serviceIntervalHours", safe.serviceIntervalHours)
            put("serviceStartOdoKm", safe.serviceStartOdoKm)
            put("serviceStartEngineSec", safe.serviceStartEngineSec)
            put("grmIntervalKm", safe.grmIntervalKm)
            put("grmStartOdoKm", safe.grmStartOdoKm)
            put("plugsIntervalKm", safe.plugsIntervalKm)
            put("plugsStartOdoKm", safe.plugsStartOdoKm)
            put("brakeFluidIntervalKm", safe.brakeFluidIntervalKm)
            put("brakeFluidStartOdoKm", safe.brakeFluidStartOdoKm)
            put("osagoExpiryEpochDay", safe.osagoExpiryEpochDay)
            put("totalGpsDistanceKm", MaintenanceTracker.sanitizeKm(snapshot.totalGpsDistanceKm))
            put("totalEngineSeconds", MaintenanceTracker.sanitizeEngineSeconds(snapshot.totalEngineSeconds))
        }
    }

    fun decode(rawJson: String?): SettingsBackupSnapshot? {
        if (BackupDiagnostics.validateBackupPayloadStructure(
                rawJson = rawJson,
                maxBytes = MAX_BACKUP_BYTES,
                maxSupportedSchema = SCHEMA_VERSION
            ) != BackupFailureReason.OK
        ) {
            return null
        }
        return runCatching { decodeRootObject(JSONObject(rawJson!!)) }.getOrNull()
    }

    private fun decodeRootObject(root: JSONObject): SettingsBackupSnapshot {
        val maintObj = root.optJSONObject("maintenance")
        val totalGpsKm = MaintenanceTracker.sanitizeKm(maintObj?.optDouble("totalGpsDistanceKm", 0.0) ?: 0.0)
        val totalEngineSec = MaintenanceTracker.sanitizeEngineSeconds(
            if (maintObj != null) DataJsonSecurity.optSaturatedLong(maintObj, "totalEngineSeconds", 0L) else 0L
        )
        val dualTripObj = root.optJSONObject("dualTrip")
        return SettingsBackupSnapshot(
            skin = parseEnum(optNonNullString(root, "skin"), LauncherSkin.AMBIENT_HORIZON),
            accentHue = normalizeHue(root.optDouble("accentHue", 205.0).toFloat(), 205f),
            textTintMode = parseEnum(optNonNullString(root, "textTintMode"), TextTintMode.DEFAULT),
            textHue = normalizeHue(root.optDouble("textHue", 195.0).toFloat(), 195f),
            themeOverride = parseEnum(optNonNullString(root, "themeOverride"), ThemeOverrideMode.AUTO),
            wallpaperEnabled = root.optBoolean("wallpaperEnabled", true),
            slotsBySkin = decodeSlotsBySkin(root.optJSONObject("slotsBySkin")),
            pinnedPackages = decodePinnedPackages(root.optJSONArray("pinnedPackages")),
            radioPresetsTenths = decodeRadioPresets(root.optJSONArray("radioPresetsTenths")),
            speedLimitPreset = parseEnum(optNonNullString(root, "speedLimitPreset"), SpeedLimitPreset.HIGHWAY_108),
            autoLaunchTarget = parseEnum(optNonNullString(root, "autoLaunchTarget"), AutoLaunchTarget.NONE),
            obdLiveEnabled = root.optBoolean("obdLiveEnabled", false),
            tripCardMode = parseEnum(optNonNullString(root, "tripCardMode"), TripCardMode.TRIP),
            maintenanceConfig = decodeMaintenanceConfig(maintObj, totalGpsKm),
            totalGpsDistanceKm = totalGpsKm,
            totalEngineSeconds = totalEngineSec,
            warmupChimeEnabled = root.optBoolean("warmupChimeEnabled", false),
            autoBrightness = decodeAutoBrightness(root.optJSONObject("autoBrightness")),
            radioCustomLabels = decodeRadioCustomLabels(root.optJSONObject("radioCustomLabels")),
            widgetPrefs = decodeWidgetPrefs(root.optJSONObject("widgetPrefs")),
            vehicleName = LauncherPrefs.sanitizeVehicleName(optNonNullString(root, "vehicleName")),
            safetyAlerts = decodeSafetyAlerts(root.optJSONObject("safetyAlerts")),
            savedPlaces = decodeSavedPlaces(root.optJSONArray("savedPlaces")),
            tripAState = PersistedTripState.decode(dualTripObj?.let { optNonNullString(it, "tripA") }),
            tripBState = PersistedTripState.decode(dualTripObj?.let { optNonNullString(it, "tripB") }),
            activeTripLeg = TripLegId.fromWire(dualTripObj?.let { optNonNullString(it, "activeLeg") }),
            preferredApps = root.optJSONObject("preferredApps")?.let { PreferredAppsConfig.decodeJson(it.toString()) }
                ?: PreferredAppsConfig(),
            coldBootVolumeCapPct = AudioVolumePolicy.clampCapPct(
                DataJsonSecurity.optSaturatedInt(root, "coldBootVolumeCapPct", 0)
            ),
            fuelCalibration = decodeFuelCalibration(root.optJSONObject("fuelCalibration"))
        )
    }

    internal fun encodeFuelCalibrationJson(cal: FuelCalibration): String {
        val s = cal.normalized()
        return JSONObject()
            .put("displacementLiters", s.displacementLiters)
            .put("volumetricEfficiencyPct", s.volumetricEfficiencyPct)
            .put("stoichAfr", s.stoichAfr)
            .put("fuelDensityGPerL", s.fuelDensityGPerL)
            .toString()
    }

    internal fun decodeFuelCalibrationJson(raw: String?): FuelCalibration {
        if (!StrictJsonGuard.hasSafeJsonStructure(
                raw = raw,
                maxDepth = StrictJsonGuard.DEFAULT_MAX_DEPTH,
                maxUtf8Bytes = 1024,
                rootKind = JsonRootKind.OBJECT,
                rejectDuplicateKeys = true
            )
        ) {
            return FuelCalibration()
        }
        return runCatching { decodeFuelCalibration(JSONObject(raw!!)) }.getOrDefault(FuelCalibration())
    }

    private fun decodeFuelCalibration(obj: JSONObject?): FuelCalibration {
        if (obj == null) return FuelCalibration()
        return FuelCalibration(
            displacementLiters = obj.optDouble("displacementLiters", 1.6),
            volumetricEfficiencyPct = obj.optDouble("volumetricEfficiencyPct", 82.0),
            stoichAfr = obj.optDouble("stoichAfr", 14.7),
            fuelDensityGPerL = obj.optDouble("fuelDensityGPerL", 745.0)
        ).normalized()
    }

    private fun decodeSlotsBySkin(slotsObj: JSONObject?): Map<LauncherSkin, List<WidgetSlotConfig>> =
        LauncherSkin.entries.associateWith { s ->
            val encoded = slotsObj?.let { optNonNullString(it, s.name) }
                ?.takeIf { it.isNotBlank() && it.length <= WidgetLayoutEngine.MAX_ENCODED_LEN }
            WidgetLayoutEngine.decode(encoded, s)
        }

    private fun decodePinnedPackages(pinnedArr: JSONArray?): List<String> {
        if (pinnedArr == null) return QuickApp.DEFAULT_PINNED_PACKAGES
        val limit = minOf(pinnedArr.length(), MAX_PINNED * 2)
        val rawPins = ArrayList<String>(limit)
        for (i in 0 until limit) {
            val item = pinnedArr.opt(i) as? String ?: continue
            rawPins.add(item)
        }
        return sanitizePinned(rawPins)
    }

    private fun decodeRadioPresets(presetsArr: JSONArray?): List<Int> {
        if (presetsArr == null) return FmRadioPresets.DEFAULTS
        val limit = minOf(presetsArr.length(), FmRadioPresets.PRESET_COUNT)
        val rawPresets = ArrayList<Int>(limit)
        for (i in 0 until limit) rawPresets.add(DataJsonSecurity.optSaturatedIntAt(presetsArr, i, -1))
        return FmRadioPresets.normalize(rawPresets)
    }

    private fun decodeAutoBrightness(brightObj: JSONObject?): AutoBrightnessConfig {
        if (brightObj == null) return AutoBrightnessConfig()
        return DriverAssistRules.sanitizeAutoBrightness(
            AutoBrightnessConfig(
                enabled = brightObj.optBoolean("enabled", false),
                dayPercent = DataJsonSecurity.optSaturatedInt(brightObj, "dayPercent", AutoBrightnessConfig.DEFAULT_DAY_PERCENT),
                nightPercent = DataJsonSecurity.optSaturatedInt(brightObj, "nightPercent", AutoBrightnessConfig.DEFAULT_NIGHT_PERCENT)
            )
        )
    }

    private fun decodeRadioCustomLabels(labelsObj: JSONObject?): Map<Int, String> {
        if (labelsObj == null) return emptyMap()
        val rawLabels = LinkedHashMap<Int, String>()
        val keys = labelsObj.keys()
        var scanned = 0
        val scanLimit = KemerovoFmDirectory.MAX_CUSTOM_LABELS * 2
        while (keys.hasNext() && scanned < scanLimit) {
            scanned++
            val k = keys.next()
            val freqTenths = k.toIntOrNull() ?: continue
            if (k != freqTenths.toString()) continue
            val rawVal = labelsObj.opt(k) as? String ?: continue
            rawLabels[freqTenths] = rawVal
        }
        return KemerovoFmDirectory.sanitizeCustomLabelsMap(rawLabels)
    }

    private fun decodeMaintenanceConfig(maintObj: JSONObject?, totalGpsKm: Double): MaintenanceConfig {
        if (maintObj == null) return MaintenanceConfig()
        val safeOdoBase = MaintenanceTracker.sanitizeKm(maintObj.optDouble("odometerBaseKm", 0.0))
        val fallbackStartOdo = MaintenanceTracker.sanitizeKm(safeOdoBase + totalGpsKm)
        return MaintenanceTracker.sanitizeConfig(
            MaintenanceConfig(
                odometerBaseKm = safeOdoBase,
                serviceIntervalKm = DataJsonSecurity.optSaturatedInt(maintObj, "serviceIntervalKm", MaintenanceConfig.DEFAULT_INTERVAL_KM),
                serviceIntervalHours = DataJsonSecurity.optSaturatedInt(maintObj, "serviceIntervalHours", MaintenanceConfig.DEFAULT_INTERVAL_HOURS),
                serviceStartOdoKm = MaintenanceTracker.sanitizeKm(maintObj.optDouble("serviceStartOdoKm", 0.0)),
                serviceStartEngineSec = DataJsonSecurity.optSaturatedLong(maintObj, "serviceStartEngineSec", 0L),
                grmIntervalKm = DataJsonSecurity.optSaturatedInt(maintObj, "grmIntervalKm", MaintenanceConfig.DEFAULT_GRM_INTERVAL_KM),
                grmStartOdoKm = optStartOdo(maintObj, "grmStartOdoKm", fallbackStartOdo),
                plugsIntervalKm = DataJsonSecurity.optSaturatedInt(maintObj, "plugsIntervalKm", MaintenanceConfig.DEFAULT_PLUGS_INTERVAL_KM),
                plugsStartOdoKm = optStartOdo(maintObj, "plugsStartOdoKm", fallbackStartOdo),
                brakeFluidIntervalKm = DataJsonSecurity.optSaturatedInt(maintObj, "brakeFluidIntervalKm", MaintenanceConfig.DEFAULT_BRAKE_FLUID_INTERVAL_KM),
                brakeFluidStartOdoKm = optStartOdo(maintObj, "brakeFluidStartOdoKm", fallbackStartOdo),
                osagoExpiryEpochDay = DataJsonSecurity.optSaturatedLong(maintObj, "osagoExpiryEpochDay", 0L)
            )
        )
    }

    private fun optStartOdo(maintObj: JSONObject, key: String, fallback: Double): Double {
        if (!maintObj.has(key) || maintObj.isNull(key)) return fallback
        val v = maintObj.optDouble(key, fallback)
        return if (v.isFinite()) MaintenanceTracker.sanitizeKm(v) else fallback
    }

    /**
     * Atomically writes BOM-free UTF-8 JSON backup via [AtomicJsonFileStore.writeAtomicBytes].
     */
    fun writeAtomic(targetFile: File, snapshot: SettingsBackupSnapshot): Boolean = synchronized(fileIoLock) {
        val encoded = runCatching { encode(snapshot).toByteArray(StandardCharsets.UTF_8) }.getOrNull() ?: return false
        if (encoded.size > MAX_BACKUP_BYTES) return false
        AtomicJsonFileStore.writeAtomicBytes(targetFile, encoded)
    }

    /** Strictly decodes UTF-8 backup bytes, stripping at most one leading UTF-8 BOM (RFC 8259 §8.1 / Windows interop). */
    internal fun decodeUtf8BackupBytesStrict(bytes: ByteArray, maxBytes: Int = MAX_BACKUP_BYTES): String? {
        if (bytes.isEmpty() || bytes.size > maxBytes) return null
        val offset = if (bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte()
        ) 3 else 0
        if (offset >= bytes.size) return null
        return try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes, offset, bytes.size - offset))
                .toString()
        } catch (_: CharacterCodingException) {
            null
        }
    }

    /** Reads backup JSON with single-syscall NOFOLLOW symlink rejection, strict UTF-8 + single-BOM decode, and validated .bak recovery. */
    fun readBounded(sourceFile: File): SettingsBackupSnapshot? = synchronized(fileIoLock) {
        val bytes = AtomicJsonFileStore.readAtomicBytes(
            sourceFile = sourceFile,
            maxBytes = MAX_BACKUP_BYTES,
            validator = { candidate ->
                val raw = decodeUtf8BackupBytesStrict(candidate, MAX_BACKUP_BYTES) ?: return@readAtomicBytes false
                BackupDiagnostics.isValidBackupPayload(
                    rawJson = raw,
                    maxBytes = MAX_BACKUP_BYTES,
                    maxSupportedSchema = SCHEMA_VERSION
                )
            }
        ) ?: return null
        val rawJson = decodeUtf8BackupBytesStrict(bytes, MAX_BACKUP_BYTES) ?: return null
        decode(rawJson)
    }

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
            val item = arr.opt(i) as? String ?: continue
            byName[item.trim()]?.let { out.add(it) }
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
                    put("lat", DataJsonSecurity.canonicalizeZero(p.lat))
                    put("lon", DataJsonSecurity.canonicalizeZero(p.lon))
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
            val lat = DataJsonSecurity.canonicalizeZero(item.optDouble("lat", Double.NaN))
            val lon = DataJsonSecurity.canonicalizeZero(item.optDouble("lon", Double.NaN))
            if (!SavedPlacesCatalog.isValidMercatorCoord(lat, lon)) continue
            val icon = parseEnum(optNonNullString(item, "icon"), SavedPlaceIcon.PIN)
            val id = optNonNullString(item, "id")
            val label = optNonNullString(item, "label")
            out.add(SavedPlace(id = id, label = label, lat = lat, lon = lon, icon = icon))
        }
        return SavedPlacesCatalog.sanitizeList(out)
    }

    private fun optNonNullString(obj: JSONObject, key: String): String =
        (obj.opt(key) as? String) ?: ""

    private inline fun <reified T : Enum<T>> parseEnum(raw: String?, defaultValue: T): T {
        if (raw.isNullOrBlank()) return defaultValue
        return runCatching { enumValueOf<T>(raw.trim()) }.getOrDefault(defaultValue)
    }
}
