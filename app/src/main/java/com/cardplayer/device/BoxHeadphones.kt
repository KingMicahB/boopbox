package com.cardplayer.device

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** How things stand with the box's Bluetooth headphones, as the box last said (`{"e":"hp",...}`). */
data class BoxHeadphoneState(
    /** The box has headphones of its own (their [name] may be empty: not every pair gives one). */
    val chosen: Boolean = false,
    val address: String = "",
    val name: String = "",
    val connected: Boolean = false,
    /** The box's sound is going to them (its own speaker is silent then). */
    val playing: Boolean = false,
    /** The box is looking round for headphones in pairing mode. */
    val looking: Boolean = false
)

/** Headphones (or a Bluetooth speaker) the box heard while looking round. */
data class HeadphoneFound(val address: String, val name: String)

/**
 * The box's Bluetooth headphones, seen and set up from the phone (device/firmware/boopbox/headphones.h).
 *
 * The box plays through one pair that it remembers and finds again by itself. Setting them up: the box looks
 * round ([look]), says what it hears ([found]), and is told which ones are its own ([pick]).
 *
 * The first time headphones are asked for, the box restarts once (it has to start with room kept for them);
 * [restarting] says so, and what was asked is asked again when the box is back.
 */
class BoxHeadphones(private val scope: CoroutineScope, private val say: suspend (JsonObject) -> Boolean) {
    private val _state = MutableStateFlow<BoxHeadphoneState?>(null)
    /** Null = not known (the box is out of reach, or is one that knows nothing of headphones). */
    val state: StateFlow<BoxHeadphoneState?> = _state.asStateFlow()

    private val _found = MutableStateFlow<List<HeadphoneFound>>(emptyList())
    val found: StateFlow<List<HeadphoneFound>> = _found.asStateFlow()

    private val _restarting = MutableStateFlow(false)
    val restarting: StateFlow<Boolean> = _restarting.asStateFlow()

    /** The last thing asked for, and whether to ask it again after the box's restart. */
    private var lastAsked: JsonObject? = null
    private var askAgain: JsonObject? = null

    fun onEvent(o: JsonObject) {
        when {
            o.int("restart") == 1 -> {
                _restarting.value = true
                // Picking and forgetting were done before the restart. Looking round was not.
                askAgain = lastAsked?.takeIf { it.str("do") == "look" }
            }
            o.int("found") == 1 -> {
                val address = o.str("addr") ?: return
                if (_found.value.none { it.address == address }) _found.value = _found.value + HeadphoneFound(address, o.str("name").orEmpty())
            }
            else -> _state.value = BoxHeadphoneState(
                chosen = o.int("chosen") == 1,
                address = o.str("addr").orEmpty(),
                name = o.str("name").orEmpty(),
                connected = o.int("conn") == 1,
                playing = o.int("play") == 1,
                looking = o.int("looking") == 1
            )
        }
    }

    /** The phone has just signed in to the box (also after the box's restart). */
    fun onSignedIn() {
        val again = askAgain
        askAgain = null
        _restarting.value = false
        scope.launch { say(again ?: command("state")) }
    }

    /** Has the box look round for ten seconds. Put the headphones in pairing mode first. */
    fun look() {
        _found.value = emptyList()
        send(command("look"))
    }

    /** These are the box's headphones from now on; it connects to them at once. */
    fun pick(headphones: HeadphoneFound) {
        _found.value = emptyList()
        send(buildJsonObject {
            put("c", "hp")
            put("do", "pick")
            put("addr", headphones.address)
            put("name", headphones.name)
        })
    }

    /** Has the box try its headphones now (it also tries by itself every so often). */
    fun connect() = send(command("connect"))

    /** The box has no headphones any more, and plays through its own speaker. */
    fun forget() {
        _found.value = emptyList()
        send(command("forget"))
    }

    private fun command(what: String) = buildJsonObject {
        put("c", "hp")
        put("do", what)
    }

    private fun send(command: JsonObject) {
        lastAsked = command
        scope.launch { say(command) }
    }
}
