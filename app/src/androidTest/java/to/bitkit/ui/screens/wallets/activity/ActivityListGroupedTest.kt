package to.bitkit.ui.screens.wallets.activity

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToIndex
import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.LightningActivity
import com.synonym.bitkitcore.PaymentState
import com.synonym.bitkitcore.PaymentType
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import org.junit.Rule
import org.junit.Test
import to.bitkit.ext.create
import to.bitkit.ext.nowMillis
import to.bitkit.test.annotations.ComposeUi
import to.bitkit.ui.screens.wallets.activity.components.ActivityListGrouped
import to.bitkit.ui.theme.AppThemeSurface
import kotlin.test.assertEquals

@ComposeUi
class ActivityListGroupedTest {
    private companion object {
        fun payment(id: String, timestamp: ULong): Activity = Activity.Lightning(
            LightningActivity.create(
                id = id,
                txType = PaymentType.RECEIVED,
                status = PaymentState.SUCCEEDED,
                value = 1_000uL,
                invoice = "",
                timestamp = timestamp,
                message = id,
            )
        )

        val older = List(30) { payment("old-$it", timestamp = 1_000uL - it.toULong()) }
        val newer = payment("new", timestamp = (nowMillis() / 1_000).toULong())
    }

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun rowsAddedAboveTheTopOfTheListShow() {
        val items = mutableStateOf(older.toImmutableList())
        setContent(items)
        composeTestRule.onNodeWithText("EARLIER").assertIsDisplayed()

        composeTestRule.runOnIdle { items.value = (older + newer).toImmutableList() }

        composeTestRule.onNodeWithText("TODAY").assertIsDisplayed()
        composeTestRule.onNodeWithText("new").assertIsDisplayed()
    }

    @Test
    fun rowsAddedAboveLeaveAScrolledListInItsPlace() {
        val items = mutableStateOf(older.toImmutableList())
        setContent(items)
        composeTestRule.onNode(hasScrollToIndexAction()).performScrollToIndex(5)
        val row = composeTestRule.onNodeWithText("old-5").assertIsDisplayed()
        val top = row.getUnclippedBoundsInRoot().top

        composeTestRule.runOnIdle { items.value = (older + newer).toImmutableList() }

        row.assertIsDisplayed()
        assertEquals(top, row.getUnclippedBoundsInRoot().top)
    }

    private fun setContent(items: State<ImmutableList<Activity>>) = composeTestRule.setContent {
        AppThemeSurface {
            CompositionLocalProvider(LocalInspectionMode provides true) {
                ActivityListGrouped(
                    items = items.value,
                    onActivityItemClick = {},
                    onEmptyActivityRowClick = {},
                )
            }
        }
    }
}
