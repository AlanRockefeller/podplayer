/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.playback

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/**
 * M2-S2: the engine keeps the gain of every episode in the player (the loaded one and the next) in the table the
 * loudness stage reads, follows changes (the switch, the show's setting, a new measurement) and forgets episodes
 * that left the player.
 */
@RunWith(AndroidJUnit4::class)
class LoudnessEngineTest {
    private fun harness(): Harness {
        val h = Harness()
        h.store.add(1, file = File("/data/1.mp3"))
        h.store.add(2, file = File("/data/2.mp3"))
        h.store.add(3)
        h.store.loudness[1] = MutableStateFlow(4f)
        h.store.loudness[2] = MutableStateFlow(-3f)
        h.store.loudness[3] = MutableStateFlow(2f)
        return h
    }

    @Test
    fun theLoadedAndTheNextEpisodeHaveTheirGainsReady() {
        val h = harness()
        h.store.queue.value = listOf(1, 2, 3)
        h.store.current = 1
        h.start()
        idle()
        assertEquals(4f, h.gains.gainDb(1))
        assertEquals(-3f, h.gains.gainDb(2))
        assertNull("not in the player", h.gains.gainDb(3))
        h.release()
    }

    @Test
    fun aChangedGainReachesTheTableAtOnce() {
        val h = harness()
        h.store.queue.value = listOf(1, 2)
        h.store.current = 1
        h.start()
        idle()
        // The global switch goes off (or the show is set to Off): the store's gain becomes null.
        h.store.loudness.getValue(1).value = null
        idle()
        assertNull(h.gains.gainDb(1))
        h.store.loudness.getValue(1).value = 1.5f
        idle()
        assertEquals(1.5f, h.gains.gainDb(1))
        h.release()
    }

    @Test
    fun anEpisodeThatLeavesThePlayerIsForgotten() {
        val h = harness()
        h.store.queue.value = listOf(1, 2)
        h.store.current = 1
        h.start()
        idle()
        h.store.queue.value = listOf(1, 3)
        idle()
        assertNull(h.gains.gainDb(2))
        assertEquals(2f, h.gains.gainDb(3))
        h.release()
    }
}
