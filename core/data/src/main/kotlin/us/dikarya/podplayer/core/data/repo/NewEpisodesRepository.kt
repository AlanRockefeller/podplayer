/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.data.repo

import androidx.room.withTransaction
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import us.dikarya.podplayer.core.data.db.PodDatabase
import us.dikarya.podplayer.core.data.db.RowLimits.repairingReads
import us.dikarya.podplayer.core.model.Episode

/** One dismissal from Home's New episodes: [at] names it for Undo; [count] episodes left the list. */
data class Dismissal(val at: Long, val count: Int)

/**
 * What "Dismiss all" takes over one drawn list: the rows drawn ([listedIds]), wherever a refresh has dated them
 * since, and episodes listed at or below its top row ([publishedAt], [id]) that were stored when it was read
 * ([newestStoredId] or lower), older pages not yet loaded included. [listedIds] holds only rows loaded on screen
 * (Home trims it to what it draws), so it is as long as the list Home has paged in.
 */
data class DismissAllCutoff(val publishedAt: Long, val id: Long, val newestStoredId: Long, val listedIds: List<Long>)

/** Home's New episodes as one read: [episodes] newest first, and its "Dismiss all" cutoff (null when empty). */
data class NewEpisodesList(val episodes: List<Episode>, val dismissAllCutoff: DismissAllCutoff?)

/**
 * Triage on Home (M2-S4; owner, 2026-12-20: no separate Inbox, New episodes is the place). Dismissing takes an
 * episode out of New episodes ([EpisodeRepository.latest]) and changes nothing else: it stays in its show, played or
 * not, with its position, queue place, star and download. A refresh never writes the flag, so it never comes back.
 */
class NewEpisodesRepository internal constructor(private val db: PodDatabase, private val clock: () -> Long) {
    /** The first [limit] episodes of New episodes with the cutoff a "Dismiss all" drawn over them takes. */
    fun list(limit: Int): Flow<NewEpisodesList> = db.episodes().observeLatest(limit).map { rows ->
        val top = rows.firstOrNull()
        NewEpisodesList(
            episodes = rows.map { it.episode.toModel() },
            dismissAllCutoff = top?.let {
                DismissAllCutoff(it.episode.publishedAt, it.episode.id, it.newestStoredId, rows.map { row -> row.episode.id })
            },
        )
    }.repairingReads(db)

    /** Dismisses one episode; null when there was nothing to dismiss (already dismissed, or gone). */
    suspend fun dismiss(episodeId: Long): Dismissal? = db.withTransaction {
        val at = nextTime()
        val count = db.episodes().dismiss(episodeId, at)
        if (count == 0) null else Dismissal(at, count)
    }

    /**
     * "Dismiss all" over the list [cutoff] came from: every episode in New episodes listed at or below its top row,
     * including older pages Home hasn't loaded, as long as it was stored when the list was read. One stored later
     * stays, newer or older than the top row: the owner never saw it. The rows drawn are taken by id too, so one a
     * refresh has since dated above the top row still goes (CodeRabbit, PR #34). Null when there was nothing to
     * dismiss.
     */
    suspend fun dismissAll(cutoff: DismissAllCutoff): Dismissal? = db.withTransaction {
        val at = nextTime()
        var count = db.episodes().dismissThrough(cutoff.publishedAt, cutoff.id, cutoff.newestStoredId, at)
        // Only rows still undismissed are written, so the two counts never overlap.
        cutoff.listedIds.distinct().chunked(MAX_IDS).forEach { count += db.episodes().dismissListed(it, at) }
        if (count == 0) null else Dismissal(at, count)
    }

    /** Puts back exactly the episodes [dismissal] took. Returns how many came back. */
    suspend fun undo(dismissal: Dismissal): Int = db.episodes().undismiss(dismissal.at)

    /**
     * A time no stored dismissal has: now, or just after the latest one. Called inside the write's transaction. A
     * hand-made backup could hold the largest time there is; then it is the first unused time from now on.
     */
    private suspend fun nextTime(): Long {
        val now = clock()
        val newest = db.episodes().newestDismissal() ?: return now
        return when {
            newest < now -> now
            newest < Long.MAX_VALUE -> newest + 1
            else -> checkNotNull(db.episodes().firstUnusedDismissalTime(now)) { "no dismissal time left" }
        }
    }

    private companion object {
        /** Ids per statement, well under SQLite's 999-variable limit on old Android versions. */
        const val MAX_IDS = 500
    }
}
