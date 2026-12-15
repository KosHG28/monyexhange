package app.dirhamrub.ui.camera

import android.graphics.Matrix
import android.graphics.RectF
import androidx.camera.core.ImageProxy
import androidx.core.graphics.ColorUtils
import app.dirhamrub.domain.price.Box
import app.dirhamrub.domain.price.MAX_FRAME_GAP_NS
import app.dirhamrub.domain.price.MOTION_GRACE_NS
import app.dirhamrub.domain.price.PriceCandidate
import app.dirhamrub.domain.price.PriceFeature
import app.dirhamrub.domain.price.PriceLuma
import app.dirhamrub.domain.price.PriceLumaSampler
import app.dirhamrub.domain.price.PriceMotion
import app.dirhamrub.domain.price.PricePose
import app.dirhamrub.domain.price.PriceTagDetector
import app.dirhamrub.domain.price.PriceTagOutline
import app.dirhamrub.domain.price.PriceTracker
import app.dirhamrub.domain.price.coversPrice
import app.dirhamrub.domain.price.priceTagOutline
import java.math.BigDecimal
import kotlin.math.hypot

/** Replays the frames that arrived while OCR was recognizing a price. Owned by the analysis thread. */
internal class PriceMotionTracker(private val bufferedFrames: Int = 24) {
    private class Frame(
        val timestamp: Long, val image: PriceLuma, val fromView: Matrix, val toView: Matrix,
    ) {
        val outlines = mutableListOf<PriceTagOutline>()
    }

    private class Anchor(
        val value: BigDecimal,
        val motion: PriceMotion,
        var fromView: Matrix,
        val bounds: RectF,
        var reference: RectF,
    )

    private val frames = ArrayDeque<Frame>()
    private val anchors = mutableMapOf<Long, Anchor>()
    private val lost = mutableSetOf<Long>()
    private val unanchored = mutableMapOf<Long, Long>()
    private val tagDetector = PriceTagDetector()
    private var pending = emptyList<PriceTracker.Pending>()
    private var pendingAt = 0L
    private var lastOutlineProbe = -OUTLINE_PROBE_NS
    private val sampler = PriceLumaSampler()

    fun reset() {
        pending = emptyList()
        anchors.clear()
        unanchored.clear()
        lost.clear()
        frames.clear()
        lastOutlineProbe = -OUTLINE_PROBE_NS
    }

    fun hasFreshPose(id: Long): Boolean =
        anchors[id]?.let { it.motion.lastGoodAt == frames.lastOrNull()?.timestamp } == true

    fun rememberPending(prices: List<PriceTracker.Pending>, timestamp: Long) {
        pending = prices
        pendingAt = timestamp
    }

    /** Map the first read to the second *capture*, not to the later OCR completion time.
     * Only replay candidates which have an actual second read of the same amount. */
    fun withPending(boxes: Map<Long, Box>, prices: List<PriceCandidate>, timestamp: Long): Map<Long, Box> {
        if (pending.isEmpty() || prices.isEmpty()) return boxes
        val start = frames.indexOfFirst { it.timestamp == pendingAt }
        val end = frames.indexOfFirst { it.timestamp == timestamp }
        if (start < 0 || end <= start) return boxes
        val origin = frames[start]
        val projected = boxes.toMutableMap()
        for (price in pending) {
            if (prices.none { it.confident && !it.isOld && it.value.compareTo(price.value) == 0 &&
                    (it.sourceCurrency == null || price.currency == null || it.sourceCurrency == price.currency)
                }) continue
            val bounds = price.extent.transformed(origin.fromView)
            val motion = PriceMotion(pendingAt, origin.image, bounds, price.box.transformed(origin.fromView))
            if (!motion.canFollow || replay(motion, start, end) !== frames[end]) continue
            if (motion.lastMatchAt != timestamp) continue
            val transform = Matrix(origin.fromView).apply {
                postConcat(motion.pose.transform(bounds.centerX, bounds.centerY))
                postConcat(frames[end].toView)
            }
            projected[price.id] = price.box.transformed(transform)
        }
        return projected
    }

    private fun Box.transformed(transform: Matrix): Box {
        val r = RectF(left, top, right, bottom)
        transform.mapRect(r)
        return Box(r.left, r.top, r.right, r.bottom)
    }

    private fun replay(motion: PriceMotion, start: Int, end: Int): Frame {
        var good = frames[start]
        for (i in start + 1..end) {
            val current = frames[i]
            when (motion.trackFrame(good.image, current.image, current.timestamp)) {
                PriceMotion.State.TRACKED -> good = current
                PriceMotion.State.HELD -> Unit
                PriceMotion.State.LOST -> break
            }
        }
        return good
    }

    fun findTagInView(region: Box, dark: Boolean): FloatArray? {
        val frame = frames.lastOrNull() ?: return null
        val area = RectF(region.left, region.top, region.right, region.bottom)
        frame.fromView.mapRect(area)
        val tag = tagDetector.find(frame.image, Box(area.left, area.top, area.right, area.bottom), dark = dark) ?: return null
        frame.outlines += tag
        return tag.coordinates().also { frame.toView.mapPoints(it) }
    }

    class Update(val poses: Map<Long, Matrix?>, val matchingPrints: Set<Long>)

    fun next(image: ImageProxy, sensorToView: Matrix, labels: List<PriceLabel>): Update {
        // The pipeline owns expiry, including when a crop confirms an amount without a new pose.
        anchors.keys.removeAll { id -> labels.none { it.id == id } }
        unanchored.keys.removeAll { id -> labels.none { it.id == id } }
        lost.removeAll { id -> labels.none { it.id == id } }
        val step = (image.width + TRACK_WIDTH - 1) / TRACK_WIDTH
        val width = image.width / step
        val height = image.height / step
        val previous = frames.lastOrNull()
        if (previous != null && (previous.image.width != width || previous.image.height != height ||
                image.imageInfo.timestamp - previous.timestamp !in 1L..MAX_FRAME_GAP_NS)) {
            frames.clear()
            lost.addAll(anchors.keys)
            anchors.clear()
        }
        val toView = Matrix(image.imageInfo.sensorToBufferTransformMatrix)
        val fromView = Matrix()
        check(toView.invert(fromView))
        toView.setScale(step.toFloat(), step.toFloat())
        val center = sampler.centerOffset(step)
        toView.postTranslate(center, center)
        toView.postConcat(fromView)
        toView.postConcat(sensorToView)
        check(toView.invert(fromView))
        val buffer = if (frames.size == bufferedFrames) frames.removeFirst().image else PriceLuma(width, height)
        val plane = image.planes[0]
        sampler.sample(plane.buffer, plane.rowStride, plane.pixelStride, step, buffer)
        val current = Frame(image.imageInfo.timestamp, buffer, fromView, toView)
        // A featureless label may use its raw OCR coordinates for a short time only.
        unanchored.entries.removeAll { (id, timestamp) ->
            val expired = current.timestamp - timestamp !in 0L..MOTION_GRACE_NS
            if (expired) lost += id
            expired
        }
        anchors.entries.removeAll { (id, anchor) ->
            val motion = anchor.motion
            val lastGood = if (previous?.timestamp == motion.lastGoodAt) previous
                else frames.lastOrNull { it.timestamp == motion.lastGoodAt }
            val expired = lastGood == null ||
                motion.trackFrame(lastGood.image, current.image, current.timestamp) == PriceMotion.State.LOST
            if (expired) lost += id
            expired
        }
        val matches = mutableSetOf<Long>()
        for ((id, anchor) in anchors) {
            if (anchor.motion.lastMatchAt == current.timestamp) matches += id
            if (anchor.motion.usesOutline && anchor.motion.lastGoodAt == current.timestamp) {
                priceTagOutline(anchor.motion.features.map(PriceFeature::position))?.let { current.outlines.add(it) }
            }
        }
        frames += current
        return Update(poses(), matches)
    }

    fun sync(labels: List<PriceLabel>, fresh: Set<Long>, timestamp: Long): Map<Long, Matrix?> {
        val visible = labels.filter { !it.unsure && it.homeAmount != null }.associateBy { it.id }
        anchors.keys.retainAll(visible.keys)
        unanchored.keys.retainAll(visible.keys)
        lost.retainAll(visible.keys)
        val sample = frames.indexOfFirst { it.timestamp == timestamp }
        val freshGeometry = frames.lastOrNull()?.let { it.timestamp - timestamp in 0..MOTION_GRACE_NS } != false
        for ((id, label) in visible) {
            if (id !in fresh) continue
            if (sample < 0) {
                fallBackToOcr(label, timestamp, freshGeometry)
                continue
            }
            val origin = frames[sample]
            val bounds = RectF(label.frame).also { origin.fromView.mapRect(it) }
            val price = Box(bounds.left, bounds.top, bounds.right, bounds.bottom)
            val outline = origin.outlines.firstOrNull { it.coversPrice(price) } ?: findPriceOutline(origin, price, label)
            val outsideText = outline?.trackingPoints(origin.image)
            val digits = RectF(label.box).also { origin.fromView.mapRect(it) }
            val motion = PriceMotion(timestamp, origin.image, price,
                Box(digits.left, digits.top, digits.right, digits.bottom), outsideText)
            if (!motion.canFollow) {
                fallBackToOcr(label, timestamp, freshGeometry)
                continue
            }
            val anchor = Anchor(label.value, motion, origin.fromView, bounds, RectF(label.frame))
            val lastGood = replay(motion, sample, frames.lastIndex)
            val latest = frames.last().timestamp
            val existing = anchors[id]
            // A delayed survey should not rewind a label that is still locked to the current frame.
            val behind = lastGood.timestamp < latest && existing?.motion?.lastMatchAt == latest &&
                existing.value.compareTo(label.value) == 0
            if (!behind && latest - lastGood.timestamp <= MOTION_GRACE_NS) {
                anchors[id] = anchor
                unanchored.remove(id)
                lost.remove(id)
            } else {
                fallBackToOcr(label, timestamp, freshGeometry, failedReplay = true)
            }
        }
        return poses()
    }

    private fun findPriceOutline(frame: Frame, price: Box, label: PriceLabel): PriceTagOutline? {
        if (frame.timestamp - lastOutlineProbe < OUTLINE_PROBE_NS) return null
        lastOutlineProbe = frame.timestamp
        val x = maxOf(price.width, price.height) * 1.15f
        val y = maxOf(price.height * 2.4f, price.width * 0.45f)
        val region = Box(price.left - x, price.top - y, price.right + x, price.bottom + y)
        val dark = label.embedded && ColorUtils.calculateLuminance(label.paper) < ColorUtils.calculateLuminance(label.ink)
        return tagDetector.find(frame.image, region, price, dark)?.also { frame.outlines.add(it) }
    }

    private fun fallBackToOcr(label: PriceLabel, timestamp: Long, freshGeometry: Boolean, failedReplay: Boolean = false) {
        val id = label.id
        val previous = anchors[id]
        val latest = frames.lastOrNull()?.timestamp
        if (previous != null && previous.value.compareTo(label.value) == 0 &&
            latest != null && latest - previous.motion.lastGoodAt <= MOTION_GRACE_NS) {
            // A delayed OCR result can change the layout while the previous anchor still follows the same print.
            val rebased = Matrix()
            if (rebased.setRectToRect(label.frame, previous.reference, Matrix.ScaleToFit.FILL)) {
                rebased.postConcat(previous.fromView)
                previous.fromView = rebased
                previous.reference = RectF(label.frame)
                return
            }
        }
        anchors.remove(id)
        if (freshGeometry && !failedReplay) {
            unanchored[id] = timestamp
            lost.remove(id)
        } else {
            unanchored.remove(id)
            lost.add(id)
        }
    }

    private fun poses(): Map<Long, Matrix?> {
        return buildMap {
            for ((id, anchor) in anchors) {
                val frame = frames.lastOrNull { it.timestamp == anchor.motion.lastGoodAt } ?: continue
                put(id, warp(anchor, frame))
            }
            for (id in lost) put(id, null)
        }
    }

    private fun PricePose.transform(cx: Float, cy: Float): Matrix =
        Matrix().apply {
            setValues(floatArrayOf(a, -b, x - a * cx + b * cy, b, a, y - b * cx - a * cy, 0f, 0f, 1f))
        }

    private fun warp(anchor: Anchor, latest: Frame): Matrix {
        val similarity = anchor.motion.pose.transform(anchor.bounds.centerX(), anchor.bounds.centerY())
        val delta = perspective(anchor, similarity) ?: similarity
        return Matrix(anchor.fromView).apply {
            postConcat(delta)
            postConcat(latest.toView)
        }
    }

    private fun perspective(anchor: Anchor, similarity: Matrix): Matrix? {
        if (!anchor.motion.usesOutline || anchor.motion.features.size != 4) return null
        val before = priceTagOutline(anchor.motion.features.map(PriceFeature::origin)) ?: return null
        val after = priceTagOutline(anchor.motion.features.map(PriceFeature::position)) ?: return null
        val warp = Matrix()
        if (!warp.setPolyToPoly(before.coordinates(), 0, after.coordinates(), 0, 4)) return null
        val b = anchor.bounds
        val projected = floatArrayOf(b.left, b.top, b.right, b.top, b.right, b.bottom, b.left, b.bottom)
        val expected = projected.copyOf()
        warp.mapPoints(projected)
        similarity.mapPoints(expected)
        // In a portrait preview the buffer height can be the *length* of the line.
        // Do not let a moving paper corner displace a well-matched row of digits.
        val shortSide = minOf(b.width(), b.height())
        val tolerance = if (anchor.motion.lastMatchAt == anchor.motion.lastGoodAt) {
            (shortSide * 0.12f).coerceIn(1f, 2f)
        } else maxOf(3f, shortSide * 0.38f)
        return warp.takeIf {
            (projected.indices step 2).all { i ->
                hypot(projected[i] - expected[i], projected[i + 1] - expected[i + 1]) <= tolerance
            }
        }
    }

    private companion object {
        const val TRACK_WIDTH = 480
        const val OUTLINE_PROBE_NS = 320_000_000L
    }
}
