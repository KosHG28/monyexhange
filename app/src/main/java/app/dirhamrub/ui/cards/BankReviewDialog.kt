package app.dirhamrub.ui.cards

import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.mapSaver
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import app.dirhamrub.R
import app.dirhamrub.data.ReceiptImages
import app.dirhamrub.domain.Numbers
import app.dirhamrub.domain.wallet.*
import app.dirhamrub.ui.components.CurrencyDropdown
import app.dirhamrub.ui.theme.AppTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate

internal data class BankReview(
    val uri: Uri?,
    val reading: ScreenshotReading,
    val candidates: List<BankImportCandidate>,
    val cardCurrency: Currency,
)

internal data class StagedReceiptImage(val uri: Uri, val receipt: ScannedReceipt, val currency: Currency, val date: LocalDate) {
    fun matches(card: BankCard): Boolean {
        if (card.currency != currency) return false
        return when (val r = receipt) {
            is ScannedReceipt.Purchase -> card.purchaseFor(r.spend)?.let {
                it.paid.compareTo(r.paid) == 0 && it.price.compareTo(r.price) == 0 && it.date == date
            } == true
            is ScannedReceipt.Transfer -> card.transfer?.let {
                it.sentCurrency == r.sentCurrency && it.sent.compareTo(r.sent) == 0 && it.got.compareTo(r.got) == 0 && it.date == date
            } == true
        }
    }
}

internal val stagedShotsSaver = mapSaver<MutableMap<String, StagedReceiptImage>>(
    save = { shots ->
        shots.mapValues { (_, image) ->
            val dates = listOf(image.uri.toString(), image.currency.code, image.date.toString())
            ArrayList(dates + when (val r = image.receipt) {
                is ScannedReceipt.Purchase -> listOf("buy", r.spend.code, r.paid.toPlainString(), r.price.toPlainString())
                is ScannedReceipt.Transfer -> listOf("topup", r.sentCurrency.code, r.sent.toPlainString(), r.got.toPlainString())
            })
        }
    },
    restore = { saved ->
        saved.mapNotNull { (kind, data) ->
            val row = data as? List<*> ?: return@mapNotNull null
            if (row.size != 7) return@mapNotNull null
            val uri = row[0] as? String ?: return@mapNotNull null
            val currency = (row[1] as? String)?.let(Currency::byCode) ?: return@mapNotNull null
            val date = runCatching { LocalDate.parse(row[2] as? String) }.getOrNull() ?: return@mapNotNull null
            val counterpart = (row[4] as? String)?.let(Currency::byCode) ?: return@mapNotNull null
            val first = (row[5] as? String)?.toBigDecimalOrNull() ?: return@mapNotNull null
            val second = (row[6] as? String)?.toBigDecimalOrNull() ?: return@mapNotNull null
            val receipt = if (row[3] == "buy") ScannedReceipt.Purchase(counterpart, first, second)
            else ScannedReceipt.Transfer(first, counterpart, second)
            kind to StagedReceiptImage(Uri.parse(uri), receipt, currency, date)
        }.toMap().toMutableMap()
    },
)

@Composable
internal fun BankReviewDialog(
    review: BankReview,
    rates: OfficialRates?,
    allowPurchase: Boolean,
    onDismiss: () -> Unit,
    onApply: (ScannedReceipt, LocalDate) -> Unit,
) {
    val colors = AppTheme.colors
    var index by remember(review) { mutableIntStateOf(0) }
    val candidate = review.candidates[index]
    var operation by remember(candidate) { mutableStateOf(candidate.operation) }
    val options = remember(review.cardCurrency) { Currency.entries.filter { it != review.cardCurrency } }
    val needsYenChoice = candidate.ambiguousYen != null
    var currency by remember(candidate) { mutableStateOf(candidate.counterpart?.currency ?: options.first()) }
    var yenConfirmed by remember(candidate) { mutableStateOf(!needsYenChoice) }
    var counterpart by remember(candidate) {
        mutableStateOf((candidate.counterpart?.amount ?: candidate.ambiguousYen)?.let(Numbers::exactInput).orEmpty())
    }
    var onCard by remember(candidate) { mutableStateOf(candidate.onCard?.amount?.let(Numbers::exactInput).orEmpty()) }
    var dateText by remember(candidate) { mutableStateOf(candidate.date?.toString().orEmpty()) }
    val paid = Numbers.parse(counterpart)?.takeIf { it.signum() > 0 }
    val received = Numbers.parse(onCard)?.takeIf { it.signum() > 0 }
    val date = remember(dateText) { runCatching { LocalDate.parse(dateText.trim()) }.getOrNull() }
    val accepted = (operation == BankOperation.TRANSFER || operation == BankOperation.PURCHASE && allowPurchase) && !candidate.operation.blocked &&
        paid != null && received != null && date != null && yenConfirmed
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.scan_review_title)) },
        text = {
            Column(Modifier.heightIn(max = 475.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (review.candidates.size > 1) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        TextButton(onClick = { index-- }, enabled = index > 0) { Text(stringResource(R.string.scan_previous)) }
                        Text(stringResource(R.string.scan_position, index + 1, review.candidates.size))
                        TextButton(onClick = { index++ }, enabled = index < review.candidates.lastIndex) { Text(stringResource(R.string.scan_next)) }
                    }
                }
                ScreenshotFragment(review, candidate.sourceLines)
                if (candidate.operation.blocked) {
                    val message = if (candidate.operation == BankOperation.REFUND) R.string.scan_refund else R.string.scan_unsuccessful
                    Text(stringResource(message), color = colors.muted)
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (allowPurchase) FilterChip(operation == BankOperation.PURCHASE, { operation = BankOperation.PURCHASE },
                            { Text(stringResource(R.string.scan_type_purchase)) })
                        FilterChip(operation == BankOperation.TRANSFER, { operation = BankOperation.TRANSFER },
                            { Text(stringResource(R.string.scan_type_transfer)) })
                    }
                    val transfer = operation == BankOperation.TRANSFER
                    val a = stringResource(if (transfer) R.string.receipt_sent else R.string.scan_price)
                    val b = stringResource(if (transfer) R.string.receipt_got else R.string.receipt_paid)
                    val currencyLabel = stringResource(R.string.editor_pick_currency)
                    AmountField(a, counterpart, { counterpart = it }, a, selectable = true, trailing = {
                        if (yenConfirmed) {
                            CurrencyDropdown(currency, (listOf(currency) + Currency.FREQUENT).distinct().filter { it in options },
                                { currency = it }, currencyLabel, options)
                        } else Text("¥", color = colors.muted)
                    })
                    if (needsYenChoice) {
                        Text(stringResource(R.string.scan_choose_yen), color = colors.muted)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf(Currency.JPY, Currency.CNY).filter { it in options }.forEach { option ->
                                FilterChip(yenConfirmed && currency == option, { currency = option; yenConfirmed = true },
                                    { Text(option.code) })
                            }
                        }
                    }
                    AmountField(b, onCard, { onCard = it }, b, trailing = { FieldSuffix(review.cardCurrency.code) })
                    if (paid != null && received != null) {
                        ReceiptTypo(paid, received, rates?.cross(review.cardCurrency, currency))
                    }
                    if (candidate.verifiedTotal) Text(stringResource(R.string.scan_fee_included), color = colors.muted)
                    if (candidate.inferredYear && date == candidate.date) {
                        Text(stringResource(R.string.scan_current_year), color = colors.muted)
                    }
                    if (candidate.date == null && dateText.isEmpty()) {
                        TextButton(onClick = { dateText = LocalDate.now().toString() }) {
                            Text(stringResource(R.string.scan_date_today))
                        }
                    }
                    OutlinedTextField(dateText, { dateText = it.take(10) }, label = { Text(stringResource(R.string.scan_date)) },
                        singleLine = true, isError = date == null, modifier = Modifier.fillMaxWidth())
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
        confirmButton = {
            if (!candidate.operation.blocked) {
                TextButton(
                    enabled = accepted,
                    onClick = {
                        if (paid != null && received != null && date != null) {
                            val result = if (operation == BankOperation.TRANSFER) ScannedReceipt.Transfer(paid, currency, received)
                            else ScannedReceipt.Purchase(currency, received, paid)
                            onApply(result, date)
                        }
                    },
                ) { Text(stringResource(R.string.scan_apply)) }
            }
        },
        containerColor = colors.surface,
    )
}

@Composable
private fun ScreenshotFragment(review: BankReview, range: IntRange) {
    val bitmap by key(review) {
        produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, review) {
            value = withContext(Dispatchers.IO) {
                review.uri?.path?.let { path -> runCatching { ReceiptImages.decode(java.io.File(path), 760)?.asImageBitmap() }.getOrNull() }
            }
        }
    }
    bitmap?.let { source ->
        val painter = remember(source, range) {
            val bounds = review.reading.bounds(range)
            val top = if (bounds == null) 0 else ((bounds.top - 0.035f) * source.height).toInt().coerceIn(0, source.height - 1)
            val bottom = if (bounds == null) source.height else ((bounds.bottom + 0.035f) * source.height).toInt().coerceIn(top + 1, source.height)
            BitmapPainter(source, IntOffset(0, top), IntSize(source.width, bottom - top))
        }
        Image(painter, stringResource(R.string.scan_fragment), modifier = Modifier.fillMaxWidth().heightIn(max = 150.dp), contentScale = ContentScale.Fit)
    } ?: Text(range.mapNotNull(review.reading.lines::getOrNull).joinToString("\n"),
        color = AppTheme.colors.muted, maxLines = 5)
}
