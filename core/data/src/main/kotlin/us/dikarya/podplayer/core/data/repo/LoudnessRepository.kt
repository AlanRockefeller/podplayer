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
import us.dikarya.podplayer.core.data.db.LoudnessEntity
import us.dikarya.podplayer.core.data.db.PodDatabase
import us.dikarya.podplayer.core.model.LoudnessMeasurement

/** A finished download waiting to be measured: [completedAt] names the copy, [relativePath] its file. */
data class LoudnessJob(val episodeId: Long, val completedAt: Long, val relativePath: String?)

/** A measurement as the Developer screen lists it. */
data class MeasuredDownload(val measurement: LoudnessMeasurement, val episodeTitle: String?)

/**
 * Loudness measurements of finished downloads (M2-S2). A measurement belongs to one copy of a download: it is stored
 * only while that copy is still the finished download on the phone, never used once the episode was downloaded
 * again, and deleted with the download.
 */
class LoudnessRepository internal constructor(private val db: PodDatabase) {
    /** Finished downloads with no measurement of their current copy, oldest first. */
    suspend fun pending(limit: Int = MAX_PENDING): List<LoudnessJob> =
        db.loudness().pending(limit).map { LoudnessJob(it.episodeId, it.completedAt, it.relativePath) }

    /**
     * Stores [m] if its download is still the finished copy it measured; returns false (storing nothing) when that
     * download is gone or was replaced meanwhile. Values that aren't finite are stored as "no value".
     */
    suspend fun store(m: LoudnessMeasurement): Boolean = db.withTransaction {
        if (db.loudness().isCurrentDownload(m.episodeId, m.completedAt) == 0) return@withTransaction false
        db.loudness().upsert(
            LoudnessEntity(
                episodeId = m.episodeId,
                completedAt = m.completedAt,
                integratedLufs = m.integratedLufs?.takeIf { it.isFinite() },
                samplePeak = m.samplePeak?.takeIf { it.isFinite() },
                channels = m.channels,
                sampleRate = m.sampleRate,
                durationMs = m.durationMs,
                decodeMs = m.decodeMs,
                peakHeapBytes = m.peakHeapBytes,
                decoder = m.decoder?.take(MAX_DECODER_NAME),
                problem = m.problem,
                measuredAt = m.measuredAt,
            ),
        )
        true
    }

    /** The measurement of [episodeId]'s download on the phone now, or null. */
    suspend fun measurement(episodeId: Long): LoudnessMeasurement? = db.loudness().current(episodeId)?.toModel()

    fun observe(episodeId: Long): Flow<LoudnessMeasurement?> =
        db.loudness().observeCurrent(episodeId).map { it?.toModel() }.distinctUntilChanged()

    /** Every stored measurement with its episode's title, newest first. */
    fun all(limit: Int = MAX_LISTED): Flow<List<MeasuredDownload>> =
        db.loudness().observeAll(limit).map { rows -> rows.map { MeasuredDownload(it.loudness.toModel(), it.episodeTitle) } }

    companion object {
        const val MAX_PENDING = 50
        const val MAX_LISTED = 500
        private const val MAX_DECODER_NAME = 100
    }
}

internal fun LoudnessEntity.toModel() = LoudnessMeasurement(
    episodeId = episodeId,
    completedAt = completedAt,
    integratedLufs = integratedLufs,
    samplePeak = samplePeak,
    channels = channels,
    sampleRate = sampleRate,
    durationMs = durationMs,
    decodeMs = decodeMs,
    peakHeapBytes = peakHeapBytes,
    decoder = decoder,
    problem = problem,
    measuredAt = measuredAt,
)
