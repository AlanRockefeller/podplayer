/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.jobs.audio

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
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
