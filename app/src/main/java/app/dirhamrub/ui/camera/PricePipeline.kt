package app.dirhamrub.ui.camera

import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import androidx.core.graphics.ColorUtils
import app.dirhamrub.domain.MC
import app.dirhamrub.domain.Numbers
import app.dirhamrub.domain.price.Box
import app.dirhamrub.domain.price.LIVE_CONFIRMED_PRICE_HOLD_MS
import app.dirhamrub.domain.price.OcrBlock
import app.dirhamrub.domain.price.PriceCandidate
import app.dirhamrub.domain.price.PriceCurrency
import app.dirhamrub.domain.price.PriceFocusPass
import app.dirhamrub.domain.price.PriceParser
import app.dirhamrub.domain.price.PriceScanSchedule
import app.dirhamrub.domain.price.PriceTracker
import app.dirhamrub.domain.price.TrackedPrice
import app.dirhamrub.domain.price.orientedWidth
import app.dirhamrub.domain.price.livePriceBlocks
import app.dirhamrub.domain.price.priceFocusWindow
import app.dirhamrub.domain.price.photoPrices
import app.dirhamrub.domain.wallet.Currency
import com.google.mlkit.vision.text.Text
import java.math.BigDecimal
import kotlin.math.hypot
import kotlin.math.atan2
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Конвейер камеры: OCR → [PriceParser] → [PriceTracker] → раскладка меток.
 * [onText] вызывается на фоновом executor-е анализатора; [frames] читает Canvas.
 */
class PricePipeline(private val metrics: LabelMetrics) {
    private var parser = PriceParser(PriceCurrency.AED)
    private val tracker = PriceTracker(confirmedHoldMs = LIVE_CONFIRMED_PRICE_HOLD_MS)
    private val mainPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = metrics.mainTextPx
        typeface = metrics.mainTypeface
    }
    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = metrics.subTextPx
        typeface = metrics.subTypeface
    }
    private val mainMetrics = mainPaint.fontMetrics
    private val subMetrics = subPaint.fontMetrics

    @Volatile private var spend: Currency = Currency.AED
    @Volatile private var home: Currency = Currency.RUB
    @Volatile private var homePerUnit: BigDecimal? = null
    @Volatile private var officialPerUnit: BigDecimal? = null
    @Volatile private var viewWidth = 0f
    @Volatile private var viewHeight = 0f
    @Volatile private var topInset = 0f
    @Volatile private var bottomInset = 0f
    private data class TagAim(val x: Float, val y: Float, val atMs: Long)
    @Volatile private var tagAim: TagAim? = null
    @Volatile var paused: Boolean = false
        private set

    /** Вписывать суммы в ценники (иначе — плашки над ценами). */
    @Volatile var embedded: Boolean = true
        private set
    private val embedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = metrics.mainTypeface }
    /** Цвета ценников по меткам — их берёт из кадров [TagColorAnalyzer], сглаженно. */
    private val colors = HashMap<Long, TagColors>()
    private data class LabelContent(
        val value: BigDecimal, val currency: Currency, val home: Currency,
        val rate: BigDecimal?, val official: BigDecimal?,
        val amount: String, val homeAmount: BigDecimal?, val officialAmount: BigDecimal?,
    )
    private val contents = HashMap<Long, LabelContent>()

    private var lastTracked: List<TrackedPrice> = emptyList()
    private var photoGeneration = 0L
    private val snapshotCurrencies = HashMap<Long, Currency?>()
    private var focusId = NO_FOCUS
    private var lastNowMs = 0L
    /** Когда метка впервые показана — для плавного появления. */
    private val shownAt = HashMap<Long, Long>()
    private var version = 0L

    private val _frames = MutableStateFlow(LabelFrame.EMPTY)
    val frames: StateFlow<LabelFrame> = _frames.asStateFlow()

    /**
     * Валюты и курсы для подписей: [homePerUnit] — по выбранной карте (или ЦБ, если карт нет),
     * [officialPerUnit] — курс ЦБ для второй строки (null — не показывать).
     */
    fun setRates(spend: Currency, home: Currency, homePerUnit: BigDecimal?, officialPerUnit: BigDecimal?) {
        synchronized(this) {
            if (spend != this.spend) {
                // Другая валюта трат — другой разбор ценников; старые метки сбрасываем.
                parser = PriceParser(PriceCurrency.of(spend.code))
                tracker.clear()
                shownAt.clear()
                lastTracked = emptyList()
            }
            this.spend = spend
            this.home = home
            this.homePerUnit = homePerUnit
            this.officialPerUnit = officialPerUnit
            publish()
        }
    }

    fun setEmbedded(value: Boolean) {
        synchronized(this) {
            embedded = value
            publish()
        }
    }

    /** Цены, у которых нужны цвета ценника (фоновый поток анализатора). */
    fun sampleTargets(generation: Long): List<SampleTarget> = synchronized(this) {
        if (!embedded || paused || homePerUnit == null || generation != photoGeneration) return emptyList()
        val poses = _frames.value.poses
        lastTracked.filter { it.confident }.mapNotNull { t ->
            if (poses.containsKey(t.id) && poses[t.id] == null) return@mapNotNull null
            val e = t.extent
            val target = if (t.angle == 0f) {
                SampleTarget(t.id, e.centerX, e.centerY, e.width, e.height, 0f)
            } else {
                val w = orientedWidth(e.width, t.height, t.angle) ?: return@mapNotNull null
                SampleTarget(t.id, e.centerX, e.centerY, w, t.height, t.angle)
            }
            val pose = poses[t.id]
            if (pose == null) target else target.transformed(pose)
        }
    }

    private fun SampleTarget.transformed(pose: Matrix): SampleTarget {
        val radians = Math.toRadians(angle.toDouble())
        val cos = kotlin.math.cos(radians).toFloat()
        val sin = kotlin.math.sin(radians).toFloat()
        val axis = floatArrayOf(cx, cy, cx + cos * width / 2f, cy + sin * width / 2f,
            cx - sin * height / 2f, cy + cos * height / 2f)
        pose.mapPoints(axis)
        val dx = axis[2] - axis[0]
        val dy = axis[3] - axis[1]
        return SampleTarget(id, axis[0], axis[1], 2f * hypot(dx, dy),
            2f * hypot(axis[4] - axis[0], axis[5] - axis[1]), Math.toDegrees(atan2(dy, dx).toDouble()).toFloat())
    }

    /** Новые цвета ценника для метки [id]: смешиваются с прежними, чтобы подложка не мигала. */
    fun setColors(generation: Long, id: Long, paperStart: Int, paperEnd: Int, ink: Int) {
        synchronized(this) {
            if (paused || generation != photoGeneration) return
            val old = colors[id]
            colors[id] = if (old == null) {
                TagColors(paperStart, paperEnd, ink)
            } else {
                TagColors(blend(old.paperStart, paperStart), blend(old.paperEnd, paperEnd), blend(old.ink, ink))
            }
        }
    }

    fun setViewport(width: Float, height: Float, top: Float, bottom: Float) {
        viewWidth = width
        viewHeight = height
        topInset = top
        bottomInset = bottom
        relayout()
    }

    fun setPaused(value: Boolean): Long =
        synchronized(this) {
            photoGeneration++
            paused = value
            tagAim = null
            tracker.clear()
            shownAt.clear()
            colors.clear()
            contents.clear()
            snapshotCurrencies.clear()
            lastTracked = emptyList()
            focusId = NO_FOCUS
            _frames.value = LabelFrame.EMPTY
            photoGeneration
        }

    fun onPhoto(text: Text, width: Int, height: Int, at: Long, generation: Long) {
        val results = photoPrices(OcrMapper.map(text, currency = spend), spend, Box(0f, 0f, width.toFloat(), height.toFloat()))
        synchronized(this) {
            if (!paused || photoGeneration != generation) return
            lastNowMs = at
            snapshotCurrencies.clear()
            lastTracked = results.mapIndexed { i, match ->
                val price = match.candidate
                val id = -1L - i
                snapshotCurrencies[id] = match.currency.takeUnless { match.needsCurrencyChoice }
                TrackedPrice(id, price.value, price.box, price.score, price.hasCurrency, price.isOld, 1f,
                    !match.needsReview, price.extent, price.angle, price.height)
            }
            publish()
        }
    }

    fun isLive(generation: Long): Boolean = synchronized(this) { !paused && generation == photoGeneration }

    internal fun tracksMotion(): Boolean = homePerUnit != null

    internal fun spendCurrency(): Currency = spend

    internal fun visibleRegion(): Box? {
        val bottom = viewHeight - bottomInset
        return if (viewWidth > 0f && bottom > topInset) Box(0f, topInset, viewWidth, bottom) else null
    }

    private fun activeTagAim(): TagAim? = tagAim?.takeIf { SystemClock.uptimeMillis() - it.atMs <= 2_500L }

    fun priceFocusRegion(): Box? {
        val aim = activeTagAim()
        return priceFocusWindow(viewWidth, viewHeight, topInset, bottomInset, aim?.x, aim?.y)
    }

    fun tagAimRevision(): Long = tagAim?.atMs ?: 0L

    fun aimAtTag(x: Float, y: Float) = synchronized(this) {
        if (paused || x !in 0f..viewWidth || y !in topInset..(viewHeight - bottomInset)) return@synchronized
        tagAim = TagAim(x, y, SystemClock.uptimeMillis())
        focusId = NO_FOCUS
        publish()
    }

    internal data class Verification(val id: Long, val area: RectF, val pass: PriceFocusPass)

    internal fun verification(schedule: PriceScanSchedule, nowMs: Long, fresh: (Long) -> Boolean): Verification? = synchronized(this) {
        val frame = _frames.value
        val ids = frame.labels.filter { !it.isOld && !it.unsure && frame.isVisible(it) && fresh(it.id) }.map { it.id }
        val id = schedule.verification(nowMs, ids, { tracker.missedSurvey(it, nowMs) }, tracker::needsVerification)
            ?: return@synchronized null
        val label = frame.labels.first { it.id == id }
        val area = RectF(label.frame)
        val pose = frame.poses[id]
        pose?.mapRect(area)
        val angle = if (pose == null) label.angle else {
            val radians = Math.toRadians(label.angle.toDouble())
            val axis = floatArrayOf(kotlin.math.cos(radians).toFloat(), kotlin.math.sin(radians).toFloat())
            pose.mapVectors(axis)
            Math.toDegrees(atan2(axis[1], axis[0]).toDouble()).toFloat()
        }
        val margin = area.height() * 0.85f
        area.inset(-maxOf(margin, area.width() * 0.25f), -margin)
        val invert = colors[id]?.let {
            ColorUtils.calculateLuminance(mix(it.paperStart, it.paperEnd)) < ColorUtils.calculateLuminance(it.ink)
        } == true
        Verification(id, area, PriceFocusPass(-angle, invert))
    }

    fun trackedBoxes(): Map<Long, Box> = buildMap {
        val frame = _frames.value
        for (label in frame.labels) {
            val pose = frame.poses[label.id] ?: continue
            val box = RectF(label.box).also { pose.mapRect(it) }
            put(label.id, Box(box.left, box.top, box.right, box.bottom))
        }
    }

    internal fun setMotion(generation: Long, update: PriceMotionTracker.Update) {
        synchronized(this) {
            if (paused || generation != photoGeneration || !tracksMotion()) return
            val poses = update.poses
            val now = SystemClock.uptimeMillis()
            val expired = tracker.expireVisible(now)
            val confirmed = tracker.confirmPrints(update.matchingPrints, now)
            // Null means the optical tracker has exhausted its grace period. A later
            // reading in the same part of the screen may belong to a different shelf.
            val lost = if (poses.containsValue(null)) poses.filterValues { it == null }.keys else emptySet()
            if (lost.isNotEmpty()) tracker.forget(lost)
            if (expired.isNotEmpty() || lastTracked.any { it.id in lost || it.alpha < 1f && it.id in confirmed }) {
                lastTracked = lastTracked.mapNotNull {
                    when {
                        it.id in expired || it.id in lost -> null
                        it.id in confirmed -> it.copy(alpha = 1f)
                        else -> it
                    }
                }
                publish()
            }
            val frame = _frames.value
            if (frame.labels.isEmpty()) return
            val updated = frameInViewport(frame, poses)
            if (frame != updated) _frames.value = updated
        }
    }

    internal data class Detection(val parser: PriceParser, val prices: List<PriceCandidate>)

    internal fun detect(blocks: List<OcrBlock>, generation: Long): Detection? {
        val (activeParser, spend) = synchronized(this) {
            if (paused || generation != photoGeneration) return null
            parser to spend
        }
        // Границы экрана: цены у левого и правого края могли обрезаться — их не показываем.
        val width = viewWidth
        val height = viewHeight
        val bounds = if (width > 0f && height > 0f) Box(0f, 0f, width, height) else null
        val prices = activeParser.parse(livePriceBlocks(blocks, spend), bounds)
        val viewport = visibleRegion()
        return Detection(activeParser, prices.filter {
            (spend != Currency.MAD || it.confident) && viewport?.contains(it.box.centerX, it.box.centerY) != false
        })
    }

    internal fun onPrices(
        result: Detection, nowMs: Long, generation: Long, trackedBoxes: Map<Long, Box>, aimRevision: Long,
        verificationId: Long? = null,
        motion: (List<PriceLabel>, Set<Long>) -> Map<Long, Matrix?>,
    ): List<PriceTracker.Pending>? {
        synchronized(this) {
            if (paused || generation != photoGeneration || result.parser !== parser || aimRevision != tagAimRevision()) return null
            lastTracked = tracker.update(result.prices, nowMs, alignToPrint = tracksMotion(),
                trackedBoxes = trackedBoxes, verificationId = verificationId)
            lastNowMs = nowMs
            publish(motion)
            return if (verificationId == null && tracksMotion()) tracker.pending() else null
        }
    }

    private fun relayout() {
        synchronized(this) { publish() }
    }

    private fun publish(motion: ((List<PriceLabel>, Set<Long>) -> Map<Long, Matrix?>)? = null) {
        if (lastTracked.isEmpty()) {
            shownAt.clear()
            colors.clear()
            contents.clear()
            focusId = NO_FOCUS
            _frames.value = LabelFrame.EMPTY
            return
        }
        val home = home
        val spend = spend
        val rate = homePerUnit
        val official = officialPerUnit
        val m = metrics
        val alive = lastTracked.mapTo(HashSet()) { it.id }
        shownAt.keys.retainAll(alive)
        colors.keys.retainAll(alive)
        contents.keys.retainAll(alive)

        // Фокус — уверенная цена ближе всех к точке наведения.
        // Прежний фокус держим, пока он не заметно дальше нового: метка не прыгает от дрожания рук.
        val aim = activeTagAim()
        val cx = aim?.x ?: viewWidth / 2f
        val cy = aim?.y ?: (topInset + viewHeight - bottomInset) / 2f
        // Close-ups only update one price. The other boxes still belong to earlier OCR frames.
        val predicted = if (paused || lastTracked.all { it.observed }) emptyMap() else trackedBoxes()
        fun distance(t: TrackedPrice): Float {
            val box = if (t.observed) t.box else predicted[t.id] ?: t.box
            return hypot(box.centerX - cx, box.centerY - cy)
        }
        val current = lastTracked.filter { !it.isOld }
        val focusable = current.filter { it.confident }.ifEmpty { current }
        val nearest = focusable.minByOrNull(::distance)
        val previous = focusable.firstOrNull { it.id == focusId }
        val focus = if (previous != null && nearest != null && distance(previous) <= FOCUS_STICKY * distance(nearest)) previous else nearest
        focusId = focus?.id ?: NO_FOCUS

        // Препятствия: рамки всех найденных цен (плашка не закрывает чужую цену) и уже поставленные плашки.
        val boxes = lastTracked.associate { it.id to RectF(it.box.left, it.box.top, it.box.right, it.box.bottom) }
        val limit = if (embedded && !paused) MAX_EMBEDDED else MAX_LABELS
        val placed = ArrayList<RectF>(limit)
        val labels = ArrayList<PriceLabel>(limit)

        // Фокус первым, потом уверенные цены по скорингу, потом догадки и старые цены.
        val order = lastTracked.sortedWith(
            compareByDescending<TrackedPrice> { it.id == focusId }
                .thenBy { it.isOld }
                .thenBy { !it.confident }
                .thenByDescending { it.score },
        )
        for (t in order) {
            if (labels.size >= limit) break
            val focused = t.id == focusId
            val needsCurrency = snapshotCurrencies.containsKey(t.id) && snapshotCurrencies[t.id] == null
            val printed = snapshotCurrencies[t.id] ?: spend
            val canQuote = printed == spend && (!paused || t.confident)
            val rowRate = rate.takeIf { canQuote }
            val rowOfficial = official.takeIf { canQuote }
            val cached = contents[t.id]
            val content = if (cached != null && cached.value == t.value && cached.currency == printed &&
                cached.home == home && cached.rate == rowRate && cached.official == rowOfficial) cached else {
                val homeAmount = rowRate?.let { t.value.multiply(it, MC) }
                val amount = homeAmount?.let { "${Numbers.cheat(it)} ${home.mark}" }
                    ?: Numbers.groupInput(Numbers.exactInput(t.value)) +
                        if (needsCurrency) "" else " ${printed.mark}"
                LabelContent(t.value, printed, home, rowRate, rowOfficial, amount, homeAmount,
                    rowOfficial?.let { t.value.multiply(it, MC) }).also { contents[t.id] = it }
            }
            val homeAmount = content.homeAmount
            val amount = content.amount
            val text = when {
                t.isOld -> "было $amount"
                !t.confident -> "$amount?"
                focused -> "≈ $amount"
                else -> amount
            }
            // Оверлей рисует появление плашки или акцентов вписанной суммы от [first].
            val first = shownAt.getOrPut(t.id) { lastNowMs }
            val alpha = t.alpha
            // Вписываем только уверенные цены с пересчётом: догадку, выглядящую как настоящая цена, не рисуем.
            if (!paused && embedded && t.confident && homeAmount != null) {
                val label = embeddedLabel(t, focused, alpha, first, amount, homeAmount, content.officialAmount)
                if (label != null) {
                    labels += label
                    continue
                }
                // Почти вертикальный ценник — плашкой.
            }
            val paint = if (focused) mainPaint else subPaint
            val fm = if (focused) mainMetrics else subMetrics
            val padX = if (focused) m.padX else m.padX * 0.7f
            val padY = if (focused) m.padY else m.padY * 0.6f
            val textW = paint.measureText(text)
            val pillW = textW + 2 * padX
            val pillH = fm.descent - fm.ascent + 2 * padY
            val tail = if (focused) m.tail else 0f

            val box = boxes.getValue(t.id)
            var left = box.centerX() - pillW / 2f
            if (viewWidth > 0f) left = left.coerceIn(m.margin, maxOf(m.margin, viewWidth - m.margin - pillW))
            val aboveTop = box.top - m.gap - tail - pillH
            val above = RectF(left, aboveTop, left + pillW, aboveTop + pillH)
            val belowTop = box.bottom + m.gap + tail
            val below = RectF(left, belowTop, left + pillW, belowTop + pillH)

            fun outside(r: RectF): Boolean = r.top < topInset + m.margin || (viewHeight > 0f && r.bottom > viewHeight - bottomInset)
            fun blocked(r: RectF): Boolean =
                outside(r) || placed.any { RectF.intersects(r, it) } ||
                    boxes.any { (id, b) -> id != t.id && RectF.intersects(r, b) }

            // Плашка — только над ценой или прямо под ней. Нет места — без плашки: лучше меньше меток,
            // чем метки, уехавшие от своих цен. Фокус показываем всегда.
            val pill = when {
                !blocked(above) -> above
                !blocked(below) -> below
                focused -> if (!outside(above)) above else below
                else -> null
            } ?: continue
            placed += pill
            val pointsDown = pill.bottom <= box.top

            labels += PriceLabel(
                id = t.id, value = t.value, isOld = t.isOld, unsure = !t.confident, focused = focused,
                alpha = alpha,
                box = box, pill = pill,
                frame = RectF(t.extent.left, t.extent.top, t.extent.right, t.extent.bottom).apply { union(box) },
                bubble = bubblePath(pill, box, pointsDown, if (focused) m.radius else m.radius * 0.8f, tail),
                text = text,
                textX = pill.centerX() - textW / 2f,
                textY = pill.top + padY - fm.ascent,
                shownAt = first,
                homeAmount = homeAmount,
                officialAmount = content.officialAmount,
                sourceCurrency = snapshotCurrencies[t.id],
                needsCurrencyChoice = needsCurrency,
            )
        }
        val poses = when {
            paused || labels.none { !it.unsure && it.homeAmount != null } -> emptyMap()
            motion == null -> _frames.value.poses
            else -> motion(labels, lastTracked.filter { it.observed }.mapTo(HashSet()) { it.id })
        }
        _frames.value = if (labels.isEmpty()) LabelFrame.EMPTY else frameInViewport(LabelFrame(labels, ++version), poses)
    }

    private fun frameInViewport(frame: LabelFrame, poses: Map<Long, Matrix?>): LabelFrame {
        val focus = if (!paused) visibleRegion() else null
        if (poses.isEmpty() && focus == null || viewWidth <= 0f || viewHeight <= 0f) return frame.copy(poses = poses)
        val visible = poses.toMutableMap()
        val outside = if (focus != null) HashSet<Long>() else null
        val area = RectF()
        val center = FloatArray(2)
        for (label in frame.labels) {
            val pose = poses[label.id]
            if (pose == null && focus == null) continue
            area.set(label.box)
            pose?.mapRect(area)
            if (pose != null) {
                if (!area.intersects(0f, 0f, viewWidth, viewHeight)) {
                    visible[label.id] = null
                } else if (!label.embedded) {
                    center[0] = label.box.centerX()
                    center[1] = label.box.centerY()
                    pose.mapPoints(center)
                    // Above-price bubbles follow the print while their own text stays horizontal.
                    visible[label.id] = Matrix().apply {
                        setTranslate(center[0] - label.box.centerX(), center[1] - label.box.centerY())
                    }
                }
            }
            if (focus != null && !focus.contains(area.centerX(), area.centerY())) outside?.add(label.id)
        }
        return frame.copy(poses = visible, outsideFocus = outside.orEmpty())
    }

    /**
     * Сумма, вписанная в ценник: подложка цвета бумаги закрывает цену вместе с валютой, сумма — цветом цифр,
     * по центру исходной строки. Длинный итог уменьшается в пределах исходной области печати.
     */
    private fun embeddedLabel(
        t: TrackedPrice,
        focused: Boolean,
        alpha: Float,
        shownAt: Long,
        text: String,
        homeAmount: BigDecimal,
        official: BigDecimal?,
    ): PriceLabel? {
        // Наклонный ценник: рамки OCR — вдоль осей экрана и выше самих цифр. Берём высоту цифр
        // «как на ценнике» (по углам слов) и ширину строки из её рамки и наклона, всё рисуем ровно
        // в системе строки, а холст поворачиваем при отрисовке. Почти вертикальную строку не вписываем.
        val px = t.extent.centerX
        val py = t.extent.centerY
        val angle = t.angle
        val h: Float
        val ext: Box
        if (angle == 0f) {
            h = t.box.height
            ext = t.extent
        } else {
            h = t.height
            val w = orientedWidth(t.extent.width, h, angle) ?: return null
            ext = Box(px - w / 2f, py - h / 2f, px + w / 2f, py + h / 2f)
        }
        val c = readableColors(colors[t.id])
        if (ext.width <= 0f || h <= 0f) return null
        embedPaint.textSize = h * DIGIT_SHARE / DIGIT_TO_SIZE
        val measured = embedPaint.measureText(text)
        if (measured > ext.width) embedPaint.textSize *= ext.width / measured
        val digitHeight = embedPaint.textSize * DIGIT_TO_SIZE
        val textW = embedPaint.measureText(text)
        val pad = minOf(h * 0.09f, ext.width * 0.06f)
        val patch = RectF(ext.left - pad, ext.top - pad, ext.right + pad, ext.bottom + pad)
        val feather = RectF(patch).apply { inset(-pad * 0.65f, -pad * 0.65f) }
        val textX = px - textW / 2f
        val paperStart = c.paperStart
        val paperEnd = c.paperEnd
        // Заметно разная бумага у краёв — подложка переходом (создаётся здесь, не в draw).
        val shader = if (colorDistance(paperStart, paperEnd) > GRADIENT_MIN_DISTANCE) {
            LinearGradient(patch.left, 0f, patch.right, 0f, paperStart, paperEnd, Shader.TileMode.CLAMP)
        } else {
            null
        }
        val baseline = py + digitHeight / 2f
        val thick = maxOf(1f, digitHeight * 0.07f)
        // Старая цена — зачёркнута по середине цифр, новая — подчёркнута.
        val markY = if (t.isOld) py - thick / 2f else baseline + digitHeight * 0.13f
        return PriceLabel(
            id = t.id, value = t.value, isOld = t.isOld, unsure = false, focused = focused,
            alpha = alpha,
            box = RectF(t.box.left, t.box.top, t.box.right, t.box.bottom),
            frame = RectF(t.extent.left, t.extent.top, t.extent.right, t.extent.bottom),
            pill = patch,
            bubble = EMPTY_PATH,
            text = text,
            textX = textX,
            textY = baseline,
            embedded = true,
            paper = mix(paperStart, paperEnd),
            paperShader = shader,
            ink = c.ink,
            textSize = embedPaint.textSize,
            feather = feather,
            radius = h * 0.18f,
            mark = RectF(textX, markY, textX + textW, markY + thick),
            angle = angle,
            pivotX = px,
            pivotY = py,
            shownAt = shownAt,
            homeAmount = homeAmount,
            officialAmount = official,
        )
    }

    private fun readableColors(sample: TagColors?): TagColors {
        if (sample == null) return TagColors(DEFAULT_PAPER, DEFAULT_PAPER, DEFAULT_INK)
        val middle = mix(sample.paperStart, sample.paperEnd)
        fun contrast(ink: Int) = minOf(
            ColorUtils.calculateContrast(ink, sample.paperStart),
            ColorUtils.calculateContrast(ink, sample.paperEnd),
            ColorUtils.calculateContrast(ink, middle),
        )
        if (contrast(sample.ink) >= MIN_PRICE_CONTRAST) return sample
        val dark = contrast(android.graphics.Color.BLACK)
        val light = contrast(android.graphics.Color.WHITE)
        if (maxOf(dark, light) >= MIN_PRICE_CONTRAST) {
            return TagColors(sample.paperStart, sample.paperEnd,
                if (dark >= light) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
        }
        val ink = if (ColorUtils.calculateContrast(android.graphics.Color.BLACK, middle) >= MIN_PRICE_CONTRAST) {
            android.graphics.Color.BLACK
        } else android.graphics.Color.WHITE
        return TagColors(middle, middle, ink)
    }

    /** Смешивание цветов: новое значение с весом [COLOR_SMOOTHING]. */
    private fun blend(old: Int, new: Int): Int {
        fun ch(shift: Int): Int {
            val o = (old shr shift) and 0xFF
            val n = (new shr shift) and 0xFF
            return (o + (n - o) * COLOR_SMOOTHING).toInt().coerceIn(0, 255) shl shift
        }
        return (0xFF shl 24) or ch(16) or ch(8) or ch(0)
    }

    /** Среднее двух цветов (ARGB, непрозрачный). */
    private fun mix(a: Int, b: Int): Int {
        fun ch(shift: Int): Int = ((((a shr shift) and 0xFF) + ((b shr shift) and 0xFF)) / 2) shl shift
        return (0xFF shl 24) or ch(16) or ch(8) or ch(0)
    }

    /** Наибольшая разница по каналам двух цветов (0–255). */
    private fun colorDistance(a: Int, b: Int): Int = maxOf(
        kotlin.math.abs(((a shr 16) and 0xFF) - ((b shr 16) and 0xFF)),
        kotlin.math.abs(((a shr 8) and 0xFF) - ((b shr 8) and 0xFF)),
        kotlin.math.abs((a and 0xFF) - (b and 0xFF)),
    )

    /** Скруглённая плашка; у фокуса — с треугольным хвостиком к цене, если плашка рядом с ней. */
    private fun bubblePath(pill: RectF, box: RectF, pointsDown: Boolean, radius: Float, tail: Float): Path {
        val path = Path()
        path.addRoundRect(pill, radius, radius, Path.Direction.CW)
        if (tail <= 0f) return path
        val tailX = box.centerX().coerceIn(pill.left + radius + tail, pill.right - radius - tail)
        if (pointsDown && box.top - pill.bottom <= metrics.gap + tail * 1.5f) {
            path.moveTo(tailX - tail, pill.bottom - 1f)
            path.lineTo(tailX + tail, pill.bottom - 1f)
            path.lineTo(tailX, pill.bottom + tail)
            path.close()
        } else if (!pointsDown && pill.top - box.bottom <= metrics.gap + tail * 1.5f) {
            path.moveTo(tailX - tail, pill.top + 1f)
            path.lineTo(tailX + tail, pill.top + 1f)
            path.lineTo(tailX, pill.top - tail)
            path.close()
        }
        return path
    }

    private companion object {
        /** Меток на экране — не больше: фокус и несколько соседей. */
        const val MAX_LABELS = 4
        const val MAX_EMBEDDED = 6
        /** Прежний фокус держится, пока он не дальше нового от центра больше чем в 1,4 раза. */
        const val FOCUS_STICKY = 1.4f
        const val NO_FOCUS = -1L
        /** Высота цифр — доля высоты рамки OCR; высота цифр Inter Tight — доля размера шрифта. */
        const val DIGIT_SHARE = 0.78f
        const val DIGIT_TO_SIZE = 0.727f
        const val COLOR_SMOOTHING = 0.35f
        /** Бумага у краёв различается меньше — подложка ровного цвета. */
        const val GRADIENT_MIN_DISTANCE = 12
        /** Пока цвета ценника не взяты из кадра: светлая бумага и почти чёрные цифры. */
        const val DEFAULT_PAPER = 0xFFF4F2EE.toInt()
        const val DEFAULT_INK = 0xFF1E1E22.toInt()
        const val MIN_PRICE_CONTRAST = 4.5
        val EMPTY_PATH = Path()
    }
}
