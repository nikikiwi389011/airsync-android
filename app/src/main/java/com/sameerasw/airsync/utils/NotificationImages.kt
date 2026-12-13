package com.sameerasw.airsync.utils

import android.app.Notification
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.graphics.drawable.toBitmap
import androidx.core.graphics.scale
import java.io.ByteArrayOutputStream

/** The pictures in a notification, small enough to go along with it. */
class NotificationImages(
    /** Who it's from, or else what the app shows next to the text. */
    val photo: String?,
    val isPerson: Boolean,
    /** What was sent, such as a picture in a chat. */
    val picture: String?,
) {
    companion object {
        private const val TAG = "NotificationImages"
        private const val PHOTO_PX = 160
        private const val PICTURE_PX = 640

        fun from(context: Context, notification: Notification): NotificationImages {
            val style = attempt { NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification) }
            // Ones without a sender are the user's own.
            val message = style?.messages?.lastOrNull { it.person != null }
            val person = message?.person?.let { attempt { photo(context, it) } }
            val photo = person ?: attempt { notification.getLargeIcon()?.load(context, PHOTO_PX) }
            val picture = attempt { picture(context, notification.extras) } ?: style?.messages?.lastOrNull()
                ?.takeIf { it.dataMimeType?.startsWith("image/") == true }
                ?.dataUri?.let { attempt { load(context, it) } }
            return NotificationImages(
                photo = photo?.let { attempt { encode(it, PHOTO_PX) } },
                isPerson = person != null || style != null || notification.category == Notification.CATEGORY_MESSAGE,
                picture = picture?.let { attempt { encode(it, PICTURE_PX) } },
            )
        }

        private fun photo(context: Context, person: Person): Bitmap? = person.icon?.toIcon(context)?.load(context, PHOTO_PX)

        @Suppress("DEPRECATION")
        private fun picture(context: Context, extras: Bundle): Bitmap? =
            (extras.get(Notification.EXTRA_PICTURE) as? Bitmap)
                ?: (extras.get(Notification.EXTRA_PICTURE_ICON) as? Icon)?.load(context, PICTURE_PX)

        private fun Icon.load(context: Context, size: Int): Bitmap? {
            val drawable = loadDrawable(context) ?: return null
            if (drawable.intrinsicWidth > 0 && drawable.intrinsicHeight > 0) return drawable.toBitmap()
            return drawable.toBitmap(size, size)
        }

        /** Photos can be huge, so they aren't loaded in full. */
        private fun load(context: Context, uri: Uri): Bitmap =
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
                val longest = maxOf(info.size.width, info.size.height)
                decoder.setTargetSampleSize(maxOf(1, longest / PICTURE_PX))
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }

        private fun encode(bitmap: Bitmap, limit: Int): String? {
            // Ones that are only on the GPU can't be read.
            val readable = if (bitmap.config == Bitmap.Config.HARDWARE) bitmap.copy(Bitmap.Config.ARGB_8888, false) else bitmap
            val factor = limit.toFloat() / maxOf(readable.width, readable.height)
            val small = if (factor >= 1) readable
            else readable.scale(maxOf(1, (readable.width * factor).toInt()), maxOf(1, (readable.height * factor).toInt()))
            val out = ByteArrayOutputStream()
            if (!small.compress(Bitmap.CompressFormat.WEBP_LOSSY, 80, out)) return null
            return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        }

        private fun <T> attempt(block: () -> T?): T? = try {
            block()
        } catch (e: Exception) {
            Log.w(TAG, "A picture can't be used: ${e.message}")
            null
        } catch (e: OutOfMemoryError) {
            null
        }
    }
}
