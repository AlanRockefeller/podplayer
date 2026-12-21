/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.jobs.audio

import android.os.Process
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher

/**
 * The one thread background decoding runs on (loudness, M2-S2; sound matching, M2-S6), at background priority: two
 * decodes never run side by side, and playback and the screens keep the CPU.
 */
internal object AudioThread {
    val dispatcher: CoroutineDispatcher by lazy {
        Executors.newSingleThreadExecutor { runnable ->
            Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                runnable.run()
            }, "audio-analysis").apply { isDaemon = true }
        }.asCoroutineDispatcher()
    }
}
