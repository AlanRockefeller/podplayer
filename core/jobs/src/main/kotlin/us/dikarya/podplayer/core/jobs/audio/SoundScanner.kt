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
) : SoundScanTask {
    private val mutex = Mutex()

    override suspend fun scanPending(stopped: () -> Boolean): Int = mutex.withLock {
        val repos = repositories() ?: return@withLock 0
        val tried = HashSet<Pair<Long, Long>>()
        var stored = 0
        while (!stopped()) {
            val job = repos.soundTemplates.pendingScans().firstOrNull { (it.episodeId to it.completedAt) !in tried } ?: break
            tried += job.episodeId to job.completedAt
            val patches = ArrayList<TemplatePatch>()
            val damaged = ArrayList<Long>()
            for (id in job.templateIds) {
                val patch = repos.soundTemplates.pcm(id)?.let { TemplatePatch.of(id, it) }
                if (patch == null) damaged += id else patches += patch
            }
            val outcomes = withContext(dispatcher) { scan(job, patches, stopped) } ?: break
            val all = outcomes + damaged.map { SoundScanOutcome(it, emptyList(), 0, 0, DecodeProblem.Unrecognized) }
            if (repos.soundTemplates.storeScan(job, all)) {
                stored++
                log.i(TAG, describe(job, outcomes))
            }
        }
        stored
    }

    suspend fun scanPending(): Int = scanPending { false }

    /** Null when stopped on purpose (nothing to store). Runs on [dispatcher]'s thread, so the CPU time is this scan's. */
    private fun scan(job: SoundScanJob, patches: List<TemplatePatch>, stopped: () -> Boolean): List<SoundScanOutcome>? {
        if (patches.isEmpty()) return emptyList()
        val file: File? = paths.resolve(job.relativePath)
        val matcher = TemplateMatcher(patches, SoundTemplateRules.MATCH_THRESHOLD, SoundTemplateRules.MAX_MATCHES_PER_SCAN)
        val spectrogram = LogMelSpectrogram(matcher::add)
        val tap = MonoTap(null) { block, n -> spectrogram.add(block, n) }
        val cpuStart = threadCpuMs()
        val result = if (file == null) PcmResult.Failed(DecodeProblem.Unreadable) else reader.read(file, tap, stopped)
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
                    val start = it.frame * LogMelSpectrogram.HOP_MS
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
