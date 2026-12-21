/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.data.backup

import android.database.sqlite.SQLiteDatabase
import android.os.CancellationSignal
import android.os.OperationCanceledException
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import us.dikarya.podplayer.core.data.DataLayer
import us.dikarya.podplayer.core.data.FEED_URL
import us.dikarya.podplayer.core.data.TestClock
import us.dikarya.podplayer.core.data.TestLayers
import us.dikarya.podplayer.core.data.db.MigrationSeeds
import us.dikarya.podplayer.core.data.db.PodDatabase
import us.dikarya.podplayer.core.data.db.RowLimits
import us.dikarya.podplayer.core.data.db.SchemaFiles
import us.dikarya.podplayer.core.data.episode
import us.dikarya.podplayer.core.data.parsedFeed
import us.dikarya.podplayer.core.data.repo.Repositories
import us.dikarya.podplayer.core.data.repo.SubscribeResult

/**
 * DATA-1 with BAK-4: a backup taken while a hostile feed had stored a row too big for Android's 2 MiB CursorWindow
 * is exactly the backup an owner hit by DATA-1 restores. It is cut down to size like the library itself, not
 * refused. Robolectric's NATIVE SQLite mode runs the real CursorWindow code, as a phone does.
 */
@RunWith(AndroidJUnit4::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class OversizedRowRestoreTest {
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
    }

    @After
    fun tearDown() = runBlocking {
        try {
            layer.close()
        } finally {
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

    private fun zip(entries: Map<String, ByteArray>): ByteArray {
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

    private fun sql(file: File, vararg statements: String) {
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS).use { db ->
            statements.forEach { db.execSQL(it) }
        }
    }

    /** Stages [archive], then restarts the app, as the restore dialog does, and returns the restored library. */
    private fun restore(archive: ByteArray): Repositories = runBlocking {
        val staged = layer.restore { archive.inputStream() }
        assertTrue("got $staged", staged is StageResult.Staged)
        layer.close()
        layer = layers.open()
        val repos = withTimeout(30_000) { layer.awaitRepositories() }
        assertNotNull("the restored library opened: ${layer.state.value}", repos)
        repos!!
    }

    private fun rowBytes(table: String, columns: List<String>, id: Long): Long = runBlocking {
        val database = layers.files.databaseFile
        SQLiteDatabase.openDatabase(database.path, null, SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS).use { db ->
            db.rawQuery("SELECT ${RowLimits.bytesSql(columns)} FROM $table WHERE id = $id", null).use { it.moveToFirst(); it.getLong(0) }
        }
    }

    @Test
    fun aBackupFromBeforeTheFixWithARowTooBigToReadIsRestoredWithTheRowCutDown() {
        // A v5 library, as the app before DATA-1's fix wrote it, with 4.5 MB of description and 3 MB of notes.
        val old = File(tmp.root, "v5.db")
        SchemaFiles.create(old, 5)
        sql(old, *MigrationSeeds.byVersion.getValue(5).sql.toTypedArray())
        sql(
            old,
            "UPDATE feeds SET description = replace(hex(zeroblob(1500000)), '00', '$WIDE') WHERE id = 1",
            "UPDATE episodes SET notes = replace(hex(zeroblob(1000000)), '00', '$WIDE') WHERE id = 20",
        )
        val manifest = good.getValue(BackupArchive.MANIFEST).decodeToString()
        val current = "\"schemaVersion\":${PodDatabase.VERSION}"
        assertTrue("the manifest names the current schema", current in manifest)
        val archive = zip(
            good + mapOf(
                BackupArchive.MANIFEST to manifest.replace(current, "\"schemaVersion\":5").toByteArray(),
                BackupArchive.DATABASE to old.readBytes(),
            ),
        )

        val repos = restore(archive)
        assertEquals(listOf("Show"), runBlocking { repos.feeds.feeds().first().map { it.title } })
        val feed = runBlocking { repos.feeds.get(1) }!!
        assertTrue(feed.description!!.isNotEmpty() && feed.description!!.all { it == WIDE.single() })
        val episode = runBlocking { repos.episodes.get(20) }!!
        assertTrue(episode.notes!!.isNotEmpty() && episode.notes!!.all { it == WIDE.single() })
        assertEquals(4242L, runBlocking { repos.playback.get(20) }!!.positionMs)
        assertTrue(rowBytes("feeds", RowLimits.FEED_TEXT_COLUMNS, 1) <= RowLimits.MAX_ROW_BYTES)
        assertTrue(rowBytes("episodes", RowLimits.EPISODE_TEXT_COLUMNS, 20) <= RowLimits.MAX_ROW_BYTES)
    }

    @Test
    fun aBackupOfThisVersionWithRowsOverTheLimitIsRestoredWithThemCutDown() {
        // The same version needs no migration, so nothing else cuts these rows: 4.5 MB of description, more than a
        // CursorWindow holds, and 1.5 MB of notes, which a window still holds but which is over the 1 MiB rows are
        // kept under.
        val current = File(tmp.root, "current.db").apply { writeBytes(good.getValue(BackupArchive.DATABASE)) }
        val episodeId = 1L
        sql(
            current,
            "UPDATE feeds SET description = replace(hex(zeroblob(1500000)), '00', '$WIDE')",
            "UPDATE episodes SET notes = replace(hex(zeroblob(750000)), '00', 'x') WHERE id = $episodeId",
        )

        val repos = restore(zip(good + (BackupArchive.DATABASE to current.readBytes())))
        val feed = runBlocking { repos.feeds.feeds().first() }.single()
        assertTrue(runBlocking { repos.feeds.get(feed.id) }!!.description!!.isNotEmpty())
        assertEquals(3, runBlocking { repos.episodes.forFeed(feed.id).first() }.size)
        assertTrue(runBlocking { repos.episodes.get(episodeId) }!!.notes!!.isNotEmpty())
        assertTrue(rowBytes("feeds", RowLimits.FEED_TEXT_COLUMNS, feed.id) <= RowLimits.MAX_ROW_BYTES)
        assertTrue(rowBytes("episodes", RowLimits.EPISODE_TEXT_COLUMNS, episodeId) <= RowLimits.MAX_ROW_BYTES)
    }

    @Test
    fun aRepairStopsWhenTheRestoreCheckRunsOutOfTime() {
        // BAK-5: the restore check's deadline cancels its signal; the repair must stop on it rather than run on while
        // holding the backup lock, and leave the copy as it was.
        val file = File(tmp.root, "late.db").apply { writeBytes(good.getValue(BackupArchive.DATABASE)) }
        sql(file, "UPDATE feeds SET description = replace(hex(zeroblob(1500000)), '00', '$WIDE')")
        val cancel = CancellationSignal().apply { cancel() }
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS).use { db ->
            assertThrows(OperationCanceledException::class.java) { RowLimits.repairInTransaction(db, cancel) }
            val bytes = db.rawQuery("SELECT ${RowLimits.bytesSql(RowLimits.FEED_TEXT_COLUMNS)} FROM feeds", null).use { it.moveToFirst(); it.getLong(0) }
            assertTrue("rolled back, still $bytes bytes", bytes > RowLimits.MAX_ROW_BYTES)
        }
    }

    private companion object {
        /** Three bytes in UTF-8. */
        const val WIDE = "漢"
    }
}
