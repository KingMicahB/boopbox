package com.cardplayer.device

import android.util.Log
import com.cardplayer.BoopBoxApp
import com.cardplayer.R
import com.cardplayer.data.AppSettings
import com.cardplayer.data.Card
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.util.TimeZone
import kotlin.math.roundToInt

/** What the box is doing, as it last said (link.h, `{"e":"state"}`). */
data class BoxState(
    /** The card whose songs are loaded ("" = none) and the card lying on the reader now. */
    val playingUid: String = "",
    val cardOnReader: String = "",
    val index: Int = 0,
    val count: Int = 0,
    val loaded: Boolean = false,
    val paused: Boolean = false,
    val positionSec: Int = 0,
    val durationSec: Int = 0,
    /** 0..33, and the limit in force (the grown-up's, or bedtime's). */
    val volume: Int = 0,
    val volumeLimit: Int = 33,
    val bedtime: Boolean = false,
    /** Seconds left on the sleep timer (0 = none). */
    val sleepSec: Int = 0,
    val fromPhone: Boolean = false
)

/** A card on its way to the box. */
data class BoxSending(val cardName: String, val progress: Float)

/**
 * The phone's side of the BoopBox speaker box: pairing, the Bluetooth link, what the box is doing right now,
 * steering it, and sending it cards.
 *
 * Most of the time the phone and the box talk over Bluetooth. When the box is given a card it has not got, it
 * asks ([onCardAsked]); the phone then has the box open its Wi-Fi hotspot, joins it, lets the box play the first
 * song straight from the phone, copies the card's files over, and both go back to Bluetooth ([sendCard]).
 */
class BoxManager(private val app: BoopBoxApp) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val store = BoxStore(app)
    private val link = BoxLink(app, scope, ::onEvent)
    private val wifi = BoxWifi(app)
    private val json = Json { ignoreUnknownKeys = true }
    private val sendLock = Mutex()
    /** Set while the phone is on the box's hotspot: commands go this way then, since the box's Bluetooth is off. */
    @Volatile
    private var overWifi: BoxClient? = null
    private var started = false

    val paired: StateFlow<PairedBox?> = store.box
    /** The box is in reach and has accepted this phone. */
    val connected: StateFlow<Boolean> = link.signedIn

    /** The box's Bluetooth headphones: what they are, whether they are playing, and setting them up. */
    val headphones = BoxHeadphones(scope) { say(it) }

    private val _state = MutableStateFlow<BoxState?>(null)
    val state: StateFlow<BoxState?> = _state.asStateFlow()

    private val _sending = MutableStateFlow<BoxSending?>(null)
    val sending: StateFlow<BoxSending?> = _sending.asStateFlow()

    /** The pairing screen is up: the app's own card reading is off, so the phone can be tapped on the box. */
    val pairing = MutableStateFlow(false)

    private val _notices = MutableSharedFlow<Pair<String, Boolean>>(extraBufferCapacity = 8)
    /** Things to tell the grown-up (text, is it an error). */
    val notices: SharedFlow<Pair<String, Boolean>> = _notices.asSharedFlow()

    /** Starts looking for the paired box (if there is one) and keeps the box's settings in step with the phone's. */
    fun start() {
        if (started) return
        started = true
        store.box.value?.let { link.open(it) }
        scope.launch {
            app.settings.settings.map(::boxSettings).distinctUntilChanged().collect { if (link.signedIn.value) say(it) }
        }
    }

    /** The app has come to the front, or Bluetooth has just been allowed: look for the box now, not just patiently. */
    fun retry() {
        start()
        val box = store.box.value ?: return
        link.open(box, now = true)
        // Android only lets the background service start while the app is on screen: when the phone started the
        // app by itself (after an update, say) it could not, so try again now.
        BoxService.start(app)
    }

    fun onPaired(fresh: PairedBox) {
        // The same box again (the phone was left lying on it, or "Pair again"): it keeps the name it was given.
        val known = store.box.value?.takeIf { it.id == fresh.id }
        val box = if (known != null) fresh.copy(label = known.label) else fresh
        val again = known != null && known.secretHex == fresh.secretHex && !pairing.value
        store.save(box)
        pairing.value = false
        link.open(box, now = true)
        BoxService.start(app)
        if (!again) _notices.tryEmit(app.getString(R.string.box_paired, box.name) to false)
    }

    fun unpair() {
        link.close()
        store.forget()
        _state.value = null
        BoxService.stop(app)
    }

    // ---------------------------------------------------------------- what the box says

    private fun onEvent(event: JsonObject) {
        when (event.str("e")) {
            "auth" -> scope.launch {
                // A fresh connection: the box has no clock of its own, and may have been reset.
                val now = System.currentTimeMillis()
                say(buildJsonObject {
                    put("c", "time")
                    put("epoch", now / 1000)
                    put("tz", TimeZone.getDefault().getOffset(now) / 60_000)
                })
                say(boxSettings(app.settings.settings.value))
                say(buildJsonObject { put("c", "get") })  // its answer carries the box's name
                headphones.onSignedIn()
            }
            "hp" -> headphones.onEvent(event)
            "settings" -> {
                // The box keeps its own name, so a second phone, or this one after pairing again, shows it too.
                val box = store.box.value
                val name = event.str("name")
                if (box != null && name != null && name != box.label) store.save(box.copy(label = name))
            }
            "state" -> _state.value = parseState(event)
            "card" -> event.str("uid")?.let { uid -> scope.launch { onCardAsked(uid) } }
        }
    }

    private fun parseState(o: JsonObject) = BoxState(
        playingUid = o.str("uid").orEmpty(),
        cardOnReader = o.str("card").orEmpty(),
        index = o.int("i") ?: 0,
        count = o.int("n") ?: 0,
        loaded = o.int("on") == 1,
        paused = o.int("paused") == 1,
        positionSec = o.int("pos") ?: 0,
        durationSec = o.int("dur") ?: 0,
        volume = o.int("vol") ?: 0,
        volumeLimit = o.int("limit") ?: 33,
        bedtime = o.int("bed") == 1,
        sleepSec = o.int("sleep") ?: 0,
        fromPhone = o.int("fromPhone") == 1
    )

    /** The phone's volume limit and bedtime, in the box's terms (its volume runs 0..33). */
    private fun boxSettings(s: AppSettings): JsonObject = buildJsonObject {
        put("c", "set")
        put("maxVol", (s.volumeCapPercent * 33f / 100).roundToInt().coerceIn(1, 33))
        put("bedOn", if (s.bedtimeEnabled) 1 else 0)
        put("bedStart", s.bedtimeStart)
        put("bedEnd", s.bedtimeEnd)
        put("bedVol", (s.bedtimeVolumeCapPercent * 33f / 100).roundToInt().coerceIn(1, 33))
        put("bedSleep", s.bedtimeSleepMinutes)
    }

    // ---------------------------------------------------------------- steering the box

    /** Says one thing to the box, by whichever way is open. False = the box is not in reach. */
    private suspend fun say(command: JsonObject): Boolean {
        val client = overWifi
        if (client != null) {
            return try {
                val answer = withContext(Dispatchers.IO) { client.command(command.toString()) }
                takeStateFrom(answer)
                true
            } catch (e: Exception) {
                false
            }
        }
        return link.send(command)
    }

    private fun takeStateFrom(lines: String) {
        for (line in lines.lineSequence()) {
            val o = try {
                json.parseToJsonElement(line).jsonObject
            } catch (_: Exception) {
                continue
            }
            if (o.str("e") == "state") _state.value = parseState(o)
        }
    }

    private fun command(name: String, build: (kotlinx.serialization.json.JsonObjectBuilder.() -> Unit)? = null) {
        scope.launch {
            say(buildJsonObject {
                put("c", name)
                build?.invoke(this)
            })
        }
    }

    fun playPause() = command(if (_state.value?.paused == true) "play" else "pause")
    fun next() = command("next")
    fun previous() = command("prev")
    fun stop() = command("stop")
    fun setVolume(volume: Int) = command("vol") { put("v", volume) }
    fun seekBy(seconds: Int) = command("seek") { put("by", seconds) }
    /** Starts a sleep timer of [minutes] on the box (0 = none). */
    fun sleepIn(minutes: Int) = command("sleep") { put("min", minutes) }

    /**
     * Gives the box a name of the grown-up's choosing ("" = back to its own, "BoopBox-C7D8"). The box keeps it;
     * what it made of the name (it may have had to shorten it) comes back and is what the app then shows.
     */
    fun rename(name: String) {
        scope.launch {
            val sent = say(buildJsonObject {
                put("c", "set")
                put("name", name.trim())
            }) && say(buildJsonObject { put("c", "get") })
            if (!sent) _notices.tryEmit(app.getString(R.string.msg_box_failed, app.getString(R.string.msg_box_not_found)) to true)
        }
    }

    // ---------------------------------------------------------------- sending cards

    /** The box was given a card it has not got (or only part of). */
    private suspend fun onCardAsked(uid: String) {
        val card = app.cards.get(uid)
        val hasSongs = card != null && try {
            withContext(Dispatchers.IO) { BoxSend.tracksOf(app, card).isNotEmpty() }
        } catch (_: Exception) {
            false
        }
        if (card == null || !hasSongs) {
            Log.i(TAG, "the box asked for $uid: nothing here for it")
            say(buildJsonObject {
                put("c", "nocard")
                put("uid", uid)
            })
            return
        }
        Log.i(TAG, "the box asked for $uid: sending ${card.displayName(app)}")
        try {
            sendCard(card)
        } catch (e: Exception) {
            Log.w(TAG, "could not send $uid", e)
            _notices.tryEmit(app.getString(R.string.msg_box_failed, e.message ?: app.getString(R.string.msg_something_went_wrong)) to true)
        }
    }

    /**
     * Puts [card] on the box: has the box open its hotspot, joins it, lets the box play from the phone at once,
     * and copies the files. Throws IllegalStateException with a reason in words when it can't.
     */
    suspend fun sendCard(card: Card) = sendLock.withLock {
        val box = store.box.value ?: throw IllegalStateException(app.getString(R.string.msg_box_not_paired))
        if (!BoxSend.uidPattern.matches(card.uid)) throw IllegalStateException(app.getString(R.string.msg_box_not_nfc))
        val name = card.displayName(app)
        _sending.value = BoxSending(name, 0f)
        var poll: Job? = null
        try {
            val tracks = withContext(Dispatchers.IO) { BoxSend.tracksOf(app, card) }
            if (tracks.isEmpty()) throw IllegalStateException(app.getString(R.string.msg_box_nothing))
            // The box may be a moment away from being signed in (it has just woken up, say).
            if (withTimeoutOrNull(8000) { while (!link.signedIn.value) delay(100) } == null) {
                throw IllegalStateException(app.getString(R.string.msg_box_not_found))
            }
            link.request(buildJsonObject {
                put("c", "wifi")
                put("on", 1)
            })
            val network = wifi.join(box) ?: throw IllegalStateException(app.getString(R.string.msg_box_no_wifi))
            withContext(Dispatchers.IO) {
                val client = BoxClient(network.socketFactory, InetAddress.getByName(HOTSPOT_ADDRESS))
                val info = waitForBox(client)
                if (!info.sd) throw IllegalStateException(app.getString(R.string.msg_box_no_sd))
                overWifi = client
                poll = scope.launch {
                    while (isActive) {
                        delay(2000)
                        say(buildJsonObject { put("c", "state") })
                    }
                }
                val names = BoxSend.fileNames(tracks)
                val server = wifi.addressOn(network)?.let { BoxMediaServer(it, names.zip(tracks).toMap()) to it }
                try {
                    if (server != null) {
                        // From here the box can play any song of the card, landed or not.
                        client.command(buildJsonObject {
                            put("c", "incoming")
                            put("uid", card.uid)
                            put("base", "http://${server.second.hostAddress}:${server.first.port}/${card.uid}/")
                            put("names", names.joinToString(","))
                        }.toString())
                    }
                    BoxSend.sync(client, card.uid, name, tracks, card.chapters.map { it.startMs to it.title }) {
                        _sending.value = BoxSending(name, it)
                    }
                    takeStateFrom(client.command(buildJsonObject {
                        put("c", "done")
                        put("uid", card.uid)
                    }.toString()))
                } finally {
                    server?.first?.stop()
                }
                // Back to Bluetooth, on both sides.
                try {
                    client.command("""{"c":"wifi","on":0}""")
                } catch (_: IOException) {
                }
            }
            _notices.tryEmit(app.getString(R.string.msg_box_sent, name, box.name) to false)
        } catch (e: BoxClient.Refused) {
            throw IllegalStateException(app.getString(R.string.msg_box_refused, e.message))
        } catch (e: IOException) {
            throw IllegalStateException(app.getString(R.string.msg_box_lost))
        } finally {
            poll?.cancel()
            overWifi = null
            wifi.leave()
            _sending.value = null
            File(app.cacheDir, "box-out").deleteRecursively()
        }
    }

    /** The hotspot takes a second or two to answer after the phone has joined it. */
    private fun waitForBox(client: BoxClient): BoxClient.Info {
        var last: Exception? = null
        repeat(12) {
            try {
                return client.info(timeoutMs = 2000)
            } catch (e: Exception) {
                last = e
                Thread.sleep(500)
            }
        }
        throw IOException("the box did not answer on its hotspot", last)
    }

    private companion object {
        const val TAG = "BoxManager"
        const val HOTSPOT_ADDRESS = "192.168.4.1"
    }
}
