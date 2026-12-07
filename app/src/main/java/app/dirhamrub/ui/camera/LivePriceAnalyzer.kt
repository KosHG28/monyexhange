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
import app.dirhamrub.domain.price.Box
import app.dirhamrub.domain.price.MoroccanFocusRetry
import app.dirhamrub.domain.price.PriceCandidate
import app.dirhamrub.domain.price.PriceCrop
import app.dirhamrub.domain.price.PriceOcrProfile
import app.dirhamrub.domain.price.PriceParser
import app.dirhamrub.domain.price.PriceReadingConsensus
import app.dirhamrub.domain.price.orientedWidth
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognizer
import java.util.concurrent.Executor
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.roundToInt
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
    private var nativeLuma = ByteArray(0)
    private var focusLuma = ByteArray(0)
    private var focusPixels = IntArray(0)
    private val focusRetry = MoroccanFocusRetry().apply { restart() }
    private var aimRevision = 0L
    private var row = ByteArray(0)
    private var reading = false
    private var lastRead = -1_000L
    private var lastFullScan = -1_000L
    private val consensus = PriceReadingConsensus()
    private var verificationParser: PriceParser? = null
    private var verificationTransform: Matrix? = null
    private var lastVerificationSample = -VERIFY_INTERVAL_MS
    private var missedReads = 0
    private var useNativeInput = false
    private var lastNativeProbe = -NATIVE_PROBE_INTERVAL_MS
    private var lastNativeResult = -NATIVE_TRACKING_INTERVAL_MS
    private data class PriceSource(val luma: ByteArray, val width: Int, val height: Int, val viewToPixels: Matrix)
    private data class NativeRead(
        val timestamp: Long, val began: Long, val transform: Matrix, val boxes: Map<Long, Box>,
        val verificationSource: PriceSource?,
        val aimRevision: Long,
    )
    private var nativeRead: NativeRead? = null
    private val nativeAnalyzer = MlKitAnalyzer(
        listOf(recognizer), ImageAnalysis.COORDINATE_SYSTEM_VIEW_REFERENCED, executor,
    ) { output ->
        val request = nativeRead?.takeIf { it.timestamp == output.timestamp } ?: return@MlKitAnalyzer
        nativeRead = null
        if (request.transform != sensorToView || request.aimRevision != pipeline.tagAimRevision() ||
            !pipeline.isLive(generation)) return@MlKitAnalyzer
        recoverOcr(TAG) {
            val blocks = OcrMapper.map(output.getValue(recognizer), moroccan = pipeline.readsMoroccanTags())
            val detection = pipeline.detect(blocks, generation) ?: return@recoverOcr
            val confident = detection.prices.any { it.confident }
            if (pipeline.readsMoroccanTags()) focusRetry.observed(confident)
            // Some camera stacks work better on their native media image. Keep the successful path for this session.
            if (confident) useNativeInput = true
            publish(detection, request.timestamp, request.boxes, request.aimRevision)
            request.verificationSource?.let { verify(detection, request.transform, it, request.began, request.aimRevision) }
            lastNativeResult = SystemClock.uptimeMillis()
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
                motion.reset()
                consensus.reset()
            }
            var tracked = false
            val tracksPrint = pipeline.tracksPrint()
            if (tracksPrint) {
                val poses = recoverOcr(TAG) { motion.next(image, toView) }
                if (poses != null) {
                    pipeline.setMotion(generation, poses)
                    tracked = pipeline.frames.value.focus?.id?.let(motion::hasFreshPose) == true
                } else motion.reset()
            } else {
                motion.reset()
            }
            val now = SystemClock.uptimeMillis()
            if (nativeRead?.let { now - it.began >= NATIVE_PROBE_INTERVAL_MS } == true) nativeRead = null
            // Native ML Kit holds the camera image. Leave time for cheap positioning frames once the price is locked.
            if (useNativeInput && tracked && (now - lastRead < NATIVE_TRACKING_INTERVAL_MS ||
                    now - lastNativeResult < NATIVE_TRACKING_GAP_MS)) return
            if (!reading && nativeRead == null && now - lastRead >= profile.minIntervalMs) {
                val focusAngle = if (pipeline.readsMoroccanTags()) focusRetry.nextAngle(now) else null
                if (focusAngle == 0f && !tracksPrint) recoverOcr(TAG) { motion.next(image, toView) }
                if (focusAngle != null && recoverOcr(TAG) { recognize(image, toView, now, revision, focusAngle) } == true) return
                if (useNativeInput || missedReads >= 2 && now - lastNativeProbe >= NATIVE_PROBE_INTERVAL_MS) {
                    val source = if (reserveVerificationSample(now)) recoverOcr(TAG) { copyNativeLuma(image, toView) } else null
                    nativeRead = NativeRead(image.imageInfo.timestamp, now, toView, pipeline.trackedBoxes(), source, revision)
                    lastNativeProbe = now
                    lastRead = now
                    handedToCameraX = recoverOcr(TAG) { nativeAnalyzer.analyze(image); true } == true
                    if (!handedToCameraX) nativeRead = null
                } else if (recoverOcr(TAG) { recognize(image, toView, now, revision) } != true) {
                    missedReads++
                }
            }
        } finally {
            if (!handedToCameraX) image.close()
        }
    }

    private fun recognize(image: ImageProxy, sensorToView: Matrix, now: Long, revision: Long, focusAngle: Float? = null): Boolean {
        val info = image.imageInfo
        val timestamp = info.timestamp
        val trackedBoxes = pipeline.trackedBoxes()
        val rotation = info.rotationDegrees
        val viewToImage = viewToBuffer(image, sensorToView) ?: return false
        val focus = if (focusAngle != null) pipeline.moroccanFocusRegion() ?: return false else null
        val outline = if (focus != null && focusAngle == 0f) motion.findTagInView(focus) else null
        val region = if (focus == null) scanRegion(image, viewToImage, now) else {
            val area = outline?.let(::tagCrop) ?: RectF(focus.left, focus.top, focus.right, focus.bottom)
            boundedRegion(image, viewToImage, area) ?: return false
        }
        val crop = region ?: Rect(0, 0, image.width, image.height)
        val width = crop.width()
        val height = crop.height()
        val viewToCrop = Matrix(viewToImage).apply { postTranslate(-crop.left.toFloat(), -crop.top.toFloat()) }
        val cropToView = Matrix()
        if (!viewToCrop.invert(cropToView)) return false
        val rotated = RectF(0f, 0f, width.toFloat(), height.toFloat())
        val planeToRect = outline?.let { straightenTag(it, viewToCrop, rotated) }
        val bufferToRotated = planeToRect ?: Matrix().apply {
            setRotate(rotation + (focusAngle ?: 0f))
            mapRect(rotated)
            postTranslate(-rotated.left, -rotated.top)
        }
        val scale = if (focusAngle == null) 1f else (1_120f / maxOf(rotated.width(), rotated.height())).coerceIn(0.8f, 1.45f)
        if (focusAngle != null) bufferToRotated.postScale(scale, scale)
        val transform = Matrix()
        if (!bufferToRotated.invert(transform)) return false
        transform.postConcat(cropToView)
        val enhanced = if (focusAngle != null) {
            if (focusLuma.size != width * height) focusLuma = ByteArray(width * height)
            copyPlane(image.planes[0], crop.left, crop.top, width, height, 0, width, 1, destination = focusLuma)
            enhancedFocus(width, height, rotated, scale, bufferToRotated)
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
        val source = PriceSource(if (enhanced == null) bytes else focusLuma, width, height, viewToCrop)
        lastRead = now
        if (region == null) lastFullScan = now
        reading = true
        task.addOnCompleteListener(executor) { result ->
            try {
                recoverOcr(TAG) {
                    if (!pipeline.isLive(generation) || sensorToView != this.sensorToView ||
                        revision != pipeline.tagAimRevision()) return@recoverOcr
                    val blocks = OcrMapper.map(if (result.isSuccessful) result.result else null, transform, pipeline.readsMoroccanTags())
                    val detection = pipeline.detect(blocks, generation) ?: return@recoverOcr
                    val found = detection.prices.any { it.confident }
                    if (pipeline.readsMoroccanTags()) focusRetry.observed(found)
                    if (found) missedReads = 0 else {
                        missedReads++
                        if (region != null) lastFullScan = -1_000L
                    }
                    publish(detection, timestamp, trackedBoxes, revision)
                    if (reserveVerificationSample(now)) {
                        verify(detection, sensorToView, source, now, revision)
                    }
                }
            } finally {
                enhanced?.recycle()
                reading = false
            }
        }
        return true
    }

    private fun reserveVerificationSample(now: Long): Boolean {
        if (now - lastVerificationSample < VERIFY_INTERVAL_MS || verifier?.available() != true) return false
        lastVerificationSample = now
        return true
    }

    private fun verify(detection: PricePipeline.Detection, transform: Matrix, source: PriceSource, atMs: Long, revision: Long) {
        val secondary = verifier ?: return
        for (candidate in detection.prices) {
            if (!candidate.confident || candidate.isOld) continue
            val split = candidate.splitPrice
            val wholeCrop = split?.whole ?: PriceCrop(candidate.box, candidate.height)
            val input = uprightPrice(wholeCrop, candidate.angle, source, tight = split != null) ?: continue
            val cents = if (split == null) null else uprightPrice(split.cents, candidate.angle, source, tight = true) ?: continue
            secondary.submit(input, cents) { text ->
                executor.execute {
                    if (!pipeline.isLive(generation) || transform != sensorToView || detection.parser !== verificationParser ||
                        revision != pipeline.tagAimRevision()) {
                        return@execute
                    }
                    text?.let(detection.parser::readCroppedAmount)?.let { consensus.record(candidate, it, atMs) }
                }
            }
            return
        }
    }

    private fun publish(detection: PricePipeline.Detection, timestamp: Long, trackedBoxes: Map<Long, Box>, revision: Long) {
        if (verificationParser !== detection.parser || verificationTransform != sensorToView) {
            consensus.reset()
            verificationParser = detection.parser
            verificationTransform = sensorToView
        }
        val now = SystemClock.uptimeMillis()
        val prices = if (verifier == null) detection.prices else detection.prices.map { consensus.apply(it, now) }
        pipeline.onPrices(detection.copy(prices = prices), now, generation, trackedBoxes, revision) { labels, fresh ->
            motion.sync(labels, fresh, timestamp)
        }
    }

    private fun scanRegion(image: ImageProxy, viewToImage: Matrix, now: Long): Rect? {
        if (now - lastFullScan >= profile.fullScanIntervalMs) return null
        val area = pipeline.singlePriceRegion() ?: return null
        return boundedRegion(image, viewToImage, area)?.takeIf { it.width() * it.height() <= image.width * image.height * 0.65f }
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

    private fun enhancedFocus(width: Int, height: Int, rotated: RectF, scale: Float, transform: Matrix): Bitmap {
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
            val gray = if (range in 34..232) ((value - first) * 255 / range).coerceIn(0, 255) else value
            0xff000000.toInt() or (gray * 0x010101)
        }
        if (focusPixels.size != focusLuma.size) focusPixels = IntArray(focusLuma.size)
        for (i in focusPixels.indices) focusPixels[i] = levels[focusLuma[i].toInt() and 255]
        val gray = Bitmap.createBitmap(focusPixels, width, height, Bitmap.Config.ARGB_8888)
        try {
            val result = Bitmap.createBitmap(ceil(rotated.width() * scale).toInt(),
                ceil(rotated.height() * scale).toInt(), Bitmap.Config.ARGB_8888)
            Canvas(result).apply {
                drawColor(levels[128])
                drawBitmap(gray, transform, Paint(Paint.FILTER_BITMAP_FLAG))
            }
            return result
        } finally {
            gray.recycle()
        }
    }

    private fun uprightPrice(crop: PriceCrop, angle: Float, source: PriceSource, tight: Boolean): PriceInput? {
        val (luma, width, height, viewToCrop) = source
        val minWidth = if (tight) crop.height * 0.28f else crop.height
        val originalWidth = orientedWidth(crop.box.width, crop.height, angle, minWidth) ?: return null
        val horizontal = originalWidth + crop.height * if (tight) 0.12f else 0.28f
        val vertical = crop.height * if (tight) 1.14f else 1.28f
        if (horizontal <= 0f || vertical <= 0f) return null
        val radians = Math.toRadians(angle.toDouble())
        val cos = cos(radians).toFloat()
        val sin = sin(radians).toFloat()
        val centerX = crop.box.centerX
        val centerY = crop.box.centerY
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
            fun sample(index: Int) = luma[index].toInt() and 255
            val top = sample(start) * (1f - w) + sample(start + 1) * w
            val bottom = sample(start + width) * (1f - w) + sample(start + width + 1) * w
            val value = (top * (1f - h) + bottom * h) / 127.5f - 1f
            val dest = y * modelWidth + x
            pixels[dest] = value
            pixels[dest + plane] = value
            pixels[dest + 2 * plane] = value
        }
        return PriceInput(pixels, modelWidth)
    }

    private fun viewToBuffer(image: ImageProxy, sensorToView: Matrix): Matrix? {
        val transform = Matrix()
        if (!sensorToView.invert(transform)) return null
        transform.postConcat(image.imageInfo.sensorToBufferTransformMatrix)
        return transform
    }

    /** Keep only luminance for the secondary reader after CameraX releases the native image. */
    private fun copyNativeLuma(image: ImageProxy, sensorToView: Matrix): PriceSource? {
        val transform = viewToBuffer(image, sensorToView) ?: return null
        val width = image.width
        val height = image.height
        if (nativeLuma.size != width * height) nativeLuma = ByteArray(width * height)
        copyPlane(image.planes[0], 0, 0, width, height, 0, width, 1, destination = nativeLuma)
        return PriceSource(nativeLuma, width, height, transform)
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
        const val VERIFY_INTERVAL_MS = 250L
        const val NATIVE_PROBE_INTERVAL_MS = 1_200L
        const val NATIVE_TRACKING_INTERVAL_MS = 95L
        const val NATIVE_TRACKING_GAP_MS = 34L
    }
}
