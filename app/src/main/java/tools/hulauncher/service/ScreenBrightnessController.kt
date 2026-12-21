package tools.hulauncher.service

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.WindowManager
import tools.hulauncher.domain.AutoBrightnessConfig
import tools.hulauncher.domain.DriverAssistRules
import java.lang.ref.WeakReference
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Conflates rapid brightness updates onto a single off-main worker so slider drags coalesce to the
 * latest target without queuing blocking `Settings.System` Binder IPCs on the Main thread.
 */
internal class ConflatedBrightnessDispatcher(
    private val executor: Executor,
    private val onWarn: (String) -> Unit = { Log.w(TAG, it) }
) {
    private class PendingTask(
        val task: () -> Unit,
        val onRejected: (() -> Unit)?
    )

    private val lock = Any()
    private var pending: PendingTask? = null
    private var draining: Boolean = false

    fun submit(task: () -> Unit) = submit(task, null)

    fun submit(task: () -> Unit, onRejected: (() -> Unit)?) {
        val entry = PendingTask(task, onRejected)
        val shouldDispatch = synchronized(lock) {
            pending = entry
            if (!draining) {
                draining = true
                true
            } else {
                false
            }
        }
        if (shouldDispatch) {
            dispatchDrain(entry)
        }
    }

    private fun dispatchDrain(initialEntry: PendingTask) {
        var currentEntry = initialEntry
        var handedOff = false
        try {
            while (true) {
                val failure = try {
                    executor.execute { drainLoop() }
                    null
                } catch (e: RejectedExecutionException) {
                    onWarn("Brightness worker rejected update: ${e.javaClass.simpleName}")
                    e
                } catch (e: Exception) {
                    onWarn("Brightness worker dispatch failed: ${e.javaClass.simpleName}")
                    e
                }
                if (failure == null) {
                    handedOff = true
                    return
                }
                var invokeRejected = false
                var concurrentEntry: PendingTask? = null
                synchronized(lock) {
                    val curPending = pending
                    if (curPending === currentEntry) {
                        pending = null
                        draining = false
                        handedOff = true
                        invokeRejected = true
                    } else if (curPending != null) {
                        concurrentEntry = curPending
                    } else {
                        draining = false
                        handedOff = true
                    }
                }
                if (invokeRejected) {
                    currentEntry.onRejected?.invoke()
                    return
                }
                if (concurrentEntry != null) {
                    currentEntry = concurrentEntry!!
                    continue
                }
                return
            }
        } finally {
            if (!handedOff) {
                synchronized(lock) {
                    if (pending === currentEntry) pending = null
                    draining = false
                }
            }
        }
    }

    private fun drainLoop() {
        try {
            while (true) {
                val next = synchronized(lock) {
                    val entry = pending
                    if (entry == null) {
                        draining = false
                        null
                    } else {
                        pending = null
                        entry
                    }
                } ?: return
                try {
                    next.task()
                } catch (e: Exception) {
                    onWarn("Brightness task failed: ${e.javaClass.simpleName}")
                }
            }
        } catch (t: Throwable) {
            synchronized(lock) { draining = false }
            throw t
        }
    }

    private companion object {
        private const val TAG = "ScreenBrightness"
    }
}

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
    private const val WORKER_KEEP_ALIVE_SEC = 5L

    private val writeSeq = AtomicLong(0L)
    private val systemWriteLock = Any()
    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }
    private val workerDispatcher: ConflatedBrightnessDispatcher by lazy {
        val pool = ThreadPoolExecutor(
            0, 1, WORKER_KEEP_ALIVE_SEC, TimeUnit.SECONDS, LinkedBlockingQueue()
        ) { r -> Thread(r, "LacettiBrightness").apply { isDaemon = true } }
        ConflatedBrightnessDispatcher(pool)
    }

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
        val appCtx = activity.applicationContext
        val actRef = WeakReference(activity)
        applyWithSeams(
            config = config,
            isNight = isNight,
            dispatcher = workerDispatcher,
            canWriteChecker = { canWriteSystemSettings(appCtx) },
            systemWriter = { value -> writeSystemBrightnessSerialized(appCtx, value) },
            mainPoster = { block -> runCatching { mainHandler.post(block) } },
            windowSetter = { target -> actRef.get()?.let { setWindowBrightness(it, target) } }
        )
    }

    internal fun applyWithSeams(
        config: AutoBrightnessConfig,
        isNight: Boolean,
        dispatcher: ConflatedBrightnessDispatcher,
        canWriteChecker: () -> Boolean,
        systemWriter: (Int) -> Boolean,
        mainPoster: (() -> Unit) -> Unit,
        windowSetter: (Float) -> Unit
    ) {
        val safe = DriverAssistRules.sanitizeAutoBrightness(config)
        if (!safe.enabled) {
            writeSeq.incrementAndGet()
            windowSetter(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE)
            return
        }
        val targetPercent = DriverAssistRules.targetBrightnessPercent(safe, isNight)
        val windowFallback = computeWindowBrightness(targetPercent)
        val systemValue = computeSystemBrightness(targetPercent)
        val seq = writeSeq.incrementAndGet()
        dispatcher.submit(
            task = {
                if (writeSeq.get() != seq) return@submit
                val canWrite = runCatching { canWriteChecker() }.getOrDefault(false)
                val wroteSystem = if (canWrite) runCatching { systemWriter(systemValue) }.getOrDefault(false) else false
                if (writeSeq.get() != seq) return@submit
                val windowTarget = if (wroteSystem) {
                    WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                } else {
                    windowFallback
                }
                mainPoster {
                    if (writeSeq.get() != seq) return@mainPoster
                    windowSetter(windowTarget)
                }
            },
            onRejected = {
                if (writeSeq.get() == seq) {
                    windowSetter(windowFallback)
                }
            }
        )
    }

    /** Process-wide serialized Settings.System brightness writer shared by UI slider and background runner. */
    internal fun writeSystemBrightnessSerialized(appContext: Context, systemValue: Int): Boolean =
        synchronized(systemWriteLock) { writeSystemBrightnessBlocking(appContext, systemValue) }

    private fun writeSystemBrightnessBlocking(appContext: Context, systemValue: Int): Boolean =
        runCatching {
            val resolver = appContext.contentResolver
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
