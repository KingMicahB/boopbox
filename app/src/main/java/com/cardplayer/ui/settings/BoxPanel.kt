package com.cardplayer.ui.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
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
            for (ssid in networks) {
                SettingRow(
                    title = ssid,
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
                    SettingRow(
                        title = card?.displayName(context) ?: there.name.ifBlank { there.uid },
                        note = listOfNotNull(megabytes(there.kb), what).joinToString(" · "),
                        control = { TextButton(onClick = { removing = there }, enabled = !going) { Text(stringResource(R.string.box_card_remove)) } }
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
            SettingsGroup(stringResource(R.string.box_now_title)) {
                SettingRow(title = nowPlaying(now, cards.firstOrNull { it.uid == now.playingUid }?.displayName(context)))
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(onClick = { box.previous() }, enabled = now.loaded) { Text(stringResource(R.string.box_prev)) }
                    Button(onClick = { box.playPause() }, enabled = now.loaded) {
                        Text(stringResource(if (now.paused) R.string.box_play else R.string.box_pause))
                    }
                    OutlinedButton(onClick = { box.next() }, enabled = now.loaded) { Text(stringResource(R.string.box_next)) }
                }
            }
            SettingsGroup(stringResource(R.string.box_volume)) {
                // The slider follows the finger; the box hears about it when the finger lifts.
                var dragged by remember(now.volume) { mutableStateOf(now.volume.toFloat()) }
                androidx.compose.material3.Slider(
                    value = dragged.coerceIn(0f, now.volumeLimit.toFloat()),
                    onValueChange = { dragged = it },
                    onValueChangeFinished = { box.setVolume(dragged.roundToInt()) },
                    valueRange = 0f..now.volumeLimit.coerceAtLeast(1).toFloat(),
                    modifier = Modifier.padding(horizontal = 16.dp)
                )
                Text(
                    stringResource(if (now.bedtime) R.string.box_volume_bedtime else R.string.box_volume_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 12.dp)
                )
            }
            SettingsGroup(stringResource(R.string.box_sleep)) {
                SettingRow(
                    title = if (now.sleepSec > 0) stringResource(R.string.box_sleep_left, (now.sleepSec + 59) / 60) else stringResource(R.string.box_sleep_off)
                )
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    for (minutes in listOf(0, 15, 30, 60)) {
                        OutlinedButton(onClick = { box.sleepIn(minutes) }) {
                            Text(if (minutes == 0) stringResource(R.string.settings_off) else stringResource(R.string.box_sleep_minutes, minutes))
                        }
                    }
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
