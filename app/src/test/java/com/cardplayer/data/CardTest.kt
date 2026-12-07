package com.cardplayer.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CardTest {
    @Test
    fun aCardSavedForLaterIsKnownByItsId() {
        assertTrue(Card(uid = Card.untaggedUid()).untagged)
        assertNotEquals(Card.untaggedUid(1L), Card.untaggedUid(2L))
    }

    @Test
    fun aRealCardNeverLooksSavedForLater() {
        // An NFC card's id is its tag's, in capital hex (NfcReader.uidOf).
        for (uid in listOf("04A1B2C3D4E5F6", "5E4F", "ABCDEF0123456789")) assertFalse(Card(uid = uid).untagged)
        // Nor do cards still waiting for one.
        for (uid in listOf("draft:1700000000000", "link:1700000000000", "shared:abc", "pending:abc")) assertFalse(Card(uid = uid).untagged)
    }

    @Test
    fun anOldPauseCardStopsAndContinues() {
        // "Pause" was dropped as a lift choice; cards and settings from before still say it.
        val settings = AppSettings(cardRemoved = "stop")
        val old = Card(uid = "04A1", cardRemoved = "pause", resume = false)
        assertEquals("stop", old.removedMode(settings))
        assertTrue(old.continues)
        assertFalse(Card(uid = "04A1", cardRemoved = "stop", resume = false).continues)
        // An old default or override of "pause" reads as "stop" too.
        assertEquals("stop", Card(uid = "04A1").removedMode(AppSettings(cardRemoved = "pause")))
        assertEquals("stop", Card(uid = "04A1", cardRemoved = "nothing").removedMode(AppSettings(cardRemovedOverride = "pause")))
        assertEquals("stop", AppSettings(cardRemoved = null, pauseOnCardRemoved = true).cardRemovedMode)
    }
}
