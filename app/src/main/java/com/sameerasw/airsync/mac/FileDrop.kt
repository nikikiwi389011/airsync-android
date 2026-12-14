package com.sameerasw.airsync.mac

import android.accessibilityservice.AccessibilityService
import android.content.ClipDescription
import android.content.ContentResolver
import android.content.Context
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Parcel
import android.util.Log
import android.view.Display
import android.view.DragEvent
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import com.sameerasw.airsync.presentation.ui.activities.MirrorDropActivity
import com.sameerasw.airsync.presentation.ui.activities.QuickShareSendActivity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject

/**
 * Sends files to the Mac that are dragged from any app to Essentials' Island, or out of the Mac's mirror.
 *
 * Android tells every window about a drag, so an invisible one of AirSync's accessibility service waits for files.
 * While they're dragged, another one lies on top of the Island and takes the drop. Only an activity gets to read
 * what was dropped, so it's passed on to [QuickShareSendActivity].
 *
 * If it's the Mac's pointer that drags them in its mirror, the Island isn't offered. The Mac says so, and also when the
 * pointer leaves the mirror. The window then covers the whole screen, and once it's there the
 * Mac lets go, so that [MirrorDropActivity] gets the files. Main thread only.
 */
object FileDrop {
    private const val TAG = "FileDrop"
    private const val RAISE_MS = 700L

    /** Long enough for the Mac to say that the files are dragged in its mirror. */
    private const val OFFER_MS = 120L

    /** The Island's window can be in between for a moment while it opens. */
    private const val EXIT_MS = 150L

    /** Long enough for a new window to get touches. */
    private const val SETTLE_MS = 80L
    private val main = Handler(Looper.getMainLooper())

    enum class State {
        /** Files are being dragged. */
        DRAGGING,

        /** They're over the Island. */
        OVER
    }

    private val mutableState = MutableStateFlow<State?>(null)
    val state: StateFlow<State?> = mutableState

    /** How far down the Island reaches, in pixels, and how far it does once it's open. */
    private var compactBottom = 0
    private var expandedBottom = 0

    private var service: AccessibilityService? = null

    /** By display. Apps that the Mac shows in windows have displays of their own. */
    private val listeners = mutableMapOf<Int, View>()

    /** Where the files are dragged. */
    private var place: Context? = null
    private var target: View? = null
    private var dropped: DragEvent? = null
    private var dragging = false

    /** The Mac's pointer drags them in its mirror, rather than a finger here. */
    private var inMirror = false

    /** The files are leaving the Mac's mirror. */
    private var leaving = false

    private val offer = Runnable { offerIsland() }

    private val exit = Runnable { setOver(false) }

    private val raise = Runnable {
        // The Island's own window can have come up after it.
        if (target != null) replaceTarget()
    }

    /** Null while the Mac isn't there. */
    internal fun listen(next: AccessibilityService?) {
        if (next === service) return
        stop()
        listeners.values.forEach(::remove)
        listeners.clear()
        place = next
        service = next
        if (next != null) listenOn(Display.DEFAULT_DISPLAY)
    }

    private fun listenOn(display: Int, tries: Int = 5) {
        if (display in listeners) return
        val context = service?.let { onDisplay(it, display) } ?: return
        val view = View(context)
        view.setOnDragListener { _, event ->
            when (event.action) {
                DragEvent.ACTION_DRAG_STARTED -> if (!MirrorOffer.isDragging && isFile(event)) start(context)
                DragEvent.ACTION_DRAG_ENDED -> if (place === context) stop()
            }
            true
        }
        if (add(view, params(1, 1, WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE))) {
            listeners[display] = view
        } else if (tries > 1) {
            // The service can only use a new display after a moment.
            main.postDelayed({ if (service != null) listenOn(display, tries - 1) }, 500)
        }
    }

    /** For windows there. Null if it's gone. */
    internal fun onDisplay(service: AccessibilityService, display: Int): Context? {
        if (display == Display.DEFAULT_DISPLAY) return service
        return try {
            service.getSystemService(DisplayManager::class.java).getDisplay(display)?.let(service::createDisplayContext)
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't use display $display", e)
            null
        }
    }

    internal fun setIsland(compactBottom: Int, expandedBottom: Int) {
        if (this.compactBottom == compactBottom && this.expandedBottom == expandedBottom) return
        this.compactBottom = compactBottom
        this.expandedBottom = expandedBottom
        resize()
    }

    internal fun tell(action: String, data: JSONObject = JSONObject()) = MacCompanion.send("fileDrag", data.put("action", action))

    internal fun macSaid(action: String, id: String) {
        when (action) {
            "mirror" -> if (dragging) {
                inMirror = true
                stopOffering()
            }
            "take" -> if (dragging && !leaving) {
                leaving = true
                mutableState.value = null
                main.removeCallbacks(offer)
                main.removeCallbacks(raise)
                replaceTarget()
            }
            "leave" -> if (leaving) {
                leaving = false
                stopOffering()
                if (dragging) offerIsland()
            }
            // Not about a drag: a window of the Mac's has this display now, or its display is gone.
            "display" -> id.toIntOrNull()?.let { listenOn(it) }
            "displayGone" -> id.toIntOrNull()?.takeIf { it != Display.DEFAULT_DISPLAY }?.let { listeners.remove(it) }?.let(::remove)
            "done" -> service?.let { MirrorDropActivity.clear(it, id) }
        }
    }

    /** What was dropped last. Only once. */
    internal fun take(): DragEvent? = dropped.also { dropped = null }

    internal fun uris(event: DragEvent): List<Uri> {
        val clip = event.clipData ?: return emptyList()
        // Not file paths: they'd be read as AirSync itself.
        return (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }.filter { it.scheme == ContentResolver.SCHEME_CONTENT }
    }

    /** Text is dragged far more often, mostly within an app. */
    private fun isFile(event: DragEvent): Boolean {
        val description: ClipDescription = event.clipDescription ?: return false
        val types = (0 until description.mimeTypeCount).map(description::getMimeType)
        Log.d(TAG, "Drag of ${types.distinct()}")
        return types.any { !it.startsWith("text/plain") && !it.startsWith("text/html") && !it.contains("vnd.android.") }
    }

    private fun start(context: Context) {
        place = context
        dragging = true
        inMirror = false
        tell("start")
        main.postDelayed(offer, OFFER_MS)
    }

    private fun offerIsland() {
        if (inMirror || place !== service || !MergedSound.islandConnected.value) return
        mutableState.value = State.DRAGGING
        addTarget()
        main.removeCallbacks(raise)
        main.postDelayed(raise, RAISE_MS)
    }

    private fun stop() {
        if (dragging) tell("end")
        dragging = false
        leaving = false
        inMirror = false
        stopOffering()
    }

    private fun stopOffering() {
        main.removeCallbacks(offer)
        main.removeCallbacks(raise)
        main.removeCallbacks(exit)
        mutableState.value = null
        target?.let(::remove)
        target = null
    }

    private fun replaceTarget() {
        val old = target
        addTarget()
        old?.let(::remove)
    }

    private fun addTarget() {
        val view = View(place ?: return)
        view.setOnDragListener { _, event -> target !== view || onDrag(event) }
        if (add(view, targetParams())) target = view
    }

    private fun onDrag(event: DragEvent): Boolean {
        when (event.action) {
            DragEvent.ACTION_DRAG_STARTED -> if (leaving) main.postDelayed({ if (leaving) tell("ready") }, SETTLE_MS)
            DragEvent.ACTION_DRAG_ENTERED -> {
                main.removeCallbacks(exit)
                setOver(true)
            }
            DragEvent.ACTION_DRAG_EXITED -> {
                main.removeCallbacks(exit)
                main.postDelayed(exit, EXIT_MS)
            }
            DragEvent.ACTION_DROP -> return drop(event)
        }
        return true
    }

    private fun setOver(over: Boolean) {
        if (mutableState.value == null || (mutableState.value == State.OVER) == over) return
        mutableState.value = if (over) State.OVER else State.DRAGGING
        resize()
    }

    private fun drop(event: DragEvent): Boolean {
        val service = service ?: return false
        if (uris(event).isEmpty()) {
            Log.w(TAG, "Nothing that can be sent was dropped")
            return false
        }
        // Android reuses the event once this returns, but it carries the permission to read the files.
        val parcel = Parcel.obtain()
        dropped = try {
            event.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            DragEvent.CREATOR.createFromParcel(parcel)
        } finally {
            parcel.recycle()
        }
        return try {
            if (leaving) {
                // The Mac hears about the files next.
                dragging = false
                MirrorDropActivity.start(service)
            } else {
                QuickShareSendActivity.sendDropped(service)
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "Couldn't open the sender", e)
            dropped = null
            false
        }
    }

    private fun targetParams(): WindowManager.LayoutParams {
        if (leaving) return params(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT, 0)
        val density = service?.resources?.displayMetrics?.density ?: 1f
        // The Island only says how far down it reaches once something has been open in it.
        val missing = maxOf(0, statusBarHeight() - compactBottom)
        val bottom = maxOf(compactBottom, if (state.value == State.OVER) expandedBottom else 0) + missing
        return params(WindowManager.LayoutParams.MATCH_PARENT, bottom + (24 * density).toInt(), 0)
    }

    /** With the camera in it. */
    private fun statusBarHeight(): Int {
        val insets = windows()?.maximumWindowMetrics?.windowInsets ?: return 0
        return insets.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout()).top
    }

    private fun resize() {
        val view = target ?: return
        runCatching { windows()?.updateViewLayout(view, targetParams()) }
    }

    private fun params(width: Int, height: Int, flags: Int) = WindowManager.LayoutParams(
        width, height,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    }

    private fun windows() = place?.getSystemService(WindowManager::class.java)

    private fun add(view: View, params: WindowManager.LayoutParams): Boolean = try {
        view.context.getSystemService(WindowManager::class.java).addView(view, params)
        true
    } catch (e: Exception) {
        Log.w(TAG, "Couldn't add a window", e)
        false
    }

    private fun remove(view: View) {
        // Not in the middle of its own event.
        val windows = view.context.getSystemService(WindowManager::class.java)
        main.post { runCatching { windows.removeViewImmediate(view) } }
    }
}
