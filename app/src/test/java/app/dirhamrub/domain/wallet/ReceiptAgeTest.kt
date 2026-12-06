package app.dirhamrub.domain.wallet

import app.dirhamrub.domain.Numbers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal
import java.time.LocalDate

class ReceiptAgeTest {
    private fun bd(s: String) = BigDecimal(s)
    private val today = LocalDate.of(2026, 11, 4)
    private val old = LocalDate.of(2026, 10, 12)
    private val now = OfficialRates(today, mapOf(Currency.AED to bd("21.97"), Currency.CNY to bd("11.42")))
    private val then = OfficialRates(old, mapOf(Currency.AED to bd("21.30"), Currency.CNY to bd("11.40")))

    private fun yuan(purchaseDate: LocalDate, transferDate: LocalDate = today) = BankCard(
        id = "cny", name = "Карта в юанях", currency = Currency.CNY, style = 1,
        transfer = TransferReceipt(bd("30000"), Currency.RUB, bd("2439.02"), transferDate),
        purchases = listOf(PurchaseReceipt(Currency.AED, bd("691.65"), bd("379"), purchaseDate)),
    )

    @Test
    fun `покупки проверяются сразу и группируются по последнему чеку каждой карты`() {
        val recent = today.minusDays(1)
        val first = yuan(old)
        val second = yuan(recent).copy(id = "another")
        val third = yuan(today).copy(id = "fresh", purchases = first.purchases + yuan(today).purchases)
        val wallet = Wallet(spend = Currency.AED, cards = listOf(first, second, third))
        val alerts = ReceiptAge.purchaseAlerts(wallet, now, mapOf(old to then, recent to then.copy(date = recent)))
        assertEquals(listOf(first.id, second.id), alerts.map { it.card.id })
        assertEquals(listOf(old, recent), alerts.map { it.purchase.date })
        assertEquals(listOf("3", "3"), alerts.map { Numbers.percent(it.change) })
        assertEquals(listOf(old, recent), ReceiptAge.purchaseDates(wallet, now))
    }

    @Test
    fun `только изменение строго больше 2 процентов в обе стороны`() {
        val rubCard = yuan(old).copy(currency = Currency.RUB)
        val wallet = Wallet(spend = Currency.AED, cards = listOf(rubCard))
        val history = mapOf(old to OfficialRates(old, mapOf(Currency.AED to bd("100"))))
        fun alerts(value: String) = ReceiptAge.purchaseAlerts(wallet, OfficialRates(today, mapOf(Currency.AED to bd(value))), history)
        assertTrue(alerts("102").isEmpty())
        assertTrue(alerts("98").isEmpty())
        assertEquals(1, alerts("102.01").single().change.signum())
        assertEquals(-1, alerts("97.99").single().change.signum())
        assertTrue(ReceiptAge.purchaseAlerts(wallet, now, emptyMap()).isEmpty())
        assertTrue(ReceiptAge.purchaseAlerts(wallet, null, history).isEmpty())
    }

    @Test
    fun `ровно 2 процента в кросс-курсе иены к тенге не дают предупреждение`() {
        val before = mapOf(Currency.JPY to bd("0.598802"), Currency.KZT to bd("0.253959"))
        val todayRates = OfficialRates(today, before + (Currency.JPY to bd("0.58682596")), previousRubPerUnit = before)
        val yesterday = today.minusDays(1)
        val card = yuan(yesterday).copy(currency = Currency.KZT,
            purchases = listOf(PurchaseReceipt(Currency.JPY, bd("423"), bd("1000"), yesterday)))
        val wallet = Wallet(spend = Currency.JPY, cards = listOf(card))
        assertTrue(ReceiptAge.purchaseAlerts(wallet, todayRates, emptyMap()).isEmpty())
        assertTrue(ReceiptAge.purchaseDates(wallet, todayRates).isEmpty())
        val falling = todayRates.copy(rubPerUnit = before + (Currency.JPY to bd("0.58")))
        assertEquals(-1, ReceiptAge.purchaseAlerts(wallet, falling, emptyMap()).single().change.signum())
    }

    @Test
    fun `неполный архив не перекрывает курс предыдущего дня`() {
        val yesterday = today.minusDays(1)
        val previous = mapOf(Currency.JPY to bd("0.50"), Currency.KZT to bd("0.20"))
        val rates = OfficialRates(today, previous + (Currency.JPY to bd("0.51005")), previousRubPerUnit = previous)
        val card = yuan(yesterday).copy(currency = Currency.KZT,
            purchases = listOf(PurchaseReceipt(Currency.JPY, bd("423"), bd("1000"), yesterday)))
        val partial = OfficialRates(yesterday, mapOf(Currency.JPY to bd("0.50")))
        val wallet = Wallet(spend = Currency.JPY, cards = listOf(card))
        assertEquals(0, bd("2.01").compareTo(ReceiptAge.purchaseAlerts(wallet, rates, mapOf(yesterday to partial)).single().change))
    }

    @Test
    fun `старый чек пополнения`() {
        // Пополнение юанями за рубли месяц назад, юань с тех пор подорожал на 3 %.
        val cnyThen = OfficialRates(old, mapOf(Currency.AED to bd("21.97"), Currency.CNY to bd("11.08")))
        val card = yuan(purchaseDate = today, transferDate = old)
        assertEquals(old, ReceiptAge.staleFundingDate(card, Currency.AED, Currency.RUB, today, now, mapOf(old to cnyThen)))
        assertEquals(old, ReceiptAge.fundingDate(card, Currency.AED, Currency.RUB, today))
        assertNull(ReceiptAge.fundingDate(card, Currency.AED, Currency.RUB, old.plusDays(13)))
    }

    @Test
    fun `пропускает карты с ручным курсом, совпадающей валютой и без чека по стране`() {
        val manual = yuan(old).copy(manual = listOf(ManualRate(Currency.AED, Currency.RUB, bd("22"), old)))
        val cards = listOf(manual, yuan(old).copy(currency = Currency.AED), yuan(old).copy(purchases = emptyList()))
        val wallet = Wallet(spend = Currency.AED, cards = cards)
        assertTrue(ReceiptAge.purchaseDates(wallet, now).isEmpty())
        assertTrue(ReceiptAge.purchaseAlerts(wallet, now, mapOf(old to then)).isEmpty())
    }
}
