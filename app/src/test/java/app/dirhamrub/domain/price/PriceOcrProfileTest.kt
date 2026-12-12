package app.dirhamrub.domain.price

import java.math.BigDecimal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PriceOcrProfileTest {
    @Test
    fun `a previously checked but missed price can be rechecked once per survey`() {
        val schedule = PriceScanSchedule(PriceOcrProfile.BALANCED)
        val ids = listOf(1L, 2L)
        schedule.surveyed(0)
        assertEquals(1L, schedule.verification(90, ids) { false })
        assertEquals(2L, schedule.verification(180, ids) { false })
        schedule.surveyed(450)
        assertEquals(2L, schedule.verification(550, ids, { true }) { it == 2L })
        assertEquals(1L, schedule.verification(650, ids, { true }) { false })
        assertNull(schedule.verification(750, ids, { true }) { false })
        assertTrue(schedule.surveyDue(900))
    }

    @Test
    fun `alternate discovery with targeted reads without starving the rest of the shelf`() {
        val schedule = PriceScanSchedule(PriceOcrProfile.FLAGSHIP)
        assertTrue(schedule.surveyDue(0))
        schedule.surveyed(0)
        val targets = listOf(1L, 2L, 3L)
        assertEquals(2L, schedule.verification(90, targets) { it == 2L })
        assertEquals(1L, schedule.verification(180, targets) { it == 2L })
        assertEquals(3L, schedule.verification(270, targets) { false })
        assertNull(schedule.verification(360, targets) { false })
        assertTrue(schedule.surveyDue(420))
        assertNull(schedule.verification(420, targets) { true })
        schedule.surveyed(440)
        assertNull(schedule.verification(530, targets) { false })
        assertEquals(2L, schedule.verification(620, targets) { it == 2L })
        assertNull(schedule.verification(710, targets) { it == 2L })
        assertEquals(4L, schedule.verification(800, targets + 4L) { false })
    }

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
