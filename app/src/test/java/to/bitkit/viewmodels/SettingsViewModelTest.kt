package to.bitkit.viewmodels

import android.content.Context
import app.cash.turbine.test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.WatchLinkData
import to.bitkit.data.WatchLinkGate
import to.bitkit.data.WatchLinkStore
import to.bitkit.data.WidgetsStore
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.RingSignInRepo
import to.bitkit.repositories.UsdtPreferencesRepo
import to.bitkit.repositories.WidgetsRepo
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.InMemoryDataStore
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelTest : BaseUnitTest() {
    private lateinit var sut: SettingsViewModel

    private val context = mock<Context>()
    private val settingsStore = mock<SettingsStore>()
    private val pubkyRepo = mock<PubkyRepo>()
    private val ringSignInRepo = mock<RingSignInRepo>()
    private val isSignInUndecided = MutableStateFlow(false)
    private val isProfileSetupPending = MutableStateFlow(false)
    private val widgetsStore = mock<WidgetsStore>()
    private val widgetsRepo = mock<WidgetsRepo>()
    private val usdtEnabled = MutableStateFlow(false)
    private val usdtCanDisable = MutableStateFlow(true)
    private val usdtPreferences: UsdtPreferencesRepo = mock {
        on { enabled }.thenReturn(usdtEnabled)
        on { canDisable }.thenReturn(usdtCanDisable)
    }
    private val settingsData = MutableStateFlow(SettingsData())
    private val isPaykitEnabled = MutableStateFlow(false)
    private val contactsLoadVersion = MutableStateFlow(0L)

    @Before
    fun setUp() {
        whenever(settingsStore.data).thenReturn(settingsData)
        whenever(settingsStore.isPaykitEnabled).thenReturn(isPaykitEnabled)
        whenever(settingsStore.isPaykitSwitchOn).thenReturn(MutableStateFlow(true))
        whenever(settingsStore.isWatchLinkEnabled).thenReturn(flowOf(true))
        whenever(settingsStore.isPubkyProfileSetupPending).thenReturn(isProfileSetupPending)
        whenever(ringSignInRepo.isSignInUndecided).thenReturn(isSignInUndecided)
        whenever { settingsStore.update(any()) }.thenAnswer {
            val transform = it.getArgument<(SettingsData) -> SettingsData>(0)
            settingsData.value = transform(settingsData.value)
            Unit
        }
        whenever(pubkyRepo.isAuthenticated).thenReturn(MutableStateFlow(false))
        whenever(pubkyRepo.identityExists).thenReturn(MutableStateFlow(false))
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(pubkyRepo.contactsLoadVersion).thenReturn(contactsLoadVersion)
        whenever(settingsStore.areAllowancesEnabled).thenReturn(flowOf(true))

        sut = createViewModel()
    }

    @Test
    fun `a profile to set up waits until the sign-in through ring is decided`() = test {
        isSignInUndecided.value = true
        isProfileSetupPending.value = true

        // Not read yet, which isn't the same as nothing to set up.
        assertNull(sut.isPubkyProfileSetupPending.value)
        sut.isPubkyProfileSetupPending.filterNotNull().test {
            assertFalse(awaitItem())
            advanceUntilIdle()
            expectNoEvents()
            isSignInUndecided.value = false
            assertTrue(awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `contacts count as empty only once the identity's saved records loaded none`() = test {
        whenever(pubkyRepo.identityExists).thenReturn(MutableStateFlow(true))
        val viewModel = createViewModel()

        viewModel.arePubkyContactsConfirmedEmpty.test {
            assertFalse(awaitItem())
            contactsLoadVersion.value = 1
            assertTrue(awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `nearby payments stay off until the saved setting loads`() = test {
        whenever(settingsStore.data).thenReturn(MutableSharedFlow())
        val viewModel = createViewModel()

        viewModel.isNearbyPaymentsEnabled.test {
            assertFalse(awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `keepBitkitActiveInBackground defaults to false`() = test {
        assertFalse(sut.keepBitkitActiveInBackground.value)
    }

    @Test
    fun `setKeepBitkitActiveInBackground persists the new value`() = test {
        sut.setKeepBitkitActiveInBackground(true)
        advanceUntilIdle()

        assertTrue(settingsData.value.keepBitkitActiveInBackground)

        sut.setKeepBitkitActiveInBackground(false)
        advanceUntilIdle()

        assertFalse(settingsData.value.keepBitkitActiveInBackground)
    }

    @Test
    fun `setting dev mode completes only after the settings write finishes`() = test {
        settingsData.value = SettingsData(isDevModeEnabled = false)
        val writeGate = CompletableDeferred<Unit>()
        whenever { settingsStore.update(any()) }.doSuspendableAnswer {
            writeGate.await()
            val transform = it.getArgument<(SettingsData) -> SettingsData>(0)
            settingsData.value = transform(settingsData.value)
        }

        val job = launch { sut.setIsDevModeEnabled(true) }
        advanceUntilIdle()

        assertTrue(job.isActive)
        assertFalse(settingsData.value.isDevModeEnabled)

        writeGate.complete(Unit)
        advanceUntilIdle()

        assertFalse(job.isActive)
        assertTrue(settingsData.value.isDevModeEnabled)
    }

    @Test
    fun `setting dev mode first notes that it can switch allowances on`() = test {
        sut.setIsDevModeEnabled(false)

        inOrder(settingsStore) {
            verify(settingsStore).noteAllowancesSwitch()
            verify(settingsStore).update(any())
        }
    }

    @Test
    fun `enabling an empty wallet rechecks the disable switch in the same Settings screen`() = test {
        whenever(usdtPreferences.setEnabled(true)).doSuspendableAnswer {
            usdtEnabled.value = true
            Result.success(Unit)
        }
        whenever(usdtPreferences.checkCanDisable()).thenReturn(Result.success(Unit))
        sut.canDisableUsdt.test {
            assertFalse(awaitItem())
            sut.refreshUsdtAvailability()
            advanceUntilIdle()
            expectNoEvents()
            sut.setUsdtEnabled(true)
            advanceUntilIdle()
            assertTrue(awaitItem())
            usdtCanDisable.value = false
            advanceUntilIdle()
            assertFalse(awaitItem())
        }
        verify(usdtPreferences).checkCanDisable()
    }

    private fun createViewModel() = SettingsViewModel(
        context = context,
        settingsStore = settingsStore,
        pubkyRepo = pubkyRepo,
        ringSignInRepo = ringSignInRepo,
        widgetsStore = widgetsStore,
        widgetsRepo = widgetsRepo,
        usdtPreferences = usdtPreferences,
        watchLinkGate = WatchLinkGate(settingsStore, WatchLinkStore(InMemoryDataStore(WatchLinkData()))),
    )
}
