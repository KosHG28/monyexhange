package app.dirhamrub.domain.price

import app.dirhamrub.domain.wallet.Currency
import java.util.concurrent.ConcurrentHashMap

data class PhotoPrice(
    val candidate: PriceCandidate,
    val currency: Currency,
    val needsReview: Boolean,
    val needsCurrencyChoice: Boolean = false,
)

/** A specific code can resolve a shared sign on the same amount, e.g. CAD $19. */
private fun priceCurrencies(line: String, spend: Currency): Set<Currency> {
    val matches = adjacentMarkers(line, spend).map { it.options }
    if (matches.isEmpty()) return emptySet()
    val common = matches.reduce { a, b -> a.intersect(b) }
    return when {
        common.size == 1 -> common
        Currency.JPY in common && hasJapaneseTaxMarker(line) -> setOf(Currency.JPY)
        spend in common -> setOf(spend)
        common.isNotEmpty() -> common
        else -> matches.flatten().toSet()
    }
}

/** Paddle and ML Kit can return a currency in its own block. Only join an unambiguous neighbour. */
private fun attachCurrencyMarkers(blocks: List<OcrBlock>): List<OcrBlock> {
    val lines = blocks.flatMap { it.lines }
    val additions = mutableMapOf<Int, MutableList<OcrWord>>()
    val consumed = HashSet<Int>()
    for ((index, marker) in lines.withIndex()) {
        val label = marker.words.singleOrNull() ?: continue
        if (!isPriceMarker(label.text.normalizePriceText())) continue
        val adjacent = lines.indices.singleOrNull { other ->
            other != index && lines[other].words.any { word ->
                if (word.text.none(Char::isDigit)) return@any false
                val amount = word.box
                val mark = label.box
                val h = maxOf(amount.height, mark.height)
                val aligned = minOf(amount.right, mark.right) > maxOf(amount.left, mark.left)
                val inline = kotlin.math.abs(amount.centerY - mark.centerY) < 0.4f * h
                (aligned || inline) && amount.gap(mark) <= h * 1.2f
            }
        } ?: continue
        additions.getOrPut(adjacent) { mutableListOf() } += label
        consumed += index
    }
    if (consumed.isEmpty()) return blocks
    var i = 0
    return blocks.mapNotNull { block ->
        val kept = block.lines.mapNotNull { line ->
            val index = i++
            if (index in consumed) null else additions[index]?.let {
                line.copy(words = (line.words + it).sortedBy { word -> word.box.left })
            } ?: line
        }
        kept.takeIf { it.isNotEmpty() }?.let(::OcrBlock)
    }
}

private val photoAmount = Regex("""\p{Nd}+(?:(?:[.,٫٬\u00A0\u202F]\p{Nd}+)|(?: \p{Nd}{3}(?!\p{Nd})))*""")

/** Split only when every amount can be paired with exactly one printed marker. */
private fun OcrLine.splitCurrencyAmounts(spend: Currency): List<OcrLine> {
    val source = text
    val markers = adjacentMarkers(source, spend)
    if (markers.size < 2) return emptyList()
    val postfix = source.take(markers.first().range.first).any(Char::isDigit)
    val separators = source.indices.filter { source[it] in "·|•" }
    val boundaries = listOf(0) + if (separators.size == markers.size - 1) {
        separators + source.length
    } else if (postfix) {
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

/** Route OCR rows once. Keep blocks intact for raised fractions, discount labels and Japanese tax pairs. */
private data class PriceGroup(val currency: Currency, val ambiguous: Boolean = false)

private fun groupPrices(blocks: List<OcrBlock>, spend: Currency): Map<PriceGroup, List<OcrBlock>> {
    val groups = mutableMapOf<PriceGroup, MutableList<OcrBlock>>()
    val source = if (spend == Currency.MAD) moroccanPriceTags(blocks) else blocks
    for (block in attachCurrencyMarkers(source)) {
        val rows = mutableMapOf<PriceGroup, MutableList<OcrLine>>()
        fun add(line: OcrLine, options: Set<Currency>) {
            val currency = options.singleOrNull() ?: spend.takeIf { it in options } ?: options.firstOrNull() ?: spend
            rows.getOrPut(PriceGroup(currency, options.size > 1)) { mutableListOf() } += line
        }
        for (line in block.lines) {
            val options = priceCurrencies(line.text, spend)
            val split = if (options.size > 1 || line.text.any { it in "·|•" }) line.splitCurrencyAmounts(spend) else emptyList()
            if (split.isEmpty()) add(line, options)
            else split.forEach { add(it, priceCurrencies(it.text, spend)) }
        }
        for ((key, lines) in rows) groups.getOrPut(key) { mutableListOf() } += OcrBlock(lines)
    }
    return groups
}

/** Cache the immutable parser only for currencies actually seen during this camera session. */
internal class CameraPriceReader(val spend: Currency) {
    private val parsers = ConcurrentHashMap<Currency, PriceParser>()

    fun read(blocks: List<OcrBlock>, bounds: Box? = null): List<PriceCandidate> {
        val results = ArrayList<PriceCandidate>()
        for ((group, rows) in groupPrices(blocks, spend)) {
            val currency = group.currency
            val parser = parsers.computeIfAbsent(currency) { PriceParser(PriceCurrency.of(it.code)) }
            for (p in parser.parse(rows, bounds)) {
                if (currency != spend && !p.hasCurrency && !group.ambiguous) continue
                results += p.copy(
                    sourceCurrency = currency.takeIf { !group.ambiguous && p.hasCurrency },
                    needsCurrencyChoice = group.ambiguous,
                )
            }
        }
        val hasMarkedPrices = results.any { it.hasCurrency }
        return results.filter { !hasMarkedPrices || it.confident }.sortedByDescending { it.score }
    }
}

fun photoPrices(blocks: List<OcrBlock>, spend: Currency, bounds: Box?): List<PhotoPrice> =
    CameraPriceReader(spend).read(blocks, bounds).map { price ->
        val printed = price.sourceCurrency ?: spend
        PhotoPrice(price, printed, printed != spend || !price.hasCurrency || price.needsCurrencyChoice,
            price.needsCurrencyChoice)
    }
