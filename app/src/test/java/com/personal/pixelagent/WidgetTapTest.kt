package com.personal.pixelagent

import android.app.Application
import android.app.PendingIntent
import android.content.Intent
import com.personal.pixelagent.gatekeeper.NotificationChannelsManager
import com.personal.pixelagent.ui.MainActivity
import com.personal.pixelagent.ui.VoiceOverlayActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WidgetTapTest {
    @Test fun widgetAndNotificationTapsKeepExplicitImmutableTargetsWithoutSenderOptions() {
        val context = RuntimeEnvironment.getApplication()
        for (code in listOf(102, 105, 201, 202, 204)) {
            val target = if (code == 201 || code == 202) MainActivity::class.java else VoiceOverlayActivity::class.java
            val intent = Intent(context, target).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                if (code == 202) putExtra(MainActivity.EXTRA_FOCUS_KEYBOARD, true)
            }
            val pending = NotificationChannelsManager.activityForTap(context, code, intent)
            val shadow = shadowOf(pending)
            assertNull(shadow.options)
            assertEquals(code, shadow.requestCode)
            assertTrue(pending.isActivity && pending.isImmutable)
            assertTrue(shadow.flags and PendingIntent.FLAG_UPDATE_CURRENT != 0)
            assertEquals(intent.component, shadow.savedIntent.component)
            assertEquals(code == 202, shadow.savedIntent.getBooleanExtra(MainActivity.EXTRA_FOCUS_KEYBOARD, false))
        }
    }
}
