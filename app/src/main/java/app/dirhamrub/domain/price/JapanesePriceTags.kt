package app.dirhamrub.domain.price

import java.math.BigDecimal

internal enum class JapaneseTax { INCLUDED, EXCLUDED }

private const val INCLUDED = "税\\s*込(?:み)?|内\\s*税"
private const val EXCLUDED = "税\\s*抜(?:き)?|外\\s*税|本\\s*体\\s*価\\s*格"
private const val TAX = "(?<included>$INCLUDED)|(?<excluded>$EXCLUDED)"
private val taxMarker = Regex("(?:$INCLUDED|$EXCLUDED)")
private val taxBefore = Regex("""(?:$TAX)[\s:：)）]*[¥￥]?\s*$""")
private val taxAfter = Regex("""^\s*円?\s*[(（]?\s*(?:$TAX)\s*[)）]?\s*[*＊]?\s*$""")
private val taxRates = listOf(BigDecimal("1.08"), BigDecimal("1.10"))

internal fun hasJapaneseTaxMarker(text: String): Boolean = taxMarker.containsMatchIn(text)

internal fun japaneseTax(before: String, after: String): JapaneseTax? =
    (taxBefore.find(before) ?: taxAfter.find(after))?.let {
        if (it.groups["included"] != null) JapaneseTax.INCLUDED else JapaneseTax.EXCLUDED
    }

/** Match two printed amounts on the same tag. The displayed value always comes from the tag. */
internal fun isJapaneseTaxPair(
    base: BigDecimal, baseBox: Box, total: BigDecimal, totalBox: Box, sameBlock: Boolean,
): Boolean {
    val height = maxOf(baseBox.height, totalBox.height)
    if (baseBox.gap(totalBox) > height * 3f) return false
    val below = totalBox.centerY > baseBox.centerY &&
        minOf(baseBox.right, totalBox.right) > maxOf(baseBox.left, totalBox.left)
    val onSameLine = sameBlock &&
        minOf(baseBox.bottom, totalBox.bottom) - maxOf(baseBox.top, totalBox.top) >= height * 0.3f
    return (below || onSameLine) && total > base && taxRates.any { (base.multiply(it) - total).abs() < BigDecimal.ONE }
}
