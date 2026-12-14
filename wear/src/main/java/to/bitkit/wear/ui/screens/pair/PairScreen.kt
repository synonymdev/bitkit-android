package to.bitkit.wear.ui.screens.pair

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.material3.EdgeButton
import androidx.wear.compose.material3.EdgeButtonSize
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import kotlinx.coroutines.delay
import to.bitkit.wear.R
import to.bitkit.wear.ui.components.BezelLoading
import to.bitkit.wear.ui.components.BlockScreenshots
import to.bitkit.wear.ui.components.CenteredScreen
import to.bitkit.wear.ui.components.ScreenAwake
import to.bitkit.wear.ui.components.WearPreview
import to.bitkit.wear.ui.components.WearPreviewDevices
import to.bitkit.wear.ui.components.isAmbient
import kotlin.time.Duration.Companion.seconds

/** How long the end of a pairing shows before the screen closes by itself. */
private val RESULT_TIME = 3.seconds

/**
 * The watch's side of a pairing with the phone. It waits for the phone, shows the confirmation code to compare with
 * the phone's above the one button that says they match, and ends on a check or one line. Swiping the screen away
 * cancels, at every step. A watch without a wallet receives the phone's here and leaves through
 * [onWalletReceive]; every other end leaves through [onClose]. The code is hidden in ambient mode and from
 * screenshots, like the restore screens. [pairRequests] counts the phone's requests to open this screen that came
 * while it showed: each one starts waiting anew when the last pairing has ended.
 */
@Composable
fun PairScreen(
    pairRequests: Int,
    onClose: () -> Unit,
    onWalletReceive: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: PairViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val currentOnClose by rememberUpdatedState(onClose)
    val currentOnWalletReceive by rememberUpdatedState(onWalletReceive)
    val step = uiState.step
    LaunchedEffect(pairRequests) {
        if (pairRequests > 0) viewModel.onPairRequest()
    }
    LaunchedEffect(step) {
        when (step) {
            is PairStep.Done -> {
                delay(RESULT_TIME)
                if (step.isWalletReceived) currentOnWalletReceive() else currentOnClose()
            }
            is PairStep.Failed -> {
                if (step.failure != PairFailure.Dismissed) delay(RESULT_TIME)
                currentOnClose()
            }
            else -> Unit
        }
    }
    BlockScreenshots()
    ScreenAwake()
    Content(
        step = step,
        isAmbient = isAmbient(),
        onConfirmClick = viewModel::onConfirmClick,
        modifier = modifier
    )
}

@Composable
private fun Content(
    step: PairStep,
    isAmbient: Boolean,
    onConfirmClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val code = (step as? PairStep.Code)?.takeUnless { isAmbient }
    CenteredScreen(
        edgeButton = code?.let { { ConfirmButton(onConfirmClick) } },
        overlay = { if (step is PairStep.Waiting || step is PairStep.Working) BezelLoading() },
        modifier = modifier.testTag("WatchPairScreen")
    ) {
        when (step) {
            PairStep.Waiting -> Message(R.drawable.ic_phone, R.string.pair__connecting, "WatchPairWaiting")
            PairStep.Working -> Message(R.drawable.ic_phone, null, "WatchPairWorking")
            is PairStep.Done -> Message(R.drawable.ic_check, R.string.pair__done, "WatchPairDone")
            is PairStep.Failed -> if (step.failure != PairFailure.Dismissed) {
                Message(R.drawable.ic_close, failureText(step.failure), "WatchPairError", isError = true)
            }
            is PairStep.Code -> code?.let { Code(it) }
        }
    }
}

@Composable
private fun Code(step: PairStep.Code) {
    Text(
        text = step.phoneName,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        modifier = Modifier.testTag("WatchPairPhone")
    )
    Text(
        text = step.code,
        style = MaterialTheme.typography.displaySmall,
        textAlign = TextAlign.Center,
        maxLines = 1,
        modifier = Modifier.testTag("WatchPairCode")
    )
}

@Composable
private fun ConfirmButton(onClick: () -> Unit) {
    EdgeButton(
        onClick = onClick,
        buttonSize = EdgeButtonSize.Small,
        modifier = Modifier.testTag("WatchPairConfirm")
    ) {
        Text(text = stringResource(R.string.pair__confirm), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun Message(
    icon: Int,
    text: Int?,
    testTag: String,
    isError: Boolean = false,
) {
    Icon(
        painter = painterResource(icon),
        contentDescription = null,
        tint = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.size(32.dp)
    )
    text?.let {
        Text(
            text = stringResource(it),
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.testTag(testTag)
        )
    }
}

private fun failureText(failure: PairFailure): Int = when (failure) {
    PairFailure.Dismissed, PairFailure.Cancelled -> R.string.pair__error_cancelled
    PairFailure.TimedOut -> R.string.pair__error_timeout
    PairFailure.DifferentWallet -> R.string.pair__error_different_wallet
    PairFailure.UpdateRequired -> R.string.pair__error_update
    PairFailure.Unverified -> R.string.pair__error_unverified
    PairFailure.InsecureKey -> R.string.restore__error_insecure
    PairFailure.Failed -> R.string.pair__error_failed
}

@WearPreviewDevices
@Composable
private fun PreviewCode() {
    WearPreview {
        Content(
            step = PairStep.Code("048213", "Pixel 9"),
            isAmbient = false,
            onConfirmClick = {},
        )
    }
}

@WearPreviewDevices
@Composable
private fun PreviewFailed() {
    WearPreview {
        Content(
            step = PairStep.Failed(PairFailure.DifferentWallet),
            isAmbient = false,
            onConfirmClick = {},
        )
    }
}
