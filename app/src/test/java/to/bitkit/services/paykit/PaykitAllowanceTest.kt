package to.bitkit.services.paykit

import com.synonym.paykit.AllowanceRole
import com.synonym.paykit.AllowanceStatus
import com.synonym.paykit.AllowanceTerms
import com.synonym.paykit.AllowanceTotals
import com.synonym.paykit.AllowanceView
import com.synonym.paykit.LimitPeriod
import com.synonym.paykit.PeriodLimit
import org.junit.Test
import org.mockito.kotlin.mock
import to.bitkit.models.PubkyPublicKeyFormat
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class PaykitAllowanceTest {
    companion object {
        private val NOW = Instant.parse("2026-09-24T12:00:00Z")
        private val COUNTERPARTY = ByteArray(32) { 1 }
    }

    @Test
    fun `record reads back sats and role`() {
        val allowance = checkNotNull(PaykitAllowance.from(view(AllowanceStatus.PROPOSED)))

        assertEquals("0303", allowance.id)
        assertEquals(PubkyPublicKeyFormat.fromBytes(COUNTERPARTY), allowance.counterparty)
        assertEquals(PaykitAllowance.Role.ALLOWER, allowance.role)
        assertTrue(allowance.isAllower)
        assertTrue(allowance.isProposedByMe)
        assertFalse(allowance.isAnswerable)
        assertEquals(5_000uL, allowance.perPaymentMaxSats)
        assertEquals(50_000uL, allowance.monthlyLimitSats)
        assertNull(allowance.activeFrom)
        assertNull(allowance.expiresAt)

        val received = checkNotNull(
            PaykitAllowance.from(
                view(AllowanceStatus.PROPOSED, isProposedByMe = false, role = AllowanceRole.ALLOWEE),
            ),
        )
        assertEquals(PaykitAllowance.Role.ALLOWEE, received.role)
        assertFalse(received.isAllower)
        assertFalse(received.isProposedByMe)
        assertTrue(received.isAnswerable)
        assertFalse(received.waitsForUser)

        val asked = view(AllowanceStatus.PROPOSED, isProposedByMe = false)
        for ((blocked, waits) in listOf(null to true, false to true, true to false)) {
            assertEquals(waits, PaykitAllowance.from(asked.copy(blocked = blocked))?.waitsForUser, "$blocked")
        }
    }

    @Test
    fun `an allowance to pay under isn't listed with a limit Bitkit can't show, one to be paid under is`() {
        val terms = terms()
        val month = terms.periodLimits.single()
        val other = listOf(
            PeriodLimit(PaykitBitcoin.amount(10_000uL), null, anchored(1uL, "week")),
            PeriodLimit(PaykitBitcoin.amount(20_000uL), null, month.period),
            PeriodLimit(null, 5uL, month.period),
        )
        val perPayment = checkNotNull(terms.perPaymentAmount)
        val limited = listOf(
            terms.copy(lifetimeAmountLimit = PaykitBitcoin.amount(100_000uL)),
            terms.copy(activeFrom = "2026-10-01T00:00:00Z"),
            terms.copy(expiresAt = "2026-10-01T00:00:00Z"),
            terms.copy(allowedPaymentEndpointIdentifiers = listOf(PaykitBitcoin.LIGHTNING_BOLT11)),
            terms.copy(perPaymentAmount = perPayment.copy(minimum = PaykitBitcoin.amount(1uL))),
            terms.copy(periodLimits = listOf(month.copy(paymentCountLimit = 3uL))),
        ) + other.map { terms.copy(periodLimits = listOf(month, it)) }

        limited.forEach {
            assertNull(PaykitAllowance.from(view(terms = it)), "$it")
            val allowance = assertNotNull(PaykitAllowance.from(view(terms = it, role = AllowanceRole.ALLOWEE)), "$it")
            assertEquals(5_000uL, allowance.perPaymentMaxSats)
            assertEquals(50_000uL, allowance.monthlyLimitSats)
        }
    }

    @Test
    fun `record without usable role, terms or asset is skipped`() {
        assertNull(PaykitAllowance.from(view(role = AllowanceRole.OTHER)))
        assertNull(PaykitAllowance.from(view(terms = null)))
        assertNull(PaykitAllowance.from(view(terms = terms().copy(asset = "usd"))))
    }

    @Test
    fun `an allowance to pay under needs a per-payment and a monthly limit`() {
        val terms = terms()
        val month = terms.periodLimits.single()
        val week = month.copy(period = anchored(1uL, "week"))
        val quarter = month.copy(period = anchored(3uL, "month"))
        val fromMidMonth = month.copy(period = LimitPeriod.Anchored(1uL, "month", "2025-01-15T00:00:00Z"))
        val unlimited = listOf(
            terms.copy(perPaymentAmount = null),
            terms.copy(periodLimits = emptyList()),
            terms.copy(periodLimits = listOf(week)),
            terms.copy(periodLimits = listOf(quarter)),
            terms.copy(periodLimits = listOf(fromMidMonth)),
            terms.copy(periodLimits = listOf(month.copy(amountLimit = null))),
        )

        unlimited.forEach {
            assertNull(PaykitAllowance.from(view(terms = it)), "$it")
            assertTrue(PaykitAllowance.from(view(terms = it, role = AllowanceRole.ALLOWEE)) != null, "$it")
        }
    }

    @Test
    fun `status maps every lifecycle state`() {
        fun status(
            state: AllowanceStatus,
            isProposedByMe: Boolean = true,
            terms: AllowanceTerms = terms(),
            now: Instant = NOW,
        ) = checkNotNull(
            PaykitAllowance.from(view(state, isProposedByMe, role = AllowanceRole.ALLOWEE, terms = terms)),
        ).status(now)

        assertEquals(PaykitAllowance.Status.AWAITING_ANSWER, status(AllowanceStatus.PROPOSED))
        assertEquals(
            PaykitAllowance.Status.AWAITING_MY_ANSWER,
            status(AllowanceStatus.PROPOSED, isProposedByMe = false),
        )
        assertEquals(PaykitAllowance.Status.ACTIVE, status(AllowanceStatus.ACCEPTED))
        assertEquals(PaykitAllowance.Status.DECLINED, status(AllowanceStatus.REJECTED))
        assertEquals(PaykitAllowance.Status.ENDED, status(AllowanceStatus.ENDED))
        assertEquals(PaykitAllowance.Status.CONFLICTED, status(AllowanceStatus.CONFLICTED))
        assertEquals(PaykitAllowance.Status.CONFLICTED, status(AllowanceStatus.AWAITING_CONFLICT_CHECK))
        assertEquals(PaykitAllowance.Status.CONFLICTED, status(AllowanceStatus.OTHER))

        val expiry = Instant.parse("2026-09-20T00:00:00Z")
        val expiring = terms().copy(expiresAt = "2026-09-20T00:00:00Z")
        val accepted = AllowanceStatus.ACCEPTED
        assertEquals(PaykitAllowance.Status.ACTIVE, status(accepted, terms = expiring, now = expiry - 1.seconds))
        assertEquals(PaykitAllowance.Status.EXPIRED, status(accepted, terms = expiring, now = expiry))
        assertEquals(PaykitAllowance.Status.EXPIRED, status(accepted, terms = expiring, now = NOW))

        val start = Instant.parse("2026-10-01T00:00:00Z")
        val scheduled = terms().copy(activeFrom = "2026-10-01T00:00:00Z")
        assertEquals(PaykitAllowance.Status.NOT_YET_ACTIVE, status(accepted, terms = scheduled, now = NOW))
        assertEquals(PaykitAllowance.Status.ACTIVE, status(accepted, terms = scheduled, now = start))
    }

    @Test
    fun `one this wallet can't pay under is active only while it can be resumed or for its payee`() {
        fun status(role: AllowanceRole, isPaused: Boolean = false) = PaykitAllowance.from(
            view(AllowanceStatus.ACCEPTED, isProposedByMe = true, role = role),
            isPaused = isPaused,
            canPayHere = false,
        )?.status(NOW)

        assertEquals(PaykitAllowance.Status.CONFLICTED, status(AllowanceRole.ALLOWER))
        assertEquals(PaykitAllowance.Status.ACTIVE, status(AllowanceRole.ALLOWER, isPaused = true))
        assertEquals(PaykitAllowance.Status.ACTIVE, status(AllowanceRole.ALLOWEE))
    }

    private fun anchored(every: ULong, unit: String) =
        LimitPeriod.Anchored(every, unit, PaykitWalletAllowances.MONTH_ANCHOR)

    @Test
    fun `what was paid and what is unfinished are Paykit's totals, and the paid is unknown without them`() {
        val totals = AllowanceTotals(paid = PaykitBitcoin.amount(3_000uL), reserved = PaykitBitcoin.amount(4_000uL))

        val counted = checkNotNull(PaykitAllowance.from(view(totals = totals)))
        val unknown = checkNotNull(PaykitAllowance.from(view()))
        assertEquals(3_000uL to 4_000uL, counted.paidSats to counted.unfinishedSats)
        assertEquals(null to 0uL, unknown.paidSats to unknown.unfinishedSats)
    }

    @Test
    fun `nothing is paid under one without this wallet's consent or a known total`() {
        val totals = AllowanceTotals(paid = PaykitBitcoin.amount(0uL), reserved = PaykitBitcoin.amount(0uL))
        val ready = view(totals = totals).copy(consented = true)

        assertEquals(true, PaykitAllowance.from(ready)?.isReadyToPay)
        assertEquals(false, PaykitAllowance.from(ready.copy(consented = false))?.isReadyToPay)
        assertEquals(false, PaykitAllowance.from(ready.copy(totals = null))?.isReadyToPay)
    }

    private fun terms() = PaykitWalletAllowances.terms(perPaymentSats = 5_000uL, monthlySats = 50_000uL)

    private fun view(
        status: AllowanceStatus = AllowanceStatus.ACCEPTED,
        isProposedByMe: Boolean = true,
        role: AllowanceRole = AllowanceRole.ALLOWER,
        terms: AllowanceTerms? = terms(),
        totals: AllowanceTotals? = null,
    ) = AllowanceView(
        record = ByteArray(2) { 3 },
        counterparty = COUNTERPARTY,
        allowanceId = "id",
        role = role,
        proposedHere = isProposedByMe,
        terms = terms,
        acceptanceCreatedAtMs = null,
        status = status,
        endNotRecorded = false,
        executorAppId = null,
        consented = false,
        confirmationNeeded = false,
        hold = mock(),
        resumeNeeded = false,
        blocked = null,
        totals = totals,
    )
}
