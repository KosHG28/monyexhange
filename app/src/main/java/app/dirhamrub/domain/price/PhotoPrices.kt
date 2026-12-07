package app.dirhamrub.domain.price

import app.dirhamrub.domain.wallet.Currency
import app.dirhamrub.domain.wallet.ReceiptScanner
import app.dirhamrub.domain.wallet.sign
import java.util.Locale

data class PhotoPrice(
    val candidate: PriceCandidate,
    val currency: Currency,
    val needsReview: Boolean,
    val needsCurrencyChoice: Boolean = false,
)

private val priceMarkers = buildMap<String, Set<Currency>> {
    fun add(mark: String, currency: Currency) {
        val key = mark.uppercase(Locale.ROOT)
        put(key, get(key).orEmpty() + currency)
    }
    for (currency in Currency.entries) {
        add(currency.code, currency)
        for (mark in listOf(currency.symbol, currency.sign)) {
            if (mark.any { !it.isLetter() }) add(mark, currency)
        }
    }
    for (mark in listOf("¥", "￥")) {
        add(mark, Currency.CNY)
        add(mark, Currency.JPY)
    }
    add("円", Currency.JPY)
}

private val markerPattern = Regex(
    "(?iu)(?<!\\p{L})(?:" +
        priceMarkers.keys.sortedByDescending { it.length }.joinToString("|", transform = Regex::escape) +
        ")(?!\\p{L})",
)

private fun adjacentMarkers(line: String) = markerPattern.findAll(line).filter { match ->
    val before = line.substring(0, match.range.first).trimEnd()
    val after = line.substring(match.range.last + 1).trimStart()
    before.lastOrNull()?.isDigit() == true || after.firstOrNull()?.isDigit() == true
}

private fun priceCurrencies(line: String, spend: Currency): Set<Currency> {
    val matches = adjacentMarkers(line).mapNotNull { priceMarkers[it.value.uppercase(Locale.ROOT)] }.toList()
    val explicit = matches.mapNotNull { it.singleOrNull() }.toSet()
    return matches.flatMap { options ->
        val currency = options.singleOrNull() ?: options.intersect(explicit).singleOrNull() ?: spend.takeIf { it in options }
        if (currency == null) options else setOf(currency)
    }.toSet()
}

/** OCR can put a short currency marker on its own row above or below the amount. */
private fun OcrBlock.attachCurrencyMarkers(): List<OcrLine> {
    val additions = mutableMapOf<Int, List<OcrWord>>()
    val consumed = HashSet<Int>()
    for ((index, marker) in lines.withIndex()) {
        val label = marker.words.singleOrNull() ?: continue
        if (label.text.trim().uppercase(Locale.ROOT) !in priceMarkers) continue
        val adjacent = listOf(index - 1, index + 1).filter { other ->
            lines.getOrNull(other)?.words?.any { word ->
                val amount = word.box
                val mark = label.box
                word.text.any(Char::isDigit) && amount.gap(mark) <= maxOf(amount.height, mark.height) * 1.2f &&
                    minOf(amount.right, mark.right) > maxOf(amount.left, mark.left)
            } == true
        }.singleOrNull() ?: continue
        val words = additions[adjacent] ?: lines[adjacent].words
        additions[adjacent] = if (adjacent > index) marker.words + words else words + marker.words
        consumed += index
    }
    if (consumed.isEmpty()) return lines
    return lines.mapIndexedNotNull { index, line ->
        if (index in consumed) null else additions[index]?.let { line.copy(words = it) } ?: line
    }
}

/** The live tracker prices all of its candidates in [spend], so foreign amounts go through photo review. */
fun livePriceBlocks(blocks: List<OcrBlock>, spend: Currency): List<OcrBlock> =
    blocks.flatMap { block ->
        val segments = mutableListOf<OcrBlock>()
        val lines = mutableListOf<OcrLine>()
        for (line in block.attachCurrencyMarkers()) {
            if (priceCurrencies(line.text, spend).any { it != spend }) {
                if (lines.isNotEmpty()) segments.add(OcrBlock(lines.toList()))
                lines.clear()
            } else {
                lines.add(line)
            }
        }
        if (lines.isNotEmpty()) segments.add(OcrBlock(lines))
        segments
    }

private val photoAmount = Regex("""\p{Nd}+(?:(?:[.,٫٬\u00A0\u202F]\p{Nd}+)|(?: \p{Nd}{3}(?!\p{Nd})))*""")

/** Split only when every amount can be paired with exactly one printed marker. */
private fun OcrLine.splitCurrencyAmounts(spend: Currency): List<OcrLine> {
    val source = text
    val markers = adjacentMarkers(source).toList()
    if (markers.size < 2) return emptyList()
    val postfix = source.take(markers.first().range.first).any(Char::isDigit)
    val boundaries = listOf(0) + if (postfix) {
        markers.dropLast(1).map { it.range.last + 1 } + source.length
    } else {
        markers.drop(1).map { it.range.first } + source.length
    }
    return boundaries.zipWithNext().map { (start, end) ->
        val text = source.substring(start, end)
        if (priceCurrencies(text, spend).size != 1 || photoAmount.findAll(text).count() != 1) return emptyList()
        var offset = 0
        val slice = words.mapNotNull { word ->
            val from = (start - offset).coerceIn(0, word.text.length)
            val until = (end - offset).coerceIn(0, word.text.length)
            offset += word.text.length + 1
            if (from >= until) null else if (from == 0 && until == word.text.length) word
            else {
                val left = word.box.left + word.box.width * from / word.text.length
                val right = word.box.left + word.box.width * until / word.text.length
                word.copy(text = word.text.substring(from, until), box = word.box.copy(left = left, right = right))
            }
        }
        copy(words = slice)
    }
}

/** Parse frozen OCR once. A price with a foreign marker must not be quoted in the active currency. */
fun photoPrices(blocks: List<OcrBlock>, spend: Currency, bounds: Box?): List<PhotoPrice> =
    (if (spend == Currency.MAD) moroccanPriceTags(blocks) else blocks).flatMap { block ->
        val lines = block.attachCurrencyMarkers()
        val explicit = lines.map { line ->
            priceCurrencies(line.text, spend).ifEmpty {
                ReceiptScanner.amounts(listOf(line.text)).map { it.currency }.toSet()
            }
        }
        if (explicit.any { currencies -> currencies.any { it != spend } }) {
            lines.flatMapIndexed { index, line ->
                val currencies = explicit[index]
                val segments = if (currencies.size > 1) line.splitCurrencyAmounts(spend) else emptyList()
                (segments.ifEmpty { listOf(line) }).flatMap { segment ->
                    val options = if (segments.isEmpty()) currencies else priceCurrencies(segment.text, spend)
                    val printed = options.singleOrNull() ?: spend
                    PriceParser(PriceCurrency.of(printed.code)).parse(listOf(OcrBlock(listOf(segment))), bounds).map {
                        PhotoPrice(it, printed, printed != spend || options.size != 1 || !it.hasCurrency, options.size > 1)
                    }
                }
            }
        } else {
            PriceParser(PriceCurrency.of(spend.code)).parse(listOf(OcrBlock(lines)), bounds).map {
                PhotoPrice(it, spend, !it.hasCurrency)
            }
        }
    }.sortedByDescending { it.candidate.score }
