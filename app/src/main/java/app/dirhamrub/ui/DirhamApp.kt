package app.dirhamrub.ui

import app.dirhamrub.widget.QuoteWidget
import app.dirhamrub.ui.pro.ProScreen
import app.dirhamrub.domain.AppIcon
import app.dirhamrub.data.ReceiptShots
import app.dirhamrub.data.ProFeatures
import app.dirhamrub.ui.theme.HighFrameRate
import app.dirhamrub.ui.theme.Springs
import app.dirhamrub.domain.wallet.CardKind
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.graphics.drawable.Icon
import android.os.Build
import android.telephony.TelephonyManager
import androidx.activity.compose.ReportDrawnWhen
import androidx.activity.compose.BackHandler
import androidx.annotation.RequiresApi
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.CompositionLocalProvider
import app.dirhamrub.ui.components.LocalTripSharedTransition
import app.dirhamrub.ui.components.TripSharedTransition
import app.dirhamrub.ui.components.PageUnderlay
import app.dirhamrub.ui.components.CardFlight
import app.dirhamrub.ui.components.LocalCardFlight
import app.dirhamrub.ui.components.CardMorph
import app.dirhamrub.ui.components.SlidePage
import app.dirhamrub.ui.components.TRIP_DURATION
import app.dirhamrub.ui.components.TRIP_CARD_FLIGHT_DURATION
import app.dirhamrub.ui.components.TripEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.dirhamrub.CameraTileService
import app.dirhamrub.BuildConfig
import app.dirhamrub.MainActivity
import app.dirhamrub.R
import app.dirhamrub.domain.wallet.Countries
import app.dirhamrub.domain.wallet.BankCard
import app.dirhamrub.domain.wallet.Currency
import app.dirhamrub.domain.wallet.ReceiptAge
import app.dirhamrub.ui.camera.CameraScreen
import app.dirhamrub.ui.cards.CardEditorScreen
import app.dirhamrub.ui.currency.CountryScreen
import app.dirhamrub.ui.guide.CountryGuideScreen
import app.dirhamrub.ui.main.CountryOffer
import app.dirhamrub.ui.main.MainScreen
import app.dirhamrub.ui.main.MainViewModel
import app.dirhamrub.ui.main.PayIcon
import app.dirhamrub.ui.main.PurchaseAlertsSheet
import app.dirhamrub.ui.main.placeOf
import app.dirhamrub.ui.money.MoneyActions
import app.dirhamrub.ui.money.MoneyScreen
import app.dirhamrub.ui.onboarding.OnboardingScreen
import app.dirhamrub.ui.settings.SettingsActions
import app.dirhamrub.ui.settings.SettingsScreen
import app.dirhamrub.ui.theme.AdaptiveFrameRate
import app.dirhamrub.ui.theme.AppTheme
import app.dirhamrub.ui.theme.LocalReduceMotion
import java.math.BigDecimal
import app.dirhamrub.domain.wallet.Wallet
import app.dirhamrub.domain.wallet.WalletCodec
import kotlin.math.hypot

/** Карта в редакторе: новая или существующая; [addPurchase] — сразу добавить чек покупки в этой валюте. */
private data class Editing(
    val card: BankCard,
    val isNew: Boolean,
    val addPurchase: Currency? = null,
    val fromMain: Boolean = false,
    val fromWallet: Boolean = false,
    val morph: CardMorph? = null,
    /** Сразу открыть выбор скриншота банка (Pro: ярлык «Чек из скриншота»). */
    val scan: Boolean = false,
    val fromOnboarding: Boolean = false,
    val onboardingAmount: BigDecimal? = null,
)

private val editingSaver = listSaver<Editing?, String>(
    save = { edit ->
        if (edit == null) emptyList() else listOf(
            (if (edit.isNew) WalletCodec.encode(Wallet(cards = listOf(edit.card))) else "id:${edit.card.id}"), edit.isNew.toString(), edit.addPurchase?.code.orEmpty(),
            edit.scan.toString(), edit.fromOnboarding.toString(), edit.onboardingAmount?.toPlainString().orEmpty(), edit.fromMain.toString(),
            edit.fromWallet.toString(),
        )
    },
    restore = { data ->
        val encoded = data.firstOrNull().orEmpty()
        val saved = if (encoded.startsWith("id:")) BankCard(encoded.removePrefix("id:"), "", Currency.RUB, 0)
            else WalletCodec.decode(encoded)?.cards?.singleOrNull()
        saved?.let { card ->
            Editing(card, data[1].toBoolean(), Currency.byCode(data[2]), scan = data[3].toBoolean(),
                fromOnboarding = data[4].toBoolean(), onboardingAmount = data[5].toBigDecimalOrNull(), fromMain = data.getOrNull(6).toBoolean(),
                fromWallet = data.getOrNull(7).toBoolean())
        }
    },
)

/** Страна сотовой сети («KZ»); без SIM, в авиарежиме или на планшете — null. Интернет не нужен. */
private fun networkCountry(context: Context): String? =
    runCatching { context.getSystemService(TelephonyManager::class.java)?.networkCountryIso }
        .getOrNull()
        ?.trim()
        ?.uppercase()
        ?.takeIf { it.length == 2 }

/** Корень интерфейса: главный экран, камера и шторки. */
@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
fun DirhamApp(
    startScreen: String? = null,
    startCard: String? = null,
    startStep: Int = 0,
    /** Ярлык «Вернуться в …» (Pro): код валюты трат. */
    startCurrency: String? = null,
    vm: MainViewModel = viewModel(factory = MainViewModel.Factory),
    incomingScreen: android.content.Intent? = null,
    onScreenHandled: () -> Unit = {},
) {
    val state by vm.navigation.collectAsStateWithLifecycle()
    ReportDrawnWhen { state.loaded }
    app.dirhamrub.diag.RecompositionProbe("Navigation")
    val ioScope = rememberCoroutineScope()
    var completionCard by remember { mutableStateOf<BankCard?>(null) }
    val reduceWelcome = LocalReduceMotion.current
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current

    // «Карты и наличные» — экран из настроек.
    var moneyOpen by rememberSaveable { mutableStateOf(startScreen == MainActivity.SCREEN_MONEY) }
    // Шторка страны «Чем платить» (ⓘ рядом со страной в шапке).
    var guideOpen by rememberSaveable { mutableStateOf(startScreen == MainActivity.SCREEN_GUIDE) }
    var currenciesOpen by rememberSaveable { mutableStateOf(startScreen == MainActivity.SCREEN_CURRENCIES) }
    var cameraOpen by rememberSaveable { mutableStateOf(startScreen == MainActivity.SCREEN_CAMERA) }
    var cameraFromTile by rememberSaveable { mutableStateOf(false) }
    var settingsOpen by rememberSaveable { mutableStateOf(startScreen == MainActivity.SCREEN_SETTINGS) }
    // «Курс по чеку Pro» — из настроек, из закрытых Pro-строк и с виджета без Pro.
    var proOpen by rememberSaveable { mutableStateOf(startScreen == MainActivity.SCREEN_PRO) }
    var cardStyleOpen by rememberSaveable { mutableStateOf(BuildConfig.DEBUG && startScreen == MainActivity.SCREEN_CARD_STYLE) }
    // Снимки CI: знакомство поверх демо-данных, с нужного шага.
    var onboardingForced by rememberSaveable { mutableStateOf(startScreen == MainActivity.SCREEN_ONBOARDING) }
    // Знакомство открыли повторно из настроек: валюту трат по стране сети уже не подставляем.
    var onboardingReshown by rememberSaveable { mutableStateOf(false) }
    var editing by rememberSaveable(stateSaver = editingSaver) { mutableStateOf<Editing?>(null) }
    val editorExitCheck = remember { arrayOfNulls<() -> Boolean?>(1) }
    var cameraPricesToConfirm by remember { mutableStateOf<Pair<List<BigDecimal>, Currency>?>(null) }
    var editorClosing by remember { mutableStateOf(false) }
    val cardFlight = remember { CardFlight() }
    var cameraOrigin by remember { mutableStateOf<Offset?>(null) }
    // Pro: ярлыки «Чек из скриншота» и «Вернуться в …» — сразу после загрузки.
    LaunchedEffect(state.loaded) {
        if (!state.loaded || !state.settings.pro || editing != null) return@LaunchedEffect
        when (startScreen) {
            MainActivity.SCREEN_SCAN -> editing = Editing(vm.newCard(), isNew = true, scan = true)
            MainActivity.SCREEN_SPEND -> Currency.entries.firstOrNull { it.code == startCurrency }?.let { vm.setSpend(it) }
        }
    }
    // Скриншоты CI: сразу редактор выбранной карты.
    LaunchedEffect(state.loaded) {
        if (state.loaded && editing == null && startScreen == MainActivity.SCREEN_EDITOR) {
            if (startCard == MainActivity.CARD_NEW) {
                editing = Editing(vm.newCard(), isNew = true)
            } else {
                (state.wallet.cards.firstOrNull { it.id == startCard } ?: state.selectedCard)?.let { editing = Editing(it, isNew = false) }
            }
        }
    }
    val context = LocalContext.current
    LaunchedEffect(vm, context) {
        vm.storageErrors.collect {
            android.widget.Toast.makeText(context, R.string.editor_storage_failed, android.widget.Toast.LENGTH_LONG).show()
        }
    }
    // Страну сети перечитываем при каждом возвращении в приложение: прилетели — подсказка уже на месте.
    var country by remember { mutableStateOf<String?>(null) }
    // Страну сети уже прочитали (null после этого — российская SIM или её нет).
    var countryRead by remember { mutableStateOf(false) }
    // Заодно курсы: старше 6 часов — скачиваем (если так в настройках).
    LifecycleResumeEffect(Unit) {
        val lookup = ioScope.launch {
            country = withContext(Dispatchers.IO) { networkCountry(context.applicationContext) }
            countryRead = true
        }
        vm.onResume()
        onPauseOrDispose {
            lookup.cancel()
            vm.flush()
        }
    }

    if (!state.loaded) {
        // DataStore читается за доли секунды; до этого — пустой фон без мигания чисел.
        Box(Modifier.fillMaxSize().background(AppTheme.colors.bg))
        return
    }

    val launchSpend = rememberSaveable { state.wallet.spend.code }
    var launchPurchaseAlertShown by rememberSaveable { mutableStateOf(false) }
    var purchaseAlertSheetCurrency by rememberSaveable { mutableStateOf<String?>(null) }
    var calculatorPlaced by remember { mutableStateOf(false) }
    val purchaseAlerts = remember(state.wallet.cards, state.wallet.spend, state.wallet.home, state.official, state.ratesHistory) {
        ReceiptAge.purchaseAlerts(state.wallet, state.official, state.ratesHistory)
    }

    LaunchedEffect(vm, context) {
        @OptIn(FlowPreview::class)
        val updates = vm.widgetUpdates.debounce(250)
        updates.collect { QuoteWidget.refresh(context.applicationContext) }
    }

    LaunchedEffect(incomingScreen, state.loaded) {
        if (incomingScreen == null || !state.loaded) return@LaunchedEffect
        when (incomingScreen.getStringExtra(MainActivity.EXTRA_SCREEN)) {
            MainActivity.SCREEN_CAMERA -> if (!cameraOpen) cameraFromTile = true
            MainActivity.SCREEN_PRO -> proOpen = true
        }
        onScreenHandled()
    }

    var finishingOnboarding by remember { mutableStateOf(false) }
    suspend fun finishOnboarding(card: BankCard?, amount: BigDecimal?): Boolean {
        if (finishingOnboarding) return false
        finishingOnboarding = true
        try {
            if (!vm.finishOnboarding(card, amount)) return false
            onboardingForced = false
            country?.takeIf { Currency.forCountry(it) != null }?.let { vm.handleCountry(it, accept = null) }
            return true
        } finally {
            finishingOnboarding = false
        }
    }

    fun sendPrices(items: List<BigDecimal>, currency: Currency) {
        if (currency != vm.state.value.wallet.spend) vm.setSpend(currency)
        vm.putItems(items)
    }

    val offer = country?.let { iso ->
        Currency.forCountry(iso)
            ?.takeIf { it != state.wallet.spend && iso != state.countryHandled }
            ?.let { CountryOffer(iso, it) }
    }

    val showOnboarding = (!state.onboardingDone || onboardingForced) && !cameraOpen
    val navigation = androidx.compose.animation.core.updateTransition(showOnboarding, label = "tripNavigation")
    val calculatorVisible = !guideOpen && !settingsOpen && !moneyOpen && !proOpen && !cardStyleOpen &&
        !currenciesOpen && !cameraOpen && !cameraFromTile && editing == null
    val spendCode = state.wallet.spend.code
    val canShowPurchaseSheet = calculatorPlaced && calculatorVisible && !showOnboarding &&
        navigation.currentState == navigation.targetState && !navigation.isRunning && incomingScreen == null
    val canShowLaunchAlert = canShowPurchaseSheet && state.purchaseAlertCheckComplete && !state.ratesLoading &&
        spendCode == launchSpend
    LaunchedEffect(canShowLaunchAlert, purchaseAlerts.isNotEmpty()) {
        if (canShowLaunchAlert && purchaseAlerts.isNotEmpty() && !launchPurchaseAlertShown) {
            // Сначала размещаем калькулятор, затем открываем модальное окно.
            withFrameNanos { }
            launchPurchaseAlertShown = true
            purchaseAlertSheetCurrency = spendCode
        }
    }
    navigation.animateFloat(transitionSpec = {
        if (reduceWelcome || !initialState || targetState) snap() else tween(TRIP_DURATION, easing = LinearEasing)
    }, label = "tripOneSecondClock") { if (it) 0f else 1f }
    val cardProgress = navigation.animateFloat(transitionSpec = {
        if (reduceWelcome || !initialState || targetState) snap()
        else tween(TRIP_CARD_FLIGHT_DURATION, easing = TripEasing)
    }, label = "tripCardFlight") { if (it) 0f else 1f }
    HighFrameRate(navigation.isRunning)
    CompositionLocalProvider(LocalCardFlight provides cardFlight) {
    androidx.compose.animation.SharedTransitionLayout {
    val sharedScope = this
    Box(Modifier.fillMaxSize().background(AppTheme.colors.bg)) {
    navigation.AnimatedContent(
        transitionSpec = {
            val enterMillis = when {
                !initialState || targetState -> 160
                completionCard?.kind == CardKind.CARD -> TRIP_CARD_FLIGHT_DURATION
                else -> 350
            }
            (if (reduceWelcome) EnterTransition.None else fadeIn(tween(enterMillis))) togetherWith
                (if (reduceWelcome || initialState && !targetState) ExitTransition.None else fadeOut(tween(130))) using SizeTransform(clip = false)
        },
    ) { onboarding ->
    val visibilityScope = this
    val tripShared = remember(sharedScope, visibilityScope, completionCard?.id, cardProgress) {
        TripSharedTransition(sharedScope, visibilityScope, completionCard?.id, cardProgress)
    }
    val transitioning = navigation.currentState != navigation.targetState || navigation.isRunning
    val transitionInput = if (transitioning) Modifier.clearAndSetSemantics { hideFromAccessibility() }
    else Modifier
    Box(transitionInput.fillMaxSize()) {
    CompositionLocalProvider(LocalTripSharedTransition provides tripShared) {
    if (onboarding) {
        Box(Modifier.fillMaxSize().background(AppTheme.colors.bg)) {
        OnboardingScreen(
            startStep = startStep,
            reflectLight = showOnboarding,
            spend = state.wallet.spend,
            home = state.wallet.home,
            place = placeOf(state.wallet.spend, state.wallet.place, country),
            country = country,
            selectedPlaceIso = state.wallet.place,
            // Первый запуск: страна сотовой сети, а с российской SIM (или без неё) — Турция, самое частое
            // направление. Знакомство из настроек страну не трогает.
            // Исходящий экран ещё живёт во время shared transition, но уже не выбирает страну SIM.
            suggested = if (!showOnboarding || onboardingReshown || onboardingForced || !countryRead) {
                null
            } else {
                country?.let { iso -> Currency.forCountry(iso)?.let { it to iso } } ?: (Currency.TRY to "TR")
            },
            recent = state.wallet.recent,
            official = state.reference,
            unionPay = state.unionPay,
            onSpend = { currency, iso -> if (showOnboarding) vm.setSpend(currency, iso) },
            newCard = vm::newCard,
            onFinish = { card, amount ->
                if (showOnboarding && !finishingOnboarding) {
                    focus.clearFocus(force = true)
                    keyboard?.hide()
                    ioScope.launch {
                        completionCard = card
                        if (!finishOnboarding(card, amount)) {
                            completionCard = null
                            android.widget.Toast.makeText(context, R.string.editor_storage_failed, android.widget.Toast.LENGTH_LONG).show()
                        }
                    }
                }
            },
            onOpenEditor = { card, amount ->
                if (showOnboarding && !transitioning && !finishingOnboarding) {
                    focus.clearFocus(force = true)
                    keyboard?.hide()
                    editing = Editing(card, isNew = true, scan = true, fromOnboarding = true, onboardingAmount = amount)
                }
            },
        )
        }
    }

    if (!onboarding) {
    Box(Modifier.fillMaxSize().background(AppTheme.colors.bg)) {
    // Плитка «Ценник» в шторке: предлагаем один раз, после первого знакомства с камерой (Android 13+).
    val tileOffer = state.settings.pro && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && state.cameraUsed && !state.tileOffered
    // Справочник — той страны, что в шапке (выбранная, страна сети или главная страна валюты): у евро их много.
    val placeIso = remember(state.wallet.spend, state.wallet.place, country) {
        Countries.placeFor(state.wallet.spend, state.wallet.place, country)?.iso
    }
    val guide = remember(placeIso, state.guides, state.wallet.spend, country) {
        state.guides?.forSpend(state.wallet.spend, country, placeIso)
    }
    val place = remember(state.wallet.spend, state.wallet.place, country) {
        placeOf(state.wallet.spend, state.wallet.place, country)
    }
    val walletCards = rememberUpdatedState(state.wallet.cards)
    fun editFromCalculator(card: BankCard, addPurchase: Currency? = null) {
        val morph = if (reduceWelcome || addPurchase != null) null else cardFlight.originOf(card.id)?.let {
            CardMorph(it, card.id) { PayIcon(walletCards.value.firstOrNull { it.id == card.id } ?: card) }
        }
        editing = Editing(card, isNew = false, fromMain = true, morph = morph, addPurchase = addPurchase)
    }

    val reduceMotion = LocalReduceMotion.current
    val reveal = remember { Animatable(if (cameraOpen) 1f else 0f) }
    LaunchedEffect(cameraOpen, reduceMotion) {
        val target = if (cameraOpen) 1f else 0f
        if (reduceMotion) {
            reveal.snapTo(target)
        } else {
            reveal.animateTo(target, tween(if (cameraOpen) 420 else 340, easing = FastOutSlowInEasing))
        }
    }
    val cameraShown by remember { derivedStateOf { cameraOpen || reveal.value > 0f } }
    HighFrameRate(!reduceMotion && reveal.isRunning)

    PageUnderlay(
        pageOnTop = guideOpen || settingsOpen || moneyOpen || proOpen,
        editorOnTop = editing?.let { it.fromMain && it.morph == null } == true && !editorClosing,
        editorOpen = editing?.fromMain == true,
    ) {
        MainScreen(
            states = vm.state,
            place = place,
            countryOffer = offer,
            tileOffer = tileOffer,
            purchaseAlertCount = purchaseAlerts.size,
            onOpenPurchaseAlerts = {
                launchPurchaseAlertShown = true
                purchaseAlertSheetCurrency = spendCode
            },
            onTileOffer = { accept ->
                if (accept) ProFeatures.requestCameraTile(context) { result ->
                    val message = when (result) {
                        ProFeatures.TileResult.MANUAL -> R.string.pro_tile_help
                        ProFeatures.TileResult.ADDED -> R.string.pro_tile_added
                        else -> null
                    }
                    if (message != null) android.widget.Toast.makeText(context, message, android.widget.Toast.LENGTH_LONG).show()
                }
                vm.markTileOffered()
            },
            onKey = vm::press,
            onSelectCard = vm::selectCard,
            onReorderPayments = vm::reorderPaymentWays,
            onEditCard = { editFromCalculator(it) },
            onAddReceipt = { editFromCalculator(it, state.wallet.spend) },
            onAddCard = { editing = Editing(vm.newCard(), isNew = true, fromMain = true) },
            onSelectLine = vm::setActive,
            onOpenCountries = { currenciesOpen = true },
            onOpenPlace = { guideOpen = true },
            onOpenSettings = { settingsOpen = true },
            onCountry = { accept -> offer?.let { vm.handleCountry(it.iso, if (accept) it.currency else null) } },
            onRefreshRates = vm::refreshRates,
            onOpenCamera = { cameraOpen = true },
            onCameraPlaced = { cameraOrigin = it },
            animateChanges = calculatorVisible && !cameraShown,
            modifier = Modifier.onGloballyPositioned { calculatorPlaced = true },
        )
    }
    SlidePage(guideOpen) {
        CountryGuideScreen(
            guide = guide,
            place = place,
            iso = placeIso,
            currency = state.wallet.spend,
            cards = state.wallet.cards,
            onDismiss = { guideOpen = false },
            backEnabled = guideOpen,
        )
    }
    // «Где вы тратите?» — полноэкранный выбор страны, въезжает снизу.
    AnimatedVisibility(
        visible = currenciesOpen,
        enter = if (reduceMotion) EnterTransition.None else Springs.bottomIn,
        exit = if (reduceMotion) ExitTransition.None else Springs.bottomOut,
    ) {
        HighFrameRate(!reduceMotion && transition.isRunning)
        CountryScreen(
            spend = state.wallet.spend,
            home = state.wallet.home,
            onSpend = vm::setSpend,
            onBack = { currenciesOpen = false },
            recent = state.wallet.recent,
            country = country,
            selectedPlaceIso = state.wallet.place,
            official = state.reference,
            backEnabled = currenciesOpen,
        )
    }
    // Настройки — экран поверх главного, въезжает справа.
    SlidePage(settingsOpen) {
        BackHandler(enabled = settingsOpen && !moneyOpen && !proOpen) { settingsOpen = false }
        PageUnderlay(pageOnTop = moneyOpen || proOpen) {
            SettingsScreen(
                state = state,
                actions = SettingsActions(
                    onBack = { settingsOpen = false },
                    onRefresh = vm::refreshRates,
                    onRatesUpdate = vm::setRatesUpdate,
                    onHome = vm::setHome,
                    onCameraEmbedded = vm::setCameraEmbedded,
                    onTheme = vm::setTheme,
                    onMotion = vm::setMotion,
                    onKeyHaptics = vm::setKeyHaptics,
                    onWifiOnly = vm::setWifiOnly,
                    onRounding = vm::setRounding,
                    onOnboarding = {
                        settingsOpen = false
                        completionCard = null
                        onboardingReshown = true
                        vm.restartOnboarding()
                    },
                    onCards = { moneyOpen = true },
                    onOpenPro = { proOpen = true },
                    onDynamicColor = vm::setDynamicColor,
                ),
            )
        }
    }
    SlidePage(moneyOpen) {
        BackHandler(enabled = moneyOpen && editing == null) { moneyOpen = false }
        val walletEditorOpen = editing?.fromWallet == true
        PageUnderlay(
            pageOnTop = false,
            editorOnTop = walletEditorOpen && !editorClosing,
            editorOpen = walletEditorOpen,
        ) {
            MoneyScreen(
                state = state,
                reflectLight = moneyOpen && !showOnboarding && editing == null && !cameraOpen && !cameraFromTile && !proOpen && !cardStyleOpen,
                actions = MoneyActions(
                    onBack = { moneyOpen = false },
                    onEditCard = { editing = Editing(it, isNew = false, fromWallet = true) },
                    onAddCard = { editing = Editing(vm.newCard(), isNew = true, fromWallet = true) },
                    onAddCash = { editing = Editing(vm.newCard().copy(kind = CardKind.CASH), isNew = true, fromWallet = true) },
                    onReorder = vm::reorderWallet,
                ),
            )
        }
    }
    // Камера раскрывается кругом из кнопки «Ценник» и сворачивается в неё обратно; главный экран — под ней.
    if (cameraShown) {
        if (cameraOpen) {
            LaunchedEffect(Unit) { vm.markCameraUsed() }
            BackHandler { cameraOpen = false }
        }
        Box(
            Modifier
                .fillMaxSize()
                .graphicsLayer {
                    val p = reveal.value
                    if (p < 1f) {
                        val center = cameraOrigin ?: Offset(size.width / 2f, size.height)
                        val far = maxOf(
                            hypot(center.x, center.y),
                            hypot(size.width - center.x, center.y),
                            hypot(center.x, size.height - center.y),
                            hypot(size.width - center.x, size.height - center.y),
                        )
                        clip = true
                        shape = CircleReveal(center, START_RADIUS.toPx() + (far - START_RADIUS.toPx()) * p)
                    } else {
                        clip = false
                    }
                },
        ) {
            CameraScreen(
                // Камера считает тем же способом, что и пересчёт (выбранным или лучшим).
                wallet = state.wallet.copy(selectedId = state.selectedCard?.id),
                quote = state.quote,
                embedded = state.cameraEmbedded,
                onEmbeddedChange = vm::setCameraEmbedded,
                onSelectCard = vm::selectCard,
                onToCalculator = { items, currency ->
                    sendPrices(items, currency)
                    cameraOpen = false
                },
                onBack = { cameraOpen = false },
            )
        }
    }
    SlidePage(proOpen) {
        ProScreen(
            settings = state.settings,
            cards = state.wallet.cards,
            onPureBlack = vm::setPureBlack,
            onStyles = { cardStyleOpen = true },
            onAppIcon = { icon ->
                if (ProFeatures.applyAppIcon(context, icon)) vm.setAppIcon(icon)
                else android.widget.Toast.makeText(context, R.string.pro_icon_failed, android.widget.Toast.LENGTH_LONG).show()
            },
            onActivate = vm::activatePro,
            onDismiss = { proOpen = false },
            backEnabled = proOpen && !cardStyleOpen,
        )
    }
    if (cardStyleOpen) {
        val appearanceState by vm.state.collectAsStateWithLifecycle()
        app.dirhamrub.ui.pro.CardStyleScreen(appearanceState, vm::setCardAppearance) { cardStyleOpen = false }
    }
    // Pro вне экрана: значок на рабочем столе, ярлыки на нём, виджет. Без Pro — всё по-обычному.
    if (state.loaded) {
        val pro = state.settings.pro
        LaunchedEffect(pro, state.settings.appIcon) {
            ProFeatures.applyAppIcon(context, if (pro) state.settings.appIcon else AppIcon.CLASSIC)
        }
        LaunchedEffect(Unit) { ProFeatures.retireShortcuts(context) }
        LaunchedEffect(Unit) {
            val cutoff = System.currentTimeMillis()
            withContext(Dispatchers.IO) {
                vm.confirmedWalletIds()?.let { ReceiptShots.cleanup(context.applicationContext, it, cutoff) }
            }
        }
    }
    }
    }
    } // CompositionLocalProvider
    } // Transition input and semantics
    } // AnimatedContent
    editing?.let { route ->
      val editable = remember(route) {
            if (route.isNew) route.card else state.wallet.cards.firstOrNull { it.id == route.card.id }
      }
      if (editable == null) {
          LaunchedEffect(route) { editing = null }
      } else key(route.card.id) {
        val e = route.copy(card = editable)
        val editorState by vm.state.collectAsStateWithLifecycle()
        val editorSpend = rememberSaveable { state.wallet.spend }
        val editorHome = rememberSaveable { state.wallet.home }
        CardEditorScreen(
            card = e.card,
            isNew = e.isNew,
            spend = editorSpend,
            home = editorHome,
            official = state.reference,
            unionPay = state.unionPay,
            ratesHistory = state.ratesHistory,
            cards = state.wallet.cards,
            onSave = { card, images, staleShots ->
                val app = context.applicationContext
                if (!ReceiptShots.prepare(app, card, images, e.card, staleShots)) false else {
                    val saved = if (e.fromOnboarding) {
                        completionCard = null
                        finishOnboarding(card, card.purchaseFor(editorSpend)?.price ?: e.onboardingAmount)
                    } else vm.saveCard(card)
                    if (saved && (images.isNotEmpty() || staleShots.isNotEmpty())) {
                        ReceiptShots.prune(app, card, images.keys + staleShots)
                    }
                    saved
                }
            },
            onDelete = {
                val deleted = vm.deleteCard(e.card.id)
                if (deleted) ioScope.launch { ReceiptShots.deleteCard(context.applicationContext, e.card.id) }
                deleted
            },
            onDismiss = {
                editing = null
                editorClosing = false
            },
            addPurchaseFor = e.addPurchase,
            amount = editorState.totals.spend,
            rounding = state.settings.rounding,
            editorMotion = e.fromMain || e.fromWallet,
            morph = e.morph,
            onExitStarted = { editorClosing = true },
            pro = state.settings.pro,
            startScan = e.scan,
            coveredByCamera = cameraFromTile,
            registerExitCheck = { editorExitCheck[0] = it },
        )
      }
    }
    fun useTilePrices(prices: List<BigDecimal>, currency: Currency) {
        sendPrices(prices, currency)
        editing = null
        editorClosing = false
        settingsOpen = false
        moneyOpen = false
        currenciesOpen = false
        guideOpen = false
        cardStyleOpen = false
        proOpen = false
        cameraFromTile = false
    }
    if (cameraFromTile) {
        LaunchedEffect(Unit) { vm.markCameraUsed() }
        Dialog(
            onDismissRequest = { cameraFromTile = false },
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
        ) {
            val view = LocalView.current
            SideEffect {
                (view.parent as? DialogWindowProvider)?.window?.let { window ->
                    window.setDimAmount(0f)
                    WindowCompat.getInsetsController(window, view).apply {
                        isAppearanceLightStatusBars = false
                        isAppearanceLightNavigationBars = false
                    }
                }
            }
            AdaptiveFrameRate {
                CameraScreen(
                    wallet = state.wallet.copy(selectedId = state.selectedCard?.id),
                    quote = state.quote,
                    embedded = state.cameraEmbedded,
                    onEmbeddedChange = vm::setCameraEmbedded,
                    onSelectCard = vm::selectCard,
                    onToCalculator = { prices, currency ->
                        if (editing == null) useTilePrices(prices, currency)
                        else when (editorExitCheck[0]?.invoke()) {
                            false -> useTilePrices(prices, currency)
                            true -> cameraPricesToConfirm = prices to currency
                            null -> Unit
                        }
                    },
                    onBack = { cameraFromTile = false },
                )
            }
        }
    }
    cameraPricesToConfirm?.let { (prices, currency) ->
        AlertDialog(
            onDismissRequest = { cameraPricesToConfirm = null },
            text = { Text(stringResource(R.string.editor_exit_confirm)) },
            confirmButton = {
                TextButton(onClick = {
                    cameraPricesToConfirm = null
                    useTilePrices(prices, currency)
                }) {
                    Text(stringResource(R.string.editor_exit))
                }
            },
            dismissButton = {
                TextButton(onClick = { cameraPricesToConfirm = null }) { Text(stringResource(R.string.editor_stay)) }
            },
        )
    }
    if (navigation.currentState != navigation.targetState || navigation.isRunning) {
        BackHandler { }
        Box(Modifier.fillMaxSize().pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
            }
        })
    }
    } // root Box
    } // SharedTransitionLayout
    } // CardFlight
    if (canShowPurchaseSheet && purchaseAlertSheetCurrency == spendCode && purchaseAlerts.isNotEmpty()) {
        PurchaseAlertsSheet(
            alerts = purchaseAlerts,
            onDismiss = { purchaseAlertSheetCurrency = null },
            onAddPurchase = { alert ->
                purchaseAlertSheetCurrency = null
                editing = Editing(alert.card, isNew = false, fromMain = true, addPurchase = alert.purchase.spend)
            },
        )
    }
}

/** Круг с центром [center] и радиусом [radius] — форма раскрытия камеры. */
private class CircleReveal(private val center: Offset, private val radius: Float) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline =
        Outline.Generic(Path().apply { addOval(Rect(center, radius)) })
}

/** Камера начинает раскрываться с круга размером с палец. */
private val START_RADIUS = 24.dp

/** Через сколько после изменения кошелька обновить виджет (кошелёк к этому времени сохранён). */
