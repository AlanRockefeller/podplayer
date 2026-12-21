/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.ui.player

import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalResources
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import us.dikarya.podplayer.R
import us.dikarya.podplayer.playback.PlaybackControls
import us.dikarya.podplayer.playback.SkipKind
import us.dikarya.podplayer.ui.browse.LocalSnackbars

/**
 * M2-S3: "Skipped intro · Undo" or "Skipped outro · Undo" (M2-S5: "Skipped 1:32 · Undo" for an ad break) on whatever screen is open, shown exactly while the
 * session offers it (its 10 s run on the session's clock, not a snackbar duration). Undo names the offer, so a late
 * tap can't undo a newer skip.
 */
@Composable
fun SkipUndoBar(playback: PlaybackControls) {
    val offer by playback.skipOffer.collectAsStateWithLifecycle()
    val snackbars = LocalSnackbars.current
    val resources = LocalResources.current
    // A new offer, or none, cancels the bar on screen.
    LaunchedEffect(offer, snackbars) {
        val shown = offer ?: return@LaunchedEffect
        val message = when (shown.kind) {
            SkipKind.Intro -> resources.getString(R.string.skipped_intro)
            SkipKind.Outro -> resources.getString(R.string.skipped_outro)
            // M2-S5: "Skipped 1:32", how much of the ad break was left out.
            SkipKind.Ad -> resources.getString(R.string.skipped_ad, clockText(shown.skippedMs))
        }
        val result = snackbars.showSnackbar(message = message, actionLabel = resources.getString(R.string.undo), duration = SnackbarDuration.Indefinite)
        if (result == SnackbarResult.ActionPerformed) playback.undoSkip(shown.serial)
    }
}
