package com.sameerasw.airsync.mac

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Handler
import android.os.SystemClock
import android.provider.MediaStore
import android.view.KeyEvent
import android.view.ViewConfiguration
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject

/**
 * While the Mac plays the phone's sound, the phone's volume keys and slider change the Mac's volume, as that's
 * where the headphones are. Main thread only.
 *
 * AirSync's accessibility service passes on the keys, so the phone's own level and slider aren't involved.
 * Without it, and for the slider, this watches the level Android keeps for sound going to the Mac, and puts it
 * back after every change.
 *
 * While the phone plays the Mac's sound instead, the keys always change the phone's media volume. Android would
 * give them to an app that controls playback elsewhere, like Spotify when it plays on the Mac.
 */
internal class MacVolumeRelay(
    private val context: Context,
    private val main: Handler,
    /** True once the phone's media goes to the Mac. Null if this Android version can't tell. */
    private val goesToMac: () -> Boolean?
) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private var startUntil = 0L

    /** The phone plays the Mac's sound. */
    var playsMac = false
        set(value) {
            field = value
            keys.value = value || active.value
        }
    private val begin = Runnable { begin() }
    private var cameras = emptySet<String>()

    private var pressed = KeyEvent.KEYCODE_UNKNOWN
    private var pressedAt = 0L
    /** Other apps can answer the same key press by changing the phone's level, which would count it twice. */
    private var ownKeyUntil = 0L
    private var showUntil = 0L
    private val hide = Runnable { changing.value = false }
    private val repeat = object : Runnable {
        override fun run() {
            if (!canChange() || SystemClock.uptimeMillis() - pressedAt > MAX_HOLD_MS) return
            step(if (pressed == KeyEvent.KEYCODE_VOLUME_UP) 1 else -1)
            main.postDelayed(this, REPEAT_MS)
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.getIntExtra(EXTRA_STREAM, -1) != AudioManager.STREAM_MUSIC) return
            val level = intent.getIntExtra(EXTRA_LEVEL, -1)
            val before = intent.getIntExtra(EXTRA_LEVEL_BEFORE, -1)
            val held = held ?: return
            // Going back to the held level is this putting it back.
            if (level < 0 || before < 0 || level == held || level == before || goesToMac() != true) return
            if (SystemClock.uptimeMillis() > ownKeyUntil) step(level - before)
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, held, 0)
        }
    }

    /** Takes effect once the Mac has the phone's sound, which can be a moment later. */
    fun start() {
        if (active.value) return
        startUntil = SystemClock.elapsedRealtime() + START_MS
        main.removeCallbacks(begin)
        begin()
    }

    fun stop() {
        main.removeCallbacks(begin)
        main.removeCallbacks(repeat)
        main.removeCallbacks(hide)
        showUntil = 0
        changing.value = false
        level.value = null
        if (!active.value) return
        active.value = false
        keys.value = playsMac
        held = null
        context.unregisterReceiver(receiver)
    }

    private fun begin() {
        if (goesToMac() != true) {
            if (SystemClock.elapsedRealtime() < startUntil) main.postDelayed(begin, 200)
            return
        }
        // Their volume keys take pictures.
        cameras = context.packageManager.queryIntentActivities(Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA), 0)
            .mapTo(HashSet()) { it.activityInfo.packageName }
        // Nearly as loud as the Mac's own sound. At the very top, moving the slider up would change nothing to notice.
        val level = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC) - 1
        held = level
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, level, 0)
        ContextCompat.registerReceiver(
            context, receiver, IntentFilter("android.media.VOLUME_CHANGED_ACTION"), ContextCompat.RECEIVER_NOT_EXPORTED
        )
        active.value = true
        keys.value = true
    }

    /** Returns true to keep the key press from changing the phone's volume. */
    fun onKey(event: KeyEvent, foregroundApp: String?): Boolean {
        val key = event.keyCode
        if (key != KeyEvent.KEYCODE_VOLUME_UP && key != KeyEvent.KEYCODE_VOLUME_DOWN) return false
        if (event.action == KeyEvent.ACTION_UP) {
            if (key != pressed) return false
            main.removeCallbacks(repeat)
            pressed = KeyEvent.KEYCODE_UNKNOWN
            ownKeyUntil = SystemClock.uptimeMillis() + OWN_KEY_MS
            return true
        }
        if (event.repeatCount > 0) return key == pressed
        main.removeCallbacks(repeat)
        pressed = KeyEvent.KEYCODE_UNKNOWN
        if (!canChange() || foregroundApp in cameras) return false
        pressed = key
        pressedAt = SystemClock.uptimeMillis()
        step(if (key == KeyEvent.KEYCODE_VOLUME_UP) 1 else -1)
        ownKeyUntil = pressedAt + MAX_HOLD_MS
        main.postDelayed(repeat, ViewConfiguration.getKeyRepeatTimeout().toLong())
        return true
    }

    /** During calls and alarms, and while the phone rings, the keys are for those. */
    private fun canChange() = audio.mode == AudioManager.MODE_NORMAL &&
        (if (active.value) goesToMac() == true else playsMac) &&
        audio.activePlaybackConfigurations.none { it.audioAttributes.usage == AudioAttributes.USAGE_ALARM }

    private fun step(steps: Int) {
        if (!active.value) {
            val direction = if (steps > 0) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
            audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
            return
        }
        showUntil = SystemClock.uptimeMillis() + SHOW_MS
        MacCompanion.send("audioVolume", JSONObject().put("steps", steps))
    }

    /** The Mac sends its volume after each change, also ones made there. */
    fun macVolume(volume: Int) {
        level.value = volume.coerceIn(0, 100)
        val left = showUntil - SystemClock.uptimeMillis()
        if (left <= 0) return
        changing.value = true
        main.removeCallbacks(hide)
        main.postDelayed(hide, left)
    }

    companion object {
        private const val START_MS = 8000L
        private const val MAX_HOLD_MS = 10_000L
        private const val REPEAT_MS = 100L
        private const val OWN_KEY_MS = 500L
        private const val SHOW_MS = 1500L
        private const val EXTRA_STREAM = "android.media.EXTRA_VOLUME_STREAM_TYPE"
        private const val EXTRA_LEVEL = "android.media.EXTRA_VOLUME_STREAM_VALUE"
        private const val EXTRA_LEVEL_BEFORE = "android.media.EXTRA_PREV_VOLUME_STREAM_VALUE"

        private val active = MutableStateFlow(false)
        private val level = MutableStateFlow<Int?>(null)
        private val changing = MutableStateFlow(false)

        private val keys = MutableStateFlow(false)

        /** Whether [onKey] needs the phone's volume keys. */
        val wantsKeys: StateFlow<Boolean> = keys

        /** The Mac's volume in percent, while it plays the phone's sound. */
        val macLevel: StateFlow<Int?> = level

        /** True for a moment after the phone changed the Mac's volume. */
        val isChanging: StateFlow<Boolean> = changing

        @Volatile
        private var held: Int? = null

        /**
         * The level to use when the phone's volume is set from the Mac's menu. While the Mac plays the phone's
         * sound, that makes the phone quieter than the Mac, and isn't passed on.
         */
        fun levelToSet(level: Int, max: Int): Int {
            if (held == null) return level
            return level.coerceIn(1, max - 1).also { held = it }
        }
    }
}
