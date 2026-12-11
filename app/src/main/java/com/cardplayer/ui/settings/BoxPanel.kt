package com.cardplayer.ui.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.cardplayer.data.Card
import com.cardplayer.ui.CardSticker
import com.cardplayer.ui.PauseIcon
import com.cardplayer.ui.SkipIcon
import com.cardplayer.ui.StopIcon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cardplayer.MainViewModel
import com.cardplayer.R
import com.cardplayer.device.BoxHeadphones
import com.cardplayer.device.BoxKnobs
import com.cardplayer.device.BoxCard
import com.cardplayer.device.BoxLink
import com.cardplayer.device.BoxScan
import com.cardplayer.device.BoxState
import kotlin.math.roundToInt

/**
 * Settings → Speaker box: pairing with a BoopBox speaker box (by holding the phone on it), and, once paired,
 * what the box is playing, with the buttons to steer it from the phone.
 */
@Composable
internal fun BoxPanel(viewModel: MainViewModel) {
    val box = viewModel.box
    val paired by box.paired.collectAsStateWithLifecycle()
    val connected by box.connected.collectAsStateWithLifecycle()
    val state by box.state.collectAsStateWithLifecycle()
    val sending by box.sending.collectAsStateWithLifecycle()
    val pairing by box.pairing.collectAsStateWithLifecycle()
    val cards by viewModel.cardRepo.cards.collectAsStateWithLifecycle()
    val appSettings by viewModel.settings.collectAsStateWithLifecycle()
    val previousLabel = stringResource(R.string.box_prev)
    val nextLabel = stringResource(R.string.box_next)
    val context = LocalContext.current
    var allowed by remember { mutableStateOf(BoxLink.hasPermission(context)) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        allowed = BoxLink.hasPermission(context)
        if (allowed) box.retry()
    }
    var renaming by remember { mutableStateOf(false) }
    val networks by box.networks.collectAsStateWithLifecycle()
    val scan by box.scan.collectAsStateWithLifecycle()
    // Pairing mode switches the app's own card reading off: never leave it on by walking away from this page.
    DisposableEffect(Unit) { onDispose { box.pairing.value = false } }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (!allowed) {
            SettingsGroup {
                SettingRow(
                    title = stringResource(R.string.box_bluetooth_needed),
                    control = { Button(onClick = { ask.launch(BoxLink.permissions()) }) { Text(stringResource(R.string.box_bluetooth_allow)) } }
                )
            }
        }

        val current = paired
        if (current == null || pairing) {
            SettingsGroup(stringResource(if (pairing) R.string.box_pairing_title else R.string.settings_section_box_title)) {
                Text(
                    stringResource(if (pairing) R.string.box_pairing_body else R.string.box_pair_intro),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
                )
                Row(Modifier.padding(horizontal = 16.dp).padding(bottom = 12.dp)) {
                    if (pairing) OutlinedButton(onClick = { box.pairing.value = false }) { Text(stringResource(R.string.common_cancel)) }
                    else Button(onClick = { box.pairing.value = true }) { Text(stringResource(R.string.box_pair_button)) }
                }
            }
        }
        if (current == null) return@Column

        SettingsGroup(current.name) {
            val status = when {
                sending != null -> stringResource(R.string.box_status_sending, sending!!.cardName, (sending!!.progress * 100).roundToInt())
                connected -> stringResource(R.string.box_status_connected)
                else -> stringResource(R.string.box_status_away)
            }
            SettingRow(title = status)
            sending?.let { LinearProgressIndicator(progress = { it.progress }, modifier = Modifier.fillMaxWidth()) }
            // How good the connection is, each way it travels: Bluetooth as the phone hears the box, Wi-Fi as the
            // box hears the other side (it is only on while a card is being sent: what is shown then stays).
            val bluetoothSignal by box.bluetoothSignal.collectAsStateWithLifecycle()
            val wifiSignal by box.wifiSignal.collectAsStateWithLifecycle()
            val bluetoothLine = bluetoothSignal?.let { stringResource(R.string.box_signal_bt, signalWord(it), it) }
                ?: stringResource(R.string.box_signal_bt_none)
            val wifiLine = wifiSignal?.let {
                stringResource(
                    when {
                        it.hotspot && it.now -> R.string.box_signal_hotspot
                        it.hotspot -> R.string.box_signal_hotspot_last
                        it.now -> R.string.box_signal_home
                        else -> R.string.box_signal_home_last
                    },
                    signalWord(it.dbm), it.dbm
                )
            } ?: stringResource(R.string.box_signal_wifi_none)
            // While a card is being sent: where the switch to Wi-Fi has got to.
            val wifiStep by box.wifiStep.collectAsStateWithLifecycle()
            val stepLine = wifiStep?.let { "\n" + stringResource(it) }.orEmpty()
            SettingRow(title = stringResource(R.string.box_signal_title), note = bluetoothLine + "\n" + wifiLine + stepLine)
            // The player screen itself, pointed at the box: the same touches, and the card shelf to start a card there.
            SettingRow(
                title = stringResource(R.string.box_remote),
                note = stringResource(R.string.box_remote_note),
                onClick = { viewModel.openBoxRemote() }
            )
            // The box keeps its name itself, so it has to be there to be told a new one.
            SettingRow(
                title = stringResource(R.string.box_name),
                note = if (connected) current.name else stringResource(R.string.box_name_away),
                enabled = connected,
                onClick = { renaming = true }
            )
        }
        if (renaming) {
            var typed by remember { mutableStateOf(current.label) }
            AlertDialog(
                onDismissRequest = { renaming = false },
                title = { Text(stringResource(R.string.box_name_title)) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(value = typed, onValueChange = { typed = it.take(40) }, singleLine = true)
                        Text(
                            stringResource(R.string.box_name_hint, current.ownName),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        box.rename(typed)
                        renaming = false
                    }) { Text(stringResource(R.string.common_save)) }
                },
                dismissButton = { TextButton(onClick = { renaming = false }) { Text(stringResource(R.string.common_cancel)) } }
            )
        }

        // The Wi-Fi networks the box may join to fetch cards. The box keeps them, so it has to be there to change them.
        SettingsGroup(stringResource(R.string.box_wifi_title)) {
            Text(
                stringResource(R.string.box_wifi_blurb),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
            )
            val heard by box.heard.collectAsStateWithLifecycle()
            for (ssid in networks) {
                // (How well the box heard it the last time it looked around: a network it can hardly hear is no use to it.)
                val heardNote = heard?.let { all ->
                    all[ssid]?.let { stringResource(R.string.box_wifi_heard, signalWord(it), it) } ?: stringResource(R.string.box_wifi_not_heard)
                }
                SettingRow(
                    title = ssid,
                    note = heardNote,
                    control = { TextButton(onClick = { box.forgetNetwork(ssid) }, enabled = connected) { Text(stringResource(R.string.box_wifi_forget)) } }
                )
            }
            SettingRow(
                title = stringResource(R.string.box_wifi_add),
                note = if (connected) null else stringResource(R.string.box_wifi_away),
                enabled = connected,
                onClick = { box.scanNetworks() }
            )
        }
        // Adding a network: first the box looks around (it knows which networks it can use), then the grown-up picks.
        when (val looking = scan) {
            null -> {}
            is BoxScan.Looking -> BoxWifiScanning(onCancel = { box.endScan() })
            else -> {
                val seen = (looking as? BoxScan.Found)?.seen.orEmpty()
                BoxWifiDialog(
                    seen = seen,
                    intro = stringResource(if (seen.isEmpty()) R.string.box_wifi_add_intro else R.string.box_wifi_pick_intro),
                    onSave = { ssid, password ->
                        box.addNetwork(ssid, password)
                        box.endScan()
                    },
                    onDismiss = { box.endScan() }
                )
            }
        }

        // What the box holds (as it last said: it is shown while the box is asleep too), and what is waiting to be done there.
        val books by box.books.collectAsStateWithLifecycle()
        val stale by box.stale.collectAsStateWithLifecycle()
        var removing by remember { mutableStateOf<BoxCard?>(null) }
        if (books.listedAt != 0L) {
            SettingsGroup(stringResource(R.string.box_cards_title)) {
                Text(
                    listOfNotNull(
                        stringResource(R.string.box_cards_count, books.onBox.size),
                        books.freeMb.takeIf { it >= 0 }?.let { stringResource(R.string.box_cards_free, megabytes(it * 1024)) },
                        if (connected) null else stringResource(R.string.box_cards_as_last_seen)
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
                )
                for (there in books.onBox) {
                    val card = cards.firstOrNull { it.uid.equals(there.uid, ignoreCase = true) }
                    val going = books.remove.any { it.equals(there.uid, ignoreCase = true) }
                    val what = when {
                        going -> stringResource(R.string.box_card_removing)
                        !there.complete -> stringResource(R.string.box_card_part)
                        card != null && card.uid in stale -> stringResource(R.string.box_card_update)
                        card == null -> stringResource(R.string.box_card_other)
                        else -> null
                    }
                    // Each with its face, as in the card list; a tap opens the card.
                    SettingRow(
                        title = card?.displayName(context) ?: there.name.ifBlank { there.uid },
                        note = listOfNotNull(megabytes(there.kb), what).joinToString(" · "),
                        leading = { if (card != null) CardFace(card, appSettings.pixelArt) else Spacer(Modifier.width(34.dp)) },
                        onClick = card?.let { c -> { viewModel.openEditor(c.uid) } },
                        control = {
                            IconButton(onClick = { removing = there }, enabled = !going) {
                                Icon(
                                    Icons.Default.Delete,
                                    contentDescription = stringResource(R.string.box_card_remove),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (going) 0.3f else 1f)
                                )
                            }
                        }
                    )
                }
            }
        }
        removing?.let { there ->
            val name = cards.firstOrNull { it.uid.equals(there.uid, ignoreCase = true) }?.displayName(context) ?: there.name.ifBlank { there.uid }
            AlertDialog(
                onDismissRequest = { removing = null },
                title = { Text(stringResource(R.string.box_card_remove_title, name)) },
                text = { Text(stringResource(if (connected) R.string.box_card_remove_body else R.string.box_card_remove_body_away)) },
                confirmButton = {
                    TextButton(onClick = {
                        box.removeFromBox(there.uid)
                        removing = null
                    }) { Text(stringResource(R.string.box_card_remove)) }
                },
                dismissButton = { TextButton(onClick = { removing = null }) { Text(stringResource(R.string.common_cancel)) } }
            )
        }

        val now = state
        if ((connected || sending != null) && now != null) {
            // Laid out like the little player at the foot of the settings: the card's face, its name, and the
            // player's own glyphs. A tap on the row opens the remote.
            SettingsGroup(stringResource(R.string.box_now_title)) {
                val playing = cards.firstOrNull { it.uid.equals(now.playingUid, ignoreCase = true) }
                val tint = MaterialTheme.colorScheme.primary.copy(alpha = if (now.loaded) 1f else 0.3f)
                SettingRow(
                    title = if (now.loaded) playing?.displayName(context) ?: stringResource(R.string.box_unknown_card) else stringResource(R.string.box_now_nothing),
                    note = if (!now.loaded) null else listOf(
                        stringResource(if (now.paused) R.string.settings_mini_paused else R.string.settings_mini_playing),
                        "${now.index + 1} / ${now.count}"
                    ).joinToString(" · "),
                    leading = if (now.loaded && playing != null) {
                        { CardFace(playing, appSettings.pixelArt) }
                    } else null,
                    onClick = { viewModel.openBoxRemote() },
                    below = {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                            IconButton(onClick = { box.previous() }, enabled = now.loaded) {
                                SkipIcon(next = false, color = tint, modifier = Modifier.size(22.dp).semantics { contentDescription = previousLabel })
                            }
                            IconButton(onClick = { box.playPause() }, enabled = now.loaded) {
                                if (now.loaded && !now.paused) PauseIcon(modifier = Modifier.size(width = 16.dp, height = 18.dp), color = tint)
                                else Icon(Icons.Default.PlayArrow, contentDescription = stringResource(R.string.settings_play), tint = tint)
                            }
                            IconButton(onClick = { box.next() }, enabled = now.loaded) {
                                SkipIcon(next = true, color = tint, modifier = Modifier.size(22.dp).semantics { contentDescription = nextLabel })
                            }
                            IconButton(onClick = { box.stop() }, enabled = now.loaded) { StopIcon(modifier = Modifier.size(16.dp), color = tint) }
                        }
                    }
                )
                // The slider follows the finger; the box hears about it when the finger lifts.
                var dragged by remember(now.volume) { mutableStateOf(now.volume.toFloat()) }
                SettingRow(
                    title = stringResource(R.string.box_volume),
                    note = stringResource(if (now.bedtime) R.string.box_volume_bedtime else R.string.box_volume_note),
                    below = {
                        Slider(
                            value = dragged.coerceIn(0f, now.volumeLimit.toFloat()),
                            onValueChange = { dragged = it },
                            onValueChangeFinished = { box.setVolume(dragged.roundToInt()) },
                            valueRange = 0f..now.volumeLimit.coerceAtLeast(1).toFloat()
                        )
                    }
                )
                // The same chips as the phone's own sleep timer (Bedtime).
                SettingRow(
                    title = if (now.sleepSec > 0) stringResource(R.string.box_sleep_left, (now.sleepSec + 59) / 60) else stringResource(R.string.box_sleep_off),
                    below = {
                        Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            FilterChip(selected = now.sleepSec == 0, onClick = { box.sleepIn(0) }, label = { Text(stringResource(R.string.settings_off)) })
                            listOf(15, 30, 45, 60).forEach { mins ->
                                FilterChip(selected = false, onClick = { box.sleepIn(mins) }, label = { Text(stringResource(R.string.settings_minutes_short, mins)) })
                            }
                        }
                    }
                )
            }
        }

        // When the box sleeps to save its battery. The box keeps these, so it has to be there to change them.
        // What taking a card off the box does. The phone's own choice is per card, and for a card that is only
        // tapped on the phone it is "nothing": on the box, where the card lies on the reader, that surprises.
        SettingsGroup(stringResource(R.string.box_lift_title)) {
            SettingRow(title = stringResource(R.string.box_lift_row), note = stringResource(R.string.box_lift_note)) {
                ValueMenu(
                    listOf(
                        "pause" to stringResource(R.string.box_lift_pause),
                        "stop" to stringResource(R.string.box_lift_stop),
                        "phone" to stringResource(R.string.box_lift_phone)
                    ),
                    appSettings.boxCardRemoved
                ) { choice -> viewModel.updateSettings { it.copy(boxCardRemoved = choice) } }
            }
        }

        // How touchy the box's two knobs are (the box keeps it, so it has to be there to change it).
        val knobs by box.knobs.collectAsStateWithLifecycle()
        knobs?.let { k ->
            SettingsGroup(stringResource(R.string.box_knobs_title), info = stringResource(R.string.box_knobs_info)) {
                @Composable
                fun clicks(now: Int) = (listOf(1, 2, 3, 4) + now).distinct().sorted().map {
                    it to if (it == 1) stringResource(R.string.box_knobs_every_click) else stringResource(R.string.box_knobs_clicks, it)
                }
                @Composable
                fun bursts(now: Int) = (listOf(200, 300, 500, 800) + now).distinct().sorted().map {
                    it to stringResource(R.string.box_knobs_burst_time, it / 1000f)
                }
                // What a quick turn is: 0 = like a slow one, 1 = one step, 2 = something of its own.
                fun mode(burstMs: Int, quick: Boolean) = if (burstMs == 0) 0 else if (quick) 2 else 1
                fun burstFor(mode: Int, now: Int) = if (mode == 0) 0 else if (now > 0) now else 300
                @Composable
                fun modes(one: Int, own: Int) = listOf(
                    0 to stringResource(R.string.box_knobs_burst_off),
                    1 to stringResource(one),
                    2 to stringResource(own)
                )
                @Composable
                fun row(title: Int, choices: List<Pair<Int, String>>, now: Int, change: (Int) -> BoxKnobs) {
                    SettingRow(title = stringResource(title), enabled = connected) {
                        if (connected) ValueMenu(choices, now) { box.setKnobs(change(it)) }
                        else Text(choices.firstOrNull { it.first == now }?.second.orEmpty())
                    }
                }
                row(R.string.box_knobs_song_per, clicks(k.songPer), k.songPer) { k.copy(songPer = it) }
                row(R.string.box_knobs_song_quick, modes(R.string.box_knobs_song_one, R.string.box_knobs_song_own), mode(k.songBurstMs, k.songQuick)) {
                    k.copy(songBurstMs = burstFor(it, k.songBurstMs), songQuick = it == 2)
                }
                if (k.songBurstMs > 0) row(R.string.box_knobs_song_burst, bursts(k.songBurstMs), k.songBurstMs) { k.copy(songBurstMs = it) }
                row(R.string.box_knobs_volume_per, clicks(k.volumePer), k.volumePer) { k.copy(volumePer = it) }
                row(R.string.box_knobs_volume_quick, modes(R.string.box_knobs_volume_one, R.string.box_knobs_volume_own), mode(k.volumeBurstMs, k.volumeQuick)) {
                    k.copy(volumeBurstMs = burstFor(it, k.volumeBurstMs), volumeQuick = it == 2)
                }
                if (k.volumeBurstMs > 0) row(R.string.box_knobs_volume_burst, bursts(k.volumeBurstMs), k.volumeBurstMs) { k.copy(volumeBurstMs = it) }
                row(
                    R.string.box_knobs_beep,
                    listOf(0 to stringResource(R.string.box_knobs_beep_off), 1 to stringResource(R.string.box_knobs_beep_on)),
                    if (k.beep) 1 else 0
                ) { k.copy(beep = it == 1) }
            }
        }

        val power by box.power.collectAsStateWithLifecycle()
        power?.let { p ->
            SettingsGroup(stringResource(R.string.box_power_title), info = stringResource(R.string.box_power_info)) {
                @Composable
                fun minutes(choices: List<Int>, now: Int) = (choices + now).distinct().sortedBy { if (it == 0) Int.MAX_VALUE else it }
                    .map { it to if (it == 0) stringResource(R.string.box_power_never) else stringResource(R.string.settings_minutes_short, it) }
                SettingRow(
                    title = stringResource(R.string.box_power_nap),
                    note = if (connected) null else stringResource(R.string.box_name_away),
                    enabled = connected
                ) {
                    if (connected) ValueMenu(minutes(listOf(1, 2, 5, 10, 30, 0), p.napAfterMin), p.napAfterMin) { box.setPower(it, p.offAfterMin) }
                    else Text(if (p.napAfterMin == 0) stringResource(R.string.box_power_never) else stringResource(R.string.settings_minutes_short, p.napAfterMin))
                }
                SettingRow(
                    title = stringResource(R.string.box_power_off),
                    enabled = connected
                ) {
                    if (connected) ValueMenu(minutes(listOf(5, 10, 15, 30, 60, 0), p.offAfterMin), p.offAfterMin) { box.setPower(p.napAfterMin, it) }
                    else Text(if (p.offAfterMin == 0) stringResource(R.string.box_power_never) else stringResource(R.string.settings_minutes_short, p.offAfterMin))
                }
            }
        }

        if (connected) HeadphonesGroup(box.headphones)

        BoxDevLog()

        SettingsGroup {
            SettingRow(title = stringResource(R.string.box_pair_again), info = stringResource(R.string.box_pair_again_note), onClick = { box.pairing.value = true })
            SettingRow(title = stringResource(R.string.box_forget), onClick = { box.unpair() })
        }
    }
}

/**
 * The box's Bluetooth headphones: which ones, whether they are playing, and setting them up (the box looks round,
 * lists what it hears, and one is picked). Shown only for a box that knows about headphones.
 */
@Composable
private fun HeadphonesGroup(headphones: BoxHeadphones) {
    val state by headphones.state.collectAsStateWithLifecycle()
    val found by headphones.found.collectAsStateWithLifecycle()
    val restarting by headphones.restarting.collectAsStateWithLifecycle()
    var looked by remember { mutableStateOf(false) }
    val now = state
    if (now == null && !restarting) return

    SettingsGroup(stringResource(R.string.box_hp_title), info = stringResource(R.string.box_hp_note)) {
        if (restarting || now == null) {
            SettingRow(title = stringResource(R.string.box_hp_restarting))
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            return@SettingsGroup
        }
        if (now.chosen) {
            SettingRow(
                title = now.name.ifBlank { stringResource(R.string.box_hp_unnamed) },
                note = stringResource(
                    when {
                        now.playing -> R.string.box_hp_playing
                        now.connected -> R.string.box_hp_connected
                        else -> R.string.box_hp_away
                    }
                )
            )
        } else {
            SettingRow(title = stringResource(R.string.box_hp_none), note = stringResource(R.string.box_hp_intro))
        }
        // One button to a line: three side by side do not fit a phone, and the last was squeezed to a sliver.
        Column(
            Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            if (now.chosen && !now.connected) {
                OutlinedButton(onClick = { headphones.connect() }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.box_hp_connect)) }
            }
            OutlinedButton(
                onClick = {
                    looked = true
                    headphones.look()
                },
                enabled = !now.looking,
                modifier = Modifier.fillMaxWidth()
            ) { Text(stringResource(if (now.chosen) R.string.box_hp_other else R.string.box_hp_look)) }
            if (now.chosen) {
                TextButton(onClick = { headphones.forget() }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.box_hp_forget)) }
            }
        }
        if (now.looking) {
            SettingRow(title = stringResource(R.string.box_hp_looking))
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        for (one in found) {
            SettingRow(title = one.name.ifBlank { one.address }, note = stringResource(R.string.box_hp_pick), onClick = { headphones.pick(one) })
        }
        if (looked && !now.looking && found.isEmpty() && !now.connected) SettingRow(title = stringResource(R.string.box_hp_found_none))
    }
}

/** A card as it looks in the hand, small, at the start of a row: its sticker, or its picture on a card of its own colour. */
/** A strength in dBm, in a word. */
@Composable
private fun signalWord(dbm: Int): String = stringResource(
    when {
        dbm >= -65 -> R.string.box_signal_strong
        dbm >= -78 -> R.string.box_signal_fair
        else -> R.string.box_signal_weak
    }
)

@Composable
private fun CardFace(card: Card, pixel: Boolean) {
    CardSticker(
        sticker = card.stickerIfThere(),
        artwork = card.artworkUrl,
        seed = card.uid,
        color = card.color,
        modifier = Modifier.height(54.dp),
        cornerRadius = 6.dp,
        pixel = pixel
    )
}

/** A size in KB, as "48 MB" (or "1.2 GB"). */
private fun megabytes(kb: Long): String =
    if (kb >= 1024 * 1024) "%.1f GB".format(kb / 1024f / 1024f) else "${(kb + 512) / 1024} MB"

@Composable
private fun nowPlaying(state: BoxState, cardName: String?): String = when {
    !state.loaded -> stringResource(R.string.box_now_nothing)
    else -> stringResource(
        if (state.paused) R.string.box_now_paused else R.string.box_now_playing,
        cardName ?: stringResource(R.string.box_unknown_card),
        state.index + 1,
        state.count
    )
}
