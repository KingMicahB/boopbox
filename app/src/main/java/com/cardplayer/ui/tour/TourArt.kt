package com.cardplayer.ui.tour

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.remember
import androidx.compose.ui.BiasAbsoluteAlignment
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.cardplayer.R
import kotlin.math.roundToInt

/**
 * The small looping pictures on a guide's card. Each one carries its own words (a caption, or a label per thing
 * shown): a picture alone turned out to be a riddle.
 */
@Composable
fun TourArtwork(art: TourArt, modifier: Modifier = Modifier) {
    val box = modifier
        .fillMaxWidth()
        .clip(RoundedCornerShape(16.dp))
        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
        .padding(horizontal = 12.dp, vertical = 10.dp)
    when (art) {
        TourArt.PLAYER_ZONES -> PlayerZones(box)
        TourArt.HOLD_CARD -> HoldCard(box)
        TourArt.SHARE_SHEET -> ShareSheet(box)
        TourArt.BEDTIME -> BedtimeThings(box)
        TourArt.SPLIT -> SplitWave(box)
    }
}

/** 0..1, looping every [ms]. */
@Composable
private fun loop(ms: Int): Float {
    val t by rememberInfiniteTransition(label = "art").animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(ms, easing = LinearEasing), RepeatMode.Restart),
        label = "t"
    )
    return t
}

/** The line of words under a picture. */
@Composable
private fun Caption(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = modifier.fillMaxWidth()
    )
}

/**
 * The player's touch areas: a phone, upright as the toddler holds it, with every area marked, and beside it what
 * each one does, in words. One at a time lights up, on the phone and in the list: the middle (play / pause, hold to
 * stop), top (louder), bottom (quieter), right / left (skip), then a finger sliding across (move through the song).
 */
@Composable
private fun PlayerZones(modifier: Modifier) {
    val t = loop(12000)
    val phase = (t * 6).toInt().coerceIn(0, 5)
    val within = t * 6 - phase
    val primary = MaterialTheme.colorScheme.primary
    val outline = MaterialTheme.colorScheme.onSurfaceVariant
    val lines = listOf(R.string.gz_tap, R.string.gz_hold, R.string.gz_top, R.string.gz_bottom, R.string.gz_sides, R.string.gz_slide)
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Box(Modifier.size(width = 84.dp, height = 132.dp)) {
            Canvas(Modifier.fillMaxSize()) {
                val w = size.width
                val h = size.height
                val lit = primary.copy(alpha = 0.4f)
                when (phase) {
                    0, 1 -> drawCircle(lit, radius = w * 0.26f, center = Offset(w / 2, h / 2))
                    2 -> drawRect(lit, Offset(0f, 0f), Size(w, h * 0.25f))
                    3 -> drawRect(lit, Offset(0f, h * 0.75f), Size(w, h * 0.25f))
                    4 -> {
                        drawRect(lit, Offset(w * 0.75f, h * 0.25f), Size(w * 0.25f, h * 0.5f))
                        drawRect(lit, Offset(0f, h * 0.25f), Size(w * 0.25f, h * 0.5f))
                    }
                    5 -> drawLine(primary, Offset(w * 0.2f, h * 0.66f), Offset(w * 0.2f + w * 0.6f * within, h * 0.66f), strokeWidth = 4.dp.toPx(), cap = StrokeCap.Round)
                }
                // Holding the middle: the ring that fills before it stops.
                if (phase == 1) {
                    val r = w * 0.3f
                    drawArc(primary, -90f, 360f * within, false, Offset(w / 2 - r, h / 2 - r), Size(2 * r, 2 * r), style = Stroke(3.dp.toPx()))
                }
                // Where one area ends and the next begins, always there, faintly.
                val faint = outline.copy(alpha = 0.3f)
                val hair = 1.dp.toPx()
                drawLine(faint, Offset(0f, h * 0.25f), Offset(w, h * 0.25f), hair)
                drawLine(faint, Offset(0f, h * 0.75f), Offset(w, h * 0.75f), hair)
                drawLine(faint, Offset(w * 0.25f, h * 0.25f), Offset(w * 0.25f, h * 0.75f), hair)
                drawLine(faint, Offset(w * 0.75f, h * 0.25f), Offset(w * 0.75f, h * 0.75f), hair)
                drawRoundRect(outline, Offset.Zero, size, CornerRadius(14.dp.toPx()), style = Stroke(2.dp.toPx()))
            }
            // Each area's sign stays put; the one being shown is the bright one. Left and right are the phone's
            // own sides, whichever way the language reads.
            @Composable
            fun Sign(symbol: String, x: Float, y: Float, on: Boolean) {
                Text(
                    symbol,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (on) MaterialTheme.colorScheme.onSurface else outline.copy(alpha = 0.55f),
                    modifier = Modifier.align(BiasAbsoluteAlignment(x, y)).padding(5.dp).clearAndSetSemantics { }
                )
            }
            Sign(if (phase == 1) "■" else "▶", 0f, 0f, phase <= 1)
            Sign("+", 0f, -1f, phase == 2)
            Sign("−", 0f, 1f, phase == 3)
            Sign("⏮", -1f, 0f, phase == 4)
            Sign("⏭", 1f, 0f, phase == 4)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            lines.forEachIndexed { i, line ->
                Text(
                    stringResource(line),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (i == phase) FontWeight.Bold else FontWeight.Normal,
                    color = if (i == phase) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/**
 * The phone seen from behind (its camera in the corner), a card coming to rest on its back, then rings going out
 * from the card and music notes rising: it was read, it plays. The caption says which side this is.
 */
@Composable
private fun HoldCard(modifier: Modifier) {
    val t = loop(3000)
    val primary = MaterialTheme.colorScheme.primary
    val outline = MaterialTheme.colorScheme.onSurfaceVariant
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.size(width = 200.dp, height = 124.dp)) {
            Canvas(Modifier.fillMaxSize()) {
                val phoneW = 66.dp.toPx()
                val phoneH = 118.dp.toPx()
                val phone = Offset(size.width / 2 - phoneW / 2 + 22.dp.toPx(), (size.height - phoneH) / 2)
                drawRoundRect(outline.copy(alpha = 0.12f), phone, Size(phoneW, phoneH), CornerRadius(12.dp.toPx()))
                drawRoundRect(outline, phone, Size(phoneW, phoneH), CornerRadius(12.dp.toPx()), style = Stroke(2.dp.toPx()))
                // The camera: what makes this the back.
                val cam = Offset(phone.x + 7.dp.toPx(), phone.y + 7.dp.toPx())
                drawRoundRect(outline.copy(alpha = 0.5f), cam, Size(20.dp.toPx(), 28.dp.toPx()), CornerRadius(6.dp.toPx()), style = Stroke(1.5.dp.toPx()))
                drawCircle(outline, radius = 4.dp.toPx(), center = Offset(cam.x + 10.dp.toPx(), cam.y + 8.dp.toPx()))
                drawCircle(outline, radius = 4.dp.toPx(), center = Offset(cam.x + 10.dp.toPx(), cam.y + 20.dp.toPx()))
                // The card slides in from the side and rests on the back.
                val move = (t / 0.4f).coerceAtMost(1f)
                val eased = 1f - (1f - move) * (1f - move)
                val cardW = 46.dp.toPx()
                val cardH = 72.dp.toPx()
                val from = Offset(2.dp.toPx(), (size.height - cardH) / 2)
                val to = Offset(phone.x + (phoneW - cardW) / 2 + 6.dp.toPx(), phone.y + (phoneH - cardH) / 2 + 8.dp.toPx())
                val at = Offset(from.x + (to.x - from.x) * eased, from.y + (to.y - from.y) * eased)
                // Read: rings going out from under the card.
                if (t > 0.42f) {
                    val out = ((t - 0.42f) / 0.5f).coerceAtMost(1f)
                    val centre = Offset(to.x + cardW / 2, to.y + cardH / 2)
                    drawCircle(primary.copy(alpha = (1f - out) * 0.7f), radius = cardW * (0.5f + 0.7f * out), center = centre, style = Stroke(2.dp.toPx()))
                    if (out > 0.3f) {
                        val second = (out - 0.3f) / 0.7f
                        drawCircle(primary.copy(alpha = (1f - second) * 0.5f), radius = cardW * (0.5f + 0.5f * second), center = centre, style = Stroke(2.dp.toPx()))
                    }
                }
                drawRoundRect(primary, at, Size(cardW, cardH), CornerRadius(7.dp.toPx()))
                drawRoundRect(Color.White.copy(alpha = 0.6f), Offset(at.x + cardW * 0.2f, at.y + cardH * 0.14f), Size(cardW * 0.6f, cardW * 0.6f), CornerRadius(5.dp.toPx()))
            }
            // Landed: notes.
            if (t > 0.5f) {
                val rise = ((t - 0.5f) / 0.5f).coerceAtMost(1f)
                Text(
                    "♪ ♫",
                    fontSize = 22.sp,
                    color = primary,
                    modifier = Modifier
                        .align(BiasAbsoluteAlignment(1f, -1f))
                        .offset { IntOffset(0, (18.dp.toPx() * (1f - rise)).roundToInt()) }
                        .alpha(1f - rise * 0.6f)
                        .clearAndSetSemantics { }
                )
            }
        }
        Caption(stringResource(R.string.gs_art_hold))
    }
}

/**
 * Another app's Share button is tapped, the share sheet comes up, and BoopBox in it is tapped. The caption names
 * the moment being shown: "1. Tap Share on a song", then "2. Pick BoopBox".
 */
@Composable
private fun ShareSheet(modifier: Modifier) {
    val t = loop(4400)
    val primary = MaterialTheme.colorScheme.primary
    val surface = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.22f)
    val sheet = MaterialTheme.colorScheme.surface
    val sheetUp = ((t - 0.42f) / 0.12f).coerceIn(0f, 1f)
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.size(width = 200.dp, height = 124.dp).clip(RoundedCornerShape(12.dp))) {
            // The other app: a song, and its Share button (tapped at the start).
            Box(Modifier.fillMaxSize()) {
                Canvas(Modifier.fillMaxSize()) {
                    drawRoundRect(surface, Offset(12.dp.toPx(), 10.dp.toPx()), Size(52.dp.toPx(), 52.dp.toPx()), CornerRadius(8.dp.toPx()))
                    drawRoundRect(surface, Offset(76.dp.toPx(), 18.dp.toPx()), Size(90.dp.toPx(), 10.dp.toPx()), CornerRadius(5.dp.toPx()))
                    drawRoundRect(surface, Offset(76.dp.toPx(), 38.dp.toPx()), Size(60.dp.toPx(), 10.dp.toPx()), CornerRadius(5.dp.toPx()))
                    if (t in 0.18f..0.4f) {
                        val out = (t - 0.18f) / 0.22f
                        drawCircle(primary.copy(alpha = 0.35f * (1f - out)), radius = 12.dp.toPx() + 14.dp.toPx() * out, center = Offset(size.width - 28.dp.toPx(), 88.dp.toPx()))
                    }
                }
                Icon(
                    Icons.Default.Share,
                    contentDescription = null,
                    tint = primary,
                    modifier = Modifier.align(BiasAbsoluteAlignment(1f, -1f)).absoluteOffset(x = (-16).dp, y = 76.dp).size(24.dp)
                )
            }
            // The share sheet, with BoopBox among the apps (tapped near the end).
            if (sheetUp > 0f) {
                Box(
                    Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(66.dp)
                        .graphicsLayer { translationY = (1f - sheetUp) * 66.dp.toPx() }
                        .clip(RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp))
                        .background(sheet)
                ) {
                    Row(
                        Modifier.align(Alignment.Center),
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Canvas(Modifier.size(30.dp)) { drawCircle(Color.Gray.copy(alpha = 0.4f)) }
                        val pressed = t in 0.74f..0.88f
                        Box(contentAlignment = Alignment.Center, modifier = Modifier.size(44.dp)) {
                            if (pressed) Canvas(Modifier.fillMaxSize()) { drawCircle(primary.copy(alpha = 0.35f)) }
                            Image(
                                painter = painterResource(R.drawable.boopbox_logo),
                                contentDescription = null,
                                modifier = Modifier
                                    .size(if (pressed) 32.dp else 36.dp)
                                    .clip(RoundedCornerShape(10.dp))
                            )
                        }
                        Canvas(Modifier.size(30.dp)) { drawCircle(Color.Gray.copy(alpha = 0.4f)) }
                        Canvas(Modifier.size(30.dp)) { drawCircle(Color.Gray.copy(alpha = 0.4f)) }
                    }
                }
            }
        }
        Caption(stringResource(if (t < 0.42f) R.string.gs_art_share_1 else R.string.gs_art_share_2))
    }
}

/** What bedtime hours switch on by themselves, each with its name under it, lighting up one after another. */
@Composable
private fun BedtimeThings(modifier: Modifier) {
    val t = loop(5000)
    val things = listOf(
        "🕖" to R.string.gs_art_bed_time,
        "🔉" to R.string.gs_art_bed_quiet,
        "⏲️" to R.string.gs_art_bed_timer,
        "🌙" to R.string.gs_art_bed_light
    )
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.Top) {
        things.forEachIndexed { i, (emoji, label) ->
            val shown = (t * 6 - i).coerceIn(0f, 1f)
            Column(
                Modifier.weight(1f).alpha(0.35f + 0.65f * shown),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(emoji, fontSize = 30.sp, modifier = Modifier.clearAndSetSemantics { }.graphicsLayer { scaleX = 0.8f + 0.2f * shown; scaleY = 0.8f + 0.2f * shown })
                Text(
                    stringResource(label),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}

/** One long file's sound wave; a cut drops into each quiet gap, and the pieces become songs 1, 2, 3. */
@Composable
private fun SplitWave(modifier: Modifier) {
    val t = loop(5200)
    val primary = MaterialTheme.colorScheme.primary
    val wave = MaterialTheme.colorScheme.onSurfaceVariant
    // Bar heights (0..1): three songs with two quiet gaps between them.
    val bars = remember {
        listOf(
            .5f, .8f, .6f, .9f, .7f, 1f, .6f, .8f, .5f, .7f, .08f, .05f,
            .6f, .9f, .7f, 1f, .8f, .6f, .9f, .5f, .8f, .6f, .07f, .05f,
            .7f, .5f, .9f, .8f, 1f, .6f, .8f, .7f, .5f, .6f
        )
    }
    val cuts = listOf(11, 23)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Canvas(Modifier.fillMaxWidth().height(64.dp)) {
            val step = size.width / bars.size
            val bar = step * 0.6f
            bars.forEachIndexed { i, v ->
                val h = size.height * 0.85f * v.coerceAtLeast(0.04f)
                drawRoundRect(
                    wave.copy(alpha = 0.7f),
                    Offset(i * step + (step - bar) / 2, (size.height - h) / 2),
                    Size(bar, h),
                    CornerRadius(bar / 2)
                )
            }
            cuts.forEachIndexed { n, at ->
                // Each cut drops in from the top, one after the other.
                val drop = ((t - 0.2f - 0.25f * n) / 0.12f).coerceIn(0f, 1f)
                if (drop > 0f) {
                    val x = at * step
                    drawLine(primary, Offset(x, 0f), Offset(x, size.height * drop), strokeWidth = 3.dp.toPx(), cap = StrokeCap.Round)
                }
            }
        }
        Row(Modifier.fillMaxWidth().alpha(((t - 0.6f) / 0.1f).coerceIn(0f, 1f)).clearAndSetSemantics { }) {
            listOf(11f, 12f, 11f).forEachIndexed { i, weight ->
                Text(
                    "♪ ${i + 1}",
                    style = MaterialTheme.typography.labelLarge,
                    color = primary,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.weight(weight)
                )
            }
        }
    }
}
