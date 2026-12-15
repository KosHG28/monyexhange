package app.dirhamrub.ui.main

import app.dirhamrub.domain.wallet.withAppearance

import app.dirhamrub.domain.AppIcon
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.dirhamrub.data.NetworkRateSources
import app.dirhamrub.data.RateSources
import app.dirhamrub.data.StoredState
import app.dirhamrub.data.recoverable
import app.dirhamrub.data.CbrClient
import app.dirhamrub.data.GuideClient
import app.dirhamrub.data.NetworkState
import app.dirhamrub.data.UnionPayClient
import app.dirhamrub.data.WalletRepository
import app.dirhamrub.data.ratesDataStore
import app.dirhamrub.data.settingsDataStore
import app.dirhamrub.data.unionPayDataStore
import app.dirhamrub.domain.AppSettings
import app.dirhamrub.domain.ProPromo
import app.dirhamrub.domain.Expression
import app.dirhamrub.domain.InputLimit
import app.dirhamrub.domain.Key
import app.dirhamrub.domain.Line
import app.dirhamrub.domain.MC
import app.dirhamrub.domain.MotionMode
import app.dirhamrub.domain.Numbers
import app.dirhamrub.domain.RatesPolicy
import app.dirhamrub.domain.RatesPolicy.Trigger
import app.dirhamrub.domain.RatesUpdate
import app.dirhamrub.domain.Rounding
import app.dirhamrub.domain.ThemeMode
import app.dirhamrub.domain.wallet.BankCard
import app.dirhamrub.domain.wallet.CardMaterial
import app.dirhamrub.domain.wallet.CardQuote
import app.dirhamrub.domain.wallet.CountryGuideParser
import app.dirhamrub.domain.wallet.CountryGuides
import app.dirhamrub.domain.wallet.Currency
import app.dirhamrub.domain.wallet.InputSnapshot
import app.dirhamrub.domain.wallet.OfficialRates
import app.dirhamrub.domain.price.CameraQuotes
import app.dirhamrub.domain.wallet.QuoteCache
import app.dirhamrub.domain.wallet.RateEngine
import app.dirhamrub.domain.wallet.ReceiptAge
import app.dirhamrub.domain.wallet.UnionPayRates
import app.dirhamrub.domain.wallet.Wallet
import app.dirhamrub.domain.wallet.WalletQuote
import java.math.BigDecimal
import java.io.IOException
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Одна сумма в трёх валютах: трат, итоговой и выбранной карты (null — курса нет). */
data class Totals(val spend: BigDecimal, val home: BigDecimal?, val card: BigDecimal?) {
    fun of(line: Line): BigDecimal? = when (line) {
        Line.SPEND -> spend
        Line.HOME -> home
        Line.CARD -> card
    }
}

data class MainUiState(
    /** Сохранённое состояние уже прочитано из DataStore. */
    val loaded: Boolean = false,
    val wallet: Wallet = Wallet(),
    val official: OfficialRates? = null,
    /** Курсы ЦБ неделю назад — для стрелки «за неделю». */
    val officialWeekAgo: OfficialRates? = null,
    val ratesLoading: Boolean = false,
    val archiveLoading: Boolean = false,
    val ratesFailed: Boolean = false,
    val purchaseAlertCheckComplete: Boolean = false,
    val active: Line = Line.SPEND,
    val expression: Expression = Expression(),
    val inputLimit: InputLimit? = null,
    val inputSnapshot: InputSnapshot? = null,
    val pendingConversion: InputSnapshot? = null,
    /** Страна сети, для которой подсказку о валюте уже приняли или закрыли. */
    val countryHandled: String? = null,
    val onboardingDone: Boolean = true,
    /** Камера вписывает суммы в ценники (иначе — плашки над ценами). */
    val cameraEmbedded: Boolean = true,
    /** Курсы ЦБ на даты чеков. */
    val ratesHistory: Map<LocalDate, OfficialRates> = emptyMap(),
    val cameraUsed: Boolean = false,
    val tileOffered: Boolean = true,
    /** Курсы UnionPay: карты UnionPay и справочный курс валют, которых нет у ЦБ. */
    val unionPay: UnionPayRates? = null,
    val previousUnionPay: UnionPayRates? = null,
    val unionPayWeekAgo: UnionPayRates? = null,
    val settings: AppSettings = AppSettings(),
    /** Когда скачаны курсы ЦБ (мс, 0 — никогда) и откуда — для настроек. */
    val officialFetchedAt: Long = 0L,
    val officialSource: String? = null,
    val unionPayFetchedAt: Long = 0L,
    val unionPayLoading: Boolean = false,
    val unionPayFailed: Boolean = false,
    /** Справочник «Чем платить в стране»: встроенный или скачанный, что свежее. */
    val guides: CountryGuides? = null,
    val pricing: QuoteCache = QuoteCache(),
) {
    /** Справочные курсы: ЦБ, а валюты без ЦБ — по UnionPay к доллару и ЦБ доллара (они в [OfficialRates.derived]). */
    val reference: OfficialRates? by lazy { pricing.reference(official, unionPay) }

    val ratesRefreshing: Boolean get() = ratesLoading || unionPayLoading || archiveLoading

    val quote: WalletQuote by lazy { pricing.quote(wallet, reference, unionPay, ratesHistory) }
    val cameraQuotes: CameraQuotes by lazy { CameraQuotes(wallet, reference, unionPay, ratesHistory, pricing) }
    /** Чем считаем: выбранный вручную способ, а без ручного выбора — самый выгодный ([Wallet.pick]). */
    val selectedCard: BankCard? by lazy { wallet.pick(quote.best?.card?.id) }
    val selectedQuote: CardQuote? by lazy { quote.of(selectedCard?.id) }

    /** Курс для расчёта: выбранная карта, а без карт — курс ЦБ. */
    val homePerUnit: BigDecimal? get() = selectedQuote?.homePerUnit ?: quote.official
    val cardPerUnit: BigDecimal? get() = selectedQuote?.cardPerUnit?.takeIf { it.signum() > 0 }

    /** Строка валюты карты нужна, только если она отличается от валют трат и итога. */
    val showCardLine: Boolean
        get() = cardPerUnit != null && selectedCard!!.currency != wallet.spend && selectedCard!!.currency != wallet.home

    val displaySpend: BigDecimal?
        get() = totals.spend.takeUnless { active == Line.HOME && homePerUnit == null }

    val totals: Totals by lazy {
        val v = expression.value
        val card = selectedQuote
        val hp = card?.homePerUnit ?: quote.official
        val cp = card?.cardPerUnit?.takeIf { it.signum() > 0 }
        val spend = when (active) {
            Line.SPEND -> v
            Line.HOME -> hp?.let { divideOrZero(v, it) } ?: BigDecimal.ZERO
            Line.CARD -> cp?.let { divideOrZero(v, it) } ?: BigDecimal.ZERO
        }
        Totals(
            spend = spend,
            home = if (active == Line.HOME) v else hp?.let { spend.multiply(it, MC) },
            card = if (active == Line.CARD) v else cp?.let { spend.multiply(it, MC) },
        )
    }

    val inputCurrency: Currency get() = if (active == Line.HOME) wallet.home else wallet.spend
    val fractionDigits: Int get() = inputCurrency.digits.coerceAtLeast(2)

    /** Текст активной строки: набираемое число или итог выражения «22 + 15,5». */
    val activeText: String
        get() = when {
            expression.isEmpty -> "0"
            expression.isCompound -> if (fractionDigits > 2) Numbers.groupInput(Numbers.plain(expression.value, fractionDigits)) else Numbers.money(expression.value)
            expression.fresh && expression.terms.last().length > 16 ->
                Numbers.groupInput(Numbers.plain(expression.value, fractionDigits))
            else -> expression.currentTerm()
        }
}

class MainViewModel(
    private val repository: WalletRepository,
    /** Встроенный справочник стран (`assets/countries.txt`). */
    private val bundledGuide: () -> String? = { null },
    /** Сеть сейчас безлимитная (Wi-Fi, Ethernet) — для «только по Wi-Fi». */
    private val unmetered: () -> Boolean = { true },
    private val guideDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val calculationDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val sources: RateSources = NetworkRateSources,
) : ViewModel() {
    private val _state = MutableStateFlow(MainUiState())
    val state: StateFlow<MainUiState> = _state.asStateFlow()
    val navigation = _state.distinctUntilChanged(::sameNavigationState)
        .stateIn(viewModelScope, SharingStarted.Eagerly, _state.value)
    val settings = _state.map { it.settings }.distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, _state.value.settings)
    internal val widgetUpdates = repository.widgetUpdates
    internal suspend fun confirmedWalletIds() = repository.confirmedWalletIds()
    private val _storageErrors = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val storageErrors = _storageErrors.asSharedFlow()
    private val sessionWrites = Mutex()
    private val settingsWrites = Mutex()
    private var persistedSettings = AppSettings()
    private var localGuideJob: Job? = null
    private var marketRestored = false
    private val historyLoading = HashSet<LocalDate>()
    private val historyWrites = Mutex()
    private val archiveRequests = HashMap<LocalDate, Deferred<OfficialRates?>>()
    private val archiveMisses = HashMap<LocalDate, Long>()
    private var purchaseAlertCheck: Job? = null

    init {
        viewModelScope.launch {
            val stored = repository.load {
                withContext(Dispatchers.Main.immediate) {
                    startSession(MainUiState(loaded = true, onboardingDone = false, tileOffered = false))
                }
            }
            if (_state.value.loaded) {
                val emptyMarket = MainUiState()
                if (emptyMarket.withStoredMarket(stored) != emptyMarket) {
                    publishMarket { it.withStoredMarket(stored) }
                }
            } else {
                persistedSettings = stored.settings
                val session = MainUiState(
                    loaded = true,
                    wallet = stored.wallet,
                    active = stored.active,
                    expression = stored.expression,
                    inputSnapshot = stored.inputSnapshot,
                    pendingConversion = stored.pendingConversion,
                    countryHandled = stored.countryHandled,
                    onboardingDone = stored.onboardingDone || stored.wallet.cards.isNotEmpty(),
                    cameraEmbedded = stored.cameraEmbedded,
                    cameraUsed = stored.cameraUsed,
                    tileOffered = stored.tileOffered,
                    settings = stored.settings,
                ).withStoredMarket(stored).migrateCardInput().let { restored ->
                    val wallet = if (stored.selectionAuto) restored.wallet else restored.wallet.copy(selectedId = null)
                    restored.copy(wallet = wallet).resolvePendingConversion()
                }
                startSession(session)
            }
            marketRestored = true
            // Справочник не задерживает готовый калькулятор; завершение меняет только guides.
            localGuideJob = viewModelScope.launch {
                val guides = loadGuides(stored.guideText)
                _state.update { it.withLoadedGuides(guides) }
            }
            if (!tryStorage {
                    if (stored.active == Line.CARD || !stored.selectionAuto && stored.wallet.selectedId != null) {
                        sessionWrites.withLock { writeSession(_state.value) }
                    }
                    if (stored.hasLegacyExchangers) repository.dropLegacy()
                }) _storageErrors.tryEmit(Unit)
            refresh(Trigger.LAUNCH)
        }
    }

    private fun startSession(state: MainUiState) {
        _state.value = state
        // Start observing the visible wallet before input can change it.
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            _state.map { it.wallet }.distinctUntilChanged().drop(1).collect {
                sessionWrites.withLock { writeSession(_state.value) }
            }
        }
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            _state.map { listOf(it.active, it.expression, it.inputSnapshot, it.pendingConversion) }
                .distinctUntilChanged().drop(1).collectLatest {
                    delay(SAVE_DELAY_MS)
                    sessionWrites.withLock {
                        val latest = _state.value
                        if (!tryStorage { repository.saveInput(latest.active, latest.expression, latest.inputSnapshot, latest.pendingConversion) }) {
                            _storageErrors.tryEmit(Unit)
                        }
                    }
                }
        }
    }

    /** Приложение ушло с экрана: дописываем то, что ждало своей задержки (последние нажатия). */
    fun flush() {
        // Capture after dispatch: a queued pause must not persist an older expression over newer input.
        viewModelScope.launch {
            withContext(NonCancellable) {
                sessionWrites.withLock {
                    val latest = _state.value
                    if (latest.loaded) writeSession(latest)
                }
            }
        }
    }

    private suspend fun tryStorage(write: suspend () -> Unit): Boolean = try {
        write()
        true
    } catch (_: IOException) {
        false
    }

    private suspend fun writeSession(latest: MainUiState, notify: Boolean = true): Boolean {
        val saved = tryStorage {
            repository.saveSession(latest.wallet, latest.active, latest.expression, latest.inputSnapshot, latest.pendingConversion, latest.onboardingDone, selectionAuto = true)
        }
        if (!saved && notify) _storageErrors.tryEmit(Unit)
        return saved
    }

    fun press(key: Key) = _state.update { state ->
        val limit = state.expression.limitFor(key, state.fractionDigits)
        val next = state.expression.press(key, state.fractionDigits)
        if (next == state.expression && limit == null && key != Key.Clear) state
        else state.copy(
            expression = next,
            inputLimit = limit,
            inputSnapshot = if (limit == null) null else state.inputSnapshot,
            pendingConversion = if (limit == null) null else state.pendingConversion,
        )
    }

    /** Коснулись поля «цена» ([Line.SPEND]) или «стоит вам» ([Line.HOME]): вводим в нём, сумма не меняется. */
    fun setActive(line: Line) = _state.update { s ->
        if (s.active == line || line == Line.CARD || s.homePerUnit == null) return@update s
        val original = s.reversibleInput()
        if (original?.line == line) {
            s.copy(active = line, expression = original.expression, inputSnapshot = null, inputLimit = null)
        } else {
            s.copy(
                active = line,
                expression = Expression.of(s.totals.of(line) ?: BigDecimal.ZERO),
                inputSnapshot = InputSnapshot(s.inputCurrency, s.active, s.expression, s.totals.home),
                inputLimit = null,
            )
        }
    }

    /** Коснулись плитки способа: выбрать его; лучший — снова автовыбор ([Wallet.choose]). */
    fun selectCard(id: String) = _state.update { s ->
        val next = s.wallet.choose(id, s.quote.best?.card?.id)
        if (next == s.wallet) s else s.copy(wallet = next).resolvePendingConversion()
    }

    fun selectCameraCard(id: String, bestId: String?) = _state.update { s ->
        val next = s.wallet.choose(id, bestId)
        if (next == s.wallet) s else s.copy(wallet = next).resolvePendingConversion()
    }

    /**
     * Другая валюта трат: сохраняем сумму в итоговой валюте и пересчитываем в новую валюту. [place] — страна,
     * если её выбрали в списке стран (та же валюта, другая страна — меняется только шапка).
     */
    fun setSpend(currency: Currency, place: String? = null) {
        val changed = _state.value.wallet.spend != currency
        _state.update { s ->
            if (s.wallet.spend == currency) return@update s.copy(wallet = s.wallet.withSpend(currency, place))
            val source = s.pendingConversion ?: s.reversibleInput()
                ?: InputSnapshot(s.inputCurrency, s.active, s.expression, s.totals.home)
            val next = s.copy(
                wallet = s.wallet.withSpend(currency, place), active = Line.SPEND,
                inputSnapshot = null, inputLimit = null,
            )
            when {
                source.line == Line.SPEND && source.currency == currency ->
                    next.copy(expression = source.expression, pendingConversion = null)
                source.expression.isEmpty -> next.copy(expression = Expression(), pendingConversion = null)
                next.homePerUnit != null && source.homeAmount != null -> next.copy(
                    expression = Expression.of(divideOrZero(source.homeAmount, next.homePerUnit!!)),
                    pendingConversion = null,
                )
                else -> next.copy(expression = Expression(), pendingConversion = source).resolvePendingConversion()
            }
        }
        if (changed) checkPurchaseAlerts()
    }

    /** Другая итоговая валюта: сумма в валюте трат остаётся. */
    fun setHome(currency: Currency) {
        val changed = _state.value.wallet.home != currency
        _state.update { s ->
            if (s.wallet.home == currency) s
            else {
                val original = s.reversibleInput()?.takeIf { it.line == Line.SPEND }?.expression
                val expression = if (s.active == Line.SPEND) s.expression else original ?: Expression.of(s.totals.spend)
                val pending = s.pendingConversion?.copy(homeAmount = null)
                    ?: if (s.active == Line.HOME && s.homePerUnit == null && !s.expression.isEmpty) {
                        InputSnapshot(s.wallet.home, Line.HOME, s.expression, null)
                    } else null
                s.copy(
                    wallet = s.wallet.copy(home = currency), active = Line.SPEND, expression = expression,
                    inputSnapshot = null, inputLimit = null,
                    pendingConversion = pending,
                ).resolvePendingConversion()
            }
        }
        if (changed) checkPurchaseAlerts()
    }

    /** Быстрая сумма в валюте трат: после «+» подставляется в выражение, иначе заменяет его. */
    fun putAmount(amount: BigDecimal) = _state.update { s ->
        val expression = if (s.active == Line.SPEND) s.expression.putAmount(amount) else Expression.of(amount)
        s.copy(active = Line.SPEND, expression = expression, inputSnapshot = null, inputLimit = null, pendingConversion = null)
    }

    /** Цены из камеры: одна — заменяет сумму, несколько — становятся выражением «a + b + c». */
    fun putItems(items: List<BigDecimal>) = _state.update { s ->
        if (items.isEmpty()) return@update s
        val expression = Expression.fromItems(items)
        s.copy(active = Line.SPEND, expression = expression, inputSnapshot = null, inputLimit = null, pendingConversion = null)
    }

    /** Подсказка «вы в другой стране»: [accept] — переключить валюту трат; больше для этой страны не показываем. */
    fun handleCountry(iso: String, accept: Currency?) {
        if (accept != null) setSpend(accept, iso)
        _state.update { it.copy(countryHandled = iso) }
        savePreference { repository.saveCountryHandled(iso) }
    }

    suspend fun saveCard(card: BankCard): Boolean = commitWallet { s ->
        val current = s.wallet.cards.firstOrNull { it.id == card.id }
        val rebased = if (current == null) card else card.copy(
            style = current.style, customColor = current.customColor, material = current.material,
        )
        s.copy(wallet = s.wallet.upsert(rebased, s.reference)).resolvePendingConversion()
    }.also { if (it) checkPurchaseAlerts() }

    suspend fun deleteCard(id: String): Boolean = commitWallet { s ->
        val wallet = s.wallet.remove(id, s.reference)
        s.copy(wallet = wallet).resolvePendingConversion()
    }

    private suspend fun commitWallet(change: (MainUiState) -> MainUiState): Boolean = sessionWrites.withLock {
        val before = _state.value
        val saved = change(before)
        if (!writeSession(saved, notify = false)) return@withLock false
        _state.update { current -> if (current === before) saved else change(current) }
        true
    }

    fun reorderPaymentWays(ids: List<String>) = _state.update { s ->
        s.copy(wallet = s.wallet.reorderPayments(ids))
    }

    fun reorderWallet(ids: List<String>) = _state.update { s ->
        s.copy(wallet = s.wallet.reorderPayments(ids, entireWallet = true))
    }

    /** Пустая карта для редактора: валюта трат по умолчанию — первая, которой ещё нет среди карт. */
    fun newCard(): BankCard {
        val w = _state.value.wallet
        val currency = listOf(w.spend, w.home).firstOrNull { c -> w.cards.none { it.currency == c } } ?: w.spend
        return BankCard(id = UUID.randomUUID().toString(), name = "", currency = currency, style = w.nextStyle())
    }

    /** Кнопка «Обновить» (строка ЦБ, настройки): курсы ЦБ и UnionPay скачиваются всегда. */
    fun refreshRates() = refresh(Trigger.BUTTON)

    /** Prepare expensive rates off-main; CAS retries against fresh input instead of replacing it. */
    private suspend fun publishMarket(change: (MainUiState) -> MainUiState) {
        while (true) {
            val before = _state.value
            val prepared = withContext(calculationDispatcher) {
                val changed = change(before).resolvePendingConversion()
                changed.quote
                changed
            }
            if (_state.compareAndSet(before, prepared)) return
        }
    }

    /** Вернулись в приложение: курсы старше 6 часов — скачиваем, если так в настройках. */
    fun onResume() {
        if (marketRestored) refresh(Trigger.RESUME)
    }

    /** Курсы ЦБ и UnionPay — по настройке «Обновлять курсы» ([RatesPolicy]). */
    private fun refresh(trigger: Trigger) {
        val s = _state.value
        // «Только по Wi-Fi»: по мобильной сети сами не ходим, кнопкой — всегда.
        if (!RatesPolicy.network(trigger, s.settings.wifiOnly, unmetered())) {
            _state.update { it.copy(purchaseAlertCheckComplete = true) }
            return
        }
        val manual = trigger == Trigger.BUTTON
        if (manual && s.ratesRefreshing) return
        val now = System.currentTimeMillis()
        val update = s.settings.ratesUpdate
        val upAt = if (s.unionPay == null) 0L else s.unionPayFetchedAt
        val unionPayJob = if (RatesPolicy.due(update, trigger, upAt, now)) refreshUnionPay() else null
        if (s.ratesLoading) return
        val cbrAt = if (s.official == null) 0L else s.officialFetchedAt
        if (!RatesPolicy.due(update, trigger, cbrAt, now)) {
            if (RatesPolicy.auto(update)) refreshOfficialPrevious(automatic = true)
            checkPurchaseAlerts()
            return
        }
        _state.update { it.copy(ratesLoading = true, ratesFailed = false) }
        refreshGuide()
        viewModelScope.launch {
            try {
                val incoming = sources.official(_state.value.official?.date)
                val cached = _state.value.official
                val fetched = incoming?.takeUnless { cached != null && it.rates.date.isBefore(cached.date) }
                val at = System.currentTimeMillis()
                val rates = fetched?.let { repository.saveOfficial(it.rates.withCachedPrevious(cached), at, it.source) }
                publishMarket {
                    it.copy(
                        official = rates?.withCachedPrevious(it.official) ?: it.official,
                        officialFetchedAt = if (fetched != null) at else it.officialFetchedAt,
                        officialSource = fetched?.source ?: it.officialSource,
                        ratesLoading = false,
                        ratesFailed = fetched == null,
                    )
                }
            } catch (cancelled: CancellationException) { throw cancelled
            } catch (_: Exception) {
                _state.update { it.copy(ratesFailed = true) }
            } finally { _state.update { it.copy(ratesLoading = false) } }
            if (manual) {
                _state.update { it.copy(archiveLoading = true) }
                try {
                    listOfNotNull(
                        refreshOfficialPrevious(),
                        refreshWeekAgo(),
                        refreshReceiptRates(),
                        launch {
                            unionPayJob?.join()
                            refreshUnionPayWeekAgo()?.join()
                        },
                    ).joinAll()
                } finally {
                    _state.update { it.copy(archiveLoading = false, purchaseAlertCheckComplete = true) }
                }
            } else {
                if (RatesPolicy.auto(update) && RatesPolicy.network(Trigger.RESUME, _state.value.settings.wifiOnly, unmetered())) {
                    refreshOfficialPrevious(automatic = true)
                }
                checkPurchaseAlerts()
            }
        }
    }

    private var previousLoading = false

    private fun refreshOfficialPrevious(automatic: Boolean = false): Job? {
        val state = _state.value
        val current = state.official ?: return null
        val (home, spend) = state.wallet.let { it.home to it.spend }
        if (previousLoading || spend == home || current.cross(spend, home) == null ||
            current.previousOn(current.date.minusDays(1))?.cross(spend, home) != null) return null
        previousLoading = true
        return viewModelScope.launch {
            try {
                val previous = archiveOn(current.date.minusDays(1), automatic)
                    ?.takeIf { it.date.isBefore(current.date) } ?: return@launch
                repository.saveOfficialPrevious(current.date, previous.rubPerUnit)
                publishMarket { latest ->
                    val table = latest.official
                    if (table?.date == current.date) {
                        latest.copy(official = table.copy(previousRubPerUnit = previous.rubPerUnit + table.previousRubPerUnit))
                    } else latest
                }
            } catch (cancelled: CancellationException) { throw cancelled
            } catch (_: Exception) { /* The trend stays hidden when yesterday's table is unavailable. */
            } finally {
                previousLoading = false
            }
        }
    }

    /** Встроенный справочник и сохранённый скачанный — что свежее (разбор — не на главном потоке). */
    private suspend fun loadGuides(saved: String?): CountryGuides? = withContext(guideDispatcher) {
        val bundled = recoverable { bundledGuide() }?.let(CountryGuideParser::parse)
        val downloaded = saved?.let(CountryGuideParser::parse)
        bundled?.newer(downloaded) ?: downloaded
    }

    private var guideLoading = false

    /** Справочник из репозитория: сохраняем, только если он свежее того, что уже есть. */
    private fun refreshGuide() {
        if (guideLoading) return
        guideLoading = true
        viewModelScope.launch {
            try {
                val fetched = sources.guide()
                // Дожидается только обновление справочника: иначе старый сетевой ответ может
                // затереть свежую сохранённую копию до окончания её фонового разбора.
                localGuideJob?.join()
                val have = _state.value.guides
                if (fetched != null && (have == null || have.newer(fetched.second) === fetched.second)) {
                    repository.saveGuide(fetched.first)
                    _state.update { it.withLoadedGuides(fetched.second) }
                }
            } catch (cancelled: CancellationException) { throw cancelled
            } catch (_: Exception) { /* Keep the validated local guide. */
            } finally { guideLoading = false }
        }
    }

    private fun refreshUnionPay(): Job? {
        if (_state.value.unionPayLoading) return null
        _state.update { it.copy(unionPayLoading = true, unionPayFailed = false) }
        return viewModelScope.launch {
            try {
                val rates = sources.unionPay()
                val current = _state.value
                val cached = current.unionPay
                if (rates != null && (cached == null || !rates.date.isBefore(cached.date))) {
                    val previous = when (cached?.date) {
                        rates.date -> current.previousUnionPay
                        rates.date.minusDays(1) -> cached.copy(rates = cached.rates.filterKeys { it == Currency.USD })
                        else -> null
                    }
                    val at = System.currentTimeMillis()
                    repository.saveUnionPay(rates, at, previous)
                    publishMarket { it.copy(unionPay = rates, previousUnionPay = previous, unionPayFetchedAt = at) }
                } else {
                    _state.update { it.copy(unionPayFailed = true) }
                }
            } catch (cancelled: CancellationException) { throw cancelled
            } catch (_: Exception) {
                _state.update { it.copy(unionPayFailed = true) }
            } finally { _state.update { it.copy(unionPayLoading = false) } }
        }
    }

    /** Настройки сохраняются сразу. */
    private fun updateSettings(transform: (AppSettings) -> AppSettings) {
        val before = _state.value.settings
        val next = transform(before)
        if (next == before) return
        _state.update { it.copy(settings = next) }
        viewModelScope.launch {
            settingsWrites.withLock {
                if (_state.value.settings != next) return@withLock
                if (tryStorage { repository.saveSettings(next) }) {
                    persistedSettings = next
                } else {
                    _state.update { if (it.settings == next) it.copy(settings = persistedSettings) else it }
                    _storageErrors.tryEmit(Unit)
                }
            }
        }
    }

    fun setRatesUpdate(value: RatesUpdate) = updateSettings { it.copy(ratesUpdate = value) }
    fun setTheme(value: ThemeMode) = updateSettings { it.copy(theme = value) }
    fun setMotion(value: MotionMode) = updateSettings { it.copy(motion = value) }
    fun setWifiOnly(value: Boolean) = updateSettings { it.copy(wifiOnly = value) }
    fun setRounding(value: Rounding) = updateSettings { it.copy(rounding = value) }
    fun setKeyHaptics(value: Boolean) = updateSettings { it.copy(keyHaptics = value) }

    fun setPureBlack(value: Boolean) = updateSettings { it.copy(pureBlack = value && it.pro) }

    /** Only appearance changes; newer receipts and current selection remain intact. */
    suspend fun setCardAppearance(id: String, style: Int, customColor: Int?, material: CardMaterial): Boolean {
        if (!_state.value.settings.pro) return false
        return commitWallet { it.copy(wallet = it.wallet.withAppearance(id, style, customColor, material)) }
    }

    /** Проверка кода — до сохранения; состояние Pro переживает перезапуск через WalletRepository. */
    fun activatePro(code: String): Boolean {
        if (!ProPromo.accepts(code)) return false
        updateSettings { ProPromo.activate(it, code) }
        return true
    }

    fun setDynamicColor(value: Boolean) = updateSettings { it.copy(dynamicColor = value) }

    fun setAppIcon(value: AppIcon) = updateSettings { it.copy(appIcon = if (it.pro) value else AppIcon.CLASSIC) }

    /** «Показать знакомство снова». */
    fun restartOnboarding() {
        _state.update { it.copy(onboardingDone = false) }
        viewModelScope.launch { sessionWrites.withLock { writeSession(_state.value) } }
    }

    private fun checkPurchaseAlerts() {
        val s = _state.value
        val settings = s.settings
        val fetch = if (RatesPolicy.auto(settings.ratesUpdate) && RatesPolicy.network(Trigger.RESUME, settings.wifiOnly, unmetered())) {
            refreshReceiptRates(purchasesOnly = true)
        } else null
        if (s.purchaseAlertCheckComplete || purchaseAlertCheck?.isActive == true) return
        purchaseAlertCheck = viewModelScope.launch {
            if (fetch != null) withTimeoutOrNull(PURCHASE_ALERT_WAIT_MS) { fetch.join() }
            _state.update { it.copy(purchaseAlertCheckComplete = true) }
        }
    }

    private suspend fun archiveOn(day: LocalDate, automatic: Boolean = false): OfficialRates? {
        _state.value.ratesHistory[day]?.let { return it }
        archiveRequests[day]?.let { return it.await() }
        val now = System.nanoTime()
        archiveMisses.values.removeAll { now - it >= ARCHIVE_RETRY_NS }
        if (automatic && day in archiveMisses) return null
        val request = viewModelScope.async(start = CoroutineStart.LAZY) {
            try {
                val result = try {
                    sources.onDate(day)
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { null }
                if (result == null) archiveMisses[day] = System.nanoTime()
                else archiveMisses.remove(day)
                result
            } finally {
                archiveRequests.remove(day)
            }
        }
        archiveRequests[day] = request
        return request.await()
    }

    /** Load the exchange tables required by the current receipts. */
    private fun refreshReceiptRates(purchasesOnly: Boolean = false): Job? {
        val s = _state.value
        if (s.official == null) return null
        val relevant = if (purchasesOnly) purchaseAlertDates(s) else receiptDates(s)
        val missing = relevant.filter { it !in s.ratesHistory && it !in historyLoading }
        if (missing.isEmpty()) return null
        historyLoading += missing
        return viewModelScope.launch {
            try {
                for (batch in missing.chunked(HISTORY_BATCH)) {
                    var historyChanged = false
                    coroutineScope {
                        for (day in batch) launch {
                            val rates = archiveOn(day, automatic = purchasesOnly) ?: return@launch
                            historyWrites.withLock {
                                val previous = _state.value.ratesHistory
                                val needed = receiptDates(_state.value).toSet()
                                val history = (previous + (day to rates)).entries
                                    .sortedWith(compareByDescending<Map.Entry<LocalDate, OfficialRates>> { it.key in needed }
                                        .thenByDescending { it.key }).take(HISTORY_MAX)
                                    .associate { it.key to it.value }
                                if (history != previous) {
                                    publishMarket { it.copy(ratesHistory = history) }
                                    historyChanged = true
                                }
                            }
                        }
                    }
                    if (historyChanged) historyWrites.withLock {
                        if (!tryStorage { repository.saveRatesHistory(_state.value.ratesHistory) }) _storageErrors.tryEmit(Unit)
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled
            } catch (_: Exception) { /* Retry still-missing dates on the next refresh. */
            } finally { historyLoading.removeAll(missing) }
        }
    }

    private fun receiptDates(state: MainUiState): List<LocalDate> {
        val wallet = state.wallet
        val today = LocalDate.now()
        val stale = wallet.cards.mapNotNull {
            ReceiptAge.fundingDate(it, wallet.spend, wallet.home, today)
        }.distinct().sortedDescending()
        val purchases = wallet.cards.flatMap { card -> card.purchases.filter { it.isValid }.map { it.date } }
            .filter { it <= today }.distinct().sortedDescending()
        return (purchaseAlertDates(state) + stale + purchases).distinct().take(HISTORY_MAX)
    }

    private fun purchaseAlertDates(state: MainUiState): List<LocalDate> =
        state.official?.let { ReceiptAge.purchaseDates(state.wallet, it).take(HISTORY_MAX) }.orEmpty()

    private var unionPayWeekLoading = false

    private fun refreshUnionPayWeekAgo(): Job? {
        val current = _state.value
        val target = current.unionPay?.date?.minusDays(WEEK_DAYS) ?: return null
        // The second UnionPay download is useful only if the reference uses UnionPay.
        if (!current.quote.viaUnionPay || unionPayWeekLoading ||
            current.unionPayWeekAgo?.date?.let { it in target.minusDays(WEEK_SLACK_DAYS)..target } == true) return null
        unionPayWeekLoading = true
        return viewModelScope.launch {
            try {
                val archive = sources.unionPayOn(target)?.takeIf { it.date in target.minusDays(WEEK_SLACK_DAYS)..target }
                    ?: return@launch
                if (_state.value.unionPay?.date?.minusDays(WEEK_DAYS) == target) {
                    repository.saveUnionPayWeekAgo(archive)
                    _state.update { it.copy(unionPayWeekAgo = archive) }
                }
            } catch (cancelled: CancellationException) { throw cancelled
            } catch (_: Exception) { /* The current rate remains available. */
            } finally { unionPayWeekLoading = false }
        }
    }

    private var weekLoading = false

    /** Курсы неделю назад для стрелки тренда: качаем, только если их нет или они не за ту неделю. */
    private fun refreshWeekAgo(): Job? {
        val s = _state.value
        val official = s.official ?: return null
        val target = official.date.minusDays(WEEK_DAYS)
        val have = s.officialWeekAgo?.date
        val fits = have != null && !have.isBefore(target.minusDays(WEEK_SLACK_DAYS)) && !have.isAfter(target.plusDays(WEEK_SLACK_DAYS))
        if (weekLoading || fits) return null
        weekLoading = true
        return viewModelScope.launch {
            try {
                val rates = archiveOn(target)
                if (rates != null && _state.value.official?.date?.minusDays(WEEK_DAYS) == target) {
                    repository.saveOfficialWeekAgo(rates)
                    _state.update { if (it.official?.date?.minusDays(WEEK_DAYS) == target) it.copy(officialWeekAgo = rates) else it }
                }
            } catch (cancelled: CancellationException) { throw cancelled
            } catch (_: Exception) { /* Keep the previous reference. */
            } finally {
                weekLoading = false
                if (_state.value.official?.date?.minusDays(WEEK_DAYS) != target) refreshWeekAgo()
            }
        }
    }

    /** Камеру открыли — после неё можно предложить плитку «Ценник» в шторке. */
    fun markCameraUsed() {
        if (_state.value.cameraUsed) return
        _state.update { it.copy(cameraUsed = true) }
        savePreference { repository.saveCameraUsed() }
    }

    /** Плитку предложили (добавили или отказались) — больше не спрашиваем. */
    fun markTileOffered() {
        _state.update { it.copy(tileOffered = true) }
        savePreference { repository.saveTileOffered() }
    }

    fun setCameraEmbedded(value: Boolean) {
        _state.update { it.copy(cameraEmbedded = value) }
        savePreference { repository.saveCameraEmbedded(value) }
    }

    private fun savePreference(write: suspend () -> Unit) {
        viewModelScope.launch {
            if (!tryStorage(write)) _storageErrors.tryEmit(Unit)
        }
    }

    /** Знакомство пройдено: больше не показываем. */
    suspend fun finishOnboarding(card: BankCard? = null, spendAmount: BigDecimal? = null): Boolean =
        commitWallet { it.withCompletedOnboarding(card, spendAmount) }

    companion object {
        private const val SAVE_DELAY_MS = 300L
        private const val GUIDE_ASSET = "countries.txt"
        private const val WEEK_DAYS = 7L
        private const val WEEK_SLACK_DAYS = 3L
        private const val HISTORY_BATCH = 5
        private const val HISTORY_MAX = 30
        private const val PURCHASE_ALERT_WAIT_MS = 2_500L
        private const val ARCHIVE_RETRY_NS = 300_000_000_000L

        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val app = this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY]!!
                MainViewModel(
                    WalletRepository(app.settingsDataStore, app.unionPayDataStore, app.ratesDataStore),
                    bundledGuide = { app.assets.open(GUIDE_ASSET).use { String(it.readBytes(), Charsets.UTF_8) } },
                    unmetered = { NetworkState.unmetered(app) },
                )
            }
        }
    }
}

private fun MainUiState.migrateCardInput(): MainUiState {
    if (active != Line.CARD || expression.isEmpty) return if (active == Line.CARD) copy(active = Line.SPEND) else this
    val previous = selectedCard
    val rate = cardPerUnit
    return if (rate != null) copy(active = Line.SPEND, expression = Expression.of(divideOrZero(expression.value, rate)))
    else if (previous != null) copy(
        active = Line.SPEND, expression = Expression(), inputSnapshot = null,
        pendingConversion = InputSnapshot(previous.currency, Line.CARD, expression, null, previous.id),
    ) else copy(active = Line.SPEND, expression = Expression(), inputSnapshot = null,
        pendingConversion = InputSnapshot(wallet.spend, Line.CARD, expression, null))
}

private fun MainUiState.withStoredMarket(stored: StoredState): MainUiState = copy(
    official = stored.official,
    officialFetchedAt = stored.officialFetchedAt,
    officialWeekAgo = stored.officialWeekAgo,
    officialSource = stored.officialSource,
    ratesHistory = stored.ratesHistory,
    unionPay = stored.unionPay,
    unionPayFetchedAt = stored.unionPayFetchedAt,
    previousUnionPay = stored.previousUnionPay,
    unionPayWeekAgo = stored.unionPayWeekAgo,
)

private fun MainUiState.resolvePendingConversion(): MainUiState {
    val pending = pendingConversion ?: return this
    val rate = homePerUnit ?: return this
    val sourceValue = pending.homeAmount ?: when (pending.line) {
        Line.SPEND -> copy(wallet = wallet.withSpend(pending.currency)).homePerUnit
        Line.CARD -> {
            val card = wallet.cards.firstOrNull { it.id == pending.cardId } ?: return this
            RateEngine.cardToHome(card, wallet.home, reference, wallet.cards)?.first
        }
        Line.HOME -> if (pending.currency == wallet.home) BigDecimal.ONE else reference?.cross(pending.currency, wallet.home)
    }?.let { pending.expression.value.multiply(it, MC) } ?: return this
    return copy(
        active = Line.SPEND, expression = Expression.of(divideOrZero(sourceValue, rate)),
        pendingConversion = null, inputSnapshot = null, inputLimit = null,
    )
}

private fun MainUiState.reversibleInput(): InputSnapshot? {
    val original = inputSnapshot ?: return null
    val rate = homePerUnit ?: return null
    val expected = when (original.line) {
        Line.SPEND -> original.expression.value.multiply(rate, MC)
        Line.HOME -> divideOrZero(original.expression.value, rate)
        Line.CARD -> return null
    }
    return original.takeIf { expected.compareTo(expression.value) == 0 }
}

internal fun divideOrZero(value: BigDecimal, divisor: BigDecimal): BigDecimal =
    if (divisor.signum() == 0) BigDecimal.ZERO else value.divide(divisor, MC)

/** Два независимых источника могут завершиться в любом порядке, не откатывая справочник или ввод. */
internal fun MainUiState.withLoadedGuides(incoming: CountryGuides?): MainUiState =
    copy(guides = guides?.newer(incoming) ?: incoming)
