package com.cardplayer.device

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * What decides and plans the making-smaller of audiobooks for the speaker box: [BoxShrink], [BoxShrinkIndex],
 * [BoxSplit.plan] and [BoxMp4]. (The playing of sound into a smaller file itself, BoxTranscode, is Android's
 * machinery and only runs on a phone.)
 */
class BoxShrinkTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val mb = 1024L * 1024
    private val hour = 60 * 60_000L

    // ---------------------------------------------------------------- deciding

    @Test
    fun `only big spoken files are made smaller`() {
        // A 1 GB, ten-hour audiobook (about 230 kbit/s).
        assertTrue(BoxShrink.wanted(spoken = true, bytes = 1024 * mb, durationMs = 10 * hour))
        // The same file on a card that was never marked as an audiobook: its length gives it away.
        assertTrue(BoxShrink.wanted(spoken = false, bytes = 1024 * mb, durationMs = 10 * hour))
        // A short audiobook at music's quality is worth it too.
        assertTrue(BoxShrink.wanted(spoken = true, bytes = 40 * mb, durationMs = hour))
        // Already small: ten hours at 32 kbit/s, and at 48.
        assertFalse(BoxShrink.wanted(spoken = true, bytes = 144 * mb, durationMs = 10 * hour))
        assertFalse(BoxShrink.wanted(spoken = true, bytes = 10 * hour / 1000 * 6000, durationMs = 10 * hour))
        // Music is left alone: a song, and an album in one big file.
        assertFalse(BoxShrink.wanted(spoken = false, bytes = 8 * mb, durationMs = 4 * 60_000))
        assertFalse(BoxShrink.wanted(spoken = false, bytes = 150 * mb, durationMs = 70 * 60_000))
        // A length the phone could not tell.
        assertFalse(BoxShrink.wanted(spoken = true, bytes = 1024 * mb, durationMs = 0))
    }

    @Test
    fun `the new sample rate`() {
        assertEquals(2, BoxShrink.divisor(44100))  // -> 22.05 kHz
        assertEquals(2, BoxShrink.divisor(48000))  // -> 24 kHz
        assertEquals(4, BoxShrink.divisor(96000))
        assertEquals(1, BoxShrink.divisor(22050))
        assertEquals(1, BoxShrink.divisor(32000))
        assertNull(BoxShrink.divisor(64000))  // (a third of it is no rate AAC has)
        assertNull(BoxShrink.divisor(0))
    }

    @Test
    fun `only the samples inside the piece are kept`() {
        // 1000 samples a second: one every 1000 microseconds. The piece is 2.0 s - 3.0 s.
        assertEquals(500 to 500, BoxShrink.keep(atUs = 1_000_000, frames = 500, rate = 1000, startUs = 2_000_000, endUs = 3_000_000))
        assertEquals(100 to 500, BoxShrink.keep(atUs = 1_900_000, frames = 500, rate = 1000, startUs = 2_000_000, endUs = 3_000_000))
        assertEquals(0 to 500, BoxShrink.keep(atUs = 2_200_000, frames = 500, rate = 1000, startUs = 2_000_000, endUs = 3_000_000))
        assertEquals(0 to 200, BoxShrink.keep(atUs = 2_800_000, frames = 500, rate = 1000, startUs = 2_000_000, endUs = 3_000_000))
        assertEquals(0 to 0, BoxShrink.keep(atUs = 3_000_000, frames = 500, rate = 1000, startUs = 2_000_000, endUs = 3_000_000))
        // (A sample that falls between two microseconds: the first one at or after the start is the first kept.)
        assertEquals(1 to 3, BoxShrink.keep(atUs = 1_999_500, frames = 3, rate = 1000, startUs = 2_000_000, endUs = 3_000_000))
    }

    @Test
    fun `a ten-hour book comes to about 150 MB`() {
        val all = (0 until 60).sumOf { BoxShrink.estimate(10 * 60_000L) }
        assertTrue("$all", all in 140 * mb..155 * mb)
    }

    // ---------------------------------------------------------------- the sound

    private fun tone(frames: Int, channels: Int, cyclesPerSample: Double, loud: Int = 10_000) =
        ShortArray(frames * channels) { (loud * sin(2 * PI * cyclesPerSample * (it / channels))).toInt().toShort() }

    private fun loudness(samples: ShortArray, skip: Int = 100): Double =
        sqrt(samples.drop(skip).sumOf { it.toDouble() * it } / (samples.size - skip))

    @Test
    fun `two channels become one and every second sample is kept`() {
        val down = BoxShrink.Downsampler(channels = 2, factor = 2)
        // Left 3000 and right 1000 all along: 2000 in the middle.
        val pcm = ShortArray(2 * 4000) { if (it % 2 == 0) 3000 else 1000 }
        val out = down.feed(pcm, 0, 4000)
        assertTrue("${out.size}", out.size in 1970..2000)
        assertTrue(out.all { abs(it - 2000) <= 1 })
    }

    @Test
    fun `sound comes out the same however it is fed`() {
        val pcm = tone(frames = 5000, channels = 1, cyclesPerSample = 0.01)
        val whole = BoxShrink.Downsampler(1, 2).feed(pcm, 0, 5000)
        val down = BoxShrink.Downsampler(1, 2)
        val inBits = (down.feed(pcm, 0, 7) + down.feed(pcm, 7, 1000) + down.feed(pcm, 1000, 1001) + down.feed(pcm, 1001, 5000))
        assertArrayEquals(whole, inBits)
        // (And with nothing left out: the same samples, just mixed.)
        assertArrayEquals(pcm, BoxShrink.Downsampler(1, 1).feed(pcm, 0, 5000))
    }

    @Test
    fun `a voice passes and what is too high for the new rate does not`() {
        // 441 Hz at 44.1 kHz: untouched (a sine of height 10000 is about 7071 loud).
        val low = BoxShrink.Downsampler(1, 2).feed(tone(8000, 1, 0.01), 0, 8000)
        assertEquals(7071.0, loudness(low), 150.0)
        // 17.6 kHz, which 22.05 kHz can't carry: all but gone.
        val high = BoxShrink.Downsampler(1, 2).feed(tone(8000, 1, 0.4), 0, 8000)
        assertTrue("${loudness(high)}", loudness(high) < 100)
    }

    // ---------------------------------------------------------------- where a book is cut

    @Test
    fun `a book is cut at its chapters`() {
        val parts = BoxSplit.plan("Book", 100 * 60_000L, listOf(30 * 60_000L to "Two", 5_000L to "One", 60 * 60_000L to "", 200 * 60_000L to "past the end"))!!
        // (What comes before the first chapter is a piece of its own; a chapter with no name gets the book's.)
        assertEquals(listOf("Book", "One", "Two", "Book · 4"), parts.map { it.title })
        assertEquals(listOf(0L, 5_000L, 30 * 60_000L, 60 * 60_000L), parts.map { it.startMs })
        assertEquals(listOf(5_000L, 30 * 60_000L, 60 * 60_000L, 100 * 60_000L), parts.map { it.endMs })
    }

    @Test
    fun `a book with no chapters is cut every ten minutes`() {
        val parts = BoxSplit.plan("Book", 25 * 60_000L, emptyList())!!
        assertEquals(listOf("Book · 1", "Book · 2", "Book · 3"), parts.map { it.title })
        assertEquals(25 * 60_000L, parts.last().endMs)
        assertNull(BoxSplit.plan("Short", 9 * 60_000L, emptyList()))
    }

    // ---------------------------------------------------------------- the pieces of one book

    private val made = mutableListOf<Long>()
    private val parts = (0 until 5).map { BoxSplit.Part(it * 600_000L, (it + 1) * 600_000L, "Part ${it + 1}") }

    /** Stands in for the phone's encoder: a piece is as many bytes as the second it starts at, plus 100. */
    private fun encode(part: BoxSplit.Part, file: File, wanted: () -> Boolean) {
        if (!wanted()) throw BoxShrink.Stopped()
        made += part.startMs
        file.writeBytes(ByteArray((part.startMs / 1000 + 100).toInt()))
    }

    private fun pieces(
        index: BoxShrinkIndex? = null,
        ahead: Int = 0,
        later: (() -> Unit) -> Unit = { it() },
        shrink: (BoxSplit.Part, File, () -> Boolean) -> Unit = ::encode,
        plain: ((BoxSplit.Part, File) -> Unit)? = null
    ) = BoxShrink.Pieces(parts, File(temp.root, "small"), index, "book", ahead, later, shrink, plain)

    @Test
    fun `a piece is only made when it is asked for`() {
        val tracks = pieces().tracks
        assertEquals(listOf("Part 1", "Part 2", "Part 3", "Part 4", "Part 5"), tracks.map { it.title })
        assertTrue(tracks.all { it.extension == "m4a" && it.estimate > 2 * mb })
        assertTrue(made.isEmpty())

        assertEquals(700L, tracks[1].length)
        assertEquals(700, tracks[1].open().use { it.readBytes() }.size)
        assertEquals(listOf(600_000L), made)

        // Sent: its file goes. Asked for again all the same (the box wants to play it), it is made again.
        tracks[1].release()
        assertTrue(File(temp.root, "small").list().orEmpty().isEmpty())
        assertEquals(700, tracks[1].open().use { it.readBytes() }.size)
        assertEquals(listOf(600_000L, 600_000L), made)
    }

    @Test
    fun `the next pieces are made ahead of the one asked for`() {
        val tracks = pieces(ahead = 2).tracks
        tracks[0].length
        assertEquals(setOf(0L, 600_000L, 1_200_000L), made.toSet())
        // The ones that are there are not made again, the ones that were sent neither.
        tracks[0].release()
        tracks[1].length
        assertEquals(setOf(0L, 600_000L, 1_200_000L, 1_800_000L), made.toSet())
        assertEquals(4, made.size)
        // Nothing is asked for beyond the last one.
        tracks[4].length
        assertEquals(5, made.size)
    }

    @Test
    fun `when the send is over nothing more is made ahead of time`() {
        val waiting = mutableListOf<() -> Unit>()
        val book = pieces(ahead = 2, later = { waiting += it })
        book.tracks[0].length
        assertEquals(2, waiting.size)
        book.stop()
        waiting.forEach { it() }
        assertEquals(listOf(0L), made)
        // (A piece that is asked for is still made: stopping is not breaking.)
        assertEquals(700L, book.tracks[1].length)
    }

    @Test
    fun `the first piece is started on at once, unless it has been made before`() {
        val index = BoxShrinkIndex(File(temp.root, "sizes.json"))
        pieces(index).warmUp()
        assertEquals(listOf(0L), made)
        pieces(index).warmUp()
        assertEquals(listOf(0L), made)
    }

    @Test
    fun `a piece that can't be made smaller goes as it is`() {
        val index = BoxShrinkIndex(File(temp.root, "sizes.json"))
        val tracks = pieces(
            index,
            shrink = { part, file, wanted -> if (part.startMs == 600_000L) throw IllegalStateException("codec") else encode(part, file, wanted) },
            plain = { _, file -> file.writeBytes(ByteArray(9000)) }
        ).tracks
        assertEquals(100L, tracks[0].length)
        assertEquals(9000L, tracks[1].length)
        // (Its size is not remembered as that of a small piece.)
        assertEquals(100L, tracks[0].remembered())
        assertNull(tracks[1].remembered())
    }

    @Test
    fun `with no other way a piece that fails says so`() {
        val tracks = pieces(shrink = { _, _, _ -> throw IllegalStateException("codec") }).tracks
        assertThrows(IOException::class.java) { tracks[0].length }
        assertTrue(File(temp.root, "small").list().orEmpty().isEmpty())
    }

    @Test
    fun `sizes are remembered for the next send`() {
        val file = File(temp.root, "sizes.json")
        val first = pieces(BoxShrinkIndex(file)).tracks
        assertNull(first[2].remembered())
        assertEquals(1300L, first[2].length)

        // Another day (the file is read anew): the size is known without making the piece.
        made.clear()
        val again = pieces(BoxShrinkIndex(file)).tracks
        assertEquals(1300L, again[2].remembered())
        assertEquals(1300L, again[2].estimate)
        assertNull(again[3].remembered())
        assertTrue(made.isEmpty())
    }

    @Test
    fun `only the last books' sizes are kept`() {
        val file = File(temp.root, "sizes.json")
        val index = BoxShrinkIndex(file)
        for (book in 1..31) index.put("book $book", "0-1000", book.toLong())
        index.put("book 2", "1000-2000", 5)
        index.put("book 32", "0-1000", 32)
        val read = BoxShrinkIndex(file)
        assertNull(read.sizeOf("book 1", "0-1000"))
        assertNull(read.sizeOf("book 3", "0-1000"))  // (book 2 was worked on since, so 3 went before it)
        assertEquals(2L, read.sizeOf("book 2", "0-1000"))
        assertEquals(5L, read.sizeOf("book 2", "1000-2000"))
        assertEquals(32L, read.sizeOf("book 32", "0-1000"))
        // Another file, or another way of shrinking, is another book.
        assertFalse(BoxShrink.bookKey("content://a", 1000) == BoxShrink.bookKey("content://a", 1001))
        // A broken file is no trouble.
        file.writeText("{ not json")
        assertNull(BoxShrinkIndex(file).sizeOf("book 2", "0-1000"))
    }

    // ---------------------------------------------------------------- the list of contents to the front

    private fun box(type: String, vararg inside: ByteArray): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).apply {
            writeInt(8 + inside.sumOf { it.size })
            writeBytes(type)
            inside.forEach { write(it) }
        }
        return bytes.toByteArray()
    }

    private fun table(type: String, places: List<Long>): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).apply {
            writeInt(0)
            writeInt(places.size)
            places.forEach { if (type == "co64") writeLong(it) else writeInt(it.toInt()) }
        }
        return box(type, bytes.toByteArray())
    }

    private fun track(table: ByteArray) = box("trak", box("tkhd", ByteArray(12)), box("mdia", box("minf", box("stbl", box("stsz", ByteArray(8)), table))))

    private fun boxesOf(file: File): List<String> {
        val types = mutableListOf<String>()
        RandomAccessFile(file, "r").use {
            var at = 0L
            while (at < it.length()) {
                it.seek(at)
                val length = it.readInt()
                types += ByteArray(4).also(it::readFully).toString(Charsets.ISO_8859_1)
                at += length
            }
        }
        return types
    }

    @Test
    fun `the list of contents moves to the front and still points at the sound`() {
        // Laid out as Android's muxer writes it: what it is, some room, the sound, the list of contents.
        val sound = ByteArray(300) { it.toByte() }
        val soundAt = 16L + 12 + 8
        val places = listOf(soundAt, soundAt + 40, soundAt + 255)
        val moov = box("moov", box("mvhd", ByteArray(20)), track(table("stco", places)), track(table("co64", places)))
        val from = File(temp.root, "a.m4a").apply { writeBytes(box("ftyp", ByteArray(8)) + box("free", ByteArray(4)) + box("mdat", sound) + moov) }
        val to = File(temp.root, "b.m4a")

        assertTrue(BoxMp4.moovFirst(from, to))
        assertEquals(listOf("ftyp", "moov", "free", "mdat"), boxesOf(to))
        assertEquals(from.length(), to.length())
        // Both tables now say where the same bytes of sound lie in the new file.
        val bytes = to.readBytes()
        fun int(at: Int) = (bytes[at].toLong() and 0xFF shl 24) or (bytes[at + 1].toLong() and 0xFF shl 16) or (bytes[at + 2].toLong() and 0xFF shl 8) or (bytes[at + 3].toLong() and 0xFF)
        val text = String(bytes, Charsets.ISO_8859_1)
        val narrow = text.indexOf("stco") + 12
        val wide = text.indexOf("co64") + 12
        val moved = places.indices.map { int(narrow + 4 * it) }
        assertEquals(moved, places.indices.map { int(wide + 8 * it) shl 32 or int(wide + 8 * it + 4) })
        assertEquals(places.map { it + moov.size }, moved)
        assertEquals(listOf(0, 40, 255).map { it.toByte() }, moved.map { bytes[it.toInt()] })

        // Done once, there is nothing more to do.
        val third = File(temp.root, "c.m4a")
        assertFalse(BoxMp4.moovFirst(to, third))
        assertFalse(third.exists())
    }

    @Test
    fun `a file that is not laid out like that is left alone`() {
        val odd = File(temp.root, "odd.m4a").apply { writeBytes(ByteArray(64) { 7 }) }
        assertThrows(IOException::class.java) { BoxMp4.moovFirst(odd, File(temp.root, "out.m4a")) }
        val noSound = File(temp.root, "none.m4a").apply { writeBytes(box("ftyp", ByteArray(8)) + box("moov", box("mvhd", ByteArray(20)))) }
        assertThrows(IOException::class.java) { BoxMp4.moovFirst(noSound, File(temp.root, "out.m4a")) }
    }
}
