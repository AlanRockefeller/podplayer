/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.ui

import android.app.Application
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import us.dikarya.podplayer.core.model.Chapter
import us.dikarya.podplayer.core.model.ChapterSource
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import us.dikarya.podplayer.R
import us.dikarya.podplayer.ui.browse.BrowseTestEnv
import us.dikarya.podplayer.ui.player.PlayerScreen
import us.dikarya.podplayer.ui.player.PlayerViewModel
import us.dikarya.podplayer.ui.theme.DarkTokens
import us.dikarya.podplayer.ui.theme.PodplayerTheme

/** The full player shows what the session can do: a stopped-on-error episode (UI2-4) and a stream that can't seek (UI2-8). */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class)
class PlayerScreenUiTest {
    private val compose = createComposeRule()
    private val tmp = TemporaryFolder()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(tmp).around(CloseAfter { env.close() }).around(HostActivity()).around(compose)

    private val env by lazy { BrowseTestEnv(tmp.root) }
    private val resources = ApplicationProvider.getApplicationContext<Application>().resources

    private fun show(): PlayerViewModel {
        val feed = env.show("Alpha", episodes = 1)
        env.playback.playEpisode(env.episodeIds(feed).first())
        env.playback.state.value = env.playback.state.value.copy(durationMs = 1_800_000, positionMs = 60_000)
        val vm = PlayerViewModel(env.deps)
        compose.setContent { PodplayerTheme(DarkTokens) { PlayerScreen(vm, onOpenEpisode = {}, onOpenQueue = {}) } }
        val seek = resources.getString(R.string.player_seek)
        compose.waitInRealTime { compose.onAllNodesWithContentDescription(seek).fetchSemanticsNodes().isNotEmpty() }
        return vm
    }

    /** M2-S1: the current chapter, previous and next buttons, and the Chapters sheet, only with chapters. */
    @Test
    fun chaptersShowAndJump() {
        show()
        val next = resources.getString(R.string.player_chapter_next)
        assertTrue(compose.onAllNodesWithContentDescription(next).fetchSemanticsNodes().isEmpty())
        val episode = env.playback.state.value.episodeId!!
        runBlocking {
            env.repos.chapters.saveChapters(
                episode,
                ChapterSource.File,
                listOf(Chapter(0, title = "Opening"), Chapter(30_000, title = "Main part"), Chapter(120_000)),
            )
        }
        compose.waitInRealTime { compose.onAllNodesWithContentDescription(next).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription(resources.getString(R.string.player_chapter, "Main part")).assertExists()
        compose.onNodeWithContentDescription(next).performScrollTo().performClick()
        compose.onNodeWithContentDescription(resources.getString(R.string.player_chapter_previous)).performScrollTo().performClick()
        compose.onNodeWithContentDescription(resources.getString(R.string.player_chapters)).performScrollTo().performClick()
        val untitled = resources.getString(R.string.chapter_row, "2:00", resources.getString(R.string.chapter_untitled, 3))
        compose.waitInRealTime { compose.onAllNodesWithText(untitled).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(untitled).performClick()
        compose.waitForIdle()
        assertEquals(
            listOf("next chapter $episode", "previous chapter $episode", "chapter $episode at 120000"),
            env.playback.commands.takeLast(3),
        )
    }

    @Test
    fun aStoppedEpisodeOffersPlayAndSaysWhy() {
        show()
        env.playback.state.value = env.playback.state.value.copy(failed = true, isPlaying = false)
        val play = resources.getString(R.string.action_play)
        compose.waitInRealTime { compose.onAllNodesWithContentDescription(play).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(resources.getString(R.string.player_failed)).assertExists()
    }

    @Test
    fun theSeekBarIsDisabledWhenTheStreamCantSeek() {
        show()
        val seek = resources.getString(R.string.player_seek)
        compose.onNodeWithContentDescription(seek).assertIsEnabled()
        env.playback.state.value = env.playback.state.value.copy(seekable = false)
        compose.waitInRealTime {
            runCatching { compose.onNodeWithContentDescription(seek).assertIsNotEnabled() }.isSuccess
        }
        compose.onNodeWithContentDescription(seek).assertIsNotEnabled()
    }
}
