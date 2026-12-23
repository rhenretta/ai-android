package com.personal.pixelagent.ui

import android.app.Application
import android.os.Bundle
import android.os.Looper
import android.provider.Settings
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import com.personal.pixelagent.data.local.ConversationTurnEntity
import com.personal.pixelagent.data.local.TurnModality
import com.personal.pixelagent.data.local.TurnRole
import com.personal.pixelagent.data.settings.AgentSettingsSnapshot
import com.personal.pixelagent.network.androidPhoneName
import com.personal.pixelagent.ui.theme.JoanTheme
import com.personal.pixelagent.voice.LiveVoiceSessionState
import java.time.Duration
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ScreenCaptureTest {
    @get:Rule val compose = createEmptyComposeRule()

    class ReviewActivity : ComponentActivity() {
        val privateView = mutableStateOf(true)
        var previewsEnabled = true
        override fun setRecentsScreenshotEnabled(enabled: Boolean) {
            previewsEnabled = enabled
            super.setRecentsScreenshotEnabled(enabled)
        }
        override fun onCreate(state: Bundle?) {
            super.onCreate(state)
            setJoanContent { SensitiveContent(privateView.value) }
        }
    }

    private fun secure(activity: ComponentActivity): Boolean {
        compose.waitForIdle()
        val root = activity.window.decorView
        check(root.isAttachedToWindow)
        // Robolectric's synthetic hardware renderer has no display surface
        // to signal frame commits. Complete the pending frame explicitly.
        if (root.isHardwareAccelerated) {
            val callbacks = org.robolectric.util.ReflectionHelpers.callInstanceMethod<List<Runnable>?>(
                root.viewTreeObserver, "captureFrameCommitCallbacks")
            callbacks?.forEach { it.run() }
        }
        compose.mainClock.advanceTimeBy(100)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
        return activity.window.attributes.flags and FLAG_SECURE != 0
    }

    @Test fun nestedSurfacesAndReplacementKeepProtectionUntilTheLastSurfaceCloses() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val pairing = mutableStateOf(false)
        val approval = mutableStateOf(false)
        activity.setJoanContent {
            SensitiveContent(pairing.value)
            SensitiveContent(approval.value)
        }
        assertFalse(secure(activity))
        pairing.value = true
        assertTrue(secure(activity))
        approval.value = true
        assertTrue(secure(activity))
        pairing.value = false
        assertTrue(secure(activity))
        approval.value = false
        pairing.value = true
        assertTrue(secure(activity))
        pairing.value = false
        assertFalse(secure(activity))
    }

    @Test fun recreatedWindowReappliesProtectionAndKeepsRecentsHiddenWhenPublic() {
        val controller = Robolectric.buildActivity(ReviewActivity::class.java).setup()
        val first = controller.get()
        assertTrue(secure(first))
        controller.recreate()
        val second = controller.get()
        assertNotSame(first, second)
        assertTrue(secure(second))
        second.privateView.value = false
        assertFalse(secure(second))
        assertFalse(second.previewsEnabled)
    }

    @Test fun chatBlocksTemporaryReviewAndPrivateTurnsThenReopensForSharedHistory() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val session = mutableStateOf("joan")
        activity.setJoanContent {
            JoanTheme {
                val turn = ConversationTurnEntity(1, session.value, TurnModality.TEXT, TurnRole.ASSISTANT, "Test")
                Chat(MainUiState(
                    settings = AgentSettingsSnapshot(true, "", true, false, "", "", null),
                    permissions = PermissionReadinessState(), digestItems = emptyList(), spamRecords = emptyList(),
                    alerts = emptyList(), connection = "Connected", timeline = listOf(turn),
                    activeMemories = emptyList(), recentTraces = emptyList(), voiceSession = LiveVoiceSessionState(),
                    isSendingText = false, isPairing = false, bannerError = null, notice = null
                )) {}
            }
        }
        assertFalse(secure(activity))
        session.value = "temporary"
        assertTrue(secure(activity))
        session.value = "private"
        assertTrue(secure(activity))
        session.value = "home"
        assertFalse(secure(activity))
    }

    @Test fun renameAndResetLeaveTheAndroidDeviceNameAlone() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        Settings.Global.putString(activity.contentResolver, Settings.Global.DEVICE_NAME, "Galaxy")
        val show = mutableStateOf(true)
        val saved = mutableListOf<String?>()
        activity.setJoanContent {
            JoanTheme {
                if (show.value) RenamePhone(androidPhoneName(activity), { show.value = false }) {
                    saved.add(it)
                    show.value = false
                }
            }
        }
        assertTrue(secure(activity))
        compose.onNode(hasSetTextAction() and hasText("Galaxy")).performTextReplacement(" Office ")
        compose.onNodeWithText("Save").performClick()
        assertFalse(secure(activity))
        show.value = true
        compose.onNodeWithText("Use Android name").performClick()
        assertFalse(secure(activity))
        assertEquals(listOf("Office", null), saved)
        assertEquals("Galaxy", androidPhoneName(activity))
    }

    @Test fun voiceDistinguishesPublicSpeechFromProtectedSessionsAndTranscripts() {
        val voice = LiveVoiceSessionState(rollingTranscript = "Ordinary answer")
        assertFalse(voice.requiresSecureScreen)
        assertTrue(voice.copy(isPrivateMode = true).requiresSecureScreen)
        assertTrue(voice.copy(lockedSession = true).requiresSecureScreen)
        assertTrue(voice.copy(awaitingTextAnswer = true).requiresSecureScreen)
        assertTrue(voice.copy(privateTranscript = true).requiresSecureScreen)
        assertFalse(voice.copy(privateTranscript = true, rollingTranscript = "").requiresSecureScreen)
    }
}
