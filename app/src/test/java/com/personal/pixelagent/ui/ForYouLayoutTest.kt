package com.personal.pixelagent.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.personal.pixelagent.data.settings.AgentSettingsSnapshot
import com.personal.pixelagent.ui.components.PicksPage
import com.personal.pixelagent.ui.theme.JoanTheme
import com.personal.pixelagent.voice.LiveVoiceSessionState
import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ForYouLayoutTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test @Config(qualifiers = "w411dp-h891dp-night-420dpi")
    fun pixel() = preview("pixel", 1.3f)

    @Test @Config(qualifiers = "w320dp-h740dp-notnight-xhdpi")
    fun narrow() = preview("narrow", 2f)

    private fun preview(size: String, scale: Float) {
        val state = MainUiState(
            settings = AgentSettingsSnapshot(true, "", true, false, "", "", null),
            permissions = PermissionReadinessState(listenerEnabled = true, notificationsGranted = true),
            digestItems = emptyList(), spamRecords = emptyList(), alerts = emptyList(),
            connection = "Connected", timeline = emptyList(), activeMemories = emptyList(), recentTraces = emptyList(),
            voiceSession = LiveVoiceSessionState(), isSendingText = false, isPairing = false, bannerError = null, notice = null
        )
        val first = sampleStory.copy(
            title = "A new telescope maps the heart of the Milky Way",
            summary = "An infrared survey lets astronomers see through the dust that hides the oldest stars in our galaxy.",
            reason = "Based on your conversations", url = "https://science.example/sky"
        )
        val second = sampleStory.copy(
            id = "news-eeeeeeeeeeeeeeeeeeee", title = "How city trees keep sidewalks cool",
            summary = "Researchers measured the shade cast by different tree species on busy streets.",
            topic = "Urban design", reason = "A topic you follow", url = "https://city.example/trees"
        )
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale)) {
                JoanTheme {
                    JoanLayout("Connected", true, Page.FOR_YOU, true, {}, {}) {
                        Box(Modifier.weight(1f)) {
                            PicksPage(
                                PicksState(items = listOf(first, second), status = "ready"),
                                {}, {}, {}, {}, {}
                            )
                        }
                        Composer("", {}, state, remember { FocusRequester() }, {}, {})
                    }
                }
            }
        }
        compose.onNodeWithText(first.title).assertHasClickAction().assertIsDisplayed()
        compose.onNodeWithContentDescription("Refresh stories").assertIsDisplayed()
        fun screenshot(label: String) = compose.runOnIdle {
            val window = activity.window.decorView
            val bitmap = Bitmap.createBitmap(window.width, window.height, Bitmap.Config.ARGB_8888)
            window.draw(Canvas(bitmap))
            val output = File("build/joan-check/for-you-$label.png")
            output.parentFile?.mkdirs()
            output.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        screenshot(size)
        val hide = compose.onNodeWithContentDescription("Hide ${first.title}")
            .performScrollTo().assertIsDisplayed().assertWidthIsAtLeast(48.dp)
        val bookmark = compose.onNodeWithContentDescription("Save ${first.title}")
            .assertIsDisplayed().assertWidthIsAtLeast(48.dp)
        val ask = compose.onAllNodesWithText("Ask Joan").onFirst().assertIsDisplayed()
        assertTrue(ask.getUnclippedBoundsInRoot().right <= bookmark.getUnclippedBoundsInRoot().left)
        assertTrue(bookmark.getUnclippedBoundsInRoot().right <= hide.getUnclippedBoundsInRoot().left)
        if (scale == 2f) screenshot("narrow-actions")
    }
}
