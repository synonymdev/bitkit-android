package to.bitkit.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.window.DialogProperties
import to.bitkit.R
import to.bitkit.ui.scaffold.AppAlertDialog
import to.bitkit.ui.theme.AppThemeSurface

/** Asks before a contact is paid while an earlier payment to it can still go through. */
@Composable
internal fun PayContactAgainDialog(
    onCheckActivity: () -> Unit,
    onContinue: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AppAlertDialog(
        title = stringResource(R.string.wallet__contact_pay_again_title),
        text = stringResource(R.string.wallet__contact_pay_again_text),
        confirmText = stringResource(R.string.wallet__contact_pay_again_continue),
        dismissText = stringResource(R.string.wallet__contact_pay_again_check),
        confirmTestTag = "PayContactAgainContinue",
        dismissTestTag = "PayContactAgainCheck",
        onConfirm = onContinue,
        onDismiss = onCheckActivity,
        onDismissRequest = onDismiss,
        // Neither button leaves things as they are.
        properties = DialogProperties(),
        modifier = modifier.testTag("PayContactAgainDialog")
    )
}

@Preview(showSystemUi = true)
@Composable
private fun Preview() {
    AppThemeSurface {
        PayContactAgainDialog(
            onCheckActivity = {},
            onContinue = {},
            onDismiss = {},
        )
    }
}
