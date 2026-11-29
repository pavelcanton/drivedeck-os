package tools.hulauncher.service

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.view.WindowManager
import tools.hulauncher.domain.AutoBrightnessConfig
import tools.hulauncher.domain.DriverAssistRules
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Applies Day/Night screen brightness automatically via Android system settings when granted
 * (`WRITE_SETTINGS`), or safely falls back to per-window brightness override without permissions.
 */
object ScreenBrightnessController {
    private const val MIN_SYSTEM_BRIGHTNESS = 25
    private const val MAX_SYSTEM_BRIGHTNESS = 255
    private const val MIN_WINDOW_BRIGHTNESS = 0.10f
    private const val MAX_WINDOW_BRIGHTNESS = 1.0f
    private const val WINDOW_BRIGHTNESS_EPSILON = 0.005f

    internal fun computeSystemBrightness(targetPercent: Int): Int =
        ((targetPercent / 100f) * MAX_SYSTEM_BRIGHTNESS)
            .roundToInt()
            .coerceIn(MIN_SYSTEM_BRIGHTNESS, MAX_SYSTEM_BRIGHTNESS)

    internal fun computeWindowBrightness(targetPercent: Int): Float =
        (targetPercent / 100f).coerceIn(MIN_WINDOW_BRIGHTNESS, MAX_WINDOW_BRIGHTNESS)

    internal fun shouldUpdateWindowBrightness(current: Float, target: Float): Boolean =
        target.isFinite() && (!current.isFinite() || abs(current - target) >= WINDOW_BRIGHTNESS_EPSILON)

    fun canWriteSystemSettings(context: Context): Boolean =
        runCatching { Settings.System.canWrite(context) }.getOrDefault(false)

    fun apply(activity: Activity, config: AutoBrightnessConfig, isNight: Boolean) {
        val safe = DriverAssistRules.sanitizeAutoBrightness(config)
        if (!safe.enabled) {
            setWindowBrightness(activity, WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE)
            return
        }
        val targetPercent = DriverAssistRules.targetBrightnessPercent(safe, isNight)
        if (canWriteSystemSettings(activity)) {
            val systemValue = computeSystemBrightness(targetPercent)
            val wroteSystem = runCatching {
                val resolver = activity.contentResolver
                val currentMode = runCatching {
                    Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS_MODE)
                }.getOrNull()
                val modeOk = currentMode == Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL ||
                    Settings.System.putInt(
                        resolver,
                        Settings.System.SCREEN_BRIGHTNESS_MODE,
                        Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
                    )
                val currentValue = runCatching {
                    Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS)
                }.getOrNull()
                val valueOk = currentValue == systemValue ||
                    Settings.System.putInt(
                        resolver,
                        Settings.System.SCREEN_BRIGHTNESS,
                        systemValue
                    )
                modeOk && valueOk
            }.getOrDefault(false)
            if (wroteSystem) {
                setWindowBrightness(activity, WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE)
                return
            }
        }
        setWindowBrightness(activity, computeWindowBrightness(targetPercent))
    }

    /**
     * Opens the Android "Modify system settings" permission screen for this package,
     * falling back to general Android Settings on OEM ROMs lacking the dedicated screen.
     */
    fun openWriteSettingsIntent(context: Context): Boolean {
        val manageIntent = Intent(
            Settings.ACTION_MANAGE_WRITE_SETTINGS,
            Uri.parse("package:${context.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val openedManage = runCatching {
            context.startActivity(manageIntent)
            true
        }.getOrDefault(false)
        if (openedManage) return true
        return runCatching {
            context.startActivity(
                Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            true
        }.getOrDefault(false)
    }

    private fun setWindowBrightness(activity: Activity, value: Float) {
        if (activity.isFinishing || activity.isDestroyed) return
        runCatching {
            val window = activity.window ?: return
            val lp = window.attributes
            if (shouldUpdateWindowBrightness(lp.screenBrightness, value)) {
                lp.screenBrightness = value
                window.attributes = lp
            }
        }
    }
}
