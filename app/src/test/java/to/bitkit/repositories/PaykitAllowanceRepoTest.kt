package to.bitkit.repositories

import com.synonym.paykit.AllowanceHistoryStatus
import com.synonym.paykit.AllowanceLifecycleState
import com.synonym.paykit.AllowanceLocalRole
import com.synonym.paykit.AllowanceRecord
import com.synonym.paykit.LinkedPeerRecord
import com.synonym.paykit.LinkedPeerState
import com.synonym.paykit.OutboundPrivateSendReport
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.lightningdevkit.ldknode.ChannelDetails
import org.lightningdevkit.ldknode.Event
import org.lightningdevkit.ldknode.PaymentFailureReason
import org.mockito.kotlin.any
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.data.WalletSession
import to.bitkit.data.WalletSessions
import to.bitkit.models.NodeLifecycleState
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.repositories.PaykitAllowanceFixtures.ALLOWANCE_ID
import to.bitkit.repositories.PaykitAllowanceFixtures.SECOND_ALLOWANCE_ID
import to.bitkit.repositories.PaykitAllowanceLocalState.Stage
import to.bitkit.services.PaykitSdkService
import to.bitkit.test.BaseUnitTest
import to.bitkit.utils.SubscriptionClockOffset
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

class PaykitAllowanceRepoTest : BaseUnitTest() {
    companion object {
        private val PAYMENT_HASH = "ab".repeat(32)
        private val TXID = "c".repeat(64)
    }

    private val fixtures = PaykitAllowanceFixtures
    private val identity = fixtures.identityKey
    private val entryKey = "${PubkyPublicKeyFormat.normalized(fixtures.counterpartyKey)}/$ALLOWANCE_ID"
    private val sdk = mock<PaykitSdkService>()
    private val executor = mock<PaykitAllowanceExecutor>()
    private val lightningRepo = mock<LightningRepo>()
    private val activityRepo = mock<ActivityRepo>()
    private val backupRepo = mock<BackupRepo>()
    private val walletSessions = WalletSessions()
    private val executorEvents = MutableSharedFlow<Pair<PaykitAllowanceEvent, WalletSession>>(extraBufferCapacity = 8)
    private val spendBackups = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    private val nodeEvents = MutableSharedFlow<NodeEventUpdate>(extraBufferCapacity = 8)
    private val lightningState = MutableStateFlow(LightningState())
    private val isSparkSynced = MutableStateFlow(false)
    private val terms = fixtures.terms()
    private val clock = object : Clock {
        override fun now(): Instant = PaykitAllowanceFixtures.now
    }
    private val proposedTerms = mutableListOf<Pair<Instant, List<String>>>()
    private var localState = PaykitAllowanceLocalState()
    private var failDurableSave = false
    private var records = listOf<AllowanceRecord>()
    private lateinit var sut: PaykitAllowanceRepo

    @Before
    fun setUp() = test {
        whenever(executor.sessionEvents).thenReturn(executorEvents)
        whenever(executor.spendBackups).thenReturn(spendBackups)
        whenever(executor.localState(any())).thenAnswer { localState }
        whenever(executor.isLedgerBehind(any())).thenReturn(false)
        whenever(executor.isLedgerBehindOrThrow(any())).thenReturn(false)
        whenever(executor.rememberEnding(any(), any(), any())).doSuspendableAnswer {
            it.getArgument<suspend () -> Unit>(2).invoke()
        }
        whenever(executor.updateLocalState(any(), any())).doSuspendableAnswer {
            val change = it.getArgument<(PaykitAllowanceLocalState) -> PaykitAllowanceLocalState>(1)
            localState = change(localState)
            localState
        }
        whenever(executor.updateLocalStateDurably(any(), any())).doSuspendableAnswer {
            if (failDurableSave) throw PaykitAllowanceError.Unavailable
            val change = it.getArgument<(PaykitAllowanceLocalState) -> PaykitAllowanceLocalState>(1)
            localState = change(localState)
            localState
        }
        whenever(executor.autoPay(any(), any(), any())).thenReturn(PaykitAllowanceAutoPayResult.STARTED)
        whenever(executor.isHandling(any())).thenReturn(false)
        whenever(executor.classifyAboveLimit(any(), any(), any())).thenReturn(false)
        whenever(lightningRepo.nodeEventUpdates).thenReturn(nodeEvents)
        whenever(lightningRepo.lightningState).thenReturn(lightningState)
        whenever(lightningRepo.isSparkSynced).thenReturn(isSparkSynced)
        whenever(activityRepo.setContact(any(), any(), any(), any())).thenReturn(Result.success(Unit))
        whenever(sdk.listAllowances(any())).thenAnswer { records }
        whenever(sdk.linkedPeers()).thenReturn(emptyList())
        whenever(sdk.processOutboundPrivateMessages(any()))
            .thenReturn(OutboundPrivateSendReport(emptyList(), emptyList(), emptyList(), emptyList(), emptyList()))

        sut = PaykitAllowanceRepo(
            ioDispatcher = testDispatcher,
            paykitSdkService = sdk,
            executor = executor,
            lightningRepo = lightningRepo,
            activityRepo = activityRepo,
            clock = clock,
            backupRepo = { backupRepo },
            walletSessions = walletSessions,
            allowanceTerms = { _, monthAnchor, endpoints ->
                proposedTerms += monthAnchor to endpoints
                terms
            },
        )
    }

    // region Entries

    @Test
    fun `pause revokes an activation queued on the dispatcher`() = test {
        val queued = PaykitAllowanceRepo(
            ioDispatcher = StandardTestDispatcher(testScheduler),
            paykitSdkService = sdk,
            executor = executor,
            lightningRepo = lightningRepo,
            activityRepo = activityRepo,
            clock = clock,
            backupRepo = { backupRepo },
            walletSessions = walletSessions,
        )
        val activation = async(start = CoroutineStart.UNDISPATCHED) { queued.activate(identity) }

        queued.pause()
        activation.await()

        verify(executor, never()).activate(identity)
    }

    @Test
    fun `pause revokes activation while its caller admission is suspended`() = test {
        val admissionStarted = CompletableDeferred<Unit>()
        val finishAdmission = CompletableDeferred<Unit>()
        val activation = async {
            sut.activate(identity) {
                admissionStarted.complete(Unit)
                finishAdmission.await()
                true
            }
        }
        admissionStarted.await()
        sut.pause()
        finishAdmission.complete(Unit)
        activation.await()

        verify(executor, never()).activate(identity)
        sut.activate(identity)
        verify(executor).activate(identity)
    }

    @Test
    fun `rejected activation does not recover or refresh allowances`() = test {
        sut.activate(identity) { false }

        verify(executor, never()).activate(identity)
        verify(executor, never()).recover(any())
        verify(sdk, never()).listAllowances(any())
    }

    @Test
    fun `entries list one grant per contact with the grant's limits`() = test {
        records = listOf(
            fixtures.record(allowanceId = ALLOWANCE_ID),
            fixtures.record(allowanceId = "allowance-other", counterparty = fixtures.otherCounterpartyKey),
            fixtures.record(allowanceId = "allowance-invalid", historyStatus = AllowanceHistoryStatus.INVALID),
        )
        localState = PaykitAllowanceLocalState(groups = listOf(group(ALLOWANCE_ID)))

        sut.activate(identity)

        val entries = sut.entries.value
        val otherKey = "${PubkyPublicKeyFormat.normalized(fixtures.otherCounterpartyKey)}/allowance-other"
        assertEquals(listOf("group-1", otherKey), entries.map { it.id })
        val grant = entries.first()
        assertEquals(listOf(ALLOWANCE_ID), grant.allowances.map { it.allowanceId })
        assertEquals(ALLOWANCE_ID, grant.primary.allowanceId)
        assertEquals(fixtures.limits, grant.limits)
        assertEquals(fixtures.counterpartyKey, grant.counterparty)
        assertEquals(PaykitAllowance.Role.ALLOWER, grant.role)
        assertEquals(5_000uL, grant.perPaymentMaxSats)
        assertEquals(50_000uL, grant.monthlyLimitSats)
        assertEquals(PaykitAllowance.Status.ACTIVE, grant.status(fixtures.now))
        assertNull(entries.last().limits)
        assertEquals(ALLOWANCE_ID, sut.entry("group-1")?.primary?.allowanceId)
    }

    @Test
    fun `activation recovers once per identity and deactivation clears entries`() = test {
        records = listOf(fixtures.record())

        sut.activate(identity)
        sut.activate(identity)

        verify(executor, times(1)).recover(identity)
        verify(executor, times(2)).activate(identity)
        assertEquals(1, sut.entries.value.size)

        sut.deactivate()

        verify(executor).activate(null)
        assertEquals(emptyList(), sut.entries.value)
        assertTrue(sut.refresh().isSuccess)
        verify(sdk, times(2)).listAllowances(any())
    }

    @Test
    fun `a restored wallet pauses automatic payments while it pays an allowance`() = test {
        whenever(executor.isPausedAfterRestore()).thenReturn(true)
        records = listOf(fixtures.record())

        sut.activate(identity)

        assertEquals(PaykitAllowancePause.RESTORED, sut.automaticPaymentPause.value)
    }

    @Test
    fun `a restored wallet shows no pause without an allowance it pays`() = test {
        whenever(executor.isPausedAfterRestore()).thenReturn(true)
        records = listOf(
            fixtures.record(localRole = AllowanceLocalRole.ALLOWEE),
            fixtures.record(allowanceId = "allowance-ended", state = AllowanceLifecycleState.ENDED),
        )

        sut.activate(identity)

        assertEquals(2, sut.entries.value.size)
        assertNull(sut.automaticPaymentPause.value)
    }

    @Test
    fun `a ledger behind this wallet explains the pause before a restore does`() = test {
        whenever(executor.isPausedAfterRestore()).thenReturn(true)
        whenever(executor.isLedgerBehind(identity)).thenReturn(true)
        records = listOf(fixtures.record())

        sut.activate(identity)

        assertEquals(PaykitAllowancePause.LEDGER_BEHIND, sut.automaticPaymentPause.value)
    }

    @Test
    fun `resuming ends the pause after a restore`() = test {
        var isPaused = true
        whenever(executor.isPausedAfterRestore()).thenAnswer { isPaused }
        whenever(executor.resumeAfterRestore()).doSuspendableAnswer { isPaused = false }
        records = listOf(fixtures.record())
        sut.activate(identity)
        assertEquals(PaykitAllowancePause.RESTORED, sut.automaticPaymentPause.value)

        sut.resumeAutomaticPayments().getOrThrow()

        verify(executor).acceptCurrentLedger(identity)
        verify(executor).resumeAfterRestore()
        assertNull(sut.automaticPaymentPause.value)
    }

    @Test
    fun `resuming from the restore notice keeps a ledger behind this wallet paused with its own notice`() = test {
        var isLedgerBehind = false
        whenever(executor.isPausedAfterRestore()).thenReturn(true)
        whenever(executor.isLedgerBehind(identity)).thenAnswer { isLedgerBehind }
        whenever(executor.isLedgerBehindOrThrow(identity)).thenAnswer { isLedgerBehind }
        records = listOf(fixtures.record())
        sut.activate(identity)
        assertEquals(PaykitAllowancePause.RESTORED, sut.automaticPaymentPause.value)
        isLedgerBehind = true

        sut.resumeAutomaticPayments().getOrThrow()

        verify(executor, never()).acceptCurrentLedger(any())
        verify(executor, never()).resumeAfterRestore()
        assertEquals(PaykitAllowancePause.LEDGER_BEHIND, sut.automaticPaymentPause.value)
    }

    @Test
    fun `resuming from the restore notice fails without accepting a ledger that cannot be read`() = test {
        whenever(executor.isPausedAfterRestore()).thenReturn(true)
        whenever(executor.isLedgerBehindOrThrow(identity)).doSuspendableAnswer {
            throw PaykitAllowanceError.Unavailable
        }
        records = listOf(fixtures.record())
        sut.activate(identity)

        val result = sut.resumeAutomaticPayments()

        assertEquals(PaykitAllowanceError.Unavailable, result.exceptionOrNull())
        verify(executor, never()).acceptCurrentLedger(any())
        verify(executor, never()).resumeAfterRestore()
        assertEquals(PaykitAllowancePause.RESTORED, sut.automaticPaymentPause.value)
    }

    @Test
    fun `auto-paid sats and requests come from the lasting totals, not the trimmed journal`() = test {
        records = listOf(fixtures.record(allowanceId = ALLOWANCE_ID))
        val paid = fixtures.paymentRequest(id = "paid")
        val trimmedAway = fixtures.paymentRequest(id = "journaled")
        localState = PaykitAllowanceLocalState(
            groups = listOf(group(ALLOWANCE_ID)),
            journal = listOf(journalEntry("b", trimmedAway, ALLOWANCE_ID, 2_000uL, Stage.SUCCEEDED)),
            autoPaidSatsByAllowance = mapOf(entryKey to 3_000uL),
            autoPaidRequestIds = setOf(paid.id),
        )

        sut.activate(identity)

        assertEquals(mapOf("group-1" to 3_000uL), sut.autoPaidSats.value)
        assertTrue(sut.isAutoPaid(paid.id))
        assertFalse(sut.isAutoPaid(trimmedAway.id))
    }

    @Test
    fun `auto-paid sats never count another contact's payments under the same allowance id`() = test {
        records = listOf(
            fixtures.record(),
            fixtures.record(counterparty = fixtures.otherCounterpartyKey),
        )
        val otherKey = "${PubkyPublicKeyFormat.normalized(fixtures.otherCounterpartyKey)}/$ALLOWANCE_ID"
        localState = PaykitAllowanceLocalState(autoPaidSatsByAllowance = mapOf(otherKey to 1_000uL))

        sut.activate(identity)

        assertEquals(mapOf(entryKey to 0uL, otherKey to 1_000uL), sut.autoPaidSats.value)
    }

    // endregion

    // region Coverage

    @Test
    fun `coverage needs an active allower allowance for the request's contact identity`() = test {
        records = listOf(fixtures.record(terms = fixtures.terms(expiresAt = (fixtures.now + 30.days).toString())))

        sut.activate(identity)

        assertTrue(sut.coversRequest(fixtures.paymentRequest()))
        assertFalse(sut.coversRequest(fixtures.paymentRequest(counterparty = fixtures.otherCounterpartyKey)))

        records = listOf(
            fixtures.record(terms = fixtures.terms(expiresAt = "2026-09-20T00:00:00Z")),
            fixtures.record(allowanceId = "allowee", localRole = AllowanceLocalRole.ALLOWEE, proposedByMe = false),
            fixtures.record(allowanceId = "proposed", state = AllowanceLifecycleState.PROPOSED),
        )
        sut.refresh()

        assertFalse(sut.coversRequest(fixtures.paymentRequest()))
    }

    @Test
    fun `a bitcoin request payable only over USDT is never held for an allowance`() = test {
        records = listOf(fixtures.record())
        sut.activate(identity)
        val usdtOnly = fixtures.paymentRequest().copy(
            acceptedPaymentEndpointIdentifiers = listOf(MethodId.UsdtArbitrum.rawValue),
        )

        assertFalse(sut.coversRequest(usdtOnly))
        assertFalse(sut.isAutomaticallyHandling(usdtOnly))
        assertFalse(sut.processIncomingRequests(listOf(usdtOnly)))
        verify(executor, never()).classifyAboveLimit(any(), any(), any())
    }

    @Test
    fun `coverage ignores the subscription clock offset`() = test {
        SubscriptionClockOffset.setOffsetDays(400)
        assumeTrue(
            "The subscription clock offset is unavailable in this build",
            SubscriptionClockOffset.offsetDays == 400,
        )
        records = listOf(fixtures.record(terms = fixtures.terms(expiresAt = (fixtures.now + 30.days).toString())))

        sut.activate(identity)

        assertTrue(sut.coversRequest(fixtures.paymentRequest()), "The allowance still has 30 days in real time")
        assertFalse(sut.coversRequest(fixtures.paymentRequest(counterparty = fixtures.otherCounterpartyKey)))
    }

    @After
    fun resetSubscriptionClockOffset() {
        SubscriptionClockOffset.setOffsetDays(0)
    }

    @Test
    fun `requests created before the allowance was accepted stay manual`() = test {
        records = listOf(fixtures.record(lastEventAt = "2026-09-24T11:30:00Z"))

        sut.activate(identity)

        assertFalse(sut.coversRequest(fixtures.paymentRequest(createdAt = "2026-09-24T11:00:00Z")))
        assertTrue(sut.coversRequest(fixtures.paymentRequest(createdAt = "2026-09-24T11:29:40Z")), "Within tolerance")
        assertTrue(sut.coversRequest(fixtures.paymentRequest(createdAt = "2026-09-24T11:45:00Z")))
    }

    // endregion

    // region Lifecycle

    @Test
    fun `propose sends the terms to the linked contact and records one entry`() = test {
        whenever(sdk.linkedPeers()).thenReturn(
            listOf(
                linkedPeer(fixtures.otherCounterpartyKey),
                linkedPeer(fixtures.counterpartyKey),
            ),
        )
        whenever(sdk.proposeAllowance(any(), any(), any())).doSuspendableAnswer {
            fixtures.record(
                allowanceId = ALLOWANCE_ID,
                state = AllowanceLifecycleState.PROPOSED,
                terms = terms,
            ).also { record -> records = records + record }
        }
        sut.activate(identity)

        val result = sut.propose(fixtures.counterpartyKey, fixtures.limits)

        assertTrue(result.isSuccess, result.exceptionOrNull().toString())
        verify(sdk).proposeAllowance(fixtures.counterpartyKey, AllowanceLocalRole.ALLOWER, terms)
        verify(sdk).processOutboundPrivateMessages(fixtures.counterpartyKey)
        assertEquals(
            listOf(fixtures.septemberAnchor to PaykitAllowanceRepo.allowedPaymentEndpointIdentifiers()),
            proposedTerms,
        )
        val group = localState.groups.single()
        assertEquals(listOf(ALLOWANCE_ID), group.allowanceIds)
        assertEquals(fixtures.limits, group.limits)
        assertEquals(fixtures.counterpartyKey, group.counterparty)
        val entry = sut.entries.value.single()
        assertEquals(group.id, entry.id)
        assertEquals(fixtures.limits, entry.limits)
        assertEquals(PaykitAllowance.Status.AWAITING_ANSWER, entry.status(fixtures.now))
    }

    @Test
    fun `propose fails when the contact link is not up`() = test {
        whenever(sdk.linkedPeers())
            .thenReturn(listOf(linkedPeer(fixtures.counterpartyKey, LinkedPeerState.LINKING)))
        sut.activate(identity)

        val result = sut.propose(fixtures.counterpartyKey, fixtures.limits)

        assertIs<PaykitAllowanceError.ContactNotLinked>(result.exceptionOrNull())
        verify(sdk, never()).proposeAllowance(any(), any(), any())
        assertTrue(localState.groups.isEmpty())
    }

    @Test
    fun `an allowance stays one grant for the identity when the contact adds another app later`() = test {
        // The grant is bound to the contact's identity, so one that links an app later is covered without a proposal.
        records = listOf(fixtures.record(allowanceId = ALLOWANCE_ID))
        localState = PaykitAllowanceLocalState(groups = listOf(group(ALLOWANCE_ID)))
        whenever(sdk.linkedPeers()).thenReturn(listOf(linkedPeer(fixtures.counterpartyKey)))
        sut.activate(identity)

        sut.refresh()

        verify(sdk, never()).proposeAllowance(any(), any(), any())
        assertTrue(sut.coversRequest(fixtures.paymentRequest()))
        assertEquals(listOf(ALLOWANCE_ID), sut.entries.value.single().allowances.map { it.allowanceId })
    }

    @Test
    fun `received ask is presented once and accepting answers it`() = test {
        val proposalRecord = receivedAsk()
        records = listOf(proposalRecord)
        whenever(sdk.acceptAllowance(any(), any(), any(), any())).doSuspendableAnswer {
            it.getArgument<suspend () -> Unit>(3).invoke()
            proposalRecord
        }
        sut.activate(identity)

        val proposal = checkNotNull(sut.proposalForPresentation())
        assertEquals(entryKey, proposal.id)
        sut.markProposalPresented(proposal.id)
        assertNull(sut.proposalForPresentation())
        assertEquals(setOf(entryKey), localState.presentedProposalIds)

        assertTrue(sut.accept(proposal.id).isSuccess)

        verify(sdk).acceptAllowance(eq(fixtures.counterpartyKey), eq(ALLOWANCE_ID), eq(1uL), any())
        verify(sdk).processOutboundPrivateMessages(fixtures.counterpartyKey)
    }

    @Test
    fun `same identity activation keeps a queued manual acceptance valid`() = test {
        records = listOf(receivedAsk())
        val waiting = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var accepted = 0
        whenever(sdk.acceptAllowance(any(), any(), any(), any())).doSuspendableAnswer {
            waiting.complete(Unit)
            release.await()
            it.getArgument<suspend () -> Unit>(3).invoke()
            accepted += 1
            records.single()
        }
        sut.activate(identity)
        val accepting = async { sut.accept(entryKey) }
        waiting.await()

        sut.activate(identity)
        release.complete(Unit)

        assertTrue(accepting.await().isSuccess)
        assertEquals(1, accepted)
        verify(sdk, times(1)).acceptAllowance(any(), any(), any(), any())
        verify(sdk).processOutboundPrivateMessages(fixtures.counterpartyKey)
    }

    @Test
    fun `same identity activation keeps a queued offer acceptance valid`() = test {
        records = listOf(receivedProposal())
        val waiting = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var accepted = 0
        whenever(sdk.acceptAllowance(any(), any(), any(), any())).doSuspendableAnswer {
            waiting.complete(Unit)
            release.await()
            it.getArgument<suspend () -> Unit>(3).invoke()
            accepted += 1
            records.single()
        }
        sut.activate(identity)
        val accepting = async { sut.acceptOffersFromAllowers() }
        waiting.await()

        sut.activate(identity)
        release.complete(Unit)

        assertEquals(listOf(fixtures.counterpartyKey), accepting.await().map { it.counterparty })
        assertEquals(1, accepted)
        verify(sdk, times(1)).acceptAllowance(any(), any(), any(), any())
        verify(sdk).processOutboundPrivateMessages(fixtures.counterpartyKey)
    }

    @Test
    fun `paused repository does not accept a queued offer`() = test {
        for (reactivate in listOf(false, true)) {
            records = listOf(receivedProposal())
            val waiting = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var accepted = 0
            whenever(sdk.acceptAllowance(any(), any(), any(), any())).doSuspendableAnswer {
                waiting.complete(Unit)
                release.await()
                it.getArgument<suspend () -> Unit>(3).invoke()
                accepted += 1
                records.single()
            }
            sut.activate(identity)
            val accepting = async { sut.acceptOffersFromAllowers() }
            waiting.await()

            sut.pause(identity)
            assertTrue(sut.entries.value.isEmpty())
            if (reactivate) sut.activate(identity)
            release.complete(Unit)
            assertTrue(accepting.await().isEmpty())

            assertEquals(0, accepted, "A queued offer stays unanswered while allowances are disabled")
        }
    }

    @Test
    fun `offer from the allower is accepted without the review sheet and not announced twice`() = test {
        // The proposer took the allower role, so this wallet is the allowee.
        val offer = receivedProposal()
        records = listOf(offer)
        whenever(sdk.acceptAllowance(any(), any(), any(), any())).doSuspendableAnswer {
            it.getArgument<suspend () -> Unit>(3).invoke()
            records = listOf(fixtures.record(localRole = AllowanceLocalRole.ALLOWEE, proposedByMe = false))
            records.single()
        }
        sut.activate(identity)
        assertNull(sut.proposalForPresentation(), "An offer from the allower never opens the review sheet")

        val accepted = sut.acceptOffersFromAllowers()

        assertEquals(listOf(fixtures.counterpartyKey), accepted.map { it.counterparty })
        verify(sdk).acceptAllowance(eq(fixtures.counterpartyKey), eq(ALLOWANCE_ID), eq(1uL), any())
        verify(sdk).processOutboundPrivateMessages(fixtures.counterpartyKey)
        val entry = sut.entries.value.single()
        assertEquals(PaykitAllowance.Status.ACTIVE, entry.status(fixtures.now))
        assertEquals(PaykitAllowance.Role.ALLOWEE, entry.role)
        assertTrue(entry.canEnd, "The allowee can still end it")
        assertNull(sut.proposalForPresentation())

        sut.markOffersAnnounced(accepted)
        assertTrue(sut.acceptOffersFromAllowers().isEmpty(), "An accepted offer is not accepted or announced twice")
        verify(sdk, times(1)).acceptAllowance(any(), any(), any(), any())
    }

    @Test
    fun `failed offer accept stays unanswered and is retried and announced once on the next refresh`() = test {
        records = listOf(receivedProposal())
        whenever(sdk.acceptAllowance(any(), any(), any(), any())).thenThrow(RuntimeException("offline"))
        sut.activate(identity)

        assertTrue(sut.acceptOffersFromAllowers().isEmpty(), "A failed accept is not announced")
        assertEquals(PaykitAllowance.Status.AWAITING_MY_ANSWER, sut.entries.value.single().status(fixtures.now))
        assertNull(sut.proposalForPresentation(), "A failed offer still never opens the review sheet")

        acceptFlipsRecordToActive()
        val accepted = sut.acceptOffersFromAllowers()
        assertEquals(listOf(fixtures.counterpartyKey), accepted.map { it.counterparty })
        sut.markOffersAnnounced(accepted)
        assertTrue(sut.acceptOffersFromAllowers().isEmpty())
        verify(sdk, times(2)).acceptAllowance(any(), any(), any(), any())
    }

    @Test
    fun `offers are neither accepted nor announced while the session cannot announce or continue`() = test {
        records = listOf(receivedProposal())
        acceptFlipsRecordToActive()
        sut.activate(identity)

        assertTrue(sut.acceptOffersFromAllowers(canAnnounce = { false }).isEmpty())
        assertTrue(sut.acceptOffersFromAllowers(canContinue = { false }).isEmpty())

        verify(sdk, never()).acceptAllowance(any(), any(), any(), any())
    }

    @Test
    fun `offer accepted as the app backgrounds is still announced and no further offer is accepted`() = test {
        val secondOffer = fixtures.record(
            allowanceId = "Y",
            counterparty = fixtures.otherCounterpartyKey,
            localRole = AllowanceLocalRole.ALLOWEE,
            state = AllowanceLifecycleState.PROPOSED,
            proposedByMe = false,
        )
        records = listOf(receivedProposal(), secondOffer)
        var isActive = true
        whenever(sdk.acceptAllowance(any(), any(), any(), any())).doSuspendableAnswer {
            it.getArgument<suspend () -> Unit>(3).invoke()
            records = listOf(fixtures.record(localRole = AllowanceLocalRole.ALLOWEE, proposedByMe = false), secondOffer)
            isActive = false
            records.first()
        }
        sut.activate(identity)

        val announced = sut.acceptOffersFromAllowers(canContinue = { isActive })

        assertEquals(1, announced.size, "An offer already accepted is announced, since it is never announced later")
        verify(sdk, times(1)).acceptAllowance(any(), any(), any(), any())
    }

    @Test
    fun `offer whose accept committed as its refresh was cancelled is announced once on the next refresh`() = test {
        records = listOf(receivedProposal())
        whenever(sdk.acceptAllowance(any(), any(), any(), any())).doSuspendableAnswer {
            it.getArgument<suspend () -> Unit>(3).invoke()
            records = listOf(fixtures.record(localRole = AllowanceLocalRole.ALLOWEE, proposedByMe = false))
            throw CancellationException("The app left the foreground")
        }
        sut.activate(identity)

        assertFailsWith<CancellationException> { sut.acceptOffersFromAllowers() }
        sut.refresh()

        val unannounced = sut.acceptOffersFromAllowers()
        assertEquals(listOf(fixtures.counterpartyKey), unannounced.map { it.counterparty })
        assertEquals(unannounced, sut.offersToAnnounce.value, "It waits for the app to announce it")
        assertTrue(sut.acceptOffersFromAllowers().isEmpty(), "An overlapping refresh never adds it twice")
        sut.markOffersAnnounced(unannounced)
        assertTrue(sut.offersToAnnounce.value.isEmpty())
        assertTrue(localState.acceptingOfferIds.isEmpty(), "Its mark is cleared with it")
        assertTrue(sut.acceptOffersFromAllowers().isEmpty())
        assertTrue(sut.acceptOffersFromAllowers().isEmpty(), "It is announced once")
        assertTrue(localState.acceptingOfferIds.isEmpty())
        verify(sdk, times(1)).acceptAllowance(any(), any(), any(), any())
    }

    @Test
    fun `a refresh while an announced offer's mark is cleared never queues it again`() = test {
        records = listOf(receivedProposal())
        acceptFlipsRecordToActive()
        sut.activate(identity)
        val announced = sut.acceptOffersFromAllowers()
        var duringClear: List<PaykitAllowanceEntry>? = null
        var clearing = false
        whenever(executor.updateLocalState(any(), any())).doSuspendableAnswer {
            val change = it.getArgument<(PaykitAllowanceLocalState) -> PaykitAllowanceLocalState>(1)
            if (!clearing) {
                clearing = true
                duringClear = sut.acceptOffersFromAllowers()
            }
            localState = change(localState)
            localState
        }

        sut.markOffersAnnounced(announced)

        assertEquals(emptyList(), duringClear)
        assertTrue(sut.offersToAnnounce.value.isEmpty())
    }

    @Test
    fun `an announced offer whose cleared mark could not be saved is not announced again`() = test {
        records = listOf(receivedProposal())
        acceptFlipsRecordToActive()
        sut.activate(identity)
        val announced = sut.acceptOffersFromAllowers()
        assertEquals(listOf(fixtures.counterpartyKey), announced.map { it.counterparty })
        // updateLocalState logs a failed save and returns the changed state without storing it.
        whenever(executor.updateLocalState(any(), any())).doSuspendableAnswer {
            val change = it.getArgument<(PaykitAllowanceLocalState) -> PaykitAllowanceLocalState>(1)
            change(localState)
        }

        sut.markOffersAnnounced(announced)

        assertTrue(sut.acceptOffersFromAllowers().isEmpty(), "An offer already announced is not announced again")
    }

    @Test
    fun `offer is not accepted while its mark cannot be saved`() = test {
        records = listOf(receivedProposal())
        acceptFlipsRecordToActive()
        sut.activate(identity)
        failDurableSave = true

        assertTrue(sut.acceptOffersFromAllowers().isEmpty())

        verify(sdk, never()).acceptAllowance(any(), any(), any(), any())
    }

    @Test
    fun `offer accepted while the profile is being deleted is not announced`() = test {
        records = listOf(receivedProposal())
        acceptFlipsRecordToActive()
        sut.activate(identity)

        var checks = 0
        val announced = sut.acceptOffersFromAllowers(canAnnounce = { ++checks == 1 })

        assertTrue(announced.isEmpty(), "An accept that outlived its session is not announced")
        verify(sdk).acceptAllowance(eq(fixtures.counterpartyKey), eq(ALLOWANCE_ID), eq(1uL), any())
    }

    @Test
    fun `offer accept never answers another contact's ask under the same allowance id`() = test {
        val secondAllower = "pubky" + "a".repeat(52)
        val asker = "pubky" + "m".repeat(52)
        val offerX = fixtures.record(
            allowanceId = "X",
            localRole = AllowanceLocalRole.ALLOWEE,
            state = AllowanceLifecycleState.PROPOSED,
            proposedByMe = false,
        )
        records = listOf(
            fixtures.record(
                allowanceId = "Y",
                counterparty = secondAllower,
                localRole = AllowanceLocalRole.ALLOWEE,
                state = AllowanceLifecycleState.PROPOSED,
                proposedByMe = false,
            ),
            offerX,
        )
        whenever(sdk.acceptAllowance(any(), any(), any(), any())).doSuspendableAnswer {
            it.getArgument<suspend () -> Unit>(3).invoke()
            if (it.getArgument<String>(1) == "Y") {
                records = listOf(
                    fixtures.record(
                        allowanceId = "Y",
                        counterparty = secondAllower,
                        localRole = AllowanceLocalRole.ALLOWEE,
                        proposedByMe = false,
                    ),
                    offerX,
                    fixtures.record(
                        allowanceId = "X",
                        counterparty = asker,
                        localRole = AllowanceLocalRole.ALLOWER,
                        state = AllowanceLifecycleState.PROPOSED,
                        proposedByMe = false,
                    ),
                )
            }
            records.first()
        }
        sut.activate(identity)

        sut.acceptOffersFromAllowers()

        verify(sdk).acceptAllowance(eq(fixtures.counterpartyKey), eq("X"), any(), any())
        verify(sdk, never()).acceptAllowance(eq(asker), eq("X"), any(), any())
    }

    @Test
    fun `offer accepted after the identity changed is not announced`() = test {
        records = listOf(receivedProposal())
        whenever(sdk.acceptAllowance(any(), any(), any(), any())).doSuspendableAnswer {
            it.getArgument<suspend () -> Unit>(3).invoke()
            sut.deactivate()
            records.single()
        }
        sut.activate(identity)

        assertTrue(sut.acceptOffersFromAllowers().isEmpty())
        verify(sdk).acceptAllowance(eq(fixtures.counterpartyKey), eq(ALLOWANCE_ID), eq(1uL), any())
    }

    @Test
    fun `ask from the allowee is left for the review sheet`() = test {
        // The proposer took the allowee role, so this wallet is the allower and pays: the user decides.
        records = listOf(receivedAsk())
        sut.activate(identity)

        assertTrue(sut.acceptOffersFromAllowers().isEmpty())

        verify(sdk, never()).acceptAllowance(any(), any(), any(), any())
        assertEquals(entryKey, sut.proposalForPresentation()?.id)
        assertEquals(PaykitAllowance.Status.AWAITING_MY_ANSWER, sut.entries.value.single().status(fixtures.now))
    }

    @Test
    fun `proposal sent or already answered is never accepted`() = test {
        records = listOf(
            fixtures.record(allowanceId = "sent", state = AllowanceLifecycleState.PROPOSED, proposedByMe = true),
            fixtures.record(
                allowanceId = "declined",
                localRole = AllowanceLocalRole.ALLOWEE,
                state = AllowanceLifecycleState.REJECTED,
                proposedByMe = false,
            ),
            fixtures.record(
                allowanceId = "ended",
                localRole = AllowanceLocalRole.ALLOWEE,
                state = AllowanceLifecycleState.ENDED,
                proposedByMe = false,
            ),
            fixtures.record(
                allowanceId = "active",
                localRole = AllowanceLocalRole.ALLOWEE,
                state = AllowanceLifecycleState.ACCEPTED,
                proposedByMe = false,
            ),
        )
        sut.activate(identity)

        assertTrue(sut.acceptOffersFromAllowers().isEmpty())

        verify(sdk, never()).acceptAllowance(any(), any(), any(), any())
    }

    @Test
    fun `offers are not accepted without an identity`() = test {
        records = listOf(receivedProposal())

        assertTrue(sut.acceptOffersFromAllowers().isEmpty())

        verify(sdk, never()).acceptAllowance(any(), any(), any(), any())
    }

    @Test
    fun `accepting a proposal never answers another contact's proposal with the same id`() = test {
        val offer = receivedProposal()
        val ask = fixtures.record(
            counterparty = fixtures.otherCounterpartyKey,
            localRole = AllowanceLocalRole.ALLOWER,
            state = AllowanceLifecycleState.PROPOSED,
            proposedByMe = false,
            lastEventAt = "2026-09-01T10:00:00Z",
        )
        records = listOf(offer, ask)
        whenever(sdk.acceptAllowance(any(), any(), any(), any())).doSuspendableAnswer {
            it.getArgument<suspend () -> Unit>(3).invoke()
            ask
        }
        sut.activate(identity)

        // The offer is accepted automatically, so the sheet presents the other contact's ask.
        val presented = checkNotNull(sut.proposalForPresentation())
        assertEquals(PaykitAllowance.Role.ALLOWER, presented.role)
        assertEquals(fixtures.otherCounterpartyKey, presented.counterparty)
        assertTrue(sut.accept(presented.id).isSuccess)

        verify(sdk).acceptAllowance(eq(fixtures.otherCounterpartyKey), eq(ALLOWANCE_ID), eq(1uL), any())
        verify(sdk, never()).acceptAllowance(eq(fixtures.counterpartyKey), any(), any(), any())
    }

    @Test
    fun `received proposal to pay without per-payment or monthly limits is never presented or accepted`() = test {
        val expiryOnly = fixtures.record(
            localRole = AllowanceLocalRole.ALLOWER,
            state = AllowanceLifecycleState.PROPOSED,
            proposedByMe = false,
            terms = fixtures.terms(perPaymentMaximum = null, monthlyLimit = null, expiresAt = "2027-09-24T12:00:00Z"),
        )
        records = listOf(expiryOnly)
        whenever(sdk.acceptAllowance(any(), any(), any(), any())).doSuspendableAnswer {
            it.getArgument<suspend () -> Unit>(3).invoke()
            expiryOnly
        }
        sut.activate(identity)

        assertNull(sut.proposalForPresentation())
        assertTrue(sut.accept(entryKey).isFailure)
        verify(sdk, never()).acceptAllowance(any(), any(), any(), any())
    }

    @Test
    fun `received proposal whose per-payment limit cannot be read is never presented`() = test {
        val dust = fixtures.record(
            localRole = AllowanceLocalRole.ALLOWER,
            state = AllowanceLifecycleState.PROPOSED,
            proposedByMe = false,
            terms = fixtures.terms(perPaymentMaximum = "0.000000001"),
        )
        records = listOf(dust)
        sut.activate(identity)

        assertNull(sut.proposalForPresentation())
        assertTrue(sut.accept(entryKey).isFailure)
    }

    @Test
    fun `answering fails when nothing in the entry awaits an answer`() = test {
        records = listOf(fixtures.record())
        sut.activate(identity)

        assertIs<PaykitAllowanceError.Unavailable>(sut.reject(entryKey).exceptionOrNull())
        assertIs<PaykitAllowanceError.Unavailable>(sut.accept("missing").exceptionOrNull())
        verify(sdk, never()).rejectAllowance(any(), any())
    }

    @Test
    fun `ending an entry ends its allowance and sends the end right away`() = test {
        records = listOf(fixtures.record(allowanceId = ALLOWANCE_ID))
        localState = PaykitAllowanceLocalState(groups = listOf(group(ALLOWANCE_ID)))
        whenever(sdk.endAllowance(any(), any())).thenReturn(records.last())
        sut.activate(identity)

        assertTrue(sut.end("group-1").isSuccess)

        verify(sdk).endAllowance(fixtures.counterpartyKey, ALLOWANCE_ID)
        verify(sdk).processOutboundPrivateMessages(fixtures.counterpartyKey)
    }

    // endregion

    // region Automatic payments

    @Test
    fun `a coverage update holds until it is released once`() = test {
        val first = sut.beginCoverageUpdate()
        val second = sut.beginCoverageUpdate()
        assertTrue(sut.isUpdating)

        first()
        first()
        assertTrue(sut.isUpdating)

        second()
        assertFalse(sut.isUpdating)
    }

    @Test
    fun `only a contact this wallet grants an allowance to may be covered`() = test {
        records = listOf(fixtures.record(state = AllowanceLifecycleState.PROPOSED))
        sut.activate(identity)

        assertTrue(sut.mayCover(fixtures.paymentRequest()))
        assertFalse(sut.mayCover(fixtures.paymentRequest(counterparty = fixtures.otherCounterpartyKey)))
        assertFalse(sut.isUpdating)
    }

    @Test
    fun `an allowance that can no longer pay never holds a request back`() = test {
        records = listOf(fixtures.record(state = AllowanceLifecycleState.ENDED))
        sut.activate(identity)
        assertFalse(sut.mayCover(fixtures.paymentRequest()))

        records = listOf(fixtures.record())
        sut.refresh()
        assertTrue(sut.mayCover(fixtures.paymentRequest()))
    }

    @Test
    fun `a request above the limits is never held back while channels reconnect`() = test {
        records = listOf(fixtures.record())
        sut.activate(identity)
        val above = fixtures.paymentRequest(id = "above", amountSats = 5_001uL)
        val within = fixtures.paymentRequest(id = "within")
        whenever(executor.classifyAboveLimit(eq(above), any(), any())).thenReturn(true)
        whenever(executor.classifyAboveLimit(eq(within), any(), any())).thenReturn(false)

        assertTrue(sut.processIncomingRequests(listOf(above, within)))

        assertFalse(sut.isAutomaticallyHandling(above))
        assertTrue(sut.isAutomaticallyHandling(within))
        verify(executor, never()).autoPay(any(), any(), any())
    }

    @Test
    fun `a request this wallet already paid stays off the pending requests`() = test {
        nodeReady()
        records = listOf(fixtures.record())
        whenever(executor.autoPay(any(), any(), any())).thenReturn(PaykitAllowanceAutoPayResult.MANUAL)
        val request = fixtures.paymentRequest()
        val unpaid = fixtures.paymentRequest(id = "550e8400-e29b-41d4-a716-446655440002")
        localState = PaykitAllowanceLocalState(autoPaidRequestIds = setOf(request.id))
        sut.activate(identity)
        sut.processIncomingRequests(listOf(request, unpaid))

        assertFalse(sut.isAutomaticallyHandling(request))
        assertTrue(sut.keepsOffPending(request))
        assertFalse(sut.keepsOffPending(unpaid))
        assertTrue(sut.hasSentPayment(request))
        assertFalse(sut.hasSentPayment(unpaid))
    }

    @Test
    fun `every request of a pass stays hidden from its start`() = test {
        nodeReady()
        records = listOf(fixtures.record())
        whenever(executor.inFlightRequestIds).thenReturn(MutableStateFlow(emptySet()))
        val first = fixtures.paymentRequest()
        val second = fixtures.paymentRequest(id = "550e8400-e29b-41d4-a716-446655440002")
        val hiddenWhilePaying = mutableListOf<Set<PaykitPaymentRequestId>>()
        whenever(executor.autoPay(any(), any(), any())).doSuspendableAnswer {
            hiddenWhilePaying += sut.handlingRequestIds.first()
            PaykitAllowanceAutoPayResult.MANUAL
        }
        sut.activate(identity)

        sut.processIncomingRequests(listOf(first, second))

        assertEquals(setOf(first.id, second.id), hiddenWhilePaying.first())
        assertEquals(setOf(second.id), hiddenWhilePaying.last())
        assertEquals(emptySet(), sut.handlingRequestIds.first())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a started request is released with its record loaded, before the pass ends`() = test {
        nodeReady()
        records = listOf(fixtures.record())
        whenever(executor.inFlightRequestIds).thenReturn(MutableStateFlow(emptySet()))
        val first = fixtures.paymentRequest()
        val second = fixtures.paymentRequest(id = "550e8400-e29b-41d4-a716-446655440002")
        var firstWhileSecondPays: Pair<Boolean, Boolean>? = null
        whenever(executor.autoPay(any(), any(), any())).doSuspendableAnswer {
            val request = it.getArgument<PaykitPaymentRequest>(0)
            if (request.id == first.id) {
                localState = localState.copy(
                    journal = listOf(journalEntry("first", first, ALLOWANCE_ID, 1_000uL, Stage.SENT)),
                )
                PaykitAllowanceAutoPayResult.STARTED
            } else {
                firstWhileSecondPays = (first.id in sut.handlingRequestIds.first()) to sut.hasSentPayment(first)
                PaykitAllowanceAutoPayResult.MANUAL
            }
        }
        sut.activate(identity)
        // Each time the hidden set changes, the started request must already be hidden by its record once released.
        val shownOnRelease = mutableListOf<Boolean>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            sut.handlingRequestIds.collect { ids ->
                if (first.id !in ids) shownOnRelease += !sut.hasSentPayment(first)
            }
        }

        sut.processIncomingRequests(listOf(first, second))

        assertEquals(false to true, firstWhileSecondPays)
        assertTrue(sut.hasSentPayment(first))
        assertFalse(true in shownOnRelease.drop(1), "The request never shows between its release and its record")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a request the allowance waits on stays shown or hidden across polls`() = test {
        nodeReady()
        records = listOf(fixtures.record())
        whenever(executor.inFlightRequestIds).thenReturn(MutableStateFlow(emptySet()))
        whenever(executor.autoPay(any(), any(), any())).thenReturn(PaykitAllowanceAutoPayResult.DEFERRED)
        val request = fixtures.paymentRequest()
        sut.activate(identity)
        sut.processIncomingRequests(listOf(request))
        // Mirrors the bell filter in AppViewModel.pendingPaymentRequests.
        val hidden = mutableListOf<Boolean>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            sut.handlingRequestIds.collect { hidden += it.contains(request.id) || sut.hasSentPayment(request) }
        }

        sut.processIncomingRequests(listOf(request))

        assertEquals(1, hidden.distinct().size, "Hidden state of a deferred request across the next poll: $hidden")
    }

    @Test
    fun `a request deferred by a pass allowances were turned off during shows again`() = test {
        nodeReady()
        records = listOf(fixtures.record())
        whenever(executor.inFlightRequestIds).thenReturn(MutableStateFlow(emptySet()))
        val resolving = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(executor.autoPay(any(), any(), any())).doSuspendableAnswer {
            resolving.complete(Unit)
            release.await()
            PaykitAllowanceAutoPayResult.DEFERRED
        }
        val request = fixtures.paymentRequest()
        sut.activate(identity)
        val pass = async { sut.processIncomingRequests(listOf(request)) }
        resolving.await()

        sut.pause(identity)
        release.complete(Unit)
        pass.await()

        assertFalse(request.id in sut.handlingRequestIds.first(), "The unpaid request shows while allowances are off")
    }

    @Test
    fun `a deferred request shows again while it waits for the node`() = test {
        nodeReady()
        records = listOf(fixtures.record())
        whenever(executor.inFlightRequestIds).thenReturn(MutableStateFlow(emptySet()))
        whenever(executor.autoPay(any(), any(), any())).thenReturn(PaykitAllowanceAutoPayResult.DEFERRED)
        val request = fixtures.paymentRequest()
        sut.activate(identity)
        sut.processIncomingRequests(listOf(request))
        assertTrue(request.id in sut.handlingRequestIds.first())

        lightningState.update { it.copy(nodeLifecycleState = NodeLifecycleState.Stopped) }
        sut.processIncomingRequests(listOf(request))

        assertFalse(request.id in sut.handlingRequestIds.first(), "A request waiting for the node stays in the bell")
    }

    @Test
    fun `a request whose automatic payment failed is the user's to pay`() = test {
        nodeReady()
        records = listOf(fixtures.record())
        val request = fixtures.paymentRequest()
        localState = PaykitAllowanceLocalState(
            journal = listOf(journalEntry("failed", request, ALLOWANCE_ID, 1_000uL, Stage.FAILED)),
        )
        sut.activate(identity)

        assertFalse(sut.isAutomaticallyHandling(request))
        assertFalse(sut.processIncomingRequests(listOf(request)))
        verify(executor, never()).autoPay(any(), any(), any())
    }

    @Test
    fun `only an automatic payment still with the node reads as paying automatically`() = test {
        val automatic = fixtures.paymentRequest()
        val manual = fixtures.paymentRequest(id = "550e8400-e29b-41d4-a716-446655440002")
        localState = PaykitAllowanceLocalState(
            journal = listOf(
                journalEntry("automatic", automatic, ALLOWANCE_ID, 1_000uL, Stage.SENT),
                journalEntry("manual", manual, null, 1_000uL, Stage.SENT, isAutomatic = false),
            ),
        )
        sut.activate(identity)

        assertTrue(sut.isPayingAutomatically(automatic))
        assertFalse(sut.isPayingAutomatically(manual))
        assertTrue(sut.hasSentPayment(manual))
    }

    @Test
    fun `a paid request stays hidden while allowances are off`() = test {
        val request = fixtures.paymentRequest()
        localState = PaykitAllowanceLocalState(autoPaidRequestIds = setOf(request.id))
        sut.activate(identity)

        sut.pause(identity)

        assertTrue(sut.hasSentPayment(request))
    }

    @Test
    fun `a request found manual moves the pending filter`() = test {
        nodeReady()
        records = listOf(fixtures.record())
        whenever(executor.autoPay(any(), any(), any())).thenReturn(PaykitAllowanceAutoPayResult.MANUAL)
        sut.activate(identity)
        val request = fixtures.paymentRequest()
        assertTrue(sut.keepsOffPending(request))
        val version = sut.pendingFilterVersion.value

        sut.processIncomingRequests(listOf(request))

        assertTrue(sut.pendingFilterVersion.value > version)
        assertFalse(sut.keepsOffPending(request))
    }

    @Test
    fun `an automatic payment leaving the wallet is backed up at once`() = test {
        whenever(backupRepo.persistWalletBackup()).thenReturn(Result.success(Unit))

        spendBackups.emit(Unit)

        verify(backupRepo).persistWalletBackup()
    }

    @Test
    fun `a slow activity update does not delay a spend backup`() = test {
        whenever(backupRepo.persistWalletBackup()).thenReturn(Result.success(Unit))
        val activityUpdate = CompletableDeferred<Unit>()
        whenever(activityRepo.setContact(any(), any(), any(), any())).doSuspendableAnswer {
            activityUpdate.await()
            Result.success(Unit)
        }
        emitPaid()

        spendBackups.emit(Unit)

        verify(backupRepo).persistWalletBackup()
        activityUpdate.complete(Unit)
    }

    @Test
    fun `covered request stays off the Send sheet until it is found manual`() = test {
        nodeReady()
        records = listOf(fixtures.record())
        whenever(executor.autoPay(any(), any(), any())).thenReturn(PaykitAllowanceAutoPayResult.MANUAL)
        sut.activate(identity)
        val request = fixtures.paymentRequest()

        assertTrue(sut.isAutomaticallyHandling(request))
        assertFalse(sut.isAutomaticallyHandling(fixtures.paymentRequest(counterparty = fixtures.otherCounterpartyKey)))

        assertFalse(sut.processIncomingRequests(listOf(request)))
        assertFalse(sut.isAutomaticallyHandling(request))
        assertFalse(sut.processIncomingRequests(listOf(request)))
        verify(executor, times(1)).autoPay(any(), any(), any())

        records = listOf(fixtures.record(), fixtures.record(allowanceId = SECOND_ALLOWANCE_ID))
        sut.refresh()
        sut.processIncomingRequests(listOf(request))
        verify(executor, times(2)).autoPay(any(), any(), any())
    }

    @Test
    fun `request being paid stays off the Send sheet`() = test {
        sut.activate(identity)
        val request = fixtures.paymentRequest()
        whenever(executor.isHandling(request.id)).thenReturn(true)

        assertTrue(sut.isAutomaticallyHandling(request))
    }

    @Test
    fun `started payment is reported and refreshes the allowances`() = test {
        nodeReady()
        records = listOf(fixtures.record())
        sut.activate(identity)
        val uncovered = fixtures.paymentRequest(id = "other", counterparty = fixtures.otherCounterpartyKey)

        val handled = sut.processIncomingRequests(listOf(fixtures.paymentRequest(), uncovered))

        assertTrue(handled)
        verify(executor).autoPay(eq(fixtures.paymentRequest()), eq(sut.entries.value.single().allowances), eq(identity))
        verify(executor, never()).autoPay(eq(uncovered), any(), any())
        verify(sdk, times(2)).listAllowances(any())
    }

    @Test
    fun `covered request waits while the node's channels reconnect`() = test {
        records = listOf(fixtures.record())
        sut.activate(identity)
        val reconnecting = mock<ChannelDetails> { on { isUsable } doReturn false }
        lightningState.update {
            it.copy(nodeLifecycleState = NodeLifecycleState.Running, channels = persistentListOf(reconnecting))
        }
        val request = fixtures.paymentRequest()

        assertFalse(sut.processIncomingRequests(listOf(request)))
        assertTrue(sut.isAutomaticallyHandling(request))
        verify(executor, never()).autoPay(any(), any(), any())
    }

    @Test
    fun `covered request Spark can pay is paid while the node is stopped`() = test {
        records = listOf(fixtures.record())
        sut.activate(identity)
        whenever(lightningRepo.canSendWithSpark(1_000uL)).thenReturn(true)
        val request = fixtures.paymentRequest()

        sut.processIncomingRequests(listOf(request))

        verify(executor).autoPay(eq(request), any(), eq(identity))
    }

    @Test
    fun `covered request Spark can pay is paid while no channel is usable`() = test {
        records = listOf(fixtures.record())
        sut.activate(identity)
        val reconnecting = mock<ChannelDetails> { on { isUsable } doReturn false }
        lightningState.update {
            it.copy(nodeLifecycleState = NodeLifecycleState.Running, channels = persistentListOf(reconnecting))
        }
        whenever(lightningRepo.canSendWithSpark(1_000uL)).thenReturn(true)
        val request = fixtures.paymentRequest()

        sut.processIncomingRequests(listOf(request))

        verify(executor).autoPay(eq(request), any(), eq(identity))
    }

    @Test
    fun `nothing is processed without an identity`() = test {
        assertFalse(sut.processIncomingRequests(listOf(fixtures.paymentRequest())))
        verify(executor, never()).autoPay(any(), any(), any())
    }

    // endregion

    // region Events

    @Test
    fun `node payment events settle allowance attempts`() = test {
        emitNodeEvent(
            Event.PaymentSuccessful(
                paymentId = "payment-id",
                paymentHash = PAYMENT_HASH,
                paymentPreimage = "00".repeat(32),
                feePaidMsat = 10uL,
            ),
        )
        emitNodeEvent(
            Event.PaymentFailed(
                paymentId = PAYMENT_HASH,
                paymentHash = null,
                reason = PaymentFailureReason.RETRIES_EXHAUSTED,
            ),
        )

        verify(executor).lightningPaymentSettled(PAYMENT_HASH, true)
        verify(executor).lightningPaymentSettled(PAYMENT_HASH, false)
    }

    @Test
    fun `an event of a wiped wallet never settles an attempt of the next one`() = test {
        val wiped = walletSessions.current
        walletSessions.end()
        walletSessions.open()

        nodeEvents.emit(NodeEventUpdate(Event.PaymentFailed(PAYMENT_HASH, null, null), wiped))

        verify(executor, never()).lightningPaymentSettled(any(), any())
    }

    private suspend fun emitPaid() = executorEvents.emit(
        PaykitAllowanceEvent.PaidAutomatically(fixtures.counterpartyKey, 1_000uL, TXID) to walletSessions.current,
    )

    private suspend fun emitNodeEvent(event: Event) = nodeEvents.emit(NodeEventUpdate(event, walletSessions.current))

    @Test
    fun `automatic payment is attributed to the contact's activity`() = test {
        records = listOf(fixtures.record())
        sut.activate(identity)
        localState = PaykitAllowanceLocalState(autoPaidSatsByAllowance = mapOf(entryKey to 1_000uL))

        emitPaid()

        verify(activityRepo).setContact(eq(fixtures.counterpartyKey), eq(TXID), any(), any())
        assertEquals(mapOf(entryKey to 1_000uL), sut.autoPaidSats.value)
    }

    @Test
    fun `running node recovers attempts left open for it`() = test {
        sut.activate(identity)
        whenever(executor.activeIdentity).thenReturn(identity)
        clearInvocations(executor)

        nodeReady()

        verify(executor).recover(identity)
    }

    @Test
    fun `running node settles open lightning attempts`() = test {
        lightningState.update { it.copy(nodeLifecycleState = NodeLifecycleState.Running) }

        verify(executor).settleOpenLightningAttempts()
    }

    @Test
    fun `spark syncing settles attempts left open while it could not list payments`() = test {
        sut.activate(identity)
        whenever(executor.activeIdentity).thenReturn(identity)
        clearInvocations(executor)

        isSparkSynced.value = true

        verify(executor).recover(identity)
        verify(executor).settleOpenLightningAttempts()
    }

    // endregion

    // region Helpers

    private fun nodeReady() = lightningState.update { it.copy(nodeLifecycleState = NodeLifecycleState.Running) }

    private fun group(vararg allowanceIds: String) = PaykitAllowanceLocalState.Group(
        id = "group-1",
        counterparty = fixtures.counterpartyKey,
        limits = fixtures.limits,
        allowanceIds = allowanceIds.toList(),
        createdAtMillis = fixtures.now.toEpochMilliseconds(),
    )

    private fun acceptFlipsRecordToActive() {
        whenever { sdk.acceptAllowance(any(), any(), any(), any()) }.doSuspendableAnswer {
            it.getArgument<suspend () -> Unit>(3).invoke()
            records = listOf(fixtures.record(localRole = AllowanceLocalRole.ALLOWEE, proposedByMe = false))
            records.single()
        }
    }

    private fun receivedProposal() = fixtures.record(
        localRole = AllowanceLocalRole.ALLOWEE,
        state = AllowanceLifecycleState.PROPOSED,
        proposedByMe = false,
    )

    private fun receivedAsk() = fixtures.record(
        localRole = AllowanceLocalRole.ALLOWER,
        state = AllowanceLifecycleState.PROPOSED,
        proposedByMe = false,
    )

    @Suppress("LongParameterList")
    private fun journalEntry(
        attemptId: String,
        request: PaykitPaymentRequest,
        allowanceId: String?,
        amountSats: ULong,
        stage: Stage,
        isAutomatic: Boolean = true,
    ) = PaykitAllowanceLocalState.JournalEntry(
        attemptId = attemptId,
        isAutomatic = isAutomatic,
        requestId = request.id,
        allowanceId = allowanceId,
        amountSats = amountSats,
        paymentEndpointIdentifier = fixtures.lightningIdentifier,
        stage = stage,
        createdAtMillis = fixtures.now.toEpochMilliseconds(),
    )

    private fun linkedPeer(
        publicKey: String,
        state: LinkedPeerState = LinkedPeerState.LINKED,
    ) = LinkedPeerRecord(
        counterparty = publicKey,
        state = state,
        lastSyncAt = null,
        lastPrivateReceiveAt = null,
        failureCount = 0u,
        localRecoveryAttemptId = null,
        localRecoveryMarkerCreatedAt = null,
        localRecoveryMarkerLastError = null,
        remoteRecoveryAttemptId = null,
        remoteRecoveryMarkerObservedAt = null,
    )

    // endregion
}
