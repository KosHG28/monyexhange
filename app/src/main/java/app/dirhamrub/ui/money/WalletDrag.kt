package app.dirhamrub.ui.money

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import app.dirhamrub.ui.main.PAYMENT_DROP_MS
import app.dirhamrub.ui.main.autoScrollDrag
import app.dirhamrub.ui.main.moved
import app.dirhamrub.ui.theme.Haptic
import app.dirhamrub.ui.theme.HighFrameRate
import app.dirhamrub.ui.theme.LocalReduceMotion
import app.dirhamrub.ui.theme.rememberHaptics
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlin.math.abs

internal val WalletCardGap = 10.dp

internal class WalletDrag(initial: List<String>) {
    private var initial = initial

    fun syncOrder(ids: List<String>) {
        if (ids == initial) return
        if (held != null) {
            if (ids.size == initial.size && ids.toSet() == initial.toSet()) return
            cancel()
        }
        initial = ids
        order = ids
    }

    var order by mutableStateOf(initial)
        private set
    var held by mutableStateOf<String?>(null)
        private set
    var settling by mutableStateOf(false)
        private set
    private var center by mutableFloatStateOf(0f)
    private var height = 0
    private var rowGap = 0
    private var pointer by mutableFloatStateOf(0f)

    val overlayY: Float get() = center - height / 2f

    fun start(y: Float, scroll: LazyListState, gap: Int): Boolean {
        if (held != null) return false
        val contentY = y + scroll.layoutInfo.viewportStartOffset
        val item = scroll.layoutInfo.visibleItemsInfo.firstOrNull {
            it.key in order && contentY >= it.offset && contentY < it.offset + it.size - gap
        } ?: return false
        rowGap = gap
        height = item.size - rowGap
        center = item.offset + height / 2f
        pointer = contentY
        held = item.key as String
        return true
    }

    fun move(dy: Float, scroll: LazyListState) {
        pointer += dy
        val view = scroll.layoutInfo
        center = (center + dy).coerceIn(view.viewportStartOffset.toFloat(), view.viewportEndOffset.toFloat())
        reorder(scroll)
    }

    fun reorder(scroll: LazyListState) {
        val id = held ?: return
        val from = order.indexOf(id)
        val layout = scroll.layoutInfo
        val target = layout.visibleItemsInfo.filter { it.key != id && it.key in order }
            .minByOrNull { abs(center - (it.offset + (it.size - rowGap) / 2f)) } ?: return
        val to = order.indexOf(target.key)
        val targetCenter = target.offset + (target.size - rowGap) / 2f
        if (to < from && center > targetCenter || to > from && center < targetCenter) return
        val first = scroll.firstVisibleItemIndex
        if (layout.visibleItemsInfo.any { it.index == first && (it.key == id || it.key == target.key) }) {
            scroll.requestScrollToItem(first, scroll.firstVisibleItemScrollOffset)
        }
        order = order.moved(from, to)
    }

    fun scrollDelta(scroll: LazyListState, edge: Float, step: Float): Float {
        val layout = scroll.layoutInfo
        val start = layout.viewportStartOffset + edge
        val end = layout.viewportEndOffset - edge
        return when {
            pointer < start -> -step * ((start - pointer) / edge).coerceAtMost(1f)
            pointer > end -> step * ((pointer - end) / edge).coerceAtMost(1f)
            else -> 0f
        }
    }

    suspend fun settle(scroll: LazyListState) {
        val id = held ?: return
        settling = true
        withFrameNanos { }
        val slot = scroll.layoutInfo.visibleItemsInfo.firstOrNull { it.key == id } ?: return
        Animatable(center).animateTo(slot.offset + height / 2f, tween(PAYMENT_DROP_MS, easing = FastOutSlowInEasing)) {
            center = value
        }
    }

    fun finish(): List<String>? {
        settling = false
        held = null
        return order.takeIf { it != initial }
    }

    fun cancel() {
        settling = false
        held = null
        order = initial
    }
}

@Composable
internal fun Modifier.walletDragGesture(drag: WalletDrag, scroll: LazyListState, enabled: Boolean, commit: (List<String>) -> Unit): Modifier {
    if (!enabled) return this
    val onCommit by rememberUpdatedState(commit)
    val reduce by rememberUpdatedState(LocalReduceMotion.current)
    val scope = rememberCoroutineScope()
    val haptics = rememberHaptics()
    val density = LocalDensity.current
    val edge = with(density) { 34.dp.toPx() }
    val speed = with(density) { 420.dp.toPx() }
    val gap = with(density) { WalletCardGap.roundToPx() }
    var autoScrolling by remember(drag, scroll) { mutableStateOf(false) }
    HighFrameRate(!reduce && autoScrolling)
    LaunchedEffect(drag, scroll, edge, speed) {
        autoScrollDrag(scroll, speed, edgeFraction = {
            if (drag.held == null || drag.settling) 0f else drag.scrollDelta(scroll, edge, 1f)
        }, onActive = { autoScrolling = it }) { drag.reorder(scroll) }
    }
    return pointerInput(drag, scroll, haptics, gap) {
        detectDragGesturesAfterLongPress(
            onDragStart = { if (drag.start(it.y, scroll, gap)) haptics.play(Haptic.TICK) },
            onDrag = { change, delta ->
                if (drag.held != null && !drag.settling) {
                    change.consume()
                    drag.move(delta.y, scroll)
                }
            },
            onDragCancel = { if (!drag.settling) drag.cancel() },
            onDragEnd = {
                if (!drag.settling && drag.held != null) {
                    if (reduce) drag.finish()?.let(onCommit)
                    else scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            drag.settle(scroll)
                        } finally {
                            drag.finish()?.let(onCommit)
                        }
                    }
                }
            },
        )
    }
}
