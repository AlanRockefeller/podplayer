/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.data.db

import android.database.sqlite.SQLiteBlobTooBigException
import android.database.sqlite.SQLiteFullException
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import us.dikarya.podplayer.core.data.db.RowLimits.repairingReads

/**
 * DATA-1, CodeRabbit on PR 23: a library Flow that meets a row too big to read repairs it and reads again. A repair
 * that fails (storage full, say) must be tried again later, and a row that becomes too big after an earlier repair
 * must be repaired too, or the screen stays empty for the rest of the Flow's life. Virtual time: the pauses
 * between tries cost nothing.
 */
@RunWith(AndroidJUnit4::class)
class RepairingReadsTest {
    @Test
    fun aRepairThatFailedIsTriedAgain() = runTest {
        var rowFits = false
        var repairs = 0
        val reads = flow {
            if (!rowFits) throw SQLiteBlobTooBigException("row too big")
            emit("library")
        }
        val value = withTimeoutOrNull(10.minutes) {
            reads.repairingReads {
                repairs++
                if (repairs == 1) throw SQLiteFullException("storage full")
                rowFits = true
                1
            }.first()
        }
        assertEquals("library", value)
        assertEquals(2, repairs)
    }

    @Test
    fun aRowTooBigLaterInTheFlowIsRepairedToo() = runTest {
        val changes = MutableStateFlow(0)
        var oversized = 1
        var repairs = 0
        val reads = changes.map { change ->
            if (oversized > 0) throw SQLiteBlobTooBigException("row too big")
            change
        }
        val seen = mutableListOf<Int>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            reads.repairingReads { repairs++; oversized.also { oversized = 0 } }.toList(seen)
        }
        advanceTimeBy(1.minutes)
        assertEquals(listOf(0), seen)

        // A restore, say, brings another row too big to read.
        oversized = 1
        changes.value = 1
        advanceTimeBy(10.minutes)
        assertEquals(listOf(0, 1), seen)
        assertEquals(2, repairs)
    }

    @Test
    fun aRepairThatFindsNothingToCutWaitsBeforeTheNextTry() = runTest {
        var repairs = 0
        val reads = flow<String> { throw SQLiteBlobTooBigException("row too big") }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { reads.repairingReads { repairs++; 0 }.toList() }
        advanceTimeBy(10.minutes)
        assertTrue("$repairs repairs in ten minutes", repairs in 2..20)
    }
}
