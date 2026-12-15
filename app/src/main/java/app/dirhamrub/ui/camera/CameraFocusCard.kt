package app.dirhamrub.ui.camera

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import app.dirhamrub.R
import app.dirhamrub.domain.Numbers
import app.dirhamrub.domain.RuDates
import app.dirhamrub.domain.wallet.BankCard
import app.dirhamrub.domain.wallet.CardQuote
import app.dirhamrub.domain.wallet.Currency
import app.dirhamrub.domain.wallet.RateBasis
import app.dirhamrub.domain.wallet.TransferMode
import app.dirhamrub.ui.components.rateLabel
import app.dirhamrub.ui.main.PayIcon
import app.dirhamrub.ui.main.SelectedMark
import app.dirhamrub.ui.theme.AppTheme
import app.dirhamrub.ui.theme.payRowSurface
import java.math.BigDecimal

internal val CAMERA_RESULT_HEIGHT = 122.dp

/** Содержимое карточки фокуса, которое меняется независимо от положения метки в кадре. */
internal data class FocusInfo(
    val id: Long,
    val value: BigDecimal,
    val isOld: Boolean,
    val unsure: Boolean,
    val homeAmount: BigDecimal?,
    val printedCurrency: Currency?,
    val needsCurrencyChoice: Boolean,
)

@Composable
internal fun FocusCard(
    info: FocusInfo,
    spend: Currency,
    home: Currency,
    card: BankCard?,
    quote: CardQuote?,
    referenceRate: BigDecimal?,
    viaUnionPay: Boolean,
    isBest: Boolean,
    onOpen: () -> Unit,
) {
    val colors = AppTheme.colors
    val type = AppTheme.type
    val shape = RoundedCornerShape(20.dp)
    val raw = Numbers.groupInput(Numbers.exactInput(info.value))
    val number = if (info.isOld) stringResource(R.string.camera_focus_old, raw) else raw
    val exactRate = quote?.basis == RateBasis.RECEIPTS || quote?.basis == RateBasis.MANUAL ||
        (spend == home && quote == null)
    val approximate = !exactRate || info.unsure
    val highlight = isBest && info.homeAmount != null && !info.isOld && !info.unsure
    val rate = (quote?.homePerUnit ?: referenceRate).takeIf { info.homeAmount != null }
    val quiet = colors.ink.copy(alpha = 0.58f)
    val amount = info.homeAmount?.let(Numbers::cheat)
    val open = stringResource(R.string.camera_focus_open)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = CAMERA_RESULT_HEIGHT)
            .clip(shape)
            .background(if (highlight) colors.payRowSurface(selected = true, best = true) else colors.surface)
            .border(0.5.dp, colors.line, shape)
            .clickable(role = Role.Button, onClickLabel = open, onClick = onOpen)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            val price = buildAnnotatedString {
                append(number)
                if (!info.needsCurrencyChoice) withStyle(SpanStyle(color = quiet, fontSize = 0.72.em)) {
                    append(" ${spend.code}")
                }
                if (info.unsure) append("?")
            }
            Text(price, style = type.number.copy(fontSize = 18.sp, lineHeight = 24.sp),
                color = colors.ink, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false))
            if (card != null) {
                Text("·", style = type.label, color = colors.muted)
                PayIcon(card, modifier = Modifier.size(22.dp, 14.dp), detailed = false)
                Text(card.name, style = type.label, color = colors.muted, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            }
            if (highlight) {
                val description = stringResource(R.string.pay_best)
                Box(Modifier.semantics { contentDescription = description }) {
                    SelectedMark(colors.good, progress = { 1f })
                }
            }
        }
        val total = buildAnnotatedString {
            if (amount == null) {
                append(when {
                    info.needsCurrencyChoice -> stringResource(R.string.editor_pick_currency)
                    info.unsure -> stringResource(R.string.camera_review_price)
                    else -> stringResource(R.string.empty_currency_title, spend.code)
                })
            } else {
                val symbol = SpanStyle(color = quiet, fontSize = 0.78.em)
                if (approximate) withStyle(symbol) { append("≈ ") }
                append(amount)
                withStyle(symbol) { append(" ${home.mark}") }
            }
        }
        Text(
            total,
            modifier = Modifier.fillMaxWidth().padding(top = 2.dp, bottom = 4.dp),
            style = type.number.copy(fontSize = 43.sp, lineHeight = 48.sp),
            autoSize = TextAutoSize.StepBased(20.sp, 43.sp, 0.5.sp),
            color = colors.ink,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
        if (rate != null) {
            val basis = when (quote?.basis) {
                RateBasis.RECEIPTS -> {
                    val payment = quote.card
                    val date = remember(payment, spend, home) {
                        when {
                            payment.currency == home && spend != home -> payment.purchaseFor(spend)?.date
                            payment.currency == spend && payment.transferMode == TransferMode.LAST ->
                                payment.latestTransfer?.takeIf { it.sentCurrency == home }?.date
                            else -> null
                        }
                    }
                    date?.let { stringResource(R.string.camera_focus_receipt_date, RuDates.short(it)) }
                        ?: stringResource(R.string.card_basis_receipts).takeUnless { payment.currency == spend && spend == home }
                }
                RateBasis.MANUAL -> stringResource(R.string.card_basis_manual)
                RateBasis.ESTIMATE -> stringResource(R.string.card_basis_estimate)
                RateBasis.UNIONPAY -> stringResource(R.string.pay_basis_unionpay)
                RateBasis.OFFICIAL, null -> if (spend == home && quote == null) null else stringResource(
                    if (quote?.viaUnionPay ?: viaUnionPay) R.string.pay_basis_unionpay else R.string.pay_basis_official,
                )
            }
            val equation = rateLabel(rate, spend, home, approximate = !exactRate)
            Text(
                if (basis == null) equation else stringResource(R.string.camera_focus_rate, basis.replaceFirstChar { it.titlecase() }, equation),
                style = type.caption.copy(fontSize = 13.sp),
                color = colors.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
