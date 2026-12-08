package com.cardplayer.device

import com.cardplayer.data.Card
import com.cardplayer.data.PlaylistItem
import com.cardplayer.data.SourceType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** [BoxShelf]: knowing when a card on the box is behind the phone, and which cards to take off it. */
class BoxShelfTest {
    private val card = Card("04A1B2C3", name = "Songs", sourceType = SourceType.PLAYLIST, playlist = listOf(PlaylistItem("content://a", "One")))

    @Test
    fun `what the box holds changes with the songs and the name, not with how the card plays`() {
        val key = BoxShelf.contentKey(card)
        assertEquals(key, BoxShelf.contentKey(card.copy(shuffle = true, resume = true, sleepMinutes = 20, cardRemoved = "nothing", lastPlayedAt = 5)))
        assertNotEquals(key, BoxShelf.contentKey(card.copy(name = "Other songs")))
        assertNotEquals(key, BoxShelf.contentKey(card.copy(playlist = card.playlist + PlaylistItem("content://b", "Two"))))
        // (A podcast card stands for another episode now.)
        assertNotEquals(BoxShelf.contentKey(card, "Episode 1"), BoxShelf.contentKey(card, "Episode 2"))
    }

    @Test
    fun `a card is behind when it was changed since it was sent`() {
        val there = BoxCard(card.uid)
        assertEquals(BoxCardStatus.UP_TO_DATE, BoxShelf.status(there, "k1", "k1"))
        assertEquals(BoxCardStatus.WAITING_TO_UPDATE, BoxShelf.status(there, "k1", "k2"))
        assertEquals(BoxCardStatus.PARTLY_THERE, BoxShelf.status(there.copy(complete = false), "k1", "k1"))
        assertEquals(BoxCardStatus.NOT_FROM_THIS_PHONE, BoxShelf.status(there, null, "k1"))
        assertEquals(BoxCardStatus.WAITING_TO_GO, BoxShelf.status(null, "k1", "k1"))
    }

    @Test
    fun `only cards this phone sent are taken off the box when they are deleted here`() {
        val books = BoxBooks(
            onBox = listOf(BoxCard("04A1B2C3"), BoxCard("04FFFFFF"), BoxCard("04EEEEEE")),
            sent = mapOf("04A1B2C3" to "k", "04FFFFFF" to "k")
        )
        // 04FFFFFF was sent from here and is gone from the phone; 04EEEEEE came from another phone.
        assertEquals(setOf("04FFFFFF"), BoxShelf.deleted(books, listOf(card)))
        assertEquals(emptySet<String>(), BoxShelf.deleted(books, listOf(card, Card("04ffffff"))))
    }
}
