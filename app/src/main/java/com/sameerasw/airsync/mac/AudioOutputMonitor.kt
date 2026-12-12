package com.sameerasw.airsync.mac

import android.annotation.SuppressLint
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import org.json.JSONObject

/** Tells the Mac which headphones the phone plays through, and when the phone is in a call. Main thread only. */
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

    private val modeListener =
        if (Build.VERSION.SDK_INT >= 31) AudioManager.OnModeChangedListener { report() } else null

    fun start() {
        last = null
        audio.registerAudioDeviceCallback(devices, main)
        context.registerReceiver(noisyReceiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        if (Build.VERSION.SDK_INT >= 31) modeListener?.let {
            audio.addOnModeChangedListener(context.mainExecutor, it)
        }
        report()
    }

    fun stop() {
        main.removeCallbacks(check)
        audio.unregisterAudioDeviceCallback(devices)
        context.unregisterReceiver(noisyReceiver)
        if (Build.VERSION.SDK_INT >= 31) modeListener?.let(audio::removeOnModeChangedListener)
    }

    val inCall: Boolean get() = audio.mode != AudioManager.MODE_NORMAL

    private fun checkSoon() {
        main.removeCallbacks(check)
        main.postDelayed(check, 400)
    }

    private fun report() {
        val json = JSONObject().put("inCall", inCall)
        current()?.let {
            json.put(
                "output",
                JSONObject().put("name", it.productName.toString()).put("headphones", isHeadphones(it))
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
        val media = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
        return audio.getAudioDevicesForAttributes(media).firstOrNull { it.type in EXTERNAL }
    }

    /** Bluetooth speakers and cars connect the same way as earbuds, so this asks what the device says it is. */
    @SuppressLint("MissingPermission")
    private fun isHeadphones(device: AudioDeviceInfo): Boolean {
        if (device.type != AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) return true
        val kind = runCatching {
            context.getSystemService(BluetoothManager::class.java).adapter
                .getRemoteDevice(device.address).bluetoothClass?.deviceClass
        }.getOrNull()
        return kind !in SPEAKERS
    }

    private companion object {
        val EXTERNAL = setOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_HEARING_AID,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_USB_HEADSET
        )
        val SPEAKERS = setOf(
            BluetoothClass.Device.AUDIO_VIDEO_LOUDSPEAKER,
            BluetoothClass.Device.AUDIO_VIDEO_PORTABLE_AUDIO,
            BluetoothClass.Device.AUDIO_VIDEO_CAR_AUDIO,
            BluetoothClass.Device.AUDIO_VIDEO_HIFI_AUDIO,
            BluetoothClass.Device.AUDIO_VIDEO_VIDEO_DISPLAY_AND_LOUDSPEAKER
        )
    }
}
