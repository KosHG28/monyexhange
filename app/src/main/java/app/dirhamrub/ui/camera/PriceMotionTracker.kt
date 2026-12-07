package app.dirhamrub.ui.camera

import android.graphics.Matrix
import android.graphics.RectF
import androidx.camera.core.ImageProxy
import app.dirhamrub.domain.price.Box
import app.dirhamrub.domain.price.PriceFeature
import app.dirhamrub.domain.price.PriceLuma
import app.dirhamrub.domain.price.PricePose
import app.dirhamrub.domain.price.PriceTagDetector
import app.dirhamrub.domain.price.PriceTagOutline
import app.dirhamrub.domain.price.fitPricePose
import app.dirhamrub.domain.price.followPrice
import app.dirhamrub.domain.price.priceFeatures
import app.dirhamrub.domain.price.priceTagOutline
import kotlin.math.hypot

/** Replays the frames that arrived while OCR was recognizing a price. Owned by the analysis thread. */
internal class PriceMotionTracker {
    private class Frame(
        val timestamp: Long, val image: PriceLuma, val fromView: Matrix, val toView: Matrix,
    ) {
        var outline: PriceTagOutline? = null
    }

    private class Anchor(
        val timestamp: Long,
        val fromView: Matrix,
        val bounds: RectF,
        var features: List<PriceFeature>,
        val usesOutline: Boolean,
    ) {
        var pose = PricePose(bounds.centerX(), bounds.centerY())
        var lastGoodAt = timestamp
    }

    private val frames = ArrayDeque<Frame>()
    private val anchors = mutableMapOf<Long, Anchor>()
    private val lost = mutableSetOf<Long>()
    private val tagDetector = PriceTagDetector()
    private var row = ByteArray(0)

    fun reset() {
        anchors.clear()
        lost.clear()
        frames.clear()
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
        val buffer = if (frames.size == BUFFERED_FRAMES) frames.removeFirst().image else PriceLuma(width, height)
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
        frames.lastOrNull()?.let { last ->
            anchors.entries.removeAll { (id, anchor) ->
                val expired = !advance(anchor, last, current) && current.timestamp - anchor.lastGoodAt > MOTION_GRACE_NS
                if (expired) lost += id
                expired
            }
        }
        current.outline = anchors.values.firstNotNullOfOrNull {
            if (it.usesOutline && it.lastGoodAt == current.timestamp) priceTagOutline(it.features.map(PriceFeature::position)) else null
        }
        frames += current
        return poses()
    }

    fun sync(labels: List<PriceLabel>, fresh: Set<Long>, timestamp: Long): Map<Long, Matrix?> {
        val visible = labels.filter { it.embedded }.associateBy { it.id }
        anchors.keys.retainAll(visible.keys)
        lost.retainAll(visible.keys)
        val sample = frames.indexOfFirst { it.timestamp == timestamp }
        val freshGeometry = frames.lastOrNull()?.let { it.timestamp - timestamp in 0..MOTION_GRACE_NS } != false
        for (id in fresh) {
            val label = visible[id] ?: continue
            if (sample < 0) {
                fallBackToOcr(id, freshGeometry)
                continue
            }
            val origin = frames[sample]
            val bounds = RectF(label.frame).also { origin.fromView.mapRect(it) }
            val price = Box(bounds.left, bounds.top, bounds.right, bounds.bottom)
            val outline = origin.outline?.takeIf { it.contains(price) }
            val outsideText = outline?.trackingPoints(origin.image)
            val features = outsideText ?: priceFeatures(origin.image, price)
            if (features.size < 2) {
                fallBackToOcr(id, freshGeometry)
                continue
            }
            val anchor = Anchor(timestamp, origin.fromView, bounds, features, usesOutline = outsideText != null)
            var tracked = true
            for (index in sample + 1 until frames.size) {
                if (!advance(anchor, frames[index - 1], frames[index])) {
                    tracked = false
                    break
                }
            }
            if (tracked) {
                anchors[id] = anchor
                lost.remove(id)
            } else {
                fallBackToOcr(id, freshGeometry, failedReplay = true)
            }
        }
        return poses()
    }

    private fun fallBackToOcr(id: Long, freshGeometry: Boolean, failedReplay: Boolean = false) {
        val hadAnchor = anchors.remove(id) != null
        if (freshGeometry) {
            lost.remove(id)
        } else if (hadAnchor || failedReplay) {
            lost.add(id)
        }
    }

    private fun advance(anchor: Anchor, previous: Frame, current: Frame): Boolean {
        if (current.timestamp - anchor.timestamp > MAX_UNCONFIRMED_NS) return false
        val gapMs = (current.timestamp - previous.timestamp) / 1_000_000L
        val radius = (gapMs / 8 + 4).coerceIn(6L, 15L).toInt()
        val tolerance = if (anchor.usesOutline) 8 else (minOf(anchor.bounds.width(), anchor.bounds.height()) * 0.18f).toInt().coerceIn(2, 5)
        anchor.features = followPrice(previous.image, current.image, anchor.features, radius, tolerance)
        if (anchor.features.size < 2) return false
        anchor.pose = fitPricePose(anchor.features, anchor.bounds.centerX(), anchor.bounds.centerY(), anchor.pose)
        anchor.lastGoodAt = current.timestamp
        return true
    }

    private fun poses(): Map<Long, Matrix?> {
        val latest = frames.lastOrNull() ?: return emptyMap()
        return buildMap {
            for ((id, anchor) in anchors) put(id, warp(anchor, latest))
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
        const val BUFFERED_FRAMES = 24
        const val MAX_FRAME_GAP_NS = 180_000_000L
        const val MAX_UNCONFIRMED_NS = 850_000_000L
        const val MOTION_GRACE_NS = 80_000_000L
    }
}
