package app.dirhamrub.ui.camera

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import app.dirhamrub.domain.price.combineSplitPriceReads
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class PriceInput(val pixels: FloatArray, val width: Int)

internal enum class PaddleOcrState { WAITING, ACTIVE, PAUSED, UNAVAILABLE }

/** PP-OCRv6 reads one upright price at a time without occupying the camera executor. */
internal class FlagshipPriceRecognizer(private val context: Context) : AutoCloseable {
    private val worker = newAnalysisExecutor(threadName = "price-verification")
    private val power = context.getSystemService(PowerManager::class.java)
    private val busy = AtomicBoolean()
    @Volatile private var closed = false
    @Volatile private var ready = false
    @Volatile private var failed = false
    @Volatile private var lastReadAt = -ACTIVE_WINDOW_MS
    @Volatile private var cooldownUntil = 0L
    private var reader: Reader? = null
    private var started = false
    private var checkedAt = -POWER_CHECK_MS
    private var allowed = false
    private val _status = MutableStateFlow(PaddleOcrState.WAITING)
    val status = _status.asStateFlow()

    private fun warm() {
        started = true
        worker.execute {
            if (!closed) {
                reader = recoverOcr(TAG) {
                    val asset = context.assets.open("ocr/ppocrv6-price.onnx").use { it.readBytes() }
                    Reader(asset)
                }
                ready = reader != null
                failed = !ready
                if (failed) _status.value = PaddleOcrState.UNAVAILABLE
            }
        }
    }

    /** Called on the camera analysis thread. */
    @Synchronized
    fun available(): Boolean {
        val now = SystemClock.uptimeMillis()
        if (closed) return false
        if (now - checkedAt >= POWER_CHECK_MS) {
            checkedAt = now
            allowed = power?.isPowerSaveMode != true && (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
                (power?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE) < PowerManager.THERMAL_STATUS_MODERATE)
        }
        val paused = !allowed || now < cooldownUntil
        if (!paused && !started) warm()
        _status.value = when {
            failed -> PaddleOcrState.UNAVAILABLE
            paused -> PaddleOcrState.PAUSED
            now - lastReadAt < ACTIVE_WINDOW_MS -> PaddleOcrState.ACTIVE
            else -> PaddleOcrState.WAITING
        }
        return !paused && ready && !busy.get()
    }

    @Synchronized
    fun submit(input: PriceInput, cents: PriceInput?, onRead: (String?) -> Unit): Boolean {
        if (closed || !ready || !busy.compareAndSet(false, true)) return false
        worker.execute {
            val began = SystemClock.uptimeMillis()
            val text = try {
                if (closed) null else recoverOcr(TAG) {
                    reader?.let {
                        val whole = it.read(input)
                        val result = if (cents == null) whole else combineSplitPriceReads(whole, it.read(cents))
                        lastReadAt = SystemClock.uptimeMillis()
                        if (!closed) _status.value = PaddleOcrState.ACTIVE
                        result
                    }
                }
            } finally {
                val now = SystemClock.uptimeMillis()
                if (now - began > LONG_INFERENCE_MS) cooldownUntil = now + INFERENCE_COOLDOWN_MS
                busy.set(false)
            }
            onRead(text)
        }
        return true
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        worker.execute {
            recoverOcr(TAG) { reader?.close() }
            reader = null
        }
        worker.shutdown()
    }

    private class Reader(model: ByteArray) : AutoCloseable {
        private val environment = OrtEnvironment.getEnvironment().apply { setTelemetry(false) }
        private val session = OrtSession.SessionOptions().use { options ->
            options.setIntraOpNumThreads(2)
            options.setInterOpNumThreads(1)
            options.setMemoryPatternOptimization(false)
            environment.createSession(model, options)
        }
        private val inputName = session.inputNames.single()
        private val alphabet = session.metadata.customMetadata["character"].orEmpty().split('\n')

        fun read(input: PriceInput): String? {
            val shape = longArrayOf(1, 3, PADDLE_HEIGHT.toLong(), input.width.toLong())
            OnnxTensor.createTensor(environment, FloatBuffer.wrap(input.pixels), shape).use { tensor ->
                session.run(mapOf(inputName to tensor)).use { output ->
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
                    return text.toString().takeIf { it.isNotBlank() && lowestScore >= MIN_CONFIDENCE }
                }
            }
        }

        override fun close() = session.close()
    }

    private companion object {
        const val TAG = "DirhamCamera"
        const val POWER_CHECK_MS = 1_000L
        const val ACTIVE_WINDOW_MS = 2_000L
        const val LONG_INFERENCE_MS = 180L
        const val INFERENCE_COOLDOWN_MS = 2_500L
        const val MIN_CONFIDENCE = 0.88f
    }
}

internal const val PADDLE_HEIGHT = 48
