package app.dirhamrub.ui.camera

import androidx.camera.core.ZoomState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.dirhamrub.R
import app.dirhamrub.domain.wallet.BankCard
import app.dirhamrub.domain.wallet.Wallet
import app.dirhamrub.ui.main.PayIcon
import app.dirhamrub.ui.theme.AppTheme
import app.dirhamrub.ui.theme.motion
import kotlin.math.abs
import kotlin.math.roundToInt

internal val CAMERA_CONTROL_SIZE = 48.dp
private val controlShape = RoundedCornerShape(14.dp)
private val controlBackground = Color.Black.copy(alpha = 0.48f)
private val controlOutline = Color.White.copy(alpha = 0.14f)

private fun Modifier.cameraControl(background: Color = controlBackground) =
    clip(controlShape).background(background).border(0.5.dp, controlOutline, controlShape)

/** Кнопки зума 1× 2× 4× — только те, что поддерживает камера; текущий — подсвечен. */
@Composable
private fun ZoomChips(zoom: ZoomState?, enabled: Boolean, onZoom: (Float) -> Unit) {
    val min = zoom?.minZoomRatio ?: 1f
    val max = zoom?.maxZoomRatio ?: 1f
    val presets = ZOOM_PRESETS.filter { it >= min - 0.01f && it <= max + 0.01f }
    if (presets.size < 2) return
    val ratio = zoom?.zoomRatio ?: 1f
    val current = presets.minBy { abs(it - ratio) }.takeIf { abs(it - ratio) < 0.25f }
    Row(Modifier.cameraControl()) {
        for (p in presets) {
            val selected = p == current
            val label = "${p.roundToInt()}×"
            val desc = stringResource(R.string.camera_zoom_a11y, label)
            Box(
                modifier = Modifier
                    .size(CAMERA_CONTROL_SIZE)
                    .selectable(selected = selected, enabled = enabled, role = Role.RadioButton) { onZoom(p) }
                    .semantics { contentDescription = desc },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (selected) Color.White.copy(alpha = 0.22f) else Color.Transparent),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        label,
                        style = AppTheme.type.label.copy(fontSize = 13.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium),
                        color = Color.White,
                    )
                }
            }
        }
    }
}

/** Короткая подсказка под кнопками: появляется и гаснет плавно (без анимации, если она отключена). */
@Composable
internal fun TopToast(text: String?, modifier: Modifier = Modifier) {
    // Пока подсказка гаснет, виден её последний текст.
    var last by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(text) { if (text != null) last = text }
    val fade by animateFloatAsState(if (text != null) 1f else 0f, motion(180), label = "toast")
    val shown = text ?: last ?: return
    if (fade <= 0f) return
    Text(
        shown,
        style = AppTheme.type.label.copy(fontSize = 13.5.sp),
        color = Color.White,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier
            .padding(horizontal = 16.dp)
            .graphicsLayer { alpha = fade }
            .clip(RoundedCornerShape(50))
            .background(Scrim)
            .semantics { liveRegion = LiveRegionMode.Polite }
            .padding(horizontal = 14.dp, vertical = 8.dp),
    )
}

/** Прицел в центре свободной части экрана: цена под ним попадает в фокус. */
@Composable
internal fun Reticle(topReserve: Float, bottomReserve: Float) {
    Canvas(Modifier.fillMaxSize()) {
        val center = Offset(size.width / 2f, (topReserve + size.height - bottomReserve) / 2f)
        drawCircle(Color.White.copy(alpha = 0.55f), radius = 16.dp.toPx(), center = center, style = Stroke(1.5.dp.toPx()))
        drawCircle(Color.White.copy(alpha = 0.8f), radius = 2.dp.toPx(), center = center)
    }
}

/** Кольцо фокуса: сжимается к точке касания (без анимации, если она отключена). */
@Composable
internal fun FocusRing(at: Offset) {
    var shown by remember(at) { mutableStateOf(false) }
    LaunchedEffect(at) { shown = true }
    val scale by animateFloatAsState(if (shown) 1f else 1.4f, motion(200), label = "focus")
    Canvas(Modifier.fillMaxSize()) {
        drawCircle(Color.White, radius = 28.dp.toPx() * scale, center = at, style = Stroke(1.5.dp.toPx()))
    }
}

@Composable
internal fun TopControls(
    wallet: Wallet,
    card: BankCard?,
    viaUnionPay: Boolean,
    torch: Boolean,
    embedded: Boolean,
    onBack: () -> Unit,
    onSelectCard: (String) -> Unit,
    onTorch: () -> Unit,
    onToggleMode: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            CameraButton(R.drawable.ic_camera_back, stringResource(R.string.camera_back), onBack)
            CardSwitch(wallet, card, viaUnionPay, onSelectCard, Modifier.weight(1f, fill = false))
        }
        Spacer(Modifier.width(12.dp))
        CameraButton(
            if (embedded) R.drawable.ic_mode_embed else R.drawable.ic_mode_bubbles,
            stringResource(if (embedded) R.string.camera_mode_to_bubbles else R.string.camera_mode_to_embed),
            onToggleMode,
        )
        Spacer(Modifier.width(8.dp))
        CameraButton(
            if (torch) R.drawable.ic_flash_on else R.drawable.ic_flash_off,
            stringResource(if (torch) R.string.camera_torch_off else R.string.camera_torch_on),
            onTorch,
        )
    }
}

@Composable
internal fun BottomControls(zoom: ZoomState?, paused: Boolean, onZoom: (Float) -> Unit, onPause: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        ZoomChips(zoom, enabled = !paused, onZoom)
        Spacer(Modifier.weight(1f))
        CameraButton(
            if (paused) R.drawable.ic_play else R.drawable.ic_pause,
            stringResource(if (paused) R.string.camera_resume else R.string.camera_pause),
            onPause,
            highlighted = paused,
            compact = true,
        )
    }
}

@Composable
private fun CameraButton(icon: Int, description: String, onClick: () -> Unit, highlighted: Boolean = false, compact: Boolean = false) {
    val colors = AppTheme.colors
    Box(
        modifier = Modifier
            .size(CAMERA_CONTROL_SIZE)
            .clickable(role = Role.Button, onClickLabel = description, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.CenterEnd,
    ) {
        Box(
            Modifier.size(if (compact) 44.dp else CAMERA_CONTROL_SIZE)
                .cameraControl(if (highlighted) colors.accentSoft else controlBackground),
            contentAlignment = Alignment.Center,
        ) {
            Icon(painterResource(icon), contentDescription = null,
                tint = if (highlighted) colors.accent else Color.White, modifier = Modifier.size(22.dp))
        }
    }
}

/**
 * Каким способом считать метки: название выбранного; касание — список всех способов, выбрать любой
 * (лучший — снова автовыбор). Без карт — «ЦБ» (или «UnionPay»).
 */
@Composable
private fun CardSwitch(wallet: Wallet, card: BankCard?, viaUnionPay: Boolean, onSelect: (String) -> Unit, modifier: Modifier) {
    val colors = AppTheme.colors
    val title = card?.name ?: stringResource(if (viaUnionPay) R.string.camera_unionpay else R.string.camera_official)
    val desc = stringResource(R.string.camera_card_switch, title)
    var open by remember { mutableStateOf(false) }
    Box(modifier) {
        Row(
            modifier = Modifier
                .heightIn(min = CAMERA_CONTROL_SIZE)
                .cameraControl()
                .clickable(role = Role.Button, enabled = wallet.usable.isNotEmpty()) { open = true }
                .semantics { contentDescription = desc }
                .padding(horizontal = 10.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (card != null) PayIcon(card, modifier = Modifier.size(24.dp, 16.dp))
            Text(
                title,
                style = AppTheme.type.bodyStrong,
                color = Color.White,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (wallet.usable.isNotEmpty()) {
                Icon(painterResource(R.drawable.ic_chevron_down), contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
            }
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }, containerColor = colors.surface) {
            for (c in wallet.usable) {
                DropdownMenuItem(
                    leadingIcon = { PayIcon(c) },
                    text = {
                        Text(
                            c.name + if (c.id == card?.id) "  ✓" else "",
                            style = AppTheme.type.body,
                            color = if (c.id == card?.id) colors.accent else colors.ink,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    onClick = {
                        open = false
                        onSelect(c.id)
                    },
                )
            }
        }
    }
}

@Composable
internal fun CameraHint(text: String) {
    Text(
        text,
        style = AppTheme.type.bodyStrong,
        color = Color.White,
        modifier = Modifier
            .cameraControl()
            .padding(horizontal = 16.dp, vertical = 10.dp),
    )
}
