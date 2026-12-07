package app.dirhamrub.domain.price

import kotlin.math.atan2
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.tan

/** An upright rectangle in the detector's probability map. */
internal data class PaddleTextRegion(
    val x: Float,
    val y: Float,
    val width: Float,
    val height: Float,
    val angle: Float,
    val score: Float,
) {
    fun corners(padding: Float = 0f): FloatArray {
        val radians = Math.toRadians(angle.toDouble())
        val horizontal = cos(radians).toFloat()
        val vertical = sin(radians).toFloat()
        val halfWidth = width / 2f + padding
        val halfHeight = height / 2f + padding
        return floatArrayOf(
            x - halfWidth * horizontal + halfHeight * vertical, y - halfWidth * vertical - halfHeight * horizontal,
            x + halfWidth * horizontal + halfHeight * vertical, y + halfWidth * vertical - halfHeight * horizontal,
            x + halfWidth * horizontal - halfHeight * vertical, y + halfWidth * vertical + halfHeight * horizontal,
            x - halfWidth * horizontal - halfHeight * vertical, y - halfWidth * vertical + halfHeight * horizontal,
        )
    }
}

/** Extract connected text cores from the Paddle DB heatmap and expand them to include the glyph edges. */
internal class PaddleTextRegions {
    private var visited = BooleanArray(0)
    private var queue = IntArray(0)

    fun find(probabilities: FloatArray, width: Int, height: Int, contentWidth: Int, contentHeight: Int): List<PaddleTextRegion> {
        val count = width * height
        if (contentWidth !in 1..width || contentHeight !in 1..height || probabilities.size < count) return emptyList()
        if (visited.size < count) {
            visited = BooleanArray(count)
            queue = IntArray(count)
        } else visited.fill(false, 0, count)
        val regions = ArrayList<PaddleTextRegion>()
        for (y in 0 until contentHeight) for (x in 0 until contentWidth) {
            val seed = y * width + x
            if (visited[seed] || probabilities[seed] < PIXEL_THRESHOLD) continue
            var head = 0
            var tail = 0
            var sum = 0f
            var sumX = 0f
            var sumY = 0f
            var xx = 0f
            var yy = 0f
            var xy = 0f
            fun add(nextX: Int, nextY: Int) {
                if (nextX !in 0 until contentWidth || nextY !in 0 until contentHeight) return
                val next = nextY * width + nextX
                if (!visited[next] && probabilities[next] >= PIXEL_THRESHOLD) {
                    visited[next] = true
                    queue[tail++] = next
                }
            }
            add(x, y)
            while (head < tail) {
                val index = queue[head++]
                val px = index % width
                val py = index / width
                sum += probabilities[index]
                sumX += px
                sumY += py
                xx += px * px
                yy += py * py
                xy += px * py
                add(px - 1, py)
                add(px + 1, py)
                add(px, py - 1)
                add(px, py + 1)
            }
            if (tail < 10 || sum < tail * REGION_THRESHOLD) continue
            val meanX = sumX / tail
            val meanY = sumY / tail
            val dx = xx / tail - meanX * meanX
            val dy = yy / tail - meanY * meanY
            val cross = xy / tail - meanX * meanY
            val major = atan2(2f * cross, dx - dy) / 2f
            val shape = hypot(dx - dy, 2f * cross)
            // A single tall digit stays upright. Use the dominant axis for an elongated line.
            val angle = if (shape > (dx + dy) * 0.30f && abs(major) < 1.16f) major else 0f
            val ux = cos(angle)
            val uy = sin(angle)
            var left = Float.POSITIVE_INFINITY
            var top = Float.POSITIVE_INFINITY
            var right = Float.NEGATIVE_INFINITY
            var bottom = Float.NEGATIVE_INFINITY
            for (i in 0 until tail) {
                val px = queue[i] % width - meanX
                val py = queue[i] / width - meanY
                val u = px * ux + py * uy
                val v = py * ux - px * uy
                left = minOf(left, u)
                right = maxOf(right, u)
                top = minOf(top, v)
                bottom = maxOf(bottom, v)
            }
            val w = right - left + 1f
            val h = bottom - top + 1f
            if (w < 3f || h < 3f || w * h > count * 0.24f) continue
            val padding = 0.78f * w * h / (w + h)
            val u = (left + right) / 2f
            val v = (top + bottom) / 2f
            regions += PaddleTextRegion(
                meanX + u * ux - v * uy, meanY + u * uy + v * ux,
                w + 2f * padding, h + 2f * padding, Math.toDegrees(angle.toDouble()).toFloat(), sum / tail,
            )
        }
        return regions
    }

    private companion object {
        const val PIXEL_THRESHOLD = 0.30f
        const val REGION_THRESHOLD = 0.50f
    }
}

/** Rejoin neighboring regions on the same baseline without merging a detached centimes column. */
internal fun paddlePriceBlocks(readings: List<OcrLine>): List<OcrBlock> {
    val lines = ArrayList<OcrLine>()
    for (reading in readings.sortedBy { it.words.single().box.centerX }) {
        val current = reading.words.single()
        val lineIndex = lines.indexOfFirst { line ->
            val previous = line.words.last()
            val h = maxOf(previous.height, current.height)
            val dx = current.box.centerX - previous.box.centerX
            val angle = (line.angle + reading.angle) / 2f
            val dy = current.box.centerY - previous.box.centerY - dx * tan(Math.toRadians(angle.toDouble())).toFloat()
            abs(dy) <= h * 0.37f && abs(line.angle - reading.angle) <= 16f &&
                minOf(previous.height, current.height) >= h * 0.45f &&
                current.box.left - previous.box.right in (-0.25f * h)..(0.55f * h)
        }
        if (lineIndex == -1) lines += reading
        else {
            val line = lines[lineIndex]
            val words = line.words + current
            lines[lineIndex] = OcrLine(words, lineAngle(words.map(OcrWord::box), 0f, 0f))
        }
    }
    return lines.map { OcrBlock(listOf(it)) }
}
