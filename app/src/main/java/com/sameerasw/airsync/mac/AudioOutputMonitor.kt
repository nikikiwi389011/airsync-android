package com.sameerasw.airsync.mac

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Build
import android.os.Handler
import androidx.annotation.RequiresApi
import org.json.JSONObject

/** Tells the Mac which connected device the phone plays through, and when it plays media or is in a call. Main thread only. */
internal class AudioOutputMonitor(
    private val context: Context,
    private val main: Handler,
    private val changed: (JSONObject) -> Unit,
    /** Headphones were unplugged: sound is about to come out of the phone's speaker. */
    private val noisy: () -> Unit
) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val check = Runnable { report() }
    private var last: String? = null

    private val devices = object : AudioDeviceCallback() {
        // Android picks the new output a moment later.
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = checkSoon()
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = checkSoon()
    }

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            noisy()
            // Report even if nothing changed after all, so the sound comes back.
            last = null
            checkSoon()
        }
    }

    private val playback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>) = report()
    }

    private val modeListener =
        if (Build.VERSION.SDK_INT >= 31) AudioManager.OnModeChangedListener { report() } else null

    fun start() {
        last = null
        audio.registerAudioDeviceCallback(devices, main)
        audio.registerAudioPlaybackCallback(playback, main)
        context.registerReceiver(noisyReceiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        if (Build.VERSION.SDK_INT >= 31) modeListener?.let {
            audio.addOnModeChangedListener(context.mainExecutor, it)
        }
        report()
    }

    fun stop() {
        main.removeCallbacks(check)
        audio.unregisterAudioDeviceCallback(devices)
        audio.unregisterAudioPlaybackCallback(playback)
        context.unregisterReceiver(noisyReceiver)
        if (Build.VERSION.SDK_INT >= 31) modeListener?.let(audio::removeOnModeChangedListener)
    }

    /** True once the Mac captures media, which also silences it here. Null if this Android version can't tell. */
    val goesToMac: Boolean?
        get() = if (Build.VERSION.SDK_INT < 33) null else routed().any { it.type == AudioDeviceInfo.TYPE_REMOTE_SUBMIX }

    private val playing: Boolean
        get() = audio.activePlaybackConfigurations.any { it.audioAttributes.usage in MEDIA }

    val inCall: Boolean get() = audio.mode != AudioManager.MODE_NORMAL

    private fun checkSoon() {
        main.removeCallbacks(check)
        main.postDelayed(check, 400)
    }

    private fun report() {
        val json = JSONObject().put("inCall", inCall).put("playing", playing)
        current()?.let {
            json.put(
                "output",
                JSONObject().put("name", it.productName.toString()).put("known", isKnown(it))
                    .putOpt("address", bluetoothAddress(it))
            )
        }
        val text = json.toString()
        if (text == last) return
        last = text
        changed(json)
    }

    /** What media plays through now, if it's something connected to the phone. */
    private fun current(): AudioDeviceInfo? {
        val all = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter { it.type in EXTERNAL }
        if (Build.VERSION.SDK_INT < 33) return all.firstOrNull()
        val routed = routed()
        // While the Mac plays the phone's sound, it goes nowhere else, so this looks at what's connected.
        if (routed.any { it.type == AudioDeviceInfo.TYPE_REMOTE_SUBMIX }) return all.firstOrNull()
        return routed.firstOrNull { it.type in EXTERNAL }
    }

    @RequiresApi(33)
    private fun routed(): List<AudioDeviceInfo> =
        audio.getAudioDevicesForAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())

    /** Whether its name says which device it is. Nothing on a 3.5 mm plug can be told apart, nor behind an adapter. */
    private fun isKnown(device: AudioDeviceInfo): Boolean = when (device.type) {
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET -> false
        AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE ->
            device.productName.isNotBlank() && ADAPTER_WORDS.none { device.productName.contains(it, ignoreCase = true) }
        else -> device.productName.isNotBlank()
    }

    /**
     * The Mac sees the same address, so it can tell this is a device it knows. Not for LE Audio, which can use a
     * different address for each device it connects to.
     */
    @SuppressLint("MissingPermission")
    private fun bluetoothAddress(device: AudioDeviceInfo): String? {
        if (device.type != AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) return null
        // Android can hide part of the address, so it has to be one of the paired devices.
        return runCatching {
            val paired = context.getSystemService(BluetoothManager::class.java).adapter.bondedDevices
            val match = paired.firstOrNull { it.address.equals(device.address, ignoreCase = true) }
                ?: paired.singleOrNull { it.name == device.productName.toString() }
            match?.address?.uppercase()
        }.getOrNull()
    }

    private companion object {
        val EXTERNAL = setOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER,
            AudioDeviceInfo.TYPE_HEARING_AID,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE
        )
        val MEDIA = setOf(AudioAttributes.USAGE_MEDIA, AudioAttributes.USAGE_GAME, AudioAttributes.USAGE_UNKNOWN)
        val ADAPTER_WORDS = listOf("3.5", "3,5", "adapter", "adaptor", "jack", "dongle")
    }
}
