package app.dirhamrub.domain.price

import java.math.BigDecimal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PriceOcrProfileTest {
    @Test
    fun `media class or flagship memory and cores opt into the secondary recognizer`() {
        assertEquals(PriceOcrProfile.FLAGSHIP, priceOcrProfile(false, 8_000_000_000, 8, 0))
        assertEquals(PriceOcrProfile.FLAGSHIP, priceOcrProfile(false, 7_000_000_000, 6, 33))
        assertEquals(PriceOcrProfile.BALANCED, priceOcrProfile(false, 6_000_000_000, 8, 0))
        assertEquals(PriceOcrProfile.LIGHT, priceOcrProfile(false, 4_000_000_000, 8, 0))
        assertEquals(PriceOcrProfile.LIGHT, priceOcrProfile(true, 12_000_000_000, 8, 35))
    }

    @Test
    fun `lighter devices start fewer OCR requests while retaining full frame discovery`() {
        assertTrue(PriceOcrProfile.LIGHT.minIntervalMs > PriceOcrProfile.BALANCED.minIntervalMs)
        assertTrue(PriceOcrProfile.LIGHT.fullScanIntervalMs > 0)
        assertEquals(0L, PriceOcrProfile.FLAGSHIP.fullScanIntervalMs)
    }

    @Test
    fun `a tracked price leaves camera frames free for motion even after a native read succeeded`() {
        assertFalse(useNativePriceRead(hasMotion = true, prefersNative = true, missedReads = 3, canProbe = true))
        assertTrue(useNativePriceRead(hasMotion = false, prefersNative = true, missedReads = 0, canProbe = false))
        assertTrue(useNativePriceRead(hasMotion = false, prefersNative = false, missedReads = 2, canProbe = true))
        assertFalse(useNativePriceRead(hasMotion = false, prefersNative = false, missedReads = 2, canProbe = false))
        assertEquals(90L, PriceOcrProfile.FLAGSHIP.readIntervalMs(hasMotion = true))
        assertEquals(420L, PriceOcrProfile.FLAGSHIP.scanIntervalMs(hasMotion = true))
        assertEquals(125L, PriceOcrProfile.LIGHT.readIntervalMs(hasMotion = true))
    }

    @Test
    fun `a visible price uses detached ML Kit through an intermittent loss of optical motion`() {
        assertFalse(useNativePriceRead(hasMotion = false, prefersNative = true, missedReads = 1, canProbe = true, confirmedFocus = true))
        assertFalse(useNativePriceRead(hasMotion = false, prefersNative = true, missedReads = 2, canProbe = false, confirmedFocus = true))
        assertTrue(useNativePriceRead(hasMotion = false, prefersNative = true, missedReads = 2, canProbe = true, confirmedFocus = true))
    }

    @Test
    fun `second engine must read a complete amount in the active currency format`() {
        val parser = PriceParser(PriceCurrency.AED)
        assertEquals(BigDecimal("29.90"), parser.readCroppedAmount("29,90"))
        assertEquals(BigDecimal("2750.50"), parser.readCroppedAmount("2 750,50"))
        assertEquals(BigDecimal("25.00"), parser.readCroppedAmount("٢٥٫٠٠"))
        assertNull(parser.readCroppedAmount("25 AED"))
        assertNull(parser.readCroppedAmount("25.00 50.00"))
    }
}
