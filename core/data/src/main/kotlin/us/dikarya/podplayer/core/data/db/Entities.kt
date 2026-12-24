/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import us.dikarya.podplayer.core.model.AdSkipMode
import us.dikarya.podplayer.core.model.AdSkipTrigger
import us.dikarya.podplayer.core.model.BreakCategory
import us.dikarya.podplayer.core.model.BreakSource
import us.dikarya.podplayer.core.model.ChapterProblem
import us.dikarya.podplayer.core.model.ChapterSource
import us.dikarya.podplayer.core.model.DecodeProblem
import us.dikarya.podplayer.core.model.DownloadState
import us.dikarya.podplayer.core.model.EpisodeActionKind
import us.dikarya.podplayer.core.model.PositionCause
import us.dikarya.podplayer.core.net.redact

/*
 * The SPEC §7 tables. Changing anything here changes the schema: bump PodDatabase.VERSION, add a
 * migration to Migrations.ALL and a seed-and-check to MigrationTest (SchemaHistoryTest enforces it).
 * Enum columns hold the constant's name: renaming a constant needs a migration too.
 *
 * URL columns are secrets (private feeds carry tokens), so every toString() redacts them.
 */

@Entity(tableName = "feeds", indices = [Index(value = ["url"], unique = true)])
data class FeedEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    /** The current feed URL, canonical form from the URL policy. */
    val url: String,
    /** The host of a feed URL the owner typed (SPEC §3): the only host this feed may reach on a private network. */
    val ownerApprovedHost: String? = null,
    val title: String? = null,
    val link: String? = null,
    /** Raw; sanitized at display time. */
    val description: String? = null,
    val author: String? = null,
    val imageUrl: String? = null,
    /** JSON array of strings. */
    val categoriesJson: String? = null,
    val podcastGuid: String? = null,
    /** JSON: funding, persons and license ([FeedExtras]). */
    val extrasJson: String? = null,
    val subscribedAt: Long,
    /** Conditional-GET validators from the last good response (SPEC §3). */
    val etag: String? = null,
    val lastModified: String? = null,
    val lastRefreshSuccessAt: Long? = null,
    val lastRefreshErrorAt: Long? = null,
    /** Plain language, redacted. */
    val lastRefreshError: String? = null,
    val consecutiveFailures: Int = 0,
    val nextRefreshAt: Long? = null,
    /**
     * False for a show kept aside so the owner can play from its preview without subscribing (v5, owner
     * 2026-11-18): it stays out of the library, Home, refreshes and auto-download, and housekeeping removes it
     * once nothing of it is in use. Subscribing turns it into an ordinary subscription (FeedRepository.subscribe).
     */
    @ColumnInfo(defaultValue = "1") val subscribed: Boolean = true,
) {
    override fun toString() =
        "FeedEntity(id=$id, url=${redact(url)}, title=$title, ownerApprovedHost=$ownerApprovedHost, subscribed=$subscribed)"
}

/**
 * An address a feed had before a 301/308 moved it (UI1-4, v7). Apple's directory, old OPML files and old lists keep
 * the old address, so subscribing there finds the same show instead of adding it twice. Filled by
 * FeedRepository.moveUrl, at most [MAX_PER_FEED] per feed (redirect targets are the feed host's to choose); gone with
 * the feed. [url] is a secret like every feed URL.
 */
@Entity(
    tableName = "feed_previous_urls",
    foreignKeys = [
        ForeignKey(entity = FeedEntity::class, parentColumns = ["id"], childColumns = ["feedId"], onDelete = ForeignKey.CASCADE),
    ],
    indices = [Index(value = ["feedId"])],
)
data class FeedPreviousUrlEntity(
    /** Canonical form, as FeedEntity.url was. */
    @PrimaryKey val url: String,
    val feedId: Long,
    val movedAt: Long,
) {
    override fun toString() = "FeedPreviousUrlEntity(url=${redact(url)}, feedId=$feedId, movedAt=$movedAt)"

    companion object {
        const val MAX_PER_FEED = 10
    }
}

@Entity(
    tableName = "episodes",
    foreignKeys = [
        ForeignKey(entity = FeedEntity::class, parentColumns = ["id"], childColumns = ["feedId"], onDelete = ForeignKey.CASCADE),
    ],
    indices = [Index(value = ["feedId", "publishedAt"]), Index(value = ["feedId", "guid"]), Index(value = ["starred", "starredAt"])],
)
data class EpisodeEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val feedId: Long,
    val guid: String?,
    val title: String?,
    /** The feed's date, or the first-seen time when it had none. */
    val publishedAt: Long,
    val firstSeenAt: Long,
    val enclosureUrl: String,
    val enclosureType: String?,
    val enclosureLength: Long?,
    val durationMs: Long?,
    /** Raw HTML; sanitized at display time. */
    val notes: String?,
    val imageUrl: String?,
    val link: String?,
    val season: Int?,
    val episodeNumber: Int?,
    val chaptersUrl: String?,
    val chaptersType: String?,
    /** JSON: transcripts, soundbites, alternate enclosures ([EpisodeExtras]); stored for later milestones. */
    val extrasJson: String?,
    /** `EpisodeMerge.fingerprint` of the item last merged into this row. */
    val fingerprint: String,
    val inFeed: Boolean = true,
    val removedFromFeedAt: Long? = null,
    /**
     * The owner's star (SPEC §7, v3). Set only by StarredRepository, which keeps [starredAt] non-null exactly
     * when [starred] is true; a refresh never writes either (EpisodeFeedFields leaves them out).
     */
    @ColumnInfo(defaultValue = "0") val starred: Boolean = false,
    val starredAt: Long? = null,
    /**
     * When auto-download queued this episode (SPEC §9, v4), so it is never fetched automatically twice: not after
     * clean-up deleted it, nor after the owner did. Set only by DownloadRulesRepository; a refresh never writes it.
     */
    val autoDownloadedAt: Long? = null,
    /**
     * When the owner dismissed this episode from Home's New episodes (M2-S4, v11), or null. Each dismissal has a time
     * no other has, so Undo puts back exactly the episodes it took. Set only by NewEpisodesRepository; a refresh never
     * writes it (EpisodeFeedFields leaves it out), so no refresh brings a dismissed episode back.
     */
    val dismissedAt: Long? = null,
) {
    // No guid: feeds often use a URL as the GUID, and it may carry a token (CodeRabbit review, PR 3).
    override fun toString() =
        "EpisodeEntity(id=$id, feedId=$feedId, title=$title, enclosure=${redact(enclosureUrl)}, inFeed=$inFeed, starred=$starred)"
}

/** A download. Media lives in app-private storage; [relativePath] is relative to the files folder (SPEC §7). */
@Entity(
    tableName = "media_files",
    foreignKeys = [
        ForeignKey(entity = EpisodeEntity::class, parentColumns = ["id"], childColumns = ["episodeId"], onDelete = ForeignKey.CASCADE),
    ],
)
data class MediaFileEntity(
    @PrimaryKey val episodeId: Long,
    val relativePath: String?,
    val state: DownloadState,
    val bytesDownloaded: Long = 0,
    val totalBytes: Long? = null,
    /** If-Range validators for resuming (SPEC §9). */
    val etag: String? = null,
    val lastModified: String? = null,
    val probedDurationMs: Long? = null,
    val mimeType: String? = null,
    val completedAt: Long? = null,
    val updatedAt: Long,
)

@Entity(
    tableName = "queue_entries",
    foreignKeys = [
        ForeignKey(entity = EpisodeEntity::class, parentColumns = ["id"], childColumns = ["episodeId"], onDelete = ForeignKey.CASCADE),
    ],
    indices = [Index(value = ["position"])],
)
data class QueueEntryEntity(
    @PrimaryKey val episodeId: Long,
    /** 0-based and dense; QueueRepository renumbers on every change. */
    val position: Int,
    val addedAt: Long,
)

@Entity(
    tableName = "playback_records",
    foreignKeys = [
        ForeignKey(entity = EpisodeEntity::class, parentColumns = ["id"], childColumns = ["episodeId"], onDelete = ForeignKey.CASCADE),
    ],
    indices = [Index(value = ["updatedAt"])],
)
data class PlaybackRecordEntity(
    @PrimaryKey val episodeId: Long,
    val positionMs: Long,
    val durationMs: Long?,
    val played: Boolean,
    val updatedAt: Long,
)

/** Per-show settings: loudness joined in M2-S2, intro and outro skips in M2-S3, the ad-skip mode in M2-S5. */
@Entity(
    tableName = "feed_settings",
    foreignKeys = [
        ForeignKey(entity = FeedEntity::class, parentColumns = ["id"], childColumns = ["feedId"], onDelete = ForeignKey.CASCADE),
    ],
)
data class FeedSettingsEntity(
    @PrimaryKey val feedId: Long,
    /** Null: use the global speed. */
    val playbackSpeed: Float? = null,
    /**
     * "Download new episodes" (SPEC §9, v4): when the owner turned it on, or null when it is off. Only episodes
     * published after this time are downloaded automatically.
     */
    val autoDownloadSince: Long? = null,
    /** Loudness levelling off for this show (M2-S2, v9). */
    @ColumnInfo(defaultValue = "0") val loudnessOff: Boolean = false,
    /** Added to the levelling's gain, −6 to +6 dB (M2-S2, v9). */
    @ColumnInfo(defaultValue = "0") val loudnessOffsetDb: Float = 0f,
    /** Seconds skipped at the start of an episode that starts from the beginning, 0 to 300 (M2-S3, v10). */
    @ColumnInfo(defaultValue = "0") val skipIntroSeconds: Int = 0,
    /** Seconds before the end where an episode counts as ended, 0 to 300 (M2-S3, v10). */
    @ColumnInfo(defaultValue = "0") val skipOutroSeconds: Int = 0,
    /** The show's ad-skip mode, or null for the global default (M2-S5, v12). */
    val adSkipMode: AdSkipMode? = null,
)

/** Append-only history for M2 sync. Deleting the episode keeps the action (episodeId becomes null). */
@Entity(
    tableName = "episode_actions",
    foreignKeys = [
        ForeignKey(entity = EpisodeEntity::class, parentColumns = ["id"], childColumns = ["episodeId"], onDelete = ForeignKey.SET_NULL),
    ],
    indices = [Index(value = ["episodeId"]), Index(value = ["synced"])],
)
data class EpisodeActionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val episodeId: Long?,
    val kind: EpisodeActionKind,
    val positionMs: Long?,
    val durationMs: Long?,
    val at: Long,
    val deviceId: String,
    val synced: Boolean = false,
)

/**
 * What happened to a download. [Interrupted]: a transfer dropped and its work will try again from the bytes on disk;
 * nothing for the owner to do, so the app doesn't announce it. [Failed]: it stopped for good (or until asked again).
 */
enum class DownloadEvent { Queued, Started, Resumed, Restarted, Completed, Failed, Cancelled, Deleted, Interrupted }

/** The per-download log the owner can read (SPEC §9). Messages are redacted before they get here. */
@Entity(
    tableName = "download_log",
    foreignKeys = [
        ForeignKey(entity = EpisodeEntity::class, parentColumns = ["id"], childColumns = ["episodeId"], onDelete = ForeignKey.CASCADE),
    ],
    indices = [Index(value = ["episodeId"]), Index(value = ["at"])],
)
data class DownloadLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val episodeId: Long,
    val at: Long,
    val event: DownloadEvent,
    val message: String?,
)

/**
 * The position log (SPEC §10: every position change with its cause). [episodeId] deliberately has no foreign
 * key: the owner reads this log after a jump, and unsubscribing must not erase the evidence.
 */
@Entity(tableName = "position_log", indices = [Index(value = ["at"])])
data class PositionLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val episodeId: Long,
    val at: Long,
    val fromMs: Long,
    val toMs: Long,
    val cause: PositionCause,
    val streaming: Boolean,
)

/**
 * One ad skip (M2-S5, v12), so the owner can review every skip in Settings › Logs and M2-S7 can correct them. Like the
 * position log, [episodeId] has no foreign key: the record outlives an unsubscribe.
 */
@Entity(tableName = "ad_skips", indices = [Index(value = ["at"])])
data class AdSkipEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val episodeId: Long,
    val at: Long,
    /** The break's start (where Undo goes back to) and end (where the skip landed). */
    val startMs: Long,
    val endMs: Long,
    val category: BreakCategory,
    val source: BreakSource,
    /** Auto-skip or the owner's "Skip ad" (`trigger` is an SQL keyword). */
    val skippedBy: AdSkipTrigger,
    /** When the owner undid it, or null. */
    val undoneAt: Long? = null,
    /** M2-S7 (v14): the sound that started the break, for corrections. No foreign key: the record outlives the sound. */
    val templateId: Long? = null,
    /** M2-S7 (v14): when it counted as a correction of its sound (an Undo or "Not an ad"); each skip counts once. */
    val correctedAt: Long? = null,
    /**
     * PR #37 review (v15): every sound whose break the skip covered, [templateId] first, as ids joined by commas
     * ([SoundIds]); null for none, and for skips recorded before. Read back with limits: a restored backup can hold anything.
     */
    val templateIds: String? = null,
)

enum class RefreshOutcome { Updated, NotModified, Failed }

/** One row per refresh attempt (SPEC §8). Messages are plain language and redacted. */
@Entity(
    tableName = "refresh_log",
    foreignKeys = [
        ForeignKey(entity = FeedEntity::class, parentColumns = ["id"], childColumns = ["feedId"], onDelete = ForeignKey.CASCADE),
    ],
    indices = [Index(value = ["feedId"]), Index(value = ["at"])],
)
data class RefreshLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val feedId: Long,
    val at: Long,
    val outcome: RefreshOutcome,
    val message: String?,
    val newEpisodes: Int = 0,
    val updatedEpisodes: Int = 0,
)

/**
 * One chapter of an episode from one source (M2-S1, v8), already through ChapterRules: [idx] is its place in the
 * sorted list. Both sources' chapters are kept; [ChapterSourceEntity.chosen] says which the player uses.
 */
@Entity(
    tableName = "chapters",
    primaryKeys = ["episodeId", "source", "idx"],
    foreignKeys = [
        ForeignKey(entity = EpisodeEntity::class, parentColumns = ["id"], childColumns = ["episodeId"], onDelete = ForeignKey.CASCADE),
    ],
)
data class ChapterEntity(
    val episodeId: Long,
    val source: ChapterSource,
    val idx: Int,
    val startMs: Long,
    val endMs: Long?,
    val title: String?,
    /** http or https only (ChapterRules). */
    val url: String?,
    val toc: Boolean,
) {
    override fun toString() = "ChapterEntity(episodeId=$episodeId, source=$source, idx=$idx, startMs=$startMs, title=$title)"
}

/**
 * What is known about one chapter source of an episode (M2-S1, v8): when it was last tried and last read, why the
 * last try failed, and whether the player uses it. A failed try keeps the chapters of the last good one.
 */
@Entity(
    tableName = "chapter_sources",
    primaryKeys = ["episodeId", "source"],
    foreignKeys = [
        ForeignKey(entity = EpisodeEntity::class, parentColumns = ["id"], childColumns = ["episodeId"], onDelete = ForeignKey.CASCADE),
    ],
)
data class ChapterSourceEntity(
    val episodeId: Long,
    val source: ChapterSource,
    /** Feed: the chapters address last tried, as the feed gave it (a secret, like every feed-supplied URL). */
    val url: String? = null,
    /** Feed: the conditional-GET validators of the last good copy. */
    val etag: String? = null,
    val lastModified: String? = null,
    /** File: the download (its completion time) last read, so each finished download is read once. */
    val fileCompletedAt: Long? = null,
    val attemptAt: Long,
    val successAt: Long? = null,
    val problem: ChapterProblem? = null,
    /** True on at most one source per episode: the one the player uses (feed chapters win over file chapters). */
    val chosen: Boolean = false,
) {
    override fun toString() =
        "ChapterSourceEntity(episodeId=$episodeId, source=$source, url=${url?.let(::redact)}, attemptAt=$attemptAt, " +
            "successAt=$successAt, problem=$problem, chosen=$chosen)"
}

/**
 * The loudness measurement of a finished download (M2-S2, v9): one row per download, gone with it (the cascade from
 * media_files). [completedAt] is the download it measured; a row whose value no longer matches media_files is stale
 * (the episode was downloaded again) and is never used.
 */
@Entity(
    tableName = "loudness",
    foreignKeys = [
        ForeignKey(entity = MediaFileEntity::class, parentColumns = ["episodeId"], childColumns = ["episodeId"], onDelete = ForeignKey.CASCADE),
    ],
)
data class LoudnessEntity(
    @PrimaryKey val episodeId: Long,
    val completedAt: Long,
    val integratedLufs: Double?,
    val samplePeak: Float?,
    val channels: Int,
    val sampleRate: Int,
    val durationMs: Long,
    val decodeMs: Long,
    val peakHeapBytes: Long,
    /** The platform codec's name (or "raw"), for the Developer screen. */
    val decoder: String? = null,
    val problem: DecodeProblem? = null,
    val measuredAt: Long,
)

/**
 * A sound the owner taught for a show (M2-S6, v13): 1 to 4 s of 16-bit little-endian mono PCM at 16 kHz
 * ([us.dikarya.podplayer.core.model.SoundPcm]), the break category it marks and an optional name. Gone with the show.
 * The source episode has no foreign key: it is only a note of where the sound came from. Not a data class: [pcm] is an
 * array, and a sound's identity is its id.
 */
@Entity(
    tableName = "sound_templates",
    foreignKeys = [
        ForeignKey(entity = FeedEntity::class, parentColumns = ["id"], childColumns = ["feedId"], onDelete = ForeignKey.CASCADE),
    ],
    indices = [Index(value = ["feedId"])],
)
class SoundTemplateEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val feedId: Long,
    val category: BreakCategory,
    val name: String?,
    @ColumnInfo(typeAffinity = ColumnInfo.BLOB) val pcm: ByteArray,
    val lengthMs: Long,
    val createdAt: Long,
    val sourceEpisodeId: Long?,
    val sourceStartMs: Long?,
    /**
     * M2-S7 (v14): its break rule ([us.dikarya.podplayer.core.model.SoundRuleKind] by name, read leniently), the end
     * sound or the minutes it needs.
     */
    @ColumnInfo(defaultValue = "'None'") val rule: String = "None",
    val ruleEndTemplateId: Long? = null,
    val ruleMinutes: Int? = null,
    /**
     * M2-S7 (v14): the score a match needs; corrections raise it. The column's default, 0.6, is the first one the app
     * had: `SoundCorrections.usable` reads anything lower than today's as today's.
     */
    @ColumnInfo(defaultValue = "0.6") val threshold: Float = 0.6f,
    @ColumnInfo(defaultValue = "0") val corrections: Int = 0,
    /** M2-S7 (v14): since when its breaks wait for "Skip ad", or null. */
    val buttonOnlySince: Long? = null,
) {
    override fun toString() = "SoundTemplateEntity(id=$id, feedId=$feedId, category=$category, name=$name, lengthMs=$lengthMs)"
}

/**
 * One download copy ([completedAt]) searched for one sound (M2-S6, v13): when, how much audio, the CPU time it took,
 * how many matches, or why it failed. Gone with the download or the sound; a row for an earlier copy is stale.
 */
@Entity(
    tableName = "sound_scans",
    primaryKeys = ["episodeId", "templateId"],
    foreignKeys = [
        ForeignKey(entity = MediaFileEntity::class, parentColumns = ["episodeId"], childColumns = ["episodeId"], onDelete = ForeignKey.CASCADE),
        ForeignKey(entity = SoundTemplateEntity::class, parentColumns = ["id"], childColumns = ["templateId"], onDelete = ForeignKey.CASCADE),
    ],
    indices = [Index(value = ["templateId"])],
)
data class SoundScanEntity(
    val episodeId: Long,
    val templateId: Long,
    val completedAt: Long,
    val scannedAt: Long,
    val audioMs: Long,
    val cpuMs: Long,
    val matches: Int,
    val problem: DecodeProblem? = null,
)

/** Where a sound was found in one download copy (M2-S6, v13), with its score. Gone with the download or the sound. */
@Entity(
    tableName = "sound_matches",
    foreignKeys = [
        ForeignKey(entity = MediaFileEntity::class, parentColumns = ["episodeId"], childColumns = ["episodeId"], onDelete = ForeignKey.CASCADE),
        ForeignKey(entity = SoundTemplateEntity::class, parentColumns = ["id"], childColumns = ["templateId"], onDelete = ForeignKey.CASCADE),
    ],
    indices = [Index(value = ["episodeId", "templateId"]), Index(value = ["templateId"])],
)
data class SoundMatchEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val episodeId: Long,
    val templateId: Long,
    val completedAt: Long,
    val startMs: Long,
    val endMs: Long,
    val score: Float,
)
