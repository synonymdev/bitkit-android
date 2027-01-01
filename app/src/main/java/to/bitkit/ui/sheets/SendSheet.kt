package to.bitkit.ui.sheets

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import androidx.navigation.NavDestination
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import to.bitkit.R
import to.bitkit.ext.getSatsPerVByteFor
import to.bitkit.ext.isFixedAmount
import to.bitkit.ext.supportPaymentRequest
import to.bitkit.ext.toSendFailureDetails
import to.bitkit.ext.withPaymentReview
import to.bitkit.models.MSat
import to.bitkit.models.NewTransactionSheetDetails
import to.bitkit.models.NewTransactionSheetDirection
import to.bitkit.models.NewTransactionSheetType
import to.bitkit.models.NodeLifecycleState
import to.bitkit.models.PubkyProfile
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.models.SendFailureDetails
import to.bitkit.models.WalletScope
import to.bitkit.repositories.ConnectivityState
import to.bitkit.repositories.PaykitPaymentRequest
import to.bitkit.repositories.PaykitSubscriptionId
import to.bitkit.repositories.SparkState
import to.bitkit.ui.LocalBalances
import to.bitkit.ui.components.ConnectionIssuesView
import to.bitkit.ui.components.SyncNodeVariant
import to.bitkit.ui.components.SyncNodeView
import to.bitkit.ui.navigateTo
import to.bitkit.ui.scaffold.SheetTopBar
import to.bitkit.ui.screens.scanner.QrScanningScreen
import to.bitkit.ui.screens.subscriptions.SubscriptionFirstPaymentProgress
import to.bitkit.ui.screens.subscriptions.SubscriptionSuccess
import to.bitkit.ui.screens.subscriptions.contactFor
import to.bitkit.ui.screens.wallets.send.AddTagScreen
import to.bitkit.ui.screens.wallets.send.HwSendSignScreen
import to.bitkit.ui.screens.wallets.send.HwSendViewModel
import to.bitkit.ui.screens.wallets.send.PIN_CHECK_RESULT_KEY
import to.bitkit.ui.screens.wallets.send.RECOVERY_PIN_CHECK_RESULT_KEY
import to.bitkit.ui.screens.wallets.send.SEND_CONFIRM_RESET_RESULT_KEY
import to.bitkit.ui.screens.wallets.send.SendAddressScreen
import to.bitkit.ui.screens.wallets.send.SendAmountScreen
import to.bitkit.ui.screens.wallets.send.SendCoinSelectionScreen
import to.bitkit.ui.screens.wallets.send.SendConfirmContent
import to.bitkit.ui.screens.wallets.send.SendConfirmScreen
import to.bitkit.ui.screens.wallets.send.SendContactSelectScreen
import to.bitkit.ui.screens.wallets.send.SendContactSelectViewModel
import to.bitkit.ui.screens.wallets.send.SendErrorScreen
import to.bitkit.ui.screens.wallets.send.SendFeeCustomScreen
import to.bitkit.ui.screens.wallets.send.SendFeeRateScreen
import to.bitkit.ui.screens.wallets.send.SendFeeViewModel
import to.bitkit.ui.screens.wallets.send.SendPendingScreen
import to.bitkit.ui.screens.wallets.send.SendPendingViewModel
import to.bitkit.ui.screens.wallets.send.SendPinCheckScreen
import to.bitkit.ui.screens.wallets.send.SendQuickPayScreen
import to.bitkit.ui.screens.wallets.send.SendRecipientScreen
import to.bitkit.ui.screens.wallets.usdt.PaykitUsdtReview
import to.bitkit.ui.screens.wallets.withdraw.WithdrawConfirmScreen
import to.bitkit.ui.screens.wallets.withdraw.WithdrawErrorScreen
import to.bitkit.ui.settings.support.SupportScreen
import to.bitkit.ui.shared.modifiers.sheetHeight
import to.bitkit.ui.shared.util.gradientBackground
import to.bitkit.ui.utils.ScreenDeepLinks
import to.bitkit.ui.utils.composableWithDefaultTransitions
import to.bitkit.ui.utils.navigationWithDefaultTransitions
import to.bitkit.viewmodels.AppViewModel
import to.bitkit.viewmodels.LnurlParams
import to.bitkit.viewmodels.QuickPayData
import to.bitkit.viewmodels.SavingsWait
import to.bitkit.viewmodels.SendEffect
import to.bitkit.viewmodels.SendEvent
import to.bitkit.viewmodels.SendMethod
import to.bitkit.viewmodels.SendUiState
import to.bitkit.viewmodels.WalletViewModel
import to.bitkit.viewmodels.awaitsSavingsSync
import kotlin.time.Duration.Companion.seconds

private const val HARDWARE_SEND_FALLBACK_SATS_PER_VBYTE = 3uL

/** A peer reconnecting makes a channel usable again without any node event, so the sheet polls. */
private val CHANNELS_REFRESH_INTERVAL = 1.seconds

/** Whether Spark can pay a Lightning invoice's amount: its own, or for an amountless one the amount entered. */
internal fun sparkCanPayInvoice(payMethod: SendMethod, invoiceSats: ULong?, sparkState: SparkState): Boolean =
    payMethod == SendMethod.LIGHTNING && invoiceSats != null && invoiceSats > 0uL && sparkState.canSend(invoiceSats)

/**
 * The amount Spark would pay for the scanned invoice: its own amount, or for an amountless one the amount entered, so
 * the review of an amountless invoice Spark can pay goes ahead without the node too.
 */
internal fun sendInvoiceSats(invoiceSats: ULong?, enteredSats: ULong): ULong? =
    invoiceSats?.takeIf { it > 0uL } ?: enteredSats.takeIf { invoiceSats != null && it > 0uL }

/**
 * Whether the amount of an amountless Lightning invoice can be entered without the node: Spark can send, so an amount
 * within its balance pays without channels. An LNURL payment still waits for the node.
 */
internal fun sparkCanTakeAmount(
    payMethod: SendMethod,
    invoiceSats: ULong?,
    isLnurl: Boolean,
    sparkState: SparkState,
): Boolean = payMethod == SendMethod.LIGHTNING && invoiceSats == 0uL && !isLnurl &&
    sparkState.isUsable && sparkState.sendableSats > 0uL

/** Until a channel is usable only Spark pays, so Available stays at Spark's limit while channels reconnect. */
internal fun lightningAmountLimit(cachedMax: ULong, sparkMax: ULong?, hasUsableChannels: Boolean): ULong = when {
    sparkMax == null -> cachedMax
    hasUsableChannels -> maxOf(cachedMax, sparkMax)
    else -> sparkMax
}

/**
 * Whether Spark takes an LNURL withdrawal while the node isn't running: it receives any whole-sat amount of at least a
 * sat, so a withdrawal under a sat, or a fixed amount with a sub-sat part, waits for the node's channels. A running
 * node's channels may take it instead.
 */
internal fun sparkTakesWithdraw(lnurl: LnurlParams?, sparkState: SparkState, isNodeRunning: Boolean): Boolean {
    val withdraw = (lnurl as? LnurlParams.LnurlWithdraw)?.data ?: return false
    val isWholeSat = withdraw.maxWithdrawable >= MSat.PER_SAT &&
        (!withdraw.isFixedAmount() || withdraw.maxWithdrawable % MSat.PER_SAT == 0uL)
    return !isNodeRunning && sparkState.isUsable && isWholeSat
}

/** Whether Spark can pay a Quick Pay invoice; an LNURL one still waits for the node. */
internal fun sparkCanPayQuickPay(data: QuickPayData, sparkState: SparkState): Boolean =
    data is QuickPayData.Bolt11 && sparkCanPayInvoice(SendMethod.LIGHTNING, data.sats, sparkState)

/**
 * Whether a send can go ahead now: the node runs, a hardware wallet signs it, or Spark pays it without the node. A send
 * already submitted keeps its progress, since Spark's balance can drop below it before the result arrives.
 */
internal fun canSendWithoutWaiting(
    isNodeRunning: Boolean,
    isHardwareWallet: Boolean,
    sparkCanPay: Boolean,
    isSubmitted: Boolean = false,
    paysFromSavings: Boolean = false,
): Boolean = isNodeRunning || isHardwareWallet || sparkCanPay || isSubmitted || paysFromSavings

/**
 * A Lightning payment Spark can pay goes ahead without the node. Otherwise the node must run, and with channels a
 * payment waits for a usable one. With no channels at all there is nothing to sync into, so validation reports the
 * missing capacity instead.
 */
internal fun waitsForNode(
    isNodeRunning: Boolean,
    hasAnyChannels: Boolean,
    hasUsableChannels: Boolean,
    sparkCanPay: Boolean,
    destination: NavDestination? = null,
    paysFromSavings: Boolean = false,
): Boolean {
    if (paysFromSavings) return false
    if (destination?.hasRoute<SendRoute.Pending>() == true ||
        destination?.hasRoute<SendRoute.Success>() == true ||
        destination?.hasRoute<SendRoute.Error>() == true
    ) {
        return false
    }
    if (sparkCanPay) return false
    if (!isNodeRunning) return true
    return hasAnyChannels && !hasUsableChannels
}

/**
 * Savings Confirm has no coins or fee to approve before the wallet's first sync, so it waits behind the overlay.
 * Confirm stays open when the payer can pick another funding source there, as for a contact payment or with a funded
 * hardware wallet; its swipe waits instead.
 */
internal fun waitsForSavingsSync(
    isConfirmStep: Boolean,
    awaitsSavingsSync: Boolean,
    isContactPayment: Boolean,
    canSwitchFundingSource: Boolean,
): Boolean =
    isConfirmStep && awaitsSavingsSync && !isContactPayment && !canSwitchFundingSource

/**
 * Whether the sheet shows a payment's wait for savings. A request that is prepared has its own progress at first. The
 * wait is always one of a payment that is still to be reviewed, so it also shows over the result of an earlier one, and
 * only a payment that is being sent keeps its progress.
 */
internal fun showsSavingsWait(wait: SavingsWait, isPreparingRequest: Boolean, isSending: Boolean): Boolean =
    !isSending && (wait == SavingsWait.LONG || wait == SavingsWait.STARTED && !isPreparingRequest)

/** The steps that pick a recipient, which never wait for the node. Coming Soon is Contact's Paykit-off fallback. */
private val recipientRoutes = setOf(
    SendRoute.Recipient::class,
    SendRoute.Address::class,
    SendRoute.ContactSelect::class,
    SendRoute.QrScanner::class,
    SendRoute.ComingSoon::class,
)

/**
 * Whether [route] comes before a payment is decoded: choosing, scanning or typing a recipient. Nothing there needs the
 * node, and a Lightning invoice Spark can pay must reach it, so the sync overlay waits for the next step.
 */
internal fun isRecipientStep(route: SendRoute): Boolean = route::class in recipientRoutes

internal fun NavDestination.isRecipientStep(): Boolean = recipientRoutes.any { hasRoute(it) }

/** Suspends until [entry] leaves the back stack, the moment a pop commits. */
internal suspend fun NavController.awaitPopped(entry: NavBackStackEntry) {
    val route = checkNotNull(entry.destination.route)
    currentBackStackEntryFlow.first {
        runCatching { getBackStackEntry(route) }.getOrNull()?.id != entry.id
    }
}

/**
 * A Max quote from an Amount screen already left (still composed while it animates out) must not reprice the amount
 * Continue accepted, or it can disable Confirm without a word.
 */
internal fun forwardsAmountEvent(event: SendEvent, isAmountActive: Boolean): Boolean =
    event !is SendEvent.EstimateMaxRoutingFee || isAmountActive

/** Whether [this] comes after a payment was submitted, where waiting for the node no longer applies. */
internal fun NavDestination.isPastReview(): Boolean =
    hasRoute<SendRoute.Pending>() || hasRoute<SendRoute.Success>() || hasRoute<SendRoute.Error>() ||
        hasRoute<SendRoute.WithdrawError>() || hasRoute<SendRoute.QuickPay>()

/** A send Confirm submitted keeps its progress visible: Spark's balance can drop before the result route arrives. */
internal fun isPastSubmission(isPastReview: Boolean, isSendSwipeRunning: Boolean): Boolean =
    isPastReview || isSendSwipeRunning

/**
 * Whether the sheet polls channels: while its overlay waits for a usable one, and while a running node's channels
 * reconnect behind Amount, whose Spark cap lifts only once the list shows a usable channel. A submitted send has
 * nothing left that reads them.
 */
internal fun pollsChannels(
    isNodeRunning: Boolean,
    isPastSubmission: Boolean,
    shouldShowSyncOverlay: Boolean,
    hasAnyChannels: Boolean,
    hasUsableChannels: Boolean,
): Boolean = isNodeRunning && !isPastSubmission && (shouldShowSyncOverlay || hasAnyChannels && !hasUsableChannels)

internal fun NavDestination.isPaymentReview(): Boolean =
    hasRoute<SendRoute.Confirm>() || hasRoute<SendRoute.PinCheck>() ||
        hasRoute<SendRoute.RecoveryPinCheck>() || hasRoute<SendRoute.HardwareSign>()

private fun NavDestination.isOtherReview(): Boolean =
    hasRoute<SendRoute.QuickPay>() || hasRoute<SendRoute.WithdrawConfirm>() || hasRoute<SendRoute.WithdrawError>()

/** The hardware wallet that signs [send], or null once that is another send than this screen was opened for. */
internal fun SendRoute.HardwareSign.walletId(send: SendUiState): String? =
    send.hardwareWalletId.takeIf { send.session == session }

/** Shows the review, ready for a swipe also when a payment link opens it over the one that was swiped. */
internal fun NavController.navigateToSendConfirm(isUsdtBusy: Boolean = false) {
    leaveSendApproval(isUsdtBusy)
    // QuickPay and a withdrawal have their own screen, whose place this one takes.
    if (currentDestination?.isOtherReview() == true) return replaceSendConfirmation(SendRoute.Confirm)
    returnToSendConfirm()
    navigateTo(SendRoute.Confirm)
}

internal fun NavController.navigateToCoinSelection() {
    currentBackStackEntry?.savedStateHandle?.set(SEND_CONFIRM_RESET_RESULT_KEY, true)
    navigateTo(SendRoute.CoinSelection)
}

/** Shows [route] after a failed swipe, resetting the confirmation it covers so Back finds it ready to swipe. */
internal fun NavController.navigateToSendError(route: SendRoute.Error) {
    currentBackStackEntry?.takeIf { it.destination.hasRoute<SendRoute.Confirm>() }
        ?.savedStateHandle
        ?.set(SEND_CONFIRM_RESET_RESULT_KEY, true)
    navigateTo(route)
}

/** Goes back to the review from the screens a swipe opened, if one is shown, and resets it for another swipe. */
internal fun NavController.returnToSendConfirm() {
    if (currentBackStackEntry?.destination?.isPaymentReview() == true) {
        popBackStack(SendRoute.Confirm, inclusive = false)
    }
    currentBackStackEntry?.takeIf { it.destination.hasRoute<SendRoute.Confirm>() }
        ?.savedStateHandle
        ?.set(SEND_CONFIRM_RESET_RESULT_KEY, true)
}

/** Goes back to the amount of the send under review, if it has one. One below a running USDT payment isn't its own. */
@Suppress("RestrictedApi")
internal fun NavController.popToSendAmount(): Boolean {
    val screens = currentBackStack.value.map { it.destination }
    val isOwn = screens.indexOfLast { it.hasRoute<SendRoute.Amount>() } >
        screens.indexOfLast { it.hasRoute<SendRoute.UsdtReview>() }
    return isOwn && popBackStack(SendRoute.Amount, inclusive = false)
}

/** Goes back from the review to its amount or, without one, to the screen below. */
internal fun NavController.leaveSendConfirm(): Boolean = popToSendAmount() || popBackStack()

/** Shows [route] in place of the review, QuickPay or withdrawal there is, so Back never returns to its stale terms. */
private fun NavController.replaceSendConfirmation(route: SendRoute) {
    // Everything over the review of a USDT payment goes. Another USDT payment gets its own review, so not navigateTo.
    if (isUsdtPaymentOpen()) return navigate(route) { popUpTo(SendRoute.UsdtReview) }
    val replaced = listOf(SendRoute.Confirm, SendRoute.QuickPay, SendRoute.WithdrawConfirm)
        .firstOrNull { runCatching { getBackStackEntry(it) }.isSuccess }
    navigateTo(route) { replaced?.let { popUpTo(it) { inclusive = true } } }
}

/** Shows [route] in place of the other asset's confirmation, so Back never returns to its stale terms. */
internal fun NavController.switchSendConfirmation(route: SendRoute, isUsdtBusy: Boolean = false) {
    // Back has left the switched payment already. The one under way that is shown again stays as it is.
    if (isUsdtBusy && currentDestination?.hasRoute<SendRoute.UsdtReview>() == true) return
    val replaced = if (route == SendRoute.Confirm) SendRoute.UsdtReview else SendRoute.Confirm
    // The review of a USDT payment under way may be below. It stays, and another one is its own, so not navigateTo.
    val isReplaced = currentDestination?.hasRoute(replaced::class) == true
    navigate(route) { if (isReplaced) popUpTo(replaced) { inclusive = true } }
}

internal fun NavController.navigateToSendAmount(startDestination: SendRoute, isUsdtBusy: Boolean = false) {
    leaveSendApproval(isUsdtBusy)
    if (isUsdtPaymentOpen()) return replaceSendConfirmation(SendRoute.Amount)
    if (popBackStack(SendRoute.Amount, inclusive = false)) return
    if (startDestination == SendRoute.Confirm || startDestination == SendRoute.UsdtReview) {
        // A Pay From switch may have replaced the starting confirmation, so clear whichever one is there.
        navigateTo(SendRoute.Amount) { popUpTo(graph.id) }
    } else {
        replaceSendConfirmation(SendRoute.Amount)
    }
}

/** Shows [route] in place of the review, PIN or signing of the send before it. */
internal fun NavController.navigateOverSendApproval(route: SendRoute, isUsdtBusy: Boolean = false) {
    val shown = currentBackStackEntry
    leaveSendApproval(isUsdtBusy)
    // QuickPay that is shown takes the next payment itself. One that only comes back to light doesn't.
    val isReused = route == SendRoute.QuickPay && currentBackStackEntry?.id == shown?.id
    if (isReused && currentDestination?.hasRoute<SendRoute.QuickPay>() == true) return navigateTo(route)
    if (route == SendRoute.QuickPay && !isUsdtPaymentOpen()) leavePayableScreens()
    replaceSendConfirmation(route)
}

/**
 * Whether a USDT payment is under way, also below other screens: [leaveSendApproval] keeps no other USDT review. The
 * payment ends with its review, so nothing may close that.
 */
private fun NavController.isUsdtPaymentOpen(): Boolean =
    runCatching { getBackStackEntry(SendRoute.UsdtReview) }.isSuccess

/** Leaves every screen that can pay, as what QuickPay pays is paid by QuickPay alone. */
private fun NavController.leavePayableScreens() {
    while (popBackStack(SendRoute.Amount, inclusive = true)) Unit
    while (popBackStack(SendRoute.Confirm, inclusive = true)) Unit
    while (popBackStack<SendRoute.Error>(inclusive = true)) Unit
}

private fun NavController.leaveSendApproval(isUsdtBusy: Boolean) {
    // An error goes with its send. The USDT review it covered can't tell whether its payment is under way, so it stays.
    val hadError = currentDestination?.hasRoute<SendRoute.Error>() == true
    if (hadError) popBackStack()
    val shown = currentDestination ?: return
    when {
        // Every other Savings payment waits for as long as a pending one asks for an approval.
        shown.hasRoute<SendRoute.Pending>() ->
            currentBackStackEntry?.savedStateHandle?.set(RECOVERY_PIN_CHECK_RESULT_KEY, false)

        shown.hasRoute<SendRoute.RecoveryPinCheck>() -> cancelRecoveryPinCheck()
        shown.hasRoute<SendRoute.PinCheck>() || shown.hasRoute<SendRoute.HardwareSign>() -> popBackStack()
        shown.hasRoute<SendRoute.FeeRate>() || shown.hasRoute<SendRoute.FeeCustom>() ||
            shown.hasRoute<SendRoute.AddTag>() -> popBackStack(SendRoute.Confirm, inclusive = false)

        // A payment under way ends with its review, which then stays to show the result.
        shown.hasRoute<SendRoute.UsdtReview>() && !isUsdtBusy && !hadError -> popBackStack()
    }
}

/** Leaves the PIN of a pending payment, whose retry waits for an answer and ends with this one. */
private fun NavController.cancelRecoveryPinCheck() {
    previousBackStackEntry?.savedStateHandle?.set(RECOVERY_PIN_CHECK_RESULT_KEY, false)
    popBackStack()
}

internal fun NavController.navigateToSendPending(route: SendRoute.Pending) {
    navigateTo(route) { popUpTo(graph.id) { inclusive = true } }
}

@Composable
@Suppress("CyclomaticComplexMethod")
fun SendSheet(
    appViewModel: AppViewModel,
    walletViewModel: WalletViewModel,
    hwSendViewModel: HwSendViewModel,
    startDestination: SendRoute = SendRoute.Recipient,
    hardwareWalletId: String? = null,
    preparingRequest: PaykitPaymentRequest? = null,
    onConfirmLockChange: (Boolean) -> Unit = {},
) {
    val context = LocalContext.current
    val navController = rememberNavController()
    val entry by navController.currentBackStackEntryAsState()
    val connectivityState by appViewModel.isOnline.collectAsStateWithLifecycle()
    val isOffline by remember { derivedStateOf { connectivityState != ConnectivityState.CONNECTED } }
    val lightningState by walletViewModel.lightningState.collectAsStateWithLifecycle()
    val sendUiState by appViewModel.sendUiState.collectAsStateWithLifecycle()
    val isWaitingForNode by appViewModel.isSendWaitingForNode.collectAsStateWithLifecycle()
    val isSendSwipeRunning by appViewModel.isSendSwipeRunning.collectAsStateWithLifecycle()
    val contacts by appViewModel.pubkyContacts.collectAsStateWithLifecycle()
    var routingCacheResetAttempted by rememberSaveable(startDestination) { mutableStateOf(false) }

    val hasAnyChannels = lightningState.channels.isNotEmpty()
    val hasSavingsHistory by appViewModel.hasSavingsHistory.collectAsStateWithLifecycle()
    val paysFromSavings = sendUiState.payMethod == SendMethod.ONCHAIN
    val awaitsSavingsSync = sendUiState.awaitsSavingsSync(hasSavingsHistory)
    val sparkState by walletViewModel.sparkState.collectAsStateWithLifecycle()
    val invoiceSats = sendUiState.decodedInvoice?.amountSatoshis
    val sparkCanPay = sparkCanPayInvoice(
        sendUiState.payMethod,
        sendInvoiceSats(invoiceSats, sendUiState.amount),
        sparkState,
    )
    val sparkTakesAmount = sparkCanTakeAmount(
        payMethod = sendUiState.payMethod,
        invoiceSats = invoiceSats,
        isLnurl = sendUiState.lnurl != null,
        sparkState = sparkState,
    )
    val sparkTakesWithdraw = sparkTakesWithdraw(
        lnurl = sendUiState.lnurl,
        sparkState = sparkState,
        isNodeRunning = lightningState.nodeLifecycleState.isRunning(),
    )
    // Until navigation settles the entry is null, and the sheet shows its start destination
    val isRecipientStep = entry?.destination?.isRecipientStep() ?: isRecipientStep(startDestination)
    val isAmountStep = entry?.destination?.hasRoute<SendRoute.Amount>() ?: (startDestination == SendRoute.Amount)
    // On the destination, not Amount's composition: Back during Confirm's transition keeps Amount composed. Recorded
    // before the NavHost, so it runs before Amount's own effects and its first Max quote on return is applied.
    DisposableEffect(isAmountStep) {
        if (isAmountStep) appViewModel.onAmountShown()
        onDispose {}
    }
    // Each arrival on the withdraw Confirm is a new back stack entry, and the entry keeps its id across recreation
    val withdrawConfirmVisit = entry?.let { current ->
        current.id.takeIf { current.destination.hasRoute<SendRoute.WithdrawConfirm>() }
    }
    LaunchedEffect(entry != null, withdrawConfirmVisit) {
        if (entry != null) appViewModel.onWithdrawConfirmVisit(withdrawConfirmVisit)
    }
    LaunchedEffect(isRecipientStep) { appViewModel.onRecipientStepShown(isRecipientStep) }
    val isConfirmStep = entry?.destination?.hasRoute<SendRoute.Confirm>() ?: (startDestination == SendRoute.Confirm)
    // The steps after the swipe, such as the PIN check, are part of the approval
    var isConfirmApproving by remember { mutableStateOf(false) }
    val isSendApproving = isConfirmApproving || !isConfirmStep && entry?.destination?.isPaymentReview() == true
    // Nothing is reported while it is false: a released swipe has already started the approval by then
    DisposableEffect(isSendApproving) {
        if (isSendApproving) appViewModel.onSendApprovalChange(true)
        onDispose { if (isSendApproving) appViewModel.onSendApprovalChange(false) }
    }
    DisposableEffect(Unit) {
        onDispose { appViewModel.onSendApprovalChange(false) }
    }
    // A Spark payment can be submitted before the node runs, and its balance then no longer covers it
    val isPastReview = entry?.destination?.isPastReview() == true
    val isOverlayExempt = preparingRequest != null || sendUiState.paykitUsesUsdt ||
        sendUiState.hardwareWalletId != null || isPastSubmission(isPastReview, isSendSwipeRunning)
    val isWaitingForSavingsSync = !isOverlayExempt && waitsForSavingsSync(
        isConfirmStep = isConfirmStep,
        awaitsSavingsSync = awaitsSavingsSync,
        isContactPayment = sendUiState.contactPaymentProfile != null,
        canSwitchFundingSource = sendUiState.canSwitchConfirmFundingSource,
    )
    val isWaitingForNodeOverlay = !isOverlayExempt && waitsForNode(
        isNodeRunning = lightningState.nodeLifecycleState.isRunning(),
        hasAnyChannels = hasAnyChannels,
        hasUsableChannels = lightningState.channels.any { it.isUsable },
        sparkCanPay = sparkCanPay || isAmountStep && sparkTakesAmount || sparkTakesWithdraw,
        destination = entry?.destination,
        paysFromSavings = paysFromSavings,
    )
    val shouldShowSyncOverlay = isWaitingForSavingsSync || isWaitingForNodeOverlay
    val savingsWait by appViewModel.savingsWait.collectAsStateWithLifecycle()
    val showsSavingsWait = showsSavingsWait(
        wait = savingsWait,
        isPreparingRequest = preparingRequest != null,
        isSending = isSendSwipeRunning || entry?.destination?.hasRoute<SendRoute.QuickPay>() == true,
    )
    val syncNodeVariant = if (hasAnyChannels && !isWaitingForSavingsSync) {
        SyncNodeVariant.LIGHTNING
    } else {
        SyncNodeVariant.BITCOIN
    }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val isWaitingForUsableChannel = pollsChannels(
        isNodeRunning = lightningState.nodeLifecycleState.isRunning(),
        isPastSubmission = isPastSubmission(isPastReview, isSendSwipeRunning),
        shouldShowSyncOverlay = isWaitingForNodeOverlay,
        hasAnyChannels = hasAnyChannels,
        hasUsableChannels = lightningState.channels.any { it.isUsable },
    )
    LaunchedEffect(isWaitingForUsableChannel) {
        if (!isWaitingForUsableChannel) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (isActive) {
                walletViewModel.refreshChannelsAndPeers()
                delay(CHANNELS_REFRESH_INTERVAL)
            }
        }
    }

    LaunchedEffect(startDestination) {
        // always reset state on new user-initiated send
        if (startDestination == SendRoute.Recipient) {
            if (!appViewModel.resetSendState(hardwareWalletId = hardwareWalletId)) {
                appViewModel.hideSheet()
                return@LaunchedEffect
            }
            appViewModel.resetQuickPay()
            routingCacheResetAttempted = false
        }
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .sheetHeight(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .imePadding()
                .testTag("SendSheet"),
        ) {
            val reviewing = entry?.destination?.isPaymentReview() == true
            LaunchedEffect(reviewing, lifecycle, appViewModel) {
                if (!reviewing) return@LaunchedEffect
                lifecycle.withPaymentReview(appViewModel::beginPaymentReview)
            }
            // The entry is null until navigation settles, also after the activity is recreated
            val hasEntry = entry != null
            LaunchedEffect(hasEntry, reviewing, appViewModel) {
                if (hasEntry) appViewModel.onSendReviewVisible(reviewing)
            }
            fun showHardwareSuccess(txId: String, amountSats: ULong, walletId: String, isShopPayment: Boolean) {
                appViewModel.onSendSuccess(
                    details = NewTransactionSheetDetails(
                        type = NewTransactionSheetType.ONCHAIN,
                        direction = NewTransactionSheetDirection.SENT,
                        paymentHashOrTxId = txId,
                        activityWalletId = walletId,
                        sats = amountSats.toLong(),
                    ),
                    walletId = walletId,
                    navigate = false,
                    syncContact = !isShopPayment,
                )
                appViewModel.clearClipboardForAutoRead()
                navController.navigateTo(SendRoute.Success) {
                    popUpTo(navController.graph.id) { inclusive = true }
                }
            }
            LaunchedEffect(appViewModel, hwSendViewModel) {
                appViewModel.resolvedHardwarePayments.collect { resolutions ->
                    resolutions.values.forEach { resolution ->
                        val current = appViewModel.resolvedHardwarePaymentFor(
                            resolution.walletId,
                            resolution.transactionId,
                        )
                        if (current == resolution &&
                            hwSendViewModel.completeReconciledBroadcast(resolution.walletId, resolution.transactionId) {
                                showHardwareSuccess(it.txId, it.amountSats, it.walletId, it.paymentRequestId != null)
                            }
                        ) {
                            appViewModel.consumeResolvedHardwarePayment(resolution)
                        }
                    }
                }
            }
            LaunchedEffect(hwSendViewModel, navController) {
                hwSendViewModel.results.collect { result ->
                    val resolved = appViewModel.resolvedHardwarePaymentFor(result.walletId, result.txId)
                    if (resolved != null && hwSendViewModel.completeReconciledBroadcast(
                            resolved.walletId, resolved.transactionId
                        )
                    ) {
                        appViewModel.consumeResolvedHardwarePayment(resolved)
                        showHardwareSuccess(
                            result.txId,
                            result.amountSats,
                            result.walletId,
                            result.paymentRequestId != null
                        )
                        return@collect
                    }
                    val proofComplete = appViewModel.completeHardwareContactPayment(
                        result.txId,
                        result.walletId,
                        result.paymentRequestId,
                        result.paymentIdentity,
                    )
                    if (!proofComplete) {
                        navController.navigateTo(
                            SendRoute.Pending(
                                paymentHash = result.txId,
                                amount = result.amountSats.toLong(),
                                walletId = result.walletId,
                                observeResolution = false,
                                isOnchain = true,
                            )
                        ) { popUpTo(navController.graph.id) { inclusive = true } }
                        // Proof persistence may have failed. Keep the exact result replayable on reopening
                        // and retain the signed operation so another request cannot sign or broadcast.
                        return@collect
                    }
                    showHardwareSuccess(
                        result.txId,
                        result.amountSats,
                        result.walletId,
                        result.paymentRequestId != null
                    )
                    hwSendViewModel.completeBroadcast()
                }
            }
            LaunchedEffect(appViewModel, navController) {
                appViewModel.sendEffect.collect {
                    val isUsdtBusy = appViewModel.isPaykitUsdtUnderWay
                    when (it) {
                        is SendEffect.NavigateToAmount -> navController.navigateToSendAmount(
                            startDestination,
                            isUsdtBusy,
                        )
                        is SendEffect.NavigateToAddress -> navController.navigateTo(SendRoute.Address)
                        is SendEffect.NavigateToScan -> navController.navigateTo(SendRoute.QrScanner)
                        is SendEffect.NavigateToCoinSelection -> navController.navigateToCoinSelection()
                        is SendEffect.NavigateToConfirm -> navController.navigateToSendConfirm(isUsdtBusy)
                        is SendEffect.NavigateToUsdtReview -> navController.navigateOverSendApproval(
                            SendRoute.UsdtReview,
                            isUsdtBusy,
                        )
                        is SendEffect.ShowPaykitConfirmation -> navController.switchSendConfirmation(
                            it.route,
                            isUsdtBusy,
                        )
                        is SendEffect.ReviewAgain -> navController.returnToSendConfirm()
                        is SendEffect.NavigateToHardwareSign -> {
                            // The last step before signing: every warning and PIN check has passed by now.
                            val state = appViewModel.sendUiState.value
                            if (state.session != it.session) return@collect
                            state.retainedSendToReplace?.let { walletId ->
                                hwSendViewModel.consentToNewSignature(walletId, state.address, state.amount)
                            }
                            appViewModel.consumeRetainedSendConsent()
                            navController.navigateTo(SendRoute.HardwareSign(it.session))
                        }
                        is SendEffect.PopBack -> when (it.route) {
                            SendRoute.Amount -> navController.popToSendAmount()
                            else -> navController.popBackStack(it.route, inclusive = false)
                        }
                        is SendEffect.PaymentSuccess -> {
                            val details = appViewModel.successSendUiState.value
                            hwSendViewModel.completeReconciledBroadcast(
                                details.activityWalletId,
                                details.paymentHashOrTxId
                            )
                            appViewModel.clearClipboardForAutoRead()
                            navController.navigateTo(SendRoute.Success) {
                                popUpTo(navController.graph.id) { inclusive = true }
                            }
                        }

                        is SendEffect.NavigateToQuickPay -> navController.navigateOverSendApproval(
                            SendRoute.QuickPay,
                            isUsdtBusy,
                        )
                        is SendEffect.NavigateToWithdrawConfirm -> navController.navigateOverSendApproval(
                            SendRoute.WithdrawConfirm,
                            isUsdtBusy,
                        )
                        is SendEffect.NavigateToWithdrawError -> navController.navigateTo(SendRoute.WithdrawError)
                        is SendEffect.NavigateToFee -> navController.navigateTo(SendRoute.FeeRate)
                        is SendEffect.NavigateToFeeCustom -> navController.navigateTo(SendRoute.FeeCustom)
                        is SendEffect.NavigateToComingSoon -> navController.navigateTo(SendRoute.ComingSoon)
                        is SendEffect.NavigateToContacts -> navController.navigateTo(SendRoute.ContactSelect)
                        is SendEffect.NavigateToPending -> navController.navigateToSendPending(
                            SendRoute.Pending(
                                it.paymentHash,
                                it.amount,
                                observeResolution = it.observeResolution,
                                isOnchain = it.isOnchain,
                                refusalReason = it.refusalReason,
                                retryRoute = it.retryRoute,
                            )
                        )
                        is SendEffect.NavigateToError -> navController.navigateToSendError(
                            SendRoute.errorFromFailure(
                                failure = it.failure,
                                retryRoute = it.retryRoute,
                            )
                        )
                    }
                }
            }

            NavHost(
                navController = navController,
                startDestination = startDestination,
            ) {
                composableWithDefaultTransitions<SendRoute.Recipient> {
                    SendRecipientScreen(
                        onEvent = { appViewModel.setSendEvent(it) }
                    )
                }
                composableWithDefaultTransitions<SendRoute.Address> {
                    val uiState by appViewModel.sendUiState.collectAsStateWithLifecycle()
                    DisposableEffect(Unit) { onDispose { appViewModel.cancelAddressValidation() } }
                    val back = {
                        appViewModel.onAddressBack()
                        navController.popBackStack()
                    }
                    BackHandler(onBack = { back() })
                    SendAddressScreen(
                        uiState = uiState,
                        onBack = { back() },
                        onEvent = { appViewModel.setSendEvent(it) },
                    )
                }
                composableWithDefaultTransitions<SendRoute.ContactSelect> {
                    val back = {
                        appViewModel.onContactPickerBack()
                        navController.popBackStack()
                    }
                    BackHandler(onBack = { back() })
                    SendContactSelectScreen(
                        viewModel = hiltViewModel<SendContactSelectViewModel>(),
                        onBack = { back() },
                        onOpenPayment = { paymentRequest, publicKey, privatePaymentContext, endpoints ->
                            appViewModel.openContactPayment(
                                paymentRequest,
                                publicKey,
                                privatePaymentContext,
                                endpoints = endpoints,
                                fromSendVisit = true,
                            )
                        },
                    )
                }
                composableWithDefaultTransitions<SendRoute.UsdtReview> {
                    val uiState by appViewModel.sendUiState.collectAsStateWithLifecycle()
                    val initialSubscriptionId = uiState.incomingPaymentRequestId
                        ?.takeIf { uiState.isInitialSubscriptionPayment }
                        ?.let { id -> PaykitSubscriptionId(id.paymentRequestId, id.counterparty) }
                    val initialSubscription = remember(initialSubscriptionId) {
                        initialSubscriptionId?.let(appViewModel::subscription)
                    }
                    PaykitUsdtReview(
                        uiState = uiState,
                        app = appViewModel,
                        onBack = {
                            if (!navController.popBackStack()) {
                                appViewModel.hideSheet()
                            }
                        },
                        onDone = { appViewModel.hideSheet() },
                        autoPayContent = initialSubscription?.let { subscription ->
                            {
                                SubscriptionFirstPaymentProgress(
                                    subscription = subscription,
                                    contact = contacts.contactFor(subscription),
                                )
                            }
                        },
                    )
                }
                composableWithDefaultTransitions<SendRoute.Amount> { entry ->
                    // Any Back pops Amount, a predictive gesture included, and keeps the navigation preview.
                    LaunchedEffect(entry.id) {
                        navController.awaitPopped(entry)
                        appViewModel.onAmountLeft()
                    }
                    val uiState by appViewModel.sendUiState.collectAsStateWithLifecycle()
                    val lightningState by walletViewModel.lightningState.collectAsStateWithLifecycle()
                    // Spark takes an amountless invoice's or a withdrawal's amount without the node, as savings and a
                    // hardware wallet do
                    val isWithoutNode = uiState.payMethod == SendMethod.ONCHAIN || uiState.hardwareWalletId != null ||
                        sparkTakesAmount || sparkTakesWithdraw
                    SendAmountScreen(
                        uiState = uiState,
                        nodeLifecycleState = if (isWithoutNode) {
                            NodeLifecycleState.Running
                        } else {
                            lightningState.nodeLifecycleState
                        },
                        canGoBack = startDestination != SendRoute.Amount || uiState.isPaymentRequest,
                        syncNodeVariant = syncNodeVariant,
                        balances = LocalBalances.current.let { balances ->
                            balances.copy(
                                maxSendLightningSats = lightningAmountLimit(
                                    cachedMax = balances.maxSendLightningSats,
                                    sparkMax = sparkState.sendableSats.takeIf { sparkTakesAmount },
                                    hasUsableChannels = lightningState.nodeLifecycleState.isRunning() &&
                                        lightningState.channels.any { it.isUsable },
                                ),
                            )
                        },
                        onBack = {
                            if (!navController.popBackStack()) {
                                appViewModel.hideSheet()
                            }
                        },
                        onEvent = { event ->
                            val isAmountActive = navController.currentDestination?.hasRoute<SendRoute.Amount>() == true
                            if (forwardsAmountEvent(event, isAmountActive)) appViewModel.setSendEvent(event)
                        }
                    )
                }
                composableWithDefaultTransitions<SendRoute.QrScanner> {
                    QrScanningScreen(
                        readsNearby = true,
                        onBack = { navController.popBackStack() },
                        onScanSuccess = { payload ->
                            payload.text?.let {
                                navController.popBackStack()
                                appViewModel.onScanResult(
                                    data = it,
                                    routePubkyKeys = true,
                                    suppressQuickPay = payload.isNearby,
                                    fromSendScanner = true,
                                )
                            }
                        },
                    )
                }
                composableWithDefaultTransitions<SendRoute.CoinSelection> {
                    val sendUiState by appViewModel.sendUiState.collectAsStateWithLifecycle()
                    SendCoinSelectionScreen(
                        requiredAmount = sendUiState.amount,
                        address = sendUiState.address,
                        onBack = { navController.popBackStack() },
                        onContinue = { utxos -> appViewModel.setSendEvent(SendEvent.CoinSelectionContinue(utxos)) },
                    )
                }
                navigationWithDefaultTransitions<SendRoute.FeeNav>(
                    startDestination = SendRoute.FeeRate,
                ) {
                    composableWithDefaultTransitions<SendRoute.FeeRate> {
                        val sendUiState by appViewModel.sendUiState.collectAsStateWithLifecycle()
                        val parentEntry = remember(it) { navController.getBackStackEntry(SendRoute.FeeNav) }
                        SendFeeRateScreen(
                            sendUiState = sendUiState,
                            viewModel = hiltViewModel<SendFeeViewModel>(parentEntry),
                            onBack = { navController.popBackStack() },
                            onContinue = { navController.popBackStack() },
                            onSelect = { speed -> appViewModel.onSelectSpeed(speed) },
                            onSelectInstant = {
                                appViewModel.switchToLightning()
                                navController.popBackStack()
                            },
                        )
                    }
                    composableWithDefaultTransitions<SendRoute.FeeCustom> {
                        val parentEntry = remember(it) { navController.getBackStackEntry(SendRoute.FeeNav) }
                        val feeViewModel = hiltViewModel<SendFeeViewModel>(parentEntry)
                        // Opened from the review with the rate the wallet asked for, without the list of speeds
                        LaunchedEffect(feeViewModel) {
                            appViewModel.sendUiState.value.takeIf { it.minFeeRate != null }?.let(feeViewModel::init)
                        }
                        SendFeeCustomScreen(
                            viewModel = feeViewModel,
                            onBack = { navController.popBackStack() },
                            onContinue = { speed -> appViewModel.setTransactionSpeed(speed) },
                        )
                    }
                }
                composableWithDefaultTransitions<SendRoute.Confirm> {
                    if (preparingRequest != null) {
                        SendConfirmContent(
                            uiState = SendUiState(),
                            isNodeRunning = false,
                            isLoading = false,
                            showBiometrics = false,
                            preparingRequest = preparingRequest,
                            preparingContact = contacts.firstOrNull {
                                PubkyPublicKeyFormat.matches(it.publicKey, preparingRequest.counterparty)
                            } ?: PubkyProfile.placeholder(preparingRequest.counterparty),
                            canGoBack = false,
                        )
                        return@composableWithDefaultTransitions
                    }
                    val uiState by appViewModel.sendUiState.collectAsStateWithLifecycle()
                    val lightningState by walletViewModel.lightningState.collectAsStateWithLifecycle()
                    val isSwipeRunning by appViewModel.isSendSwipeRunning.collectAsStateWithLifecycle()
                    val initialSubscriptionId = uiState.incomingPaymentRequestId
                        ?.takeIf { uiState.isInitialSubscriptionPayment }
                        ?.let { id -> PaykitSubscriptionId(id.paymentRequestId, id.counterparty) }
                    val initialSubscription = remember(initialSubscriptionId) {
                        initialSubscriptionId?.let(appViewModel::subscription)
                    }
                    LaunchedEffect(
                        uiState.hardwareWalletId,
                        uiState.address,
                        uiState.amount,
                        uiState.incomingPaymentRequestId,
                    ) {
                        val walletId = uiState.hardwareWalletId ?: return@LaunchedEffect
                        val status = hwSendViewModel.retainedSendStatus(
                            uiState.address,
                            uiState.amount,
                            walletId,
                            hasIncomingRequest = uiState.incomingPaymentRequestId != null,
                        )
                        appViewModel.applyRetainedSendStatus(walletId, uiState.address, uiState.amount, status)
                    }

                    LaunchedEffect(uiState.session, uiState.payMethod) { appViewModel.leaveReviewIfBlocked() }

                    val isSavingsScanOwed by appViewModel.isSavingsScanOwed.collectAsStateWithLifecycle()
                    // Leaving the review of a prepared fee cancels that send instead of editing it
                    BackHandler(enabled = uiState.isPreparedFeeReview) { appViewModel.hideSheet() }
                    SendConfirmScreen(
                        savedStateHandle = it.savedStateHandle,
                        uiState = uiState,
                        isNodeRunning = canSendWithoutWaiting(
                            isNodeRunning = lightningState.nodeLifecycleState.isRunning(),
                            isHardwareWallet = uiState.hardwareWalletId != null,
                            sparkCanPay = sparkCanPay,
                            isSubmitted = isSendSwipeRunning,
                            paysFromSavings = uiState.payMethod == SendMethod.ONCHAIN,
                        ),
                        canAutoStart = !isOffline && !shouldShowSyncOverlay && !awaitsSavingsSync,
                        isAwaitingSavingsSync = awaitsSavingsSync,
                        isSavingsScanOwed = isSavingsScanOwed,
                        syncNodeVariant = syncNodeVariant,
                        canGoBack = navController.previousBackStackEntry != null,
                        onBack = {
                            val didPop = !uiState.isPreparedFeeReview && navController.leaveSendConfirm()
                            if (!didPop) appViewModel.hideSheet()
                        },
                        onEvent = { e -> appViewModel.setSendEvent(e) },
                        onClickAddTag = {
                            // The prepared send under review already saved its tags
                            if (!uiState.isPreparedFeeReview) navController.navigateTo(SendRoute.AddTag)
                        },
                        onClickTag = { tag -> appViewModel.removeTag(tag) },
                        onNavigateToPin = { navController.navigateTo(SendRoute.PinCheck) },
                        isSwipeRunning = isSwipeRunning,
                        onLockChange = onConfirmLockChange,
                        onApprovalChange = { isApproving -> isConfirmApproving = isApproving },
                        onSwipeRelease = appViewModel::onSendSwipeRelease,
                        autoPayContent = initialSubscription?.let { subscription ->
                            {
                                SubscriptionFirstPaymentProgress(
                                    subscription = subscription,
                                    contact = contacts.contactFor(subscription),
                                )
                            }
                        },
                    )
                }
                composableWithDefaultTransitions<SendRoute.HardwareSign> { entry ->
                    val uiState by appViewModel.sendUiState.collectAsStateWithLifecycle()
                    val walletId = entry.toRoute<SendRoute.HardwareSign>().walletId(uiState) ?: run {
                        LaunchedEffect(Unit) { navController.returnToSendConfirm() }
                        return@composableWithDefaultTransitions
                    }
                    val satsPerVByte = uiState.feeRates
                        ?.getSatsPerVByteFor(uiState.speed)
                        ?.toULong()
                        ?.takeIf { rate -> rate > 0uL }
                        ?: HARDWARE_SEND_FALLBACK_SATS_PER_VBYTE
                    val paymentIdentity = appViewModel.hardwarePaymentIdentity()
                    HwSendSignScreen(
                        walletId = walletId,
                        sendUiState = uiState,
                        paymentIdentity = paymentIdentity,
                        satsPerVByte = satsPerVByte,
                        viewModel = hwSendViewModel,
                        prepareContactPayment = { signedTx ->
                            appViewModel.prepareHardwareContactPayment(
                                walletId,
                                uiState.address,
                                uiState.incomingPaymentRequestId,
                                paymentIdentity,
                                signedTx,
                            )
                        },
                        authorizeContactPayment = { hasAttemptedBroadcast ->
                            appViewModel.authorizeHardwareContactPayment(
                                hasAttemptedBroadcast,
                                uiState.incomingPaymentRequestId,
                                paymentIdentity,
                                walletId,
                            )
                        },
                        beginPaymentSubmission = appViewModel::beginHardwarePaymentSubmission,
                        onEndedWithoutBroadcast = appViewModel::onHardwarePaymentNotSent,
                        onPaymentDeadlineExpired = { attempted ->
                            appViewModel.onHardwarePaymentDeadlineExpired(
                                attempted,
                                uiState.incomingPaymentRequestId,
                                paymentIdentity,
                                walletId
                            )
                        },
                        paymentDeadlineAt = appViewModel.hardwarePaymentDeadlineAt,
                        onBack = {
                            navController.previousBackStackEntry
                                ?.savedStateHandle
                                ?.set(SEND_CONFIRM_RESET_RESULT_KEY, true)
                            appViewModel.onHardwareSignCancelled()
                            // The review reads the record as soon as it recomposes, before this screen is disposed.
                            hwSendViewModel.cancel()
                            if (!navController.popBackStack()) appViewModel.hideSheet()
                        },
                    )
                }
                composableWithDefaultTransitions<SendRoute.Success> {
                    val sendUiState by appViewModel.sendUiState.collectAsStateWithLifecycle()
                    val sendDetail by appViewModel.successSendUiState.collectAsStateWithLifecycle()
                    if (sendUiState.isInitialSubscriptionPayment) {
                        SubscriptionSuccess(
                            onClose = appViewModel::hideSheet,
                            paymentType = sendDetail.type,
                            modifier = Modifier.gradientBackground(),
                        )
                    } else {
                        NewTransactionSheetView(
                            details = sendDetail,
                            onCloseClick = { appViewModel.hideSheet() },
                            onDetailClick = { appViewModel.onClickSendDetail() },
                            modifier = Modifier
                                .fillMaxSize()
                                .gradientBackground()
                                .navigationBarsPadding()
                                .testTag("SendSuccess")
                        )
                    }
                }
                composableWithDefaultTransitions<SendRoute.WithdrawConfirm> {
                    val uiState by appViewModel.sendUiState.collectAsStateWithLifecycle()
                    WithdrawConfirmScreen(
                        uiState = uiState,
                        onBack = { if (!navController.popBackStack()) appViewModel.hideSheet() },
                        onConfirm = { appViewModel.onConfirmWithdraw() },
                    )
                }
                composableWithDefaultTransitions<SendRoute.WithdrawError> {
                    val uiState by appViewModel.sendUiState.collectAsStateWithLifecycle()
                    WithdrawErrorScreen(
                        uiState = uiState,
                        onBack = { navController.popBackStack() },
                        onClickScan = { navController.navigateTo(SendRoute.QrScanner) },
                        onClickSupport = { navController.navigateTo(SendRoute.Support) },
                    )
                }
                // TODO navigate to main support screen, not inside SEND sheet
                composableWithDefaultTransitions<SendRoute.Support> {
                    SupportScreen(navController)
                }
                composableWithDefaultTransitions<SendRoute.AddTag> {
                    AddTagScreen(
                        onBack = { navController.popBackStack() },
                        onTagSelected = { tag ->
                            appViewModel.addTagToSelected(tag)
                            navController.popBackStack()
                        },
                        tqgInputTestTag = "TagInputSend",
                        addButtonTestTag = "SendTagsSubmit",
                    )
                }
                composableWithDefaultTransitions<SendRoute.RecoveryPinCheck> {
                    BackHandler { navController.cancelRecoveryPinCheck() }
                    SendPinCheckScreen(
                        onBack = { navController.cancelRecoveryPinCheck() },
                        onSuccess = {
                            navController.previousBackStackEntry?.savedStateHandle
                                ?.set(RECOVERY_PIN_CHECK_RESULT_KEY, true)
                            navController.popBackStack()
                        },
                    )
                }
                composableWithDefaultTransitions<SendRoute.PinCheck> {
                    val cancel = {
                        navController.previousBackStackEntry
                            ?.savedStateHandle
                            ?.set(PIN_CHECK_RESULT_KEY, false)
                        navController.popBackStack()
                        appViewModel.setSendEvent(SendEvent.CancelPayConfirmation)
                    }
                    BackHandler(onBack = { cancel() })
                    SendPinCheckScreen(
                        onBack = { cancel() },
                        onSuccess = {
                            navController.previousBackStackEntry
                                ?.savedStateHandle
                                ?.set(PIN_CHECK_RESULT_KEY, true)
                            navController.popBackStack()
                            appViewModel.setSendEvent(SendEvent.PayConfirmed)
                        },
                    )
                }
                composableWithDefaultTransitions<SendRoute.QuickPay> {
                    val quickPayRequest by appViewModel.quickPayData.collectAsStateWithLifecycle()
                    var displayedRequest by remember { mutableStateOf(quickPayRequest) }
                    LaunchedEffect(quickPayRequest) {
                        if (quickPayRequest != null) displayedRequest = quickPayRequest
                    }
                    val request = displayedRequest ?: return@composableWithDefaultTransitions
                    key(request.id) {
                        SendQuickPayScreen(
                            quickPayData = request.data,
                            replaysOpenPayment = request.replaysOpenPayment,
                            isRequestActive = quickPayRequest?.id == request.id,
                            canPayWithoutNode = sparkCanPayQuickPay(request.data, sparkState),
                            canStart = { appViewModel.canStartQuickPay(request) },
                            onPaymentComplete = { paymentHash, amountWithFee ->
                                appViewModel.onSendSuccess(
                                    NewTransactionSheetDetails(
                                        type = NewTransactionSheetType.LIGHTNING,
                                        direction = NewTransactionSheetDirection.SENT,
                                        paymentHashOrTxId = paymentHash,
                                        sats = amountWithFee,
                                    ),
                                    allowDuplicateHash = true,
                                )
                            },
                            onPaymentPending = { paymentHash, amount, paymentRequest ->
                                appViewModel.preserveContactPaymentContext(paymentHash)
                                navController.navigateToSendPending(
                                    SendRoute.Pending(
                                        paymentHash = paymentHash,
                                        amount = amount,
                                        retryRoute = SendRetryRoute.QuickPay,
                                        paymentRequest = paymentRequest,
                                    )
                                )
                            },
                            onFallBackToConfirm = {
                                if (appViewModel.fallBackFromQuickPay()) {
                                    navController.navigateTo(SendRoute.Confirm) {
                                        popUpTo<SendRoute.QuickPay> { inclusive = true }
                                    }
                                }
                            },
                            onShowError = { failure ->
                                appViewModel.clearActiveContactPaymentContext()
                                navController.navigateTo(
                                    SendRoute.errorFromFailure(
                                        failure = failure,
                                        retryRoute = SendRetryRoute.QuickPay,
                                    )
                                ) {
                                    popUpTo<SendRoute.QuickPay> { inclusive = true }
                                }
                            }
                        )
                    }
                }
                composableWithDefaultTransitions<SendRoute.Pending> {
                    val route = it.toRoute<SendRoute.Pending>()
                    val sendUiState by appViewModel.sendUiState.collectAsStateWithLifecycle()
                    SendPendingScreen(
                        savedStateHandle = it.savedStateHandle,
                        onNavigateToPin = { navController.navigateTo(SendRoute.RecoveryPinCheck) },
                        beginPaymentReview = appViewModel::beginPaymentReview,
                        paymentHash = route.paymentHash,
                        amount = route.amount,
                        observeResolution = route.observeResolution,
                        isOnchain = route.isOnchain,
                        walletId = route.walletId,
                        refusalReason = route.refusalReason,
                        retryOriginal = appViewModel::retryOriginalOnchainSend,
                        onRecoveredTransfer = appViewModel::onRecoveredTransfer,
                        onRecovered = { txid, originalAmount ->
                            appViewModel.onSendSuccess(
                                NewTransactionSheetDetails(
                                    type = NewTransactionSheetType.ONCHAIN,
                                    direction = NewTransactionSheetDirection.SENT,
                                    paymentHashOrTxId = txid,
                                    sats = originalAmount,
                                    activityWalletId = route.walletId,
                                )
                            )
                        },
                        onPaymentSuccess = { paymentHash, amountWithFee ->
                            // A success shown before the send went pending is the same payment, so it shows again.
                            appViewModel.onSendSuccess(
                                NewTransactionSheetDetails(
                                    type = NewTransactionSheetType.LIGHTNING,
                                    direction = NewTransactionSheetDirection.SENT,
                                    paymentHashOrTxId = paymentHash,
                                    sats = amountWithFee,
                                ),
                                allowDuplicateHash = true,
                            )
                        },
                        onPaymentError = { failure ->
                            navController.navigateTo(
                                SendRoute.errorFromFailure(
                                    failure = failure.reason.toSendFailureDetails(
                                        context = context,
                                        paymentRequest = route.paymentRequest ?: sendUiState.failurePaymentRequest(),
                                    ),
                                    retryRoute = route.retryRoute,
                                )
                            ) {
                                popUpTo<SendRoute.Pending> { inclusive = true }
                            }
                        },
                        onClose = { appViewModel.hideSheet() },
                        onViewDetails = { rawId -> appViewModel.navigateToActivity(rawId, route.walletId) },
                        viewModel = hiltViewModel<SendPendingViewModel>(),
                    )
                }
                composableWithDefaultTransitions<SendRoute.ComingSoon> {
                    ComingSoonSheetContent(
                        onWalletOverviewClick = { appViewModel.hideSheet() },
                        onBack = { navController.popBackStack() },
                    )
                }
                composableWithDefaultTransitions<SendRoute.Error> {
                    val route = it.toRoute<SendRoute.Error>()
                    val sendUiState by appViewModel.sendUiState.collectAsStateWithLifecycle()
                    val isRetrying by walletViewModel.isRetryingLightningPayment.collectAsStateWithLifecycle()
                    val isRetryingInitialSubscriptionPayment by
                        appViewModel.isRetryingInitialSubscriptionPayment.collectAsStateWithLifecycle()
                    val scope = rememberCoroutineScope()
                    SendErrorScreen(
                        title = if (sendUiState.isInitialSubscriptionPayment) {
                            stringResource(R.string.subscriptions__first_payment_failed)
                        } else {
                            stringResource(route.failureTitle(sendUiState.payMethod))
                        },
                        message = if (sendUiState.isInitialSubscriptionPayment) {
                            stringResource(R.string.subscriptions__first_payment_failed_description)
                        } else {
                            route.message
                        },
                        isRetrying = isRetrying || isRetryingInitialSubscriptionPayment,
                        retryText = stringResource(R.string.subscriptions__retry_payment)
                            .takeIf { sendUiState.isInitialSubscriptionPayment },
                        secondaryText = stringResource(R.string.wallet__payment_requests_not_now)
                            .takeIf { sendUiState.isInitialSubscriptionPayment },
                        onRetry = {
                            if (isRetrying || isRetryingInitialSubscriptionPayment) return@SendErrorScreen
                            if (sendUiState.isInitialSubscriptionPayment) {
                                sendUiState.incomingPaymentRequestId?.let {
                                    appViewModel.retryIncomingPaymentRequest(it)
                                    return@SendErrorScreen
                                }
                            }
                            scope.launch {
                                val shouldResetRoutingCaches = route.shouldResetRoutingCaches(
                                    routingCacheResetAttempted = routingCacheResetAttempted
                                )
                                if (shouldResetRoutingCaches) routingCacheResetAttempted = true
                                val resetResult = if (shouldResetRoutingCaches) {
                                    walletViewModel.resetPaymentRoutingCachesAndWait()
                                } else {
                                    Result.success(Unit)
                                }

                                resetResult
                                    .onSuccess {
                                        val requestId = sendUiState.incomingPaymentRequestId
                                        if (sendUiState.isPaymentRequest && requestId != null) {
                                            appViewModel.retryIncomingPaymentRequest(requestId)
                                        } else {
                                            appViewModel.setSendEvent(SendEvent.ClearPayConfirmation)
                                            navController.navigateTo(route.retryRoute.sendRoute) {
                                                popUpTo(navController.graph.id) { inclusive = true }
                                            }
                                        }
                                    }
                                    .onFailure { appViewModel.toast(it) }
                            }
                        },
                        onContactSupport = {
                            if (sendUiState.isInitialSubscriptionPayment) {
                                appViewModel.hideSheet()
                            } else {
                                appViewModel.navigateToReportIssue(
                                    route.supportMessage(
                                        paymentMethod = route.supportPaymentMethod(sendUiState.payMethod),
                                        routingCacheResetAttempted = routingCacheResetAttempted,
                                    )
                                )
                            }
                        },
                    )
                }
            }
        }

        AnimatedVisibility(
            visible = isOffline && preparingRequest == null,
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            ConnectionIssuesView(titleText = stringResource(R.string.wallet__send_bitcoin))
        }

        AnimatedVisibility(
            // A recipient step shows it only while a scanned payment waits for the node
            visible = (if (isRecipientStep) isWaitingForNode else shouldShowSyncOverlay) && !isOffline,
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .gradientBackground()
                    .navigationBarsPadding()
            ) {
                SheetTopBar(titleText = stringResource(R.string.wallet__send_bitcoin))
                SyncNodeView(
                    variant = syncNodeVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                )
            }
        }

        AnimatedVisibility(
            visible = showsSavingsWait && !isOffline,
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            SavingsWaitSheet(isLong = savingsWait == SavingsWait.LONG, onClose = { appViewModel.hideSheet() })
        }
    }
}

sealed interface SendRoute {
    sealed interface DeepLinkStart : SendRoute

    sealed interface InternalOnly : SendRoute

    @Serializable
    data object Recipient : DeepLinkStart

    @Serializable
    data object Address : DeepLinkStart

    @Serializable
    data object ContactSelect : DeepLinkStart

    @Serializable
    data object Amount : DeepLinkStart

    @Serializable
    data object UsdtReview : InternalOnly

    @Serializable
    data object QrScanner : DeepLinkStart

    @Serializable
    data object WithdrawConfirm : InternalOnly

    @Serializable
    data object WithdrawError : InternalOnly

    @Serializable
    data object Support : DeepLinkStart

    @Serializable
    data object AddTag : DeepLinkStart

    @Serializable
    data object PinCheck : InternalOnly

    @Serializable
    data object RecoveryPinCheck : InternalOnly

    @Serializable
    data object CoinSelection : DeepLinkStart

    @Serializable
    data object QuickPay : InternalOnly

    @Serializable
    data object FeeNav : InternalOnly

    @Serializable
    data object FeeRate : InternalOnly

    @Serializable
    data object FeeCustom : InternalOnly

    @Serializable
    data object Confirm : InternalOnly

    @Serializable
    data class HardwareSign(val session: Long) : InternalOnly

    @Serializable
    data object Success : InternalOnly

    @Serializable
    data object ComingSoon : DeepLinkStart

    @Serializable
    data class Pending(
        val paymentHash: String,
        val amount: Long,
        val observeResolution: Boolean = true,
        val isOnchain: Boolean = false,
        val walletId: String = WalletScope.default,
        val refusalReason: String? = null,
        val retryRoute: SendRetryRoute = SendRetryRoute.Confirm,
        val paymentRequest: String? = null,
    ) : InternalOnly

    @Serializable
    data class Error(
        val message: String? = null,
        val retryRoute: SendRetryRoute = SendRetryRoute.Confirm,
        val resetRoutingCachesOnRetry: Boolean = false,
        val failureType: String = "Unknown",
        val paymentRequest: String? = null,
    ) : InternalOnly

    companion object {
        private val DEEP_LINK_STARTS: List<DeepLinkStart> = listOf(
            Recipient,
            Address,
            ContactSelect,
            Amount,
            QrScanner,
            CoinSelection,
            AddTag,
            ComingSoon,
            Support,
        )

        fun fromDeepLink(path: String): DeepLinkStart? =
            ScreenDeepLinks.matchStart(path, Recipient, DEEP_LINK_STARTS)

        fun errorFromFailure(
            failure: SendFailureDetails,
            retryRoute: SendRetryRoute = SendRetryRoute.Confirm,
        ): Error {
            return Error(
                message = failure.message,
                retryRoute = retryRoute,
                resetRoutingCachesOnRetry = failure.resetRoutingCachesOnRetry,
                failureType = failure.failureType,
                paymentRequest = failure.paymentRequest,
            )
        }
    }
}

@Serializable
enum class SendRetryRoute(val sendRoute: SendRoute) {
    Amount(SendRoute.Amount),
    Confirm(SendRoute.Confirm),
    QuickPay(SendRoute.QuickPay),
}

private fun SendRoute.Error.failureTitle(payMethod: SendMethod): Int {
    return when (retryRoute) {
        SendRetryRoute.QuickPay -> R.string.wallet__send_instant_failed
        SendRetryRoute.Amount, SendRetryRoute.Confirm -> when (payMethod) {
            SendMethod.LIGHTNING -> R.string.wallet__send_instant_failed
            SendMethod.ONCHAIN -> R.string.wallet__send_error_tx_failed
        }
    }
}

private fun SendRoute.Error.shouldResetRoutingCaches(routingCacheResetAttempted: Boolean): Boolean {
    return SendFailureDetails(
        message = message.orEmpty(),
        failureType = failureType,
        resetRoutingCachesOnRetry = resetRoutingCachesOnRetry,
        paymentRequest = paymentRequest,
    ).shouldResetRoutingCaches(routingCacheResetAttempted)
}

private fun SendRoute.Error.supportPaymentMethod(sendPayMethod: SendMethod): SendMethod {
    return when (retryRoute) {
        SendRetryRoute.QuickPay -> SendMethod.LIGHTNING
        SendRetryRoute.Amount, SendRetryRoute.Confirm -> sendPayMethod
    }
}

private fun SendRoute.Error.supportMessage(
    paymentMethod: SendMethod,
    routingCacheResetAttempted: Boolean,
): String {
    return buildString {
        appendLine("I need help with a failed send payment.")
        appendLine()
        appendLine("Failure type: $failureType")
        appendLine("Payment method: ${paymentMethod.supportLabel()}")
        appendLine("Routing cache reset attempted: ${if (routingCacheResetAttempted) "Yes" else "No"}")
        appendLine()
        appendLine("Payment request: ${paymentRequest?.takeIf { it.isNotBlank() } ?: "Unavailable"}")
        appendLine()
        append("Please investigate this payment failure.")
    }
}

private fun SendMethod.supportLabel(): String {
    return when (this) {
        SendMethod.LIGHTNING -> "lightning"
        SendMethod.ONCHAIN -> "onchain"
    }
}

private fun SendUiState.failurePaymentRequest(): String? {
    if (payMethod != SendMethod.LIGHTNING) return null
    return decodedInvoice?.bolt11 ?: (lnurl as? LnurlParams.LnurlPay)?.data?.supportPaymentRequest()
}
