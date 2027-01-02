package to.bitkit.ui.screens.subscriptions

import android.app.Application
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.synonym.paykit.AllowanceStatus
import com.synonym.paykit.AllowanceView
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import to.bitkit.R
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.env.Env
import to.bitkit.ext.fromHex
import to.bitkit.repositories.CurrencyRepo
import to.bitkit.repositories.CurrencyState
import to.bitkit.repositories.PaykitRequestTargetsRepo
import to.bitkit.repositories.PubkyRepo
import to.bitkit.services.paykit.PaykitActionsUnderWay
import to.bitkit.services.paykit.PaykitAllowance
import to.bitkit.services.paykit.PaykitAllowancePause
import to.bitkit.services.paykit.PaykitPausedAllowance
import to.bitkit.services.paykit.PaykitPausedAllowances
import to.bitkit.services.paykit.PaykitWalletAllowances
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.ui.LocalAppViewModel
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.viewmodels.AppViewModel
import kotlin.test.assertEquals
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.toJavaDuration

@Config(application = Application::class, sdk = [34])
@RunWith(RobolectricTestRunner::class)
class AllowancesScreenTest {
    private companion object {
        const val LEO_KEY = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
    }

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val app: AppViewModel = mock()
    private val walletAllowances: PaykitWalletAllowances = mock()
    private val paykitWalletService = mock<PaykitWalletService> { on { signInId } doReturn MutableStateFlow(0L) }
    private val pubkyRepo: PubkyRepo = mock()
    private val targetsRepo: PaykitRequestTargetsRepo = mock()
    private val currencyRepo: CurrencyRepo = mock()
    private val settingsStore: SettingsStore = mock()

    private val entries = MutableStateFlow<List<PaykitAllowance>?>(listOf(entry("01")))
    private val pause = MutableStateFlow<PaykitPausedAllowances?>(pauseOf(PaykitAllowancePause.LEDGER_BEHIND))
    private val hasLedgerAlarm = MutableStateFlow(false)
    private var isHostShown by mutableStateOf(true)
    private var allowanceClicks = 0
    private var pausedCard by mutableStateOf<(@Composable () -> Unit)?>(null)
    private var unreached by mutableStateOf<(@Composable () -> Unit)?>(null)
    private lateinit var viewModel: AllowancesViewModel

    @Before
    fun setUp() {
        whenever(app.pinAttemptsRemaining).thenReturn(MutableStateFlow(Env.PIN_ATTEMPTS))
        whenever { app.validatePin(any()) }.thenReturn(true)
        whenever(walletAllowances.entries).thenReturn(entries)
        whenever(walletAllowances.automaticPaymentPause).thenReturn(pause)
        whenever(walletAllowances.hasLedgerAlarm).thenReturn(hasLedgerAlarm)
        whenever { walletAllowances.refresh() }.thenReturn(Result.success(Unit))
        whenever { walletAllowances.resumeAutomaticPayments(any()) }.thenReturn(Result.success(Unit))
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(pubkyRepo.namedContacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(targetsRepo.targets).thenReturn(emptyFlow())
        whenever(currencyRepo.currencyState).thenReturn(MutableStateFlow(CurrencyState()))
        whenever(settingsStore.data).thenReturn(
            MutableStateFlow(SettingsData(isPinEnabled = true, isPinForPaymentsEnabled = true))
        )
        val context: Context = mock()
        whenever(context.getString(any())).thenReturn("")
        viewModel = AllowancesViewModel(
            context = context,
            walletAllowances = walletAllowances,
            paykitWalletService = paykitWalletService,
            pubkyRepo = pubkyRepo,
            targetsRepo = targetsRepo,
            currencyRepo = currencyRepo,
            settingsStore = settingsStore,
            actions = PaykitActionsUnderWay(),
            clock = object : Clock {
                override fun now() = Instant.parse("2027-01-15T08:00:00Z")
            },
        )
        composeRule.setContent {
            AppThemeSurface {
                CompositionLocalProvider(LocalAppViewModel provides app) {
                    if (isHostShown) {
                        AllowanceAuthorizationHost(viewModel = viewModel) {
                            AllowancesScreen(
                                topPadding = 0.dp,
                                onClickAdd = {},
                                onClickAllowance = { allowanceClicks++ },
                                walletPausedCard = pausedCard,
                                walletUnreached = unreached,
                                viewModel = viewModel,
                            )
                        }
                    }
                }
            }
        }
    }

    @Test
    fun `resume on the tab asks for the pin and resumes once it passes`() {
        click("AllowancesResume")

        composeRule.onNodeWithTag("N1").assertExists()
        verifyBlocking(walletAllowances, never()) { resumeAutomaticPayments(any()) }

        repeat(Env.PIN_LENGTH) { click("N1") }

        composeRule.onNodeWithTag("N1").assertDoesNotExist()
        verifyBlocking(walletAllowances) { resumeAutomaticPayments(any()) }
    }

    @Test
    fun `resume waits until a paused allowance is listed`() {
        pauseFor(paused("03"))

        composeRule.onNodeWithTag("AllowancesPaused").assertDoesNotExist()
        entries.value = listOf(entry("03"))
        composeRule.onNodeWithTag("AllowancesResume").assertExists()
    }

    @Test
    fun `resume is only for allowances on the screen, not for a paused one that its list lacks`() {
        val listed = paused("01")
        pauseFor(listed, paused("03"))

        click("AllowancesResume")
        repeat(Env.PIN_LENGTH) { click("N1") }

        // Waits for the check too.
        composeRule.onNodeWithTag("N1").assertDoesNotExist()
        verifyBlocking(walletAllowances) { resumeAutomaticPayments(listOf(listed)) }
    }

    @Test
    fun `resume is only for the allowances the card shows, not for one paused before the screen shows it`() {
        val (shown, later) = listOf(paused("01"), paused("02"))
        entries.value = listOf(entry("01"), entry("02"))
        pauseFor(shown)
        val resume = composeRule.onNodeWithTag("AllowancesResume").fetchSemanticsNode().config[SemanticsActions.OnClick]

        ShadowSystemClock.advanceBy(1.seconds.toJavaDuration())
        composeRule.runOnUiThread {
            pauseFor(shown, later)
            resume.action?.invoke()
        }
        repeat(Env.PIN_LENGTH) { click("N1") }

        // Waits for the check too.
        composeRule.onNodeWithTag("N1").assertDoesNotExist()
        verifyBlocking(walletAllowances) { resumeAutomaticPayments(listOf(shown)) }
        verifyBlocking(walletAllowances, never()) { resumeAutomaticPayments(listOf(shown, later)) }
        composeRule.onNodeWithTag("AllowancesResume").assertExists()
    }

    @Test
    fun `an allowance paused while the pin is entered waits for a yes of its own`() {
        val (shown, later) = listOf(paused("01"), paused("02"))
        entries.value = listOf(entry("01"), entry("02"))
        pauseFor(shown)
        click("AllowancesResume")
        composeRule.onNodeWithTag("N1").assertExists()

        pauseFor(shown, later)
        repeat(Env.PIN_LENGTH) { click("N1") }

        // Waits for the check too.
        composeRule.onNodeWithTag("N1").assertDoesNotExist()
        verifyBlocking(walletAllowances) { resumeAutomaticPayments(listOf(shown)) }
        verifyBlocking(walletAllowances, never()) { resumeAutomaticPayments(listOf(shown, later)) }
        composeRule.onNodeWithTag("AllowancesResume").assertExists()
    }

    @Test
    fun `back on the pin leaves payments paused and resume asks again`() {
        click("AllowancesResume")
        composeRule.onNodeWithTag("N1").assertExists()

        composeRule.runOnIdle { composeRule.activity.onBackPressedDispatcher.onBackPressed() }

        composeRule.onNodeWithTag("N1").assertDoesNotExist()
        verifyBlocking(walletAllowances, never()) { resumeAutomaticPayments(any()) }
        click("AllowancesResume")
        composeRule.onNodeWithTag("N1").assertExists()
    }

    @Test
    fun `leaving the screen drops a pending pin check`() {
        click("AllowancesResume")
        composeRule.onNodeWithTag("N1").assertExists()

        composeRule.runOnIdle { isHostShown = false }
        composeRule.runOnIdle { isHostShown = true }

        composeRule.onNodeWithTag("N1").assertDoesNotExist()
        verifyBlocking(walletAllowances, never()) { resumeAutomaticPayments(any()) }
        click("AllowancesResume")
        composeRule.onNodeWithTag("N1").assertExists()
    }

    @Test
    fun `the pause explains a wallet restore and a ledger behind with their own descriptions`() {
        val restored = composeRule.activity.getString(R.string.subscriptions__allowances_paused_restore_description)
        val ledgerBehind = composeRule.activity.getString(R.string.subscriptions__allowances_paused_description)
        composeRule.onNodeWithText(ledgerBehind).assertExists()
        composeRule.onNodeWithText(restored).assertDoesNotExist()

        pause.value = pauseOf(PaykitAllowancePause.RESTORED)

        composeRule.onNodeWithText(restored).assertExists()
        composeRule.onNodeWithText(ledgerBehind).assertDoesNotExist()
        composeRule.onNodeWithTag("AllowancesResume").assertExists()

        pause.value = pauseOf(PaykitAllowancePause.UNAVAILABLE)

        composeRule.onNodeWithTag("AllowancesPaused").assertExists()
        composeRule.onNodeWithTag("AllowancesResume").assertDoesNotExist()

        pause.value = null

        composeRule.onNodeWithTag("AllowancesPaused").assertDoesNotExist()
    }

    @Test
    fun `the pause asks to check the list only when resuming could bring back an ended allowance`() {
        val restored = composeRule.activity.getString(R.string.subscriptions__allowances_paused_restore_description)
        val ended = composeRule.activity.getString(R.string.subscriptions__allowances_paused_ended_description)
        PaykitAllowancePause.entries.forEach {
            pause.value = pauseOf(it)

            val isAsked = it == PaykitAllowancePause.RESTORED_MAYBE_ENDED
            composeRule.onAllNodesWithText(ended).assertCountEquals(if (isAsked) 1 else 0)
            if (isAsked) {
                composeRule.onNodeWithText(restored).assertExists()
                composeRule.onNodeWithTag("AllowancesResume").assertExists()
            }
        }
    }

    @Test
    fun `while another phone goes on with the wallet its card stands alone and only its tap goes on here`() {
        var taps = 0
        pausedCard = { WalletPausedCard(isWorking = false, onClickUseThisPhone = { taps++ }) }

        composeRule.onNodeWithTag("WalletPaused").assertExists()
        composeRule.onNodeWithTag("AllowancesPaused").assertDoesNotExist()
        composeRule.onNodeWithTag("AllowancesResume").assertDoesNotExist()
        assertEquals(0, taps)

        click("WalletPausedUseThisPhone")

        assertEquals(1, taps)

        // Also while the wallet closes and opens again, and when it paused before it gave its first list.
        entries.value = null
        composeRule.onNodeWithTag("WalletPaused").assertExists()
        composeRule.onNodeWithTag("AllowancesEmpty").assertDoesNotExist()
        composeRule.onNodeWithTag("AllowancesLoading").assertExists()
    }

    @Test
    fun `a new first allowance stays in view at the top of a long list`() {
        pause.value = null
        val listed = (10..29).map { entry(it.toString()) }
        entries.value = listed
        val top = composeRule.onNodeWithTag("AllowanceRow-10").fetchSemanticsNode().boundsInRoot.top

        entries.value = listOf(entry("09")) + listed

        assertEquals(top, composeRule.onNodeWithTag("AllowanceRow-09").fetchSemanticsNode().boundsInRoot.top)
    }

    @Test
    fun `allowances say when the wallet couldn't open only until they were read`() {
        var asked = 0
        entries.value = null
        composeRule.onNodeWithTag("AllowancesLoading").assertExists()

        unreached = { WalletUnreached(isWorking = false, onClickTryAgain = { asked++ }) }
        composeRule.onNodeWithTag("AllowancesLoading").assertDoesNotExist()
        composeRule.onNodeWithTag("AllowancesEmpty").assertDoesNotExist()
        composeRule.onNodeWithTag("AllowanceAdd").assertExists()
        click("WalletUnreachedTryAgain")
        composeRule.runOnIdle { assertEquals(1, asked) }

        entries.value = listOf(entry("01"))
        composeRule.onNodeWithTag("AllowanceRow-01").assertExists()
        composeRule.onNodeWithTag("WalletUnreached").assertDoesNotExist()

        entries.value = emptyList()
        composeRule.onNodeWithTag("AllowancesEmpty").assertExists()
        composeRule.onNodeWithTag("WalletUnreached").assertDoesNotExist()
    }

    @Test
    fun `a ledger alarm shows as paused with nothing to resume`() {
        pause.value = null
        composeRule.onNodeWithTag("AllowancesPaused").assertDoesNotExist()

        hasLedgerAlarm.value = true

        composeRule.onNodeWithTag("AllowancesPaused").assertExists()
        composeRule.onNodeWithTag("AllowancesResume").assertDoesNotExist()
    }

    @Test
    fun `a ledger alarm shows also with no allowance listed`() {
        pause.value = null
        entries.value = emptyList()
        composeRule.onNodeWithTag("AllowancesEmpty").assertExists()
        composeRule.onNodeWithTag("AllowancesPaused").assertDoesNotExist()

        hasLedgerAlarm.value = true

        composeRule.onNodeWithTag("AllowancesEmpty").assertExists()
        composeRule.onNodeWithTag("AllowancesPaused").assertExists()
        composeRule.onNodeWithTag("AllowancesResume").assertDoesNotExist()
    }

    // Tall enough that the row lies under the empty part of the PIN check, not under its keypad.
    @Config(qualifiers = "w360dp-h800dp")
    @Test
    fun `a tap on a row under the pin check does not open the allowance`() {
        val rowCenter = composeRule.onNode(
            SemanticsMatcher("row") {
                it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("AllowanceRow-") == true
            }
        ).fetchSemanticsNode().boundsInRoot.center
        click("AllowancesResume")
        composeRule.onNodeWithTag("N1").assertExists()

        ShadowSystemClock.advanceBy(1.seconds.toJavaDuration())
        composeRule.onRoot().performTouchInput { click(rowCenter) }

        composeRule.runOnIdle {
            assertEquals(0, allowanceClicks, "a tap on the PIN overlay reached the allowance row beneath it")
        }
        composeRule.onNodeWithTag("N1").assertExists()
    }

    @Test
    fun `the controls under the pin check are hidden from accessibility until it closes`() {
        click("AllowancesResume")
        composeRule.onNodeWithTag("N1").assertExists()

        composeRule.onNodeWithTag("AllowancesResume").assertDoesNotExist()

        composeRule.runOnIdle { composeRule.activity.onBackPressedDispatcher.onBackPressed() }

        composeRule.onNodeWithTag("N1").assertDoesNotExist()
        composeRule.onNodeWithTag("AllowancesResume").assertExists()
    }

    private fun paused(id: String) =
        PaykitPausedAllowance(mock(), mock<AllowanceView> { on { record } doReturn id.fromHex() }, resume = null)

    private fun pauseFor(vararg allowances: PaykitPausedAllowance) {
        pause.value = pauseOf(PaykitAllowancePause.RESTORED, *allowances)
    }

    private fun pauseOf(reason: PaykitAllowancePause, vararg allowances: PaykitPausedAllowance) =
        PaykitPausedAllowances(reason, allowances.toList().toImmutableList())

    // Buttons drop clicks closer together than their debounce, which a fresh test clock always is.
    private fun click(tag: String) {
        ShadowSystemClock.advanceBy(1.seconds.toJavaDuration())
        composeRule.onNodeWithTag(tag).performClick()
    }

    private fun entry(id: String) = PaykitAllowance(
        id = id,
        counterparty = LEO_KEY,
        role = PaykitAllowance.Role.ALLOWER,
        lifecycle = AllowanceStatus.ACCEPTED,
        isProposedByMe = true,
        perPaymentMaxSats = 5_000uL,
        monthlyLimitSats = 50_000uL,
    )
}
