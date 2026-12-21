/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.data.db

import android.database.sqlite.SQLiteBlobTooBigException
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.os.CancellationSignal
import android.util.Log
import androidx.core.database.sqlite.transaction
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.withContext

/**
 * DATA-1: Android reads every query result through a CursorWindow of 2 MiB, and a row that doesn't fit an empty
 * window can never be read: every `SELECT *` of it throws SQLiteBlobTooBigException. Each parsed field has its
 * own cap, but a feed at all of them at once (100 persons with 8 KiB links, a 512 Ki-character description in
 * three-byte characters) adds up to several megabytes. So a stored feed or episode row is kept under
 * [MAX_ROW_BYTES] of text in UTF-8, half the window.
 *
 * - When a refresh is stored (FeedRepository.applyRefresh): [fit] drops the JSON extras, then cuts notes or the
 *   description, and the refresh reports how many rows it cut, as the parser does for a field over its cap.
 * - A row an older version stored is cut down by [repair], in plain SQL that never reads the row through a cursor:
 *   once on the upgrade to v6, on every restored backup before its rows are checked ([repairInTransaction]; a
 *   backup taken while DATA-1 had stored such a row is exactly the one its owner restores), and again whenever a
 *   library read meets a row too big to read ([repairingReads]).
 */
object RowLimits {
    /** Half of Android's default 2 MiB CursorWindow, so a row always fits with room to spare. */
    const val MAX_ROW_BYTES = 1024 * 1024

    /** What [repair] cuts notes and descriptions to, in characters: 512 KiB even at four bytes a character. */
    internal const val REPAIR_TEXT_CHARS = 128 * 1024

    /** The last resort when the other text columns are too big as well (only a hand-made backup gets there). */
    private const val LAST_RESORT_TEXT_CHARS = 64 * 1024
    private const val LAST_RESORT_URL_CHARS = 8 * 1024
    private const val LAST_RESORT_SHORT_CHARS = 2_000

    internal val FEED_TEXT_COLUMNS = listOf(
        "url", "ownerApprovedHost", "title", "link", "description", "author", "imageUrl", "categoriesJson",
        "podcastGuid", "extrasJson", "etag", "lastModified", "lastRefreshError",
    )

    internal val EPISODE_TEXT_COLUMNS = listOf(
        "guid", "title", "enclosureUrl", "enclosureType", "notes", "imageUrl", "link", "chaptersUrl", "chaptersType",
        "extrasJson", "fingerprint",
    )

    /** SQL for a row's text bytes in UTF-8 (the database encoding): CAST to BLOB makes length() count bytes. */
    internal fun bytesSql(columns: List<String>): String =
        columns.joinToString(" + ", prefix = "(", postfix = ")") { "COALESCE(length(CAST(`$it` AS BLOB)), 0)" }

    private val FEED_STEPS = listOf(
        "extrasJson = NULL",
        "categoriesJson = NULL",
        "description = substr(description, 1, $REPAIR_TEXT_CHARS)",
        // Not url: it is unique, and a cut one could collide with another feed's and fail the whole upgrade.
        listOf("ownerApprovedHost", "title", "author", "podcastGuid", "etag", "lastModified", "lastRefreshError")
            .joinToString(", ") { "$it = substr($it, 1, $LAST_RESORT_SHORT_CHARS)" } +
            ", link = substr(link, 1, $LAST_RESORT_URL_CHARS), imageUrl = substr(imageUrl, 1, $LAST_RESORT_URL_CHARS)" +
            ", description = substr(description, 1, $LAST_RESORT_TEXT_CHARS)",
    )

    private val EPISODE_STEPS = listOf(
        "extrasJson = NULL",
        "notes = substr(notes, 1, $REPAIR_TEXT_CHARS)",
        listOf("guid", "title", "enclosureType", "chaptersType", "fingerprint")
            .joinToString(", ") { "$it = substr($it, 1, $LAST_RESORT_SHORT_CHARS)" } +
            listOf("enclosureUrl", "imageUrl", "link", "chaptersUrl")
                .joinToString("") { ", $it = substr($it, 1, $LAST_RESORT_URL_CHARS)" } +
            ", notes = substr(notes, 1, $LAST_RESORT_TEXT_CHARS)",
    )

    /**
     * Cuts every feed and episode row over [MAX_ROW_BYTES] down to size, step by step (extras first, then notes or
     * the description), stopping as soon as the row fits. Reads only row ids through a cursor. Returns the number
     * of rows that were over the limit. Call it inside a transaction.
     */
    fun repair(db: SupportSQLiteDatabase): Int = repair(
        ids = { sql -> db.query(sql).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getLong(0)) } } },
        exec = db::execSQL,
    )

    /**
     * [repair] on a plain SQLite connection, in its own transaction: a restored backup's staged copy, checked outside
     * Room (BackupManager). Run it only once the file's schema matched this version's, so the tables and columns exist
     * and no trigger of the file's own runs on these updates. A [cancel]led check (the restore's deadline, BAK-5) stops
     * the scans and stops between updates, each of which touches at most a chunk of rows, and the transaction rolls
     * back with an [android.os.OperationCanceledException].
     */
    internal fun repairInTransaction(db: SQLiteDatabase, cancel: CancellationSignal? = null): Int = db.transaction {
        repair(
            ids = { sql -> rawQuery(sql, null, cancel).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getLong(0)) } } },
            exec = { sql ->
                cancel?.throwIfCanceled()
                execSQL(sql)
            },
        )
    }

    private fun repair(ids: (String) -> List<Long>, exec: (String) -> Unit): Int =
        repairTable(ids, exec, "feeds", bytesSql(FEED_TEXT_COLUMNS), FEED_STEPS) +
            repairTable(ids, exec, "episodes", bytesSql(EPISODE_TEXT_COLUMNS), EPISODE_STEPS)

    private fun repairTable(
        query: (String) -> List<Long>,
        exec: (String) -> Unit,
        table: String,
        bytes: String,
        steps: List<String>,
    ): Int {
        val ids = query("SELECT id FROM $table WHERE $bytes > $MAX_ROW_BYTES")
        for (chunk in ids.chunked(CHUNK)) {
            val inList = chunk.joinToString(",")
            for (step in steps) exec("UPDATE $table SET $step WHERE id IN ($inList) AND $bytes > $MAX_ROW_BYTES")
        }
        return ids.size
    }

    /** [repair] on a background thread, in its own transaction; Room's observers see the change. */
    internal suspend fun repair(db: PodDatabase): Int = withContext(Dispatchers.IO) {
        db.runInTransaction<Int> { repair(db.openHelper.writableDatabase) }
    }

    /** UTF-8 length of [text] without encoding it. */
    internal fun utf8Bytes(text: String?): Long {
        if (text == null) return 0
        var bytes = 0L
        var i = 0
        while (i < text.length) {
            val c = text[i]
            bytes += when {
                c.code < 0x80 -> 1
                c.code < 0x800 -> 2
                Character.isHighSurrogate(c) && i + 1 < text.length && Character.isLowSurrogate(text[i + 1]) -> {
                    i++
                    4
                }
                else -> 3
            }
            i++
        }
        return bytes
    }

    /** The longest start of [text] that is at most [maxBytes] in UTF-8, never splitting a surrogate pair. */
    internal fun cutToBytes(text: String, maxBytes: Long): String {
        if (maxBytes <= 0) return ""
        var bytes = 0L
        var i = 0
        while (i < text.length) {
            val c = text[i]
            val pair = Character.isHighSurrogate(c) && i + 1 < text.length && Character.isLowSurrogate(text[i + 1])
            val size = when {
                c.code < 0x80 -> 1
                c.code < 0x800 -> 2
                pair -> 4
                else -> 3
            }
            if (bytes + size > maxBytes) break
            bytes += size
            i += if (pair) 2 else 1
        }
        return if (i == text.length) text else text.substring(0, i)
    }

    /** What [fit] kept of a row's two large columns; [cut] is true when either changed. */
    internal class Fitted(val text: String?, val json: String?, val cut: Boolean)

    /**
     * Fits a row whose small columns take [otherBytes] under [MAX_ROW_BYTES]: drops [json] (extras kept for later
     * milestones) first, then cuts [text] (notes or a description). Null when even the small columns don't fit,
     * which the parser's field caps rule out; the caller then keeps the row it has.
     */
    internal fun fit(otherBytes: Long, text: String?, json: String?): Fitted? {
        val budget = MAX_ROW_BYTES.toLong()
        if (otherBytes > budget) return null
        val textBytes = utf8Bytes(text)
        if (otherBytes + textBytes + utf8Bytes(json) <= budget) return Fitted(text, json, cut = false)
        if (otherBytes + textBytes <= budget) return Fitted(text, null, cut = true)
        return Fitted(text?.let { cutToBytes(it, budget - otherBytes) }, null, cut = true)
    }

    private const val CHUNK = 500

    /**
     * For a library Flow: a row too big to read (DATA-1) is repaired and the query runs again, and any other read
     * failure is retried with a growing pause, instead of crashing the app (CLAUDE.md: bad input never crashes the
     * app). Nothing stands in for the failed read: collectors keep the last value they had rather than an empty
     * library, queue or a show that looks deleted. Only the exception's type is logged.
     *
     * Every row too big to read gets a repair, however long the Flow has run (a restore can bring one later). The
     * query runs again at once after the first repair that cut something; a repair that failed (storage full,
     * say) or found nothing to cut is tried again after a pause, which grows until a read succeeds.
     */
    internal fun <T> Flow<T>.repairingReads(db: PodDatabase): Flow<T> = repairingReads(log = { db.rowLimitsLog(it) }) { repair(db) }

    internal fun <T> Flow<T>.repairingReads(log: (String) -> Unit = { Log.w("RowLimits", it) }, repair: suspend () -> Int): Flow<T> {
        val reads = this
        return flow {
            // For this collector, since its last value: failed tries, and whether a repair already cut rows.
            var failures = 0L
            var repaired = false
            val retrying = reads.onEach {
                failures = 0
                repaired = false
            }.retryWhen { cause, _ ->
                when {
                    cause is CancellationException || cause !is SQLiteException -> false
                    cause is SQLiteBlobTooBigException -> {
                        val rows = try {
                            repair()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            log("A library read met a row too big to read, and the repair failed (${e.javaClass.simpleName})")
                            null
                        }
                        if (rows != null) log("A library read met a row too big to read; repaired $rows rows")
                        if (rows != null && rows > 0 && !repaired) {
                            repaired = true
                        } else {
                            delay(pause(failures++))
                        }
                        true
                    }
                    else -> {
                        log("A library read failed (${cause.javaClass.simpleName}); trying again")
                        delay(pause(failures++))
                        true
                    }
                }
            }
            emitAll(retrying)
        }
    }

    private fun pause(failures: Long): Long = RETRY_MS * (1L shl failures.coerceAtMost(MAX_BACKOFF_STEPS.toLong()).toInt())

    private const val RETRY_MS = 1_000L
    private const val MAX_BACKOFF_STEPS = 6
}
