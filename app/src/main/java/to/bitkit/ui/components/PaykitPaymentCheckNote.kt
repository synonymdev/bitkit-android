package to.bitkit.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import to.bitkit.R
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors

/** Says a payment may already have been paid and needs checking, while Paykit keeps it as a check. */
@Composable
fun PaykitPaymentCheckNote(modifier: Modifier = Modifier) {
    Row(
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = modifier
            .padding(vertical = 16.dp)
            .semantics(mergeDescendants = true) {}
            .testTag("PaykitPaymentCheckNote")
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_warning),
            contentDescription = null,
            tint = Colors.Yellow,
            modifier = Modifier.size(16.dp)
        )
        Caption(text = stringResource(R.string.wallet__payment_request_needs_check), color = Colors.White64)
    }
}

@Preview
@Composable
private fun Preview() {
    AppThemeSurface {
        PaykitPaymentCheckNote()
    }
}
