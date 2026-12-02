package app.dirhamrub.domain.wallet

import java.math.BigDecimal
import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test

class BankImportTest {
    @Test fun `bank detail with masked account and conversion fills the purchase`() {
        val today = LocalDate.of(2026, 12, 2)
        val head = listOf("Metro Ticket", "29 октября 09:24", "-22.00 AED", "Без комиссии", "Карта списания")
        val layouts = listOf(
            listOf("Конвертация", "***894KZT 2 757.48 ₸ → 22.00 AED"),
            listOf("Конвертация", "***894KZT", "2 757.48 T", "->", "22.00 AED"),
            listOf("Конвертация", "***894KZT", "2 757.48 ₸", "22.00 AED"),
            listOf("***894KZT 2 757.48 → 22.00 AED"),
        )
        for (detail in layouts) {
            val receipt = BankImport.candidates(head + detail, Currency.KZT, today).single()
            assertEquals(BankOperation.PURCHASE, receipt.operation)
            assertEquals(Money(BigDecimal("22.00"), Currency.AED), receipt.counterpart)
            assertEquals(Money(BigDecimal("2757.48"), Currency.KZT), receipt.onCard)
            assertEquals(LocalDate.of(2026, 10, 29), receipt.date)
            assertTrue(receipt.inferredYear)
        }
    }

    @Test fun `conversion alone or in reverse does not determine the operation`() {
        val direct = listOf("Конвертация", "***894KZT 2 757.48 ₸ → 22.00 AED")
        val reverse = listOf("-22.00 AED", "Конвертация", "22.00 AED → ***894KZT 2 757.48 ₸")
        assertEquals(BankOperation.UNKNOWN, BankImport.candidates(direct, Currency.KZT).single().operation)
        assertEquals(BankOperation.UNKNOWN, BankImport.candidates(reverse, Currency.KZT).single().operation)
        assertEquals(
            BankOperation.UNSUCCESSFUL,
            BankImport.candidates(listOf("-22.00 AED", "Операция отклонена") + direct, Currency.KZT).single().operation,
        )
        assertNull(BankImport.candidates(listOf("-22.00 AED", "Конвертация", "***894KZT"), Currency.KZT).single().onCard)
    }

    @Test fun `dates without a year use the current year even in January`() {
        val today = LocalDate.of(2026, 1, 2)
        val purchase = listOf("Покупка 5 000 JPY", "Списано 32 USD")
        val inferred = BankImport.candidates(listOf("29 ДЕК. 09:24") + purchase, Currency.USD, today).single()
        val explicit = BankImport.candidates(
            listOf("29 декабря 2024 г.", "29 дек.") + purchase, Currency.USD, today,
        ).single()
        assertEquals(LocalDate.of(2026, 12, 29), inferred.date)
        assertTrue(inferred.inferredYear)
        assertEquals(LocalDate.of(2024, 12, 29), explicit.date)
        assertFalse(explicit.inferredYear)
        val separate = BankImport.candidates(
            listOf("29 декабря") + purchase + listOf("2 января", "Покупка 600 JPY", "Списано 4 USD"),
            Currency.USD, today,
        )
        assertEquals(listOf(LocalDate.of(2026, 12, 29), today), separate.map { it.date })
        val invalid = BankImport.candidates(listOf("29 февраля") + purchase, Currency.USD, today).single()
        assertNull(invalid.date)
    }

    @Test fun `the conversion layout handles other currencies without borrowing amounts from balances`() {
        val today = LocalDate.of(2026, 12, 2)
        val usd = listOf("Railway Ticket", "2 дек. 11:24", "−500.00 THB", "Без комиссии",
            "Конвертация", "•• 1234USD 14.28 USD → 500.00 THB", "Доступно 346.54 USD")
        val kzt = listOf("Museum Ticket", "1 декабря 14:15", "-18,50 EUR",
            "Конвертация", "***723KZT 10 764,12 T → 18,50 EUR", "Баланс 71 000 ₸")

        val usdReceipt = BankImport.candidates(usd, Currency.USD, today).single()
        assertEquals(BankOperation.PURCHASE, usdReceipt.operation)
        assertEquals(Money(BigDecimal("14.28"), Currency.USD), usdReceipt.onCard)
        assertEquals(Money(BigDecimal("500.00"), Currency.THB), usdReceipt.counterpart)
        assertEquals(today, usdReceipt.date)

        val kztReceipt = BankImport.candidates(kzt, Currency.KZT, today).single()
        assertEquals(BankOperation.PURCHASE, kztReceipt.operation)
        assertEquals(Money(BigDecimal("10764.12"), Currency.KZT), kztReceipt.onCard)
        assertEquals(Money(BigDecimal("18.50"), Currency.EUR), kztReceipt.counterpart)
        assertEquals(today.minusDays(1), kztReceipt.date)

        val wrongCard = BankImport.candidates(usd, Currency.KZT, today).single()
        assertEquals(BankOperation.UNKNOWN, wrongCard.operation)
        assertNull(wrongCard.onCard)
    }

    @Test fun `arabic OCR separators do not truncate bank amounts`() {
        val decimal = BankImport.candidates(listOf("Оплата ١٢٫٣٤ AED", "Списано 3 USD"), Currency.USD).single()
        val grouped = BankImport.candidates(listOf("Оплата ١٬٢٣٤ AED", "Списано 300 USD"), Currency.USD).single()
        assertEquals(BigDecimal("12.34"), decimal.counterpart?.amount)
        assertEquals(BigDecimal("1234"), grouped.counterpart?.amount)
    }

    @Test fun `separates purchases and never pairs maxima across operations`() {
        val result = BankImport.candidates(listOf(
            "Покупка 167 AED", "Списано 3 881 KZT", "Покупка 80 AED", "Списано 5 800 KZT"
        ), Currency.KZT)
        assertEquals(2, result.size)
        assertEquals(BigDecimal("167"), result[0].counterpart!!.amount)
        assertEquals(BigDecimal("3881"), result[0].onCard!!.amount)
        assertEquals(BigDecimal("80"), result[1].counterpart!!.amount)
        assertEquals(BigDecimal("5800"), result[1].onCard!!.amount)
        val ambiguous = BankImport.candidates(listOf("167 AED", "3881 KZT", "80 AED", "5800 KZT"), Currency.KZT).single()
        assertNull(ambiguous.counterpart)
        assertNull(ambiguous.onCard)
    }

    @Test fun `preserves currency precision and identifies refunds`() {
        val results = BankImport.candidates(listOf(
            "Покупка 1.250 KWD", "Списано 4.10 USD", "21.11.2026",
            "Возврат 1.250 KWD", "Зачислено 4.10 USD"
        ), Currency.USD)
        assertEquals(BankOperation.PURCHASE, results.first().operation)
        assertEquals(BigDecimal("1.250"), results.first().counterpart?.amount)
        assertEquals(LocalDate.of(2026, 11, 21), results.first().date)
        assertEquals(BankOperation.REFUND, results.last().operation)
    }

    @Test fun `explicit total already includes fee while a separate debit fee is added once`() {
        val separate = listOf("Пополнение", "Отправлено 15 000 RUB", "Комиссия 150 RUB", "Зачислено 80 900 KZT")
        for (lines in listOf(separate, separate + "Итого 15 150 RUB")) {
            val result = BankImport.candidates(lines, Currency.KZT).single()
            assertEquals(BigDecimal("15150"), result.counterpart?.amount)
            assertTrue(result.verifiedTotal)
        }
    }

    @Test fun `home currency payment stays a purchase`() {
        val result = BankImport.candidates(listOf("Покупка 1 000 RUB", "Списано 12 USD"), Currency.USD).single()
        assertEquals(BankOperation.PURCHASE, result.operation)
        assertEquals(Currency.RUB, result.counterpart?.currency)
    }
    @Test fun `confirmed debit with fee is never increased again`() {
        for (label in listOf("Списано с учётом комиссии", "Списано")) {
            val receipt = BankImport.candidates(
                listOf("Пополнение", "$label 10 100 RUB", "Комиссия 100 RUB", "Зачислено 100 USD"),
                Currency.USD,
            ).single()
            assertEquals(BigDecimal("10100"), receipt.counterpart?.amount)
        }
    }

    @Test fun `a declined or pending operation cannot be applied as a receipt`() {
        for (status in listOf("Операция отклонена", "В обработке", "Payment declined")) {
            val receipt = BankImport.candidates(
                listOf("Оплата", status, "Списано 75 USD", "5000 JPY"), Currency.USD,
            ).last()
            assertTrue(receipt.operation.blocked)
        }
        val statusBelowAmounts = BankImport.candidates(
            listOf("Payment 5000 JPY", "Debited 75 USD", "Payment declined"), Currency.USD,
        ).single()
        assertTrue(statusBelowAmounts.operation.blocked)
    }

    @Test fun `recognizes failure wording and associates repeated amounts with their operation`() {
        val purchase = listOf("Покупка 5 000 JPY", "Списано 75 USD")
        for (status in listOf("Оплата не проведена", "Операция не совершена", "Отказано", "Покупка отклонена 5 000 JPY")) {
            assertEquals(BankOperation.UNSUCCESSFUL, BankImport.candidates(purchase + status, Currency.USD).single().operation)
        }
        val different = BankImport.candidates(purchase + "Покупка отклонена 7 000 JPY", Currency.USD)
        assertEquals(listOf(BankOperation.PURCHASE, BankOperation.UNSUCCESSFUL), different.map { it.operation })
    }

    @Test fun dateHeadersAndYenNeedTheCorrectOperationAndCurrency() {
        val first = java.time.LocalDate.of(2026, 11, 12)
        val second = first.plusDays(2)
        val imports = BankImport.candidates(listOf(
            first.toString(), "Покупка 5 000 JPY", "Списано 32 USD",
            second.toString(), "Покупка 2 500 ¥", "Списано 18 USD",
        ), Currency.USD)
        assertEquals(2, imports.size)
        assertEquals(first, imports[0].date)
        assertEquals(Currency.JPY, imports[0].counterpart?.currency)
        assertEquals(second, imports[1].date)
        assertNull(imports[1].counterpart)
        assertEquals(java.math.BigDecimal("2500"), imports[1].ambiguousYen)
    }

    @Test fun `recognizes Cyrillic labels next to punctuation and Unicode spaces`() {
        val purchase = listOf("\u00A0ПОКУПКА: 5 000 JPY", "СПИСАНО 75 USD")
        assertEquals(BankOperation.PURCHASE, BankImport.candidates(purchase, Currency.USD).single().operation)

        val pending = BankImport.candidates(purchase + "Статус · В\u202FОБРАБОТКЕ", Currency.USD).single()
        assertEquals(BankOperation.UNSUCCESSFUL, pending.operation)

        val similar = BankImport.candidates(
            listOf("ОПЛАТА_1 5 000 JPY", "СПИСАНО 75 USD", "неотклонена"),
            Currency.USD,
        ).single()
        assertEquals(BankOperation.UNKNOWN, similar.operation)
    }
}
