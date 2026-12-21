/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.model

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** M2-S6: the capture window, the trim, names and the stored PCM. */
class SoundTemplateRulesTest {
    private val r = SoundTemplateRules

    @Test
    fun theCaptureIsNineSecondsBeforeAndOneAfterThePosition() {
        assertEquals(CaptureWindow(51_000, 61_000), r.captureWindow(60_000, 3_600_000))
        assertEquals(CaptureWindow(51_000, 61_000), r.captureWindow(60_000, null))
    }

    @Test
    fun theCaptureMovesToFitInsideTheEpisode() {
        assertEquals("near the start", CaptureWindow(0, 10_000), r.captureWindow(3_000, 3_600_000))
        assertEquals("near the end", CaptureWindow(3_590_000, 3_600_000), r.captureWindow(3_599_800, 3_600_000))
        assertEquals("a position past the end counts as the end", CaptureWindow(3_590_000, 3_600_000), r.captureWindow(9_000_000, 3_600_000))
        assertEquals("negative", CaptureWindow(0, 10_000), r.captureWindow(-5, null))
        assertEquals("an episode shorter than 10 s gives what it has", CaptureWindow(0, 4_000), r.captureWindow(2_000, 4_000))
        assertNull("under a second: nothing to trim", r.captureWindow(200, 900))
    }

    @Test
    fun aTrimIsHeldToOneToFourSecondsInsideTheCapture() {
        assertEquals(CaptureWindow(2_000, 4_500), r.trim(2_000, 4_500, 10_000))
        assertEquals("reversed ends", CaptureWindow(2_000, 4_500), r.trim(4_500, 2_000, 10_000))
        assertEquals("longer than 4 s keeps its start", CaptureWindow(1_000, 5_000), r.trim(1_000, 9_000, 10_000))
        assertEquals("shorter than 1 s grows forwards", CaptureWindow(3_000, 4_000), r.trim(3_000, 3_200, 10_000))
        assertEquals("or backwards at the end", CaptureWindow(9_000, 10_000), r.trim(9_800, 10_000, 10_000))
        assertEquals("outside the capture", CaptureWindow(6_000, 10_000), r.trim(6_000, 40_000, 10_000))
        assertEquals(CaptureWindow(0, 1_000), r.trim(-500, 0, 10_000))
        assertNull(r.trim(0, 500, 900))
    }

    @Test
    fun namesAreCleanedAndCapped() {
        assertEquals("Mid-roll chime", r.cleanName("  Mid-roll\n\t chime  "))
        assertNull(r.cleanName("   "))
        assertNull(r.cleanName(null))
        assertEquals("invisible characters go", "ab", r.cleanName("a" + Char(0) + Char(0x202E) + "b" + Char(0x200B)))
        val bell = String(Character.toChars(0x1F514))
        val capped = r.cleanName(bell.repeat(100))!!
        assertEquals(SoundTemplateRules.MAX_NAME_CHARS, capped.codePointCount(0, capped.length))
        assertEquals("never a broken surrogate pair", bell.repeat(SoundTemplateRules.MAX_NAME_CHARS), capped)
        assertEquals("no space left at the cut", "x".repeat(59), r.cleanName("x".repeat(59) + " yy"))
    }

    @Test
    fun pcmRoundTripsAtSixteenBits() {
        val pcm = FloatArray(r.MIN_SAMPLES) { i -> ((i % 200) - 100) / 100f }
        val back = SoundPcm.decode(SoundPcm.encode(pcm))!!
        assertArrayEquals(pcm, back, 1f / 16_000)
        val clipped = SoundPcm.decode(SoundPcm.encode(FloatArray(r.MIN_SAMPLES) { if (it == 0) Float.NaN else 5f }))!!
        assertEquals(0f, clipped[0])
        assertEquals(32_767f / 32_768f, clipped[1])
    }

    @Test
    fun storedPcmThatCantBeASoundIsRefused() {
        assertNull(SoundPcm.decode(null))
        assertNull("odd size", SoundPcm.decode(ByteArray(r.MIN_SAMPLES * 2 + 1)))
        assertNull("under a second", SoundPcm.decode(ByteArray(r.MIN_SAMPLES * 2 - 2)))
        assertNull("over four seconds", SoundPcm.decode(ByteArray(r.MAX_SAMPLES * 2 + 2)))
        assertEquals(r.MAX_SAMPLES, SoundPcm.decode(ByteArray(r.MAX_SAMPLES * 2))!!.size)
    }

    @Test
    fun samplesAndMilliseconds() {
        assertEquals(16_000, r.msToSamples(1_000))
        assertEquals(64_000, r.MAX_SAMPLES)
        assertEquals(2_500L, r.samplesToMs(40_000))
    }
}
