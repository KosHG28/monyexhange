package app.dirhamrub.ui.onboarding

import app.dirhamrub.ui.theme.fieldGlow
import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.dirhamrub.R
import app.dirhamrub.domain.MC
import app.dirhamrub.domain.NBSP
import app.dirhamrub.domain.Numbers
import app.dirhamrub.domain.wallet.BankCard
import app.dirhamrub.domain.wallet.CardNetwork
import app.dirhamrub.domain.wallet.Currency
import app.dirhamrub.domain.wallet.OfficialRates
import app.dirhamrub.ui.components.fadingScroll
import app.dirhamrub.ui.components.rateLabel
import app.dirhamrub.ui.main.CARD_THUMBNAIL_RADIUS
import app.dirhamrub.ui.main.PAYMENT_THUMBNAIL_HEIGHT
import app.dirhamrub.ui.main.PAYMENT_THUMBNAIL_WIDTH
import app.dirhamrub.ui.main.PlasticCardMarks
import app.dirhamrub.ui.theme.AppTheme
import app.dirhamrub.ui.theme.CardPalette
import app.dirhamrub.ui.theme.cardMaterial
import app.dirhamrub.ui.theme.payRowSurface
import app.dirhamrub.ui.theme.sheen
import app.dirhamrub.ui.theme.surfaceOutline
import java.math.BigDecimal
import java.math.RoundingMode

/* Шаги знакомства 1–2. Пример — Турция: ценник в лирах, итог в рублях. */

private val EXAMPLE_SPEND = Currency.TRY
private val EXAMPLE_PRICE = BigDecimal(2500)

/** Рублей за лиру, пока курсов ЦБ ещё нет (первый запуск без сети). */
private val EXAMPLE_CBR = BigDecimal("1.89")

/** Реальные курсы карт примера к курсу ЦБ: карта в тенге (+2,3 %) и юаневая UnionPay (+3,1 %). */
private val BEST_MARKUP = BigDecimal("1.023")
private val SECOND_MARKUP = BigDecimal("1.031")

internal fun onboardingExampleCbr(official: OfficialRates?): BigDecimal =
    official?.cross(EXAMPLE_SPEND, Currency.RUB)?.takeIf { it.signum() > 0 } ?: EXAMPLE_CBR

internal class OnboardingPurchaseExample(val cbr: BigDecimal) {
    private val base = EXAMPLE_PRICE.multiply(cbr, MC)
    val bestDebit: BigDecimal = base.multiply(BEST_MARKUP, MC).setScale(0, RoundingMode.HALF_UP)
    val secondDebit: BigDecimal = base.multiply(SECOND_MARKUP, MC).setScale(0, RoundingMode.HALF_UP)
    val cardRate: BigDecimal = bestDebit.divide(EXAMPLE_PRICE, MC)
}

/** Прокручиваемое содержимое шага и кнопка внизу экрана. */
@Composable
internal fun ColumnScope.StepLayout(button: @Composable () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier
            .weight(1f)
            .fillMaxWidth()
            .fadingScroll(rememberScrollState()),
        content = content,
    )
    Spacer(Modifier.height(12.dp))
    button()
    Spacer(Modifier.height(16.dp))
}

/**
 * 1. Сколько на самом деле стоит покупка: кусок главного экрана — ценник, лучшая карта зелёным, вторая — белым
 * с разницей в рублях, ниже курс ЦБ. Курс ЦБ лиры — настоящий, если уже скачан.
 */
@Composable
internal fun ColumnScope.ValueStep(example: OnboardingPurchaseExample, enter: (Int) -> Modifier, onNext: () -> Unit) {
    val colors = AppTheme.colors
    val type = AppTheme.type
    val rub = Currency.RUB.mark
    StepLayout(button = { PrimaryButton(stringResource(R.string.onboarding_next), enter(6), onClick = onNext) }) {
        Title(stringResource(R.string.onboarding_value_title), enter(0))
        Lead(stringResource(R.string.onboarding_value_lead), enter(1))
        // Поле цены — как на главном: подпись сверху, сумма справа тонким начертанием.
        Column(
            enter(2)
                .fillMaxWidth()
                .fieldGlow(corner = 18.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(colors.surface)
                .border(1.dp, colors.line, RoundedCornerShape(18.dp))
                .padding(horizontal = 16.dp, vertical = 10.dp)
                .semantics(mergeDescendants = true) {},
        ) {
            Text(stringResource(R.string.field_price), style = type.caption, color = colors.muted)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
                Spacer(Modifier.weight(1f))
                Text(Numbers.moneyWhole(EXAMPLE_PRICE), style = type.number.copy(fontWeight = FontWeight.Light), color = colors.ink)
                Text(
                    " " + EXAMPLE_SPEND.mark,
                    style = type.body.copy(fontSize = 15.sp),
                    color = colors.muted,
                    modifier = Modifier.padding(bottom = 5.dp),
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        WayRow(
            currency = Currency.KZT,
            network = CardNetwork.VISA_MC_FOREIGN,
            styleIndex = 0,
            sub = stringResource(R.string.pay_best),
            sum = "≈ ${Numbers.moneyWhole(example.bestDebit)} $rub",
            best = true,
            modifier = enter(3),
        )
        Spacer(Modifier.height(8.dp))
        WayRow(
            currency = Currency.CNY,
            network = CardNetwork.UNIONPAY,
            styleIndex = 1,
            sub = stringResource(R.string.pay_dearer, "${Numbers.moneyWhole(example.secondDebit.subtract(example.bestDebit))} $rub"),
            sum = "≈ ${Numbers.moneyWhole(example.secondDebit)} $rub",
            best = false,
            modifier = enter(4),
        )
        Text(
            stringResource(
                R.string.cbr_line,
                stringResource(R.string.cbr_label),
                rateLabel(example.cbr, EXAMPLE_SPEND, Currency.RUB, approximate = false),
            ),
            style = type.caption.copy(fontSize = 12.5.sp),
            color = colors.muted,
            modifier = enter(5)
                .fillMaxWidth()
                .padding(vertical = 8.dp),
        )
    }
}

/** Строка способа оплаты примера: мини-карта с платёжной системой, название, подпись и сумма. */
@Composable
private fun WayRow(
    currency: Currency,
    network: CardNetwork,
    styleIndex: Int,
    sub: String,
    sum: String,
    best: Boolean,
    modifier: Modifier,
) {
    val colors = AppTheme.colors
    val type = AppTheme.type
    val name = stringResource(R.string.card_default_name, currency.code)
    val card = remember(name, currency, network, styleIndex) {
        BankCard("onboarding-${currency.code}", name, currency, styleIndex, network = network)
    }
    val style = CardPalette.style(card)
    val shape = RoundedCornerShape(16.dp)
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = 58.dp)
            .clip(shape)
            .background(colors.payRowSurface(selected = best, best = best))
            .surfaceOutline(shape)
            .padding(start = 12.dp, end = 18.dp, top = 8.dp, bottom = 8.dp)
            .semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(width = PAYMENT_THUMBNAIL_WIDTH, height = PAYMENT_THUMBNAIL_HEIGHT)
                .clip(RoundedCornerShape(CARD_THUMBNAIL_RADIUS))
                .cardMaterial(style, card.material, CARD_THUMBNAIL_RADIUS)
                .sheen(halfWidth = 9.dp),
        ) {
            PlasticCardMarks(card, style.ink, Modifier.matchParentSize())
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(name, style = type.body.copy(fontWeight = FontWeight.Medium), color = colors.ink,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(sub, style = type.caption, color = if (best) colors.good else colors.muted)
        }
        Spacer(Modifier.width(8.dp))
        Text(
            sum,
            style = type.number.copy(fontSize = 19.sp, lineHeight = 23.sp,
                fontWeight = if (best) FontWeight.SemiBold else FontWeight.Normal),
            color = if (best) colors.good else colors.muted,
            maxLines = 1,
            softWrap = false,
        )
    }
}

/**
 * 2. Точный курс — из скриншотов банка: пример извлечённых сумм, результат и нужные чеки.
 */
@Composable
internal fun ColumnScope.RulesStep(
    home: Currency,
    example: OnboardingPurchaseExample,
    enter: (Int) -> Modifier,
    onNext: () -> Unit,
) {
    val colors = AppTheme.colors
    StepLayout(button = { PrimaryButton(stringResource(R.string.onboarding_next), enter(4), onClick = onNext) }) {
        Title(stringResource(R.string.onboarding_rules_title), enter(0))
        Lead(stringResource(R.string.onboarding_rules_lead), enter(1))
        BankRateExample(example, enter(2))
        Spacer(Modifier.height(12.dp))
        Column(
            enter(3)
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(colors.surface),
        ) {
            val homeTitle = if (home == Currency.RUB) {
                stringResource(R.string.onboarding_rule_home_t)
            } else {
                stringResource(R.string.onboarding_rule_home_other_t, home.code)
            }
            RuleRow(R.drawable.ic_card, homeTitle, stringResource(R.string.onboarding_rule_home_s), divider = false)
            RuleRow(R.drawable.ic_card_currency, stringResource(R.string.onboarding_rule_currency_t), stringResource(R.string.onboarding_rule_currency_s), divider = true)
            RuleRow(R.drawable.ic_cash, stringResource(R.string.onboarding_rule_cash_t), stringResource(R.string.onboarding_rule_cash_s), divider = true)
        }
    }
}

@Composable
private fun BankRateExample(example: OnboardingPurchaseExample, modifier: Modifier) {
    val colors = AppTheme.colors
    val type = AppTheme.type
    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier.fillMaxWidth().clip(shape).background(colors.surface).surfaceOutline(shape).padding(10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(colors.surface2)
                .padding(horizontal = 10.dp, vertical = 7.dp).semantics(mergeDescendants = true) {},
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(painterResource(R.drawable.ic_scan), contentDescription = null, tint = colors.muted,
                modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.onboarding_bank_example_title), style = type.caption, color = colors.muted)
                Text(
                    stringResource(
                        R.string.onboarding_bank_example_amounts,
                        "${Numbers.moneyWhole(EXAMPLE_PRICE)}$NBSP${EXAMPLE_SPEND.code}",
                        "${Numbers.moneyWhole(example.bestDebit)}$NBSP${Currency.RUB.mark}",
                    ),
                    style = type.bodyStrong.copy(fontSize = 13.sp, lineHeight = 17.sp),
                    color = colors.ink,
                )
            }
        }
        Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = null, tint = colors.muted,
            modifier = Modifier.padding(vertical = 3.dp).size(16.dp).rotate(-90f))
        Text(
            stringResource(
                R.string.onboarding_bank_example_rate,
                rateLabel(example.cardRate, EXAMPLE_SPEND, Currency.RUB, approximate = false),
            ),
            style = type.bodyStrong,
            color = colors.good,
            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(colors.goodSoft)
                .padding(horizontal = 12.dp, vertical = 8.dp),
        )
    }
}

@Composable
private fun RuleRow(@DrawableRes icon: Int, title: String, sub: String, divider: Boolean) {
    val colors = AppTheme.colors
    val type = AppTheme.type
    // Разделитель — от текста, не от края: значки стоят столбиком.
    if (divider) {
        Box(
            Modifier
                .padding(start = 50.dp)
                .fillMaxWidth()
                .height(1.dp)
                .background(colors.line),
        )
    }
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 12.dp)
            .semantics(mergeDescendants = true) {},
    ) {
        Icon(painterResource(icon), contentDescription = null, tint = colors.muted, modifier = Modifier.size(24.dp))
        Spacer(Modifier.width(14.dp))
        Column {
            Text(title, style = type.body.copy(fontWeight = FontWeight.Medium), color = colors.ink)
            Text(sub, style = type.caption.copy(fontSize = 13.sp, lineHeight = 17.sp), color = colors.muted, modifier = Modifier.padding(top = 2.dp))
        }
    }
}
