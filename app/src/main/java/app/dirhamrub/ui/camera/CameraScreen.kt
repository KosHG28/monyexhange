package app.dirhamrub.ui.camera

import android.graphics.Bitmap
import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.accessibility.AccessibilityManager
import androidx.camera.core.FocusMeteringAction
import com.google.mlkit.vision.common.InputImage
import app.dirhamrub.ui.cards.awaitOwnedTask
import app.dirhamrub.domain.wallet.Currency
import app.dirhamrub.domain.price.PriceOcrProfile
import app.dirhamrub.domain.price.priceOcrProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ZoomState
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.view.CameraController
import androidx.camera.view.LifecycleCameraController
import androidx.camera.view.PreviewView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.res.ResourcesCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.Observer
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.dirhamrub.ui.theme.Haptic
import app.dirhamrub.ui.theme.rememberHaptics
import app.dirhamrub.R
import app.dirhamrub.data.MlKitStartup
import app.dirhamrub.domain.Numbers
import app.dirhamrub.domain.wallet.Wallet
import app.dirhamrub.domain.wallet.WalletQuote
import app.dirhamrub.ui.theme.AppTheme
import app.dirhamrub.ui.theme.LocalReduceMotion
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.math.BigDecimal
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Общий executor принимает запоздалые callback ML Kit; простаивающий поток сам освобождается. */
private val analysisExecutor: Executor = newAnalysisExecutor()

private const val TAG = "DirhamCamera"

/** Камера или распознавание не запустились: сообщение с текстом ошибки и кнопка «Назад». */
@Composable
private fun CameraError(error: Throwable?, onBack: () -> Unit) {
    val colors = AppTheme.colors
    val type = AppTheme.type
    Box(
        Modifier
            .fillMaxSize()
            .background(colors.bg)
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(stringResource(R.string.camera_error), style = type.title, color = colors.ink)
            Spacer(Modifier.heightIn(min = 8.dp))
            Text(
                text = error?.let { "${it::class.java.simpleName}: ${it.message.orEmpty()}" }.orEmpty(),
                style = type.mono.copy(fontSize = 12.sp),
                color = colors.muted,
            )
            Spacer(Modifier.heightIn(min = 20.dp))
            Box(
                Modifier
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(colors.accent)
                    .clickable(role = Role.Button, onClick = onBack)
                    .padding(horizontal = 20.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(stringResource(R.string.camera_back), style = type.bodyStrong, color = colors.onAccent)
            }
        }
    }
}

/** Полупрозрачная подложка кнопок поверх видоискателя. */
internal val Scrim = Color(0xB3101820)

/** Через сколько удержания пальца метки скрываются (короткий тап не мигает). */
private const val HOLD_HINT_MS = 4000L
private const val MODE_TOAST_MS = 1600L

/** Цена «далеко»: высота цифр меньше этой доли кадра. */
private const val TINY_PRICE = 0.022f
/** Автоприближение: до скольки и через сколько миллисекунд мелких цен подряд. */
private const val AUTO_ZOOM = 2f
private const val AUTO_ZOOM_AFTER_MS = 1500L

private fun cameraOcrProfile(context: Context): PriceOcrProfile {
    val manager = context.getSystemService(ActivityManager::class.java)
    val memory = ActivityManager.MemoryInfo().also { manager?.getMemoryInfo(it) }
    val mediaClass = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.VERSION.MEDIA_PERFORMANCE_CLASS else 0
    return priceOcrProfile(manager?.isLowRamDevice == true, memory.totalMem, Runtime.getRuntime().availableProcessors(), mediaClass)
}

private fun cameraTextRecognizer(japanese: Boolean) =
    if (japanese) TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
    else TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

/** Высота затемнения под верхними кнопками (без системной панели). */
private val TOP_SCRIM = 96.dp

/** Кнопки зума: те, что поддерживает камера. */
internal val ZOOM_PRESETS = listOf(1f, 2f, 4f)

/**
 * AR-камера ценников: живое превью, поверх каждой найденной цены — сумма в итоговой валюте
 * по выбранной карте и по курсу ЦБ.
 * [onToCalculator] получает цены в валюте трат (одну или отмеченные) и возвращает в калькулятор.
 */
@Composable
fun CameraScreen(
    wallet: Wallet,
    quote: WalletQuote,
    embedded: Boolean,
    onEmbeddedChange: (Boolean) -> Unit,
    onSelectCard: (String) -> Unit,
    onToCalculator: (List<BigDecimal>, Currency) -> Unit,
    onBack: () -> Unit,
    /** Переключиться на режим «Обменник» (табло); null — переключателя нет. */
) {
    LightSystemBars()
    CameraPermissionGate(onBack = onBack) {
        CameraContent(wallet, quote, embedded, onEmbeddedChange, onSelectCard, onToCalculator, onBack)
    }
}

/** Над тёмным видоискателем значки системных панелей должны быть светлыми. */
@Composable
private fun LightSystemBars() {
    val context = LocalContext.current
    DisposableEffect(context) {
        val window = (context as? Activity)?.window
        val controller = window?.let { WindowCompat.getInsetsController(it, it.decorView) }
        val status = controller?.isAppearanceLightStatusBars
        val nav = controller?.isAppearanceLightNavigationBars
        controller?.isAppearanceLightStatusBars = false
        controller?.isAppearanceLightNavigationBars = false
        onDispose {
            if (status != null) controller?.isAppearanceLightStatusBars = status
            if (nav != null) controller?.isAppearanceLightNavigationBars = nav
        }
    }
}

@Composable
private fun CameraContent(
    wallet: Wallet,
    quote: WalletQuote,
    embedded: Boolean,
    onEmbeddedChange: (Boolean) -> Unit,
    onSelectCard: (String) -> Unit,
    onToCalculator: (List<BigDecimal>, Currency) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val density = LocalDensity.current

    val initialization by produceState<Result<Unit>?>(null, context.applicationContext) {
        value = withContext(Dispatchers.IO) { runCatching { MlKitStartup.initialize(context) } }
    }
    val ready = initialization
    if (ready == null) {
        Box(Modifier.fillMaxSize().background(Color.Black))
        return
    }
    ready.exceptionOrNull()?.let { error ->
        LaunchedEffect(error) { Log.e(TAG, "Распознавание текста не запустилось", error) }
        CameraError(error, onBack)
        return
    }

    val mainTypeface = remember { ResourcesCompat.getFont(context, R.font.inter_tight_semibold) }
    val metrics = remember(density) {
        with(density) {
            LabelMetrics(
                mainTextPx = 18.sp.toPx(),
                subTextPx = 14.sp.toPx(),
                padX = 12.dp.toPx(),
                padY = 7.dp.toPx(),
                gap = 4.dp.toPx(),
                margin = 8.dp.toPx(),
                radius = 12.dp.toPx(),
                tail = 6.dp.toPx(),
                mainTypeface = mainTypeface,
                subTypeface = mainTypeface,
            )
        }
    }
    val pipeline = remember(metrics) { recoverOcr(TAG) { PricePipeline(metrics) } }
    if (pipeline == null) {
        CameraError(null, onBack)
        return
    }
    DisposableEffect(pipeline) {
        onDispose { pipeline.setPaused(true) }
    }
    val selectedQuote = quote.of(wallet.pick(null)?.id)
    val homePerUnit = selectedQuote?.homePerUnit ?: quote.official
    // Сравнение с самой дешёвой из остальных карт — для карточки фокуса (как на главном экране).
    val comparison = quote.compare(wallet.pick(null)?.id)?.takeIf { Numbers.percent(it.percent) != "0" }
    LaunchedEffect(pipeline, embedded) { pipeline.setEmbedded(embedded) }
    LaunchedEffect(pipeline, wallet.spend, wallet.home, homePerUnit, quote.official) {
        pipeline.setRates(wallet.spend, wallet.home, homePerUnit, quote.official.takeIf { selectedQuote != null })
    }

    // У OCR свой темп. Координаты меток обновляются по свежим кадрам отдельно.
    val executor = analysisExecutor
    val profile = remember(context) { cameraOcrProfile(context) }
    val verifier = remember(context, profile) {
        if (profile == PriceOcrProfile.FLAGSHIP) FlagshipPriceRecognizer(context.applicationContext) else null
    }
    DisposableEffect(verifier) { onDispose { verifier?.close() } }
    val japanese = wallet.spend == Currency.JPY
    val recognizerResult = remember(lifecycleOwner, japanese) { runCatching { cameraTextRecognizer(japanese) } }
    val recognizer = recognizerResult.getOrNull()
    if (recognizer == null) {
        // Вместо вылета — понятное сообщение; текст ошибки виден и попадает в logcat.
        val error = recognizerResult.exceptionOrNull()
        LaunchedEffect(error) { Log.e(TAG, "Распознавание текста не запустилось", error) }
        CameraError(error, onBack)
        return
    }
    var bindError by remember { mutableStateOf<Throwable?>(null) }
    val camera = remember(context, profile) {
        LifecycleCameraController(context).apply {
            setEnabledUseCases(CameraController.IMAGE_ANALYSIS)
            imageAnalysisBackpressureStrategy = ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST
            val analysisSize = Size(profile.width, profile.height)
            imageAnalysisResolutionSelector = ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                .setResolutionStrategy(
                    ResolutionStrategy(analysisSize, ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER),
                )
                .build()
            previewResolutionSelector = ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                .build()
        }
    }
    DisposableEffect(lifecycleOwner, camera, recognizer) {
        onDispose {
            camera.clearImageAnalysisAnalyzer()
            camera.unbind()
            // Распознаватель закрываем последним, когда анализатор уже снят.
            recognizer.close()
        }
    }

    val previewHolder = remember { arrayOfNulls<PreviewView>(1) }
    var paused by remember { mutableStateOf(false) }
    var frozen by remember { mutableStateOf<ImageBitmap?>(null) }
    var photoReading by remember { mutableStateOf(false) }
    var photoError by remember { mutableStateOf(false) }
    DisposableEffect(camera) {
        onDispose { frozen = null }
    }
    var captured by remember { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(paused, camera, lifecycleOwner, pipeline, recognizer) {
        if (!paused) {
            frozen = null
            photoReading = false
            photoError = false
            val generation = pipeline.setPaused(false)
            val analyzer = LivePriceAnalyzer(recognizer, executor, pipeline, generation, profile, verifier)
            camera.setImageAnalysisAnalyzer(executor, TagColorAnalyzer(analyzer, pipeline, generation))
            try {
                camera.bindToLifecycle(lifecycleOwner)
                bindError = null
            } catch (e: Exception) {
                Log.e(TAG, "Камера не подключилась", e)
                bindError = e
            }
            return@LaunchedEffect
        }
        val bitmap = captured ?: return@LaunchedEffect
        captured = null
        val generation = pipeline.setPaused(true)
        camera.clearImageAnalysisAnalyzer()
        camera.unbind()
        frozen = bitmap.asImageBitmap()
        photoReading = true
        val client = runCatching { cameraTextRecognizer(japanese) }.getOrNull()
        val result = client?.let {
            awaitOwnedTask(
                start = { it.process(InputImage.fromBitmap(bitmap, 0)) },
                release = { it.close() },
                transform = { it },
            )
        }
        val parsed = result?.let {
            withContext(Dispatchers.Default) {
                recoverOcr(TAG) { pipeline.onPhoto(it, bitmap.width, bitmap.height, SystemClock.uptimeMillis(), generation) }
            }
        }
        photoError = parsed == null
        photoReading = false
    }

    var torch by rememberSaveable { mutableStateOf(false) }

    // Текущий зум — для кнопок 1× 2× 4× (щипок тоже его меняет). Есть зум — камера уже подключена.
    var zoom by remember { mutableStateOf<ZoomState?>(null) }
    DisposableEffect(camera, lifecycleOwner) {
        val observer = Observer<ZoomState> { zoom = it }
        camera.zoomState.observe(lifecycleOwner, observer)
        onDispose { camera.zoomState.removeObserver(observer) }
    }
    val bound = zoom != null
    // Фонарик и ночной режим камеры (Android 15, где телефон его умеет: в темноте кадр ярче за счёт выдержки)
    // вместе не работают: с фонариком ночной режим выключаем, без него — включаем.
    LaunchedEffect(torch, bound, paused) {
        if (paused || !bound) return@LaunchedEffect
        val control = camera.cameraControl
        val lowLight = bound && runCatching { camera.cameraInfo?.isLowLightBoostSupported == true }.getOrDefault(false)
        if (torch) {
            if (lowLight) runCatching { control?.enableLowLightBoostAsync(false) }
            camera.enableTorch(true)
        } else {
            camera.enableTorch(false)
            if (lowLight) runCatching { control?.enableLowLightBoostAsync(true) }
        }
    }
    // Зум меняли сами (кнопки, щипок) — автоприближение больше не вмешивается.
    var userZoomed by rememberSaveable { mutableStateOf(false) }
    var autoZoomed by rememberSaveable { mutableStateOf(false) }
    var autoZoomRequested by remember { mutableStateOf(false) }
    // Несколько объективов за одной камерой (флагман с телевиком): при 2× телефон сам переключится на него.
    val multiLens = remember(bound) {
        bound && runCatching { (camera.cameraInfo?.physicalCameraInfos?.size ?: 0) > 1 }.getOrDefault(false)
    }

    // Название режима коротко всплывает под кнопками после переключения.
    var modeToast by remember { mutableStateOf<Boolean?>(null) }
    var modeToastKey by remember { mutableIntStateOf(0) }
    LaunchedEffect(modeToastKey) {
        if (modeToastKey > 0) {
            delay(MODE_TOAST_MS)
            modeToast = null
        }
    }

    var focusPoint by remember { mutableStateOf<Offset?>(null) }
    LaunchedEffect(focusPoint) {
        if (focusPoint != null) {
            delay(800)
            focusPoint = null
        }
    }

    var sheet by remember { mutableStateOf<PriceLabel?>(null) }
    val reveal = remember { mutableStateOf(false) }
    var basket by rememberSaveable { mutableStateOf(listOf<String>()) }

    var bottomHeight by remember { mutableIntStateOf(0) }

    val frame = pipeline.frames.collectAsState()
    val nothingFound by remember { derivedStateOf { frame.value.let { current -> current.labels.none(current::isVisible) } } }
    // Новая цена в фокусе (не догадка) — еле заметный щелчок: «поймал». Чаще раза в 0,3 с не щёлкает.
    val haptics = rememberHaptics()
    val focusId by remember { derivedStateOf { frame.value.focus?.takeIf { !it.unsure }?.id } }
    LaunchedEffect(focusId) { if (focusId != null) haptics.play(Haptic.CAMERA) }
    // Подсказка «удерживайте — оригинал»: один раз за сеанс камеры, на несколько секунд после первой цены.
    var holdHint by remember { mutableStateOf(false) }
    var holdHintShown by remember { mutableStateOf(false) }
    val hasLabels = !nothingFound
    LaunchedEffect(hasLabels, embedded) {
        if (hasLabels && embedded && !holdHintShown) {
            holdHintShown = true
        }
    }
    LaunchedEffect(holdHintShown) {
        if (holdHintShown) {
            holdHint = true
            delay(HOLD_HINT_MS)
            holdHint = false
        }
    }
    // Карточка фокуса перерисовывается только когда меняется её содержимое, а не на каждом кадре OCR.
    val focus by remember {
        derivedStateOf {
            frame.value.focus?.let { FocusInfo(it.id, it.value, it.isOld, it.unsure, it.homeAmount, it.officialAmount, it.sourceCurrency) }
        }
    }
    val a11y = remember {
        context.getSystemService(AccessibilityManager::class.java)?.isTouchExplorationEnabled == true
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        AndroidView(
            factory = { ctx ->
                PreviewView(ctx).apply {
                    scaleType = PreviewView.ScaleType.FILL_CENTER
                    controller = camera
                    previewHolder[0] = this
                }
            },
            modifier = Modifier.fillMaxSize(),
            onRelease = { view ->
                view.controller = null
                if (previewHolder[0] === view) previewHolder[0] = null
            },
        )
        frozen?.let { bitmap ->
            Image(bitmap, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        }

        // Сверху — ряд кнопок, снизу — зум, карточка цены в фокусе и список: метки туда не ставим.
        // Низ меряется по самой высокой раскладке за сеанс: метки не прыгают, когда карточка появляется.
        var ocrStatusHeight by remember { mutableIntStateOf(0) }
        val topReserve = with(density) {
            (WindowInsets.safeDrawing.getTop(this) + 64.dp.roundToPx() +
                if (paused) 0 else maxOf(ocrStatusHeight, 30.dp.roundToPx())).toFloat()
        }
        val bottomReserve = with(density) {
            maxOf(bottomHeight, WindowInsets.safeDrawing.getBottom(this) + 120.dp.roundToPx()).toFloat()
        }
        val hitSlop = with(density) { 8.dp.toPx() }
        var overlaySize by remember { mutableStateOf(IntSize.Zero) }
        LaunchedEffect(overlaySize, topReserve, bottomReserve) {
            val still = frozen
            if (paused && still != null && overlaySize != IntSize.Zero &&
                (still.width != overlaySize.width || still.height != overlaySize.height)) paused = false
            if (overlaySize != IntSize.Zero) {
                pipeline.setViewport(overlaySize.width.toFloat(), overlaySize.height.toFloat(), topReserve, bottomReserve)
            }
        }
        // Ценники далеко: все найденные цены мельче 2,2 % высоты кадра полторы секунды подряд при 1× —
        // один раз плавно приближаем до 2× (на флагмане это телеобъектив). Сами меняли зум — не трогаем.
        val reduceMotionHere = LocalReduceMotion.current
        val tiny by remember {
            derivedStateOf {
                val labels = frame.value.labels
                val h = overlaySize.height
                h > 0 && labels.isNotEmpty() && labels.all { it.box.height() < h * TINY_PRICE }
            }
        }
        LaunchedEffect(tiny, multiLens, paused, userZoomed) {
            if (!tiny || !multiLens || paused || autoZoomed || userZoomed) return@LaunchedEffect
            delay(AUTO_ZOOM_AFTER_MS)
            if (!userZoomed && !paused && tiny) autoZoomRequested = true
        }
        // Once the ramp starts it must survive the OCR labels growing as a result of the zoom.
        LaunchedEffect(autoZoomRequested, userZoomed, paused, reduceMotionHere) {
            if (!autoZoomRequested) return@LaunchedEffect
            try {
                val zs = camera.zoomState.value ?: return@LaunchedEffect
                if (paused || userZoomed || zs.zoomRatio > 1.4f || zs.maxZoomRatio < AUTO_ZOOM) return@LaunchedEffect
                autoZoomed = true
                val from = zs.zoomRatio
                val steps = if (reduceMotionHere) 1 else 12
                for (i in 1..steps) {
                    if (paused || userZoomed) return@LaunchedEffect
                    camera.setZoomRatio(from + (AUTO_ZOOM - from) * i / steps)
                    if (i < steps) delay(22)
                }
            } finally {
                autoZoomRequested = false
            }
        }
        if (!paused) Reticle(topReserve, bottomReserve)
        val overlayMotion = remember(pipeline) { PriceOverlayMotion() }
        val followOnDisplay = !paused && !reduceMotionHere
        PriceOverlay(
            frame = frame,
            metrics = metrics,
            reveal = reveal,
            motion = overlayMotion,
            followOnDisplay = followOnDisplay,
            modifier = Modifier
                .fillMaxSize()
                .onSizeChanged { overlaySize = it }
                .pointerInput(paused) {
                    if (!paused) {
                        detectTransformGestures { _, _, zoom, _ ->
                            if (zoom != 1f) {
                                val zs = camera.zoomState.value
                                val min = zs?.minZoomRatio ?: 1f
                                val max = zs?.maxZoomRatio ?: 1f
                                userZoomed = true
                                camera.setZoomRatio(((zs?.zoomRatio ?: 1f) * zoom).coerceIn(min, max))
                            }
                        }
                    }
                }
                .pointerInput(paused, overlayMotion, followOnDisplay) {
                    detectTapGestures(
                        onLongPress = { reveal.value = true },
                        onPress = {
                            try {
                                tryAwaitRelease()
                            } finally {
                                reveal.value = false
                            }
                        },
                    ) { p ->
                        val current = frame.value
                        val nowNs = System.nanoTime()
                        val hit = current.labels.lastOrNull { l ->
                            if (!current.isVisible(l)) return@lastOrNull false
                            fun bounds(original: Boolean) =
                                if (followOnDisplay) overlayMotion.bounds(current, l, nowNs, original)
                                else current.bounds(l, original)
                            val pill = bounds(original = false).apply { inset(-hitSlop, -hitSlop) }
                            pill.contains(p.x, p.y) || bounds(original = true).contains(p.x, p.y)
                        }
                        if (hit != null) {
                            sheet = hit
                        } else if (!paused) {
                            val view = previewHolder[0] ?: return@detectTapGestures
                            pipeline.aimAtTag(p.x, p.y)
                            val point = view.meteringPointFactory.createPoint(p.x, p.y)
                            camera.cameraControl?.startFocusAndMetering(
                                FocusMeteringAction.Builder(point).setAutoCancelDuration(3, TimeUnit.SECONDS).build(),
                            )
                            focusPoint = p
                        }
                    }
                },
        )
        focusPoint?.let { FocusRing(it) }

        // Для TalkBack: невидимые кнопки поверх меток (Canvas сам по себе недоступен).
        if (a11y) {
            val current = frame.value
            for (l in current.labels) {
                if (!current.isVisible(l)) continue
                val hitBounds = current.bounds(l)
                val desc = stringResource(
                    if (l.isOld) R.string.camera_label_old_a11y else R.string.camera_label_a11y,
                    Numbers.groupInput(Numbers.exactInput(l.value)),
                    (l.sourceCurrency ?: wallet.spend).code,
                    l.homeAmount?.let(Numbers::moneyWhole) ?: "—",
                    wallet.home.mark,
                )
                with(density) {
                    Box(
                        Modifier
                            .offset { IntOffset(hitBounds.left.roundToInt(), hitBounds.top.roundToInt()) }
                            .size(hitBounds.width().toDp(), hitBounds.height().toDp())
                            .clearAndSetSemantics {
                                contentDescription = desc
                                role = Role.Button
                                onClick { sheet = l; true }
                            },
                    )
                }
            }
        }

        bindError?.let { CameraError(it, onBack) }

        // Лёгкое затемнение под кнопками: читаются на любом фоне.
        Box(
            Modifier
                .fillMaxWidth()
                .height(with(density) { WindowInsets.safeDrawing.getTop(this).toDp() } + TOP_SCRIM)
                .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.45f), Color.Transparent))),
        )
        Column(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing)) {
            TopControls(
                wallet = wallet,
                viaUnionPay = quote.viaUnionPay,
                torch = torch,
                paused = paused,
                embedded = embedded,
                onBack = onBack,
                onSelectCard = onSelectCard,
                onTorch = { torch = !torch },
                onPause = {
                    if (paused) paused = false else {
                        val bitmap = runCatching { previewHolder[0]?.bitmap }.getOrNull()
                        if (bitmap != null) {
                            captured = bitmap
                            paused = true
                        } else {
                            android.widget.Toast.makeText(context, R.string.camera_photo_retry, android.widget.Toast.LENGTH_SHORT).show()
                        }
                    }
                },
                onToggleMode = {
                    onEmbeddedChange(!embedded)
                    modeToast = !embedded
                    modeToastKey++
                },
            )
            if (!paused && bindError == null) {
                CameraOcrStatus(
                    verifier,
                    Modifier.align(Alignment.CenterHorizontally)
                        .onSizeChanged { ocrStatusHeight = it.height }
                        .padding(bottom = 4.dp),
                )
            }
            // Режим камеры: ценники или табло обменника.
            // Короткие подсказки — под кнопками, а не над карточкой: низ экрана не прыгает.
            TopToast(
                text = when {
                    modeToast == true -> stringResource(R.string.camera_mode_now_embed)
                    modeToast == false -> stringResource(R.string.camera_mode_now_bubbles)
                    holdHint && embedded -> stringResource(R.string.camera_hold_hint)
                    else -> null
                },
                modifier = Modifier.align(Alignment.CenterHorizontally),
            )
        }

        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .onSizeChanged { if (it.height > bottomHeight) bottomHeight = it.height }
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (!paused) {
                ZoomChips(
                    zoom,
                    onZoom = {
                        userZoomed = true
                        camera.setZoomRatio(it)
                    },
                    modifier = Modifier.align(Alignment.End),
                )
            }
            // Подробности — у одной цены, ближайшей к центру: на самом кадре только короткие плашки.
            // Карточка выезжает снизу с лёгкой пружинкой; пока уезжает — показывает последнюю цену.
            val reduceMotion = LocalReduceMotion.current
            val lastFocus = remember { arrayOfNulls<FocusInfo>(1) }
            focus?.let { lastFocus[0] = it }
            AnimatedVisibility(
                visible = focus != null,
                enter = if (reduceMotion) {
                    EnterTransition.None
                } else {
                    slideInVertically(spring(dampingRatio = 0.7f, stiffness = 500f)) { it / 2 } + fadeIn(tween(180))
                },
                exit = if (reduceMotion) ExitTransition.None else slideOutVertically(tween(200)) { it / 3 } + fadeOut(tween(160)),
            ) {
                val info = focus ?: lastFocus[0] ?: return@AnimatedVisibility
                FocusCard(
                    info = info,
                    spend = info.printedCurrency ?: wallet.spend,
                    home = wallet.home,
                    cardName = wallet.pick(null)?.name,
                    cardQuote = selectedQuote,
                    viaUnionPay = quote.viaUnionPay,
                    comparison = comparison,
                    onOpen = { sheet = frame.value.focus?.takeIf { it.id == info.id && it.value == info.value } },
                    onAdd = {
                        val label = frame.value.focus?.takeIf { it.id == info.id && it.value == info.value }
                        if (label != null && (label.unsure || label.sourceCurrency?.let { it != wallet.spend } == true)) sheet = label
                        else if (label != null) basket = basket + info.value.toPlainString()
                    },
                    onSelectCard = onSelectCard,
                )
            }
            BottomStrip(
                basket = basket,
                hint = when {
                    photoReading -> stringResource(R.string.camera_photo_reading)
                    paused && (photoError || nothingFound) -> stringResource(R.string.camera_photo_retry)
                    nothingFound && focus == null -> stringResource(R.string.camera_hint, "${wallet.spend.flag} ${wallet.spend.code}")
                    else -> null
                },
                spend = wallet.spend,
                home = wallet.home,
                homePerUnit = homePerUnit,
                onToCalculator = { onToCalculator(basket.mapNotNull { Numbers.parse(it) }, wallet.spend) },
                onClear = { basket = emptyList() },
            )
        }
    }

    sheet?.let { label ->
        if (label.unsure || label.sourceCurrency?.let { it != wallet.spend } == true) {
            PhotoPriceReview(label, wallet.spend,
                onUse = { value, currency ->
                    sheet = null
                    onToCalculator(listOf(value), currency)
                },
                onDismiss = { sheet = null })
        } else PriceSheet(
            amount = label.value,
            spend = wallet.spend,
            home = wallet.home,
            isOld = label.isOld,
            quote = quote,
            selectedId = wallet.pick(null)?.id,
            onToCalculator = {
                sheet = null
                onToCalculator(listOf(label.value), wallet.spend)
            },
            onAdd = {
                basket = basket + label.value.toPlainString()
                sheet = null
            },
            onDismiss = { sheet = null },
        )
    }
}
