package app.dirhamrub.domain.price

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal

class PriceTrackerTest {
    private fun cand(value: String, x: Float, y: Float = 100f, score: Float = 3f) =
        PriceCandidate(BigDecimal(value), Box(x, y, x + 100f, y + 40f), score, hasCurrency = true, isOld = false)

    @Test
    fun `a short loss of centimes holds the complete price at that spot`() {
        val tracker = PriceTracker()
        val whole = cand("28", 100f)
        val cents = PriceCrop(Box(202f, 119f, 223f, 140f), 21f)
        val full = whole.copy(value = BigDecimal("28.95"), box = whole.box.union(cents.box),
            splitPrice = SplitPrice(PriceCrop(whole.box, whole.height), cents))
        tracker.update(listOf(full), 0, alignToPrint = true)
        val shown = tracker.update(listOf(full), 80, alignToPrint = true).single()
        tracker.update(listOf(whole), 160, alignToPrint = true)

        assertEquals(shown.id, tracker.update(listOf(whole), 240, alignToPrint = true).single().id)
        assertEquals(whole.value, tracker.update(listOf(whole), 510, alignToPrint = true).single().value)
    }

    @Test
    fun `a confirmed live price remains readable through OCR fallback and expires during preview`() {
        val tracker = PriceTracker(confirmedHoldMs = LIVE_CONFIRMED_PRICE_HOLD_MS)
        val price = cand("28.95", 100f)
        tracker.update(listOf(price), 0, alignToPrint = true)
        val first = tracker.update(listOf(price), 180, alignToPrint = true).single()

        assertEquals(1f, tracker.update(emptyList(), 640, alignToPrint = true).single().alpha, 0.001f)
        assertTrue(tracker.expireVisible(940).isEmpty())
        val recovered = tracker.update(listOf(price), 955, alignToPrint = true).single()
        assertEquals(first.id, recovered.id)
        assertEquals(1f, recovered.alpha, 0.001f)
        assertEquals(setOf(first.id), tracker.expireVisible(955 + LIVE_CONFIRMED_PRICE_HOLD_MS))
        assertTrue(tracker.update(emptyList(), 2300, alignToPrint = true).isEmpty())
    }

    @Test
    fun `longer live hold does not extend an uncertain reading`() {
        val tracker = PriceTracker(confirmedHoldMs = LIVE_CONFIRMED_PRICE_HOLD_MS)
        val guess = cand("28", 100f).copy(confident = false)
        tracker.update(listOf(guess), 0)
        val shown = tracker.update(listOf(guess), 60).single()
        assertEquals(setOf(shown.id), tracker.expireVisible(460))
    }

    @Test
    fun `показ после двух попаданий из четырёх`() {
        val t = PriceTracker()
        assertTrue(t.update(listOf(cand("10", 0f)), 0).isEmpty())
        assertTrue(t.update(emptyList(), 33).isEmpty())
        assertEquals(1, t.update(listOf(cand("10", 4f)), 66).size)
    }

    @Test
    fun `два числа на одном месте — остаётся стабильное`() {
        val t = PriceTracker()
        // OCR читает на одном месте то «200», то «20»; «200» — чаще.
        t.update(listOf(cand("200", 0f)), 0)
        t.update(listOf(cand("20", 2f)), 33)
        t.update(listOf(cand("200", 0f)), 66)
        val shown = t.update(listOf(cand("20", 2f), cand("200", 1f)), 100)
        assertEquals(listOf("200"), shown.map { it.value.toPlainString() })
    }

    @Test
    fun `догадка остаётся догадкой`() {
        val t = PriceTracker()
        val guess = cand("200", 0f).copy(hasCurrency = false, confident = false)
        t.update(listOf(guess), 0)
        assertFalse(t.update(listOf(guess), 33).single().confident)
        val sure = cand("15", 400f)
        t.update(listOf(sure), 66)
        assertTrue(t.update(listOf(sure, guess), 100).first { it.value.compareTo(BigDecimal("15")) == 0 }.confident)
    }

    @Test
    fun `при уверенной цене догадки скрыты`() {
        val t = PriceTracker()
        val guess = cand("251", 0f, y = 600f).copy(hasCurrency = false, confident = false)
        val price = cand("17990", 0f, y = 1100f)
        // Догадка успела набрать попадания в кадрах, где OCR не видел валюту у цены.
        t.update(listOf(guess), 0)
        assertEquals(listOf("251"), t.update(listOf(guess), 33).map { it.value.toPlainString() })
        t.update(listOf(guess, price), 66)
        assertEquals(listOf("17990"), t.update(listOf(guess, price), 100).map { it.value.toPlainString() })
    }

    @Test
    fun `рамка с валютой сглаживается вместе с ценой`() {
        val t = PriceTracker()
        val c = cand("17990", 0f).let { it.copy(extent = Box(it.box.left, it.box.top, it.box.right + 40f, it.box.bottom)) }
        t.update(listOf(c), 0)
        val moved = c.copy(box = Box(20f, 100f, 120f, 140f), extent = Box(20f, 100f, 160f, 140f))
        val shown = t.update(listOf(moved), 33).single()
        // Рамка цены сдвинулась на 0,35 × 20 = 7, хвост с валютой остался на 40 правее.
        assertEquals(7f, shown.box.left, 0.01f)
        assertEquals(shown.box.right + 40f, shown.extent.right, 0.01f)
    }

    @Test
    fun `одиночная вспышка не показывается`() {
        val t = PriceTracker()
        t.update(listOf(cand("10", 0f)), 0)
        repeat(4) { i -> assertTrue(t.update(emptyList(), 33L * (i + 1)).isEmpty()) }
        // Спустя окно старая находка забыта: снова нужно два попадания.
        assertTrue(t.update(listOf(cand("10", 0f)), 200).isEmpty())
    }

    @Test
    fun `сглаживание позиции`() {
        val t = PriceTracker()
        t.update(listOf(cand("10", 0f)), 0)
        val shown = t.update(listOf(cand("10", 20f)), 33).single()
        assertEquals(7f, shown.box.left, 0.01f)
    }

    @Test
    fun `геометрия вписанной цены относится к кадру где её прочитал OCR`() {
        val t = PriceTracker()
        val initial = cand("10", 0f)
        t.update(listOf(initial), 0, alignToPrint = true)
        val first = t.update(listOf(initial), 80, alignToPrint = true).single()
        val moved = cand("10", 20f).copy(extent = Box(20f, 100f, 166f, 140f))
        val followed = t.update(listOf(moved), 160, alignToPrint = true).single()
        assertEquals(first.id, followed.id)
        assertEquals(moved.box, followed.box)
        assertEquals(moved.extent, followed.extent)

        val jitter = moved.copy(box = moved.box.copy(left = 22f, right = 122f))
        val steady = t.update(listOf(jitter), 240, alignToPrint = true).single()
        assertEquals(jitter.box, steady.box)
        assertEquals(jitter.extent, steady.extent)
    }

    @Test
    fun `новая вписанная цена заменяет прежнюю после двух последовательных кадров`() {
        val t = PriceTracker()
        val previous = cand("200", 0f, score = 4f)
        repeat(4) { t.update(listOf(previous), it * 80L, alignToPrint = true) }
        val replacement = cand("250", 1f, score = 3f)
        val pending = t.update(listOf(replacement), 320, alignToPrint = true).single()
        assertEquals(previous.value, pending.value)
        val confirmed = t.update(listOf(replacement), 400, alignToPrint = true).single()
        assertEquals(replacement.value, confirmed.value)
        val misread = t.update(listOf(previous), 480, alignToPrint = true).single()
        assertEquals(replacement.value, misread.value)
    }

    @Test
    fun `OCR сохраняет метку после дальнего сдвига отслеживаемого ценника`() {
        val t = PriceTracker()
        val first = cand("10", 0f)
        t.update(listOf(first), 0, alignToPrint = true)
        val id = t.update(listOf(first), 80, alignToPrint = true).single().id
        val moved = cand("10", 110f)
        val result = t.update(listOf(moved), 160, alignToPrint = true, trackedBoxes = mapOf(id to moved.box))
        assertEquals(id, result.single().id)
        assertEquals(moved.box, result.single().box)
        assertTrue(result.single().observed)
    }

    @Test
    fun `сдвинутая этикетка сохраняет одну метку при повторном распознавании`() {
        val t = PriceTracker()
        val initial = cand("199", 50f)
        t.update(listOf(initial), 0, alignToPrint = true)
        val id = t.update(listOf(initial), 80, alignToPrint = true).single().id
        val moved = cand("199", 50f, y = 185f)

        assertEquals(id, t.update(listOf(moved), 160, alignToPrint = true).single().id)
        val shown = t.update(listOf(moved), 240, alignToPrint = true).single()
        assertEquals(id, shown.id)
        assertEquals(moved.box, shown.box)
    }

    @Test
    fun `два ценника с одинаковой ценой сохраняют отдельные метки`() {
        val t = PriceTracker()
        val first = cand("199", 50f)
        val second = cand("199", 50f, y = 185f)
        t.update(listOf(first), 0, alignToPrint = true)
        val id = t.update(listOf(first), 80, alignToPrint = true).single().id
        t.update(listOf(first, second), 160, alignToPrint = true)

        val shown = t.update(listOf(first, second), 240, alignToPrint = true)
        assertEquals(2, shown.size)
        assertEquals(id, shown.first { it.box == first.box }.id)
        assertTrue(shown.any { it.box == second.box })
    }

    @Test
    fun `удержание и плавное исчезновение`() {
        val t = PriceTracker()
        t.update(listOf(cand("10", 0f)), 0)
        t.update(listOf(cand("10", 0f)), 33)
        assertEquals(1f, t.update(emptyList(), 200).single().alpha, 0.001f)
        val fading = t.update(emptyList(), 333).single().alpha
        assertTrue(fading in 0.01f..0.99f)
        assertTrue(t.update(emptyList(), 500).isEmpty())
    }

    @Test
    fun `разные значения — разные метки`() {
        val t = PriceTracker()
        t.update(listOf(cand("10", 0f)), 0)
        assertTrue(t.update(listOf(cand("11", 0f)), 33).isEmpty())
    }

    @Test
    fun `далёкая находка с тем же значением — новая метка`() {
        val t = PriceTracker()
        t.update(listOf(cand("10", 0f)), 0)
        t.update(listOf(cand("10", 0f)), 33)
        val labels = t.update(listOf(cand("10", 0f), cand("10", 900f, 900f)), 66)
        assertEquals(1, labels.size)
        assertEquals(2, t.update(listOf(cand("10", 0f), cand("10", 900f, 900f)), 99).size)
    }

    @Test
    fun `не больше шести лучших`() {
        val t = PriceTracker()
        val many = (1..9).map { i -> cand("$i", 0f, i * 100f, score = i.toFloat()) }
        t.update(many, 0)
        val shown = t.update(many, 33)
        assertEquals(6, shown.size)
        assertEquals(BigDecimal("9"), shown.first().value)
        assertEquals(setOf(4, 5, 6, 7, 8, 9), shown.map { it.value.toInt() }.toSet())
    }

    @Test
    fun `идентификатор метки стабилен`() {
        val t = PriceTracker()
        t.update(listOf(cand("10", 0f)), 0)
        val id = t.update(listOf(cand("10", 2f)), 33).single().id
        assertEquals(id, t.update(listOf(cand("10", 4f)), 66).single().id)
    }
}
