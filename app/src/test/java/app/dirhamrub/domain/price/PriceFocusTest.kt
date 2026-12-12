package app.dirhamrub.domain.price

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PriceFocusTest {
    @Test
    fun `reticle includes the shelf tag and excludes a price behind the result card`() {
        val focus = requireNotNull(priceFocusWindow(590f, 1280f, 190f, 420f))
        assertTrue(focus.contains(285f, 510f))
        assertTrue(focus.contains(258f, 715f))
        assertFalse(focus.contains(530f, 1230f))
        assertFalse(focus.contains(300f, 170f))
        assertNull(priceFocusWindow(0f, 0f, 0f, 0f))
    }

    @Test
    fun `a tap chooses a new search area without including the bottom controls`() {
        val focus = requireNotNull(priceFocusWindow(590f, 1280f, 190f, 420f, 125f, 720f))

        assertTrue(focus.contains(125f, 720f))
        assertFalse(focus.contains(440f, 720f))
        assertFalse(focus.contains(125f, 940f))
    }

    @Test
    fun `crop retries invert dark tags before rotating and stop after a price is found`() {
        val retry = PriceFocusRetry()
        assertNull(retry.nextPass(0))
        retry.observed(false)
        assertEquals(PriceFocusPass(), retry.nextPass(10))
        assertNull(retry.nextPass(310))
        assertEquals(PriceFocusPass(invert = true), retry.nextPass(330))
        assertEquals(PriceFocusPass(-35f), retry.nextPass(650))
        assertEquals(PriceFocusPass(35f), retry.nextPass(970))
        retry.observed(true)
        assertNull(retry.nextPass(1000))
        retry.observed(false)
        assertEquals(PriceFocusPass(), retry.nextPass(1290))
        retry.restart()
        assertEquals(PriceFocusPass(), retry.nextPass(1300))
    }
}
