/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.playback

import androidx.media3.common.Player
import androidx.media3.test.utils.robolectric.RobolectricUtil.runMainLooperUntil
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * PLAY-7 (bug audit): a controller's repeat mode (a car's or headset's repeat button) looped an episode forever:
 * with "repeat one" its end was a move to itself, so it was never marked played, removed or followed by the next.
 * SPEC §10: finishing an episode marks it played, removes it from the queue and advances. Repeat and shuffle stay
 * off, and controllers aren't offered them.
 */
@RunWith(AndroidJUnit4::class)
class ControllerRepeatModeTest {
    private val c = ControllerHarness(queue = emptyList())

    @After
    fun tearDown() = c.release()

    @Test
    fun controllersAreNotOfferedRepeatOrShuffle() {
        assertFalse(c.controller.isCommandAvailable(Player.COMMAND_SET_REPEAT_MODE))
        assertFalse(c.controller.isCommandAvailable(Player.COMMAND_SET_SHUFFLE_MODE))
        assertFalse(c.h.engine.sessionPlayer.isCommandAvailable(Player.COMMAND_SET_REPEAT_MODE))
        assertFalse(c.h.engine.sessionPlayer.isCommandAvailable(Player.COMMAND_SET_SHUFFLE_MODE))
    }

    @Test
    fun repeatAndShuffleFromAControllerStayOff() {
        c.controller.repeatMode = Player.REPEAT_MODE_ONE
        c.controller.shuffleModeEnabled = true
        c.sync()
        c.h.engine.sessionPlayer.repeatMode = Player.REPEAT_MODE_ALL
        c.h.engine.sessionPlayer.shuffleModeEnabled = true
        idle()
        assertEquals(Player.REPEAT_MODE_OFF, c.h.player.repeatMode)
        assertFalse(c.h.player.shuffleModeEnabled)
    }

    @Test
    fun anEpisodeEndsAndTheNextOneStartsWhateverRepeatModeAControllerAskedFor() {
        c.h.store.add(1, durationMs = 8_000)
        c.h.store.queue.value = listOf(1L, 2L)
        idle()
        c.h.engine.playEpisode(1)
        idle()
        c.h.engine.sessionPlayer.repeatMode = Player.REPEAT_MODE_ONE
        c.controller.repeatMode = Player.REPEAT_MODE_ONE
        c.sync()
        // Not until it is played: that happens at 98%, before the end.
        try {
            runMainLooperUntil { c.h.player.currentMediaItem?.mediaId == "2" || c.h.player.currentPosition < 1_000 && 1L in c.h.store.played }
        } catch (e: Exception) {
            throw AssertionError("ids=${c.ids()} state=${c.h.player.playbackState} pwr=${c.h.player.playWhenReady} pos=${c.h.player.currentPosition} played=${c.h.store.played} queue=${c.h.store.queue.value} log=${c.h.store.logLines}", e)
        }
        idle()
        assertTrue("played ${c.h.store.played}", 1L in c.h.store.played)
        assertEquals("2", c.h.player.currentMediaItem?.mediaId)
        assertEquals(listOf(2L), c.h.store.queue.value)
    }
}
