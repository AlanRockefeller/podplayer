/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.playback

import androidx.media3.session.MediaSession
import androidx.media3.test.utils.robolectric.RobolectricUtil.runMainLooperUntil
import androidx.media3.test.utils.robolectric.TestPlayerRunHelper.run
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * UI2-10 (bug audit): the app-wide client polled the controller every 500 ms for the life of the process, also in
 * the background with a paused session. The position moves without events only while playing (or loading), and
 * only a screen watching [PlaybackClient.state] needs it.
 */
@RunWith(AndroidJUnit4::class)
class PlaybackClientTest {
    private val h = Harness().apply { store.add(1); store.current = 1; store.queue.value = listOf(1) }.start()
    private val session = MediaSession.Builder(appContext(), h.engine.sessionPlayer)
        .setId("client-test")
        .setCallback(SessionCallback(h.engine, h.scope))
        .build()
    private val client = PlaybackClient(appContext()) { session.token }
    private val screens = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @After
    fun tearDown() {
        screens.cancel()
        client.release()
        session.release()
        h.release()
    }

    private fun connect() {
        client.connect()
        runMainLooperUntil { client.state.value.connected }
        idle()
    }

    @Test
    fun aPausedSessionIsNotPolledEvenWhileAScreenWatches() {
        connect()
        assertEquals(1L, client.state.value.episodeId)
        assertFalse("nobody watching", client.polling)
        val screen = screens.launch { client.state.collect {} }
        idle()
        assertFalse("paused", client.polling)
        screen.cancel()
    }

    @Test
    fun aPlayingEpisodeIsPolledOnlyWhileAScreenWatches() {
        connect()
        client.play()
        run(h.player).untilPositionAtLeast(1_000)
        idle()
        assertFalse("playing, but nobody watching", client.polling)
        val screen = screens.launch { client.state.collect {} }
        idle()
        assertTrue("playing and watched", client.polling)
        // The screen sees the position move without any event.
        val shown = client.state.value.positionMs
        run(h.player).untilPositionAtLeast(h.player.currentPosition + 2_000)
        idle()
        assertTrue("shown ${client.state.value.positionMs}, was $shown", client.state.value.positionMs > shown)
        client.pause()
        runMainLooperUntil { !client.state.value.playWhenReady }
        idle()
        assertFalse("paused", client.polling)
        screen.cancel()
        idle()
        client.play()
        runMainLooperUntil { client.state.value.isPlaying }
        idle()
        assertFalse("the screen went away", client.polling)
    }
}
