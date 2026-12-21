/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.model

/**
 * A show's intro and outro skips (M2-S3): the first [introSeconds] and the last [outroSeconds] of each episode, 0 to
 * [MAX_SECONDS] each, 0 for none. Values are held to that range wherever they are used, because a restored backup
 * can hold anything.
 */
data class ShowSkips(val introSeconds: Int = 0, val outroSeconds: Int = 0) {
    fun normalized(): ShowSkips = ShowSkips(clampSeconds(introSeconds), clampSeconds(outroSeconds))

    val introMs: Long get() = clampSeconds(introSeconds) * 1000L
    val outroMs: Long get() = clampSeconds(outroSeconds) * 1000L

    companion object {
        const val MAX_SECONDS = 300

        fun clampSeconds(seconds: Int): Int = seconds.coerceIn(0, MAX_SECONDS)
    }
}

/** Where a show's skips apply in one episode of [lengthMs] (null or not positive: unknown). */
object SkipRules {
    /**
     * Where an episode that starts from the beginning starts instead, or null for no skip: the intro is off, or the
     * two windows overlap (or touch) in an episode of known length, which would leave nothing or real content out.
     * With no length known the intro is still skipped: there is nothing to check it against.
     */
    fun introEnd(skips: ShowSkips, lengthMs: Long?): Long? {
        val intro = skips.introMs
        if (intro <= 0 || overlap(skips, lengthMs)) return null
        return intro
    }

    /**
     * Where the outro starts (the episode counts as ended there), or null for no skip: the outro is off, the length
     * is unknown (a stream whose end isn't known has no outro to find), or the windows overlap.
     */
    fun outroStart(skips: ShowSkips, lengthMs: Long?): Long? {
        val outro = skips.outroMs
        val length = lengthMs?.takeIf { it > 0 } ?: return null
        if (outro <= 0 || overlap(skips, length)) return null
        return length - outro
    }

    private fun overlap(skips: ShowSkips, lengthMs: Long?): Boolean {
        val length = lengthMs?.takeIf { it > 0 } ?: return false
        return skips.introMs + skips.outroMs >= length
    }
}
