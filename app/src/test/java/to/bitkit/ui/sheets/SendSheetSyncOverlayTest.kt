package to.bitkit.ui.sheets

import com.synonym.bitkitcore.LnurlWithdrawData
import org.junit.Test
import org.lightningdevkit.ldknode.NodeStatus
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import to.bitkit.models.NodeLifecycleState
import to.bitkit.repositories.LightningState
import to.bitkit.repositories.SparkState
import to.bitkit.utils.AppError
import to.bitkit.viewmodels.LnurlParams
import to.bitkit.viewmodels.PaykitRouteUi
import to.bitkit.viewmodels.QuickPayData
import to.bitkit.viewmodels.SendEvent
import to.bitkit.viewmodels.SendMethod
import to.bitkit.viewmodels.SendUiState
import to.bitkit.viewmodels.awaitsSavingsSync
import to.bitkit.viewmodels.needsNoChannel
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SendSheetSyncOverlayTest {
    private val funded = SparkState(isSupported = true, isReady = true, balanceSats = 100_000uL)

    @Test
    fun `a max quote reaches the view model only while amount entry is active`() {
        val quote = SendEvent.EstimateMaxRoutingFee("lnbcrt1quote", 100_000u)
        assertTrue(forwardsAmountEvent(quote, isAmountActive = true))
        assertFalse(forwardsAmountEvent(quote, isAmountActive = false))
        assertTrue(forwardsAmountEvent(SendEvent.AmountContinue, isAmountActive = false))
    }

    @Test
    fun `a savings send waits for the first on-chain sync`() {
        val savings = SendUiState(payMethod = SendMethod.ONCHAIN)

        assertTrue(savings.awaitsSavingsSync(hasSavingsHistory = false))
        assertFalse(savings.awaitsSavingsSync(hasSavingsHistory = true))
        assertFalse(savings.copy(payMethod = SendMethod.LIGHTNING).awaitsSavingsSync(hasSavingsHistory = false))
        assertFalse(savings.copy(hardwareWalletId = "jade").awaitsSavingsSync(hasSavingsHistory = false))
        assertFalse(savings.copy(isPreparedFeeReview = true).awaitsSavingsSync(hasSavingsHistory = false))
        assertFalse(savings.copy(paykitUsesUsdt = true).awaitsSavingsSync(hasSavingsHistory = false))
    }

    @Test
    fun `a wallet synced on an earlier run has savings history before this run syncs`() {
        val synced = mock<NodeStatus> { on { latestOnchainWalletSyncTimestamp } doReturn 1uL }
        val neverSynced = mock<NodeStatus> { on { latestOnchainWalletSyncTimestamp } doReturn null }
        val running = LightningState(nodeLifecycleState = NodeLifecycleState.Running)

        assertTrue(running.copy(nodeStatus = synced).hasSavingsHistory)
        assertFalse(running.copy(nodeStatus = synced).hasSyncedSavings)
        assertFalse(running.copy(nodeStatus = neverSynced).hasSavingsHistory)
        assertFalse(running.hasSavingsHistory)
        assertTrue(running.copy(nodeStatus = neverSynced, lastSuccessfulSyncAt = 1L).hasSavingsHistory)
        assertFalse(LightningState(nodeStatus = synced).hasSavingsHistory)
    }

    @Test
    fun `a request being prepared shows its review unless the node failed to start`() {
        val failed = NodeLifecycleState.ErrorStarting(AppError("unreachable"))

        assertTrue(showsReviewWhilePreparing(isPreparing = true, node = NodeLifecycleState.Starting))
        assertTrue(showsReviewWhilePreparing(isPreparing = true, node = NodeLifecycleState.Running))
        assertFalse(showsReviewWhilePreparing(isPreparing = true, node = failed))
        assertFalse(showsReviewWhilePreparing(isPreparing = false, node = NodeLifecycleState.Running))
    }

    @Test
    fun `savings confirm shows the overlay until the first sync, unless another source can be picked there`() {
        fun waits(
            isConfirmStep: Boolean = true,
            awaitsSavingsSync: Boolean = true,
            isContactPayment: Boolean = false,
            canSwitchFundingSource: Boolean = false,
        ) = waitsForSavingsSync(isConfirmStep, awaitsSavingsSync, isContactPayment, canSwitchFundingSource)

        assertTrue(waits())
        assertFalse(waits(awaitsSavingsSync = false))
        assertFalse(waits(isConfirmStep = false))
        assertFalse(waits(isContactPayment = true))
        assertFalse(waits(canSwitchFundingSource = true))
    }

    @Test
    fun `a paykit payment spark can pay waits for the node, but for no channel`() {
        fun waits(isNodeRunning: Boolean) = waitsForNode(
            isNodeRunning = isNodeRunning,
            hasAnyChannels = true,
            hasUsableChannels = false,
            sparkCanPay = true,
            isPaykitPayment = true,
        )

        assertTrue(waits(isNodeRunning = false))
        assertFalse(waits(isNodeRunning = true))
    }

    @Test
    fun `a contact's payment from savings to an address alone waits for the node, but for no channel`() {
        val onchain = SendUiState(payMethod = SendMethod.ONCHAIN, paykitRoute = PaykitRouteUi(onchainSats = 2_000uL))
        val withLightning = onchain.copy(paykitRoute = PaykitRouteUi(lightningSats = 2_000uL, onchainSats = 2_000uL))
        fun waits(state: SendUiState, isNodeRunning: Boolean = true) = waitsForNode(
            isNodeRunning = isNodeRunning,
            hasAnyChannels = true,
            hasUsableChannels = false,
            sparkCanPay = false,
            isPaykitPayment = state.paykitRoute != null,
            needsNoChannel = state.needsNoChannel,
        )

        assertFalse(waits(onchain))
        assertTrue(waits(onchain, isNodeRunning = false))
        assertTrue(waits(onchain.copy(payMethod = SendMethod.LIGHTNING)))
        assertTrue(waits(withLightning))
        assertTrue(waits(SendUiState(payMethod = SendMethod.ONCHAIN)))
    }

    @Test
    fun `a paykit payment spark alone can pay doesn't wait for the node`() {
        fun waits(sparkCanPay: Boolean) = waitsForNode(
            isNodeRunning = false,
            hasAnyChannels = false,
            hasUsableChannels = false,
            sparkCanPay = sparkCanPay,
            isPaykitPayment = true,
            sparkPaysAlone = true,
        )

        assertFalse(waits(sparkCanPay = true))
        assertTrue(waits(sparkCanPay = false))
    }

    @Test
    fun `a scanned invoice a ready funded spark can pay skips the wait for a stopped node`() {
        val sparkCanPay = sparkCanPayInvoice(SendMethod.LIGHTNING, 1_000uL, funded)

        assertTrue(sparkCanPay)
        assertFalse(waitsForNode(false, hasAnyChannels = true, hasUsableChannels = false, sparkCanPay = sparkCanPay))
        assertFalse(waitsForNode(true, hasAnyChannels = true, hasUsableChannels = false, sparkCanPay = sparkCanPay))
    }

    @Test
    fun `confirm and quick pay go ahead without the node when spark can pay`() {
        assertTrue(canSendWithoutWaiting(isNodeRunning = false, isHardwareWallet = false, sparkCanPay = true))
        assertFalse(canSendWithoutWaiting(isNodeRunning = false, isHardwareWallet = false, sparkCanPay = false))
        assertTrue(
            canSendWithoutWaiting(
                isNodeRunning = false,
                isHardwareWallet = false,
                sparkCanPay = false,
                isSubmitted = true,
            )
        )
        assertTrue(sparkCanPayQuickPay(QuickPayData.Bolt11(1_000uL, "lnbc1"), funded))
        assertFalse(sparkCanPayQuickPay(QuickPayData.Bolt11(1_000uL, "lnbc1"), funded.copy(isReady = false)))
    }

    @Test
    fun `on-chain, amountless and payments spark can't cover still wait for a stopped node`() {
        val cases = listOf(
            sparkCanPayInvoice(SendMethod.ONCHAIN, 1_000uL, funded),
            sparkCanPayInvoice(SendMethod.LIGHTNING, 0uL, funded),
            sparkCanPayInvoice(SendMethod.LIGHTNING, null, funded),
            sparkCanPayInvoice(SendMethod.LIGHTNING, 1_000uL, funded.copy(isReady = false)),
            sparkCanPayInvoice(SendMethod.LIGHTNING, 1_000uL, funded.copy(balanceSats = 1_000uL)),
        )

        cases.forEach { sparkCanPay ->
            assertFalse(sparkCanPay)
            assertTrue(waitsForNode(false, hasAnyChannels = false, hasUsableChannels = false, sparkCanPay))
        }
        assertFalse(waitsForNode(true, hasAnyChannels = false, hasUsableChannels = false, sparkCanPay = false))
        assertTrue(waitsForNode(true, hasAnyChannels = true, hasUsableChannels = false, sparkCanPay = false))
        assertFalse(waitsForNode(true, hasAnyChannels = true, hasUsableChannels = true, sparkCanPay = false))
    }

    @Test
    fun `recipient steps never wait for the node`() {
        // Coming Soon is Contact's fallback while Paykit is off, so it shows at once too
        listOf(
            SendRoute.Recipient,
            SendRoute.Address,
            SendRoute.ContactSelect,
            SendRoute.QrScanner,
            SendRoute.ComingSoon,
        ).forEach {
            assertTrue(isRecipientStep(it))
        }
        listOf(SendRoute.Amount, SendRoute.Confirm, SendRoute.QuickPay).forEach {
            assertFalse(isRecipientStep(it))
        }
    }

    @Test
    fun `an amountless invoice spark pays uses the entered amount`() {
        assertEquals(1_000uL, sendInvoiceSats(invoiceSats = 1_000uL, enteredSats = 5uL))
        assertEquals(5uL, sendInvoiceSats(invoiceSats = 0uL, enteredSats = 5uL))
        assertNull(sendInvoiceSats(invoiceSats = 0uL, enteredSats = 0uL))
        assertNull(sendInvoiceSats(invoiceSats = null, enteredSats = 5uL))
        assertTrue(sparkCanPayInvoice(SendMethod.LIGHTNING, sendInvoiceSats(0uL, 1_000uL), funded))
    }

    @Test
    fun `amount entry and its Max quote use the capacity of the available rails`() {
        assertEquals(40_000uL, lightningAmountLimit(100_000u, 40_000u, hasUsableChannels = false))
        assertEquals(40_000uL, lightningAmountLimit(0u, 40_000u, hasUsableChannels = false))
        assertEquals(40_000uL, lightningAmountLimit(0u, 40_000u, hasUsableChannels = true))
        assertEquals(100_000uL, lightningAmountLimit(100_000u, 40_000u, hasUsableChannels = true))
        assertEquals(100_000uL, lightningAmountLimit(100_000u, null, hasUsableChannels = true))
    }

    @Test
    fun `a withdrawal spark receives skips the wait for the node`() {
        val variable = withdraw(minWithdrawable = 1_000uL, maxWithdrawable = 50_000uL)
        val fixedSubSat = withdraw(minWithdrawable = 222_538uL, maxWithdrawable = 222_538uL)

        val fixedWholeSat = withdraw(minWithdrawable = 222_000uL, maxWithdrawable = 222_000uL)

        assertTrue(sparkTakesWithdraw(variable, funded, isNodeRunning = false))
        assertTrue(sparkTakesWithdraw(fixedWholeSat, funded, isNodeRunning = false))
        assertFalse(sparkTakesWithdraw(fixedSubSat, funded, isNodeRunning = false))
        assertFalse(sparkTakesWithdraw(withdraw(0uL, 500uL), funded, isNodeRunning = false))
        assertFalse(sparkTakesWithdraw(variable, funded.copy(isReady = false), isNodeRunning = false))
        assertFalse(sparkTakesWithdraw(null, funded, isNodeRunning = false))
        // A running node's channels may take it, so the sheet keeps its usual wait
        assertFalse(sparkTakesWithdraw(variable, funded, isNodeRunning = true))
    }

    private fun withdraw(minWithdrawable: ULong, maxWithdrawable: ULong) = LnurlParams.LnurlWithdraw(
        LnurlWithdrawData(
            uri = "lnurl",
            callback = "callback",
            k1 = "k1",
            defaultDescription = "desc",
            minWithdrawable = minWithdrawable,
            maxWithdrawable = maxWithdrawable,
            tag = "withdraw",
        )
    )

    private fun polls(running: Boolean, overlay: Boolean, any: Boolean, usable: Boolean, submitted: Boolean = false) =
        pollsChannels(
            isNodeRunning = running,
            isPastSubmission = submitted,
            shouldShowSyncOverlay = overlay,
            hasAnyChannels = any,
            hasUsableChannels = usable,
        )

    @Test
    fun `channels are polled while they reconnect even with the overlay off`() {
        assertTrue(polls(running = true, overlay = false, any = true, usable = false))
        assertFalse(polls(running = true, overlay = false, any = true, usable = false, submitted = true))
        assertTrue(polls(running = true, overlay = true, any = true, usable = false))
        assertFalse(polls(running = true, overlay = false, any = true, usable = true))
        assertFalse(polls(running = true, overlay = false, any = false, usable = false))
        assertFalse(polls(running = false, overlay = true, any = true, usable = false))
    }

    @Test
    fun `a submitted send keeps the overlay off until its result route`() {
        assertTrue(isPastSubmission(isPastReview = false, isSendSwipeRunning = true))
        assertTrue(isPastSubmission(isPastReview = true, isSendSwipeRunning = false))
        assertFalse(isPastSubmission(isPastReview = false, isSendSwipeRunning = false))
    }

    @Test
    fun `spark takes the amount of an amountless invoice only`() {
        assertTrue(sparkCanTakeAmount(SendMethod.LIGHTNING, 0uL, isLnurl = false, funded))
        assertFalse(sparkCanTakeAmount(SendMethod.LIGHTNING, 1_000uL, isLnurl = false, funded))
        assertFalse(sparkCanTakeAmount(SendMethod.LIGHTNING, null, isLnurl = false, funded))
        assertFalse(sparkCanTakeAmount(SendMethod.LIGHTNING, 0uL, isLnurl = true, funded))
        assertFalse(sparkCanTakeAmount(SendMethod.ONCHAIN, 0uL, isLnurl = false, funded))
        assertFalse(sparkCanTakeAmount(SendMethod.LIGHTNING, 0uL, isLnurl = false, funded.copy(isReady = false)))
        assertFalse(sparkCanTakeAmount(SendMethod.LIGHTNING, 0uL, isLnurl = false, funded.copy(balanceSats = 0uL)))
        assertFalse(sparkCanTakeAmount(SendMethod.LIGHTNING, 0uL, isLnurl = false, funded.copy(isExiting = true)))
    }
}
