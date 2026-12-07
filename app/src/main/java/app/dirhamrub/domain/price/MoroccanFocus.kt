package app.dirhamrub.domain.price

/** Search around the reticle, clear of the controls and the result card. */
internal fun moroccanFocusWindow(width: Float, height: Float, top: Float, bottom: Float): Box? {
    val visibleBottom = height - bottom
    val visibleHeight = visibleBottom - top
    if (width <= 0f || visibleHeight <= 0f) return null
    val center = (top + visibleBottom) / 2f
    val reach = maxOf(width * 0.43f, visibleHeight * 0.32f)
    return Box(width * 0.06f, maxOf(top, center - reach), width * 0.94f, minOf(visibleBottom, center + reach))
}

/** Extra OCR passes are throttled and stop as soon as the reticle has a readable price. */
internal class MoroccanFocusRetry {
    private var missing = false
    private var lastRetry = -RETRY_INTERVAL_MS
    private var attempt = 0

    fun observed(found: Boolean) {
        missing = !found
        if (found) attempt = 0
    }

    fun nextAngle(nowMs: Long): Float? {
        if (!missing || nowMs - lastRetry < RETRY_INTERVAL_MS) return null
        lastRetry = nowMs
        return angles[attempt].also { attempt = (attempt + 1) % angles.size }
    }

    private companion object {
        const val RETRY_INTERVAL_MS = 320L
        val angles = floatArrayOf(0f, -35f, 35f, -45f, 45f)
    }
}
