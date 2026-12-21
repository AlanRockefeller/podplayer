/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

@file:OptIn(UnstableApi::class)

package us.dikarya.podplayer.playback

import android.content.Context
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.FileDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration
import kotlin.math.pow
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

/**
 * M2-S2 review: a measured download plays at its gain from its very first sample. The engine keeps gains up to date
 * from the store asynchronously, so loading an episode waits (briefly) for that episode's first gain before the
 * player is prepared; a store that never answers holds playback up for at most [PlaybackEngine.LOUDNESS_WAIT_MS].
 * A real ExoPlayer with Media3's sink plays a WAV file; a pass-through stage after ours records what came out.
 */
@RunWith(AndroidJUnit4::class)
class LoudnessStartTest {
    @get:Rule
    val tmp = TemporaryFolder()

    /** The first samples (left channel) that left the loudness stage. */
    private class Recorder : BaseAudioProcessor() {
        val first = ArrayList<Float>()

        override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat =
            if (inputAudioFormat.encoding == C.ENCODING_PCM_16BIT) inputAudioFormat else AudioProcessor.AudioFormat.NOT_SET

        override fun queueInput(inputBuffer: ByteBuffer) {
            val n = inputBuffer.remaining()
            if (n == 0) return
            val out = replaceOutputBuffer(n)
            val channels = inputAudioFormat.channelCount
            val samples = inputBuffer.duplicate().order(ByteOrder.nativeOrder())
            synchronized(first) {
                var i = 0
                while (first.size < 64 && samples.remaining() >= 2) {
                    val s = samples.getShort()
                    if (i++ % channels == 0) first += s / 32768f
                }
            }
            out.put(inputBuffer).flip()
        }
    }

    private class Renderers(context: Context, private val stages: Array<AudioProcessor>) : DefaultRenderersFactory(context) {
        override fun buildImageRenderers(out: ArrayList<Renderer>) = Unit

        override fun buildImageRenderers(context: Context, out: ArrayList<Renderer>) = Unit

        override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioOutputPlaybackParams: Boolean): AudioSink =
            DefaultAudioSink.Builder(context).setAudioProcessors(stages).build()
    }

    private val store = FakePlaybackStore()
    private val gains = LoudnessGains()
    private val recorder = Recorder()
    /**
     * Moves only when a test moves it. On an auto-advancing clock, Media3's wake and Wi-Fi lock managers post a
     * message 1 s ahead; whenever the clock jumped to it (on whichever thread got there first), it moved Robolectric's
     * clock too, and the engine's 500 ms wait for the gain (a coroutine timeout on the main looper) ran out before
     * the test could check that nothing was prepared yet.
     */
    private val clock = manualClock()
    private val player = PlayerFactory.create(
        appContext(),
        ProgressiveMediaSource.Factory(FileDataSource.Factory()),
        clock,
        Renderers(appContext(), arrayOf(LoudnessProcessor(gains), recorder)),
    )
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val engine = PlaybackEngine(player, store, scope, clock, renderedAudioBuffers = { null }, loudness = gains)

    /** One second of 16-bit stereo at a constant 1000. */
    private fun wav(): File {
        val frames = 44_100
        val b = ByteBuffer.allocate(44 + frames * 4).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + frames * 4).put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(2).putInt(44_100).putInt(44_100 * 4).putShort(4).putShort(16)
        b.put("data".toByteArray()).putInt(frames * 4)
        repeat(frames * 2) { b.putShort(1000) }
        return File(tmp.root, "1.wav").apply { writeBytes(b.array()) }
    }

    private fun idleMain() = shadowOf(Looper.getMainLooper()).idle()

    private fun firstSample(): Float {
        advanceClockUntil(player, clock) { player.playbackState == Player.STATE_ENDED }
        return synchronized(recorder.first) { recorder.first.firstOrNull() } ?: throw AssertionError("no PCM came out")
    }

    @After
    fun tearDown() {
        engine.release()
        scope.cancel()
        player.release()
    }

    @Test
    fun aMeasuredDownloadPlaysAtItsGainFromTheFirstSample() {
        store.add(1, durationMs = 1_000, file = wav())
        val firstGain = CompletableDeferred<Float?>()
        store.loudnessFlow = { flow { emit(firstGain.await()) } }
        engine.start()
        idleMain()
        engine.playEpisode(1)
        idleMain()
        assertEquals("not prepared while its gain is on its way", Player.STATE_IDLE, player.playbackState)
        firstGain.complete(6f)
        idleMain()
        assertNotEquals("prepared once the gain came", Player.STATE_IDLE, player.playbackState)
        assertEquals("boosted from the first sample", 1000 / 32768.0 * 10.0.pow(6.0 / 20), firstSample().toDouble(), 2.0 / 32768)
    }

    @Test
    fun aGainThatNeverComesHoldsPlaybackUpOnlyBriefly() {
        store.add(1, durationMs = 1_000, file = wav())
        store.loudnessFlow = { flow { CompletableDeferred<Float?>().await() } }
        engine.start()
        idleMain()
        engine.playEpisode(1)
        idleMain()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(PlaybackEngine.LOUDNESS_WAIT_MS + 50))
        assertNotEquals("playing without its gain after the wait", Player.STATE_IDLE, player.playbackState)
        assertTrue(player.playWhenReady)
        assertEquals("unity", 1000 / 32768f, firstSample(), 1f / 32768)
    }
}
