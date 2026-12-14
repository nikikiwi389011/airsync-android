package com.sameerasw.airsync.island

import android.app.DownloadManager
import android.content.Intent
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.core.graphics.createBitmap
import com.sameerasw.airsync.data.local.DataStoreManager
import com.sameerasw.airsync.mac.FileDrop
import com.sameerasw.airsync.mac.MacVolumeRelay
import com.sameerasw.airsync.mac.MergedSound
import com.sameerasw.airsync.mac.MirrorGuard
import com.sameerasw.airsync.quickshare.FileShare
import com.sameerasw.airsync.utils.MacDeviceStatusManager
import com.sameerasw.airsync.utils.MacRemoteActions
import com.sameerasw.airsync.utils.WebSocketUtil
import com.sameerasw.airsync.webcam.PhoneCamera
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
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.launch

class AirSyncIslandService : ComposeIslandProviderService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var publisher: Job? = null
    private val state = MutableStateFlow(AirSyncIslandState())
    private var asked: MergedSound? = null
    private var showsChange = false

    /** What the Island opens with by itself, instead of the Mac's screen with everything in it. */
    private enum class Card { ASK, SOUND, DROP, SHARE }

    private val card = MutableStateFlow<Card?>(null)
    private val isOpen = MutableStateFlow(false)
    /** When the Island was asked to open a card that it doesn't show yet. */
    private var requestedAt = 0L
    private val looks = HashMap<Card?, CardLook>()
    private var dropper: Job? = null
    private var lastShare: FileShare? = null
    private var sharer: Job? = null
    private var shareTouched = false

    /** The Mac's screen is open, which already says what AirSync does. */
    private val macIsOpen get() = isOpen.value && card.value == null

    /** How one looked last time. The Island shows that until the real one is there. */
    private class CardLook(var height: Int = 0, var picture: Bitmap? = null)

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
        sharer?.cancel()
        sharer = scope.launch {
            FileShare.current.distinctUntilChangedBy { Triple(it?.id, it?.stage == FileShare.Stage.ASKING, it?.isOver) }.collectLatest { showShare(host, it) }
        }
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
            }.combine(combine(MirrorGuard.shown, MergedSound.mirrored, Boolean::or)) { next, mirrored ->
                next.copy(mirroring = mirrored)
            }.combine(PhoneCamera.state) { next, camera ->
                next.copy(webcam = camera != null)
            }.combine(FileDrop.state) { next, drop ->
                next.copy(drop = drop)
            }.combine(FileShare.current) { next, share ->
                next.copy(share = share)
            }.combine(isOpen) { next, open ->
                next.copy(open = open)
            }.distinctUntilChanged().collect { next ->
                state.value = next
                val content = AirSyncIslandPayload.build(applicationContext, next)
                host.publish(content.payload, content.assets)
                showQuestion(host, next.sound)
                showChange(host, next.soundChanged)
            }
        }
    }

    private fun openCard(host: IslandHostHandle, next: Card) {
        card.value = next
        if (isOpen.value) return
        requestedAt = SystemClock.elapsedRealtime()
        prepare(host, next)
        host.expand(AirSyncIslandPayload.ITEM_KEY)
    }

    /** Nothing happens if the Island shows something else by now. */
    private fun closeCard(host: IslandHostHandle, last: Card) {
        if (card.value != last) return
        if (isOpen.value) {
            host.collapse(AirSyncIslandPayload.ITEM_KEY)
        } else {
            card.value = null
            prepare(host, null)
        }
    }

    /** Otherwise the Island starts with the size and picture of what was open before. */
    private fun prepare(host: IslandHostHandle, next: Card?) {
        val look = looks[next]
        host.resize(AirSyncIslandPayload.ITEM_KEY, look?.height ?: 0)
        host.snapshot(AirSyncIslandPayload.ITEM_KEY, look?.picture ?: createBitmap(1, 1))
    }

    /** Opens while files are over the Island. */
    private suspend fun showDrop(host: IslandHostHandle, drop: FileDrop.State?) {
        val info = hostInfoState.value
        FileDrop.setIsland(info?.cameraClearancePx ?: 0, (info?.cameraClearancePx ?: 0) + ((info?.density ?: 1f) * 76).toInt())
        if (drop != FileDrop.State.OVER) {
            closeCard(host, Card.DROP)
            return
        }
        while (true) {
            // The Island doesn't open again right after it closed.
            openCard(host, Card.DROP)
            if (isOpen.value) host.keepAlive(AirSyncIslandPayload.ITEM_KEY)
            delay(500)
        }
    }

    /** Opens while it asks, and for a moment when files start to move and once they're there. */
    private suspend fun showShare(host: IslandHostHandle, share: FileShare?) {
        if (share == null) {
            closeCard(host, Card.SHARE)
            return
        }
        lastShare = share
        shareTouched = false
        // The Island takes in what's published a moment later, and doesn't open again right after it closed.
        for (attempt in 0 until 8) {
            delay(300)
            if (macIsOpen) return
            if (isOpen.value && card.value == Card.SHARE) break
            // Not in place of another one, which is either closing or a question.
            if (!isOpen.value) openCard(host, Card.SHARE)
            delay(200)
        }
        if (share.stage == FileShare.Stage.ASKING) return
        val end = SystemClock.elapsedRealtime() + if (share.isOver) SHARE_OVER_MS else SHARE_START_MS
        while (SystemClock.elapsedRealtime() < end) {
            if (isOpen.value && card.value == Card.SHARE) host.keepAlive(AirSyncIslandPayload.ITEM_KEY)
            delay(500)
        }
        if (!shareTouched) closeCard(host, Card.SHARE)
    }

    private fun open(share: FileShare) {
        val uri = share.uris.singleOrNull()
        // Several are all in Downloads.
        val intent = if (uri == null) Intent(DownloadManager.ACTION_VIEW_DOWNLOADS) else Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, contentResolver.getType(uri)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            Log.w("AirSyncIsland", "Nothing opens it", e)
        }
        FileShare.remove(share.id)
    }

    /** Opens a new question, and closes it once it's answered here or on the Mac. */
    private suspend fun showQuestion(host: IslandHostHandle, sound: MergedSound?) {
        val question = sound?.takeIf { it.state == MergedSound.State.ASK }
        if (question == asked) return
        val wasAsked = asked != null
        asked = question
        // The Island takes in what's published a moment later.
        delay(300)
        if (question != null) openCard(host, Card.ASK) else if (wasAsked) closeCard(host, Card.ASK)
    }

    /** Opens what's merged now for a moment. */
    private suspend fun showChange(host: IslandHostHandle, changed: Boolean) {
        if (changed == showsChange) return
        showsChange = changed
        if (changed) {
            // The Mac's screen or another card, which closes sooner or later.
            if (isOpen.value && card.value != Card.ASK) return
            delay(300)
            openCard(host, Card.SOUND)
        } else {
            closeCard(host, Card.SOUND)
        }
    }

    override fun onHostDetached() {
        showsChange = false
        isOpen.value = false
        card.value = null
        dropper?.cancel()
        sharer?.cancel()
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

    override fun hasExpandedContent(itemKey: String): Boolean = itemKey == AirSyncIslandPayload.ITEM_KEY

    @Composable
    override fun ExpandedContent(itemKey: String) {
        DisposableEffect(Unit) {
            isOpen.value = true
            requestedAt = 0
            onDispose {
                isOpen.value = false
                // It can already be opening again.
                if (requestedAt == 0L) {
                    card.value = null
                    host?.let { prepare(it, null) }
                }
            }
        }
        val current by state.collectAsState()
        val volume by MacVolumeRelay.macLevel.collectAsState()
        val opened by card.collectAsState()
        // Also when the Island is tapped while it asks.
        val shown = opened ?: Card.ASK.takeIf { current.sound?.state == MergedSound.State.ASK }
        val onHeight = { height: Int ->
            looks.getOrPut(shown, ::CardLook).height = height
            host?.resize(itemKey, height)
            Unit
        }
        val onSnapshot = { picture: Bitmap ->
            looks.getOrPut(shown, ::CardLook).picture = picture
            host?.snapshot(itemKey, picture)
            Unit
        }
        // Each one reports its own size and picture.
        key(shown) { Card(shown, current, volume, itemKey, onHeight, onSnapshot) }
    }

    @Composable
    private fun Card(
        shown: Card?,
        current: AirSyncIslandState,
        volume: Int?,
        itemKey: String,
        onHeight: (Int) -> Unit,
        onSnapshot: (Bitmap) -> Unit,
    ) {
        if (shown == Card.DROP) {
            FileDropExpanded(
                macName = current.name,
                over = current.drop == FileDrop.State.OVER,
                host = hostInfoState.value,
                onHeight = onHeight,
                onSnapshot = onSnapshot,
            )
            return
        }
        if (shown == Card.SHARE) {
            // The last one stays while it closes.
            (current.share ?: lastShare)?.let { share ->
                FileShareExpanded(
                    share = share,
                    host = hostInfoState.value,
                    onTouch = {
                        shareTouched = true
                        host?.keepAlive(itemKey)
                    },
                    onAnswer = FileShare::answer,
                    onCancel = FileShare::cancel,
                    onOpen = { open(share) },
                    onHeight = onHeight,
                    onSnapshot = onSnapshot,
                )
            }
            return
        }
        if (shown != null) {
            val remember by MergedSound.remember.collectAsState()
            MergedSoundExpanded(
                sound = current.sound?.takeIf { (it.state == MergedSound.State.ASK) == (shown == Card.ASK) },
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
                onHeight = onHeight,
                onSnapshot = onSnapshot,
            )
            return
        }
        val sound by MergedSound.shown.collectAsState(null)
        val choice by MergedSound.choice.collectAsState()
        AirSyncIslandExpanded(
            state = current,
            sound = sound,
            choice = choice,
            volume = volume,
            host = hostInfoState.value,
            onTouch = { host?.keepAlive(itemKey) },
            onChoose = {
                host?.keepAlive(itemKey)
                MergedSound.choose(it)
            },
            onPick = {
                host?.keepAlive(itemKey)
                MergedSound.pick(it)
            },
            onAnswer = {
                host?.keepAlive(itemKey)
                FileShare.answer(it)
            },
            onCancel = {
                host?.keepAlive(itemKey)
                FileShare.cancel()
            },
            onOpenFiles = { current.share?.let(::open) },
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
            onHeight = onHeight,
            onSnapshot = onSnapshot,
        )
    }

    private companion object {
        const val SHARE_START_MS = 3_000L
        const val SHARE_OVER_MS = 5_000L
    }
}
