package to.bitkit.wear.ui.screens.pair

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.wear.repositories.PhoneLinkRepo
import to.bitkit.wear.repositories.WatchPairingStatus
import to.bitkit.wear.security.FakeForegroundMonitor
import to.bitkit.wear.test.BaseUnitTest
import to.bitkit.wearlink.AbortReason
import to.bitkit.wearlink.LinkError
import to.bitkit.wearlink.PairingMode
import to.bitkit.wearlink.PairingState
import to.bitkit.wearlink.StoreFailure
import kotlin.test.assertEquals

class PairViewModelTest : BaseUnitTest() {
    private val repo = mock<PhoneLinkRepo>()
    private val pairing = MutableStateFlow<WatchPairingStatus>(WatchPairingStatus.Idle)
    private val foreground = FakeForegroundMonitor()

    private lateinit var sut: PairViewModel

    @Before
    fun setUp() {
        whenever(repo.pairing).thenReturn(pairing)
        sut = PairViewModel(repo, foreground)
    }

    private fun step(status: WatchPairingStatus): PairStep {
        pairing.update { status }
        return sut.uiState.value.step
    }

    private fun failure(error: Throwable) = (step(WatchPairingStatus.Failed(error)) as PairStep.Failed).failure

    @Test
    fun `the screen starts waiting for the phone as it opens`() = test {
        verify(repo).startPairing()
        assertEquals(PairStep.Waiting, sut.uiState.value.step)
    }

    @Test
    fun `the code shows with the phone's name until the wearer confirms`() = test {
        val code = PairingState.Code("048213", PairingMode.Proof, "Pixel 9", attestation = null)

        assertEquals(PairStep.Code("048213", "Pixel 9"), step(WatchPairingStatus.Running(code)))
        assertEquals(PairStep.Working, step(WatchPairingStatus.Running(code.copy(isConfirmed = true))))
        assertEquals(PairStep.Working, step(WatchPairingStatus.Running(PairingState.Transferring)))
    }

    @Test
    fun `the end says whether a wallet arrived`() = test {
        assertEquals(PairStep.Done(isWalletReceived = true), step(WatchPairingStatus.Paired(isWalletReceived = true)))
    }

    @Test
    fun `each failure gets its one line`() = test {
        assertEquals(PairFailure.Dismissed, failure(LinkError.Cancelled()))
        assertEquals(PairFailure.Cancelled, failure(LinkError.PeerAborted(AbortReason.Cancelled)))
        assertEquals(PairFailure.TimedOut, failure(LinkError.Timeout()))
        assertEquals(PairFailure.DifferentWallet, failure(LinkError.DifferentWallet()))
        assertEquals(PairFailure.DifferentWallet, failure(LinkError.PeerAborted(AbortReason.DifferentWallet)))
        assertEquals(PairFailure.UpdateRequired, failure(LinkError.UpdateRequired()))
        assertEquals(PairFailure.Unverified, failure(LinkError.PeerAborted(AbortReason.Unverified)))
        assertEquals(PairFailure.InsecureKey, failure(LinkError.TransferFailed(StoreFailure.InsecureKey)))
        assertEquals(PairFailure.Failed, failure(LinkError.TransferFailed(StoreFailure.Failed)))
        assertEquals(PairFailure.Failed, failure(IllegalStateException()))
    }

    @Test
    fun `the button confirms the code that shows`() = test {
        step(WatchPairingStatus.Running(PairingState.Code("048213", PairingMode.Proof, "Pixel 9", null)))

        sut.onConfirmClick()

        verify(repo).confirmPairing("048213")
        verify(repo, never()).cancelPairing()
    }

    @Test
    fun `the button confirms nothing without a code on screen`() = test {
        sut.onConfirmClick()

        verify(repo, never()).confirmPairing(any())
    }

    @Test
    fun `the phone's request while a failed pairing still shows starts waiting anew`() = test {
        step(WatchPairingStatus.Failed(LinkError.PeerAborted(AbortReason.Cancelled)))

        sut.onPairRequest()

        verify(repo, times(2)).startPairing()
    }

    @Test
    fun `the phone's request after the watch paired starts nothing`() = test {
        step(WatchPairingStatus.Paired(isWalletReceived = false))

        sut.onPairRequest()

        verify(repo, times(1)).startPairing()
    }

    @Test
    fun `the phone's request during the code waits anew once the phone aborts that pairing`() = test {
        step(WatchPairingStatus.Running(PairingState.Code("048213", PairingMode.Proof, "Pixel 9", null)))

        sut.onPairRequest()
        step(WatchPairingStatus.Failed(LinkError.PeerAborted(AbortReason.Cancelled)))

        verify(repo, times(3)).startPairing()
        verify(repo, never()).cancelPairing()
    }

    @Test
    fun `a kept request restarts only once`() = test {
        step(WatchPairingStatus.Running(PairingState.Code("048213", PairingMode.Proof, "Pixel 9", null)))
        sut.onPairRequest()
        step(WatchPairingStatus.Failed(LinkError.PeerAborted(AbortReason.Cancelled)))

        assertEquals(PairStep.Failed(PairFailure.TimedOut), step(WatchPairingStatus.Failed(LinkError.Timeout())))
        verify(repo, times(3)).startPairing()
    }

    @Test
    fun `a kept request is dropped when the wearer dismisses the pairing`() = test {
        step(WatchPairingStatus.Running(PairingState.Transferring))
        sut.onPairRequest()

        assertEquals(PairStep.Failed(PairFailure.Dismissed), step(WatchPairingStatus.Failed(LinkError.Cancelled())))
        verify(repo, times(2)).startPairing()
    }

    @Test
    fun `a kept request is dropped once the watch paired`() = test {
        step(WatchPairingStatus.Running(PairingState.Transferring))
        sut.onPairRequest()
        step(WatchPairingStatus.Paired(isWalletReceived = true))

        step(WatchPairingStatus.Failed(LinkError.Timeout()))
        verify(repo, times(2)).startPairing()
    }

    @Test
    fun `a request while waiting for the hello is not kept`() = test {
        step(WatchPairingStatus.Running(PairingState.Connecting))
        sut.onPairRequest()

        assertEquals(PairStep.Failed(PairFailure.TimedOut), step(WatchPairingStatus.Failed(LinkError.Timeout())))
        verify(repo, times(2)).startPairing()
    }

    @Test
    fun `the pairing is cancelled when the app leaves the screen`() = test {
        foreground.isForeground.update { false }

        verify(repo).cancelPairing()
    }
}
