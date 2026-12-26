package to.bitkit.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import to.bitkit.R
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors

/** The spending balance held on Spark, next to a receiving side that has no limit and shows only while it receives. */
@Composable
fun SparkBalanceBar(
    balanceSats: Long,
    isReceiving: Boolean,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier) {
        Row(
            horizontalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    painter = painterResource(R.drawable.ic_sent),
                    contentDescription = null,
                    tint = Colors.Purple,
                    modifier = Modifier.size(14.dp)
                )
                MoneyCaptionB(sats = balanceSats, color = Colors.Purple)
            }
            if (isReceiving) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        painter = painterResource(R.drawable.ic_received),
                        contentDescription = null,
                        tint = Colors.White,
                        modifier = Modifier.size(14.dp)
                    )
                    CaptionB(text = stringResource(R.string.lightning__spark_receiving_unlimited))
                }
            }
        }
        VerticalSpacer(8.dp)
        Row(
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier
                .fillMaxWidth()
                .height(16.dp)
        ) {
            val spendingShape = if (isReceiving) SpendingHalfShape else FullBarShape
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .background(if (balanceSats > 0L) Colors.Purple50 else Colors.Gray5, spendingShape)
            ) {
                if (balanceSats > 0L) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .fillMaxWidth(SPENDING_FILL)
                            .align(Alignment.CenterEnd)
                            .background(Colors.Purple, spendingShape)
                    )
                }
            }
            if (isReceiving) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .background(Colors.White, ReceivingHalfShape)
                )
            }
        }
    }
}

/** The share of the spending track a held balance fills: Spark has no capacity, so the design draws half. */
private const val SPENDING_FILL = 0.5f

private val SpendingHalfShape = RoundedCornerShape(topStart = 8.dp, bottomStart = 8.dp)
private val ReceivingHalfShape = RoundedCornerShape(topEnd = 8.dp, bottomEnd = 8.dp)
private val FullBarShape = RoundedCornerShape(8.dp)

@Preview(showBackground = true)
@Composable
private fun Preview() {
    AppThemeSurface {
        Column {
            SparkBalanceBar(
                balanceSats = 580_000L,
                isReceiving = true,
                modifier = Modifier.padding(16.dp)
            )
            SparkBalanceBar(
                balanceSats = 0L,
                isReceiving = false,
                modifier = Modifier.padding(16.dp)
            )
        }
    }
}
