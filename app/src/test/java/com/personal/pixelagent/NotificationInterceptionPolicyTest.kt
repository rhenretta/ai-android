package com.personal.pixelagent

import android.app.Notification
import android.app.NotificationManager
import com.personal.pixelagent.gatekeeper.NotificationInterceptionPolicy
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationInterceptionPolicyTest {
    private val appPackage = "com.personal.pixelagent"
    private val message = NotificationInterceptionPolicy.Source(
        packageName = "com.example.messaging",
        isPlatformOrigin = false,
        category = Notification.CATEGORY_MESSAGE,
        flags = 0,
        importance = NotificationManager.IMPORTANCE_DEFAULT,
        hasSound = true,
        hasVibration = false,
        isGrouped = false,
        groupAlertBehavior = Notification.GROUP_ALERT_ALL
    )

    @Test
    fun `preserves core system and informational notifications`() {
        val protected = listOf(
            message.copy(packageName = appPackage),
            message.copy(packageName = "com.android.systemui", category = null),
            message.copy(isPlatformOrigin = true, category = null),
            message.copy(packageName = "com.google.android.apps.weather", category = null),
            message.copy(category = Notification.CATEGORY_STATUS),
            message.copy(category = Notification.CATEGORY_PROGRESS),
            message.copy(category = Notification.CATEGORY_ALARM),
            message.copy(category = Notification.CATEGORY_CALL),
            message.copy(flags = Notification.FLAG_FOREGROUND_SERVICE),
            message.copy(flags = Notification.FLAG_ONGOING_EVENT),
            message.copy(flags = Notification.FLAG_GROUP_SUMMARY)
        )
        assertTrue(protected.all { NotificationInterceptionPolicy.shouldLeaveInShade(it, appPackage) })
    }

    @Test
    fun `preserves quiet channels and notifications with missing ranking`() {
        val quiet = listOf(
            message.copy(importance = NotificationManager.IMPORTANCE_LOW),
            message.copy(hasSound = false),
            message.copy(importance = null),
            message.copy(isGrouped = true, groupAlertBehavior = Notification.GROUP_ALERT_SUMMARY)
        )
        assertTrue(quiet.all { NotificationInterceptionPolicy.shouldLeaveInShade(it, appPackage) })
        assertTrue(quiet.none { NotificationInterceptionPolicy.canAlert(it) })
    }

    @Test
    fun `permits processing interruptive messages and never promotes vibration to sound`() {
        assertFalse(NotificationInterceptionPolicy.shouldLeaveInShade(message, appPackage))
        assertTrue(NotificationInterceptionPolicy.canAlert(message))

        val vibrationOnly = message.copy(hasSound = false, hasVibration = true)
        assertFalse(NotificationInterceptionPolicy.shouldLeaveInShade(vibrationOnly, appPackage))
        assertFalse(NotificationInterceptionPolicy.canAlert(vibrationOnly))
    }
}
