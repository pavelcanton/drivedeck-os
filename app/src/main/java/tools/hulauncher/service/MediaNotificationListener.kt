package tools.hulauncher.service

import android.app.Notification
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.Bundle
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
import tools.hulauncher.domain.NavParseResult
import tools.hulauncher.domain.YandexNavParser
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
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
    private val artworkMaskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt() }
    private val artworkSrcInPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
    }
    private val artworkDstRect = Rect()
    private val artworkRoundRect = RectF()
    @Volatile private var activeNavKey: String? = null
    @Volatile private var activeNavPkg: String? = null
    private var activeFallbackMediaKey: String? = null
    private var activeFallbackMediaPkg: String? = null
    @Volatile private var listenerConnected = false
    private var cachedArtCacheKey: String? = null
    private var cachedScaledArt: Bitmap? = null
    private val navIconCache = LruCache<String, Bitmap>(MAX_NAV_ICON_CACHE)
    private val pkgContextCache = PackageContextCache<Context>(MAX_PKG_CONTEXT_CACHE)
    private val lastRemoteViewsInflateByPkg = HashMap<String, Long>(4)
    private val publishGate = MediaPublishDedupeGate<MediaController>()
    private val navBitmapGen = AtomicInteger(0)
    private val iconExecutorLock = Any()
    private var iconScaleExecutor: ExecutorService? = null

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
        activeNavKey = null
        activeNavPkg = null
        hub.updateNav(null, null, null)
        runCatching { activeNotifications }
            .getOrNull()
            ?.forEach { sbn -> runCatching { processPostedNotification(sbn) } }
    }

    private fun resetLocalCaches() {
        navBitmapGen.incrementAndGet()
        activeNavKey = null
        activeNavPkg = null
        cachedArtCacheKey = null
        cachedScaledArt = null
        navIconCache.evictAll()
        pkgContextCache.clear()
        lastRemoteViewsInflateByPkg.clear()
        publishGate.clear()
    }

    private fun obtainIconScaleExecutor(): ExecutorService = synchronized(iconExecutorLock) {
        iconScaleExecutor ?: Executors.newSingleThreadExecutor { r ->
            Thread(r, "LacettiNotifIcon").apply { isDaemon = true }
        }.also { iconScaleExecutor = it }
    }

    private fun shutdownIconScaleExecutor() {
        val exec = synchronized(iconExecutorLock) { iconScaleExecutor.also { iconScaleExecutor = null } }
        runCatching { exec?.shutdownNow() }
    }

    private fun disconnectHub() {
        val hub = ServiceHost.from(this)?.navMediaHub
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
        shutdownIconScaleExecutor()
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
        val isMusicPkg = pkg == "ru.yandex.music"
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
        var parsed = YandexNavParser.parse(pkg, title, text, subText, extraLines)
        if (parsed is NavParseResult.Ignored && sbn.isOngoing) {
            val rvLines = extractRemoteViewsTextFallback(notif, pkg)
            if (rvLines.isNotEmpty()) {
                val merged = if (extraLines.isEmpty()) rvLines else (extraLines + rvLines)
                parsed = YandexNavParser.parse(pkg, title ?: rvLines.firstOrNull(), text ?: rvLines.getOrNull(1), subText, merged)
            }
        }
        when (val res = parsed) {
            is NavParseResult.Maneuver -> {
                val gen = navBitmapGen.incrementAndGet()
                activeNavKey = sbn.key
                activeNavPkg = pkg
                val safeIntent = notif.contentIntent?.takeIf { runCatching { it.creatorPackage == pkg }.getOrDefault(false) }
                val cachedResBmp = findCachedNavResourceBitmap(notif, pkg)
                val epoch = hub.updateNavWithEpoch(res.instruction, cachedResBmp, safeIntent)
                if (cachedResBmp == null) dispatchNavIconDecodeAsync(notif, pkg, sbn.key, gen, epoch, safeIntent, hub)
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
        val actionTitles = notif.actions?.map { boundNotifCharSequence(it?.title, 64) }.orEmpty()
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
        extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.forEach { addBounded(it) }
        addBounded(extras.getCharSequence(Notification.EXTRA_INFO_TEXT))
        addBounded(extras.getCharSequence(Notification.EXTRA_SUMMARY_TEXT))
        return out
    }

    private fun readPackageUpdateTime(pkg: String): Long =
        runCatching { packageManager.getPackageInfo(pkg, 0).lastUpdateTime }.getOrDefault(-1L)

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
        val lastAt = lastRemoteViewsInflateByPkg[pkg]
        if (lastAt != null && (nowMono - lastAt) in 0L until REMOTE_VIEWS_THROTTLE_MS) return emptyList()
        lastRemoteViewsInflateByPkg[pkg] = nowMono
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
        }.onFailure { pkgContextCache.evict(pkg) }.getOrDefault(emptyList())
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
        val resKey = resolveNavResourceCacheKey(icon, pkg) ?: return null
        return navIconCache.get(resKey)?.takeIf { !it.isRecycled }
    }

    private fun resolveNavResourceCacheKey(icon: Icon, pkg: String): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        val iconType = runCatching { icon.type }.getOrNull() ?: return null
        if (iconType != Icon.TYPE_RESOURCE) return null
        val resPkg = runCatching { icon.resPackage }.getOrNull()
        if (!isSafeNavIcon(iconType, resPkg, pkg)) return null
        val resId = runCatching { icon.resId }.getOrDefault(0)
        return if (resId != 0) "${resPkg.orEmpty().ifEmpty { pkg }}:$resId" else null
    }

    private fun dispatchNavIconDecodeAsync(
        notif: Notification, pkg: String, sbnKey: String?, gen: Int, epoch: Long, contentIntent: PendingIntent?, hub: NavMediaHub
    ) {
        runCatching {
            obtainIconScaleExecutor().execute {
                if (!listenerConnected || navBitmapGen.get() != gen) return@execute
                val bmp = extractNavManeuverBitmap(notif, pkg, gen) ?: return@execute
                if (listenerConnected && navBitmapGen.get() == gen && activeNavKey == sbnKey) {
                    hub.updateNavExtras(epoch, bmp, contentIntent)
                }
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
        val resCacheKey = resolveNavResourceCacheKey(icon, pkg)
        resCacheKey?.let { navIconCache.get(it)?.takeIf { bmp -> !bmp.isRecycled }?.let { cached -> return cached } }
        return runCatching {
            val iconCtx = getOrCreatePackageContext(pkg) ?: this
            val drawable = icon.loadDrawable(iconCtx)
            if (drawable == null) {
                pkgContextCache.evict(pkg)
                return@runCatching null
            }
            val result = renderDrawableToNavBitmap(drawable)
            if (resCacheKey != null && result != null && listenerConnected && navBitmapGen.get() == gen) {
                navIconCache.put(resCacheKey, result)
            }
            result
        }.onFailure { pkgContextCache.evict(pkg) }.getOrNull()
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

    private fun downscaleNavBitmap(src: Bitmap, maxDim: Int): Bitmap? {
        var swCopy: Bitmap? = null
        var out: Bitmap? = null
        return try {
            if (src.isRecycled || src.width <= 0 || src.height <= 0) return null
            val drawableSrc = if (src.config == Bitmap.Config.HARDWARE) {
                swCopy = src.copy(Bitmap.Config.ARGB_8888, false) ?: return null
                swCopy
            } else src
            val ratio = minOf(maxDim.toFloat() / drawableSrc.width, maxDim.toFloat() / drawableSrc.height, 1f)
            val targetW = (drawableSrc.width * ratio).toInt().coerceAtLeast(1)
            val targetH = (drawableSrc.height * ratio).toInt().coerceAtLeast(1)
            val bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
            out = bmp
            val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
            Canvas(bmp).drawBitmap(drawableSrc, null, Rect(0, 0, targetW, targetH), paint)
            bmp
        } catch (_: Throwable) {
            out?.recycle()
            null
        } finally {
            swCopy?.recycle()
        }
    }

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
                if (publishGate.shouldSkip(controller, state?.state, takeoverGen)) return
                publishBestController(trackedControllerSnapshot)
            }

            override fun onMetadataChanged(metadata: MediaMetadata?) {
                if (!listenerConnected || trackedControllers[controller] !== this) return
                if (controller === publishGate.lastController) cachedArtCacheKey = null
                publishBestController(trackedControllerSnapshot)
            }

            override fun onSessionDestroyed() {
                if (!listenerConnected || trackedControllers[controller] !== this) return
                trackedControllers.remove(controller)?.let { runCatching { controller.unregisterCallback(it) } }
                trackedControllerSnapshot = trackedControllers.keys.toList()
                cachedArtCacheKey = null
                val wasPublished = publishGate.clearIfMatches(controller)
                publishBestController(trackedControllerSnapshot, hadPublishedHint = wasPublished)
            }
        }

    private class ControllerSnapshot(
        val controller: MediaController,
        val pkg: String?,
        val meta: MediaMetadata?,
        val stateCode: Int?,
        val title: String?,
        val artist: String?
    ) {
        val hasMeaningfulMeta: Boolean get() = title != null || artist != null
    }

    private fun clearPublishedSession(hub: NavMediaHub, hadPublishedHint: Boolean) {
        val hadPublished = hadPublishedHint || publishGate.lastController != null
        cachedArtCacheKey = null
        cachedScaledArt = null
        publishGate.clear()
        if (shouldClearMediaSessionOnEmpty(hadPublished, activeFallbackMediaKey != null, hub.hasActiveLegacyMedia())) {
            hub.updateMediaSession(null, null, null, null, false, null)
        }
    }

    private fun captureViableSnapshots(controllers: List<MediaController>): List<ControllerSnapshot> =
        controllers.mapNotNull { c ->
            runCatching {
                val pkg = c.packageName
                val stateCode = c.playbackState?.state
                val meta = runCatching { c.metadata }.getOrNull()
                val title = extractTitle(meta)
                val artist = extractArtist(meta)
                val hasRealMeta = if (pkg == AvrcpMediaParser.AOSP_BT_PACKAGE) title != null || artist != null else meta != null
                if (isViableController(pkg, hasRealMeta, stateCode)) {
                    ControllerSnapshot(c, pkg, meta, stateCode, title, artist)
                } else null
            }.getOrNull()
        }

    private fun resolveScaledArtwork(best: ControllerSnapshot): Bitmap? {
        val mediaId = runCatching { best.meta?.getString(MediaMetadata.METADATA_KEY_MEDIA_ID) }.getOrNull().orEmpty().take(128)
        val artKey = "${best.pkg}|$mediaId|${best.title.orEmpty()}|${best.artist.orEmpty()}"
        if (artKey == cachedArtCacheKey && cachedScaledArt?.isRecycled == false) return cachedScaledArt
        val rawArt = runCatching {
            best.meta?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART) ?: best.meta?.getBitmap(MediaMetadata.METADATA_KEY_ART)
        }.getOrNull()
        val scaled = rawArt?.let { downscaleArtwork(it, MAX_ART_PX) }
        cachedArtCacheKey = artKey
        cachedScaledArt = scaled
        return scaled
    }

    private fun publishBestController(controllers: List<MediaController>, hadPublishedHint: Boolean = false) {
        val hub = ServiceHost.from(this)?.navMediaHub ?: return
        if (controllers.isEmpty()) {
            clearPublishedSession(hub, hadPublishedHint)
            return
        }
        runCatching {
            val viable = captureViableSnapshots(controllers)
            if (viable.isEmpty()) {
                clearPublishedSession(hub, hadPublishedHint)
                return
            }
            val best = viable.firstOrNull { it.stateCode == PlaybackState.STATE_PLAYING }
                ?: viable.firstOrNull { it.stateCode == PlaybackState.STATE_BUFFERING }
                ?: viable.firstOrNull { it.hasMeaningfulMeta }
                ?: viable.first()
            val stateCode = best.stateCode
            val isPlaying = stateCode == PlaybackState.STATE_PLAYING || stateCode == PlaybackState.STATE_BUFFERING
            val takeoverGen = hub.currentTakeoverGeneration()
            val accepted = hub.updateMediaSessionAccepted(
                controller = best.controller, title = best.title, artist = best.artist,
                sourcePackage = best.pkg, isPlaying = isPlaying, artwork = resolveScaledArtwork(best)
            )
            publishGate.onPublishResult(best.controller, stateCode, takeoverGen, accepted)
            if (accepted) {
                activeFallbackMediaKey = null
                activeFallbackMediaPkg = null
            }
        }
    }

    private fun downscaleArtwork(src: Bitmap, maxDim: Int): Bitmap? {
        var swCopy: Bitmap? = null
        var out: Bitmap? = null
        return try {
            if (src.isRecycled || src.width <= 0 || src.height <= 0) return null
            val drawableSrc = if (src.config == Bitmap.Config.HARDWARE) {
                swCopy = src.copy(Bitmap.Config.ARGB_8888, false) ?: return null
                swCopy
            } else {
                src
            }
            val targetW: Int
            val targetH: Int
            if (drawableSrc.width <= maxDim && drawableSrc.height <= maxDim) {
                targetW = drawableSrc.width
                targetH = drawableSrc.height
            } else {
                val ratio = minOf(maxDim.toFloat() / drawableSrc.width, maxDim.toFloat() / drawableSrc.height)
                targetW = (drawableSrc.width * ratio).toInt().coerceAtLeast(1)
                targetH = (drawableSrc.height * ratio).toInt().coerceAtLeast(1)
            }
            // Pre-bake rounded corners into a cached 96x96 bitmap once per track so BigMediaCard
            // needs zero Modifier.clip(RoundedCornerShape) offscreen FBO passes on PowerVR GE8320.
            val bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
            out = bmp
            val canvas = Canvas(bmp)
            val radius = minOf(targetW, targetH) * 0.22f
            artworkRoundRect.set(0f, 0f, targetW.toFloat(), targetH.toFloat())
            artworkDstRect.set(0, 0, targetW, targetH)
            canvas.drawRoundRect(artworkRoundRect, radius, radius, artworkMaskPaint)
            canvas.drawBitmap(drawableSrc, null, artworkDstRect, artworkSrcInPaint)
            bmp
        } catch (_: Throwable) {
            out?.recycle()
            null
        } finally {
            swCopy?.recycle()
        }
    }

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
        private const val MAX_RV_DEPTH = 8
        private const val MAX_RV_NODES = 32
        private const val REMOTE_VIEWS_THROTTLE_MS = 500L
        private const val MAX_NAV_ICON_CACHE = 8
        private const val MAX_PKG_CONTEXT_CACHE = 8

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
            return runCatching { raw.subSequence(0, minOf(raw.length, maxLen)).toString() }.getOrNull()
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

        internal fun isViableController(packageName: String?, hasMetadata: Boolean, playbackStateCode: Int?): Boolean =
            if (packageName == AvrcpMediaParser.AOSP_BT_PACKAGE) {
                hasMetadata || playbackStateCode == PlaybackState.STATE_PLAYING || playbackStateCode == PlaybackState.STATE_BUFFERING
            } else {
                playbackStateCode != null || hasMetadata
            }
    }
}

/** Pure-JVM deduplication gate invalidating cached publish state on hub rejection or BT takeover. */
internal class MediaPublishDedupeGate<T : Any> {
    @Volatile var lastController: T? = null; private set
    @Volatile private var lastStateCode: Int? = null
    @Volatile private var lastTakeoverGen: Int = -1

    fun shouldSkip(controller: T, stateCode: Int?, takeoverGen: Int): Boolean =
        controller === lastController && stateCode == lastStateCode && takeoverGen == lastTakeoverGen

    fun onPublishResult(controller: T, stateCode: Int?, takeoverGen: Int, accepted: Boolean) {
        if (accepted) {
            lastController = controller; lastStateCode = stateCode; lastTakeoverGen = takeoverGen
        } else {
            clear()
        }
    }

    fun clearIfMatches(controller: T): Boolean {
        if (controller !== lastController) return false
        clear()
        return true
    }

    fun clear() { lastController = null; lastStateCode = null; lastTakeoverGen = -1 }
}

/** Bounded LRU cache for foreign package contexts with version-mismatch & failure eviction. */
internal class PackageContextCache<T : Any>(private val maxEntries: Int = 8) {
    private val lock = Any()
    private val entries = LinkedHashMap<String, Pair<Long, T>>(maxEntries.coerceAtLeast(1), 0.75f, true)
    private var clearGen: Long = 0L

    fun getOrCreate(pkg: String, lastUpdateTime: Long, factory: () -> T?): T? {
        val gen = synchronized(lock) {
            val cached = entries[pkg]
            if (cached != null && cached.first == lastUpdateTime) return cached.second
            if (cached != null) entries.remove(pkg)
            clearGen
        }
        val created = factory() ?: return null
        synchronized(lock) {
            if (gen != clearGen) return created
            entries[pkg] = lastUpdateTime to created
            while (entries.size > maxEntries.coerceAtLeast(1)) {
                val oldestKey = entries.entries.firstOrNull()?.key ?: break
                entries.remove(oldestKey)
            }
        }
        return created
    }

    fun evict(pkg: String) { synchronized(lock) { entries.remove(pkg) } }
    fun clear() { synchronized(lock) { clearGen++; entries.clear() } }
    fun size(): Int = synchronized(lock) { entries.size }
}
