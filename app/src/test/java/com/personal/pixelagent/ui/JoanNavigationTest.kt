package com.personal.pixelagent.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.personal.pixelagent.data.local.ConversationTurnEntity
import com.personal.pixelagent.data.local.NotificationRecordEntity
import com.personal.pixelagent.data.local.TriageTier
import com.personal.pixelagent.data.local.TurnModality
import com.personal.pixelagent.data.local.TurnRole
import com.personal.pixelagent.data.settings.AgentSettingsSnapshot
import com.personal.pixelagent.ui.components.HomeTextHistoryControls
import com.personal.pixelagent.ui.components.NotificationInbox
import com.personal.pixelagent.ui.theme.JoanTheme
import com.personal.pixelagent.voice.LiveVoiceSessionState
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp-night-420dpi")
class JoanNavigationTest {
    @get:Rule val compose = createEmptyComposeRule()

    private fun tab(label: String) = compose.onNode(
        hasText(label) and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)
    )

    @Test fun shortChatKeepsTheDraftAndErrorSeparateWithoutTextingPrompts() {
        val error = "Joan couldn’t verify the last request. Check its outcome before trying again."
        val question = "What has the overall community response been to the latest update?"
        val prior = "An earlier reply in the conversation. ".repeat(40)
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val state = mutableStateOf(MainUiState(
            settings = AgentSettingsSnapshot(true, "", true, false, "", "", null, primaryPhone = true),
            permissions = PermissionReadinessState(listenerEnabled = true, notificationsGranted = true),
            digestItems = emptyList(), spamRecords = emptyList(), alerts = emptyList(),
            connection = "Connected", timeline = listOf(
                ConversationTurnEntity(1, "joan", TurnModality.TEXT, TurnRole.ASSISTANT, prior),
                ConversationTurnEntity(2, "joan", TurnModality.TEXT, TurnRole.USER, question)
            ),
            activeMemories = emptyList(), recentTraces = emptyList(), voiceSession = LiveVoiceSessionState(),
            isSendingText = false, isPairing = false, bannerError = error, notice = null
        ))
        var sends = 0
        activity.setContent {
            JoanTheme {
                // Approximate the space between the header and the open Pixel keyboard.
                Column(Modifier.size(370.dp, 436.dp)) {
                    ScreenNotices(state.value, {}, {}, {}) { state.value = state.value.copy(bannerError = null) }
                    Box(Modifier.weight(1f)) { Chat(state.value) {} }
                    Composer(question, {}, state.value, remember { FocusRequester() }, { sends++ }, {})
                }
            }
        }
        val warning = compose.onNodeWithText(error).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val older = compose.onNodeWithText(prior).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue("Older message $older overlapped warning $warning", older.top > warning.bottom)
        compose.onNodeWithText("Unlock texting").assertDoesNotExist()
        compose.onNodeWithText("Dismiss").performClick()
        compose.onNodeWithText(error).assertDoesNotExist()
        compose.onNodeWithText("Unlock texting").assertDoesNotExist()
        compose.onNode(hasSetTextAction() and hasText(question)).assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, sends) }
        compose.onNodeWithContentDescription("Send message").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1, sends) }
    }

    @Test fun homeHistoryCanBeRevokedDuringAnAccessCheckAndOnlyShowsSourceAvailability() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val enabled = mutableStateOf(false)
        val result = CompletableDeferred<String>()
        activity.setContent {
            JoanTheme {
                Column {
                    HomeTextHistoryControls(true, enabled.value, { enabled.value = it }) { result.await() }
                }
            }
        }
        val toggle = compose.onNodeWithContentDescription("Home text history")
        toggle.assertIsOff().performClick().assertIsOn()
        compose.onNodeWithText("Check access").performClick()
        compose.onNodeWithText("Checking this phone…").assertIsDisplayed()
        toggle.performClick().assertIsOff()
        val summary = homeTextAccessSummary(Json.parseToJsonElement("""
            {"count":372,"sender":"hidden","sources":{"sms":"ok","mms":"partial",
            "contacts":"permission","notifications":"hidden"}}
        """).jsonObject)
        assertEquals("SMS available · MMS limited · Saved notifications unavailable · Contacts permission needed", summary)
        result.complete(summary)
        compose.onNodeWithText(summary).assertDoesNotExist()
        toggle.performClick()
        compose.onNodeWithText("Check access").performClick()
        compose.onNodeWithText(summary).assertIsDisplayed()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun pixelFontScaleKeepsStatusAndActionsVisible() {
        val state = MainUiState(
            settings = AgentSettingsSnapshot(true, "", true, false, "", "", null),
            permissions = PermissionReadinessState(listenerEnabled = true, notificationsGranted = true),
            digestItems = emptyList(), spamRecords = emptyList(),
            alerts = listOf(NotificationRecordEntity(
                id = 1, sbnKey = "demo", packageName = "example", appName = "Messages", sender = "Maya",
                title = "Maya", body = "The train is on time. See you at the station!", tier = TriageTier.URGENT,
                reasoningRationale = "Direct message"
            )),
            connection = "Connected", timeline = emptyList(), activeMemories = emptyList(), recentTraces = emptyList(),
            voiceSession = LiveVoiceSessionState(), isSendingText = false, isPairing = false, bannerError = null, notice = null
        )
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        var controls = false
        val page = mutableStateOf(Page.TODAY)
        activity.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.3f)) {
                JoanTheme {
                    JoanLayout("Connected", true, page.value, true, { controls = true }, { page.value = it }) {
                        Box(Modifier.weight(1f)) {
                            NotificationInbox(state, NotificationDay.current(), rememberLazyListState(), false, false,
                                {}, { true }, {}, {}, {}, {}, {}, {}, {}, {})
                        }
                        Composer("", {}, state, remember { FocusRequester() }, {}, {})
                    }
                }
            }
        }
        val status = compose.onNodeWithText("Connected", useUnmergedTree = true).assertIsDisplayed()
        val wordmark = compose.onNodeWithText("Joan", useUnmergedTree = true).assertIsDisplayed()
        val statusBounds = status.fetchSemanticsNode().boundsInRoot
        val wordmarkBounds = wordmark.fetchSemanticsNode().boundsInRoot
        assertTrue("Status $statusBounds should sit below Joan $wordmarkBounds", statusBounds.top > wordmarkBounds.bottom)
        compose.onNodeWithText("History").assertIsDisplayed()
        compose.onNodeWithText("Rules").assertIsDisplayed()
        tab("Today").assertIsSelected()
        val composer = compose.onNodeWithText("Message Joan").assertIsDisplayed().getUnclippedBoundsInRoot()
        for (name in listOf("Today", "For You", "Chat")) {
            val target = tab(name).assertIsDisplayed().assertHeightIsAtLeast(48.dp)
            assertTrue(target.getUnclippedBoundsInRoot().top > composer.bottom)
        }
        compose.runOnIdle {
            val window = activity.window.decorView
            val bitmap = Bitmap.createBitmap(window.width, window.height, Bitmap.Config.ARGB_8888)
            window.draw(Canvas(bitmap))
            val output = File("build/joan-check/navigation.png")
            output.parentFile?.mkdirs()
            output.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        compose.onNodeWithContentDescription("Settings and rules").performClick()
        compose.runOnIdle { assertTrue(controls) }
        tab("For You").performClick().assertIsSelected()
        tab("Chat").performClick().assertIsSelected()
        compose.onNodeWithText("Joan").performClick()
        tab("Today").assertIsSelected()
    }

    @Test fun enlargedTextKeepsConnectionAndNavigationReadableOnANarrowScreen() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                JoanTheme {
                    Column(Modifier.width(320.dp).padding(horizontal = 20.dp)) {
                        JoanHeader("Connecting", false, false, {}, {})
                        JoanNavigation(Page.CHAT, true, false) {}
                    }
                }
            }
        }
        val status = compose.onNodeWithText("Connecting", useUnmergedTree = true).assertIsDisplayed()
        val settings = compose.onNodeWithContentDescription("Settings and rules").assertIsDisplayed()
        assertTrue(status.getUnclippedBoundsInRoot().right < settings.getUnclippedBoundsInRoot().left)
        for (name in listOf("Today", "For You", "Chat")) {
            tab(name).assertIsDisplayed().assertWidthIsAtLeast(48.dp)
        }
        tab("Chat").assertIsSelected()
    }

    @Test fun secondaryPagesAndPrivateModeKeepTodayAndChatAvailable() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val page = mutableStateOf(Page.HISTORY)
        activity.setContent {
            JoanTheme {
                Column {
                    JoanHeader("Offline", false, true, {}, {})
                    JoanNavigation(page.value, canBrowse = false, short = true) { page.value = it }
                }
            }
        }
        compose.onNodeWithText("Offline").assertIsDisplayed()
        tab("For You").assertDoesNotExist()
        for (screen in listOf(Page.HISTORY, Page.HELD, Page.SPAM)) {
            compose.runOnIdle { page.value = screen }
            tab("Today").assertIsSelected().performClick()
            compose.runOnIdle { assertEquals(Page.TODAY, page.value) }
            tab("Chat").performClick().assertIsSelected()
        }
    }
}
