package com.sameerasw.airsync.mac

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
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
 * find it, and Essentials' Island. Lives as long as AirSyncService. Main thread only, unless noted.
 *
 * Messages to the Mac: `phoneState`, `islandIcon` and `islandItems`. From the Mac: `findPhone` and
 * `islandAction`.
 */
object MacCompanion {
    private val main = Handler(Looper.getMainLooper())
    private var context: Context? = null
    private var scope: CoroutineScope? = null
    private var finder: PhoneFinder? = null
    private var island: EssentialsIslandLink? = null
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
        if (connected) app.unregisterReceiver(dndReceiver)
        connected = false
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
            } else {
                app.unregisterReceiver(dndReceiver)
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
