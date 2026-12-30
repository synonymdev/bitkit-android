package to.bitkit.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import to.bitkit.R
import to.bitkit.services.paykit.PaykitReceiptStatus
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors

/** The Paykit receipt line of a received payment. */
@Composable
fun PaykitReceiptStatusView(
    status: PaykitReceiptStatus,
    modifier: Modifier = Modifier,
) {
    CaptionB(
        text = stringResource(
            when (status) {
                PaykitReceiptStatus.SENDING -> R.string.wallet__receipt_sending
                PaykitReceiptStatus.SENT -> R.string.wallet__receipt_sent
                PaykitReceiptStatus.FAILED -> R.string.wallet__receipt_failed
                PaykitReceiptStatus.UNKNOWN -> return
            }
        ),
        color = if (status == PaykitReceiptStatus.FAILED) Colors.Red else Colors.White64,
        modifier = modifier.testTag("PaykitReceiptStatus")
    )
}

/** An activity row's subtitle followed, or where that is too wide continued below, by its payment's receipt line. */
@Composable
fun ActivitySubtitleWithReceipt(
    subtitle: String,
    receiptStatus: PaykitReceiptStatus?,
    modifier: Modifier = Modifier,
) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
        modifier = modifier,
    ) {
        CaptionB(text = subtitle, color = Colors.White64, maxLines = 1)
        if (receiptStatus != null) {
            CaptionB(text = "·", color = Colors.White64, maxLines = 1)
            PaykitReceiptStatusView(status = receiptStatus)
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun Preview() {
    AppThemeSurface {
        ActivitySubtitleWithReceipt(
            subtitle = "14 Nov, 03:10",
            receiptStatus = PaykitReceiptStatus.SENT,
        )
    }
}
