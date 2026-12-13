package com.sameerasw.airsync.mac

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.sameerasw.airsync.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject

/**
 * The Mac can turn off this phone's screen while mirroring it. The phone still works then, so it looks locked but
 * may not be, and touching it would use whatever is open.
 *
 * Until the screen is back on, touches do nothing but ask whether to show the screen or end mirroring. Both lock the
 * phone, in case whoever touched it isn't its owner. Clicks from the Mac aren't touches, so they keep working.
 *
 * Needs Android 14 and AirSync's accessibility service. Main thread only.
 */
internal object MirrorGuard {
    private const val TAG = "MirrorGuard"
    private const val ASK_MS = 12_000L
    private const val DISCONNECTED_MS = 20_000L
    private val main = Handler(Looper.getMainLooper())

    private val mutableWantsTouches = MutableStateFlow(false)
    /** While true, the accessibility service takes all touches and passes them to [onTouch]. */
    val wantsTouches: StateFlow<Boolean> = mutableWantsTouches

    private val mutableShown = MutableStateFlow(false)
    /** This screen was turned back on here, and the Mac still mirrors it. */
    val shown: StateFlow<Boolean> = mutableShown

    private var screenOff = false
    private var question: View? = null
    private var service: AccessibilityService? = null

    private val giveUpAsking = Runnable { turnOffAgain() }
    private val giveUpWaiting = Runnable {
        Log.d(TAG, "The Mac is gone, locking")
        service?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN)
        release()
    }

    // Waking the phone turns the screen on normally. Also needed while disconnected.
    private val sleepReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = release()
    }

    fun setService(next: AccessibilityService?) {
        if (next === service) return
        service?.let {
            closeQuestion()
            runCatching { it.unregisterReceiver(sleepReceiver) }
        }
        service = next
        next?.registerReceiver(sleepReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF))
    }

    /** The Mac turned the screen off or back on, or it was turned back on here. */
    fun setScreenOff(off: Boolean, shown: Boolean) {
        mutableShown.value = shown
        main.removeCallbacks(giveUpWaiting)
        if (!off) return release()
        screenOff = true
        if (question == null) mutableWantsTouches.value = true
    }

    /** It can come back within a moment, and says then whether the screen is still off. */
    fun disconnected() {
        mutableShown.value = false
        if (!screenOff) return
        main.removeCallbacks(giveUpWaiting)
        main.postDelayed(giveUpWaiting, DISCONNECTED_MS)
    }

    fun release() {
        main.removeCallbacks(giveUpWaiting)
        screenOff = false
        mutableWantsTouches.value = false
        closeQuestion()
    }

    fun onTouch(event: MotionEvent) {
        if (event.actionMasked == MotionEvent.ACTION_UP && screenOff && question == null) ask()
    }

    private fun ask() {
        val service = service ?: return
        val view = questionView(service)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.OPAQUE
        )
        if (Build.VERSION.SDK_INT >= 30) {
            params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        try {
            service.getSystemService(WindowManager::class.java).addView(view, params)
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't ask", e)
            return
        }
        question = view
        // The question takes them now, and covers everything else.
        mutableWantsTouches.value = false
        // Only the Mac can turn the screen on. By then, what's open is covered.
        main.postDelayed({ if (question === view) answer("ask") }, 100)
        main.postDelayed(giveUpAsking, ASK_MS)
    }

    /** From the Island. The phone doesn't lock, as touches are blocked again until it does. */
    fun turnScreenOff() = answer("hide")

    /** From the Island. The screen stays on, so it's clear that the phone isn't locked. */
    fun endMirroring() = answer("end")

    private fun answer(action: String) = MacCompanion.send("mirrorTouch", JSONObject().put("action", action))

    /** Nobody answered, or it was touched by accident. */
    private fun turnOffAgain() {
        val view = question ?: return
        main.removeCallbacks(giveUpAsking)
        answer("off")
        // Stays until the screen is off, so nothing shows in between.
        main.postDelayed({
            if (question !== view) return@postDelayed
            closeQuestion()
            if (screenOff) mutableWantsTouches.value = true
        }, 600)
    }

    private fun lockAnd(action: String) {
        val view = question ?: return
        main.removeCallbacks(giveUpAsking)
        val locked = service?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN) == true
        if (!locked) Log.w(TAG, "Couldn't lock the phone")
        answer(action)
        // Falling asleep closes it sooner.
        main.postDelayed({ if (question === view) release() }, 2_000)
    }

    private fun closeQuestion() {
        main.removeCallbacks(giveUpAsking)
        question?.let { view ->
            runCatching { service?.getSystemService(WindowManager::class.java)?.removeViewImmediate(view) }
        }
        question = null
    }

    // Plain views, as Compose needs more than a service has.
    private fun questionView(context: Context): View {
        val density = context.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        fun text(id: Int, size: Float, alpha: Float = 1f, bold: Boolean = false) = TextView(context).apply {
            setText(id)
            textSize = size
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            this.alpha = alpha
            if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        fun button(id: Int, background: Int, color: Int, onClick: () -> Unit) = text(id, 16f, bold = true).apply {
            setTextColor(color)
            val shape = GradientDrawable().apply { cornerRadius = dp(28).toFloat(); setColor(background) }
            this.background = RippleDrawable(ColorStateList.valueOf(0x40808080), shape, shape)
            minHeight = dp(56)
            setPadding(dp(24), 0, dp(24), 0)
            setOnClickListener { onClick() }
        }
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK)
            setPadding(dp(32), dp(48), dp(32), dp(48))
            fun add(view: View, top: Int) = addView(
                view,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { topMargin = dp(top) }
            )
            add(text(R.string.mirror_guard_title, 24f, bold = true), 0)
            add(text(R.string.mirror_guard_text, 16f, alpha = 0.75f), 12)
            add(button(R.string.mirror_guard_show, Color.WHITE, Color.BLACK) { lockAnd("show") }, 32)
            add(button(R.string.mirror_guard_end, 0xFF3A3A3C.toInt(), Color.WHITE) { lockAnd("end") }, 12)
            add(button(R.string.mirror_guard_keep, Color.TRANSPARENT, 0xCCFFFFFF.toInt()) { turnOffAgain() }, 12)
        }
    }
}
