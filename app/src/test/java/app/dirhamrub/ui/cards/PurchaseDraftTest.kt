package app.dirhamrub.ui.cards

import app.dirhamrub.domain.wallet.Currency
import app.dirhamrub.domain.wallet.PurchaseReceipt
import org.junit.Assert.*
import org.junit.Test
import java.math.BigDecimal
import java.time.LocalDate

class PurchaseDraftTest {
    @Test fun `unchanged receipts are reused and amount edits update the cached receipt`() {
        val today = LocalDate.now()
        val original = PurchaseReceipt(Currency.JPY, BigDecimal("10.00"), BigDecimal("500"), today, "saved")
        val draft = PurchaseDraft(0, original.spend, "10", "500", today, "saved")
        assertSame(original, draft.receiptFor(original))
        draft.price = "550"
        assertEquals(BigDecimal("550"), draft.receiptFor(original)?.price)
        assertFalse(draft.hasInvalidAmounts)
        draft.date = today.minusDays(1)
        assertEquals(today.minusDays(1), draft.receiptFor(original)?.date)
        draft.price = "0,"
        assertTrue(draft.hasInvalidAmounts)
        assertNull(draft.receiptFor(original))
        draft.price = ""
        assertTrue(draft.hasInvalidAmounts)
        draft.paid = ""
        assertFalse(draft.hasInvalidAmounts)
    }

    @Test fun `legacy receipts keep original precision when attaching the draft identity`() {
        val date = LocalDate.now()
        val original = PurchaseReceipt(Currency.KZT, BigDecimal("1.23400"), BigDecimal("500.00"), date)
        val draft = PurchaseDraft(0, original.spend, "1,234", "500", date, "stable")
        assertEquals(original.copy(receiptId = "stable"), draft.receiptFor(original))
    }
}
