package app.dirhamrub.ui.camera

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.SystemClock
import android.util.Size
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.mlkit.vision.MlKitAnalyzer
import androidx.core.graphics.createBitmap
import app.dirhamrub.domain.price.Box
import app.dirhamrub.domain.price.PriceFocusPass
import app.dirhamrub.domain.price.PriceFocusRetry
import app.dirhamrub.domain.price.PriceLuma
import app.dirhamrub.domain.price.PriceOcrProfile
import app.dirhamrub.domain.price.PriceScanSchedule
import app.dirhamrub.domain.price.upright
import app.dirhamrub.domain.price.useNativePriceRead
import app.dirhamrub.domain.wallet.Currency
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognizer
import java.util.concurrent.Executor
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Keeps one OCR request in flight while returning every CameraX frame to the camera immediately. */
internal class LivePriceAnalyzer(
    private val recognizer: TextRecognizer,
    private val executor: Executor,
    private val pipeline: PricePipeline,
    private val generation: Long,
    private val profile: PriceOcrProfile,
    private val paddle: FlagshipPriceRecognizer?,
) : ImageAnalysis.Analyzer {
    @Volatile private var sensorToView: Matrix? = null
    // Keep the frame used by Paddle available for replay even when analysis is running at 120 Hz.
    private val motion = if (paddle == null) PriceMotionTracker() else PriceMotionTracker(bufferedFrames = 54)
    private var bytes = ByteArray(0)
    private var focusLuma = ByteArray(0)
    private var focusPixels = IntArray(0)
    private val focusRetry = PriceFocusRetry()
    private val schedule = PriceScanSchedule(profile)
    private var aimRevision = 0L
    private var tapped = false
    private var row = ByteArray(0)
    private var reading = false
    private var lastRead = -1_000L
    private var lastPaddleAt = -PADDLE_INTERVAL_MS
    private var paddleRetryAt = 0L
    private var missedReads = 0
    private var prefersNative = false
    private var lastNativeProbe = -NATIVE_PROBE_INTERVAL_MS
    private data class NativeRead(
        val timestamp: Long, val began: Long, val transform: Matrix, val boxes: Map<Long, Box>,
        val aimRevision: Long,
    )
    private data class PaddleRead(
        val timestamp: Long, val began: Long, val transform: Matrix, val boxes: Map<Long, Box>,
        val aimRevision: Long, val currency: Currency,
    )
    private var paddleRead: PaddleRead? = null
    private var nativeRead: NativeRead? = null
    private val nativeAnalyzer = MlKitAnalyzer(
        listOf(recognizer), ImageAnalysis.COORDINATE_SYSTEM_VIEW_REFERENCED, executor,
    ) { output ->
        val request = nativeRead?.takeIf { it.timestamp == output.timestamp } ?: return@MlKitAnalyzer
        nativeRead = null
        if (request.transform != sensorToView || request.aimRevision != pipeline.tagAimRevision() ||
            !pipeline.isLive(generation)) return@MlKitAnalyzer
        recoverOcr(TAG) {
            val blocks = OcrMapper.map(output.getValue(recognizer), currency = pipeline.spendCurrency())
            val detection = pipeline.detect(blocks, generation) ?: return@recoverOcr
            val confident = detection.prices.any { it.confident && !it.isOld }
            focusRetry.observed(confident)
            // Some camera stacks work better on their native media image. Keep the successful path for this session.
            prefersNative = confident
            if (confident) missedReads = 0 else missedReads++
            publish(detection, request.timestamp, request.boxes, request.aimRevision)
        }
    }

    override fun getDefaultTargetResolution(): Size = Size(profile.width, profile.height)

    override fun getTargetCoordinateSystem(): Int = ImageAnalysis.COORDINATE_SYSTEM_VIEW_REFERENCED

    override fun updateTransform(matrix: Matrix?) {
        sensorToView = matrix?.let(::Matrix)
        nativeAnalyzer.updateTransform(matrix)
    }

    override fun analyze(image: ImageProxy) {
        var handedToCameraX = false
        try {
            val toView = sensorToView ?: return
            if (!pipeline.isLive(generation)) return
            val revision = pipeline.tagAimRevision()
            if (aimRevision != revision) {
                aimRevision = revision
                focusRetry.restart()
                tapped = true
                paddleRead = null
                paddleRetryAt = 0L
                lastPaddleAt = -PADDLE_INTERVAL_MS
            }
            var tracked = false
            if (pipeline.tracksMotion()) {
                val update = recoverOcr(TAG) { motion.next(image, toView, pipeline.frames.value.labels) }
                if (update != null) {
                    pipeline.setMotion(generation, update)
                    tracked = pipeline.frames.value.focus?.id?.let(motion::hasFreshPose) == true
                } else motion.reset()
            } else {
                motion.reset()
            }
            val now = SystemClock.uptimeMillis()
            if (nativeRead?.let { now - it.began >= NATIVE_PROBE_INTERVAL_MS } == true) nativeRead = null
            paddleRead?.let {
                if (now - it.began < PADDLE_TIMEOUT_MS) return
                paddleRead = null
                paddleRetryAt = now + PADDLE_FALLBACK_MS
            }
            if (!reading && nativeRead == null && now - lastRead >= profile.readIntervalMs(tracked)) {
                if (tapped) {
                    tapped = false
                    val pass = focusRetry.nextPass(now)
                    if (pass != null && recoverOcr(TAG) { recognize(image, toView, now, revision, pass) } == true) return
                }
                if (tracked && !schedule.surveyDue(now)) {
                    val target = pipeline.verification(schedule, now, motion::hasFreshPose) ?: return
                    // This is an independent, contrast-enhanced ML Kit read of the original
                    // camera pixels, even when the last survey was done by Paddle.
                    if (recoverOcr(TAG) { recognize(image, toView, now, revision, target.pass, target) } == true) return
                }
                val focusPass = if (!tracked) focusRetry.nextPass(now) else null
                if (focusPass != null && recoverOcr(TAG) { recognize(image, toView, now, revision, focusPass) } == true) return
                if (paddle?.available() == true && now >= paddleRetryAt) {
                    if (now - lastPaddleAt < PADDLE_INTERVAL_MS) return
                    if (recoverOcr(TAG) { startPaddle(paddle, image, toView, now, revision) } == true) return
                }
                paddle?.fallbackUsed()
                // Only use camera-owned images to reacquire a price. Detached input releases the camera frame immediately.
                val confirmedFocus = pipeline.frames.value.focus?.unsure == false
                if (useNativePriceRead(tracked, prefersNative, missedReads, now - lastNativeProbe >= NATIVE_PROBE_INTERVAL_MS, confirmedFocus)) {
                    nativeRead = NativeRead(image.imageInfo.timestamp, now, toView, pipeline.trackedBoxes(), revision)
                    lastNativeProbe = now
                    lastRead = now
                    handedToCameraX = recoverOcr(TAG) { nativeAnalyzer.analyze(image); true } == true
                    if (handedToCameraX) schedule.surveyed(now) else nativeRead = null
                } else if (recoverOcr(TAG) { recognize(image, toView, now, revision) } != true) {
                    missedReads++
                }
            }
        } finally {
            if (!handedToCameraX) image.close()
        }
    }

    private fun recognize(
        image: ImageProxy, sensorToView: Matrix, now: Long, revision: Long, focusPass: PriceFocusPass? = null,
        verification: PricePipeline.Verification? = null,
    ): Boolean {
        val info = image.imageInfo
        val timestamp = info.timestamp
        val trackedBoxes = pipeline.trackedBoxes()
        val rotation = info.rotationDegrees
        val viewToImage = viewToBuffer(image, sensorToView) ?: return false
        val focus = if (focusPass != null && verification == null) pipeline.priceFocusRegion() ?: return false else null
        val outline = if (focus != null && focusPass?.angle == 0f) motion.findTagInView(focus, focusPass.invert) else null
        val area = verification?.area ?: outline?.let(::tagCrop) ?: focus?.let { RectF(it.left, it.top, it.right, it.bottom) }
        val crop = if (area == null) Rect(0, 0, image.width, image.height) else {
            boundedRegion(image, viewToImage, area) ?: return false
        }
        val width = crop.width()
        val height = crop.height()
        val viewToCrop = Matrix(viewToImage).apply { postTranslate(-crop.left.toFloat(), -crop.top.toFloat()) }
        val cropToView = Matrix()
        if (!viewToCrop.invert(cropToView)) return false
        val rotated = RectF(0f, 0f, width.toFloat(), height.toFloat())
        val planeToRect = outline?.let { straightenTag(it, viewToCrop, rotated) }
        val bufferToRotated = planeToRect ?: Matrix().apply {
            setRotate(rotation + (focusPass?.angle ?: 0f))
            mapRect(rotated)
            postTranslate(-rotated.left, -rotated.top)
        }
        val scale = if (focusPass == null) 1f else (1_120f / maxOf(rotated.width(), rotated.height())).coerceIn(0.8f, 1.45f)
        if (focusPass != null) bufferToRotated.postScale(scale, scale)
        val transform = Matrix()
        if (!bufferToRotated.invert(transform)) return false
        transform.postConcat(cropToView)
        val enhanced = if (focusPass != null) {
            if (focusLuma.size != width * height) focusLuma = ByteArray(width * height)
            copyPlane(image.planes[0], crop.left, crop.top, width, height, 0, width, 1, destination = focusLuma)
            enhancedFocus(width, height, rotated, scale, bufferToRotated, focusPass.invert)
        } else null
        val task = try {
            val input = if (enhanced != null) InputImage.fromBitmap(enhanced, 0) else {
                copyNv21(image, crop)
                InputImage.fromByteArray(bytes, width, height, rotation, InputImage.IMAGE_FORMAT_NV21)
            }
            recognizer.process(input)
        } catch (error: Throwable) {
            enhanced?.recycle()
            throw error
        }
        lastRead = now
        if (area == null) schedule.surveyed(now)
        reading = true
        task.addOnCompleteListener(executor) { result ->
            try {
                recoverOcr(TAG) {
                    if (!pipeline.isLive(generation) || sensorToView != this.sensorToView ||
                        revision != pipeline.tagAimRevision()) return@recoverOcr
                    val blocks = OcrMapper.map(if (result.isSuccessful) result.result else null, transform, pipeline.spendCurrency())
                    val detection = pipeline.detect(blocks, generation) ?: return@recoverOcr
                    if (verification != null) {
                        if (motion.hasFreshPose(verification.id)) {
                            publish(detection, timestamp, trackedBoxes, revision, verification.id)
                        }
                        return@recoverOcr
                    }
                    val found = detection.prices.any { it.confident && !it.isOld }
                    focusRetry.observed(found)
                    if (found) {
                        missedReads = 0
                        prefersNative = false
                    } else {
                        missedReads++
                    }
                    publish(detection, timestamp, trackedBoxes, revision)
                }
            } finally {
                enhanced?.recycle()
                reading = false
            }
        }
        return true
    }

    private fun startPaddle(
        engine: FlagshipPriceRecognizer, image: ImageProxy, sensorToView: Matrix, now: Long, revision: Long,
    ): Boolean {
        val currency = pipeline.spendCurrency()
        val region = pipeline.visibleRegion() ?: return false
        val viewToBuffer = viewToBuffer(image, sensorToView) ?: return false
        val crop = boundedRegion(image, viewToBuffer, RectF(region.left, region.top, region.right, region.bottom)) ?: return false
        val width = crop.width()
        val height = crop.height()
        val pixels = ByteArray(width * height)
        copyPlane(image.planes[0], crop.left, crop.top, width, height, 0, width, 1, destination = pixels)
        val rotation = image.imageInfo.rotationDegrees
        val transform = Matrix().apply {
            setRotate(rotation.toFloat())
            val bounds = RectF(0f, 0f, width.toFloat(), height.toFloat())
            mapRect(bounds)
            postTranslate(-bounds.left, -bounds.top)
        }
        val uprightToView = Matrix()
        if (!transform.invert(uprightToView)) return false
        val bufferToView = Matrix()
        if (!viewToBuffer.invert(bufferToView)) return false
        uprightToView.postTranslate(crop.left.toFloat(), crop.top.toFloat())
        uprightToView.postConcat(bufferToView)
        val request = PaddleRead(image.imageInfo.timestamp, now, sensorToView, pipeline.trackedBoxes(), revision, currency)
        if (!engine.submit(PriceLuma(width, height, pixels).upright(rotation)) { readings ->
                executor.execute {
                    if (paddleRead === request) {
                        paddleRead = null
                        completePaddle(engine, request, readings, uprightToView)
                    }
                }
            }) return false
        paddleRead = request
        lastPaddleAt = now
        lastRead = now
        return true
    }

    private fun completePaddle(
        engine: FlagshipPriceRecognizer, request: PaddleRead, readings: List<PaddlePriceRead>?, uprightToView: Matrix,
    ) {
        if (request.transform != sensorToView || request.aimRevision != pipeline.tagAimRevision() ||
            request.currency != pipeline.spendCurrency() || !pipeline.isLive(generation)) return
        val detection = recoverOcr(TAG) {
            readings?.let { pipeline.detect(OcrMapper.mapPaddle(it, uprightToView), generation) }
        }
        if (detection == null || detection.prices.none { it.confident && !it.isOld }) {
            paddleRetryAt = SystemClock.uptimeMillis() + PADDLE_FALLBACK_MS
            engine.fallbackUsed()
            return
        }
        // A timeout or miss must leave the survey due so ML Kit gets the very next frame.
        schedule.surveyed(request.began)
        focusRetry.observed(true)
        prefersNative = false
        missedReads = 0
        engine.primaryUsed()
        publish(detection, request.timestamp, request.boxes, request.aimRevision)
    }

    private fun publish(
        detection: PricePipeline.Detection, timestamp: Long, trackedBoxes: Map<Long, Box>, revision: Long,
        verificationId: Long? = null,
    ) {
        val boxes = if (verificationId == null) motion.withPending(trackedBoxes, detection.prices, timestamp) else trackedBoxes
        val pending = pipeline.onPrices(detection, SystemClock.uptimeMillis(), generation, boxes, revision, verificationId) { labels, fresh ->
            motion.sync(labels, fresh, timestamp)
        }
        if (pending != null) motion.rememberPending(pending, timestamp)
    }

    private fun boundedRegion(image: ImageProxy, viewToImage: Matrix, area: RectF): Rect? {
        viewToImage.mapRect(area)
        val left = (floor(area.left).toInt().coerceIn(0, image.width) and -2)
        val top = (floor(area.top).toInt().coerceIn(0, image.height) and -2)
        val right = ((ceil(area.right).toInt().coerceIn(0, image.width) + 1) and -2).coerceAtMost(image.width and -2)
        val bottom = ((ceil(area.bottom).toInt().coerceIn(0, image.height) + 1) and -2).coerceAtMost(image.height and -2)
        val region = Rect(left, top, right, bottom)
        return region.takeIf { it.width() >= 64 && it.height() >= 48 }
    }

    private fun tagCrop(outline: FloatArray): RectF {
        val bounds = RectF(outline[0], outline[1], outline[0], outline[1])
        for (i in outline.indices step 2) {
            bounds.left = minOf(bounds.left, outline[i])
            bounds.top = minOf(bounds.top, outline[i + 1])
            bounds.right = maxOf(bounds.right, outline[i])
            bounds.bottom = maxOf(bounds.bottom, outline[i + 1])
        }
        return bounds.apply { inset(-4f, -4f) }
    }

    private fun straightenTag(outline: FloatArray, viewToCrop: Matrix, output: RectF): Matrix? {
        fun edge(points: FloatArray, start: Int): Float {
            val next = (start + 1) % 4
            return hypot(points[next * 2] - points[start * 2], points[next * 2 + 1] - points[start * 2 + 1])
        }
        var first = if (edge(outline, 0) + edge(outline, 2) >= edge(outline, 1) + edge(outline, 3)) 0 else 1
        if (outline[first * 2] > outline[((first + 1) % 4) * 2]) first = (first + 2) % 4
        val input = FloatArray(8) { i -> outline[(first * 2 + i) % 8] }
        viewToCrop.mapPoints(input)
        val width = (edge(input, 0) + edge(input, 2)) / 2f
        val height = (edge(input, 1) + edge(input, 3)) / 2f
        if (width < 32f || height < 16f) return null
        val pad = (height * 0.045f).coerceIn(2f, 6f)
        val target = floatArrayOf(pad, pad, width + pad, pad, width + pad, height + pad, pad, height + pad)
        val matrix = Matrix()
        if (!matrix.setPolyToPoly(input, 0, target, 0, 4)) return null
        output.set(0f, 0f, width + 2f * pad, height + 2f * pad)
        return matrix
    }

    private fun enhancedFocus(width: Int, height: Int, rotated: RectF, scale: Float, transform: Matrix, invert: Boolean): Bitmap {
        val histogram = IntArray(256)
        for (i in focusLuma.indices step 16) histogram[focusLuma[i].toInt() and 255]++
        val cutoff = (focusLuma.size / 16 * 0.04f).roundToInt()
        var first = 0
        var last = 255
        var low = histogram[first]
        var high = histogram[last]
        while (low < cutoff && first < 255) low += histogram[++first]
        while (high < cutoff && last > 0) high += histogram[--last]
        val range = last - first
        val levels = IntArray(256) { value ->
            val level = if (range in 34..232) ((value - first) * 255 / range).coerceIn(0, 255) else value
            val gray = if (invert) 255 - level else level
            0xff000000.toInt() or (gray * 0x010101)
        }
        if (focusPixels.size != focusLuma.size) focusPixels = IntArray(focusLuma.size)
        for (i in focusPixels.indices) focusPixels[i] = levels[focusLuma[i].toInt() and 255]
        val gray = Bitmap.createBitmap(focusPixels, width, height, Bitmap.Config.ARGB_8888)
        try {
            val result = createBitmap(ceil(rotated.width() * scale).toInt(), ceil(rotated.height() * scale).toInt())
            Canvas(result).apply {
                drawColor(levels[128])
                drawBitmap(gray, transform, Paint(Paint.FILTER_BITMAP_FLAG))
            }
            return result
        } finally {
            gray.recycle()
        }
    }

    private fun viewToBuffer(image: ImageProxy, sensorToView: Matrix): Matrix? {
        val transform = Matrix()
        if (!sensorToView.invert(transform)) return null
        transform.postConcat(image.imageInfo.sensorToBufferTransformMatrix)
        return transform
    }

    /** The OCR task owns this copy until completion. The next preview frame can use a different camera buffer. */
    private fun copyNv21(image: ImageProxy, crop: Rect) {
        val width = crop.width()
        val height = crop.height()
        val pixels = width * height
        val size = pixels + pixels / 2
        if (bytes.size != size) bytes = ByteArray(size)
        val planes = image.planes
        copyPlane(planes[0], crop.left, crop.top, width, height, 0, width, 1)
        copyPlane(planes[2], crop.left / 2, crop.top / 2, width / 2, height / 2, pixels, width, 2)
        copyPlane(planes[1], crop.left / 2, crop.top / 2, width / 2, height / 2, pixels + 1, width, 2)
    }

    private fun copyPlane(
        plane: ImageProxy.PlaneProxy, left: Int, top: Int, width: Int, height: Int, offset: Int, stride: Int, step: Int,
        destination: ByteArray = bytes,
    ) {
        val source = plane.buffer.duplicate()
        val start = source.position() + left * plane.pixelStride + top * plane.rowStride
        val length = (width - 1) * plane.pixelStride + 1
        if (step != 1 || plane.pixelStride != 1) {
            if (row.size < length) row = ByteArray(length)
        }
        for (y in 0 until height) {
            source.position(start + y * plane.rowStride)
            val dest = offset + y * stride
            if (step == 1 && plane.pixelStride == 1) {
                source.get(destination, dest, width)
            } else {
                source.get(row, 0, length)
                for (x in 0 until width) destination[dest + x * step] = row[x * plane.pixelStride]
            }
        }
    }

    private companion object {
        const val TAG = "DirhamCamera"
        const val PADDLE_INTERVAL_MS = 160L
        const val PADDLE_TIMEOUT_MS = 420L
        const val PADDLE_FALLBACK_MS = 350L
        const val NATIVE_PROBE_INTERVAL_MS = 1_200L
    }
}
