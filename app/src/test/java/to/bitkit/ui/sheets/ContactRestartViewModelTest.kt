package to.bitkit.ui.sheets

import android.content.Context
import com.synonym.paykit.AccountLoss
import com.synonym.paykit.AccountLossReason
import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletFailure
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import to.bitkit.R
import to.bitkit.data.sharedpubky.RingUnavailableError
import to.bitkit.data.sharedpubky.SharedPubkyClient
import to.bitkit.models.Toast
import to.bitkit.repositories.PaykitAppsRepo
import to.bitkit.services.paykit.PaykitAccountLoss
import to.bitkit.services.paykit.PaykitAccountLoss.State
import to.bitkit.services.paykit.PaykitWalletClosedError
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.test.BaseUnitTest
import to.bitkit.ui.shared.toast.ToastEventBus
import kotlin.test.assertEquals

class ContactRestartViewModelTest : BaseUnitTest() {
    companion object {
        private val LOSS = AccountLoss("https://dispatch.example", 1uL, AccountLossReason.DATA_LOST)
    }

    private val context = mock<Context> { on { getString(any()) } doAnswer { "${it.getArgument<Int>(0)}" } }
    private val state = MutableStateFlow<State>(State.Lost(LOSS))
    private val accountLoss = mock<PaykitAccountLoss> { on { offered } doReturn state }
    private val walletService = mock<PaykitWalletService>()
    private val sharedPubkyClient = mock<SharedPubkyClient>()
    private val paykitAppsRepo = mock<PaykitAppsRepo>()
    private val sut by lazy {
        ContactRestartViewModel(context, accountLoss, walletService, sharedPubkyClient, paykitAppsRepo)
    }

    @Test
    fun `the settings offer the start for as long as there is something to start again`() = test {
        val shown = listOf(State.None, State.Lost(null), State.Running(LOSS), State.InRing(LOSS), State.None).map {
            state.value = it
            testScheduler.runCurrent()
            sut.uiState.value
        }

        val stopped = ContactRestartUiState(isStopped = true)
        assertEquals(
            listOf(
                ContactRestartUiState(),
                stopped,
                stopped.copy(isRunning = true),
                stopped.copy(isInRing = true),
                ContactRestartUiState(),
            ),
            shown,
        )
    }

    @Test
    fun `contact payments start again only when the user asks, who is told once they work`() = test {
        whenever(walletService.startAccountAgain()).thenReturn(true, false)
        sut
        testScheduler.runCurrent()
        verifyBlocking(walletService, never()) { startAccountAgain() }

        val toasts = toastsOf {
            sut.onClickRestart()
            // The second tap finds the first one at work.
            sut.onClickRestart()
        }

        verifyBlocking(walletService, times(2)) { startAccountAgain() }
        assertEquals(listOf(Toast.ToastType.SUCCESS to R.string.other__contact_restart__success), toasts)
    }

    @Test
    fun `apps the start left out are disconnected right after it, and nothing is after one that didn't work`() = test {
        whenever(walletService.startAccountAgain()).thenReturn(false).doSuspendableAnswer {
            throw PaykitWalletClosedError()
        }.thenReturn(true)

        repeat(2) { sut.onClickRestart() }
        testScheduler.runCurrent()
        verify(paykitAppsRepo, never()).resume()

        sut.onClickRestart()
        testScheduler.runCurrent()
        verify(paykitAppsRepo).resume()
    }

    @Test
    fun `a failed start says so, but where another app signs the sheet says it already`() = test {
        val failure = mock<WalletFailure>()
        val errors = mapOf(
            WalletException.OutcomeUnknown(failure) to R.string.other__try_again,
            PaykitWalletClosedError() to R.string.other__try_again,
            WalletException.UpdateRequired() to R.string.profile__update_required,
            WalletException.NotSigner() to null,
            WalletException.SignerRestoreRequired() to null,
        )

        var thrown: Throwable? = null
        whenever(walletService.startAccountAgain()).doSuspendableAnswer { throw checkNotNull(thrown) }

        for ((error, text) in errors) {
            thrown = error
            val toasts = toastsOf(sut::onClickRestart)
            assertEquals(listOfNotNull(text).map { Toast.ToastType.ERROR to it }, toasts)
        }
    }

    @Test
    fun `ring opens where it manages the pubky, and the user hears when it can't`() = test {
        whenever(sharedPubkyClient.openRingApp())
            .thenReturn(Result.success(Unit), Result.failure(RingUnavailableError()))

        val toasts = toastsOf {
            sut.onClickOpenRing()
            sut.onClickOpenRing()
        }

        verify(sharedPubkyClient, times(2)).openRingApp()
        assertEquals(listOf(Toast.ToastType.ERROR to R.string.other__try_again), toasts)
    }

    /** The type and the text, as its resource, of each toast that [block] leads to. */
    private fun TestScope.toastsOf(block: () -> Unit): List<Pair<Toast.ToastType, Int>> {
        val toasts = mutableListOf<Toast>()
        val collecting = launch { ToastEventBus.events.collect { toasts += it } }
        testScheduler.runCurrent()
        block()
        testScheduler.runCurrent()
        collecting.cancel()
        return toasts.map { it.type to (it.description ?: it.title.orEmpty()).toInt() }
    }
}
