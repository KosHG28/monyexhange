package app.dirhamrub.ui.main

import app.dirhamrub.diag.RecompositionProbe

import app.dirhamrub.ui.components.TripEnter
import app.dirhamrub.ui.components.tripMainEnter

import kotlinx.coroutines.launch
import app.dirhamrub.ui.theme.Springs
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.dirhamrub.R
import app.dirhamrub.domain.Key
import app.dirhamrub.ui.theme.AppTheme
import app.dirhamrub.ui.theme.Haptic
import app.dirhamrub.ui.theme.keypadDestructiveInk
import app.dirhamrub.ui.theme.keypadOperatorSurface
import app.dirhamrub.ui.theme.rememberHaptics
import app.dirhamrub.ui.theme.LocalReduceMotion
import app.dirhamrub.ui.theme.HighFrameRate

/** Высота клавиш: на коротких экранах ниже, чтобы сумма и подсказки не уходили под прокрутку. */
@Composable
private fun keyHeight(): Dp {
    val h = LocalConfiguration.current.screenHeightDp
    return when {
        h < SHORT_SCREEN_DP -> 40.dp
        h < MEDIUM_SCREEN_DP -> 44.dp
        else -> 48.dp
    }
}

/** Ниже этой высоты экрана (dp) — короткий телефон: клавиши и итог ниже. */
internal const val SHORT_SCREEN_DP = 760
private const val MEDIUM_SCREEN_DP = 820
private val KEY_GAP = 6.dp

/**
 * Своя клавиатура калькулятора, сетка 4 × 5 без пустот: сверху C · × · − · ⌫, справа высокие «+» и
 * камера (в правом нижнем углу, под большим пальцем, на синей подложке), снизу «0» двойной ширины и «,».
 * «=» нет: итог считается на лету (удержание «+» сворачивает выражение в одно число).
 */
@Composable
fun Keypad(
    onKey: (Key) -> Unit,
    onCamera: () -> Unit,
    modifier: Modifier = Modifier,
    /** Где на экране клавиша камеры (центр, в координатах окна): из неё раскрывается камера. */
    onCameraPlaced: (Offset) -> Unit = {},
    showTripleZero: Boolean = false,
    showDoubleZero: Boolean = false,
    keyHeightLimit: Dp? = null,
) {
    RecompositionProbe("Keypad")
    val colors = AppTheme.colors
    val standardHeight = keyHeight()
    val h = keyHeightLimit?.let { minOf(standardHeight, it) } ?: standardHeight
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val w = (maxWidth - KEY_GAP * 3) / 4
        val tall = h * 2 + KEY_GAP
        val ops = colors.keypadOperatorSurface
        val destructive = colors.keypadDestructiveInk
        Column(verticalArrangement = Arrangement.spacedBy(KEY_GAP)) {
            Row(Modifier.tripMainEnter(TripEnter.KEYPAD, 0), horizontalArrangement = Arrangement.spacedBy(KEY_GAP)) {
                KeyBase(stringResource(R.string.key_clear), ops, Modifier.size(w, h), onClick = { onKey(Key.Clear) }) {
                    Text(
                        "C",
                        style = AppTheme.type.key.copy(fontSize = 20.sp, fontWeight = FontWeight.Normal),
                        color = destructive,
                    )
                }
                IconKey(R.drawable.ic_times, stringResource(R.string.key_times), ops, Modifier.size(w, h)) { onKey(Key.Times) }
                IconKey(R.drawable.ic_minus, stringResource(R.string.key_minus), ops, Modifier.size(w, h)) { onKey(Key.Minus) }
                KeyBase(
                    stringResource(R.string.key_backspace),
                    ops,
                    Modifier.size(w, h),
                    onLongClick = { onKey(Key.Clear) },
                    onClick = { onKey(Key.Backspace) },
                ) { BackspaceIcon(destructive) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(KEY_GAP)) {
                Column(verticalArrangement = Arrangement.spacedBy(KEY_GAP)) {
                    for ((index, row) in listOf(listOf(7, 8, 9), listOf(4, 5, 6), listOf(1, 2, 3)).withIndex()) {
                        Row(Modifier.tripMainEnter(TripEnter.KEYPAD, index + 1), horizontalArrangement = Arrangement.spacedBy(KEY_GAP)) {
                            for (d in row) TextKey(d.toString(), d.toString(), Modifier.size(w, h)) { onKey(Key.Digit(d)) }
                        }
                    }
                    Row(Modifier.tripMainEnter(TripEnter.KEYPAD, 4), horizontalArrangement = Arrangement.spacedBy(KEY_GAP)) {
                        TextKey("0", "0", Modifier.size(if (showTripleZero) w else w * 2 + KEY_GAP, h)) { onKey(Key.Digit(0)) }
                        if (showTripleZero) TextKey("000", stringResource(R.string.key_triple_zero), Modifier.size(w, h)) {
                            onKey(Key.TripleZero)
                        }
                        if (showDoubleZero) TextKey("00", stringResource(R.string.key_double_zero), Modifier.size(w, h)) {
                            onKey(Key.DoubleZero)
                        } else TextKey(",", stringResource(R.string.key_comma), Modifier.size(w, h)) { onKey(Key.Comma) }
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(KEY_GAP)) {
                    // Удержание «+» — «=»: свернуть выражение в одно число.
                    IconKey(
                        R.drawable.ic_plus,
                        stringResource(R.string.key_plus),
                        ops,
                        Modifier.size(w, tall).tripMainEnter(TripEnter.KEYPAD, 1),
                        onLongClick = { onKey(Key.Equals) },
                        longClickLabel = stringResource(R.string.key_equals),
                        longTap = Haptic.CONFIRM,
                    ) { onKey(Key.Plus) }
                    CameraKey(Modifier.size(w, tall).tripMainEnter(TripEnter.KEYPAD, 3), onCamera, onCameraPlaced)
                }
            }
        }
    }
}

@Composable
private fun KeyBase(
    description: String,
    background: Color,
    modifier: Modifier,
    onLongClick: (() -> Unit)? = null,
    longClickLabel: String? = null,
    /** Все короткие нажатия клавиатуры — одинаковый мягкий отклик. */
    tap: Haptic = Haptic.KEY,
    longTap: Haptic = Haptic.THUD,
    onClick: () -> Unit,
    content: @Composable () -> Unit,
) {
    val haptics = rememberHaptics()
    // Живая клавиша (Material 3 Expressive): при нажатии чуть проседает и её углы скругляются почти до круга;
    // отпустили — пружиной обратно с лёгким перелётом. Долгое нажатие — круг держится, пока держите.
    val source = remember { MutableInteractionSource() }
    LaunchedEffect(source, haptics, tap) {
        source.interactions.collect { interaction ->
            if (interaction is PressInteraction.Press) haptics.play(tap)
        }
    }
    val press = remember { Animatable(1f) }
    val round = remember { Animatable(0f) }
    val reduceMotion = LocalReduceMotion.current
    HighFrameRate(!reduceMotion && (press.isRunning || round.isRunning))
    LaunchedEffect(source, reduceMotion) {
        if (reduceMotion) {
            press.snapTo(1f)
            round.snapTo(0f)
            return@LaunchedEffect
        }
        source.interactions.collect { interaction ->
            when (interaction) {
                is PressInteraction.Press -> {
                    launch { press.animateTo(PRESSED_SCALE, tween(PRESS_MS)) }
                    launch { round.animateTo(1f, tween(ROUND_MS)) }
                }
                is PressInteraction.Release, is PressInteraction.Cancel -> {
                    launch { press.animateTo(1f, spring(dampingRatio = 0.5f, stiffness = Spring.StiffnessMedium)) }
                    launch { round.animateTo(0f, Springs.fastSpatial()) }
                }
            }
        }
    }
    Box(
        modifier = modifier
            .graphicsLayer {
                scaleX = press.value
                scaleY = press.value
                val rest = KEY_RADIUS.toPx()
                val full = minOf(size.width, size.height) / 2f
                shape = RoundedCornerShape((rest + (full - rest) * round.value).coerceAtLeast(0f))
                clip = true
            }
            .background(background)
            .combinedClickable(
                interactionSource = source,
                indication = LocalIndication.current,
                hapticFeedbackEnabled = false,
                onLongClickLabel = longClickLabel,
                onClick = {
                    onClick()
                },
                onLongClick = onLongClick?.let { action ->
                    {
                        haptics.play(longTap)
                        action()
                    }
                },
            )
            .clearAndSetSemantics {
                contentDescription = description
                role = Role.Button
                // Долгое нажатие доступно и из TalkBack.
                val longClick = onLongClick
                if (longClick != null) {
                    this.onLongClick(label = longClickLabel) {
                        longClick()
                        true
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) { content() }
}

@Composable
private fun TextKey(label: String, description: String, modifier: Modifier, onClick: () -> Unit) {
    val colors = AppTheme.colors
    KeyBase(description, colors.surface, modifier, tap = Haptic.KEY, onClick = onClick) {
        Text(label, style = AppTheme.type.key, color = colors.ink,
            modifier = if (label == ",") Modifier.offset(y = (-6).dp) else Modifier)
    }
}

/** Клавиша действия: контурный значок в цвет цифр на второй поверхности. */
@Composable
private fun IconKey(
    icon: Int,
    description: String,
    background: Color,
    modifier: Modifier,
    onLongClick: (() -> Unit)? = null,
    longClickLabel: String? = null,
    longTap: Haptic = Haptic.THUD,
    onClick: () -> Unit,
) {
    KeyBase(description, background, modifier, onLongClick = onLongClick, longClickLabel = longClickLabel, longTap = longTap, onClick = onClick) {
        Icon(painterResource(icon), contentDescription = null, tint = AppTheme.colors.ink, modifier = Modifier.size(24.dp))
    }
}

@Composable
private fun BackspaceIcon(color: Color) {
    Canvas(Modifier.size(width = 24.dp, height = 16.dp)) {
        val stroke = 1.6.dp.toPx()
        val inset = stroke / 2f
        val middle = size.height / 2f
        val shoulder = size.width * 0.30f
        val right = size.width - inset
        val bottom = size.height - inset
        val outline = Path().apply {
            moveTo(inset, middle)
            lineTo(shoulder, inset)
            lineTo(right, inset)
            lineTo(right, bottom)
            lineTo(shoulder, bottom)
            close()
        }
        drawPath(outline, color, style = Stroke(
            width = stroke,
            pathEffect = PathEffect.cornerPathEffect(2.5.dp.toPx()),
        ))
        val center = size.width * 0.58f
        val arm = 2.6.dp.toPx()
        drawLine(color, Offset(center - arm, middle - arm), Offset(center + arm, middle + arm),
            strokeWidth = stroke, cap = StrokeCap.Round)
        drawLine(color, Offset(center + arm, middle - arm), Offset(center - arm, middle + arm),
            strokeWidth = stroke, cap = StrokeCap.Round)
    }
}

/** Камера: та же форма, но светло-синяя подложка — заметна и зовёт к действию; значок контурный. */
@Composable
private fun CameraKey(modifier: Modifier, onClick: () -> Unit, onPlaced: (Offset) -> Unit) {
    val colors = AppTheme.colors
    val tint = colors.accent.copy(alpha = if (colors.isDark) 0.24f else 0.12f)
    KeyBase(
        stringResource(R.string.price_tag_a11y),
        tint,
        modifier.onGloballyPositioned { onPlaced(it.boundsInRoot().center) },
        onClick = onClick,
    ) {
        Icon(painterResource(R.drawable.ic_camera_line), contentDescription = null, tint = colors.accent, modifier = Modifier.size(28.dp))
    }
}

/** Насколько клавиша «проседает» при нажатии и за сколько. */
private const val PRESSED_SCALE = 0.94f
private const val PRESS_MS = 60
private const val ROUND_MS = 90
private val KEY_RADIUS = 14.dp
