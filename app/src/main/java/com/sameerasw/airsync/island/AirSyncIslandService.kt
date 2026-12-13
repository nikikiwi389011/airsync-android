package com.sameerasw.airsync.island

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.sameerasw.airsync.data.local.DataStoreManager
import com.sameerasw.airsync.mac.FileDrop
import com.sameerasw.airsync.mac.MacVolumeRelay
import com.sameerasw.airsync.mac.MergedSound
import com.sameerasw.airsync.mac.MirrorGuard
import com.sameerasw.airsync.utils.MacDeviceStatusManager
import com.sameerasw.airsync.utils.MacRemoteActions
import com.sameerasw.airsync.utils.WebSocketUtil
import com.sameerasw.island.sdk.HostInfo
import com.sameerasw.island.sdk.IslandHostHandle
import com.sameerasw.island.sdk.compose.ComposeIslandProviderService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

class AirSyncIslandService : ComposeIslandProviderService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var publisher: Job? = null
    private val state = MutableStateFlow(AirSyncIslandState())
    private var asked: MergedSound? = null
    private var showsChange = false
    /** The Mac's screen is open, which already says what's merged. */
    private var macIsOpen = false
    private val soundIsOpen = MutableStateFlow(false)
    private val dropIsOpen = MutableStateFlow(false)
    private var dropper: Job? = null

    override fun onDestroy() {
        MergedSound.islandConnected.value = false
        scope.cancel()
        super.onDestroy()
    }

    override fun onAttached(host: IslandHostHandle, info: HostInfo) {
        publisher?.cancel()
        asked = null
        MergedSound.islandConnected.value = true
        val store = DataStoreManager.getInstance(applicationContext)
        dropper?.cancel()
        dropper = scope.launch { FileDrop.state.collectLatest { showDrop(host, it) } }
        publisher = scope.launch {
            val prefs = combine(
                store.getIslandShowBattery(),
                store.getIslandShowWhenDisconnected(),
            ) { showBattery, showDisconnected -> showBattery to showDisconnected }
            val sounds = combine(
                MergedSound.shown,
                MacVolumeRelay.macLevel,
                MacVolumeRelay.isChanging,
                MergedSound.popup,
            ) { sound, volume, changing, popup ->
                val asking = sound?.state == MergedSound.State.ASK
                // What just stopped is still shown if its headphones are gone.
                val shown = if (popup?.state == MergedSound.State.SEPARATE && !asking) popup else sound
                Triple(shown, volume.takeIf { changing }, popup != null && !asking)
            }
            combine(
                MacDeviceStatusManager.macDeviceStatus,
                WebSocketUtil.connectionState,
                store.getLastConnectedDevice(),
                prefs,
                sounds,
            ) { status, socketConnected, device, (showBattery, showDisconnected), (sound, volume, changed) ->
                val statusName = status?.name?.takeIf { it.isNotBlank() && it != "Unknown" }
                AirSyncIslandState(
                    connected = socketConnected || WebSocketUtil.isConnected(),
                    hasDevice = device != null,
                    name = statusName ?: device?.name.orEmpty(),
                    model = device?.model,
                    deviceType = device?.deviceType,
                    batteryLevel = status?.battery?.level ?: -1,
                    isCharging = status?.battery?.isCharging ?: false,
                    showBattery = showBattery,
                    showWhenDisconnected = showDisconnected,
                    sound = sound,
                    soundChanged = changed,
                    macVolume = volume,
                )
            }.combine(MirrorGuard.shown) { next, shown ->
                next.copy(mirroring = shown)
            }.combine(soundIsOpen) { next, open ->
                next.copy(soundOpen = open)
            }.combine(FileDrop.state) { next, drop ->
                next.copy(drop = drop)
            }.combine(dropIsOpen) { next, open ->
                next.copy(dropOpen = open)
            }.distinctUntilChanged().collect { next ->
                state.value = next
                val content = AirSyncIslandPayload.build(applicationContext, next)
                host.publish(content.payload, content.assets)
                showQuestion(host, next.sound)
                showChange(host, next.soundChanged)
            }
        }
    }

    /** Opens while files are over the Island. */
    private suspend fun showDrop(host: IslandHostHandle, drop: FileDrop.State?) {
        val info = hostInfoState.value
        FileDrop.setIsland(info?.cameraClearancePx ?: 0, (info?.cameraClearancePx ?: 0) + ((info?.density ?: 1f) * 76).toInt())
        if (drop != FileDrop.State.OVER) {
            if (dropIsOpen.value) host.collapse(AirSyncIslandPayload.DROP_KEY)
            return
        }
        while (true) {
            // The Island doesn't open again right after it closed.
            if (dropIsOpen.value) host.keepAlive(AirSyncIslandPayload.DROP_KEY) else host.expand(AirSyncIslandPayload.DROP_KEY)
            delay(500)
        }
    }

    /** Opens a new question, and closes it once it's answered here or on the Mac. */
    private suspend fun showQuestion(host: IslandHostHandle, sound: MergedSound?) {
        val question = sound?.takeIf { it.state == MergedSound.State.ASK }
        if (question == asked) return
        val wasAsked = asked != null
        asked = question
        // The Island takes in what's published a moment later.
        delay(300)
        if (question != null) host.expand(AirSyncIslandPayload.ASK_KEY)
        else if (wasAsked) host.collapse(AirSyncIslandPayload.ASK_KEY)
    }

    /** Opens what's merged now for a moment. */
    private suspend fun showChange(host: IslandHostHandle, changed: Boolean) {
        if (changed == showsChange) return
        showsChange = changed
        if (changed) {
            if (macIsOpen) return
            delay(300)
            host.expand(AirSyncIslandPayload.SOUND_KEY)
        } else {
            host.collapse(AirSyncIslandPayload.SOUND_KEY)
        }
    }

    override fun onHostDetached() {
        showsChange = false
        soundIsOpen.value = false
        dropIsOpen.value = false
        dropper?.cancel()
        MergedSound.islandConnected.value = false
        asked = null
        publisher?.cancel()
        publisher = null
        super.onHostDetached()
    }

    override fun onOptionChanged(key: String, checked: Boolean) {
        val store = DataStoreManager.getInstance(applicationContext)
        scope.launch {
            when (key) {
                AirSyncIslandPayload.OPTION_BATTERY -> store.setIslandShowBattery(checked)
                AirSyncIslandPayload.OPTION_DISCONNECTED -> store.setIslandShowWhenDisconnected(checked)
            }
        }
    }

    override fun hasExpandedContent(itemKey: String): Boolean = itemKey == AirSyncIslandPayload.ITEM_KEY ||
        itemKey == AirSyncIslandPayload.ASK_KEY || itemKey == AirSyncIslandPayload.SOUND_KEY ||
        itemKey == AirSyncIslandPayload.MIRROR_KEY || itemKey == AirSyncIslandPayload.DROP_KEY

    @Composable
    override fun ExpandedContent(itemKey: String) {
        val current by state.collectAsState()
        val volume by MacVolumeRelay.macLevel.collectAsState()
        if (itemKey == AirSyncIslandPayload.DROP_KEY) {
            DisposableEffect(Unit) {
                dropIsOpen.value = true
                onDispose { dropIsOpen.value = false }
            }
            FileDropExpanded(
                macName = current.name,
                over = current.drop == FileDrop.State.OVER,
                host = hostInfoState.value,
                onHeight = { host?.resize(itemKey, it) },
                onSnapshot = { host?.snapshot(itemKey, it) },
            )
            return
        }
        if (itemKey == AirSyncIslandPayload.MIRROR_KEY) {
            MirrorExpanded(
                host = hostInfoState.value,
                onTouch = { host?.keepAlive(itemKey) },
                onHeight = { host?.resize(itemKey, it) },
                onSnapshot = { host?.snapshot(itemKey, it) },
            )
            return
        }
        if (itemKey != AirSyncIslandPayload.ITEM_KEY) {
            DisposableEffect(Unit) {
                soundIsOpen.value = true
                onDispose { soundIsOpen.value = false }
            }
            val remember by MergedSound.remember.collectAsState()
            MergedSoundExpanded(
                sound = current.sound?.takeIf { AirSyncIslandPayload.soundKey(it) == itemKey },
                remember = remember,
                macName = current.name,
                volume = volume,
                canChoose = current.soundChanged.not() || MergedSound.current.value != null,
                host = hostInfoState.value,
                // The Island opens AirSync for a tap that nothing answers, which a near miss shouldn't do.
                onTouch = { host?.keepAlive(itemKey) },
                onRemember = {
                    host?.keepAlive(itemKey)
                    MergedSound.remember.value = it
                },
                onChoose = {
                    host?.keepAlive(itemKey)
                    MergedSound.choose(it)
                },
                onHeight = { host?.resize(itemKey, it) },
                onSnapshot = { host?.snapshot(itemKey, it) },
            )
            return
        }
        DisposableEffect(Unit) {
            macIsOpen = true
            onDispose { macIsOpen = false }
        }
        val sound by MergedSound.shown.collectAsState(null)
        AirSyncIslandExpanded(
            state = current,
            sound = sound,
            volume = volume,
            host = hostInfoState.value,
            onTouch = { host?.keepAlive(itemKey) },
            onChoose = {
                host?.keepAlive(itemKey)
                MergedSound.choose(it)
            },
            onOpenApp = { host?.openApp(itemKey) },
            onLock = {
                host?.keepAlive(itemKey)
                MacRemoteActions.sendRemoteAction(MacRemoteActions.LOCK_SCREEN)
            },
            onScreensaver = {
                host?.keepAlive(itemKey)
                MacRemoteActions.sendRemoteAction(MacRemoteActions.SCREENSAVER)
            },
            onDisconnect = { MacRemoteActions.disconnect(applicationContext) },
            onReconnect = { scope.launch(Dispatchers.IO) { MacRemoteActions.reconnect(applicationContext) } },
            onHeight = { host?.resize(itemKey, it) },
            onSnapshot = { host?.snapshot(itemKey, it) },
        )
    }
}
