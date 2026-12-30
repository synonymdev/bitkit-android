package to.bitkit.services.paykit

import com.synonym.paykit.Amount
import com.synonym.paykit.BillingPeriod
import com.synonym.paykit.ConversionRate
import com.synonym.paykit.PaymentRefusal
import com.synonym.paykit.RequestConversion
import com.synonym.paykit.RequestId
import org.junit.Test
import org.mockito.kotlin.mock
import to.bitkit.models.MethodId
import to.bitkit.models.PaykitAmount
import to.bitkit.models.PaykitAsset
import to.bitkit.services.paykit.PaykitSubscription.State
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class PaykitSubscriptionTest {
    companion object {
        private val PERIOD = BillingPeriod(0uL, 10uL)
    }

    private val request = PaykitIncomingRequest(
        id = RequestId(ByteArray(32) { 1 }, ByteArray(32) { 2 }),
        payee = "payee",
        amount = PaykitBitcoin.amount(1_200uL),
        note = "Gym",
        createdAtMs = 0L,
        expiresAtMs = null,
        status = PaykitIncomingRequest.Status.PAYABLE,
        manualOnly = false,
        recurrence = SubscriptionFrequency.MONTHLY.recurrence(0L),
    )

    private val sent = PaykitSentRequest(
        id = "sent",
        payer = "payer",
        sats = 1_200uL,
        note = "Gym",
        createdAtMs = 0L,
        frequency = SubscriptionFrequency.MONTHLY,
    )

    @Test
    fun `a failed proposal was never sent only while Paykit has no record of it`() {
        val failed = sent.copy(status = PaykitSentRequest.Status.FAILED)

        val cases = listOf(
            failed to true,
            // Paykit kept it and the server then refused it.
            failed.copy(requestHash = "ab") to true,
            failed.copy(requestHash = "ab", record = "cd") to false,
            sent to false,
        )
        for ((order, wasNeverSent) in cases) {
            val subscription = checkNotNull(order.toSubscription())
            assertEquals(order.status == PaykitSentRequest.Status.FAILED, subscription.hasFailed)
            assertEquals(wasNeverSent, subscription.wasNeverSent)
        }
    }

    @Test
    fun `a created proposal can be withdrawn while the payer may have it`() {
        val now = Instant.fromEpochMilliseconds(0L)
        val failed = sent.copy(status = PaykitSentRequest.Status.FAILED)

        fun canCancel(order: PaykitSentRequest) = checkNotNull(order.toSubscription()).canCancel(now)

        assertTrue(canCancel(sent.copy(status = PaykitSentRequest.Status.REQUESTED)))
        val undelivered = failed.copy(requestHash = "ab", record = "cd")
        assertTrue(canCancel(undelivered), "The payer may have it")
        assertFalse(canCancel(failed), "It never went out")
        assertFalse(canCancel(failed.copy(requestHash = "ab")), "Paykit has no record of it")

        val overdue = undelivered.copy(expiresAtMs = 0L)
        val unread = checkNotNull(overdue.copy(isRecordUnloaded = true).toSubscription())
        assertTrue(unread.isCreatedVisible(now), "Its record may still say that it was accepted")
        assertFalse(unread.canCancel(now), "Too late to answer it")
        assertFalse(checkNotNull(overdue.toSubscription()).isCreatedVisible(now), "Read unanswered since")
    }

    @Test
    fun `metadata a payer reads is what the payee wrote`() {
        val metadata = PaykitSubscriptionMetadata(
            description = "Every\nweek",
            benefits = listOf("Sauna"),
            iconUri = "pubky://icon",
        )

        val json = metadata.toJson("Gym \"Fit\"")

        assertEquals(metadata, PaykitSubscriptionMetadata.parse(json))
        assertEquals("Gym \"Fit\"", payeeNote(json.encodeToByteArray(), label = "shop", paymentReference = "id"))
    }

    @Test
    fun `metadata Bitkit can't read is left out`() {
        val nothing = PaykitSubscriptionMetadata()
        listOf(null, "", "{", "[]", "\"text\"", "{\"note\":{}}", "{\"note\":\" \"}").forEach {
            assertEquals(nothing, PaykitSubscriptionMetadata.parse(it), "$it")
        }
        val otherVersion = """{"note":"Gym","subscription":{"version":2,"description":"New"}}"""
        assertEquals(nothing, PaykitSubscriptionMetadata.parse(otherVersion))
        val wrongTypes = """
            {"note":"Gym","subscription":{"version":1,"description":[],"benefits":"none","icon_uri":"https://icon"}}
        """
        assertEquals(nothing, PaykitSubscriptionMetadata.parse(wrongTypes))
    }

    @Test
    fun `metadata longer than Bitkit sends is cut`() {
        val long = "a".repeat(5_000)
        val metadata = PaykitSubscriptionMetadata.parse(
            PaykitSubscriptionMetadata(description = long, benefits = List(50) { long }).toJson("Gym")
        )

        assertEquals(PaykitSubscriptionMetadata.MAX_DESCRIPTION_LENGTH, metadata.description?.length)
        assertEquals(8, metadata.benefits.size)
        assertEquals(160, metadata.benefits.first().length)
    }

    @Test
    fun `each status of a received request has its state`() {
        val proposed = mapOf(
            PaykitIncomingRequest.Status.PAYABLE to State.PROPOSED,
            PaykitIncomingRequest.Status.HELD to State.PROPOSED,
            PaykitIncomingRequest.Status.DECLINED to State.REJECTED,
            PaykitIncomingRequest.Status.EXPIRED to State.PROPOSAL_EXPIRED,
            PaykitIncomingRequest.Status.CANCELLED to State.CANCELED,
        )
        proposed.forEach { (status, state) ->
            assertEquals(state, request.copy(status = status).toSubscription()?.state, "$status")
        }
        val accepted = mapOf(
            PaykitIncomingRequest.Status.PAYABLE to State.ACTIVE,
            PaykitIncomingRequest.Status.BEING_PAID to State.ACTIVE,
            PaykitIncomingRequest.Status.MAY_BE_PAID to State.ACTIVE,
            PaykitIncomingRequest.Status.PAID to State.ACTIVE,
            PaykitIncomingRequest.Status.CANCELLED to State.ENDED,
        )
        accepted.forEach { (status, state) ->
            val subscription = assertNotNull(request.copy(status = status, isSubscribed = true).toSubscription())
            assertEquals(state, subscription.state, "$status")
            assertTrue(subscription.wasAccepted)
        }
    }

    @Test
    fun `a one-time request and an amount Bitkit can't show are no subscription`() {
        assertNull(request.copy(recurrence = null).toSubscription())
        assertNull(request.copy(amount = Amount("eur", "1")).toSubscription())
        assertNull(sent.copy(frequency = null).toSubscription())
    }

    @Test
    fun `only an amount this wallet can pay is supported`() {
        val usdt = request.copy(amount = PaykitUsdtProfile.amount(1_000_000uL))
        val usd = request.copy(amount = Amount("usd", "5"))

        assertEquals(true, request.toSubscription()?.isAmountSupported)
        assertEquals(true, usdt.toSubscription(isUsdtEnabled = true)?.isAmountSupported)
        assertEquals(false, usdt.toSubscription(isUsdtEnabled = false)?.isAmountSupported)
        assertEquals(false, usd.toSubscription(isUsdtEnabled = true)?.isAmountSupported)
        assertEquals(PaykitAmount(PaykitAsset.USD, 500uL), usd.toSubscription()?.amount)
    }

    @Test
    fun `a price with a fraction of a sat is shown rounded up and can be accepted`() {
        val fraction = assertNotNull(request.copy(amount = Amount("btc", "0.000000015")).toSubscription())

        assertEquals(PaykitAmount(PaykitAsset.BTC, 2uL), fraction.amount)
        assertTrue(fraction.isProposalActionable(Instant.fromEpochMilliseconds(0)))
        // Lightning goes no further than a thousandth of a sat, and USDT than a millionth.
        assertNull(request.copy(amount = Amount("btc", "0.000000000001")).toSubscription())
        assertNull(request.copy(amount = Amount("usdt", "1.0000001")).toSubscription(isUsdtEnabled = true))
    }

    @Test
    fun `a dollar proposal like Bitkit's own can be accepted while USDT can pay it`() {
        val usd = request.copy(
            amount = Amount("usd", "5"),
            acceptedEndpointIdentifiers = listOf(MethodId.UsdtArbitrum.rawValue),
            conversion = RequestConversion.Fixed(listOf(ConversionRate(PaykitAsset.USDT.code, "1"))),
        )

        val shown = assertNotNull(usd.toSubscription(isUsdtEnabled = true))

        assertTrue(shown.isProposalActionable(Instant.fromEpochMilliseconds(0)))
        assertTrue(shown.takesOnlyUsdt)
        val withSavings = listOf(MethodId.P2wpkh.rawValue, MethodId.UsdtArbitrum.rawValue)
        assertEquals(false, shown.copy(acceptedEndpointIdentifiers = withSavings).takesOnlyUsdt)
        assertEquals(false, usd.toSubscription(isUsdtEnabled = false)?.isAmountSupported)
    }

    @Test
    fun `an amount in another asset is supported only at a rate the payee gives`() {
        val bolt11 = MethodId.Bolt11.rawValue
        val usd = request.copy(amount = Amount("usd", "5"), acceptedEndpointIdentifiers = listOf(bolt11))
        fun rate(asset: String) = RequestConversion.Fixed(listOf(ConversionRate(asset, "0.00001")))
        fun isSupported(request: PaykitIncomingRequest) =
            request.toSubscription(isUsdtEnabled = true)?.isAmountSupported

        assertEquals(true, isSupported(usd.copy(conversion = rate("btc"))))
        assertEquals(true, isSupported(usd.copy(conversion = rate("btc-lightning"))))
        assertEquals(true, isSupported(usd.copy(conversion = RequestConversion.PerPeriod)))
        assertEquals(false, isSupported(usd.copy(conversion = rate("btc-regtest"))))
        assertEquals(false, isSupported(usd.copy(conversion = rate("usdt"))))
    }

    @Test
    fun `a price in USDT is supported only in USDT, also with a rate for bitcoin`() {
        val usdt = request.copy(
            amount = PaykitUsdtProfile.amount(1_000_000uL),
            conversion = RequestConversion.Fixed(listOf(ConversionRate("btc", "0.00001"))),
        )
        fun isSupported(endpoint: MethodId) = usdt.copy(acceptedEndpointIdentifiers = listOf(endpoint.rawValue))
            .toSubscription(isUsdtEnabled = true)?.isAmountSupported

        assertEquals(false, isSupported(MethodId.Bolt11))
        assertEquals(false, isSupported(MethodId.P2wpkh))
        assertEquals(true, isSupported(MethodId.UsdtArbitrum))
    }

    @Test
    fun `endpoints for all periods are supported only if one of them can be paid again`() {
        fun isSupported(vararg endpoints: MethodId, isUsdtEnabled: Boolean = true) = request.copy(
            sharedEndpoints = endpoints.map { it.rawValue },
            conversion = RequestConversion.Fixed(listOf(ConversionRate("usdt", "100000"))),
        ).toSubscription(isUsdtEnabled)?.isAmountSupported

        assertEquals(false, isSupported(MethodId.Bolt11, MethodId.P2wpkh))
        assertEquals(true, isSupported(MethodId.Bolt11, MethodId.Lnurl))
        assertEquals(true, isSupported(MethodId.P2wpkh, MethodId.UsdtArbitrum))
        assertEquals(false, isSupported(MethodId.P2wpkh, MethodId.UsdtArbitrum, isUsdtEnabled = false))
    }

    @Test
    fun `an amount none of the accepted ways takes is not supported`() {
        val usdtOnly = request.copy(acceptedEndpointIdentifiers = listOf(MethodId.UsdtArbitrum.rawValue))
        val unknown = request.copy(acceptedEndpointIdentifiers = listOf("btc-ark-address"))

        assertEquals(false, usdtOnly.toSubscription(isUsdtEnabled = true)?.isAmountSupported)
        assertEquals(false, unknown.toSubscription(isUsdtEnabled = true)?.isAmountSupported)
    }

    @Test
    fun `a proposal held after a restore is shown, one that takes no answer isn't until the user is subscribed`() {
        val held = request.copy(status = PaykitIncomingRequest.Status.HELD, held = mock<PaymentRefusal>())
        val unavailable = request.copy(status = PaykitIncomingRequest.Status.UNAVAILABLE)

        val shown = assertNotNull(held.toSubscription())
        assertTrue(shown.isProposalActionable(Instant.fromEpochMilliseconds(0)) && shown.isHeldAfterRestore)
        assertNull(unavailable.toSubscription())
        val subscribed = assertNotNull(unavailable.copy(isSubscribed = true).toSubscription())
        assertEquals(State.ACTIVE, subscribed.state)
        assertTrue(subscribed.isUnavailable)
    }

    @Test
    fun `a proposal another phone goes on with, or that is unread, stays shown but takes no answer`() {
        val shown = assertNotNull(request.copy(isUnread = true).toSubscription())

        assertTrue(shown.isProposalVisible(Instant.fromEpochMilliseconds(0)))
        assertFalse(shown.isProposalActionable(Instant.fromEpochMilliseconds(0)))
        assertTrue(assertNotNull(request.toSubscription()).isProposalActionable(Instant.fromEpochMilliseconds(0)))
    }

    @Test
    fun `a proposal past its expiry stays shown until the list is complete, but takes no answer`() {
        val expiry = Instant.fromEpochMilliseconds(1)
        val proposals = listOf(
            assertNotNull(request.copy(expiresAtMs = 1L).toSubscription()),
            assertNotNull(sent.copy(expiresAtMs = 1L).toSubscription()),
        )
        for (proposal in proposals) {
            assertFalse(proposal.isProposalVisible(expiry))
            assertTrue(proposal.isExpired(expiry))

            val behind = proposal.copy(mayBeBehind = true)
            assertTrue(behind.isProposalVisible(expiry))
            assertFalse(behind.isExpired(expiry))
            assertFalse(behind.isProposalActionable(expiry))
            assertFalse(behind.canCancel(expiry))
        }
    }

    @Test
    fun `a subscription is named by its note, and a paid period knows its method`() {
        val subscription = assertNotNull(
            request.copy(
                paidPeriods = listOf(PERIOD),
                periodsPaidWith = mapOf(PERIOD to PaykitMethodAttempt.Rail.LIGHTNING),
            ).toSubscription()
        )

        assertEquals("Gym", subscription.note)
        assertNull(request.copy(note = "").toSubscription()?.note)
        assertEquals(
            mapOf(PERIOD.toPaykitBillingPeriod() to PaykitMethodAttempt.Rail.LIGHTNING),
            subscription.paidWith,
        )
        assertTrue(subscription.wasAccepted)
    }

    @Test
    fun `a paid period of a created subscription went the one way its terms accept`() {
        val period = PERIOD.toPaykitBillingPeriod()
        val created = assertNotNull(sent.toSubscription()).copy(paidPeriods = listOf(period))
        fun rail(vararg methods: MethodId) =
            created.copy(acceptedEndpointIdentifiers = methods.map { it.rawValue }).railOf(period)

        assertEquals(PaykitMethodAttempt.Rail.ONCHAIN, rail(MethodId.P2wpkh, MethodId.P2tr))
        assertEquals(PaykitMethodAttempt.Rail.LIGHTNING, rail(MethodId.Bolt11, MethodId.Lnurl))
        assertEquals(PaykitMethodAttempt.Rail.USDT, rail(MethodId.UsdtArbitrum))
        assertNull(rail(MethodId.Bolt11, MethodId.P2wpkh))
        assertNull(rail())
        val unpaid = created.copy(
            acceptedEndpointIdentifiers = listOf(MethodId.Bolt11.rawValue),
            paidPeriods = emptyList(),
        )
        assertNull(unpaid.railOf(period))
    }

    @Test
    fun `each status of a created subscription has its state`() {
        val states = mapOf(
            PaykitSentRequest.Status.SENDING to State.PROPOSED,
            PaykitSentRequest.Status.REQUESTED to State.PROPOSED,
            PaykitSentRequest.Status.ACCEPTED to State.ACTIVE,
            PaykitSentRequest.Status.PROOF_RECEIVED to State.ACTIVE,
            PaykitSentRequest.Status.PAID to State.ACTIVE,
            PaykitSentRequest.Status.DECLINED to State.REJECTED,
            PaykitSentRequest.Status.FAILED to State.REJECTED,
            PaykitSentRequest.Status.CANCELLED to State.CANCELED,
        )
        assertEquals(PaykitSentRequest.Status.entries.toSet(), states.keys)
        states.forEach { (status, state) ->
            val subscription = assertNotNull(sent.copy(status = status).toSubscription())
            assertEquals(state, subscription.state, "$status")
            assertTrue(subscription.isCreatedByUser)
            val isDelivered = status != PaykitSentRequest.Status.SENDING && status != PaykitSentRequest.Status.FAILED
            assertEquals(isDelivered, subscription.isDelivered, "$status")
            assertEquals(status == PaykitSentRequest.Status.FAILED, subscription.hasFailed, "$status")
        }
        assertFalse(assertNotNull(sent.toSubscription()).isPayer)
    }
}
