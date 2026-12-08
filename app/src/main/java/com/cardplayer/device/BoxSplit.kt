package com.cardplayer.device

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer

/**
 * Cuts one long sound file (an audiobook: a single .m4b of hundreds of megabytes) into a file per chapter for
 * the speaker box.
 *
 * Why: the box plays a card's first song straight from the phone while the card is still being copied. A whole
 * audiobook in one file defeats that: its list of contents alone is megabytes long (and may sit at the far end),
 * the box cannot get through it in time and never starts; and until the very last byte has landed, nothing of the
 * book is on the box. Chapter by chapter, the first one starts in a moment, each one that has landed stays, and
 * the knob on the box skips chapters.
 *
 * Nothing is re-encoded: the sound is copied as it is into new small files, so it sounds exactly the same. A
 * chapter is only cut when it is asked for (by the box, to play it, or by the copying), one at a time, and its
 * file is thrown away once it has been sent: the phone never needs room for the whole book twice.
 *
 * (A book whose sound is far bigger than talking needs is made smaller on the way, piece by piece: [BoxShrink].
 * It is cut at the same places, and this plain cutting is what it falls back on.)
 */
object BoxSplit {
    private const val TAG = "BoxSplit"

    /** Files shorter than this are sent as they are. */
    const val WORTH_SPLITTING_BYTES = 60L * 1024 * 1024
    /** A book with no chapters of its own is cut into parts of this length. */
    private const val PART_MS = 10 * 60_000L

    /** What the extractor says about a sound file. */
    internal class Source(val durationMs: Long, val mime: String) {
        /** Can its sound be copied into new files as it is? (Only AAC, the sound of an .m4a / .m4b.) */
        val cuttable: Boolean get() = mime == MediaFormat.MIMETYPE_AUDIO_AAC
    }

    /** Looks into the file at [uri]; null when the phone can't read it as sound, or can't say how long it is. */
    internal fun look(context: Context, uri: Uri): Source? {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(context, uri, null)
            val track = audioTrack(extractor) ?: return null
            val format = extractor.getTrackFormat(track)
            val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
            val duration = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) / 1000 else 0
            if (duration <= 0) null else Source(duration, mime)
        } catch (e: Exception) {
            BoxLog.trouble(TAG, "could not look into the file to cut it", e)
            null
        } finally {
            extractor.release()
        }
    }

    /** As [look]; null as well when it is not something this can cut (not AAC in MP4). */
    private fun probe(context: Context, uri: Uri): Source? {
        val source = look(context, uri) ?: return null
        if (!source.cuttable) {
            BoxLog.note(TAG, "not cutting it into chapters: it is ${source.mime}")
            return null
        }
        return source
    }

    internal fun audioTrack(extractor: MediaExtractor): Int? =
        (0 until extractor.trackCount).firstOrNull { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/") }

    /**
     * The file at [uri] as one track per chapter ([chapters]: where each begins, in milliseconds, and its name),
     * or per ten minutes when it has none. Null = send it whole after all. [length] is the file's size, for
     * guessing how big each piece will be before it has been cut.
     */
    fun pieces(context: Context, uri: Uri, title: String, length: Long, chapters: List<Pair<Long, String>>, folder: File): List<BoxSend.Track>? {
        val source = probe(context, uri) ?: return null
        val parts = plan(title, source.durationMs, chapters) ?: return null
        folder.mkdirs()
        BoxLog.note(TAG, "cutting \"$title\" into ${parts.size} pieces as they are needed")
        return parts.mapIndexed { i, part ->
            val piece = Piece(context, uri, part.startMs, part.endMs, File(folder, "piece%03d.m4a".format(java.util.Locale.ROOT, i + 1)))
            BoxSend.Track(
                title = part.title,
                extension = "m4a",
                estimate = (length * (part.endMs - part.startMs) / source.durationMs).coerceAtLeast(1),
                measure = { piece.file().length() },
                open = { piece.file().inputStream() },
                release = { piece.drop() }
            ).also { it.startMs = part.startMs }
        }
    }

    /** One piece of a long file: from [startMs] up to [endMs], under the name [title]. */
    class Part(val startMs: Long, val endMs: Long, val title: String)

    /**
     * Where a file of [durationMs] called [title] is cut: at its [chapters] (where each begins, in milliseconds,
     * and its name), or every ten minutes when it has none. Null = it would stay in one piece.
     */
    fun plan(title: String, durationMs: Long, chapters: List<Pair<Long, String>>): List<Part>? {
        val starts = chapters.filter { it.first in 0 until durationMs }.sortedBy { it.first }.toMutableList()
        if (starts.size < 2) {
            starts.clear()
            var at = 0L
            var n = 1
            while (at < durationMs) {
                starts += at to "$title · $n"
                at += PART_MS
                n++
            }
        } else if (starts.first().first > 1000) {
            starts.add(0, 0L to title)  // what comes before the first chapter is not left out
        }
        if (starts.size < 2) return null
        return starts.mapIndexed { i, (startMs, name) ->
            Part(startMs, starts.getOrNull(i + 1)?.first ?: durationMs, name.ifBlank { "$title · ${i + 1}" })
        }
    }

    /** One chapter's own file: made when first asked for, made again if it was thrown away meanwhile. */
    private class Piece(val context: Context, val uri: Uri, val startMs: Long, val endMs: Long, val target: File) {
        @Synchronized
        fun file(): File {
            if (!target.isFile || target.length() == 0L) cut(context, uri, startMs, endMs, target)
            return target
        }

        @Synchronized
        fun drop() {
            target.delete()
        }
    }

    /** Copies the sound from [startMs] up to [endMs] of the file at [uri], as it is, into the new file [target]. */
    internal fun cut(context: Context, uri: Uri, startMs: Long, endMs: Long, target: File) {
        val began = System.currentTimeMillis()
        val part = File(target.path + ".part")
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        try {
            extractor.setDataSource(context, uri, null)
            val track = audioTrack(extractor) ?: throw IOException("no sound in it")
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            muxer = MediaMuxer(part.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val out = muxer.addTrack(format)
            muxer.start()
            val startUs = startMs * 1000
            val endUs = endMs * 1000
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            val buffer = ByteBuffer.allocate(maxOf(256 * 1024, if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 0))
            val info = MediaCodec.BufferInfo()
            var samples = 0
            while (true) {
                val size = extractor.readSampleData(buffer, 0)
                val time = extractor.sampleTime
                if (size < 0 || time < 0 || time >= endUs) break
                if (time >= startUs - 30_000) {  // (a seek may land a frame early: that frame belongs to the chapter before)
                    info.set(0, size, maxOf(0, time - startUs), MediaCodec.BUFFER_FLAG_KEY_FRAME)
                    muxer.writeSampleData(out, buffer, info)
                    samples++
                }
                if (!extractor.advance()) break
            }
            if (samples == 0) throw IOException("nothing between ${startMs / 1000} s and ${endMs / 1000} s")
            muxer.stop()
            muxer.release()
            muxer = null
            target.delete()
            if (!part.renameTo(target)) throw IOException("could not keep the piece")
            BoxLog.note(TAG, "cut ${target.name}: ${startMs / 1000}-${endMs / 1000} s, ${target.length() / 1024} KB in ${System.currentTimeMillis() - began} ms")
        } catch (e: Exception) {
            part.delete()
            BoxLog.trouble(TAG, "could not cut ${target.name}", e)
            throw if (e is IOException) e else IOException(e.message ?: "could not cut the chapter", e)
        } finally {
            try {
                muxer?.release()
            } catch (_: Exception) {
            }
            extractor.release()
        }
    }
}
