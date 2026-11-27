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
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import tools.hulauncher.domain.NavParseResult
import tools.hulauncher.domain.YandexNavParser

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
    private var activeNavKey: String? = null
    private var activeFallbackMediaKey: String? = null
    private var cachedArtCacheKey: String? = null
    private var cachedScaledArt: Bitmap? = null
    @Volatile
    private var lastPublishedController: MediaController? = null
    private var lastPublishedStateCode: Int? = null

    private val sessionsChangedListener =
        MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            rebindControllers(controllers.orEmpty())
        }

    override fun onListenerConnected() {
        super.onListenerConnected()
        val hub = ServiceHost.from(this)?.navMediaHub ?: return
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
        activeFallbackMediaKey = null
        hub.updateNavInstruction(null)
        runCatching { activeNotifications }
            .getOrNull()
            ?.forEach { sbn -> runCatching { processPostedNotification(sbn) } }
    }

    override fun onListenerDisconnected() {
        cleanupControllers()
        activeNavKey = null
        activeFallbackMediaKey = null
        cachedArtCacheKey = null
        cachedScaledArt = null
        lastPublishedController = null
        lastPublishedStateCode = null
        ServiceHost.from(this)?.navMediaHub?.apply {
            updateNavInstruction(null)
            setListenerConnected(false)
        }
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        cleanupControllers()
        activeNavKey = null
        activeFallbackMediaKey = null
        cachedArtCacheKey = null
        cachedScaledArt = null
        lastPublishedController = null
        lastPublishedStateCode = null
        runCatching {
            ServiceHost.from(this)?.navMediaHub?.apply {
                updateNavInstruction(null)
                setListenerConnected(false)
            }
        }
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        try {
            processPostedNotification(sbn)
        } catch (_: Throwable) {
            // Guard against malformed / BadParcelableException notifications
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn == null) return
        try {
            // Only clear Turn-by-Turn HUD when the exact tracked active navigation notification is removed
            if (YandexNavParser.shouldClearOnNotificationRemoved(activeNavKey, sbn.key)) {
                activeNavKey = null
                ServiceHost.from(this)?.navMediaHub?.updateNavInstruction(null)
            }
            if (shouldClearFallbackNotification(activeFallbackMediaKey, sbn.key)) {
                activeFallbackMediaKey = null
                val pkg = sbn.packageName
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
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.take(MAX_NOTIF_TEXT_LEN)
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.take(MAX_NOTIF_TEXT_LEN)
        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.take(MAX_NOTIF_TEXT_LEN)

        if (isNavPkg) {
            when (val parsed = YandexNavParser.parse(pkg, title, text, subText)) {
                is NavParseResult.Maneuver -> {
                    activeNavKey = sbn.key
                    hub.updateNavInstruction(parsed.instruction)
                }
                NavParseResult.RouteFinished -> {
                    activeNavKey = null
                    hub.updateNavInstruction(null)
                }
                NavParseResult.Ignored -> Unit
            }
            return
        }

        // Require ongoing/transport/media-session playback markers so promo/download notifications
        // never hijack the idle Media card as permanently playing.
        val isPlaybackNotif = isFallbackMediaNotification(
            isOngoing = sbn.isOngoing,
            category = notif.category,
            hasMediaSessionExtra = extras.containsKey(Notification.EXTRA_MEDIA_SESSION)
        )
        if (isMusicPkg && isPlaybackNotif && !title.isNullOrBlank()) {
            val hasViable = lastPublishedController != null
            hub.onFallbackNotificationPosted(
                sourcePackage = pkg,
                title = title,
                artist = text,
                hasViableController = hasViable
            )
            if (!hasViable) {
                activeFallbackMediaKey = sbn.key
            }
        }
    }

    private fun rebindControllers(controllers: List<MediaController>) {
        clearTrackedCallbacksOnly()
        trackedControllerSnapshot = emptyList()
        lastPublishedController = null
        lastPublishedStateCode = null
        for (controller in controllers) {
            val cb = object : MediaController.Callback() {
                override fun onPlaybackStateChanged(state: PlaybackState?) {
                    val stateCode = state?.state
                    if (controller === lastPublishedController && stateCode == lastPublishedStateCode) {
                        return
                    }
                    publishBestController(trackedControllerSnapshot)
                }

                override fun onMetadataChanged(metadata: MediaMetadata?) {
                    if (controller === lastPublishedController) {
                        cachedArtCacheKey = null
                    }
                    publishBestController(trackedControllerSnapshot)
                }

                override fun onSessionDestroyed() {
                    val removedCb = trackedControllers.remove(controller)
                    if (removedCb != null) {
                        runCatching { controller.unregisterCallback(removedCb) }
                    }
                    trackedControllerSnapshot = trackedControllers.keys.toList()
                    cachedArtCacheKey = null
                    if (controller === lastPublishedController) {
                        lastPublishedController = null
                        lastPublishedStateCode = null
                    }
                    publishBestController(trackedControllerSnapshot)
                }
            }
            try {
                controller.registerCallback(cb)
                trackedControllers[controller] = cb
            } catch (_: Throwable) {
            }
        }
        trackedControllerSnapshot = trackedControllers.keys.toList()
        publishBestController(trackedControllerSnapshot)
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

    private fun publishBestController(controllers: List<MediaController>) {
        val hub = ServiceHost.from(this)?.navMediaHub ?: return
        if (controllers.isEmpty()) {
            cachedArtCacheKey = null
            cachedScaledArt = null
            lastPublishedController = null
            lastPublishedStateCode = null
            hub.updateMediaSession(null, null, null, null, false, null)
            return
        }

        try {
            // Capture Binder properties ONCE per controller inside isolated runCatching so one dying
            // session cannot drop live players and full-res album art is never unparceled 2-3x on Main.
            val viable = controllers.mapNotNull { c ->
                runCatching {
                    val pkg = c.packageName
                    val meta = c.metadata
                    val stateCode = c.playbackState?.state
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
                // All controllers are stubs — clear session cleanly
                cachedArtCacheKey = null
                cachedScaledArt = null
                lastPublishedController = null
                lastPublishedStateCode = null
                hub.updateMediaSession(null, null, null, null, false, null)
                return
            }

            val best = viable.firstOrNull { it.stateCode == PlaybackState.STATE_PLAYING }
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
            val isPlaying = stateCode == PlaybackState.STATE_PLAYING
            lastPublishedController = best.controller
            lastPublishedStateCode = stateCode
            activeFallbackMediaKey = null

            hub.updateMediaSession(
                controller = best.controller,
                title = title,
                artist = artist,
                sourcePackage = best.pkg,
                isPlaying = isPlaying,
                artwork = scaledArt
            )
        } catch (_: Throwable) {
        }
    }

    private fun downscaleArtwork(src: Bitmap, maxDim: Int): Bitmap? {
        return try {
            if (src.isRecycled || src.width <= 0 || src.height <= 0) return null
            val targetW: Int
            val targetH: Int
            if (src.width <= maxDim && src.height <= maxDim) {
                targetW = src.width
                targetH = src.height
            } else {
                val ratio = minOf(maxDim.toFloat() / src.width, maxDim.toFloat() / src.height)
                targetW = (src.width * ratio).toInt().coerceAtLeast(1)
                targetH = (src.height * ratio).toInt().coerceAtLeast(1)
            }
            // Pre-bake rounded corners into a cached 96x96 bitmap once per track so BigMediaCard
            // needs zero Modifier.clip(RoundedCornerShape) offscreen FBO passes on PowerVR GE8320.
            val out = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            val radius = minOf(targetW, targetH) * 0.22f
            artworkRoundRect.set(0f, 0f, targetW.toFloat(), targetH.toFloat())
            artworkDstRect.set(0, 0, targetW, targetH)
            canvas.drawRoundRect(artworkRoundRect, radius, radius, artworkMaskPaint)
            canvas.drawBitmap(src, null, artworkDstRect, artworkSrcInPaint)
            out
        } catch (_: Throwable) {
            null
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
        runCatching {
            mediaSessionManager?.removeOnActiveSessionsChangedListener(sessionsChangedListener)
        }
        mediaSessionManager = null
    }

    companion object {
        private const val TAG = "MediaNotifListener"
        private const val MAX_ART_PX = 96
        private const val MAX_NOTIF_TEXT_LEN = 512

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
