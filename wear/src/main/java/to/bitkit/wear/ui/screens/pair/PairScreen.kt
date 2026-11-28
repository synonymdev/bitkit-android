package to.bitkit.wear.ui.screens.pair

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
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
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.material3.FilledIconButton
import androidx.wear.compose.material3.FilledTonalIconButton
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
 * the phone's, and ends on a check or one line. A watch without a wallet receives the phone's here and leaves through
 * [onWalletReceive]; every other end leaves through [onClose]. The code is hidden in ambient mode and from
 * screenshots, like the restore screens.
 */
@Composable
fun PairScreen(
    onClose: () -> Unit,
    onWalletReceive: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: PairViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val currentOnClose by rememberUpdatedState(onClose)
    val currentOnWalletReceive by rememberUpdatedState(onWalletReceive)
    val step = uiState.step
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
        onCancelClick = viewModel::onCancelClick,
        modifier = modifier
    )
}

@Composable
private fun Content(
    step: PairStep,
    isAmbient: Boolean,
    onConfirmClick: () -> Unit,
    onCancelClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    CenteredScreen(
        overlay = { if (step is PairStep.Waiting || step is PairStep.Working) BezelLoading() },
        modifier = modifier.testTag("WatchPairScreen")
    ) {
        when (step) {
            PairStep.Waiting -> Message(R.drawable.ic_phone, R.string.pair__waiting, "WatchPairWaiting")
            PairStep.Working -> Message(R.drawable.ic_phone, null, "WatchPairWorking")
            is PairStep.Done -> Message(R.drawable.ic_check, R.string.pair__done, "WatchPairDone")
            is PairStep.Failed -> if (step.failure != PairFailure.Dismissed) {
                Message(R.drawable.ic_close, failureText(step.failure), "WatchPairError", isError = true)
            }
            is PairStep.Code -> if (!isAmbient) {
                Code(step = step, onConfirmClick = onConfirmClick, onCancelClick = onCancelClick)
            }
        }
    }
}

@Composable
private fun Code(
    step: PairStep.Code,
    onConfirmClick: () -> Unit,
    onCancelClick: () -> Unit,
) {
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
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        FilledTonalIconButton(
            onClick = onCancelClick,
            modifier = Modifier.testTag("WatchPairCancel")
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_close),
                contentDescription = stringResource(R.string.pair__cancel),
            )
        }
        FilledIconButton(
            onClick = onConfirmClick,
            modifier = Modifier.testTag("WatchPairConfirm")
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_check),
                contentDescription = stringResource(R.string.pair__confirm),
            )
        }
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
            onCancelClick = {},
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
            onCancelClick = {},
        )
    }
}
