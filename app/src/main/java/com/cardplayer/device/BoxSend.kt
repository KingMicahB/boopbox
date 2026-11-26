package com.cardplayer.device

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import com.cardplayer.R
import com.cardplayer.data.Card
import com.cardplayer.data.SourceType
import com.cardplayer.util.MediaScan
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Puts a card on the BoopBox speaker box, so the box plays it by itself when the real card is tapped on it.
 *
 * The box keeps a card's sound files in `/cards/<UID>/` on its SD card (UID = the NFC card's own number, the
 * same one this app files the card under) and plays them in name order. So sending a card is copying the files
 * it plays there as `001.mp3`, `002.m4a`…, plus a `card.json` with their real names for later.
 * Only what is stored on this phone can go: a file, a folder, a playlist of files, an audiobook.
 */
object BoxSend {
    /** One sound file to put on the box. */
    class Track(val title: String, val extension: String, val length: Long, val open: () -> InputStream)

    /** The types the box's decoder plays, and the ones that are one of those under another name. */
    private val playable = setOf("mp3", "m4a", "aac", "wav", "flac", "ogg", "oga", "opus")
    private val sameAs = mapOf("m4b" to "m4a")
    private val byMime = mapOf(
        "audio/mpeg" to "mp3", "audio/mp3" to "mp3", "audio/mp4" to "m4a", "audio/m4a" to "m4a", "audio/x-m4a" to "m4a",
        "audio/aac" to "aac", "audio/wav" to "wav", "audio/x-wav" to "wav", "audio/flac" to "flac", "audio/ogg" to "ogg",
        "application/ogg" to "ogg", "audio/opus" to "opus"
    )
    private val uidPattern = Regex("[0-9A-F]{8,20}")

    /** The last box that answered: tried first next time. */
    @Volatile
    private var lastAddress: InetAddress? = null

    /**
     * Copies [card]'s sound files to the box and returns the box's name. [onProgress] hears 0..1.
     * Runs on a background thread. Throws IllegalStateException with a reason in words when it can't.
     */
    fun send(context: Context, card: Card, onProgress: (Float) -> Unit): String {
        if (!uidPattern.matches(card.uid)) throw IllegalStateException(context.getString(R.string.msg_box_not_nfc))
        try {
            val tracks = tracksOf(context, card)
            if (tracks.isEmpty()) throw IllegalStateException(context.getString(R.string.msg_box_nothing))
            val (box, info) = find(context)
            if (!info.sd) throw IllegalStateException(context.getString(R.string.msg_box_no_sd))
            sync(box, card.uid, card.displayName(context), tracks, card.chapters.map { it.startMs to it.title }, onProgress)
            return info.name
        } catch (e: BoxClient.Refused) {
            throw IllegalStateException(context.getString(R.string.msg_box_refused, e.message))
        } catch (e: IOException) {
            throw IllegalStateException(context.getString(R.string.msg_box_lost))
        } finally {
            File(context.cacheDir, COPIES).deleteRecursively()
        }
    }

    /**
     * Makes the box's folder for card [uid] hold exactly [tracks], in order. A file the box already has (same
     * place in the order, same type, same size) is left alone, so sending a card again after adding a song is quick.
     */
    fun sync(box: BoxClient, uid: String, name: String, tracks: List<Track>, chapters: List<Pair<Long, String>>, onProgress: (Float) -> Unit) {
        val folder = "/cards/$uid"
        val there = box.list(folder).filter { !it.dir }.associateBy { it.name }
        val names = tracks.mapIndexed { i, t -> "%03d.%s".format(i + 1, t.extension) }
        val total = tracks.sumOf { it.length }.coerceAtLeast(1)
        var sent = 0L
        var reported = 0L
        onProgress(0f)
        tracks.forEachIndexed { i, track ->
            if (there[names[i]]?.size == track.length) {
                sent += track.length
            } else {
                track.open().use { input ->
                    box.put("$folder/${names[i]}", track.length, input) { n ->
                        sent += n
                        if (sent - reported >= 128 * 1024) {
                            reported = sent
                            onProgress(sent.toFloat() / total)
                        }
                    }
                }
            }
            onProgress(sent.toFloat() / total)
        }
        // Songs the card no longer has (and an upload that was cut off).
        there.keys.filter { it !in names && it != CARD_FILE }.forEach { box.delete("$folder/$it") }
        val about = buildJsonObject {
            put("name", name)
            putJsonArray("tracks") {
                tracks.forEachIndexed { i, t -> add(buildJsonObject { put("file", names[i]); put("title", t.title) }) }
            }
            if (chapters.isNotEmpty()) putJsonArray("chapters") {
                chapters.forEach { (startMs, title) -> add(buildJsonObject { put("startMs", startMs); put("title", title) }) }
            }
        }
        val bytes = Json.encodeToString(JsonObject.serializer(), about).toByteArray()
        box.put("$folder/$CARD_FILE", bytes.size.toLong(), bytes.inputStream())
        onProgress(1f)
    }

    private const val CARD_FILE = "card.json"
    /** Folder in the cache for copies of files whose length the phone wouldn't tell. */
    private const val COPIES = "box-out"

    // ---------------------------------------------------------------- what the card plays

    private fun tracksOf(context: Context, card: Card): List<Track> {
        val sources: List<Pair<String, String>> = when (card.sourceType) { // uri to title
            SourceType.LOCAL_FILE -> listOf(card.uri to card.displayName(context))
            SourceType.LOCAL_FOLDER -> MediaScan.folderTracks(context, card.uri).map { it.uri to it.title }
            SourceType.PLAYLIST -> card.playlist.map { it.uri to it.title }
            else -> emptyList()
        }
        return sources.filter { (uri, _) -> uri.startsWith("content://") || uri.startsWith("file://") }.map { (s, title) ->
            val uri = Uri.parse(s)
            try {
                val length = lengthOf(context, uri)
                val fileName = (if (uri.scheme == "content") DocumentFile.fromSingleUri(context, uri)?.name else uri.lastPathSegment).orEmpty()
                val extension = extensionFor(fileName, if (uri.scheme == "content") context.contentResolver.getType(uri) else null)
                    ?: throw IllegalStateException(context.getString(R.string.msg_box_bad_type, fileName.ifEmpty { title }))
                if (length >= 0) {
                    Track(title, extension, length) { open(context, uri) }
                } else {
                    // The phone won't say how long it is and the box has to be told up front: take a copy and count.
                    val copy = File(context.cacheDir, COPIES).apply { mkdirs() }.let { File.createTempFile("track", ".$extension", it) }
                    open(context, uri).use { input -> copy.outputStream().use { input.copyTo(it) } }
                    Track(title, extension, copy.length()) { copy.inputStream() }
                }
            } catch (e: IllegalStateException) {
                throw e
            } catch (_: Exception) {
                // Deleted, moved, or the phone took back this app's leave to read it.
                throw IllegalStateException(context.getString(R.string.msg_boop_cant_read, title))
            }
        }
    }

    /** The type the box should be told the file is; null when it can't play it. */
    fun extensionFor(fileName: String, mime: String?): String? {
        val named = fileName.substringAfterLast('.', "").lowercase()
        val ext = sameAs[named] ?: named
        if (ext in playable) return ext
        val fromMime = mime?.lowercase()?.let { byMime[it] ?: MimeTypeMap.getSingleton()?.getExtensionFromMimeType(it) }
        return (sameAs[fromMime] ?: fromMime)?.takeIf { it in playable }
    }

    /** The file's length; -1 when the phone doesn't say. Throws when the file can't be read at all. */
    private fun lengthOf(context: Context, uri: Uri): Long {
        if (uri.scheme == "file") return File(uri.path!!).takeIf { it.isFile }?.length() ?: throw IOException("gone")
        return (context.contentResolver.openAssetFileDescriptor(uri, "r") ?: throw IOException("can't open")).use { it.length }
    }

    private fun open(context: Context, uri: Uri): InputStream =
        (if (uri.scheme == "file") File(uri.path!!).inputStream() else context.contentResolver.openInputStream(uri))
            ?: throw IOException("can't open $uri")

    // ---------------------------------------------------------------- finding the box

    /**
     * The box, on the phone's Wi-Fi: its own hotspot (where the box is the router, always at 192.168.4.1), or
     * the home network, where it announces itself as "_boopbox" and answers to the name boopbox.local.
     */
    private fun find(context: Context): Pair<BoxClient, BoxClient.Info> {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        val wifi: Network = cm.allNetworks.firstOrNull { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
            ?: throw IllegalStateException(context.getString(R.string.msg_box_no_wifi))
        val tried = mutableSetOf<InetAddress>()
        fun ask(address: InetAddress?): Pair<BoxClient, BoxClient.Info>? {
            if (address == null || !tried.add(address)) return null
            return try {
                val box = BoxClient(wifi.socketFactory, address)
                val info = box.info(timeoutMs = 2500)
                if (info.name.startsWith("BoopBox")) (box to info).also { lastAddress = address } else null
            } catch (_: Exception) {
                null
            }
        }
        val places: List<() -> InetAddress?> = listOf(
            { cm.getLinkProperties(wifi)?.routes?.mapNotNull { it.gateway }?.firstOrNull { it is Inet4Address && it.hostAddress == HOTSPOT_ADDRESS } },
            { lastAddress },
            { discover(context, 4000) },
            { try { wifi.getAllByName("boopbox.local").firstOrNull() } catch (_: Exception) { null } }
        )
        for (place in places) ask(place())?.let { return it }
        throw IllegalStateException(context.getString(R.string.msg_box_not_found))
    }

    private const val HOTSPOT_ADDRESS = "192.168.4.1"

    /** Listens on the network for a box announcing itself; null when none does within [timeoutMs]. */
    private fun discover(context: Context, timeoutMs: Long): InetAddress? {
        val nsd = context.getSystemService(NsdManager::class.java) ?: return null
        val found = LinkedBlockingQueue<InetAddress>()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(service: NsdServiceInfo) {
                try {
                    @Suppress("DEPRECATION")
                    nsd.resolveService(service, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(s: NsdServiceInfo, errorCode: Int) = Unit
                        override fun onServiceResolved(s: NsdServiceInfo) {
                            @Suppress("DEPRECATION")
                            s.host?.let { found.offer(it) }
                        }
                    })
                } catch (_: Exception) {
                }
            }

            override fun onServiceLost(service: NsdServiceInfo) = Unit
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        }
        return try {
            nsd.discoverServices("_boopbox._tcp", NsdManager.PROTOCOL_DNS_SD, listener)
            found.poll(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            null
        } finally {
            try {
                nsd.stopServiceDiscovery(listener)
            } catch (_: Exception) {
            }
        }
    }
}
