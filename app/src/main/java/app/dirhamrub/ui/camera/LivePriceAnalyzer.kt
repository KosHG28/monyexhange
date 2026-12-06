package app.dirhamrub.ui.camera

import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.os.SystemClock
import android.util.Size
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import app.dirhamrub.domain.price.PriceCandidate
import app.dirhamrub.domain.price.PriceOcrProfile
import app.dirhamrub.domain.price.orientedWidth
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognizer
import java.util.concurrent.Executor
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin

/** Keeps one OCR request in flight while returning every CameraX frame to the camera immediately. */
internal class LivePriceAnalyzer(
    private val recognizer: TextRecognizer,
    private val executor: Executor,
    private val pipeline: PricePipeline,
    private val generation: Long,
    private val profile: PriceOcrProfile,
    private val verifier: FlagshipPriceRecognizer?,
) : ImageAnalysis.Analyzer {
    @Volatile private var sensorToView: Matrix? = null
    private val motion = PriceMotionTracker()
    private var bytes = ByteArray(0)
    private var row = ByteArray(0)
    private var reading = false
    private var lastRead = -1_000L
    private var lastFullScan = -1_000L
    private var lastVerified: PriceCandidate? = null
    private var verifiedAt = 0L

    override fun getDefaultTargetResolution(): Size = Size(profile.width, profile.height)

    override fun getTargetCoordinateSystem(): Int = ImageAnalysis.COORDINATE_SYSTEM_VIEW_REFERENCED

    override fun updateTransform(matrix: Matrix?) {
        sensorToView = matrix?.let(::Matrix)
    }

    override fun analyze(image: ImageProxy) {
        try {
            val toView = sensorToView ?: return
            if (!pipeline.isLive(generation)) return
            if (pipeline.tracksPrint()) {
                val poses = recoverOcr(TAG) { motion.next(image, toView) }
                if (poses != null) pipeline.setMotion(generation, poses)
                else motion.reset()
            } else {
                motion.reset()
            }
            val now = SystemClock.uptimeMillis()
            if (!reading && now - lastRead >= profile.minIntervalMs) {
                recoverOcr(TAG) { recognize(image, toView, now) }
            }
        } finally {
            image.close()
        }
    }

    private fun recognize(image: ImageProxy, sensorToView: Matrix, now: Long) {
        val info = image.imageInfo
        val timestamp = info.timestamp
        val trackedBoxes = pipeline.trackedBoxes()
        val rotation = info.rotationDegrees
        val viewToImage = Matrix()
        if (!sensorToView.invert(viewToImage)) return
        viewToImage.postConcat(info.sensorToBufferTransformMatrix)
        val region = scanRegion(image, viewToImage, now)
        val crop = region ?: Rect(0, 0, image.width, image.height)
        val width = crop.width()
        val height = crop.height()
        val viewToCrop = Matrix(viewToImage).apply { postTranslate(-crop.left.toFloat(), -crop.top.toFloat()) }
        val cropToView = Matrix()
        if (!viewToCrop.invert(cropToView)) return
        val rotated = RectF(0f, 0f, width.toFloat(), height.toFloat())
        val bufferToRotated = Matrix().apply {
            setRotate(rotation.toFloat())
            mapRect(rotated)
            postTranslate(-rotated.left, -rotated.top)
        }
        val transform = Matrix()
        if (!bufferToRotated.invert(transform)) return
        transform.postConcat(cropToView)
        copyNv21(image, crop)
        val input = InputImage.fromByteArray(bytes, width, height, rotation, InputImage.IMAGE_FORMAT_NV21)
        val task = recognizer.process(input)
        lastRead = now
        if (region == null) lastFullScan = now
        reading = true
        task.addOnCompleteListener(executor) { result ->
            // Keep the copied frame leased while a secondary read is outstanding.
            val deferred = recoverOcr(TAG) {
                if (!pipeline.isLive(generation) || sensorToView != this.sensorToView) return@recoverOcr false
                val blocks = OcrMapper.map(if (result.isSuccessful) result.result else null, transform)
                val detection = pipeline.detect(blocks, generation) ?: return@recoverOcr false
                if (region != null && detection.prices.none { it.confident }) lastFullScan = -1_000L
                fun publish(output: PricePipeline.Detection) {
                    if (sensorToView == this.sensorToView) {
                        pipeline.onPrices(output, SystemClock.uptimeMillis(), generation, trackedBoxes) { labels, fresh ->
                            motion.sync(labels, fresh, timestamp)
                        }
                    }
                }
                val candidate = if (detection.prices.any { it.confident && !it.isOld } && verifier?.available() == true) {
                    val previous = lastVerified
                    detection.prices.firstOrNull {
                        it.confident && !it.isOld &&
                            !(previous != null && now - verifiedAt <= VERIFY_CACHE_MS &&
                                previous.value.compareTo(it.value) == 0 && previous.box.iou(it.box) >= 0.45f)
                    }
                } else null
                val priceInput = candidate?.let { uprightPrice(it, viewToCrop, width, height) }
                if (candidate != null && priceInput != null && verifier?.submit(priceInput) { text ->
                        executor.execute {
                            try {
                                recoverOcr(TAG) {
                                    if (!pipeline.isLive(generation) || sensorToView != this.sensorToView) return@recoverOcr
                                    val checked = text?.let(detection.parser::readCroppedAmount)
                                    val disagrees = checked != null && checked.compareTo(candidate.value) != 0
                                    if (checked != null && !disagrees) {
                                        lastVerified = candidate
                                        verifiedAt = now
                                    }
                                    val filtered = if (disagrees) detection.copy(prices = detection.prices.filterNot { it === candidate })
                                        else detection
                                    publish(filtered)
                                }
                            } finally {
                                reading = false
                            }
                        }
                    } == true) {
                    true
                } else {
                    publish(detection)
                    false
                }
            }
            if (deferred != true) reading = false
        }
    }

    private fun scanRegion(image: ImageProxy, viewToImage: Matrix, now: Long): Rect? {
        if (now - lastFullScan >= profile.fullScanIntervalMs) return null
        val area = pipeline.singlePriceRegion() ?: return null
        viewToImage.mapRect(area)
        val left = (floor(area.left).toInt().coerceIn(0, image.width) and -2)
        val top = (floor(area.top).toInt().coerceIn(0, image.height) and -2)
        val right = ((ceil(area.right).toInt().coerceIn(0, image.width) + 1) and -2).coerceAtMost(image.width and -2)
        val bottom = ((ceil(area.bottom).toInt().coerceIn(0, image.height) + 1) and -2).coerceAtMost(image.height and -2)
        val region = Rect(left, top, right, bottom)
        return region.takeIf { it.width() >= 64 && it.height() >= 48 &&
            it.width() * it.height() <= image.width * image.height * 0.65f }
    }

    private fun uprightPrice(candidate: PriceCandidate, viewToCrop: Matrix, width: Int, height: Int): PriceInput? {
        val originalWidth = orientedWidth(candidate.box.width, candidate.height, candidate.angle) ?: return null
        val horizontal = originalWidth + candidate.height * 0.28f
        val vertical = candidate.height * 1.28f
        if (horizontal <= 0f || vertical <= 0f) return null
        val radians = Math.toRadians(candidate.angle.toDouble())
        val cos = cos(radians).toFloat()
        val sin = sin(radians).toFloat()
        val centerX = candidate.box.centerX
        val centerY = candidate.box.centerY
        val points = floatArrayOf(
            centerX - horizontal * cos / 2f + vertical * sin / 2f, centerY - horizontal * sin / 2f - vertical * cos / 2f,
            centerX + horizontal * cos / 2f + vertical * sin / 2f, centerY + horizontal * sin / 2f - vertical * cos / 2f,
            centerX - horizontal * cos / 2f - vertical * sin / 2f, centerY - horizontal * sin / 2f + vertical * cos / 2f,
        )
        viewToCrop.mapPoints(points)
        val dx = points[2] - points[0]
        val dy = points[3] - points[1]
        val vx = points[4] - points[0]
        val vy = points[5] - points[1]
        val corners = floatArrayOf(points[0], points[1], points[2], points[3], points[4], points[5], points[2] + vx, points[3] + vy)
        for (i in corners.indices step 2) {
            if (corners[i] !in 0f..<width - 1f || corners[i + 1] !in 0f..<height - 1f) return null
        }
        val contentWidth = ceil(PADDLE_HEIGHT * horizontal / vertical).toInt().coerceIn(16, 320)
        val modelWidth = ((contentWidth + 15) and -16).coerceAtLeast(64)
        val plane = PADDLE_HEIGHT * modelWidth
        val pixels = FloatArray(plane * 3)
        for (y in 0 until PADDLE_HEIGHT) for (x in 0 until contentWidth) {
            val fx = (x + 0.5f) / contentWidth
            val fy = (y + 0.5f) / PADDLE_HEIGHT
            val sx = points[0] + dx * fx + vx * fy
            val sy = points[1] + dy * fx + vy * fy
            val ix = sx.toInt()
            val iy = sy.toInt()
            val w = sx - ix
            val h = sy - iy
            val start = iy * width + ix
            fun luma(index: Int) = bytes[index].toInt() and 255
            val top = luma(start) * (1f - w) + luma(start + 1) * w
            val bottom = luma(start + width) * (1f - w) + luma(start + width + 1) * w
            val value = (top * (1f - h) + bottom * h) / 127.5f - 1f
            val dest = y * modelWidth + x
            pixels[dest] = value
            pixels[dest + plane] = value
            pixels[dest + 2 * plane] = value
        }
        return PriceInput(pixels, modelWidth)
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
                source.get(bytes, dest, width)
            } else {
                source.get(row, 0, length)
                for (x in 0 until width) bytes[dest + x * step] = row[x * plane.pixelStride]
            }
        }
    }

    private companion object {
        const val TAG = "DirhamCamera"
        const val VERIFY_CACHE_MS = 1_500L
    }
}
