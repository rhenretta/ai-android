package com.personal.pixelagent.ui

import android.app.Application
import android.app.KeyguardManager
import android.content.Intent
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.personal.pixelagent.network.DeviceLockedException
import java.time.Duration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ForegroundRefreshTest {
    private val main = shadowOf(Looper.getMainLooper())
    private val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
    private val activity = controller.get()
    private val keyguard = shadowOf(activity.getSystemService(KeyguardManager::class.java))
    private var invalidations = 0
    private val foreground = ForegroundRefresh(activity) { invalidations++ }

    private fun signal(action: String, locked: Boolean) {
        keyguard.setIsDeviceLocked(locked)
        activity.sendBroadcast(Intent(action))
        main.idle()
    }

    @Test fun resumeBeforeUnlockRestartsBothReadsOnceWithoutWaitingForPollTimers() {
        var chats = 0
        var feeds = 0
        val delayed = CompletableDeferred<Unit>()
        activity.lifecycleScope.launch {
            foreground.poll(10_000) { if (++chats == 1) delayed.await() }
        }
        activity.lifecycleScope.launch { foreground.poll(300_000) { feeds++ } }
        main.idle()
        assertEquals(1, chats)
        assertEquals(1, feeds)
        signal(Intent.ACTION_SCREEN_OFF, true)
        controller.pause().stop().restart().start().resume()
        signal(Intent.ACTION_USER_PRESENT, true)
        main.idleFor(Duration.ofSeconds(12))
        assertEquals(1, chats)
        assertEquals(1, feeds)
        signal(Intent.ACTION_USER_PRESENT, false)
        signal(Intent.ACTION_USER_PRESENT, false)
        assertEquals(1, invalidations)
        assertEquals(2, chats)
        assertEquals(2, feeds)
        main.idleFor(Duration.ofSeconds(10))
        assertEquals(3, chats)
        assertEquals(2, feeds)
        controller.pause().stop().destroy()
    }

    @Test fun unlockingWhileStoppedDefersWorkUntilResumeAndAlsoHandlesMissedBroadcast() {
        var reads = 0
        activity.lifecycleScope.launch { foreground.poll(10_000) { reads++ } }
        main.idle()
        controller.pause().stop()
        signal(Intent.ACTION_SCREEN_OFF, true)
        signal(Intent.ACTION_USER_PRESENT, false)
        assertEquals(1, reads)
        controller.restart().start().resume()
        main.idle()
        assertEquals(2, reads)
        signal(Intent.ACTION_SCREEN_OFF, true)
        controller.pause().stop()
        keyguard.setIsDeviceLocked(false)
        controller.restart().start().resume()
        main.idle()
        assertEquals(3, reads)
        assertEquals(2, invalidations)
        controller.pause().stop().destroy()
    }

    @Test fun lockingDuringConnectionWaitsQuietlyEvenIfKeyguardClearsAfterUserPresent() {
        var reads = 0
        activity.lifecycleScope.launch {
            foreground.poll(300_000) {
                if (++reads == 1) {
                    keyguard.setIsDeviceLocked(true)
                    throw DeviceLockedException()
                }
            }
        }
        main.idle()
        signal(Intent.ACTION_USER_PRESENT, true)
        main.idleFor(Duration.ofSeconds(2))
        assertEquals(1, reads)
        keyguard.setIsDeviceLocked(false)
        main.idleFor(Duration.ofSeconds(1))
        assertEquals(2, reads)
        assertEquals(1, invalidations)
        controller.pause().stop().destroy()
    }
}
