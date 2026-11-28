package to.bitkit.ui.sheets.watch

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.atLeast
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.R
import to.bitkit.repositories.WatchLinkError
import to.bitkit.repositories.WatchLinkRepo
import to.bitkit.repositories.WatchPairingStatus
import to.bitkit.test.BaseUnitTest
import to.bitkit.wearlink.AbortReason
import to.bitkit.wearlink.AttestationFailure
import to.bitkit.wearlink.AttestationVerdict
import to.bitkit.wearlink.KeyLevel
import to.bitkit.wearlink.LinkError
import to.bitkit.wearlink.LinkNode
import to.bitkit.wearlink.LinkRecord
import to.bitkit.wearlink.PairingMode
import to.bitkit.wearlink.PairingState
import to.bitkit.wearlink.Removal
import to.bitkit.wearlink.StoreFailure
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WatchSheetViewModelTest : BaseUnitTest() {
    private val repo = mock<WatchLinkRepo>()
    private val record = MutableStateFlow<LinkRecord?>(null)
    private val pairing = MutableStateFlow<WatchPairingStatus>(WatchPairingStatus.Idle)

    @Before
    fun setUp() {
        whenever(repo.record).thenReturn(record)
        whenever(repo.pairing).thenReturn(pairing)
    }

    private fun record(removal: Removal? = null, settingsSent: Long = 0) = LinkRecord(
        pairingId = "0102030405060708",
        peerId = "aa",
        peerNodeId = "node",
        peerName = "Pixel Watch",
        pairedAtMs = 1,
        keyLevel = KeyLevel.StrongBox,
        removal = removal,
        settingsSent = settingsSent,
    )

    // region settings

    @Test
    fun `a connected watch with bitkit nearby can be paired`() = test {
        val watch = LinkNode("n", "Pixel Watch", isNearby = true, hasApp = true)
        whenever { repo.watches() }.thenReturn(Result.success(listOf(watch)))
        val sut = WatchSheetViewModel(repo)

        sut.refresh()

        assertEquals(ConnectedWatch("Pixel Watch", canPair = true), sut.uiState.value.connected)
        assertFalse(sut.uiState.value.isLoading)
    }

    @Test
    fun `a watch without bitkit, or reached through the cloud, cannot be paired`() = test {
        val sut = WatchSheetViewModel(repo)
        whenever { repo.watches() }.thenReturn(Result.success(listOf(LinkNode("n", "Watch", true, hasApp = false))))
        sut.refresh()
        assertEquals(ConnectedWatch("Watch", canPair = false), sut.uiState.value.connected)

        whenever { repo.watches() }.thenReturn(Result.success(listOf(LinkNode("n", "Watch", false, hasApp = true))))
        sut.refresh()
        assertEquals(ConnectedWatch("Watch", canPair = false), sut.uiState.value.connected)
    }

    @Test
    fun `no watch, or no wearable service, shows as none connected`() = test {
        whenever { repo.watches() }.thenReturn(Result.failure(IllegalStateException("no api")))
        val sut = WatchSheetViewModel(repo)

        sut.refresh()

        assertNull(sut.uiState.value.connected)
        assertFalse(sut.uiState.value.isLoading)
    }

    @Test
    fun `the paired watch shows its key level and whether the settings reached it`() = test {
        val sut = WatchSheetViewModel(repo)

        record.update { record(settingsSent = 3) }

        val paired = sut.uiState.value.paired
        assertEquals("Pixel Watch", paired?.name)
        assertEquals(KeyLevel.StrongBox, paired?.keyLevel)
        assertEquals(false, paired?.isSettingsUpToDate)
        assertEquals(false, paired?.isRemoving)
    }

    @Test
    fun `unpair and erase each ask first and act only on confirm`() = test {
        whenever { repo.remove(isErase = true) }.thenReturn(Result.success(Unit))
        whenever { repo.remove(isErase = false) }.thenReturn(Result.success(Unit))
        val sut = WatchSheetViewModel(repo)
        record.update { record() }

        sut.onEraseClick()
        assertEquals(WatchRemoveDialog.Erase, sut.uiState.value.dialog)
        sut.onDialogDismiss()
        verify(repo, never()).remove(isErase = true)

        sut.onEraseClick()
        sut.onDialogConfirm()
        verify(repo).remove(isErase = true)

        sut.onUnpairClick()
        sut.onDialogConfirm()
        verify(repo).remove(isErase = false)
        assertNull(sut.uiState.value.dialog)
    }

    @Test
    fun `a removal that waits shows as pending and can be dropped`() = test {
        whenever { repo.forget() }.thenReturn(Result.success(Unit))
        val sut = WatchSheetViewModel(repo)
        record.update { record(removal = Removal.Erase) }

        assertTrue(sut.uiState.value.paired?.isRemoving == true)
        assertTrue(sut.uiState.value.paired?.isErasing == true)

        sut.onStopWaitingClick()

        verify(repo).forget()
    }

    // endregion

    // region pair

    private fun step(sut: WatchSheetViewModel, status: WatchPairingStatus): WatchPairStep {
        pairing.update { status }
        return checkNotNull(sut.uiState.value.pairing)
    }

    private fun message(sut: WatchSheetViewModel, error: Throwable) =
        (step(sut, WatchPairingStatus.Failed(error)) as WatchPairStep.Failed).message

    @Test
    fun `a pairing starts on the tap and is cancelled when the sheet closes`() = test {
        val sut = WatchSheetViewModel(repo)
        assertNull(sut.uiState.value.pairing)
        verify(repo, never()).startPairing()

        sut.onPairClick()

        verify(repo).startPairing()
        assertEquals(WatchPairStep.Connecting, sut.uiState.value.pairing)

        sut.onSheetClose()

        verify(repo, atLeast(2)).cancelPairing()
        assertNull(sut.uiState.value.pairing)
    }

    @Test
    fun `the end of an earlier pairing does not show until a pairing is started`() = test {
        val sut = WatchSheetViewModel(repo)

        pairing.update { WatchPairingStatus.Failed(LinkError.Timeout()) }

        assertNull(sut.uiState.value.pairing)
    }

    @Test
    fun `the code step says when confirming sends the wallet and whether the watch is verified`() = test {
        val sut = WatchSheetViewModel(repo).apply { onPairClick() }
        val verified = AttestationVerdict.Verified(KeyLevel.TrustedEnvironment)
        val transfer = PairingState.Code("048213", PairingMode.Transfer, "Pixel Watch", verified)

        assertEquals(
            WatchPairStep.Code("048213", "Pixel Watch", sendsWallet = true, isVerified = true, isConfirmed = false),
            step(sut, WatchPairingStatus.Running(transfer)),
        )
        val unverified = AttestationVerdict.Unverified(AttestationFailure.UntrustedRoot)
        val proof = PairingState.Code("048213", PairingMode.Proof, "Pixel Watch", unverified, isConfirmed = true)
        assertEquals(
            WatchPairStep.Code("048213", "Pixel Watch", sendsWallet = false, isVerified = false, isConfirmed = true),
            step(sut, WatchPairingStatus.Running(proof)),
        )
        assertEquals(WatchPairStep.Sending, step(sut, WatchPairingStatus.Running(PairingState.Transferring)))
        assertEquals(WatchPairStep.Done, step(sut, WatchPairingStatus.Paired))
    }

    @Test
    fun `the confirmation carries whether the phone's check was passed`() = test {
        val sut = WatchSheetViewModel(repo).apply { onPairClick() }

        sut.onPairConfirm(isAuthenticated = true)

        verify(repo).confirmPairing(true)
    }

    @Test
    fun `each failure gets its line, and a refused attestation says the wallet was not sent`() = test {
        val sut = WatchSheetViewModel(repo).apply { onPairClick() }

        assertEquals(
            R.string.settings__watch__error_unverified,
            message(sut, LinkError.AttestationFailed(AttestationFailure.SoftwareKey)),
        )
        assertEquals(R.string.settings__watch__error_different_wallet, message(sut, LinkError.DifferentWallet()))
        assertEquals(
            R.string.settings__watch__error_different_wallet,
            message(sut, LinkError.PeerAborted(AbortReason.DifferentWallet)),
        )
        assertEquals(
            R.string.settings__watch__error_cancelled_watch,
            message(sut, LinkError.PeerAborted(AbortReason.Cancelled)),
        )
        assertEquals(R.string.settings__watch__error_timeout, message(sut, LinkError.Timeout()))
        assertEquals(R.string.settings__watch__error_throttled, message(sut, LinkError.Throttled(1)))
        assertEquals(R.string.settings__watch__error_unreachable, message(sut, LinkError.Unreachable()))
        assertEquals(R.string.settings__watch__error_unreachable, message(sut, WatchLinkError.NoWatch()))
        assertEquals(R.string.settings__watch__error_update, message(sut, LinkError.UpdateRequired()))
        assertEquals(
            R.string.settings__watch__error_insecure,
            message(sut, LinkError.TransferFailed(StoreFailure.InsecureKey)),
        )
        assertEquals(
            R.string.settings__watch__error_store,
            message(sut, LinkError.TransferFailed(StoreFailure.InvalidPhrase)),
        )
        assertEquals(R.string.settings__watch__error_failed, message(sut, LinkError.NotAuthorized()))
    }

    // endregion
}
