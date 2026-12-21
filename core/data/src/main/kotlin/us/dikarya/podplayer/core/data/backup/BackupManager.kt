/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.data.backup

import android.content.Context
import android.os.CancellationSignal
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Timer
import kotlin.concurrent.timerTask
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import us.dikarya.podplayer.core.data.DataFiles
import us.dikarya.podplayer.core.data.db.PodDatabase
import us.dikarya.podplayer.core.data.db.PodDatabases
import us.dikarya.podplayer.core.data.db.RowLimits
import us.dikarya.podplayer.core.data.logs.AppLog
import us.dikarya.podplayer.core.data.settings.AppSettings
import us.dikarya.podplayer.core.data.settings.BackupFailure
import us.dikarya.podplayer.core.data.settings.DeviceSettings
import us.dikarya.podplayer.core.data.settings.PreferencesSnapshot

enum class BackupLocation { AppStorage, OwnerFolder }

/** A backup that could be restored. Newest first in [BackupManager.candidates]. */
data class BackupCandidate(
    val name: String,
    /** From the file name, to the second. */
    val createdAt: Long,
    val location: BackupLocation,
    internal val entry: BackupEntry,
)

enum class FolderOutcome { Written, NotChosen, Failed }

enum class BackupProblem { DatabaseNotReady, SnapshotFailed, WriteFailed }

data class BackupReport(
    val name: String?,
    /** The app-private copy was written. */
    val appStorage: Boolean,
    val ownerFolder: FolderOutcome,
    /** Null when at least one copy was written. */
    val problem: BackupProblem?,
)

sealed interface StageResult {
    /** The restore runs at the next start; the app should restart now. [createdAt] is the backup's time. */
    data class Staged(val createdAt: Long) : StageResult

    data class Refused(val problem: RestoreProblem) : StageResult
}

/**
 * Backups (SPEC §7, LESSONS "Storage"): a snapshot of the database plus every user setting, written as one
 * zip to the app's private backup folder (newest [KEEP_LOCAL] kept) and, when the owner chose one, to their
 * Storage Access Framework folder (newest [KEEP_OWNER] kept). Rotation only ever touches files named like
 * ours. Restores are validated completely, then staged for the next start, after a safety backup.
 */
class BackupManager internal constructor(
    private val context: Context,
    private val files: () -> DataFiles,
    /** The open database, waiting while it opens; null if it couldn't be opened. */
    private val database: suspend () -> PodDatabase?,
    private val settings: AppSettings,
    private val device: DeviceSettings,
    private val ownerFolder: (String) -> BackupFolder,
    private val clock: () -> Long,
    private val appVersion: String,
    private val log: AppLog,
    private val limits: BackupLimits,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val mutex = Mutex()

    /**
     * Set once a restore is staged in this process, which then restarts to apply it. Until then nothing may touch the
     * staging: a second restore queued behind the first on [mutex] used to clear it just before the restart, so the
     * confirmed restore was silently dropped (audit UI1-3). In memory, not the marker: a marker left by a restore that
     * failed to apply at start must still be replaceable.
     */
    @Volatile
    private var restartPending = false

    @Volatile
    private var reference: Set<String>? = null

    // Every entry point that needs the open database waits for it *before* taking [mutex]: while an older
    // database opens, the opener needs the mutex for its pre-migration backup ([backupClosedDatabase]), so
    // waiting inside it would deadlock (Codex and CodeRabbit review, PR 3).

    suspend fun backupNow(tag: String? = null): BackupReport = withContext(io) {
        val db = database()
        locked { backupLocked(db, tag) }
    }

    /** The daily automatic backup: runs when the last one is [DUE_AFTER_MS] old (or there is none). */
    suspend fun backupIfDue(): BackupReport? = withContext(io) {
        val db = database()
        locked {
            val last = device.backupStatusNow().lastBackupAt
            if (last != null && clock() - last in 0 until DUE_AFTER_MS) null else backupLocked(db, null)
        }
    }

    /** Manual export to a file the owner picked. Returns null on success. The caller closes [out]. */
    suspend fun exportTo(out: OutputStream): BackupProblem? = withContext(io) {
        val db = database() ?: return@withContext BackupProblem.DatabaseNotReady
        locked {
            val snapshot = tempFile("export")
            try {
                DatabaseSnapshot.take(db.openHelper.writableDatabase, snapshot)
                BackupArchive.write(out, manifest(PodDatabase.VERSION, clock()), snapshot, settings.snapshot())
                out.flush()
                log.i(TAG, "Exported a backup")
                null
            } catch (e: CancellationException) {
                throw e // cancelled, not a failed write (CodeRabbit review, PR #12)
            } catch (e: Exception) {
                log.w(TAG, "Export failed", e)
                BackupProblem.WriteFailed
            } finally {
                snapshot.delete()
            }
        }
    }

    /** Every backup in the app's folder and the owner's, newest first; the app's copy wins a name clash. */
    suspend fun candidates(): List<BackupCandidate> = withContext(io) {
        val local = listCandidates(FileBackupFolder(files().localBackupsDir), BackupLocation.AppStorage)
        val owner = device.backupStatusNow().folderUri?.let { listCandidates(ownerFolder(it), BackupLocation.OwnerFolder) }.orEmpty()
        val localNames = local.map { it.name }.toSet()
        (local + owner.filter { it.name !in localNames })
            .sortedWith(compareByDescending<BackupCandidate> { it.createdAt }.thenByDescending { it.name })
    }

    internal suspend fun stage(candidate: BackupCandidate): StageResult {
        val folder = when (candidate.location) {
            BackupLocation.AppStorage -> FileBackupFolder(files().localBackupsDir)
            BackupLocation.OwnerFolder -> device.backupStatusNow().folderUri?.let(ownerFolder)
                ?: return StageResult.Refused(RestoreProblem.Unreadable)
        }
        return stageWith { incoming -> folder.read(candidate.entry) { BackupArchive.read(it, incoming, limits) } }
    }

    /** Stages a backup file the owner picked (the caller opens it, for example through the content resolver). */
    internal suspend fun stage(open: () -> InputStream): StageResult =
        stageWith { incoming -> open().use { BackupArchive.read(it, incoming, limits) } }

    /**
     * Validates a backup completely and stages it for the next start. Nothing about the current library
     * changes unless the backup is good and a safety backup of the current library was written first.
     */
    private suspend fun stageWith(readInto: (File) -> BackupArchive.ReadResult): StageResult = withContext(io) {
        database() // Waits out Opening here, outside the mutex; looked up again below for the safety backup.
        locked {
            if (restartPending) {
                log.w(TAG, "Restore refused: another restore is already staged and the app is restarting")
                return@locked StageResult.Refused(RestoreProblem.RestartPending)
            }
            val f = files()
            clearStaging(f)
            f.restoreDir.mkdirs()
            val incoming = File(f.restoreDir, "incoming.db")
            try {
                val read = try {
                    readInto(incoming)
                } catch (e: IOException) {
                    log.w(TAG, "Couldn't read the backup", e)
                    BackupArchive.ReadResult.Refused(RestoreProblem.Unreadable)
                } catch (e: SecurityException) {
                    log.w(TAG, "No permission to read the backup", e)
                    BackupArchive.ReadResult.Refused(RestoreProblem.Unreadable)
                }
                val ok = when (read) {
                    is BackupArchive.ReadResult.Refused -> return@locked refuse(f, read.problem)
                    is BackupArchive.ReadResult.Ok -> read
                }
                validate(incoming, ok.manifest, ok.settingsJson)?.let { return@locked refuse(f, it) }
                // Looked up again: Start fresh may have opened a library while the backup was read. This can't wait
                // under the mutex: the state already left Opening above and never returns to it.
                val current = database()
                if (current != null) {
                    val safety = backupLocked(current, "before-restore")
                    if (!safety.appStorage) return@locked refuse(f, RestoreProblem.SafetyBackupFailed)
                }
                Files.move(incoming.toPath(), f.stagedDatabase.toPath(), StandardCopyOption.REPLACE_EXISTING)
                // Everything staged reaches the disk before the marker does: after a power loss the marker's rename
                // could otherwise survive while the staged data didn't (audit BAK-2).
                Durable.sync(f.stagedDatabase)
                Durable.writeText(f.stagedSettings, ok.settingsJson)
                // Written last: only a complete staging counts.
                val marker = File(f.restoreDir, "pending.tmp")
                Durable.writeText(marker, ok.manifest.createdAt.toString())
                Durable.syncFolder(f.restoreDir)
                if (!marker.renameTo(f.pendingRestoreMarker)) throw IOException("can't mark the restore")
                Durable.syncFolder(f.restoreDir)
                restartPending = true
                log.i(TAG, "Restore staged (backup from ${ok.manifest.createdAt}, schema ${ok.manifest.schemaVersion})")
                StageResult.Staged(ok.manifest.createdAt)
            } catch (e: IOException) {
                log.w(TAG, "Staging the restore failed", e)
                refuse(f, RestoreProblem.Unreadable)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A hostile or odd file, or a provider that throws something other than IOException: a refusal,
                // never a crash (the restore dialog runs this on the app scope, which has no handler).
                log.w(TAG, "Staging the restore failed unexpectedly", e)
                refuse(f, RestoreProblem.Unreadable)
            } finally {
                RawDatabase.deleteWithSidecars(incoming)
            }
        }
    }

    /**
     * Backs up a database that nothing has open, before the opener lets Room migrate it (SPEC §7: always back up
     * before a migration). Returns true when at least one copy was written.
     */
    internal suspend fun backupClosedDatabase(dbFile: File, schemaVersion: Int, tag: String): Boolean = withContext(io) {
        locked {
            val copy = tempFile("premigration")
            try {
                RawDatabase.use(dbFile, wal = true) { db -> db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() } }
                dbFile.copyTo(copy, overwrite = true)
                val report = writeEverywhere(copy, schemaVersion, tag)
                report.problem == null
            } catch (e: CancellationException) {
                throw e // cancelled, not a failed backup
            } catch (e: Exception) {
                log.e(TAG, "Backup before migration failed", e)
                false
            } finally {
                copy.delete()
            }
        }
    }

    /** Runs under [mutex]; [db] was resolved before taking it. */
    private suspend fun backupLocked(db: PodDatabase?, tag: String?): BackupReport {
        db ?: return BackupReport(null, false, FolderOutcome.NotChosen, BackupProblem.DatabaseNotReady)
        val snapshot = tempFile("snapshot")
        try {
            try {
                DatabaseSnapshot.take(db.openHelper.writableDatabase, snapshot)
            } catch (e: Exception) {
                log.e(TAG, "Database snapshot failed", e)
                device.recordBackup(null, BackupFailure.SnapshotFailed)
                return BackupReport(null, false, FolderOutcome.NotChosen, BackupProblem.SnapshotFailed)
            }
            return writeEverywhere(snapshot, PodDatabase.VERSION, tag)
        } finally {
            RawDatabase.deleteWithSidecars(snapshot)
        }
    }

    private suspend fun writeEverywhere(dbFile: File, schemaVersion: Int, tag: String?): BackupReport {
        val now = clock()
        val manifest = manifest(schemaVersion, now)
        val settingsJson = try {
            settings.snapshot()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Never write a backup whose settings are a read error's empty fallback: restoring it would clear them.
            log.e(TAG, "Couldn't read the settings for the backup", e)
            device.recordBackup(null, BackupFailure.SnapshotFailed)
            return BackupReport(null, false, FolderOutcome.NotChosen, BackupProblem.SnapshotFailed)
        }
        val local = runCatching { writeTo(FileBackupFolder(files().localBackupsDir), KEEP_LOCAL, now, tag, manifest, dbFile, settingsJson) }
        local.exceptionOrNull()?.let { log.e(TAG, "Couldn't write the app's backup copy", it) }
        val folderUri = device.backupStatusNow().folderUri
        var name = local.getOrNull()
        val owner = if (folderUri == null) {
            FolderOutcome.NotChosen
        } else {
            val written = runCatching { writeTo(ownerFolder(folderUri), KEEP_OWNER, now, tag, manifest, dbFile, settingsJson) }
            written.exceptionOrNull()?.let { log.w(TAG, "Couldn't write to the backup folder", it) }
            name = written.getOrNull() ?: name
            if (written.isSuccess) FolderOutcome.Written else FolderOutcome.Failed
        }
        val anyCopy = local.isSuccess || owner == FolderOutcome.Written
        val failure = when {
            !anyCopy -> BackupFailure.WriteFailed
            owner == FolderOutcome.Failed -> BackupFailure.FolderUnreachable
            else -> null
        }
        device.recordBackup(if (anyCopy) now else null, failure)
        if (anyCopy) log.i(TAG, "Backup $name written (app storage: ${local.isSuccess}, folder: $owner)")
        return BackupReport(name, local.isSuccess, owner, if (anyCopy) null else BackupProblem.WriteFailed)
    }

    private fun writeTo(
        folder: BackupFolder,
        keep: Int,
        now: Long,
        tag: String?,
        manifest: BackupManifest,
        dbFile: File,
        settingsJson: String,
    ): String {
        val existing = folder.list()
        val taken = existing.map { it.name }.toSet()
        var name = BackupNames.create(now, tag)
        var n = 2
        while (name in taken) name = BackupNames.create(now, tag, sequence = n++)
        folder.write(name) { out -> BackupArchive.write(out, manifest, dbFile, settingsJson) }
        // Rotation: only our own names, oldest beyond [keep] deleted. Other files in the folder are never touched, and
        // neither is the backup just written: older names stamped later than now (a clock that ran ahead) used to push
        // it out straight away, safety copies included (audit BAK-3).
        existing
            .mapNotNull { entry -> BackupNames.parse(entry.name)?.let { entry to it } }
            .sortedWith(compareByDescending<Pair<BackupEntry, Long>> { it.second }.thenByDescending { it.first.name })
            .drop(keep - 1)
            .forEach { (entry, _) -> runCatching { folder.delete(entry) } }
        return name
    }

    private fun listCandidates(folder: BackupFolder, location: BackupLocation): List<BackupCandidate> =
        runCatching { folder.list() }.getOrDefault(emptyList()).mapNotNull { entry ->
            // Exports saved here are offered too (the Damaged dialog is the only way to restore when the library is
            // damaged), though rotation never touches them.
            (BackupNames.parse(entry.name) ?: BackupNames.parseExport(entry.name))?.let { BackupCandidate(entry.name, it, location, entry) }
        }

    /** Null when the staged database is safe to put in place of the library. */
    private fun validate(incoming: File, manifest: BackupManifest, settingsJson: String): RestoreProblem? {
        // CLAUDE.md: every parser has a time limit, and this one runs under [mutex] (audit BAK-5). The queries are
        // cancelled at the deadline; Room's migration of an older copy can't be, so the time is also checked after
        // each step.
        val deadline = monotonicMs() + limits.maxValidateMs
        val cancel = CancellationSignal()
        val watchdog = Timer("podplayer-backup-validate", true)
        watchdog.schedule(timerTask { runCatching { cancel.cancel() } }, limits.maxValidateMs.coerceAtLeast(1))
        try {
            // The watchdog's timer can fire early after a wall-clock change; a cancelled check counts as out of time.
            return validateWithin(incoming, manifest, settingsJson, cancel) { cancel.isCanceled || monotonicMs() >= deadline }
        } finally {
            watchdog.cancel()
        }
    }

    private fun validateWithin(
        incoming: File,
        manifest: BackupManifest,
        settingsJson: String,
        cancel: CancellationSignal,
        late: () -> Boolean,
    ): RestoreProblem? {
        fun outOfTime(): RestoreProblem {
            log.w(TAG, "Checking the backup took longer than ${limits.maxValidateMs} ms")
            return RestoreProblem.TooLarge
        }
        if (PreferencesSnapshot.decode(settingsJson) == null) return RestoreProblem.NotABackup
        val health = IntegrityCheck.check(incoming, wal = false, cancel)
        if (late()) return outOfTime()
        val version = when (health) {
            Health.Missing -> return RestoreProblem.NotABackup
            is Health.Damaged -> {
                log.w(TAG, "Backup database is damaged: ${health.reason}")
                return RestoreProblem.Damaged
            }
            is Health.Healthy -> health.userVersion
        }
        if (version > PodDatabase.VERSION) return RestoreProblem.NewerThanApp
        if (version != manifest.schemaVersion || version < 1) return RestoreProblem.UnexpectedContent
        if (version < PodDatabase.VERSION) {
            // An older backup: migrate the staged copy now, so a failure stops here and not at the next start.
            val migrated = runCatching {
                val db = PodDatabases.builder(context, incoming).build()
                try {
                    db.openHelper.writableDatabase
                } finally {
                    db.close()
                }
            }
            if (late()) return outOfTime()
            if (migrated.isFailure) {
                log.w(TAG, "Backup database didn't migrate", migrated.exceptionOrNull())
                return RestoreProblem.UnexpectedContent
            }
        }
        val usable = runCatching {
            RawDatabase.use(incoming, wal = false) { db ->
                if (SchemaCheck.describe(db) != referenceSchema()) return@use false
                // DATA-1: rows a hostile feed stored too big to read are cut down as the v6 upgrade does, before the
                // values are checked. An older backup was cut by its migration above; one of this version needs it
                // here. What this can't cut (any other table, a feed's address) still fails the check below.
                val cut = RowLimits.repairInTransaction(db, cancel)
                if (cut > 0) log.w(TAG, "The backup had $cut feed or episode rows too big to read; they were cut down")
                SchemaCheck.valuesAreUsable(db, cancel)
            }
        }
        if (late()) return outOfTime()
        if (usable.getOrDefault(false) != true) {
            log.w(TAG, "Backup database doesn't match this app's schema", usable.exceptionOrNull())
            return RestoreProblem.UnexpectedContent
        }
        return null
    }

    /** What a fresh database made by this version looks like. */
    private fun referenceSchema(): Set<String> {
        reference?.let { return it }
        val file = tempFile("reference")
        try {
            val db = PodDatabases.builder(context, file).build()
            try {
                db.openHelper.writableDatabase
            } finally {
                db.close()
            }
            return RawDatabase.use(file, wal = false) { SchemaCheck.describe(it) }.also { reference = it }
        } finally {
            RawDatabase.deleteWithSidecars(file)
        }
    }

    private fun refuse(f: DataFiles, problem: RestoreProblem): StageResult {
        clearStaging(f)
        log.w(TAG, "Restore refused: $problem")
        return StageResult.Refused(problem)
    }

    /** Takes [mutex], first clearing what a backup cut short by process death left behind. */
    private suspend inline fun <T> locked(block: () -> T): T = mutex.withLock {
        sweepLeftovers()
        block()
    }

    /**
     * The clean-ups after a backup run only if the process survives it. Without this, every backup cut short left a
     * hidden partial zip (which rotation never sees) and a full-size snapshot in the cache (audit BAK-6). Run under
     * [mutex], so none of these files is in use.
     */
    private fun sweepLeftovers() {
        val f = files()
        runCatching { FileBackupFolder(f.localBackupsDir).deletePartials() }
        f.tempDir.listFiles()?.filter { file -> TEMP_KINDS.any { file.name.startsWith("$it-") } }?.forEach { it.delete() }
    }

    private fun clearStaging(f: DataFiles) {
        if (f.pendingRestoreMarker.exists()) f.pendingRestoreMarker.delete()
        f.restoreDir.listFiles()?.forEach { it.delete() }
    }

    private fun manifest(schemaVersion: Int, at: Long) = BackupManifest(BackupArchive.FORMAT, appVersion = appVersion, schemaVersion = schemaVersion, createdAt = at)

    private fun tempFile(kind: String): File {
        check(kind in TEMP_KINDS) { "unknown temporary file kind" }
        val dir = files().tempDir
        dir.mkdirs()
        return File.createTempFile("$kind-", ".db", dir).also { it.delete() }
    }

    companion object {
        const val KEEP_OWNER = 7
        const val KEEP_LOCAL = 3

        /** Slightly under a day, so a worker scheduled every 24 h always finds the backup due. */
        const val DUE_AFTER_MS = 20L * 3600 * 1000
        private const val TAG = "Backup"

        /** Every kind of file [tempFile] makes; only these are ever swept from the temporary folder. */
        private val TEMP_KINDS = listOf("export", "snapshot", "premigration", "reference")

        private fun monotonicMs(): Long = System.nanoTime() / 1_000_000
    }
}

/** Puts files on the disk for real before a later step relies on them (fsync). */
internal object Durable {
    fun sync(file: File) {
        FileOutputStream(file, true).use { it.fd.sync() }
    }

    fun writeText(file: File, text: String) {
        FileOutputStream(file).use { out ->
            out.write(text.toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
    }

    /**
     * Makes the names in [dir] (new files, renames) durable. Java can't open a folder on Android, so this goes
     * through [Os]; best effort, since the file data itself is already synced.
     */
    fun syncFolder(dir: File) {
        runCatching {
            val fd = Os.open(dir.path, OsConstants.O_RDONLY, 0)
            try {
                Os.fsync(fd)
            } finally {
                Os.close(fd)
            }
        }
    }
}
