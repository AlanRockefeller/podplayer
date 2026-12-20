/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.playback

import androidx.media3.common.MediaItem
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import androidx.media3.test.utils.robolectric.RobolectricUtil.runMainLooperUntil
import androidx.media3.test.utils.robolectric.TestPlayerRunHelper.run

/**
 * A real Media3 [MediaController] (another app, a watch, a car) connected to a session over the engine's player
 * and the real [SessionCallback], as PlaybackService builds it. Episodes 1 and 2 (600 s each), queue [1, 2],
 * episode 2 saved at [NEXT_SAVED_MS].
 */
internal class ControllerHarness(queue: List<Long> = listOf(1, 2)) {
    val h = Harness().apply {
        store.add(1)
        store.add(2)
        store.positions[2] = NEXT_SAVED_MS
        store.queue.value = queue
    }.start()
    private val session = MediaSession.Builder(appContext(), h.engine.sessionPlayer)
        .setId("controller-test")
        .setCallback(SessionCallback(h.engine, h.scope))
        .build()
    val controller: MediaController = MediaController.Builder(appContext(), session.token).buildAsync().let { future ->
        runMainLooperUntil { future.isDone }
        future.get()
    }

    fun ids() = (0 until h.player.mediaItemCount).map { h.player.getMediaItemAt(it).mediaId }

    /** Episode 1 played to at least 5 s, then paused. */
    fun midEpisode1() {
        h.engine.playEpisode(1)
        run(h.player).untilPositionAtLeast(5_000)
        h.engine.sessionPlayer.pause()
        idle()
    }

    /**
     * Waits until the session has handled every command the controller sent before this one: the session runs a
     * controller's commands in order, and the volume goes straight to the player, with no rule of ours on it.
     */
    fun sync() {
        val volume = if (h.player.volume == 0.5f) 0.25f else 0.5f
        controller.volume = volume
        runMainLooperUntil { h.player.volume == volume }
        idle()
    }

    fun release() {
        runCatching { controller.release() }
        session.release()
        h.release()
    }

    companion object {
        const val NEXT_SAVED_MS = 120_000L

        fun item(id: String): MediaItem = MediaItem.Builder().setMediaId(id).build()
    }
}
