/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.ui.settings

import android.content.ActivityNotFoundException
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityOptionsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import us.dikarya.podplayer.R
import us.dikarya.podplayer.core.data.backup.BackupProblem
import us.dikarya.podplayer.core.data.logs.AppLog

/** Settings › Backup and restore: state that outlives the screen, missing pickers, failed exports. */
@RunWith(AndroidJUnit4::class)
class BackupWorkTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val log by lazy { AppLog({ File(tmp.root, "logs") }, echo = false) }

    @After
    fun tearDown() {
        scope.cancel()
        log.close()
    }

    @Test
    fun aSecondActionCantStartWhileOneRunsEvenFromANewScreen() = runBlocking {
        // Audit UI1-3: "busy" lived in composition, so after a rotation the buttons were enabled again mid-restore and
        // a second restore could be started.
        val work = BackupWork(scope, log)
        val release = CompletableDeferred<Unit>()
        assertTrue(work.start { release.await(); Notice(R.string.backup_done, false) })
        // A screen built after the rotation reads the same state.
        assertTrue(work.state.value.busy)
        assertFalse("a second action is refused", work.start { Notice(R.string.backup_exported, false) })
        release.complete(Unit)
        val done = withTimeout(5_000) { work.state.first { !it.busy } }
        assertEquals(R.string.backup_done, done.notice?.text)
    }

    @Test
    fun aFailedActionShowsItsFailureAndFreesTheButtons() = runBlocking {
        val work = BackupWork(scope, log)
        assertTrue(work.start { throw IOException("the folder is gone") })
        val done = withTimeout(5_000) { work.state.first { !it.busy } }
        assertEquals(R.string.backup_failed, done.notice?.text)
        assertTrue(work.start { null })
    }

    private class Launcher<I>(private val fail: Boolean) : ActivityResultLauncher<I>() {
        var launched = 0

        override fun launch(input: I, options: ActivityOptionsCompat?) {
            if (fail) throw ActivityNotFoundException("No Activity found to handle Intent")
            launched++
        }

        override fun unregister() = Unit

        @Suppress("UNCHECKED_CAST")
        override val contract: ActivityResultContract<I, *>
            get() = ActivityResultContracts.OpenDocument() as ActivityResultContract<I, *>
    }

    @Test
    fun aPhoneWithoutAFilePickerGetsAMessageNotACrash() {
        // Audit UI1-8: with DocumentsUI disabled, Choose folder, Export and Restore threw ActivityNotFoundException.
        assertFalse(Launcher<Array<String>>(fail = true).launchIfPossible(arrayOf("application/zip")))
        val working = Launcher<Array<String>>(fail = false)
        assertTrue(working.launchIfPossible(arrayOf("application/zip")))
        assertEquals(1, working.launched)
    }

    @Test
    fun aFailedExportDeletesTheFileItWasWriting() = runBlocking {
        // Audit BAK-7: a failed export left a partial file under the name the picker created.
        var discarded = 0
        val failed = exportInto({ ByteArrayOutputStream() }, { BackupProblem.WriteFailed }) { discarded++ }
        assertEquals(BackupProblem.WriteFailed, failed)
        assertEquals(1, discarded)

        val thrown = runCatching { exportInto({ ByteArrayOutputStream() }, { throw IOException("provider gone") }) { discarded++ } }
        assertTrue(thrown.exceptionOrNull() is IOException)
        assertEquals(2, discarded)

        assertNull(exportInto({ ByteArrayOutputStream() }, { out -> out.write(1); null }) { discarded++ })
        assertEquals("a good export is kept", 2, discarded)
    }
}
