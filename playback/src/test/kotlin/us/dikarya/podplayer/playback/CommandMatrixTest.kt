/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.playback

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.test.utils.robolectric.TestPlayerRunHelper.run
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import us.dikarya.podplayer.core.model.AdSkipConfig
import us.dikarya.podplayer.core.model.AdSkipMode
import us.dikarya.podplayer.core.model.Chapter
import us.dikarya.podplayer.core.model.ShowSkips

/**
 * LESSONS "State-dependent actions": every command in every player state. Each pair gets a fresh engine, so a
 * failure names exactly which command broke in which state.
 */
@RunWith(AndroidJUnit4::class)
class CommandMatrixTest {
    private enum class State { NothingLoaded, LoadedNotStarted, Buffering, Playing, Paused, Ended, Error }

    private val commands: Map<String, (PlaybackEngine) -> Unit> = linkedMapOf(
        "play" to { it.sessionPlayer.play() },
        "pause" to { it.sessionPlayer.pause() },
        "playWhenReady" to { it.sessionPlayer.playWhenReady = true },
        "seekTo" to { it.sessionPlayer.seekTo(45_000) },
        "seekToNegative" to { it.sessionPlayer.seekTo(-5) },
        "seekBack" to { it.sessionPlayer.seekBack() },
        "seekForward" to { it.sessionPlayer.seekForward() },
        "next" to { it.sessionPlayer.seekToNext() },
        "previous" to { it.sessionPlayer.seekToPrevious() },
        "nextItem" to { it.sessionPlayer.seekToNextMediaItem() },
        // A controller's playlist commands (PLAY-1, PLAY-2, PLAY-6, PLAY-7, bug audit).
        "clearItems" to { it.sessionPlayer.clearMediaItems() },
        "setEmptyItems" to { it.sessionPlayer.setMediaItems(emptyList()) },
        "removeLoadedItem" to { it.sessionPlayer.removeMediaItem(0) },
        "removeNextItem" to { it.sessionPlayer.removeMediaItems(1, 2) },
        "replaceLoadedItem" to { it.sessionPlayer.replaceMediaItem(0, MediaItem.Builder().setMediaId("404").build()) },
        "moveItem" to { it.sessionPlayer.moveMediaItem(1, 0) },
        "defaultPositionOfLoaded" to { it.sessionPlayer.seekToDefaultPosition(0) },
        "defaultPositionOfNext" to { it.sessionPlayer.seekToDefaultPosition(1) },
        "defaultPositionOutOfRange" to { it.sessionPlayer.seekToDefaultPosition(5) },
        "nextItemNoPosition" to { it.sessionPlayer.seekTo(1, C.TIME_UNSET) },
        "repeatOne" to { it.sessionPlayer.repeatMode = Player.REPEAT_MODE_ONE },
        "shuffle" to { it.sessionPlayer.shuffleModeEnabled = true },
        "stop" to { it.sessionPlayer.stop() },
        "prepare" to { it.sessionPlayer.prepare() },
        "speed" to { it.setSpeed(1.7f, forShow = false) },
        "showSpeed" to { it.setSpeed(2.2f, forShow = true) },
        "sleepMinutes" to { it.sleepAfterMinutes(15) },
        "sleepEndOfEpisode" to { it.sleepAtEndOfEpisode() },
        "cancelSleep" to { it.cancelSleepTimer() },
        "playEpisode" to { it.playEpisode(2) },
        "playUnknownEpisode" to { it.playEpisode(404) },
        "playEpisodeAt" to { it.playEpisode(2, startAtMs = 30_000) },
        "playLoadedEpisodeAgain" to { it.playEpisode(1) },
        "playLoadedEpisodeAt" to { it.playEpisode(1, startAtMs = 4_000) },
        "playEpisodeAtNegative" to { it.playEpisode(2, startAtMs = -1) },
        // M2-S1: chapters, from our screens.
        "jumpToChapter" to { it.jumpToChapter(1, 12_000) },
        "jumpToChapterPastTheEnd" to { it.jumpToChapter(1, 99_000_000) },
        "jumpToChapterOfAnotherEpisode" to { it.jumpToChapter(2, 12_000) },
        "nextChapter" to { it.nextChapter(1) },
        "previousChapter" to { it.previousChapter(1) },
        "nextChapterOfAnotherEpisode" to { it.nextChapter(2) },
        // M2-S3: Undo of the skip on offer (an intro or an outro skip, where the state made one), and a stale one.
        "undoSkip" to { it.undoSkip(it.skipNotice.value?.serial ?: 1) },
        "undoStaleSkip" to { it.undoSkip(-1) },
        // M2-S5: Skip ad (the break playing, another one, another episode's) and the seek bar's scrub signal.
        "skipAdBreak" to { it.skipAdBreak(1, it.adBreak.value?.startMs ?: 4_000) },
        "skipOtherAdBreak" to { it.skipAdBreak(1, 99_000) },
        "skipAdBreakOfAnotherEpisode" to { it.skipAdBreak(2, 4_000) },
        "scrubStart" to { it.setScrubbing(true) },
        "scrubEnd" to { it.setScrubbing(false) },
    )

    /** Puts a fresh [h] into [state]. Setup can fail too (an error that never comes): the caller releases [h]. */
    private fun enter(h: Harness, state: State) {
        h.store.add(1, durationMs = 20_000)
        h.store.add(2)
        h.store.add(3, durationMs = 10_000)
        // "Sponsor" is an 11 s ad break (4-15 s), auto-skipped (M2-S5).
        h.store.setChapters(1, listOf(Chapter(0, title = "One"), Chapter(4_000, title = "Sponsor"), Chapter(15_000, title = "Three")))
        // Intro and outro skips on, so every command also meets an episode that skipped (M2-S3).
        h.store.setSkips(1, ShowSkips(introSeconds = 2, outroSeconds = 3))
        h.store.setAdSkip(1, AdSkipConfig(AdSkipMode.AutoSkip))
        when (state) {
            State.NothingLoaded -> h.start()
            State.LoadedNotStarted -> {
                h.store.current = 1
                h.store.queue.value = listOf(1, 2)
                h.start()
            }
            State.Buffering -> {
                h.sources.stalled += 1L
                h.store.queue.value = listOf(1, 2)
                h.start()
                h.engine.playEpisode(1)
                idle()
            }
            State.Playing, State.Paused -> {
                h.store.queue.value = listOf(1, 2)
                h.start()
                h.engine.playEpisode(1)
                run(h.player).untilPositionAtLeast(3_000)
                if (state == State.Paused) h.engine.sessionPlayer.pause()
                idle()
            }
            State.Ended -> {
                h.store.queue.value = listOf(3)
                h.start()
                h.engine.playEpisode(3)
                // The engine leaves STATE_ENDED within the same callback; wait for the stop it causes.
                run(h.player).untilPlayWhenReadyIs(false)
                idle()
            }
            State.Error -> {
                h.sources.brokenStreams += 1L
                h.store.queue.value = listOf(1, 2)
                h.start()
                h.engine.playEpisode(1)
                run(h.player).untilPlayerError()
                idle()
            }
        }
    }

    @Test
    fun everyCommandIsSafeInEveryState() {
        val failures = mutableListOf<String>()
        for (state in State.entries) {
            for ((name, command) in commands) {
                val h = Harness()
                try {
                    enter(h, state)
                    command(h.engine)
                    idle()
                    // Invariants: the player holds at most current + next, and item 0 is the stored current.
                    assertTrue(h.player.mediaItemCount <= 2)
                    val current = h.store.current
                    if (h.player.mediaItemCount > 0) assertEquals(current?.toString(), h.player.getMediaItemAt(0).mediaId)
                    assertEquals(Player.REPEAT_MODE_OFF, h.player.repeatMode)
                    assertTrue(!h.player.shuffleModeEnabled)
                } catch (t: Throwable) {
                    failures += "$name in $state: $t"
                } finally {
                    runCatching { h.release() }
                }
            }
        }
        assertEquals(failures.joinToString("\n"), 0, failures.size)
    }
}
