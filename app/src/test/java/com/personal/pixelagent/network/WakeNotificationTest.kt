package com.personal.pixelagent.network

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.pm.PackageManager
import android.telephony.TelephonyManager
import androidx.work.OutOfQuotaPolicy
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSubscriptionManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WakeNotificationTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Test fun statusNotificationAndExpeditedWorkerContainNoCommandOrToken() {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val manager = context.getSystemService(NotificationManager::class.java)
        showWakeNotice(context)
        val notice = manager.activeNotifications.single().notification
        assertEquals("Connecting to Joan", notice.extras.getString(Notification.EXTRA_TITLE))
        assertEquals(Notification.CATEGORY_STATUS, notice.category)
        assertNull(notice.contentIntent)
        assertTrue(notice.actions.isNullOrEmpty())
        assertEquals(30_000L, notice.timeoutAfter)
        val fields = mapOf("op" to "wake", "nonce" to "a".repeat(32),
            "binding" to "b".repeat(32), "expires" to "1234567890")
        val request = checkNotNull(WakeSignal.parse(fields)).request().workSpec
        assertTrue(request.expedited)
        assertEquals(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST, request.outOfQuotaPolicy)
        assertEquals(fields - "op", request.input.keyValueMap)
    }

    @Test fun readinessUsesTheSamePermissionAndDefaultLineAsDispatchWithoutSelectingAnyone() {
        fun info() = wakeRegistration(context, "fake").frameFor("request", "b".repeat(32), null)
        shadowOf(context).denyPermissions(Manifest.permission.SEND_SMS, Manifest.permission.READ_CONTACTS)
        assertEquals(JsonPrimitive(false), info()["contacts_permission"])
        assertEquals(JsonPrimitive(false), info()["sms_permission"])
        assertEquals(JsonPrimitive(false), info()["sms_ready"])
        shadowOf(context).grantPermissions(Manifest.permission.SEND_SMS, Manifest.permission.READ_CONTACTS)
        ShadowSubscriptionManager.setDefaultSmsSubscriptionId(-1)
        assertEquals(JsonPrimitive(true), info()["contacts_permission"])
        assertEquals(JsonPrimitive(true), info()["sms_permission"])
        assertEquals(JsonPrimitive(false), info()["sms_ready"])
        ShadowSubscriptionManager.setDefaultSmsSubscriptionId(9)
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_TELEPHONY_MESSAGING, true)
        val manager = context.getSystemService(TelephonyManager::class.java)
        shadowOf(manager).setTelephonyManagerForSubscriptionId(9, manager)
        shadowOf(manager).setSimState(TelephonyManager.SIM_STATE_READY)
        val row = info()
        assertEquals(JsonPrimitive(true), row["sms_ready"])
        assertEquals(setOf("op", "id", "binding", "token", "contacts_permission", "sms_permission", "sms_ready"),
            row.keys)
    }
}
