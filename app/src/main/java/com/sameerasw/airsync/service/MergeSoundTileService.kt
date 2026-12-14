package com.sameerasw.airsync.service

import android.app.AlertDialog
import android.graphics.drawable.Icon
import android.media.AudioManager
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import com.sameerasw.airsync.R
import com.sameerasw.airsync.mac.MergedSound
import com.sameerasw.airsync.utils.MacDeviceStatusManager
import com.sameerasw.airsync.utils.WebSocketUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Merges both devices' sound or separates it, and asks where it should play if nothing says so. */
class MergeSoundTileService : TileService() {
    private var showing: Job? = null

    override fun onStartListening() {
        super.onStartListening()
        showing?.cancel()
        showing = scope.launch {
            combine(MergedSound.current, MergedSound.choice, MergedSound.limits, WebSocketUtil.connectionState) { _, _, _, _ -> }
                .collect { show() }
        }
    }

    override fun onStopListening() {
        showing?.cancel()
        showing = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        val sound = MergedSound.current.value
        when {
            sound != null -> MergedSound.choose(!sound.isOn)
            MergedSound.choice.value == null -> show()
            // The question would be behind the lock screen.
            isLocked -> unlockAndRun(::ask)
            else -> ask()
        }
    }

    private val MergedSound.isOn get() = state == MergedSound.State.PLAYING || state == MergedSound.State.READY

    private fun ask() {
        val choice = MergedSound.choice.value ?: return
        val speakers = getString(R.string.merged_sound_choose_speakers)
        val macName = MacDeviceStatusManager.macDeviceStatus.value?.name?.takeIf { it.isNotBlank() && it != "Unknown" }
            ?: getString(R.string.merged_sound_choose_mac)
        val options = arrayOf(
            getString(R.string.merged_sound_choose_option, getString(R.string.merged_sound_choose_phone), choice.phoneOutput ?: speakers),
            getString(R.string.merged_sound_choose_option, macName, choice.macOutput ?: speakers)
        )
        showDialog(
            AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(R.string.merged_sound_choose_text)
                .setItems(options) { _, index -> pick(toPhone = index == 0) }
                .setNegativeButton(android.R.string.cancel, null)
                .create()
        )
    }

    private fun pick(toPhone: Boolean) {
        MergedSound.pick(toPhone)
        val app = applicationContext
        // The panel is closed by now, so nothing else says that it didn't work.
        scope.launch {
            delay(500)
            val over = withTimeoutOrNull(12_000) { MergedSound.choice.first { it == null || !it.connecting } }
            over?.problem?.let { Toast.makeText(app, it, Toast.LENGTH_LONG).show() }
        }
    }

    private fun show() {
        val tile = qsTile ?: return
        val sound = MergedSound.current.value
        val limits = MergedSound.limits.value
        val isOn = sound?.isOn == true
        tile.label = getString(R.string.merged_sound_button)
        tile.icon = Icon.createWithResource(
            this, if (sound?.speakers == true) R.drawable.rounded_volume_up_24 else R.drawable.rounded_headphones_24
        )
        tile.state = when {
            isOn -> Tile.STATE_ACTIVE
            sound != null || MergedSound.choice.value != null -> Tile.STATE_INACTIVE
            else -> Tile.STATE_UNAVAILABLE
        }
        val text = when {
            sound != null -> sound.title(this)
            MergedSound.choice.value != null -> getString(R.string.merged_sound_tile_merge)
            limits == null -> getString(R.string.disconnected)
            !limits.enabled -> getString(R.string.merged_sound_tile_off)
            getSystemService(AudioManager::class.java).mode != AudioManager.MODE_NORMAL -> getString(R.string.merged_sound_tile_call)
            limits.needsAdb -> getString(R.string.merged_sound_tile_adb)
            else -> null
        }
        if (Build.VERSION.SDK_INT >= 29) tile.subtitle = text
        tile.updateTile()
    }

    private companion object {
        /** Lasts longer than the service, which Android ends soon after the panel closes. */
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    }
}
