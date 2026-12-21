/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.data.repo

import androidx.room.withTransaction
import us.dikarya.podplayer.core.data.db.PodDatabase
import us.dikarya.podplayer.core.model.Episode

/** One dismissal from Home's New episodes: [at] names it for Undo; [count] episodes left the list. */
data class Dismissal(val at: Long, val count: Int)

/**
 * Triage on Home (M2-S4; owner, 2026-12-20: no separate Inbox, New episodes is the place). Dismissing takes an
 * episode out of New episodes ([EpisodeRepository.latest]) and changes nothing else: it stays in its show, played or
 * not, with its position, queue place, star and download. A refresh never writes the flag, so it never comes back.
 */
class NewEpisodesRepository internal constructor(private val db: PodDatabase, private val clock: () -> Long) {
    /** Dismisses one episode; null when there was nothing to dismiss (already dismissed, or gone). */
    suspend fun dismiss(episodeId: Long): Dismissal? = db.withTransaction {
        val at = nextTime()
        val count = db.episodes().dismiss(episodeId, at)
        if (count == 0) null else Dismissal(at, count)
    }

    /**
     * "Dismiss all": every episode in New episodes listed at or below [through], the newest row the owner saw,
     * including older pages Home hasn't loaded. One that arrived after the list was shown is newer, so it stays.
     * Null when there was nothing to dismiss.
     */
    suspend fun dismissAll(through: Episode): Dismissal? = db.withTransaction {
        val at = nextTime()
        val count = db.episodes().dismissThrough(through.publishedAt, through.id, at)
        if (count == 0) null else Dismissal(at, count)
    }

    /** Puts back exactly the episodes [dismissal] took. Returns how many came back. */
    suspend fun undo(dismissal: Dismissal): Int = db.episodes().undismiss(dismissal.at)

    /**
     * A time no stored dismissal has: now, or just after the latest one. Called inside the write's transaction. A
     * hand-made backup could hold the largest time there is; then dismissals share `now`, and an Undo could put back
     * more than its own (never fewer).
     */
    private suspend fun nextTime(): Long {
        val now = clock()
        val newest = db.episodes().newestDismissal() ?: return now
        return if (newest in now until Long.MAX_VALUE) newest + 1 else now
    }
}
