/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.testing

/** Chapters JSON too big to commit or needing exact shapes (M2-S1), generated in code. */
object SyntheticChapters {
    /** A valid file with [count] chapters, one a minute. */
    fun entries(count: Int): ByteArray = buildString {
        append("{\"version\":\"1.2.0\",\"chapters\":[")
        for (i in 0 until count) {
            if (i > 0) append(',')
            append("{\"startTime\":").append(i * 60).append(",\"title\":\"Chapter ").append(i + 1).append("\"}")
        }
        append("]}")
    }.toByteArray()

    /** [depth] nested arrays inside the chapters array. */
    fun nested(depth: Int): ByteArray =
        ("{\"chapters\":" + "[".repeat(depth) + "]".repeat(depth) + "}").toByteArray()

    /** About [bytes] of zeros (0,0,0,...) in the chapters array: millions of values, no chapter. */
    fun zeros(bytes: Int): ByteArray = wrap(bytes, "0")

    /** About [bytes] of empty objects ({},{},...) in the chapters array. */
    fun emptyObjects(bytes: Int): ByteArray = wrap(bytes, "{}")

    private fun wrap(bytes: Int, item: String): ByteArray {
        val head = "{\"chapters\":["
        val count = (bytes - head.length - 2) / (item.length + 1)
        return buildString(bytes) {
            append(head)
            repeat(count) { i ->
                if (i > 0) append(',')
                append(item)
            }
            append("]}")
        }.toByteArray()
    }
}
