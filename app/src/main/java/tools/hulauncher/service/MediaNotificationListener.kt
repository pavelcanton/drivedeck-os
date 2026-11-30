package tools.hulauncher.service

import android.app.Notification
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
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.RemoteViews
import android.widget.TextView
import tools.hulauncher.domain.NavParseResult
import tools.hulauncher.domain.YandexNavParser
import java.util.Locale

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
    private val navIconPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val artworkDstRect = Rect()
    private val artworkRoundRect = RectF()
    private val navIconDstRect = Rect()
    private var activeNavKey: String? = null
    private var activeNavPkg: String? = null
    private var activeFallbackMediaKey: String? = null
    private var activeFallbackMediaPkg: String? = null
    private var listenerConnected = false
    private var cachedArtCacheKey: String? = null
    private var cachedScaledArt: Bitmap? = null
    private var cachedNavIconKey: String? = null
    private var cachedNavIconBitmap: Bitmap? = null
    private val cachedPkgContexts = HashMap<String, Context>(4)
    private val lastRemoteViewsInflateByPkg = HashMap<String, Long>(4)
    @Volatile
    private var lastPublishedController: MediaController? = null
    private var lastPublishedStateCode: Int? = null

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
        activeNavKey = null
        activeNavPkg = null
        cachedArtCacheKey = null
        cachedScaledArt = null
        cachedNavIconKey = null
        cachedNavIconBitmap = null
        cachedPkgContexts.clear()
        lastRemoteViewsInflateByPkg.clear()
        lastPublishedController = null
        lastPublishedStateCode = null
    }

    override fun onListenerDisconnected() {
        listenerConnected = false
        cleanupControllers()
        resetLocalCaches()
        val hub = ServiceHost.from(this)?.navMediaHub
        clearActiveFallback(hub)
        hub?.apply {
            updateNav(null, null, null)
            setListenerConnected(false)
        }
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        listenerConnected = false
        cleanupControllers()
        resetLocalCaches()
        runCatching {
            val hub = ServiceHost.from(this)?.navMediaHub
            clearActiveFallback(hub)
            hub?.apply {
                updateNav(null, null, null)
                setListenerConnected(false)
            }
        }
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
            val extraLines = collectNavExtraLines(extras)
            var parsed = YandexNavParser.parse(pkg, title, text, subText, extraLines)
            if (parsed is NavParseResult.Ignored && sbn.isOngoing) {
                val rvLines = extractRemoteViewsTextFallback(notif, pkg)
                if (rvLines.isNotEmpty()) {
                    parsed = YandexNavParser.parse(
                        packageName = pkg,
                        title = title ?: rvLines.firstOrNull(),
                        text = text ?: rvLines.getOrNull(1),
                        subText = subText,
                        extraLines = if (extraLines.isEmpty()) rvLines else (extraLines + rvLines)
                    )
                }
            }
            when (val res = parsed) {
                is NavParseResult.Maneuver -> {
                    activeNavKey = sbn.key
                    activeNavPkg = pkg
                    val maneuverBmp = extractNavManeuverBitmap(notif, pkg)
                    val safeContentIntent = notif.contentIntent?.takeIf { pi ->
                        runCatching { pi.creatorPackage == pkg }.getOrDefault(false)
                    }
                    hub.updateNav(res.instruction, maneuverBmp, safeContentIntent)
                }
                NavParseResult.RouteFinished -> {
                    if (shouldClearNavOnRouteFinished(activeNavPkg, pkg)) {
                        activeNavKey = null
                        activeNavPkg = null
                        hub.updateNav(null, null, null)
                    }
                }
                NavParseResult.Ignored -> Unit
            }
            return
        }

        // Require ongoing/transport/media-session playback markers so promo/download notifications
        // never hijack the idle Media card as permanently playing.
        val hasMediaSessionExtra = extras.containsKey(Notification.EXTRA_MEDIA_SESSION)
        val isPlaybackNotif = isFallbackMediaNotification(
            isOngoing = sbn.isOngoing,
            category = notif.category,
            hasMediaSessionExtra = hasMediaSessionExtra
        )
        if (isMusicPkg && isPlaybackNotif && !title.isNullOrBlank()) {
            val actionTitles = notif.actions?.map { boundNotifCharSequence(it?.title, 64) }.orEmpty()
            val inferredPlaying = inferFallbackIsPlaying(actionTitles, hasMediaSessionExtra)
            val hasViable = lastPublishedController != null
            val accepted = hub.onFallbackNotificationPostedAccepted(
                sourcePackage = pkg,
                title = title,
                artist = text,
                hasViableController = hasViable,
                isPlaying = inferredPlaying
            )
            if (accepted) {
                activeFallbackMediaKey = sbn.key
                activeFallbackMediaPkg = pkg
            }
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

    private fun getOrCreatePackageContext(pkg: String): Context? =
        cachedPkgContexts[pkg] ?: runCatching { createPackageContext(pkg, 0) }.getOrNull()?.also {
            cachedPkgContexts[pkg] = it
        }

    @Suppress("DEPRECATION")
    private fun extractRemoteViewsTextFallback(notif: Notification, pkg: String): List<String> {
        val primaryRv = notif.bigContentView
        val secondaryRv = notif.contentView
        if (primaryRv == null && secondaryRv == null) return emptyList()
        val nowMono = SystemClock.elapsedRealtime()
        val lastAt = lastRemoteViewsInflateByPkg[pkg]
        if (lastAt != null && (nowMono - lastAt) in 0L until REMOTE_VIEWS_THROTTLE_MS) {
            return emptyList()
        }
        lastRemoteViewsInflateByPkg[pkg] = nowMono
        val remoteCtx = getOrCreatePackageContext(pkg) ?: return emptyList()
        fun inflateLines(rv: RemoteViews?): List<String> {
            if (rv == null) return emptyList()
            if (!isAllowedRemoteViewsPackage(runCatching { rv.`package` }.getOrNull(), pkg)) {
                return emptyList()
            }
            return runCatching {
                val root = rv.apply(remoteCtx, FrameLayout(remoteCtx)) ?: return@runCatching emptyList()
                val collected = ArrayList<String>(MAX_NAV_EXTRA_LINES)
                val visited = intArrayOf(0)
                collectTextViewsBounded(root, depth = 0, visited = visited, out = collected)
                collected
            }.getOrDefault(emptyList())
        }
        val bigLines = inflateLines(primaryRv)
        if (bigLines.isNotEmpty()) return bigLines
        return if (secondaryRv != null && secondaryRv !== primaryRv) inflateLines(secondaryRv) else emptyList()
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

    private fun extractNavManeuverBitmap(notif: Notification, pkg: String): Bitmap? {
        val icon = notif.getLargeIcon() ?: return null
        var resCacheKey: String? = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val iconType = runCatching { icon.type }.getOrNull() ?: return null
            val resPkg = if (iconType == Icon.TYPE_RESOURCE) runCatching { icon.resPackage }.getOrNull() else null
            if (!isSafeNavIcon(iconType, resPkg, pkg)) return null
            if (iconType == Icon.TYPE_RESOURCE) {
                val resId = runCatching { icon.resId }.getOrDefault(0)
                if (resId != 0) {
                    resCacheKey = "${resPkg.orEmpty().ifEmpty { pkg }}:$resId"
                    val cached = cachedNavIconBitmap
                    if (resCacheKey == cachedNavIconKey && cached != null && !cached.isRecycled) {
                        return cached
                    }
                }
            }
        }
        return runCatching {
            val iconCtx = getOrCreatePackageContext(pkg) ?: this
            val drawable = icon.loadDrawable(iconCtx) ?: return@runCatching null
            val result = if (drawable is BitmapDrawable) {
                val bmp = drawable.bitmap ?: return@runCatching null
                downscaleNavBitmap(bmp, MAX_NAV_ICON_PX)
            } else {
                var out: Bitmap? = null
                try {
                    val bmp = Bitmap.createBitmap(MAX_NAV_ICON_PX, MAX_NAV_ICON_PX, Bitmap.Config.ARGB_8888)
                    out = bmp
                    val canvas = Canvas(bmp)
                    drawable.setBounds(0, 0, MAX_NAV_ICON_PX, MAX_NAV_ICON_PX)
                    drawable.draw(canvas)
                    bmp
                } catch (t: Throwable) {
                    out?.recycle()
                    throw t
                }
            }
            if (resCacheKey != null && result != null) {
                cachedNavIconKey = resCacheKey
                cachedNavIconBitmap = result
            }
            result
        }.getOrNull()
    }

    private fun downscaleNavBitmap(src: Bitmap, maxDim: Int): Bitmap? {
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
            val ratio = minOf(maxDim.toFloat() / drawableSrc.width, maxDim.toFloat() / drawableSrc.height, 1f)
            val targetW = (drawableSrc.width * ratio).toInt().coerceAtLeast(1)
            val targetH = (drawableSrc.height * ratio).toInt().coerceAtLeast(1)
            val bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
            out = bmp
            val canvas = Canvas(bmp)
            navIconDstRect.set(0, 0, targetW, targetH)
            canvas.drawBitmap(drawableSrc, null, navIconDstRect, navIconPaint)
            bmp
        } catch (_: Throwable) {
            out?.recycle()
            null
        } finally {
            swCopy?.recycle()
        }
    }

    private fun rebindControllers(controllers: List<MediaController>) {
        val hadPublished = lastPublishedController != null
        clearTrackedCallbacksOnly()
        trackedControllerSnapshot = emptyList()
        lastPublishedController = null
        lastPublishedStateCode = null
        for (controller in controllers) {
            if (controller in trackedControllers) continue
            val cb = object : MediaController.Callback() {
                override fun onPlaybackStateChanged(state: PlaybackState?) {
                    if (!listenerConnected || trackedControllers[controller] !== this) return
                    val stateCode = state?.state
                    if (controller === lastPublishedController && stateCode == lastPublishedStateCode) {
                        return
                    }
                    publishBestController(trackedControllerSnapshot)
                }

                override fun onMetadataChanged(metadata: MediaMetadata?) {
                    if (!listenerConnected || trackedControllers[controller] !== this) return
                    if (controller === lastPublishedController) {
                        cachedArtCacheKey = null
                    }
                    publishBestController(trackedControllerSnapshot)
                }

                override fun onSessionDestroyed() {
                    if (!listenerConnected || trackedControllers[controller] !== this) return
                    val removedCb = trackedControllers.remove(controller)
                    if (removedCb != null) {
                        runCatching { controller.unregisterCallback(removedCb) }
                    }
                    trackedControllerSnapshot = trackedControllers.keys.toList()
                    cachedArtCacheKey = null
                    val wasPublished = controller === lastPublishedController
                    if (wasPublished) {
                        lastPublishedController = null
                        lastPublishedStateCode = null
                    }
                    publishBestController(trackedControllerSnapshot, hadPublishedHint = wasPublished)
                }
            }
            try {
                controller.registerCallback(cb)
                trackedControllers[controller] = cb
            } catch (_: Throwable) {
            }
        }
        trackedControllerSnapshot = trackedControllers.keys.toList()
        publishBestController(trackedControllerSnapshot, hadPublishedHint = hadPublished)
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

    private fun publishBestController(
        controllers: List<MediaController>,
        hadPublishedHint: Boolean = false
    ) {
        val hub = ServiceHost.from(this)?.navMediaHub ?: return
        if (controllers.isEmpty()) {
            val hadPublished = hadPublishedHint || lastPublishedController != null
            cachedArtCacheKey = null
            cachedScaledArt = null
            lastPublishedController = null
            lastPublishedStateCode = null
            if (shouldClearMediaSessionOnEmpty(hadPublished, activeFallbackMediaKey != null)) {
                hub.updateMediaSession(null, null, null, null, false, null)
            }
            return
        }

        try {
            // Capture Binder properties ONCE per controller inside isolated runCatching so one dying
            // session cannot drop live players and full-res album art is never unparceled 2-3x on Main.
            val viable = controllers.mapNotNull { c ->
                runCatching {
                    val pkg = c.packageName
                    val stateCode = c.playbackState?.state
                    // Isolate metadata Binder read so TransactionTooLargeException on oversized album art
                    // does NOT drop an actively playing controller.
                    val meta = runCatching { c.metadata }.getOrNull()
                    val title = extractTitle(meta)
                    val artist = extractArtist(meta)
                    val hasRealMeta = if (pkg == AvrcpMediaParser.AOSP_BT_PACKAGE) {
                        title != null || artist != null
                    } else {
                        meta != null
                    }
                    if (isViableController(packageName = pkg, hasMetadata = hasRealMeta, playbackStateCode = stateCode)) {
                        ControllerSnapshot(
                            controller = c,
                            pkg = pkg,
                            meta = meta,
                            stateCode = stateCode,
                            title = title,
                            artist = artist
                        )
                    } else {
                        null
                    }
                }.getOrNull()
            }
            if (viable.isEmpty()) {
                // All controllers are stubs — clear session only if a controller was active or no fallback owns card
                val hadPublished = hadPublishedHint || lastPublishedController != null
                cachedArtCacheKey = null
                cachedScaledArt = null
                lastPublishedController = null
                lastPublishedStateCode = null
                if (shouldClearMediaSessionOnEmpty(hadPublished, activeFallbackMediaKey != null)) {
                    hub.updateMediaSession(null, null, null, null, false, null)
                }
                return
            }

            val best = viable.firstOrNull { it.stateCode == PlaybackState.STATE_PLAYING }
                ?: viable.firstOrNull { it.stateCode == PlaybackState.STATE_BUFFERING }
                ?: viable.firstOrNull { it.hasMeaningfulMeta }
                ?: viable.first()

            val meta = best.meta
            val title = best.title
            val artist = best.artist
            val mediaId = runCatching { meta?.getString(MediaMetadata.METADATA_KEY_MEDIA_ID) }
                .getOrNull().orEmpty().take(128)
            val artKey = "${best.pkg}|$mediaId|${title.orEmpty()}|${artist.orEmpty()}"

            val scaledArt = if (artKey == cachedArtCacheKey && cachedScaledArt?.isRecycled == false) {
                cachedScaledArt
            } else {
                val rawArt = runCatching {
                    meta?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                        ?: meta?.getBitmap(MediaMetadata.METADATA_KEY_ART)
                }.getOrNull()
                val scaled = rawArt?.let { downscaleArtwork(it, MAX_ART_PX) }
                cachedArtCacheKey = artKey
                cachedScaledArt = scaled
                scaled
            }
            val stateCode = best.stateCode
            val isPlaying = stateCode == PlaybackState.STATE_PLAYING ||
                stateCode == PlaybackState.STATE_BUFFERING
            val accepted = hub.updateMediaSessionAccepted(
                controller = best.controller,
                title = title,
                artist = artist,
                sourcePackage = best.pkg,
                isPlaying = isPlaying,
                artwork = scaledArt
            )
            if (accepted) {
                lastPublishedController = best.controller
                lastPublishedStateCode = stateCode
                activeFallbackMediaKey = null
                activeFallbackMediaPkg = null
            }
        } catch (_: Throwable) {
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

        internal const val ICON_TYPE_BITMAP = 1
        internal const val ICON_TYPE_RESOURCE = 2
        internal const val ICON_TYPE_DATA = 3
        internal const val ICON_TYPE_URI = 4
        internal const val ICON_TYPE_ADAPTIVE_BITMAP = 5
        internal const val ICON_TYPE_URI_ADAPTIVE_BITMAP = 6

        internal fun isSafeNavIcon(
            iconType: Int,
            resPackage: String?,
            expectedPkg: String
        ): Boolean = when (iconType) {
            ICON_TYPE_BITMAP, ICON_TYPE_DATA, ICON_TYPE_ADAPTIVE_BITMAP -> true
            ICON_TYPE_RESOURCE -> resPackage.isNullOrEmpty() || resPackage == expectedPkg || resPackage == "android"
            else -> false
        }

        internal fun isAllowedRemoteViewsPackage(rvPackage: String?, expectedPkg: String): Boolean =
            rvPackage == expectedPkg || rvPackage == "android"

        internal fun boundNotifCharSequence(
            raw: CharSequence?,
            maxLen: Int = MAX_NOTIF_TEXT_LEN
        ): String? {
            if (raw == null || maxLen <= 0) return null
            val len = raw.length
            if (len <= 0) return null
            return runCatching { raw.subSequence(0, minOf(len, maxLen)).toString() }.getOrNull()
        }

        internal fun shouldClearNavOnRouteFinished(activeNavPkg: String?, incomingPkg: String?): Boolean =
            activeNavPkg == null || activeNavPkg == incomingPkg

        internal fun shouldClearMediaSessionOnEmpty(
            hadPublishedController: Boolean,
            hasActiveFallback: Boolean
        ): Boolean = hadPublishedController || !hasActiveFallback

        private fun extractTitle(meta: MediaMetadata?): String? {
            if (meta == null) return null
            return AvrcpMediaParser.firstMeaningfulText(
                meta.getString(MediaMetadata.METADATA_KEY_TITLE),
                meta.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
            )
        }

        private fun extractArtist(meta: MediaMetadata?): String? {
            if (meta == null) return null
            return AvrcpMediaParser.firstMeaningfulText(
                meta.getString(MediaMetadata.METADATA_KEY_ARTIST),
                meta.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST),
                meta.getString(MediaMetadata.METADATA_KEY_ALBUM)
            )
        }

        /**
         * Returns `true` only for genuine playback notifications carrying ongoing, transport-category,
         * or MediaSession markers so promos/recommendations/downloads never hijack the Media card.
         */
        internal fun isFallbackMediaNotification(
            isOngoing: Boolean,
            category: String?,
            hasMediaSessionExtra: Boolean
        ): Boolean = isOngoing ||
            category == Notification.CATEGORY_TRANSPORT ||
            hasMediaSessionExtra

        /**
         * Infers whether a fallback media notification represents active playback (`true`) or a
         * paused notification (`false`): when notification actions expose a Play button without a
         * Pause button, the player is paused and must NOT mute FM radio or claim `isPlaying=true`.
         */
        private val PLAY_ACTION_REGEX = Regex("""\b(?:play|resume)\b|воспроиз|играть|продолж""")
        private val PAUSE_ACTION_REGEX = Regex("""\bpause\b|пауза|приостанов""")

        internal fun inferFallbackIsPlaying(
            actionTitles: List<String?>,
            @Suppress("UNUSED_PARAMETER") hasMediaSessionExtra: Boolean
        ): Boolean {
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

        internal fun shouldClearFallbackNotification(
            activeFallbackKey: String?,
            removedKey: String?
        ): Boolean = activeFallbackKey != null && activeFallbackKey == removedKey

        /**
         * Filters out idle AOSP `com.android.bluetooth` BluetoothMediaBrowserService stubs
         * (no meaningful metadata and non-playing state `NONE`/`ERROR`/`STOPPED`/`PAUSED`/null)
         * that stay registered on YT5760B and would otherwise display `"Not Provided"`, hijack
         * idle Play/Next routing, and suppress notification fallbacks.
         */
        internal fun isViableController(
            packageName: String?,
            hasMetadata: Boolean,
            playbackStateCode: Int?
        ): Boolean {
            return if (packageName == AvrcpMediaParser.AOSP_BT_PACKAGE) {
                hasMetadata ||
                    playbackStateCode == PlaybackState.STATE_PLAYING ||
                    playbackStateCode == PlaybackState.STATE_BUFFERING
            } else {
                playbackStateCode != null || hasMetadata
            }
        }
    }
}
