package to.bitkit.ui.screens.subscriptions

import android.content.Context
import androidx.lifecycle.viewModelScope
import app.cash.turbine.test
import com.synonym.paykit.AllowanceStatus
import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletFailure
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.Before
import org.junit.Test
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
import org.mockito.kotlin.whenever
import to.bitkit.R
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.models.ConvertedAmount
import to.bitkit.models.PaykitAllowanceLimits
import to.bitkit.models.PaykitPaymentRequestTarget
import to.bitkit.models.PaykitPaymentRequestTargetsStatus
import to.bitkit.models.PubkyProfile
import to.bitkit.models.USD
import to.bitkit.repositories.CurrencyRepo
import to.bitkit.repositories.CurrencyState
import to.bitkit.repositories.PaykitPaymentRequestTargets
import to.bitkit.repositories.PaykitRequestTargetsRepo
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.PubkySignIn
import to.bitkit.services.paykit.PaykitActionsUnderWay
import to.bitkit.services.paykit.PaykitActionsUnderWay.Action
import to.bitkit.services.paykit.PaykitActionsUnderWay.Done
import to.bitkit.services.paykit.PaykitActionsUnderWay.Subject
import to.bitkit.services.paykit.PaykitAllowance
import to.bitkit.services.paykit.PaykitAllowanceError
import to.bitkit.services.paykit.PaykitAllowancePause
import to.bitkit.services.paykit.PaykitPausedAllowance
import to.bitkit.services.paykit.PaykitPausedAllowances
import to.bitkit.services.paykit.PaykitRequestSender.Companion.ANSWER_WAIT
import to.bitkit.services.paykit.PaykitWalletAllowances
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.services.paykit.pausedWalletError
import to.bitkit.services.paykit.walletFailure
import to.bitkit.test.BaseUnitTest
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.utils.AppError
import java.io.IOException
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class AllowancesViewModelTest : BaseUnitTest() {
    companion object {
        private const val LEO_KEY = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
        private const val MIA_KEY = "pubky1rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"

        /** Sats per US dollar in these tests, so 4 990 sats is $4.99. */
        private val SATS_PER_USD = BigDecimal(1_000)
    }

    private val context: Context = mock()
    private val walletAllowances: PaykitWalletAllowances = mock()
    private val signInId = MutableStateFlow(0L)
    private val paykitWalletService: PaykitWalletService = mock()
    private val pubkyRepo: PubkyRepo = mock()
    private val targetsRepo: PaykitRequestTargetsRepo = mock()
    private val currencyRepo: CurrencyRepo = mock()
    private val settingsStore: SettingsStore = mock()
    private val settings = MutableStateFlow(SettingsData())
    private val clock = object : Clock {
        override fun now() = Instant.parse("2027-01-15T08:00:00Z")
    }

    private val entries = MutableStateFlow<List<PaykitAllowance>?>(emptyList())
    private val contacts = MutableStateFlow(listOf(profile(LEO_KEY, "Leo"), profile(MIA_KEY, "Mia")))

    private val targets = MutableSharedFlow<PaykitPaymentRequestTargets>(replay = 1)
    private val pause = MutableStateFlow<PaykitPausedAllowances?>(null)
    private val hasLedgerAlarm = MutableStateFlow(false)

    private val actions = PaykitActionsUnderWay()

    private lateinit var sut: AllowancesViewModel

    @Before
    fun setUp() {
        whenever(walletAllowances.entries).thenReturn(entries)
        whenever(settingsStore.data).thenReturn(settings)
        whenever(paykitWalletService.signInId).thenReturn(signInId)
        whenever(walletAllowances.automaticPaymentPause).thenReturn(pause)
        whenever(walletAllowances.hasLedgerAlarm).thenReturn(hasLedgerAlarm)
        whenever(pubkyRepo.contacts).thenReturn(contacts)
        whenever(pubkyRepo.namedContacts).thenReturn(contacts)
        whenever(targetsRepo.targets).thenReturn(targets)
        whenever(currencyRepo.currencyState).thenReturn(MutableStateFlow(CurrencyState()))
        whenever(currencyRepo.convertSatsToFiat(any(), anyOrNull())).thenAnswer {
            val sats = it.getArgument<Long>(0)
            ConvertedAmount(
                value = BigDecimal(sats).divide(SATS_PER_USD),
                formatted = "",
                symbol = "$",
                currency = USD,
                flag = "",
                sats = sats,
            )
        }
        whenever(currencyRepo.convertFiatToSats(any<BigDecimal>(), anyOrNull())).thenAnswer {
            it.getArgument<BigDecimal>(0).multiply(SATS_PER_USD).toLong().toULong()
        }
        whenever(context.getString(any())).thenReturn("")
        mapOf(
            R.string.subscriptions__allowance_status_active to "Active",
            R.string.subscriptions__allowance_status_conflicted to "Needs attention",
            R.string.subscriptions__allowance_needs_new_one to "Set up a new one",
            R.string.subscriptions__allowance_status_ended to "Ended",
            R.string.subscriptions__allowance_status_waiting to "Waiting for an answer",
            R.string.subscriptions__allowance_per_payment_short to "{amount} a payment",
            R.string.subscriptions__allowance_paid_automatically to "{amount} paid automatically",
            R.string.subscriptions__allowance_up_to to "Up to {amount}",
            R.string.subscriptions__pending to "Pending",
            R.string.subscriptions__unanswered_description to "Not confirmed yet",
            R.string.subscriptions__allowance_error_not_linked to "This contact is not connected yet.",
            R.string.subscriptions__allowance_error_unavailable to "Not available right now.",
            R.string.other__try_again to "Please try again.",
            R.string.pubky_auth__identity_unavailable_desc to "Check your connection.",
            R.string.common__error to "Error",
        ).forEach { (id, text) -> whenever(context.getString(id)).thenReturn(text) }
        sut = createSut()
    }

    private fun createSut() = AllowancesViewModel(
        context = context,
        walletAllowances = walletAllowances,
        paykitWalletService = paykitWalletService,
        pubkyRepo = pubkyRepo,
        targetsRepo = targetsRepo,
        currencyRepo = currencyRepo,
        settingsStore = settingsStore,
        actions = actions,
        clock = clock,
    )

    @Test
    fun `limits known only in sats round back to whole dollars`() = test {
        entries.value = listOf(entry(perPaymentSats = 4_990uL, monthlySats = 49_900uL, limits = null))

        val allowance = loadedState().allowances.single()

        // The same short form the payer's row shows from its own whole-dollar limits.
        assertEquals("Active · $5 a payment", allowance.subtitle)
        assertEquals("Up to $5.00", allowance.perPaymentUpTo)
        assertEquals("50.00", allowance.monthlyAmount)
    }

    @Test
    fun `limits picked on this wallet show the chosen dollar stops`() = test {
        val limits = PaykitAllowanceLimits(perPaymentUsd = 5, monthlyUsd = 50)
        entries.value = listOf(entry(perPaymentSats = 4_900uL, monthlySats = 49_000uL, limits = limits))

        val allowance = loadedState().allowances.single()

        assertEquals("Active · $5 a payment", allowance.subtitle)
        assertEquals("50.00", allowance.monthlyAmount)
    }

    @Test
    fun `an ended allowance shows what it paid automatically`() = test {
        entries.value = listOf(entry(state = AllowanceStatus.ENDED).copy(paidSats = 2_000uL))

        val allowance = loadedState().allowances.single()

        assertEquals("Ended · $2.00 paid automatically", allowance.subtitle)
        assertEquals("$2.00", allowance.paidSoFar)
        assertTrue(allowance.isInactive)
    }

    @Test
    fun `an allowance this wallet can't pay under needs attention and can be ended`() = test {
        entries.value = listOf(entry().copy(canPayHere = false))

        val allowance = loadedState().allowances.single()

        assertEquals("Needs attention", allowance.subtitle)
        assertEquals("Set up a new one", allowance.explanation)
        assertTrue(allowance.isInactive)
        assertTrue(allowance.canEnd)
    }

    @Test
    fun `an allowance both sides hold another one of doesn't ask for a new one`() = test {
        entries.value = listOf(entry(state = AllowanceStatus.CONFLICTED))

        assertEquals("Needs attention", loadedState().allowances.single().explanation)
    }

    @Test
    fun `an allowance whose total is unknown shows no amount`() = test {
        entries.value = listOf(entry(state = AllowanceStatus.ENDED))

        val allowance = loadedState().allowances.single()

        assertEquals("Ended", allowance.subtitle)
        assertEquals("$—", allowance.paidSoFar)
    }

    @Test
    fun `the state stays unloaded until the allowances were read once`() = test {
        entries.value = null
        backgroundScope.launch { sut.uiState.collect {} }
        runCurrent()
        assertFalse(sut.uiState.value.isLoaded)

        entries.value = listOf(entry(perPaymentSats = 5_000uL, monthlySats = 50_000uL, limits = null))
        runCurrent()

        assertTrue(sut.uiState.value.isLoaded)

        entries.value = null
        runCurrent()

        assertFalse(sut.uiState.value.isLoaded, "The next wallet's allowances aren't there yet")
        assertTrue(sut.uiState.value.allowances.isEmpty())
    }

    @Test
    fun `contact picker lists only contacts that can receive payment requests`() = test {
        // Shown before the check of the contacts is through.
        assertTrue(loadedState().contacts.isEmpty())

        targets.emit(
            PaykitPaymentRequestTargets(
                targets = listOf(PaykitPaymentRequestTarget(LEO_KEY)),
                status = PaykitPaymentRequestTargetsStatus.Loaded,
            )
        )

        assertEquals(listOf("Leo"), loadedState().contacts.map { it.name })
    }

    @Test
    fun `contact picker keeps the order in which the contacts were found`() = test {
        targets.emit(
            PaykitPaymentRequestTargets(
                targets = listOf(PaykitPaymentRequestTarget(MIA_KEY), PaykitPaymentRequestTarget(LEO_KEY)),
                status = PaykitPaymentRequestTargetsStatus.Loaded,
            )
        )

        assertEquals(listOf("Mia", "Leo"), loadedState().contacts.map { it.name })
    }

    @Test
    fun `a ledger alarm reads as paused with nothing to resume`() = test {
        val behind = pauseOf(PaykitAllowancePause.LEDGER_BEHIND)
        pause.value = behind
        assertEquals(behind, loadedState().automaticPaymentPause)

        hasLedgerAlarm.value = true

        assertEquals(pauseOf(PaykitAllowancePause.UNAVAILABLE), loadedState().automaticPaymentPause)
    }

    @Test
    fun `a limit known only in sats below a dollar keeps its cents`() = test {
        entries.value = listOf(entry(perPaymentSats = 500uL, monthlySats = 49_900uL, limits = null))

        assertEquals("Active · $0.50 a payment", loadedState().allowances.single().subtitle)
    }

    @Test
    fun `a limit above two billion dollars is shown as it is`() = test {
        entries.value = listOf(
            entry(perPaymentSats = 3_000_000_000_000uL, monthlySats = 3_000_000_000_000uL, limits = null),
        )

        val allowance = loadedState().allowances.single()

        assertEquals("Active · $3,000,000,000 a payment", allowance.subtitle)
        assertEquals("3,000,000,000.00", allowance.monthlyAmount)
    }

    @Test
    fun `saving converts the chosen dollar stops to sats once`() = test {
        val terms = PaykitWalletAllowances.terms(perPaymentSats = 5_000uL, monthlySats = 100_000uL)
        val limits = PaykitAllowanceLimits(perPaymentUsd = 5, monthlyUsd = 100)
        val seen = listOf("entry-1")
        whenever(walletAllowances.propose(LEO_KEY, terms, limits, seen)).thenReturn(Result.success("entry-2"))
        val wentThrough = wentThrough()

        sut.propose(profile(LEO_KEY, "Leo"), perPaymentUsd = 5, monthlyUsd = 100, seen)

        verify(walletAllowances).propose(LEO_KEY, terms, limits, seen)
        assertEquals(setOf(Done(Action.PROPOSE, Subject.Contact(LEO_KEY), newId = "entry-2")), wentThrough)
    }

    @Test
    fun `saving without a dollar rate proposes nothing`() = test {
        whenever(currencyRepo.convertFiatToSats(any<BigDecimal>(), anyOrNull()))
            .thenReturn(Result.failure(AppError("Currency rate unavailable")))

        sut.propose(profile(LEO_KEY, "Leo"), perPaymentUsd = 5, monthlyUsd = 100)

        verify(walletAllowances, never()).propose(any(), any(), any(), any())
    }

    @Test
    fun `a failed save keeps the sheet open and frees the button`() = test {
        whenever(walletAllowances.propose(any(), any(), any(), any()))
            .thenReturn(Result.failure(PaykitAllowanceError.ContactNotLinked))
        val wentThrough = wentThrough()

        sut.propose(profile(LEO_KEY, "Leo"), perPaymentUsd = 5, monthlyUsd = 100)

        assertTrue(wentThrough.isEmpty())
        assertTrue(loadedState().underWay.isEmpty())
        assertEquals(1, loadedState().failures)

        sut.propose(profile(LEO_KEY, "Leo"), perPaymentUsd = 5, monthlyUsd = 100)
        verify(walletAllowances, times(2)).propose(any(), any(), any(), any())
    }

    @Test
    fun `a save that finds an earlier allowance tells the sheet of it, and says nothing went wrong`() = test {
        whenever(walletAllowances.propose(any(), any(), any(), any()))
            .thenReturn(Result.failure(PaykitAllowanceError.AlreadySet("entry-1")))
        val wentThrough = wentThrough()

        actions.foundEarlier.test {
            ToastEventBus.events.test {
                sut.propose(profile(LEO_KEY, "Leo"), perPaymentUsd = 5, monthlyUsd = 100)
                runCurrent()
                expectNoEvents()
            }
            assertEquals(PaykitActionsUnderWay.Earlier(Subject.Contact(LEO_KEY), "entry-1"), awaitItem())
        }
        assertTrue(wentThrough.isEmpty(), "The limits just picked aren't set")
        assertTrue(loadedState().underWay.isEmpty())
    }

    @Test
    fun `an answer refused as another phone goes on with the wallet says so`() = test {
        whenever(context.getString(R.string.subscriptions__phone_paused_title)).thenReturn("Paused")
        whenever(context.getString(R.string.subscriptions__phone_paused_description)).thenReturn("Another phone")
        val paused = pausedWalletError()
        whenever(walletAllowances.reject(any())).thenReturn(Result.failure(paused))

        ToastEventBus.events.test {
            sut.decline("id")

            assertEquals("Paused" to "Another phone", awaitItem().let { it.title to it.description })
        }
    }

    @Test
    fun `an answer that can be given again says so`() =
        assertFailureSays(WalletException.RetryLater(mock()), "Please try again.")

    @Test
    fun `any other answer Paykit refuses says that the allowance isn't available`() =
        assertFailureSays(WalletException.NotSent(mock()), "Not available right now.")

    @Test
    fun `whatever the user asks for says to check the connection without one, or when no answer came`() = test {
        fun failure(code: String) = mock<WalletFailure> { on { code() } doReturn code }
        val errors = listOf("transport", "transport_no_answer").flatMap {
            listOf(
                WalletException.RetryLater(failure(it)),
                WalletException.OutcomeUnknown(failure(it)),
                // What was kept before has to go out first.
                WalletException.NotSent(failure(it)),
            )
        }
        val calls = mapOf(
            "Set" to { sut.propose(profile(LEO_KEY, "Leo"), perPaymentUsd = 5, monthlyUsd = 100) },
            "Accept" to { sut.accept("id") },
            "Decline" to { sut.decline("id") },
            "End" to { sut.end("id") },
        )

        for (error in errors) {
            val failed = Result.failure<Nothing>(error)
            whenever(walletAllowances.propose(any(), any(), any(), any())).thenReturn(failed)
            whenever(walletAllowances.accept(any())).thenReturn(failed)
            whenever(walletAllowances.reject(any())).thenReturn(failed)
            whenever(walletAllowances.end(any())).thenReturn(failed)
            for ((name, call) in calls) {
                ToastEventBus.events.test {
                    call()

                    val description = "$name: ${error::class}, ${error.walletFailure()?.code()}"
                    assertEquals("Check your connection.", awaitItem().description, description)
                }
            }
        }
    }

    private fun assertFailureSays(error: WalletException, text: String) = test {
        whenever(walletAllowances.reject(any())).thenReturn(Result.failure(error))

        ToastEventBus.events.test {
            sut.decline("id")

            assertEquals(text, awaitItem().description)
        }
    }

    @Test
    fun `an answer outlives its sheet, also with its error`() = test {
        val answered = CompletableDeferred<Result<Unit>>()
        val finished = CompletableDeferred<Unit>()
        whenever(walletAllowances.reject(any())).doSuspendableAnswer {
            answered.await().also { finished.complete(Unit) }
        }
        sut.decline("entry-1")

        ToastEventBus.events.test {
            sut.viewModelScope.cancel()
            answered.complete(Result.failure(PaykitAllowanceError.ContactNotLinked))
            runCurrent()

            assertTrue(finished.isCompleted)
            assertEquals("This contact is not connected yet.", awaitItem().description)
        }
        assertTrue(actions.actions.value.isEmpty())
    }

    @Test
    fun `an answer that fails once its identity signed out tells the next one nothing`() = test {
        val answered = CompletableDeferred<Result<Unit>>()
        whenever(walletAllowances.reject(any())).doSuspendableAnswer { answered.await() }
        sut.decline("entry-1")

        ToastEventBus.events.test {
            actions.reset()
            answered.complete(Result.failure(PaykitAllowanceError.Unavailable))
            runCurrent()

            expectNoEvents()
        }
    }

    @Test
    fun `a contact gets no second allowance before the first is listed`() = test {
        settings.value = SettingsData(isPinEnabled = true, isPinForPaymentsEnabled = true)
        val leo = profile(LEO_KEY, "Leo")
        entries.value = emptyList()
        whenever(walletAllowances.propose(any(), any(), any(), any())).thenReturn(Result.success("entry-1"))
        sut.propose(leo, perPaymentUsd = 5, monthlyUsd = 100)
        sut.onAuthorized()

        // Also from a sheet opened again, and before it asks for the PIN.
        sut = createSut()
        sut.propose(leo, perPaymentUsd = 5, monthlyUsd = 100)
        assertNull(loadedState().authorization)
        assertEquals(mapOf<Subject, Action>(Subject.Contact(LEO_KEY) to Action.PROPOSE), loadedState().underWay)

        actions.feedWasRead(actions.feedReadBegins())
        assertTrue(loadedState().underWay.isEmpty())
        verify(walletAllowances).propose(eq(LEO_KEY), any(), any(), any())

        whenever(walletAllowances.propose(any(), any(), any(), any())).doSuspendableAnswer {
            entries.value = listOf(entry())
            Result.success("entry-1")
        }
        sut.propose(leo, perPaymentUsd = 5, monthlyUsd = 100)
        sut.onAuthorized()
        assertTrue(loadedState().underWay.isEmpty(), "It is listed")
    }

    @Test
    fun `a new allowance whose sheet was closed is under way in the next one and still tells its error`() = test {
        val answered = CompletableDeferred<Result<String>>()
        whenever(walletAllowances.propose(any(), any(), any(), any())).doSuspendableAnswer { answered.await() }
        sut.propose(profile(LEO_KEY, "Leo"), perPaymentUsd = 5, monthlyUsd = 100)
        sut.viewModelScope.cancel()
        sut = createSut()
        val wentThrough = wentThrough()
        assertEquals(mapOf<Subject, Action>(Subject.Contact(LEO_KEY) to Action.PROPOSE), loadedState().underWay)

        ToastEventBus.events.test {
            answered.complete(Result.failure(WalletException.OutcomeUnknown(mock())))
            runCurrent()

            assertEquals("Not available right now.", awaitItem().description)
        }
        assertTrue(loadedState().underWay.isEmpty(), "The user can try again")
        assertTrue(wentThrough.isEmpty(), "The sheet stays open")
    }

    @Test
    fun `an answer is under way until the list shows it, and accepting and declining exclude each other`() = test {
        val asked = entry(state = AllowanceStatus.PROPOSED).copy(isProposedByMe = false)
        entries.value = listOf(asked)
        val answered = CompletableDeferred<Result<Unit>>()
        whenever(walletAllowances.accept(any())).doSuspendableAnswer { answered.await() }

        sut.accept("entry-1")
        sut.accept("entry-1")
        sut.decline("entry-1")
        sut.end("entry-1")
        assertEquals(mapOf<Subject, Action>(Subject.Allowance("entry-1") to Action.ACCEPT), loadedState().underWay)

        // One Paykit keeps for later isn't listed as accepted yet.
        answered.complete(Result.success(Unit))
        sut.decline("entry-1")
        assertEquals(mapOf<Subject, Action>(Subject.Allowance("entry-1") to Action.ACCEPT), loadedState().underWay)
        verify(walletAllowances).accept("entry-1")
        verify(walletAllowances, never()).reject(any())
        verify(walletAllowances, never()).end(any())

        actions.feedWasRead(actions.feedReadBegins())
        assertTrue(loadedState().underWay.isEmpty())
    }

    @Test
    fun `saving asks for the pin first when payments require it`() = test {
        settings.value = SettingsData(isPinEnabled = true, isPinForPaymentsEnabled = true, isBiometricEnabled = true)
        whenever(walletAllowances.propose(any(), any(), any(), any())).thenReturn(Result.success("entry-1"))
        val wentThrough = wentThrough()

        sut.propose(profile(LEO_KEY, "Leo"), perPaymentUsd = 5, monthlyUsd = 100)

        assertEquals(AllowanceAuthorization(useBiometrics = true), loadedState().authorization)
        verify(walletAllowances, never()).propose(any(), any(), any(), any())
        assertTrue(loadedState().underWay.isEmpty(), "Closing the sheet now sends nothing")

        sut.onAuthorized()

        verify(walletAllowances).propose(eq(LEO_KEY), any(), any(), any())
        assertEquals(setOf(Done(Action.PROPOSE, Subject.Contact(LEO_KEY), newId = "entry-1")), wentThrough)
        assertNull(loadedState().authorization)
    }

    @Test
    fun `resuming automatic payments asks for the pin first when payments require it`() = test {
        settings.value = SettingsData(isPinEnabled = true, isPinForPaymentsEnabled = true, isBiometricEnabled = true)
        whenever(walletAllowances.resumeAutomaticPayments(any())).thenReturn(Result.success(Unit))

        val shown = pauseOf(PaykitAllowancePause.RESTORED, mock())
        // Read since the screen last changed.
        pause.value = pauseOf(PaykitAllowancePause.RESTORED, mock(), mock())

        sut.resumeAutomaticPayments(shown)

        assertEquals(AllowanceAuthorization(useBiometrics = true), loadedState().authorization)
        verify(walletAllowances, never()).resumeAutomaticPayments(any())

        sut.onAuthorized()

        verify(walletAllowances).resumeAutomaticPayments(shown.allowances)
        assertNull(loadedState().authorization)
    }

    @Test
    fun `a resume that takes long stops showing it and can't be asked for again until its answer`() = test {
        val shown = pauseOf(PaykitAllowancePause.RESTORED, mock())
        pause.value = shown
        for (result in listOf(Result.failure(IOException()), Result.success(Unit))) {
            clearInvocations(walletAllowances)
            val answer = CompletableDeferred<Unit>()
            walletAllowances.stub {
                onBlocking { resumeAutomaticPayments(any()) } doSuspendableAnswer {
                    answer.await()
                    result
                }
            }

            sut.resumeAutomaticPayments(shown)
            advanceTimeBy(ANSWER_WAIT - 1.seconds)
            assertTrue(loadedState().run { isResuming && !isResumingLong }, "Its button shows it first")
            advanceTimeBy(1.seconds)
            assertTrue(loadedState().run { isResuming && isResumingLong })
            sut.resumeAutomaticPayments(shown)
            verify(walletAllowances).resumeAutomaticPayments(any())

            answer.complete(Unit)
            runCurrent()
            assertFalse(loadedState().run { isResuming || isResumingLong }, "It can be asked for again")
        }
    }

    @Test
    fun `a resume that fails once its identity signed out tells the next one nothing`() = test {
        val answered = CompletableDeferred<Result<Unit>>()
        whenever(walletAllowances.resumeAutomaticPayments(any())).doSuspendableAnswer { answered.await() }
        sut.resumeAutomaticPayments(pauseOf(PaykitAllowancePause.RESTORED, mock()))

        ToastEventBus.events.test {
            actions.reset()
            answered.complete(Result.failure(PaykitAllowanceError.Unavailable))
            runCurrent()

            expectNoEvents()
        }
        assertFalse(loadedState().isResuming)
    }

    @Test
    fun `a resume goes on without its screen, and one opened meanwhile asks for no second`() = test {
        val answered = CompletableDeferred<Result<Unit>>()
        whenever(walletAllowances.resumeAutomaticPayments(any())).doSuspendableAnswer { answered.await() }
        val shown = pauseOf(PaykitAllowancePause.RESTORED, mock())
        pause.value = shown
        sut.resumeAutomaticPayments(shown)
        sut.viewModelScope.cancel()

        sut = createSut()
        assertTrue(loadedState().isResuming)
        sut.resumeAutomaticPayments(shown)
        verify(walletAllowances).resumeAutomaticPayments(any())

        ToastEventBus.events.test {
            answered.complete(Result.failure(PaykitAllowanceError.ContactNotLinked))
            runCurrent()

            assertEquals("This contact is not connected yet.", awaitItem().description)
        }
        assertFalse(loadedState().isResuming)
    }

    @Test
    fun `a yes given after another identity signed in does nothing`() = test {
        settings.value = SettingsData(isPinEnabled = true, isPinForPaymentsEnabled = true)
        sut.propose(profile(LEO_KEY, "Leo"), perPaymentUsd = 5, monthlyUsd = 100)
        assertNotNull(loadedState().authorization)
        signInId.value++

        sut.onAuthorized()

        verify(walletAllowances, never()).propose(any(), any(), any(), any())
        assertNull(loadedState().authorization)
        assertTrue(loadedState().underWay.isEmpty())
    }

    @Test
    fun `a yes given once the sign-in at launch is through does what was asked`() = test {
        settings.value = SettingsData(isPinEnabled = true, isPinForPaymentsEnabled = true)
        entries.value = listOf(entry())
        whenever(walletAllowances.end(any())).thenReturn(Result.success(Unit))
        sut.end("entry-1")
        assertNotNull(loadedState().authorization)
        whenever(pubkyRepo.currentSignIn()).thenReturn(PubkySignIn("alice", generation = 1L))

        sut.onAuthorized()

        verify(walletAllowances).end("entry-1")
    }

    @Test
    fun `a cancelled check ends nothing`() = test {
        settings.value = SettingsData(isPinEnabled = true, isPinForPaymentsEnabled = true)
        entries.value = listOf(entry())

        sut.end("entry-1")
        assertEquals(AllowanceAuthorization(useBiometrics = false), loadedState().authorization)
        sut.onAuthorizationCancelled()

        verify(walletAllowances, never()).end(any())
        assertNull(loadedState().authorization)
    }

    @Test
    fun `the payee answers and the payer declines without a check`() = test {
        settings.value = SettingsData(isPinEnabled = true, isPinForPaymentsEnabled = true)
        entries.value = listOf(entry(role = PaykitAllowance.Role.ALLOWEE))
        whenever(walletAllowances.accept(any())).thenReturn(Result.success(Unit))
        whenever(walletAllowances.reject(any())).thenReturn(Result.success(Unit))

        sut.accept("entry-1")
        sut.decline("entry-1")

        verify(walletAllowances).accept("entry-1")
        verify(walletAllowances).reject("entry-1")
        assertNull(loadedState().authorization)
    }

    @Test
    fun `nothing is asked when payments need no pin`() = test {
        settings.value = SettingsData(isPinEnabled = true, isPinForPaymentsEnabled = false)
        entries.value = listOf(entry())
        whenever(walletAllowances.end(any())).thenReturn(Result.success(Unit))

        sut.end("entry-1")

        verify(walletAllowances).end("entry-1")
        assertNull(loadedState().authorization)
    }

    @Test
    fun `an end that Paykit didn't confirm says so at once, unless its sheet is gone`() = test {
        val subject = Subject.Allowance("entry-1")
        for ((isAnswered, isShown) in listOf(false to true, true to true, false to false)) {
            entries.value = listOf(entry())
            whenever(walletAllowances.end(any())).doSuspendableAnswer {
                if (isAnswered) actions.onAnswered(subject)
                Result.success(Unit)
            }

            ToastEventBus.events.test {
                sut.end("entry-1") { isShown }
                runCurrent()

                if (!isAnswered && isShown) assertEquals("Not confirmed yet", awaitItem().description)
                sut.tellUnconfirmed(subject)
                expectNoEvents()
            }
            actions.reset()
        }
    }

    @Test
    fun `an allowance another app pays under can be ended again as soon as the last end is over`() = test {
        entries.value = listOf(entry().copy(isPaidByOtherApp = true))
        val ended = CompletableDeferred<Result<Unit>>()
        whenever(walletAllowances.end(any())).doSuspendableAnswer { ended.await() }

        repeat(2) { sut.end("entry-1") }
        assertEquals(mapOf<Subject, Action>(Subject.Allowance("entry-1") to Action.END), loadedState().underWay)
        verify(walletAllowances).end("entry-1")

        ended.complete(Result.success(Unit))
        assertTrue(loadedState().underWay.isEmpty())
        sut.end("entry-1")
        verify(walletAllowances, times(2)).end("entry-1")
    }

    private fun TestScope.wentThrough() = mutableSetOf<Done>().also { done ->
        backgroundScope.launch { sut.wentThrough.collect { done += it } }
        runCurrent()
    }

    private fun TestScope.loadedState(): AllowancesUiState {
        backgroundScope.launch { sut.uiState.collect {} }
        runCurrent()
        return sut.uiState.value.also { assertTrue(it.isLoaded) }
    }

    private fun pauseOf(reason: PaykitAllowancePause, vararg allowances: PaykitPausedAllowance) =
        PaykitPausedAllowances(reason, allowances.toList().toImmutableList())

    private fun entry(
        state: AllowanceStatus = AllowanceStatus.ACCEPTED,
        perPaymentSats: ULong = 5_000uL,
        monthlySats: ULong = 50_000uL,
        limits: PaykitAllowanceLimits? = null,
        role: PaykitAllowance.Role = PaykitAllowance.Role.ALLOWER,
    ) = PaykitAllowance(
        id = "entry-1",
        counterparty = LEO_KEY,
        role = role,
        lifecycle = state,
        isProposedByMe = true,
        perPaymentMaxSats = perPaymentSats,
        monthlyLimitSats = monthlySats,
        limits = limits,
    )

    private fun profile(publicKey: String, name: String) = PubkyProfile.forDisplay(
        publicKey = publicKey,
        name = name,
        imageUrl = null,
    )
}
