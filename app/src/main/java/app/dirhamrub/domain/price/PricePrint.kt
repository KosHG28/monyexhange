package app.dirhamrub.domain.price

import kotlin.math.roundToInt

/**
 * Небольшой неизменный образец цифр с кадра OCR. Углы бумаги могут остаться на месте,
 * даже когда цифры уже закрыты. Сравниваем именно печать, с поправкой на автоэкспозицию.
 * Индексы пересчитываются в рабочем массиве только на потоке анализатора.
 */
internal class PricePrint private constructor(
    private val x: FloatArray,
    private val y: FloatArray,
    private val pixels: IntArray,
    private val maxError: Int,
) {
    private val offsets = IntArray(pixels.size)

    /** Проверяем прогноз, а при потере опорных точек ищем строку в небольшом окне вокруг него. */
    fun locate(image: PriceLuma, pose: PricePose, radius: Int): PricePose? {
        var left = -radius
        var right = radius
        var top = -radius
        var bottom = radius
        for (i in pixels.indices) {
            val px = (pose.x + pose.a * x[i] - pose.b * y[i]).roundToInt()
            val py = (pose.y + pose.b * x[i] + pose.a * y[i]).roundToInt()
            offsets[i] = py * image.width + px
            left = maxOf(left, -px)
            right = minOf(right, image.width - 1 - px)
            top = maxOf(top, -py)
            bottom = minOf(bottom, image.height - 1 - py)
        }
        var best = maxError
        var bestX = 0
        var bestY = 0
        for (dy in top..bottom) for (dx in left..right) {
            val offset = dy * image.width + dx
            var sum = 0
            var squared = 0
            for (i in pixels.indices) {
                val diff = (image.bytes[offsets[i] + offset].toInt() and 255) - pixels[i]
                sum += diff
                squared += diff * diff
            }
            val error = squared - (sum.toLong() * sum / pixels.size).toInt()
            if (error < best) {
                best = error
                bestX = dx
                bestY = dy
            }
        }
        if (best >= maxError) return null
        return if (bestX == 0 && bestY == 0) pose else pose.copy(x = pose.x + bestX, y = pose.y + bestY)
    }

    companion object {
        fun capture(image: PriceLuma, digits: Box, cx: Float, cy: Float): PricePrint? {
            if (digits.left < 0f || digits.top < 0f || digits.right > image.width || digits.bottom > image.height ||
                minOf(digits.width, digits.height) < 4f || maxOf(digits.width, digits.height) < 12f) return null
            // Буфер камеры может быть повёрнут на 90°. Больше отсчётов берём вдоль строки.
            val landscape = digits.width >= digits.height
            val width = minOf(digits.width.toInt(), if (landscape) 32 else 10)
            val height = minOf(digits.height.toInt(), if (landscape) 10 else 32)
            val samples = IntArray(width * height)
            val x = FloatArray(samples.size)
            val y = FloatArray(samples.size)
            var sum = 0
            var squared = 0
            for (i in samples.indices) {
                val px = (digits.left + (i % width + 0.5f) * digits.width / width).toInt()
                val py = (digits.top + (i / width + 0.5f) * digits.height / height).toInt()
                x[i] = px - cx
                y[i] = py - cy
                val pixel = image[px, py]
                samples[i] = pixel
                sum += pixel
                squared += pixel * pixel
            }
            val energy = squared - (sum.toLong() * sum / samples.size).toInt()
            if (energy < 16 * 16 * samples.size) return null
            return PricePrint(x, y, samples, energy / 8)
        }
    }
}
