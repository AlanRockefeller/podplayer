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
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import us.dikarya.podplayer.R
import us.dikarya.podplayer.core.data.settings.ThemeMode
import us.dikarya.podplayer.core.model.AdSkipMode
import us.dikarya.podplayer.core.model.AdSkipRecord
import us.dikarya.podplayer.core.model.AdSkipSettings
import us.dikarya.podplayer.core.model.AdSkipTrigger
import us.dikarya.podplayer.core.model.BreakCategory
import us.dikarya.podplayer.core.model.BreakSource
import us.dikarya.podplayer.core.model.Chapter
import us.dikarya.podplayer.core.model.ChapterSource
import us.dikarya.podplayer.playback.AdBreakNotice
import us.dikarya.podplayer.playback.SkipKind
import us.dikarya.podplayer.playback.SkipOffer
import us.dikarya.podplayer.ui.browse.LocalSnackbars
import us.dikarya.podplayer.ui.player.MiniPlayerBar
import us.dikarya.podplayer.ui.player.MiniPlayerViewModel
import us.dikarya.podplayer.ui.player.PlayerScreen
import us.dikarya.podplayer.ui.player.PlayerViewModel
import us.dikarya.podplayer.ui.player.SkipUndoBar
import us.dikarya.podplayer.ui.player.TAG_MINI_SKIP_AD
import us.dikarya.podplayer.ui.settings.LogsScreen
import us.dikarya.podplayer.ui.settings.LogsViewModel
import us.dikarya.podplayer.ui.settings.SettingsScreen
import us.dikarya.podplayer.ui.settings.SettingsTestEnv
import us.dikarya.podplayer.ui.settings.SettingsViewModel
import us.dikarya.podplayer.ui.settings.TAG_SETTINGS_LIST
import us.dikarya.podplayer.ui.show.ShowScreen
import us.dikarya.podplayer.ui.show.ShowViewModel
import us.dikarya.podplayer.ui.theme.DarkTokens
import us.dikarya.podplayer.ui.theme.PodplayerTheme

/**
 * M2-S5: ad skipping on our screens: "Skipped 1:32 · Undo", Skip ad on the player and the mini player, the bands'
 * count for TalkBack, a show's mode, the defaults in Settings, and the Skips log.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class)
class AdSkipUiTest {
    private val compose = createComposeRule()
    private val tmp = TemporaryFolder()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(tmp).around(CloseAfter { env.close() }).around(HostActivity()).around(compose)

    private val env by lazy { SettingsTestEnv(tmp.root) }
    private val browse get() = env.browse
    private val context get() = ApplicationProvider.getApplicationContext<Application>()

    private fun shown(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun theUndoBarSaysHowMuchOfTheBreakWasSkipped() {
        val snackbars = SnackbarHostState()
        compose.setContent {
            PodplayerTheme(DarkTokens) {
                CompositionLocalProvider(LocalSnackbars provides snackbars) {
                    Box {
                        SkipUndoBar(browse.playback)
                        SnackbarHost(snackbars)
                    }
                }
            }
        }
        val skipped = context.getString(R.string.skipped_ad, "1:32")
        browse.playback.skipOffer.value = SkipOffer(SkipKind.Ad, 4, serial = 9, skippedMs = 92_000)
        compose.waitInRealTime { shown(skipped) }
        compose.onNodeWithText(context.getString(R.string.undo)).performClick()
        compose.waitInRealTime { browse.playback.commands.contains("undo skip 9") }
        compose.waitInRealTime { !shown(skipped) }
    }

    /** One episode playing at 5:10 of 20:00, with a sponsor chapter from 5:00 to 6:32, in a show set to Skip button. */
    private fun playingInABreak(): Long {
        val feed = browse.show("Alpha", episodes = 1)
        val episode = browse.episodeIds(feed).first()
        runBlocking {
            browse.repos.chapters.saveChapters(
                episode,
                ChapterSource.Feed,
                listOf(Chapter(0, title = "Show"), Chapter(300_000, title = "Sponsor"), Chapter(392_000, title = "Show")),
                url = "https://show.example.com/c.json",
            )
            browse.repos.feedSettings.setAdSkipMode(feed, AdSkipMode.SkipButton)
        }
        browse.playback.playEpisode(episode)
        browse.playback.state.value = browse.playback.state.value.copy(durationMs = 1_200_000, positionMs = 310_000)
        return episode
    }

    @Test
    fun thePlayerShowsSkipAdWhileTheSessionOffersItAndCountsTheBandsForTalkBack() {
        val episode = playingInABreak()
        val vm = PlayerViewModel(browse.deps)
        compose.setContent { PodplayerTheme(DarkTokens) { PlayerScreen(vm, onOpenEpisode = {}, onOpenQueue = {}) } }
        val seek = context.getString(R.string.player_seek_with_breaks, context.resources.getQuantityString(R.plurals.player_ad_breaks, 1, 1))
        compose.waitInRealTime { compose.onAllNodesWithContentDescription(seek).fetchSemanticsNodes().isNotEmpty() }
        val skipAd = context.getString(R.string.player_skip_ad)
        assertEquals(false, shown(skipAd))
        browse.playback.adBreak.value = AdBreakNotice(episode, 300_000, 392_000, BreakCategory.PaidAd)
        compose.waitInRealTime { shown(skipAd) }
        compose.onNodeWithText(skipAd).performScrollTo().performClick()
        compose.waitInRealTime { browse.playback.commands.contains("skip ad $episode at 300000") }
        compose.waitInRealTime { !shown(skipAd) }
    }

    @Test
    fun theMiniPlayerShowsSkipAdToo() {
        val episode = playingInABreak()
        val vm = MiniPlayerViewModel(browse.deps)
        compose.setContent { PodplayerTheme(DarkTokens) { MiniPlayerBar(vm, onOpen = {}) } }
        compose.waitInRealTime { shown("Episode $episode") }
        assertEquals(0, compose.onAllNodesWithTag(TAG_MINI_SKIP_AD).fetchSemanticsNodes().size)
        browse.playback.adBreak.value = AdBreakNotice(episode, 300_000, 392_000, BreakCategory.PaidAd)
        compose.waitInRealTime { compose.onAllNodesWithTag(TAG_MINI_SKIP_AD).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(TAG_MINI_SKIP_AD).performClick()
        compose.waitInRealTime { browse.playback.commands.contains("skip ad $episode at 300000") }
    }

    @Test
    fun theShowPageSetsItsAdSkipModeOrTheDefault() {
        val feed = browse.show("Alpha", episodes = 1)
        val vm = ShowViewModel(browse.deps, feed)
        compose.setContent { PodplayerTheme(DarkTokens) { ShowScreen(vm, onOpenEpisode = {}, onGone = {}) } }
        val off = context.getString(R.string.ad_skip_off)
        val default = context.getString(R.string.ad_skip_default, off)
        val label = context.getString(R.string.show_ad_skip, default)
        compose.waitInRealTime { shown(label) }
        compose.onNodeWithText(label).performClick()
        compose.onNodeWithText(context.getString(R.string.ad_skip_auto)).performClick()
        compose.waitInRealTime { runBlocking { browse.repos.feedSettings.adSkipModeNow(feed) } == AdSkipMode.AutoSkip }
        val auto = context.getString(R.string.show_ad_skip, context.getString(R.string.ad_skip_auto))
        compose.waitInRealTime { shown(auto) }
        compose.onNodeWithText(auto).performClick()
        compose.onNodeWithText(default).performClick()
        compose.waitInRealTime { shown(label) }
        assertEquals(null, runBlocking { browse.repos.feedSettings.adSkipModeNow(feed) })
    }

    @Test
    fun settingsSetTheDefaultModeAndTheKindsOfBreaks() {
        val vm = SettingsViewModel(env.deps)
        compose.setContent {
            PodplayerTheme(DarkTokens) {
                SettingsScreen(vm, ThemeMode.DARK, {}, onOpenLogs = {}, onOpenLicenses = {}, backup = {}, appVersion = "1.0-test")
            }
        }
        val forEvery = context.getString(R.string.settings_ad_skip_default_mode)
        compose.waitInRealTime { compose.onAllNodesWithText(forEvery).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(TAG_SETTINGS_LIST).performScrollToNode(hasText(forEvery))
        compose.onNodeWithText(forEvery).performClick()
        compose.onNodeWithText(context.getString(R.string.ad_skip_button)).performClick()
        compose.waitInRealTime { runBlocking { env.deps.settings.adSkip.first() }.defaultMode == AdSkipMode.SkipButton }
        val appeal = context.getString(R.string.settings_ad_category_appeal)
        compose.onNodeWithTag(TAG_SETTINGS_LIST).performScrollToNode(hasText(appeal))
        compose.onNodeWithText(appeal).performClick()
        val promo = context.getString(R.string.settings_ad_category_promo)
        compose.onNodeWithTag(TAG_SETTINGS_LIST).performScrollToNode(hasText(promo))
        compose.onNodeWithText(promo).performClick()
        compose.waitInRealTime {
            runBlocking { env.deps.settings.adSkip.first() } ==
                AdSkipSettings(AdSkipMode.SkipButton, setOf(BreakCategory.PaidAd, BreakCategory.CreatorAppeal))
        }
    }

    @Test
    fun theSkipsLogListsEverySkipAndItsUndo() {
        val feed = browse.show("Alpha", episodes = 1)
        val episode = browse.episodeIds(feed).first()
        runBlocking {
            val id = browse.repos.logs.addAdSkip(
                AdSkipRecord(episodeId = episode, at = 0, startMs = 300_000, endMs = 392_000, category = BreakCategory.PaidAd, source = BreakSource.Chapter, trigger = AdSkipTrigger.Auto),
            )
            browse.repos.logs.markAdSkipUndone(id)
        }
        val vm = LogsViewModel(env.deps)
        compose.setContent { PodplayerTheme(DarkTokens) { LogsScreen(vm) } }
        compose.onNodeWithText(context.getString(R.string.logs_tab_skips)).performClick()
        val auto = context.getString(R.string.logs_ad_skipped_auto)
        compose.waitInRealTime { shown(auto) }
        compose.onNodeWithText(context.getString(R.string.logs_ad_break, "5:00", "6:32", context.getString(R.string.ad_category_paid))).assertExists()
        assertEquals(1, compose.onAllNodesWithText(context.getString(R.string.logs_ad_undone, ""), substring = true).fetchSemanticsNodes().size)
    }
}
