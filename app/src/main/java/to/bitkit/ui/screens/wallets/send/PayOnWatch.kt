package to.bitkit.ui.screens.wallets.send

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import to.bitkit.R
import to.bitkit.repositories.PayOnWatchResult
import to.bitkit.ui.components.BodyS
import to.bitkit.ui.components.ButtonSize
import to.bitkit.ui.components.SecondaryButton
import to.bitkit.ui.components.VerticalSpacer
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors

/**
 * The send review's secondary action for a Lightning request while the paired watch is reachable: it hands [input]
 * to the watch, which shows its review and asks for its hold to pay, and then shows one line of what became of it.
 */
@Composable
fun PayOnWatch(
    input: String,
    modifier: Modifier = Modifier,
    viewModel: PayOnWatchViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    LaunchedEffect(viewModel) { viewModel.refresh() }
    if (!uiState.isAvailable) return
    Content(
        uiState = uiState,
        onClick = { viewModel.onPayOnWatchClick(input) },
        modifier = modifier,
    )
}

@Composable
private fun Content(
    uiState: PayOnWatchUiState,
    modifier: Modifier = Modifier,
    onClick: () -> Unit = {},
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = modifier) {
        SecondaryButton(
            text = stringResource(R.string.wallet__send_pay_on_watch),
            onClick = onClick,
            icon = {
                Icon(
                    painter = painterResource(R.drawable.ic_watch),
                    contentDescription = null,
                    tint = Colors.Purple,
                    modifier = Modifier.size(16.dp)
                )
            },
            isLoading = uiState.isSending,
            size = ButtonSize.Small,
            fullWidth = false,
            testTag = "SendPayOnWatch",
        )
        uiState.result?.let { result ->
            VerticalSpacer(8.dp)
            BodyS(
                text = stringResource(
                    when (result) {
                        PayOnWatchResult.Sent -> R.string.wallet__send_pay_on_watch_sent
                        PayOnWatchResult.Busy -> R.string.wallet__send_pay_on_watch_busy
                        PayOnWatchResult.Refused -> R.string.wallet__send_pay_on_watch_refused
                        PayOnWatchResult.Unreachable -> R.string.wallet__send_pay_on_watch_unreachable
                    },
                ),
                color = if (result == PayOnWatchResult.Sent) Colors.White64 else Colors.Red,
                textAlign = TextAlign.Center,
                modifier = Modifier.testTag("SendPayOnWatchResult")
            )
        }
        VerticalSpacer(8.dp)
    }
}

@Preview(showBackground = true)
@Composable
private fun Preview() {
    AppThemeSurface {
        Content(uiState = PayOnWatchUiState(isAvailable = true, result = PayOnWatchResult.Sent))
    }
}
