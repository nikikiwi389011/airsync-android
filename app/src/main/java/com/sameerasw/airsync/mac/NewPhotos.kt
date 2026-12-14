package com.sameerasw.airsync.mac

import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.provider.MediaStore
import android.util.Base64
import android.util.Log
import android.util.Size
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import kotlin.concurrent.thread

/**
 * Tells the Mac about photos, videos and screenshots right after they're taken here, with a small picture of each. Android says
 * when there are new ones, so nothing is checked in between. The Mac gets the files themselves the way it gets any of this
 * phone's files. Only runs while connected, and needs access to all files. Main thread only.
 */
internal class NewPhotos(private val context: Context, private val main: Handler, private val send: (JSONObject) -> Unit) {
    private var firstId = -1L
    private val sent = mutableSetOf<Long>()
    private var running = false

    private val check = Runnable { check() }
    private val observer = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean) {
            main.removeCallbacks(check)
            // Several in a row come together.
            main.postDelayed(check, 900)
        }
    }

    fun start() {
        if (running || !Environment.isExternalStorageManager()) return
        running = true
        sent.clear()
        firstId = query("", "${MediaStore.MediaColumns._ID} DESC LIMIT 1").firstOrNull()?.id ?: 0
        for (uri in listOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)) {
            context.contentResolver.registerContentObserver(uri, true, observer)
        }
    }

    fun stop() {
        if (!running) return
        running = false
        context.contentResolver.unregisterContentObserver(observer)
        main.removeCallbacks(check)
    }

    private class Entry(val id: Long, val folder: String, val name: String, val size: Long, val type: String)

    private fun check() {
        if (!running) return
        val new = query("AND ${MediaStore.MediaColumns._ID} > $firstId").filter { entry ->
            entry.id !in sent && entry.size > 0 && FOLDERS.any { entry.folder.startsWith(it, ignoreCase = true) }
        }
        if (new.isEmpty()) return
        sent += new.map { it.id }
        thread(name = "new-photos") {
            val items = JSONArray()
            for (entry in new.takeLast(MAX)) {
                items.put(
                    JSONObject().put("path", entry.folder + entry.name).put("size", entry.size).put("type", entry.type)
                        .put("picture", picture(entry) ?: "")
                )
            }
            main.post { if (running) send(JSONObject().put("items", items)) }
        }
    }

    private fun picture(entry: Entry): String? = runCatching {
        val bitmap = context.contentResolver.loadThumbnail(Uri.withAppendedPath(FILES, entry.id.toString()), Size(360, 360), null)
        val bytes = ByteArrayOutputStream().also { bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, it) }
        Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)
    }.getOrNull()

    private fun query(more: String, order: String = MediaStore.MediaColumns._ID): List<Entry> = try {
        val columns = arrayOf(
            MediaStore.MediaColumns._ID, MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.MIME_TYPE
        )
        val limit = order.substringAfter("LIMIT ", "").toIntOrNull()
        // Apps can still be writing the pending ones.
        val what = "${MediaStore.MediaColumns.IS_PENDING} = 0 AND ${MediaStore.Files.FileColumns.MEDIA_TYPE} IN " +
                "(${MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE}, ${MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO}) $more"
        context.contentResolver.query(FILES, columns, what, null, order.substringBefore(" LIMIT"))?.use { cursor ->
            buildList {
                while (cursor.moveToNext() && (limit == null || size < limit)) {
                    add(
                        Entry(
                            cursor.getLong(0), cursor.getString(1).orEmpty(), cursor.getString(2).orEmpty(), cursor.getLong(3),
                            cursor.getString(4).orEmpty()
                        )
                    )
                }
            }
        }.orEmpty()
    } catch (e: Exception) {
        Log.w("NewPhotos", "Couldn't look for new photos", e)
        emptyList()
    }

    private companion object {
        const val MAX = 12
        val FILES: Uri = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)
        /** What's taken with this phone, rather than saved by apps. */
        val FOLDERS = listOf("DCIM/Camera/", "DCIM/100", "DCIM/Screen", "DCIM/Videocaptures/", "Pictures/Screenshots/")
    }
}
