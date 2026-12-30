package to.bitkit.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.models.PaykitAmount
import to.bitkit.models.PaykitAsset
import to.bitkit.ui.theme.AppThemeSurface

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PaykitAmountDisplayTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `a price in USDT shows all its decimals on its own screens and cents in a list`() {
        composeRule.setContent {
            AppThemeSurface {
                Column {
                    PaykitAmountDisplay(PaykitAmount(PaykitAsset.USDT, 5_004_321uL))
                    PaykitAmountDisplay(PaykitAmount(PaykitAsset.USDT, 7_500_000uL))
                    PaykitAmountCell(PaykitAmount(PaykitAsset.USDT, 9_004_321uL))
                }
            }
        }

        for (shown in listOf("5.004321", "7.50", "$9.00")) {
            composeRule.onAllNodesWithText(shown).assertCountEquals(1)
        }
    }
}
