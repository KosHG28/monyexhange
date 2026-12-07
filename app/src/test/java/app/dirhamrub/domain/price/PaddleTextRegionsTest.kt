package app.dirhamrub.domain.price

import java.math.BigDecimal
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PaddleTextRegionsTest {
    @Test
    fun `a heatmap keeps both columns of the MAD price and rejects ghosts and padding`() {
        val width = 128
        val height = 96
        val pixels = FloatArray(width * height)
        fun paint(left: Int, top: Int, right: Int, bottom: Int, probability: Float) {
            for (y in top until bottom) for (x in left until right) pixels[y * width + x] = probability
        }
        paint(20, 33, 54, 60, 0.9f)
        paint(60, 48, 74, 59, 0.82f)
        paint(62, 33, 73, 42, 0.74f)
        paint(9, 9, 25, 16, 0.40f)
        paint(111, 35, 122, 74, 0.9f)

        val regions = PaddleTextRegions().find(pixels, width, height, 105, height)
        assertEquals(3, regions.size)
        assertTrue(regions.all { it.x in 20f..74f && it.score >= 0.5f })
    }

    @Test
    fun `separate Paddle detections form a Moroccan split price`() {
        val blocks = paddlePriceBlocks(listOf(
            word("28", 210f, 585f, 306f, 665f),
            word("DH", 320f, 609f, 349f, 629f),
            word("95", 320f, 639f, 349f, 665f),
        ))
        val result = PriceParser(PriceCurrency.of("MAD")).parse(blocks).single()
        assertEquals(BigDecimal("28.95"), result.value)
        assertTrue(result.confident && result.splitPrice != null)
    }

    @Test
    fun `the detector can return yen and digits in separate neighboring regions`() {
        val blocks = paddlePriceBlocks(listOf(word("¥", 30f, 33f, 48f, 60f), word("218", 52f, 28f, 109f, 62f)))
        val result = PriceParser(PriceCurrency.of("JPY")).parse(blocks).single()
        assertEquals(BigDecimal("218"), result.value)
        assertTrue(result.confident)
    }

    @Test
    fun `sensor rotations give the detector an upright image`() {
        val image = PriceLuma(3, 2, byteArrayOf(1, 2, 3, 4, 5, 6))
        val rotated = image.upright(90)
        assertEquals(2, rotated.width)
        assertEquals(3, rotated.height)
        assertArrayEquals(byteArrayOf(4, 1, 5, 2, 6, 3), rotated.bytes)
        assertArrayEquals(image.bytes, rotated.upright(270).bytes)
        assertArrayEquals(byteArrayOf(6, 5, 4, 3, 2, 1), image.upright(180).bytes)
    }

    private fun word(text: String, left: Float, top: Float, right: Float, bottom: Float) =
        OcrLine(listOf(OcrWord(text, Box(left, top, right, bottom))))
}
