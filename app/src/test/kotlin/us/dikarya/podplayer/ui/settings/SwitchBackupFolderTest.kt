/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.ui.settings

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** SPEC §7: choosing another backup folder never leaves the chosen one without its lasting permission. */
class SwitchBackupFolderTest {
    private val steps = mutableListOf<String>()

    private fun switch(old: String?, new: String, saveFails: Boolean = false) = runBlocking {
        switchBackupFolder(
            new = new,
            current = { old },
            take = { steps += "take $it" },
            release = { steps += "release $it" },
            save = {
                if (saveFails) throw IOException("settings not written")
                steps += "save $new"
            },
            lock = Mutex(),
        )
    }

    @Test
    fun theOldFolderIsGivenUpOnlyAfterTheNewOneIsSaved() {
        switch(old = "content://a", new = "content://b")
        assertEquals(listOf("take content://b", "save content://b", "release content://a"), steps)
    }

    @Test
    fun aFailedSaveKeepsTheOldFolderAndGivesBackTheNewOne() {
        val failed = runCatching { switch(old = "content://a", new = "content://b", saveFails = true) }
        assertTrue(failed.exceptionOrNull() is IOException)
        assertEquals(listOf("take content://b", "release content://b"), steps)
    }

    @Test
    fun choosingTheSameFolderAgainKeepsItsPermission() {
        switch(old = "content://a", new = "content://a")
        assertEquals(listOf("take content://a", "save content://a"), steps)
        steps.clear()
        runCatching { switch(old = "content://a", new = "content://a", saveFails = true) }
        assertEquals(listOf("take content://a"), steps)
    }

    @Test
    fun theFirstFolderHasNothingToGiveUp() {
        switch(old = null, new = "content://b")
        assertEquals(listOf("take content://b", "save content://b"), steps)
    }

    /**
     * CodeRabbit review, PR #9: the switch runs in the app scope, so leaving Settings and coming back can start a
     * second one while the first waits to save. A→B paused in its save, then B→A: A must end chosen and held.
     * Android keeps one lasting grant per folder, not a count, so a release after a second take still drops it.
     * The second switch must also read the folder saved when it runs (B), not one read before (the screen's
     * state starts empty until the settings are read), so B is given up and nothing else stays held.
     */
    @Test
    fun overlappingSwitchesLeaveTheChosenFolderHeldAndNothingElse() = runBlocking {
        val lock = Mutex()
        var persisted: String? = "content://a"
        val held = mutableSetOf("content://a")
        val firstSaving = CompletableDeferred<Unit>()
        val finishFirst = CompletableDeferred<Unit>()
        val firstDone = CompletableDeferred<Unit>()
        val secondTook = CompletableDeferred<Unit>()
        suspend fun switchTo(folder: String, gate: suspend () -> Unit) = switchBackupFolder(
            new = folder,
            current = { persisted },
            take = {
                synchronized(held) { held += it }
                if (folder == "content://a") secondTook.complete(Unit)
            },
            release = { synchronized(held) { held -= it } },
            save = { gate(); persisted = folder },
            lock = lock,
        )
        val first = async(Dispatchers.Default) {
            switchTo("content://b") { firstSaving.complete(Unit); finishFirst.await() }
            firstDone.complete(Unit)
        }
        withTimeout(5_000) { firstSaving.await() }
        // The second switch saves only after the first has finished, the order that lost A's permission.
        val second = async(Dispatchers.Default) { switchTo("content://a") { firstDone.await() } }
        // Serialized, it can't get as far as taking A while the first holds the lock: this wait runs out.
        withTimeoutOrNull(300) { secondTook.await() }
        finishFirst.complete(Unit)
        withTimeout(5_000) { first.await(); second.await() }
        assertEquals("content://a", persisted)
        assertEquals(setOf("content://a"), synchronized(held) { held.toSet() })
    }
}
