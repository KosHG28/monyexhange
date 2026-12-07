package app.dirhamrub.domain.price

/** Search around the reticle, clear of the controls and the result card. */
internal fun moroccanFocusWindow(width: Float, height: Float, top: Float, bottom: Float, tapX: Float? = null, tapY: Float? = null): Box? {
    val visibleBottom = height - bottom
    val visibleHeight = visibleBottom - top
    if (width <= 0f || visibleHeight <= 0f) return null
    val centerX = tapX ?: width / 2f
    val centerY = tapY ?: (top + visibleBottom) / 2f
    val reachX = width * if (tapX == null) 0.44f else 0.35f
    val reachY = maxOf(width * 0.43f, visibleHeight * 0.32f)
    return Box(maxOf(0f, centerX - reachX), maxOf(top, centerY - reachY), minOf(width, centerX + reachX),
        minOf(visibleBottom, centerY + reachY))
}

/** Extra OCR passes are throttled and stop as soon as the reticle has a readable price. */
internal data class MoroccanFocusPass(val angle: Float = 0f, val invert: Boolean = false)

internal class MoroccanFocusRetry {
    private var missing = false
    private var lastRetry = -RETRY_INTERVAL_MS
    private var attempt = 0

    fun restart() {
        missing = true
        lastRetry = -RETRY_INTERVAL_MS
        attempt = 0
    }

    fun observed(found: Boolean) {
        missing = !found
        if (found) attempt = 0
    }

    fun nextPass(nowMs: Long): MoroccanFocusPass? {
        if (!missing || nowMs - lastRetry < RETRY_INTERVAL_MS) return null
        lastRetry = nowMs
        return passes[attempt].also { attempt = (attempt + 1) % passes.size }
    }

    private companion object {
        const val RETRY_INTERVAL_MS = 320L
        val passes = listOf(
            MoroccanFocusPass(), MoroccanFocusPass(invert = true),
            MoroccanFocusPass(-35f), MoroccanFocusPass(35f), MoroccanFocusPass(-45f), MoroccanFocusPass(45f),
        )
    }
}
