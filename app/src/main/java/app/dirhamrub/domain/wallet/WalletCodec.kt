package app.dirhamrub.domain.wallet

import java.io.StringReader
import java.io.StringWriter
import java.math.BigDecimal
import java.time.LocalDate
import java.util.Properties

/**
 * Сохранение кошелька и курсов ЦБ в текст (формат java.util.Properties):
 * без сторонних библиотек, одинаково на Android и на JVM в тестах.
 * Числа — строками BigDecimal, даты — ISO. Испорченные записи пропускаются.
 */
object WalletCodec {
    /**
     * Отпечаток справочника валют. Курсы ЦБ разбираются только по валютам справочника, поэтому курсы,
     * сохранённые с другим справочником (до 1.11 — 14 валют), неполные: их показывают, но скачивают заново.
     */
    val RATES_TABLE: Int = tableOf(Currency.entries.map { it.code })

    fun tableOf(codes: List<String>): Int = codes.joinToString(",").hashCode()

    /** Курсы (или история курсов) сохранены с нынешним справочником валют. */
    fun isCurrentTable(text: String?): Boolean =
        !text.isNullOrBlank() && load(text)?.int(TABLE) == RATES_TABLE

    internal fun readTable(text: String?): Properties? = text?.takeIf(String::isNotBlank)?.let(::load)
    internal fun currentTable(table: Properties?): Boolean = table?.int(TABLE) == RATES_TABLE

    private const val TABLE = "table"

    fun encode(wallet: Wallet): String {
        val p = Properties()
        p["home"] = wallet.home.code
        p["spend"] = wallet.spend.code
        if (wallet.recent.isNotEmpty()) p["recent"] = wallet.recent.joinToString(",") { it.code }
        wallet.place?.let { p["place"] = it }
        wallet.selectedId?.let { p["selected"] = it }
        if (wallet.manualPaymentOrder) p["paymentOrder"] = "manual"
        p["cards"] = wallet.cards.size.toString()
        wallet.cards.forEachIndexed { i, c ->
            val k = "card.$i."
            p[k + "id"] = c.id
            p[k + "name"] = c.name
            p[k + "currency"] = c.currency.code
            p[k + "style"] = c.style.toString()
            c.customColor?.takeIf { it in 0..0xFFFFFF }?.let { p[k + "color"] = it.toString(16).padStart(6, '0') }
            if (c.material != CardMaterial.SATIN) p[k + "material"] = c.material.name
            p[k + "kind"] = c.kind.name
            if (c.unionPay) p[k + "unionpay"] = "1"
            c.network?.let { p[k + "network"] = it.name }
            c.transfer?.let { t -> putTransfer(p, k + "transfer.", t) }
            if (c.history.isNotEmpty()) {
                p[k + "history"] = c.history.size.toString()
                c.history.forEachIndexed { j, t -> putTransfer(p, k + "history.$j.", t) }
            }
            if (c.transferMode != TransferMode.LAST) p[k + "transferMode"] = c.transferMode.name
            p[k + "purchases"] = c.purchases.size.toString()
            c.purchases.forEachIndexed { j, r ->
                val pk = k + "purchase.$j."
                p[pk + "spend"] = r.spend.code
                p[pk + "paid"] = r.paid.toPlainString()
                p[pk + "price"] = r.price.toPlainString()
                p[pk + "date"] = r.date.toString()
                r.receiptId?.let { p[pk + "id"] = it }
            }
            p[k + "manual"] = c.manual.size.toString()
            c.manual.forEachIndexed { j, m ->
                val mk = k + "manual.$j."
                p[mk + "spend"] = m.spend.code
                p[mk + "home"] = m.home.code
                p[mk + "rate"] = m.homePerUnit.toPlainString()
                p[mk + "date"] = m.date.toString()
            }
        }
        return store(p)
    }

    fun decode(text: String?): Wallet? {
        if (text.isNullOrBlank()) return null
        val p = load(text) ?: return null
        val cards = (0 until (p.int("cards") ?: 0)).mapNotNull { i -> card(p, "card.$i.") }
        val spend = Currency.byCode(p.getProperty("spend")) ?: Currency.AED
        return Wallet(
            cards = cards,
            home = Currency.byCode(p.getProperty("home")) ?: Currency.RUB,
            spend = spend,
            selectedId = p.getProperty("selected")?.takeIf { id -> cards.any { it.id == id } },
            recent = p.getProperty("recent").orEmpty().split(',').mapNotNull { Currency.byCode(it.trim()) }.distinct().take(Wallet.RECENT),
            place = p.getProperty("place")?.takeIf { Countries.byIso(it)?.currency == spend },
            manualPaymentOrder = p.getProperty("paymentOrder") == "manual",
        )
    }

    fun encodeRates(rates: OfficialRates): String {
        val p = Properties()
        p[TABLE] = RATES_TABLE.toString()
        p["date"] = rates.date.toString()
        for ((c, v) in rates.rubPerUnit) p["rub." + c.code] = v.toPlainString()
        for ((c, v) in rates.previousRubPerUnit) p["previous." + c.code] = v.toPlainString()
        return store(p)
    }

    fun decodeRates(text: String?): OfficialRates? = ratesFrom(readTable(text))

    internal fun ratesFrom(table: Properties?): OfficialRates? {
        val p = table ?: return null
        val date = p.date("date") ?: return null
        fun readRates(prefix: String) = buildMap {
            for (name in p.stringPropertyNames()) {
                if (!name.startsWith(prefix)) continue
                val currency = Currency.byCode(name.removePrefix(prefix)) ?: continue
                p.decimal(name)?.let { put(currency, it) }
            }
        }
        val current = readRates("rub.")
        return if (current.isEmpty()) null else OfficialRates(date, current, previousRubPerUnit = readRates("previous."))
    }

    private fun card(p: Properties, k: String): BankCard? {
        val id = p.getProperty(k + "id") ?: return null
        val currency = Currency.byCode(p.getProperty(k + "currency")) ?: return null
        val transfer = transfer(p, k + "transfer.")
        val history = (0 until (p.int(k + "history") ?: 0)).mapNotNull { j -> transfer(p, k + "history.$j.") }
        val purchases = (0 until (p.int(k + "purchases") ?: 0)).mapNotNull { j ->
            val pk = k + "purchase.$j."
            PurchaseReceipt(
                spend = Currency.byCode(p.getProperty(pk + "spend")) ?: return@mapNotNull null,
                paid = p.decimal(pk + "paid") ?: return@mapNotNull null,
                price = p.decimal(pk + "price") ?: return@mapNotNull null,
                date = p.date(pk + "date") ?: LocalDate.now(),
                receiptId = p.getProperty(pk + "id"),
            )
        }
        val manual = (0 until (p.int(k + "manual") ?: 0)).mapNotNull { j ->
            val mk = k + "manual.$j."
            ManualRate(
                spend = Currency.byCode(p.getProperty(mk + "spend")) ?: return@mapNotNull null,
                home = Currency.byCode(p.getProperty(mk + "home")) ?: return@mapNotNull null,
                homePerUnit = p.decimal(mk + "rate") ?: return@mapNotNull null,
                date = p.date(mk + "date") ?: LocalDate.now(),
            )
        }
        return BankCard(
            id = id,
            name = p.getProperty(k + "name").orEmpty(),
            currency = currency,
            style = p.int(k + "style") ?: 0,
            customColor = p.getProperty(k + "color")?.takeIf { it.matches(Regex("[0-9a-fA-F]{6}")) }?.toIntOrNull(16),
            material = CardMaterial.fromStorage(p.getProperty(k + "material")),
            transfer = transfer,
            purchases = purchases,
            manual = manual,
            kind = CardKind.entries.firstOrNull { it.name == p.getProperty(k + "kind") } ?: CardKind.CARD,
            unionPay = p.getProperty(k + "unionpay") == "1",
            network = CardNetwork.entries.firstOrNull { it.name == p.getProperty(k + "network") },
            history = history,
            transferMode = TransferMode.entries.firstOrNull { it.name == p.getProperty(k + "transferMode") } ?: TransferMode.LAST,
        )
    }

    private fun transfer(p: Properties, k: String): TransferReceipt? {
        val sent = p.decimal(k + "sent") ?: return null
        val got = p.decimal(k + "got") ?: return null
        return TransferReceipt(
            sent = sent,
            sentCurrency = Currency.byCode(p.getProperty(k + "sentCurrency")) ?: Currency.RUB,
            got = got,
            date = p.date(k + "date") ?: LocalDate.now(),
            boughtAt = p.decimal(k + "boughtAt"),
            boughtIn = Currency.byCode(p.getProperty(k + "boughtIn")),
            fromCard = p.getProperty(k + "fromCard")?.takeIf { it.isNotBlank() },
            sourceRateEstimated = p.getProperty(k + "sourceRateEstimated") == "1",
            receiptId = p.getProperty(k + "id"),
        )
    }

    private fun putTransfer(p: Properties, k: String, t: TransferReceipt) {
        p[k + "sent"] = t.sent.toPlainString()
        p[k + "sentCurrency"] = t.sentCurrency.code
        p[k + "got"] = t.got.toPlainString()
        p[k + "date"] = t.date.toString()
        t.fromCard?.let { p[k + "fromCard"] = it }
        t.receiptId?.let { p[k + "id"] = it }
        if (t.sourceRateEstimated) p[k + "sourceRateEstimated"] = "1"
        t.bought?.let { (rate, inCurrency) ->
            p[k + "boughtAt"] = rate.toPlainString()
            p[k + "boughtIn"] = inCurrency.code
        }
    }

    internal fun encodeTransfer(receipt: TransferReceipt): String =
        store(Properties().apply { putTransfer(this, "", receipt) })

    internal fun decodeTransfer(text: String): TransferReceipt? = load(text)?.let { transfer(it, "") }

    /** Курсы UnionPay: «CNY.LKR=0.02015521» — сколько валюты расчёта за 1 единицу валюты покупки. */
    fun encodeUnionPay(rates: UnionPayRates): String {
        val p = Properties()
        p[TABLE] = RATES_TABLE.toString()
        p["date"] = rates.date.toString()
        for ((base, row) in rates.rates) for ((trans, v) in row) p["${base.code}.${trans.code}"] = v.toPlainString()
        return store(p)
    }

    fun decodeUnionPay(text: String?): UnionPayRates? = unionPayFrom(readTable(text))

    internal fun unionPayFrom(table: Properties?): UnionPayRates? {
        val p = table ?: return null
        val date = p.date("date") ?: return null
        val out = HashMap<Currency, HashMap<Currency, BigDecimal>>()
        for (name in p.stringPropertyNames()) {
            val parts = name.split('.')
            if (parts.size != 2) continue
            val base = Currency.byCode(parts[0]) ?: continue
            val trans = Currency.byCode(parts[1]) ?: continue
            val v = p.decimal(name)?.takeIf(UnionPayParser::validRate) ?: continue
            out.getOrPut(base) { HashMap() }[trans] = v
        }
        return if (out.isEmpty()) null else UnionPayRates(date, out)
    }

    /** Курсы ЦБ на даты чеков: ключ — дата чека, значение — курсы, действовавшие на неё. */
    fun encodeHistory(history: Map<LocalDate, OfficialRates>): String {
        val p = Properties()
        p[TABLE] = RATES_TABLE.toString()
        for ((day, rates) in history) {
            p["$day.date"] = rates.date.toString()
            for ((c, v) in rates.rubPerUnit) p["$day.rub.${c.code}"] = v.toPlainString()
        }
        return store(p)
    }

    fun decodeHistory(text: String?): Map<LocalDate, OfficialRates> = historyFrom(readTable(text))

    internal fun historyFrom(table: Properties?): Map<LocalDate, OfficialRates> {
        val p = table ?: return emptyMap()
        val dates = HashMap<String, LocalDate>()
        val groups = HashMap<String, MutableMap<Currency, BigDecimal>>()
        for (name in p.stringPropertyNames()) {
            val separator = name.indexOf('.')
            if (separator < 0) continue
            val key = name.substring(0, separator)
            if (name.endsWith(".date") && name.length == separator + 5) {
                p.date(name)?.let { dates[key] = it }
            } else if (name.startsWith(".rub.", separator)) {
                val currency = Currency.byCode(name.substring(separator + 5)) ?: continue
                val value = p.decimal(name) ?: continue
                groups.getOrPut(key) { HashMap() }[currency] = value
            }
        }
        return dates.entries.mapNotNull { (key, date) ->
            val rates = groups[key] ?: return@mapNotNull null
            val day = runCatching { LocalDate.parse(key) }.getOrNull() ?: return@mapNotNull null
            day to OfficialRates(date, rates)
        }.toMap()
    }

    internal fun store(p: Properties): String = StringWriter().also { p.store(it, null) }.toString()

    internal fun load(text: String): Properties? =
        runCatching { Properties().apply { load(StringReader(text)) } }.getOrNull()

    private fun Properties.int(key: String): Int? = getProperty(key)?.toIntOrNull()
    private fun Properties.decimal(key: String): BigDecimal? = getProperty(key)?.toBigDecimalOrNull()
    private fun Properties.date(key: String): LocalDate? =
        getProperty(key)?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
}
