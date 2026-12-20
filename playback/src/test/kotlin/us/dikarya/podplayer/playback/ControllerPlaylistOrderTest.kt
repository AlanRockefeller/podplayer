/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.playback

import androidx.media3.session.MediaController
import androidx.media3.test.utils.robolectric.TestPlayerRunHelper.run
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * PLAY-6 (bug audit): a controller's move put the playing episode at index 1, with no transition event, so the
 * next queue edit removed index 1, the playing item. The player holds the loaded episode at index 0 and the next
 * queued one after it; the order of Up Next is the database queue's (CLAUDE.md), so a controller's moves are
 * ignored.
 */
@RunWith(AndroidJUnit4::class)
class ControllerPlaylistOrderTest {
    private val c = ControllerHarness()

    @After
    fun tearDown() = c.release()

    private fun check(what: String, move: (MediaController) -> Unit) {
        c.h.engine.playEpisode(1)
        run(c.h.player).untilPositionAtLeast(5_000)
        move(c.controller)
        c.sync()
        assertEquals("$what: the playing episode stays at index 0", listOf("1", "2"), c.ids())
        // The owner edits the queue in the app.
        c.h.store.add(3)
        c.h.store.queue.value = listOf(1L, 3L)
        idle()
        assertEquals("$what: still playing episode 1", "1", c.h.player.currentMediaItem?.mediaId)
        assertEquals(what, listOf("1", "3"), c.ids())
        assertTrue("$what: still playing", c.h.player.playWhenReady)
        assertTrue("$what: at ${c.h.player.currentPosition}", c.h.player.currentPosition >= 5_000)
    }

    @Test
    fun aControllerMovingTheNextEpisodeFirstChangesNothing() = check("moveMediaItem") { it.moveMediaItem(1, 0) }

    @Test
    fun aControllerMovingItemsChangesNothing() = check("moveMediaItems") { it.moveMediaItems(0, 1, 1) }
}
