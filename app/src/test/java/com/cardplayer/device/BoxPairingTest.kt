package com.cardplayer.device

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.InetAddress
import java.net.Socket

/**
 * What the phone works out from a pairing, against what the real box worked out from the same secret
 * (numbers read off the box's serial port, firmware stage 3), and the little web server the box plays from.
 */
class BoxPairingTest {
    private val box = PairedBox(id = "C7D8", secretHex = "bc0cd41082e1fffc2e856dc18b0cf7c6", bluetoothAddress = "B4:BF:E9:DD:C7:DA")

    @Test
    fun hotspotPasswordIsTheBoxs() {
        // "hotspot on" on the box printed: hotspot: password 36819cc46a8c6be7
        assertEquals("36819cc46a8c6be7", box.hotspotPassword)
    }

    @Test
    fun signInAnswerIsTheBoxs() {
        // The box sent nonce 71bcb8f7… and answered a sign-in made with nonce 1011…1f with this mac.
        val boxNonce = PairedBox.hex("71bcb8f737fd258edf7e11f06bda0401")
        val phoneNonce = PairedBox.hex("101112131415161718191a1b1c1d1e1f")
        assertEquals("cd82d93a83253024026def292c70df50cf76bd8a47f008ee7735ae5b3d947af7", PairedBox.toHex(box.mac(boxNonce + phoneNonce)))
        assertEquals("2f2f79b19c5d50287a8aeebf6edf3f6d7744a11a0a39e8b7f6fbb9d733657e2b", PairedBox.toHex(box.mac(phoneNonce + boxNonce)))
    }

    @Test
    fun hotspotAddressIsOneBelowBluetooths() {
        assertEquals("b4:bf:e9:dd:c7:d9", box.hotspotAddress)  // what the phone saw the hotspot send from
        assertEquals("BoopBox-C7D8", box.name)
    }

    @Test
    fun mediaServerHandsOutSongsWholeAndInParts() {
        val song = ByteArray(5000) { (it % 251).toByte() }
        val server = BoxMediaServer(InetAddress.getLoopbackAddress(), mapOf("001.mp3" to BoxSend.Track("One", "mp3", song.size.toLong()) { song.inputStream() }), key = "04A1B2C3")
        try {
            val whole = get(server.port, "GET /04A1B2C3/001.mp3 HTTP/1.1\r\nHost: x\r\n\r\n")
            assertEquals("HTTP/1.1 200 OK", whole.first.lineSequence().first())
            assertEquals(true, whole.first.contains("Content-Type: audio/mpeg"))
            assertEquals(true, whole.first.contains("Content-Length: 5000"))
            assertArrayEquals(song, whole.second)

            val part = get(server.port, "GET /04A1B2C3/001.mp3 HTTP/1.1\r\nHost: x\r\nRange: bytes=4000-\r\n\r\n")
            assertEquals("HTTP/1.1 206 Partial Content", part.first.lineSequence().first())
            assertEquals(true, part.first.contains("Content-Range: bytes 4000-4999/5000"))
            assertArrayEquals(song.copyOfRange(4000, 5000), part.second)

            val missing = get(server.port, "GET /04A1B2C3/002.mp3 HTTP/1.1\r\nHost: x\r\n\r\n")
            assertEquals("HTTP/1.1 404 Not Found", missing.first.lineSequence().first())

            // Without the key of this visit nothing is handed out; with it, the box can also say "here I am".
            val stranger = get(server.port, "GET /FFFFFFFF/001.mp3 HTTP/1.1\r\nHost: x\r\n\r\n")
            assertEquals("HTTP/1.1 404 Not Found", stranger.first.lineSequence().first())
            assertEquals(false, server.here.isCompleted)
            val here = get(server.port, "GET /04A1B2C3/here HTTP/1.0\r\nHost: x\r\n\r\n")
            assertEquals("HTTP/1.1 200 OK", here.first.lineSequence().first())
            assertEquals(true, server.here.isCompleted)
        } finally {
            server.stop()
        }
    }

    /** Sends [request] and returns the answer's head and body. */
    private fun get(port: Int, request: String): Pair<String, ByteArray> {
        Socket(InetAddress.getLoopbackAddress(), port).use { socket ->
            socket.getOutputStream().write(request.toByteArray())
            val all = socket.getInputStream().readBytes()
            val split = String(all, Charsets.ISO_8859_1).indexOf("\r\n\r\n")
            return String(all, 0, split, Charsets.ISO_8859_1) to all.copyOfRange(split + 4, all.size)
        }
    }
}
