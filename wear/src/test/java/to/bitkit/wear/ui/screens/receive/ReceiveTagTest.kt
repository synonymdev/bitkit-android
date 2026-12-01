package to.bitkit.wear.ui.screens.receive

import org.junit.Test
import to.bitkit.wear.data.NfcState
import to.bitkit.wear.ui.components.NfcHintState
import to.bitkit.wear.ui.screens.home.DisplayAmount
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** When the receive QR offers its invoice as an NFC tag, and what the hint below the QR shows. */
class ReceiveTagTest {
    private val shown = ReceiveUiState(qrContent = "LNBCRT1INVOICE", nfcUri = URI)

    @Test
    fun `the invoice on screen is offered with nfc on`() {
        assertEquals(URI, tagUri())
        assertEquals(NfcHintState.Active, hint(isOffered = true))
    }

    @Test
    fun `an invoice being replaced is still offered while it shows`() {
        assertEquals(URI, tagUri(shown.copy(isLoading = true)))
    }

    @Test
    fun `nothing is offered in ambient mode`() {
        assertNull(tagUri(isAmbient = true))
        assertEquals(NfcHintState.Hidden, hint(isAmbient = true, isOffered = true))
    }

    @Test
    fun `nothing is offered while the qr rests`() {
        assertNull(tagUri(isResting = true))
        assertEquals(NfcHintState.Hidden, hint(isResting = true, isOffered = true))
    }

    @Test
    fun `nothing is offered once paid`() {
        val paid = ReceiveUiState(paidAmount = DisplayAmount("₿", "21 000"))
        assertNull(tagUri(paid))
        // Not even if a request were left behind in the state.
        assertNull(tagUri(paid.copy(qrContent = "LNBCRT1INVOICE", nfcUri = URI)))
        assertEquals(NfcHintState.Hidden, hint(paid, isOffered = true))
    }

    @Test
    fun `nothing is offered while the view model holds the request back`() {
        // The wallet is not ready, or the invoice expired: see ReceiveViewModelTest.
        val held = shown.copy(nfcUri = null)
        assertNull(tagUri(held))
        assertEquals(NfcHintState.Hidden, hint(held, isOffered = true))
        assertEquals(NfcHintState.Hidden, hint(held, nfc = NfcState.Off))
    }

    @Test
    fun `nothing is offered, and no hint shows, while the repeat guard holds reader mode`() {
        assertNull(tagUri(isReaderHeld = true))
        assertEquals(NfcHintState.Hidden, hint(isOffered = true, isReaderHeld = true))
        assertEquals(NfcHintState.Hidden, hint(nfc = NfcState.Off, isReaderHeld = true))
    }

    @Test
    fun `nothing is offered while there is no invoice`() {
        for (state in listOf(ReceiveUiState(isLoading = true), ReceiveUiState(isError = true), ReceiveUiState())) {
            assertNull(tagUri(state))
            assertNull(tagUri(state.copy(nfcUri = URI)))
            assertEquals(NfcHintState.Hidden, hint(state, isOffered = true))
        }
    }

    @Test
    fun `nothing is offered unless nfc is on`() {
        for (nfc in NfcState.entries - NfcState.On) {
            assertNull(tagUri(nfc = nfc), "$nfc")
        }
    }

    @Test
    fun `nothing is offered on a watch that cannot act as a tag`() {
        assertNull(tagUri(hasCardEmulation = false))
        assertEquals(NfcHintState.Hidden, hint(hasCardEmulation = false, isOffered = true))
        assertEquals(NfcHintState.Hidden, hint(hasCardEmulation = false, nfc = NfcState.Off))
    }

    @Test
    fun `the hint is the disabled one with nfc off, only where the tag would be offered`() {
        assertEquals(NfcHintState.Disabled, hint(nfc = NfcState.Off))
        assertEquals(NfcHintState.Hidden, hint(nfc = NfcState.Off, isAmbient = true))
        assertEquals(NfcHintState.Hidden, hint(nfc = NfcState.Off, isResting = true))
    }

    @Test
    fun `the hint is hidden without nfc hardware and until the nfc state was read`() {
        assertEquals(NfcHintState.Hidden, hint(nfc = NfcState.Unavailable, isOffered = true))
        assertEquals(NfcHintState.Hidden, hint(nfc = NfcState.Unknown, isOffered = true))
    }

    @Test
    fun `the hint is hidden while the tag is not offered, as when it could not be registered`() {
        assertEquals(NfcHintState.Hidden, hint(isOffered = false))
    }

    private fun tagUri(
        uiState: ReceiveUiState = shown,
        nfc: NfcState = NfcState.On,
        hasCardEmulation: Boolean = true,
        isAmbient: Boolean = false,
        isResting: Boolean = false,
        isReaderHeld: Boolean = false,
    ) = receiveTagUri(uiState, nfc, hasCardEmulation, isAmbient, isResting, isReaderHeld)

    private fun hint(
        uiState: ReceiveUiState = shown,
        nfc: NfcState = NfcState.On,
        hasCardEmulation: Boolean = true,
        isAmbient: Boolean = false,
        isResting: Boolean = false,
        isOffered: Boolean = false,
        isReaderHeld: Boolean = false,
    ) = receiveNfcHintState(uiState, nfc, hasCardEmulation, isAmbient, isResting, isOffered, isReaderHeld)

    private companion object {
        const val URI = "lightning:lnbcrt1invoice"
    }
}
