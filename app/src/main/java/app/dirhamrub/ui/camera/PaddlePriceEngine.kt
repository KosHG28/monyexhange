package app.dirhamrub.ui.camera

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtException
import ai.onnxruntime.OrtSession
import app.dirhamrub.domain.price.Box
import app.dirhamrub.domain.price.OcrLine
import app.dirhamrub.domain.price.OcrWord
import app.dirhamrub.domain.price.PaddleTextRegion
import app.dirhamrub.domain.price.PaddleTextRegions
import app.dirhamrub.domain.price.PriceLuma
import app.dirhamrub.domain.price.glyphHeight
import app.dirhamrub.domain.price.lineAngle
import java.nio.FloatBuffer
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.roundToInt

internal data class PaddlePriceRead(val text: String, val region: PaddleTextRegion) {
    fun toLine(transform: (FloatArray) -> Unit): OcrLine? {
        val p = region.corners()
        transform(p)
        val box = Box(
            minOf(p[0], p[2], p[4], p[6]), minOf(p[1], p[3], p[5], p[7]),
            maxOf(p[0], p[2], p[4], p[6]), maxOf(p[1], p[3], p[5], p[7]),
        )
        if (box.width <= 0f || box.height <= 0f || !box.area.isFinite()) return null
        val h = (hypot(p[6] - p[0], p[7] - p[1]) + hypot(p[4] - p[2], p[5] - p[3])) / 2f
        return OcrLine(listOf(OcrWord(text, box, glyphHeight(h, box))), lineAngle(listOf(box), p[2] - p[0], p[3] - p[1]))
    }
}

/** Paddle DB text detection and CTC recognition, using two reusable CPU sessions. */
internal class PaddlePriceEngine(detectorModel: ByteArray, readerModel: ByteArray, alphabet: List<String>) : AutoCloseable {
    // Load UTF-8 directly: the JNI metadata string can truncate the dictionary at supplementary characters.
    private val alphabet = alphabet.also { require(it.size == 18_708) { "Словарь PaddleOCR содержит ${it.size} строк" } }
    private val environment = OrtEnvironment.getEnvironment().apply { setTelemetry(false) }
    private val detector = open(detectorModel, "Детектор PaddleOCR")
    private val reader = try {
        open(readerModel, "Распознаватель PaddleOCR")
    } catch (error: Throwable) {
        detector.close()
        throw error
    }
    private val detectorInput = detector.inputNames.single()
    private val readerInput = reader.inputNames.single()
    private val regions = PaddleTextRegions()
    private var detectionPixels = FloatArray(0)

    fun read(frame: PriceLuma): List<PaddlePriceRead> {
        val started = System.nanoTime()
        val scale = (MAX_DETECT_SIDE.toFloat() / maxOf(frame.width, frame.height)).coerceAtMost(1f)
        val contentWidth = (frame.width * scale).roundToInt().coerceAtLeast(1)
        val contentHeight = (frame.height * scale).roundToInt().coerceAtLeast(1)
        val width = (contentWidth + 31) and -32
        val height = (contentHeight + 31) and -32
        val plane = width * height
        if (detectionPixels.size != plane * 3) detectionPixels = FloatArray(plane * 3)
        val sampled = detectionPixels
        for (y in 0 until height) for (x in 0 until width) {
            val index = y * width + x
            val value = if (x < contentWidth && y < contentHeight) {
                frame.normalized((x + 0.5f) / scale - 0.5f, (y + 0.5f) / scale - 0.5f)
            } else 1f
            sampled[index] = value
            sampled[index + plane] = value
            sampled[index + plane * 2] = value
        }
        val boxes = OnnxTensor.createTensor(environment, FloatBuffer.wrap(sampled), shape(width, height)).use { tensor ->
            detector.run(mapOf(detectorInput to tensor)).use { output ->
                val map = output[0] as OnnxTensor
                val dimensions = map.info.shape
                if (!dimensions.contentEquals(longArrayOf(1, 1, height.toLong(), width.toLong()))) return emptyList()
                val probabilities = FloatArray(plane)
                map.floatBuffer.get(probabilities)
                regions.find(probabilities, width, height, contentWidth, contentHeight)
            }
        }
        val byProminence = boxes.sortedByDescending {
            val relativeDistance = hypot(it.x - contentWidth / 2f, it.y - contentHeight / 2f) / MAX_DETECT_SIDE
            minOf(it.height, 55f) * it.score / (1f + 2f * relativeDistance)
        }
        val readings = ArrayList<PaddlePriceRead>()
        for ((index, box) in byProminence.take(MAX_WORDS).withIndex()) {
            if (index >= MIN_WORDS && System.nanoTime() - started > BUDGET_NS) break
            val region = box.copy(x = box.x / scale, y = box.y / scale, width = box.width / scale, height = box.height / scale)
            val text = recognize(frame, region) ?: continue
            readings += PaddlePriceRead(text, region)
        }
        return readings
    }

    private fun recognize(frame: PriceLuma, region: PaddleTextRegion): String? {
        val points = region.corners()
        val contentWidth = ceil(READ_HEIGHT * region.width / region.height).toInt().coerceIn(12, 320)
        val width = ((contentWidth + 15) and -16).coerceAtLeast(64)
        val plane = READ_HEIGHT * width
        val pixels = FloatArray(plane * 3)
        val dx = points[2] - points[0]
        val dy = points[3] - points[1]
        val vx = points[6] - points[0]
        val vy = points[7] - points[1]
        for (y in 0 until READ_HEIGHT) for (x in 0 until contentWidth) {
            val fx = (x + 0.5f) / contentWidth
            val fy = (y + 0.5f) / READ_HEIGHT
            val value = frame.normalized(points[0] + dx * fx + vx * fy, points[1] + dy * fx + vy * fy)
            val index = y * width + x
            pixels[index] = value
            pixels[index + plane] = value
            pixels[index + plane * 2] = value
        }
        OnnxTensor.createTensor(environment, FloatBuffer.wrap(pixels), shape(width, READ_HEIGHT)).use { tensor ->
            reader.run(mapOf(readerInput to tensor)).use { output ->
                val tokens = (output[0] as OnnxTensor).longBuffer ?: return null
                val scores = (output[1] as OnnxTensor).floatBuffer ?: return null
                var previous = 0
                var lowestScore = 1f
                val text = StringBuilder()
                while (tokens.hasRemaining() && scores.hasRemaining()) {
                    val token = tokens.get().toInt()
                    val score = scores.get()
                    if (token != 0 && token != previous) {
                        val symbol = if (token == alphabet.size + 1) " " else alphabet.getOrNull(token - 1) ?: return null
                        text.append(symbol)
                        if (symbol != " ") lowestScore = minOf(lowestScore, score)
                    }
                    previous = token
                }
                return text.toString().trim().takeIf { it.isNotBlank() && lowestScore >= MIN_CONFIDENCE }
            }
        }
    }

    private fun shape(width: Int, height: Int) = longArrayOf(1, 3, height.toLong(), width.toLong())

    private fun open(model: ByteArray, stage: String): OrtSession =
        try {
            OrtSession.SessionOptions().use { options ->
                options.setIntraOpNumThreads(2)
                options.setInterOpNumThreads(1)
                options.setMemoryPatternOptimization(false)
                environment.createSession(model, options)
            }
        } catch (error: OrtException) {
            throw IllegalStateException(stage, error)
        }

    override fun close() {
        try {
            reader.close()
        } finally {
            detector.close()
        }
    }

    private companion object {
        const val READ_HEIGHT = 48
        const val MAX_DETECT_SIDE = 608
        const val MIN_WORDS = 5
        const val MAX_WORDS = 14
        const val BUDGET_NS = 250_000_000L
        const val MIN_CONFIDENCE = 0.84f
    }
}

private fun PriceLuma.normalized(x: Float, y: Float): Float {
    val sx = x.coerceIn(0f, width - 1f)
    val sy = y.coerceIn(0f, height - 1f)
    val ix = sx.toInt()
    val iy = sy.toInt()
    val nx = minOf(ix + 1, width - 1)
    val ny = minOf(iy + 1, height - 1)
    val fx = sx - ix
    val fy = sy - iy
    val top = this[ix, iy] * (1f - fx) + this[nx, iy] * fx
    val bottom = this[ix, ny] * (1f - fx) + this[nx, ny] * fx
    return (top * (1f - fy) + bottom * fy) / 127.5f - 1f
}
