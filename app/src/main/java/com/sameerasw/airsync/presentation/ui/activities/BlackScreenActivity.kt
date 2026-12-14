package com.sameerasw.airsync.presentation.ui.activities

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import com.sameerasw.airsync.mac.ScreenKeeper

/** A black screen that stays on, over the lock screen. See [ScreenKeeper]. It can also just turn the screen on. */
class BlackScreenActivity : Activity() {
    private val sleepReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = finishAndRemoveTask()
    }
    private var isWaitingForSleep = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        if (!intent.getBooleanExtra(BLACK, false)) {
            window.decorView.postDelayed(::finishAndRemoveTask, WAKE_MS)
            return
        }
        if (!ScreenKeeper.opened(this)) {
            finishAndRemoveTask()
            return
        }
        setContentView(View(this).apply { setBackgroundColor(Color.BLACK) })
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.attributes = window.attributes.apply {
            screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_OFF
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        window.insetsController?.apply {
            systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsets.Type.systemBars())
        }
    }

    /** The windows are closed. */
    fun letSleep() {
        if (isWaitingForSleep || isDestroyed) return
        isWaitingForSleep = true
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        registerReceiver(sleepReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF))
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_UP) finishAndRemoveTask()
        return true
    }

    override fun onDestroy() {
        if (isWaitingForSleep) unregisterReceiver(sleepReceiver)
        ScreenKeeper.closed(this)
        super.onDestroy()
    }

    companion object {
        private const val BLACK = "black"
        private const val WAKE_MS = 400L

        internal fun intent(context: Context, black: Boolean): Intent = Intent(context, BlackScreenActivity::class.java)
            .putExtra(BLACK, black)
            .addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
            )
    }
}
