package app.dirhamrub.domain.wallet

import app.dirhamrub.domain.MC
import java.math.BigDecimal
import java.time.LocalDate

/**
 * Курсы платёжной системы UnionPay на дату [date]: сколько единиц валюты расчёта стоит 1 единица
 * валюты покупки. UnionPay публикует их по будним дням (в выходные действует пятничный курс)
 * для ~160 валют покупки и 15 валют расчёта. Комиссии банка-эмитента в курс не входят.
 */
data class UnionPayRates(
    val date: LocalDate,
    /** Валюта расчёта → (валюта покупки → единиц валюты расчёта за 1 единицу покупки). */
    val rates: Map<Currency, Map<Currency, BigDecimal>>,
) {
    /** Сколько [base] стоит 1 [trans] по курсу UnionPay; null, если такой пары нет. */
    fun rate(trans: Currency, base: Currency): BigDecimal? =
        if (trans == base) BigDecimal.ONE else rates[base]?.get(trans)?.takeIf { it.signum() > 0 }

    /** Прямой курс, обратная котировка или кросс по общей опубликованной базе. */
    fun cardRate(spend: Currency, card: Currency): BigDecimal? {
        rate(spend, card)?.let { return it }
        rate(card, spend)?.let { return BigDecimal.ONE.divide(it, MC) }
        val base = rates.keys.sortedBy { it.code }.firstOrNull { rate(spend, it) != null && rate(card, it) != null }
            ?: return null
        return rate(spend, base)!!.divide(rate(card, base)!!, MC)
    }
}

/**
 * Разбор файла курсов UnionPay (`m.unionpayintl.com/jfimg/ГГГГММДД.json`, его загружает их страница курсов):
 * `{"exchangeRateJson":[{"transCur":"AED","baseCur":"CNY","rateData":1.826},…],"curDate":"2026-11-06"}`.
 * Валюты, которых нет в справочнике, пропускаются.
 */
object UnionPayParser {
    private val date = Regex(""""curDate"\s*:\s*"(\d{4})-(\d{2})-(\d{2})"""")
    // Фигурные скобки экранированы везде: регулярные выражения Android (ICU) строже JVM — `\{[^{}]*}` там не компилируется.
    private val item = Regex("""\{[^\{\}]*\}""")
    private val trans = Regex(""""transCur"\s*:\s*"([A-Z]{3})"""")
    private val base = Regex(""""baseCur"\s*:\s*"([A-Z]{3})"""")
    private const val decimal = """(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][-+]?[0-9]+)?"""
    private val rate = Regex(""""rateData"\s*:\s*(?:"($decimal)"|($decimal))\s*(?=[},])""")

    fun parse(json: String): UnionPayRates? {
        val d = date.find(json) ?: return null
        val day = runCatching {
            LocalDate.of(d.groupValues[1].toInt(), d.groupValues[2].toInt(), d.groupValues[3].toInt())
        }.getOrNull() ?: return null
        val out = HashMap<Currency, HashMap<Currency, BigDecimal>>()
        if (!json.trim().let { it.startsWith('{') && it.endsWith('}') } ||
            !Regex(""""exchangeRateJson"\s*:\s*\[""").containsMatchIn(json)) return null
        for (m in item.findAll(json)) {
            val body = m.value
            val t = trans.find(body)?.groupValues?.get(1)?.let(Currency::byCode) ?: continue
            val b = base.find(body)?.groupValues?.get(1)?.let(Currency::byCode) ?: continue
            val r = rate.find(body)?.let { (it.groups[1] ?: it.groups[2])?.value?.toBigDecimalOrNull() } ?: return null
            if (!validRate(r)) return null
            if (t != b) out.getOrPut(b) { HashMap() }[t] = r
        }
        return if (out.isEmpty()) null else UnionPayRates(day, out)
    }

    internal fun validRate(rate: BigDecimal): Boolean =
        rate.precision() <= 24 && rate.scale() in -8..20 && rate >= minimumRate && rate <= maximumRate

    private val minimumRate = BigDecimal("0.00000001")
    private val maximumRate = BigDecimal("100000000")
}
