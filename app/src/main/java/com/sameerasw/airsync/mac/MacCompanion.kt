package com.sameerasw.airsync.mac

import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.media.session.MediaController
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import android.view.KeyEvent
import com.sameerasw.airsync.data.local.DataStoreManager
import com.sameerasw.airsync.utils.AppUtil
import com.sameerasw.airsync.utils.MediaControlUtil
import com.sameerasw.airsync.utils.SyncManager
import com.sameerasw.airsync.utils.WebSocketUtil
import com.sameerasw.airsync.webcam.PhoneCamera
import com.sameerasw.airsync.webcam.WebcamService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Extra things the Mac shows and controls while connected over Wi-Fi: Do Not Disturb, being locked, ringing the phone to
 * find it, Essentials' Island, mirroring with this screen off, and merging both devices' sound. Lives as long as AirSyncService. Main thread
 * only, unless noted.
 *
 * Messages to the Mac: `phoneState`, `islandIcon`, `islandItems`, `audioOutput`, `audioReady`,
 * `audioAnswer`, `audioVolume`, `mirrorTouch`, `newPhotos`, `webcamReady` and `webcamState`. From the Mac: `findPhone`, `islandAction`, `audioStart`, `audioStop`, `audioToMac`,
 * `audioStatus`, `macVolume`, `mirrorScreen`, `webcamStart`, `webcamSet` and `webcamStop`.
 */
object MacCompanion {
    private const val TAG = "MacCompanion"
    private const val HOLD_MS = 6000L
    /** Several can come at once. */
    private const val APPS_MS = 3000L
    private val main = Handler(Looper.getMainLooper())
    private var context: Context? = null
    private var scope: CoroutineScope? = null
    private var finder: PhoneFinder? = null
    private var island: EssentialsIslandLink? = null
    private var audioOutput: AudioOutputMonitor? = null
    private var audioPlayer: MacAudioPlayer? = null
    private var audioSession: String? = null
    /** Plays the Mac's sound without headphones, as the user chose this phone. */
    private var audioOnSpeakers = false
    private var newPhotos: NewPhotos? = null
    private var soundOnMac = false
    private var volumeRelay: MacVolumeRelay? = null
    /** The Mac starts once something plays here, which takes it a moment. */
    private var macWaits = false
    private val held = mutableListOf<MediaController>()
    private var holdUntil = 0L
    private var mutedForHold = false
    private val hold = Runnable { holdMedia() }
    private var islandEnabled = false
    private var connected = false

    // Called from any thread, and more than once for the same connection.
    private val connectionListener: (Boolean) -> Unit = { main.post(::update) }

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // Nothing is heard from the Mac during deep sleep, so it can have been gone for a while.
            if (intent.action == Intent.ACTION_SCREEN_ON) WebSocketUtil.checkAlive()
            sendState()
        }
    }

    /** The Mac has the same apps. An update doesn't change that. */
    private val appReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) return
            main.removeCallbacks(sendApps)
            main.postDelayed(sendApps, APPS_MS)
        }
    }

    private val sendApps = Runnable {
        val app = context ?: return@Runnable
        scope?.launch(Dispatchers.IO) { SyncManager.sendOptimizedAppIcons(app, AppUtil.getLauncherPackageNames(app)) }
    }

    fun start(service: Context) {
        if (context != null) return
        val app = service.applicationContext
        context = app
        finder = PhoneFinder(app, main, ::sendState)
        newPhotos = NewPhotos(app, main) { send("newPhotos", it) }
        island = EssentialsIslandLink(app, main)
        audioOutput = AudioOutputMonitor(app, main, ::sendAudioOutput) { audioPlayer?.muted = true }
        volumeRelay = MacVolumeRelay(app, main) { audioOutput?.goesToMac }
        WebSocketUtil.registerConnectionStatusListener(connectionListener)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main).also { scope ->
            scope.launch { MergedSoundNotification(app).run() }
            scope.launch { MergedSoundNotification(app).runPopup() }
            scope.launch { MergedSound.runPopup() }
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
            app.unregisterReceiver(stateReceiver)
            app.unregisterReceiver(appReceiver)
            main.removeCallbacks(sendApps)
            audioOutput?.stop()
        }
        connected = false
        ScreenKeeper.stop()
        newPhotos?.stop()
        newPhotos = null
        PhoneCamera.stop()
        volumeRelay?.stop()
        volumeRelay?.playsMac = false
        volumeRelay = null
        MergedSound.update(null)
        MirrorGuard.setScreenOff(off = false, shown = false)
        soundOnMac = false
        macWaits = false
        endHold()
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
                app.registerReceiver(stateReceiver, IntentFilter().apply {
                    addAction(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED)
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_SCREEN_OFF)
                    addAction(Intent.ACTION_USER_PRESENT)
                })
                app.registerReceiver(appReceiver, IntentFilter().apply {
                    addAction(Intent.ACTION_PACKAGE_ADDED)
                    addAction(Intent.ACTION_PACKAGE_REMOVED)
                    addDataScheme("package")
                })
                sendState()
                newPhotos?.start()
                audioOutput?.start()
            } else {
                app.unregisterReceiver(stateReceiver)
                app.unregisterReceiver(appReceiver)
                main.removeCallbacks(sendApps)
                newPhotos?.stop()
                audioOutput?.stop()
                stopAudio(null)
                // Its sound is about to come out of the phone's speaker.
                if (soundOnMac) MediaControlUtil.pauseAll(app)
                soundOnMac = false
                macWaits = false
                endHold()
                volumeRelay?.stop()
                MergedSound.update(null)
                ScreenKeeper.disconnected()
                MirrorGuard.disconnected()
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
                audioOnSpeakers = data.optBoolean("speakers")
                player.start()
                volumeRelay?.playsMac = true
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

    /** Any thread. The Mac started or stopped playing the phone's sound. */
    fun audioToMac(data: JSONObject) {
        main.post {
            soundOnMac = data.optBoolean("on")
            macWaits = soundOnMac && data.optBoolean("waiting")
            if (!soundOnMac) endHold()
            if (soundOnMac && !macWaits) volumeRelay?.start() else volumeRelay?.stop()
            if (data.optBoolean("pause")) context?.let(MediaControlUtil::pauseAll)
        }
    }

    /** Any thread. The Mac turned this screen off or on while mirroring it. */
    fun mirrorScreen(data: JSONObject) {
        main.post { if (connected) MirrorGuard.setScreenOff(data.optBoolean("off"), data.optBoolean("shown")) }
    }

    /** Any thread. Files that are dragged here leave the Mac's mirror. */
    fun mirrorDrag(data: JSONObject) {
        main.post {
            val action = data.optString("action")
            val id = data.optString("id")
            val app = context
            val display = id.toIntOrNull()
            // The Mac shows an app in a window, or closed it.
            if (app != null && connected && display != null && (action == "display" || action == "displayGone")) {
                ScreenKeeper.setDisplay(app, display, shown = action == "display")
            }
            FileDrop.macSaid(action, id)
        }
    }

    /** Any thread. Files from the Mac are dragged over its mirror. */
    fun mirrorOffer(context: Context, data: JSONObject) {
        val app = context.applicationContext
        main.post { MirrorOffer.macSaid(app, data) }
    }

    /** Any thread. The Mac wants to use this phone's camera. */
    fun webcamStart(context: Context, data: JSONObject) =
        WebcamService.ask(context.applicationContext, WebcamService.Request(data.optString("session"), data.optBoolean("wide")))

    /** Any thread. */
    fun webcamSet(data: JSONObject) {
        if (data.has("wide")) PhoneCamera.setWide(data.optBoolean("wide"))
        if (data.has("lens")) PhoneCamera.choose(data.optInt("lens", -1))
    }

    /** Any thread. */
    fun webcamStop(context: Context) {
        WebcamService.cancel(context)
        PhoneCamera.stop()
    }

    /** Any thread. */
    fun macVolume(volume: Int) {
        main.post { if (soundOnMac) volumeRelay?.macVolume(volume) }
    }

    /** Main thread. Returns true if the key changed the Mac's volume instead of the phone's. */
    fun volumeKey(event: KeyEvent, foregroundApp: String?): Boolean = volumeRelay?.onKey(event, foregroundApp) == true

    /** Apps take a moment to pause, and some can't be. Left alone if the user muted it. */
    private fun muteForHold() {
        val audio = context?.getSystemService(AudioManager::class.java) ?: return
        if (mutedForHold || audio.isStreamMute(AudioManager.STREAM_MUSIC)) return
        audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
        mutedForHold = true
    }

    /** Any thread. */
    fun audioStatus(data: JSONObject) {
        main.post { if (connected) MergedSound.update(data) }
    }

    /** Pauses what just started until the Mac plays it, so it doesn't come out of the phone's speaker first. */
    private fun holdMedia() {
        val app = context ?: return
        val ready = audioOutput?.goesToMac ?: (SystemClock.elapsedRealtime() > holdUntil - HOLD_MS / 2)
        if (ready) {
            val resume = held.toList()
            endHold()
            resume.forEach { it.transportControls.play() }
        } else if (SystemClock.elapsedRealtime() > holdUntil) {
            // Left paused. The next press of play goes through.
            Log.w(TAG, "The Mac didn't start playing the phone's sound")
            endHold()
        } else {
            for (controller in MediaControlUtil.pausePlaying(app)) {
                if (held.none { it.sessionToken == controller.sessionToken }) held += controller
            }
            main.postDelayed(hold, 50)
        }
    }

    private fun endHold() {
        main.removeCallbacks(hold)
        held.clear()
        if (mutedForHold) {
            context?.getSystemService(AudioManager::class.java)
                ?.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
        }
        mutedForHold = false
    }

    /** Null stops any session. */
    private fun stopAudio(session: String?) {
        if (session != null && session != audioSession) return
        audioPlayer?.stop()
        audioPlayer = null
        audioSession = null
        audioOnSpeakers = false
        volumeRelay?.playsMac = false
    }

    private fun sendAudioOutput(data: JSONObject) {
        // The Mac stops too, but this is sooner.
        if (data.has("output")) audioOnSpeakers = false else if (!audioOnSpeakers) stopAudio(null)
        audioPlayer?.muted = data.optBoolean("inCall")
        send("audioOutput", data)
        if (macWaits && data.optBoolean("playing")) {
            macWaits = false
            holdUntil = SystemClock.elapsedRealtime() + HOLD_MS
            muteForHold()
            holdMedia()
        }
    }

    private fun sendState() {
        val app = context ?: return
        if (!connected) return
        val filter = app.getSystemService(NotificationManager::class.java).currentInterruptionFilter
        val dnd = filter != NotificationManager.INTERRUPTION_FILTER_ALL &&
                filter != NotificationManager.INTERRUPTION_FILTER_UNKNOWN
        send(
            "phoneState", JSONObject()
                .put("dnd", dnd)
                .put("ringing", finder?.ringing == true)
                .put("awake", app.getSystemService(PowerManager::class.java).isInteractive)
                .put("locked", app.getSystemService(KeyguardManager::class.java).isKeyguardLocked)
        )
    }

    internal fun send(type: String, data: JSONObject) {
        WebSocketUtil.sendMessage(JSONObject().put("type", type).put("data", data).toString())
    }
}
