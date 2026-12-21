/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.playback

import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlin.math.abs
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import us.dikarya.podplayer.core.model.Chapter
import us.dikarya.podplayer.core.model.PositionCause

/**
 * M2-S1: chapter jumps in every player state, the cause they are logged with, and the session's metadata. On a clock
 * only the test moves ([manualClock]): on Media3's auto-advancing clock a playing player ran on past a jump's target
 * before the test read it (CI, PR #35: 13.2 s after a jump to 12 s).
 */
@RunWith(AndroidJUnit4::class)
class ChapterPlaybackTest {
    private enum class State { LoadedNotStarted, Buffering, Playing, Paused, Ended, Error }

    private fun harness() = Harness(clock = manualClock())

    private val chapters = listOf(Chapter(0, title = "Intro"), Chapter(5_000, title = "Main"), Chapter(12_000, title = "Outro"))

    private fun enter(h: Harness, state: State) {
        h.store.add(1, durationMs = 20_000)
        h.store.add(2)
        h.store.setChapters(1, chapters)
        h.store.queue.value = listOf(1, 2)
        when (state) {
            State.LoadedNotStarted -> {
                h.store.current = 1
                h.start()
            }
            State.Buffering -> {
                h.sources.stalled += 1L
                h.start()
                h.engine.playEpisode(1)
                idle()
            }
            State.Playing, State.Paused -> {
                h.start()
                h.engine.playEpisode(1)
                h.advanceUntil { h.player.currentPosition >= 1_000 }
                if (state == State.Paused) h.engine.sessionPlayer.pause()
                idle()
            }
            State.Ended -> {
                h.store.queue.value = listOf(1)
                h.start()
                h.engine.playEpisode(1)
                h.engine.sessionPlayer.seekTo(19_500)
                h.advanceUntil { !h.player.playWhenReady }
                idle()
            }
            State.Error -> {
                h.sources.brokenStreams += 1L
                h.start()
                h.engine.playEpisode(1)
                h.advanceUntil { h.player.playerError != null }
                idle()
            }
        }
    }

    @Test
    fun aChapterJumpWorksInEveryStateAndIsLoggedAsAChapterJump() {
        val failures = mutableListOf<String>()
        for (state in State.entries) {
            val h = harness()
            try {
                enter(h, state)
                h.store.positionLog.clear()
                h.engine.jumpToChapter(1, 12_000)
                idle()
                assertEquals("episode 1 stays loaded", "1", h.player.currentMediaItem?.mediaId)
                assertTrue("position ${h.player.currentPosition}", abs(h.player.currentPosition - 12_000) < 1_000)
                val logged = h.store.positionLog.lastOrNull()
                assertEquals(PositionCause.Chapter, logged?.cause)
                assertEquals(12_000L, logged?.toMs)
            } catch (t: Throwable) {
                failures += "$state: $t"
            } finally {
                runCatching { h.release() }
            }
        }
        assertEquals(failures.joinToString("\n"), 0, failures.size)
    }

    @Test
    fun aJumpForAnEpisodeThatIsntLoadedDoesNothing() {
        val h = harness()
        try {
            enter(h, State.Paused)
            val before = h.player.currentPosition
            h.store.positionLog.clear()
            h.engine.jumpToChapter(2, 12_000)
            h.engine.nextChapter(2)
            h.engine.previousChapter(2)
            idle()
            assertEquals(before, h.player.currentPosition)
            assertTrue(h.store.positionLog.isEmpty())
            assertEquals("1", h.player.currentMediaItem?.mediaId)
        } finally {
            h.release()
        }
    }

    @Test
    fun nextAndPreviousChapter() {
        val h = harness()
        try {
            enter(h, State.LoadedNotStarted)
            h.engine.jumpToChapter(1, 6_000)
            idle()
            h.engine.nextChapter(1)
            idle()
            assertEquals(12_000L, h.player.currentPosition)
            // Just past a chapter's start: the one before it.
            h.engine.previousChapter(1)
            idle()
            assertEquals(5_000L, h.player.currentPosition)
            h.engine.jumpToChapter(1, 9_000)
            idle()
            // Well into a chapter: its own start.
            h.engine.previousChapter(1)
            idle()
            assertEquals(5_000L, h.player.currentPosition)
            h.engine.jumpToChapter(1, 13_000)
            idle()
            h.engine.nextChapter(1)
            idle()
            assertEquals("no chapter after the last", 13_000L, h.player.currentPosition)
            assertTrue(h.store.positionLog.filter { it.cause == PositionCause.Chapter }.size >= 5)
        } finally {
            h.release()
        }
    }

    /** A chapters host that never answers, or a load that fails, doesn't hold back the chapters already stored. */
    @Test
    fun storedChaptersDontWaitForTheLoad() {
        val loads: List<suspend (Long) -> Unit> = listOf({ awaitCancellation() }, { throw IllegalStateException("no") })
        for (load in loads) {
            val h = harness()
            try {
                h.store.chapterLoad = load
                enter(h, State.LoadedNotStarted)
                h.engine.nextChapter(1)
                idle()
                assertEquals(5_000L, h.player.currentPosition)
                // Chapters stored later still arrive.
                h.store.setChapters(1, chapters + Chapter(15_000, title = "Credits"))
                idle()
                h.engine.jumpToChapter(1, 13_000)
                idle()
                h.engine.nextChapter(1)
                idle()
                assertEquals(15_000L, h.player.currentPosition)
            } finally {
                h.release()
            }
        }
    }

    @Test
    fun onlyTheLoadedEpisodeLoadsItsChapters() {
        val h = harness()
        try {
            enter(h, State.Paused)
            assertEquals("the next episode, loaded in the player too, isn't asked for", listOf(1L), h.store.chapterLoads.distinct())
            h.engine.playEpisode(2)
            idle()
            assertEquals(listOf(1L, 2L), h.store.chapterLoads.distinct())
        } finally {
            h.release()
        }
    }

    @Test
    fun theSessionShowsTheCurrentChapterAndTheItemKeepsTheEpisode() {
        val c = ControllerHarness()
        try {
            c.h.store.setChapters(1, chapters)
            c.h.engine.playEpisode(1)
            waitFor(c.h.player).untilPositionAtLeast(5_500)
            c.h.engine.sessionPlayer.pause()
            idle()
            waitUntil { c.controller.mediaMetadata.artist?.toString() == "Main" }
            assertEquals("Main", c.h.engine.sessionPlayer.mediaMetadata.artist?.toString())
            assertEquals("Main", c.controller.mediaMetadata.subtitle?.toString())
            // Our screens read the item: still the episode and its show.
            assertEquals("Episode 1", c.controller.currentMediaItem?.mediaMetadata?.title?.toString())
            assertEquals("Show 1", c.controller.currentMediaItem?.mediaMetadata?.artist?.toString())
            // A jump while paused changes it too.
            c.h.engine.jumpToChapter(1, 12_000)
            idle()
            waitUntil { c.controller.mediaMetadata.artist?.toString() == "Outro" }
            // An episode without chapters: the show's name again.
            c.h.engine.playEpisode(2)
            idle()
            waitUntil { c.controller.currentMediaItem?.mediaId == "2" }
            waitUntil { c.controller.mediaMetadata.artist?.toString() == "Show 1" }
            assertNull(c.h.engine.sessionPlayer.mediaMetadata.subtitle)
        } finally {
            c.release()
        }
    }

    @Test
    fun metadataEventsCarryTheChapter() {
        val h = harness()
        try {
            enter(h, State.LoadedNotStarted)
            val seen = mutableListOf<MediaMetadata>()
            h.engine.sessionPlayer.addListener(object : Player.Listener {
                override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
                    seen += mediaMetadata
                }
            })
            h.engine.jumpToChapter(1, 5_000)
            idle()
            assertEquals("Main", seen.lastOrNull()?.artist?.toString())
            assertEquals("Episode 1", seen.last().title?.toString())
        } finally {
            h.release()
        }
    }

    /**
     * CodeRabbit review, PR #31: Media3 sends every change twice, once on its own callback and once in onEvents. A
     * listener that only reads onEvents heard nothing when the chapter changed while paused.
     */
    @Test
    fun aChapterChangeWhilePausedReachesOnEventsListeners() {
        val h = harness()
        try {
            enter(h, State.Paused)
            val seen = mutableListOf<String?>()
            h.engine.sessionPlayer.addListener(object : Player.Listener {
                override fun onEvents(player: Player, events: Player.Events) {
                    if (events.contains(Player.EVENT_MEDIA_METADATA_CHANGED)) seen += player.mediaMetadata.artist?.toString()
                }
            })
            h.store.setChapters(1, listOf(Chapter(0, title = "Opening")) + chapters.drop(1))
            idle()
            assertEquals(listOf<String?>("Opening"), seen)
        } finally {
            h.release()
        }
    }
}
