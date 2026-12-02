/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.ui.browse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The download ring's fill (owner, 2026-12-01: "make sure the icons that show how much has downloaded are accurate"). */
class DownloadFractionTest {
    @Test
    fun theRingIsTheShareOfBytesOnThePhone() {
        assertEquals(0f, downloadFraction(0, 1_000)!!, 0f)
        assertEquals(0.25f, downloadFraction(250, 1_000)!!, 0.0001f)
        assertEquals(1f, downloadFraction(1_000, 1_000)!!, 0f)
    }

    @Test
    fun anUnknownSizeHasNoFillSoTheRingSpins() {
        assertNull(downloadFraction(500, null))
        assertNull(downloadFraction(500, 0))
        assertNull(downloadFraction(null, 1_000))
    }

    @Test
    fun moreBytesThanAnnouncedStopsAtFull() {
        // Dynamic ad insertion can make the file longer than the length first announced (SPEC §9).
        assertEquals(1f, downloadFraction(1_200, 1_000)!!, 0f)
    }

    @Test
    fun largeFilesKeepTheirPrecision() {
        val gib = 1L shl 30
        assertEquals(0.5f, downloadFraction(gib, 2 * gib)!!, 0.0001f)
    }
}
