package app.dirhamrub.domain.price

import app.dirhamrub.domain.normalizeOcrNumbers
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** Rebuild shelf tags with large dirhams and a small column containing DH above the centimes. */
internal fun moroccanPriceTags(blocks: List<OcrBlock>): List<OcrBlock> {
    val lines = blocks.flatMap { it.lines }
    val originals = lines.flatMap { line -> line.words.map { it to line.angle } }
    val markers = originals.mapNotNull { (word, angle) -> markerColumn(word, angle) }
    val digits = originals.mapNotNull { (word, angle) ->
        val text = word.text.normalizeOcrNumbers().filterNot(Char::isWhitespace).trimStart('.', ',')
        if (amountDigits.matches(text)) NumericWord(word, text, angle) else null
    }
    val separatePrices = lines.flatMapTo(HashSet()) { line ->
        line.words.sortedBy { it.box.left }.zipWithNext().filter { (number, unit) ->
            dhMarker.matches(unit.text.trim()) && number.box.gap(unit.box) <= 0.6f * number.height &&
                abs(number.box.centerY - unit.box.centerY) <= 0.25f * number.height
        }.map { (number, _) -> number }
    }
    val consumed = HashSet<OcrWord>()
    val recognized = ArrayList<OcrBlock>()
    fun record(layout: Layout, marker: OcrWord?) {
        val amount = OcrWord(
            "${layout.whole.text}.${layout.cents.text}", layout.whole.box.union(layout.cents.box), layout.whole.height,
        )
        val parts = SplitPrice(PriceCrop(layout.whole.box, layout.whole.height), PriceCrop(layout.cents.box, layout.cents.height))
        val words = if (marker == null) listOf(amount) else listOf(amount, marker.copy(text = "MAD"))
        recognized += OcrBlock(listOf(OcrLine(words, layout.angle, parts)))
        consumed.addAll(layout.whole.words)
        consumed.addAll(layout.cents.words)
    }

    for ((marker, markerAngle, source, packedCents) in markers) {
        if (source in consumed) continue
        val nearby = digits.filter { it.word !in consumed && it.word.box.gap(marker.box) < 8f * marker.height } +
            listOfNotNull(packedCents)
        val anchors = nearby.filter { it.word.height > 1.5f * marker.height }
        val measuredAngles = listOf(markerAngle) + anchors.map { it.angle }
        val layout = (measuredAngles + fallbackAngles)
            .asSequence().filter { abs(it) < 65f }.distinct()
            .mapNotNull { angle -> findLayout(marker, nearby, angle, separatePrices) }
            .minByOrNull { it.error + if (measuredAngles.any { angle -> abs(angle - it.angle) < 3f }) 0f else 0.18f }
            ?: continue
        consumed += source
        record(layout, marker)
    }
    val unassigned = digits.filter { it.word !in consumed }
    for (layout in layoutsWithoutMarker(unassigned, separatePrices)) {
        if (layout.whole.words.any { it in consumed } || layout.cents.words.any { it in consumed }) continue
        val marker = markers.firstOrNull {
            it.source !in consumed && it.marker.box.gap(layout.cents.box) < 0.3f * layout.whole.height &&
                it.marker.box.centerY < layout.cents.box.centerY
        }
        marker?.let { consumed += it.source }
        record(layout, marker?.marker)
    }
    if (recognized.isEmpty()) return blocks
    val remainder = blocks.mapNotNull { block ->
        val kept = block.lines.mapNotNull { line ->
            val words = line.words.filterNot { it in consumed }
            if (words.isEmpty()) null else line.copy(words = words)
        }
        if (kept.isEmpty()) null else OcrBlock(kept)
    }
    return recognized + remainder
}

private val dhMarker = Regex("""(?:DH|DHS|MAD)\.?""", RegexOption.IGNORE_CASE)
private val packedDh = Regex("""DHS?\s*([0-9]{2})""", RegexOption.IGNORE_CASE)
private val amountDigits = Regex("""[0-9]{1,6}""")
private val fallbackAngles = listOf(0f, -15f, 15f, -30f, 30f, -45f, 45f)

internal fun combineSplitPriceReads(whole: String?, cents: String?): String? {
    val units = whole?.normalizeOcrNumbers()?.filterNot(Char::isWhitespace) ?: return null
    val smallPrint = cents?.normalizeOcrNumbers()?.filterNot(Char::isWhitespace) ?: return null
    val fraction = if (smallPrint.firstOrNull() == '.' || smallPrint.firstOrNull() == ',') smallPrint.drop(1) else smallPrint
    return if (amountDigits.matches(units) && fraction.length == 2 && amountDigits.matches(fraction)) {
        "$units.$fraction"
    } else null
}

private data class NumericWord(val word: OcrWord, val text: String, val angle: Float)
private data class MarkerColumn(val marker: OcrWord, val angle: Float, val source: OcrWord, val cents: NumericWord? = null)

/** A single ML Kit element can contain both the large and small printed digits. */
internal fun splitMoroccanDigits(text: String, symbols: List<OcrWord>): List<OcrWord>? {
    if (symbols.size !in 3..6 || symbols.joinToString("") { it.text } != text ||
        symbols.any { it.text.length != 1 || !it.text[0].isDigit() }) return null
    val whole = symbols.dropLast(2)
    val cents = symbols.takeLast(2)
    val height = whole.minOf { it.height }
    if (height <= 0f || cents.any { it.height !in 0.2f * height..0.67f * height } ||
        cents.first().box.centerX <= whole.last().box.centerX) return null
    fun join(parts: List<OcrWord>) = OcrWord(parts.joinToString("") { it.text },
        parts.map { it.box }.reduce(Box::union), parts.maxOf { it.height })
    return listOf(join(whole), join(cents))
}

private fun markerColumn(word: OcrWord, angle: Float): MarkerColumn? {
    val text = word.text.normalizeOcrNumbers().trim()
    if (dhMarker.matches(text)) return MarkerColumn(word, angle, word)
    val cents = packedDh.matchEntire(text)?.groupValues?.get(1) ?: return null
    // A wide, inline "DH95" means a separate 95-dirham price.
    if (word.box.height < word.box.width * 0.9f || abs(angle) >= 65f) return null
    val radians = Math.toRadians(angle.toDouble())
    val sin = sin(radians).toFloat()
    val cos = cos(radians).toFloat()
    val partHeight = word.height * 0.48f
    val width = (word.box.width - (word.height - partHeight) * abs(sin)).coerceAtLeast(partHeight)
    val boxHeight = (word.box.height - (word.height - partHeight) * cos).coerceAtLeast(partHeight)
    fun half(content: String, offset: Float): OcrWord {
        val x = word.box.centerX - sin * offset
        val y = word.box.centerY + cos * offset
        return OcrWord(content, Box(x - width / 2f, y - boxHeight / 2f, x + width / 2f, y + boxHeight / 2f), partHeight)
    }
    val distance = word.height / 4f
    return MarkerColumn(half("DH", -distance), angle, word, NumericWord(half(cents, distance), cents, angle))
}

private data class DigitRun(
    val words: List<OcrWord>, val text: String, val box: Box,
    val height: Float, val x: Float, val y: Float, val width: Float,
) {
    val left: Float get() = x - width / 2f
    val right: Float get() = x + width / 2f
}

private data class Layout(val whole: DigitRun, val cents: DigitRun, val angle: Float, val error: Float)

private fun project(words: List<NumericWord>, angle: Float, x: Float = 0f, y: Float = 0f): List<DigitRun> {
    val radians = Math.toRadians(angle.toDouble())
    val cos = cos(radians).toFloat()
    val sin = sin(radians).toFloat()
    return words.map { (word, text) ->
        val dx = word.box.centerX - x
        val dy = word.box.centerY - y
        val width = (word.box.width - word.height * abs(sin)) / cos
        DigitRun(listOf(word), text, word.box, word.height, dx * cos + dy * sin, dy * cos - dx * sin,
            width.coerceAtLeast(word.height * 0.3f))
    }
}

private fun findLayout(marker: OcrWord, nearby: List<NumericWord>, angle: Float, separatePrices: Set<OcrWord>): Layout? {
    val projected = project(nearby, angle, marker.box.centerX, marker.box.centerY)
    val left = digitRuns(projected.filter { it.x < -0.2f * marker.height })
    val below = digitRuns(projected.filter { it.y > 0.55f * marker.height && abs(it.x) < 2.2f * marker.height })
    var closest: Layout? = null
    for (whole in left) {
        val h = whole.height
        if (h < 1.5f * marker.height || abs(whole.y) > 0.65f * h || whole.right !in -1.05f * h..0.1f * h) continue
        for (cents in below) {
            if (cents.text.length != 2 || cents.words.any { it in separatePrices } || cents.height !in 0.2f * h..0.7f * h ||
                cents.y !in 0.15f * h..0.95f * h || cents.left < whole.right - 0.12f * h ||
                abs(cents.y - whole.y) > 0.55f * h || cents.words.any { it in whole.words }) continue
            val error = (abs(cents.x) + abs(cents.left - whole.right) + abs(cents.y - whole.y - 0.2f * h)) / h
            if (closest == null || error < closest.error) closest = Layout(whole, cents, angle, error)
        }
    }
    return closest
}

/** Without DH, require neighboring columns with a common baseline and visibly different type sizes. */
private fun layoutsWithoutMarker(digits: List<NumericWord>, separatePrices: Set<OcrWord>): List<Layout> {
    if (digits.size < 2) return emptyList()
    val angles = (fallbackAngles + digits.map { it.angle }).filter { abs(it) < 60f }.distinct()
    val matches = ArrayList<Layout>()
    for (angle in angles) {
        val runs = digitRuns(project(digits, angle))
        for ((index, whole) in runs.withIndex()) {
            if (whole.text.length > 4) continue
            for (rightIndex in index + 1 until runs.size) {
                val cents = runs[rightIndex]
                val h = whole.height
                val gap = cents.left - whole.right
                if (gap > 0.4f * h) break
                if (cents.text.length != 2 || cents.words.any { it in separatePrices } ||
                    cents.height !in 0.2f * h..0.64f * h ||
                    cents.y <= whole.y + 0.08f * h || gap < -0.07f * h) continue
                val baseline = cents.y + cents.height / 2f - whole.y - h / 2f
                if (abs(baseline) > 0.18f * h) continue
                val error = (abs(baseline) * 2f + abs(gap)) / h +
                    if (angle == 0f || digits.any { abs(it.angle - angle) < 2f }) 0f else 0.1f
                matches += Layout(whole, cents, angle, error)
            }
        }
    }
    return matches.sortedBy { it.error }
}

private fun digitRuns(parts: List<DigitRun>): List<DigitRun> {
    val runs = ArrayList<DigitRun>()
    for (part in parts.sortedBy { it.x }) {
        val previous = runs.lastOrNull()
        val gapLimit = if (previous?.text?.length == 1 && part.text.length == 1) 0.58f else 0.32f
        if (previous != null && previous.text.length + part.text.length <= 6 &&
            (previous.text.length == 1 || part.text.length == 1) &&
            part.height / previous.height in 0.72f..1.4f &&
            abs(previous.y - part.y) < previous.height * 0.22f &&
            part.left - previous.right in -previous.height * 0.15f..previous.height * gapLimit) {
            runs[runs.lastIndex] = DigitRun(
                previous.words + part.words, previous.text + part.text, previous.box.union(part.box),
                maxOf(previous.height, part.height), (previous.left + part.right) / 2f,
                (previous.y + part.y) / 2f, part.right - previous.left,
            )
        } else {
            runs += part
        }
    }
    return runs
}
