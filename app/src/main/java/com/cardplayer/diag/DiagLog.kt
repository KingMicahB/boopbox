package com.cardplayer.diag

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * A short trail of what the app just did (cards tapped and lifted, playback started and paused, the app coming
 * and going), for Help → Troubleshooting. Kept on the phone in a small file so it outlives the app being closed;
 * it only leaves the phone when the grown-up sends a report. Each event also goes to logcat.
 */
object DiagLog {
    /** Lines kept: enough for a handful of tap-and-lift tries. */
    const val MAX_LINES = 100

    /** A repeat of one of this many latest events bumps its count instead of taking a new line. */
    private const val REPEAT_WINDOW = 4

    private class Entry(val time: String, val text: String, var count: Int = 1, var lastTime: String = time) {
        fun render(): String = "$time $text" + if (count > 1) "  (x$count, last $lastTime)" else ""
    }

    private val entries = ArrayDeque<Entry>()
    /** Lines read back from the file: already rendered, kept as they are. */
    private val saved = ArrayList<String>()
    private var file: File? = null
    private val io = Executors.newSingleThreadExecutor()
    private val time = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    fun init(context: Context) {
        val f = File(context.filesDir, "diag.log")
        file = f
        io.execute {
            val lines = try {
                if (f.isFile) f.readLines().filter { it.isNotBlank() } else emptyList()
            } catch (_: Exception) {
                emptyList()
            }
            synchronized(entries) {
                saved.clear()
                saved.addAll(lines)
                trim()
            }
        }
    }

    /** [tag] is a short area name: NFC, LIFT, PLAY, APP. */
    fun log(tag: String, message: String) {
        Log.d("BoopBox/$tag", message)
        val now = synchronized(time) { time.format(Date()) }
        val text = tag.padEnd(4) + " " + message
        synchronized(entries) {
            // A card resting on some phones (Xiaomi) is found again every moment: count those, don't fill the log.
            val repeat = entries.takeLast(REPEAT_WINDOW).lastOrNull { it.text == text }
            if (repeat != null) {
                repeat.count++
                repeat.lastTime = now
            } else {
                entries.addLast(Entry(now, text))
                trim()
            }
        }
        save()
    }

    private fun trim() {
        while (saved.size + entries.size > MAX_LINES) {
            if (saved.isNotEmpty()) saved.removeAt(0) else entries.removeFirst()
        }
    }

    /** Oldest first. */
    fun snapshot(): List<String> = synchronized(entries) { saved + entries.map { it.render() } }

    fun clear() {
        synchronized(entries) {
            saved.clear()
            entries.clear()
        }
        save()
    }

    private fun save() {
        val f = file ?: return
        io.execute {
            try {
                f.writeText(snapshot().joinToString("\n"))
            } catch (_: Exception) {
            }
        }
    }
}
