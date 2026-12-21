/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.jobs.audio

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import us.dikarya.podplayer.core.jobs.Item
import us.dikarya.podplayer.core.jobs.TestAudio
import us.dikarya.podplayer.core.jobs.TestEnv
import us.dikarya.podplayer.core.jobs.feedXml
import us.dikarya.podplayer.core.jobs.refresh.RefreshRequest
import us.dikarya.podplayer.core.jobs.xmlResponse
import us.dikarya.podplayer.core.model.DecodeProblem

/** M2-S2: every finished download is measured once, one at a time, and the result stored with that download. */
@RunWith(AndroidJUnit4::class)
class LoudnessMeasurerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var env: TestEnv
    private lateinit var measurer: LoudnessMeasurer

    @Before
    fun setUp() {
        env = TestEnv(tmp.root)
        measurer = LoudnessMeasurer({ env.data.awaitRepositories() }, env.data.paths, PcmReader(), env.log, env.clock)
    }

    @After
    fun tearDown() = env.close()

    private val loudWav = TestWav.build(44_100, 2, TestSignals.sine(44_100, 2, 20.0, -23.0))
    private val quietWav = TestWav.build(22_050, 1, TestSignals.sine(22_050, 1, 20.0, -35.0))

    /** Episodes whose audio is [files] (path to bytes), each downloaded; returns their ids in order. */
    private fun downloaded(vararg files: Pair<String, ByteArray>): List<Long> = runBlocking {
        val feedId = env.subscribe("/feed.xml")
        val items = files.mapIndexed { i, (path, bytes) ->
            env.routes.file(path, bytes, type = if (path.endsWith(".wav")) "audio/wav" else "audio/mpeg")
            Item("guid-$i", "Episode $i", env.url(path).toString(), length = bytes.size.toLong())
        }
        env.routes["/feed.xml"] = { xmlResponse(feedXml(items)) }
        env.refresher.refresh(RefreshRequest.Feed(feedId))
        val ids = env.repos().episodes.forFeed(feedId).first().sortedBy { it.title }.map { it.id }
        for (id in ids) {
            env.runner.queue(id)
            env.runner.run(id)
        }
        ids
    }

    @Test
    fun aFinishedDownloadIsMeasured() = runBlocking {
        val (id) = downloaded("/e1.wav" to loudWav)
        assertEquals(1, measurer.measurePending())
        val m = env.repos().loudness.measurement(id)!!
        assertEquals(-23.0, m.integratedLufs!!, 0.1)
        assertEquals(2, m.channels)
        assertEquals(44_100, m.sampleRate)
        assertEquals(20_000.0, m.durationMs.toDouble(), 50.0)
        assertEquals("raw", m.decoder)
        assertNull(m.problem)
        assertEquals(TestSignals.amplitude(-23.0), m.samplePeak!!.toDouble(), 1e-3)
        assertEquals(env.clock.now, m.measuredAt)
        assertEquals("measured once", 0, measurer.measurePending())
    }

    @Test
    fun everyPendingDownloadIsMeasuredInTurn() = runBlocking {
        val ids = downloaded("/e1.wav" to loudWav, "/e2.wav" to quietWav, "/e3.wav" to loudWav)
        assertEquals(3, measurer.measurePending())
        val repos = env.repos()
        assertEquals(-23.0, repos.loudness.measurement(ids[0])!!.integratedLufs!!, 0.1)
        assertEquals(-38.0, repos.loudness.measurement(ids[1])!!.integratedLufs!!, 0.2)
        assertEquals(1, repos.loudness.measurement(ids[1])!!.channels)
    }

    @Test
    fun aFileThatCantBeDecodedIsRecordedOnceWithWhy() = runBlocking {
        // No MP3 decoder exists under Robolectric unless a test adds one.
        val (id) = downloaded("/e1.mp3" to TestAudio.mp3(400))
        assertEquals(1, measurer.measurePending())
        val m = env.repos().loudness.measurement(id)!!
        assertEquals(DecodeProblem.NoDecoder, m.problem)
        assertNull(m.integratedLufs)
        assertEquals("not tried again for the same download", 0, measurer.measurePending())
        val log = File(tmp.root, "logs").walk().filter { it.isFile }.joinToString("\n") { it.readText() }
        assertTrue(log, log.contains("Episode $id"))
        assertFalse("no address in the log", log.contains("SECRETTOKEN") || log.contains("http"))
    }

    @Test
    fun aMissingFileIsRecordedAsUnreadable() = runBlocking {
        val (id) = downloaded("/e1.wav" to loudWav)
        val path = env.repos().media.get(id)!!.relativePath
        env.data.paths.resolve(path)!!.delete()
        measurer.measurePending()
        assertEquals(DecodeProblem.Unreadable, env.repos().loudness.measurement(id)!!.problem)
    }

    @Test
    fun stoppingLeavesItForNextTime() = runBlocking {
        val (id) = downloaded("/e1.wav" to loudWav)
        assertEquals(0, measurer.measurePending(stopped = { true }))
        assertNull(env.repos().loudness.measurement(id))
        assertEquals(listOf(id), env.repos().loudness.pending().map { it.episodeId })
        assertEquals(1, measurer.measurePending())
    }

    @Test
    fun aDeletedDownloadLeavesNoMeasurement() = runBlocking {
        val (id) = downloaded("/e1.wav" to loudWav)
        measurer.measurePending()
        env.runner.delete(id)
        assertNull(env.repos().loudness.measurement(id))
        assertEquals(emptyList<Any>(), env.repos().loudness.all().first())
    }
}
