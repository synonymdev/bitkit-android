package to.bitkit.ui.components

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowSystemClock
import to.bitkit.ui.LocalIsAppLocked
import to.bitkit.ui.theme.AppThemeSurface
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

@Config(application = Application::class, sdk = [34])
@RunWith(RobolectricTestRunner::class)
class PayContactAgainDialogTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val isLocked = mutableStateOf(false)
    private val answers = mutableListOf<String>()

    @Test
    fun `it says that the earlier payment may still go through, and each way out gives its own answer`() {
        show()

        compose.onNodeWithText("Previous payment pending").assertIsDisplayed()
        compose.onNodeWithText(
            "Your previous payment to this contact may still go through. " +
                "Sending another payment could result in paying twice."
        ).assertIsDisplayed()
        tap("Check Activity")
        assertEquals(listOf("check"), answers)

        compose.runOnIdle {
            (ShadowDialog.getLatestDialog() as ComponentDialog).onBackPressedDispatcher.onBackPressed()
        }
        assertEquals(listOf("check", "dismiss"), answers)
        tap("Continue anyway")
        assertEquals(listOf("check", "dismiss", "continue"), answers)
    }

    @Test
    fun `it can't be answered behind the lock`() {
        show()
        compose.runOnIdle { isLocked.value = true }

        compose.onNodeWithTag("PayContactAgainContinue").assertDoesNotExist()
        assertEquals(emptyList(), answers)
    }

    private fun tap(button: String) {
        // One right after another counts as the same tap.
        ShadowSystemClock.advanceBy(1.seconds.toJavaDuration())
        compose.onNodeWithText(button).performClick()
    }

    private fun show() = compose.setContent {
        AppThemeSurface {
            CompositionLocalProvider(LocalIsAppLocked provides isLocked.value) {
                PayContactAgainDialog(
                    onCheckActivity = { answers += "check" },
                    onContinue = { answers += "continue" },
                    onDismiss = { answers += "dismiss" },
                )
            }
        }
    }
}
