/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.data.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DeviceSettingsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val file: File by lazy { File(tmp.root, DeviceSettings.FILE_NAME) }

    /** Opens the store, runs [block], then closes it the way process death would. */
    private fun <T> withSettings(block: suspend (DeviceSettings) -> T): T = runBlocking {
        val job = SupervisorJob()
        try {
            block(DeviceSettings.create(CoroutineScope(Dispatchers.IO + job)) { file })
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test
    fun nothingIsLoadedOnAFreshInstall() {
        assertNull(withSettings { it.currentEpisodeId() })
    }

    @Test
    fun theLoadedEpisodeSurvivesProcessDeath() {
        // Playback resumption after the service was killed reads this (SPEC §10).
        withSettings { it.setCurrentEpisodeId(42L) }
        assertEquals(42L, withSettings { it.currentEpisodeId() })
        withSettings { it.setCurrentEpisodeId(null) }
        assertNull(withSettings { it.currentEpisodeId() })
    }

    /** A full disk: every write fails the way DataStore reports ENOSPC; reads still work. */
    private class FullDiskStore : DataStore<Preferences> {
        override val data: Flow<Preferences> = flowOf(emptyPreferences())

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            throw IOException("No space left on device")
    }

    @Test
    fun bookkeepingWritesSurviveAFullDisk() = runBlocking {
        // Audit BAK-1: the start-up exit-record write threw on a full disk and, unguarded on the app scope, crashed
        // the app at every launch, so the owner couldn't open it to free space.
        val reported = mutableListOf<String>()
        val device = DeviceSettings(FullDiskStore()) { message, _ -> reported += message }
        device.setLastExitSeenAt(1L)
        device.setCurrentEpisodeId(2L)
        device.setAutoDownloadStoppedAt(3L)
        device.recordBackup(4L, null)
        assertEquals("each failure is reported for the log", 4, reported.size)
        // A choice the owner makes still fails visibly, so switching the backup folder can roll back.
        val folder = runCatching { device.setBackupFolder("content://tree/backups", "Backups") }
        assertTrue(folder.exceptionOrNull() is IOException)
    }

    @Test
    fun theRestoreClearOfTheLoadedEpisodeReportsAFailedWrite() = runBlocking {
        // CodeRabbit review (PR #28): a restore must not be marked finished while the old loaded episode is kept.
        val device = DeviceSettings(FullDiskStore())
        assertTrue(runCatching { device.clearCurrentEpisodeForRestore() }.exceptionOrNull() is IOException)
    }
}
