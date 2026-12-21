/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.data.db

import android.database.sqlite.SQLiteDatabaseCorruptException
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import us.dikarya.podplayer.core.data.DataFiles
import us.dikarya.podplayer.core.data.backup.Health
import us.dikarya.podplayer.core.data.backup.IntegrityCheck
import us.dikarya.podplayer.core.data.backup.RawDatabase

/** What the start-up check decided about the database file. */
sealed interface Prepared {
    /** No database yet (or an empty file): Room creates one. */
    data object Fresh : Prepared

    data object Current : Prepared

    /** Older than this app; backed up, Room migrates it next. */
    data class Migrate(val from: Int) : Prepared

    data class Damaged(val reason: String) : Prepared

    data class NewerThanApp(val version: Int) : Prepared

    /** Older than this app, and the backup before migrating failed, so it is not migrated. */
    data object BackupFailed : Prepared
}

/** The start-up sequence before Room opens the database (SPEC §7). */
internal object DatabaseOpener {
    /**
     * Checks [file] with a separate connection that never deletes it: integrity, then version. A database older
     * than [targetVersion] is only let through after [backupBeforeMigration] succeeded.
     */
    suspend fun prepare(file: File, targetVersion: Int, backupBeforeMigration: suspend (fromVersion: Int) -> Boolean): Prepared =
        when (val health = IntegrityCheck.check(file)) {
            Health.Missing -> Prepared.Fresh
            is Health.Damaged -> Prepared.Damaged(health.reason)
            is Health.Healthy -> when {
                health.userVersion == 0 -> Prepared.Fresh
                health.userVersion > targetVersion -> Prepared.NewerThanApp(health.userVersion)
                health.userVersion < targetVersion ->
                    if (backupBeforeMigration(health.userVersion)) Prepared.Migrate(health.userVersion) else Prepared.BackupFailed
                else -> Prepared.Current
            }
        }

    private val SIDECARS = listOf("-wal", "-shm", "-journal")

    private const val MOVING = ".moving"

    /**
     * Moves a database and its side files into [dir] under [name], keeping the newest [keep] such copies.
     *
     * A marker (`name.moving`) is written first and removed once the database itself has moved, side files move
     * before the database, and a failed database move puts them back. So an interruption at any point leaves either
     * the whole family in place or the whole family moved; [undoInterruptedMove] (run here first, and at every
     * start) puts back the side files of a move the marker shows unfinished. Only those are ever moved back:
     * side files left by pruning or anything else carry no marker. Side files whose database is gone are moved
     * out of the way too, so a new database is never put next to another one's write-ahead log.
     */
    fun keepAside(database: File, dir: File, name: String, keep: Int = 3) {
        undoInterruptedMove(database, dir)
        val strays = SIDECARS.map { File(database.path + it) }.filter { it.exists() }
        if (!database.exists() && strays.isEmpty()) return
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("can't create ${dir.name}")
        if (!database.exists()) {
            for (stray in strays) move(stray, File(dir, "$name.orphan${stray.name.removePrefix(database.name)}"))
            return
        }
        val marker = File(dir, name + MOVING)
        if (!marker.exists() && !marker.createNewFile()) throw IOException("can't mark the move")
        try {
            for (suffix in SIDECARS) {
                val from = File(database.path + suffix)
                if (from.exists()) move(from, File(dir, name + suffix))
            }
            move(database, File(dir, name))
        } catch (e: IOException) {
            // Never leave the database here without its log: put back what already moved.
            runCatching { undoInterruptedMove(database, dir) }
            throw e
        }
        marker.delete()
        // Each kind ("replaced-", "damaged-") is pruned on its own: restores must never push out the damaged library
        // Start fresh kept, which may hold data newer than any backup (audit BAK-9).
        val kind = name.substringBefore('-', missingDelimiterValue = "").let { if (it.isEmpty()) "" else "$it-" }
        dir.listFiles { f -> f.name.endsWith(".db") && f.name.startsWith(kind) }
            ?.sortedByDescending { it.lastModified() }
            ?.drop(keep)
            // Side files first, so an interrupted prune never leaves a database without its log.
            ?.forEach { old -> (SIDECARS + "").forEach { File(old.path + it).delete() } }
    }

    /**
     * Puts back the side files of a [keepAside] into [dir] that stopped before [database] itself moved, so the
     * database is checked and opened with its write-ahead log. Run at start before anything looks at [database].
     */
    fun undoInterruptedMove(database: File, dir: File) {
        val markers = dir.listFiles { f -> f.name.endsWith(MOVING) }.orEmpty()
        for (marker in markers) {
            val name = marker.name.removeSuffix(MOVING)
            // The database still here means it never moved (it moves last, and the marker goes right after).
            if (database.exists()) {
                for (suffix in SIDECARS) {
                    val moved = File(dir, name + suffix)
                    val home = File(database.path + suffix)
                    if (moved.exists() && !home.exists()) move(moved, home)
                }
            }
            marker.delete()
        }
    }

    /** True when a side file (write-ahead log, shared memory, journal) sits next to where [database] would be. */
    fun hasSidecars(database: File): Boolean = SIDECARS.any { File(database.path + it).exists() }

    private fun move(from: File, to: File) {
        Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }
}

/**
 * A restore staged by BackupManager, applied at the very start of the next launch, before anything opens the
 * database. The marker file is written last when staging and removed last here, so an interruption at any
 * point either leaves the old library or finishes the restore on the following start.
 */
internal object PendingRestore {
    class Applied(val settingsJson: String?)

    /** What start-up makes of a staged database before it moves the library aside. */
    private sealed interface Verdict {
        data object Usable : Verdict

        /** It can never become a library (empty, not a database, damaged, no schema): the restore is dropped. */
        data class Rejected(val reason: String) : Verdict

        /** It couldn't be checked now (no access, I/O error, locked): everything is kept for the next start. */
        data class Unavailable(val reason: String) : Verdict
    }

    /**
     * Applies a staged restore, or returns null when there is none. [onDropped] is told when a staged database
     * isn't a usable library and was dropped, leaving the current library in place. Throws, keeping the staged
     * restore for the next start, when it can't be checked or applied now. [delete] is for tests.
     */
    fun apply(files: DataFiles, now: Long, onDropped: (String) -> Unit = {}, delete: (File) -> Unit = { it.delete() }): Applied? {
        if (!files.pendingRestoreMarker.exists()) {
            // Leftovers of a staging that never finished.
            files.restoreDir.listFiles()?.forEach { it.delete() }
            return null
        }
        val staged = files.stagedDatabase
        if (staged.exists()) {
            // Staging validated this file completely, so a bad one means it didn't reach the disk whole, e.g. a power
            // loss kept the marker's rename but not the data (audit BAK-2). A 0-byte file would otherwise open as a
            // fresh, empty library in place of the owner's. Only a file that is definitely no library is dropped; one
            // that merely can't be checked now is kept (CodeRabbit review, PR #28).
            when (val verdict = inspect(staged)) {
                Verdict.Usable -> Unit
                is Verdict.Rejected -> {
                    onDropped(verdict.reason)
                    discard(files, delete)
                    return null
                }
                is Verdict.Unavailable -> throw IOException("the staged restore can't be checked now: ${verdict.reason}")
            }
            val db = files.databaseFile
            db.parentFile?.mkdirs()
            // The library being replaced is kept (a safety backup was also written when staging).
            DatabaseOpener.keepAside(db, files.damagedDir, "replaced-$now.db")
            // SQLite would read another database's write-ahead log as this one's.
            if (db.exists() || DatabaseOpener.hasSidecars(db)) throw IOException("the replaced library wasn't fully moved aside")
            try {
                Files.move(staged.toPath(), db.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } catch (_: IOException) {
                staged.copyTo(db, overwrite = true)
                staged.delete()
            }
        }
        return Applied(files.stagedSettings.takeIf { it.isFile }?.readText()?.take(1024 * 1024))
    }

    private fun inspect(staged: File): Verdict {
        if (staged.length() == 0L) return Verdict.Rejected("the staged file is empty")
        return try {
            RawDatabase.use(staged, wal = false) { db ->
                val result = db.rawQuery("PRAGMA integrity_check(20)", null).use { c ->
                    buildList { while (c.moveToNext()) add(c.getString(0) ?: "") }
                }
                when {
                    result != listOf("ok") -> Verdict.Rejected(result.joinToString("; ").take(500))
                    db.version < 1 -> Verdict.Rejected("no library in the staged file")
                    else -> Verdict.Usable
                }
            }
        } catch (e: SQLiteDatabaseCorruptException) {
            // Also "file is not a database". The message names no URLs.
            Verdict.Rejected("${e.javaClass.simpleName}: ${e.message?.take(200)}")
        } catch (e: RuntimeException) {
            Verdict.Unavailable("${e.javaClass.simpleName}: ${e.message?.take(200)}")
        }
    }

    /**
     * Drops a rejected restore. The marker goes first: without it an interrupted discard leaves only leftovers, which
     * the next start clears, never "marker but no staged database", which reads as a restore already installed.
     */
    private fun discard(files: DataFiles, delete: (File) -> Unit) {
        delete(files.pendingRestoreMarker)
        if (files.pendingRestoreMarker.exists()) throw IOException("can't drop the staged restore")
        files.restoreDir.listFiles()?.forEach(delete)
    }

    fun finish(files: DataFiles) {
        files.stagedSettings.delete()
        files.pendingRestoreMarker.delete()
    }
}
