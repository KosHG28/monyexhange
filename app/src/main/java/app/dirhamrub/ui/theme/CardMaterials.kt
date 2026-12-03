package app.dirhamrub.ui.theme

import android.graphics.Bitmap
import android.graphics.ComposeShader
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.PorterDuff
import android.graphics.RadialGradient
import android.graphics.Shader
import androidx.compose.runtime.State
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.CacheDrawScope
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.center
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageShader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.dirhamrub.domain.wallet.CardMaterial
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

internal fun CardStyle.forMaterial(material: CardMaterial): CardStyle = when (material) {
    CardMaterial.CARBON -> copy(
        start = lerp(Color(0xFF242B35), start, 0.28f),
        end = lerp(Color(0xFF111820), end, 0.28f),
        ink = Color.White,
    )
    CardMaterial.SATIN, CardMaterial.METAL, CardMaterial.HOLOGRAM -> this
}

/** Шлифовка: короткие штрихи разной длины, без случайного мерцания при перерисовке. */
private val brushedMetal by lazy {
    materialTile(width = 64, height = 28) { x, y ->
        when {
            y % 4 == 0 && (x + y * 19) % 64 < 46 -> 0x19FFFFFF
            y % 4 == 1 && (x + y * 13) % 64 < 54 -> 0x16000000
            else -> 0
        }
    }
}

private const val WEAVE_CELL_PIXELS = 8

private val carbonWeave by lazy {
    val tile = WEAVE_CELL_PIXELS * 2
    materialTile(width = tile, height = tile) { x, y ->
        val crosswise = (x / WEAVE_CELL_PIXELS + y / WEAVE_CELL_PIXELS) % 2 != 0
        val facet = (if (crosswise) x + y else x - y) and 7
        when (facet) {
            in 0..2 -> 0x27FFFFFF
            in 4..6 -> 0x25000000
            else -> 0
        }
    }
}

private fun materialTile(width: Int, height: Int, pixel: (Int, Int) -> Int): ShaderBrush {
    val colors = IntArray(width * height) { index -> pixel(index % width, index / width) }
    val bitmap = Bitmap.createBitmap(colors, width, height, Bitmap.Config.ARGB_8888)
    return ShaderBrush(ImageShader(bitmap.asImageBitmap(), TileMode.Repeated, TileMode.Repeated))
}

/** Движение задаётся для окна, образцы без датчика освещены под углом 35°. */
internal fun Modifier.cardMaterial(
    style: CardStyle,
    material: CardMaterial,
    radius: Dp,
    tilt: State<Offset>? = null,
    swatch: Boolean = false,
): Modifier = drawWithCache {
    val fill = Brush.linearGradient(listOf(style.start, style.end))
    val finish = cardMaterialLayer(material, radius, tilt, lightCard = style.isLightCard(), swatch = swatch)
    onDrawBehind {
        drawRect(fill)
        finish(this)
    }
}

internal fun CardStyle.isLightCard(): Boolean = (start.luminance() + end.luminance()) / 2f >= 0.42f

private val hologramColors = listOf(
    Color(0xFF7DD3FC), Color(0xFFC4B5FD), Color(0xFFF9A8D4), Color(0xFFFDE68A), Color(0xFF6EE7B7),
)

private val lightAngle = Math.toRadians(35.0)
// Нормаль поперёк блика, сама полоса лежит под углом 35°.
private val lightNormal = Offset(sin(lightAngle).toFloat(), cos(lightAngle).toFloat())

internal fun CacheDrawScope.cardMaterialLayer(
    material: CardMaterial,
    radius: Dp,
    tilt: State<Offset>?,
    sweep: State<Float>? = null,
    lightCard: Boolean = false,
    swatch: Boolean = false,
): DrawScope.() -> Unit {
    if (size.minDimension <= 0f) return {}
    val bounds = size
    val depth = Brush.linearGradient(
        0f to Color.White.copy(alpha = 0.087f),
        0.53f to Color.Transparent,
        1f to Color.Black.copy(alpha = 0.14f),
        end = Offset(bounds.width, bounds.height),
    )
    val bevel = Brush.linearGradient(
        listOf(Color.White.copy(alpha = 0.26f), Color.Black.copy(alpha = 0.36f)),
        end = Offset(bounds.width, bounds.height),
    )
    val outside = edge(radius, 0.85.dp)
    val inner = when (material) {
        CardMaterial.HOLOGRAM -> edge(radius, 1.dp)
        CardMaterial.CARBON -> edge(radius, 1.1.dp, inset = 0.85.dp)
        else -> edge(radius, 1.1.dp)
    }

    val finish = when (material) {
        CardMaterial.SATIN -> {
            val glow = MovingShader.radial(bounds.width * 0.71f, 0.14f)
            val glance = MovingShader.radial(bounds.minDimension * 0.65f, 0.24f)
            val draw: DrawScope.() -> Unit = {
                val angle = tilt?.value ?: Offset.Zero
                val strength = maxOf(abs(angle.x), abs(angle.y)).coerceAtMost(1f)
                val hotspot = Offset(bounds.width * (0.37f + angle.x * 0.25f), bounds.height * (0.31f + angle.y * 0.24f))
                drawCardGrain()
                drawRect(depth)
                drawRect(
                    glow.at(hotspot),
                    alpha = (0.10f + 0.04f * strength) / 0.14f,
                    blendMode = BlendMode.Screen,
                )
                inner.draw(this, bevel)
                if (tilt != null) inner.drawGlance(this, bounds, angle, glance)
            }
            draw
        }
        CardMaterial.METAL -> {
            val feather = lightNormal * (bounds.minDimension * 0.17f)
            val reflection = MovingShader.linear(feather, listOf(
                Color.Transparent, Color.White.copy(alpha = 0.07f), Color.White.copy(alpha = 0.38f),
                Color.White.copy(alpha = 0.23f), Color.Transparent,
            ), floatArrayOf(0f, 0.38f, 0.51f, 0.61f, 1f))
            val glance = MovingShader.radial(bounds.minDimension * 0.55f, 0.67f)
            val draw: DrawScope.() -> Unit = {
                val angle = tilt?.value ?: Offset.Zero
                val progress = sweep?.value ?: 1f
                val position = if (progress < 1f) {
                    Offset(bounds.width * (-0.22f + 1.44f * progress), bounds.height * (0.49f + angle.y * 0.30f))
                } else {
                    Offset(bounds.width * (0.50f + angle.x * 0.47f), bounds.height * (0.49f + angle.y * 0.30f))
                }
                drawRect(brushedMetal)
                drawRect(depth)
                drawRect(reflection.at(position))
                inner.draw(this, bevel)
                val horizontal = (position.x / bounds.width - 0.5f) * 2.8f
                val rim = rimPoint(bounds, Offset(horizontal, -1f + angle.y * 0.53f))
                inner.draw(this, glance.at(rim))
            }
            draw
        }
        CardMaterial.CARBON -> {
            val tileScale = 4.dp.toPx() / WEAVE_CELL_PIXELS
            val tileBounds = Size(bounds.width / tileScale, bounds.height / tileScale)
            val tileShader = carbonWeave.createShader(tileBounds)
            val lacquerRadius = bounds.minDimension * 0.76f
            val mask = RadialGradient(
                0f, 0f, lacquerRadius / tileScale,
                intArrayOf(0xDDFFFFFF.toInt(), 0x55FFFFFF, 0x00FFFFFF), null, Shader.TileMode.CLAMP,
            )
            val facets = MovingShader(mask, ComposeShader(tileShader, mask, PorterDuff.Mode.DST_IN))
            val lacquer = MovingShader(RadialGradient(
                0f, 0f, lacquerRadius,
                intArrayOf(Color.White.copy(alpha = 0.21f).toArgb(), Color.White.copy(alpha = 0.085f).toArgb(), 0),
                floatArrayOf(0f, 0.42f, 1f), Shader.TileMode.CLAMP,
            ))
            val glance = MovingShader.radial(bounds.minDimension * 0.65f, 0.35f)
            val draw: DrawScope.() -> Unit = {
                val angle = tilt?.value ?: Offset.Zero
                val hotspot = Offset(bounds.width * (0.30f + angle.x * 0.40f), bounds.height * (0.34f + angle.y * 0.38f))
                scale(tileScale, tileScale, pivot = Offset.Zero) {
                    drawRect(carbonWeave, size = tileBounds)
                    drawRect(facets.at(hotspot / tileScale), size = tileBounds)
                }
                drawRect(depth)
                drawRect(lacquer.at(hotspot))
                outside.draw(this, SolidColor(Color(0xBF080C12)))
                inner.draw(this, bevel)
                if (tilt != null) inner.drawGlance(this, bounds, angle, glance)
            }
            draw
        }
        CardMaterial.HOLOGRAM -> {
            val opacity = when {
                swatch -> 0.70f
                lightCard -> 0.24f
                else -> 0.20f
            }
            val blend = when {
                swatch -> BlendMode.SrcOver
                lightCard -> BlendMode.Overlay
                else -> BlendMode.Screen
            }
            val rimAlpha = if (swatch) 0.60f else 0.35f
            val palette = hologramColors.map { it.copy(alpha = opacity) }
            val reflection = MovingShader.linear(Offset(1f, 0f), palette)
            val gleam = MovingShader.linear(Offset(1f, 0f),
                listOf(Color.Transparent, Color.White.copy(alpha = 0.13f), Color.Transparent))
            val rim = Brush.linearGradient(
                listOf(hologramColors[0], hologramColors[2], hologramColors[3]).map { it.copy(alpha = rimAlpha) },
                end = Offset(bounds.width, bounds.height),
            )
            val draw: DrawScope.() -> Unit = {
                val angle = tilt?.value ?: Offset.Zero
                val direction = lightAngle + (angle.x - angle.y) * 0.18
                val normal = Offset(sin(direction).toFloat(), cos(direction).toFloat())
                val progress = sweep?.value ?: 1f
                val travel = if (progress < 1f) (progress - 0.5f) * 0.80f else 0f
                val center = bounds.center + Offset(bounds.width * (angle.x * 0.21f + travel), bounds.height * angle.y * 0.25f)
                val span = normal * (bounds.width * abs(normal.x) + bounds.height * abs(normal.y)) * 0.56f
                drawRect(depth)
                val rotation = Math.toDegrees(kotlin.math.atan2(span.y.toDouble(), span.x.toDouble())).toFloat()
                drawRect(reflection.at(center, span.getDistance(), rotation), blendMode = blend)
                drawRect(gleam.at(center, span.getDistance() * 0.35f, rotation), blendMode = blend)
                inner.draw(this, rim)
            }
            draw
        }
    }
    return finish
}

internal class MovingShader(private val shader: Shader, displayedShader: Shader = shader) {
    private val transform = Matrix()
    private val brush = ShaderBrush(displayedShader)
    private var previousCenter = Offset.Unspecified
    private var previousScale = 0f
    private var previousRotation = 0f

    fun at(center: Offset, scale: Float = 1f, rotation: Float = 0f): Brush {
        if (center == previousCenter && scale == previousScale && rotation == previousRotation) return brush
        previousCenter = center
        previousScale = scale
        previousRotation = rotation
        transform.setScale(scale, scale)
        if (rotation != 0f) transform.postRotate(rotation)
        transform.postTranslate(center.x, center.y)
        shader.setLocalMatrix(transform)
        return brush
    }

    companion object {
        fun radial(radius: Float, alpha: Float) = MovingShader(RadialGradient(
            0f, 0f, radius, Color.White.copy(alpha = alpha).toArgb(), 0, Shader.TileMode.CLAMP,
        ))

        fun linear(span: Offset, colors: List<Color>, stops: FloatArray? = null) = MovingShader(LinearGradient(
            -span.x, -span.y, span.x, span.y, colors.map { it.toArgb() }.toIntArray(), stops, Shader.TileMode.CLAMP,
        ))
    }
}

private fun CardEdge.drawGlance(scope: DrawScope, bounds: Size, angle: Offset, shader: MovingShader) {
    val rim = rimPoint(bounds, Offset(-0.45f + angle.x * 1.6f, -0.85f + angle.y * 1.8f))
    draw(scope, shader.at(rim))
}

private fun rimPoint(bounds: Size, direction: Offset): Offset {
    val limit = maxOf(abs(direction.x), abs(direction.y), 0.001f)
    return bounds.center + Offset(bounds.width * direction.x, bounds.height * direction.y) / (2f * limit)
}

private fun CacheDrawScope.edge(radius: Dp, width: Dp, inset: Dp = 0.dp): CardEdge {
    val space = inset.toPx().coerceIn(0f, size.minDimension * 0.25f)
    val stroke = width.toPx().coerceAtMost(size.minDimension - space * 2f)
    val offset = space + stroke / 2f
    return CardEdge(
        Offset(offset, offset), Size(size.width - offset * 2f, size.height - offset * 2f),
        CornerRadius((radius.toPx() - offset).coerceAtLeast(0f)), Stroke(stroke),
    )
}

private class CardEdge(val inset: Offset, val bounds: Size, val radius: CornerRadius, val stroke: Stroke) {
    fun draw(scope: DrawScope, brush: Brush) = with(scope) {
        drawRoundRect(brush, inset, bounds, radius, style = stroke)
    }
}
