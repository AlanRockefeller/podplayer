/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer

import android.content.Intent
import us.dikarya.podplayer.ui.discover.importlist.ImportLines

/**
 * A list of shows shared in from another app (SPEC §12), or null. Untrusted text: only plain text is taken, cut just
 * past the importer's limit so it can still say "too much", and nothing happens until the owner confirms.
 *
 * A share that started Podplayer's task stays that task's base intent, so reopening the app from Recents after Back
 * relaunches it with the same intent and no saved state (SBX-2). That is no new share and is ignored.
 */
internal fun sharedTextOf(intent: Intent?): String? {
    if (intent?.action != Intent.ACTION_SEND || intent.type?.startsWith("text/") != true) return null
    if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return null
    val text = try {
        intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.let { it.subSequence(0, minOf(it.length, ImportLines.MAX_CHARS + 1)).toString() }
    } catch (_: RuntimeException) {
        // A malformed extra from the sending app (BadParcelableException and friends).
        null
    }
    return text?.takeIf { it.isNotBlank() }
}
