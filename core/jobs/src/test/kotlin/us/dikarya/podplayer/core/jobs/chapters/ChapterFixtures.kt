/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.jobs.chapters

import java.io.ByteArrayOutputStream

/** ID3v2.4 tags with chapters, built in code (no binary committed). Prepend one to [us.dikarya.podplayer.core.jobs.TestAudio.mp3]. */
internal object TestId3 {
    class Chap(
        val id: String,
        val startMs: Int,
        val endMs: Int,
        val title: String? = null,
        val url: String? = null,
        val pictureBytes: Int = 0,
    )

    class Toc(val id: String, val children: List<String>, val root: Boolean = true)

    fun tag(chapters: List<Chap>, tocs: List<Toc> = emptyList(), declaredSize: Int? = null): ByteArray {
        val frames = ByteArrayOutputStream()
        for (toc in tocs) frames.write(ctoc(toc))
        for (chapter in chapters) frames.write(chap(chapter))
        val body = frames.toByteArray()
        val out = ByteArrayOutputStream()
        out.write("ID3".toByteArray())
        out.write(byteArrayOf(4, 0, 0))
        out.write(syncsafe(declaredSize ?: body.size))
        out.write(body)
        return out.toByteArray()
    }

    private fun chap(c: Chap): ByteArray {
        val body = ByteArrayOutputStream()
        body.write(c.id.toByteArray(Charsets.ISO_8859_1))
        body.write(0)
        body.write(int32(c.startMs))
        body.write(int32(c.endMs))
        body.write(int32(-1))
        body.write(int32(-1))
        c.title?.let { body.write(frame("TIT2", byteArrayOf(3) + it.toByteArray(Charsets.UTF_8))) }
        c.url?.let { body.write(frame("WXXX", byteArrayOf(0, 0) + it.toByteArray(Charsets.ISO_8859_1))) }
        if (c.pictureBytes > 0) {
            body.write(frame("APIC", byteArrayOf(0) + "image/jpeg".toByteArray() + byteArrayOf(0, 3, 0) + ByteArray(c.pictureBytes) { 0x55 }))
        }
        return frame("CHAP", body.toByteArray())
    }

    private fun ctoc(t: Toc): ByteArray {
        val body = ByteArrayOutputStream()
        body.write(t.id.toByteArray(Charsets.ISO_8859_1))
        body.write(0)
        // Bit 1: top-level; bit 0: ordered.
        body.write(if (t.root) 0x03 else 0x01)
        body.write(t.children.size)
        for (child in t.children) {
            body.write(child.toByteArray(Charsets.ISO_8859_1))
            body.write(0)
        }
        return frame("CTOC", body.toByteArray())
    }

    /**
     * A tag of [levels] `CHAP` frames, each inside the one before, each from 0 to 1,000 ms (so Media3 decodes the frames
     * inside every one, calling itself). Written outside in, each frame's size known in advance. [major] 3 uses plain
     * frame sizes; [tagFlags] 0x80 marks a v2.3 tag unsynchronised as a whole (with no 0xFF byte, it reads the same).
     */
    fun nested(levels: Int, major: Int = 4, tagFlags: Int = 0): ByteArray {
        val each = 10 + 2 + 16
        val out = ByteArray(10 + levels * each)
        "ID3".toByteArray().copyInto(out)
        out[3] = major.toByte()
        out[5] = tagFlags.toByte()
        syncsafe(levels * each).copyInto(out, 6)
        for (level in 0 until levels) {
            val at = 10 + level * each
            val body = (levels - level) * each - 10
            "CHAP".toByteArray(Charsets.ISO_8859_1).copyInto(out, at)
            (if (major == 4) syncsafe(body) else int32(body)).copyInto(out, at + 4)
            // Flags 0; element id "n" and its zero byte; start 0; end 1,000; offsets 0.
            out[at + 10] = 'n'.code.toByte()
            int32(1_000).copyInto(out, at + 16)
        }
        return out
    }

    private fun frame(id: String, body: ByteArray): ByteArray =
        id.toByteArray(Charsets.ISO_8859_1) + syncsafe(body.size) + byteArrayOf(0, 0) + body

    private fun syncsafe(n: Int): ByteArray = byteArrayOf(
        (n ushr 21 and 0x7F).toByte(),
        (n ushr 14 and 0x7F).toByte(),
        (n ushr 7 and 0x7F).toByte(),
        (n and 0x7F).toByte(),
    )

    private fun int32(n: Int): ByteArray = byteArrayOf((n ushr 24).toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte())
}

/**
 * ADTS AAC built in code: [frames] AAC LC frames (44.1 kHz, stereo) of filler, nothing decoded. Prepend a
 * [TestId3.tag]: Media3's ADTS reader hands an ID3 tag to a metadata track's samples, not to the audio format.
 */
internal object TestAdts {
    private const val FRAME_BYTES = 107

    fun aac(frames: Int): ByteArray {
        val frame = ByteArray(FRAME_BYTES).also {
            it[0] = 0xFF.toByte()
            // MPEG-4, layer 0, no CRC.
            it[1] = 0xF1.toByte()
            // Profile AAC LC, 44.1 kHz, channel configuration 2 (its high bit is 0).
            it[2] = 0x50
            it[3] = (0x80 or (FRAME_BYTES ushr 11 and 0x03)).toByte()
            it[4] = (FRAME_BYTES ushr 3 and 0xFF).toByte()
            it[5] = ((FRAME_BYTES and 0x07) shl 5 or 0x1F).toByte()
            it[6] = 0xFC.toByte()
        }
        return ByteArray(frames * FRAME_BYTES).also { out -> repeat(frames) { frame.copyInto(out, it * FRAME_BYTES) } }
    }
}

/**
 * A minimal M4A built in code: one AAC track (its frames are filler; nothing is decoded), and chapters as a
 * QuickTime chapter track (a `text` track the audio track names in `tref/chap`), as Nero `chpl` in `moov/udta`, or both.
 */
internal object TestMp4 {
    class Mark(val startMs: Long, val title: String)

    private const val AUDIO_SAMPLES = 200
    private const val AUDIO_SAMPLE_BYTES = 12
    private const val AUDIO_TIMESCALE = 44_100
    private const val AUDIO_DELTA = 1_024

    fun m4a(chapterTrack: List<Mark>? = null, nero: List<Mark>? = null): ByteArray {
        val durationMs = AUDIO_SAMPLES.toLong() * AUDIO_DELTA * 1000 / AUDIO_TIMESCALE
        val texts = chapterTrack?.map { textSample(it.title) }.orEmpty()
        val ftyp = box("ftyp", ascii("M4A ") + u32(0) + ascii("M4A ") + ascii("mp42") + ascii("isom"))
        fun moov(audioOffset: Int, textOffset: Int): ByteArray {
            val children = ByteArrayOutputStream()
            children.write(mvhd(durationMs, nextTrack = 3))
            children.write(audioTrak(durationMs, audioOffset, chapterTrackId = if (chapterTrack != null) 2 else null))
            if (chapterTrack != null) children.write(textTrak(chapterTrack, durationMs, texts, textOffset))
            if (nero != null) children.write(box("udta", chpl(nero)))
            return box("moov", children.toByteArray())
        }
        val moovSize = moov(0, 0).size
        val audioOffset = ftyp.size + moovSize + 8
        val textOffset = audioOffset + AUDIO_SAMPLES * AUDIO_SAMPLE_BYTES
        val mdat = ByteArrayOutputStream()
        mdat.write(ByteArray(AUDIO_SAMPLES * AUDIO_SAMPLE_BYTES) { 0x21 })
        texts.forEach(mdat::write)
        return ftyp + moov(audioOffset, textOffset) + box("mdat", mdat.toByteArray())
    }

    private fun textSample(title: String): ByteArray {
        val utf8 = title.toByteArray(Charsets.UTF_8)
        return u16(utf8.size) + utf8
    }

    private fun mvhd(durationMs: Long, nextTrack: Int): ByteArray {
        val matrix = u32(0x00010000) + u32(0) + u32(0) + u32(0) + u32(0x00010000) + u32(0) + u32(0) + u32(0) + u32(0x40000000)
        return fullBox(
            "mvhd",
            u32(0) + u32(0) + u32(1000) + u32(durationMs.toInt()) + u32(0x00010000) + u16(0x0100) + ByteArray(10) + matrix +
                ByteArray(24) + u32(nextTrack),
        )
    }

    private fun tkhd(id: Int, durationMs: Long): ByteArray {
        val matrix = u32(0x00010000) + u32(0) + u32(0) + u32(0) + u32(0x00010000) + u32(0) + u32(0) + u32(0) + u32(0x40000000)
        return fullBox(
            "tkhd",
            u32(0) + u32(0) + u32(id) + u32(0) + u32(durationMs.toInt()) + ByteArray(8) + u16(0) + u16(0) + u16(0x0100) + u16(0) +
                matrix + u32(0) + u32(0),
            flags = 7,
        )
    }

    private fun mdhd(timescale: Int, duration: Long): ByteArray =
        fullBox("mdhd", u32(0) + u32(0) + u32(timescale) + u32(duration.toInt()) + u16(0x55C4) + u16(0))

    private fun hdlr(type: String): ByteArray = fullBox("hdlr", u32(0) + ascii(type) + ByteArray(12) + byteArrayOf(0))

    private fun dinf(): ByteArray = box("dinf", fullBox("dref", u32(1) + fullBox("url ", ByteArray(0), flags = 1)))

    private fun stbl(entry: ByteArray, durations: List<Int>, sizes: List<Int>, offset: Int): ByteArray {
        val stts = fullBox("stts", u32(durations.size) + durations.flatMap { (u32(1) + u32(it)).toList() }.toByteArray())
        val stsc = fullBox("stsc", u32(1) + u32(1) + u32(sizes.size) + u32(1))
        val stsz = fullBox("stsz", u32(0) + u32(sizes.size) + sizes.flatMap { u32(it).toList() }.toByteArray())
        val stco = fullBox("stco", u32(1) + u32(offset))
        return box("stbl", fullBox("stsd", u32(1) + entry) + stts + stsc + stsz + stco)
    }

    private fun audioTrak(durationMs: Long, offset: Int, chapterTrackId: Int?): ByteArray {
        val esds = fullBox(
            "esds",
            byteArrayOf(0x03, 25, 0, 0, 0) +
                byteArrayOf(0x04, 17, 0x40, 0x15, 0, 0, 0) + u32(128_000) + u32(128_000) +
                byteArrayOf(0x05, 2, 0x12, 0x10) +
                byteArrayOf(0x06, 1, 0x02),
        )
        val mp4a = box(
            "mp4a",
            ByteArray(6) + u16(1) + u16(0) + u16(0) + u32(0) + u16(2) + u16(16) + u16(0) + u16(0) + u32(AUDIO_TIMESCALE shl 16) + esds,
        )
        val stbl = stbl(mp4a, List(AUDIO_SAMPLES) { AUDIO_DELTA }, List(AUDIO_SAMPLES) { AUDIO_SAMPLE_BYTES }, offset)
        val minf = box("minf", fullBox("smhd", u32(0)) + dinf() + stbl)
        val mdia = box("mdia", mdhd(AUDIO_TIMESCALE, AUDIO_SAMPLES.toLong() * AUDIO_DELTA) + hdlr("soun") + minf)
        val tref = chapterTrackId?.let { box("tref", box("chap", u32(it))) } ?: ByteArray(0)
        return box("trak", tkhd(1, durationMs) + tref + mdia)
    }

    private fun textTrak(marks: List<Mark>, durationMs: Long, samples: List<ByteArray>, offset: Int): ByteArray {
        val starts = marks.map { it.startMs } + durationMs
        val durations = starts.zipWithNext { a, b -> (b - a).toInt() }
        val text = box("text", ByteArray(6) + u16(1) + ByteArray(43) + byteArrayOf(0))
        val stbl = stbl(text, durations, samples.map { it.size }, offset)
        val minf = box("minf", fullBox("nmhd", ByteArray(0)) + dinf() + stbl)
        val mdia = box("mdia", mdhd(1000, durationMs) + hdlr("text") + minf)
        return box("trak", tkhd(2, durationMs) + mdia)
    }

    private fun chpl(marks: List<Mark>): ByteArray {
        val body = ByteArrayOutputStream()
        body.write(byteArrayOf(1, 0, 0, 0, 0))
        body.write(u32(marks.size))
        for (mark in marks) {
            body.write(u64(mark.startMs * 10_000))
            val title = mark.title.toByteArray(Charsets.UTF_8)
            body.write(title.size)
            body.write(title)
        }
        return box("chpl", body.toByteArray())
    }

    private fun box(type: String, payload: ByteArray): ByteArray = u32(8 + payload.size) + ascii(type) + payload

    private fun fullBox(type: String, payload: ByteArray, version: Int = 0, flags: Int = 0): ByteArray =
        box(type, byteArrayOf(version.toByte(), (flags ushr 16).toByte(), (flags ushr 8).toByte(), flags.toByte()) + payload)

    private fun ascii(s: String) = s.toByteArray(Charsets.US_ASCII)

    private fun u16(v: Int) = byteArrayOf((v ushr 8).toByte(), v.toByte())

    private fun u32(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())

    private fun u64(v: Long) = u32((v ushr 32).toInt()) + u32(v.toInt())
}
