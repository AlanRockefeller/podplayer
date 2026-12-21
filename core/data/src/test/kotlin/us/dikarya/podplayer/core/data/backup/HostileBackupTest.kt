/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.data.backup

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.random.Random
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import us.dikarya.podplayer.core.data.db.PodDatabase
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import us.dikarya.podplayer.core.data.DataLayer
import us.dikarya.podplayer.core.data.FEED_URL
import us.dikarya.podplayer.core.data.TestClock
import us.dikarya.podplayer.core.data.TestLayers
import us.dikarya.podplayer.core.data.episode
import us.dikarya.podplayer.core.data.parsedFeed
import us.dikarya.podplayer.core.data.repo.SubscribeResult

/**
 * A backup is whatever file the owner picks, so a restore treats it as hostile input (CLAUDE.md): every
 * malformed, oversized or tampered archive is refused with a typed reason and the library stays as it was.
 */
@RunWith(AndroidJUnit4::class)
class HostileBackupTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val clock = TestClock()
    private val layers by lazy { TestLayers(tmp.root, clock) }
    private lateinit var layer: DataLayer
    private lateinit var good: Map<String, ByteArray>

    @Before
    fun setUp() = runBlocking {
        layer = layers.open()
        val repos = layer.awaitRepositories()!!
        val id = (repos.feeds.subscribe(FEED_URL, false) as SubscribeResult.Subscribed).feedId
        repos.feeds.applyRefresh(id, parsedFeed((1..3).map { episode(it) }))
        val out = ByteArrayOutputStream()
        assertEquals(null, layer.backups.exportTo(out))
        good = unzip(out.toByteArray())
        assertEquals(setOf(BackupArchive.MANIFEST, BackupArchive.DATABASE, BackupArchive.SETTINGS), good.keys)
    }

    @After
    fun tearDown() = runBlocking {
        try {
            layer.close()
        } finally {
            // DataLayer.close() only flushes the log the test made; stop its writer thread too (CodeRabbit, PR 3).
            layers.log.close()
        }
    }

    private fun unzip(bytes: ByteArray): Map<String, ByteArray> {
        val map = LinkedHashMap<String, ByteArray>()
        ZipInputStream(bytes.inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                map[entry.name] = zip.readBytes()
            }
        }
        return map
    }

    private fun zip(entries: List<Pair<String, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, data) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(data)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun with(name: String, data: ByteArray) = zip(good.toMutableMap().apply { put(name, data) }.toList())

    private fun without(name: String) = zip(good.filterKeys { it != name }.toList())

    /** The good database with [sql] run on it. */
    private fun tamperedDatabase(vararg sql: String): ByteArray {
        val file = File(tmp.root, "tamper-${Random.nextInt()}.db").apply { writeBytes(good.getValue(BackupArchive.DATABASE)) }
        val db = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS)
        sql.forEach { db.execSQL(it) }
        db.close()
        return file.readBytes()
    }

    private fun manifest(edit: (String) -> String) = edit(good.getValue(BackupArchive.MANIFEST).decodeToString()).toByteArray()

    private fun stage(bytes: ByteArray): StageResult = runBlocking { layer.restore { bytes.inputStream() } }

    private fun refused(problem: RestoreProblem, bytes: ByteArray) {
        assertEquals(StageResult.Refused(problem), stage(bytes))
        assertFalse("nothing may be staged", layers.files.pendingRestoreMarker.exists())
    }

    /**
     * CodeRabbit review, PR #12: a cancellation while exporting was logged and returned as a failed write, so the
     * cancelled coroutine carried on as if the export had simply failed.
     */
    @Test
    fun aCancelledExportIsCancelledNotAFailedWrite() = runBlocking {
        val out = object : java.io.OutputStream() {
            override fun write(b: Int) = throw kotlinx.coroutines.CancellationException("the export was cancelled")
        }
        val result = runCatching { layer.backups.exportTo(out) }
        assertTrue("got ${result.getOrNull()}", result.exceptionOrNull() is kotlinx.coroutines.CancellationException)
    }

    @Test
    fun theGoodArchiveIsAccepted() {
        assertTrue(stage(zip(good.toList())) is StageResult.Staged)
    }

    @Test
    fun aProviderThatThrowsSomethingOtherThanIOExceptionIsARefusalNotACrash() {
        // Found while fixing the CodeRabbit review (PR 1): only IOException was caught, so anything else escaped
        // into the restore dialog's coroutine on the app scope, which has no handler.
        val result = runBlocking { layer.restore { throw IllegalStateException("provider went away") } }
        assertEquals(StageResult.Refused(RestoreProblem.Unreadable), result)
        assertFalse("nothing may be staged", layers.files.pendingRestoreMarker.exists())
    }

    @Test
    fun notAZipAtAll() {
        refused(RestoreProblem.NotABackup, Random(1).nextBytes(10_000))
        refused(RestoreProblem.NotABackup, ByteArray(0))
        refused(RestoreProblem.NotABackup, "PK".toByteArray() + Random(2).nextBytes(500))
    }

    @Test
    fun missingParts() {
        refused(RestoreProblem.NotABackup, without(BackupArchive.MANIFEST))
        refused(RestoreProblem.NotABackup, without(BackupArchive.DATABASE))
        refused(RestoreProblem.NotABackup, without(BackupArchive.SETTINGS))
    }

    @Test
    fun brokenManifestOrSettings() {
        refused(RestoreProblem.NotABackup, with(BackupArchive.MANIFEST, "{oops".toByteArray()))
        refused(RestoreProblem.NotABackup, with(BackupArchive.MANIFEST, "[]".toByteArray()))
        refused(RestoreProblem.NotABackup, with(BackupArchive.SETTINGS, "not settings".toByteArray()))
    }

    @Test
    fun newerThanThisApp() {
        refused(RestoreProblem.NewerThanApp, with(BackupArchive.MANIFEST, manifest { it.replace("\"format\":1", "\"format\":2") }))
        refused(RestoreProblem.NewerThanApp, with(BackupArchive.MANIFEST, manifest {
            val current = "\"schemaVersion\":${PodDatabase.VERSION}"
            assertTrue("the manifest names the current schema", current in it)
            it.replace(current, "\"schemaVersion\":99")
        }))
        refused(RestoreProblem.NewerThanApp, with(BackupArchive.DATABASE, tamperedDatabase("PRAGMA user_version = 99")))
    }

    @Test
    fun manifestAndDatabaseDisagree() {
        refused(RestoreProblem.UnexpectedContent, with(BackupArchive.DATABASE, tamperedDatabase("PRAGMA user_version = 0")))
    }

    @Test
    fun duplicateAndExcessEntries() {
        // ZipOutputStream refuses duplicate names, so write a look-alike and patch the name in place.
        val decoy = zip(good.toList() + ("manifesX.json" to good.getValue(BackupArchive.MANIFEST)))
        val patched = String(decoy, Charsets.ISO_8859_1).replace("manifesX.json", "manifest.json").toByteArray(Charsets.ISO_8859_1)
        refused(RestoreProblem.NotABackup, patched)
        refused(RestoreProblem.NotABackup, zip(good.toList() + (1..40).map { "extra-$it.txt" to ByteArray(1) }))
    }

    @Test
    fun pathTraversalNamesAreNeverWrittenAnywhere() {
        // CodeRabbit review (PR 3): searching only inside tmp.root couldn't see a write that escaped it. The entries
        // now point, relative to the restore folder, at exact places in a test-owned folder outside it.
        val restoreDir = layers.files.restoreDir.apply { mkdirs() }
        val outside = tmp.newFolder("outside")
        val escaped = File(outside, "evil-${Random.nextInt(0, Int.MAX_VALUE)}.txt")
        val relative = restoreDir.toPath().relativize(escaped.toPath()).toString()
        assertTrue("the entry climbs out of the restore folder", relative.startsWith(".."))
        val absolute = File(outside, "evil-absolute.txt")
        val evil = zip(good.toList() + (relative to "pwned".toByteArray()) + (absolute.path to "x".toByteArray()))
        assertTrue(stage(evil) is StageResult.Staged)
        assertFalse(escaped.exists())
        assertFalse(absolute.exists())
        assertTrue(outside.list()!!.isEmpty())
        assertFalse(tmp.root.walkTopDown().any { it.name.startsWith("evil") })
    }

    @Test
    fun decompressionBombIsStoppedAtTheLimit() = runBlocking {
        layer.close()
        val small = layers.open(BackupLimits(maxDatabaseBytes = 1L shl 20, maxOtherBytes = 64 * 1024))
        layer = small
        small.awaitRepositories()
        // 64 MiB of zeros compresses to about 64 KiB.
        val bomb = ByteArrayOutputStream()
        ZipOutputStream(bomb).use { zip ->
            zip.putNextEntry(ZipEntry(BackupArchive.DATABASE))
            val zeros = ByteArray(1 shl 20)
            repeat(64) { zip.write(zeros) }
            zip.closeEntry()
        }
        refused(RestoreProblem.TooLarge, bomb.toByteArray())
        refused(RestoreProblem.TooLarge, with(BackupArchive.SETTINGS, ByteArray(200 * 1024) { ' '.code.toByte() }))
    }

    @Test
    fun damagedDatabase() {
        refused(RestoreProblem.Damaged, with(BackupArchive.DATABASE, Random(3).nextBytes(64 * 1024)))
        val truncated = good.getValue(BackupArchive.DATABASE).let { it.copyOf(it.size / 2) }
        refused(RestoreProblem.Damaged, with(BackupArchive.DATABASE, truncated))
    }

    @Test
    fun tamperedSchemaIsRefused() {
        refused(
            RestoreProblem.UnexpectedContent,
            with(BackupArchive.DATABASE, tamperedDatabase("CREATE TRIGGER t AFTER INSERT ON episodes BEGIN DELETE FROM feeds; END")),
        )
        refused(RestoreProblem.UnexpectedContent, with(BackupArchive.DATABASE, tamperedDatabase("CREATE VIEW v AS SELECT * FROM feeds")))
        refused(RestoreProblem.UnexpectedContent, with(BackupArchive.DATABASE, tamperedDatabase("CREATE TABLE extra (x)")))
        refused(RestoreProblem.UnexpectedContent, with(BackupArchive.DATABASE, tamperedDatabase("ALTER TABLE feeds DROP COLUMN author")))
        refused(RestoreProblem.UnexpectedContent, with(BackupArchive.DATABASE, tamperedDatabase("DROP INDEX index_episodes_feedId_guid")))
    }

    @Test
    fun valuesThatWouldCrashTheAppAreRefused() {
        refused(
            RestoreProblem.UnexpectedContent,
            with(
                BackupArchive.DATABASE,
                tamperedDatabase("INSERT INTO media_files (episodeId, state, bytesDownloaded, updatedAt) VALUES (1, 'Exploded', 0, 0)"),
            ),
        )
        refused(
            RestoreProblem.UnexpectedContent,
            with(BackupArchive.DATABASE, tamperedDatabase("INSERT INTO episode_actions (kind, at, deviceId, synced) VALUES ('Teleport', 0, 'x', 0)")),
        )
        // M2-S1: chapter sources and problems are enums too.
        refused(
            RestoreProblem.UnexpectedContent,
            with(
                BackupArchive.DATABASE,
                tamperedDatabase("INSERT INTO chapters (episodeId, source, idx, startMs, toc) SELECT id, 'Radio', 0, 0, 1 FROM episodes LIMIT 1"),
            ),
        )
        refused(
            RestoreProblem.UnexpectedContent,
            with(
                BackupArchive.DATABASE,
                tamperedDatabase(
                    "INSERT INTO chapter_sources (episodeId, source, attemptAt, problem, chosen) SELECT id, 'Feed', 0, 'Exploded', 0 FROM episodes LIMIT 1",
                ),
            ),
        )
        // M2-S2: an unknown decode problem would fail every read of the loudness table.
        refused(
            RestoreProblem.UnexpectedContent,
            with(
                BackupArchive.DATABASE,
                tamperedDatabase(
                    "INSERT OR IGNORE INTO media_files (episodeId, relativePath, state, bytesDownloaded, updatedAt) SELECT id, NULL, 'Complete', 0, 0 FROM episodes LIMIT 1",
                    "INSERT INTO loudness (episodeId, completedAt, channels, sampleRate, durationMs, decodeMs, peakHeapBytes, problem, measuredAt) " +
                        "SELECT episodeId, 0, 2, 44100, 0, 0, 0, 'Melted', 0 FROM media_files LIMIT 1",
                ),
            ),
        )
        // M2-S5: a show's ad-skip mode and the skip log's enums.
        refused(
            RestoreProblem.UnexpectedContent,
            with(BackupArchive.DATABASE, tamperedDatabase("INSERT OR REPLACE INTO feed_settings (feedId, adSkipMode) SELECT id, 'Always' FROM feeds LIMIT 1")),
        )
        refused(
            RestoreProblem.UnexpectedContent,
            with(
                BackupArchive.DATABASE,
                tamperedDatabase("INSERT INTO ad_skips (episodeId, at, startMs, endMs, category, source, skippedBy) VALUES (1, 0, 0, 20000, 'Weather', 'Chapter', 'Auto')"),
            ),
        )
        refused(
            RestoreProblem.UnexpectedContent,
            with(
                BackupArchive.DATABASE,
                tamperedDatabase("INSERT INTO ad_skips (episodeId, at, startMs, endMs, category, source, skippedBy) VALUES (1, 0, 0, 20000, 'PaidAd', 'Psychic', 'Auto')"),
            ),
        )
        refused(
            RestoreProblem.UnexpectedContent,
            with(
                BackupArchive.DATABASE,
                tamperedDatabase("INSERT INTO ad_skips (episodeId, at, startMs, endMs, category, source, skippedBy) VALUES (1, 0, 0, 20000, 'PaidAd', 'Chapter', 'Telepathy')"),
            ),
        )
        // M2-S6: a sound's category and a scan's problem.
        refused(
            RestoreProblem.UnexpectedContent,
            with(
                BackupArchive.DATABASE,
                tamperedDatabase("INSERT INTO sound_templates (feedId, category, name, pcm, lengthMs, createdAt) SELECT id, 'Jingle', NULL, zeroblob(32000), 1000, 0 FROM feeds LIMIT 1"),
            ),
        )
        // CodeRabbit review (PR 36): over a finished download and a sound that exist, so the unknown problem is the only
        // thing wrong; without those rows the foreign-key check refused it whatever the problem said.
        refused(RestoreProblem.UnexpectedContent, with(BackupArchive.DATABASE, soundScanDatabase("'Gremlins'")))
        // M2-S7: a sound's break rule.
        refused(RestoreProblem.UnexpectedContent, with(BackupArchive.DATABASE, soundRuleDatabase("'Sometimes'")))
        // Codex review (PR 3): an unknown position-log cause passed, and reading the log back then failed.
        refused(
            RestoreProblem.UnexpectedContent,
            with(
                BackupArchive.DATABASE,
                tamperedDatabase("INSERT INTO position_log (episodeId, at, fromMs, toMs, cause, streaming) VALUES (1, 0, 0, 1000, 'Teleport', 0)"),
            ),
        )
    }

    /** The good database plus a finished download, a sound of its show and a scan of the one for the other with [problem] (SQL). */
    private fun soundScanDatabase(problem: String): ByteArray = tamperedDatabase(
        "INSERT OR IGNORE INTO media_files (episodeId, relativePath, state, bytesDownloaded, updatedAt, completedAt) SELECT id, NULL, 'Complete', 0, 0, 5 FROM episodes LIMIT 1",
        "INSERT INTO sound_templates (feedId, category, name, pcm, lengthMs, createdAt) SELECT id, 'PaidAd', NULL, zeroblob(32000), 1000, 0 FROM feeds LIMIT 1",
        "INSERT INTO sound_scans (episodeId, templateId, completedAt, scannedAt, audioMs, cpuMs, matches, problem) " +
            "SELECT m.episodeId, t.id, 5, 0, 0, 0, 0, $problem FROM media_files m, sound_templates t LIMIT 1",
    )

    /** The good database plus a sound with break rule [rule] (SQL) and a raised threshold. */
    private fun soundRuleDatabase(rule: String): ByteArray = tamperedDatabase(
        "INSERT INTO sound_templates (feedId, category, name, pcm, lengthMs, createdAt, rule, threshold, corrections) " +
            "SELECT id, 'PaidAd', NULL, zeroblob(32000), 1000, 0, $rule, 0.75, 3 FROM feeds LIMIT 1",
    )

    @Test
    fun aSoundWithARuleThisVersionKnowsIsAccepted() {
        // The other half of the 'Sometimes' case above.
        val result = stage(with(BackupArchive.DATABASE, soundRuleDatabase("'StartAndEnd'")))
        assertTrue("$result", result is StageResult.Staged)
    }

    @Test
    fun aSoundScanOverRowsThatExistIsAcceptedWithAProblemThisVersionKnows() {
        // The other half of the 'Gremlins' case above: the same rows with a problem this version knows restore, so the
        // unknown name is the only thing that refuses them. (One restore per test: a staged one waits for a restart.)
        val result = stage(with(BackupArchive.DATABASE, soundScanDatabase("'NoDecoder'")))
        assertTrue("$result", result is StageResult.Staged)
    }

    @Test
    fun aRefusedRestoreLeavesTheLibraryAlone() = runBlocking {
        refused(RestoreProblem.Damaged, with(BackupArchive.DATABASE, Random(4).nextBytes(10_000)))
        layer.close()
        layer = layers.open()
        assertEquals(1, layer.awaitRepositories()!!.feeds.feeds().first().size)
    }

    @Test
    fun valuesThatCantBeReadBackAreRefused() {
        // Audit BAK-4: these passed validation, then crashed every screen that read them, with no Damaged dialog.
        // A row bigger than Android's 2 MiB CursorWindow (SQLiteBlobTooBigException on SELECT *) that the restore
        // can't cut down: a feed's address is never cut (it is unique), and only feed and episode rows are repaired.
        // A feed description or episode notes that big are cut down instead (DATA-1, OversizedRowRestoreTest).
        refused(
            RestoreProblem.UnexpectedContent,
            with(BackupArchive.DATABASE, tamperedDatabase("UPDATE feeds SET url = hex(zeroblob(1500000))")),
        )
        refused(
            RestoreProblem.UnexpectedContent,
            with(
                BackupArchive.DATABASE,
                tamperedDatabase("INSERT INTO refresh_log (feedId, at, outcome, message, newEpisodes, updatedEpisodes) " +
                    "VALUES (1, 0, 'Failed', hex(zeroblob(1500000)), 0, 0)"),
            ),
        )
        // A BLOB where the app reads text ("Unable to convert BLOB to string").
        refused(RestoreProblem.UnexpectedContent, with(BackupArchive.DATABASE, tamperedDatabase("UPDATE feeds SET title = x'00ff'")))
    }

    @Test
    fun schemaDifferencesTheColumnListDoesntShowAreRefused() {
        // Audit BAK-4: pragma_table_info leaves out generated columns, and the partial flag of an index was ignored.
        refused(
            RestoreProblem.UnexpectedContent,
            with(BackupArchive.DATABASE, tamperedDatabase("ALTER TABLE feeds ADD COLUMN shout TEXT GENERATED ALWAYS AS (upper(title)) VIRTUAL")),
        )
        refused(
            RestoreProblem.UnexpectedContent,
            with(
                BackupArchive.DATABASE,
                tamperedDatabase(
                    "DROP INDEX index_episodes_feedId_guid",
                    "CREATE INDEX index_episodes_feedId_guid ON episodes (feedId, guid) WHERE guid IS NOT NULL",
                ),
            ),
        )
    }

    @Test
    fun checkingABackupThatRunsOutOfTimeIsRefused() = runBlocking {
        // Audit BAK-5: only reading the archive had a deadline; the integrity check, migration and value checks then
        // ran without one while holding the backup lock.
        layer.close()
        layer = layers.open(BackupLimits(maxValidateMs = 0))
        refused(RestoreProblem.TooLarge, zip(good.toList()))
    }

    /** The good database rebuilt as UTF-16, which Podplayer never writes (Android creates UTF-8 databases). */
    private fun utf16Database(): ByteArray {
        val source = File(tmp.root, "utf8-${Random.nextInt()}.db").apply { writeBytes(good.getValue(BackupArchive.DATABASE)) }
        val target = File(tmp.root, "utf16-${Random.nextInt()}.db")
        val flags = SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS
        val from = SQLiteDatabase.openDatabase(source.path, null, flags)
        val to = SQLiteDatabase.openDatabase(target.path, null, flags or SQLiteDatabase.CREATE_IF_NECESSARY)
        try {
            to.execSQL("PRAGMA encoding = 'UTF-16le'")
            val objects = from.rawQuery(
                "SELECT type, name, sql FROM sqlite_master WHERE sql IS NOT NULL AND name NOT LIKE 'sqlite\\_%' ESCAPE '\\' " +
                    "ORDER BY CASE type WHEN 'table' THEN 0 ELSE 1 END",
                null,
            ).use { c -> buildList { while (c.moveToNext()) add(Triple(c.getString(0), c.getString(1), c.getString(2))) } }
            for ((type, name, sql) in objects) {
                to.execSQL(sql)
                if (type != "table") continue
                from.rawQuery("SELECT * FROM \"$name\"", null).use { c ->
                    while (c.moveToNext()) {
                        val values = ContentValues()
                        for (i in 0 until c.columnCount) {
                            when (c.getType(i)) {
                                Cursor.FIELD_TYPE_NULL -> values.putNull(c.getColumnName(i))
                                Cursor.FIELD_TYPE_INTEGER -> values.put(c.getColumnName(i), c.getLong(i))
                                Cursor.FIELD_TYPE_FLOAT -> values.put(c.getColumnName(i), c.getDouble(i))
                                Cursor.FIELD_TYPE_BLOB -> values.put(c.getColumnName(i), c.getBlob(i))
                                else -> values.put(c.getColumnName(i), c.getString(i))
                            }
                        }
                        to.insertOrThrow("\"$name\"", null, values)
                    }
                }
            }
            to.version = from.version
            assertEquals("UTF-16le", to.rawQuery("PRAGMA encoding", null).use { it.moveToFirst(); it.getString(0) })
        } finally {
            from.close()
            to.close()
        }
        return target.readBytes()
    }

    @Test
    fun aDatabaseNotInUtf8IsRefusedRatherThanMismeasured() {
        // CodeRabbit review (PR #28): the row-size check measures CAST(text AS BLOB), which is UTF-8 bytes only in a
        // UTF-8 database. In a UTF-16 one a readable 1,100,000-character ASCII description measured 2,200,000 bytes.
        // Podplayer only ever writes UTF-8 databases, so any other encoding isn't one of its backups.
        refused(RestoreProblem.UnexpectedContent, with(BackupArchive.DATABASE, utf16Database()))
    }

    @Test
    fun aLongAsciiDescriptionInAUtf8BackupIsMeasuredInUtf8() {
        val description = tamperedDatabase("UPDATE feeds SET description = substr(hex(zeroblob(550000)), 1, 1100000)")
        assertTrue(stage(with(BackupArchive.DATABASE, description)) is StageResult.Staged)
    }
}
