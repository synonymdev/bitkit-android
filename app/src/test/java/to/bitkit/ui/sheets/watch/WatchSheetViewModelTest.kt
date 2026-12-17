package to.bitkit.ui.sheets.watch

import android.content.Context
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.atLeast
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.R
import to.bitkit.models.Toast
import to.bitkit.repositories.WatchLinkError
import to.bitkit.repositories.WatchLinkRepo
import to.bitkit.repositories.WatchPairingStatus
import to.bitkit.test.BaseUnitTest
import to.bitkit.ui.shared.toast.ToastEventBus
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

@OptIn(ExperimentalCoroutinesApi::class)
class WatchSheetViewModelTest : BaseUnitTest() {
    private val context = mock<Context>()
    private val repo = mock<WatchLinkRepo>()
    private val record = MutableStateFlow<LinkRecord?>(null)
    private val pairing = MutableStateFlow<WatchPairingStatus>(WatchPairingStatus.Idle)
    private val isLinkActive = MutableStateFlow(true)

    @Before
    fun setUp() {
        whenever(repo.record).thenReturn(record)
        whenever(repo.pairing).thenReturn(pairing)
        whenever(repo.isActive).thenReturn(isLinkActive)
        whenever { repo.watches() }.thenReturn(Result.success(emptyList()))
        whenever(context.getString(R.string.common__error)).thenReturn("Error")
        whenever(context.getString(R.string.settings__watch__error_unreachable)).thenReturn("Not reachable")
        whenever(context.getString(R.string.settings__watch__install_opened)).thenReturn("Continue on your watch.")
    }

    private fun TestScope.toasts(): MutableList<Toast> {
        val toasts = mutableListOf<Toast>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            ToastEventBus.events.collect { toasts += it }
        }
        return toasts
    }

    private val transferCode = PairingState.Code(
        code = "048213",
        mode = PairingMode.Transfer,
        peerName = "Pixel Watch",
        attestation = AttestationVerdict.Verified(KeyLevel.TrustedEnvironment),
    )
    private val proofCode = transferCode.copy(mode = PairingMode.Proof)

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
        val sut = WatchSheetViewModel(context, repo)

        sut.refresh()

        val expected = ConnectedWatch("Pixel Watch", hasApp = true, isNearby = true, id = "n")
        assertEquals(expected, sut.uiState.value.connected)
        assertTrue(sut.uiState.value.connected?.canPair == true)
        assertFalse(sut.uiState.value.isLoading)
    }

    @Test
    fun `a watch without bitkit, or reached through the cloud, cannot be paired, and each says why`() = test {
        val sut = WatchSheetViewModel(context, repo)
        whenever { repo.watches() }.thenReturn(Result.success(listOf(LinkNode("n", "Watch", true, hasApp = false))))
        sut.refresh()
        assertEquals(ConnectedWatch("Watch", hasApp = false, isNearby = true, id = "n"), sut.uiState.value.connected)
        assertFalse(sut.uiState.value.connected?.canPair == true)

        whenever { repo.watches() }.thenReturn(Result.success(listOf(LinkNode("n", "Watch", false, hasApp = true))))
        sut.refresh()
        assertEquals(ConnectedWatch("Watch", hasApp = true, isNearby = false, id = "n"), sut.uiState.value.connected)
        assertFalse(sut.uiState.value.connected?.canPair == true)
    }

    @Test
    fun `of several watches the one that can pair is named, then one that has bitkit`() = test {
        val bare = LinkNode("a", "Bare", isNearby = true, hasApp = false)
        val away = LinkNode("b", "Away", isNearby = false, hasApp = true)
        val ready = LinkNode("c", "Ready", isNearby = true, hasApp = true)
        val sut = WatchSheetViewModel(context, repo)

        whenever { repo.watches() }.thenReturn(Result.success(listOf(bare, away, ready)))
        sut.refresh()
        assertEquals("Ready", sut.uiState.value.connected?.name)

        whenever { repo.watches() }.thenReturn(Result.success(listOf(bare, away)))
        sut.refresh()
        assertEquals("Away", sut.uiState.value.connected?.name)
    }

    @Test
    fun `opening the sheet again looks from scratch instead of showing the last watch found`() = test {
        val watch = LinkNode("n", "Pixel Watch", isNearby = true, hasApp = true)
        whenever { repo.watches() }.thenReturn(Result.success(listOf(watch)))
        val sut = WatchSheetViewModel(context, repo)
        sut.onSheetOpen()
        assertTrue(sut.uiState.value.connected?.canPair == true)
        sut.onSheetClose()

        whenever { repo.watches() }.thenReturn(Result.success(emptyList()))
        sut.onSheetOpen()

        assertNull(sut.uiState.value.connected)
        assertFalse(sut.uiState.value.isLoading)
    }

    @Test
    fun `a watch that connects while the sheet is open shows on the next look`() = test {
        val sut = WatchSheetViewModel(context, repo)
        sut.onSheetOpen()
        assertNull(sut.uiState.value.connected)

        val watch = LinkNode("n", "Pixel Watch", isNearby = true, hasApp = true)
        whenever { repo.watches() }.thenReturn(Result.success(listOf(watch)))
        sut.refresh()

        assertTrue(sut.uiState.value.connected?.canPair == true)
    }

    @Test
    fun `a look that is still under way is not started again, and closing the sheet drops its result`() = test {
        val gate = CompletableDeferred<Unit>()
        val watch = LinkNode("n", "Pixel Watch", isNearby = true, hasApp = true)
        whenever { repo.watches() }.doSuspendableAnswer {
            gate.await()
            Result.success(listOf(watch))
        }
        val sut = WatchSheetViewModel(context, repo)
        sut.onSheetOpen()

        sut.refresh()
        sut.refresh()
        verify(repo, times(1)).watches()

        sut.onSheetClose()
        gate.complete(Unit)

        assertNull(sut.uiState.value.connected)
        assertTrue(sut.uiState.value.isLoading)
    }

    @Test
    fun `closing the end of a failed pairing looks for the watch again`() = test {
        val sut = WatchSheetViewModel(context, repo).apply { onSheetOpen() }
        sut.onPairClick()
        pairing.update { WatchPairingStatus.Failed(LinkError.Timeout()) }
        val watch = LinkNode("n", "Pixel Watch", isNearby = true, hasApp = true)
        whenever { repo.watches() }.thenReturn(Result.success(listOf(watch)))

        sut.onPairClose()

        assertNull(sut.uiState.value.pairing)
        assertTrue(sut.uiState.value.connected?.canPair == true)
    }

    @Test
    fun `no watch, or no wearable service, shows as none connected`() = test {
        whenever { repo.watches() }.thenReturn(Result.failure(IllegalStateException("no api")))
        val sut = WatchSheetViewModel(context, repo)

        sut.refresh()

        assertNull(sut.uiState.value.connected)
        assertFalse(sut.uiState.value.isLoading)
    }

    @Test
    fun `the paired watch shows its key level and whether the settings reached it`() = test {
        val sut = WatchSheetViewModel(context, repo)

        record.update { record(settingsSent = 3) }

        val paired = sut.uiState.value.paired
        assertEquals("Pixel Watch", paired?.name)
        assertEquals(KeyLevel.StrongBox, paired?.keyLevel)
        assertEquals(false, paired?.isSettingsUpToDate)
        assertEquals(false, paired?.isRemoving)
    }

    @Test
    fun `unpair asks first and unpairs and erases only on confirm`() = test {
        whenever { repo.unpair() }.thenReturn(Result.success(Unit))
        val sut = WatchSheetViewModel(context, repo)
        record.update { record() }

        sut.onUnpairClick()
        assertTrue(sut.uiState.value.isUnpairDialogShown)
        sut.onUnpairDismiss()
        sut.onUnpairConfirm()
        verify(repo, never()).unpair()

        sut.onUnpairClick()
        sut.onUnpairConfirm()
        verify(repo).unpair()
        assertFalse(sut.uiState.value.isUnpairDialogShown)
    }

    @Test
    fun `a dialog stays open while the same watch reports, and closes when the watch is gone`() = test {
        val sut = WatchSheetViewModel(context, repo)
        record.update { record() }
        sut.onUnpairClick()

        record.update { record(settingsSent = 4) }
        assertTrue(sut.uiState.value.isUnpairDialogShown)

        record.update { null }
        assertFalse(sut.uiState.value.isUnpairDialogShown)
    }

    @Test
    fun `a dialog closes when another watch takes the place of the one it was about`() = test {
        val sut = WatchSheetViewModel(context, repo)
        record.update { record() }
        sut.onUnpairClick()

        record.update { record().copy(pairingId = "0807060504030201") }

        assertFalse(sut.uiState.value.isUnpairDialogShown)
    }

    @Test
    fun `a removal that waits shows as pending and can be dropped`() = test {
        whenever { repo.forget() }.thenReturn(Result.success(Unit))
        val sut = WatchSheetViewModel(context, repo)
        record.update { record(removal = Removal.Erase) }

        assertTrue(sut.uiState.value.paired?.isRemoving == true)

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
        val sut = WatchSheetViewModel(context, repo)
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
    fun `opened from the prompt to pair, the sheet starts a pairing with the watch it offered`() = test {
        val sut = WatchSheetViewModel(context, repo)

        sut.onSheetOpen(pairNodeId = "node")

        verify(repo).startPairing("node")
        assertEquals(WatchPairStep.Connecting, sut.uiState.value.pairing)
    }

    @Test
    fun `the prompt's request starts one pairing, not another when the sheet is composed again`() = test {
        val sut = WatchSheetViewModel(context, repo)
        sut.onSheetOpen(pairNodeId = "node")
        sut.onSheetClose()

        sut.onSheetOpen(pairNodeId = "node")

        verify(repo, times(1)).startPairing("node")
        assertNull(sut.uiState.value.pairing)
    }

    @Test
    fun `a sheet closed before the prompt's paired check ends starts no pairing`() = test {
        val slowRecord = MutableSharedFlow<LinkRecord?>()
        whenever(repo.record).thenReturn(slowRecord)
        val sut = WatchSheetViewModel(context, repo)
        sut.onSheetOpen(pairNodeId = "node")

        sut.onSheetClose()
        slowRecord.emit(null)

        verify(repo, never()).startPairing(anyOrNull())
        assertNull(sut.uiState.value.pairing)
    }

    @Test
    fun `opened from the prompt while a watch is paired, the sheet starts no pairing`() = test {
        record.update { record() }
        val sut = WatchSheetViewModel(context, repo)

        sut.onSheetOpen(pairNodeId = "node")

        verify(repo, never()).startPairing(anyOrNull())
        assertNull(sut.uiState.value.pairing)
    }

    @Test
    fun `opened from settings, the sheet starts no pairing`() = test {
        val sut = WatchSheetViewModel(context, repo)

        sut.onSheetOpen()

        verify(repo, never()).startPairing()
        assertNull(sut.uiState.value.pairing)
    }

    @Test
    fun `opened from the prompt while a transfer still shows, the sheet starts no other pairing`() = test {
        val sut = WatchSheetViewModel(context, repo)
        pairing.update { WatchPairingStatus.Running(PairingState.Transferring) }

        sut.onSheetOpen(pairNodeId = "node")

        verify(repo, never()).startPairing(anyOrNull())
        assertEquals(WatchPairStep.Sending, sut.uiState.value.pairing)
    }

    @Test
    fun `the end of an earlier pairing does not show until a pairing is started`() = test {
        val sut = WatchSheetViewModel(context, repo)

        pairing.update { WatchPairingStatus.Failed(LinkError.Timeout()) }

        assertNull(sut.uiState.value.pairing)
    }

    @Test
    fun `the code step says when confirming sends the wallet and whether the watch is verified`() = test {
        val sut = WatchSheetViewModel(context, repo).apply { onPairClick() }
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
    fun `confirming for a watch that is sent the wallet asks for the phone's check first`() = test {
        val sut = WatchSheetViewModel(context, repo).apply { onPairClick() }
        step(sut, WatchPairingStatus.Running(transferCode))

        sut.onPairConfirm()

        assertTrue(sut.uiState.value.isAuthShown)
        verify(repo, never()).confirmPairing(any(), any())
    }

    @Test
    fun `the wallet is confirmed as checked only once the check was passed`() = test {
        val sut = WatchSheetViewModel(context, repo).apply { onPairClick() }
        step(sut, WatchPairingStatus.Running(transferCode))
        sut.onPairConfirm()

        sut.onAuthSuccess()

        verify(repo).confirmPairing("048213", true)
        verify(repo, never()).confirmPairing(any(), eq(false))
        assertFalse(sut.uiState.value.isAuthShown)
    }

    @Test
    fun `leaving the check goes back to the code with nothing confirmed`() = test {
        val sut = WatchSheetViewModel(context, repo).apply { onPairClick() }
        step(sut, WatchPairingStatus.Running(transferCode))
        sut.onPairConfirm()

        sut.onAuthDismiss()

        assertFalse(sut.uiState.value.isAuthShown)
        assertEquals("048213", (sut.uiState.value.pairing as WatchPairStep.Code).code)
        verify(repo, never()).confirmPairing(any(), any())
        verify(repo, times(1)).cancelPairing()
    }

    @Test
    fun `a watch that already holds the wallet is confirmed without a check, and never as checked`() = test {
        val sut = WatchSheetViewModel(context, repo).apply { onPairClick() }
        step(sut, WatchPairingStatus.Running(proofCode))

        sut.onPairConfirm()

        assertFalse(sut.uiState.value.isAuthShown)
        verify(repo).confirmPairing("048213", false)
        verify(repo, never()).confirmPairing(any(), eq(true))
    }

    @Test
    fun `a passed check that nothing asked for confirms nothing`() = test {
        val sut = WatchSheetViewModel(context, repo).apply { onPairClick() }

        sut.onAuthSuccess()
        step(sut, WatchPairingStatus.Running(transferCode))
        sut.onAuthSuccess()
        step(sut, WatchPairingStatus.Running(proofCode))
        sut.onAuthSuccess()

        verify(repo, never()).confirmPairing(any(), any())
    }

    @Test
    fun `the check goes away when the pairing ends under it, and passing it then confirms nothing`() = test {
        val sut = WatchSheetViewModel(context, repo).apply { onPairClick() }
        step(sut, WatchPairingStatus.Running(transferCode))
        sut.onPairConfirm()

        step(sut, WatchPairingStatus.Failed(LinkError.PeerAborted(AbortReason.Cancelled)))

        assertFalse(sut.uiState.value.isAuthShown)
        sut.onAuthSuccess()
        verify(repo, never()).confirmPairing(any(), any())
    }

    @Test
    fun `confirming without a code on screen does nothing`() = test {
        val sut = WatchSheetViewModel(context, repo).apply { onPairClick() }

        sut.onPairConfirm()

        assertFalse(sut.uiState.value.isAuthShown)
        verify(repo, never()).confirmPairing(any(), any())
    }

    @Test
    fun `closing the sheet while the wallet is on its way lets the transfer finish`() = test {
        val sut = WatchSheetViewModel(context, repo).apply { onPairClick() }
        step(sut, WatchPairingStatus.Running(PairingState.Transferring))

        sut.onSheetClose()

        verify(repo, times(1)).cancelPairing()
        assertNull(sut.uiState.value.pairing)

        sut.onSheetOpen()
        assertEquals(WatchPairStep.Sending, sut.uiState.value.pairing)
    }

    @Test
    fun `a transfer that failed while the sheet was closed says so when the sheet opens again`() = test {
        val sut = WatchSheetViewModel(context, repo).apply { onPairClick() }
        step(sut, WatchPairingStatus.Running(PairingState.Transferring))
        sut.onSheetClose()
        pairing.update { WatchPairingStatus.Failed(LinkError.TransferFailed(StoreFailure.Failed)) }

        sut.onSheetOpen()

        assertEquals(WatchPairStep.Failed(R.string.settings__watch__error_store), sut.uiState.value.pairing)

        sut.onSheetClose()
        sut.onSheetOpen()
        assertNull(sut.uiState.value.pairing)
    }

    @Test
    fun `a transfer that paired while the sheet was closed shows as the paired watch`() = test {
        val sut = WatchSheetViewModel(context, repo).apply { onPairClick() }
        step(sut, WatchPairingStatus.Running(PairingState.Transferring))
        sut.onSheetClose()
        pairing.update { WatchPairingStatus.Paired }

        sut.onSheetOpen()

        assertNull(sut.uiState.value.pairing)
    }

    @Test
    fun `reopening the sheet does not show a cancelled pairing that is still ending`() = test {
        val sut = WatchSheetViewModel(context, repo).apply { onPairClick() }
        step(sut, WatchPairingStatus.Running(transferCode))
        sut.onSheetClose()

        sut.onSheetOpen()
        assertNull(sut.uiState.value.pairing)

        pairing.update { WatchPairingStatus.Failed(LinkError.Cancelled()) }
        assertNull(sut.uiState.value.pairing)
    }

    @Test
    fun `tapping pair cancels what still runs before it starts, so a pairing that is ending is replaced`() = test {
        val sut = WatchSheetViewModel(context, repo)

        sut.onPairClick()

        inOrder(repo) {
            verify(repo).cancelPairing()
            verify(repo).startPairing()
        }
    }

    @Test
    fun `each failure gets its line, and a refused attestation says the wallet was not sent`() = test {
        val sut = WatchSheetViewModel(context, repo).apply { onPairClick() }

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
        assertEquals(R.string.settings__watch__error_pin, message(sut, LinkError.PinRequired()))
        assertEquals(
            R.string.settings__watch__error_status,
            message(sut, LinkError.AttestationFailed(AttestationFailure.StatusUnknown)),
        )
        assertEquals(
            R.string.settings__watch__error_unverified,
            message(sut, LinkError.AttestationFailed(AttestationFailure.Revoked)),
        )
    }

    // endregion

    @Test
    fun `the sheet is over once its watch is unpaired with new pairings off, though the watch is nearby`() = test {
        val watch = LinkNode("n", "Pixel Watch", isNearby = true, hasApp = true)
        whenever { repo.watches() }.thenReturn(Result.success(listOf(watch)))
        record.update { record() }
        val sut = WatchSheetViewModel(context, repo)
        sut.onSheetOpen()
        assertFalse(sut.uiState.value.isOver)

        record.update { null }
        assertFalse(sut.uiState.value.isOver, "new pairings are on")

        isLinkActive.update { false }
        assertTrue(sut.uiState.value.isOver)
    }

    @Test
    fun `a pairing that failed with new pairings off stays readable until it is closed`() = test {
        val sut = WatchSheetViewModel(context, repo)
        sut.onPairClick()
        isLinkActive.update { false }
        assertFalse(sut.uiState.value.isOver)

        pairing.update { WatchPairingStatus.Failed(LinkError.Timeout()) }
        assertFalse(sut.uiState.value.isOver)

        sut.onPairClose()
        assertTrue(sut.uiState.value.isOver)
    }

    @Test
    fun `an unpair that cannot reach the watch's store shows an error`() = test {
        whenever { repo.unpair() }.thenReturn(Result.failure(LinkError.Unreachable()))
        whenever(context.getString(R.string.common__error_body)).thenReturn("Unknown error")
        val toasts = toasts()
        val sut = WatchSheetViewModel(context, repo)
        record.update { record() }

        sut.onUnpairClick()
        sut.onUnpairConfirm()

        assertEquals(listOf(Toast.ToastType.ERROR to "Unknown error"), toasts.map { it.type to it.description })
    }

    @Test
    fun `install opens the play listing on the connected watch without bitkit, and only on one`() = test {
        val watch = LinkNode("node", "Pixel Watch", isNearby = true, hasApp = false)
        whenever { repo.watches() }.thenReturn(Result.success(listOf(watch)))
        whenever { repo.installOnWatch(any()) }.thenReturn(Result.success(Unit))
        val toasts = toasts()
        val sut = WatchSheetViewModel(context, repo)
        sut.refresh()

        sut.onInstallClick()

        verify(repo).installOnWatch("node")
        assertEquals(listOf(Toast.ToastType.INFO to "Continue on your watch."), toasts.map { it.type to it.title })
    }

    @Test
    fun `an install that cannot open the listing says the watch is not reachable`() = test {
        val watch = LinkNode("node", "Pixel Watch", isNearby = true, hasApp = false)
        whenever { repo.watches() }.thenReturn(Result.success(listOf(watch)))
        whenever { repo.installOnWatch(any()) }.thenReturn(Result.failure(LinkError.Unreachable()))
        val toasts = toasts()
        val sut = WatchSheetViewModel(context, repo)
        sut.refresh()

        sut.onInstallClick()

        assertEquals(
            listOf(Toast.ToastType.ERROR to "Not reachable"),
            toasts.map { it.type to it.description },
        )
    }
}
