package com.cardplayer.ui.tour

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.ButtonDefaults
import androidx.compose.runtime.key
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.cardplayer.R
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/** Where every [tourTarget] is on screen right now (window coordinates), for the spotlight to find. */
class TourRegistry {
    val rects = mutableStateMapOf<String, Rect>()
    /** The target the current step points at: it scrolls itself into view. */
    var active by mutableStateOf<String?>(null)
}

val LocalTourRegistry = staticCompositionLocalOf<TourRegistry?> { null }

/** Marks something a guide can spotlight. Does nothing to how it looks or what touching it does. */
fun Modifier.tourTarget(id: String): Modifier = composed {
    val registry = LocalTourRegistry.current
    if (registry == null) {
        Modifier
    } else {
        val requester = remember { BringIntoViewRequester() }
        val pointedAt = registry.active == id
        // Pointed at while scrolled out of sight: scroll it into view (after the screen has settled).
        LaunchedEffect(pointedAt) {
            if (pointedAt) {
                delay(200)
                requester.bringIntoView()
            }
        }
        DisposableEffect(registry, id) { onDispose { registry.rects.remove(id) } }
        Modifier
            .bringIntoViewRequester(requester)
            .onGloballyPositioned { registry.rects[id] = it.boundsInWindow() }
    }
}

/** Swallows every touch: the dimmed parts of the screen can't be used while a guide points at something. */
private fun Modifier.blockTouches(): Modifier = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) awaitPointerEvent().changes.forEach { it.consume() }
    }
}

/** What the overlay's buttons do. */
class TourActions(
    val next: () -> Unit,
    val skip: () -> Unit,
    val back: () -> Unit,
    val skipPart: () -> Unit,
    val end: () -> Unit,
    val choose: (TourChoice) -> Unit,
    val getPlus: () -> Unit
)

/**
 * A guide over the whole app: the screen dimmed except a hole round the step's target, a pulsing ring round the
 * hole, and a card saying what to do. On a step that wants something done the hole stays live (taps there reach
 * the real button); a look-only step or a Plus preview lets nothing through.
 * @param total how many steps the guide has the way it is going ([TourController.total]); null = not known yet.
 */
@Composable
fun TourOverlay(running: TourController.Running, total: Int?, registry: TourRegistry, actions: TourActions) {
    val step = running.step
    val density = LocalDensity.current
    var origin by remember { mutableStateOf(Offset.Zero) }
    var screen by remember { mutableStateOf(Rect.Zero) }
    val pad = with(density) { 8.dp.toPx() }
    val hole: Rect? = step.target
        ?.let { registry.rects[it] }
        ?.takeIf { it.width > 1f && it.height > 1f }
        ?.translate(-origin)
        ?.inflate(pad)
        ?.let { r -> if (screen == Rect.Zero) r else r.intersect(screen) }
        ?.takeIf { it.width > 1f && it.height > 1f }
    val live = step.live && !running.preview
    // A step about a row this screen doesn't have (a card that opens another app has no "next time it's tapped"):
    // given a moment to show up, then passed over.
    if (step.needsTarget && step.target != null) {
        LaunchedEffect(running.guide.id, step.id) {
            delay(900)
            if (registry.rects[step.target] == null) actions.next()
        }
    }
    // A live step with nothing to point at (hold a card to the phone, say): the screen underneath stays usable and clear.
    val dim = !(live && hole == null)

    val pulse by rememberInfiniteTransition(label = "tour").animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1100), RepeatMode.Restart),
        label = "ring"
    )
    val scrim = Color.Black.copy(alpha = 0.72f)
    val ring = MaterialTheme.colorScheme.primary

    Box(
        Modifier
            .fillMaxSize()
            .onGloballyPositioned {
                origin = it.positionInWindow()
                screen = Rect(Offset.Zero, Size(it.size.width.toFloat(), it.size.height.toFloat()))
            }
    ) {
        if (dim) {
            Canvas(
                Modifier
                    .fillMaxSize()
                    .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
            ) {
                drawRect(scrim)
                if (hole != null) {
                    val corner = CornerRadius(16.dp.toPx())
                    drawRoundRect(Color.Transparent, hole.topLeft, hole.size, corner, blendMode = BlendMode.Clear)
                    // The ring grows out of the hole and fades: "here".
                    val grow = 10.dp.toPx() * pulse
                    drawRoundRect(
                        color = ring.copy(alpha = 1f - pulse),
                        topLeft = Offset(hole.left - grow, hole.top - grow),
                        size = Size(hole.width + 2 * grow, hole.height + 2 * grow),
                        cornerRadius = CornerRadius(corner.x + grow),
                        style = Stroke(width = 3.dp.toPx())
                    )
                    drawRoundRect(ring, hole.topLeft, hole.size, corner, style = Stroke(width = 2.dp.toPx()))
                }
            }
        }

        // Touch blockers: everything but a live hole.
        when {
            !dim -> Unit
            hole == null || !live -> Box(Modifier.fillMaxSize().blockTouches())
            else -> {
                val w = screen.width
                val h = screen.height
                listOf(
                    Rect(0f, 0f, w, hole.top),
                    Rect(0f, hole.bottom, w, h),
                    Rect(0f, hole.top, hole.left, hole.bottom),
                    Rect(hole.right, hole.top, w, hole.bottom)
                ).filter { it.width > 0f && it.height > 0f }.forEach { r ->
                    // Screen coordinates, not start / end: the hole is where it is in right-to-left languages too.
                    Box(
                        Modifier
                            .align(AbsoluteAlignment.TopLeft)
                            .absoluteOffset { IntOffset(r.left.roundToInt(), r.top.roundToInt()) }
                            .size(with(density) { r.width.toDp() }, with(density) { r.height.toDp() })
                            .blockTouches()
                    )
                }
            }
        }

        // The hand: where to touch, and how. Its fingertip goes where the step says, so it never sits on the words.
        val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
        val handSize = 40.dp
        val handPx = with(density) { handSize.toPx() }
        val tip = hole?.takeIf { step.hand != TourGesture.NONE }?.let { h ->
            val fx = if (rtl) 1f - step.anchor.x else step.anchor.x
            Offset(h.left + h.width * fx, h.top + h.height * step.anchor.y)
        }
        // How far the hand hangs out under the spotlight: the card keeps clear of it.
        val handBelow = if (tip != null && hole != null) (tip.y + handPx - hole.bottom).coerceAtLeast(0f) else 0f

        // The card: on the side of the screen with more room; under the app bar when the screen is left clear; else centred.
        val gap = with(density) { 16.dp.toPx() }
        val roomAbove = hole?.top ?: 0f
        val roomBelow = if (hole == null) 0f else screen.height - hole.bottom
        val above = hole != null && roomAbove > roomBelow
        // A tall spotlight (a whole list) leaves no room beside it: the card sits at the bottom, over its end.
        val cramped = hole != null && maxOf(roomAbove, roomBelow) < with(density) { 280.dp.toPx() }
        val safe = WindowInsets.safeDrawing
        val cardModifier = when {
            hole == null && !dim -> Modifier
                .align(Alignment.TopCenter)
                .windowInsetsPadding(safe)
                .padding(top = 64.dp)
            hole == null -> Modifier
                .align(Alignment.Center)
                .windowInsetsPadding(safe)
            cramped -> Modifier
                .align(Alignment.BottomCenter)
                .windowInsetsPadding(safe)
                .padding(bottom = 12.dp)
            above -> Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = with(density) { (screen.height - hole.top + gap).coerceAtLeast(0f).toDp() })
                .windowInsetsPadding(safe.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top))
            else -> Modifier
                .align(Alignment.TopCenter)
                .padding(top = with(density) { (hole.bottom + gap + handBelow).toDp() })
                .windowInsetsPadding(safe.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
        }
        TourCard(running, total, actions, cardModifier.padding(horizontal = 16.dp).widthIn(max = 440.dp))
        // Over the card, should they ever meet: the hand is the thing to look at.
        if (tip != null) key(running.guide.id, step.id) { TourHand(step.hand, tip, handSize) }
    }
}

/** Which screen a place is on, for "Back": a guide can't take the grown-up out of the card editor on its own. */
private fun TourPlace.screenKind(): Int = when (this) {
    TourPlace.Anywhere -> -1
    TourPlace.Player -> 0
    TourPlace.SettingsHome, is TourPlace.Section -> 1
    TourPlace.Editor -> 2
}

/**
 * A pointing hand whose fingertip sits on [at] (overlay coordinates), acting out [gesture]: a press, two quick
 * presses, a long press with a ring filling, or a slide sideways. Each press sends a ripple out from the fingertip.
 * After showing it twice the hand goes faint, so it stops competing with the thing it points at.
 * It is only drawn: touches go straight through it.
 */
@Composable
private fun TourHand(gesture: TourGesture, at: Offset, size: Dp) {
    val density = LocalDensity.current
    val period = if (gesture == TourGesture.HOLD) 2200 else 1400
    val t by rememberInfiniteTransition(label = "hand").animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(period, easing = LinearEasing), RepeatMode.Restart),
        label = "t"
    )
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(period * 2L)
        shown = true
    }
    val strength by animateFloatAsState(if (shown) 0.45f else 1f, tween(700), label = "strength")
    // How far pressed (0 = up, 1 = down) and where the ripple is (0..1, or -1 for none), through one loop.
    fun press(from: Float, to: Float) = when {
        t < from || t > to -> 0f
        else -> kotlin.math.sin(((t - from) / (to - from)) * Math.PI).toFloat()
    }
    val pressed: Float
    var ripple = -1f
    var slide = 0f
    var holdRing = -1f
    when (gesture) {
        TourGesture.TAP -> {
            pressed = press(0.15f, 0.35f)
            if (t in 0.25f..0.85f) ripple = (t - 0.25f) / 0.6f
        }
        TourGesture.DOUBLE_TAP -> {
            pressed = maxOf(press(0.10f, 0.24f), press(0.30f, 0.44f))
            if (t in 0.17f..0.75f) ripple = (t - 0.17f) / 0.58f
        }
        TourGesture.HOLD -> {
            pressed = if (t in 0.1f..0.75f) 1f else press(0.0f, 0.2f)
            if (t in 0.15f..0.75f) holdRing = (t - 0.15f) / 0.6f
        }
        TourGesture.SLIDE -> {
            pressed = if (t in 0.1f..0.8f) 1f else 0f
            slide = when {
                t < 0.1f -> -1f
                t < 0.8f -> -1f + 2f * (t - 0.1f) / 0.7f
                else -> 1f
            }
        }
        TourGesture.NONE -> pressed = 0f
    }
    val ringColour = Color.White
    val travel = with(density) { 48.dp.toPx() }
    val tip = Offset(at.x + slide * travel, at.y)
    Canvas(Modifier.fillMaxSize().graphicsLayer { alpha = strength }) {
        if (ripple >= 0f) {
            drawCircle(ringColour.copy(alpha = (1f - ripple) * 0.9f), radius = 8.dp.toPx() + 26.dp.toPx() * ripple, center = tip, style = Stroke(3.dp.toPx()))
        }
        if (holdRing >= 0f) {
            val r = 30.dp.toPx()
            drawArc(
                ringColour,
                startAngle = -90f,
                sweepAngle = 360f * holdRing,
                useCenter = false,
                topLeft = Offset(tip.x - r, tip.y - r),
                size = Size(2 * r, 2 * r),
                style = Stroke(4.dp.toPx())
            )
        }
    }
    // The emoji's fingertip is at the middle of its top edge. Placed in screen coordinates (not start / end), like the rings.
    val sizePx = with(density) { size.toPx() }
    Box(Modifier.fillMaxSize()) {
        Text(
            "👆",
            fontSize = with(density) { (sizePx * 0.8f).toSp() },
            modifier = Modifier
                .align(AbsoluteAlignment.TopLeft)
                .absoluteOffset { IntOffset((tip.x - sizePx / 2).roundToInt(), (tip.y - sizePx * 0.08f).roundToInt()) }
                .size(size)
                .clearAndSetSemantics { }
                .graphicsLayer {
                    val k = 1f - 0.12f * pressed
                    scaleX = k
                    scaleY = k
                    alpha = strength
                    transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0.5f, 0f)
                    translationY = -8.dp.toPx() * (1f - pressed)
                }
        )
    }
}

/**
 * The guide's card. Top to bottom: which guide this is and how far along ("Your first card · Step 2 of 5", or the
 * part of a guide in parts), what to do in one line, why in another, a captioned picture where one helps, the
 * choices, "your turn" on a step that waits for the real thing to be used, and the buttons, in words:
 * Back, Skip this part, Skip, Next / Done.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TourCard(running: TourController.Running, total: Int?, actions: TourActions, modifier: Modifier) {
    val step = running.step
    val guide = running.guide
    val preview = running.preview
    val waits = step.advanceOn != null && !preview
    val parts = remember(guide.id) { Guides.parts(guide) }
    val prev = running.history.lastOrNull()?.let { running.steps[it] }
    // No going back into the card editor, or out of it: a guide can't put the grown-up back in the card they were in.
    val canGoBack = prev != null && (step.place == TourPlace.Editor) == (prev.place == TourPlace.Editor)
    val canSkipPart = step.part != null && step.part != parts.lastOrNull()
    val canSkip = waits && step.canSkip
    val hasNext = !waits && step.choices.isEmpty()

    val caption = when {
        step.part != null -> stringResource(R.string.tour_part_of, parts.indexOf(step.part) + 1, parts.size) + " · " + stringResource(step.part)
        total != null && total > 1 -> stringResource(guide.shortRes) + " · " + stringResource(R.string.tour_step_of, running.number.coerceAtMost(total), total)
        else -> stringResource(guide.shortRes)
    }
    val title = if (step.titleArg != 0) stringResource(step.titleRes, stringResource(step.titleArg)) else stringResource(step.titleRes)
    val body = when {
        step.bodyRes == 0 -> null
        step.bodyArg != 0 -> stringResource(step.bodyRes, stringResource(step.bodyArg))
        else -> stringResource(step.bodyRes)
    }

    // Its own tone and an orange edge: on a live step nothing is dimmed, and a card in the app's own surface colour
    // read as one more box of the screen it sits on.
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(2.dp, MaterialTheme.colorScheme.primary),
        shadowElevation = 12.dp,
        modifier = modifier
    ) {
        Column(
            Modifier
                .padding(start = 20.dp, end = 8.dp, top = 6.dp, bottom = 10.dp)
                .semantics { liveRegion = LiveRegionMode.Polite },
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    if (preview) {
                        Text("⭐ " + stringResource(R.string.tour_plus_preview), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.tertiary)
                    }
                    Text(
                        caption,
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                IconButton(onClick = actions.end) {
                    Icon(Icons.Default.Close, contentDescription = stringResource(R.string.tour_end), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Column(Modifier.fillMaxWidth().padding(end = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(title, style = if (step.compact) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                if (body != null) {
                    Text(body, style = if (step.compact) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                step.art?.let { TourArtwork(it, Modifier.padding(top = 4.dp)) }
                if (step.choices.isNotEmpty()) {
                    Column(Modifier.fillMaxWidth().padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        step.choices.forEachIndexed { i, c ->
                            when {
                                i == 0 -> Button(onClick = { actions.choose(c) }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(c.labelRes), textAlign = TextAlign.Center) }
                                c.goTo == null && c.startGuide == null -> TextButton(onClick = { actions.choose(c) }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(c.labelRes)) }
                                else -> OutlinedButton(onClick = { actions.choose(c) }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(c.labelRes), textAlign = TextAlign.Center) }
                            }
                        }
                    }
                }
                // Waiting for the real thing to be used: say so, or the card looks stuck.
                if (waits && !step.compact) {
                    Text(stringResource(R.string.tour_your_turn), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                }
            }
            // The buttons, in words. A card of choices with nowhere to go back to has none.
            if (canGoBack || canSkipPart || canSkip || hasNext) {
                val quiet = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onSurfaceVariant)
                val snug = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
                FlowRow(
                    modifier = Modifier.fillMaxWidth().padding(end = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(2.dp, Alignment.End),
                    verticalArrangement = Arrangement.Center
                ) {
                    if (canGoBack) {
                        TextButton(onClick = actions.back, colors = quiet, contentPadding = snug, modifier = Modifier.offset(x = (-10).dp)) { Text(stringResource(R.string.tour_back)) }
                    }
                    // A small card says "your turn" on the buttons' line, not one of its own.
                    if (waits && step.compact) {
                        Text(
                            stringResource(R.string.tour_your_turn),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.weight(1f).align(Alignment.CenterVertically)
                        )
                    } else Spacer(Modifier.weight(1f))
                    if (canSkipPart) {
                        TextButton(onClick = actions.skipPart, colors = quiet, contentPadding = snug) { Text(stringResource(R.string.tour_skip_part)) }
                    }
                    if (canSkip) {
                        TextButton(onClick = actions.skip, colors = quiet, contentPadding = snug) {
                            Text(stringResource(if (step.skipLabelRes != 0) step.skipLabelRes else R.string.tour_skip_step))
                        }
                    }
                    if (hasNext) {
                        when {
                            preview && running.isLast -> Button(onClick = actions.getPlus) { Text("⭐ " + stringResource(R.string.tour_get_plus)) }
                            running.isLast -> Button(onClick = actions.next) { Text(stringResource(R.string.tour_done)) }
                            else -> Button(onClick = actions.next) { Text(stringResource(R.string.tour_next)) }
                        }
                    }
                }
            }
        }
    }
}
