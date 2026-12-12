package app.dirhamrub.domain.price

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Small grayscale image and sparse points used to follow print between OCR frames. */
internal class PriceLuma(val width: Int, val height: Int, val bytes: ByteArray = ByteArray(width * height)) {
    operator fun get(x: Int, y: Int): Int = bytes[y * width + x].toInt() and 255
}

internal fun PriceLuma.upright(rotation: Int): PriceLuma {
    val result = when (rotation) {
        90, 270 -> PriceLuma(height, width)
        180 -> PriceLuma(width, height)
        else -> return this
    }
    for (y in 0 until height) for (x in 0 until width) {
        val index = when (rotation) {
            90 -> x * height + height - 1 - y
            270 -> (width - 1 - x) * height + y
            else -> (height - 1 - y) * width + width - 1 - x
        }
        result.bytes[index] = bytes[y * width + x]
    }
    return result
}

internal data class PricePoint(val x: Int, val y: Int)
internal data class PriceFeature(val origin: PricePoint, val position: PricePoint)

/** A similarity transform around the price center. A few noisy points must not warp the label. */
internal data class PricePose(val x: Float, val y: Float, val a: Float = 1f, val b: Float = 0f)

/** Сопровождение одной строки от кадра OCR. Кадры хранятся только в общем буфере анализатора. */
internal class PriceMotion(
    timestamp: Long, image: PriceLuma, bounds: Box, digits: Box, outline: List<PriceFeature>? = null,
) {
    val usesOutline = outline != null
    private val cx = bounds.centerX
    private val cy = bounds.centerY
    private val tolerance = if (usesOutline) 8 else (minOf(bounds.width, bounds.height) * 0.18f).toInt().coerceIn(2, 5)
    private val print = PricePrint.capture(image, digits, cx, cy)
    private var lastSearchAt = timestamp
    var features = outline ?: priceFeatures(image, bounds)
        private set
    val canFollow = features.size >= 2 || print != null
    var pose = PricePose(cx, cy)
        private set
    var lastGoodAt = timestamp
        private set
    var lastMatchAt = timestamp
        private set

    fun advance(previous: PriceLuma, current: PriceLuma, nowNs: Long): Boolean {
        val gapMs = (nowNs - lastGoodAt) / 1_000_000L
        val radius = (gapMs / 8 + 4).coerceIn(6L, 15L).toInt()
        val next = followPrice(previous, current, features, radius, tolerance)
        if (next.size >= 2) {
            features = next
            pose = fitPricePose(next, cx, cy, pose)
            if (nowNs - lastMatchAt >= PRINT_CHECK_NS && print?.locate(current, pose, radius = 1) != null) {
                lastMatchAt = nowNs
            }
        } else {
            // После смаза мелкие опорные точки могут оказаться за пределами окна поиска.
            // Ищем строку от последнего удачного положения, не накапливая ошибки прогноза.
            if (print == null || lastSearchAt > lastGoodAt && nowNs - lastSearchAt < RETRY_NS) return false
            lastSearchAt = nowNs
            pose = print.locate(current, pose, radius = minOf(radius * 2, 20)) ?: return false
            lastMatchAt = nowNs
            features = features.mapNotNull { feature ->
                val x = feature.origin.x - cx
                val y = feature.origin.y - cy
                val px = (pose.x + pose.a * x - pose.b * y).roundToInt()
                val py = (pose.y + pose.b * x + pose.a * y).roundToInt()
                if (px in PATCH_RADIUS until current.width - PATCH_RADIUS &&
                    py in PATCH_RADIUS until current.height - PATCH_RADIUS) {
                    feature.copy(position = PricePoint(px, py))
                } else null
            }
        }
        lastGoodAt = nowNs
        return true
    }

    private companion object {
        const val PRINT_CHECK_NS = 120_000_000L
        const val RETRY_NS = 50_000_000L
    }
}

internal fun fitPricePose(
    points: List<PriceFeature>, cx: Float, cy: Float, previous: PricePose,
): PricePose {
    val count = points.size
    require(count >= 2)
    var beforeX = 0f
    var beforeY = 0f
    var afterX = 0f
    var afterY = 0f
    for (point in points) {
        beforeX += point.origin.x
        beforeY += point.origin.y
        afterX += point.position.x
        afterY += point.position.y
    }
    beforeX /= count
    beforeY /= count
    afterX /= count
    afterY /= count
    var energy = 0f
    var dot = 0f
    var cross = 0f
    for (point in points) {
        val x = point.origin.x - beforeX
        val y = point.origin.y - beforeY
        val u = point.position.x - afterX
        val v = point.position.y - afterY
        energy += x * x + y * y
        dot += x * u + y * v
        cross += x * v - y * u
    }
    var a = previous.a
    var b = previous.b
    if (count >= 3 && energy >= 144f) {
        val scale = hypot(dot, cross) / energy
        if (scale in 0.65f..1.55f && abs(cross) <= dot * 0.6f) {
            a += (dot / energy - a) * 0.35f
            b += (cross / energy - b) * 0.35f
        }
    }
    val x = afterX + a * (cx - beforeX) - b * (cy - beforeY)
    val y = afterY + b * (cx - beforeX) + a * (cy - beforeY)
    val drift = hypot(x - previous.x, y - previous.y)
    // Dampen the single-pixel jumps of the sampled image but follow deliberate movement promptly.
    val weight = 0.28f + 0.72f * ((drift - 1f) / 3f).coerceIn(0f, 1f)
    return PricePose(previous.x + (x - previous.x) * weight, previous.y + (y - previous.y) * weight, a, b)
}

/** Select one textured point in each quadrant of a price. Plain paper is not a tracking target. */
internal fun priceFeatures(image: PriceLuma, box: Box): List<PriceFeature> = buildList {
    val left = box.left.toInt().coerceAtLeast(PATCH_RADIUS)
    val top = box.top.toInt().coerceAtLeast(PATCH_RADIUS)
    val right = box.right.toInt().coerceAtMost(image.width - PATCH_RADIUS)
    val bottom = box.bottom.toInt().coerceAtMost(image.height - PATCH_RADIUS)
    if (right - left < 6 || bottom - top < 6) return@buildList
    val midX = (left + right) / 2
    val midY = (top + bottom) / 2
    for (row in 0..1) for (column in if (row == 0) 0..1 else 1 downTo 0) {
        val x0 = if (column == 0) left else midX + 1
        val x1 = if (column == 0) midX else right
        val y0 = if (row == 0) top else midY + 1
        val y1 = if (row == 0) midY else bottom
        var best: PricePoint? = null
        var strength = MIN_TEXTURE
        for (y in y0 until y1) for (x in x0 until x1) {
            var horizontal = 0
            var vertical = 0
            for (p in -PATCH_RADIUS..PATCH_RADIUS) {
                horizontal += abs(image[x + PATCH_RADIUS, y + p] - image[x - PATCH_RADIUS, y + p])
                vertical += abs(image[x + p, y + PATCH_RADIUS] - image[x + p, y - PATCH_RADIUS])
            }
            val score = minOf(horizontal, vertical)
            if (score > strength) {
                strength = score
                best = PricePoint(x, y)
            }
        }
        best?.let { add(PriceFeature(it, it)) }
    }
}

/** Find the same textured neighborhoods in the next frame and reject inconsistent motion. */
internal fun followPrice(
    previous: PriceLuma,
    current: PriceLuma,
    points: List<PriceFeature>,
    searchRadius: Int,
    tolerance: Int,
): List<PriceFeature> {
    val matches = points.mapNotNull { feature ->
        val from = feature.position
        val to = matchPatch(previous, current, from, from, searchRadius) ?: return@mapNotNull null
        val back = matchPatch(current, previous, to, from, 2) ?: return@mapNotNull null
        if (abs(back.x - from.x) > 1 || abs(back.y - from.y) > 1) null else feature to to
    }
    if (matches.size < 2) return emptyList()
    val dx = matches.map { (p, to) -> to.x - p.position.x }.sorted()
    val dy = matches.map { (p, to) -> to.y - p.position.y }.sorted()
    return matches.mapNotNull { (p, to) ->
        val withinX = to.x - p.position.x in dx[(dx.size - 1) / 2] - tolerance..dx[dx.size / 2] + tolerance
        val withinY = to.y - p.position.y in dy[(dy.size - 1) / 2] - tolerance..dy[dy.size / 2] + tolerance
        p.copy(position = to).takeIf { withinX && withinY }
    }.takeIf { it.size >= 2 }.orEmpty()
}

private fun matchPatch(
    previous: PriceLuma,
    current: PriceLuma,
    source: PricePoint,
    around: PricePoint,
    radius: Int,
): PricePoint? {
    var bestX = around.x
    var bestY = around.y
    var brightness = 0
    var energy = 0
    for (dy in -PATCH_RADIUS..PATCH_RADIUS) for (dx in -PATCH_RADIUS..PATCH_RADIUS) {
        val pixel = previous[source.x + dx, source.y + dy]
        brightness += pixel
        energy += pixel * pixel
    }
    val limit = minOf(MAX_ERROR, (energy * PATCH_AREA - brightness * brightness) * 2 / 3)
    if (limit == 0) return null
    var best = limit
    var closest = Int.MAX_VALUE
    fun consider(x: Int, y: Int) {
        if (x !in PATCH_RADIUS until current.width - PATCH_RADIUS ||
            y !in PATCH_RADIUS until current.height - PATCH_RADIUS) return
        var sum = 0
        var squared = 0
        for (dy in -PATCH_RADIUS..PATCH_RADIUS) for (dx in -PATCH_RADIUS..PATCH_RADIUS) {
            val delta = previous[source.x + dx, source.y + dy] - current[x + dx, y + dy]
            sum += delta
            squared += delta * delta
        }
        // Remove uniform brightness shifts caused by exposure changes.
        val cost = squared * PATCH_AREA - sum * sum
        val distance = (x - around.x) * (x - around.x) + (y - around.y) * (y - around.y)
        if (cost < best || cost == best && distance < closest) {
            best = cost
            bestX = x
            bestY = y
            closest = distance
        }
    }
    consider(around.x, around.y)
    if (best == 0) return around
    for (dy in -radius..radius) for (dx in -radius..radius) {
        consider(around.x + dx, around.y + dy)
    }
    return if (best < limit) PricePoint(bestX, bestY) else null
}

private const val PATCH_RADIUS = 2
private const val PATCH_AREA = (2 * PATCH_RADIUS + 1) * (2 * PATCH_RADIUS + 1)
private const val MAX_ERROR = 26 * 26 * PATCH_AREA * PATCH_AREA
private const val MIN_TEXTURE = 65
