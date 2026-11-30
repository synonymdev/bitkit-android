package to.bitkit.wear.ui.screens.send

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.wear.ui.components.WearPreview
import kotlin.test.assertEquals

/** What a tapped tag without a payment request the watch takes ends on. */
@Config(sdk = [34], qualifiers = "w227dp-h227dp-round")
@RunWith(RobolectricTestRunner::class)
class TagRefusedTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun `a refused tag shows one line and closes on its one action`() {
        var closes = 0
        composeRule.setContent {
            WearPreview {
                TagRefusedScreen(onClose = { closes++ })
            }
        }

        composeRule.onNodeWithTag("WatchTagRefused").assertTextEquals("Not supported")
        composeRule.onNodeWithTag("WatchSendClose").performClick()
        composeRule.waitForIdle()

        assertEquals(1, closes)
    }
}
