package com.sameerasw.airsync.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.provider.OpenableColumns
import android.util.Log
import androidx.core.app.NotificationCompat
import com.sameerasw.airsync.R
import com.sameerasw.airsync.data.local.DataStoreManager
import com.sameerasw.airsync.quickshare.FileShare
import com.sameerasw.airsync.quickshare.OutboundQuickShareConnection
import com.sameerasw.airsync.quickshare.QuickShareDiscovery
import com.sameerasw.airsync.utils.NotificationUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

/**
 * Foreground service that sends one or more files to the paired Mac via Quick Share, initiated
 * from within the AirSync app (share-sheet target) rather than Android's system Quick Share.
 * Mirrors QuickShareService's structure, but drives OutboundQuickShareConnection instead.
 */
class OutboundQuickShareService : Service() {

    class OpenFile(val name: String, val content: InputStream)

    companion object {
        private const val COPIES = "quickshare_outgoing"
        private const val TAG = "OutboundQuickShare"
        private const val NOTIFICATION_ID = 2101
        private const val CHANNEL_ID = "quick_share_send_channel"
        private const val DISCOVERY_TIMEOUT_MS = 15_000L

        const val EXTRA_URIS = "uris"
        private const val EXTRA_SHARE_ID = "share_id"

        /** Files that were opened by the activity that was allowed to, by [FileShare] they're for. */
        private val opened = ConcurrentHashMap<String, List<OpenFile>>()

        @Volatile
        var isRunning = false
            private set

        /** Sends what the Island already shows as [shareId]. */
        fun start(context: Context, shareId: String, files: List<OpenFile>) {
            opened[shareId] = files
            start(context, Intent(context, OutboundQuickShareService::class.java).putExtra(EXTRA_SHARE_ID, shareId))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, OutboundQuickShareService::class.java))
        }

        /** Where a file can be copied to. All of them are deleted when this stops. */
        fun newCopy(context: Context, name: String): File {
            // Some apps name files with a whole path.
            val safe = name.substringAfterLast('/').ifBlank { "file" }
            val folder = File(context.cacheDir, COPIES).apply { mkdirs() }
            var copy = File(folder, safe)
            var counter = 1
            while (copy.exists()) {
                val base = safe.substringBeforeLast(".")
                val ext = safe.substringAfterLast(".", "")
                copy = File(folder, if (ext.isEmpty()) "$base ($counter)" else "$base ($counter).$ext")
                counter++
            }
            return copy
        }

        fun start(context: Context, uris: List<Uri>) = start(
            context,
            Intent(context, OutboundQuickShareService::class.java).putParcelableArrayListExtra(EXTRA_URIS, ArrayList(uris)),
        )

        private fun start(context: Context, intent: Intent) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }

    private lateinit var dataStoreManager: DataStoreManager
    private val serviceScope = CoroutineScope(Dispatchers.IO)
    private var discovery: QuickShareDiscovery? = null
    private var connection: OutboundQuickShareConnection? = null
    private var shareId = java.util.UUID.randomUUID().toString()
    @Volatile
    private var connecting = false

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        createNotificationChannel()
        dataStoreManager = DataStoreManager.getInstance(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                createNotification("Preparing to send..."),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } else {
            startForeground(NOTIFICATION_ID, createNotification("Preparing to send..."))
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val shownId = intent?.getStringExtra(EXTRA_SHARE_ID)
        val open = shownId?.let(opened::remove)
        var uris: List<Uri> = intent?.getParcelableArrayListExtra(EXTRA_URIS) ?: emptyList()
        if (uris.isEmpty() && open == null) {
            Log.w(TAG, "No files to send, stopping")
            stopSelf()
            return START_NOT_STICKY
        }

        if (shownId != null) shareId = shownId

        serviceScope.launch {
            if (open != null) uris = copy(open)
            val pairedDevice = dataStoreManager.getLastConnectedDevice().first()
            if (pairedDevice == null) {
                Log.w(TAG, "No paired Mac, cannot send")
                updateNotification("No paired Mac found")
                FileShare.finish(shareId, FileShare.Stage.FAILED, getString(R.string.file_share_not_found))
                stopSelf()
                return@launch
            }

            // Must match SyncManager's fallback chain exactly — this is what the Mac stored as
            // AppState.shared.device?.name during pairing, and its Quick Share auto-accept does
            // an exact string match against it (no normalization), so any divergence here means
            // it silently falls through to a manual consent notification instead of auto-accepting.
            val ourName = dataStoreManager.getDeviceName().first().ifBlank { null }
                ?: com.sameerasw.airsync.utils.DeviceInfoUtil.getDeviceName(this@OutboundQuickShareService)
            val files = uris.mapNotNull { toPendingFile(it) }
            if (files.isEmpty()) {
                Log.w(TAG, "Could not read any of the shared files")
                updateNotification("Couldn't read the selected file(s)")
                FileShare.finish(shareId, FileShare.Stage.FAILED, getString(R.string.file_share_unreadable))
                stopSelf()
                return@launch
            }

            updateNotification("Looking for ${pairedDevice.name}...")
            FileShare.start(
                FileShare(
                    shareId, sending = true, device = pairedDevice.name,
                    files = files.map { it.name }, size = files.sumOf { it.size }, stage = FileShare.Stage.WAITING,
                )
            ) { stopSelf() }
            findAndSend(pairedDevice.name, ourName, files)
        }

        return START_NOT_STICKY
    }

    private suspend fun copy(files: List<OpenFile>): List<Uri> = try {
        files.mapNotNull { file ->
            try {
                val copy = newCopy(this, file.name)
                copy.outputStream().use { output ->
                    val buffer = ByteArray(1 shl 16)
                    while (true) {
                        val count = file.content.read(buffer)
                        if (count < 0) break
                        // Stops when it's cancelled.
                        currentCoroutineContext().ensureActive()
                        output.write(buffer, 0, count)
                    }
                }
                Uri.fromFile(copy)
            } catch (e: IOException) {
                Log.e(TAG, "A file couldn't be copied", e)
                null
            }
        }
    } finally {
        files.forEach { it.content.close() }
    }

    private fun findAndSend(
        macName: String,
        ourName: String,
        files: List<OutboundQuickShareConnection.PendingFile>
    ) {
        val d = QuickShareDiscovery(this)
        discovery = d

        val timeoutJob = serviceScope.launch {
            kotlinx.coroutines.delay(DISCOVERY_TIMEOUT_MS)
            if (connection == null) {
                Log.w(TAG, "Discovery timed out")
                updateNotification("Couldn't find $macName")
                FileShare.finish(shareId, FileShare.Stage.FAILED, getString(R.string.file_share_not_found))
                d.stop()
                kotlinx.coroutines.delay(2000)
                stopSelf()
            }
        }

        d.start(macName) { resolved ->
            if (connecting) return@start // already connecting/connected
            connecting = true
            timeoutJob.cancel()
            d.stop()

            // NSD resolve callbacks land on the main thread — do the blocking socket connect
            // off of it.
            serviceScope.launch {
                try {
                    val socket = Socket(resolved.host, resolved.port)
                    val conn = OutboundQuickShareConnection(
                        context = this@OutboundQuickShareService,
                        socket = socket,
                        ourDeviceName = ourName,
                        files = files
                    )
                    connection = conn
                    wireCallbacks(conn, macName)
                    conn.start()
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to connect to $macName", e)
                    updateNotification("Couldn't connect to $macName")
                    FileShare.finish(shareId, FileShare.Stage.FAILED, getString(R.string.file_share_not_found))
                    kotlinx.coroutines.delay(2000)
                    stopSelf()
                }
            }
        }
    }

    private fun wireCallbacks(conn: OutboundQuickShareConnection, macName: String) {
        conn.onConnectionReady = { pin ->
            Log.d(TAG, "Connection ready, PIN: $pin")
            updateNotification("Connecting to $macName (PIN $pin)...")
            FileShare.update(shareId) { it.copy(pin = pin) }
        }

        conn.onRejected = {
            Log.d(TAG, "Transfer rejected by $macName")
            updateNotification("$macName declined the transfer")
            FileShare.finish(shareId, FileShare.Stage.FAILED, getString(R.string.file_share_declined))
            serviceScope.launch {
                kotlinx.coroutines.delay(2000)
                stopSelf()
            }
        }

        var lastUpdate = 0L
        conn.onFileProgress = { fileName, percent, bytesTransferred, totalSize, transferId ->
            FileShare.progress(shareId, transferId, bytesTransferred)
            val now = System.currentTimeMillis()
            if (now - lastUpdate > 800 && !FileShare.isShown(shareId)) {
                lastUpdate = now
                NotificationUtil.showFileProgress(
                    this,
                    transferId.hashCode(),
                    fileName,
                    percent,
                    transferId,
                    isSending = true
                )
            }
        }

        conn.onFileComplete = { fileName, transferId, success ->
            if (!FileShare.isShown(shareId)) NotificationUtil.showFileComplete(
                this,
                transferId.hashCode(),
                fileName,
                success,
                isSending = true
            )
        }

        conn.onError = { e ->
            Log.e(TAG, "Transfer error", e)
            updateNotification("Failed to send to $macName")
            FileShare.finish(shareId, FileShare.Stage.FAILED, getString(R.string.file_share_stopped))
        }

        conn.onFinished = {
            Log.d(TAG, "Transfer to $macName finished")
            updateNotification("Sent to $macName")
            FileShare.finish(shareId, FileShare.Stage.DONE)
            serviceScope.launch {
                kotlinx.coroutines.delay(1500)
                stopSelf()
            }
        }
    }

    private fun toPendingFile(uri: Uri): OutboundQuickShareConnection.PendingFile? {
        return try {
            // Files we cached ourselves (see QuickShareSendActivity.copyUrisToCache) — a plain
            // java.io.File is always the accurate source of truth for these, and ContentResolver
            // has no provider registered for the "file" scheme to query metadata from anyway.
            if (uri.scheme == "file") {
                val f = java.io.File(uri.path ?: return null)
                if (!f.exists() || f.length() <= 0) {
                    Log.w(TAG, "Cached file missing or empty: $uri")
                    return null
                }
                return OutboundQuickShareConnection.PendingFile(
                    uri = uri,
                    name = f.name,
                    mimeType = contentResolver.getType(uri) ?: "application/octet-stream",
                    size = f.length()
                )
            }

            var name = "file"
            var size = 0L
            contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (cursor.moveToFirst()) {
                    if (nameIdx >= 0) name = cursor.getString(nameIdx) ?: name
                    if (sizeIdx >= 0) size = cursor.getLong(sizeIdx)
                }
            }

            // OpenableColumns.SIZE is unreliable for some providers (returns 0/null) — the Mac
            // hard-rejects any chunk that would exceed the size we declared in FileMetadata, so
            // a wrong-but-truthy 0 here breaks the very first real chunk. Fall back to the AFD's
            // stat size, which reflects the real underlying file.
            if (size <= 0) {
                size = try {
                    contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
                } catch (e: Exception) {
                    -1L
                }
            }
            if (size <= 0) {
                Log.w(TAG, "Could not determine size for $uri, skipping")
                return null
            }

            val mimeType = contentResolver.getType(uri) ?: "application/octet-stream"
            OutboundQuickShareConnection.PendingFile(
                uri = uri,
                name = name,
                mimeType = mimeType,
                size = size
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read metadata for $uri", e)
            null
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Quick Share (Sending)",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun updateNotification(content: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, createNotification(content))
    }

    private fun createNotification(content: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Sending via AirSync")
            .setContentText(content)
            .setSmallIcon(R.drawable.ic_laptop_24)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isRunning = false
        serviceScope.cancel()
        discovery?.stop()
        connection?.closeConnection()
        // Clean up the cache copies QuickShareSendActivity made (see copyUrisToCache) now that
        // this transfer attempt is done, successful or not.
        File(cacheDir, COPIES).deleteRecursively()
        super.onDestroy()
    }
}
