package to.bitkit.wear.ui.screens.receive

import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.material3.EdgeButton
import androidx.wear.compose.material3.EdgeButtonSize
import androidx.wear.compose.material3.FilledTonalIconButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.IconButtonDefaults
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import kotlinx.coroutines.delay
import to.bitkit.wear.R
import to.bitkit.wear.data.NfcState
import to.bitkit.wear.ext.openNfcSettings
import to.bitkit.wear.ui.components.BezelLoading
import to.bitkit.wear.ui.components.CenteredScreen
import to.bitkit.wear.ui.components.Confetti
import to.bitkit.wear.ui.components.NfcHint
import to.bitkit.wear.ui.components.NfcHintState
import to.bitkit.wear.ui.components.NfcTagEffect
import to.bitkit.wear.ui.components.PopIn
import to.bitkit.wear.ui.components.QrCode
import to.bitkit.wear.ui.components.ScreenAwake
import to.bitkit.wear.ui.components.SmallAmountRow
import to.bitkit.wear.ui.components.WearPreview
import to.bitkit.wear.ui.components.WearPreviewDevices
import to.bitkit.wear.ui.components.isAmbient
import to.bitkit.wear.ui.components.rememberCelebration
import to.bitkit.wear.ui.modifiers.clickableAlpha
import to.bitkit.wear.ui.screens.home.DisplayAmount
import to.bitkit.wear.ui.theme.Colors
import to.bitkit.wear.ui.theme.SpendingTheme
import kotlin.time.Duration.Companion.minutes

/** The QR's side as a share of the screen: the largest square inside the round screen (1/√2). */
private const val QR_SIZE_FRACTION = 0.707f

/** The size of the check and of the dimmed QR icon. */
private val MARK_SIZE = 56.dp

/** The opacity of the QR icon that stands in for the hidden QR in ambient mode. */
private const val HIDDEN_ALPHA = 0.4f

/** How long the QR keeps the screen on at full brightness without a touch, before it rests. */
internal val QR_AWAKE_LIMIT = 2.minutes

/** The NFC hint's size below the QR: it fits the strip the QR leaves free on the smallest round screen. */
private val NFC_HINT_SIZE = 20.dp

/**
 * The request the watch offers as an NFC tag, or null when it offers none: the invoice the QR shows right now, so
 * not in ambient mode, not while the QR rests and not once paid, with NFC on and on a watch that can act as a tag.
 * Nor while the repeat guard holds reader mode after a tap, [isReaderHeld], since no reader reaches the watch's tag
 * meanwhile. [ReceiveUiState.nfcUri] is already null unless the wallet is ready and the invoice is current.
 */
internal fun receiveTagUri(
    uiState: ReceiveUiState,
    nfc: NfcState,
    hasCardEmulation: Boolean,
    isAmbient: Boolean,
    isResting: Boolean,
    isReaderHeld: Boolean = false,
): String? {
    val isQrShown = uiState.qrContent != null && uiState.paidAmount == null && !isAmbient && !isResting
    val canOffer = isQrShown && hasCardEmulation && nfc == NfcState.On && !isReaderHeld
    return uiState.nfcUri?.takeIf { canOffer && it.isNotBlank() }
}

/**
 * The NFC hint below the QR: animated while the tag is offered, [isOffered]; dimmed and slashed when only NFC being
 * off keeps the invoice on screen from being offered; hidden otherwise, as without NFC hardware, in ambient mode,
 * while the QR rests, while the repeat guard holds reader mode, or when the tag could not be registered.
 */
internal fun receiveNfcHintState(
    uiState: ReceiveUiState,
    nfc: NfcState,
    hasCardEmulation: Boolean,
    isAmbient: Boolean,
    isResting: Boolean,
    isOffered: Boolean,
    isReaderHeld: Boolean = false,
): NfcHintState {
    fun tagUri(nfc: NfcState) = receiveTagUri(uiState, nfc, hasCardEmulation, isAmbient, isResting, isReaderHeld)
    return when {
        nfc == NfcState.Off && tagUri(NfcState.On) != null -> NfcHintState.Disabled
        isOffered && tagUri(nfc) != null -> NfcHintState.Active
        else -> NfcHintState.Hidden
    }
}

/**
 * The receive QR, as large as the round screen allows, at full brightness and with the screen kept on while it
 * shows. After [QR_AWAKE_LIMIT] without a touch it rests: the QR hides behind a dimmed icon and the screen may turn
 * off again, so a forgotten QR does not drain the battery; a tap, or waking the watch from ambient mode, shows it
 * again, as does a tap anywhere on the resting screen. Ambient mode hides it. A paid invoice turns into a check with
 * the amount and its own haptic, above the button that makes a new invoice; the check itself is no button. In
 * ambient mode the check shows without the amount and without the button, as the always-on screen shows no amount.
 *
 * While the QR shows, the watch also offers the invoice as an NFC tag, as the phone's Receive does, with the NFC
 * hint below the QR: see [receiveTagUri].
 */
@Composable
fun ReceiveQrScreen(
    modifier: Modifier = Modifier,
    viewModel: ReceiveViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val isPaid = uiState.paidAmount != null
    val isAmbient = isAmbient()
    var isResting by remember { mutableStateOf(false) }
    var touches by remember { mutableIntStateOf(0) }
    val isQrShown = uiState.qrContent != null && !isPaid && !isAmbient && !isResting
    LaunchedEffect(isQrShown, touches) {
        if (!isQrShown) return@LaunchedEffect
        delay(QR_AWAKE_LIMIT)
        isResting = true
    }
    // A watch that wakes from ambient mode shows the QR again, and so does the invoice after a paid one.
    LaunchedEffect(isAmbient, isPaid) { if (isAmbient || isPaid) isResting = false }
    val nfc by viewModel.nfcState.collectAsStateWithLifecycle()
    val hasCardEmulation by viewModel.hasCardEmulation.collectAsStateWithLifecycle()
    val isReaderHeld by viewModel.isReaderHeld.collectAsStateWithLifecycle()
    // The watch may have slept past the invoice's expiry: the view model reads the clock when the screen is back.
    LifecycleResumeEffect(viewModel) {
        viewModel.onShow()
        onPauseOrDispose {}
    }
    LaunchedEffect(isAmbient) { if (!isAmbient) viewModel.onShow() }
    // The outcome of an earlier payment waits until this screen is left, so it never covers the QR.
    LifecycleStartEffect(viewModel) {
        viewModel.onShownChange(true)
        onStopOrDispose { viewModel.onShownChange(false) }
    }
    var isTagOffered by remember { mutableStateOf(false) }
    NfcTagEffect(
        uri = receiveTagUri(uiState, nfc, hasCardEmulation, isAmbient, isResting, isReaderHeld),
        isCurrent = viewModel::isTagCurrent,
        onOfferChange = { isTagOffered = it },
    )
    val context = LocalContext.current
    ReceiveQrContent(
        uiState = uiState,
        isAmbient = isAmbient,
        isResting = isResting,
        nfcHint = receiveNfcHintState(
            uiState = uiState,
            nfc = nfc,
            hasCardEmulation = hasCardEmulation,
            isAmbient = isAmbient,
            isResting = isResting,
            isOffered = isTagOffered,
            isReaderHeld = isReaderHeld,
        ),
        onNfcSettingsClick = context::openNfcSettings,
        onQrTouch = { touches++ },
        onShowClick = {
            isResting = false
            viewModel.onShow()
        },
        onRefreshClick = viewModel::onRefreshClick,
        modifier = modifier
    )
}

@Composable
internal fun ReceiveQrContent(
    uiState: ReceiveUiState,
    isAmbient: Boolean,
    onRefreshClick: () -> Unit,
    modifier: Modifier = Modifier,
    isResting: Boolean = false,
    nfcHint: NfcHintState = NfcHintState.Hidden,
    onQrTouch: () -> Unit = {},
    onShowClick: () -> Unit = {},
    onNfcSettingsClick: () -> Unit = {},
) = SpendingTheme {
    val qrContent = uiState.qrContent
    val paidAmount = uiState.paidAmount
    // Kept here, above the paid check, so that the decision outlives ambient mode.
    val celebration = rememberCelebration(key = uiState.paidId, isAmbient = isAmbient)
    val haptic = LocalHapticFeedback.current
    LaunchedEffect(uiState.paidId) {
        // A firm click, unlike the confirm pattern a send ends with, so the two never feel alike. It plays in ambient
        // mode too, and not again when the screen is made again.
        if (celebration.isFirstShown) haptic.performHapticFeedback(HapticFeedbackType.LongPress)
    }
    when {
        paidAmount != null -> Paid(
            amount = paidAmount.takeUnless { isAmbient },
            isCelebrated = celebration.isCelebrated,
            onClick = onRefreshClick,
            modifier = modifier
        )
        qrContent != null && isAmbient -> Hidden(modifier = modifier)
        qrContent != null && isResting -> Hidden(onClick = onShowClick, modifier = modifier)
        qrContent != null -> Qr(
            content = qrContent,
            nfcHint = nfcHint,
            onTouch = onQrTouch,
            onNfcSettingsClick = onNfcSettingsClick,
            modifier = modifier
        )
        uiState.isError -> Error(onRetryClick = onRefreshClick, modifier = modifier)
        else -> CenteredScreen(
            overlay = { BezelLoading() },
            modifier = modifier
        ) {
            Image(
                painter = painterResource(R.drawable.ic_ln_circle),
                contentDescription = null,
                modifier = Modifier
                    .size(MARK_SIZE)
                    .testTag("WatchReceiveLoading")
            )
        }
    }
}

@Composable
private fun Qr(
    content: String,
    nfcHint: NfcHintState,
    onTouch: () -> Unit,
    onNfcSettingsClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val currentOnTouch by rememberUpdatedState(onTouch)
    ScreenAwake(isBright = true)
    BoxWithConstraints(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .fillMaxSize()
            // Any touch counts as the wearer still using the QR; it is only watched, never consumed.
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    currentOnTouch()
                }
            }
    ) {
        val screenSize = minOf(maxWidth, maxHeight)
        val qrSize = screenSize * QR_SIZE_FRACTION
        QrCode(
            content = content,
            contentDescription = stringResource(R.string.receive__title),
            modifier = Modifier
                .size(qrSize)
                .testTag("WatchReceiveQr")
        )
        // Centred in the strip between the QR's square, quiet zone included, and the bottom of the screen. The
        // disabled hint's touch area ends at the screen's edge below it; above it reaches into the QR's square, by
        // about its quiet zone on the smallest screen, where a touch does nothing else.
        val strip = (screenSize - qrSize) / 2
        NfcHint(
            state = nfcHint,
            onDisabledClick = onNfcSettingsClick,
            size = NFC_HINT_SIZE,
            disabledTouchBelow = (strip - NFC_HINT_SIZE) / 2,
            activeDescription = stringResource(R.string.receive__nfc_hint),
            activeTag = "WatchReceiveNfc",
            disabledTag = "WatchReceiveNfcOff",
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .offset(y = -(strip - NFC_HINT_SIZE) / 2)
        )
    }
}

@Composable
private fun Hidden(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
) {
    val description = stringResource(R.string.receive__hidden)
    val showLabel = stringResource(R.string.receive__show)
    CenteredScreen(
        modifier = modifier
            .clickableAlpha(onClickLabel = showLabel, enabled = onClick != null, onClick = { onClick?.invoke() })
            .semantics { contentDescription = description }
            .testTag("WatchReceiveHidden")
    ) {
        QrIcon()
    }
}

@Composable
private fun QrIcon(modifier: Modifier = Modifier) {
    Icon(
        painter = painterResource(R.drawable.ic_qr_code),
        contentDescription = null,
        tint = Colors.White.copy(alpha = HIDDEN_ALPHA),
        modifier = modifier.size(MARK_SIZE)
    )
}

@Composable
private fun Paid(
    amount: DisplayAmount?,
    isCelebrated: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isDimmed = amount == null
    CenteredScreen(
        edgeButton = amount?.let { { NewInvoiceButton(onClick) } },
        overlay = { if (isCelebrated) Confetti() },
        modifier = modifier
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier
                .semantics(mergeDescendants = true) {}
                .testTag("WatchReceivePaid")
        ) {
            when {
                isDimmed -> PaidCheck(tint = Colors.White.copy(alpha = HIDDEN_ALPHA))
                isCelebrated -> PopIn { PaidCheck(tint = MaterialTheme.colorScheme.primary) }
                else -> PaidCheck(tint = MaterialTheme.colorScheme.primary)
            }
            amount?.let { SmallAmountRow(amount = it, amountTag = "WatchReceivePaidAmount") }
        }
    }
}

@Composable
private fun PaidCheck(tint: Color) {
    Icon(
        painter = painterResource(R.drawable.ic_check),
        contentDescription = stringResource(R.string.receive__paid),
        tint = tint,
        modifier = Modifier.size(MARK_SIZE)
    )
}

@Composable
private fun NewInvoiceButton(onClick: () -> Unit) {
    EdgeButton(
        onClick = onClick,
        buttonSize = EdgeButtonSize.Small,
        modifier = Modifier.testTag("WatchReceiveNew")
    ) {
        Text(text = stringResource(R.string.receive__new), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun Error(
    onRetryClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    CenteredScreen(modifier = modifier) {
        Text(
            text = stringResource(R.string.receive__error),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.error,
            textAlign = TextAlign.Center,
            modifier = Modifier.testTag("WatchReceiveError")
        )
        FilledTonalIconButton(
            onClick = onRetryClick,
            shapes = IconButtonDefaults.animatedShapes(),
            modifier = Modifier.testTag("WatchReceiveRetry")
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_refresh),
                contentDescription = stringResource(R.string.common__retry),
            )
        }
    }
}

@WearPreviewDevices
@Composable
private fun Preview() {
    WearPreview {
        ReceiveQrContent(
            uiState = ReceiveUiState(qrContent = PREVIEW_INVOICE),
            isAmbient = false,
            onRefreshClick = {},
        )
    }
}

@WearPreviewDevices
@Composable
private fun PreviewNfc() {
    WearPreview {
        ReceiveQrContent(
            uiState = ReceiveUiState(qrContent = PREVIEW_INVOICE),
            isAmbient = false,
            onRefreshClick = {},
            nfcHint = NfcHintState.Active,
        )
    }
}

@WearPreviewDevices
@Composable
private fun PreviewNfcOff() {
    WearPreview {
        ReceiveQrContent(
            uiState = ReceiveUiState(qrContent = PREVIEW_INVOICE),
            isAmbient = false,
            onRefreshClick = {},
            nfcHint = NfcHintState.Disabled,
        )
    }
}

@WearPreviewDevices
@Composable
private fun PreviewPaid() {
    WearPreview {
        ReceiveQrContent(
            uiState = ReceiveUiState(paidId = "id", paidAmount = DisplayAmount(symbol = "₿", text = "21 000")),
            isAmbient = false,
            onRefreshClick = {},
        )
    }
}

@WearPreviewDevices
@Composable
private fun PreviewPaidAmbient() {
    WearPreview {
        ReceiveQrContent(
            uiState = ReceiveUiState(paidId = "id", paidAmount = DisplayAmount(symbol = "₿", text = "21 000")),
            isAmbient = true,
            onRefreshClick = {},
        )
    }
}

@WearPreviewDevices
@Composable
private fun PreviewAmbient() {
    WearPreview {
        ReceiveQrContent(
            uiState = ReceiveUiState(qrContent = PREVIEW_INVOICE),
            isAmbient = true,
            onRefreshClick = {},
        )
    }
}

@WearPreviewDevices
@Composable
private fun PreviewResting() {
    WearPreview {
        ReceiveQrContent(
            uiState = ReceiveUiState(qrContent = PREVIEW_INVOICE),
            isAmbient = false,
            onRefreshClick = {},
            isResting = true,
        )
    }
}

@WearPreviewDevices
@Composable
private fun PreviewError() {
    WearPreview {
        ReceiveQrContent(
            uiState = ReceiveUiState(isError = true),
            isAmbient = false,
            onRefreshClick = {},
        )
    }
}

private const val PREVIEW_INVOICE = "LNBCRT1P5EXAMPLEPP5QQQSYQCYQ5RQWZQFQQQSYQCYQ5RQWZQFQQQSYQCYQ5RQWZQFQYPQDQ0XQRRSS"
