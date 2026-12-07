package app.dirhamrub.domain.price

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MoroccanFocusTest {
    @Test
    fun `reticle includes the shelf tag and excludes a price behind the result card`() {
        val focus = requireNotNull(moroccanFocusWindow(590f, 1280f, 190f, 420f))
        assertTrue(focus.contains(285f, 510f))
        assertTrue(focus.contains(258f, 715f))
        assertFalse(focus.contains(530f, 1230f))
        assertFalse(focus.contains(300f, 170f))
        assertNull(moroccanFocusWindow(0f, 0f, 0f, 0f))
    }

    @Test
    fun `a tap chooses a new search area without including the bottom controls`() {
        val focus = requireNotNull(moroccanFocusWindow(590f, 1280f, 190f, 420f, 125f, 720f))

        assertTrue(focus.contains(125f, 720f))
        assertFalse(focus.contains(440f, 720f))
        assertFalse(focus.contains(125f, 940f))
    }

    @Test
    fun `crop retries are limited alternate angles and stop when a price is found`() {
        val retry = MoroccanFocusRetry()
        assertNull(retry.nextAngle(0))
        retry.observed(false)
        assertEquals(0f, retry.nextAngle(10))
        assertNull(retry.nextAngle(310))
        assertEquals(-35f, retry.nextAngle(330))
        assertEquals(35f, retry.nextAngle(650))
        retry.observed(true)
        assertNull(retry.nextAngle(1000))
        retry.observed(false)
        assertEquals(0f, retry.nextAngle(1001))
        retry.restart()
        assertEquals(0f, retry.nextAngle(1020))
    }
}
