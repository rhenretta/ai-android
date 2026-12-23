package com.personal.pixelagent.gatekeeper

import android.app.Notification
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.drawable.Icon
import android.os.Parcelable
import android.os.Process
import androidx.core.graphics.drawable.toBitmap
import androidx.core.os.BundleCompat
import kotlin.math.max

/** A local, bounded snapshot of the standard Android picture fields. Never store a URI. */
class NotificationPreview private constructor(
    val picture: Bitmap?,
    val thumbnail: Bitmap?,
    val subText: String?,
    val expandedTitle: String?,
    val caption: String?,
    val description: String?
) {
    internal val byteCount = (picture?.allocationByteCount ?: 0) + (thumbnail?.allocationByteCount ?: 0)

    companion object {
        internal fun hasPicture(notification: Notification): Boolean =
            notification.extras?.let {
                BundleCompat.getParcelable(it, Notification.EXTRA_PICTURE, Parcelable::class.java) != null ||
                    BundleCompat.getParcelable(it, Notification.EXTRA_PICTURE_ICON, Parcelable::class.java) != null
            } == true

        @Suppress("DEPRECATION") // Older sources may supply only the legacy bitmap extra.
        internal fun hasThumbnail(notification: Notification): Boolean {
            val extras = notification.extras ?: return false
            return notification.getLargeIcon() != null ||
                extras.containsKey(Notification.EXTRA_LARGE_ICON) || extras.containsKey(Notification.EXTRA_LARGE_ICON_BIG)
        }

        @Suppress("DEPRECATION")
        internal fun capture(
            context: Context, packageName: String, notification: Notification, sameUser: Boolean = true
        ): NotificationPreview? {
            val extras = notification.extras ?: return null
            fun image(value: Parcelable?, limit: Int): Bitmap? = runCatching {
                when (value) {
                    is Bitmap -> {
                        if (value.isRecycled) return null
                        val (w, h) = fittedSize(value.width, value.height, limit)
                        Bitmap.createScaledBitmap(value, w, h, true)
                    }
                    is Icon -> when (value.type) {
                        Icon.TYPE_URI, Icon.TYPE_URI_ADAPTIVE_BITMAP ->
                            if (sameUser) readGrantedPicture(context, packageName, value, limit) else null
                        Icon.TYPE_BITMAP, Icon.TYPE_ADAPTIVE_BITMAP, Icon.TYPE_DATA, Icon.TYPE_RESOURCE -> {
                            if (value.type == Icon.TYPE_RESOURCE && value.resPackage != packageName) return null
                            val drawable = value.loadDrawable(context) ?: return null
                            val (w, h) = fittedSize(drawable.intrinsicWidth, drawable.intrinsicHeight, limit)
                            drawable.toBitmap(w, h)
                        }
                        else -> null
                    }
                    else -> null
                }
            }.getOrNull()
            fun field(name: String) = BundleCompat.getParcelable(extras, name, Parcelable::class.java)
            fun text(name: String) = extras.getCharSequence(name)?.toString()?.takeIf { it.isNotBlank() }
            val picture = image(field(Notification.EXTRA_PICTURE), 1024)
                ?: image(field(Notification.EXTRA_PICTURE_ICON), 1024)
            val thumbnail = image(notification.getLargeIcon() ?: field(Notification.EXTRA_LARGE_ICON), 256)
                ?: image(field(Notification.EXTRA_LARGE_ICON_BIG), 256)
            if (picture == null && thumbnail == null) return null
            return NotificationPreview(picture, thumbnail, text(Notification.EXTRA_SUB_TEXT),
                text(Notification.EXTRA_TITLE_BIG), text(Notification.EXTRA_SUMMARY_TEXT),
                text(Notification.EXTRA_PICTURE_CONTENT_DESCRIPTION))
        }

        private fun fittedSize(width: Int, height: Int, limit: Int): Pair<Int, Int> {
            require(width > 0 && height > 0)
            val scale = minOf(1.0, limit.toDouble() / max(width, height))
            return max(1, (width * scale).toInt()) to max(1, (height * scale).toInt())
        }

        // Only read the posting app's own provider with an explicit Android grant,
        // while the original alert is still active. Never open paths or network URLs.
        private fun readGrantedPicture(context: Context, packageName: String, icon: Icon, limit: Int): Bitmap? {
            val uri = icon.uri
            val authority = uri.authority ?: return null
            if (uri.scheme != "content" || '@' in authority || uri.encodedAuthority != authority ||
                context.packageManager.resolveContentProvider(authority, 0)?.packageName != packageName ||
                context.checkUriPermission(uri, Process.myPid(), Process.myUid(),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION) != PackageManager.PERMISSION_GRANTED) return null
            return ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
                val (w, h) = fittedSize(info.size.width, info.size.height, limit)
                decoder.setTargetSize(w, h)
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        }
    }
}
