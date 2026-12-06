package app.dirhamrub.domain.wallet

import app.dirhamrub.domain.MC
import java.math.BigDecimal
import java.time.LocalDate

/** Откуда взят курс карты — чтобы честно подписать его в интерфейсе. */
enum class RateBasis {
    /** Задан вручную. */
    MANUAL,

    /** Оба шага — пополнение и покупка — посчитаны по чекам (или валюты совпадают). */
    RECEIPTS,

    /** Покупки в этой валюте не было: курс ЦБ плюс наценка карты, измеренная по её чекам. */
    ESTIMATE,

    /** Чеков нет: чистый курс ЦБ. */
    OFFICIAL,

    /**
     * Покупка оценена по курсам UnionPay в валюту карты, пополнение известно точно.
     * Комиссия банка за покупку может изменить итог.
     */
    UNIONPAY,
}

/** Курс оценочный — перед суммой «≈». */
val RateBasis.approximate: Boolean get() = this == RateBasis.ESTIMATE || this == RateBasis.UNIONPAY

/**
 * Цена 1 единицы валюты трат при оплате картой.
 * [homePerUnit] — в итоговой валюте, [cardPerUnit] — сколько спишут с карты;
 * [vsOfficial] — разница с курсом ЦБ в процентах (+3,1 — дороже ЦБ на 3,1 %);
 * [viaUnionPay] — у ЦБ нет курса пары, вместо него справочный курс UnionPay (подписи «к UnionPay»).
 */
data class CardQuote(
    val card: BankCard,
    val homePerUnit: BigDecimal,
    val cardPerUnit: BigDecimal,
    val basis: RateBasis,
    val vsOfficial: BigDecimal?,
    val viaUnionPay: Boolean = false,
)

/** Выбранная карта [selected] против самой дешёвой из остальных [other]. */
data class CardComparison(val selected: CardQuote, val other: CardQuote) {
    /** Выбранная не дороже остальных. */
    val selectedIsBest: Boolean get() = selected.homePerUnit <= other.homePerUnit

    /** Насколько выгодная из двух дешевле, в процентах от цены дорогой. */
    val percent: BigDecimal
        get() {
            val high = selected.homePerUnit.max(other.homePerUnit)
            if (high.signum() == 0) return BigDecimal.ZERO
            return selected.homePerUnit.subtract(other.homePerUnit, MC).abs().divide(high, MC).multiply(HUNDRED, MC)
        }

    /** Оба курса измерены по чекам или заданы вручную — разница не оценочная. */
    val isExact: Boolean get() = selected.basis.isExact && other.basis.isExact

    /** Разница в итоговой валюте на покупку [amount] в валюте трат (≥ 0). */
    fun difference(amount: BigDecimal): BigDecimal =
        amount.multiply(selected.homePerUnit.subtract(other.homePerUnit, MC).abs(), MC)
}

private val RateBasis.isExact: Boolean get() = this == RateBasis.RECEIPTS || this == RateBasis.MANUAL

/** Результат сравнения карт на одной сумме. */
data class WalletQuote(
    val quotes: List<CardQuote>,
    /** Официальный курс: 1 единица валюты трат в итоговой валюте. */
    val official: BigDecimal?,
    /** [official] — не курс ЦБ, а справочный курс UnionPay (у ЦБ этой валюты нет). */
    val viaUnionPay: Boolean = false,
) {
    val best: CardQuote? by lazy(LazyThreadSafetyMode.PUBLICATION) { quotes.minByOrNull { it.homePerUnit } }
    private val byId by lazy(LazyThreadSafetyMode.PUBLICATION) { quotes.associateBy { it.card.id } }

    fun of(id: String?): CardQuote? = id?.let(byId::get)

    /** Выбранная карта против самой дешёвой из остальных; null, если карта одна или не выбрана. */
    fun compare(selectedId: String?): CardComparison? {
        val selected = of(selectedId) ?: return null
        var other: CardQuote? = null
        for (quote in quotes) {
            if (quote.card.id != selected.card.id && (other == null || quote.homePerUnit < other.homePerUnit)) other = quote
        }
        return other?.let { CardComparison(selected, it) }
    }

    /** Экономия лучшей карты против следующей по цене, в процентах; null, если карта одна. */
    val bestSavingsPercent: BigDecimal?
        get() {
            val sorted = quotes.map { it.homePerUnit }.sorted()
            if (sorted.size < 2 || sorted[1].signum() == 0) return null
            return sorted[1].subtract(sorted[0], MC).divide(sorted[1], MC).multiply(HUNDRED, MC)
        }
}

private val HUNDRED = BigDecimal(100)

/**
 * Считает реальный курс каждой карты.
 *
 * 1 единица валюты трат в итоговой валюте = (валюта карты за 1 единицу трат) × (итоговая валюта за 1 единицу карты).
 * - Итоговая за единицу карты: 1, если валюты совпадают; иначе по чеку пополнения
 *   (отправленная валюта приводится к итоговой по курсу ЦБ); без чека — по курсу ЦБ.
 * - Валюта карты за единицу трат: 1, если совпадают; иначе по последнему чеку покупки в этой валюте;
 *   у карты UnionPay без такого чека — по прямому или кросс-курсу UnionPay в валюту карты;
 *   иначе — курс ЦБ с наценкой карты (средняя наценка её чеков покупок к курсу ЦБ).
 *
 * [official] — курсы ЦБ или справочные ([OfficialRates.withUnionPay]); [unionPay] — курсы UnionPay.
 */
object RateEngine {

    fun quote(
        card: BankCard,
        spend: Currency,
        home: Currency,
        official: OfficialRates?,
        unionPay: UnionPayRates? = null,
        /** Все карты кошелька: наличные из банкомата считаются по курсу карты, с которой их сняли. */
        cards: List<BankCard> = emptyList(),
        history: Map<LocalDate, OfficialRates> = emptyMap(),
    ): CardQuote? {
        // Наличными платят только в их валюте: дирхамами в Армении не заплатить — ни курса, ни чека.
        if (!card.canPay(spend)) return null
        val manual = card.manualFor(spend, home)
        val homePerCard = homePerCard(card, home, official, cards)
        val (cardPerSpend, spendBasis) = cardPerSpend(card, spend, official, unionPay, history) ?: (null to RateBasis.OFFICIAL)
        val officialRate = referenceRate(spend, home, official)
        val via = official?.viaUnionPay(spend, home) == true

        if (manual != null) {
            val cardPer = cardPerSpend
                ?: homePerCard?.first?.takeIf { it.signum() > 0 }?.let { manual.homePerUnit.divide(it, MC) }
                ?: BigDecimal.ZERO
            return CardQuote(card, manual.homePerUnit, cardPer, RateBasis.MANUAL, percent(manual.homePerUnit, officialRate), via)
        }
        val (homePer, homeBasis) = homePerCard ?: return null
        cardPerSpend ?: return null
        val value = cardPerSpend.multiply(homePer, MC)
        val basis = when {
            spendBasis == RateBasis.RECEIPTS && homeBasis == RateBasis.RECEIPTS -> RateBasis.RECEIPTS
            spendBasis == RateBasis.OFFICIAL && homeBasis == RateBasis.OFFICIAL -> RateBasis.OFFICIAL
            spendBasis == RateBasis.UNIONPAY && homeBasis == RateBasis.RECEIPTS -> RateBasis.UNIONPAY
            else -> RateBasis.ESTIMATE
        }
        return CardQuote(card, value, cardPerSpend, basis, percent(value, officialRate), via)
    }

    private fun referenceRate(spend: Currency, home: Currency, official: OfficialRates?): BigDecimal? =
        if (spend == home) BigDecimal.ONE else official?.cross(spend, home)

    fun quoteAll(
        wallet: Wallet, official: OfficialRates?, unionPay: UnionPayRates? = null,
        history: Map<LocalDate, OfficialRates> = emptyMap(),
    ): WalletQuote = WalletQuote(
        quotes = wallet.cards.mapNotNull { quote(it, wallet.spend, wallet.home, official, unionPay, wallet.cards, history) },
        official = referenceRate(wallet.spend, wallet.home, official),
        viaUnionPay = official?.viaUnionPay(wallet.spend, wallet.home) == true,
    )

    /** Наценка карты к курсу ЦБ по её чекам покупок (0,031 — на 3,1 % дороже); null без данных. */
    fun markup(card: BankCard, official: OfficialRates?, history: Map<LocalDate, OfficialRates> = emptyMap()): BigDecimal? {
        val ratios = card.purchases.filter { it.isValid && it.spend != card.currency }.mapNotNull { p ->
            val reference = history[p.date] ?: official?.takeIf { it.date == p.date } ?: return@mapNotNull null
            val ref = reference.cross(p.spend, card.currency) ?: return@mapNotNull null
            if (ref.signum() == 0) null else p.paid.divide(p.price, MC).divide(ref, MC).subtract(BigDecimal.ONE, MC)
        }
        if (ratios.isEmpty()) return null
        return ratios.fold(BigDecimal.ZERO) { acc, r -> acc.add(r, MC) }.divide(BigDecimal(ratios.size), MC)
    }

    /**
     * Итоговая валюта за единицу карты [card] (у наличных — за единицу наличных): по чеку пополнения
     * (обмена, снятия), иначе по ЦБ. Для наличных из банкомата — ещё и курс карты, с которой сняли.
     */
    fun cardToHome(card: BankCard, home: Currency, official: OfficialRates?, cards: List<BankCard> = emptyList()): Pair<BigDecimal, RateBasis>? =
        homePerCard(card, home, official, cards)

    private fun homePerCard(
        card: BankCard,
        home: Currency,
        official: OfficialRates?,
        cards: List<BankCard> = emptyList(),
    ): Pair<BigDecimal, RateBasis>? {
        if (card.currency == home) return BigDecimal.ONE to RateBasis.RECEIPTS
        val newest = card.latestTransfer
        if (card.kind == CardKind.CASH && newest?.fromCard != null && card.transferMode == TransferMode.AVERAGE) {
            val withdrawals = card.transfersMatching(newest)
            if (withdrawals.size > 1) {
                var totalCost = BigDecimal.ZERO
                var received = BigDecimal.ZERO
                var exact = true
                for (withdrawal in withdrawals) {
                    val (unitCost, basis) = transferToHome(withdrawal, home, official, cards) ?: return null
                    totalCost = totalCost.add(unitCost.multiply(withdrawal.got, MC), MC)
                    received = received.add(withdrawal.got)
                    exact = exact && basis == RateBasis.RECEIPTS
                }
                return totalCost.divide(received, MC) to if (exact) RateBasis.RECEIPTS else RateBasis.ESTIMATE
            }
        }
        val transfer = card.effectiveTransfer
        if (transfer != null) return transferToHome(transfer, home, official, cards)
        val rate = official?.cross(card.currency, home) ?: return null
        return rate to RateBasis.OFFICIAL
    }

    private fun transferToHome(
        t: TransferReceipt,
        home: Currency,
        official: OfficialRates?,
        cards: List<BankCard>,
    ): Pair<BigDecimal, RateBasis>? {
        val sentPerCard = t.sent.divide(t.got, MC)
        // Наличные из банкомата: списали с карты — дальше по курсу этой карты (без цепочек глубже).
        val source = t.fromCard?.let { id -> cards.firstOrNull { it.id == id && it.kind == CardKind.CARD } }
        if (source != null && source.currency == t.sentCurrency && t.bought == null) {
            val (leg, legBasis) = homePerCard(source, home, official) ?: return null
            return sentPerCard.multiply(leg, MC) to (if (legBasis == RateBasis.RECEIPTS) RateBasis.RECEIPTS else RateBasis.ESTIMATE)
        }
        if (t.sentCurrency == home) return sentPerCard to RateBasis.RECEIPTS
        // Отдавали не итоговую валюту (100 $ в драмы): почём её купили — тоже по чеку, иначе по ЦБ.
        val bought = t.bought
        if (bought != null) {
            val (rate, inCurrency) = bought
            if (inCurrency == home) return sentPerCard.multiply(rate, MC) to
                (if (t.sourceRateEstimated) RateBasis.ESTIMATE else RateBasis.RECEIPTS)
            val toHome = official?.cross(inCurrency, home) ?: return null
            return sentPerCard.multiply(rate, MC).multiply(toHome, MC) to RateBasis.ESTIMATE
        }
        val toHome = official?.cross(t.sentCurrency, home) ?: return null
        return sentPerCard.multiply(toHome, MC) to RateBasis.ESTIMATE
    }

    private fun cardPerSpend(
        card: BankCard,
        spend: Currency,
        official: OfficialRates?,
        unionPay: UnionPayRates?,
        history: Map<LocalDate, OfficialRates>,
    ): Pair<BigDecimal, RateBasis>? {
        if (card.currency == spend) return BigDecimal.ONE to RateBasis.RECEIPTS
        val p = card.purchaseFor(spend)
        if (p != null) return p.paid.divide(p.price, MC) to RateBasis.RECEIPTS
        if (card.unionPay && card.kind == CardKind.CARD) {
            unionPay?.cardRate(spend, card.currency)?.let { return it to RateBasis.UNIONPAY }
        }
        return byOfficial(card, spend, official, history)
    }

    /** Без чека: курс ЦБ (или справочный) с наценкой карты по её чекам. */
    private fun byOfficial(
        card: BankCard, spend: Currency, official: OfficialRates?, history: Map<LocalDate, OfficialRates>,
    ): Pair<BigDecimal, RateBasis>? {
        val o = official?.cross(spend, card.currency) ?: return null
        val m = markup(card, official, history) ?: return o to RateBasis.OFFICIAL
        return o.multiply(BigDecimal.ONE.add(m, MC), MC) to RateBasis.ESTIMATE
    }

    private fun percent(value: BigDecimal, official: BigDecimal?): BigDecimal? {
        if (official == null || official.signum() == 0) return null
        return value.divide(official, MC).subtract(BigDecimal.ONE, MC).multiply(HUNDRED, MC)
    }
}
