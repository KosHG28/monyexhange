package app.dirhamrub.domain.price

internal enum class PriceOcrProfile(
    val width: Int,
    val height: Int,
    val minIntervalMs: Long,
    val fullScanIntervalMs: Long,
) {
    FLAGSHIP(1920, 1080, 0, 0),
    BALANCED(1280, 720, 65, 360),
    LIGHT(960, 540, 125, 520);

    fun readIntervalMs(hasMotion: Boolean): Long =
        if (hasMotion) maxOf(minIntervalMs, 90L) else minIntervalMs

    fun scanIntervalMs(hasMotion: Boolean): Long =
        if (hasMotion) maxOf(fullScanIntervalMs, 420L) else fullScanIntervalMs
}

internal const val LIVE_CONFIRMED_PRICE_HOLD_MS = 1_200L

/** Full-frame discovery must continue on a shelf even when one price is perfectly tracked. */
internal class PriceScanSchedule(private val profile: PriceOcrProfile) {
    private var lastSurvey = -1_000L
    private val checked = mutableMapOf<Long, Long>()

    fun surveyed(nowMs: Long) {
        lastSurvey = nowMs
    }

    fun surveyDue(nowMs: Long) = nowMs - lastSurvey >= profile.scanIntervalMs(hasMotion = true)

    /** Check new or missed prices at most once per survey. Conflicts take priority. */
    fun verification(
        nowMs: Long, visible: List<Long>, missed: (Long) -> Boolean = { false }, disputed: (Long) -> Boolean,
    ): Long? {
        checked.keys.retainAll(visible)
        if (surveyDue(nowMs)) return null
        val next = visible.firstOrNull { id ->
            disputed(id) && (checked[id] ?: Long.MIN_VALUE) < lastSurvey
        } ?: visible.firstOrNull { it !in checked }
            ?: visible.filter { missed(it) && checked.getValue(it) < lastSurvey }.minByOrNull { checked.getValue(it) }
            ?: return null
        checked[next] = nowMs
        return next
    }
}

internal fun useNativePriceRead(
    hasMotion: Boolean, prefersNative: Boolean, missedReads: Int, canProbe: Boolean, confirmedFocus: Boolean = false,
): Boolean = !hasMotion && (prefersNative && !confirmedFocus || missedReads >= 2 && canProbe)

internal fun priceOcrProfile(
    lowRam: Boolean, memoryBytes: Long, processors: Int, mediaClass: Int,
): PriceOcrProfile = when {
    lowRam -> PriceOcrProfile.LIGHT
    mediaClass >= 33 || memoryBytes >= 7_500_000_000L && processors >= 8 -> PriceOcrProfile.FLAGSHIP
    memoryBytes in 1L until 5_000_000_000L || processors <= 4 -> PriceOcrProfile.LIGHT
    else -> PriceOcrProfile.BALANCED
}
