package com.cardplayer.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cardplayer.R
import com.cardplayer.device.BoxManager

/**
 * The pop-up that asks the grown-up for a Wi-Fi password to give the speaker box, so the box can fetch cards
 * over the Wi-Fi the phone is on anyway (which is much quicker to start than the box's own hotspot).
 *
 * It comes up by itself, wherever the app is, when the box has just tried that Wi-Fi and could not use it
 * ([BoxManager.wifiAsk]): the box then says which networks it can hear, and those are offered to pick from.
 * (The phone can't offer its own network's name: Android only tells an app that with the location permission.)
 */
@Composable
fun BoxWifiPopup(box: BoxManager) {
    val ask by box.wifiAsk.collectAsStateWithLifecycle()
    val current = ask ?: return
    BoxWifiDialog(
        seen = current.seen,
        intro = stringResource(if (current.reason == "password") R.string.box_wifi_ask_password else R.string.box_wifi_ask_unknown),
        onSave = { ssid, password -> box.addNetwork(ssid, password) },
        onDismiss = { box.dismissWifiAsk() }
    )
}

/** Shown while the box is off looking for Wi-Fi networks (it takes a few seconds, and the box is out of reach meanwhile). */
@Composable
internal fun BoxWifiScanning(onCancel: () -> Unit) {
    AlertDialog(
        onDismissRequest = {},
        title = { Text(stringResource(R.string.box_wifi_scanning_title)) },
        text = {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                CircularProgressIndicator()
                Text(stringResource(R.string.box_wifi_scanning), style = MaterialTheme.typography.bodyMedium)
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onCancel) { Text(stringResource(R.string.common_cancel)) } }
    )
}

/** Pick one of [seen] (or type a name when there are none, or it is another one) and type its password. */
@Composable
internal fun BoxWifiDialog(seen: List<String>, intro: String, onSave: (String, String) -> Unit, onDismiss: () -> Unit) {
    var picked by remember { mutableStateOf(seen.firstOrNull()) }  // null = "another network": typed below
    var typedName by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    val name = (picked ?: typedName).trim()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.box_wifi_ask_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(intro, style = MaterialTheme.typography.bodyMedium)
                for (ssid in seen) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { picked = ssid },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(selected = picked == ssid, onClick = { picked = ssid })
                        Text(ssid)
                    }
                }
                if (seen.isNotEmpty()) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { picked = null },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(selected = picked == null, onClick = { picked = null })
                        Text(stringResource(R.string.box_wifi_other))
                    }
                }
                if (picked == null) {
                    OutlinedTextField(
                        value = typedName,
                        onValueChange = { typedName = it.take(32) },
                        singleLine = true,
                        label = { Text(stringResource(R.string.box_wifi_name)) }
                    )
                }
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it.take(63) },
                    singleLine = true,
                    label = { Text(stringResource(R.string.box_wifi_password)) },
                    visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        // The eye: a look at what has been typed (a Wi-Fi password is long, and typed blind it goes wrong).
                        IconButton(onClick = { showPassword = !showPassword }) {
                            Icon(
                                painterResource(if (showPassword) R.drawable.ic_eye_off else R.drawable.ic_eye),
                                contentDescription = stringResource(if (showPassword) R.string.box_wifi_hide_password else R.string.box_wifi_show_password)
                            )
                        }
                    },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password)
                )
                Text(
                    stringResource(R.string.box_wifi_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(name, password) }, enabled = name.isNotEmpty()) { Text(stringResource(R.string.common_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_not_now)) } }
    )
}
