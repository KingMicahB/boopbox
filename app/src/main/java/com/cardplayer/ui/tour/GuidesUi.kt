package com.cardplayer.ui.tour

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.cardplayer.R
import com.cardplayer.ui.settings.SettingRow
import com.cardplayer.ui.settings.SettingsGroup

/**
 * Settings → Help → "Show me how": every guide as the question it answers, grouped, with a line under each saying
 * how long it is (or that it was seen, or is part of Plus). A guide in parts lists its parts under it, numbered,
 * each startable on its own. Plus guides on a free install ask first, then play look-only.
 */
@Composable
fun GuideList(
    plus: Boolean,
    hasCards: Boolean,
    seen: Set<String>,
    onStart: (guide: Guide, preview: Boolean, part: Int?) -> Unit,
    modifier: Modifier = Modifier
) {
    var askPlus by remember { mutableStateOf<Guide?>(null) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(R.string.guides_title), style = MaterialTheme.typography.titleLarge)
            Text(stringResource(R.string.guides_intro), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        GuideGroup.entries.forEach { group ->
            val guides = Guides.all.filter { it.listed && it.group == group }
            if (guides.isEmpty()) return@forEach
            SettingsGroup(stringResource(group.titleRes)) {
                guides.forEach { guide ->
                    val locked = guide.plus && !plus
                    val waitsForCard = guide.needsCards && !hasCards
                    val start = { part: Int? -> if (locked) askPlus = guide else onStart(guide, false, part) }
                    val steps = remember(guide.id) { Guides.stepCount(guide) }
                    val parts = remember(guide.id) { Guides.parts(guide) }
                    // The note line carries it all, so the question keeps the row's whole width:
                    // "⭐ Plus · 4 steps", "✓ Seen", "4 parts".
                    val state = when {
                        waitsForCard -> stringResource(R.string.guides_needs_card)
                        guide.id in seen -> "✓ " + stringResource(R.string.guides_done)
                        parts.isNotEmpty() -> pluralStringResource(R.plurals.guides_parts, parts.size, parts.size)
                        else -> pluralStringResource(R.plurals.guides_steps, steps, steps)
                    }
                    SettingRow(
                        title = stringResource(guide.titleRes),
                        note = if (guide.plus) "⭐ " + stringResource(R.string.plus_badge) + " · " + state else state,
                        enabled = !waitsForCard,
                        onClick = { start(null) },
                        // Just bought Plus: its guides are new until opened.
                        control = if (guide.plus && plus && guide.id !in seen) ({ NewBadge() }) else null
                    )
                    // A guide in parts: each part on its own row, numbered, startable by itself.
                    parts.forEachIndexed { i, part ->
                        SettingRow(
                            title = stringResource(part),
                            leading = {
                                Text(
                                    "${i + 1}",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.primary,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.width(24.dp)
                                )
                            },
                            onClick = { start(part) }
                        )
                    }
                }
            }
        }
    }

    askPlus?.let { guide ->
        AlertDialog(
            onDismissRequest = { askPlus = null },
            title = { Text("⭐ " + stringResource(R.string.guides_plus_title)) },
            text = { Text(stringResource(R.string.guides_plus_body)) },
            confirmButton = {
                TextButton(onClick = {
                    askPlus = null
                    onStart(guide, true, null)
                }) { Text(stringResource(R.string.tour_show_me)) }
            },
            dismissButton = { TextButton(onClick = { askPlus = null }) { Text(stringResource(R.string.common_not_now)) } }
        )
    }
}

@Composable
private fun NewBadge() {
    Surface(color = MaterialTheme.colorScheme.primary, contentColor = MaterialTheme.colorScheme.onPrimary, shape = RoundedCornerShape(50)) {
        Text(
            stringResource(R.string.guides_new),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
        )
    }
}
