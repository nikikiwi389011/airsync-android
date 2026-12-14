package com.sameerasw.airsync.webcam

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import com.sameerasw.airsync.R

/** Keeps the camera on while this phone is the Mac's webcam and something else is on the screen. */
class WebcamService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            PhoneCamera.stop()
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            val notification = notification(this, ongoing = true)
            if (Build.VERSION.SDK_INT >= 30) startForeground(ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
            else startForeground(ID, notification)
        } catch (e: Exception) {
            Log.w("WebcamService", "Couldn't keep the camera on", e)
            PhoneCamera.stop("camera")
            stopSelf()
            return START_NOT_STICKY
        }
        val request = request
        if (request == null) stopSelf() else PhoneCamera.start(this, request.session, request.wide)
        WebcamService.request = null
        return START_NOT_STICKY
    }

    class Request(val session: String, val wide: Boolean)

    internal companion object {
        private const val ACTION_STOP = "com.sameerasw.airsync.WEBCAM_STOP"
        private const val ID = 4721
        private const val ASK_ID = 4722
        private const val ASK_MS = 2_500L
        private val main = Handler(Looper.getMainLooper())

        /** What the Mac asked for, until the camera is on. */
        @Volatile var request: Request? = null
            private set

        /** Any thread. The camera can only start from a screen of AirSync, which also asks for permission. */
        fun ask(context: Context, next: Request) {
            request = next
            main.post {
                runCatching { context.startActivity(activity(context)) }.onFailure { Log.w("WebcamService", "Couldn't open the screen", it) }
                // If Android doesn't let it open by itself.
                main.postDelayed({
                    if (request === next && !WebcamActivity.isOpen) {
                        context.getSystemService(NotificationManager::class.java).notify(ASK_ID, notification(context, ongoing = false))
                    }
                }, ASK_MS)
            }
        }

        fun start(context: Context) {
            context.getSystemService(NotificationManager::class.java).cancel(ASK_ID)
            context.startForegroundService(Intent(context, WebcamService::class.java))
        }

        fun cancel(context: Context) {
            request = null
            context.getSystemService(NotificationManager::class.java).cancel(ASK_ID)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, WebcamService::class.java))
        }

        fun activity(context: Context): Intent =
            Intent(context, WebcamActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)

        private fun notification(context: Context, ongoing: Boolean) = NotificationCompat.Builder(context, channel(context, ongoing))
            .setSmallIcon(R.drawable.rounded_videocam_24)
            .setContentTitle(context.getString(R.string.webcam_title))
            .setContentText(context.getString(if (ongoing) R.string.webcam_notification else R.string.webcam_notification_ask))
            .setPriority(if (ongoing) NotificationCompat.PRIORITY_LOW else NotificationCompat.PRIORITY_HIGH)
            .setOngoing(ongoing).setAutoCancel(!ongoing).setLocalOnly(true).setShowWhen(false)
            .setContentIntent(PendingIntent.getActivity(context, 0, activity(context), PendingIntent.FLAG_IMMUTABLE))
            .apply {
                if (ongoing) addAction(
                    0, context.getString(R.string.webcam_stop),
                    PendingIntent.getService(
                        context, 1, Intent(context, WebcamService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE
                    )
                )
            }
            .build()

        private fun channel(context: Context, ongoing: Boolean): String {
            val id = if (ongoing) "airsync_webcam" else "airsync_webcam_ask"
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(
                    id, context.getString(if (ongoing) R.string.webcam_channel else R.string.webcam_channel_ask),
                    if (ongoing) NotificationManager.IMPORTANCE_LOW else NotificationManager.IMPORTANCE_HIGH
                ).apply { setShowBadge(false) }
            )
            return id
        }
    }
}
