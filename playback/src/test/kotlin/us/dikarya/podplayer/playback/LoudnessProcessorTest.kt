/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

@file:OptIn(UnstableApi::class)

package us.dikarya.podplayer.playback

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.SinglePeriodTimeline
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * M2-S2: the gain stage in the ExoPlayer sink. Downloaded episodes get (target − measured), capped, with a peak
 * limiter so nothing clips; streams get none; a change (the switch turned off mid-episode) ramps instead of jumping
 * and needs no flush.
 */
@RunWith(AndroidJUnit4::class)
class LoudnessProcessorTest {
    private val rate = 48_000
    private val gains = LoudnessGains()
    private val processor = LoudnessProcessor(gains)

    private fun item(id: Long, file: Boolean): MediaItem = MediaItem.Builder()
        .setMediaId(id.toString())
        .setUri(if (file) "file:///data/$id.mp3" else "https://media.example.com/$id.mp3")
        .setTag(ItemSource(id, if (file) File("/data/$id.mp3") else null, "https://media.example.com/$id.mp3", null))
        .build()

    /** What the sink passes when a new stream (episode) starts. */
    private fun startStream(item: MediaItem) {
        val timeline = SinglePeriodTimeline(60_000_000, true, false, false, null, item)
        processor.flush(
            AudioProcessor.StreamMetadata.Builder().setTimeline(timeline).setPeriodUid(timeline.getUidOfPeriod(0)).build(),
        )
    }

    private fun configure(encoding: Int = C.ENCODING_PCM_16BIT, channels: Int = 2) {
        processor.configure(AudioProcessor.AudioFormat(rate, channels, encoding))
        processor.flush()
    }

    /** Runs [frames] frames of [signal] (one value per frame, same on every channel) through, 16-bit. */
    private fun run16(frames: Int, channels: Int = 2, signal: (Int) -> Float): FloatArray {
        val input = ByteBuffer.allocateDirect(frames * channels * 2).order(ByteOrder.nativeOrder())
        for (i in 0 until frames) repeat(channels) { input.putShort((signal(i) * 32767f).toInt().toShort()) }
        input.flip()
        processor.queueInput(input)
        val out = processor.output
        // Every frame in comes out: a stage that swallowed PCM would otherwise pass checks over an empty result.
        assertEquals("output bytes", frames * channels * 2, out.remaining())
        val result = FloatArray(frames)
        for (i in result.indices) {
            result[i] = out.getShort() / 32768f
            repeat(channels - 1) { out.getShort() }
        }
        return result
    }

    private fun runFloat(frames: Int, signal: (Int) -> Float): FloatArray {
        val input = ByteBuffer.allocateDirect(frames * 2 * 4).order(ByteOrder.nativeOrder())
        for (i in 0 until frames) repeat(2) { input.putFloat(signal(i)) }
        input.flip()
        processor.queueInput(input)
        val out = processor.output
        assertEquals("output bytes", frames * 2 * 4, out.remaining())
        val result = FloatArray(frames)
        for (i in result.indices) {
            result[i] = out.getFloat()
            out.getFloat()
        }
        return result
    }

    private fun db(gain: Double) = 10.0.pow(gain / 20)

    @Test
    fun aDownloadedEpisodeGetsItsGain() {
        configure()
        gains.set(7, 6f)
        startStream(item(7, file = true))
        val out = run16(rate / 2) { 0.1f }
        assertEquals("from the first sample of the episode", 0.1 * db(6.0), out[0].toDouble(), 0.002)
        assertEquals(0.1 * db(6.0), out.last().toDouble(), 0.002)
    }

    @Test
    fun aStreamGetsNone() {
        configure()
        gains.set(7, 6f)
        startStream(item(7, file = false))
        val out = run16(rate / 4) { 0.1f }
        assertTrue(out.all { abs(it - 0.1f) < 0.0005f })
    }

    @Test
    fun noMeasurementNoGain() {
        configure()
        startStream(item(8, file = true))
        val out = run16(rate / 4) { 0.1f }
        assertTrue(out.all { abs(it - 0.1f) < 0.0005f })
    }

    @Test
    fun theLimiterKeepsEverySampleUnderTheCeiling() {
        configure()
        gains.set(7, 10f)
        startStream(item(7, file = true))
        // A full-scale-ish sine boosted 10 dB would clip at 3×; the limiter holds it under −1 dBFS.
        val loud = run16(rate) { (0.7 * sin(2 * PI * 440 * it / rate)).toFloat() }
        val ceiling = LoudnessProcessor.CEILING
        assertTrue("peak ${loud.maxOf { abs(it) }}", loud.all { abs(it) <= ceiling + 1f / 32768 })
        // A quiet passage after it gets the full gain back once the limiter releases.
        val quiet = run16(rate) { 0.02f }
        assertEquals(0.02 * db(10.0), quiet.last().toDouble(), 0.002)
    }

    @Test
    fun floatOutputIsHandledToo() {
        configure(C.ENCODING_PCM_FLOAT)
        gains.set(7, 10f)
        startStream(item(7, file = true))
        val out = runFloat(rate) { (0.9 * sin(2 * PI * 300 * it / rate)).toFloat() }
        assertTrue(out.all { abs(it) <= LoudnessProcessor.CEILING + 1e-6f })
        assertTrue("boosted", out.maxOf { abs(it) } > 0.85f)
    }

    @Test
    fun aGainChangeRampsInsteadOfJumping() {
        configure()
        startStream(item(7, file = true))
        val before = run16(rate / 10) { 0.1f }
        gains.set(7, 6f)
        val out = run16(rate / 5) { 0.1f }
        val maxStep = (0.1 * db(6.0) - 0.1) / (LoudnessProcessor.RAMP_SECONDS * rate)
        val lsb = 1.0 / 32768
        // From the last sample of the buffer before the change, across the buffer boundary, then within the buffer.
        val all = floatArrayOf(before.last()) + out
        for (i in 1 until all.size) {
            val step = all[i] - all[i - 1]
            assertTrue("step at $i: $step", step <= maxStep * 1.5 + lsb && step >= -lsb)
        }
        assertTrue("still ramping halfway", out[(LoudnessProcessor.RAMP_SECONDS * rate / 2).toInt()] < 0.1 * db(6.0) - 0.01)
        assertEquals(0.1 * db(6.0), out.last().toDouble(), 0.002)
    }

    @Test
    fun switchingOffMidEpisodeRampsBackToTheUntouchedSound() {
        configure()
        gains.set(7, 6f)
        startStream(item(7, file = true))
        val before = run16(rate / 10) { 0.1f }
        // The global switch goes off (or the show is set to Off): the engine clears the episode's gain.
        gains.set(7, null)
        assertTrue("still active: no reconfiguration, no flush", processor.isActive)
        val rampFrames = (LoudnessProcessor.RAMP_SECONDS * rate).toInt()
        // Down from the boosted level, from the last sample before the change, in steps no bigger than the ramp's.
        val down = run16(2 * rampFrames) { 0.1f }
        val maxStep = (0.1 * db(6.0) - 0.1) / rampFrames
        val lsb = 1.0 / 32768
        val all = floatArrayOf(before.last()) + down
        for (i in 1 until all.size) {
            val step = all[i] - all[i - 1]
            assertTrue("step at $i: $step", step >= -(maxStep * 1.5 + lsb) && step <= lsb)
        }
        assertTrue("still ramping halfway", down[rampFrames / 2] > 0.1 + 0.01)
        assertEquals(0.1, down.last().toDouble(), lsb)
        val out = run16(rate / 2) { (0.3 * sin(2 * PI * 200 * it / rate)).toFloat() }
        // After the ramp, the samples are the input's exactly.
        for (i in out.indices) {
            val expected = ((0.3 * sin(2 * PI * 200 * i / rate)).toFloat() * 32767f).toInt() / 32768f
            assertEquals("sample $i", expected, out[i], 1f / 32768)
        }
        assertFalse("never louder than the boosted level", out.any { abs(it) > 0.3 * db(6.0) + 0.002 })
    }

    @Test
    fun switchingOffWhileTheLimiterHoldsLeavesNothingAttenuated() {
        configure()
        gains.set(7, 10f)
        startStream(item(7, file = true))
        // A loud boosted passage: the limiter is holding the gain well below the boost when the switch goes off.
        run16(rate / 2) { (0.7 * sin(2 * PI * 440 * it / rate)).toFloat() }
        gains.set(7, null)
        val rampFrames = (LoudnessProcessor.RAMP_SECONDS * rate).toInt()
        val quiet = run16(4 * rampFrames) { 0.02f }
        // Once the 50 ms ramp is over the sound is untouched: no limiter release (150 ms) still pulling it down.
        val untouched = (0.02f * 32767f).toInt() / 32768f
        for (i in rampFrames + 1 until quiet.size) assertEquals("sample $i", untouched, quiet[i], 0f)
        // And the change itself is smooth: no jump from the limited level.
        for (i in 1 until quiet.size) assertTrue("step at $i", abs(quiet[i] - quiet[i - 1]) <= 2f / 32768)
    }

    @Test
    fun theLimiterStillHoldsTheCeilingWhileTheBoostRampsDown() {
        configure()
        gains.set(7, 10f)
        startStream(item(7, file = true))
        val loud = { i: Int -> (0.95 * sin(2 * PI * 440 * i / rate)).toFloat() }
        run16(rate / 2, signal = loud)
        gains.set(7, 3f)
        val out = run16(rate / 2) { loud(it + rate / 2) }
        assertTrue("peak ${out.maxOf { abs(it) }}", out.all { abs(it) <= LoudnessProcessor.CEILING + 1f / 32768 })
    }

    @Test
    fun theNextEpisodeStartsAtItsOwnGain() {
        configure()
        gains.set(1, 6f)
        gains.set(2, -6f)
        startStream(item(1, file = true))
        run16(rate / 10) { 0.1f }
        startStream(item(2, file = true))
        val out = run16(rate / 10) { 0.1f }
        assertEquals("no ramp across episodes", 0.1 * db(-6.0), out[0].toDouble(), 0.002)
    }

    @Test
    fun aSeekKeepsTheEpisode() {
        configure()
        gains.set(7, 6f)
        startStream(item(7, file = true))
        run16(rate / 10) { 0.1f }
        processor.flush()
        val out = run16(rate / 10) { 0.1f }
        assertEquals(0.1 * db(6.0), out[0].toDouble(), 0.002)
    }

    @Test
    fun otherEncodingsAreLeftAlone() {
        processor.configure(AudioProcessor.AudioFormat(rate, 2, C.ENCODING_PCM_24BIT))
        processor.flush()
        assertFalse(processor.isActive)
    }
}
