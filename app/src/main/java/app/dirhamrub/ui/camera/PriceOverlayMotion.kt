package app.dirhamrub.ui.camera

import android.graphics.Matrix
import android.graphics.RectF
import app.dirhamrub.domain.price.PriceGeometryTransition

/** Main-thread interpolation in preview coordinates, independent of the current OCR anchor. */
internal class PriceOverlayMotion {
    private val transitions = mutableMapOf<Long, PriceGeometryTransition>()
    private val raw = FloatArray(6)
    private val adjusted = FloatArray(6)
    private val rotation = Matrix()
    private val correction = Matrix()

    fun clear() = transitions.clear()

    fun retarget(frame: LabelFrame, nowNs: Long) {
        val active = HashSet<Long>()
        for (label in frame.labels) {
            if (!label.embedded || !frame.isVisible(label)) continue
            active += label.id
            corners(frame, label)
            transitions.getOrPut(label.id) { PriceGeometryTransition(raw, nowNs) }.retarget(raw, nowNs)
        }
        transitions.keys.retainAll(active)
    }

    fun isMoving(nowNs: Long): Boolean = transitions.values.any { it.isMoving(nowNs) }

    /** Correct the current drawing geometry toward the same label's interpolated screen position. */
    fun correction(frame: LabelFrame, label: PriceLabel, nowNs: Long): Matrix? {
        if (!label.embedded) return null
        val transition = transitions[label.id] ?: return null
        corners(frame, label)
        transition.sample(nowNs, adjusted)
        if (adjusted.contentEquals(raw)) return null
        return correction.takeIf { it.setPolyToPoly(raw, 0, adjusted, 0, 3) }
    }

    fun bounds(frame: LabelFrame, label: PriceLabel, nowNs: Long, original: Boolean = false): RectF =
        frame.bounds(label, original).also { rect -> correction(frame, label, nowNs)?.mapRect(rect) }

    private fun corners(frame: LabelFrame, label: PriceLabel) {
        val rect = label.pill
        raw[0] = rect.left
        raw[1] = rect.top
        raw[2] = rect.right
        raw[3] = rect.top
        raw[4] = rect.left
        raw[5] = rect.bottom
        if (label.angle != 0f) {
            rotation.setRotate(label.angle, label.pivotX, label.pivotY)
            rotation.mapPoints(raw)
        }
        frame.poses[label.id]?.mapPoints(raw)
    }
}
