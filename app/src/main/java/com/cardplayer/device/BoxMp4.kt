package com.cardplayer.device

import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile

/**
 * Puts an MP4 sound file's list of contents ("moov") in front of the sound itself ("mdat").
 *
 * Android writes the list last, since it only knows it once all the sound is written. The box plays a piece
 * straight from the phone as it comes in: with the list in front it can start at the first bytes, with no
 * jumping to the far end of the file to find it first.
 *
 * Moving the list moves the sound further down the file, and the list says where in the file each stretch of
 * sound lies (its "stco" / "co64" tables), so those places are all moved on by the list's own length.
 */
object BoxMp4 {
    private class Box(val type: String, val at: Long, val length: Long)

    /** The lists inside "moov" that lead down to the tables of places. */
    private val holders = setOf("trak", "mdia", "minf", "stbl")
    /** A list of contents longer than this is not one of ours (a ten-hour piece has one of a few megabytes). */
    private const val MAX_MOOV = 64L * 1024 * 1024

    /**
     * Writes the MP4 file [from] to the new file [to] with its list of contents in front. False = it is in front
     * already and nothing was written. Throws IOException when the file is not laid out the way this understands;
     * [from] is never changed.
     */
    fun moovFirst(from: File, to: File): Boolean {
        RandomAccessFile(from, "r").use { file ->
            val size = file.length()
            val boxes = mutableListOf<Box>()
            var at = 0L
            while (at + 8 <= size) {
                file.seek(at)
                var length = file.readInt().toLong() and 0xFFFFFFFFL
                val type = ByteArray(4).also(file::readFully).toString(Charsets.ISO_8859_1)
                var head = 8
                if (length == 1L) {  // (a length too big for four bytes follows in eight)
                    length = file.readLong()
                    head = 16
                } else if (length == 0L) {  // (to the end of the file)
                    length = size - at
                }
                if (length < head || at + length > size) throw IOException("not an MP4 file this can read")
                if (type == "moov" && head != 8) throw IOException("its list of contents is too long")
                boxes += Box(type, at, length)
                at += length
            }
            val first = boxes.firstOrNull()?.takeIf { it.type == "ftyp" } ?: throw IOException("not an MP4 file")
            val moov = boxes.singleOrNull { it.type == "moov" } ?: throw IOException("no list of contents in it")
            val sound = boxes.filter { it.type == "mdat" }
            if (sound.isEmpty()) throw IOException("no sound in it")
            if (sound.all { it.at > moov.at }) return false
            // (Sound on both sides of the list would need some places moved and others not: Android never writes that.)
            if (sound.any { it.at > moov.at } || moov.length > MAX_MOOV) throw IOException("not laid out the way Android writes it")

            val list = ByteArray(moov.length.toInt())
            file.seek(moov.at)
            file.readFully(list)
            moveOn(list, 8, list.size, moov.length)
            to.outputStream().buffered(64 * 1024).use { out ->
                copy(file, first, out)
                out.write(list)
                for (box in boxes) if (box !== first && box !== moov) copy(file, box, out)
            }
            return true
        }
    }

    /** Adds [by] to every place in the tables found between [from] and [until] of the list of contents [list]. */
    private fun moveOn(list: ByteArray, from: Int, until: Int, by: Long) {
        var at = from
        while (at + 8 <= until) {
            val length = int(list, at)
            val type = String(list, at + 4, 4, Charsets.ISO_8859_1)
            if (length < 8 || length > until - at) throw IOException("a broken list of contents")
            when (type) {
                in holders -> moveOn(list, at + 8, at + length.toInt(), by)
                "stco", "co64" -> {
                    val wide = type == "co64"
                    val count = int(list, at + 12)
                    var entry = at + 16
                    if (count < 0 || 16 + count * (if (wide) 8 else 4) > length) throw IOException("a broken list of contents")
                    repeat(count.toInt()) {
                        if (wide) {
                            val place = (int(list, entry) shl 32 or int(list, entry + 4)) + by
                            put(list, entry, place ushr 32)
                            put(list, entry + 4, place and 0xFFFFFFFFL)
                            entry += 8
                        } else {
                            val place = int(list, entry) + by
                            if (place > 0xFFFFFFFFL) throw IOException("the file is too big to rearrange")
                            put(list, entry, place)
                            entry += 4
                        }
                    }
                }
            }
            at += length.toInt()
        }
    }

    /** Four bytes of [bytes] at [at] as a number that is never negative. */
    private fun int(bytes: ByteArray, at: Int): Long =
        (bytes[at].toLong() and 0xFF shl 24) or (bytes[at + 1].toLong() and 0xFF shl 16) or (bytes[at + 2].toLong() and 0xFF shl 8) or (bytes[at + 3].toLong() and 0xFF)

    private fun put(bytes: ByteArray, at: Int, value: Long) {
        bytes[at] = (value ushr 24).toByte()
        bytes[at + 1] = (value ushr 16).toByte()
        bytes[at + 2] = (value ushr 8).toByte()
        bytes[at + 3] = value.toByte()
    }

    private fun copy(file: RandomAccessFile, box: Box, out: OutputStream) {
        val buffer = ByteArray(64 * 1024)
        var left = box.length
        file.seek(box.at)
        while (left > 0) {
            val n = file.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
            if (n < 0) throw IOException("the file ended early")
            out.write(buffer, 0, n)
            left -= n
        }
    }
}
