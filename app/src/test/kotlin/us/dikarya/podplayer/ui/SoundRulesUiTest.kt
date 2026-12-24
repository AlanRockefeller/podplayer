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
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import us.dikarya.podplayer.R
import us.dikarya.podplayer.core.data.repo.AddSoundResult
import us.dikarya.podplayer.core.feed.FeedFormat
import us.dikarya.podplayer.core.feed.Funding
import us.dikarya.podplayer.core.feed.ParsedEnclosure
import us.dikarya.podplayer.core.feed.ParsedEpisode
import us.dikarya.podplayer.core.feed.ParsedFeed
import us.dikarya.podplayer.core.model.AdSkipRecord
import us.dikarya.podplayer.core.model.AdSkipTrigger
import us.dikarya.podplayer.core.model.BreakCategory
import us.dikarya.podplayer.core.model.BreakOffer
import us.dikarya.podplayer.core.model.BreakSource
import us.dikarya.podplayer.core.model.NewSoundTemplate
import us.dikarya.podplayer.core.model.SoundBreakRule
import us.dikarya.podplayer.core.model.SoundRuleKind
import us.dikarya.podplayer.core.model.SoundTemplateRules
import us.dikarya.podplayer.playback.AdBreakNotice
import us.dikarya.podplayer.ui.episode.EpisodeScreen
import us.dikarya.podplayer.ui.episode.EpisodeViewModel
import us.dikarya.podplayer.ui.player.MiniPlayerBar
import us.dikarya.podplayer.ui.player.MiniPlayerViewModel
import us.dikarya.podplayer.ui.player.PlayerScreen
import us.dikarya.podplayer.ui.player.PlayerViewModel
import us.dikarya.podplayer.ui.player.TAG_SKIP_AD
import us.dikarya.podplayer.ui.settings.LogsScreen
import us.dikarya.podplayer.ui.settings.LogsViewModel
import us.dikarya.podplayer.ui.settings.SettingsTestEnv
import us.dikarya.podplayer.ui.show.ShowScreen
import androidx.compose.ui.test.onAllNodesWithTag
import us.dikarya.podplayer.ui.show.TAG_SHOW_SETTINGS
import us.dikarya.podplayer.ui.show.ShowViewModel
import us.dikarya.podplayer.ui.show.TAG_SOUND_RULE
import us.dikarya.podplayer.ui.theme.DarkTokens
import us.dikarya.podplayer.ui.theme.PodplayerTheme

/**
 * M2-S7: a sound's break rule on its show's page, the note when it was switched to the button, "Not an ad" in the
 * Skips log, "Skip to next chime" on the players, and funding links on the episode page.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class)
class SoundRulesUiTest {
    private val compose = createComposeRule()
    private val tmp = TemporaryFolder()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(tmp).around(CloseAfter { env.close() }).around(HostActivity()).around(compose)

    private val env by lazy { SettingsTestEnv(tmp.root) }
    private val browse get() = env.browse
    private val context get() = ApplicationProvider.getApplicationContext<Application>()

    private fun shown(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    private fun sound(feed: Long, name: String): Long = runBlocking {
        (browse.repos.soundTemplates.add(NewSoundTemplate(feed, BreakCategory.PaidAd, name, FloatArray(24_000) { (it % 30) / 30f }, null, null)) as AddSoundResult.Added).id
    }

    private fun rule(id: Long) = runBlocking { browse.repos.soundTemplates.get(id)!!.rule }

    @Test
    fun theShowPageSetsEachSoundsBreakRule() {
        val feed = browse.show("Alpha", episodes = 1)
        val bell = sound(feed, "Bell")
        val gong = sound(feed, "Gong")
        compose.setContent { PodplayerTheme(DarkTokens) { ShowScreen(remember { ShowViewModel(browse.deps, feed) }, onOpenEpisode = {}, onGone = {}) } }
        compose.waitInRealTime { compose.onAllNodesWithTag(TAG_SHOW_SETTINGS).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(TAG_SHOW_SETTINGS).performClick()
        val none = context.getString(R.string.show_sound_rule, context.getString(R.string.sound_rule_none))
        compose.waitInRealTime { compose.onAllNodesWithText(none).fetchSemanticsNodes().size == 2 }

        compose.onNodeWithTag(TAG_SOUND_RULE + bell).performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.sound_rule_start_and_end)).performClick()
        compose.waitInRealTime { rule(bell) == SoundBreakRule(SoundRuleKind.StartAndEnd) }
        compose.waitInRealTime { shown(context.getString(R.string.show_sound_rule, context.getString(R.string.sound_rule_start_and_end))) }

        compose.onNodeWithTag(TAG_SOUND_RULE + bell).performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.sound_rule_until_sound, "Gong")).performClick()
        compose.waitInRealTime { rule(bell) == SoundBreakRule(SoundRuleKind.UntilSound, endTemplateId = gong) }

        compose.onNodeWithTag(TAG_SOUND_RULE + bell).performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.sound_rule_until_next_pick)).performClick()
        compose.onNodeWithText(context.getString(R.string.sound_rule_minutes, 5)).performClick()
        compose.waitInRealTime { rule(bell) == SoundBreakRule(SoundRuleKind.UntilNextOrMinutes, minutes = 5) }
        compose.waitInRealTime { shown(context.getString(R.string.show_sound_rule, context.getString(R.string.sound_rule_until_next, 5))) }

        compose.onNodeWithTag(TAG_SOUND_RULE + bell).performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.sound_rule_none)).performClick()
        compose.waitInRealTime { rule(bell) == SoundBreakRule() }
    }

    @Test
    fun aSoundSwitchedToTheButtonSaysWhyAndCanSkipByItselfAgain() {
        val feed = browse.show("Alpha", episodes = 1)
        val episode = browse.episodeIds(feed).single()
        val bell = sound(feed, "Bell")
        runBlocking {
            repeat(3) {
                val skip = browse.repos.logs.addAdSkip(
                    AdSkipRecord(episodeId = episode, at = 0, startMs = 0, endMs = 60_000, category = BreakCategory.PaidAd, source = BreakSource.SoundTemplate, trigger = AdSkipTrigger.Auto, templateId = bell),
                )
                browse.repos.soundTemplates.correctSkip(skip)
            }
        }
        compose.setContent { PodplayerTheme(DarkTokens) { ShowScreen(remember { ShowViewModel(browse.deps, feed) }, onOpenEpisode = {}, onGone = {}) } }
        val note = context.resources.getQuantityString(R.plurals.show_sound_switched, 3, 3)
        // Undo and "Not an ad" both count (PR #37 review).
        assertEquals("Corrected 3 times, so its breaks now wait for Skip ad.", note)
        compose.waitInRealTime { compose.onAllNodesWithTag(TAG_SHOW_SETTINGS).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(TAG_SHOW_SETTINGS).performClick()
        compose.waitInRealTime { shown(note) }
        compose.onNodeWithText(context.getString(R.string.show_sound_skip_again)).performScrollTo().performClick()
        compose.waitInRealTime { runBlocking { browse.repos.soundTemplates.get(bell)!!.buttonOnlySince } == null }
        compose.waitInRealTime { !shown(note) }
    }

    @Test
    fun theSkipsLogMarksASoundSkipNotAnAd() {
        val feed = browse.show("Alpha", episodes = 1)
        val episode = browse.episodeIds(feed).single()
        val bell = sound(feed, "Bell")
        runBlocking {
            browse.repos.logs.addAdSkip(
                AdSkipRecord(episodeId = episode, at = 0, startMs = 0, endMs = 30_000, category = BreakCategory.PaidAd, source = BreakSource.Chapter, trigger = AdSkipTrigger.Auto),
            )
            browse.repos.logs.addAdSkip(
                AdSkipRecord(episodeId = episode, at = 1, startMs = 300_000, endMs = 392_000, category = BreakCategory.PaidAd, source = BreakSource.SoundTemplate, trigger = AdSkipTrigger.Auto, templateId = bell),
            )
        }
        val vm = LogsViewModel(env.deps)
        compose.setContent { PodplayerTheme(DarkTokens) { LogsScreen(vm) } }
        compose.onNodeWithText(context.getString(R.string.logs_tab_skips)).performClick()
        val fromBell = context.getString(R.string.logs_ad_break_sound, "5:00", "6:32", context.getString(R.string.ad_category_paid), "Bell")
        compose.waitInRealTime { shown(fromBell) }
        val notAnAd = context.getString(R.string.logs_not_an_ad)
        // Only the sound's skip can be corrected: a chapter skip has no sound to correct.
        assertEquals(1, compose.onAllNodesWithText(notAnAd).fetchSemanticsNodes().size)
        compose.onNodeWithText(notAnAd).performClick()
        compose.waitInRealTime { runBlocking { browse.repos.soundTemplates.get(bell)!!.threshold } == 0.85f }
        compose.waitInRealTime { !shown(notAnAd) }
        compose.waitInRealTime { compose.onAllNodesWithText(context.getString(R.string.logs_ad_corrected, "|").substringBefore("|"), substring = true).fetchSemanticsNodes().size == 1 }
    }

    /** A sound skip of 92 s from [startMs] that covered [sounds]. */
    private fun soundSkip(episode: Long, startMs: Long, vararg sounds: Long) = runBlocking {
        browse.repos.logs.addAdSkip(
            AdSkipRecord(
                episodeId = episode, at = 1, startMs = startMs, endMs = startMs + 92_000, category = BreakCategory.PaidAd, source = BreakSource.SoundTemplate,
                trigger = AdSkipTrigger.Auto, templateId = sounds.first(), templateIds = sounds.toList(),
            ),
        )
    }

    @Test
    fun aSkipOfSeveralSoundsCanBeCorrectedWhileAnyOfThemIsLeft() {
        val feed = browse.show("Alpha", episodes = 1)
        val episode = browse.episodeIds(feed).single()
        val bell = sound(feed, "Bell")
        val gong = sound(feed, "Gong")
        soundSkip(episode, 300_000, bell, gong)
        soundSkip(episode, 900_000, bell)
        runBlocking { browse.repos.soundTemplates.delete(bell) }
        val vm = LogsViewModel(env.deps)
        compose.setContent { PodplayerTheme(DarkTokens) { LogsScreen(vm) } }
        compose.onNodeWithText(context.getString(R.string.logs_tab_skips)).performClick()
        val paid = context.getString(R.string.ad_category_paid)
        // The only sound of the 15:00 skip is gone: it says so and has nothing to correct.
        compose.waitInRealTime { shown(context.getString(R.string.logs_ad_break_sound_gone, "15:00", "16:32", paid)) }
        // The first sound of the 5:00 skip is gone, the second isn't: named, and correctable (PR #37 review).
        assertEquals(true, shown(context.getString(R.string.logs_ad_break_sound, "5:00", "6:32", paid, "Gong")))
        val notAnAd = context.getString(R.string.logs_not_an_ad)
        assertEquals(1, compose.onAllNodesWithText(notAnAd).fetchSemanticsNodes().size)
        compose.onNodeWithText(notAnAd).performClick()
        compose.waitInRealTime { runBlocking { browse.repos.soundTemplates.get(gong)!!.threshold } == 0.85f }
        compose.waitInRealTime { !shown(notAnAd) }
    }

    @Test
    fun aSkipOfSeveralSoundsNamesThemAll() {
        val feed = browse.show("Alpha", episodes = 1)
        val episode = browse.episodeIds(feed).single()
        soundSkip(episode, 300_000, sound(feed, "Bell"), sound(feed, "Gong"))
        val vm = LogsViewModel(env.deps)
        compose.setContent { PodplayerTheme(DarkTokens) { LogsScreen(vm) } }
        compose.onNodeWithText(context.getString(R.string.logs_tab_skips)).performClick()
        compose.waitInRealTime { compose.onAllNodesWithText(context.getString(R.string.logs_not_an_ad)).fetchSemanticsNodes().size == 1 }
        assertEquals(true, compose.onAllNodesWithText("Bell, Gong", substring = true).fetchSemanticsNodes().isNotEmpty())
    }

    @Test
    fun aNotAnAdThatFailsSaysSoAndCanBeTriedAgain() {
        val feed = browse.show("Alpha", episodes = 1)
        val episode = browse.episodeIds(feed).single()
        val bell = sound(feed, "Bell")
        runBlocking {
            browse.repos.logs.addAdSkip(
                AdSkipRecord(episodeId = episode, at = 1, startMs = 300_000, endMs = 392_000, category = BreakCategory.PaidAd, source = BreakSource.SoundTemplate, trigger = AdSkipTrigger.Auto, templateId = bell),
            )
        }
        val failing = AtomicBoolean(true)
        browse.beforeRepositories = { if (failing.get()) throw IOException("storage full") }
        val vm = LogsViewModel(env.deps)
        compose.setContent { PodplayerTheme(DarkTokens) { LogsScreen(vm) } }
        compose.onNodeWithText(context.getString(R.string.logs_tab_skips)).performClick()
        val notAnAd = context.getString(R.string.logs_not_an_ad)
        compose.waitInRealTime { shown(notAnAd) }
        compose.onNodeWithText(notAnAd).performClick()
        // PR #37 review: a plain message, not only a line in the app log; nothing was counted, so the button stays.
        val failed = context.getString(R.string.logs_not_an_ad_failed)
        compose.waitInRealTime { shown(failed) }
        assertEquals(1, compose.onAllNodesWithText(notAnAd).fetchSemanticsNodes().size)
        assertEquals(SoundTemplateRules.DEFAULT_THRESHOLD, runBlocking { browse.repos.soundTemplates.get(bell)!!.threshold })
        failing.set(false)
        compose.onNodeWithText(notAnAd).performClick()
        compose.waitInRealTime { runBlocking { browse.repos.soundTemplates.get(bell)!!.threshold } == 0.85f }
        compose.waitInRealTime { !shown(failed) && !shown(notAnAd) }
    }

    @Test
    fun thePlayersSaySkipToNextChimeForAnUnpairedSound() {
        val feed = browse.show("Alpha", episodes = 1)
        val episode = browse.episodeIds(feed).single()
        browse.playback.playEpisode(episode)
        browse.playback.state.value = browse.playback.state.value.copy(durationMs = 1_200_000, positionMs = 310_000)
        browse.playback.adBreak.value = AdBreakNotice(episode, 300_000, 420_000, BreakCategory.PaidAd, BreakOffer.NextChime)
        val player = PlayerViewModel(browse.deps)
        val mini = MiniPlayerViewModel(browse.deps)
        compose.setContent {
            PodplayerTheme(DarkTokens) {
                androidx.compose.foundation.layout.Column {
                    MiniPlayerBar(mini, onOpen = {})
                    PlayerScreen(player, onOpenEpisode = {}, onOpenQueue = {})
                }
            }
        }
        val label = context.getString(R.string.player_skip_next_chime)
        compose.waitInRealTime { compose.onAllNodesWithText(label).fetchSemanticsNodes().size == 2 }
        assertEquals(false, shown(context.getString(R.string.player_skip_ad)))
        compose.onNodeWithTag(TAG_SKIP_AD).performScrollTo().performClick()
        compose.waitInRealTime { browse.playback.commands.contains("skip ad $episode at 300000") }
    }

    @Test
    fun theEpisodePageListsTheShowsFundingLinksAndAsksBeforeOpeningOne() {
        val feed = browse.show("Alpha", episodes = 1)
        val episode = browse.episodeIds(feed).single()
        runBlocking {
            browse.repos.feeds.applyRefresh(
                feed,
                ParsedFeed(
                    FeedFormat.Rss,
                    title = "Alpha",
                    funding = listOf(Funding("https://donate.example.org/alpha", "Support Alpha"), Funding("https://members.example.com/", null)),
                    episodes = listOf(
                        ParsedEpisode(
                            guid = "Alpha-1",
                            title = "Alpha 1",
                            publishedAt = 1_790_000_000_000L - 86_400_000L,
                            enclosure = ParsedEnclosure("https://cdn.example.com/${feed}_1.mp3", "audio/mpeg", 1000),
                            durationMs = 1_800_000,
                            notes = "<p>Notes</p>",
                        ),
                    ),
                ),
            )
        }
        compose.setContent { PodplayerTheme(DarkTokens) { EpisodeScreen(remember { EpisodeViewModel(browse.deps, episode) }, onOpenShow = {}) } }
        val heading = context.getString(R.string.episode_funding)
        compose.waitInRealTime { shown(heading) }
        compose.onNodeWithText("members.example.com").assertExists()
        compose.onNodeWithText("Support Alpha").performScrollTo().performClick()
        compose.waitInRealTime { shown(context.getString(R.string.link_open_body, "donate.example.org")) }
        compose.onNodeWithText(context.getString(R.string.cancel)).performClick()
        compose.waitInRealTime { !shown(context.getString(R.string.link_open_body, "donate.example.org")) }
    }

    @Test
    fun anEpisodeOfAShowWithoutFundingShowsNoSupportSection() {
        val feed = browse.show("Alpha", episodes = 1)
        val episode = browse.episodeIds(feed).single()
        compose.setContent { PodplayerTheme(DarkTokens) { EpisodeScreen(remember { EpisodeViewModel(browse.deps, episode) }, onOpenShow = {}) } }
        compose.waitInRealTime { shown("Alpha 1") }
        assertNull(compose.onAllNodesWithText(context.getString(R.string.episode_funding)).fetchSemanticsNodes().firstOrNull())
    }
}
