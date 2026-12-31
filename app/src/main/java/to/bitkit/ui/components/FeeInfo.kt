package to.bitkit.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import to.bitkit.repositories.shownUnit
import to.bitkit.ui.LocalCurrencies
import to.bitkit.ui.theme.Colors

/** A fee or an amount under its [label]. A null [amount] is not known and shows as a dash. */
@Composable
fun RowScope.FeeInfo(
    label: String,
    amount: Long?,
    modifier: Modifier = Modifier,
    prefix: String? = null,
    isLoading: Boolean = false,
    topPadding: Dp = 16.dp,
) {
    Column(
        modifier = modifier
            .fillMaxHeight()
            .weight(1f)
            .padding(top = topPadding)
    ) {
        Caption13Up(
            text = label,
            color = Colors.White64,
        )
        Spacer(modifier = Modifier.height(8.dp))
        Row {
            prefix?.let { BodySSB(text = "$it ", color = Colors.White64) }
            if (isLoading) {
                GradientCircularProgressIndicator(
                    strokeWidth = 2.dp,
                    modifier = Modifier
                        .padding(vertical = 2.dp)
                        .size(16.dp),
                )
            } else if (amount == null) {
                BodySSB(text = "—")
            } else {
                MoneySSB(sats = amount, unit = LocalCurrencies.current.shownUnit, showSymbol = true)
            }
        }
        Spacer(modifier = Modifier.weight(1f))
        HorizontalDivider(modifier = Modifier.padding(top = 16.dp))
    }
}
