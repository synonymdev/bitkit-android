package to.bitkit.repositories

import com.synonym.paykit.AccountingAmount
import com.synonym.paykit.AllowanceAccountingHistory
import com.synonym.paykit.AllowanceAccountingState
import com.synonym.paykit.AllowanceAmountRange
import com.synonym.paykit.AllowanceHistoryStatus
import com.synonym.paykit.AllowanceLifecycleState
import com.synonym.paykit.AllowanceLocalRole
import com.synonym.paykit.AllowancePeriod
import com.synonym.paykit.AllowancePeriodLimit
import com.synonym.paykit.AllowanceRecord
import com.synonym.paykit.AllowanceTerms
import com.synonym.paykit.PaymentAccountingScope
import com.synonym.paykit.PaymentAttemptRecord
import com.synonym.paykit.PaymentDisposition
import com.synonym.paykit.PaymentExecutionMode
import com.synonym.paykit.PaymentExecutionStatus
import com.synonym.paykit.PaymentOccurrenceKey
import com.synonym.paykit.PaymentOccurrenceRecord
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import to.bitkit.data.keychain.Keychain
import to.bitkit.models.Network
import to.bitkit.models.PaykitAmount
import to.bitkit.models.PaykitAsset
import to.bitkit.test.BaseUnitTest
import to.bitkit.utils.SubscriptionClockOffset
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class PaykitAllowanceTest : BaseUnitTest() {
    private val fixtures = PaykitAllowanceFixtures

    // region Records

    @Test
    fun `only a received proposal from the allower is an offer`() {
        val fromAllower = fixtures.allowance(
            role = PaykitAllowance.Role.ALLOWEE,
            state = AllowanceLifecycleState.PROPOSED,
            isProposedByMe = false,
        )
        assertTrue(fromAllower.isOfferFromAllower)
        assertTrue(fromAllower.isAnswerable)

        val fromAllowee = fixtures.allowance(
            role = PaykitAllowance.Role.ALLOWER,
            state = AllowanceLifecycleState.PROPOSED,
            isProposedByMe = false,
        )
        assertFalse(fromAllowee.isOfferFromAllower)
        assertTrue(fromAllowee.isAnswerable)

        for (role in PaykitAllowance.Role.entries) {
            val sent = fixtures.allowance(role = role, state = AllowanceLifecycleState.PROPOSED, isProposedByMe = true)
            assertFalse(sent.isOfferFromAllower)
        }
        val answered = fixtures.allowance(
            role = PaykitAllowance.Role.ALLOWEE,
            state = AllowanceLifecycleState.ACCEPTED,
            isProposedByMe = false,
        )
        assertFalse(answered.isOfferFromAllower)
    }

    @Test
    fun `record reads back sats, anchor, role and allowlist`() {
        val allowlist = listOf(fixtures.lightningIdentifier, fixtures.onchainIdentifier)
        val record = fixtures.record(
            state = AllowanceLifecycleState.PROPOSED,
            terms = fixtures.terms(allowedPaymentEndpointIdentifiers = allowlist),
            proposedByMe = true,
        )

        val allowance = checkNotNull(PaykitAllowance.from(record))

        assertEquals(fixtures.counterpartyKey, allowance.counterparty)
        assertEquals(PaykitAllowanceFixtures.ALLOWANCE_ID, allowance.allowanceId)
        assertEquals(PaykitAllowance.Role.ALLOWER, allowance.role)
        assertTrue(allowance.isAllower)
        assertTrue(allowance.isProposedByMe)
        assertEquals(AllowanceLifecycleState.PROPOSED, allowance.lifecycleState)
        assertEquals(5_000uL, allowance.perPaymentMaxSats)
        assertEquals(50_000uL, allowance.monthlyLimitSats)
        assertEquals(fixtures.septemberAnchor, allowance.monthlyAnchor)
        assertNull(allowance.activeFrom)
        assertNull(allowance.expiresAt)
        assertEquals(allowlist, allowance.allowedPaymentEndpointIdentifiers)
        assertEquals(Instant.parse("2026-09-02T10:00:00Z"), allowance.lastEventAt)

        val received = checkNotNull(
            PaykitAllowance.from(
                fixtures.record(
                    localRole = AllowanceLocalRole.ALLOWEE,
                    state = AllowanceLifecycleState.PROPOSED,
                    proposedByMe = false,
                ),
            ),
        )
        assertEquals(PaykitAllowance.Role.ALLOWEE, received.role)
        assertFalse(received.isAllower)
        assertFalse(received.isProposedByMe)
        assertTrue(received.isAnswerable)
    }

    @Test
    fun `terms with only a per-payment cap and one monthly amount limit are checked by this wallet`() {
        val allowance = checkNotNull(PaykitAllowance.from(fixtures.record()))

        assertFalse(allowance.hasUncheckedLimits)
    }

    @Test
    fun `terms with a lifetime, count or other period limit are flagged unchecked`() {
        val unchecked = listOf(
            fixtures.terms(lifetimeAmountLimit = "0.001"),
            fixtures.terms(monthlyPaymentCountLimit = 3uL),
            fixtures.terms(otherPeriodLimits = listOf(fixtures.periodLimit("0.0001", unit = "week"))),
            fixtures.terms(otherPeriodLimits = listOf(fixtures.periodLimit("0.0002"))),
            fixtures.terms(otherPeriodLimits = listOf(fixtures.periodLimit(null, paymentCountLimit = 5uL))),
        )

        for (terms in unchecked) {
            val allowance = checkNotNull(PaykitAllowance.from(fixtures.record(terms = terms)))
            assertTrue(allowance.hasUncheckedLimits)
            assertEquals(5_000uL, allowance.perPaymentMaxSats)
            assertEquals(50_000uL, allowance.monthlyLimitSats)
        }
    }

    @Test
    fun `record without usable role, terms or asset is skipped`() {
        assertNull(PaykitAllowance.from(fixtures.record(localRole = null)))
        assertNull(PaykitAllowance.from(fixtures.record(localRole = AllowanceLocalRole.UNKNOWN)))
        assertNull(PaykitAllowance.from(fixtures.record(terms = null)))
        assertNull(PaykitAllowance.from(fixtures.record(terms = fixtures.terms(asset = "usd"))))
    }

    @Test
    fun `status maps every lifecycle state`() {
        fun status(
            state: AllowanceLifecycleState,
            proposedByMe: Boolean = true,
            terms: AllowanceTerms = fixtures.terms(),
            now: Instant = fixtures.now,
        ): PaykitAllowance.Status {
            val record = fixtures.record(state = state, terms = terms, proposedByMe = proposedByMe)
            return checkNotNull(PaykitAllowance.from(record)).status(now)
        }

        assertEquals(PaykitAllowance.Status.AWAITING_ANSWER, status(AllowanceLifecycleState.PROPOSED))
        assertEquals(
            PaykitAllowance.Status.AWAITING_MY_ANSWER,
            status(AllowanceLifecycleState.PROPOSED, proposedByMe = false),
        )
        assertEquals(PaykitAllowance.Status.ACTIVE, status(AllowanceLifecycleState.ACCEPTED))
        assertEquals(PaykitAllowance.Status.DECLINED, status(AllowanceLifecycleState.REJECTED))
        assertEquals(PaykitAllowance.Status.ENDED, status(AllowanceLifecycleState.ENDED))
        assertEquals(PaykitAllowance.Status.CONFLICTED, status(AllowanceLifecycleState.CONFLICTED))
        assertEquals(PaykitAllowance.Status.CONFLICTED, status(AllowanceLifecycleState.UNKNOWN))

        val expiry = Instant.parse("2026-09-20T00:00:00Z")
        val expiring = fixtures.terms(expiresAt = "2026-09-20T00:00:00Z")
        val accepted = AllowanceLifecycleState.ACCEPTED
        assertEquals(PaykitAllowance.Status.ACTIVE, status(accepted, terms = expiring, now = expiry - 1.seconds))
        assertEquals(PaykitAllowance.Status.EXPIRED, status(accepted, terms = expiring, now = expiry))
        assertEquals(PaykitAllowance.Status.EXPIRED, status(accepted, terms = expiring, now = fixtures.now))

        val start = Instant.parse("2026-10-01T00:00:00Z")
        val scheduled = fixtures.terms(activeFrom = "2026-10-01T00:00:00Z")
        assertEquals(PaykitAllowance.Status.NOT_YET_ACTIVE, status(accepted, terms = scheduled, now = fixtures.now))
        assertEquals(PaykitAllowance.Status.ACTIVE, status(accepted, terms = scheduled, now = start))
    }

    @Test
    fun `sats from bitcoin amount reads the zero minimum`() {
        assertEquals(0uL, PaykitAllowance.satsFromBitcoinAmount("0"))
        assertEquals(0uL, PaykitAllowance.satsFromBitcoinAmount("0.00000000"))
        assertEquals(5_000uL, PaykitAllowance.satsFromBitcoinAmount("0.00005"))
        assertEquals(50_000uL, PaykitAllowance.satsFromBitcoinAmount("0.0005"))
        assertNull(PaykitAllowance.satsFromBitcoinAmount("abc"))
    }

    @Test
    fun `bitcoin decimal and trusted time round trip`() {
        assertEquals("0.00005", 5_000uL.toBitcoinDecimal())
        assertEquals("0.0005", 50_000uL.toBitcoinDecimal())
        assertEquals("2026-09-24T12:00:00Z", PaykitAllowanceTime.format(fixtures.now))
        val withMillis = Instant.parse("2026-09-24T12:00:00.123456Z")
        assertEquals("2026-09-24T12:00:00.123Z", PaykitAllowanceTime.format(withMillis))
        assertEquals(Instant.parse("2026-09-24T12:00:00.123Z"), PaykitAllowanceTime.parse("2026-09-24T12:00:00.123Z"))
        assertNull(PaykitAllowanceTime.parse("yesterday"))
    }

    // endregion

    // region Monthly window

    @Test
    fun `month start uses the UTC calendar month`() {
        assertEquals(fixtures.septemberAnchor, PaykitAllowanceTime.monthStart(fixtures.now))
        assertEquals(
            fixtures.septemberAnchor,
            PaykitAllowanceTime.monthStart(Instant.parse("2026-10-01T01:00:00+02:00")),
        )
        assertEquals(
            Instant.parse("2026-10-01T00:00:00Z"),
            PaykitAllowanceTime.monthStart(Instant.parse("2026-09-30T23:30:00-02:00")),
        )
    }

    @Test
    fun `monthly window from a first of month anchor`() {
        val cases = listOf(
            Triple("2026-09-01T00:00:00Z", "2026-09-01T00:00:00Z", "2026-10-01T00:00:00Z"),
            Triple("2026-09-24T12:00:00Z", "2026-09-01T00:00:00Z", "2026-10-01T00:00:00Z"),
            Triple("2026-09-30T23:59:59Z", "2026-09-01T00:00:00Z", "2026-10-01T00:00:00Z"),
            Triple("2026-10-01T00:00:00Z", "2026-10-01T00:00:00Z", "2026-11-01T00:00:00Z"),
            Triple("2026-12-31T23:59:59Z", "2026-12-01T00:00:00Z", "2027-01-01T00:00:00Z"),
            Triple("2027-02-10T08:00:00Z", "2027-02-01T00:00:00Z", "2027-03-01T00:00:00Z"),
            Triple("2026-08-31T23:59:59Z", "2026-08-01T00:00:00Z", "2026-09-01T00:00:00Z"),
            Triple("2026-07-15T12:00:00Z", "2026-07-01T00:00:00Z", "2026-08-01T00:00:00Z"),
        )

        for ((date, start, end) in cases) {
            val window = PaykitAllowanceTime.monthlyWindow(fixtures.septemberAnchor, Instant.parse(date))
            assertEquals(Instant.parse(start) to Instant.parse(end), window, "window for $date")
        }
    }

    @Test
    fun `monthly window clamps a January 31 anchor in February`() {
        val anchor = Instant.parse("2026-01-31T12:30:00Z")

        val midFebruary = PaykitAllowanceTime.monthlyWindow(anchor, Instant.parse("2026-02-15T00:00:00Z"))
        assertEquals(anchor, midFebruary.first)
        assertEquals(Instant.parse("2026-02-28T12:30:00Z"), midFebruary.second)

        val lateFebruary = PaykitAllowanceTime.monthlyWindow(anchor, Instant.parse("2026-02-28T12:30:00Z"))
        assertEquals(Instant.parse("2026-02-28T12:30:00Z"), lateFebruary.first)
    }

    /**
     * Vectors from paykit-lib `test_anchored_months_clamp_from_original_anchor`: every boundary is counted from the
     * original anchor, so the window after a clamped February still ends on March 31.
     */
    @Test
    fun `monthly window after a clamped February matches paykit anchored arithmetic`() {
        val anchor = Instant.parse("2026-01-31T12:30:00Z")
        val vectors = listOf(
            Triple("2026-02-28T12:30:00Z", "2026-02-28T12:30:00Z", "2026-03-31T12:30:00Z"),
            Triple("2026-03-30T12:30:00Z", "2026-02-28T12:30:00Z", "2026-03-31T12:30:00Z"),
            Triple("2025-12-01T00:00:00Z", "2025-11-30T12:30:00Z", "2025-12-31T12:30:00Z"),
        )
        for ((date, start, end) in vectors) {
            val window = PaykitAllowanceTime.monthlyWindow(anchor, Instant.parse(date))
            assertEquals(Instant.parse(start) to Instant.parse(end), window, "window for $date")
        }

        val beforeMarchAnchor = PaykitAllowanceTime.monthlyWindow(
            Instant.parse("2026-03-31T00:00:00Z"),
            Instant.parse("2026-01-15T00:00:00Z"),
        )
        assertEquals(Instant.parse("2025-12-31T00:00:00Z"), beforeMarchAnchor.first)
        assertEquals(Instant.parse("2026-01-31T00:00:00Z"), beforeMarchAnchor.second)

        val allowance = fixtures.allowance(monthlyAnchor = anchor)
        val lateMarchAttempt = fixtures.capacityAttempt(sats = 50_000uL, at = "2026-03-29T09:00:00Z")
        assertFalse(
            PaykitAllowanceCapacity.fits(
                1_000uL,
                allowance,
                listOf(lateMarchAttempt),
                Instant.parse("2026-03-30T12:30:00Z"),
            ),
            "A March 29 attempt at the cap must count on March 30",
        )
    }

    // endregion

    // region Capacity

    @Test
    fun `capacity fits under the cap`() {
        val attempts = listOf(fixtures.capacityAttempt(sats = 20_000uL, at = "2026-09-05T10:00:00Z"))

        assertEquals(20_000uL, fixtures.usedSats(attempts))
        assertTrue(PaykitAllowanceCapacity.fits(5_000uL, fixtures.allowance(), attempts, fixtures.now))
    }

    @Test
    fun `capacity fits exactly at the cap and rejects one sat over`() {
        val attempts = listOf(
            fixtures.capacityAttempt(sats = 20_000uL, at = "2026-09-05T10:00:00Z"),
            fixtures.capacityAttempt(sats = 25_000uL, at = "2026-09-12T10:00:00Z"),
        )

        assertTrue(PaykitAllowanceCapacity.fits(5_000uL, fixtures.allowance(), attempts, fixtures.now))
        val noPerPaymentMaximum = fixtures.allowance(perPaymentMaxSats = null)
        assertFalse(PaykitAllowanceCapacity.fits(5_001uL, noPerPaymentMaximum, attempts, fixtures.now))
    }

    @Test
    fun `capacity counts the ledger's and this wallet's own payments together`() {
        val ledger = listOf(fixtures.capacityAttempt(sats = 25_000uL, at = "2026-09-05T10:00:00Z", attemptId = "a"))
        val local = listOf(fixtures.capacityAttempt(sats = 21_000uL, at = "2026-09-12T10:00:00Z", attemptId = "b"))

        assertTrue(PaykitAllowanceCapacity.fits(4_000uL, fixtures.allowance(), ledger, fixtures.now, local))
        assertFalse(PaykitAllowanceCapacity.fits(4_001uL, fixtures.allowance(), ledger, fixtures.now, local))
    }

    @Test
    fun `capacity counts a payment both sides hold once`() {
        val ledger = listOf(fixtures.capacityAttempt(sats = 45_000uL, at = "2026-09-05T10:00:00Z", attemptId = "a"))
        val local = listOf(fixtures.capacityAttempt(sats = 45_000uL, at = "2026-09-05T10:00:00Z", attemptId = "a"))

        assertTrue(PaykitAllowanceCapacity.fits(5_000uL, fixtures.allowance(), ledger, fixtures.now, local))
    }

    @Test
    fun `capacity rejects over the per payment maximum`() {
        val allowance = fixtures.allowance()

        assertTrue(PaykitAllowanceCapacity.fits(5_000uL, allowance, emptyList(), fixtures.now))
        assertFalse(PaykitAllowanceCapacity.fits(5_001uL, allowance, emptyList(), fixtures.now))
    }

    @Test
    fun `capacity ignores failed attempts, previous months and other allowances`() {
        val attempts = listOf(
            fixtures.capacityAttempt(sats = 45_000uL, at = "2026-09-05T10:00:00Z", isLive = false),
            fixtures.capacityAttempt(sats = 50_000uL, at = "2026-08-31T23:59:59Z"),
            fixtures.capacityAttempt(
                allowanceId = PaykitAllowanceFixtures.SECOND_ALLOWANCE_ID,
                sats = 50_000uL,
                at = "2026-09-10T10:00:00Z",
            ),
            fixtures.capacityAttempt(sats = 1_000uL, at = "2026-09-01T00:00:00Z"),
            fixtures.capacityAttempt(sats = 10_000uL, at = "2026-09-12T10:00:00Z"),
        )

        assertEquals(11_000uL, fixtures.usedSats(attempts))
        assertTrue(PaykitAllowanceCapacity.fits(5_000uL, fixtures.allowance(), attempts, fixtures.now))
    }

    @Test
    fun `capacity without a per payment or monthly limit never fits`() {
        val attempts = listOf(fixtures.capacityAttempt(sats = 1_000_000uL, at = "2026-09-05T10:00:00Z"))

        assertFalse(
            PaykitAllowanceCapacity.fits(5_000uL, fixtures.allowance(monthlyLimitSats = null), attempts, fixtures.now)
        )
        assertFalse(
            PaykitAllowanceCapacity.fits(5_000uL, fixtures.allowance(perPaymentMaxSats = null), attempts, fixtures.now)
        )
    }

    @Test
    fun `attempts from history keep automatic allowance attempts`() {
        val history = AllowanceAccountingHistory(
            associations = emptyList(),
            occurrences = listOf(
                fixtures.occurrence(
                    requestId = "req-1",
                    attempts = listOf(
                        fixtures.attemptRecord(
                            id = "failed",
                            amount = "0.0001",
                            admittedAt = "2026-09-02T10:00:00Z",
                            status = PaymentExecutionStatus.FAILED,
                        ),
                        fixtures.attemptRecord(
                            id = "paid",
                            amount = "0.0001",
                            admittedAt = "2026-09-03T10:00:00Z",
                            status = PaymentExecutionStatus.SUCCEEDED,
                        ),
                    ),
                ),
                fixtures.occurrence(
                    requestId = "req-2",
                    attempts = listOf(
                        fixtures.attemptRecord(
                            id = "manual",
                            mode = PaymentExecutionMode.MANUAL,
                            allowanceId = null,
                            status = PaymentExecutionStatus.SUCCEEDED,
                        ),
                        fixtures.attemptRecord(
                            id = "unattributed",
                            allowanceId = null,
                            status = PaymentExecutionStatus.SUCCEEDED,
                        ),
                        fixtures.attemptRecord(
                            id = "open",
                            amount = "0.00002",
                            admittedAt = "2026-09-05T10:00:00Z",
                            status = PaymentExecutionStatus.SUBMITTED,
                        ),
                    ),
                ),
            ),
            watermarks = emptyList(),
        )

        val attempts = PaykitAllowanceCapacity.attempts(history)

        val walletId = PaykitAllowanceFixtures.ALLOWANCE_ID
        assertEquals(
            listOf(
                attempt("failed", walletId, 10_000uL, "2026-09-02T10:00:00Z", isLive = false),
                attempt("paid", walletId, 10_000uL, "2026-09-03T10:00:00Z", isLive = true),
                attempt("open", walletId, 2_000uL, "2026-09-05T10:00:00Z", isLive = true),
            ),
            attempts,
        )
    }

    @Test
    fun `status and capacity use the given time`() {
        val allowance = fixtures.allowance(expiresAt = fixtures.now + 30.days)
        val attempts = listOf(fixtures.capacityAttempt(sats = 50_000uL, at = "2026-09-10T10:00:00Z"))

        assertEquals(PaykitAllowance.Status.ACTIVE, allowance.status(fixtures.now))
        assertEquals(PaykitAllowance.Status.EXPIRED, allowance.status(fixtures.now + 30.days))
        assertFalse(PaykitAllowanceCapacity.fits(1uL, allowance, attempts, fixtures.now))
        assertTrue(PaykitAllowanceCapacity.fits(1uL, allowance, attempts, Instant.parse("2026-10-01T00:00:00Z")))
    }

    @Test
    fun `a payment of this wallet that is kept open counts in its month alone`() {
        val allowance = fixtures.allowance()
        val kept = listOf(fixtures.capacityAttempt(sats = 50_000uL, at = "2026-09-10T10:00:00Z"))

        assertFalse(PaykitAllowanceCapacity.fits(1uL, allowance, emptyList(), fixtures.now, kept))
        val nextMonth = Instant.parse("2026-10-01T00:00:00Z")
        assertTrue(PaykitAllowanceCapacity.fits(5_000uL, allowance, emptyList(), nextMonth, kept))
    }

    @Test
    fun `status and capacity ignore the subscription clock offset`() {
        SubscriptionClockOffset.setOffsetDays(365)
        assumeTrue(
            "The subscription clock offset is unavailable in this build",
            SubscriptionClockOffset.offsetDays == 365,
        )
        assertTrue(SubscriptionClockOffset.subscriptionNow() > Clock.System.now() + 364.days)

        val allowance = fixtures.allowance(expiresAt = fixtures.now + 30.days)
        val attempts = listOf(fixtures.capacityAttempt(sats = 50_000uL, at = "2026-09-10T10:00:00Z"))

        assertEquals(PaykitAllowance.Status.ACTIVE, allowance.status(fixtures.now))
        assertEquals(50_000uL, fixtures.usedSats(attempts))
        assertFalse(PaykitAllowanceCapacity.fits(1uL, allowance, attempts, fixtures.now))
    }

    @After
    fun resetSubscriptionClockOffset() {
        SubscriptionClockOffset.setOffsetDays(0)
    }

    // endregion

    // region Grouping and terms

    @Test
    fun `entry primary prefers an accepted allowance`() {
        val first = fixtures.allowance(perPaymentMaxSats = 5_000uL)
        val second = fixtures.allowance(
            allowanceId = PaykitAllowanceFixtures.SECOND_ALLOWANCE_ID,
            perPaymentMaxSats = 1uL,
        )

        val entry = PaykitAllowanceEntry(id = "group", allowances = listOf(first, second), limits = fixtures.limits)
        assertEquals(PaykitAllowanceFixtures.ALLOWANCE_ID, entry.primary.allowanceId)
        assertEquals(5_000uL, entry.perPaymentMaxSats)

        val firstDeclined = first.copy(lifecycleState = AllowanceLifecycleState.REJECTED)
        val acceptedSecond = PaykitAllowanceEntry(id = "g", allowances = listOf(firstDeclined, second), limits = null)
        assertEquals(PaykitAllowanceFixtures.SECOND_ALLOWANCE_ID, acceptedSecond.primary.allowanceId)

        val bothProposed = listOf(
            first.copy(lifecycleState = AllowanceLifecycleState.PROPOSED),
            second.copy(lifecycleState = AllowanceLifecycleState.PROPOSED),
        )
        val proposed = PaykitAllowanceEntry(id = "p", allowances = bothProposed, limits = null)
        assertEquals(PaykitAllowanceFixtures.ALLOWANCE_ID, proposed.primary.allowanceId)
    }

    @Test
    fun `allowed endpoints are bolt11 and the network's on-chain methods`() {
        assertEquals(
            listOf(
                "btc-lightning-bolt11",
                "btc-regtest-p2tr",
                "btc-regtest-p2wpkh",
                "btc-regtest-p2sh",
                "btc-regtest-p2pkh",
            ),
            PaykitAllowanceRepo.allowedPaymentEndpointIdentifiers(Network.REGTEST),
        )
    }

    // endregion

    // region Store

    @Test
    fun `store keeps one state per identity and survives a corrupt value`() = test {
        val keychain = mock<Keychain>()
        var stored: String? = null
        whenever(keychain.loadString(any())).thenAnswer { stored }
        whenever(keychain.upsertString(any(), any())).doSuspendableAnswer { stored = it.getArgument(1) }
        val store = PaykitAllowanceStore(keychain)
        val entry = PaykitAllowanceLocalState.JournalEntry(
            attemptId = "attempt-1",
            isAutomatic = true,
            requestId = fixtures.paymentRequest().id,
            allowanceId = PaykitAllowanceFixtures.ALLOWANCE_ID,
            amountSats = 1_000uL,
            paymentEndpointIdentifier = fixtures.lightningIdentifier,
            paymentHash = "ab".repeat(32),
            stage = PaykitAllowanceLocalState.Stage.SENT,
            createdAtMillis = fixtures.now.toEpochMilliseconds(),
        )
        val group = PaykitAllowanceLocalState.Group(
            id = "group-1",
            counterparty = fixtures.counterpartyKey,
            limits = fixtures.limits,
            allowanceIds = listOf(PaykitAllowanceFixtures.ALLOWANCE_ID),
            createdAtMillis = 1L,
        )
        val state = PaykitAllowanceLocalState(
            groups = listOf(group),
            journal = listOf(entry),
            presentedProposalIds = setOf("proposal"),
            notifiedRequestIds = setOf("request"),
            lastTrustedTimeMillis = 42L,
        )

        store.save(fixtures.identityKey, state)

        assertEquals(state, store.load(fixtures.identityKey))
        assertEquals(PaykitAllowanceLocalState(), store.load(fixtures.otherCounterpartyKey))
        val loaded = store.load(fixtures.identityKey)
        assertEquals(
            group,
            loaded.group(containing = PaykitAllowanceFixtures.ALLOWANCE_ID, counterparty = group.counterparty),
        )

        stored = "{not json"
        assertEquals(PaykitAllowanceLocalState(), store.load(fixtures.identityKey))
    }

    // endregion
}

/** Shared builders for the Allowance suites. */
private fun attempt(
    attemptId: String,
    allowanceId: String,
    sats: ULong,
    at: String,
    isLive: Boolean,
) = PaykitAllowanceCapacity.Attempt(
    attemptId = attemptId,
    counterparty = PaykitAllowanceFixtures.counterpartyKey,
    allowanceId = allowanceId,
    amountSats = sats,
    admittedAt = Instant.parse(at),
    isLive = isLive,
)

internal object PaykitAllowanceFixtures {
    const val ALLOWANCE_ID = "allowance-1"
    const val SECOND_ALLOWANCE_ID = "allowance-second"
    val identityKey = "pubky" + "z".repeat(52)
    val counterpartyKey = "pubky" + "y".repeat(52)
    val otherCounterpartyKey = "pubky" + "x".repeat(52)
    val lightningIdentifier: String get() = MethodId.Bolt11.rawValue
    val onchainIdentifier: String get() = MethodId.P2wpkh.rawValue
    val now: Instant = Instant.parse("2026-09-24T12:00:00Z")
    val septemberAnchor: Instant = Instant.parse("2026-09-01T00:00:00Z")
    val limits = PaykitAllowanceLimits(
        perPaymentUsd = 5,
        monthlyUsd = 50,
        perPaymentSats = 5_000uL,
        monthlySats = 50_000uL,
    )

    @Suppress("LongParameterList")
    fun terms(
        perPaymentMaximum: String? = "0.00005",
        monthlyLimit: String? = "0.0005",
        anchor: String? = "2026-09-01T00:00:00Z",
        activeFrom: String? = null,
        expiresAt: String? = null,
        asset: String = PaykitIssuerInterop.BITCOIN_ASSET,
        allowedPaymentEndpointIdentifiers: List<String>? = listOf(lightningIdentifier),
        lifetimeAmountLimit: String? = null,
        monthlyPaymentCountLimit: ULong? = null,
        otherPeriodLimits: List<AllowancePeriodLimit> = emptyList(),
    ): AllowanceTerms {
        val termsAsset = asset
        val termsActiveFrom = activeFrom
        val termsExpiresAt = expiresAt
        val allowlist = allowedPaymentEndpointIdentifiers
        val periodAnchor = anchor
        val range = perPaymentMaximum?.let { max ->
            mock<AllowanceAmountRange> {
                on { minimum() } doReturn "0"
                on { maximum() } doReturn max
            }
        }
        val monthly = periodLimit(monthlyLimit, anchor = periodAnchor, paymentCountLimit = monthlyPaymentCountLimit)
        val lifetimeLimit = lifetimeAmountLimit
        return mock {
            on { asset() } doReturn termsAsset
            on { perPaymentAmount() } doReturn range
            on { periodLimits() } doReturn listOf(monthly) + otherPeriodLimits
            on { lifetimeAmountLimit() } doReturn lifetimeLimit
            on { activeFrom() } doReturn termsActiveFrom
            on { expiresAt() } doReturn termsExpiresAt
            on { allowedPaymentEndpointIdentifiers() } doReturn allowlist
        }
    }

    fun periodLimit(
        amountLimit: String?,
        unit: String = "month",
        anchor: String? = "2026-09-01T00:00:00Z",
        paymentCountLimit: ULong? = null,
    ): AllowancePeriodLimit {
        val limitAmount = amountLimit
        val periodUnit = unit
        val periodAnchor = anchor
        val countLimit = paymentCountLimit
        val limitPeriod = mock<AllowancePeriod> {
            on { kind() } doReturn "anchored"
            on { every() } doReturn 1uL
            on { unit() } doReturn periodUnit
            on { anchor() } doReturn periodAnchor
        }
        return mock {
            on { amountLimit() } doReturn limitAmount
            on { paymentCountLimit() } doReturn countLimit
            on { period() } doReturn limitPeriod
        }
    }

    @Suppress("LongParameterList")
    fun record(
        allowanceId: String = ALLOWANCE_ID,
        counterparty: String = counterpartyKey,
        localRole: AllowanceLocalRole? = AllowanceLocalRole.ALLOWER,
        state: AllowanceLifecycleState = AllowanceLifecycleState.ACCEPTED,
        historyStatus: AllowanceHistoryStatus = AllowanceHistoryStatus.CONSISTENT,
        terms: AllowanceTerms? = terms(),
        proposedByMe: Boolean = true,
        lastEventAt: String? = "2026-09-02T10:00:00Z",
    ) = AllowanceRecord(
        counterparty = counterparty,
        allowanceId = allowanceId,
        localRole = localRole,
        state = state,
        historyStatus = historyStatus,
        proposalEventId = "proposal-$allowanceId",
        terms = terms,
        proposalStreamItemId = if (proposedByMe) null else 1uL,
        proposalOutboundMessageId = if (proposedByMe) 1uL else null,
        proposalOutboundStatus = null,
        acceptanceEventId = null,
        acceptanceOutboundStatus = null,
        rejectionEventId = null,
        rejectionOutboundStatus = null,
        endEventId = null,
        endOutboundStatus = null,
        pendingCausalEventIds = emptyList(),
        conflictEventIds = emptyList(),
        lastStreamItemId = null,
        lastOutboundMessageId = null,
        lastOutboundStatus = null,
        lastEventAt = lastEventAt,
        invalidReason = null,
    )

    @Suppress("LongParameterList")
    fun allowance(
        allowanceId: String = ALLOWANCE_ID,
        counterparty: String = counterpartyKey,
        role: PaykitAllowance.Role = PaykitAllowance.Role.ALLOWER,
        state: AllowanceLifecycleState = AllowanceLifecycleState.ACCEPTED,
        perPaymentMaxSats: ULong? = 5_000uL,
        monthlyLimitSats: ULong? = 50_000uL,
        monthlyAnchor: Instant? = septemberAnchor,
        expiresAt: Instant? = null,
        lastEventAt: Instant? = null,
        isProposedByMe: Boolean = role == PaykitAllowance.Role.ALLOWER,
        hasUncheckedLimits: Boolean = false,
    ) = PaykitAllowance(
        id = PaykitAllowance.Id(counterparty, allowanceId),
        role = role,
        lifecycleState = state,
        isProposedByMe = isProposedByMe,
        perPaymentMaxSats = perPaymentMaxSats,
        monthlyLimitSats = monthlyLimitSats,
        monthlyAnchor = monthlyAnchor,
        expiresAt = expiresAt,
        allowedPaymentEndpointIdentifiers = listOf(lightningIdentifier),
        lastEventAt = lastEventAt,
        hasUncheckedLimits = hasUncheckedLimits,
    )

    fun capacityAttempt(
        allowanceId: String = ALLOWANCE_ID,
        counterparty: String = counterpartyKey,
        sats: ULong,
        at: String,
        isLive: Boolean = true,
        attemptId: String = UUID.randomUUID().toString(),
    ) = PaykitAllowanceCapacity.Attempt(attemptId, counterparty, allowanceId, sats, Instant.parse(at), isLive)

    fun usedSats(attempts: List<PaykitAllowanceCapacity.Attempt>): ULong =
        PaykitAllowanceCapacity.usedSats(counterpartyKey, ALLOWANCE_ID, attempts, septemberAnchor, now)

    fun accountingAmount(amount: String, currency: String = PaykitIssuerInterop.BITCOIN_ASSET): AccountingAmount =
        mock {
            on { value() } doReturn amount
            on { asset() } doReturn currency
        }

    @Suppress("LongParameterList")
    fun attemptRecord(
        id: String,
        mode: PaymentExecutionMode = PaymentExecutionMode.AUTOMATIC,
        allowanceId: String? = ALLOWANCE_ID,
        amount: String = "0.00001",
        admittedAt: String = "2026-09-24T12:00:00Z",
        status: PaymentExecutionStatus,
        epoch: String = "epoch-1",
    ) = PaymentAttemptRecord(
        attemptId = id,
        mode = mode,
        allowanceId = allowanceId,
        associationRevision = allowanceId?.let { 1uL },
        amount = accountingAmount(amount),
        admittedAt = admittedAt,
        status = status,
        epoch = epoch,
    )

    fun accountingScope(paymentRequestId: String) = PaymentAccountingScope(
        localPublicKey = identityKey,
        counterparty = counterpartyKey,
        paymentRequestId = paymentRequestId,
    )

    fun occurrence(
        requestId: String,
        attempts: List<PaymentAttemptRecord>,
        allowanceId: String? = ALLOWANCE_ID,
    ) = PaymentOccurrenceRecord(
        key = PaymentOccurrenceKey(request = accountingScope(requestId), billingPeriod = null),
        disposition = PaymentDisposition.Automatic,
        allowanceId = allowanceId,
        associationRevision = allowanceId?.let { 1uL },
        attempts = attempts,
    )

    fun accountingState(
        revision: ULong = 1uL,
        epoch: String = "epoch-1",
        requiresReconciliation: Boolean = false,
        occurrences: List<PaymentOccurrenceRecord> = emptyList(),
    ) = AllowanceAccountingState(
        revision = revision,
        epoch = epoch,
        requiresReconciliation = requiresReconciliation,
        history = AllowanceAccountingHistory(
            associations = emptyList(),
            occurrences = occurrences,
            watermarks = emptyList(),
        ),
    )

    @Suppress("LongParameterList")
    fun paymentRequest(
        id: String = "550e8400-e29b-41d4-a716-446655440001",
        counterparty: String = counterpartyKey,
        amountSats: ULong = 1_000uL,
        createdAt: String = "2026-09-24T11:00:00Z",
    ) = PaykitPaymentRequest(
        paymentRequestId = id,
        counterparty = counterparty,
        amount = PaykitAmount(PaykitAsset.BTC, amountSats),
        paymentReference = "fixture-reference",
        createdAt = Instant.parse(createdAt),
        expiresAt = null,
        acceptedPaymentEndpointIdentifiers = listOf(lightningIdentifier),
    )
}
