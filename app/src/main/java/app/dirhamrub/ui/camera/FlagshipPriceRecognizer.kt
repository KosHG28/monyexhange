package app.dirhamrub.ui.camera

import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import app.dirhamrub.diag.CrashLog
import app.dirhamrub.domain.price.PriceLuma
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class PaddleOcrState { WAITING, ACTIVE, FALLBACK, PAUSED, UNAVAILABLE }

/** Runs the flagship detector and recognizer on a separate thread. */
internal class FlagshipPriceRecognizer(private val context: Context) : AutoCloseable {
    private val worker = newAnalysisExecutor(threadName = "paddle-price-ocr")
    private val power = context.getSystemService(PowerManager::class.java)
    private val busy = AtomicBoolean()
    @Volatile private var closed = false
    @Volatile private var ready = false
    @Volatile private var failed = false
    @Volatile private var cooldownUntil = 0L
    private var reader: PaddlePriceEngine? = null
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
                    try {
                        val detector = context.assets.open("ocr/ppocrv6-price-det.onnx").use { it.readBytes() }
                        val recognizer = context.assets.open("ocr/ppocrv6-price.onnx").use { it.readBytes() }
                        val alphabet = context.assets.open("ocr/ppocrv6-characters.txt").bufferedReader().use { it.readLines() }
                        PaddlePriceEngine(detector, recognizer, alphabet)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        CrashLog.recordHandled(context, "Запуск PaddleOCR", error)
                        throw error
                    } catch (error: LinkageError) {
                        CrashLog.recordHandled(context, "Запуск ONNX Runtime для PaddleOCR", error)
                        throw error
                    }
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
            !ready -> PaddleOcrState.WAITING
            _status.value == PaddleOcrState.ACTIVE -> PaddleOcrState.ACTIVE
            else -> PaddleOcrState.FALLBACK
        }
        return !paused && ready && !busy.get()
    }

    @Synchronized
    fun submit(frame: PriceLuma, onRead: (List<PaddlePriceRead>?) -> Unit): Boolean {
        if (closed || !ready || !busy.compareAndSet(false, true)) return false
        worker.execute {
            val began = SystemClock.uptimeMillis()
            val text = try {
                if (closed) null else recoverOcr(TAG) {
                    reader?.read(frame)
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

    fun primaryUsed() {
        if (!closed && ready && SystemClock.uptimeMillis() >= cooldownUntil) _status.value = PaddleOcrState.ACTIVE
    }

    fun fallbackUsed() {
        if (_status.value == PaddleOcrState.ACTIVE) _status.value = PaddleOcrState.FALLBACK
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

    private companion object {
        const val TAG = "DirhamCamera"
        const val POWER_CHECK_MS = 1_000L
        const val LONG_INFERENCE_MS = 480L
        const val INFERENCE_COOLDOWN_MS = 2_500L
    }
}
