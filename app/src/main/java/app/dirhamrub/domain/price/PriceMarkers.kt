package app.dirhamrub.domain.price

import app.dirhamrub.domain.normalizeOcrNumbers
import app.dirhamrub.domain.wallet.Currency
import app.dirhamrub.domain.wallet.sign
import java.util.Locale

/** Literal local names in addition to the ISO code and both signs in the wallet catalogue. */
private val LOCAL: Map<String, List<String>> = mapOf(
    "RUB" to listOf("РУБ", "РУБЛЬ", "РУБЛЯ", "РУБЛЕЙ", "Р", "RUR"),
    "AED" to listOf("DHS", "DH", "DIRHAM", "DIRHAMS", "دإ", "د. إ", "درهم"),
    "KZT" to listOf("TENGE", "TG", "TF", "TR", "T", "ТГ", "ТЕНГЕ"),
    "TRY" to listOf("TL", "YTL"), "THB" to listOf("BAHT", "BHT", "บาท"),
    "USD" to listOf("US$", "US"), "EUR" to listOf("EURO", "EUROS", "ЕВРО"),
    "CNY" to listOf("RMB", "YUAN", "CN¥", "CN￥", "￥", "元", "人民币"),
    "GEL" to listOf("LARI", "ლ", "ლარი"), "AMD" to listOf("DRAM", "դր", "դրամ"),
    "VND" to listOf("VNĐ", "DONG", "ĐỒNG", "Đ", "D"), "UZS" to listOf("SO'M", "SO’M", "СЎМ", "SUM"),
    "BYN" to listOf("БЕЛ. РУБ"),
    "XOF" to listOf("FCFA", "F CFA", "CFA"), "XAF" to listOf("F CFA", "CFA"), "XPF" to listOf("CFP"),
    "IDR" to listOf("RP"), "INR" to listOf("RS", "₹", "रु"), "LKR" to listOf("RS", "SLRS"), "PKR" to listOf("RS"),
    "NPR" to listOf("RS", "NRS"), "MUR" to listOf("RS"), "SCR" to listOf("SR"), "MVR" to listOf("RF", "MRF"),
    "MYR" to listOf("RM"), "PHP" to listOf("₱"), "MXN" to listOf("MN", "$"), "MAD" to listOf("DH", "DHS", "درهم", "DIRHAM", "DIRHAMS"),
    "EGP" to listOf("LE", "L.E", "E£", "£E"), "JPY" to listOf("YEN", "JP¥", "JP￥", "¥", "￥", "円"), "KRW" to listOf("WON", "₩", "원"),
    "GBP" to listOf("£"), "CHF" to listOf("FR", "SFR"), "CZK" to listOf("KČ", "KC"), "PLN" to listOf("ZŁ", "ZL"),
    "HUF" to listOf("FT"), "SEK" to listOf("KR"), "NOK" to listOf("KR"), "DKK" to listOf("KR"), "ISK" to listOf("KR"),
    "RSD" to listOf("DIN", "дин"), "BAM" to listOf("KM"), "MKD" to listOf("DEN", "ден"), "ALL" to listOf("LEK"),
    "TND" to listOf("DT"), "JOD" to listOf("JD"), "ILS" to listOf("NIS", "₪"), "SAR" to listOf("SR", "⃁", "ريال"),
    "QAR" to listOf("QR"), "OMR" to listOf("RO"), "KWD" to listOf("KD"), "BHD" to listOf("BD"),
    "HKD" to listOf("HK$", "$"), "SGD" to listOf("S$", "$"), "TWD" to listOf("NT$", "NT"), "AUD" to listOf("A$", "$"),
    "NZD" to listOf("NZ$", "$"), "CAD" to listOf("C$", "CA$", "$"), "BRL" to listOf("R$"), "ARS" to listOf("$"),
    "CLP" to listOf("$"), "COP" to listOf("$"), "PEN" to listOf("S/"), "KHR" to listOf("៛", "RIEL", "RIELS"),
    "LAK" to listOf("₭", "KIP"), "MMK" to listOf("KS", "KYAT", "KYATS"), "MNT" to listOf("₮"), "AZN" to listOf("₼", "MAN"),
    "TJS" to listOf("SM", "смн"), "TMT" to listOf("MANAT"), "UAH" to listOf("₴", "грн"), "MDL" to listOf("LEI"),
    "RON" to listOf("LEI"), "TZS" to listOf("TSH"), "KES" to listOf("KSH"), "ZAR" to listOf("R"),
    "DOP" to listOf("RD$", "$"), "CUP" to listOf("$"), "NGN" to listOf("₦"), "GHS" to listOf("GH₵", "₵"),
    "LBP" to listOf("LL", "L.L"), "BDT" to listOf("TK", "৳"), "IRR" to listOf("RIAL", "RIALS", "﷼"),
)

/** One character per input character so the position of the amount within a word is preserved. */
internal fun String.normalizePriceText(): String {
    val number = normalizeOcrNumbers()
    if (number.none { it in '！'..'～' || it in "\u200e\u200f\u061c’' " }) return number
    return buildString(number.length) {
        for ((i, c) in number.withIndex()) append(when {
            c in '！'..'～' -> c - 0xfee0
            c in "\u200e\u200f\u061c" -> ' '
            c in "’' " && i > 0 && i < number.lastIndex && number[i - 1].isDigit() &&
                number[i + 1].isDigit() -> '\u00a0'
            else -> c
        })
    }
}

private fun key(mark: String) = mark.trimEnd('.').replace('\u00a0', ' ').uppercase(Locale.ROOT)

private val currencyMarks = Currency.entries.associateWith { c ->
    val marks = (listOf(c.code, c.symbol, c.sign) + LOCAL[c.code].orEmpty()).map(::key)
    // OCR often puts the symbol in a separate word, for instance "HK $ 45".
    val separated = marks.filter { it.length > 1 && it.last() in "$¥￥£₵" && it.first().isLetter() }
        .map { it.dropLast(1) + " " + it.last() }
    (marks + separated).distinct()
}

private val markers = buildMap<String, Set<Currency>> {
    for ((currency, marks) in currencyMarks) for (mark in marks) {
        put(mark, get(mark).orEmpty() + currency)
    }
}

private fun markerRegex(marks: Collection<String>): Regex {
    val options = marks.sortedByDescending { it.length }.joinToString("|") { mark ->
        val start = if (mark.first().isLetter() && mark !in ideograms) "(?<!\\p{L})" else ""
        val end = if (mark.last().isLetter() && mark !in ideograms) "(?!\\p{L})" else ""
        val literal = mark.split(' ').joinToString("[\\s\\u00a0]") { Regex.escape(it) }
        start + literal + end
    }
    return Regex("(?:$options)\\.?", RegexOption.IGNORE_CASE)
}

private val ideograms = setOf("円", "元", "원")

internal fun priceMarkerPattern(currency: Currency) = markerRegex(currencyMarks.getValue(currency))

// Plain words (including every ISO code) use one lookup, not a scan of all currencies per OCR word.
private val compoundMarkers = markerRegex(markers.keys.filter { it in ideograms || !it.all(Char::isLetter) })
private val wordMarker = Regex("""\p{L}+\.?""")
private val ambiguousLetters = setOf("T", "TR", "TF", "P", "K", "L", "G", "D", "E", "M", "Р", "Q", "US")

internal fun isPriceMarker(text: String): Boolean {
    if (text.any(Char::isDigit)) return false
    val name = key(text.trim())
    return name in markers && name !in ambiguousLetters
}

internal data class PriceMarker(val range: IntRange, val options: Set<Currency>)

internal fun adjacentMarkers(source: String, spend: Currency): List<PriceMarker> {
    if (source.none(Char::isDigit)) return emptyList()
    val line = source.normalizePriceText()
    val matches = mutableListOf<PriceMarker>()
    fun collect(pattern: Regex) {
        for (m in pattern.findAll(line)) {
            val name = key(m.value)
            val currencies = markers[name] ?: continue
            if (matches.any { it.range.first <= m.range.last && m.range.first <= it.range.last }) continue
            val left = line.substring(0, m.range.first).trimEnd().lastOrNull()
            val right = line.substring(m.range.last + 1).trimStart().firstOrNull()
            if (left?.isDigit() != true && right?.isDigit() != true) {
                // In "CAD $19" the ISO code touches the sign rather than the number.
                val code = Currency.byCode(name) ?: continue
                if (matches.none { other ->
                        code in other.options && other.range.first > m.range.last &&
                            line.substring(m.range.last + 1, other.range.first).isBlank()
                    }) continue
            }
            // "M 40" on a clothing tag and "500 g" on a package are not foreign prices.
            val options = if (name in ambiguousLetters) {
                if (spend !in currencies) continue
                setOf(spend)
            } else currencies
            matches += PriceMarker(m.range, options)
        }
    }
    collect(compoundMarkers)
    collect(wordMarker)
    return matches.sortedBy { it.range.first }
}
