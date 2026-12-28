package to.bitkit.ui.screens.subscriptions

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.synonym.paykit.AllowanceStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.stub
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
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
import to.bitkit.models.Toast
import to.bitkit.repositories.CurrencyRepo
import to.bitkit.repositories.CurrencyState
import to.bitkit.repositories.PaykitPaymentRequestTargets
import to.bitkit.repositories.PaykitRequestTargetsRepo
import to.bitkit.repositories.PubkyRepo
import to.bitkit.services.paykit.PaykitActionsUnderWay
import to.bitkit.services.paykit.PaykitActionsUnderWay.Action
import to.bitkit.services.paykit.PaykitActionsUnderWay.Subject
import to.bitkit.services.paykit.PaykitAllowance
import to.bitkit.services.paykit.PaykitAllowanceError
import to.bitkit.services.paykit.PaykitRequestSender.Companion.ANSWER_WAIT
import to.bitkit.services.paykit.PaykitWalletAllowances
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.ui.LocalAppViewModel
import to.bitkit.ui.components.AllowanceRoute
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.viewmodels.AppViewModel
import java.io.IOException
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.time.Clock
import kotlin.time.Duration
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

    private var shown by mutableStateOf<AllowanceRoute?>(null)
    private var presentation by mutableIntStateOf(0)
    private var isClosing by mutableStateOf(false)
    private val isUnlocked = MutableStateFlow(true)
    private val app = mock<AppViewModel> { on { isAuthenticated } doReturn isUnlocked }
    private val lifecycleOwner = object : LifecycleOwner {
        override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
    }
    private val lifecycle get() = lifecycleOwner.lifecycle
    private var closed = 0
    private val toasts = mutableListOf<Toast>()
    private val collecting = CoroutineScope(Dispatchers.Unconfined)

    @Before
    fun setUp() {
        collecting.launch { ToastEventBus.events.collect { toasts += it } }
    }

    @After
    fun tearDown() = collecting.cancel()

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
    fun `a sheet closes when Paykit takes long to answer, also one opened again, and nothing is done twice`() {
        val accepted = offer.copy(id = "accepted", lifecycle = AllowanceStatus.ACCEPTED)
        entries.value = listOf(offer, accepted)
        val cases = listOf(
            AllowanceRoute.Review(offer.id) to Action.ACCEPT,
            AllowanceRoute.Review(offer.id) to Action.DECLINE,
            AllowanceRoute.Details(accepted.id) to Action.END,
        )
        show(cases.first().first)
        for ((route, action) in cases) {
            val id = if (action == Action.END) accepted.id else offer.id
            open(route)
            pass(UNANSWERED_CLOSE)
            assertEquals(0, closed, "$action: nothing is under way yet")

            val answer = CompletableDeferred<Unit>()
            CoroutineScope(Dispatchers.Unconfined).launch {
                actions.run(action, Subject.Allowance(id)) { answer.await() }
            }
            composeRule.waitForIdle()
            pass(UNANSWERED_CLOSE - 1.seconds)
            assertEquals(0, closed, "$action")
            assertEquals(emptyList(), toasts, "$action")
            pass(1.seconds)
            assertEquals(1, closed, "$action")
            assertUnconfirmed()
            assertEquals(action, actions.actions.value[Subject.Allowance(id)])

            open(route)
            pass(UNANSWERED_CLOSE - 1.seconds)
            assertEquals(0, closed, "$action: it shows what is under way")
            pass(1.seconds)
            assertEquals(1, closed, "$action")

            answer.complete(Unit)
            composeRule.waitForIdle()
            assertEquals(1, closed, "$action: it closed already")
            assertUnconfirmed()
            toasts.clear()
        }
        verifyBlocking(walletAllowances, never()) { accept(any()) }
        verifyBlocking(walletAllowances, never()) { reject(any()) }
        verifyBlocking(walletAllowances, never()) { end(any()) }
    }

    @Test
    fun `a sheet stays when the answer comes in time, and each try has the time for itself`() {
        show(AllowanceRoute.Review(offer.id))

        repeat(2) {
            val answer = CompletableDeferred<Unit>()
            CoroutineScope(Dispatchers.Unconfined).launch {
                actions.run(Action.ACCEPT, Subject.Allowance(offer.id)) { answer.await() }
            }
            composeRule.waitForIdle()
            pass(UNANSWERED_CLOSE - 1.seconds)
            answer.completeExceptionally(IOException())
            composeRule.waitForIdle()
        }
        pass(UNANSWERED_CLOSE)

        assertEquals(0, closed)
        assertEquals(emptyList(), toasts)
    }

    @Test
    fun `a sheet the user closes says nothing`() {
        show(AllowanceRoute.Review(offer.id))
        CoroutineScope(Dispatchers.Unconfined).launch {
            actions.run(Action.ACCEPT, Subject.Allowance(offer.id)) { awaitCancellation() }
        }
        composeRule.waitForIdle()

        isClosing = true
        pass(UNANSWERED_CLOSE)

        assertEquals(emptyList(), toasts)
    }

    @Test
    fun `an end that Paykit didn't confirm says so as its sheet closes, and nothing once the user closed it`() {
        val accepted = offer.copy(lifecycle = AllowanceStatus.ACCEPTED)
        show(route = null)
        for (isClosedByUser in listOf(false, true)) {
            entries.value = listOf(accepted)
            val answer = CompletableDeferred<Unit>()
            walletAllowances.stub {
                onBlocking { end(any()) } doSuspendableAnswer {
                    answer.await()
                    Result.success(Unit)
                }
            }
            open(AllowanceRoute.Details(accepted.id))
            composeRule.onNodeWithTag("GRAB").performTouchInput {
                down(center)
                repeat(20) { moveBy(Offset(x = width * 0.25f, y = 0f)) }
                up()
            }
            composeRule.waitForIdle()
            assertEquals(Action.END, actions.actions.value[Subject.Allowance(accepted.id)])

            isClosing = isClosedByUser
            answer.complete(Unit)
            composeRule.waitForIdle()

            assertEquals(1, closed)
            if (isClosedByUser) assertEquals(emptyList(), toasts) else assertUnconfirmed()
            toasts.clear()
            actions.reset()
        }
    }

    @Test
    fun `a new allowance can be left while it is saved, and isn't saved a second time for the same contact`() {
        stubLeo()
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
        // However long that takes, as no list shows it yet.
        pass(ANSWER_WAIT * 2)
        assertEquals(0, closed)

        answer.complete(Unit)
        composeRule.waitForIdle()
        assertEquals(1, closed)
    }

    @Test
    fun `a new allowance is saved beside those on the screen as add was tapped, not one that came since`() {
        stubLeo()
        walletAllowances.stub {
            onBlocking { propose(any(), any(), any(), any()) } doSuspendableAnswer {
                entries.update { it.orEmpty() + offer.copy(id = "new", isProposedByMe = true) }
                Result.success("new")
            }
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
        verify(walletAllowances).onShown(offer.counterparty, "new")
    }

    @Test
    fun `the sheet of a new allowance shows the one its contact had already`() {
        stubLeo()
        entries.value = listOf(offer.copy(isProposedByMe = true))
        walletAllowances.stub {
            onBlocking { propose(any(), any(), any(), any()) } doReturn
                Result.failure(PaykitAllowanceError.AlreadySet(offer.id))
        }
        show(AllowanceRoute.Set(emptyList()))
        clickTag("AllowanceContact-Leo")
        val another = PaykitActionsUnderWay.Earlier(Subject.Contact("another"), offer.id)
        composeRule.runOnUiThread { actions.onFoundEarlier(another) }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("SetAllowance").assertExists()
        verify(walletAllowances, never()).onShown(any(), any())

        clickTag("AllowanceSave")

        composeRule.onNodeWithTag("SetAllowance").assertDoesNotExist()
        composeRule.onNodeWithTag("AllowanceDetail").assertExists()
        assertEquals(0, closed)
        verify(walletAllowances).onShown(offer.counterparty, offer.id)

        runBlocking { actions.run(Action.END, Subject.Allowance(offer.id)) {} }
        composeRule.waitForIdle()
        assertEquals(1, closed)
    }

    @Test
    fun `an allowance found or set while the user doesn't see the sheet doesn't count as shown`() {
        stubLeo()
        val mine = offer.copy(isProposedByMe = true)
        val results = listOf(Result.failure(PaykitAllowanceError.AlreadySet(offer.id)), Result.success("new"))
        val hides = mapOf<String, () -> Unit>(
            "the user closes it" to { isClosing = true },
            "under the PIN screen" to { isUnlocked.value = false },
            "in the background" to { lifecycle.currentState = Lifecycle.State.CREATED },
            "behind another app" to { lifecycle.currentState = Lifecycle.State.STARTED },
        )
        show(route = null)
        for ((name, hide) in hides) {
            for (result in results) {
                entries.value = listOf(mine)
                clearInvocations(walletAllowances)
                val answer = CompletableDeferred<Unit>()
                walletAllowances.stub {
                    onBlocking { propose(any(), any(), any(), any()) } doSuspendableAnswer {
                        answer.await()
                        entries.value = listOf(mine, mine.copy(id = "new"))
                        result
                    }
                }
                isClosing = false
                isUnlocked.value = true
                lifecycle.currentState = Lifecycle.State.RESUMED
                open(AllowanceRoute.Set(listOf(offer.id)))
                clickTag("AllowanceContact-Leo")
                clickTag("AllowanceSave")

                // Nothing is drawn again between the two.
                hide()
                answer.complete(Unit)
                composeRule.waitForIdle()

                verifyBlocking(walletAllowances) { propose(any(), any(), any(), any()) }
                verify(walletAllowances, never().description("$name: $result")).onShown(any(), any())

                // One it shows stays open, so it is seen after that, also once the user let go of a sheet half closed.
                isClosing = false
                isUnlocked.value = true
                lifecycle.currentState = Lifecycle.State.RESUMED
                composeRule.waitForIdle()
                val times = if (result.isFailure) 1 else 0
                verify(walletAllowances, times(times).description("$name: $result")).onShown(any(), eq(offer.id))
                verify(walletAllowances, never()).onShown(any(), eq("new"))
            }
        }
    }

    @Test
    fun `an allowance found that the list lacks counts as shown only once its details are there`() {
        stubLeo()
        entries.value = emptyList()
        walletAllowances.stub {
            onBlocking { propose(any(), any(), any(), any()) } doReturn
                Result.failure(PaykitAllowanceError.AlreadySet(offer.id))
        }
        show(AllowanceRoute.Set(emptyList()))
        clickTag("AllowanceContact-Leo")
        clickTag("AllowanceSave")
        composeRule.onNodeWithText(string(R.string.subscriptions__allowance_error_unavailable)).assertExists()
        verify(walletAllowances, never()).onShown(any(), any())

        entries.value = listOf(offer.copy(isProposedByMe = true))
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("AllowanceDetail").assertExists()
        verify(walletAllowances).onShown(offer.counterparty, offer.id)
    }

    @Test
    fun `a new allowance reads the contacts that weren't loaded yet`() {
        show(AllowanceRoute.Set(emptyList()))

        verifyBlocking(targetsRepo) { loadContactsIfNeeded() }
    }

    @Test
    fun `a new allowance asks for a contact only once the contacts were read and there is none`() {
        val none = PaykitPaymentRequestTargets(emptyList(), PaykitPaymentRequestTargetsStatus.Loading)
        val targets = MutableStateFlow(none)
        whenever(targetsRepo.targets).thenReturn(targets)
        show(AllowanceRoute.Set(emptyList()))
        val failed = string(R.string.wallet__payment_request_recipient_failed)
        val noContacts = string(R.string.subscriptions__allowance_no_contacts)
        composeRule.onNodeWithTag("AllowanceContactsLoading").assertExists()
        composeRule.onNodeWithText(noContacts).assertDoesNotExist()

        targets.value = none.copy(status = PaykitPaymentRequestTargetsStatus.Failed)
        composeRule.onNodeWithText(failed).assertExists()
        composeRule.onNodeWithTag("AllowanceContactsLoading").assertDoesNotExist()
        composeRule.onNodeWithText(noContacts).assertDoesNotExist()

        targets.value = none.copy(status = PaykitPaymentRequestTargetsStatus.Loaded)
        composeRule.onNodeWithText(noContacts).assertExists()
        composeRule.onNodeWithText(failed).assertDoesNotExist()
    }

    private fun stubLeo() {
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
    }

    private fun string(id: Int) = composeRule.activity.getString(id)

    private fun assertUnconfirmed() = assertEquals(
        listOf(string(R.string.subscriptions__pending) to string(R.string.subscriptions__unanswered_description)),
        toasts.map { it.title to it.description },
    )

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

    private fun pass(time: Duration) {
        composeRule.mainClock.advanceTimeBy(time.inWholeMilliseconds)
        composeRule.waitForIdle()
    }

    /** Opens a sheet for [route] in the place of the one shown before. */
    private fun open(route: AllowanceRoute) {
        composeRule.runOnUiThread {
            shown = route
            presentation++
        }
        composeRule.waitForIdle()
        closed = 0
    }

    /** Shows the sheet for [route], or the screen that opens one. */
    private fun show(route: AllowanceRoute?) {
        shown = route
        val viewModel = AllowancesViewModel(
            context = composeRule.activity,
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
                    key(presentation) {
                        CompositionLocalProvider(
                            LocalAppViewModel provides app,
                            LocalLifecycleOwner provides lifecycleOwner,
                        ) {
                            AllowanceSheet(
                                route = current,
                                onClose = { closed++ },
                                viewModel = viewModel,
                                isClosing = { isClosing },
                                requestNotifications = {},
                            )
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()
    }
}
