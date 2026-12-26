package to.bitkit.ui.screens.wallets.send

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import to.bitkit.R
import to.bitkit.models.NodeLifecycleState
import to.bitkit.models.SendFailureDetails
import to.bitkit.repositories.QuickPaySession
import to.bitkit.ui.components.BalanceHeaderView
import to.bitkit.ui.components.BottomSheetPreview
import to.bitkit.ui.components.Display
import to.bitkit.ui.components.SyncNodeView
import to.bitkit.ui.scaffold.SheetTopBar
import to.bitkit.ui.screens.transfer.components.TransferAnimationView
import to.bitkit.ui.shared.modifiers.sheetHeight
import to.bitkit.ui.shared.util.gradientBackground
import to.bitkit.ui.sheets.canSendWithoutWaiting
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors
import to.bitkit.ui.utils.withAccent
import to.bitkit.viewmodels.QuickPayData
import to.bitkit.viewmodels.QuickPayResult
import to.bitkit.viewmodels.QuickPayViewModel

@Composable
fun SendQuickPayScreen(
    requestId: String,
    quickPayData: QuickPayData,
    isRequestActive: Boolean,
    replaysOpenPayment: Boolean = false,
    canPayWithoutNode: Boolean,
    onPaymentComplete: (String, Long) -> Unit,
    onPaymentPending: (String, Long, String) -> Unit,
    onFallBackToConfirm: () -> Unit,
    onShowError: (SendFailureDetails) -> Unit,
    canStart: () -> Boolean = { true },
    viewModel: QuickPayViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val lightningState by viewModel.lightningState.collectAsStateWithLifecycle()
    val session = remember { QuickPaySession(requestId = requestId) }

    DisposableEffect(session) {
        viewModel.attach(session)
        onDispose { viewModel.detach(session) }
    }

    // Spark pays a Quick Pay invoice it can cover without the node, so only an otherwise unpayable one waits. A
    // payment already tracked only replays its status, which needs no node.
    val canPay = canSendWithoutWaiting(
        isNodeRunning = lightningState.nodeLifecycleState is NodeLifecycleState.Running,
        isHardwareWallet = false,
        sparkCanPay = canPayWithoutNode,
        isSubmitted = replaysOpenPayment,
    )
    // A replay never sends a new payment: if the tracked one ended meanwhile, the payer reviews it on Confirm
    val canDispatch = { canStart() && !replaysOpenPayment }
    LaunchedEffect(quickPayData, canPay, isRequestActive) {
        if (isRequestActive && canPay) {
            // Checked where a new payment starts and again at its first submission: navigation, waiting for funds and
            // preparing the invoice can all outlast a wallet lock.
            viewModel.pay(session, quickPayData, canDispatch = canDispatch)
        }
    }

    LaunchedEffect(uiState.result, isRequestActive) {
        // A superseded request keeps rendering only for the exit transition; its results must not
        // navigate. An unacknowledged error is flushed to a toast when the session detaches.
        if (!isRequestActive) return@LaunchedEffect
        when (val result = uiState.result) {
            is QuickPayResult.Success -> {
                onPaymentComplete(result.paymentHash, result.amountWithFee)
            }
            is QuickPayResult.Pending -> {
                onPaymentPending(result.paymentHash, result.amount, result.paymentRequest)
            }
            is QuickPayResult.FallBackToConfirm -> onFallBackToConfirm()
            is QuickPayResult.Error -> {
                viewModel.acknowledge(session)
                onShowError(result.failure)
            }
            null -> Unit // continue showing loading state
        }
    }

    Content(
        amount = quickPayData.sats,
        nodeLifecycleState = if (canPay) NodeLifecycleState.Running else lightningState.nodeLifecycleState,
    )
}

@Composable
private fun Content(
    amount: ULong,
    modifier: Modifier = Modifier,
    nodeLifecycleState: NodeLifecycleState = NodeLifecycleState.Stopped,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .gradientBackground()
            .navigationBarsPadding()
    ) {
        SheetTopBar(stringResource(R.string.wallet__send_quickpay__nav_title))

        when (nodeLifecycleState) {
            is NodeLifecycleState.Running -> {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 16.dp)
                ) {
                    Spacer(modifier = Modifier.height(16.dp))
                    BalanceHeaderView(sats = amount.toLong(), modifier = Modifier.fillMaxWidth())

                    Spacer(modifier = Modifier.weight(1f))
                    TransferAnimationView(
                        largeCircleRes = R.drawable.ln_sync_large,
                        smallCircleRes = R.drawable.ln_sync_small,
                        contentRes = R.drawable.coin_stack_4,
                    )
                    Spacer(modifier = Modifier.weight(1f))

                    Display(
                        text = stringResource(R.string.wallet__send_quickpay__title)
                            .withAccent(accentColor = Colors.Purple)
                    )

                    Spacer(modifier = Modifier.height(16.dp))
                }
            }

            else -> {
                SyncNodeView(modifier = Modifier.fillMaxSize())
            }
        }
    }
}

@Preview(showSystemUi = true)
@Composable
private fun Preview() {
    AppThemeSurface {
        BottomSheetPreview {
            Content(
                amount = 50_000u,
                nodeLifecycleState = NodeLifecycleState.Running,
                modifier = Modifier.sheetHeight(),
            )
        }
    }
}

@Preview(showSystemUi = true)
@Composable
private fun PreviewNodeInit() {
    AppThemeSurface {
        BottomSheetPreview {
            Content(
                amount = 50_000u,
                nodeLifecycleState = NodeLifecycleState.Initializing,
                modifier = Modifier.sheetHeight(),
            )
        }
    }
}
