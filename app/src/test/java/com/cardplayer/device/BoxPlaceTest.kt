package com.cardplayer.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** [BoxPlace]: a place in a book, carried between the phone's way of keeping it and the box's. */
class BoxPlaceTest {
    // A book that is one file on the phone and three pieces on the box, each ten minutes.
    private val book = listOf(BoxPlaceMark("content://book", 0), BoxPlaceMark("content://book", 600_000), BoxPlaceMark("content://book", 1_200_000))
    // A folder of chapter files: one file each on both.
    private val folder = listOf(BoxPlaceMark("content://one"), BoxPlaceMark("content://two"))

    @Test
    fun `a place in a book cut into pieces goes both ways`() {
        assertEquals("content://book" to 641_000L, BoxPlace.toPhone(book, 1, 41))
        assertEquals(1 to 41, BoxPlace.toBox(book, "content://book", 641_500))
        assertEquals(0 to 599, BoxPlace.toBox(book, "content://book", 599_999))
        assertEquals(2 to 0, BoxPlace.toBox(book, "content://book", 1_200_000))
    }

    @Test
    fun `a place in a card of several files goes by the file`() {
        assertEquals("content://two" to 30_000L, BoxPlace.toPhone(folder, 1, 30))
        assertEquals(1 to 30, BoxPlace.toBox(folder, "content://two", 30_000))
        assertNull(BoxPlace.toBox(folder, "content://three", 30_000))
        assertNull(BoxPlace.toPhone(folder, 5, 0))
    }

    @Test
    fun `the box's place wins when it has moved, the phone's when only it has`() {
        // Nothing has changed on either since they were made the same.
        assertEquals(BoxPlace.Way.NONE, BoxPlace.decide("1:41", "1:41", phoneMovedAt = 1000, syncedAt = 2000))
        // The box played on.
        assertEquals(BoxPlace.Way.BOX_TO_PHONE, BoxPlace.decide("2:5", "1:41", phoneMovedAt = 1000, syncedAt = 2000))
        // The phone played on.
        assertEquals(BoxPlace.Way.PHONE_TO_BOX, BoxPlace.decide("1:41", "1:41", phoneMovedAt = 3000, syncedAt = 2000))
        // Both did: the box's.
        assertEquals(BoxPlace.Way.BOX_TO_PHONE, BoxPlace.decide("2:5", "1:41", phoneMovedAt = 3000, syncedAt = 2000))
        // The box played it to its end (it keeps no place then).
        assertEquals(BoxPlace.Way.BOX_TO_PHONE, BoxPlace.decide("", "1:41", phoneMovedAt = 1000, syncedAt = 2000))
    }

    @Test
    fun `the first time, whoever has a place gives it`() {
        assertEquals(BoxPlace.Way.BOX_TO_PHONE, BoxPlace.decide("1:41", null, phoneMovedAt = 1000, syncedAt = 0))
        assertEquals(BoxPlace.Way.PHONE_TO_BOX, BoxPlace.decide("", null, phoneMovedAt = 1000, syncedAt = 0))
        assertEquals(BoxPlace.Way.NONE, BoxPlace.decide("", null, phoneMovedAt = null, syncedAt = 0))
    }
}
