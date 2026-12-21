/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.ui.player

import android.app.Application
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import us.dikarya.podplayer.core.data.repo.AddSoundResult
import us.dikarya.podplayer.core.data.repo.SoundScanOutcome
import us.dikarya.podplayer.core.model.AdSkipMode
import us.dikarya.podplayer.core.model.BreakCategory
import us.dikarya.podplayer.core.model.BreakOffer
import us.dikarya.podplayer.core.model.Chapter
import us.dikarya.podplayer.core.model.ChapterSource
import us.dikarya.podplayer.core.model.DownloadState
import us.dikarya.podplayer.core.model.MediaFile
import us.dikarya.podplayer.core.model.NewSoundTemplate
import us.dikarya.podplayer.core.model.SoundBreakRule
import us.dikarya.podplayer.core.model.SoundMatch
import us.dikarya.podplayer.core.model.SoundRuleKind
import us.dikarya.podplayer.playback.AdBreakNotice
import us.dikarya.podplayer.playback.SleepUi
import us.dikarya.podplayer.ui.browse.BrowseTestEnv
import us.dikarya.podplayer.ui.browse.awaitState
import us.dikarya.podplayer.ui.browse.eventually

/** SPEC §12 player: everything from the session; every control is a command to it. */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class)
class PlayerViewModelTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val env by lazy { BrowseTestEnv(tmp.root) }

    /**
     * The view models made here, cleared before the library closes: one still sharing its state (for 5 s after the last
     * watcher) would otherwise read the closed database, and the next Compose test would fail on that (a CI flake).
     */
    private val viewModels = ViewModelStore()
    private var made = 0

    private fun <T : ViewModel> held(vm: T): T {
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <V : ViewModel> create(modelClass: Class<V>): V = vm as V
        }
        return ViewModelProvider(viewModels, factory)["vm${made++}", vm.javaClass]
    }

    @After
    fun tearDown() {
        viewModels.clear()
        env.close()
    }

    private fun playing(): Pair<Long, PlayerViewModel> {
        val feed = env.show("Alpha", episodes = 2)
        val episode = env.episodeIds(feed).first()
        val vm = held(PlayerViewModel(env.deps))
        env.playback.playEpisode(episode)
        awaitState(vm.state) { it.episodeId == episode && it.item != null }
        return episode to vm
    }

    /** M2-S1: the chapter list, the current chapter and the seek-bar marks come from the library and the position. */
    @Test
    fun chaptersAreListedMarkedAndFollowThePosition() = runBlocking {
        val (episode, vm) = playing()
        env.playback.state.value = env.playback.state.value.copy(positionMs = 70_000, durationMs = 1_000_000)
        env.repos.chapters.saveChapters(
            episode,
            ChapterSource.Feed,
            listOf(
                Chapter(0, title = "Intro"),
                Chapter(60_000, title = "News"),
                Chapter(90_000, toc = false),
                Chapter(500_000, title = "Interview"),
                Chapter(2_000_000, title = "Past the end"),
            ),
            url = "https://show.example.com/c.json",
        )
        val state = awaitState(vm.state) { it.chapters.isNotEmpty() }
        assertEquals(listOf("Intro", "News", "Interview"), state.chapters.map { it.title })
        assertEquals("News", state.currentChapter?.title)
        assertEquals(listOf(60_000L, 90_000L, 500_000L), state.chapterMarks)

        // Inside a chapter that is only a mark (untitled, toc false): still the listed one before it.
        env.playback.state.value = env.playback.state.value.copy(positionMs = 95_000)
        assertEquals("News", awaitState(vm.state) { it.positionMs == 95_000L }.currentChapter?.title)

        env.playback.state.value = env.playback.state.value.copy(positionMs = 600_000)
        assertEquals("Interview", awaitState(vm.state) { it.positionMs == 600_000L }.currentChapter?.title)

        vm.nextChapter()
        vm.previousChapter()
        vm.jumpToChapter(state.episodeId!!, state.chapters[1])
        assertEquals(
            listOf("next chapter $episode", "previous chapter $episode", "chapter $episode at 60000"),
            env.playback.commands.takeLast(3),
        )
    }

    /**
     * CodeRabbit review, PR #31: a tap in the Chapters sheet names the episode whose rows were shown, so if playback
     * moved on before the sheet redrew, the old chapter's time can't land on the new episode.
     */
    @Test
    fun aChapterTapNamesTheEpisodeItsRowsCameFrom() = runBlocking {
        val feed = env.show("Beta", episodes = 2)
        val (first, second) = env.episodeIds(feed)
        val vm = held(PlayerViewModel(env.deps))
        env.playback.playEpisode(first)
        env.repos.chapters.saveChapters(
            first,
            ChapterSource.Feed,
            listOf(Chapter(0, title = "Intro"), Chapter(60_000, title = "News")),
            url = "https://show.example.com/c.json",
        )
        val shown = awaitState(vm.state) { it.episodeId == first && it.chapters.size == 2 }
        env.playback.playEpisode(second)
        awaitState(vm.state) { it.episodeId == second }
        vm.jumpToChapter(shown.episodeId!!, shown.chapters[1])
        assertEquals("chapter $first at 60000", env.playback.commands.last())
    }

    /**
     * M2-S5: the seek bar bands the breaks the session would skip (the same rule over the same chapters, length and
     * settings), none while ad skipping is off; Skip ad names the break the session offers for this episode.
     */
    @Test
    fun adBreaksAreBandedAndSkipAdNamesTheSessionsBreak() = runBlocking {
        val (episode, vm) = playing()
        env.playback.state.value = env.playback.state.value.copy(positionMs = 310_000, durationMs = 1_200_000)
        env.repos.chapters.saveChapters(
            episode,
            ChapterSource.Feed,
            listOf(Chapter(0, title = "Show"), Chapter(300_000, title = "Sponsor"), Chapter(392_000, title = "Show"), Chapter(1_500_000, title = "Ad")),
            url = "https://show.example.com/c.json",
        )
        val withChapters = awaitState(vm.state) { it.chapters.isNotEmpty() }
        assertTrue("ad skipping is off by default: no bands", withChapters.adBands.isEmpty())
        env.deps.settings.setAdSkipDefaultMode(AdSkipMode.SkipButton)
        val banded = awaitState(vm.state) { it.adBands.isNotEmpty() }
        // The last break runs to the end of the episode by the rules' length: the library's 30 min, longer than the session's.
        assertEquals(listOf(300_000L to 392_000L, 1_500_000L to 1_800_000L), banded.adBands.map { it.startMs to it.endMs })
        env.repos.feedSettings.setAdSkipMode(banded.item!!.episode.feedId, AdSkipMode.Off)
        awaitState(vm.state) { it.adBands.isEmpty() }

        val notice = AdBreakNotice(episode, 300_000, 392_000, BreakCategory.PaidAd)
        env.playback.adBreak.value = notice
        val offered = awaitState(vm.state) { it.adBreak != null }
        assertEquals(notice, offered.adBreak)
        vm.skipAd(offered.adBreak!!)
        vm.setScrubbing(true)
        vm.setScrubbing(false)
        assertEquals(listOf("skip ad $episode at 300000", "scrubbing true", "scrubbing false"), env.playback.commands.takeLast(3))
        // Another episode's break (playback moved on) is no button here.
        env.playback.adBreak.value = notice.copy(episodeId = episode + 1_000)
        awaitState(vm.state) { it.adBreak == null }
        Unit
    }

    @Test
    fun withoutChaptersThereIsNothingToShow() {
        val (_, vm) = playing()
        val state = vm.state.value
        assertTrue(state.chapters.isEmpty())
        assertNull(state.currentChapter)
        assertTrue(state.chapterMarks.isEmpty())
    }

    @Test
    fun withNothingLoadedThePlayerSaysSo() {
        env.show("Alpha")
        val vm = held(PlayerViewModel(env.deps))
        val state = awaitState(vm.state) { !it.loading }
        assertNull(state.episodeId)
    }

    /**
     * UI2-9: playback state comes from the session, so a closed library (damaged, or closed for a restore) doesn't
     * turn a playing episode into "Nothing is playing"; only the library's extras are missing.
     */
    @Test
    fun theSessionIsStillShownWhileTheLibraryIsClosed() {
        val (episode, vm) = playing()
        env.libraryOpen.value = false
        val closed = awaitState(vm.state, timeoutMs = 2_000) { it.item == null }
        assertEquals(episode, closed.episodeId)
        assertEquals("Episode $episode", closed.title)
        assertTrue(closed.playing)
        assertFalse(closed.loading)
    }

    /**
     * CodeRabbit review, PR #31: the screen took the player's length over the library's, while the engine's chapter
     * commands use the longer of the two. A stream the player thinks is 20 minutes long, of an episode the feed says
     * is 30, hid a chapter at 25 minutes that Next still went to. The screen now uses the engine's length.
     */
    @Test
    fun theScreenUsesTheSameLengthAsTheEngine() = runBlocking {
        val (episode, vm) = playing()
        env.playback.state.value = env.playback.state.value.copy(positionMs = 600_000, durationMs = 1_200_000)
        env.repos.chapters.saveChapters(
            episode,
            ChapterSource.Feed,
            listOf(Chapter(0, title = "Intro"), Chapter(1_500_000, title = "Late")),
            url = "https://show.example.com/c.json",
        )
        val state = awaitState(vm.state) { it.chapters.isNotEmpty() }
        assertEquals(listOf("Intro", "Late"), state.chapters.map { it.title })
        assertEquals(listOf(1_500_000L), state.chapterMarks)
        assertEquals("the feed's 30 minutes, longer than the player's 20", 1_800_000L, state.durationMs)
        // A player that knows a longer length than the library wins in turn.
        env.playback.state.value = env.playback.state.value.copy(durationMs = 2_400_000)
        assertEquals(2_400_000L, awaitState(vm.state) { it.durationMs == 2_400_000L }.durationMs)
    }

    @Test
    fun theScreenShowsTheSessionsEpisodePositionAndLength() {
        val (episode, vm) = playing()
        env.playback.state.value = env.playback.state.value.copy(positionMs = 600_000, durationMs = 1_800_000, showTitle = "Alpha")
        val state = awaitState(vm.state) { it.positionMs == 600_000L }
        assertEquals(episode, state.episodeId)
        assertEquals("Episode $episode", state.title)
        assertEquals("Alpha", state.showTitle)
        assertEquals(1_800_000L, state.durationMs)
        assertEquals(1_200_000L, state.remainingMs)
        assertTrue(state.playing)
    }

    @Test
    fun theSeekBarShowsWhatTheSessionHasBufferedOrAllOfADownload() = runBlocking {
        val (episode, vm) = playing()
        env.playback.state.value = env.playback.state.value.copy(positionMs = 300_000, bufferedPositionMs = 900_000, durationMs = 1_800_000)
        val streaming = awaitState(vm.state) { it.bufferedMs == 900_000L }
        assertEquals(0.5f, streaming.availableFraction!!, 0.0001f)

        env.repos.media.upsert(MediaFile(episode, "media/$episode.mp3", DownloadState.Complete, 1_000, 1_000, null, 1L))
        val downloaded = awaitState(vm.state) { it.item?.downloaded == true }
        assertEquals(1f, downloaded.availableFraction!!, 0.0001f)
    }

    @Test
    fun whileTheSessionDoesNotKnowTheLengthTheFeedsIsUsed() {
        val (_, vm) = playing()
        env.playback.state.value = env.playback.state.value.copy(durationMs = null)
        val state = awaitState(vm.state) { it.durationMs != null }
        assertEquals("the feed says 30 minutes", 1_800_000L, state.durationMs)
    }

    /**
     * UI2-4: after an error the player keeps playWhenReady but has stopped. Every view shows Play (not Pause over a
     * frozen position), and Play asks the session to try again.
     */
    @Test
    fun anEpisodeThatStoppedOnAnErrorShowsPlay() {
        val (episode, vm) = playing()
        val mini = held(MiniPlayerViewModel(env.deps))
        awaitState(mini.state) { it?.playing == true }
        env.playback.state.value = env.playback.state.value.copy(failed = true, isPlaying = false)
        val state = awaitState(vm.state) { it.failed }
        assertFalse(state.playing)
        assertEquals(false, state.item?.playing)
        assertEquals(false, awaitState(mini.state) { it?.playing == false }?.playing)
        env.playback.commands.clear()
        vm.togglePlay()
        mini.togglePlay()
        assertEquals("Play tries again, never Pause", listOf("resume", "resume"), env.playback.commands)
        assertEquals(episode, state.episodeId)
    }

    /** UI2-8: when the session can't seek in this stream, the seek bar says so and sends nothing to be dropped. */
    @Test
    fun aStreamThatCantSeekGetsNoSeeks() {
        val (_, vm) = playing()
        env.playback.state.value = env.playback.state.value.copy(durationMs = 1_800_000, seekable = false)
        awaitState(vm.state) { !it.seekable && it.durationMs == 1_800_000L }
        env.playback.commands.clear()
        vm.seekTo(42_000)
        assertEquals(emptyList<String>(), env.playback.commands)
    }

    @Test
    fun controlsAreCommandsToTheSession() {
        val (_, vm) = playing()
        env.playback.state.value = env.playback.state.value.copy(durationMs = 1_800_000)
        awaitState(vm.state) { it.durationMs == 1_800_000L }
        env.playback.commands.clear()
        vm.togglePlay()
        vm.skipBack()
        vm.skipForward()
        vm.seekTo(-5)
        vm.seekTo(9_999_999)
        vm.seekTo(42_000)
        assertEquals(listOf("pause", "back", "forward", "seek 0", "seek 1800000", "seek 42000"), env.playback.commands)
        awaitState(vm.state) { !it.playing }
        vm.togglePlay()
        assertEquals("resume", env.playback.commands.last())
    }

    @Test
    fun speedGoesToTheSessionForEveryShowOrForThisOne() = runBlocking {
        val (episode, vm) = playing()
        val feedId = env.repos.episodes.get(episode)!!.feedId
        vm.setSpeed(1.5f, forShow = false)
        vm.setSpeed(2.0f, forShow = true)
        vm.useDefaultSpeedForShow()
        // A show's speed names the show shown, so it can't land on the next show if playback moves on first.
        assertEquals(
            listOf("speed 1.5 forShow=false", "speed 2.0 forShow=true feed=$feedId", "speed null forShow=true feed=$feedId"),
            env.playback.commands.takeLast(3),
        )

        // The show's own speed, as stored (the session stores it in the real app).
        env.repos.feedSettings.setSpeed(feedId, 1.75f)
        env.data.settings.setPlaybackSpeed(1.2f)
        val state = awaitState(vm.state) { it.showSpeed == 1.75f && it.globalSpeed == 1.2f }
        assertEquals(1.75f, state.showSpeed)
    }

    /**
     * CodeRabbit review, PR #9: while the next episode's library row isn't read yet, no show is known, and a show
     * speed without one would land on whichever show is loaded when the session runs it.
     */
    @Test
    fun aShowSpeedIsNotSentWhileTheShowIsUnknown() {
        val (_, vm) = playing()
        env.playback.state.value = env.playback.state.value.copy(episodeId = 9_999)
        awaitState(vm.state) { it.episodeId == 9_999L && it.item == null }
        env.playback.commands.clear()
        vm.setSpeed(2.0f, forShow = true)
        vm.useDefaultSpeedForShow()
        vm.setSpeed(1.5f, forShow = false)
        assertEquals("only the default for every show", listOf("speed 1.5 forShow=false"), env.playback.commands)
    }

    @Test
    fun theSleepTimerIsSetAndShownFromTheSession() {
        val (_, vm) = playing()
        vm.sleepAfter(30)
        assertEquals(SleepUi.Minutes(1_800_000), awaitState(vm.state) { it.sleep is SleepUi.Minutes }.sleep)
        vm.sleepAtEndOfEpisode()
        awaitState(vm.state) { it.sleep == SleepUi.EndOfEpisode }
        vm.cancelSleep()
        awaitState(vm.state) { it.sleep == SleepUi.Off }
        assertEquals(listOf("sleep 30", "sleep end", "sleep off"), env.playback.commands.takeLast(3))
    }

    @Test
    fun queueAndDownloadWorkFromThePlayer() = runBlocking {
        val (episode, vm) = playing()
        val before = vm.state.value.item!!
        assertFalse(before.queued)
        vm.actions.toggleQueue(before)
        awaitState(vm.state) { it.item?.queued == true }
        assertEquals(listOf(episode), env.repos.queue.entries().first().map { it.episodeId })
        vm.actions.download(episode)
        eventually { "download $episode" in env.downloads.calls }
    }

    /**
     * M2-S7: the seek bar bands sound breaks too (from the download's matches and the show's rules, by the same plan as
     * the session's); an unpaired sound's "Skip to next chime" is a guess, so it gets no band.
     */
    @Test
    fun soundBreaksAreBandedButNextChimeOffersAreNot() = runBlocking {
        val (episode, vm) = playing()
        env.playback.state.value = env.playback.state.value.copy(positionMs = 10_000, durationMs = 1_800_000, playingDownloadOf = episode)
        storeBellAndGong(episode)
        val banded = awaitState(vm.state) { it.adBands.isNotEmpty() }
        assertEquals(listOf(300_000L to 391_500L), banded.adBands.map { it.startMs to it.endMs })
        assertEquals(listOf(BreakOffer.Skip), banded.adBands.map { it.offer })
    }

    /**
     * Codex review of PR #37: sound breaks were found in the download, and the session plans them only while that file
     * plays. While the stream plays (a download that finished mid-stream, or a file error's fallback), the seek bar
     * draws no sound band either: its ads can sit elsewhere. Chapter breaks are banded whatever plays.
     */
    @Test
    fun soundBreaksAreBandedOnlyWhileTheSessionPlaysTheDownload() = runBlocking {
        val (episode, vm) = playing()
        env.repos.chapters.saveChapters(
            episode,
            ChapterSource.Feed,
            listOf(Chapter(0, title = "Show"), Chapter(1_200_000, title = "Sponsor"), Chapter(1_290_000, title = "Show")),
            url = "https://show.example.com/c.json",
        )
        storeBellAndGong(episode)
        val chapterOnly = listOf(1_200_000L to 1_290_000L)
        val both = listOf(300_000L to 391_500L, 1_200_000L to 1_290_000L)
        fun bandsWhile(playingDownloadOf: Long?, positionMs: Long): List<Pair<Long, Long>> {
            env.playback.state.value = env.playback.state.value.copy(positionMs = positionMs, durationMs = 1_800_000, playingDownloadOf = playingDownloadOf)
            return awaitState(vm.state) { it.positionMs == positionMs }.adBands.map { it.startMs to it.endMs }
        }

        // The download plays: its sound break is banded with the chapter break (and the library has read both).
        env.playback.state.value = env.playback.state.value.copy(positionMs = 10_000, durationMs = 1_800_000, playingDownloadOf = episode)
        assertEquals(both, awaitState(vm.state) { it.adBands.size == 2 }.adBands.map { it.startMs to it.endMs })

        // A file error falls back to the stream (or the download finished while the stream played): chapter band only.
        assertEquals("the stream plays", chapterOnly, bandsWhile(playingDownloadOf = null, positionMs = 20_000))

        // The session switches to the file: the sound break is banded again.
        assertEquals(both, bandsWhile(playingDownloadOf = episode, positionMs = 30_000))

        // Another episode's file (the session moved on before this screen did) doesn't count for this one.
        assertEquals(chapterOnly, bandsWhile(playingDownloadOf = episode + 1_000, positionMs = 40_000))
    }

    /** A finished download of [episode] with Bell (start and end: one break at 300 s) and Gong (no rule) matched in it. */
    private suspend fun storeBellAndGong(episode: Long) {
        val feed = env.repos.episodes.get(episode)!!.feedId
        env.repos.media.upsert(MediaFile(episode, "media/$episode/a.mp3", DownloadState.Downloading, 0, null, null, null))
        env.repos.media.markComplete(episode, 1_000, 1_800_000, "audio/mpeg", 10)
        val pcm = FloatArray(24_000) { (it % 30) / 30f }
        val bell = (env.repos.soundTemplates.add(NewSoundTemplate(feed, BreakCategory.PaidAd, "Bell", pcm, null, null)) as AddSoundResult.Added).id
        val gong = (env.repos.soundTemplates.add(NewSoundTemplate(feed, BreakCategory.PaidAd, "Gong", pcm, null, null)) as AddSoundResult.Added).id
        env.repos.soundTemplates.setRule(bell, SoundBreakRule(SoundRuleKind.StartAndEnd))
        val job = env.repos.soundTemplates.pendingScans().single()
        env.repos.soundTemplates.storeScan(
            job,
            listOf(
                SoundScanOutcome(bell, listOf(SoundMatch(episode, bell, 300_000, 301_500, 0.9f), SoundMatch(episode, bell, 390_000, 391_500, 0.9f)), 1_800_000, 1, null),
                SoundScanOutcome(gong, listOf(SoundMatch(episode, gong, 900_000, 901_500, 0.9f), SoundMatch(episode, gong, 1_000_000, 1_001_500, 0.9f)), 1_800_000, 1, null),
            ),
        )
        env.deps.settings.setAdSkipDefaultMode(AdSkipMode.AutoSkip)
    }
}
