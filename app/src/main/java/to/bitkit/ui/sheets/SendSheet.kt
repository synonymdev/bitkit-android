package to.bitkit.ui.sheets

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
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
import androidx.compose.ui.window.DialogProperties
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
import to.bitkit.models.MSat
import to.bitkit.models.NewTransactionSheetDetails
import to.bitkit.models.NewTransactionSheetDirection
import to.bitkit.models.NewTransactionSheetType
import to.bitkit.models.NodeLifecycleState
import to.bitkit.models.SendFailureDetails
import to.bitkit.models.WalletScope
import to.bitkit.repositories.ConnectivityState
import to.bitkit.repositories.EarlierSend
import to.bitkit.repositories.SparkState
import to.bitkit.services.paykit.PaykitIncomingRequest
import to.bitkit.services.paykit.PaykitPaymentFailure
import to.bitkit.services.paykit.PaykitSubscription
import to.bitkit.ui.LocalBalances
import to.bitkit.ui.components.ConnectionIssuesView
import to.bitkit.ui.components.SyncNodeVariant
import to.bitkit.ui.components.SyncNodeView
import to.bitkit.ui.navigateTo
import to.bitkit.ui.scaffold.AppAlertDialog
import to.bitkit.ui.scaffold.SheetTopBar
import to.bitkit.ui.screens.scanner.QrScanningScreen
import to.bitkit.ui.screens.subscriptions.SubscriptionFirstPaymentProgress
import to.bitkit.ui.screens.subscriptions.SubscriptionSuccess
import to.bitkit.ui.screens.wallets.send.AddTagScreen
import to.bitkit.ui.screens.wallets.send.AutoPayOverlay
import to.bitkit.ui.screens.wallets.send.HwSendSignScreen
import to.bitkit.ui.screens.wallets.send.HwSendViewModel
import to.bitkit.ui.screens.wallets.send.PIN_CHECK_RESULT_KEY
import to.bitkit.ui.screens.wallets.send.RECOVERY_PIN_CHECK_RESULT_KEY
import to.bitkit.ui.screens.wallets.send.SendAddressScreen
import to.bitkit.ui.screens.wallets.send.SendAmountScreen
import to.bitkit.ui.screens.wallets.send.SendCoinSelectionScreen
import to.bitkit.ui.screens.wallets.send.SendConfirmContent
import to.bitkit.ui.screens.wallets.send.SendConfirmScreen
import to.bitkit.ui.screens.wallets.send.SendContactSelectScreen
import to.bitkit.ui.screens.wallets.send.SendErrorScreen
import to.bitkit.ui.screens.wallets.send.SendFeeCustomScreen
import to.bitkit.ui.screens.wallets.send.SendFeeRateScreen
import to.bitkit.ui.screens.wallets.send.SendFeeViewModel
import to.bitkit.ui.screens.wallets.send.SendPendingScreen
import to.bitkit.ui.screens.wallets.send.SendPendingViewModel
import to.bitkit.ui.screens.wallets.send.SendPinCheckScreen
import to.bitkit.ui.screens.wallets.send.SendQuickPayScreen
import to.bitkit.ui.screens.wallets.send.SendRecipientScreen
import to.bitkit.ui.screens.wallets.send.resetSendConfirm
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
import to.bitkit.viewmodels.QuickPayRequest
import to.bitkit.viewmodels.SendEffect
import to.bitkit.viewmodels.SendEvent
import to.bitkit.viewmodels.SendMethod
import to.bitkit.viewmodels.SendUiState
import to.bitkit.viewmodels.WalletViewModel
import to.bitkit.viewmodels.awaitsSavingsSync
import to.bitkit.viewmodels.needsNoChannel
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
): Boolean = isNodeRunning || isHardwareWallet || sparkCanPay || isSubmitted

/**
 * A Lightning payment Spark can pay goes ahead without the node. One made through Paykit does only where
 * [sparkPaysAlone] says so, as Paykit pays nothing else before the node runs. Otherwise the node must run, and with
 * channels a payment waits for a usable one, unless it [needsNoChannel]. With no channels at all there is nothing to
 * sync into, so validation reports the missing capacity instead.
 */
internal fun waitsForNode(
    isNodeRunning: Boolean,
    hasAnyChannels: Boolean,
    hasUsableChannels: Boolean,
    sparkCanPay: Boolean,
    destination: NavDestination? = null,
    isPaykitPayment: Boolean = false,
    sparkPaysAlone: Boolean = false,
    needsNoChannel: Boolean = false,
): Boolean {
    if (destination?.isPaymentResult() == true) return false
    if (sparkCanPay && (isNodeRunning || !isPaykitPayment || sparkPaysAlone)) return false
    if (!isNodeRunning) return true
    return hasAnyChannels && !hasUsableChannels && !needsNoChannel
}

/**
 * A request shows its review while it is prepared, with the swipe loading, unless the node failed to start: the review
 * then waits for a node that may not come, which only the overlay says.
 */
internal fun showsReviewWhilePreparing(isPreparing: Boolean, node: NodeLifecycleState): Boolean =
    isPreparing && node !is NodeLifecycleState.ErrorStarting

/**
 * Savings Confirm has no coins or fee to approve before the node's first on-chain sync, so it waits behind the overlay.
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

/** Whether [this] shows a payment as sent, pending or failed. A USDT payment shows it on its review. */
internal fun NavDestination.isPaymentResult(): Boolean =
    hasRoute<SendRoute.Pending>() || hasRoute<SendRoute.Success>() || hasRoute<SendRoute.Error>()

/** Whether [this] comes after a payment was submitted, where waiting for the node no longer applies. */
internal fun NavDestination.isPastReview(): Boolean =
    isPaymentResult() || hasRoute<SendRoute.WithdrawError>() || hasRoute<SendRoute.QuickPay>()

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
    hasRoute<SendRoute.UsdtReview>() || hasRoute<SendRoute.QuickPay>() ||
        hasRoute<SendRoute.WithdrawConfirm>() || hasRoute<SendRoute.WithdrawError>()

/** The hardware wallet that signs [send], or null once that is another send than this screen was opened for. */
internal fun SendRoute.HardwareSign.walletId(send: SendUiState): String? =
    send.hardwareWalletId.takeIf { send.session == session }

/** Shows the review, ready for a swipe also when a payment link opens it over the one that was swiped. */
internal fun NavController.navigateToSendConfirm() {
    leaveSendApproval()
    // A contact's USDT payment, QuickPay and a withdrawal have their own screen, whose place this one takes.
    if (currentDestination?.isOtherReview() == true) return replaceSendConfirmation(SendRoute.Confirm)
    returnToSendConfirm(isOpening = true)
    navigateTo(SendRoute.Confirm)
}

internal fun NavController.navigateToCoinSelection() {
    currentBackStackEntry?.savedStateHandle?.resetSendConfirm()
    navigateTo(SendRoute.CoinSelection)
}

/** Shows [route] after a failed swipe, resetting the confirmation it covers so Back finds it ready to swipe. */
internal fun NavController.navigateToSendError(route: SendRoute.Error) {
    currentBackStackEntry?.takeIf { it.destination.hasRoute<SendRoute.Confirm>() }
        ?.savedStateHandle
        ?.resetSendConfirm()
    navigateTo(route) { popUpTo<SendRoute.Pending> { inclusive = true } }
}

/** Goes back to the review from the screens a swipe opened, if one is shown, and resets it for another swipe. */
internal fun NavController.returnToSendConfirm(isOpening: Boolean = false) {
    if (currentBackStackEntry?.destination?.isPaymentReview() == true) {
        popBackStack(SendRoute.Confirm, inclusive = false)
    }
    currentBackStackEntry?.takeIf { it.destination.hasRoute<SendRoute.Confirm>() }
        ?.savedStateHandle
        ?.resetSendConfirm(isOpening)
}

/** Goes back to where the last code was entered: Address when it was typed there, else the first screen. */
internal fun NavController.returnToCodeEntry() {
    val entry = listOf(SendRoute.Address, SendRoute.Recipient)
        .firstOrNull { runCatching { getBackStackEntry(it) }.isSuccess }
    if (entry != null) {
        popBackStack(entry, inclusive = false)
    } else {
        navigateTo(SendRoute.Recipient) { popUpTo(graph.id) { inclusive = true } }
    }
}

/** Shows [route] in place of the review, QuickPay or withdrawal there is, so Back never returns to its stale terms. */
internal fun NavController.replaceSendConfirmation(route: SendRoute) {
    val replaced = listOf(SendRoute.Confirm, SendRoute.UsdtReview, SendRoute.QuickPay, SendRoute.WithdrawConfirm)
        .firstOrNull { runCatching { getBackStackEntry(it) }.isSuccess }
    navigateTo(route) { replaced?.let { popUpTo(it) { inclusive = true } } }
}

/** Goes back to Amount of the same send, as the user left it, or opens it when the send began at its review. */
internal fun NavController.returnToSendAmount(startDestination: SendRoute) {
    if (popBackStack(SendRoute.Amount, inclusive = false)) return
    navigateToSendAmount(startDestination)
}

/** Opens Amount of a new send in place of the one before it, whose amount it never shows. */
internal fun NavController.navigateToSendAmount(startDestination: SendRoute) {
    while (popBackStack(SendRoute.Amount, inclusive = true)) Unit
    leaveSendApproval()
    if (startDestination == SendRoute.Confirm || startDestination == SendRoute.UsdtReview) {
        // A Pay From switch may have replaced the starting confirmation, so clear whichever one is there.
        navigateTo(SendRoute.Amount) { popUpTo(graph.id) }
    } else {
        replaceSendConfirmation(SendRoute.Amount)
    }
}

/** Shows [route] in place of the review, PIN or signing of the send before it, and of its amount if [leavesAmount]. */
internal fun NavController.navigateOverSendApproval(route: SendRoute, leavesAmount: Boolean = false) {
    // QuickPay that is shown takes the next payment itself.
    val isReused = route == SendRoute.QuickPay && currentDestination?.hasRoute<SendRoute.QuickPay>() == true
    if (isReused) return navigateTo(route)
    leaveSendApproval()
    if (leavesAmount) popBackStack(SendRoute.Amount, inclusive = true)
    if (route == SendRoute.QuickPay) leavePayableScreens()
    replaceSendConfirmation(route)
}

/**
 * The request that the QuickPay of [entry] shows, also once it is over. The one on top takes the [latest], and one that
 * leaves keeps its own.
 */
@Composable
internal fun NavController.shownQuickPayRequest(entry: NavBackStackEntry, latest: QuickPayRequest?): QuickPayRequest? {
    var shown by remember { mutableStateOf(latest) }
    LaunchedEffect(latest) {
        if (latest != null && currentBackStackEntry?.id == entry.id) shown = latest
    }
    return shown
}

/** Leaves every screen that can pay, as what QuickPay pays is paid by QuickPay alone. */
private fun NavController.leavePayableScreens() {
    while (popBackStack(SendRoute.Amount, inclusive = true)) Unit
    while (popBackStack(SendRoute.Confirm, inclusive = true)) Unit
    while (popBackStack(SendRoute.UsdtReview, inclusive = true)) Unit
    while (popBackStack<SendRoute.Error>(inclusive = true)) Unit
}

private fun NavController.leaveSendApproval() {
    // An error goes with its send, and so does an approval it covers.
    if (currentDestination?.hasRoute<SendRoute.Error>() == true) popBackStack()
    val shown = currentDestination ?: return
    when {
        // Every other Savings payment waits for as long as a pending one asks for an approval.
        shown.hasRoute<SendRoute.Pending>() ->
            currentBackStackEntry?.savedStateHandle?.set(RECOVERY_PIN_CHECK_RESULT_KEY, false)

        shown.hasRoute<SendRoute.RecoveryPinCheck>() -> cancelRecoveryPinCheck()
        shown.hasRoute<SendRoute.PinCheck>() || shown.hasRoute<SendRoute.HardwareSign>() -> popBackStack()
        shown.hasRoute<SendRoute.FeeRate>() || shown.hasRoute<SendRoute.FeeCustom>() ||
            shown.hasRoute<SendRoute.AddTag>() -> popBackStack(SendRoute.Confirm, inclusive = false)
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
    canPayContacts: Boolean = false,
    preparingRequest: PaykitIncomingRequest? = null,
    /** The subscription this pays the first time, which the user just accepted. */
    startedSubscription: PaykitSubscription? = null,
    onConfirmLockChange: (Boolean) -> Unit = {},
) {
    val autoPayContent = startedSubscription?.let<PaykitSubscription, @Composable () -> Unit> { subscription ->
        {
            SubscriptionFirstPaymentProgress(
                subscription = subscription,
                contact = remember(subscription) { appViewModel.contactProfile(subscription.counterparty) },
            )
        }
    }
    val context = LocalContext.current
    val navController = rememberNavController()
    val entry by navController.currentBackStackEntryAsState()
    // The entries whose screen holds the sheet, two while one takes the other's place.
    val lockingEntries = remember { mutableSetOf<String>() }
    val onEntryLockChange = { entryId: String, isLocked: Boolean ->
        if (isLocked) lockingEntries += entryId else lockingEntries -= entryId
        onConfirmLockChange(lockingEntries.isNotEmpty())
    }
    val connectivityState by appViewModel.isOnline.collectAsStateWithLifecycle()
    val isOffline by remember { derivedStateOf { connectivityState != ConnectivityState.CONNECTED } }
    val lightningState by walletViewModel.lightningState.collectAsStateWithLifecycle()
    val sendUiState by appViewModel.sendUiState.collectAsStateWithLifecycle()
    val isWaitingForNode by appViewModel.isSendWaitingForNode.collectAsStateWithLifecycle()
    val isPaidBySparkAlone by appViewModel.isPaidBySparkAlone.collectAsStateWithLifecycle()
    val isSendSwipeRunning by appViewModel.isSendSwipeRunning.collectAsStateWithLifecycle()
    var routingCacheResetAttempted by rememberSaveable(startDestination) { mutableStateOf(false) }

    val hasAnyChannels = lightningState.channels.isNotEmpty()
    val awaitsSavingsSync = sendUiState.awaitsSavingsSync(lightningState.hasSavingsHistory)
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
    // A switch of the balance or a fee picker that still loads ends with the screen it was picked on, however it's left
    DisposableEffect(navController, appViewModel) {
        val onChange = NavController.OnDestinationChangedListener { _, _, _ -> appViewModel.endFundingSourceWait() }
        navController.addOnDestinationChangedListener(onChange)
        onDispose { navController.removeOnDestinationChangedListener(onChange) }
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
    val isResultShown = entry?.destination?.isPaymentResult() == true
    DisposableEffect(isResultShown) {
        if (isResultShown) appViewModel.onPaymentResultShown(true)
        onDispose { if (isResultShown) appViewModel.onPaymentResultShown(false) }
    }
    // A Spark payment can be submitted before the node runs, and its balance then no longer covers it
    val isPastReview = entry?.destination?.isPastReview() == true
    val isOverlayExempt = showsReviewWhilePreparing(preparingRequest != null, lightningState.nodeLifecycleState) ||
        sendUiState.paykitUsesUsdt || sendUiState.hardwareWalletId != null || sendUiState.isRefusedWithoutNode ||
        isPastSubmission(isPastReview, isSendSwipeRunning)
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
        isPaykitPayment = sendUiState.contactPaymentId != null,
        sparkPaysAlone = isPaidBySparkAlone,
        needsNoChannel = sendUiState.needsNoChannel,
    )
    val shouldShowSyncOverlay = isWaitingForSavingsSync || isWaitingForNodeOverlay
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
    // Beside the look below, which ends once anyone finds a usable channel.
    LaunchedEffect(Unit) { walletViewModel.followUsableChannels() }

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
            if (!appViewModel.beginSend(hardwareWalletId)) {
                appViewModel.hideSheet()
                return@LaunchedEffect
            }
            routingCacheResetAttempted = false
        }
    }
    sendUiState.refusedByEarlierSend?.let { EarlierSendDialog(it, onRead = appViewModel::onEarlierSendRead) }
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
            // The entry is null until navigation settles, also after the activity is recreated
            val hasEntry = entry != null
            LaunchedEffect(hasEntry, reviewing, appViewModel) {
                if (hasEntry) appViewModel.onSendReviewVisible(reviewing)
            }
            fun showHardwareSuccess(txId: String, amountSats: ULong, walletId: String) {
                appViewModel.onSendSuccess(
                    details = NewTransactionSheetDetails(
                        type = NewTransactionSheetType.ONCHAIN,
                        direction = NewTransactionSheetDirection.SENT,
                        paymentHashOrTxId = txId,
                        activityWalletId = walletId,
                        sats = amountSats.toLong(),
                    ),
                    navigate = false,
                )
                appViewModel.clearClipboardForAutoRead()
                navController.navigateTo(SendRoute.Success) {
                    popUpTo(navController.graph.id) { inclusive = true }
                }
            }
            LaunchedEffect(hwSendViewModel, navController) {
                hwSendViewModel.results.collect { result ->
                    when {
                        appViewModel.tellReplacedHardwareSend(result) -> Unit
                        // Paykit asks for the transaction by its ID until the network knows it.
                        result.isPending -> navController.navigateToSendPending(
                            SendRoute.Pending(
                                paymentHash = result.txId,
                                amount = result.amountSats.toLong(),
                                walletId = result.walletId,
                                observeResolution = false,
                                isOnchain = true,
                            )
                        )
                        else -> showHardwareSuccess(result.txId, result.amountSats, result.walletId)
                    }
                    hwSendViewModel.completeBroadcast()
                }
            }
            LaunchedEffect(appViewModel, navController) {
                appViewModel.sendEffect.collect {
                    when (it) {
                        is SendEffect.NavigateToAmount -> navController.navigateToSendAmount(startDestination)
                        is SendEffect.ReturnToAmount -> navController.returnToSendAmount(startDestination)
                        is SendEffect.NavigateToAddress -> navController.navigateTo(SendRoute.Address)
                        is SendEffect.NavigateToScan -> navController.navigateTo(SendRoute.QrScanner)
                        is SendEffect.NavigateToCoinSelection -> navController.navigateToCoinSelection()
                        is SendEffect.NavigateToConfirm -> navController.navigateToSendConfirm()
                        is SendEffect.NavigateToUsdtReview -> navController.navigateTo(SendRoute.UsdtReview)
                        is SendEffect.ShowPaykitConfirmation -> {
                            // Another send shown by now keeps its own screen.
                            if (appViewModel.sendUiState.value.session != it.session) return@collect
                            navController.replaceSendConfirmation(it.route)
                        }
                        is SendEffect.ReviewAgain -> navController.returnToSendConfirm()
                        is SendEffect.ReturnToCodeEntry -> navController.returnToCodeEntry()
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
                        is SendEffect.PopBack -> navController.popBackStack(it.route, inclusive = false)
                        is SendEffect.PaymentSuccess -> {
                            appViewModel.clearClipboardForAutoRead()
                            navController.navigateTo(SendRoute.Success) {
                                popUpTo(navController.graph.id) { inclusive = true }
                            }
                        }

                        is SendEffect.NavigateToQuickPay -> navController.navigateOverSendApproval(SendRoute.QuickPay)
                        is SendEffect.NavigateToWithdrawConfirm -> navController.navigateOverSendApproval(
                            SendRoute.WithdrawConfirm,
                            // A fixed amount isn't entered, so an amount below it is that of another send.
                            leavesAmount = !appViewModel.sendUiState.value.isAmountEditable,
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
                composableWithDefaultTransitions<SendRoute.UsdtReview> { entry ->
                    val uiState by appViewModel.sendUiState.collectAsStateWithLifecycle()
                    PaykitUsdtReview(
                        uiState = uiState,
                        app = appViewModel,
                        onBack = {
                            if (!navController.popBackStack()) {
                                appViewModel.hideSheet()
                            }
                        },
                        onDone = { appViewModel.hideSheet() },
                        onLockChange = { isLocked -> onEntryLockChange(entry.id, isLocked) },
                        autoPayContent = autoPayContent,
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
                    // Spark takes an amountless invoice's or a withdrawal's amount without the node, as a hardware
                    // wallet does, and the node changes nothing for a request that Spending is too low for
                    val isWithoutNode = uiState.hardwareWalletId != null || sparkTakesAmount || sparkTakesWithdraw ||
                        uiState.isRefusedWithoutNode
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
                        SendFeeCustomScreen(
                            viewModel = hiltViewModel<SendFeeViewModel>(parentEntry),
                            onBack = { navController.popBackStack() },
                            onContinue = { speed -> appViewModel.setTransactionSpeed(speed) },
                        )
                    }
                }
                composableWithDefaultTransitions<SendRoute.Confirm> {
                    if (preparingRequest != null && autoPayContent != null) {
                        AutoPayOverlay(isVisible = true, content = autoPayContent)
                        return@composableWithDefaultTransitions
                    }
                    if (preparingRequest != null) {
                        SendConfirmContent(
                            uiState = SendUiState(),
                            isNodeRunning = false,
                            isLoading = false,
                            showBiometrics = false,
                            preparingRequest = preparingRequest,
                            preparingContact = remember(preparingRequest) {
                                appViewModel.contactProfile(preparingRequest.payee)
                            },
                            canGoBack = false,
                        )
                        return@composableWithDefaultTransitions
                    }
                    val uiState by appViewModel.sendUiState.collectAsStateWithLifecycle()
                    val lightningState by walletViewModel.lightningState.collectAsStateWithLifecycle()
                    val isSwipeRunning by appViewModel.isSendSwipeRunning.collectAsStateWithLifecycle()
                    LaunchedEffect(
                        uiState.hardwareWalletId,
                        uiState.address,
                        uiState.amount,
                        uiState.contactPaymentId,
                    ) {
                        val walletId = uiState.hardwareWalletId ?: return@LaunchedEffect
                        val status = hwSendViewModel.retainedSendStatus(
                            uiState.address,
                            uiState.amount,
                            walletId,
                            hasIncomingRequest = uiState.contactPaymentId != null,
                        )
                        appViewModel.applyRetainedSendStatus(walletId, uiState.address, uiState.amount, status)
                    }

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
                        ),
                        canAutoStart = !isOffline && !shouldShowSyncOverlay && !awaitsSavingsSync,
                        isAwaitingSavingsSync = awaitsSavingsSync,
                        syncNodeVariant = syncNodeVariant,
                        canGoBack = navController.previousBackStackEntry != null,
                        onBack = {
                            val didPop = !uiState.isPreparedFeeReview && (
                                navController.popBackStack(SendRoute.Amount, inclusive = false) ||
                                    navController.popBackStack()
                                )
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
                        onLockChange = { isLocked -> onEntryLockChange(it.id, isLocked) },
                        onApprovalChange = { isApproving -> isConfirmApproving = isApproving },
                        onSwipeRelease = appViewModel::onSendSwipeRelease,
                        autoPayContent = autoPayContent,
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
                    HwSendSignScreen(
                        walletId = walletId,
                        sendUiState = uiState,
                        satsPerVByte = satsPerVByte,
                        viewModel = hwSendViewModel,
                        payRequest = appViewModel::payRequestWithHardware,
                        beginPaymentSubmission = appViewModel::beginHardwarePaymentSubmission,
                        maySign = appViewModel::maySignHardwareSend,
                        onBack = {
                            navController.previousBackStackEntry?.savedStateHandle?.resetSendConfirm()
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
                            onClose = { appViewModel.hideSheet() },
                            paymentType = sendDetail.type,
                            modifier = Modifier.gradientBackground()
                        )
                        return@composableWithDefaultTransitions
                    }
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
                    val request = navController.shownQuickPayRequest(it, quickPayRequest)
                        ?: return@composableWithDefaultTransitions
                    key(request.id) {
                        SendQuickPayScreen(
                            requestId = request.id,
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
                                navController.navigateToSendPending(
                                    SendRoute.Pending(
                                        paymentHash = paymentHash,
                                        amount = amount,
                                        retryRoute = SendRetryRoute.QuickPay,
                                        paymentRequest = paymentRequest,
                                        quickPayId = request.id,
                                    )
                                )
                            },
                            onFallBackToConfirm = {
                                if (appViewModel.fallBackFromQuickPay()) {
                                    navController.replaceSendConfirmation(SendRoute.Confirm)
                                }
                            },
                            onShowError = { failure ->
                                navController.navigateTo(
                                    SendRoute.errorFromFailure(
                                        failure = failure,
                                        retryRoute = SendRetryRoute.QuickPay,
                                        quickPayId = request.id,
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
                                route.errorFromFailure(
                                    failure.reason.toSendFailureDetails(
                                        context = context,
                                        paymentRequest = route.paymentRequest ?: sendUiState.failurePaymentRequest(),
                                    ),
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
                // Contacts can be paid while Paykit payments are on; without them this lands on Coming Soon
                composableWithDefaultTransitions<SendRoute.ContactSelect> {
                    if (canPayContacts) {
                        val openingContact by appViewModel.openingContact.collectAsStateWithLifecycle()
                        CancelContactPaymentOnLeave(appViewModel)
                        SendContactSelectScreen(
                            viewModel = hiltViewModel(),
                            openingContact = openingContact,
                            onBack = { navController.popBackStack() },
                            onContactClick = { appViewModel.openContactPayment(it) },
                        )
                    } else {
                        ComingSoonSheetContent(
                            onWalletOverviewClick = { appViewModel.hideSheet() },
                            onBack = { navController.popBackStack() },
                        )
                    }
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
                    val scope = rememberCoroutineScope()
                    SendErrorScreen(
                        title = stringResource(route.failureTitle(sendUiState)),
                        message = if (route.isFirstPaymentFailure(sendUiState)) {
                            stringResource(R.string.subscriptions__first_payment_failed_description)
                        } else {
                            route.message
                        },
                        isRetrying = isRetrying,
                        retryText = stringResource(R.string.subscriptions__retry_payment)
                            .takeIf { sendUiState.isInitialSubscriptionPayment },
                        secondaryText = stringResource(R.string.wallet__payment_requests_not_now)
                            .takeIf { sendUiState.isInitialSubscriptionPayment },
                        onRetry = {
                            if (isRetrying) return@SendErrorScreen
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
                                        if (sendUiState.contactPaymentId != null) {
                                            appViewModel.retryContactPayment()
                                            return@onSuccess
                                        }
                                        val isQuickPay = route.retryRoute == SendRetryRoute.QuickPay
                                        if (isQuickPay && !appViewModel.retryQuickPay(route.quickPayId)) {
                                            return@onSuccess
                                        }
                                        appViewModel.setSendEvent(SendEvent.ClearPayConfirmation)
                                        navController.navigateTo(route.retryRoute.sendRoute) {
                                            popUpTo(navController.graph.id) { inclusive = true }
                                        }
                                    }
                                    .onFailure { appViewModel.toast(it) }
                            }
                        },
                        onContactSupport = {
                            // Its second button is "Not Now".
                            if (sendUiState.isInitialSubscriptionPayment) {
                                appViewModel.hideSheet()
                                return@SendErrorScreen
                            }
                            appViewModel.navigateToReportIssue(
                                route.supportMessage(
                                    paymentMethod = route.supportPaymentMethod(sendUiState),
                                    routingCacheResetAttempted = routingCacheResetAttempted,
                                )
                            )
                        },
                        onClose = if (route.isInvoicePending) {
                            { appViewModel.hideSheet() }
                        } else {
                            null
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
        /** The QuickPay request that pays it, which only its own failure tries again. */
        val quickPayId: String? = null,
    ) : InternalOnly {
        fun errorFromFailure(failure: SendFailureDetails): Error =
            SendRoute.errorFromFailure(failure, retryRoute = retryRoute, quickPayId = quickPayId)
    }

    @Serializable
    data class Error(
        val message: String? = null,
        val retryRoute: SendRetryRoute = SendRetryRoute.Confirm,
        val resetRoutingCachesOnRetry: Boolean = false,
        val failureType: String = "Unknown",
        val paymentRequest: String? = null,
        /** The QuickPay request that failed, as another can be the current one by now. */
        val quickPayId: String? = null,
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
            quickPayId: String? = null,
        ): Error {
            return Error(
                message = failure.message,
                retryRoute = retryRoute,
                resetRoutingCachesOnRetry = failure.resetRoutingCachesOnRetry,
                failureType = failure.failureType,
                paymentRequest = failure.paymentRequest,
                quickPayId = quickPayId,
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

/** Whether an earlier payment of the invoice can still go through, which is told as pending and never as not sent. */
internal val SendRoute.Error.isInvoicePending: Boolean
    get() = failureType == PaykitPaymentFailure.INVOICE_PENDING.name

internal fun SendRoute.Error.isFirstPaymentFailure(state: SendUiState): Boolean =
    state.isInitialSubscriptionPayment && !isInvoicePending

// With USDT, the state still has the wallet that was picked for bitcoin before.
internal fun SendRoute.Error.failureTitle(state: SendUiState): Int {
    if (isInvoicePending) return R.string.hardware__send_payment_pending_title
    if (isFirstPaymentFailure(state)) return R.string.subscriptions__first_payment_failed
    if (state.paykitUsesUsdt) return R.string.wallet__send_error_tx_failed
    return when (retryRoute) {
        SendRetryRoute.QuickPay -> R.string.wallet__send_instant_failed
        SendRetryRoute.Amount, SendRetryRoute.Confirm -> when (state.payMethod) {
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

internal fun SendRoute.Error.supportPaymentMethod(state: SendUiState): String {
    if (state.paykitUsesUsdt) return "usdt"
    return when (retryRoute) {
        SendRetryRoute.QuickPay -> SendMethod.LIGHTNING
        SendRetryRoute.Amount, SendRetryRoute.Confirm -> state.payMethod
    }.supportLabel()
}

private fun SendRoute.Error.supportMessage(
    paymentMethod: String,
    routingCacheResetAttempted: Boolean,
): String {
    return buildString {
        appendLine("I need help with a failed send payment.")
        appendLine()
        appendLine("Failure type: $failureType")
        appendLine("Payment method: $paymentMethod")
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

/** Tells that the invoice of a code was paid or is pending over Lightning, so a hardware wallet doesn't pay it. */
@Composable
private fun EarlierSendDialog(earlier: EarlierSend, onRead: () -> Unit) {
    val (title, text) = when (earlier) {
        is EarlierSend.Paid ->
            R.string.hardware__send_already_paid_title to R.string.hardware__send_already_paid_text

        is EarlierSend.Pending ->
            R.string.hardware__send_payment_pending_title to R.string.hardware__send_payment_pending_text
    }
    AppAlertDialog(
        title = stringResource(title),
        text = stringResource(text),
        onConfirm = onRead,
        onDismiss = onRead,
        dismissText = null,
        properties = DialogProperties(dismissOnClickOutside = false),
        modifier = Modifier.testTag("HardwareSendRefusedDialog")
    )
}

/** A contact whose payment is still being looked up is dropped once the screen it was picked on is left. */
@Composable
fun CancelContactPaymentOnLeave(appViewModel: AppViewModel) {
    val activity = LocalActivity.current
    DisposableEffect(appViewModel) {
        onDispose { if (activity?.isChangingConfigurations != true) appViewModel.cancelContactPaymentOpening() }
    }
}
