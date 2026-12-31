package tools.hulauncher.data

import android.app.ActivityManager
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
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@Immutable
data class InstalledApp(val packageName: String, val label: String)
internal class AppCatalogEntryRaw(val packageName: String, val loadLabel: () -> CharSequence?)
internal class LoadedIconResult(val bitmap: ImageBitmap, val byteSize: Int)

/**
 * Asynchronous installed app catalog & reliable YT5760B/XYAuto app launcher.
 * Keeps [InstalledApp] bitmap-free and decodes icons lazily at 64×64 into a bounded 2.5 MB
 * [ImageBitmap] LRU cache so low-RAM head units never hold full-drawer bitmaps in memory.
 */
class AppCatalogRepository internal constructor(
    context: Context,
    private val appListLoader: (() -> List<AppCatalogEntryRaw>)?,
    private val iconLoader: ((String) -> LoadedIconResult?)?,
    private val reloadRetryDelayMs: Long = RELOAD_RETRY_BASE_DELAY_MS
) : Closeable {
    constructor(context: Context) : this(context, null, null, RELOAD_RETRY_BASE_DELAY_MS)

    private val appContext = context.applicationContext
    private val pm: PackageManager? = runCatching { appContext.packageManager }.getOrNull()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val iconDispatcher = Dispatchers.IO.limitedParallelism(MAX_ICON_WORKERS)
    private val reloadLock = Any()
    private val pinnedLock = Any()
    private val reclaimLock = Any()
    private val pmIconLock = Any()
    private var reloadJob: Job? = null
    private var pmReclaimJob: Job? = null
    private var packageReceiverRegistered = false
    @Volatile private var closed = false
    @Volatile private var iconsEvicted = false
    @Volatile private var pinnedSet: Set<String> = emptySet()
    private val iconEpoch = AtomicInteger(0)

    internal enum class IconDecodeOutcome { CACHED, STALE_EPOCH, FAILED }
    private class CachedIcon(val bitmap: ImageBitmap, val byteSize: Int)

    private inner class SelfHealingIconFlow(
        private val pkg: String,
        val backing: MutableStateFlow<ImageBitmap?>
    ) : StateFlow<ImageBitmap?> by backing {
        override suspend fun collect(collector: FlowCollector<ImageBitmap?>): Nothing {
            if (!closed && backing.value == null) getIcon(pkg)?.let { backing.value = it }
            backing.collect(collector)
        }
    }

    private class BoundedIconCache(
        maxBytes: Int,
        private val onEvict: (String) -> Unit = {}
    ) {
        private val maxBytesLong = maxBytes.toLong().coerceAtLeast(0L)
        private val map = LinkedHashMap<String, CachedIcon>(32, 0.75f, true)
        private var totalBytes = 0L

        @Synchronized
        fun get(key: String): CachedIcon? = map[key]

        @Synchronized
        fun put(key: String, value: CachedIcon) {
            val size = value.byteSize.coerceAtLeast(1).toLong()
            if (size > maxBytesLong) {
                remove(key)
                return
            }
            val prev = map.put(key, value)
            if (prev != null) totalBytes = (totalBytes - prev.byteSize.coerceAtLeast(1).toLong()).coerceAtLeast(0L)
            totalBytes += size
            trimLocked()
        }

        @Synchronized
        fun remove(key: String): CachedIcon? {
            val prev = map.remove(key)
            if (prev != null) totalBytes = (totalBytes - prev.byteSize.coerceAtLeast(1).toLong()).coerceAtLeast(0L)
            return prev
        }

        @Synchronized
        fun evictAll() {
            map.clear()
            totalBytes = 0L
        }

        private fun trimLocked() {
            val it = map.entries.iterator()
            while (totalBytes > maxBytesLong && it.hasNext()) {
                val eldest = it.next()
                totalBytes = (totalBytes - eldest.value.byteSize.coerceAtLeast(1).toLong()).coerceAtLeast(0L)
                val evictedKey = eldest.key
                it.remove()
                onEvict(evictedKey)
            }
        }
    }

    private val iconCacheMaxBytes: Int = run {
        val am = runCatching { appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager }.getOrNull()
        resolveIconCacheBytes(isLowRam = am?.isLowRamDevice == true)
    }
    private val pinnedIconCache = ConcurrentHashMap<String, ImageBitmap>()
    private val iconSlotFlows = ConcurrentHashMap<String, SelfHealingIconFlow>()
    private val iconCache = BoundedIconCache(iconCacheMaxBytes) { evictedPkg ->
        val slot = iconSlotFlows[evictedPkg]
        if (slot != null && !pinnedIconCache.containsKey(evictedPkg) && slot.backing.subscriptionCount.value == 0) {
            slot.backing.value = null
        }
    }
    private val iconInFlight = ConcurrentHashMap<String, Int>()
    private val iconPendingQueue = ArrayDeque<String>(32)
    private val iconMissing = LinkedHashSet<String>()
    private val iconRevisionFlushScheduled = AtomicBoolean(false)

    private val _apps = MutableStateFlow<List<InstalledApp>>(emptyList())
    val apps: StateFlow<List<InstalledApp>> = _apps.asStateFlow()
    private val _loadedOnce = MutableStateFlow(false)
    val loadedOnce: StateFlow<Boolean> = _loadedOnce.asStateFlow()
    private val _iconRevision = MutableStateFlow(0L)
    val iconRevision: StateFlow<Long> = _iconRevision.asStateFlow()

    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (closed) return
            try {
                handlePackageBroadcast(
                    action = intent?.action,
                    pkg = intent?.data?.schemeSpecificPart,
                    replacing = intent?.getBooleanExtra(Intent.EXTRA_REPLACING, false) == true
                )
            } catch (_: Throwable) {
            }
        }
    }

    internal fun handlePackageBroadcast(action: String?, pkg: String?, replacing: Boolean) {
        if (closed) return
        // Skip transient ACTION_PACKAGE_REMOVED during in-place app updates (ACTION_PACKAGE_REPLACED follows)
        if (action == Intent.ACTION_PACKAGE_REMOVED && replacing) return
        val alwaysBumpIconRev = action == Intent.ACTION_PACKAGE_ADDED ||
            action == Intent.ACTION_PACKAGE_REPLACED ||
            action == Intent.ACTION_PACKAGE_CHANGED
        var shouldBump = alwaysBumpIconRev
        var shouldRehydrate = false
        if (!pkg.isNullOrEmpty()) {
            val removedAny = synchronized(pinnedLock) {
                if (closed) return@synchronized false
                iconEpoch.incrementAndGet()
                val removedPinned = pinnedIconCache.remove(pkg) != null
                val removedCached = iconCache.remove(pkg) != null
                val removedMissing = iconMissing.remove(pkg)
                val slot = iconSlotFlows[pkg]
                slot?.backing?.value = null
                if (alwaysBumpIconRev && (slot?.backing?.subscriptionCount?.value ?: 0) > 0) {
                    shouldRehydrate = true
                }
                removedPinned || removedCached || removedMissing
            }
            if (removedAny) shouldBump = true
        }
        if (shouldRehydrate && !closed && !pkg.isNullOrEmpty()) getIcon(pkg)
        if (shouldBump && !closed) bumpIconRevisionCoalesced()
        if (!closed) reloadApps()
    }

    fun registerPackageReceiver() {
        synchronized(reloadLock) {
            if (closed || packageReceiverRegistered) return
            val filter = IntentFilter().apply {
                for (action in PACKAGE_BROADCAST_ACTIONS) addAction(action)
                addDataScheme("package")
            }
            try {
                ContextCompat.registerReceiver(appContext, packageReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
                packageReceiverRegistered = true
            } catch (t: Throwable) {
                Log.w(TAG, "registerPackageReceiver failed: ${t.javaClass.simpleName}")
            }
        }
    }

    fun unregister() {
        synchronized(reloadLock) {
            if (!packageReceiverRegistered) return
            runCatching { appContext.unregisterReceiver(packageReceiver) }
            packageReceiverRegistered = false
        }
    }

    override fun close() {
        closed = true
        synchronized(reloadLock) { reloadJob?.cancel(); reloadJob = null }
        synchronized(reclaimLock) { pmReclaimJob?.cancel(); pmReclaimJob = null }
        unregister()
        scope.cancel()
        synchronized(pinnedLock) {
            iconEpoch.incrementAndGet()
            pinnedIconCache.clear(); iconCache.evictAll()
            iconSlotFlows.clear(); iconMissing.clear()
            iconInFlight.clear(); iconPendingQueue.clear()
        }
    }

    fun onForegroundResume() {
        if (closed) return
        if (iconsEvicted) {
            iconsEvicted = false
            _iconRevision.update { it + 1L }
        }
        val (missingPinned, activeEmptySlots) = synchronized(pinnedLock) {
            if (closed) emptyList<String>() to emptyList() else {
                val pinned = pinnedSet.filter { !pinnedIconCache.containsKey(it) && it !in iconMissing }
                val active = iconSlotFlows.entries.mapNotNull { (pkg, slot) ->
                    if (pkg !in pinnedSet && slot.backing.value == null &&
                        slot.backing.subscriptionCount.value > 0 && pkg !in iconMissing
                    ) pkg else null
                }
                pinned to active
            }
        }
        if (missingPinned.isNotEmpty() && !closed) warmPinnedIconsAsync(missingPinned)
        for (pkg in activeEmptySlots) {
            if (closed) break
            getIcon(pkg)?.let { iconSlotFlows[pkg]?.backing?.value = it }
        }
    }

    fun updatePinnedSet(packages: List<String>): Set<String> {
        val nextSet = LinkedHashSet<String>(minOf(packages.size, MAX_PINNED_ICONS))
        for (pkg in packages) {
            if (nextSet.size >= MAX_PINNED_ICONS) break
            if (pkg.isNotEmpty() && pkg.length <= MAX_PACKAGE_NAME_LEN) nextSet.add(pkg)
        }
        synchronized(pinnedLock) {
            if (closed) return emptySet()
            if (nextSet == pinnedSet) return nextSet
            pinnedSet = nextSet
            val removedPinned = pinnedIconCache.keys.filter { it !in nextSet }
            pinnedIconCache.keys.retainAll(nextSet)
            for (unpinned in removedPinned) {
                iconSlotFlows[unpinned]?.backing?.value = iconCache.get(unpinned)?.bitmap
            }
            for (pkg in nextSet) {
                if (!pinnedIconCache.containsKey(pkg)) {
                    iconCache.get(pkg)?.let {
                        pinnedIconCache[pkg] = it.bitmap
                        iconSlotFlows[pkg]?.backing?.value = it.bitmap
                    }
                }
            }
            iconEpoch.incrementAndGet()
        }
        return nextSet
    }

    /** Warms a small priority list (e.g. pinned apps) on IO immediately at startup. */
    fun preloadIcons(packages: List<String>) {
        if (closed) return
        val sanitized = updatePinnedSet(packages)
        if (closed || sanitized.isEmpty()) return
        warmPinnedIconsAsync(sanitized)
    }

    private fun warmPinnedIconsAsync(packages: Collection<String>) {
        scope.launch(iconDispatcher) {
            var loadedAny = false
            for (pkg in packages) {
                ensureActive()
                if (closed) break
                val startEpoch = synchronized(pinnedLock) {
                    if (closed || pinnedIconCache.containsKey(pkg) || pkg in iconMissing) return@synchronized -1
                    if (pkg in pinnedSet) {
                        val cached = iconCache.get(pkg)
                        if (cached != null) {
                            pinnedIconCache[pkg] = cached.bitmap
                            iconSlotFlows[pkg]?.backing?.value = cached.bitmap
                            return@synchronized -1
                        }
                    }
                    val epoch = iconEpoch.get()
                    if (acquireIconInFlightSlotLocked(pkg, epoch)) epoch else -1
                }
                if (startEpoch < 0) continue
                var outcome = IconDecodeOutcome.FAILED
                try {
                    outcome = decodeAndCacheIconSync(pkg, startEpoch)
                } finally {
                    synchronized(pinnedLock) { iconInFlight.remove(pkg, startEpoch) }
                    drainPendingIconQueue()
                }
                if (outcome == IconDecodeOutcome.CACHED || outcome == IconDecodeOutcome.STALE_EPOCH) {
                    loadedAny = true
                }
            }
            if (loadedAny && !closed) bumpIconRevisionCoalesced()
        }
    }

    /**
     * Per-package reactive icon slot avoiding global [iconRevision] recomposition fan-out across
     * unrelated App Drawer cards (PERF-002). Triggers lazy on-demand decode if not yet cached.
     */
    fun iconFlow(packageName: String): StateFlow<ImageBitmap?> {
        if (closed || packageName.isEmpty() || packageName.length > MAX_PACKAGE_NAME_LEN) {
            return EMPTY_ICON_FLOW
        }
        val flow = iconSlotFlows[packageName] ?: synchronized(pinnedLock) {
            if (closed) return EMPTY_ICON_FLOW
            iconSlotFlows[packageName] ?: run {
                if (iconSlotFlows.size >= MAX_ICON_SLOT_FLOWS) {
                    val evictKey = iconSlotFlows.entries.firstOrNull { (k, v) ->
                        k !in pinnedSet && v.backing.subscriptionCount.value == 0 && !iconInFlight.containsKey(k)
                    }?.key ?: iconSlotFlows.entries.firstOrNull { (k, v) ->
                        k !in pinnedSet && v.backing.subscriptionCount.value == 0
                    }?.key
                    if (evictKey != null) iconSlotFlows.remove(evictKey)
                }
                val initial = pinnedIconCache[packageName] ?: iconCache.get(packageName)?.bitmap
                SelfHealingIconFlow(packageName, MutableStateFlow(initial)).also { iconSlotFlows[packageName] = it }
            }
        }
        if (flow.backing.value == null) getIcon(packageName)?.let { flow.backing.value = it }
        return flow
    }

    /** Synchronous RAM lookup for a package icon; schedules lazy background decode on miss. */
    fun getIcon(packageName: String): ImageBitmap? {
        if (closed || packageName.isEmpty() || packageName.length > MAX_PACKAGE_NAME_LEN) return null
        pinnedIconCache[packageName]?.let { return it }
        iconCache.get(packageName)?.let { return it.bitmap }
        val startEpoch = synchronized(pinnedLock) {
            if (closed || packageName in iconMissing) return null
            val epoch = iconEpoch.get()
            if (acquireIconInFlightSlotLocked(packageName, epoch)) {
                epoch
            } else {
                if (!iconInFlight.containsKey(packageName)) enqueuePendingIconLocked(packageName)
                -1
            }
        }
        if (startEpoch >= 0) launchIconDecode(packageName, startEpoch)
        return null
    }

    private fun enqueuePendingIconLocked(packageName: String) {
        if (closed || packageName in iconPendingQueue) return
        if (iconPendingQueue.size >= MAX_ICON_PENDING_QUEUE) iconPendingQueue.removeFirst()
        iconPendingQueue.addLast(packageName)
    }

    private fun launchIconDecode(packageName: String, startEpoch: Int, staleRetry: Int = 0) {
        try {
            scope.launch(iconDispatcher) {
                var outcome = IconDecodeOutcome.FAILED
                var retryNext: Pair<String, Int>? = null
                try {
                    outcome = decodeAndCacheIconSync(packageName, startEpoch)
                } finally {
                    synchronized(pinnedLock) {
                        iconInFlight.remove(packageName, startEpoch)
                        val needsStaleRetry = outcome == IconDecodeOutcome.STALE_EPOCH &&
                            !closed && !iconsEvicted && staleRetry < MAX_STALE_RETRIES &&
                            !pinnedIconCache.containsKey(packageName) &&
                            iconCache.get(packageName) == null &&
                            packageName !in iconMissing &&
                            !iconInFlight.containsKey(packageName) &&
                            iconSlotFlows[packageName]?.backing?.value == null
                        if (needsStaleRetry) {
                            val nextEpoch = iconEpoch.get()
                            if (acquireIconInFlightSlotLocked(packageName, nextEpoch)) {
                                retryNext = packageName to nextEpoch
                            } else {
                                enqueuePendingIconLocked(packageName)
                            }
                        }
                    }
                    if ((outcome == IconDecodeOutcome.CACHED || outcome == IconDecodeOutcome.STALE_EPOCH) && !closed) {
                        bumpIconRevisionCoalesced()
                    }
                    retryNext?.let { (pkg, ep) -> if (!closed) launchIconDecode(pkg, ep, staleRetry + 1) }
                    drainPendingIconQueue()
                }
            }
        } catch (t: Throwable) {
            synchronized(pinnedLock) { iconInFlight.remove(packageName, startEpoch) }
            throw t
        }
    }

    private fun drainPendingIconQueue() {
        while (!closed) {
            val next = synchronized(pinnedLock) {
                if (closed) return
                var picked: Pair<String, Int>? = null
                while (iconPendingQueue.isNotEmpty() && iconInFlight.size < MAX_ICON_IN_FLIGHT) {
                    val pkg = iconPendingQueue.removeFirst()
                    if (pkg in iconMissing) continue
                    val cached = pinnedIconCache[pkg] ?: iconCache.get(pkg)?.bitmap
                    if (cached != null) {
                        iconSlotFlows[pkg]?.backing?.value = cached
                        continue
                    }
                    val epoch = iconEpoch.get()
                    if (acquireIconInFlightSlotLocked(pkg, epoch)) {
                        picked = pkg to epoch
                        break
                    }
                }
                picked
            } ?: return
            launchIconDecode(next.first, next.second)
        }
    }

    internal fun isPinnedIconCached(packageName: String): Boolean = pinnedIconCache.containsKey(packageName)
    internal fun isLruIconCached(packageName: String): Boolean = iconCache.get(packageName) != null
    internal fun pinnedSetSize(): Int = synchronized(pinnedLock) { pinnedSet.size }
    internal fun iconMissingCount(): Int = synchronized(pinnedLock) { iconMissing.size }

    private fun acquireIconInFlightSlotLocked(packageName: String, epoch: Int): Boolean {
        val existing = iconInFlight[packageName]
        if (existing != null) {
            if (existing >= epoch) return false
            iconInFlight[packageName] = epoch; return true
        }
        if (iconInFlight.size >= MAX_ICON_IN_FLIGHT) return false
        iconInFlight[packageName] = epoch; return true
    }

    private fun markIconMissingLocked(packageName: String, startEpoch: Int) {
        if (closed || iconEpoch.get() != startEpoch || packageName in iconMissing) return
        while (iconMissing.size >= MAX_ICON_MISSING_ENTRIES) {
            val it = iconMissing.iterator(); if (!it.hasNext()) break; it.next(); it.remove()
        }
        iconMissing.add(packageName)
    }

    private fun bumpIconRevisionCoalesced() {
        if (closed) return
        if (iconRevisionFlushScheduled.compareAndSet(false, true)) {
            scope.launch {
                try { delay(ICON_REVISION_COALESCE_MS) } finally { iconRevisionFlushScheduled.set(false) }
                if (!closed) _iconRevision.update { it + 1L }
            }
        }
    }

    internal fun decodeAndCacheIconSync(packageName: String, startEpoch: Int = iconEpoch.get()): IconDecodeOutcome {
        if (closed || packageName.isEmpty() || packageName.length > MAX_PACKAGE_NAME_LEN) return IconDecodeOutcome.FAILED
        val loaded = if (iconLoader != null) {
            try { iconLoader.invoke(packageName) ?: return IconDecodeOutcome.FAILED }
            catch (e: CancellationException) { throw e }
            catch (_: PackageManager.NameNotFoundException) {
                synchronized(pinnedLock) { markIconMissingLocked(packageName, startEpoch) }; return IconDecodeOutcome.FAILED
            } catch (_: Throwable) { return IconDecodeOutcome.FAILED }
        } else {
            val manager = pm ?: return IconDecodeOutcome.FAILED
            val drawable = try {
                // Serialize real PackageManager icon lookups so at most one foreign APK AssetManager maps at a time (PERF-003).
                synchronized(pmIconLock) { manager.getApplicationIcon(packageName) }
            } catch (e: CancellationException) { throw e }
            catch (_: PackageManager.NameNotFoundException) {
                synchronized(pinnedLock) { markIconMissingLocked(packageName, startEpoch) }; return IconDecodeOutcome.FAILED
            } catch (_: Throwable) { return IconDecodeOutcome.FAILED } // Do not permanently blacklist on transient Binder / OOM failure
            val bmp = drawableToBitmap(drawable, ICON_SIZE_PX) ?: return IconDecodeOutcome.FAILED
            val byteSize = runCatching { bmp.allocationByteCount }.getOrDefault(bmp.width * bmp.height * 4)
            LoadedIconResult(bmp.asImageBitmap(), byteSize)
        }
        if (iconLoader == null) schedulePmAssetReclaim()
        return synchronized(pinnedLock) {
            if (closed) return@synchronized IconDecodeOutcome.FAILED
            if (iconEpoch.get() != startEpoch) return@synchronized IconDecodeOutcome.STALE_EPOCH
            if (packageName in pinnedSet) pinnedIconCache[packageName] = loaded.bitmap
            else iconCache.put(packageName, CachedIcon(loaded.bitmap, loaded.byteSize))
            iconSlotFlows[packageName]?.backing?.value = loaded.bitmap
            iconMissing.remove(packageName)
            IconDecodeOutcome.CACHED
        }
    }

    private fun schedulePmAssetReclaim() {
        if (closed) return
        synchronized(reclaimLock) {
            if (closed) return
            pmReclaimJob?.cancel()
            pmReclaimJob = scope.launch(Dispatchers.IO) {
                delay(PM_ASSET_RECLAIM_DELAY_MS)
                if (!closed) runCatching { Runtime.getRuntime().gc() }
            }
        }
    }

    fun isPackageInstalledEnabled(packageName: String): Boolean {
        val manager = pm ?: return false
        return evaluatePackageInstalledEnabled(packageName) {
            val info = manager.getApplicationInfo(packageName, 0)
            info.enabled && manager.getLaunchIntentForPackage(packageName) != null
        }
    }

    internal fun evaluatePackageInstalledEnabled(packageName: String, probe: () -> Boolean): Boolean = try {
        probe()
    } catch (e: CancellationException) {
        throw e
    } catch (_: PackageManager.NameNotFoundException) {
        false
    } catch (e: Exception) {
        Log.w(TAG, "Transient PM check error for ${sanitizeAppLabel(packageName, "<pkg>")}: ${e.javaClass.simpleName}")
        true
    }

    fun reloadApps() {
        if (closed) return
        val jobToStart: Job
        synchronized(reloadLock) {
            if (closed) return
            reloadJob?.cancel()
            val job = scope.launch(start = CoroutineStart.LAZY) {
                val myJob = coroutineContext[Job]
                var rawEntries: List<AppCatalogEntryRaw>? = null
                var attempt = 0
                while (attempt <= MAX_RELOAD_RETRIES) {
                    ensureActive()
                    val stillCurrent = synchronized(reloadLock) { !closed && reloadJob === myJob }
                    if (!stillCurrent) return@launch
                    try {
                        rawEntries = if (appListLoader != null) {
                            appListLoader.invoke()
                        } else {
                            val manager = pm ?: return@launch
                            val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
                                addCategory(Intent.CATEGORY_LAUNCHER)
                            }
                            manager.queryIntentActivities(mainIntent, 0).mapNotNull { info ->
                                val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
                                AppCatalogEntryRaw(pkg) {
                                    info.nonLocalizedLabel
                                        ?: info.activityInfo?.nonLocalizedLabel
                                        ?: info.activityInfo?.applicationInfo?.nonLocalizedLabel
                                        ?: info.loadLabel(manager)
                                }
                            }
                        }
                        break
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to query launcher apps (attempt ${attempt + 1}): ${e.javaClass.simpleName}")
                        if (attempt >= MAX_RELOAD_RETRIES) return@launch
                        val backoffMs = reloadRetryDelayMs.coerceAtLeast(0L) shl attempt
                        attempt++
                        if (backoffMs > 0L) delay(backoffMs)
                    }
                }
                val entries = rawEntries ?: return@launch

                val selfPkg = runCatching { appContext.packageName }.getOrNull()
                val seen = HashSet<String>(entries.size)
                val list = ArrayList<InstalledApp>(entries.size)
                var queriedPmLabels = false
                for (entry in entries) {
                    ensureActive()
                    val pkg = entry.packageName
                    if (pkg.isEmpty() || pkg == selfPkg || !seen.add(pkg)) continue
                    val overrideLabel = QuickApp.friendlyLabelOverride(pkg)
                    val label = if (overrideLabel != null) {
                        overrideLabel
                    } else {
                        if (appListLoader == null) queriedPmLabels = true
                        val rawLabel = runCatching { entry.loadLabel()?.toString() }.getOrNull()
                        sanitizeAppLabel(rawLabel, pkg)
                    }
                    list.add(InstalledApp(pkg, label))
                }
                if (queriedPmLabels && !closed) schedulePmAssetReclaim()
                ensureActive()
                list.sortWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.label })
                var committed = false
                synchronized(reloadLock) {
                    if (!closed && reloadJob === myJob) {
                        _apps.value = list
                        _loadedOnce.value = true
                        committed = true
                    }
                }
                if (committed && !closed) {
                    val clearedMissing = synchronized(pinnedLock) {
                        if (closed) false else iconMissing.removeAll(seen)
                    }
                    if (clearedMissing && !closed) bumpIconRevisionCoalesced()
                }
            }
            reloadJob = job
            jobToStart = job
        }
        jobToStart.start()
    }

    private fun drawableToBitmap(drawable: Drawable, maxPx: Int): Bitmap? {
        return try {
            if (drawable is BitmapDrawable && drawable.bitmap != null) {
                val src = drawable.bitmap
                if (src.isRecycled || src.width <= 0 || src.height <= 0) return null
                val copiedHardware = src.config == Bitmap.Config.HARDWARE
                if (src.width <= maxPx && src.height <= maxPx) {
                    return if (copiedHardware) src.copy(Bitmap.Config.ARGB_8888, false) else src
                }
                val ratio = minOf(maxPx.toFloat() / src.width, maxPx.toFloat() / src.height)
                val targetW = (src.width * ratio).toInt().coerceAtLeast(1)
                val targetH = (src.height * ratio).toInt().coerceAtLeast(1)
                val scaleSource = if (copiedHardware) {
                    src.copy(Bitmap.Config.ARGB_8888, false) ?: return null
                } else {
                    src
                }
                var scaled: Bitmap? = null
                try {
                    scaled = Bitmap.createScaledBitmap(scaleSource, targetW, targetH, true)
                    return scaled
                } finally {
                    if (copiedHardware && scaled !== scaleSource && !scaleSource.isRecycled) {
                        scaleSource.recycle()
                    }
                }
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
            val manager = pm ?: return false
            val intent = manager.getLaunchIntentForPackage(packageName) ?: return false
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
        if (launchFirstAvailable(QuickApp.BLUETOOTH_AUDIO.candidates)) return true
        return try {
            val intent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_APP_MUSIC); addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appContext.startActivity(intent); true
        } catch (_: Exception) { false }
    }

    private fun launchSettings(): Boolean {
        if (launchFirstAvailable(QuickApp.SETTINGS.candidates)) return true
        return try {
            appContext.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true
        } catch (_: Exception) { false }
    }

    internal fun iconCacheMaxBytesForTest(): Int = iconCacheMaxBytes

    fun onTrimMemory() {
        synchronized(pinnedLock) {
            iconsEvicted = true
            iconEpoch.incrementAndGet()
            iconCache.evictAll()
            iconPendingQueue.clear()
            for ((pkg, slot) in iconSlotFlows) {
                if (pkg !in pinnedSet) slot.backing.value = null
            }
            iconMissing.clear()
        }
    }

    companion object {
        private const val TAG = "AppCatalogRepository"; private const val AOSP_BLUETOOTH_STUB_PACKAGE = "com.android.bluetooth"
        private const val MAX_ICON_WORKERS = 2; private const val ICON_SIZE_PX = 48
        private const val ICON_CACHE_BYTES_LOW_RAM = 1_048_576; private const val ICON_CACHE_BYTES = 2_621_440
        private const val PM_ASSET_RECLAIM_DELAY_MS = 350L; private const val MAX_ICON_SLOT_FLOWS = 128
        private const val MAX_ICON_PENDING_QUEUE = 128; private const val MAX_STALE_RETRIES = 2
        private const val ICON_REVISION_COALESCE_MS = 64L; private const val MAX_RELOAD_RETRIES = 3
        private const val RELOAD_RETRY_BASE_DELAY_MS = 1_500L
        private val EMPTY_ICON_FLOW: StateFlow<ImageBitmap?> = MutableStateFlow(null)

        internal fun resolveIconCacheBytes(isLowRam: Boolean): Int =
            if (isLowRam) ICON_CACHE_BYTES_LOW_RAM else ICON_CACHE_BYTES
        internal const val MAX_PINNED_ICONS = 32; internal const val MAX_ICON_MISSING_ENTRIES = 256
        internal const val MAX_ICON_IN_FLIGHT = 32; internal const val MAX_PACKAGE_NAME_LEN = 256
        internal const val MAX_APP_LABEL_LEN = DataTextSanitizer.MAX_APP_LABEL_LEN
        internal val PACKAGE_BROADCAST_ACTIONS = listOf(
            Intent.ACTION_PACKAGE_ADDED, Intent.ACTION_PACKAGE_REMOVED,
            Intent.ACTION_PACKAGE_REPLACED, Intent.ACTION_PACKAGE_CHANGED
        )

        internal fun sanitizeAppLabel(raw: String?, fallbackPkg: String): String {
            val cleaned = DataTextSanitizer.sanitizeDisplayText(raw, MAX_APP_LABEL_LEN, maxScanChars = 512)
            if (cleaned.isNotEmpty()) return cleaned
            return DataTextSanitizer.sanitizeDisplayText(fallbackPkg, MAX_APP_LABEL_LEN, maxScanChars = 512).ifEmpty { "App" }
        }

        internal fun resolveAndLaunchPackage(
            packageName: String, launchDirect: (String) -> Boolean, launchQuick: (QuickApp) -> Boolean
        ): QuickApp? {
            if (packageName == AOSP_BLUETOOTH_STUB_PACKAGE) return if (launchQuick(QuickApp.BLUETOOTH_AUDIO)) QuickApp.BLUETOOTH_AUDIO else null
            val quick = QuickApp.forPackage(packageName)
            if (launchDirect(packageName)) return quick
            return if (quick != null && launchQuick(quick)) quick else null
        }
    }
}
