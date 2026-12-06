package app.dirhamrub.ui.main

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.ViewModelStore
import app.dirhamrub.data.MemoryPreferences
import app.dirhamrub.data.RateSources
import app.dirhamrub.data.WalletRepository
import app.dirhamrub.domain.Key
import app.dirhamrub.domain.wallet.BankCard
import app.dirhamrub.domain.wallet.CountryGuides
import app.dirhamrub.domain.wallet.Currency
import app.dirhamrub.domain.wallet.OfficialRates
import app.dirhamrub.domain.wallet.Wallet
import app.dirhamrub.domain.wallet.WalletCodec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import java.math.BigDecimal
import java.time.LocalDate

@OptIn(ExperimentalCoroutinesApi::class)
class StartupLoadingTest {
    private val guide = "version=2026-11-14\n[AE]\nupdated=2026-11-14\nmir=no|Нет"

    @Test fun `first onboarding does not wait for rate stores or write migration defaults`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val store = ViewModelStore()
        try {
            val settings = MemoryPreferences()
            var writes = 0
            settings.beforeUpdate = { writes++ }
            val releaseMarket = CompletableDeferred<Unit>()
            val cached = OfficialRates(LocalDate.now(), mapOf(Currency.USD to BigDecimal("80")))
            val market = MemoryPreferences(preferencesOf(stringPreferencesKey("official_rates") to WalletCodec.encodeRates(cached)))
            val delayed = object : DataStore<Preferences> by market {
                override val data = flow {
                    releaseMarket.await()
                    emitAll(market.data)
                }
            }
            var networkRequests = 0
            val sources = object : RateSources {
                override suspend fun official(): Nothing? {
                    networkRequests++
                    return null
                }
                override suspend fun onDate(date: LocalDate) = null
                override suspend fun unionPay() = null
                override suspend fun guide() = null
            }
            val repo = WalletRepository(settings, MemoryPreferences(), delayed, dispatcher)
            val vm = MainViewModel(repo, guideDispatcher = dispatcher, calculationDispatcher = dispatcher, sources = sources)
            store.put("startup", vm)
            runCurrent()
            assertTrue(vm.state.value.loaded)
            assertFalse(vm.state.value.onboardingDone)
            assertEquals(0, writes)
            assertNull(vm.state.value.official)
            vm.onResume()
            assertEquals(0, networkRequests)
            assertTrue(vm.finishOnboarding(spendAmount = BigDecimal("123")))
            releaseMarket.complete(Unit)
            runCurrent()
            assertEquals(cached, vm.state.value.official)
            assertEquals("123", vm.state.value.expression.serialize())
            assertTrue(vm.state.value.onboardingDone)
            assertTrue(repo.load().selectionAuto)
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test fun `slow guide does not hold calculator or overwrite early input and saved trip`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val guideScheduler = TestCoroutineScheduler()
        val store = ViewModelStore()
        try {
            val wallet = Wallet(cards = listOf(BankCard("saved", "Моя карта", Currency.USD, 0)),
                spend = Currency.EUR, selectedId = "saved", place = "GR")
            val settings = MemoryPreferences(preferencesOf(
                stringPreferencesKey("wallet") to WalletCodec.encode(wallet),
                stringPreferencesKey("expression") to "12",
                booleanPreferencesKey("selection_auto") to true,
                booleanPreferencesKey("settings_wifi_only") to true,
                stringPreferencesKey("exchangers") to "legacy",
            ))
            // Hold legacy cleanup while the visible calculator already accepts input.
            val cleanup = CompletableDeferred<Unit>()
            settings.beforeUpdate = { cleanup.await() }
            val vm = MainViewModel(WalletRepository(settings, MemoryPreferences(), MemoryPreferences(), StandardTestDispatcher(testScheduler)),
                bundledGuide = { guide }, unmetered = { false }, guideDispatcher = StandardTestDispatcher(guideScheduler))
            store.put("startup", vm)
            runCurrent()
            assertTrue(vm.state.value.loaded)
            assertNull(vm.state.value.guides)
            assertEquals(wallet, vm.state.value.wallet)
            assertEquals("12", vm.state.value.expression.value.toPlainString())
            vm.press(Key.Digit(3))
            runCurrent()
            cleanup.complete(Unit)
            advanceTimeBy(301)
            runCurrent()
            assertEquals("123", settings.values.value[stringPreferencesKey("expression")])
            val before = vm.state.value
            guideScheduler.runCurrent()
            runCurrent()
            assertNotNull(vm.state.value.guides)
            assertEquals(before.copy(guides = vm.state.value.guides), vm.state.value)
            assertEquals(LocalDate.of(2026, 11, 14), vm.state.value.guides!!.version)
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test fun `unreadable bundled guide falls back to saved copy without blocking startup`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val settings = MemoryPreferences(preferencesOf(
                booleanPreferencesKey("selection_auto") to true,
                booleanPreferencesKey("settings_wifi_only") to true,
            ))
            val rates = MemoryPreferences(preferencesOf(stringPreferencesKey("country_guide") to guide))
            val vm = MainViewModel(WalletRepository(settings, MemoryPreferences(), rates, StandardTestDispatcher(testScheduler)),
                bundledGuide = { throw java.io.IOException("Unreadable asset") },
                unmetered = { false }, guideDispatcher = StandardTestDispatcher(testScheduler))
            store.put("startup", vm)
            runCurrent()
            assertTrue(vm.state.value.loaded)
            assertEquals(LocalDate.of(2026, 11, 14), vm.state.value.guides!!.version)
            assertFalse(vm.state.value.onboardingDone)
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test fun `late old or missing guide cannot downgrade a newer downloaded guide`() {
        val old = CountryGuides(LocalDate.of(2026, 11, 1), emptyMap())
        val fresh = CountryGuides(LocalDate.of(2026, 11, 14), emptyMap())
        val state = MainUiState(loaded = true)
        assertSame(fresh, state.withLoadedGuides(fresh).withLoadedGuides(old).guides)
        assertSame(fresh, state.withLoadedGuides(old).withLoadedGuides(fresh).guides)
        assertSame(fresh, state.withLoadedGuides(fresh).withLoadedGuides(null).guides)
    }
}
