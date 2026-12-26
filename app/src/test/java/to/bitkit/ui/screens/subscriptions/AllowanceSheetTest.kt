package to.bitkit.ui.screens.subscriptions

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.synonym.paykit.AllowanceStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.stub
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import to.bitkit.R
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.models.PaykitPaymentRequestTarget
import to.bitkit.models.PaykitPaymentRequestTargetsStatus
import to.bitkit.models.PubkyProfile
import to.bitkit.repositories.CurrencyRepo
import to.bitkit.repositories.CurrencyState
import to.bitkit.repositories.PaykitPaymentRequestTargets
import to.bitkit.repositories.PaykitRequestTargetsRepo
import to.bitkit.repositories.PubkyRepo
import to.bitkit.services.paykit.PaykitActionsUnderWay
import to.bitkit.services.paykit.PaykitActionsUnderWay.Action
import to.bitkit.services.paykit.PaykitActionsUnderWay.Subject
import to.bitkit.services.paykit.PaykitAllowance
import to.bitkit.services.paykit.PaykitWalletAllowances
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.ui.components.AllowanceRoute
import to.bitkit.ui.theme.AppThemeSurface
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.toJavaDuration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class AllowanceSheetTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val offer = PaykitAllowance(
        id = "offer",
        counterparty = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg",
        role = PaykitAllowance.Role.ALLOWER,
        lifecycle = AllowanceStatus.PROPOSED,
        isProposedByMe = false,
        perPaymentMaxSats = 5_000uL,
        monthlyLimitSats = 50_000uL,
    )
    private val entries = MutableStateFlow<List<PaykitAllowance>?>(listOf(offer))
    private val walletAllowances = mock<PaykitWalletAllowances> {
        on { entries } doReturn entries
        on { automaticPaymentPause } doReturn MutableStateFlow(null)
        on { hasLedgerAlarm } doReturn MutableStateFlow(false)
        onBlocking { refresh() } doReturn Result.success(Unit)
    }
    private val paykitWalletService = mock<PaykitWalletService> { on { signInId } doReturn MutableStateFlow(0L) }
    private val pubkyRepo = mock<PubkyRepo> {
        on { contacts } doReturn MutableStateFlow(emptyList())
        on { namedContacts } doReturn MutableStateFlow(emptyList())
    }
    private val targetsRepo = mock<PaykitRequestTargetsRepo> { on { targets } doReturn emptyFlow() }
    private val currencyRepo = mock<CurrencyRepo> { on { currencyState } doReturn MutableStateFlow(CurrencyState()) }
    private val settingsStore = mock<SettingsStore> { on { data } doReturn MutableStateFlow(SettingsData()) }

    private val actions = PaykitActionsUnderWay()

    private var closed = 0

    @Test
    fun `an offer withdrawn while it is reviewed can only be closed`() {
        show(AllowanceRoute.Review(offer.id))
        composeRule.onNodeWithTag("AllowanceAccept").assertExists()

        entries.value = listOf(offer.copy(lifecycle = AllowanceStatus.ENDED))

        composeRule.onNodeWithTag("AllowanceAccept").assertDoesNotExist()
        composeRule.onNodeWithTag("AllowanceDecline").assertDoesNotExist()
        composeRule.onNodeWithText(string(R.string.subscriptions__allowance_error_unavailable)).assertExists()

        click(string(R.string.common__close))

        assertEquals(1, closed)
    }

    @Test
    fun `the user's own answer closes the review and never shows the offer as gone`() {
        val answered = CompletableDeferred<Unit>()
        walletAllowances.stub {
            onBlocking { accept(any()) } doSuspendableAnswer {
                entries.value = listOf(offer.copy(lifecycle = AllowanceStatus.ACCEPTED))
                answered.await()
                Result.success(Unit)
            }
        }
        show(AllowanceRoute.Review(offer.id))

        ShadowSystemClock.advanceBy(1.seconds.toJavaDuration())
        composeRule.onNodeWithTag("AllowanceAccept").performClick()

        composeRule.onNodeWithTag("AllowanceAccept").assertExists()
        composeRule.onNodeWithText(string(R.string.subscriptions__allowance_error_unavailable)).assertDoesNotExist()
        assertEquals(0, closed)

        answered.complete(Unit)
        composeRule.waitForIdle()

        assertEquals(1, closed)
    }

    @Test
    fun `a sheet opened again makes no second answer, and closes once the first went through`() {
        val answer = CompletableDeferred<Unit>()
        CoroutineScope(Dispatchers.Unconfined).launch {
            actions.run(Action.ACCEPT, Subject.Allowance(offer.id)) { answer.await() }
        }
        show(AllowanceRoute.Review(offer.id))

        clickTag("AllowanceAccept")
        clickTag("AllowanceDecline")
        runBlocking { actions.run(Action.END, Subject.Allowance("another")) {} }
        composeRule.waitForIdle()

        verifyBlocking(walletAllowances, never()) { accept(any()) }
        verifyBlocking(walletAllowances, never()) { reject(any()) }
        assertEquals(0, closed)

        answer.complete(Unit)
        composeRule.waitForIdle()
        assertEquals(1, closed)
    }

    @Test
    fun `an answer that ends late leaves the sheet of the allowance as it is now open`() {
        entries.value = listOf(offer.copy(lifecycle = AllowanceStatus.ACCEPTED))
        show(AllowanceRoute.Details(offer.id))

        for ((action, expected) in listOf(Action.ACCEPT to 0, Action.DECLINE to 0, Action.END to 1)) {
            runBlocking { actions.run(action, Subject.Allowance(offer.id)) {} }
            composeRule.waitForIdle()
            assertEquals(expected, closed, "$action")
        }
    }

    @Test
    fun `a new allowance can be left while it is saved, and isn't saved a second time for the same contact`() {
        val leo = PubkyProfile.forDisplay(offer.counterparty, name = "Leo", imageUrl = null)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(listOf(leo)))
        whenever(targetsRepo.targets).thenReturn(
            flowOf(
                PaykitPaymentRequestTargets(
                    targets = listOf(PaykitPaymentRequestTarget(leo.publicKey)),
                    status = PaykitPaymentRequestTargetsStatus.Loaded,
                )
            )
        )
        whenever(currencyRepo.convertFiatToSats(any<BigDecimal>(), anyOrNull())).thenAnswer { 1_000uL }
        val answer = CompletableDeferred<Unit>()
        walletAllowances.stub {
            onBlocking { propose(any(), any(), any(), any()) } doSuspendableAnswer {
                answer.await()
                Result.success("new")
            }
        }
        show(AllowanceRoute.Set(emptyList()))

        // Left with Back once it is saved, and chosen again.
        repeat(2) {
            clickTag("AllowanceContact-Leo")
            clickTag("AllowanceSave")
            composeRule.runOnUiThread { composeRule.activity.onBackPressedDispatcher.onBackPressed() }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("SetAllowance").assertDoesNotExist()
        }

        verifyBlocking(walletAllowances) { propose(any(), any(), any(), any()) }
        clickTag("AllowanceContact-Leo")
        assertEquals(0, closed)

        answer.complete(Unit)
        composeRule.waitForIdle()
        assertEquals(1, closed)
    }

    @Test
    fun `a new allowance is saved beside those on the screen as add was tapped, not one that came since`() {
        val leo = PubkyProfile.forDisplay(offer.counterparty, name = "Leo", imageUrl = null)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(listOf(leo)))
        whenever(targetsRepo.targets).thenReturn(
            flowOf(
                PaykitPaymentRequestTargets(
                    targets = listOf(PaykitPaymentRequestTarget(leo.publicKey)),
                    status = PaykitPaymentRequestTargetsStatus.Loaded,
                )
            )
        )
        whenever(currencyRepo.convertFiatToSats(any<BigDecimal>(), anyOrNull())).thenAnswer { 1_000uL }
        walletAllowances.stub {
            onBlocking { propose(any(), any(), any(), any()) } doReturn Result.success("new")
        }
        show(route = null)
        val add = composeRule.onNodeWithTag("AllowanceAdd").fetchSemanticsNode().config[SemanticsActions.OnClick]

        ShadowSystemClock.advanceBy(1.seconds.toJavaDuration())
        composeRule.runOnUiThread {
            entries.value = listOf(offer, offer.copy(id = "since", isProposedByMe = true))
            add.action?.invoke()
        }
        clickTag("AllowanceContact-Leo")
        clickTag("AllowanceSave")

        verifyBlocking(walletAllowances) { propose(any(), any(), any(), eq(listOf(offer.id))) }
        assertEquals(1, closed)
    }

    @Test
    fun `a new allowance reads the contacts that weren't loaded yet`() {
        show(AllowanceRoute.Set(emptyList()))

        verifyBlocking(targetsRepo) { loadContactsIfNeeded() }
    }

    private fun string(id: Int) = composeRule.activity.getString(id)

    // Buttons drop clicks closer together than their debounce, which a fresh test clock always is.
    private fun click(text: String) {
        ShadowSystemClock.advanceBy(1.seconds.toJavaDuration())
        composeRule.onNodeWithText(text).performClick()
        composeRule.waitForIdle()
    }

    private fun clickTag(tag: String) {
        ShadowSystemClock.advanceBy(1.seconds.toJavaDuration())
        composeRule.onNodeWithTag(tag).performClick()
        composeRule.waitForIdle()
    }

    /** Shows the sheet for [route], or the screen that opens one. */
    private fun show(route: AllowanceRoute?) {
        var shown by mutableStateOf(route)
        val viewModel = AllowancesViewModel(
            context = mock<Context> { on { getString(any()) } doReturn "" },
            walletAllowances = walletAllowances,
            paykitWalletService = paykitWalletService,
            pubkyRepo = pubkyRepo,
            targetsRepo = targetsRepo,
            currencyRepo = currencyRepo,
            settingsStore = settingsStore,
            actions = actions,
            clock = object : Clock {
                override fun now() = Instant.parse("2027-01-15T08:00:00Z")
            },
        )
        composeRule.setContent {
            AppThemeSurface {
                val current = shown
                if (current == null) {
                    AllowancesScreen(
                        topPadding = 0.dp,
                        onClickAdd = { shown = AllowanceRoute.Set(it) },
                        onClickAllowance = {},
                        viewModel = viewModel,
                    )
                } else {
                    AllowanceSheet(
                        route = current,
                        onClose = { closed++ },
                        viewModel = viewModel,
                        requestNotifications = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()
    }
}
