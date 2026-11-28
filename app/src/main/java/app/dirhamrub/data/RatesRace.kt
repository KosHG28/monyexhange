package app.dirhamrub.data

import app.dirhamrub.domain.wallet.OfficialRates
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.LocalDate

/** Give the official source a brief head start. Older usable data are a fallback after both replies. */
internal suspend fun raceRates(
    primary: suspend () -> OfficialRates?,
    mirror: suspend () -> OfficialRates?,
    graceMillis: Long = 1_500,
    minimumDate: LocalDate? = null,
    preferredDate: LocalDate? = minimumDate,
): CbrClient.Fetched? = coroutineScope {
    data class Reply(val official: Boolean, val rates: OfficialRates?) {
        fun fetched() = rates?.let { CbrClient.Fetched(it, if (official) CbrClient.SOURCE_CBR else CbrClient.SOURCE_MIRROR) }
    }
    val replies = Channel<Reply>(capacity = 2)
    fun usable(rates: OfficialRates?) = rates?.takeUnless { minimumDate != null && it.date < minimumDate }
    fun Reply.isFresh() = rates != null && (preferredDate == null || rates.date >= preferredDate)
    val cbr = launch { replies.send(Reply(true, usable(primary()))) }
    val backup = launch { replies.send(Reply(false, usable(mirror()))) }
    try {
        val first = replies.receive()
        if (first.official && first.isFresh()) return@coroutineScope first.fetched()
        val second = if (first.isFresh()) withTimeoutOrNull(graceMillis) { replies.receive() }
        else replies.receive()
        listOfNotNull(first, second).filter { it.rates != null }
            .maxWithOrNull(compareBy<Reply> { it.rates?.date }.thenBy { it.official })?.fetched()
    } finally {
        cbr.cancel()
        backup.cancel()
    }
}
