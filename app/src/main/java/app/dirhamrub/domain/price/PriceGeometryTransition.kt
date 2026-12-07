package app.dirhamrub.domain.price

/** Interpolates three screen-space corners across tracking frames and fresh OCR layouts. */
internal class PriceGeometryTransition(initial: FloatArray, nowNs: Long) {
    private val start = initial.copyOf()
    private val target = initial.copyOf()
    private var updatedAt = nowNs
    private var duration = 0L

    fun retarget(next: FloatArray, nowNs: Long) {
        if (next.contentEquals(target)) return
        sample(nowNs, start)
        next.copyInto(target)
        duration = (nowNs - updatedAt).coerceIn(16_000_000L, 40_000_000L)
        updatedAt = nowNs
    }

    fun sample(nowNs: Long, out: FloatArray) {
        if (!isMoving(nowNs)) {
            target.copyInto(out)
            return
        }
        val fraction = ((nowNs - updatedAt).toFloat() / duration).coerceIn(0f, 1f)
        for (index in start.indices) {
            out[index] = start[index] + (target[index] - start[index]) * fraction
        }
    }

    fun isMoving(nowNs: Long): Boolean = duration > 0L && nowNs - updatedAt < duration
}
