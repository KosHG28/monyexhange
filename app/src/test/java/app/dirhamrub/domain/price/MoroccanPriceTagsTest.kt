package app.dirhamrub.domain.price

import app.dirhamrub.domain.wallet.Currency
import java.math.BigDecimal
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MoroccanPriceTagsTest {
    private val parser = PriceParser(PriceCurrency.of("MAD"))

    @Test
    fun `a supermarket label keeps the centimes with the dirhams across OCR blocks`() {
        val blocks = tag("28", "95") + block(word("500g", 160f, 90f, 39f, 13f))
        val live = parser.parse(livePriceBlocks(blocks, Currency.MAD)).single()
        val photo = photoPrices(blocks, Currency.MAD, null).single()

        assertEquals(BigDecimal("28.95"), live.value)
        assertTrue(live.confident && live.splitPrice != null)
        assertFalse(live.isOld)
        assertEquals(live, photo.candidate)
        assertFalse(photo.needsReview)
        assertTrue(live.extent.contains(335f, 619f))
    }

    @Test
    fun `the produce board joins separate digits in both columns`() {
        val blocks = listOf(
            block(word("1", 133f, 655f, 50f, 168f)),
            block(word("0", 252f, 672f, 105f, 174f)),
            block(word("dh", 398f, 607f, 51f, 55f)),
            block(word("9", 344f, 711f, 48f, 94f)),
            block(word("5", 403f, 723f, 48f, 100f)),
        )

        assertEquals(BigDecimal("10.95"), parser.parse(blocks).single().value)
    }

    @Test
    fun `market board with wide panels and DH over the last digit reads 16 95`() {
        val blocks = listOf(
            block(word("1", 173f, 550f, 24f, 130f)),
            block(word("6", 254f, 550f, 52f, 135f)),
            block(word("dh", 355f, 476f, 33f, 48f)),
            block(word("9", 310f, 583f, 24f, 64f)),
            block(word("5", 357f, 579f, 26f, 65f)),
        )

        assertEquals(BigDecimal("16.95"), parser.parse(blocks).single().value)
    }

    @Test
    fun `a rotated tag retains zero centimes and its angle`() {
        val angle = 33f
        val rotation = Math.toRadians(angle.toDouble())
        val cos = cos(rotation).toFloat()
        val sin = sin(rotation).toFloat()
        val blocks = tag("12", "00").map { block ->
            OcrBlock(block.lines.map { line ->
                OcrLine(line.words.map { token ->
                    val dx = token.box.centerX - 335f
                    val dy = token.box.centerY - 619f
                    word(
                        token.text, 335f + dx * cos - dy * sin, 619f + dx * sin + dy * cos,
                        token.box.width * cos + token.height * abs(sin),
                        token.height, token.height * cos + token.box.width * abs(sin),
                    )
                }, angle)
            })
        }

        val result = parser.parse(blocks).single()
        assertEquals(BigDecimal("12.00"), result.value)
        assertEquals(angle, result.angle, 0f)
    }

    @Test
    fun `a steep shelf tag can recover 28 75 without an angle reported by the reader`() {
        val angle = 45f
        val rotation = Math.toRadians(angle.toDouble())
        val cos = cos(rotation).toFloat()
        val sin = sin(rotation).toFloat()
        val blocks = tag("28", "75").map { block ->
            val token = block.lines.single().words.single()
            val dx = token.box.centerX - 335f
            val dy = token.box.centerY - 619f
            block(word(token.text, 335f + dx * cos - dy * sin, 619f + dx * sin + dy * cos,
                token.box.width * cos + token.height * sin, token.height, token.height * cos + token.box.width * sin))
        }

        assertEquals(BigDecimal("28.75"), parser.parse(blocks).single().value)
    }

    @Test
    fun `a narrow vertical DH95 read is split but a horizontal DH95 stays a separate price`() {
        val whole = tag("27", "95").first()
        val stack = block(word("DH95", 335f, 634f, 29f, 50f))
        val wide = block(word("DH95", 350f, 634f, 74f, 22f))

        assertEquals(BigDecimal("27.95"), parser.parse(listOf(whole, stack)).single().value)
        assertTrue(parser.parse(listOf(whole, wide)).none { it.splitPrice != null })
    }

    @Test
    fun `a number on another row cannot become centimes and the layout is specific to MAD`() {
        val separate = tag("28", "95").dropLast(1) + block(word("95", 335f, 755f, 28f, 26f))
        val result = parser.parse(separate)
        assertTrue(result.none { it.splitPrice != null || it.value == BigDecimal("28.95") })
        assertTrue(PriceParser(PriceCurrency.of("AED")).parse(tag("28", "95")).none { it.splitPrice != null })
    }

    @Test
    fun `a slanted supermarket shelf tag keeps its two columns even without the DH word`() {
        val blocks = listOf(
            block(word("27", 268f, 551f, 100f, 76f, 89f)),
            block(word("95", 332f, 596f, 24f, 19f)),
        )
        val price = parser.parse(blocks).single()

        assertEquals(BigDecimal("27.95"), price.value)
        assertTrue(price.confident)
        assertEquals(blocks[1].lines.single().words.single().box, price.splitPrice?.cents?.box)
    }

    @Test
    fun `a joined OCR number is split by glyph size and verified with exactly two centimes`() {
        val largeOne = word("1", 133f, 655f, 50f, 168f)
        val largeZero = word("0", 252f, 672f, 105f, 174f)
        val smallFirst = word("3", 344f, 711f, 48f, 92f)
        val smallSecond = word("3", 403f, 723f, 48f, 95f)
        val symbols = listOf(largeOne, largeZero, smallFirst, smallSecond)
        val words = splitPriceDigits("1033", symbols, requireRaised = false).orEmpty()
        val price = parser.parse(listOf(OcrBlock(listOf(OcrLine(words))))).single()

        assertEquals(BigDecimal("10.33"), price.value)
        assertTrue(price.splitPrice != null)
        assertEquals("10.95", combineSplitPriceReads("10", "95"))
        assertEquals("12.00", combineSplitPriceReads("12", "00"))
        assertEquals("10.95", combineSplitPriceReads("10", ",9 5"))
        assertEquals(null, combineSplitPriceReads("10", "9"))
        assertEquals(null, combineSplitPriceReads("10", "950"))
        assertEquals(null, splitPriceDigits("11033", symbols, requireRaised = false))
    }

    @Test
    fun `a neighboring price with its own MAD label stays whole`() {
        val larger = block(word("27", 268f, 551f, 100f, 76f, 89f))
        val smaller = OcrBlock(listOf(OcrLine(listOf(
            word("95", 332f, 596f, 24f, 19f), word("MAD", 364f, 597f, 23f, 16f),
        ))))

        assertEquals(listOf(BigDecimal("95")), parser.parse(listOf(larger, smaller)).map { it.value })
    }

    @Test
    fun `a bare OCR guess cannot inherit currency from a different line in the block`() {
        val blocks = listOf(OcrBlock(listOf(
            OcrLine(listOf(word("1033", 180f, 410f, 88f, 36f))),
            OcrLine(listOf(word("27.95 MAD", 370f, 570f, 100f, 36f))),
        )))
        assertEquals(listOf(BigDecimal("27.95")), parser.parse(blocks).filter { it.confident }.map { it.value })
    }

    private fun tag(whole: String, cents: String) = listOf(
        block(word(whole, 258f, 625f, 96f, 80f)),
        block(word("DH", 335f, 619f, 29f, 20f)),
        block(word(cents, 334f, 652f, 29f, 26f)),
    )

    private fun block(word: OcrWord) = OcrBlock(listOf(OcrLine(listOf(word))))

    private fun word(text: String, x: Float, y: Float, width: Float, height: Float, boxHeight: Float = height) =
        OcrWord(text, Box(x - width / 2f, y - boxHeight / 2f, x + width / 2f, y + boxHeight / 2f), height)
}
