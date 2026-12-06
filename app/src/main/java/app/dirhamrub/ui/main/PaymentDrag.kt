package app.dirhamrub.ui.main

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import app.dirhamrub.ui.theme.Haptic
import app.dirhamrub.ui.theme.HighFrameRate
import app.dirhamrub.ui.theme.LocalReduceMotion
import app.dirhamrub.ui.theme.rememberHaptics
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlin.math.abs

internal class PaymentDrag(initial: List<String>) {
    private var initial = initial

    fun syncOrder(ids: List<String>) {
        if (ids == initial) return
        if (dragged != null) {
            if (ids.size == initial.size && ids.toSet() == initial.toSet()) return
            cancel()
        }
        initial = ids
        order = ids
    }

    private val bounds = mutableStateMapOf<String, Rect>()
    private var slots = emptyList<Float>()
    private var centerY by mutableFloatStateOf(0f)
    private var pointerY by mutableFloatStateOf(0f)
    var viewport by mutableStateOf(Rect.Zero)
    var dragged by mutableStateOf<String?>(null)
        private set
    var settling by mutableStateOf(false)
        private set
    var order by mutableStateOf(initial)
        private set

    fun place(id: String, rect: Rect) { bounds[id] = rect }

    fun start(at: Offset): Boolean {
        if (dragged != null) return false
        val id = initial.firstOrNull { bounds[it]?.contains(at) == true } ?: return false
        slots = initial.mapNotNull { bounds[it]?.center?.y }
        if (slots.size != initial.size) return false
        centerY = bounds.getValue(id).center.y
        pointerY = at.y
        dragged = id
        return true
    }

    fun dragBy(dy: Float) {
        val id = dragged ?: return
        if (settling) return
        pointerY += dy
        centerY = (centerY + dy).coerceIn(slots.first(), slots.last())
        val to = slots.indices.minBy { abs(slots[it] - centerY) }
        val from = order.indexOf(id)
        if (from != to) order = order.moved(from, to)
    }

    fun translationOf(id: String): Float =
        if (dragged == id) centerY - (bounds[id]?.center?.y ?: centerY) else 0f

    fun siblingOffset(id: String): Float {
        val origin = slots.getOrNull(initial.indexOf(id)) ?: return 0f
        return (bounds[id]?.center?.y ?: origin) - origin
    }

    suspend fun settle() {
        val id = dragged ?: return
        settling = true
        withFrameNanos { }
        val destination = bounds[id]?.center?.y ?: return
        Animatable(centerY).animateTo(destination, tween(PAYMENT_DROP_MS, easing = FastOutSlowInEasing)) {
            centerY = value
        }
    }

    fun edgeScroll(edge: Float, step: Float): Float = when {
        viewport.height <= 0f -> 0f
        pointerY < viewport.top + edge -> -step * ((viewport.top + edge - pointerY) / edge).coerceAtMost(1f)
        pointerY > viewport.bottom - edge -> step * ((pointerY - viewport.bottom + edge) / edge).coerceAtMost(1f)
        else -> 0f
    }

    fun finish(): List<String>? {
        val changed = order.takeIf { it != initial }
        settling = false
        dragged = null
        return changed
    }

    fun cancel() {
        settling = false
        dragged = null
        order = initial
    }
}

internal const val PAYMENT_DROP_MS = 180

internal fun List<String>.moved(from: Int, to: Int): List<String> = toMutableList().apply { add(to, removeAt(from)) }

internal fun frameScrollDistance(previous: Long, now: Long, pixelsPerSecond: Float): Float =
    ((now - previous) / 1_000_000_000f).coerceIn(0f, 0.032f) * pixelsPerSecond

internal suspend fun autoScrollDrag(
    scroll: ScrollableState,
    pixelsPerSecond: Float,
    edgeFraction: () -> Float,
    onActive: (Boolean) -> Unit = {},
    onScroll: (Float) -> Unit,
) {
    fun scrollFraction(): Float {
        val fraction = edgeFraction()
        return when {
            fraction < 0f && scroll.canScrollBackward -> fraction
            fraction > 0f && scroll.canScrollForward -> fraction
            else -> 0f
        }
    }

    snapshotFlow { scrollFraction() != 0f }.collectLatest { atScrollableEdge ->
        if (!atScrollableEdge) return@collectLatest
        onActive(true)
        try {
            var previous = withFrameNanos { it }
            while (scrollFraction() != 0f) {
                val now = withFrameNanos { it }
                val delta = frameScrollDistance(previous, now, pixelsPerSecond) * scrollFraction()
                previous = now
                if (delta != 0f) {
                    val consumed = scroll.dispatchRawDelta(delta)
                    if (consumed != 0f) onScroll(consumed)
                }
            }
        } finally {
            onActive(false)
        }
    }
}

/** The list owns the gesture and scrolls the common viewport while a card is held near an edge. */
@Composable
internal fun Modifier.paymentDragGesture(
    drag: PaymentDrag,
    scroll: ScrollState,
    enabled: Boolean,
    onReorder: (List<String>) -> Unit,
): Modifier {
    if (!enabled) return this
    val haptics = rememberHaptics()
    val commit by rememberUpdatedState(onReorder)
    val reduce by rememberUpdatedState(LocalReduceMotion.current)
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val edge = with(density) { 34.dp.toPx() }
    val speed = with(density) { 420.dp.toPx() }
    var autoScrolling by remember(drag, scroll) { mutableStateOf(false) }
    HighFrameRate(!reduce && autoScrolling)
    LaunchedEffect(drag, scroll, edge, speed) {
        autoScrollDrag(scroll, speed, edgeFraction = {
            if (drag.dragged == null || drag.settling) 0f else drag.edgeScroll(edge, 1f)
        }, onActive = { autoScrolling = it }, onScroll = drag::dragBy)
    }
    return this.onGloballyPositioned {
        val full = it.boundsInWindow(clipBounds = false)
        drag.viewport = it.boundsInWindow().translate(-full.topLeft)
    }.pointerInput(drag, haptics) {
        detectDragGesturesAfterLongPress(
            onDragStart = { if (drag.start(it)) haptics.play(Haptic.TICK) },
            onDrag = { change, delta ->
                if (drag.dragged != null && !drag.settling) {
                    change.consume()
                    drag.dragBy(delta.y)
                }
            },
            onDragCancel = { if (!drag.settling) drag.cancel() },
            onDragEnd = {
                if (!drag.settling && drag.dragged != null) {
                    if (reduce) drag.finish()?.let(commit)
                    else scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            drag.settle()
                        } finally {
                            drag.finish()?.let(commit)
                        }
                    }
                }
            },
        )
    }
}

internal fun Modifier.paymentDragSlot(drag: PaymentDrag, id: String): Modifier = onPlaced { coordinates ->
    val origin = coordinates.positionInParent()
    drag.place(id, Rect(origin, origin + Offset(coordinates.size.width.toFloat(), coordinates.size.height.toFloat())))
}
