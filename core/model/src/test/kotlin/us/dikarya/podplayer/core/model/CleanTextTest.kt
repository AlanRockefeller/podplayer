/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** M2-S7: feed-supplied labels (funding titles) shown as plain one-line text. */
class CleanTextTest {
    @Test
    fun controlDirectionAndZeroWidthCharactersAreRemoved() {
        val raw = "Sup\u0000port\u202E us\u200B on\u0007 Acme"
        assertEquals("Support us on Acme", CleanText.label(raw, 80))
    }

    @Test
    fun whiteSpaceRunsAndLineBreaksBecomeOneSpace() {
        assertEquals("Become a member", CleanText.label("  Become\n\t a \u00A0 member  ", 80))
    }

    @Test
    fun aLabelIsCappedWithoutSplittingAnEmoji() {
        val raw = "a".repeat(9) + "\uD83D\uDE00" + "b".repeat(20)
        assertEquals("a".repeat(9) + "\uD83D\uDE00", CleanText.label(raw, 10))
    }

    @Test
    fun blankOrNothingIsNull() {
        assertNull(CleanText.label(null, 80))
        assertNull(CleanText.label(" \u200B\n ", 80))
    }
}
