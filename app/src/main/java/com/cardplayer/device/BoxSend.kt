package com.cardplayer.device

import android.content.Context
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import com.cardplayer.BoopBoxApp
import com.cardplayer.R
import com.cardplayer.data.AppSettings
import com.cardplayer.data.Card
import com.cardplayer.data.SourceType
import com.cardplayer.util.MediaScan
import com.cardplayer.yoto.yotoPrettyTitle
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.File
import java.io.IOException
import java.io.InputStream

/**
 * Puts a card on the BoopBox speaker box, so the box plays it by itself when the real card is tapped on it.
 *
 * (How the phone gets to the box, over Bluetooth and then the box's Wi-Fi hotspot, is [BoxManager.sendCard].)
 *
 * The box keeps a card's sound files in `/cards/<UID>/` on its SD card (UID = the NFC card's own number, the
 * same one this app files the card under) and plays them in name order. So sending a card is copying the files
 * it plays there as `001.mp3`, `002.m4a`…, plus a `card.json` with their real names for later.
 * Only what is stored on this phone can go: a file, a folder, a playlist of files, an audiobook.
 */
object BoxSend {
    /** One sound file to put on the box. */
    class Track(
        val title: String,
        val extension: String,
        /** About how big it is, for the progress bar, when finding out exactly is work (a chapter that is yet to be cut). */
        val estimate: Long,
        measure: () -> Long,
        val open: () -> InputStream,
        /** Called when the file has been sent: whatever was made for it on the phone can go. */
        val release: () -> Unit = {},
        /**
         * Its exact size as far as it can be told without making the file (a piece of a book that is made smaller
         * on the way, [BoxShrink]: what it came to the last time it was made). Null = not known that way.
         */
        val remembered: () -> Long? = { null }
    ) {
        constructor(title: String, extension: String, length: Long, open: () -> InputStream) : this(title, extension, length, { length }, open)

        /** Its exact size in bytes (worked out when first asked). */
        val length: Long by lazy(measure)

        /**
         * What the phone's own player calls the sound this song is (or is a piece of), and how far into it this
         * song begins: lets a place in a book be carried between phone and box ([BoxPlace]). Null = not known.
         */
        var mediaId: String? = null
        var startMs: Long = 0
    }

    /** The types the box's decoder plays, and the ones that are one of those under another name. */
    private val playable = setOf("mp3", "m4a", "aac", "wav", "flac", "ogg", "oga", "opus")
    private val sameAs = mapOf("m4b" to "m4a")
    private val byMime = mapOf(
        "audio/mpeg" to "mp3", "audio/mp3" to "mp3", "audio/mp4" to "m4a", "audio/m4a" to "m4a", "audio/x-m4a" to "m4a",
        "audio/aac" to "aac", "audio/wav" to "wav", "audio/x-wav" to "wav", "audio/flac" to "flac", "audio/ogg" to "ogg",
        "application/ogg" to "ogg", "audio/opus" to "opus"
    )
    /**
     * What the box can keep a card under: a real NFC card's number, as the box reads it too, or the name the app
     * gives a card that has no sticker yet ("shelf<number>": it can only be started from the phone).
     */
    val uidPattern = Regex("[0-9A-Za-z]{4,20}")

    /**
     * Makes the box's folder for card [uid] hold exactly [tracks], in order. A file the box already has (same
     * place in the order, same type, same size) is left alone, so sending a card again after adding a song is quick.
     */
    fun sync(box: BoxClient, uid: String, name: String, tracks: List<Track>, chapters: List<Pair<Long, String>>, onProgress: (Float) -> Unit) {
        val folder = "/cards/$uid"
        val there = box.list(folder).filter { !it.dir }.associateBy { it.name }
        val names = fileNames(tracks)
        val total = tracks.sumOf { it.estimate }.coerceAtLeast(1)
        var sent = 0L
        var reported = 0L
        onProgress(0f)
        tracks.forEachIndexed { i, track ->
            // (The remembered size is asked first: a piece that has to be made to be measured is then not made
            // just to find that the box has it.)
            val had = there[names[i]]?.size
            if (had != null && (had == track.remembered() || had == track.length)) {
                sent += had
            } else {
                track.open().use { input ->
                    box.put("$folder/${names[i]}", track.length, input) { n ->
                        sent += n
                        if (sent - reported >= 128 * 1024) {
                            reported = sent
                            onProgress((sent.toFloat() / total).coerceAtMost(1f))
                        }
                    }
                }
            }
            track.release()
            onProgress((sent.toFloat() / total).coerceAtMost(1f))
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

    /** What the box calls a card's songs: "001.mp3", "002.m4a"… (digits as the box reads them, whatever the phone's language). */
    fun fileNames(tracks: List<Track>): List<String> = tracks.mapIndexed { i, t -> "%03d.%s".format(java.util.Locale.ROOT, i + 1, t.extension) }

    /**
     * What lifting [card] off the box does, in the box's words (link.h, `{"c":"lift"}`): the box's own rule
     * ([AppSettings.boxCardRemoved]), or with "phone" the same choice as for lifting it off the phone (the card's
     * own, else the app's default, or the "for all cards" override). The time to put it back is the phone's.
     */
    fun liftCommand(card: Card, settings: AppSettings): JsonObject = buildJsonObject {
        put("c", "lift")
        put("uid", card.uid)
        put("mode", when (settings.boxCardRemoved) {
            "pause", "stop" -> settings.boxCardRemoved  // the box's own rule, the same for every card
            else -> when (card.removedMode(settings)) {
                "stop" -> "stop"
                "pause" -> "pause"
                else -> "keep"
            }
        })
        put("grace", settings.cardRemovedGraceSeconds.coerceIn(0, 30))
        // Put on again later: carries on where it was, or starts over (the card's "continue" choice).
        put("again", if (card.continues) "continue" else "restart")
        put("shuffle", if (card.shuffle) 1 else 0)
        put("sleep", card.sleepMinutes.coerceIn(0, 600))
    }

    private const val CARD_FILE = "card.json"
    /** Folder in the cache for copies of files whose length the phone wouldn't tell. */
    private const val COPIES = "box-out"

    // ---------------------------------------------------------------- what the card plays

    /**
     * The sound files [card] plays that are stored on this phone, in order. Empty = nothing the box could play.
     *
     * Podcast and Yoto cards go by the copies the phone has downloaded (the newest episode; a Yoto card's tracks):
     * [prepare] fetches what is missing first. The box gets files, as for any other card, so it plays them later
     * with no phone and no internet.
     */
    fun tracksOf(context: Context, card: Card): List<Track> {
        if (card.sourceType == SourceType.PODCAST || card.sourceType == SourceType.YOTO) return downloadedTracks(context, card)
        val sources: List<Pair<String, String>> = when (card.sourceType) { // uri to title
            SourceType.LOCAL_FILE -> {
                // A long audiobook goes chapter by chapter (see BoxSplit), made smaller if it is very big (BoxShrink).
                chaptersOf(context, card)?.let { return it }
                listOf(card.uri to card.displayName(context))
            }
            SourceType.LOCAL_FOLDER -> MediaScan.folderTracks(context, card.uri).map { it.uri to it.title }
            SourceType.PLAYLIST -> card.playlist.map { it.uri to it.title }
            else -> emptyList()
        }
        val local = sources.filter { (uri, _) -> uri.startsWith("content://") || uri.startsWith("file://") }
        // A book that is a folder of files (a chapter each): made smaller on the way like a book in one file.
        if (card.sourceType == SourceType.LOCAL_FOLDER && card.audiobook && local.isNotEmpty()) {
            try {
                val files = local.map { (s, title) -> Uri.parse(s) to title }
                val bytes = files.sumOf { (uri, _) -> lengthOf(context, uri).coerceAtLeast(0) }
                BoxShrink.folder(context, files, bytes, card.uri, File(context.cacheDir, COPIES), card.uid)?.let { small ->
                    return small.onEachIndexed { i, track -> track.mediaId = local[i].first }
                }
            } catch (_: Exception) {
                // (not this time: as they are, below)
            }
        }
        return local.map { (s, title) ->
            val uri = Uri.parse(s)
            try {
                val length = lengthOf(context, uri)
                val fileName = (if (uri.scheme == "content") DocumentFile.fromSingleUri(context, uri)?.name else uri.lastPathSegment).orEmpty()
                val extension = extensionFor(fileName, if (uri.scheme == "content") context.contentResolver.getType(uri) else null)
                    ?: throw IllegalStateException(context.getString(R.string.msg_box_bad_type, fileName.ifEmpty { title }))
                if (length >= 0) {
                    Track(title, extension, length) { open(context, uri) }.also { it.mediaId = s }
                } else {
                    // The phone won't say how long it is and the box has to be told up front: take a copy and count.
                    val copy = File(context.cacheDir, COPIES).apply { mkdirs() }.let { File.createTempFile("track", ".$extension", it) }
                    open(context, uri).use { input -> copy.outputStream().use { input.copyTo(it) } }
                    Track(title, extension, copy.length()) { copy.inputStream() }.also { it.mediaId = s }
                }
            } catch (e: IllegalStateException) {
                throw e
            } catch (_: Exception) {
                // Deleted, moved, or the phone took back this app's leave to read it.
                throw IllegalStateException(context.getString(R.string.msg_boop_cant_read, title))
            }
        }
    }

    /**
     * [card]'s one long file as a track per chapter, or null when it is to be sent whole. An audiobook whose
     * sound is much bigger than talking needs comes back as small pieces instead ([BoxShrink]).
     */
    private fun chaptersOf(context: Context, card: Card): List<Track>? {
        if (!card.uri.startsWith("content://") && !card.uri.startsWith("file://")) return null
        return try {
            val uri = Uri.parse(card.uri)
            val length = lengthOf(context, uri)
            val fileName = (if (uri.scheme == "content") DocumentFile.fromSingleUri(context, uri)?.name else uri.lastPathSegment).orEmpty()
            val extension = extensionFor(fileName, if (uri.scheme == "content") context.contentResolver.getType(uri) else null)
            if (extension == null || length <= 0) return null
            val title = card.displayName(context)
            val marks = card.chapters.map { it.startMs to it.title }
            val folder = File(context.cacheDir, COPIES)
            // Someone reading aloud, in far more bytes than that needs: made smaller on the way, piece by piece.
            val spoken = card.audiobook || fileName.endsWith(".m4b", ignoreCase = true)
            // (Every piece is a stretch of the one sound the phone plays for this card: its startMs says where.)
            BoxShrink.pieces(context, uri, title, length, spoken, marks, folder, card.uid)?.let { pieces -> return pieces.onEach { it.mediaId = card.uri } }
            if (extension != "m4a" || length < BoxSplit.WORTH_SPLITTING_BYTES) return null
            BoxSplit.pieces(context, uri, title, length, marks, File(folder, "pieces-" + card.uid))?.onEach { it.mediaId = card.uri }
        } catch (_: Exception) {
            null
        }
    }

    /** Can this kind of card go on the box at all? (Links into other apps and plain web streams can't.) */
    fun canSend(card: Card): Boolean = when (card.sourceType) {
        SourceType.LOCAL_FILE, SourceType.LOCAL_FOLDER, SourceType.PLAYLIST, SourceType.PODCAST, SourceType.YOTO -> true
        else -> false
    }

    /**
     * Downloads to the phone what a podcast or Yoto card needs before it can be sent (needs the internet; a long
     * episode takes a while). Nothing to do for cards whose files are on the phone anyway. Failing is not an
     * error here: [tracksOf] then finds less, or nothing.
     */
    suspend fun prepare(context: Context, card: Card) {
        val player = BoopBoxApp.get(context).player
        try {
            when (card.sourceType) {
                SourceType.PODCAST -> player.podcastCache.refresh(card, download = true)
                    ?: player.podcastCache.loadFeed(card.uri)?.let { player.podcastCache.ensureCurrent(card, it, download = true) }
                SourceType.YOTO -> (player.yoto.card(card.uri) ?: player.yoto.cachedCard(card.uri))?.let { player.downloadYoto(card, it) }
                else -> {}
            }
        } catch (_: Exception) {
        }
    }

    private fun downloadedTracks(context: Context, card: Card): List<Track> {
        val player = BoopBoxApp.get(context).player
        val found = mutableListOf<Pair<String, File>>()
        val ids = mutableListOf<String>()  // what the phone's player calls each of them
        if (card.sourceType == SourceType.PODCAST) {
            val feed = player.podcastCache.loadFeed(card.uri) ?: return emptyList()
            val episode = player.podcastCache.targetEpisode(card, feed) ?: return emptyList()
            player.podcastCache.cachedFile(card.uri, episode.url)?.let {
                found += episode.title to it
                ids += episode.url
            }
        } else {
            val detail = player.yoto.cachedCard(card.uri) ?: return emptyList()
            val chapters = if (detail.category == "podcast") detail.chapters.take(1) else detail.chapters
            for (ch in chapters) {
                ch.tracks.forEachIndexed { i, t ->
                    val file = player.podcastCache.cachedFileKeyed("yoto:" + card.uri, ch.key + "/" + t.key) ?: return@forEachIndexed
                    val title = yotoPrettyTitle(ch.title) + if (ch.tracks.size > 1) " · " + (t.title ?: (i + 1).toString()) else ""
                    found += title to file
                    ids += ch.key + "/" + t.key
                }
            }
        }
        // (Downloads are kept without a type in their name: the first bytes say what they are.)
        return found.mapIndexedNotNull { i, (title, file) ->
            sniffExtension(file)?.let { ext -> Track(title, ext, file.length()) { file.inputStream() }.also { it.mediaId = ids[i] } }
        }
    }

    /** What kind of sound file this is, by how it begins; null when the box can't play it. */
    fun sniffExtension(file: File): String? {
        val head = ByteArray(12)
        val n = try {
            file.inputStream().use { it.read(head) }
        } catch (_: Exception) {
            return null
        }
        if (n < 12) return null
        fun at(i: Int, text: String) = text.indices.all { head[i + it] == text[it].code.toByte() }
        return when {
            at(4, "ftyp") -> "m4a"
            at(0, "ID3") || (head[0] == 0xFF.toByte() && (head[1].toInt() and 0xE0) == 0xE0 && (head[1].toInt() and 0x06) != 0) -> "mp3"
            at(0, "OggS") -> "ogg"
            at(0, "fLaC") -> "flac"
            at(0, "RIFF") && at(8, "WAVE") -> "wav"
            head[0] == 0xFF.toByte() && (head[1].toInt() and 0xF6) == 0xF0 -> "aac"
            else -> null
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
}
