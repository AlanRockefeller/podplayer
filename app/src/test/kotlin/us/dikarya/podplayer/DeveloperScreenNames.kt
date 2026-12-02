/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer

/** What the Developer screen consists of, for the debug/release twin tests. */
internal object DeveloperScreenNames {
    val CLASSES = listOf(
        "us.dikarya.podplayer.dev.DeveloperScreenKt",
        "us.dikarya.podplayer.dev.DeveloperPlayerKt",
        "us.dikarya.podplayer.dev.BufferStatsPanelKt",
    )
    const val STRING_PREFIX = "dev_"
}
