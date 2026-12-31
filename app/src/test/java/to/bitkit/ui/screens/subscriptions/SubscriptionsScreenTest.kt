package to.bitkit.ui.screens.subscriptions

import com.synonym.paykit.BillingPeriod
import com.synonym.paykit.Recurrence
import com.synonym.paykit.RecurrenceUnit
import kotlinx.collections.immutable.persistentListOf
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.mockito.MockedStatic
import org.mockito.Mockito.mockStatic
import org.mockito.stubbing.Answer
import to.bitkit.R
import to.bitkit.models.NewTransactionSheetType
import to.bitkit.models.PaykitAmount
import to.bitkit.models.PaykitAsset
import to.bitkit.models.PaykitBillingPeriod
import to.bitkit.models.PaykitExchangeRate
import to.bitkit.services.paykit.PaykitSentRequest
import to.bitkit.services.paykit.PaykitSubscription
import to.bitkit.services.paykit.PaykitSubscription.State
import to.bitkit.services.paykit.PaykitSubscriptionRole
import to.bitkit.services.paykit.SubscriptionFrequency
import to.bitkit.services.paykit.toSubscription
import to.bitkit.ui.components.SubscriptionRoute
import java.time.ZoneOffset
import java.time.ZonedDateTime
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import java.time.Instant as JavaInstant

class SubscriptionsScreenTest {
    companion object {
        /** The JVM class holding Paykit's top-level functions, which Kotlin cannot name. */
        private const val PAYKIT_FUNCTIONS_CLASS = "com.synonym.paykit.PaykitKt"
    }

    private val now = Instant.parse("2027-01-15T08:00:00Z")
    private val paidThrough = Instant.parse("2027-02-01T08:00:00Z")
    private lateinit var paykitFunctions: MockedStatic<*>

    @Before
    fun setUp() {
        val answer = Answer<Any?> { call ->
            if (!call.method.name.startsWith("billingPeriodAt")) return@Answer null
            billingPeriodAt(call.arguments[0] as Recurrence, (call.arguments[1] as Long).toULong())
        }
        paykitFunctions = mockStatic(Class.forName(PAYKIT_FUNCTIONS_CLASS), answer)
    }

    @After
    fun tearDown() = paykitFunctions.close()

    @Test
    fun `monthly cost combines assets using the wallet rate`() {
        val amounts = listOf(
            PaykitAmount(PaykitAsset.BTC, 100_000UL),
            PaykitAmount(PaykitAsset.USD, 200UL),
            PaykitAmount(PaykitAsset.USDT, 3_000_000UL),
        )
        val rate = PaykitExchangeRate("100000", now.toEpochMilliseconds())
        assertEquals(105_000L, subscriptionMonthlyCostSats(amounts, rate, now.toEpochMilliseconds()))
        assertNull(subscriptionMonthlyCostSats(amounts, null, now.toEpochMilliseconds()))
        assertEquals(100_000L, subscriptionMonthlyCostSats(amounts.take(1), null, now.toEpochMilliseconds()))
    }

    @Test
    fun `next transition includes the next recurring period`() {
        assertEquals(
            Instant.parse("2027-01-22T08:00:00Z"),
            nextSubscriptionTransition(listOf(subscription(RecurrenceUnit.WEEK)), now),
        )
    }

    @Test
    fun `next transition uses the next recurring period`() {
        assertEquals(
            Instant.parse("2028-01-01T08:00:00Z"),
            nextSubscriptionTransition(listOf(subscription(RecurrenceUnit.YEAR)), now),
        )
    }

    @Test
    fun `monthly cost normalizes recurrence frequencies`() {
        val cases = listOf(
            Triple(RecurrenceUnit.DAY, 1, 36_500L),
            Triple(RecurrenceUnit.WEEK, 1, 5_200L),
            Triple(RecurrenceUnit.MONTH, 1, 1_200L),
            Triple(RecurrenceUnit.MONTH, 2, 600L),
            Triple(RecurrenceUnit.YEAR, 1, 100L),
        )

        cases.forEach { (unit, every, expectedSats) ->
            assertEquals(
                expectedSats,
                subscriptionMonthlyCosts(listOf(subscription(unit, every, 1_200u)), now).single().atomic.toLong(),
                "Unexpected monthly cost for every '$every' '$unit'",
            )
        }
        val lowCostYearlySubscriptions = List(3) { index ->
            subscription(RecurrenceUnit.YEAR, amountSats = 10u).copy(id = "low-cost-$index")
        }
        assertEquals(3L, subscriptionMonthlyCosts(lowCostYearlySubscriptions, now).single().atomic.toLong())
    }

    @Test
    fun `proposed subscription review updates at the first billing boundary`() {
        val proposed = subscription(RecurrenceUnit.MONTH).let {
            it.copy(
                state = State.PROPOSED,
                recurrence = it.recurrence.copy(startsAt = now.ms, anchor = Instant.parse("2027-01-15T08:01:00Z").ms),
            )
        }
        val boundary = Instant.parse("2027-01-15T08:01:00Z")
        assertEquals(boundary, proposed.periodAt(now)?.endsAt)
        assertEquals(boundary, nextSubscriptionTransition(listOf(proposed), now))
        assertEquals(
            Instant.parse("2027-02-15T08:01:00Z"),
            nextSubscriptionTransition(listOf(proposed), boundary),
        )
    }

    @Test
    fun `a new subscription is over at its fixed end, also before the list was read again`() {
        val subscription = subscription(RecurrenceUnit.MONTH).let {
            it.copy(state = State.PROPOSED, recurrence = it.recurrence.copy(endsAt = now.ms))
        }
        for (hasLoaded in listOf(false, true)) {
            val list = SubscriptionsUiState(persistentListOf(subscription), hasLoaded)
            assertTrue(SubscriptionRoute.Success(subscription.id).isGone(list, now), "$hasLoaded")
            assertFalse(SubscriptionRoute.Success(subscription.id).isGone(list, now - 1.seconds), "$hasLoaded")
            assertEquals(hasLoaded, SubscriptionRoute.Review(subscription.id).isGone(list, now))
        }
    }

    @Test
    fun `monthly cost includes paid active subscriptions only`() {
        val paidPeriod = PaykitBillingPeriod(
            startsAt = Instant.parse("2027-01-01T08:00:00Z"),
            endsAt = Instant.parse("2027-02-01T08:00:00Z"),
        )
        val paidActive = subscription(RecurrenceUnit.MONTH, amountSats = 1_200u)
            .copy(paidPeriods = listOf(paidPeriod))
        val canceled = subscription(RecurrenceUnit.MONTH, amountSats = 1_200u)
            .copy(state = State.CANCELED)
        val proposed = subscription(RecurrenceUnit.MONTH, amountSats = 1_200u)
            .copy(state = State.PROPOSED)

        assertEquals(
            1_200L,
            subscriptionMonthlyCosts(listOf(paidActive, canceled, proposed), now).single().atomic.toLong(),
        )
    }

    @Test
    fun `terminal open ended subscription omits timing`() {
        val terminal = subscription(RecurrenceUnit.WEEK).copy(
            state = State.CANCELED,
        )

        assertFalse(terminal.shouldShowTiming(now))
        assertTrue(subscription(RecurrenceUnit.WEEK).shouldShowTiming(now))
    }

    @Test
    fun `terminal subscription with paid periods expires on its last period end`() {
        val lastPeriodEnd = Instant.parse("2027-01-08T08:00:00Z")
        val terminal = subscription(RecurrenceUnit.WEEK).copy(
            state = State.CANCELED,
            paidPeriods = listOf(
                PaykitBillingPeriod(
                    startsAt = Instant.parse("2027-01-01T08:00:00Z"),
                    endsAt = lastPeriodEnd,
                ),
                PaykitBillingPeriod(
                    startsAt = Instant.parse("2026-12-25T08:00:00Z"),
                    endsAt = Instant.parse("2027-01-01T08:00:00Z"),
                ),
            ),
        )

        assertTrue(terminal.shouldShowTiming(now))
        assertEquals(lastPeriodEnd, terminal.expiryDate())
    }

    @Test
    fun `fixed end date wins over paid periods as the expiry date`() {
        val endsAt = Instant.parse("2027-03-01T08:00:00Z")
        val openEnded = subscription(RecurrenceUnit.WEEK)
        val fixedEnd = openEnded.copy(
            recurrence = openEnded.recurrence.copy(endsAt = endsAt.ms),
            paidPeriods = listOf(
                PaykitBillingPeriod(
                    startsAt = Instant.parse("2027-01-01T08:00:00Z"),
                    endsAt = Instant.parse("2027-01-08T08:00:00Z"),
                ),
            ),
        )

        assertEquals(endsAt, fixedEnd.expiryDate())
    }

    @Test
    fun `only active open ended subscriptions can be canceled`() {
        val openEnded = subscription(RecurrenceUnit.WEEK)
        val fixedEnd = openEnded.copy(
            recurrence = openEnded.recurrence.copy(
                endsAt = Instant.parse("2027-01-22T08:00:00Z").ms,
            ),
        )

        assertTrue(openEnded.canCancel(now))
        assertFalse(fixedEnd.canCancel(now))
    }

    @Test
    fun `canceled subscription before its paid period ends reads active and expires`() {
        val canceled = canceledWithPaidThrough()

        assertTrue(canceled.runsUntilPaidThrough(now))
        assertEquals(R.string.subscriptions__active, canceled.statusRes(now))
        assertEquals(R.string.subscriptions__expires, canceled.timingTitleRes(now))
        assertEquals(R.string.subscriptions__expires_date to paidThrough, canceled.rowSubtitleSpec(now))
        assertTrue(canceled.shouldShowTiming(now))
        assertEquals(paidThrough, canceled.expiryDate())
        assertFalse(canceled.canCancel(now))
    }

    @Test
    fun `canceled subscription expires when its paid period ends`() {
        val canceled = canceledWithPaidThrough()

        assertFalse(canceled.runsUntilPaidThrough(paidThrough))
        assertEquals(R.string.subscriptions__expired, canceled.statusRes(paidThrough))
        assertEquals(R.string.subscriptions__expired, canceled.timingTitleRes(paidThrough))
        assertEquals(R.string.subscriptions__expired to null, canceled.rowSubtitleSpec(paidThrough))
        assertTrue(canceled.hasEnded(paidThrough))
        assertFalse(canceled.hasEnded(now))
    }

    @Test
    fun `canceled subscription stops running at its last paid period even with a later end date`() {
        val canceled = canceledWithPaidThrough().let {
            it.copy(recurrence = it.recurrence.copy(endsAt = Instant.parse("2027-06-01T08:00:00Z").ms))
        }

        assertEquals(paidThrough, canceled.expiryDate())
        assertTrue(canceled.runsUntilPaidThrough(now))
        assertFalse(canceled.runsUntilPaidThrough(paidThrough))
        assertEquals(R.string.subscriptions__expired, canceled.statusRes(paidThrough))
        assertEquals(R.string.subscriptions__expires_date to paidThrough, canceled.rowSubtitleSpec(now))
        assertEquals(R.string.subscriptions__expires_date to paidThrough, canceled.rowSubtitleSpec(paidThrough))
        assertEquals(paidThrough, nextSubscriptionTransition(listOf(canceled), now))
    }

    @Test
    fun `canceled subscription the user created stays under created until its paid period ends`() {
        val created = canceledWithPaidThrough().copy(role = PaykitSubscriptionRole.Payee)
        val sections = subscriptionSections(listOf(created), now)

        assertTrue(created.runsUntilPaidThrough(now))
        assertFalse(created.hasEnded(now))
        assertEquals(R.string.subscriptions__active, created.statusRes(now))
        assertEquals(R.string.subscriptions__expires, created.timingTitleRes(now))
        assertEquals(R.string.subscriptions__expires_date to paidThrough, created.rowSubtitleSpec(now))
        assertEquals(listOf(created), sections.created)
        assertEquals(emptyList(), sections.active)
        assertEquals(emptyList(), sections.expired)
        assertEquals(paidThrough, nextSubscriptionTransition(listOf(created), now))
        assertEquals(0L, subscriptionMonthlyCosts(listOf(created), now).single().atomic.toLong())
    }

    @Test
    fun `canceled subscription the user created moves to expired when its paid period ends`() {
        val created = canceledWithPaidThrough().copy(role = PaykitSubscriptionRole.Payee, wasAccepted = false)
        val sections = subscriptionSections(listOf(created), paidThrough)

        assertFalse(created.runsUntilPaidThrough(paidThrough))
        assertTrue(created.hasEnded(paidThrough))
        assertEquals(R.string.subscriptions__expired, created.statusRes(paidThrough))
        assertEquals(R.string.subscriptions__expired, created.timingTitleRes(paidThrough))
        assertEquals(R.string.subscriptions__expired to null, created.rowSubtitleSpec(paidThrough))
        assertEquals(listOf(created), sections.expired)
        assertEquals(emptyList(), sections.created)
        assertEquals(emptyList(), sections.active)
    }

    @Test
    fun `canceled subscription the user created is listed as expired while its payment is unconfirmed`() {
        val submitted = canceledWithPaidThrough().paidPeriods
        val created = canceledWithPaidThrough().copy(
            role = PaykitSubscriptionRole.Payee,
            paidPeriods = emptyList(),
            submittedPeriods = submitted,
        )
        val sections = subscriptionSections(listOf(created), now)

        assertEquals(listOf(created), sections.expired)
        assertEquals(emptyList(), sections.created)
        assertEquals(submitted, created.payments())
        val withoutPayment = created.copy(submittedPeriods = emptyList())
        assertEquals(emptyList(), subscriptionSections(listOf(withoutPayment), now).expired)
    }

    @Test
    fun `created subscription that was never canceled stays under created after its end date`() {
        val ended = canceledWithPaidThrough().copy(
            role = PaykitSubscriptionRole.Payee,
            state = State.ACTIVE,
            wasAccepted = false,
        ).let { it.copy(recurrence = it.recurrence.copy(endsAt = paidThrough.ms)) }
        val sections = subscriptionSections(listOf(ended), paidThrough)

        assertEquals(listOf(ended), sections.created)
        assertEquals(emptyList(), sections.expired)
        assertTrue(ended.hasEnded(paidThrough))
    }

    // It was told to be sent once possible, so nothing else says that it never was.
    @Test
    fun `a created proposal that never went out stays under expired as failed to send`() {
        val failed = subscription(RecurrenceUnit.MONTH)
            .copy(role = PaykitSubscriptionRole.Payee, state = State.REJECTED, isDelivered = false, wasNeverSent = true)
        val declined = failed.copy(id = "declined", isDelivered = true, wasNeverSent = false)
        val sections = subscriptionSections(listOf(failed, declined), now)

        assertEquals(listOf(failed), sections.expired)
        assertEquals(emptyList(), sections.created)
        assertEquals(R.string.settings__support__title_unsuccess, failed.statusRes(now))
        assertEquals(R.string.settings__support__title_unsuccess to null, failed.rowSubtitleSpec(now))
        assertTrue(failed.hasEnded(now))
        assertFalse(failed.shouldShowTiming(now))
        assertFalse(failed.canCancel(now))
    }

    @Test
    fun `a created proposal whose delivery failed stays listed as created and unavailable, as the payer may have it`() {
        val sent = PaykitSentRequest(
            id = "sent",
            payer = "pubkypayer",
            sats = 1_200uL,
            note = "Gym",
            createdAtMs = Instant.parse("2027-01-01T08:00:00Z").toEpochMilliseconds(),
            requestHash = "ab",
            record = "cd",
            status = PaykitSentRequest.Status.FAILED,
            frequency = SubscriptionFrequency.MONTHLY,
        )
        val failed = checkNotNull(sent.toSubscription())

        val sections = subscriptionSections(listOf(failed), now)

        assertEquals(listOf(failed), sections.created)
        assertEquals(emptyList(), sections.expired)
        assertEquals(R.string.wallet__payment_request_status_unavailable, failed.statusRes(now))
        assertEquals(R.string.wallet__payment_request_status_unavailable to null, failed.rowSubtitleSpec(now))
        assertFalse(failed.hasEnded(now))

        // Past its deadline, once its record was read unanswered.
        val overdue = sent.copy(expiresAtMs = Instant.parse("2027-01-02T08:00:00Z").toEpochMilliseconds())
        val lapsed = subscriptionSections(listOf(checkNotNull(overdue.toSubscription())), now)
        assertEquals(emptyList(), lapsed.created)
        assertEquals(emptyList(), lapsed.expired)
    }

    @Test
    fun `canceled subscription without an end date shows no timing`() {
        val canceled = subscription(RecurrenceUnit.MONTH)
            .copy(state = State.CANCELED)

        assertFalse(canceled.runsUntilPaidThrough(now))
        assertFalse(canceled.shouldShowTiming(now))
        assertEquals(R.string.subscriptions__expired, canceled.statusRes(now))
    }

    @Test
    fun `a subscription whose cancel isn't recorded reads pending, also once its paid period ended`() {
        val canceled = canceledWithPaidThrough().copy(isCancelUnrecorded = true)

        for (at in listOf(now, paidThrough)) {
            assertEquals(R.string.subscriptions__pending, canceled.statusRes(at), "$at")
            assertEquals(R.string.subscriptions__pending to null, canceled.rowSubtitleSpec(at), "$at")
            assertFalse(canceled.shouldShowTiming(at), "$at")
        }
    }

    @Test
    fun `an unrecorded cancel reads pending also for an unsupported frequency`() {
        val canceled = canceledWithPaidThrough().copy(
            recurrence = subscription(RecurrenceUnit.HOUR).recurrence,
            isCancelUnrecorded = true,
        )

        assertEquals(R.string.subscriptions__pending to null, canceled.rowSubtitleSpec(now))
    }

    @Test
    fun `active and ended subscriptions keep their status and timing`() {
        val active = subscription(RecurrenceUnit.MONTH)
        val fixedEnd = active.copy(
            recurrence = active.recurrence.copy(endsAt = Instant.parse("2027-06-01T08:00:00Z").ms),
        )
        val ended = active.copy(recurrence = active.recurrence.copy(endsAt = Instant.parse("2027-01-10T08:00:00Z").ms))

        assertEquals(R.string.subscriptions__active, active.statusRes(now))
        assertEquals(R.string.subscriptions__renews, active.timingTitleRes(now))
        assertEquals(
            R.string.subscriptions__renews_date to Instant.parse("2027-02-01T08:00:00Z"),
            active.rowSubtitleSpec(now),
        )
        assertEquals(R.string.subscriptions__expires, fixedEnd.timingTitleRes(now))
        assertEquals(R.string.subscriptions__expired, ended.statusRes(now))
        assertEquals(R.string.subscriptions__expired, ended.timingTitleRes(now))
    }

    @Test
    fun `a subscription Paykit pays nothing of reads unavailable, costs nothing and can still be canceled`() {
        val active = subscription(RecurrenceUnit.MONTH, amountSats = 500u)
        val unavailable = subscription(RecurrenceUnit.MONTH).copy(id = "unavailable", isUnavailable = true)
        val ended = unavailable.copy(
            recurrence = active.recurrence.copy(endsAt = Instant.parse("2027-01-10T08:00:00Z").ms),
        )

        val sections = subscriptionSections(listOf(active, unavailable), now)
        assertEquals(listOf(active), sections.active)
        assertEquals(listOf(unavailable), sections.expired)
        assertEquals(R.string.wallet__payment_request_status_unavailable, unavailable.statusRes(now))
        assertEquals(R.string.wallet__payment_request_status_unavailable to null, unavailable.rowSubtitleSpec(now))
        assertFalse(unavailable.shouldShowTiming(now))
        assertTrue(unavailable.canCancel(now))
        assertEquals(
            listOf(PaykitAmount(PaykitAsset.BTC, 500u)),
            subscriptionMonthlyCosts(listOf(active, unavailable), now),
        )
        assertEquals(R.string.subscriptions__expired, ended.statusRes(now))
        assertEquals(listOf(ended), subscriptionSections(listOf(ended), now).expired)
    }

    @Test
    fun `expired proposal with a future end date does not run until paid through`() {
        val expiredProposal = subscription(RecurrenceUnit.MONTH).let {
            it.copy(
                state = State.PROPOSAL_EXPIRED,
                recurrence = it.recurrence.copy(endsAt = Instant.parse("2027-06-01T08:00:00Z").ms),
            )
        }

        assertFalse(expiredProposal.runsUntilPaidThrough(now))
        assertEquals(R.string.subscriptions__expired, expiredProposal.timingTitleRes(now))
    }

    @Test
    fun `canceled subscription is listed as active until its paid period ends then as expired`() {
        val canceled = canceledWithPaidThrough()
        val active = subscription(RecurrenceUnit.MONTH).copy(id = "active")
        val subscriptions = listOf(canceled, active)

        val before = subscriptionSections(subscriptions, now)
        assertEquals(listOf(canceled, active), before.active)
        assertEquals(emptyList(), before.expired)

        val after = subscriptionSections(subscriptions, paidThrough)
        assertEquals(listOf(active), after.active)
        assertEquals(listOf(canceled), after.expired)
    }

    @Test
    fun `expired proposal is listed as expired only once the user had subscribed`() {
        val expiresAt = Instant.parse("2027-01-14T08:00:00Z")
        val proposal = subscription(RecurrenceUnit.MONTH)
            .copy(state = State.PROPOSED, proposalExpiresAt = expiresAt, wasAccepted = false)

        assertEquals(listOf(proposal), subscriptionSections(listOf(proposal), expiresAt - 1.seconds).proposals)
        val after = subscriptionSections(listOf(proposal), now)
        assertEquals(emptyList(), after.proposals)
        assertEquals(emptyList(), after.expired)
    }

    @Test
    fun `proposal Bitkit can't pay or answer now stays listed but can't be subscribed to`() {
        val proposal = subscription(RecurrenceUnit.MONTH).copy(state = State.PROPOSED, wasAccepted = false)
        val hourly = subscription(RecurrenceUnit.HOUR).copy(state = State.PROPOSED)

        assertTrue(proposal.isProposalActionable(now))
        for (it in listOf(hourly, proposal.copy(isAmountSupported = false), proposal.copy(isAnswerable = false))) {
            assertTrue(it.isProposalVisible(now))
            assertFalse(it.isProposalActionable(now))
        }
    }

    @Test
    fun `monthly cost counts a canceled subscription until its paid period ends`() {
        val canceled = canceledWithPaidThrough().copy(amount = PaykitAmount(PaykitAsset.BTC, 1_200u))

        assertEquals(1_200L, subscriptionMonthlyCosts(listOf(canceled), now).single().atomic.toLong())
        assertEquals(0L, subscriptionMonthlyCosts(listOf(canceled), paidThrough).single().atomic.toLong())
    }

    @Test
    fun `next transition includes the end of a canceled subscription's paid period`() {
        val canceled = canceledWithPaidThrough()

        assertEquals(paidThrough, nextSubscriptionTransition(listOf(canceled), now))
    }

    @Test
    fun `subscription payment confetti follows the settled rail`() {
        assertEquals(
            R.raw.confetti_purple,
            subscriptionConfettiResource(NewTransactionSheetType.LIGHTNING),
        )
        assertEquals(
            R.raw.confetti_orange,
            subscriptionConfettiResource(NewTransactionSheetType.ONCHAIN),
        )
        assertEquals(R.raw.confetti_purple, subscriptionConfettiResource(null))
    }

    private fun canceledWithPaidThrough() = subscription(RecurrenceUnit.MONTH).copy(
        state = State.CANCELED,
        paidPeriods = listOf(
            PaykitBillingPeriod(startsAt = Instant.parse("2027-01-01T08:00:00Z"), endsAt = paidThrough),
        ),
    )

    private fun subscription(
        unit: RecurrenceUnit,
        every: Int = 1,
        amountSats: ULong = 100_000u,
    ) = PaykitSubscription(
        id = "subscription",
        counterparty = "pubkypayee",
        amount = PaykitAmount(PaykitAsset.BTC, amountSats),
        note = "Subscription",
        proposalExpiresAt = null,
        recurrence = Recurrence(
            every = every.toULong(),
            unit = unit,
            anchor = Instant.parse("2027-01-01T08:00:00Z").ms,
            startsAt = Instant.parse("2027-01-01T08:00:00Z").ms,
            endsAt = null,
        ),
        state = State.ACTIVE,
        paidPeriods = emptyList(),
    )

    private val Instant.ms: ULong get() = toEpochMilliseconds().toULong()

    /** Paykit's `billingPeriodAt`: the time between two anchor boundaries, the first period from the start on. */
    private fun billingPeriodAt(recurrence: Recurrence, at: ULong): BillingPeriod? {
        if (at < recurrence.startsAt || recurrence.endsAt?.let { at >= it } == true) return null
        val anchor = JavaInstant.ofEpochMilli(recurrence.anchor.toLong()).atZone(ZoneOffset.UTC)
        fun boundary(index: Long): ULong = anchor.plusUnits(recurrence, index).toInstant().toEpochMilli().toULong()
        val next = generateSequence(0L) { it + 1 }.first { boundary(it) > at }
        val start = maxOf(boundary(next - 1), recurrence.startsAt)
        return BillingPeriod(start, recurrence.endsAt?.let { minOf(it, boundary(next)) } ?: boundary(next))
    }

    private fun ZonedDateTime.plusUnits(recurrence: Recurrence, index: Long): ZonedDateTime {
        val count = index * recurrence.every.toLong()
        return when (recurrence.unit) {
            RecurrenceUnit.MINUTE -> plusMinutes(count)
            RecurrenceUnit.HOUR -> plusHours(count)
            RecurrenceUnit.DAY -> plusDays(count)
            RecurrenceUnit.WEEK -> plusWeeks(count)
            RecurrenceUnit.MONTH -> plusMonths(count)
            RecurrenceUnit.YEAR -> plusYears(count)
        }
    }
}
