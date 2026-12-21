/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.jobs.audio

import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.asCoroutineDispatcher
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
import us.dikarya.podplayer.core.data.repo.AddSoundResult
import us.dikarya.podplayer.core.data.repo.SoundScanJob
import us.dikarya.podplayer.core.jobs.Item
import us.dikarya.podplayer.core.jobs.TestAudio
import us.dikarya.podplayer.core.jobs.TestEnv
import us.dikarya.podplayer.core.jobs.audio.SoundFixtures as F
import us.dikarya.podplayer.core.jobs.feedXml
import us.dikarya.podplayer.core.jobs.refresh.RefreshRequest
import us.dikarya.podplayer.core.jobs.xmlResponse
import us.dikarya.podplayer.core.model.BreakCategory
import us.dikarya.podplayer.core.model.DecodeProblem
import us.dikarya.podplayer.core.model.NewSoundTemplate
import us.dikarya.podplayer.core.model.SoundMatch

/**
 * M2-S6: after a download, its show's sounds are searched for in it, once per download copy, one download at a time;
 * matches are stored with their score, and each scan with its CPU time. Episodes are WAV files at 22.05 kHz, so the
 * 16 kHz resampling runs too.
 */
@RunWith(AndroidJUnit4::class)
class SoundScannerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var env: TestEnv
    private val cpu = AtomicLong(0)
    private var feedId = 0L

    @Before
    fun setUp() {
        env = TestEnv(tmp.root)
    }

    @After
    fun tearDown() = env.close()

    private fun scanner(reader: PcmReader = PcmReader()) =
        SoundScanner({ env.data.awaitRepositories() }, env.data.paths, reader, env.log, threadCpuMs = { cpu.addAndGet(250) })

    private val rate = 22_050

    private fun wav(samples: FloatArray) = TestWav.build(rate, 1, samples)

    /** An episode of talk with the chime in a pause at each of [chimesAt] seconds. */
    private fun episode(seconds: Double, seed: Int, vararg chimesAt: Double): ByteArray {
        var audio = F.talkWithPauses(seconds, seed, *chimesAt, rate = rate)
        for (at in chimesAt) audio = F.mixIn(audio, F.chime(rate), at, rate = rate)
        return wav(audio)
    }

    /** Episodes whose audio is [files], downloaded; returns their ids in order. */
    private fun downloaded(vararg files: Pair<String, ByteArray>): List<Long> = runBlocking {
        feedId = env.subscribe("/feed.xml")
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

    /** The owner's trim: the chime with a tenth of a second of its own episode's background either side. */
    private fun teach(name: String = "Chime", sound: FloatArray = F.chime()): Long = runBlocking {
        val first = F.mixIn(F.talkWithPauses(20.0, 1, 10.0), sound, 10.0)
        val pcm = F.slice(first, 9.9, 11.6)
        (env.repos().soundTemplates.add(NewSoundTemplate(feedId, BreakCategory.PaidAd, name, pcm, null, null)) as AddSoundResult.Added).id
    }

    @Test
    fun aDownloadIsSearchedForItsShowsSoundAndTheMatchesStored() = runBlocking {
        val (withChime, without) = downloaded("/e1.wav" to episode(40.0, 3, 12.3, 30.0), "/e2.wav" to episode(40.0, 4))
        val sound = teach()
        assertEquals(2, scanner().scanPending())
        val sounds = env.repos().soundTemplates
        val found = sounds.matches(withChime).first()
        assertEquals(found.toString(), 2, found.size)
        for ((match, at) in found.zip(listOf(12.3, 30.0))) {
            assertEquals(sound, match.templateId)
            assertEquals((at - 0.1) * 1_000, match.startMs.toDouble(), 60.0)
            assertEquals(1_700.0, (match.endMs - match.startMs).toDouble(), 1.0)
            assertTrue("score ${match.score}", match.score >= 0.85f)
        }
        assertEquals(emptyList<SoundMatch>(), sounds.matches(without).first())
        val scans = sounds.scans().first().associateBy { it.scan.episodeId }
        assertEquals(40_000.0, scans.getValue(withChime).scan.audioMs.toDouble(), 50.0)
        assertEquals("the thread's CPU time around the decode", 250L, scans.getValue(without).scan.cpuMs)
        assertEquals(2, scans.getValue(withChime).scan.matches)
        assertEquals("searched once", 0, scanner().scanPending())
    }

    @Test
    fun aMatchAfterAGapInTheFilesTimestampsIsStoredAtItsTimeInTheFile() = runBlocking {
        // M2-S6 review (CodeRabbit, PR 36): 8 s of talk at 0 s, then nothing until a 20 s cluster at 30 s with the chime
        // 5 s into it. Decoded audio has no gap, so counting decoded frames put the match at 12.9 s; the player shows
        // the chime at 35 s, and a break made from the match must be there.
        val (id) = downloaded("/e1.wav" to episode(60.0, 12))
        val second = F.mixIn(F.talkWithPauses(20.0, 13, 5.0, rate = rate), F.chime(rate), 5.0, rate = rate)
        val mkv = TestMkv.clusteredPcm(rate, listOf(TestMkv.Cluster(0, F.talkWithPauses(8.0, 14, rate = rate)), TestMkv.Cluster(30_000, second)))
        env.data.paths.resolve(env.repos().media.get(id)!!.relativePath)!!.writeBytes(mkv)
        teach()
        assertEquals(1, scanner().scanPending())
        val found = env.repos().soundTemplates.matches(id).first()
        assertEquals(found.toString(), 1, found.size)
        assertEquals((35.0 - 0.1) * 1_000, found.single().startMs.toDouble(), 60.0)
        assertEquals(1_700.0, (found.single().endMs - found.single().startMs).toDouble(), 1.0)
    }

    /** The thread's name without the coroutine debugger's " @coroutine#n". */
    private fun thread() = Thread.currentThread().name.substringBefore(" @")

    @Test
    fun decodedTimeMapsToFileTimeAcrossGapsInFixedMemory() {
        val sink = object : PcmSink {
            override fun format(sampleRate: Int, channels: Int) = Unit
            override fun pcm(samples: FloatArray, frames: Int) = Unit
        }
        val block = FloatArray(1_000)
        val timeline = FileTimeline(sink)
        timeline.format(1_000, 1)
        timeline.pcm(block, 1_000, 0)
        timeline.pcm(block, 1_000, 5_000_000)
        timeline.pcm(block, 1_000, 6_000_001) // straight on, a microsecond of rounding
        assertEquals(500_000L, timeline.fileUs(500_000))
        assertEquals(5_500_000L, timeline.fileUs(1_500_000))
        assertEquals(6_500_000L, timeline.fileUs(2_500_000))
        // Hostile: more gaps than anchors. The last anchor takes the newest offset, so times stay in order.
        val small = FileTimeline(sink, maxAnchors = 2)
        small.format(1_000, 1)
        for (i in 0 until 5) small.pcm(block, 1_000, i * 10_000_000L)
        val mapped = (0 until 50).map { small.fileUs(it * 100_000L) }
        assertEquals(mapped.sorted(), mapped)
        assertEquals(40_500_000L, small.fileUs(4_500_000))
        assertEquals(500_000L, small.fileUs(500_000))
    }

    @Test
    fun soundsArePreparedOnTheAudioThreadInsideTheTimedPart() = runBlocking {
        // M2-S6 review (CodeRabbit, PR 36): each sound's log-mel patch (an FFT per frame) was built on the caller's
        // thread before the scan moved to the audio thread, so it ran beside a loudness measurement and outside the
        // CPU time stored for the ROADMAP target.
        downloaded("/e1.wav" to episode(10.0, 15, 5.0))
        teach("One")
        teach("Two")
        val events = Collections.synchronizedList(ArrayList<String>())
        val audio = Executors.newSingleThreadExecutor { Thread(it, "audio-test") }
        try {
            val scanner = SoundScanner(
                { env.data.awaitRepositories() },
                env.data.paths,
                PcmReader(),
                env.log,
                threadCpuMs = { events += "cpu on ${thread()}"; cpu.addAndGet(250) },
                dispatcher = audio.asCoroutineDispatcher(),
                buildPatch = { id, pcm -> events += "patch on ${thread()}"; TemplatePatch.of(id, pcm) },
            )
            assertEquals(1, scanner.scanPending())
        } finally {
            audio.shutdown()
        }
        assertEquals(listOf("cpu on audio-test", "patch on audio-test", "patch on audio-test", "cpu on audio-test"), events.toList())
    }

    @Test
    fun showsWithoutSoundsAreNotDecoded() = runBlocking {
        downloaded("/e1.wav" to episode(10.0, 5))
        assertEquals(0, scanner().scanPending())
        assertEquals(0L, cpu.get())
    }

    @Test
    fun aNewSoundIsSearchedForInDownloadsAlreadySearched() = runBlocking {
        val (id) = downloaded("/e1.wav" to episode(30.0, 6, 10.0))
        val chime = teach("Chime")
        scanner().scanPending()
        val other = teach("Other", F.otherChime())
        assertEquals(listOf(SoundScanJob(id, env.repos().media.get(id)!!.completedAt!!, env.repos().media.get(id)!!.relativePath, listOf(other))), env.repos().soundTemplates.pendingScans())
        assertEquals(1, scanner().scanPending())
        val matches = env.repos().soundTemplates.matches(id).first()
        assertEquals(listOf(chime), matches.map { it.templateId })
        assertEquals(listOf(chime, other).toSet(), env.repos().soundTemplates.scans().first().map { it.scan.templateId }.toSet())
    }

    @Test
    fun aFileThatCantBeDecodedIsRecordedOnceWithWhy() = runBlocking {
        // No MP3 decoder exists under Robolectric unless a test adds one.
        val (id) = downloaded("/e1.mp3" to TestAudio.mp3(400))
        teach()
        assertEquals(1, scanner().scanPending())
        assertEquals(DecodeProblem.NoDecoder, env.repos().soundTemplates.scans().first().single().scan.problem)
        assertEquals("not tried again for the same download", 0, scanner().scanPending())
        val log = File(tmp.root, "logs").walk().filter { it.isFile }.joinToString("\n") { it.readText() }
        assertTrue(log, log.contains("Episode $id"))
        assertFalse("no address in the log", log.contains("SECRETTOKEN") || log.contains("http"))
    }

    @Test
    fun aHostileFileStaysWithinItsLimits() = runBlocking {
        // Longer than the reader allows: refused part-way as too long, stored, never retried; and a file that turned to
        // junk on disk after the download probe accepted it.
        val (long, junk) = downloaded("/e1.wav" to episode(30.0, 7), "/e2.wav" to episode(5.0, 8))
        env.data.paths.resolve(env.repos().media.get(junk)!!.relativePath)!!.writeBytes(kotlin.random.Random(8).nextBytes(200_000))
        teach()
        val strict = PcmReader(PcmLimits(maxDurationUs = 10_000_000, timeLimit = 30.seconds))
        assertEquals(2, scanner(strict).scanPending())
        val scans = env.repos().soundTemplates.scans().first().associateBy { it.scan.episodeId }
        assertEquals(DecodeProblem.TooLong, scans.getValue(long).scan.problem)
        assertEquals(DecodeProblem.Unrecognized, scans.getValue(junk).scan.problem)
        assertEquals(0, scanner(strict).scanPending())
    }

    @Test
    fun aMissingFileIsRecordedAsUnreadable() = runBlocking {
        val (id) = downloaded("/e1.wav" to episode(10.0, 9))
        teach()
        env.data.paths.resolve(env.repos().media.get(id)!!.relativePath)!!.delete()
        scanner().scanPending()
        assertEquals(DecodeProblem.Unreadable, env.repos().soundTemplates.scans().first().single().scan.problem)
    }

    @Test
    fun stoppingLeavesItForNextTime() = runBlocking {
        val (id) = downloaded("/e1.wav" to episode(20.0, 10, 5.0))
        teach()
        assertEquals(0, scanner().scanPending(stopped = { true }))
        var calls = 0
        // Stopped part-way through the decode: nothing stored.
        assertEquals(0, scanner().scanPending(stopped = { ++calls > 50 }))
        assertEquals(listOf(id), env.repos().soundTemplates.pendingScans().map { it.episodeId })
        assertEquals(1, scanner().scanPending())
    }

    @Test
    fun aDamagedSoundIsRecordedAndTheOthersStillSearched() = runBlocking {
        val (id) = downloaded("/e1.wav" to episode(30.0, 11, 10.0))
        val good = teach("Good")
        val bad = teach("Bad")
        // A restored backup could hold anything; reading it as a sound fails.
        val flags = SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING
        SQLiteDatabase.openDatabase(env.files.databaseFile.path, null, flags).use {
            it.execSQL("UPDATE sound_templates SET pcm = zeroblob(9) WHERE id = $bad")
        }
        assertEquals(1, scanner().scanPending())
        val scans = env.repos().soundTemplates.scans().first().associateBy { it.scan.templateId }
        assertEquals(DecodeProblem.Unrecognized, scans.getValue(bad).scan.problem)
        assertEquals(1, scans.getValue(good).scan.matches)
        assertEquals(listOf(good), env.repos().soundTemplates.matches(id).first().map { it.templateId })
    }
}
