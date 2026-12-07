package app.dirhamrub.domain.price

import org.junit.Assert.assertEquals
import org.junit.Test

class PriceReadingConsensusTest {
    private val price = PriceCandidate("8.90".toBigDecimal(), Box(0f, 0f, 64f, 24f), 1f, true, false)
    private val correction = "6.90".toBigDecimal()

    @Test
    fun `two fresh independent reads correct the amount and keep the original geometry`() {
        val consensus = PriceReadingConsensus()
        consensus.record(price, correction, 100)
        assertEquals(price, consensus.apply(price, 101))
        consensus.record(price, correction, 100)
        assertEquals(price, consensus.apply(price, 101))

        consensus.record(price, correction, 350)

        assertEquals(price.copy(value = correction, score = 1.25f), consensus.apply(price, 351))
    }

    @Test
    fun `disagreement between secondary reads keeps the primary amount`() {
        val consensus = PriceReadingConsensus()
        consensus.record(price, correction, 100)
        consensus.record(price, "5.90".toBigDecimal(), 350)
        assertEquals(price, consensus.apply(price, 351))
    }

    @Test
    fun `a correction does not carry over to another tag or an expired read`() {
        val consensus = PriceReadingConsensus()
        consensus.record(price, correction, 100)
        consensus.record(price, correction, 350)
        val otherTag = price.copy(box = Box(80f, 0f, 144f, 24f))
        val differentAmount = price.copy(value = "9.90".toBigDecimal())
        val uncertain = price.copy(confident = false)

        assertEquals(otherTag, consensus.apply(otherTag, 400))
        assertEquals(differentAmount, consensus.apply(differentAmount, 400))
        assertEquals(uncertain, consensus.apply(uncertain, 400))
        assertEquals(price, consensus.apply(price, 2_000))
    }

    @Test
    fun `a split price can be corrected by two reads of its separate parts`() {
        val split = price.copy(splitPrice = SplitPrice(PriceCrop(Box(0f, 0f, 40f, 24f), 24f),
            PriceCrop(Box(42f, 12f, 64f, 24f), 12f)))
        val consensus = PriceReadingConsensus()
        consensus.record(split, correction, 100)
        consensus.record(split.copy(value = "8.99".toBigDecimal()), correction, 350)

        assertEquals(correction, consensus.apply(split, 360).value)
        assertEquals(price, consensus.apply(price, 360))
    }
}
