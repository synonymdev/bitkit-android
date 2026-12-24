package to.bitkit.ui.screens.subscriptions

import android.content.Context
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import to.bitkit.models.Toast
import to.bitkit.services.paykit.PaykitNotTakenBack
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.test.BaseUnitTest
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.usecases.UseThisPhoneUseCase
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WalletPausedViewModelTest : BaseUnitTest() {
    private val context = mock<Context>()
    private val isPaused = MutableStateFlow(false)
    private val walletService = mock<PaykitWalletService>()
    private val useThisPhone = mock<UseThisPhoneUseCase>()

    @Before
    fun setUp() {
        whenever(context.getString(any())).thenReturn("text")
        whenever(walletService.isPaused).thenReturn(isPaused)
    }

    @Test
    fun `the wallet goes on here only when the user asks, and once while that runs`() = test {
        val answer = CompletableDeferred<Result<Unit>>()
        whenever(useThisPhone.invoke()).doSuspendableAnswer { answer.await() }
        val sut = WalletPausedViewModel(context, walletService, useThisPhone)

        isPaused.value = true
        testScheduler.runCurrent()
        assertTrue(sut.isPaused.value)
        verifyBlocking(useThisPhone, never()) { invoke() }

        sut.onClickUseThisPhone()
        sut.onClickUseThisPhone()
        testScheduler.runCurrent()
        assertTrue(sut.isWorking.value)

        answer.complete(Result.success(Unit))
        testScheduler.runCurrent()

        assertFalse(sut.isWorking.value)
        verifyBlocking(useThisPhone) { invoke() }
    }

    @Test
    fun `a wallet that couldn't go on here says so and can be asked again`() = test {
        whenever(useThisPhone.invoke()).thenReturn(Result.failure(PaykitNotTakenBack()))
        val toasts = mutableListOf<Toast>()
        val collecting = launch { ToastEventBus.events.collect { toasts += it } }
        testScheduler.runCurrent()
        val sut = WalletPausedViewModel(context, walletService, useThisPhone)

        sut.onClickUseThisPhone()
        testScheduler.runCurrent()

        assertEquals(listOf<Toast.ToastType>(Toast.ToastType.ERROR), toasts.map { it.type })
        assertFalse(sut.isWorking.value)
        collecting.cancel()
    }
}
