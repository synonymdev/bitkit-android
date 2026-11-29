package to.bitkit.wear.ui.screens.activity

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import to.bitkit.wear.R
import to.bitkit.wear.ext.UiDateStyle
import to.bitkit.wear.ext.uiDateText
import to.bitkit.wear.models.BitcoinDisplayUnit
import to.bitkit.wear.models.PaymentState
import to.bitkit.wear.models.WatchPayment
import to.bitkit.wear.ui.components.BezelLoading
import to.bitkit.wear.ui.components.CenteredScreen
import to.bitkit.wear.ui.components.LargeAmountRow
import to.bitkit.wear.ui.components.WearPreview
import to.bitkit.wear.ui.components.WearPreviewDevices
import to.bitkit.wear.ui.components.isAmbient
import to.bitkit.wear.ui.screens.home.bitcoinAmount
import to.bitkit.wear.ui.theme.Colors

/** The size of the status icon beside the status word. */
private val STATUS_ICON_SIZE = 24.dp

/** The most lines a payment's note takes; a longer one ends in an ellipsis. */
private const val MESSAGE_MAX_LINES = 2

/**
 * One payment of the activity list: its amount, the fee of a send, its note when it has one, when it was made and
 * its status. It reads the
 * payment from the list's [viewModel], which belongs to Home.
 */
@Composable
fun ActivityDetailScreen(
    paymentId: String,
    viewModel: ActivityViewModel,
    modifier: Modifier = Modifier,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val payment = uiState.payment(paymentId)
    if (payment == null) {
        Missing(isLoading = !uiState.isLoaded, modifier = modifier)
        return
    }
    Content(payment = payment, unit = uiState.unit, isAmbient = isAmbient(), modifier = modifier)
}

/** Stands in for a payment the list does not hold: while the list loads, or after newer payments pushed it out. */
@Composable
private fun Missing(
    isLoading: Boolean,
    modifier: Modifier = Modifier,
) {
    CenteredScreen(
        overlay = { if (isLoading) BezelLoading() },
        modifier = modifier
    ) {
        DimIcon(modifier = Modifier.testTag("WatchActivityDetailMissing"))
    }
}

@Composable
private fun Content(
    payment: WatchPayment,
    unit: BitcoinDisplayUnit,
    isAmbient: Boolean,
    modifier: Modifier = Modifier,
) {
    CenteredScreen(modifier = modifier) {
        if (!isAmbient) {
            BoxWithConstraints(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxWidth()) {
                LargeAmountRow(
                    amount = bitcoinAmount(payment.amountSats.toLong(), unit),
                    maxWidth = maxWidth,
                    amountTag = "WatchActivityDetailAmount",
                    symbolTag = "WatchActivityDetailSymbol",
                )
            }
        }
        if (payment.isSent && payment.feeSats > 0uL && !isAmbient) {
            val fee = bitcoinAmount(payment.feeSats.toLong(), unit)
            Line(
                text = stringResource(R.string.send__fee, "${fee.symbol} ${fee.text}"),
                modifier = Modifier.testTag("WatchActivityDetailFee")
            )
        }
        payment.message?.takeIf { !isAmbient }?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center,
                maxLines = MESSAGE_MAX_LINES,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("WatchActivityDetailMessage")
            )
        }
        // The phone's activity detail writes the day and the time, without the year.
        Line(
            text = uiDateText(payment.timestampSecs, UiDateStyle.DATE_TIME, rememberIs24HourFormat()),
            modifier = Modifier.testTag("WatchActivityDetailTime")
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            ActivityIcon(payment = payment, size = STATUS_ICON_SIZE)
            Text(
                text = stringResource(payment.state.text()),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.testTag("WatchActivityDetailStatus")
            )
        }
    }
}

private fun PaymentState.text(): Int = when (this) {
    PaymentState.Completed -> R.string.activity__status_completed
    PaymentState.Pending -> R.string.activity__status_pending
    PaymentState.Failed -> R.string.activity__status_failed
}

@Composable
private fun Line(
    text: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = Colors.White64,
        textAlign = TextAlign.Center,
        maxLines = 1,
        modifier = modifier
    )
}

@WearPreviewDevices
@Composable
private fun Preview() {
    WearPreview {
        Content(payment = PreviewPayment.copy(message = "Coffee"), unit = BitcoinDisplayUnit.MODERN, isAmbient = false)
    }
}
