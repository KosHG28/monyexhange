package app.dirhamrub.ui.camera

import android.graphics.Matrix
import android.graphics.Point
import android.graphics.RectF
import app.dirhamrub.domain.price.Box
import app.dirhamrub.domain.price.OcrBlock
import app.dirhamrub.domain.price.OcrLine
import app.dirhamrub.domain.price.OcrWord
import app.dirhamrub.domain.price.glyphHeight
import app.dirhamrub.domain.price.lineAngle
import app.dirhamrub.domain.price.paddlePriceBlocks
import app.dirhamrub.domain.price.splitPriceDigits
import app.dirhamrub.domain.wallet.Currency
import com.google.mlkit.vision.text.Text
import kotlin.math.hypot

/** Результат ML Kit → модель OCR в координатах превью или замороженного фото. */
object OcrMapper {
    internal fun mapPaddle(readings: List<PaddlePriceRead>, transform: Matrix): List<OcrBlock> =
        paddlePriceBlocks(readings.mapNotNull { it.toLine(transform::mapPoints) })

    fun map(text: Text?, transform: Matrix? = null, currency: Currency): List<OcrBlock> {
        if (text == null) return emptyList()
        val blocks = ArrayList<OcrBlock>(text.textBlocks.size)
        for (block in text.textBlocks) {
            val lines = ArrayList<OcrLine>(block.lines.size)
            for (line in block.lines) {
                val words = ArrayList<OcrWord>(line.elements.size)
                val digitGroups = if (currency.digits == 2) ArrayList<OcrWord>() else null
                for (element in line.elements) {
                    val r = element.boundingBox ?: continue
                    val rect = RectF(r)
                    transform?.mapRect(rect)
                    val box = Box(rect.left, rect.top, rect.right, rect.bottom)
                    val word = OcrWord(element.text, box, glyphHeight(heightOf(element.cornerPoints, transform), box))
                    words += word
                    if (digitGroups != null && element.text.length in 3..6 && element.text.all(Char::isDigit)) {
                        val symbols = element.symbols.mapNotNull { symbol ->
                            val symbolRect = RectF(symbol.boundingBox ?: return@mapNotNull null)
                            transform?.mapRect(symbolRect)
                            val bounds = Box(symbolRect.left, symbolRect.top, symbolRect.right, symbolRect.bottom)
                            OcrWord(symbol.text, bounds, glyphHeight(heightOf(symbol.cornerPoints, transform), bounds))
                        }
                        val split = splitPriceDigits(element.text, symbols, requireRaised = currency != Currency.MAD)
                        if (split != null) digitGroups.addAll(split) else digitGroups.add(word)
                    } else digitGroups?.add(word)
                }
                if (words.isNotEmpty()) lines += OcrLine(digitGroups ?: words, angleOf(line, words, transform))
            }
            if (lines.isNotEmpty()) blocks += OcrBlock(lines)
        }
        return blocks
    }

    /**
     * Наклон строки: по центрам слов, у строки из одного слова — по верхней стороне её углов от ML Kit;
     * всё сверяется с рамками ([lineAngle]) — углы ML Kit бывают повёрнуты относительно экрана.
     */
    private fun angleOf(line: Text.Line, words: List<OcrWord>, transform: Matrix?): Float {
        val p = mapCorners(line.cornerPoints, 2, transform)
        val dx = if (p == null) 0f else p[2] - p[0]
        val dy = if (p == null) 0f else p[3] - p[1]
        return lineAngle(words.map { it.box }, dx, dy)
    }

    /** Высота слова по его углам: среднее левой и правой стороны (у наклонного слова рамка выше букв). */
    private fun heightOf(corners: Array<Point>?, transform: Matrix?): Float? {
        val p = mapCorners(corners, 4, transform) ?: return null
        return (hypot(p[2] - p[4], p[3] - p[5]) + hypot(p[0] - p[6], p[1] - p[7])) / 2f
    }

    private fun mapCorners(points: Array<Point>?, count: Int, transform: Matrix?): FloatArray? {
        if (points == null || points.size < count) return null
        val coordinates = FloatArray(count * 2)
        for (i in 0 until count) {
            coordinates[2 * i] = points[i].x.toFloat()
            coordinates[2 * i + 1] = points[i].y.toFloat()
        }
        transform?.mapPoints(coordinates)
        return coordinates
    }
}
