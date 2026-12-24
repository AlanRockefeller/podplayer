/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.model

/*
 * Domain types shared by the data layer, playback and the UI.
 *
 * URLs in here are secrets (private feeds carry tokens), and this module can't see `redact()`
 * from :core:net, so every toString() leaves URLs out entirely.
 */

/** A subscription. */
data class Feed(
    val id: Long,
    /** The current feed URL (updated by permanent redirects). Never log it unredacted. */
    val url: String,
    val title: String?,
    /** The show's website. */
    val link: String?,
    /** Raw HTML or text from the feed; render only through the show-notes sanitizer. */
    val description: String?,
    val author: String?,
    val imageUrl: String?,
    val categories: List<String>,
    /** The host the owner typed, which may be on a private network (SPEC §3), or null. */
    val ownerApprovedHost: String?,
    val subscribedAt: Long,
    val lastRefreshSuccessAt: Long?,
    val lastRefreshErrorAt: Long?,
    /** Plain language, already redacted. */
    val lastRefreshError: String?,
    /** While the feed is backing off after errors: the earliest automatic retry. Null: with the next refresh. */
    val nextRefreshAt: Long? = null,
    /** False for a show kept aside to play from its preview without subscribing (SPEC §12). */
    val subscribed: Boolean = true,
) {
    /** SPEC §3: cleartext feeds are allowed and the UI marks them "not secure". */
    val isSecure: Boolean get() = url.startsWith("https://", ignoreCase = true)

    override fun toString() = "Feed(id=$id, title=$title, ownerApproved=${ownerApprovedHost != null})"
}

/** The audio file the feed points at. [type] and [length] are hints only (SPEC §9). */
data class Enclosure(val url: String, val type: String?, val length: Long?) {
    override fun toString() = "Enclosure(type=$type, length=$length)"
}

data class Episode(
    val id: Long,
    val feedId: Long,
    val guid: String?,
    val title: String?,
    /** The feed's date, or the first-seen time when the feed had none (SPEC §4). */
    val publishedAt: Long,
    val enclosure: Enclosure,
    /** From the feed; the probed duration of a download lives with the media file. */
    val durationMs: Long?,
    /** Raw HTML; render only through the show-notes sanitizer. */
    val notes: String?,
    val imageUrl: String?,
    val link: String?,
    val season: Int?,
    val number: Int?,
    val chaptersUrl: String?,
    /** False once the feed stops listing it. It stays in the library (SPEC §4). */
    val inFeed: Boolean,
    /** When the owner starred it (SPEC §12), or null when it isn't starred. */
    val starredAt: Long? = null,
) {
    val starred: Boolean get() = starredAt != null

    override fun toString() = "Episode(id=$id, feedId=$feedId, title=$title, inFeed=$inFeed, starred=$starred)"
}

/** One entry of Up Next. The database queue is the source of truth; the player's playlist projects it. */
data class QueueEntry(val episodeId: Long, val position: Int, val addedAt: Long)

/** Where the owner is in an episode. */
data class PlaybackRecord(
    val episodeId: Long,
    val positionMs: Long,
    val durationMs: Long?,
    val played: Boolean,
    val updatedAt: Long,
) {
    /**
     * Where Play picks the episode up. Marking played sets the position to 0, so a played episode with a position was
     * played on afterwards: before 98% that is the place in a replay, and it is kept (PLAY-3; owner, 2026-12-24). At its
     * end, or with no length to tell the end by, the episode starts over.
     */
    val resumeMs: Long
        get() = if (played && (durationMs == null || durationMs <= 0 || countsAsPlayed(positionMs, durationMs))) 0 else positionMs

    companion object {
        /** Owner, 2026-11-15 (SPEC §10): reaching 98% of an episode counts as played. */
        const val PLAYED_FRACTION = 0.98

        /** True from [PLAYED_FRACTION] of a known, positive [durationMs] on. */
        fun countsAsPlayed(positionMs: Long, durationMs: Long?): Boolean =
            durationMs != null && durationMs > 0 && positionMs >= durationMs * PLAYED_FRACTION

        /**
         * The episode's length for our rules and screens: the longer of the player's [reportedMs] and the library's
         * [knownMs] (the download probe's, else the feed's), ignoring one that isn't positive. A stream's length is
         * Media3's estimate from the first frame's bitrate, which a VBR file or an inserted ad can make far too short
         * (PLAY-4); a length too long only delays the 98% mark to the real end. The playback engine and the player
         * screen both use this, so a chapter the screen shows is one Next can reach, and the other way round
         * (CodeRabbit review, PR #31).
         */
        fun lengthForRules(reportedMs: Long?, knownMs: Long?): Long? {
            val reported = reportedMs?.takeIf { it > 0 }
            val known = knownMs?.takeIf { it > 0 }
            return if (reported != null && known != null) maxOf(reported, known) else reported ?: known
        }
    }
}

/**
 * Kinds of [EpisodeAction], the append-only history M2 sync sends to the owner's server. Stored by name: add new
 * kinds at will, but renaming one needs a migration.
 */
enum class EpisodeActionKind { Play, Pause, Seek, Played, Downloaded, Deleted, Starred, Unstarred }

data class EpisodeAction(
    val id: Long,
    /** Null once the episode was deleted from the library; the action stays for sync. */
    val episodeId: Long?,
    val kind: EpisodeActionKind,
    val positionMs: Long?,
    val durationMs: Long?,
    val at: Long,
    val deviceId: String,
    val synced: Boolean,
)

enum class DownloadState {
    /** Waiting for its turn or for a network that matches the settings. */
    Queued,
    Downloading,

    /** Stopped part-way; the bytes on disk can be resumed. */
    Paused,
    Failed,

    /** Transfer ended cleanly and Media3 read its duration (SPEC §9). */
    Complete,
}

/** A downloaded (or downloading) file. [relativePath] is relative to the app's files folder (SPEC §7). */
data class MediaFile(
    val episodeId: Long,
    val relativePath: String?,
    val state: DownloadState,
    val bytesDownloaded: Long,
    val totalBytes: Long?,
    val probedDurationMs: Long?,
    val completedAt: Long?,
)
