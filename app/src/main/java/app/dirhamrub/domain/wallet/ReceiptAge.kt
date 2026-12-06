package app.dirhamrub.domain.wallet

import java.math.BigDecimal
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/** Изменение курса ЦБ для валюты покупки и валюты карты с даты чека. */
data class PurchaseRateAlert(val card: BankCard, val purchase: PurchaseReceipt, val change: BigDecimal)

object ReceiptAge {
    private const val FUNDING_MIN_DAYS = 14L
    private val CHANGE_THRESHOLD = BigDecimal(2)

    private fun usedPurchase(card: BankCard, spend: Currency, home: Currency): PurchaseReceipt? {
        if (card.kind != CardKind.CARD || card.currency == spend || card.manualFor(spend, home) != null) return null
        return card.purchaseFor(spend)
    }

    fun purchaseDates(wallet: Wallet, now: OfficialRates): List<LocalDate> =
        wallet.cards.mapNotNull { card ->
            usedPurchase(card, wallet.spend, wallet.home)?.date?.takeIf {
                it < now.date && now.cross(wallet.spend, card.currency) != null &&
                    now.previousOn(it)?.cross(wallet.spend, card.currency) == null
            }
        }.distinct()

    fun purchaseAlerts(wallet: Wallet, now: OfficialRates?, history: Map<LocalDate, OfficialRates>): List<PurchaseRateAlert> {
        now ?: return emptyList()
        return wallet.cards.mapNotNull { card ->
            val purchase = usedPurchase(card, wallet.spend, wallet.home)
                ?.takeIf { it.date < now.date } ?: return@mapNotNull null
            val earlier = history[purchase.date]?.takeIf { it.cross(purchase.spend, card.currency) != null }
                ?: now.previousOn(purchase.date)
            val change = now.changeBeyond(earlier, purchase.spend, card.currency, CHANGE_THRESHOLD) ?: return@mapNotNull null
            PurchaseRateAlert(card, purchase, change)
        }
    }

    private fun oldFunding(card: BankCard, spend: Currency, home: Currency, today: LocalDate): TransferReceipt? {
        if (card.currency == home || card.manualFor(spend, home) != null) return null
        return card.effectiveTransfer?.takeIf { it.isValid && ChronoUnit.DAYS.between(it.date, today) >= FUNDING_MIN_DAYS }
    }

    fun fundingDate(card: BankCard, spend: Currency, home: Currency, today: LocalDate): LocalDate? =
        oldFunding(card, spend, home, today)?.date

    /** Сохраняет прежнюю проверку для пополнений, обменов и снятий. */
    fun staleFundingDate(
        card: BankCard,
        spend: Currency,
        home: Currency,
        today: LocalDate,
        now: OfficialRates?,
        history: Map<LocalDate, OfficialRates>,
    ): LocalDate? {
        val funding = oldFunding(card, spend, home, today) ?: return null
        val change = now?.trendPercent(history[funding.date], card.currency, funding.sentCurrency) ?: return null
        return funding.date.takeIf { change.abs() >= CHANGE_THRESHOLD }
    }
}
