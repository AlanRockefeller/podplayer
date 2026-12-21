/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.jobs.audio

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import us.dikarya.podplayer.core.jobs.TestAudio

/**
 * The M2-S2 spike's JVM numbers (PROGRESS): extractor throughput, the BS.1770 meter and the 16 kHz resampler, as
 * multiples of real time on the build machine. Not a test of anything, so `check` skips it; run it by hand with
 * `PODPLAYER_SPIKE=1 ./gradlew :core:jobs:testDebugUnitTest --tests '*PcmSpikeTest' -i`. Codec speed can't be
 * measured here (Robolectric's MediaCodec is a stand-in): that is the owner's phone check.
 */
@RunWith(AndroidJUnit4::class)
class PcmSpikeTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun times(audioSeconds: Double, nanos: Long) = "%.0f× real time (%.2f s for %.0f min of audio)".format(audioSeconds / (nanos / 1e9), nanos / 1e9, audioSeconds / 60)

    @Test
    fun spike() {
        assumeTrue(System.getenv("PODPLAYER_SPIKE") == "1")
        // One hour of 128 kbit/s MP3 frames (57 MB): the extractor's work, samples queued for a decoder that takes them.
        val frames = 3600 * 44_100 / 1152
        val mp3 = File(tmp.root, "hour.mp3").apply { writeBytes(TestAudio.mp3(frames)) }
        val swallow = PcmDecoders { _, _ ->
            object : PcmDecoder {
                override val name = "swallow"
                private var end = false

                override fun queueInput(data: ByteArray, size: Int, timeUs: Long) = true

                override fun queueEndOfStream(): Boolean {
                    end = true
                    return true
                }

                override fun drain(out: (java.nio.ByteBuffer, PcmFormat, Long) -> Unit) = if (end) PcmDecoder.DRAINED_END else 0

                override fun release() = Unit
            }
        }
        repeat(2) {
            val t0 = System.nanoTime()
            val r = PcmReader(decoders = swallow).read(mp3, object : PcmSink {
                override fun format(sampleRate: Int, channels: Int) = Unit

                override fun pcm(samples: FloatArray, frames: Int) = Unit
            })
            println("SPIKE extractor (MP3, 1 h, run ${it + 1}): ${times(3600.0, System.nanoTime() - t0)} $r")
        }
        // Ten minutes of 44.1 kHz stereo as a 16-bit WAV: extractor + PCM conversion + meter + 16 kHz tap together.
        val wav = File(tmp.root, "ten.wav").apply { writeBytes(TestWav.build(44_100, 2, TestSignals.sine(44_100, 2, 600.0, -20.0))) }
        repeat(2) {
            var meter: LoudnessMeter? = null
            var tapped = 0L
            val t0 = System.nanoTime()
            PcmReader().read(wav, MonoTap(object : PcmSink {
                override fun format(sampleRate: Int, channels: Int) {
                    meter = LoudnessMeter(sampleRate, channels)
                }

                override fun pcm(samples: FloatArray, frames: Int) = meter!!.add(samples, frames)
            }) { _, n -> tapped += n })
            println("SPIKE WAV read + meter + 16 kHz tap (10 min, run ${it + 1}): ${times(600.0, System.nanoTime() - t0)} lufs=${meter?.integratedLufs()} tapped=$tapped")
        }
        repeat(2) {
            var meter: LoudnessMeter? = null
            val t0 = System.nanoTime()
            PcmReader().read(wav, object : PcmSink {
                override fun format(sampleRate: Int, channels: Int) {
                    meter = LoudnessMeter(sampleRate, channels)
                }

                override fun pcm(samples: FloatArray, frames: Int) = meter!!.add(samples, frames)
            })
            println("SPIKE WAV read + meter, no tap (10 min, run ${it + 1}): ${times(600.0, System.nanoTime() - t0)}")
        }
        // The meter and the resampler alone on 10 minutes of 44.1 kHz stereo floats in 4,096-frame blocks.
        val block = TestSignals.sine(44_100, 2, 4096 / 44_100.0, -20.0)
        val blocks = 600 * 44_100 / 4096
        repeat(2) {
            val meter = LoudnessMeter(44_100, 2)
            var t0 = System.nanoTime()
            repeat(blocks) { meter.add(block, 4096) }
            println("SPIKE meter alone (10 min stereo 44.1 kHz): ${times(600.0, System.nanoTime() - t0)}")
            val resampler = MonoResampler(44_100, 2)
            t0 = System.nanoTime()
            repeat(blocks) { resampler.add(block, 4096) { _, _ -> } }
            println("SPIKE resampler alone (10 min stereo 44.1 kHz to 16 kHz mono): ${times(600.0, System.nanoTime() - t0)}")
        }
    }
}
