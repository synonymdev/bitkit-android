package to.bitkit.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import to.bitkit.R
import to.bitkit.services.paykit.PaykitCreditQuestion
import to.bitkit.ui.scaffold.AppAlertDialog

/** Asks the user to accept the risk a refused credit names; shown wherever received payments are credited. */
@Composable
fun PaykitCreditDialog(
    question: PaykitCreditQuestion,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AppAlertDialog(
        title = stringResource(R.string.paykit__credit_title),
        text = stringResource(
            when (question.risk) {
                PaykitCreditQuestion.Risk.MAYBE_CREDITED -> R.string.paykit__credit_maybe_credited_text
                PaykitCreditQuestion.Risk.UNMARKED_CREDIT -> R.string.paykit__credit_unmarked_text
            }
        ),
        confirmText = stringResource(R.string.paykit__credit_confirm),
        dismissText = stringResource(R.string.common__later),
        onConfirm = onConfirm,
        onDismiss = onDismiss,
        confirmTestTag = "PaykitCreditConfirm",
        dismissTestTag = "PaykitCreditLater",
        modifier = modifier,
    )
}
