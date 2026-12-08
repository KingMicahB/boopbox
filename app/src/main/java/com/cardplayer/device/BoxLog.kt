package com.cardplayer.device

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * What the phone and the speaker box say to each other, and what the phone decides on the way, kept for the
 * developer's live view (Settings → Speaker box). Only the last few hundred lines, only in memory.
 *
 * Every line also goes to Android's own log, as before.
 */
object BoxLog {
    enum class Kind {
        /** The phone said it to the box. */
        TO_BOX,
        /** The box said it to the phone. */
        FROM_BOX,
        /** Something the phone did or decided. */
        NOTE,
        /** Something that went wrong. */
        TROUBLE
    }

    /** [way] is how it travelled: "BT" (Bluetooth), "WiFi", or "" for a note. [state] = one of the box's regular "what I am doing" reports. */
    data class Line(val id: Long, val atMs: Long, val kind: Kind, val way: String, val text: String, val state: Boolean)

    private const val KEEP = 400
    private var next = 0L
    private val _lines = MutableStateFlow<List<Line>>(emptyList())
    val lines: StateFlow<List<Line>> = _lines.asStateFlow()

    private fun add(kind: Kind, way: String, text: String) {
        val shown = hide(text)
        val state = shown.contains("\"e\":\"state\"") || shown.contains("\"c\":\"state\"")
        _lines.update { old ->
            val line = synchronized(this) { Line(next++, System.currentTimeMillis(), kind, way, shown, state) }
            (if (old.size >= KEEP) old.drop(old.size - KEEP + 1) else old) + line
        }
    }

    /** A Wi-Fi password never shows, not even scrambled as it travels. */
    private fun hide(text: String): String = text.replace(Regex("\"pass\":\"[^\"]*\""), "\"pass\":\"(hidden)\"")

    fun toBox(way: String, text: String) = add(Kind.TO_BOX, way, text.trim())

    fun fromBox(way: String, text: String) {
        for (line in text.lineSequence()) if (line.isNotBlank()) add(Kind.FROM_BOX, way, line.trim())
    }

    fun note(tag: String, text: String) {
        Log.i(tag, text)
        add(Kind.NOTE, "", text)
    }

    fun trouble(tag: String, text: String, error: Throwable? = null) {
        Log.w(tag, text, error)
        add(Kind.TROUBLE, "", if (error?.message != null) "$text: ${error.message}" else text)
    }

    fun clear() {
        _lines.value = emptyList()
    }
}
