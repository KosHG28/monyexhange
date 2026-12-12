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
    fun `embedded text starts at the latest print even when the previous transition is running`() {
        val transition = PriceGeometryTransition(first, 0)
        transition.retarget(moved, 32_000_000, tracked = true, embedded = true)
        assertArrayEquals(moved, transition.at(32_000_000), 0f)
        val next = moved.mapIndexed { i, value -> value + if (i % 2 == 0) 24f else 8f }.toFloatArray()
        assertFalse(transition.targets(next))
        transition.retarget(next, 64_000_000, tracked = true, embedded = true)
        assertTrue(transition.targets(next))
        assertArrayEquals(next, transition.at(64_000_000), 0f)
        assertTrue(transition.at(72_000_000)[0] > next[0])
        transition.retarget(rebased, 73_000_000, tracked = false, embedded = true)
        assertArrayEquals(rebased, transition.at(73_000_000), 0f)
        assertFalse(transition.isMoving(73_000_000))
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

    @Test
    fun `steady optical motion gets a bounded lead that settles onto the last measured price`() {
        val transition = PriceGeometryTransition(first, 0)
        val twiceMoved = moved.mapIndexed { index, value -> value + if (index % 2 == 0) 24f else 8f }.toFloatArray()
        transition.retarget(moved, 32_000_000, tracked = true)
        transition.retarget(twiceMoved, 64_000_000, tracked = true)

        assertEquals(24f, transition.at(64_000_000)[0], 0.001f)
        val ahead = transition.at(96_000_000)[0] - twiceMoved[0]
        assertTrue(ahead > 0f && ahead <= 5f)
        assertArrayEquals(twiceMoved, transition.at(116_000_000), 0f)
        assertFalse(transition.isMoving(116_000_000))
    }

    @Test
    fun `OCR geometry and reversed motion do not predict past the measured pose`() {
        val transition = PriceGeometryTransition(first, 0)
        transition.retarget(moved, 32_000_000, tracked = true)
        transition.retarget(first, 64_000_000, tracked = true)
        assertArrayEquals(first, transition.at(96_000_000), 0f)

        transition.retarget(moved, 96_000_000, tracked = true)
        val twiceMoved = moved.mapIndexed { index, value -> value + if (index % 2 == 0) 24f else 8f }.toFloatArray()
        transition.retarget(twiceMoved, 128_000_000)
        assertArrayEquals(twiceMoved, transition.at(160_000_000), 0f)
    }

    @Test
    fun `a distant OCR re-lock skips drawing between the old and new print`() {
        val transition = PriceGeometryTransition(first, 0)
        val movedDown = floatArrayOf(0f, 68f, 80f, 68f, 0f, 93f)

        transition.retarget(movedDown, 70_000_000)

        assertArrayEquals(movedDown, transition.at(70_000_000), 0f)
        assertFalse(transition.isMoving(70_000_000))
    }
}
