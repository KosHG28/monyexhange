package app.dirhamrub.domain.price

import kotlin.math.abs
import kotlin.math.hypot

internal data class PriceTagOutline(val corners: List<PricePoint>) {
    val bounds: Box get() = Box(
        corners.minOf { it.x }.toFloat(), corners.minOf { it.y }.toFloat(),
        corners.maxOf { it.x }.toFloat(), corners.maxOf { it.y }.toFloat(),
    )

    fun contains(box: Box): Boolean {
        val x = box.centerX
        val y = box.centerY
        return corners.indices.all { i ->
            val a = corners[i]
            val b = corners[(i + 1) % corners.size]
            (b.x - a.x) * (y - a.y) - (b.y - a.y) * (x - a.x) >= 0f
        }
    }

    fun coordinates(): FloatArray = FloatArray(8) { i ->
        val corner = corners[i / 2]
        if (i % 2 == 0) corner.x.toFloat() else corner.y.toFloat()
    }

    fun trackingPoints(image: PriceLuma): List<PriceFeature>? {
        val points = corners.map { corner ->
            priceFeatures(image, Box(corner.x - 6f, corner.y - 6f, corner.x + 7f, corner.y + 7f))
                .minByOrNull { (point) -> (point.x - corner.x) * (point.x - corner.x) + (point.y - corner.y) * (point.y - corner.y) }
                ?: return null
        }
        return points.takeIf { priceTagOutline(it.map(PriceFeature::origin)) != null }
    }
}

internal fun priceTagOutline(corners: List<PricePoint>): PriceTagOutline? {
    if (corners.size != 4) return null
    for (i in corners.indices) {
        val a = corners[i]
        val b = corners[(i + 1) % 4]
        val c = corners[(i + 2) % 4]
        if ((b.x - a.x) * (c.y - b.y) - (b.y - a.y) * (c.x - b.x) < 12) return null
    }
    return PriceTagOutline(corners)
}

/** Search for a bounded four-sided label around the camera's aim. */
internal class PriceTagDetector {
    private var visited = BooleanArray(0)
    private var queue = IntArray(0)

    fun find(image: PriceLuma, region: Box, price: Box? = null, dark: Boolean = false): PriceTagOutline? {
        val left = region.left.toInt().coerceIn(0, image.width)
        val right = region.right.toInt().coerceIn(0, image.width)
        val top = region.top.toInt().coerceIn(0, image.height)
        val bottom = region.bottom.toInt().coerceIn(0, image.height)
        val width = right - left
        val height = bottom - top
        if (width < 24 || height < 20) return null
        val size = width * height
        val aimX = price?.centerX ?: region.centerX
        val aimY = price?.centerY ?: region.centerY
        if (visited.size < size) {
            visited = BooleanArray(size)
            queue = IntArray(size)
        }
        var best: PriceTagOutline? = null
        var bestScore = Float.POSITIVE_INFINITY
        for (threshold in LEVELS) {
            fun paper(x: Int, y: Int): Boolean {
                val value = image[left + x, top + y]
                return if (dark) value <= 255 - threshold else value >= threshold
            }
            visited.fill(false, 0, size)
            val extremes = IntArray(4)
            for (index in 0 until size) {
                if (visited[index] || !paper(index % width, index / width)) continue
                var head = 0
                var tail = 0
                queue[tail++] = index
                visited[index] = true
                var touchesEdge = false
                extremes.fill(index)
                fun add(x: Int, y: Int) {
                    if (x !in 0 until width || y !in 0 until height) {
                        touchesEdge = true
                        return
                    }
                    val next = y * width + x
                    if (!visited[next] && paper(x, y)) {
                        queue[tail++] = next
                        visited[next] = true
                    }
                }
                while (head < tail) {
                    val next = queue[head++]
                    val x = next % width
                    val y = next / width
                    if (x + y < extremes[0] % width + extremes[0] / width) extremes[0] = next
                    if (x - y > extremes[1] % width - extremes[1] / width) extremes[1] = next
                    if (x + y > extremes[2] % width + extremes[2] / width) extremes[2] = next
                    if (y - x > extremes[3] / width - extremes[3] % width) extremes[3] = next
                    add(x - 1, y)
                    add(x + 1, y)
                    add(x, y - 1)
                    add(x, y + 1)
                }
                if (touchesEdge || tail < 105 || tail > size * 0.62f) continue
                val outline = priceTagOutline(extremes.map { PricePoint(left + it % width, top + it / width) }) ?: continue
                if (price != null && !outline.coversPrice(price)) continue
                val bounds = outline.bounds
                val sides = outline.corners.indices.map { i ->
                    val a = outline.corners[i]
                    val b = outline.corners[(i + 1) % 4]
                    hypot((b.x - a.x).toFloat(), (b.y - a.y).toFloat())
                }
                val across = (sides[0] + sides[2]) / 2f
                val down = (sides[1] + sides[3]) / 2f
                if (minOf(across, down) < 9f || maxOf(across, down) / minOf(across, down) !in 1.15f..5.5f ||
                    tail / (across * down) !in 0.48f..1.28f) continue
                val aim = hypot(bounds.centerX - aimX, bounds.centerY - aimY)
                if (aim > maxOf(bounds.width, bounds.height) * 0.8f) continue
                val score = aim / maxOf(width, height) + abs(0.85f - tail / (across * down)) * 0.14f
                if (score < bestScore) {
                    best = outline
                    bestScore = score
                }
            }
        }
        return best
    }

    private companion object {
        val LEVELS = intArrayOf(156, 185, 210)
    }
}

internal fun PriceTagOutline.coversPrice(price: Box): Boolean =
    contains(price) && bounds.width >= price.width * 0.85f && bounds.height >= price.height * 0.85f
