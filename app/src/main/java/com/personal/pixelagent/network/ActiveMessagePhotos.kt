package com.personal.pixelagent.network

import android.Manifest
import android.app.Notification
import android.app.Notification.MessagingStyle
import android.app.Person
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Parcelable
import android.os.Process
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.os.BundleCompat
import java.util.concurrent.atomic.AtomicReference

private const val MESSAGES = "com.google.android.apps.messaging"

/** Query the live grant on demand. Do not persist attachments, grants or URIs. */
internal class ActiveMessagePhotos(private val context: Context) {
    private val listener = AtomicReference<NotificationListenerService?>()

    fun connect(service: NotificationListenerService) = listener.set(service)
    fun disconnect(service: NotificationListenerService) {
        listener.compareAndSet(service, null)
    }

    fun forAlerts(
        verified: List<PhotoSource.Notice>, describe: suspend (Uri) -> String, jpeg: suspend (Uri) -> String
    ): Map<PhotoSource, List<MessagePhoto>> {
        val service = listener.get() ?: return emptyMap()
        if (verified.isEmpty()) return emptyMap()
        // Only the newest saved alert for each still-active notification can own a grant.
        val byKey = verified.groupBy { it.alert.sbnKey }.mapValues { (_, rows) -> rows.maxBy { it.alert.postedAt } }
        val active = runCatching {
            service.getActiveNotifications(byKey.keys.take(100).toTypedArray())
        }.getOrNull().orEmpty()
        val photos = mutableMapOf<PhotoSource, List<MessagePhoto>>()
        for (sbn in active) {
            val source = byKey[sbn.key] ?: continue
            val message = runCatching { photoMessage(source, sbn) }.getOrNull() ?: continue
            // Keep a placeholder even when the newest grant has expired. Its
            // absence must never authorize a different, older attachment.
            val uri = message.dataUri
            fun allowed() = uri != null && listener.get() === service && attachment(source, sbn) == uri &&
                context.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
            suspend fun read(block: suspend (Uri) -> String): String {
                if (uri == null || !allowed()) return ""
                return block(uri).takeIf { allowed() }.orEmpty()
            }
            photos[source] = listOf(MessagePhoto(uri.toString(), { read(jpeg) }, { read(describe) }))
        }
        return photos
    }

    private fun canRead(uri: Uri): Boolean {
        val authority = uri.authority ?: return false
        if (uri.scheme != "content" || '@' in authority || uri.encodedAuthority != authority) return false
        if (context.packageManager.resolveContentProvider(authority, 0)?.packageName != MESSAGES) return false
        return context.checkUriPermission(uri, Process.myPid(), Process.myUid(),
            Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED
    }

    internal fun attachment(source: PhotoSource.Notice, sbn: StatusBarNotification): Uri? =
        photoMessage(source, sbn)?.dataUri?.takeIf { canRead(it) }

    private fun photoMessage(source: PhotoSource.Notice, sbn: StatusBarNotification): MessagingStyle.Message? {
        val alert = source.alert
        if (sbn.packageName != MESSAGES || sbn.user != Process.myUserHandle() ||
            sbn.key != alert.sbnKey || sbn.postTime != alert.postedAt) return null
        val extras = sbn.notification.extras ?: return null
        if (extras.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION, true) ||
            extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE) != null) return null
        val local = BundleCompat.getParcelable(extras, Notification.EXTRA_MESSAGING_PERSON, Person::class.java)
            ?: return null
        val bundles = BundleCompat.getParcelableArray(extras, Notification.EXTRA_MESSAGES, Parcelable::class.java)
            ?: return null
        val messages = MessagingStyle.Message.getMessagesFromBundleArray(bundles)
        val message = messages.singleOrNull {
            val author = it.senderPerson
            author != null && author != local && author.name?.toString() == alert.sender &&
                it.timestamp == alert.latestMessageAt &&
                (it.text.isNullOrBlank() || it.text?.toString()?.trim() == alert.body.trim())
        } ?: return null
        if (message.dataMimeType?.startsWith("image/") != true) return null
        return message
    }
}
