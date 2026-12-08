package com.cardplayer.device

import kotlinx.serialization.Serializable

/**
 * Where one of a card's songs on the box sits in what the phone plays: the phone's own name for that sound
 * (its media id: a file's address, a podcast episode's link…) and how far into it the box's song begins. A long
 * book is one sound on the phone and many pieces on the box, each beginning further in.
 */
@Serializable
data class BoxPlaceMark(val mediaId: String, val startMs: Long = 0)

/**
 * A card that continues keeps its place in two places: the phone has "this sound, so many milliseconds in"
 * (positions.json), the box "song number so-and-so, so many seconds in" (its `place` file, lift.h). This turns
 * one into the other and says which of the two is the newer, so a book stopped on the box carries on from the
 * same spot on the phone, and the other way round.
 */
object BoxPlace {
    /** The marks of a card's songs as they were sent, in order; null = some song can't be matched to the phone's. */
    fun marks(tracks: List<BoxSend.Track>): List<BoxPlaceMark>? = tracks.map { BoxPlaceMark(it.mediaId ?: return null, it.startMs) }

    /** The box's place as the phone keeps one: media id and milliseconds in. Null = no such song. */
    fun toPhone(marks: List<BoxPlaceMark>, song: Int, sec: Int): Pair<String, Long>? =
        marks.getOrNull(song)?.let { it.mediaId to it.startMs + sec * 1000L }

    /** The phone's place as the box keeps one: song (from 0) and seconds in. Null = that sound is not on the box. */
    fun toBox(marks: List<BoxPlaceMark>, mediaId: String, positionMs: Long): Pair<Int, Int>? {
        val song = marks.indexOfLast { it.mediaId == mediaId && it.startMs <= positionMs }
        return if (song < 0) null else song to ((positionMs - marks[song].startMs) / 1000).toInt()
    }

    /** The box's place in one word, to tell later whether it has moved ("" = it keeps none: never played, or played to its end). */
    fun word(song: Int, sec: Int): String = if (song < 0) "" else "$song:$sec"

    enum class Way { NONE, BOX_TO_PHONE, PHONE_TO_BOX }

    /**
     * Which place is the newer one. [boxPlace] is the box's now and [lastSeen] what it was when the two were last
     * made the same (null = never); [phoneMovedAt] is when the phone last saved its place (null = it has none)
     * and [syncedAt] when they were last made the same.
     *
     * The box has no clock of its own to say when its place changed, so: a box place that is not what it was
     * has moved, and wins (the box is where the listening mostly happens); otherwise the phone's wins if it
     * was saved since.
     */
    fun decide(boxPlace: String, lastSeen: String?, phoneMovedAt: Long?, syncedAt: Long): Way = when {
        lastSeen == null -> when {
            boxPlace.isNotEmpty() -> Way.BOX_TO_PHONE
            phoneMovedAt != null -> Way.PHONE_TO_BOX
            else -> Way.NONE
        }
        boxPlace != lastSeen -> Way.BOX_TO_PHONE
        phoneMovedAt != null && phoneMovedAt > syncedAt -> Way.PHONE_TO_BOX
        else -> Way.NONE
    }
}
