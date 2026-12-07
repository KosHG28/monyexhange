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
