package app.dirhamrub.ui.camera

import android.graphics.Matrix
import android.graphics.RectF
import androidx.camera.core.ImageProxy
import app.dirhamrub.domain.price.Box
import app.dirhamrub.domain.price.PriceFeature
import app.dirhamrub.domain.price.PriceLuma
import app.dirhamrub.domain.price.followPrice
import app.dirhamrub.domain.price.priceFeatures
import kotlin.math.hypot

/** Replays the frames that arrived while OCR was recognizing a price. Owned by the analysis thread. */
internal class PriceMotionTracker {
    private class Frame(
        val timestamp: Long, val image: PriceLuma, val fromView: Matrix, val toView: Matrix,
    )

    private class Anchor(
        val timestamp: Long,
        val fromView: Matrix,
        val bounds: RectF,
        val drawingBounds: RectF,
        var features: List<PriceFeature>,
    )

    private val frames = ArrayDeque<Frame>()
    private val anchors = mutableMapOf<Long, Anchor?>()
    private var row = ByteArray(0)

    fun reset() {
        anchors.clear()
        frames.clear()
    }

    fun next(image: ImageProxy, sensorToView: Matrix): Map<Long, Matrix?> {
        val step = (image.width + TRACK_WIDTH - 1) / TRACK_WIDTH
        val width = image.width / step
        val height = image.height / step
        val previous = frames.lastOrNull()
        if (previous != null && (previous.image.width != width || previous.image.height != height ||
                image.imageInfo.timestamp - previous.timestamp !in 1L..MAX_FRAME_GAP_NS)) {
            frames.clear()
            anchors.replaceAll { _, _ -> null }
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
            for (entry in anchors.entries) {
                val anchor = entry.value ?: continue
                entry.setValue(anchor.takeIf { advance(anchor, last, current) })
            }
        }
        frames += current
        return poses()
    }

    fun sync(labels: List<PriceLabel>, fresh: Set<Long>, timestamp: Long): Map<Long, Matrix?> {
        val visible = labels.filter { it.embedded }.associateBy { it.id }
        anchors.keys.retainAll(visible.keys)
        val sample = frames.indexOfFirst { it.timestamp == timestamp }
        for (id in fresh) {
            val label = visible[id] ?: continue
            // An old OCR result can still confirm a value, but has no reliable position if its frame is gone.
            if (sample < 0) {
                anchors[id] = null
                continue
            }
            val origin = frames[sample]
            val bounds = RectF(label.frame).also { origin.fromView.mapRect(it) }
            val features = priceFeatures(origin.image, Box(bounds.left, bounds.top, bounds.right, bounds.bottom))
            if (features.size < 2) {
                // Small or flat print can still use the OCR position until motion is detectable.
                anchors.remove(id)
                continue
            }
            val drawingBounds = RectF(label.feather)
            if (label.angle != 0f) {
                Matrix().apply { setRotate(label.angle, label.pivotX, label.pivotY) }.mapRect(drawingBounds)
            }
            origin.fromView.mapRect(drawingBounds)
            val anchor = Anchor(timestamp, origin.fromView, bounds, drawingBounds, features)
            var tracked = true
            for (index in sample + 1 until frames.size) {
                if (!advance(anchor, frames[index - 1], frames[index])) {
                    tracked = false
                    break
                }
            }
            anchors[id] = anchor.takeIf { tracked }
        }
        return poses()
    }

    private fun advance(anchor: Anchor, previous: Frame, current: Frame): Boolean {
        if (current.timestamp - anchor.timestamp > MAX_UNCONFIRMED_NS) return false
        val gapMs = (current.timestamp - previous.timestamp) / 1_000_000L
        val radius = (gapMs / 8 + 4).coerceIn(6L, 15L).toInt()
        val tolerance = (minOf(anchor.bounds.width(), anchor.bounds.height()) * 0.18f).toInt().coerceIn(2, 5)
        anchor.features = followPrice(previous.image, current.image, anchor.features, radius, tolerance)
        return anchor.features.size >= 2
    }

    private fun poses(): Map<Long, Matrix?> {
        val latest = frames.lastOrNull() ?: return emptyMap()
        val result = anchors.mapValues { (_, anchor) -> anchor?.let { warp(it, latest) } }
        // A bad fit is a lost anchor. A later fresh OCR result may acquire it again.
        for ((id, pose) in result) if (pose == null) anchors[id] = null
        return result
    }

    private fun warp(anchor: Anchor, latest: Frame): Matrix? {
        val features = anchor.features
        val from = FloatArray(features.size * 2)
        val to = FloatArray(from.size)
        for ((index, feature) in features.withIndex()) {
            from[index * 2] = feature.origin.x.toFloat()
            from[index * 2 + 1] = feature.origin.y.toFloat()
            to[index * 2] = feature.position.x.toFloat()
            to[index * 2 + 1] = feature.position.y.toFloat()
        }
        val delta = Matrix()
        fun validWarp(): Boolean = plausible(delta, anchor.bounds, latest.image, requireCenter = true) &&
            plausible(delta, anchor.drawingBounds, latest.image, requireCenter = false)
        if (!delta.setPolyToPoly(from, 0, to, 0, features.size) || !validWarp()) {
            // Two reliable points still capture rotation and scale when the perspective fit is unstable.
            val first = features.indices.minBy { from[it * 2] }
            val last = features.indices.maxBy {
                hypot(from[it * 2] - from[first * 2], from[it * 2 + 1] - from[first * 2 + 1])
            }
            val pairFrom = floatArrayOf(from[first * 2], from[first * 2 + 1], from[last * 2], from[last * 2 + 1])
            val pairTo = floatArrayOf(to[first * 2], to[first * 2 + 1], to[last * 2], to[last * 2 + 1])
            if (!delta.setPolyToPoly(pairFrom, 0, pairTo, 0, 2) || !validWarp()) return null
        }
        return Matrix(anchor.fromView).apply {
            postConcat(delta)
            postConcat(latest.toView)
        }
    }

    private fun plausible(matrix: Matrix, bounds: RectF, image: PriceLuma, requireCenter: Boolean): Boolean {
        val corners = floatArrayOf(
            bounds.left, bounds.top, bounds.right, bounds.top,
            bounds.right, bounds.bottom, bounds.left, bounds.bottom,
        )
        matrix.mapPoints(corners)
        if (corners.any { !it.isFinite() }) return false
        for (i in 0..3) {
            val a = i * 2
            val b = ((i + 1) % 4) * 2
            val c = ((i + 2) % 4) * 2
            val dx = corners[b] - corners[a]
            val dy = corners[b + 1] - corners[a + 1]
            val scale = hypot(dx, dy) / if (i % 2 == 0) bounds.width() else bounds.height()
            if (scale !in 0.58f..1.7f ||
                dx * (corners[c + 1] - corners[b + 1]) - dy * (corners[c] - corners[b]) <= 0f) return false
        }
        val x = corners[0] + (corners[4] - corners[0]) / 2f
        val y = corners[1] + (corners[5] - corners[1]) / 2f
        return !requireCenter || (x in 0f..image.width.toFloat() && y in 0f..image.height.toFloat())
    }

    private companion object {
        const val TRACK_WIDTH = 480
        const val BUFFERED_FRAMES = 24
        const val MAX_FRAME_GAP_NS = 180_000_000L
        const val MAX_UNCONFIRMED_NS = 850_000_000L
    }
}
