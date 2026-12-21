/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.data.backup

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import us.dikarya.podplayer.core.data.DAY
import us.dikarya.podplayer.core.data.DataState
import us.dikarya.podplayer.core.data.FEED_URL
import us.dikarya.podplayer.core.data.OpenProblem
import us.dikarya.podplayer.core.data.TestClock
import us.dikarya.podplayer.core.data.TestLayers
import us.dikarya.podplayer.core.data.db.MediaFileEntity
import us.dikarya.podplayer.core.data.episode
import us.dikarya.podplayer.core.data.parsedFeed
import us.dikarya.podplayer.core.data.repo.AddSoundResult
import us.dikarya.podplayer.core.data.repo.SubscribeResult
import us.dikarya.podplayer.core.data.settings.BackupFailure
import us.dikarya.podplayer.core.data.settings.CleanUpSettings
import us.dikarya.podplayer.core.data.settings.ThemeMode
import us.dikarya.podplayer.core.model.AdSkipRecord
import us.dikarya.podplayer.core.model.AdSkipTrigger
import us.dikarya.podplayer.core.model.BreakCategory
import us.dikarya.podplayer.core.model.BreakSource
import us.dikarya.podplayer.core.model.DownloadState
import us.dikarya.podplayer.core.model.NewSoundTemplate
import us.dikarya.podplayer.core.model.SoundBreakRule
import us.dikarya.podplayer.core.model.SoundRuleKind

/** SPEC §7 and the M1-S4 "Done when": a restored backup brings back subscriptions, queue, positions and settings. */
@RunWith(AndroidJUnit4::class)
class BackupRoundTripTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val clock = TestClock()
    private val layers by lazy { TestLayers(tmp.root, clock) }

    @Test
    fun backupThenWipeThenRestoreBringsEverythingBack() = runBlocking {
        // A library in use.
        val first = layers.open()
        val repos = first.awaitRepositories()!!
        val feedId = (repos.feeds.subscribe(FEED_URL, ownerTyped = true) as SubscribeResult.Subscribed).feedId
        val other = (repos.feeds.subscribe("https://other.example.com/rss", false) as SubscribeResult.Subscribed).feedId
        repos.feeds.applyRefresh(feedId, parsedFeed((1..4).map { episode(it) }))
        repos.feeds.applyRefresh(other, parsedFeed(listOf(episode(10, guid = "o1")), title = "Other"))
        val eps = repos.episodes.forFeed(feedId).first().associateBy { it.guid }
        repos.queue.add(eps.getValue("guid-3").id)
        repos.queue.add(eps.getValue("guid-1").id)
        repos.playback.savePosition(eps.getValue("guid-3").id, 754_000L, 1_800_000L)
        repos.playback.setPlayed(eps.getValue("guid-2").id, true)
        repos.feedSettings.setSpeed(feedId, 1.4f)
        repos.starred.setStarred(eps.getValue("guid-4").id, true)
        clock.advance(1_000)
        repos.starred.setStarred(eps.getValue("guid-2").id, true)
        // M2-S4: an episode dismissed from Home's New episodes stays dismissed after a restore.
        repos.newEpisodes.dismiss(eps.getValue("guid-1").id)!!
        first.settings.setThemeMode(ThemeMode.LIGHT)
        // M1-S9b: per-show auto-download and the download rules travel too.
        repos.feedSettings.setAutoDownload(feedId, true)
        val autoSince = repos.feedSettings.autoDownloadSince(feedId)
        first.settings.setAutoDownloadNewShows(true)
        first.settings.setAutoDownloadWifiOnly(true)
        first.settings.setCleanUp(CleanUpSettings(playedDays = 7, unplayedDays = 30, keepStarredDownloaded = true))
        first.device.setAutoDownloadStoppedAt(123L)
        val firstDevice = first.device.deviceId()
        first.device.setBackupFolder(layers.ownerFolder.path, "Backups")

        val report = first.backups.backupNow()
        assertNull(report.problem)
        assertEquals(FolderOutcome.Written, report.ownerFolder)
        assertTrue(report.appStorage)
        first.close()

        // A new phone: nothing but the owner's backup folder.
        layers.wipeEverythingButTheOwnerFolder()
        val second = layers.open()
        assertTrue(second.awaitRepositories()!!.feeds.feeds().first().isEmpty())
        assertEquals(ThemeMode.DARK, second.settings.themeMode.first())
        second.device.setBackupFolder(layers.ownerFolder.path, "Backups")
        val candidates = second.backups.candidates()
        assertEquals(1, candidates.size)
        assertEquals(BackupLocation.OwnerFolder, candidates.single().location)
        assertEquals(StageResult.Staged(clock.now), second.restore(candidates.single()))
        second.close()

        // The app restarts and the restore is applied before anything opens the database.
        val third = layers.open()
        val restored = third.awaitRepositories()!!
        val feeds = restored.feeds.feeds().first()
        assertEquals(listOf("A Show", "Other"), feeds.map { it.title })
        assertEquals("feeds.example.com", feeds.first().ownerApprovedHost)
        val back = restored.episodes.forFeed(feedId).first().associateBy { it.guid }
        assertEquals(4, back.size)
        assertEquals(listOf(back.getValue("guid-3").id, back.getValue("guid-1").id), restored.queue.entries().first().map { it.episodeId })
        assertEquals(754_000L, restored.playback.get(back.getValue("guid-3").id)!!.positionMs)
        assertTrue(restored.playback.get(back.getValue("guid-2").id)!!.played)
        assertEquals(1.4f, restored.feedSettings.speed(feedId).first())
        // Stars (SPEC §7: in backups), in the same order, and a starred played episode is still played.
        assertEquals(listOf(back.getValue("guid-2").id, back.getValue("guid-4").id), restored.starred.starred().first().map { it.id })
        assertEquals(ThemeMode.LIGHT, third.settings.themeMode.first())
        val listed = restored.episodes.latest(100).first().map { it.id }
        assertTrue("dismissed before the backup", back.getValue("guid-1").id !in listed)
        assertTrue(back.getValue("guid-2").id in listed)
        assertEquals(true, restored.feedSettings.autoDownload(feedId).first())
        assertEquals(autoSince, restored.feedSettings.autoDownloadSince(feedId))
        assertEquals(false, restored.feedSettings.autoDownload(other).first())
        assertEquals(true, third.settings.autoDownloadNewShows.first())
        assertEquals(true, third.settings.autoDownloadWifiOnly.first())
        assertEquals(CleanUpSettings(7, 30, true), third.settings.cleanUp.first())
        assertNull("the storage-limit note is this phone's", third.device.autoDownloadStoppedAt.first())
        // Device settings are this phone's own and never come from a backup.
        assertNotEquals(firstDevice, third.device.deviceId())
        // Applied once: the next start opens normally.
        third.close()
        val fourth = layers.open()
        assertEquals(2, fourth.awaitRepositories()!!.feeds.feeds().first().size)
        fourth.close()
    }

    @Test
    fun restoredDownloadRecordsWithoutTheirFilesAreDropped() = runBlocking {
        val first = layers.open()
        val repos = first.awaitRepositories()!!
        val feedId = (repos.feeds.subscribe(FEED_URL, false) as SubscribeResult.Subscribed).feedId
        repos.feeds.applyRefresh(feedId, parsedFeed((1..4).map { episode(it) }))
        val ids = repos.episodes.forFeed(feedId).first().map { it.id }
        val db = (first.state.value as DataState.Ready).database
        // One real download; one whose file is missing; one whose stored path escapes the media folder; one whose
        // finished file isn't the size the record says (another phone's download under the same id); and a file
        // that no record owns at all.
        val kept = layers.files.mediaDir.resolve("$feedId/${ids[0]}.mp3").apply { parentFile!!.mkdirs(); writeText("audio") }
        val wrongSize = layers.files.mediaDir.resolve("$feedId/${ids[3]}.mp3").apply { writeText("a different download") }
        val orphan = layers.files.mediaDir.resolve("$feedId/999.mp3").apply { writeText("nobody's") }
        db.mediaFiles().upsert(MediaFileEntity(ids[0], "media/$feedId/${ids[0]}.mp3", DownloadState.Complete, 5, 5, updatedAt = 1))
        db.mediaFiles().upsert(MediaFileEntity(ids[1], "media/$feedId/${ids[1]}.mp3", DownloadState.Complete, 5, 5, updatedAt = 1))
        db.mediaFiles().upsert(MediaFileEntity(ids[3], "media/$feedId/${ids[3]}.mp3", DownloadState.Complete, 5, 5, updatedAt = 1))
        db.openHelper.writableDatabase.execSQL(
            "INSERT INTO media_files (episodeId, relativePath, state, bytesDownloaded, updatedAt) VALUES (?, ?, 'Complete', 1, 1)",
            arrayOf<Any>(ids[2], "media/../databases/podplayer.db"),
        )
        val out = ByteArrayOutputStream()
        assertNull(first.backups.exportTo(out))
        assertEquals(StageResult.Staged(clock.now), first.restore { out.toByteArray().inputStream() })
        first.close()

        val second = layers.open()
        second.awaitRepositories()!!
        val rows = (second.state.value as DataState.Ready).database.mediaFiles().all()
        assertEquals(listOf(ids[0]), rows.map { it.episodeId })
        assertTrue(kept.exists())
        assertFalse("a finished download of the wrong size is not this record's file", wrongSize.exists())
        assertFalse("a file no record owns would take space outside the storage cap", orphan.exists())
        second.close()
    }

    @Test
    fun aSafetyBackupIsTakenBeforeARestore() = runBlocking {
        val first = layers.open()
        first.awaitRepositories()!!.feeds.subscribe(FEED_URL, false)
        val out = ByteArrayOutputStream()
        assertNull(first.backups.exportTo(out))
        clock.advance(60_000)
        first.restore { out.toByteArray().inputStream() }
        val local = layers.files.localBackupsDir.list()!!.toList()
        assertTrue(local.toString(), local.any { it.endsWith("-before-restore.zip") })
        first.close()
    }

    @Test
    fun rotationKeepsSevenInTheOwnerFolderAndThreeLocallyAndNeverTouchesOtherFiles() = runBlocking {
        val layer = layers.open()
        layer.awaitRepositories()!!
        layer.device.setBackupFolder(layers.ownerFolder.path, "Backups")
        val unrelated = listOf("holiday.jpg", "podplayer-backup-notes.txt", "podplayer-backup-2020.zip")
        unrelated.forEach { File(layers.ownerFolder, it).writeText("keep me") }
        repeat(10) {
            clock.advance(DAY)
            assertNull(layer.backups.backupNow().problem)
        }
        val ours = layers.ownerFolder.list()!!.filter { BackupNames.parse(it) != null }
        assertEquals(7, ours.size)
        assertTrue(unrelated.all { File(layers.ownerFolder, it).readText() == "keep me" })
        assertEquals(3, layers.files.localBackupsDir.list()!!.count { BackupNames.parse(it) != null })
        // Newest first, and the newest is today's.
        val candidates = layer.backups.candidates()
        assertEquals(clock.now - clock.now % 1000, candidates.first().createdAt)
        assertTrue(candidates.zipWithNext().all { (a, b) -> a.createdAt >= b.createdAt })
        layer.close()
    }

    @Test
    fun dailyBackupRunsOnlyWhenDue() = runBlocking {
        val layer = layers.open()
        layer.awaitRepositories()!!
        assertTrue(layer.backups.backupIfDue() != null)
        clock.advance(3_600_000)
        assertNull(layer.backups.backupIfDue())
        clock.advance(DAY)
        assertTrue(layer.backups.backupIfDue() != null)
        assertEquals(clock.now, layer.device.backupStatusNow().lastBackupAt)
        layer.close()
    }

    @Test
    fun anUnreachableOwnerFolderIsReportedAndTheLocalCopyStillWritten() = runBlocking {
        val layer = layers.open()
        layer.awaitRepositories()!!
        val notAFolder = File(tmp.root, "plain-file").apply { writeText("x") }
        layer.device.setBackupFolder(notAFolder.path, "Gone")
        val report = layer.backups.backupNow()
        assertEquals(FolderOutcome.Failed, report.ownerFolder)
        assertTrue(report.appStorage)
        assertEquals(BackupFailure.FolderUnreachable, layer.device.backupStatusNow().lastFailure)
        // The local copy counts as a backup for the daily schedule.
        assertEquals(clock.now, layer.device.backupStatusNow().lastBackupAt)
        layer.close()
    }

    @Test
    fun aRestoreClearsThisPhonesLoadedEpisode() = runBlocking {
        // Audit BAK-8: the loaded episode's id belongs to the replaced library. Kept, it won over the restored Up Next
        // whenever some restored episode happened to have that id.
        val first = layers.open()
        val repos = first.awaitRepositories()!!
        val feedId = (repos.feeds.subscribe(FEED_URL, false) as SubscribeResult.Subscribed).feedId
        repos.feeds.applyRefresh(feedId, parsedFeed((1..2).map { episode(it) }))
        assertNull(first.backups.backupNow().problem)
        first.device.setCurrentEpisodeId(repos.episodes.forFeed(feedId).first().first().id)
        clock.advance(60_000)
        assertTrue(first.restore(first.backups.candidates().first()) is StageResult.Staged)
        first.close()

        val second = layers.open()
        second.awaitRepositories()!!
        assertNull(second.device.currentEpisodeId())
        second.close()
    }

    @Test
    fun aSecondRestoreCantUndoOneAlreadyStaged() = runBlocking {
        // Audit UI1-3: a second restore queued on the backup mutex cleared the first one's staged files just before
        // the app restarted, so the confirmed restore was silently dropped.
        val layer = layers.open()
        layer.awaitRepositories()!!.feeds.subscribe(FEED_URL, false)
        val out = ByteArrayOutputStream()
        assertNull(layer.backups.exportTo(out))
        clock.advance(60_000)
        assertTrue(layer.restore { out.toByteArray().inputStream() } is StageResult.Staged)
        val staged = layers.files.stagedDatabase.readBytes()

        val garbage = layer.restore { "not a backup".byteInputStream() }
        val good = layer.restore { out.toByteArray().inputStream() }
        assertEquals(StageResult.Refused(RestoreProblem.RestartPending), garbage)
        assertEquals(StageResult.Refused(RestoreProblem.RestartPending), good)
        assertTrue(layers.files.pendingRestoreMarker.exists())
        assertArrayEquals(staged, layers.files.stagedDatabase.readBytes())
        layer.close()
    }

    @Test
    fun theNewBackupSurvivesRotationWhenOlderNamesCarryLaterTimes() = runBlocking {
        // Audit BAK-3: with three local names stamped later than now (the clock ran ahead, then was corrected), each
        // new backup was rotated out straight after it was written, while Settings said "Last backup: today".
        val layer = layers.open()
        layer.awaitRepositories()!!
        val local = layers.files.localBackupsDir.apply { mkdirs() }
        (1..3).forEach { File(local, BackupNames.create(clock.now + it * DAY)).writeText("from the future") }
        val report = layer.backups.backupNow()
        assertTrue(report.appStorage)
        assertTrue(local.list()!!.toList().toString(), File(local, report.name!!).exists())
        assertEquals(3, local.list()!!.count { BackupNames.parse(it) != null })
        layer.close()
    }

    @Test
    fun anExportSavedInTheBackupFolderIsNeverRotatedButIsOffered() = runBlocking {
        // Audit BAK-7: the export's suggested name matched the rotation pattern, so a "keep this one" export saved
        // in the backup folder was deleted after seven daily backups.
        val layer = layers.open()
        layer.awaitRepositories()!!
        layer.device.setBackupFolder(layers.ownerFolder.path, "Backups")
        val export = File(layers.ownerFolder, BackupNames.createExport(clock.now))
        export.outputStream().use { assertNull(layer.backups.exportTo(it)) }
        repeat(8) {
            clock.advance(DAY)
            assertNull(layer.backups.backupNow().problem)
        }
        assertTrue(export.exists())
        assertEquals(7, layers.ownerFolder.list()!!.count { BackupNames.parse(it) != null })
        // Still offered when the library is damaged and Settings can't be reached.
        assertTrue(layer.backups.candidates().any { it.name == export.name })
        layer.close()
    }

    @Test
    fun aRestoreThatCantClearTheLoadedEpisodeIsFinishedAtTheNextStart() = runBlocking {
        // CodeRabbit review (PR #28): clearing the loaded episode went through the best-effort write, so when it
        // failed the restore was still marked finished, and the old id could win over the restored Up Next for good.
        val first = layers.open()
        val repos = first.awaitRepositories()!!
        val feedId = (repos.feeds.subscribe(FEED_URL, false) as SubscribeResult.Subscribed).feedId
        repos.feeds.applyRefresh(feedId, parsedFeed((1..2).map { episode(it) }))
        assertNull(first.backups.backupNow().problem)
        first.device.setCurrentEpisodeId(repos.episodes.forFeed(feedId).first().first().id)
        clock.advance(60_000)
        assertTrue(first.restore(first.backups.candidates().first()) is StageResult.Staged)
        first.close()
        // Only the clear writes to the settings folder now, and it can't.
        layers.files.stagedSettings.delete()
        val settingsDir = layers.files.deviceSettingsFile.parentFile!!
        assertTrue(settingsDir.setWritable(false, false))
        try {
            val blocked = layers.open()
            assertEquals(DataState.Failed(OpenProblem.CouldNotOpen), blocked.state.first { it !is DataState.Opening })
            assertTrue("the restore isn't finished", layers.files.pendingRestoreMarker.exists())
            blocked.close()
        } finally {
            settingsDir.setWritable(true, false)
        }
        val next = layers.open()
        next.awaitRepositories()!!
        assertNull(next.device.currentEpisodeId())
        assertFalse(layers.files.pendingRestoreMarker.exists())
        next.close()
    }

    @Test
    fun soundRulesAndCorrectionsTravelWithABackup() = runBlocking {
        // M2-S7: a sound's rule, its raised threshold, its corrections and its switch to the button are in the library,
        // so a backup carries them (they never leave the phone any other way).
        val first = layers.open()
        val repos = first.awaitRepositories()!!
        val feedId = (repos.feeds.subscribe(FEED_URL, false) as SubscribeResult.Subscribed).feedId
        repos.feeds.applyRefresh(feedId, parsedFeed(listOf(episode(1))))
        val episodeId = repos.episodes.forFeed(feedId).first().single().id
        val pcm = FloatArray(24_000) { (it % 50) / 50f - 0.5f }
        val start = (repos.soundTemplates.add(NewSoundTemplate(feedId, BreakCategory.PaidAd, "Start", pcm, null, null)) as AddSoundResult.Added).id
        val end = (repos.soundTemplates.add(NewSoundTemplate(feedId, BreakCategory.PaidAd, "End", pcm, null, null)) as AddSoundResult.Added).id
        assertTrue(repos.soundTemplates.setRule(start, SoundBreakRule(SoundRuleKind.UntilSound, endTemplateId = end)))
        repeat(3) {
            val skip = repos.logs.addAdSkip(
                AdSkipRecord(0, episodeId, 0, 60_000, 150_000, BreakCategory.PaidAd, BreakSource.SoundTemplate, AdSkipTrigger.Auto, templateId = start),
            )
            repos.soundTemplates.correctSkip(skip)
        }
        val before = repos.soundTemplates.get(start)!!
        first.device.setBackupFolder(layers.ownerFolder.path, "Backups")
        val report = first.backups.backupNow()
        assertNull(report.problem)
        first.close()

        layers.wipeEverythingButTheOwnerFolder()
        val second = layers.open()
        second.awaitRepositories()!!
        second.device.setBackupFolder(layers.ownerFolder.path, "Backups")
        val candidate = second.backups.candidates().single()
        assertEquals(StageResult.Staged(clock.now), second.restore(candidate))
        second.close()

        val third = layers.open()
        val restored = third.awaitRepositories()!!
        val back = restored.soundTemplates.get(start)!!
        assertEquals(before, back)
        assertEquals(SoundBreakRule(SoundRuleKind.UntilSound, endTemplateId = end), back.rule)
        assertEquals(0.75f, back.threshold)
        assertEquals(3, back.corrections)
        assertEquals(before.buttonOnlySince, back.buttonOnlySince)
        assertTrue(restored.logs.adSkips(10).first().all { it.templateId == start && it.correctedAt != null })
        third.close()
    }
}
