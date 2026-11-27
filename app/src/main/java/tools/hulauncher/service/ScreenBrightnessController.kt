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
            val systemValue = ((targetPercent / 100f) * MAX_SYSTEM_BRIGHTNESS)
                .roundToInt()
                .coerceIn(MIN_SYSTEM_BRIGHTNESS, MAX_SYSTEM_BRIGHTNESS)
            val wroteSystem = runCatching {
                val resolver = activity.contentResolver
                Settings.System.putInt(
                    resolver,
                    Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
                )
                Settings.System.putInt(
                    resolver,
                    Settings.System.SCREEN_BRIGHTNESS,
                    systemValue
                )
            }.getOrDefault(false)
            if (wroteSystem) {
                setWindowBrightness(activity, WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE)
                return
            }
        }
        val windowLevel = (targetPercent / 100f).coerceIn(MIN_WINDOW_BRIGHTNESS, MAX_WINDOW_BRIGHTNESS)
        setWindowBrightness(activity, windowLevel)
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
        runCatching {
            val window = activity.window ?: return
            val lp = window.attributes
            if (abs(lp.screenBrightness - value) >= 0.005f) {
                lp.screenBrightness = value
                window.attributes = lp
            }
        }
    }
}
