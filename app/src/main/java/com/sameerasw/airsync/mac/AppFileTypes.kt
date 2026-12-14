package com.sameerasw.airsync.mac

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.util.Log

/** Which kinds of files each app opens, so that the Mac can offer it for them in its Open With menu. */
internal object AppFileTypes {
    private const val TAG = "AppFileTypes"

    /** An app is found by one of its filters per question, so there's one for each common kind. */
    private val questions = listOf(
        "image/*", "video/*", "audio/*", "text/*", "application/*", "*/*", "image/jpeg", "video/mp4", "audio/mpeg", "text/plain", "text/html",
        "text/calendar", "text/x-vcard", "application/pdf", "application/zip", "application/epub+zip", "application/msword", "application/gpx+xml",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "application/vnd.openxmlformats-officedocument.presentationml.presentation",
    )

    /** By package. Takes a moment, so not on the main thread. */
    fun all(context: Context): Map<String, Set<String>> {
        val types = mutableMapOf<String, MutableSet<String>>()
        for (question in questions) {
            val intent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(Uri.parse("content://${context.packageName}/file"), question)
                .addCategory(Intent.CATEGORY_DEFAULT)
            try {
                for (found in context.packageManager.queryIntentActivities(intent, PackageManager.GET_RESOLVED_FILTER)) {
                    val filter = found.filter ?: continue
                    if (!found.activityInfo.exported) continue
                    val list = types.getOrPut(found.activityInfo.packageName) { sortedSetOf() }
                    for (index in 0 until filter.countDataTypes()) {
                        // Android leaves out the part after the slash if it's any.
                        val type = filter.getDataType(index).lowercase()
                        list += if ('/' in type) type else "$type/*"
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Couldn't ask for $question", e)
            }
        }
        return types
    }
}
