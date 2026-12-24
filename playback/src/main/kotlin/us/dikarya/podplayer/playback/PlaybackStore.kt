/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.playback

import android.net.Uri
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import us.dikarya.podplayer.core.model.AdBreak
import us.dikarya.podplayer.core.model.AdSkipConfig
import us.dikarya.podplayer.core.model.AdSkipRecord
import us.dikarya.podplayer.core.model.Chapter
import us.dikarya.podplayer.core.model.EpisodeActionKind
import us.dikarya.podplayer.core.model.PlaybackSettings
import us.dikarya.podplayer.core.model.PositionChange
import us.dikarya.podplayer.core.model.ShowSkips

/** Everything the player needs to know about one episode. */
data class PlayableEpisode(
    val id: Long,
    val feedId: Long,
    val title: String?,
    val showTitle: String?,
    /** The feed's enclosure URL. Feed-supplied, so it goes through the URL policy and the network gate. */
    val streamUrl: String,
    /** The finished download, if it exists on disk right now; playback prefers it over the stream. */
    val localFile: File?,
    /** The feed's owner-approved host (SPEC §3), so a stream on the owner's own server is allowed. */
    val approvedHost: String?,
    /** A content URI of a sandbox-produced cache file (SPEC §6), never a remote URL. */
    val artworkUri: Uri?,
    val durationMs: Long?,
    /** Part of the episode downloaded (no finished file yet): played first, then the stream (owner, 2026-12-01). */
    val partial: PartialDownload? = null,
) {
    override fun toString() = "PlayableEpisode($id, feed=$feedId, file=${localFile != null}, partial=${partial != null})"
}

/**
 * The bytes a download has on the phone so far, from the start of the episode. [ifRange] is the download's
 * validator: the rest is streamed only if the server confirms it is still the same file. [totalBytes] is the
 * whole file's length, when the download learned it. [bytesOnPhone] is the file's length when the item was built
 * (for the debug buffering stats; reading the file itself goes as far as it has got by then).
 */
data class PartialDownload(
    val file: File,
    val ifRange: String,
    val totalBytes: Long?,
    val bytesOnPhone: Long = 0,
    /**
     * Which file [file] named when this was made (reads its attributes: build it off the main thread). A download
     * that starts over writes a new file under the same name; that one belongs to another version and is not read.
     */
    val fileKey: Any? = fileKeyOf(file),
    /**
     * The last bytes before [bytesOnPhone], as they were when this was made. File keys alone can't tell a new file
     * from the old one when the system reuses the old inode number (seen in CI), so the bytes are compared too.
     */
    val tail: ByteArray? = tailOf(file, bytesOnPhone),
) {
    /** The file at [file] is still the one this was made with: never shorter, same key, same bytes at [tail]. */
    fun isSameFile(): Boolean {
        if (fileKey != null && fileKeyOf(file) != fileKey) return false
        if (file.length() < bytesOnPhone) return false
        val expected = tail ?: return true
        return tailOf(file, bytesOnPhone)?.contentEquals(expected) == true
    }

    override fun toString() = "PartialDownload(total=$totalBytes)"
}

private const val TAIL_BYTES = 4_096

/** The [TAIL_BYTES] (or fewer) bytes of [file] that end at [end], or null when there are none or it can't be read. */
internal fun tailOf(file: File, end: Long): ByteArray? {
    if (end <= 0) return null
    val count = minOf(end, TAIL_BYTES.toLong()).toInt()
    return runCatching {
        java.io.RandomAccessFile(file, "r").use { f ->
            if (f.length() < end) return@use null
            f.seek(end - count)
            ByteArray(count).also { f.readFully(it) }
        }
    }.getOrNull()
}

/** The file system's identity for the file at [file] now, or null when it can't tell (or there is none). */
internal fun fileKeyOf(file: File): Any? =
    runCatching { Files.readAttributes(file.toPath(), BasicFileAttributes::class.java).fileKey() }.getOrNull()

/**
 * What the playback engine reads and writes. The database is the source of truth for the queue (CLAUDE.md); this
 * interface keeps the engine testable without Room.
 */
interface PlaybackStore {
    suspend fun episode(id: Long): PlayableEpisode?

    /**
     * Whether episode [id] is in the library, now and on every change: an unsubscribed show takes its episodes
     * with it, also one that is loaded but not queued (DATA-5).
     */
    fun episodeExists(id: Long): Flow<Boolean>

    /**
     * Fetches [id]'s artwork (the episode's image, else the show's) through the gate and the image sandbox, and
     * returns the content URI of the cache file it produced (SPEC §6), or null. For an episode whose
     * [PlayableEpisode.artworkUri] was null because nothing had shown its image yet.
     */
    suspend fun fetchArtwork(id: Long): Uri?

    /** Where to start [id]: the saved position, or 0 when there is none or the episode was played to its end. */
    suspend fun startPosition(id: Long): Long

    /** With [unlessPlayed], an episode marked played is left as it is, also when the mark was made just before. */
    suspend fun savePosition(id: Long, positionMs: Long, durationMs: Long?, unlessPlayed: Boolean = false)

    suspend fun markPlayed(id: Long)

    /** Takes the played mark off [id], keeping its position (M2-S3: Undo of an outro skip). */
    suspend fun markUnplayed(id: Long)

    /** Whether [id] is marked played now. */
    suspend fun playedNow(id: Long): Boolean

    /** The queue's episode ids, in order. */
    fun queue(): Flow<List<Long>>

    suspend fun putAtQueueHead(id: Long)

    /** Adds [id] at the end of the queue unless it is already queued (then it stays where it is), atomically. */
    suspend fun addToQueue(id: Long)

    suspend fun removeFromQueue(id: Long)

    /** The episode loaded in the player on this phone, kept for playback resumption. */
    suspend fun currentEpisodeId(): Long?

    suspend fun setCurrentEpisodeId(id: Long?)

    fun settings(): Flow<PlaybackSettings>

    suspend fun showSpeed(feedId: Long): Float?

    suspend fun setShowSpeed(feedId: Long, speed: Float?)

    suspend fun setGlobalSpeed(speed: Float)

    /** Ids of episodes whose download is complete. */
    fun downloaded(): Flow<Set<Long>>

    suspend fun logPosition(change: PositionChange)

    suspend fun appendAction(id: Long, kind: EpisodeActionKind, positionMs: Long?, durationMs: Long?)

    /** A line for the app log. Callers never put URLs here unredacted. */
    fun log(message: String)

    /** The chapters the player uses for [id] (M2-S1), sorted by start, as they change. */
    fun chapters(id: Long): Flow<List<Chapter>> = flowOf(emptyList())

    /**
     * Loads [id]'s chapters if due: the feed's chapters file through the gate, the download's own. Called for the
     * loaded episode only, never for the one waiting next (no bulk fetches).
     */
    suspend fun loadChapters(id: Long) = Unit

    /**
     * M2-S2: the loudness gain in dB for episode [id] when it plays from its download, from its measurement, its
     * show's Loudness setting and the global switch; null when none applies. Changes as any of those change.
     */
    fun loudnessGainDb(id: Long): Flow<Float?> = flowOf(null)

    /** M2-S3: the intro and outro skips of [id]'s show (none for an unknown episode), as they change. */
    fun skips(id: Long): Flow<ShowSkips> = flowOf(ShowSkips())

    /**
     * M2-S5: the ad-skip mode of [id]'s show (its own, else the global default) and the switched-on categories, as
     * they change. Off for an unknown episode.
     */
    fun adSkip(id: Long): Flow<AdSkipConfig> = flowOf(AdSkipConfig())

    /** M2-S5: records one ad skip for Settings › Logs; its id, or null when it couldn't be stored. */
    suspend fun recordAdSkip(skip: AdSkipRecord): Long? = null

    /** M2-S5: the owner undid ad skip [recordId]. M2-S7: a sound's skip then counts as a correction of that sound. */
    suspend fun markAdSkipUndone(recordId: Long) = Unit

    /**
     * M2-S7: the breaks [id]'s sounds mark in its download on the phone ([us.dikarya.podplayer.core.model.SoundBreaks]),
     * as its matches and its show's rules change. None while it isn't searched yet. The engine uses them only while that
     * download is what plays, never over the stream (PR #37 review).
     */
    fun soundBreaks(id: Long): Flow<List<AdBreak>> = flowOf(emptyList())
}
