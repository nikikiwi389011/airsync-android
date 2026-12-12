package com.sameerasw.airsync.mac

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Handler
import android.os.SystemClock
import androidx.core.content.ContextCompat
import org.json.JSONObject

/**
 * While the Mac plays the phone's sound, the phone's volume keys and slider change the Mac's volume, as that's
 * where the headphones are. Android keeps a separate level for sound going to the Mac, so this watches that one
 * and puts it back after every change. Main thread only.
 */
internal class MacVolumeRelay(
    private val context: Context,
    private val main: Handler,
    /** True once the phone's media goes to the Mac. Null if this Android version can't tell. */
    private val goesToMac: () -> Boolean?
) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private var active = false
    private var startUntil = 0L
    private val begin = Runnable { begin() }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.getIntExtra(EXTRA_STREAM, -1) != AudioManager.STREAM_MUSIC) return
            val level = intent.getIntExtra(EXTRA_LEVEL, -1)
            val before = intent.getIntExtra(EXTRA_LEVEL_BEFORE, -1)
            val held = held ?: return
            // Going back to the held level is this putting it back.
            if (level < 0 || before < 0 || level == held || level == before || goesToMac() != true) return
            MacCompanion.send("audioVolume", JSONObject().put("steps", level - before))
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, held, 0)
        }
    }

    /** Takes effect once the Mac has the phone's sound, which can be a moment later. */
    fun start() {
        if (active) return
        startUntil = SystemClock.elapsedRealtime() + START_MS
        main.removeCallbacks(begin)
        begin()
    }

    fun stop() {
        main.removeCallbacks(begin)
        if (!active) return
        active = false
        held = null
        context.unregisterReceiver(receiver)
    }

    private fun begin() {
        if (goesToMac() != true) {
            if (SystemClock.elapsedRealtime() < startUntil) main.postDelayed(begin, 200)
            return
        }
        active = true
        // Nearly as loud as the Mac's own sound. At the very top, pressing volume up would change nothing to notice.
        val level = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC) - 1
        held = level
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, level, 0)
        ContextCompat.registerReceiver(
            context, receiver, IntentFilter("android.media.VOLUME_CHANGED_ACTION"), ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    companion object {
        private const val START_MS = 8000L
        private const val EXTRA_STREAM = "android.media.EXTRA_VOLUME_STREAM_TYPE"
        private const val EXTRA_LEVEL = "android.media.EXTRA_VOLUME_STREAM_VALUE"
        private const val EXTRA_LEVEL_BEFORE = "android.media.EXTRA_PREV_VOLUME_STREAM_VALUE"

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
