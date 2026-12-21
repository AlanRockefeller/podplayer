/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.data.repo

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import us.dikarya.podplayer.core.data.FEED_URL
import us.dikarya.podplayer.core.data.TestClock
import us.dikarya.podplayer.core.data.db.PodDatabase
import us.dikarya.podplayer.core.data.episode
import us.dikarya.podplayer.core.data.media.MediaPaths
import us.dikarya.podplayer.core.data.openDatabase
import us.dikarya.podplayer.core.data.parsedFeed
import us.dikarya.podplayer.core.model.DownloadState
import us.dikarya.podplayer.core.model.MediaFile
import us.dikarya.podplayer.core.net.Validators

/**
 * After a restore, download records are matched against the files on this phone. Backups never hold media, and
 * the WorkManager database isn't restored, so no download is running for any restored record (DATA-3, DATA-4).
 */
@RunWith(AndroidJUnit4::class)
class ReconcileWithDiskTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val clock = TestClock()
    private lateinit var db: PodDatabase
    private lateinit var repos: Repositories
    private val filesDir by lazy { tmp.newFolder("files") }
    private val paths by lazy { MediaPaths { filesDir } }
    private var episodeId = 0L
    private var feedId = 0L

    @Before
    fun setUp() = runBlocking {
        db = openDatabase(File(tmp.root, "test.db"))
        repos = Repositories(db, clock) { "device-1" }
        feedId = (repos.feeds.subscribe(FEED_URL, false) as SubscribeResult.Subscribed).feedId
        repos.feeds.applyRefresh(feedId, parsedFeed(listOf(episode(1))))
        episodeId = repos.episodes.forFeed(feedId).first().single().id
    }

    @After
    fun tearDown() = db.close()

    private fun record(state: DownloadState, bytes: Long, fileBytes: Int?): File {
        val path = paths.relativePathFor(feedId, episodeId, "mp3")
        val file = paths.resolve(path)!!
        if (fileBytes != null) {
            file.parentFile!!.mkdirs()
            file.writeBytes(ByteArray(fileBytes) { 7 })
        }
        runBlocking {
            repos.media.upsert(MediaFile(episodeId, path, state, bytes, 10_000, null, null), clock.now)
            repos.media.saveValidators(episodeId, Validators.of("\"v1\"", null))
        }
        return file
    }

    private fun media(): MediaFile? = runBlocking { repos.media.get(episodeId) }

    @Test
    fun aDownloadThatWasRunningWhenTheBackupWasWrittenIsPausedNotDownloadingForever() {
        // DATA-3: no work runs a restored record, so "Downloading" would never move and Cancel did nothing.
        val file = record(DownloadState.Downloading, bytes = 4_000, fileBytes = 4_000)
        runBlocking { repos.media.reconcileWithDisk(paths) }
        val media = media()!!
        assertEquals(DownloadState.Paused, media.state)
        assertEquals(4_000, media.bytesDownloaded)
        assertTrue("its bytes are kept, so downloading again resumes", file.isFile)
    }

    @Test
    fun aQueuedDownloadWithBytesIsPausedToo() {
        record(DownloadState.Queued, bytes = 4_000, fileBytes = 4_000)
        runBlocking { repos.media.reconcileWithDisk(paths) }
        assertEquals(DownloadState.Paused, media()!!.state)
    }

    @Test
    fun aPausedDownloadWhoseFileMatchesIsKeptAsItIs() {
        record(DownloadState.Paused, bytes = 4_000, fileBytes = 4_000)
        assertEquals(Reconciliation(0, 0), runBlocking { repos.media.reconcileWithDisk(paths) })
        assertEquals(DownloadState.Paused, media()!!.state)
        assertEquals(Validators.of("\"v1\"", null), runBlocking { repos.media.validators(episodeId) })
    }

    @Test
    fun aPartialDownloadDoesNotAdoptAFileOfAnotherSize() {
        // DATA-4: on a new phone the same ids can name another episode's file. Its bytes must not be resumed onto,
        // or spliced in front of, this episode's stream.
        for (state in listOf(DownloadState.Paused, DownloadState.Failed, DownloadState.Downloading, DownloadState.Queued)) {
            val file = record(state, bytes = 4_000, fileBytes = 9_000)
            val result = runBlocking { repos.media.reconcileWithDisk(paths) }
            assertNull("$state: the record is dropped", media())
            assertFalse("$state: the file no record owns is deleted", file.exists())
            assertEquals(Reconciliation(1, 1), result)
        }
    }

    @Test
    fun aFinishedDownloadOfTheRightSizeIsKept() {
        val file = record(DownloadState.Complete, bytes = 4_000, fileBytes = 4_000)
        runBlocking { repos.media.reconcileWithDisk(paths) }
        assertEquals(DownloadState.Complete, media()!!.state)
        assertTrue(file.isFile)
    }
}
