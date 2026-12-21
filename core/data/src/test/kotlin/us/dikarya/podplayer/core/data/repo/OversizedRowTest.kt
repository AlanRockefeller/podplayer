/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.data.repo

import android.database.sqlite.SQLiteBlobTooBigException
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.SQLiteMode
import us.dikarya.podplayer.core.data.DataState
import us.dikarya.podplayer.core.data.FEED_URL
import us.dikarya.podplayer.core.data.TestClock
import us.dikarya.podplayer.core.data.TestLayers
import us.dikarya.podplayer.core.data.db.PodDatabase
import us.dikarya.podplayer.core.data.db.RowLimits
import us.dikarya.podplayer.core.data.episode
import us.dikarya.podplayer.core.data.openDatabase
import us.dikarya.podplayer.core.data.parsedFeed
import us.dikarya.podplayer.core.feed.FieldLimits
import us.dikarya.podplayer.core.feed.Funding
import us.dikarya.podplayer.core.feed.ParsedFeed
import us.dikarya.podplayer.core.feed.Person
import us.dikarya.podplayer.core.feed.Transcript
import us.dikarya.podplayer.core.model.FundingLink
import us.dikarya.podplayer.core.net.UrlPolicy
import us.dikarya.podplayer.core.net.Validators

/**
 * DATA-1: Android reads every query result through a 2 MiB CursorWindow, and a row that doesn't fit an empty
 * window throws SQLiteBlobTooBigException on every read. Robolectric's NATIVE SQLite mode runs the real
 * CursorWindow code, so these tests see what a phone sees.
 */
@RunWith(AndroidJUnit4::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class OversizedRowTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val clock = TestClock()
    private lateinit var db: PodDatabase
    private lateinit var repos: Repositories

    @Before
    fun setUp() {
        db = openDatabase(File(tmp.root, "test.db"))
        repos = Repositories(db, clock) { "device-1" }
    }

    @After
    fun tearDown() = db.close()

    private suspend fun subscribe(): Long = (repos.feeds.subscribe(FEED_URL, ownerTyped = false) as SubscribeResult.Subscribed).feedId

    /** Three bytes in UTF-8 for every character. */
    private fun wide(chars: Int) = WIDE.repeat(chars)

    private fun longUrl(n: Int) = "https://cdn.example.com/" + "a".repeat(8 * 1024 - 40) + "?n=$n"

    /** Every field at its parser cap, in three-byte characters where the field is text. */
    private fun hostileFeed(): ParsedFeed = parsedFeed(
        listOf(
            episode(1).copy(
                notes = wide(FieldLimits.NOTES),
                transcripts = (1..FieldLimits.LIST).map { Transcript(longUrl(it), "text/vtt", "en", null) },
            ),
        ),
    ).copy(
        description = wide(FieldLimits.NOTES),
        categories = (1..FieldLimits.LIST).map { wide(FieldLimits.SHORT_TEXT - 4) + it },
        funding = (1..FieldLimits.LIST).map { Funding(longUrl(it), wide(FieldLimits.SHORT_TEXT)) },
        persons = (1..FieldLimits.LIST).map { Person(wide(FieldLimits.SHORT_TEXT), "host", "cast", longUrl(it), longUrl(it + 1000)) },
    )

    private fun bytes(table: String, columns: List<String>, id: Long): Long {
        val sum = columns.joinToString(" + ") { "COALESCE(length(CAST(`$it` AS BLOB)), 0)" }
        return db.openHelper.readableDatabase.query("SELECT $sum FROM $table WHERE id = $id").use { it.moveToFirst(); it.getLong(0) }
    }

    private val feedText = listOf(
        "url", "ownerApprovedHost", "title", "link", "description", "author", "imageUrl", "categoriesJson",
        "podcastGuid", "extrasJson", "etag", "lastModified", "lastRefreshError",
    )
    private val episodeText = listOf(
        "guid", "title", "enclosureUrl", "enclosureType", "notes", "imageUrl", "link", "chaptersUrl", "chaptersType",
        "extrasJson", "fingerprint",
    )

    private fun raw(sql: String) = db.openHelper.writableDatabase.execSQL(sql)

    @Test
    fun aFeedAtEveryParserCapIsStoredWithinTheRowLimitAndReadsBack() = runBlocking {
        val id = subscribe()
        val applied = repos.feeds.applyRefresh(id, hostileFeed()) as RefreshApplied.Applied
        assertEquals(1, applied.inserted)
        assertEquals("the show's row and the episode's were cut, and the refresh says so", 2, applied.cutToFit)
        val episodeId = repos.episodes.forFeed(id).first().single().id

        // Half the CursorWindow at most, so a row always fits with room to spare.
        val limit = 1024L * 1024
        assertTrue("feed row ${bytes("feeds", feedText, id)} bytes", bytes("feeds", feedText, id) <= limit)
        assertTrue("episode row ${bytes("episodes", episodeText, episodeId)} bytes", bytes("episodes", episodeText, episodeId) <= limit)

        // Every read the screens and the refresh make still works.
        assertEquals(listOf(id), repos.feeds.feeds().first().map { it.id })
        assertEquals(listOf(id), repos.feeds.allFeeds().first().map { it.id })
        assertNotNull(repos.feeds.feed(id).first())
        assertNotNull(repos.feeds.get(id))
        assertNotNull(repos.feeds.refreshTarget(id))
        assertEquals(listOf(episodeId), repos.episodes.latest(10).first().map { it.id })
        val stored = repos.episodes.observe(episodeId).first()!!
        // What fits is kept: the notes are the start of the feed's notes, not dropped.
        assertTrue(stored.notes!!.length > 1000)
        assertTrue(wide(FieldLimits.NOTES).startsWith(stored.notes!!))

        // The same feed again is not a change, and it can still be applied (the row is read before it is written).
        val again = repos.feeds.applyRefresh(id, hostileFeed()) as RefreshApplied.Applied
        assertEquals(1, again.unchanged)
        assertEquals(0, again.updated)
    }

    /**
     * CodeRabbit on PR 23: the refresh writes the response's validators after the feed is stored, and a later one
     * may write an error message or move the URL. A show fitted to the limit must stay within it after all of them.
     */
    @Test
    fun aShowFittedToTheLimitStaysWithinItAfterValidatorsAnErrorAndAMove() = runBlocking {
        val id = subscribe()
        repos.feeds.applyRefresh(id, hostileFeed())
        // The largest of each that can reach the row: validators are printable ASCII up to their cap, the error is
        // capped in characters, and a moved URL is percent-encoded, up to nine bytes for each character typed.
        val etag = "\"" + "e".repeat(Validators.MAX_LENGTH - 2) + "\""
        repos.feeds.recordRefreshSuccess(id, Validators.of(etag, "L".repeat(Validators.MAX_LENGTH)), clock.now)
        assertEquals(etag, repos.feeds.refreshTarget(id)!!.validators.etag)
        repos.feeds.recordRefreshFailure(id, wide(10_000), clock.now) { clock.now }
        val moved = "https://moved.example.com/" + wide(UrlPolicy.MAX_URL_LENGTH - 26)
        assertEquals(MoveResult.Moved, repos.feeds.moveUrl(id, moved))

        val limit = 1024L * 1024
        assertTrue("feed row ${bytes("feeds", feedText, id)} bytes", bytes("feeds", feedText, id) <= limit)
        assertNotNull(repos.feeds.get(id))
    }

    @Test
    fun libraryReadsSurviveARowAlreadyTooBigToRead() = runBlocking {
        val id = subscribe()
        repos.feeds.applyRefresh(id, parsedFeed((1..3).map { episode(it) }))
        val episodeId = repos.episodes.forFeed(id).first().first().id
        repos.queue.add(episodeId)
        repos.playback.savePosition(episodeId, 5_000, 60_000)
        repos.starred.setStarred(episodeId, true)
        // Written as an older version could have: 4.5 MB of description and 3 MB of notes.
        raw("UPDATE feeds SET description = replace(hex(zeroblob(1500000)), '00', '$WIDE') WHERE id = $id")
        raw("UPDATE episodes SET notes = replace(hex(zeroblob(1000000)), '00', '$WIDE') WHERE id = $episodeId")
        assertThrows(SQLiteBlobTooBigException::class.java) { runBlocking { db.feeds().get(id) } }

        assertEquals(listOf(id), repos.feeds.feeds().first().map { it.id })
        assertEquals(listOf(id), repos.feeds.allFeeds().first().map { it.id })
        assertEquals(3, repos.episodes.latest(10).first().size)
        assertEquals(3, repos.episodes.forFeed(id).first().size)
        assertEquals(listOf(episodeId), repos.queue.episodes().first().map { it.id })
        assertEquals(listOf(episodeId), repos.playback.inProgress(10).first().map { it.id })
        assertEquals(listOf(episodeId), repos.starred.starred().first().map { it.id })
        assertNotNull(repos.feeds.feed(id).first())
        assertNotNull(repos.episodes.observe(episodeId).first())
        // Reading the single rows repaired them, so the rest of the app can read them again.
        assertTrue(bytes("feeds", feedText, id) <= 1024L * 1024)
        assertTrue(bytes("episodes", episodeText, episodeId) <= 1024L * 1024)
        assertNotNull(repos.feeds.get(id))
        assertNotNull(repos.episodes.get(episodeId))
    }

    @Test
    fun theFundingLinksSurviveARowAlreadyTooBigToRead() = runBlocking {
        val id = subscribe()
        raw("UPDATE feeds SET description = replace(hex(zeroblob(1500000)), '00', '$WIDE') WHERE id = $id")
        assertThrows(SQLiteBlobTooBigException::class.java) { runBlocking { db.feeds().get(id) } }
        // The episode page follows the show's funding links with the episode (PR #37 review): the read repairs the row
        // and tries again, instead of ending the page's updates.
        assertEquals(emptyList<FundingLink>(), repos.feeds.funding(id).first())
        assertNotNull(repos.feeds.get(id))
    }

    /** The owner reads the app log, not logcat: a repair the library made on its own is written there. */
    @Test
    fun aRepairedReadIsWrittenToTheAppLog() = runBlocking {
        val layers = TestLayers(File(tmp.root, "layer"), clock)
        val layer = layers.open()
        try {
            val repos = layer.awaitRepositories()!!
            val id = (repos.feeds.subscribe(FEED_URL, ownerTyped = false) as SubscribeResult.Subscribed).feedId
            val database = (layer.state.value as DataState.Ready).database
            database.openHelper.writableDatabase.execSQL(
                "UPDATE feeds SET description = replace(hex(zeroblob(1500000)), '00', '$WIDE') WHERE id = $id",
            )
            // One show's page reads its whole row.
            assertNotNull(repos.feeds.feed(id).first())
            layers.log.flush()
            val lines = layers.log.snapshot(1_000_000).joinToString("\n").lines()
            val line = lines.singleOrNull { "too big to read" in it }
            assertNotNull(lines.joinToString("\n"), line)
            assertTrue(line!!, "repaired 1 rows" in line)
            assertTrue(line, "example.com" !in line)
        } finally {
            layer.close()
            layers.log.close()
        }
    }

    @Test
    fun cuttingToABytebudgetNeverSplitsACharacter() {
        val text = "a" + EMOJI + WIDE + "b"
        assertEquals(1 + 4 + 3 + 1L, RowLimits.utf8Bytes(text))
        assertEquals("a", RowLimits.cutToBytes(text, 4))
        assertEquals("a$EMOJI", RowLimits.cutToBytes(text, 5))
        assertEquals("a$EMOJI", RowLimits.cutToBytes(text, 7))
        assertEquals(text, RowLimits.cutToBytes(text, 9))
    }

    private companion object {
        const val EMOJI = "😀"
        const val WIDE = "漢"
    }
}
