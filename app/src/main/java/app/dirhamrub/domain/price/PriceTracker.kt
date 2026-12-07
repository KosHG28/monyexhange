package app.dirhamrub.domain.price

import java.math.BigDecimal
import java.math.RoundingMode

/** Стабильная метка цены для отрисовки. */
data class TrackedPrice(
    val id: Long,
    val value: BigDecimal,
    val box: Box,
    val score: Float,
    val hasCurrency: Boolean,
    val isOld: Boolean,
    /** Прозрачность 0..1: плавное исчезновение после пропажи. */
    val alpha: Float,
    /** См. [PriceCandidate.confident]. */
    val confident: Boolean = true,
    /** Цена со знаком валюты, сглаженная как [box]. */
    val extent: Box = box,
    /** Наклон строки, градусы, сглаженный. */
    val angle: Float = 0f,
    /** Высота цифр «как на ценнике», сглаженная. */
    val height: Float = box.height,
    /** This OCR frame saw the price, as opposed to a label held through a missing result. */
    val observed: Boolean = true,
)

/**
 * Стабилизирует цены между кадрами:
 * - сопоставляет находку с меткой прошлых кадров по значению и близости (центр или IoU);
 * - сглаживает рамку плашек и сохраняет измеренную геометрию кадра для вписанной цены;
 * - показывает метку после [minHits] попаданий из [window] последних кадров;
 * - держит метку [holdMs] после пропажи, во второй половине срока — плавно гасит;
 * - если среди меток есть уверенная цена — догадки (числа без валюты) скрывает;
 * - если на одном месте две метки с разными числами (OCR читает то «200», то «20») — оставляет ту,
 *   что видна стабильнее, при равенстве — с бо́льшим скорингом;
 * - отдаёт не больше [maxLabels] лучших по скорингу.
 */
class PriceTracker(
    private val maxLabels: Int = 6,
    private val smoothing: Float = 0.35f,
    private val window: Int = 4,
    private val minHits: Int = 2,
    private val holdMs: Long = 400L,
    private val confirmedHoldMs: Long = holdMs,
) {
    private class Track(
        val id: Long,
        val value: BigDecimal,
        var left: Float,
        var top: Float,
        var right: Float,
        var bottom: Float,
        /** Отступы рамки «цена + валюта» от рамки цены — сглаживаются вместе с ней. */
        var extentLeft: Float,
        var extentTop: Float,
        var extentRight: Float,
        var extentBottom: Float,
        var angle: Float,
        var height: Float,
        var score: Float,
        var hasCurrency: Boolean,
        var isOld: Boolean,
        var confident: Boolean,
        var completeSplit: Boolean,
        var history: Int,
        var lastSeenMs: Long,
        var shown: Boolean = false,
    ) {
        val box: Box get() = Box(left, top, right, bottom)
        val extent: Box get() = Box(left - extentLeft, top - extentTop, right + extentRight, bottom + extentBottom)
    }

    private val tracks = ArrayList<Track>()
    private var nextId = 1L
    private val windowMask = (1 shl window) - 1

    fun clear() {
        tracks.clear()
    }

    /** Drop expired results on preview frames without counting them as OCR misses. */
    internal fun expireVisible(nowMs: Long): Set<Long> {
        if (tracks.none { it.shown && expired(it, nowMs) }) return emptySet()
        val expiredIds = HashSet<Long>()
        tracks.removeAll {
            val remove = it.shown && expired(it, nowMs)
            if (remove) expiredIds.add(it.id)
            remove
        }
        return expiredIds
    }

    fun update(
        candidates: List<PriceCandidate>, nowMs: Long, alignToPrint: Boolean = false,
        trackedBoxes: Map<Long, Box> = emptyMap(),
    ): List<TrackedPrice> {
        for (t in tracks) t.history = (t.history shl 1) and windowMask

        val byValue = if (tracks.size >= 8 && candidates.size >= 4) tracks.groupBy { it.value.stripTrailingZeros() } else null
        val matched = HashSet<Track>()
        for (c in candidates.sortedByDescending { it.score }) {
            val eligible = if (byValue == null) tracks else byValue[c.value.stripTrailingZeros()].orEmpty()
            val track = bestMatch(c, eligible, matched, trackedBoxes)
                ?: if (alignToPrint) recoverMovedPrice(c, candidates, eligible, matched, trackedBoxes, nowMs) else null
            if (track == null) {
                val t = Track(
                    id = nextId++, value = c.value,
                    left = c.box.left, top = c.box.top, right = c.box.right, bottom = c.box.bottom,
                    extentLeft = c.box.left - c.extent.left, extentTop = c.box.top - c.extent.top,
                    extentRight = c.extent.right - c.box.right, extentBottom = c.extent.bottom - c.box.bottom,
                    angle = c.angle,
                    height = c.height,
                    score = c.score, hasCurrency = c.hasCurrency, isOld = c.isOld, confident = c.confident,
                    completeSplit = c.splitPrice != null,
                    history = 1, lastSeenMs = nowMs,
                )
                tracks += t
                matched += t
            } else {
                // Optical replay needs a box measured on the OCR frame, not an average of different frames.
                val placement = if (alignToPrint && (track.confident || c.confident)) 1f else smoothing
                track.left += placement * (c.box.left - track.left)
                track.top += placement * (c.box.top - track.top)
                track.right += placement * (c.box.right - track.right)
                track.bottom += placement * (c.box.bottom - track.bottom)
                track.extentLeft += placement * (c.box.left - c.extent.left - track.extentLeft)
                track.extentTop += placement * (c.box.top - c.extent.top - track.extentTop)
                track.extentRight += placement * (c.extent.right - c.box.right - track.extentRight)
                track.extentBottom += placement * (c.extent.bottom - c.box.bottom - track.extentBottom)
                track.angle += placement * (c.angle - track.angle)
                track.height += placement * (c.height - track.height)
                track.score += smoothing * (c.score - track.score)
                track.hasCurrency = track.hasCurrency || c.hasCurrency
                track.isOld = c.isOld
                track.confident = track.confident || c.confident
                track.completeSplit = track.completeSplit || c.splitPrice != null
                track.history = track.history or 1
                track.lastSeenMs = nowMs
                matched += track
            }
        }

        val it = tracks.iterator()
        while (it.hasNext()) {
            val t = it.next()
            if (!t.shown && Integer.bitCount(t.history) >= minHits) t.shown = true
            val shouldRemove = if (t.shown) expired(t, nowMs) else t.history == 0
            if (shouldRemove) it.remove()
        }

        val visible = ArrayList<Track>()
        // Есть уверенная цена (с валютой или копейками) — догадки без валюты не показываем: в соседних кадрах
        // OCR не всегда видит валюту, и голые числа (артикул, размер) успевали проскочить серыми метками.
        val shown = tracks.filter { it.shown }
        val anyConfident = shown.any { it.confident && !it.isOld }
        val priority = compareBy<Track> {
            // Два свежих попадания подряд важнее удерживаемой цены на том же месте.
            if (alignToPrint && it.confident) (it.history and (it.history ushr 1)).countTrailingZeroBits()
            else Int.SIZE_BITS
        }.thenByDescending { Integer.bitCount(it.history) }.thenByDescending { it.score }
        fun position(t: Track) = if (t in matched) t.box else trackedBoxes[t.id] ?: t.box
        val complete = shown.filter { it.completeSplit && it.confident && !it.isOld }
        for (t in shown.filter { it.confident || !anyConfident }.sortedWith(priority)) {
            val box = position(t)
            // A brief loss of centimes must not replace the complete amount at the same spot.
            if (!t.completeSplit && complete.any {
                    t.value.compareTo(it.value.setScale(0, RoundingMode.DOWN)) == 0 && samePlace(position(it), box)
                }) continue
            if (visible.none { samePlace(position(it), box) }) visible += t
        }
        return visible
            .sortedByDescending { it.score }
            .take(maxLabels)
            .map { t ->
                TrackedPrice(t.id, t.value, t.box, t.score, t.hasCurrency, t.isOld, alpha(t, nowMs),
                    t.confident, t.extent, t.angle, t.height, observed = t.lastSeenMs == nowMs)
            }
    }

    private fun recoverMovedPrice(
        candidate: PriceCandidate,
        detections: List<PriceCandidate>,
        eligible: List<Track>,
        matched: Set<Track>,
        trackedBoxes: Map<Long, Box>,
        nowMs: Long,
    ): Track? {
        if (!candidate.confident || detections.count { it.value.compareTo(candidate.value) == 0 } != 1) return null
        val previous = eligible.singleOrNull {
            it.shown && it.confident && it.isOld == candidate.isOld && it.value.compareTo(candidate.value) == 0
        } ?: return null
        if (previous in matched || nowMs - previous.lastSeenMs > holdMs / 2) return null
        val priorBox = trackedBoxes[previous.id] ?: previous.box
        val maxDistance = maxOf(3f * priorBox.height, 0.75f * priorBox.width)
        return previous.takeIf { priorBox.centerDistance(candidate.box) <= maxDistance }
    }

    /** Одно место кадра: рамки сильно пересекаются или центр одной внутри другой. */
    private fun samePlace(a: Box, b: Box): Boolean =
        a.iou(b) > SAME_PLACE_IOU || a.contains(b.centerX, b.centerY) || b.contains(a.centerX, a.centerY)

    private fun holdFor(t: Track): Long = if (t.confident && !t.isOld) confirmedHoldMs else holdMs

    private fun expired(t: Track, nowMs: Long): Boolean = nowMs - t.lastSeenMs >= holdFor(t)

    private fun alpha(t: Track, nowMs: Long): Float {
        val missing = nowMs - t.lastSeenMs
        val hold = holdFor(t)
        val fadeStart = hold - holdMs / 2
        if (missing <= fadeStart) return 1f
        return (1f - (missing - fadeStart).toFloat() / (hold - fadeStart)).coerceIn(0f, 1f)
    }

    private fun bestMatch(
        c: PriceCandidate, candidates: List<Track>, taken: Set<Track>, trackedBoxes: Map<Long, Box>,
    ): Track? {
        var best: Track? = null
        var bestDistance = Float.MAX_VALUE
        for (t in candidates) {
            if (t in taken || t.value.compareTo(c.value) != 0) continue
            val box = trackedBoxes[t.id] ?: t.box
            val distance = box.centerDistance(c.box)
            val near = distance <= NEAR_FACTOR * maxOf(box.height, c.box.height)
            if (!near && box.iou(c.box) < MIN_IOU) continue
            if (distance < bestDistance) {
                best = t
                bestDistance = distance
            }
        }
        return best
    }

    private companion object {
        const val NEAR_FACTOR = 1.5f
        const val MIN_IOU = 0.3f
        const val SAME_PLACE_IOU = 0.3f
    }
}
