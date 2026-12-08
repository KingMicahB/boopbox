package com.cardplayer.device

import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Remembers how big each made-smaller piece of a book came out ([BoxShrink]), in one small file.
 *
 * Why: sending a card again skips every file the box already has at the same size ([BoxSend.sync]). A piece's
 * size is only known once it has been made, which is the slow part; with the sizes of last time written down,
 * a second send of the same book sees what the box has without making a single piece again.
 *
 * A book goes by a key that changes when the file or the way of shrinking does ([BoxShrink.bookKey]); a piece
 * by where it begins and ends. Only the last [KEEP] books are kept.
 */
class BoxShrinkIndex(private val file: File) {
    private var books: LinkedHashMap<String, MutableMap<String, Long>>? = null

    private fun loaded(): LinkedHashMap<String, MutableMap<String, Long>> {
        books?.let { return it }
        val read = LinkedHashMap<String, MutableMap<String, Long>>()
        try {
            if (file.isFile) json.decodeFromString(shape, file.readText()).forEach { (book, sizes) -> read[book] = sizes.toMutableMap() }
        } catch (_: Exception) {
            // (Unreadable: start afresh. All that is lost is a quicker second send.)
        }
        books = read
        return read
    }

    /** What [piece] of [book] came to in bytes the last time it was made; null when it has not been made yet. */
    @Synchronized
    fun sizeOf(book: String, piece: String): Long? = loaded()[book]?.get(piece)

    @Synchronized
    fun put(book: String, piece: String, size: Long) {
        val all = loaded()
        // (Taken out and put back: the book just worked on is the last to be forgotten.)
        val sizes = all.remove(book) ?: mutableMapOf()
        sizes[piece] = size
        all[book] = sizes
        while (all.size > KEEP) all.remove(all.keys.first())
        try {
            val fresh = File(file.path + ".new")
            file.parentFile?.mkdirs()
            fresh.writeText(json.encodeToString(shape, all))
            file.delete()
            fresh.renameTo(file)
        } catch (_: Exception) {
        }
    }

    private companion object {
        const val KEEP = 30
        val json = Json
        val shape = MapSerializer(String.serializer(), MapSerializer(String.serializer(), Long.serializer()))
    }
}
