package app.dirhamrub.ui.cards

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.dirhamrub.R
import app.dirhamrub.domain.MC
import app.dirhamrub.domain.Numbers
import app.dirhamrub.domain.RuDates
import app.dirhamrub.domain.wallet.Currency
import app.dirhamrub.domain.wallet.OfficialRates
import app.dirhamrub.domain.wallet.PurchaseReceipt
import app.dirhamrub.domain.wallet.ReceiptCheck
import app.dirhamrub.ui.main.signedPercent
import java.math.BigDecimal
import app.dirhamrub.ui.components.CurrencyDropdown
import app.dirhamrub.ui.theme.AppTheme
import java.time.LocalDate

/** Черновик чека покупки в редакторе: поля — как набрал пользователь. */
internal class PurchaseDraft(
    val key: Int,
    spend: Currency,
    paid: String,
    price: String,
    date: LocalDate,
    val receiptId: String = java.util.UUID.randomUUID().toString(),
) {
    var spend by mutableStateOf(spend)
    var paid by mutableStateOf(paid)
    var price by mutableStateOf(price)
    var date by mutableStateOf(date)

    private val parsed by derivedStateOf {
        val paidAmount = Numbers.parse(this.paid)?.takeIf { it.signum() > 0 }
        val priceAmount = Numbers.parse(this.price)?.takeIf { it.signum() > 0 }
        val receipt = if (paidAmount != null && priceAmount != null) {
            PurchaseReceipt(this.spend, paidAmount, priceAmount, this.date, receiptId)
        } else null
        val invalid = paidAmount == null && this.paid.isNotBlank() || priceAmount == null && this.price.isNotBlank() ||
            (paidAmount != null) != (priceAmount != null)
        ParsedPurchase(receipt, invalid)
    }

    val receipt: PurchaseReceipt? get() = parsed.receipt
    val hasInvalidAmounts: Boolean get() = parsed.invalid

    fun receiptFor(original: PurchaseReceipt?): PurchaseReceipt? {
        val result = receipt ?: return null
        val unchanged = original?.takeIf {
            it.spend == result.spend && it.date == result.date &&
                it.paid.compareTo(result.paid) == 0 && it.price.compareTo(result.price) == 0
        } ?: return result
        return if (unchanged.receiptId == receiptId) unchanged else unchanged.copy(receiptId = receiptId)
    }

    private data class ParsedPurchase(val receipt: PurchaseReceipt?, val invalid: Boolean)
}

@Composable
internal fun PurchaseReceiptFields(
    draft: PurchaseDraft,
    horizontal: Boolean,
    showErrors: Boolean,
    official: OfficialRates?,
    cardCurrency: Currency,
    spend: Currency,
    pick: String,
    onRemove: () -> Unit,
) {
    val d = draft
    val colors = AppTheme.colors
    val type = AppTheme.type
    var dateOpen by rememberSaveable(d.key) { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            d.spend.nameRu,
            style = type.caption,
            color = colors.muted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(start = 2.dp),
        )
        val dateDescription = stringResource(R.string.purchase_date_description, RuDates.long(d.date))
        TextButton(
            onClick = { dateOpen = true },
            modifier = Modifier.semantics { contentDescription = dateDescription },
        ) {
            Text(RuDates.long(d.date), style = type.caption, color = colors.accent)
        }
        val remove = stringResource(R.string.receipt_remove)
        Icon(
            painterResource(R.drawable.ic_close),
            contentDescription = remove,
            tint = colors.muted,
            modifier = Modifier
                .size(40.dp)
                .clip(CircleShape)
                .clickable(role = Role.Button, onClick = onRemove)
                .padding(11.dp),
        )
    }
    val paidLabel = stringResource(R.string.receipt_paid)
    val forLabel = stringResource(R.string.receipt_for)
    FieldPair(horizontal = horizontal,
        first = { m ->
            AmountField(
                paidLabel, d.paid, { d.paid = it }, paidLabel, m,
                imeAction = ImeAction.Next,
                error = amountError(showErrors, d.paid, d.price),
                trailing = { FieldSuffix(cardCurrency.receiptMark) },
            )
        },
        second = { m ->
            AmountField(
                forLabel, d.price, { d.price = it }, forLabel, m,
                error = amountError(showErrors, d.price, d.paid),
                trailing = { CurrencyDropdown(d.spend, (listOf(spend, d.spend) + Currency.POPULAR).distinct(), { d.spend = it }, pick, Currency.entries) },
                selectable = true,
            )
        },
    )
    d.receipt?.let { (_, paid, price) ->
        ReceiptRate(Numbers.transferRate(paid.divide(price, MC), cardCurrency.receiptMark, d.spend.receiptMark))
        ReceiptTypo(paid, price, official?.cross(d.spend, cardCurrency))
    }
    if (dateOpen) {
        PurchaseDateDialog(d.date, onDismiss = { dateOpen = false }) {
            d.date = it
            dateOpen = false
        }
    }
}

@Composable
private fun PurchaseDateDialog(initial: LocalDate, onDismiss: () -> Unit, onPick: (LocalDate) -> Unit) {
    val today = LocalDate.now()
    var input by rememberSaveable(initial) { mutableStateOf(initial.toString()) }
    val date = remember(input, today) {
        runCatching { LocalDate.parse(input) }.getOrNull()?.takeUnless { it.isAfter(today) }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.purchase_date_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                OutlinedTextField(
                    input,
                    { input = it.take(10) },
                    label = { Text(stringResource(R.string.scan_date)) },
                    singleLine = true,
                    isError = date == null,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row {
                    TextButton(onClick = { input = today.toString() }) { Text(stringResource(R.string.purchase_date_today)) }
                    TextButton(onClick = { input = today.minusDays(1).toString() }) { Text(stringResource(R.string.purchase_date_yesterday)) }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { date?.let(onPick) }, enabled = date != null) { Text(stringResource(R.string.save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
        containerColor = AppTheme.colors.surface,
    )
}
/** Сумма в поле есть и она больше нуля. */
private fun filled(text: String): Boolean = Numbers.parse(text)?.let { it.signum() > 0 } == true

/** В паре сумм чека заполнена ровно одна: такой чек не сохранится. */
internal fun halfFilled(a: String, b: String): Boolean = filled(a) != filled(b)

/** Сумма набрана, но не больше нуля («0», «0,»): такой чек не учтётся. */
private fun zero(text: String): Boolean = text.isNotBlank() && !filled(text)

/** В паре сумм ошибка: одна из сумм — ноль или заполнена только одна. */
internal fun pairInvalid(a: String, b: String): Boolean = zero(a) || zero(b) || halfFilled(a, b)

/**
 * Ошибка поля [value] после нажатия «Сохранить» ([show]): «Сумма должна быть больше 0» или,
 * если заполнено только парное поле [other], — «Заполните оба поля».
 */
@Composable
internal fun amountError(show: Boolean, value: String, other: String): String? = when {
    !show -> null
    zero(value) -> stringResource(R.string.field_zero)
    !filled(value) && filled(other) -> stringResource(R.string.receipt_missing)
    else -> null
}

/**
 * «⚠ Курс по чеку на +900 % от ЦБ — проверьте суммы»: [paid] за [got] при курсе ЦБ [officialPaidPerGot].
 * Сохранять не мешает — чек может быть и правдой (комиссия за мелкую сумму), но чаще это лишний ноль.
 */
@Composable
internal fun ReceiptTypo(paid: BigDecimal, got: BigDecimal, officialPaidPerGot: BigDecimal?) {
    val deviation = ReceiptCheck.suspicious(paid, got, officialPaidPerGot) ?: return
    Text(
        stringResource(if (deviation.signum() > 0) R.string.receipt_typo_high else R.string.receipt_typo_low, signedPercent(deviation)),
        style = AppTheme.type.caption.copy(fontWeight = FontWeight.Medium),
        color = AppTheme.colors.warn,
        modifier = Modifier
            .padding(top = 2.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
    )
}

/** Disambiguate yuan (¥) from yen in receipt amounts and cross-rates. */
internal val Currency.receiptMark: String get() = if (this == Currency.CNY) code else mark
