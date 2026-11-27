package tools.hulauncher.data

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.provider.Settings
import android.util.Log
import android.util.LruCache
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

@Immutable
data class InstalledApp(
    val packageName: String,
    val label: String
)

/**
 * Asynchronous installed app catalog & reliable YT5760B/XYAuto app launcher.
 * Keeps [InstalledApp] bitmap-free and decodes icons lazily at 64×64 into a bounded 2.5 MB
 * [ImageBitmap] LruCache so low-RAM head units never hold full-drawer bitmaps in memory.
 */
class AppCatalogRepository(context: Context) : Closeable {
    private val appContext = context.applicationContext
    private val pm: PackageManager = appContext.packageManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val iconDispatcher = Dispatchers.IO.limitedParallelism(MAX_ICON_WORKERS)
    private val reloadLock = Any()
    private var reloadJob: Job? = null
    private var packageReceiverRegistered = false
    @Volatile
    private var iconsEvicted = false
    @Volatile
    private var pinnedSet: Set<String> = emptySet()

    private class CachedIcon(val bitmap: ImageBitmap, val byteSize: Int)

    private val pinnedIconCache = ConcurrentHashMap<String, ImageBitmap>()
    private val iconCache = object : LruCache<String, CachedIcon>(ICON_CACHE_BYTES) {
        override fun sizeOf(key: String, value: CachedIcon): Int = value.byteSize.coerceAtLeast(1)
    }
    private val iconInFlight = ConcurrentHashMap.newKeySet<String>()
    private val iconMissing = ConcurrentHashMap.newKeySet<String>()
    private val iconRevisionFlushScheduled = AtomicBoolean(false)

    private val _apps = MutableStateFlow<List<InstalledApp>>(emptyList())
    val apps: StateFlow<List<InstalledApp>> = _apps.asStateFlow()

    private val _loadedOnce = MutableStateFlow(false)
    val loadedOnce: StateFlow<Boolean> = _loadedOnce.asStateFlow()

    private val _iconRevision = MutableStateFlow(0L)
    val iconRevision: StateFlow<Long> = _iconRevision.asStateFlow()

    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            try {
                // Skip transient ACTION_PACKAGE_REMOVED during in-place app updates (ACTION_PACKAGE_REPLACED follows)
                if (intent?.action == Intent.ACTION_PACKAGE_REMOVED &&
                    intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)
                ) {
                    return
                }
                val pkg = intent?.data?.schemeSpecificPart
                if (!pkg.isNullOrEmpty()) {
                    val removedPinned = pinnedIconCache.remove(pkg) != null
                    val removedCached = iconCache.remove(pkg) != null
                    val removedMissing = iconMissing.remove(pkg)
                    if (removedPinned || removedCached || removedMissing) {
                        bumpIconRevisionCoalesced()
                    }
                }
                reloadApps()
            } catch (_: Throwable) {
            }
        }
    }

    fun registerPackageReceiver() {
        if (packageReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        try {
            ContextCompat.registerReceiver(appContext, packageReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            packageReceiverRegistered = true
        } catch (t: Throwable) {
            Log.w(TAG, "registerPackageReceiver failed: ${t.javaClass.simpleName}")
        }
    }

    fun unregister() {
        if (!packageReceiverRegistered) return
        runCatching { appContext.unregisterReceiver(packageReceiver) }
        packageReceiverRegistered = false
    }

    override fun close() {
        unregister()
        scope.cancel()
    }

    fun onForegroundResume() {
        if (iconsEvicted) {
            iconsEvicted = false
            _iconRevision.update { it + 1L }
        }
    }

    fun updatePinnedSet(packages: List<String>) {
        val nextSet = packages.toHashSet()
        pinnedSet = nextSet
        pinnedIconCache.keys.retainAll(nextSet)
    }

    /**
     * Warms a small priority list (e.g. pinned apps) on IO immediately at startup.
     */
    fun preloadIcons(packages: List<String>) {
        updatePinnedSet(packages)
        if (packages.isEmpty()) return
        scope.launch(iconDispatcher) {
            var loadedAny = false
            for (pkg in packages) {
                if (pinnedIconCache.containsKey(pkg) || iconCache.get(pkg) != null || pkg in iconMissing) continue
                if (!iconInFlight.add(pkg)) continue
                try {
                    if (decodeAndCacheIconSync(pkg)) {
                        loadedAny = true
                    }
                } finally {
                    iconInFlight.remove(pkg)
                }
            }
            if (loadedAny) {
                bumpIconRevisionCoalesced()
            }
        }
    }

    /**
     * Synchronous RAM lookup for a package icon; schedules lazy background decode on miss.
     */
    fun getIcon(packageName: String): ImageBitmap? {
        pinnedIconCache[packageName]?.let { return it }
        iconCache.get(packageName)?.let { return it.bitmap }
        if (packageName in iconMissing) return null
        if (iconInFlight.add(packageName)) {
            scope.launch(iconDispatcher) {
                try {
                    if (decodeAndCacheIconSync(packageName)) {
                        bumpIconRevisionCoalesced()
                    }
                } finally {
                    iconInFlight.remove(packageName)
                }
            }
        }
        return null
    }

    private fun bumpIconRevisionCoalesced() {
        if (iconRevisionFlushScheduled.compareAndSet(false, true)) {
            scope.launch {
                delay(ICON_REVISION_COALESCE_MS)
                iconRevisionFlushScheduled.set(false)
                _iconRevision.update { it + 1L }
            }
        }
    }

    private fun decodeAndCacheIconSync(packageName: String): Boolean {
        val drawable = try {
            pm.getApplicationIcon(packageName)
        } catch (_: PackageManager.NameNotFoundException) {
            iconMissing.add(packageName)
            return false
        } catch (_: Throwable) {
            // Do not permanently blacklist on transient Binder / OOM failure
            return false
        }
        val bmp = drawableToBitmap(drawable, ICON_SIZE_PX) ?: return false
        val imgBmp = bmp.asImageBitmap()
        val byteSize = runCatching { bmp.allocationByteCount }.getOrDefault(bmp.width * bmp.height * 4)
        if (packageName in pinnedSet) {
            pinnedIconCache[packageName] = imgBmp
        } else {
            iconCache.put(packageName, CachedIcon(imgBmp, byteSize))
        }
        iconMissing.remove(packageName)
        return true
    }

    fun isPackageInstalledEnabled(packageName: String): Boolean = try {
        val info = pm.getApplicationInfo(packageName, 0)
        info.enabled && pm.getLaunchIntentForPackage(packageName) != null
    } catch (_: PackageManager.NameNotFoundException) {
        false
    } catch (e: Throwable) {
        Log.w(TAG, "Transient PM check error for $packageName: ${e.javaClass.simpleName}")
        true
    }

    fun reloadApps() {
        synchronized(reloadLock) {
            reloadJob?.cancel()
            reloadJob = scope.launch {
                val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
                    addCategory(Intent.CATEGORY_LAUNCHER)
                }
                val resolved = try {
                    pm.queryIntentActivities(mainIntent, 0)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to query launcher apps: ${e.javaClass.simpleName}")
                    return@launch
                }

                val selfPkg = appContext.packageName
                val seen = HashSet<String>(resolved.size)
                val list = ArrayList<InstalledApp>(resolved.size)
                for (info in resolved) {
                    ensureActive()
                    val pkg = info.activityInfo?.packageName ?: continue
                    if (pkg == selfPkg || !seen.add(pkg)) continue
                    val rawLabel = info.loadLabel(pm)?.toString()?.trim().orEmpty().ifEmpty { pkg }
                    val label = QuickApp.friendlyLabelOverride(pkg) ?: rawLabel
                    list.add(InstalledApp(pkg, label))
                }
                ensureActive()
                list.sortWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.label })
                _apps.value = list
                _loadedOnce.value = true
            }
        }
    }

    private fun drawableToBitmap(drawable: Drawable, maxPx: Int): Bitmap? {
        return try {
            if (drawable is BitmapDrawable && drawable.bitmap != null) {
                val src = drawable.bitmap
                if (src.isRecycled || src.width <= 0 || src.height <= 0) return null
                if (src.width <= maxPx && src.height <= maxPx) {
                    return src
                }
                val ratio = minOf(maxPx.toFloat() / src.width, maxPx.toFloat() / src.height)
                val targetW = (src.width * ratio).toInt().coerceAtLeast(1)
                val targetH = (src.height * ratio).toInt().coerceAtLeast(1)
                return Bitmap.createScaledBitmap(src, targetW, targetH, true)
            }
            val intrinsicW = drawable.intrinsicWidth
            val intrinsicH = drawable.intrinsicHeight
            val (targetW, targetH) = if (intrinsicW > 0 && intrinsicH > 0) {
                val ratio = minOf(maxPx.toFloat() / intrinsicW, maxPx.toFloat() / intrinsicH)
                (intrinsicW * ratio).toInt().coerceIn(1, maxPx) to
                    (intrinsicH * ratio).toInt().coerceIn(1, maxPx)
            } else {
                maxPx to maxPx
            }
            val bitmap = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            drawable.setBounds(0, 0, targetW, targetH)
            drawable.draw(canvas)
            bitmap
        } catch (_: Throwable) {
            null
        }
    }

    fun launchPackage(packageName: String): Boolean {
        return try {
            val intent = pm.getLaunchIntentForPackage(packageName) ?: return false
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            appContext.startActivity(intent)
            true
        } catch (e: Exception) {
            Log.w(TAG, "launchPackage failed: ${e.javaClass.simpleName}")
            false
        }
    }

    private fun launchFirstAvailable(packages: List<String>): Boolean {
        for (pkg in packages) {
            if (launchPackage(pkg)) return true
        }
        return false
    }

    /** Launches a well-known head-unit app, trying each candidate package in order. */
    fun launch(app: QuickApp): Boolean = when (app) {
        QuickApp.BLUETOOTH_AUDIO -> launchBluetoothAudio()
        QuickApp.SETTINGS -> launchSettings()
        else -> launchFirstAvailable(app.candidates)
    }

    /**
     * Launches the requested [packageName] directly first (returning its [QuickApp] group on success so
     * caller hooks such as Radio / OBD scanner yield still fire), falling back to [launch] only if the
     * requested package is unavailable. Redirects AOSP `com.android.bluetooth` stub directly to [QuickApp.BLUETOOTH_AUDIO].
     */
    fun launchForPackage(packageName: String): QuickApp? =
        resolveAndLaunchPackage(packageName, ::launchPackage, ::launch)

    /**
     * Launches the exported Bluetooth Suite package (`com.autochips.bluetooth`) cleanly via
     * PackageManager launch intent (avoiding unexported `BtMusicActivity` SecurityException).
     */
    private fun launchBluetoothAudio(): Boolean {
        if (launchFirstAvailable(QuickApp.BLUETOOTH_AUDIO.candidates)) {
            return true
        }
        return try {
            val intent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_APP_MUSIC)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appContext.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun launchSettings(): Boolean {
        if (launchFirstAvailable(QuickApp.SETTINGS.candidates)) return true
        return try {
            val intent = Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            appContext.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun onTrimMemory() {
        iconsEvicted = true
        iconCache.evictAll()
        iconMissing.clear()
    }

    companion object {
        private const val TAG = "AppCatalogRepository"
        private const val AOSP_BLUETOOTH_STUB_PACKAGE = "com.android.bluetooth"
        private const val MAX_ICON_WORKERS = 2
        private const val ICON_SIZE_PX = 64
        private const val ICON_CACHE_BYTES = 2_621_440 // 2.5 MB
        private const val ICON_REVISION_COALESCE_MS = 24L

        internal fun resolveAndLaunchPackage(
            packageName: String,
            launchDirect: (String) -> Boolean,
            launchQuick: (QuickApp) -> Boolean
        ): QuickApp? {
            if (packageName == AOSP_BLUETOOTH_STUB_PACKAGE) {
                return if (launchQuick(QuickApp.BLUETOOTH_AUDIO)) QuickApp.BLUETOOTH_AUDIO else null
            }
            val quick = QuickApp.forPackage(packageName)
            if (launchDirect(packageName)) {
                return quick
            }
            return if (quick != null && launchQuick(quick)) quick else null
        }
    }
}
