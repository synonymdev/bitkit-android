package to.bitkit.wear.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.MaterialTheme
import to.bitkit.wear.R
import to.bitkit.wear.ui.SendOutcomeViewModel
import to.bitkit.wear.ui.ShownOutcome
import to.bitkit.wear.ui.screens.home.DisplayAmount
import to.bitkit.wear.ui.theme.Colors

private val OUTCOME_ICON_SIZE = 48.dp

/**
 * Tells, over whatever screen is up, how a payment ended that the watch had reported as pending or unknown: a check
 * for one that was sent or a cross for one that failed, with its amount and a haptic, for a moment. It is no screen
 * and takes no action: touches wait until it is gone. Nothing shows in ambient mode, where the outcome waits for
 * the watch to wake.
 */
@Composable
fun SendOutcomeOverlay(
    modifier: Modifier = Modifier,
    viewModel: SendOutcomeViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val outcome = uiState.outcome ?: return
    if (isAmbient()) return
    val haptic = LocalHapticFeedback.current
    LaunchedEffect(outcome.id) {
        haptic.performHapticFeedback(if (outcome.isSent) HapticFeedbackType.Confirm else HapticFeedbackType.Reject)
    }
    Content(outcome = outcome, modifier = modifier)
}

@Composable
private fun Content(
    outcome: ShownOutcome,
    modifier: Modifier = Modifier,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) awaitPointerEvent().changes.forEach { it.consume() }
                }
            }
    ) {
        Icon(
            painter = painterResource(if (outcome.isSent) R.drawable.ic_check else R.drawable.ic_close),
            contentDescription = stringResource(
                if (outcome.isSent) R.string.send__sent else R.string.send__error_failed,
            ),
            tint = if (outcome.isSent) Colors.Brand else MaterialTheme.colorScheme.error,
            modifier = Modifier
                .size(OUTCOME_ICON_SIZE)
                .testTag(if (outcome.isSent) "WatchOutcomeSent" else "WatchOutcomeFailed")
        )
        SmallAmountRow(amount = outcome.amount, amountTag = "WatchOutcomeAmount")
    }
}

@WearPreviewDevices
@Composable
private fun PreviewSent() {
    WearPreview {
        Content(outcome = ShownOutcome("id", isSent = true, DisplayAmount(symbol = "₿", text = "21 000")))
    }
}

@WearPreviewDevices
@Composable
private fun PreviewFailed() {
    WearPreview {
        Content(outcome = ShownOutcome("id", isSent = false, DisplayAmount(symbol = "₿", text = "21 000")))
    }
}
