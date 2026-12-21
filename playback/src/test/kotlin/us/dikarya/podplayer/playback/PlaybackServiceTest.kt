/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

@file:OptIn(UnstableApi::class)

package us.dikarya.podplayer.playback

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.ExecutionException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.annotation.Config
import us.dikarya.podplayer.core.imagesandbox.ArtworkBitmaps
import us.dikarya.podplayer.core.model.BreakCategory
import us.dikarya.podplayer.core.model.BreakOffer
import us.dikarya.podplayer.core.net.NetConfig
import us.dikarya.podplayer.core.net.NetGate

/** The app as the service sees it: something that provides the playback dependencies. */
class TestPlaybackApp : Application(), PlaybackHost {
    override fun playbackDependencies(): PlaybackDependencies = deps

    companion object {
        lateinit var deps: PlaybackDependencies
    }
}

@RunWith(AndroidJUnit4::class)
@Config(application = TestPlaybackApp::class)
class PlaybackServiceTest {
    private val store = FakePlaybackStore().apply {
        add(1)
        add(2)
        positions[1] = 61_000
        current = 1
        queue.value = listOf(1, 2)
    }
    private val processScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val noArtwork = object : ArtworkBitmaps {
        override fun isArtworkUri(uri: Uri) = false

        override suspend fun loadBitmap(uri: Uri): Bitmap? = null
    }

    init {
        val gate = NetGate(NetConfig(appVersion = "test"))
        TestPlaybackApp.deps = PlaybackDependencies(
            store = store,
            callFactoryFor = { gate.callFactory() },
            artwork = noArtwork,
            playGate = PlayGate { null },
            processScope = processScope,
            sessionActivity = null,
        )
    }

    private fun anyController() = MediaSession.ControllerInfo.createTestOnlyControllerInfo(
        "com.android.systemui", 0, 10_100,
        MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION, MediaSession.ControllerInfo.LEGACY_CONTROLLER_INTERFACE_VERSION,
        false, Bundle.EMPTY, true,
    )

    @Test
    fun theServiceRestoresTheLoadedEpisodePausedWithSkipButtons() {
        val controller = Robolectric.buildService(PlaybackService::class.java).create()
        val service = controller.get()
        idle()
        val session = service.onGetSession(anyController())!!
        val player = session.player
        assertTrue(player is PodPlayer)
        assertEquals("1", player.currentMediaItem?.mediaId)
        assertEquals(61_000L, player.currentPosition)
        assertTrue("never starts by itself", !player.playWhenReady)
        assertEquals(listOf(Player.COMMAND_SEEK_BACK, Player.COMMAND_SEEK_FORWARD), session.mediaButtonPreferences.map { it.playerCommand })
        // A different stored value, so only the final write on destroy can put 61 s back.
        store.positions[1] = 5_000
        controller.destroy()
        idle()
        assertEquals("the position is saved when the service ends", 61_000L, store.positions[1])
    }

    /** M2-S3: a skip's Undo offer travels to our screens in the session extras and back out unchanged. */
    @Test
    fun aSkipOfferRoundTripsThroughTheSessionExtras() {
        for (offer in listOf(SkipOffer(SkipKind.Intro, 7, 3), SkipOffer(SkipKind.Outro, 12, 99), SkipOffer(SkipKind.Ad, 4, 5, skippedMs = 92_000))) {
            assertEquals(offer, PlaybackService.skipOfferFrom(PlaybackService.skipExtras(offer)))
        }
        assertNull(PlaybackService.skipOfferFrom(PlaybackService.skipExtras(null)))
        assertNull("no offer in other extras", PlaybackService.skipOfferFrom(PlaybackService.sleepExtras(SleepTimerState.Off)))
        val junk = Bundle().apply {
            putInt(PlaybackService.EXTRA_SKIP_KIND, 42)
            putLong(PlaybackService.EXTRA_SKIP_SERIAL, 1)
        }
        assertNull("an unknown kind is no offer", PlaybackService.skipOfferFrom(junk))
    }

    /** M2-S5: the break "Skip ad" would skip travels the same way; anything malformed is no break. */
    @Test
    fun anAdBreakRoundTripsThroughTheSessionExtras() {
        val notice = AdBreakNotice(3, 300_000, 392_000, BreakCategory.CrossPromo)
        assertEquals(notice, PlaybackService.adBreakFrom(PlaybackService.adBreakExtras(notice)))
        assertNull(PlaybackService.adBreakFrom(PlaybackService.adBreakExtras(null)))
        assertNull("no break in other extras", PlaybackService.adBreakFrom(PlaybackService.sleepExtras(SleepTimerState.Off)))
        val junk = PlaybackService.adBreakExtras(notice).apply { putString(PlaybackService.EXTRA_AD_CATEGORY, "Weather") }
        assertNull("an unknown category is no break", PlaybackService.adBreakFrom(junk))
        val backwards = PlaybackService.adBreakExtras(notice).apply { putLong(PlaybackService.EXTRA_AD_END, 1) }
        assertNull("an end before the start is no break", PlaybackService.adBreakFrom(backwards))
        // M2-S7: how it is offered travels too; an unknown offer reads as plain Skip ad.
        val chime = AdBreakNotice(3, 300_000, 420_000, BreakCategory.PaidAd, BreakOffer.NextChime)
        assertEquals(chime, PlaybackService.adBreakFrom(PlaybackService.adBreakExtras(chime)))
        val odd = PlaybackService.adBreakExtras(chime).apply { putString(PlaybackService.EXTRA_AD_OFFER, "Teleport") }
        assertEquals(BreakOffer.Skip, PlaybackService.adBreakFrom(odd)!!.offer)
    }

    /** Codex review of PR #37: which episode's download plays travels the same way; none (or junk) is null. */
    @Test
    fun thePlayingDownloadRoundTripsThroughTheSessionExtras() {
        assertEquals(7L, PlaybackService.playingDownloadFrom(PlaybackService.playingDownloadExtras(7)))
        assertNull(PlaybackService.playingDownloadFrom(PlaybackService.playingDownloadExtras(null)))
        assertNull("nothing in other extras", PlaybackService.playingDownloadFrom(PlaybackService.sleepExtras(SleepTimerState.Off)))
        val junk = Bundle().apply { putLong(PlaybackService.EXTRA_PLAYING_DOWNLOAD, -5) }
        assertNull("a negative id is none", PlaybackService.playingDownloadFrom(junk))
    }

    @Test
    fun theSessionUsesOurArtworkLoaderWhichRefusesRemoteUrisAndRawBytes() {
        val controller = Robolectric.buildService(PlaybackService::class.java).create()
        idle()
        val loader = controller.get().onGetSession(anyController())!!.bitmapLoader
        for (future in listOf(loader.loadBitmap(Uri.parse("https://evil.example/a.png")), loader.decodeBitmap(byteArrayOf(1, 2, 3)))) {
            idle()
            try {
                future.get()
                fail("Media3's own loader would have fetched or decoded this")
            } catch (expected: ExecutionException) {
                // Refused by ArtworkBitmapLoader (Media3 wraps it in its cache), not failed by some other loader.
                assertTrue("refused by ours: ${expected.cause}", expected.cause is ArtworkRefusedException)
            }
        }
        controller.destroy()
    }
}
