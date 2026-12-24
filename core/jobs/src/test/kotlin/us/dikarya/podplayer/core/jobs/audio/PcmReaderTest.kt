/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.jobs.audio

import android.media.MediaFormat
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.shadows.MediaCodecInfoBuilder
import org.robolectric.shadows.ShadowMediaCodec
import org.robolectric.shadows.ShadowMediaCodecList
import us.dikarya.podplayer.core.jobs.TestAudio
import us.dikarya.podplayer.core.jobs.chapters.TestAdts
import us.dikarya.podplayer.core.model.DecodeProblem

/**
 * M2-S2: `PcmReader` turns a downloaded file into float PCM with Media3's JVM extractors and the platform's codecs.
 * WAV runs end to end here (no codec needed). Compressed formats run against Robolectric's stand-in codec, which
 * tests the plumbing (formats, end of stream, limits, failures), not real decoding: that is the owner's phone check.
 */
@OptIn(markerClass = [UnstableApi::class])
@RunWith(AndroidJUnit4::class)
class PcmReaderTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private class Collect : PcmSink {
        val formats = mutableListOf<Pair<Int, Int>>()
        val samples = ArrayList<Float>()
        var ended = false

        override fun format(sampleRate: Int, channels: Int) {
            formats += sampleRate to channels
        }

        override fun pcm(samples: FloatArray, frames: Int) {
            val channels = formats.last().second
            for (i in 0 until frames * channels) this.samples += samples[i]
        }

        override fun end() {
            ended = true
        }
    }

    private fun fileOf(bytes: ByteArray): File = tmp.newFile().apply { writeBytes(bytes) }

    private fun done(result: PcmResult): PcmResult.Done = result as? PcmResult.Done ?: throw AssertionError("expected PCM, got $result")

    private fun problem(result: PcmResult): DecodeProblem = (result as? PcmResult.Failed)?.problem ?: throw AssertionError("expected a failure, got $result")

    @Before
    fun clearCodecs() {
        ShadowMediaCodecList.reset()
        ShadowMediaCodec.clearCodecs()
        MediaCodecUtil.clearDecoderInfoCache()
    }

    @After
    fun clearCodecsAfter() = clearCodecs()

    /**
     * A stand-in MP3 decoder: every frame in becomes 1,152 stereo frames of 16-bit PCM at [value], or at the frame's
     * number ([TestAudio.numberedMp3]) when [numbered].
     */
    private fun fakeMp3Decoder(value: Short = 8192, fail: Boolean = false, numbered: Boolean = false, inputBytes: Int = 64 * 1024) {
        fakeDecoder("test.mp3.decoder", "audio/mpeg", inputBytes) { input, output ->
            if (fail) throw IllegalStateException("decoder broke")
            // One buffer may hold several whole frames, as a real MP3 decoder accepts.
            while (input.remaining() > 0) {
                val sample = if (numbered) input.order(ByteOrder.BIG_ENDIAN).getShort(input.position() + TestAudio.FRAME_NUMBER_AT) else value
                input.position(minOf(input.position() + MP3_FRAME_BYTES, input.limit()))
                output.order(ByteOrder.LITTLE_ENDIAN)
                repeat(1152 * 2) { output.putShort(sample) }
            }
        }
    }

    /** The size of every buffer the stand-in decoder was given (its end of stream left out). */
    private val inputSizes = ArrayList<Int>()

    private fun fakeDecoder(name: String, mime: String, inputBytes: Int, decode: (ByteBuffer, ByteBuffer) -> Unit) {
        val caps = MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
            .setMediaFormat(MediaFormat().apply { setString(MediaFormat.KEY_MIME, mime) })
            .build()
        ShadowMediaCodecList.addCodec(MediaCodecInfoBuilder.newBuilder().setName(name).setIsEncoder(false).setCapabilities(caps).build())
        ShadowMediaCodec.addDecoder(
            name,
            ShadowMediaCodec.CodecConfig(inputBytes, 512 * 1024) { input, output ->
                if (input.remaining() > 0) inputSizes += input.remaining()
                decode(input, output)
            },
        )
    }

    @Test
    fun aWavFileComesOutAsTheSameSamples() {
        val signal = TestSignals.sine(44_100, 2, 1.0, -6.0, invert = setOf(1))
        val sink = Collect()
        val result = done(PcmReader().read(fileOf(TestWav.build(44_100, 2, signal)), sink))
        assertEquals(listOf(44_100 to 2), sink.formats)
        assertEquals(44_100L, result.frames)
        assertEquals(1000L, result.durationMs)
        assertEquals(signal.size, sink.samples.size)
        for (i in signal.indices) assertEquals(signal[i], sink.samples[i], 1f / 16_000)
        assertTrue(sink.ended)
    }

    @Test
    fun everyPcmEncodingIsRead() {
        val signal = TestSignals.sine(48_000, 1, 1.0, -6.0)
        for (encoding in TestWav.Encoding.entries) {
            val sink = Collect()
            val result = done(PcmReader().read(fileOf(TestWav.build(48_000, 1, signal, encoding)), sink))
            assertEquals("$encoding", 48_000L, result.frames)
            val tolerance = if (encoding == TestWav.Encoding.U8) 1f / 64 else 1f / 16_000
            for (i in signal.indices step 97) assertEquals("$encoding sample $i", signal[i], sink.samples[i], tolerance)
        }
    }

    @Test
    fun surroundKeepsItsChannels() {
        val tone = TestSignals.sine(48_000, 1, 1.0, -6.0)
        val six = FloatArray(tone.size * 6)
        for (i in tone.indices) six[i * 6 + 4] = tone[i]
        val sink = Collect()
        done(PcmReader().read(fileOf(TestWav.build(48_000, 6, six)), sink))
        assertEquals(listOf(48_000 to 6), sink.formats)
        for (i in 0 until tone.size step 101) {
            assertEquals(tone[i], sink.samples[i * 6 + 4], 1f / 16_000)
            assertEquals(0f, sink.samples[i * 6], 0f)
        }
    }

    @Test
    fun aWavIntoTheMeterMeasuresTheReferenceLevel() {
        // End to end: extractor, PCM conversion, BS.1770 meter. Tech 3341 case 1 at 44.1 kHz, as a 16-bit file.
        val file = fileOf(TestWav.build(44_100, 2, TestSignals.sine(44_100, 2, 20.0, -23.0)))
        var meter: LoudnessMeter? = null
        val sink = object : PcmSink {
            override fun format(sampleRate: Int, channels: Int) {
                meter = meter?.apply { reconfigure(sampleRate, channels) } ?: LoudnessMeter(sampleRate, channels)
            }

            override fun pcm(samples: FloatArray, frames: Int) = meter!!.add(samples, frames)
        }
        done(PcmReader().read(file, sink))
        assertEquals(-23.0, meter!!.integratedLufs()!!, 0.1)
    }

    @Test
    fun theSixteenKilohertzMonoTapFollowsTheSamePcm() {
        val file = fileOf(TestWav.build(44_100, 2, TestSignals.sine(44_100, 2, 2.0, -6.0)))
        var count = 0
        val both = Collect()
        val tap = MonoTap(both) { _, n -> count += n }
        done(PcmReader().read(file, tap))
        assertEquals(32_000.0, count.toDouble(), 2.0)
        assertEquals(88_200 * 2, both.samples.size)
    }

    @Test
    fun aCompressedFileGoesThroughThePlatformDecoder() {
        fakeMp3Decoder()
        val sink = Collect()
        val result = done(PcmReader().read(fileOf(TestAudio.mp3(400)), sink))
        assertEquals("test.mp3.decoder", result.decoder)
        assertEquals(listOf(44_100 to 2), sink.formats)
        assertEquals(400L * 1152, result.frames)
        assertTrue(sink.samples.all { abs(it - 0.25f) < 1e-4f })
        assertTrue(sink.ended)
    }

    /**
     * Phone check, 2026-12-23: an MP3 with a 248 KB cover picture in its ID3 tag was logged as silent. The extractor
     * that recognised the file was given a new input from byte 0, though after sniffing it expects to carry on past the
     * tag: it looked for audio in the first 128 KiB only, and took the tag for audio in the times of a file with a
     * smaller one.
     */
    @Test
    fun anMp3BehindACoverPictureIsReadWholeAndOnTime() {
        fakeMp3Decoder(numbered = true)
        for (tagBytes in listOf(1_000, 100_000, 300_000)) {
            val file = fileOf(TestAudio.id3WithPicture(tagBytes) + TestAudio.numberedMp3(400))
            val sink = Collect()
            assertEquals("a tag of $tagBytes bytes", 400L * 1152, done(PcmReader().read(file, sink)).frames)
            assertEquals(0, sampleIndex(sink.samples.first()))
            assertEquals(399, sampleIndex(sink.samples.last()))
            val times = Times()
            done(PcmReader().read(file, times))
            assertEquals("a tag of $tagBytes bytes", 0.0, times.timeOf(0), 1.0)
        }
    }

    @Test
    fun aWindowOfAnMp3BehindACoverPictureHoldsTheAudioAtThatTime() {
        fakeMp3Decoder(numbered = true)
        for (tagBytes in listOf(1_000, 100_000, 300_000)) {
            val sink = Collect()
            val file = fileOf(TestAudio.id3WithPicture(tagBytes) + TestAudio.numberedMp3(800))
            val result = done(PcmReader().read(file, sink, startUs = 12_000_000, endUs = 13_000_000))
            assertEquals("a tag of $tagBytes bytes", 12_000_000.0, result.startUs.toDouble(), 30_000.0)
            // 12 s in at 26.12 ms a frame.
            assertEquals("a tag of $tagBytes bytes", 459.0, sampleIndex(sink.samples.first()).toDouble(), 1.0)
            assertEquals(44_100.0, sink.samples.size / 2.0, 1_152.0)
        }
    }

    /**
     * Phone check, 2026-12-23: loudness ran at 14× real time and a sound search took 186 s of CPU per hour of audio,
     * because every 26 ms MP3 frame made its own round trip to the codec.
     */
    @Test
    fun mp3FramesGoToTheDecoderSeveralAtATime() {
        fakeMp3Decoder(numbered = true)
        val sink = Collect()
        assertEquals(400L * 1152, done(PcmReader().read(fileOf(TestAudio.numberedMp3(400)), sink)).frames)
        assertEquals("every frame, once", 400 * MP3_FRAME_BYTES, inputSizes.sum())
        assertTrue("${inputSizes.size} buffers for 400 frames", inputSizes.size <= 400 / 7)
        for (frame in 0 until 400) assertEquals("frame $frame", frame, sampleIndex(sink.samples[frame * 1152 * 2]))
    }

    @Test
    fun joinedFramesNeverOutgrowTheDecodersBuffer() {
        fakeMp3Decoder(numbered = true, inputBytes = 1_000)
        val sink = Collect()
        assertEquals(50L * 1152, done(PcmReader().read(fileOf(TestAudio.numberedMp3(50)), sink)).frames)
        assertEquals("never more than two frames", 2 * MP3_FRAME_BYTES, inputSizes.max())
        for (frame in 0 until 50) assertEquals("frame $frame", frame, sampleIndex(sink.samples[frame * 1152 * 2]))
    }

    private val mp3Format = Format.Builder().setSampleMimeType("audio/mpeg").setChannelCount(2).setSampleRate(44_100).build()

    /** Offers [frames] MP3 frames at [times] to the platform decoder and returns the time of each buffer that came out. */
    private fun outputTimes(times: List<Long>, frame: ByteArray = TestAudio.mp3(1)): List<Long> {
        val decoder = PcmDecoders.Platform.create(mp3Format, 64 * 1024)!!
        val out = ArrayList<Long>()
        fun drain() = decoder.drain { pcm, _, timeUs -> if (pcm.hasRemaining()) out += timeUs }
        for (t in times) while (!decoder.queueInput(frame, frame.size, t)) drain()
        while (!decoder.queueEndOfStream()) drain()
        do {
            val drained = drain()
        } while (drained and PcmDecoder.DRAINED_END == 0)
        decoder.release()
        return out
    }

    /** The time of MP3 frame [n] at 44.1 kHz. */
    private fun frameTime(n: Int): Long = n * 1152L * 1_000_000 / 44_100

    @Test
    fun aGapInTheTimestampsIsNeverInsideOneBuffer() {
        fakeMp3Decoder()
        // The first four go alone; then four, a jump to 5 s, three more, then one that goes back in time.
        val gapped = List(8, ::frameTime) + List(3) { 5_000_000 + frameTime(it) } + 1_000_000L
        assertEquals(List(5, ::frameTime) + listOf(5_000_000L, 1_000_000L), outputTimes(gapped))
        assertEquals(listOf(1, 1, 1, 1, 4, 3, 1), inputSizes.map { it / MP3_FRAME_BYTES })
        // Matroska's whole milliseconds are jitter, not gaps.
        inputSizes.clear()
        assertEquals(5, outputTimes(List(9) { frameTime(it) / 1000 * 1000 }).size)
        // What doesn't start like an MP3 frame has no known length: it goes alone.
        inputSizes.clear()
        assertEquals(9, outputTimes(List(9, ::frameTime), ByteArray(MP3_FRAME_BYTES)).size)
    }

    /**
     * Steps too small to be a gap by themselves (CodeRabbit, PR 41). The converter counts them together, from the first
     * audio that comes out, so each frame that doesn't follow closely must keep its own time.
     */
    @Test
    fun framesThatDontFollowCloselyAreNotJoined() {
        fakeMp3Decoder()
        val frame = TestAudio.mp3(1).copyOf(384).also { it[2] = 0x94.toByte() } // 48 kHz: 24 ms a frame
        val cases = listOf(
            // Two steps of 9 ms: a gap of 18 ms at the second.
            listOf(0L, 24_000, 48_000, 72_000, 105_000, 138_000),
            // The same with the audio starting at 5 ms: a gap of 15 ms at the last.
            listOf(5_000L, 29_000, 53_000, 77_000, 107_000, 140_000),
            // A decoder that holds its first frame back starts at 15 ms, not 0: a gap of 14 ms at the last.
            listOf(0L, 15_000, 48_000, 72_000, 96_000, 125_000),
            // The last is only 2 ms off, but makes it 11 ms in all (Codex, PR 41).
            listOf(0L, 24_000, 48_000, 72_000, 105_000, 131_000),
        )
        for (times in cases) assertEquals(times, outputTimes(times, frame))
    }

    /** Where [PcmConverter] puts each MP3 frame of buffers with these times and numbers of frames. */
    private fun placed(buffers: List<Pair<Long, Int>>): List<Long> {
        val starts = ArrayList<Long>()
        val converter = PcmConverter(1_152, onFormat = {}, onBlock = { _, _, startUs -> starts += startUs })
        for ((timeUs, frames) in buffers) {
            converter.accept(ByteBuffer.allocate(frames * 1_152 * 4), PcmFormat(44_100, 2, C.ENCODING_PCM_16BIT), timeUs)
        }
        converter.flush()
        return starts
    }

    @Test
    fun joiningNeverMovesAFrameWhateverTheTimestamps() {
        fakeMp3Decoder()
        val random = Random(41)
        repeat(200) { round ->
            var at = random.nextLong(50_000)
            val times = List(60) {
                at += frameTime(1) + when (random.nextInt(12)) {
                    0, 1, 2 -> random.nextLong(-9_000, 9_000)
                    3 -> random.nextLong(-1_000, 1_000)
                    4 -> if (random.nextInt(4) == 0) random.nextLong(-2_000_000, 2_000_000) else 0
                    else -> 0
                }
                at.coerceAtLeast(0).also { at = it }
            }
            inputSizes.clear()
            val joined = outputTimes(times).zip(inputSizes.map { it / MP3_FRAME_BYTES })
            assertEquals(60, joined.sumOf { it.second })
            // The decoder gives audio for every frame, or holds its first one back.
            for (held in 0..1) {
                val expected = placed(times.drop(held).map { it to 1 })
                val actual = placed(joined.drop(held))
                for ((n, pair) in expected.zip(actual).withIndex()) {
                    assertEquals("round $round, $held held back, frame $n of $times", pair.first.toDouble(), pair.second.toDouble(), 20.0)
                }
            }
        }
    }

    /**
     * A real decoder gives nothing for its first frame (the next one completes it). Were that frame joined with others,
     * their audio would come out under its time, about 45 ms early on the phone.
     */
    @Test
    fun aDecoderThatHoldsItsFirstFrameBackKeepsItsTimes() {
        var seen = 0
        fakeDecoder("test.mp3.decoder", "audio/mpeg", 64 * 1024) { input, output ->
            output.order(ByteOrder.LITTLE_ENDIAN)
            while (input.hasRemaining()) {
                val number = input.order(ByteOrder.BIG_ENDIAN).getShort(input.position() + TestAudio.FRAME_NUMBER_AT)
                input.position(input.position() + MP3_FRAME_BYTES)
                if (seen++ > 0) repeat(1152 * 2) { output.putShort(number) }
            }
        }
        val times = Times()
        assertEquals(99L * 1152, done(PcmReader().read(fileOf(TestAudio.numberedMp3(100)), times)).frames)
        for (k in 0 until 99) assertEquals("frame ${k + 1}", frameTime(k + 1).toDouble(), times.timeOf(k * 1152L), 100.0)
    }

    @Test
    fun otherFormatsKeepOneSampleABuffer() {
        // Raw AAC frames don't say where they end, so a decoder couldn't take two apart.
        fakeDecoder("test.aac.decoder", "audio/mp4a-latm", 64 * 1024) { input, output ->
            if (input.hasRemaining()) {
                input.position(input.limit())
                output.order(ByteOrder.LITTLE_ENDIAN)
                repeat(1024 * 2) { output.putShort(8192) }
            }
        }
        val frames = done(PcmReader().read(fileOf(TestAdts.aac(200)), Collect())).frames
        assertEquals(200L * 1024, frames)
        assertEquals(200, inputSizes.size)
    }

    @Test
    fun theDecoderIsNotAskedForOutputAfterEveryFrame() {
        var asked = 0
        val counting = PcmDecoders { _, _ ->
            object : PcmDecoder {
                override val name = "counting"
                private var waiting = 0
                private var end = false

                override fun queueInput(data: ByteArray, size: Int, timeUs: Long) = true.also { waiting++ }

                override fun queueEndOfStream(): Boolean = true.also { end = true }

                override fun drain(out: (ByteBuffer, PcmFormat, Long) -> Unit): Int {
                    asked++
                    val pcm = ByteBuffer.allocate(waiting * 1152 * 4)
                    waiting = 0
                    out(pcm, PcmFormat(44_100, 2, C.ENCODING_PCM_16BIT), 0)
                    return PcmDecoder.DRAINED_SOME or if (end) PcmDecoder.DRAINED_END else 0
                }

                override fun release() = Unit
            }
        }
        assertEquals(1_000L * 1152, done(PcmReader(decoders = counting).read(fileOf(TestAudio.mp3(1_000)), Collect())).frames)
        assertTrue("asked $asked times for 1,000 frames", asked <= 1_000 / 16)
    }

    @Test
    fun aFileThatGivesNoAudioIsAFailureNotSilence() {
        // Nothing for the decoder: a WAV with a header and no samples.
        val empty = Collect()
        assertEquals(DecodeProblem.Unrecognized, problem(PcmReader().read(fileOf(TestWav.build(8_000, 1, FloatArray(0))), empty)))
        assertTrue(!empty.ended)
        // A decoder that takes every frame and gives nothing back.
        val swallows = PcmDecoders { _, _ ->
            object : PcmDecoder {
                override val name = "swallows"
                private var end = false

                override fun queueInput(data: ByteArray, size: Int, timeUs: Long) = true

                override fun queueEndOfStream(): Boolean = true.also { end = true }

                override fun drain(out: (ByteBuffer, PcmFormat, Long) -> Unit): Int = if (end) PcmDecoder.DRAINED_END else 0

                override fun release() = Unit
            }
        }
        assertEquals(DecodeProblem.DecoderFailed, problem(PcmReader(decoders = swallows).read(fileOf(TestAudio.mp3(50)), Collect())))
        // Real silence is still audio.
        assertEquals(8_000L, done(PcmReader().read(fileOf(TestWav.build(8_000, 1, FloatArray(8_000))), Collect())).frames)
    }

    @Test
    fun aFormatWithNoDecoderIsTyped() {
        assertEquals(DecodeProblem.NoDecoder, problem(PcmReader().read(fileOf(TestAdts.aac(200)), Collect())))
    }

    @Test
    fun aDecoderThatFailsIsTyped() {
        fakeMp3Decoder(fail = true)
        assertEquals(DecodeProblem.DecoderFailed, problem(PcmReader().read(fileOf(TestAudio.mp3(50)), Collect())))
    }

    @Test
    fun junkIsTyped() {
        val reader = PcmReader()
        assertEquals(DecodeProblem.Unrecognized, problem(reader.read(fileOf(Random(7).nextBytes(64 * 1024)), Collect())))
        assertEquals(DecodeProblem.Unrecognized, problem(reader.read(fileOf(ByteArray(0)), Collect())))
        assertEquals(DecodeProblem.Unreadable, problem(reader.read(File(tmp.root, "missing.mp3"), Collect())))
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + ByteArray(64)
        val pngProblem = problem(reader.read(fileOf(png), Collect()))
        assertTrue("$pngProblem", pngProblem == DecodeProblem.NotAudio || pngProblem == DecodeProblem.Unrecognized)
    }

    @Test
    fun aWavWithAnAbsurdHeaderIsTyped() {
        val b = ByteBuffer.wrap(TestWav.build(44_100, 2, FloatArray(2_000))).order(ByteOrder.LITTLE_ENDIAN)
        b.putShort(22, 300.toShort())
        assertTrue(PcmReader().read(fileOf(b.array()), Collect()) is PcmResult.Failed)
        val c = ByteBuffer.wrap(TestWav.build(44_100, 2, FloatArray(2_000))).order(ByteOrder.LITTLE_ENDIAN)
        c.putInt(24, 0)
        assertTrue(PcmReader().read(fileOf(c.array()), Collect()) is PcmResult.Failed)
    }

    @Test
    fun aTruncatedFileGivesWhatItHas() {
        val signal = TestSignals.sine(8_000, 1, 1.0, -6.0)
        val wav = TestWav.build(8_000, 1, signal, declaredDataBytes = signal.size * 2 * 10)
        assertEquals(8_000L, done(PcmReader().read(fileOf(wav), Collect())).frames)
        fakeMp3Decoder()
        val mp3 = TestAudio.mp3(100)
        val cut = mp3.copyOf(mp3.size - 200)
        val frames = done(PcmReader().read(fileOf(cut), Collect())).frames
        assertTrue("$frames", frames in 98L * 1152..100L * 1152)
    }

    @Test
    fun theByteLimitHolds() {
        val file = fileOf(TestWav.build(8_000, 1, FloatArray(80_000)))
        assertEquals(DecodeProblem.TooLarge, problem(PcmReader(PcmLimits(maxBytes = 10_000)).read(file, Collect())))
    }

    @Test
    fun oneSampleLargerThanTheLimitIsRefused() {
        fakeMp3Decoder()
        assertEquals(DecodeProblem.TooLarge, problem(PcmReader(PcmLimits(maxSampleBytes = 100)).read(fileOf(TestAudio.mp3(20)), Collect())))
    }

    @Test
    fun theDecodedDurationLimitHolds() {
        val sink = Collect()
        val file = fileOf(TestWav.build(8_000, 1, FloatArray(80_000)))
        assertEquals(DecodeProblem.TooLong, problem(PcmReader(PcmLimits(maxDurationUs = 2_000_000)).read(file, sink)))
        val got = sink.samples.size
        assertTrue("stopped near the limit: ${got}", got <= 16_000 + PcmReader.BLOCK_FRAMES)
        assertTrue(!sink.ended)
    }

    @Test
    fun theTimeLimitHolds() {
        var now = 0L
        val reader = PcmReader(PcmLimits(timeLimit = 5.seconds), nanoTime = { now.also { now += 1_000_000_000L } })
        assertEquals(DecodeProblem.TooSlow, problem(reader.read(fileOf(TestWav.build(8_000, 1, FloatArray(80_000))), Collect())))
    }

    @Test
    fun cancellingStopsIt() {
        val file = fileOf(TestWav.build(8_000, 1, FloatArray(80_000)))
        assertEquals(DecodeProblem.Cancelled, problem(PcmReader().read(file, Collect(), cancelled = { true })))
    }

    @Test
    fun aLacedMatroskaBlockIsReadWhole() {
        // Media3 commits every frame of a laced block in one extractor read; a small one is ordinary input.
        val sink = Collect()
        val result = done(PcmReader(PcmLimits(maxQueuedBytes = 16 * 1024)).read(fileOf(TestMkv.lacedPcm(frames = 4, frameBytes = 1000)), sink))
        assertEquals("raw", result.decoder)
        assertEquals(2_000L, result.frames)
        for (i in 0 until 2_000) assertEquals("sample $i", i / 32768f, sink.samples[i], 0f)
        // So is a big one within the default limits: 200 frames of 1,000 bytes.
        assertEquals(100_000L, done(PcmReader().read(fileOf(TestMkv.lacedPcm(frames = 200, frameBytes = 1000)), Collect())).frames)
    }

    @Test
    fun oneExtractorReadCantQueueMoreThanTheLimit() {
        // Hostile: one laced block of 200 frames, each well under the per-sample limit, adds 200 KB in a single read
        // (scaled down from 256 frames of 1 MiB). The queue's byte limit holds inside that read.
        val bytes = TestMkv.lacedPcm(frames = 200, frameBytes = 1000)
        val reader = PcmReader(PcmLimits(maxQueuedBytes = 16 * 1024))
        assertEquals(DecodeProblem.TooLarge, problem(reader.read(fileOf(bytes), Collect())))
        // And its sample-count limit: 200 tiny frames against a limit of 16.
        val tiny = TestMkv.lacedPcm(frames = 200, frameBytes = 2)
        assertEquals(DecodeProblem.TooLarge, problem(PcmReader(PcmLimits(maxQueuedSamples = 16)).read(fileOf(tiny), Collect())))
    }

    @Test
    fun theDurationLimitHoldsForCompressedAudioToo() {
        // The limit is hit inside the codec's output callback: it must come out as TooLong, not as a codec failure.
        fakeMp3Decoder()
        val sink = Collect()
        val result = PcmReader(PcmLimits(maxDurationUs = 2_000_000)).read(fileOf(TestAudio.mp3(400)), sink)
        assertEquals(DecodeProblem.TooLong, problem(result))
        assertTrue(!sink.ended)
    }

    /**
     * What is read ahead of the extractors counts too (CodeRabbit, PR 41): each one that sniffs takes a few bytes, but
     * starts the file again.
     */
    @Test
    fun theByteLimitCountsWhatIsReadFromTheFile() {
        val junk = ByteArray(60_000)
        assertEquals(DecodeProblem.Unrecognized, problem(PcmReader().read(fileOf(junk), Collect())))
        val limits = PcmLimits(maxBytes = junk.size * 4L)
        assertEquals(DecodeProblem.TooLarge, problem(PcmReader(limits).read(fileOf(junk), Collect())))
    }

    @Test
    fun theByteLimitHoldsWhileSniffing() {
        // Each extractor sniffs from the start, and every byte read counts: the limit is reached before any
        // extractor recognises this junk, and that is TooLarge, not Unrecognized.
        val junk = Random(3).nextBytes(1024)
        assertEquals(DecodeProblem.TooLarge, problem(PcmReader(PcmLimits(maxBytes = 1024)).read(fileOf(junk), Collect())))
    }

    @Test
    fun theStatsAreFilledIn() {
        val result = done(PcmReader().read(fileOf(TestWav.build(8_000, 1, FloatArray(8_000))), Collect()))
        assertEquals(8_000, result.sampleRate)
        assertEquals(1, result.channels)
        assertTrue(result.bytesRead >= 16_000)
        assertTrue(result.wallMs >= 0 && result.peakHeapBytes >= 0)
        assertEquals("raw", result.decoder)
    }

    /** M2-S6: 8 kHz mono 16-bit whose sample n holds n % 30,000, so a sample tells where in the file it came from. */
    private fun countingWav(seconds: Int): ByteArray =
        TestWav.build(8_000, 1, FloatArray(8_000 * seconds) { (it % 30_000) / 32_767f })

    private fun sampleIndex(value: Float): Int = Math.round(value * 32_768f)

    @Test
    fun aWindowGivesOnlyThatPartFromItsStart() {
        val bytes = countingWav(20)
        val sink = Collect()
        val result = done(PcmReader().read(fileOf(bytes), sink, startUs = 12_500_000, endUs = 14_500_000))
        assertEquals(16_000.0, sink.samples.size.toDouble(), 1.0)
        assertEquals(100_000 % 30_000, sampleIndex(sink.samples.first()))
        assertEquals(((116_000 - 1) % 30_000).toDouble(), sampleIndex(sink.samples.last()).toDouble(), 1.0)
        assertEquals(12_500_000.0, result.startUs.toDouble(), 125.0)
        assertTrue(sink.ended)
        // It seeked: most of the file before the window was never read.
        assertTrue("read ${result.bytesRead} of ${bytes.size}", result.bytesRead < bytes.size * 0.4)
    }

    @Test
    fun aWindowOverTheEndGivesWhatThereIs() {
        val sink = Collect()
        val result = done(PcmReader().read(fileOf(countingWav(5)), sink, startUs = 4_000_000, endUs = 9_000_000))
        assertEquals(8_000, sink.samples.size)
        assertEquals(32_000 % 30_000, sampleIndex(sink.samples.first()))
        assertEquals(4_000_000.0, result.startUs.toDouble(), 125.0)
        val none = Collect()
        done(PcmReader().read(fileOf(countingWav(5)), none, startUs = 6_000_000, endUs = 9_000_000))
        assertEquals(0, none.samples.size)
    }

    @Test
    fun aFileWithoutASeekMapIsDecodedFromTheStartAndCut() {
        // One Matroska cluster and no cues: not seekable. Sample n of the file is n % 32,000, at 8 kHz.
        val sink = Collect()
        val result = done(PcmReader().read(fileOf(TestMkv.lacedPcm(200, 800)), sink, startUs = 3_000_000, endUs = 5_000_000))
        assertEquals(16_000, sink.samples.size)
        assertEquals(24_000, sampleIndex(sink.samples.first()))
        assertEquals(3_000_000.0, result.startUs.toDouble(), 125.0)
    }

    /**
     * M2-S6 review (CodeRabbit, PR 36): 8 kHz mono in two 2 s clusters, at 0 s and at 10 s, nothing between them. Sample
     * values count up across both (the first cluster holds 0 to 15,999, the second 16,000 to 31,999).
     */
    private fun gappedMkv(): ByteArray = TestMkv.clusteredPcm(
        8_000,
        listOf(
            TestMkv.Cluster(0, FloatArray(16_000) { it / 32_767f }),
            TestMkv.Cluster(10_000, FloatArray(16_000) { (16_000 + it) / 32_767f }),
        ),
    )

    @Test
    fun aGapBetweenTimestampsMovesTheWindowWithIt() {
        // The window's times are the file's times, as the player shows them: decoded audio has no gap, the file does.
        val sink = Collect()
        val result = done(PcmReader().read(fileOf(gappedMkv()), sink, startUs = 2_000_000, endUs = 12_000_000))
        assertEquals(16_000, sink.samples.size)
        assertEquals(16_000, sampleIndex(sink.samples.first()))
        assertEquals("the audio found starts where the second cluster does", 10_000_000.0, result.startUs.toDouble(), 125.0)
        // A window starting inside the gap gets the second cluster from its start, and only as far as the window goes.
        val inGap = Collect()
        val second = done(PcmReader().read(fileOf(gappedMkv()), inGap, startUs = 9_500_000, endUs = 11_000_000))
        assertEquals(8_000, inGap.samples.size)
        assertEquals(16_000, sampleIndex(inGap.samples.first()))
        assertEquals(10_000_000.0, second.startUs.toDouble(), 125.0)
        // Nothing in the gap itself.
        val none = Collect()
        done(PcmReader().read(fileOf(gappedMkv()), none, startUs = 3_000_000, endUs = 9_000_000))
        assertEquals(0, none.samples.size)
    }

    /** Every block's file time and length, as the reader hands them over. */
    private class Times : PcmSink {
        var rate = 0
        val blocks = ArrayList<Pair<Long, Int>>()

        override fun format(sampleRate: Int, channels: Int) {
            rate = sampleRate
        }

        override fun pcm(samples: FloatArray, frames: Int) = throw AssertionError("the reader gives every block its time")

        override fun pcm(samples: FloatArray, frames: Int, startUs: Long) {
            blocks += startUs to frames
        }

        /** The file time of decoded frame [k]. */
        fun timeOf(k: Long): Double {
            var first = 0L
            for ((start, n) in blocks) {
                if (k < first + n) return start + (k - first) * 1_000_000.0 / rate
                first += n
            }
            throw AssertionError("frame $k is past the end")
        }

        /** Each block starts at or after the end of the one before (a microsecond of rounding allowed). */
        fun assertForwardOnly() {
            for (i in 1 until blocks.size) {
                val (start, n) = blocks[i - 1]
                assertTrue("block $i at ${blocks[i].first} starts before block ${i - 1} ends", blocks[i].first >= start + n * 1_000_000.0 / rate - 1)
            }
        }
    }

    @Test
    fun everyBlockCarriesItsTimeInTheFile() {
        val times = Times()
        assertEquals(32_000L, done(PcmReader().read(fileOf(gappedMkv()), times)).frames)
        times.assertForwardOnly()
        assertEquals(0.0, times.timeOf(0), 0.0)
        assertEquals(1_999_875.0, times.timeOf(15_999), 1.0)
        assertEquals("the second cluster's first sample", 10_000_000.0, times.timeOf(16_000), 1.0)
        assertEquals(11_999_875.0, times.timeOf(31_999), 1.0)
        // Contiguous audio is as it was: blocks back to back from 0.
        val wav = Times()
        done(PcmReader().read(fileOf(countingWav(5)), wav))
        wav.assertForwardOnly()
        assertEquals(4_999_875.0, wav.timeOf(39_999), 1.0)
        assertEquals(listOf(PcmReader.BLOCK_FRAMES), wav.blocks.dropLast(1).map { it.second }.distinct())
    }

    @Test
    fun hostileTimestampsOnlyMoveForwardAndStayBounded() {
        // Half a second of each cluster's audio sits before time 0, one cluster goes back in time, one jumps 35 years
        // ahead and the last goes back again. Every sample still comes out, in order, at times that never go back and
        // never pass the longest file the reader accepts (plus the audio itself).
        val mkv = TestMkv.clusteredPcm(
            8_000,
            listOf(
                TestMkv.Cluster(0, FloatArray(8_000), firstBlockMs = -1_000),
                TestMkv.Cluster(10_000, FloatArray(8_000)),
                TestMkv.Cluster(4_000, FloatArray(8_000)),
                TestMkv.Cluster(1L shl 40, FloatArray(8_000)),
                TestMkv.Cluster(20_000, FloatArray(8_000)),
            ),
        )
        val limits = PcmLimits()
        val times = Times()
        assertEquals(40_000L, done(PcmReader(limits).read(fileOf(mkv), times)).frames)
        times.assertForwardOnly()
        assertEquals("before the start is the start", 0.0, times.timeOf(0), 0.0)
        assertEquals(10_000_000.0, times.timeOf(8_000), 1.0)
        assertEquals("going back carries straight on", 11_000_000.0, times.timeOf(16_000), 1.0)
        assertEquals("a jump past the limit stops at it", limits.maxDurationUs.toDouble(), times.timeOf(24_000), 1.0)
        assertEquals(limits.maxDurationUs + 1_000_000.0, times.timeOf(32_000), 1.0)
        assertEquals(limits.maxDurationUs + 1_999_875.0, times.timeOf(39_999), 1.0)
        // A window after the jump ends the read there instead of decoding on.
        val sink = Collect()
        val result = done(PcmReader(limits).read(fileOf(mkv), sink, startUs = 10_500_000, endUs = 11_500_000))
        assertEquals(8_000, sink.samples.size)
        assertEquals(10_500_000.0, result.startUs.toDouble(), 125.0)
    }

    @Test
    fun anMp3WithoutASeekTableSeeksByItsConstantBitrate() {
        fakeMp3Decoder()
        val bytes = TestAudio.mp3(400)
        val sink = Collect()
        val whole = done(PcmReader().read(fileOf(bytes), Collect()))
        val start = whole.durationMs * 1000 * 3 / 4
        val result = done(PcmReader().read(fileOf(bytes), sink, startUs = start, endUs = start + 1_000_000))
        assertEquals(start.toDouble(), result.startUs.toDouble(), 30_000.0)
        assertEquals(44_100.0, sink.samples.size / 2.0, 1_152.0)
        assertTrue("read ${result.bytesRead} of ${bytes.size}", result.bytesRead < bytes.size / 2)
    }

    private companion object {
        /** One frame of [TestAudio.mp3]. */
        const val MP3_FRAME_BYTES = 417
    }
}
