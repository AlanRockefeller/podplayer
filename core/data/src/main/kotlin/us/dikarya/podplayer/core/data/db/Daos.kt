/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.data.db

import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow
import us.dikarya.podplayer.core.model.BreakCategory
import us.dikarya.podplayer.core.model.ChapterSource

/*
 * DATA-7: list queries re-run whenever their tables change (media_files every second while a download runs), so
 * they read only the columns a list shows. Notes, descriptions and extras (up to half a megabyte a row) come back
 * null; one episode's or one show's own query has everything.
 */

/** An episode row for lists, from `episodes e`: every column but notes and extras, which read as null. */
internal const val EPISODE_LIST_COLUMNS =
    "e.id, e.feedId, e.guid, e.title, e.publishedAt, e.firstSeenAt, e.enclosureUrl, e.enclosureType, " +
        "e.enclosureLength, e.durationMs, NULL AS notes, e.imageUrl, e.link, e.season, e.episodeNumber, e.chaptersUrl, " +
        "e.chaptersType, NULL AS extrasJson, e.fingerprint, e.inFeed, e.removedFromFeedAt, e.starred, e.starredAt, " +
        "e.autoDownloadedAt, e.dismissedAt"

/** A feed row for lists: every column but the description, categories and extras, which read as null. */
internal const val FEED_LIST_COLUMNS =
    "id, url, ownerApprovedHost, title, link, NULL AS description, author, imageUrl, NULL AS categoriesJson, " +
        "podcastGuid, NULL AS extrasJson, subscribedAt, etag, lastModified, lastRefreshSuccessAt, lastRefreshErrorAt, " +
        "lastRefreshError, consecutiveFailures, nextRefreshAt, subscribed"

/** What the episode merge needs from each stored episode of a feed. */
data class MergeRow(
    val id: Long,
    val guid: String?,
    val enclosureUrl: String,
    val title: String?,
    val publishedAt: Long,
    val fingerprint: String,
    val inFeed: Boolean,
)

/** The columns a refresh may change. Played state, position, queue and downloads live in other tables. */
data class EpisodeFeedFields(
    val id: Long,
    val guid: String?,
    val title: String?,
    val publishedAt: Long,
    val enclosureUrl: String,
    val enclosureType: String?,
    val enclosureLength: Long?,
    val durationMs: Long?,
    val notes: String?,
    val imageUrl: String?,
    val link: String?,
    val season: Int?,
    val episodeNumber: Int?,
    val chaptersUrl: String?,
    val chaptersType: String?,
    val extrasJson: String?,
    val fingerprint: String,
)

/** What a refresh reads about a feed: no description or extras, so a row too big to read (DATA-1) can't stop it. */
data class FeedRefreshRow(
    val id: Long,
    val url: String,
    val ownerApprovedHost: String?,
    val etag: String?,
    val lastModified: String?,
    val consecutiveFailures: Int,
    val nextRefreshAt: Long?,
)

/** A subscribed feed's address, current or previous (UI1-4). */
data class FeedAddress(val url: String, val feedId: Long, val isCurrent: Boolean)

/** A feed's newest episode date (Library's sort). */
data class FeedNewest(val feedId: Long, val newest: Long)

/**
 * A row of Home's New episodes, with the highest episode id stored when the list was read (the same for every row).
 * Ids only grow (AUTOINCREMENT), so it marks which episodes existed when the list was drawn (M2-S4 review, PR #34).
 */
data class LatestEpisodeRow(@Embedded val episode: EpisodeEntity, val newestStoredId: Long)

/** The columns a refresh may change on a feed. */
data class FeedChannelFields(
    val id: Long,
    val title: String?,
    val link: String?,
    val description: String?,
    val author: String?,
    val imageUrl: String?,
    val categoriesJson: String?,
    val podcastGuid: String?,
    val extrasJson: String?,
)

@Dao
interface FeedDao {
    /** The library: subscribed shows only. */
    @Query("SELECT $FEED_LIST_COLUMNS FROM feeds WHERE subscribed = 1 ORDER BY title COLLATE NOCASE, id")
    fun observeSubscribed(): Flow<List<FeedEntity>>

    /** Every show, kept-aside ones too: for naming the show of an episode wherever it is listed. */
    @Query("SELECT $FEED_LIST_COLUMNS FROM feeds ORDER BY title COLLATE NOCASE, id")
    fun observeAll(): Flow<List<FeedEntity>>

    @Query("SELECT * FROM feeds WHERE id = :id")
    fun observe(id: Long): Flow<FeedEntity?>

    @Query("SELECT * FROM feeds WHERE id = :id")
    suspend fun get(id: Long): FeedEntity?

    @Query("SELECT * FROM feeds WHERE url = :url")
    suspend fun getByUrl(url: String): FeedEntity?

    @Query("SELECT id, url, ownerApprovedHost, etag, lastModified, consecutiveFailures, nextRefreshAt FROM feeds WHERE id = :id")
    suspend fun refreshRow(id: Long): FeedRefreshRow?

    @Query("SELECT consecutiveFailures FROM feeds WHERE id = :id")
    suspend fun consecutiveFailures(id: Long): Int?

    /** The feed that had [url] before a 301/308 moved it (UI1-4), if any. */
    @Query("SELECT feedId FROM feed_previous_urls WHERE url = :url")
    suspend fun movedFrom(url: String): Long?

    @Upsert
    suspend fun upsertPreviousUrl(previous: FeedPreviousUrlEntity)

    @Query("DELETE FROM feed_previous_urls WHERE url = :url")
    suspend fun deletePreviousUrl(url: String): Int

    /** Keeps the [keep] most recent previous addresses of [feedId]. */
    @Query(
        """DELETE FROM feed_previous_urls WHERE feedId = :feedId AND url NOT IN
           (SELECT url FROM feed_previous_urls WHERE feedId = :feedId ORDER BY movedAt DESC, rowid DESC LIMIT :keep)""",
    )
    suspend fun trimPreviousUrls(feedId: Long, keep: Int): Int

    /** Every address of every subscribed show: its current one and the ones it moved from. */
    @Query(
        """SELECT url, id AS feedId, 1 AS isCurrent FROM feeds WHERE subscribed = 1
           UNION ALL
           SELECT p.url, p.feedId, 0 AS isCurrent FROM feed_previous_urls p JOIN feeds f ON f.id = p.feedId WHERE f.subscribed = 1""",
    )
    fun observeSubscribedAddresses(): Flow<List<FeedAddress>>

    /** Whether the feed exists, without reading its row (which might be too big to read, DATA-1). */
    @Query("SELECT EXISTS(SELECT 1 FROM feeds WHERE id = :id)")
    suspend fun exists(id: Long): Boolean

    @Query("SELECT * FROM feeds ORDER BY id")
    suspend fun all(): List<FeedEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(feed: FeedEntity): Long

    @Update(entity = FeedEntity::class)
    suspend fun updateChannel(fields: FeedChannelFields): Int

    @Query("UPDATE feeds SET ownerApprovedHost = :host WHERE id = :id")
    suspend fun setOwnerApprovedHost(id: Long, host: String?): Int

    /** Subscribed shows: what "refresh all" fetches. A kept-aside show is never fetched in the background. */
    @Query("SELECT id FROM feeds WHERE subscribed = 1 ORDER BY id")
    suspend fun allIds(): List<Long>

    /** Subscribed feeds not backing off: never failed, or their retry time has come. */
    @Query("SELECT id FROM feeds WHERE subscribed = 1 AND (nextRefreshAt IS NULL OR nextRefreshAt <= :now) ORDER BY id")
    suspend fun dueIds(now: Long): List<Long>

    /** Turns a kept-aside show into a subscription; returns the rows changed (0 when it already was one). */
    @Query("UPDATE feeds SET subscribed = 1, subscribedAt = :at WHERE id = :id AND subscribed = 0")
    suspend fun markSubscribed(id: Long, at: Long): Int

    /** A kept-aside show was opened again: [at] becomes its "kept aside at" time (subscribedAt). */
    @Query("UPDATE feeds SET subscribedAt = :at WHERE id = :id AND subscribed = 0")
    suspend fun touchKeptAside(id: Long, at: Long): Int

    /**
     * Kept-aside shows nothing is using any more: kept aside and last played before [before], and no episode
     * queued, with a download (any state, so no file is left behind), starred, started and unfinished, or loaded in
     * the player ([loadedEpisodeId]).
     */
    @Query(
        """SELECT f.id FROM feeds f WHERE f.subscribed = 0 AND f.subscribedAt < :before AND NOT EXISTS (
             SELECT 1 FROM episodes e WHERE e.feedId = f.id AND (
               e.starred = 1 OR e.id = :loadedEpisodeId
               OR EXISTS (SELECT 1 FROM queue_entries q WHERE q.episodeId = e.id)
               OR EXISTS (SELECT 1 FROM media_files m WHERE m.episodeId = e.id)
               OR EXISTS (SELECT 1 FROM playback_records p WHERE p.episodeId = e.id
                          AND ((p.played = 0 AND p.positionMs > 0) OR p.updatedAt >= :before))))
           ORDER BY f.id""",
    )
    suspend fun unusedKeptAsideIds(loadedEpisodeId: Long?, before: Long): List<Long>

    /** True when any episode of [feedId] holds owner data: a star, a queue entry, a download, or a playback record. */
    @Query(
        """SELECT EXISTS (SELECT 1 FROM episodes e WHERE e.feedId = :feedId AND (
             e.starred = 1
             OR EXISTS (SELECT 1 FROM queue_entries q WHERE q.episodeId = e.id)
             OR EXISTS (SELECT 1 FROM media_files m WHERE m.episodeId = e.id)
             OR EXISTS (SELECT 1 FROM playback_records p WHERE p.episodeId = e.id)))""",
    )
    suspend fun holdsOwnerData(feedId: Long): Boolean

    @Query(
        """UPDATE feeds SET etag = :etag, lastModified = :lastModified, lastRefreshSuccessAt = :at,
           consecutiveFailures = 0, nextRefreshAt = NULL WHERE id = :id""",
    )
    suspend fun recordSuccess(id: Long, etag: String?, lastModified: String?, at: Long): Int

    /** A 304: the stored validators are still the right ones. */
    @Query("UPDATE feeds SET lastRefreshSuccessAt = :at, consecutiveFailures = 0, nextRefreshAt = NULL WHERE id = :id")
    suspend fun recordNotModified(id: Long, at: Long): Int

    @Query(
        """UPDATE feeds SET lastRefreshErrorAt = :at, lastRefreshError = :message, consecutiveFailures = :failures,
           nextRefreshAt = :nextAt WHERE id = :id""",
    )
    suspend fun recordFailure(id: Long, message: String, at: Long, failures: Int, nextAt: Long): Int

    @Query("UPDATE feeds SET url = :url WHERE id = :id")
    suspend fun setUrl(id: Long, url: String): Int

    @Query("DELETE FROM feeds WHERE id = :id")
    suspend fun delete(id: Long): Int
}

@Dao
interface EpisodeDao {
    @Query("SELECT id, guid, enclosureUrl, title, publishedAt, fingerprint, inFeed FROM episodes WHERE feedId = :feedId")
    suspend fun mergeRows(feedId: Long): List<MergeRow>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertAll(episodes: List<EpisodeEntity>): List<Long>

    @Update(entity = EpisodeEntity::class)
    suspend fun updateFromFeed(fields: List<EpisodeFeedFields>): Int

    @Query("UPDATE episodes SET inFeed = 0, removedFromFeedAt = :at WHERE id IN (:ids)")
    suspend fun markNotInFeed(ids: List<Long>, at: Long): Int

    @Query("UPDATE episodes SET inFeed = 1, removedFromFeedAt = NULL WHERE id IN (:ids)")
    suspend fun markBackInFeed(ids: List<Long>): Int

    @Query("SELECT * FROM episodes WHERE id = :id")
    suspend fun get(id: Long): EpisodeEntity?

    @Query("SELECT * FROM episodes WHERE id = :id")
    fun observe(id: Long): Flow<EpisodeEntity?>

    @Query("SELECT $EPISODE_LIST_COLUMNS FROM episodes e WHERE e.feedId = :feedId ORDER BY e.publishedAt DESC, e.id DESC")
    fun observeForFeed(feedId: Long): Flow<List<EpisodeEntity>>

    /**
     * Home's New episodes (M2-S4): subscribed shows' episodes still in their feed and not dismissed, newest first.
     * Each row carries the highest episode id stored, read in the same statement so it matches the list exactly.
     */
    @Query(
        """SELECT $EPISODE_LIST_COLUMNS, (SELECT MAX(id) FROM episodes) AS newestStoredId
           FROM episodes e JOIN feeds f ON f.id = e.feedId
           WHERE e.inFeed = 1 AND f.subscribed = 1 AND e.dismissedAt IS NULL
           ORDER BY e.publishedAt DESC, e.id DESC LIMIT :limit""",
    )
    fun observeLatest(limit: Int): Flow<List<LatestEpisodeRow>>

    /** The latest dismissal time stored, or null when nothing is dismissed. */
    @Query("SELECT MAX(dismissedAt) FROM episodes")
    suspend fun newestDismissal(): Long?

    /**
     * The first time at or after [now] that no stored dismissal has: [now] itself, or just after a stored one.
     * Null only when every time from [now] to the largest is taken.
     */
    @Query(
        """SELECT MIN(t) FROM (
             SELECT :now AS t
             UNION ALL SELECT dismissedAt + 1 FROM episodes WHERE dismissedAt >= :now AND dismissedAt < 9223372036854775807
           ) WHERE t NOT IN (SELECT dismissedAt FROM episodes WHERE dismissedAt IS NOT NULL)""",
    )
    suspend fun firstUnusedDismissalTime(now: Long): Long?

    @Query("UPDATE episodes SET dismissedAt = :at WHERE id = :id AND dismissedAt IS NULL")
    suspend fun dismiss(id: Long, at: Long): Int

    /**
     * Dismisses every episode in New episodes listed at or below the row ([publishedAt], [id]) in its order
     * (newest first, then the higher id) that was stored when the list was drawn ([newestStoredId] or lower):
     * what "Dismiss all" covers. One stored later was never on screen, whatever its date.
     */
    @Query(
        """UPDATE episodes SET dismissedAt = :at WHERE dismissedAt IS NULL AND inFeed = 1
             AND feedId IN (SELECT id FROM feeds WHERE subscribed = 1)
             AND id <= :newestStoredId
             AND (publishedAt < :publishedAt OR (publishedAt = :publishedAt AND id <= :id))""",
    )
    suspend fun dismissThrough(publishedAt: Long, id: Long, newestStoredId: Long, at: Long): Int

    /**
     * Dismisses those of [ids] (rows "Dismiss all" was drawn over) still in New episodes, wherever a refresh has
     * since dated them: one drawn below the top row stays taken even if its date now sorts above it.
     */
    @Query(
        """UPDATE episodes SET dismissedAt = :at WHERE dismissedAt IS NULL AND inFeed = 1
             AND feedId IN (SELECT id FROM feeds WHERE subscribed = 1)
             AND id IN (:ids)""",
    )
    suspend fun dismissListed(ids: List<Long>, at: Long): Int

    /** Undoes the dismissal made at [at]: those episodes, and only those, are back in New episodes. */
    @Query("UPDATE episodes SET dismissedAt = NULL WHERE dismissedAt = :at")
    suspend fun undismiss(at: Long): Int

    @Query("SELECT feedId, MAX(publishedAt) AS newest FROM episodes GROUP BY feedId")
    fun observeNewestPerFeed(): Flow<List<FeedNewest>>

    @Query("SELECT COUNT(*) FROM episodes WHERE feedId = :feedId")
    suspend fun countForFeed(feedId: Long): Int

    @Query("SELECT EXISTS(SELECT 1 FROM episodes WHERE id = :id)")
    suspend fun exists(id: Long): Boolean

    /** [starredAt] is null exactly when [starred] is false (StarredRepository). */
    @Query("UPDATE episodes SET starred = :starred, starredAt = :starredAt WHERE id = :id")
    suspend fun setStarred(id: Long, starred: Boolean, starredAt: Long?): Int

    /**
     * Starred episodes, newest starred first. [pattern] is a LIKE pattern with `\` as the escape character, or
     * null for every one. SQLite's LIKE ignores case for ASCII letters only.
     */
    @Query(
        """SELECT $EPISODE_LIST_COLUMNS FROM episodes e JOIN feeds f ON f.id = e.feedId
           WHERE e.starred = 1 AND (:pattern IS NULL OR e.title LIKE :pattern ESCAPE '\' OR f.title LIKE :pattern ESCAPE '\')
           ORDER BY e.starredAt DESC, e.id DESC LIMIT :limit""",
    )
    fun observeStarred(pattern: String?, limit: Int): Flow<List<EpisodeEntity>>

    @Query("SELECT id FROM episodes WHERE feedId = :feedId AND starred = 1")
    fun observeStarredIds(feedId: Long): Flow<List<Long>>

    /**
     * Episodes with a download that hasn't failed: ones still on their way first (latest change first), then
     * finished ones, newest finished first.
     */
    @Query(
        """SELECT $EPISODE_LIST_COLUMNS FROM episodes e JOIN media_files m ON m.episodeId = e.id
           WHERE m.state != 'Failed'
           ORDER BY m.state = 'Complete', COALESCE(m.completedAt, m.updatedAt) DESC, e.id DESC LIMIT :limit""",
    )
    fun observeDownloaded(limit: Int): Flow<List<EpisodeEntity>>
}

@Dao
interface MediaFileDao {
    @Query("SELECT * FROM media_files WHERE episodeId = :episodeId")
    suspend fun get(episodeId: Long): MediaFileEntity?

    @Query("SELECT * FROM media_files WHERE episodeId = :episodeId")
    fun observe(episodeId: Long): Flow<MediaFileEntity?>

    @Query("SELECT * FROM media_files ORDER BY episodeId")
    suspend fun all(): List<MediaFileEntity>

    @Query("SELECT * FROM media_files WHERE state = 'Complete' ORDER BY completedAt DESC")
    fun observeComplete(): Flow<List<MediaFileEntity>>

    @Query("SELECT * FROM media_files ORDER BY episodeId")
    fun observeAll(): Flow<List<MediaFileEntity>>

    @Query("SELECT m.* FROM media_files m JOIN episodes e ON e.id = m.episodeId WHERE e.feedId = :feedId ORDER BY m.episodeId")
    suspend fun forFeed(feedId: Long): List<MediaFileEntity>

    /** Bytes on disk for every download but one: what the storage cap leaves for that one. */
    @Query("SELECT COALESCE(SUM(bytesDownloaded), 0) FROM media_files WHERE episodeId != :exceptEpisodeId")
    suspend fun usedBytesExcept(exceptEpisodeId: Long): Long

    @Query("UPDATE media_files SET etag = :etag, lastModified = :lastModified WHERE episodeId = :episodeId")
    suspend fun setValidators(episodeId: Long, etag: String?, lastModified: String?): Int

    @Query(
        """UPDATE media_files SET state = 'Complete', bytesDownloaded = :bytes, totalBytes = :bytes,
           probedDurationMs = :durationMs, mimeType = :mimeType, completedAt = :at, updatedAt = :at
           WHERE episodeId = :episodeId""",
    )
    suspend fun markComplete(episodeId: Long, bytes: Long, durationMs: Long, mimeType: String?, at: Long): Int

    @Upsert
    suspend fun upsert(file: MediaFileEntity)

    @Query("DELETE FROM media_files WHERE episodeId = :episodeId")
    suspend fun delete(episodeId: Long): Int
}

@Dao
interface QueueDao {
    @Query("SELECT * FROM queue_entries ORDER BY position, addedAt")
    fun observe(): Flow<List<QueueEntryEntity>>

    @Query("SELECT * FROM queue_entries ORDER BY position, addedAt")
    suspend fun all(): List<QueueEntryEntity>

    @Query("SELECT $EPISODE_LIST_COLUMNS FROM queue_entries q JOIN episodes e ON e.id = q.episodeId ORDER BY q.position, q.addedAt")
    fun observeEpisodes(): Flow<List<EpisodeEntity>>

    @Upsert
    suspend fun upsertAll(entries: List<QueueEntryEntity>)

    @Query("DELETE FROM queue_entries WHERE episodeId = :episodeId")
    suspend fun delete(episodeId: Long): Int

    @Query("DELETE FROM queue_entries")
    suspend fun clear()
}

@Dao
interface PlaybackDao {
    @Query("SELECT * FROM playback_records WHERE episodeId = :episodeId")
    suspend fun get(episodeId: Long): PlaybackRecordEntity?

    @Query("SELECT * FROM playback_records WHERE episodeId = :episodeId")
    fun observe(episodeId: Long): Flow<PlaybackRecordEntity?>

    @Query("SELECT p.* FROM playback_records p JOIN episodes e ON e.id = p.episodeId WHERE e.feedId = :feedId")
    fun observeForFeed(feedId: Long): Flow<List<PlaybackRecordEntity>>

    /** Records of every episode with a download row: Library › Downloads, with no id list to cap. */
    @Query("SELECT p.* FROM playback_records p JOIN media_files m ON m.episodeId = p.episodeId")
    fun observeForDownloads(): Flow<List<PlaybackRecordEntity>>

    /** Callers keep [ids] under SQLite's variable limit. */
    @Query("SELECT * FROM playback_records WHERE episodeId IN (:ids)")
    fun observeFor(ids: List<Long>): Flow<List<PlaybackRecordEntity>>

    @Upsert
    suspend fun upsert(record: PlaybackRecordEntity)

    /** Started and not finished, most recent first: Home's Continue card and Android Auto's Continue. */
    @Query(
        """SELECT $EPISODE_LIST_COLUMNS FROM playback_records p JOIN episodes e ON e.id = p.episodeId
           WHERE p.played = 0 AND p.positionMs > 0 ORDER BY p.updatedAt DESC LIMIT :limit""",
    )
    fun observeInProgress(limit: Int): Flow<List<EpisodeEntity>>
}

@Dao
interface FeedSettingsDao {
    @Query("SELECT * FROM feed_settings WHERE feedId = :feedId")
    suspend fun get(feedId: Long): FeedSettingsEntity?

    @Query("SELECT * FROM feed_settings WHERE feedId = :feedId")
    fun observe(feedId: Long): Flow<FeedSettingsEntity?>

    @Upsert
    suspend fun upsert(settings: FeedSettingsEntity)
}

/** What auto-download and clean-up read (SPEC §9). See DownloadRulesRepository for the rules. */
@Dao
interface DownloadRulesDao {
    /**
     * FEED-2, SPEC §9 "no flood on the first refresh": an item with no readable date is stored at its first-seen
     * time (SPEC §4, publishedAt = firstSeenAt), which is after the owner subscribed. So the undated items of a
     * show's first stored refresh (the earliest firstSeenAt) are back catalogue, not new; undated ones seen later
     * are new, and dated ones always go by their own date.
     */
    @Query(
        """SELECT e.* FROM episodes e JOIN feed_settings s ON s.feedId = e.feedId JOIN feeds f ON f.id = e.feedId
           WHERE f.subscribed = 1 AND s.autoDownloadSince IS NOT NULL AND e.publishedAt > s.autoDownloadSince AND e.inFeed = 1
             AND e.autoDownloadedAt IS NULL
             AND NOT (e.publishedAt = e.firstSeenAt
               AND e.firstSeenAt = (SELECT MIN(o.firstSeenAt) FROM episodes o WHERE o.feedId = e.feedId))
             AND NOT EXISTS (SELECT 1 FROM media_files m WHERE m.episodeId = e.id)
             AND NOT EXISTS (SELECT 1 FROM playback_records p WHERE p.episodeId = e.id AND p.played = 1)
           ORDER BY e.publishedAt, e.id LIMIT :limit""",
    )
    suspend fun autoDownloadCandidates(limit: Int): List<EpisodeEntity>

    @Query(
        """SELECT e.* FROM episodes e
           WHERE e.starred = 1 AND e.autoDownloadedAt IS NULL
             AND NOT EXISTS (SELECT 1 FROM media_files m WHERE m.episodeId = e.id)
           ORDER BY e.starredAt DESC, e.id DESC LIMIT :limit""",
    )
    suspend fun starredNotDownloaded(limit: Int): List<EpisodeEntity>

    @Query("UPDATE episodes SET autoDownloadedAt = :at WHERE id = :id")
    suspend fun markAutoQueued(id: Long, at: Long): Int

    @Query(
        """SELECT m.episodeId AS episodeId,
             CASE WHEN m.state = 'Complete' THEN m.completedAt ELSE m.updatedAt END AS completedAt,
             COALESCE(p.played, 0) AS played,
             CASE WHEN p.played = 1 THEN p.updatedAt ELSE NULL END AS playedAt, e.starred AS starred,
             EXISTS (SELECT 1 FROM queue_entries q WHERE q.episodeId = m.episodeId) AS queued,
             m.state <> 'Complete' AS partial
           FROM media_files m JOIN episodes e ON e.id = m.episodeId
           LEFT JOIN playback_records p ON p.episodeId = m.episodeId
           WHERE (m.state = 'Complete' OR (m.state IN ('Paused', 'Failed') AND m.bytesDownloaded > 0))
             AND (:episodeId IS NULL OR m.episodeId = :episodeId)
           ORDER BY m.episodeId""",
    )
    suspend fun cleanUpCandidates(episodeId: Long?): List<us.dikarya.podplayer.core.data.repo.CleanUpCandidate>

    @Query("SELECT COUNT(*) FROM playback_records WHERE played = 1")
    fun observePlayedCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM episodes WHERE starred = 1")
    fun observeStarredCount(): Flow<Int>
}

@Dao
interface EpisodeActionDao {
    @Insert
    suspend fun insert(action: EpisodeActionEntity): Long

    @Query("SELECT * FROM episode_actions WHERE synced = 0 ORDER BY id LIMIT :limit")
    suspend fun unsynced(limit: Int): List<EpisodeActionEntity>

    @Query("UPDATE episode_actions SET synced = 1 WHERE id IN (:ids)")
    suspend fun markSynced(ids: List<Long>): Int

    @Query("SELECT * FROM episode_actions ORDER BY id")
    suspend fun all(): List<EpisodeActionEntity>
}

@Dao
interface LogDao {
    @Insert
    suspend fun insertRefresh(entry: RefreshLogEntity): Long

    @Insert
    suspend fun insertDownload(entry: DownloadLogEntity): Long

    @Query("SELECT * FROM refresh_log WHERE feedId = :feedId ORDER BY at DESC, id DESC LIMIT :limit")
    fun observeRefresh(feedId: Long, limit: Int): Flow<List<RefreshLogEntity>>

    @Query("SELECT * FROM refresh_log ORDER BY at DESC, id DESC LIMIT :limit")
    fun observeAllRefresh(limit: Int): Flow<List<RefreshLogEntity>>

    @Query("SELECT * FROM download_log ORDER BY at DESC, id DESC LIMIT :limit")
    fun observeDownloads(limit: Int): Flow<List<DownloadLogEntity>>

    @Query("SELECT * FROM download_log WHERE episodeId = :episodeId ORDER BY at DESC, id DESC LIMIT :limit")
    fun observeDownloadsFor(episodeId: Long, limit: Int): Flow<List<DownloadLogEntity>>

    @Query("SELECT * FROM download_log WHERE event = :event AND id > :afterId AND at >= :since ORDER BY id ASC LIMIT :limit")
    suspend fun downloadsAfter(event: DownloadEvent, afterId: Long, since: Long, limit: Int): List<DownloadLogEntity>

    @Query("DELETE FROM refresh_log WHERE id NOT IN (SELECT id FROM refresh_log ORDER BY id DESC LIMIT :keep)")
    suspend fun trimRefresh(keep: Int): Int

    @Query("DELETE FROM download_log WHERE id NOT IN (SELECT id FROM download_log ORDER BY id DESC LIMIT :keep)")
    suspend fun trimDownloads(keep: Int): Int

    @Insert
    suspend fun insertPosition(entry: PositionLogEntity): Long

    @Query("SELECT * FROM position_log ORDER BY at DESC, id DESC LIMIT :limit")
    fun observePositions(limit: Int): Flow<List<PositionLogEntity>>

    @Query("DELETE FROM position_log WHERE id NOT IN (SELECT id FROM position_log ORDER BY id DESC LIMIT :keep)")
    suspend fun trimPositions(keep: Int): Int

    @Insert
    suspend fun insertAdSkip(entry: AdSkipEntity): Long

    /** The first Undo's time stays. */
    @Query("UPDATE ad_skips SET undoneAt = :at WHERE id = :id AND undoneAt IS NULL")
    suspend fun markAdSkipUndone(id: Long, at: Long): Int

    @Query("SELECT * FROM ad_skips ORDER BY at DESC, id DESC LIMIT :limit")
    fun observeAdSkips(limit: Int): Flow<List<AdSkipEntity>>

    @Query("SELECT * FROM ad_skips WHERE id = :id")
    suspend fun adSkip(id: Long): AdSkipEntity?

    /** M2-S7: a skip counts as a correction once. */
    @Query("UPDATE ad_skips SET correctedAt = :at WHERE id = :id AND correctedAt IS NULL")
    suspend fun markAdSkipCorrected(id: Long, at: Long): Int

    @Query("DELETE FROM ad_skips WHERE id NOT IN (SELECT id FROM ad_skips ORDER BY id DESC LIMIT :keep)")
    suspend fun trimAdSkips(keep: Int): Int
}

/** The feed's chapters address for an episode, as stored with it. */
data class ChapterAddressRow(val chaptersUrl: String?, val chaptersType: String?)

@Dao
interface ChapterDao {
    @Query("SELECT * FROM chapters WHERE episodeId = :episodeId AND source = :source ORDER BY idx")
    suspend fun chapters(episodeId: Long, source: ChapterSource): List<ChapterEntity>

    /** The chapters of the source marked chosen, in order; empty when none is. */
    @Query(
        """SELECT c.* FROM chapters c JOIN chapter_sources s ON s.episodeId = c.episodeId AND s.source = c.source
           WHERE c.episodeId = :episodeId AND s.chosen = 1 ORDER BY c.idx""",
    )
    fun observeChosen(episodeId: Long): Flow<List<ChapterEntity>>

    @Query(
        """SELECT c.* FROM chapters c JOIN chapter_sources s ON s.episodeId = c.episodeId AND s.source = c.source
           WHERE c.episodeId = :episodeId AND s.chosen = 1 ORDER BY c.idx""",
    )
    suspend fun chosen(episodeId: Long): List<ChapterEntity>

    @Query("SELECT COUNT(*) FROM chapters WHERE episodeId = :episodeId AND source = :source")
    suspend fun count(episodeId: Long, source: ChapterSource): Int

    @Query("DELETE FROM chapters WHERE episodeId = :episodeId AND source = :source")
    suspend fun deleteChapters(episodeId: Long, source: ChapterSource)

    @Insert
    suspend fun insertChapters(rows: List<ChapterEntity>)

    @Query("SELECT * FROM chapter_sources WHERE episodeId = :episodeId AND source = :source")
    suspend fun source(episodeId: Long, source: ChapterSource): ChapterSourceEntity?

    @Query("SELECT source FROM chapter_sources WHERE episodeId = :episodeId AND chosen = 1")
    suspend fun chosenSource(episodeId: Long): ChapterSource?

    @Upsert
    suspend fun upsertSource(row: ChapterSourceEntity)

    @Query("DELETE FROM chapter_sources WHERE episodeId = :episodeId AND source = :source")
    suspend fun deleteSource(episodeId: Long, source: ChapterSource)

    /** Marks [source] chosen and every other source of the episode not; null marks none. */
    @Query("UPDATE chapter_sources SET chosen = CASE WHEN source = :source THEN 1 ELSE 0 END WHERE episodeId = :episodeId")
    suspend fun choose(episodeId: Long, source: ChapterSource?)

    @Query("SELECT chaptersUrl, chaptersType FROM episodes WHERE id = :episodeId")
    suspend fun address(episodeId: Long): ChapterAddressRow?
}

/** A finished download still to be measured (M2-S2). */
data class LoudnessJobRow(val episodeId: Long, val completedAt: Long, val relativePath: String?)

/** A measurement with its episode's title, for the Developer screen. */
data class LoudnessListRow(
    @androidx.room.Embedded val loudness: LoudnessEntity,
    val episodeTitle: String?,
)

@Dao
interface LoudnessDao {
    /** The measurement of the download on the phone now, or null (none, or of an earlier copy). */
    @Query(
        """SELECT l.* FROM loudness l JOIN media_files m ON m.episodeId = l.episodeId
           WHERE l.episodeId = :episodeId AND m.state = 'Complete' AND m.completedAt = l.completedAt""",
    )
    suspend fun current(episodeId: Long): LoudnessEntity?

    @Query(
        """SELECT l.* FROM loudness l JOIN media_files m ON m.episodeId = l.episodeId
           WHERE l.episodeId = :episodeId AND m.state = 'Complete' AND m.completedAt = l.completedAt""",
    )
    fun observeCurrent(episodeId: Long): Flow<LoudnessEntity?>

    /** Finished downloads with no measurement of that very copy, oldest first. */
    @Query(
        """SELECT m.episodeId, m.completedAt, m.relativePath FROM media_files m
           LEFT JOIN loudness l ON l.episodeId = m.episodeId AND l.completedAt = m.completedAt
           WHERE m.state = 'Complete' AND m.completedAt IS NOT NULL AND l.episodeId IS NULL
           ORDER BY m.completedAt LIMIT :limit""",
    )
    suspend fun pending(limit: Int): List<LoudnessJobRow>

    @Query("SELECT COUNT(*) FROM media_files WHERE episodeId = :episodeId AND state = 'Complete' AND completedAt = :completedAt")
    suspend fun isCurrentDownload(episodeId: Long, completedAt: Long): Int

    @Upsert
    suspend fun upsert(row: LoudnessEntity)

    @Query(
        """SELECT l.*, e.title AS episodeTitle FROM loudness l JOIN episodes e ON e.id = l.episodeId
           ORDER BY l.measuredAt DESC LIMIT :limit""",
    )
    fun observeAll(limit: Int): Flow<List<LoudnessListRow>>
}

/** A sound without its PCM, for lists. */
data class SoundTemplateRow(
    val id: Long,
    val feedId: Long,
    val category: BreakCategory,
    val name: String?,
    val lengthMs: Long,
    val createdAt: Long,
    val sourceEpisodeId: Long?,
    val sourceStartMs: Long?,
    val rule: String?,
    val ruleEndTemplateId: Long?,
    val ruleMinutes: Int?,
    val threshold: Float,
    val corrections: Int,
    val buttonOnlySince: Long?,
)

/** A finished download that still needs searching for one of its show's sounds. */
data class SoundScanJobRow(val episodeId: Long, val completedAt: Long, val relativePath: String?, val templateId: Long)

/** A match with its episode's title and its sound's name, for the Developer screen. */
data class SoundMatchListRow(
    @Embedded val match: SoundMatchEntity,
    val episodeTitle: String?,
    val templateName: String?,
    val category: BreakCategory,
)

/** A scan with its episode's title and its sound's name, for the Developer screen. */
data class SoundScanListRow(
    @Embedded val scan: SoundScanEntity,
    val episodeTitle: String?,
    val templateName: String?,
)

@Dao
interface SoundTemplateDao {
    @Insert
    suspend fun insert(template: SoundTemplateEntity): Long

    @Query("SELECT COUNT(*) FROM sound_templates WHERE feedId = :feedId")
    suspend fun count(feedId: Long): Int

    @Query("SELECT COUNT(*) FROM feeds WHERE id = :feedId")
    suspend fun feedExists(feedId: Long): Int

    @Query(
        """SELECT id, feedId, category, name, lengthMs, createdAt, sourceEpisodeId, sourceStartMs, rule, ruleEndTemplateId, ruleMinutes, threshold, corrections, buttonOnlySince FROM sound_templates
           WHERE feedId = :feedId ORDER BY createdAt, id""",
    )
    fun observeForFeed(feedId: Long): Flow<List<SoundTemplateRow>>

    @Query("SELECT id, feedId, category, name, lengthMs, createdAt, sourceEpisodeId, sourceStartMs, rule, ruleEndTemplateId, ruleMinutes, threshold, corrections, buttonOnlySince FROM sound_templates WHERE id = :id")
    suspend fun get(id: Long): SoundTemplateRow?

    @Query("SELECT feedId FROM episodes WHERE id = :episodeId")
    suspend fun feedOfEpisode(episodeId: Long): Long?

    @Query("UPDATE sound_templates SET rule = :rule, ruleEndTemplateId = :endTemplateId, ruleMinutes = :minutes WHERE id = :id")
    suspend fun setRule(id: Long, rule: String, endTemplateId: Long?, minutes: Int?): Int

    /** M2-S7: rules that ended at a sound being deleted go back to none. */
    @Query("UPDATE sound_templates SET rule = 'None', ruleEndTemplateId = NULL, ruleMinutes = NULL WHERE ruleEndTemplateId = :endTemplateId")
    suspend fun clearRulesEndingAt(endTemplateId: Long): Int

    @Query("UPDATE sound_templates SET threshold = :threshold, corrections = :corrections, buttonOnlySince = :buttonOnlySince WHERE id = :id")
    suspend fun setCorrections(id: Long, threshold: Float, corrections: Int, buttonOnlySince: Long?): Int

    @Query("SELECT pcm FROM sound_templates WHERE id = :id")
    suspend fun pcm(id: Long): ByteArray?

    @Query("DELETE FROM sound_templates WHERE id = :id")
    suspend fun delete(id: Long): Int

    /**
     * Finished downloads of shows with sounds, paired with each sound not yet searched for in that very copy; newest
     * downloads first (the likeliest to be played next).
     */
    @Query(
        """SELECT m.episodeId, m.completedAt, m.relativePath, t.id AS templateId FROM media_files m
           JOIN episodes e ON e.id = m.episodeId
           JOIN sound_templates t ON t.feedId = e.feedId
           LEFT JOIN sound_scans s ON s.episodeId = m.episodeId AND s.templateId = t.id AND s.completedAt = m.completedAt
           WHERE m.state = 'Complete' AND m.completedAt IS NOT NULL AND s.episodeId IS NULL
           ORDER BY m.completedAt DESC, m.episodeId, t.id LIMIT :limit""",
    )
    suspend fun pendingScans(limit: Int): List<SoundScanJobRow>

    @Query("SELECT COUNT(*) FROM media_files WHERE episodeId = :episodeId AND state = 'Complete' AND completedAt = :completedAt")
    suspend fun isCurrentDownload(episodeId: Long, completedAt: Long): Int

    @Query("SELECT COUNT(*) FROM sound_templates WHERE id = :id")
    suspend fun templateExists(id: Long): Int

    @Upsert
    suspend fun upsertScan(scan: SoundScanEntity)

    @Query("DELETE FROM sound_matches WHERE episodeId = :episodeId AND templateId = :templateId")
    suspend fun clearMatches(episodeId: Long, templateId: Long)

    @Insert
    suspend fun insertMatches(matches: List<SoundMatchEntity>)

    /** Matches in the download on the phone now (not an earlier copy), in time order. */
    @Query(
        """SELECT sm.* FROM sound_matches sm JOIN media_files m ON m.episodeId = sm.episodeId
           WHERE sm.episodeId = :episodeId AND m.state = 'Complete' AND m.completedAt = sm.completedAt
           ORDER BY sm.startMs, sm.templateId""",
    )
    fun observeMatches(episodeId: Long): Flow<List<SoundMatchEntity>>

    @Query(
        """SELECT sm.*, e.title AS episodeTitle, t.name AS templateName, t.category AS category FROM sound_matches sm
           JOIN episodes e ON e.id = sm.episodeId JOIN sound_templates t ON t.id = sm.templateId
           ORDER BY sm.episodeId DESC, sm.startMs LIMIT :limit""",
    )
    fun observeAllMatches(limit: Int): Flow<List<SoundMatchListRow>>

    @Query(
        """SELECT s.*, e.title AS episodeTitle, t.name AS templateName FROM sound_scans s
           JOIN episodes e ON e.id = s.episodeId JOIN sound_templates t ON t.id = s.templateId
           ORDER BY s.scannedAt DESC, s.episodeId, s.templateId LIMIT :limit""",
    )
    fun observeScans(limit: Int): Flow<List<SoundScanListRow>>
}
