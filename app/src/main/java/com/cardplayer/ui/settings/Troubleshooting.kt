package com.cardplayer.ui.settings

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.cardplayer.R
import com.cardplayer.diag.DiagLog
import com.cardplayer.diag.DiagReport

/**
 * Help → Troubleshooting: the phone, the settings that matter and the recent events, to look at here or send
 * to whoever is helping (as a text file through the share sheet).
 */
@Composable
internal fun TroubleshootingGroup() {
    val context = LocalContext.current
    var report by remember { mutableStateOf<String?>(null) }
    // Bumped after clearing, so the count under "Show report" catches up.
    var version by remember { mutableIntStateOf(0) }
    val events = remember(version, report) { DiagLog.snapshot().size }

    SettingsGroup(
        title = stringResource(R.string.diag_title),
        info = stringResource(R.string.diag_info)
    ) {
        SettingRow(
            title = stringResource(R.string.diag_send_report),
            note = stringResource(R.string.diag_send_report_note),
            onClick = { sendReport(context) }
        )
        SettingRow(
            title = stringResource(R.string.diag_show_report),
            note = pluralStringResource(R.plurals.diag_events, events, events),
            onClick = { report = DiagReport.build(context) }
        )
        SettingRow(
            title = stringResource(R.string.diag_clear),
            enabled = events > 0,
            onClick = {
                DiagLog.clear()
                version++
                Toast.makeText(context, R.string.diag_cleared, Toast.LENGTH_SHORT).show()
            }
        )
    }

    report?.let { text ->
        AlertDialog(
            onDismissRequest = { report = null },
            title = { Text(stringResource(R.string.diag_show_report)) },
            text = {
                Box(
                    Modifier
                        .heightIn(max = 480.dp)
                        .verticalScroll(rememberScrollState())
                ) {
                    SelectionContainer {
                        Text(text, fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 14.sp, style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    report = null
                    sendReport(context)
                }) { Text(stringResource(R.string.diag_send_report)) }
            },
            dismissButton = { TextButton(onClick = { report = null }) { Text(stringResource(R.string.diag_close)) } }
        )
    }
}

private fun sendReport(context: Context) {
    try {
        context.startActivity(DiagReport.shareIntent(context))
    } catch (e: Exception) {
        Toast.makeText(context, context.getString(R.string.diag_send_failed, e.message ?: e.javaClass.simpleName), Toast.LENGTH_LONG).show()
    }
}
