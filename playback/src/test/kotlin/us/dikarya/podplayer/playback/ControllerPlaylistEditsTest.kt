/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.playback

import androidx.media3.session.MediaController
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import us.dikarya.podplayer.core.model.EpisodeActionKind

/**
 * PLAY-1 (bug audit): a controller that emptied the player's playlist made the engine take the empty player's
 * STATE_ENDED for the end of the loaded episode: marked played, its position set to 0 and out of Up Next. The
 * database queue is the source of truth for Up Next and the player only a projection of it (CLAUDE.md), so a
 * controller's playlist edits other than additions change nothing.
 */
@RunWith(AndroidJUnit4::class)
class ControllerPlaylistEditsTest {
    private val harnesses = mutableListOf<ControllerHarness>()

    @After
    fun tearDown() = harnesses.forEach { it.release() }

    private fun harness(queue: List<Long> = listOf(1, 2)) = ControllerHarness(queue).also { harnesses += it }

    private fun assertEpisode1Untouched(c: ControllerHarness, queue: List<Long>, leftAt: Long, what: String) {
        val h = c.h
        assertTrue("$what: marked played ${h.store.played}", h.store.played.isEmpty())
        assertTrue("$what: ${h.store.actions}", h.store.actions.none { it.second == EpisodeActionKind.Played })
        assertEquals("$what: Up Next", queue, h.store.queue.value)
        assertEquals("$what: still loaded", "1", c.ids().firstOrNull())
        assertTrue("$what: at ${h.player.currentPosition}, left at $leftAt", h.player.currentPosition >= leftAt)
        assertTrue("$what: saved ${h.store.positions[1]}", (h.store.positions[1] ?: 0) >= leftAt)
        assertEquals("$what: the next episode's position", ControllerHarness.NEXT_SAVED_MS, h.store.positions[2])
    }

    private fun check(queue: List<Long>, what: String, edit: (MediaController) -> Unit) {
        val c = harness(queue)
        c.midEpisode1()
        val leftAt = c.h.player.currentPosition
        edit(c.controller)
        c.sync()
        assertEpisode1Untouched(c, queue, leftAt, what)
    }

    @Test
    fun aControllerClearingThePlaylistChangesNothing() = check(listOf(1, 2), "clear") { it.clearMediaItems() }

    @Test
    fun aControllerSettingAnEmptyPlaylistChangesNothing() = check(listOf(1, 2), "set empty") { it.setMediaItems(emptyList()) }

    @Test
    fun aControllerSettingAnUnknownEpisodeChangesNothing() =
        check(listOf(1, 2), "set unknown") { it.setMediaItem(ControllerHarness.item("404")) }

    @Test
    fun aControllerRemovingTheOnlyItemChangesNothing() = check(listOf(1), "remove only") { it.removeMediaItem(0) }

    @Test
    fun aControllerRemovingTheLoadedEpisodeChangesNothing() = check(listOf(1, 2), "remove loaded") { it.removeMediaItem(0) }

    @Test
    fun aControllerReplacingTheOnlyItemWithAnUnknownOneChangesNothing() =
        check(listOf(1), "replace only") { it.replaceMediaItem(0, ControllerHarness.item("404")) }

    @Test
    fun aControllerReplacingTheLoadedEpisodeWithAnUnknownOneChangesNothing() =
        check(listOf(1, 2), "replace loaded") { it.replaceMediaItem(0, ControllerHarness.item("404")) }

    @Test
    fun aPlayFromSearchThatFindsNothingPlaysTheLoadedEpisodeOnFromWhereItWas() {
        // Media3's legacy play-from-search sets the items our callback resolved (none for a search), then plays.
        val c = harness()
        c.midEpisode1()
        val leftAt = c.h.player.currentPosition
        c.controller.setMediaItems(emptyList())
        c.controller.play()
        c.sync()
        assertTrue("plays", c.h.player.playWhenReady)
        c.controller.pause()
        c.sync()
        assertEpisode1Untouched(c, listOf(1, 2), leftAt, "search")
    }

    @Test
    fun aPlaylistEmptiedWithoutReachingTheEndIsNotTheEndOfTheEpisode() {
        // However the player's playlist comes to be empty, an empty player's STATE_ENDED is not an episode's end.
        val c = harness()
        c.midEpisode1()
        c.h.player.clearMediaItems()
        idle()
        assertTrue("marked played ${c.h.store.played}", c.h.store.played.isEmpty())
        assertEquals(listOf(1L, 2L), c.h.store.queue.value)
        assertTrue(c.h.store.actions.none { it.second == EpisodeActionKind.Played })
    }
}
