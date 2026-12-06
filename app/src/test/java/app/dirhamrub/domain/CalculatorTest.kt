package app.dirhamrub.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal

class CalculatorTest {
    private fun type(vararg keys: Key, start: Expression = Expression()): Expression =
        keys.fold(start) { e, k -> e.press(k) }

    private fun digits(s: String): Array<Key> = s.map {
        when (it) {
            ',' -> Key.Comma
            '+' -> Key.Plus
            '*' -> Key.Times
            '-' -> Key.Minus
            '=' -> Key.Equals
            else -> Key.Digit(it - '0')
        }
    }.toTypedArray()

    @Test
    fun `сумма нескольких покупок`() {
        val e = type(*digits("22+15,5+8"))
        assertEquals("22 + 15,5 + 8", e.display())
        assertEquals(0, BigDecimal("45.5").compareTo(e.value))
        assertTrue(e.isCompound)
    }

    @Test
    fun `вычитание после умножения`() {
        val e = type(*digits("100-30*2+5"))
        assertEquals("100 − 30 × 2 + 5", e.display())
        assertEquals(0, BigDecimal("45").compareTo(e.value))
        assertEquals(0, BigDecimal("-20").compareTo(type(*digits("10-30")).value))
        // Хранение: «−» — дефисом, читается обратно.
        assertEquals("100-30*2+5", e.serialize())
        assertEquals(0, BigDecimal("45").compareTo(Expression.parse(e.serialize()).value))
        // Знак после знака заменяется.
        assertEquals("5 − ", type(*digits("5+-")).display())
    }

    @Test
    fun `умножение раньше сложения`() {
        val e = type(*digits("3*22+15,5"))
        assertEquals("3 × 22 + 15,5", e.display())
        assertEquals(0, BigDecimal("81.5").compareTo(e.value))
        assertEquals(0, BigDecimal("47").compareTo(type(*digits("2+3*15")).value))
        assertEquals(0, BigDecimal("30").compareTo(type(*digits("2*3*5")).value))
    }

    @Test
    fun `недописанный множитель не обнуляет сумму`() {
        val e = type(*digits("3*"))
        assertEquals("3 × ", e.display())
        assertEquals(0, BigDecimal("3").compareTo(e.value))
        assertEquals(0, BigDecimal("15").compareTo(type(*digits("10+5*")).value))
    }

    @Test
    fun `знак после знака заменяет его`() {
        assertEquals("3 × ", type(*digits("3+*")).display())
        assertEquals("3 + ", type(*digits("3*+")).display())
        assertEquals("", type(*digits("*")).display())
    }

    @Test
    fun `стирание знака умножения`() {
        val e = type(*digits("3*2"))
        assertEquals("3 × ", e.press(Key.Backspace).display())
        val back = e.press(Key.Backspace).press(Key.Backspace)
        assertEquals("3", back.display())
        assertEquals("3 + 1", back.press(Key.Plus).press(Key.Digit(1)).display())
    }

    @Test
    fun `чип после умножения становится множителем`() {
        val e = type(*digits("3*")).putAmount(BigDecimal("22"))
        assertEquals("3 × 22", e.display())
        assertEquals(0, BigDecimal("66").compareTo(e.value))
    }

    @Test
    fun `умножение сохраняется и читается`() {
        val e = type(*digits("3*22+15,5"))
        assertEquals("3*22+15,5", e.serialize())
        assertEquals(e, Expression.parse(e.serialize()))
        // Сохранения прежних версий — только сложение.
        assertEquals("22 + 15,5", Expression.parse("22+15,5").display())
        assertEquals(0, BigDecimal("37.5").compareTo(Expression.parse("22+15,5").value))
    }

    @Test
    fun `равно сворачивает выражение`() {
        val e = type(*digits("22+15,5+8="))
        assertFalse(e.isCompound)
        assertEquals("45,5", e.display())
        assertTrue(e.fresh)
        // Следующая цифра начинает новое число.
        assertEquals("7", e.press(Key.Digit(7)).display())
        // А «+» продолжает сумму.
        assertEquals("45,5 + ", e.press(Key.Plus).display())
    }

    @Test
    fun `не больше двух знаков после запятой и одной запятой`() {
        assertEquals("1,25", type(*digits("1,256")).display())
        assertEquals("1,2", type(*digits("1,,2")).display())
        assertEquals("0,5", type(*digits(",5")).display())
    }

    @Test
    fun `ведущий ноль заменяется`() {
        assertEquals("5", type(*digits("05")).display())
        assertEquals("0", type(*digits("00")).display())
    }

    @Test
    fun `разряды при наборе`() {
        assertEquals("15${NBSP}000", type(*digits("15000")).display())
        assertEquals("999${NBSP}999${NBSP}999${NBSP}999", type(*digits("9999999999999")).display())
    }

    @Test
    fun `риалы до двенадцати цифр сохраняются точно вместе с дробной частью`() {
        val e = type(*digits("999999999999,99"))
        assertEquals(0, BigDecimal("999999999999.99").compareTo(e.value))
        assertEquals("999999999999,99", e.serialize())
        assertEquals(e.value, Expression.parse(e.serialize()).value)
        assertEquals(e, e.press(Key.Digit(5)))
        assertEquals(0, BigDecimal("999999999999.9").compareTo(e.press(Key.Backspace).value))
    }

    @Test
    fun `после лимита можно считать следующую покупку и вводить дробную часть`() {
        val e = type(*digits("9000000000000,25+1"))
        assertEquals(0, BigDecimal("900000000001.25").compareTo(e.value))
        assertEquals(0, BigDecimal("1800000000000").compareTo(type(*digits("900000000000*2")).value))
    }

    @Test
    fun `двойной плюс игнорируется`() {
        assertEquals("22 + ", type(*digits("22++")).display())
        assertEquals("", type(*digits("+")).display())
    }

    @Test
    fun `стирание`() {
        val e = type(*digits("22+1"))
        val e1 = e.press(Key.Backspace)
        assertEquals("22 + ", e1.display())
        val e2 = e1.press(Key.Backspace)
        assertEquals("22", e2.display())
        assertEquals("2", e2.press(Key.Backspace).display())
        assertEquals("", e.press(Key.Clear).display())
        assertEquals("", Expression().press(Key.Backspace).display())
    }

    @Test
    fun `чип подставляется в пустое слагаемое`() {
        val e = type(*digits("22+")).putAmount(BigDecimal("50"))
        assertEquals("22 + 50", e.display())
        val replaced = type(*digits("22")).putAmount(BigDecimal("50"))
        assertEquals("50", replaced.display())
        assertTrue(replaced.fresh)
    }

    @Test
    fun `сохранение и восстановление`() {
        val e = type(*digits("22+15,5+"))
        val restored = Expression.parse(e.serialize())
        assertEquals(e.terms, restored.terms)
        assertEquals("", Expression.parse("мусор").display())
        assertEquals("", Expression.parse(null).display())
        assertEquals("", Expression.parse("1,2,3").display())
    }

    @Test
    fun `значение из числа`() {
        assertEquals("8507,3125", Expression.of(BigDecimal("8507.3125")).display().replace(NBSP.toString(), ""))
        assertTrue(Expression.of(BigDecimal.ZERO).isEmpty)
    }

    @Test
    fun `отрицательный итог после равно остаётся отрицательным`() {
        val e = type(*digits("100-250")).press(Key.Equals)
        assertEquals(0, BigDecimal("-150").compareTo(e.value))
        assertEquals("−150", e.currentTerm())
        // Сохранение и чтение после перезапуска — то же число, а не «0 − 150».
        val back = Expression.parse(e.serialize())
        assertEquals(0, BigDecimal("-150").compareTo(back.value))
        assertEquals("−150", back.display())
        // Дальше считается как обычно.
        assertEquals(0, BigDecimal("-100").compareTo(e.press(Key.Plus).press(Key.Digit(5)).press(Key.Digit(0)).value))
        assertEquals("−1${NBSP}500", type(*digits("1000-2500")).press(Key.Equals).currentTerm())
    }
    @Test
    fun `rejected operator cannot turn the last purchase into a larger number`() {
        val full = type(*digits(List(30) { "1" }.joinToString("+")))
        val blocked = full.press(Key.Plus)
        assertEquals(InputLimit.TERMS, blocked.limitFor(Key.Digit(2)))
        assertEquals(BigDecimal(30), blocked.press(Key.Digit(2)).value)
        assertEquals(BigDecimal(32), blocked.press(Key.Equals).press(Key.Plus).press(Key.Digit(2)).value)
    }

    @Test
    fun `triple zero is atomic at digit and fraction bounds`() {
        assertEquals("125000", type(*digits("125")).press(Key.TripleZero).serialize())
        for (input in listOf("1234567890", "2,1", "12+")) {
            val expression = type(*digits(input))
            assertEquals(expression, expression.press(Key.TripleZero))
        }
    }

    @Test
    fun `double zero fits the last two whole digits and never appends partially`() {
        val input = type(*digits("1234567890"))
        assertEquals("123456789000", input.press(Key.DoubleZero, fractionDigits = 0).serialize())
        val almostFull = input.press(Key.Digit(1))
        assertEquals(InputLimit.WHOLE, almostFull.limitFor(Key.DoubleZero))
        assertEquals(almostFull, almostFull.press(Key.DoubleZero))
        for (unsupported in listOf("0", "12+", "2,1")) {
            val expression = type(*digits(unsupported))
            assertEquals(expression, expression.press(Key.DoubleZero))
        }
    }

    @Test
    fun `third decimal and equals preserve their original precision`() {
        var e = Expression()
        for (key in digits("1,234")) e = e.press(key, fractionDigits = 3)
        assertEquals("1,234", e.press(Key.Equals).serialize())
        assertEquals(BigDecimal("0.1625"), type(*digits("1,25*0,13=")).value)
        assertEquals("1,23", type(*digits("1,234")).serialize())
    }

    @Test fun cancellationKeepsLowDigitsAndFullCameraBasketCanStillBeEdited() {
        val precise = Expression.parse("987654321098*987654321098+1-987654321098*987654321098")
        check(precise.value.compareTo(java.math.BigDecimal.ONE) == 0)
        for (count in 29..31) {
            val basket = Expression.fromItems(List(count) { java.math.BigDecimal.TEN })
            val restored = Expression.parse(basket.serialize())
            val edited = restored.press(Key.Plus).press(Key.Digit(1))
            check(edited.value.compareTo(java.math.BigDecimal(count * 10L + 1)) == 0)
        }
    }
    @Test fun `leading negative number stays a single term after restoring a multiplication`() {
        val expression = type(*digits("100-250")).press(Key.Equals).press(Key.Times).press(Key.Digit(2))
        val restored = Expression.parse(expression.serialize())
        assertEquals(expression, restored)
        assertEquals("−150 × 2", restored.display())
        assertEquals(0, BigDecimal("-300").compareTo(restored.value))
    }

}
