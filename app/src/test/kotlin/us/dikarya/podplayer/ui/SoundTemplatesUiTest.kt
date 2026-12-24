/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.ui

import android.app.Application
import androidx.compose.runtime.remember
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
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
import us.dikarya.podplayer.core.data.repo.AddSoundResult
import us.dikarya.podplayer.core.data.repo.KeepAsideResult
import us.dikarya.podplayer.core.model.BreakCategory
import us.dikarya.podplayer.core.model.CapturedSound
import us.dikarya.podplayer.core.model.NewSoundTemplate
import us.dikarya.podplayer.core.model.SoundCaptureResult
import us.dikarya.podplayer.core.model.SoundTemplateRules
import us.dikarya.podplayer.playback.PlaybackUiState
import us.dikarya.podplayer.ui.browse.BrowseTestEnv
import us.dikarya.podplayer.ui.discover.PreviewOutcome
import us.dikarya.podplayer.ui.discover.rss
import us.dikarya.podplayer.ui.discover.success
import us.dikarya.podplayer.ui.player.MarkSoundScreen
import us.dikarya.podplayer.ui.player.MarkSoundViewModel
import us.dikarya.podplayer.ui.player.PlayerScreen
import us.dikarya.podplayer.ui.player.PlayerViewModel
import us.dikarya.podplayer.ui.player.TAG_MARK_SOUND
import us.dikarya.podplayer.ui.player.TAG_MARK_SOUND_SAVE
import us.dikarya.podplayer.ui.player.TAG_MARK_SOUND_WAVEFORM
import us.dikarya.podplayer.ui.show.ShowScreen
import androidx.compose.ui.test.onAllNodesWithTag
import us.dikarya.podplayer.ui.show.TAG_SHOW_SETTINGS
import us.dikarya.podplayer.ui.show.ShowViewModel
import us.dikarya.podplayer.ui.show.TAG_SHOW_AUTO_DOWNLOAD
import us.dikarya.podplayer.ui.theme.DarkTokens
import us.dikarya.podplayer.ui.theme.PodplayerTheme

/** M2-S6: Mark ad sound from the player, saving a trimmed sound, and a show's sounds on its page. */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class)
class SoundTemplatesUiTest {
    private val compose = createComposeRule()
    private val tmp = TemporaryFolder()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(tmp).around(CloseAfter { env.close() }).around(HostActivity()).around(compose)

    private val env by lazy { BrowseTestEnv(tmp.root) }
    private val context get() = ApplicationProvider.getApplicationContext<Application>()

    private fun shown(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    private fun episode(): Pair<Long, Long> {
        val feed = env.show("Alpha", episodes = 1)
        return feed to env.episodeIds(feed).single()
    }

    @Test
    fun thePlayerOpensMarkAdSoundAtThePosition() {
        val (_, id) = episode()
        env.playback.state.value = PlaybackUiState(connected = true, episodeId = id, title = "Alpha 1", showTitle = "Alpha", positionMs = 754_000, durationMs = 1_800_000)
        var opened: Pair<Long, Long>? = null
        compose.setContent {
            PodplayerTheme(DarkTokens) {
                PlayerScreen(remember { PlayerViewModel(env.deps) }, onOpenEpisode = {}, onOpenQueue = {}, onMarkSound = { e, p -> opened = e to p })
            }
        }
        compose.waitInRealTime { compose.onAllNodesWithText(context.getString(R.string.player_mark_sound)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(TAG_MARK_SOUND).performScrollTo().performClick()
        compose.waitInRealTime { opened == id to 754_000L }
    }

    @Test
    fun savingAMarkedSoundStoresItAndGoesBack() {
        val (feed, id) = episode()
        env.capture = { e, _ -> SoundCaptureResult.Captured(CapturedSound(e, feed, 50_000, FloatArray(SoundTemplateRules.msToSamples(10_000)) { 0.1f })) }
        var done = false
        compose.setContent {
            PodplayerTheme(DarkTokens) { MarkSoundScreen(remember { MarkSoundViewModel(env.deps, id, 55_000) }, onDone = { done = true }) }
        }
        // The waveform says where the trim is: the 3 s before the position.
        compose.waitInRealTime { shown(context.getString(R.string.mark_sound_selection, "0:52.0", "0:55.0", "3.0")) }
        compose.onNodeWithContentDescription(context.getString(R.string.mark_sound_waveform, "0:52.0", "0:55.0", "3.0")).assertExists()
        compose.onNodeWithTag(TAG_MARK_SOUND_WAVEFORM).assertExists()
        compose.onNodeWithText(context.getString(R.string.ad_category_promo)).performScrollTo().performClick()
        compose.onNodeWithTag(TAG_MARK_SOUND_SAVE).performScrollTo().performClick()
        compose.waitInRealTime { done }
        val saved = runBlocking { env.repos.soundTemplates.forShow(feed).first().single() }
        assertEquals(BreakCategory.CrossPromo, saved.category)
        assertEquals(3_000L, saved.lengthMs)
        assertEquals(1, env.soundSaves.get())
    }

    @Test
    fun aStreamedEpisodeSaysToDownloadIt() {
        val (_, id) = episode()
        var done = false
        compose.setContent {
            PodplayerTheme(DarkTokens) { MarkSoundScreen(remember { MarkSoundViewModel(env.deps, id, 5_000) }, onDone = { done = true }) }
        }
        compose.waitInRealTime { shown(context.getString(R.string.mark_sound_not_downloaded)) }
        compose.onNodeWithText(context.getString(R.string.mark_sound_back)).performClick()
        compose.waitInRealTime { done }
    }

    @Test
    fun aShowsPageListsItsSoundsWithDelete() {
        val (feed, _) = episode()
        runBlocking {
            env.repos.soundTemplates.add(NewSoundTemplate(feed, BreakCategory.PaidAd, "Bell", FloatArray(24_000), null, null)) as AddSoundResult.Added
            env.repos.soundTemplates.add(NewSoundTemplate(feed, BreakCategory.CreatorAppeal, null, FloatArray(32_000), null, null)) as AddSoundResult.Added
        }
        compose.setContent {
            PodplayerTheme(DarkTokens) { ShowScreen(remember { ShowViewModel(env.deps, feed) }, onOpenEpisode = {}, onGone = {}) }
        }
        compose.waitInRealTime { compose.onAllNodesWithTag(TAG_SHOW_SETTINGS).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(TAG_SHOW_SETTINGS).performClick()
        compose.waitInRealTime { shown("Bell") }
        compose.onNodeWithText(context.getString(R.string.show_sound_details, context.getString(R.string.ad_category_paid), "1.5")).assertExists()
        compose.onNodeWithText(context.getString(R.string.show_sound_unnamed, 2)).assertExists()
        compose.onNodeWithContentDescription(context.getString(R.string.show_sound_delete_description, "Bell")).performScrollTo().performClick()
        compose.waitInRealTime { !shown("Bell") }
        assertEquals(1, runBlocking { env.repos.soundTemplates.forShow(feed).first().size })
    }

    @Test
    fun aShowKeptAsideListsItsSoundsWithDeleteToo() {
        // Codex review (PR 36): an episode of a show kept aside from a preview can be downloaded and marked, but the
        // page listed sounds only when subscribed, so they couldn't be seen or deleted (and the 20 could fill up).
        val url = "https://aside.example.com/feed.xml"
        env.answer = { success(rss("Aside", episodes = 1).toByteArray(), "application/rss+xml") }
        val feed = runBlocking {
            val parsed = env.deps.previewer.preview(url, ownerTyped = false) as PreviewOutcome.Ready
            (env.repos.feeds.keepAside(url, parsed.preview.feed) as KeepAsideResult.Stored).feedId
        }
        runBlocking { env.repos.soundTemplates.add(NewSoundTemplate(feed, BreakCategory.PaidAd, "Bell", FloatArray(24_000), null, null)) as AddSoundResult.Added }
        compose.setContent {
            PodplayerTheme(DarkTokens) { ShowScreen(remember { ShowViewModel(env.deps, feed) }, onOpenEpisode = {}, onGone = {}) }
        }
        compose.waitInRealTime { shown(context.getString(R.string.show_not_subscribed)) }
        compose.waitInRealTime { compose.onAllNodesWithTag(TAG_SHOW_SETTINGS).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(TAG_SHOW_SETTINGS).performClick()
        compose.waitInRealTime { shown("Bell") }
        // Automatic downloads stay for subscribed shows only.
        compose.onNodeWithTag(TAG_SHOW_AUTO_DOWNLOAD).assertDoesNotExist()
        compose.onNodeWithContentDescription(context.getString(R.string.show_sound_delete_description, "Bell")).performScrollTo().performClick()
        compose.waitInRealTime { !shown("Bell") }
        assertEquals(0, runBlocking { env.repos.soundTemplates.forShow(feed).first().size })
    }
}
