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
import android.util.Log
import android.view.KeyEvent
import androidx.compose.runtime.Immutable
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import tools.hulauncher.domain.NavInstruction
import java.util.concurrent.atomic.AtomicInteger

@Immutable
data class MediaState(
    val title: String = DEFAULT_TITLE,
    val artist: String = DEFAULT_ARTIST,
    val sourceLabel: String = "МЕДИА",
    val sourcePackage: String = "",
    val isPlaying: Boolean = false,
    val artwork: Bitmap? = null,
    val hasActiveSession: Boolean = false,
    val listenerConnected: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val positionUpdatedAtMonoMs: Long = 0L,
    val playbackSpeed: Float = 1f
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
    private val receiverLock = Any()
    private var legacyReceiverRegistered = false
    private val sessionTakeoverGen = AtomicInteger(0)
    internal val navHud = NavHudHub()
    private var pendingAvrcpTitle: String? = null
    private var pendingAvrcpArtist: String? = null
    private var pendingAvrcpSavedAtMs: Long = Long.MIN_VALUE

    private fun clearPendingAvrcp() {
        pendingAvrcpTitle = null
        pendingAvrcpArtist = null
        pendingAvrcpSavedAtMs = Long.MIN_VALUE
    }

    @Volatile private var activeTransportRef: TransportControlsDelegate? = null
    @Volatile private var onMediaResyncRequested: (() -> Unit)? = null

    private val _media = MutableStateFlow(MediaState())
    val media: StateFlow<MediaState> = _media.asStateFlow()

    val nav: StateFlow<NavInstruction?> get() = navHud.nav
    val navManeuverBitmap: StateFlow<Bitmap?> get() = navHud.navManeuverBitmap
    val navContentIntent: PendingIntent? get() = navHud.contentIntent
    fun currentNavContentIntent(): PendingIntent? = navHud.contentIntent

    internal fun setMediaResyncCallback(callback: (() -> Unit)?) { onMediaResyncRequested = callback }

    fun requestMediaResyncIfArtworkMissing() {
        val needs = synchronized(stateLock) { _media.value.hasActiveSession && _media.value.artwork == null }
        if (needs) onMediaResyncRequested?.invoke()
    }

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
                                AvrcpMediaParser.boundRawCharSequence(extras?.get(key) as? CharSequence)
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
                            track = resolveLegacyTrackExtra(
                                intent.getCharSequenceExtra("track"),
                                intent.getCharSequenceExtra("title")
                            ),
                            artist = AvrcpMediaParser.boundRawCharSequence(intent.getCharSequenceExtra("artist"))
                        )
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Legacy media broadcast parse failed: ${e.javaClass.simpleName}")
            }
        }
    }

    fun registerLegacyMediaReceiver() {
        val ctx = appContext ?: return
        synchronized(receiverLock) {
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
            } catch (e: Exception) {
                Log.w(TAG, "registerLegacyMediaReceiver failed: ${e.javaClass.simpleName}")
            }
        }
    }

    fun unregisterLegacyMediaReceiver() {
        val ctx = appContext ?: return
        synchronized(receiverLock) {
            if (!legacyReceiverRegistered) return
            legacyReceiverRegistered = false
            runCatching { ctx.unregisterReceiver(legacyMediaReceiver) }
        }
    }

    fun setListenerConnected(connected: Boolean) {
        synchronized(stateLock) {
            val prev = _media.value
            if (!connected) {
                val detached = activeTransportRef != null
                activeTransportRef = null
                if (detached || prev.hasActiveSession) sessionTakeoverGen.incrementAndGet()
            }
            _media.update { p ->
                if (!connected && p.hasActiveSession) {
                    MediaState(listenerConnected = false)
                } else {
                    p.copy(listenerConnected = connected, hasActiveSession = if (connected) p.hasActiveSession else false)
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
    ): Boolean = updateMediaSessionInternalAccepted(
        transport = controller?.let { ControllerTransportAdapter(it) },
        hasSession = controller != null,
        title = title,
        artist = artist,
        sourcePackage = sourcePackage,
        isPlaying = isPlaying,
        artwork = artwork
    )

    internal fun currentTakeoverGeneration(): Int = sessionTakeoverGen.get()

    /** Encapsulated fallback notification arbitration under [stateLock]; never hijacks ROM BT or live sessions. */
    fun onFallbackNotificationPosted(sourcePackage: String, title: String?, artist: String?, hasViableController: Boolean) {
        onFallbackNotificationPostedAccepted(sourcePackage, title, artist, hasViableController, isPlaying = true)
    }

    internal fun onFallbackNotificationPostedAccepted(
        sourcePackage: String,
        title: String?,
        artist: String?,
        hasViableController: Boolean,
        isPlaying: Boolean = true
    ): Boolean {
        if (hasViableController || AvrcpMediaParser.sanitizeMediaText(title) == null) return false
        val outcome = synchronized(stateLock) {
            val cur = _media.value
            val btProtected = isBluetoothPackage(cur.sourcePackage) &&
                (cur.isPlaying || !cur.hasActiveSession)
            if (cur.hasActiveSession || btProtected || (!isPlaying && isProtectedLegacyAosp(cur))) {
                return@synchronized APPLY_REJECTED
            }
            applyMediaSessionLocked(null, false, title, artist, sourcePackage, isPlaying, null)
        }
        if (outcome == APPLY_ACCEPTED_NOTIFY) onBtStartedPlaying?.invoke()
        return outcome != APPLY_REJECTED
    }

    /**
     * Clears fallback notification metadata when the tracked playback notification is dismissed,
     * without touching live MediaSessions or active Bluetooth Audio.
     */
    internal fun hasActiveLegacyMedia(): Boolean = synchronized(stateLock) { isProtectedLegacyAosp(_media.value) }

    internal fun onFallbackNotificationRemoved(sourcePackage: String) {
        synchronized(stateLock) {
            val cur = _media.value
            if (!cur.hasActiveSession && cur.sourcePackage == sourcePackage) {
                val changed = activeTransportRef != null || cur.isPlaying
                activeTransportRef = null
                if (changed) sessionTakeoverGen.incrementAndGet()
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
                _media.update {
                    it.copy(isPlaying = false, positionMs = 0L, durationMs = 0L, positionUpdatedAtMonoMs = 0L, playbackSpeed = 1f)
                }
                sessionTakeoverGen.incrementAndGet()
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
        updateMediaSessionInternalAccepted(transport, hasSession, title, artist, sourcePackage, isPlaying, artwork)
    }

    internal fun updateMediaSessionInternalAccepted(
        transport: TransportControlsDelegate?,
        hasSession: Boolean,
        title: String?,
        artist: String?,
        sourcePackage: String?,
        isPlaying: Boolean,
        artwork: Bitmap?
    ): Boolean {
        val outcome = synchronized(stateLock) {
            applyMediaSessionLocked(transport, hasSession, title, artist, sourcePackage, isPlaying, artwork)
        }
        if (outcome == APPLY_ACCEPTED_NOTIFY) onBtStartedPlaying?.invoke()
        return outcome != APPLY_REJECTED
    }

    private fun applyMediaSessionLocked(
        transport: TransportControlsDelegate?,
        hasSession: Boolean,
        title: String?,
        artist: String?,
        sourcePackage: String?,
        isPlaying: Boolean,
        artwork: Bitmap?
    ): Int {
        val pkg = sourcePackage.orEmpty()
        val normTitle = AvrcpMediaParser.sanitizeMediaText(title)
        val normArtist = AvrcpMediaParser.sanitizeMediaText(artist)
        val current = _media.value
        val preserveExistingBtAvrcp = hasSession &&
            current.hasActiveSession &&
            isBluetoothPackage(pkg) &&
            current.sourcePackage.equals(pkg, ignoreCase = true) &&
            current.title != MediaState.DEFAULT_TITLE &&
            current.title != BT_DEFAULT_TITLE
        if (AvrcpMediaParser.isEmptyAospBtStub(pkg, normTitle, normArtist, isPlaying) && !preserveExistingBtAvrcp) {
            clearIfAospBtOrEmptyLocked()
            return APPLY_REJECTED
        }
        if (!hasSession && normTitle == null) {
            clearIdleMediaSessionLocked()
            return APPLY_ACCEPTED
        }
        if (!isPlaying && !isBluetoothPackage(pkg) &&
            isBluetoothPackage(current.sourcePackage) && (current.isPlaying || !current.hasActiveSession)
        ) {
            sessionTakeoverGen.incrementAndGet()
            return APPLY_REJECTED
        }
        activeTransportRef = transport
        val isBtPkg = isBluetoothPackage(pkg)
        val (cachedAvrcpTitle, cachedAvrcpArtist) = if (isBtPkg) consumeFreshPendingAvrcpLocked() else (null to null)
        val label = resolveSourceLabel(pkg)
        _media.update { prev ->
            val preserveBtTrack = isBtPkg && normTitle == null && isBluetoothPackage(prev.sourcePackage) &&
                prev.title != MediaState.DEFAULT_TITLE && prev.title != BT_DEFAULT_TITLE
            val effTitle = normTitle ?: if (isBtPkg) (cachedAvrcpTitle ?: if (preserveBtTrack) prev.title else null) else null
            val effArtist = normArtist ?: when {
                !isBtPkg -> null
                normTitle == null && cachedAvrcpTitle != null -> cachedAvrcpArtist
                preserveBtTrack && prev.artist.isNotBlank() && prev.artist != MediaState.DEFAULT_ARTIST && prev.artist != BT_DEFAULT_ARTIST -> prev.artist
                else -> null
            }
            val nextTitle = effTitle ?: if (isBtPkg) BT_DEFAULT_TITLE else MediaState.DEFAULT_TITLE
            val nextArtist = effArtist ?: if (isBtPkg) BT_DEFAULT_ARTIST else ""
            val keepProgress = hasSession && prev.hasActiveSession && pkg == prev.sourcePackage &&
                nextTitle == prev.title && isPlaying == prev.isPlaying
            prev.copy(
                title = nextTitle,
                artist = nextArtist,
                sourceLabel = label, sourcePackage = pkg, isPlaying = isPlaying,
                artwork = artwork ?: if (pkg == prev.sourcePackage && nextTitle == prev.title && effTitle != null) prev.artwork else null,
                hasActiveSession = hasSession,
                positionMs = if (keepProgress) prev.positionMs else 0L,
                durationMs = if (keepProgress) prev.durationMs else 0L,
                positionUpdatedAtMonoMs = if (keepProgress) prev.positionUpdatedAtMonoMs else 0L,
                playbackSpeed = if (keepProgress) prev.playbackSpeed else 1f
            )
        }
        return if (isPlaying && (!current.isPlaying || pkg != current.sourcePackage)) APPLY_ACCEPTED_NOTIFY else APPLY_ACCEPTED
    }

    private fun isProtectedLegacyAosp(state: MediaState): Boolean =
        !state.hasActiveSession && state.sourcePackage.isEmpty() && state.isPlaying && state.title != MediaState.DEFAULT_TITLE

    private fun clearIfAospBtOrEmptyLocked() {
        val cur = _media.value
        if (isProtectedLegacyAosp(cur)) return
        val curPkg = cur.sourcePackage
        if (curPkg.isEmpty() || curPkg.equals(AOSP_BT_PACKAGE, ignoreCase = true)) {
            if (activeTransportRef != null || cur.isPlaying || cur.hasActiveSession) sessionTakeoverGen.incrementAndGet()
            activeTransportRef = null
            _media.update { prev -> MediaState(listenerConnected = prev.listenerConnected) }
        }
    }

    private fun clearIdleMediaSessionLocked() {
        val cur = _media.value
        if (isProtectedLegacyAosp(cur)) return
        val hadTransport = activeTransportRef != null
        activeTransportRef = null
        val keepRomBt = isBluetoothPackage(cur.sourcePackage) && !cur.hasActiveSession && !cur.sourcePackage.equals(AOSP_BT_PACKAGE, ignoreCase = true)
        if (hadTransport || cur.hasActiveSession || (!keepRomBt && cur.isPlaying)) sessionTakeoverGen.incrementAndGet()
        _media.update { prev ->
            if (keepRomBt) {
                prev.copy(hasActiveSession = false, positionMs = 0L, durationMs = 0L, positionUpdatedAtMonoMs = 0L, playbackSpeed = 1f)
            } else MediaState(listenerConnected = prev.listenerConnected)
        }
    }

    private fun canPreserveLiveBtSession(current: MediaState): Boolean =
        current.hasActiveSession &&
            isBluetoothPackage(current.sourcePackage) &&
            !(current.sourcePackage.equals(AOSP_BT_PACKAGE, ignoreCase = true) && current.title == MediaState.DEFAULT_TITLE && !current.isPlaying) &&
            activeTransportRef?.isAlive == true

    private fun applyBtMetadataLocked(
        current: MediaState,
        title: String?,
        artist: String?,
        isPlayingOverride: Boolean?
    ): Boolean {
        if (isBluetoothPackage(current.sourcePackage)) {
            clearPendingAvrcp()
            val preserveLiveBtSession = canPreserveLiveBtSession(current)
            val detached = !preserveLiveBtSession && (activeTransportRef != null || current.hasActiveSession)
            if (!preserveLiveBtSession) activeTransportRef = null
            val nextPlaying = isPlayingOverride ?: current.isPlaying
            if (detached || nextPlaying != current.isPlaying) sessionTakeoverGen.incrementAndGet()
            _media.update { prev ->
                val titleChanged = title != null && title != prev.title
                val nextTitle = title ?: if (prev.title == MediaState.DEFAULT_TITLE) BT_DEFAULT_TITLE else prev.title
                val nextArtist = artist
                    ?: if (titleChanged || prev.artist.isBlank() || prev.artist == MediaState.DEFAULT_ARTIST) {
                        BT_DEFAULT_ARTIST
                    } else {
                        prev.artist
                    }
                val keepProgress = preserveLiveBtSession && !titleChanged &&
                    (isPlayingOverride == null || isPlayingOverride == prev.isPlaying)
                prev.copy(
                    title = nextTitle,
                    artist = nextArtist,
                    sourceLabel = BT_DEFAULT_TITLE,
                    sourcePackage = if (preserveLiveBtSession) prev.sourcePackage else BT_PACKAGE,
                    isPlaying = isPlayingOverride ?: prev.isPlaying,
                    artwork = if (titleChanged) null else prev.artwork,
                    hasActiveSession = preserveLiveBtSession,
                    positionMs = if (keepProgress) prev.positionMs else 0L,
                    durationMs = if (keepProgress) prev.durationMs else 0L,
                    positionUpdatedAtMonoMs = if (keepProgress) prev.positionUpdatedAtMonoMs else 0L,
                    playbackSpeed = if (keepProgress) prev.playbackSpeed else 1f
                )
            }
            return true
        }
        if (!current.hasActiveSession && !current.isPlaying &&
            current.sourcePackage.isEmpty() && current.title == MediaState.DEFAULT_TITLE && title != null
        ) {
            clearPendingAvrcp()
            _media.update { prev ->
                prev.copy(
                    title = title,
                    artist = artist ?: BT_DEFAULT_ARTIST,
                    sourceLabel = BT_DEFAULT_TITLE,
                    sourcePackage = BT_PACKAGE,
                    isPlaying = false,
                    artwork = null,
                    hasActiveSession = false,
                    positionMs = 0L, durationMs = 0L, positionUpdatedAtMonoMs = 0L, playbackSpeed = 1f
                )
            }
            return true
        }
        return false
    }

    internal fun onAvrcpElementAttributes(
        countRaw: Any?,
        attrIdProvider: (String) -> Any?,
        valueProvider: (String) -> String?
    ) {
        val update = AvrcpMediaParser.parseAvrcpElementAttributes(countRaw, attrIdProvider, valueProvider) ?: return
        synchronized(stateLock) {
            val applied = applyBtMetadataLocked(_media.value, update.title, update.artist, isPlayingOverride = null)
            if (!applied && update.title != null) {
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
        val update = AvrcpMediaParser.parseLegacyMediaBroadcast(action, playStatusAny, playingAny, track, artist) ?: return
        val notifyBtStarted = synchronized(stateLock) {
            if (action == ACTION_BT_PLAY_STATUS || action == ACTION_AVRCP_PLAYER_STATUS) {
                handleBtStatusBroadcastLocked(update)
            } else {
                handleLegacyAospBroadcastLocked(update)
            }
        }
        if (notifyBtStarted) onBtStartedPlaying?.invoke()
    }

    private fun consumeFreshPendingAvrcpLocked(): Pair<String?, String?> {
        val ageMs = if (pendingAvrcpSavedAtMs == Long.MIN_VALUE) Long.MAX_VALUE else clockMs() - pendingAvrcpSavedAtMs
        val fresh = pendingAvrcpTitle != null && ageMs in 0L..PENDING_AVRCP_TTL_MS
        val cached = if (fresh) pendingAvrcpTitle to pendingAvrcpArtist else null to null
        clearPendingAvrcp()
        return cached
    }

    private fun handleBtStatusBroadcastLocked(update: LegacyMediaUpdate): Boolean {
        if (update.isPlaying != true) {
            applyBtMetadataLocked(_media.value, update.title, update.artist, isPlayingOverride = false)
            return false
        }
        val current = _media.value
        val preserveLiveBt = canPreserveLiveBtSession(current)
        if (!preserveLiveBt) {
            activeTransportRef = null
            sessionTakeoverGen.incrementAndGet()
        } else if (!current.isPlaying) {
            sessionTakeoverGen.incrementAndGet()
        }
        val (cachedTitle, cachedArtist) = consumeFreshPendingAvrcpLocked()
        _media.update { prev ->
            val switchingFromNonBt = !isBluetoothPackage(prev.sourcePackage)
            val effTitle = update.title ?: if (switchingFromNonBt) cachedTitle else null
            val effArtist = update.artist ?: if (update.title == null && switchingFromNonBt && cachedTitle != null) cachedArtist else null
            val titleChanged = effTitle != null && effTitle != prev.title
            val nextTitle = effTitle ?: if (switchingFromNonBt || prev.title == MediaState.DEFAULT_TITLE) BT_DEFAULT_TITLE else prev.title
            val nextArtist = effArtist ?: if (switchingFromNonBt || titleChanged || prev.artist.isBlank() || prev.artist == MediaState.DEFAULT_ARTIST) {
                BT_DEFAULT_ARTIST
            } else prev.artist
            val keepProgress = preserveLiveBt && !switchingFromNonBt && !titleChanged && prev.isPlaying
            prev.copy(
                title = nextTitle, artist = nextArtist, sourceLabel = BT_DEFAULT_TITLE,
                sourcePackage = if (preserveLiveBt) prev.sourcePackage else BT_PACKAGE,
                isPlaying = true, artwork = if (switchingFromNonBt || titleChanged) null else prev.artwork,
                hasActiveSession = preserveLiveBt,
                positionMs = if (keepProgress) prev.positionMs else 0L,
                durationMs = if (keepProgress) prev.durationMs else 0L,
                positionUpdatedAtMonoMs = if (keepProgress) prev.positionUpdatedAtMonoMs else 0L,
                playbackSpeed = if (keepProgress) prev.playbackSpeed else 1f
            )
        }
        return !current.isPlaying || !isBluetoothPackage(current.sourcePackage)
    }

    private fun handleLegacyAospBroadcastLocked(update: LegacyMediaUpdate): Boolean {
        val current = _media.value
        if (current.hasActiveSession) return false
        val targetPkg = update.sourcePackage ?: ""
        if (update.title == null && (isIdleEmpty(current) || current.sourcePackage != targetPkg)) return false
        val currentIsBt = isBluetoothPackage(current.sourcePackage)
        if (currentIsBt && !(update.isPlaying == true && update.title != null)) return false
        if (currentIsBt) {
            activeTransportRef = null
            sessionTakeoverGen.incrementAndGet()
        } else if (update.isPlaying != null && update.isPlaying != current.isPlaying) {
            sessionTakeoverGen.incrementAndGet()
        }
        applyLegacyMediaUpdate(update)
        return update.isPlaying == true && !current.isPlaying
    }

    private fun applyLegacyMediaUpdate(update: LegacyMediaUpdate) {
        _media.update { prev ->
            val pkg = update.sourcePackage ?: ""
            val switchingSource = prev.sourcePackage != pkg
            val label = if (pkg.isNotEmpty()) resolveSourceLabel(pkg) else "МЕДИА"
            val titleChanged = update.title != null && update.title != prev.title
            val nextTitle = update.title ?: if (switchingSource) MediaState.DEFAULT_TITLE else prev.title
            val nextArtist = update.artist
                ?: if (switchingSource || titleChanged) "" else prev.artist
            prev.copy(
                title = nextTitle,
                artist = nextArtist,
                sourceLabel = label,
                sourcePackage = pkg,
                isPlaying = update.isPlaying ?: prev.isPlaying,
                artwork = if (switchingSource || titleChanged) null else prev.artwork,
                positionMs = 0L, durationMs = 0L, positionUpdatedAtMonoMs = 0L, playbackSpeed = 1f
            )
        }
    }

    internal fun hasActiveTransport(): Boolean = activeTransportRef?.isAlive == true

    fun updateNav(instruction: NavInstruction?, maneuverBitmap: Bitmap?, contentIntent: PendingIntent?) {
        navHud.updateWithEpoch(instruction, maneuverBitmap, contentIntent)
    }

    internal fun updateNavWithEpoch(instruction: NavInstruction?, maneuverBitmap: Bitmap?, contentIntent: PendingIntent?): Long =
        navHud.updateWithEpoch(instruction, maneuverBitmap, contentIntent)

    internal fun updateNavPreservingBitmapWithEpoch(instruction: NavInstruction, contentIntent: PendingIntent?): Long =
        navHud.updatePreservingBitmapWithEpoch(instruction, contentIntent)

    fun updateNavInstruction(instruction: NavInstruction?) = navHud.updateInstruction(instruction)

    fun updateNavExtras(maneuverBitmap: Bitmap?, contentIntent: PendingIntent?) =
        navHud.updateExtras(maneuverBitmap, contentIntent)

    fun updateNavExtras(expectedEpoch: Long, maneuverBitmap: Bitmap?, contentIntent: PendingIntent?): Boolean =
        navHud.updateExtras(expectedEpoch, maneuverBitmap, contentIntent)

    internal fun trimBitmaps() {
        synchronized(stateLock) {
            _media.update { if (it.artwork != null) it.copy(artwork = null) else it }
            sessionTakeoverGen.incrementAndGet()
        }
        navHud.trimBitmap()
    }

    private fun isIdleEmpty(state: MediaState): Boolean =
        !state.hasActiveSession && !state.isPlaying && state.title == MediaState.DEFAULT_TITLE

    private fun clearDeadTransportIfMatches(transport: TransportControlsDelegate) {
        if (transport.isAlive) return
        synchronized(stateLock) {
            if (activeTransportRef === transport) {
                activeTransportRef = null
                _media.update {
                    it.copy(
                        hasActiveSession = false,
                        positionMs = 0L, durationMs = 0L, positionUpdatedAtMonoMs = 0L, playbackSpeed = 1f
                    )
                }
                sessionTakeoverGen.incrementAndGet()
            }
        }
    }

    fun playPause() {
        val (transport, wasPlayingSnap) = synchronized(stateLock) { activeTransportRef to _media.value.isPlaying }
        if (transport != null && transport.isAlive) {
            val handled = if (wasPlayingSnap) transport.pause() else transport.play()
            if (handled) return
            clearDeadTransportIfMatches(transport)
        } else if (transport != null) {
            clearDeadTransportIfMatches(transport)
        }
        val snapshot = synchronized(stateLock) {
            val current = _media.value
            if (isIdleEmpty(current)) null else current to activeTransportRef
        }
        if (snapshot == null) {
            onLaunchPreferredMusic?.invoke()
            return
        }
        val (snapState, snapTransport) = snapshot
        val dispatched = dispatchFallbackTransport(
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, ACTION_XY_PLAY_PAUSE, snapState.sourcePackage, snapState.sourceLabel
        )
        if (!dispatched) return
        val notifyResumed = synchronized(stateLock) {
            val cur = _media.value
            if (isIdleEmpty(cur) || cur.isPlaying != snapState.isPlaying ||
                cur.sourcePackage != snapState.sourcePackage || cur.sourceLabel != snapState.sourceLabel ||
                cur.hasActiveSession != snapState.hasActiveSession || activeTransportRef !== snapTransport ||
                (cur.sourcePackage.isEmpty() && cur.title != snapState.title)
            ) return@synchronized false
            val targetPlaying = !cur.isPlaying
            _media.value = cur.copy(
                isPlaying = targetPlaying,
                positionMs = 0L, durationMs = 0L, positionUpdatedAtMonoMs = 0L, playbackSpeed = 1f
            )
            sessionTakeoverGen.incrementAndGet()
            targetPlaying
        }
        if (notifyResumed) onBtStartedPlaying?.invoke()
    }

    fun nextTrack() = dispatchSkip(forward = true)

    fun previousTrack() = dispatchSkip(forward = false)

    fun updateMediaPlaybackProgress(
        positionMs: Long,
        durationMs: Long,
        monoMs: Long = clockMs(),
        playbackSpeed: Float = 1f,
        expectedTakeoverGen: Int? = null,
        expectedSourcePackage: String? = null
    ): Boolean {
        val safeDur = durationMs.coerceAtLeast(0L)
        val safePos = positionMs.coerceAtLeast(0L).let { if (safeDur > 0L) it.coerceAtMost(safeDur) else it }
        val safeSpeed = if (playbackSpeed.isFinite() && playbackSpeed > 0f) playbackSpeed.coerceIn(0.25f, 4f) else 1f
        return synchronized(stateLock) {
            val cur = _media.value
            if (!cur.hasActiveSession) return@synchronized false
            if (expectedTakeoverGen != null && expectedTakeoverGen != sessionTakeoverGen.get()) return@synchronized false
            if (expectedSourcePackage != null && expectedSourcePackage != cur.sourcePackage) return@synchronized false
            _media.value = cur.copy(
                positionMs = safePos, durationMs = safeDur,
                positionUpdatedAtMonoMs = monoMs, playbackSpeed = safeSpeed
            )
            true
        }
    }

    internal fun updateMediaArtworkIfCurrent(
        expectedTakeoverGen: Int,
        expectedPkg: String,
        expectedTitle: String?,
        artwork: Bitmap?
    ): Boolean = synchronized(stateLock) {
        val cur = _media.value
        if (!cur.hasActiveSession || expectedTakeoverGen != sessionTakeoverGen.get() || cur.sourcePackage != expectedPkg) {
            return@synchronized false
        }
        val normExpected = AvrcpMediaParser.sanitizeMediaText(expectedTitle)
        if (normExpected != null && cur.title != normExpected) return@synchronized false
        _media.value = cur.copy(artwork = artwork)
        true
    }

    private fun dispatchSkip(forward: Boolean) {
        val transport = synchronized(stateLock) { activeTransportRef }
        if (transport != null && transport.isAlive) {
            if (if (forward) transport.skipToNext() else transport.skipToPrevious()) return
            clearDeadTransportIfMatches(transport)
        } else if (transport != null) {
            clearDeadTransportIfMatches(transport)
        }
        val latest = synchronized(stateLock) { _media.value }
        if (isIdleEmpty(latest)) { onLaunchPreferredMusic?.invoke(); return }
        dispatchFallbackTransport(
            if (forward) KeyEvent.KEYCODE_MEDIA_NEXT else KeyEvent.KEYCODE_MEDIA_PREVIOUS,
            if (forward) ACTION_XY_NEXT_MEDIA else ACTION_XY_PREV_MEDIA, latest.sourcePackage, latest.sourceLabel
        )
    }

    private fun dispatchFallbackTransport(
        keyCode: Int, xyAction: String, sourcePackage: String = _media.value.sourcePackage, sourceLabel: String = _media.value.sourceLabel
    ): Boolean = if (resolveFallbackTransport(sourcePackage, sourceLabel) == FallbackTransportMode.XY_BT_BROADCAST) {
        sendXyBroadcast(xyAction, sourcePackage)
    } else dispatchMediaKey(keyCode) || sendXyBroadcast(xyAction, sourcePackage)

    private fun sendXyBroadcast(action: String, currentPkg: String = _media.value.sourcePackage): Boolean {
        onSendBroadcast?.let { it(action); return true }
        val ctx = appContext ?: return false
        val targetPkg = if (isBluetoothPackage(currentPkg) && !currentPkg.equals(AOSP_BT_PACKAGE, ignoreCase = true)) currentPkg else BT_PACKAGE
        return runCatching { ctx.sendBroadcast(Intent(action).setPackage(targetPkg)); true }.getOrDefault(false)
    }

    private fun dispatchMediaKey(keyCode: Int): Boolean {
        onDispatchMediaKey?.let { return it(keyCode) }
        return runCatching {
            val am = audioManager ?: return@runCatching false
            val now = SystemClock.uptimeMillis()
            am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
            am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
            true
        }.getOrDefault(false)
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

        private const val APPLY_REJECTED = 0
        private const val APPLY_ACCEPTED = 1
        private const val APPLY_ACCEPTED_NOTIFY = 2

        private const val TAG = "NavMediaHub"

        internal fun resolveLegacyTrackExtra(rawTrack: CharSequence?, rawTitle: CharSequence?): String? =
            AvrcpMediaParser.firstMeaningfulText(
                AvrcpMediaParser.boundRawCharSequence(rawTrack),
                AvrcpMediaParser.boundRawCharSequence(rawTitle)
            )

        internal fun isBluetoothPackage(pkg: String): Boolean = isBluetoothMediaPackage(pkg)

        internal fun resolveFallbackTransport(sourcePackage: String, sourceLabel: String): FallbackTransportMode =
            if (isBluetoothPackage(sourcePackage) || sourceLabel.equals("Bluetooth Audio", ignoreCase = true)) {
                FallbackTransportMode.XY_BT_BROADCAST
            } else {
                FallbackTransportMode.MEDIA_KEY
            }

        internal fun resolveSourceLabel(pkg: String): String = resolveMediaSourceLabel(pkg)
    }
}
