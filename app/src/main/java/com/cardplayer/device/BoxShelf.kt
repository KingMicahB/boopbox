package com.cardplayer.device

import android.content.Context
import com.cardplayer.data.Card
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.File

/** A card as the box holds it (cards.h, `{"e":"cardinfo"}`). */
@Serializable
data class BoxCard(
    val uid: String,
    /** The name it was sent under (from its card.json on the box). */
    val name: String = "",
    val songs: Int = 0,
    val kb: Long = 0,
    /** False = only part of it has arrived. */
    val complete: Boolean = true,
    /** Its rules as the box has them: "stop" / "pause" / "keep", seconds to put it back, "continue" / "restart" / "". */
    val lift: String = "",
    val grace: Int = -1,
    val again: String = "",
    val shuffle: Int = 0,
    val sleepMin: Int = 0,
    /** Where it had got to on the box, if the box keeps its place: song (from 0) and seconds in. -1 = no place kept. */
    val song: Int = -1,
    val sec: Int = 0
) {
    companion object {
        fun from(o: JsonObject): BoxCard? {
            val uid = o.str("uid") ?: return null
            return BoxCard(
                uid = uid,
                name = o.str("name").orEmpty(),
                songs = o.int("n") ?: 0,
                kb = (o.int("kb") ?: 0).toLong(),
                complete = o.int("done") != 0,
                lift = o.str("lift").orEmpty(),
                grace = o.int("grace") ?: -1,
                again = o.str("again").orEmpty(),
                shuffle = o.int("shuffle") ?: 0,
                sleepMin = o.int("sleep") ?: 0,
                song = o.int("song") ?: -1,
                sec = o.int("sec") ?: 0
            )
        }
    }
}

/**
 * What this phone knows about the cards on the box, kept between runs of the app so that it is there while the
 * box is asleep or away too.
 */
@Serializable
data class BoxBooks(
    /** The cards the box said it has, when it was last asked. */
    val onBox: List<BoxCard> = emptyList(),
    /** Room left on the box's SD card, in MB (-1 = not known). */
    val freeMb: Long = -1,
    /** When the box last listed its cards (ms since 1970; 0 = never). */
    val listedAt: Long = 0,
    /**
     * The cards this phone has sent in full, each with the [BoxShelf.contentKey] it had then. A card whose key is
     * different now has been changed on the phone since: it goes to the box again the next time the box is there.
     */
    val sent: Map<String, String> = emptyMap(),
    /** Cards deleted on this phone that the box still has: taken off the box the next time it is there. */
    val remove: Set<String> = emptySet(),
    /** For each card this phone sent: where each of its songs on the box sits in what the phone plays ([BoxPlace]). */
    val marks: Map<String, List<BoxPlaceMark>> = emptyMap(),
    /** For a card that continues: the box's place when it and the phone's were last made the same, and when that was. */
    val places: Map<String, String> = emptyMap(),
    val placeSyncedAt: Map<String, Long> = emptyMap()
)

/** One thing still to be done on the box, for the "On the box" list. */
enum class BoxCardStatus { UP_TO_DATE, WAITING_TO_UPDATE, PARTLY_THERE, NOT_FROM_THIS_PHONE, WAITING_TO_GO }

class BoxShelf(context: Context) {
    private val file = File(context.filesDir, "box-shelf.json")
    private val json = Json { ignoreUnknownKeys = true }
    private val _books = MutableStateFlow(load())
    val books: StateFlow<BoxBooks> = _books.asStateFlow()

    private fun load(): BoxBooks = try {
        if (file.isFile) json.decodeFromString(BoxBooks.serializer(), file.readText()) else BoxBooks()
    } catch (_: Exception) {
        BoxBooks()
    }

    @Synchronized
    fun update(change: (BoxBooks) -> BoxBooks) {
        val next = change(_books.value)
        if (next == _books.value) return
        _books.value = next
        try {
            file.writeText(json.encodeToString(BoxBooks.serializer(), next))
        } catch (_: Exception) {
        }
    }

    fun forget() {
        file.delete()
        _books.value = BoxBooks()
    }

    companion object {
        /**
         * Everything about [card] that decides which files the box should hold for it and what they are called.
         * [extra] is what only the phone's files can say (the podcast episode a card stands for just now).
         * Two keys that differ = the card has to be sent again.
         */
        fun contentKey(card: Card, extra: String = ""): String = listOf(
            card.sourceType.name,
            card.uri,
            card.name,
            card.playlist.joinToString(";") { it.uri + "=" + it.title },
            card.chapters.joinToString(";") { "${it.startMs}=${it.title}" },
            card.clips.entries.sortedBy { it.key }.joinToString(";") { "${it.key}=${it.value.startMs}-${it.value.endMs}" },
            card.podcastMode.name,
            card.episodeUrl.orEmpty(),
            card.audiobook.toString(),
            extra
        ).joinToString("\u0001").let { "%08x".format(it.hashCode()) }

        /** What is still to be done for a card the box has, or should have. */
        fun status(onBox: BoxCard?, sentKey: String?, keyNow: String?): BoxCardStatus = when {
            onBox == null -> BoxCardStatus.WAITING_TO_GO
            sentKey == null || keyNow == null -> if (onBox.complete) BoxCardStatus.NOT_FROM_THIS_PHONE else BoxCardStatus.PARTLY_THERE
            !onBox.complete -> BoxCardStatus.PARTLY_THERE
            sentKey != keyNow -> BoxCardStatus.WAITING_TO_UPDATE
            else -> BoxCardStatus.UP_TO_DATE
        }

        /**
         * The cards this phone sent that are no longer among [cards]: deleted here, so to be taken off the box
         * (a card another phone put on the box is not this phone's to remove).
         */
        fun deleted(books: BoxBooks, cards: List<Card>): Set<String> {
            val here = cards.map { it.uid.lowercase() }.toSet()
            return books.sent.keys.filter { it.lowercase() !in here }.toSet()
        }
    }
}
