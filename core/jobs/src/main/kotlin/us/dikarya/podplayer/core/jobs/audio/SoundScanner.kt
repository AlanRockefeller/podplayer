/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.jobs.audio

import android.os.SystemClock
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import us.dikarya.podplayer.core.data.logs.AppLog
import us.dikarya.podplayer.core.data.media.MediaPaths
import us.dikarya.podplayer.core.data.repo.Repositories
import us.dikarya.podplayer.core.data.repo.SoundScanJob
import us.dikarya.podplayer.core.data.repo.SoundScanOutcome
import us.dikarya.podplayer.core.model.DecodeProblem
import us.dikarya.podplayer.core.model.SoundMatch
import us.dikarya.podplayer.core.model.SoundTemplateRules

/** What [SoundScanWorker] runs: search every finished download for its show's sounds not yet searched; returns how many were stored. */
fun interface SoundScanTask {
    suspend fun scanPending(stopped: () -> Boolean): Int
}

/**
 * Finds the sounds the owner taught in a show's finished downloads (M2-S6). Each download is decoded once for all of
 * its show's sounds still to search ([PcmReader] through [MonoTap] to 16 kHz mono, then [LogMelSpectrogram] and
 * [TemplateMatcher], all streamed: memory stays flat however long the episode). One download at a time, on
 * [AudioThread] (never beside a loudness measurement), with [PcmReader]'s limits on bytes, decoded length and wall
 * time, and stopped between blocks when the worker is stopped.
 *
 * Each scan stores the thread's CPU time and the audio length, so the Developer screen can show the ROADMAP target
 * (under 30 s of background CPU per hour of audio) on the phone. Every outcome but a stop on purpose is stored, so a
 * file that can't be decoded isn't tried again.
 */
class SoundScanner(
    private val repositories: suspend () -> Repositories?,
    private val paths: MediaPaths,
    private val reader: PcmReader,
    private val log: AppLog,
    private val threadCpuMs: () -> Long = SystemClock::currentThreadTimeMillis,
    private val dispatcher: CoroutineDispatcher = AudioThread.dispatcher,
    /** A stored sound's log-mel patch, or null when it can't be one; a test sees where and when this runs. */
    private val buildPatch: (Long, FloatArray) -> TemplatePatch? = { id, pcm -> TemplatePatch.of(id, pcm) },
) : SoundScanTask {
    private val mutex = Mutex()

    override suspend fun scanPending(stopped: () -> Boolean): Int = mutex.withLock {
        val repos = repositories() ?: return@withLock 0
        val tried = HashSet<Pair<Long, Long>>()
        var stored = 0
        while (!stopped()) {
            val job = repos.soundTemplates.pendingScans().firstOrNull { (it.episodeId to it.completedAt) !in tried } ?: break
            tried += job.episodeId to job.completedAt
            // The stored sounds are read here (the database's own threads); turning them into patches is CPU work for the scan.
            val sounds = job.templateIds.map { id -> id to repos.soundTemplates.pcm(id) }
            val damaged = ArrayList<Long>()
            val outcomes = withContext(dispatcher) { scan(job, sounds, damaged, stopped) } ?: break
            val all = outcomes + damaged.map { SoundScanOutcome(it, emptyList(), 0, 0, DecodeProblem.Unrecognized) }
            if (repos.soundTemplates.storeScan(job, all)) {
                stored++
                log.i(TAG, describe(job, outcomes))
            }
        }
        stored
    }

    suspend fun scanPending(): Int = scanPending { false }

    /**
     * Null when stopped on purpose (nothing to store). Runs on [dispatcher]'s thread, so the CPU time is this scan's, and
     * it counts building each sound's patch (CodeRabbit, PR 36). Sounds that can't be read or made a patch go to [damaged].
     */
    private fun scan(job: SoundScanJob, sounds: List<Pair<Long, FloatArray?>>, damaged: MutableList<Long>, stopped: () -> Boolean): List<SoundScanOutcome>? {
        val cpuStart = threadCpuMs()
        val patches = ArrayList<TemplatePatch>()
        for ((id, pcm) in sounds) {
            val patch = pcm?.let { buildPatch(id, it) }
            if (patch == null) damaged += id else patches += patch
        }
        if (patches.isEmpty()) return emptyList()
        val file: File? = paths.resolve(job.relativePath)
        val matcher = TemplateMatcher(patches, SoundTemplateRules.MATCH_THRESHOLD, SoundTemplateRules.MAX_MATCHES_PER_SCAN)
        val spectrogram = LogMelSpectrogram(matcher::add)
        val tap = MonoTap(null) { block, n -> spectrogram.add(block, n) }
        val timeline = FileTimeline(tap)
        val result = if (file == null) PcmResult.Failed(DecodeProblem.Unreadable) else reader.read(file, timeline, stopped)
        val found = if (result is PcmResult.Done) matcher.finish() else emptyList()
        val cpuMs = (threadCpuMs() - cpuStart).coerceAtLeast(0)
        return when (result) {
            is PcmResult.Failed -> if (result.problem == DecodeProblem.Cancelled) {
                null
            } else {
                patches.map { SoundScanOutcome(it.id, emptyList(), 0, cpuMs, result.problem) }
            }
            is PcmResult.Done -> patches.map { patch ->
                val matches = found.filter { it.templateId == patch.id }.map {
                    // The matcher counts decoded audio; the match is stored at its time in the file (CodeRabbit, PR 36).
                    val start = timeline.fileUs(it.frame * LogMelSpectrogram.HOP_MS * 1_000L) / 1_000
                    SoundMatch(job.episodeId, patch.id, start, start + patch.lengthMs, it.score)
                }
                SoundScanOutcome(patch.id, matches, result.durationMs, cpuMs, null)
            }
        }
    }

    private fun describe(job: SoundScanJob, outcomes: List<SoundScanOutcome>): String {
        val first = outcomes.firstOrNull() ?: return "Episode ${job.episodeId}: its sounds couldn't be read"
        first.problem?.let { return "Episode ${job.episodeId} couldn't be searched for sounds ($it)" }
        val matches = outcomes.sumOf { it.matches.size }
        return "Episode ${job.episodeId} searched for ${outcomes.size} sounds: $matches matches, ${first.cpuMs} ms CPU for ${first.audioMs / 1000} s of audio"
    }

    companion object {
        private const val TAG = "SoundScan"
    }
}

/**
 * Maps decoded time (what [TemplateMatcher] counts: frames of audio with no gaps) to file time (the reader's block
 * timestamps, gaps included), in front of [downstream] (M2-S6 review, CodeRabbit PR 36). One anchor per gap, so memory
 * doesn't grow with the file; at most [maxAnchors]: past that (only a hostile file has thousands of gaps) the last
 * anchor takes each later gap's offset, so mapped times still only move forward and memory stays fixed.
 */
internal class FileTimeline(private val downstream: PcmSink, private val maxAnchors: Int = MAX_ANCHORS) : PcmSink {
    private var sampleRate = 0
    private var decodedUs = 0.0

    /** From decoded time [anchorUs] on, file time is decoded time plus [offsetUs]; anchors in order. */
    private val anchorUs = LongArray(maxAnchors)
    private val offsetUs = LongArray(maxAnchors)
    private var anchors = 0

    init {
        require(maxAnchors >= 1)
    }

    override fun format(sampleRate: Int, channels: Int) {
        this.sampleRate = sampleRate
        downstream.format(sampleRate, channels)
    }

    /** No time given: straight on from the audio before. */
    override fun pcm(samples: FloatArray, frames: Int) {
        advance(frames)
        downstream.pcm(samples, frames)
    }

    override fun pcm(samples: FloatArray, frames: Int, startUs: Long) {
        val at = Math.round(decodedUs)
        val offset = startUs - at
        // Block times only move forward, so the offset only grows; a microsecond either way is rounding.
        if (anchors == 0 || offset - offsetUs[anchors - 1] > TOLERANCE_US) {
            if (anchors < maxAnchors) {
                anchorUs[anchors] = at
                offsetUs[anchors] = offset
                anchors++
            } else {
                offsetUs[anchors - 1] = offset
            }
        }
        advance(frames)
        downstream.pcm(samples, frames, startUs)
    }

    override fun end() = downstream.end()

    private fun advance(frames: Int) {
        if (sampleRate > 0) decodedUs += frames * 1_000_000.0 / sampleRate
    }

    /** The file time of decoded time [decoded] (both in microseconds). */
    fun fileUs(decoded: Long): Long {
        var lo = 0
        var hi = anchors - 1
        var found = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (anchorUs[mid] <= decoded) {
                found = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return decoded + if (found >= 0) offsetUs[found] else 0L
    }

    companion object {
        const val MAX_ANCHORS = 4_096
        private const val TOLERANCE_US = 1_000L
    }
}
