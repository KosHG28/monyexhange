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
    if (markers.isEmpty()) return blocks
    val digits = originals.mapNotNull { (word, angle) ->
        val text = word.text.normalizeOcrNumbers().filterNot(Char::isWhitespace).trimStart('.', ',')
        if (amountDigits.matches(text)) NumericWord(word, text, angle) else null
    }
    val consumed = HashSet<OcrWord>()
    val recognized = ArrayList<OcrBlock>()
    for ((marker, markerAngle, source, packedCents) in markers) {
        val nearby = digits.filter { it.word !in consumed && it.word.box.gap(marker.box) < 8f * marker.height } +
            listOfNotNull(packedCents)
        val anchors = nearby.filter { it.word.height > 1.5f * marker.height }
        val layout = (listOf(markerAngle) + anchors.map { it.angle } + 0f)
            .asSequence().filter { abs(it) < 65f }.distinct()
            .mapNotNull { angle -> findLayout(marker, nearby, angle) }
            .minByOrNull { it.error } ?: continue
        val amount = OcrWord(
            "${layout.whole.text}.${layout.cents.text}",
            layout.whole.box.union(layout.cents.box),
            layout.whole.height,
        )
        recognized += OcrBlock(listOf(OcrLine(listOf(amount, marker.copy(text = "MAD")), layout.angle, splitDecimal = true)))
        consumed += source
        consumed.addAll(layout.whole.words)
        consumed.addAll(layout.cents.words)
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

private data class NumericWord(val word: OcrWord, val text: String, val angle: Float)
private data class MarkerColumn(val marker: OcrWord, val angle: Float, val source: OcrWord, val cents: NumericWord? = null)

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

private fun findLayout(marker: OcrWord, nearby: List<NumericWord>, angle: Float): Layout? {
    val radians = Math.toRadians(angle.toDouble())
    val cos = cos(radians).toFloat()
    val sin = sin(radians).toFloat()
    val projected = nearby.map { (word, text) ->
        val dx = word.box.centerX - marker.box.centerX
        val dy = word.box.centerY - marker.box.centerY
        val width = (word.box.width - word.height * abs(sin)) / cos
        DigitRun(listOf(word), text, word.box, word.height, dx * cos + dy * sin, dy * cos - dx * sin,
            width.coerceAtLeast(word.height * 0.3f))
    }
    val left = digitRuns(projected.filter { it.x < -0.2f * marker.height })
    val below = digitRuns(projected.filter { it.y > 0.55f * marker.height && abs(it.x) < 2.2f * marker.height })
    var closest: Layout? = null
    for (whole in left) {
        val h = whole.height
        if (h < 1.5f * marker.height || abs(whole.y) > 0.55f * h || whole.right !in -1.05f * h..0.1f * h) continue
        for (cents in below) {
            if (cents.text.length != 2 || cents.height !in 0.2f * h..0.7f * h ||
                cents.y !in 0.15f * h..0.95f * h || cents.left < whole.right - 0.12f * h ||
                abs(cents.y - whole.y) > 0.55f * h || cents.words.any { it in whole.words }) continue
            val error = (abs(cents.x) + abs(cents.left - whole.right) + abs(cents.y - whole.y - 0.2f * h)) / h
            if (closest == null || error < closest.error) closest = Layout(whole, cents, angle, error)
        }
    }
    return closest
}

private fun digitRuns(parts: List<DigitRun>): List<DigitRun> {
    val runs = ArrayList<DigitRun>()
    for (part in parts.sortedBy { it.x }) {
        val previous = runs.lastOrNull()
        if (previous != null && previous.text.length + part.text.length <= 6 &&
            (previous.text.length == 1 || part.text.length == 1) &&
            part.height / previous.height in 0.72f..1.4f &&
            abs(previous.y - part.y) < previous.height * 0.22f &&
            part.left - previous.right in -previous.height * 0.15f..previous.height * 0.32f) {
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
