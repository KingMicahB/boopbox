package com.cardplayer.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cardplayer.R
import com.cardplayer.device.BoxLog
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Settings → Speaker box → Live view: every message between the phone and the box as it passes (→ to the box,
 * ← from it, over Bluetooth or Wi-Fi), with the phone's own steps and decisions in between. For finding out why
 * a card was slow or did not come; nothing here is needed to use the box.
 */
@Composable
internal fun BoxDevLog() {
    var open by rememberSaveable { mutableStateOf(false) }
    var withState by rememberSaveable { mutableStateOf(false) }
    SettingsGroup(stringResource(R.string.box_log_title)) {
        SettingRow(
            title = stringResource(R.string.box_log_show),
            note = stringResource(R.string.box_log_note),
            control = { Switch(checked = open, onCheckedChange = { open = it }) }
        )
        if (!open) return@SettingsGroup
        val all by BoxLog.lines.collectAsStateWithLifecycle()
        val lines = if (withState) all else all.filter { !it.state }
        val clipboard = LocalClipboardManager.current
        val clock = SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT)
        fun text(line: BoxLog.Line): String {
            val mark = when (line.kind) {
                BoxLog.Kind.TO_BOX -> "→ ${line.way} "
                BoxLog.Kind.FROM_BOX -> "← ${line.way} "
                BoxLog.Kind.NOTE -> "· "
                BoxLog.Kind.TROUBLE -> "! "
            }
            return clock.format(Date(line.atMs)) + " " + mark + line.text
        }
        Row(Modifier.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(onClick = { clipboard.setText(AnnotatedString(lines.joinToString("\n", transform = ::text))) }) { Text(stringResource(R.string.box_log_copy)) }
            TextButton(onClick = { BoxLog.clear() }) { Text(stringResource(R.string.box_log_clear)) }
            Checkbox(checked = withState, onCheckedChange = { withState = it })
            Text(stringResource(R.string.box_log_state), style = MaterialTheme.typography.bodySmall)
        }
        val list = rememberLazyListState()
        // Follows the newest line.
        LaunchedEffect(lines.size) { if (lines.isNotEmpty()) list.scrollToItem(lines.size - 1) }
        SelectionContainer {
            LazyColumn(
                state = list,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(360.dp)
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp)
            ) {
                if (lines.isEmpty()) item { Text(stringResource(R.string.box_log_empty), style = MaterialTheme.typography.bodySmall) }
                items(lines, key = { it.id }) { line ->
                    Column {
                        Text(
                            text(line),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 14.sp,
                            color = when (line.kind) {
                                BoxLog.Kind.TO_BOX -> MaterialTheme.colorScheme.primary
                                BoxLog.Kind.FROM_BOX -> MaterialTheme.colorScheme.tertiary
                                BoxLog.Kind.NOTE -> MaterialTheme.colorScheme.onSurface
                                BoxLog.Kind.TROUBLE -> MaterialTheme.colorScheme.error
                            }.let { if (line.state) it.copy(alpha = 0.6f) else it }
                        )
                    }
                }
            }
        }
    }
}

