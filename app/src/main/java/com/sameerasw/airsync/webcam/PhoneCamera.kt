package com.sameerasw.airsync.webcam

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.OrientationEventListener
import android.view.Surface
import com.sameerasw.airsync.mac.MacCompanion
import com.sameerasw.airsync.utils.WebSocketUtil
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * This phone's camera as the Mac's webcam. The camera draws straight into the encoder, and [WebcamStream] sends the result.
 * Runs on its own thread, and [WebcamService] keeps it going while other apps are open.
 */
internal object PhoneCamera {
    private const val TAG = "PhoneCamera"

    class Lens(val cameraId: String, val zoom: Float, val label: String, val front: Boolean)

    data class State(val lenses: List<Lens>, val index: Int) {
        val lens get() = lenses[index]
    }

    private val mutableState = MutableStateFlow<State?>(null)
    /** Null while it's off. */
    val state: StateFlow<State?> = mutableState

    private val thread by lazy { HandlerThread("webcam").apply { start() } }
    private val handler by lazy { Handler(thread.looper) }

    private var context: Context? = null
    private var stream: WebcamStream? = null
    /** A larger picture, as the Mac follows a face in it. */
    private var wide = false
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var encoder: MediaCodec? = null
    private var surface: Surface? = null
    /** Ignores answers that are about a camera from before. */
    private var run = 0
    private var orientation: OrientationEventListener? = null
    @Volatile private var deviceTurn = 0
    @Volatile private var turns = 0

    /** Any thread. */
    fun start(context: Context, sessionId: String, wide: Boolean) {
        val app = context.applicationContext
        handler.post {
            stopNow(null)
            val id = runCatching { android.util.Base64.decode(sessionId, android.util.Base64.DEFAULT) }.getOrNull()
            val key = id?.let { WebSocketUtil.deriveKey("airsync-webcam".toByteArray() + it) }
            val lenses = runCatching { findLenses(app) }.onFailure { Log.w(TAG, "Couldn't list the cameras", it) }.getOrDefault(emptyList())
            if (key == null || lenses.isEmpty()) return@post stopNow("camera")
            this.context = app
            this.wide = wide
            try {
                val next = WebcamStream(key, { handler.post(::requestKeyFrame) }, { handler.post { stopNow(null) } })
                stream = next
                orientation = object : OrientationEventListener(app) {
                    override fun onOrientationChanged(degrees: Int) = turned(degrees)
                }.also { if (it.canDetectOrientation()) it.enable() }
                mutableState.value = State(lenses, best(lenses, front = false))
                open()
                MacCompanion.send("webcamReady", JSONObject().put("session", sessionId).put("port", next.port))
                sendState()
            } catch (e: Exception) {
                Log.w(TAG, "Couldn't start", e)
                stopNow("camera")
            }
        }
    }

    /** Any thread. */
    fun stop(problem: String? = null) {
        handler.post { stopNow(problem) }
    }

    /** Any thread. */
    fun choose(index: Int) {
        handler.post {
            val state = state.value ?: return@post
            if (index !in state.lenses.indices || index == state.index) return@post
            val last = state.lens
            mutableState.value = state.copy(index = index)
            // Zooming switches lenses without interrupting the picture.
            if (state.lenses[index].cameraId == last.cameraId) repeat() else open()
            sendState()
        }
    }

    /** Any thread. */
    fun flip() {
        val state = state.value ?: return
        handler.post { choose(best(state.lenses, !state.lens.front)) }
    }

    /** Any thread. Center Stage needs the widest lens. */
    fun setWide(on: Boolean) {
        handler.post {
            val state = state.value ?: return@post
            if (wide == on) return@post
            wide = on
            mutableState.value = state.copy(index = best(state.lenses, state.lens.front))
            open()
            sendState()
        }
    }

    private fun best(lenses: List<Lens>, front: Boolean): Int {
        val candidates = lenses.indices.filter { lenses[it].front == front }.ifEmpty { lenses.indices.toList() }
        return if (wide) candidates.first() else candidates.firstOrNull { lenses[it].label == "1×" } ?: candidates.first()
    }

    private fun sendState() {
        val state = state.value ?: return
        val lenses = JSONArray()
        state.lenses.forEach { lenses.put(JSONObject().put("label", it.label).put("front", it.front)) }
        MacCompanion.send("webcamState", JSONObject().put("on", true).put("lenses", lenses).put("lens", state.index))
    }

    private fun stopNow(problem: String?) {
        val wasOn = stream != null || problem != null
        closeCamera()
        orientation?.disable()
        orientation = null
        stream?.close()
        stream = null
        mutableState.value = null
        if (wasOn) MacCompanion.send("webcamState", JSONObject().put("on", false).put("problem", problem ?: ""))
        context?.let(WebcamService::stop)
        context = null
    }

    // MARK: Lenses

    /** The widest comes first, for the back and then the front. */
    private fun findLenses(context: Context): List<Lens> {
        val manager = context.getSystemService(CameraManager::class.java)
        fun angle(id: String): Float? {
            val about = runCatching { manager.getCameraCharacteristics(id) }.getOrNull() ?: return null
            val focal = about[CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS]?.minOrNull() ?: return null
            val width = about[CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE]?.width ?: return null
            return focal / width
        }
        fun facing(id: String) = manager.getCameraCharacteristics(id)[CameraCharacteristics.LENS_FACING]
        fun label(zoom: Float): String {
            val rounded = (zoom * 10).roundToInt() / 10f
            return if (rounded % 1f == 0f) "${rounded.toInt()}×" else "$rounded×"
        }
        val ids = manager.cameraIdList.toList()
        val result = mutableListOf<Lens>()

        ids.firstOrNull { facing(it) == CameraCharacteristics.LENS_FACING_BACK }?.let { id ->
            val about = manager.getCameraCharacteristics(id)
            val range = if (Build.VERSION.SDK_INT >= 30) about[CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE] else null
            val main = angle(id)
            val zooms = mutableListOf(1f)
            if (range != null && main != null) {
                if (range.lower < 0.95f) zooms += range.lower
                for (lens in about.physicalCameraIds) {
                    val zoom = (angle(lens) ?: continue) / main
                    if (zoom > 1.5f && zoom <= range.upper) zooms += zoom.roundToInt().toFloat()
                }
            }
            zooms.distinct().sorted().forEach { result += Lens(id, it, label(it), front = false) }
        }

        // Some phones have the same front camera twice, once with the sides cut off.
        val fronts = ids.filter { facing(it) == CameraCharacteristics.LENS_FACING_FRONT }
        val normal = fronts.firstOrNull()?.let(::angle)
        fronts.mapNotNull { id -> angle(id)?.let { id to it } }.sortedBy { it.second }.distinctBy { (it.second * 20).roundToInt() }
            .forEach { (id, angle) -> result += Lens(id, 1f, label(if (normal != null) angle / normal else 1f), front = true) }
        return result
    }

    // MARK: Camera

    private fun closeCamera() {
        run++
        runCatching { session?.close() }
        runCatching { camera?.close() }
        runCatching { encoder?.stop() }
        runCatching { encoder?.release() }
        runCatching { surface?.release() }
        session = null
        camera = null
        encoder = null
        surface = null
    }

    @SuppressLint("MissingPermission") // WebcamActivity asks for it first.
    private fun open() {
        closeCamera()
        val context = context ?: return
        val lens = state.value?.lens ?: return
        val run = run
        val manager = context.getSystemService(CameraManager::class.java)
        val about = manager.getCameraCharacteristics(lens.cameraId)
        updateTurns()
        startEncoder(size(about))
        manager.openCamera(lens.cameraId, object : CameraDevice.StateCallback() {
            override fun onOpened(device: CameraDevice) {
                if (run != this@PhoneCamera.run) return device.close()
                camera = device
                startSession(device, run)
            }

            // Another app uses it now.
            override fun onDisconnected(device: CameraDevice) {
                device.close()
                if (run == this@PhoneCamera.run) stopNow("busy")
            }

            override fun onError(device: CameraDevice, error: Int) {
                Log.w(TAG, "Camera error $error")
                device.close()
                if (run == this@PhoneCamera.run) stopNow(if (error == ERROR_CAMERA_IN_USE) "busy" else "camera")
            }
        }, handler)
    }

    private fun size(about: CameraCharacteristics): Size {
        val all = about[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]?.getOutputSizes(MediaCodec::class.java).orEmpty()
        val sizes = all.filter { it.width * 9 == it.height * 16 }
        return sizes.firstOrNull { wide && it.width == 2560 }
            ?: sizes.firstOrNull { it.width == 1920 }
            ?: sizes.filter { it.width <= 1920 }.maxByOrNull { it.width }
            ?: Size(1280, 720)
    }

    private fun startSession(device: CameraDevice, run: Int) {
        val surface = surface ?: return
        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(next: CameraCaptureSession) {
                if (run != this@PhoneCamera.run) return
                session = next
                repeat()
            }

            override fun onConfigureFailed(next: CameraCaptureSession) {
                if (run == this@PhoneCamera.run) stopNow("camera")
            }
        }
        try {
            device.createCaptureSession(
                SessionConfiguration(SessionConfiguration.SESSION_REGULAR, listOf(OutputConfiguration(surface)), handler::post, callback)
            )
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't use the camera", e)
            stopNow("camera")
        }
    }

    private fun repeat() {
        val device = camera ?: return
        val surface = surface ?: return
        val lens = state.value?.lens ?: return
        try {
            val request = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
            request.addTarget(surface)
            val rates = context?.getSystemService(CameraManager::class.java)?.getCameraCharacteristics(lens.cameraId)
                ?.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            if (rates?.contains(Range(30, 30)) == true) request.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(30, 30))
            request.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            if (Build.VERSION.SDK_INT >= 30 && !lens.front) request.set(CaptureRequest.CONTROL_ZOOM_RATIO, lens.zoom)
            session?.setRepeatingRequest(request.build(), null, handler)
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't change the camera", e)
        }
    }

    // MARK: Video

    private fun startEncoder(size: Size) {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, size.width, size.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, if (size.width > 1920) 18_000_000 else 10_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 4)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_HEVC)
        encoder = codec
        codec.setCallback(object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit

            override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                if (codec !== encoder) return
                try {
                    val data = ByteArray(info.size)
                    codec.getOutputBuffer(index)?.apply { position(info.offset); get(data) }
                    codec.releaseOutputBuffer(index, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) stream?.setConfig(data)
                    else stream?.add(data, info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0, turns)
                } catch (e: IllegalStateException) {
                    Log.w(TAG, "The encoder stopped", e)
                }
            }

            override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                Log.w(TAG, "Encoder error", e)
                if (codec === encoder) stopNow("camera")
            }

            override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) = Unit
        }, handler)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        surface = codec.createInputSurface()
        codec.start()
    }

    private fun requestKeyFrame() {
        runCatching { encoder?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) }
    }

    // MARK: Orientation

    private fun turned(degrees: Int) {
        // Lying flat, it stays as it was.
        if (degrees == OrientationEventListener.ORIENTATION_UNKNOWN) return
        val nearest = ((degrees + 45) / 90 % 4) * 90
        val off = abs(degrees - nearest).let { minOf(it, 360 - it) }
        if (nearest == deviceTurn || off > 30) return
        deviceTurn = nearest
        updateTurns()
    }

    private fun updateTurns() {
        val lens = state.value?.lens ?: return
        val sensor = context?.getSystemService(CameraManager::class.java)?.getCameraCharacteristics(lens.cameraId)
            ?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        turns = (sensor + (if (lens.front) -deviceTurn else deviceTurn) + 360) % 360 / 90
    }
}
