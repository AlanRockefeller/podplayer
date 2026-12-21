/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.playback

import androidx.media3.session.MediaSession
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
        waitUntil { client.state.value.connected }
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
        waitFor(h.player).untilPositionAtLeast(1_000)
        idle()
        assertFalse("playing, but nobody watching", client.polling)
        val screen = screens.launch { client.state.collect {} }
        waitUntil { client.polling }
        // The screen sees the position move without any event.
        val shown = client.state.value.positionMs
        waitUntil { client.state.value.positionMs >= shown + 1_000 }
        client.pause()
        // Without events to stop it the poll would go on; it stops once the player is paused and done loading.
        waitUntil { !client.polling }
        screen.cancel()
        idle()
        client.play()
        waitUntil { client.state.value.isPlaying }
        idle()
        assertFalse("the screen went away", client.polling)
    }
}
