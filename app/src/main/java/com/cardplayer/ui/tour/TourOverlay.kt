package com.cardplayer.ui.tour

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.LinearEasing
import androidx.compose.foundation.background
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.FilledIconButton
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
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
import com.cardplayer.billing.Plus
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
 */
@Composable
fun TourOverlay(running: TourController.Running, registry: TourRegistry, actions: TourActions) {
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
                    Box(
                        Modifier
                            .offset { IntOffset(r.left.roundToInt(), r.top.roundToInt()) }
                            .size(with(density) { r.width.toDp() }, with(density) { r.height.toDp() })
                            .blockTouches()
                    )
                }
            }
        }

        // The card: on the side of the screen with more room, at the top when the screen is left clear, else centred.
        val gap = with(density) { 16.dp.toPx() }
        val roomAbove = hole?.top ?: 0f
        val roomBelow = if (hole == null) 0f else screen.height - hole.bottom
        val above = hole != null && roomAbove > roomBelow
        // A tall spotlight (a whole section) leaves no room beside it: the card sits at the bottom, over it.
        val cramped = hole != null && maxOf(roomAbove, roomBelow) < with(density) { 260.dp.toPx() }
        val safe = WindowInsets.safeDrawing
        val cardModifier = when {
            hole == null && !dim -> Modifier
                .align(Alignment.TopCenter)
                .windowInsetsPadding(safe)
                .padding(top = 12.dp)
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
                .padding(top = with(density) { (hole.bottom + gap).toDp() })
                .windowInsetsPadding(safe.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
        }
        // The hand: where to touch, and how.
        if (hole != null && step.hand != TourGesture.NONE) {
            TourHand(step.hand, Offset(hole.center.x, hole.center.y), Modifier)
        }
        TourCard(running, actions, cardModifier.padding(horizontal = 20.dp).widthIn(max = 440.dp))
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
 * It is only drawn: touches go straight through it.
 */
@Composable
private fun TourHand(gesture: TourGesture, at: Offset, modifier: Modifier) {
    val density = LocalDensity.current
    val t by rememberInfiniteTransition(label = "hand").animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(if (gesture == TourGesture.HOLD) 2200 else 1400, easing = LinearEasing), RepeatMode.Restart),
        label = "t"
    )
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
    Canvas(modifier.fillMaxSize()) {
        if (ripple >= 0f) {
            drawCircle(ringColour.copy(alpha = (1f - ripple) * 0.9f), radius = 8.dp.toPx() + 28.dp.toPx() * ripple, center = tip, style = Stroke(3.dp.toPx()))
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
        if (gesture == TourGesture.SLIDE) {
            drawLine(ringColour.copy(alpha = 0.5f), Offset(at.x - travel, at.y), Offset(at.x + travel, at.y), strokeWidth = 3.dp.toPx())
        }
    }
    // The emoji's fingertip is at the middle of its top edge.
    val size = 44.dp
    val sizePx = with(density) { size.toPx() }
    Text(
        "👆",
        fontSize = with(density) { (sizePx * 0.8f).toSp() },
        modifier = Modifier
            .offset { IntOffset((tip.x - sizePx / 2).roundToInt(), (tip.y - sizePx * 0.08f).roundToInt()) }
            .size(size)
            .graphicsLayer {
                val k = 1f - 0.12f * pressed
                scaleX = k
                scaleY = k
                transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0.5f, 0f)
                translationY = -10.dp.toPx() * (1f - pressed)
            }
    )
}

/**
 * The guide's card: a short title when one is needed, a moving picture, the choices, and the controls as icons:
 * ‹ back a step, dots for how far along, » skip this part, › next (on a "your turn" step: skip it), ✕ stop.
 * A step that is only "touch here" has no words at all: the card shrinks to its controls.
 */
@Composable
private fun TourCard(running: TourController.Running, actions: TourActions, modifier: Modifier) {
    val step = running.step
    val preview = running.preview
    val waits = step.advanceOn != null && !preview
    val parts = running.parts
    val prev = running.history.lastOrNull()?.let { running.steps[it] }
    val canGoBack = prev != null && !(step.place == TourPlace.Editor && prev.place.screenKind() != 2)
    val canSkipPart = step.part != null && step.part != parts.lastOrNull()
    val wordless = step.titleRes == 0 && step.bodyRes == 0 && step.art == null && step.choices.isEmpty()
    Surface(
        shape = RoundedCornerShape(if (wordless) 32.dp else 24.dp),
        color = MaterialTheme.colorScheme.surface,
        shadowElevation = 12.dp,
        modifier = modifier
    ) {
        Column(
            Modifier
                .padding(horizontal = 8.dp, vertical = if (wordless) 2.dp else 8.dp)
                .semantics { liveRegion = LiveRegionMode.Polite },
            verticalArrangement = Arrangement.spacedBy(6.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            if (!wordless) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).padding(start = 12.dp, top = 4.dp)) {
                        if (preview) {
                            Text("⭐ " + stringResource(R.string.tour_plus_preview), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                        }
                        if (step.titleRes != 0) {
                            Text(stringResource(step.titleRes), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                        }
                    }
                    CloseButton(actions)
                }
                step.art?.let { TourArtwork(it, Modifier.padding(horizontal = 12.dp)) }
                if (step.bodyRes != 0) {
                    Text(
                        stringResource(step.bodyRes, Plus.FREE_CARD_LIMIT),
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp)
                    )
                }
                if (step.choices.isNotEmpty()) {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        step.choices.forEachIndexed { i, c ->
                            when {
                                i == 0 -> Button(onClick = { actions.choose(c) }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(c.labelRes)) }
                                c.goTo == null && c.startGuide == null -> TextButton(onClick = { actions.choose(c) }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(c.labelRes)) }
                                else -> OutlinedButton(onClick = { actions.choose(c) }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(c.labelRes)) }
                            }
                        }
                    }
                }
            }
            // The controls. A step of choices only needs ‹ (and ✕, above).
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(48.dp)) {
                    if (canGoBack) {
                        IconButton(onClick = actions.back) {
                            Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, contentDescription = stringResource(R.string.tour_back))
                        }
                    }
                }
                ProgressDots(running, Modifier.weight(1f))
                if (canSkipPart) {
                    val skipPart = stringResource(R.string.tour_skip_part)
                    IconButton(onClick = actions.skipPart) {
                        Text("»", style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.clearAndSetSemantics { contentDescription = skipPart })
                    }
                }
                when {
                    step.choices.isNotEmpty() -> Spacer(Modifier.size(48.dp))
                    preview && running.isLast -> Button(onClick = actions.getPlus) { Text("⭐ " + stringResource(R.string.tour_get_plus)) }
                    running.isLast && !waits -> FilledIconButton(onClick = actions.next) {
                        Icon(Icons.Default.Check, contentDescription = stringResource(R.string.tour_done))
                    }
                    // Waiting for the real thing to be used: the arrow is quieter, and skips.
                    waits -> IconButton(onClick = actions.next) {
                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = stringResource(R.string.tour_skip_step), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    else -> FilledIconButton(onClick = actions.next) {
                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = stringResource(R.string.tour_next))
                    }
                }
                if (wordless) CloseButton(actions)
            }
        }
    }
}

@Composable
private fun CloseButton(actions: TourActions) {
    IconButton(onClick = actions.end) {
        Icon(Icons.Default.Close, contentDescription = stringResource(R.string.tour_end), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** How far along: one dot per step (per part, for a guide in parts), the current one long and coloured. */
@Composable
private fun ProgressDots(running: TourController.Running, modifier: Modifier) {
    val parts = running.parts
    val (count, current) = when {
        parts.isNotEmpty() -> parts.size to parts.indexOf(running.step.part).coerceAtLeast(0)
        // A guide that branches has no single length: no dots.
        running.steps.any { it.choices.isNotEmpty() || it.goTo != null } -> 0 to 0
        else -> running.steps.size to running.index
    }
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically) {
        if (count > 1) repeat(count) { i ->
            Box(
                Modifier
                    .size(width = if (i == current) 16.dp else 6.dp, height = 6.dp)
                    .background(
                        if (i == current) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                        RoundedCornerShape(50)
                    )
            )
        }
    }
}
