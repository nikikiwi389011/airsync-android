package com.sameerasw.airsync.mac

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.os.Handler
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import com.sameerasw.airsync.R

/**
 * Rings the phone so it can be found, even when it's on silent: it plays as an alarm at full volume.
 * Stops from the Mac, the notification, or after a minute. Main thread only.
 */
internal class PhoneFinder(
    private val context: Context,
    private val handler: Handler,
    private val onChanged: () -> Unit,
) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val vibrator = context.getSystemService(Vibrator::class.java)
    private val notifications = context.getSystemService(NotificationManager::class.java)
    private val timeout = Runnable { stop() }
    private var player: MediaPlayer? = null
    private var volumeBefore: Int? = null

    var ringing = false
        private set

    private val stopReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = stop()
    }

    fun start() {
        if (ringing) return
        ringing = true
        context.registerReceiver(stopReceiver, IntentFilter(ACTION_STOP), Context.RECEIVER_NOT_EXPORTED)
        volumeBefore = audio.getStreamVolume(AudioManager.STREAM_ALARM)
        setVolume(audio.getStreamMaxVolume(AudioManager.STREAM_ALARM))
        player = SOUNDS.firstNotNullOfOrNull { type -> RingtoneManager.getDefaultUri(type)?.let(::play) }
        vibrator.vibrate(
            VibrationEffect.createWaveform(longArrayOf(0, 700, 500), 0),
            VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM),
        )
        notify(title = context.getString(R.string.find_phone_title))
        handler.postDelayed(timeout, TIMEOUT_MS)
        onChanged()
    }

    fun stop() {
        if (!ringing) return
        ringing = false
        handler.removeCallbacks(timeout)
        runCatching { context.unregisterReceiver(stopReceiver) }
        player?.let { runCatching { it.stop() }; it.release() }
        player = null
        vibrator.cancel()
        volumeBefore?.let(::setVolume)
        volumeBefore = null
        notifications.cancel(NOTIFICATION_ID)
        onChanged()
    }

    private fun play(sound: Uri): MediaPlayer? {
        val next = MediaPlayer()
        return try {
            next.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
            next.setDataSource(context, sound)
            next.isLooping = true
            next.prepare()
            next.start()
            next
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't play $sound", e)
            next.release()
            null
        }
    }

    private fun setVolume(level: Int) {
        runCatching { audio.setStreamVolume(AudioManager.STREAM_ALARM, level, 0) }
    }

    private fun notify(title: String) {
        notifications.createNotificationChannel(
            // Silent: the ringing is the sound.
            NotificationChannel(CHANNEL_ID, title, NotificationManager.IMPORTANCE_HIGH).apply { setSound(null, null) },
        )
        val stop = PendingIntent.getBroadcast(
            context,
            0,
            Intent(ACTION_STOP).setPackage(context.packageName),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        notifications.notify(
            NOTIFICATION_ID,
            Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.rounded_notifications_active_24)
                .setContentTitle(title)
                .setContentText(context.getString(R.string.find_phone_text))
                .setCategory(Notification.CATEGORY_ALARM)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOngoing(true)
                .setContentIntent(stop)
                .setDeleteIntent(stop)
                .addAction(Notification.Action.Builder(null, context.getString(R.string.find_phone_stop), stop).build())
                .build(),
        )
    }

    private companion object {
        const val TAG = "PhoneFinder"
        const val ACTION_STOP = "com.sameerasw.airsync.action.STOP_FIND_PHONE"
        const val CHANNEL_ID = "find_phone"
        const val NOTIFICATION_ID = 74631
        const val TIMEOUT_MS = 60_000L
        val SOUNDS = listOf(RingtoneManager.TYPE_RINGTONE, RingtoneManager.TYPE_ALARM)
    }
}
