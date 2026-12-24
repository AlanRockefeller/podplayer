/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.data.db

import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.SQLiteMode
import us.dikarya.podplayer.core.data.TestClock
import us.dikarya.podplayer.core.data.TestLayers
import us.dikarya.podplayer.core.data.appContext
import us.dikarya.podplayer.core.data.repo.Dismissal
import us.dikarya.podplayer.core.data.repo.Repositories
import us.dikarya.podplayer.core.data.repo.SoundScanJob
import us.dikarya.podplayer.core.model.AdBreak
import us.dikarya.podplayer.core.model.AdSkipMode
import us.dikarya.podplayer.core.model.AdSkipRecord
import us.dikarya.podplayer.core.model.AdSkipTrigger
import us.dikarya.podplayer.core.model.BreakCategory
import us.dikarya.podplayer.core.model.BreakOffer
import us.dikarya.podplayer.core.model.BreakSource
import us.dikarya.podplayer.core.model.Chapter
import us.dikarya.podplayer.core.model.ChapterSource
import us.dikarya.podplayer.core.model.EpisodeActionKind
import us.dikarya.podplayer.core.model.PositionCause
import us.dikarya.podplayer.core.model.ShowLoudness
import us.dikarya.podplayer.core.model.ShowSkips
import us.dikarya.podplayer.core.model.SoundBreakRule
import us.dikarya.podplayer.core.model.SoundMatch
import us.dikarya.podplayer.core.model.SoundRuleKind
import us.dikarya.podplayer.core.model.SoundTemplate
import us.dikarya.podplayer.core.model.SoundTemplateRules

/**
 * Migration scaffolding (SPEC §7, LESSONS "Storage": subscriptions lost on an upgrade).
 *
 * Every schema version ever shipped is rebuilt from its exported schema file in `core/data/schemas/`, filled
 * with that version's seed data, then opened by the current code, which runs every migration and makes Room
 * validate the result. The data must survive. Adding version N+1 therefore needs, or these tests fail:
 * the exported `N+1.json` (the build writes it), a migration N to N+1 in [Migrations.ALL], and an entry for
 * N+1 in [MigrationSeeds]. Keep the old seeds: they are the "saved old databases" LESSONS asks for.
 */
@RunWith(AndroidJUnit4::class)
class MigrationTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun everyVersionHasAnExportedSchemaAndNothingBeyond() {
        for (version in 1..PodDatabase.VERSION) assertNotNull("schema $version", SchemaFiles.json(version))
        assertNull(SchemaFiles.json(PodDatabase.VERSION + 1))
    }

    @Test
    fun everyVersionHasAMigrationToTheNext() {
        for (from in 1 until PodDatabase.VERSION) {
            assertTrue("no migration from $from", Migrations.ALL.any { it.startVersion == from && it.endVersion == from + 1 })
        }
        assertTrue(Migrations.ALL.all { it.endVersion == it.startVersion + 1 && it.endVersion <= PodDatabase.VERSION })
    }

    @Test
    fun everyVersionHasSeedDataAndChecks() {
        assertEquals((1..PodDatabase.VERSION).toSet(), MigrationSeeds.byVersion.keys)
    }

    @Test
    fun theNewestSchemaFileMatchesTheCode() {
        val file = File(tmp.root, "fresh.db")
        val db = PodDatabases.builder(appContext(), file).build()
        db.openHelper.writableDatabase
        db.close()
        val stored = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { raw ->
            raw.rawQuery("SELECT identity_hash FROM room_master_table", null).use { it.moveToFirst(); it.getString(0) }
        }
        assertEquals(SchemaFiles.identityHash(PodDatabase.VERSION), stored)
    }

    @Test
    fun everyOldVersionMigratesToTheCurrentOneKeepingItsData() = runBlocking {
        for ((version, seed) in MigrationSeeds.byVersion) {
            val file = File(tmp.root, "v$version.db")
            SchemaFiles.create(file, version)
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { raw ->
                seed.sql.forEach { raw.execSQL(it) }
            }
            val db = PodDatabases.builder(appContext(), file).build()
            try {
                // Opening runs the migrations; Room then checks the schema and throws if it is wrong.
                db.openHelper.writableDatabase
                seed.check(Repositories(db, TestClock()) { "d" })
            } finally {
                db.close()
            }
        }
    }

    /** DATA-1 through the real start-up path, which checks and backs up the database before migrating it. */
    @Test
    @SQLiteMode(SQLiteMode.Mode.NATIVE)
    fun theAppOpensALibraryThatHasARowTooBigToRead() = runBlocking {
        val layers = TestLayers(tmp.root, TestClock())
        val file = layers.files.databaseFile.also { it.parentFile!!.mkdirs() }
        SchemaFiles.create(file, 5)
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { raw ->
            MigrationSeeds.byVersion.getValue(5).sql.forEach { raw.execSQL(it) }
            raw.execSQL("UPDATE feeds SET description = replace(hex(zeroblob(1500000)), '00', '漢') WHERE id = 1")
        }
        val layer = layers.open()
        try {
            val repos = withTimeout(30_000) { layer.awaitRepositories() }
            assertNotNull("the library opened: ${layer.state.value}", repos)
            assertEquals(listOf("Show"), repos!!.feeds.feeds().first().map { it.title })
            assertTrue(repos.feeds.get(1)!!.description!!.isNotEmpty())
        } finally {
            layer.close()
        }
    }

    /**
     * DATA-1: before v6 a hostile feed could store a row larger than Android's 2 MiB CursorWindow, and every read
     * of it then threw, so the app crashed on every start. Upgrading cuts such rows down without reading them.
     */
    @Test
    @SQLiteMode(SQLiteMode.Mode.NATIVE)
    fun aRowTooBigToReadIsCutDownByTheUpgrade() = runBlocking {
        val file = File(tmp.root, "oversized.db")
        SchemaFiles.create(file, 5)
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { raw ->
            MigrationSeeds.byVersion.getValue(5).sql.forEach { raw.execSQL(it) }
            // 4.5 MB of description, 3 MB of extras and 3 MB of notes, as a hostile feed could store before v6.
            raw.execSQL("UPDATE feeds SET description = replace(hex(zeroblob(1500000)), '00', '漢'), extrasJson = replace(hex(zeroblob(1500000)), '00', 'x') WHERE id = 2")
            raw.execSQL("UPDATE episodes SET notes = replace(hex(zeroblob(1000000)), '00', '漢'), extrasJson = '{\"transcripts\":[]}' WHERE id = 20")
        }
        val db = PodDatabases.builder(appContext(), file).build()
        try {
            val repos = Repositories(db, TestClock()) { "d" }
            val feed = repos.feeds.get(2)!!
            assertEquals("Aside", feed.title)
            assertTrue(feed.description!!.isNotEmpty() && feed.description!!.all { it == '漢' })
            val episode = repos.episodes.get(20)!!
            assertEquals("Heard", episode.title)
            assertTrue(episode.notes!!.isNotEmpty() && episode.notes!!.all { it == '漢' })
            assertEquals(4242L, repos.playback.get(20)!!.positionMs)
            // Rows that were small to begin with are untouched.
            assertEquals("Show", repos.feeds.get(1)!!.title)
        } finally {
            db.close()
        }
    }
}

/** Seed data and checks for each schema version. Never edit an old entry; add one per new version. */
internal object MigrationSeeds {
    class Seed(val sql: List<String>, val check: suspend (Repositories) -> Unit)

    val byVersion: Map<Int, Seed> = mapOf(
        1 to Seed(
            sql = listOf(
                "INSERT INTO feeds (id, url, title, subscribedAt, consecutiveFailures) VALUES (1, 'https://f.example.com/rss', 'Show', 1, 0)",
                "INSERT INTO episodes (id, feedId, guid, title, publishedAt, firstSeenAt, enclosureUrl, fingerprint, inFeed) " +
                    "VALUES (10, 1, 'g1', 'One', 100, 100, 'https://f.example.com/1.mp3', 'fp', 1)",
                "INSERT INTO episodes (id, feedId, guid, title, publishedAt, firstSeenAt, enclosureUrl, fingerprint, inFeed) " +
                    "VALUES (11, 1, 'g2', 'Two', 200, 200, 'https://f.example.com/2.mp3', 'fp', 0)",
                "INSERT INTO queue_entries (episodeId, position, addedAt) VALUES (11, 0, 5)",
                "INSERT INTO playback_records (episodeId, positionMs, durationMs, played, updatedAt) VALUES (10, 4242, 9000, 0, 7)",
                "INSERT INTO feed_settings (feedId, playbackSpeed) VALUES (1, 1.5)",
            ),
            check = { repos ->
                assertEquals(listOf("Show"), repos.feeds.feeds().first().map { it.title })
                assertEquals(listOf(11L), repos.queue.entries().first().map { it.episodeId })
                assertEquals(4242L, repos.playback.get(10)!!.positionMs)
                assertEquals(false, repos.episodes.get(11)!!.inFeed)
                assertEquals(1.5f, repos.feedSettings.speed(1).first())
                // Version 2 added the position log; a migrated database starts with it empty.
                assertEquals(emptyList<Any>(), repos.logs.positionLog(10).first())
            },
        ),
        2 to Seed(
            sql = listOf(
                "INSERT INTO feeds (id, url, title, subscribedAt, consecutiveFailures) VALUES (1, 'https://f.example.com/rss', 'Show', 1, 0)",
                "INSERT INTO episodes (id, feedId, guid, title, publishedAt, firstSeenAt, enclosureUrl, fingerprint, inFeed) " +
                    "VALUES (10, 1, 'g1', 'One', 100, 100, 'https://f.example.com/1.mp3', 'fp', 1)",
                "INSERT INTO position_log (id, episodeId, at, fromMs, toMs, cause, streaming) VALUES (1, 10, 50, 0, 61000, 'Restore', 0)",
                // An episode id with no episode row: the log has no foreign key, so it outlives an unsubscribe.
                "INSERT INTO position_log (id, episodeId, at, fromMs, toMs, cause, streaming) VALUES (2, 999, 60, 5000, 1000, 'Unexplained', 1)",
            ),
            check = { repos ->
                val log = repos.logs.positionLog(10).first()
                assertEquals(listOf(999L, 10L), log.map { it.episodeId })
                assertEquals(PositionCause.Unexplained, log.first().cause)
                assertEquals(true, log.first().streaming)
                // Version 3 added stars; every migrated episode starts unstarred.
                assertEquals(false, repos.episodes.get(10)!!.starred)
                assertEquals(emptyList<Any>(), repos.starred.starred().first())
            },
        ),
        3 to Seed(
            sql = listOf(
                "INSERT INTO feeds (id, url, title, subscribedAt, consecutiveFailures) VALUES (1, 'https://f.example.com/rss', 'Show', 1, 0)",
                "INSERT INTO episodes (id, feedId, guid, title, publishedAt, firstSeenAt, enclosureUrl, fingerprint, inFeed, starred, starredAt) " +
                    "VALUES (10, 1, 'g1', 'One', 100, 100, 'https://f.example.com/1.mp3', 'fp', 1, 1, 500)",
                "INSERT INTO episodes (id, feedId, guid, title, publishedAt, firstSeenAt, enclosureUrl, fingerprint, inFeed, starred, starredAt) " +
                    "VALUES (11, 1, 'g2', 'Two', 200, 200, 'https://f.example.com/2.mp3', 'fp', 1, 1, 900)",
                "INSERT INTO episodes (id, feedId, guid, title, publishedAt, firstSeenAt, enclosureUrl, fingerprint, inFeed) " +
                    "VALUES (12, 1, 'g3', 'Three', 300, 300, 'https://f.example.com/3.mp3', 'fp', 1)",
                "INSERT INTO episode_actions (id, episodeId, kind, at, deviceId, synced) VALUES (1, 11, 'Starred', 900, 'd', 0)",
            ),
            check = { repos ->
                assertEquals(listOf(11L, 10L), repos.starred.starred().first().map { it.id })
                assertEquals(500L, repos.episodes.get(10)!!.starredAt)
                assertEquals(false, repos.episodes.get(12)!!.starred)
                assertEquals(listOf(EpisodeActionKind.Starred), repos.actions.unsynced(10).map { it.kind })
                // Version 4 added auto-download; a migrated show starts with it off and nothing marked.
                assertEquals(false, repos.feedSettings.autoDownload(1).first())
                assertEquals(emptyList<Any>(), repos.downloadRules.autoDownloadCandidates(10))
            },
        ),
        4 to Seed(
            sql = listOf(
                "INSERT INTO feeds (id, url, title, subscribedAt, consecutiveFailures) VALUES (1, 'https://f.example.com/rss', 'Show', 1, 0)",
                "INSERT INTO feed_settings (feedId, playbackSpeed, autoDownloadSince) VALUES (1, NULL, 150)",
                "INSERT INTO episodes (id, feedId, guid, title, publishedAt, firstSeenAt, enclosureUrl, fingerprint, inFeed, starred) " +
                    "VALUES (10, 1, 'g1', 'Old', 100, 100, 'https://f.example.com/1.mp3', 'fp', 1, 0)",
                "INSERT INTO episodes (id, feedId, guid, title, publishedAt, firstSeenAt, enclosureUrl, fingerprint, inFeed, starred, autoDownloadedAt) " +
                    "VALUES (11, 1, 'g2', 'Queued once', 200, 200, 'https://f.example.com/2.mp3', 'fp', 1, 0, 210)",
                "INSERT INTO episodes (id, feedId, guid, title, publishedAt, firstSeenAt, enclosureUrl, fingerprint, inFeed, starred) " +
                    "VALUES (12, 1, 'g3', 'New', 300, 300, 'https://f.example.com/3.mp3', 'fp', 1, 0)",
            ),
            check = { repos ->
                assertEquals(true, repos.feedSettings.autoDownload(1).first())
                assertEquals(150L, repos.feedSettings.autoDownloadSince(1))
                assertEquals(listOf(12L), repos.downloadRules.autoDownloadCandidates(10).map { it.id })
                // Version 5 added kept-aside shows; every migrated show is a subscription.
                assertEquals(listOf(true), repos.feeds.feeds().first().map { it.subscribed })
                assertEquals(listOf(1L), repos.feeds.allFeedIds())
            },
        ),
        5 to Seed(
            sql = listOf(
                "INSERT INTO feeds (id, url, title, subscribedAt, consecutiveFailures, subscribed) VALUES (1, 'https://f.example.com/rss', 'Show', 1, 0, 1)",
                "INSERT INTO feeds (id, url, title, subscribedAt, consecutiveFailures, subscribed) VALUES (2, 'https://g.example.com/rss', 'Aside', 2, 0, 0)",
                "INSERT INTO episodes (id, feedId, guid, title, publishedAt, firstSeenAt, enclosureUrl, fingerprint, inFeed, starred) " +
                    "VALUES (20, 2, 'g1', 'Heard', 100, 100, 'https://g.example.com/1.mp3', 'fp', 1, 0)",
                "INSERT INTO playback_records (episodeId, positionMs, durationMs, played, updatedAt) VALUES (20, 4242, 9000, 0, 7)",
            ),
            check = { repos ->
                assertEquals(listOf("Show"), repos.feeds.feeds().first().map { it.title })
                assertEquals(false, repos.feeds.get(2)!!.subscribed)
                assertEquals(4242L, repos.playback.get(20)!!.positionMs)
                assertEquals(listOf(1L), repos.feeds.allFeedIds())
            },
        ),
        6 to Seed(
            sql = listOf(
                "INSERT INTO feeds (id, url, title, description, subscribedAt, consecutiveFailures, subscribed) " +
                    "VALUES (1, 'https://f.example.com/rss', 'Show', 'About the show', 1, 0, 1)",
                "INSERT INTO episodes (id, feedId, guid, title, publishedAt, firstSeenAt, enclosureUrl, notes, extrasJson, fingerprint, inFeed, starred) " +
                    "VALUES (10, 1, 'g1', 'One', 100, 100, 'https://f.example.com/1.mp3', '<p>Notes</p>', '{\"transcripts\":[]}', 'fp', 1, 0)",
            ),
            check = { repos ->
                // Version 6 only cut down rows too big to read (DATA-1); ordinary rows keep everything.
                assertEquals("About the show", repos.feeds.get(1)!!.description)
                assertEquals("<p>Notes</p>", repos.episodes.get(10)!!.notes)
                // Version 7 added previous feed addresses; a migrated show has none until it moves.
                assertEquals(mapOf("https://f.example.com/rss" to 1L), repos.feeds.subscribedUrls().first())
            },
        ),
        7 to Seed(
            sql = listOf(
                "INSERT INTO feeds (id, url, title, subscribedAt, consecutiveFailures, subscribed) VALUES (1, 'https://new.example.com/rss', 'Show', 1, 0, 1)",
                "INSERT INTO feed_previous_urls (url, feedId, movedAt) VALUES ('http://old.example.com/rss', 1, 5)",
            ),
            check = { repos ->
                assertEquals(
                    mapOf("https://new.example.com/rss" to 1L, "http://old.example.com/rss" to 1L),
                    repos.feeds.subscribedUrls().first(),
                )
            },
        ),
        8 to Seed(
            sql = listOf(
                "INSERT INTO feeds (id, url, title, subscribedAt, consecutiveFailures, subscribed) VALUES (1, 'https://f.example.com/rss', 'Show', 1, 0, 1)",
                "INSERT INTO episodes (id, feedId, guid, title, publishedAt, firstSeenAt, enclosureUrl, fingerprint, inFeed, starred) " +
                    "VALUES (10, 1, 'g1', 'One', 100, 100, 'https://f.example.com/1.mp3', 'fp', 1, 0)",
                "INSERT INTO chapters (episodeId, source, idx, startMs, endMs, title, url, toc) VALUES " +
                    "(10, 'Feed', 0, 0, NULL, 'Intro', NULL, 1), (10, 'Feed', 1, 60000, 90000, 'Ad', 'https://ad.example.com/', 0), " +
                    "(10, 'File', 0, 0, NULL, 'From the file', NULL, 1)",
                "INSERT INTO chapter_sources (episodeId, source, url, etag, lastModified, fileCompletedAt, attemptAt, successAt, problem, chosen) " +
                    "VALUES (10, 'Feed', 'https://f.example.com/1.json', '\"v1\"', NULL, NULL, 5, 5, NULL, 1), " +
                    "(10, 'File', NULL, NULL, NULL, 7, 8, 8, NULL, 0)",
            ),
            check = { repos ->
                assertEquals(
                    listOf(Chapter(0, title = "Intro"), Chapter(60_000, 90_000, "Ad", "https://ad.example.com/", toc = false)),
                    repos.chapters.chosenNow(10),
                )
                val feed = repos.chapters.state(10, ChapterSource.Feed)!!
                assertEquals("\"v1\"", feed.validators.etag)
                assertTrue(feed.chosen)
                assertEquals(7L, repos.chapters.state(10, ChapterSource.File)!!.fileCompletedAt)
                // Version 9 added loudness: a migrated show is levelled with no offset, and nothing is measured yet.
                assertEquals(ShowLoudness(), repos.feedSettings.loudnessNow(1))
                assertNull(repos.loudness.measurement(10))
            },
        ),
        9 to Seed(
            sql = listOf(
                "INSERT INTO feeds (id, url, title, subscribedAt, consecutiveFailures, subscribed) VALUES (1, 'https://f.example.com/rss', 'Show', 1, 0, 1)",
                "INSERT INTO episodes (id, feedId, guid, title, publishedAt, firstSeenAt, enclosureUrl, fingerprint, inFeed, starred) " +
                    "VALUES (10, 1, 'g1', 'One', 100, 100, 'https://f.example.com/1.mp3', 'fp', 1, 0)",
                "INSERT INTO media_files (episodeId, relativePath, state, bytesDownloaded, totalBytes, probedDurationMs, mimeType, completedAt, updatedAt) " +
                    "VALUES (10, 'media/1/10.mp3', 'Complete', 1000, 1000, 60000, 'audio/mpeg', 50, 50)",
                "INSERT INTO feed_settings (feedId, playbackSpeed, autoDownloadSince, loudnessOff, loudnessOffsetDb) VALUES (1, NULL, NULL, 1, -3.0)",
                "INSERT INTO loudness (episodeId, completedAt, integratedLufs, samplePeak, channels, sampleRate, durationMs, decodeMs, " +
                    "peakHeapBytes, decoder, problem, measuredAt) VALUES (10, 50, -19.5, 0.8, 2, 44100, 60000, 900, 1000, 'c2.android.mp3.decoder', NULL, 60)",
            ),
            check = { repos ->
                assertEquals(-19.5, repos.loudness.measurement(10)!!.integratedLufs!!, 0.0)
                assertEquals("c2.android.mp3.decoder", repos.loudness.measurement(10)!!.decoder)
                assertEquals(ShowLoudness(off = true, offsetDb = -3f), repos.feedSettings.loudnessNow(1))
                // Version 10 added intro and outro skips: a migrated show skips nothing, its other settings kept.
                assertEquals(ShowSkips(), repos.feedSettings.skipsNow(1))
            },
        ),
        10 to Seed(
            sql = listOf(
                "INSERT INTO feeds (id, url, title, subscribedAt, consecutiveFailures, subscribed) VALUES (1, 'https://f.example.com/rss', 'Show', 1, 0, 1)",
                "INSERT INTO feed_settings (feedId, playbackSpeed, autoDownloadSince, loudnessOff, loudnessOffsetDb, skipIntroSeconds, skipOutroSeconds) " +
                    "VALUES (1, 1.25, NULL, 0, 3.0, 45, 120)",
                "INSERT INTO position_log (episodeId, at, fromMs, toMs, cause, streaming) VALUES (10, 5, 0, 45000, 'SkipIntro', 0)",
                "INSERT INTO episodes (id, feedId, guid, title, publishedAt, firstSeenAt, enclosureUrl, fingerprint, inFeed, starred) " +
                    "VALUES (10, 1, 'g1', 'One', 100, 100, 'https://f.example.com/1.mp3', 'fp', 1, 0)",
            ),
            check = { repos ->
                assertEquals(ShowSkips(introSeconds = 45, outroSeconds = 120), repos.feedSettings.skipsNow(1))
                assertEquals(1.25f, repos.feedSettings.speed(1).first())
                assertEquals(PositionCause.SkipIntro, repos.logs.positionLog(10).first().single().cause)
                // Version 11 added dismissals from Home's New episodes: nothing migrated is dismissed.
                assertEquals(listOf(10L), repos.episodes.latest(10).first().map { it.id })
            },
        ),
        11 to Seed(
            sql = listOf(
                "INSERT INTO feeds (id, url, title, subscribedAt, consecutiveFailures, subscribed) VALUES (1, 'https://f.example.com/rss', 'Show', 1, 0, 1)",
                "INSERT INTO episodes (id, feedId, guid, title, publishedAt, firstSeenAt, enclosureUrl, fingerprint, inFeed, starred, dismissedAt) " +
                    "VALUES (10, 1, 'g1', 'One', 100, 100, 'https://f.example.com/1.mp3', 'fp', 1, 0, NULL), " +
                    "(11, 1, 'g2', 'Two', 200, 200, 'https://f.example.com/2.mp3', 'fp', 1, 0, 5000)",
            ),
            check = { repos ->
                assertEquals(listOf(10L), repos.episodes.latest(10).first().map { it.id })
                assertEquals(1, repos.newEpisodes.undo(Dismissal(at = 5000, count = 1)))
                assertEquals(listOf(11L, 10L), repos.episodes.latest(10).first().map { it.id })
                // Version 12 added ad skipping: no show has a mode of its own (the global default, Off), no skips logged.
                assertNull(repos.feedSettings.adSkipModeNow(1))
                assertEquals(emptyList<AdSkipRecord>(), repos.logs.adSkips(10).first())
            },
        ),
        12 to Seed(
            sql = listOf(
                "INSERT INTO feeds (id, url, title, subscribedAt, consecutiveFailures, subscribed) VALUES (1, 'https://f.example.com/rss', 'Show', 1, 0, 1)",
                "INSERT INTO feed_settings (feedId, playbackSpeed, autoDownloadSince, loudnessOff, loudnessOffsetDb, skipIntroSeconds, skipOutroSeconds, adSkipMode) " +
                    "VALUES (1, NULL, NULL, 0, 0, 30, 0, 'AutoSkip')",
                "INSERT INTO ad_skips (episodeId, at, startMs, endMs, category, source, skippedBy, undoneAt) " +
                    "VALUES (10, 5, 300000, 392000, 'PaidAd', 'Chapter', 'Auto', 9), (10, 7, 0, 30000, 'CrossPromo', 'Chapter', 'Button', NULL)",
                "INSERT INTO position_log (episodeId, at, fromMs, toMs, cause, streaming) VALUES (10, 5, 300000, 392000, 'AdSkip', 0)",
            ),
            check = { repos ->
                assertEquals(AdSkipMode.AutoSkip, repos.feedSettings.adSkipModeNow(1))
                assertEquals(ShowSkips(introSeconds = 30), repos.feedSettings.skipsNow(1))
                val skips = repos.logs.adSkips(10).first()
                assertEquals(listOf(AdSkipTrigger.Button, AdSkipTrigger.Auto), skips.map { it.trigger })
                assertEquals(9L, skips.last().undoneAt)
                assertEquals(BreakCategory.CrossPromo, skips.first().category)
                assertEquals(PositionCause.AdSkip, repos.logs.positionLog(10).first().single().cause)
                // Version 13 added sound templates: a migrated show has none, and nothing is matched.
                assertEquals(emptyList<SoundTemplate>(), repos.soundTemplates.forShow(1).first())
                assertEquals(emptyList<SoundScanJob>(), repos.soundTemplates.pendingScans())
            },
        ),
        13 to Seed(
            sql = listOf(
                "INSERT INTO feeds (id, url, title, subscribedAt, consecutiveFailures, subscribed) VALUES (1, 'https://f.example.com/rss', 'Show', 1, 0, 1)",
                "INSERT INTO episodes (id, feedId, guid, title, publishedAt, firstSeenAt, enclosureUrl, fingerprint, inFeed, starred) " +
                    "VALUES (10, 1, 'g1', 'One', 100, 100, 'https://f.example.com/1.mp3', 'fp', 1, 0)",
                "INSERT INTO media_files (episodeId, relativePath, state, bytesDownloaded, totalBytes, probedDurationMs, mimeType, completedAt, updatedAt) " +
                    "VALUES (10, 'media/1/10.mp3', 'Complete', 1000, 1000, 60000, 'audio/mpeg', 50, 50)",
                // 1 s of 16-bit silence: 32,000 zero bytes.
                "INSERT INTO sound_templates (id, feedId, category, name, pcm, lengthMs, createdAt, sourceEpisodeId, sourceStartMs) " +
                    "VALUES (5, 1, 'CrossPromo', 'Promo sting', zeroblob(32000), 1000, 70, 10, 12000)",
                "INSERT INTO sound_scans (episodeId, templateId, completedAt, scannedAt, audioMs, cpuMs, matches, problem) VALUES (10, 5, 50, 80, 60000, 700, 1, NULL)",
                "INSERT INTO sound_matches (episodeId, templateId, completedAt, startMs, endMs, score) VALUES (10, 5, 50, 30000, 31000, 0.91)",
            ),
            check = { repos ->
                val sound = repos.soundTemplates.forShow(1).first().single()
                assertEquals(SoundTemplate(5, 1, BreakCategory.CrossPromo, "Promo sting", 1_000, 70, 10, 12_000), sound)
                assertEquals(16_000, repos.soundTemplates.pcm(5)!!.size)
                assertEquals(listOf(SoundMatch(10, 5, 30_000, 31_000, 0.91f)), repos.soundTemplates.matches(10).first())
                assertEquals(700L, repos.soundTemplates.scans().first().single().scan.cpuMs)
                assertEquals(emptyList<SoundScanJob>(), repos.soundTemplates.pendingScans())
                // Version 14 added break rules and corrections: a migrated sound has no rule, the first threshold and no
                // corrections, and an old skip record names no sound and was never counted.
                assertEquals(SoundBreakRule(), sound.rule)
                assertEquals(SoundTemplateRules.DEFAULT_THRESHOLD, sound.threshold)
                assertEquals(0, sound.corrections)
                assertEquals(null, sound.buttonOnlySince)
                // With no rule, its one match offers nothing (no next sound): no break.
                assertEquals(emptyList<AdBreak>(), repos.soundTemplates.breaks(10).first())
            },
        ),
        14 to Seed(
            sql = listOf(
                "INSERT INTO feeds (id, url, title, subscribedAt, consecutiveFailures, subscribed) VALUES (1, 'https://f.example.com/rss', 'Show', 1, 0, 1)",
                "INSERT INTO episodes (id, feedId, guid, title, publishedAt, firstSeenAt, enclosureUrl, fingerprint, inFeed, starred) " +
                    "VALUES (10, 1, 'g1', 'One', 100, 100, 'https://f.example.com/1.mp3', 'fp', 1, 0)",
                "INSERT INTO media_files (episodeId, relativePath, state, bytesDownloaded, totalBytes, probedDurationMs, mimeType, completedAt, updatedAt) " +
                    "VALUES (10, 'media/1/10.mp3', 'Complete', 1000, 1000, 600000, 'audio/mpeg', 50, 50)",
                "INSERT INTO sound_templates (id, feedId, category, name, pcm, lengthMs, createdAt, sourceEpisodeId, sourceStartMs, rule, " +
                    "ruleEndTemplateId, ruleMinutes, threshold, corrections, buttonOnlySince) " +
                    "VALUES (5, 1, 'PaidAd', 'Start', zeroblob(32000), 1000, 70, NULL, NULL, 'UntilSound', 6, NULL, 0.85, 2, NULL), " +
                    "(6, 1, 'PaidAd', 'End', zeroblob(32000), 1000, 71, NULL, NULL, 'None', NULL, NULL, 0.6, 3, 99)",
                "INSERT INTO sound_scans (episodeId, templateId, completedAt, scannedAt, audioMs, cpuMs, matches, problem) VALUES " +
                    "(10, 5, 50, 80, 600000, 700, 1, NULL), (10, 6, 50, 80, 600000, 700, 1, NULL)",
                "INSERT INTO sound_matches (episodeId, templateId, completedAt, startMs, endMs, score) VALUES " +
                    "(10, 5, 50, 30000, 31000, 0.91), (10, 6, 50, 120000, 121000, 0.88)",
                "INSERT INTO ad_skips (episodeId, at, startMs, endMs, category, source, skippedBy, undoneAt, templateId, correctedAt) " +
                    "VALUES (10, 5, 30000, 121000, 'PaidAd', 'SoundTemplate', 'Auto', 9, 5, 9)",
            ),
            check = { repos ->
                val (start, end) = repos.soundTemplates.forShow(1).first()
                assertEquals(SoundBreakRule(SoundRuleKind.UntilSound, endTemplateId = 6), start.rule)
                assertEquals(0.85f, start.threshold)
                assertEquals(2, start.corrections)
                assertEquals(99L, end.buttonOnlySince)
                assertEquals(
                    listOf(AdBreak(30_000, 121_000, BreakCategory.PaidAd, BreakSource.SoundTemplate, 0.88f, 5, BreakOffer.Skip)),
                    repos.soundTemplates.breaks(10).first(),
                )
                val skip = repos.logs.adSkips(10).first().single()
                assertEquals(5L, skip.templateId)
                assertEquals(9L, skip.correctedAt)
                // Version 15 added every sound a skip covered: a migrated skip names only the one it had.
                assertEquals(emptyList<Long>(), skip.templateIds)
                assertEquals(listOf(5L), skip.sounds)
            },
        ),
        15 to Seed(
            sql = listOf(
                "INSERT INTO feeds (id, url, title, subscribedAt, consecutiveFailures, subscribed) VALUES (1, 'https://f.example.com/rss', 'Show', 1, 0, 1)",
                "INSERT INTO sound_templates (id, feedId, category, name, pcm, lengthMs, createdAt, sourceEpisodeId, sourceStartMs, rule, " +
                    "ruleEndTemplateId, ruleMinutes, threshold, corrections, buttonOnlySince) " +
                    "VALUES (5, 1, 'PaidAd', 'A', zeroblob(32000), 1000, 70, NULL, NULL, 'StartAndEnd', NULL, NULL, 0.6, 0, NULL), " +
                    "(6, 1, 'PaidAd', 'B', zeroblob(32000), 1000, 71, NULL, NULL, 'StartAndEnd', NULL, NULL, 0.6, 0, NULL)",
                "INSERT INTO ad_skips (id, episodeId, at, startMs, endMs, category, source, skippedBy, undoneAt, templateId, correctedAt, templateIds) " +
                    "VALUES (1, 10, 5, 30000, 200000, 'PaidAd', 'Chapter', 'Auto', NULL, 5, NULL, '5,6'), " +
                    "(2, 10, 6, 400000, 500000, 'PaidAd', 'SoundTemplate', 'Auto', NULL, 6, NULL, 'x,,-1,6')",
            ),
            check = { repos ->
                val (damaged, both) = repos.logs.adSkips(10).first()
                assertEquals(listOf(5L, 6L), both.sounds)
                assertEquals("a damaged list keeps what it can", listOf(6L), damaged.sounds)
                repos.soundTemplates.correctSkip(both.id)
                assertEquals(listOf(1, 1), repos.soundTemplates.forShow(1).first().map { it.corrections })
            },
        ),
    )
}

/** Reads the exported Room schemas (on the test classpath, see core/data/build.gradle.kts). */
internal object SchemaFiles {
    private fun path(version: Int) = "/${PodDatabase::class.java.name}/$version.json"

    fun json(version: Int): JsonObject? =
        SchemaFiles::class.java.getResourceAsStream(path(version))?.use { Json.parseToJsonElement(it.readBytes().decodeToString()).jsonObject }

    fun identityHash(version: Int): String = json(version)!!["database"]!!.jsonObject["identityHash"]!!.jsonPrimitive.content

    /** Builds the database exactly as that version of the app would have created it. */
    fun create(file: File, version: Int) {
        val database = json(version)!!["database"]!!.jsonObject
        assertEquals(version, database["version"]!!.jsonPrimitive.int)
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.CREATE_IF_NECESSARY).use { raw ->
            for (entity in database["entities"]!!.jsonArray.map { it.jsonObject }) {
                val table = entity["tableName"]!!.jsonPrimitive.content
                raw.execSQL(entity["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                for (index in (entity["indices"] as? JsonArray).orEmpty().map { it.jsonObject }) {
                    raw.execSQL(
                        index["createSql"]!!.jsonPrimitive.content
                            .replace("\${TABLE_NAME}", table)
                            .replace("\${INDEX_NAME}", (index["name"] as JsonPrimitive).content),
                    )
                }
            }
            for (query in database["setupQueries"]!!.jsonArray) raw.execSQL(query.jsonPrimitive.content)
            raw.version = version
        }
    }
}
