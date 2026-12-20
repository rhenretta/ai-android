package com.personal.pixelagent.ui

import android.app.Application
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import com.personal.pixelagent.ui.components.PicksPage
import com.personal.pixelagent.ui.theme.JoanTheme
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
class ForYouPageTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun storyCanBeSavedOpenedAskedAboutAndHidden() {
        val state = mutableStateOf(PicksState(items = listOf(sampleStory), status = "ready"))
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        var question: Pick? = null
        val opened = mutableListOf<Pick>()
        activity.setContent {
            JoanTheme {
                PicksPage(state.value, onRefresh = {},
                    onSave = { state.value = state.value.copy(saved = if (state.value.saved.isEmpty()) listOf(it) else emptyList()) },
                    onHide = { state.value = PicksState(status = "hidden") },
                    onAsk = { question = it }, onOpened = { opened.add(it) })
            }
        }
        compose.onNodeWithText("For You").assertIsDisplayed()
        compose.onNodeWithText("Trending").assertDoesNotExist()
        compose.onNodeWithText("Top stories").assertDoesNotExist()
        compose.onNodeWithText("Astronomy").assertIsDisplayed()
        compose.onNodeWithContentDescription("Save " + sampleStory.title).performScrollTo().performClick()
        compose.onNodeWithText("Saved").performClick()
        compose.runOnIdle { assertTrue(opened.isEmpty()) }
        compose.onNodeWithText("Read").performScrollTo().performClick()
        val intent = shadowOf(activity).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertTrue(intent.hasCategory(Intent.CATEGORY_BROWSABLE))
        assertEquals(sampleStory.url, intent.dataString)
        compose.onNodeWithText("Ask Joan").performClick()
        compose.runOnIdle { assertEquals(sampleStory, question) }
        compose.onNodeWithContentDescription("Remove " + sampleStory.title + " from Saved").performClick()
        compose.onNodeWithText("Tap the bookmark on a story to save it here.").assertIsDisplayed()
        compose.onNodeWithText("Feed").performClick()
        compose.onNodeWithContentDescription("Hide " + sampleStory.title).performScrollTo().performClick()
        compose.onNodeWithText(sampleStory.title).assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf(sampleStory), opened) }
    }

    @Test fun headlineOpensOnceFailedLaunchDoesNotCountAndSystemBackReturnsToFeed() {
        val state = mutableStateOf(PicksState(
            items = listOf(sampleStory), status = "ready", refreshing = true
        ))
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        var opened = 0
        activity.setContent {
            JoanTheme {
                PicksPage(state.value, {}, {}, {}, {}, { opened++ })
            }
        }
        compose.onNodeWithText(sampleStory.title).assertIsDisplayed().assertHasClickAction().performClick()
        assertEquals(sampleStory.url, shadowOf(activity).nextStartedActivity.dataString)
        compose.onNodeWithText("Saved").performClick()
        compose.onNodeWithText("Feed").assertIsDisplayed()
        compose.runOnIdle { activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithText(sampleStory.title).assertIsDisplayed()
        val article = sampleStory.copy(reason = "Based on your conversations", url = "http://unsafe")
        compose.runOnIdle { state.value = state.value.copy(items = listOf(article), refreshing = false) }
        compose.onNodeWithText(article.reason, substring = true).assertIsDisplayed()
        compose.onNodeWithText("Read").performScrollTo().performClick()
        compose.onNodeWithText("Couldn’t open this link", substring = true).performScrollTo().assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, opened) }
        compose.runOnIdle { state.value = PicksState(status = "empty") }
        compose.onNodeWithText("No new stories match your interests right now.").assertIsDisplayed()
    }
}
