package app.dirhamrub.domain.price

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PriceGeometryTransitionTest {
    private val first = floatArrayOf(0f, 0f, 80f, 0f, 0f, 25f)
    private val moved = floatArrayOf(24f, 8f, 104f, 8f, 24f, 33f)
    private val rebased = floatArrayOf(30f, 9f, 113f, 12f, 27f, 35f)

    private fun PriceGeometryTransition.at(nowNs: Long) = FloatArray(first.size).also { sample(nowNs, it) }

    @Test
    fun `a newly recognized price appears on the first frame`() {
        val transition = PriceGeometryTransition(first, 0)
        assertArrayEquals(first, transition.at(0), 0f)
        assertFalse(transition.isMoving(0))
    }

    @Test
    fun `a fresh OCR anchor continues from the position currently visible`() {
        val transition = PriceGeometryTransition(first, 0)
        transition.retarget(moved, 32_000_000)
        val displayed = transition.at(48_000_000)
        assertEquals(12f, displayed[0], 0.001f)

        transition.retarget(rebased, 48_000_000)
        assertArrayEquals(displayed, transition.at(48_000_000), 0f)
        assertArrayEquals(rebased, transition.at(64_000_000), 0f)
    }

    @Test
    fun `a tracking outage cannot stretch the next transition or restart a settled label`() {
        val transition = PriceGeometryTransition(first, 0)
        transition.retarget(moved, 500_000_000)
        assertTrue(transition.isMoving(539_000_000))
        assertArrayEquals(moved, transition.at(540_000_000), 0f)
        assertFalse(transition.isMoving(540_000_000))

        transition.retarget(moved, 560_000_000)
        assertFalse(transition.isMoving(560_000_000))
    }
}
