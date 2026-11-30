package com.personal.pixelagent.gatekeeper

import android.app.Notification
import android.app.NotificationManager
import android.os.Process
import android.service.notification.NotificationListenerService.Ranking
import android.service.notification.StatusBarNotification

internal object NotificationInterceptionPolicy {
    fun shouldLeaveInShade(
        notification: StatusBarNotification,
        ranking: Ranking?,
        ownPackageName: String
    ): Boolean = shouldLeaveInShade(readSource(notification, ranking), ownPackageName)

    fun canAlert(notification: StatusBarNotification, ranking: Ranking?): Boolean =
        canAlert(readSource(notification, ranking))

    internal fun shouldLeaveInShade(source: Source, ownPackageName: String): Boolean =
        source.packageName == ownPackageName ||
            source.packageName in PRESERVED_PACKAGES ||
            source.isPlatformOrigin ||
            source.flags and PRESERVED_FLAGS != 0 ||
            source.category in PRESERVED_CATEGORIES ||
            !canInterruptByDesign(source) ||
            !(source.hasSound || source.hasVibration)

    internal fun canAlert(source: Source): Boolean = canInterruptByDesign(source) && source.hasSound

    // A channel's configuration survives a temporary Do Not Disturb filter. The posting
    // path applies the current interruption filter separately.
    private fun canInterruptByDesign(source: Source): Boolean {
        if ((source.importance ?: NotificationManager.IMPORTANCE_UNSPECIFIED) < NotificationManager.IMPORTANCE_DEFAULT) {
            return false
        }
        if (!source.isGrouped) return true

        val isSummary = source.flags and Notification.FLAG_GROUP_SUMMARY != 0
        return when (source.groupAlertBehavior) {
            Notification.GROUP_ALERT_SUMMARY -> isSummary
            Notification.GROUP_ALERT_CHILDREN -> !isSummary
            else -> true
        }
    }

    private fun readSource(sbn: StatusBarNotification, ranking: Ranking?): Source {
        val notification = sbn.notification
        val channel = ranking?.channel
        return Source(
            packageName = sbn.packageName,
            isPlatformOrigin = sbn.uid >= 0 && !Process.isApplicationUid(sbn.uid),
            category = notification.category,
            flags = notification.flags,
            importance = ranking?.importance,
            hasSound = !channel?.sound?.toString().isNullOrEmpty(),
            hasVibration = channel?.shouldVibrate() == true,
            isGrouped = !notification.group.isNullOrEmpty(),
            groupAlertBehavior = notification.groupAlertBehavior
        )
    }

    internal data class Source(
        val packageName: String,
        val isPlatformOrigin: Boolean,
        val category: String?,
        val flags: Int,
        val importance: Int?,
        val hasSound: Boolean,
        val hasVibration: Boolean,
        val isGrouped: Boolean,
        val groupAlertBehavior: Int
    )

    private val PRESERVED_PACKAGES = setOf("android", "com.android.systemui", "com.google.android.apps.weather")

    private const val PRESERVED_FLAGS = Notification.FLAG_FOREGROUND_SERVICE or
        Notification.FLAG_ONGOING_EVENT or Notification.FLAG_NO_CLEAR or Notification.FLAG_GROUP_SUMMARY

    private val PRESERVED_CATEGORIES = setOf(
        Notification.CATEGORY_ALARM,
        Notification.CATEGORY_CALL,
        Notification.CATEGORY_LOCATION_SHARING,
        Notification.CATEGORY_NAVIGATION,
        Notification.CATEGORY_PROGRESS,
        Notification.CATEGORY_SERVICE,
        Notification.CATEGORY_STATUS,
        Notification.CATEGORY_STOPWATCH,
        Notification.CATEGORY_SYSTEM,
        Notification.CATEGORY_TRANSPORT,
        Notification.CATEGORY_WORKOUT
    )
}
