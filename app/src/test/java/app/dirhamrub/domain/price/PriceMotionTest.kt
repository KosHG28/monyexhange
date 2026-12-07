package app.dirhamrub.domain.price

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PriceMotionTest {
    private val price = Box(26f, 20f, 84f, 48f)

    @Test
    fun `follows successive frames without a new OCR result`() {
        val first = tag()
        val points = priceFeatures(first, price)
        assertEquals(4, points.size)
        val second = tag(dx = 7, dy = -4, exposure = 13)
        val third = tag(dx = 12, dy = -1, exposure = -7)
        val followed = followPrice(first, second, points, searchRadius = 9, tolerance = 2)
        assertEquals(4, followed.size)
        val latest = followPrice(second, third, followed, searchRadius = 9, tolerance = 2)
        assertEquals(4, latest.size)
        for (feature in latest) {
            assertEquals(12, feature.position.x - feature.origin.x)
            assertEquals(-1, feature.position.y - feature.origin.y)
        }
    }

    @Test
    fun `features follow different offsets on opposite edges under tilt and scale`() {
        val first = tag()
        val points = priceFeatures(first, price)
        val changed = tag(dx = 4, dy = 3, scale = 1.08f, shear = 0.1f)
        val followed = followPrice(first, changed, points, searchRadius = 10, tolerance = 4)
        assertTrue("Tracked points: $followed", followed.size >= 3)
        for ((origin, position) in followed) {
            val expectedX = CENTER_X + (origin.x - CENTER_X) * 1.08f + (origin.y - CENTER_Y) * 0.1f + 4
            val expectedY = CENTER_Y + (origin.y - CENTER_Y) * 1.08f + 3
            assertTrue("$origin → $position, expected ($expectedX, $expectedY)", abs(position.x - expectedX) <= 1.5f)
            assertTrue("$origin → $position, expected ($expectedX, $expectedY)", abs(position.y - expectedY) <= 1.5f)
        }
    }

    @Test
    fun `loses the overlay when the paper is covered or leaves the frame`() {
        val first = tag()
        val points = priceFeatures(first, price)
        val blank = PriceLuma(first.width, first.height, ByteArray(first.width * first.height) { 180.toByte() })
        assertTrue(priceFeatures(blank, price).isEmpty())
        assertTrue(followPrice(first, blank, points, searchRadius = 9, tolerance = 2).isEmpty())
        assertTrue(followPrice(first, tag(dx = 110), points, searchRadius = 9, tolerance = 2).isEmpty())
    }

    @Test
    fun `pose filters one pixel jitter but follows a deliberate move`() {
        val original = priceFeatures(tag(), price)
        val start = PricePose(CENTER_X.toFloat(), CENTER_Y.toFloat())
        val jitter = original.map { it.copy(position = it.position.copy(x = it.position.x + 1)) }
        val steady = fitPricePose(jitter, start.x, start.y, start)
        assertEquals(start.x + 0.28f, steady.x, 0.01f)
        assertEquals(start.y, steady.y, 0.01f)

        val shifted = original.map { it.copy(position = it.position.copy(x = it.position.x + 7, y = it.position.y - 5)) }
        val moved = fitPricePose(shifted, start.x, start.y, steady)
        assertEquals(start.x + 7f, moved.x, 0.01f)
        assertEquals(start.y - 5f, moved.y, 0.01f)
    }

    @Test
    fun `two remaining points do not change the angle or the size of the price`() {
        val start = PricePose(40f, 20f, a = 1.1f, b = 0.1f)
        val points = listOf(
            PriceFeature(PricePoint(20, 20), PricePoint(15, 21)),
            PriceFeature(PricePoint(60, 20), PricePoint(65, 27)),
        )
        val next = fitPricePose(points, start.x, start.y, start)
        assertEquals(start.a, next.a, 0f)
        assertEquals(start.b, next.b, 0f)
        assertEquals(24f, next.y, 0.01f)
    }

    private fun tag(dx: Int = 0, dy: Int = 0, exposure: Int = 0, scale: Float = 1f, shear: Float = 0f): PriceLuma {
        val image = PriceLuma(120, 74)
        for (y in 0 until image.height) for (x in 0 until image.width) {
            val ry = (y - CENTER_Y - dy) / scale
            val rx = (x - CENTER_X - dx - shear * ry) / scale
            val u = rx + CENTER_X
            val v = ry + CENTER_Y
            var nearest = Float.POSITIVE_INFINITY
            for ((digit, segments) in DIGITS.withIndex()) {
                val localX = u - 28f - digit * 15f
                val localY = v - 21f
                for ((i, segment) in SEGMENTS.withIndex()) {
                    if (i !in segments) continue
                    val (x0, y0, x1, y1) = segment
                    nearest = minOf(nearest, hypot(localX - localX.coerceIn(x0, x1), localY - localY.coerceIn(y0, y1)))
                }
            }
            val ink = (2.35f - nearest).coerceIn(0f, 1f)
            image.bytes[y * image.width + x] = (208f - ink * 159f + exposure).roundToInt().toByte()
        }
        return image
    }

    private companion object {
        const val CENTER_X = 55
        const val CENTER_Y = 34
        val DIGITS = listOf(setOf(0, 2, 3, 4, 6), setOf(0, 1, 3, 5, 6), setOf(0, 1, 2, 4, 5, 6), setOf(0, 1, 2, 3, 5, 6))
        val SEGMENTS = listOf(
            floatArrayOf(2f, 0f, 9f, 0f), floatArrayOf(0f, 2f, 0f, 11f), floatArrayOf(11f, 2f, 11f, 11f),
            floatArrayOf(2f, 13f, 9f, 13f), floatArrayOf(0f, 15f, 0f, 24f),
            floatArrayOf(11f, 15f, 11f, 24f), floatArrayOf(2f, 26f, 9f, 26f),
        )
    }
}
