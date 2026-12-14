package com.sameerasw.airsync.mac

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipDescription
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.PixelFormat
import android.graphics.Point
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import android.view.Display
import android.view.DragEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.core.content.FileProvider
import com.sameerasw.airsync.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Files from the Mac that are dragged over its mirror of this phone become a drag here, so they can be dropped in apps.
 *
 * Only a touch can start a drag, so an invisible window takes the Mac's first one. The files only come once they're
 * let go of on the Mac, and the drag here is held until then. If an app doesn't take them, or there can't be a drag,
 * they go to Downloads. Main thread only.
 */
internal object MirrorOffer {
    private const val TAG = "MirrorOffer"
    private const val SETTLE_MS = 80L
    private const val TOUCH_MS = 2_000L
    private const val ARRIVE_MS = 15_000L
    private const val KEEP_MS = 3_600_000L
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private class Offer(val id: String, val folder: File, val files: List<File>, val types: List<String>) {
        var cancelled = false
        /** All files are here. */
        var complete = false
    }

    private var service: AccessibilityService? = null
    private var offer: Offer? = null
    /** Not dragged: the Mac opens them in an app once they're here. */
    private val opening = mutableMapOf<String, Offer>()
    private var window: View? = null

    /** The drag is this one, rather than one to send to the Mac. */
    var isDragging = false
        private set

    private val giveUpOnTouch = Runnable { offer?.let(::noDrag) }

    fun setService(next: AccessibilityService?) {
        if (next === service) return
        cancel()
        service = next
    }

    fun macSaid(context: Context, data: JSONObject) {
        val id = data.optString("id")
        when (data.optString("action")) {
            "enter" -> enter(context, id, data)
            "open" -> open(context, id, data)
            "openSent" -> opening.remove(id)?.let { openReady(context, it, data) }
            "cancel" -> if (offer?.id == id) cancel() else tell("offerEnded", id)
            "sent" -> offer?.takeIf { it.id == id }?.let { arrive(context, it, data.optJSONArray("sizes") ?: JSONArray()) }
        }
    }

    private fun enter(context: Context, id: String, data: JSONObject) {
        cancel()
        val next = prepare(context, id, data) ?: return tell("offerFailed", id)
        offer = next
        val canDrag = data.optBoolean("drag") && addWindow(next, data.optInt("display", Display.DEFAULT_DISPLAY))
        if (!canDrag) tell("offerSave", id, next.folder)
    }

    private fun open(context: Context, id: String, data: JSONObject) {
        val next = prepare(context, id, data) ?: return tell("openFailed", id)
        opening[id] = next
        tell("openFolder", id, next.folder)
    }

    /** The Mac starts the app itself, on the display that the app has there. */
    private fun openReady(context: Context, offer: Offer, data: JSONObject) {
        val app = data.optString("package")
        scope.launch {
            val uris = try {
                check(receive(offer, data.optJSONArray("sizes") ?: JSONArray())) { "The files didn't arrive" }
                offer.files.map { uri(context, it) }.onEach {
                    context.grantUriPermission(app, it, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Couldn't open files in $app", e)
                return@launch tell("openFailed", offer.id)
            }
            FileDrop.tell("openReady", JSONObject().put("id", offer.id).put("uris", JSONArray(uris.map(Uri::toString))))
        }
    }

    /** A folder for the files. */
    private fun prepare(context: Context, id: String, data: JSONObject): Offer? {
        val root = context.getExternalFilesDir(null)?.let { File(it, "mirror_offer") }
        val list = data.optJSONArray("files")
        if (root == null || list == null || list.length() == 0 || id.isEmpty() || !id.all(Char::isDigit)) return null
        // Apps can still read the last ones. Folders are named after when they were made.
        val limit = System.currentTimeMillis() - KEEP_MS
        root.listFiles()?.forEach { if ((it.name.toLongOrNull() ?: 0) < limit) it.deleteRecursively() }
        val folder = File(root, id)
        if (!folder.mkdirs()) return null

        val names = mutableSetOf<String>()
        val types = mutableListOf<String>()
        val files = (0 until list.length()).map { index ->
            val file = list.optJSONObject(index) ?: JSONObject()
            types += file.optString("type").ifBlank { "application/octet-stream" }
            File(folder, uniqueName(file.optString("name"), names))
        }
        return Offer(id, folder, files, types)
    }

    private fun uniqueName(name: String, taken: MutableSet<String>): String {
        val clean = name.replace(Regex("[/\\\\\\p{Cntrl}]"), "-").trimStart('.').ifBlank { "File" }
        var next = clean
        var number = 2
        while (!taken.add(next.lowercase())) {
            val ending = clean.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
            next = "${clean.removeSuffix(ending)} (${number++})$ending"
        }
        return next
    }

    private fun addWindow(offer: Offer, display: Int): Boolean {
        val service = service?.let { FileDrop.onDisplay(it, display) } ?: return false
        val view = View(service)
        view.setOnTouchListener { _, event ->
            // A finger has the touchscreen's id, and the Mac's clicks have none.
            if (event.actionMasked == MotionEvent.ACTION_DOWN && event.deviceId <= 0 && window === view && !isDragging) {
                startDrag(offer, view)
            }
            true
        }
        view.setOnDragListener { _, event ->
            if (event.action == DragEvent.ACTION_DRAG_ENDED && isDragging && window === view) ended(offer, event.result)
            true
        }
        val added = try {
            service.getSystemService(WindowManager::class.java).addView(view, params(touchable = true))
            true
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't add the window", e)
            false
        }
        if (!added) return false
        window = view
        view.post {
            main.postDelayed({ if (window === view) tell("offerReady", offer.id, offer.folder) }, SETTLE_MS)
        }
        main.postDelayed(giveUpOnTouch, TOUCH_MS)
        return true
    }

    private fun startDrag(offer: Offer, view: View) {
        main.removeCallbacks(giveUpOnTouch)
        val context = view.context
        val started = try {
            val clip = ClipData(
                ClipDescription("AirSync", offer.types.distinct().toTypedArray()), ClipData.Item(uri(context, offer.files[0]))
            )
            offer.files.drop(1).forEach { clip.addItem(ClipData.Item(uri(context, it))) }
            isDragging = true
            view.startDragAndDrop(clip, NoShadow, null, View.DRAG_FLAG_GLOBAL or View.DRAG_FLAG_GLOBAL_URI_READ)
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't start the drag", e)
            false
        }
        Log.d(TAG, "Drag of ${offer.types.distinct()} started: $started")
        if (!started) {
            isDragging = false
            return noDrag(offer)
        }
        // What's below takes the drop.
        runCatching {
            view.context.getSystemService(WindowManager::class.java).updateViewLayout(view, params(touchable = false))
        }
        tell("offerStarted", offer.id)
    }

    private fun uri(context: Context, file: File) = FileProvider.getUriForFile(context, "${context.packageName}.mirroroffer", file)

    private fun noDrag(offer: Offer) {
        Log.w(TAG, "There can't be a drag")
        removeWindow()
        tell("offerSave", offer.id, offer.folder)
    }

    private fun ended(offer: Offer, taken: Boolean) {
        Log.d(TAG, "Drag ended, taken: $taken, cancelled: ${offer.cancelled}")
        isDragging = false
        removeWindow()
        when {
            offer.cancelled -> tell("offerEnded", offer.id)
            // Too early, so they're saved once they're here.
            !offer.complete -> return tell("offerSave", offer.id, offer.folder)
            taken -> tell("offerTaken", offer.id)
            else -> return save(offer)
        }
        if (this.offer === offer) this.offer = null
    }

    /** Also if there's nothing to cancel, as the Mac waits for the answer. */
    private fun cancel() {
        val offer = offer ?: return
        offer.cancelled = true
        scope.launch(Dispatchers.IO) { offer.folder.deleteRecursively() }
        val view = window
        if (isDragging && view != null) {
            view.cancelDragAndDrop()
            // It normally ends at once.
            main.postDelayed({ if (isDragging && window === view) ended(offer, false) }, 500)
        } else {
            removeWindow()
            this.offer = null
            tell("offerEnded", offer.id)
        }
    }

    private fun arrive(context: Context, offer: Offer, sizes: JSONArray) {
        scope.launch {
            val worked = receive(offer, sizes)
            if (this@MirrorOffer.offer !== offer || offer.cancelled) return@launch
            if (!worked) {
                Log.w(TAG, "The files didn't arrive")
                tell("offerFailed", offer.id)
                cancel()
                return@launch
            }
            offer.complete = true
            // The Mac lets go now.
            if (isDragging) tell("offerArrived", offer.id) else save(offer, context)
        }
    }

    private suspend fun receive(offer: Offer, sizes: JSONArray): Boolean = withContext(Dispatchers.IO) {
        // ADB can be done a moment before the files are.
        val parts = offer.files.indices.map { File(offer.folder, "part$it") }
        val until = System.currentTimeMillis() + ARRIVE_MS
        while (!parts.indices.all { parts[it].length() == sizes.optLong(it, -1) }) {
            if (System.currentTimeMillis() > until) return@withContext false
            delay(50)
        }
        parts.indices.all { parts[it].renameTo(offer.files[it]) }
    }

    private fun save(offer: Offer, context: Context? = service) {
        if (this.offer === offer) this.offer = null
        if (context == null) return tell("offerFailed", offer.id)
        scope.launch {
            val worked = withContext(Dispatchers.IO) {
                offer.files.indices.count { saveToDownloads(context, offer.files[it], offer.types[it]) } == offer.files.size
            }
            withContext(Dispatchers.IO) { offer.folder.deleteRecursively() }
            if (worked) {
                Toast.makeText(
                    context, context.resources.getQuantityString(R.plurals.mirror_offer_saved, offer.files.size, offer.files.size), Toast.LENGTH_SHORT
                ).show()
            }
            tell(if (worked) "offerSaved" else "offerFailed", offer.id)
        }
    }

    private fun saveToDownloads(context: Context, file: File, type: String): Boolean {
        val resolver = context.contentResolver
        val target = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, file.name)
            put(MediaStore.Downloads.MIME_TYPE, type)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }) ?: return false
        return try {
            val output = resolver.openOutputStream(target) ?: error("Nowhere to write")
            output.use { to -> file.inputStream().use { it.copyTo(to, 1 shl 18) } }
            resolver.update(target, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Couldn't save a file", e)
            resolver.delete(target, null, null)
            false
        }
    }

    private fun tell(action: String, id: String, folder: File? = null) {
        val data = JSONObject().put("id", id)
        if (folder != null) data.put("path", folder.path)
        FileDrop.tell(action, data)
    }

    private fun removeWindow() {
        main.removeCallbacks(giveUpOnTouch)
        val view = window ?: return
        window = null
        val windows = view.context.getSystemService(WindowManager::class.java)
        // Not in the middle of its own event.
        main.post { runCatching { windows.removeViewImmediate(view) } }
    }

    private fun params(touchable: Boolean) = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        (if (touchable) 0 else WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT
    ).apply { layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS }

    /** The Mac already shows the files at its pointer. */
    private object NoShadow : View.DragShadowBuilder() {
        override fun onProvideShadowMetrics(size: Point, touch: Point) {
            size.set(1, 1)
            touch.set(0, 0)
        }

        override fun onDrawShadow(canvas: Canvas) = Unit
    }
}
