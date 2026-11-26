package com.cardplayer.device

import android.nfc.cardemulation.HostApduService
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.cardplayer.BoopBoxApp

/**
 * Pairing by tap: when this phone is held on a BoopBox speaker box's card reader, the phone answers the reader
 * the way a contactless card would (Android "host card emulation"), and the box hands over its name, its secret
 * and its Bluetooth address (device/firmware/boopbox/reader.h):
 *
 *     box    00 A4 04 00 07 F0 42 4F 4F 50 42 58 00      select "BOOPBX"
 *     phone  "BOOP" 01 90 00
 *     box    80 10 00 00 1A <box id, 4 letters> <secret, 16 bytes> <Bluetooth address, 6 bytes>
 *     phone  90 00
 *
 * Android only lets a phone play the card while nothing on it is reading cards itself, so the app's own card
 * reading has to be off for this: on the pairing screen, or with the app not on screen at all.
 */
class BoxPairService : HostApduService() {
    override fun processCommandApdu(apdu: ByteArray, extras: Bundle?): ByteArray {
        if (apdu.size >= 5 && apdu[0] == 0x00.toByte() && apdu[1] == 0xA4.toByte()) {
            return "BOOP".toByteArray() + byteArrayOf(0x01) + OK
        }
        if (apdu.size >= 5 + 26 && apdu[0] == 0x80.toByte() && apdu[1] == 0x10.toByte()) {
            val id = String(apdu, 5, 4, Charsets.US_ASCII)
            if (!id.all { it.isLetterOrDigit() }) return REFUSED
            val box = PairedBox(
                id = id,
                secretHex = PairedBox.toHex(apdu.copyOfRange(9, 25)),
                bluetoothAddress = apdu.copyOfRange(25, 31).joinToString(":") { "%02X".format(it) }
            )
            Log.i(TAG, "paired with ${box.name}")
            // Answer first, act after: the box's reader waits well under a tenth of a second for this answer, and
            // saving the pairing and starting the Bluetooth link takes about that long.
            val app = BoopBoxApp.get(this)
            Handler(Looper.getMainLooper()).post { app.box.onPaired(box) }
            return OK
        }
        return REFUSED
    }

    override fun onDeactivated(reason: Int) = Unit

    private companion object {
        const val TAG = "BoxPair"
        val OK = byteArrayOf(0x90.toByte(), 0x00)
        val REFUSED = byteArrayOf(0x6D, 0x00)
    }
}
