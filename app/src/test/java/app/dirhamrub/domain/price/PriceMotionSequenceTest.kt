package app.dirhamrub.domain.price

import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The price is small in the tracking buffer. The serial number and the stripes move with it. */
class PriceMotionSequenceTest {
    private val width = 216
    private val height = 180
    private val cx = width * 0.5f
    private val cy = height * 0.5f
    private val bounds = Box(cx - 36, cy - 7, cx + 36, cy + 7)
    private val digits = bounds.copy(right = cx + 9)

    private val glyphs = listOf( // 199.00 DHS
        "010 110 010 010 111", "111 101 111 001 111", "111 101 111 001 111",
        "000 000 000 000 010", "111 101 101 101 111", "111 101 101 101 111",
        "110 101 101 101 110", "101 101 111 101 101", "111 100 111 001 111",
    ).map { it.replace(" ", "") }

    private fun sample(u: Float, v: Float): Int {
        if (v in -5f..<5f && u in -36f..<36f) {
            val x = ((u + 36f) * 0.5f).toInt().coerceAtMost(35)
            val y = ((v + 5f) * 0.5f).toInt().coerceAtMost(4)
            if (x % 4 < 3 && glyphs[x / 4][y * 3 + x % 4] == '1') return 42
        }
        if (v in 9f..13f && u in -35f..3f && u.toInt() % 3 == 0) return 94
        if (v in -48f..-30f && u in -42f..42f && u.toInt() % 3 != 0) return 50
        return 202
    }

    private fun frame(pose: PricePose, exposure: Int = 0): PriceLuma {
        val frame = PriceLuma(width, height)
        val det = pose.a * pose.a + pose.b * pose.b
        for (y in 0 until height) for (x in 0 until width) {
            val u = ((x - pose.x) * pose.a + (y - pose.y) * pose.b) / det
            val v = ((y - pose.y) * pose.a - (x - pose.x) * pose.b) / det
            val value = sample(u, v) * 2 + sample(u - 0.45f, v - 0.45f) + sample(u + 0.45f, v + 0.45f)
            frame.bytes[y * width + x] = (value / 4 + exposure).toByte()
        }
        return frame
    }

    @Test
    fun `location rotation and scale follow the row through four seconds without OCR`() {
        var previous = frame(PricePose(cx, cy))
        val motion = PriceMotion(0, previous, bounds, digits)
        for (i in 1..120) {
            val angle = 0.35f * sin(i * 0.14f)
            val scale = 1f + 0.22f * sin(i * 0.07f)
            val target = PricePose(cx + 39 * sin(i * 0.13f), cy + 50 * sin(i * 0.2f),
                cos(angle) * scale, sin(angle) * scale)
            val current = frame(target, (sin(i * 0.23f) * 18).roundToInt())
            val timestamp = i * 33_333_333L
            val success = motion.advance(previous, current, timestamp)
            val p = motion.pose
            val error = hypot(target.x - p.x, target.y - p.y) + 36 * hypot(target.a - p.a, target.b - p.b)
            assertTrue("Frame $i expected $target got $p (error $error)", success && error < 2.5f)
            assertTrue("No fresh confirmation at $i", timestamp - motion.lastMatchAt < 1_000_000_000L)
            previous = current
        }
    }

    @Test
    fun `a sudden approach changes scale as well as position in the very next frame`() {
        var previous = frame(PricePose(cx, cy))
        val motion = PriceMotion(0, previous, bounds, digits)
        val poses = listOf(
            PricePose(cx + 2, cy + 2, 0.97f, 0.04f),
            PricePose(cx + 4, cy + 4, 0.96f, 0.09f),
            PricePose(cx - 6, cy - 3, 1.055f, 0.07f),
            PricePose(cx - 5, cy - 6, 1.10f, 0.065f),
            PricePose(cx, cy - 4, 1.15f, 0.04f),
        )
        for ((i, target) in poses.withIndex()) {
            val current = frame(target)
            assertTrue("lost frame $i", motion.advance(previous, current, (i + 1) * 33_333_333L))
            val p = motion.pose
            assertEquals(target.x, p.x, 1.5f)
            assertEquals(target.y, p.y, 1.5f)
            assertEquals(target.a, p.a, 0.04f)
            assertEquals(target.b, p.b, 0.04f)
            previous = current
        }
    }

    @Test
    fun `the first frame over the hold limit can recover the row but cannot extend a stale pose`() {
        val first = frame(PricePose(cx, cy))
        val blank = PriceLuma(width, height, ByteArray(width * height) { 200.toByte() })
        val returned = frame(PricePose(cx + 6, cy - 3))
        for (fps in listOf(30, 60)) {
            val moving = PriceMotion(0, first, bounds, digits)
            val gone = PriceMotion(0, first, bounds, digits)
            var now = 0L
            while (true) {
                now += 1_000_000_000L / fps
                if (now > MOTION_GRACE_NS) break
                assertEquals(PriceMotion.State.HELD, moving.trackFrame(first, blank, now))
                assertEquals(PriceMotion.State.HELD, gone.trackFrame(first, blank, now))
            }
            assertEquals(PriceMotion.State.TRACKED, moving.trackFrame(first, returned, now))
            assertEquals(now, moving.lastMatchAt)
            assertEquals(PriceMotion.State.LOST, gone.trackFrame(first, blank, now))
            assertEquals(PriceMotion.State.LOST, gone.trackFrame(first, returned, now + 34_000_000L))
        }
        val interrupted = PriceMotion(0, first, bounds, digits)
        assertEquals(PriceMotion.State.LOST, interrupted.trackFrame(first, returned, 500_000_000L))
    }

    @Test
    fun `a different row cannot inherit a moving prediction on a blank shelf`() {
        val first = frame(PricePose(cx, cy))
        val motion = PriceMotion(0, first, bounds, digits)
        val moving = frame(PricePose(cx + 12, cy + 9))
        assertTrue(motion.advance(first, moving, 33_000_000L))
        val last = motion.pose
        val blank = PriceLuma(width, height, ByteArray(width * height) { 200.toByte() })
        assertFalse(motion.advance(moving, blank, 66_000_000L))
        assertEquals(last, motion.pose)
        assertEquals(33_000_000L, motion.lastGoodAt)
    }

    @Test
    fun `two reads far apart on the screen confirm the same moving price`() {
        val tracker = PriceTracker(confirmedHoldMs = LIVE_CONFIRMED_PRICE_HOLD_MS)
        val tag = PriceCandidate("199.00".toBigDecimal(), digits, 4f, true, false, extent = bounds)
        assertTrue(tracker.update(listOf(tag), 0, true).isEmpty())
        val pending = tracker.pending().single()
        var previous = frame(PricePose(cx, cy))
        val motion = PriceMotion(0, previous, pending.extent, pending.box)
        for (i in 1..6) {
            val current = frame(PricePose(cx + i * 8, cy + i * 6))
            assertTrue(motion.advance(previous, current, i * 40_000_000L))
            previous = current
        }
        val observed = tag.copy(box = Box(cx + 12, cy + 29, cx + 57, cy + 43),
            extent = Box(cx + 12, cy + 29, cx + 84, cy + 43))
        val predicted = Box(motion.pose.x - 36, motion.pose.y - 7, motion.pose.x + 9, motion.pose.y + 7)
        val confirmed = tracker.update(listOf(observed), 240, true, mapOf(pending.id to predicted)).single()
        assertEquals(pending.id, confirmed.id)
        assertEquals(observed.extent, confirmed.extent)
        assertTrue(tracker.pending().isEmpty())
    }
}
