package app.dirhamrub.domain.price

import app.dirhamrub.domain.wallet.BankCard
import app.dirhamrub.domain.wallet.Currency
import app.dirhamrub.domain.wallet.ManualRate
import app.dirhamrub.domain.wallet.OfficialRates
import app.dirhamrub.domain.wallet.Wallet
import app.dirhamrub.domain.wallet.sign
import java.time.LocalDate
import java.math.BigDecimal
import org.junit.Assert.*
import org.junit.Test

class CameraPriceReaderTest {
    private fun block(vararg texts: String) = OcrBlock(texts.mapIndexed { i, text ->
        val top = 60f * i
        OcrLine(listOf(OcrWord(text, Box(20f, top, 20f + text.length * 18f, top + 36f))))
    })

    private val reader = CameraPriceReader(Currency.AED)

    @Test
    fun `every ISO code works on either side of the price in the live camera and freeze frame`() {
        for (c in Currency.entries) {
            val value = when (c.digits) {
                3 -> "1250.125"
                0 -> "1250"
                else -> "1250.75"
            }
            for (text in listOf("${c.code}$value", "$value ${c.code}")) {
                val blocks = listOf(block(text))
                val live = reader.read(blocks)
                assertEquals(text, 1, live.size)
                val p = live.single()
                assertEquals(text, c, p.sourceCurrency)
                assertEquals(text, BigDecimal(value), p.value)
                assertTrue(text, p.confident && p.hasCurrency && !p.needsCurrencyChoice)
                val photo = photoPrices(blocks, Currency.AED, null).single()
                assertEquals(text, c, photo.currency)
                assertEquals(text, p.value, photo.candidate.value)
                assertFalse(text, photo.needsCurrencyChoice)
            }
        }
    }

    @Test
    fun `local signs decimal separators and scripts work when wallet is set to another currency`() {
        fun expect(text: String, c: Currency, amount: String) {
            val p = reader.read(listOf(block(text)))
            assertEquals(text, 1, p.size)
            assertEquals(text, c, p.single().sourceCurrency)
            assertEquals(text, BigDecimal(amount), p.single().value)
        }
        expect("1 299,99 руб.", Currency.RUB, "1299.99")
        expect("CHF 1’259.80", Currency.CHF, "1259.80")
        expect("₹१,२३,४५६.७८", Currency.INR, "123456.78")
        expect("KWD 0.025", Currency.KWD, "0.025")
        expect("KWD 1,234.567", Currency.KWD, "1234.567")
        expect("1.234,567 TND", Currency.TND, "1234.567")
        expect("ر.ع. ١٢٫٥٠٠", Currency.OMR, "12.500")
        expect("١٬٢٣٤٫٥٠ د.م.", Currency.MAD, "1234.50")
        expect("Rp150.000", Currency.IDR, "150000")
        expect("１，２８０円", Currency.JPY, "1280")
        expect("１，２８０ ＪＰＹ", Currency.JPY, "1280")
        expect("R$ 1.250,90", Currency.BRL, "1250.90")
        expect("US$12.30", Currency.USD, "12.30")
        expect("HK$120", Currency.HKD, "120")
        expect("HK $ 120", Currency.HKD, "120")
        expect("US $ 12.50", Currency.USD, "12.50")
        expect("税込 ¥250", Currency.JPY, "250")
        expect("2 500 Ft", Currency.HUF, "2500")
        expect("B/.12.30", Currency.PAB, "12.30")
        expect("ZiG 250", Currency.ZWG, "250")
        expect("Cg 19,95", Currency.XCG, "19.95")
        expect("Cg 1,250.90", Currency.XCG, "1250.90")
        expect("1.250,90 XCG", Currency.XCG, "1250.90")
        expect("500 KGS", Currency.KGS, "500")
        assertTrue(reader.read(listOf(block("500 kgs", "6 ft"))).isEmpty())
    }

    @Test
    fun `common symbols require context and conflicting markers never silently pick a rate`() {
        for ((text, expected) in listOf(
            "199.00 DHS" to Currency.MAD, "199.00 DHS" to Currency.AED, "¥250" to Currency.CNY,
            "¥250" to Currency.JPY, "99 kr" to Currency.SEK, "$25" to Currency.CAD, "Rs 499" to Currency.INR,
        )) {
            val blocks = listOf(block(text))
            assertEquals(text, expected, CameraPriceReader(expected).read(blocks).single().sourceCurrency)
            val unresolved = CameraPriceReader(Currency.EUR).read(blocks).single()
            assertTrue(text, unresolved.needsCurrencyChoice)
            assertNull(unresolved.sourceCurrency)
        }
        assertEquals(Currency.CAD, reader.read(listOf(block("CAD $19.95"))).single().sourceCurrency)
        assertTrue(reader.read(listOf(block("USD 99 EUR"))).single().needsCurrencyChoice)
    }

    @Test
    fun `mixed currency shelf preserves amount positions and ignores weight and article numbers`() {
        val tags = reader.read(listOf(block("USD 19.95 · 16,99 €", "1.250 KWD", "500 g", "ART 12345", "20%", "06887303428038")))
        assertEquals(3, tags.size)
        val byCurrency = tags.associateBy { it.sourceCurrency }
        val dollar = byCurrency.getValue(Currency.USD)
        val euro = byCurrency.getValue(Currency.EUR)
        assertTrue(dollar.extent.right < euro.extent.left)
        assertEquals("19.95", dollar.value.toPlainString())
        assertEquals("16.99", euro.value.toPlainString())
        assertEquals("1.250", byCurrency.getValue(Currency.KWD).value.toPlainString())
    }

    @Test
    fun `size columns joined by OCR do not become a price when the sticker is covered`() {
        for (row in listOf("M M 40 M M M", "MM40 MMM", "MM40MMM", "M40 MMM", "S 38 SS")) {
            assertTrue(row, reader.read(listOf(block(row))).isEmpty())
        }
        val sticker = reader.read(listOf(block("MM40 MMM", "199.00 DHS"))).single()
        assertEquals(Currency.AED, sticker.sourceCurrency)
        assertEquals(BigDecimal("199.00"), sticker.value)
    }

    @Test
    fun `detached currency is joined to one aligned amount even across OCR blocks`() {
        val number = block("45.99")
        val symbol = OcrBlock(listOf(OcrLine(listOf(OcrWord("EUR", Box(120f, 4f, 165f, 32f))))))
        val price = reader.read(listOf(symbol, number)).single()
        assertEquals(Currency.EUR, price.sourceCurrency)
        assertEquals(165f, price.extent.right, 0.01f)
        assertEquals(110f, price.box.right, 0.01f)
    }

    @Test
    fun `local sign in each travel currency is recognized next to a typical amount`() {
        val missing = mutableListOf<String>()
        for (c in Currency.entries) {
            val text = "${c.sign} 1250"
            val price = CameraPriceReader(c).read(listOf(block(text))).singleOrNull()
            if (price?.sourceCurrency != c || price.value != BigDecimal("1250")) missing += "${c.code} $text"
        }
        assertTrue(missing.toString(), missing.isEmpty())
    }

    @Test
    fun `currency follows a moving price through a crop and a new code requires two fresh readings`() {
        val tracker = PriceTracker(confirmedHoldMs = LIVE_CONFIRMED_PRICE_HOLD_MS)
        val usd = reader.read(listOf(block("50 USD"))).single()
        val eur = reader.read(listOf(block("50 EUR"))).single()
        assertTrue(tracker.update(listOf(usd), 0, true).isEmpty())
        val first = tracker.update(listOf(usd), 100, true).single()
        val shifted = first.box.copy(left = 240f, right = 240f + first.box.width)
        val digits = usd.copy(box = shifted, extent = shifted, sourceCurrency = null, hasCurrency = false)
        val crop = tracker.update(listOf(digits), 200, true, mapOf(first.id to shifted), first.id).single()
        assertEquals(first.id, crop.id)
        assertEquals(Currency.USD, crop.sourceCurrency)
        val changed = eur.copy(box = shifted, extent = shifted)
        val old = tracker.update(listOf(changed), 300, true, mapOf(first.id to shifted)).single()
        assertEquals(Currency.USD, old.sourceCurrency)
        val fresh = tracker.update(listOf(changed), 400, true, mapOf(first.id to shifted)).single()
        assertEquals(Currency.EUR, fresh.sourceCurrency)
        assertNotEquals(first.id, fresh.id)
        val after = tracker.update(listOf(digits), 500, true, mapOf(fresh.id to shifted)).single()
        assertEquals(Currency.EUR, after.sourceCurrency)
    }

    @Test
    fun `same digits keep independent card and reference rates without changing the wallet`() {
        val day = LocalDate.of(2025, 1, 1)
        val card = BankCard("a", "Карта", Currency.RUB, 0,
            manual = listOf(ManualRate(Currency.USD, Currency.RUB, BigDecimal("91"), day)))
        val wallet = Wallet(cards = listOf(card), spend = Currency.AED, selectedId = card.id)
        val rates = CameraQuotes(wallet, OfficialRates(day, mapOf(Currency.EUR to BigDecimal("103"),
            Currency.AED to BigDecimal("25"), Currency.USD to BigDecimal("90"))))
        val prices = reader.read(listOf(block("19 USD", "19 EUR", "19 ZWG", "19 AED")))
        val tracker = PriceTracker()
        tracker.update(prices, 0, true)
        val tracked = tracker.update(prices, 100, true)
        val totals = tracked.associate { price ->
            val currency = requireNotNull(price.sourceCurrency)
            currency to rates[currency].homePerUnit?.multiply(price.value)
        }
        assertEquals(mapOf(Currency.USD to BigDecimal("1729"), Currency.EUR to BigDecimal("1957"),
            Currency.ZWG to null, Currency.AED to BigDecimal("475")), totals)
        assertEquals(Currency.AED, wallet.spend)
    }
}
