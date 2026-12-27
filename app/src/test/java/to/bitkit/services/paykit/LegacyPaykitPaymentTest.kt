package to.bitkit.services.paykit

import com.synonym.bitkitcore.LegacyPaykitBackup
import com.synonym.bitkitcore.LegacyPaykitPaymentAttempt
import com.synonym.bitkitcore.LegacyPaykitPaymentOutcome
import com.synonym.bitkitcore.LegacyPaykitReceipt
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement
import org.junit.Test
import to.bitkit.models.PubkyPublicKeyFormat
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LegacyPaykitPaymentTest {
    private companion object {
        val ALICE = PubkyPublicKeyFormat.fromBytes(ByteArray(32) { 1 })!!
        val BOB = PubkyPublicKeyFormat.fromBytes(ByteArray(32) { 2 })!!
        val JUNE = "2026-06-01T00:00:00Z" to "2026-07-01T00:00:00Z"
        val JULY = "2026-07-01T00:00:00Z" to "2026-08-01T00:00:00Z"

        /** [JUNE] written another way. */
        val SAME_JUNE = "2026-06-01T02:00:00+02:00" to "2026-06-30T20:00:00-04:00"

        fun state(attempts: List<LegacyPaykitPaymentAttempt> = emptyList(), vararg receipts: LegacyPaykitReceipt) =
            LegacyPaykitBackup(emptyList(), emptyList(), attempts, receipts.toList())

        fun LegacyPaykitBackup.kinds() = payments().mapValues { it.value.kind }
    }

    @Test
    fun `a payment keeps its contact, its amount as written and its time cut to milliseconds`() {
        val old = state(
            listOf(legacyAttempt("a", ALICE, amount = "0.00015", asset = "btc", at = "2026-06-23T08:30:00.250999Z"))
        )

        val kind = LegacyPaykitPayment.Kind.PAID
        val payment = LegacyPaykitPayment(ALICE, "0.00015", "btc", 1_782_203_400_250, kind, paidFor = "request-a")
        assertEquals(mapOf("a" to payment), old.payments())
        assertEquals(
            Json.parseToJsonElement(
                """{"contact":"$ALICE","value":"0.00015","asset":"btc","at":1782203400250,"kind":"paid"}"""
            ),
            Json.encodeToJsonElement(payment.copy(paidFor = "")),
        )
    }

    @Test
    fun `only a payment made tells what for, a request or one period of a subscription`() {
        val open = LegacyPaykitPaymentOutcome.UNRESOLVED
        val old = state(
            listOf(
                legacyAttempt("once", ALICE, "r1"),
                legacyAttempt("june", ALICE, "r2", JUNE),
                legacyAttempt("confirmed", ALICE, "r2", JULY, outcome = open),
                legacyAttempt("open", ALICE, "r3", outcome = open),
                legacyAttempt("failed", ALICE, "r4", outcome = FAILED),
            ),
            legacyReceipt("receipt", ALICE, "r2", JULY),
            legacyReceipt("no attempt", BOB, "r2", SAME_JUNE),
            legacyReceipt("no times", BOB, "r6", "June" to "July"),
            legacyReceipt("without a request", ALICE, request = null),
            legacyReceipt("received", BOB, "r5", preparedLocally = true),
        )

        assertEquals(
            mapOf(
                "once" to "r1",
                "june" to "r2|1780272000000|1782864000000",
                "confirmed" to "r2|1782864000000|1785542400000",
                "no attempt" to "r2|1780272000000|1782864000000",
                "no times" to "r6|June|July",
            ),
            old.payments().mapValues { it.value.paidFor }.filterValues { it.isNotEmpty() },
        )
    }

    @Test
    fun `a payment keeps its note, and that an Allowance made it, however old it is`() {
        val old = state(
            listOf(
                legacyAttempt("period", ALICE, "r", JUNE, isAutomatic = true, note = "Coffee club"),
                legacyAttempt("by hand", ALICE, note = "Lunch"),
                legacyAttempt("no message", ALICE),
                legacyAttempt("open", ALICE, outcome = LegacyPaykitPaymentOutcome.UNRESOLVED, isAutomatic = true),
            ),
            legacyReceipt("received", BOB, preparedLocally = true, note = "Concert tickets"),
        )

        val shown = old.payments().mapValues { (_, payment) -> payment.note to payment.isAutoPaid }

        assertEquals(
            mapOf(
                "period" to ("Coffee club" to true),
                "by hand" to ("Lunch" to false),
                "no message" to ("" to false),
                "open" to ("" to false),
                "received" to ("Concert tickets" to false),
            ),
            shown,
        )
    }

    @Test
    fun `only an unresolved payment without the payee's receipt is pending`() {
        val old = state(
            listOf(
                legacyAttempt("paid", ALICE),
                legacyAttempt("open", ALICE, outcome = LegacyPaykitPaymentOutcome.UNRESOLVED),
                legacyAttempt("confirmed", ALICE, "r", JUNE, outcome = LegacyPaykitPaymentOutcome.UNRESOLVED),
                legacyAttempt("next", ALICE, "r", JULY, outcome = LegacyPaykitPaymentOutcome.UNRESOLVED),
                legacyAttempt("failed", ALICE, outcome = LegacyPaykitPaymentOutcome.FAILED),
            ),
            legacyReceipt("receipt", ALICE, "r", SAME_JUNE),
        )

        assertEquals(
            mapOf(
                "paid" to LegacyPaykitPayment.Kind.PAID,
                "open" to LegacyPaykitPayment.Kind.PENDING,
                "confirmed" to LegacyPaykitPayment.Kind.PAID,
                "next" to LegacyPaykitPayment.Kind.PENDING,
                "failed" to LegacyPaykitPayment.Kind.FAILED,
            ),
            old.kinds(),
        )
    }

    @Test
    fun `an unresolved attempt beside the one that went through is no payment, whatever a receipt says`() {
        val open = LegacyPaykitPaymentOutcome.UNRESOLVED
        for (period in listOf(null, JUNE)) {
            val attempts = listOf(
                legacyAttempt("automatic", ALICE, "r", period, outcome = open, isAutomatic = true),
                legacyAttempt("by hand", ALICE, "r", period),
            )
            for (receipts in listOf(emptyArray(), arrayOf(legacyReceipt("receipt", ALICE, "r", period)))) {
                val payments = state(attempts, *receipts).payments()

                assertEquals(setOf("by hand"), payments.keys)
                assertEquals(LegacyPaykitPayment.Kind.PAID, payments["by hand"]?.kind)
                assertEquals(false, payments["by hand"]?.isAutoPaid)
            }
        }
    }

    @Test
    fun `periods with one start and different ends are different ones`() {
        val week = JUNE.copy(second = "2026-06-08T00:00:00Z")
        val paid = legacyAttempt("june", ALICE, "r", JUNE)
        val open = legacyAttempt("week", ALICE, "r", week, outcome = UNRESOLVED, isAutomatic = true)

        val received = state(listOf(paid), legacyReceipt("week", ALICE, "r", week))
        val confirmed = state(listOf(paid, open), legacyReceipt("receipt", ALICE, "r", week))
        val unconfirmed = state(listOf(open), legacyReceipt("june", ALICE, "r", JUNE))

        val both = mapOf("june" to LegacyPaykitPayment.Kind.PAID, "week" to LegacyPaykitPayment.Kind.PAID)
        assertEquals(both, received.kinds())
        assertEquals(both, confirmed.kinds())
        assertEquals(both + ("week" to LegacyPaykitPayment.Kind.PENDING), unconfirmed.kinds())
    }

    @Test
    fun `a receipt is a payment received, or one made that no attempt tells of`() {
        val old = state(
            listOf(legacyAttempt("a", ALICE, "r"), legacyAttempt("failed", BOB, "f", outcome = FAILED)),
            legacyReceipt("known", ALICE, "r"),
            legacyReceipt("other contact", BOB, "r"),
            legacyReceipt("after a failed try", BOB, "f"),
            legacyReceipt("without a request", ALICE, request = null),
            legacyReceipt("made here", ALICE, "r", preparedLocally = true),
            legacyReceipt("no amount", ALICE, amount = null),
            legacyReceipt("no asset", ALICE, asset = null),
            legacyReceipt("no time", ALICE, at = "yesterday"),
        )

        assertEquals(
            mapOf(
                "a" to LegacyPaykitPayment.Kind.PAID,
                "failed" to LegacyPaykitPayment.Kind.FAILED,
                "other contact" to LegacyPaykitPayment.Kind.PAID,
                "after a failed try" to LegacyPaykitPayment.Kind.PAID,
                "without a request" to LegacyPaykitPayment.Kind.PAID,
                "made here" to LegacyPaykitPayment.Kind.RECEIVED,
            ),
            old.kinds(),
        )
    }

    @Test
    fun `of two with one ID the first stays, a payment before a receipt and a failed one last`() {
        val old = state(
            listOf(legacyAttempt("same", ALICE, amount = "1"), legacyAttempt("failed", ALICE, outcome = FAILED)),
            legacyReceipt("same", BOB, amount = "2"),
            legacyReceipt("failed", ALICE, amount = "5"),
            legacyReceipt("twice", BOB, amount = "3"),
            legacyReceipt("twice", BOB, amount = "4", preparedLocally = true),
        )

        assertEquals(mapOf("same" to "1", "failed" to "5", "twice" to "3"), old.payments().mapValues { it.value.value })
    }

    @Test
    fun `a subscription counts as running until a whole period went by unpaid`() {
        val lastMoment = Instant.parse("2026-07-30T23:59:59Z")
        val over = Instant.parse("2026-07-31T00:00:00Z")
        val paid = state(listOf(legacyAttempt("a", ALICE, "r", JUNE)))
        val received = state(receipts = arrayOf(legacyReceipt("a", ALICE, "r", JUNE, preparedLocally = true)))

        listOf(paid, received).forEach {
            assertTrue(it.hadSubscription(lastMoment))
            assertFalse(it.hadSubscription(over))
        }
        assertFalse(state(listOf(legacyAttempt("a", ALICE, "r", JUNE, outcome = FAILED))).hadSubscription(lastMoment))
        assertFalse(state(listOf(legacyAttempt("a", ALICE))).hadSubscription(lastMoment), "A one-time request")
    }
}

private val FAILED = LegacyPaykitPaymentOutcome.FAILED
private val UNRESOLVED = LegacyPaykitPaymentOutcome.UNRESOLVED
