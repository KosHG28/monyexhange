package app.dirhamrub.ui.components

import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CardFlightTest {
    @Test
    fun `removing one calculator thumbnail preserves other flight origins`() {
        val registry = CardFlight()
        val first = Rect(28f, 250f, 74f, 280f)
        val second = Rect(28f, 310f, 74f, 340f)

        registry.place("first") { first }
        registry.place("second") { second }
        assertEquals(first, registry.originOf("first"))
        assertEquals(second, registry.originOf("second"))

        registry.place("second", null)
        assertNull(registry.originOf("second"))
        assertEquals(first, registry.originOf("first"))
    }

    @Test
    fun clippedThumbnailDoesNotReceiveReturnFlight() {
        val bounds = Rect(20f, 10f, 66f, 40f)
        assertNull(visibleFlightBounds(bounds, Rect(20f, 26f, 66f, 40f)))
        assertEquals(bounds, visibleFlightBounds(bounds, bounds))
    }
}
