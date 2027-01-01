package to.bitkit.ui.components

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.window.DialogProperties
import kotlinx.collections.immutable.persistentListOf
import to.bitkit.R
import to.bitkit.models.BITCOIN_SYMBOL
import to.bitkit.models.formatToModernDisplay
import to.bitkit.ui.LocalIsAppLocked
import to.bitkit.ui.shared.modifiers.rememberDebouncedClick
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors
import to.bitkit.usecases.EarlierPaymentQuestion
import to.bitkit.usecases.EarlierTransfer

/** Asks before a payment to a person whom an earlier one can still reach. A tap outside is no answer. */
@Composable
fun EarlierPaymentDialog(
    question: EarlierPaymentQuestion,
    onSendAgain: () -> Unit,
    onView: () -> Unit,
    onPayAnyway: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    QuestionDialog(text = question.text(), onDismiss = onCancel, modifier = modifier.testTag("EarlierPaymentDialog")) {
        when (question.wayOut) {
            EarlierPaymentQuestion.WayOut.SendAgain ->
                Answer(R.string.wallet__send_dropped_prompt_again, "EarlierPaymentSendAgain", onSendAgain)

            is EarlierPaymentQuestion.WayOut.ViewPending, EarlierPaymentQuestion.WayOut.ViewActivity ->
                Answer(R.string.wallet__send_dropped_prompt_view, "EarlierPaymentView", onView)

            EarlierPaymentQuestion.WayOut.None -> Unit
        }
        if (question.canPayAnyway) {
            Answer(question.payAnywayText(), "EarlierPaymentPayAnyway", onPayAnyway)
        }
        Answer(R.string.common__cancel, "EarlierPaymentCancel", onCancel, Colors.White64)
    }
}

/** Asks before a transfer to Spending while an earlier one can still go through. [onView] is null without a way. */
@Composable
fun EarlierTransferDialog(
    transfer: EarlierTransfer,
    onView: (() -> Unit)?,
    onTransferAnyway: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val amount = "$BITCOIN_SYMBOL ${transfer.amountSats.formatToModernDisplay()}"
    QuestionDialog(
        text = stringResource(R.string.lightning__transfer_earlier_text).replace("{amount}", amount),
        onDismiss = onCancel,
        modifier = modifier.testTag("EarlierTransferDialog")
    ) {
        onView?.let { Answer(R.string.wallet__send_dropped_prompt_view, "EarlierTransferView", it) }
        Answer(R.string.lightning__transfer_earlier_continue, "EarlierTransferContinue", onTransferAnyway)
        Answer(R.string.common__cancel, "EarlierTransferCancel", onCancel, Colors.White64)
    }
}

@Composable
private fun QuestionDialog(
    text: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    answers: @Composable () -> Unit,
) {
    if (LocalIsAppLocked.current) return
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = { Column(horizontalAlignment = Alignment.End) { answers() } },
        title = { Title(text = stringResource(R.string.wallet__send_dropped_prompt_title)) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                BodyM(text = text, color = Colors.White64)
            }
        },
        shape = MaterialTheme.shapes.medium,
        properties = DialogProperties(dismissOnClickOutside = false, dismissOnBackPress = true),
        containerColor = Colors.Gray5,
        modifier = modifier.semantics { testTagsAsResourceId = true },
    )
}

@Composable
private fun Answer(text: Int, testTag: String, onClick: () -> Unit, color: Color = Color.Unspecified) {
    TextButton(
        onClick = rememberDebouncedClick(onClick = onClick),
        modifier = Modifier.testTag(testTag)
    ) {
        BodyMSB(text = stringResource(text), color = color)
    }
}

@Composable
private fun EarlierPaymentQuestion.text(): String {
    val amount = amountSats?.let { "$BITCOIN_SYMBOL ${it.formatToModernDisplay()}" }
    return stringResource(promptText())
        .replace("{amount}", amount.orEmpty())
        .replace("{recipient}", recipient.orEmpty())
}

@StringRes
internal fun EarlierPaymentQuestion.promptText(): Int = when {
    isReplaced && amountSats == null -> R.string.wallet__send_replace_prompt_text_no_amount
    isReplaced -> R.string.wallet__send_replace_prompt_text
    isDropped && amountSats == null -> R.string.wallet__send_dropped_prompt_text_no_amount
    isDropped -> R.string.wallet__send_dropped_prompt_text
    amountSats == null -> R.string.wallet__send_unknown_prompt_text_no_amount
    else -> R.string.wallet__send_unknown_prompt_text
}

@StringRes
internal fun EarlierPaymentQuestion.payAnywayText(): Int =
    if (isReplaced) R.string.wallet__send_replace_prompt_continue else R.string.wallet__send_dropped_prompt_continue

@Preview(showSystemUi = true)
@Composable
private fun Preview() {
    AppThemeSurface {
        EarlierPaymentDialog(
            question = EarlierPaymentQuestion(
                txid = "",
                txids = persistentListOf(),
                isDropped = true,
                amountSats = 50_000uL,
                recipient = "Satoshi",
                wayOut = EarlierPaymentQuestion.WayOut.SendAgain,
                canPayAnyway = true,
            ),
            onSendAgain = {},
            onView = {},
            onPayAnyway = {},
            onCancel = {},
        )
    }
}
