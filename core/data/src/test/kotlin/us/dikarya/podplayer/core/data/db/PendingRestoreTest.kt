/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.data.db

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import us.dikarya.podplayer.core.data.DataFiles

/** The start-up half of a restore, on its own. */
@RunWith(AndroidJUnit4::class)
class PendingRestoreTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private class ProcessDied : RuntimeException("the process died here")

    @Test
    fun anInterruptedDiscardNeverLooksLikeAnInstalledRestore() {
        // CodeRabbit review (PR #28): dropping a bad staged restore deleted the staged files before the marker. Cut
        // short after the staged database went, the next start read "marker, no staged database" as a restore that
        // had already been installed, and finished it over the current library with the backup's settings.
        val files = DataFiles.under(File(tmp.root, "app"))
        files.databaseFile.apply { parentFile!!.mkdirs() }.writeText("the current library")
        files.restoreDir.mkdirs()
        files.stagedDatabase.writeBytes(ByteArray(0))
        files.stagedSettings.writeText("{}")
        files.pendingRestoreMarker.writeText("1")

        val dying = runCatching {
            PendingRestore.apply(
                files,
                1L,
                delete = { file ->
                    file.delete()
                    if (file == files.stagedDatabase) throw ProcessDied()
                },
            )
        }
        assertEquals(ProcessDied::class.java, dying.exceptionOrNull()?.javaClass)

        assertNull("nothing to apply at the next start", PendingRestore.apply(files, 2L))
        assertFalse(files.pendingRestoreMarker.exists())
        assertEquals("the current library", files.databaseFile.readText())
    }

    @Test
    fun aStagedFileThatIsNoDatabaseIsDroppedNotRetriedForever() {
        val files = DataFiles.under(File(tmp.root, "app"))
        files.databaseFile.apply { parentFile!!.mkdirs() }.writeText("the current library")
        files.restoreDir.mkdirs()
        files.stagedDatabase.writeBytes(Random(7).nextBytes(64 * 1024))
        files.pendingRestoreMarker.writeText("1")
        var dropped: String? = null
        assertNull(PendingRestore.apply(files, 1L, onDropped = { dropped = it }))
        assertNotNull(dropped)
        assertFalse(files.pendingRestoreMarker.exists())
        assertFalse(files.stagedDatabase.exists())
        assertEquals("the current library", files.databaseFile.readText())
    }
}
