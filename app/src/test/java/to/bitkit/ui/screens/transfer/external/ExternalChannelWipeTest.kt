package to.bitkit.ui.screens.transfer.external

import android.content.Context
import app.cash.turbine.test
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import to.bitkit.data.WalletSessions
import to.bitkit.models.BalanceState
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.WalletRepo
import to.bitkit.test.BaseUnitTest
import to.bitkit.ui.Routes
import to.bitkit.ui.shared.toast.ToastEventBus
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ExternalChannelWipeTest : BaseUnitTest() {
    private val walletSessions = WalletSessions()
    private val lightningRepo = mock<LightningRepo>()
    private val context = mock<Context> { on { getString(any()) } doReturn "text" }

    @Test
    fun `a wipe stops opening an external channel without a notice`() = test {
        whenever { lightningRepo.openChannel(any(), any(), anyOrNull(), anyOrNull()) }.doSuspendableAnswer {
            walletSessions.boundResult { awaitCancellation() }
        }
        val walletRepo = mock<WalletRepo> { on { balanceState } doReturn MutableStateFlow(BalanceState()) }
        val sut = ExternalNodeViewModel(context, walletRepo, lightningRepo, mock(), mock(), walletSessions)
        sut.parseNodeUri(NODE_URI)

        ToastEventBus.events.test {
            sut.onConfirm()
            assertTrue(sut.uiState.value.isLoading)

            walletSessions.end()

            assertFalse(sut.uiState.value.isLoading)
            expectNoEvents()
        }
    }

    @Test
    fun `a wipe stops requesting an LNURL channel without a notice`() = test {
        whenever(lightningRepo.getNodeId()).thenReturn("node")
        whenever { lightningRepo.connectPeer(any()) }.thenReturn(Result.success(Unit))
        whenever { lightningRepo.requestLnurlChannel(any(), any(), any()) }.doSuspendableAnswer {
            walletSessions.boundResult { awaitCancellation() }
        }
        val sut = LnurlChannelViewModel(context, lightningRepo, walletSessions)
        sut.init(Routes.LnurlChannel(uri = NODE_URI, callback = "https://example.com", k1 = "k1"))

        ToastEventBus.events.test {
            sut.onConnect()
            assertTrue(sut.uiState.value.isConnecting)

            walletSessions.end()

            assertFalse(sut.uiState.value.isConnecting)
            expectNoEvents()
        }
    }

    private companion object {
        val NODE_URI = "${"02".repeat(33)}@127.0.0.1:9735"
    }
}
