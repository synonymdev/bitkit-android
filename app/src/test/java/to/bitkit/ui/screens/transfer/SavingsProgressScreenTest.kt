package to.bitkit.ui.screens.transfer

import android.app.Activity
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.width
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.models.SavingsProgressState
import to.bitkit.ui.LocalDrawerState
import to.bitkit.ui.isCurrentEntry
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.utils.Transitions.defaultEnterTrans
import to.bitkit.ui.utils.Transitions.defaultExitTrans
import to.bitkit.ui.utils.Transitions.defaultPopEnterTrans
import to.bitkit.ui.utils.Transitions.defaultPopExitTrans
import to.bitkit.viewmodels.TransferViewModel
import kotlin.test.assertEquals
import kotlin.test.assertNull

@Config(sdk = [34])
@RunWith(RobolectricTestRunner::class)
class SavingsProgressScreenTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `a spark failure shows the failed state with an ok button`() {
        setContent(SavingsProgressState.SPARK_FAILED)

        composeRule.onNodeWithTag("SavingsSparkFailed").assertExists()
        composeRule.onNodeWithText("failed", substring = true, ignoreCase = true).assertExists()
        composeRule.onNodeWithText("powered by Spark couldn't move to savings", substring = true).assertExists()
        composeRule.onNodeWithTag("SavingsSparkFailed-button").assertExists()
    }

    @Test
    fun `a spark failure while channels move says the channel funds still move`() {
        setContent(SavingsProgressState.SPARK_FAILED_PARTIAL)

        composeRule.onNodeWithText("Your channel funds are moving to savings", substring = true).assertExists()
        composeRule.onNodeWithTag("SavingsSparkFailed-button").assertExists()
    }

    @Config(sdk = [34], qualifiers = "w448dp-h997dp")
    @Test
    fun `the rings take the share of the screen width ios gives them`() {
        setContent(SavingsProgressState.PROGRESS)

        val rings = composeRule.onNodeWithTag("TransferAnimation").getUnclippedBoundsInRoot()

        assertEquals(448f * 311f / 402f, rings.width.value, 0.5f)
    }

    @Test
    fun `back and the menu lead out while the transfer runs`() {
        var backs = 0
        lateinit var dispatcher: OnBackPressedDispatcher
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            dispatcher = requireNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
            BackHandler { backs++ }
            CompositionLocalProvider(LocalDrawerState provides rememberDrawerState(DrawerValue.Closed)) {
                AppThemeSurface { SavingsProgressContent(progressState = SavingsProgressState.PROGRESS) }
            }
        }
        composeRule.mainClock.advanceTimeByFrame()

        composeRule.runOnUiThread { dispatcher.onBackPressed() }

        assertEquals(1, backs)
        composeRule.onNodeWithTag("HeaderMenu").assertExists()
    }

    @Test
    fun `a result is shown once and handed back`() {
        val progress = MutableStateFlow<SavingsProgressState?>(SavingsProgressState.INTERRUPTED)
        var exits = 0
        val transfer = mock<TransferViewModel> {
            on { savingsProgress } doReturn progress
            on { onSavingsResultShown() } doAnswer { progress.value = null }
        }
        composeRule.setContent {
            AppThemeSurface {
                SavingsProgressScreen(transfer, mock(), isCurrent = true, onContinueClick = { exits++ })
            }
        }
        composeRule.waitForIdle()

        verify(transfer, times(1)).onSavingsResultShown()
        composeRule.onNodeWithTag("TransferSuccess").assertExists()
        assertNull(progress.value)
        assertEquals(0, exits, "the result closed by itself")
    }

    @Test
    fun `progress with no transfer to show leaves`() {
        var exits = 0
        val transfer = mock<TransferViewModel> {
            on { savingsProgress } doReturn MutableStateFlow(null)
        }
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            AppThemeSurface {
                SavingsProgressScreen(transfer, mock(), isCurrent = true, onContinueClick = { exits++ })
            }
        }
        composeRule.mainClock.advanceTimeByFrame()

        assertEquals(1, exits)
    }

    @Test
    fun `a result that comes as back leaves progress is kept for the next visit`() =
        assertResultKeptAfter { it.popBackStack() }

    @Test
    fun `a result that comes as another screen covers progress is kept for the next visit`() =
        assertResultKeptAfter { it.navigate(OTHER) }

    private fun assertResultKeptAfter(leave: (NavHostController) -> Unit) {
        setNavContent()
        composeRule.runOnUiThread { navController.navigate(PROGRESS) }
        composeRule.mainClock.advanceTimeBy(1_000)
        assertEquals(listOf(true), opens, "progress reports once that it is open")

        composeRule.runOnUiThread { leave(navController) }
        composeRule.mainClock.advanceTimeBy(100)
        composeRule.onNodeWithTag("TransferSettingUp").assertExists()
        assertEquals(false, opens.last(), "the leaving screen counts as open")
        composeRule.runOnUiThread { progress.value = SavingsProgressState.INTERRUPTED }
        composeRule.mainClock.advanceTimeBy(1_000)
        composeRule.onNodeWithTag("TransferSettingUp").assertDoesNotExist()
        assertEquals(SavingsProgressState.INTERRUPTED, progress.value, "the leaving screen took the result")

        composeRule.runOnUiThread { navController.navigate(PROGRESS) }
        composeRule.mainClock.advanceTimeBy(1_000)
        composeRule.onNodeWithTag("TransferSuccess").assertExists()
        assertNull(progress.value)
    }

    @Test
    fun `a result that comes under the menu is shown once the menu closes`() {
        setNavContent()
        composeRule.runOnUiThread { navController.navigate(PROGRESS) }
        composeRule.mainClock.advanceTimeBy(1_000)

        composeRule.runOnUiThread { scope.launch { drawer.open() } }
        composeRule.mainClock.advanceTimeBy(1_000)
        assertEquals(false, opens.last(), "the covered screen counts as open")
        composeRule.runOnUiThread { progress.value = SavingsProgressState.INTERRUPTED }
        composeRule.mainClock.advanceTimeBy(1_000)
        assertEquals(SavingsProgressState.INTERRUPTED, progress.value, "the covered screen took the result")

        composeRule.runOnUiThread { scope.launch { drawer.close() } }
        composeRule.mainClock.advanceTimeBy(1_000)
        assertEquals(true, opens.last())
        composeRule.onNodeWithTag("TransferSuccess").assertExists()
        assertNull(progress.value)
    }

    @Test
    fun `an activity recreated for a new configuration does not count as leaving progress`() =
        assertOpensAfterDispose(isChangingConfigurations = true, expected = listOf(true))

    @Test
    fun `a screen disposed without a new configuration counts as left`() =
        assertOpensAfterDispose(isChangingConfigurations = false, expected = listOf(true, false))

    private fun assertOpensAfterDispose(isChangingConfigurations: Boolean, expected: List<Boolean>) {
        val activity = mock<Activity> { on { this.isChangingConfigurations } doReturn isChangingConfigurations }
        val isComposed = mutableStateOf(true)
        progress.value = SavingsProgressState.PROGRESS
        composeRule.mainClock.autoAdvance = false
        val transfer = transferViewModel()
        composeRule.setContent {
            CompositionLocalProvider(LocalActivity provides activity) {
                AppThemeSurface { if (isComposed.value) SavingsProgressScreen(transfer, mock(), isCurrent = true) }
            }
        }
        composeRule.mainClock.advanceTimeBy(100)

        composeRule.runOnUiThread { isComposed.value = false }
        composeRule.mainClock.advanceTimeBy(100)

        assertEquals(expected, opens)
    }

    private val progress = MutableStateFlow<SavingsProgressState?>(null)
    private val opens = mutableListOf<Boolean>()
    private lateinit var navController: NavHostController
    private lateinit var drawer: DrawerState
    private lateinit var scope: CoroutineScope

    /** The screen in a navigation with the app's transitions, on a clock the test moves. */
    private fun setNavContent() {
        progress.value = SavingsProgressState.PROGRESS
        composeRule.mainClock.autoAdvance = false
        val transfer = transferViewModel()
        composeRule.setContent {
            scope = rememberCoroutineScope()
            drawer = rememberDrawerState(DrawerValue.Closed)
            navController = rememberNavController()
            CompositionLocalProvider(LocalDrawerState provides drawer) {
                AppThemeSurface {
                    NavHost(
                        navController = navController,
                        startDestination = START,
                        enterTransition = { defaultEnterTrans(this)!! },
                        exitTransition = { defaultExitTrans(this)!! },
                        popEnterTransition = { defaultPopEnterTrans(this)!! },
                        popExitTransition = { defaultPopExitTrans(this)!! },
                    ) {
                        composable(START) {}
                        composable(OTHER) {}
                        composable(PROGRESS) {
                            SavingsProgressScreen(transfer, mock(), isCurrent = navController.isCurrentEntry(it))
                        }
                    }
                }
            }
        }
        composeRule.mainClock.advanceTimeBy(1_000)
    }

    private fun transferViewModel() = mock<TransferViewModel> {
        on { savingsProgress } doReturn progress
        on { onSavingsResultShown() } doAnswer { progress.value = null }
        on { onSavingsProgressOpen(any()) } doAnswer {
            opens.add(it.getArgument(0))
            Unit
        }
    }

    private fun setContent(state: SavingsProgressState) {
        composeRule.setContent { AppThemeSurface { SavingsProgressContent(progressState = state) } }
    }

    private companion object {
        const val START = "start"
        const val OTHER = "other"
        const val PROGRESS = "progress"
    }
}
