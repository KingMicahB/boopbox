package com.cardplayer.device

import android.os.SystemClock
import android.util.Log
import com.cardplayer.BoopBoxApp
import com.cardplayer.R
import com.cardplayer.data.AppSettings
import com.cardplayer.data.Card
import com.cardplayer.data.SourceType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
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
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.security.SecureRandom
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
    val fromPhone: Boolean = false,
    /** The song is loaded but not sounding yet: it is still on its way from the phone. */
    val waiting: Boolean = false,
    /** While the box has Wi-Fi on: "home" or "hot" (its hotspot), and how strongly it hears the other side in dBm (0 = not known). */
    val wifiKind: String = "",
    val wifiRssi: Int = 0
)

/** How strongly the box heard the other side of its Wi-Fi the last time it was on ([hotspot] = its own hotspot). [now] = it is on. */
data class BoxWifiSignal(val hotspot: Boolean, val dbm: Int, val now: Boolean)

/**
 * When the box saves its battery (power.h): after [napAfterMin] minutes with nothing playing it sleeps, looking
 * for a card twice a second; after [offAfterMin] it sleeps deeper, looking only every couple of seconds. 0 = never.
 */
data class BoxPower(val napAfterMin: Int, val offAfterMin: Int)

/**
 * How the box reads its two knobs (knobs.h): that many clicks make one step of the volume, or one song, and
 * clicks that follow one another faster than the "burst" time (milliseconds, 0 = off) count as one.
 *
 * With a burst time, a quick turn can instead be something of its own: on the volume knob ([volumeQuick]) it
 * pauses (down) or plays (up); on the song knob ([songQuick]) it is the next or the last song, and a slow turn
 * moves within the song.
 */
data class BoxKnobs(
    val volumePer: Int,
    val volumeBurstMs: Int,
    val songPer: Int,
    val songBurstMs: Int,
    val volumeQuick: Boolean = false,
    val songQuick: Boolean = false,
    /** A short tone over the song when the song knob, or a quick turn, has been taken. */
    val beep: Boolean = false
)

/** A card on its way to the box. */
data class BoxSending(val cardName: String, val progress: Float)

/**
 * The box tried the Wi-Fi the phone is on and could not use it: [reason] is "none" (it knows no network that is
 * here), "password" (it knows one, and could not get in) or "phone" (it got in, and could not reach the phone
 * there). [seen] are the networks the box can hear, strongest first: one of them is the one to give it.
 */
data class BoxWifiAsk(val reason: String, val seen: List<String>)

/** The box looking around for Wi-Fi networks, so the grown-up can pick one to give it ([BoxManager.scanNetworks]). */
sealed interface BoxScan {
    /** The box is off Bluetooth for a few seconds, listening. */
    data object Looking : BoxScan
    /** What it can hear, strongest first (may be empty). */
    data class Found(val seen: List<String>) : BoxScan
    /** It did not come back with an answer: the name has to be typed. */
    data object Failed : BoxScan
}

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
    private val shelf = BoxShelf(app)
    /** The box is listing its cards: they arrive one line each, and are taken together at the end. */
    private val listing = mutableListOf<BoxCard>()
    private val catchUpLock = Mutex()
    /** Sends that did not work, so the same card is not tried over and over until the app starts again or the card changes. */
    private val triedAndFailed = mutableSetOf<String>()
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

    /** How strongly the phone hears the box over Bluetooth, in dBm; null = not connected. */
    val bluetoothSignal: StateFlow<Int?> = link.rssi
    private val _wifiSignal = MutableStateFlow<BoxWifiSignal?>(null)
    /** The box's Wi-Fi the last time it was on (see [BoxWifiSignal]); null = not since the app started. */
    val wifiSignal: StateFlow<BoxWifiSignal?> = _wifiSignal.asStateFlow()
    private val _heard = MutableStateFlow<Map<String, Int>?>(null)
    /** The networks the box heard at its last look around, and how strongly (dBm); null = it has not looked yet. */
    val heard: StateFlow<Map<String, Int>?> = _heard.asStateFlow()

    private val _sending = MutableStateFlow<BoxSending?>(null)
    val sending: StateFlow<BoxSending?> = _sending.asStateFlow()

    /** The cards on the box as it last listed them, and what is waiting to be done there ([BoxBooks]). Kept between runs. */
    val books: StateFlow<BoxBooks> = shelf.books

    private val _stale = MutableStateFlow<Set<String>>(emptySet())
    /** Cards on the box that were changed on this phone since they were sent: they go again when the box is there and quiet. */
    val stale: StateFlow<Set<String>> = _stale.asStateFlow()

    private val _networks = MutableStateFlow<List<String>>(emptyList())
    /** The Wi-Fi networks the box knows, by name (as it last said). */
    val networks: StateFlow<List<String>> = _networks.asStateFlow()

    private val _power = MutableStateFlow<BoxPower?>(null)
    /** When the box goes to sleep, as it last said (null = it has not said yet). */
    val power: StateFlow<BoxPower?> = _power.asStateFlow()

    private val _wifiStep = MutableStateFlow<Int?>(null)
    /** What the switch to Wi-Fi for a card that is being sent is doing just now, as a string to show (null = no card is being sent). */
    val wifiStep: StateFlow<Int?> = _wifiStep.asStateFlow()

    private val _knobs = MutableStateFlow<BoxKnobs?>(null)
    /** How the box reads its knobs, as it last said (null = it has not said yet, or its firmware is older). */
    val knobs: StateFlow<BoxKnobs?> = _knobs.asStateFlow()

    /** Sets how the box reads its knobs. The box keeps it. */
    fun setKnobs(knobs: BoxKnobs) {
        scope.launch {
            val sent = say(buildJsonObject {
                put("c", "set")
                put("volPer", knobs.volumePer)
                put("volBurst", knobs.volumeBurstMs)
                put("songPer", knobs.songPer)
                put("songBurst", knobs.songBurstMs)
                put("volQuick", if (knobs.volumeQuick) 1 else 0)
                put("songQuick", if (knobs.songQuick) 1 else 0)
                put("beep", if (knobs.beep) 1 else 0)
            }) && say(buildJsonObject { put("c", "get") })
            if (sent) _knobs.value = knobs
            else _notices.tryEmit(app.getString(R.string.msg_box_failed, app.getString(R.string.msg_box_not_found)) to true)
        }
    }

    /** Sets when the box goes to sleep and to its deeper sleep, in minutes with nothing playing (0 = never). The box keeps it. */
    fun setPower(napAfterMin: Int, offAfterMin: Int) {
        scope.launch {
            val sent = say(buildJsonObject {
                put("c", "set")
                put("napAfter", napAfterMin)
                put("deepAfter", offAfterMin)
            }) && say(buildJsonObject { put("c", "get") })
            if (sent) _power.value = BoxPower(napAfterMin, offAfterMin)
            else _notices.tryEmit(app.getString(R.string.msg_box_failed, app.getString(R.string.msg_box_not_found)) to true)
        }
    }

    // The home Wi-Fi, as the phone has found it this run (by Android's handle for the network the phone is on):
    // where it was last tried, where it worked, and where the box knew no network at all.
    private var homeTriedOn: Long? = null
    private var homeWorkedOn: Long? = null
    private var homeNoUseOn: Long? = null

    private val _wifiAsk = MutableStateFlow<BoxWifiAsk?>(null)
    /** Set when the grown-up should be asked for a Wi-Fi password (see [BoxWifiAsk]). */
    val wifiAsk: StateFlow<BoxWifiAsk?> = _wifiAsk.asStateFlow()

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
        // Bluetooth was off when the app started (or is switched off and on again): there was nothing to open
        // then, so look for the box the moment Bluetooth comes on.
        try {
            app.registerReceiver(object : android.content.BroadcastReceiver() {
                override fun onReceive(context: android.content.Context, intent: android.content.Intent) {
                    val state = intent.getIntExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, -1)
                    if (state != android.bluetooth.BluetoothAdapter.STATE_ON) return
                    BoxLog.note(TAG, "Bluetooth has come on: looking for the box")
                    store.box.value?.let { link.open(it, now = true) }
                }
            }, android.content.IntentFilter(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED))
        } catch (e: Exception) {
            BoxLog.trouble(TAG, "could not listen for Bluetooth coming on", e)
        }
        scope.launch {
            app.settings.settings.map(::boxSettings).distinctUntilChanged().collect { if (link.signedIn.value) say(it) }
        }
        scope.launch {
            // What lifting a card off the box does is chosen per card in the app: the box is told for the card it
            // has on it or playing, and again whenever that choice changes (the box keeps it with the card's songs).
            val onBox = _state.map { listOfNotNull(it?.cardOnReader, it?.playingUid).filter(String::isNotEmpty).distinct() }.distinctUntilChanged()
            combine(link.signedIn, onBox, app.cards.cards, app.settings.settings) { signedIn, uids, cards, s ->
                if (!signedIn) emptyList()
                else uids.mapNotNull { uid -> cards.firstOrNull { it.uid == uid }?.let { BoxSend.liftCommand(it, s) } }
            }.distinctUntilChanged().collect { rules -> rules.forEach { say(it) } }
        }
        scope.launch {
            // A card was changed or deleted on the phone: the box follows. With the box away, what is to be done
            // is kept (BoxShelf) and done at its next sign-in. (A moment's wait: the editor saves in steps.)
            combine(app.cards.cards, app.settings.settings) { cards, _ -> cards }.collectLatest {
                delay(3000)
                catchUp()
            }
        }
    }

    /** The app has come to the front, or Bluetooth has just been allowed: look for the box now, not just patiently. */
    fun retry() {
        start()
        val box = store.box.value ?: return
        link.open(box, now = true)
        // (Already connected: the list of its cards is asked for afresh, which also carries places in books across.)
        refreshCards()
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
        shelf.forget()
        _stale.value = emptySet()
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
                askCards()  // (and what is waiting for the box is done when the list has come: catchUp)
            }
            "cardinfo" -> BoxCard.from(event)?.let { card ->
                synchronized(listing) { listing.removeAll { it.uid.equals(card.uid, ignoreCase = true) }; listing += card }
                // (Also the answer to a change of one card: the list on screen follows at once.)
                shelf.update { b -> if (b.onBox.any { it.uid.equals(card.uid, ignoreCase = true) }) b.copy(onBox = b.onBox.map { if (it.uid.equals(card.uid, ignoreCase = true)) card else it }) else b }
            }
            "cards" -> scope.launch {
                val last = synchronized(listing) { listing.lastOrNull()?.uid }
                if (event.int("more") == 1 && last != null) {
                    say(buildJsonObject {
                        put("c", "cards")
                        put("after", last)
                        put("max", LIST_PAGE)
                    })
                } else {
                    val all = synchronized(listing) { listing.toList() }
                    val free = event["sdFreeMB"]?.jsonPrimitive?.content?.toLongOrNull() ?: -1
                    shelf.update { it.copy(onBox = all, freeMb = free, listedAt = System.currentTimeMillis()) }
                    catchUp()
                }
            }
            "hp" -> headphones.onEvent(event)
            "settings" -> {
                // The box keeps its own name, so a second phone, or this one after pairing again, shows it too.
                val box = store.box.value
                val name = event.str("name")
                if (box != null && name != null && name != box.label) store.save(box.copy(label = name))
                val nap = event.int("napAfter")
                val off = event.int("deepAfter")
                if (nap != null && off != null) _power.value = BoxPower(nap, off)
                val volPer = event.int("volPer")
                val songPer = event.int("songPer")
                if (volPer != null && songPer != null) _knobs.value = BoxKnobs(volPer, event.int("volBurst") ?: 0, songPer, event.int("songBurst") ?: 0, event.int("volQuick") == 1, event.int("songQuick") == 1, event.int("beep") == 1)
                event["nets"]?.let { nets -> _networks.value = try { nets.jsonArray.map { it.jsonPrimitive.content } } catch (_: Exception) { emptyList() } }
            }
            "nets" -> {
                val seen = try { event["seen"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty() } catch (_: Exception) { emptyList() }
                takeHeard(event, seen)
                if (_scan.value is BoxScan.Looking) _scan.value = BoxScan.Found(seen)
            }
            "wififail" -> {
                val seen = try { event["seen"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty() } catch (_: Exception) { emptyList() }
                if (event["dbm"] != null) takeHeard(event, seen)
                val reason = event.str("why").orEmpty()
                BoxLog.note(TAG, "the box could not use the home Wi-Fi: $reason; it hears $seen")
                // No network the box knows where the phone is now: next time straight to the hotspot, as long
                // as the phone stays on this Wi-Fi.
                if (reason == "none" || reason == "weak") homeNoUseOn = homeTriedOn
                // ("phone": the network keeps its devices apart; "join": it would not let the box in just now. A password would not help.)
                if (reason == "none" || reason == "password") {
                    _wifiAsk.value = BoxWifiAsk(reason, seen)
                    BoxWifiNotice.show(app)
                }
            }
            "state" -> takeState(parseState(event))
            "card" -> event.str("uid")?.let { uid -> scope.launch { onCardAsked(uid) } }
        }
    }

    /** The strengths that came with the names of a look around ("dbm", in the same order). */
    private fun takeHeard(event: JsonObject, seen: List<String>) {
        val dbm = try { event["dbm"]?.jsonArray?.map { it.jsonPrimitive.content.toIntOrNull() ?: 0 }.orEmpty() } catch (_: Exception) { emptyList() }
        if (dbm.size == seen.size) _heard.value = seen.zip(dbm).toMap()
    }

    private fun takeState(s: BoxState) {
        _state.value = s
        val last = _wifiSignal.value
        if (s.wifiKind.isNotEmpty() && s.wifiRssi != 0) _wifiSignal.value = BoxWifiSignal(s.wifiKind == "hot", s.wifiRssi, now = true)
        else if (s.wifiKind.isEmpty() && last?.now == true) _wifiSignal.value = last.copy(now = false)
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
        fromPhone = o.int("fromPhone") == 1,
        waiting = o.int("wait") == 1,
        wifiKind = o.str("wifi").orEmpty(),
        wifiRssi = o.int("rssi") ?: 0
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
            if (o.str("e") == "state") takeState(parseState(o))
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
    /** Jumps to [seconds] into the song that is playing. */
    fun seekTo(seconds: Int) {
        val now = _state.value ?: return
        seekBy(seconds - now.positionSec)
    }

    /**
     * Starts [card] on the box from the phone, as if it had been put on the box. A card the box has not got is
     * asked for by the box in the usual way ([onCardAsked]), so it is sent and starts playing as it arrives.
     */
    fun playCard(card: Card) {
        scope.launch {
            val said = BoxSend.uidPattern.matches(card.uid) && say(buildJsonObject {
                put("c", "card")
                put("uid", card.uid)
            })
            if (!said) _notices.tryEmit(app.getString(R.string.msg_box_failed, app.getString(R.string.msg_box_not_found)) to true)
        }
    }

    /**
     * Keeps asking the box what it is doing, once a second, for as long as the caller runs it (the remote screen:
     * by itself the box only says so when something changes, and every few seconds while it plays).
     */
    suspend fun keepWatching() {
        while (true) {
            if (link.signedIn.value || overWifi != null) say(buildJsonObject { put("c", "state") })
            delay(1000)
        }
    }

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
        val asked = SystemClock.elapsedRealtime()
        val card = app.cards.get(uid)
        // (Worked out once and handed on: for a long audiobook, asking the phone about the file takes a moment.)
        val tracks = if (card == null || !BoxSend.canSend(card)) emptyList() else try {
            var found = withContext(Dispatchers.IO) { BoxSend.tracksOf(app, card) }
            if (card.sourceType == SourceType.PODCAST || card.sourceType == SourceType.YOTO) {
                // The phone may have to download it first (a new episode, a card never played here). That can take
                // a while: the box is told now that the card is coming, so it does not give up on the phone.
                say(buildJsonObject {
                    put("c", "coming")
                    put("uid", uid)
                })
                BoxSend.prepare(app, card)
                found = withContext(Dispatchers.IO) { BoxSend.tracksOf(app, card) }
            }
            found
        } catch (_: Exception) {
            emptyList()
        }
        if (card == null || tracks.isEmpty()) {
            BoxLog.note(TAG, "the box asked for $uid: nothing here for it")
            say(buildJsonObject {
                put("c", "nocard")
                put("uid", uid)
            })
            return
        }
        BoxLog.note(TAG, "the box asked for $uid: sending ${card.displayName(app)}")
        try {
            sendCard(card, tracks, asked)
        } catch (e: Exception) {
            BoxLog.trouble(TAG, "could not send $uid", e)
            _notices.tryEmit(app.getString(R.string.msg_box_failed, e.message ?: app.getString(R.string.msg_something_went_wrong)) to true)
        }
    }

    /**
     * Puts [card] on the box: gets the box onto Wi-Fi (the network the phone is on anyway when the box knows it,
     * else the box's own hotspot), lets the box play from the phone at once, and copies the files. Throws
     * IllegalStateException with a reason in words when it can't.
     *
     * [known] are the card's songs when they have been worked out already; [askedAt] is when the box asked
     * (for the log: how long each step took).
     */
    suspend fun sendCard(card: Card, known: List<BoxSend.Track>? = null, askedAt: Long = SystemClock.elapsedRealtime()) = sendLock.withLock {
        val box = store.box.value ?: throw IllegalStateException(app.getString(R.string.msg_box_not_paired))
        if (!BoxSend.uidPattern.matches(card.uid)) throw IllegalStateException(app.getString(R.string.msg_box_not_nfc))
        val name = card.displayName(app)
        fun mark(what: String, step: Int? = null) {
            BoxLog.note(TAG, "send ${card.uid}: $what (${SystemClock.elapsedRealtime() - askedAt} ms)")
            if (step != null) _wifiStep.value = step
        }
        _sending.value = BoxSending(name, 0f)
        var poll: Job? = null
        var server: BoxMediaServer? = null
        try {
            val tracks = known ?: run {
                BoxSend.prepare(app, card)  // (a podcast or Yoto card: the phone downloads what it has not got yet)
                withContext(Dispatchers.IO) { BoxSend.tracksOf(app, card) }
            }
            if (tracks.isEmpty()) throw IllegalStateException(app.getString(R.string.msg_box_nothing))
            // The box may be a moment away from being signed in (it has just woken up, say).
            if (withTimeoutOrNull(8000) { while (!link.signedIn.value) delay(100) } == null) {
                throw IllegalStateException(app.getString(R.string.msg_box_not_found))
            }
            // "It is coming": the box makes its little sound, so the child knows the card was understood.
            link.send(buildJsonObject {
                put("c", "coming")
                put("uid", card.uid)
            })
            val names = BoxSend.fileNames(tracks)
            val files = names.zip(tracks).toMap()
            val key = ByteArray(16).also { SecureRandom().nextBytes(it) }.let(PairedBox::toHex)
            mark("songs known, asking the box for Wi-Fi", R.string.box_step_asking)

            // First choice: the Wi-Fi the phone is on anyway, if the box knows it. The phone stays where it is.
            var client: BoxClient? = null
            val home = wifi.home()
            var hotspotAsked = false
            var joined: android.net.Network? = null  // already on the box's hotspot (the home Wi-Fi fell through to it)
            val homeHandle = home?.first?.networkHandle
            if (home != null && _networks.value.isNotEmpty() && homeHandle == homeNoUseOn) {
                mark("the box knows no network here (found out last time): straight to its hotspot", R.string.box_step_straight)
            } else if (home != null && _networks.value.isNotEmpty()) {
                val s = withContext(Dispatchers.IO) { BoxMediaServer(home.second, files, key) }
                server = s
                homeTriedOn = homeHandle
                val answer = link.request(buildJsonObject {
                    put("c", "wifi")
                    put("on", 1)
                    put("home", 1)
                    put("fall", 1)  // if the home Wi-Fi does not work: the hotspot at once, no coming back to say so
                    put("phone", home.second.hostAddress)
                    put("port", s.port)
                    put("key", key)
                })
                if (answer.int("home") == 1) {
                    val falls = answer.int("fall") == 1
                    withTimeoutOrNull(3000) { while (link.signedIn.value) delay(50) }
                    // Three things can happen now, and the phone goes with the first: the box calls on the home
                    // Wi-Fi; the box's hotspot comes up instead (the phone starts looking for it after a moment:
                    // later where the home Wi-Fi has worked before); or the box is back on Bluetooth (it gave up).
                    val began = SystemClock.elapsedRealtime()
                    val lookAfter = if (homeHandle == homeWorkedOn) HOME_KNOWN_WAIT_MS else HOME_FIRST_WAIT_MS
                    var joining: Deferred<android.net.Network?>? = null
                    var boxAddress: InetAddress? = null
                    var back = false
                    while (true) {
                        val waited = SystemClock.elapsedRealtime() - began
                        val j = joining
                        if (s.here.isCompleted) {
                            boxAddress = s.here.await()
                            break
                        }
                        if (j != null && j.isCompleted) {
                            joined = j.await()
                            break
                        }
                        if (link.signedIn.value) {
                            back = true
                            break
                        }
                        if (waited > HOME_WAIT_MS + (if (falls) 30_000 else 0)) break
                        if (falls && j == null && waited >= lookAfter) {
                            mark("no call from the box yet: looking for its hotspot as well", R.string.box_step_both)
                            joining = scope.async { wifi.join(box) }
                        }
                        delay(100)
                    }
                    if (boxAddress != null) {
                        joining?.cancel()
                        if (joining != null) wifi.leave()
                        homeWorkedOn = homeHandle
                        mark("the box is on the home Wi-Fi at ${boxAddress.hostAddress}", R.string.box_step_home)
                        client = BoxClient(home.first.socketFactory, boxAddress, key = key)
                    } else {
                        s.stop()
                        server = null
                        if (homeWorkedOn == homeHandle) homeWorkedOn = null
                        if (joined != null) {
                            mark("the home Wi-Fi did not work, on the box's hotspot instead", R.string.box_step_hotspot_after_home)
                        } else if (back) {
                            // The box went back to Bluetooth by itself and says why (onEvent, "wififail").
                            joining?.cancel()
                            if (joining != null) wifi.leave()
                            mark("the home Wi-Fi did not work, the box is back on Bluetooth", R.string.box_step_back)
                        } else {
                            joining?.cancel()
                            throw IllegalStateException(app.getString(if (falls) R.string.msg_box_no_wifi else R.string.msg_box_not_found))
                        }
                    }
                } else {
                    s.stop()
                    server = null
                    hotspotAsked = true  // the box knows no network after all and is opening its hotspot
                }
            }

            // Otherwise the box's own hotspot, which the phone has to move over to.
            if (client == null) {
                val network = joined ?: run {
                    if (!hotspotAsked) {
                        link.request(buildJsonObject {
                            put("c", "wifi")
                            put("on", 1)
                        })
                    }
                    // The box drops Bluetooth as its hotspot comes up. Asking Android for the hotspot before it is on the
                    // air costs dear: Android looks once, finds nothing, and only looks again many seconds later.
                    withTimeoutOrNull(3000) { while (link.signedIn.value) delay(50) }
                    delay(HOTSPOT_START_MS)
                    mark("asking Android for the box's hotspot", R.string.box_step_joining)
                    wifi.join(box) ?: throw IllegalStateException(app.getString(R.string.msg_box_no_wifi))
                }
                mark("on the box's hotspot", R.string.box_step_hotspot)
                client = BoxClient(network.socketFactory, InetAddress.getByName(HOTSPOT_ADDRESS))
                server = wifi.addressOn(network)?.let { withContext(Dispatchers.IO) { BoxMediaServer(it, files, key) } }
            }

            val over = client
            val songs = server
            withContext(Dispatchers.IO) {
                val info = waitForBox(over)
                if (!info.sd) throw IllegalStateException(app.getString(R.string.msg_box_no_sd))
                overWifi = over
                if (songs != null) {
                    // From here the box can play any song of the card, landed or not.
                    takeStateFrom(over.command(buildJsonObject {
                        put("c", "incoming")
                        put("uid", card.uid)
                        put("base", songs.base)
                        put("names", names.joinToString(","))
                    }.toString()))
                    mark("told the box where the songs are")
                    // The first song gets a head start: the copying would crowd it off the box's small Wi-Fi.
                    val playing = waitUntilPlaying(over, card.uid)
                    mark(if (playing) "the box is playing from the phone" else "the box is not playing (card lifted, or slow to start)")
                }
                poll = scope.launch {
                    while (isActive) {
                        delay(2000)
                        say(buildJsonObject { put("c", "state") })
                    }
                }

                // (A book that was cut into its chapters has them as files now: no chapter marks to send along.)
                val marks = if (card.sourceType == SourceType.LOCAL_FILE && tracks.size > 1) emptyList() else card.chapters.map { it.startMs to it.title }
                BoxSend.sync(over, card.uid, name, tracks, marks) {
                    _sending.value = BoxSending(name, it)
                }
                // (After the files: sending clears the card's folder of everything else.)
                over.command(BoxSend.liftCommand(card, app.settings.settings.value).toString())
                mark("all copied", R.string.box_step_done)
                val key = keyOf(card, tracks)
                val placeMarks = BoxPlace.marks(tracks)
                // (Its files are new: whatever place the box kept for it is gone, and the phone's is the one to go by.)
                shelf.update {
                    it.copy(
                        sent = it.sent + (card.uid to key),
                        marks = if (placeMarks != null) it.marks + (card.uid to placeMarks) else it.marks - card.uid,
                        places = it.places - card.uid,
                        placeSyncedAt = it.placeSyncedAt - card.uid
                    )
                }
                _stale.value = _stale.value - card.uid
                takeStateFrom(over.command(buildJsonObject {
                    put("c", "done")
                    put("uid", card.uid)
                }.toString()))
                // Back to Bluetooth, on both sides.
                try {
                    over.command("""{"c":"wifi","on":0}""")
                } catch (_: IOException) {
                }
            }
            _notices.tryEmit(app.getString(R.string.msg_box_sent, name, box.name) to false)
        } catch (e: BoxClient.Refused) {
            throw IllegalStateException(app.getString(R.string.msg_box_refused, e.message))
        } catch (e: IOException) {
            BoxLog.trouble(TAG, "send ${card.uid}: lost the box", e)
            throw IllegalStateException(app.getString(R.string.msg_box_lost))
        } finally {
            poll?.cancel()
            server?.stop()
            overWifi = null
            wifi.leave()
            _sending.value = null
            _wifiStep.value = null
            BoxShrink.stop()  // (pieces of a book being made smaller ahead of time: no more of them)
            File(app.cacheDir, "box-out").deleteRecursively()
        }
    }

    /**
     * Waits a few seconds for the box to be sounding the card's first song. False = it is not going to just now
     * (the card is no longer on the box, or the song is slow to start): the copying goes ahead either way.
     */
    private fun waitUntilPlaying(client: BoxClient, uid: String): Boolean {
        val until = SystemClock.elapsedRealtime() + HEAD_START_MS
        while (true) {
            val s = _state.value
            if (s == null || s.playingUid != uid || !s.loaded || s.paused) return false
            if (!s.waiting && (!s.fromPhone || s.positionSec >= 1)) return true
            if (SystemClock.elapsedRealtime() >= until) return false
            Thread.sleep(250)
            try {
                takeStateFrom(client.command("""{"c":"state"}"""))
            } catch (_: IOException) {
                return false
            }
        }
    }

    // ---------------------------------------------------------------- the cards on the box

    /** Asks the box which cards it has (they come as events: "cardinfo" lines, then "cards"). */
    private suspend fun askCards() {
        synchronized(listing) { listing.clear() }
        say(buildJsonObject {
            put("c", "cards")
            put("max", LIST_PAGE)
        })
    }

    /** The "On the box" list wants to be fresh. */
    fun refreshCards() {
        scope.launch { if (link.signedIn.value) askCards() }
    }

    /**
     * Takes a card off the box (its songs there are deleted; the card on the phone is untouched). With the box
     * away it is remembered and done when the box is back.
     */
    fun removeFromBox(uid: String) {
        shelf.update { it.copy(remove = it.remove + uid, sent = it.sent - uid, marks = it.marks - uid, places = it.places - uid, placeSyncedAt = it.placeSyncedAt - uid) }
        scope.launch { catchUp() }
    }

    /** What decides which files the box should hold for [card] (see [BoxShelf.contentKey]). */
    private suspend fun keyOf(card: Card, known: List<BoxSend.Track>? = null): String {
        // A podcast or Yoto card stands for whatever the phone has downloaded for it just now (the newest episode).
        val extra = if (card.sourceType == SourceType.PODCAST || card.sourceType == SourceType.YOTO) {
            try {
                (known ?: withContext(Dispatchers.IO) { BoxSend.tracksOf(app, card) }).joinToString(";") { it.title }
            } catch (_: Exception) {
                ""
            }
        } else ""
        return BoxShelf.contentKey(card, extra)
    }

    /**
     * Brings the box up to date with the phone: cards deleted here are taken off it, the rules of every card it
     * has are set to the phone's, and a card that was changed here since it was sent is sent again (one at a
     * time, and not while the box is playing). Called at every sign-in once the box has listed its cards, and
     * whenever a card changes on the phone; with the box away it only notes what was deleted.
     */
    private suspend fun catchUp() {
        if (store.box.value == null) return
        val cards = app.cards.cards.value
        val gone = BoxShelf.deleted(shelf.books.value, cards)
        if (gone.isNotEmpty()) shelf.update { it.copy(remove = it.remove + gone, sent = it.sent - gone, marks = it.marks - gone, places = it.places - gone, placeSyncedAt = it.placeSyncedAt - gone) }
        if (!link.signedIn.value || !catchUpLock.tryLock()) return
        try {
            for (uid in shelf.books.value.remove) {
                val answer = try {
                    link.request(buildJsonObject {
                        put("c", "cardrm")
                        put("uid", uid)
                    }, timeoutMs = 20_000)  // (deleting a long audiobook's files takes the box a while)
                } catch (_: Exception) {
                    return
                }
                if (answer.str("e") == "ok" || answer.str("why") == "no such card") {
                    BoxLog.note(TAG, "took $uid off the box")
                    shelf.update { b -> b.copy(remove = b.remove - uid, onBox = b.onBox.filterNot { it.uid.equals(uid, ignoreCase = true) }) }
                }
            }
            val settings = app.settings.settings.value
            val stale = mutableSetOf<String>()
            var toSend: Card? = null
            for (there in shelf.books.value.onBox) {
                val card = cards.firstOrNull { it.uid.equals(there.uid, ignoreCase = true) } ?: continue
                val rule = BoxSend.liftCommand(card, settings)
                if (rule.str("mode") != there.lift || rule.int("grace") != there.grace || rule.str("again") != there.again ||
                    rule.int("shuffle") != there.shuffle || rule.int("sleep") != there.sleepMin
                ) {
                    // (As "cardset": its answer is the card as the box now has it, which the list takes.)
                    say(buildJsonObject {
                        put("c", "cardset")
                        put("uid", card.uid)
                        put("lift", rule.str("mode"))
                        put("grace", rule.int("grace"))
                        put("again", rule.str("again"))
                        put("shuffle", rule.int("shuffle"))
                        put("sleep", rule.int("sleep"))
                    })
                }
                syncPlace(card, there)
                val sentKey = shelf.books.value.sent[card.uid] ?: continue
                if (!BoxSend.canSend(card)) continue
                val key = keyOf(card)
                if (key != sentKey) {
                    stale += card.uid
                    if (toSend == null && "${card.uid}/$key" !in triedAndFailed) toSend = card
                }
            }
            _stale.value = stale
            val now = _state.value
            val card = toSend ?: return
            if (sendLock.isLocked || (now != null && now.loaded && !now.paused)) return
            BoxLog.note(TAG, "${card.uid} was changed on the phone: sending it to the box again")
            try {
                sendCard(card)  // (the box signs in again afterwards, which brings the next one)
            } catch (e: Exception) {
                BoxLog.trouble(TAG, "could not send ${card.uid} again", e)
                triedAndFailed += "${card.uid}/${keyOf(card)}"
            }
        } finally {
            catchUpLock.unlock()
        }
    }

    /**
     * A card that continues: whichever of the phone and the box played it last, the other picks up from there
     * ([BoxPlace]). [there] is the card as the box has just listed it, with the place it keeps.
     */
    private suspend fun syncPlace(card: Card, there: BoxCard) {
        // (A shuffled card keeps no place on the box; a trimmed one counts its milliseconds differently on the phone.)
        if (!card.continues || card.shuffle || card.clips.isNotEmpty()) return
        val books = shelf.books.value
        val marks = books.marks[card.uid] ?: return
        // Playing on the phone this moment: its place is still moving. Next time.
        if (app.player.nowPlaying.value?.let { it.card.uid == card.uid && it.isPlaying } == true) return
        val phone = app.positions.get(card.uid)
        val boxPlace = BoxPlace.word(there.song, there.sec)
        fun same(place: String) = shelf.update {
            it.copy(places = it.places + (card.uid to place), placeSyncedAt = it.placeSyncedAt + (card.uid to System.currentTimeMillis()))
        }
        when (BoxPlace.decide(boxPlace, books.places[card.uid], phone?.updatedAt, books.placeSyncedAt[card.uid] ?: 0)) {
            BoxPlace.Way.BOX_TO_PHONE -> {
                val place = BoxPlace.toPhone(marks, there.song, there.sec)
                if (place != null) {
                    app.positions.save(card.uid, place.first, place.second)
                    BoxLog.note(TAG, "${card.uid}: the box got to song ${there.song + 1}, ${there.sec} s in; the phone carries on from there")
                } else if (books.places[card.uid].orEmpty().isNotEmpty()) {
                    app.positions.clear(card.uid)  // played to its end on the box
                    BoxLog.note(TAG, "${card.uid}: played to its end on the box; the phone starts it from the beginning too")
                }
                same(boxPlace)
            }
            BoxPlace.Way.PHONE_TO_BOX -> {
                val place = phone?.let { BoxPlace.toBox(marks, it.mediaId, it.positionMs) }
                if (place == null) {
                    same(boxPlace)  // (the phone is in a part of it the box has not got: nothing to carry over)
                } else if (say(buildJsonObject {
                        put("c", "cardset")
                        put("uid", card.uid)
                        put("song", place.first)
                        put("sec", place.second)
                    })
                ) {
                    BoxLog.note(TAG, "${card.uid}: the phone got to song ${place.first + 1}, ${place.second} s in; the box carries on from there")
                    same(BoxPlace.word(place.first, place.second))
                }
            }
            BoxPlace.Way.NONE -> {}
        }
    }

    // ---------------------------------------------------------------- the Wi-Fi networks the box knows

    /**
     * Gives the box a Wi-Fi network to fetch cards over (the one the phone is on at home, say), or a new password
     * for one it knows. The password goes scrambled with the box's secret: the Bluetooth link itself is not secret.
     */
    fun addNetwork(ssid: String, password: String) {
        val box = store.box.value ?: return
        homeNoUseOn = null  // (the box knows one more network now: worth trying again)
        scope.launch {
            val nonce = ByteArray(16).also { SecureRandom().nextBytes(it) }
            val plain = password.toByteArray()
            val mixed = ByteArray(plain.size)
            for (i in plain.indices step 32) {
                val stream = box.mac("boopbox-wifi".toByteArray() + nonce + byteArrayOf((i / 32).toByte()))
                for (j in i until minOf(i + 32, plain.size)) mixed[j] = (plain[j].toInt() xor stream[j - i].toInt()).toByte()
            }
            val sent = plain.size <= 64 && say(buildJsonObject {
                put("c", "netadd")
                put("ssid", ssid.trim())
                put("nonce", PairedBox.toHex(nonce))
                put("pass", PairedBox.toHex(mixed))
            }) && say(buildJsonObject { put("c", "get") })
            if (sent) {
                _wifiAsk.value = null
                BoxWifiNotice.clear(app)
                _notices.tryEmit(app.getString(R.string.box_wifi_saved, ssid.trim()) to false)
            } else {
                _notices.tryEmit(app.getString(R.string.msg_box_failed, app.getString(R.string.msg_box_not_found)) to true)
            }
        }
    }

    fun forgetNetwork(ssid: String) {
        scope.launch {
            say(buildJsonObject {
                put("c", "netdel")
                put("ssid", ssid)
            })
            say(buildJsonObject { put("c", "get") })
        }
    }

    /** The grown-up has seen the question about the Wi-Fi and does not want to answer it now. */
    private val _scan = MutableStateFlow<BoxScan?>(null)
    /** Set while the grown-up is adding a network: the box's look around, and what it found. */
    val scan: StateFlow<BoxScan?> = _scan.asStateFlow()

    /**
     * Has the box look around for Wi-Fi networks. It can only do that with Bluetooth off, so it goes away for a few
     * seconds and says what it heard when it is back ([scan] goes from Looking to Found, or to Failed).
     */
    fun scanNetworks() {
        val box = store.box.value ?: return
        if (_scan.value is BoxScan.Looking) return
        _scan.value = BoxScan.Looking
        scope.launch {
            val asked = try {
                link.request(buildJsonObject { put("c", "scan") }).str("e") == "ok"
            } catch (_: Exception) {
                false
            }
            if (asked) {
                // The box drops Bluetooth, looks, and comes back: be quick to find it again.
                withTimeoutOrNull(4000) { while (link.signedIn.value) delay(50) }
                link.open(box, now = true)
                withTimeoutOrNull(SCAN_WAIT_MS) { while (_scan.value is BoxScan.Looking) delay(100) }
            }
            if (_scan.value is BoxScan.Looking) _scan.value = BoxScan.Failed
        }
    }

    /** The grown-up is done with (or has given up on) adding a network. */
    fun endScan() {
        _scan.value = null
    }

    fun dismissWifiAsk() {
        _wifiAsk.value = null
        BoxWifiNotice.clear(app)
    }

    /** The hotspot takes a second or two to answer after the phone has joined it. */
    private fun waitForBox(client: BoxClient): BoxClient.Info {
        var last: Exception? = null
        repeat(25) {
            try {
                return client.info(timeoutMs = 2000)
            } catch (e: Exception) {
                last = e
                Thread.sleep(200)
            }
        }
        throw IOException("the box did not answer on its hotspot", last)
    }

    private companion object {
        const val TAG = "BoxManager"
        const val HOTSPOT_ADDRESS = "192.168.4.1"
        /** How long the box gets to join the home Wi-Fi and call the phone (it gives up by itself a little sooner). */
        const val HOME_WAIT_MS = 26_000L
        /**
         * From the box dropping Bluetooth to the phone looking for its hotspot as well, in case the home Wi-Fi is
         * not working out: about when the hotspot is up if the box hears no network it knows (a look around of a
         * second and a half, then the hotspot). Too early costs dear, see HOTSPOT_START_MS.
         */
        const val HOME_FIRST_WAIT_MS = 3_000L
        /** The same where the home Wi-Fi worked last time: the box gets the time it needs to join it. */
        const val HOME_KNOWN_WAIT_MS = 9_000L
        /** How long the box gets to look around for networks and be back on Bluetooth. */
        const val SCAN_WAIT_MS = 40_000L
        /** From the box dropping Bluetooth to its hotspot being on the air. */
        const val HOTSPOT_START_MS = 700L
        /** How long the first song gets to start playing from the phone before the copying begins. */
        const val HEAD_START_MS = 6_000L
        /** Cards per answer when the box lists what it has (each is a line over Bluetooth). */
        const val LIST_PAGE = 20
    }
}
