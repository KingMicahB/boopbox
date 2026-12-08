package com.cardplayer.device

import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import kotlin.concurrent.thread

/**
 * A very small web server on the phone, up only while a card is being sent to the box: it hands out the card's
 * songs, so the box can start playing the first one straight from the phone while the files are still being
 * copied to its SD card.
 *
 * It listens on the phone's address on the network it shares with the box only (the box's hotspot, or the home
 * Wi-Fi), and serves nothing but the files it was given, by the names the box knows them by ("001.mp3"…), to
 * whoever knows the key of this visit. `Range` requests are answered, since the box's player asks
 * for a part of a file when it jumps around in one.
 */
class BoxMediaServer(address: InetAddress, private val files: Map<String, BoxSend.Track>, private val key: String) {
    private val server = ServerSocket(0, 8, address)
    val port: Int get() = server.localPort
    /** Where the songs are to be had: every address starts with the key of this visit, so nobody else can listen in. */
    val base: String = "http://${address.hostAddress}:${server.localPort}/$key/"
    /** On the home network the box calls the phone once it has joined ("here I am"): this is the address it called from. */
    val here = CompletableDeferred<InetAddress>()
    @Volatile
    private var running = true

    init {
        thread(isDaemon = true, name = "box-media") {
            while (running) {
                val socket = try {
                    server.accept()
                } catch (_: Exception) {
                    break
                }
                thread(isDaemon = true, name = "box-media-file") {
                    try {
                        socket.use(::answer)
                    } catch (e: Exception) {
                        BoxLog.note(TAG, "a song stopped being read: ${e.message}")
                    }
                }
            }
        }
    }

    fun stop() {
        running = false
        try {
            server.close()
        } catch (_: Exception) {
        }
    }

    private fun answer(socket: Socket) {
        socket.soTimeout = 30_000
        val input = BufferedInputStream(socket.getInputStream())
        val request = readLine(input) ?: return
        var from = 0L
        var to = -1L
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
            if (line.startsWith("Range:", ignoreCase = true)) {
                val spec = line.substringAfter("bytes=", "").trim()
                from = spec.substringBefore('-').toLongOrNull() ?: 0L
                to = spec.substringAfter('-', "").toLongOrNull() ?: -1L
            }
        }
        val parts = request.split(' ')
        val out = socket.getOutputStream()
        val path = parts.getOrNull(1).orEmpty().substringBefore('?').trim('/').split('/')
        val name = if (path.size == 2 && path[0] == key) URLDecoder.decode(path[1], "UTF-8") else ""
        if (name == "here" && parts.getOrNull(0) == "GET") {
            here.complete(socket.inetAddress)
            out.write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            out.flush()
            return
        }
        val track = files[name]
        BoxLog.note(TAG, "the box asks for ${name.ifEmpty { "something else" }} from byte $from")
        if (parts.getOrNull(0) != "GET" && parts.getOrNull(0) != "HEAD" || track == null) {
            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            return
        }
        val total = track.length
        if (from >= total) from = 0
        val last = if (to in from until total) to else total - 1
        val length = last - from + 1
        val partial = from > 0 || last < total - 1
        val head = StringBuilder(if (partial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
            .append("Content-Type: ").append(TYPES[track.extension] ?: "application/octet-stream").append("\r\n")
            .append("Content-Length: ").append(length).append("\r\n")
            .append("Accept-Ranges: bytes\r\n")
        if (partial) head.append("Content-Range: bytes ").append(from).append('-').append(last).append('/').append(total).append("\r\n")
        head.append("Connection: close\r\n\r\n")
        out.write(head.toString().toByteArray(Charsets.US_ASCII))
        if (parts[0] == "HEAD") return
        track.open().use { file ->
            skipFully(file, from)
            copy(file, out, length)
        }
        out.flush()
    }

    private fun skipFully(input: InputStream, count: Long) {
        var left = count
        val scratch = ByteArray(16 * 1024)
        while (left > 0) {
            val skipped = input.skip(left)
            if (skipped > 0) {
                left -= skipped
                continue
            }
            val n = input.read(scratch, 0, minOf(scratch.size.toLong(), left).toInt())
            if (n < 0) return
            left -= n
        }
    }

    private fun copy(input: InputStream, out: OutputStream, count: Long) {
        val buffer = ByteArray(16 * 1024)
        var left = count
        while (left > 0) {
            val n = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
            if (n < 0) return
            out.write(buffer, 0, n)
            left -= n
        }
    }

    /** One header line without its line end; null at the end of the stream. */
    private fun readLine(input: InputStream): String? {
        val line = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (line.size() == 0) null else line.toString("UTF-8")
            if (b == '\n'.code) return line.toString("UTF-8").trimEnd('\r')
            if (line.size() > 8192) return null
            line.write(b)
        }
    }

    private companion object {
        const val TAG = "BoxMedia"
        val TYPES = mapOf(
            "mp3" to "audio/mpeg", "m4a" to "audio/mp4", "aac" to "audio/aac", "wav" to "audio/wav",
            "flac" to "audio/flac", "ogg" to "audio/ogg", "oga" to "audio/ogg", "opus" to "audio/ogg"
        )
    }
}
