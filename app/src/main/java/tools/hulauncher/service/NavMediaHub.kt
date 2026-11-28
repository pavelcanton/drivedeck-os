package tools.hulauncher.service

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.media.AudioManager
import android.media.session.MediaController
import android.os.SystemClock
import android.view.KeyEvent
import androidx.compose.runtime.Immutable
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import tools.hulauncher.domain.NavInstruction
import java.lang.ref.WeakReference

@Immutable
data class MediaState(
    val title: String = DEFAULT_TITLE,
    val artist: String = DEFAULT_ARTIST,
    val sourceLabel: String = "МЕДИА",
    val sourcePackage: String = "",
    val isPlaying: Boolean = false,
    val artwork: Bitmap? = null,
    val hasActiveSession: Boolean = false,
    val listenerConnected: Boolean = false
) {
    val isBluetoothSource: Boolean
        get() = NavMediaHub.isBluetoothPackage(sourcePackage)

    companion object {
        const val DEFAULT_TITLE = "Выберите источник звука"
        const val DEFAULT_ARTIST = "Яндекс Музыка или Bluetooth Audio"
    }
}

enum class FallbackTransportMode {
    XY_BT_BROADCAST,
    MEDIA_KEY
}

internal interface TransportControlsDelegate {
    val isAlive: Boolean
    fun play(): Boolean
    fun pause(): Boolean
    fun skipToNext(): Boolean
    fun skipToPrevious(): Boolean
}

private class ControllerTransportAdapter(controller: MediaController) : TransportControlsDelegate {
    private val ref = WeakReference(controller)
    override val isAlive: Boolean get() = ref.get() != null
    override fun play(): Boolean = ref.get()?.let { runCatching { it.transportControls.play() }.isSuccess } ?: false
    override fun pause(): Boolean = ref.get()?.let { runCatching { it.transportControls.pause() }.isSuccess } ?: false
    override fun skipToNext(): Boolean =
        ref.get()?.let { runCatching { it.transportControls.skipToNext() }.isSuccess } ?: false
    override fun skipToPrevious(): Boolean =
        ref.get()?.let { runCatching { it.transportControls.skipToPrevious() }.isSuccess } ?: false
}

/**
 * Central in-process hub for active media metadata, transport controls,
 * XYAuto Bluetooth Audio (`com.acloud.intent.play_status`) & AOSP legacy media broadcasts,
 * and Yandex Maps Turn-by-Turn navigation banners.
 *
 * Accepts optional transport/broadcast callbacks so state transitions and fallback routing
 * are 100% unit-testable on the JVM.
 */
class NavMediaHub(
    context: Context? = null,
    private val onSendBroadcast: ((String) -> Unit)? = null,
    private val onDispatchMediaKey: ((Int) -> Boolean)? = null,
    private val onLaunchPreferredMusic: (() -> Unit)? = null,
    private val onBtStartedPlaying: (() -> Unit)? = null,
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() }
) {
    private val appContext: Context? = context?.applicationContext
    private val audioManager: AudioManager? by lazy {
        appContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    }
    private val stateLock = Any()
    private var legacyReceiverRegistered = false
    private var pendingAvrcpTitle: String? = null
    private var pendingAvrcpArtist: String? = null
    private var pendingAvrcpSavedAtMs: Long = Long.MIN_VALUE

    private fun clearPendingAvrcp() {
        pendingAvrcpTitle = null
        pendingAvrcpArtist = null
        pendingAvrcpSavedAtMs = Long.MIN_VALUE
    }

    @Volatile
    private var activeTransportRef: TransportControlsDelegate? = null

    private val _media = MutableStateFlow(MediaState())
    val media: StateFlow<MediaState> = _media.asStateFlow()

    private val _nav = MutableStateFlow<NavInstruction?>(null)
    val nav: StateFlow<NavInstruction?> = _nav.asStateFlow()

    private val _navManeuverBitmap = MutableStateFlow<Bitmap?>(null)
    val navManeuverBitmap: StateFlow<Bitmap?> = _navManeuverBitmap.asStateFlow()

    @Volatile
    private var navContentIntentRef: PendingIntent? = null

    val navContentIntent: PendingIntent? get() = navContentIntentRef

    fun currentNavContentIntent(): PendingIntent? = navContentIntentRef

    private val legacyMediaReceiver = object : BroadcastReceiver() {
        @Suppress("DEPRECATION")
        override fun onReceive(context: Context?, intent: Intent?) {
            try {
                val action = intent?.action ?: return
                val extras = intent.extras
                when (action) {
                    ACTION_AVRCP_ELEMENT_ATTRIBUTES -> {
                        onAvrcpElementAttributes(
                            countRaw = extras?.get(EXTRA_AVRCP_COUNT) ?: extras?.get("COUNT"),
                            attrIdProvider = { key -> extras?.get(key) },
                            valueProvider = { key ->
                                (extras?.get(key) as? CharSequence)?.take(MAX_MEDIA_TEXT_LEN)?.toString()
                            }
                        )
                    }
                    ACTION_AVRCP_PLAYER_STATUS -> {
                        onLegacyMediaBroadcast(
                            action = action,
                            playStatusAny = extras?.get(EXTRA_AVRCP_PLAY_STATUS) ?: extras?.get("PLAY_STATUS")
                        )
                    }
                    else -> {
                        onLegacyMediaBroadcast(
                            action = action,
                            playStatusAny = extras?.get("play_status"),
                            playingAny = extras?.get("playing"),
                            track = (intent.getStringExtra("track") ?: intent.getStringExtra("title"))
                                ?.take(MAX_MEDIA_TEXT_LEN),
                            artist = intent.getStringExtra("artist")?.take(MAX_MEDIA_TEXT_LEN)
                        )
                    }
                }
            } catch (_: Throwable) {
                // Guard against malformed / BadParcelableException intents
            }
        }
    }

    fun registerLegacyMediaReceiver() {
        val ctx = appContext ?: return
        if (legacyReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(ACTION_BT_PLAY_STATUS)
            addAction(ACTION_AVRCP_ELEMENT_ATTRIBUTES)
            addAction(ACTION_AVRCP_PLAYER_STATUS)
            addAction(ACTION_AOSP_METACHANGED)
            addAction(ACTION_AOSP_PLAYSTATECHANGED)
        }
        try {
            ContextCompat.registerReceiver(ctx, legacyMediaReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
            legacyReceiverRegistered = true
        } catch (_: Throwable) {
        }
    }

    fun unregisterLegacyMediaReceiver() {
        val ctx = appContext ?: return
        if (!legacyReceiverRegistered) return
        runCatching { ctx.unregisterReceiver(legacyMediaReceiver) }
        legacyReceiverRegistered = false
    }

    fun setListenerConnected(connected: Boolean) {
        synchronized(stateLock) {
            if (!connected) {
                activeTransportRef = null
            }
            _media.update { prev ->
                if (!connected && prev.hasActiveSession) {
                    MediaState(listenerConnected = false)
                } else {
                    prev.copy(
                        listenerConnected = connected,
                        hasActiveSession = if (connected) prev.hasActiveSession else false
                    )
                }
            }
        }
    }

    fun updateMediaSession(
        controller: MediaController?,
        title: String?,
        artist: String?,
        sourcePackage: String?,
        isPlaying: Boolean,
        artwork: Bitmap?
    ) {
        updateMediaSessionInternal(
            transport = controller?.let { ControllerTransportAdapter(it) },
            hasSession = controller != null,
            title = title,
            artist = artist,
            sourcePackage = sourcePackage,
            isPlaying = isPlaying,
            artwork = artwork
        )
    }

    /**
     * Encapsulated fallback notification arbitration under [stateLock].
     * Never hijacks active or paused ROM-owned Bluetooth Audio or overrides a live MediaController.
     */
    fun onFallbackNotificationPosted(
        sourcePackage: String,
        title: String?,
        artist: String?,
        hasViableController: Boolean
    ) {
        if (hasViableController || AvrcpMediaParser.sanitizeMediaText(title) == null) return
        val notifyExternalAudio = synchronized(stateLock) {
            val cur = _media.value
            val btProtected = isBluetoothPackage(cur.sourcePackage) &&
                (cur.isPlaying || !cur.hasActiveSession)
            if (cur.hasActiveSession || btProtected) return
            applyMediaSessionLocked(
                transport = null,
                hasSession = false,
                title = title,
                artist = artist,
                sourcePackage = sourcePackage,
                isPlaying = true,
                artwork = null
            )
        }
        if (notifyExternalAudio) {
            onBtStartedPlaying?.invoke()
        }
    }

    /**
     * Clears fallback notification metadata when the tracked playback notification is dismissed,
     * without touching live MediaSessions or active Bluetooth Audio.
     */
    internal fun onFallbackNotificationRemoved(sourcePackage: String) {
        synchronized(stateLock) {
            val cur = _media.value
            if (!cur.hasActiveSession && cur.sourcePackage == sourcePackage) {
                activeTransportRef = null
                _media.update { prev -> MediaState(listenerConnected = prev.listenerConnected) }
            }
        }
    }

    /**
     * Called when an external audio source (e.g. hardware FM Radio DSP mux) takes audio focus so
     * ROM-broadcast BT / legacy media cards don't stay stuck showing "playing" simultaneously.
     */
    fun onExternalAudioTookFocus() {
        synchronized(stateLock) {
            val cur = _media.value
            if (!cur.hasActiveSession && cur.isPlaying) {
                _media.update { it.copy(isPlaying = false) }
            }
        }
    }

    internal fun updateMediaSessionInternal(
        transport: TransportControlsDelegate?,
        hasSession: Boolean,
        title: String?,
        artist: String?,
        sourcePackage: String?,
        isPlaying: Boolean,
        artwork: Bitmap?
    ) {
        val notifyExternalAudio = synchronized(stateLock) {
            applyMediaSessionLocked(
                transport = transport,
                hasSession = hasSession,
                title = title,
                artist = artist,
                sourcePackage = sourcePackage,
                isPlaying = isPlaying,
                artwork = artwork
            )
        }
        if (notifyExternalAudio) {
            onBtStartedPlaying?.invoke()
        }
    }

    private fun applyMediaSessionLocked(
        transport: TransportControlsDelegate?,
        hasSession: Boolean,
        title: String?,
        artist: String?,
        sourcePackage: String?,
        isPlaying: Boolean,
        artwork: Bitmap?
    ): Boolean {
        val pkg = sourcePackage.orEmpty()
        val normTitle = AvrcpMediaParser.sanitizeMediaText(title)
        val normArtist = AvrcpMediaParser.sanitizeMediaText(artist)

        // Guard against phantom empty / "Not Provided" com.android.bluetooth MediaBrowserService stub sessions
        // (symmetric with MediaNotificationListener.hasMeaningfulMetadata / isViableController).
        if (AvrcpMediaParser.isEmptyAospBtStub(pkg, normTitle, normArtist, isPlaying)) {
            val curPkg = _media.value.sourcePackage
            if (curPkg.isEmpty() || curPkg.equals(AOSP_BT_PACKAGE, ignoreCase = true)) {
                activeTransportRef = null
                _media.update { prev -> MediaState(listenerConnected = prev.listenerConnected) }
            }
            return false
        }

        // When all MediaSessions stop and no fallback track info is provided, reset cleanly to idle prompt
        // unless Bluetooth Audio is currently owned by a ROM broadcast (!hasActiveSession) rather than MediaSessionManager.
        if (!hasSession && normTitle == null) {
            activeTransportRef = null
            _media.update { prev ->
                if (isBluetoothPackage(prev.sourcePackage) && !prev.hasActiveSession && !prev.sourcePackage.equals(AOSP_BT_PACKAGE, ignoreCase = true)) {
                    prev.copy(hasActiveSession = false)
                } else {
                    MediaState(listenerConnected = prev.listenerConnected)
                }
            }
            return false
        }

        // Do not let a paused non-BT MediaController overwrite actively playing BT Audio
        // OR a paused ROM-owned BT Audio card (!hasActiveSession), preventing background
        // paused Yandex Music sessions from hijacking BT Audio when the driver pauses BT.
        val current = _media.value
        if (!isPlaying && !isBluetoothPackage(pkg) &&
            isBluetoothPackage(current.sourcePackage) &&
            (current.isPlaying || !current.hasActiveSession)
        ) {
            return false
        }

        activeTransportRef = transport
        val wasPlaying = current.isPlaying
        val isBtPkg = isBluetoothPackage(pkg)
        if (isBtPkg) {
            clearPendingAvrcp()
        }
        val label = resolveSourceLabel(pkg)
        _media.update { prev ->
            prev.copy(
                title = normTitle ?: if (isBtPkg) BT_DEFAULT_TITLE else MediaState.DEFAULT_TITLE,
                artist = normArtist ?: if (isBtPkg) BT_DEFAULT_ARTIST else "",
                sourceLabel = label,
                sourcePackage = pkg,
                isPlaying = isPlaying,
                artwork = artwork ?: if (pkg == prev.sourcePackage && normTitle != null && normTitle == prev.title) prev.artwork else null,
                hasActiveSession = hasSession
            )
        }
        return isPlaying && !wasPlaying
    }

    private fun canPreserveLiveBtSession(current: MediaState): Boolean =
        current.hasActiveSession &&
            isBluetoothPackage(current.sourcePackage) &&
            !(current.sourcePackage.equals(AOSP_BT_PACKAGE, ignoreCase = true) && current.title == MediaState.DEFAULT_TITLE && !current.isPlaying) &&
            activeTransportRef?.isAlive == true

    internal fun onAvrcpElementAttributes(
        countRaw: Any?,
        attrIdProvider: (String) -> Any?,
        valueProvider: (String) -> String?
    ) {
        val update = AvrcpMediaParser.parseAvrcpElementAttributes(countRaw, attrIdProvider, valueProvider) ?: return
        synchronized(stateLock) {
            val current = _media.value
            if (isBluetoothPackage(current.sourcePackage)) {
                clearPendingAvrcp()
                val preserveLiveBtSession = canPreserveLiveBtSession(current)
                if (!preserveLiveBtSession) {
                    activeTransportRef = null
                }
                _media.update { prev ->
                    val titleChanged = update.title != null && update.title != prev.title
                    val nextTitle = update.title
                        ?: if (prev.title == MediaState.DEFAULT_TITLE) BT_DEFAULT_TITLE else prev.title
                    val nextArtist = update.artist
                        ?: if (titleChanged || prev.artist.isBlank() || prev.artist == MediaState.DEFAULT_ARTIST) {
                            BT_DEFAULT_ARTIST
                        } else {
                            prev.artist
                        }
                    val nextArtwork = if (titleChanged) null else prev.artwork
                    prev.copy(
                        title = nextTitle,
                        artist = nextArtist,
                        sourceLabel = BT_DEFAULT_TITLE,
                        sourcePackage = if (preserveLiveBtSession) prev.sourcePackage else BT_PACKAGE,
                        artwork = nextArtwork,
                        hasActiveSession = preserveLiveBtSession
                    )
                }
            } else if (
                !current.hasActiveSession &&
                !current.isPlaying &&
                current.sourcePackage.isEmpty() &&
                current.title == MediaState.DEFAULT_TITLE &&
                update.title != null
            ) {
                clearPendingAvrcp()
                _media.update { prev ->
                    prev.copy(
                        title = update.title,
                        artist = update.artist ?: BT_DEFAULT_ARTIST,
                        sourceLabel = BT_DEFAULT_TITLE,
                        sourcePackage = BT_PACKAGE,
                        isPlaying = false,
                        artwork = null,
                        hasActiveSession = false
                    )
                }
            } else if (update.title != null) {
                // Cache AVRCP track metadata without hijacking non-BT source so an immediately following
                // GET_PLAYER_STATUS(PLAYING) / play_status(3) displays the real track title/artist.
                pendingAvrcpTitle = update.title
                pendingAvrcpArtist = update.artist
                pendingAvrcpSavedAtMs = clockMs()
            }
        }
    }

    internal fun onLegacyMediaBroadcast(
        action: String,
        playStatusAny: Any? = null,
        playingAny: Any? = null,
        track: String? = null,
        artist: String? = null
    ) {
        val update = AvrcpMediaParser.parseLegacyMediaBroadcast(
            action = action,
            playStatusAny = playStatusAny,
            playingAny = playingAny,
            track = track,
            artist = artist
        ) ?: return

        var notifyBtStarted = false
        synchronized(stateLock) {
            if (action == ACTION_BT_PLAY_STATUS || action == ACTION_AVRCP_PLAYER_STATUS) {
                if (update.isPlaying == true) {
                    val current = _media.value
                    val preserveLiveBtSession = canPreserveLiveBtSession(current)
                    if (!preserveLiveBtSession) {
                        // Active BT Audio takes over cleanly from any stale/paused non-BT MediaController
                        activeTransportRef = null
                    }
                    val nowMs = clockMs()
                    val ageMs = if (pendingAvrcpSavedAtMs == Long.MIN_VALUE) {
                        Long.MAX_VALUE
                    } else {
                        nowMs - pendingAvrcpSavedAtMs
                    }
                    val pendingFresh = pendingAvrcpTitle != null && ageMs in 0L..PENDING_AVRCP_TTL_MS
                    val cachedTitle = if (pendingFresh) pendingAvrcpTitle else null
                    val cachedArtist = if (pendingFresh) pendingAvrcpArtist else null
                    clearPendingAvrcp()
                    _media.update { prev ->
                        val switchingFromNonBt = !isBluetoothPackage(prev.sourcePackage)
                        val effectiveTitle = update.title ?: if (switchingFromNonBt) cachedTitle else null
                        val effectiveArtist = update.artist
                            ?: if (update.title == null && switchingFromNonBt && cachedTitle != null) cachedArtist else null
                        val titleChanged = effectiveTitle != null && effectiveTitle != prev.title
                        val nextTitle = effectiveTitle
                            ?: if (switchingFromNonBt || prev.title == MediaState.DEFAULT_TITLE) {
                                BT_DEFAULT_TITLE
                            } else {
                                prev.title
                            }
                        val nextArtist = effectiveArtist
                            ?: if (switchingFromNonBt || titleChanged || prev.artist.isBlank() || prev.artist == MediaState.DEFAULT_ARTIST) {
                                BT_DEFAULT_ARTIST
                            } else {
                                prev.artist
                            }
                        val nextArtwork = if (switchingFromNonBt || titleChanged) {
                            null
                        } else {
                            prev.artwork
                        }
                        prev.copy(
                            title = nextTitle,
                            artist = nextArtist,
                            sourceLabel = BT_DEFAULT_TITLE,
                            sourcePackage = if (preserveLiveBtSession) prev.sourcePackage else BT_PACKAGE,
                            isPlaying = true,
                            artwork = nextArtwork,
                            hasActiveSession = preserveLiveBtSession
                        )
                    }
                    notifyBtStarted = true
                } else {

                // BT paused/stopped: cleanly update when current source is BT Audio; never hijack non-BT playback
                val current = _media.value
                if (isBluetoothPackage(current.sourcePackage)) {
                    clearPendingAvrcp()
                    val preserveLiveBtSession = canPreserveLiveBtSession(current)
                    if (!preserveLiveBtSession) {
                        activeTransportRef = null
                    }
                    _media.update { prev ->
                        val titleChanged = update.title != null && update.title != prev.title
                        val nextTitle = update.title
                            ?: if (prev.title == MediaState.DEFAULT_TITLE) BT_DEFAULT_TITLE else prev.title
                        val nextArtist = update.artist
                            ?: if (titleChanged || prev.artist.isBlank() || prev.artist == MediaState.DEFAULT_ARTIST) {
                                BT_DEFAULT_ARTIST
                            } else {
                                prev.artist
                            }
                        val nextArtwork = if (titleChanged) null else prev.artwork
                        prev.copy(
                            title = nextTitle,
                            artist = nextArtist,
                            sourceLabel = BT_DEFAULT_TITLE,
                            sourcePackage = if (preserveLiveBtSession) prev.sourcePackage else BT_PACKAGE,
                            isPlaying = false,
                            artwork = nextArtwork,
                            hasActiveSession = preserveLiveBtSession
                        )
                    }
                } else if (
                    !current.hasActiveSession &&
                    !current.isPlaying &&
                    current.sourcePackage.isEmpty() &&
                    current.title == MediaState.DEFAULT_TITLE &&
                    update.title != null
                ) {
                    clearPendingAvrcp()
                    _media.update { prev ->
                        prev.copy(
                            title = update.title,
                            artist = update.artist ?: BT_DEFAULT_ARTIST,
                            sourceLabel = BT_DEFAULT_TITLE,
                            sourcePackage = BT_PACKAGE,
                            isPlaying = false,
                            artwork = null,
                            hasActiveSession = false
                        )
                    }
                }
                }
            } else {
                // Legacy AOSP broadcasts: never overwrite an active MediaSession.
                // While BT Audio owns the card, only an actively playing AOSP broadcast with track metadata may take over
                // (clearing BT sourcePackage/sourceLabel so fallback transport uses MEDIA_KEY rather than XY_BT_BROADCAST).
                val current = _media.value
                if (!current.hasActiveSession) {
                    if (!isBluetoothPackage(current.sourcePackage) || (update.isPlaying == true && update.title != null)) {
                        val wasPlaying = current.isPlaying
                        if (isBluetoothPackage(current.sourcePackage)) {
                            activeTransportRef = null
                        }
                        applyLegacyMediaUpdate(update)
                        if (update.isPlaying == true && !wasPlaying) {
                            notifyBtStarted = true
                        }
                    }
                }
            }
        }
        if (notifyBtStarted) {
            onBtStartedPlaying?.invoke()
        }
    }

    private fun applyLegacyMediaUpdate(update: LegacyMediaUpdate) {
        _media.update { prev ->
            val switchingFromBt = isBluetoothPackage(prev.sourcePackage) &&
                !isBluetoothPackage(update.sourcePackage.orEmpty())
            val pkg = update.sourcePackage ?: if (switchingFromBt) "" else prev.sourcePackage
            val label = if (pkg.isNotEmpty()) resolveSourceLabel(pkg) else "МЕДИА"
            val titleChanged = update.title != null && update.title != prev.title
            val nextTitle = update.title ?: if (switchingFromBt) MediaState.DEFAULT_TITLE else prev.title
            val nextArtist = update.artist
                ?: if (switchingFromBt || titleChanged) "" else prev.artist
            prev.copy(
                title = nextTitle,
                artist = nextArtist,
                sourceLabel = label,
                sourcePackage = pkg,
                isPlaying = update.isPlaying ?: prev.isPlaying,
                artwork = if (switchingFromBt || titleChanged) null else prev.artwork
            )
        }
    }

    internal fun hasActiveTransport(): Boolean = activeTransportRef?.isAlive == true

    fun updateNavInstruction(instruction: NavInstruction?) {
        _nav.value = instruction
        if (instruction == null) {
            _navManeuverBitmap.value = null
            navContentIntentRef = null
        }
    }

    fun updateNavExtras(maneuverBitmap: Bitmap?, contentIntent: PendingIntent?) {
        _navManeuverBitmap.value = maneuverBitmap
        navContentIntentRef = contentIntent
    }

    private fun isIdleEmpty(state: MediaState): Boolean =
        !state.hasActiveSession && !state.isPlaying && state.title == MediaState.DEFAULT_TITLE

    fun playPause() {
        val transport = activeTransportRef
        if (transport != null && transport.isAlive) {
            val handled = if (_media.value.isPlaying) transport.pause() else transport.play()
            if (handled) return
        }
        // When idle/empty (no active session, not playing), don't send raw media keys
        // that would route to ZLink's media_button_receiver — launch preferred music app instead.
        var launchPreferred = false
        var notifyResumed = false
        var fallbackPkg = ""
        var fallbackLabel = ""
        synchronized(stateLock) {
            val current = _media.value
            if (isIdleEmpty(current)) {
                launchPreferred = true
            } else {
                fallbackPkg = current.sourcePackage
                fallbackLabel = current.sourceLabel
                // Only toggle isPlaying optimistically when there IS an active source (not idle/empty)
                if (current.hasActiveSession || current.isPlaying || current.sourcePackage.isNotEmpty()) {
                    val targetPlaying = !current.isPlaying
                    _media.value = current.copy(isPlaying = targetPlaying)
                    notifyResumed = targetPlaying
                }
            }
        }
        if (launchPreferred) {
            onLaunchPreferredMusic?.invoke()
            return
        }
        dispatchFallbackTransport(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, ACTION_XY_PLAY_PAUSE, fallbackPkg, fallbackLabel)
        if (notifyResumed) {
            onBtStartedPlaying?.invoke()
        }
    }

    fun nextTrack() {
        val transport = activeTransportRef
        if (transport != null && transport.isAlive && transport.skipToNext()) return
        if (isIdleEmpty(_media.value)) {
            onLaunchPreferredMusic?.invoke()
            return
        }
        dispatchFallbackTransport(KeyEvent.KEYCODE_MEDIA_NEXT, ACTION_XY_NEXT_MEDIA)
    }

    fun previousTrack() {
        val transport = activeTransportRef
        if (transport != null && transport.isAlive && transport.skipToPrevious()) return
        if (isIdleEmpty(_media.value)) {
            onLaunchPreferredMusic?.invoke()
            return
        }
        dispatchFallbackTransport(KeyEvent.KEYCODE_MEDIA_PREVIOUS, ACTION_XY_PREV_MEDIA)
    }

    /**
     * Sends a single clean fallback command without double-dispatching both MediaKeyEvent and XYAuto broadcast
     * simultaneously (which causes double track skips when BTSuite listens to both).
     */
    private fun dispatchFallbackTransport(
        keyCode: Int,
        xyAction: String,
        sourcePackage: String = _media.value.sourcePackage,
        sourceLabel: String = _media.value.sourceLabel
    ) {
        val mode = resolveFallbackTransport(sourcePackage, sourceLabel)
        if (mode == FallbackTransportMode.XY_BT_BROADCAST) {
            sendXyBroadcast(xyAction, sourcePackage)
            return
        }

        val dispatchedKey = dispatchMediaKey(keyCode)
        if (!dispatchedKey) {
            sendXyBroadcast(xyAction, sourcePackage)
        }
    }

    private fun sendXyBroadcast(action: String, currentPkg: String = _media.value.sourcePackage) {
        val custom = onSendBroadcast
        if (custom != null) {
            custom(action)
            return
        }
        val targetPkg = if (isBluetoothPackage(currentPkg) && !currentPkg.equals(AOSP_BT_PACKAGE, ignoreCase = true)) {
            currentPkg
        } else {
            BT_PACKAGE
        }
        runCatching { appContext?.sendBroadcast(Intent(action).setPackage(targetPkg)) }
    }

    private fun dispatchMediaKey(keyCode: Int): Boolean {
        val custom = onDispatchMediaKey
        if (custom != null) {
            return custom(keyCode)
        }
        return try {
            val am = audioManager
            if (am != null) {
                val now = SystemClock.uptimeMillis()
                am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
                am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
                true
            } else {
                false
            }
        } catch (_: Exception) {
            false
        }
    }

    companion object {
        const val BT_PACKAGE = AvrcpMediaParser.BT_PACKAGE
        const val AOSP_BT_PACKAGE = AvrcpMediaParser.AOSP_BT_PACKAGE
        const val BT_DEFAULT_TITLE = "Bluetooth Audio"
        const val BT_DEFAULT_ARTIST = "Подключено по BT"
        const val ACTION_BT_PLAY_STATUS = AvrcpMediaParser.ACTION_BT_PLAY_STATUS
        const val ACTION_AVRCP_ELEMENT_ATTRIBUTES = AvrcpMediaParser.ACTION_AVRCP_ELEMENT_ATTRIBUTES
        const val ACTION_AVRCP_PLAYER_STATUS = AvrcpMediaParser.ACTION_AVRCP_PLAYER_STATUS
        const val EXTRA_AVRCP_PREFIX = AvrcpMediaParser.EXTRA_AVRCP_PREFIX
        const val EXTRA_AVRCP_COUNT = AvrcpMediaParser.EXTRA_AVRCP_COUNT
        const val EXTRA_AVRCP_PLAY_STATUS = AvrcpMediaParser.EXTRA_AVRCP_PLAY_STATUS
        const val ACTION_AOSP_METACHANGED = AvrcpMediaParser.ACTION_AOSP_METACHANGED
        const val ACTION_AOSP_PLAYSTATECHANGED = AvrcpMediaParser.ACTION_AOSP_PLAYSTATECHANGED
        const val ACTION_XY_PLAY_PAUSE = "xy.android.playpause"
        const val ACTION_XY_NEXT_MEDIA = "xy.android.nextmedia"
        const val ACTION_XY_PREV_MEDIA = "xy.android.previousmedia"
        const val MAX_MEDIA_TEXT_LEN = AvrcpMediaParser.MAX_MEDIA_TEXT_LEN
        const val MAX_AVRCP_ATTR_COUNT = AvrcpMediaParser.MAX_AVRCP_ATTR_COUNT
        const val PENDING_AVRCP_TTL_MS = 60_000L

        internal fun isBluetoothPackage(pkg: String): Boolean {
            if (pkg.isBlank()) return false
            return pkg.equals(BT_PACKAGE, ignoreCase = true) ||
                pkg.contains("bluetooth", ignoreCase = true) ||
                pkg.contains(".btmusic", ignoreCase = true) ||
                pkg.endsWith(".bt", ignoreCase = true)
        }

        internal fun resolveFallbackTransport(sourcePackage: String, sourceLabel: String): FallbackTransportMode =
            if (isBluetoothPackage(sourcePackage) || sourceLabel.equals("Bluetooth Audio", ignoreCase = true)) {
                FallbackTransportMode.XY_BT_BROADCAST
            } else {
                FallbackTransportMode.MEDIA_KEY
            }

        internal fun resolveSourceLabel(pkg: String): String = when {
            pkg.contains("yandex.music", ignoreCase = true) -> "Яндекс Музыка"
            isBluetoothPackage(pkg) -> "Bluetooth Audio"
            pkg.contains("spotify", ignoreCase = true) -> "Spotify"
            pkg.contains("vkontakte", ignoreCase = true) -> "VK Музыка"
            pkg.contains("youtube", ignoreCase = true) -> "YouTube Music"
            pkg.isNotEmpty() -> pkg.substringAfterLast('.').replaceFirstChar { it.uppercase() }
            else -> "МЕДИА"
        }
    }
}
