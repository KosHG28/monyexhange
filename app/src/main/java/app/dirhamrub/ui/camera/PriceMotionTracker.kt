package app.dirhamrub.ui.camera

import android.graphics.Matrix
import android.graphics.RectF
import androidx.camera.core.ImageProxy
import app.dirhamrub.domain.price.Box
import app.dirhamrub.domain.price.LIVE_CONFIRMED_PRICE_HOLD_MS
import app.dirhamrub.domain.price.PriceFeature
import app.dirhamrub.domain.price.PriceLuma
import app.dirhamrub.domain.price.PricePose
import app.dirhamrub.domain.price.PriceTagDetector
import app.dirhamrub.domain.price.PriceTagOutline
import app.dirhamrub.domain.price.coversPrice
import app.dirhamrub.domain.price.fitPricePose
import app.dirhamrub.domain.price.followPrice
import app.dirhamrub.domain.price.priceFeatures
import app.dirhamrub.domain.price.priceTagOutline
import kotlin.math.hypot

/** Replays the frames that arrived while OCR was recognizing a price. Owned by the analysis thread. */
internal class PriceMotionTracker(private val bufferedFrames: Int = 24) {
    private class Frame(
        val timestamp: Long, val image: PriceLuma, val fromView: Matrix, val toView: Matrix,
    ) {
        var outline: PriceTagOutline? = null
    }

    private class Anchor(
        var confirmedAt: Long,
        var fromView: Matrix,
        val bounds: RectF,
        var reference: RectF,
        var features: List<PriceFeature>,
        val usesOutline: Boolean,
    ) {
        var pose = PricePose(bounds.centerX(), bounds.centerY())
        var lastGoodAt = confirmedAt
    }

    private val frames = ArrayDeque<Frame>()
    private val anchors = mutableMapOf<Long, Anchor>()
    private val lost = mutableSetOf<Long>()
    private val tagDetector = PriceTagDetector()
    private var lastOutlineProbe = -OUTLINE_PROBE_NS
    private var row = ByteArray(0)

    fun reset() {
        anchors.clear()
        lost.clear()
        frames.clear()
        lastOutlineProbe = -OUTLINE_PROBE_NS
    }

    fun hasFreshPose(id: Long): Boolean =
        anchors[id]?.let { it.lastGoodAt == frames.lastOrNull()?.timestamp } == true

    fun findTagInView(region: Box): FloatArray? {
        val frame = frames.lastOrNull() ?: return null
        val area = RectF(region.left, region.top, region.right, region.bottom)
        frame.fromView.mapRect(area)
        val tag = tagDetector.find(frame.image, Box(area.left, area.top, area.right, area.bottom)) ?: return null
        frame.outline = tag
        return tag.coordinates().also { frame.toView.mapPoints(it) }
    }

    fun next(image: ImageProxy, sensorToView: Matrix): Map<Long, Matrix?> {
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
        toView.postConcat(fromView)
        toView.postConcat(sensorToView)
        check(toView.invert(fromView))
        val buffer = if (frames.size == bufferedFrames) frames.removeFirst().image else PriceLuma(width, height)
        val plane = image.planes[0]
        if (row.size < plane.rowStride) row = ByteArray(plane.rowStride)
        val source = plane.buffer.duplicate()
        val position = source.position()
        val length = (width - 1) * step * plane.pixelStride + 1
        for (y in 0 until height) {
            source.position(position + y * step * plane.rowStride)
            source.get(row, 0, length)
            val start = y * width
            for (x in 0 until width) buffer.bytes[start + x] = row[x * step * plane.pixelStride]
        }
        val current = Frame(image.imageInfo.timestamp, buffer, fromView, toView)
        anchors.entries.removeAll { (id, anchor) ->
            val lastGood = if (previous?.timestamp == anchor.lastGoodAt) previous
                else frames.lastOrNull { it.timestamp == anchor.lastGoodAt }
            val tracked = lastGood != null && (lastGood === previous ||
                current.timestamp - anchor.lastGoodAt <= MOTION_GRACE_NS) && advance(anchor, lastGood, current)
            val expired = !tracked && (lastGood == null || current.timestamp - anchor.lastGoodAt > MOTION_GRACE_NS)
            if (expired) lost += id
            expired
        }
        current.outline = anchors.values.firstNotNullOfOrNull {
            if (it.usesOutline && it.lastGoodAt == current.timestamp) priceTagOutline(it.features.map(PriceFeature::position)) else null
        }
        frames += current
        return poses()
    }

    fun sync(labels: List<PriceLabel>, fresh: Set<Long>, timestamp: Long, findOutline: Boolean): Map<Long, Matrix?> {
        val visible = labels.filter { !it.unsure && it.homeAmount != null }.associateBy { it.id }
        anchors.keys.retainAll(visible.keys)
        lost.retainAll(visible.keys)
        val sample = frames.indexOfFirst { it.timestamp == timestamp }
        val freshGeometry = frames.lastOrNull()?.let { it.timestamp - timestamp in 0..MOTION_GRACE_NS } != false
        for (id in fresh) {
            val label = visible[id] ?: continue
            if (sample < 0) {
                fallBackToOcr(label, timestamp, freshGeometry)
                continue
            }
            val origin = frames[sample]
            val bounds = RectF(label.frame).also { origin.fromView.mapRect(it) }
            val price = Box(bounds.left, bounds.top, bounds.right, bounds.bottom)
            val outline = origin.outline?.takeIf { it.coversPrice(price) }
                ?: if (findOutline && label.focused) findPriceOutline(origin, price) else null
            val outsideText = outline?.trackingPoints(origin.image)
            val features = outsideText ?: priceFeatures(origin.image, price)
            if (features.size < 2) {
                fallBackToOcr(label, timestamp, freshGeometry)
                continue
            }
            val anchor = Anchor(timestamp, origin.fromView, bounds, RectF(label.frame), features, usesOutline = outsideText != null)
            var lastGood = origin
            for (index in sample + 1 until frames.size) {
                val current = frames[index]
                if (current.timestamp - lastGood.timestamp > MOTION_GRACE_NS) break
                if (advance(anchor, lastGood, current)) lastGood = current
            }
            if ((frames.lastOrNull()?.timestamp ?: timestamp) - lastGood.timestamp <= MOTION_GRACE_NS) {
                anchors[id] = anchor
                lost.remove(id)
            } else {
                fallBackToOcr(label, timestamp, freshGeometry, failedReplay = true)
            }
        }
        return poses()
    }

    private fun findPriceOutline(frame: Frame, price: Box): PriceTagOutline? {
        if (frame.timestamp - lastOutlineProbe < OUTLINE_PROBE_NS) return null
        lastOutlineProbe = frame.timestamp
        val x = maxOf(price.width, price.height) * 1.15f
        val y = maxOf(price.height * 2.4f, price.width * 0.45f)
        val region = Box(price.left - x, price.top - y, price.right + x, price.bottom + y)
        return tagDetector.find(frame.image, region, price)?.also { frame.outline = it }
    }

    private fun fallBackToOcr(label: PriceLabel, timestamp: Long, freshGeometry: Boolean, failedReplay: Boolean = false) {
        val id = label.id
        val previous = anchors[id]
        val latest = frames.lastOrNull()?.timestamp
        if (previous != null && latest != null && latest - previous.lastGoodAt <= MOTION_GRACE_NS) {
            // A delayed OCR result can change the layout while the previous anchor still follows the same print.
            val rebased = Matrix()
            if (rebased.setRectToRect(label.frame, previous.reference, Matrix.ScaleToFit.FILL)) {
                rebased.postConcat(previous.fromView)
                previous.fromView = rebased
                previous.reference = RectF(label.frame)
                previous.confirmedAt = maxOf(previous.confirmedAt, timestamp)
                return
            }
        }
        val hadAnchor = anchors.remove(id) != null
        if (freshGeometry) {
            lost.remove(id)
        } else if (hadAnchor || failedReplay) {
            lost.add(id)
        }
    }

    private fun advance(anchor: Anchor, previous: Frame, current: Frame): Boolean {
        if (current.timestamp - anchor.confirmedAt > MAX_UNCONFIRMED_NS) return false
        val gapMs = (current.timestamp - previous.timestamp) / 1_000_000L
        val radius = (gapMs / 8 + 4).coerceIn(6L, 15L).toInt()
        val tolerance = if (anchor.usesOutline) 8 else (minOf(anchor.bounds.width(), anchor.bounds.height()) * 0.18f).toInt().coerceIn(2, 5)
        val features = followPrice(previous.image, current.image, anchor.features, radius, tolerance)
        if (features.size < 2) return false
        anchor.features = features
        anchor.pose = fitPricePose(features, anchor.bounds.centerX(), anchor.bounds.centerY(), anchor.pose)
        anchor.lastGoodAt = current.timestamp
        return true
    }

    private fun poses(): Map<Long, Matrix?> {
        return buildMap {
            for ((id, anchor) in anchors) {
                val frame = frames.lastOrNull { it.timestamp == anchor.lastGoodAt } ?: continue
                put(id, warp(anchor, frame))
            }
            for (id in lost) put(id, null)
        }
    }

    private fun warp(anchor: Anchor, latest: Frame): Matrix {
        val (x, y, a, b) = anchor.pose
        val cx = anchor.bounds.centerX()
        val cy = anchor.bounds.centerY()
        val similarity = Matrix().apply {
            setValues(floatArrayOf(a, -b, x - a * cx + b * cy, b, a, y - b * cx - a * cy, 0f, 0f, 1f))
        }
        val delta = perspective(anchor, similarity) ?: similarity
        return Matrix(anchor.fromView).apply {
            postConcat(delta)
            postConcat(latest.toView)
        }
    }

    private fun perspective(anchor: Anchor, similarity: Matrix): Matrix? {
        if (!anchor.usesOutline || anchor.features.size != 4) return null
        val before = priceTagOutline(anchor.features.map(PriceFeature::origin)) ?: return null
        val after = priceTagOutline(anchor.features.map(PriceFeature::position)) ?: return null
        val warp = Matrix()
        if (!warp.setPolyToPoly(before.coordinates(), 0, after.coordinates(), 0, 4)) return null
        val b = anchor.bounds
        val projected = floatArrayOf(b.left, b.top, b.right, b.top, b.right, b.bottom, b.left, b.bottom)
        val expected = projected.copyOf()
        warp.mapPoints(projected)
        similarity.mapPoints(expected)
        val tolerance = maxOf(3f, b.height() * 0.38f)
        return warp.takeIf {
            (projected.indices step 2).all { i ->
                hypot(projected[i] - expected[i], projected[i + 1] - expected[i + 1]) <= tolerance
            }
        }
    }

    private companion object {
        const val TRACK_WIDTH = 480
        const val MAX_FRAME_GAP_NS = 460_000_000L
        const val MAX_UNCONFIRMED_NS = LIVE_CONFIRMED_PRICE_HOLD_MS * 1_000_000L
        const val MOTION_GRACE_NS = 260_000_000L
        const val OUTLINE_PROBE_NS = 320_000_000L
    }
}
