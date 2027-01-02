package to.bitkit.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import to.bitkit.services.paykit.PaykitReceiptStatus
import to.bitkit.ui.screens.wallets.activity.components.AmountViewContent
import to.bitkit.ui.theme.AppThemeSurface
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "de-w412dp-h915dp-xxhdpi")
@RunWith(RobolectricTestRunner::class)
class PaykitReceiptStatusViewTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `a receipt line and the date both show in a german activity row`() {
        composeRule.setContent {
            AppThemeSurface {
                // ActivityRow's layout: list and row padding, 40dp icon, weighted text column, amount.
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().padding(16.dp).padding(16.dp),
                ) {
                    Box(Modifier.size(40.dp))
                    Box(Modifier.size(16.dp))
                    Column(Modifier.weight(1f)) {
                        BodyMSB(text = "Empfangen")
                        ActivitySubtitleWithReceipt(
                            subtitle = "14. Nov., 03:10",
                            receiptStatus = PaykitReceiptStatus.FAILED,
                        )
                    }
                    Box(Modifier.size(16.dp))
                    AmountViewContent(title = "15 000", titlePrefix = "+", subtitle = "12,34", subtitleSymbol = "€")
                }
            }
        }

        val line = composeRule.onNodeWithTag("PaykitReceiptStatus", useUnmergedTree = true).getUnclippedBoundsInRoot()
        val date = composeRule.onNodeWithText("14. Nov., 03:10", useUnmergedTree = true).getUnclippedBoundsInRoot()

        assertTrue(line.width.value > 0f, "the receipt line is ${line.width} wide")
        assertTrue(date.width.value > 0f, "the date is ${date.width} wide")
    }

    @Test
    fun `a receipt line too long for the date's line shows whole below it`() {
        composeRule.setContent {
            AppThemeSurface {
                Box(Modifier.width(240.dp)) {
                    ActivitySubtitleWithReceipt(
                        subtitle = "14. Nov., 03:10",
                        receiptStatus = PaykitReceiptStatus.FAILED,
                    )
                }
            }
        }

        val date = composeRule.onNodeWithText("14. Nov., 03:10", useUnmergedTree = true).getUnclippedBoundsInRoot()
        val line = composeRule.onNodeWithTag("PaykitReceiptStatus", useUnmergedTree = true)
        val layouts = mutableListOf<TextLayoutResult>()
        line.fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)

        assertTrue(line.getUnclippedBoundsInRoot().top >= date.bottom)
        assertFalse(layouts.single().hasVisualOverflow)
    }
}
