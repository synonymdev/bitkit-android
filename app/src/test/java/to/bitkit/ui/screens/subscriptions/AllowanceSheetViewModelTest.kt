package to.bitkit.ui.screens.subscriptions

import app.cash.turbine.test
import com.synonym.paykit.AllowanceRole
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.repositories.CurrencyRepo
import to.bitkit.repositories.PubkyRepo
import to.bitkit.services.paykit.PaykitAllowance
import to.bitkit.services.paykit.PaykitWalletAllowances
import to.bitkit.services.paykit.PaykitWalletClosedError
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class AllowanceSheetViewModelTest : BaseUnitTest() {
    private val changes = MutableSharedFlow<Unit>()
    private val allowances = mock<PaykitWalletAllowances> { on { updates } doReturn changes }
    private val currencyRepo = mock<CurrencyRepo>()
    private val settings = MutableStateFlow(SettingsData())
    private val settingsStore = mock<SettingsStore> { on { data } doReturn settings }
    private val pubkyRepo = mock<PubkyRepo> { on { contacts } doReturn MutableStateFlow(emptyList()) }
    private val allowance = PaykitAllowance(
        record = ByteArray(4) { 1 },
        counterparty = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg",
        role = AllowanceRole.ALLOWER,
        status = PaykitAllowance.Status.AWAITING_MY_ANSWER,
        limits = PaykitAllowance.Limits(1_000uL, 10_000uL),
        needsConfirmation = false,
        hold = mock(),
    )

    private fun createSut() = AllowanceSheetViewModel(
        allowances = allowances,
        currencyRepo = currencyRepo,
        settingsStore = settingsStore,
        pubkyRepo = pubkyRepo,
    )

    @Test
    fun `a closed wallet shows no allowances of the identity before`() = test {
        whenever(allowances.allowances()).thenReturn(listOf(allowance))
        val sut = createSut()
        advanceUntilIdle()
        assertEquals(listOf(allowance), sut.uiState.value.allowances)

        whenever(allowances.allowances()).thenAnswer { throw PaykitWalletClosedError() }
        changes.emit(Unit)
        advanceUntilIdle()

        assertTrue(sut.uiState.value.allowances.isEmpty())
        assertTrue(sut.uiState.value.hasLoaded)
    }

    @Test
    fun `propose prices the clamped dollar limits in sats`() = test {
        whenever(allowances.allowances()).thenReturn(emptyList())
        whenever(currencyRepo.convertFiatToSats(10.0, "USD")).thenReturn(Result.success(10_000uL))
        whenever(currencyRepo.convertFiatToSats(20.0, "USD")).thenReturn(Result.success(20_000uL))
        val sut = createSut()

        sut.effects.test {
            sut.propose("peer", perPaymentUsd = 50, monthlyUsd = 10)
            assertEquals(AllowanceSheetEffect.Close, awaitItem())
        }

        verify(allowances).propose("peer", 10_000uL, 10_000uL)
        assertFalse(sut.uiState.value.isWorking)
    }

    @Test
    fun `accepting waits for the payment check and runs once it passes`() = test {
        whenever(allowances.allowances()).thenReturn(emptyList())
        settings.value = SettingsData(isPinEnabled = true, isPinForPaymentsEnabled = true, isBiometricEnabled = true)
        val sut = createSut()

        sut.accept(allowance)
        advanceUntilIdle()
        assertEquals(true, sut.uiState.value.authorization)
        verify(allowances, never()).accept(any())

        sut.onAuthorized()
        advanceUntilIdle()

        verify(allowances).accept(allowance)
        assertNull(sut.uiState.value.authorization)
        assertFalse(sut.uiState.value.isWorking)
    }

    @Test
    fun `a cancelled payment check runs nothing and frees the sheet`() = test {
        whenever(allowances.allowances()).thenReturn(emptyList())
        settings.value = SettingsData(isPinEnabled = true, isPinForPaymentsEnabled = true)
        val sut = createSut()

        sut.confirmExecutor(allowance)
        advanceUntilIdle()
        sut.onAuthorizationCancelled()
        sut.onAuthorized()
        advanceUntilIdle()

        verify(allowances, never()).confirmExecutor(any())
        assertFalse(sut.uiState.value.isWorking)
        assertNull(sut.uiState.value.authorization)
    }

    @Test
    fun `decline and end need no payment check`() = test {
        whenever(allowances.allowances()).thenReturn(emptyList())
        settings.value = SettingsData(isPinEnabled = true, isPinForPaymentsEnabled = true)
        val sut = createSut()

        sut.decline(allowance)
        advanceUntilIdle()
        sut.end(allowance)
        advanceUntilIdle()

        verify(allowances).reject(allowance)
        verify(allowances).end(allowance)
        assertNull(sut.uiState.value.authorization)
    }

    @Test
    fun `a failed action frees the sheet without closing it`() = test {
        whenever(allowances.allowances()).thenReturn(emptyList())
        whenever(allowances.end(allowance)).thenAnswer { throw PaykitWalletClosedError() }
        val sut = createSut()

        sut.effects.test {
            sut.end(allowance)
            advanceUntilIdle()
            expectNoEvents()
        }

        assertFalse(sut.uiState.value.isWorking)
    }
}
