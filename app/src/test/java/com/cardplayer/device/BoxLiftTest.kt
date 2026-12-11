package com.cardplayer.device

import com.cardplayer.data.AppSettings
import com.cardplayer.data.Card
import org.junit.Assert.assertEquals
import org.junit.Test

/** [BoxSend.liftCommand]: what the box is told a card's lifting does (device/firmware/boopbox/lift.h). */
class BoxLiftTest {
    private val uid = "04A1B2C3"

    private fun said(card: Card, settings: AppSettings) = BoxSend.liftCommand(card, settings).toString()

    @Test
    fun `the card's own choice goes to the box`() {
        val settings = AppSettings(cardRemoved = "stop", cardRemovedGraceSeconds = 5, boxCardRemoved = "phone")
        // (An old "pause" card: lifting stops it, and it carries on where it was when it comes back.)
        assertEquals("""{"c":"lift","uid":"$uid","mode":"stop","grace":5,"again":"continue","shuffle":0,"sleep":0}""", said(Card(uid, cardRemoved = "pause"), settings))
        assertEquals("""{"c":"lift","uid":"$uid","mode":"keep","grace":5,"again":"restart","shuffle":0,"sleep":0}""", said(Card(uid, cardRemoved = "nothing"), settings))
        assertEquals("""{"c":"lift","uid":"$uid","mode":"keep","grace":5,"again":"continue","shuffle":1,"sleep":20}""", said(Card(uid, cardRemoved = "nothing", resume = true, shuffle = true, sleepMinutes = 20), settings))
    }

    @Test
    fun `a card with no choice of its own follows the app's default`() {
        assertEquals("""{"c":"lift","uid":"$uid","mode":"stop","grace":3,"again":"restart","shuffle":0,"sleep":0}""", said(Card(uid), AppSettings(cardRemoved = "stop", boxCardRemoved = "phone")))
    }

    @Test
    fun `the override for all cards wins`() {
        val settings = AppSettings(cardRemoved = "stop", cardRemovedOverride = "nothing", boxCardRemoved = "phone")
        assertEquals("""{"c":"lift","uid":"$uid","mode":"keep","grace":3,"again":"continue","shuffle":0,"sleep":0}""", said(Card(uid, cardRemoved = "pause"), settings))
    }

    @Test
    fun `the box's own rule beats what the card does on the phone`() {
        // (A card that is only tapped on the phone, "nothing" there, still pauses when it is taken off the box.)
        assertEquals("""{"c":"lift","uid":"$uid","mode":"pause","grace":3,"again":"restart","shuffle":0,"sleep":0}""", said(Card(uid, cardRemoved = "nothing"), AppSettings()))
        assertEquals("""{"c":"lift","uid":"$uid","mode":"stop","grace":3,"again":"restart","shuffle":0,"sleep":0}""", said(Card(uid, cardRemoved = "nothing"), AppSettings(boxCardRemoved = "stop")))
    }

    @Test
    fun `the time to put it back is kept to what the box takes`() {
        assertEquals("""{"c":"lift","uid":"$uid","mode":"stop","grace":30,"again":"restart","shuffle":0,"sleep":0}""", said(Card(uid), AppSettings(cardRemoved = "stop", cardRemovedGraceSeconds = 90, boxCardRemoved = "phone")))
    }
}
