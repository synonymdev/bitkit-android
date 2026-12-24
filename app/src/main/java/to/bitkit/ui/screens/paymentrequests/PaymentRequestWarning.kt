package to.bitkit.ui.screens.paymentrequests

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import to.bitkit.R
import to.bitkit.ui.components.BodyM
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors

/** What may have happened to a request without this wallet knowing, which the user reads before paying it. */
enum class PaymentRequestWarning(@StringRes val text: Int, val testTag: String) {
    /** The payee may have canceled it since the backup this wallet was restored from. */
    HELD_AFTER_RESTORE(R.string.wallet__payment_request_held_after_restore, "PaymentRequestHeldAfterRestore"),

    /** It may have been paid, or canceled, before the server lost the account. */
    BEFORE_LOSS(R.string.wallet__payment_request_before_loss, "PaymentRequestBeforeLoss"),

    /** The same for a payment of a subscription, whose later payments may have been made too. */
    PERIOD_BEFORE_LOSS(R.string.subscriptions__payment_before_loss, "PaymentRequestBeforeLoss"),
}

@Composable
fun PaymentRequestWarnings(
    warnings: ImmutableList<PaymentRequestWarning>,
    modifier: Modifier = Modifier,
) {
    Column(
        verticalArrangement = Arrangement.spacedBy(16.dp),
        modifier = modifier
    ) {
        warnings.forEach {
            BodyM(
                text = stringResource(it.text),
                color = Colors.White64,
                modifier = Modifier.testTag(it.testTag)
            )
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun Preview() {
    AppThemeSurface {
        PaymentRequestWarnings(PaymentRequestWarning.entries.toImmutableList())
    }
}
