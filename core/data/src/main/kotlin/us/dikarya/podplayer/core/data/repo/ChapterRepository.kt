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
import us.dikarya.podplayer.core.data.db.ChapterEntity
import us.dikarya.podplayer.core.data.db.ChapterSourceEntity
import us.dikarya.podplayer.core.data.db.PodDatabase
import us.dikarya.podplayer.core.model.Chapter
import us.dikarya.podplayer.core.model.ChapterProblem
import us.dikarya.podplayer.core.model.ChapterSource
import us.dikarya.podplayer.core.net.UrlPolicy
import us.dikarya.podplayer.core.net.Validators
import us.dikarya.podplayer.core.net.redact

/** The feed's chapters address for an episode and the type the feed declared. [url] is a secret. */
data class ChapterAddress(val url: String, val type: String?) {
    override fun toString() = "ChapterAddress(${redact(url)}, $type)"
}

/** What is stored about one chapter source of an episode. */
data class ChapterSourceState(
    val source: ChapterSource,
    val url: String?,
    val validators: Validators,
    val fileCompletedAt: Long?,
    val attemptAt: Long,
    val successAt: Long?,
    val problem: ChapterProblem?,
    val chosen: Boolean,
    val count: Int,
) {
    override fun toString() =
        "ChapterSourceState($source, url=${url?.let(::redact)}, attemptAt=$attemptAt, successAt=$successAt, problem=$problem, " +
            "chosen=$chosen, count=$count)"
}

/** Which source the player uses after a change, and whether that changed (the caller logs a change). */
data class ChapterChoice(val source: ChapterSource?, val count: Int, val changed: Boolean)

/**
 * Chapters per episode and source (M2-S1). Every write records the choice: feed chapters win over file chapters
 * when the feed's list has any; otherwise the file's; otherwise none. A failed try keeps the last good chapters.
 * Writes for an episode that no longer exists do nothing and return null.
 */
class ChapterRepository internal constructor(private val db: PodDatabase, private val clock: () -> Long) {
    /** The chosen chapters of [episodeId], sorted by start, as they change. */
    fun chosen(episodeId: Long): Flow<List<Chapter>> =
        db.chapters().observeChosen(episodeId).map { rows -> rows.map { it.toModel() } }.distinctUntilChanged()

    suspend fun chosenNow(episodeId: Long): List<Chapter> = db.chapters().chosen(episodeId).map { it.toModel() }

    suspend fun chapters(episodeId: Long, source: ChapterSource): List<Chapter> =
        db.chapters().chapters(episodeId, source).map { it.toModel() }

    /** The feed's chapters address for [episodeId], or null when it has none (or the episode is gone). */
    suspend fun address(episodeId: Long): ChapterAddress? =
        db.chapters().address(episodeId)?.let { row -> row.chaptersUrl?.let { ChapterAddress(it, row.chaptersType) } }

    suspend fun state(episodeId: Long, source: ChapterSource): ChapterSourceState? = db.withTransaction {
        db.chapters().source(episodeId, source)?.let { row ->
            ChapterSourceState(
                source = row.source,
                url = row.url,
                validators = Validators.of(row.etag, row.lastModified),
                fileCompletedAt = row.fileCompletedAt,
                attemptAt = row.attemptAt,
                successAt = row.successAt,
                problem = row.problem,
                chosen = row.chosen,
                count = db.chapters().count(episodeId, source),
            )
        }
    }

    /** A good read: [chapters] replace that source's chapters. */
    suspend fun saveChapters(
        episodeId: Long,
        source: ChapterSource,
        chapters: List<Chapter>,
        url: String? = null,
        validators: Validators = Validators.None,
        fileCompletedAt: Long? = null,
    ): ChapterChoice? = db.withTransaction {
        if (!db.episodes().exists(episodeId)) return@withTransaction null
        val now = clock()
        db.chapters().deleteChapters(episodeId, source)
        db.chapters().insertChapters(
            chapters.take(MAX_CHAPTERS).mapIndexed { i, c ->
                ChapterEntity(episodeId, source, i, c.startMs, c.endMs, c.title?.take(MAX_TITLE), c.url?.takeIf { it.length <= MAX_URL }, c.toc)
            },
        )
        val old = db.chapters().source(episodeId, source)
        db.chapters().upsertSource(
            ChapterSourceEntity(
                episodeId = episodeId,
                source = source,
                url = url?.take(MAX_SOURCE_URL),
                etag = validators.etag,
                lastModified = validators.lastModified,
                fileCompletedAt = fileCompletedAt,
                attemptAt = now,
                successAt = now,
                problem = null,
                chosen = old?.chosen ?: false,
            ),
        )
        choose(episodeId)
    }

    /**
     * The source answered "not modified" ([ChapterSource.Feed] only): the stored chapters are still good.
     */
    suspend fun stillGood(episodeId: Long, source: ChapterSource): ChapterChoice? = db.withTransaction {
        val old = db.chapters().source(episodeId, source) ?: return@withTransaction null
        val now = clock()
        db.chapters().upsertSource(old.copy(attemptAt = now, successAt = now, problem = null))
        choose(episodeId)
    }

    /**
     * A failed try. The chapters stay; so do the validators, unless [url] is a different address than the one they
     * belong to.
     */
    suspend fun saveProblem(
        episodeId: Long,
        source: ChapterSource,
        problem: ChapterProblem,
        url: String? = null,
        fileCompletedAt: Long? = null,
    ): ChapterChoice? = db.withTransaction {
        if (!db.episodes().exists(episodeId)) return@withTransaction null
        val old = db.chapters().source(episodeId, source)
        val sameAddress = old != null && old.url == url
        db.chapters().upsertSource(
            ChapterSourceEntity(
                episodeId = episodeId,
                source = source,
                url = url?.take(MAX_SOURCE_URL),
                etag = if (sameAddress) old?.etag else null,
                lastModified = if (sameAddress) old?.lastModified else null,
                fileCompletedAt = fileCompletedAt ?: old?.fileCompletedAt,
                attemptAt = clock(),
                successAt = old?.successAt,
                problem = problem,
                chosen = old?.chosen ?: false,
            ),
        )
        choose(episodeId)
    }

    /** Forgets a source and its chapters (the download is gone, or the feed no longer names a chapters file). */
    suspend fun drop(episodeId: Long, source: ChapterSource): ChapterChoice? = db.withTransaction {
        if (db.chapters().source(episodeId, source) == null) return@withTransaction null
        val before = db.chapters().chosenSource(episodeId)
        db.chapters().deleteChapters(episodeId, source)
        db.chapters().deleteSource(episodeId, source)
        choose(episodeId, before)
    }

    private suspend fun choose(episodeId: Long): ChapterChoice = choose(episodeId, db.chapters().chosenSource(episodeId))

    private suspend fun choose(episodeId: Long, before: ChapterSource?): ChapterChoice {
        val feed = db.chapters().count(episodeId, ChapterSource.Feed)
        val file = db.chapters().count(episodeId, ChapterSource.File)
        val (source, count) = when {
            feed > 0 -> ChapterSource.Feed to feed
            file > 0 -> ChapterSource.File to file
            else -> null to 0
        }
        db.chapters().choose(episodeId, source)
        return ChapterChoice(source, count, changed = source != before)
    }

    private fun ChapterEntity.toModel() = Chapter(startMs = startMs, endMs = endMs, title = title, url = url, toc = toc)

    companion object {
        /** Belt and braces: ChapterRules already holds every list to these. A longer link is dropped, never cut. */
        const val MAX_CHAPTERS = 1_000
        const val MAX_TITLE = 200
        const val MAX_URL = 2_048

        /**
         * The address a source was fetched from, kept whole: the loader compares it with the episode's for the recheck
         * wait, the validators and the backoff, so it holds every address the URL policy accepts (and the episode row
         * keeps), not the chapter-link limit (Codex and CodeRabbit review, PR #31).
         */
        const val MAX_SOURCE_URL = UrlPolicy.MAX_URL_LENGTH
    }
}
