package to.bitkit.viewmodels

import android.content.Context
import com.synonym.bitkitcore.LnurlPayData
import com.synonym.bitkitcore.Scanner
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.LightningState
import to.bitkit.repositories.LnurlInvoiceTimeoutError
import to.bitkit.repositories.ProbeDispatch
import to.bitkit.repositories.ProbeOutcome
import to.bitkit.services.CoreService
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ProbingToolViewModelTest : BaseUnitTest() {
    private lateinit var sut: ProbingToolViewModel

    private val context = mock<Context>()
    private val coreService = mock<CoreService>()
    private val lightningRepo = mock<LightningRepo>()

    @Before
    fun setUp() {
        whenever(lightningRepo.lightningState).thenReturn(MutableStateFlow(LightningState()))

        sut = ProbingToolViewModel(
            context = context,
            bgDispatcher = testDispatcher,
            coreService = coreService,
            lightningRepo = lightningRepo,
        )
    }

    @Test
    fun `sendProbe uses node id from node URI`() = test {
        val nodeId = "021a7a31f03a9b49807eb18ef03046e264871a1d03cd4cb80d37265499d1b726b9"
        val nodeUri = "$nodeId@54.244.234.100:20319"
        val paymentId = "probe-payment-id"
        val paymentHash = "probe-payment-hash"

        whenever(lightningRepo.sendProbeForNode(nodeId, 42uL))
            .thenReturn(Result.success(ProbeDispatch(paymentIds = setOf(paymentId))))
        whenever(lightningRepo.waitForProbeOutcome(setOf(paymentId)))
            .thenReturn(
                Result.success(
                    ProbeOutcome.Success(
                        paymentId = paymentId,
                        paymentHash = paymentHash,
                        routeFeeMsat = null,
                    )
                )
            )

        sut.updateInvoice(nodeUri)
        sut.updateAmountSats("42")
        advanceUntilIdle()

        assertTrue(sut.uiState.value.isNodeId)

        sut.sendProbe()
        advanceUntilIdle()

        verifyBlocking(lightningRepo) { sendProbeForNode(nodeId, 42uL) }
    }

    @Test
    fun `an address-less request the decoder refuses is not probed`() = test {
        // bitkit-core refuses an address-less request whose amount the invoice does not state.
        val request = "bitcoin:?amount=0.001&lightning=lnbcrt1example"
        whenever(coreService.decode(request)).thenThrow(RuntimeException("InvalidAmount"))
        sut.updateInvoice(request)
        sut.updateAmountSats("42")
        advanceUntilIdle()

        sut.sendProbe()
        advanceUntilIdle()

        verifyBlocking(coreService, atLeastOnce()) { decode(request) }
        verifyBlocking(lightningRepo, never()) { sendProbeForInvoice(any(), any()) }
    }

    @Test
    fun `an LNURL service that gives no invoice in time is told as that`() = test {
        val lnurl = "lnurl1silent"
        val data = LnurlPayData(lnurl, "https://example.com", 1_000u, 100_000_000u, "[]", null, false, null)
        val timeout = LnurlInvoiceTimeoutError()
        whenever(coreService.decode(lnurl)).thenReturn(Scanner.LnurlPay(data))
        whenever(lightningRepo.fetchLnurlInvoice(any(), any(), anyOrNull())).thenReturn(Result.failure(timeout))
        sut.updateInvoice(lnurl)
        sut.updateAmountSats("42")
        advanceUntilIdle()

        sut.sendProbe()
        advanceUntilIdle()

        assertEquals(timeout.message, sut.uiState.value.probeResult?.errorMessage)
    }
}
