package app.dirhamrub.domain.price

import app.dirhamrub.domain.wallet.Currency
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
    /** This OCR frame measured new geometry. A matching crop only confirms the amount. */
    val observed: Boolean = true,
    val sourceCurrency: Currency? = null,
    val needsCurrencyChoice: Boolean = false,
)

/**
 * Стабилизирует цены между кадрами:
 * - у подтверждённой живой метки сначала проверяет место печати с учётом оптического движения;
 * - новое значение в этом месте принимает после двух согласованных чтений;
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
        var value: BigDecimal,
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
        var sourceCurrency: Currency?,
        val needsCurrencyChoice: Boolean,
        var history: Int,
        var lastSeenMs: Long,
        var shown: Boolean = false,
    ) {
        // A close-up can omit the marker. It may confirm a known amount but cannot relabel it.
        fun accepts(c: PriceCandidate): Boolean {
            if (!c.hasCurrency && !c.needsCurrencyChoice && hasCurrency) return value.compareTo(c.value) == 0
            return needsCurrencyChoice == c.needsCurrencyChoice &&
                (sourceCurrency == c.sourceCurrency || !hasCurrency && !shown)
        }

        var pendingValue: BigDecimal? = null
        var pendingAt = 0L
        var lastPrintMs = lastSeenMs
        val lastEvidenceMs: Long get() = maxOf(lastSeenMs, lastPrintMs)
        val box: Box get() = Box(left, top, right, bottom)
        val extent: Box get() = Box(left - extentLeft, top - extentTop, right + extentRight, bottom + extentBottom)
    }

    private val tracks = ArrayList<Track>()
    private var nextId = 1L
    private val windowMask = (1 shl window) - 1

    fun clear() {
        tracks.clear()
    }

    internal fun forget(ids: Set<Long>) {
        tracks.removeAll { it.id in ids }
    }

    /** Первая находка ещё не видна. Её координаты нужны для сопоставления со вторым кадром OCR. */
    internal data class Pending(
        val id: Long, val value: BigDecimal, val box: Box, val extent: Box, val currency: Currency?,
    )

    internal fun pending(): List<Pending> = tracks.asSequence()
        .filter { !it.shown && it.confident && !it.isOld && it.history and 1 == 1 }
        .sortedByDescending { it.score }
        .take(maxLabels)
        .map { Pending(it.id, it.value, it.box, it.extent, it.sourceCurrency) }
        .toList()

    internal fun needsVerification(id: Long): Boolean =
        tracks.any { it.id == id && it.pendingValue != null }

    internal fun missedSurvey(id: Long, nowMs: Long): Boolean =
        tracks.any { it.id == id && nowMs - it.lastSeenMs >= confirmedHoldMs / 2 }

    /** Only a match against the original digits can bridge an OCR gap. Corners alone can follow a shelf. */
    internal fun confirmPrints(ids: Set<Long>, nowMs: Long): Set<Long> {
        if (ids.isEmpty()) return emptySet()
        val confirmed = HashSet<Long>()
        for (t in tracks) {
            if (t.id in ids && t.shown && t.confident && !t.isOld && t.pendingValue == null && !expired(t, nowMs)) {
                t.lastPrintMs = nowMs
                confirmed += t.id
            }
        }
        return confirmed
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
        verificationId: Long? = null,
    ): List<TrackedPrice> {
        // A close-up is evidence about exactly one price. It must not discover new tags,
        // age the histories of its neighbours or count as a second read of those tags.
        val scanned = if (verificationId == null) tracks else tracks.filter { it.id == verificationId && it.shown }
        for (t in scanned) t.history = (t.history shl 1) and windowMask

        val matched = HashSet<Track>()
        val measured = HashSet<Track>()
        for (c in candidates.sortedByDescending { it.score }) {
            val printed = if (alignToPrint && c.confident && !c.isOld) {
                scanned.filter { it.shown && it.confident && !it.isOld && it !in matched && it.accepts(c) }
                    .maxByOrNull { (trackedBoxes[it.id] ?: it.box).iou(c.box) }
                    ?.takeIf { (trackedBoxes[it.id] ?: it.box).iou(c.box) >= PRINT_OVERLAP }
            } else null
            if (verificationId != null && printed == null) continue
            val track = printed ?: bestMatch(c, scanned, matched, trackedBoxes)
                ?: if (alignToPrint) recoverMovedPrice(c, candidates, scanned, matched, trackedBoxes, nowMs) else null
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
                    sourceCurrency = c.sourceCurrency, needsCurrencyChoice = c.needsCurrencyChoice,
                    history = 1, lastSeenMs = nowMs,
                )
                tracks += t
                matched += t
                measured += t
            } else {
                val digitsOnly = track.hasCurrency && !c.hasCurrency && !c.isOld && alignToPrint &&
                    trackedBoxes[track.id]?.let { it.iou(c.box) >= PRINT_OVERLAP } == true
                if ((verificationId != null || digitsOnly) && track.value.compareTo(c.value) == 0) {
                    // A close-up or a survey missing the currency confirms only the digits.
                    // Keep the full label and its camera-frame reference.
                    track.pendingValue = null
                    track.history = track.history or 1
                    track.lastSeenMs = nowMs
                    matched += track
                    continue
                }
                if (track.value.compareTo(c.value) != 0) {
                    // A single bad digit must not move the anchor or extend the old amount's lifetime.
                    val repeated = track.pendingValue?.compareTo(c.value) == 0 &&
                        nowMs - track.pendingAt in 1..confirmedHoldMs
                    track.pendingValue = c.value
                    track.pendingAt = nowMs
                    if (!repeated || track.lostFraction(c) && !expired(track, nowMs)) {
                        matched += track
                        continue
                    }
                    track.value = c.value
                    track.completeSplit = false
                    track.hasCurrency = false
                    track.history = 0b11 and windowMask
                }
                track.pendingValue = null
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
                if (c.sourceCurrency != null) track.sourceCurrency = c.sourceCurrency
                track.hasCurrency = track.hasCurrency || c.hasCurrency
                track.isOld = c.isOld
                track.confident = track.confident || c.confident
                track.completeSplit = track.completeSplit || c.splitPrice != null
                track.history = track.history or 1
                track.lastSeenMs = nowMs
                matched += track
                measured += track
            }
        }

        val it = tracks.iterator()
        while (it.hasNext()) {
            val t = it.next()
            if (t !in matched && (verificationId == null || verificationId == t.id)) t.pendingValue = null
            if (!t.shown && Integer.bitCount(t.history) >= minHits) t.shown = true
            val shouldRemove = if (t.shown) expired(t, nowMs) else t.history == 0
            if (shouldRemove) it.remove()
        }

        // The old anchor will disappear as soon as its replacement is rendered. Retire the
        // old currency now so it cannot reappear at its original, pre-pan coordinates.
        if (verificationId == null) tracks.removeAll { old ->
            old !in matched && measured.any { fresh ->
                fresh.shown && fresh.hasCurrency && fresh.isOld == old.isOld &&
                    (fresh.sourceCurrency != old.sourceCurrency || fresh.needsCurrencyChoice != old.needsCurrencyChoice) &&
                    samePlace(trackedBoxes[old.id] ?: old.box, fresh.box)
            }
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
        fun position(t: Track) = if (t in measured) t.box else trackedBoxes[t.id] ?: t.box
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
                    t.confident, t.extent, t.angle, t.height, observed = t in measured,
                    sourceCurrency = t.sourceCurrency, needsCurrencyChoice = t.needsCurrencyChoice)
            }
    }

    /** A partial read of 28.95 can look like 28 or 2895. Keep the complete print until it expires. */
    private fun Track.lostFraction(candidate: PriceCandidate): Boolean {
        if (candidate.splitPrice != null || !completeSplit && value.stripTrailingZeros().scale() <= 0) return false
        return candidate.value.compareTo(value.setScale(0, RoundingMode.DOWN)) == 0 ||
            candidate.value.compareTo(value.movePointRight(value.scale())) == 0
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
            it.shown && it.confident && it.accepts(candidate) && it.isOld == candidate.isOld && it.value.compareTo(candidate.value) == 0
        } ?: return null
        // A live survey can take longer than the ordinary short hold. Reuse an unambiguous
        // nearby label, unless the original print is still independently visible.
        val stillVisible = previous.lastPrintMs > previous.lastSeenMs && nowMs - previous.lastPrintMs < PRINT_RECENCY_MS
        if (previous in matched || expired(previous, nowMs) || stillVisible) return null
        val priorBox = trackedBoxes[previous.id] ?: previous.box
        val maxDistance = maxOf(3f * priorBox.height, 0.75f * priorBox.width)
        return previous.takeIf { priorBox.centerDistance(candidate.box) <= maxDistance }
    }

    /** Одно место кадра: рамки сильно пересекаются или центр одной внутри другой. */
    private fun samePlace(a: Box, b: Box): Boolean =
        a.iou(b) > SAME_PLACE_IOU || a.contains(b.centerX, b.centerY) || b.contains(a.centerX, a.centerY)

    private fun holdFor(t: Track): Long = if (t.confident && !t.isOld) confirmedHoldMs else holdMs

    private fun expired(t: Track, nowMs: Long): Boolean = nowMs - t.lastEvidenceMs >= holdFor(t)

    private fun alpha(t: Track, nowMs: Long): Float {
        val missing = nowMs - t.lastEvidenceMs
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
            if (t in taken || !t.accepts(c) || t.value.compareTo(c.value) != 0) continue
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
        const val PRINT_RECENCY_MS = 180L
        const val PRINT_OVERLAP = 0.55f
        const val NEAR_FACTOR = 1.5f
        const val MIN_IOU = 0.3f
        const val SAME_PLACE_IOU = 0.3f
    }
}
