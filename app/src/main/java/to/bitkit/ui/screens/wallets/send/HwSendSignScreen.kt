package to.bitkit.ui.screens.wallets.send

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import to.bitkit.R
import to.bitkit.models.HwFundingSignedTx
import to.bitkit.models.HwWalletVendor
import to.bitkit.ui.components.BalanceHeaderView
import to.bitkit.ui.components.BodySSB
import to.bitkit.ui.components.BottomSheetPreview
import to.bitkit.ui.components.Caption13Up
import to.bitkit.ui.components.FillHeight
import to.bitkit.ui.components.HardwareTransferIllustration
import to.bitkit.ui.components.PrimaryButton
import to.bitkit.ui.components.VerticalSpacer
import to.bitkit.ui.components.illustrationRes
import to.bitkit.ui.components.illustrationRotation
import to.bitkit.ui.components.sendOpenConnectRes
import to.bitkit.ui.scaffold.SheetTopBar
import to.bitkit.ui.screens.transfer.hardware.HwPassphrasePromptSheet
import to.bitkit.ui.shared.modifiers.sheetHeight
import to.bitkit.ui.shared.util.gradientBackground
import to.bitkit.ui.theme.AppTextStyles
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors
import to.bitkit.viewmodels.SendUiState
import kotlin.time.Instant

private const val SEND_SIGN_VISUAL_TOP_RATIO = 0.54f

@Composable
fun HwSendSignScreen(
    walletId: String,
    sendUiState: SendUiState,
    paymentIdentity: String?,
    satsPerVByte: ULong,
    viewModel: HwSendViewModel,
    prepareContactPayment: suspend (HwFundingSignedTx) -> Boolean,
    authorizeContactPayment: suspend (hasAttemptedBroadcast: Boolean) -> Boolean,
    onPaymentDeadlineExpired: suspend (hasAttemptedBroadcast: Boolean) -> Unit,
    beginPaymentSubmission: () -> (() -> Unit),
    onEndedWithoutBroadcast: suspend () -> Unit,
    paymentDeadlineAt: Instant?,
    onBack: () -> Unit,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val wallets by viewModel.wallets.collectAsStateWithLifecycle()
    val vendor = remember(wallets, walletId) {
        wallets.firstOrNull { it.id == walletId }?.vendor ?: HwWalletVendor.TREZOR
    }
    val request = HwSendRequest(
        walletId = walletId,
        address = sendUiState.address,
        amountSats = sendUiState.amount,
        satsPerVByte = satsPerVByte,
        tags = sendUiState.selectedTags,
        paymentRequestId = sendUiState.incomingPaymentRequestId,
        paymentIdentity = paymentIdentity,
        paymentDeadlineAt = paymentDeadlineAt,
    )

    val offersRetry by produceState(false, request, uiState.isSigning, uiState.hasPendingBroadcast) {
        value = viewModel.offersRetry(request)
    }

    val onBackRequest: () -> Unit = { if (uiState.canLeave) onBack() }

    LaunchedEffect(walletId) {
        viewModel.warmUp(walletId)
    }
    DisposableEffect(viewModel) {
        onDispose {
            viewModel.cancel()
        }
    }
    // Without this the sheet's NavHost pops the route itself, ignoring the guard and skipping onBack
    BackHandler(onBack = onBackRequest)

    val signAndBroadcast = {
        viewModel.signAndBroadcast(
            request,
            prepareContactPayment,
            authorizeContactPayment,
            onPaymentDeadlineExpired,
            beginPaymentSubmission,
            onEndedWithoutBroadcast,
        )
    }

    HwSendSignContent(
        amountSats = sendUiState.amount,
        address = sendUiState.address,
        isSigning = uiState.isSigning,
        offersRetry = offersRetry,
        vendor = vendor,
        onBack = onBackRequest,
        onOpenConnect = signAndBroadcast,
    )

    if (uiState.isPassphraseRequired) {
        HwPassphrasePromptSheet(
            isVerifying = uiState.isVerifyingPassphrase,
            onSubmit = { passphrase ->
                viewModel.submitPassphrase(
                    walletId,
                    passphrase,
                    onReady = signAndBroadcast,
                )
            },
            onDismiss = viewModel::dismissPassphrase,
        )
    }
}

@Composable
private fun HwSendSignContent(
    amountSats: ULong,
    address: String,
    isSigning: Boolean,
    offersRetry: Boolean,
    modifier: Modifier = Modifier,
    vendor: HwWalletVendor = HwWalletVendor.TREZOR,
    onBack: () -> Unit = {},
    onOpenConnect: () -> Unit = {},
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .gradientBackground()
            .navigationBarsPadding()
    ) {
        HardwareTransferIllustration(
            drawableRes = vendor.illustrationRes(),
            topRatio = SEND_SIGN_VISUAL_TOP_RATIO,
            rotation = vendor.illustrationRotation(),
        )

        Column(modifier = Modifier.fillMaxSize()) {
            SheetTopBar(
                titleText = stringResource(R.string.hardware__send_sign_title),
                onBack = onBack,
            )
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 16.dp)
            ) {
                VerticalSpacer(16.dp)
                BalanceHeaderView(
                    sats = amountSats.toLong(),
                    useSwipeToHide = false,
                    testTag = "HardwareSendAmount",
                    modifier = Modifier.fillMaxWidth()
                )
                VerticalSpacer(40.dp)
                Caption13Up(
                    text = stringResource(R.string.hardware__send_confirm_address),
                    color = Colors.White64,
                )
                VerticalSpacer(8.dp)
                BodySSB(
                    text = address,
                    style = AppTextStyles.BodySSB.copy(fontFeatureSettings = AppTextStyles.NO_CONTEXTUAL_ALTERNATES),
                    modifier = Modifier.testTag("HardwareSendAddress")
                )
                VerticalSpacer(24.dp)
                HorizontalDivider()
                FillHeight()
                PrimaryButton(
                    text = stringResource(
                        if (offersRetry) R.string.common__retry else vendor.sendOpenConnectRes()
                    ),
                    enabled = !isSigning,
                    isLoading = isSigning,
                    onClick = onOpenConnect,
                    modifier = Modifier.testTag("HardwareSendOpenTrezorConnect")
                )
                VerticalSpacer(16.dp)
            }
        }
    }
}

@Preview(showSystemUi = true)
@Composable
private fun Preview() {
    AppThemeSurface {
        BottomSheetPreview {
            HwSendSignContent(
                amountSats = 100_000u,
                address = "bc1qexampleaddressforconfirmingonthedevice",
                isSigning = false,
                offersRetry = false,
                modifier = Modifier.sheetHeight()
            )
        }
    }
}
