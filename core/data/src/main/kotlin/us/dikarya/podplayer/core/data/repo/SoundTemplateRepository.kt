/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.data.repo

import androidx.room.withTransaction
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import us.dikarya.podplayer.core.data.db.PodDatabase
import us.dikarya.podplayer.core.data.db.SoundMatchEntity
import us.dikarya.podplayer.core.data.db.SoundScanEntity
import us.dikarya.podplayer.core.data.db.SoundTemplateEntity
import us.dikarya.podplayer.core.data.db.SoundTemplateRow
import us.dikarya.podplayer.core.model.BreakCategory
import us.dikarya.podplayer.core.model.DecodeProblem
import us.dikarya.podplayer.core.model.NewSoundTemplate
import us.dikarya.podplayer.core.model.SoundMatch
import us.dikarya.podplayer.core.model.SoundPcm
import us.dikarya.podplayer.core.model.SoundScan
import us.dikarya.podplayer.core.model.SoundTemplate
import us.dikarya.podplayer.core.model.SoundTemplateRules

/** Why a sound wasn't saved, or its id. */
sealed interface AddSoundResult {
    data class Added(val id: Long) : AddSoundResult

    /** The show already has [SoundTemplateRules.MAX_TEMPLATES_PER_SHOW]. */
    data object TooMany : AddSoundResult

    /** Not 1 to 4 s of audio. */
    data object BadLength : AddSoundResult

    /** The show is gone (unsubscribed meanwhile). */
    data object NoShow : AddSoundResult
}

/** A finished download copy and the sounds of its show not yet searched for in it. */
data class SoundScanJob(val episodeId: Long, val completedAt: Long, val relativePath: String?, val templateIds: List<Long>)

/** What a scan found for one sound: [matches] (capped and in time order on store), or why it failed. */
data class SoundScanOutcome(
    val templateId: Long,
    val matches: List<SoundMatch>,
    val audioMs: Long,
    val cpuMs: Long,
    val problem: DecodeProblem?,
)

/** For the Developer screen. */
data class ListedSoundMatch(val match: SoundMatch, val episodeTitle: String?, val templateName: String?, val category: BreakCategory)

data class ListedSoundScan(val scan: SoundScan, val episodeTitle: String?, val templateName: String?)

/**
 * The sounds the owner teaches per show and what scans found (M2-S6). A scan belongs to one download copy: it is
 * stored only while that copy is the finished download on the phone (as loudness, M2-S2), its matches are never used
 * once the episode was downloaded again, and both go with the download or the sound.
 */
class SoundTemplateRepository internal constructor(private val db: PodDatabase, private val clock: () -> Long) {
    private val dao get() = db.soundTemplates()

    /** Saves [new] for its show; the PCM must already be the trimmed 1 to 4 s. */
    suspend fun add(new: NewSoundTemplate): AddSoundResult = db.withTransaction {
        if (new.pcm.size !in SoundTemplateRules.MIN_SAMPLES..SoundTemplateRules.MAX_SAMPLES) return@withTransaction AddSoundResult.BadLength
        if (dao.feedExists(new.feedId) == 0) return@withTransaction AddSoundResult.NoShow
        if (dao.count(new.feedId) >= SoundTemplateRules.MAX_TEMPLATES_PER_SHOW) return@withTransaction AddSoundResult.TooMany
        val id = dao.insert(
            SoundTemplateEntity(
                feedId = new.feedId,
                category = new.category,
                name = SoundTemplateRules.cleanName(new.name),
                pcm = SoundPcm.encode(new.pcm),
                lengthMs = SoundTemplateRules.samplesToMs(new.pcm.size),
                createdAt = clock(),
                sourceEpisodeId = new.sourceEpisodeId,
                sourceStartMs = new.sourceStartMs?.coerceAtLeast(0),
            ),
        )
        AddSoundResult.Added(id)
    }

    /** A show's sounds, oldest first. */
    fun forShow(feedId: Long): Flow<List<SoundTemplate>> =
        dao.observeForFeed(feedId).map { rows -> rows.map { it.toModel() } }.distinctUntilChanged()

    suspend fun get(id: Long): SoundTemplate? = dao.get(id)?.toModel()

    /** Deletes a sound, its scans and its matches. */
    suspend fun delete(id: Long): Boolean = dao.delete(id) > 0

    /** A sound's samples, or null when it is gone or its stored PCM can't be a sound (a damaged row is skipped). */
    suspend fun pcm(id: Long): FloatArray? = SoundPcm.decode(dao.pcm(id))

    /** Downloads with sounds still to search for, newest first, each with those sounds. */
    suspend fun pendingScans(limit: Int = MAX_PENDING_ROWS): List<SoundScanJob> =
        dao.pendingScans(limit)
            .groupBy { Triple(it.episodeId, it.completedAt, it.relativePath) }
            .map { (key, rows) -> SoundScanJob(key.first, key.second, key.third, rows.map { it.templateId }) }

    /**
     * Stores what one scan of [job] found, sound by sound, if that copy is still the finished download (else nothing,
     * and false). A sound deleted meanwhile is left out. Earlier matches of the same sound in that episode are replaced;
     * at most [SoundTemplateRules.MAX_MATCHES_PER_SCAN] are kept per sound, the best ones.
     */
    suspend fun storeScan(job: SoundScanJob, outcomes: List<SoundScanOutcome>): Boolean = db.withTransaction {
        if (dao.isCurrentDownload(job.episodeId, job.completedAt) == 0) return@withTransaction false
        val now = clock()
        for (outcome in outcomes) {
            if (dao.templateExists(outcome.templateId) == 0) continue
            val kept = outcome.matches
                .filter { it.score.isFinite() && it.startMs >= 0 && it.endMs > it.startMs }
                .sortedByDescending { it.score }
                .take(SoundTemplateRules.MAX_MATCHES_PER_SCAN)
                .sortedBy { it.startMs }
            dao.clearMatches(job.episodeId, outcome.templateId)
            if (kept.isNotEmpty()) {
                dao.insertMatches(
                    kept.map {
                        SoundMatchEntity(
                            episodeId = job.episodeId,
                            templateId = outcome.templateId,
                            completedAt = job.completedAt,
                            startMs = it.startMs,
                            endMs = it.endMs,
                            score = it.score,
                        )
                    },
                )
            }
            dao.upsertScan(
                SoundScanEntity(
                    episodeId = job.episodeId,
                    templateId = outcome.templateId,
                    completedAt = job.completedAt,
                    scannedAt = now,
                    audioMs = outcome.audioMs.coerceAtLeast(0),
                    cpuMs = outcome.cpuMs.coerceAtLeast(0),
                    matches = kept.size,
                    problem = outcome.problem,
                ),
            )
        }
        true
    }

    /** Matches in [episodeId]'s download on the phone now, in time order. */
    fun matches(episodeId: Long): Flow<List<SoundMatch>> =
        dao.observeMatches(episodeId).map { rows -> rows.map { it.toModel() } }.distinctUntilChanged()

    fun allMatches(limit: Int = MAX_LISTED): Flow<List<ListedSoundMatch>> =
        dao.observeAllMatches(limit).map { rows -> rows.map { ListedSoundMatch(it.match.toModel(), it.episodeTitle, it.templateName, it.category) } }

    fun scans(limit: Int = MAX_LISTED): Flow<List<ListedSoundScan>> =
        dao.observeScans(limit).map { rows -> rows.map { ListedSoundScan(it.scan.toModel(), it.episodeTitle, it.templateName) } }

    companion object {
        /** Download-and-sound pairs read per batch (a batch is grouped into downloads). */
        const val MAX_PENDING_ROWS = 200
        const val MAX_LISTED = 500
    }
}

private fun SoundTemplateRow.toModel() = SoundTemplate(id, feedId, category, name, lengthMs, createdAt, sourceEpisodeId, sourceStartMs)

private fun SoundMatchEntity.toModel() = SoundMatch(episodeId, templateId, startMs, endMs, score)

private fun SoundScanEntity.toModel() = SoundScan(episodeId, templateId, completedAt, scannedAt, audioMs, cpuMs, matches, problem)
