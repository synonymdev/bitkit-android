package to.bitkit.ui.screens.paymentrequests

import com.synonym.paykit.Amount
import com.synonym.paykit.RequestId
import org.junit.Test
import to.bitkit.R
import to.bitkit.models.PaykitAmount
import to.bitkit.models.PaykitAsset
import to.bitkit.services.paykit.LegacyPaykitPayment
import to.bitkit.services.paykit.LegacyPaykitPayment.Kind
import to.bitkit.services.paykit.PaykitIncomingRequest
import to.bitkit.services.paykit.PaykitMethodAttempt
import to.bitkit.services.paykit.PaykitSentRequest
import to.bitkit.services.paykit.PaykitStopReason
import to.bitkit.services.paykit.PaykitUsdtReceived
import to.bitkit.ui.theme.Colors
import java.time.Instant
import java.time.ZoneOffset
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PaymentRequestPresentationTest {
    private companion object {
        const val PUBLIC_KEY = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
        const val NOW = "2027-01-15T08:00:00Z"
        const val LATER = "2027-01-15T08:00:01Z"

        fun ms(time: String) = Instant.parse(time).toEpochMilli()

        fun incoming(status: PaykitIncomingRequest.Status, hash: Byte = 1) = PaykitIncomingRequest(
            id = RequestId(ByteArray(32), ByteArray(32) { hash }),
            payee = PUBLIC_KEY,
            amount = Amount("btc", "0.000025"),
            note = "Dinner",
            createdAtMs = 0L,
            expiresAtMs = null,
            status = status,
            manualOnly = false,
        )

        fun sent(status: PaykitSentRequest.Status, id: String = "sent", createdAt: String = NOW) = PaykitSentRequest(
            id = id,
            payer = PUBLIC_KEY,
            sats = 2_500uL,
            note = "Lunch",
            createdAtMs = ms(createdAt),
            status = status,
        )
    }

    @Test
    fun `unpaid request amounts are not signed as money movement`() {
        val received = PaykitIncomingRequest.Status.entries - PaykitIncomingRequest.Status.PAID
        val sent = PaykitSentRequest.Status.entries - PaykitSentRequest.Status.PAID

        received.forEach { assertEquals("", PaymentRequestItem.from(incoming(it)).amountPrefix, "$it") }
        sent.forEach { assertEquals("", PaymentRequestItem.from(sent(it), ms(NOW)).amountPrefix, "$it") }
    }

    @Test
    fun `a payment of 3_2 shows its amount and date among the ended requests`() {
        val items = (LegacyPaykitPayment.Kind.entries - Kind.FAILED).associateWith {
            PaymentRequestItem.from("$it", LegacyPaykitPayment(PUBLIC_KEY, "12.34", "usd", ms(NOW), it))
        }

        val prefixes = items.mapValues { it.value.amountPrefix }
        assertEquals(mapOf(Kind.PAID to "-", Kind.PENDING to "", Kind.RECEIVED to "+"), prefixes)
        val pending = R.string.wallet__payment_request_pending
        val statuses = items.mapValues { it.value.amountStatusRes }
        assertEquals(mapOf(Kind.PAID to null, Kind.PENDING to pending, Kind.RECEIVED to null), statuses)
        items.values.forEach {
            assertEquals(PaykitAmount(PaykitAsset.USD, 1_234uL), it.amount)
            assertEquals("", it.note)
            assertNull(it.paidWith)
            assertNull(it.payable)
            assertFalse(it.isAutoPaid)
            // The card shows the note, or the date without one, unless a status takes that place.
            assertTrue(it.isPaid || it.isUnconfirmed)
        }
        val automatic = LegacyPaykitPayment(PUBLIC_KEY, "1", "usd", ms(NOW), Kind.PAID, "Coffee", isAutoPaid = true)
        with(PaymentRequestItem.from("automatic", automatic)) {
            assertEquals("Coffee", note)
            assertTrue(isAutoPaid)
            assertNull(payable)
        }
        val sections = PaymentRequestSections.from(
            items.values + PaymentRequestItem.from(sent(PaykitSentRequest.Status.PAID, createdAt = LATER), ms(LATER)),
            ms(LATER),
        )
        assertTrue(sections.active.isEmpty())
        val history = sections.history.flatMap { it.second }.map { it.key }
        assertEquals(listOf("sent", "PAID", "PENDING", "RECEIVED"), history)
    }

    @Test
    fun `paid request amounts preserve their movement direction`() {
        assertEquals("-", PaymentRequestItem.from(incoming(PaykitIncomingRequest.Status.PAID)).amountPrefix)
        assertEquals("+", PaymentRequestItem.from(sent(PaykitSentRequest.Status.PAID), ms(NOW)).amountPrefix)
    }

    @Test
    fun `a reported payment that isn't credited shows what arrived, but not as paid`() {
        val request = sent(PaykitSentRequest.Status.PROOF_RECEIVED).copy(
            usdCents = 1_000uL,
            usdtUnits = 10_000_000uL,
            expiresAtMs = ms(NOW),
        )
        fun item(units: ULong, receivedAt: String) = PaymentRequestItem.from(
            request.copy(usdtReceived = PaykitUsdtReceived("0xab:1", units, ms(receivedAt))),
            ms(NOW),
        )

        val partial = item(4_000_000uL, NOW)
        val late = item(10_000_000uL, "2027-01-16T08:00:01Z")

        assertEquals(R.string.wallet__payment_request_underpaid, partial.amountStatusRes)
        assertEquals(4_000_000uL, partial.receivedUsdtUnits)
        assertEquals(R.string.wallet__payment_request_after_expiry, late.amountStatusRes)
        assertEquals(10_000_000uL, late.receivedUsdtUnits)
        listOf(partial, late, PaymentRequestItem.from(request, ms(NOW))).forEach {
            assertFalse(it.isPaid)
            assertTrue(it.isUnconfirmed)
            assertEquals("", it.amountPrefix)
        }
    }

    @Test
    fun `live pending incoming request shows waiting status`() {
        val payable = PaymentRequestItem.from(incoming(PaykitIncomingRequest.Status.PAYABLE))

        assertEquals(R.string.wallet__payment_request_waiting, payable.statusRes)
        assertTrue(payable.isActive)
        assertEquals(payable.key, payable.payable?.key)
    }

    @Test
    fun `a request that may be paid already is not offered`() {
        val request = incoming(PaykitIncomingRequest.Status.PAYABLE)

        val checked = PaymentRequestItem.from(request, needsCheck = true)
        assertEquals(R.string.wallet__payment_request_needs_check, checked.statusRes)
        assertFalse(checked.isActive)
        assertNull(checked.payable)
    }

    @Test
    fun `a request an allowance pays shows only once the user has to look after its payment`() {
        val request = incoming(PaykitIncomingRequest.Status.BEING_PAID).copy(awaitsAutomaticPayment = true)

        assertTrue(PaymentRequestItem.from(request).isUnlisted)
        assertFalse(PaymentRequestItem.from(request, needsCheck = true).isUnlisted)
    }

    @Test
    fun `a sent request shows pending with its amount until it is paid, declined, canceled or expired`() {
        val pending = R.string.wallet__payment_request_pending
        val expected = mapOf(
            PaykitSentRequest.Status.SENDING to pending,
            PaykitSentRequest.Status.REQUESTED to pending,
            PaykitSentRequest.Status.PROOF_RECEIVED to pending,
            PaykitSentRequest.Status.PAID to null,
            PaykitSentRequest.Status.DECLINED to null,
            PaykitSentRequest.Status.CANCELLED to null,
        )

        expected.forEach { (status, res) ->
            assertEquals(res, PaymentRequestItem.from(sent(status), ms(NOW)).amountStatusRes, "$status")
        }
        val expired = PaymentRequestItem.from(
            sent(PaykitSentRequest.Status.REQUESTED).copy(expiresAtMs = ms(NOW)),
            ms(NOW),
        )
        assertNull(expired.amountStatusRes)
        assertFalse(expired.isActive)
        assertEquals(R.string.wallet__payment_request_status_expired, expired.statusRes)
    }

    @Test
    fun `the other side's reason is one trimmed line, held to a note's length and left out when empty`() {
        assertEquals("Sold out", PaykitStopReason.of(" Sold out\n"))
        assertEquals("Sold out  today", PaykitStopReason.of("Sold\u0000out\r\ntoday"))
        assertEquals("a".repeat(256), PaykitStopReason.of("a".repeat(5_000)))
        assertEquals("🎉".repeat(256), PaykitStopReason.of("🎉".repeat(300)))
        assertNull(PaykitStopReason.of("  "))
        assertNull(PaykitStopReason.of(null))
    }

    @Test
    fun `usdt that arrived for a sent request says how it counts and how much it was`() {
        val request = sent(PaykitSentRequest.Status.PROOF_RECEIVED).copy(usdtUnits = 5_000_000uL)
        fun item(units: ULong, receivedAtMs: Long = ms(NOW)) = PaymentRequestItem.from(
            request.copy(usdtReceived = PaykitUsdtReceived("0xab:1", units, receivedAtMs)),
            ms(NOW),
        )

        val uncredited = item(5_000_000uL)
        assertEquals(R.string.wallet__payment_request_pending, uncredited.amountStatusRes)
        assertNull(uncredited.receivedUsdtUnits)
        assertNull(uncredited.paidWith)

        val paid = PaymentRequestItem.from(
            request.copy(
                status = PaykitSentRequest.Status.PAID,
                usdtReceived = PaykitUsdtReceived("0xab:1", 5_000_000uL, ms(NOW)),
                receiptMsgId = "receipt",
            ),
            ms(NOW),
        )
        assertEquals(R.string.wallet__payment_request_payment_verified, paid.amountStatusRes)
        assertEquals(5_000_000uL, paid.receivedUsdtUnits)
        assertEquals(PaykitMethodAttempt.Rail.USDT, paid.paidWith)
        assertEquals(R.string.wallet__payment_request_underpaid, item(1uL).amountStatusRes)
        assertEquals(R.string.wallet__payment_request_before_request, item(1uL, receivedAtMs = 0L).amountStatusRes)
        assertNull(PaymentRequestItem.from(request, ms(NOW)).receivedUsdtUnits)

        val paidInBitcoin = request.copy(
            status = PaykitSentRequest.Status.PAID,
            paidWith = PaykitMethodAttempt.Rail.LIGHTNING,
            usdtReceived = PaykitUsdtReceived("0xab:1", 1uL, ms(NOW)),
        )
        assertNull(PaymentRequestItem.from(paidInBitcoin, ms(NOW)).amountStatusRes)

        // Paykit's receipt says that USDT paid it, though bitcoin arrived too.
        val paidInBoth = PaymentRequestItem.from(paidInBitcoin.copy(receiptMsgId = "receipt"), ms(NOW))
        assertEquals(R.string.wallet__payment_request_payment_verified, paidInBoth.amountStatusRes)
        assertEquals(PaykitMethodAttempt.Rail.USDT, paidInBoth.paidWith)
    }

    @Test
    fun `requests that wait come first, all newest first under when they were requested`() {
        val payable = PaymentRequestItem.from(
            incoming(PaykitIncomingRequest.Status.PAYABLE).copy(createdAtMs = ms("2027-01-14T08:00:00Z")),
        )
        val received = PaymentRequestItem.from(
            incoming(PaykitIncomingRequest.Status.PAID, hash = 2).copy(createdAtMs = ms("2027-01-13T08:00:00Z")),
        )
        val open = PaymentRequestItem.from(sent(PaykitSentRequest.Status.REQUESTED, "open"), ms(NOW))
        val old = PaymentRequestItem.from(sent(PaykitSentRequest.Status.PAID, "old", "2020-03-02T08:00:00Z"), ms(NOW))
        val first = PaymentRequestItem.from(sent(PaykitSentRequest.Status.PAID, "first"), ms(NOW))
        val second = PaymentRequestItem.from(
            sent(PaykitSentRequest.Status.DECLINED, "second", "2027-01-15T08:00:01Z"),
            ms(NOW),
        )

        val sections = PaymentRequestSections.from(listOf(payable, received, open, old, first, second), ms(NOW))

        assertEquals(listOf(open, payable), sections.active)
        assertEquals(
            listOf(
                PaymentRequestPeriod.Today to listOf(second, first),
                PaymentRequestPeriod.ThisWeek to listOf(received),
                PaymentRequestPeriod.Earlier to listOf(old),
            ),
            sections.history,
        )
    }

    @Test
    fun `a request falls into the first period that holds its day`() {
        fun period(time: String?) = PaymentRequestPeriod.of(time?.let(::ms), ms(NOW), ZoneOffset.UTC, Locale.UK)

        assertEquals(PaymentRequestPeriod.Today, period("2027-01-15T00:00:00Z"))
        assertEquals(PaymentRequestPeriod.ThisWeek, period("2027-01-14T23:59:59Z"))
        assertEquals(PaymentRequestPeriod.ThisWeek, period("2027-01-11T00:00:00Z"))
        assertEquals(PaymentRequestPeriod.ThisMonth, period("2027-01-10T23:59:59Z"))
        assertEquals(PaymentRequestPeriod.Earlier, period("2026-12-31T23:59:59Z"))
        assertEquals(PaymentRequestPeriod.Earlier, period(null))
        assertEquals(
            PaymentRequestPeriod.ThisYear,
            PaymentRequestPeriod.of(ms("2027-01-15T08:00:00Z"), ms("2027-03-15T08:00:00Z"), ZoneOffset.UTC, Locale.UK),
        )
    }

    @Test
    fun `a paid payment has the color of its rail, and purple where the rail is unknown`() {
        val unknown: PaykitMethodAttempt.Rail? = null

        assertEquals(Colors.Usdt, PaykitMethodAttempt.Rail.USDT.colors().icon)
        assertEquals(Colors.Brand, PaykitMethodAttempt.Rail.ONCHAIN.colors().icon)
        assertEquals(Colors.Purple, PaykitMethodAttempt.Rail.LIGHTNING.colors().icon)
        assertEquals(RailColors(Colors.Purple, Colors.Purple16), unknown.colors())
        assertEquals(RailColors(Colors.Brand, Colors.Brand16), unknown.colors(isPaid = false))
    }
}
