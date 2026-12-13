package com.sameerasw.airsync.mac

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.sameerasw.airsync.R
import com.sameerasw.airsync.service.NotificationActionReceiver
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged

/** Shows [MergedSound] as a notification, unless Essentials' Island already does. */
internal class MergedSoundNotification(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)

    suspend fun run() {
        manager.createNotificationChannel(
            NotificationChannel(ASK_CHANNEL, context.getString(R.string.merged_sound_channel_ask), NotificationManager.IMPORTANCE_HIGH)
                .apply { setShowBadge(false) }
        )
        manager.createNotificationChannel(
            NotificationChannel(STATUS_CHANNEL, context.getString(R.string.merged_sound_channel_status), NotificationManager.IMPORTANCE_LOW)
                .apply { setShowBadge(false) }
        )
        try {
            combine(
                MergedSound.shown, MergedSound.remember, MergedSound.islandConnected, MacVolumeRelay.macLevel
            ) { sound, remember, island, volume ->
                if (island) Triple(null, false, null) else Triple(sound, remember, volume)
            }.distinctUntilChanged().conflate().collect { (sound, remember, volume) ->
                show(sound, remember, volume)
                // Android drops updates that come too quickly, like while a volume key is held.
                delay(200)
            }
        } finally {
            show(null, false, null)
        }
    }

    /** Slides in for a moment when merging starts or stops, without a sound. */
    @SuppressLint("MissingPermission")
    suspend fun runPopup() {
        manager.createNotificationChannel(
            NotificationChannel(POPUP_CHANNEL, context.getString(R.string.merged_sound_channel_popup), NotificationManager.IMPORTANCE_HIGH)
                .apply {
                    setShowBadge(false)
                    setSound(null, null)
                    enableVibration(false)
                }
        )
        combine(MergedSound.popup, MergedSound.islandConnected) { sound, island -> sound.takeIf { !island } }
            .distinctUntilChanged().collect { sound ->
                if (sound == null) manager.cancel(POPUP_ID)
                else manager.notify(
                    POPUP_ID,
                    builder(POPUP_CHANNEL, sound.title(context), status(sound))
                        .setPriority(NotificationCompat.PRIORITY_HIGH)
                        .setTimeoutAfter(MergedSound.POPUP_MS + 1000)
                        .build()
                )
            }
    }

    @SuppressLint("MissingPermission")
    private fun show(sound: MergedSound?, remember: Boolean, volume: Int?) {
        // Nothing to say while sound isn't merged. The Mac's menu can still merge it.
        val shown = sound?.takeIf { it.state != MergedSound.State.SEPARATE }
        if (shown?.state != MergedSound.State.ASK) manager.cancel(ASK_ID)
        if (shown == null || shown.state == MergedSound.State.ASK) manager.cancel(STATUS_ID)
        if (shown == null) return

        if (shown.state == MergedSound.State.ASK) {
            val builder = builder(ASK_CHANNEL, context.getString(R.string.merged_sound_ask), shown.text(context))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .addAction(0, context.getString(R.string.merged_sound_merge), button(NotificationActionReceiver.ACTION_SOUND_MERGE))
                .addAction(0, context.getString(R.string.merged_sound_dont), button(NotificationActionReceiver.ACTION_SOUND_SEPARATE))
            // Notifications can't have checkboxes, so this button switches between the two.
            if (shown.name != null) builder.addAction(
                0,
                context.getString(if (remember) R.string.merged_sound_remember_on else R.string.merged_sound_remember_off),
                button(NotificationActionReceiver.ACTION_SOUND_REMEMBER)
            )
            manager.notify(ASK_ID, builder.build())
        } else {
            val builder = builder(STATUS_CHANNEL, shown.title(context), status(shown))
                .setOngoing(true)
                .addAction(0, context.getString(if (shown.mirror) R.string.merged_sound_stop else R.string.merged_sound_unmerge), button(NotificationActionReceiver.ACTION_SOUND_SEPARATE))
            if (volume != null) {
                builder.setSubText(context.getString(R.string.merged_sound_volume, volume)).setProgress(100, volume, false)
            }
            manager.notify(STATUS_ID, builder.build())
        }
    }

    private fun status(sound: MergedSound): String {
        // What just stopped can be gone.
        val place = if (MergedSound.current.value == null) null else sound.place(context, null)
        return listOfNotNull(place, sound.text(context)).joinToString("\n")
    }

    private fun builder(channel: String, title: String, text: String) =
        NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.rounded_headphones_24)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setLocalOnly(true)

    private fun button(action: String): PendingIntent = PendingIntent.getBroadcast(
        context,
        0,
        Intent(context, NotificationActionReceiver::class.java).setAction(action),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private companion object {
        const val ASK_CHANNEL = "airsync_merge_sound"
        const val STATUS_CHANNEL = "airsync_merged_sound"
        const val POPUP_CHANNEL = "airsync_merged_sound_popup"
        const val ASK_ID = 4711
        const val STATUS_ID = 4712
        const val POPUP_ID = 4713
    }
}
