package app.dirhamrub.domain.price

import java.math.BigDecimal

/** Repeated secondary reads can correct the digits of a price localized by the primary OCR. */
internal class PriceReadingConsensus {
    private data class Reading(val primary: PriceCandidate, val amount: BigDecimal, val atMs: Long) {
        fun matches(candidate: PriceCandidate, nowMs: Long): Boolean =
            nowMs - atMs in 0L..MAX_AGE_MS && candidate.confident && !candidate.isOld &&
                primary.sourceCurrency == candidate.sourceCurrency && primary.needsCurrencyChoice == candidate.needsCurrencyChoice &&
                primary.box.iou(candidate.box) >= MIN_OVERLAP && sameAmountRegion(candidate)

        private fun sameAmountRegion(candidate: PriceCandidate): Boolean {
            val split = primary.splitPrice
            val other = candidate.splitPrice
            if (split == null && other == null) return primary.value.compareTo(candidate.value) == 0
            return split != null && other != null && split.whole.box.iou(other.whole.box) >= MIN_OVERLAP &&
                split.cents.box.iou(other.cents.box) >= MIN_OVERLAP
        }
    }

    private var previous: Reading? = null
    private var confirmed: Reading? = null

    fun reset() {
        previous = null
        confirmed = null
    }

    fun record(candidate: PriceCandidate, amount: BigDecimal, atMs: Long) {
        if (!candidate.confident || candidate.isOld) return
        val reading = Reading(candidate, amount, atMs)
        val last = previous
        if (last != null && atMs > last.atMs && last.matches(candidate, atMs) && last.amount.compareTo(amount) == 0) {
            confirmed = reading
        }
        previous = reading
    }

    fun apply(candidate: PriceCandidate, nowMs: Long): PriceCandidate {
        val reading = confirmed?.takeIf { it.matches(candidate, nowMs) } ?: return candidate
        return candidate.copy(value = reading.amount, score = candidate.score + 0.25f)
    }

    private companion object {
        const val MAX_AGE_MS = 1_500L
        const val MIN_OVERLAP = 0.6f
    }
}
