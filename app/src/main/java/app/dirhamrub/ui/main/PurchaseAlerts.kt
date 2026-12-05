package app.dirhamrub.ui.main

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.dirhamrub.R
import app.dirhamrub.domain.Numbers
import app.dirhamrub.domain.RuDates
import app.dirhamrub.domain.wallet.PurchaseRateAlert
import app.dirhamrub.ui.components.AppSheet
import app.dirhamrub.ui.theme.AppTheme
import app.dirhamrub.ui.theme.rateChangeColor

@Composable
internal fun PurchaseAlertsBanner(count: Int, onClick: () -> Unit) {
    val colors = AppTheme.colors
    val type = AppTheme.type
    val shape = RoundedCornerShape(14.dp)
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .clip(shape).background(colors.warn.copy(alpha = 0.10f)).border(1.dp, colors.warn.copy(alpha = 0.25f), shape)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(R.drawable.ic_alert), null, Modifier.size(20.dp), tint = colors.warn)
        Column(Modifier.weight(1f)) {
            Text(pluralStringResource(R.plurals.purchase_alert_title, count, count), style = type.bodyStrong, color = colors.ink)
            Text(stringResource(R.string.purchase_alert_banner_hint), style = type.caption, color = colors.muted)
        }
        PurchaseAlertChevron(colors.warn)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PurchaseAlertsSheet(
    alerts: List<PurchaseRateAlert>,
    onDismiss: () -> Unit,
    onAddPurchase: (PurchaseRateAlert) -> Unit,
) {
    val colors = AppTheme.colors
    val type = AppTheme.type
    val shape = RoundedCornerShape(16.dp)
    AppSheet(onDismissRequest = onDismiss, containerColor = if (colors.isDark) colors.bg else colors.surface) {
        Column(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    pluralStringResource(R.plurals.purchase_alert_title, alerts.size, alerts.size),
                    modifier = Modifier.semantics { heading() },
                    style = type.title.copy(fontSize = 22.sp, lineHeight = 28.sp),
                    color = colors.ink,
                )
                Text(stringResource(R.string.purchase_alert_sheet_hint), style = type.body, color = colors.muted)
            }
            LazyColumn(
                Modifier.weight(1f, fill = false).fillMaxWidth().clip(shape).background(colors.surface2.copy(alpha = 0.55f)),
            ) {
                itemsIndexed(alerts, key = { _, alert -> alert.card.id }) { index, alert ->
                    if (index > 0) HorizontalDivider(Modifier.padding(start = 70.dp), color = colors.line)
                    PurchaseAlertRow(alert) { onAddPurchase(alert) }
                }
            }
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                shape = shape,
                colors = ButtonDefaults.textButtonColors(containerColor = colors.accentSoft, contentColor = colors.accent),
            ) {
                Text(stringResource(R.string.purchase_alert_later), style = type.bodyStrong)
            }
        }
    }
}

@Composable
private fun PurchaseAlertRow(alert: PurchaseRateAlert, onClick: () -> Unit) {
    val colors = AppTheme.colors
    val type = AppTheme.type
    val rising = alert.change.signum() > 0
    Row(
        Modifier.fillMaxWidth().heightIn(min = 60.dp)
            .clickable(role = Role.Button, onClickLabel = stringResource(R.string.receipt_add), onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PayIcon(alert.card)
        Column(Modifier.weight(1f)) {
            Text(alert.card.name, style = type.bodyStrong, color = colors.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                stringResource(R.string.purchase_alert_details, alert.purchase.spend.code, alert.card.currency.code,
                    RuDates.long(alert.purchase.date)),
                style = type.caption,
                color = colors.muted,
            )
        }
        val percent = Numbers.percent(alert.change.abs())
        val amount = if (percent == "2") stringResource(R.string.purchase_alert_over_threshold) else percent
        Text(
            stringResource(R.string.purchase_alert_change, if (rising) "↑" else "↓", amount),
            style = type.bodyStrong,
            color = colors.rateChangeColor(rising),
            maxLines = 1,
        )
        PurchaseAlertChevron(colors.muted)
    }
}

@Composable
private fun PurchaseAlertChevron(tint: Color) {
    Icon(painterResource(R.drawable.ic_chevron_down), null, Modifier.size(16.dp).rotate(-90f), tint = tint)
}
