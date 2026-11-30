package to.bitkit.wear.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.MaterialTheme
import to.bitkit.wear.R
import to.bitkit.wear.ui.SendOutcomeViewModel
import to.bitkit.wear.ui.ShownOutcome
import to.bitkit.wear.ui.screens.home.DisplayAmount
import to.bitkit.wear.ui.theme.SpendingTheme

private val OUTCOME_ICON_SIZE = 48.dp

/**
 * Tells, over whatever screen is up, how a payment ended that the watch had reported as pending or unknown: a check
 * for one that was sent or a cross for one that failed, with its amount and a haptic, for a moment. It is no screen
 * and takes no action: touches and Back do nothing until it is gone. To a screen reader it is one line, such
 * as "Sent, ₿ 1 000", and a pane with that title, so that it is said when it appears (not tried with TalkBack on a
 * watch yet); the caller hides the screen beneath from it meanwhile. Nothing shows in ambient
 * mode, where the outcome waits for the watch to wake.
 */
@Composable
fun SendOutcomeOverlay(
    modifier: Modifier = Modifier,
    viewModel: SendOutcomeViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    OutcomeOverlay(outcome = uiState.outcome, isAmbient = isAmbient(), modifier = modifier)
}

/** The overlay for the [outcome] the view model shows, or nothing for none; see [SendOutcomeOverlay]. */
@Composable
internal fun OutcomeOverlay(
    outcome: ShownOutcome?,
    isAmbient: Boolean,
    modifier: Modifier = Modifier,
) {
    // Decided above the returns, as the outcome is first shown awake, so that neither waking the watch while it still
    // shows nor the outcome cut short and shown again plays its haptic or its confetti again.
    val celebration = rememberCelebration(
        key = outcome?.id?.takeUnless { isAmbient },
        isAmbient = isAmbient,
        isSuccess = outcome?.isSent == true,
    )
    if (outcome == null || isAmbient) return
    val haptic = LocalHapticFeedback.current
    LaunchedEffect(outcome.id) {
        if (!celebration.isFirstShown) return@LaunchedEffect
        haptic.performHapticFeedback(if (outcome.isSent) HapticFeedbackType.Confirm else HapticFeedbackType.Reject)
    }
    BackHandler {}
    // Each outcome pops in, with its own confetti, also when it follows another.
    key(outcome.id) {
        OutcomeContent(
            outcome = outcome,
            isCelebrated = celebration.isCelebrated && outcome.isSent,
            modifier = modifier
        )
    }
}

/** [isCelebrated] pops a sent outcome's check in under the confetti; see [rememberCelebration]. */
@Composable
internal fun OutcomeContent(
    outcome: ShownOutcome,
    modifier: Modifier = Modifier,
    isCelebrated: Boolean = false,
) = SpendingTheme {
    val description = stringResource(
        R.string.send__outcome_description,
        stringResource(if (outcome.isSent) R.string.send__sent else R.string.send__error_failed),
        "${outcome.amount.symbol} ${outcome.amount.text}",
    )
    val tag = if (outcome.isSent) "WatchOutcomeSent" else "WatchOutcomeFailed"
    Box(modifier = modifier.fillMaxSize()) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) awaitPointerEvent().changes.forEach { it.consume() }
                    }
                }
                // One node with the status and the amount, which the icon alone would not say. It is a pane with that
                // title, as a screen reader is told of a pane that appears and of its title changing, while a live
                // region is announced only on a node that was already there. The tag sits here too, as the children's
                // own semantics are dropped.
                .clearAndSetSemantics {
                    testTag = tag
                    contentDescription = description
                    paneTitle = description
                }
        ) {
            if (isCelebrated) {
                // The check pops in under the confetti on the frame the confirm haptic plays.
                PopIn { OutcomeIcon(outcome) }
            } else {
                OutcomeIcon(outcome)
            }
            SmallAmountRow(amount = outcome.amount, amountTag = "WatchOutcomeAmount")
        }
        if (isCelebrated) Confetti()
    }
}

@Composable
private fun OutcomeIcon(outcome: ShownOutcome) {
    Icon(
        painter = painterResource(if (outcome.isSent) R.drawable.ic_check else R.drawable.ic_close),
        contentDescription = null,
        tint = if (outcome.isSent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
        modifier = Modifier.size(OUTCOME_ICON_SIZE)
    )
}

@WearPreviewDevices
@Composable
private fun PreviewSent() {
    WearPreview {
        OutcomeContent(
            outcome = ShownOutcome("id", isSent = true, DisplayAmount(symbol = "₿", text = "21 000")),
            isCelebrated = true,
        )
    }
}

@WearPreviewDevices
@Composable
private fun PreviewFailed() {
    WearPreview {
        OutcomeContent(outcome = ShownOutcome("id", isSent = false, DisplayAmount(symbol = "₿", text = "21 000")))
    }
}
