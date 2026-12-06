package app.dirhamrub.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.IntOffset
import kotlin.math.roundToInt

/** Visible calculator thumbnails used as flight origins and return destinations. */
internal class CardFlight {
    private val origins = mutableStateMapOf<String, () -> Rect?>()
    var flying by mutableStateOf<String?>(null)

    fun originOf(cardId: String): Rect? = origins[cardId]?.invoke()

    internal fun place(cardId: String, bounds: (() -> Rect?)?) {
        if (bounds == null) origins.remove(cardId) else origins[cardId] = bounds
    }
}

internal val LocalCardFlight = staticCompositionLocalOf<CardFlight?> { null }

internal fun Modifier.flightOrigin(cardId: String): Modifier = composed {
    val flight = LocalCardFlight.current ?: return@composed this
    DisposableEffect(cardId, flight) { onDispose { flight.place(cardId, null) } }
    this
        .onGloballyPositioned { coordinates ->
            flight.place(cardId) {
                if (!coordinates.isAttached) null else visibleFlightBounds(
                    coordinates.cardFlightBounds(), coordinates.boundsInRoot(),
                )
            }
        }
        .graphicsLayer { alpha = if (flight.flying == cardId) 0f else 1f }
}

internal fun visibleFlightBounds(bounds: Rect, visible: Rect): Rect? =
    bounds.takeIf { !it.isEmpty && visible.width >= bounds.width - 1f && visible.height >= bounds.height - 1f }

internal fun LayoutCoordinates.cardFlightBounds(): Rect =
    Rect(positionInRoot(), Size(size.width.toFloat(), size.height.toFloat()))

/**
 * Перелёт карты для [FullScreen]: из [origin] (мини-карта на главном) в место превью на экране настройки
 * ([target] — его сообщает сам экран). [progress] 0 — карта на главном, 1 — на месте. Пока летит, превью на экране
 * прячется ([flying]), а поверх экрана миниатюра переходит в полноценное превью.
 */
class CardMorph internal constructor(
    val origin: Rect,
    internal val cardId: String,
    internal val thumbnail: @Composable () -> Unit,
) {
    var target by mutableStateOf<Rect?>(null)
    var card by mutableStateOf<(@Composable () -> Unit)?>(null)
    internal val progress = Animatable(0f)
    internal var closing by mutableStateOf(false)
    internal var returnOrigin by mutableStateOf<Rect?>(null)
    internal var movingTarget by mutableStateOf<Rect?>(null)
    internal var fallback by mutableStateOf(false)
    internal var settled by mutableStateOf(false)

    /** Летит (туда или обратно): настоящее превью на экране спрятано. */
    val flying: Boolean get() = !fallback && (!settled || closing)

    /** Фон экрана проявляется быстрее карты, содержимое — во второй половине полёта. */
    internal val backgroundAlpha: Float get() = (progress.value * 1.4f).coerceAtMost(1f)
    internal val contentAlpha: Float get() = ((progress.value - 0.3f) / 0.7f).coerceIn(0f, 1f)
}

/** Обе стороны перелёта используют ту же разметку, что и на своих экранах. */
@Composable
internal fun CardMorphOverlay(morph: CardMorph) {
    val target = morph.movingTarget ?: morph.target ?: return
    val card = morph.card ?: return
    if (!morph.flying) return
    val flight = LocalCardFlight.current ?: return
    DisposableEffect(morph) {
        flight.flying = morph.cardId
        onDispose { if (flight.flying == morph.cardId) flight.flying = null }
    }
    val origin = morph.returnOrigin ?: morph.origin
    FlightLayer(target, origin, target, progress = { morph.progress.value }, opacity = {
        (it / 0.35f).coerceIn(0f, 1f)
    }, content = card)
    FlightLayer(origin, origin, target, progress = { morph.progress.value }, opacity = {
        1f - ((it - 0.20f) / 0.38f).coerceIn(0f, 1f)
    }, content = morph.thumbnail)
}

@Composable
private fun FlightLayer(
    layout: Rect,
    origin: Rect,
    target: Rect,
    progress: () -> Float,
    opacity: (Float) -> Float,
    content: @Composable () -> Unit,
) {
    val density = LocalDensity.current
    val left = layout.left.roundToInt()
    val top = layout.top.roundToInt()
    Box(
        Modifier
            .absoluteOffset { IntOffset(left, top) }
            .size(with(density) { layout.width.toDp() }, with(density) { layout.height.toDp() })
            .clearAndSetSemantics { }
            .graphicsLayer {
                val p = progress().coerceIn(0f, 1f)
                alpha = opacity(p)
                transformOrigin = TransformOrigin(0f, 0f)
                translationX = lerp(origin.left, target.left, p) - left
                translationY = lerp(origin.top, target.top, p) - top
                scaleX = lerp(origin.width, target.width, p) / layout.width
                scaleY = lerp(origin.height, target.height, p) / layout.height
            },
    ) {
        content()
    }
}

private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t
