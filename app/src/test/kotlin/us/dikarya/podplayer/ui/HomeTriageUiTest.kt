/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.ui

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performCustomAccessibilityActionWithLabel
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import us.dikarya.podplayer.R
import us.dikarya.podplayer.ui.browse.BrowseTestEnv
import us.dikarya.podplayer.ui.browse.LocalSnackbars
import us.dikarya.podplayer.ui.home.HomeScreen
import us.dikarya.podplayer.ui.home.HomeViewModel
import us.dikarya.podplayer.ui.home.newRowTag
import us.dikarya.podplayer.ui.theme.DarkTokens
import us.dikarya.podplayer.ui.theme.PodplayerTheme

/**
 * M2-S4: triage on Home's New episodes. Swipe left dismisses (Undo in the snackbar), swipe right queues (the row
 * stays, marked), and both are reachable without swiping: TalkBack's actions and the row's menu. "Dismiss all" too.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, qualifiers = "w360dp-h800dp")
class HomeTriageUiTest {
    private val compose = createComposeRule()
    private val tmp = TemporaryFolder()

    @get:Rule
    // The library closes after the screen is gone, so no write of its view model resumes on a closed database.
    val rules: RuleChain = RuleChain.outerRule(tmp).around(CloseAfter { env.close() }).around(HostActivity()).around(compose)

    private val env by lazy { BrowseTestEnv(tmp.root) }
    private val context get() = ApplicationProvider.getApplicationContext<Application>()

    private fun listed() = runBlocking { env.repos.episodes.latest(100).first().map { it.id } }

    private fun queued() = runBlocking { env.repos.queue.entries().first().map { it.episodeId } }

    private fun shown(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun textShown(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    /** Home with the shell's snackbar host; returns the ids of Alpha's episodes, newest first. */
    private fun home(episodes: Int = 3): List<Long> {
        val feed = env.show("Alpha", episodes = episodes)
        val ids = env.episodeIds(feed)
        val snackbars = SnackbarHostState()
        compose.setContent {
            PodplayerTheme(DarkTokens) {
                CompositionLocalProvider(LocalSnackbars provides snackbars) {
                    Box {
                        HomeScreen(remember { HomeViewModel(env.deps) }, onOpenEpisode = {}, onOpenShow = {}, onDiscover = {})
                        SnackbarHost(snackbars)
                    }
                }
            }
        }
        compose.waitInRealTime { shown(newRowTag(ids.first())) }
        return ids
    }

    /** The row of [id]; this test's tall screen shows every row without scrolling. */
    private fun row(id: Long) = compose.onNodeWithTag(newRowTag(id))

    @Test
    fun swipingLeftDismissesAndUndoBringsTheRowBackReadyToSwipeAgain() {
        val (newest, middle, oldest) = home()
        row(newest).performTouchInput { swipeLeft() }

        compose.waitInRealTime { listed() == listOf(middle, oldest) && !shown(newRowTag(newest)) }
        val message = context.resources.getQuantityString(R.plurals.home_dismissed, 1, 1)
        compose.waitInRealTime { textShown(message) }
        assertEquals("nothing else changed", emptyList<Long>(), queued())

        compose.onNodeWithText(context.getString(R.string.undo)).performClick()
        compose.waitInRealTime { listed() == listOf(newest, middle, oldest) && shown(newRowTag(newest)) }
        // Back in place, not still swiped away, and it can be swiped again.
        compose.waitInRealTime { runCatching { compose.onNodeWithText("Alpha 1").assertIsDisplayed() }.isSuccess }
        row(newest).performTouchInput { swipeLeft() }
        compose.waitInRealTime { listed() == listOf(middle, oldest) }
    }

    @Test
    fun swipingRightQueuesAndTheRowStaysMarkedQueued() {
        val (newest, _, _) = home()
        row(newest).performTouchInput { swipeRight() }

        compose.waitInRealTime { queued() == listOf(newest) }
        val inQueue = context.getString(R.string.episode_in_queue)
        // The row is one TalkBack item, so its merged text holds the mark.
        compose.waitInRealTime { compose.onAllNodes(hasTestTag(newRowTag(newest)) and hasText(inQueue, substring = true)).fetchSemanticsNodes().isNotEmpty() }
        assertTrue("still listed", newest in listed())
        // The row springs back into place.
        compose.waitInRealTime { runCatching { compose.onNodeWithText("Alpha 1").assertIsDisplayed() }.isSuccess }

        // M2.md: the swipe queues; it never takes an episode out of the queue (the menu does that).
        row(newest).performTouchInput { swipeRight() }
        compose.waitForIdle()
        assertEquals(listOf(newest), queued())
        compose.waitInRealTime { runCatching { compose.onNodeWithText("Alpha 1").assertIsDisplayed() }.isSuccess }
    }

    @Test
    fun theSwipeActionsAreReachableWithoutSwiping() {
        val (newest, middle, oldest) = home()
        val addToQueue = context.getString(R.string.action_add_to_queue)
        val dismiss = context.getString(R.string.action_dismiss)

        // TalkBack: the row's own actions.
        row(newest).performCustomAccessibilityActionWithLabel(addToQueue)
        compose.waitInRealTime { queued() == listOf(newest) }
        row(middle).performCustomAccessibilityActionWithLabel(dismiss)
        compose.waitInRealTime { listed() == listOf(newest, oldest) }

        // Everyone else: the row's menu, a button.
        val more = context.getString(R.string.action_more_episode, "Alpha 3")
        compose.onNodeWithContentDescription(more).performClick()
        compose.onNodeWithText(addToQueue).performClick()
        compose.waitInRealTime { queued() == listOf(newest, oldest) }
        compose.onNodeWithContentDescription(more).performClick()
        compose.onNodeWithText(dismiss).performClick()
        compose.waitInRealTime { listed() == listOf(newest) }
    }

    @Test
    fun dismissAllEmptiesNewEpisodesAndUndoBringsThemBack() {
        val ids = home()
        compose.onNodeWithText(context.getString(R.string.home_dismiss_all)).performClick()
        compose.waitInRealTime { listed().isEmpty() }
        compose.waitInRealTime { textShown(context.getString(R.string.home_no_new_episodes)) }
        compose.waitInRealTime { textShown(context.resources.getQuantityString(R.plurals.home_dismissed, 3, 3)) }
        compose.onNodeWithText(context.getString(R.string.undo)).performClick()
        compose.waitInRealTime { listed() == ids && shown(newRowTag(ids.first())) }
    }
}
