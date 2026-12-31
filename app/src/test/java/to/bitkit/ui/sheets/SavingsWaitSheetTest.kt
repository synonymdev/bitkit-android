package to.bitkit.ui.sheets

import android.view.View
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import to.bitkit.ui.components.SyncNodeView
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.viewmodels.SavingsWait
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

@Config(sdk = [34], qualifiers = "w360dp-h640dp")
@RunWith(RobolectricTestRunner::class)
class SavingsWaitSheetTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `a long wait says why and can be closed`() {
        var closed = 0
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            AppThemeSurface { SavingsWaitSheet(isLong = true, onClose = { closed++ }) }
        }
        composeRule.mainClock.advanceTimeBy(500)

        composeRule.onNodeWithText("still syncing", substring = true).assertIsDisplayed()
        // The button ignores a click in the first moments of the system clock
        ShadowSystemClock.advanceBy(1.seconds.toJavaDuration())
        composeRule.onNodeWithTag("SavingsWaitClose").assertIsDisplayed().performClick()
        composeRule.mainClock.advanceTimeBy(500)
        assertEquals(1, closed)
    }

    @Test
    fun `the wait closes the keyboard of the screen it covers`() = assertClosesKeyboard {
        SavingsWaitSheet(isLong = false, onClose = {})
    }

    @Test
    fun `the wait for the node closes the keyboard of the screen it covers`() = assertClosesKeyboard {
        SyncNodeView()
    }

    private fun assertClosesKeyboard(wait: @Composable () -> Unit) {
        val keyboard = object : SoftwareKeyboardController {
            var isShown = true

            override fun show() {
                isShown = true
            }

            override fun hide() {
                isShown = false
            }
        }
        val focusRequester = FocusRequester()
        var isWaiting by mutableStateOf(false)
        lateinit var view: View
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            view = LocalView.current
            CompositionLocalProvider(LocalSoftwareKeyboardController provides keyboard) {
                AppThemeSurface {
                    Box {
                        Column {
                            // Without touch mode Android gives a cleared focus to the first element that can take it
                            Box(modifier = Modifier.size(10.dp).focusable())
                            BasicTextField(
                                value = "",
                                onValueChange = {},
                                modifier = Modifier.focusRequester(focusRequester).testTag("field")
                            )
                        }
                        if (isWaiting) wait()
                    }
                }
            }
        }
        composeRule.runOnUiThread { focusRequester.requestFocus() }
        composeRule.mainClock.advanceTimeBy(500)
        composeRule.onNodeWithTag("field").assertIsFocused()

        composeRule.runOnUiThread {
            isWaiting = true
            Snapshot.sendApplyNotifications()
        }
        composeRule.mainClock.advanceTimeBy(500)
        composeRule.onNodeWithText("connecting", substring = true, ignoreCase = true).assertExists()
        assertFalse(keyboard.isShown)
        composeRule.onNodeWithTag("field").assertIsNotFocused()

        // The screen below is built again and asks for the keyboard
        composeRule.runOnUiThread {
            focusRequester.requestFocus()
            keyboard.show()
            val insets = WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, 600))
                .setVisible(WindowInsetsCompat.Type.ime(), true)
                .build()
            // The window of the test is not edge to edge, so its root would keep the insets for itself
            ViewCompat.dispatchApplyWindowInsets(view, insets)
        }
        composeRule.mainClock.advanceTimeBy(500)
        assertFalse(keyboard.isShown)
        composeRule.onNodeWithTag("field").assertIsNotFocused()
    }

    @Test
    fun `the send sheet shows the wait at once and for a prepared request only when it is long`() {
        assertTrue(showsSavingsWait(SavingsWait.STARTED, isPreparingRequest = false, isPastSubmission = false))
        assertFalse(showsSavingsWait(SavingsWait.STARTED, isPreparingRequest = true, isPastSubmission = false))
        assertTrue(showsSavingsWait(SavingsWait.LONG, isPreparingRequest = true, isPastSubmission = false))
        assertFalse(showsSavingsWait(SavingsWait.LONG, isPreparingRequest = false, isPastSubmission = true))
        assertFalse(showsSavingsWait(SavingsWait.NONE, isPreparingRequest = false, isPastSubmission = false))
    }
}
