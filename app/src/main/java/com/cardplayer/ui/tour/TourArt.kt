package com.cardplayer.ui.tour

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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

/** The small looping pictures guides use instead of paragraphs. Only drawn: the card's title says what they show. */
@Composable
fun TourArtwork(art: TourArt, modifier: Modifier = Modifier) {
    val box = modifier
        .fillMaxWidth()
        .height(150.dp)
        .clip(RoundedCornerShape(16.dp))
        .clearAndSetSemantics { }
    when (art) {
        TourArt.PLAYER_ZONES -> PlayerZones(box)
        TourArt.HOLD_CARD -> HoldCard(box)
        TourArt.SHARE_SHEET -> ShareSheet(box)
        TourArt.BEDTIME -> BedtimeThings(box)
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

/**
 * A phone on its side… no: upright, as the toddler holds it. One area at a time lights up with what touching it
 * does: the middle (play / pause, hold to stop), top (louder), bottom (quieter), right / left (skip), then a finger
 * sliding across (move through the song).
 */
@Composable
private fun PlayerZones(modifier: Modifier) {
    val t = loop(9000)
    val phase = (t * 6).toInt().coerceIn(0, 5)
    val within = t * 6 - phase
    val primary = MaterialTheme.colorScheme.primary
    val outline = MaterialTheme.colorScheme.onSurfaceVariant
    Box(modifier, contentAlignment = Alignment.Center) {
        Box(Modifier.size(width = 92.dp, height = 140.dp)) {
            Canvas(Modifier.fillMaxSize()) {
                val w = size.width
                val h = size.height
                val lit = primary.copy(alpha = 0.35f)
                when (phase) {
                    0, 1 -> drawCircle(lit, radius = w * 0.26f, center = Offset(w / 2, h / 2))
                    2 -> drawRect(lit, Offset(0f, 0f), Size(w, h * 0.25f))
                    3 -> drawRect(lit, Offset(0f, h * 0.75f), Size(w, h * 0.25f))
                    4 -> {
                        drawRect(lit, Offset(w * 0.75f, h * 0.25f), Size(w * 0.25f, h * 0.5f))
                        drawRect(lit, Offset(0f, h * 0.25f), Size(w * 0.25f, h * 0.5f))
                    }
                    5 -> drawLine(primary, Offset(w * 0.2f, h * 0.62f), Offset(w * 0.2f + w * 0.6f * within, h * 0.62f), strokeWidth = 4.dp.toPx())
                }
                // Holding the middle: the ring that fills before it stops.
                if (phase == 1) {
                    val r = w * 0.3f
                    drawArc(primary, -90f, 360f * within, false, Offset(w / 2 - r, h / 2 - r), Size(2 * r, 2 * r), style = Stroke(3.dp.toPx()))
                }
                drawRoundRect(outline, Offset.Zero, size, CornerRadius(14.dp.toPx()), style = Stroke(2.dp.toPx()))
            }
            val symbol = listOf("▶ ❚❚", "■", "+", "−", "⏮   ⏭", "↔")[phase]
            val at = when (phase) {
                2 -> Alignment.TopCenter
                3 -> Alignment.BottomCenter
                else -> Alignment.Center
            }
            Text(
                symbol,
                fontSize = 22.sp,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.align(at).offset(y = if (phase == 2) 6.dp else if (phase == 3) (-6).dp else 0.dp)
            )
        }
    }
}

/** A card comes down onto the back of the phone, and music notes rise: it plays. */
@Composable
private fun HoldCard(modifier: Modifier) {
    val t = loop(2600)
    val primary = MaterialTheme.colorScheme.primary
    val outline = MaterialTheme.colorScheme.onSurfaceVariant
    Box(modifier, contentAlignment = Alignment.Center) {
        Box(Modifier.size(width = 200.dp, height = 140.dp)) {
            Canvas(Modifier.fillMaxSize()) {
                val phoneW = 70.dp.toPx()
                val phoneH = 120.dp.toPx()
                val phone = Offset(size.width / 2 - phoneW / 2 + 20.dp.toPx(), (size.height - phoneH) / 2)
                drawRoundRect(outline, phone, Size(phoneW, phoneH), CornerRadius(12.dp.toPx()), style = Stroke(2.dp.toPx()))
                // The card slides in from the left and rests on the phone.
                val move = (t / 0.45f).coerceAtMost(1f)
                val eased = 1f - (1f - move) * (1f - move)
                val cardW = 56.dp.toPx()
                val cardH = 86.dp.toPx()
                val from = Offset(4.dp.toPx(), (size.height - cardH) / 2)
                val to = Offset(phone.x + (phoneW - cardW) / 2, phone.y + (phoneH - cardH) / 2)
                val at = Offset(from.x + (to.x - from.x) * eased, from.y + (to.y - from.y) * eased)
                drawRoundRect(primary, at, Size(cardW, cardH), CornerRadius(8.dp.toPx()))
                drawRoundRect(Color.White.copy(alpha = 0.6f), Offset(at.x + cardW * 0.2f, at.y + cardH * 0.15f), Size(cardW * 0.6f, cardW * 0.6f), CornerRadius(6.dp.toPx()))
            }
            // Landed: notes.
            if (t > 0.5f) {
                val rise = (t - 0.5f) / 0.5f
                Text(
                    "♪ ♫",
                    fontSize = 24.sp,
                    color = primary,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .offset { IntOffset(0, (20.dp.toPx() * (1f - rise)).roundToInt()) }
                        .alpha(1f - rise * 0.6f)
                )
            }
        }
    }
}

/** Another app's Share button is tapped, the share sheet comes up, and BoopBox in it is tapped. */
@Composable
private fun ShareSheet(modifier: Modifier) {
    val t = loop(3600)
    val primary = MaterialTheme.colorScheme.primary
    val surface = MaterialTheme.colorScheme.surfaceVariant
    val sheetUp = ((t - 0.3f) / 0.15f).coerceIn(0f, 1f)
    Box(modifier, contentAlignment = Alignment.Center) {
        Box(Modifier.size(width = 200.dp, height = 140.dp).clip(RoundedCornerShape(12.dp))) {
            // The other app: a song, and its Share button (tapped at the start).
            Box(Modifier.fillMaxSize()) {
                Canvas(Modifier.fillMaxSize()) {
                    drawRoundRect(surface, Offset(12.dp.toPx(), 12.dp.toPx()), Size(56.dp.toPx(), 56.dp.toPx()), CornerRadius(8.dp.toPx()))
                    drawRoundRect(surface, Offset(78.dp.toPx(), 20.dp.toPx()), Size(90.dp.toPx(), 10.dp.toPx()), CornerRadius(5.dp.toPx()))
                    drawRoundRect(surface, Offset(78.dp.toPx(), 40.dp.toPx()), Size(60.dp.toPx(), 10.dp.toPx()), CornerRadius(5.dp.toPx()))
                    if (t in 0.1f..0.3f) drawCircle(primary.copy(alpha = 0.3f), radius = 20.dp.toPx(), center = Offset(size.width - 28.dp.toPx(), 92.dp.toPx()))
                }
                Icon(
                    Icons.Default.Share,
                    contentDescription = null,
                    tint = primary,
                    modifier = Modifier.align(Alignment.TopEnd).offset(x = (-16).dp, y = 80.dp).size(24.dp)
                )
            }
            // The share sheet, with BoopBox among the apps (tapped near the end).
            if (sheetUp > 0f) {
                Box(
                    Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(70.dp)
                        .graphicsLayer { translationY = (1f - sheetUp) * 70.dp.toPx() }
                        .clip(RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp))
                ) {
                    Canvas(Modifier.fillMaxSize()) { drawRect(surface) }
                    Row(
                        Modifier.align(Alignment.Center),
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Canvas(Modifier.size(30.dp)) { drawCircle(Color.Gray.copy(alpha = 0.4f)) }
                        val pressed = t in 0.7f..0.85f
                        Image(
                            painter = painterResource(R.drawable.boopbox_logo),
                            contentDescription = null,
                            modifier = Modifier
                                .size(if (pressed) 34.dp else 38.dp)
                                .clip(RoundedCornerShape(10.dp))
                        )
                        Canvas(Modifier.size(30.dp)) { drawCircle(Color.Gray.copy(alpha = 0.4f)) }
                        Canvas(Modifier.size(30.dp)) { drawCircle(Color.Gray.copy(alpha = 0.4f)) }
                    }
                }
            }
        }
    }
}

/** At bedtime, by themselves: a clock, then quieter, a sleep timer and the night light, one after another. */
@Composable
private fun BedtimeThings(modifier: Modifier) {
    val t = loop(4000)
    Box(modifier, contentAlignment = Alignment.Center) {
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
            listOf("🕖", "🔉", "⏲️", "🌙").forEachIndexed { i, e ->
                val shown = ((t * 5 - i) ).coerceIn(0f, 1f)
                Text(e, fontSize = 34.sp, modifier = Modifier.alpha(shown).graphicsLayer { scaleX = 0.7f + 0.3f * shown; scaleY = 0.7f + 0.3f * shown })
            }
        }
    }
}
