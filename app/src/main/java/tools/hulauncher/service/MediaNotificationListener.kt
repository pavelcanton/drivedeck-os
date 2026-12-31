package tools.hulauncher.service

import android.app.Notification
import android.app.PendingIntent
import android.content.ComponentCallbacks2
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import android.util.LruCache
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.RemoteViews
import android.widget.TextView
import tools.hulauncher.automotive.PreferredAppBindings
import tools.hulauncher.domain.NavInstruction
import tools.hulauncher.domain.NavParseResult
import tools.hulauncher.domain.YandexNavParser
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Clean, leak-free NotificationListenerService powering:
 * - Active MediaSession metadata & transport controls (Yandex Music, BT AVRCP, Spotify)
 * - Turn-by-Turn maneuver HUD from Yandex Maps / Navigator / 2GIS / Google Maps
 */
class MediaNotificationListener : NotificationListenerService() {
    private var mediaSessionManager: MediaSessionManager? = null
    private val trackedControllers = mutableMapOf<MediaController, MediaController.Callback>()
    private var trackedControllerSnapshot: List<MediaController> = emptyList()
    @Volatile private var activeNavKey: String? = null
    @Volatile private var activeNavPkg: String? = null
    private var activeFallbackMediaKey: String? = null
    private var activeFallbackMediaPkg: String? = null
    @Volatile private var listenerConnected = false
    private val artCacheLock = Any()
    private var cachedArtCacheKey: String? = null
    private var cachedScaledArt: Bitmap? = null
    private val navIconCache = LruCache<String, Bitmap>(MAX_NAV_ICON_CACHE)
    private val pkgContextCache = PackageContextCache<Context>(MAX_PKG_CONTEXT_CACHE)
    private val pkgUpdateTimeCache = PackageUpdateTimeCache(MAX_PKG_UPDATE_TIME_CACHE)
    private val lastRemoteViewsInflateByPkg = HashMap<String, Long>(4)
    private val publishGate = MediaPublishDedupeGate<MediaController>()
    private val navBitmapGen = AtomicInteger(0)
    private val remoteViewsNavCoord = PendingRemoteViewsNavCoordinator()
    private val artworkGen = AtomicInteger(0)
    private val iconScaleWorker = LatestWinsSerialExecutor("LacettiNotifIcon")
    private val remoteViewsWorker = LatestWinsSerialExecutor("LacettiNotifRv", useAndroidLooper = true)
    private val artworkWorker = LatestWinsSerialExecutor("LacettiMediaArt")
    private val mainHandler = Handler(Looper.getMainLooper())

    private val sessionsChangedListener =
        MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            if (!listenerConnected) return@OnActiveSessionsChangedListener
            rebindControllers(controllers.orEmpty())
        }

    private fun clearActiveFallback(hub: NavMediaHub?) {
        val pkg = activeFallbackMediaPkg
        activeFallbackMediaKey = null
        activeFallbackMediaPkg = null
        if (pkg != null) {
            hub?.onFallbackNotificationRemoved(pkg)
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        listenerConnected = true
        cleanupControllers()
        val hub = ServiceHost.from(this)?.navMediaHub ?: return
        clearActiveFallback(hub)
        hub.setListenerConnected(true)
        hub.setMediaResyncCallback {
            mainHandler.post { if (listenerConnected) publishBestController(trackedControllerSnapshot) }
        }

        try {
            val msm = getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
            mediaSessionManager = msm
            val component = ComponentName(this, MediaNotificationListener::class.java)
            msm?.addOnActiveSessionsChangedListener(sessionsChangedListener, component)
            val current = msm?.getActiveSessions(component).orEmpty()
            rebindControllers(current)
        } catch (e: Exception) {
            Log.w(TAG, "MediaSessionManager bind error: ${e.javaClass.simpleName}")
        }

        // Reset stale navigation banner before rescanning active notifications individually
        remoteViewsNavCoord.cancelAll()
        activeNavKey = null
        activeNavPkg = null
        hub.updateNav(null, null, null)
        runCatching { activeNotifications }
            .getOrNull()
            ?.forEach { sbn -> runCatching { processPostedNotification(sbn) } }
    }

    private fun evictMemoryCaches() {
        navBitmapGen.incrementAndGet()
        remoteViewsNavCoord.cancelAll()
        artworkGen.incrementAndGet()
        iconScaleWorker.clearPending()
        remoteViewsWorker.clearPending()
        artworkWorker.clearPending()
        synchronized(artCacheLock) {
            cachedArtCacheKey = null
            cachedScaledArt = null
        }
        navIconCache.evictAll()
        pkgContextCache.clear()
        pkgUpdateTimeCache.clear()
        synchronized(lastRemoteViewsInflateByPkg) { lastRemoteViewsInflateByPkg.clear() }
        publishGate.clear()
    }

    private fun resetLocalCaches() {
        activeNavKey = null
        activeNavPkg = null
        evictMemoryCaches()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (shouldEvictCachesOnTrimMemory(level)) evictMemoryCaches()
    }

    override fun onLowMemory() {
        super.onLowMemory()
        evictMemoryCaches()
    }

    private fun disconnectHub() {
        val hub = ServiceHost.from(this)?.navMediaHub
        hub?.setMediaResyncCallback(null)
        clearActiveFallback(hub)
        hub?.apply {
            updateNav(null, null, null)
            setListenerConnected(false)
        }
    }

    override fun onListenerDisconnected() {
        listenerConnected = false
        cleanupControllers()
        resetLocalCaches()
        disconnectHub()
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        listenerConnected = false
        cleanupControllers()
        resetLocalCaches()
        iconScaleWorker.shutdown()
        remoteViewsWorker.shutdown()
        artworkWorker.shutdown()
        runCatching { disconnectHub() }
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (!listenerConnected || sbn == null) return
        try {
            processPostedNotification(sbn)
        } catch (_: Throwable) {
            // Guard against malformed / BadParcelableException notifications
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (!listenerConnected || sbn == null) return
        try {
            // CONCURRENCY-007: Cancel any in-flight async RemoteViews nav parse for the removed key
            if (remoteViewsNavCoord.cancelIfKeyMatches(sbn.key)) {
                remoteViewsWorker.clearPending()
            }
            // Only clear Turn-by-Turn HUD when the exact tracked active navigation notification is removed
            if (YandexNavParser.shouldClearOnNotificationRemoved(activeNavKey, sbn.key)) {
                navBitmapGen.incrementAndGet()
                activeNavKey = null
                activeNavPkg = null
                ServiceHost.from(this)?.navMediaHub?.updateNav(null, null, null)
            }
            if (shouldClearFallbackNotification(activeFallbackMediaKey, sbn.key)) {
                val pkg = activeFallbackMediaPkg ?: sbn.packageName
                activeFallbackMediaKey = null
                activeFallbackMediaPkg = null
                if (pkg != null) {
                    ServiceHost.from(this)?.navMediaHub?.onFallbackNotificationRemoved(pkg)
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun processPostedNotification(sbn: StatusBarNotification) {
        val pkg = sbn.packageName ?: return
        // Fast package pre-filter BEFORE unparceling notification extras Bundle
        val isNavPkg = pkg in YandexNavParser.NAV_PACKAGES
        val isMusicPkg = isFallbackAudioPackage(pkg)
        if (!isNavPkg && !isMusicPkg) return

        val hub = ServiceHost.from(this)?.navMediaHub ?: return
        val notif = sbn.notification ?: return
        val extras = notif.extras ?: return
        val title = boundNotifCharSequence(extras.getCharSequence(Notification.EXTRA_TITLE))
        val text = boundNotifCharSequence(extras.getCharSequence(Notification.EXTRA_TEXT))
        val subText = boundNotifCharSequence(extras.getCharSequence(Notification.EXTRA_SUB_TEXT))
        if (isNavPkg) {
            handleNavNotification(sbn, notif, extras, pkg, title, text, subText, hub)
        } else {
            handleMusicFallbackNotification(sbn, notif, extras, pkg, title, text, hub)
        }
    }

    private fun handleNavNotification(
        sbn: StatusBarNotification, notif: Notification, extras: Bundle,
        pkg: String, title: String?, text: String?, subText: String?, hub: NavMediaHub
    ) {
        val extraLines = collectNavExtraLines(extras)
        val parsed = YandexNavParser.parse(pkg, title, text, subText, extraLines)
        if (parsed is NavParseResult.Ignored && sbn.isOngoing && hasRemoteViewsCandidate(notif)) {
            dispatchRemoteViewsNavParseAsync(sbn, notif, pkg, title, text, subText, extraLines, hub)
            return
        }
        if (parsed !is NavParseResult.Ignored) {
            remoteViewsNavCoord.cancelAll()
            remoteViewsWorker.clearPending()
        }
        applyParsedNavResult(sbn, notif, pkg, parsed, hub)
    }

    @Suppress("DEPRECATION")
    private fun hasRemoteViewsCandidate(notif: Notification): Boolean =
        notif.bigContentView != null || notif.contentView != null

    private fun dispatchRemoteViewsNavParseAsync(
        sbn: StatusBarNotification, notif: Notification, pkg: String,
        title: String?, text: String?, subText: String?, extraLines: List<String>, hub: NavMediaHub
    ) {
        val key = sbn.key
        val rvGen = remoteViewsNavCoord.beginParse(key)
        remoteViewsWorker.submitLatest {
            if (!listenerConnected || !remoteViewsNavCoord.isStillValid(rvGen, key)) return@submitLatest
            val rvLines = extractRemoteViewsTextFallback(notif, pkg)
            if (rvLines.isEmpty() || !listenerConnected || !remoteViewsNavCoord.isStillValid(rvGen, key)) {
                remoteViewsNavCoord.clearIfCurrent(rvGen, key)
                return@submitLatest
            }
            val merged = if (extraLines.isEmpty()) rvLines else (extraLines + rvLines)
            val parsed = YandexNavParser.parse(pkg, title ?: rvLines.firstOrNull(), text ?: rvLines.getOrNull(1), subText, merged)
            if (parsed !is NavParseResult.Ignored) {
                mainHandler.post {
                    if (listenerConnected && remoteViewsNavCoord.tryCommit(rvGen, key)) {
                        applyParsedNavResult(sbn, notif, pkg, parsed, hub)
                    }
                }
            } else {
                remoteViewsNavCoord.clearIfCurrent(rvGen, key)
            }
        }
    }

    private fun applyParsedNavResult(
        sbn: StatusBarNotification, notif: Notification, pkg: String, parsed: NavParseResult, hub: NavMediaHub
    ) {
        when (parsed) {
            is NavParseResult.Maneuver -> {
                val gen = navBitmapGen.incrementAndGet()
                val prevKey = activeNavKey
                val prevInstr = hub.nav.value
                activeNavKey = sbn.key
                activeNavPkg = pkg
                val safeIntent = notif.contentIntent?.takeIf { runCatching { it.creatorPackage == pkg }.getOrDefault(false) }
                val cachedResBmp = findCachedNavResourceBitmap(notif, pkg)
                val preserveBmp = cachedResBmp == null && shouldPreserveNavBitmapOnTick(prevKey, sbn.key, prevInstr, parsed.instruction)
                val epoch = if (preserveBmp) {
                    hub.updateNavPreservingBitmapWithEpoch(parsed.instruction, safeIntent)
                } else {
                    hub.updateNavWithEpoch(parsed.instruction, cachedResBmp, safeIntent)
                }
                if (cachedResBmp == null) dispatchNavIconDecodeAsync(notif, pkg, sbn.key, gen, epoch, safeIntent, hub, preserveBmp)
            }
            NavParseResult.RouteFinished -> if (shouldClearNavOnRouteFinished(activeNavPkg, pkg)) {
                navBitmapGen.incrementAndGet()
                activeNavKey = null
                activeNavPkg = null
                hub.updateNav(null, null, null)
            }
            NavParseResult.Ignored -> Unit
        }
    }

    private fun handleMusicFallbackNotification(
        sbn: StatusBarNotification, notif: Notification, extras: Bundle,
        pkg: String, title: String?, text: String?, hub: NavMediaHub
    ) {
        val hasMediaSessionExtra = extras.containsKey(Notification.EXTRA_MEDIA_SESSION)
        if (!isFallbackMediaNotification(sbn.isOngoing, notif.category, hasMediaSessionExtra) || title.isNullOrBlank()) return
        val actionTitles = notif.actions?.take(MAX_NOTIF_ACTIONS)?.map { boundNotifCharSequence(it?.title, 64) }.orEmpty()
        val inferredPlaying = inferFallbackIsPlaying(actionTitles, hasMediaSessionExtra)
        val accepted = hub.onFallbackNotificationPostedAccepted(
            sourcePackage = pkg, title = title, artist = text,
            hasViableController = publishGate.lastController != null, isPlaying = inferredPlaying
        )
        if (accepted) {
            activeFallbackMediaKey = sbn.key
            activeFallbackMediaPkg = pkg
        }
    }

    private fun collectNavExtraLines(extras: Bundle): List<String> {
        val out = ArrayList<String>(6)
        fun addBounded(raw: CharSequence?) {
            if (raw == null || out.size >= MAX_NAV_EXTRA_LINES) return
            val s = boundNotifCharSequence(raw)?.trim() ?: return
            if (s.isNotEmpty() && s !in out) out.add(s)
        }
        addBounded(extras.getCharSequence(Notification.EXTRA_BIG_TEXT))
        extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.take(MAX_NAV_TEXT_LINE_SCAN)?.forEach { addBounded(it) }
        addBounded(extras.getCharSequence(Notification.EXTRA_INFO_TEXT))
        addBounded(extras.getCharSequence(Notification.EXTRA_SUMMARY_TEXT))
        return out
    }

    private fun readPackageUpdateTime(pkg: String): Long =
        pkgUpdateTimeCache.getOrLoad(pkg) {
            runCatching { packageManager.getPackageInfo(pkg, 0).lastUpdateTime }.getOrDefault(-1L)
        }

    private fun evictPackageCaches(pkg: String) {
        pkgContextCache.evict(pkg)
        pkgUpdateTimeCache.evict(pkg)
    }

    private fun getOrCreatePackageContext(pkg: String): Context? =
        pkgContextCache.getOrCreate(pkg, readPackageUpdateTime(pkg)) {
            runCatching { createPackageContext(pkg, 0) }.getOrNull()
        }

    @Suppress("DEPRECATION")
    private fun extractRemoteViewsTextFallback(notif: Notification, pkg: String): List<String> {
        val primaryRv = notif.bigContentView
        val secondaryRv = notif.contentView
        if (primaryRv == null && secondaryRv == null) return emptyList()
        val nowMono = SystemClock.elapsedRealtime()
        val throttled = synchronized(lastRemoteViewsInflateByPkg) {
            val lastAt = lastRemoteViewsInflateByPkg[pkg]
            if (lastAt != null && (nowMono - lastAt) in 0L until REMOTE_VIEWS_THROTTLE_MS) true
            else { lastRemoteViewsInflateByPkg[pkg] = nowMono; false }
        }
        if (throttled) return emptyList()
        val remoteCtx = getOrCreatePackageContext(pkg) ?: return emptyList()
        val bigLines = inflateRemoteViewsLines(primaryRv, remoteCtx, pkg)
        if (bigLines.isNotEmpty()) return bigLines
        return if (secondaryRv != null && secondaryRv !== primaryRv) {
            inflateRemoteViewsLines(secondaryRv, remoteCtx, pkg)
        } else emptyList()
    }

    private fun inflateRemoteViewsLines(rv: RemoteViews?, remoteCtx: Context, pkg: String): List<String> {
        if (rv == null || !isAllowedRemoteViewsPackage(runCatching { rv.`package` }.getOrNull(), pkg)) {
            return emptyList()
        }
        return runCatching {
            val root = rv.apply(remoteCtx, FrameLayout(remoteCtx)) ?: return@runCatching emptyList()
            val collected = ArrayList<String>(MAX_NAV_EXTRA_LINES)
            collectTextViewsBounded(root, depth = 0, visited = intArrayOf(0), out = collected)
            collected
        }.onFailure { evictPackageCaches(pkg) }.getOrDefault(emptyList())
    }

    private fun collectTextViewsBounded(
        view: View,
        depth: Int,
        visited: IntArray,
        out: MutableList<String>
    ) {
        if (depth > MAX_RV_DEPTH || visited[0] >= MAX_RV_NODES || out.size >= MAX_NAV_EXTRA_LINES) return
        visited[0]++
        if (view is TextView) {
            val txt = boundNotifCharSequence(view.text)?.trim()
            if (!txt.isNullOrEmpty() && txt !in out) out.add(txt)
        }
        if (view is ViewGroup && depth < MAX_RV_DEPTH) {
            val count = view.childCount
            for (i in 0 until count) {
                if (visited[0] >= MAX_RV_NODES || out.size >= MAX_NAV_EXTRA_LINES) break
                val child = view.getChildAt(i) ?: continue
                collectTextViewsBounded(child, depth + 1, visited, out)
            }
        }
    }

    private fun findCachedNavResourceBitmap(notif: Notification, pkg: String): Bitmap? {
        if (!canSafelyLoadIcon(Build.VERSION.SDK_INT)) return null
        val icon = notif.getLargeIcon() ?: return null
        val resKey = resolveNavResourceCacheKey(icon, pkg, allowPmIpc = false) ?: return null
        return navIconCache.get(resKey)?.takeIf { !it.isRecycled }
    }

    private fun resolveNavResourceCacheKey(icon: Icon, pkg: String, allowPmIpc: Boolean): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        val iconType = runCatching { icon.type }.getOrNull() ?: return null
        if (iconType != Icon.TYPE_RESOURCE) return null
        val resPkg = runCatching { icon.resPackage }.getOrNull()
        if (!isSafeNavIcon(iconType, resPkg, pkg)) return null
        val resId = runCatching { icon.resId }.getOrDefault(0)
        val effectivePkg = resPkg.orEmpty().ifEmpty { pkg }
        val updTime = if (allowPmIpc) readPackageUpdateTime(effectivePkg) else (pkgUpdateTimeCache.getIfCached(effectivePkg) ?: return null)
        return buildNavResourceCacheKey(resPkg, pkg, resId, updTime)
    }

    private fun dispatchNavIconDecodeAsync(
        notif: Notification, pkg: String, sbnKey: String?, gen: Int, epoch: Long,
        contentIntent: PendingIntent?, hub: NavMediaHub, hadPreservedBitmap: Boolean
    ) {
        iconScaleWorker.submitLatest {
            if (!listenerConnected || navBitmapGen.get() != gen) return@submitLatest
            val bmp = extractNavManeuverBitmap(notif, pkg, gen)
            if (bmp == null && !hadPreservedBitmap) return@submitLatest
            if (listenerConnected && navBitmapGen.get() == gen && activeNavKey == sbnKey) {
                hub.updateNavExtras(epoch, bmp, contentIntent)
            }
        }
    }

    private fun extractNavManeuverBitmap(notif: Notification, pkg: String, gen: Int): Bitmap? =
        resolveNavBitmapForSdk(
            sdkInt = Build.VERSION.SDK_INT,
            legacyBitmapProvider = { extractPrePieLargeIconBitmap(notif) },
            pieIconProvider = { extractPieSafeIconBitmap(notif, pkg, gen) }
        )

    @Suppress("DEPRECATION")
    private fun extractPrePieLargeIconBitmap(notif: Notification): Bitmap? {
        // API 26-27: Icon.getType() is unavailable, so NEVER call Icon.loadDrawable() (blocks TYPE_URI bypass).
        val legacyBmp = runCatching { notif.extras?.getParcelable<Bitmap>(Notification.EXTRA_LARGE_ICON) }.getOrNull()
        return legacyBmp?.let { downscaleNavBitmap(it, MAX_NAV_ICON_PX) }
    }

    private fun extractPieSafeIconBitmap(notif: Notification, pkg: String, gen: Int): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        val icon = notif.getLargeIcon() ?: return null
        val iconType = runCatching { icon.type }.getOrNull() ?: return null
        val resPkg = if (iconType == Icon.TYPE_RESOURCE) runCatching { icon.resPackage }.getOrNull() else null
        if (!isSafeNavIcon(iconType, resPkg, pkg)) return null
        val resCacheKey = resolveNavResourceCacheKey(icon, pkg, allowPmIpc = true)
        resCacheKey?.let { navIconCache.get(it)?.takeIf { bmp -> !bmp.isRecycled }?.let { cached -> return cached } }
        return runCatching {
            val iconCtx = getOrCreatePackageContext(pkg) ?: this
            val drawable = icon.loadDrawable(iconCtx)
            if (drawable == null) {
                evictPackageCaches(pkg)
                return@runCatching null
            }
            val result = renderDrawableToNavBitmap(drawable)
            if (resCacheKey != null && result != null && listenerConnected && navBitmapGen.get() == gen) {
                navIconCache.put(resCacheKey, result)
            }
            result
        }.onFailure { evictPackageCaches(pkg) }.getOrNull()
    }

    private fun renderDrawableToNavBitmap(drawable: android.graphics.drawable.Drawable): Bitmap? {
        if (drawable is BitmapDrawable) {
            return drawable.bitmap?.let { downscaleNavBitmap(it, MAX_NAV_ICON_PX) }
        }
        var out: Bitmap? = null
        return try {
            val bmp = Bitmap.createBitmap(MAX_NAV_ICON_PX, MAX_NAV_ICON_PX, Bitmap.Config.ARGB_8888)
            out = bmp
            drawable.setBounds(0, 0, MAX_NAV_ICON_PX, MAX_NAV_ICON_PX)
            drawable.draw(Canvas(bmp))
            bmp
        } catch (t: Throwable) {
            out?.recycle()
            throw t
        }
    }

    private fun downscaleNavBitmap(src: Bitmap, maxDim: Int): Bitmap? = downscaleNavIconBitmap(src, maxDim)

    private fun rebindControllers(controllers: List<MediaController>) {
        val hadPublished = publishGate.lastController != null
        clearTrackedCallbacksOnly()
        trackedControllerSnapshot = emptyList()
        publishGate.clear()
        for (controller in controllers) {
            if (controller in trackedControllers) continue
            val cb = createControllerCallback(controller)
            runCatching {
                controller.registerCallback(cb)
                trackedControllers[controller] = cb
            }
        }
        trackedControllerSnapshot = trackedControllers.keys.toList()
        publishBestController(trackedControllerSnapshot, hadPublishedHint = hadPublished)
    }

    private fun createControllerCallback(controller: MediaController): MediaController.Callback =
        object : MediaController.Callback() {
            override fun onPlaybackStateChanged(state: PlaybackState?) {
                if (!listenerConnected || trackedControllers[controller] !== this) return
                val takeoverGen = ServiceHost.from(this@MediaNotificationListener)?.navMediaHub?.currentTakeoverGeneration() ?: -1
                val pos = state?.position ?: Long.MIN_VALUE
                val upd = state?.lastPositionUpdateTime ?: Long.MIN_VALUE
                val spd = state?.playbackSpeed ?: Float.NaN
                if (publishGate.shouldSkip(controller, state?.state, takeoverGen, pos, upd, spd)) return
                publishBestController(trackedControllerSnapshot)
            }

            override fun onMetadataChanged(metadata: MediaMetadata?) {
                if (!listenerConnected || trackedControllers[controller] !== this) return
                if (controller === publishGate.lastController) {
                    artworkGen.incrementAndGet()
                    synchronized(artCacheLock) { cachedArtCacheKey = null }
                }
                publishBestController(trackedControllerSnapshot)
            }

            override fun onSessionDestroyed() {
                if (!listenerConnected || trackedControllers[controller] !== this) return
                trackedControllers.remove(controller)?.let { runCatching { controller.unregisterCallback(it) } }
                trackedControllerSnapshot = trackedControllers.keys.toList()
                artworkGen.incrementAndGet()
                synchronized(artCacheLock) { cachedArtCacheKey = null }
                val wasPublished = publishGate.clearIfMatches(controller)
                publishBestController(trackedControllerSnapshot, hadPublishedHint = wasPublished)
            }
        }

    private fun clearPublishedSession(hub: NavMediaHub, hadPublishedHint: Boolean) {
        val hadPublished = hadPublishedHint || publishGate.lastController != null
        artworkGen.incrementAndGet()
        artworkWorker.clearPending()
        synchronized(artCacheLock) { cachedArtCacheKey = null; cachedScaledArt = null }
        publishGate.clear()
        if (shouldClearMediaSessionOnEmpty(hadPublished, activeFallbackMediaKey != null, hub.hasActiveLegacyMedia())) {
            hub.updateMediaSession(null, null, null, null, false, null)
        }
    }

    private fun buildArtKey(pkg: String?, meta: MediaMetadata?, title: String?, artist: String?): String {
        val mediaId = runCatching { meta?.getString(MediaMetadata.METADATA_KEY_MEDIA_ID) }.getOrNull().orEmpty().take(128)
        return "$pkg|$mediaId|${title.orEmpty()}|${artist.orEmpty()}"
    }

    private fun dispatchArtworkScaleAsync(
        artKey: String, meta: MediaMetadata?, expectedTakeoverGen: Int,
        expectedPkg: String, expectedTitle: String?, hub: NavMediaHub
    ) {
        val gen = artworkGen.incrementAndGet()
        artworkWorker.submitLatest {
            if (!listenerConnected || artworkGen.get() != gen) return@submitLatest
            val rawArt = runCatching {
                meta?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART) ?: meta?.getBitmap(MediaMetadata.METADATA_KEY_ART)
            }.getOrNull()
            val scaled = rawArt?.let { downscaleArtwork(it, MAX_ART_PX) }
            if (!listenerConnected || artworkGen.get() != gen) return@submitLatest
            synchronized(artCacheLock) { cachedArtCacheKey = artKey; cachedScaledArt = scaled }
            hub.updateMediaArtworkIfCurrent(expectedTakeoverGen, expectedPkg, expectedTitle, scaled)
        }
    }

    private fun publishBestController(controllers: List<MediaController>, hadPublishedHint: Boolean = false) {
        val hub = ServiceHost.from(this)?.navMediaHub ?: return
        if (controllers.isEmpty()) { clearPublishedSession(hub, hadPublishedHint); return }
        runCatching {
            val pbByCtrl = HashMap<MediaController, PlaybackState?>(controllers.size)
            val metaByCtrl = HashMap<MediaController, MediaMetadata?>(2)
            val winner = selectBestControllerLazy(
                controllers = controllers,
                readPkg = { c -> runCatching { c.packageName }.getOrNull() },
                readStateCode = { c -> pbByCtrl.getOrPut(c) { runCatching { c.playbackState }.getOrNull() }?.state },
                readHasMeta = { c ->
                    val pkg = runCatching { c.packageName }.getOrNull()
                    val m = metaByCtrl.getOrPut(c) { runCatching { c.metadata }.getOrNull() }
                    if (pkg == AvrcpMediaParser.AOSP_BT_PACKAGE) extractTitle(m) != null || extractArtist(m) != null else m != null
                },
                lastPublishedController = publishGate.lastController,
                hubActiveSourceIsBt = hub.media.value.let { it.hasActiveSession && it.isBluetoothSource }
            ) ?: run { clearPublishedSession(hub, hadPublishedHint); return }
            val pkg = runCatching { winner.packageName }.getOrNull()
            val pb = pbByCtrl[winner] ?: runCatching { winner.playbackState }.getOrNull()
            val meta = if (winner in metaByCtrl) metaByCtrl[winner] else runCatching { winner.metadata }.getOrNull()
            val title = extractTitle(meta)
            val artist = extractArtist(meta)
            val stateCode = pb?.state
            val isPlaying = stateCode == PlaybackState.STATE_PLAYING || stateCode == PlaybackState.STATE_BUFFERING
            val artKey = buildArtKey(pkg, meta, title, artist)
            val (artCacheHit, cachedArt) = synchronized(artCacheLock) {
                val hit = artKey == cachedArtCacheKey && (cachedScaledArt == null || cachedScaledArt?.isRecycled == false)
                hit to if (hit) cachedScaledArt else null
            }
            val accepted = hub.updateMediaSession(
                controller = winner, title = title, artist = artist,
                sourcePackage = pkg, isPlaying = isPlaying, artwork = cachedArt
            )
            val postTakeoverGen = hub.currentTakeoverGeneration()
            publishGate.onPublishResult(
                winner, stateCode, postTakeoverGen, accepted,
                pb?.position ?: Long.MIN_VALUE, pb?.lastPositionUpdateTime ?: Long.MIN_VALUE, pb?.playbackSpeed ?: Float.NaN
            )
            if (accepted) {
                activeFallbackMediaKey = null
                activeFallbackMediaPkg = null
                val durMs = runCatching { meta?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L }.getOrDefault(0L)
                val anchor = resolvePlaybackProgressAnchor(
                    pb?.position ?: PlaybackState.PLAYBACK_POSITION_UNKNOWN,
                    pb?.lastPositionUpdateTime ?: 0L,
                    SystemClock.elapsedRealtime(),
                    pb?.playbackSpeed ?: 1f
                )
                hub.updateMediaPlaybackProgress(
                    anchor.positionMs, durMs, anchor.anchorMonoMs, anchor.playbackSpeed, postTakeoverGen, pkg.orEmpty()
                )
                if (!artCacheHit && meta != null) {
                    dispatchArtworkScaleAsync(artKey, meta, postTakeoverGen, pkg.orEmpty(), title ?: hub.media.value.title, hub)
                }
            }
        }
    }

    private fun downscaleArtwork(src: Bitmap, maxDim: Int): Bitmap? = downscaleRoundedArtworkBitmap(src, maxDim)

    private fun clearTrackedCallbacksOnly() {
        for ((controller, cb) in trackedControllers) {
            runCatching { controller.unregisterCallback(cb) }
        }
        trackedControllers.clear()
    }

    private fun cleanupControllers() {
        clearTrackedCallbacksOnly()
        trackedControllerSnapshot = emptyList()
        runCatching {
            mediaSessionManager?.removeOnActiveSessionsChangedListener(sessionsChangedListener)
        }
        mediaSessionManager = null
    }

    companion object {
        private const val TAG = "MediaNotifListener"
        private const val MAX_ART_PX = 96
        private const val MAX_NAV_ICON_PX = 48
        private const val MAX_NOTIF_TEXT_LEN = 512
        private const val MAX_NAV_EXTRA_LINES = 8
        private const val MAX_NAV_TEXT_LINE_SCAN = 16
        private const val MAX_NOTIF_ACTIONS = 8
        private const val MAX_RV_DEPTH = 8
        private const val MAX_RV_NODES = 32
        private const val REMOTE_VIEWS_THROTTLE_MS = 500L
        private const val MAX_NAV_ICON_CACHE = 8
        private const val MAX_PKG_CONTEXT_CACHE = 8
        private const val MAX_PKG_UPDATE_TIME_CACHE = 16

        internal const val ICON_TYPE_BITMAP = 1
        internal const val ICON_TYPE_RESOURCE = 2
        internal const val ICON_TYPE_DATA = 3
        internal const val ICON_TYPE_URI = 4
        internal const val ICON_TYPE_ADAPTIVE_BITMAP = 5
        internal const val ICON_TYPE_URI_ADAPTIVE_BITMAP = 6

        internal fun canSafelyLoadIcon(sdkInt: Int): Boolean = sdkInt >= Build.VERSION_CODES.P

        internal fun <B> resolveNavBitmapForSdk(sdkInt: Int, legacyBitmapProvider: () -> B?, pieIconProvider: () -> B?): B? =
            if (canSafelyLoadIcon(sdkInt)) pieIconProvider() else legacyBitmapProvider()

        internal fun isSafeNavIcon(iconType: Int, resPackage: String?, expectedPkg: String): Boolean = when (iconType) {
            ICON_TYPE_BITMAP, ICON_TYPE_DATA, ICON_TYPE_ADAPTIVE_BITMAP -> true
            ICON_TYPE_RESOURCE -> resPackage.isNullOrEmpty() || resPackage == expectedPkg || resPackage == "android"
            else -> false
        }

        internal fun isAllowedRemoteViewsPackage(rvPackage: String?, expectedPkg: String): Boolean =
            rvPackage == expectedPkg || rvPackage == "android"

        internal fun boundNotifCharSequence(raw: CharSequence?, maxLen: Int = MAX_NOTIF_TEXT_LEN): String? {
            if (raw == null || maxLen <= 0 || raw.isEmpty()) return null
            return runCatching {
                var end = minOf(raw.length, maxLen)
                while (end > 0 && Character.isHighSurrogate(raw[end - 1])) end--
                if (end <= 0) null else raw.subSequence(0, end).toString()
            }.getOrNull()
        }

        internal fun shouldClearNavOnRouteFinished(activeNavPkg: String?, incomingPkg: String?): Boolean =
            activeNavPkg == null || activeNavPkg == incomingPkg

        internal fun shouldClearMediaSessionOnEmpty(
            hadPublishedController: Boolean,
            hasActiveFallback: Boolean,
            hasActiveLegacyMedia: Boolean = false
        ): Boolean = hadPublishedController || (!hasActiveFallback && !hasActiveLegacyMedia)

        private fun extractTitle(meta: MediaMetadata?): String? = meta?.let {
            AvrcpMediaParser.firstMeaningfulText(
                it.getString(MediaMetadata.METADATA_KEY_TITLE),
                it.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
            )
        }

        private fun extractArtist(meta: MediaMetadata?): String? = meta?.let {
            AvrcpMediaParser.firstMeaningfulText(
                it.getString(MediaMetadata.METADATA_KEY_ARTIST),
                it.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST),
                it.getString(MediaMetadata.METADATA_KEY_ALBUM)
            )
        }

        internal fun isFallbackMediaNotification(isOngoing: Boolean, category: String?, hasMediaSessionExtra: Boolean): Boolean =
            isOngoing || category == Notification.CATEGORY_TRANSPORT || hasMediaSessionExtra

        private val PLAY_ACTION_REGEX = Regex("""\b(?:play|resume)\b|воспроиз|играть|продолж""")
        private val PAUSE_ACTION_REGEX = Regex("""\bpause\b|пауза|приостанов""")

        internal fun inferFallbackIsPlaying(actionTitles: List<String?>, @Suppress("UNUSED_PARAMETER") hasMediaSessionExtra: Boolean): Boolean {
            var hasPlay = false
            var hasPause = false
            for (raw in actionTitles) {
                val t = raw?.trim()?.lowercase(Locale.ROOT) ?: continue
                if (t.isEmpty()) continue
                if (PAUSE_ACTION_REGEX.containsMatchIn(t)) hasPause = true
                if (PLAY_ACTION_REGEX.containsMatchIn(t)) hasPlay = true
            }
            return !(hasPlay && !hasPause)
        }

        internal fun shouldClearFallbackNotification(activeFallbackKey: String?, removedKey: String?): Boolean =
            activeFallbackKey != null && activeFallbackKey == removedKey

        internal fun shouldEvictCachesOnTrimMemory(level: Int): Boolean =
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW

        internal fun buildNavResourceCacheKey(
            resPackage: String?,
            fallbackPkg: String,
            resId: Int,
            lastUpdateTime: Long
        ): String? {
            if (resId == 0) return null
            val effectivePkg = resPackage.orEmpty().ifEmpty { fallbackPkg }
            return if (effectivePkg.isEmpty()) null else "$effectivePkg:$lastUpdateTime:$resId"
        }

        internal fun shouldPreserveNavBitmapOnTick(
            prevNavKey: String?,
            nextNavKey: String?,
            prevInstruction: NavInstruction?,
            nextInstruction: NavInstruction
        ): Boolean =
            prevNavKey != null &&
                prevNavKey == nextNavKey &&
                prevInstruction != null &&
                prevInstruction.icon == nextInstruction.icon &&
                prevInstruction.streetOrAction == nextInstruction.streetOrAction

        internal fun isViableController(packageName: String?, hasMetadata: Boolean, playbackStateCode: Int?): Boolean =
            isViableMediaController(packageName, hasMetadata, playbackStateCode)

        private val FALLBACK_AUDIO_PACKAGES: Set<String> =
            PreferredAppBindings.VERIFIED_AUDIO_APPS.mapTo(HashSet()) { it.packageName }

        internal fun isFallbackAudioPackage(packageName: String?): Boolean =
            packageName != null && packageName in FALLBACK_AUDIO_PACKAGES
    }
}
