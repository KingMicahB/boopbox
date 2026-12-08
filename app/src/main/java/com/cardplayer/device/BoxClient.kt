package com.cardplayer.device

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URLEncoder
import javax.net.SocketFactory

/**
 * Talks to one BoopBox speaker box (device/firmware/boopbox): a small web server on the box that lists, takes
 * and deletes the files on its SD card.
 *
 * The box speaks plain HTTP at whatever address the home router (or its own hotspot) gave it. Android only lets
 * the usual HTTP clients do that when the whole app allows unencrypted traffic, so this speaks the few lines of
 * HTTP it needs over a socket of its own. [sockets] also ties the connection to the Wi-Fi network: on the box's
 * hotspot, which has no internet, Android would otherwise send it over mobile data.
 */
class BoxClient(
    private val sockets: SocketFactory,
    val address: InetAddress,
    private val port: Int = 80,
    /** On the home network the box only listens to the phone that carries the key of this visit (http.h). */
    private val key: String? = null
) {
    /** What the box says about itself (`GET /info`). */
    @Serializable
    data class Info(
        val name: String = "",
        val sd: Boolean = false,
        val sdFreeMB: Long = 0,
        /** The card lying on the box's reader right now ("" = none). */
        val card: String = "",
        val lastCard: String = ""
    )

    @Serializable
    data class Entry(val name: String, val dir: Boolean = false, val size: Long = 0)

    /** The box answered, but with an error: [message] is its own reason ("no SD card", …). */
    class Refused(val code: Int, message: String) : IOException(message)

    private class Reply(val code: Int, val text: String)

    fun info(timeoutMs: Int = 4000): Info = json.decodeFromString(Info.serializer(), ok(call("GET", "/info", timeoutMs = timeoutMs)))

    /** The files in [folder]; empty when the box has no such folder. */
    fun list(folder: String): List<Entry> {
        val reply = call("GET", "/files?path=" + encode(folder))
        if (reply.code == 404) return emptyList()
        return json.decodeFromString(ListSerializer(Entry.serializer()), ok(reply))
    }

    /** Deletes a file, or a folder and everything in it. Nothing there is fine. */
    fun delete(path: String) {
        val reply = call("DELETE", "/files?path=" + encode(path))
        if (reply.code != 404) ok(reply)
    }

    /**
     * Says one thing to the box, in the words of the Bluetooth link (link.h), over its hotspot instead: the box
     * has Bluetooth off while its hotspot is open. Returns what the box said back, one JSON object per line.
     */
    fun command(json: String): String {
        val bytes = json.toByteArray()
        BoxLog.toBox("WiFi", json)
        return ok(call("POST", "/cmd", bytes.size.toLong(), contentType = "application/json") { it.write(bytes) }).also { BoxLog.fromBox("WiFi", it) }
    }

    /** Writes [length] bytes from [source] to [path] on the box's SD card. [onSent] hears every chunk's size. */
    fun put(path: String, length: Long, source: InputStream, onSent: (Int) -> Unit = {}) {
        // The path goes in the address itself: the box only reads "?path=" once an upload's body has arrived.
        val target = "/files" + path.split('/').joinToString("/") { encode(it).replace("+", "%20") }
        BoxLog.toBox("WiFi", "PUT $path ($length bytes)")
        val began = System.currentTimeMillis()
        ok(call("PUT", target, length, timeoutMs = 60_000) { out ->
            val buffer = ByteArray(16 * 1024)
            var left = length
            while (left > 0) {
                val n = source.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                if (n < 0) throw IOException("file ended early")
                out.write(buffer, 0, n)
                left -= n
                onSent(n)
            }
        })
        val took = (System.currentTimeMillis() - began).coerceAtLeast(1)
        BoxLog.fromBox("WiFi", "took $path in $took ms (${length / 1024 * 1000 / took} KB/s)")
    }

    private fun ok(reply: Reply): String {
        if (reply.code in 200..299) return reply.text
        val reason = try {
            json.decodeFromString(BoxError.serializer(), reply.text).error
        } catch (_: Exception) {
            null
        }
        throw Refused(reply.code, reason ?: "error ${reply.code}")
    }

    @Serializable
    private data class BoxError(val error: String? = null)

    private fun call(
        method: String,
        target: String,
        length: Long = 0,
        timeoutMs: Int = 20_000,
        contentType: String = "application/octet-stream",
        body: ((OutputStream) -> Unit)? = null
    ): Reply {
        sockets.createSocket().use { socket ->
            socket.connect(InetSocketAddress(address, port), minOf(timeoutMs, 5000))
            socket.soTimeout = timeoutMs
            val out = BufferedOutputStream(socket.getOutputStream(), 32 * 1024)
            val head = StringBuilder("$method $target HTTP/1.1\r\nHost: ${address.hostAddress}\r\nConnection: close\r\n")
            if (key != null) head.append("X-Box-Key: $key\r\n")
            if (body != null) head.append("Content-Type: $contentType\r\nContent-Length: $length\r\n")
            out.write(head.append("\r\n").toString().toByteArray(Charsets.US_ASCII))
            body?.invoke(out)
            out.flush()
            return readReply(BufferedInputStream(socket.getInputStream()))
        }
    }

    private fun readReply(input: InputStream): Reply {
        val status = readLine(input) ?: throw IOException("no answer")
        val code = status.split(' ').getOrNull(1)?.toIntOrNull() ?: throw IOException("not a box: $status")
        var length = -1
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0 && line.substring(0, colon).equals("Content-Length", ignoreCase = true)) length = line.substring(colon + 1).trim().toIntOrNull() ?: -1
        }
        val text = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        // With no length given the answer ends when the box hangs up. Answers are small; a megabyte is not one.
        var left = if (length >= 0) length else MAX_REPLY
        while (left > 0) {
            val n = input.read(buffer, 0, minOf(buffer.size, left))
            if (n < 0) break
            text.write(buffer, 0, n)
            left -= n
        }
        return Reply(code, text.toString("UTF-8"))
    }

    /** One header line without its line end; null at the end of the stream. */
    private fun readLine(input: InputStream): String? {
        val line = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (line.size() == 0) null else line.toString("UTF-8")
            if (b == '\n'.code) return line.toString("UTF-8").trimEnd('\r')
            if (line.size() > 8192) throw IOException("not a box")
            line.write(b)
        }
    }

    private fun encode(path: String) = URLEncoder.encode(path, "UTF-8")

    private companion object {
        const val MAX_REPLY = 1024 * 1024
        val json = Json { ignoreUnknownKeys = true }
    }
}
