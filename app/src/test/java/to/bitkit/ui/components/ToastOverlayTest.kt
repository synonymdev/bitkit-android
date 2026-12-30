package to.bitkit.ui.components

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.models.Toast
import to.bitkit.ui.theme.AppThemeSurface
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class ToastOverlayTest {
    companion object {
        private const val TEXT = "4000 sats to Carol"
    }

    @get:Rule
    val composeRule = createComposeRule()

    private var toast by mutableStateOf<Toast?>(null)
    private var isUnlocked by mutableStateOf(true)
    private val shown = mutableListOf<Toast>()

    @Test
    fun `a message that waits for the unlock is gone at once behind the lock, also while it fades out`() {
        showOverlay()
        for (isLeaving in listOf(false, true)) {
            change { toast = message(waitsForUnlock = true) }
            composeRule.mainClock.advanceTimeBy(1_000)
            composeRule.onNodeWithText(TEXT).assertExists()

            if (isLeaving) {
                change { toast = null }
                composeRule.mainClock.advanceTimeByFrame()
                composeRule.onNodeWithText(TEXT).assertExists()
            }
            change { isUnlocked = false }
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.onNodeWithText(TEXT).assertDoesNotExist()

            change {
                toast = null
                isUnlocked = true
            }
            composeRule.mainClock.advanceTimeBy(1_000)
        }
    }

    @Test
    fun `other messages show behind the lock too`() {
        isUnlocked = false
        showOverlay()

        change { toast = message(waitsForUnlock = false) }
        composeRule.mainClock.advanceTimeBy(1_000)

        composeRule.onNodeWithText(TEXT).assertExists()
    }

    @Test
    fun `a message counts as shown once it slid in`() {
        showOverlay()
        val message = message(waitsForUnlock = true)

        // It leaves before that.
        change { toast = message }
        composeRule.mainClock.advanceTimeBy(100)
        composeRule.onNodeWithText(TEXT).assertExists()
        change { toast = null }
        composeRule.mainClock.advanceTimeBy(1_000)
        assertEquals(emptyList(), shown)

        change { toast = message }
        composeRule.mainClock.advanceTimeBy(1_000)
        assertEquals(listOf(message), shown)
    }

    @Test
    fun `a message swiped away as it slides in counts as shown`() {
        showOverlay()
        val message = message(waitsForUnlock = true)
        change { toast = message }
        composeRule.mainClock.advanceTimeBy(150)
        assertEquals(emptyList(), shown)

        composeRule.onNodeWithText(TEXT).performTouchInput {
            swipeUp(startY = centerY, endY = centerY - 300f, durationMillis = 50)
        }
        composeRule.mainClock.advanceTimeBy(1_000)

        composeRule.onNodeWithText(TEXT).assertDoesNotExist()
        assertEquals(listOf(message), shown)
    }

    private fun showOverlay() {
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            AppThemeSurface {
                ToastOverlay(
                    toast = toast,
                    onDismiss = {
                        toast = null
                        Snapshot.sendApplyNotifications()
                    },
                    canShow = { isUnlocked || !it.waitsForUnlock },
                    onShown = { shown += it },
                )
            }
        }
    }

    // With the clock held, nothing else tells the screen of a change.
    private fun change(state: () -> Unit) = composeRule.runOnUiThread {
        state()
        Snapshot.sendApplyNotifications()
    }

    private fun message(waitsForUnlock: Boolean) = Toast(
        type = Toast.ToastType.LIGHTNING,
        title = "Payment Executed",
        description = TEXT,
        autoHide = true,
        waitsForUnlock = waitsForUnlock,
    )
}
