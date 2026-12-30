package to.bitkit.ui.screens.wallets.usdt

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.synonym.bitkitcore.UsdtBridgeProvider
import com.synonym.bitkitcore.UsdtDestination
import com.synonym.bitkitcore.UsdtQuote
import com.synonym.bitkitcore.UsdtTransferStatus
import com.synonym.bitkitcore.usdtFormatAmount
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.delay
import to.bitkit.R
import to.bitkit.env.Env
import to.bitkit.ext.getClipboardText
import to.bitkit.models.BITCOIN_SYMBOL
import to.bitkit.models.NewTransactionSheetDetails
import to.bitkit.models.NewTransactionSheetDirection
import to.bitkit.models.NewTransactionSheetType
import to.bitkit.models.PubkyProfile
import to.bitkit.models.formatMoney
import to.bitkit.repositories.CrossChainTransferRecordStatus
import to.bitkit.repositories.UsdtSpendingQuote
import to.bitkit.repositories.UsdtWalletState
import to.bitkit.ui.LocalCurrencies
import to.bitkit.ui.components.BodyM
import to.bitkit.ui.components.BodyS
import to.bitkit.ui.components.BodySSB
import to.bitkit.ui.components.BottomSheetPreview
import to.bitkit.ui.components.ButtonSize
import to.bitkit.ui.components.Caption13Up
import to.bitkit.ui.components.CaptionB
import to.bitkit.ui.components.FillHeight
import to.bitkit.ui.components.HorizontalSpacer
import to.bitkit.ui.components.NumberPad
import to.bitkit.ui.components.NumberPadActionButton
import to.bitkit.ui.components.NumberPadType
import to.bitkit.ui.components.PaymentAddressInput
import to.bitkit.ui.components.PaymentRequestInvoiceNote
import to.bitkit.ui.components.PaymentRequestSummary
import to.bitkit.ui.components.PaymentReviewIllustration
import to.bitkit.ui.components.PrimaryButton
import to.bitkit.ui.components.PubkyContactAvatar
import to.bitkit.ui.components.RectangleButton
import to.bitkit.ui.components.SecondaryButton
import to.bitkit.ui.components.SendCell
import to.bitkit.ui.components.SwipeToConfirm
import to.bitkit.ui.components.UsdtAmountHeader
import to.bitkit.ui.components.VerticalSpacer
import to.bitkit.ui.components.usdtExactAmount
import to.bitkit.ui.components.usdtOverviewAmount
import to.bitkit.ui.scaffold.SheetTopBar
import to.bitkit.ui.screens.paymentrequests.PaymentRequestWarning
import to.bitkit.ui.screens.paymentrequests.PaymentRequestWarnings
import to.bitkit.ui.screens.scanner.QrScanningScreen
import to.bitkit.ui.screens.wallets.send.HourglassAnimation
import to.bitkit.ui.shared.UiConstants
import to.bitkit.ui.shared.modifiers.sheetHeight
import to.bitkit.ui.sheets.NewTransactionSheetView
import to.bitkit.ui.theme.AppTextStyles
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors
import to.bitkit.ui.utils.NumberPadInputHandler
import kotlin.time.Duration.Companion.seconds

@Composable
@Suppress("CyclomaticComplexMethod")
internal fun UsdtPaymentContent(
    wallet: UsdtWalletState,
    state: UsdtSendState,
    page: UsdtPage,
    recipient: String,
    amount: String,
    destination: UsdtDestination,
    onRecipientChange: (String) -> Unit,
    onAmountChange: (String) -> Unit,
    onRecipientContinue: (String) -> Unit,
    onPageChange: (UsdtPage) -> Unit,
    onBack: () -> Unit,
    onReview: () -> Unit,
    onConfirm: () -> Unit,
    onDone: () -> Unit,
    onDetails: () -> Unit = {},
    onRetryRecovery: (() -> Unit)? = null,
    onMaximum: (() -> Unit)? = null,
    hideBalance: Boolean = false,
    amountEditable: Boolean = true,
    isScannedAmount: Boolean = false,
    isPaymentRequest: Boolean = false,
    paymentRequestNote: String? = null,
    requestWarnings: ImmutableList<PaymentRequestWarning> = persistentListOf(),
    isMerchantRequest: Boolean = false,
    contact: PubkyProfile? = null,
    isSwitching: Boolean = false,
    onDestinationChange: ((UsdtDestination) -> Unit)? = null,
    destinations: ImmutableList<UsdtDestination> = Env.usdtDestinations.toImmutableList(),
    fundingSource: (@Composable () -> Unit)? = null,
    onSpendingOutcomeShown: () -> Unit = {},
) {
    if (page == UsdtPage.WALLET) return

    var showNetworks by rememberSaveable { mutableStateOf(false) }
    if (showNetworks) {
        BackHandler { showNetworks = false }
        UsdtNetworkPicker(
            destination,
            destinations,
            onSelect = { network ->
                showNetworks = false
                onDestinationChange?.invoke(network)
            },
            onBack = { showNetworks = false },
        )
        return
    }
    val onNetworkClick: (() -> Unit)? = onDestinationChange?.let { { showNetworks = true } }
    val quote = state.quote
    val spendingQuote = state.spendingQuote
    val spendingPayment = state.spendingPayment
    val spendingStatus = spendingPayment?.transfer?.status
    val paymentId = quote?.id ?: spendingPayment?.id ?: spendingQuote?.id
    val hasReview = quote != null || spendingQuote != null
    val status = wallet.transfers.firstOrNull { it.id == quote?.id }?.status
    val completed = state.submitted && !state.busy &&
        (status == UsdtTransferStatus.CONFIRMED || spendingStatus == CrossChainTransferRecordStatus.COMPLETED)
    val pending = state.submitted && !state.busy && !completed
    var hasShownSubmitted by rememberSaveable(paymentId) { mutableStateOf(state.submitted && !state.busy) }
    var showSuccess by rememberSaveable(paymentId) { mutableStateOf(false) }
    LaunchedEffect(paymentId, pending) {
        if (pending) hasShownSubmitted = true
    }
    LaunchedEffect(paymentId, completed) {
        if (completed) {
            delay(1.seconds)
            showSuccess = true
        }
    }
    val showSubmitted = pending || (completed && hasShownSubmitted)
    // The outcome is on screen now, so the journal can close or mark it seen; a kill before this keeps the retry hold.
    LaunchedEffect(spendingPayment?.id, showSubmitted) {
        if (showSubmitted && spendingPayment != null) onSpendingOutcomeShown()
    }
    // A fixed amount (a payment request, or a scanned or linked one) waits for its quote on a confirm screen.
    val preparingConfirmation = !hasReview && page == UsdtPage.AMOUNT && !amountEditable &&
        (isPaymentRequest || isScannedAmount)
    if (showSuccess && completed && paymentId != null) {
        NewTransactionSheetView(
            details = if (spendingPayment != null) {
                NewTransactionSheetDetails(
                    type = NewTransactionSheetType.LIGHTNING,
                    direction = NewTransactionSheetDirection.SENT,
                    activityId = spendingPayment.id,
                    sats = spendingQuote?.debitSats?.toLong() ?: 0L,
                )
            } else {
                NewTransactionSheetDetails(
                    type = NewTransactionSheetType.ONCHAIN,
                    direction = NewTransactionSheetDirection.SENT,
                    activityId = paymentId,
                    usdtAmount = quote?.amount,
                )
            },
            onCloseClick = onDone,
            onDetailClick = onDetails,
            hideBalance = hideBalance,
            modifier = Modifier.fillMaxSize().testTag("UsdtSendSuccess")
        )
        return
    }
    val bridgeNeedsAttention = status == UsdtTransferStatus.BRIDGE_NEEDS_ATTENTION ||
        status == UsdtTransferStatus.BRIDGE_FAILED || spendingStatus == CrossChainTransferRecordStatus.REFUND_NEEDED
    val failed = status == UsdtTransferStatus.FAILED || status == UsdtTransferStatus.REPLACED ||
        spendingPayment?.isFailed == true || spendingStatus == CrossChainTransferRecordStatus.FAILED
    val refunded = status == UsdtTransferStatus.BRIDGE_REFUNDED ||
        spendingStatus == CrossChainTransferRecordStatus.REFUNDED
    val submissionError = state.submissionError(status)
    val title = when {
        showSubmitted && refunded -> R.string.usdt__deposit_refunded
        showSubmitted && bridgeNeedsAttention -> R.string.usdt__bridge_attention
        showSubmitted && submissionError == R.string.wallet__payment_request_expired ->
            R.string.wallet__payment_request_expired
        showSubmitted && failed -> R.string.wallet__send_error_tx_failed
        showSubmitted && submissionError != null -> R.string.common__error
        showSubmitted -> R.string.usdt__submitted
        (hasReview || preparingConfirmation) && isPaymentRequest -> R.string.wallet__payment_request
        hasReview || preparingConfirmation -> R.string.wallet__send_review
        page == UsdtPage.AMOUNT -> R.string.usdt__amount
        else -> R.string.usdt__send_title
    }
    Column(modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        SheetTopBar(stringResource(title), onBack = onBack.takeUnless { state.submitted || state.busy }, action = {
            if (contact != null && !showSubmitted) { PubkyContactAvatar(profile = contact, size = 32.dp) }
        })
        VerticalSpacer(if (hasReview || page == UsdtPage.AMOUNT) 8.dp else 16.dp)
        when {
            showSubmitted -> UsdtSubmittedContent(
                amount = quote?.amount ?: spendingQuote?.usdtAmount,
                isDirect = quote?.destination == UsdtDestination.ARBITRUM,
                isFromSpending = spendingPayment != null,
                failed = failed,
                needsAttention = bridgeNeedsAttention,
                refunded = refunded,
                error = submissionError,
                onDetails = onDetails,
                onDone = onDone,
                onRetryRecovery = onRetryRecovery.takeIf {
                    state.canRetryRecovery && submissionError != null && status == UsdtTransferStatus.PENDING
                },
                retryingRecovery = state.retryingRecovery,
            )
            quote != null -> UsdtConfirmation(
                reviewId = quote.id,
                amount = quote.amount,
                state = state,
                isPaymentRequest = isPaymentRequest,
                paymentRequestNote = paymentRequestNote,
                requestWarnings = requestWarnings,
                contact = contact,
                onConfirm = onConfirm,
                completed = completed,
                onEditAmount = { if (amountEditable) onPageChange(UsdtPage.AMOUNT) },
                fundingSource = fundingSource,
                isSwitching = isSwitching,
                showFeeNote = true,
            ) { UsdtQuoteDetails(quote, contact, isMerchantRequest, fundingSource) }
            spendingQuote != null -> UsdtConfirmation(
                reviewId = spendingQuote.id,
                amount = spendingQuote.usdtAmount,
                state = state,
                isPaymentRequest = isPaymentRequest,
                paymentRequestNote = paymentRequestNote,
                requestWarnings = requestWarnings,
                contact = contact,
                onConfirm = onConfirm,
                completed = completed,
                onEditAmount = { if (amountEditable) onPageChange(UsdtPage.AMOUNT) },
                fundingSource = fundingSource,
                showFeeNote = false,
            ) { UsdtSpendingQuoteDetails(spendingQuote, contact, isMerchantRequest, fundingSource) }
            preparingConfirmation -> UsdtConfirmationLoading(
                amount,
                contact,
                paymentRequestNote,
                state,
                fundingSource,
                onReview,
                isPaymentRequest,
            )
            page == UsdtPage.AMOUNT -> UsdtAmountContent(
                amount,
                destination,
                wallet,
                state,
                onAmountChange,
                onReview,
                onMaximum,
                hideBalance,
                amountEditable,
                onNetworkClick,
                destinations
            )
            page == UsdtPage.MANUAL -> UsdtManualContent(
                recipient,
                destination,
                onRecipientChange,
                onRecipientContinue,
                state.error,
                onNetworkClick,
                destinations
            )
            else -> UsdtRecipientContent(
                destination,
                onRecipientContinue,
                onPageChange,
                state.error,
                onNetworkClick,
                destinations
            )
        }
    }
}

@Composable
private fun ColumnScope.UsdtSubmittedContent(
    amount: ULong?,
    isDirect: Boolean,
    isFromSpending: Boolean,
    failed: Boolean,
    needsAttention: Boolean,
    refunded: Boolean,
    error: Int?,
    onDetails: () -> Unit,
    onDone: () -> Unit,
    onRetryRecovery: (() -> Unit)? = null,
    retryingRecovery: Boolean = false,
) {
    amount?.let { UsdtAmountHeader(usdtFormatAmount(it), displayAmount = usdtOverviewAmount(it)) }
    VerticalSpacer(32.dp)
    BodyM(
        stringResource(
            error ?: when {
                refunded && isFromSpending -> R.string.usdt__bridge_refunded_description_spending
                refunded -> R.string.usdt__bridge_refunded_description
                needsAttention -> R.string.usdt__bridge_attention
                failed -> R.string.usdt__send_failed_description
                isDirect -> R.string.usdt__submitted_description
                else -> R.string.usdt__bridge_submitted_description
            }
        ),
        color = Colors.White64
    )
    FillHeight()
    if (!failed && !needsAttention && !refunded) {
        HourglassAnimation(
            modifier = Modifier.align(Alignment.CenterHorizontally)
        )
    }
    FillHeight()
    if (onRetryRecovery != null) {
        SecondaryButton(
            text = stringResource(R.string.common__retry),
            onClick = onRetryRecovery,
            enabled = !retryingRecovery,
            modifier = Modifier.fillMaxWidth().testTag("UsdtRetryRecovery")
        )
        VerticalSpacer(16.dp)
    }
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        SecondaryButton(
            text = stringResource(R.string.wallet__send_details),
            onClick = onDetails,
            modifier = Modifier.weight(1f)
        )
        PrimaryButton(
            text = stringResource(R.string.common__close),
            onClick = onDone,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun UsdtNetwork(
    destination: UsdtDestination,
    onChange: (() -> Unit)?,
    destinations: ImmutableList<UsdtDestination>
) {
    SendCell(caption = stringResource(R.string.usdt__network)) {
        UsdtNetworkButton(destination, onChange, destinations)
    }
}

@Composable
internal fun UsdtNetworkButton(
    destination: UsdtDestination,
    onChange: (() -> Unit)?,
    destinations: ImmutableList<UsdtDestination>
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.heightIn(
            min = 28.dp
        ).background(Colors.White.copy(alpha = 0.01f), RoundedCornerShape(12.dp))
            .border(1.dp, Colors.White16, RoundedCornerShape(12.dp))
            .clickable(enabled = onChange != null && destinations.size > 1) { onChange?.invoke() }
            .padding(horizontal = 12.dp, vertical = 6.dp).testTag("UsdtNetwork")
    ) {
        Icon(painterResource(R.drawable.usdt_network), null, tint = Colors.Usdt, modifier = Modifier.size(16.dp))
        CaptionB(destination.label, color = Colors.White64, letterSpacing = 0.sp, lineHeight = 13.sp)
    }
}

@Composable
private fun UsdtRecipientContent(
    destination: UsdtDestination,
    onRecipientContinue: (String) -> Unit,
    onPageChange: (UsdtPage) -> Unit,
    error: Int?,
    onNetworkClick: (() -> Unit)?,
    destinations: ImmutableList<UsdtDestination>,
) {
    val context = LocalContext.current
    var emptyClipboard by remember { mutableStateOf(false) }
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val contentHeight = maxHeight
        Column(
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.verticalScroll(rememberScrollState()).heightIn(min = contentHeight)
        ) {
            UsdtNetwork(destination, onNetworkClick, destinations)
            if (!LocalInspectionMode.current) {
                QrScanningScreen(
                    showsGradientBackground = false,
                    isEmbedded = true,
                    readsNearby = true,
                    permissionDescription = stringResource(R.string.usdt__camera_permission_description),
                    permissionAccentColor = Colors.Usdt,
                    onScanSuccess = { it.text?.trim()?.let(onRecipientContinue) },
                    modifier = Modifier.testTag("UsdtScanner")
                )
            } else { FillHeight() }
            RectangleButton(
                label = stringResource(R.string.wallet__payment_request_paste),
                icon = R.drawable.ic_clipboard_text,
                iconTint = Colors.Usdt,
                modifier = Modifier.testTag("UsdtPaste")
            ) {
                val value = context.getClipboardText()?.trim()
                if (value.isNullOrBlank()) {
                    emptyClipboard = true
                } else {
                    emptyClipboard = false
                    onRecipientContinue(value)
                }
            }
            RectangleButton(
                label = stringResource(R.string.wallet__recipient_manual),
                icon = R.drawable.ic_pencil_simple,
                iconTint = Colors.Usdt,
                modifier = Modifier.testTag("UsdtManual")
            ) { onPageChange(UsdtPage.MANUAL) }
            error?.let {
                BodyS(
                    stringResource(it),
                    color = Colors.Brand,
                    modifier = Modifier.testTag("UsdtRecipientError")
                )
            }
            if (emptyClipboard) BodyS(stringResource(R.string.wallet__send_clipboard_empty_text), color = Colors.Brand)
            BodyS(stringResource(R.string.usdt__network_warning), color = Colors.White64)
        }
    }
}

@Composable
private fun UsdtManualContent(
    recipient: String,
    destination: UsdtDestination,
    onRecipientChange: (String) -> Unit,
    onRecipientContinue: (String) -> Unit,
    error: Int?,
    onNetworkClick: (() -> Unit)?,
    destinations: ImmutableList<UsdtDestination>,
) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    Column(modifier = Modifier.fillMaxSize()) {
        UsdtNetwork(destination, onNetworkClick, destinations)
        VerticalSpacer(16.dp)
        Caption13Up(stringResource(R.string.wallet__send_to), color = Colors.White64)
        VerticalSpacer(8.dp)
        PaymentAddressInput(
            value = recipient,
            onValueChange = onRecipientChange,
            placeholder = stringResource(R.string.usdt__address),
            modifier = Modifier.fillMaxWidth().weight(1f).focusRequester(focus).testTag("UsdtRecipient")
        )
        VerticalSpacer(16.dp)
        error?.let {
            BodyS(stringResource(it), color = Colors.Brand, modifier = Modifier.testTag("UsdtRecipientError"))
            VerticalSpacer(16.dp)
        }
        PrimaryButton(
            text = stringResource(R.string.common__continue),
            enabled = recipient.isNotBlank(),
            onClick = { onRecipientContinue(recipient) },
            modifier = Modifier.testTag("UsdtRecipientContinue")
        )
    }
}

@Composable
private fun UsdtAmountContent(
    amount: String,
    destination: UsdtDestination,
    wallet: UsdtWalletState,
    state: UsdtSendState,
    onAmountChange: (String) -> Unit,
    onReview: () -> Unit,
    onMaximum: (() -> Unit)?,
    hideBalance: Boolean,
    amountEditable: Boolean,
    onNetworkClick: (() -> Unit)?,
    destinations: ImmutableList<UsdtDestination>,
) {
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val maxHeight = this.maxHeight
        Column(modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = maxHeight)) {
            UsdtAmountHeader(amount.ifEmpty { "0" }, modifier = Modifier.testTag("UsdtAmount"))
            FillHeight(min = 12.dp)
            state.error?.let {
                BodyS(
                    state.errorMessage(it),
                    color = Colors.Brand,
                    modifier = Modifier.testTag("UsdtError")
                )
                VerticalSpacer(16.dp)
            }
            FlowRow(
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(end = 8.dp).align(Alignment.CenterVertically)) {
                    Caption13Up(
                        stringResource(R.string.wallet__send_available),
                        color = Colors.White64,
                        style = AppTextStyles.CaptionM.copy(letterSpacing = 1.sp),
                    )
                    VerticalSpacer(4.dp)
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (!hideBalance && wallet.balance != null) BodySSB("$", color = Colors.White64)
                        BodySSB(
                            text = if (hideBalance) {
                                UiConstants.HIDE_BALANCE_SHORT
                            } else {
                                wallet.balance?.let { usdtOverviewAmount(it) } ?: "—"
                            },
                            style = AppTextStyles.BodySSB.copy(letterSpacing = 0.sp),
                        )
                    }
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.align(Alignment.CenterVertically),
                ) {
                    NumberPadActionButton(
                        text = "USDT",
                        color = Colors.Usdt,
                        enabled = false,
                        textStyle = AppTextStyles.CaptionM.copy(letterSpacing = 1.sp),
                        onClick = {},
                    )
                    if (onMaximum != null && amountEditable) {
                        NumberPadActionButton(
                            text = stringResource(R.string.common__max),
                            color = Colors.Usdt,
                            onClick = onMaximum,
                            enabled = !state.busy,
                            isLoading = state.preparingMaximum,
                            textStyle = AppTextStyles.CaptionM.copy(letterSpacing = 1.sp),
                            modifier = Modifier.testTag("UsdtMax")
                        )
                    }
                    if (onNetworkClick != null) {
                        UsdtNetworkButton(
                            destination,
                            onNetworkClick.takeUnless { state.busy },
                            destinations,
                        )
                    }
                }
            }
            VerticalSpacer(16.dp)
            HorizontalDivider(color = Colors.White10)
            NumberPad(
                type = NumberPadType.DECIMAL,
                availableHeight = maxHeight,
                enabled = !state.busy && amountEditable,
                onDeleteLongPress = { onAmountChange("") },
                onPress = { key ->
                    onAmountChange(NumberPadInputHandler.handleInput(key, amount, maxLength = 21, maxDecimals = 6))
                },
            )
            PrimaryButton(
                text = stringResource(R.string.common__continue),
                onClick = onReview,
                enabled = amount.isNotEmpty() && !state.busy,
                isLoading = state.busy && !state.preparingMaximum,
                textStyle = AppTextStyles.BodySSB.copy(letterSpacing = 0.sp),
                modifier = Modifier.testTag("UsdtReview")
            )
        }
    }
}

@Composable
private fun UsdtConfirmation(
    reviewId: String,
    amount: ULong,
    state: UsdtSendState,
    isPaymentRequest: Boolean,
    paymentRequestNote: String?,
    requestWarnings: ImmutableList<PaymentRequestWarning>,
    contact: PubkyProfile?,
    onConfirm: () -> Unit,
    completed: Boolean,
    onEditAmount: () -> Unit,
    fundingSource: (@Composable () -> Unit)?,
    showFeeNote: Boolean,
    isSwitching: Boolean = false,
    details: @Composable () -> Unit,
) {
    var showDetails by rememberSaveable(reviewId) { mutableStateOf(false) }
    val swipeProgress = remember { mutableFloatStateOf(0f) }
    val note = paymentRequestNote?.trim()?.takeIf { it.isNotEmpty() }
    val scrollState = rememberScrollState()
    LaunchedEffect(showDetails) { scrollState.scrollTo(0) }
    Column(modifier = Modifier.fillMaxSize()) {
        BoxWithConstraints(modifier = Modifier.weight(1f)) {
            Column(
                verticalArrangement = if (showDetails) Arrangement.Top else Arrangement.SpaceBetween,
                modifier = Modifier.verticalScroll(scrollState).heightIn(min = maxHeight)
            ) {
                UsdtReviewHeader(
                    amount = amount,
                    contact = contact,
                    note = note,
                    isPaymentRequest = isPaymentRequest,
                    showDetails = showDetails,
                    fundingSource = fundingSource,
                    details = details,
                ) {
                    if (!state.busy && !completed) onEditAmount()
                }
                if (requestWarnings.isNotEmpty() && !showDetails) PaymentRequestWarnings(requestWarnings)
                Column(modifier = Modifier.fillMaxWidth()) {
                    if (!showDetails) {
                        PaymentReviewIllustration(
                            swipeProgress = { swipeProgress.floatValue },
                            isUsdt = true,
                            isPaymentRequest = isPaymentRequest,
                            modifier = Modifier.height(256.dp)
                        )
                    }
                    state.error?.let {
                        BodyS(
                            state.errorMessage(it),
                            color = Colors.Brand,
                            modifier = Modifier.testTag("UsdtError")
                        )
                    }
                    UsdtReviewDetailsButton(showDetails) { showDetails = !showDetails }
                }
                if (showDetails && showFeeNote) {
                    FillHeight()
                    UsdtFeeNote()
                }
            }
        }
        SwipeToConfirm(
            text = stringResource(R.string.wallet__send_swipe),
            color = Colors.Usdt,
            onConfirm = onConfirm,
            enabled = !state.busy && !completed && !isSwitching,
            loading = (state.busy || isSwitching) && !completed,
            confirmed = state.busy || state.authenticationRequired || completed,
            progress = swipeProgress,
            textStyle = AppTextStyles.BodySSB.copy(letterSpacing = 0.sp),
            modifier = Modifier.fillMaxWidth().testTag("UsdtConfirm")
        )
    }
}

@Composable
private fun UsdtConfirmationLoading(
    amount: String,
    contact: PubkyProfile?,
    note: String?,
    state: UsdtSendState,
    fundingSource: (@Composable () -> Unit)?,
    onRetry: () -> Unit,
    isPaymentRequest: Boolean,
) {
    Column(modifier = Modifier.fillMaxSize().testTag("UsdtConfirmLoading")) {
        UsdtAmountHeader(amount.ifEmpty { "0" })
        if (fundingSource != null) {
            VerticalSpacer(16.dp)
            Box(modifier = Modifier.align(Alignment.End)) { fundingSource() }
        }
        VerticalSpacer(24.dp)
        if (isPaymentRequest) {
            PaymentRequestSummary(
                profile = contact,
                note = note?.trim()?.takeIf { it.isNotEmpty() },
                accentColor = Colors.Usdt,
            )
        }
        PaymentReviewIllustration(
            swipeProgress = { 0f },
            isPaymentRequest = isPaymentRequest,
            modifier = Modifier.weight(1f),
        )
        state.error?.let {
            BodyS(state.errorMessage(it), color = Colors.Brand, modifier = Modifier.testTag("UsdtError"))
            VerticalSpacer(16.dp)
        }
        // Also offered without an error: a review restored after process death has no quote in flight.
        if (state.error != null || !state.busy) {
            PrimaryButton(
                text = stringResource(R.string.common__try_again),
                onClick = onRetry,
                enabled = !state.busy,
                modifier = Modifier.testTag("UsdtRetryQuote")
            )
            VerticalSpacer(16.dp)
        }
        SwipeToConfirm(
            text = stringResource(R.string.wallet__send_swipe),
            color = Colors.Usdt,
            onConfirm = {},
            enabled = false,
            loading = state.busy,
            confirmed = false,
            progress = remember { mutableFloatStateOf(0f) },
            textStyle = AppTextStyles.BodySSB.copy(letterSpacing = 0.sp),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun ColumnScope.UsdtReviewDetailsButton(showDetails: Boolean, onClick: () -> Unit) {
    PrimaryButton(
        text = stringResource(
            if (showDetails) R.string.common__hide_details else R.string.common__show_details
        ),
        size = ButtonSize.Small,
        onClick = onClick,
        textStyle = UsdtDetailStyles.SmallButton,
        fullWidth = false,
        color = Colors.White06,
        enableGradient = false,
        icon = {
            Icon(
                painterResource(
                    if (showDetails) R.drawable.ic_eye_slash else R.drawable.ic_currency_dollar
                ),
                null,
                tint = Colors.Usdt,
                modifier = Modifier.size(16.dp)
            )
        },
        modifier = Modifier.align(
            Alignment.CenterHorizontally
        ).padding(vertical = 24.dp).testTag("UsdtReviewDetails")
    )
}

@Composable
private fun UsdtFeeNote() {
    BodyS(
        stringResource(R.string.usdt__fee_note),
        color = Colors.White64,
        textAlign = TextAlign.Center,
        letterSpacing = 0.sp,
        modifier = Modifier.fillMaxWidth().padding(bottom = 24.dp)
    )
}

@Composable
private fun UsdtReviewHeader(
    amount: ULong,
    contact: PubkyProfile?,
    note: String?,
    isPaymentRequest: Boolean,
    showDetails: Boolean,
    details: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    fundingSource: (@Composable () -> Unit)? = null,
    onEditAmount: () -> Unit,
) {
    Column(modifier = modifier) {
        UsdtAmountHeader(
            usdtFormatAmount(amount),
            displayAmount = usdtExactAmount(amount),
            onClick = onEditAmount
        )
        if (!showDetails && fundingSource != null) {
            VerticalSpacer(16.dp)
            Box(modifier = Modifier.align(Alignment.End)) { fundingSource() }
        }
        VerticalSpacer(24.dp)
        if (showDetails) {
            details()
            note?.let {
                VerticalSpacer(16.dp)
                PaymentRequestInvoiceNote(it)
            }
        } else if (isPaymentRequest) {
            PaymentRequestSummary(profile = contact, note = note, accentColor = Colors.Usdt)
            VerticalSpacer(16.dp)
        }
    }
}

@Composable
private fun UsdtQuoteDetails(
    quote: UsdtQuote,
    contact: PubkyProfile?,
    isMerchantRequest: Boolean,
    fundingSource: (@Composable () -> Unit)?,
) {
    var showFullAddress by rememberSaveable(quote.recipient) { mutableStateOf(false) }
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        UsdtDetailField(caption = stringResource(R.string.usdt__pay_from), modifier = Modifier.weight(1f)) {
            if (fundingSource != null) {
                fundingSource()
            } else {
                NumberPadActionButton(text = "USDT", color = Colors.Usdt, enabled = false, onClick = {})
            }
        }
        UsdtDetailCell(
            stringResource(R.string.usdt__network),
            UsdtDestination.ARBITRUM.label,
            R.drawable.usdt_network,
            minValueHeight = 28.dp,
            modifier = Modifier.weight(1f)
        )
    }
    VerticalSpacer(16.dp)
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        UsdtDetailCell(
            stringResource(R.string.wallet__activity_payment),
            usdtExactAmount(quote.amount),
            R.drawable.ic_user,
            modifier = Modifier.weight(1f)
        )
        UsdtDetailCell(
            stringResource(R.string.wallet__activity_fee),
            usdtOverviewAmount(quote.maximumFee),
            R.drawable.ic_speed_normal,
            modifier = Modifier.weight(1f)
        )
    }
    VerticalSpacer(16.dp)
    if (quote.destination != UsdtDestination.ARBITRUM) {
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            val estimate = if (quote.bridgeProvider == UsdtBridgeProvider.ORCHESTRA) "±" else ""
            UsdtDetailCell(
                stringResource(R.string.usdt__recipient_gets),
                estimate + usdtReceivedAmount(quote.receivedAmount, paid = quote.amount),
                R.drawable.ic_arrow_down_right,
                modifier = Modifier.weight(1f).testTag("UsdtRecipientAmount")
            )
            UsdtDetailCell(
                stringResource(R.string.usdt__maximum_total),
                usdtOverviewAmount(quote.amount + quote.maximumFee),
                R.drawable.ic_arrow_up_right,
                modifier = Modifier.weight(1f).testTag("UsdtMaximumTotal")
            )
        }
        VerticalSpacer(16.dp)
    }
    if (contact != null) {
        UsdtContactCell(contact, isMerchantRequest)
        VerticalSpacer(16.dp)
    }
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp), modifier = Modifier.height(IntrinsicSize.Min)) {
        UsdtDetailField(
            caption = stringResource(R.string.wallet__activity_address),
            alignDividerToBottom = true,
            modifier = Modifier.weight(1f).fillMaxHeight()
        ) {
            SelectionContainer {
                BodySSB(
                    quote.recipient,
                    maxLines = if (showFullAddress) Int.MAX_VALUE else 1,
                    overflow = if (showFullAddress) TextOverflow.Clip else TextOverflow.MiddleEllipsis,
                    style = UsdtDetailStyles.Value.copy(letterSpacing = 0.sp),
                    modifier = Modifier
                        .clickable { showFullAddress = !showFullAddress }
                        .testTag("UsdtReviewAddress")
                )
            }
        }
        if (quote.destination != UsdtDestination.ARBITRUM) {
            UsdtDetailCell(
                stringResource(R.string.usdt__recipient_network),
                quote.destination.label,
                R.drawable.usdt_network,
                alignDividerToBottom = true,
                modifier = Modifier.weight(1f).fillMaxHeight()
            )
        }
    }
}

@Composable
private fun UsdtSpendingQuoteDetails(
    quote: UsdtSpendingQuote,
    contact: PubkyProfile?,
    isMerchantRequest: Boolean,
    fundingSource: (@Composable () -> Unit)?,
) {
    val displayUnit = LocalCurrencies.current.displayUnit
    var showFullAddress by rememberSaveable(quote.recipient) { mutableStateOf(false) }
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        UsdtDetailField(caption = stringResource(R.string.usdt__pay_from), modifier = Modifier.weight(1f)) {
            fundingSource?.invoke()
        }
        UsdtDetailCell(
            stringResource(R.string.usdt__network),
            quote.destination.label,
            R.drawable.usdt_network,
            minValueHeight = 28.dp,
            modifier = Modifier.weight(1f)
        )
    }
    VerticalSpacer(16.dp)
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        UsdtDetailCell(
            stringResource(R.string.wallet__activity_payment),
            usdtExactAmount(quote.usdtAmount),
            R.drawable.ic_user,
            modifier = Modifier.weight(1f)
        )
        val transferFee = quote.transferFeeSats.takeIf { it > 0uL }
            ?.let { " + $BITCOIN_SYMBOL " + it.formatMoney(displayUnit) }.orEmpty()
        UsdtDetailCell(
            stringResource(R.string.wallet__activity_fee),
            usdtOverviewAmount(quote.fee) + transferFee,
            R.drawable.ic_speed_normal,
            modifier = Modifier.weight(1f).testTag("UsdtSpendingFee")
        )
    }
    VerticalSpacer(16.dp)
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        UsdtDetailCell(
            stringResource(R.string.usdt__recipient_gets),
            "±" + usdtReceivedAmount(quote.recipientGets, paid = quote.usdtAmount),
            R.drawable.ic_arrow_down_right,
            modifier = Modifier.weight(1f).testTag("UsdtRecipientAmount")
        )
        UsdtDetailCell(
            stringResource(R.string.usdt__spending_debit),
            "$BITCOIN_SYMBOL " + quote.debitSats.formatMoney(displayUnit),
            R.drawable.ic_arrow_up_right,
            modifier = Modifier.weight(1f).testTag("UsdtSpendingDebit")
        )
    }
    VerticalSpacer(16.dp)
    if (contact != null) {
        UsdtContactCell(contact, isMerchantRequest)
        VerticalSpacer(16.dp)
    }
    UsdtDetailField(caption = stringResource(R.string.wallet__activity_address)) {
        SelectionContainer {
            BodySSB(
                quote.recipient,
                maxLines = if (showFullAddress) Int.MAX_VALUE else 1,
                overflow = if (showFullAddress) TextOverflow.Clip else TextOverflow.MiddleEllipsis,
                style = UsdtDetailStyles.Value.copy(letterSpacing = 0.sp),
                modifier = Modifier
                    .clickable { showFullAddress = !showFullAddress }
                    .testTag("UsdtReviewAddress")
            )
        }
    }
}

/** What reaches the recipient, as exact as the [paid] amount beside it when that is all of it. */
private fun usdtReceivedAmount(received: ULong, paid: ULong): String =
    if (received == paid) usdtExactAmount(received) else usdtOverviewAmount(received)

@Composable
private fun UsdtContactCell(contact: PubkyProfile, isMerchantRequest: Boolean) {
    SendCell(
        caption = stringResource(
            if (isMerchantRequest) {
                R.string.wallet__send_to
            } else {
                R.string.wallet__payment_request_contact
            }
        )
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            PubkyContactAvatar(profile = contact, size = 20.dp)
            HorizontalSpacer(4.dp)
            BodySSB(contact.name, maxLines = 1)
        }
    }
}

@Preview
@Composable
private fun Preview2() {
    AppThemeSurface {
        BottomSheetPreview {
            Column(modifier = Modifier.sheetHeight().background(Colors.Gray7)) {
                UsdtPaymentContent(
                    UsdtWalletState(), UsdtSendState(), UsdtPage.AMOUNT, "", "125", UsdtDestination.ARBITRUM,
                    {}, {}, {}, {}, {}, {}, {}, {}
                )
            }
        }
    }
}

@Composable
private fun UsdtSendState.errorMessage(resource: Int): String =
    errorAmount?.let { stringResource(resource, it) } ?: stringResource(resource)
