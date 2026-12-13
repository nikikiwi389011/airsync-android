package com.sameerasw.airsync.presentation.ui.activities

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.util.Log
import com.sameerasw.airsync.mac.FileDrop
import com.sameerasw.airsync.mac.MacCompanion
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Invisible. Copies files that were dragged out of the Mac's mirror to where the Mac can get them over ADB, as only
 * an activity may read what was dropped, and only until it closes.
 */
class MirrorDropActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private class Dropped(val uri: Uri, val file: File, val name: String, val size: Long)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val event = FileDrop.take()
        if (event == null) {
            finish()
            return
        }
        requestDragAndDropPermissions(event)
        val uris = FileDrop.uris(event)
        val id = System.currentTimeMillis().toString()
        scope.launch {
            try {
                withContext(Dispatchers.IO) { copy(uris, id) }
            } catch (e: Exception) {
                Log.e(TAG, "Couldn't copy what was dropped", e)
                FileDrop.tell("failed", JSONObject().put("id", id))
            }
            finish()
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun copy(uris: List<Uri>, id: String) {
        val root = root(this) ?: error("No storage")
        // The Mac may still be getting the last ones. Folders are named after when they were made.
        val limit = System.currentTimeMillis() - 3_600_000
        root.listFiles()?.forEach { if ((it.name.toLongOrNull() ?: 0) < limit) it.deleteRecursively() }
        val folder = File(root, id)
        check(folder.mkdirs()) { "Couldn't make a folder" }
        val files = uris.mapIndexed { index, uri -> describe(uri, File(folder, index.toString())) }
        // Their names are enough for the Mac to start dragging.
        FileDrop.tell("files", JSONObject().put("id", id).put("files", JSONArray(files.map {
            JSONObject().put("name", it.name).put("size", it.size).put("path", it.file.path)
        })))
        val copied = files.count { dropped ->
            try {
                val input = contentResolver.openInputStream(dropped.uri) ?: error("Nothing to read")
                input.use { from -> dropped.file.outputStream().use { from.copyTo(it, 1 shl 18) } }
                true
            } catch (e: Exception) {
                // The Mac does without it.
                Log.w(TAG, "Couldn't copy one of the files", e)
                dropped.file.delete()
                false
            }
        }
        check(copied > 0) { "None of the files could be read" }
        FileDrop.tell("copied", JSONObject().put("id", id))
    }

    private fun describe(uri: Uri, file: File): Dropped {
        var name: String? = null
        var size = -1L
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
            if (it.moveToFirst()) {
                name = it.getString(0)
                if (!it.isNull(1)) size = it.getLong(1)
            }
        }
        return Dropped(uri, file, name?.takeIf(String::isNotBlank) ?: uri.lastPathSegment ?: "File", size)
    }

    companion object {
        private const val TAG = "MirrorDrop"

        /** Not the cache folder, as ADB can't read that one. */
        private fun root(context: Context): File? = context.getExternalFilesDir(null)?.let { File(it, "mirror_drop") }

        /** Once the Mac has them. */
        internal fun clear(context: Context, id: String) {
            if (id.isEmpty() || !id.all(Char::isDigit)) return
            root(context)?.let { File(it, id).deleteRecursively() }
        }

        internal fun start(context: Context) = context.startActivity(
            Intent(context, MirrorDropActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
        )
    }
}
