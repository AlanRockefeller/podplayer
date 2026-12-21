/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.jobs.audio

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.Collections
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import us.dikarya.podplayer.core.data.media.MediaPaths
import us.dikarya.podplayer.core.jobs.Item
import us.dikarya.podplayer.core.jobs.TestEnv
import us.dikarya.podplayer.core.jobs.audio.SoundFixtures as F
import us.dikarya.podplayer.core.jobs.feedXml
import us.dikarya.podplayer.core.jobs.refresh.RefreshRequest
import us.dikarya.podplayer.core.jobs.xmlResponse
import us.dikarya.podplayer.core.model.DecodeProblem
import us.dikarya.podplayer.core.model.SoundCaptureResult
import us.dikarya.podplayer.core.model.SoundTemplateRules

/** M2-S6: "Mark ad sound" decodes the 10 s around the position of a downloaded episode to 16 kHz mono. */
@RunWith(AndroidJUnit4::class)
class SoundCaptureTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var env: TestEnv
    private lateinit var capture: SoundCapture

    @Before
    fun setUp() {
        env = TestEnv(tmp.root)
        capture = SoundCapture({ env.data.awaitRepositories() }, env.data.paths, PcmReader())
    }

    @After
    fun tearDown() = env.close()

    private val rate = 44_100

    /** 60 s of quiet noise with the chime at 25 s, stereo 44.1 kHz; returns the episode id, downloaded or not. */
    private fun episode(download: Boolean = true): Long = runBlocking {
        val mono = F.mixIn(F.noise(60.0, 0.01, 1, rate), F.chime(rate), 25.0, rate = rate)
        val stereo = FloatArray(mono.size * 2) { mono[it / 2] }
        val bytes = TestWav.build(rate, 2, stereo)
        val feedId = env.subscribe("/feed.xml")
        env.routes.file("/e1.wav", bytes, type = "audio/wav")
        env.routes["/feed.xml"] = { xmlResponse(feedXml(listOf(Item("g", "Episode", env.url("/e1.wav").toString(), length = bytes.size.toLong())))) }
        env.refresher.refresh(RefreshRequest.Feed(feedId))
        val id = env.repos().episodes.forFeed(feedId).first().single().id
        if (download) {
            env.runner.queue(id)
            env.runner.run(id)
        }
        id
    }

    private fun energy(pcm: FloatArray, fromMs: Long, toMs: Long): Double {
        val a = SoundTemplateRules.msToSamples(fromMs)
        val b = SoundTemplateRules.msToSamples(toMs)
        return (a until b).sumOf { pcm[it].toDouble() * pcm[it] } / (b - a)
    }

    @Test
    fun theTenSecondsAroundThePositionAreDecodedToSixteenKilohertzMono() = runBlocking {
        val id = episode()
        val result = capture.capture(id, positionMs = 30_000) as SoundCaptureResult.Captured
        val sound = result.sound
        assertEquals(id, sound.episodeId)
        assertEquals(21_000.0, sound.startMs.toDouble(), 1.0)
        assertEquals(SoundTemplateRules.msToSamples(10_000).toDouble(), sound.pcm.size.toDouble(), 2.0)
        // The chime starts at 25 s, 4 s into the capture: loud there, quiet before it.
        assertTrue(energy(sound.pcm, 4_050, 4_500) > 100 * energy(sound.pcm, 2_000, 3_900))
    }

    @Test
    fun nearTheStartTheCaptureBeginsAtZero() = runBlocking {
        val id = episode()
        val sound = (capture.capture(id, positionMs = 2_000) as SoundCaptureResult.Captured).sound
        assertEquals(0L, sound.startMs)
        assertEquals(SoundTemplateRules.msToSamples(10_000).toDouble(), sound.pcm.size.toDouble(), 2.0)
    }

    @Test
    fun afterAGapInTheFilesTimestampsTheCaptureIsWhereThePlayerWas() = runBlocking {
        // M2-S6 review (CodeRabbit, PR 36): 5 s of noise at 0 s, then nothing until a 30 s cluster at 20 s with the chime
        // 2 s into it (22 s in the file). Marking at 22.5 s asks for 13.5 to 23.5 s: the audio there starts at 20 s.
        // Counting decoded audio instead put 13.5 s eight and a half seconds into the second cluster, past the chime,
        // and the saved sound recorded the wrong place.
        val id = episode()
        val r = 16_000
        val second = F.mixIn(F.noise(30.0, 0.01, 2, r), F.chime(r), 2.0, rate = r)
        val mkv = TestMkv.clusteredPcm(r, listOf(TestMkv.Cluster(0, F.noise(5.0, 0.01, 3, r)), TestMkv.Cluster(20_000, second)))
        env.data.paths.resolve(env.repos().media.get(id)!!.relativePath)!!.writeBytes(mkv)
        val sound = (capture.capture(id, positionMs = 22_500) as SoundCaptureResult.Captured).sound
        assertEquals(20_000.0, sound.startMs.toDouble(), 1.0)
        assertEquals(SoundTemplateRules.msToSamples(3_500).toDouble(), sound.pcm.size.toDouble(), 2.0)
        assertTrue(energy(sound.pcm, 2_050, 2_500) > 100 * energy(sound.pcm, 500, 1_900))
    }

    @Test
    fun theFileIsLookedUpOffTheCallersThread() = runBlocking {
        // M2-S6 review (CodeRabbit, PR 36): "Mark ad sound" calls this from the UI's scope, and finding the file touches
        // the disk (canonical paths), so it belongs on the I/O dispatcher with the decode.
        val id = episode()
        val threads = Collections.synchronizedList(ArrayList<Thread>())
        val paths = MediaPaths {
            threads += Thread.currentThread()
            env.files.filesDir
        }
        val caller = Thread.currentThread()
        val result = SoundCapture({ env.data.awaitRepositories() }, paths, PcmReader()).capture(id, positionMs = 30_000)
        assertTrue("$result", result is SoundCaptureResult.Captured)
        assertTrue("looked up at least once", threads.isNotEmpty())
        assertFalse("never on the caller's thread", threads.any { it === caller })
        // And a path that isn't safe is still "not downloaded", now found out on the I/O thread.
        val unsafe = MediaPaths {
            threads += Thread.currentThread()
            throw SecurityException("the files folder can't be read")
        }
        assertEquals(SoundCaptureResult.NotDownloaded, SoundCapture({ env.data.awaitRepositories() }, unsafe, PcmReader()).capture(id, positionMs = 30_000))
        assertFalse(threads.any { it === caller })
    }

    @Test
    fun aStreamedEpisodeCantBeCaptured() = runBlocking {
        val id = episode(download = false)
        assertEquals(SoundCaptureResult.NotDownloaded, capture.capture(id, 30_000))
        assertEquals(SoundCaptureResult.NotDownloaded, capture.capture(9_999, 30_000))
    }

    @Test
    fun aMissingFileIsAPlainFailure() = runBlocking {
        val id = episode()
        env.data.paths.resolve(env.repos().media.get(id)!!.relativePath)!!.delete()
        assertEquals(SoundCaptureResult.Failed(DecodeProblem.Unreadable), capture.capture(id, 30_000))
    }
}
