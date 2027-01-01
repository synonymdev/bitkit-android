package to.bitkit.ui.sheets

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.data.keychain.Keychain
import to.bitkit.models.WalletScope
import to.bitkit.onchain.FakeOnchainSendWallet
import to.bitkit.onchain.OnchainOutpoint
import to.bitkit.onchain.OnchainPreparedReceipt
import to.bitkit.onchain.OnchainSendOutcome
import to.bitkit.onchain.PreparedOnchainSend
import to.bitkit.repositories.ActivityRepo
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.OnchainPreparedSender
import to.bitkit.repositories.OnchainSendAttempt
import to.bitkit.repositories.OnchainSendAttemptStore
import to.bitkit.repositories.OnchainSendCoordinator
import to.bitkit.repositories.PaykitPaymentProofRepo
import to.bitkit.repositories.PendingPaymentRepo
import to.bitkit.services.LightningService
import to.bitkit.test.readyOnchainReadiness
import to.bitkit.ui.LocalSettingsViewModel
import to.bitkit.ui.navigateTo
import to.bitkit.ui.screens.wallets.send.RECOVERY_PIN_CHECK_RESULT_KEY
import to.bitkit.ui.screens.wallets.send.RecoveryApproval
import to.bitkit.ui.screens.wallets.send.SendPendingScreen
import to.bitkit.ui.screens.wallets.send.SendPendingViewModel
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.viewmodels.SanityWarning
import to.bitkit.viewmodels.SettingsViewModel
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

@Config(application = Application::class, sdk = [34])
@RunWith(RobolectricTestRunner::class)
class SendPendingPinTest {
    private companion object {
        const val PENDING_ADDRESS = "bcrt1qpending"
        val PENDING_TXID = "a".repeat(64)
        val RETRY_TXID = "b".repeat(64)
        val NEXT_TXID = "c".repeat(64)
        val TIMEOUT = 5.seconds
    }

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private var savedAttempt: String? = null
    private val keychain = mock<Keychain>()
    private val node = mock<LightningService> { on { currentWalletIndex } doReturn 0 }
    private val store = OnchainSendAttemptStore(Dispatchers.Unconfined, keychain, node, Clock.System)
    private val coordinator = OnchainSendCoordinator(store, Sender(), FakeOnchainSendWallet(), Dispatchers.Unconfined)
    private val lightningRepo = mock<LightningRepo> {
        on { onchainSendAttemptUpdates } doReturn MutableStateFlow(0L)
        on { onchainSendWallet } doReturn FakeOnchainSendWallet()
    }
    private val activityRepo = mock<ActivityRepo>()
    private val proofRepo = mock<PaykitPaymentProofRepo>()
    private val settings = mock<SettingsViewModel> {
        on { isPinEnabled } doReturn MutableStateFlow(true)
        on { isPinForPaymentsEnabled } doReturn MutableStateFlow(true)
        on { isBiometricEnabled } doReturn MutableStateFlow(false)
    }
    private lateinit var walletScope: AutoCloseable
    private lateinit var viewModel: SendPendingViewModel
    private lateinit var navController: NavHostController

    @Before
    fun setUp() {
        walletScope = WalletScope.pushTestOverride("wallet0")
        whenever(keychain.loadString(eq(Keychain.Key.ONCHAIN_SEND_ATTEMPT.name), any())).thenAnswer { savedAttempt }
        whenever { keychain.upsertString(eq(Keychain.Key.ONCHAIN_SEND_ATTEMPT.name), any(), any()) }
            .doSuspendableAnswer { savedAttempt = it.getArgument(1) }
        whenever { lightningRepo.currentOnchainSendAttempt() }.doSuspendableAnswer { store.current() }
        whenever { proofRepo.isSparkExitFunding(any()) }.thenReturn(false)
        whenever { proofRepo.isSpentWithoutPayment(any()) }.thenReturn(false)
        whenever { proofRepo.isCancelWaiting(any(), any()) }.thenReturn(false)
        whenever { proofRepo.canCancelWithRemainingCoins(any()) }.thenReturn(false)
        whenever { proofRepo.onchainRequestHasEnded(any()) }.thenReturn(false)
        whenever { activityRepo.findActivityByPaymentId(any(), any(), any(), any(), any()) }
            .thenReturn(Result.failure(IllegalStateException("not found")))
        viewModel = SendPendingViewModel(
            PendingPaymentRepo(),
            activityRepo,
            lightningRepo,
            proofRepo,
            readyOnchainReadiness(),
            { mock() },
            mock {
                on { openPayments } doReturn MutableStateFlow(emptyList())
                onBlocking { refresh() } doReturn true
            },
        )
    }

    @After
    fun tearDown() = walletScope.close()

    @Test
    fun `a payment opened over the PIN of a pending one ends its retry`() {
        val payments = mapOf<String, NavHostController.() -> Unit>(
            "review" to { navigateToSendConfirm() },
            "amount" to { navigateToSendAmount(SendRoute.Recipient) },
            "quickpay" to { navigateOverSendApproval(SendRoute.QuickPay) },
            "withdraw" to { navigateOverSendApproval(SendRoute.WithdrawConfirm) },
        )
        runBlocking { sendPending() }
        setContent()
        for ((payment, open) in payments) {
            retryUntilPin()

            composeRule.runOnUiThread { navController.open() }
            composeRule.waitForIdle()

            assertFalse(viewModel.uiState.value.isRecovering, payment)
            assertNull(viewModel.uiState.value.recoveryApproval, payment)
            composeRule.runOnUiThread { navController.popBackStack() }
            composeRule.waitForIdle()
            assertTrue(navController.currentDestination?.hasRoute<SendRoute.Pending>() == true, payment)
        }
    }

    @Test
    fun `a payment opened over a pending one ends its retry at the fee and at a warning`() {
        runBlocking { sendPending() }
        setContent()
        for ((answered, step) in listOf(RecoveryApproval.Fee::class, RecoveryApproval.Warning::class).withIndex()) {
            retry(warnings = listOf(SanityWarning.FEE_OVER_10_USD))
            repeat(answered) { approve() }
            assertTrue(step.isInstance(viewModel.uiState.value.recoveryApproval), "$step")

            composeRule.runOnUiThread { navController.navigateToSendConfirm() }
            composeRule.waitForIdle()

            assertFalse(viewModel.uiState.value.isRecovering, "$step")
            assertNull(viewModel.uiState.value.recoveryApproval, "$step")
            composeRule.runOnUiThread { navController.popBackStack() }
            composeRule.waitForIdle()
            assertTrue(navController.currentDestination?.hasRoute<SendRoute.Pending>() == true, "$step")
        }
    }

    @Test
    fun `a savings payment opened over the PIN of a pending one goes out once that one is known`() {
        val pending = runBlocking { sendPending() }
        setContent()
        retryUntilPin()
        composeRule.runOnUiThread { navController.navigateToSendConfirm() }
        composeRule.waitForIdle()

        val sent = runBlocking {
            store.recordOutcome(pending.attemptId, OnchainSendOutcome.Accepted(PENDING_TXID), pending.walletIndex)
            store.markLocalFollowupComplete(pending.attemptId, pending.walletIndex)
            withTimeout(TIMEOUT) { coordinator.sendInitial(admit("bcrt1qnext")) }
        }

        assertEquals(OnchainSendOutcome.Accepted(NEXT_TXID), sent.getOrThrow())
    }

    @Test
    fun `a pending payment is retried with its PIN after another payment was opened over it`() {
        runBlocking { sendPending() }
        setContent()
        retryUntilPin()
        composeRule.runOnUiThread {
            navController.navigateToSendConfirm()
            navController.popBackStack()
        }
        composeRule.waitForIdle()

        retryUntilPin()
        composeRule.runOnUiThread {
            navController.previousBackStackEntry?.savedStateHandle?.set(RECOVERY_PIN_CHECK_RESULT_KEY, true)
            navController.popBackStack()
        }
        composeRule.waitForIdle()

        assertFalse(viewModel.uiState.value.isRecovering)
        assertEquals(RETRY_TXID, viewModel.uiState.value.currentTxid)
    }

    private fun setContent() {
        composeRule.setContent {
            navController = rememberNavController()
            val pending = SendRoute.Pending(PENDING_TXID, amount = 1_000L, walletId = WalletScope.default)
            AppThemeSurface {
                CompositionLocalProvider(LocalSettingsViewModel provides settings) {
                    NavHost(navController, pending) {
                        composable<SendRoute.Pending> {
                            SendPendingScreen(
                                paymentHash = PENDING_TXID,
                                amount = 1_000L,
                                isOnchain = true,
                                onPaymentSuccess = { _, _ -> },
                                onPaymentError = {},
                                onClose = {},
                                onViewDetails = {},
                                viewModel = viewModel,
                                retryOriginal = { _, _, _ -> error("unused") },
                                onRecovered = { _, _ -> },
                                savedStateHandle = it.savedStateHandle,
                                onNavigateToPin = { navController.navigateTo(SendRoute.RecoveryPinCheck) },
                                beginPaymentReview = { {} },
                            )
                        }
                        composable<SendRoute.RecoveryPinCheck> {}
                        composable<SendRoute.Confirm> {}
                        composable<SendRoute.Amount> {}
                        composable<SendRoute.QuickPay> {}
                        composable<SendRoute.WithdrawConfirm> {}
                        composable<SendRoute.Error> {}
                    }
                }
            }
        }
        composeRule.waitForIdle()
    }

    /** Sends the pending payment again, up to the PIN. */
    private fun retryUntilPin() {
        retry()
        approve()
        assertEquals(RecoveryApproval.Pin, viewModel.uiState.value.recoveryApproval)
        assertTrue(navController.currentDestination?.hasRoute<SendRoute.RecoveryPinCheck>() == true)
    }

    private fun approve() {
        composeRule.runOnUiThread { viewModel.answerRecoveryApproval(true) }
        composeRule.waitForIdle()
    }

    /** Sends the pending payment again, up to its first approval. */
    private fun retry(warnings: List<SanityWarning> = emptyList()) {
        composeRule.runOnUiThread {
            viewModel.retryOriginal(2uL) { attempt, feeRate ->
                coordinator.retryOriginal(
                    attemptId = attempt.attemptId,
                    walletId = attempt.walletId,
                    feeRateSatsPerVByte = feeRate,
                    approvePrepared = {
                        viewModel.approveRecoveryFee(it, warnings, requiresPin = true, useBiometrics = false)
                    },
                ) {}
            }
        }
        composeRule.waitForIdle()
    }

    /** Sends a payment that the network may have or not. */
    private suspend fun sendPending(): OnchainSendAttempt {
        val outcome = coordinator.sendInitial(admit(PENDING_ADDRESS)).getOrThrow()
        assertEquals(OnchainSendOutcome.Unknown(PENDING_TXID), outcome)
        return checkNotNull(store.current())
    }

    private suspend fun admit(address: String) = store.admit(
        walletId = WalletScope.default,
        requestId = null,
        orderId = null,
        address = address,
        amountSats = 1_000uL,
        isMaxAmount = false,
        feeRateSatsPerVByte = 1uL,
        isTransfer = false,
        channelId = null,
        tags = emptyList(),
        beforeSendAttempt = {},
    )

    private class Sender : OnchainPreparedSender {
        override suspend fun prepareInitial(attempt: OnchainSendAttempt) = if (attempt.address == PENDING_ADDRESS) {
            prepared(attempt, OnchainSendOutcome.Unknown(PENDING_TXID), PENDING_TXID)
        } else {
            prepared(attempt, OnchainSendOutcome.Accepted(NEXT_TXID), NEXT_TXID)
        }

        override suspend fun prepareRecovery(
            attempt: OnchainSendAttempt,
            feeRateSatsPerVByte: ULong,
            paymentDeadlineAt: Instant?,
        ) = prepared(attempt, OnchainSendOutcome.Accepted(RETRY_TXID), RETRY_TXID)

        private fun prepared(attempt: OnchainSendAttempt, outcome: OnchainSendOutcome, txid: String) =
            PreparedOnchainSend(
                OnchainPreparedReceipt(
                    txid = txid,
                    inputs = listOf(OnchainOutpoint("d".repeat(64), 0u)),
                    address = attempt.address,
                    amountSats = attempt.amountSats,
                    miningFeeSats = 50uL,
                )
            ) {
                it()
                outcome
            }
    }
}
