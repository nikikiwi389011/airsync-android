package com.sameerasw.airsync.mac

import android.app.ActivityOptions
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import com.sameerasw.airsync.presentation.ui.activities.BlackScreenActivity

/**
 * Keeps this screen from turning off while the Mac shows apps of this phone in windows, as Android pauses them then.
 *
 * Once the phone has gone to sleep and locked, a black screen comes up over the lock screen and stays. Touching it or
 * pressing the power button goes to the lock screen as usual, and it's back once the phone sleeps again. Main thread only.
 */
internal object ScreenKeeper {
    private const val TAG = "ScreenKeeper"
    private const val SETTLE_MS = 300L

    /** Phones can lock a few seconds after their screen turns off. */
    private const val LOCK_MS = 12_000L

    /** The Mac can be back soon, and says then which windows there are. */
    private const val DISCONNECTED_MS = 20_000L
    private val main = Handler(Looper.getMainLooper())

    /** One for each window. */
    private val displays = mutableSetOf<Int>()
    private var context: Context? = null
    private var screen: BlackScreenActivity? = null
    private var waitUntil = 0L

    private val cover = Runnable { coverOnceLocked() }
    private val giveUp = Runnable {
        displays.clear()
        update()
    }

    private val sleepReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val black = screen
            if (black == null) return coverSoon()
            // Only the power button can do this, so someone wants to see the phone.
            black.finishAndRemoveTask()
            screen = null
            main.postDelayed({ if (this@ScreenKeeper.context != null) open(black = false) }, SETTLE_MS)
        }
    }

    fun setDisplay(context: Context, display: Int, shown: Boolean) {
        main.removeCallbacks(giveUp)
        if (shown) displays += display else displays -= display
        if (this.context == null && displays.isEmpty()) return
        val app = context.applicationContext
        if (this.context == null) {
            this.context = app
            app.registerReceiver(sleepReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF))
            if (!app.getSystemService(PowerManager::class.java).isInteractive) coverSoon()
        }
        update()
    }

    fun disconnected() {
        if (context != null) main.postDelayed(giveUp, DISCONNECTED_MS)
    }

    fun stop() {
        displays.clear()
        update()
    }

    private fun update() {
        val app = context ?: return
        if (displays.isNotEmpty()) return
        main.removeCallbacks(giveUp)
        main.removeCallbacks(cover)
        app.unregisterReceiver(sleepReceiver)
        context = null
        // Stays black until the phone sleeps by itself, rather than lighting up.
        screen?.letSleep()
        screen = null
    }

    private fun coverSoon() {
        waitUntil = System.currentTimeMillis() + LOCK_MS
        main.removeCallbacks(cover)
        main.postDelayed(cover, SETTLE_MS)
    }

    /** Turning the screen on sooner could keep the phone from locking. */
    private fun coverOnceLocked() {
        val app = context ?: return
        if (screen != null || app.getSystemService(PowerManager::class.java).isInteractive) return
        val keyguard = app.getSystemService(KeyguardManager::class.java)
        when {
            !keyguard.isDeviceSecure || keyguard.isDeviceLocked -> open(black = true)
            System.currentTimeMillis() < waitUntil -> main.postDelayed(cover, SETTLE_MS)
            else -> Log.w(TAG, "The phone doesn't lock, so it's left asleep")
        }
    }

    private fun open(black: Boolean) {
        val app = context ?: return
        try {
            app.startActivity(BlackScreenActivity.intent(app, black), ActivityOptions.makeCustomAnimation(app, 0, 0).toBundle())
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't keep the screen on", e)
        }
    }

    /** False if it isn't needed anymore. */
    fun opened(activity: BlackScreenActivity): Boolean {
        if (context == null) return false
        screen = activity
        return true
    }

    fun closed(activity: BlackScreenActivity) {
        if (screen === activity) screen = null
    }
}
