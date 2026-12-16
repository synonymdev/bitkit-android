package to.bitkit.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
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

/** The Paykit receipt line of a received payment. Paykit sends the receipt itself, so there is nothing to retry. */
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
            }
        ),
        color = if (status == PaykitReceiptStatus.FAILED) Colors.Red else Colors.White64,
        maxLines = 1,
        modifier = modifier.testTag("PaykitReceiptStatus"),
    )
}

/** An activity row's subtitle followed by the receipt line of its received payment, when it has one. */
@Composable
fun ActivitySubtitleWithReceipt(
    subtitle: String,
    receiptStatus: PaykitReceiptStatus?,
    modifier: Modifier = Modifier,
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier,
    ) {
        // The subtitle, as a long payment note, truncates first, so the receipt line always shows whole.
        CaptionB(
            text = subtitle,
            color = Colors.White64,
            maxLines = 1,
            modifier = Modifier.weight(1f, fill = false)
        )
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
            receiptStatus = PaykitReceiptStatus.FAILED,
        )
    }
}
