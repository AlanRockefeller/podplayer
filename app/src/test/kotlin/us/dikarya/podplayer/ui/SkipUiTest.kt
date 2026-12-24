/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.ui

import android.app.Application
import android.database.sqlite.SQLiteFullException
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import us.dikarya.podplayer.R
import us.dikarya.podplayer.core.model.ShowSkips
import us.dikarya.podplayer.playback.SkipKind
import us.dikarya.podplayer.playback.SkipOffer
import us.dikarya.podplayer.ui.browse.BrowseTestEnv
import us.dikarya.podplayer.ui.browse.LocalSnackbars
import us.dikarya.podplayer.ui.player.SkipUndoBar
import us.dikarya.podplayer.ui.show.ShowScreen
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import us.dikarya.podplayer.ui.show.TAG_SHOW_SETTINGS
import us.dikarya.podplayer.ui.show.ShowViewModel
import us.dikarya.podplayer.ui.theme.DarkTokens
import us.dikarya.podplayer.ui.theme.PodplayerTheme

/** M2-S3: "Skipped intro · Undo" while the session offers it, and the show page's intro and outro settings. */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class)
class SkipUiTest {
    private val compose = createComposeRule()
    private val tmp = TemporaryFolder()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(tmp).around(CloseAfter { env.close() }).around(HostActivity()).around(compose)

    private val env by lazy { BrowseTestEnv(tmp.root) }
    private val context get() = ApplicationProvider.getApplicationContext<Application>()

    private fun shown(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun theUndoBarShowsWhileTheSessionOffersItAndUndoNamesTheOffer() {
        val snackbars = SnackbarHostState()
        compose.setContent {
            PodplayerTheme(DarkTokens) {
                CompositionLocalProvider(LocalSnackbars provides snackbars) {
                    Box {
                        SkipUndoBar(env.playback)
                        SnackbarHost(snackbars)
                    }
                }
            }
        }
        val intro = context.getString(R.string.skipped_intro)
        val outro = context.getString(R.string.skipped_outro)
        val undo = context.getString(R.string.undo)
        env.playback.skipOffer.value = SkipOffer(SkipKind.Intro, 4, serial = 7)
        compose.waitInRealTime { shown(intro) && shown(undo) }
        // The session's offer ends (its 10 s passed): the bar goes with it.
        env.playback.skipOffer.value = null
        compose.waitInRealTime { !shown(intro) }
        env.playback.skipOffer.value = SkipOffer(SkipKind.Outro, 4, serial = 8)
        compose.waitInRealTime { shown(outro) }
        compose.onNodeWithText(undo).performClick()
        compose.waitInRealTime { env.playback.commands.contains("undo skip 8") }
        compose.waitInRealTime { !shown(outro) }
        assertEquals(listOf("undo skip 8"), env.playback.commands)
    }

    /** Codex review, PR #47: the shell's snackbar is under the open sheet, so a failed save has to say so in the sheet. */
    @Test
    fun aFailedSettingSaysSoInTheOpenSheetAndOnThePageOnceItCloses() {
        val feed = env.show("Alpha", episodes = 1)
        val vm = ShowViewModel(env.deps, feed)
        val shell = SnackbarHostState()
        compose.setContent {
            PodplayerTheme(DarkTokens) {
                CompositionLocalProvider(LocalSnackbars provides shell) { ShowScreen(vm, onOpenEpisode = {}, onGone = {}) }
            }
        }
        compose.waitInRealTime { compose.onAllNodesWithTag(TAG_SHOW_SETTINGS).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(TAG_SHOW_SETTINGS).performClick()
        val label = context.getString(R.string.show_skip_intro, context.getString(R.string.skip_off))
        compose.waitInRealTime { shown(label) }
        env.beforeRepositories = { throw SQLiteFullException("disk full") }
        compose.onNodeWithText(label).performClick()
        compose.onNodeWithText(context.getString(R.string.skip_seconds, 30)).performClick()
        val failed = context.getString(R.string.write_failed)
        // The shell isn't here, so what shows is in the sheet.
        compose.waitInRealTime { shown(failed) }

        // The sheet's handle; the snackbar has a Dismiss action too, and is a live region.
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss) and SemanticsMatcher.keyNotDefined(SemanticsProperties.LiveRegion))
            .performSemanticsAction(SemanticsActions.Dismiss)
        compose.waitInRealTime { !shown(label) }
        shell.currentSnackbarData?.dismiss()
        compose.waitInRealTime { shell.currentSnackbarData == null }
        vm.setIntroSkip(30)
        compose.waitInRealTime { shell.currentSnackbarData?.visuals?.message == failed }
    }

    /** CodeRabbit review, PR #47: opening the sheet hid Undo and the other messages, and dropped a failure waiting behind one. */
    @Test
    fun messagesFromBeforeTheSettingsOpenedGoOnInTheSheet() {
        val feed = env.show("Alpha", episodes = 1)
        val vm = ShowViewModel(env.deps, feed)
        val shell = SnackbarHostState()
        compose.setContent {
            PodplayerTheme(DarkTokens) {
                CompositionLocalProvider(LocalSnackbars provides shell) { ShowScreen(vm, onOpenEpisode = {}, onGone = {}) }
            }
        }
        val star = context.getString(R.string.action_star_episode, "Alpha 1")
        compose.waitInRealTime { compose.onAllNodesWithContentDescription(star).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription(star).performClick()
        val starred = context.getString(R.string.starred_done)
        compose.waitInRealTime { shell.currentSnackbarData?.visuals?.message == starred }
        var failures = 0
        env.beforeRepositories = { failures++; throw SQLiteFullException("disk full") }
        vm.setIntroSkip(30)
        compose.waitInRealTime { failures > 0 }

        compose.onNodeWithTag(TAG_SHOW_SETTINGS).performClick()
        compose.waitInRealTime { shown(starred) && shown(context.getString(R.string.undo)) }
        shell.currentSnackbarData?.dismiss()
        compose.waitInRealTime { shown(context.getString(R.string.write_failed)) }
    }

    @Test
    fun theShowPageSetsTheIntroAndOutroSkips() {
        val feed = env.show("Alpha", episodes = 1)
        val vm = ShowViewModel(env.deps, feed)
        compose.setContent {
            PodplayerTheme(DarkTokens) { ShowScreen(vm, onOpenEpisode = {}, onGone = {}) }
        }
        compose.waitInRealTime { compose.onAllNodesWithTag(TAG_SHOW_SETTINGS).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(TAG_SHOW_SETTINGS).performClick()
        val off = context.getString(R.string.skip_off)
        val introOff = context.getString(R.string.show_skip_intro, off)
        compose.waitInRealTime { shown(introOff) }
        compose.onNodeWithText(introOff).performClick()
        compose.onNodeWithText(context.getString(R.string.skip_seconds, 30)).performClick()
        compose.waitInRealTime { runBlocking { env.repos.feedSettings.skipsNow(feed) } == ShowSkips(introSeconds = 30) }
        compose.waitInRealTime { shown(context.getString(R.string.show_skip_intro, context.getString(R.string.skip_seconds, 30))) }

        compose.onNodeWithText(context.getString(R.string.show_skip_outro, off)).performClick()
        compose.onNodeWithText(context.getString(R.string.skip_minutes_seconds, 1, 30)).performClick()
        compose.waitInRealTime { runBlocking { env.repos.feedSettings.skipsNow(feed) } == ShowSkips(30, 90) }
    }
}
