package app.dirhamrub.domain.price

import kotlin.math.abs
import kotlin.math.hypot

/** Interpolates screen-space corners across tracking frames and fresh OCR layouts. */
internal class PriceGeometryTransition(initial: FloatArray, nowNs: Long) {
    private val start = initial.copyOf()
    private val target = initial.copyOf()
    private var updatedAt = nowNs
    private var duration = 0L
    private var speedX = 0f
    private var speedY = 0f
    private var leadX = 0f
    private var leadY = 0f

    fun targets(corners: FloatArray): Boolean = target.contentEquals(corners)

    fun retarget(next: FloatArray, nowNs: Long, tracked: Boolean = false, embedded: Boolean = false): Boolean {
        val elapsed = nowNs - updatedAt
        val stationary = next.contentEquals(target) || tracked && next.indices.all { abs(next[it] - target[it]) < 0.25f }
        if (stationary && leadX == 0f && leadY == 0f) {
            speedX = 0f
            speedY = 0f
            return false
        }
        sample(nowNs, start)
        val moved = next.indices.any { abs(next[it] - target[it]) > 1.5f }
        val height = hypot(next[4] - next[0], next[5] - next[1])
        val farFromInk = centerDistance(start, next) > maxOf(12f, height * 1.25f)
        updateLead(next, elapsed, tracked)
        next.copyInto(target)
        // The camera is already displaying this frame. Interpolating from the previous
        // position would expose the underlying digits for another full camera frame.
        if (embedded) next.copyInto(start)
        duration = when {
            embedded -> if (leadX == 0f && leadY == 0f) 0L else 12_000_000L
            !tracked && farFromInk -> 0L
            else -> elapsed.coerceIn(16_000_000L, 40_000_000L)
        }
        updatedAt = nowNs
        return moved
    }

    fun sample(nowNs: Long, out: FloatArray) {
        if (!isMoving(nowNs)) {
            target.copyInto(out)
            return
        }
        val fraction = ((nowNs - updatedAt).toFloat() / duration).coerceIn(0f, 1f)
        val decay = 1f - ((nowNs - updatedAt - duration).toFloat() / SETTLE_NS).coerceIn(0f, 1f)
        for (index in start.indices) {
            val lead = if (index % 2 == 0) leadX else leadY
            out[index] = start[index] + (target[index] - start[index] + lead * decay) * fraction
        }
    }

    fun isMoving(nowNs: Long): Boolean {
        val settle = if (leadX != 0f || leadY != 0f) SETTLE_NS else 0L
        return duration > 0L && nowNs - updatedAt < duration + settle
    }

    private fun centerDistance(from: FloatArray, to: FloatArray): Float =
        hypot(to[2] + to[4] - from[2] - from[4], to[3] + to[5] - from[3] - from[5]) * 0.5f

    private fun updateLead(next: FloatArray, elapsed: Long, tracked: Boolean) {
        val dt = if (tracked && elapsed in 8_000_000L..60_000_000L) elapsed / 1_000_000f else 0f
        val vx = if (dt == 0f) 0f else (next[2] + next[4] - target[2] - target[4]) / (2f * dt)
        val vy = if (dt == 0f) 0f else (next[3] + next[5] - target[3] - target[5]) / (2f * dt)
        val speed = hypot(vx, vy)
        val consistent = speed >= 0.06f && hypot(vx - speedX, vy - speedY) <= speed * 0.55f
        val height = hypot(next[4] - next[0], next[5] - next[1])
        val lookAheadMs = if (consistent) minOf(12f, height * 0.2f / speed, 10f / speed) else 0f
        leadX = vx * lookAheadMs
        leadY = vy * lookAheadMs
        speedX = vx
        speedY = vy
    }

    private companion object {
        const val SETTLE_NS = 20_000_000L
    }
}
