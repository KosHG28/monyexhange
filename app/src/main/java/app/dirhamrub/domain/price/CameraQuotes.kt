package app.dirhamrub.domain.price

import app.dirhamrub.domain.wallet.BankCard
import app.dirhamrub.domain.wallet.Currency
import app.dirhamrub.domain.wallet.OfficialRates
import app.dirhamrub.domain.wallet.QuoteCache
import app.dirhamrub.domain.wallet.UnionPayRates
import app.dirhamrub.domain.wallet.Wallet
import app.dirhamrub.domain.wallet.WalletQuote
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap

/** The overlay, focus card and price sheet all quote the same printed currency. */
class CameraQuotes(
    val wallet: Wallet,
    private val reference: OfficialRates?,
    private val unionPay: UnionPayRates? = null,
    private val history: Map<LocalDate, OfficialRates> = emptyMap(),
    private val pricing: QuoteCache = QuoteCache(),
) {
    class Entry(val wallet: Wallet, val quote: WalletQuote) {
        val card: BankCard? = wallet.pick(quote.best?.card?.id)
        val selected = quote.of(card?.id)
        val homePerUnit = selected?.homePerUnit ?: quote.official
        val isBest = selected != null && quote.quotes.size > 1 && quote.best?.card?.id == selected.card.id
    }

    private val entries = ConcurrentHashMap<Currency, Entry>()

    operator fun get(currency: Currency): Entry = entries.computeIfAbsent(currency) {
        val current = if (wallet.spend == it) wallet else wallet.copy(spend = it, place = null)
        Entry(current, pricing.quote(current, reference, unionPay, history))
    }
}
