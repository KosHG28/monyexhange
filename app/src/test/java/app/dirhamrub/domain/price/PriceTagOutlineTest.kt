package app.dirhamrub.domain.price

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PriceTagOutlineTest {
    @Test
    fun `dark electronic price tag can use the same four corner tracking as a light tag`() {
        val corners = listOf(PricePoint(47, 42), PricePoint(112, 31), PricePoint(122, 76), PricePoint(51, 86))
        val image = tag(corners)
        for (i in image.bytes.indices) image.bytes[i] = image.bytes[i].toInt().inv().toByte()
        val region = Box(20f, 20f, 145f, 112f)
        val detector = PriceTagDetector()
        assertNull(detector.find(image, region))
        val outline = requireNotNull(detector.find(image, region, dark = true))
        assertEquals(corners, outline.corners)
        assertNotNull(outline.trackingPoints(image))
    }

    @Test
    fun `finds the four corners of a skewed label near the aim`() {
        val expected = listOf(PricePoint(47, 42), PricePoint(112, 31), PricePoint(122, 76), PricePoint(51, 86))
        val image = tag(expected)
        val outline = requireNotNull(PriceTagDetector().find(image, Box(20f, 20f, 145f, 112f)))

        assertEquals(expected, outline.corners)
        assertTrue(outline.contains(Box(67f, 50f, 99f, 71f)))
        assertFalse(outline.contains(Box(25f, 88f, 38f, 102f)))
        assertNotNull(outline.trackingPoints(image))
    }

    @Test
    fun `a recognized price selects its own label over the nearer shelf label`() {
        val nearer = listOf(PricePoint(56, 23), PricePoint(111, 23), PricePoint(111, 51), PricePoint(56, 51))
        val target = listOf(PricePoint(111, 67), PricePoint(152, 64), PricePoint(154, 88), PricePoint(112, 90))
        val image = tag(nearer)
        val second = tag(target)
        for (i in image.bytes.indices) {
            if (second.bytes[i] != 43.toByte()) image.bytes[i] = second.bytes[i]
        }
        val region = Box(5f, 4f, 159f, 112f)
        val detector = PriceTagDetector()

        assertEquals(nearer, detector.find(image, region)?.corners)
        assertEquals(target, detector.find(image, region, Box(117f, 74f, 149f, 85f))?.corners)
        assertNull(detector.find(image, region, Box(87f, 74f, 157f, 85f)))
    }

    @Test
    fun `the label follows its corners after a translation`() {
        val first = listOf(PricePoint(47, 42), PricePoint(112, 31), PricePoint(122, 76), PricePoint(51, 86))
        val second = first.map { PricePoint(it.x + 5, it.y - 3) }
        val previous = tag(first)
        val tracking = requireNotNull(priceTagOutline(first)?.trackingPoints(previous))
        val moved = followPrice(previous, tag(second), tracking, searchRadius = 9, tolerance = 3)

        assertEquals(4, moved.size)
        assertTrue(moved.all { it.position.x == it.origin.x + 5 && it.position.y == it.origin.y - 3 })
        assertNotNull(priceTagOutline(moved.map(PriceFeature::position)))
    }

    @Test
    fun `an unbounded shelf rail and crossed corners are rejected`() {
        val image = PriceLuma(160, 120)
        for (y in 43..60) for (x in 0 until 160) image.bytes[y * 160 + x] = 230.toByte()
        assertNull(PriceTagDetector().find(image, Box(20f, 20f, 140f, 110f)))
        assertNull(priceTagOutline(listOf(PricePoint(5, 5), PricePoint(70, 5), PricePoint(5, 45), PricePoint(70, 45))))
    }

    private fun tag(points: List<PricePoint>): PriceLuma {
        val image = PriceLuma(160, 120, ByteArray(160 * 120) { 43 })
        val outline = requireNotNull(priceTagOutline(points))
        for (y in 0 until image.height) for (x in 0 until image.width) {
            if (outline.contains(Box(x.toFloat(), y.toFloat(), x.toFloat(), y.toFloat()))) {
                image.bytes[y * image.width + x] = 216.toByte()
            }
        }
        return image
    }
}
