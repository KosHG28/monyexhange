package app.dirhamrub.domain.price

internal enum class PriceOcrProfile(
    val width: Int,
    val height: Int,
    val minIntervalMs: Long,
    val fullScanIntervalMs: Long,
) {
    FLAGSHIP(1920, 1080, 0, 0),
    BALANCED(1280, 720, 65, 360),
    LIGHT(960, 540, 125, 520),
}

internal fun priceOcrProfile(
    lowRam: Boolean, memoryBytes: Long, processors: Int, mediaClass: Int,
): PriceOcrProfile = when {
    lowRam -> PriceOcrProfile.LIGHT
    mediaClass >= 33 || memoryBytes >= 7_500_000_000L && processors >= 8 -> PriceOcrProfile.FLAGSHIP
    memoryBytes in 1L until 5_000_000_000L || processors <= 4 -> PriceOcrProfile.LIGHT
    else -> PriceOcrProfile.BALANCED
}
