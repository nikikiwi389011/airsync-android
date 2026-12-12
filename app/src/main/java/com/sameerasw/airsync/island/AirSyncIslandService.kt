package com.sameerasw.airsync.island

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.sameerasw.airsync.data.local.DataStoreManager
import com.sameerasw.airsync.mac.MergedSound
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
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

class AirSyncIslandService : ComposeIslandProviderService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var publisher: Job? = null
    private val state = MutableStateFlow(AirSyncIslandState())
    private var asked: MergedSound? = null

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
        publisher = scope.launch {
            val prefs = combine(
                store.getIslandShowBattery(),
                store.getIslandShowWhenDisconnected(),
            ) { showBattery, showDisconnected -> showBattery to showDisconnected }
            combine(
                MacDeviceStatusManager.macDeviceStatus,
                WebSocketUtil.connectionState,
                store.getLastConnectedDevice(),
                prefs,
                MergedSound.current,
            ) { status, socketConnected, device, (showBattery, showDisconnected), sound ->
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
                )
            }.distinctUntilChanged().collect { next ->
                state.value = next
                val content = AirSyncIslandPayload.build(applicationContext, next)
                host.publish(content.payload, content.assets)
                showQuestion(host, next.sound)
            }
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

    override fun onHostDetached() {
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
        itemKey == AirSyncIslandPayload.ASK_KEY || itemKey == AirSyncIslandPayload.SOUND_KEY

    @Composable
    override fun ExpandedContent(itemKey: String) {
        val current by state.collectAsState()
        if (itemKey != AirSyncIslandPayload.ITEM_KEY) {
            val remember by MergedSound.remember.collectAsState()
            MergedSoundExpanded(
                sound = current.sound?.takeIf { AirSyncIslandPayload.soundKey(it) == itemKey },
                remember = remember,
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
        AirSyncIslandExpanded(
            state = current,
            host = hostInfoState.value,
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
