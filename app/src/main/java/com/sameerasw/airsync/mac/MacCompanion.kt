package com.sameerasw.airsync.mac

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import com.sameerasw.airsync.data.local.DataStoreManager
import com.sameerasw.airsync.utils.WebSocketUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Extra things the Mac shows and controls while connected over Wi-Fi: Do Not Disturb, ringing the phone to
 * find it, Essentials' Island, and the Mac's sound in the phone's headphones. Lives as long as AirSyncService. Main thread only, unless noted.
 *
 * Messages to the Mac: `phoneState`, `islandIcon`, `islandItems`, `audioOutput` and `audioReady`. From the
 * Mac: `findPhone`, `islandAction`, `audioStart` and `audioStop`.
 */
object MacCompanion {
    private const val TAG = "MacCompanion"
    private val main = Handler(Looper.getMainLooper())
    private var context: Context? = null
    private var scope: CoroutineScope? = null
    private var finder: PhoneFinder? = null
    private var island: EssentialsIslandLink? = null
    private var audioOutput: AudioOutputMonitor? = null
    private var audioPlayer: MacAudioPlayer? = null
    private var audioSession: String? = null
    private var islandEnabled = false
    private var connected = false

    // Called from any thread, and more than once for the same connection.
    private val connectionListener: (Boolean) -> Unit = { main.post(::update) }

    private val dndReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = sendState()
    }

    fun start(service: Context) {
        if (context != null) return
        val app = service.applicationContext
        context = app
        finder = PhoneFinder(app, main, ::sendState)
        island = EssentialsIslandLink(app, main)
        audioOutput = AudioOutputMonitor(app, main, ::sendAudioOutput) { audioPlayer?.muted = true }
        WebSocketUtil.registerConnectionStatusListener(connectionListener)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main).also { scope ->
            scope.launch {
                DataStoreManager.getInstance(app).getEssentialsIslandEnabled().collect {
                    islandEnabled = it
                    update()
                }
            }
        }
        update()
    }

    fun stop() {
        val app = context ?: return
        WebSocketUtil.unregisterConnectionStatusListener(connectionListener)
        scope?.cancel()
        scope = null
        if (connected) {
            app.unregisterReceiver(dndReceiver)
            audioOutput?.stop()
        }
        connected = false
        stopAudio(null)
        audioOutput = null
        finder?.stop()
        finder = null
        island?.stop()
        island = null
        context = null
    }

    private fun update() {
        val app = context ?: return
        val now = WebSocketUtil.isWifiConnected()
        if (now != connected) {
            connected = now
            if (now) {
                app.registerReceiver(dndReceiver, IntentFilter(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED))
                sendState()
                audioOutput?.start()
            } else {
                app.unregisterReceiver(dndReceiver)
                audioOutput?.stop()
                stopAudio(null)
            }
        }
        if (connected && islandEnabled) island?.start() else island?.stop()
    }

    /** Any thread. */
    fun findPhone(on: Boolean) {
        main.post { if (on) finder?.start() else finder?.stop() }
    }

    /** Any thread. */
    fun islandAction(data: JSONObject) {
        main.post { island?.send(data) }
    }

    /** Any thread. */
    fun audioStart(data: JSONObject) {
        val session = data.optString("session")
        main.post {
            val app = context ?: return@post
            val id = runCatching { Base64.decode(session, Base64.DEFAULT) }.getOrNull() ?: return@post
            val key = WebSocketUtil.deriveKey("airsync-audio".toByteArray() + id) ?: return@post
            stopAudio(null)
            try {
                val player = MacAudioPlayer(app, key)
                audioPlayer = player
                audioSession = session
                player.start()
                send("audioReady", JSONObject().put("session", session).put("port", player.port))
            } catch (e: Exception) {
                Log.w(TAG, "Couldn't play the Mac's sound", e)
                stopAudio(null)
            }
        }
    }

    /** Any thread. */
    fun audioStop(data: JSONObject) {
        val session = data.optString("session")
        main.post { stopAudio(session) }
    }

    /** Null stops any session. */
    private fun stopAudio(session: String?) {
        if (session != null && session != audioSession) return
        audioPlayer?.stop()
        audioPlayer = null
        audioSession = null
    }

    private fun sendAudioOutput(data: JSONObject) {
        // The Mac stops too, but this is sooner.
        if (!data.has("output")) stopAudio(null)
        audioPlayer?.muted = data.optBoolean("inCall")
        send("audioOutput", data)
    }

    private fun sendState() {
        val app = context ?: return
        if (!connected) return
        val filter = app.getSystemService(NotificationManager::class.java).currentInterruptionFilter
        val dnd = filter != NotificationManager.INTERRUPTION_FILTER_ALL &&
                filter != NotificationManager.INTERRUPTION_FILTER_UNKNOWN
        send("phoneState", JSONObject().put("dnd", dnd).put("ringing", finder?.ringing == true))
    }

    internal fun send(type: String, data: JSONObject) {
        WebSocketUtil.sendMessage(JSONObject().put("type", type).put("data", data).toString())
    }
}
