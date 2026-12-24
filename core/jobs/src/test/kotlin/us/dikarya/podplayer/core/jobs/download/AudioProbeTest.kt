/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.jobs.download

import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import us.dikarya.podplayer.core.jobs.TestAudio
import us.dikarya.podplayer.core.jobs.chapters.TestId3

/** A tiny ISO BMFF file whose one leaf atom declares [size] bytes it doesn't have. Built in code, no binary committed. */
internal object HostileMp4 {
    enum class Leaf { Mvhd, Stsz }

    fun build(leaf: Leaf, size: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        fun u32(v: Int) = out.write(ByteBuffer.allocate(4).putInt(v).array())
        fun type(t: String) = out.write(t.toByteArray(Charsets.US_ASCII))
        // ftyp: 'M4A ' major brand, one compatible brand.
        u32(20)
        type("ftyp")
        type("M4A ")
        u32(0)
        type("M4A ")
        val containers = when (leaf) {
            Leaf.Mvhd -> listOf("moov")
            Leaf.Stsz -> listOf("moov", "trak", "mdia", "minf", "stbl")
        }
        // Each container claims only the bytes that follow it here: headers plus a short leaf.
        val tail = 8 + 16
        containers.forEachIndexed { i, name ->
            u32(8 * (containers.size - i) + tail)
            type(name)
        }
        u32(size)
        type(if (leaf == Leaf.Mvhd) "mvhd" else "stsz")
        out.write(ByteArray(16))
        return out.toByteArray()
    }
}

/** SPEC §9: a download counts only when Media3's extractors recognise audio and read its duration. */
@RunWith(AndroidJUnit4::class)
class AudioProbeTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val probe = AudioProbe()

    private fun fileOf(bytes: ByteArray): File = tmp.newFile().apply { writeBytes(bytes) }

    private fun assertDuration(expectedMs: Long, result: ProbeResult, tolerance: Double = 0.03) {
        val audio = result as? ProbeResult.Audio ?: throw AssertionError("expected audio, got $result")
        val error = kotlin.math.abs(audio.durationMs - expectedMs).toDouble() / expectedMs
        assertTrue("duration ${audio.durationMs} ms, expected about $expectedMs ms", error <= tolerance)
    }

    @Test
    fun mp3DurationIsRead() {
        val result = probe.probe(fileOf(TestAudio.mp3(400)))
        assertDuration(TestAudio.mp3DurationMs(400), result)
        assertEquals(MimeTypes.AUDIO_MPEG, (result as ProbeResult.Audio).mimeType)
    }

    /** Phone check, 2026-12-23: the tag's bytes counted as audio, so an episode with a 248 KB picture was 12 s too long. */
    @Test
    fun aCoverPictureDoesNotCountAsAudio() {
        for (tagBytes in listOf(1_000, 100_000, 300_000)) {
            val result = probe.probe(fileOf(TestAudio.id3WithPicture(tagBytes) + TestAudio.mp3(400)))
            assertDuration(TestAudio.mp3DurationMs(400), result, tolerance = 0.005)
        }
    }

    @Test
    fun wavDurationIsRead() {
        assertDuration(2_000, probe.probe(fileOf(TestAudio.wav(2_000))), tolerance = 0.001)
    }

    @Test
    fun randomBytesAreNotRecognised() {
        val bytes = Random(42).nextBytes(200_000)
        assertEquals(ProbeResult.Rejected(ProbeProblem.Unrecognized), probe.probe(fileOf(bytes)))
    }

    @Test
    fun anEmptyFileIsNotRecognised() {
        assertEquals(ProbeResult.Rejected(ProbeProblem.Unrecognized), probe.probe(fileOf(ByteArray(0))))
    }

    @Test
    fun aMissingFileIsUnreadable() {
        assertEquals(ProbeResult.Rejected(ProbeProblem.Unreadable), probe.probe(File(tmp.root, "missing.mp3")))
    }

    @Test
    fun anImageIsNotAudio() {
        assertEquals(ProbeResult.Rejected(ProbeProblem.NotAudio), probe.probe(fileOf(TestAudio.png)))
    }

    @Test
    fun aTruncatedFileIsRefusedWithoutAnException() {
        for (length in listOf(1, 4, 100, 416)) {
            val result = probe.probe(fileOf(TestAudio.mp3(10).copyOf(length)))
            assertTrue("$length bytes: $result", result is ProbeResult.Rejected)
        }
        // One whole frame is real audio, 26 ms of it.
        assertDuration(26, probe.probe(fileOf(TestAudio.mp3(10).copyOf(417))), tolerance = 0.1)
    }

    @Test
    fun aWavHeaderClaimingMoreDataThanThereIsDoesNotThrow() {
        val bytes = TestAudio.wav(500)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(40, Int.MAX_VALUE).putInt(4, Int.MAX_VALUE)
        // Whatever the extractor makes of it, it is a typed result.
        probe.probe(fileOf(bytes))
    }

    @Test
    fun everyPrefixOfAWavFileIsHandled() {
        val bytes = TestAudio.wav(200)
        for (length in 0..bytes.size step 7) probe.probe(fileOf(bytes.copyOf(length)))
    }

    @Test
    fun theTimeLimitStopsAProbe() {
        var now = 0L
        val slow = AudioProbe(timeLimit = 1.seconds) { now.also { now += 600_000_000L } }
        assertEquals(ProbeResult.Rejected(ProbeProblem.TooSlow), slow.probe(fileOf(TestAudio.mp3(400))))
    }

    /**
     * Audio whose container states no duration is measured by reading on to its last sample. (Media3's
     * `MetadataRetriever` stops at preparation and reports no duration here, so it would refuse the file.)
     */
    @Test
    fun audioWithoutAStatedDurationIsMeasured() {
        assertDuration(199 * 23L, probe.probe(fileOf(TestAudio.flv(packets = 200))), tolerance = 0.01)
    }

    /**
     * A file announcing a video track it never delivers is refused as video, in one pass with sample data
     * discarded. (`MetadataRetriever` never finishes preparing such a file and buffers all of it in memory
     * meanwhile: 300 MiB of heap for a 300 MiB file in a scratch run.)
     */
    @Test
    fun aDeclaredVideoTrackThatNeverComesIsRefusedAsVideo() {
        val file = fileOf(TestAudio.flv(packets = 2_000, packetBytes = 4_096, declareVideo = true))
        assertEquals(ProbeResult.Rejected(ProbeProblem.Video), probe.probe(file))
    }

    /**
     * JOBS-2: Media3's Mp4Extractor allocates a buffer as large as a leaf atom's declared size before reading it.
     * A few hundred bytes claiming a 2 GB `mvhd` (or `stsz`) must be refused, not end in OutOfMemoryError.
     */
    @Test
    fun anMp4AtomClaimingGigabytesIsRefusedWithoutRunningOutOfMemory() {
        for (size in listOf(0x7FFFFFFF, 0x7FFFFFF0)) {
            for (leaf in listOf(HostileMp4.Leaf.Mvhd, HostileMp4.Leaf.Stsz)) {
                val result = probe.probe(fileOf(HostileMp4.build(leaf, size)))
                assertTrue("$leaf of $size bytes: $result", result is ProbeResult.Rejected)
            }
        }
    }

    @Test
    fun aVideoTrackMeansVideo() {
        val tracks = listOf(ProbedTrack(C.TRACK_TYPE_AUDIO, MimeTypes.AUDIO_AAC), ProbedTrack(C.TRACK_TYPE_VIDEO, MimeTypes.VIDEO_H264))
        assertEquals(ProbeResult.Rejected(ProbeProblem.Video), AudioProbe.classify(tracks, 60_000_000L))
    }

    @Test
    fun chapterArtInAnEnhancedPodcastIsNotVideo() {
        val tracks = listOf(ProbedTrack(C.TRACK_TYPE_AUDIO, MimeTypes.AUDIO_AAC), ProbedTrack(C.TRACK_TYPE_VIDEO, MimeTypes.VIDEO_MJPEG))
        assertEquals(ProbeResult.Audio(60_000, MimeTypes.AUDIO_AAC), AudioProbe.classify(tracks, 60_000_000L))
    }

    @Test
    fun noDurationIsRefused() {
        val tracks = listOf(ProbedTrack(C.TRACK_TYPE_AUDIO, MimeTypes.AUDIO_MPEG))
        assertEquals(ProbeResult.Rejected(ProbeProblem.NoDuration), AudioProbe.classify(tracks, C.TIME_UNSET))
        assertEquals(ProbeResult.Rejected(ProbeProblem.NoDuration), AudioProbe.classify(tracks, 0))
    }

    /**
     * CodeRabbit review, PR #31: Media3's ID3 decoder calls itself for the frames inside a CHAP, so a deep nest
     * overflows the stack. The probe reads a finished download before its chapters are, so it refuses such a file
     * instead of letting the StackOverflowError end the download worker.
     */
    @Test
    fun aDeepNestOfId3ChapterFramesIsRefusedNotACrash() {
        val result = AudioProbe().probe(fileOf(TestId3.nested(200_000) + TestAudio.mp3(400)))
        assertEquals(ProbeResult.Rejected(ProbeProblem.Unrecognized), result)
        // A shallow nest is an ordinary MP3.
        assertTrue(AudioProbe().probe(fileOf(TestId3.nested(3) + TestAudio.mp3(400))) is ProbeResult.Audio)
    }

    @Test
    fun onlyTextOrMetadataIsNotAudio() {
        val tracks = listOf(ProbedTrack(C.TRACK_TYPE_METADATA, MimeTypes.APPLICATION_ID3))
        assertEquals(ProbeResult.Rejected(ProbeProblem.NotAudio), AudioProbe.classify(tracks, 1_000_000L))
    }
}
