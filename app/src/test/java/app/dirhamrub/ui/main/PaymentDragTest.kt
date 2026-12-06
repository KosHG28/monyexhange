package app.dirhamrub.ui.main

import androidx.compose.foundation.ScrollState
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PaymentDragTest {
    @Test
    fun `the dragged card follows the pointer and crosses slots without jumping`() {
        val drag = PaymentDrag(listOf("a", "b", "c"))
        drag.place("a", Rect(0f, 0f, 100f, 58f))
        drag.place("b", Rect(0f, 64f, 100f, 122f))
        drag.place("c", Rect(0f, 128f, 100f, 186f))
        assertTrue(drag.start(Offset(50f, 142f)))
        drag.dragBy(-70f)
        assertEquals(listOf("a", "c", "b"), drag.order)
        drag.place("c", Rect(0f, 64f, 100f, 122f))
        drag.place("b", Rect(0f, 128f, 100f, 186f))
        assertEquals(64f, drag.siblingOffset("b"), 0f)
        assertEquals(-6f, drag.translationOf("c"), 0f)
        drag.dragBy(-100f)
        assertEquals(listOf("c", "a", "b"), drag.finish())
    }

    @Test
    fun `a long press without moving does not persist an order`() {
        val drag = PaymentDrag(listOf("a", "b"))
        drag.place("a", Rect(0f, 0f, 100f, 60f))
        drag.place("b", Rect(0f, 66f, 100f, 126f))
        assertTrue(drag.start(Offset(15f, 30f)))
        assertNull(drag.finish())
    }

    @Test fun `edge scroll travels the same distance at 60 and 120 Hz`() {
        val speed = 420f
        val sixty = frameScrollDistance(0L, 16_666_667L, speed)
        val oneTwenty = frameScrollDistance(0L, 8_333_333L, speed)
        assertEquals(sixty, oneTwenty * 2f, 0.001f)
        assertEquals(0f, frameScrollDistance(100L, 0L, speed), 0f)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun `auto scroll requests frames only at an edge that can scroll`() = runTest {
        val scroll = ScrollState(0)
        val edge = mutableFloatStateOf(0f)
        val clock = BroadcastFrameClock()
        val activity = mutableListOf<Boolean>()
        backgroundScope.launch(StandardTestDispatcher(testScheduler) + clock) {
            autoScrollDrag(scroll, 420f, { edge.floatValue }, onActive = { activity += it }) { }
        }
        runCurrent()
        assertFalse(clock.hasAwaiters)

        fun moveToEdge(fraction: Float) {
            Snapshot.withMutableSnapshot { edge.floatValue = fraction }
            runCurrent()
        }

        moveToEdge(-1f)
        assertFalse(clock.hasAwaiters)
        assertTrue(activity.isEmpty())

        moveToEdge(1f)
        assertTrue(clock.hasAwaiters)
        clock.sendFrame(0)
        runCurrent()
        clock.sendFrame(16_666_667)
        runCurrent()
        assertEquals(7, scroll.value)

        moveToEdge(0f)
        assertFalse(clock.hasAwaiters)

        moveToEdge(-1f)
        assertTrue(clock.hasAwaiters)
        clock.sendFrame(33_333_334)
        runCurrent()
        clock.sendFrame(50_000_001)
        runCurrent()
        assertEquals(0, scroll.value)
        assertFalse(clock.hasAwaiters)
        assertEquals(listOf(true, false, true, false), activity)
    }
}
