package app.dirhamrub.data

import app.dirhamrub.domain.AppIcon
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import app.dirhamrub.domain.AppSettings
import app.dirhamrub.domain.Expression
import app.dirhamrub.domain.Line
import app.dirhamrub.domain.MotionMode
import app.dirhamrub.domain.RatesUpdate
import app.dirhamrub.domain.Rounding
import app.dirhamrub.domain.ThemeMode
import app.dirhamrub.domain.wallet.InputSnapshot
import app.dirhamrub.domain.wallet.BankCard
import app.dirhamrub.domain.wallet.Currency
import app.dirhamrub.domain.wallet.ManualRate
import app.dirhamrub.domain.wallet.OfficialRates
import app.dirhamrub.domain.wallet.PurchaseReceipt
import app.dirhamrub.domain.wallet.TransferReceipt
import app.dirhamrub.domain.wallet.UnionPayRates
import app.dirhamrub.domain.wallet.Wallet
import app.dirhamrub.domain.wallet.WalletCodec
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import java.io.IOException
import java.math.BigDecimal
import java.time.LocalDate

val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(name = "settings")

/** Курсы UnionPay (~2400 пар) — отдельно от настроек: те переписываются при каждом нажатии клавиши. */
val Context.unionPayDataStore: DataStore<Preferences> by preferencesDataStore(name = "unionpay")

/** Курсы ЦБ (сегодня, неделю назад, на даты чеков) — отдельно: сохранение карты не переписывает их, и наоборот. */
val Context.ratesDataStore: DataStore<Preferences> by preferencesDataStore(name = "rates")

/** Всё, что переживает перезапуск приложения. */
data class StoredState(
    val wallet: Wallet,
    val official: OfficialRates?,
    /** Когда курсы ЦБ скачаны (мс), 0 — никогда. */
    val officialFetchedAt: Long,
    /** Курсы ЦБ неделю назад — для стрелки изменения. */
    val officialWeekAgo: OfficialRates?,
    val active: Line,
    val expression: Expression,
    val inputSnapshot: InputSnapshot?,
    val pendingConversion: InputSnapshot?,
    /** Страна сети, для которой подсказку «переключить валюту» уже показали (приняли или закрыли). */
    val countryHandled: String?,
    /** Знакомство с приложением пройдено (или пропущено). */
    val onboardingDone: Boolean,
    /** Камера вписывает суммы в ценники (иначе — плашки). */
    val cameraEmbedded: Boolean,
    /** Курсы ЦБ на даты чеков — чтобы заметить устаревший чек. */
    val ratesHistory: Map<LocalDate, OfficialRates>,
    /** Камерой уже пользовались — можно предложить плитку «Ценник». */
    val cameraUsed: Boolean,
    /** Плитку «Ценник» уже предлагали (добавили или отказались). */
    val tileOffered: Boolean,
    /** Курсы UnionPay — для карт UnionPay и справочного курса валют без ЦБ. */
    val unionPay: UnionPayRates?,
    val previousUnionPay: UnionPayRates?,
    val unionPayWeekAgo: UnionPayRates?,
    /** Когда курсы UnionPay скачаны (мс), 0 — никогда или со старым справочником валют. */
    val unionPayFetchedAt: Long,
    /** Откуда в последний раз пришли курсы ЦБ: «cbr.ru» или зеркало. */
    val officialSource: String?,
    /** Скачанный справочник «Чем платить» (текст файла), если он свежее встроенного. */
    val guideText: String?,
    /** Записанные курсы обменников. */
    /** Выбор способа оплаты уже переведён на «автовыбор лучшего» (переделка «конвертер»). */
    val selectionAuto: Boolean,
    val settings: AppSettings,
    val hasLegacyExchangers: Boolean,
)

internal data class StoredWidget(
    val wallet: Wallet, val official: OfficialRates?, val unionPay: UnionPayRates?,
    val history: Map<LocalDate, OfficialRates>, val rounding: Rounding,
)

private fun DataStore<Preferences>.retryingPreferences() = data.retryWhen { error, attempt ->
    if (error !is IOException) return@retryWhen false
    delay(1_000L * (attempt + 1).coerceAtMost(10L))
    true
}

/**
 * Хранит кошелёк (карты, чеки, валюты), курсы ЦБ, последнюю сумму и активную строку.
 * При первом запуске после обновления с «Дирхамов в рубли» (0.x) переносит две старые карты с чеками.
 */
class WalletRepository(
    private val store: DataStore<Preferences>,
    private val unionPayStore: DataStore<Preferences>,
    private val ratesStore: DataStore<Preferences>,
    private val decodeDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private val writes = Mutex()
    private var encodedWallet: Pair<Wallet, String>? = null

    /** Only committed preferences that affect a widget render. */
    internal val widgetUpdates = combine(
        store.retryingPreferences().map { Triple(it[WALLET], it[SET_PRO], it[SET_ROUNDING]) }.distinctUntilChanged(),
        ratesStore.retryingPreferences().map { it[OFFICIAL] to it[RATES_HISTORY] }.distinctUntilChanged(),
        unionPayStore.retryingPreferences().map { it[UNIONPAY] }.distinctUntilChanged(),
    ) { _, _, _ -> Unit }

    internal suspend fun loadWidget(): StoredWidget? = withContext(decodeDispatcher) {
        val preferences = store.data.first()
        if (preferences[SET_PRO] != true) return@withContext null
        val rates = ratesStore.data.first()
        val official = rates[OFFICIAL] ?: preferences[OFFICIAL]
        StoredWidget(
            WalletCodec.decode(preferences[WALLET]) ?: legacyWallet(preferences) ?: Wallet(),
            WalletCodec.decodeRates(official),
            WalletCodec.decodeUnionPay(unionPayStore.data.first()[UNIONPAY]),
            WalletCodec.decodeHistory(rates[RATES_HISTORY]),
            rounding(preferences),
        )
    }

    internal suspend fun confirmedWalletIds(): Set<String>? = withContext(decodeDispatcher) {
        val preferences = try {
            store.data.first()
        } catch (_: IOException) {
            return@withContext null
        }
        val raw = preferences[WALLET]
        val wallet = if (raw != null) WalletCodec.decode(raw) else legacyWallet(preferences) ?: Wallet()
        wallet?.cards?.mapTo(HashSet()) { it.id }
    }

    private suspend fun encodeWallet(wallet: Wallet): String {
        encodedWallet?.let { if (it.first == wallet) return it.second }
        return withContext(decodeDispatcher) { WalletCodec.encode(wallet) }.also { encodedWallet = wallet to it }
    }

    suspend fun load(): StoredState = load(onEmptySettings = {})

    /** Only a successful read of empty settings may show onboarding while rate caches are loading. */
    internal suspend fun load(onEmptySettings: suspend () -> Unit): StoredState = withContext(decodeDispatcher) {
        suspend fun DataStore<Preferences>.read() = data
            .catch { e -> if (e is IOException) emit(emptyPreferences()) else throw e }.first()
        val (p, r, u) = coroutineScope {
            val settings = async { store.retryingPreferences().first() }
            val rates = async { ratesStore.read() }
            val unionPay = async { unionPayStore.read() }
            val preferences = settings.await()
            if (preferences.asMap().isEmpty()) onEmptySettings()
            val beforeMigration = rates.await()
            val official = if (RATE_KEYS.any { it in preferences }) {
                migrateRates(preferences)
                ratesStore.read()
            } else beforeMigration
            Triple(preferences, official, unionPay.await())
        }
        val officialTable = WalletCodec.readTable(r[OFFICIAL])
        val weekTable = WalletCodec.readTable(r[OFFICIAL_WEEK])
        val historyTable = WalletCodec.readTable(r[RATES_HISTORY])
        val unionPayTable = WalletCodec.readTable(u[UNIONPAY])
        StoredState(
            wallet = WalletCodec.decode(p[WALLET]) ?: legacyWallet(p) ?: Wallet(),
            // Курсы, сохранённые со старым справочником валют, неполные (в 1.10 — только 14 валют):
            // показываем их, пока не скачаны свежие, но срок годности не учитываем — скачиваем сразу.
            official = WalletCodec.ratesFrom(officialTable),
            officialFetchedAt = if (WalletCodec.currentTable(officialTable)) r[OFFICIAL_AT] ?: 0L else 0L,
            officialWeekAgo = WalletCodec.ratesFrom(weekTable.takeIf(WalletCodec::currentTable)),
            active = when (p[ACTIVE]) {
                "RUB", "HOME" -> Line.HOME
                "CARD" -> Line.CARD
                else -> Line.SPEND
            },
            expression = Expression.parse(p[EXPRESSION]).let { expression ->
                expression.copy(
                    fresh = p[EXPRESSION_FRESH] ?: expression.fresh,
                    waitingAtLimit = p[EXPRESSION_LIMIT] == true && expression.terms.size >= Expression.MAX_TERMS,
                )
            },
            inputSnapshot = InputSnapshot.decode(p[INPUT_SNAPSHOT]),
            pendingConversion = InputSnapshot.decode(p[PENDING_CONVERSION]),
            countryHandled = p[COUNTRY_HANDLED],
            onboardingDone = p[ONBOARDING_DONE] ?: false,
            cameraEmbedded = p[CAMERA_EMBEDDED] ?: true,
            ratesHistory = WalletCodec.historyFrom(historyTable.takeIf(WalletCodec::currentTable)),
            cameraUsed = p[CAMERA_USED] ?: false,
            tileOffered = p[TILE_OFFERED] ?: false,
            unionPay = WalletCodec.unionPayFrom(unionPayTable),
            previousUnionPay = WalletCodec.decodeUnionPay(u[UNIONPAY_PREVIOUS]),
            unionPayWeekAgo = WalletCodec.unionPayFrom(WalletCodec.readTable(u[UNIONPAY_WEEK]).takeIf(WalletCodec::currentTable)),
            unionPayFetchedAt = if (WalletCodec.currentTable(unionPayTable)) u[UNIONPAY_AT] ?: 0L else 0L,
            officialSource = r[OFFICIAL_SOURCE],
            guideText = r[GUIDE],
            selectionAuto = p[SELECTION_AUTO] == true,
            hasLegacyExchangers = LEGACY_EXCHANGERS in p,
            settings = AppSettings(
                ratesUpdate = RatesUpdate.entries.firstOrNull { it.name == p[SET_RATES_UPDATE] } ?: RatesUpdate.EVERY_6H,
                theme = ThemeMode.entries.firstOrNull { it.name == p[SET_THEME] } ?: ThemeMode.SYSTEM,
                motion = MotionMode.entries.firstOrNull { it.name == p[SET_MOTION] } ?: MotionMode.SYSTEM,
                keyHaptics = p[SET_KEY_HAPTICS] ?: true,
                pureBlack = p[SET_PURE_BLACK] ?: false,
                pro = p[SET_PRO] ?: false,
                dynamicColor = p[SET_DYNAMIC_COLOR] ?: false,
                appIcon = (AppIcon.entries.firstOrNull { it.name == p[SET_APP_ICON] } ?: AppIcon.CLASSIC)
                    .let { if (it == AppIcon.DARK) AppIcon.GOLD else it },
                wifiOnly = p[SET_WIFI_ONLY] ?: false,
                rounding = rounding(p),
            ),
        )
    }

    private fun rounding(p: Preferences): Rounding =
        Rounding.entries.firstOrNull { it.name == p[SET_ROUNDING] } ?: Rounding.WHOLE

    suspend fun saveSettings(settings: AppSettings) {
        store.edit { p ->
            p[SET_RATES_UPDATE] = settings.ratesUpdate.name
            p[SET_THEME] = settings.theme.name
            p[SET_MOTION] = settings.motion.name
            p[SET_KEY_HAPTICS] = settings.keyHaptics
            p[SET_PURE_BLACK] = settings.pureBlack
            p[SET_PRO] = settings.pro
            p[SET_DYNAMIC_COLOR] = settings.dynamicColor
            p[SET_APP_ICON] = settings.appIcon.name
            p[SET_WIFI_ONLY] = settings.wifiOnly
            p[SET_ROUNDING] = settings.rounding.name
        }
    }

    suspend fun saveUnionPay(rates: UnionPayRates, fetchedAt: Long, previous: UnionPayRates? = null) {
        val (encoded, yesterday) = withContext(decodeDispatcher) {
            WalletCodec.encodeUnionPay(rates) to previous?.let(WalletCodec::encodeUnionPay)
        }
        unionPayStore.edit { p ->
            p[UNIONPAY] = encoded
            p[UNIONPAY_AT] = fetchedAt
            if (yesterday == null) p.remove(UNIONPAY_PREVIOUS) else p[UNIONPAY_PREVIOUS] = yesterday
        }
    }

    suspend fun saveUnionPayWeekAgo(rates: UnionPayRates) {
        val encoded = withContext(decodeDispatcher) { WalletCodec.encodeUnionPay(rates) }
        unionPayStore.edit { it[UNIONPAY_WEEK] = encoded }
    }

    suspend fun saveOfficialWeekAgo(rates: OfficialRates) {
        val encoded = withContext(decodeDispatcher) { WalletCodec.encodeRates(rates) }
        ratesStore.edit { p -> p[OFFICIAL_WEEK] = encoded }
    }

    suspend fun saveGuide(text: String) {
        ratesStore.edit { r -> r[GUIDE] = text }
    }

    /** Курсы обменников из версий до 1.28 (сравнение обменников убрано) — стереть. */
    suspend fun dropLegacy() {
        store.edit { p -> p.remove(LEGACY_EXCHANGERS) }
    }

    suspend fun saveCameraUsed() {
        store.edit { p -> p[CAMERA_USED] = true }
    }

    suspend fun saveTileOffered() {
        store.edit { p -> p[TILE_OFFERED] = true }
    }

    suspend fun saveRatesHistory(history: Map<LocalDate, OfficialRates>) {
        val encoded = withContext(decodeDispatcher) { WalletCodec.encodeHistory(history) }
        ratesStore.edit { p -> p[RATES_HISTORY] = encoded }
    }

    suspend fun saveCameraEmbedded(value: Boolean) {
        store.edit { p -> p[CAMERA_EMBEDDED] = value }
    }

    suspend fun saveCountryHandled(iso: String) {
        store.edit { p -> p[COUNTRY_HANDLED] = iso }
    }

    /** Карты, чеки и валюты: пишутся сразу при изменении — закрытое следом приложение их не теряет. */
    suspend fun saveWallet(wallet: Wallet) = writes.withLock {
        val encoded = encodeWallet(wallet)
        store.edit { p -> p[WALLET] = encoded }
    }

    /** Набираемая сумма и активная строка (меняются на каждом нажатии — пишутся с задержкой). */
    suspend fun saveInput(active: Line, expression: Expression,
        snapshot: InputSnapshot? = null, pending: InputSnapshot? = null,
    ) = writes.withLock {
        store.edit { p ->
            p[ACTIVE] = active.name
            p[EXPRESSION] = expression.serialize()
            p[EXPRESSION_FRESH] = expression.fresh
            p[EXPRESSION_LIMIT] = expression.waitingAtLimit
            if (snapshot == null) p.remove(INPUT_SNAPSHOT) else p[INPUT_SNAPSHOT] = snapshot.encode()
            if (pending == null) p.remove(PENDING_CONVERSION) else p[PENDING_CONVERSION] = pending.encode()
        }
    }

    /** Всё сразу — когда приложение уходит с экрана. */
    suspend fun saveSession(wallet: Wallet, active: Line, expression: Expression,
        snapshot: InputSnapshot? = null, pending: InputSnapshot? = null,
        onboardingDone: Boolean? = null, selectionAuto: Boolean? = null,
    ) = writes.withLock {
        val encoded = encodeWallet(wallet)
        store.edit { p ->
            p[WALLET] = encoded
            onboardingDone?.let { p[ONBOARDING_DONE] = it }
            selectionAuto?.let { p[SELECTION_AUTO] = it }
            p[ACTIVE] = active.name
            p[EXPRESSION] = expression.serialize()
            p[EXPRESSION_FRESH] = expression.fresh
            p[EXPRESSION_LIMIT] = expression.waitingAtLimit
            if (snapshot == null) p.remove(INPUT_SNAPSHOT) else p[INPUT_SNAPSHOT] = snapshot.encode()
            if (pending == null) p.remove(PENDING_CONVERSION) else p[PENDING_CONVERSION] = pending.encode()
        }
    }

    private suspend fun migrateRates(p: Preferences) {
        ratesStore.edit { r ->
            val legacy = WalletCodec.decodeRates(p[OFFICIAL])
            val current = WalletCodec.decodeRates(r[OFFICIAL])
            if (legacy != null && (current == null || legacy.date > current.date ||
                    (legacy.date == current.date && (p[OFFICIAL_AT] ?: 0L) > (r[OFFICIAL_AT] ?: 0L)))) {
                r[OFFICIAL] = checkNotNull(p[OFFICIAL])
                p[OFFICIAL_AT]?.let { r[OFFICIAL_AT] = it } ?: r.remove(OFFICIAL_AT)
                p[OFFICIAL_SOURCE]?.let { r[OFFICIAL_SOURCE] = it } ?: r.remove(OFFICIAL_SOURCE)
            }
            val oldWeek = WalletCodec.decodeRates(p[OFFICIAL_WEEK])
            val newWeek = WalletCodec.decodeRates(r[OFFICIAL_WEEK])
            if (oldWeek != null && (newWeek == null || oldWeek.date > newWeek.date)) {
                r[OFFICIAL_WEEK] = checkNotNull(p[OFFICIAL_WEEK])
            }
            val history = WalletCodec.decodeHistory(p[RATES_HISTORY])
            if (history.isNotEmpty()) {
                val combined = history + WalletCodec.decodeHistory(r[RATES_HISTORY])
                r[RATES_HISTORY] = WalletCodec.encodeHistory(combined.entries.sortedByDescending { it.key }
                    .take(30).associate { it.key to it.value })
            }
        }
        store.edit { e -> RATE_KEYS.forEach { e.remove(it) } }
    }

    /** Демо-состояние для скриншотов CI ([app.dirhamrub.diag.Demo]): всё сразу, курсы «только что скачаны». */
    suspend fun saveDemo(
        wallet: Wallet,
        official: OfficialRates,
        weekAgo: OfficialRates,
        unionPay: UnionPayRates,
        expression: Expression,
    ) {
        saveUnionPay(unionPay, System.currentTimeMillis())
        ratesStore.edit { r ->
            r.clear()
            r[OFFICIAL] = WalletCodec.encodeRates(official)
            r[OFFICIAL_AT] = System.currentTimeMillis()
            r[OFFICIAL_SOURCE] = CbrClient.SOURCE_CBR
            r[OFFICIAL_WEEK] = WalletCodec.encodeRates(weekAgo)
        }
        store.edit { p ->
            p.clear()
            p[WALLET] = WalletCodec.encode(wallet)
            p[ACTIVE] = Line.SPEND.name
            p[EXPRESSION] = expression.serialize()
            p[EXPRESSION_FRESH] = expression.fresh
            p[EXPRESSION_LIMIT] = expression.waitingAtLimit
            p[ONBOARDING_DONE] = true
            // Эмулятор CI «находится» в США — плашку «считать в USD?» на скриншотах не показываем,
            // как и предложение плитки «Ценник».
            p[COUNTRY_HANDLED] = "US"
            p[TILE_OFFERED] = true
            p[SELECTION_AUTO] = true
        }
    }

    suspend fun saveOfficial(rates: OfficialRates, fetchedAt: Long, source: String): OfficialRates =
        withContext(decodeDispatcher) {
            var saved = rates
            ratesStore.edit { p ->
                saved = rates.withCachedPrevious(WalletCodec.decodeRates(p[OFFICIAL]))
                p[OFFICIAL] = WalletCodec.encodeRates(saved)
                p[OFFICIAL_AT] = fetchedAt
                p[OFFICIAL_SOURCE] = source
            }
            saved
        }

    suspend fun saveOfficialPrevious(date: LocalDate, rates: Map<Currency, BigDecimal>) {
        ratesStore.edit { p ->
            val current = WalletCodec.decodeRates(p[OFFICIAL]) ?: return@edit
            if (current.date == date) {
                val merged = rates + current.previousRubPerUnit
                if (merged != current.previousRubPerUnit) p[OFFICIAL] = WalletCodec.encodeRates(current.copy(previousRubPerUnit = merged))
            }
        }
    }

    /** Карты «в тенге» и «в юанях» из версий 0.x: чек перевода в рублях и чек покупки в дирхамах. */
    private fun legacyWallet(p: Preferences): Wallet? {
        val cards = listOfNotNull(
            legacyCard(p, "kzt", "Карта в тенге", Currency.KZT, style = 0),
            legacyCard(p, "cny", "Карта в юанях", Currency.CNY, style = 1),
        )
        if (cards.isEmpty()) return null
        val selected = if (p[stringPreferencesKey("selected_card")] == "KZT") "kzt" else "cny"
        return Wallet(
            cards = cards,
            home = Currency.RUB,
            spend = if (p[stringPreferencesKey("price_currency")] == "KZT") Currency.KZT else Currency.AED,
            selectedId = selected.takeIf { id -> cards.any { it.id == id } } ?: cards.first().id,
        )
    }

    private fun legacyCard(p: Preferences, prefix: String, name: String, currency: Currency, style: Int): BankCard? {
        fun dec(key: String) = p[stringPreferencesKey("${prefix}_$key")]?.toBigDecimalOrNull()
        val rubSent = dec("rub_sent") ?: return null
        val cardGot = dec("card_got") ?: return null
        val cardPaid = dec("card_paid") ?: return null
        val aedPaid = dec("aed_paid") ?: return null
        val date = p[longPreferencesKey("${prefix}_date")]?.let { runCatching { LocalDate.ofEpochDay(it) }.getOrNull() }
            ?: LocalDate.of(2026, 10, 29)
        val manualRate = dec("rub_per_aed")?.takeIf { p[stringPreferencesKey("${prefix}_source")] == "MANUAL" }
        return BankCard(
            id = prefix,
            name = name,
            currency = currency,
            style = style,
            transfer = TransferReceipt(rubSent, Currency.RUB, cardGot, date),
            purchases = listOf(PurchaseReceipt(Currency.AED, cardPaid, aedPaid, date)),
            manual = listOfNotNull(manualRate?.let { ManualRate(Currency.AED, Currency.RUB, it, date) }),
        )
    }

    private companion object {
        val WALLET = stringPreferencesKey("wallet")
        val OFFICIAL = stringPreferencesKey("official_rates")
        val OFFICIAL_AT = longPreferencesKey("official_fetched_at")
        val ACTIVE = stringPreferencesKey("active_line")
        val EXPRESSION = stringPreferencesKey("expression")
        val EXPRESSION_FRESH = booleanPreferencesKey("expression_fresh")
        val EXPRESSION_LIMIT = booleanPreferencesKey("expression_limit")
        val INPUT_SNAPSHOT = stringPreferencesKey("input_snapshot")
        val PENDING_CONVERSION = stringPreferencesKey("pending_conversion")
        val COUNTRY_HANDLED = stringPreferencesKey("country_handled")
        val OFFICIAL_WEEK = stringPreferencesKey("official_week_ago")
        val ONBOARDING_DONE = booleanPreferencesKey("onboarding_done")
        val CAMERA_EMBEDDED = booleanPreferencesKey("camera_embedded")
        val RATES_HISTORY = stringPreferencesKey("rates_history")
        val CAMERA_USED = booleanPreferencesKey("camera_used")
        val TILE_OFFERED = booleanPreferencesKey("tile_offered")
        val OFFICIAL_SOURCE = stringPreferencesKey("official_source")
        val GUIDE = stringPreferencesKey("country_guide")
        val LEGACY_EXCHANGERS = stringPreferencesKey("exchangers")

        /** Ключи курсов ЦБ: живут в своём файле (до 1.20 — в общем с кошельком). */
        val RATE_KEYS: List<Preferences.Key<*>> = listOf(OFFICIAL, OFFICIAL_AT, OFFICIAL_SOURCE, OFFICIAL_WEEK, RATES_HISTORY)
        val SET_RATES_UPDATE = stringPreferencesKey("settings_rates_update")
        val SET_THEME = stringPreferencesKey("settings_theme")
        val SET_MOTION = stringPreferencesKey("settings_motion")
        val SET_WIFI_ONLY = booleanPreferencesKey("settings_wifi_only")
        val SET_ROUNDING = stringPreferencesKey("settings_rounding")
        val SET_KEY_HAPTICS = booleanPreferencesKey("settings_key_haptics")
        val SET_PURE_BLACK = booleanPreferencesKey("settings_pure_black")
        val SET_PRO = booleanPreferencesKey("settings_pro")
        val SET_DYNAMIC_COLOR = booleanPreferencesKey("settings_dynamic_color")
        val SET_APP_ICON = stringPreferencesKey("settings_app_icon")
        val SELECTION_AUTO = booleanPreferencesKey("selection_auto")
        val UNIONPAY = stringPreferencesKey("unionpay_rates")
        val UNIONPAY_PREVIOUS = stringPreferencesKey("unionpay_previous_rates")
        val UNIONPAY_WEEK = stringPreferencesKey("unionpay_week")
        val UNIONPAY_AT = longPreferencesKey("unionpay_fetched_at")
    }
}
