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
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine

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
            combine(MergedSound.current, MergedSound.remember, MergedSound.islandConnected) { sound, remember, island ->
                if (island) null to false else sound to remember
            }.collectLatest { (sound, remember) -> show(sound, remember) }
        } finally {
            show(null, false)
        }
    }

    @SuppressLint("MissingPermission")
    private fun show(sound: MergedSound?, remember: Boolean) {
        // Nothing to say while sound isn't merged. The Mac's menu can still merge it.
        val shown = sound?.takeIf { it.state != MergedSound.State.SEPARATE }
        if (shown?.state != MergedSound.State.ASK) manager.cancel(ASK_ID)
        if (shown == null || shown.state == MergedSound.State.ASK) manager.cancel(STATUS_ID)
        if (shown == null) return

        val text = shown.text(context)
        if (shown.state == MergedSound.State.ASK) {
            val builder = builder(ASK_CHANNEL, context.getString(R.string.merged_sound_ask), text)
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
            val builder = builder(STATUS_CHANNEL, shown.title(context), text)
                .setOngoing(true)
                .addAction(0, context.getString(R.string.merged_sound_stop), button(NotificationActionReceiver.ACTION_SOUND_SEPARATE))
            manager.notify(STATUS_ID, builder.build())
        }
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
        const val ASK_ID = 4711
        const val STATUS_ID = 4712
    }
}
