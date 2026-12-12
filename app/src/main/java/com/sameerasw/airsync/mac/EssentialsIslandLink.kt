package com.sameerasw.airsync.mac

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * Passes the Island's items from Essentials to the Mac, and button presses back. Essentials only lets in
 * apps with its signature permission, and only prepares items while this is bound. Main thread only.
 */
internal class EssentialsIslandLink(private val context: Context, private val main: Handler) {
    private var connection: ServiceConnection? = null
    private var essentials: Messenger? = null
    private val retry = Runnable { if (connection == null && wanted) bind() }
    private var wanted = false

    private val incoming = Messenger(Handler(main.looper) { message ->
        if (connection != null) message.data?.getString(KEY_JSON)?.let(::forward)
        true
    })

    fun start() {
        if (wanted) return
        wanted = true
        bind()
    }

    fun stop() {
        if (!wanted) return
        wanted = false
        main.removeCallbacks(retry)
        unbind()
        clearItems()
    }

    fun send(json: JSONObject) {
        val message = Message.obtain(null, MSG_ACTION)
        message.data = Bundle().apply { putString(KEY_JSON, json.toString()) }
        post(message)
    }

    private fun bind() {
        val next = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                if (connection !== this) return
                essentials = Messenger(binder)
                post(Message.obtain(null, MSG_REGISTER).apply { replyTo = incoming })
            }

            // Essentials stopped. Android connects again by itself when it's back.
            override fun onServiceDisconnected(name: ComponentName) {
                if (connection !== this) return
                essentials = null
                clearItems()
            }

            // Essentials was updated, or doesn't have this service: this connection won't come back.
            override fun onBindingDied(name: ComponentName) = rebind(this)
            override fun onNullBinding(name: ComponentName) = rebind(this)
        }
        connection = next
        val bound = try {
            context.bindService(Intent(ACTION).setPackage(PACKAGE), next, Context.BIND_AUTO_CREATE)
        } catch (e: SecurityException) {
            Log.w(TAG, "Essentials refused the connection: it's signed by someone else", e)
            false
        }
        if (!bound) rebind(next)
    }

    private fun rebind(old: ServiceConnection) {
        if (connection !== old) return
        unbind()
        clearItems()
        if (wanted) main.postDelayed(retry, RETRY_MS)
    }

    private fun unbind() {
        // Needed even when bindService() returned false.
        connection?.let { runCatching { context.unbindService(it) } }
        connection = null
        essentials = null
    }

    private fun post(message: Message) {
        try {
            essentials?.send(message)
        } catch (e: RemoteException) {
            Log.w(TAG, "Couldn't reach Essentials", e)
        }
    }

    private fun forward(json: String) {
        val data = runCatching { JSONObject(json) }.getOrNull() ?: return
        when (data.optString("type")) {
            "icon" -> MacCompanion.send("islandIcon", data)
            "items" -> MacCompanion.send("islandItems", data)
        }
    }

    private fun clearItems() {
        MacCompanion.send(
            "islandItems",
            JSONObject().put("now", System.currentTimeMillis()).put("items", JSONArray())
        )
    }

    private companion object {
        const val TAG = "EssentialsIslandLink"
        const val RETRY_MS = 60_000L

        // Shared with IslandItemsService in Essentials.
        const val PACKAGE = "com.sameerasw.essentials"
        const val ACTION = "com.sameerasw.essentials.action.ISLAND_ITEMS"
        const val MSG_REGISTER = 1
        const val MSG_ACTION = 2
        const val KEY_JSON = "json"
    }
}
