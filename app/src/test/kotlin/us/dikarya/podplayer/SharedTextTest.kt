/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer

import android.app.Application
import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class)
class SharedTextTest {
    private fun share(text: String) = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)

    @Test
    fun plainTextSharedInIsTaken() {
        assertEquals("Science Hour", sharedTextOf(share("Science Hour")))
        assertNull(sharedTextOf(share("   ")))
        assertNull(sharedTextOf(Intent(Intent.ACTION_SEND).setType("image/png").putExtra(Intent.EXTRA_TEXT, "x")))
        assertNull(sharedTextOf(Intent(Intent.ACTION_MAIN)))
        assertNull(sharedTextOf(null))
    }

    /**
     * SBX-2: a share that started Podplayer's task stays its base intent; reopening the app from Recents after Back
     * relaunches it with that intent and no saved state. That is not a new share, so the importer doesn't reopen.
     */
    @Test
    fun aShareReplayedFromRecentsIsNotTakenAgain() {
        assertNull(sharedTextOf(share("Science Hour").addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)))
    }
}
