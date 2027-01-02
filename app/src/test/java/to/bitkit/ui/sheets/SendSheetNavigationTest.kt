package to.bitkit.ui.sheets

import android.content.Context
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.lifecycle.ViewModelStore
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavHostController
import androidx.navigation.compose.ComposeNavigator
import androidx.navigation.compose.composable
import androidx.navigation.createGraph
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import to.bitkit.models.NewTransactionSheetDetails
import to.bitkit.models.SendFailureDetails
import to.bitkit.repositories.ConnectivityState
import to.bitkit.repositories.EarlierSend
import to.bitkit.repositories.LightningState
import to.bitkit.repositories.SparkState
import to.bitkit.ui.LocalSettingsViewModel
import to.bitkit.ui.navigateTo
import to.bitkit.ui.screens.wallets.send.HwSendResult
import to.bitkit.ui.screens.wallets.send.HwSendViewModel
import to.bitkit.ui.screens.wallets.send.SEND_CONFIRM_RESET_RESULT_KEY
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.viewmodels.AppViewModel
import to.bitkit.viewmodels.QuickPayData
import to.bitkit.viewmodels.QuickPayRequest
import to.bitkit.viewmodels.SendEffect
import to.bitkit.viewmodels.SendEvent
import to.bitkit.viewmodels.SendMethod
import to.bitkit.viewmodels.SendUiState
import to.bitkit.viewmodels.SettingsViewModel
import to.bitkit.viewmodels.WalletViewModel
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

@Config(sdk = [34])
@RunWith(RobolectricTestRunner::class)
class SendSheetNavigationTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `the sheet tells when it shows a payment's result and when it no longer does`() {
        val effects = MutableSharedFlow<SendEffect>(extraBufferCapacity = 1)
        val app = mock<AppViewModel> {
            on { isOnline } doReturn MutableStateFlow(ConnectivityState.CONNECTED)
            on { sendUiState } doReturn MutableStateFlow(SendUiState())
            on { isSendWaitingForNode } doReturn MutableStateFlow(false)
            on { isPaidBySparkAlone } doReturn MutableStateFlow(false)
            on { isSendSwipeRunning } doReturn MutableStateFlow(false)
            on { sendEffect } doReturn effects
            on { quickPayData } doReturn MutableStateFlow(null)
        }
        val wallet = mock<WalletViewModel> {
            on { lightningState } doReturn MutableStateFlow(LightningState())
            on { sparkState } doReturn MutableStateFlow(SparkState())
            on { isRetryingLightningPayment } doReturn MutableStateFlow(false)
        }
        val hardware = mock<HwSendViewModel> { on { results } doReturn emptyFlow() }
        composeRule.setContent {
            AppThemeSurface { SendSheet(app, wallet, hardware, startDestination = SendRoute.Error()) }
        }
        composeRule.waitForIdle()
        val order = inOrder(app)
        order.verify(app).onPaymentResultShown(true)

        effects.tryEmit(SendEffect.NavigateToComingSoon)
        composeRule.waitForIdle()
        order.verify(app).onPaymentResultShown(false)
    }

    @Test
    fun `a switch of the balance that waits ends as soon as the sheet shows another screen`() {
        val effects = MutableSharedFlow<SendEffect>(extraBufferCapacity = 1)
        val app = mock<AppViewModel> {
            on { isOnline } doReturn MutableStateFlow(ConnectivityState.CONNECTED)
            on { sendUiState } doReturn MutableStateFlow(SendUiState())
            on { isSendWaitingForNode } doReturn MutableStateFlow(false)
            on { isPaidBySparkAlone } doReturn MutableStateFlow(false)
            on { isSendSwipeRunning } doReturn MutableStateFlow(false)
            on { sendEffect } doReturn effects
        }
        val wallet = mock<WalletViewModel> {
            on { lightningState } doReturn MutableStateFlow(LightningState())
            on { sparkState } doReturn MutableStateFlow(SparkState())
            on { isRetryingLightningPayment } doReturn MutableStateFlow(false)
        }
        val hardware = mock<HwSendViewModel> { on { results } doReturn emptyFlow() }
        lateinit var back: OnBackPressedDispatcher
        composeRule.setContent {
            back = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
            AppThemeSurface { SendSheet(app, wallet, hardware, startDestination = SendRoute.WithdrawConfirm) }
        }
        composeRule.waitForIdle()

        clearInvocations(app)
        effects.tryEmit(SendEffect.NavigateToComingSoon)
        composeRule.waitForIdle()
        verify(app).endFundingSourceWait()

        clearInvocations(app)
        composeRule.runOnUiThread { back.onBackPressed() }
        composeRule.waitForIdle()
        verify(app).endFundingSourceWait()
    }

    @Test
    fun `an error tries only the QuickPay again that failed there`() {
        val data = QuickPayData.Bolt11(sats = 500u, bolt11 = "lnbcrt1quickpay")
        val other = QuickPayRequest(data, lockGeneration = 0L, id = "other")
        // Another one is the current one already as the error opens.
        val request = MutableStateFlow<QuickPayRequest?>(other)
        val app = mock<AppViewModel> {
            on { isOnline } doReturn MutableStateFlow(ConnectivityState.CONNECTED)
            on { sendUiState } doReturn MutableStateFlow(SendUiState())
            on { isSendWaitingForNode } doReturn MutableStateFlow(false)
            on { isPaidBySparkAlone } doReturn MutableStateFlow(false)
            on { isSendSwipeRunning } doReturn MutableStateFlow(false)
            on { sendEffect } doReturn MutableSharedFlow()
            on { quickPayData } doReturn request
            on { retryQuickPay(anyOrNull()) } doAnswer { call ->
                val isCurrent = request.value?.id == call.getArgument<String?>(0)
                // The QuickPay screen that opens then shows none.
                if (isCurrent) request.value = null
                isCurrent
            }
        }
        val wallet = mock<WalletViewModel> {
            on { lightningState } doReturn MutableStateFlow(LightningState())
            on { sparkState } doReturn MutableStateFlow(SparkState())
            on { isRetryingLightningPayment } doReturn MutableStateFlow(false)
        }
        val hardware = mock<HwSendViewModel> { on { results } doReturn emptyFlow() }
        val error = SendRoute.Error(retryRoute = SendRetryRoute.QuickPay, quickPayId = "failed")
        composeRule.setContent {
            AppThemeSurface { SendSheet(app, wallet, hardware, startDestination = error) }
        }
        composeRule.waitForIdle()

        fun tryAgain() {
            ShadowSystemClock.advanceBy(1.seconds.toJavaDuration())
            composeRule.onNodeWithTag("Retry").performSemanticsAction(SemanticsActions.OnClick)
            composeRule.waitForIdle()
        }

        for (current in listOf(other, null)) {
            request.value = current
            tryAgain()
            assertEquals(current, request.value)
            verify(app, never()).setSendEvent(any())
            composeRule.onNodeWithTag("SendFailure").assertExists()
        }

        request.value = other.copy(id = "failed")
        tryAgain()
        verify(app).setSendEvent(SendEvent.ClearPayConfirmation)
        composeRule.onNodeWithTag("SendFailure").assertDoesNotExist()
    }

    @Test
    fun `the failure of a pending payment names what is tried again`() {
        val failure = SendFailureDetails("message", failureType = "Unknown", resetRoutingCachesOnRetry = false)
        val quickPay = SendRoute.Pending(
            paymentHash = "hash",
            amount = 500,
            walletId = "wallet0",
            retryRoute = SendRetryRoute.QuickPay,
            quickPayId = "failed",
        )
        for (pending in listOf(quickPay, SendRoute.Pending(paymentHash = "hash", amount = 500, walletId = "wallet0"))) {
            val error = pending.errorFromFailure(failure)

            assertEquals(pending.retryRoute, error.retryRoute)
            assertEquals(pending.quickPayId, error.quickPayId)
            assertEquals("message", error.message)
        }
    }

    @Test
    fun `back from a withdrawal with nothing before it closes the sheet`() {
        val app = mock<AppViewModel> {
            on { isOnline } doReturn MutableStateFlow(ConnectivityState.CONNECTED)
            on { sendUiState } doReturn MutableStateFlow(SendUiState())
            on { isSendWaitingForNode } doReturn MutableStateFlow(false)
            on { isPaidBySparkAlone } doReturn MutableStateFlow(false)
            on { isSendSwipeRunning } doReturn MutableStateFlow(false)
            on { sendEffect } doReturn MutableSharedFlow()
        }
        val wallet = mock<WalletViewModel> {
            on { lightningState } doReturn MutableStateFlow(LightningState())
            on { sparkState } doReturn MutableStateFlow(SparkState())
            on { isRetryingLightningPayment } doReturn MutableStateFlow(false)
        }
        val hardware = mock<HwSendViewModel> { on { results } doReturn emptyFlow() }
        composeRule.setContent {
            AppThemeSurface { SendSheet(app, wallet, hardware, startDestination = SendRoute.WithdrawConfirm) }
        }
        composeRule.waitForIdle()

        ShadowSystemClock.advanceBy(1.seconds.toJavaDuration())
        composeRule.onNodeWithTag("NavigationBack").performClick()
        composeRule.waitForIdle()

        verify(app).hideSheet()
    }

    @Test
    fun `a review that leaves doesn't let go of the sheet while the one in its place holds it`() {
        val effects = MutableSharedFlow<SendEffect>(extraBufferCapacity = 1)
        val send = MutableStateFlow(SendUiState())
        val app = mock<AppViewModel> {
            on { isOnline } doReturn MutableStateFlow(ConnectivityState.CONNECTED)
            on { sendUiState } doReturn send
            on { isSendWaitingForNode } doReturn MutableStateFlow(false)
            on { isPaidBySparkAlone } doReturn MutableStateFlow(false)
            on { isSendSwipeRunning } doReturn MutableStateFlow(true)
            on { sendEffect } doReturn effects
        }
        val wallet = mock<WalletViewModel> {
            on { lightningState } doReturn MutableStateFlow(LightningState())
            on { sparkState } doReturn MutableStateFlow(SparkState())
            on { isRetryingLightningPayment } doReturn MutableStateFlow(false)
        }
        val hardware = mock<HwSendViewModel> { on { results } doReturn emptyFlow() }
        val settings = mock<SettingsViewModel> {
            on { isPinEnabled } doReturn MutableStateFlow(false)
            on { isPinForPaymentsEnabled } doReturn MutableStateFlow(false)
            on { isBiometricEnabled } doReturn MutableStateFlow(false)
        }
        val locks = mutableListOf<Boolean>()
        composeRule.setContent {
            CompositionLocalProvider(LocalInspectionMode provides true, LocalSettingsViewModel provides settings) {
                AppThemeSurface {
                    SendSheet(
                        app,
                        wallet,
                        hardware,
                        startDestination = SendRoute.Confirm,
                        onConfirmLockChange = { locks += it },
                    )
                }
            }
        }
        composeRule.waitForIdle()
        assertEquals(false, locks.last())

        // Both are shown while the second takes the place of the first, and it pays by itself.
        composeRule.mainClock.autoAdvance = false
        effects.tryEmit(SendEffect.ShowPaykitConfirmation(SendRoute.Confirm, session = send.value.session))
        send.value = SendUiState(
            payMethod = SendMethod.LIGHTNING,
            isInitialSubscriptionPayment = true,
            initialSubscriptionPaymentAutoStartPending = true,
        )
        composeRule.mainClock.advanceTimeUntil { locks.last() }
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
        assertEquals(true, locks.last())

        effects.tryEmit(SendEffect.NavigateToComingSoon)
        composeRule.waitForIdle()
        assertEquals(false, locks.last())
    }

    @Test
    fun `a switch of an earlier send's asset changes nothing on the screen of the next one`() {
        val effects = MutableSharedFlow<SendEffect>(extraBufferCapacity = 1)
        val app = mock<AppViewModel> {
            on { isOnline } doReturn MutableStateFlow(ConnectivityState.CONNECTED)
            on { sendUiState } doReturn MutableStateFlow(SendUiState(session = 2L))
            on { isSendWaitingForNode } doReturn MutableStateFlow(false)
            on { isPaidBySparkAlone } doReturn MutableStateFlow(false)
            on { isSendSwipeRunning } doReturn MutableStateFlow(false)
            on { sendEffect } doReturn effects
        }
        val wallet = mock<WalletViewModel> {
            on { lightningState } doReturn MutableStateFlow(LightningState())
            on { sparkState } doReturn MutableStateFlow(SparkState())
            on { isRetryingLightningPayment } doReturn MutableStateFlow(false)
        }
        val hardware = mock<HwSendViewModel> { on { results } doReturn emptyFlow() }
        composeRule.setContent {
            AppThemeSurface { SendSheet(app, wallet, hardware, startDestination = SendRoute.WithdrawConfirm) }
        }
        composeRule.waitForIdle()

        effects.tryEmit(SendEffect.ShowPaykitConfirmation(SendRoute.Confirm, session = 1L))
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("NavigationBack").assertExists()
    }

    @Test
    fun `a hardware payment of an earlier send opens no screen over the one shown`() {
        val signed = MutableSharedFlow<HwSendResult>(extraBufferCapacity = 1)
        val late = listOf(
            HwSendResult("wallet0", "txid", 1_000uL, session = 1L),
            HwSendResult("wallet0", "txid", 1_000uL, isPending = true, session = 1L),
        )
        val app = mock<AppViewModel> {
            on { isOnline } doReturn MutableStateFlow(ConnectivityState.CONNECTED)
            on { sendUiState } doReturn MutableStateFlow(SendUiState(session = 2L))
            on { successSendUiState } doReturn MutableStateFlow(NewTransactionSheetDetails.EMPTY)
            on { isSendWaitingForNode } doReturn MutableStateFlow(false)
            on { isPaidBySparkAlone } doReturn MutableStateFlow(false)
            on { isSendSwipeRunning } doReturn MutableStateFlow(false)
            on { sendEffect } doReturn MutableSharedFlow()
            on { tellReplacedHardwareSend(any()) } doReturn true
        }
        val wallet = mock<WalletViewModel> {
            on { lightningState } doReturn MutableStateFlow(LightningState())
            on { sparkState } doReturn MutableStateFlow(SparkState())
            on { isRetryingLightningPayment } doReturn MutableStateFlow(false)
        }
        val hardware = mock<HwSendViewModel> { on { results } doReturn signed }
        composeRule.setContent {
            AppThemeSurface { SendSheet(app, wallet, hardware, startDestination = SendRoute.ComingSoon) }
        }
        composeRule.waitForIdle()

        for (result in late) {
            signed.tryEmit(result)
            composeRule.waitForIdle()
            verify(app).tellReplacedHardwareSend(result)
        }

        verify(app, never()).onSendSuccess(any(), any(), any(), any())
        verify(app, never()).onPaymentResultShown(true)
        verify(hardware, times(late.size)).completeBroadcast()
    }

    @Test
    fun `Send tells that a code was paid or is pending over Lightning and has one button`() {
        // There already when Send is drawn, as after picking a picture
        val state = MutableStateFlow(SendUiState(refusedByEarlierSend = EarlierSend.Paid("hash")))
        val app = mock<AppViewModel> {
            on { isOnline } doReturn MutableStateFlow(ConnectivityState.CONNECTED)
            on { sendUiState } doReturn state
            on { isSendWaitingForNode } doReturn MutableStateFlow(false)
            on { isPaidBySparkAlone } doReturn MutableStateFlow(false)
            on { isSendSwipeRunning } doReturn MutableStateFlow(false)
            on { sendEffect } doReturn MutableSharedFlow()
        }
        val wallet = mock<WalletViewModel> {
            on { lightningState } doReturn MutableStateFlow(LightningState())
            on { sparkState } doReturn MutableStateFlow(SparkState())
            on { isRetryingLightningPayment } doReturn MutableStateFlow(false)
        }
        val hardware = mock<HwSendViewModel> { on { results } doReturn emptyFlow() }
        composeRule.setContent {
            AppThemeSurface { SendSheet(app, wallet, hardware, startDestination = SendRoute.ComingSoon) }
        }
        val pendingText = "A Lightning payment for this invoice is still pending. " +
            "Paying again could result in a double payment."
        val texts = mapOf(
            EarlierSend.Paid("hash") to ("Already Paid" to "This invoice has already been paid via Lightning."),
            EarlierSend.Pending("hash") to ("Payment Pending" to pendingText),
        )
        for ((earlier, titleAndText) in texts) {
            val (title, text) = titleAndText
            clearInvocations(app)
            ShadowSystemClock.advanceBy(1.seconds.toJavaDuration())
            state.value = SendUiState(refusedByEarlierSend = earlier)
            composeRule.waitForIdle()
            composeRule.onNodeWithText(title).assertExists()
            composeRule.onNodeWithText(text).assertExists()
            composeRule.onNodeWithTag("DialogCancel").assertDoesNotExist()

            composeRule.onNodeWithTag("DialogConfirm").performClick()
            composeRule.waitForIdle()
            verify(app).onEarlierSendRead()

            state.value = SendUiState()
            composeRule.waitForIdle()
            composeRule.onNodeWithText(title).assertDoesNotExist()
        }
    }

    @Test
    fun `another code is entered on the screen the last one was entered on`() {
        val signing = arrayOf(SendRoute.Amount, SendRoute.Confirm, SendRoute.HardwareSign(0L))
        val cases = listOf(
            listOf(SendRoute.Recipient) to false,
            listOf(SendRoute.Recipient, *signing) to false,
            listOf(SendRoute.Recipient, SendRoute.Address) to true,
            listOf(SendRoute.Recipient, SendRoute.Address, *signing) to true,
            // The result of another send replaced every screen before it
            listOf(SendRoute.Success) to false,
        )
        for ((routes, isTyped) in cases) {
            val navController = NavHostController(ApplicationProvider.getApplicationContext<Context>()).apply {
                navigatorProvider.addNavigator(ComposeNavigator())
                graph = createGraph(startDestination = routes.first()) {
                    composable<SendRoute.Recipient> {}
                    composable<SendRoute.Address> {}
                    composable<SendRoute.Amount> {}
                    composable<SendRoute.Confirm> {}
                    composable<SendRoute.HardwareSign> {}
                    composable<SendRoute.Success> {}
                }
            }
            routes.drop(1).forEach { navController.navigateTo(it) }

            navController.returnToCodeEntry()

            val shown = requireNotNull(navController.currentDestination)
            assertEquals(isTyped, shown.hasRoute<SendRoute.Address>(), "$routes")
            assertEquals(!isTyped, shown.hasRoute<SendRoute.Recipient>(), "$routes")
            assertEquals(!isTyped, navController.previousBackStackEntry == null, "$routes")
        }
    }

    @Test
    fun `payment results stay visible after a stopped-node Spark payment reduces the balance`() {
        val navController = NavHostController(ApplicationProvider.getApplicationContext<Context>()).apply {
            navigatorProvider.addNavigator(ComposeNavigator())
            graph = createGraph(startDestination = SendRoute.Confirm) {
                composable<SendRoute.Confirm> {}
                composable<SendRoute.Pending> {}
                composable<SendRoute.Success> {}
                composable<SendRoute.Error> {}
            }
        }
        var spark = SparkState(isSupported = true, isReady = true, balanceSats = 100_000uL)
        fun waiting() = waitsForNode(
            isNodeRunning = false,
            hasAnyChannels = true,
            hasUsableChannels = false,
            sparkCanPay = sparkCanPayInvoice(SendMethod.LIGHTNING, 60_000uL, spark),
            destination = navController.currentDestination,
        )

        assertFalse(waiting())
        spark = spark.copy(balanceSats = 39_758uL)
        assertTrue(waiting())
        val results = listOf(
            SendRoute.Pending(paymentHash = "payment", amount = 60_000, walletId = "wallet0"),
            SendRoute.Success,
            SendRoute.Error(),
        )
        for (result in results) {
            navController.navigateTo(result)
            assertFalse(waiting())
            assertTrue(navController.popBackStack())
            assertTrue(waiting())
        }
    }

    @Test
    fun `recovery pin holds review only until returning to pending`() {
        val pending = SendRoute.Pending(paymentHash = "payment", amount = 1000, walletId = "wallet0")
        val navController = NavHostController(ApplicationProvider.getApplicationContext<Context>()).apply {
            navigatorProvider.addNavigator(ComposeNavigator())
            graph = createGraph(startDestination = pending) {
                composable<SendRoute.Pending> {}
                composable<SendRoute.Confirm> {}
                composable<SendRoute.PinCheck> {}
                composable<SendRoute.RecoveryPinCheck> {}
                composable<SendRoute.HardwareSign> {}
            }
        }
        val reviewRoutes = listOf(
            SendRoute.RecoveryPinCheck,
            SendRoute.Confirm,
            SendRoute.PinCheck,
            SendRoute.HardwareSign(0L),
        )
        for (route in reviewRoutes) {
            assertFalse(requireNotNull(navController.currentDestination).isPaymentReview())
            navController.navigateTo(route)
            assertTrue(requireNotNull(navController.currentDestination).isPaymentReview())
            assertTrue(navController.popBackStack())
            assertFalse(requireNotNull(navController.currentDestination).isPaymentReview())
        }
    }

    @Test
    fun `a payment's result is a sent, pending or failed page, and no page it can be made from`() {
        val navController = NavHostController(ApplicationProvider.getApplicationContext<Context>()).apply {
            navigatorProvider.addNavigator(ComposeNavigator())
            graph = createGraph(startDestination = SendRoute.Confirm) {
                composable<SendRoute.Confirm> {}
                composable<SendRoute.PinCheck> {}
                composable<SendRoute.HardwareSign> {}
                composable<SendRoute.QuickPay> {}
                composable<SendRoute.UsdtReview> {}
                composable<SendRoute.Pending> {}
                composable<SendRoute.Success> {}
                composable<SendRoute.Error> {}
            }
        }
        val routes = mapOf(
            SendRoute.PinCheck to false,
            SendRoute.HardwareSign(0L) to false,
            SendRoute.QuickPay to false,
            SendRoute.UsdtReview to false,
            SendRoute.Pending(paymentHash = "payment", amount = 1000, walletId = "wallet0") to true,
            SendRoute.Success to true,
            SendRoute.Error() to true,
        )
        for ((route, isResult) in routes) {
            assertFalse(requireNotNull(navController.currentDestination).isPaymentResult())
            navController.navigateTo(route)
            assertEquals(isResult, requireNotNull(navController.currentDestination).isPaymentResult(), "$route")
            assertTrue(navController.popBackStack())
        }
    }

    @Test
    fun `amount review discards confirmations while contact payments retain their previous screen`() {
        for (start in listOf(SendRoute.Confirm, SendRoute.Amount, SendRoute.ContactSelect)) {
            val navController = NavHostController(ApplicationProvider.getApplicationContext<Context>()).apply {
                navigatorProvider.addNavigator(ComposeNavigator())
                graph = createGraph(startDestination = start) {
                    composable<SendRoute.Confirm> {}
                    composable<SendRoute.ContactSelect> {}
                    composable<SendRoute.Amount> {}
                    composable<SendRoute.UsdtReview> {}
                }
            }
            navController.navigateToSendAmount(start)
            navController.navigateTo(SendRoute.UsdtReview)
            assertTrue(navController.popBackStack())
            assertTrue(navController.currentDestination?.hasRoute<SendRoute.Amount>() == true)
            repeat(2) {
                navController.navigateTo(SendRoute.Confirm)
                navController.navigateToSendAmount(start)
                assertTrue(navController.currentDestination?.hasRoute<SendRoute.Amount>() == true)
            }
            navController.popBackStack()
            if (start == SendRoute.ContactSelect) {
                assertTrue(navController.currentDestination?.hasRoute<SendRoute.ContactSelect>() == true)
            } else {
                assertNull(navController.currentDestination)
            }
        }
    }

    @Test
    fun `amount fallback after a pay from switch clears the replacing confirmation`() {
        val switches = listOf(SendRoute.UsdtReview to SendRoute.Confirm, SendRoute.Confirm to SendRoute.UsdtReview)
        for ((start, switched) in switches) {
            val navController = NavHostController(ApplicationProvider.getApplicationContext<Context>()).apply {
                navigatorProvider.addNavigator(ComposeNavigator())
                graph = createGraph(startDestination = start) {
                    composable<SendRoute.Confirm> {}
                    composable<SendRoute.Amount> {}
                    composable<SendRoute.UsdtReview> {}
                }
            }
            navController.navigateTo(switched) { popUpTo(start) { inclusive = true } }
            navController.navigateToSendAmount(start)
            assertTrue(navController.currentDestination?.hasRoute<SendRoute.Amount>() == true)
            navController.popBackStack()
            assertNull(navController.currentDestination)
        }
    }

    @Test
    fun `a payment to approve again returns from the hardware wallet to a review ready to swipe`() {
        for (opened in listOf(null, SendRoute.HardwareSign(0L))) {
            val navController = NavHostController(ApplicationProvider.getApplicationContext<Context>()).apply {
                setViewModelStore(ViewModelStore())
                navigatorProvider.addNavigator(ComposeNavigator())
                graph = createGraph(startDestination = SendRoute.Confirm) {
                    composable<SendRoute.Confirm> {}
                    composable<SendRoute.HardwareSign> {}
                }
            }
            opened?.let { navController.navigateTo(it) }

            navController.returnToSendConfirm()

            val review = checkNotNull(navController.currentBackStackEntry)
            assertTrue(review.destination.hasRoute<SendRoute.Confirm>())
            assertTrue(review.savedStateHandle.get<Boolean>(SEND_CONFIRM_RESET_RESULT_KEY) == true)
        }
    }

    @Test
    fun `the review of a link takes the place of a contact's USDT review`() {
        for (start in listOf(SendRoute.UsdtReview, SendRoute.Amount)) {
            val navController = NavHostController(ApplicationProvider.getApplicationContext<Context>()).apply {
                setViewModelStore(ViewModelStore())
                navigatorProvider.addNavigator(ComposeNavigator())
                graph = createGraph(startDestination = start) {
                    composable<SendRoute.Amount> {}
                    composable<SendRoute.Confirm> {}
                    composable<SendRoute.UsdtReview> {}
                }
            }
            navController.navigateTo(SendRoute.UsdtReview)

            navController.navigateToSendConfirm()

            assertTrue(navController.currentDestination?.hasRoute<SendRoute.Confirm>() == true, "$start")
            navController.popBackStack()
            val below = navController.currentDestination
            assertEquals(start == SendRoute.Amount, below?.hasRoute<SendRoute.Amount>() == true, "$start")
            assertFalse(below?.hasRoute<SendRoute.UsdtReview>() == true, "$start")
        }
    }

    @Test
    fun `pending clears earlier send screens after prepared amount review`() {
        for (start in listOf(SendRoute.Confirm, SendRoute.ContactSelect, SendRoute.Amount)) {
            val navController = NavHostController(ApplicationProvider.getApplicationContext<Context>()).apply {
                navigatorProvider.addNavigator(ComposeNavigator())
                graph = createGraph(startDestination = start) {
                    composable<SendRoute.Confirm> {}
                    composable<SendRoute.ContactSelect> {}
                    composable<SendRoute.Amount> {}
                    composable<SendRoute.Pending> {}
                }
            }
            navController.navigateToSendAmount(start)
            navController.navigateTo(SendRoute.Confirm)
            navController.navigateToSendPending(
                SendRoute.Pending(paymentHash = "payment", amount = 1000, walletId = "wallet0")
            )
            assertNull(navController.previousBackStackEntry)
            navController.popBackStack()
            assertNull(navController.currentDestination)
        }
    }
}
