package com.cardplayer.device

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import javax.net.SocketFactory
import kotlin.concurrent.thread

/**
 * [BoxClient] and [BoxSend.sync] against a stand-in for the box: a little server that answers the way
 * device/firmware/boopbox/boopbox.ino does (same addresses, same JSON, the connection closed after every answer).
 */
class BoxSendTest {
    private lateinit var server: ServerSocket
    /** The stand-in box's SD card: full path -> contents. */
    private val files = sortedMapOf<String, ByteArray>()
    private val puts = mutableListOf<String>()
    /** What was said to the stand-in box over POST /cmd. */
    private val said = mutableListOf<String>()
    private var sd = true

    @Before
    fun start() {
        server = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
        thread(isDaemon = true) {
            while (!server.isClosed) {
                try {
                    server.accept().use(::answer)
                } catch (_: Exception) {
                }
            }
        }
    }

    @After
    fun stop() = server.close()

    private fun box() = BoxClient(SocketFactory.getDefault(), InetAddress.getLoopbackAddress(), server.localPort)

    private fun track(title: String, extension: String, bytes: ByteArray) = BoxSend.Track(title, extension, bytes.size.toLong()) { bytes.inputStream() }

    @Test
    fun infoIsRead() {
        val info = box().info()
        assertEquals("BoopBox-C7D8", info.name)
        assertTrue(info.sd)
        assertEquals("04A1B2C3", info.lastCard)
    }

    @Test
    fun sendsACardsFilesInOrder() {
        val one = ByteArray(40_000) { (it % 251).toByte() }
        val two = ByteArray(5) { 7 }
        val progress = mutableListOf<Float>()
        BoxSend.sync(box(), "04A1B2C3", "Songs \"for\" Noa", listOf(track("First", "mp3", one), track("Second", "m4a", two)), emptyList()) { progress += it }

        assertArrayEquals(one, files["/cards/04A1B2C3/001.mp3"])
        assertArrayEquals(two, files["/cards/04A1B2C3/002.m4a"])
        val about = String(files["/cards/04A1B2C3/card.json"]!!)
        assertTrue(about, about.contains("\"name\":\"Songs \\\"for\\\" Noa\""))
        assertTrue(about, about.contains("{\"file\":\"002.m4a\",\"title\":\"Second\"}"))
        assertEquals(1f, progress.last())
        assertEquals(progress.sorted(), progress)
    }

    @Test
    fun sendingAgainOnlySendsWhatChanged() {
        val one = ByteArray(1000) { 1 }
        val two = ByteArray(2000) { 2 }
        BoxSend.sync(box(), "04A1B2C3", "Card", listOf(track("a", "mp3", one), track("b", "mp3", two), track("c", "mp3", one)), emptyList()) {}
        files["/cards/04A1B2C3/009.mp3.part"] = ByteArray(3) // an upload that was cut off
        puts.clear()

        // The second song is replaced by a longer one and the third is dropped.
        val longer = ByteArray(2500) { 3 }
        BoxSend.sync(box(), "04A1B2C3", "Card", listOf(track("a", "mp3", one), track("b2", "mp3", longer)), emptyList()) {}

        assertEquals(listOf("/cards/04A1B2C3/002.mp3", "/cards/04A1B2C3/card.json"), puts)
        assertEquals(setOf("/cards/04A1B2C3/001.mp3", "/cards/04A1B2C3/002.mp3", "/cards/04A1B2C3/card.json"), files.keys)
        assertArrayEquals(longer, files["/cards/04A1B2C3/002.mp3"])
    }

    @Test
    fun aPieceOfRememberedSizeIsNotMadeToSeeThatTheBoxHasIt() {
        // Pieces of a book made smaller on the way (BoxShrink): measuring one means making it.
        val bytes = listOf(ByteArray(300) { 1 }, ByteArray(400) { 2 }, ByteArray(500) { 3 })
        val madeNow = mutableListOf<Int>()
        fun pieces(remembered: List<Long?>) = bytes.mapIndexed { i, b ->
            BoxSend.Track("Part ${i + 1}", "m4a", 1000, { madeNow += i; b.size.toLong() }, { b.inputStream() }, remembered = { remembered[i] })
        }
        BoxSend.sync(box(), "04A1B2C3", "Book", pieces(listOf(null, null, null)), emptyList()) {}
        assertEquals(listOf(0, 1, 2), madeNow)
        madeNow.clear()
        puts.clear()

        // Again: the first two are remembered as they are on the box; the third is remembered wrongly, so it is
        // made, found to be what the box has after all, and not sent either.
        BoxSend.sync(box(), "04A1B2C3", "Book", pieces(listOf(300, 400, 999)), emptyList()) {}
        assertEquals(listOf(2), madeNow)
        assertEquals(listOf("/cards/04A1B2C3/card.json"), puts)

        // The box lost the second one: only that one is made and sent, at its real size.
        files.remove("/cards/04A1B2C3/002.m4a")
        madeNow.clear()
        puts.clear()
        BoxSend.sync(box(), "04A1B2C3", "Book", pieces(listOf(300, 401, 500)), emptyList()) {}
        assertEquals(listOf(1), madeNow)
        assertEquals(listOf("/cards/04A1B2C3/002.m4a", "/cards/04A1B2C3/card.json"), puts)
        assertArrayEquals(bytes[1], files["/cards/04A1B2C3/002.m4a"])
    }

    @Test
    fun theBoxsOwnReasonComesBack() {
        sd = false
        val refused = assertThrows(BoxClient.Refused::class.java) { box().put("/cards/04A1B2C3/001.mp3", 3, ByteArray(3).inputStream()) }
        assertEquals("upload failed (path, SD card full, or no card)", refused.message)
        assertFalse(box().info().sd)
    }

    @Test
    fun commandsGoOverTheHotspotToo() {
        val answer = box().command("""{"c":"state"}""")
        assertTrue(answer, answer.contains("\"e\":\"state\""))
        assertEquals("""{"c":"state"}""", said.single())
    }

    @Test
    fun fileTypes() {
        assertEquals("mp3", BoxSend.extensionFor("Song.MP3", null))
        assertEquals("m4a", BoxSend.extensionFor("Book.m4b", null))
        assertEquals("m4a", BoxSend.extensionFor("document:1234", "audio/mp4"))
        assertEquals("opus", BoxSend.extensionFor("voice.opus", "audio/ogg"))
        assertNull(BoxSend.extensionFor("film.mkv", "video/x-matroska"))
        assertNull(BoxSend.extensionFor("song.wma", null))
    }

    // ---------------------------------------------------------------- the stand-in box

    private fun answer(socket: Socket) {
        val input = BufferedInputStream(socket.getInputStream())
        val (method, target) = readLine(input).split(' ')
        var length = 0
        while (true) {
            val line = readLine(input)
            if (line.isEmpty()) break
            if (line.startsWith("Content-Length:", ignoreCase = true)) length = line.substringAfter(':').trim().toInt()
        }
        val body = ByteArray(length)
        var got = 0
        while (got < length) got += input.read(body, got, length - got).also { check(it > 0) }
        val path = URLDecoder.decode(if (method == "PUT") target.removePrefix("/files") else target.substringAfter("path=", ""), "UTF-8")

        fun reply(code: Int, json: String) {
            val bytes = json.toByteArray()
            socket.getOutputStream().apply {
                write("HTTP/1.1 $code X\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                write(bytes)
                flush()
            }
        }
        when {
            method == "GET" && target == "/info" ->
                reply(200, """{"name":"BoopBox-C7D8","ip":"192.168.4.1","mode":"hotspot","sd":$sd,"sdFreeMB":59000,"reader":true,"card":"","lastCard":"04A1B2C3","playing":""}""")
            method == "GET" && target.startsWith("/files?") -> {
                val inside = files.filterKeys { it.startsWith("$path/") }
                if (inside.isEmpty()) reply(404, """{"error":"no such folder"}""")
                else reply(200, inside.entries.joinToString(",", "[", "]") { """{"name":"${it.key.substringAfterLast('/')}","dir":false,"size":${it.value.size}}""" })
            }
            method == "PUT" && target.startsWith("/files/") -> {
                if (!sd) return reply(500, """{"error":"upload failed (path, SD card full, or no card)"}""")
                files[path] = body
                puts += path
                reply(200, """{"ok":true,"bytes":$length}""")
            }
            method == "POST" && target == "/cmd" -> {
                said += String(body)
                reply(200, """{"e":"state","uid":"","on":0}""" + "\n")
            }
            method == "DELETE" && target.startsWith("/files?") ->
                if (files.remove(path) == null) reply(404, """{"error":"not found"}""") else reply(200, """{"ok":true}""")
            else -> reply(404, """{"error":"unknown address"}""")
        }
    }

    private fun readLine(input: InputStream): String {
        val line = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0 || b == '\n'.code) return line.toString("UTF-8").trimEnd('\r')
            line.write(b)
        }
    }
}
