/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.playback

import androidx.media3.common.C
import androidx.media3.session.MediaController
import androidx.media3.test.utils.robolectric.RobolectricUtil.runMainLooperUntil
import androidx.media3.test.utils.robolectric.TestPlayerRunHelper.run
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import us.dikarya.podplayer.core.model.PositionCause

/**
 * PLAY-2 (bug audit): a controller moving to the next queued episode (a watch, another app, a car's queue list
 * through Media3's legacy skip-to-queue-item) started it at 0:00, and the next periodic save overwrote its saved
 * position. Every way into an episode starts it at its saved position (CLAUDE.md: never lose a position).
 */
@RunWith(AndroidJUnit4::class)
class ControllerNextItemTest {
    private val c = ControllerHarness()

    @After
    fun tearDown() = c.release()

    private fun movesToEpisode2AtItsSavedPosition(what: String, move: (MediaController) -> Unit) {
        c.midEpisode1()
        move(c.controller)
        runMainLooperUntil { c.h.player.currentMediaItem?.mediaId == "2" }
        c.sync()
        val saved = ControllerHarness.NEXT_SAVED_MS
        assertTrue("$what: starts at ${c.h.player.currentPosition}, saved at $saved", c.h.player.currentPosition >= saved)
        assertEquals("$what: the episode stays at index 0", listOf("2"), c.ids().take(1))
        // The next periodic save keeps it, rather than putting 12 s there.
        c.h.engine.sessionPlayer.play()
        run(c.h.player).untilPositionAtLeast(saved + 12_000)
        c.h.engine.sessionPlayer.pause()
        idle()
        assertTrue("$what: saved ${c.h.store.positions[2]}", (c.h.store.positions[2] ?: 0) >= saved + 12_000)
        assertTrue(
            "$what: the move is logged",
            c.h.store.positionLog.any { it.episodeId == 2L && it.cause == PositionCause.Restore && it.toMs >= saved },
        )
    }

    @Test
    fun aControllerSeekingToTheNextItemsDefaultPositionStartsItWhereItWasLeft() =
        movesToEpisode2AtItsSavedPosition("seekToDefaultPosition(1)") { it.seekToDefaultPosition(1) }

    @Test
    fun aControllerMovingToTheNextItemStartsItWhereItWasLeft() =
        movesToEpisode2AtItsSavedPosition("seekToNextMediaItem") { it.seekToNextMediaItem() }

    @Test
    fun aControllerSeekingToTheNextItemWithNoPositionStartsItWhereItWasLeft() =
        movesToEpisode2AtItsSavedPosition("seekTo(1, unset)") { it.seekTo(1, C.TIME_UNSET) }

    @Test
    fun aControllerChoosingTheLoadedEpisodeInAQueueListLeavesItWhereItIs() {
        // A car's queue list taps the playing episode: Media3's legacy path asks for its default position.
        c.midEpisode1()
        val at = c.h.player.currentPosition
        c.controller.seekToDefaultPosition(0)
        c.sync()
        assertEquals("1", c.h.player.currentMediaItem?.mediaId)
        assertTrue("at ${c.h.player.currentPosition}, was at $at", c.h.player.currentPosition >= at)
    }
}
