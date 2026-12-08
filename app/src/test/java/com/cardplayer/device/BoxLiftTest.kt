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
        val settings = AppSettings(cardRemoved = "stop", cardRemovedGraceSeconds = 5)
        // (An old "pause" card: lifting stops it, and it carries on where it was when it comes back.)
        assertEquals("""{"c":"lift","uid":"$uid","mode":"stop","grace":5,"again":"continue","shuffle":0,"sleep":0}""", said(Card(uid, cardRemoved = "pause"), settings))
        assertEquals("""{"c":"lift","uid":"$uid","mode":"keep","grace":5,"again":"restart","shuffle":0,"sleep":0}""", said(Card(uid, cardRemoved = "nothing"), settings))
        assertEquals("""{"c":"lift","uid":"$uid","mode":"keep","grace":5,"again":"continue","shuffle":1,"sleep":20}""", said(Card(uid, cardRemoved = "nothing", resume = true, shuffle = true, sleepMinutes = 20), settings))
    }

    @Test
    fun `a card with no choice of its own follows the app's default`() {
        assertEquals("""{"c":"lift","uid":"$uid","mode":"stop","grace":3,"again":"restart","shuffle":0,"sleep":0}""", said(Card(uid), AppSettings(cardRemoved = "stop")))
    }

    @Test
    fun `the override for all cards wins`() {
        val settings = AppSettings(cardRemoved = "stop", cardRemovedOverride = "nothing")
        assertEquals("""{"c":"lift","uid":"$uid","mode":"keep","grace":3,"again":"continue","shuffle":0,"sleep":0}""", said(Card(uid, cardRemoved = "pause"), settings))
    }

    @Test
    fun `the time to put it back is kept to what the box takes`() {
        assertEquals("""{"c":"lift","uid":"$uid","mode":"stop","grace":30,"again":"restart","shuffle":0,"sleep":0}""", said(Card(uid), AppSettings(cardRemoved = "stop", cardRemovedGraceSeconds = 90)))
    }
}
