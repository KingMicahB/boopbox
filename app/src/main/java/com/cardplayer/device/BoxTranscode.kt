package com.cardplayer.device

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Plays a stretch of a sound file into a new, much smaller .m4a file: the part of [BoxShrink] that is Android's
 * own machinery (and so can only be tried on a phone).
 *
 * The sound goes through four of Android's parts, one after the other:
 *  1. the extractor reads the file's packed sound, whatever kind it is (AAC, MP3, …);
 *  2. a decoder unpacks it into plain samples;
 *  3. those are mixed down to one channel and thinned out ([BoxShrink.Downsampler]) and given to an AAC encoder
 *     set to [BoxShrink.BIT_RATE];
 *  4. the muxer writes what the encoder makes into an MP4 file.
 * Last, the new file's list of contents is moved to its front ([BoxMp4]), so the box can play it as it arrives.
 */
internal object BoxTranscode {
    private const val TAG = "BoxShrink"
    /** How long to wait on a codec that has nothing to give or take just now (microseconds). */
    private const val WAIT_US = 10_000L
    /** Reading starts this much before the piece: a decoder's first moments after a jump are not clean, and are left out. */
    private const val LEAD_US = 100_000L
    /** Nothing in and nothing out for this long: the codec is stuck. */
    private const val STUCK_MS = 20_000L

    /**
     * Makes the sound from [startMs] up to [endMs] of the file at [uri] into the new small file [out].
     * [wanted] is asked now and then: false stops the work ([BoxShrink.Stopped]). Throws IOException when this
     * phone can't do it; [out] is not left behind then.
     */
    fun shrink(context: Context, uri: Uri, startMs: Long, endMs: Long, out: File, wanted: () -> Boolean) {
        try {
            Job(context, uri, startMs * 1000, endMs * 1000, out, wanted).run()
        } catch (e: Exception) {
            out.delete()
            throw if (e is IOException) e else IOException(e.message ?: "could not make the sound smaller", e)
        }
        // The list of contents to the front. If that can't be done the file is still a good one: the box then
        // fetches the list from its end first, as it does for a chapter that was cut out as it is.
        val front = File(out.path + ".front")
        try {
            if (BoxMp4.moovFirst(out, front)) {
                out.delete()
                if (!front.renameTo(out)) throw IOException("could not keep the piece")
            }
        } catch (e: Exception) {
            front.delete()
            if (!out.isFile) throw if (e is IOException) e else IOException(e.message, e)
            BoxLog.note(TAG, "left ${out.name} with its list of contents at the end: ${e.message}")
        }
    }

    private class Job(val context: Context, val uri: Uri, val startUs: Long, val endUs: Long, val out: File, val wanted: () -> Boolean) {
        private val extractor = MediaExtractor()
        private var decoder: MediaCodec? = null
        private var encoder: MediaCodec? = null
        private var muxer: MediaMuxer? = null
        /** The muxer's track, once the encoder has said what it makes (-1 before). */
        private var track = -1
        /** What the decoder gives: samples a second, and channels. */
        private var rate = 0
        private var channels = 0
        /** Samples a second of the new file. */
        private var outRate = 0
        private var down: BoxShrink.Downsampler? = null
        /** Samples given to the encoder so far: says when in the new file the next ones belong. */
        private var given = 0L
        /** Packets written to the new file. */
        private var written = 0
        private var pcm = ShortArray(0)
        private val packed = MediaCodec.BufferInfo()
        private var moved = System.currentTimeMillis()

        fun run() {
            try {
                extractor.setDataSource(context, uri, null)
                val source = BoxSplit.audioTrack(extractor) ?: throw IOException("no sound in it")
                extractor.selectTrack(source)
                val format = extractor.getTrackFormat(source)
                extractor.seekTo(maxOf(0, startUs - LEAD_US), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                val decoder = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME) ?: throw IOException("no kind of sound named"))
                this.decoder = decoder
                decoder.configure(format, null, null, 0)
                decoder.start()
                muxer = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

                val plain = MediaCodec.BufferInfo()
                var allRead = false
                var turns = 0
                while (true) {
                    if (turns++ % 32 == 0) check()
                    // Packed sound in…
                    if (!allRead) {
                        val i = decoder.dequeueInputBuffer(WAIT_US)
                        if (i >= 0) {
                            val buffer = decoder.getInputBuffer(i) ?: throw IOException("the decoder gave no room")
                            val size = extractor.readSampleData(buffer, 0)
                            val time = extractor.sampleTime
                            if (size < 0 || time < 0 || time >= endUs) {
                                decoder.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                allRead = true
                            } else {
                                decoder.queueInputBuffer(i, 0, size, time, 0)
                                extractor.advance()
                            }
                            moved = System.currentTimeMillis()
                        }
                    }
                    // …plain samples out, and on to the encoder.
                    val o = decoder.dequeueOutputBuffer(plain, WAIT_US)
                    if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        setUp(decoder.outputFormat)
                    } else if (o >= 0) {
                        if (plain.size > 0 && plain.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            if (down == null) setUp(decoder.outputFormat)
                            take(decoder.getOutputBuffer(o) ?: throw IOException("the decoder gave nothing"), plain)
                        }
                        val last = plain.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        decoder.releaseOutputBuffer(o, false)
                        moved = System.currentTimeMillis()
                        if (last) break
                    }
                }
                finish()
            } finally {
                for (codec in listOf(decoder, encoder)) {
                    try {
                        codec?.stop()
                    } catch (_: Exception) {
                    }
                    try {
                        codec?.release()
                    } catch (_: Exception) {
                    }
                }
                try {
                    muxer?.release()
                } catch (_: Exception) {
                }
                extractor.release()
            }
        }

        /** Stops the work when nobody wants the piece any more, or when the codecs have stopped moving. */
        private fun check() {
            if (!wanted()) throw BoxShrink.Stopped()
            if (System.currentTimeMillis() - moved > STUCK_MS) throw IOException("the phone's sound codec stopped answering")
        }

        /** The decoder has said what its samples are like: the encoder for them can be made. */
        private fun setUp(format: MediaFormat) {
            val newRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val newChannels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            if (encoder != null) {
                if (newRate != rate || newChannels != channels) throw IOException("the sound changes its shape part-way")
                return
            }
            // (Samples as 16-bit whole numbers is what decoders give unless asked otherwise.)
            if (format.containsKey(MediaFormat.KEY_PCM_ENCODING) && format.getInteger(MediaFormat.KEY_PCM_ENCODING) != AudioFormat.ENCODING_PCM_16BIT) {
                throw IOException("the decoder gives samples of a kind this can't take")
            }
            val by = BoxShrink.divisor(newRate) ?: throw IOException("sound of $newRate samples a second can't be made smaller")
            if (newChannels < 1) throw IOException("no channels")
            rate = newRate
            channels = newChannels
            outRate = newRate / by
            down = BoxShrink.Downsampler(newChannels, by)
            val small = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, outRate, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, BoxShrink.BIT_RATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16 * 1024)
            }
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).also {
                it.configure(small, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                it.start()
            }
        }

        /** One block of plain samples from the decoder: what of it belongs to the piece goes to the encoder. */
        private fun take(buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
            val frames = info.size / 2 / channels
            val (from, to) = BoxShrink.keep(info.presentationTimeUs, frames, rate, startUs, endUs)
            if (to <= from) return
            if (pcm.size < frames * channels) pcm = ShortArray(frames * channels)
            buffer.position(info.offset)
            buffer.limit(info.offset + info.size)
            buffer.order(ByteOrder.nativeOrder()).asShortBuffer().get(pcm, 0, frames * channels)
            give(down!!.feed(pcm, from, to))
        }

        /** Hands [samples] to the encoder, taking what it has ready in between so that it never fills up. */
        private fun give(samples: ShortArray) {
            val encoder = encoder ?: return
            var at = 0
            while (at < samples.size) {
                val i = encoder.dequeueInputBuffer(WAIT_US)
                if (i >= 0) {
                    val buffer = encoder.getInputBuffer(i) ?: throw IOException("the encoder gave no room")
                    buffer.clear()
                    val count = minOf(samples.size - at, buffer.remaining() / 2)
                    buffer.order(ByteOrder.nativeOrder()).asShortBuffer().put(samples, at, count)
                    encoder.queueInputBuffer(i, 0, count * 2, given * 1_000_000 / outRate, 0)
                    given += count
                    at += count
                    moved = System.currentTimeMillis()
                } else {
                    check()
                }
                drain(false)
            }
        }

        /** Writes what the encoder has ready to the new file; with [toTheEnd], everything up to its last packet. */
        private fun drain(toTheEnd: Boolean) {
            val encoder = encoder ?: return
            val muxer = muxer ?: return
            while (true) {
                val o = encoder.dequeueOutputBuffer(packed, if (toTheEnd) WAIT_US else 0)
                when {
                    o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        if (track >= 0) throw IOException("the encoder changed its mind part-way")
                        track = muxer.addTrack(encoder.outputFormat)
                        muxer.start()
                    }
                    o >= 0 -> {
                        val buffer = encoder.getOutputBuffer(o) ?: throw IOException("the encoder gave nothing")
                        // (The encoder's "this is how to decode me" note went to the muxer with the track: it is not sound.)
                        if (packed.size > 0 && packed.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            if (track < 0) throw IOException("the encoder never said what it makes")
                            muxer.writeSampleData(track, buffer, packed)
                            written++
                        }
                        val last = packed.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        encoder.releaseOutputBuffer(o, false)
                        moved = System.currentTimeMillis()
                        if (last) return
                    }
                    !toTheEnd -> return
                    else -> check()
                }
            }
        }

        /** All the sound has been given: the encoder is told so, emptied, and the file closed. */
        private fun finish() {
            val encoder = encoder ?: throw IOException("nothing between ${startUs / 1_000_000} s and ${endUs / 1_000_000} s")
            while (true) {
                val i = encoder.dequeueInputBuffer(WAIT_US)
                if (i >= 0) {
                    encoder.queueInputBuffer(i, 0, 0, given * 1_000_000 / outRate, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    break
                }
                check()
                drain(false)
            }
            drain(true)
            if (written == 0) throw IOException("nothing between ${startUs / 1_000_000} s and ${endUs / 1_000_000} s")
            muxer?.stop()
        }
    }
}
