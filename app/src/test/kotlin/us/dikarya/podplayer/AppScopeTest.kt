/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import us.dikarya.podplayer.core.data.logs.AppLog

/** The process-wide scope: background work that fails is logged, not a crash. */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class)
class AppScopeTest {
    @Test
    fun aFailedWriteInBackgroundWorkIsLoggedNotACrash() = runBlocking {
        // Audit BAK-1: appScope had no exception handler, so one failed write (a full disk) in work launched on it
        // reached the thread's uncaught-exception handler and ended the process.
        val crashes = mutableListOf<Throwable>()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> synchronized(crashes) { crashes += e } }
        val graph = AppGraph(ApplicationProvider.getApplicationContext<Application>())
        try {
            graph.appScope.launch { throw IOException("No space left on device") }.join()
            assertEquals(emptyList<Throwable>(), synchronized(crashes) { crashes.toList() })
            graph.log.flush()
            assertTrue(graph.log.files().any { "No space left on device" in it.readText() })
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
            graph.appScope.cancel()
            graph.log.close()
        }
    }

    @Test
    fun aBugInBackgroundWorkStillCrashesADebugBuildOnly() = runBlocking {
        // CLAUDE.md: debug builds crash on violated invariants; only I/O and database failures are let go there.
        val crashes = mutableListOf<Throwable>()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> synchronized(crashes) { crashes += e } }
        val log = AppLog({ ApplicationProvider.getApplicationContext<Application>().cacheDir }, echo = false)
        val debug = CoroutineScope(SupervisorJob() + Dispatchers.Default + backgroundFailureHandler(log, crashOnBugs = true))
        val release = CoroutineScope(SupervisorJob() + Dispatchers.Default + backgroundFailureHandler(log, crashOnBugs = false))
        try {
            debug.launch { throw IllegalStateException("an invariant broke") }.join()
            debug.launch { throw IOException("No space left on device") }.join()
            release.launch { throw IllegalStateException("an invariant broke") }.join()
            assertEquals(listOf("an invariant broke"), synchronized(crashes) { crashes.map { it.message } })
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
            debug.cancel()
            release.cancel()
            log.close()
        }
    }
}
