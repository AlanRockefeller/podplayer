/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.data.repo

import androidx.room.withTransaction
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import us.dikarya.podplayer.core.data.db.PodDatabase
import us.dikarya.podplayer.core.data.db.SoundMatchEntity
import us.dikarya.podplayer.core.data.db.SoundScanEntity
import us.dikarya.podplayer.core.data.db.SoundTemplateEntity
import us.dikarya.podplayer.core.data.db.SoundTemplateRow
import us.dikarya.podplayer.core.model.AdBreak
import us.dikarya.podplayer.core.model.BreakCategory
import us.dikarya.podplayer.core.model.DecodeProblem
import us.dikarya.podplayer.core.model.NewSoundTemplate
import us.dikarya.podplayer.core.model.SoundBreakRule
import us.dikarya.podplayer.core.model.SoundBreaks
import us.dikarya.podplayer.core.model.SoundCorrections
import us.dikarya.podplayer.core.model.SoundMatch
import us.dikarya.podplayer.core.model.SoundPcm
import us.dikarya.podplayer.core.model.SoundRuleKind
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

/** M2-S7: what counting a skip as a correction did. */
sealed interface CorrectionResult {
    /**
     * [templateId]'s threshold is now [threshold] after [corrections]; [switchedToButton] when this one switched it.
     * [others]: the same for the skip's other sounds (PR #37 review: a skip that covered several counts against each).
     */
    data class Counted(
        val templateId: Long,
        val threshold: Float,
        val corrections: Int,
        val switchedToButton: Boolean,
        val others: List<Counted> = emptyList(),
    ) : CorrectionResult

    /** That skip was counted before (an Undo and then "Not an ad", say). */
    data object AlreadyCounted : CorrectionResult

    /** A chapter skip: no sound to correct. */
    data object NotASound : CorrectionResult

    /** Its sound was deleted since; the skip is marked counted so it isn't offered again. */
    data object SoundGone : CorrectionResult

    /** No such skip (trimmed from the log, or a restore replaced it). */
    data object NoRecord : CorrectionResult
}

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

    /** Deletes a sound, its scans and its matches; rules that ended at it go back to none (M2-S7). */
    suspend fun delete(id: Long): Boolean = db.withTransaction {
        val deleted = dao.delete(id) > 0
        if (deleted) dao.clearRulesEndingAt(id)
        deleted
    }

    /**
     * M2-S7: sets [id]'s break rule. An end sound must be another sound of the same show (its own is "start and end");
     * minutes must be 1 to 10. False, and nothing changed, otherwise or when the sound is gone.
     */
    suspend fun setRule(id: Long, rule: SoundBreakRule): Boolean = db.withTransaction {
        val sound = dao.get(id) ?: return@withTransaction false
        val stored = when (rule.kind) {
            SoundRuleKind.None, SoundRuleKind.StartAndEnd -> SoundBreakRule(rule.kind)
            SoundRuleKind.UntilSound -> {
                val end = rule.endTemplateId ?: return@withTransaction false
                if (end == id) {
                    SoundBreakRule(SoundRuleKind.StartAndEnd)
                } else {
                    if (dao.get(end)?.feedId != sound.feedId) return@withTransaction false
                    SoundBreakRule(SoundRuleKind.UntilSound, endTemplateId = end)
                }
            }
            SoundRuleKind.UntilNextOrMinutes -> {
                val minutes = rule.minutes ?: return@withTransaction false
                if (minutes !in SoundBreakRule.MIN_MINUTES..SoundBreakRule.MAX_MINUTES) return@withTransaction false
                SoundBreakRule(SoundRuleKind.UntilNextOrMinutes, minutes = minutes)
            }
        }
        dao.setRule(id, stored.kind.name, stored.endTemplateId, stored.minutes) > 0
    }

    /**
     * M2-S7: the breaks in [episodeId]'s download on the phone now, from its matches and its show's rules
     * ([SoundBreaks.breaks]), as either changes. None for an episode that isn't in the library. Of a show with more
     * sounds than [SoundTemplateRules.MAX_TEMPLATES_IN_USE] (a restored backup), only the oldest that many start breaks.
     */
    fun breaks(episodeId: Long): Flow<List<AdBreak>> = flow {
        val feedId = dao.feedOfEpisode(episodeId) ?: return@flow emit(emptyList())
        emitAll(combine(matches(episodeId), forShow(feedId)) { matches, sounds ->
            // Every sound can still end a break: leaving an end out would make a skip longer (PR #38 review).
            val starters = sounds.take(SoundTemplateRules.MAX_TEMPLATES_IN_USE).mapTo(HashSet()) { it.id }
            SoundBreaks.breaks(matches, sounds).filter { it.templateId in starters }
        })
    }.distinctUntilChanged()

    /**
     * M2-S7: the owner undid skip [recordId], or said it wasn't an ad. Once per skip, the threshold of each sound it
     * covered rises ([SoundCorrections.raised]) and its count grows (PR #37 review: a chapter break a sound made longer,
     * or two sounds' breaks skipped as one, counts against each sound once); at [SoundCorrections.SWITCH_AFTER] a sound's
     * breaks start waiting for "Skip ad" (the first switch's time stays). Corrections never leave this phone except in
     * its backups.
     */
    suspend fun correctSkip(recordId: Long): CorrectionResult = db.withTransaction {
        val logs = db.logs()
        val record = logs.adSkip(recordId) ?: return@withTransaction CorrectionResult.NoRecord
        if (record.correctedAt != null) return@withTransaction CorrectionResult.AlreadyCounted
        val sounds = (listOfNotNull(record.templateId) + SoundIds.decode(record.templateIds)).distinct()
        if (sounds.isEmpty()) return@withTransaction CorrectionResult.NotASound
        val now = clock()
        logs.markAdSkipCorrected(recordId, now)
        val counted = sounds.mapNotNull { count(it, now) }
        val first = counted.firstOrNull() ?: return@withTransaction CorrectionResult.SoundGone
        first.copy(others = counted.drop(1))
    }

    /** One correction of sound [templateId] at [now]; null when it is gone. In [correctSkip]'s transaction. */
    private suspend fun count(templateId: Long, now: Long): CorrectionResult.Counted? {
        val sound = dao.get(templateId)?.toModel() ?: return null
        val threshold = SoundCorrections.raised(sound.threshold)
        val corrections = sound.corrections + 1
        val switches = sound.buttonOnlySince == null && SoundCorrections.switchesToButton(corrections)
        val since = sound.buttonOnlySince ?: now.takeIf { switches }
        dao.setCorrections(templateId, threshold, corrections, since)
        return CorrectionResult.Counted(templateId, threshold, corrections, switches)
    }

    /** M2-S7: the owner wants [id]'s breaks skipped by themselves again: count back to 0; the raised threshold stays. */
    suspend fun skipByItselfAgain(id: Long): Boolean = db.withTransaction {
        val sound = dao.get(id)?.toModel() ?: return@withTransaction false
        dao.setCorrections(id, sound.threshold, 0, null) > 0
    }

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

/** Read leniently: a restored backup can hold any rule, threshold or count. */
private fun SoundTemplateRow.toModel() = SoundTemplate(
    id = id,
    feedId = feedId,
    category = category,
    name = name,
    lengthMs = lengthMs,
    createdAt = createdAt,
    sourceEpisodeId = sourceEpisodeId,
    sourceStartMs = sourceStartMs,
    rule = SoundBreakRule(SoundRuleKind.fromStored(rule), ruleEndTemplateId, ruleMinutes),
    threshold = SoundCorrections.usable(threshold),
    corrections = corrections.coerceAtLeast(0),
    buttonOnlySince = buttonOnlySince,
)

private fun SoundMatchEntity.toModel() = SoundMatch(episodeId, templateId, startMs, endMs, score)

private fun SoundScanEntity.toModel() = SoundScan(episodeId, templateId, completedAt, scannedAt, audioMs, cpuMs, matches, problem)
