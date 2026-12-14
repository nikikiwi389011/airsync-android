package com.sameerasw.airsync.webcam

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.sameerasw.airsync.R
import com.sameerasw.airsync.mac.MacCompanion
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * What this phone shows while it's the Mac's webcam: black, with what can be changed, like the question while it's mirrored.
 * The screen stays on, but gets dark until it's touched. Also works on the lock screen.
 */
class WebcamActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val main = Handler(Looper.getMainLooper())
    private val dim = Runnable { setDimmed(true) }
    private var wasOn = false
    private lateinit var content: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        isOpen = true
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(32), dp(48), dp(32), dp(48))
        }
        setContentView(ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(Color.BLACK)
            addView(content)
        })
        if (Build.VERSION.SDK_INT >= 30) {
            window.insetsController?.apply {
                hide(WindowInsets.Type.systemBars())
                systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        }
        scope.launch { PhoneCamera.state.collect(::show) }
        begin()
    }

    override fun onNewIntent(intent: android.content.Intent?) {
        super.onNewIntent(intent)
        begin()
    }

    private fun begin() {
        if (WebcamService.request == null) {
            // It stopped before this was opened.
            if (PhoneCamera.state.value == null) finish()
        } else if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            WebcamService.start(this)
        } else {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
        }
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        when (results.firstOrNull()) {
            PackageManager.PERMISSION_GRANTED -> WebcamService.start(this)
            // Interrupted, such as by another question.
            null -> Unit
            else -> {
                WebcamService.cancel(this)
                MacCompanion.send("webcamState", JSONObject().put("on", false).put("problem", "permission"))
                finish()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        setDimmed(false)
    }

    override fun onPause() {
        super.onPause()
        main.removeCallbacks(dim)
    }

    override fun onDestroy() {
        isOpen = false
        scope.cancel()
        main.removeCallbacks(dim)
        super.onDestroy()
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        setDimmed(false)
    }

    /** Saves power, and nothing burns in. */
    private fun setDimmed(on: Boolean) {
        main.removeCallbacks(dim)
        window.attributes = window.attributes.apply {
            screenBrightness = if (on) 0.01f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
        content.animate().alpha(if (on) 0.35f else 1f).setDuration(300).start()
        if (!on) main.postDelayed(dim, DIM_MS)
    }

    private fun show(state: PhoneCamera.State?) {
        if (state == null) {
            if (wasOn) return finish()
        } else wasOn = true
        content.removeAllViews()
        add(text(getString(R.string.webcam_title), 24f, bold = true), 0)
        add(text(getString(if (state == null) R.string.webcam_starting else R.string.webcam_text), 16f, alpha = 0.75f), 12)
        if (state != null) {
            val front = state.lens.front
            val lenses = state.lenses.indices.filter { state.lenses[it].front == front }
            if (lenses.size > 1) {
                val row = LinearLayout(this).apply { gravity = Gravity.CENTER }
                for (index in lenses) {
                    val isChosen = index == state.index
                    val button = button(state.lenses[index].label, if (isChosen) Color.WHITE else GRAY, if (isChosen) Color.BLACK else Color.WHITE) {
                        PhoneCamera.choose(index)
                    }
                    button.setPadding(dp(4), 0, dp(4), 0)
                    row.addView(button, LinearLayout.LayoutParams(dp(64), dp(56)).apply { setMargins(dp(5), 0, dp(5), 0) })
                }
                add(row, 32)
            }
            if (state.lenses.any { it.front != front }) {
                add(button(getString(if (front) R.string.webcam_back else R.string.webcam_front), GRAY, Color.WHITE) { PhoneCamera.flip() }, 20)
            }
            // The camera stays on.
            add(button(getString(R.string.mirror_guard_show), GRAY, Color.WHITE, ::finish), 12)
        }
        add(button(getString(R.string.webcam_stop), Color.WHITE, Color.BLACK) {
            WebcamService.cancel(this)
            PhoneCamera.stop()
            finish()
        }, 12)
    }

    private fun add(view: View, top: Int) = content.addView(
        view,
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(top)
        }
    )

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun text(label: String, size: Float, alpha: Float = 1f, bold: Boolean = false) = TextView(this).apply {
        text = label
        textSize = size
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        this.alpha = alpha
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    private fun button(label: String, background: Int, color: Int, onClick: () -> Unit) = text(label, 16f, bold = true).apply {
        setTextColor(color)
        val shape = GradientDrawable().apply { cornerRadius = dp(28).toFloat(); setColor(background) }
        this.background = RippleDrawable(ColorStateList.valueOf(0x40808080), shape, shape)
        minHeight = dp(56)
        setPadding(dp(24), 0, dp(24), 0)
        setOnClickListener { onClick() }
    }

    internal companion object {
        private const val DIM_MS = 8_000L
        private val GRAY = 0xFF3A3A3C.toInt()
        @Volatile var isOpen = false
            private set

        fun open(context: Context) = context.startActivity(WebcamService.activity(context))
    }
}
