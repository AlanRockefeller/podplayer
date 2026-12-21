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
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import us.dikarya.podplayer.core.model.AdSkipConfig
import us.dikarya.podplayer.core.model.AdSkipMode
import us.dikarya.podplayer.core.model.Chapter
import us.dikarya.podplayer.core.model.ShowSkips

/**
 * UI2-10 (bug audit): the app-wide client polled the controller every 500 ms for the life of the process, also in
 * the background with a paused session. The position moves without events only while playing (or loading), and
 * only a screen watching [PlaybackClient.state] needs it.
 */
@RunWith(AndroidJUnit4::class)
class PlaybackClientTest {
    @get:Rule
    val tmp = TemporaryFolder()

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

    /**
     * M2-S3: a skip's Undo offer reaches our screens with the session's extras (the service puts the engine's offer
     * there), without starting the position poll, and Undo goes back to the session.
     */
    @Test
    fun theSkipOfferComesWithTheSessionExtrasAndUndoReachesTheSession() {
        h.store.setSkips(1, ShowSkips(introSeconds = 30))
        connect()
        val forward = screens.launch { h.engine.skipNotice.collect { session.setSessionExtras(PlaybackService.skipExtras(it)) } }
        client.play()
        waitUntil { client.skipOffer.value != null }
        assertEquals(h.engine.skipNotice.value, client.skipOffer.value)
        assertFalse("the offer alone starts no polling", client.polling)
        client.undoSkip(client.skipOffer.value!!.serial)
        waitUntil { client.skipOffer.value == null }
        idle()
        assertTrue(h.player.currentPosition < 30_000)
        forward.cancel()
    }

    /** M2-S5: the break "Skip ad" would skip reaches our screens with the extras, and the tap goes back to the session. */
    @Test
    fun theAdBreakComesWithTheSessionExtrasAndSkipAdReachesTheSession() {
        h.store.add(4, durationMs = 1_200_000)
        h.store.setChapters(4, listOf(Chapter(0, title = "Show"), Chapter(300_000, title = "Sponsor"), Chapter(392_000, title = "Show")))
        h.store.setAdSkip(1, AdSkipConfig(AdSkipMode.SkipButton))
        h.store.positions[4] = 310_000
        connect()
        val forward = screens.launch { h.engine.adBreak.collect { session.setSessionExtras(PlaybackService.adBreakExtras(it)) } }
        h.engine.playEpisode(4)
        idle()
        h.engine.sessionPlayer.pause()
        waitUntil { client.adBreak.value != null }
        assertEquals(h.engine.adBreak.value, client.adBreak.value)
        client.setScrubbing(true)
        client.setScrubbing(false)
        client.skipAdBreak(4, client.adBreak.value!!.startMs)
        waitUntil { client.adBreak.value == null }
        idle()
        assertEquals(392_000L, h.player.currentPosition)
        forward.cancel()
    }

    /**
     * Codex review of PR #37: which episode's download the session plays reaches our screens with the extras, so the
     * seek bar bands sound breaks only while the session plans them; a stream is none.
     */
    @Test
    fun thePlayingDownloadComesWithTheSessionExtras() {
        h.store.add(4, durationMs = 1_200_000, file = File(tmp.root, "4.mp3").apply { writeText("audio") })
        connect()
        val forward = screens.launch { h.engine.playingDownloadOf.collect { session.setSessionExtras(PlaybackService.playingDownloadExtras(it)) } }
        idle()
        assertNull("episode 1 streams", client.state.value.playingDownloadOf)
        h.engine.playEpisode(4)
        idle()
        waitUntil { client.state.value.episodeId == 4L && client.state.value.playingDownloadOf == 4L }
        h.engine.playEpisode(1)
        idle()
        waitUntil { client.state.value.episodeId == 1L && client.state.value.playingDownloadOf == null }
        forward.cancel()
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
