/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.model

/** Where an episode's chapters came from (M2-S1). Stored by name: add at will, renaming needs a migration. */
enum class ChapterSource {
    /** The feed's `podcast:chapters` JSON file. */
    Feed,

    /** The downloaded file's own chapters (ID3 CHAP/CTOC, MP4 chapter track or Nero chpl). */
    File,
}

/**
 * One chapter, already cleaned by the chapter rules in :core:feed: [startMs] is never negative, [title] is short
 * and free of control characters, [url] is http or https only. [toc] false: a mark that changes what is shown at
 * that point but is left out of the chapter list (Podcasting 2.0 `toc: false`, an ID3 chapter outside the CTOC).
 */
data class Chapter(
    val startMs: Long,
    /** The chapter's own end when the source gave one after its start; the next chapter's start ends it anyway. */
    val endMs: Long? = null,
    val title: String? = null,
    val url: String? = null,
    val toc: Boolean = true,
) {
    // No URL: this module leaves URLs out of every toString().
    override fun toString() = "Chapter(startMs=$startMs, endMs=$endMs, title=$title, toc=$toc)"
}

/** Why chapters couldn't be read. Stored by name. */
enum class ChapterProblem(
    /** Worth trying again soon (a network failure), rather than only after the next long pause. */
    val transient: Boolean = false,
) {
    /** Over the byte limit (the file or the ID3 tag). */
    TooLarge,

    /** More entries than the limit (or so many JSON values that it can't be a chapter file). */
    TooMany,

    /** Not chapters JSON, or a file the extractors couldn't read. */
    Malformed,

    /** The time limit ran out first. */
    TooSlow,

    /** The address isn't one the URL policy allows. */
    Refused,

    /** The server or the network failed; the last good chapters are kept. */
    Network(transient = true),
}

/**
 * What the player does with an episode's chapters. Every function takes the list as stored (sorted by start) and
 * the episode's length when known: chapters starting at or past the end are never shown, listed or jumped to.
 */
object ChapterList {
    /** "Previous chapter" more than this far into a chapter goes back to its start, like a music player's back. */
    const val PREVIOUS_RESTARTS_MS = 3_000L

    /** Chapters that start inside the episode (all of them when its length isn't known). */
    fun inEpisode(chapters: List<Chapter>, durationMs: Long?): List<Chapter> =
        if (durationMs != null && durationMs > 0) chapters.filter { it.startMs < durationMs } else chapters

    /** The chapter list: chapters inside the episode that belong in the table of contents. */
    fun listed(chapters: List<Chapter>, durationMs: Long?): List<Chapter> = inEpisode(chapters, durationMs).filter { it.toc }

    /** The listed chapter playing at [positionMs], or null before the first one. */
    fun current(chapters: List<Chapter>, positionMs: Long, durationMs: Long?): Chapter? =
        listed(chapters, durationMs).lastOrNull { it.startMs <= positionMs }

    /** The next listed chapter after [positionMs], or null when this is the last. */
    fun next(chapters: List<Chapter>, positionMs: Long, durationMs: Long?): Chapter? =
        listed(chapters, durationMs).firstOrNull { it.startMs > positionMs }

    /**
     * Where "previous chapter" goes: the current chapter's start when more than [PREVIOUS_RESTARTS_MS] into it (or
     * it is the first), else the one before. Null before the first chapter.
     */
    fun previous(chapters: List<Chapter>, positionMs: Long, durationMs: Long?): Chapter? {
        val listed = listed(chapters, durationMs)
        val index = listed.indexOfLast { it.startMs <= positionMs }
        if (index < 0) return null
        val current = listed[index]
        return if (index == 0 || positionMs - current.startMs > PREVIOUS_RESTARTS_MS) current else listed[index - 1]
    }

    /** Where the seek bar shows marks: every chapter start inside the episode (toc or not), except 0. */
    fun marks(chapters: List<Chapter>, durationMs: Long?): List<Long> =
        inEpisode(chapters, durationMs).map { it.startMs }.filter { it > 0 }.distinct()
}
