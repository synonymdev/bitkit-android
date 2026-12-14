// Copied from app/src/main/java/to/bitkit/ui/screens/wallets/activity/components/ActivityIcon.kt (its Lightning
// branch and CircularIcon); keep both in sync until a shared module exists. Every watch payment is a Spark one, which
// the phone lists as Lightning, so only that branch is here.
package to.bitkit.wear.ui.screens.activity

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.Icon
import to.bitkit.wear.R
import to.bitkit.wear.models.PaymentState
import to.bitkit.wear.models.WatchPayment
import to.bitkit.wear.ui.theme.Colors

/** The share of the circle the icon inside it takes, as on the phone. */
private const val ICON_FRACTION = 0.5f

/**
 * The phone's activity icon of a Lightning payment: in the spending purple, a cross for a failed payment, an
 * hourglass for a pending one, and otherwise the arrow of its direction, up for sent and down for received.
 */
@Composable
fun ActivityIcon(
    payment: WatchPayment,
    modifier: Modifier = Modifier,
    size: Dp = 32.dp,
) {
    val (icon, description) = when {
        payment.state == PaymentState.Failed -> R.drawable.ic_x to R.string.activity__status_failed
        payment.state == PaymentState.Pending -> R.drawable.ic_hourglass_simple to R.string.activity__status_pending
        payment.isSent -> R.drawable.ic_sent to R.string.activity__sent
        else -> R.drawable.ic_received to R.string.activity__received
    }
    val text = stringResource(description)
    CircularIcon(
        icon = icon,
        iconColor = Colors.Purple,
        backgroundColor = Colors.Purple16,
        size = size,
        modifier = modifier.semantics { contentDescription = text }
    )
}

@Composable
private fun CircularIcon(
    @DrawableRes icon: Int,
    iconColor: Color,
    backgroundColor: Color,
    size: Dp,
    modifier: Modifier = Modifier,
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .size(size)
            .background(backgroundColor, CircleShape)
    ) {
        Icon(
            painter = painterResource(icon),
            contentDescription = null,
            tint = iconColor,
            modifier = Modifier.size(size * ICON_FRACTION)
        )
    }
}
