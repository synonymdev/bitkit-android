package to.bitkit.ui.sheets

import org.junit.Test
import to.bitkit.repositories.SparkState
import to.bitkit.viewmodels.SendEvent
import to.bitkit.viewmodels.SendMethod
import to.bitkit.viewmodels.SendUiState
import to.bitkit.viewmodels.awaitsSavingsSync
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
    fun `a lightning payment waits only until spark is ready, one from savings never`() {
        assertTrue(waitsForSpark(isSparkReady = false))
        assertFalse(waitsForSpark(isSparkReady = true))
        assertFalse(waitsForSpark(isSparkReady = false, paysFromSavings = true))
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
    fun `a send goes ahead once spark is ready, and at once when it needs no spark or is submitted`() {
        fun goes(isHardware: Boolean = false, isSubmitted: Boolean = false, paysFromSavings: Boolean = false) =
            canSendWithoutWaiting(isSparkReady = false, isHardware, isSubmitted, paysFromSavings)

        assertFalse(goes())
        assertTrue(goes(isHardware = true))
        assertTrue(goes(isSubmitted = true))
        assertTrue(goes(paysFromSavings = true))
        assertTrue(canSendWithoutWaiting(isSparkReady = true, isHardwareWallet = false))
    }

    @Test
    fun `recipient steps never wait for spark`() {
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
    fun `the amount entry takes what spark can send now, and the maximum shown where spark takes no amount`() {
        val lower = funded.copy(balanceSats = 40_000uL)

        assertEquals(lower.sendableSats, lightningAmountLimit(100_000uL, lower, sparkTakesAmount = true))
        assertEquals(funded.sendableSats, lightningAmountLimit(0uL, funded, sparkTakesAmount = true))
        assertEquals(30_000uL, lightningAmountLimit(30_000uL, funded, sparkTakesAmount = false))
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
