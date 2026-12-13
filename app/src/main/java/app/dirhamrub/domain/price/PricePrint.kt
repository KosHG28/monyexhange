package app.dirhamrub.domain.price

import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Образец строки из исходного кадра OCR. Нормированная корреляция убирает влияние
 * экспозиции и контраста. Рабочие массивы принадлежат одному потоку анализатора.
 */
internal class PricePrint private constructor(
    private val x: FloatArray,
    private val y: FloatArray,
    private val weights: FloatArray,
    private val halfLength: Float,
) {
    private val offsets = IntArray(weights.size)

    /** Сначала проверяем прогноз. Широкий поиск нужен при захвате, рывке или после смаза. */
    fun follow(image: PriceLuma, predicted: PricePose, radius: Int): PricePose? {
        val near = refine(image, predicted)
        if (near.score >= LOCK) return near.pose
        val shifted = locate(image, predicted, radius, minScore = 0.32f)
        if (shifted != null) {
            val fitted = refine(image, shifted)
            if (fitted.score >= LOCK) return fitted.pose
        }
        // A sudden change of distance or angle can move the two ends of the line
        // in opposite directions. A single translation cannot recover this case.
        val step = (3.5f / halfLength).coerceIn(0.05f, 0.15f)
        for (i in 0..3) {
            val delta = if (i % 2 == 0) step else -step
            val seed = if (i < 2) predicted.copy(a = predicted.a + delta)
                else predicted.copy(b = predicted.b + delta)
            val found = locate(image, seed, minOf(radius, 21), minScore = 0.43f) ?: continue
            val fit = refine(image, found)
            if (fit.score >= LOCK) return fit.pose
        }
        return null
    }

    /** Поиск сдвига при заданных угле и масштабе. Считаем смещения в буфере один раз на окно. */
    fun locate(image: PriceLuma, pose: PricePose, radius: Int, minScore: Float = 0.93f): PricePose? {
        var left = -radius
        var right = radius
        var top = -radius
        var bottom = radius
        for (i in weights.indices) {
            val px = (pose.x + pose.a * x[i] - pose.b * y[i]).roundToInt()
            val py = (pose.y + pose.b * x[i] + pose.a * y[i]).roundToInt()
            offsets[i] = py * image.width + px
            left = maxOf(left, -px)
            right = minOf(right, image.width - 1 - px)
            top = maxOf(top, -py)
            bottom = minOf(bottom, image.height - 1 - py)
        }
        var best = minScore
        var bx = 0
        var by = 0
        fun probe(dx: Int, dy: Int) {
            val offset = dy * image.width + dx
            var sum = 0
            var squared = 0
            var dot = 0f
            for (i in weights.indices) {
                val v = image.bytes[offsets[i] + offset].toInt() and 255
                sum += v
                squared += v * v
                dot += weights[i] * v
            }
            val energy = squared - sum.toFloat() * sum / weights.size
            if (energy < MIN_VARIANCE * weights.size) return
            val score = dot / sqrt(energy)
            if (score > best) {
                best = score
                bx = dx
                by = dy
            }
        }
        // Сначала проверяем каждый пиксель рядом с прогнозом. На мелкой печати
        // шаг в два пикселя может целиком пропустить нужный штрих.
        val stride = if (radius > 8 && minScore < LOCK) 2 else 1
        if (stride == 2) {
            for (dy in maxOf(top, -5)..minOf(bottom, 5)) {
                for (dx in maxOf(left, -5)..minOf(right, 5)) probe(dx, dy)
            }
        }
        if (best < LOCK || stride == 1) {
            for (dy in top..bottom step stride) for (dx in left..right step stride) probe(dx, dy)
        }
        if (best <= minScore) return null
        if (stride > 1) {
            val centerX = bx
            val centerY = by
            for (dy in maxOf(top, centerY - 1)..minOf(bottom, centerY + 1)) {
                for (dx in maxOf(left, centerX - 1)..minOf(right, centerX + 1)) probe(dx, dy)
            }
        }
        return if (bx == 0 && by == 0) pose else pose.copy(x = pose.x + bx, y = pose.y + by)
    }

    /** Субпиксельное уточнение положения и двух компонент поворота с масштабом. */
    private class Fit(var pose: PricePose, var score: Float)

    private fun refine(image: PriceLuma, initial: PricePose): Fit {
        val fit = Fit(initial, similarity(image, initial))
        if (fit.score >= 0.985f) return fit
        // Avoid allocating a PricePose for each rejected trial on every camera frame.
        fun tryPose(px: Float, py: Float, a: Float, b: Float) {
            val score = similarity(image, px, py, a, b)
            if (score > fit.score) {
                fit.pose = PricePose(px, py, a, b)
                fit.score = score
            }
        }
        for (step in STEPS) {
            val delta = step / halfLength
            var p = fit.pose
            tryPose(p.x - step, p.y, p.a, p.b)
            tryPose(p.x + step, p.y, p.a, p.b)
            p = fit.pose
            tryPose(p.x, p.y - step, p.a, p.b)
            tryPose(p.x, p.y + step, p.a, p.b)
            p = fit.pose
            tryPose(p.x, p.y, p.a - delta, p.b)
            tryPose(p.x, p.y, p.a + delta, p.b)
            p = fit.pose
            tryPose(p.x, p.y, p.a, p.b - delta)
            tryPose(p.x, p.y, p.a, p.b + delta)
        }
        return fit
    }

    /** Выборка в системе строки. Не округляем перемещения до целого пикселя уменьшенного кадра. */
    fun similarity(image: PriceLuma, pose: PricePose): Float = similarity(image, pose.x, pose.y, pose.a, pose.b)

    private fun similarity(image: PriceLuma, px: Float, py: Float, a: Float, b: Float): Float {
        if (hypot(a, b) !in 0.48f..2.1f) return 0f
        var sum = 0f
        var squared = 0f
        var dot = 0f
        for (i in weights.indices) {
            val u = px + a * x[i] - b * y[i]
            val v = py + b * x[i] + a * y[i]
            if (u < 0f || v < 0f || u >= image.width - 1 || v >= image.height - 1) return 0f
            val ix = u.toInt()
            val iy = v.toInt()
            val dx = u - ix
            val dy = v - iy
            val top = image[ix, iy] * (1f - dx) + image[ix + 1, iy] * dx
            val bottom = image[ix, iy + 1] * (1f - dx) + image[ix + 1, iy + 1] * dx
            val value = top + dy * (bottom - top)
            dot += weights[i] * value
            sum += value
            squared += value * value
        }
        val energy = squared - sum * sum / weights.size
        return if (energy < MIN_VARIANCE * weights.size) 0f else dot / sqrt(energy)
    }

    companion object {
        private const val MIN_VARIANCE = 8 * 8
        private const val LOCK = 0.70f
        private val STEPS = floatArrayOf(2f, 1f, 0.5f, 0.25f, 0.125f)

        fun capture(image: PriceLuma, digits: Box, cx: Float, cy: Float): PricePrint? {
            if (digits.left < 0f || digits.top < 0f || digits.right > image.width || digits.bottom > image.height ||
                minOf(digits.width, digits.height) < 4f || maxOf(digits.width, digits.height) < 12f) return null
            val landscape = digits.width >= digits.height
            val width = minOf(digits.width.toInt(), if (landscape) 32 else 10)
            val height = minOf(digits.height.toInt(), if (landscape) 10 else 32)
            val samples = FloatArray(width * height)
            val x = FloatArray(samples.size)
            val y = FloatArray(samples.size)
            for (i in samples.indices) {
                val px = (digits.left + (i % width + 0.5f) * digits.width / width).toInt()
                val py = (digits.top + (i / width + 0.5f) * digits.height / height).toInt()
                x[i] = px - cx
                y[i] = py - cy
                samples[i] = image[px, py].toFloat()
            }
            val mean = samples.sum() / samples.size
            var energy = 0f
            for (i in samples.indices) {
                samples[i] -= mean
                energy += samples[i] * samples[i]
            }
            if (energy < 16 * 16 * samples.size) return null
            val length = sqrt(energy)
            for (i in samples.indices) samples[i] /= length
            return PricePrint(x, y, samples, maxOf(digits.width, digits.height) * 0.5f)
        }
    }
}
