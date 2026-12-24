/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.ui.browse

import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalResources
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import us.dikarya.podplayer.R
import us.dikarya.podplayer.core.data.logs.AppLog

/**
 * Writes the owner started from a screen: a star, a queue change, a download, a setting (UI2-1). A view model's
 * scope has no exception handler, so a write that throws (storage full, WorkManager or DataStore failing) would end
 * the app (CLAUDE.md: bad input never crashes). Here it is logged by class name only, since its message could quote
 * a feed's address, and reported on [failures], which the screen shows as a plain message ([WriteFailureBar]).
 */
class WriteGuard(private val log: AppLog, private val tag: String) {
    private val failed = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** One item per failed write. */
    val failures: SharedFlow<Unit> = failed.asSharedFlow()

    /** [block] in [scope]; [what] names it in the log ("Star", "Queue change"). */
    fun launch(scope: CoroutineScope, what: String, block: suspend () -> Unit): Job = scope.launch { run(what, block) }

    /** [block] here; false when it threw (and was reported). Cancellation goes on as usual. */
    suspend fun run(what: String, block: suspend () -> Unit): Boolean = try {
        block()
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.w(tag, "$what failed: a write failed (${writeFailureName(e)})")
        failed.tryEmit(Unit)
        false
    }
}

/** Says "couldn't save" in [snackbars], by default the shell's, for each of [failures]. */
@Composable
fun WriteFailureBar(failures: Flow<Unit>, snackbars: SnackbarHostState = LocalSnackbars.current) {
    val resources = LocalResources.current
    LaunchedEffect(failures, snackbars) {
        failures.collect {
            snackbars.showSnackbar(resources.getString(R.string.write_failed), withDismissAction = true, duration = SnackbarDuration.Short)
        }
    }
}
