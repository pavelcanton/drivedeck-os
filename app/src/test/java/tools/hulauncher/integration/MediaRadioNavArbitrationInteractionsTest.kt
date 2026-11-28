package tools.hulauncher.integration

import android.app.Notification
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.media.session.PlaybackState
import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.data.PrefsStore
import tools.hulauncher.domain.FmRadioPresets
import tools.hulauncher.domain.KemerovoFmDirectory
import tools.hulauncher.domain.NavParseResult
import tools.hulauncher.domain.YandexNavParser
import tools.hulauncher.service.FallbackTransportMode
import tools.hulauncher.service.MediaNotificationListener
import tools.hulauncher.service.MediaState
import tools.hulauncher.service.NavMediaHub
import tools.hulauncher.service.RadioController
import tools.hulauncher.service.RadioServiceCommand
import tools.hulauncher.service.RadioSyncBroadcast
import tools.hulauncher.service.RadioTerminateBroadcast
import tools.hulauncher.service.TransportControlsDelegate
import java.io.File
import java.nio.file.Files
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class MediaRadioNavArbitrationInteractionsTest {

    private class InMemorySharedPreferences : SharedPreferences {
        private val lock = ReentrantLock()
        private val store = LinkedHashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = lock.withLock { HashMap(store) }
        override fun getString(key: String?, defValue: String?): String? = lock.withLock {
            if (key == null || !store.containsKey(key)) defValue else (store[key] as? String ?: defValue)
        }
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = lock.withLock {
            if (key == null || !store.containsKey(key)) defValues else (store[key] as? Set<String>)?.toMutableSet() ?: defValues
        }
        override fun getInt(key: String?, defValue: Int): Int = lock.withLock {
            if (key == null || !store.containsKey(key)) defValue else (store[key] as? Int ?: defValue)
        }
        override fun getLong(key: String?, defValue: Long): Long = lock.withLock {
            if (key == null || !store.containsKey(key)) defValue else (store[key] as? Long ?: defValue)
        }
        override fun getFloat(key: String?, defValue: Float): Float = lock.withLock {
            if (key == null || !store.containsKey(key)) defValue else (store[key] as? Float ?: defValue)
        }
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = lock.withLock {
            if (key == null || !store.containsKey(key)) defValue else (store[key] as? Boolean ?: defValue)
        }
        override fun contains(key: String?): Boolean = lock.withLock { key != null && store.containsKey(key) }
        override fun edit(): SharedPreferences.Editor = EditorImpl()
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        private inner class EditorImpl : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private val removals = LinkedHashSet<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
                if (key != null) if (value == null) removals += key else { pending[key] = value; removals -= key }
            }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
                if (key != null) if (values == null) removals += key else { pending[key] = values.toSet(); removals -= key }
            }
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
                if (key != null) { pending[key] = value; removals -= key }
            }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
                if (key != null) { pending[key] = value; removals -= key }
            }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
                if (key != null) { pending[key] = value; removals -= key }
            }
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
                if (key != null) { pending[key] = value; removals -= key }
            }
            override fun remove(key: String?): SharedPreferences.Editor = apply {
                if (key != null) { pending.remove(key); removals += key }
            }
            override fun clear(): SharedPreferences.Editor = apply { clearAll = true; pending.clear(); removals.clear() }
            override fun commit(): Boolean { flush(); return true }
            override fun apply() { flush() }
            private fun flush() = lock.withLock {
                if (clearAll) store.clear()
                for (k in removals) store.remove(k)
                for ((k, v) in pending) store[k] = v
            }
        }
    }

    private class FakePrefsContext(
        private val prefs: SharedPreferences,
        private val filesRoot: File
    ) : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
        override fun getFilesDir(): File = filesRoot
        override fun getCacheDir(): File = filesRoot
    }

    private class FakeTransportDelegate(
        override var isAlive: Boolean = true,
        private val succeed: Boolean = true
    ) : TransportControlsDelegate {
        val actions = mutableListOf<String>()
        override fun play(): Boolean { actions += "play"; return succeed }
        override fun pause(): Boolean { actions += "pause"; return succeed }
        override fun skipToNext(): Boolean { actions += "next"; return succeed }
        override fun skipToPrevious(): Boolean { actions += "prev"; return succeed }
    }

    // =========================================================================
    // A. Upgraded YandexNavParser (extraLines, 4 packages, finish) -> NavMediaHub
    // =========================================================================

    @Test
    fun yandexNavMultiLineExtrasFlowIntoHubAndExactKeyRemovalArbitration() {
        val hub = NavMediaHub()
        val parsed = YandexNavParser.parse(
            packageName = "ru.yandex.yandexmaps",
            title = "350 м • Поверните направо",
            text = "проспект Ленина",
            subText = null,
            extraLines = listOf("Осталось 12,4 км • 18 мин • 19:45")
        )
        assertTrue(parsed is NavParseResult.Maneuver)
        val inst = (parsed as NavParseResult.Maneuver).instruction
        assertEquals("↱", inst.icon)
        assertEquals("350 м", inst.distance)
        assertEquals("12,4 км", inst.remainingDistance)
        assertEquals("18 мин", inst.remainingTime)
        assertEquals("19:45", inst.arrivalTime)

        val activeNavKey = "0|ru.yandex.yandexmaps|101|nav_tbt|10085"
        hub.updateNavInstruction(inst)
        hub.updateNavExtras(null, null)
        assertEquals(inst, hub.nav.value)

        // Removing an unrelated Yandex notification MUST NOT clear active HUD
        assertFalse(YandexNavParser.shouldClearOnNotificationRemoved(activeNavKey, "0|ru.yandex.yandexmaps|999|promo|10085"))
        assertNotNull(hub.nav.value)

        // Removing the exact tracked key clears instruction and extras
        assertTrue(YandexNavParser.shouldClearOnNotificationRemoved(activeNavKey, activeNavKey))
        hub.updateNavInstruction(null)
        assertNull(hub.nav.value)
        assertNull(hub.navManeuverBitmap.value)
        assertNull(hub.currentNavContentIntent())
    }

    @Test
    fun allFourNavPackagesUnicodeSpacesStreetImmunityAndRouteFinishClearHub() {
        val hub = NavMediaHub()
        val cases = listOf(
            Triple("ru.yandex.yandexmaps", "500\u00A0м", "Поверните налево на ул. Кольцевая") to "↰",
            Triple("ru.yandex.yandexnavi", "1,2\u202Fкм", "Съезд на круговом движении") to "⟲",
            Triple("ru.dublgis.dgismobile", "200\u2009м", "Держитесь правее на ул. Погодаева") to "↗",
            Triple("com.google.android.apps.maps", "400 m", "Turn right onto Sovetsky Ave") to "↱"
        )
        for ((input, expectedIcon) in cases) {
            val res = YandexNavParser.parse(input.first, input.second, input.third, subText = "12 мин")
            assertTrue("Expected Maneuver for ${input.first}", res is NavParseResult.Maneuver)
            val inst = (res as NavParseResult.Maneuver).instruction
            assertEquals("Wrong icon for ${input.first}", expectedIcon, inst.icon)
            assertEquals(input.first, inst.sourcePackage)
            hub.updateNavInstruction(inst)
            assertEquals(inst, hub.nav.value)
        }

        // Route finish notification clears HUD cleanly
        val finish = YandexNavParser.parse("ru.yandex.yandexmaps", "Вы прибыли", "Точка назначения справа")
        assertEquals(NavParseResult.RouteFinished, finish)
        hub.updateNavInstruction(null)
        assertNull(hub.nav.value)
    }

    @Test
    fun navSpamAndBackgroundNotificationsNeverOverwriteActiveNavInHub() {
        val hub = NavMediaHub()
        val initial = (YandexNavParser.parse("ru.yandex.yandexmaps", "600 м", "Прямо по пр. Советский") as NavParseResult.Maneuver).instruction
        hub.updateNavInstruction(initial)

        val spamCandidates = listOf(
            Triple("ru.yandex.yandexmaps", "Яндекс Карты работают в фоне", "Нажмите чтобы открыть"),
            Triple("ru.yandex.yandexnavi", "Скидка на заправку 10%", "Яндекс Заправки рядом"),
            Triple("ru.yandex.yandexmaps", "Погода в Кемерово", "Облачно +2°"),
            Triple("com.unknown.app", "300 м направо", "Not a nav app")
        )
        for ((pkg, title, text) in spamCandidates) {
            assertEquals(NavParseResult.Ignored, YandexNavParser.parse(pkg, title, text))
        }
        assertEquals(initial, hub.nav.value)
    }

    @Test
    fun navExtrasStayIsolatedUntilInstructionNullAutoClears() {
        val hub = NavMediaHub()
        val inst = (YandexNavParser.parse("ru.yandex.yandexnavi", "150 м", "Разворот") as NavParseResult.Maneuver).instruction
        hub.updateNavInstruction(inst)
        hub.updateNavExtras(maneuverBitmap = null, contentIntent = null)
        assertEquals("↶", hub.nav.value?.icon)
        assertNull(hub.navManeuverBitmap.value)
        assertNull(hub.navContentIntent)

        // Repeated null clear is idempotent
        hub.updateNavInstruction(null)
        hub.updateNavInstruction(null)
        assertNull(hub.nav.value)
        assertNull(hub.navManeuverBitmap.value)
        assertNull(hub.currentNavContentIntent())
    }

    // =========================================================================
    // B. Mutual Audio-Focus Handoff (NavMediaHub <-> RadioController, [HIGH-2])
    // =========================================================================

    @Test
    fun mutualAudioFocusHandoffBetweenBtAvrcpAndHardwareFmRadio() {
        val dispatchedCmds = mutableListOf<RadioServiceCommand>()
        val terminated = mutableListOf<RadioTerminateBroadcast>()
        var clock = 10_000L

        lateinit var radio: RadioController
        val hub = NavMediaHub(
            onBtStartedPlaying = { radio.onExternalAudioTookFocus() },
            clockMs = { clock }
        )
        radio = RadioController(
            initialFreqTenths = 1023,
            onDispatchCommand = { dispatchedCmds += it },
            onStartedPlaying = { hub.onExternalAudioTookFocus() },
            clockMs = { clock },
            onTerminateBroadcast = { terminated += it }
        )

        // 1. BT AVRCP starts playing -> terminates potentially-alive OEM FM Radio
        hub.onAvrcpElementAttributes(
            countRaw = 2,
            attrIdProvider = { k -> when (k) { "${NavMediaHub.EXTRA_AVRCP_PREFIX}ATTRIBUTE_ID_0" -> 1; "${NavMediaHub.EXTRA_AVRCP_PREFIX}ATTRIBUTE_ID_1" -> 2; else -> null } },
            valueProvider = { k -> when (k) { "${NavMediaHub.EXTRA_AVRCP_PREFIX}VALUE_0" -> "Группа крови"; "${NavMediaHub.EXTRA_AVRCP_PREFIX}VALUE_1" -> "Кино"; else -> null } }
        )
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_AVRCP_PLAYER_STATUS, playStatusAny = 1)
        assertTrue(hub.media.value.isPlaying)
        assertEquals("Группа крови", hub.media.value.title)
        assertEquals(2, terminated.size)
        assertEquals(RadioController.ACTION_MAINUI_UPDATE, terminated[0].action)
        assertEquals(RadioController.ACTION_FM_QUIT, terminated[1].action)

        // 2. Driver taps Play on FM Radio after settle window -> FM starts, BT card flips to paused
        clock += 1_000L
        dispatchedCmds.clear()
        radio.togglePlayMute()
        assertTrue(radio.state.value.isPlaying)
        assertEquals(listOf(RadioController.buildPlayToggleCommand(true)), dispatchedCmds)
        assertFalse("BT card must pause when FM takes audio focus", hub.media.value.isPlaying)

        // 3. BT resumes -> Radio mutes and sends KillAppSync + xy.fmradio.quit again
        clock += 1_000L
        terminated.clear()
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 3)
        assertTrue(hub.media.value.isPlaying)
        assertFalse(radio.state.value.isPlaying)
        assertEquals(2, terminated.size)
        assertEquals(
            listOf(RadioController.CMD_KILL_APP_SYNC, "", RadioController.KILL_APP_TARGET_EXTRADIO),
            terminated[0].extrasValues
        )
    }

    @Test
    fun high2MutedSeekUpPrependsPlayToggleWhilePlayingSeekDownDispatchesStepOnlyAndFallsBack() {
        val cmds = mutableListOf<RadioServiceCommand>()
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        var hubFocusLostCount = 0
        val hub = NavMediaHub()
        // Put BT into playing state so we verify onStartedPlaying pauses it
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 1, track = "Track A")
        assertTrue(hub.media.value.isPlaying)

        val radio = RadioController(
            initialFreqTenths = 1023,
            initialPresetsTenths = listOf(1018, 1023, 1043, 1058),
            onDispatchCommand = { cmds += it },
            onStartedPlaying = {
                hubFocusLostCount++
                hub.onExternalAudioTookFocus()
            },
            scheduler = { delayMs, block -> scheduled += delayMs to block },
            clockMs = { 5_000L }
        )

        // [HIGH-2]: Seeking while MUTED must prepend isplay=1 before ACTION_FM_NEXT
        radio.seekUp()
        assertEquals(
            listOf(
                RadioController.buildPlayToggleCommand(true),
                RadioController.buildSavedStationStepCommand(next = true)
            ),
            cmds
        )
        assertTrue(radio.state.value.isPlaying)
        assertFalse(hub.media.value.isPlaying)
        assertEquals(1, hubFocusLostCount)

        // Simulate OEM silent on frd -> 450 ms fallback fires and tunes to next preset (1043)
        assertEquals(1, scheduled.size)
        assertEquals(RadioController.SAVED_STEP_FALLBACK_MS, scheduled[0].first)
        cmds.clear()
        scheduled[0].second.invoke()
        assertEquals(1043, radio.state.value.freqTenths)
        assertEquals(listOf(RadioController.buildSetFreqCommand(1043)), cmds)

        // Seeking while ALREADY PLAYING must dispatch ONLY step command (no redundant isplay=1)
        cmds.clear()
        radio.seekDown()
        assertEquals(listOf(RadioController.buildSavedStationStepCommand(next = false)), cmds)
    }

    @Test
    fun rapidMuteThenPlayDefersDuringSettleWindowAndCancelsIfExternalAudioTakesFocus() {
        val cmds = mutableListOf<RadioServiceCommand>()
        val terminated = mutableListOf<RadioTerminateBroadcast>()
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        var clock = 20_000L

        val radio = RadioController(
            initialFreqTenths = 1023,
            onDispatchCommand = { cmds += it },
            scheduler = { d, fn -> scheduled += d to fn },
            clockMs = { clock },
            onTerminateBroadcast = { terminated += it }
        )

        // Start playing, then mute -> starts 350 ms TERMINATE_SETTLE_MS window
        radio.togglePlayMute()
        assertTrue(radio.state.value.isPlaying)
        clock += 500L
        radio.togglePlayMute()
        assertFalse(radio.state.value.isPlaying)
        assertEquals(2, terminated.size)

        // Immediately press Play 100 ms later -> deferred by 250 ms, NOT dispatched immediately
        clock += 100L
        cmds.clear()
        radio.togglePlayMute()
        assertTrue(cmds.isEmpty())
        assertEquals(1, scheduled.size)
        assertEquals(RadioController.TERMINATE_SETTLE_MS - 100L, scheduled[0].first)

        // Before settle completes, BT takes audio focus -> cancels pending deferred start
        radio.onExternalAudioTookFocus()
        assertFalse(radio.state.value.isPlaying)

        // Executing the now-stale scheduled callback MUST NOT dispatch any FGS command
        scheduled[0].second.invoke()
        assertTrue("Stale deferred radio play must not fire after focus loss", cmds.isEmpty())
        assertFalse(radio.state.value.isPlaying)
    }

    @Test
    fun userPlayGuardRejectsStaleSetAudioToGpsEchoWithinWindowAndHonorsAfterExpiry() {
        var clock = 30_000L
        val radio = RadioController(
            initialFreqTenths = 1018,
            onDispatchCommand = { },
            clockMs = { clock }
        )

        radio.setFrequencyTenths(1053)
        assertTrue(radio.state.value.isPlaying)
        assertEquals(1053, radio.state.value.freqTenths)

        // Stale OEM echo at +200 ms (< PLAY_GPS_GUARD_MS = 400 ms) is ignored
        clock += 200L
        radio.onRadioBroadcast(RadioController.ACTION_SET_AUDIO_TO_GPS)
        assertTrue(radio.state.value.isPlaying)

        // Genuine audio-focus handoff at +450 ms pauses FM cleanly
        clock += 250L
        radio.onRadioBroadcast(RadioController.ACTION_SET_AUDIO_TO_GPS)
        assertFalse(radio.state.value.isPlaying)
    }

    // =========================================================================
    // C. FM Presets + PrefsStore + KemerovoFmDirectory
    // =========================================================================

    @Test
    fun fmPresetSaveSeekPersistsThroughPrefsStoreAndResolvesKemerovoDirectory() {
        val tempDir = Files.createTempDirectory("media-radio-prefs").toFile()
        try {
            val sp = InMemorySharedPreferences()
            val store1 = PrefsStore(FakePrefsContext(sp, tempDir))
            val radio = RadioController(
                initialFreqTenths = 1023,
                initialPresetsTenths = store1.background.radioPresetsTenths,
                onSaveLastFreqMhz = { mhz -> store1.recordRadioState(lastFreqMhz = mhz) },
                onSavePresetsTenths = { presets -> store1.recordRadioState(presetsTenths = presets) },
                onDispatchCommand = { }
            )

            radio.setFrequencyTenths(1053)
            radio.saveCurrentFreqToPreset(slotIndex = 1)
            assertEquals(1053, radio.state.value.presetsTenths[1])
            assertEquals(105.3, store1.background.lastRadioFreqMhz, 1e-4)
            assertEquals(1053, store1.background.radioPresetsTenths[1])

            // Fresh PrefsStore reloaded from the same SharedPreferences recovers freq & presets
            val store2 = PrefsStore(FakePrefsContext(sp, tempDir))
            assertEquals(105.3, store2.background.lastRadioFreqMhz, 1e-4)
            assertEquals(listOf(1018, 1053, 1043, 1058), store2.background.radioPresetsTenths)

            // Kemerovo directory chip & header labels + 103.8 alias
            assertEquals("Авторадио", KemerovoFmDirectory.resolveChipLabel(1053))
            assertEquals("Авторадио", KemerovoFmDirectory.resolveHeaderLabel(1053))
            assertEquals("Р.России", KemerovoFmDirectory.resolveChipLabel(1038))
            assertEquals("Радио России / Кузбасс", KemerovoFmDirectory.resolveHeaderLabel(1038))
            assertNull(KemerovoFmDirectory.resolveChipLabel(999))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun radioCustomLabelsEncodeDecodePersistAndFallbackToKemerovoDirectory() {
        val tempDir = Files.createTempDirectory("media-radio-labels").toFile()
        try {
            val sp = InMemorySharedPreferences()
            val store1 = PrefsStore(FakePrefsContext(sp, tempDir))
            store1.updatePrefs { prefs ->
                prefs.copy(
                    radioCustomLabels = mapOf(
                        1023 to "  Мой|Маяк=\n ",
                        999 to "СвояВолна",
                        500 to "OutOfBand"
                    )
                )
            }
            val encoded = PrefsStore.encodeRadioCustomLabels(store1.state.value.radioCustomLabels)
            val decoded = PrefsStore.decodeRadioCustomLabels(encoded)
            assertEquals("МойМаяк", decoded[1023])
            assertEquals("СвояВолна", decoded[999])
            assertNull(decoded[500])

            val store2 = PrefsStore(FakePrefsContext(sp, tempDir))
            val labels = store2.state.value.radioCustomLabels
            assertEquals("МойМаяк", KemerovoFmDirectory.resolveChipLabel(1023, labels))
            assertEquals("МойМаяк", KemerovoFmDirectory.resolveHeaderLabel(1023, labels))
            assertEquals("СвояВолна", KemerovoFmDirectory.resolveChipLabel(999, labels))

            // Removing custom label restores built-in Kemerovo FM directory label
            store2.updatePrefs { it.copy(radioCustomLabels = emptyMap()) }
            assertEquals("Маяк", KemerovoFmDirectory.resolveChipLabel(1023, store2.state.value.radioCustomLabels))
            assertEquals("Радио Маяк", KemerovoFmDirectory.resolveHeaderLabel(1023, store2.state.value.radioCustomLabels))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun oemRadioBroadcastParsingAmTrapRejectionAndOpenWindowReassert() {
        val cmds = mutableListOf<RadioServiceCommand>()
        val syncs = mutableListOf<RadioSyncBroadcast>()
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        var clock = 1_000L

        val radio = RadioController(
            initialFreqTenths = 1023,
            onDispatchCommand = { cmds += it },
            onSendBroadcast = { syncs += it },
            scheduler = { d, fn -> scheduled += d to fn },
            clockMs = { clock }
        )

        // Launcher tunes to 104.8 MHz and opens GalaRadio UI
        radio.setFrequencyTenths(1048)
        radio.onRadioAppOpened()
        assertEquals(3, scheduled.size)
        cmds.clear()
        syncs.clear()

        // Launcher self-origin echo is ignored
        radio.onRadioBroadcast(
            action = RadioController.ACTION_UPDATE_FREQ,
            freqAny = 101800,
            origin = RadioSyncBroadcast.ORIGIN_LAUNCHER
        )
        assertEquals(1048, radio.state.value.freqTenths)

        // AM kHz broadcast (999 kHz) must NOT alias to 99.9 MHz
        radio.onRadioBroadcast(action = RadioController.ACTION_UPDATE_FREQ, freqAny = 999)
        radio.onRadioBroadcast(action = RadioController.ACTION_FREQ_VALUE, fmOrAm = "AM", freqStr = "999 kHz")
        assertEquals(1048, radio.state.value.freqTenths)

        // Cold-started QtActivity snaps to stale 101.8 MHz within 5 s window -> controller reasserts 104.8
        clock += 500L
        radio.onRadioBroadcast(action = RadioController.ACTION_UPDATE_FREQ, freqAny = 101800)
        assertEquals(1048, radio.state.value.freqTenths)
        assertEquals(listOf(RadioController.buildSetFreqCommand(1048)), cmds)
        assertEquals(1, syncs.size)

        // Matching echo clears pending sync, then external tune after window updates state
        radio.onRadioBroadcast(action = RadioController.ACTION_UPDATE_FREQ, freqAny = 104800)
        clock += RadioController.OEM_OPEN_WINDOW_MS + 100L
        radio.onRadioBroadcast(action = RadioController.ACTION_FREQ_VALUE, fmOrAm = "FM1", freqStr = "106.7 MHz")
        assertEquals(1067, radio.state.value.freqTenths)
        assertEquals(FmRadioPresets.formatTenths(1067), radio.state.value.formattedMhz)
    }

    // =========================================================================
    // D. MediaNotificationListener Gating -> NavMediaHub Arbitration & Fallback
    // =========================================================================

    @Test
    fun listenerViabilityAndFallbackNotificationGatesArbitrateSessionVsNotification() {
        val hub = NavMediaHub()
        hub.setListenerConnected(true)

        // Idle AOSP BT stub is NOT viable -> does not block fallback notification
        assertFalse(MediaNotificationListener.isViableController(NavMediaHub.AOSP_BT_PACKAGE, hasMetadata = false, playbackStateCode = PlaybackState.STATE_PAUSED))
        assertTrue(MediaNotificationListener.isViableController(NavMediaHub.AOSP_BT_PACKAGE, hasMetadata = false, playbackStateCode = PlaybackState.STATE_PLAYING))
        assertTrue(MediaNotificationListener.isViableController("ru.yandex.music", hasMetadata = true, playbackStateCode = null))

        // Promo notification (non-ongoing, non-transport, no MediaSession extra) rejected
        assertFalse(MediaNotificationListener.isFallbackMediaNotification(isOngoing = false, category = Notification.CATEGORY_PROMO, hasMediaSessionExtra = false))
        // Ongoing playback notification accepted when no viable controller exists
        val playbackNotif = MediaNotificationListener.isFallbackMediaNotification(isOngoing = true, category = null, hasMediaSessionExtra = false)
        assertTrue(playbackNotif)
        val fallbackKey = "0|ru.yandex.music|42|play|10100"
        hub.onFallbackNotificationPosted("ru.yandex.music", "Кукушка", "Кино", hasViableController = false)
        assertEquals("Кукушка", hub.media.value.title)
        assertEquals("Яндекс Музыка", hub.media.value.sourceLabel)
        assertFalse(hub.media.value.hasActiveSession)

        // Active MediaSession supersedes fallback
        val delegate = FakeTransportDelegate()
        hub.updateMediaSessionInternal(delegate, hasSession = true, title = "Звезда по имени Солнце", artist = "Кино", sourcePackage = "ru.yandex.music", isPlaying = true, artwork = null)
        assertTrue(hub.media.value.hasActiveSession)
        assertEquals("Звезда по имени Солнце", hub.media.value.title)

        // Dismissing fallback notification does NOT disturb live MediaSession
        assertTrue(MediaNotificationListener.shouldClearFallbackNotification(fallbackKey, fallbackKey))
        hub.onFallbackNotificationRemoved("ru.yandex.music")
        assertTrue(hub.media.value.hasActiveSession)
        assertEquals("Звезда по имени Солнце", hub.media.value.title)
    }

    @Test
    fun protectedRomBtCardResistsPausedNonBtSessionAndFallbackHijack() {
        val hub = NavMediaHub()
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 1, track = "My BT Song", artist = "Artist X")
        assertTrue(hub.media.value.isBluetoothSource)
        assertTrue(hub.media.value.isPlaying)

        // Pause BT Audio (ROM-owned, !hasActiveSession)
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 0)
        assertFalse(hub.media.value.isPlaying)
        assertTrue(hub.media.value.isBluetoothSource)

        // Paused background Yandex Music MediaSession MUST NOT hijack paused ROM BT card
        hub.updateMediaSessionInternal(
            transport = FakeTransportDelegate(),
            hasSession = true,
            title = "Stale Yandex Track",
            artist = "Old",
            sourcePackage = "ru.yandex.music",
            isPlaying = false,
            artwork = null
        )
        assertEquals("My BT Song", hub.media.value.title)
        assertTrue(hub.media.value.isBluetoothSource)

        // Fallback notification also MUST NOT hijack ROM BT card
        hub.onFallbackNotificationPosted("ru.yandex.music", "Fallback Track", "Art", hasViableController = false)
        assertEquals("My BT Song", hub.media.value.title)

        // Actively PLAYING Yandex Music MediaSession DOES take over cleanly
        hub.updateMediaSessionInternal(
            transport = FakeTransportDelegate(),
            hasSession = true,
            title = "Live Yandex Track",
            artist = "New Artist",
            sourcePackage = "ru.yandex.music",
            isPlaying = true,
            artwork = null
        )
        assertEquals("Live Yandex Track", hub.media.value.title)
        assertFalse(hub.media.value.isBluetoothSource)
        assertTrue(hub.media.value.isPlaying)
    }

    @Test
    fun pendingAvrcpMetadataAppliesWithin60sTtlAndExpiresAfterTtl() {
        var clock = 100_000L
        val hub = NavMediaHub(clockMs = { clock })
        // Active non-BT source (Yandex Music)
        hub.updateMediaSessionInternal(FakeTransportDelegate(), true, "YM Track", "YM Artist", "ru.yandex.music", true, null)

        // AVRCP attributes arrive while Yandex Music is playing -> cached without hijacking UI
        hub.onAvrcpElementAttributes(
            countRaw = 2,
            attrIdProvider = { k -> when (k) { "ATTRIBUTE_ID_0" -> 1; "ATTRIBUTE_ID_1" -> 2; else -> null } },
            valueProvider = { k -> when (k) { "VALUE_0" -> "Fresh BT Track"; "VALUE_1" -> "BT Band"; else -> null } }
        )
        assertEquals("YM Track", hub.media.value.title)

        // Within 60 s TTL -> BT starts playing and picks up cached title/artist
        clock += NavMediaHub.PENDING_AVRCP_TTL_MS
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_AVRCP_PLAYER_STATUS, playStatusAny = 1)
        assertEquals("Fresh BT Track", hub.media.value.title)
        assertEquals("BT Band", hub.media.value.artist)
        assertTrue(hub.media.value.isPlaying)

        // Switch back to Yandex Music, send new AVRCP metadata, then let TTL expire (+60_001 ms)
        hub.updateMediaSessionInternal(FakeTransportDelegate(), true, "YM Track 2", "YM", "ru.yandex.music", true, null)
        hub.onAvrcpElementAttributes(
            countRaw = 1,
            attrIdProvider = { k -> if (k == "ATTRIBUTE_ID_0") 1 else null },
            valueProvider = { k -> if (k == "VALUE_0") "Expired BT Track" else null }
        )
        clock += NavMediaHub.PENDING_AVRCP_TTL_MS + 1L
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_AVRCP_PLAYER_STATUS, playStatusAny = 1)
        assertEquals(NavMediaHub.BT_DEFAULT_TITLE, hub.media.value.title)
        assertEquals(NavMediaHub.BT_DEFAULT_ARTIST, hub.media.value.artist)
    }

    @Test
    fun transportDelegateLiveToDeadFallbackRoutesCleanlyBetweenXyBtMediaKeyAndIdleLaunch() {
        val xyBroadcasts = mutableListOf<String>()
        val mediaKeys = mutableListOf<Int>()
        var launchedMusicCount = 0

        val hub = NavMediaHub(
            onSendBroadcast = { xyBroadcasts += it },
            onDispatchMediaKey = { code -> mediaKeys += code; true },
            onLaunchPreferredMusic = { launchedMusicCount++ }
        )

        // 1. Idle/empty state launches preferred music app instead of dispatching raw media key
        assertEquals(MediaState.DEFAULT_TITLE, hub.media.value.title)
        hub.playPause()
        assertEquals(1, launchedMusicCount)
        assertTrue(xyBroadcasts.isEmpty() && mediaKeys.isEmpty())

        // 2. Live MediaSession delegate handles play/pause/next/prev directly
        val delegate = FakeTransportDelegate(isAlive = true, succeed = true)
        hub.updateMediaSessionInternal(delegate, true, "Track", "Artist", "ru.yandex.music", isPlaying = true, artwork = null)
        assertTrue(hub.hasActiveTransport())
        hub.playPause()
        hub.nextTrack()
        hub.previousTrack()
        assertEquals(listOf("pause", "next", "prev"), delegate.actions)
        assertTrue(mediaKeys.isEmpty())

        // 3. Delegate dies on non-BT source -> falls back strictly to MEDIA_KEY (no XY broadcast)
        delegate.isAlive = false
        assertEquals(FallbackTransportMode.MEDIA_KEY, NavMediaHub.resolveFallbackTransport("ru.yandex.music", "Яндекс Музыка"))
        hub.nextTrack()
        assertEquals(listOf(KeyEvent.KEYCODE_MEDIA_NEXT), mediaKeys)
        assertTrue(xyBroadcasts.isEmpty())

        // 4. ROM BT Audio source -> falls back strictly to XY_BT_BROADCAST (no duplicate media key)
        mediaKeys.clear()
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 1, track = "BT Song")
        assertEquals(FallbackTransportMode.XY_BT_BROADCAST, NavMediaHub.resolveFallbackTransport(NavMediaHub.BT_PACKAGE, NavMediaHub.BT_DEFAULT_TITLE))
        hub.playPause()
        hub.nextTrack()
        hub.previousTrack()
        assertEquals(
            listOf(NavMediaHub.ACTION_XY_PLAY_PAUSE, NavMediaHub.ACTION_XY_NEXT_MEDIA, NavMediaHub.ACTION_XY_PREV_MEDIA),
            xyBroadcasts
        )
        assertTrue(mediaKeys.isEmpty())
    }
}
