package com.cardplayer.device

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.IOException
import java.util.Collections
import java.util.Locale
import java.util.WeakHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Makes a long spoken book smaller before it goes to the speaker box.
 *
 * Why: the box's Wi-Fi takes about 600 KB a second, so a 1 GB audiobook is half an hour of copying. Someone
 * reading aloud does not need music's quality: one channel (mono), half the usual sample rate and about
 * [BIT_RATE] bits a second is plenty, and at that the same book is a tenth of the size or less.
 *
 * How: the book is cut at the same places as [BoxSplit] cuts it (its chapters, or every ten minutes), and each
 * piece is played into a new small .m4a file ([BoxTranscode]) when it is first asked for: by the box, to play it
 * straight from the phone, or by the copying. While one piece is being asked for, the next few are already being
 * made on other threads, so the copying is not left waiting. A piece's file is thrown away once it has been
 * sent, and how big it came out is written down ([BoxShrinkIndex]), so that sending the same book again does not
 * have to make every piece again just to see that the box has it.
 *
 * Whatever goes wrong, the card is still sent: a file the phone can't play into a smaller one goes as it would
 * have gone before, and a single piece that fails is cut out as it is ([BoxSplit.cut]) when the file allows it.
 *
 * (What decides and plans here knows nothing of Android, so it is tested on a computer: BoxShrinkTest.)
 */
object BoxShrink {
    private const val TAG = "BoxShrink"

    /** The sound a piece is made into: AAC, one channel, this many bits a second. */
    const val BIT_RATE = 32_000
    /** A file that is already about this small (in kilobits a second) is left as it is. */
    const val SMALL_ENOUGH_KBPS = 48
    /** A file that is not marked as an audiobook is only taken for one when it is at least this long. */
    const val BOOK_LENGTH_MS = 2 * 60 * 60_000L
    /** Changed whenever pieces would come out differently, so sizes remembered from before are not believed. */
    private const val VERSION = 1
    /** The sample rates a piece may have (what the box's AAC decoder and Android's encoder both take). */
    private val rates = setOf(8000, 11025, 12000, 16000, 22050, 24000, 32000)
    /** Before a book is planned, this much of it is made small as a test of whether this phone can. */
    private const val TRIAL_MS = 1500L

    /** Told to a piece that is being made ahead of time when nobody wants it any more. */
    class Stopped : IOException("stopped")

    // ---------------------------------------------------------------- deciding (no Android here)

    /** About how many kilobits a second a file of [bytes] and [durationMs] is. */
    fun kbps(bytes: Long, durationMs: Long): Long = if (durationMs <= 0) 0 else bytes * 8 / durationMs

    /**
     * Should a file of [bytes] and [durationMs] be made smaller? Only someone talking: a card marked as an
     * audiobook ([spoken]), or else a single file that is both big ([BoxSplit.WORTH_SPLITTING_BYTES]) and hours
     * long, which a song or an album in one file never is. And only when there is a lot to gain.
     */
    fun wanted(spoken: Boolean, bytes: Long, durationMs: Long): Boolean {
        if (durationMs <= 0) return false
        if (!spoken && (bytes < BoxSplit.WORTH_SPLITTING_BYTES || durationMs < BOOK_LENGTH_MS)) return false
        return kbps(bytes, durationMs) > SMALL_ENOUGH_KBPS
    }

    /**
     * By how much sound of [rate] samples a second is thinned out: every 2nd sample of 44.1 or 48 kHz is kept
     * (22.05 / 24 kHz), all of what is 32 kHz or less. Null = a rate this can't make a piece from.
     */
    fun divisor(rate: Int): Int? {
        if (rate <= 0) return null
        val by = if (rate <= 32000) 1 else (rate + 23999) / 24000
        return by.takeIf { rate % it == 0 && rate / it in rates }
    }

    /**
     * Which samples of a block belong to a piece: the block has [frames] samples, [rate] a second, the first one
     * at [atUs] (microseconds into the book); the piece runs from [startUs] up to [endUs]. Returns the first to
     * keep and the one after the last (the same number twice = none).
     */
    fun keep(atUs: Long, frames: Int, rate: Int, startUs: Long, endUs: Long): Pair<Int, Int> {
        fun firstAtOrAfter(us: Long) = (((us - atUs) * rate + 999_999) / 1_000_000).coerceIn(0, frames.toLong()).toInt()
        val from = firstAtOrAfter(startUs)
        return from to maxOf(from, firstAtOrAfter(endUs))
    }

    /** About how big a piece of [durationMs] comes out, for the progress bar before it has been made. */
    fun estimate(durationMs: Long): Long = durationMs * BIT_RATE / 8000 * 103 / 100 + 4096

    /** What a book goes by in [BoxShrinkIndex]: another file, or another way of shrinking, is another book. */
    fun bookKey(uri: String, bytes: Long): String = "v$VERSION|$BIT_RATE|$bytes|$uri"

    /**
     * Turns decoded sound into what the encoder is given: all channels mixed into one, and only every
     * [factor]th sample kept. Before samples are left out, everything too high-pitched for the new rate is
     * filtered away (else it would come back as a whistling that was never there).
     *
     * Fed block after block; what a block's end still needs from the next is kept in between.
     */
    class Downsampler(private val channels: Int, private val factor: Int) {
        private val taps = lowPass(factor)
        private var held = FloatArray(0)

        /**
         * Takes the samples [from] up to [to] of [pcm] (16-bit, the channels one after another for each sample)
         * and returns the mono samples that are ready.
         */
        fun feed(pcm: ShortArray, from: Int, to: Int): ShortArray {
            val frames = (to - from).coerceAtLeast(0)
            val mono = FloatArray(held.size + frames)
            held.copyInto(mono)
            for (f in 0 until frames) {
                var sum = 0
                val base = (from + f) * channels
                for (c in 0 until channels) sum += pcm[base + c]
                mono[held.size + f] = sum.toFloat() / channels
            }
            if (factor == 1) return ShortArray(frames) { toShort(mono[it]) }
            val count = if (mono.size >= taps.size) (mono.size - taps.size) / factor + 1 else 0
            val out = ShortArray(count)
            for (k in 0 until count) {
                var sum = 0f
                val base = k * factor
                for (t in taps.indices) sum += mono[base + t] * taps[t]
                out[k] = toShort(sum)
            }
            held = mono.copyOfRange(count * factor, mono.size)
            return out
        }

        private fun toShort(value: Float): Short = value.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()

        private companion object {
            /** The filter: lets through what the new rate can carry (a "windowed sinc", adding up to exactly 1). */
            fun lowPass(factor: Int): FloatArray {
                if (factor == 1) return floatArrayOf(1f)
                val n = 24 * factor + 1
                val cutoff = 0.44 / factor  // as a part of the old sample rate; the new rate carries up to 0.5 / factor
                val mid = (n - 1) / 2.0
                val raw = DoubleArray(n) { i ->
                    val x = i - mid
                    val sinc = if (x == 0.0) 2 * cutoff else sin(2 * PI * cutoff * x) / (PI * x)
                    sinc * (0.54 - 0.46 * cos(2 * PI * i / (n - 1)))
                }
                val sum = raw.sum()
                return FloatArray(n) { (raw[it] / sum).toFloat() }
            }
        }
    }

    // ---------------------------------------------------------------- the pieces of one book (no Android here)

    /**
     * One book's pieces, each made when it is first asked for.
     *
     * [parts] is where the book is cut; the pieces' files go into [folder]. [shrink] makes one part into the
     * given new file, asking now and then whether it is still wanted and throwing [Stopped] when it is not;
     * [plain], when the file allows it, makes the part without shrinking, for when [shrink] fails. [ahead] is how
     * many pieces beyond the one asked for are started on other threads, which [later] puts work on. [index]
     * remembers the sizes under [book].
     */
    class Pieces(
        parts: List<BoxSplit.Part>,
        private val folder: File,
        private val index: BoxShrinkIndex?,
        private val book: String,
        private val ahead: Int,
        private val later: (() -> Unit) -> Unit,
        private val shrink: (BoxSplit.Part, File, () -> Boolean) -> Unit,
        private val plain: ((BoxSplit.Part, File) -> Unit)?,
        /** The parts are files of their own (a folder), not stretches of one file: two may span the same time, so each is told apart by its number. */
        private val numbered: Boolean = false
    ) {
        /** Goes up whenever [stop] is called: what was started ahead of time before that gives up. */
        private val stops = AtomicInteger()
        private val pieces = parts.mapIndexed { i, part -> Piece(part, i + 1) }

        /** The pieces as the songs of a card, in order. */
        val tracks: List<BoxSend.Track> = pieces.mapIndexed { i, piece ->
            BoxSend.Track(
                title = piece.part.title,
                extension = "m4a",
                estimate = index?.sizeOf(book, piece.key) ?: estimate(piece.part.endMs - piece.part.startMs),
                measure = { file(i).length() },
                open = { file(i).inputStream() },
                release = { piece.drop() },
                remembered = { index?.sizeOf(book, piece.key) }
            ).also { it.startMs = piece.part.startMs }
        }

        /**
         * Starts on the first piece now, before anybody asks: by the time the box is on Wi-Fi and wants it, it
         * is ready or nearly. Not when it has been made before: then the box most likely has it.
         */
        fun warmUp() {
            val first = pieces.firstOrNull() ?: return
            if (index?.sizeOf(book, first.key) == null) start(first)
        }

        /** Gives up on what is being made ahead of time. A piece that is asked for after this is still made. */
        fun stop() {
            stops.incrementAndGet()
        }

        private fun file(i: Int): File {
            // The next few first: they are made while this one is, and while it is being sent.
            for (next in i + 1..minOf(i + ahead, pieces.lastIndex)) start(pieces[next])
            return pieces[i].make(null)
        }

        private fun start(piece: Piece) {
            if (piece.started || piece.sent || piece.ready) return
            piece.started = true
            val round = stops.get()
            later {
                try {
                    if (!piece.sent) piece.make(round)
                } catch (_: Stopped) {
                } catch (e: Exception) {
                    // (Tried again, and answered for, when the piece is asked for.)
                    BoxLog.note(TAG, "could not make ${piece.target.name} ahead of time: ${e.message}")
                } finally {
                    piece.started = false
                }
            }
        }

        private inner class Piece(val part: BoxSplit.Part, number: Int) {
            val target = File(folder, "small%03d.m4a".format(Locale.ROOT, number))
            val key = "${part.startMs}-${part.endMs}" + if (numbered) "#$number" else ""
            /** Waiting to be made, or being made, ahead of time. */
            @Volatile
            var started = false
            /** The box has it: it is not made ahead of time any more. */
            @Volatile
            var sent = false
            /** Shrinking it failed once: it is cut out as it is from now on. */
            private var plainOnly = false

            val ready: Boolean get() = target.isFile && target.length() > 0

            /**
             * The piece's file, made now if it is not there (one maker at a time: whoever else asks waits for it).
             * [round] is null when the piece is needed now, else the [stops] it was started ahead of time under.
             */
            @Synchronized
            fun make(round: Int?): File {
                if (ready) return target
                val began = System.currentTimeMillis()
                val fresh = File(target.path + ".new")
                try {
                    folder.mkdirs()
                    var shrunk = false
                    if (!plainOnly) {
                        try {
                            shrink(part, fresh) { round == null || round == stops.get() }
                            shrunk = true
                        } catch (e: Stopped) {
                            throw e
                        } catch (e: Exception) {
                            if (plain == null) throw e
                            BoxLog.trouble(TAG, "could not make ${target.name} smaller, sending that piece as it is", e)
                            plainOnly = true
                        }
                    }
                    if (!shrunk) (plain ?: throw IOException("could not make the piece"))(part, fresh)
                    target.delete()
                    if (!fresh.renameTo(target)) throw IOException("could not keep the piece")
                    if (shrunk) {
                        index?.put(book, key, target.length())
                        val took = (System.currentTimeMillis() - began).coerceAtLeast(1)
                        BoxLog.note(TAG, "made ${target.name}: ${part.startMs / 1000}-${part.endMs / 1000} s, ${target.length() / 1024} KB in $took ms (${(part.endMs - part.startMs) / took} times as fast as it plays)")
                    }
                    return target
                } catch (e: Exception) {
                    fresh.delete()
                    throw if (e is IOException) e else IOException(e.message ?: "could not make the piece", e)
                }
            }

            @Synchronized
            fun drop() {
                sent = true
                target.delete()
            }
        }
    }

    // ---------------------------------------------------------------- on the phone

    /** The books being sent or about to be, for [stop] to reach (each only for as long as its songs are held on to). */
    private val live: MutableSet<Pieces> = Collections.newSetFromMap(WeakHashMap())
    /** The one memory of sizes, shared by every book. */
    private var index: BoxShrinkIndex? = null

    @Synchronized
    private fun index(context: Context): BoxShrinkIndex =
        index ?: BoxShrinkIndex(File(context.cacheDir, INDEX_FILE)).also { index = it }

    /** How many pieces are made at once beyond the one being asked for: phones have cores to spare, the encoder uses one. */
    private val helpers = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 3)
    private val pool: ExecutorService by lazy {
        Executors.newFixedThreadPool(helpers) { work -> Thread(work, "box-shrink").apply { isDaemon = true } }
    }

    /**
     * The file at [uri] as small pieces, one per chapter ([chapters]: where each begins, in milliseconds, and
     * its name) or per ten minutes, or as one small piece when it is short. Null = it is not to be made smaller
     * (see [wanted]) or this phone can't: send it the way it went before.
     *
     * [length] is the file's size, [spoken] whether the card says it is an audiobook; the pieces are made in a
     * folder of their own for card [uid] inside [folder].
     */
    fun pieces(context: Context, uri: Uri, title: String, length: Long, spoken: Boolean, chapters: List<Pair<Long, String>>, folder: File, uid: String): List<BoxSend.Track>? {
        if (!spoken && length < BoxSplit.WORTH_SPLITTING_BYTES) return null  // (a song: not even looked into)
        val source = BoxSplit.look(context, uri) ?: return null
        if (!wanted(spoken, length, source.durationMs)) return null
        // A short test first: once the card is on its way there is no going back to sending the file whole.
        folder.mkdirs()
        val test = File(folder, "test-$uid.m4a")
        try {
            BoxTranscode.shrink(context, uri, 0, minOf(TRIAL_MS, source.durationMs), test) { true }
        } catch (e: Exception) {
            BoxLog.trouble(TAG, "this phone can't make \"$title\" smaller, sending it as it is", e)
            return null
        } finally {
            test.delete()
        }
        val parts = BoxSplit.plan(title, source.durationMs, chapters) ?: listOf(BoxSplit.Part(0, source.durationMs, title))
        val book = bookKey(uri.toString(), length)
        BoxLog.note(TAG, "making \"$title\" smaller (it is ${kbps(length, source.durationMs)} kbit/s) in ${parts.size} pieces as they are needed")
        val made = Pieces(
            parts = parts,
            folder = File(folder, "small-$uid-" + Integer.toHexString(book.hashCode())),
            index = index(context),
            book = book,
            ahead = helpers,
            later = { work -> pool.execute(work) },
            shrink = { part, file, wanted -> BoxTranscode.shrink(context, uri, part.startMs, part.endMs, file, wanted) },
            plain = if (source.cuttable) { part, file -> BoxSplit.cut(context, uri, part.startMs, part.endMs, file) } else null
        )
        synchronized(live) { live += made }
        made.warmUp()
        return made.tracks
    }

    /**
     * A folder of files read aloud ([files]: each one's address and name, in order; [bytes] = all of them
     * together) as small pieces, one per file. Null = not to be made smaller (they are small already, see
     * [wanted]) or this phone can't: send them the way they are.
     *
     * [bookId] tells this folder from others (its address); the pieces are made in a folder for card [uid].
     */
    fun folder(context: Context, files: List<Pair<Uri, String>>, bytes: Long, bookId: String, folder: File, uid: String): List<BoxSend.Track>? {
        if (files.isEmpty()) return null
        val sources = files.map { (uri, _) -> BoxSplit.look(context, uri) ?: return null }
        val durationMs = sources.sumOf { it.durationMs }
        if (!wanted(true, bytes, durationMs)) return null
        folder.mkdirs()
        val test = File(folder, "test-$uid.m4a")
        try {
            BoxTranscode.shrink(context, files[0].first, 0, minOf(TRIAL_MS, sources[0].durationMs), test) { true }
        } catch (e: Exception) {
            BoxLog.trouble(TAG, "this phone can't make the files of card $uid smaller, sending them as they are", e)
            return null
        } finally {
            test.delete()
        }
        val parts = files.mapIndexed { i, (_, title) -> BoxSplit.Part(0, sources[i].durationMs, title) }
        val where = java.util.IdentityHashMap<BoxSplit.Part, Uri>()
        parts.forEachIndexed { i, part -> where[part] = files[i].first }
        val book = bookKey(bookId, bytes)
        BoxLog.note(TAG, "making the ${files.size} files of card $uid smaller (they are ${kbps(bytes, durationMs)} kbit/s) as they are needed")
        val made = Pieces(
            parts = parts,
            folder = File(folder, "small-$uid-" + Integer.toHexString(book.hashCode())),
            index = index(context),
            book = book,
            ahead = helpers,
            later = { work -> pool.execute(work) },
            shrink = { part, file, wanted -> BoxTranscode.shrink(context, where.getValue(part), 0, part.endMs, file, wanted) },
            plain = null,
            numbered = true
        )
        synchronized(live) { live += made }
        made.warmUp()
        return made.tracks
    }

    /**
     * The send is over (done, failed or called off): nothing more is made ahead of time. The pieces' files go
     * with the rest of what was made for the send ([BoxManager.sendCard] empties the folder).
     */
    fun stop() {
        synchronized(live) { live.toList() }.forEach { it.stop() }
    }

    /** Where the sizes of pieces are remembered, in the cache (not in the folder that is emptied after every send). */
    private const val INDEX_FILE = "box-shrunk.json"
}
