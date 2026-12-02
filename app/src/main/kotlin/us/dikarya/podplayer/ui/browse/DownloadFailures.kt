/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.ui.browse

import androidx.compose.material3.SnackbarDuration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalResources
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.flow
import us.dikarya.podplayer.R
import us.dikarya.podplayer.core.data.db.DownloadEvent

/** A download that failed: the episode's title (null when untitled) and the log's plain reason (already redacted). */
data class DownloadFailure(val episodeTitle: String?, val reason: String?)

/**
 * Downloads that fail at or after [since] (epoch ms), once each, oldest first. Found on the owner's phone
 * (2026-11-18): a refused download just went back to its Download button, the reason only in Settings › Logs.
 */
fun downloadFailures(deps: BrowseDeps, since: Long): Flow<DownloadFailure> = flow {
    val repos = deps.repositories() ?: return@flow
    val reported = HashSet<Long>()
    repos.logs.downloadLog(RECENT_ROWS).collect { rows ->
        for (row in rows.asReversed()) {
            if (row.event != DownloadEvent.Failed || row.at < since || !reported.add(row.id)) continue
            emit(DownloadFailure(repos.episodes.get(row.episodeId)?.title, row.message))
        }
    }
}

/** Download events a burst can add between two looks at the log; more than one refresh's auto-downloads add. */
private const val RECENT_ROWS = 50

/**
 * The one message for every failure the owner hasn't dismissed yet: the failure itself when there is one, else a
 * count that points at the log.
 */
internal fun failureMessage(unseen: List<DownloadFailure>, resources: android.content.res.Resources): String {
    if (unseen.size > 1) return resources.getQuantityString(R.plurals.downloads_failed_count, unseen.size, unseen.size)
    val failure = unseen.single()
    val title = failure.episodeTitle ?: resources.getString(R.string.untitled_episode)
    return failure.reason?.let { resources.getString(R.string.download_failed_because, title, it) }
        ?: resources.getString(R.string.download_failed, title)
}

/**
 * Shows downloads that fail for good while the app is open (a dropped transfer is retried and logged as
 * Interrupted, so it never shows here). Owner, 2026-12-01: the messages "can stack up, so the user has to close a
 * whole bunch of them". A new failure replaces the message on screen (collectLatest cancels its snackbar), which
 * then counts every failure not yet dismissed; dismissing or letting it time out starts the count again.
 */
@Composable
fun DownloadFailureBar(deps: BrowseDeps) {
    val snackbars = LocalSnackbars.current
    val resources = LocalResources.current
    val since = remember { System.currentTimeMillis() }
    LaunchedEffect(deps, snackbars) {
        val unseen = ArrayList<DownloadFailure>()
        downloadFailures(deps, since).collectLatest { failure ->
            unseen += failure
            snackbars.showSnackbar(message = failureMessage(unseen, resources), withDismissAction = true, duration = SnackbarDuration.Long)
            unseen.clear()
        }
    }
}
