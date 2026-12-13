package app.dirhamrub.domain.price

import java.nio.ByteBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class PriceLumaSamplerTest {
    @Test
    fun `four samples include thin strokes and respect camera offsets and row padding`() {
        val sampler = PriceLumaSampler()
        val source = ByteBuffer.allocateDirect(3 + 4 * 19)
        source.position(3)
        for (y in 0..3) for (x in 0..7) {
            source.put(3 + y * 19 + x * 2, (if (x == 2) 12 else 220).toByte())
        }
        val image = PriceLuma(2, 1)
        sampler.sample(source.asReadOnlyBuffer(), 19, 2, 4, image)
        assertEquals(116, image[0, 0])
        assertEquals(220, image[1, 0])
        assertEquals(1f, sampler.centerOffset(4), 0f)
        assertEquals(3, source.position())
    }

    @Test
    fun `different input resolutions reuse the sampler without changing the source buffer`() {
        val sampler = PriceLumaSampler()
        val source = ByteBuffer.wrap(byteArrayOf(99, 0, 4, 99, 8, 12))
        source.position(1)
        val small = PriceLuma(1, 1)
        sampler.sample(source, 3, 1, 2, small)
        assertEquals(6, small[0, 0])
        assertEquals(0.5f, sampler.centerOffset(2), 0f)
        val original = PriceLuma(2, 2)
        sampler.sample(source, 3, 1, 1, original)
        assertArrayEquals(byteArrayOf(0, 4, 8, 12), original.bytes)
        assertEquals(0f, sampler.centerOffset(1), 0f)
        assertEquals(1, source.position())
    }
}
