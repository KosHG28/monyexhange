package app.dirhamrub.ui.camera

import android.graphics.Matrix
import android.graphics.RectF
import app.dirhamrub.domain.price.PriceGeometryTransition

/** Main-thread interpolation in preview coordinates, independent of the current OCR anchor. */
internal class PriceOverlayMotion {
    private val transitions = mutableMapOf<Long, PriceGeometryTransition>()
    private val raw = FloatArray(8)
    private val adjusted = FloatArray(8)
    private val rotation = Matrix()
    private val correction = Matrix()
    private var lastVersion = -1L

    fun clear() {
        transitions.clear()
        lastVersion = -1L
    }

    fun retarget(frame: LabelFrame, nowNs: Long): Boolean {
        val active = HashSet<Long>()
        val sameAnchor = lastVersion == frame.version
        var moved = false
        for (label in frame.labels) {
            if (label.unsure || label.homeAmount == null || !frame.isVisible(label)) continue
            active += label.id
            corners(frame, label)
            val transition = transitions.getOrPut(label.id) { PriceGeometryTransition(raw, nowNs) }
            val tracked = sameAnchor && frame.poses[label.id] != null
            if (transition.retarget(raw, nowNs, tracked, label.embedded)) moved = true
        }
        transitions.keys.retainAll(active)
        lastVersion = frame.version
        return moved
    }

    fun isMoving(nowNs: Long): Boolean = transitions.values.any { it.isMoving(nowNs) }

    /** Correct the current drawing geometry toward the same label's interpolated screen position. */
    fun correction(frame: LabelFrame, label: PriceLabel, nowNs: Long): Matrix? {
        val transition = transitions[label.id] ?: return null
        corners(frame, label)
        // Canvas can receive a new frame before snapshotFlow has retargeted the animation.
        if (label.embedded && !transition.targets(raw)) return null
        transition.sample(nowNs, adjusted)
        if (adjusted.contentEquals(raw)) return null
        return correction.apply {
            setTranslate(
                (adjusted[0] + adjusted[6] - raw[0] - raw[6]) / 2f,
                (adjusted[1] + adjusted[7] - raw[1] - raw[7]) / 2f,
            )
        }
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
        raw[6] = rect.right
        raw[7] = rect.bottom
        if (label.embedded && label.angle != 0f) {
            rotation.setRotate(label.angle, label.pivotX, label.pivotY)
            rotation.mapPoints(raw)
        }
        frame.poses[label.id]?.mapPoints(raw)
    }
}
